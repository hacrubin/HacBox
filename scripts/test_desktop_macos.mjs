// Run against the extracted bundle, in a fresh profile. Never change host proxy settings.
import assert from 'node:assert/strict'
import { execFile, execFileSync, spawn } from 'node:child_process'
import { once } from 'node:events'
import { existsSync, mkdtempSync, rmSync, statSync } from 'node:fs'
import { createServer } from 'node:http'
import { tmpdir } from 'node:os'
import { join, resolve } from 'node:path'
import { createInterface } from 'node:readline'
import { setTimeout as delay } from 'node:timers/promises'
import { promisify } from 'node:util'

const execute = promisify(execFile)

assert.equal(process.platform, 'darwin', 'Run on macOS with a native HacBox.app')
assert.equal(process.arch, 'arm64', 'Use native ARM64 Node.js on Apple Silicon')
const contents = resolve(process.argv[2], 'Contents')
const bin = name => join(contents, 'MacOS', name)
async function verifyArm64(file) {
  const {stdout} = await execute('/usr/bin/lipo', ['-archs', file])
  assert.equal(stdout.trim(), 'arm64', file)
}
for (const [file, id] of [
  [bin('HacBox'), 'com.hacrubin.hacbox'],
  [bin('hacbox-core'), 'com.hacrubin.hacbox.core'],
  [bin('hacbox-update'), 'com.hacrubin.hacbox.update'],
  [bin('hacbox-cli'), 'com.hacrubin.hacbox.cli'],
  [join(contents, 'Library/LaunchServices/hacbox-tun-helper'), 'com.hacrubin.hacbox.tun']
]) {
  await verifyArm64(file)
  const {stderr} = await execute('/usr/bin/codesign', ['--display', '--verbose=4', file])
  assert.ok(stderr.includes('Identifier=' + id + '\n'), file)
  assert.match(stderr, /^Signature=adhoc$/m, file)
  await execute('/usr/bin/codesign', ['--verify', '--strict', file])
}
// The system daemon is generated after approval. Never bundle a job
// pointing launchd at the writable app, or a non-provisioned extension.
assert.ok(!existsSync(join(contents, 'Library/LaunchDaemons')))
assert.ok(!existsSync(join(contents, 'Library/SystemExtensions')))
assert.ok(!existsSync(join(contents, 'embedded.provisionprofile')))
for (const file of ['rulesets/geosite-cn.srs', 'sb-dashboard/index.html', 'HacBox.icns', 'licenses/LICENSE', 'licenses/NOTICE']) {
  assert.ok(statSync(join(contents, 'Resources', file)).size > 0, file)
}
const data = mkdtempSync(join(tmpdir(), 'HacBox smoke 测试 '))
const desktopEnv = {...process.env, HOME: data, RUNE_LOGIN_ITEM: 'memory'}
const isolated = {...desktopEnv, HACBOX_ISOLATED_DESKTOP: '1'}
const cli = (...args) => execFileSync(bin('hacbox-cli'), ['--data-dir', data, ...args], {encoding: 'utf8', timeout: 10000})
const origin = createServer((req, res) => res.end('HacBox local smoke test'))
async function listen(server) {
  server.listen(0, '127.0.0.1')
  await once(server, 'listening')
  return server.address().port
}

async function checkCore() {
  const port = await listen(origin)
  const reservation = createServer()
  const mixedPort = await listen(reservation)
  await new Promise(resolve => reservation.close(resolve))
  const core = spawn(bin('hacbox-core'), ['--stdio', '--data-dir', data], {env: isolated, stdio: ['pipe', 'pipe', 'inherit']})
  const closed = once(core, 'close')
  const lines = createInterface({ input: core.stdout })[Symbol.asyncIterator]()
  let id = 0
  async function call(method, params = {}) {
    core.stdin.write(JSON.stringify({jsonrpc: '2.0', id: ++id, method, params}) + '\n')
    for (;;) {
      const { value, done } = await lines.next()
      assert.ok(!done, 'core exited during ' + method)
      const response = JSON.parse(value)
      if (response.id !== id) continue
      if (response.error) throw new Error(method + ' failed with ' + response.error.message)
      return response.result
    }
  }
  const timeout = setTimeout(() => core.kill('SIGKILL'), 60000)
  try {
    assert.ok((await call('ping')).pong)
    const state = await call('state/get')
    assert.equal(state.privilege.platform, process.platform)
    assert.equal(state.settings.systemProxyEnabled, false)
    const enableProxy = () => call('settings/update', {
      settings: {systemProxyEnabled: true}, fields: ['systemProxyEnabled']
    })
    await assert.rejects(enableProxy(), /isolated/)
    await assert.rejects(call('core/reclaimSystemProxy'), /isolated/)
    const privilege = await call('privilege/status', {refresh: true})
    assert.equal(!!privilege.tunSupported, false)
    assert.equal(privilege.tunReady, false)
    assert.equal(privilege.winBridgeSupported, false)
    assert.equal(!!privilege.winBridgeInstalled, false)
    assert.equal(privilege.winBridgeAvailable, false)
    await assert.rejects(call('privilege/install'), /isolated/)
    await assert.rejects(call('privilege/uninstall'), /isolated/)
    await assert.rejects(call('apps/syncLocalTool', {id: 'npm_pnpm', enable: true}), /isolated/)
    await assert.rejects(call('apps/migrateLocalTools', {targetDir: data}), /isolated/)
    const settings = {
      systemProxyEnabled: false, autoConnect: false, startMinimized: true, outboundMode: 'DIRECT', mixedPort,
      agentControl: {enabled: true, permission: 'readonly'}
    }
    const saved = await call('settings/update', {settings, fields: Object.keys(settings)})
    assert.equal(saved.settings.systemProxyEnabled, false)
    assert.equal(saved.settings.startMinimized, true)
    assert.equal(saved.settings.agentControl.permission, 'readonly')
    for (const field of ['tunEnabled', 'winBridgeEnabled']) {
      await assert.rejects(
        call('settings/update', {settings: {[field]: true}, fields: [field]}),
        /unavailable on macOS/
      )
    }
    const current = (await call('state/get')).settings
    assert.equal(current.tunEnabled, false)
    assert.equal(current.winBridgeEnabled, false)
    assert.equal(current.systemProxyEnabled, false)
    const started = await call('core/start')
    assert.equal(started.status.state, 'RUNNING')
    assert.equal(started.status.systemProxyActive, false)
    await assert.rejects(enableProxy(), /isolated/)
    assert.equal((await call('state/get')).settings.systemProxyEnabled, false)
    for (const protocol of ['http', 'socks5h']) {
      // Ignore shell proxy variables and curlrc. Even localhost must traverse
      // the packaged mixed listener, with no request leaving the runner.
      const {stdout} = await execute('/usr/bin/curl', [
        '--disable', '--fail', '--silent', '--show-error', '--max-time', '10',
        '--noproxy', '', '--proxy', protocol + '://127.0.0.1:' + mixedPort,
        'http://127.0.0.1:' + port + '/'
      ])
      assert.equal(stdout, 'HacBox local smoke test', protocol)
    }
    assert.equal((await call('core/stop')).status.state, 'STOPPED')
  } finally {
    core.stdin.end()
    const [code] = await closed
    clearTimeout(timeout)
    assert.equal(code, 0)
  }
}

