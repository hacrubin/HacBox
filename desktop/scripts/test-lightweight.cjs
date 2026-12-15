// Run with node scripts/test-lightweight.cjs. No Electron process or OS proxy is needed.
const assert = require('node:assert/strict')
const fs = require('node:fs')
const path = require('node:path')
const vm = require('node:vm')
const ts = require('typescript')

let timer
const sandbox = {
  exports: {},
  setTimeout(fn, ms) {
    assert.equal(timer, undefined, 'more than one deadline')
    timer = { fn, ms }
    return timer
  },
  clearTimeout(handle) {
    if (timer === handle) timer = undefined
  }
}
const source = fs.readFileSync(path.join(__dirname, '../src/main/lightweight.ts'), 'utf8')
vm.runInNewContext(ts.transpile(source, { module: ts.ModuleKind.CommonJS, target: ts.ScriptTarget.ES2022 }), sandbox)
const { LightweightController } = sandbox.exports

function tick() {
  const current = timer
  timer = undefined
  return current.fn()
}

async function run() {
  const calls = []
  let busy = false
  const controller = new LightweightController(async (mode, current) => {
    await Promise.resolve()
    if (busy || !current()) return false
    calls.push(mode)
    return true
  })
  controller.configure({}, true)
  controller.setHidden(true)
  assert.equal(timer, undefined)

  const settings = { autoLightweight: true, lightweightMode: 'CORE' }
  controller.configure(settings, true)
  const deadline = timer
  assert.equal(timer.ms, 60000)
  controller.configure({ ...settings }, true)
  assert.equal(timer, deadline, 'state refresh must not postpone idle release')

  const handoff = tick()
  controller.setHidden(false)
  await handoff
  assert.deepEqual(calls, [])
  assert.equal(timer, undefined)

  controller.setHidden(true)
  controller.configure({ ...settings, lightweightDelaySec: 3 }, false)
  assert.equal(timer.ms, 3000)
  await tick()
  assert.deepEqual(calls, ['TRAY'])
  controller.configure(settings, true)
  busy = true
  await tick()
  assert.ok(timer, 'retry after an open menu or active update')
  busy = false
  await tick()
  assert.deepEqual(calls, ['TRAY', 'CORE'])
  controller.configure({ autoLightweight: true }, true)
  controller.configure({ autoLightweight: false }, true)
  assert.equal(timer, undefined)
  console.log('Lightweight lifecycle checks passed')
}

run().catch((err) => {
  console.error(err)
  process.exitCode = 1
})
