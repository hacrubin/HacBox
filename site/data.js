// Exact 1:1 palettes from desktop/src/renderer/src/theme/palettes.ts & Theme.kt
export const PALETTES = [
  { name: 'Blue', labelZh: '海蓝', primaryLight: '#007AFF', primaryDark: '#2B90FF' },
  { name: 'Purple', labelZh: '紫罗兰', primaryLight: '#CB30E0', primaryDark: '#D65EEB' },
  { name: 'Pink', labelZh: '绯红', primaryLight: '#FF2D55', primaryDark: '#FF4F72' },
  { name: 'Red', labelZh: '赤红', primaryLight: '#FF383C', primaryDark: '#FF5458' },
  { name: 'Orange', labelZh: '琥珀橙', primaryLight: '#EB7C16', primaryDark: '#FF9B3D' },
  { name: 'Yellow', labelZh: '金黄', primaryLight: '#D9A300', primaryDark: '#E5B31A' },
  { name: 'Green', labelZh: '翠绿', primaryLight: '#28B84E', primaryDark: '#30C754' },
  { name: 'Graphite', labelZh: '石墨灰', primaryLight: '#636366', primaryDark: '#B4B4BA' }
]

export const PROTOCOLS = [
  // Proxy
  { name: 'VLESS', cat: 'proxy', zh: '支持 XTLS Vision、REALITY、XHTTP 与 VLESS Encryption', en: 'XTLS Vision, REALITY, XHTTP, and VLESS Encryption' },
  { name: 'VMess', cat: 'proxy', zh: '支持 AEAD、WS Early Data、gRPC 与 XHTTP 传输', en: 'AEAD, WS Early Data, gRPC, and XHTTP transport' },
  { name: 'Shadowsocks', cat: 'proxy', zh: '支持 AEAD / 2022 加密与插件参数配置', en: 'AEAD / 2022 ciphers and SIP003 plugin options' },
  { name: 'Trojan', cat: 'proxy', zh: '标准 TLS / uTLS 与多传输层支持', en: 'TLS / uTLS with multi-transport support' },
  { name: 'Hysteria2', cat: 'proxy', zh: '支持端口跳跃、Salamander 混淆与 Realm 中转', en: 'Port hopping, Salamander obfs, and Realm relay' },
  { name: 'TUIC', cat: 'proxy', zh: 'QUIC 拥塞控制与 UDP 中继，保留 ALPN 协商', en: 'QUIC congestion control, UDP relay, ALPN preservation' },
  { name: 'NaiveProxy', cat: 'proxy', zh: '支持 HTTP/2、HTTP/3 与 UDP-over-TCP 转发', en: 'HTTP/2, HTTP/3, and UDP-over-TCP forwarding' },
  { name: 'AnyTLS', cat: 'proxy', zh: '支持空闲会话检测与会话池参数精细调节', en: 'Idle session checks and connection pool tuning' },
  { name: 'ShadowTLS', cat: 'proxy', zh: '兼容 v1 / v2 / v3 协议版本', en: 'ShadowTLS v1 / v2 / v3 protocol support' },
  { name: 'MASQUE', cat: 'proxy', zh: '基于 HTTP/3 隧道的现代代理协议', en: 'Modern HTTP/3 capsule-based tunnel outbound' },
  { name: 'Mieru', cat: 'proxy', zh: '支持官方多端口配置与前置代理串联', en: 'Multi-port configuration and upstream detouring' },
  { name: 'TrustTunnel', cat: 'proxy', zh: '支持官方二维码、订阅链接与证书指纹校验', en: 'Official QR/subscription import & cert pinning' },
  { name: 'Juicity', cat: 'proxy', zh: '轻量 QUIC 代理协议，双端编辑器完整配置', en: 'Lightweight QUIC proxy with full editor support' },
  { name: 'Hysteria v1', cat: 'proxy', zh: '兼容旧版 Hysteria 服务端与速率参数', en: 'Legacy Hysteria v1 server compatibility' },
  // VPN & Tunnel
  { name: 'WireGuard', cat: 'vpn', zh: '支持 Reserved 字段与 MTU 调节', en: 'High-throughput tunnel with reserved bytes & MTU' },
  { name: 'AmneziaWG', cat: 'vpn', zh: '扩展参数版 WireGuard 隧道协议', en: 'Extended-parameter WireGuard tunnel protocol' },
  { name: 'OpenVPN', cat: 'vpn', zh: '直接导入 .ovpn 配置文件与证书指纹验证', en: 'Direct .ovpn profile import and cert verification' },
  { name: 'OpenConnect', cat: 'vpn', zh: '支持 AnyConnect / ocserv 组认证与 Cookie 接入', en: 'AnyConnect / ocserv group auth and cookie login' },
  { name: 'Tailscale', cat: 'vpn', zh: '内嵌 Tailscale 组网，支持浏览器授权登录、对等测速、出口节点与自建 Headscale', en: 'Embedded Tailscale mesh with browser login, peer ping, Exit Nodes, and custom Headscale' },
  // Legacy & Chain
  { name: 'ShadowsocksR', cat: 'legacy', zh: '兼容经典混淆与协议插件参数', en: 'Classic SSR protocol and obfs compatibility' },
  { name: 'SSH', cat: 'legacy', zh: '支持私钥口令、Host Key 校验与客户端标识', en: 'Private key passphrase & host key verification' },
  { name: 'Snell', cat: 'legacy', zh: '支持 Snell v4 / v6 协议版本', en: 'Snell v4 / v6 outbound protocol support' },
  { name: 'SOCKS / HTTP', cat: 'legacy', zh: '完整支持 SOCKS4 / 4a / 5 与 HTTP 代理', en: 'SOCKS4 / 4a / 5 and HTTP proxy outbounds' },
  { name: '链式代理', nameEn: 'Proxy Chains', cat: 'legacy', zh: '可视化编排多跳入口、中继与出口节点/策略组', en: 'Visual multi-hop entry, relay, and exit builder' },
  { name: '自定义 sing-box', nameEn: 'Custom sing-box', cat: 'legacy', zh: '支持原始 sing-box JSON 节点与全局配置覆写', en: 'Raw sing-box JSON outbounds & global overrides' },
  // Transports & Security
  { name: 'XHTTP (SplitHTTP)', cat: 'transport', zh: '支持独立下行分流与 xmux 连接复用', en: 'Separate download paths and xmux multiplexing' },
  { name: 'WebSocket / gRPC / HTTPUpgrade', cat: 'transport', zh: '支持 WebSocket Early Data、gRPC 与 HTTPUpgrade', en: 'WebSocket Early Data, gRPC, and HTTPUpgrade' },
  { name: 'REALITY & uTLS', cat: 'transport', zh: '支持多种浏览器 TLS 指纹与 REALITY 公钥短 ID', en: 'Browser uTLS fingerprints and REALITY Short IDs' },
  { name: 'ECH & Multiplex', cat: 'transport', zh: '加密客户端问候与 h2mux / smux / yamux 复用', en: 'Encrypted Client Hello & h2mux/smux/yamux mux' }
]

