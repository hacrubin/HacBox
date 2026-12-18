import React, { useEffect, useMemo, useState } from 'react'
import { CountryFlagSvg } from '@/components/CountryFlagSvg'
import {
  DesktopCompactBody,
  DesktopFocusBody,
  DesktopLandmarkBody,
  DesktopStylePickerDialog,
  loadDesktopDashboardStyle,
  saveDesktopDashboardStyle,
  type DesktopDashboardStyle,
  type DesktopIntakeItem
} from '@/components/DashboardStylesDesktop'
import { buildDesktopPolicyModels } from '@/components/PolicyGroupsPanel'
import { TrafficChart } from '@/components/TrafficChart'
import { resolveStrings, systemProxyBadge } from '@/i18n/strings'
import { HacIcon } from '@/prism/HacIcon'
import { PrismFluidGrid, PrismMasonryColumns, PrismPageShell } from '@/prism/PrismLayout'
import {
  HeroPowerCapsule,
  PrismCard,
  PrismDialog,
  PrismHairlineDivider,
  PrismPillButton,
  PrismPopoverMenu,
  PrismSegmentedControl,
  PrismSwitch,
  PrismSwitchRow,
  PrismTextField,
  PrismTooltip,
  PrismTopIconButton,
  PulsingStatusDot,
  SectionHeader,
  TinyTagPill
} from '@/prism/PrismKit'
import { resolveActiveGroupId, useAppStore } from '@/store/useAppStore'
import { formatBytes, formatDuration, formatSpeed, maskIp, protocolShortTag } from '@/utils/format'
import { resolveWinBridgeRuntimeState, type OutboundMode } from '@shared/types'

