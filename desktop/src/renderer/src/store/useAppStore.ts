import { create } from 'zustand'
import { resolveStrings } from '@/i18n/strings'
import { compareLogEntries, SnapshotVersionGuard } from '@shared/types'
import type {
  ActiveConnection,
  AppBundleInfo,
  AppSettings,
  CatalogRuleSet,
  CoreLogEntry,
  CoreStatsSnapshot,
  CoreStatus,
  SystemProxyCheck,
  DesktopMeta,
  DesktopUpdateState,
  EgressIpInfo,
  InstalledAppInfo,
  OutboundGroupSnapshot,
  PolicyGroup,
  ProxyGroup,
  ProxyProfile,
  PrivilegeStatus,
  RoutingProfile,
  RoutingRule,
  RuleSetEntry,
  RuleSetsListResponse,
  RunningProcessInfo,
  StateSnapshot,
  TailscaleConfig,
  TailscalePingResult,
  TailscaleStatusSnapshot,
  TrafficRange,
  TrafficStatsResponse
} from '@shared/types'

export type TopTab = 'dashboard' | 'proxies' | 'profiles' | 'tools'
export type ToolDetailKey =
  | 'traffic_stats'
  | 'connections'
  | 'logs'
  | 'singbox_dashboard'
  | 'routing'
  | 'tailscale'
  | 'win_bridge'
  | 'app_proxy'
  | 'cloud_sync'
  | 'updates'
  | 'settings'
export type SubPage = null | ToolDetailKey
export type SidebarMode = 'auto' | 'collapsed' | 'hidden'
export type PrivilegeAutoTarget = null | 'tun' | 'winbridge'

export interface TrafficPoint {
  ts: number
  proxyDown: number
  proxyUp: number
  directDown: number
  directUp: number
}

export interface ToastItem {
  id: number
  message: string
  tone: 'info' | 'success' | 'error'
}

interface AppStoreState {
  ready: boolean
  coreDisconnected: boolean
  connectionEpoch: number
  activeTab: TopTab
  subPage: SubPage
  toolsDetail: ToolDetailKey
  updateTab: 'app' | 'core'
  viewingGroupId: number | null
  sidebarMode: SidebarMode
  tunPromptOpen: boolean
  tunPromptTarget: PrivilegeAutoTarget
  guideOpen: boolean
  onboardingOpen: boolean
  meta: DesktopMeta | null
  systemProxyCheck?: SystemProxyCheck
  settings: AppSettings | null
  groups: ProxyGroup[]
  profiles: ProxyProfile[]
  rules: RoutingRule[]
  routingProfiles: RoutingProfile[]
  ruleSetEntries: RuleSetEntry[]
  ruleSetCatalog: CatalogRuleSet[]
  policyGroups: PolicyGroup[]
  runtimeGroups: OutboundGroupSnapshot[]
  testingGroupTags: Record<string, boolean>
  focusedPolicyGroupTag: string | null
  egressTargetGroupTag: string | null
  status: CoreStatus | null
  tailscaleStatus: TailscaleStatusSnapshot
  privilege: PrivilegeStatus | null
  stats: CoreStatsSnapshot
  trafficHistory: TrafficPoint[]
  connections: ActiveConnection[]
  logs: CoreLogEntry[]
  logCount: number
  egressIp: EgressIpInfo | null
  egressLoading: boolean
  egressError: string | null
  lastDirectCountryCode: string
  testingProfileIds: Record<number, boolean>
  appBundles: AppBundleInfo[]
  bundlesLoading: boolean
  syncingBundleIds: Record<string, boolean>
  installedApps: InstalledAppInfo[]
  runningProcesses: RunningProcessInfo[]
  appsLoading: boolean
  processesLoading: boolean
  updateState: DesktopUpdateState | null
  toasts: ToastItem[]

  setTab: (tab: TopTab) => void
  setToolsDetail: (detail: ToolDetailKey) => void
  setUpdateTab: (tab: 'app' | 'core') => void
  setViewingGroupId: (groupId: number) => void
  openUpdateCenter: (tab?: 'app' | 'core', isSplit?: boolean) => void
  setSidebarMode: (mode: SidebarMode) => void
  cycleSidebarMode: (currentlyCollapsed: boolean) => void
  openTunPrompt: (target?: PrivilegeAutoTarget) => void
  closeTunPrompt: () => void
  openGuide: () => void
  closeGuide: () => void
  openOnboarding: () => void
  closeOnboarding: () => void
  openSubPage: (page: SubPage) => void
  goBack: () => void
  toast: (message: string, tone?: 'info' | 'success' | 'error') => void
  dismissToast: (id: number) => void
  applySnapshot: (snap: StateSnapshot) => void
  bootstrap: () => Promise<void>
  toggleCore: () => Promise<void>
  updateSettings: (
    patch: Partial<AppSettings>,
    reloadIfRunning?: boolean,
    tailscaleFields?: string[]
  ) => Promise<{
    ok: boolean
    busyPort?: boolean
    hostUnavailable?: boolean
    busyKind?: 'clash' | 'native'
    busyPortNum?: number
    error?: string
  }>
  selectProfile: (profileId: number) => Promise<void>
  activateGroup: (groupId: number) => Promise<ProxyProfile | null>
  saveProfile: (profile: ProxyProfile) => Promise<void>
  deleteProfile: (profileId: number) => Promise<void>
  importText: (text: string, groupId?: number, groupName?: string) => Promise<number>
  addSubscription: (
    url: string,
    name?: string,
    importMode?: 'NODES_ONLY' | 'FULL_CONFIG',
    options?: { autoUpdate?: boolean; autoUpdateIntervalHr?: number; userAgent?: string }
  ) => Promise<number>
  importRawFullConfig: (name: string, content: string, importMode: 'NODES_ONLY' | 'FULL_CONFIG') => Promise<{ count: number; pgCount: number; ruleCount: number }>
  refreshSubscription: (groupId: number) => Promise<number>
  saveGroup: (group: ProxyGroup) => Promise<void>
  deleteGroup: (groupId: number) => Promise<void>
  refreshAllSubscriptions: () => Promise<{ updatedGroups: number; totalNodes: number }>
  clearLatencies: (groupId: number) => Promise<void>
  resetProfileTraffic: () => Promise<void>
  fetchTrafficStats: (range: TrafficRange) => Promise<TrafficStatsResponse>
  resetAllTrafficHistory: () => Promise<void>
  deleteTimedOut: (groupId: number) => Promise<number>
  deduplicateProfiles: (groupId: number) => Promise<number>
  exportGroupLinks: (groupId: number) => Promise<{ links: string; exported: number; skipped: number }>
  refreshTailscaleStatus: () => Promise<TailscaleStatusSnapshot>
  setTailscaleExitNode: (stableId: string, exitNode: string) => Promise<void>
  pingTailscalePeer: (peerIp: string, timeoutMs?: number) => Promise<TailscalePingResult>
  logoutTailscale: () => Promise<void>
  testProfiles: (profileIds: number[]) => Promise<void>
  saveRule: (rule: RoutingRule) => Promise<void>
  deleteRule: (ruleId: number) => Promise<void>
  resetDefaultRules: (profileId?: string) => Promise<void>
  saveRoutingProfile: (profile: RoutingProfile, seedDefaultRules?: boolean) => Promise<RoutingProfile>
  duplicateRoutingProfile: (sourceId: string, name: string) => Promise<RoutingProfile>
  deleteRoutingProfile: (id: string) => Promise<void>
  selectRoutingProfile: (id: string) => Promise<void>
  updateRuleSets: () => Promise<void>
  loadRuleSets: () => Promise<void>
  saveCustomRuleSet: (entry: Partial<RuleSetEntry> & { tag: string }) => Promise<RuleSetEntry>
  updateSingleRuleSet: (tag: string) => Promise<RuleSetEntry>
  deleteCustomRuleSet: (tag: string) => Promise<void>
  setFocusedPolicyGroupTag: (tag: string | null) => void
  setEgressTargetGroupTag: (tag: string | null) => void
  savePolicyGroup: (group: PolicyGroup) => Promise<boolean>
  deletePolicyGroup: (id: number) => Promise<void>
  applyPolicyTemplate: () => Promise<boolean>
  selectPolicyOutbound: (groupTag: string, targetTag: string, subGroupId?: number) => Promise<void>
  testPolicyGroup: (groupTag: string) => Promise<void>
  refreshRuntimeGroups: () => Promise<void>
  refreshConnections: () => Promise<void>
  clearConnections: () => void
  closeConnection: (id: string) => Promise<void>
  closeAllConnections: () => Promise<void>
  subscribeLogs: () => () => void
  clearLogs: () => Promise<void>
  inspectEgressIp: (opts?: { force?: boolean; delayMs?: number; retryStep?: number }) => Promise<void>
  setAppForeground: (foreground: boolean) => void
  setDashboardVisible: (visible: boolean) => void
  onHostNetworkChanged: () => void
  loadAppBundles: (refresh?: boolean, opts?: { silent?: boolean }) => Promise<void>
  toggleAppBundle: (scope: 'winbridge' | 'tun', id: string) => Promise<void>
  syncLocalTool: (id: string, name: string, enable: boolean) => Promise<void>
  loadInstalledApps: (opts?: { silent?: boolean; force?: boolean }) => Promise<void>
  loadRunningProcesses: () => Promise<void>
  installPrivilege: () => Promise<boolean>
  uninstallPrivilege: () => Promise<void>
  checkDesktopUpdate: () => Promise<void>
  checkDesktopUpdateSilent: () => Promise<void>
  downloadDesktopUpdate: () => Promise<void>
  pauseDesktopUpdate: () => Promise<void>
  cancelDesktopUpdate: () => Promise<void>
  installAndRestartDesktopUpdate: () => Promise<void>
}

