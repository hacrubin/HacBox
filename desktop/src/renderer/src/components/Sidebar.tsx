import React from 'react'
import { resolveStrings } from '@/i18n/strings'
import { HacBoxAppIcon, HacIcon, type HacGlyph } from '@/prism/HacIcon'
import { usePrismViewport } from '@/prism/PrismLayout'
import { PrismTooltip, PulsingStatusDot } from '@/prism/PrismKit'
import { useAppStore, type TopTab } from '@/store/useAppStore'
import { formatSpeed } from '@/utils/format'
import { resolveWinBridgeRuntimeState } from '@shared/types'

// Borderless, Collapsible & Hideable Desktop Sidebar:
// - 3 fluid states: Expanded (206px) -> Folded Icon Rail (68px) -> Hidden (0px)
// - Auto-folds to icon rail on compact windows (< 780px); Ctrl/Cmd+B cycles states anytime
// - Zero heavy bottom cards and zero redundant Settings entry: calm hairline telemetry footer
export const Sidebar: React.FC = () => {
  const activeTab = useAppStore((s) => s.activeTab)
  const subPage = useAppStore((s) => s.subPage)
  const sidebarMode = useAppStore((s) => s.sidebarMode)
  const setTab = useAppStore((s) => s.setTab)
  const cycleSidebarMode = useAppStore((s) => s.cycleSidebarMode)
  const settings = useAppStore((s) => s.settings)
  const status = useAppStore((s) => s.status)
  const stats = useAppStore((s) => s.stats)
  const toggleCore = useAppStore((s) => s.toggleCore)
  const platform = useAppStore((s) => s.meta?.platform)
  const { railCollapsed } = usePrismViewport()

  const strings = resolveStrings(settings?.language || 'ZH_CN')
  const isMac = platform === 'darwin'
  const isRunning = status?.state === 'RUNNING'
  const isBusy = status?.state === 'STARTING' || status?.state === 'STOPPING'
  const winBridgeState = resolveWinBridgeRuntimeState(status, settings)

  const isHidden = sidebarMode === 'hidden'
  const isFolded = !isHidden && (sidebarMode === 'collapsed' || (sidebarMode === 'auto' && railCollapsed))

  const modeText =
    settings?.outboundMode === 'GLOBAL'
      ? strings.modeGlobal
      : settings?.outboundMode === 'DIRECT'
        ? strings.modeDirect
        : strings.modeRule

  const navItems: { id: TopTab; label: string; glyph: HacGlyph }[] = [
    { id: 'dashboard', label: strings.navDashboard, glyph: 'Dashboard' },
    { id: 'proxies', label: strings.navProxies, glyph: 'Proxies' },
    { id: 'profiles', label: strings.navProfiles, glyph: 'Profiles' },
    { id: 'tools', label: strings.navTools, glyph: 'Tools' }
  ]

  const dotColor = isRunning ? 'var(--hb-primary)' : isBusy ? 'var(--hb-amber)' : 'var(--hb-text-faint)'

  return (
    <aside
      aria-hidden={isHidden}
      className="shrink-0 h-full flex flex-col justify-between overflow-hidden"
      style={{
        width: isHidden ? 0 : isFolded ? 68 : 206,
        paddingLeft: isHidden ? 0 : isFolded ? 10 : 12,
        paddingRight: isHidden ? 0 : isFolded ? 10 : 12,
        paddingBottom: 14,
        paddingTop: isMac ? '44px' : '15px',
        opacity: isHidden ? 0 : 1,
        pointerEvents: isHidden ? 'none' : 'auto',
        backgroundColor: 'var(--hb-sidebar)',
        borderRight: isHidden ? 'none' : '1px solid var(--hb-divider)',
        transition:
          'width var(--hb-dur-base) var(--hb-ease), padding var(--hb-dur-base) var(--hb-ease), opacity var(--hb-dur-fast) var(--hb-ease)'
      }}
    >
      <div>
        {/* Brand Header + Sidebar Collapse/Hide Control */}
        <div
          className={`hb-drag flex items-center pb-5 ${
            isFolded ? 'flex-col gap-2.5 px-0' : 'justify-between gap-2 px-2'
          }`}
        >
          <div className="flex items-center gap-2.5 min-w-0">
            <HacBoxAppIcon size={28} />
            {!isFolded && (
              <div className="text-[16px] font-bold tracking-tight leading-none truncate">HacBox</div>
            )}
          </div>

          <PrismTooltip content={isFolded ? strings.sidebarHideTip : strings.sidebarCollapseTip} placement="bottom">
            <button
              type="button"
              aria-label={isFolded ? strings.sidebarHideTip : strings.sidebarCollapseTip}
              onClick={() => cycleSidebarMode(isFolded)}
              className="hb-no-drag h-7 w-7 rounded-lg flex items-center justify-center shrink-0 hb-interactive hover:bg-black/[0.06] dark:hover:bg-white/[0.08] cursor-pointer active:scale-92"
              style={{ color: 'var(--hb-text-muted)' }}
            >
              <HacIcon glyph="Sidebar" size={16} />
            </button>
          </PrismTooltip>
        </div>

        {/* 4 Primary Destinations */}
        <nav className="flex flex-col gap-1">
          {navItems.map((item) => {
            const selected =
              (subPage === null && activeTab === item.id) ||
              (item.id === 'tools' && subPage !== null)
            const navBtn = (
              <button
                type="button"
                aria-label={item.label}
                onClick={() => setTab(item.id)}
                className={`w-full flex items-center rounded-[14px] text-[13.5px] hb-interactive cursor-pointer active:scale-[0.98] ${
                  isFolded ? 'justify-center h-[42px] px-0' : 'gap-3 px-3 py-2.5'
                }`}
                style={{
                  backgroundColor: selected ? 'rgba(var(--hb-primary-rgb), 0.11)' : 'transparent',
                  color: selected ? 'var(--hb-primary)' : 'var(--hb-text-muted)',
                  fontWeight: selected ? 600 : 500
                }}
              >
                <HacIcon
                  glyph={item.glyph}
                  size={18}
                  color={selected ? 'var(--hb-primary)' : 'var(--hb-text-muted)'}
                  filled={selected}
                />
                {!isFolded && <span className="truncate">{item.label}</span>}
              </button>
            )
            return isFolded ? (
              <PrismTooltip key={item.id} content={item.label} block>
                {navBtn}
              </PrismTooltip>
            ) : (
              <React.Fragment key={item.id}>{navBtn}</React.Fragment>
            )
          })}
        </nav>
      </div>

      {/* Bottom Area: Floating calm Prism status mini-card (zero raw horizontal divider) */}
      <div>
        {isFolded ? (
          <div className="flex flex-col items-center gap-2">
            <PrismTooltip
              content={
                isRunning
                  ? `${status?.activeProfileName || strings.statusConnected} ↓ ${formatSpeed(stats.downlinkRate)}`
                  : strings.statusDisconnected
              }
            >
              <button
                type="button"
                disabled={isBusy}
                onClick={() => void toggleCore()}
                className="h-9 w-9 rounded-full flex items-center justify-center hb-interactive hover:opacity-88 active:scale-90 cursor-pointer disabled:opacity-50"
                style={{
                  backgroundColor: isRunning ? 'rgba(var(--hb-primary-rgb), 0.14)' : 'var(--hb-primary)',
                  color: isRunning ? 'var(--hb-primary)' : 'var(--hb-on-primary)'
                }}
              >
                <HacIcon
                  glyph={isRunning ? 'Stop' : 'Play'}
                  size={13}
                  color={isRunning ? 'var(--hb-primary)' : 'var(--hb-on-primary)'}
                  filled
                />
              </button>
            </PrismTooltip>
          </div>
        ) : (
          <div
            className="rounded-[16px] px-3 py-2.5 space-y-2"
            style={{ backgroundColor: 'var(--hb-sidebar-well)' }}
          >
            <div className="flex items-center justify-between gap-2">
              <div className="flex items-center gap-2 min-w-0">
                <PulsingStatusDot active={isRunning} color={dotColor} />
                <div className="min-w-0">
                  <div className="text-[12.5px] font-semibold truncate leading-tight">
                    {isRunning
                      ? settings?.outboundMode === 'DIRECT'
                        ? strings.modeDirect
                        : status?.activeProfileName || strings.statusConnected
                      : isBusy
                        ? strings.statusConnecting
                        : strings.statusDisconnected}
                  </div>
                  <div
                    className="flex items-center gap-1.5 text-[10.5px] truncate mt-0.5"
                    style={{
                      color:
                        winBridgeState === 'FAILED'
                          ? 'var(--hb-red)'
                          : winBridgeState === 'WAITING_NETWORK' || winBridgeState === 'RECOVERING'
                            ? 'var(--hb-amber)'
                            : 'var(--hb-text-faint)'
                    }}
                  >
                    <span className="truncate">
                      {settings?.tunEnabled
                        ? 'TUN'
                        : settings?.winBridgeEnabled
                          ? winBridgeState === 'WAITING_NETWORK'
                            ? `${strings.winBridgeShort} (${strings.winBridgeWaitingTag})`
                            : winBridgeState === 'RECOVERING'
                              ? `${strings.winBridgeShort} (${strings.winBridgeRecoveringTag})`
                              : winBridgeState === 'FAILED'
                                ? `${strings.winBridgeShort} (${strings.winBridgeFailedTag})`
                                : winBridgeState === 'STANDBY'
                                  ? `${strings.winBridgeShort} (${strings.winBridgeStandbyTag})`
                                  : strings.winBridgeShort
                          : strings.systemProxy}
                    </span>
                    <span className="shrink-0 opacity-70">{modeText}</span>
                  </div>
                </div>
              </div>

              <button
                type="button"
                disabled={isBusy}
                onClick={() => void toggleCore()}
                className="h-7 w-7 rounded-full flex items-center justify-center shrink-0 hb-interactive hover:opacity-88 active:scale-90 cursor-pointer disabled:opacity-50"
                style={{
                  backgroundColor: isRunning ? 'rgba(var(--hb-primary-rgb), 0.14)' : 'var(--hb-primary)',
                  color: isRunning ? 'var(--hb-primary)' : 'var(--hb-on-primary)'
                }}
              >
                <HacIcon
                  glyph={isRunning ? 'Stop' : 'Play'}
                  size={11}
                  color={isRunning ? 'var(--hb-primary)' : 'var(--hb-on-primary)'}
                  filled
                />
              </button>
            </div>

            <div
              className="flex items-center justify-between text-[11px] hb-mono"
              style={{ color: 'var(--hb-text-muted)' }}
            >
              <span className="truncate" style={{ color: isRunning ? 'var(--hb-primary)' : 'var(--hb-text-faint)' }}>
                ↓ {formatSpeed(stats.downlinkRate)}
              </span>
              <span className="truncate" style={{ color: 'var(--hb-text-faint)' }}>
                ↑ {formatSpeed(stats.uplinkRate)}
              </span>
            </div>
          </div>
        )}
      </div>
    </aside>
  )
}
