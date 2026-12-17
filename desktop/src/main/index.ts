import { existsSync } from 'node:fs'
import { join, resolve } from 'node:path'
import { app, BrowserWindow, nativeTheme, powerMonitor, shell } from 'electron'
import { LightweightController, type LightweightMode, type LightweightResult } from './lightweight'
import { CoreClient } from './core-client'
import { getAppVersion } from './app-version'
import { registerIpcHandlers } from './ipc'
import { UserSessionSysProxy } from './sysproxy'
import { TrayController } from './tray'
import { DesktopUpdater } from './updater'
import type { CoreStatus, StateSnapshot } from '../shared/types'
import { SnapshotVersionGuard } from '../shared/types'

app.setName('HacBox')
if (process.platform === 'win32') {
  app.setAppUserModelId('com.hacrubin.hacbox')
}

let mainWindow: BrowserWindow | null = null
let mainWindowPainted = false
let hiddenTrimTimer: ReturnType<typeof setTimeout> | null = null
let isQuitting = false
let quitCleanupStarted = false
let closeToTray = true
let autoCheckUpdate = true
let updater: DesktopUpdater
let windowReady = false
let showRequested = false
const forceShowOnLaunch = process.argv.includes('--show')
const lightweight = new LightweightController(enterLightweight)

const DASHBOARD_PARTITION = 'singbox-dashboard'
const dashboardStatusGuard = new SnapshotVersionGuard()
let liveNativeDashboardPort = 0

interface SnapshotRefresh {
  forceProxyResync: boolean
  timer?: ReturnType<typeof setTimeout>
}

let pendingRefresh: SnapshotRefresh | null = null

function syncLiveDashboardStatus(status: CoreStatus | null | undefined): void {
  if (!status || !dashboardStatusGuard.acceptStatus(status)) return
  if (
    status.state === 'RUNNING' &&
    status.nativeDashboardReady === true &&
    typeof status.activeNativePort === 'number' &&
    status.activeNativePort >= 1024 &&
    status.activeNativePort <= 65535
  ) {
    liveNativeDashboardPort = status.activeNativePort
  } else {
    liveNativeDashboardPort = 0
  }
}

function isAllowedDashboardUrl(raw: string, allowBlank = false): boolean {
  if (allowBlank && raw === 'about:blank') return true
  if (liveNativeDashboardPort <= 0) return false
  try {
    const parsed = new URL(raw)
    return (
      parsed.protocol === 'http:' &&
      parsed.hostname === '127.0.0.1' &&
      parsed.port === String(liveNativeDashboardPort) &&
      (parsed.pathname === '/dashboard' || parsed.pathname.startsWith('/dashboard/'))
    )
  } catch {
    return false
  }
}

const gotLock = app.requestSingleInstanceLock()
if (!gotLock) {
  app.quit()
}

const core = new CoreClient()
const sysProxy = new UserSessionSysProxy(() => core.coreBinaryPath)
const tray = new TrayController(
  core,
  () => mainWindow,
  () => {
    isQuitting = true
    app.quit()
  },
  showMainWindow,
  (snap) => {
    closeToTray = snap.settings.closeToTray
    autoCheckUpdate = snap.settings.autoCheckUpdate !== false
    const { themeMode, pureBlackDark } = snap.settings
    if (themeMode !== lastThemeMode || pureBlackDark !== lastPureBlackDark) {
      syncWindowThemeBg(mainWindow, themeMode, pureBlackDark)
    }
    lightweight.configure(snap.settings, snap.status.state === 'RUNNING')
    finishSnapshotRefresh(snap)
  },
  sysProxy
)

// A pushed snapshot or an IPC reply can satisfy the same refresh. Only a
// snapshot accepted by the tray's version guard may complete a pending resync.
function finishSnapshotRefresh(snap?: StateSnapshot): void {
  const refresh = pendingRefresh
  if (!refresh) return
  pendingRefresh = null
  if (refresh.timer) clearTimeout(refresh.timer)
  if (snap && refresh.forceProxyResync && !isQuitting) sysProxy.forceResync(snap)
}

