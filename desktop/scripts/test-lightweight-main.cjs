// Run with node scripts/test-lightweight-main.cjs. Exercise the main process
// and tray revision guard without opening Electron or changing the system proxy.
const assert = require('node:assert/strict')
const { EventEmitter } = require('node:events')
const fs = require('node:fs')
const path = require('node:path')
const { test } = require('node:test')
const { setImmediate: flush } = require('node:timers/promises')
const vm = require('node:vm')
const ts = require('typescript')

function compile(name) {
  const source = fs.readFileSync(path.join(__dirname, '../src/main', name + '.ts'), 'utf8')
  return new vm.Script(ts.transpile(source, { module: ts.ModuleKind.CommonJS, target: ts.ScriptTarget.ES2022 }))
}

const types = compile('../shared/types')
const main = compile('index')
const lightweight = compile('lightweight')
const tray = compile('tray')
const trayState = compile('../shared/tray-state')

async function fixture(state = 'RUNNING', overrides = {}, argv = []) {
  let now = 0
  const timers = new Set()
  const events = []
  const settings = {
    autoLightweight: true,
    lightweightMode: 'CORE',
    lightweightDelaySec: 60,
    autoCheckUpdate: false,
    ...overrides
  }
  const snapshot = (state, revision = 1, settingsOverride = {}) => ({
    settings: { ...settings, ...settingsOverride },
    profiles: [{ id: 1 }],
    status: { state, statusRevision: revision }
  })
  const app = Object.assign(new EventEmitter(), {
    isPackaged: true,
    setName() {},
    setAppUserModelId() {},
    setAboutPanelOptions() {},
    requestSingleInstanceLock: () => true,
    whenReady: () => Promise.resolve(),
    exit: () => events.push('exit')
  })
  const sentMessages = []
  let consumePendingRouteFn = null
  const win = Object.assign(new EventEmitter(), {
    webContents: Object.assign(new EventEmitter(), {
      send(channel, payload) {
        sentMessages.push({ channel, payload })
      }
    }),
    loadFile: () => Promise.resolve().then(() => win.emit('ready-to-show')),
    isDestroyed: () => false,
    isVisible: () => true,
    isMinimized: () => false,
    restore() {
      win.isMinimized = () => false
      win.emit('restore')
    },
    show() { win.emit('show') },
    focus() {},
    destroy() {
      events.push('destroy')
      win.emit('closed')
    }
  })
  const core = Object.assign(new EventEmitter(), {
    connect: async () => {},
    isStaleServiceSkipped: () => false,
    shutdown: async () => {},
    call: async (method) => {
      if (method === 'core/start') events.push('start')
      return method === 'state/get' ? core.read() : true
    },
    read: () => snapshot(state),
    prepareBackground: async () => true,
    cancelBackground: () => events.push('cancel'),
    detachBackground: () => true
  })
  const updater = {
    busy: false,
    checks: 0,
    triggers: [],
    clearedRetries: 0,
    state: { phase: 'IDLE', hasUpdate: false, release: null },
    onStateChange: null,
    getState: () => updater.state,
    clearPendingAutoRetries: () => { updater.clearedRetries++ },
    isPackageBusy: () => updater.busy,
    async check(opts) {
      assert.equal(opts.silent, true)
      updater.checks++
      updater.triggers.push(opts.trigger || 'startup')
    }
  }
  let capturedTray = null
  const mocks = {
    electron: {
      app,
      BrowserWindow: function () {
        if (settings.startMinimized) events.push('window')
        return win
      },
      nativeTheme: new EventEmitter(),
      powerMonitor: new EventEmitter()
    },
    'node:fs': { existsSync: () => false },
    './app-version': { getAppVersion: () => '1.0.0' },
    './core-client': { CoreClient: function () { return core } },
    './ipc': {
      registerIpcHandlers(_core, _getWin, trayInstance, _updater, _onSnap, _onReset, consumePending) {
        capturedTray = trayInstance
        consumePendingRouteFn = consumePending
      }
    },
    './sysproxy': {
      UserSessionSysProxy: class {
        clearSync() {}
        cancelPending() {}
        syncFromSnapshot() {}
        forceResync() { events.push('resync') }
        async readyForBackground() { return true }
      }
    },
    './updater': {
      DesktopUpdater: function (_core, _getWin, _onQuit, onStateChange) {
        updater.onStateChange = onStateChange
        return updater
      }
    }
  }
  function load(script) {
    const exports = {}
    script.runInNewContext({
      exports, __dirname,
      process: { platform: 'win32', argv, resourcesPath: '.', env: {} },
      require: (name) => mocks[name] || require(name),
      performance: { now: () => now },
      setTimeout(fn, ms) {
        const timer = { fn, due: now + ms }
        timers.add(timer)
        return timer
      },
      clearTimeout: (timer) => timers.delete(timer)
    })
    return exports
  }
  mocks['../shared/types'] = load(types)
  mocks['./lightweight'] = load(lightweight)
  mocks['../shared/tray-state'] = load(trayState)
  mocks['./tray'] = load(tray)
  mocks['./tray'].TrayController.prototype.init = () => {}
  load(main)
  await flush()
  if (!settings.startMinimized) {
    win.isMinimized = () => true
    win.emit('minimize')
  }

  async function advance(ms) {
    const until = now + ms
    while (timers.size) {
      const next = [...timers].sort((a, b) => a.due - b.due)[0]
      if (next.due > until) break
      timers.delete(next)
      now = next.due
      await next.fn()
      await flush()
    }
    now = until
  }
  async function emit(method, params) {
    core.emit('event', { method: 'event/' + method, params })
    await flush()
  }
  return {
    advance,
    app,
    core,
    emit,
    events,
    powerMonitor: mocks.electron.powerMonitor,
    sentMessages,
    snapshot,
    timers,
    tray: capturedTray,
    updater,
    win,
    consumePendingRoute: () => consumePendingRouteFn?.()
  }
}

