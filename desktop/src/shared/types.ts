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
  transport?: string
  transportPath?: string
  transportHost?: string
  grpcServiceName?: string
  xhttpMode?: string
  xhttpExtra?: string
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
  rawSingBoxJson?: string
  detourRef?: string
  chainHops?: string[]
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

export interface AppSettings {
  outboundMode: OutboundMode
  systemProxyEnabled: boolean
  tunEnabled: boolean
  winBridgeEnabled: boolean
  mixedPort: number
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
  tunAppBundles: string[]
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
  lastProfileByGroup?: Record<string, number>
  proxyGridColumns: number
  proxySortMode: 'DEFAULT' | 'LATENCY_ASC' | 'NAME_ASC'
  policyGroupsEnabled?: boolean
  stripGroupEmojis?: boolean
  overrideJson?: string
  launchAtLogin: boolean
  startMinimized: boolean
  closeToTray: boolean
  autoConnect: boolean
  syncProvider: 'NONE' | 'WEBDAV'
  syncFileName: string
  syncEncryptionPassword: string
  syncLastAtMs: number
  syncLastDevice: string
  webdavUrl: string
  webdavUsername: string
  webdavPassword: string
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

export interface CoreStatus {
  state: CoreState
  activeProfileId: number
  activeProfileName: string
  connectedSinceMs: number
  systemProxyActive: boolean
  tunActive: boolean
  winBridgeActive: boolean
  mixedPort: number
  lastError?: string
  coreVersion: string
  singBoxVersion: string
  runningAsService: boolean
  privilegeAvailable: boolean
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
  settings: AppSettings
  groups: ProxyGroup[]
  profiles: ProxyProfile[]
  rules: RoutingRule[]
  policyGroups?: PolicyGroup[]
  runtimeGroups?: OutboundGroupSnapshot[]
  status: CoreStatus
  privilege: PrivilegeStatus
  timestamp: number
}

export interface DesktopMeta {
  appVersion: string
  platform: NodeJS.Platform
  arch: string
  dataDir: string
  isDev: boolean
}