// Public Windows bundle definitions from core-daemon/internal/appbundle/bundles.go.
// The demo uses a fixed inventory. It never scans the visitor’s device.
export const WINBRIDGE_BUNDLES = [
  { id: 'antigravity', name: 'Antigravity', cat: 'ai_ide', hints: ['Antigravity.exe', 'language_server.exe', 'language_server_windows_x64.exe', 'language_server_windows_arm64.exe', 'agy.exe', 'antigravity-cli.exe'] },
  { id: 'cursor', name: 'Cursor', cat: 'ai_ide', hints: ['Cursor.exe', 'cursor-tunnel.exe'] },
  { id: 'vscode', name: 'VS Code', cat: 'ai_ide', hints: ['Code.exe', 'code-tunnel.exe', 'cloudcode_cli.exe'] },
  { id: 'windsurf', name: 'Windsurf', cat: 'ai_ide', hints: ['Windsurf.exe'] },
  { id: 'trae', name: 'Trae', cat: 'ai_ide', hints: ['Trae.exe'] },
  { id: 'codex_claude', name: 'Codex / Claude / Gemini CLI', cat: 'ai_ide', hints: ['codex.exe', 'claude.exe', 'gemini.exe', 'opencode.exe'] },
  { id: 'jetbrains', name: 'JetBrains IDE', cat: 'ai_ide', hints: ['idea64.exe', 'pycharm64.exe', 'goland64.exe', 'webstorm64.exe', 'clion64.exe', 'rider64.exe', 'datagrip64.exe', 'studio64.exe', 'jetbrains-toolbox.exe'] },
  { id: 'git', name: 'Git', cat: 'dev_tools', hints: ['git.exe', 'git-remote-https.exe', 'git-remote-http.exe', 'ssh.exe'], sync: true },
  { id: 'npm_pnpm', name: 'npm / pnpm / yarn', cat: 'dev_tools', hints: ['pnpm.exe', 'bun.exe', 'corepack.exe'], sync: true },
  { id: 'python_uv', name: 'pip / uv', cat: 'dev_tools', hints: ['uv.exe', 'pip.exe', 'pip3.exe'], sync: true },
  { id: 'docker', name: 'Docker Desktop', cat: 'dev_tools', hints: ['Docker Desktop.exe', 'com.docker.backend.exe', 'com.docker.proxy.exe', 'docker.exe'] },
  { id: 'cargo_go', name: 'Cargo / Go', cat: 'dev_tools', hints: ['cargo.exe', 'rustup.exe', 'go.exe'], sync: true },
  { id: 'telegram', name: 'Telegram', cat: 'chat_media', hints: ['Telegram.exe'] },
  { id: 'discord', name: 'Discord', cat: 'chat_media', hints: ['Discord.exe', 'DiscordPTB.exe', 'DiscordCanary.exe'] },
  { id: 'slack', name: 'Slack', cat: 'chat_media', hints: ['slack.exe'] },
  { id: 'notion', name: 'Notion', cat: 'chat_media', hints: ['Notion.exe'] },
  { id: 'chrome', name: 'Google Chrome', cat: 'browser', hints: ['chrome.exe'] },
  { id: 'edge', name: 'Microsoft Edge', cat: 'browser', hints: ['msedge.exe'] },
  { id: 'firefox', name: 'Firefox', cat: 'browser', hints: ['firefox.exe'] },
  { id: 'brave_arc', name: 'Brave / Arc', cat: 'browser', hints: ['brave.exe', 'Arc.exe'] },
  { id: 'steam', name: 'Steam', cat: 'gaming', hints: ['steam.exe', 'steamwebhelper.exe', 'steamservice.exe'] },
  { id: 'epic', name: 'Epic Games', cat: 'gaming', hints: ['EpicGamesLauncher.exe', 'EpicWebHelper.exe'] },
  { id: 'battlenet', name: 'Battle.net', cat: 'gaming', hints: ['Battle.net.exe', 'Agent.exe'] }
]

export const WINBRIDGE_INSTALLED = [
  { id: 'vscode', name: 'Visual Studio Code', path: 'C:\\Apps\\VS Code\\Code.exe' },
  { id: 'chrome', name: 'Google Chrome', path: 'C:\\Program Files\\Google\\Chrome\\Application\\chrome.exe' },
  { id: 'cursor', name: 'Cursor', path: 'C:\\Apps\\Cursor\\Cursor.exe' },
  { id: 'docker', name: 'Docker Desktop', path: 'C:\\Program Files\\Docker\\Docker\\Docker Desktop.exe' },
  { id: 'discord', name: 'Discord', path: 'C:\\Apps\\Discord\\Discord.exe' },
  { id: 'edge', name: 'Microsoft Edge', path: 'C:\\Program Files\\Microsoft\\Edge\\Application\\msedge.exe' },
  { id: 'git', name: 'Git', installDir: 'C:\\Program Files\\Git', path: 'C:\\Program Files\\Git\\bin\\git.exe' },
  { id: 'antigravity', name: 'Antigravity', path: 'C:\\Apps\\Antigravity\\Antigravity.exe' }
]

export const WINBRIDGE_RUNNING = [
  { id: 'cursor', pid: 18420 },
  { id: 'chrome', pid: 9312 },
  { id: 'vscode', pid: 22104 },
  { id: 'edge', pid: 6048 },
  { id: 'discord', pid: 7164 },
  { id: 'docker', pid: 8296 }
]

