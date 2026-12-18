export type ProxyProtocol =
  | 'VLESS'
  | 'VMESS'
  | 'SHADOWSOCKS'
  | 'TROJAN'
  | 'HYSTERIA2'
  | 'HYSTERIA'
  | 'TUIC'
  | 'ANYTLS'
  | 'SHADOWTLS'
  | 'SSH'
  | 'SNELL'
  | 'WIREGUARD'
  | 'NAIVE'
  | 'SHADOWSOCKSR'
  | 'JUICITY'
  | 'MIERU'
  | 'TRUSTTUNNEL'
  | 'MASQUE'
  | 'OPENVPN'
  | 'OPENCONNECT'
  | 'SOCKS5'
  | 'HTTP'
  | 'CHAIN'
  | 'CUSTOM'

export interface ProxyConfig {
  protocol: ProxyProtocol
  server: string
  serverPort: number
  uuid?: string
  password?: string
  username?: string
  method?: string
  alterId?: number
  security?: string
  flow?: string
  packetEncoding?: string
  plugin?: string
  pluginOpts?: string
  ssUotVersion?: number
  tcpOnly?: boolean
  transport?: string
  transportHeaders?: Record<string, string[]>
  httpMethod?: string
  transportPath?: string
  transportHost?: string
  grpcServiceName?: string
  xhttpMode?: string
  xhttpExtra?: string
  vlessEncryption?: string
  wsEarlyData?: number
  wsEarlyDataHeader?: string
  wgAmnezia?: Record<string, string>
  realmUrl?: string
  realmId?: string
  realmToken?: string
  realmStun?: string[]
  realmIpVersion?: number
  ocFlavor?: string
  ocPath?: string
  ocAuthGroup?: string
  ocCookie?: string
  ocNoUdp?: boolean
  ocFingerprint?: string
  ocCa?: string
  ocCertificate?: string
  ocKey?: string
  tlsEnabled?: boolean
  sni?: string
  alpn?: string[]
  allowInsecure?: boolean
  tlsCertificate?: string
  utlsFingerprint?: string
  realityEnabled?: boolean
  realityPublicKey?: string
  realityShortId?: string
  echEnabled?: boolean
  echConfig?: string
  echQueryServerName?: string
  muxEnabled?: boolean
  muxProtocol?: string
  muxMaxConnections?: number
  muxMinStreams?: number
  muxMaxStreams?: number
  muxPadding?: boolean
  naiveQuic?: boolean
  naiveUot?: boolean
  naiveInsecureConcurrency?: number
  socksVersion?: string
  upMbps?: number
  downMbps?: number
  obfsType?: string
  obfsPassword?: string
  serverPorts?: string[]
  hopInterval?: string
  idleSessionCheckInterval?: string
  idleSessionTimeout?: string
  minIdleSession?: number
  protocolVersion?: number
  sshPrivateKey?: string
  sshPrivateKeyPassphrase?: string
  sshHostKey?: string[]
  sshClientVersion?: string
  snellUserKey?: string
  snellReuse?: boolean
  snellMode?: string
  congestionControl?: string
  udpRelayMode?: string
  zeroRttHandshake?: boolean
  wgPrivateKey?: string
  wgPeerPublicKey?: string
  wgPreSharedKey?: string
  wgLocalAddresses?: string[]
  wgReserved?: number[]
  wgMtu?: number
  ssrProtocol?: string
  ssrProtocolParam?: string
  ssrObfs?: string
  ssrObfsParam?: string
  juicityPinnedCertSha256?: string
  mieruPortRange?: string
  mieruTransport?: string
  mieruMultiplexing?: string
  mieruHandshakeMode?: string
  mieruTrafficPattern?: string
  mieruMtu?: number
  mieruDialerProtocol?: string
  mieruDialerHost?: string
  mieruDialerPort?: number
  mieruDialerUdpAssociate?: boolean
  mieruDialerUsername?: string
  mieruDialerPassword?: string
  trustTunnelQuic?: boolean
  trustTunnelHealthCheck?: boolean
  masquePrivateKey?: string
  masquePublicKey?: string
  masqueLocalAddresses?: string[]
  masqueUri?: string
  masqueMtu?: number
  ovpnMode?: string
  ovpnNetwork?: string
  ovpnCaCert?: string
  ovpnPeerFingerprints?: string[]
  ovpnClientCert?: string
  ovpnClientKey?: string
  ovpnStaticKey?: string
  ovpnTlsCryptType?: string
  ovpnTlsCryptKey?: string
  ovpnKeyDirection?: string
  ovpnCipher?: string
  ovpnDataCiphers?: string[]
  ovpnAuth?: string
  ovpnLocalAddresses?: string[]
  ovpnMtu?: number
  serverDns?: string
  serverDnsFallbacks?: string[]
  rawSingBoxJson?: string
  detourRef?: string
  chainHops?: string[]
  sourceProvider?: string
  sourceName?: string
}

