// Standalone GitBook Documentation Content (ZH / EN)
// Uses real Rune desktop screenshots (auto-switching light/dark) and verified CLI/MCP commands.

export const DOC_GROUPS = [
  { id: 'start', titleZh: '入门', titleEn: 'Getting Started' },
  { id: 'core', titleZh: '代理与分流', titleEn: 'Proxy & Routing' },
  { id: 'connect', titleZh: '互联与效率', titleEn: 'Connect & Sync' }
]

export const DOC_PAGES = [
  {
    id: 'quickstart',
    group: 'start',
    navZh: '快速上手',
    navEn: 'Quick Start',
    titleZh: '快速上手与安装',
    titleEn: 'Quick Start & Install',
    leadZh: 'HacBox 基于 sing-box 核心构建，提供 Windows / Linux 纯 Rust 原生桌面客户端与 Android 客户端。本页带你完成安装与首次连接。',
    leadEn: 'HacBox pairs the sing-box core with a pure-Rust desktop app (Windows / Linux) and Android app. Follow this guide to install and connect in minutes.',
    sections: [
      {
        id: 'install',
        headingZh: '下载与安装',
        headingEn: 'Download & Install',
        blocks: [
          {
            type: 'table',
            headZh: ['平台', '推荐格式', '说明'],
            headEn: ['Platform', 'Package', 'Notes'],
            rowsZh: [
              ['Windows 10 / 11 (x64)', '<span class="nowrap"><code>.msi</code> / <code>.zip</code></span>', 'MSI 安装版（自动创建快捷方式并将 <code>hacbox-cli</code> 加入 PATH）或便携 ZIP；首次开启透明代理或 TUN 时按需安装后台服务'],
              ['Linux (x64)', '<span class="nowrap"><code>.AppImage</code> / <code>.deb</code> / <code>.tar.gz</code></span>', 'AppImage 赋予可执行权限即可直接运行；DEB 自动将 <code>hacbox-cli</code> 加入 PATH'],
              ['Android 8.0+ (arm64-v8a)', '<code>HacBox-v*-arm64-v8a.apk</code>', '支持 VPN (TUN)、分应用代理、快捷磁贴与远程 MCP']
            ],
            rowsEn: [
              ['Windows 10 / 11 (x64)', '<span class="nowrap"><code>.msi</code> / <code>.zip</code></span>', 'MSI installer (shortcuts + <code>hacbox-cli</code> in PATH) or portable ZIP; installs elevated core service only when App Bridge or TUN is enabled'],
              ['Linux (x64)', '<span class="nowrap"><code>.AppImage</code> / <code>.deb</code> / <code>.tar.gz</code></span>', 'Run AppImage directly after chmod +x; DEB adds <code>hacbox-cli</code> to PATH'],
              ['Android 8.0+ (arm64-v8a)', '<code>HacBox-v*-arm64-v8a.apk</code>', 'Supports VPN (TUN), per-app proxy, Quick Settings tile, and Remote MCP']
            ]
          },
          {
            type: 'code',
            code: `# Linux AppImage 直接运行\nchmod +x HacBox-*-linux-x64.AppImage\n./HacBox-*-linux-x64.AppImage`
          }
        ]
      },
      {
        id: 'first-import',
        headingZh: '导入订阅与首次连接',
        headingEn: 'Import Subscriptions & Connect',
        blocks: [
          {
            type: 'ol',
            itemsZh: [
              '打开 <strong>订阅配置</strong> 页点击右上角添加按钮，支持粘贴订阅链接、单条/批量节点分享链接、Clash / Mihomo YAML、sing-box JSON、OpenVPN <code>.ovpn</code> 以及扫码导入（桌面端支持拖拽图片或直接粘贴剪贴板截图）。',
              '导入 Clash 订阅时可按需选择 <strong>仅导入节点</strong>（沿用你自己的节点/规则体系）或 <strong>完整配置导入</strong>（保留机场原策略组、分流规则与静态 Hosts）。',
              '进入 <strong>代理节点</strong> 页一键并发测速，选中低延迟节点后切回 <strong>仪表盘</strong> 点击连接，并按需开启 <strong>系统代理</strong> 或 <strong>透明代理</strong>。'
            ],
            itemsEn: [
              'Open <strong>Profiles</strong> to import subscription URLs, share links, Clash / Mihomo YAML, sing-box JSON, OpenVPN <code>.ovpn</code>, or QR codes (desktop supports drag-and-drop and clipboard screenshot paste).',
              'For Clash YAML subscriptions, pick <strong>Nodes Only</strong> or <strong>Full Config</strong> (preserving original policy groups, rules, and hosts).',
              'Run concurrent latency tests in <strong>Proxies</strong>, select a node, and connect from the <strong>Dashboard</strong> with System Proxy or App Bridge.'
            ]
          },
          {
            type: 'shot-pair',
            desktop: {
              shot: 'proxies',
              captionZh: '桌面端代理节点页：多列自适应网格与实时并发测速',
              captionEn: 'Desktop Proxies view with multi-column grid and concurrent latency tests'
            },
            android: {
              shot: 'android-proxies',
              captionZh: 'Android 代理节点页：双列卡片网格与实时延迟测速',
              captionEn: 'Android Proxies view with 2-column grid and live latency tests'
            }
          }
        ]
      }
    ]
  },
  {
    id: 'interface',
    group: 'start',
    navZh: '主页与主题',
    navEn: 'Styles & Themes',
    titleZh: '四种主页风格与界面设计',
    titleEn: 'Dashboard Styles & Design',
    leadZh: 'HacBox 桌面端与 Android 共享同一套 Prism 设计语言，提供四种可随时切换的主页风格、三种主题模式与八套强调色。',
    leadEn: 'Desktop and Android share the Prism design language with four dashboard styles, three theme modes, and eight accent palettes.',
    sections: [
      {
        id: 'four-styles',
        headingZh: '四种主页风格实景对比',
        headingEn: 'Four Dashboard Styles',
        blocks: [
          {
            type: 'p',
            zh: '点击仪表盘右上角的样式图标即可即时切换，无需重启。支持直接切换对比桌面端与 Android 真机实拍（并随本页浅色 / 深色主题自动同步）：',
            en: 'Click the layout icon in the top-right corner of the Dashboard to switch instantaneously. Compare live Desktop and Android screenshots below (automatically synced with your Light / Dark theme):'
          },
          {
            type: 'shot-grid',
            items: [
              { shot: 'landmark', captionZh: '地标全景（默认）：按出口地区展示城市天际线', captionEn: 'Landmark (Default): regional city skylines' },
              { shot: 'classic', captionZh: '经典卡片：均衡展示状态、速率与接管开关', captionEn: 'Classic Cards: balanced bento telemetry' },
              { shot: 'focus', captionZh: '沉浸聚光：视觉收敛到中心连接状态', captionEn: 'Focus: minimal centered status' },
              { shot: 'compact', captionZh: '极简列表：紧凑高效，适合小窗口常驻', captionEn: 'Compact: dense row-first efficiency' }
            ],
            androidItems: [
              { shot: 'android-landmark', captionZh: '地标全景（Android）', captionEn: 'Landmark (Android)' },
              { shot: 'android-classic', captionZh: '经典卡片（Android）', captionEn: 'Classic (Android)' },
              { shot: 'android-focus', captionZh: '沉浸聚光（Android）', captionEn: 'Focus (Android)' },
              { shot: 'android-compact', captionZh: '极简列表（Android）', captionEn: 'Compact (Android)' }
            ]
          }
        ]
      },
      {
        id: 'themes-layout',
        headingZh: '主题配色与跨端布局',
        headingEn: 'Themes & Cross-Platform Layout',
        blocks: [
          {
            type: 'ul',
            itemsZh: [
              '<strong>浅色 / 深色 / OLED 纯黑</strong>：可在 <code>设置 → 外观</code> 自由切换或跟随系统，内置 8 套强调色（Android 12+ 支持壁纸动态取色）。',
              '<strong>桌面端 4+1 侧栏与工具分屏</strong>：主导航收拢为 仪表盘 / 代理节点 / 订阅配置 / 工具，进入工具页后自动展开左右分屏，无需反复跳转。',
              '<strong>移动端悬浮毛玻璃底栏</strong>：单手即可快速切换主要页面，仪表盘支持直接下拉刷新与快捷磁贴控制。'
            ],
            itemsEn: [
              '<strong>Light / Dark / OLED</strong>: Switch in <code>Settings → Appearance</code> or follow system, paired with 8 accent palettes (plus Material You dynamic color on Android 12+).',
              '<strong>Desktop Split-Pane Tools</strong>: Clean 4-item navigation with a responsive split workspace inside Tools.',
              '<strong>Android Frosted Dock</strong>: One-handed navigation with Quick Settings tile and home-screen shortcut support.'
            ]
          }
        ]
      }
    ]
  },
  {
    id: 'policy-groups',
    group: 'core',
    navZh: '策略组与多出口',
    navEn: 'Policy Groups',
    titleZh: '策略组与多应用分流',
    titleEn: 'Policy Groups & Per-App Exits',
    leadZh: '想让日常浏览走香港、AI 工具走美国、国内软件直连？切换到策略组模式即可同时维护多个出口，并按应用或域名精准路由。',
    leadEn: 'Route everyday browsing through Hong Kong, AI apps through the US, and domestic apps direct by enabling Policy Group Mode.',
    sections: [
      {
        id: 'modes-diff',
        headingZh: '节点模式 vs 策略组模式',
        headingEn: 'Nodes Mode vs Policy Group Mode',
        blocks: [
          {
            type: 'table',
            headZh: ['模式', '代理出口数', '适用场景'],
            headEn: ['Mode', 'Active Exits', 'Best For'],
            rowsZh: [
              ['<strong>节点模式</strong>', '单一出口（当前选中的 1 个节点）', '极简日常，所有走代理的流量统一经同一节点转发'],
              ['<strong>策略组模式</strong>', '同时多个出口（可并存多个策略组）', '按应用、域名或地区同时走不同代理出口，支持自动测速优选与故障转移']
            ],
            rowsEn: [
              ['<strong>Nodes Mode</strong>', 'Single exit (1 selected node)', 'Simple everyday use forwarding all proxied traffic through one node'],
              ['<strong>Policy Group Mode</strong>', 'Multiple simultaneous exits', 'Per-app / per-domain multi-region routing with URLTest and Fallback']
            ]
          },
          {
            type: 'shot-pair',
            desktop: {
              shot: 'policy',
              captionZh: '桌面端策略组：主选择、自动优选与 AI 服务独立并存',
              captionEn: 'Desktop Policy Groups: Primary Select, Auto URLTest, and AI Services'
            },
            android: {
              shot: 'android-policy',
              captionZh: 'Android 策略组：展开即见各节点并发测速延迟与一键切换',
              captionEn: 'Android Policy Groups with live per-node latencies'
            }
          }
        ]
      },
      {
        id: 'per-app-exits',
        headingZh: '实操：让不同应用走不同出口',
        headingEn: 'How to Route Different Apps to Different Exits',
        blocks: [
          {
            type: 'ol',
            itemsZh: [
              '<strong>开启策略组模式</strong>：桌面端进入 <code>设置 → 系统集成 → 代理模式</code> 选 <strong>策略组</strong>；Android 进入 <code>设置 → 入站设置 → 代理模式</code> 选 <strong>策略组模式</strong>。',
              '<strong>新建专用出口策略组</strong>：进入「代理节点」页点击新建策略组（例如创建 <code>AI 服务</code>、<code>日本出口</code>），可选手动选择（Selector）、自动优选（URLTest）或故障转移（Fallback），支持按订阅来源或名称正则动态筛选节点。',
              '<strong>为应用绑定分流规则</strong>：确认仪表盘出站模式为 <strong>规则</strong>。进入 <code>工具 → 路由</code> 新建规则：在「应用 / 进程」中勾选目标程序（Windows 支持已安装应用、运行中进程或路径正则），将目标出站选为刚建的策略组，并把这条规则拖动到更宽泛的规则上方。',
              '<strong>快捷批量绑定</strong>：也可直接在「编辑策略组 → 绑定路由规则」中一次勾选多条已有规则归属到该组。',
              '<strong>确认流量接管</strong>：Windows 开启 <strong>透明代理</strong>（确保目标应用已勾选）或 <strong>TUN 模式</strong>；Android 保持默认 VPN 且不要在分应用代理中绕过该应用。'
            ],
            itemsEn: [
              '<strong>Enable Policy Group Mode</strong>: Desktop <code>Settings → System Integration → Proxy Mode</code> → <strong>Policy Groups</strong>; Android <code>Settings → Inbound → Proxy Mode</code>.',
              '<strong>Create Dedicated Groups</strong>: Open Proxies and create groups (e.g., <code>AI Services</code>, <code>JP Exit</code>) using Selector, URLTest, or Fallback with optional source-group or regex filters.',
              '<strong>Bind App Rules</strong>: Ensure Dashboard outbound mode is <strong>Rule</strong>. Open <code>Tools → Routing</code>, add a rule matching target apps/processes, set Outbound to your group, and place it above broader rules.',
              '<strong>Batch Binding</strong>: Alternatively open <strong>Edit Group → Bind Routing Rules</strong> to assign multiple existing rules at once.',
              '<strong>Verify Capture</strong>: Enable <strong>App Bridge</strong> (with those apps checked) or <strong>TUN</strong> on Windows; keep VPN active without bypassing those apps on Android.'
            ]
          },
          {
            type: 'note',
            zh: '<strong>小技巧</strong>：在策略组模式下，点击首页仪表盘顶部的策略组名称即可快速切换查看不同策略组的真实出口 IP 与城市地标；编辑每个订阅时，还可以为它绑定一套独立的「路由方案」。',
            en: '<strong>Tip</strong>: Click the primary group title on the Dashboard to inspect each policy group’s live exit IP and skyline. Each subscription can also bind its own independent Routing Profile.'
          }
        ]
      }
    ]
  },
  {
    id: 'routing-overrides',
    group: 'core',
    navZh: '路由与配置覆写',
    navEn: 'Routing & Overrides',
    titleZh: '路由方案、规则集与配置覆写',
    titleEn: 'Routing Profiles, Rule Sets & Overrides',
    leadZh: '支持多套路由方案按订阅绑定、在线更新自定义规则集，并通过全局配置覆写在每次订阅刷新后自动保留个人修改。',
    leadEn: 'Bind multiple routing profiles per subscription, manage custom rule sets, and keep personal rules across refreshes with Global Overrides.',
    sections: [
      {
        id: 'routing-profiles',
        headingZh: '多方案路由与自定义规则集',
        headingEn: 'Routing Profiles & Custom Rule Sets',
        blocks: [
          {
            type: 'p',
            zh: '在 <code>工具 → 路由</code> 中可以维护多套路由方案（例如「日常分流」「办公内网」「仅代理开发工具」），每条规则支持按域名、域名后缀、正则、IP CIDR、端口范围、规则集及应用进程匹配，并支持拖拽排序。',
            en: 'Manage multiple routing profiles under <code>Tools → Routing</code> (e.g., Everyday, Office LAN, Dev Only). Rules match domains, suffixes, regexes, IP CIDRs, port ranges, rule sets, and processes in top-down order.'
          },
          {
            type: 'shot-pair',
            desktop: {
              shot: 'routing',
              captionZh: '桌面端路由规则页：多方案切换、规则集管理与优先级排序',
              captionEn: 'Desktop Routing view with profile switcher, rule-set manager, and ordered rules'
            },
            android: {
              shot: 'android-routing',
              captionZh: 'Android 路由规则页：拖拽排序、多方案切换与按规则开关',
              captionEn: 'Android Routing view with drag ordering and profile switching'
            }
          },
          {
            type: 'ul',
            itemsZh: [
              '<strong>规则集管理</strong>：内置常见 <code>geoip-cn</code> / <code>geosite-*</code> 规则集，也支持添加外部 <code>.srs</code> 或 <code>.json</code> 自定义规则集并一键更新。',
              '<strong>更新原子保护</strong>：规则集更新采用先下载校验再原子发布机制，下载失败不会破坏当前正在运行的代理配置。'
            ],
            itemsEn: [
              '<strong>Rule-Set Manager</strong>: Ships built-in <code>geoip-cn</code> / <code>geosite-*</code> sets and supports adding external <code>.srs</code> or <code>.json</code> rule sets with one-click updates.',
              '<strong>Atomic Updates</strong>: Downloads are validated before publishing so failed updates never break your active configuration.'
            ]
          }
        ]
      },
      {
        id: 'global-overrides',
        headingZh: '全局配置覆写（订阅刷新不丢失）',
        headingEn: 'Global Overrides (Survives Refreshes)',
        blocks: [
          {
            type: 'p',
            zh: '使用完整 Clash 订阅时，直接修改订阅里的规则会在下次自动更新时被覆盖。把你的个人配置写进 <strong>配置覆写</strong>，每次刷新订阅都会自动重新叠加：',
            en: 'Edits inside a remote full-config subscription get overwritten on refresh. Put personal tweaks in <strong>Global Overrides</strong> so they re-apply cleanly every time:'
          },
          {
            type: 'ul',
            itemsZh: [
              '支持注入自定义 <strong>前置规则</strong>（最高优先级）与 <strong>后置规则</strong>；',
              '支持向机场已有策略组追加个人自建节点；',
              '支持定义 <strong>静态 Hosts</strong> 与自定义 DNS 覆写，且解析前自动做完整合法性校验。'
            ],
            itemsEn: [
              'Inject custom <strong>prepend</strong> (highest priority) and <strong>append</strong> routing rules.',
              'Append your own self-hosted nodes into existing remote policy groups.',
              'Define <strong>static Hosts</strong> and DNS overrides with full pre-apply validation.'
            ]
          }
        ]
      }
    ]
  },
  {
    id: 'app-bridge',
    group: 'core',
    navZh: '透明代理',
    navEn: 'App Bridge',
    titleZh: '透明代理与终端联动',
    titleEn: 'App Bridge & CLI Sync',
    leadZh: 'Windows 透明代理（WinDivert）与 Linux 透明代理（eBPF）无需创建虚拟网卡、不改全局路由表，即可按应用或进程精准接管流量。',
    leadEn: 'Windows WinDivert and Linux eBPF capture traffic by process without installing a virtual NIC or modifying system routing tables.',
    sections: [
      {
        id: 'why-bridge',
        headingZh: '为什么优先推荐透明代理',
        headingEn: 'Why App Bridge Instead of TUN',
        blocks: [
          {
            type: 'ul',
            itemsZh: [
              '<strong>零虚拟网卡冲突</strong>：不接管整机默认路由，与公司 SSL VPN、ZeroTier、Hyper-V / WSL / Docker 网桥和平共处。',
              '<strong>精准到进程与目录</strong>：只代理你勾选的程序，未被选中的国内软件与游戏完全直连零延迟。',
              '<strong>休眠唤醒自动恢复</strong>：原生监听系统休眠与切网事件，自动放行 DHCP 与局域网广播，合盖再开不断网。'
            ],
            itemsEn: [
              '<strong>Zero Virtual-NIC Clashes</strong>: Leaves default routes untouched, coexisting smoothly with corporate VPNs, Docker, and WSL.',
              '<strong>Process & Folder Precision</strong>: Only selected apps enter the proxy; everything else stays completely native.',
              '<strong>Seamless Sleep/Wake</strong>: Native power-event recovery with explicit DHCP and LAN broadcast bypass.'
            ]
          },
          {
            type: 'shot',
            shot: 'winbridge',
            captionZh: '透明代理页：内置常用应用包与 Git / npm / pip 终端一键代理同步',
            captionEn: 'App Bridge view with curated bundles and one-click CLI proxy sync'
          }
        ]
      },
      {
        id: 'cli-sync',
        headingZh: '终端开发工具一键同步代理',
        headingEn: 'One-Click CLI Tool Proxy Sync',
        blocks: [
          {
            type: 'ol',
            itemsZh: [
              '进入 <code>工具 → 透明代理</code>，先在「常用应用」中勾选浏览器、AI IDE（Cursor / VS Code / Antigravity）或聊天工具。',
              '对于 <strong>Git、npm / pnpm、pip / uv、Cargo / Go</strong> 等命令行工具，直接点击卡片上的 <strong>同步代理</strong>，无需手动配置或反复清理终端代理环境变量。',
              '如果软件未在预设列表中，可使用顶部 <strong>选择程序</strong>、<strong>选择目录</strong> 或 <strong>手动规则</strong> 添加，并支持与「策略组模式」配合实现不同进程走不同出口。'
            ],
            itemsEn: [
              'Open <code>Tools → App Bridge</code> and enable curated bundles for browsers, AI IDEs, or chat apps.',
              'For <strong>Git, npm/pnpm, pip/uv, Cargo/Go</strong>, click <strong>Sync</strong> on the card so terminal tools route cleanly without manual env-var juggling.',
              'Add custom executables, folders, or path regexes via the top toolbar, and pair with Policy Groups for per-process exits.'
            ]
          },
          {
            type: 'note',
            zh: '<strong>权限说明</strong>：Windows 首次开启透明代理会发起一次管理员提权用于安装后台服务（<code>HacBoxCoreService</code>）；服务安装完成后，日常开关代理与纯界面更新都不再弹 UAC。',
            en: '<strong>Elevation note</strong>: Windows asks for administrator permission once to install <code>HacBoxCoreService</code>; everyday toggles and UI-only updates require zero UAC afterward.'
          }
        ]
      }
    ]
  },
  {
    id: 'tun-mobile',
    group: 'core',
    navZh: 'TUN 与移动端',
    navEn: 'TUN & Mobile',
    titleZh: 'TUN 模式与 Android 分应用代理',
    titleEn: 'TUN Mode & Android Per-App Proxy',
    leadZh: '当你确实需要整机级接管（包含 UDP / 非标准客户端），桌面端提供 TUN 模式，Android 提供带分应用过滤与无感切网的 VPN 隧道。',
    leadEn: 'When you need device-wide capture including UDP, desktop provides TUN Mode and Android provides a per-app VPN tunnel with seamless network handoffs.',
    sections: [
      {
        id: 'desktop-tun',
        headingZh: '桌面端三种接管方式怎么选',
        headingEn: 'Choosing Desktop Capture Mode',
        blocks: [
          {
            type: 'table',
            headZh: ['方式', '接管范围', '适用场景'],
            headEn: ['Mode', 'Scope', 'Best For'],
            rowsZh: [
              ['<strong>系统代理</strong>', '遵循系统代理的浏览器与应用', '零提权、即开即用，适合普通网页浏览'],
              ['<strong>透明代理</strong>', '你勾选的应用、目录与开发工具进程', '日常主力推荐，不改路由表、不与公司 VPN 冲突'],
              ['<strong>TUN 模式</strong>', '整机流量（支持分应用白名单/绕过）', '需要接管所有 TCP/UDP 流量或不遵循系统代理的程序']
            ],
            rowsEn: [
              ['<strong>System Proxy</strong>', 'Proxy-aware browsers and apps', 'Zero elevation, instant setup for general web browsing'],
              ['<strong>App Bridge</strong>', 'Selected apps, folders, and dev CLI tools', 'Recommended daily driver without virtual-NIC conflicts'],
              ['<strong>TUN Mode</strong>', 'Device-wide TCP/UDP with per-app filter', 'Full-system capture for apps ignoring system proxy']
            ]
          }
        ]
      },
      {
        id: 'android-vpn',
        headingZh: 'Android 分应用代理与无感切网',
        headingEn: 'Android Per-App Proxy & Seamless Handoff',
        blocks: [
          {
            type: 'ul',
            itemsZh: [
              '<strong>绕过 / 仅代理双模式独立持久化</strong>：进入 <code>工具 → 分应用代理</code>，在「绕过模式」和「仅代理模式」之间切换时，两份已选应用列表独立保存、互不清空。',
              '<strong>Wi-Fi / 蜂窝无感切网</strong>：在室内外切网时自动适配 IPv6 能力并刷新过期 DNS 缓存，保持 VPN 在线与连接计时不中断。',
              '<strong>局域网共享与快捷开关</strong>：支持开启本地混合代理供同局域网设备接入，并提供桌面快捷开关与系统下拉快捷磁贴。'
            ],
            itemsEn: [
              '<strong>Independent Bypass & Allowlist Lists</strong>: Open <code>Tools → Per-App Proxy</code>; switching between Bypass and Proxy-Only preserves both lists independently.',
              '<strong>Seamless Wi-Fi / Cellular Switching</strong>: Adapts IPv6 and flushes stale DNS automatically without dropping VPN uptime.',
              '<strong>LAN Sharing & Shortcuts</strong>: Expose the local mixed port on LAN and toggle VPN from home-screen shortcuts or Quick Settings.'
            ]
          }
        ]
      }
    ]
  },
  {
    id: 'agent-mcp',
    group: 'connect',
    navZh: 'AI Agent 与 MCP',
    navEn: 'AI Agent & MCP',
    titleZh: 'AI Agent 原生接入（CLI / MCP）',
    titleEn: 'AI Agent Access (CLI & MCP)',
    leadZh: 'HacBox 原生内置面向 AI Agent 的 CLI 与 MCP 接口，支持 Claude Code、Codex、Cursor、Muse 等客户端安全诊断网络、推演路由、测速切节点并支持一键回滚。',
    leadEn: 'HacBox includes native CLI and MCP servers so Claude Code, Codex, Cursor, or Muse can diagnose DNS/routes, test nodes, and modify rules safely with undo snapshots.',
    sections: [
      {
        id: 'permissions',
        headingZh: '默认关闭与最小权限分级',
        headingEn: 'Opt-In & Least-Privilege Tiers',
        blocks: [
          {
            type: 'p',
            zh: '所有 Agent 接入入口默认关闭。桌面端在 <code>设置 → AI Agent 接入</code> 按需启用并选择最小权限；所有返回结果均自动脱敏，且 Agent 无法修改自身权限或导出同步密钥。',
            en: 'Agent access is disabled by default. Enable it under <code>Settings → AI Agent Access</code> with least privilege. Responses are redacted automatically, and agents cannot escalate permissions or export sync secrets.'
          },
          {
            type: 'table',
            headZh: ['权限级别', '允许的操作'],
            headEn: ['Permission', 'Allowed Operations'],
            rowsZh: [
              ['<strong>只读（Read only）</strong>', '查看状态、节点、策略组、路由推演（<code>route explain</code>）、物理 DNS 诊断、连接记录、审计日志与快照列表'],
              ['<strong>代理控制（Proxy control）</strong>', '额外支持启停核心、切换节点/出站模式、测速、编辑路由与网络设置、关闭连接与回滚快照'],
              ['<strong>管理员（Admin）</strong>', '额外支持刷新订阅与更新规则集']
            ],
            rowsEn: [
              ['<strong>Read only</strong>', 'Inspect status, nodes, policy groups, route explain, physical DNS diagnostics, recent connections, audit log, and snapshots'],
              ['<strong>Proxy control</strong>', 'Also start/stop core, switch nodes/modes, run latency tests, edit routing/network settings, close connections, and restore snapshots'],
              ['<strong>Admin</strong>', 'Also refresh subscriptions and update rule sets']
            ]
          }
        ]
      },
      {
        id: 'local-cli-mcp',
        headingZh: '桌面端本地 CLI 与 stdio MCP',
        headingEn: 'Desktop Local CLI & stdio MCP',
        blocks: [
          {
            type: 'ol',
            itemsZh: [
              '在桌面端打开 <code>设置 → AI Agent 接入</code>，启用 <strong>本地 CLI / stdio</strong>。',
              '运行 <code>hacbox-cli skill install</code> 一键安装 Agent Skill（支持 <code>codex</code> / <code>claude</code> / <code>cursor</code> / <code>opencode</code> / <code>generic</code>），或在 CLI 中先用 <code>--dry-run</code> 预演任何配置修改：'
            ],
            itemsEn: [
              'Open <code>Settings → AI Agent Access</code> and enable <strong>Local CLI / stdio</strong>.',
              'Install the built-in skill for your agent (<code>codex</code>, <code>claude</code>, <code>cursor</code>, <code>opencode</code>, <code>generic</code>) and always preview writes with <code>--dry-run</code>:'
            ]
          },
          {
            type: 'code',
            code: `# 安装内置 Skill\nhacbox-cli skill install codex\n\n# 只读诊断：查看状态、推演路由命中、测试物理网卡 DNS\nhacbox-cli status --json\nhacbox-cli route explain --host example.org --port 443 --proto tcp --json\nhacbox-cli diag dns example.org --server physical --json\n\n# 干跑预演与快照回滚\nhacbox-cli mode set rule --dry-run --json\nhacbox-cli mode set rule --json\nhacbox-cli rollback list --json\nhacbox-cli rollback apply <snapshot-id> --dry-run --json`
          },
          {
            type: 'p',
            zh: '在支持本地 stdio MCP 的客户端配置中加入（Linux AppImage 将命令设为 AppImage 路径并传 <code>["--cli", "mcp"]</code>）：',
            en: 'For stdio MCP hosts, add this entry (use your AppImage path with <code>["--cli", "mcp"]</code> on Linux AppImage):'
          },
          {
            type: 'code',
            code: `{\n  "mcpServers": {\n    "hacbox": {\n      "command": "hacbox-cli",\n      "args": ["mcp"]\n    }\n  }\n}`
          }
        ]
      },
      {
        id: 'remote-mcp',
        headingZh: 'Android 与桌面远程 MCP（Streamable HTTP / Tailscale HTTPS）',
        headingEn: 'Remote MCP on Android & Desktop',
        blocks: [
          {
            type: 'ol',
            itemsZh: [
              '<strong>Android</strong>：先启动 VPN，进入 <code>工具 → MCP 服务</code>；<strong>桌面端</strong>：进入 <code>设置 → AI Agent 接入 → 远程 MCP</code>。',
              '按需开启三种监听通道之一：<strong>本机回环</strong>（如手机 Termux 访问 <code>http://127.0.0.1:19890/mcp</code>）、<strong>Tailnet HTTPS</strong>（推荐，同 Tailnet 设备私密访问 <code>https://&lt;device&gt;.&lt;tailnet&gt;.ts.net/mcp</code>）或 <strong>Funnel HTTPS</strong>（仅确有公网需求时开启）。',
              '待状态显示就绪后点击 <strong>复制配置</strong>，导入 Claude Code、Codex、Cursor 或 Muse 等客户端；导入后请及时清理剪贴板中的令牌。'
            ],
            itemsEn: [
              '<strong>Android</strong>: start VPN and open <code>Tools → MCP Service</code>; <strong>Desktop</strong>: open <code>Settings → AI Agent Access → Remote MCP</code>.',
              'Enable only the listener you need: <strong>Local Loopback</strong> (e.g. Termux on phone), <strong>Tailnet HTTPS</strong> (recommended for private peer access), or <strong>Funnel HTTPS</strong> (public only when strictly required).',
              'Once ready, click <strong>Copy configuration</strong> to import into Claude Code, Codex, Cursor, or Muse, then clear your clipboard.'
            ]
          },
          {
            type: 'code',
            code: `{\n  "mcpServers": {\n    "hacbox": {\n      "type": "streamable-http",\n      "url": "https://<device>.<tailnet>.ts.net/mcp",\n      "headers": {\n        "Authorization": "Bearer <device-token>"\n      }\n    }\n  }\n}`
          },
          {
            type: 'note',
            zh: '<strong>前置要求说明</strong>：仅使用「本机回环」或桌面本地 CLI / stdio 时无需 Tailscale；若要使用推荐的 <strong>Tailnet HTTPS</strong>（或 Funnel HTTPS）跨设备远程控制，必须先在 Tailscale 控制台的 DNS 页面同时启用 <strong>MagicDNS</strong> 与 <strong>HTTPS Certificates</strong>（见下方图示）。底权建议常驻「只读」，仅在需要 AI 改配置时临时授予 <strong>15 分钟 / 1 小时写租约</strong>。完整参考见 <a href="https://github.com/hacrubin/HacBox/blob/main/docs/agent-setup.md" target="_blank" rel="noopener">docs/agent-setup.md</a>。',
            en: '<strong>Prerequisite note</strong>: Local Loopback and desktop stdio MCP do not require Tailscale. For cross-device <strong>Tailnet HTTPS</strong> (recommended) or Funnel HTTPS, both <strong>MagicDNS</strong> and <strong>HTTPS Certificates</strong> must be enabled in your Tailscale DNS console (shown below). Keep base permission Read-only and grant temporary <strong>15-minute or 1-hour write leases</strong> only when needed. See <a href="https://github.com/hacrubin/HacBox/blob/main/docs/agent-setup.md" target="_blank" rel="noopener">docs/agent-setup.md</a>.'
          },
          {
            type: 'shot',
            shot: 'tailscale-dns',
            fixed: true,
            captionZh: 'Tailscale 管理后台 DNS 页面：同时启用 MagicDNS 与 HTTPS Certificates（已启用时按钮显示为 Disable）',
            captionEn: 'Tailscale Admin Console DNS page: enable both MagicDNS and HTTPS Certificates'
          }
        ]
      }
    ]
  },
  {
    id: 'tailscale',
    group: 'connect',
    navZh: 'Tailscale 组网',
    navEn: 'Tailscale Mesh',
    titleZh: '内嵌 Tailscale 组网',
    titleEn: 'Embedded Tailscale Mesh',
    leadZh: '桌面端与 Android 均内置 sing-box 原生 Tailscale 端点，无需额外安装独立客户端，在运行代理的同时即可安全访问内网设备与自建服务。',
    leadEn: 'Both Desktop and Android bundle an embedded Tailscale endpoint inside sing-box — reach home NAS and dev machines without installing a separate client.',
    sections: [
      {
        id: 'ts-login',
        headingZh: '登录、查看设备与出口节点',
        headingEn: 'Sign In, Peers & Exit Nodes',
        blocks: [
          {
            type: 'shot-pair',
            desktop: {
              shot: 'tailscale',
              captionZh: '桌面端 Tailscale 页：在线设备列表、MagicDNS、对等测速与出口节点',
              captionEn: 'Desktop Tailscale view with online peers, MagicDNS, direct ping, and exit node control'
            },
            android: {
              shot: 'android-tailscale',
              captionZh: 'Android Tailscale 页：单 VPN 槽位内嵌组网，随时查看同网设备与切换出口',
              captionEn: 'Android embedded Tailscale view with online peers and exit-node switching'
            }
          },
          {
            type: 'ol',
            itemsZh: [
              '进入 <code>工具 → Tailscale</code>，默认已填入官方控制服务器与本机主机名（自建 Headscale 用户可直接修改控制服务器地址）。',
              '开启开关后，可直接点击生成的 <strong>浏览器授权链接</strong> 完成登录，或预先填写 <strong>Auth Key</strong> 无感接入。',
              '在线后可实时查看所有组网设备、一键复制 Tailnet IPv4/IPv6 与 MagicDNS 域名、点击对等设备测速（Ping），以及指定或清除 <strong>出口节点（Exit Node）</strong>。'
            ],
            itemsEn: [
              'Open <code>Tools → Tailscale</code>. Official control server and local hostname are pre-filled (custom Headscale URLs supported).',
              'Turn on Tailscale and sign in via the generated <strong>browser login URL</strong> or an <strong>Auth Key</strong>.',
              'Inspect online peers, copy Tailnet IPs / MagicDNS names, ping peers, and toggle <strong>Exit Nodes</strong> directly in-app.'
            ]
          }
        ]
      },
      {
        id: 'ts-https',
        headingZh: '配合远程 MCP 启用自动 HTTPS 证书',
        headingEn: 'Enabling HTTPS Certificates for Remote MCP',
        blocks: [
          {
            type: 'ol',
            itemsZh: [
              '登录 Tailscale 网页管理控制台，打开 <strong>DNS</strong> 设置页（<code>console.tailscale.com/admin/dns</code>）。',
              '依次启用 <strong>MagicDNS</strong> 与 <strong>HTTPS Certificates</strong>（本机回环 / 桌面本地 stdio 不需要此步骤；跨设备使用远程 MCP 的 Tailnet HTTPS 或 Funnel HTTPS 时为必备前提）。',
              '回到 HacBox 的远程 MCP 页面开启 <strong>Tailnet HTTPS</strong>（可选 443 / 8443 / 10000 端口），稍等片刻即可自动签发证书并显示就绪域名。'
            ],
            itemsEn: [
              'Sign in to the Tailscale Admin Console and open <strong>DNS</strong> (<code>console.tailscale.com/admin/dns</code>).',
              'Enable both <strong>MagicDNS</strong> and <strong>HTTPS Certificates</strong> (required for Tailnet HTTPS / Funnel HTTPS Remote MCP; not required for local loopback or desktop stdio).',
              'Enable <strong>Tailnet HTTPS</strong> in HacBox Remote MCP (ports 443, 8443, or 10000) and wait for automatic certificate provisioning.'
            ]
          },
          {
            type: 'shot',
            shot: 'tailscale-dns',
            fixed: true,
            captionZh: 'Tailscale DNS 页面：确认 MagicDNS 与 HTTPS Certificates 均已开启（开启后按钮显示为 Disable）',
            captionEn: 'Tailscale DNS settings with both MagicDNS and HTTPS Certificates enabled'
          }
        ]
      }
    ]
  },
  {
    id: 'cloud-sync',
    group: 'connect',
    navZh: 'WebDAV 云同步',
    navEn: 'WebDAV Sync',
    titleZh: '模块化 WebDAV 云同步',
    titleEn: 'Modular WebDAV Cloud Sync',
    leadZh: '支持坚果云、Nextcloud、Alist 等任意标准 WebDAV 服务，在多台设备间按模块精细同步配置，内置 AES-256 端到端加密与防误覆盖保护。',
    leadEn: 'Sync across Android, Windows, and Linux via Nutstore, Nextcloud, Alist, or any WebDAV server with per-module selection and AES-256 encryption.',
    sections: [
      {
        id: 'sync-setup',
        headingZh: '配置 WebDAV 与模块化同步',
        headingEn: 'Configure WebDAV & Selective Modules',
        blocks: [
          {
            type: 'shot-pair',
            desktop: {
              shot: 'cloudsync',
              captionZh: '桌面端云同步页：六大配置模块独立勾选、备份检查与 AES-256 加密',
              captionEn: 'Desktop Cloud Sync view with selectable modules and AES-256 encryption'
            },
            android: {
              shot: 'android-cloudsync',
              captionZh: 'Android 云同步页：七大模块（含分应用代理）独立勾选与跨端同步',
              captionEn: 'Android Cloud Sync view with 7 selectable modules including per-app lists'
            }
          },
          {
            type: 'ol',
            itemsZh: [
              '进入 <code>工具 → 云同步</code>，填写 WebDAV 服务器地址、账号与应用专用密码（坚果云需在网页端「安全选项」添加第三方应用密码）。',
              '建议设置 <strong>AES-256 端到端加密口令</strong>，让云端备份文件在离开本机前即完成加密。',
              '上传或恢复前可自由勾选以下 6 个模块：<strong>订阅与节点、路由规则、策略组、自定义规则集、网络设置、外观偏好</strong>。仅恢复某几个模块时，本地未勾选模块完整保留。'
            ],
            itemsEn: [
              'Open <code>Tools → Cloud Sync</code> and enter your WebDAV URL, username, and app password.',
              'Set an <strong>AES-256 encryption passphrase</strong> so backups are encrypted locally before upload.',
              'Pick any combination of the 6 modules: <strong>Subscriptions & Nodes, Routing, Policy Groups, Custom Rule Sets, Network, Appearance</strong>. Unselected local modules stay untouched.'
            ]
          }
        ]
      },
      {
        id: 'sync-safety',
        headingZh: '跨端安全保护机制',
        headingEn: 'Cross-Platform Safety Guarantees',
        blocks: [
          {
            type: 'ul',
            itemsZh: [
              '<strong>平台专属规则隔离</strong>：Windows 进程规则与 Android 分应用规则自动隔离合并，互不误删。',
              '<strong>节点指纹重映射</strong>：跨设备节点编号不一致时，同步引擎自动按节点身份重映射路由、策略组与当前选中节点，避免串号错连。',
              '<strong>敏感本地凭据不出本机</strong>：远程 MCP 令牌、Tailscale 设备状态与系统服务状态默认不上传云端。'
            ],
            itemsEn: [
              '<strong>Platform Rule Isolation</strong>: Desktop process rules and Android per-app rules stay cleanly isolated during merges.',
              '<strong>Node Identity Remapping</strong>: Automatically remaps routing, policy group, and active-node references when node IDs differ across devices.',
              '<strong>Local Secrets Excluded</strong>: Remote MCP tokens and local Tailscale state are never uploaded to cloud backups.'
            ]
          }
        ]
      }
    ]
  },
  {
    id: 'lightweight-advanced',
    group: 'connect',
    navZh: '轻量与流量统计',
    navEn: 'Lightweight & Stats',
    titleZh: '轻量化模式、流量统计与外部控制',
    titleEn: 'Lightweight Mode, Analytics & APIs',
    leadZh: '了解桌面端如何将后台常驻压低至 12.8 MB，以及分时段流量统计、多 DoH 容灾和 Clash / sing-box 外部控制面板的用法。',
    leadEn: 'Minimize background desktop RAM down to 12.8 MB, inspect traffic trends, configure multi-DoH failover, and enable Clash / sing-box APIs.',
    sections: [
      {
        id: 'lightweight',
        headingZh: '桌面端两档轻量化模式',
        headingEn: 'Two-Tier Desktop Lightweight Mode',
        blocks: [
          {
            type: 'table',
            headZh: ['后台模式', '实测内存（50 节点）', '体验特点'],
            headEn: ['Background Mode', 'Measured RAM (50 nodes)', 'Behavior'],
            rowsZh: [
              ['<strong>关窗保留托盘</strong>', '<code>53.8 – 56.7 MB</code>', '关窗自动释放 Vulkan GPU 上下文，保留原生状态，点托盘图标瞬时唤起'],
              ['<strong>纯内核轻量化</strong>', '<code>12.8 – 13.2 MB</code>', '窗口隐藏达到设定时长后彻底退出 UI 进程，仅留 sing-box 核心后台代理']
            ],
            rowsEn: [
              ['<strong>Close to Tray</strong>', '<code>53.8 – 56.7 MB</code>', 'Releases Vulkan GPU context on close while keeping native state for instant reopen'],
              ['<strong>Core Only</strong>', '<code>12.8 – 13.2 MB</code>', 'Exits the UI process completely after your delay, leaving only the sing-box core']
            ]
          },
          {
            type: 'p',
            zh: '在桌面端 <code>设置 → 轻量化模式</code> 中可开启自动切换并自定义隐藏延迟秒数；随时重新打开 HacBox 即可无缝接管正在运行的核心，不中断当前连接。',
            en: 'Configure auto-lightweight and delay seconds in <code>Settings → Lightweight Mode</code>. Reopening HacBox reattaches seamlessly without dropping active connections.'
          }
        ]
      },
      {
        id: 'traffic-stats',
        headingZh: '分时段流量统计',
        headingEn: 'Time-Range Traffic Analytics',
        blocks: [
          {
            type: 'shot-pair',
            desktop: {
              shot: 'traffic',
              captionZh: '桌面端流量统计页：分时段趋势与按应用、域名、节点的流量排行',
              captionEn: 'Desktop Traffic analytics with time-range trends and App / Domain / Node rankings'
            },
            android: {
              shot: 'android-traffic',
              captionZh: 'Android 流量统计页：24 小时堆叠柱状图与按应用代理 / 直连明细',
              captionEn: 'Android Traffic analytics with 24-hour stacked bars and per-app breakdown'
            }
          },
          {
            type: 'p',
            zh: '进入 <code>工具 → 流量统计</code>，可分别查看代理与直连流量占比、按应用/域名/节点排行，并支持过滤极小流量条目，方便快速定位偷跑流量的程序。',
            en: 'Open <code>Tools → Traffic</code> to inspect proxy vs direct ratios and top apps, domains, or nodes, with low-traffic filtering.'
          }
        ]
      },
      {
        id: 'doh-external',
        headingZh: '多 DoH 容灾与外部控制',
        headingEn: 'Multi-DoH Failover & External Control',
        blocks: [
          {
            type: 'ul',
            itemsZh: [
              '<strong>多 DoH 容灾</strong>：在 DNS 设置中可同时配置多个 DoH 服务器，主地址异常或变慢时自动切换备用，且绝不降级为明文 DNS。',
              '<strong>Clash API / sing-box API 与内置仪表板</strong>：默认关闭以减少攻击面。按需在 <code>设置 → 外部控制</code> 开启后，可在 <code>工具</code> 页直接使用内置 <strong>sing-box 仪表板</strong>，或接入 metacubexd / zashboard 等外部 Web 面板。',
              '<strong>渲染引擎切换</strong>：桌面端默认使用 GPU（Vulkan）硬件加速；在老旧或异常显卡驱动环境下，可在设置中一键切回 CPU 软件渲染。'
            ],
            itemsEn: [
              '<strong>Multi-DoH Failover</strong>: Add multiple DoH resolvers for automatic failover without ever downgrading to plaintext DNS.',
              '<strong>External Control & Built-In Dashboard</strong>: Off by default. Enable Clash API or sing-box API in <code>Settings → External Control</code> to use the built-in sing-box dashboard or external Web UIs.',
              '<strong>Renderer Fallback</strong>: Switch between GPU (Vulkan) and CPU software rendering anytime in Desktop Settings.'
            ]
          }
        ]
      }
    ]
  }
]