const emptyStats: CoreStatsSnapshot = {
  running: false,
  uplinkTotal: 0,
  downlinkTotal: 0,
  proxyUplinkTotal: 0,
  proxyDownlinkTotal: 0,
  directUplinkTotal: 0,
  directDownlinkTotal: 0,
  uplinkRate: 0,
  downlinkRate: 0,
  proxyUpRate: 0,
  proxyDownRate: 0,
  directUpRate: 0,
  directDownRate: 0,
  activeConnections: 0,
  memoryBytes: 0,
  goroutines: 0,
  logCount: 0
}

const MAX_UI_LOGS = 1000
const LOG_FLUSH_INTERVAL_MS = 100

class LogRingBuffer {
  private buf: Array<CoreLogEntry | undefined> = []
  private head = 0
  private count = 0

  constructor(private readonly capacity: number) {}

  get size(): number {
    return this.count
  }

  push(entry: CoreLogEntry): void {
    if (this.capacity <= 0) return
    if (this.count < this.capacity) {
      this.buf[(this.head + this.count) % this.capacity] = entry
      this.count += 1
    } else {
      this.buf[this.head] = entry
      this.head = (this.head + 1) % this.capacity
    }
  }

  drain(): CoreLogEntry[] {
    if (this.count === 0) return []
    const out = new Array<CoreLogEntry>(this.count)
    for (let i = 0; i < this.count; i++) {
      const idx = (this.head + i) % this.capacity
      out[i] = this.buf[idx] as CoreLogEntry
      this.buf[idx] = undefined
    }
    this.head = 0
    this.count = 0
    return out
  }

  filterOut(seen: ReadonlySet<string>): void {
    if (this.count === 0 || seen.size === 0) return
    const items = this.drain()
    for (let i = 0; i < items.length; i++) {
      const item = items[i]
      if (!seen.has(`${item.id}:${item.timestampMs}`)) {
        this.push(item)
      }
    }
  }

  clear(): void {
    if (this.buf.length > 0) {
      this.buf.length = 0
    }
    this.head = 0
    this.count = 0
  }
}

let toastSeq = 1
let eventsBound = false
let logSubscriberCount = 0
let logHydrateSeq = 0
let connectionsReqSeq = 0
const pendingLogQueue = new LogRingBuffer(MAX_UI_LOGS)
let activeHydrateTail: LogRingBuffer | null = null
let logFlushTimer: number | null = null
let logStreamReceivedDuringClear = false
const MAX_SNAPSHOT_RESYNC_ATTEMPTS = 5
let coreDisconnectNotified = false
const snapshotGuard = new SnapshotVersionGuard()
let connectionEpoch = 0
let snapshotResyncPromise: Promise<void> | null = null
let snapshotResyncNeedsRetry = false
let coreDisconnected = false
let connectionSnapshotSynced = false

function scheduleSnapshotResync(
  get: () => AppStoreState,
  expectedEpoch = connectionEpoch
): Promise<void> {
  if (snapshotResyncPromise) {
    snapshotResyncNeedsRetry = true
    return snapshotResyncPromise
  }
  const epoch = expectedEpoch
  const task = (async () => {
    for (let attempt = 0; attempt < MAX_SNAPSHOT_RESYNC_ATTEMPTS; attempt++) {
      if (epoch !== connectionEpoch) return
      snapshotResyncNeedsRetry = false
      let fresh: StateSnapshot | null = null
      try {
        fresh = await window.hacbox.rpc<StateSnapshot>('state/get')
      } catch {
        return
      }
      if (epoch !== connectionEpoch) return
      if (fresh) {
        get().applySnapshot(fresh)
      }
      if (connectionSnapshotSynced && get().ready && get().settings && !snapshotResyncNeedsRetry) {
        return
      }
    }
  })().finally(() => {
    if (snapshotResyncPromise === task) {
      snapshotResyncPromise = null
      snapshotResyncNeedsRetry = false
    }
  })
  snapshotResyncPromise = task
  return task
}

function appendCappedLogs(base: CoreLogEntry[], tail: CoreLogEntry[]): CoreLogEntry[] {
  if (tail.length >= MAX_UI_LOGS) {
    return tail.slice(-MAX_UI_LOGS)
  }
  const overflow = base.length + tail.length - MAX_UI_LOGS
  if (overflow <= 0) {
    return [...base, ...tail]
  }
  return [...base.slice(overflow), ...tail]
}

function resetPendingLogs(): void {
  pendingLogQueue.clear()
  if (activeHydrateTail !== null) {
    activeHydrateTail.clear()
    activeHydrateTail = null
  }
  if (logFlushTimer !== null) {
    window.clearTimeout(logFlushTimer)
    logFlushTimer = null
  }
}

function hydrateRecentLogs(
  set: (fn: (prev: AppStoreState) => Partial<AppStoreState>) => void
): void {
  const seq = ++logHydrateSeq
  const capturedTail = new LogRingBuffer(MAX_UI_LOGS)
  activeHydrateTail = capturedTail
  void window.hacbox
    .rpc<CoreLogEntry[]>('logs/recent')
    .then((recent) => {
      if (seq !== logHydrateSeq || logSubscriberCount <= 0) {
        capturedTail.clear()
        return
      }
      if (activeHydrateTail === capturedTail) {
        activeHydrateTail = null
      }
      // Treat server logs/recent (including CoreClient's merged [core] stderr ring) as authoritative,
      // deduplicate with live events captured while the request was in flight, sort deterministically
      // so evicted older ring entries (e.g. >200 stderr burst) never invert behind newer ones, then cap.
      const base = recent || []
      const seen = new Set<string>()
      const combined: CoreLogEntry[] = []
      for (const item of base) {
        const key = `${item.id}:${item.timestampMs}`
        if (!seen.has(key)) {
          seen.add(key)
          combined.push(item)
        }
      }
      const capturedItems = capturedTail.drain()
      capturedTail.clear()
      for (const item of capturedItems) {
        const key = `${item.id}:${item.timestampMs}`
        if (!seen.has(key)) {
          seen.add(key)
          combined.push(item)
        }
      }
      pendingLogQueue.filterOut(seen)
      combined.sort(compareLogEntries)
      const merged = combined.length > MAX_UI_LOGS ? combined.slice(-MAX_UI_LOGS) : combined
      set(() => ({ logs: merged, logCount: merged.length }))
    })
    .catch(() => {
      capturedTail.clear()
      if (activeHydrateTail === capturedTail) {
        activeHydrateTail = null
      }
    })
}

// FlClash / Android CoreController.kt aligned Egress IP probe scheduler state
const EGRESS_CONFIRM_RETRY_MS = 1200
const EGRESS_RESUME_STALE_MS = 60_000
const EGRESS_CACHE_TTL_MS = 5 * 60_000
const MAX_EGRESS_CACHE_ENTRIES = 32
const EGRESS_RECHECK_DELAYS_MS = [15_000, 45_000]

interface CachedEgressEntry {
  info: EgressIpInfo
  storedAtMs: number
}

const egressCache = new Map<string, CachedEgressEntry>()

function getFreshEgressCache(
  key: string,
  nowMs: number,
  expectedDirect: boolean
): EgressIpInfo | null {
  const entry = egressCache.get(key)
  if (!entry) return null
  if (nowMs - entry.storedAtMs > EGRESS_CACHE_TTL_MS || entry.info.isDirect !== expectedDirect) {
    egressCache.delete(key)
    return null
  }
  return entry.info
}

function putEgressCache(key: string, info: EgressIpInfo, nowMs: number): void {
  if (egressCache.size >= MAX_EGRESS_CACHE_ENTRIES && !egressCache.has(key)) {
    let oldestKey: string | null = null
    let oldestTs = Infinity
    for (const [k, v] of egressCache.entries()) {
      if (v.storedAtMs < oldestTs) {
        oldestTs = v.storedAtMs
        oldestKey = k
      }
    }
    if (oldestKey !== null) egressCache.delete(oldestKey)
  }
  egressCache.set(key, { info, storedAtMs: nowMs })
}

function hashProfileConfig(profile: ProxyProfile): string {
  const raw = JSON.stringify(profile.config || {})
  let h = 2166136261
  for (let i = 0; i < raw.length; i++) {
    h ^= raw.charCodeAt(i)
    h = Math.imul(h, 16777619)
  }
  return `${profile.id}:${profile.protocol}:${profile.config?.server || ''}:${profile.config?.serverPort || 0}:${h >>> 0}`
}

