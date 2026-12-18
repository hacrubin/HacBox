const assert = require('node:assert/strict')
const { readFileSync } = require('node:fs')
const { join } = require('node:path')
const { test } = require('node:test')
const { setImmediate: flush } = require('node:timers/promises')
const vm = require('node:vm')
const ts = require('typescript')

// Load the real queue, but never spawn a helper or touch the developer's proxy.
const source = readFileSync(join(__dirname, '../src/main/sysproxy.ts'), 'utf8')
const script = new vm.Script(ts.transpile(source, { module: ts.ModuleKind.CommonJS, target: ts.ScriptTarget.ES2022 }))
const target = '127.0.0.1:7890'
const on = { status: { state: 'RUNNING' }, settings: { systemProxyEnabled: true, mixedPort: 7890 } }
const off = { ...on, settings: { ...on.settings, systemProxyEnabled: false } }

function fixture() {
  const calls = []
  const timers = new Set()
  const states = []
  const child = {
    run: (done) => queueMicrotask(done),
    execFile(_file, args, _opts, done) {
      calls.push(Array.from(args))
      child.run(done)
      return { kill() {} }
    },
    execFileSync(_file, args) {
      calls.push(Array.from(args))
    }
  }
  const sandbox = {
    exports: {},
    process: { platform: 'win32' },
    require(id) {
      if (id === 'node:child_process') return child
      if (id === 'node:fs') return { existsSync: () => true }
      throw new Error(id)
    },
    setTimeout(fn, delay) {
      const timer = { fn, delay }
      timers.add(timer)
      return timer
    },
    clearTimeout: (timer) => timers.delete(timer)
  }
  script.runInNewContext(sandbox)
  const proxy = new sandbox.exports.UserSessionSysProxy(() => 'fixture', (state) => states.push(state))
  async function tick(delay) {
    assert.equal(timers.size, 1)
    const [timer] = timers
    assert.equal(timer.delay, delay)
    timers.delete(timer)
    timer.fn()
    await flush()
  }
  return { proxy, calls, child, timers, states, tick }
}

test('an earlier completion cannot consume a second wake for the same endpoint', async () => {
  const { proxy, calls, child, tick, timers } = fixture()
  let release
  child.run = (done) => { release = done }
  proxy.forceResync(on)
  await flush()
  proxy.forceResync(on)
  proxy.syncFromSnapshot(on)
  child.run = (done) => queueMicrotask(done)
  release()
  await flush()
  assert.deepEqual(calls, [['--sync-sysproxy', target], ['--sync-sysproxy', target]])
  await tick(2500)
  proxy.syncFromSnapshot(on)
  await flush()
  assert.equal(calls.length, 3)
  assert.equal(timers.size, 0)
})

test('temporary helper failures recover without another snapshot', async () => {
  const { proxy, child, tick, timers, states } = fixture()
  child.run = (done) => done(new Error('busy'))
  proxy.forceResync(on)
  await flush()
  await tick(1000)
  child.run = (done) => done()
  await tick(3000)
  await tick(2500)
  assert.deepEqual(states, ['CHECKING', 'ACTIVE'])
  assert.equal(timers.size, 0)
})

test('persistent failure is visible and stops retrying', async () => {
  const { proxy, child, tick, calls, timers } = fixture()
  child.run = (done) => done(new Error('busy'))
  proxy.forceResync(on)
  await flush()
  await tick(1000)
  await tick(3000)
  proxy.syncFromSnapshot(on)
  await flush()
  assert.equal(proxy.state, 'FAILED')
  assert.equal(calls.length, 3)
  assert.equal(timers.size, 0)
})

test('turning off cancels verification and clears only the previously owned endpoint', async () => {
  const { proxy, calls, timers } = fixture()
  proxy.syncFromSnapshot(off)
  await flush()
  assert.equal(calls.length, 0)
  proxy.syncFromSnapshot(on)
  await flush()
  proxy.forceResync(on)
  await flush()
  proxy.syncFromSnapshot(off)
  await flush()
  assert.equal(timers.size, 0)
  assert.deepEqual(calls, [
    ['--set-sysproxy', target],
    ['--sync-sysproxy', target],
    ['--clear-sysproxy', '--sync-sysproxy', target]
  ])
  assert.equal(await proxy.readyForBackground(off), true)
})

test('an external proxy is never retried and exit only checks the original endpoint', async () => {
  const { proxy, child, calls, timers } = fixture()
  proxy.syncFromSnapshot(off)
  proxy.syncFromSnapshot(on)
  await flush()
  child.run = (done) => done({ code: 3 })
  proxy.forceResync(on)
  await flush()
  assert.equal(proxy.state, 'EXTERNAL')
  assert.equal(await proxy.readyForBackground(on), false)
  assert.equal(calls.length, 2)
  proxy.clearSync()
  assert.deepEqual(calls[2], ['--clear-sysproxy', '--sync-sysproxy', target])
  assert.equal(timers.size, 0)
})

