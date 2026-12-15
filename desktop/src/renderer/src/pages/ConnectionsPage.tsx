import React, { useEffect, useMemo, useState } from 'react'
import { resolveStrings } from '@/i18n/strings'
import { HacIcon } from '@/prism/HacIcon'
import { PrismPageShell, PrismToolbar } from '@/prism/PrismLayout'
import {
  PrismGroupedCard,
  PrismHairlineDivider,
  PrismPillButton,
  PrismSearchBar,
  PrismSegmentedControl,
  PrismTooltip,
  TinyTagPill
} from '@/prism/PrismKit'
import { useAppStore } from '@/store/useAppStore'
import { formatBytes } from '@/utils/format'
import type { PerAppEntry, PerAppMatchMode } from '@shared/types'

export const ConnectionsPage: React.FC<{ embedded?: boolean }> = ({ embedded = false }) => {
  const settings = useAppStore((s) => s.settings)
  const connections = useAppStore((s) => s.connections)
  const refreshConnections = useAppStore((s) => s.refreshConnections)
  const clearConnections = useAppStore((s) => s.clearConnections)
  const closeConnection = useAppStore((s) => s.closeConnection)
  const closeAllConnections = useAppStore((s) => s.closeAllConnections)
  const updateSettings = useAppStore((s) => s.updateSettings)
  const goBack = useAppStore((s) => s.goBack)
  const toast = useAppStore((s) => s.toast)

  const strings = resolveStrings(settings?.language || 'ZH_CN')
  const [query, setQuery] = useState('')
  const [outboundFilter, setOutboundFilter] = useState<'all' | 'proxy' | 'direct'>('all')

  useEffect(() => {
    let disposed = false
    let timer: ReturnType<typeof setTimeout> | null = null
    const poll = async () => {
      await refreshConnections()
      if (!disposed) {
        timer = setTimeout(() => void poll(), 1200)
      }
    }
    void poll()
    return () => {
      disposed = true
      if (timer !== null) clearTimeout(timer)
      clearConnections()
    }
  }, [refreshConnections, clearConnections])

  const filtered = useMemo(() => {
    const q = query.trim().toLowerCase()
    return connections.filter((c) => {
      if (outboundFilter === 'proxy' && c.outbound.toLowerCase() === 'direct') return false
      if (outboundFilter === 'direct' && c.outbound.toLowerCase() !== 'direct') return false
      if (!q) return true
      return (
        c.domain.toLowerCase().includes(q) ||
        c.destination.toLowerCase().includes(q) ||
        c.process.toLowerCase().includes(q) ||
        c.processName.toLowerCase().includes(q) ||
        c.rule.toLowerCase().includes(q)
      )
    })
  }, [connections, query, outboundFilter])

  const useWinBridgeTarget = Boolean(settings?.winBridgeEnabled && !settings?.tunEnabled)

  const quickAddProcessToPerApp = async (execPath: string, procName: string) => {
    if (!settings || !execPath) return
    const isBundle = execPath.includes('.app/')
    const mode: PerAppMatchMode = isBundle ? 'bundle_prefix' : 'exact_path'
    const pattern = isBundle ? execPath.slice(0, execPath.indexOf('.app/') + 4) : execPath
    const id = `${mode}:${pattern.toLowerCase()}`
    const targetList = useWinBridgeTarget ? settings.winBridgeEntries || [] : settings.perAppEntries || []
    if (targetList.some((e) => e.id === id)) {
      toast(strings.alreadyInList, 'info')
      return
    }
    const label = procName || pattern
    const next: PerAppEntry[] = [
      { id, name: label, execPath, matchMode: mode, pattern, enabled: true },
      ...targetList
    ]
    if (useWinBridgeTarget) {
      await updateSettings({ winBridgeEntries: next }, true)
      toast(strings.addedToWinBridge(label), 'success')
    } else {
      await updateSettings({ perAppEnabled: true, perAppEntries: next }, true)
      toast(strings.addedToTunPerApp(label), 'success')
    }
  }

  return (
    <PrismPageShell
      title={strings.navConnections}
      subtitle={strings.connectionsActive(filtered.length)}
      showBack={!embedded}
      onBack={goBack}
      embedded={embedded}
      actions={
        <PrismPillButton
          size="sm"
          variant="danger"
          glyph="Delete"
          disabled={connections.length === 0}
          onClick={() => void closeAllConnections()}
        >
          {strings.closeAll}
        </PrismPillButton>
      }
      toolbar={
        <PrismToolbar
          left={
            <PrismSegmentedControl
              value={outboundFilter}
              options={[
                { value: 'all', label: `${strings.filterAll} (${connections.length})` },
                { value: 'proxy', label: strings.filterProxy },
                { value: 'direct', label: strings.filterDirect }
              ]}
              onChange={(v) => setOutboundFilter(v as 'all' | 'proxy' | 'direct')}
            />
          }
          right={
            <PrismSearchBar
              value={query}
              onChange={setQuery}
              placeholder={strings.searchPlaceholder}
              className="w-56 sm:w-64"
            />
          }
        />
      }
    >
      <PrismGroupedCard>
        {filtered.length === 0 ? (
          <div className="py-16 flex flex-col items-center gap-2.5 text-center">
            <div
              className="h-12 w-12 rounded-2xl flex items-center justify-center"
              style={{ backgroundColor: 'var(--hb-block)', color: 'var(--hb-text-muted)' }}
            >
              <HacIcon glyph="Connections" size={22} />
            </div>
            <div className="text-[13px]" style={{ color: 'var(--hb-text-muted)' }}>
              {strings.noActiveConnections}
            </div>
          </div>
        ) : (
          <div>
            {filtered.map((c, idx) => {
              const isDirect = c.outbound.toLowerCase() === 'direct'
              const outboundLabel = isDirect
                ? strings.outboundDirect
                : c.outbound.toLowerCase() === 'proxy'
                  ? strings.outboundProxy
                  : c.outbound || strings.outboundDirect
              return (
                <React.Fragment key={c.id}>
                  {idx > 0 && <PrismHairlineDivider startIndent={18} />}
                  <div className="px-4 py-3.5 flex items-center justify-between gap-3 hover:bg-black/[0.02] dark:hover:bg-white/[0.025] transition-colors">
                    <div className="min-w-0 flex-1">
                      <div className="flex items-center gap-2 flex-wrap">
                        <span className="text-[13px] font-semibold hb-mono truncate hb-select-text max-w-md">
                          {c.domain || c.destination}
                        </span>
                        <TinyTagPill
                          text={outboundLabel}
                          accentColor={isDirect ? 'var(--hb-green)' : 'var(--hb-primary)'}
                        />
                        <TinyTagPill text={(c.network || 'TCP').toUpperCase()} />
                      </div>
                      <div
                        className="flex items-center gap-3 mt-1 text-[11.5px] hb-mono"
                        style={{ color: 'var(--hb-text-muted)' }}
                      >
                        <span className="truncate">{c.processName || c.process || strings.unknownProcess}</span>
                        {c.rule && (
                          <span className="truncate hidden sm:inline">
                            {strings.rulePrefix}
                            {c.rule}
                          </span>
                        )}
                        <span className="shrink-0 inline-flex items-center gap-2">
                          <span>↓ {formatBytes(c.download)}</span>
                          <span>↑ {formatBytes(c.upload)}</span>
                        </span>
                      </div>
                    </div>

                    <div className="flex items-center gap-2 shrink-0">
                      {c.process && (
                        <PrismTooltip
                          rich
                          content={
                            <div className="space-y-1">
                              <div className="text-[12px] font-semibold">
                                {useWinBridgeTarget ? strings.quickAddToWinBridgeTip : strings.quickAddToTunPerAppTip}
                              </div>
                              <div
                                className="text-[11px] hb-mono break-all"
                                style={{ color: 'var(--hb-text-muted)' }}
                              >
                                {c.process}
                              </div>
                            </div>
                          }
                        >
                          <button
                            type="button"
                            onClick={() => void quickAddProcessToPerApp(c.process, c.processName)}
                            className="h-7 px-3 rounded-full text-[11.5px] font-medium inline-flex items-center gap-1 cursor-pointer hb-interactive hover:opacity-85 active:scale-95"
                            style={{ backgroundColor: 'var(--hb-block)', color: 'var(--hb-primary)' }}
                          >
                            <HacIcon glyph="Add" size={12} color="var(--hb-primary)" />
                            {useWinBridgeTarget ? strings.quickAddToWinBridge : strings.quickAddToTunPerApp}
                          </button>
                        </PrismTooltip>
                      )}
                      <PrismTooltip content={strings.closeConnectionTip}>
                        <button
                          type="button"
                          aria-label={strings.closeConnectionTip}
                          onClick={() => void closeConnection(c.id)}
                          className="h-7 w-7 rounded-full flex items-center justify-center cursor-pointer hb-interactive hover:opacity-85 active:scale-90"
                          style={{ backgroundColor: 'rgba(255,59,48,0.12)', color: 'var(--hb-red)' }}
                        >
                          <HacIcon glyph="Close" size={12} />
                        </button>
                      </PrismTooltip>
                    </div>
                  </div>
                </React.Fragment>
              )
            })}
          </div>
        )}
      </PrismGroupedCard>
    </PrismPageShell>
  )
}
