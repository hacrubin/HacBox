import { appendFile, existsSync } from 'node:fs'
import { join, resolve } from 'node:path'
import { app, BrowserWindow, Menu, nativeImage, screen, Tray, type Rectangle } from 'electron'
import type { CoreClient } from './core-client'
import type { UserSessionSysProxy } from './sysproxy'
import type { OutboundMode, StateSnapshot, SystemProxyCheck } from '../shared/types'
import { buildTrayState, type TrayMenuState, type TrayUpdateNotice } from '../shared/tray-state'

// Preserve the full settings for updates, but release the rest of the core snapshot.
type TraySnapshot = Pick<StateSnapshot, 'settings' | 'status' | 'serverInstanceId' | 'snapshotRevision'> & {
  menu: TrayMenuState
}

export type TrayActionPayload =
  | { type: 'showMain' }
  | { type: 'openUpdates' }
  | { type: 'toggleCore' }
  | { type: 'setMode'; mode: OutboundMode }
  | { type: 'selectProfile'; profileId: number }
  | { type: 'toggleFlag'; key: 'systemProxyEnabled' | 'tunEnabled' | 'winBridgeEnabled' }
  | { type: 'quit' }

export class TrayController {
  private tray: Tray | null = null
  private popup: BrowserWindow | null = null
  private popupLoaded = false
  private popupMeasured = false
  private nativeMenuOpen = false
  private pendingShow = false
  private popupShownAt = 0
  private clickId = 0
  private blurTimer: ReturnType<typeof setTimeout> | null = null
  private readyTimer: ReturnType<typeof setTimeout> | null = null
  private idleDestroyTimer: ReturnType<typeof setTimeout> | null = null
  private lastAnchor: { x: number; y: number } | null = null
  private popupSize = { width: 184, height: 296 }

  private lastSnapshot: TraySnapshot | null = null
  private lastSnapshotRevision = 0
  private hasSeenVersionedSnapshot = false
  private lastServerInstanceId = ''
  private previousServerInstanceId = ''
  private retiredInstanceIds = new Set<string>()
  private updateInfo: { hasUpdate: boolean; version: string; ready: boolean } | null = null

  private static readonly POPUP_READY_TIMEOUT_MS = 5_000
  private static readonly POPUP_OPENING_MS = 200
  private static readonly POPUP_BLUR_RECHECK_MS = 90
  private static readonly POPUP_IDLE_DESTROY_MS = 20_000
  private static readonly MAX_RETIRED_INSTANCES = 32

  constructor(
    private readonly core: CoreClient,
    private readonly getWindow: () => BrowserWindow | null,
    private readonly onQuit: () => void,
    private readonly showMain: () => void,
    private readonly onSnapshot: (snapshot: StateSnapshot) => void,
    private readonly sysProxy?: UserSessionSysProxy,
    private readonly onOpenUpdates?: () => void
  ) {}

  private resolveUpdateNotice(settings?: StateSnapshot['settings']): TrayUpdateNotice | null {
    const info = this.updateInfo
    if (!info || !info.hasUpdate || !info.version) return null
    if (settings?.dismissedUpdateVersion && settings.dismissedUpdateVersion === info.version) {
      return null
    }
    return { version: info.version, ready: info.ready }
  }

  public setUpdateState(info: { hasUpdate: boolean; version: string; ready: boolean } | null): void {
    this.updateInfo = info
    if (!this.lastSnapshot) return
    const nextNotice = this.resolveUpdateNotice(this.lastSnapshot.settings)
    const prevNotice = this.lastSnapshot.menu.updateAvailable || null
    if (prevNotice?.version === nextNotice?.version && Boolean(prevNotice?.ready) === Boolean(nextNotice?.ready)) {
      return
    }
    const menu: TrayMenuState = { ...this.lastSnapshot.menu, updateAvailable: nextNotice }
    this.lastSnapshot = { ...this.lastSnapshot, menu }
    if (this.tray) {
      if (process.platform === 'win32') {
        if (this.popup && !this.popup.isDestroyed()) {
          this.popup.webContents.send('hacbox:trayState', menu)
        }
      } else {
        this.rebuildNativeMenu()
      }
    }
  }