export interface PolicyGroup {
  id: number
  tag: string
  type: 'selector' | 'urltest' | 'fallback' | string
  selected: string
  memberRefs: string[]
  sourceGroupIds: number[]
  includeAllNodes: boolean
  includeRegex: string
  excludeRegex: string
  url: string
  intervalSec: number
  toleranceMs: number
  idleTimeoutSec: number
  interruptExistConnections: boolean
  hidden: boolean
  orderIndex: number
  originGroupId?: number
}

export interface OutboundGroupSnapshot {
  tag: string
  type: string
  selected: string
  resolved: string
  chain: string[]
  delayMs: number
  selectable: boolean
  all: string[]
  delays?: Record<string, number>
}

export type GroupType = 'MANUAL' | 'SUBSCRIPTION'

export interface ProxyGroup {
  id: number
  name: string
  type: GroupType
  subscriptionUrl?: string
  userAgent?: string
  autoUpdate: boolean
  autoUpdateIntervalHr: number
  lastUpdatedMs: number
  uploadBytes: number
  downloadBytes: number
  totalBytes: number
  expireMs: number
  orderIndex: number
  importMode?: 'NODES_ONLY' | 'FULL_CONFIG' | string
  hostsJson?: string
  routingProfileId?: string
}

export interface ProxyProfile {
  id: number
  groupId: number
  name: string
  protocol: ProxyProtocol
  config: ProxyConfig
  latencyMs: number
  orderIndex: number
  createdAt: number
  txBytes: number
  rxBytes: number
}

export interface RoutingRule {
  id: number
  name: string
  enabled: boolean
  orderIndex: number
  domains: string
  domainSuffixes: string
  domainKeywords: string
  ipCidrs: string
  ruleSets: string
  ports: string
  packages?: string
  network: string
  processNames: string
  processPaths: string
  processPathRegexes: string
  outbound: 'direct' | 'proxy' | 'block' | string
  originGroupId?: number
  profileId?: string
}

export interface RoutingProfile {
  id: string
  name: string
  defaultOutbound: 'proxy' | 'direct' | string
  orderIndex: number
  originGroupId?: number
}

export interface GroupNodeAppend {
  targetGroupTag: string
  memberRefs: string[]
}

export interface OverrideConfig {
  enabled: boolean
  prependRules?: string[]
  appendRules?: string[]
  hosts?: Record<string, string[]>
  directDns?: string
  remoteDns?: string
  appendNodeGroups?: GroupNodeAppend[]
  jsonMergePatch?: string
}

export type PerAppMatchMode = 'dir_prefix' | 'bundle_prefix' | 'exact_path' | 'process_name' | 'regex'

export interface PerAppEntry {
  id: string
  name: string
  execPath: string
  matchMode: PerAppMatchMode
  pattern: string
  iconPath?: string
  enabled: boolean
}

export type OutboundMode = 'RULE' | 'GLOBAL' | 'DIRECT'
export type ThemeMode = 'SYSTEM' | 'LIGHT' | 'DARK'
export type AppLanguage = 'SYSTEM' | 'ZH_CN' | 'ZH_TW' | 'EN'

export interface ControllerEndpoint {
  enabled: boolean
  port: number
  secret: string
}

