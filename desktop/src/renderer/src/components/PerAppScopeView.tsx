import React, { useEffect, useMemo, useState } from 'react'
import { resolveStrings } from '@/i18n/strings'
import { AppBundleIcon } from '@/prism/AppBrandIcons'
import { HacIcon } from '@/prism/HacIcon'
import { PrismFluidGrid, PrismPageShell, PrismToolbar } from '@/prism/PrismLayout'
import {
  PrismCard,
  PrismCheckbox,
  PrismDialog,
  PrismGroupLabel,
  PrismPillButton,
  PrismSearchBar,
  PrismSegmentedControl,
  PrismSelect,
  PrismSwitch,
  PrismTextField,
  PrismTooltip,
  PrismTopIconButton,
  TinyTagPill
} from '@/prism/PrismKit'
import { useAppStore } from '@/store/useAppStore'
import type {
  AppBundleCategory,
  AppBundleInfo,
  InstalledAppInfo,
  PerAppEntry,
  PerAppMatchMode,
  RunningProcessInfo
} from '@shared/types'

export type PerAppScope = 'winbridge' | 'tun'

type SubTab = 'bundles' | 'installed' | 'running' | 'selected'

const BUNDLE_CATEGORIES: AppBundleCategory[] = ['ai_ide', 'dev_tools', 'chat_media', 'browser', 'gaming']

function parentDirOf(filePath: string): string {
  const normalized = filePath.replace(/[\\/]+$/, '')
  const idx = Math.max(normalized.lastIndexOf('\\'), normalized.lastIndexOf('/'))
  return idx > 0 ? normalized.slice(0, idx) : normalized
}

