// Real 2x HiDPI Rune Desktop & Jetpack Compose Android screenshots (ZH / EN).

export const GALLERY_DATA = {
  desktop: [
    {
      id: 'styles',
      labelZh: '主页风格',
      labelEn: 'Dashboard Styles',
      items: [
        {
          id: 'landmark',
          nameZh: '地标全景',
          nameEn: 'Landmark',
          w: 1680,
          h: 1038,
          light: './shots/landmark-light.webp',
          dark: './shots/landmark-dark.webp',
          altZh: 'HacBox 桌面端地标全景主页实拍',
          altEn: 'HacBox Desktop Landmark dashboard real screenshot',
          captionZh: '默认样式，按出口地区渲染城市天际线，状态、延迟与速率一屏看清。',
          captionEn: 'Default style rendering regional city skylines with live status and speed.',
          doc: './docs/#interface'
        },
        {
          id: 'classic',
          nameZh: '经典卡片',
          nameEn: 'Classic',
          w: 1680,
          h: 1086,
          light: './shots/classic-light.webp',
          dark: './shots/classic-dark.webp',
          altZh: 'HacBox 桌面端经典卡片主页实拍',
          altEn: 'HacBox Desktop Classic Cards dashboard real screenshot',
          captionZh: '经典双列圆角卡片，连接控制、实时速率与接管开关清晰分区。',
          captionEn: 'Balanced two-column cards separating controls, speed chart, and intake toggles.',
          doc: './docs/#interface'
        },
        {
          id: 'focus',
          nameZh: '沉浸聚光',
          nameEn: 'Focus',
          w: 1680,
          h: 1032,
          light: './shots/focus-light.webp',
          dark: './shots/focus-dark.webp',
          altZh: 'HacBox 桌面端沉浸聚光主页实拍',
          altEn: 'HacBox Desktop Focus dashboard real screenshot',
          captionZh: '视觉重心收束到中心连接状态与核心指标，日常常驻更安静。',
          captionEn: 'Focuses visual weight on connection status and core metrics.',
          doc: './docs/#interface'
        },
        {
          id: 'compact',
          nameZh: '极简列表',
          nameEn: 'Compact',
          w: 1680,
          h: 1008,
          light: './shots/compact-light.webp',
          dark: './shots/compact-dark.webp',
          altZh: 'HacBox 桌面端极简列表主页实拍',
          altEn: 'HacBox Desktop Compact dashboard real screenshot',
          captionZh: '紧凑行式布局，减少多余留白，小窗口下快速切换模式与接入。',
          captionEn: 'Row-first dense layout built for quick switching in narrow windows.',
          doc: './docs/#interface'
        }
      ]
    },
    {
      id: 'pages',
      labelZh: '核心页面',
      labelEn: 'Core Screens',
      items: [
        {
          id: 'policy',
          nameZh: '策略组',
          nameEn: 'Policy Groups',
          w: 1560,
          h: 975,
          light: './shots/policy-light.webp',
          dark: './shots/policy-dark.webp',
          altZh: 'HacBox 桌面端策略组页面实拍',
          altEn: 'HacBox Desktop Policy Groups real screenshot',
          captionZh: '支持手动选择、自动优选与故障转移，展开即见各节点并发测速延迟。',
          captionEn: 'Selector, URLTest, and Fallback groups with live per-node latency.',
          doc: './docs/#policy-groups'
        },
        {
          id: 'proxies',
          nameZh: '代理节点',
          nameEn: 'Proxies',
          w: 1560,
          h: 975,
          light: './shots/proxies-light.webp',
          dark: './shots/proxies-dark.webp',
          altZh: 'HacBox 桌面端代理节点页面实拍',
          altEn: 'HacBox Desktop Proxies real screenshot',
          captionZh: '按分组管理节点，支持多列切换、关键词搜索、按延迟排序与一键并发测速。',
          captionEn: 'Grouped node view with multi-column toggle, instant search, and concurrent latency test.',
          doc: './docs/#quickstart'
        },
        {
          id: 'winbridge',
          nameZh: '透明代理',
          nameEn: 'App Bridge',
          w: 1560,
          h: 990,
          light: './shots/winbridge-light.webp',
          dark: './shots/winbridge-dark.webp',
          altZh: 'HacBox 桌面端透明代理页面实拍',
          altEn: 'HacBox Desktop App Bridge real screenshot',
          captionZh: '无需虚拟网卡按应用与进程接管流量，并一键联动 Git、npm、pip 等终端工具。',
          captionEn: 'Per-app transparent proxying without a virtual NIC plus one-click CLI proxy sync.',
          doc: './docs/#app-bridge'
        },
        {
          id: 'traffic',
          nameZh: '流量统计',
          nameEn: 'Traffic Stats',
          w: 1560,
          h: 975,
          light: './shots/traffic-light.webp',
          dark: './shots/traffic-dark.webp',
          altZh: 'HacBox 桌面端流量统计页面实拍',
          altEn: 'HacBox Desktop Traffic Stats real screenshot',
          captionZh: '按小时、日、月维度追踪上下行流量分布，长时累计一目了然。',
          captionEn: 'Hourly, daily, and monthly upload/download traffic breakdown.',
          doc: './docs/#lightweight-advanced'
        },
        {
          id: 'routing',
          nameZh: '路由规则',
          nameEn: 'Routing',
          w: 1560,
          h: 960,
          light: './shots/routing-light.webp',
          dark: './shots/routing-dark.webp',
          altZh: 'HacBox 桌面端路由规则页面实拍',
          altEn: 'HacBox Desktop Routing Rules real screenshot',
          captionZh: '支持自定义规则排序、多路由方案切换、内置与远程规则集管理。',
          captionEn: 'Ordered custom rules, named routing profiles, and built-in or remote rule sets.',
          doc: './docs/#routing-overrides'
        },
        {
          id: 'tailscale',
          nameZh: 'Tailscale',
          nameEn: 'Tailscale',
          w: 1560,
          h: 954,
          light: './shots/tailscale-light.webp',
          dark: './shots/tailscale-dark.webp',
          altZh: 'HacBox 桌面端 Tailscale 页面实拍',
          altEn: 'HacBox Desktop Tailscale real screenshot',
          captionZh: '内置 Tailscale 节点，支持浏览器授权登录、对等测速、出口节点与自建 Headscale。',
          captionEn: 'Built-in Tailscale login, peer pings, Exit Nodes, and custom Headscale support.',
          doc: './docs/#tailscale'
        },
        {
          id: 'cloudsync',
          nameZh: '云同步',
          nameEn: 'Cloud Sync',
          w: 1560,
          h: 1020,
          light: './shots/cloudsync-light.webp',
          dark: './shots/cloudsync-dark.webp',
          altZh: 'HacBox 桌面端云同步页面实拍',
          altEn: 'HacBox Desktop Cloud Sync real screenshot',
          captionZh: 'WebDAV 按模块独立上传与恢复，支持 AES-256 加密，跨端不互相覆盖专有规则。',
          captionEn: 'Modular WebDAV sync with optional AES-256 encryption and platform rule isolation.',
          doc: './docs/#cloud-sync'
        }
      ]
    }
  ],
  android: [
    {
      id: 'styles',
      labelZh: '主页风格',
      labelEn: 'Dashboard Styles',
      items: [
        {
          id: 'landmark',
          nameZh: '地标全景',
          nameEn: 'Landmark',
          w: 720,
          h: 1508,
          light: './shots/android-landmark-light.webp',
          dark: './shots/android-landmark-dark.webp',
          altZh: 'HacBox Android 地标全景主页实拍',
          altEn: 'HacBox Android Landmark dashboard real screenshot',
          captionZh: '原生 Jetpack Compose 绘制城市天际线，配合 Haze GPU 液态玻璃底栏。',
          captionEn: 'Native Jetpack Compose skyline paired with a GPU-blurred liquid-glass floating dock.',
          doc: './docs/#interface'
        },
        {
          id: 'classic',
          nameZh: '经典卡片',
          nameEn: 'Classic',
          w: 720,
          h: 1508,
          light: './shots/android-classic-light.webp',
          dark: './shots/android-classic-dark.webp',
          altZh: 'HacBox Android 经典卡片主页实拍',
          altEn: 'HacBox Android Classic dashboard real screenshot',
          captionZh: '信息层次分明的卡片流，实时速率曲线、出口质量与模式切换单手可达。',
          captionEn: 'Layered card layout with live speed chart, egress quality, and one-hand mode toggle.',
          doc: './docs/#interface'
        },
        {
          id: 'focus',
          nameZh: '沉浸聚光',
          nameEn: 'Focus',
          w: 720,
          h: 1508,
          light: './shots/android-focus-light.webp',
          dark: './shots/android-focus-dark.webp',
          altZh: 'HacBox Android 沉浸聚光主页实拍',
          altEn: 'HacBox Android Focus dashboard real screenshot',
          captionZh: '居中大面积连接按钮与柔和光晕，单手一键启停 VPN 更顺手。',
          captionEn: 'Centered tactile power control designed for effortless single-thumb VPN toggling.',
          doc: './docs/#interface'
        },
        {
          id: 'compact',
          nameZh: '极简列表',
          nameEn: 'Compact',
          w: 720,
          h: 1508,
          light: './shots/android-compact-light.webp',
          dark: './shots/android-compact-dark.webp',
          altZh: 'HacBox Android 极简列表主页实拍',
          altEn: 'HacBox Android Compact dashboard real screenshot',
          captionZh: '克制紧凑的行式信息密度，无需滚动即可看完节点、出口 IP、流量与端口。',
          captionEn: 'High-density row layout showing node, exit IP, session data, and port without scrolling.',
          doc: './docs/#interface'
        }
      ]
    },
    {
      id: 'pages',
      labelZh: '核心页面',
      labelEn: 'Core Screens',
      items: [
        {
          id: 'policy',
          nameZh: '策略组',
          nameEn: 'Policy Groups',
          w: 720,
          h: 1508,
          light: './shots/android-policy-light.webp',
          dark: './shots/android-policy-dark.webp',
          altZh: 'HacBox Android 策略组页面实拍',
          altEn: 'HacBox Android Policy Groups real screenshot',
          captionZh: '完整对齐桌面端策略组逻辑，支持多出口并行、自动测速优选与单组测速。',
          captionEn: 'Full policy group parity with desktop: multi-exit selector, URLTest, and per-group tests.',
          doc: './docs/#policy-groups'
        },
        {
          id: 'proxies',
          nameZh: '代理节点',
          nameEn: 'Proxies',
          w: 720,
          h: 1508,
          light: './shots/android-proxies-light.webp',
          dark: './shots/android-proxies-dark.webp',
          altZh: 'HacBox Android 代理节点页面实拍',
          altEn: 'HacBox Android Proxies real screenshot',
          captionZh: '支持双列 / 单列切换、并发延迟测速、批量导出与智能节点去重。',
          captionEn: 'Toggle 1 or 2 columns with concurrent latency tests, batch export, and smart deduplication.',
          doc: './docs/#quickstart'
        },
        {
          id: 'traffic',
          nameZh: '流量统计',
          nameEn: 'Traffic Stats',
          w: 720,
          h: 1508,
          light: './shots/android-traffic-light.webp',
          dark: './shots/android-traffic-dark.webp',
          altZh: 'HacBox Android 流量统计页面实拍',
          altEn: 'HacBox Android Traffic Stats real screenshot',
          captionZh: '24 小时与 7/30 天堆叠柱状图，清晰区分代理与直连流量并按应用排行。',
          captionEn: '24-hour and 7/30-day stacked charts separating proxy and direct traffic by app.',
          doc: './docs/#lightweight-advanced'
        },
        {
          id: 'tailscale',
          nameZh: 'Tailscale',
          nameEn: 'Tailscale',
          w: 720,
          h: 1508,
          light: './shots/android-tailscale-light.webp',
          dark: './shots/android-tailscale-dark.webp',
          altZh: 'HacBox Android Tailscale 页面实拍',
          altEn: 'HacBox Android Tailscale real screenshot',
          captionZh: '无需单独装 Tailscale 客户端，手机内直接组网、对等 Ping 测速并切换出口节点。',
          captionEn: 'Built-in Tailscale mesh on mobile with peer pings and Exit Node switching.',
          doc: './docs/#tailscale'
        },
        {
          id: 'routing',
          nameZh: '路由规则',
          nameEn: 'Routing',
          w: 720,
          h: 1508,
          light: './shots/android-routing-light.webp',
          dark: './shots/android-routing-dark.webp',
          altZh: 'HacBox Android 路由规则页面实拍',
          altEn: 'HacBox Android Routing real screenshot',
          captionZh: '支持拖拽调整规则优先级、多套路由方案切换与远程规则集管理。',
          captionEn: 'Drag-to-reorder rules, switch routing profiles, and manage remote rule sets.',
          doc: './docs/#routing-overrides'
        },
        {
          id: 'cloudsync',
          nameZh: '云同步',
          nameEn: 'Cloud Sync',
          w: 720,
          h: 1508,
          light: './shots/android-cloudsync-light.webp',
          dark: './shots/android-cloudsync-dark.webp',
          altZh: 'HacBox Android 云同步页面实拍',
          altEn: 'HacBox Android Cloud Sync real screenshot',
          captionZh: '与桌面端使用同一份加密 WebDAV 备份，按模块勾选同步且保护手机分应用列表。',
          captionEn: 'Shares encrypted WebDAV backups with desktop while preserving per-app Android lists.',
          doc: './docs/#cloud-sync'
        },
        {
          id: 'tools',
          nameZh: '工具总览',
          nameEn: 'Tools Hub',
          w: 720,
          h: 1508,
          light: './shots/android-tools-light.webp',
          dark: './shots/android-tools-dark.webp',
          altZh: 'HacBox Android 工具总览页面实拍',
          altEn: 'HacBox Android Tools screen real screenshot',
          captionZh: '集中收纳流量统计、连接监控、分应用代理、Tailscale、远程 MCP 服务与云同步。',
          captionEn: 'Unified hub for analytics, connections, per-app proxy, Tailscale, Remote MCP, and sync.',
          doc: './docs/#agent-mcp'
        }
      ]
    }
  ]
}