export interface ExternalControllerSettings extends ControllerEndpoint {
  host?: string
  native: ControllerEndpoint & { dashboard: boolean }
  panelUrl: string
}

export interface AppSettings {
  outboundMode: OutboundMode
  systemProxyEnabled: boolean
  tunEnabled: boolean
  winBridgeEnabled: boolean
  mixedPort: number
  externalController: ExternalControllerSettings
  tailscale?: TailscaleConfig
  allowLan: boolean
  strictRoute: boolean
  ipv6Mode: 'DISABLE' | 'ENABLE' | 'PREFER' | 'ONLY'
  tunMtu: number
  tunStack: 'gvisor' | 'system' | 'mixed'
  sniffEnabled: boolean
  resolveDestination: boolean
  bypassLan: boolean
  bypassLanInCore: boolean
  ruleSetSource: 'JSDELIVR_FIRST' | 'GITHUB_FIRST'
  remoteDns: string
  remoteDnsStrategy: string
  directDns: string
  directDnsStrategy: string
  serverDomainStrategy: string
  enableDnsRouting: boolean
  enableFakeDns: boolean
  perAppEnabled: boolean
  perAppBypassMode: boolean
  perAppEntries: PerAppEntry[]
  perAppBypassEntries?: PerAppEntry[]
  perAppProxyEntries?: PerAppEntry[]
  tunAppBundles: string[]
  tunBypassBundles?: string[]
  tunProxyBundles?: string[]
  winBridgeBundles: string[]
  winBridgeEntries: PerAppEntry[]
  urlTestUrl: string
  urlTestConcurrency: number
  themeMode: ThemeMode
  pureBlackDark: boolean
  seedColorIndex: number
  language: AppLanguage
  selectedProfileId: number
  selectedGroupId: number
  activeRoutingProfileId?: string
  lastProfileByGroup?: Record<string, number>
  proxyGridColumns: number
  proxySortMode: 'DEFAULT' | 'LATENCY_ASC' | 'NAME_ASC'
  policyGroupsEnabled?: boolean
  stripGroupEmojis?: boolean
  overrideJson?: string
  launchAtLogin: boolean
  startMinimized: boolean
  autoLightweight?: boolean
  lightweightMode?: 'TRAY' | 'CORE'
  lightweightDelaySec?: number
  closeToTray: boolean
  autoConnect: boolean
  autoCheckUpdate?: boolean
  dismissedUpdateVersion?: string
  syncProvider: 'NONE' | 'WEBDAV'
  syncFileName: string
  syncEncryptionPassword: string
  syncLastAtMs: number
  syncLastDevice: string
  webdavUrl: string
  webdavUsername: string
  webdavPassword: string
}

export interface TailscaleConfig {
  enabled: boolean
  hostname?: string
  controlUrl?: string
  authKey?: string
  ephemeral?: boolean
  acceptRoutes?: boolean
  exitNode?: string
  exitNodeAllowLanAccess?: boolean
  detourMode?: 'DIRECT' | 'PROXY' | string
}

export interface TailscalePeerStatus {
  stableId: string
  hostName: string
  dnsName: string
  os?: string
  tailscaleIps: string[]
  online: boolean
  exitNode: boolean
  exitNodeOption: boolean
  expired: boolean
  active: boolean
  rxBytes?: number
  txBytes?: number
  lastSeen?: number
  keyExpiry?: number
}

export interface TailscaleStatusSnapshot {
  running: boolean
  endpointActive: boolean
  backendState: string
  authUrl?: string
  networkName?: string
  magicDnsSuffix?: string
  keyAuth?: boolean
  self?: TailscalePeerStatus
  exitNode?: TailscalePeerStatus
  peers: TailscalePeerStatus[]
  error?: string
}

export interface TailscalePingResult {
  latencyMs: number
  isDirect: boolean
  endpoint?: string
  peerRelay?: string
  derpRegionId?: number
  derpRegionCode?: string
  error?: string
}

