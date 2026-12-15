import React, { useState } from 'react'
import { resolveStrings } from '@/i18n/strings'
import { HacIcon } from '@/prism/HacIcon'
import {
  PrismDialog,
  PrismGroupLabel,
  PrismGroupedCard,
  PrismHairlineDivider,
  PrismPillButton,
  PrismSettingRow,
  PrismSwitchRow,
  PrismTextField
} from '@/prism/PrismKit'
import { useAppStore } from '@/store/useAppStore'
import type { AppSettings, ControllerEndpoint, ExternalControllerSettings } from '@shared/types'

const defaultPanel = 'https://d.metacubex.one'

function newSecret(): string {
  return Array.from(crypto.getRandomValues(new Uint8Array(16)), (byte) =>
    byte.toString(16).padStart(2, '0')
  ).join('')
}

function hasInvalidPercentEscape(raw: string): boolean {
  for (let i = 0; i < raw.length; i++) {
    if (raw[i] === '%' && !/^[0-9a-fA-F]{2}$/.test(raw.slice(i + 1, i + 3))) {
      return true
    }
  }
  return false
}

function isStrictIPv4(host: string): boolean {
  const parts = host.split('.')
  if (parts.length !== 4) return false
  return parts.every((part) => /^(0|[1-9]\d{0,2})$/.test(part) && Number(part) <= 255)
}