function resolveDesktopEgressRoute(
  settings: AppSettings,
  useProxy: boolean,
  snaps: OutboundGroupSnapshot[],
  profiles: ProxyProfile[],
  targetGroupTag: string,
  probeHostEpoch: number
): { cacheKey: string | null; expectedDirect: boolean; resolvedLeafTag: string } {
  if (!useProxy) {
    return { cacheKey: `direct:h${probeHostEpoch}`, expectedDirect: true, resolvedLeafTag: 'direct' }
  }
  if (settings.policyGroupsEnabled) {
    const snap = targetGroupTag ? snaps.find((g) => g.tag === targetGroupTag) : snaps[0]
    const chain = snap?.chain || []
    const leafTag =
      (chain.length > 0 ? chain[chain.length - 1] : '') ||
      snap?.resolved ||
      snap?.selected ||
      ''
    if (leafTag.toLowerCase() === 'direct') {
      return { cacheKey: `direct:h${probeHostEpoch}`, expectedDirect: true, resolvedLeafTag: 'direct' }
    }
    if (leafTag.startsWith('node_')) {
      const pid = Number(leafTag.slice(5))
      const profile = Number.isFinite(pid) ? profiles.find((p) => p.id === pid) : undefined
      if (profile) {
        return {
          cacheKey: `proxy:${settings.outboundMode}:node:${hashProfileConfig(profile)}:h${probeHostEpoch}`,
          expectedDirect: false,
          resolvedLeafTag: leafTag
        }
      }
    }
    return { cacheKey: null, expectedDirect: false, resolvedLeafTag: leafTag }
  }
  const profile = profiles.find((p) => p.id === settings.selectedProfileId)
  if (!profile) {
    return { cacheKey: null, expectedDirect: false, resolvedLeafTag: '' }
  }
  return {
    cacheKey: `proxy:${settings.outboundMode}:node:${hashProfileConfig(profile)}:h${probeHostEpoch}`,
    expectedDirect: false,
    resolvedLeafTag: `node_${profile.id}`
  }
}

let egressProbeSeq = 0
let coreEpoch = 0
let hostEpoch = 0
let routeEpoch = 0
let appForeground = typeof document !== 'undefined' ? !document.hidden : true
let dashboardVisible = true
let pendingEgressResync = false
let lastEgressProbeKey: string | null = null
let inFlightProbeKey: string | null = null
let lastEgressSuccessMs = 0
let egressDelayTimer: number | null = null
let egressRetryTimer: number | null = null
let lastCommittedCoreSig: string | null = null
let lastCommittedRouteSig: string | null = null
let installedAppsInFlight: Promise<void> | null = null
let installedAppsReqSeq = 0
let runningProcsReqSeq = 0
let appBundlesReadSeq = 0
let toolSyncSeq = 0
let bundleSyncCommitGen = 0
const toolSyncWriteSeqById: Record<string, number> = {}
const toolSyncCommittedById: Record<
  string,
  { commitGen: number; syncActive: boolean; syncTarget?: string }
> = {}

function clearEgressTimers(): void {
  if (egressDelayTimer !== null) {
    window.clearTimeout(egressDelayTimer)
    egressDelayTimer = null
  }
  if (egressRetryTimer !== null) {
    window.clearTimeout(egressRetryTimer)
    egressRetryTimer = null
  }
}

function sleepMs(ms: number): Promise<void> {
  return new Promise((resolve) => {
    window.setTimeout(resolve, ms)
  })
}

export function resolveActiveGroupId(
  groups: ProxyGroup[],
  profiles: ProxyProfile[],
  settings: AppSettings | null
): number {
  const selectedProfile = profiles.find((p) => p.id === settings?.selectedProfileId) || null
  if (selectedProfile && groups.some((g) => g.id === selectedProfile.groupId)) {
    return selectedProfile.groupId
  }
  if (settings?.selectedGroupId && groups.some((g) => g.id === settings.selectedGroupId)) {
    return settings.selectedGroupId
  }
  return groups[0]?.id ?? -1
}