test('silent startup connects without a renderer and opens once on demand', async () => {
  const { app, events, advance, win } = await fixture('STOPPED', { startMinimized: true, autoConnect: true })
  assert.deepEqual(events, ['start'])
  let releaseReady
  let showCalls = 0
  win.loadFile = () => new Promise((resolve) => { releaseReady = resolve })
  win.show = () => {
    showCalls++
    win.emit('show')
  }
  await advance(59000)
  // Rapid second open before ready-to-show must not flash an unpainted window.
  app.emit('second-instance')
  app.emit('activate')
  assert.equal(showCalls, 0)
  win.emit('ready-to-show')
  releaseReady()
  await flush()
  assert.equal(showCalls, 1)
  await advance(60000)
  assert.deepEqual(events, ['start', 'window'])
})

test('main process schedules startup, proxy-connected, foreground, resume and 24h update checks', async () => {
  const silent = await fixture('STOPPED', { startMinimized: true, autoCheckUpdate: true, autoLightweight: false })
  await silent.advance(2499)
  assert.equal(silent.updater.checks, 0)
  await silent.advance(1)
  assert.deepEqual(silent.updater.triggers, ['startup'])

  // Connecting proxy triggers proxy_connected 3s later
  await silent.emit('stateSync', silent.snapshot('RUNNING', 2, { outboundMode: 'RULE' }))
  await silent.advance(2999)
  assert.equal(silent.updater.triggers.length, 1)
  await silent.advance(1)
  assert.deepEqual(silent.updater.triggers, ['startup', 'proxy_connected'])

  // Switching to DIRECT cancels a pending proxy_connected retry and clears queued retries in updater
  const clearedBefore = silent.updater.clearedRetries
  await silent.emit('stateSync', silent.snapshot('STOPPED', 3, { outboundMode: 'RULE' }))
  await silent.emit('stateSync', silent.snapshot('RUNNING', 4, { outboundMode: 'RULE' }))
  await silent.advance(1000)
  await silent.emit('stateSync', silent.snapshot('RUNNING', 5, { outboundMode: 'DIRECT' }))
  await silent.advance(3000)
  assert.equal(silent.updater.triggers.length, 2)
  assert.ok(silent.updater.clearedRetries > clearedBefore)

  // Resume from sleep triggers resume check 3s later
  silent.powerMonitor.emit('resume')
  await flush()
  await silent.advance(3000)
  assert.deepEqual(silent.updater.triggers, ['startup', 'proxy_connected', 'resume'])

  // 24h idle triggers periodic check
  await silent.advance(24 * 60 * 60 * 1000)
  assert.ok(silent.updater.triggers.includes('periodic'))

  // Disabling autoCheckUpdate clears all update timers and pending retries
  const clearedBeforeDisable = silent.updater.clearedRetries
  await silent.emit('stateSync', silent.snapshot('RUNNING', 6, { autoCheckUpdate: false }))
  assert.equal(silent.timers.size, 0)
  assert.equal(silent.updater.clearedRetries, clearedBeforeDisable + 1)

  const disabled = await fixture('STOPPED', { startMinimized: true, autoCheckUpdate: false, autoLightweight: false })
  await disabled.advance(3000)
  assert.equal(disabled.updater.checks, 0)
  assert.equal(disabled.timers.size, 0)

  // Windowed startup also runs via main and foreground restore past grace triggers foreground check
  const windowed = await fixture('STOPPED', { startMinimized: false, autoCheckUpdate: true, autoLightweight: false })
  await windowed.advance(2500)
  assert.deepEqual(windowed.updater.triggers, ['startup'])
  await windowed.advance(3000)
  windowed.win.isMinimized = () => false
  windowed.win.emit('restore')
  await flush()
  assert.deepEqual(windowed.updater.triggers, ['startup', 'foreground'])
  windowed.app.emit('before-quit', { preventDefault() {} })
  await flush()
  assert.equal(windowed.timers.size, 0)
})