export interface CloudRemoteMeta {
  exists: boolean
  encrypted: boolean
  updatedAtMs: number
  deviceName: string
  platform: string
  groupCount: number
  profileCount: number
  ruleCount: number
  sizeBytes: number
}

export interface ReleaseAssetInfo {
  assetId: string
  name: string
  size: number
  downloadUrl: string
  sha256: string
}

export interface DesktopReleaseInfo {
  latestTag: string
  latestVersion: string
  singBoxVersion: string
  publishedAt: string
  prerelease: boolean
  releaseNotes: string
  htmlUrl: string
  updateAsset: ReleaseAssetInfo | null
  installerAsset: ReleaseAssetInfo | null
}

export type DesktopUpdatePhase =
  | 'IDLE'
  | 'CHECKING'
  | 'DOWNLOADING'
  | 'PAUSED'
  | 'VERIFYING'
  | 'READY'
  | 'INSTALLING'
  | 'FAILED'

export interface DesktopUpdateState {
  phase: DesktopUpdatePhase
  currentVersion: string
  checkedAtMs: number
  hasUpdate: boolean
  release: DesktopReleaseInfo | null
  downloadedBytes: number
  totalBytes: number
  speedBytesPerSec: number
  viaProxy?: boolean
  sha256Verified?: boolean
  readyFilePath: string
  targetVersion: string
  error: string | null
}

export type CoreState = 'STOPPED' | 'STARTING' | 'RUNNING' | 'STOPPING'

export type WinBridgeState = 'OFF' | 'STANDBY' | 'ACTIVE' | 'WAITING_NETWORK' | 'RECOVERING' | 'FAILED'

export type SystemProxyCheck = 'OFF' | 'CHECKING' | 'ACTIVE' | 'EXTERNAL' | 'FAILED'

export interface CoreStatus {
  state: CoreState
  statusRevision?: number
  serverInstanceId?: string
  activeProfileId: number
  activeProfileName: string
  connectedSinceMs: number
  systemProxyActive: boolean
  systemProxyWaiting?: boolean
  tunActive: boolean
  winBridgeActive: boolean
  winBridgeState?: WinBridgeState
  winBridgeMessage?: string
  mixedPort: number
  activeClashHost?: string
  activeClashPort?: number
  activeNativePort?: number
  nativeDashboardReady?: boolean
  controllerEpoch?: number
  lastError?: string
  coreVersion: string
  singBoxVersion: string
  runningAsService: boolean
  privilegeAvailable: boolean
}

export interface VersionedPayloadMeta {
  revision: number
  instanceId: string
}

export function extractStatusMeta(status: CoreStatus | null | undefined): VersionedPayloadMeta {
  const revision =
    typeof status?.statusRevision === 'number' && status.statusRevision > 0 ? status.statusRevision : 0
  const instanceId = typeof status?.serverInstanceId === 'string' ? status.serverInstanceId : ''
  return { revision, instanceId }
}

export function extractSnapshotMeta(snapshot: StateSnapshot | null | undefined): VersionedPayloadMeta {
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
  return { revision, instanceId }
}

export class SnapshotVersionGuard {
  private lastRevision = 0
  private hasSeenVersioned = false
  private lastInstanceId = ''
  private previousInstanceId = ''
  private retiredInstanceIds = new Set<string>()
  private static readonly MAX_RETIRED_INSTANCES = 32

  private retireInstance(instanceId: string): void {
    if (!instanceId) return
    this.retiredInstanceIds.add(instanceId)
    while (this.retiredInstanceIds.size > SnapshotVersionGuard.MAX_RETIRED_INSTANCES) {
      const oldest = this.retiredInstanceIds.values().next().value
      if (oldest === undefined) break
      this.retiredInstanceIds.delete(oldest)
    }
  }

  public reset(): void {
    // Do NOT permanently retire lastInstanceId across transport reconnects: the same Windows
    // background service may still be alive (including after a transient stdio fallback A -> B -> A).
    // Clear prior connection's retired set and keep only the immediately preceding instance as candidate
    // to retire once a DIFFERENT instanceId proves replacement on this new connection.
    if (this.lastInstanceId) {
      this.previousInstanceId = this.lastInstanceId
    }
    this.retiredInstanceIds.clear()
    this.lastRevision = 0
    this.hasSeenVersioned = false
    this.lastInstanceId = ''
  }