  private resolveIconPath(active: boolean): string {
    const isWin = process.platform === 'win32'
    const primaryFile = isWin
      ? active
        ? 'tray-active.ico'
        : 'tray-idle.ico'
      : active
        ? 'tray-active.png'
        : 'tray-idle.png'
    const fallbackFile = active ? 'tray-active.png' : 'tray-idle.png'

    const candidates = app.isPackaged
      ? [
          join(process.resourcesPath, 'icons', primaryFile),
          join(process.resourcesPath, 'icons', fallbackFile),
          join(process.resourcesPath, 'icons', 'icon.ico'),
          join(process.resourcesPath, 'icons', 'icon.png')
        ]
      : [
          resolve(app.getAppPath(), 'build', primaryFile),
          resolve(process.cwd(), 'build', primaryFile),
          resolve(app.getAppPath(), 'build', fallbackFile),
          resolve(process.cwd(), 'build', fallbackFile)
        ]
    for (const c of candidates) {
      if (existsSync(c)) return c
    }
    return candidates[0]
  }

  // On Windows, pass the multi-size .ico directly (zero .resize()!) so Shell_NotifyIcon / LoadImage
  // picks the exact native physical-pixel frame for the monitor's DPI (16/20/24/32/48px).
  // On macOS, nativeImage.createFromPath automatically loads tray-*@2x.png for sharp Retina rendering.
  private loadTrayIcon(active: boolean): Electron.NativeImage | string {
    const iconPath = this.resolveIconPath(active)
    if (process.platform === 'win32' && iconPath.endsWith('.ico')) {
      return iconPath
    }
    return nativeImage.createFromPath(iconPath)
  }

  public init(): void {
    this.tray = new Tray(this.loadTrayIcon(false))
    this.tray.setToolTip('HacBox')
    this.tray.on('click', () => {
      this.hidePopup()
      this.showMain()
    })

    if (process.platform === 'win32') {
      // Custom adaptive-width Prism tray popover on Windows (lazily created on right-click and
      // auto-destroyed after idle hide so no second Chromium renderer sits resident in memory).
      this.tray.on('right-click', (_event, bounds) => {
        this.clickId++
        this.tracePopup('right-click')
        this.togglePopup(bounds)
      })
    } else {
      this.rebuildNativeMenu()
    }
  }