test('tray openUpdates navigates directly on painted windows and queues pending route on cold windows', async () => {
  const cold = await fixture('STOPPED', { startMinimized: true, autoCheckUpdate: false, autoLightweight: false })
  cold.updater.onStateChange({
    phase: 'IDLE',
    hasUpdate: true,
    release: { latestVersion: '0.2.9' }
  })
  assert.equal(cold.tray.getMenuState().updateAvailable.version, '0.2.9')
  assert.equal(cold.tray.getMenuState().updateAvailable.ready, false)
  await cold.tray.performAction({ type: 'openUpdates' })
  assert.equal(cold.consumePendingRoute(), 'updates')
  assert.equal(cold.consumePendingRoute(), null)

  // Dismissing the version hides the tray notice immediately
  await cold.emit('stateSync', cold.snapshot('STOPPED', 2, { dismissedUpdateVersion: '0.2.9' }))
  assert.equal(cold.tray.getMenuState().updateAvailable, null)

  // Hot painted window receives direct IPC navigation message
  const hot = await fixture('STOPPED', { startMinimized: false, autoCheckUpdate: false, autoLightweight: false })
  await hot.tray.performAction({ type: 'openUpdates' })
  assert.ok(hot.sentMessages.some((m) => m.channel === 'hacbox:navigate' && m.payload === 'updates'))

  // Renderer consumes empty pending route BEFORE ready-to-show, then tray openUpdates fires before ready-to-show -> must deliver immediately.
  const race = await fixture('STOPPED', { startMinimized: true, autoCheckUpdate: false, autoLightweight: false })
  let finishLoad
  race.win.loadFile = () => new Promise((resolve) => { finishLoad = resolve })
  race.app.emit('activate')
  assert.equal(race.consumePendingRoute(), null)
  await race.tray.performAction({ type: 'openUpdates' })
  assert.ok(race.sentMessages.some((m) => m.channel === 'hacbox:navigate' && m.payload === 'updates'))
  assert.equal(race.consumePendingRoute(), null)
  race.win.emit('ready-to-show')
  finishLoad()
  await flush()
})

test('silent startup still hands off when the core starts while hidden', async () => {
  const { core, events, emit, snapshot, advance } = await fixture('STOPPED', { startMinimized: true })
  await advance(30000)
  core.read = () => snapshot('RUNNING', 2)
  await emit('stateSync', core.read())
  await advance(29999)
  assert.deepEqual(events, [])
  await advance(1)
  assert.deepEqual(events, ['exit'])
})

test('explicit show and core-only resume override silent startup', async () => {
  const forced = await fixture('STOPPED', { startMinimized: true }, ['--show'])
  const resumed = await fixture('RUNNING', { startMinimized: true })
  assert.deepEqual(forced.events, ['window'])
  assert.deepEqual(resumed.events, ['window'])
})

test('restoring a window during package work cancels its retry', async () => {
  const { advance, events, updater, win } = await fixture()
  updater.busy = true
  await advance(60000)
  win.isMinimized = () => false
  win.emit('restore')
  updater.busy = false
  await advance(90000)
  assert.deepEqual(events, [])
  win.isMinimized = () => true
  win.emit('minimize')
  await advance(59999)
  assert.deepEqual(events, [])
  await advance(1)
  assert.deepEqual(events, ['destroy', 'exit'])
})