  public accept(meta: VersionedPayloadMeta): boolean {
    const { revision, instanceId } = meta
    // Never accept late snapshots or status events from a confirmed-retired daemon instance.
    if (instanceId && this.retiredInstanceIds.has(instanceId)) {
      return false
    }
    if (instanceId && this.previousInstanceId) {
      if (instanceId !== this.previousInstanceId) {
        this.retireInstance(this.previousInstanceId)
      }
      this.previousInstanceId = ''
    }
    // A brand-new daemon serverInstanceId starts a fresh revision sequence cleanly.
    if (instanceId && this.lastInstanceId && instanceId !== this.lastInstanceId) {
      this.retireInstance(this.lastInstanceId)
      this.lastInstanceId = instanceId
      this.lastRevision = revision
      this.hasSeenVersioned = revision > 0
      return true
    }
    if (instanceId && !this.lastInstanceId) {
      this.lastInstanceId = instanceId
    }
    if (revision <= 0) {
      // Once any versioned status/snapshot has been seen for this daemon session,
      // reject unversioned/omitted-rev payloads (e.g. stale pre-transition bootstrap).
      return !this.hasSeenVersioned
    }
    if (this.hasSeenVersioned && revision < this.lastRevision) {
      return false
    }
    this.hasSeenVersioned = true
    if (revision > this.lastRevision) {
      this.lastRevision = revision
    }
    return true
  }

  public acceptStatus(status: CoreStatus | null | undefined): boolean {
    return this.accept(extractStatusMeta(status))
  }

  public acceptSnapshot(snapshot: StateSnapshot | null | undefined): boolean {
    return this.accept(extractSnapshotMeta(snapshot))
  }
}

export function isStatusRevisionStale(
  incoming: CoreStatus | null | undefined,
  lastAcceptedRevision: number
): boolean {
  if (lastAcceptedRevision <= 0) {
    return false
  }
  const rev = incoming?.statusRevision
  if (typeof rev !== 'number' || rev <= 0) {
    return true
  }
  return rev < lastAcceptedRevision
}

export function resolveWinBridgeRuntimeState(
  status: Pick<CoreStatus, 'state' | 'winBridgeActive' | 'winBridgeState'> | null | undefined,
  settings: Pick<AppSettings, 'winBridgeEnabled' | 'tunEnabled' | 'outboundMode'> | null | undefined
): WinBridgeState {
  const wantBridge = Boolean(
    settings?.winBridgeEnabled &&
      !settings?.tunEnabled &&
      (settings?.outboundMode || '').toUpperCase() !== 'DIRECT'
  )
  if (!wantBridge) return 'OFF'
  const reported = status?.winBridgeState
  if (reported && reported !== 'OFF') {
    if (reported === 'ACTIVE' && !status?.winBridgeActive) {
      return 'FAILED'
    }
    return reported
  }
  if (status?.state !== 'RUNNING') return 'OFF'
  return status.winBridgeActive ? 'ACTIVE' : 'FAILED'
}

export interface CoreStatsSnapshot {
  running: boolean
  uplinkTotal: number
  downlinkTotal: number
  proxyUplinkTotal: number
  proxyDownlinkTotal: number
  directUplinkTotal: number
  directDownlinkTotal: number
  uplinkRate: number
  downlinkRate: number
  proxyUpRate: number
  proxyDownRate: number
  directUpRate: number
  directDownRate: number
  activeConnections: number
  memoryBytes: number
  goroutines: number
  logCount?: number
}

export interface ActiveConnection {
  id: string
  network: string
  source: string
  destination: string
  domain: string
  protocol: string
  outbound: string
  rule: string
  process: string
  processName: string
  startTimeMs: number
  upload: number
  download: number
}

export type TrafficRange = 'day' | 'week' | 'month'

export interface TrafficTimeBucket {
  key: string
  label: string
  proxyBytes: number
  directBytes: number
  totalBytes: number
}