function refreshCoreSnapshot(forceProxyResync = false): void {
  if (isQuitting) return
  const refresh: SnapshotRefresh = {
    forceProxyResync: forceProxyResync || Boolean(pendingRefresh?.forceProxyResync)
  }
  finishSnapshotRefresh()
  pendingRefresh = refresh

  // A status event can outlive the renderer. Retry here so a failed state/get
  // cannot leave a connected core in tray mode until the next settings change.
  const fetchSnapshot = async (delay: number): Promise<void> => {
    if (refresh !== pendingRefresh || isQuitting) return
    try {
      const snap = await core.call<StateSnapshot>('state/get', {}, 4000)
      if (refresh !== pendingRefresh || isQuitting) return
      if (tray.updateState(snap)) {
        syncLiveDashboardStatus(snap.status)
        return
      }
    } catch {
      // The core may still be reloading or restoring its transport.
    }
    if (refresh !== pendingRefresh || isQuitting) return
    refresh.timer = setTimeout(() => void fetchSnapshot(Math.min(delay * 2, 30_000)), delay)
  }
  void fetchSnapshot(1000)
}

function resolveWindowIcon(): string | undefined {
  const iconFile = process.platform === 'win32' ? 'icon.ico' : 'icon.png'
  const candidates = app.isPackaged
    ? [
        join(process.resourcesPath, 'icons', iconFile),
        join(process.resourcesPath, 'icons', 'icon.png')
      ]
    : [
        resolve(app.getAppPath(), 'build', iconFile),
        resolve(process.cwd(), 'build', iconFile),
        resolve(app.getAppPath(), 'build', 'icon.png')
      ]
  for (const c of candidates) {
    if (existsSync(c)) return c
  }
  return undefined
}

function resolveThemeBg(themeMode?: string, pureBlackDark?: boolean): string {
  const isDark =
    themeMode === 'DARK' || (themeMode !== 'LIGHT' && nativeTheme.shouldUseDarkColors)
  return isDark ? (pureBlackDark ? '#000000' : '#0A0A0B') : '#F3F4F8'
}

let lastThemeMode: string | undefined
let lastPureBlackDark: boolean | undefined

function syncWindowThemeBg(win: BrowserWindow | null, themeMode?: string, pureBlackDark?: boolean): void {
  if (themeMode !== undefined) lastThemeMode = themeMode
  if (pureBlackDark !== undefined) lastPureBlackDark = pureBlackDark
  if (!win || win.isDestroyed()) return
  win.setBackgroundColor(resolveThemeBg(lastThemeMode, lastPureBlackDark))
}

function createWindow(): BrowserWindow {
  const isMac = process.platform === 'darwin'

  const win = new BrowserWindow({
    width: 1120,
    height: 740,
    minWidth: 540,
    minHeight: 560,
    show: false,
    paintWhenInitiallyHidden: true,
    title: 'HacBox',
    icon: resolveWindowIcon(),
    backgroundColor: resolveThemeBg(lastThemeMode, lastPureBlackDark),
    frame: isMac,
    titleBarStyle: isMac ? 'hiddenInset' : 'hidden',
    trafficLightPosition: isMac ? { x: 18, y: 18 } : undefined,
    vibrancy: isMac ? 'sidebar' : undefined,
    visualEffectState: isMac ? 'active' : undefined,
    webPreferences: {
      preload: join(__dirname, '../preload/index.js'),
      contextIsolation: true,
      nodeIntegration: false,
      sandbox: false,
      webviewTag: true,
      backgroundThrottling: true
    }
  })

  // Restrict embedded <webview> strictly to the live core-verified sing-box dashboard origin
  // in an in-memory (non-persistent) partition with full sandbox isolation.
  win.webContents.on('will-attach-webview', (event, webPreferences, params) => {
    delete webPreferences.preload
    webPreferences.nodeIntegration = false
    webPreferences.contextIsolation = true
    webPreferences.sandbox = true
    webPreferences.webSecurity = true
    if (params.partition !== DASHBOARD_PARTITION || !isAllowedDashboardUrl(params.src || '', false)) {
      event.preventDefault()
    }
  })

  win.on('maximize', () => win.webContents.send('hacbox:windowState', true))
  win.on('unmaximize', () => win.webContents.send('hacbox:windowState', false))
  win.on('minimize', () => {
    if (!isQuitting) lightweight.setHidden(true)
  })
  win.on('restore', () => lightweight.setHidden(false))
  win.on('hide', () => {
    if (!isQuitting) lightweight.setHidden(true)
    if (hiddenTrimTimer) clearTimeout(hiddenTrimTimer)
    hiddenTrimTimer = setTimeout(() => {
      hiddenTrimTimer = null
      if (!win.isDestroyed() && !win.isVisible()) {
        void win.webContents.session.clearCache().catch(() => undefined)
      }
    }, 30_000)
  })
  win.on('show', () => {
    lightweight.setHidden(win.isMinimized())
    if (hiddenTrimTimer) {
      clearTimeout(hiddenTrimTimer)
      hiddenTrimTimer = null
    }
  })
  win.on('closed', () => {
    if (mainWindow === win) {
      mainWindow = null
      mainWindowPainted = false
      // macOS keeps the application alive even when close doesn't emit hide.
      if (isMac && !isQuitting) lightweight.setHidden(true)
    }
    if (hiddenTrimTimer) {
      clearTimeout(hiddenTrimTimer)
      hiddenTrimTimer = null
    }
  })

  win.on('close', (e) => {
    if (isQuitting) return
    if (closeToTray) {
      e.preventDefault()
      win.hide()
    } else if (!isMac) {
      // An explicit close still quits, even from a minimized taskbar window.
      e.preventDefault()
      app.quit()
    }
  })

  if (!app.isPackaged && process.env['ELECTRON_RENDERER_URL']) {
    void win.loadURL(process.env['ELECTRON_RENDERER_URL'])
  } else {
    void win.loadFile(join(__dirname, '../renderer/index.html'))
  }

  return win
}