test('a retry can promote a released tray to core only without another settings change', async () => {
  const { advance, core, emit, events, snapshot, timers } = await fixture('STOPPED')
  await advance(60000)
  assert.deepEqual(events, ['destroy'])
  assert.equal(timers.size, 0)

  core.read = () => { throw new Error('reloading') }
  await emit('coreState', snapshot('RUNNING', 3).status)
  core.read = () => snapshot('STOPPED', 2)
  await advance(1000)
  assert.deepEqual(events, ['destroy'], 'stale snapshots must not complete a refresh')
  core.read = () => snapshot('RUNNING', 3)
  await advance(2000)
  assert.deepEqual(events, ['destroy', 'exit'])
  assert.equal(timers.size, 0)
})

test('a failed refresh backs off, and quitting cancels both deadlines', async () => {
  const { advance, app, core, emit, events, snapshot, timers } = await fixture('STOPPED')
  let reads = 0
  core.read = () => {
    reads++
    throw new Error('temporarily unavailable')
  }
  await emit('coreState', snapshot('RUNNING', 2).status)
  await advance(32000)
  assert.equal(reads, 6, 'expected reads at seconds 0, 1, 3, 7, 15 and 31')
  assert.equal(timers.size, 2)
  app.emit('before-quit', { preventDefault() {} })
  await flush()
  assert.equal(timers.size, 0)
  assert.deepEqual(events, ['destroy', 'exit'])
})

test('a pushed snapshot completes a pending network resync exactly once', async () => {
  const { advance, core, emit, events, snapshot, timers } = await fixture()
  core.read = () => { throw new Error('reloading') }
  await emit('networkResumed')
  await emit('coreState', snapshot('RUNNING', 2).status)
  await emit('stateSync', snapshot('RUNNING', 2))
  assert.equal(timers.size, 1, 'only the lightweight deadline should remain')
  core.read = () => snapshot('RUNNING', 2)
  await advance(60000)
  assert.deepEqual(events, ['resync', 'destroy', 'exit'])
})

test('reconnect checks the proxy once and ignores a late reply from the previous transport', async () => {
  const { advance, core, emit, events, snapshot } = await fixture()
  let release
  core.read = () => new Promise((resolve) => { release = resolve })
  await emit('networkResumed')
  await emit('coreDisconnected')
  core.read = () => snapshot('RUNNING', 2)
  await emit('coreReconnected')
  release(snapshot('STOPPED', 3))
  await flush()
  await advance(60000)
  assert.deepEqual(events, ['resync', 'destroy', 'exit'])
})

test('package work blocks both window release and the final core handoff', async () => {
  const { advance, core, events, updater } = await fixture()
  updater.busy = true
  await advance(60000)
  assert.deepEqual(events, [])
  updater.busy = false
  core.prepareBackground = async () => {
    updater.busy = true
    return true
  }
  await advance(3000)
  assert.deepEqual(events, ['destroy', 'cancel'])
  updater.busy = false
  core.prepareBackground = async () => true
  await advance(3000)
  assert.deepEqual(events, ['destroy', 'cancel', 'exit'])
})

test('a persistently blocked handoff backs off without losing the next connection', async () => {
  const { advance, core, emit, events, snapshot, updater } = await fixture()
  let attempts = 0
  core.prepareBackground = async () => {
    attempts++
    return false
  }
  updater.busy = true
  await advance(60000)
  assert.equal(attempts, 0)
  updater.busy = false
  await advance(3000)
  assert.equal(attempts, 1, 'waiting for an update must not count as a failed handoff')
  for (const delay of [3, 6, 12, 24, 48, 60, 60]) {
    const before = attempts
    await advance(delay * 1000 - 1)
    assert.equal(attempts, before)
    await advance(1)
    assert.equal(attempts, before + 1)
  }
  assert.deepEqual(events, ['destroy'])
  core.read = () => snapshot('STOPPED', 2)
  await emit('coreState', snapshot('STOPPED', 2).status)
  await advance(1)
  core.prepareBackground = async () => true
  core.read = () => snapshot('RUNNING', 3)
  await emit('coreState', snapshot('RUNNING', 3).status)
  await advance(1)
  assert.deepEqual(events, ['destroy', 'exit'])
})

