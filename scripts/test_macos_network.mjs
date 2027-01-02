// Run against a built or packaged macOS core. All test traffic stays on loopback.
// Usage: node scripts/test_macos_network.mjs /path/to/hacbox-core
import assert from 'node:assert/strict'
import { execFile, spawn } from 'node:child_process'
import { createSocket } from 'node:dgram'
import { once } from 'node:events'
import { copyFileSync, existsSync, mkdirSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from 'node:fs'
import { createServer, get } from 'node:http'
import { createConnection } from 'node:net'
import { tmpdir } from 'node:os'
import { basename, dirname, join, resolve } from 'node:path'
import { createInterface } from 'node:readline'
import { setTimeout as delay } from 'node:timers/promises'
import { fileURLToPath } from 'node:url'
import { promisify } from 'node:util'

assert.equal(process.platform, 'darwin')
const binary = resolve(process.argv[2])
const bundledRules = resolve(dirname(binary), '../Resources/rulesets')
const sourceRules = fileURLToPath(new URL('../app/src/main/assets/rulesets', import.meta.url))
const rules = existsSync(bundledRules) ? bundledRules : sourceRules
assert.ok(existsSync(binary) && existsSync(rules), 'Missing core or rule sets')
const local = '127.0.0.1'
const data = mkdtempSync(join(tmpdir(), 'HacBox network '))
const origin = createServer((req, res) => res.end('origin'))
const relay = createServer((req, res) => res.end('relay'))
const reservation = createServer()

async function listen(server) {
  server.listen(0, local)
  await once(server, 'listening')
  return server.address().port
}

// Check a live SOCKS5 UDP association all the way from an independent
// process to the bundled core's connection tracker. Everything is loopback.
async function checkDatagram(mixedPort, call) {
  const echo = createSocket('udp4')
  const client = createSocket('udp4')
  const control = createConnection(mixedPort, local)
  const signal = AbortSignal.timeout(10000)
  const replies = control[Symbol.asyncIterator]()
  const timeout = () => control.destroy(new Error('UDP association timed out'))
  signal.addEventListener('abort', timeout)
  async function exchange(bytes, size) {
    control.write(Buffer.from(bytes))
    let response = Buffer.alloc(0)
    while (response.length < size) {
      const {value, done} = await replies.next()
      assert.ok(!done, 'SOCKS5 control connection closed')
      response = Buffer.concat([response, value])
    }
    assert.equal(response.length, size)
    return response
  }
  try {
    await once(control, 'connect', {signal})
    assert.deepEqual(await exchange([5, 1, 0], 2), Buffer.from([5, 0]))
    const associate = await exchange([5, 3, 0, 1, 0, 0, 0, 0, 0, 0], 10)
    assert.deepEqual(associate.subarray(0, 8), Buffer.from([5, 0, 0, 1, 127, 0, 0, 1]))
    client.connect(associate.readUInt16BE(8), local)
    await once(client, 'connect', {signal})
    echo.bind(0, local)
    await once(echo, 'listening', {signal})
    echo.once('message', (bytes, peer) => echo.send(bytes, peer.port, peer.address))
    const header = Buffer.from([0, 0, 0, 1, 127, 0, 0, 1, 0, 0])
    header.writeUInt16BE(echo.address().port, 8)
    const packet = Buffer.concat([header, Buffer.from('HacBox UDP')])
    client.send(packet)
    const [reply] = await once(client, 'message', {signal})
    assert.deepEqual(reply, packet)
    const flows = await call('connections/list')
    const flow = flows.find(f => f.network.toLowerCase() === 'udp' && f.source === local + ':' + client.address().port)
    assert.equal(flow?.processName, basename(process.execPath), 'UDP owner')
    assert.equal(flow.outbound, 'direct')
    console.log('macOS SOCKS5 UDP echo, source process and direct route passed')
  } finally {
    signal.removeEventListener('abort', timeout)
    control.destroy()
    echo.close()
    client.close()
  }
}

function openCore(profileDir) {
  const core = spawn(binary, ['--stdio', '--data-dir', profileDir, '--ruleset-dir', rules], {
    stdio: ['pipe', 'pipe', 'inherit'],
    env: { HOME: data, PATH: '/usr/bin:/bin', TMPDIR: tmpdir() }
  })
  const closed = once(core, 'close')
  const timer = setTimeout(() => core.kill('SIGKILL'), 90000)
  const lines = createInterface({ input: core.stdout })[Symbol.asyncIterator]()
  let id = 0
  async function call(method, params = {}) {
    core.stdin.write(JSON.stringify({jsonrpc: '2.0', id: ++id, method, params}) + '\n')
    for (;;) {
      const {value, done} = await lines.next()
      assert.ok(!done, 'core exited during ' + method)
      const response = JSON.parse(value)
      if (response.id !== id) continue
      if (response.error) throw Error(method + ' failed with ' + response.error.message)
      return response.result
    }
  }
  async function close() {
    core.stdin.end()
    const [code] = await closed
    clearTimeout(timer)
    assert.equal(code, 0)
  }
  return {call, close}
}

async function check() {
  const port = await listen(origin)
  const relayPort = await listen(relay)
  const mixedPort = await listen(reservation)
  await new Promise(done => reservation.close(done))
  const authority = local + ':' + port
  const url = 'http://' + authority + '/'
  relay.on('connect', (req, socket) => {
    socket.on('error', () => {})
    if (req.url !== authority) return socket.destroy()
    // The mock HTTP node never connects to any host.
    socket.write('HTTP/1.1 200 Connection Established\r\n\r\n')
    socket.once('data', () => socket.end('HTTP/1.1 200 OK\r\nContent-Length: 5\r\nConnection: close\r\n\r\nrelay'))
  })

  const app = join(data, 'Applications', 'Renamed Editor.app')
  mkdirSync(join(app, 'Contents', 'MacOS'), {recursive: true})
  writeFileSync(join(app, 'Contents', 'MacOS', 'Editor'), 'test fixture', {mode: 0o700})
  writeFileSync(join(app, 'Contents', 'Info.plist'), `<plist version="1.0"><dict>
    <key>CFBundleIdentifier</key><string>com.microsoft.VSCode</string>
    <key>CFBundleExecutable</key><string>Editor</string></dict></plist>`)
  const tools = [
    ['git', '.gitconfig', '[user]\n  name = Example\n[http]\n  proxy = http://localhost:8080\n'],
    ['npm_pnpm', '.npmrc', 'registry=https://example.invalid/\nproxy=http://127.0.0.1:9000\n'],
    ['python_uv', '.config/pip/pip.conf', '[global]\ntimeout = 5\n'],
    ['cargo_go', '.cargo/config.toml', '[build]\njobs = 2']
  ].map(([id, file, original]) => {
    const path = join(data, file)
    mkdirSync(dirname(path), {recursive: true})
    writeFileSync(path, original, {mode: 0o600})
    return {id, original, read: () => readFileSync(path, 'utf8')}
  })
  const source = join(data, 'source')
  mkdirSync(source)
  let session = openCore(source)
  const call = (...args) => session.call(...args)
  async function update(settings) {
    const saved = await call('settings/update', {settings, fields: Object.keys(settings)})
    for (const field of ['systemProxyEnabled', 'tunEnabled', 'winBridgeEnabled', 'allowLan']) {
      assert.equal(saved.settings[field], false, field)
    }
  }
  async function curl(protocol) {
    const {stdout} = await promisify(execFile)('/usr/bin/curl', [
      '--disable', '--fail', '--silent', '--show-error', '--max-time', '10', '--noproxy', '',
      '--proxy', protocol + '://' + local + ':' + mixedPort, url
    ])
    return stdout
  }
  function nodeRequest() {
    return new Promise((resolve, reject) => {
      const request = get({
        hostname: local, port: mixedPort, path: url, agent: false, headers: {Host: authority, Connection: 'close'}
      }, response => {
        let body = ''
        response.on('data', chunk => { body += chunk })
        response.on('error', reject)
        response.on('end', () => resolve(body))
      })
      request.on('error', reject)
      request.setTimeout(10000, () => request.destroy(new Error('local request timed out')))
    })
  }

  try {
    // Exercise the *normal* desktop's capability discovery as well as the
    // isolated smoke test. No registration or network mutations are needed.
    const privilege = await call('privilege/status', {refresh: true})
    assert.equal(privilege.platform, 'darwin')
    const bundleRoot = resolve(dirname(binary), '../..')
    const bundled = bundleRoot.endsWith('.app') && binary === join(bundleRoot, 'Contents/MacOS/hacbox-core')
    const helper = join(bundleRoot, 'Contents/Library/LaunchServices/hacbox-tun-helper')
    const packaged = bundled && existsSync(helper)
    const codesign = promisify(execFile).bind(null, '/usr/bin/codesign')
    if (packaged) {
      for (const [path, id] of [
        [bundleRoot, 'com.hacrubin.hacbox'],
        [binary, 'com.hacrubin.hacbox.core'],
        [helper, 'com.hacrubin.hacbox.tun']
      ]) {
        await codesign(['--verify', '--strict', '--deep', '-R=identifier "' + id + '"', path])
      }
    }
    assert.equal(!!privilege.tunSupported, packaged, 'Network service package detection')
    assert.equal(!!privilege.winBridgeSupported, false, 'macOS does not include per-app proxying')
    if (!packaged) assert.equal(privilege.tunReady, false)
    if (!privilege.tunReady) {
      await assert.rejects(update({tunEnabled: true}), packaged ? /approve/ : /unavailable on macOS/)
    }
    assert.equal(privilege.winBridgeAvailable, false)
    await assert.rejects(update({winBridgeEnabled: true}), /unavailable on macOS/)
    console.log('macOS component discovery passed')
    await update({
      systemProxyEnabled: false, autoConnect: false, allowLan: false, bypassLanInCore: false,
      enableDnsRouting: false, enableFakeDns: false, mixedPort, outboundMode: 'DIRECT', sniffEnabled: false
    })
    const {profile} = await call('profile/save', {
      groupId: 1, name: 'loopback', protocol: 'HTTP', config: {protocol: 'HTTP', server: local, serverPort: relayPort}
    })
    await update({outboundMode: 'RULE', selectedProfileId: profile.id, selectedGroupId: 1})
    await call('profile/select', {profileId: profile.id})
    await call('rule/save', {name: 'fallback', enabled: true, ports: String(port), outbound: 'proxy'})
    const all = ['origin', 'origin', 'origin']
    const onlyCurl = ['origin', 'origin', 'relay']
    const cases = [
      ['port', {ports: String(port)}, all],
      ['name', {processNames: 'curl'}, onlyCurl],
      ['path', {processPaths: '/usr/bin/curl'}, onlyCurl],
      ['regex', {processPathRegexes: '(^|/)curl$'}, onlyCurl],
      ['node', {processNames: basename(process.execPath)}, ['relay', 'relay', 'origin']],
      ['any', {processPathRegexes: '.+'}, all]
    ]
    for (const [name, match, expected] of cases) {
      const state = await call('rule/save', {name: 'test-direct', enabled: true, ...match, outbound: 'direct'})
      const ruleId = state.rules.find(rule => rule.name === 'test-direct').id
      const config = await call('core/previewConfig')
      assert.ok(config.valid, config.error)
      assert.equal((await call('core/start')).status.state, 'RUNNING')
      const actual = await Promise.all([curl('http'), curl('socks5h'), nodeRequest()])
      assert.deepEqual(actual, expected, name + ' failed for curl HTTP, curl SOCKS5, Node HTTP')
      if (name === 'node') await checkDatagram(mixedPort, call)
      assert.equal((await call('core/stop')).status.state, 'STOPPED')
      assert.equal(existsSync(join(source, 'macos-proxy.json')), false)
      assert.equal(existsSync(join(data, 'Library', 'Application Support', 'HacBox', 'macos-proxy.json')), false)
      await call('rule/delete', {ruleId})
      console.log('macOS routing', name, actual.join(', '))
    }

    const bundles = await call('apps/bundles', {scope: 'tun', refresh: true})
    const editor = bundles.find(bundle => bundle.id === 'vscode')
    assert.ok(editor.installed && editor.detectedPaths.includes(app), 'renamed .app was missed')
    assert.ok(bundles.every(b => !b.processHints.some(p => p.endsWith('.exe'))))
    const sync = async (id, enable) => {
      const list = await call('apps/syncLocalTool', {id, scope: 'tun', enable})
      return list.find(bundle => bundle.id === id)
    }
    for (const {id, original, read} of tools) {
      assert.equal(bundles.find(b => b.id === id).syncActive, false, id)
      assert.equal(read(), original, 'resynced an unmanaged config for ' + id)
      assert.equal((await sync(id, true)).syncTarget, 'http://127.0.0.1:' + mixedPort, id)
    }
    // An explicit migration hands over ownership without rewriting tool values.
    const targetDir = join(data, 'migrated profile')
    mkdirSync(targetDir)
    copyFileSync(join(source, 'hacbox-state.json'), join(targetDir, 'hacbox-state.json'))
    assert.equal(await call('apps/migrateLocalTools', {targetDir}), true)
    const old = await call('apps/bundles', {scope: 'tun'})
    for (const {id} of tools) assert.equal(old.find(b => b.id === id)?.syncActive, false, id)
    await session.close()
    session = openCore(targetDir)
    const moved = await call('apps/bundles', {scope: 'tun'})
    for (const {id} of tools) {
      const tool = moved.find(b => b.id === id)
      assert.equal(tool?.syncActive, true, id)
      assert.equal(tool.syncTarget, 'http://127.0.0.1:' + mixedPort, id)
    }
    // Two fast changes must converge on the most recently committed port.
    await update({mixedPort: port})
    await update({mixedPort: relayPort})
    const changed = () => tools.every(({read}) => read().includes('http://127.0.0.1:' + relayPort))
    for (let i = 0; i < 100 && !changed(); i++) await delay(25)
    assert.ok(changed(), 'tool config did not follow the current port')
    for (const {id, original, read} of tools) {
      assert.ok(!read().includes('http://127.0.0.1:' + mixedPort), 'stale port in ' + id)
      assert.equal((await sync(id, false)).syncActive, false, id)
      assert.equal(read(), original, 'did not restore ' + id)
    }
    console.log('macOS bundle detection and Git, npm, pip and Cargo migration and restoration passed')
  } finally {
    await session.close()
  }
}

try {
  await check()
} finally {
  for (const server of [origin, relay, reservation]) {
    server.closeAllConnections()
    server.close()
  }
  rmSync(data, {force: true, recursive: true})
}
