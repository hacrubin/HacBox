// Exercise stdio lifecycle without starting Electron or a real core.
const assert = require('node:assert/strict')
const { EventEmitter } = require('node:events')
const fs = require('node:fs')
const path = require('node:path')
const { PassThrough } = require('node:stream')
const { test } = require('node:test')
const ts = require('typescript')
const vm = require('node:vm')

function fixture() {
  const children = []
  const events = []
  const retries = []
  const sandbox = {
    exports: {},
    process,
    clearTimeout,
    setTimeout(fn, delay) {
      if (delay === 1000) return retries.push(fn)
      return setTimeout(fn, delay)
    },
    require(id) {
      if (id === 'electron') return { app: { getPath: () => __dirname, getAppPath: () => __dirname } }
      if (id === '../shared/types') return {}
      if (id === 'node:fs') return { ...fs, existsSync: () => true }
      if (id !== 'node:child_process') return require(id)
      return {
        spawn() {
          const child = Object.assign(new EventEmitter(), {
            stdin: new PassThrough(),
            stdout: new PassThrough(),
            stderr: new PassThrough(),
            kill() {}
          })
          children.push(child)
          return child
        }
      }
    }
  }
  const source = fs.readFileSync(path.join(__dirname, '../src/main/core-client.ts'), 'utf8')
  const compiled = ts.transpile(source, {
    module: ts.ModuleKind.CommonJS,
    target: ts.ScriptTarget.ES2022,
    esModuleInterop: true
  })
  vm.runInNewContext(compiled, sandbox)
  const client = new sandbox.exports.CoreClient()
  client.on('event', (event) => events.push(event))
  return { children, events, retries, client }
}

test('spawn failure rejects the initial ping without retrying a missing binary', async () => {
  const { children, events, retries, client } = fixture()
  const ping = client.spawnStdioCore()
  children[0].emit('error', new Error('spawn EACCES'))
  await assert.rejects(ping, /EACCES/)
  assert.equal(events[0].method, 'event/coreDisconnected')
  assert.equal(retries.length, 0)
})

test('EPIPE and a late exit reject pending calls only on the old transport', async () => {
  const { children, events, retries, client } = fixture()
  const first = client.spawnStdioCore()
  const old = children[0]
  old.pid = 123
  old.stdin.emit('error', new Error('write EPIPE'))
  await assert.rejects(first, /EPIPE/)
  const second = client.spawnStdioCore()
  old.emit('exit', 1, null)
  old.stdin.emit('error', new Error('write EPIPE'))
  children[1].stdout.write('{"id":2,"result":true}\n')
  await second
  assert.equal(events.length, 1)
  assert.match(events[0].params.message, /EPIPE/)
  assert.equal(retries.length, 1)
  client.disconnectTransport(true)
})

test('exit signal is reported before the stream error', async () => {
  const { children, events, client } = fixture()
  const ping = client.spawnStdioCore()
  children[0].emit('exit', null, 'SIGKILL')
  children[0].stdin.emit('error', new Error('write EPIPE'))
  await assert.rejects(ping, /SIGKILL/)
  assert.equal(events.length, 1)
})