// Match Go controller.panelOrigin before persisting a URL or handing it to the OS.
export function isValidPanelUrl(value: string): boolean {
  if (!value) return true
  if (!/^https?:\/\//i.test(value) || /[?#\\\s]/.test(value) || hasInvalidPercentEscape(value)) {
    return false
  }
  const rest = value.replace(/^https?:\/\//i, '')
  const slashIdx = rest.indexOf('/')
  const authority = slashIdx === -1 ? rest : rest.slice(0, slashIdx)
  if (!authority || /[@%]/.test(authority) || authority.endsWith(':')) return false

  let rawHost = ''
  let rawPort = ''
  let isBracketedIPv6 = false
  if (authority.startsWith('[')) {
    const closeIdx = authority.indexOf(']')
    if (closeIdx === -1) return false
    rawHost = authority.slice(1, closeIdx)
    const after = authority.slice(closeIdx + 1)
    if (after !== '') {
      if (!after.startsWith(':')) return false
      rawPort = after.slice(1)
    }
    if (!rawHost.includes(':') || /[\[\]]/.test(rawHost)) return false
    isBracketedIPv6 = true
  } else {
    if (/[\[\]]/.test(authority)) return false
    const colonIdx = authority.indexOf(':')
    if (colonIdx !== -1) {
      if (authority.indexOf(':', colonIdx + 1) !== -1) return false
      rawHost = authority.slice(0, colonIdx)
      rawPort = authority.slice(colonIdx + 1)
    } else {
      rawHost = authority
    }
    if (!rawHost) return false
  }

  if (rawPort !== '') {
    if (!/^[1-9]\d{0,4}$/.test(rawPort)) return false
    const portNum = Number(rawPort)
    if (portNum < 1 || portNum > 65535) return false
  }

  let isLoopback = false
  if (!isBracketedIPv6) {
    const lowerHost = rawHost.toLowerCase()
    if (isStrictIPv4(lowerHost)) {
      isLoopback = lowerHost === '127.0.0.1'
    } else {
      const labels = lowerHost.split('.')
      const lastLabel = labels[labels.length - 1]
      if (labels.length === 0 || !lastLabel || /^\d+$/.test(lastLabel) || /^0x[0-9a-f]*$/i.test(lastLabel)) {
        return false
      }
      if (labels.some((part) => !/^[a-z0-9-]{1,63}$/.test(part) || part.startsWith('-') || part.endsWith('-'))) {
        return false
      }
      isLoopback = lowerHost === 'localhost'
    }
  }

  try {
    const url = new URL(value)
    if (isBracketedIPv6) {
      if (!url.hostname.startsWith('[') || !url.hostname.endsWith(']')) return false
      isLoopback = url.hostname.toLowerCase() === '[::1]'
    }
    return url.protocol === 'https:' || (url.protocol === 'http:' && isLoopback)
  } catch {
    return false
  }
}

type Editor = 'port' | 'secret' | 'panel'

export function panelOrigin(value: string): string {
  return value && isValidPanelUrl(value) ? new URL(value).origin : ''
}

export const ExternalControllerRows: React.FC<{ settings: AppSettings }> = ({ settings }) => {
  const strings = resolveStrings(settings.language)
  const control = settings.externalController
  const [saving, setSaving] = useState(false)
  const updateSettings = useAppStore((s) => s.updateSettings)

  if (!control) return null
  const save = async (next: ExternalControllerSettings) => {
    setSaving(true)
    try {
      const res = await updateSettings({ externalController: next }, true)
      return { res, current: useAppStore.getState().settings?.externalController }
    } finally {
      setSaving(false)
    }
  }

  return (
    <section>
      <PrismGroupLabel text={strings.controllerTitle} />
      <PrismGroupedCard>
        <ApiSection settings={settings} native={false} saving={saving} save={save} />
        {control.native && (
          <>
            <PrismHairlineDivider startIndent={control.enabled ? 18 : 52} />
            <ApiSection settings={settings} native saving={saving} save={save} />
          </>
        )}
      </PrismGroupedCard>
    </section>
  )
}

const ApiSection: React.FC<{
  settings: AppSettings
  native: boolean
  saving: boolean
  save: (next: ExternalControllerSettings) => Promise<{
    res: {
      ok: boolean
      busyPort?: boolean
      busyKind?: 'clash' | 'native'
      busyPortNum?: number
      error?: string
    }
    current: ExternalControllerSettings | undefined
  }>
}> = ({ settings, native, saving, save }) => {
  const strings = resolveStrings(settings.language)
  const toast = useAppStore((s) => s.toast)
  const [editor, setEditor] = useState<Editor | null>(null)
  const [draft, setDraft] = useState('')
  const [visible, setVisible] = useState(false)
  const [busyPort, setBusyPort] = useState<number>()

  const control = settings.externalController
  const api = native ? control.native : control
  const other = native ? control : control.native
  const address = `127.0.0.1:${api.port}`
  const name = native ? 'sing-box API' : 'Clash API'

  const edit = (field: Editor, busy?: number) => {
    if (saving) return
    setVisible(false)
    setBusyPort(busy)
    setDraft(field === 'port' ? String(api.port) : field === 'secret' ? api.secret : control.panelUrl)
    setEditor(field)
  }
  const close = () => {
    setEditor(null)
    setDraft('')
    setVisible(false)
    setBusyPort(undefined)
  }
  const conflict = (port: number) =>
    port === settings.mixedPort || Boolean(other?.enabled && port === other.port)

  const apply = async (
    patch: Partial<ControllerEndpoint> & { panelUrl?: string; dashboard?: boolean }
  ): Promise<boolean> => {
    if (saving) return false
    const next = native
      ? { ...control, native: { ...control.native, ...patch } }
      : { ...control, ...patch }
    const target = native ? next.native : next
    if (target.enabled && conflict(target.port)) {
      edit('port')
      return false
    }
    if (target.enabled && !target.secret) target.secret = newSecret()
    if (Object.entries(patch).every(([key, value]) => api[key as keyof typeof api] === value)) {
      close()
      return true
    }
    const { res } = await save(next)
    if (!res.ok) {
      // Only open the port-busy editor when the daemon reports a collision for this API.
      const expectedKind = native ? 'native' : 'clash'
      if (res.busyPort && target.enabled && (!res.busyKind || res.busyKind === expectedKind)) {
        const busyNum = res.busyPortNum ?? target.port
        setBusyPort(busyNum)
        setDraft(String(busyNum))
        setEditor('port')
      }
      return false
    }
    close()
    return true
  }

  const copy = async (value: string) => {
    try {
      await window.hacbox.writeClipboard(value)
      toast(strings.copied, 'success')
    } catch (err) {
      toast((err as Error).message, 'error')
    }
  }

  const port = Number(draft)
  const url = draft.trim().split('#')[0]
  const error = (() => {
    if (editor === 'port') {
      if (!/^\d{1,5}$/.test(draft) || port < 1024 || port > 65535) return strings.controllerPortError
      if (conflict(port)) return strings.controllerConflict
      if (busyPort === port) return strings.controllerBusy
    }
    if (editor === 'secret' && !/^[!-~]{8,128}$/.test(draft)) return strings.controllerSecretError
    if (editor === 'panel') {
      if (!isValidPanelUrl(url)) return strings.controllerUrlError
      if (panelOrigin(url) === `http://${address}`) return strings.controllerSameUrl
    }
    return ''
  })()

  const title =
    editor === 'port'
      ? strings.controllerPort
      : editor === 'secret'
        ? strings.controllerSecret
        : strings.controllerPanel

  const portDirty = editor === 'port' && (!api.enabled || port !== api.port)
  const secretDirty = editor === 'secret' && draft !== api.secret
  const panelDirty = editor === 'panel' && url !== control.panelUrl

  return (
    <>
      <PrismSwitchRow
        glyph={native ? 'Code' : 'Tune'}
        title={name}
        checked={api.enabled}
        disabled={saving}
        onChange={(enabled) => void apply({ enabled })}
      />
      {api.enabled && (
        <div className="px-3 pb-3">
          <div className="rounded-[16px] overflow-hidden" style={{ backgroundColor: 'var(--hb-block)' }}>
            <PrismSettingRow
              title={strings.controllerPort}
              valueText={address}
              onClick={() => edit('port')}
            />
            <PrismHairlineDivider startIndent={18} />
            <PrismSettingRow
              title={strings.controllerSecret}
              valueText="••••••••"
              onClick={() => edit('secret')}
            />
            <PrismHairlineDivider startIndent={18} />
            {native ? (
              <PrismSwitchRow
                title={strings.controllerNativePanel}
                checked={control.native.dashboard}
                disabled={saving}
                onChange={(dashboard) => void apply({ dashboard })}
              />
            ) : (
              <PrismSettingRow
                title={strings.controllerPanel}
                valueText={panelOrigin(control.panelUrl) ? new URL(panelOrigin(control.panelUrl)).host : strings.controllerEmpty}
                onClick={() => edit('panel')}
              />
            )}
          </div>
        </div>
      )}
      {editor && (
        <PrismDialog open title={`${name} · ${title}`} onClose={close} widthClass="max-w-md">
          <form
            className="space-y-4"
            onSubmit={(event) => {
              event.preventDefault()
              if (error || saving) return
              if (editor === 'port') void apply({ enabled: true, port })
              if (editor === 'secret') void apply({ secret: draft })
              if (editor === 'panel') void apply({ panelUrl: url })
            }}
          >
            <div className="space-y-2.5">
              <PrismTextField
                value={draft}
                disabled={saving}
                onChange={(value) => {
                  if (saving) return
                  if (editor === 'port' && !/^\d{0,5}$/.test(value)) return
                  setBusyPort(undefined)
                  setDraft(value)
                }}
                type={editor === 'secret' && !visible ? 'password' : 'text'}
                placeholder={editor === 'panel' ? strings.controllerEmpty : title}
                mono
                trailing={
                  editor === 'secret' ? (
                    <button
                      type="button"
                      aria-label={visible ? strings.controllerHide : strings.controllerShow}
                      title={visible ? strings.controllerHide : strings.controllerShow}
                      onClick={() => setVisible((v) => !v)}
                      className="h-7 w-7 rounded-full flex items-center justify-center hb-interactive hover:bg-black/[0.06] dark:hover:bg-white/[0.08] active:scale-92 cursor-pointer"
                      style={{ color: 'var(--hb-text-muted)' }}
                    >
                      <HacIcon glyph={visible ? 'EyeOff' : 'Eye'} size={15} />
                    </button>
                  ) : undefined
                }
              />
              {error && (
                <p role="alert" className="text-[12.5px] pl-1" style={{ color: 'var(--hb-red)' }}>
                  {error}
                </p>
              )}
              <div className="flex flex-wrap gap-2">
                {editor === 'port' && (
                  <PrismPillButton
                    size="sm"
                    variant="secondary"
                    disabled={!!error || saving}
                    onClick={() => {
                      const submittedPort = port
                      const shouldSave = portDirty
                      void (async () => {
                        if (shouldSave) {
                          const ok = await apply({ enabled: true, port: submittedPort })
                          if (!ok) return
                          const st = useAppStore.getState().status
                          if (st?.state !== 'RUNNING') {
                            toast(strings.controllerSavedPendingStart, 'info')
                            return
                          }
                          const livePort = native ? st.activeNativePort : st.activeClashPort
                          if (livePort !== submittedPort) {
                            toast(strings.controllerOpenError, 'error')
                            return
                          }
                        }
                        await copy(`http://127.0.0.1:${submittedPort}`)
                      })()
                    }}
                  >
                    {portDirty ? strings.controllerSaveAndCopy : strings.controllerCopyAddress}
                  </PrismPillButton>
                )}
                {editor === 'secret' && (
                  <>
                    <PrismPillButton size="sm" variant="secondary" disabled={saving} onClick={() => setDraft(newSecret())}>
                      {strings.controllerGenerate}
                    </PrismPillButton>
                    <PrismPillButton
                      size="sm"
                      variant="secondary"
                      disabled={!!error || saving}
                      onClick={() => {
                        const submittedSecret = draft
                        const shouldSave = secretDirty
                        const expectedPort = api.port
                        void (async () => {
                          if (shouldSave) {
                            const ok = await apply({ secret: submittedSecret })
                            if (!ok) return
                            const st = useAppStore.getState().status
                            if (st?.state !== 'RUNNING') {
                              toast(strings.controllerSavedPendingStart, 'info')
                              return
                            }
                            const livePort = native ? st.activeNativePort : st.activeClashPort
                            if (livePort !== expectedPort) {
                              toast(strings.controllerOpenError, 'error')
                              return
                            }
                          }
                          await copy(submittedSecret)
                        })()
                      }}
                    >
                      {secretDirty ? strings.controllerSaveAndCopy : strings.controllerCopy}
                    </PrismPillButton>
                  </>
                )}
                {editor === 'panel' && (
                  <>
                    <PrismPillButton size="sm" variant="secondary" disabled={saving} onClick={() => setDraft(defaultPanel)}>
                      MetaCubeXD
                    </PrismPillButton>
                    <PrismPillButton size="sm" variant="secondary" disabled={saving} onClick={() => setDraft('')}>
                      {strings.controllerNone}
                    </PrismPillButton>
                    {url && !error && (
                      <PrismPillButton
                        size="sm"
                        variant="secondary"
                        disabled={saving}
                        onClick={() => {
                          const submittedUrl = url
                          const shouldSave = panelDirty
                          const expectedPort = api.port
                          void (async () => {
                            if (shouldSave) {
                              const ok = await apply({ panelUrl: submittedUrl })
                              if (!ok) return
                              const st = useAppStore.getState().status
                              if (st?.state !== 'RUNNING') {
                                toast(strings.controllerSavedPendingStart, 'info')
                                return
                              }
                              if (st.activeClashPort !== expectedPort) {
                                toast(strings.controllerOpenError, 'error')
                                return
                              }
                            }
                            await window.hacbox
                              .openExternal(submittedUrl)
                              .catch(() => toast(strings.controllerOpenError, 'error'))
                          })()
                        }}
                      >
                        {panelDirty ? strings.controllerSaveAndOpen : strings.controllerOpen}
                      </PrismPillButton>
                    )}
                  </>
                )}
              </div>
            </div>
            <div className="flex justify-end gap-2">
              <PrismPillButton variant="ghost" onClick={close}>
                {strings.cancel}
              </PrismPillButton>
              <PrismPillButton type="submit" variant="primary" disabled={!!error || saving}>
                {strings.save}
              </PrismPillButton>
            </div>
          </form>
        </PrismDialog>
      )}
    </>
  )
}