test('Windows query-session-end is non-destructive and session-end clears proxy in windowed and windowless modes', async () => {
  async function sessionFixture(startMinimized) {
    const log = []
    let guardWin = null
    let mainWin = null
    const app = Object.assign(new EventEmitter(), {
      isPackaged: true,
      setName() {},
      setAppUserModelId() {},
      setAboutPanelOptions() {},
      requestSingleInstanceLock: () => true,
      whenReady: () => Promise.resolve(),
      exit: () => log.push('exit')
    })
    const makeBaseWin = () => {
      let destroyed = false
      const w = Object.assign(new EventEmitter(), {
        isDestroyed: () => destroyed,
        destroy() {
          destroyed = true
          w.emit('closed')
        }
      })
      return w
    }
    const core = Object.assign(new EventEmitter(), {
      coreBinaryPath: 'fixture-core',
      dataDir: 'fixture-data',
      connect: async () => {},
      isStaleServiceSkipped: () => false,
      shutdown: async () => { log.push('shutdown') },
      call: async (method) => (method === 'state/get' ? {
        settings: { startMinimized, autoConnect: false, autoLightweight: false, systemProxyEnabled: true, mixedPort: 7890 },
        profiles: [{ id: 1 }],
        status: { state: 'RUNNING', statusRevision: 1 }
      } : true),
      prepareBackground: async () => true,
      cancelBackground() {},
      detachBackground: () => true
    })
    const mocks = {
      electron: {
        app,
        BaseWindow: function () {
          guardWin = makeBaseWin()
          log.push('baseWindow')
          return guardWin
        },
        BrowserWindow: function () {
          mainWin = Object.assign(makeBaseWin(), {
            webContents: Object.assign(new EventEmitter(), { send() {} }),
            loadFile: () => Promise.resolve().then(() => mainWin.emit('ready-to-show')),
            isVisible: () => true,
            isMinimized: () => false,
            show() {},
            focus() {}
          })
          log.push('browserWindow')
          return mainWin
        },
        nativeTheme: new EventEmitter(),
        powerMonitor: new EventEmitter()
      },
      'node:fs': { existsSync: () => false },
      './app-version': { getAppVersion: () => '1.0.0' },
      './core-client': { CoreClient: function () { return core } },
      './ipc': { registerIpcHandlers() {} },
      './sysproxy': {
        UserSessionSysProxy: class {
          clearSync() { log.push('clearSync') }
          cancelPending() {}
          syncFromSnapshot() {}
          forceResync() {}
          recoverStale() { log.push('recoverStale') }
          async readyForBackground() { return true }
        }
      },
      './updater': {
        DesktopUpdater: function () {
          return { getState: () => ({ phase: 'IDLE', hasUpdate: false, release: null }), clearPendingAutoRetries() {}, isPackageBusy: () => false }
        }
      }
    }
    function loadMod(script) {
      const exports = {}
      script.runInNewContext({
        exports, __dirname,
        process: { platform: 'win32', argv: [], resourcesPath: '.', env: {} },
        require: (name) => mocks[name] || require(name),
        performance: { now: () => 0 },
        setTimeout: () => ({}),
        clearTimeout: () => {}
      })
      return exports
    }
    mocks['../shared/types'] = loadMod(types)
    mocks['./lightweight'] = loadMod(lightweight)
    mocks['../shared/tray-state'] = loadMod(trayState)
    mocks['./tray'] = loadMod(tray)
    mocks['./tray'].TrayController.prototype.init = () => {}
    loadMod(main)
    await flush()
    return { log, guardWin, mainWin }
  }

  // 1. Windowed mode: query-session-end (cancelled shutdown) does NOT clear; session-end clears strictly once.
  const windowed = await sessionFixture(false)
  assert.ok(windowed.mainWin)
  windowed.mainWin.emit('query-session-end', { preventDefault() {} })
  await flush()
  assert.equal(windowed.log.filter((x) => x === 'clearSync').length, 0)
  assert.equal(windowed.log.filter((x) => x === 'shutdown').length, 0)
  windowed.mainWin.emit('session-end', {})
  windowed.guardWin.emit('session-end', {})
  await flush()
  assert.deepEqual(
    windowed.log.filter((x) => x === 'clearSync' || x === 'shutdown'),
    ['clearSync', 'shutdown']
  )

  // 2. Windowless silent startup: zero BrowserWindow created, yet BaseWindow guard catches session-end.
  const silent = await sessionFixture(true)
  assert.equal(silent.mainWin, null)
  assert.ok(silent.guardWin)
  assert.equal(silent.log.includes('browserWindow'), false)
  silent.guardWin.emit('query-session-end', { preventDefault() {} })
  assert.equal(silent.log.includes('clearSync'), false)
  silent.guardWin.emit('session-end', {})
  await flush()
  assert.deepEqual(
    silent.log.filter((x) => x === 'clearSync' || x === 'shutdown'),
    ['clearSync', 'shutdown']
  )
})