async function checkDesktop(...args) {
  console.log('Checking desktop launch', args.join(' ') || '(normal)')
  // The desktop must start the bundled core and use the profile just saved via RPC.
  const endpoint = join(data, 'agent-endpoint.json')
  assert.ok(!existsSync(endpoint))
  const gui = spawn(bin('HacBox'), ['--data-dir', data, ...args], {
    env: desktopEnv, stdio: 'inherit'
  })
  const closed = once(gui, 'close')
  try {
    for (let n = 0; n < 150 && !existsSync(endpoint); n++) {
      assert.equal(gui.exitCode, null, 'desktop exited at launch')
      assert.equal(gui.signalCode, null, 'desktop crashed at launch')
      await delay(200)
    }
    assert.ok(existsSync(endpoint), 'desktop did not establish a core session')
    const status = JSON.parse(cli('status', '--json'))
    assert.ok(status.ok && status.data)
    await delay(1500)
    assert.equal(gui.exitCode, null)
    assert.equal(gui.signalCode, null)

    // Ask the exact AppKit process to quit. Exercise Rune's normal quit hooks,
    // including the windowless login path, before reusing the same profile.
    await execute('/usr/bin/swift', ['-e', `
      import AppKit
      guard let app = NSRunningApplication(processIdentifier: ${gui.pid}),
            app.executableURL?.lastPathComponent == "HacBox",
            app.isFinishedLaunching, app.terminate() else { exit(1) }
    `], {timeout: 90000})
    const deadline = setTimeout(() => gui.kill('SIGKILL'), 45000)
    const [code, signal] = await closed
    clearTimeout(deadline)
    assert.equal(signal, null, 'desktop failed to shut down cleanly')
    assert.equal(code, 0)
    assert.ok(!existsSync(endpoint), 'core endpoint left behind after quit')
  } finally {
    if (gui.exitCode === null && gui.signalCode === null) {
      gui.kill()
      const timeout = setTimeout(() => gui.kill('SIGKILL'), 5000)
      await closed
      clearTimeout(timeout)
    }
  }
}

try {
  const version = cli('--version').trim()
  assert.match(version, /^hacbox-cli [0-9]+\.[0-9]+\.[0-9]+/)
  const packaged = execFileSync('/usr/bin/plutil', ['-extract', 'HacBoxVersion', 'raw', join(contents, 'Info.plist')], {encoding: 'utf8'}).trim()
  assert.equal(version.split(' ')[1], packaged)
  for (const flag of ['--macos-transparent', '--macos-tun-service']) {
    await assert.rejects(execute(bin('HacBox'), [flag, 'invalid'], {env: isolated, timeout: 10000}), {code: 2})
  }
  // A direct launch cannot initiate an update. The helper must require
  // its own bundled parent and must never accept an externally supplied target.
  const update = JSON.parse(execFileSync(bin('hacbox-update'), ['--apply'], {
    input: '{}\n', encoding: 'utf8', timeout: 10000, env: isolated
  }))
  assert.equal(update.status, 'manual')
  console.log(version)
  await checkCore()
  await checkDesktop()
  await checkDesktop('--renderer', 'cpu')
  await checkDesktop('--login', '--renderer', 'cpu')
  assert.ok(!existsSync(join(data, 'macos-proxy.json')), 'unexpected system proxy recovery record')
  assert.ok(!existsSync(join(data, 'Library', 'Application Support', 'HacBox', 'macos-proxy.json')), 'unexpected shared proxy recovery record')
  console.log('Bundle startup, HTTP, SOCKS5, CLI and RPC passed.')
} finally {
  origin.close()
  rmSync(data, {force: true, recursive: true})
}
