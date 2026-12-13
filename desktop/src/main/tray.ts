import { existsSync } from 'node:fs'
import { join, resolve } from 'node:path'
import { app, BrowserWindow, Menu, nativeImage, screen, Tray, type Rectangle } from 'electron'
import type { CoreClient } from './core-client'
import type { UserSessionSysProxy } from './sysproxy'
import type { OutboundMode, StateSnapshot } from '../shared/types'

export type TrayActionPayload =
  | { type: 'showMain' }
  | { type: 'toggleCore' }
  | { type: 'setMode'; mode: OutboundMode }
  | { type: 'selectProfile'; profileId: number }
  | { type: 'toggleFlag'; key: 'systemProxyEnabled' | 'tunEnabled' | 'winBridgeEnabled' }
  | { type: 'quit' }

export class TrayController {
  private tray: Tray | null = null
  private popup: BrowserWindow | null = null
  private popupLoaded = false
  private pendingShow = false
  private idleDestroyTimer: ReturnType<typeof setTimeout> | null = null
  private lastSnapshot: StateSnapshot | null = null
  private lastSnapshotRevision = 0
  private hasSeenVersionedSnapshot = false
  private lastServerInstanceId = ''
  private previousServerInstanceId = ''
  private retiredInstanceIds = new Set<string>()
  private lastAnchor: { x: number; y: number } | null = null
  private popupSize = { width: 184, height: 296 }
  private static readonly POPUP_IDLE_DESTROY_MS = 20_000
  private static readonly MAX_RETIRED_INSTANCES = 32

  constructor(
    private readonly core: CoreClient,
    private readonly getWindow: () => BrowserWindow | null,
    private readonly onQuit: () => void,
    private readonly sysProxy?: UserSessionSysProxy
  ) {}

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
      const win = this.getWindow()
      if (!win) return
      if (win.isVisible()) {
        win.focus()
      } else {
        win.show()
        win.focus()
      }
    })

    if (process.platform === 'win32') {
      // Custom adaptive-width Prism tray popover on Windows (lazily created on right-click and
      // auto-destroyed after idle hide so no second Chromium renderer sits resident in memory).
      this.tray.on('right-click', (_event, bounds) => {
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
    win.on('blur', () => {
      this.pendingShow = false
      if (!win.isDestroyed() && win.isVisible()) {
        win.hide()
      }
    })
    win.on('hide', () => {
      this.scheduleIdleDestroy()
    })
    win.on('closed', () => {
      if (this.popup === win) {
        this.popup = null
        this.popupLoaded = false
        this.pendingShow = false
      }
    })

    this.popupLoaded = false
    if (!app.isPackaged && process.env['ELECTRON_RENDERER_URL']) {
      const base = process.env['ELECTRON_RENDERER_URL'].replace(/#.*$/, '')
      void win.loadURL(`${base}#tray`)
    } else {
      void win.loadFile(join(__dirname, '../renderer/index.html'), { hash: 'tray' })
    }

    win.webContents.on('did-finish-load', () => {
      if (win.isDestroyed() || this.popup !== win) return
      this.popupLoaded = true
      if (this.lastSnapshot) {
        win.webContents.send('hacbox:trayState', this.lastSnapshot)
      }
      if (this.pendingShow) {
        this.pendingShow = false
        this.positionPopup(this.popupSize.width, this.popupSize.height)
        win.show()
        win.focus()
      } else if (!win.isVisible()) {
        this.scheduleIdleDestroy()
      }
    })

    this.popup = win
    return win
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
        this.popup = null
        this.popupLoaded = false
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

    if (!this.popupLoaded) {
      this.pendingShow = true
      return
    }
    if (this.lastSnapshot) {
      win.webContents.send('hacbox:trayState', this.lastSnapshot)
    }
    this.positionPopup(this.popupSize.width, this.popupSize.height)
    win.show()
    win.focus()
  }

  public resizePopup(width: number, height: number): void {
    const w = Math.max(160, Math.min(256, Math.ceil(width)))
    const h = Math.max(120, Math.min(500, Math.ceil(height)))
    if (w === this.popupSize.width && h === this.popupSize.height) return
    this.popupSize = { width: w, height: h }
    if (this.popup && !this.popup.isDestroyed()) {
      this.positionPopup(w, h)
    }
  }

  public hidePopup(): void {
    this.pendingShow = false
    if (this.popup && !this.popup.isDestroyed() && this.popup.isVisible()) {
      this.popup.hide()
    }
  }

  public getLastSnapshot(): StateSnapshot | null {
    return this.lastSnapshot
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

  public updateState(snapshot: StateSnapshot): boolean {
    if (!this.acceptSnapshotVersion(snapshot)) {
      return false
    }
    this.lastSnapshot = snapshot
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
          this.popup.webContents.send('hacbox:trayState', snapshot)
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
    const isSnapshotStale = (cur: StateSnapshot | null): boolean => {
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
    const ensureFreshSnapshot = async (): Promise<StateSnapshot | null> => {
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
        const w = this.getWindow()
        w?.show()
        w?.focus()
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
          const w = this.getWindow()
          w?.show()
          w?.focus()
        }
        return
      }
      case 'setMode': {
        const snap = await ensureFreshSnapshot()
        if (!snap) return
        const next = await this.core.call<StateSnapshot>('settings/update', {
          settings: { ...snap.settings, outboundMode: action.mode },
          reloadIfRunning: true
        })
        pushState(next)
        return
      }
      case 'selectProfile': {
        const next = await this.core.call<StateSnapshot>('profile/select', { profileId: action.profileId })
        pushState(next)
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

    const recentNodes = (snap?.profiles || []).slice(0, 10)
    const nodeSubmenu: Electron.MenuItemConstructorOptions[] =
      recentNodes.length > 0
        ? recentNodes.map((p) => ({
            label: p.latencyMs > 0 ? `${p.name} (${p.latencyMs}ms)` : p.name,
            type: 'radio' as const,
            checked: p.id === snap?.settings.selectedProfileId,
            click: () => void this.performAction({ type: 'selectProfile', profileId: p.id })
          }))
        : [{ label: isZh ? '暂无节点' : 'No nodes', enabled: false }]

    const menu = Menu.buildFromTemplate([
      {
        label: isZh ? '显示主窗口' : 'Show HacBox',
        click: () => void this.performAction({ type: 'showMain' })
      },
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
    this.tray.setContextMenu(menu)
  }

  public destroy(): void {
    this.clearIdleDestroyTimer()
    this.pendingShow = false
    this.popupLoaded = false
    if (this.popup && !this.popup.isDestroyed()) {
      this.popup.destroy()
    }
    this.popup = null
    this.tray?.destroy()
    this.tray = null
  }
}