export const PerAppScopeView: React.FC<{ scope: PerAppScope; embedded?: boolean }> = ({
  scope,
  embedded = false
}) => {
  const settings = useAppStore((s) => s.settings)
  const privilege = useAppStore((s) => s.privilege)
  const meta = useAppStore((s) => s.meta)
  const appBundles = useAppStore((s) => s.appBundles)
  const bundlesLoading = useAppStore((s) => s.bundlesLoading)
  const syncingBundleIds = useAppStore((s) => s.syncingBundleIds)
  const installedApps = useAppStore((s) => s.installedApps)
  const runningProcesses = useAppStore((s) => s.runningProcesses)
  const appsLoading = useAppStore((s) => s.appsLoading)
  const processesLoading = useAppStore((s) => s.processesLoading)

  const updateSettings = useAppStore((s) => s.updateSettings)
  const loadAppBundles = useAppStore((s) => s.loadAppBundles)
  const toggleAppBundle = useAppStore((s) => s.toggleAppBundle)
  const syncLocalTool = useAppStore((s) => s.syncLocalTool)
  const loadInstalledApps = useAppStore((s) => s.loadInstalledApps)
  const loadRunningProcesses = useAppStore((s) => s.loadRunningProcesses)
  const installPrivilege = useAppStore((s) => s.installPrivilege)
  const goBack = useAppStore((s) => s.goBack)
  const toast = useAppStore((s) => s.toast)

  const isWinBridge = scope === 'winbridge'
  const isMac = (privilege?.platform || meta?.platform) === 'darwin'
  const strings = resolveStrings(settings?.language || 'ZH_CN')

  const [subTab, setSubTab] = useState<SubTab>(() => (isWinBridge || isMac ? 'bundles' : 'installed'))
  const [query, setQuery] = useState('')
  const [onlySelected, setOnlySelected] = useState(false)
  const [privBusy, setPrivBusy] = useState(false)
  const [showManual, setShowManual] = useState(false)
  const [manualName, setManualName] = useState('')
  const [manualMode, setManualMode] = useState<PerAppMatchMode>('process_name')
  const [manualPattern, setManualPattern] = useState('')

  useEffect(() => {
    let cancelled = false
    const hadApps = installedApps.length > 0
    const hadBundles = appBundles.length > 0
    // Refresh installed apps first, then re-evaluate App Bundles from the exact same Go snapshot
    // (refresh: false hits the freshly populated cache with zero extra system scan).
    void loadInstalledApps({ silent: hadApps, force: true }).finally(() => {
      if (!cancelled) {
        void loadAppBundles(false, { silent: hadBundles })
      }
    })
    void loadRunningProcesses()
    return () => {
      cancelled = true
    }
  }, [])

  const entries: PerAppEntry[] = isWinBridge
    ? settings?.winBridgeEntries || []
    : settings?.perAppEntries || []
  const enabledBundleIds: string[] = isWinBridge
    ? settings?.winBridgeBundles || []
    : settings?.tunAppBundles || []

  const saveEntries = async (next: PerAppEntry[]) => {
    if (isWinBridge) {
      await updateSettings({ winBridgeEntries: next }, Boolean(settings?.winBridgeEnabled))
    } else {
      await updateSettings({ perAppEntries: next }, Boolean(settings?.tunEnabled))
    }
  }

  const enabledEntryCount = entries.filter((e) => e.enabled).length
  const totalSelectedCount = enabledBundleIds.length + enabledEntryCount
  const allSelectedTabCount = enabledBundleIds.length + entries.length

  const matchModeOptions: { value: PerAppMatchMode; label: string }[] = [
    { value: 'dir_prefix', label: strings.matchModeDirPrefix },
    { value: 'bundle_prefix', label: strings.matchModeBundlePrefix },
    { value: 'exact_path', label: strings.matchModeExactPath },
    { value: 'process_name', label: strings.matchModeProcessName },
    { value: 'regex', label: strings.matchModeRegex }
  ]

  const entryKeyMatch = (target: string, e: PerAppEntry) => {
    const t = target.toLowerCase()
    return e.id.toLowerCase() === t || e.execPath.toLowerCase() === t || e.pattern.toLowerCase() === t
  }

  const toggleInstalledApp = async (app: InstalledAppInfo) => {
    const existing = entries.find((e) => entryKeyMatch(app.execPath, e) || entryKeyMatch(app.installDir, e))
    let next: PerAppEntry[]
    if (existing) {
      next = entries.filter((e) => e.id !== existing.id)
    } else {
      const mode: PerAppMatchMode = app.platform === 'darwin' ? 'bundle_prefix' : 'dir_prefix'
      const pattern = app.installDir
      next = [
        {
          id: `${mode}:${pattern.toLowerCase()}`,
          name: app.name,
          execPath: app.execPath,
          matchMode: mode,
          pattern,
          enabled: true
        },
        ...entries
      ]
    }
    await saveEntries(next)
  }

  const toggleRunningProc = async (proc: RunningProcessInfo) => {
    const existing = entries.find((e) => entryKeyMatch(proc.execPath, e))
    let next: PerAppEntry[]
    if (existing) {
      next = entries.filter((e) => e.id !== existing.id)
    } else {
      const isBundle = proc.execPath.includes('.app/')
      const mode: PerAppMatchMode = isBundle ? 'bundle_prefix' : 'exact_path'
      const pattern = isBundle ? proc.dir : proc.execPath
      next = [
        {
          id: `${mode}:${pattern.toLowerCase()}`,
          name: proc.name,
          execPath: proc.execPath,
          matchMode: mode,
          pattern,
          enabled: true
        },
        ...entries
      ]
    }
    await saveEntries(next)
  }

  const handlePickPath = async (kind: 'file' | 'directory') => {
    const picked = await window.hacbox.pickPath(kind, kind === 'file' ? strings.addByFile : strings.addByDir)
    if (!picked) return
    const isBundle = picked.endsWith('.app')
    const mode: PerAppMatchMode =
      isBundle ? 'bundle_prefix' : kind === 'directory' ? 'dir_prefix' : 'exact_path'
    const baseName = picked.split(/[\\/]/).filter(Boolean).pop() || picked
    const id = `${mode}:${picked.toLowerCase()}`
    if (entries.some((e) => e.id === id)) {
      toast(strings.alreadyInList, 'info')
      return
    }
    const next: PerAppEntry[] = [
      { id, name: baseName, execPath: picked, matchMode: mode, pattern: picked, enabled: true },
      ...entries
    ]
    await saveEntries(next)
    toast(strings.addedToAppProxy(baseName), 'success')
  }

  const handleAddManual = async (e: React.FormEvent) => {
    e.preventDefault()
    if (!manualPattern.trim()) return
    const pat = manualPattern.trim()
    const id = `${manualMode}:${pat.toLowerCase()}`
    const name = manualName.trim() || pat
    const next: PerAppEntry[] = [
      {
        id,
        name,
        execPath: pat,
        matchMode: manualMode,
        pattern: pat,
        enabled: true
      },
      ...entries.filter((x) => x.id !== id)
    ]
    await saveEntries(next)
    setManualName('')
    setManualPattern('')
    setShowManual(false)
    toast(strings.addedToAppProxy(name), 'success')
  }

  const handleEntryModeChange = (entry: PerAppEntry, nextMode: PerAppMatchMode) => {
    let nextPattern = entry.pattern
    if (nextMode === 'exact_path' && entry.execPath) {
      nextPattern = entry.execPath
    } else if (nextMode === 'dir_prefix' && entry.execPath) {
      nextPattern = entry.execPath.toLowerCase().endsWith('.exe') ? parentDirOf(entry.execPath) : entry.execPath
    } else if (nextMode === 'process_name' && entry.execPath) {
      nextPattern = entry.execPath.split(/[\\/]/).filter(Boolean).pop() || entry.pattern
    }
    const next = entries.map((e) =>
      e.id === entry.id ? { ...e, matchMode: nextMode, pattern: nextPattern } : e
    )
    void saveEntries(next)
  }

  const filteredInstalled = useMemo(() => {
    const q = query.trim().toLowerCase()
    return installedApps.filter((a) => {
      if (onlySelected) {
        const selected = entries.some((e) => entryKeyMatch(a.execPath, e) || entryKeyMatch(a.installDir, e))
        if (!selected) return false
      }
      if (!q) return true
      return (
        a.name.toLowerCase().includes(q) ||
        a.execPath.toLowerCase().includes(q) ||
        (a.bundleId || '').toLowerCase().includes(q)
      )
    })
  }, [installedApps, entries, query, onlySelected])

  const filteredProcs = useMemo(() => {
    const q = query.trim().toLowerCase()
    return runningProcesses.filter((p) => {
      if (onlySelected && !entries.some((e) => entryKeyMatch(p.execPath, e))) return false
      if (!q) return true
      return p.name.toLowerCase().includes(q) || p.execPath.toLowerCase().includes(q)
    })
  }, [runningProcesses, entries, query, onlySelected])

  const bundleCatLabel = (cat: AppBundleCategory) => {
    switch (cat) {
      case 'ai_ide':
        return strings.bundleCatAiIde
      case 'dev_tools':
        return strings.bundleCatDevTools
      case 'chat_media':
        return strings.bundleCatChatMedia
      case 'browser':
        return strings.bundleCatBrowser
      case 'gaming':
        return strings.bundleCatGaming
    }
  }

  const groupedBundles = useMemo(() => {
    const q = query.trim().toLowerCase()
    const enabledSet = new Set(enabledBundleIds)
    const groups: { category: AppBundleCategory; items: AppBundleInfo[] }[] = []
    for (const cat of BUNDLE_CATEGORIES) {
      const items = appBundles
        .filter((b) => b.category === cat)
        .filter((b) => {
          const isOn = enabledSet.has(b.id)
          if (onlySelected && !isOn && !(isWinBridge && b.syncActive)) return false
          if (!q) return true
          return (
            b.name.toLowerCase().includes(q) ||
            b.id.toLowerCase().includes(q) ||
            (b.processHints || []).some((p) => p.toLowerCase().includes(q)) ||
            (b.detectedPaths || []).some((p) => p.toLowerCase().includes(q))
          )
        })
        .sort((a, b) => Number(b.installed) - Number(a.installed))
      if (items.length > 0) {
        groups.push({ category: cat, items })
      }
    }
    return groups
  }, [appBundles, enabledBundleIds, query, onlySelected, isWinBridge])

  const selectedBundles = useMemo(() => {
    const q = query.trim().toLowerCase()
    const enabledSet = new Set(enabledBundleIds)
    return appBundles.filter((b) => {
      if (!enabledSet.has(b.id)) return false
      if (!q) return true
      return (
        b.name.toLowerCase().includes(q) ||
        b.id.toLowerCase().includes(q) ||
        (b.processHints || []).some((p) => p.toLowerCase().includes(q))
      )
    })
  }, [appBundles, enabledBundleIds, query])

  const filteredCustom = useMemo(() => {
    const q = query.trim().toLowerCase()
    if (!q) return entries
    return entries.filter(
      (e) => e.name.toLowerCase().includes(q) || e.pattern.toLowerCase().includes(q)
    )
  }, [entries, query])

  const tabOptions: { value: SubTab; label: string }[] =
    isWinBridge || isMac
      ? [
          { value: 'bundles', label: `${strings.tabCommonApps} (${appBundles.length})` },
          { value: 'installed', label: `${strings.tabInstalledApps} (${installedApps.length})` },
          { value: 'running', label: `${strings.tabRunningProcs} (${runningProcesses.length})` },
          { value: 'selected', label: `${strings.tabSelectedAll} (${allSelectedTabCount})` }
        ]
      : [
          { value: 'installed', label: `${strings.tabInstalledApps} (${installedApps.length})` },
          { value: 'bundles', label: `${strings.tabCommonApps} (${appBundles.length})` },
          { value: 'running', label: `${strings.tabRunningProcs} (${runningProcesses.length})` },
          { value: 'selected', label: `${strings.tabSelectedAll} (${allSelectedTabCount})` }
        ]

  return (
    <PrismPageShell
      title={isWinBridge ? strings.winBridgePageTitle : strings.tunAppProxyTitle}
      subtitle={strings.appProxySelectedCount(totalSelectedCount)}
      showBack={!embedded}
      onBack={goBack}
      embedded={embedded}
      actions={
        <div className="flex items-center gap-2">
          <PrismPillButton size="sm" glyph="Code" onClick={() => void handlePickPath('file')}>
            {strings.addByFile}
          </PrismPillButton>
          <PrismPillButton size="sm" glyph="Folder" onClick={() => void handlePickPath('directory')}>
            {strings.addByDir}
          </PrismPillButton>
          <PrismPillButton size="sm" variant="primary" glyph="Add" onClick={() => setShowManual(true)}>
            {strings.addManualRule}
          </PrismPillButton>
        </div>
      }
    >
      <div className="space-y-4">
        {/* TUN Page Only: Enable TUN Per-App + Bypass/Allowlist Direction */}
        {!isWinBridge && (
          <PrismCard padding="px-4 py-3.5" radius={22}>
            <div className="flex flex-wrap items-center justify-between gap-3">
              <div className="flex items-center gap-3 min-w-0">
                <PrismSwitch
                  checked={Boolean(settings?.perAppEnabled)}
                  onChange={(v) => void updateSettings({ perAppEnabled: v }, Boolean(settings?.tunEnabled))}
                />
                <span className="text-[14px] font-semibold truncate">{strings.tunPerAppEnabled}</span>
              </div>

              <div
                className={settings?.perAppEnabled ? 'transition-opacity' : 'opacity-45 pointer-events-none select-none transition-opacity'}
              >
                <PrismSegmentedControl
                  value={settings?.perAppBypassMode ? 'bypass' : 'allowlist'}
                  options={[
                    { value: 'bypass', label: strings.appProxyBypass },
                    { value: 'allowlist', label: strings.appProxyAllowlist }
                  ]}
                  onChange={(v) =>
                    void updateSettings({ perAppBypassMode: v === 'bypass' }, Boolean(settings?.tunEnabled))
                  }
                />
              </div>
            </div>
            {settings?.perAppEnabled && !settings.perAppBypassMode &&
              !enabledBundleIds.length && !entries.some((entry) => entry.enabled) && (
                <p className="mt-2 text-[12px]" style={{ color: 'var(--hb-text-muted)' }}>
                  {strings.appProxyAllowlistDesc}
                </p>
              )}
          </PrismCard>
        )}

        {/* Contextual Auth Strip: shown ONLY when system privilege/service is not ready */}
        {privilege && !privilege.tunReady && (
          <PrismCard padding="px-4 py-3" radius={20}>
            <div className="flex flex-wrap items-center justify-between gap-3">
              <div className="flex items-center gap-2.5 min-w-0">
                <div
                  className="h-8 w-8 rounded-[10px] flex items-center justify-center shrink-0"
                  style={{ backgroundColor: 'rgba(235, 124, 22, 0.14)', color: 'var(--hb-amber)' }}
                >
                  <HacIcon glyph="Key" size={16} />
                </div>
                <span className="text-[13px] font-semibold truncate">
                  {isMac
                    ? strings.privNeedMac
                    : privilege.serviceInstalled
                      ? strings.privNeedUpdateWin
                      : strings.privNeedWin}
                </span>
              </div>
              <PrismPillButton
                size="sm"
                variant="primary"
                glyph="Key"
                disabled={privBusy}
                onClick={async () => {
                  setPrivBusy(true)
                  await installPrivilege()
                  setPrivBusy(false)
                }}
              >
                {privBusy
                  ? strings.authorizing
                  : isMac
                    ? strings.privInstallMac
                    : privilege.serviceInstalled
                      ? strings.privUpdateWin
                      : strings.privInstallWin}
              </PrismPillButton>
            </div>
          </PrismCard>
        )}

        {/* Unified Adaptive Filter Bar & Selection Area (grayed out when TUN Per-App is disabled) */}
        <div
          className={
            !isWinBridge && !settings?.perAppEnabled
              ? 'space-y-4 opacity-45 pointer-events-none select-none transition-opacity'
              : 'space-y-4 transition-opacity'
          }
        >
        <PrismToolbar
          left={
            <PrismSegmentedControl
              value={subTab}
              options={tabOptions}
              onChange={(v) => setSubTab(v as SubTab)}
            />
          }
          right={
            <>
              {subTab !== 'selected' && (
                <button
                  type="button"
                  onClick={() => setOnlySelected((v) => !v)}
                  className="h-[36px] px-3.5 rounded-full text-[12.5px] font-medium inline-flex items-center gap-1.5 hb-interactive hover:opacity-88 cursor-pointer active:scale-96"
                  style={{
                    backgroundColor: onlySelected ? 'rgba(var(--hb-primary-rgb), 0.14)' : 'var(--hb-card)',
                    color: onlySelected ? 'var(--hb-primary)' : 'var(--hb-text-muted)',
                    border: onlySelected
                      ? '1px solid rgba(var(--hb-primary-rgb), 0.22)'
                      : '1px solid var(--hb-card-border)'
                  }}
                >
                  {onlySelected && <HacIcon glyph="Check" size={13} color="var(--hb-primary)" />}
                  {strings.onlySelectedFilter}
                </button>
              )}
              <PrismSearchBar
                value={query}
                onChange={setQuery}
                placeholder={strings.searchPlaceholder}
                className="w-52 sm:w-60"
              />
              <PrismTopIconButton
                glyph="Sync"
                title={strings.refresh}
                spinning={
                  subTab === 'bundles'
                    ? bundlesLoading || appsLoading
                    : subTab === 'running'
                      ? processesLoading
                      : appsLoading
                }
                onClick={() => {
                  if (subTab === 'bundles') {
                    // Refresh bundles (1 system scan on Go), then pull the freshly cached installed list (0 extra scan).
                    void loadAppBundles(true).finally(() => {
                      void loadInstalledApps({ silent: true, force: false })
                    })
                  } else if (subTab === 'running') {
                    void loadRunningProcesses()
                  } else {
                    void loadInstalledApps({ force: true }).finally(() => {
                      void loadAppBundles(false, { silent: true })
                    })
                  }
                }}
              />
            </>
          }
        />

        {/* Sub-tab: Common App Bundles */}
        {subTab === 'bundles' && (
          <div className="space-y-4">
            {groupedBundles.map(({ category, items }) => (
              <section key={category}>
                <PrismGroupLabel text={bundleCatLabel(category)} />
                <PrismFluidGrid minItemWidth={270} maxCols={3} gap={12}>
                  {items.map((bundle) => {
                    const checked = enabledBundleIds.includes(bundle.id)
                    const hints = bundle.processHints || []
                    const hintPreview =
                      hints.length <= 2
                        ? hints.join(' · ')
                        : `${hints.slice(0, 2).join(' · ')} +${hints.length - 2}`
                    const detectedPaths = bundle.detectedPaths || []
                    const syncing = Boolean(syncingBundleIds[bundle.id])

                    const richTooltip = (
                      <div className="space-y-2">
                        <div className="flex items-center justify-between gap-2">
                          <span className="text-[12.5px] font-semibold truncate">{bundle.name}</span>
                          {bundle.installed && (
                            <span
                              className="inline-flex items-center gap-1 px-1.5 py-[1.5px] rounded-[6px] text-[10.5px] font-semibold shrink-0"
                              style={{ backgroundColor: 'rgba(40, 184, 78, 0.14)', color: 'var(--hb-green)' }}
                            >
                              <span className="h-1.5 w-1.5 rounded-full" style={{ backgroundColor: 'var(--hb-green)' }} />
                              {strings.installedBadge}
                            </span>
                          )}
                        </div>
                        {hints.length > 0 && (
                          <div>
                            <div className="text-[10.5px] font-medium mb-1" style={{ color: 'var(--hb-text-faint)' }}>
                              {strings.bundleProcessesLabel}
                            </div>
                            <div className="flex flex-wrap gap-1">
                              {hints.map((proc) => (
                                <span
                                  key={proc}
                                  className="px-1.5 py-[2px] rounded-[6px] text-[10.5px] hb-mono"
                                  style={{ backgroundColor: 'var(--hb-block)', color: 'var(--hb-text)' }}
                                >
                                  {proc}
                                </span>
                              ))}
                            </div>
                          </div>
                        )}
                        {detectedPaths.length > 0 && (
                          <div>
                            <div className="text-[10.5px] font-medium mb-0.5" style={{ color: 'var(--hb-text-faint)' }}>
                              {strings.bundleInstallDirLabel}
                            </div>
                            <div className="space-y-0.5">
                              {detectedPaths.map((p) => (
                                <div
                                  key={p}
                                  className="text-[11px] hb-mono break-all leading-snug"
                                  style={{ color: 'var(--hb-text-muted)' }}
                                >
                                  {p}
                                </div>
                              ))}
                            </div>
                          </div>
                        )}
                        {bundle.syncTarget && (
                          <div
                            className="pt-1.5 flex items-center justify-between gap-2"
                            style={{ borderTop: '1px solid var(--hb-divider)' }}
                          >
                            <span className="text-[10.5px] shrink-0" style={{ color: 'var(--hb-text-faint)' }}>
                              {strings.bundleSyncedProxyLabel}
                            </span>
                            <span className="text-[11px] hb-mono font-medium truncate" style={{ color: 'var(--hb-green)' }}>
                              {bundle.syncTarget}
                            </span>
                          </div>
                        )}
                      </div>
                    )

                    return (
                      <PrismTooltip key={bundle.id} content={richTooltip} rich block placement="bottom" delay={260}>
                        <div
                          onClick={() => void toggleAppBundle(scope, bundle.id)}
                          className="hb-card p-3.5 flex items-center gap-3 cursor-pointer active:scale-[0.988]"
                          style={{
                            borderRadius: 20,
                            backgroundColor: checked ? 'rgba(var(--hb-primary-rgb), 0.10)' : 'var(--hb-card)',
                            borderColor: checked ? 'rgba(var(--hb-primary-rgb), 0.22)' : undefined
                          }}
                        >
                          <AppBundleIcon id={bundle.id} iconData={bundle.iconData} size={36} />

                          <div className="min-w-0 flex-1">
                            <div className="flex items-center gap-1.5 min-w-0">
                              <span
                                className="text-[13px] font-semibold truncate"
                                style={{ color: checked ? 'var(--hb-primary)' : 'var(--hb-text)' }}
                              >
                                {bundle.name}
                              </span>
                              {bundle.installed && (
                                <span
                                  className="h-1.5 w-1.5 rounded-full shrink-0"
                                  style={{ backgroundColor: 'var(--hb-green)' }}
                                />
                              )}
                            </div>
                            <div className="text-[11px] hb-mono truncate mt-0.5" style={{ color: 'var(--hb-text-muted)' }}>
                              {hintPreview}
                            </div>
                          </div>

                          <div className="flex items-center gap-2 shrink-0">
                            {(isWinBridge || isMac) && bundle.supportsSync && (
                              <button
                                type="button"
                                disabled={syncing}
                                onClick={(e) => {
                                  e.stopPropagation()
                                  void syncLocalTool(bundle.id, bundle.name, !bundle.syncActive)
                                }}
                                className="h-7 px-2.5 rounded-full text-[11px] font-semibold inline-flex items-center gap-1 hb-interactive hover:opacity-88 cursor-pointer active:scale-95 disabled:opacity-50"
                                style={{
                                  backgroundColor: bundle.syncActive
                                    ? 'rgba(40, 184, 78, 0.14)'
                                    : 'var(--hb-block)',
                                  color: bundle.syncActive ? 'var(--hb-green)' : 'var(--hb-text-muted)'
                                }}
                              >
                                {bundle.syncActive && <HacIcon glyph="Check" size={11} color="var(--hb-green)" />}
                                {bundle.syncActive ? strings.syncConfigActive : strings.syncConfigBtn}
                              </button>
                            )}
                            <PrismCheckbox checked={checked} />
                          </div>
                        </div>
                      </PrismTooltip>
                    )
                  })}
                </PrismFluidGrid>
              </section>
            ))}
          </div>
        )}

        {/* Sub-tab: Installed Apps Fluid Grid */}
        {subTab === 'installed' && (
          <PrismFluidGrid minItemWidth={240} maxCols={4} gap={12}>
            {filteredInstalled.map((app) => {
              const checked = entries.some(
                (e) => entryKeyMatch(app.execPath, e) || entryKeyMatch(app.installDir, e)
              )
              return (
                <div
                  key={app.id}
                  onClick={() => void toggleInstalledApp(app)}
                  className="hb-card p-3.5 flex items-center gap-3 cursor-pointer active:scale-[0.988]"
                  style={{
                    borderRadius: 20,
                    backgroundColor: checked ? 'rgba(var(--hb-primary-rgb), 0.10)' : 'var(--hb-card)'
                  }}
                >
                  {app.iconData ? (
                    <img src={app.iconData} alt="" className="h-9 w-9 rounded-[11px] object-contain shrink-0" />
                  ) : (
                    <div
                      className="h-9 w-9 rounded-[11px] flex items-center justify-center shrink-0"
                      style={{ backgroundColor: 'var(--hb-block)', color: 'var(--hb-text-muted)' }}
                    >
                      <HacIcon glyph="Apps" size={18} />
                    </div>
                  )}
                  <div className="min-w-0 flex-1">
                    <div
                      className="text-[13px] font-semibold truncate"
                      style={{ color: checked ? 'var(--hb-primary)' : 'var(--hb-text)' }}
                    >
                      {app.name}
                    </div>
                    <div className="text-[11px] hb-mono truncate mt-0.5" style={{ color: 'var(--hb-text-muted)' }}>
                      {app.installDir}
                    </div>
                  </div>
                  <PrismCheckbox checked={checked} />
                </div>
              )
            })}
          </PrismFluidGrid>
        )}

        {/* Sub-tab: Running Processes Fluid Grid */}
        {subTab === 'running' && (
          <PrismFluidGrid minItemWidth={290} maxCols={3} gap={12}>
            {filteredProcs.map((proc) => {
              const checked = entries.some((e) => entryKeyMatch(proc.execPath, e))
              return (
                <div
                  key={`${proc.pid}-${proc.execPath}`}
                  onClick={() => void toggleRunningProc(proc)}
                  className="hb-card p-3.5 flex items-center gap-3 cursor-pointer active:scale-[0.99]"
                  style={{
                    borderRadius: 20,
                    backgroundColor: checked ? 'rgba(var(--hb-primary-rgb), 0.10)' : 'var(--hb-card)'
                  }}
                >
                  {proc.iconData ? (
                    <img src={proc.iconData} alt="" className="h-8 w-8 rounded-[10px] object-contain shrink-0" />
                  ) : (
                    <div
                      className="h-8 w-8 rounded-[10px] flex items-center justify-center shrink-0"
                      style={{ backgroundColor: 'var(--hb-block)', color: 'var(--hb-text-muted)' }}
                    >
                      <HacIcon glyph="Memory" size={16} />
                    </div>
                  )}
                  <div className="min-w-0 flex-1">
                    <div className="flex items-center gap-2">
                      <span
                        className="text-[13px] font-semibold truncate"
                        style={{ color: checked ? 'var(--hb-primary)' : 'var(--hb-text)' }}
                      >
                        {proc.name}
                      </span>
                      <TinyTagPill text={`PID ${proc.pid}`} />
                    </div>
                    <div className="text-[11px] hb-mono truncate mt-0.5" style={{ color: 'var(--hb-text-muted)' }}>
                      {proc.execPath}
                    </div>
                  </div>
                  <PrismCheckbox checked={checked} />
                </div>
              )
            })}
          </PrismFluidGrid>
        )}

        {/* Sub-tab: Unified Selected Overview (Checked Bundles + Custom Rules — count always matches header!) */}
        {subTab === 'selected' && (
          <>
            {selectedBundles.length === 0 && filteredCustom.length === 0 ? (
              <PrismCard padding="py-12 px-6" radius={24}>
                <div className="flex flex-col items-center text-center gap-2.5">
                  <div
                    className="h-12 w-12 rounded-2xl flex items-center justify-center"
                    style={{ backgroundColor: 'var(--hb-block)', color: 'var(--hb-text-muted)' }}
                  >
                    <HacIcon glyph="Apps" size={22} />
                  </div>
                  <p className="text-[13px]" style={{ color: 'var(--hb-text-muted)' }}>
                    {strings.noPerAppRulesHint}
                  </p>
                </div>
              </PrismCard>
            ) : (
              <div className="space-y-4">
                {selectedBundles.length > 0 && (
                  <PrismFluidGrid minItemWidth={300} maxCols={3} gap={12}>
                    {selectedBundles.map((bundle) => (
                      <PrismCard key={`b-${bundle.id}`} padding="px-4 py-3" radius={20}>
                        <div className="flex items-center justify-between gap-3">
                          <div className="flex items-center gap-3 min-w-0 flex-1">
                            <AppBundleIcon id={bundle.id} iconData={bundle.iconData} size={34} />
                            <div className="min-w-0 flex-1">
                              <div className="flex items-center gap-1.5 min-w-0">
                                <span className="text-[13.5px] font-semibold truncate">{bundle.name}</span>
                                <TinyTagPill text={strings.bundleTag} accentColor="var(--hb-primary)" />
                              </div>
                              <div className="text-[11px] hb-mono truncate mt-0.5" style={{ color: 'var(--hb-text-muted)' }}>
                                {(bundle.processHints || []).join(' · ')}
                              </div>
                            </div>
                          </div>
                          <PrismTooltip content={strings.delete}>
                            <button
                              type="button"
                              aria-label={strings.delete}
                              onClick={() => void toggleAppBundle(scope, bundle.id)}
                              className="h-8 w-8 rounded-full flex items-center justify-center shrink-0 cursor-pointer hb-interactive hover:opacity-85 active:scale-90"
                              style={{ backgroundColor: 'rgba(255,59,48,0.12)', color: 'var(--hb-red)' }}
                            >
                              <HacIcon glyph="Delete" size={14} />
                            </button>
                          </PrismTooltip>
                        </div>
                      </PrismCard>
                    ))}
                  </PrismFluidGrid>
                )}

                {filteredCustom.length > 0 && (
                  <PrismFluidGrid minItemWidth={440} maxCols={2} gap={12}>
                    {filteredCustom.map((entry) => (
                      <PrismCard
                        key={entry.id}
                        padding="px-4 py-3.5"
                        radius={20}
                        className={entry.enabled ? '' : 'opacity-60'}
                      >
                        <div className="flex flex-wrap items-center justify-between gap-3">
                          <div className="min-w-0 flex-1">
                            <div className="text-[13.5px] font-semibold truncate">{entry.name}</div>
                            <div className="text-[11.5px] hb-mono truncate mt-0.5" style={{ color: 'var(--hb-text-muted)' }}>
                              {entry.pattern}
                            </div>
                          </div>
                          <div className="flex items-center gap-2.5 shrink-0">
                            <PrismSelect
                              value={entry.matchMode}
                              options={matchModeOptions}
                              align="right"
                              onChange={(m) => handleEntryModeChange(entry, m as PerAppMatchMode)}
                              className="w-[120px]"
                            />
                            <PrismSwitch
                              checked={entry.enabled}
                              onChange={(checked) => {
                                const next = entries.map((e) => (e.id === entry.id ? { ...e, enabled: checked } : e))
                                void saveEntries(next)
                              }}
                            />
                            <PrismTooltip content={strings.delete}>
                              <button
                                type="button"
                                aria-label={strings.delete}
                                onClick={() => {
                                  const next = entries.filter((e) => e.id !== entry.id)
                                  void saveEntries(next)
                                }}
                                className="h-8 w-8 rounded-full flex items-center justify-center cursor-pointer hb-interactive hover:opacity-85 active:scale-90"
                                style={{ backgroundColor: 'rgba(255,59,48,0.12)', color: 'var(--hb-red)' }}
                              >
                                <HacIcon glyph="Delete" size={14} />
                              </button>
                            </PrismTooltip>
                          </div>
                        </div>
                      </PrismCard>
                    ))}
                  </PrismFluidGrid>
                )}
              </div>
            )}
          </>
        )}
        </div>
      </div>

      <PrismDialog open={showManual} title={strings.addManualRule} onClose={() => setShowManual(false)}>
        <form onSubmit={handleAddManual} className="space-y-3.5">
          <PrismTextField
            label={strings.manualNameLabel}
            value={manualName}
            onChange={setManualName}
            placeholder="Git CLI / Steam / Codex"
          />
          <div>
            <label className="block text-[12px] font-medium mb-1.5 pl-1" style={{ color: 'var(--hb-text-muted)' }}>
              {strings.manualModeLabel}
            </label>
            <PrismSelect
              value={manualMode}
              options={matchModeOptions}
              onChange={(v) => setManualMode(v as PerAppMatchMode)}
              className="w-full"
            />
          </div>
          <PrismTextField
            label={strings.manualPatternLabel}
            required
            mono
            value={manualPattern}
            onChange={setManualPattern}
            placeholder={
              manualMode === 'process_name'
                ? 'language_server.exe'
                : manualMode === 'bundle_prefix'
                  ? '/Applications/Telegram.app'
                  : 'C:\\Program Files\\...'
            }
          />
          <div className="flex justify-end gap-2 pt-2">
            <PrismPillButton variant="ghost" onClick={() => setShowManual(false)}>
              {strings.cancel}
            </PrismPillButton>
            <PrismPillButton type="submit" variant="primary">
              {strings.save}
            </PrismPillButton>
          </div>
        </form>
      </PrismDialog>
    </PrismPageShell>
  )
}
