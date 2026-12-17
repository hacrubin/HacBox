import React, { useEffect, useState } from 'react'
import { resolveStrings } from '@/i18n/strings'
import { PrismMasonryColumns, PrismPageShell } from '@/prism/PrismLayout'
import {
  FlClashColorSwatch,
  PrismCard,
  PrismDialog,
  PrismGroupLabel,
  PrismGroupedCard,
  PrismHairlineDivider,
  PrismPillButton,
  PrismSegmentedControl,
  PrismSettingRow,
  PrismSwitchRow,
  PrismTextField,
  ThemeModePreviewTile
} from '@/prism/PrismKit'
import { useAppStore } from '@/store/useAppStore'
import { HACBOX_PALETTES } from '@/theme/palettes'
import type { AppLanguage, AppSettings } from '@shared/types'
import { ExternalControllerRows } from './ExternalController'

interface TextEditorState {
  title: string
  value: string
  mono?: boolean
  type?: string
  placeholder?: string
  validate?: (val: string) => string | undefined
  onApply: (val: string) => void
}

export const SettingsPage: React.FC<{ embedded?: boolean }> = ({ embedded = false }) => {
  const settings = useAppStore((s) => s.settings)
  const meta = useAppStore((s) => s.meta)
  const status = useAppStore((s) => s.status)
  const privilege = useAppStore((s) => s.privilege)
  const updateState = useAppStore((s) => s.updateState)
  const updateSettings = useAppStore((s) => s.updateSettings)
  const installPrivilege = useAppStore((s) => s.installPrivilege)
  const uninstallPrivilege = useAppStore((s) => s.uninstallPrivilege)
  const bootstrap = useAppStore((s) => s.bootstrap)
  const openGuide = useAppStore((s) => s.openGuide)
  const openSubPage = useAppStore((s) => s.openSubPage)
  const goBack = useAppStore((s) => s.goBack)
  const toast = useAppStore((s) => s.toast)

  const [systemDark, setSystemDark] = useState(
    () => window.matchMedia?.('(prefers-color-scheme: dark)').matches ?? false
  )
  const [privBusy, setPrivBusy] = useState(false)
  const [textEditor, setTextEditor] = useState<TextEditorState | null>(null)
  const editorError = textEditor?.validate?.(textEditor.value)
  const [previewJson, setPreviewJson] = useState<string | null>(null)
  const [importOpen, setImportOpen] = useState(false)
  const [importRaw, setImportRaw] = useState('')

  useEffect(() => {
    const mq = window.matchMedia('(prefers-color-scheme: dark)')
    const listener = (e: MediaQueryListEvent) => setSystemDark(e.matches)
    mq.addEventListener('change', listener)
    return () => mq.removeEventListener('change', listener)
  }, [])

  if (!settings) return null

  const strings = resolveStrings(settings.language || 'ZH_CN')
  const isDark = settings.themeMode === 'DARK' || (settings.themeMode === 'SYSTEM' && systemDark)
  const safeAccentIdx = Math.max(0, Math.min(HACBOX_PALETTES.length - 1, settings.seedColorIndex || 0))
  const activeAccentName = strings.accentColorNames[safeAccentIdx] || HACBOX_PALETTES[safeAccentIdx].name

  const handleExportBackup = async () => {
    try {
      const res = await window.hacbox.rpc<{ json: string }>('backup/export')
      await window.hacbox.writeClipboard(res.json)
      toast(strings.backupCopiedMsg, 'success')
    } catch (err) {
      toast((err as Error).message, 'error')
    }
  }

  const handleImportBackup = async () => {
    try {
      await window.hacbox.rpc('backup/import', { json: importRaw })
      await bootstrap()
      setImportOpen(false)
      setImportRaw('')
      toast(strings.backupRestoredMsg, 'success')
    } catch (err) {
      toast((err as Error).message, 'error')
    }
  }

  const handlePreviewConfig = async () => {
    try {
      const res = await window.hacbox.rpc<{ configJson: string }>('core/previewConfig')
      setPreviewJson(res.configJson)
    } catch (err) {
      toast((err as Error).message, 'error')
    }
  }

  const leftColumn = (
    <>
      {/* 1. Appearance (zero verbose prose subtitles — 1:1 Android SettingsScreen purity) */}
      <section className="space-y-3">
        <div>
          <PrismGroupLabel text={strings.settingsAppearance} />
          <PrismCard padding="p-3.5" radius={24}>
            <div className="grid grid-cols-3 gap-3">
              <ThemeModePreviewTile
                mode="LIGHT"
                label={strings.themeLight}
                selected={settings.themeMode === 'LIGHT'}
                pureBlack={settings.pureBlackDark}
                onClick={() => void updateSettings({ themeMode: 'LIGHT' }, false)}
              />
              <ThemeModePreviewTile
                mode="DARK"
                label={strings.themeDark}
                selected={settings.themeMode === 'DARK'}
                pureBlack={settings.pureBlackDark}
                onClick={() => void updateSettings({ themeMode: 'DARK' }, false)}
              />
              <ThemeModePreviewTile
                mode="SYSTEM"
                label={strings.themeSystem}
                selected={settings.themeMode === 'SYSTEM'}
                pureBlack={settings.pureBlackDark}
                onClick={() => void updateSettings({ themeMode: 'SYSTEM' }, false)}
              />
            </div>
          </PrismCard>
        </div>

        <div>
          <div className="flex items-center justify-between px-3.5 pb-1.5 pt-1">
            <span className="text-[12px] font-medium" style={{ color: 'var(--hb-text-muted)' }}>
              {strings.accentColor}
            </span>
            <span className="text-[12px] font-semibold" style={{ color: 'var(--hb-primary)' }}>
              {activeAccentName}
            </span>
          </div>
          <PrismCard padding="px-3.5 py-3" radius={24}>
            <div className="grid grid-cols-4 sm:grid-cols-8 gap-1.5 justify-items-center">
              {HACBOX_PALETTES.map((pal, idx) => (
                <FlClashColorSwatch
                  key={pal.name}
                  color={isDark ? pal.primaryDark : pal.primaryLight}
                  name={strings.accentColorNames[idx] || pal.name}
                  selected={safeAccentIdx === idx}
                  onClick={() => void updateSettings({ seedColorIndex: idx }, false)}
                />
              ))}
            </div>
          </PrismCard>
        </div>

        <PrismGroupedCard>
          <PrismSwitchRow
            glyph="Tune"
            title={strings.pureBlack}
            checked={settings.pureBlackDark}
            onChange={(v) => void updateSettings({ pureBlackDark: v }, false)}
          />
          <PrismHairlineDivider startIndent={52} />
          <PrismSettingRow
            glyph="Info"
            title={strings.language}
            trailing={
              <PrismSegmentedControl
                value={settings.language}
                options={[
                  { value: 'SYSTEM', label: strings.langSystem },
                  { value: 'ZH_CN', label: '简中' },
                  { value: 'ZH_TW', label: '繁中' },
                  { value: 'EN', label: 'EN' }
                ]}
                onChange={(v) => void updateSettings({ language: v as AppLanguage }, false)}
              />
            }
          />
        </PrismGroupedCard>
      </section>

      {/* 2. System Integration */}
      <section>
        <PrismGroupLabel text={strings.settingsSystem} />
        <PrismGroupedCard>
          <PrismSettingRow
            glyph="Route"
            title={(settings.language || '').toUpperCase().startsWith('EN') ? 'Proxy Mode' : '代理模式'}
            trailing={
              <PrismSegmentedControl
                value={settings.policyGroupsEnabled ? 'POLICY' : 'NODES'}
                options={[
                  { value: 'NODES', label: (settings.language || '').toUpperCase().startsWith('EN') ? 'Nodes' : '节点' },
                  { value: 'POLICY', label: (settings.language || '').toUpperCase().startsWith('EN') ? 'Policy' : '策略组' }
                ]}
                onChange={(v) => {
                  const enabled = v === 'POLICY'
                  void (async () => {
                    const st = useAppStore.getState()
                    if (enabled && st.policyGroups.length === 0) {
                      // Applying the preset also enables policy mode and reloads the running core.
                      if (await st.applyPolicyTemplate()) st.setEgressTargetGroupTag(null)
                      return
                    }
                    st.setEgressTargetGroupTag(null)
                    await updateSettings({ policyGroupsEnabled: enabled }, true)
                  })()
                }}
              />
            }
          />
          <PrismHairlineDivider startIndent={52} />
          <PrismSwitchRow
            glyph="Play"
            title={strings.launchAtLoginLabel}
            checked={settings.launchAtLogin}
            onChange={(v) => void updateSettings({ launchAtLogin: v }, false)}
          />
          <PrismHairlineDivider startIndent={52} />
          <PrismSwitchRow
            glyph="Bolt"
            title={strings.autoConnectLabel}
            checked={settings.autoConnect}
            onChange={(v) => void updateSettings({ autoConnect: v }, false)}
          />
          <PrismHairlineDivider startIndent={52} />
          <PrismSwitchRow
            glyph="Apps"
            title={strings.closeToTrayLabel}
            checked={settings.closeToTray}
            onChange={(v) => void updateSettings({ closeToTray: v }, false)}
          />
          <PrismHairlineDivider startIndent={52} />
          <PrismSwitchRow
            glyph="Dashboard"
            title={strings.startMinimizedLabel}
            checked={settings.startMinimized}
            onChange={(v) => void updateSettings({ startMinimized: v }, false)}
          />
          <PrismHairlineDivider startIndent={52} />
          <PrismSwitchRow
            glyph="Tune"
            title={strings.autoLightweightLabel}
            checked={Boolean(settings.autoLightweight)}
            detached={Boolean(settings.autoLightweight)}
            onChange={(v) => void updateSettings({ autoLightweight: v }, false)}
          />
          {settings.autoLightweight && (
            <div className="px-3 pb-3 pt-0.5">
              <div className="rounded-[16px] overflow-hidden" style={{ backgroundColor: 'var(--hb-block)' }}>
                <PrismSettingRow
                  title={strings.lightweightModeLabel}
                  trailing={
                    <PrismSegmentedControl
                      variant="inset"
                      value={settings.lightweightMode === 'CORE' ? 'CORE' : 'TRAY'}
                      options={[
                        { value: 'TRAY', label: strings.lightweightTray, hint: strings.lightweightTrayHint },
                        { value: 'CORE', label: strings.lightweightCore, hint: strings.lightweightCoreHint }
                      ]}
                      onChange={(v) => void updateSettings({ lightweightMode: v === 'CORE' ? 'CORE' : 'TRAY' }, false)}
                    />
                  }
                />
                <PrismHairlineDivider startIndent={18} />
                <PrismSettingRow
                  title={strings.lightweightDelayLabel}
                  valueText={`${settings.lightweightDelaySec || 60}s`}
                  onClick={() =>
                    setTextEditor({
                      title: strings.lightweightDelayLabel,
                      value: String(settings.lightweightDelaySec || 60),
                      type: 'number',
                      mono: true,
                      validate: (v) =>
                        /^\d+$/.test(v) && Number(v) >= 1 && Number(v) <= 3600
                          ? undefined
                          : strings.lightweightDelayRange,
                      onApply: (v) => void updateSettings({ lightweightDelaySec: Number(v) }, false)
                    })
                  }
                />
              </div>
            </div>
          )}
          {privilege && (
            <>
              <PrismHairlineDivider startIndent={52} />
              <PrismSettingRow
                glyph="Key"
                title={strings.privServiceRowLabel}
                valueText={
                  privilege.tunReady
                    ? strings.tunReadyTag
                    : privilege.serviceInstalled && privilege.platform !== 'darwin'
                      ? strings.privNeedUpdateWin
                      : strings.tunNeedAuthTag
                }
                showChevron={false}
                trailing={
                  privilege.tunReady ? (
                    <PrismPillButton
                      size="sm"
                      variant="danger"
                      disabled={privBusy}
                      onClick={async () => {
                        setPrivBusy(true)
                        await uninstallPrivilege()
                        setPrivBusy(false)
                      }}
                    >
                      {privilege.platform === 'darwin' ? strings.privUninstallMac : strings.privUninstallWin}
                    </PrismPillButton>
                  ) : (
                    <PrismPillButton
                      size="sm"
                      variant="primary"
                      disabled={privBusy}
                      onClick={async () => {
                        setPrivBusy(true)
                        await installPrivilege()
                        setPrivBusy(false)
                      }}
                    >
                      {privBusy
                        ? strings.authorizing
                        : privilege.platform === 'darwin'
                          ? strings.privInstallMac
                          : privilege.serviceInstalled
                            ? strings.privUpdateWin
                            : strings.privInstallWin}
                    </PrismPillButton>
                  )
                }
              />
            </>
          )}
        </PrismGroupedCard>
      </section>

      {/* 3. About & Backup */}
      <section>
        <PrismGroupLabel text={strings.settingsAbout} />
        <PrismGroupedCard>
          <PrismSettingRow
            glyph="Update"
            title={strings.navUpdates}
            valueText={
              updateState?.hasUpdate && updateState.release
                ? updateState.release.latestTag
                : `v${meta?.appVersion || '0.2.4'}`
            }
            onClick={() => openSubPage('updates')}
          />
          <PrismHairlineDivider startIndent={52} />
          <PrismSwitchRow
            glyph="Sync"
            title={strings.autoCheckUpdateLabel}
            checked={settings.autoCheckUpdate !== false}
            onChange={(v) => void updateSettings({ autoCheckUpdate: v }, false)}
          />
          <PrismHairlineDivider startIndent={52} />
          <PrismSettingRow
            glyph="Help"
            title={strings.usageGuideTitle}
            onClick={openGuide}
          />
          <PrismHairlineDivider startIndent={52} />
          <PrismSettingRow
            glyph="Memory"
            title={strings.coreVersionLabel}
            valueText={`sing-box ${status?.singBoxVersion || '1.14.6'}`}
            showChevron={false}
          />
          <PrismHairlineDivider startIndent={52} />
          <PrismSettingRow
            glyph="Info"
            title={strings.platformLabel}
            valueText={`${meta?.platform || ''}/${meta?.arch || ''}`}
            showChevron={false}
          />
          <PrismHairlineDivider startIndent={52} />
          <PrismSettingRow
            glyph="Folder"
            title={strings.openDataDir}
            valueText={meta?.dataDir}
            onClick={() => void window.hacbox.openDataDir()}
          />
          <PrismHairlineDivider startIndent={52} />
          <PrismSettingRow
            glyph="Code"
            title={strings.previewConfigBtn}
            onClick={() => void handlePreviewConfig()}
          />
          <PrismHairlineDivider startIndent={52} />
          <PrismSettingRow
            glyph="Download"
            title={strings.exportBackupBtn}
            onClick={() => void handleExportBackup()}
          />
          <PrismHairlineDivider startIndent={52} />
          <PrismSettingRow
            glyph="Clipboard"
            title={strings.importBackupBtn}
            onClick={() => setImportOpen(true)}
          />
        </PrismGroupedCard>
      </section>
    </>
  )

  const rightColumn = (
    <>
      {/* 4. Network & Core */}
      <section>
        <PrismGroupLabel text={strings.settingsCore} />
        <PrismGroupedCard>
          <PrismSettingRow
            glyph="LocalProxy"
            title={strings.mixedPortLabel}
            valueText={String(settings.mixedPort)}
            onClick={() =>
              setTextEditor({
                title: strings.mixedPortLabel,
                value: String(settings.mixedPort),
                mono: true,
                type: 'number',
                onApply: (v) => {
                  const port = Math.max(1024, Math.min(65535, Number(v) || 2080))
                  const api = settings.externalController
                  if ((api?.enabled && port === api.port) || (api?.native?.enabled && port === api.native.port)) {
                    toast(strings.controllerConflict, 'error')
                    return
                  }
                  void updateSettings({ mixedPort: port }, true)
                }
              })
            }
          />
          <PrismHairlineDivider startIndent={52} />
          <PrismSwitchRow
            glyph="Connections"
            title={strings.allowLanLabel}
            checked={settings.allowLan}
            onChange={(v) => void updateSettings({ allowLan: v }, true)}
          />
          <PrismHairlineDivider startIndent={52} />
          <PrismSettingRow
            glyph="Memory"
            title={strings.tunStackLabel}
            trailing={
              <PrismSegmentedControl
                value={settings.tunStack}
                options={[
                  { value: 'gvisor', label: 'gVisor' },
                  { value: 'mixed', label: 'Mixed' },
                  { value: 'system', label: 'System' }
                ]}
                onChange={(v) => void updateSettings({ tunStack: v as AppSettings['tunStack'] }, true)}
              />
            }
          />
          <PrismHairlineDivider startIndent={52} />
          <PrismSettingRow
            glyph="Tune"
            title={strings.tunMtuLabel}
            valueText={String(settings.tunMtu)}
            onClick={() =>
              setTextEditor({
                title: strings.tunMtuLabel,
                value: String(settings.tunMtu),
                mono: true,
                type: 'number',
                onApply: (v) => {
                  const mtu = Math.max(1280, Math.min(9000, Number(v) || settings.tunMtu))
                  void updateSettings({ tunMtu: mtu }, true)
                }
              })
            }
          />
          <PrismHairlineDivider startIndent={52} />
          <PrismSwitchRow
            glyph="Route"
            title={strings.strictRouteLabel}
            checked={settings.strictRoute}
            onChange={(v) => void updateSettings({ strictRoute: v }, true)}
          />
          <PrismHairlineDivider startIndent={52} />
          <PrismSwitchRow
            glyph="Search"
            title={strings.sniffLabel}
            checked={settings.sniffEnabled}
            onChange={(v) => void updateSettings({ sniffEnabled: v }, true)}
          />
          <PrismHairlineDivider startIndent={52} />
          <PrismSwitchRow
            glyph="Route"
            title={strings.bypassLanLabel}
            checked={settings.bypassLan}
            onChange={(v) => void updateSettings({ bypassLan: v, bypassLanInCore: v }, true)}
          />
          <PrismHairlineDivider startIndent={52} />
          <PrismSettingRow
            glyph="Traffic"
            title={strings.ipv6ModeLabel}
            trailing={
              <PrismSegmentedControl
                value={settings.ipv6Mode}
                options={[
                  { value: 'DISABLE', label: strings.ipv6Disable },
                  { value: 'ENABLE', label: strings.ipv6Enable },
                  { value: 'PREFER', label: strings.ipv6Prefer },
                  { value: 'ONLY', label: strings.ipv6Only }
                ]}
                onChange={(v) => void updateSettings({ ipv6Mode: v as AppSettings['ipv6Mode'] }, true)}
              />
            }
          />
          <PrismHairlineDivider startIndent={52} />
          <PrismSettingRow
            glyph="Cloud"
            title={strings.ruleSetSourceLabel}
            trailing={
              <PrismSegmentedControl
                value={settings.ruleSetSource}
                options={[
                  { value: 'JSDELIVR_FIRST', label: strings.ruleSetJsdelivr },
                  { value: 'GITHUB_FIRST', label: strings.ruleSetGithub }
                ]}
                onChange={(v) =>
                  void updateSettings({ ruleSetSource: v as AppSettings['ruleSetSource'] }, false)
                }
              />
            }
          />
        </PrismGroupedCard>
      </section>

      <ExternalControllerRows settings={settings} />

      {/* 5. DNS & Test */}
      <section>
        <PrismGroupLabel text={strings.settingsDns} />
        <PrismGroupedCard>
          <PrismSwitchRow
            glyph="Route"
            title={strings.enableDnsRoutingLabel}
            checked={settings.enableDnsRouting}
            onChange={(v) => void updateSettings({ enableDnsRouting: v }, true)}
          />
          <PrismHairlineDivider startIndent={52} />
          <PrismSwitchRow
            glyph="Bolt"
            title={strings.enableFakeDnsLabel}
            checked={settings.enableFakeDns}
            onChange={(v) => void updateSettings({ enableFakeDns: v }, true)}
          />
          <PrismHairlineDivider startIndent={52} />
          <PrismSettingRow
            glyph="Cloud"
            title={strings.remoteDnsLabel}
            valueText={settings.remoteDns}
            onClick={() =>
              setTextEditor({
                title: strings.remoteDnsLabel,
                value: settings.remoteDns,
                mono: true,
                placeholder: 'https://1.1.1.1/dns-query',
                onApply: (v) => {
                  if (v.trim()) void updateSettings({ remoteDns: v.trim() }, true)
                }
              })
            }
          />
          <PrismHairlineDivider startIndent={52} />
          <PrismSettingRow
            glyph="LocalProxy"
            title={strings.directDnsLabel}
            valueText={settings.directDns}
            onClick={() =>
              setTextEditor({
                title: strings.directDnsLabel,
                value: settings.directDns,
                mono: true,
                placeholder: 'https://223.5.5.5/dns-query',
                onApply: (v) => {
                  if (v.trim()) void updateSettings({ directDns: v.trim() }, true)
                }
              })
            }
          />
          <PrismHairlineDivider startIndent={52} />
          <PrismSettingRow
            glyph="Speed"
            title={strings.urlTestUrlLabel}
            valueText={settings.urlTestUrl}
            onClick={() =>
              setTextEditor({
                title: strings.urlTestUrlLabel,
                value: settings.urlTestUrl,
                mono: true,
                placeholder: 'https://www.gstatic.com/generate_204',
                onApply: (v) => {
                  if (v.trim()) void updateSettings({ urlTestUrl: v.trim() }, false)
                }
              })
            }
          />
          <PrismHairlineDivider startIndent={52} />
          <PrismSettingRow
            glyph="Bolt"
            title={strings.urlTestConcurrencyLabel}
            valueText={String(settings.urlTestConcurrency)}
            onClick={() =>
              setTextEditor({
                title: strings.urlTestConcurrencyLabel,
                value: String(settings.urlTestConcurrency),
                mono: true,
                type: 'number',
                onApply: (v) => {
                  const n = Math.max(1, Math.min(32, Number(v) || 8))
                  void updateSettings({ urlTestConcurrency: n }, false)
                }
              })
            }
          />
        </PrismGroupedCard>
      </section>
    </>
  )

  return (
    <PrismPageShell
      title={strings.navSettings}
      showBack={!embedded}
      onBack={goBack}
      embedded={embedded}
    >
      <PrismMasonryColumns left={leftColumn} right={rightColumn} breakpoint={820} gap={18} />

      <PrismDialog
        open={Boolean(textEditor)}
        title={textEditor?.title || ''}
        onClose={() => setTextEditor(null)}
        widthClass="max-w-md"
      >
        {textEditor && (
          <form
            className="space-y-4"
            onSubmit={(e) => {
              e.preventDefault()
              if (editorError) return
              textEditor.onApply(textEditor.value)
              setTextEditor(null)
            }}
          >
            <PrismTextField
              value={textEditor.value}
              mono={textEditor.mono}
              type={textEditor.type}
              placeholder={textEditor.placeholder}
              onChange={(v) => setTextEditor({ ...textEditor, value: v })}
            />
            {editorError && (
              <div role="alert" className="text-[12.5px] pl-1" style={{ color: 'var(--hb-red)' }}>
                {editorError}
              </div>
            )}
            <div className="flex justify-end gap-2">
              <PrismPillButton variant="ghost" onClick={() => setTextEditor(null)}>
                {strings.cancel}
              </PrismPillButton>
              <PrismPillButton type="submit" variant="primary" disabled={!!editorError}>
                {strings.save}
              </PrismPillButton>
            </div>
          </form>
        )}
      </PrismDialog>

      <PrismDialog
        open={Boolean(previewJson)}
        title={strings.previewConfigTitle}
        onClose={() => setPreviewJson(null)}
        widthClass="max-w-2xl"
      >
        <div className="space-y-3">
          <pre
            className="p-3.5 rounded-[16px] text-[11.5px] hb-mono overflow-auto max-h-[58vh] hb-select-text"
            style={{ backgroundColor: 'var(--hb-block)' }}
          >
            {previewJson}
          </pre>
          <div className="flex justify-end gap-2">
            <PrismPillButton
              size="sm"
              glyph="Copy"
              onClick={async () => {
                if (previewJson) {
                  await window.hacbox.writeClipboard(previewJson)
                  toast(strings.copied, 'success')
                }
              }}
            >
              JSON
            </PrismPillButton>
            <PrismPillButton size="sm" variant="primary" onClick={() => setPreviewJson(null)}>
              {strings.close}
            </PrismPillButton>
          </div>
        </div>
      </PrismDialog>

      <PrismDialog open={importOpen} title={strings.importBackupTitle} onClose={() => setImportOpen(false)}>
        <div className="space-y-4">
          <PrismTextField
            multiline
            rows={8}
            mono
            value={importRaw}
            onChange={setImportRaw}
            placeholder={strings.importBackupPlaceholder}
          />
          <div className="flex justify-end gap-2">
            <PrismPillButton variant="ghost" onClick={() => setImportOpen(false)}>
              {strings.cancel}
            </PrismPillButton>
            <PrismPillButton variant="primary" onClick={() => void handleImportBackup()}>
              {strings.restoreBtn}
            </PrismPillButton>
          </div>
        </div>
      </PrismDialog>
    </PrismPageShell>
  )
}