test('starting and pending retries leave WinINet alone until the new listener is ready', async () => {
  const { proxy, calls, timers } = fixture()
  proxy.forceResync(on)
  await flush()
  proxy.syncFromSnapshot({ ...on, status: { state: 'STARTING' } })
  proxy.forceResync({ ...on, status: { state: 'STOPPED', systemProxyWaiting: true } })
  await flush()
  assert.equal(timers.size, 0)
  assert.equal(calls.length, 1)
  assert.equal(proxy.state, 'ACTIVE')
  proxy.syncFromSnapshot(on)
  await flush()
  assert.deepEqual(calls[1], ['--sync-sysproxy', target])
  proxy.syncFromSnapshot({ ...on, status: { state: 'STOPPED' } })
  await flush()
  assert.deepEqual(calls[2], ['--clear-sysproxy', '--sync-sysproxy', target])
})

test('a restart preserves external ownership until an explicit port change', async () => {
  const { proxy, child, calls } = fixture()
  child.run = (done) => done({ code: 3 })
  proxy.forceResync(on)
  await flush()
  proxy.forceResync({ ...on, status: { state: 'STARTING' } })
  await flush()
  assert.equal(proxy.state, 'EXTERNAL')
  proxy.syncFromSnapshot(on)
  await flush()
  assert.deepEqual(calls[1], ['--sync-sysproxy', target])
  child.run = (done) => done()
  proxy.syncFromSnapshot({ ...on, settings: { ...on.settings, mixedPort: 7891 } })
  await flush()
  assert.deepEqual(calls[2], ['--set-sysproxy', '127.0.0.1:7891'])
})

test('a disabled setting still releases the proxy during startup', async () => {
  const { proxy, calls } = fixture()
  proxy.forceResync(on)
  await flush()
  proxy.syncFromSnapshot({ ...off, status: { state: 'STARTING' } })
  await flush()
  assert.deepEqual(calls.at(-1), ['--clear-sysproxy', '--sync-sysproxy', target])
})

test('a disconnected transport drops delayed work but retains the owned endpoint', async () => {
  const { proxy, calls, timers } = fixture()
  proxy.forceResync(on)
  await flush()
  proxy.cancelPending()
  assert.equal(timers.size, 0)
  assert.equal(await proxy.readyForBackground(on), false)
  proxy.forceResync(off)
  await flush()
  assert.deepEqual(calls.at(-1), ['--clear-sysproxy', '--sync-sysproxy', target])
})

test('a timed out write can be cleaned up without waiting for a retry', async () => {
  const { proxy, child, calls, timers } = fixture()
  child.run = (done) => done(new Error('timeout'))
  proxy.forceResync(on)
  await flush()
  proxy.clearSync()
  assert.equal(timers.size, 0)
  assert.deepEqual(calls.at(-1), ['--clear-sysproxy', '--sync-sysproxy', target])
})

test('a bypass-only change uses a guarded update', async () => {
  const { proxy, calls } = fixture()
  proxy.syncFromSnapshot(off)
  proxy.syncFromSnapshot(on)
  await flush()
  proxy.syncFromSnapshot({ ...on, effectiveSysProxyBypass: ['local.example'] })
  await flush()
  assert.deepEqual(calls.at(-1), ['--sync-sysproxy', target, '--sysproxy-bypass', 'local.example'])
})

test('the core-only handoff checks the current port and bypass after the last write', async () => {
  const { proxy, calls, tick } = fixture()
  const snap = { ...on, effectiveSysProxyBypass: ['test.example'] }
  proxy.syncFromSnapshot(snap)
  await flush()
  assert.equal(await proxy.readyForBackground(snap), false)
  await tick(2500)
  assert.equal(await proxy.readyForBackground(on), false)
  assert.equal(await proxy.readyForBackground(snap), true)
  assert.equal(calls.length, 3)
  assert.deepEqual(calls.at(-1), ['--sync-sysproxy', target, '--sysproxy-bypass', 'test.example'])
})

test('a newer off snapshot wins even while the helper is writing', async () => {
  const { proxy, child, calls, timers } = fixture()
  let release
  child.run = (done) => { release = done }
  proxy.forceResync(on)
  await flush()
  proxy.syncFromSnapshot(off)
  child.run = (done) => done()
  release()
  await flush()
  assert.deepEqual(calls.at(-1), ['--clear-sysproxy', '--sync-sysproxy', target])
  assert.equal(proxy.state, 'OFF')
  assert.equal(timers.size, 0)
})