export const DashboardPage: React.FC = () => {
  const settings = useAppStore((s) => s.settings)
  const status = useAppStore((s) => s.status)
  const proxyCheck = useAppStore((s) => s.systemProxyCheck)
  const privilege = useAppStore((s) => s.privilege)
  const stats = useAppStore((s) => s.stats)
  const history = useAppStore((s) => s.trafficHistory)
  const groups = useAppStore((s) => s.groups)
  const profiles = useAppStore((s) => s.profiles)
  const policyGroups = useAppStore((s) => s.policyGroups)
  const runtimeGroups = useAppStore((s) => s.runtimeGroups)
  const testingGroupTags = useAppStore((s) => s.testingGroupTags)
  const egressTargetGroupTag = useAppStore((s) => s.egressTargetGroupTag)
  const egressIp = useAppStore((s) => s.egressIp)
  const egressLoading = useAppStore((s) => s.egressLoading)
  const lastDirectCountryCode = useAppStore((s) => s.lastDirectCountryCode)
  const testingIds = useAppStore((s) => s.testingProfileIds)

  const toggleCore = useAppStore((s) => s.toggleCore)
  const updateSettings = useAppStore((s) => s.updateSettings)
  const inspectEgressIp = useAppStore((s) => s.inspectEgressIp)
  const setDashboardVisible = useAppStore((s) => s.setDashboardVisible)
  const testProfiles = useAppStore((s) => s.testProfiles)
  const setTab = useAppStore((s) => s.setTab)
  const setViewingGroupId = useAppStore((s) => s.setViewingGroupId)
  const setFocusedPolicyGroupTag = useAppStore((s) => s.setFocusedPolicyGroupTag)
  const setEgressTargetGroupTag = useAppStore((s) => s.setEgressTargetGroupTag)
  const testPolicyGroup = useAppStore((s) => s.testPolicyGroup)
  const openSubPage = useAppStore((s) => s.openSubPage)
  const openTunPrompt = useAppStore((s) => s.openTunPrompt)
  const openGuide = useAppStore((s) => s.openGuide)
  const toast = useAppStore((s) => s.toast)

  const [ipRevealed, setIpRevealed] = useState(false)
  const [detailsExpanded, setDetailsExpanded] = useState(false)
  const [elapsedMs, setElapsedMs] = useState(0)
  const [dashboardStyle, setDashboardStyle] = useState<DesktopDashboardStyle>(() => loadDesktopDashboardStyle())
  const [stylePickerOpen, setStylePickerOpen] = useState(false)
  const [systemDark, setSystemDark] = useState(() =>
    typeof window !== 'undefined' && window.matchMedia ? window.matchMedia('(prefers-color-scheme: dark)').matches : false
  )
  const [localProxyOpen, setLocalProxyOpen] = useState(false)
  const [proxyPortInput, setProxyPortInput] = useState('')
  const [proxyAllowLan, setProxyAllowLan] = useState(false)
  const [proxySaveError, setProxySaveError] = useState<string | null>(null)
  const [proxySaving, setProxySaving] = useState(false)

  useEffect(() => {
    if (typeof window === 'undefined' || !window.matchMedia) return
    const mq = window.matchMedia('(prefers-color-scheme: dark)')
    const onChange = (e: MediaQueryListEvent) => setSystemDark(e.matches)
    mq.addEventListener('change', onChange)
    return () => mq.removeEventListener('change', onChange)
  }, [])

  const isDark =
    settings?.themeMode === 'DARK' || (settings?.themeMode === 'SYSTEM' && systemDark)

  useEffect(() => {
    setDashboardVisible(true)
    return () => setDashboardVisible(false)
  }, [setDashboardVisible])

  const strings = resolveStrings(settings?.language || 'ZH_CN')
  const isRunning = status?.state === 'RUNNING'
  const isStopping = status?.state === 'STOPPING'
  const isTransitioning = status?.state === 'STARTING' || isStopping
  const isDirectMode = settings?.outboundMode === 'DIRECT'

  useEffect(() => {
    if (isStopping) return
    if (!isRunning || !status?.connectedSinceMs) {
      setElapsedMs(0)
      return
    }
    const tick = () => setElapsedMs(Date.now() - status.connectedSinceMs)
    tick()
    const timer = setInterval(tick, 1000)
    return () => clearInterval(timer)
  }, [isRunning, isStopping, status?.connectedSinceMs])

  const selectedProfile = profiles.find((p) => p.id === settings?.selectedProfileId) || null
  const activeGroupId = resolveActiveGroupId(groups, profiles, settings)
  const isEnglish = (settings?.language || 'ZH_CN').toUpperCase().startsWith('EN')
  const isPolicyMode = Boolean(settings?.policyGroupsEnabled)
  const activeGroup = groups.find((g) => g.id === activeGroupId) || null
  const scopedPolicyGroups = useMemo(() => {
    if (!isPolicyMode) return []
    const isFull =
      activeGroup?.importMode === 'FULL_CONFIG' &&
      policyGroups.some((pg) => (pg.originGroupId || 0) === activeGroup.id)
    const originId = isFull && activeGroup ? activeGroup.id : 0
    return policyGroups.filter((pg) => (pg.originGroupId || 0) === originId)
  }, [isPolicyMode, policyGroups, activeGroup])
  const policyModels = useMemo(() => {
    if (!isPolicyMode) return []
    return buildDesktopPolicyModels(
      scopedPolicyGroups,
      runtimeGroups,
      profiles,
      settings?.stripGroupEmojis ?? true,
      isEnglish,
      activeGroupId,
      { summaryOnly: true }
    )
  }, [isPolicyMode, settings?.stripGroupEmojis, scopedPolicyGroups, runtimeGroups, profiles, isEnglish, activeGroupId])
  const primaryPolicy = policyModels[0] || null
  const activeEgressGroup = useMemo(() => {
    if (!isPolicyMode || !isRunning || isDirectMode || policyModels.length === 0) return null
    return policyModels.find((m) => m.tag === egressTargetGroupTag) || policyModels[0]
  }, [isPolicyMode, isRunning, isDirectMode, policyModels, egressTargetGroupTag])
  const dotColor = isRunning ? 'var(--hb-primary)' : isTransitioning ? 'var(--hb-amber)' : 'var(--hb-text-faint)'

  const statusText = isRunning
    ? strings.statusConnected
    : status?.state === 'STARTING'
      ? strings.statusConnecting
      : status?.state === 'STOPPING'
        ? strings.statusDisconnecting
        : strings.statusDisconnected

  const modeLabel =
    settings?.outboundMode === 'GLOBAL'
      ? strings.modeGlobal
      : settings?.outboundMode === 'DIRECT'
        ? strings.modeDirect
        : strings.modeRule

  const ipTypeText = (t?: string) => {
    switch (t) {
      case 'RESIDENTIAL':
        return strings.ipTypeResidential
      case 'MOBILE':
        return strings.ipTypeMobile
      case 'DATACENTER':
        return strings.ipTypeDatacenter
      case 'BUSINESS':
        return strings.ipTypeBusiness
      case 'EDUCATION':
        return strings.ipTypeEducation
      default:
        return ''
    }
  }

  const qualityMeta = (q?: string): { text: string; color: string } | null => {
    switch (q) {
      case 'CLEAN':
        return { text: `${strings.ipQualityPrefix}${strings.ipQualityClean}`, color: 'var(--hb-green)' }
      case 'GOOD':
        return { text: `${strings.ipQualityPrefix}${strings.ipQualityGood}`, color: 'var(--hb-primary)' }
      case 'MODERATE':
        return { text: `${strings.ipQualityPrefix}${strings.ipQualityModerate}`, color: 'var(--hb-amber)' }
      case 'RISKY':
        return { text: `${strings.ipQualityPrefix}${strings.ipQualityRisky}`, color: 'var(--hb-red)' }
      default:
        return null
    }
  }

  const isWindows = privilege?.platform !== 'darwin'
  const winBridgeTotal =
    (settings?.winBridgeBundles || []).length +
    (settings?.winBridgeEntries || []).filter((e) => e.enabled).length
  const tunPerAppTotal =
    (settings?.tunAppBundles || []).length +
    (settings?.perAppEntries || []).filter((e) => e.enabled).length

  const handleToggleSysProxy = async (next: boolean) => {
    await updateSettings({ systemProxyEnabled: next }, false)
    if (next && !isRunning && !isTransitioning) {
      await toggleCore()
    }
  }

  const handleToggleTun = async (next: boolean) => {
    if (next && privilege && !privilege.tunReady) {
      openTunPrompt('tun')
      return
    }
    await updateSettings({ tunEnabled: next, ...(next ? { winBridgeEnabled: false } : {}) }, isRunning)
    if (next && !isRunning && !isTransitioning) {
      await toggleCore()
    }
  }

  const handleToggleWinBridge = async (next: boolean) => {
    if (next && privilege && !privilege.tunReady) {
      openTunPrompt('winbridge')
      return
    }
    await updateSettings({ winBridgeEnabled: next, ...(next ? { tunEnabled: false } : {}) }, isRunning)
    if (next && !isRunning && !isTransitioning) {
      await toggleCore()
    }
  }

  const proxyEnabled = Boolean(settings?.systemProxyEnabled)
  const proxyNotice = isWindows && isRunning && proxyEnabled
    ? systemProxyBadge(strings, status?.systemProxyWaiting, proxyCheck)
    : undefined
  const proxyFailed = proxyNotice && !status?.systemProxyWaiting && proxyCheck === 'FAILED'
  const proxyTile: Pick<DesktopIntakeItem, 'active' | 'armed' | 'badge' | 'badgeColor' | 'statusTone'> = {
    active: isRunning && proxyEnabled && !proxyNotice,
    armed: !isRunning && proxyEnabled,
    badge: proxyNotice || (!isRunning && proxyEnabled ? strings.winBridgeStandbyTag : undefined),
    badgeColor: proxyNotice ? (proxyFailed ? 'var(--hb-red)' : 'var(--hb-amber)') : undefined,
    statusTone: proxyNotice ? (proxyFailed ? 'danger' : 'warning') : 'normal'
  }

  const winBridgeRuntimeState = resolveWinBridgeRuntimeState(status, settings)
  const winBridgeActuallyActive = winBridgeRuntimeState === 'ACTIVE'
  const winBridgeStandby = winBridgeRuntimeState === 'STANDBY'
  const winBridgeDegraded =
    winBridgeRuntimeState === 'WAITING_NETWORK' ||
    winBridgeRuntimeState === 'RECOVERING' ||
    winBridgeRuntimeState === 'FAILED'
  const winBridgeMutedByDirect =
    isRunning &&
    Boolean(settings?.winBridgeEnabled) &&
    !settings?.tunEnabled &&
    settings?.outboundMode === 'DIRECT'

  const winBridgeStatusTag =
    winBridgeRuntimeState === 'WAITING_NETWORK'
      ? strings.winBridgeWaitingTag
      : winBridgeRuntimeState === 'RECOVERING'
        ? strings.winBridgeRecoveringTag
        : winBridgeRuntimeState === 'FAILED'
          ? strings.winBridgeFailedTag
          : winBridgeStandby
            ? strings.winBridgeStandbyTag
            : winBridgeMutedByDirect
              ? strings.winBridgeDirectMutedTag
              : undefined

  const activeIntakeLabels = useMemo(() => {
    const parts: string[] = []
    if (proxyEnabled) parts.push(proxyNotice ? `${strings.systemProxy} (${proxyNotice})` : strings.systemProxy)
    if (isWindows && settings?.winBridgeEnabled && !settings?.tunEnabled && settings?.outboundMode !== 'DIRECT') {
      if (winBridgeActuallyActive) {
        parts.push(strings.winBridgeShort)
      } else if (winBridgeStatusTag) {
        parts.push(`${strings.winBridgeShort} (${winBridgeStatusTag})`)
      } else if (!isRunning) {
        parts.push(strings.winBridgeShort)
      }
    }
    if (settings?.tunEnabled) parts.push('TUN')
    return parts
  }, [
    proxyEnabled,
    proxyNotice,
    settings?.winBridgeEnabled,
    settings?.tunEnabled,
    settings?.outboundMode,
    isWindows,
    isRunning,
    winBridgeActuallyActive,
    winBridgeStatusTag,
    strings.systemProxy,
    strings.winBridgeShort
  ])

  const intakeSummary =
    activeIntakeLabels.length > 0
      ? activeIntakeLabels.join(' + ')
      : isEnglish
        ? `Local :${settings?.mixedPort || 2080}`
        : `仅本地 :${settings?.mixedPort || 2080}`

  const qMeta = qualityMeta(egressIp?.quality)
  const typeLabel = ipTypeText(egressIp?.ipType)
  const orgSummary = egressIp ? (egressIp.org || egressIp.asn || '') : ''
  const locationText = egressIp
    ? [egressIp.country || egressIp.countryCode, egressIp.city]
        .filter((v, i, arr) => Boolean(v) && (i === 0 || v?.toLowerCase() !== arr[0]?.toLowerCase()))
        .join(', ')
    : ''

  const openLocalProxyDialog = () => {
    setProxyPortInput(String(settings?.mixedPort || 2080))
    setProxyAllowLan(Boolean(settings?.allowLan))
    setProxySaveError(null)
    setLocalProxyOpen(true)
  }

  const handleSelectStyle = (next: DesktopDashboardStyle) => {
    setDashboardStyle(next)
    saveDesktopDashboardStyle(next)
  }

  const intakeItems: DesktopIntakeItem[] = [
    {
      id: 'sys_proxy',
      glyph: 'LocalProxy',
      title: strings.systemProxy,
      ...proxyTile,
      checked: proxyEnabled,
      onChange: (v) => void handleToggleSysProxy(v)
    },
    ...(isWindows
      ? [
          {
            id: 'win_bridge',
            glyph: 'Apps' as const,
            title: strings.winBridgeShort,
            active: winBridgeActuallyActive,
            armed: !isRunning && !winBridgeDegraded && Boolean(settings?.winBridgeEnabled),
            checked: isRunning ? Boolean(settings?.winBridgeEnabled) : false,
            statusTone: (winBridgeRuntimeState === 'FAILED'
              ? 'danger'
              : winBridgeRuntimeState === 'WAITING_NETWORK' || winBridgeRuntimeState === 'RECOVERING'
                ? 'warning'
                : 'normal') as 'normal' | 'warning' | 'danger',
            badge: winBridgeStatusTag
              ? winBridgeStatusTag
              : winBridgeTotal > 0
                ? `${strings.outboundProxy} ${winBridgeTotal}`
                : !isRunning && settings?.winBridgeEnabled
                  ? strings.winBridgeStandbyTag
                  : undefined,
            badgeColor:
              winBridgeRuntimeState === 'FAILED'
                ? 'var(--hb-red)'
                : winBridgeRuntimeState === 'WAITING_NETWORK' || winBridgeRuntimeState === 'RECOVERING'
                  ? 'var(--hb-amber)'
                  : winBridgeActuallyActive
                    ? 'var(--hb-primary)'
                    : undefined,
            onLabelClick: () => openSubPage('win_bridge'),
            onChange: (v: boolean) => void handleToggleWinBridge(v)
          }
        ]
      : []),
    {
      id: 'tun',
      glyph: 'Bolt',
      title: strings.tunMode,
      active: isRunning && Boolean(settings?.tunEnabled),
      armed: !isRunning && Boolean(settings?.tunEnabled),
      checked: Boolean(settings?.tunEnabled),
      badge:
        privilege && !privilege.tunReady
          ? strings.tunNeedAuthTag
          : settings?.perAppEnabled && tunPerAppTotal > 0
            ? settings.perAppBypassMode
              ? `${strings.outboundDirect} ${tunPerAppTotal}`
              : `${strings.outboundProxy} ${tunPerAppTotal}`
            : !isRunning && settings?.tunEnabled
              ? isEnglish
                ? 'Standby'
                : '待机'
              : undefined,
      badgeColor:
        privilege && !privilege.tunReady
          ? 'var(--hb-amber)'
          : isRunning && settings?.tunEnabled
            ? 'var(--hb-primary)'
            : undefined,
      onLabelClick: () => openSubPage('app_proxy'),
      onChange: (v) => void handleToggleTun(v)
    }
  ]

  const intakeStripNode = (
    <PrismFluidGrid minItemWidth={205} maxCols={isWindows ? 3 : 2} gap={12}>
      <IntakeSwitchTile
        glyph="LocalProxy"
        title={strings.systemProxy}
        {...proxyTile}
        switchChecked={isRunning && proxyEnabled}
        onChange={(v) => void handleToggleSysProxy(v)}
      />
      {isWindows && (
        <IntakeSwitchTile
          glyph="Apps"
          title={strings.winBridgeShort}
          active={winBridgeActuallyActive}
          switchChecked={isRunning ? Boolean(settings?.winBridgeEnabled) : false}
          statusTone={
            winBridgeRuntimeState === 'FAILED'
              ? 'danger'
              : winBridgeRuntimeState === 'WAITING_NETWORK' || winBridgeRuntimeState === 'RECOVERING'
                ? 'warning'
                : 'normal'
          }
          armed={!isRunning && !winBridgeDegraded && Boolean(settings?.winBridgeEnabled)}
          badge={
            winBridgeStatusTag
              ? winBridgeStatusTag
              : winBridgeTotal > 0
                ? `${strings.outboundProxy} ${winBridgeTotal}`
                : !isRunning && settings?.winBridgeEnabled
                  ? strings.winBridgeStandbyTag
                  : undefined
          }
          badgeColor={
            winBridgeRuntimeState === 'FAILED'
              ? 'var(--hb-red)'
              : winBridgeRuntimeState === 'WAITING_NETWORK' || winBridgeRuntimeState === 'RECOVERING'
                ? 'var(--hb-amber)'
                : winBridgeActuallyActive
                  ? 'var(--hb-primary)'
                  : undefined
          }
          onLabelClick={() => openSubPage('win_bridge')}
          onChange={(v) => void handleToggleWinBridge(v)}
        />
      )}
      <IntakeSwitchTile
        glyph="Bolt"
        title={strings.tunMode}
        active={isRunning && Boolean(settings?.tunEnabled)}
        armed={!isRunning && Boolean(settings?.tunEnabled)}
        badge={
          privilege && !privilege.tunReady
            ? strings.tunNeedAuthTag
            : settings?.perAppEnabled && tunPerAppTotal > 0
              ? settings.perAppBypassMode
                ? `${strings.outboundDirect} ${tunPerAppTotal}`
                : `${strings.outboundProxy} ${tunPerAppTotal}`
              : !isRunning && settings?.tunEnabled
                ? isEnglish
                  ? 'Standby'
                  : '待机'
                : undefined
        }
        badgeColor={
          privilege && !privilege.tunReady
            ? 'var(--hb-amber)'
            : isRunning && settings?.tunEnabled
              ? 'var(--hb-primary)'
              : undefined
        }
        onLabelClick={() => openSubPage('app_proxy')}
        onChange={(v) => void handleToggleTun(v)}
      />
    </PrismFluidGrid>
  )

  const sharedStyleProps = {
    strings,
    isDark,
    isEnglish,
    settings,
    stats,
    history,
    isRunning,
    isStopping,
    isTransitioning,
    isDirectMode,
    isPolicyMode,
    dotColor,
    statusText,
    elapsedMs,
    intakeSummary,
    intakeItems,
    selectedProfile,
    activePolicyGroup: activeEgressGroup || primaryPolicy,
    policyModels,
    testingIds,
    testingGroupTags,
    egressIp,
    egressLoading,
    lastDirectCountryCode,
    ipRevealed,
    detailsExpanded,
    typeLabel,
    qMeta,
    orgSummary,
    locationText,
    onToggleCore: () => void toggleCore(),
    onSelectOutboundMode: (mode: OutboundMode) => void updateSettings({ outboundMode: mode }, true),
    onOpenProxies: () => {
      if (activeGroupId > 0) setViewingGroupId(activeGroupId)
      setTab('proxies')
    },
    onOpenPolicyGroup: (tag: string) => {
      setFocusedPolicyGroupTag(tag)
      setTab('proxies')
    },
    onSwitchPolicyGroup: (tag: string) => setEgressTargetGroupTag(tag),
    onTestSelected: () => {
      const grp = activeEgressGroup || primaryPolicy
      if (isPolicyMode && grp) {
        if (isRunning) void testPolicyGroup(grp.tag)
      } else if (selectedProfile) {
        void testProfiles([selectedProfile.id])
      }
    },
    onToggleIpReveal: () => setIpRevealed((v) => !v),
    onToggleDetailsExpanded: () => setDetailsExpanded((v) => !v),
    onRefreshEgressIp: () => void inspectEgressIp({ force: true }),
    onCopyIp: (ip: string) => {
      void window.hacbox.writeClipboard(ip).then(() => toast(strings.copied, 'success'))
    },
    onOpenTrafficStats: () => openSubPage('traffic_stats'),
    onOpenConnections: () => openSubPage('connections'),
    onOpenLocalProxy: openLocalProxyDialog
  }

  return (
    <PrismPageShell
      title={strings.navDashboard}
      actions={
        <div className="flex items-center gap-2">
          <PrismTopIconButton
            glyph="Layout"
            title={strings.dashboardStyleTitle}
            onClick={() => setStylePickerOpen(true)}
          />
          <PrismTopIconButton glyph="Help" title={strings.usageGuideTip} onClick={openGuide} />
          <PrismTopIconButton
            glyph="Settings"
            title={strings.navSettings}
            onClick={() => openSubPage('settings')}
          />
        </div>
      }
    >
      <div className="space-y-4">
        {status?.lastError && (
          <div
            className="rounded-[20px] px-4 py-3 text-[13px] font-medium"
            style={{ backgroundColor: 'rgba(255, 59, 48, 0.12)', color: 'var(--hb-red)' }}
          >
            {status.lastError}
          </div>
        )}
        {isWindows &&
          (winBridgeRuntimeState === 'WAITING_NETWORK' || winBridgeRuntimeState === 'FAILED') && (
            <div
              className="rounded-[20px] px-4 py-3 text-[12.5px] font-medium"
              style={{
                backgroundColor:
                  winBridgeRuntimeState === 'FAILED'
                    ? 'rgba(255, 59, 48, 0.12)'
                    : 'rgba(245, 158, 11, 0.14)',
                color: winBridgeRuntimeState === 'FAILED' ? 'var(--hb-red)' : 'var(--hb-amber)'
              }}
            >
              <div>
                {winBridgeRuntimeState === 'FAILED'
                  ? strings.winBridgeFailedHint
                  : strings.winBridgeWaitingHint}
              </div>
              {status?.winBridgeMessage && (
                <div className="mt-1 text-[11px] opacity-85 hb-mono break-all">
                  {status.winBridgeMessage}
                </div>
              )}
            </div>
          )}

        {dashboardStyle === 'LANDMARK' && <DesktopLandmarkBody {...sharedStyleProps} />}
        {dashboardStyle === 'FOCUS' && <DesktopFocusBody {...sharedStyleProps} />}
        {dashboardStyle === 'COMPACT' && <DesktopCompactBody {...sharedStyleProps} />}

        {dashboardStyle === 'CLASSIC' && (
          <>
        {/* Top Row: Adaptive 7:5 Bento -> 1-col stack on compact windows */}
        <PrismMasonryColumns
          breakpoint={740}
          gap={16}
          leftWeight="7fr"
          rightWeight="5fr"
          left={
            <PrismCard className="flex flex-col justify-between gap-4 h-full" radius={28}>
            {/* Top Status Row + Orbiting Comet Capsule Power Switch */}
            <div className="flex items-center justify-between gap-4">
              <div className="min-w-0">
                <div className="flex items-center gap-2">
                  <PulsingStatusDot active={isRunning} color={dotColor} />
                  <h2 className="text-[19px] font-semibold tracking-tight">{statusText}</h2>
                </div>
                <div className="mt-1.5 pl-6 flex items-center gap-2 min-w-0">
                  {isDirectMode ? (
                    <TinyTagPill text={modeLabel} />
                  ) : isRunning ? (
                    <TinyTagPill text={intakeSummary} />
                  ) : activeIntakeLabels.length > 0 ? (
                    <TinyTagPill text={intakeSummary} />
                  ) : (
                    <TinyTagPill text={modeLabel} />
                  )}
                  {isRunning && (
                    <span className="text-[11.5px] hb-mono tabular-nums" style={{ color: 'var(--hb-text-muted)' }}>
                      {formatDuration(elapsedMs)}
                    </span>
                  )}
                </div>
              </div>

              <HeroPowerCapsule
                isRunning={isRunning}
                isTransitioning={isTransitioning}
                title={statusText}
                onClick={() => void toggleCore()}
              />
            </div>

            {/* Seamless Egress IP Zone (zero boxy gray wrapper — faithful to DashboardHeroCard.kt) */}
            <div className="pt-1">
              <div className="flex items-center justify-between gap-3">
                <div className="flex items-center gap-3 min-w-0 flex-1">
                  <CountryFlagSvg countryCode={egressIp?.countryCode} width={36} height={24} />

                  <div className="min-w-0 flex-1">
                    <div className="flex items-center gap-2">
                      <PrismTooltip content={egressIp ? strings.egressFullIpLabel : strings.refresh}>
                        <button
                          type="button"
                          onClick={() => {
                            if (egressIp) setIpRevealed((v) => !v)
                            else void inspectEgressIp({ force: true })
                          }}
                          className="text-left cursor-pointer hover:opacity-80 transition-opacity truncate max-w-full"
                        >
                          <span
                            className={egressIp ? 'hb-mono text-[15.5px] font-bold' : 'text-[13px]'}
                            style={{ color: egressIp ? 'var(--hb-text)' : 'var(--hb-text-muted)' }}
                          >
                            {egressIp
                              ? ipRevealed
                                ? egressIp.ip
                                : maskIp(egressIp.ip)
                              : egressLoading
                                ? strings.egressDetecting
                                : strings.egressTapToRetry}
                          </span>
                        </button>
                      </PrismTooltip>

                      {egressIp && (
                        <TinyTagPill
                          text={egressIp.isDirect ? strings.egressDirect : strings.egressProxy}
                          accentColor={egressIp.isDirect ? undefined : 'var(--hb-primary)'}
                        />
                      )}
                    </div>

                    {(typeLabel || qMeta) && (
                      <div className="flex flex-wrap items-center gap-1.5 mt-1.5">
                        {typeLabel && <TinyTagPill text={typeLabel} />}
                        {qMeta && <TinyTagPill text={qMeta.text} accentColor={qMeta.color} />}
                      </div>
                    )}
                  </div>
                </div>

                <PrismTooltip content={strings.refresh}>
                  <button
                    type="button"
                    disabled={egressLoading}
                    aria-label={strings.refresh}
                    onClick={() => void inspectEgressIp({ force: true })}
                    className="h-7 w-7 rounded-full flex items-center justify-center shrink-0 hb-interactive hover:opacity-85 active:scale-90 cursor-pointer"
                    style={{ backgroundColor: 'var(--hb-block)' }}
                  >
                    <HacIcon
                      glyph="Sync"
                      size={14}
                      color="var(--hb-text-muted)"
                      className={egressLoading ? 'animate-spin' : ''}
                    />
                  </button>
                </PrismTooltip>
              </div>

              {/* Dedicated full-width Organization row (click to expand untruncated ASN/Region/Full IP) */}
              {egressIp && orgSummary && (
                <div className="mt-3">
                  <button
                    type="button"
                    onClick={() => setDetailsExpanded((v) => !v)}
                    className="w-full flex items-center justify-between gap-2 py-1 rounded-lg text-left cursor-pointer hover:opacity-85 transition-opacity"
                  >
                    <div className="flex items-center gap-1.5 min-w-0">
                      <span className="text-[11px] font-medium shrink-0" style={{ color: 'var(--hb-text-faint)' }}>
                        {strings.orgLabel}
                      </span>
                      <span className="text-[12.5px] font-medium truncate">{orgSummary}</span>
                    </div>
                    <HacIcon
                      glyph="ChevronDown"
                      size={13}
                      color="var(--hb-text-faint)"
                      style={{
                        transform: detailsExpanded ? 'rotate(180deg)' : 'rotate(0deg)',
                        transition: 'transform 180ms ease'
                      }}
                    />
                  </button>

                  {detailsExpanded && (
                    <div className="mt-2 pt-2.5 space-y-1.5 text-[12px]" style={{ borderTop: '1px solid var(--hb-divider)' }}>
                      <DetailLine label={strings.orgLabel} value={egressIp.org || '--'} />
                      {egressIp.asn && <DetailLine label="ASN" value={egressIp.asn} mono />}
                      {locationText && <DetailLine label={strings.egressLocationLabel} value={locationText} />}
                      <div className="flex items-center justify-between gap-2">
                        <DetailLine label={strings.egressFullIpLabel} value={egressIp.ip} mono />
                        <PrismTooltip content={strings.copyIp}>
                          <button
                            type="button"
                            aria-label={strings.copyIp}
                            onClick={async () => {
                              await window.hacbox.writeClipboard(egressIp.ip)
                              toast(strings.copied, 'success')
                            }}
                            className="h-6 w-6 rounded-full flex items-center justify-center shrink-0 cursor-pointer hover:opacity-80"
                            style={{ backgroundColor: 'var(--hb-block)' }}
                          >
                            <HacIcon glyph="Copy" size={12} color="var(--hb-text-muted)" />
                          </button>
                        </PrismTooltip>
                      </div>
                      {egressIp.source && <DetailLine label={strings.egressSourceLabel} value={egressIp.source} mono />}
                    </div>
                  )}
                </div>
              )}
            </div>
          </PrismCard>
          }
          right={
            <PrismCard className="flex flex-col justify-between gap-4 h-full" radius={28}>
              <div>
                <SectionHeader glyph="Tune" title={strings.outboundMode} className="mb-3" />
                <PrismSegmentedControl
                  fullWidth
                  value={settings?.outboundMode || 'RULE'}
                  options={[
                    { value: 'RULE', label: strings.modeRule },
                    { value: 'GLOBAL', label: strings.modeGlobal },
                    { value: 'DIRECT', label: strings.modeDirect }
                  ]}
                  onChange={(v) => void updateSettings({ outboundMode: v as OutboundMode }, true)}
                />
              </div>

              {!isDirectMode ? (
                isPolicyMode && (activeEgressGroup || primaryPolicy) ? (
                  (() => {
                    const shownGroup = activeEgressGroup || primaryPolicy!
                    const canSwitch = policyModels.length > 1
                    const groupRowContent = (
                      <div className="flex items-center gap-3 min-w-0 flex-1 text-left">
                        <div
                          className="h-9 w-9 rounded-[11px] flex items-center justify-center shrink-0"
                          style={{ backgroundColor: 'rgba(var(--hb-primary-rgb), 0.11)' }}
                        >
                          <HacIcon glyph="Route" size={18} color="var(--hb-primary)" />
                        </div>
                        <div className="min-w-0 flex-1">
                          <div className="flex items-center gap-1 min-w-0">
                            <span className="text-[14px] font-semibold truncate">{shownGroup.displayName}</span>
                            {canSwitch && (
                              <HacIcon glyph="ChevronDown" size={12} color="var(--hb-text-muted)" className="shrink-0" />
                            )}
                          </div>
                          <div className="flex items-center gap-1.5 mt-0.5 min-w-0">
                            <span
                              className="h-1.5 w-1.5 rounded-full shrink-0"
                              style={{ backgroundColor: shownGroup.dotColor }}
                            />
                            <span className="text-[11px] truncate" style={{ color: 'var(--hb-text-muted)' }}>
                              {shownGroup.resolvedName}
                            </span>
                          </div>
                        </div>
                      </div>
                    )
                    return (
                      <div className="pt-1 flex items-center justify-between gap-2">
                        {canSwitch ? (
                          <div className="min-w-0 flex-1">
                            <PrismPopoverMenu
                              trigger={
                                <button
                                  type="button"
                                  className="w-full flex items-center cursor-pointer hover:opacity-85 transition-opacity"
                                >
                                  {groupRowContent}
                                </button>
                              }
                              actions={policyModels.map((m) => ({
                                label: m.displayName,
                                glyph: m.tag === shownGroup.tag ? 'Check' : undefined,
                                onClick: () => setEgressTargetGroupTag(m.tag)
                              }))}
                            />
                          </div>
                        ) : (
                          <button
                            type="button"
                            onClick={() => {
                              setFocusedPolicyGroupTag(shownGroup.tag)
                              setTab('proxies')
                            }}
                            className="min-w-0 flex-1 flex items-center cursor-pointer hover:opacity-85 transition-opacity"
                          >
                            {groupRowContent}
                          </button>
                        )}
                        <div className="flex items-center gap-1 shrink-0">
                          <button
                            type="button"
                            onClick={() => {
                              if (isRunning) void testPolicyGroup(shownGroup.tag)
                            }}
                            className="px-1.5 py-1 rounded-[8px] cursor-pointer hover:opacity-80"
                          >
                            <span
                              className="text-[11.5px] hb-mono font-medium whitespace-nowrap"
                              style={{
                                color: testingGroupTags[shownGroup.tag]
                                  ? 'var(--hb-text-faint)'
                                  : shownGroup.resolvedLatencyMs > 0
                                    ? shownGroup.resolvedLatencyMs < 350
                                      ? 'var(--hb-green)'
                                      : shownGroup.resolvedLatencyMs < 800
                                        ? 'var(--hb-amber)'
                                        : 'var(--hb-red)'
                                    : 'var(--hb-text-faint)'
                              }}
                            >
                              {testingGroupTags[shownGroup.tag]
                                ? '…'
                                : shownGroup.resolvedLatencyMs > 0
                                  ? `${shownGroup.resolvedLatencyMs}ms`
                                  : shownGroup.resolvedLatencyMs === 0
                                    ? strings.timeout
                                    : '--'}
                            </span>
                          </button>
                          <button
                            type="button"
                            onClick={() => {
                              setFocusedPolicyGroupTag(shownGroup.tag)
                              setTab('proxies')
                            }}
                            className="h-7 w-7 rounded-full flex items-center justify-center cursor-pointer hover:bg-black/[0.05] dark:hover:bg-white/[0.08]"
                            aria-label={strings.navProxies}
                          >
                            <HacIcon glyph="ChevronRight" size={14} color="var(--hb-text-faint)" />
                          </button>
                        </div>
                      </div>
                    )
                  })()
                ) : (
                  <div
                    onClick={() => {
                      if (activeGroupId > 0) {
                        setViewingGroupId(activeGroupId)
                      }
                      setTab('proxies')
                    }}
                    className="pt-1 flex items-center justify-between gap-2 cursor-pointer hover:opacity-85 transition-opacity"
                  >
                    {!isPolicyMode && selectedProfile ? (
                      <>
                        <div className="flex items-center gap-3 min-w-0 flex-1">
                          <div
                            className="h-9 w-9 rounded-[11px] flex items-center justify-center shrink-0"
                            style={{ backgroundColor: 'rgba(var(--hb-primary-rgb), 0.11)' }}
                          >
                            <HacIcon glyph="Proxies" size={18} color="var(--hb-primary)" />
                          </div>
                          <div className="min-w-0 flex-1">
                            <div className="text-[14px] font-semibold truncate">{selectedProfile.name}</div>
                            <div className="flex items-center gap-1.5 mt-0.5 min-w-0">
                              <span
                                className="px-1.5 py-[1px] rounded-[5px] text-[10px] font-semibold hb-mono shrink-0"
                                style={{ backgroundColor: 'var(--hb-block)', color: 'var(--hb-text-muted)' }}
                              >
                                {selectedProfile.protocol === 'CHAIN'
                                  ? 'CHAIN'
                                  : protocolShortTag(selectedProfile.protocol)}
                              </span>
                              <span className="text-[11px] hb-mono truncate" style={{ color: 'var(--hb-text-muted)' }}>
                                {selectedProfile.protocol === 'CHAIN'
                                  ? isEnglish
                                    ? `${(selectedProfile.config.chainHops || []).length} hops`
                                    : `${(selectedProfile.config.chainHops || []).length} 跳`
                                  : `${selectedProfile.config.server}:${selectedProfile.config.serverPort}`}
                              </span>
                            </div>
                          </div>
                        </div>
                        <div className="flex items-center gap-1 shrink-0">
                          <button
                            type="button"
                            onClick={(e) => {
                              e.stopPropagation()
                              void testProfiles([selectedProfile.id])
                            }}
                            className="px-1.5 py-1 rounded-[8px] cursor-pointer hover:opacity-80"
                          >
                            <span
                              className="text-[11.5px] hb-mono font-medium whitespace-nowrap"
                              style={{
                                color: testingIds[selectedProfile.id]
                                  ? 'var(--hb-text-faint)'
                                  : selectedProfile.latencyMs > 0
                                    ? selectedProfile.latencyMs < 350
                                      ? 'var(--hb-green)'
                                      : selectedProfile.latencyMs < 800
                                        ? 'var(--hb-amber)'
                                        : 'var(--hb-red)'
                                    : 'var(--hb-text-faint)'
                              }}
                            >
                              {testingIds[selectedProfile.id]
                                ? '…'
                                : selectedProfile.latencyMs > 0
                                  ? `${selectedProfile.latencyMs}ms`
                                  : selectedProfile.latencyMs === 0
                                    ? strings.timeout
                                    : '--'}
                            </span>
                          </button>
                          <HacIcon glyph="ChevronRight" size={14} color="var(--hb-text-faint)" />
                        </div>
                      </>
                    ) : (
                      <div className="flex items-center justify-between w-full gap-2">
                        <div className="flex items-center gap-3 min-w-0">
                          <div
                            className="h-9 w-9 rounded-[11px] flex items-center justify-center shrink-0"
                            style={{ backgroundColor: 'var(--hb-block)' }}
                          >
                            <HacIcon glyph="Proxies" size={17} color="var(--hb-text-muted)" />
                          </div>
                          <span className="text-[13px] truncate" style={{ color: 'var(--hb-text-muted)' }}>
                            {strings.noNodeSelectedHint}
                          </span>
                        </div>
                        <HacIcon glyph="ChevronRight" size={14} color="var(--hb-text-faint)" />
                      </div>
                    )}
                  </div>
                )
              ) : (
                <div
                  className="pt-1 flex items-center gap-2.5 text-[12.5px]"
                  style={{ color: 'var(--hb-text-muted)' }}
                >
                  <HacIcon glyph="Route" size={15} color="var(--hb-text-faint)" />
                  <span className="truncate">{strings.directModeActiveHint}</span>
                </div>
              )}
            </PrismCard>
          }
        />

        {/* Dedicated Slim Proxy Intake Strip — linked 1:1 with live Hero Power state */}
        <PrismFluidGrid minItemWidth={205} maxCols={isWindows ? 3 : 2} gap={14}>
          <IntakeSwitchTile
            glyph="LocalProxy"
            title={strings.systemProxy}
            {...proxyTile}
            switchChecked={isRunning && proxyEnabled}
            onChange={(v) => void handleToggleSysProxy(v)}
          />
          {isWindows && (
            <IntakeSwitchTile
              glyph="Apps"
              title={strings.winBridgeShort}
              active={winBridgeActuallyActive}
              switchChecked={isRunning ? Boolean(settings?.winBridgeEnabled) : false}
              statusTone={
                winBridgeRuntimeState === 'FAILED'
                  ? 'danger'
                  : winBridgeRuntimeState === 'WAITING_NETWORK' || winBridgeRuntimeState === 'RECOVERING'
                    ? 'warning'
                    : 'normal'
              }
              armed={!isRunning && !winBridgeDegraded && Boolean(settings?.winBridgeEnabled)}
              badge={
                winBridgeStatusTag
                  ? winBridgeStatusTag
                  : winBridgeTotal > 0
                    ? `${strings.outboundProxy} ${winBridgeTotal}`
                    : !isRunning && settings?.winBridgeEnabled
                      ? strings.winBridgeStandbyTag
                      : undefined
              }
              badgeColor={
                winBridgeRuntimeState === 'FAILED'
                  ? 'var(--hb-red)'
                  : winBridgeRuntimeState === 'WAITING_NETWORK' || winBridgeRuntimeState === 'RECOVERING'
                    ? 'var(--hb-amber)'
                    : winBridgeActuallyActive
                      ? 'var(--hb-primary)'
                      : undefined
              }
              onLabelClick={() => openSubPage('win_bridge')}
              onChange={(v) => void handleToggleWinBridge(v)}
            />
          )}
          <IntakeSwitchTile
            glyph="Bolt"
            title={strings.tunMode}
            active={isRunning && Boolean(settings?.tunEnabled)}
            armed={!isRunning && Boolean(settings?.tunEnabled)}
            badge={
              privilege && !privilege.tunReady
                ? strings.tunNeedAuthTag
                : settings?.perAppEnabled && tunPerAppTotal > 0
                  ? settings.perAppBypassMode
                    ? `${strings.outboundDirect} ${tunPerAppTotal}`
                    : `${strings.outboundProxy} ${tunPerAppTotal}`
                  : !isRunning && settings?.tunEnabled
                    ? isEnglish
                      ? 'Standby'
                      : '待机'
                    : undefined
            }
            badgeColor={
              privilege && !privilege.tunReady
                ? 'var(--hb-amber)'
                : isRunning && settings?.tunEnabled
                  ? 'var(--hb-primary)'
                  : undefined
            }
            onLabelClick={() => openSubPage('app_proxy')}
            onChange={(v) => void handleToggleTun(v)}
          />
        </PrismFluidGrid>

        {/* Network Speed Waveform Card */}
        <PrismCard radius={26}>
          <SectionHeader
            glyph="Speed"
            title={strings.networkSpeed}
            className="mb-2.5"
            trailing={
              <div className="flex items-center gap-4 text-[12px] hb-mono">
                <span className="flex items-center gap-1" style={{ color: 'var(--hb-text)' }}>
                  <HacIcon glyph="ArrowUp" size={13} color="var(--hb-text-muted)" />
                  {formatSpeed(stats.uplinkRate)}
                </span>
                <span className="flex items-center gap-1 font-semibold" style={{ color: 'var(--hb-text)' }}>
                  <HacIcon glyph="ArrowDown" size={13} color="var(--hb-primary)" />
                  {formatSpeed(stats.downlinkRate)}
                </span>
              </div>
            }
          />
          <TrafficChart history={history} height={124} />
        </PrismCard>

        {/* Adaptive 2 -> 4-column Telemetry Tiles (quiet 2-level typography, zero small-text clutter) */}
        <PrismFluidGrid minItemWidth={185} maxCols={4} gap={14}>
          <MetricTile
            glyph="Traffic"
            title={strings.sessionTraffic}
            primary={formatBytes(stats.downlinkTotal + stats.uplinkTotal)}
            onClick={() => openSubPage('traffic_stats')}
          />
          <MetricTile
            glyph="Connections"
            title={strings.activeConnections}
            primary={`${stats.activeConnections}`}
            onClick={() => openSubPage('connections')}
          />
          <MetricTile
            glyph="Memory"
            title={strings.coreMemory}
            primary={stats.memoryBytes > 0 ? formatBytes(stats.memoryBytes) : '--'}
          />
          <MetricTile
            glyph="LocalProxy"
            title={strings.localProxy}
            primary={`:${settings?.mixedPort || 2080}`}
            inlineTag={settings?.allowLan ? 'LAN' : undefined}
            onClick={openLocalProxyDialog}
          />
        </PrismFluidGrid>
          </>
        )}
      </div>

      <DesktopStylePickerDialog
        open={stylePickerOpen}
        currentStyle={dashboardStyle}
        isDark={isDark}
        strings={strings}
        onSelect={handleSelectStyle}
        onClose={() => setStylePickerOpen(false)}
      />

      {/* Quick Local Proxy Settings Dialog */}
      <PrismDialog
        open={localProxyOpen}
        title={strings.localProxyDialogTitle}
        onClose={() => {
          if (!proxySaving) setLocalProxyOpen(false)
        }}
        widthClass="max-w-md"
      >
        {(() => {
          const trimmed = proxyPortInput.trim()
          const parsedPort = /^\d+$/.test(trimmed) ? Number(trimmed) : Number.NaN
          const validPort = Number.isInteger(parsedPort) && parsedPort >= 1024 && parsedPort <= 65535
          const api = settings?.externalController
          const hasControllerConflict =
            validPort &&
            Boolean(
              (api?.enabled && parsedPort === api.port) || (api?.native?.enabled && parsedPort === api.native.port)
            )
          const inlineError = !validPort
            ? strings.controllerPortError
            : hasControllerConflict
              ? strings.controllerConflict
              : proxySaveError
          const displayPort = validPort ? parsedPort : settings?.mixedPort || 2080
          const copyUrl = async (url: string) => {
            await window.hacbox.writeClipboard(url)
            toast(strings.copied, 'success')
          }

          return (
            <form
              className="space-y-4"
              onSubmit={async (e) => {
                e.preventDefault()
                if (!validPort || hasControllerConflict || proxySaving) return
                setProxySaving(true)
                setProxySaveError(null)
                const res = await updateSettings({ mixedPort: parsedPort, allowLan: proxyAllowLan }, true)
                setProxySaving(false)
                if (res.ok) {
                  setLocalProxyOpen(false)
                  toast(strings.localProxySaved, 'success')
                } else {
                  setProxySaveError(res.error || strings.controllerBusy)
                }
              }}
            >
              <PrismTextField
                label={strings.mixedPortLabel}
                value={proxyPortInput}
                mono
                type="number"
                placeholder="2080"
                onChange={(v) => {
                  setProxyPortInput(v)
                  setProxySaveError(null)
                }}
              />

              <div className="rounded-[18px] overflow-hidden" style={{ backgroundColor: 'var(--hb-block)' }}>
                <PrismSwitchRow
                  title={strings.allowLanLabel}
                  checked={proxyAllowLan}
                  onChange={(v) => {
                    setProxyAllowLan(v)
                    setProxySaveError(null)
                  }}
                />
                <PrismHairlineDivider startIndent={18} />
                <button
                  type="button"
                  onClick={() => void copyUrl(`http://127.0.0.1:${displayPort}`)}
                  className="w-full px-4 py-3 flex items-center justify-between text-left cursor-pointer hover:bg-black/[0.03] dark:hover:bg-white/[0.03] transition-colors"
                >
                  <span className="text-[13.5px]">HTTP</span>
                  <span className="flex items-center gap-1.5 text-[12.5px] hb-mono" style={{ color: 'var(--hb-text-muted)' }}>
                    127.0.0.1:{displayPort}
                    <HacIcon glyph="Copy" size={13} color="var(--hb-text-faint)" />
                  </span>
                </button>
                <PrismHairlineDivider startIndent={18} />
                <button
                  type="button"
                  onClick={() => void copyUrl(`socks5://127.0.0.1:${displayPort}`)}
                  className="w-full px-4 py-3 flex items-center justify-between text-left cursor-pointer hover:bg-black/[0.03] dark:hover:bg-white/[0.03] transition-colors"
                >
                  <span className="text-[13.5px]">SOCKS5</span>
                  <span className="flex items-center gap-1.5 text-[12.5px] hb-mono" style={{ color: 'var(--hb-text-muted)' }}>
                    127.0.0.1:{displayPort}
                    <HacIcon glyph="Copy" size={13} color="var(--hb-text-faint)" />
                  </span>
                </button>
              </div>

              {inlineError && (
                <div role="alert" className="text-[12.5px] pl-1" style={{ color: 'var(--hb-red)' }}>
                  {inlineError}
                </div>
              )}

              <div className="flex justify-end gap-2 pt-1">
                <PrismPillButton
                  variant="ghost"
                  disabled={proxySaving}
                  onClick={() => setLocalProxyOpen(false)}
                >
                  {strings.cancel}
                </PrismPillButton>
                <PrismPillButton
                  type="submit"
                  variant="primary"
                  disabled={!validPort || hasControllerConflict || proxySaving}
                >
                  {strings.save}
                </PrismPillButton>
              </div>
            </form>
          )
        })()}
      </PrismDialog>
    </PrismPageShell>
  )
}