  private resolveAppIconPath(): string | undefined {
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

  // Opt-in diagnostics for focus changes in the taskbar and its overflow panel.
  // Keep profile names, settings and IPC payloads out of the trace.
  private tracePopup(event: string): void {
    if (process.env['HACBOX_TRAY_TRACE'] !== '1') return
    const file = join(app.getPath('userData'), 'tray-debug.jsonl')
    const line = JSON.stringify({ t: Date.now(), click: this.clickId, event })
    appendFile(file, line + '\n', () => {})
  }

  private ensurePopupWindow(): BrowserWindow {
    if (this.popup && !this.popup.isDestroyed()) return this.popup

    const win = new BrowserWindow({
      width: this.popupSize.width,
      height: this.popupSize.height,
      show: false,
      title: 'HacBox',
      icon: this.resolveAppIconPath(),
      frame: false,
      thickFrame: false,
      roundedCorners: false,
      transparent: true,
      backgroundColor: '#00000000',
      hasShadow: false,
      resizable: false,
      minimizable: false,
      maximizable: false,
      fullscreenable: false,
      skipTaskbar: true,
      alwaysOnTop: true,
      webPreferences: {
        preload: join(__dirname, '../preload/index.js'),
        contextIsolation: true,
        nodeIntegration: false,
        sandbox: false
      }
    })

    win.setAlwaysOnTop(true, 'pop-up-menu')
    this.popup = win
    this.popupLoaded = false
    this.popupMeasured = false

    win.on('focus', () => {
      if (this.popup !== win) return
      this.clearBlurTimer()
      this.tracePopup('focus')
    })
    win.on('blur', () => this.onPopupBlur(win))
    win.on('hide', () => {
      if (this.popup !== win) return
      this.clearBlurTimer()
      this.tracePopup('hide')
      this.scheduleIdleDestroy()
    })
    win.on('closed', () => {
      if (this.popup !== win) return
      this.clearReadyTimer()
      this.clearBlurTimer()
      this.clearIdleDestroyTimer()
      this.popup = null
      this.popupLoaded = false
      this.popupMeasured = false
      this.pendingShow = false
    })

    this.loadPopup(win)
    return win
  }

  private onPopupBlur(win: BrowserWindow): void {
    if (this.popup !== win || win.isDestroyed() || !win.isVisible()) return
    this.tracePopup('blur')
    this.clearBlurTimer()

    // The shell can briefly take focus as the popup opens. Recheck once during
    // that handoff, without stealing focus back from a deliberate outside click.
    if (performance.now() - this.popupShownAt >= TrayController.POPUP_OPENING_MS) {
      win.hide()
      return
    }

    this.blurTimer = setTimeout(() => {
      this.blurTimer = null
      if (this.popup !== win || win.isDestroyed() || !win.isVisible() || win.isFocused()) return
      this.tracePopup('blur-confirmed')
      win.hide()
    }, TrayController.POPUP_BLUR_RECHECK_MS)
  }

  private clearBlurTimer(): void {
    if (this.blurTimer) {
      clearTimeout(this.blurTimer)
      this.blurTimer = null
    }
  }

  private loadPopup(win: BrowserWindow): void {
    // Discard a failed renderer so the next right-click creates a clean window.
    // A late rejection from a previous load must leave its replacement alone.
    const fail = (reason: string) => {
      if (this.popup !== win || win.isDestroyed()) return
      this.tracePopup(reason)
      win.destroy()
    }

    win.webContents.on('did-fail-load', (_event, _code, _description, _url, isMainFrame) => {
      if (isMainFrame) fail('load-failed')
    })
    win.webContents.on('preload-error', () => fail('preload-error'))
    win.webContents.on('render-process-gone', () => fail('renderer-gone'))
    win.webContents.on('did-finish-load', () => {
      if (this.popup !== win || win.isDestroyed()) return
      this.tracePopup('loaded')
      this.popupLoaded = true
      this.showPopupWhenReady()
    })

    this.clearReadyTimer()
    this.readyTimer = setTimeout(() => fail('ready-timeout'), TrayController.POPUP_READY_TIMEOUT_MS)
    const url = process.env['ELECTRON_RENDERER_URL']
    const loading =
      !app.isPackaged && url
        ? win.loadURL(`${url.replace(/#.*$/, '')}#tray`)
        : win.loadFile(join(__dirname, '../renderer/index.html'), { hash: 'tray' })
    void loading.catch(() => fail('load-rejected'))
  }

  private clearReadyTimer(): void {
    if (this.readyTimer) {
      clearTimeout(this.readyTimer)
      this.readyTimer = null
    }
  }

  // The document and the first measured menu can arrive in either order.
  // Position once with the real content size before making the window visible.
  private showPopupWhenReady(): void {
    const win = this.popup
    if (!win || win.isDestroyed() || !this.popupLoaded || !this.popupMeasured) return
    this.clearReadyTimer()

    if (!this.pendingShow) {
      if (!win.isVisible()) this.scheduleIdleDestroy()
      return
    }

    this.pendingShow = false
    this.clearBlurTimer()
    this.clearIdleDestroyTimer()
    this.positionPopup(this.popupSize.width, this.popupSize.height)
    this.popupShownAt = performance.now()
    this.tracePopup('show')
    win.show()
    if (!win.isDestroyed() && win.isVisible() && !win.isFocused()) win.focus()
  }

  private clearIdleDestroyTimer(): void {
    if (this.idleDestroyTimer) {
      clearTimeout(this.idleDestroyTimer)
      this.idleDestroyTimer = null
    }
  }

  private scheduleIdleDestroy(): void {
    this.clearIdleDestroyTimer()
    this.idleDestroyTimer = setTimeout(() => {
      this.idleDestroyTimer = null
      if (this.popup && !this.popup.isDestroyed() && !this.popup.isVisible() && !this.pendingShow) {
        this.popup.destroy()
      }
    }, TrayController.POPUP_IDLE_DESTROY_MS)
  }

  private positionPopup(width: number, height: number): void {
    if (!this.popup || this.popup.isDestroyed()) return
    const anchor = this.lastAnchor || screen.getCursorScreenPoint()
    const display = screen.getDisplayNearestPoint(anchor)
    const wa = display.workArea

    // Center horizontally around anchor, clamp cleanly within monitor workArea
    let x = Math.round(anchor.x - width / 2)
    x = Math.max(wa.x + 6, Math.min(wa.x + wa.width - width - 6, x))

    // Prefer opening upward above taskbar with clean gap; fall back downward if taskbar is at top
    let y = Math.round(anchor.y - height - 8)
    if (y < wa.y + 6) {
      y = Math.round(anchor.y + 8)
    }
    y = Math.max(wa.y + 6, Math.min(wa.y + wa.height - height - 6, y))

    this.popup.setBounds({ x, y, width, height }, false)
  }

  private togglePopup(bounds?: Rectangle): void {
    this.clearIdleDestroyTimer()
    const win = this.ensurePopupWindow()
    if (win.isVisible()) {
      this.tracePopup('toggle-hide')
      this.pendingShow = false
      win.hide()
      return
    }
    const cursor = screen.getCursorScreenPoint()
    if (bounds && bounds.width > 0 && bounds.height > 0) {
      this.lastAnchor = {
        x: Math.round(bounds.x + bounds.width / 2),
        y: bounds.y
      }
    } else {
      this.lastAnchor = cursor
    }

    this.pendingShow = true
    if (this.popupLoaded && this.lastSnapshot) {
      win.webContents.send('hacbox:trayState', this.lastSnapshot.menu)
    }
    this.showPopupWhenReady()
  }

  public failPopup(sender: Electron.WebContents): void {
    const win = this.popup
    if (!win || win.isDestroyed() || win.webContents !== sender) return
    this.tracePopup('render-error')
    win.destroy()
  }

  public resizePopup(width: number, height: number, sender: Electron.WebContents): void {
    const win = this.popup
    if (!win || win.isDestroyed() || win.webContents !== sender) return
    if (!Number.isFinite(width) || !Number.isFinite(height) || width <= 0 || height <= 0) return

    const w = Math.max(160, Math.min(256, Math.ceil(width)))
    const h = Math.max(120, Math.min(500, Math.ceil(height)))
    const changed = w !== this.popupSize.width || h !== this.popupSize.height
    this.popupSize = { width: w, height: h }

    // A recreated popup can have the same dimensions as the previous one.
    // Its first measurement still completes the pending show request.
    if (!this.popupMeasured) {
      this.popupMeasured = true
      this.tracePopup(`measured ${w}x${h}`)
      this.showPopupWhenReady()
    } else if (changed && win.isVisible()) {
      this.tracePopup(`resize ${w}x${h}`)
      this.positionPopup(w, h)
    }
  }

  public hidePopup(sender?: Electron.WebContents): void {
    if (sender && this.popup?.webContents !== sender) return
    this.tracePopup('explicit-hide')
    this.pendingShow = false
    if (this.popup && !this.popup.isDestroyed() && this.popup.isVisible()) {
      this.popup.hide()
    }
  }

  public getMenuState(): TrayMenuState | null {
    return this.lastSnapshot?.menu ?? null
  }

  private retireInstance(instanceId: string): void {
    if (!instanceId) return
    this.retiredInstanceIds.add(instanceId)
    while (this.retiredInstanceIds.size > TrayController.MAX_RETIRED_INSTANCES) {
      const oldest = this.retiredInstanceIds.values().next().value
      if (oldest === undefined) break
      this.retiredInstanceIds.delete(oldest)
    }
  }

  public resetSnapshotGuard(): void {
    // Transport reconnect may land on the exact same surviving Windows service instance
    // (including after a transient stdio fallback A -> B -> A). Clear prior connection's
    // retired set and keep only the immediately preceding instance as candidate to retire
    // once a DIFFERENT instanceId proves replacement on this new connection.
    if (this.lastServerInstanceId) {
      this.previousServerInstanceId = this.lastServerInstanceId
    }
    this.retiredInstanceIds.clear()
    this.lastSnapshot = null
    this.lastSnapshotRevision = 0
    this.hasSeenVersionedSnapshot = false
    this.lastServerInstanceId = ''
  }

  public observeStatusVersion(status: StateSnapshot['status'] | null | undefined): void {
    const rev = typeof status?.statusRevision === 'number' && status.statusRevision > 0 ? status.statusRevision : 0
    const instanceId = typeof status?.serverInstanceId === 'string' ? status.serverInstanceId : ''
    if (instanceId && this.retiredInstanceIds.has(instanceId)) {
      return
    }
    if (instanceId && this.previousServerInstanceId) {
      if (instanceId !== this.previousServerInstanceId) {
        this.retireInstance(this.previousServerInstanceId)
      }
      this.previousServerInstanceId = ''
    }
    if (instanceId && this.lastServerInstanceId && instanceId !== this.lastServerInstanceId) {
      this.retireInstance(this.lastServerInstanceId)
      this.lastSnapshot = null
      this.lastServerInstanceId = instanceId
      this.lastSnapshotRevision = rev
      this.hasSeenVersionedSnapshot = rev > 0
      return
    }
    if (instanceId && !this.lastServerInstanceId) {
      this.lastServerInstanceId = instanceId
    }
    if (rev > 0) {
      this.hasSeenVersionedSnapshot = true
      if (rev > this.lastSnapshotRevision) {
        this.lastSnapshotRevision = rev
      }
    }
  }

  private acceptSnapshotVersion(snapshot: StateSnapshot): boolean {
    const snapRev =
      typeof snapshot?.snapshotRevision === 'number' && snapshot.snapshotRevision > 0
        ? snapshot.snapshotRevision
        : 0
    const statusRev =
      typeof snapshot?.status?.statusRevision === 'number' && snapshot.status.statusRevision > 0
        ? snapshot.status.statusRevision
        : 0
    const revision = Math.max(snapRev, statusRev)
    const instanceId =
      (typeof snapshot?.serverInstanceId === 'string' && snapshot.serverInstanceId) ||
      (typeof snapshot?.status?.serverInstanceId === 'string' && snapshot.status.serverInstanceId) ||
      ''

    if (instanceId && this.retiredInstanceIds.has(instanceId)) {
      return false
    }
    if (instanceId && this.previousServerInstanceId) {
      if (instanceId !== this.previousServerInstanceId) {
        this.retireInstance(this.previousServerInstanceId)
      }
      this.previousServerInstanceId = ''
    }
    if (instanceId && this.lastServerInstanceId && instanceId !== this.lastServerInstanceId) {
      this.retireInstance(this.lastServerInstanceId)
      this.lastServerInstanceId = instanceId
      this.lastSnapshotRevision = revision
      this.hasSeenVersionedSnapshot = revision > 0
      return true
    }
    if (instanceId && !this.lastServerInstanceId) {
      this.lastServerInstanceId = instanceId
    }
    if (revision <= 0) {
      return !this.hasSeenVersionedSnapshot
    }
    if (this.hasSeenVersionedSnapshot && revision < this.lastSnapshotRevision) {
      return false
    }
    this.hasSeenVersionedSnapshot = true
    if (revision > this.lastSnapshotRevision) {
      this.lastSnapshotRevision = revision
    }
    return true
  }

  public updateSystemProxyCheck(check: SystemProxyCheck): void {
    const win = this.getWindow()
    if (win && !win.isDestroyed()) {
      win.webContents.send('hacbox:coreEvent', { method: 'event/systemProxyCheck', params: check })
    }
    if (!this.lastSnapshot) return
    const { menu } = this.lastSnapshot
    menu.status.systemProxyCheck = check
    if (this.popup && !this.popup.isDestroyed()) {
      this.popup.webContents.send('hacbox:trayState', menu)
    }
  }

  public updateState(snapshot: StateSnapshot): boolean {
    if (!this.acceptSnapshotVersion(snapshot)) {
      return false
    }
    const { settings, status, serverInstanceId, snapshotRevision } = snapshot
    const check = process.platform === 'win32' ? this.sysProxy?.state : undefined
    const menu = buildTrayState(snapshot, this.resolveUpdateNotice(settings), check)
    this.lastSnapshot = { settings, status, serverInstanceId, snapshotRevision, menu }
    this.onSnapshot(snapshot)
    this.sysProxy?.syncFromSnapshot(snapshot)
    const running = snapshot.status.state === 'RUNNING'
    if (this.tray) {
      this.tray.setImage(this.loadTrayIcon(running))
      const tip = running
        ? `HacBox · ${snapshot.status.activeProfileName || 'Connected'} (${snapshot.settings.outboundMode})`
        : 'HacBox · Disconnected'
      this.tray.setToolTip(tip)
      if (process.platform === 'win32') {
        if (this.popup && !this.popup.isDestroyed()) {
          this.popup.webContents.send('hacbox:trayState', menu)
        }
      } else {
        this.rebuildNativeMenu()
      }
    }
    return true
  }

  public async performAction(action: TrayActionPayload): Promise<void> {
    const pushState = (next: StateSnapshot) => {
      if (this.updateState(next)) {
        this.getWindow()?.webContents.send('hacbox:coreEvent', { method: 'event/stateSync', params: next })
      }
    }
    const isSnapshotStale = (cur: TraySnapshot | null): boolean => {
      if (!cur) return true
      const curInst =
        (typeof cur.serverInstanceId === 'string' && cur.serverInstanceId) ||
        (typeof cur.status?.serverInstanceId === 'string' && cur.status.serverInstanceId) ||
        ''
      const curRev = Math.max(
        typeof cur.snapshotRevision === 'number' && cur.snapshotRevision > 0 ? cur.snapshotRevision : 0,
        typeof cur.status?.statusRevision === 'number' && cur.status.statusRevision > 0 ? cur.status.statusRevision : 0
      )
      const staleInstance = Boolean(
        this.lastServerInstanceId && curInst && curInst !== this.lastServerInstanceId
      )
      const staleRevision = Boolean(this.hasSeenVersionedSnapshot && curRev < this.lastSnapshotRevision)
      return staleInstance || staleRevision
    }
    const ensureFreshSnapshot = async (): Promise<TraySnapshot | null> => {
      if (!isSnapshotStale(this.lastSnapshot)) {
        return this.lastSnapshot
      }
      for (let attempt = 0; attempt < 3; attempt++) {
        try {
          const fresh = await this.core.call<StateSnapshot>('state/get')
          if (fresh) {
            this.updateState(fresh)
          }
        } catch {
          return null
        }
        if (!isSnapshotStale(this.lastSnapshot)) {
          return this.lastSnapshot
        }
      }
      return null
    }

    switch (action.type) {
      case 'showMain': {
        this.hidePopup()
        this.showMain()
        return
      }
      case 'openUpdates': {
        this.hidePopup()
        ;(this.onOpenUpdates || this.showMain)()
        return
      }
      case 'toggleCore': {
        this.hidePopup()
        const snap = await ensureFreshSnapshot()
        if (!snap) {
          return
        }
        const running = snap.status.state === 'RUNNING'
        try {
          const next = await this.core.call<StateSnapshot>(running ? 'core/stop' : 'core/start')
          pushState(next)
        } catch {
          this.showMain()
        }
        return
      }
      case 'setMode': {
        const snap = await ensureFreshSnapshot()
        if (!snap) return
        const next = await this.core.call<StateSnapshot>('settings/update', {
          settings: { ...snap.settings, outboundMode: action.mode },
          fields: ['outboundMode'],
          reloadIfRunning: true
        })
        pushState(next)
        return
      }
      case 'selectProfile': {
        try {
          const next = await this.core.call<StateSnapshot>('profile/select', { profileId: action.profileId })
          pushState(next)
        } catch {
          try {
            const fresh = await this.core.call<StateSnapshot>('state/get')
            if (fresh) pushState(fresh)
          } catch {
            // ignore secondary refresh error
          }
        }
        return
      }
      case 'toggleFlag': {
        const snap = await ensureFreshSnapshot()
        if (!snap) return
        const nextVal = !snap.settings[action.key]
        const patch: Partial<StateSnapshot['settings']> = { [action.key]: nextVal }
        if (action.key === 'winBridgeEnabled' && nextVal) patch.tunEnabled = false
        if (action.key === 'tunEnabled' && nextVal) patch.winBridgeEnabled = false
        const next = await this.core.call<StateSnapshot>('settings/update', {
          settings: { ...snap.settings, ...patch },
          fields: Object.keys(patch),
          reloadIfRunning: action.key !== 'systemProxyEnabled'
        })
        pushState(next)
        return
      }
      case 'quit': {
        this.destroy()
        this.onQuit()
        return
      }
    }
  }

  private rebuildNativeMenu(): void {
    if (!this.tray) return
    const snap = this.lastSnapshot
    const isZh = (snap?.settings.language || 'ZH_CN').startsWith('ZH')
    const running = snap?.status.state === 'RUNNING'
    const outboundMode: OutboundMode = snap?.settings.outboundMode || 'RULE'

    const checkedProfileId = snap?.menu.activeProfile?.id
    const recentNodes = snap?.menu.profiles.slice(0, 10) || []
    const nodeSubmenu: Electron.MenuItemConstructorOptions[] =
      recentNodes.length > 0
        ? recentNodes.map((p) => ({
            label: p.latencyMs > 0 ? `${p.name} (${p.latencyMs}ms)` : p.name,
            type: 'radio' as const,
            checked: p.id === checkedProfileId,
            click: () => void this.performAction({ type: 'selectProfile', profileId: p.id })
          }))
        : [{ label: isZh ? '暂无节点' : 'No nodes', enabled: false }]

    const updateNotice = snap?.menu.updateAvailable
    const updateMenuItems: Electron.MenuItemConstructorOptions[] = updateNotice?.version
      ? [
          {
            label: updateNotice.ready
              ? isZh
                ? `更新已就绪 v${updateNotice.version}`
                : `Update Ready v${updateNotice.version}`
              : isZh
                ? `发现新版本 v${updateNotice.version}`
                : `Update Available v${updateNotice.version}`,
            click: () => void this.performAction({ type: 'openUpdates' })
          }
        ]
      : []

    const menu = Menu.buildFromTemplate([
      {
        label: isZh ? '显示主窗口' : 'Show HacBox',
        click: () => void this.performAction({ type: 'showMain' })
      },
      ...updateMenuItems,
      { type: 'separator' },
      {
        label: running ? (isZh ? '断开代理' : 'Disconnect') : (isZh ? '连接代理' : 'Connect'),
        click: () => void this.performAction({ type: 'toggleCore' })
      },
      {
        label: isZh ? '出站模式' : 'Outbound Mode',
        submenu: [
          {
            label: isZh ? '规则分流 (Rule)' : 'Rule Mode',
            type: 'radio',
            checked: outboundMode === 'RULE',
            click: () => void this.performAction({ type: 'setMode', mode: 'RULE' })
          },
          {
            label: isZh ? '全局代理 (Global)' : 'Global Proxy',
            type: 'radio',
            checked: outboundMode === 'GLOBAL',
            click: () => void this.performAction({ type: 'setMode', mode: 'GLOBAL' })
          },
          {
            label: isZh ? '全局直连 (Direct)' : 'Direct Only',
            type: 'radio',
            checked: outboundMode === 'DIRECT',
            click: () => void this.performAction({ type: 'setMode', mode: 'DIRECT' })
          }
        ]
      },
      {
        label: isZh ? '切换节点' : 'Switch Node',
        submenu: nodeSubmenu
      },
      { type: 'separator' },
      {
        label: isZh ? '系统代理' : 'System Proxy',
        type: 'checkbox',
        checked: Boolean(snap?.settings.systemProxyEnabled),
        click: () => void this.performAction({ type: 'toggleFlag', key: 'systemProxyEnabled' })
      },
      {
        label: isZh ? 'TUN 模式' : 'TUN Mode',
        type: 'checkbox',
        checked: Boolean(snap?.settings.tunEnabled),
        click: () => void this.performAction({ type: 'toggleFlag', key: 'tunEnabled' })
      },
      { type: 'separator' },
      {
        label: isZh ? '退出 HacBox' : 'Quit HacBox',
        click: () => void this.performAction({ type: 'quit' })
      }
    ])
    menu.on('menu-will-show', () => { this.nativeMenuOpen = true })
    menu.on('menu-will-close', () => { this.nativeMenuOpen = false })
    this.tray.setContextMenu(menu)
  }

  public isMenuOpen(): boolean {
    return this.nativeMenuOpen || this.pendingShow || Boolean(this.popup && !this.popup.isDestroyed() && this.popup.isVisible())
  }

  public destroy(): void {
    this.clearReadyTimer()
    this.clearBlurTimer()
    this.clearIdleDestroyTimer()
    this.pendingShow = false
    this.popupLoaded = false
    this.popupMeasured = false
    if (this.popup && !this.popup.isDestroyed()) {
      this.popup.destroy()
    }
    this.popup = null
    this.tray?.destroy()
    this.tray = null
  }
}