export const useAppStore = create<AppStoreState>((set, get) => ({
  ready: false,
  coreDisconnected: false,
  connectionEpoch: 0,
  activeTab: 'dashboard',
  subPage: null,
  toolsDetail: 'connections',
  updateTab: 'app',
  viewingGroupId: null,
  sidebarMode: 'auto',
  tunPromptOpen: false,
  tunPromptTarget: null,
  guideOpen: false,
  onboardingOpen: false,
  meta: null,
  settings: null,
  groups: [],
  profiles: [],
  rules: [],
  routingProfiles: [],
  ruleSetEntries: [],
  ruleSetCatalog: [],
  policyGroups: [],
  runtimeGroups: [],
  testingGroupTags: {},
  focusedPolicyGroupTag: null,
  egressTargetGroupTag: null,
  status: null,
  tailscaleStatus: {
    running: false,
    endpointActive: false,
    backendState: '',
    peers: []
  },
  privilege: null,
  stats: emptyStats,
  trafficHistory: Array.from({ length: 40 }, (_, i) => ({
    ts: Date.now() - (40 - i) * 1000,
    proxyDown: 0,
    proxyUp: 0,
    directDown: 0,
    directUp: 0
  })),
  connections: [],
  logs: [],
  logCount: 0,
  egressIp: null,
  egressLoading: false,
  egressError: null,
  lastDirectCountryCode: '',
  testingProfileIds: {},
  appBundles: [],
  bundlesLoading: false,
  syncingBundleIds: {},
  installedApps: [],
  runningProcesses: [],
  appsLoading: false,
  processesLoading: false,
  updateState: null,
  toasts: [],

  setTab: (tab) => set({ activeTab: tab, subPage: null }),
  setToolsDetail: (toolsDetail) => set({ toolsDetail }),
  setUpdateTab: (updateTab) => set({ updateTab }),
  setViewingGroupId: (viewingGroupId) => set({ viewingGroupId }),
  openUpdateCenter: (tab = 'app', isSplit = false) =>
    set((s) => ({
      updateTab: tab,
      toolsDetail: 'updates',
      subPage: isSplit ? s.subPage : 'updates'
    })),
  setSidebarMode: (sidebarMode) => set({ sidebarMode }),
  openTunPrompt: (target = null) => set({ tunPromptOpen: true, tunPromptTarget: target }),
  closeTunPrompt: () => set({ tunPromptOpen: false, tunPromptTarget: null }),
  openGuide: () => set({ guideOpen: true }),
  closeGuide: () => set({ guideOpen: false }),
  openOnboarding: () => set({ onboardingOpen: true }),
  closeOnboarding: () => set({ onboardingOpen: false }),
  cycleSidebarMode: (currentlyCollapsed) =>
    set((s) => {
      if (s.sidebarMode === 'hidden') return { sidebarMode: 'auto' }
      if (s.sidebarMode === 'collapsed' || currentlyCollapsed) return { sidebarMode: 'hidden' }
      return { sidebarMode: 'collapsed' }
    }),
  openSubPage: (page) =>
    set((s) => ({
      subPage: page,
      toolsDetail: page ?? s.toolsDetail
    })),
  goBack: () => set({ subPage: null }),

  toast: (message, tone = 'info') => {
    const id = toastSeq++
    const cleaned = String(message || '').replace(/^Error invoking remote method '[^']+':\s*(Error:\s*)?/i, '').trim()
    set((s) => ({ toasts: [...s.toasts.slice(-3), { id, message: cleaned || message, tone }] }))
    setTimeout(() => {
      set((s) => ({ toasts: s.toasts.filter((t) => t.id !== id) }))
    }, 3200)
  },

  dismissToast: (id) => set((s) => ({ toasts: s.toasts.filter((t) => t.id !== id) })),

  applySnapshot: (snap) => {
    coreDisconnectNotified = false
    coreDisconnected = false
    if (!snapshotGuard.acceptSnapshot(snap)) {
      // If a newer event/coreState advanced statusRevision before the current connection's
      // full snapshot landed (both on cold boot and after reconnect), keep resyncing until synced.
      if (!get().ready || !get().settings || !connectionSnapshotSynced) {
        if (snapshotResyncPromise) {
          snapshotResyncNeedsRetry = true
        } else {
          void scheduleSnapshotResync(get, connectionEpoch)
        }
      }
      return
    }
    connectionSnapshotSynced = true
    const effectiveStatus = snap.status

    const prevCoreSig = lastCommittedCoreSig
    const prevRouteSig = lastCommittedRouteSig
    const nextCoreSig = `${effectiveStatus.state}:${effectiveStatus.connectedSinceMs || 0}`
    const nextRouteSig = `${snap.settings.outboundMode}:${snap.settings.selectedProfileId}:${snap.settings.mixedPort}`

    lastCommittedCoreSig = nextCoreSig
    lastCommittedRouteSig = nextRouteSig

    set({
      ready: true,
      coreDisconnected: false,
      connectionEpoch,
      settings: snap.settings,
      groups: snap.groups || [],
      profiles: snap.profiles || [],
      rules: snap.rules || [],
      routingProfiles: snap.routingProfiles ?? get().routingProfiles,
      policyGroups: snap.policyGroups ?? get().policyGroups,
      runtimeGroups: snap.runtimeGroups ?? (effectiveStatus.state === 'RUNNING' ? get().runtimeGroups : []),
      status: effectiveStatus,
      tailscaleStatus: snap.tailscaleStatus ?? get().tailscaleStatus,
      privilege: snap.privilege
    })

    if (prevCoreSig === null) {
      // First snapshot at startup
      void get().inspectEgressIp({ force: false, delayMs: 0 })
      return
    }

    const coreMoved = prevCoreSig !== nextCoreSig
    const routeMoved = prevRouteSig !== nextRouteSig

    if (coreMoved && (effectiveStatus.state === 'RUNNING' || effectiveStatus.state === 'STOPPED')) {
      coreEpoch += 1
      if (routeMoved) routeEpoch += 1
      void get().inspectEgressIp({
        force: false,
        delayMs: effectiveStatus.state === 'RUNNING' ? 80 : 120
      })
    } else if (routeMoved && effectiveStatus.state !== 'STARTING' && effectiveStatus.state !== 'STOPPING') {
      routeEpoch += 1
      void get().inspectEgressIp({
        force: false,
        delayMs: effectiveStatus.state === 'RUNNING' ? 120 : 0
      })
    }
  },

  bootstrap: async () => {
    if (!eventsBound) {
      eventsBound = true
      window.hacbox.onCoreEvent((ev) => {
        if (ev.method === 'event/stateSync') {
          get().applySnapshot(ev.params as StateSnapshot)
        } else if (ev.method === 'event/systemProxyCheck') {
          set({ systemProxyCheck: ev.params as SystemProxyCheck })
        } else if (ev.method === 'event/tailscaleStatus') {
          const ts = ev.params as TailscaleStatusSnapshot
          if (ts && typeof ts === 'object') {
            set({ tailscaleStatus: { ...ts, peers: ts.peers || [] } })
          }
        } else if (ev.method === 'event/coreState') {
          const st = ev.params as CoreStatus
          if (!snapshotGuard.acceptStatus(st)) {
            return
          }
          const prevState = get().status?.state
          const nextCoreSig = `${st.state}:${st.connectedSinceMs || 0}`
          const coreMoved = lastCommittedCoreSig !== null && lastCommittedCoreSig !== nextCoreSig
          lastCommittedCoreSig = nextCoreSig
          set({
            status: st,
            ...(coreDisconnected ? {} : { coreDisconnected: false, connectionEpoch })
          })
          if (st.state === 'STOPPED') {
            connectionsReqSeq += 1
            set({ stats: emptyStats, connections: [], runtimeGroups: [] })
          }
          if (coreMoved && st.state === 'RUNNING') {
            coreEpoch += 1
            void get().inspectEgressIp({ force: false, delayMs: 80 })
          } else if (coreMoved && st.state === 'STOPPED' && prevState && prevState !== 'STOPPED') {
            coreEpoch += 1
            void get().inspectEgressIp({ force: false, delayMs: 120 })
          }
        } else if (ev.method === 'event/stats') {
          coreDisconnectNotified = false
          const st = ev.params as CoreStatsSnapshot
          set((prev) => ({
            stats: st,
            logCount:
              typeof st.logCount === 'number'
                ? logSubscriberCount > 0
                  ? Math.max(st.logCount, prev.logs.length)
                  : st.logCount
                : prev.logCount,
            trafficHistory: [
              ...prev.trafficHistory.slice(-59),
              {
                ts: Date.now(),
                proxyDown: st.proxyDownRate,
                proxyUp: st.proxyUpRate,
                directDown: st.directDownRate,
                directUp: st.directUpRate
              }
            ]
          }))
        } else if (ev.method === 'event/log') {
          const entry = ev.params as CoreLogEntry
          if (logSubscriberCount <= 0) {
            if (entry && entry.id < 0) {
              set((prev) => ({ logCount: Math.min(MAX_UI_LOGS, prev.logCount + 1) }))
            }
            return
          }
          logStreamReceivedDuringClear = true
          if (activeHydrateTail !== null) {
            activeHydrateTail.push(entry)
          }
          pendingLogQueue.push(entry)
          if (logFlushTimer === null) {
            logFlushTimer = window.setTimeout(() => {
              logFlushTimer = null
              if (logSubscriberCount <= 0 || pendingLogQueue.size === 0) {
                pendingLogQueue.clear()
                return
              }
              const batch = pendingLogQueue.drain()
              set((prev) => {
                const recentWindow = prev.logs.slice(-Math.min(prev.logs.length, 64))
                const seen = new Set(recentWindow.map((item) => `${item.id}:${item.timestampMs}`))
                const fresh: CoreLogEntry[] = []
                for (const item of batch) {
                  const key = `${item.id}:${item.timestampMs}`
                  if (!seen.has(key)) {
                    seen.add(key)
                    fresh.push(item)
                  }
                }
                if (fresh.length === 0) return prev
                const combined = appendCappedLogs(prev.logs, fresh)
                return { logs: combined, logCount: combined.length }
              })
            }, LOG_FLUSH_INTERVAL_MS)
          }
        } else if (ev.method === 'event/coreDisconnected') {
          connectionEpoch += 1
          coreDisconnected = true
          connectionSnapshotSynced = false
          snapshotResyncPromise = null
          snapshotResyncNeedsRetry = false
          snapshotGuard.reset()
          set((prev) => ({
            coreDisconnected: true,
            connectionEpoch,
            status: prev.status
              ? {
                  ...prev.status,
                  activeClashPort: 0,
                  activeNativePort: 0,
                  nativeDashboardReady: false
                }
              : null
          }))
          if (!coreDisconnectNotified) {
            coreDisconnectNotified = true
            const detail = (ev.params as { message?: string } | undefined)?.message
            get().toast(detail ? `Core disconnected: ${detail}` : 'Core disconnected', 'error')
          }
        } else if (ev.method === 'event/coreReconnected') {
          connectionEpoch += 1
          coreDisconnected = false
          connectionSnapshotSynced = false
          snapshotResyncPromise = null
          snapshotResyncNeedsRetry = false
          snapshotGuard.reset()
          coreDisconnectNotified = false
          // Keep coreDisconnected=true in store until the authoritative post-reconnect
          // snapshot/status lands so embedded surfaces never race ahead of main's guard.
          set({ connectionEpoch })
          // Actively hydrate the newly connected daemon's full state even if it stays idle.
          void scheduleSnapshotResync(get, connectionEpoch)
          if (logSubscriberCount > 0) {
            hydrateRecentLogs(set)
          }
        } else if (ev.method === 'event/urlTestResult') {
          const res = ev.params as { profileId: number; latencyMs: number }
          const nodeTag = `node_${res.profileId}`
          set((prev) => {
            const nextTesting = { ...prev.testingProfileIds }
            delete nextTesting[res.profileId]
            let rgChanged = false
            const nextRuntimeGroups = prev.runtimeGroups.map((rg) => {
              const hasMember = rg.all?.includes(nodeTag)
              const hasDelay = rg.delays ? Object.prototype.hasOwnProperty.call(rg.delays, nodeTag) : false
              if (!hasMember && !hasDelay && rg.resolved !== nodeTag) return rg
              rgChanged = true
              const nextDelays = { ...(rg.delays || {}) }
              if (res.latencyMs > 0) {
                nextDelays[nodeTag] = res.latencyMs
              } else {
                delete nextDelays[nodeTag]
              }
              return {
                ...rg,
                delays: nextDelays,
                delayMs: rg.resolved === nodeTag ? (res.latencyMs > 0 ? res.latencyMs : -1) : rg.delayMs
              }
            })
            return {
              testingProfileIds: nextTesting,
              profiles: prev.profiles.map((p) =>
                p.id === res.profileId ? { ...p, latencyMs: res.latencyMs } : p
              ),
              ...(rgChanged ? { runtimeGroups: nextRuntimeGroups } : {})
            }
          })
        }
      })
      window.hacbox.onUpdateStateChange((u) => {
        set({ updateState: u })
      })
    }

    const bootEpoch = connectionEpoch
    try {
      const [meta, snap, updateState] = await Promise.all([
        window.hacbox.getMeta(),
        window.hacbox.rpc<StateSnapshot>('state/get'),
        window.hacbox.updateGetState().catch(() => null)
      ])
      // Desktop metadata & updater state come from Electron Main and remain valid across core reconnects.
      // A restored renderer may have missed a check while hidden. A newer push wins.
      set({ meta, updateState, systemProxyCheck: get().systemProxyCheck ?? meta.systemProxyCheck })
      if (bootEpoch !== connectionEpoch) {
        // Core disconnected/reconnected while bootstrap was in flight; discard stale backend snapshot.
        return
      }
      get().applySnapshot(snap)
      if (bootEpoch === connectionEpoch && (!get().ready || !get().settings)) {
        const active = snapshotResyncPromise || scheduleSnapshotResync(get, bootEpoch)
        await active
      }
    } catch (err) {
      if (bootEpoch !== connectionEpoch) return
      get().toast((err as Error).message || 'Failed to connect core', 'error')
    }
  },

  toggleCore: async () => {
    const st = get().status?.state
    try {
      if (st === 'RUNNING' || st === 'STARTING') {
        const snap = await window.hacbox.rpc<StateSnapshot>('core/stop')
        get().applySnapshot(snap)
      } else {
        const snap = await window.hacbox.rpc<StateSnapshot>('core/start')
        get().applySnapshot(snap)
      }
    } catch (err) {
      get().toast((err as Error).message, 'error')
      try {
        const snap = await window.hacbox.rpc<StateSnapshot>('state/get')
        get().applySnapshot(snap)
      } catch {
        // ignore
      }
    }
  },

  updateSettings: async (patch, reloadIfRunning = false, tailscaleFields) => {
    if (coreDisconnected) return { ok: false, error: 'disconnected' }
    const startEpoch = connectionEpoch
    if (snapshotResyncPromise) {
      await snapshotResyncPromise
    }
    // If an earlier post-reconnect resync failed transiently, actively re-fetch the current
    // connection's authoritative snapshot on the user's next action instead of silently stalling.
    if (!connectionSnapshotSynced && !coreDisconnected && startEpoch === connectionEpoch) {
      await scheduleSnapshotResync(get, startEpoch)
    }
    if (coreDisconnected || !connectionSnapshotSynced || startEpoch !== connectionEpoch) {
      if (!coreDisconnected && startEpoch === connectionEpoch) {
        get().toast('Core state is still syncing, please retry', 'error')
      }
      return { ok: false, error: 'syncing' }
    }
    const current = get().settings
    if (!current) return { ok: false, error: 'missing settings' }
    let nextPatch = patch
    if (patch.tailscale && tailscaleFields && tailscaleFields.length > 0 && current.tailscale) {
      const projected: Record<string, unknown> = { ...current.tailscale }
      const incoming = patch.tailscale as unknown as Record<string, unknown>
      for (const key of tailscaleFields) {
        if (key in incoming) projected[key] = incoming[key]
      }
      nextPatch = { ...patch, tailscale: projected as unknown as TailscaleConfig }
    }
    const merged: AppSettings = { ...current, ...nextPatch }
    set({ settings: merged })
    try {
      if (typeof patch.launchAtLogin === 'boolean') {
        await window.hacbox.setLaunchAtLogin(patch.launchAtLogin)
        if (coreDisconnected || !connectionSnapshotSynced || startEpoch !== connectionEpoch) {
          return { ok: false, error: 'disconnected' }
        }
      }
      const fields = Object.keys(patch).filter((k) => (patch as Record<string, unknown>)[k] !== undefined)
      const payload: Record<string, unknown> = {
        settings: merged,
        fields,
        reloadIfRunning
      }
      if (tailscaleFields && tailscaleFields.length > 0) {
        payload.tailscaleFields = tailscaleFields
      }
      const snap = await window.hacbox.rpc<StateSnapshot>('settings/update', payload)
      if (startEpoch === connectionEpoch) {
        get().applySnapshot(snap)
      }
      return { ok: true }
    } catch (err) {
      const message = (err as Error).message || ''
      const busyMatch = patch.externalController
        ? message.match(/controller_port_busy:(clash|native):(\d+)/i)
        : null
      const hostUnavailableMatch = patch.externalController
        ? message.match(/controller_host_unavailable:(clash|native):([^\s:]+(?::[^\s:]+)*)/i)
        : null
      const busy = Boolean(busyMatch)
      const hostUnavailable = Boolean(hostUnavailableMatch)
      const busyKind = busyMatch
        ? (busyMatch[1].toLowerCase() as 'clash' | 'native')
        : hostUnavailableMatch
          ? (hostUnavailableMatch[1].toLowerCase() as 'clash' | 'native')
          : undefined
      const busyPortNum = busyMatch ? Number(busyMatch[2]) : undefined
      const toastMsg = hostUnavailable
        ? resolveStrings(current.language).controllerHostUnavailable
        : busy
          ? resolveStrings(current.language).controllerBusy
          : message
      get().toast(toastMsg, 'error')
      const snap = await window.hacbox.rpc<StateSnapshot>('state/get').catch(() => null)
      if (snap) get().applySnapshot(snap)
      return { ok: false, busyPort: busy, hostUnavailable, busyKind, busyPortNum, error: message }
    }
  },

  selectProfile: async (profileId) => {
    try {
      const snap = await window.hacbox.rpc<StateSnapshot>('profile/select', { profileId })
      get().applySnapshot(snap)
    } catch (err) {
      get().toast((err as Error).message, 'error')
    }
  },

  activateGroup: async (groupId) => {
    try {
      const res = await window.hacbox.rpc<{
        ok: boolean
        empty?: boolean
        directMode?: boolean
        profile?: ProxyProfile
        state: StateSnapshot
      }>('group/activate', { groupId })
      if (res.state) get().applySnapshot(res.state)
      if (res.empty) {
        const strings = resolveStrings(get().settings?.language || 'ZH_CN')
        get().toast(strings.noNodesYet, 'info')
        return null
      }
      if (!res.ok || !res.profile) return null
      set({ viewingGroupId: groupId })
      return res.profile
    } catch (err) {
      get().toast((err as Error).message, 'error')
      return null
    }
  },

  saveProfile: async (profile) => {
    try {
      const res = await window.hacbox.rpc<{ state: StateSnapshot }>('profile/save', profile)
      get().applySnapshot(res.state)
      const strings = resolveStrings(get().settings?.language || 'ZH_CN')
      get().toast(strings.savedNodeMsg, 'success')
    } catch (err) {
      get().toast((err as Error).message, 'error')
    }
  },

  deleteProfile: async (profileId) => {
    try {
      const snap = await window.hacbox.rpc<StateSnapshot>('profile/delete', { profileId })
      get().applySnapshot(snap)
    } catch (err) {
      get().toast((err as Error).message, 'error')
    }
  },

  importText: async (text, groupId, groupName) => {
    const res = await window.hacbox.rpc<{ count: number; state: StateSnapshot }>('import/text', {
      text,
      groupId: groupId ?? (groupName ? 0 : get().settings?.selectedGroupId ?? 0),
      groupName: groupName || ''
    })
    get().applySnapshot(res.state)
    return res.count
  },

  addSubscription: async (url, name, importMode = 'NODES_ONLY', options) => {
    const res = await window.hacbox.rpc<{ count: number; state: StateSnapshot }>('subscription/add', {
      url,
      name: name || '',
      importMode,
      ...(options?.userAgent !== undefined ? { userAgent: options.userAgent } : {}),
      ...(options?.autoUpdate !== undefined ? { autoUpdate: options.autoUpdate } : {}),
      ...(options?.autoUpdateIntervalHr !== undefined ? { autoUpdateIntervalHr: options.autoUpdateIntervalHr } : {})
    })
    get().applySnapshot(res.state)
    return res.count
  },

  importRawFullConfig: async (name, content, importMode) => {
    const res = await window.hacbox.rpc<{
      count: number
      pgCount: number
      ruleCount: number
      state: StateSnapshot
    }>('subscription/importRaw', { name, content, importMode })
    get().applySnapshot(res.state)
    return { count: res.count || 0, pgCount: res.pgCount || 0, ruleCount: res.ruleCount || 0 }
  },

  refreshSubscription: async (groupId) => {
    const res = await window.hacbox.rpc<{ count: number; state: StateSnapshot }>('subscription/refresh', { groupId })
    get().applySnapshot(res.state)
    return res.count
  },

  saveGroup: async (group) => {
    const snap = await window.hacbox.rpc<StateSnapshot>('group/save', group)
    get().applySnapshot(snap)
  },

  deleteGroup: async (groupId) => {
    const snap = await window.hacbox.rpc<StateSnapshot>('group/delete', { groupId })
    get().applySnapshot(snap)
  },

  refreshAllSubscriptions: async () => {
    const res = await window.hacbox.rpc<{ updatedGroups: number; totalNodes: number; state: StateSnapshot }>(
      'subscription/refreshAll'
    )
    get().applySnapshot(res.state)
    return { updatedGroups: res.updatedGroups, totalNodes: res.totalNodes }
  },

  clearLatencies: async (groupId) => {
    const snap = await window.hacbox.rpc<StateSnapshot>('profiles/clearLatencies', { groupId })
    get().applySnapshot(snap)
  },

  resetProfileTraffic: async () => {
    const strings = resolveStrings(get().settings?.language || 'ZH_CN')
    try {
      const snap = await window.hacbox.rpc<StateSnapshot>('profiles/resetTraffic')
      get().applySnapshot(snap)
      get().toast(strings.trafficResetDone, 'success')
    } catch (err) {
      get().toast((err as Error).message, 'error')
    }
  },

  fetchTrafficStats: async (range) => {
    return window.hacbox.rpc<TrafficStatsResponse>('traffic/stats', { range })
  },

  resetAllTrafficHistory: async () => {
    const strings = resolveStrings(get().settings?.language || 'ZH_CN')
    try {
      await window.hacbox.rpc('traffic/reset', { includeProfiles: true })
      const snap = await window.hacbox.rpc<StateSnapshot>('state/get')
      get().applySnapshot(snap)
      get().toast(strings.trafficClearAllDone, 'success')
    } catch (err) {
      get().toast((err as Error).message, 'error')
    }
  },

  deleteTimedOut: async (groupId) => {
    const res = await window.hacbox.rpc<{ removed: number; state: StateSnapshot }>('profiles/deleteTimedOut', {
      groupId
    })
    get().applySnapshot(res.state)
    return res.removed
  },

  deduplicateProfiles: async (groupId) => {
    if (!Number.isInteger(groupId) || groupId <= 0) {
      throw new Error('Invalid groupId')
    }
    const res = await window.hacbox.rpc<{ removed: number; state: StateSnapshot }>('profiles/deduplicate', {
      groupId
    })
    get().applySnapshot(res.state)
    return res.removed
  },

  exportGroupLinks: async (groupId) => {
    if (!Number.isInteger(groupId) || groupId <= 0) {
      throw new Error('Invalid groupId')
    }
    return window.hacbox.rpc<{ links: string; exported: number; skipped: number }>('profiles/exportLinks', {
      groupId
    })
  },

  refreshTailscaleStatus: async () => {
    const ts = await window.hacbox.rpc<TailscaleStatusSnapshot>('tailscale/status')
    const normalized = { ...ts, peers: ts?.peers || [] }
    set({ tailscaleStatus: normalized })
    return normalized
  },

  setTailscaleExitNode: async (stableId, exitNode) => {
    const res = await window.hacbox.rpc<{ status: TailscaleStatusSnapshot; state: StateSnapshot }>(
      'tailscale/setExitNode',
      { stableId, exitNode }
    )
    if (res.state) get().applySnapshot(res.state)
    if (res.status) set({ tailscaleStatus: { ...res.status, peers: res.status.peers || [] } })
  },

  pingTailscalePeer: async (peerIp, timeoutMs = 8000) => {
    return window.hacbox.rpc<TailscalePingResult>('tailscale/ping', { peerIp, timeoutMs })
  },

  logoutTailscale: async () => {
    const res = await window.hacbox.rpc<{ status: TailscaleStatusSnapshot; state: StateSnapshot }>('tailscale/logout')
    if (res.state) get().applySnapshot(res.state)
    if (res.status) set({ tailscaleStatus: { ...res.status, peers: res.status.peers || [] } })
  },

  testProfiles: async (profileIds) => {
    if (profileIds.length === 0) return
    set((prev) => {
      const next = { ...prev.testingProfileIds }
      for (const id of profileIds) next[id] = true
      return { testingProfileIds: next }
    })
    try {
      await window.hacbox.rpc('urltest/batch', { profileIds })
    } catch (err) {
      get().toast((err as Error).message, 'error')
    } finally {
      set((prev) => {
        const next = { ...prev.testingProfileIds }
        for (const id of profileIds) delete next[id]
        return { testingProfileIds: next }
      })
    }
  },

  saveRule: async (rule) => {
    try {
      const snap = await window.hacbox.rpc<StateSnapshot>('rule/save', rule)
      get().applySnapshot(snap)
    } catch (err) {
      get().toast((err as Error).message, 'error')
      throw err
    }
  },

  deleteRule: async (ruleId) => {
    try {
      const snap = await window.hacbox.rpc<StateSnapshot>('rule/delete', { ruleId })
      get().applySnapshot(snap)
    } catch (err) {
      get().toast((err as Error).message, 'error')
    }
  },

  resetDefaultRules: async (profileId) => {
    if (!profileId || !profileId.trim()) return
    try {
      const snap = await window.hacbox.rpc<StateSnapshot>('rule/resetDefaults', { profileId: profileId.trim() })
      get().applySnapshot(snap)
      get().toast('Default routing rules restored', 'success')
    } catch (err) {
      get().toast((err as Error).message, 'error')
    }
  },

  saveRoutingProfile: async (profile, seedDefaultRules = false) => {
    try {
      const res = await window.hacbox.rpc<{ profile: RoutingProfile; state: StateSnapshot }>('routingProfile/save', {
        profile,
        seedDefaultRules
      })
      get().applySnapshot(res.state)
      return res.profile
    } catch (err) {
      get().toast((err as Error).message, 'error')
      throw err
    }
  },

  duplicateRoutingProfile: async (sourceId, name) => {
    const res = await window.hacbox.rpc<{ profile: RoutingProfile; state: StateSnapshot }>('routingProfile/duplicate', {
      sourceId,
      name
    })
    get().applySnapshot(res.state)
    return res.profile
  },

  deleteRoutingProfile: async (id) => {
    try {
      const snap = await window.hacbox.rpc<StateSnapshot>('routingProfile/delete', { id })
      get().applySnapshot(snap)
    } catch (err) {
      get().toast((err as Error).message, 'error')
    }
  },

  selectRoutingProfile: async (id) => {
    try {
      const snap = await window.hacbox.rpc<StateSnapshot>('routingProfile/select', { id })
      get().applySnapshot(snap)
    } catch (err) {
      get().toast((err as Error).message, 'error')
    }
  },

  updateRuleSets: async () => {
    try {
      const res = await window.hacbox.rpc<{ updated: number }>('ruleset/updateAll')
      get().toast(`Updated ${res.updated} offline .srs rule-sets`, 'success')
      void get().loadRuleSets()
    } catch (err) {
      get().toast((err as Error).message, 'error')
    }
  },

  loadRuleSets: async () => {
    try {
      const res = await window.hacbox.rpc<RuleSetsListResponse>('ruleset/list')
      set({
        ruleSetEntries: res?.entries || [],
        ruleSetCatalog: res?.catalog || []
      })
    } catch {
      // ignore if daemon hasn't been restarted to latest build yet
    }
  },

  saveCustomRuleSet: async (entry) => {
    const saved = await window.hacbox.rpc<RuleSetEntry>('ruleset/save', entry)
    await get().loadRuleSets()
    return saved
  },

  updateSingleRuleSet: async (tag) => {
    const updated = await window.hacbox.rpc<RuleSetEntry>('ruleset/update', { tag })
    await get().loadRuleSets()
    return updated
  },

  deleteCustomRuleSet: async (tag) => {
    await window.hacbox.rpc('ruleset/delete', { tag })
    await get().loadRuleSets()
  },

  setFocusedPolicyGroupTag: (focusedPolicyGroupTag) => set({ focusedPolicyGroupTag }),

  setEgressTargetGroupTag: (tag) => {
    const clean = tag && tag.trim() ? tag.trim() : null
    if (get().egressTargetGroupTag !== clean) {
      set({ egressTargetGroupTag: clean })
      routeEpoch++
      void get().inspectEgressIp({ force: true })
    }
  },

  refreshRuntimeGroups: async () => {
    try {
      const list = await window.hacbox.rpc<OutboundGroupSnapshot[]>('policy/runtimeGroups')
      set({ runtimeGroups: list || [] })
    } catch {
      // ignore on older running core daemon
    }
  },

  savePolicyGroup: async (group) => {
    try {
      const res = await window.hacbox.rpc<{ group: PolicyGroup; state: StateSnapshot }>('policy/save', { group })
      if (res?.state) get().applySnapshot(res.state)
      if (!get().settings?.policyGroupsEnabled) {
        await get().updateSettings({ policyGroupsEnabled: true }, true)
      }
      return true
    } catch (err) {
      get().toast((err as Error).message, 'error')
      return false
    }
  },

  deletePolicyGroup: async (id) => {
    try {
      const snap = await window.hacbox.rpc<StateSnapshot>('policy/delete', { id })
      get().applySnapshot(snap)
    } catch (err) {
      get().toast((err as Error).message, 'error')
    }
  },

  applyPolicyTemplate: async () => {
    try {
      const lang = get().settings?.language || 'ZH_CN'
      const snap = await window.hacbox.rpc<StateSnapshot>('policy/applyTemplate', { language: lang })
      get().applySnapshot(snap)
      return true
    } catch (err) {
      get().toast((err as Error).message, 'error')
      return false
    }
  },

  selectPolicyOutbound: async (groupTag, targetTag, subGroupId) => {
    try {
      const snap = await window.hacbox.rpc<StateSnapshot>('policy/select', {
        groupTag,
        targetTag,
        ...(subGroupId ? { subGroupId } : {})
      })
      get().applySnapshot(snap)
      const snaps = snap.runtimeGroups || []
      const wanted = get().egressTargetGroupTag
      const watchedTag = (wanted && snaps.some((g) => g.tag === wanted) ? wanted : snaps[0]?.tag) || snap.policyGroups?.[0]?.tag
      const watchedSnap = snaps.find((g) => g.tag === watchedTag)
      const affectsWatched =
        Boolean(watchedTag) &&
        (groupTag === watchedTag || watchedSnap?.selected === groupTag || Boolean(watchedSnap?.chain?.includes(groupTag)))
      if (affectsWatched && snap.status?.state === 'RUNNING') {
        void get().inspectEgressIp({ force: true, delayMs: 220 })
      }
    } catch (err) {
      get().toast((err as Error).message, 'error')
    }
  },

  testPolicyGroup: async (groupTag) => {
    if (get().testingGroupTags[groupTag]) return
    // Mark reachable leaf profile IDs as testing so each card stops spinning and reveals its
    // fresh latency the instant its streamed event/urlTestResult arrives.
    const rgByTag = new Map(get().runtimeGroups.map((g) => [g.tag, g]))
    const visited = new Set<string>()
    const leafIds: number[] = []
    const collectLeaves = (tag: string) => {
      if (visited.has(tag)) return
      visited.add(tag)
      const g = rgByTag.get(tag)
      if (!g) return
      for (const m of g.all || []) {
        if (rgByTag.has(m)) {
          collectLeaves(m)
        } else if (m.startsWith('node_')) {
          const pid = Number(m.slice(5))
          if (Number.isFinite(pid) && pid > 0) leafIds.push(pid)
        }
      }
    }
    collectLeaves(groupTag)
    set((s) => {
      const nextTesting = { ...s.testingProfileIds }
      for (const id of leafIds) nextTesting[id] = true
      return {
        testingGroupTags: { ...s.testingGroupTags, [groupTag]: true },
        testingProfileIds: nextTesting
      }
    })
    try {
      const res = await window.hacbox.rpc<{ state?: StateSnapshot }>('policy/testGroup', { groupTag, timeoutMs: 5000 })
      if (res?.state) get().applySnapshot(res.state)
    } catch (err) {
      get().toast((err as Error).message, 'error')
    } finally {
      set((s) => {
        const nextGroups = { ...s.testingGroupTags }
        delete nextGroups[groupTag]
        const nextProfiles = { ...s.testingProfileIds }
        for (const id of leafIds) delete nextProfiles[id]
        return { testingGroupTags: nextGroups, testingProfileIds: nextProfiles }
      })
    }
  },

  refreshConnections: async () => {
    const seq = ++connectionsReqSeq
    try {
      const list = await window.hacbox.rpc<ActiveConnection[]>('connections/list')
      if (seq !== connectionsReqSeq) return
      set({ connections: list || [] })
    } catch {
      // ignore
    }
  },

  clearConnections: () => {
    connectionsReqSeq += 1
    set({ connections: [] })
  },

  closeConnection: async (id) => {
    const seq = connectionsReqSeq
    await window.hacbox.rpc('connections/close', { id })
    if (seq === connectionsReqSeq) {
      void get().refreshConnections()
    }
  },

  closeAllConnections: async () => {
    connectionsReqSeq += 1
    await window.hacbox.rpc('connections/closeAll')
    connectionsReqSeq += 1
    set({ connections: [] })
  },

  subscribeLogs: () => {
    let active = true
    logSubscriberCount += 1
    if (logSubscriberCount === 1) {
      void window.hacbox.rpc('logs/setStream', { enabled: true }).catch(() => undefined)
      hydrateRecentLogs(set)
    }
    return () => {
      if (!active) return
      active = false
      logSubscriberCount = Math.max(0, logSubscriberCount - 1)
      if (logSubscriberCount === 0) {
        logHydrateSeq += 1
        resetPendingLogs()
        void window.hacbox.rpc('logs/setStream', { enabled: false }).catch(() => undefined)
        set({ logs: [] })
      }
    }
  },

  clearLogs: async () => {
    const seq = ++logHydrateSeq
    logStreamReceivedDuringClear = false
    resetPendingLogs()
    set({ logs: [], logCount: 0 })
    try {
      await window.hacbox.rpc('logs/clear')
    } catch (err) {
      if (logSubscriberCount > 0) {
        hydrateRecentLogs(set)
      }
      throw err
    }
    if (logSubscriberCount <= 0) {
      resetPendingLogs()
      set({ logs: [], logCount: 0 })
      return
    }
    if (seq !== logHydrateSeq || logStreamReceivedDuringClear) {
      // A foreground refresh overlapped clear, or live logs arrived while clear was in flight:
      // drop any pre-clear pending flush entries and re-fetch the authoritative post-clear snapshot
      // so stale logs never stick and post-clear logs aren't lost.
      resetPendingLogs()
      hydrateRecentLogs(set)
      return
    }
    set({ logs: [], logCount: 0 })
  },

  inspectEgressIp: async (opts) => {
    const force = Boolean(opts?.force)
    const delayMs = opts?.delayMs ?? 0
    const retryStep = opts?.retryStep ?? 0

    const settings = get().settings
    const status = get().status
    if (!settings) return

    const useProxy = status?.state === 'RUNNING' && settings.outboundMode !== 'DIRECT'
    const snaps = get().runtimeGroups
    const wantedGroup = get().egressTargetGroupTag
    const targetGroupTag =
      useProxy && settings.policyGroupsEnabled
        ? (wantedGroup && snaps.some((g) => g.tag === wantedGroup)
            ? wantedGroup
            : snaps[0]?.tag || get().policyGroups[0]?.tag || '')
        : ''
    const probeHostEpoch = hostEpoch
    const { cacheKey, expectedDirect, resolvedLeafTag } = resolveDesktopEgressRoute(
      settings,
      useProxy,
      snaps,
      get().profiles,
      targetGroupTag,
      probeHostEpoch
    )
    const probeKey = `${useProxy ? 'proxy' : 'direct'}:${settings.outboundMode}:${settings.policyGroupsEnabled ? `pg:${targetGroupTag}:${resolvedLeafTag}` : `node:${useProxy ? settings.selectedProfileId : -1}`}:${settings.mixedPort}:c${coreEpoch}:h${probeHostEpoch}:r${routeEpoch}`

    const existingInfo = get().egressIp
    const existingLoading = get().egressLoading
    const existingError = get().egressError
    const pathFlipped = existingInfo !== null && existingInfo.isDirect !== expectedDirect
    const routeChanged = lastEgressProbeKey !== null && lastEgressProbeKey !== probeKey

    // Never fire non-forced background or off-tab probes; defer until Dashboard is visible
    if (!force && (!appForeground || !dashboardVisible)) {
      pendingEgressResync = true
      if (pathFlipped) {
        set({ egressIp: null, egressLoading: false, egressError: null })
      }
      return
    }

    if (!force) {
      if (existingLoading && probeKey === inFlightProbeKey) return
      if (!existingLoading && probeKey === lastEgressProbeKey && existingInfo !== null && existingError === null) {
        return
      }
    }

    clearEgressTimers()
    const seq = ++egressProbeSeq
    inFlightProbeKey = probeKey
    pendingEgressResync = false
    const clearStaleInfo = pathFlipped || (routeChanged && useProxy)
    const cachedPreview =
      clearStaleInfo && cacheKey ? getFreshEgressCache(cacheKey, Date.now(), expectedDirect) : null
    set({
      egressIp: clearStaleInfo ? cachedPreview : existingInfo,
      egressLoading: true,
      egressError: null
    })

    const runProbe = async () => {
      if (egressProbeSeq !== seq) return
      try {
        const inspectParams = targetGroupTag ? { outboundTag: targetGroupTag } : undefined
        let info: EgressIpInfo
        try {
          info = await window.hacbox.rpc<EgressIpInfo>('egress/inspect', inspectParams)
        } catch (firstErr) {
          // Two-stage failure confirmation (1:1 Android CoreController.kt):
          // transient route-settle failure right after toggle/handoff silently confirms once after 1.2s
          if (!force && retryStep === 0 && egressProbeSeq === seq) {
            await sleepMs(EGRESS_CONFIRM_RETRY_MS)
            if (egressProbeSeq !== seq) return
            info = await window.hacbox.rpc<EgressIpInfo>('egress/inspect', inspectParams)
          } else {
            throw firstErr
          }
        }
        if (egressProbeSeq !== seq) return
        const nowMs = Date.now()
        lastEgressProbeKey = probeKey
        lastEgressSuccessMs = nowMs
        inFlightProbeKey = null
        let nextDirectCountry = get().lastDirectCountryCode
        if (hostEpoch === probeHostEpoch) {
          if (cacheKey && info.isDirect === expectedDirect) {
            putEgressCache(cacheKey, info, nowMs)
          }
          if (info.isDirect) {
            const cc = (info.countryCode || '').trim().toUpperCase()
            if (cc.length === 2) nextDirectCountry = cc
          }
        }
        set({
          egressIp: info,
          egressLoading: false,
          egressError: null,
          lastDirectCountryCode: nextDirectCountry
        })
      } catch (err) {
        if (egressProbeSeq !== seq) return
        inFlightProbeKey = null
        if (clearStaleInfo && cacheKey) {
          egressCache.delete(cacheKey)
        }
        set((s) => ({
          egressIp: clearStaleInfo ? null : s.egressIp,
          egressLoading: false,
          egressError: (err as Error)?.message || 'Inspection failed'
        }))
        // Foreground-only backoff recheck (15s -> 45s) while Dashboard is visible
        const nextDelay = EGRESS_RECHECK_DELAYS_MS[retryStep]
        if (nextDelay && appForeground && dashboardVisible) {
          egressRetryTimer = window.setTimeout(() => {
            egressRetryTimer = null
            if (egressProbeSeq !== seq || !appForeground || !dashboardVisible) return
            void get().inspectEgressIp({ force: false, delayMs: 0, retryStep: retryStep + 1 })
          }, nextDelay)
        }
      }
    }

    if (delayMs > 0) {
      egressDelayTimer = window.setTimeout(() => {
        egressDelayTimer = null
        void runProbe()
      }, delayMs)
    } else {
      await runProbe()
    }
  },

  setAppForeground: (foreground) => {
    const prev = appForeground
    appForeground = foreground
    if (!foreground) {
      if (egressRetryTimer !== null) {
        window.clearTimeout(egressRetryTimer)
        egressRetryTimer = null
      }
      return
    }
    if (!prev && logSubscriberCount > 0) {
      hydrateRecentLogs(set)
    }
    const isStale = lastEgressSuccessMs > 0 && Date.now() - lastEgressSuccessMs >= EGRESS_RESUME_STALE_MS
    if (!prev || isStale) {
      const existingInfo = get().egressIp
      const existingError = get().egressError
      if (!dashboardVisible) {
        if (isStale || existingInfo === null || existingError !== null) {
          pendingEgressResync = true
        }
        return
      }
      const wasPending = pendingEgressResync
      pendingEgressResync = false
      const forceStale = isStale || existingError !== null
      if (wasPending || existingInfo === null || forceStale) {
        void get().inspectEgressIp({ force: forceStale, delayMs: 180 })
      } else {
        void get().inspectEgressIp({ force: false, delayMs: 0 })
      }
    }
  },

  setDashboardVisible: (visible) => {
    const prev = dashboardVisible
    dashboardVisible = visible
    if (!visible) {
      if (egressRetryTimer !== null) {
        window.clearTimeout(egressRetryTimer)
        egressRetryTimer = null
      }
      return
    }
    if (!prev || pendingEgressResync) {
      const wasPending = pendingEgressResync
      pendingEgressResync = false
      const isStale = lastEgressSuccessMs > 0 && Date.now() - lastEgressSuccessMs >= EGRESS_RESUME_STALE_MS
      const existingInfo = get().egressIp
      const existingError = get().egressError
      const forceStale = (wasPending && isStale) || existingError !== null
      if (wasPending || existingInfo === null || forceStale) {
        void get().inspectEgressIp({ force: forceStale, delayMs: 0 })
      } else {
        void get().inspectEgressIp({ force: false, delayMs: 0 })
      }
    }
  },

  onHostNetworkChanged: () => {
    hostEpoch += 1
    egressCache.clear()
    set({ lastDirectCountryCode: '' })
    if (appForeground && dashboardVisible) {
      void get().inspectEgressIp({ force: false, delayMs: 600 })
    } else {
      pendingEgressResync = true
    }
  },

  loadAppBundles: async (refresh = false, opts) => {
    const silent = Boolean(opts?.silent)
    const readSeq = ++appBundlesReadSeq
    const startCommitGen = bundleSyncCommitGen
    set({ bundlesLoading: true })
    try {
      const bundles = await window.hacbox.rpc<AppBundleInfo[]>('apps/bundles', { refresh })
      if (readSeq === appBundlesReadSeq) {
        const merged = (bundles || []).map((b) => {
          const committed = toolSyncCommittedById[b.id]
          if (committed && committed.commitGen > startCommitGen) {
            return {
              ...b,
              syncActive: committed.syncActive,
              syncTarget: committed.syncTarget
            }
          }
          return b
        })
        set((s) => ({
          appBundles:
            merged.length === 0 && s.appBundles.length === 0
              ? s.appBundles
              : merged,
          bundlesLoading: false
        }))
      }
    } catch (err) {
      if (readSeq === appBundlesReadSeq) {
        set({ bundlesLoading: false })
        if (!silent) {
          get().toast((err as Error).message, 'error')
        }
      }
    }
  },

  toggleAppBundle: async (scope, id) => {
    const current = get().settings
    if (!current) return
    if (scope === 'winbridge') {
      const existing = current.winBridgeBundles || []
      const isEnabled = existing.includes(id)
      const next = isEnabled ? existing.filter((x) => x !== id) : [...existing, id]
      await get().updateSettings({ winBridgeBundles: next }, Boolean(current.winBridgeEnabled))
    } else {
      const existing = current.tunAppBundles || []
      const isEnabled = existing.includes(id)
      const next = isEnabled ? existing.filter((x) => x !== id) : [...existing, id]
      await get().updateSettings(
        {
          tunAppBundles: next,
          ...(next.length > 0 && !current.perAppEnabled ? { perAppEnabled: true } : {})
        },
        Boolean(current.tunEnabled)
      )
    }
  },

  syncLocalTool: async (id, name, enable) => {
    const writeSeq = ++toolSyncSeq
    toolSyncWriteSeqById[id] = writeSeq
    set((s) => ({ syncingBundleIds: { ...s.syncingBundleIds, [id]: true } }))
    try {
      const bundles = await window.hacbox.rpc<AppBundleInfo[]>('apps/syncLocalTool', { id, enable })
      const updatedEntry = (bundles || []).find((b) => b.id === id)
      const nextSyncActive = updatedEntry ? Boolean(updatedEntry.syncActive) : enable
      const nextSyncTarget = updatedEntry ? updatedEntry.syncTarget : undefined
      if (toolSyncWriteSeqById[id] === writeSeq) {
        const commitGen = ++bundleSyncCommitGen
        toolSyncCommittedById[id] = {
          commitGen,
          syncActive: nextSyncActive,
          syncTarget: nextSyncTarget
        }
        set((s) => {
          // Merge ONLY this tool's syncActive + syncTarget so concurrent writes for other tools
          // and fresh loadAppBundles install metadata are preserved.
          const nextBundles =
            s.appBundles.length > 0
              ? s.appBundles.map((b) =>
                  b.id === id
                    ? { ...b, syncActive: nextSyncActive, syncTarget: nextSyncTarget }
                    : b
                )
              : bundles || []
          return { appBundles: nextBundles }
        })
      }
      const settings = get().settings
      const strings = resolveStrings(settings?.language || 'ZH_CN')
      get().toast(
        enable ? strings.syncConfigToast(name, settings?.mixedPort || 2080) : strings.syncConfigClearedToast(name),
        'success'
      )
    } catch (err) {
      get().toast((err as Error).message, 'error')
    } finally {
      set((s) => {
        const next = { ...s.syncingBundleIds }
        delete next[id]
        return { syncingBundleIds: next }
      })
    }
  },

  loadInstalledApps: async (opts) => {
    const silent = Boolean(opts?.silent)
    const force = Boolean(opts?.force)
    if (installedAppsInFlight && !force) {
      return installedAppsInFlight
    }
    const seq = ++installedAppsReqSeq
    set({ appsLoading: true })
    const task = (async () => {
      try {
        const apps = await window.hacbox.rpc<InstalledAppInfo[]>('apps/installed', { refresh: force })
        if (seq === installedAppsReqSeq) {
          set((s) => ({
            installedApps:
              (!apps || apps.length === 0) && s.installedApps.length === 0
                ? s.installedApps
                : apps || [],
            appsLoading: false
          }))
        }
      } catch (err) {
        if (seq === installedAppsReqSeq) {
          set({ appsLoading: false })
          if (!silent) {
            get().toast((err as Error).message, 'error')
          }
        }
      } finally {
        if (seq === installedAppsReqSeq) {
          installedAppsInFlight = null
        }
      }
    })()
    installedAppsInFlight = task
    return task
  },

  loadRunningProcesses: async () => {
    const seq = ++runningProcsReqSeq
    set({ processesLoading: true })
    try {
      const procs = await window.hacbox.rpc<RunningProcessInfo[]>('apps/running')
      if (seq === runningProcsReqSeq) {
        set((s) => ({
          runningProcesses:
            (!procs || procs.length === 0) && s.runningProcesses.length === 0
              ? s.runningProcesses
              : procs || [],
          processesLoading: false
        }))
      }
    } catch {
      if (seq === runningProcsReqSeq) {
        set({ processesLoading: false })
      }
    }
  },

  installPrivilege: async () => {
    try {
      await window.hacbox.rpc<PrivilegeStatus>('privilege/install')
      // Reconnect Electron Main to the newly installed Windows Service (or re-spawn macOS setuid core)
      await window.hacbox.reconnectCore()
      const snap = await window.hacbox.rpc<StateSnapshot>('state/get')
      get().applySnapshot(snap)
      const strings = resolveStrings(snap.settings?.language || 'ZH_CN')
      get().toast(strings.privReadyToast, 'success')
      return true
    } catch (err) {
      get().toast((err as Error).message, 'error')
      return false
    }
  },

  uninstallPrivilege: async () => {
    try {
      await window.hacbox.rpc<PrivilegeStatus>('privilege/uninstall')
      await window.hacbox.reconnectCore()
      const snap = await window.hacbox.rpc<StateSnapshot>('state/get')
      get().applySnapshot(snap)
      get().toast('Privileged service removed', 'info')
    } catch (err) {
      get().toast((err as Error).message, 'error')
    }
  },

  checkDesktopUpdate: async () => {
    const st = await window.hacbox.updateCheck()
    set({ updateState: st })
  },

  checkDesktopUpdateSilent: async () => {
    try {
      const st = await window.hacbox.updateCheck({ silent: true })
      set({ updateState: st })
    } catch {
      // Silent startup checks never surface network errors.
    }
  },

  downloadDesktopUpdate: async () => {
    const st = await window.hacbox.updateDownload()
    set({ updateState: st })
  },

  pauseDesktopUpdate: async () => {
    const st = await window.hacbox.updatePause()
    set({ updateState: st })
  },

  cancelDesktopUpdate: async () => {
    const st = await window.hacbox.updateCancel()
    set({ updateState: st })
  },

  installAndRestartDesktopUpdate: async () => {
    try {
      await window.hacbox.updateInstallAndRestart()
    } catch (err) {
      get().toast((err as Error).message, 'error')
    }
  }
}))