const DetailLine: React.FC<{ label: string; value: string; mono?: boolean }> = ({ label, value, mono }) => (
  <div className="flex items-baseline gap-3 min-w-0">
    <span className="text-[11px] shrink-0 w-12" style={{ color: 'var(--hb-text-faint)' }}>
      {label}
    </span>
    <span className={`text-[12px] break-all hb-select-text ${mono ? 'hb-mono' : ''}`}>{value}</span>
  </div>
)

const IntakeSwitchTile: React.FC<{
  glyph: 'LocalProxy' | 'Apps' | 'Bolt'
  title: string
  tonal?: boolean
  active: boolean
  switchChecked?: boolean
  statusTone?: 'normal' | 'warning' | 'danger'
  armed?: boolean
  badge?: string
  badgeColor?: string
  onLabelClick?: () => void
  onChange: (next: boolean) => void
}> = ({ glyph, title, tonal = false, active, switchChecked, statusTone = 'normal', armed, badge, badgeColor, onLabelClick, onChange }) => {
  const iconBg =
    statusTone === 'danger'
      ? 'rgba(255, 59, 48, 0.14)'
      : statusTone === 'warning'
        ? 'rgba(245, 158, 11, 0.16)'
        : active
          ? 'rgba(var(--hb-primary-rgb), 0.13)'
          : tonal
            ? 'var(--hb-card)'
            : 'var(--hb-block)'
  const iconColor =
    statusTone === 'danger'
      ? 'var(--hb-red)'
      : statusTone === 'warning'
        ? 'var(--hb-amber)'
        : active
          ? 'var(--hb-primary)'
          : 'var(--hb-text-muted)'
  const inner = (
    <div className="flex items-center justify-between gap-2.5" style={{ opacity: !active && armed ? 0.78 : 1 }}>
      <div
        onClick={onLabelClick}
        className={`flex items-center gap-2.5 min-w-0 flex-1 ${
          onLabelClick ? 'cursor-pointer hover:opacity-80 transition-opacity' : ''
        }`}
      >
        <div
          className="h-8 w-8 rounded-[10px] flex items-center justify-center shrink-0 transition-colors"
          style={{
            backgroundColor: iconBg,
            color: iconColor
          }}
        >
          <HacIcon glyph={glyph} size={16} />
        </div>
        <span className="text-[13.5px] font-semibold truncate">{title}</span>
        {badge && <TinyTagPill text={badge} accentColor={badgeColor} />}
        {onLabelClick && <HacIcon glyph="ChevronRight" size={12} color="var(--hb-text-faint)" className="shrink-0" />}
      </div>
      <PrismSwitch checked={switchChecked ?? active} onChange={onChange} />
    </div>
  )
  if (tonal) {
    return (
      <div className="px-3.5 py-2.5 rounded-[18px]" style={{ backgroundColor: 'var(--hb-block)' }}>
        {inner}
      </div>
    )
  }
  return (
    <PrismCard padding="px-4 py-3" radius={22}>
      {inner}
    </PrismCard>
  )
}

const MetricTile: React.FC<{
  glyph: 'Traffic' | 'Connections' | 'Memory' | 'LocalProxy'
  title: string
  primary: string
  inlineTag?: string
  onClick?: () => void
}> = ({ glyph, title, primary, inlineTag, onClick }) => (
  <PrismCard padding="px-4 py-3.5" radius={22} onClick={onClick}>
    <div className="flex items-center justify-between gap-2">
      <div className="flex items-center gap-1.5 min-w-0">
        <HacIcon glyph={glyph} size={15} color="var(--hb-text-muted)" />
        <span className="text-[12px] font-medium truncate" style={{ color: 'var(--hb-text-muted)' }}>
          {title}
        </span>
      </div>
      {onClick && <HacIcon glyph="ChevronRight" size={12} color="var(--hb-text-faint)" className="shrink-0" />}
    </div>
    <div className="mt-2.5 flex items-center gap-1.5 min-w-0">
      <span className="text-[20px] font-semibold hb-mono truncate">{primary}</span>
      {inlineTag && <TinyTagPill text={inlineTag} accentColor="var(--hb-primary)" />}
    </div>
  </PrismCard>
)