export const RELEASES = [
  {
    version: 'v0.3.3.1',
    badgeZh: 'Android / Windows / Linux',
    badgeEn: 'Android, Windows & Linux',
    platform: 'all',
    titleZh: 'v0.3.3 修复版：Android 8–12 启动闪退修复与桌面端字体清晰度优化',
    titleEn: 'v0.3.3 Hotfix: Android 8–12 Launch Crash Fix & Sharper Desktop Fonts',
    notesZh: [
      '本版本为 <code>v0.3.3</code> 的常规问题修复版，无新增大功能。如当前使用 <code>v0.3.3</code> 正常、未遇到以下问题，可以跳过更新。',
      '<strong>修复 Android 8–12 冷启动闪退</strong>：隔离底栏高版本着色器依赖，解决 Android 8–12（API 26–32）设备启动即崩溃的问题（#28），并在构建与发版流程补充低版本兼容校验。',
      '<strong>优化桌面端字体清晰度</strong>：Windows 启用原生 ClearType、Linux 启用字形自动微调，改善界面文字偏糊的观感（#27）。'
    ],
    notesEn: [
      'Maintenance hotfix for <code>v0.3.3</code> with no major new features. If <code>v0.3.3</code> is already working smoothly for you without the issues below, you can skip this update.',
      '<strong>Fixed Android 8–12 Cold-Start Crash</strong>: Isolated high-API bottom-dock shader dependencies to resolve startup crashes on Android 8–12 (API 26–32, #28) and added automated low-API compatibility checks to CI and release builds.',
      '<strong>Sharper Desktop Fonts</strong>: Enabled native ClearType on Windows and hinted autohinting on Linux to resolve blurry desktop typography (#27).'
    ]
  },
  {
    version: 'v0.3.3',
    badgeZh: 'Android / Windows / Linux',
    badgeEn: 'Android, Windows & Linux',
    platform: 'all',
    titleZh: '节点模式 Smart 智能节点、连接详情与三端体验及稳定性升级',
    titleEn: 'Smart Node Routing, Rich Connection Details & Cross-Platform Reliability Upgrade',
    notesZh: [
      '<strong>节点模式新增 Smart 智能节点</strong>：按延迟与稳定性自动选路，支持站点粘性、故障快速切换与按订阅独立配置（默认关闭，重启与磁贴开启可复用上次优选加速联网）。',
      '<strong>升级节点定位、IP 质量与连接详情</strong>：新增当前节点快速定位，重构出口 IP 风险展示并适配全部仪表盘风格；活跃连接支持查看完整详情，并新增关闭日志选项。',
      '<strong>完善策略组、分流与 AI 控制（MCP）</strong>：支持策略组排序、隐藏超时节点及复杂分流规则导入，减少常规操作时的不必要重载；MCP 补齐 Smart 管理与带宽测速能力。',
      '<strong>优化 Android 端交互与后台稳定</strong>：分应用代理新增「智能选择应用」，统一通知栏与磁贴标题并提升磁贴启连速度与前台保活；优化底栏/抽屉手感，新增编辑页未保存返回提示。',
      '<strong>修复跨平台订阅、协议与系统兼容问题</strong>：改善订阅 URL 导入超时及 MASQUE / Hysteria 2 等协议稳定性，修复 Windows 安装包图标异常，以及 Linux 端服务升级、DNS 恢复与透明代理问题。'
    ],
    notesEn: [
      '<strong>Smart Node Routing (Nodes Mode)</strong>: Automatically selects proxies by latency and stability with site stickiness, fast failover, and per-subscription settings (off by default; caches last winning nodes for faster cold starts and Quick Settings Tile connections).',
      '<strong>Node Locate, Egress IP Risk &amp; Connection Details</strong>: Added active node locate with highlight, redesigned egress IP risk display across all dashboard styles, full connection detail inspection, and an option to disable core logging.',
      '<strong>Policy Groups, Routing &amp; MCP Upgrades</strong>: Added policy-group reordering, hide timed-out nodes, fuller routing rule imports, and fewer unnecessary core reloads; MCP now supports Smart node configuration and bandwidth testing.',
      '<strong>Android UX &amp; Background Reliability</strong>: Added Smart App Selection in Per-App Proxy, unified notification/tile titles with faster Tile startup and foreground service recovery, refined dock/sheet interactions, and unsaved-changes back confirmation on editor screens.',
      '<strong>Cross-Platform Subscription, Protocol &amp; OS Fixes</strong>: Improved subscription URL import timeouts and MASQUE / Hysteria 2 stability, fixed Windows MSI shortcut icons, and resolved Linux upgrade race, DNS recovery, and transparent proxy issues.'
    ]
  },
  {
    version: 'v0.3.2',
    badgeZh: 'Android / Windows / Linux',
    badgeEn: 'Android, Windows & Linux',
    platform: 'all',
    titleZh: '正式推出 Linux 原生桌面端、修复数据目录迁移及已知问题',
    titleEn: 'Native Linux Desktop Launch, Data Directory Migration Fixes & Stability Improvements',
    notesZh: [
      '<strong>正式推出 Linux 原生桌面端</strong>：同样采用纯 Rust 原生框架 Rune 开发，提供 AppImage、DEB 与便携压缩包，支持系统代理、TUN 与透明代理模式，并完成 Ubuntu（GNOME）与 Fedora（KDE）桌面环境适配。',
      '<strong>修复桌面端自定义数据目录迁移问题</strong>：修复开启系统服务后切换数据目录误报无写入权限的问题，并在涉及 Tailscale 登录状态迁移或冲突时给出更清晰的提示，避免切换失败导致断网。',
      '<strong>其他优化与修复</strong>：修复了一些已知问题，提升整体稳定性。'
    ],
    notesEn: [
      '<strong>Native Linux Desktop Release</strong>: Built natively in Rust with Rune, shipping AppImage, DEB, and portable tar.gz packages with System Proxy, TUN, and transparent proxy support across Ubuntu (GNOME) and Fedora (KDE).',
      '<strong>Fixed Custom Data Directory Migration</strong>: Resolved false write-permission errors when switching data directories with the system service enabled, with clearer guidance for Tailscale state migration and conflicts to prevent network disruption on failure.',
      '<strong>General Fixes</strong>: Fixed several known issues and improved overall stability.'
    ]
  },
  {
    version: 'v0.3.1',
    badgeZh: 'Android / Windows',
    badgeEn: 'Android & Windows',
    platform: 'all',
    titleZh: '云同步兼容性修复、协议连接增强与 Android 流量统计提速',
    titleEn: 'WebDAV Sync Compatibility, Protocol Stability & Faster Android Traffic Stats',
    notesZh: [
      '<strong>修复 WebDAV 云同步问题</strong>：兼容坚果云等服务，不再首次成功、后续失败；日常测速与使用不再误报变更，恢复备份时也会保留本机统计与当前代理模式。',
      '<strong>提升协议与订阅兼容性</strong>：修复 Cloudflare WARP（MASQUE）连接问题，优化复杂订阅与规则集导入，单个异常不再影响其他正常线路。',
      '<strong>优化 Android 端连接稳定与流量统计</strong>：改善切换 Wi-Fi / 5G 及息屏唤醒后的自动恢复，新增「忽略电池优化」设置入口，并修复流量统计切换榜单缓慢的问题。',
      '<strong>优化 Windows 桌面端使用体验</strong>：支持将数据目录放在安装目录内的子文件夹，便携使用更方便。'
    ],
    notesEn: [
      '<strong>WebDAV Cloud Sync Fixes</strong>: Improved compatibility with providers such as Nutstore so repeated uploads succeed reliably; routine speed tests and browsing no longer trigger false change alerts, and restoring backups preserves local stats and your current proxy mode.',
      '<strong>Better Protocol &amp; Subscription Compatibility</strong>: Fixed Cloudflare WARP (MASQUE) connectivity issues and made complex subscriptions and rule sets more resilient so a single broken entry no longer disrupts working lines.',
      '<strong>Android Stability &amp; Faster Traffic Stats</strong>: Improved automatic recovery across Wi-Fi / 5G switches and screen wakeups, added an "Ignore Battery Optimization" setting, and fixed slow tab switching in Traffic Stats.',
      '<strong>Windows Desktop Usability</strong>: Support placing the custom data directory in a dedicated subfolder under the installation directory for easier portable use.'
    ]
  },
  {
    version: 'v0.3.0',
    badgeZh: 'Android / Windows',
    badgeEn: 'Android & Windows',
    platform: 'all',
    titleZh: 'Windows 端 Rune 纯 Rust 重构、AI 助手控制与按模块云同步',
    titleEn: 'Pure-Rust Rune Windows App, AI Assistant Control & Modular Cloud Sync',
    notesZh: [
      '<strong>Windows 端基于 Rune 纯 Rust 原生重构</strong>：告别浏览器内核负担，安装包更小、启动更快、后台内存占用大幅降低；支持从旧版应用内直接升级，自动保留原有配置。',
      '<strong>新增 AI 助手控制（CLI / MCP）</strong>：支持让 Muse、Codex、Claude 等 AI 客户端直接管理代理、切换节点、测速和调整分流规则，手机端也可通过 Tailscale 远程接入；默认关闭，支持只读保护、临时写入授权与一键回滚。',
      '<strong>云同步支持按模块勾选</strong>：WebDAV 同步可自由选择只上传或恢复订阅、策略组、路由、规则集、外观等任意部分，不再整包覆盖，跨设备使用更安心。',
      '<strong>策略组与分流体验完善</strong>：优化不同应用走不同出口的配置与管理体验，订阅刷新后自动保留个人覆写规则和节点选择，策略组测速更快、双端操作更一致。',
      '<strong>Android 端大幅瘦身与流畅度提升</strong>：安装包体积缩小超一半，优化策略组、流量统计、活跃连接和日志审计等页面的打开速度与滑动流畅度。'
    ],
    notesEn: [
      '<strong>Pure-Rust Windows App Built with Rune</strong>: Rewritten natively in Rust on Rune with no browser engine overhead — smaller package, faster startup, and much lower memory usage, with in-place upgrades from v0.2.x that preserve your existing configuration.',
      '<strong>AI Assistant Control (CLI &amp; MCP)</strong>: Let AI clients such as Muse, Codex, and Claude manage proxies, switch nodes, run speed tests, and adjust routing rules (plus remote access via Tailscale on mobile). Off by default with read-only mode, temporary write leases, and 1-click rollback.',
      '<strong>Modular WebDAV Cloud Sync</strong>: Selectively upload or restore subscriptions, policy groups, routing, rule sets, or appearance individually instead of overwriting everything at once.',
      '<strong>Policy Groups &amp; Routing Polish</strong>: Smoother per-app multi-exit setup, preserved custom overrides and node selections across subscription refreshes, faster policy-group latency tests, and unified controls.',
      '<strong>Smaller, Smoother Android App</strong>: Cut APK size by more than half and improved loading and scrolling smoothness across policy groups, traffic stats, active connections, and audit logs.'
    ]
  },
  {
    version: 'v0.2.9.1',
    badgeZh: '双端紧急修复',
    badgeEn: 'Urgent Hotfix',
    platform: 'all',
    titleZh: '紧急修复 Android 后台耗电与 Windows 系统代理异常',
    titleEn: 'Urgent Fix for Android Background Battery Drain & Windows System Proxy',
    notesZh: [
      '<strong>修复 Android 后台异常耗电与发热</strong>：修复后台及息屏运行期间 CPU 持续偏高、触发系统高耗电提醒的问题，恢复低功耗后台保活。',
      '<strong>修复 Windows 系统代理无法开启与误报“已被接管”</strong>：修正默认绕过列表中的本地地址格式，升级或首次开启系统代理均可正常生效。',
      '<strong>修复 Windows 系统代理失败重试误判</strong>：手动开关系统代理或切换端口遇到短暂失败并自动重试时，不再误报为被其他软件接管。'
    ],
    notesEn: [
      '<strong>Fixed Android Background Battery Drain</strong>: Resolved elevated background and screen-off CPU usage that triggered high power consumption warnings, restoring low-power VPN keepalive.',
      '<strong>Fixed Windows System Proxy Enable Failure</strong>: Corrected local address formatting in the Windows proxy bypass list so enabling System Proxy no longer fails or gets stuck showing overridden.',
      '<strong>Fixed Retry Misclassification</strong>: Retrying an explicit System Proxy enable or port switch after a transient error no longer falsely reports an external takeover.'
    ]
  },
  {
    version: 'v0.2.9',
    badgeZh: 'Android / Windows',
    badgeEn: 'Android & Windows',
    platform: 'all',
    titleZh: 'Tailscale 组网、双端内存优化与 Windows 代理恢复加固',
    titleEn: 'Tailscale, memory optimization & Windows proxy recovery',
    notesZh: [
      '<strong>支持 Tailscale 组网（Android / Windows）</strong>：可直接在软件内开启并登录 Tailscale，支持查看在线设备、切换出口节点、测速与退出登录，异地也能直接访问本机服务。',
      '<strong>节点批量导出与智能去重（Android / Windows）</strong>：支持按分组一键批量导出节点链接并提示无法完整导出的节点；支持一键清理重复节点，自动保护策略组正在使用的节点，避免误删。',
      '<strong>双端深度内存与流畅度优化</strong>：Android 端大幅降低后台、冷启动及打开内置面板时的内存占用；Windows 桌面端静默启动更省资源，大订阅列表滑动更流畅，整体运行更轻快。',
      '<strong>更新体验与界面优化</strong>：未连代理也能稳定获取更新提醒，Windows 托盘新增更新提示，Android 节点页菜单收拢为二级下拉菜单。',
      '<strong>修复 Windows 关机与休眠后的代理异常</strong>：开着系统代理直接关机、注销或意外退出后不再残留失效代理，下次开机自动恢复原有网络设置；休眠唤醒后自动恢复代理状态，被其他软件接管时会在首页与托盘提示。'
    ],
    notesEn: [
      '<strong>Tailscale Networking (Android / Windows)</strong>: Sign in and manage Tailscale directly in-app with device status, exit-node switching, peer ping, logout, and remote loopback access.',
      '<strong>Batch Export & Smart Deduplication (Android / Windows)</strong>: Export node links by group with skipped-item feedback and remove duplicate nodes safely while protecting active policy-group selections.',
      '<strong>Cross-Platform Memory & Smoothness</strong>: Major memory reduction across Android cold start, background, and built-in dashboard; lighter Windows silent startup and smoother large-subscription scrolling.',
      '<strong>Updates & UI Polish</strong>: More reliable update notifications even without an active proxy, Windows tray update indicator, and streamlined Android node menu submenus.',
      '<strong>Windows Shutdown & Resume Proxy Fixes</strong>: Prevents stale system proxy leftovers after shutdown, sign-out, or unexpected exits with automatic restoration, and reliably recovers proxy state after sleep/wake.'
    ]
  },
  {
    version: 'v0.2.8',
    badgeZh: '全平台',
    badgeEn: 'All Platforms',
    platform: 'all',
    titleZh: '多套主页样式、多方案路由与分时段流量统计',
    titleEn: 'Dashboard styles, routing profiles & traffic analytics',
    notesZh: [
      '<strong>多套主页样式（默认「地标全景」）</strong>：双端新增「地标全景」「经典卡片」「沉浸聚光」「极简列表」四套主页风格，默认按当前出口地区呈现城市天际线并平滑切换，可在仪表盘右上角一键切换。',
      '<strong>多方案路由与自定义规则集管理</strong>：支持创建与切换多套路由方案并按订阅独立绑定；新增规则集管理页，支持添加、更新与删除自定义规则集；分应用代理的绕过与仅代理列表独立持久化。',
      '<strong>分时段流量统计</strong>：支持按今日 / 7 天 / 30 天查看代理与直连流量趋势，提供按应用、域名、节点的排行榜、统计口径筛选与隐藏小流量功能。',
      '<strong>Shadowsocks 插件与订阅兼容增强</strong>：完整支持 <code>obfs</code>、<code>v2ray-plugin</code>、<code>shadow-tls</code>、<code>gost-plugin</code> 与 <code>restls</code> 插件并支持在节点编辑器中直接配置。',
      '<strong>更新提醒与体验打磨</strong>：新增启动静默检查更新提醒与 Android 主屏快捷开关；优化 Windows 应用内更新体验；Clash API 外部面板展示可读节点名称并准确反映 UDP 能力，策略组测速更贴近真实连接延迟。'
    ],
    notesEn: [
      '<strong>Customizable Home Styles (Landmark Default)</strong>: Four dashboard styles across mobile and desktop — Landmark (regional city skylines with smooth transitions), Classic Cards, Focus Prism, and Minimal List.',
      '<strong>Routing Profiles & Custom Rule Sets</strong>: Create and switch multiple routing profiles with per-subscription binding, manage custom rule sets (add/update/delete), and persist Bypass and Allowlist per-app lists independently.',
      '<strong>Time-Range Traffic Analytics</strong>: View Today / 7 Days / 30 Days proxy and direct traffic trends with App, Domain, and Node rankings, scope filters, and low-traffic hiding.',
      '<strong>Shadowsocks Plugins & Subscription Compatibility</strong>: Full support for <code>obfs</code>, <code>v2ray-plugin</code>, <code>shadow-tls</code>, <code>gost-plugin</code>, and <code>restls</code> directly in the node editor with broader subscription compatibility.',
      '<strong>Updates & Everyday Polish</strong>: Silent startup update alerts (toggleable in Settings), Android home-screen shortcut toggle, smoother Windows in-app updates, readable node names and accurate UDP flags in Clash API panels, and improved policy-group latency testing.'
    ]
  },
  {
    version: 'v0.2.7',
    badgeZh: '全平台',
    badgeEn: 'All Platforms',
    platform: 'all',
    titleZh: '协议扩展、外部控制与轻量模式',
    titleEn: 'New protocols, external control and lightweight mode',
    notesZh: [
      '<strong>更多协议与传输支持</strong>：新增 <strong>VLESS Encryption</strong>、<strong>XHTTP 独立下行与 xmux</strong>、<strong>WebSocket Early Data</strong>、<strong>AmneziaWG</strong>、<strong>OpenConnect</strong> 与 <strong>Hysteria2 Realm</strong> 支持，同时提升订阅刷新与节点测速的可靠性。',
      '<strong>外部控制与内置仪表板</strong>：新增独立的 <strong>Clash API</strong>（支持自定义监听地址、端口、密钥与外部面板网址）与 <strong>sing-box API</strong>，并在「工具」页提供开箱即用的内置 <strong>sing-box 仪表板</strong>，默认关闭、按需开启。',
      '<strong>多 DoH 服务器容灾</strong>：Android、Windows 与 macOS 均支持为节点保留多个 DoH 服务器，主服务器异常或响应偏慢时自动切换备用，不降级为明文 DNS。',
      '<strong>桌面端轻量模式</strong>：支持主窗口隐藏后自动进入「保留托盘」或「仅保留内核」模式，大幅降低后台常驻占用，重新打开软件即可无缝恢复。',
      '<strong>界面与交互打磨</strong>：统一并精简双端界面信息展示与弹窗动效。'
    ],
    notesEn: [
      '<strong>Protocols and transports</strong> now include VLESS Encryption, separate downloads and xmux for XHTTP, WebSocket Early Data, AmneziaWG, OpenConnect and Hysteria2 Realm. Subscription refreshes and latency tests are more reliable.',
      '<strong>External control and dashboard</strong> are off by default. Enable the Clash API or sing-box API independently. The Clash API supports a custom listen address, port, secret and panel URL. The built-in sing-box dashboard is available under Tools.',
      '<strong>DoH failover</strong> on Android, Windows and macOS lets each node keep multiple DoH servers. If the primary is slow or fails, HacBox switches to a backup without falling back to plaintext DNS.',
      '<strong>Desktop lightweight mode</strong> can automatically switch to Keep Tray or Core Only when the main window is hidden, reducing background memory use. Reopen HacBox to restore the window.',
      '<strong>Interface refinements</strong> simplify the layout and make dialog animations more consistent across mobile and desktop.'
    ]
  },
  {
    version: 'v0.2.6.3',
    badgeZh: 'Windows 专项修复',
    badgeEn: 'Windows Hotfix',
    platform: 'win',
    titleZh: 'Windows 服务校验与更新重启',
    titleEn: 'Service Binary SHA-256 Verification & In-App Service Restart',
    notesZh: [
      '<strong>精确识别过期后台服务</strong>：`service-endpoint.json` 新增二进制路径与 SHA-256 校验字段，不再受压缩包时间戳与时区误判影响。',
      '<strong>无痛原地更新切换</strong>：仅当核心或 WinDivert 文件确有变更时发起一次提权服务重启并清理 `.old` 残留，纯界面更新保持零 UAC。',
      '<strong>过期服务引导</strong>：跳过临时子进程自动连接，启动后一键更新服务并自动恢复代理。'
    ],
    notesEn: [
      '<strong>Exact Stale Service Detection</strong>: Records `binaryPath` and `binarySha256` in `service-endpoint.json` instead of relying on ZIP mtime.',
      '<strong>Seamless Service Upgrade</strong>: Runs a single elevated service restart and cleans `.old` files only when core/WinDivert binaries change; UI-only updates stay zero-UAC.',
      '<strong>Smooth Recovery</strong>: Skips temporary stdio auto-connect on stale services and restores proxy immediately after service upgrade.'
    ]
  },
  {
    version: 'v0.2.6.2',
    badgeZh: 'Windows 专项修复',
    badgeEn: 'Windows Hotfix',
    platform: 'win',
    titleZh: 'Windows 待机恢复、DHCP 与托盘修复',
    titleEn: 'Modern Standby Recovery, WinDivert DHCP Bypass & Tray Stability',
    notesZh: [
      '<strong>WinDivert 精确放行</strong>：按地址族精确放行 DHCPv4/DHCPv6、组播与广播流量，修复待机唤醒与 Wi-Fi 漫游断网问题。',
      '<strong>独立会话与原生电源通知</strong>：重构 WinDivert 会话代际隔离与单所有权清理，注册 Windows 原生电源通知并新增 `logs/diagnostic.log`。',
      '<strong>托盘弹窗加固</strong>：修复无节点时托盘右键菜单一闪即逝，优化首开定位、失焦二次确认与渲染失败自动重建。'
    ],
    notesEn: [
      '<strong>WinDivert DHCP & Multicast Bypass</strong>: Explicitly exempts DHCPv4/v6 and multicast/broadcast traffic so Modern Standby and Wi-Fi roaming stay uninterrupted.',
      '<strong>Session Isolation & Power Events</strong>: Generation-isolated WinDivert handles, native `PowerRegisterSuspendResumeNotification`, and rolling `logs/diagnostic.log`.',
      '<strong>Tray Popover Hardening</strong>: Fixes null-profile crashes, first-open flicker, and auto-recovers on renderer failures.'
    ]
  },
  {
    version: 'v0.2.6.1',
    badgeZh: '全平台',
    badgeEn: 'All Platforms',
    platform: 'all',
    titleZh: '缩小安装包，更新文档',
    titleEn: 'Android & Desktop Package Size Optimization',
    notesZh: [
      '<strong>Android APK 瘦身</strong>：移除未使用的图标库与非 `arm64-v8a` 动态库并开启 R8 裁剪，APK 由 65.8 MB 降至 54.2 MB。',
      '<strong>桌面端包体精简</strong>：裁剪冗余语言包与打包依赖，Windows 安装包减少约 8–10 MB、解包占用减少近 40 MB。'
    ],
    notesEn: [
      '<strong>Smaller Android APK</strong>: Removed unused icon assets and non-arm64 binaries with R8 shrinking (65.8 MB → 54.2 MB).',
      '<strong>Smaller Desktop Packages</strong>: Trimmed unused locale packs and improved compression (~8–10 MB smaller installers, ~40 MB smaller unpacked).'
    ]
  },
  {
    version: 'v0.2.6',
    badgeZh: '全平台',
    badgeEn: 'All Platforms',
    platform: 'all',
    titleZh: '六大新协议与 Android 无感切网',
    titleEn: 'Six New Protocols & Android Seamless Network Switching',
    notesZh: [
      '<strong>六大协议扩展</strong>：新增 MASQUE、ShadowsocksR、Mieru、TrustTunnel、Juicity、OpenVPN 全套导入、解析与编辑支持。',
      '<strong>Android 无感切网</strong>：Wi-Fi 与移动网络切换时保持 VPN 在线与连接计时不断，自动适配 IPv6 能力并清理旧 DNS 缓存。'
    ],
    notesEn: [
      '<strong>6 New Protocols</strong>: Added MASQUE, ShadowsocksR, Mieru, TrustTunnel, Juicity, and OpenVPN with full import and editor support.',
      '<strong>Seamless Network Switching</strong>: Keeps Android VPN alive across Wi-Fi / cellular handoffs with adaptive IPv6 and DNS cache flush.'
    ]
  },
  {
    version: 'v0.2.5.1',
    badgeZh: '全平台',
    badgeEn: 'All Platforms',
    platform: 'all',
    titleZh: '订阅自动更新增强与 XHTTP 兼容修复',
    titleEn: 'Subscription Reliability & XHTTP Compatibility',
    notesZh: [
      '<strong>订阅更新保护</strong>：支持自定义定时更新间隔与多 User-Agent 回退，更新无变化时不中断当前连接。',
      '<strong>VMess + XHTTP 兼容</strong>：修复真实服务端握手兼容性及带查询参数的 DoH 解析，加速桌面剪贴板截图扫码。'
    ],
    notesEn: [
      '<strong>Safer Auto-Updates</strong>: Custom update intervals, multi-UA fallback, and zero reconnect disruption when subscriptions are unchanged.',
      '<strong>VMess + XHTTP Fixes</strong>: Improved real-server handshake compatibility, query-parameter DoH parsing, and faster screenshot QR decoding.'
    ]
  },
  {
    version: 'v0.2.5',
    badgeZh: '全平台',
    badgeEn: 'All Platforms',
    platform: 'all',
    titleZh: '双端扫码导入、NaiveProxy 与 XHTTP',
    titleEn: 'Cross-Platform QR Import, NaiveProxy & XHTTP',
    notesZh: [
      '<strong>全场景扫码导入</strong>：Android 支持相机与相册选图；桌面端支持摄像头、图片拖拽与直接粘贴剪贴板截图。',
      '<strong>NaiveProxy & XHTTP</strong>：新增 NaiveProxy（H2/H3/UoT）、XHTTP (SplitHTTP)、SOCKS4/4a，节点编辑器新增 ECH 与多路复用选项。'
    ],
    notesEn: [
      '<strong>Universal QR Import</strong>: Camera and gallery on Android; webcam, drag-and-drop, and clipboard screenshot paste on Desktop.',
      '<strong>NaiveProxy & XHTTP</strong>: Added NaiveProxy (H2/H3/UoT), XHTTP (SplitHTTP), SOCKS4/4a, plus ECH and Multiplex editor controls.'
    ]
  },
  {
    version: 'v0.2.4.1',
    badgeZh: 'Android',
    badgeEn: 'Android',
    platform: 'android',
    titleZh: '移动端切网恢复与内存稳定性修复',
    titleEn: 'Android Wakeup Recovery & Memory Stability',
    notesZh: [
      '改善息屏唤醒或切换网络后的连接恢复，减少需要手动重连的情况；修复无效连接堆积占用内存并支持内网域名解析。'
    ],
    notesEn: [
      'Improved reconnection after wakeup or network switches, prevented stale connection accumulation, and supported local network DNS resolution.'
    ]
  },
  {
    version: 'v0.2.4',
    badgeZh: '全平台',
    badgeEn: 'All Platforms',
    platform: 'all',
    titleZh: '双端内存专项瘦身与架构稳定性加固',
    titleEn: 'Cross-Platform Memory Optimization & Stability',
    notesZh: [
      '<strong>核心内存大幅降低</strong>：移除重复挂载的 `trafficcontrol.Manager`，配置 Android `GOMEMLIMIT=40 MiB` 与桌面 `64 MiB` 软上限，日志改为按需采集与 O(1) 环形缓冲。',
      '<strong>桌面渲染减负</strong>：拆分独立托盘入口包，窗口隐藏到托盘期间跳过高频遥测推送。'
    ],
    notesEn: [
      '<strong>Lean Core Memory</strong>: Removed redundant `trafficcontrol.Manager`, tuned Go GC limits (`40 MiB` Android / `64 MiB` Desktop), and moved logs to on-demand O(1) ring buffers.',
      '<strong>Lighter Desktop Renderer</strong>: Split standalone tray bundle and paused high-frequency telemetry while hidden.'
    ]
  },
  {
    version: 'v0.2.3',
    badgeZh: '首个开源版',
    badgeEn: 'Initial OSS Release',
    platform: 'all',
    titleZh: '策略组、可视化链式代理与 WebDAV 端到端云同步',
    titleEn: 'Policy Groups, Visual Proxy Chains & E2E WebDAV Sync',
    notesZh: [
      '正式以 GPL-3.0 开源发布，内置策略组、可视化链式代理编辑器、高速并发测速、智能分流与可选 AES-256 加密的跨平台 WebDAV 云同步。'
    ],
    notesEn: [
      'Initial GPL-3.0 open-source release featuring Policy Groups, visual Proxy Chain Builder, concurrent latency testing, smart routing, and AES-256 WebDAV sync.'
    ]
  }
]

