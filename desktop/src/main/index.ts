import { existsSync } from 'node:fs'
import { join, resolve } from 'node:path'
import { app, BrowserWindow, nativeTheme, powerMonitor, shell } from 'electron'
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
let hiddenTrimTimer: ReturnType<typeof setTimeout> | null = null
let isQuitting = false
let quitCleanupStarted = false
let closeToTray = true

const DASHBOARD_PARTITION = 'singbox-dashboard'
const dashboardStatusGuard = new SnapshotVersionGuard()
let liveNativeDashboardPort = 0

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
  sysProxy
)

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
  win.on('hide', () => {
    if (hiddenTrimTimer) clearTimeout(hiddenTrimTimer)
    hiddenTrimTimer = setTimeout(() => {
      hiddenTrimTimer = null
      if (!win.isDestroyed() && !win.isVisible()) {
        void win.webContents.session.clearCache().catch(() => undefined)
      }
    }, 30_000)
  })
  win.on('show', () => {
    if (hiddenTrimTimer) {
      clearTimeout(hiddenTrimTimer)
      hiddenTrimTimer = null
    }
  })
  win.on('closed', () => {
    if (hiddenTrimTimer) {
      clearTimeout(hiddenTrimTimer)
      hiddenTrimTimer = null
    }
  })

  win.on('close', (e) => {
    if (!isQuitting && closeToTray) {
      e.preventDefault()
      win.hide()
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

app.on('second-instance', () => {
  if (mainWindow) {
    if (mainWindow.isMinimized()) mainWindow.restore()
    mainWindow.show()
    mainWindow.focus()
  }
})

app.whenReady().then(async () => {
  app.setAboutPanelOptions({
    applicationName: 'HacBox',
    applicationVersion: getAppVersion(),
    copyright: 'Copyright © 2026 hacrubin'
  })

  const updater = new DesktopUpdater(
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
    if (ev.method === 'event/coreDisconnected') {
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
      if (tray.updateState(snap)) {
        closeToTray = snap.settings.closeToTray
      }
    }
    if (ev.method === 'event/coreState' || ev.method === 'event/networkResumed' || ev.method === 'event/coreReconnected') {
      const forceProxyResync = ev.method === 'event/networkResumed'
      void core
        .call<StateSnapshot>('state/get')
        .then((snap) => {
          syncLiveDashboardStatus(snap.status)
          if (tray.updateState(snap)) {
            closeToTray = snap.settings.closeToTray
            if (forceProxyResync) {
              sysProxy.forceResync(snap)
            }
          }
        })
        .catch(() => undefined)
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
      try {
        const snap = await core.call<StateSnapshot>('state/get', {}, 4000)
        syncLiveDashboardStatus(snap.status)
        if (tray.updateState(snap)) {
          closeToTray = snap.settings.closeToTray
          sysProxy.forceResync(snap)
        }
      } catch {
        // ignore transient errors while daemon reloads
      }
    })()
  })

  mainWindow = createWindow()

  nativeTheme.on('updated', () => {
    syncWindowThemeBg(mainWindow)
  })

  let startMinimized = false
  try {
    await core.connect()
    const snap = await core.call<StateSnapshot>('state/get')
    syncLiveDashboardStatus(snap.status)
    closeToTray = snap.settings.closeToTray
    startMinimized = snap.settings.startMinimized
    syncWindowThemeBg(mainWindow, snap.settings.themeMode, snap.settings.pureBlackDark)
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

  mainWindow.once('ready-to-show', () => {
    if (!startMinimized) {
      mainWindow?.show()
    }
  })

  app.on('activate', () => {
    if (BrowserWindow.getAllWindows().length === 0) {
      mainWindow = createWindow()
      mainWindow.show()
    } else {
      mainWindow?.show()
      mainWindow?.focus()
    }
  })
})

app.on('before-quit', async (e) => {
  isQuitting = true
  if (!quitCleanupStarted) {
    quitCleanupStarted = true
    e.preventDefault()
    sysProxy.clearSync()
    tray.destroy()
    await core.shutdown()
    app.exit(0)
  }
})

app.on('window-all-closed', () => {
  if (process.platform !== 'darwin' && !closeToTray) {
    app.quit()
  }
})
