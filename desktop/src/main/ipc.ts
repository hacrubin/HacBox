import { app, clipboard, dialog, ipcMain, shell, type BrowserWindow } from 'electron'
import { getAppVersion } from './app-version'
import { openDialogSchema, openExternalSchema, rpcCallSchema, windowActionSchema } from '../shared/schemas'
import type { DesktopMeta, StateSnapshot } from '../shared/types'
import type { CoreClient } from './core-client'
import type { TrayActionPayload, TrayController } from './tray'
import type { DesktopUpdater } from './updater'

export function registerIpcHandlers(
  core: CoreClient,
  getWindow: () => BrowserWindow | null,
  tray: TrayController,
  updater: DesktopUpdater,
  onSnapshot?: (snap: StateSnapshot) => void,
  onResetSnapshotGuard?: () => void,
  consumePendingRoute?: () => string | null
): void {
  const longRunningRpcMethods = new Set([
    'policy/testGroup',
    'urltest/batch',
    'subscription/add',
    'subscription/refresh',
    'subscription/refreshAll',
    'rules/updateRuleSets'
  ])

  ipcMain.handle('hacbox:rpc', async (_event, rawPayload) => {
    const parsed = rpcCallSchema.parse(rawPayload)
    if (['core/prepareBackground', 'core/cancelBackground', 'core/exitBackground'].includes(parsed.method)) {
      throw new Error('Reserved desktop lifecycle operation')
    }
    const timeoutMs = longRunningRpcMethods.has(parsed.method) ? 90000 : 35000
    const result = await core.call(parsed.method, parsed.params, timeoutMs)

    // Keep tray and dashboard origin guards synchronized whenever core returns a StateSnapshot
    if (result && typeof result === 'object') {
      const obj = result as Record<string, unknown>
      if (obj.settings && obj.status) {
        const snap = result as StateSnapshot
        tray.updateState(snap)
        onSnapshot?.(snap)
      } else if (obj.state && typeof obj.state === 'object' && (obj.state as Record<string, unknown>).settings) {
        const snap = obj.state as StateSnapshot
        tray.updateState(snap)
        onSnapshot?.(snap)
      }
    }
    return result
  })

  ipcMain.handle('hacbox:core:reconnect', async () => {
    const res = await core.reconnect()
    tray.resetSnapshotGuard()
    onResetSnapshotGuard?.()
    try {
      const snap = await core.call<StateSnapshot>('state/get')
      tray.updateState(snap)
      onSnapshot?.(snap)
    } catch {
      // ignore
    }
    return res
  })

  ipcMain.handle('hacbox:meta', (): DesktopMeta => ({
    appVersion: getAppVersion(),
    systemProxyCheck: tray.getMenuState()?.status.systemProxyCheck,
    platform: process.platform,
    arch: process.arch,
    dataDir: core.dataDir,
    isDev: !app.isPackaged
  }))

  ipcMain.handle('hacbox:window', (_event, rawAction) => {
    const action = windowActionSchema.parse(rawAction)
    const win = getWindow()
    if (!win) return
    switch (action) {
      case 'minimize':
        win.minimize()
        break
      case 'maximize':
        if (win.isMaximized()) {
          win.unmaximize()
        } else {
          win.maximize()
        }
        break
      case 'hide':
        win.hide()
        break
      case 'close':
        win.close()
        break
    }
  })

  ipcMain.handle('hacbox:window:isMaximized', () => {
    return getWindow()?.isMaximized() ?? false
  })

  ipcMain.handle('hacbox:window:setBg', (_event, hex: unknown) => {
    if (typeof hex === 'string' && /^#[0-9a-fA-F]{6}$/.test(hex)) {
      getWindow()?.setBackgroundColor(hex)
    }
  })

  ipcMain.handle('hacbox:clipboard:read', () => clipboard.readText())
  ipcMain.handle('hacbox:clipboard:readImage', () => {
    const img = clipboard.readImage()
    if (img.isEmpty()) return null
    // Downscale oversized HiDPI screenshots in native C++ before PNG encoding so QR import feels instant.
    const { width, height } = img.getSize()
    const maxDim = Math.max(width, height)
    if (maxDim > 1800) {
      const scale = 1800 / maxDim
      const resized = img.resize({
        width: Math.max(1, Math.round(width * scale)),
        height: Math.max(1, Math.round(height * scale)),
        quality: 'good'
      })
      return resized.toDataURL()
    }
    return img.toDataURL()
  })
  ipcMain.handle('hacbox:clipboard:write', (_event, text: unknown) => {
    if (typeof text === 'string') clipboard.writeText(text)
  })

  ipcMain.handle('hacbox:dialog:pick', async (_event, rawOpts) => {
    const opts = openDialogSchema.parse(rawOpts)
    const win = getWindow()
    const properties: Array<'openFile' | 'openDirectory' | 'treatPackageAsDirectory'> =
      opts.mode === 'directory' ? ['openDirectory'] : ['openFile']

    const filters =
      opts.mode === 'file'
        ? process.platform === 'win32'
          ? [{ name: 'Executables', extensions: ['exe', 'bat', 'cmd'] }, { name: 'All Files', extensions: ['*'] }]
          : process.platform === 'darwin'
            ? [{ name: 'Applications', extensions: ['app'] }, { name: 'All Files', extensions: ['*'] }]
            : [{ name: 'All Files', extensions: ['*'] }]
        : undefined

    const res = win
      ? await dialog.showOpenDialog(win, { title: opts.title, properties, filters })
      : await dialog.showOpenDialog({ title: opts.title, properties, filters })

    if (res.canceled || res.filePaths.length === 0) return null
    return res.filePaths[0]
  })

  ipcMain.handle('hacbox:shell:openDataDir', async () => {
    await shell.openPath(core.dataDir)
  })

  ipcMain.handle('hacbox:shell:openExternal', async (_event, rawUrl) => {
    const valid = openExternalSchema.parse(rawUrl)
    if (valid.startsWith('https://') || valid.startsWith('http://')) {
      await shell.openExternal(valid)
    }
  })

  ipcMain.handle('hacbox:loginItem:set', (_event, enabled: unknown) => {
    const openAtLogin = Boolean(enabled)
    app.setLoginItemSettings({ openAtLogin })
    return app.getLoginItemSettings().openAtLogin
  })

  ipcMain.handle('hacbox:update:getState', () => updater.getState())
  ipcMain.handle('hacbox:update:check', (_event, opts?: { silent?: boolean }) =>
    updater.check(opts && typeof opts === 'object' ? { silent: Boolean(opts.silent) } : undefined)
  )
  ipcMain.handle('hacbox:update:download', () => updater.download())
  ipcMain.handle('hacbox:update:pause', () => updater.pause())
  ipcMain.handle('hacbox:update:cancel', () => updater.cancel())
  ipcMain.handle('hacbox:update:installAndRestart', () => updater.installAndRestart())

  ipcMain.handle('hacbox:nav:consumePending', () => consumePendingRoute?.() ?? null)

  ipcMain.handle('hacbox:tray:getState', () => tray.getMenuState())
  ipcMain.handle('hacbox:tray:action', (_event, payload: TrayActionPayload) => tray.performAction(payload))
  ipcMain.handle('hacbox:tray:resize', (event, dims: { width?: number; height?: number }) => {
    if (typeof dims?.width === 'number' && typeof dims?.height === 'number') {
      tray.resizePopup(dims.width, dims.height, event.sender)
    }
  })
  ipcMain.handle('hacbox:tray:failed', (event) => tray.failPopup(event.sender))
  ipcMain.handle('hacbox:tray:hide', (event) => tray.hidePopup(event.sender))
}