export const MEMORY_BENCHMARKS = {
  window: {
    yMax: 800,
    ticks: [0, 200, 400, 600, 800],
    hasPeak: true,
    summaryZh: '统一 50 节点与 4 策略组配置下，依次浏览并滚动代理、订阅、工具/规则与设置页：HacBox 交互后常驻 121–135 MB、真实峰值 208–226 MB，显著低于主流桌面客户端的 387–550 MB 常驻与 466–792 MB 峰值。',
    summaryEn: 'After navigating and scrolling Proxies (50 nodes), Profiles, Rules/Tools, and Settings: HacBox settles at 121–135 MB (peak 208–226 MB) vs 387–550 MB settled and 466–792 MB peak on mainstream desktop clients.',
    rows: [
      {
        id: 'hb-policy',
        icon: 'hacbox',
        nameZh: 'HacBox',
        nameEn: 'HacBox',
        tagZh: '策略组模式',
        tagEn: 'Policy Groups',
        stack: 'Pure Rust',
        mb: 121.5,
        peakMb: 207.5,
        detailZh: 'HacBox 策略组模式：逛完所有页面并静置后常驻 121.5 MB；真实交互峰值 207.5 MB（界面 122.2 + 核心 16.7 MB，含透明代理扫描应用时的临时子进程）',
        detailEn: 'HacBox Policy Groups: 121.5 MB settled after full walkthrough; 207.5 MB interactive peak (UI 122.2 + Core 16.7 MB, incl. transient app-scan helpers)',
        tone: 'primary'
      },
      {
        id: 'hb-nodes',
        icon: 'hacbox',
        nameZh: 'HacBox',
        nameEn: 'HacBox',
        tagZh: '节点模式',
        tagEn: 'Nodes Mode',
        stack: 'Pure Rust',
        mb: 135.1,
        peakMb: 226.0,
        detailZh: 'HacBox 节点模式：逛完所有页面并静置后常驻 135.1 MB；真实交互峰值 226.0 MB（界面 134.1 + 核心 18.1 MB，含透明代理扫描应用时的临时子进程）',
        detailEn: 'HacBox Nodes Mode: 135.1 MB settled after full walkthrough; 226.0 MB interactive peak (UI 134.1 + Core 18.1 MB, incl. transient app-scan helpers)',
        tone: 'primary'
      },
      {
        id: 'clash-party',
        icon: './icons/clash-party.png',
        nameZh: 'Clash Party',
        nameEn: 'Clash Party',
        tagZh: 'v2.0.6',
        tagEn: 'v2.0.6',
        stack: 'Electron',
        mb: 387.2,
        peakMb: 466.4,
        detailZh: 'Clash Party v2.0.6：交互后常驻 387.2 MB；峰值 466.4 MB（6 个进程：4 个 Electron 进程 454.4 MB + Mihomo 核心 11.2 MB）',
        detailEn: 'Clash Party v2.0.6: 387.2 MB settled; 466.4 MB peak across 6 procs (4× Electron 454.4 MB + Mihomo core 11.2 MB)',
        tone: 'neutral'
      },
      {
        id: 'flclash',
        icon: './icons/flclash.png',
        nameZh: 'FlClash',
        nameEn: 'FlClash',
        tagZh: 'v0.9.7',
        tagEn: 'v0.9.7',
        stack: 'Flutter',
        mb: 409.5,
        peakMb: 792.3,
        detailZh: 'FlClash v0.9.7：交互后常驻 409.5 MB；实测峰值 792.3 MB（3 个进程：Flutter 界面 771.0 MB + Mihomo 核心 20.5 MB）',
        detailEn: 'FlClash v0.9.7: 409.5 MB settled; 792.3 MB peak across 3 procs (Flutter UI 771.0 MB + Mihomo core 20.5 MB)',
        tone: 'neutral'
      },
      {
        id: 'nyanpasu',
        icon: './icons/nyanpasu.png',
        nameZh: 'Clash Nyanpasu',
        nameEn: 'Clash Nyanpasu',
        tagZh: 'v2.0.1',
        tagEn: 'v2.0.1',
        stack: 'WebView2',
        mb: 549.9,
        peakMb: 565.5,
        detailZh: 'Clash Nyanpasu v2.0.1：打开代理与设置页后常驻 549.9 MB；峰值 565.5 MB（9 个进程：Rust 壳 9.5 MB + 6 个 WebView2 541.8 MB + 核心 13.4 MB）',
        detailEn: 'Clash Nyanpasu v2.0.1: 549.9 MB settled after browsing Proxies & Settings; 565.5 MB peak across 9 procs (Shell 9.5 + 6× WebView2 541.8 + Core 13.4 MB)',
        tone: 'neutral'
      }
    ]
  },
  background: {
    yMax: 65,
    ticks: [0, 20, 40, 60],
    hasPeak: false,
    summaryZh: '关窗进托盘时 HacBox 自动释放 GPU 并保留原生状态以瞬间唤起；开启纯内核轻量化模式可彻底退出界面进程，后台常驻低至 12.8 MB。',
    summaryEn: 'Close-to-tray releases the GPU context for instant reopen; Core-Only lightweight mode exits the UI process completely, idling as low as 12.8 MB.',
    rows: [
      {
        id: 'hb-core-nodes',
        icon: 'hacbox',
        nameZh: 'HacBox',
        nameEn: 'HacBox',
        tagZh: '纯内核 节点',
        tagEn: 'Core Nodes',
        stack: 'Core Only',
        mb: 12.8,
        detailZh: 'HacBox 纯内核轻量化（节点模式）：完全退出 GUI，仅 sing-box 核心 12.8 MB（含控制台宿主 14.2 MB）',
        detailEn: 'HacBox Core-Only (Nodes): GUI exited, sing-box core only at 12.8 MB (14.2 MB incl. host)',
        tone: 'primary'
      },
      {
        id: 'hb-core-policy',
        icon: 'hacbox',
        nameZh: 'HacBox',
        nameEn: 'HacBox',
        tagZh: '纯内核 策略组',
        tagEn: 'Core Groups',
        stack: 'Core Only',
        mb: 13.2,
        detailZh: 'HacBox 纯内核轻量化（策略组模式）：完全退出 GUI，仅 sing-box 核心 13.2 MB（含控制台宿主 14.6 MB）',
        detailEn: 'HacBox Core-Only (Policy Groups): GUI exited, sing-box core only at 13.2 MB (14.6 MB incl. host)',
        tone: 'primary'
      },
      {
        id: 'nyanpasu-tray',
        icon: './icons/nyanpasu.png',
        nameZh: 'Clash Nyanpasu',
        nameEn: 'Clash Nyanpasu',
        tagZh: '关窗托盘',
        tagEn: 'Tray (Cold)',
        stack: 'WebView2 Off',
        mb: 22.8,
        detailZh: 'Clash Nyanpasu 关窗进托盘：默认销毁 WebView2（Rust 壳 9.0 MB + 核心 13.0 MB），重开需重新加载前端',
        detailEn: 'Clash Nyanpasu Tray: destroys WebView2 (Shell 9.0 MB + Core 13.0 MB); cold-reloads UI on reopen',
        tone: 'neutral'
      },
      {
        id: 'hb-tray-policy',
        icon: 'hacbox',
        nameZh: 'HacBox',
        nameEn: 'HacBox',
        tagZh: '托盘 策略组',
        tagEn: 'Tray Groups',
        stack: 'GPU Released',
        mb: 53.8,
        detailZh: 'HacBox 关窗托盘（策略组模式）：自动释放 GPU 上下文（界面 37.8 MB + 核心 15.1 MB），保留原生状态即点即开',
        detailEn: 'HacBox Tray (Policy Groups): GPU released (UI 37.8 MB + Core 15.1 MB), instant native reopen',
        tone: 'primary-soft'
      },
      {
        id: 'hb-tray-nodes',
        icon: 'hacbox',
        nameZh: 'HacBox',
        nameEn: 'HacBox',
        tagZh: '托盘 节点',
        tagEn: 'Tray Nodes',
        stack: 'GPU Released',
        mb: 56.7,
        detailZh: 'HacBox 关窗托盘（节点模式）：自动释放 GPU 上下文（界面 40.4 MB + 核心 15.4 MB），保留原生状态即点即开',
        detailEn: 'HacBox Tray (Nodes): GPU released (UI 40.4 MB + Core 15.4 MB), instant native reopen',
        tone: 'primary-soft'
      }
    ]
  }
}