app.on('web-contents-created', (_event, contents) => {
  if (contents.getType() !== 'webview') return
  contents.setWindowOpenHandler(({ url }) => {
    if (/^https?:\/\//i.test(url)) {
      void shell.openExternal(url)
    }
    return { action: 'deny' }
  })
  contents.on('will-navigate', (event, url) => {
    if (!isAllowedDashboardUrl(url, true)) {
      event.preventDefault()
      if (/^https:\/\//i.test(url)) {
        void shell.openExternal(url)
      }
    }
  })
  contents.on('will-redirect', (event, url) => {
    if (!isAllowedDashboardUrl(url, false)) {
      event.preventDefault()
    }
  })
})

function showMainWindow(): void {
  if (isQuitting) return
  showRequested = true
  lightweight.setHidden(false)
  if (!windowReady) return
  if (!mainWindow || mainWindow.isDestroyed()) {
    mainWindowPainted = false
    mainWindow = createWindow()
    const win = mainWindow
    win.once('ready-to-show', () => {
      if (mainWindow !== win) return
      mainWindowPainted = true
      if (!isQuitting && !lightweight.isHidden()) {
        win.show()
        win.focus()
      }
    })
    return
  }
  // Wait for the initial paint so rapid tray clicks during cold start do not flash a blank frame.
  if (!mainWindowPainted) return
  if (mainWindow.isMinimized()) mainWindow.restore()
  mainWindow.show()
  mainWindow.focus()
}

async function enterLightweight(mode: LightweightMode, current: () => boolean): Promise<LightweightResult> {
  const idle = () =>
    current() &&
    !isQuitting &&
    (!mainWindow?.isVisible() || mainWindow.isMinimized()) &&
    !tray.isMenuOpen() &&
    !updater.isPackageBusy()
  if (!idle()) return 'busy'

  if (mainWindow) {
    // Destroying a renderer does not run React's cleanup hooks.
    mainWindow.destroy()
    await core.call('logs/setStream', { enabled: false }, 2500).catch(() => undefined)
  }
  if (mode === 'TRAY') return 'done'
  if (!idle()) return 'busy'

  const snap = await core.call<StateSnapshot>('state/get', {}, 4000)
  if (!idle()) return 'busy'
  if (!tray.updateState(snap) || !current() || snap.status.state !== 'RUNNING') return 'blocked'
  if (!(await sysProxy.readyForBackground(snap)) || pendingRefresh) return 'blocked'
  if (!idle()) return 'busy'
  if (!(await core.prepareBackground())) return 'blocked'
  if (!idle() || pendingRefresh || !core.detachBackground()) {
    core.cancelBackground()
    return idle() ? 'blocked' : 'busy'
  }

  // Normal Quit stops the daemon and clears WinINet. Only the explicit
  // core-only handoff leaves both running for the next desktop launch.
  isQuitting = true
  tray.destroy()
  app.exit(0)
  return 'done'
}

app.on('second-instance', showMainWindow)

