import { contextBridge, ipcRenderer } from 'electron'
import type { DesktopMeta, DesktopUpdateState, OutboundMode } from '../shared/types'
import type { TrayMenuState } from '../shared/tray-state'

const api = {
  rpc: <T = unknown>(method: string, params?: unknown): Promise<T> =>
    ipcRenderer.invoke('hacbox:rpc', { method, params }),

  reconnectCore: (): Promise<{ mode: 'service' | 'stdio' }> =>
    ipcRenderer.invoke('hacbox:core:reconnect'),

  getMeta: (): Promise<DesktopMeta> =>
    ipcRenderer.invoke('hacbox:meta'),

  windowAction: (action: 'minimize' | 'maximize' | 'close' | 'hide'): Promise<void> =>
    ipcRenderer.invoke('hacbox:window', action),

  isMaximized: (): Promise<boolean> =>
    ipcRenderer.invoke('hacbox:window:isMaximized'),

  readClipboard: (): Promise<string> =>
    ipcRenderer.invoke('hacbox:clipboard:read'),

  readClipboardImage: (): Promise<string | null> =>
    ipcRenderer.invoke('hacbox:clipboard:readImage'),

  writeClipboard: (text: string): Promise<void> =>
    ipcRenderer.invoke('hacbox:clipboard:write', text),

  pickPath: (mode: 'file' | 'directory', title?: string): Promise<string | null> =>
    ipcRenderer.invoke('hacbox:dialog:pick', { mode, title }),

  openDataDir: (): Promise<void> =>
    ipcRenderer.invoke('hacbox:shell:openDataDir'),

  openExternal: (url: string): Promise<void> =>
    ipcRenderer.invoke('hacbox:shell:openExternal', url),

  setLaunchAtLogin: (enabled: boolean): Promise<boolean> =>
    ipcRenderer.invoke('hacbox:loginItem:set', enabled),

  setThemeBackground: (hex: string): Promise<void> =>
    ipcRenderer.invoke('hacbox:window:setBg', hex),

  onCoreEvent: (cb: (event: { method: string; params: unknown }) => void): (() => void) => {
    const handler = (_e: Electron.IpcRendererEvent, payload: { method: string; params: unknown }) => {
      cb(payload)
    }
    ipcRenderer.on('hacbox:coreEvent', handler)
    return () => ipcRenderer.removeListener('hacbox:coreEvent', handler)
  },

  onWindowStateChange: (cb: (maximized: boolean) => void): (() => void) => {
    const handler = (_e: Electron.IpcRendererEvent, maximized: boolean) => cb(maximized)
    ipcRenderer.on('hacbox:windowState', handler)
    return () => ipcRenderer.removeListener('hacbox:windowState', handler)
  },

  updateGetState: (): Promise<DesktopUpdateState> => ipcRenderer.invoke('hacbox:update:getState'),
  updateCheck: (opts?: { silent?: boolean }): Promise<DesktopUpdateState> =>
    ipcRenderer.invoke('hacbox:update:check', opts),
  updateDownload: (): Promise<DesktopUpdateState> => ipcRenderer.invoke('hacbox:update:download'),
  updatePause: (): Promise<DesktopUpdateState> => ipcRenderer.invoke('hacbox:update:pause'),
  updateCancel: (): Promise<DesktopUpdateState> => ipcRenderer.invoke('hacbox:update:cancel'),
  updateInstallAndRestart: (): Promise<void> => ipcRenderer.invoke('hacbox:update:installAndRestart'),
  onUpdateStateChange: (cb: (state: DesktopUpdateState) => void): (() => void) => {
    const handler = (_e: Electron.IpcRendererEvent, state: DesktopUpdateState) => cb(state)
    ipcRenderer.on('hacbox:updateState', handler)
    return () => ipcRenderer.removeListener('hacbox:updateState', handler)
  },

  consumePendingRoute: (): Promise<string | null> => ipcRenderer.invoke('hacbox:nav:consumePending'),
  onNavigate: (cb: (route: string) => void): (() => void) => {
    const handler = (_e: Electron.IpcRendererEvent, route: string) => cb(route)
    ipcRenderer.on('hacbox:navigate', handler)
    return () => ipcRenderer.removeListener('hacbox:navigate', handler)
  },

  trayGetState: (): Promise<TrayMenuState | null> => ipcRenderer.invoke('hacbox:tray:getState'),
  trayAction: (
    payload:
      | { type: 'showMain' }
      | { type: 'openUpdates' }
      | { type: 'toggleCore' }
      | { type: 'setMode'; mode: OutboundMode }
      | { type: 'selectProfile'; profileId: number }
      | { type: 'toggleFlag'; key: 'systemProxyEnabled' | 'tunEnabled' | 'winBridgeEnabled' }
      | { type: 'quit' }
  ): Promise<void> => ipcRenderer.invoke('hacbox:tray:action', payload),
  trayResize: (width: number, height: number): Promise<void> =>
    ipcRenderer.invoke('hacbox:tray:resize', { width, height }),
  trayFailed: (): Promise<void> => ipcRenderer.invoke('hacbox:tray:failed'),
  trayHide: (): Promise<void> => ipcRenderer.invoke('hacbox:tray:hide'),
  onTrayState: (cb: (snap: TrayMenuState) => void): (() => void) => {
    const handler = (_e: Electron.IpcRendererEvent, snap: TrayMenuState) => cb(snap)
    ipcRenderer.on('hacbox:trayState', handler)
    return () => ipcRenderer.removeListener('hacbox:trayState', handler)
  }
}

contextBridge.exposeInMainWorld('hacbox', api)

export type HacBoxBridge = typeof api