export const ACKNOWLEDGEMENTS = [
  { name: 'SagerNet/sing-box', url: 'https://github.com/SagerNet/sing-box' },
  { name: 'SagerNet/sing-box-dashboard', url: 'https://github.com/SagerNet/sing-box-dashboard' },
  { name: 'XTLS/Xray-core', url: 'https://github.com/XTLS/Xray-core' },
  { name: 'enfein/mieru', url: 'https://github.com/enfein/mieru' },
  { name: 'MetaCubeX/amneziawg-go', url: 'https://github.com/MetaCubeX/amneziawg-go' },
  { name: 'basil00/WinDivert', url: 'https://github.com/basil00/WinDivert' },
  { name: 'throneproj/Throne', url: 'https://github.com/throneproj/Throne' },
  { name: 'clash-party', url: 'https://github.com/mihomo-party-org/clash-party' },
  { name: 'NekoBoxForAndroid', url: 'https://github.com/MatsuriDayo/NekoBoxForAndroid' },
  { name: 'FlClash', url: 'https://github.com/chen08209/FlClash' },
  { name: 'chrisbanes/haze', url: 'https://github.com/chrisbanes/haze' },
  { name: 'MetaCubeX/restls-client-go', url: 'https://github.com/MetaCubeX/restls-client-go' },
  { name: 'MetaCubeX/metacubexd', url: 'https://github.com/MetaCubeX/metacubexd' }
]