export interface AppTrafficRankItem {
  appId: string
  label: string
  processPath?: string
  proxyUp: number
  proxyDown: number
  directUp: number
  directDown: number
  totalBytes: number
}

export interface DomainTrafficRankItem {
  domain: string
  proxyUp: number
  proxyDown: number
  directUp: number
  directDown: number
  totalBytes: number
}

export interface TrafficStatsResponse {
  range: TrafficRange
  totalBytes: number
  proxyUp: number
  proxyDown: number
  directUp: number
  directDown: number
  buckets: TrafficTimeBucket[]
  apps: AppTrafficRankItem[]
  domains?: DomainTrafficRankItem[]
  nodes?: Record<string, { txBytes: number; rxBytes: number }>
}

export interface RuleSetEntry {
  tag: string
  name: string
  sourceType: 'BUNDLED' | 'CATALOG' | 'REMOTE_URL'
  format: 'binary' | 'source'
  url?: string
  mirrorAware: boolean
  autoUpdateIntervalHr: number
  fileSizeBytes: number
  lastUpdatedMs: number
  lastError?: string
  ready: boolean
}

export interface CatalogRuleSet {
  tag: string
  name: string
  category: string
}

export interface RuleSetsListResponse {
  entries: RuleSetEntry[]
  catalog: CatalogRuleSet[]
}

export interface CoreLogEntry {
  id: number
  timestampMs: number
  level: number
  message: string
}

/**
 * Deterministic total ordering for merged Go LogHub entries (positive monotonic IDs)
 * and Electron main-process `[core]` stderr entries (negative decrementing IDs: -1 older than -2).
 */
export function compareLogEntries(a: CoreLogEntry, b: CoreLogEntry): number {
  if (a.timestampMs !== b.timestampMs) return a.timestampMs - b.timestampMs
  if (a.id < 0 && b.id < 0) return b.id - a.id
  if (a.id >= 0 && b.id >= 0) return a.id - b.id
  return a.id >= 0 ? -1 : 1
}

export interface EgressIpInfo {
  ip: string
  countryCode: string
  country: string
  city: string
  org: string
  asn: string
  ipType: string
  quality: string
  abuserScore?: number
  isProxyOrVpn: boolean
  isDirect: boolean
  source: string
  checkedAtMs: number
}

export interface InstalledAppInfo {
  id: string
  name: string
  execPath: string
  installDir: string
  bundleId?: string
  iconData?: string
  platform: string
}

export interface RunningProcessInfo {
  pid: number
  name: string
  execPath: string
  dir: string
  iconData?: string
}

export type AppBundleCategory = 'ai_ide' | 'dev_tools' | 'chat_media' | 'browser' | 'gaming'

export interface AppBundleInfo {
  id: string
  name: string
  category: AppBundleCategory
  installed: boolean
  enabled: boolean
  processHints: string[]
  detectedPaths: string[]
  iconData?: string
  supportsSync: boolean
  syncActive: boolean
  syncTarget?: string
}

export interface PrivilegeStatus {
  platform: string
  isElevated: boolean
  serviceInstalled: boolean
  serviceRunning: boolean
  macSetuidGranted: boolean
  tunReady: boolean
  winBridgeAvailable: boolean
  coreExecutablePath: string
  message?: string
}

export interface StateSnapshot {
  snapshotRevision?: number
  serverInstanceId?: string
  settings: AppSettings
  groups: ProxyGroup[]
  profiles: ProxyProfile[]
  rules: RoutingRule[]
  routingProfiles?: RoutingProfile[]
  effectiveSysProxyBypass?: string[]
  policyGroups?: PolicyGroup[]
  runtimeGroups?: OutboundGroupSnapshot[]
  status: CoreStatus
  tailscaleStatus?: TailscaleStatusSnapshot
  privilege: PrivilegeStatus
  timestamp: number
}

export interface DesktopMeta {
  systemProxyCheck?: SystemProxyCheck
  appVersion: string
  platform: NodeJS.Platform
  arch: string
  dataDir: string
  isDev: boolean
}