app.whenReady().then(async () => {
  if (!gotLock) return
  app.setAboutPanelOptions({
    applicationName: 'HacBox',
    applicationVersion: getAppVersion(),
    copyright: 'Copyright © 2026 hacrubin'
  })

  updater = new DesktopUpdater(
    core,
    () => mainWindow,
    () => {
      isQuitting = true
      app.quit()
    }
  )

  registerIpcHandlers(
    core,
    () => mainWindow,
    tray,
    updater,
    (snap) => {
      syncLiveDashboardStatus(snap.status)
    },
    () => {
      dashboardStatusGuard.reset()
      liveNativeDashboardPort = 0
    }
  )
  tray.init()

  core.on('event', (ev: { method: string; params: unknown }) => {
    if (isQuitting) return
    if (ev.method === 'event/coreDisconnected') {
      finishSnapshotRefresh()
      tray.resetSnapshotGuard()
      dashboardStatusGuard.reset()
      liveNativeDashboardPort = 0
    } else if (ev.method === 'event/coreReconnected') {
      tray.resetSnapshotGuard()
      dashboardStatusGuard.reset()
    }
    if (ev.method === 'event/coreState') {
      const status = ev.params as CoreStatus
      tray.observeStatusVersion(status)
      syncLiveDashboardStatus(status)
    }
    if (ev.method === 'event/stateSync' && ev.params && typeof ev.params === 'object') {
      const snap = ev.params as StateSnapshot
      syncLiveDashboardStatus(snap.status)
      tray.updateState(snap)
    }
    if (ev.method === 'event/coreState' || ev.method === 'event/networkResumed' || ev.method === 'event/coreReconnected') {
      refreshCoreSnapshot(ev.method === 'event/networkResumed')
    }
    if (mainWindow && !mainWindow.isDestroyed()) {
      // Keep the renderer asleep while hidden to tray by skipping high-frequency telemetry ticks;
      // stateSync/coreState/urlTestResult still pass through and LogsPage re-hydrates on show.
      const isTelemetry = ev.method === 'event/stats' || ev.method === 'event/log'
      if (!isTelemetry || mainWindow.isVisible()) {
        mainWindow.webContents.send('hacbox:coreEvent', ev)
      }
    }
  })

  powerMonitor.on('suspend', () => {
    void core.call('core/powerEvent', { event: 'suspend', source: 'electron' }, 3000).catch(() => undefined)
  })

  powerMonitor.on('resume', () => {
    void (async () => {
      try {
        await core.call('ping', {}, 2500)
      } catch {
        try {
          await core.reconnect()
        } catch {
          return
        }
      }
      await core.call('core/powerEvent', { event: 'resume', source: 'electron' }, 5000).catch(() => undefined)
      refreshCoreSnapshot(true)
    })()
  })

  nativeTheme.on('updated', () => {
    syncWindowThemeBg(mainWindow)
  })

  let startMinimized = false
  try {
    await core.connect()
    const snap = await core.call<StateSnapshot>('state/get').catch((err) => {
      refreshCoreSnapshot()
      throw err
    })
    syncLiveDashboardStatus(snap.status)
    // A manual relaunch or post-update restart must restore the window even with silent startup enabled.
    const resuming =
      snap.settings.autoLightweight &&
      snap.settings.lightweightMode === 'CORE' &&
      snap.status.state === 'RUNNING'
    startMinimized = snap.settings.startMinimized && !resuming && !forceShowOnLaunch
    tray.updateState(snap)
    if (
      snap.settings.autoConnect &&
      snap.status.state === 'STOPPED' &&
      (snap.profiles?.length ?? 0) > 0 &&
      !core.isStaleServiceSkipped()
    ) {
      void core.call('core/start').catch(() => undefined)
    }
  } catch (err) {
    console.error('[main] failed to connect hacbox-core:', err)
  }

  windowReady = true
  if (!startMinimized || showRequested) {
    showMainWindow()
  } else {
    // The tray and core already handle background work. Use the same first-show
    // path as restoring from tray-only mode, without starting an unseen renderer.
    lightweight.setHidden(true)

    // App.tsx normally schedules this check. Let it take over if the user
    // opens the window first. DesktopUpdater shares the in-flight check and cooldown.
    if (autoCheckUpdate) {
      setTimeout(() => {
        if (!isQuitting && !showRequested && autoCheckUpdate) {
          void updater.check({ silent: true }).catch(() => undefined)
        }
      }, 2500)
    }
  }

  app.on('activate', showMainWindow)
})

app.on('before-quit', async (e) => {
  isQuitting = true
  finishSnapshotRefresh()
  lightweight.setHidden(false)
  if (!quitCleanupStarted) {
    quitCleanupStarted = true
    e.preventDefault()
    // Stop the renderer's polling before closing its RPC transport.
    mainWindow?.destroy()
    sysProxy.clearSync()
    tray.destroy()
    await core.shutdown()
    app.exit(0)
  }
})

app.on('window-all-closed', () => {
  if (process.platform !== 'darwin' && !closeToTray && !lightweight.isHidden() && !isQuitting) {
    app.quit()
  }
})