export const ANDROID_FEATURES = [
  {
    id: 'vpn-handoff',
    tagZh: 'VPN 隧道',
    tagEn: 'VPN Tunnel',
    titleZh: '分应用代理与 Wi-Fi / 5G 无感切网',
    titleEn: 'Per-App Proxy & Seamless Network Handoff',
    descZh: '「绕过模式」与「仅代理模式」独立持久化保存，来回切换不丢配置；进出 Wi-Fi 与移动网络时自动适配 IPv6 并刷新过期 DNS 缓存，保持 VPN 在线与计时不断。',
    descEn: 'Bypass and Allowlist app selections persist independently. Switching between Wi-Fi and cellular adapts IPv6 and flushes stale DNS automatically without dropping VPN uptime.',
    doc: './docs/#tun-mobile'
  },
  {
    id: 'compose-native',
    tagZh: '原生体验',
    tagEn: 'Native UI',
    titleZh: '纯 Jetpack Compose 渲染与息屏低功耗保活',
    titleEn: 'Pure Jetpack Compose & Low-Power Keepalive',
    descZh: '非 WebView / Flutter 嵌套，采用原生 Jetpack Compose 与 Haze GPU 实时毛玻璃底栏，支持 Android 12+ 壁纸动态取色、息屏低功耗后台保活、系统下拉快捷磁贴与主屏开关。',
    descEn: 'Built natively in Jetpack Compose with a GPU-blurred floating glass dock, Material You dynamic color, low-power screen-off keepalive, Quick Settings tile, and home shortcut.',
    doc: './docs/#interface'
  },
  {
    id: 'mobile-mcp',
    tagZh: '远程控制',
    tagEn: 'Remote MCP',
    titleZh: '手机端原生远程 MCP 服务（Tailnet HTTPS）',
    titleEn: 'Mobile Remote MCP over Tailnet HTTPS',
    descZh: '开启本机回环（Termux）或 Tailnet HTTPS 后，可直接通过 Claude Code、Codex 或 OpenClaw 远程排查手机 DNS / 路由问题、测速切节点与回滚快照，默认只读并支持 15 分钟 / 1 小时临时写租约。',
    descEn: 'Expose local loopback or private Tailnet HTTPS so Claude Code, Codex, or OpenClaw can inspect routes, run DNS diagnostics, and roll back changes with read-only defaults and timed write leases.',
    doc: './docs/#agent-mcp'
  },
  {
    id: 'mesh-sync',
    tagZh: '跨端互联',
    tagEn: 'Mesh & Sync',
    titleZh: '内嵌 Tailscale 与跨端模块化 WebDAV 同步',
    titleEn: 'Embedded Tailscale & Modular WebDAV Sync',
    descZh: '内置 Tailscale 节点，不占用额外 VPN 槽位即可访问家中 NAS 与办公机器；通过 AES-256 加密 WebDAV 与桌面端按模块同步订阅、策略组与规则，自动隔离双端专属分流规则。',
    descEn: 'Runs Tailscale inside the same VPN tunnel without conflicting with Android’s single-VPN limit, and syncs encrypted modules seamlessly with Windows and Linux.',
    doc: './docs/#cloud-sync'
  }
]
