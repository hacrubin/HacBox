<div align="center">
  <h1>HacBox</h1>
  <p><strong>现代化跨平台代理客户端 · Rust 原生桌面端（Windows / Linux / macOS）与 Android 原生端</strong></p>
  <p>
    <a href="https://hacrubin.github.io/HacBox/"><img alt="Website" src="https://img.shields.io/badge/Website-HacBox-007AFF?style=flat-square" /></a>
    <a href="https://hacrubin.github.io/HacBox/docs/"><img alt="Docs" src="https://img.shields.io/badge/Docs-使用文档-34C759?style=flat-square" /></a>
    <a href="https://github.com/hacrubin/HacBox/releases"><img alt="Release" src="https://img.shields.io/github/v/release/hacrubin/HacBox?style=flat-square&color=007AFF" /></a>
    <img alt="Platforms" src="https://img.shields.io/badge/Platforms-Android%20%7C%20Windows%20%7C%20Linux%20%7C%20macOS-34C759?style=flat-square" />
    <img alt="Core" src="https://img.shields.io/badge/Core-sing--box-5856D6?style=flat-square" />
    <a href="LICENSE"><img alt="License" src="https://img.shields.io/badge/License-GPL--3.0-orange?style=flat-square" /></a>
    <!-- ALL-CONTRIBUTORS-BADGE:START - Do not remove or modify this section -->
    <a href="#contributors"><img alt="Contributors" src="https://img.shields.io/badge/Contributors-22-007AFF?style=flat-square" /></a>
    <!-- ALL-CONTRIBUTORS-BADGE:END -->
  </p>
  <p>
    <strong>简体中文</strong> &nbsp;|&nbsp; <a href="README.en.md">English</a> &nbsp;|&nbsp; <a href="https://hacrubin.github.io/HacBox/">项目主页</a> &nbsp;|&nbsp; <a href="https://hacrubin.github.io/HacBox/docs/">使用文档</a>
  </p>
</div>

<p align="center">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="site/shots/landmark-dark.webp" />
    <source media="(prefers-color-scheme: light)" srcset="site/shots/landmark-light.webp" />
    <img src="site/shots/landmark-light.webp" alt="HacBox 桌面端地标全景界面预览" width="74%" />
  </picture>
  &nbsp;
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="site/shots/android-landmark-dark.webp" />
    <source media="(prefers-color-scheme: light)" srcset="site/shots/android-landmark-light.webp" />
    <img src="site/shots/android-landmark-light.webp" alt="HacBox Android 端地标全景界面预览" width="22%" />
  </picture>
</p>

**HacBox** 是一款基于 **sing-box** 内核打造的现代跨平台代理客户端：桌面端采用纯 Rust 原生架构（基于 `Rune` 渲染，无 Electron / WebView 额外开销），移动端采用 Jetpack Compose 原生构建，在 **Android**、**Windows**、**Linux** 与 **macOS** 上提供简洁、统一、顺滑、低占用的使用体验。

---

## 核心特性

### 现代统一的跨平台原生界面
- **纯 Rust 原生桌面端**：告别浏览器内核体积与内存负担，冷启动迅速、常驻内存更低，支持 GPU 原生渲染与软件兜底自动切换。
- **四套主页样式（默认「地标全景」）**：全平台提供 **地标全景**（按当前出口地区呈现对应城市天际线）、**经典卡片**、**沉浸聚光** 与 **极简列表** 四套主页风格，可在仪表盘右上角一键切换。
- **主题与多语言**：内置浅色、深色、OLED 纯黑三种主题，提供 8 套精选强调色（Android 支持动态取色）；内置简体中文、繁體中文、English，默认跟随系统自动切换。

### 丰富的协议、订阅与 DNS 容灾
- **全面协议支持**：支持 `VLESS`、`VLESS Encryption`、`VMess`、`Shadowsocks`、`ShadowsocksR`、`Trojan`、`Hysteria`、`Hysteria2`、`Hysteria2 Realm`、`TUIC`、`NaiveProxy`、`MASQUE`、`Mieru`、`TrustTunnel`、`Juicity`、`WireGuard`、`AmneziaWG`、`OpenVPN`、`OpenConnect`、`AnyTLS`、`ShadowTLS`、`SSH`、`Snell`、`SOCKS4/4a/5`、`HTTP`、自定义配置以及可视化 **链式代理**；支持 `XHTTP (SplitHTTP)`（含独立下行与 `xmux`）、`WebSocket Early Data`、`gRPC`、`HTTPUpgrade`、`REALITY`、`uTLS`、`ECH` 与多路复用。
- **Shadowsocks 插件**：支持 `obfs`、`v2ray-plugin`、`shadow-tls`（v1–v3）、`gost-plugin`（WebSocket、TLS、SMux）和 `restls`。
- **多 DoH 服务器容灾**：全端支持为节点保留多个 DoH 服务器，主服务器异常或响应偏慢时自动切换备用，不降级为明文 DNS。
- **多格式订阅与扫码导入**：支持单条/批量分享链接、扫码导入（相机、相册、拖拽图片或粘贴截图）、Base64 订阅、Clash / Mihomo YAML、sing-box JSON、TrustTunnel 官方二维码/订阅及 OpenVPN `.ovpn` 配置；提供「仅导入节点」与「完整配置导入」双模式，支持流量/到期展示与定时自动更新。
- **全局配置覆写**：支持自定义注入节点、前后置分流规则、静态 Hosts 与 DNS 覆写，订阅更新后自动保留个人配置。

### 节点模式、策略组与多平台流量接管
- **节点模式与策略组模式**：默认提供原生 sing-box 单出口「节点模式」，并支持按需切换多出口「策略组模式」（手动选择 / 自动优选 / 故障转移），支持订阅级私有策略组隔离与全局组联动。
- **多方案路由与规则集管理**：支持创建与切换多套路由方案并按订阅独立绑定；支持管理内置与自定义规则集（添加、更新、删除），以及按域名、IP、端口与应用/进程自定义分流规则。
- **多平台流量接管**：
  - **Windows**：支持系统代理、无需虚拟网卡的 **按应用透明代理（WinDivert）**（内置常用应用包、进程/路径多方式选择与开发工具一键代理同步，休眠唤醒与切网自动恢复），以及支持分应用过滤的 **TUN 模式**。
  - **Linux**：支持系统代理、**按应用透明代理** 与 **TUN 模式**。
  - **macOS** 支持系统代理、本地 HTTP / SOCKS 混合端口、按进程分流和开发工具代理。[网络后台服务](docs/macos.md)为 **TUN 模式**提供权限，也能减少切换系统代理时的授权提示。
  - **Android**：支持 **VPN (TUN)**（Wi-Fi 与移动网络无感切换、自适应 IPv6）、**分应用代理**（绕过 / 仅代理双模式独立持久化）、本地混合代理、主屏快捷开关与系统快捷设置磁贴。

### 内嵌 Tailscale、AI Agent 原生接入（CLI / MCP）与模块化云同步
- **内嵌 Tailscale 组网**：在代理内核中直接集成 Tailscale，支持一键查看在线设备、切换 Exit Node、MagicDNS 解析与节点延迟探测，无需额外常驻客户端。
- **AI Agent 原生接入（CLI 与 MCP）**：桌面端提供独立命令行工具 `hacbox-cli` 与本地 stdio MCP；桌面端与 Android 均支持基于本机或 Tailscale Tailnet / Funnel HTTPS 的远程 MCP 服务（默认关闭，支持只读模式、临时写入授权租约、操作审计与快照一键回滚），详见 [Agent 接入指南](docs/agent-setup.md) 与 [MCP 动作矩阵](docs/mcp-actions.md)。
- **模块化 WebDAV 云同步**：支持坚果云、Nextcloud、Alist 等标准 WebDAV 服务，按 7 个独立模块（订阅、策略组、路由、规则集、代理网络、分应用、外观）选择性上传与恢复，可选 **AES-256 端到端加密**。
  首次推送新版加密备份前，请先升级所有同步设备。新版可以读取旧备份，旧版无法读取带 `aadVersion: 1` 的新加密备份。
- **流量统计、轻量模式与外部控制**：支持今日 / 7 天 / 30 天代理与直连流量趋势及应用/域名/节点排行；桌面端支持窗口隐藏后自动进入「保留托盘」或「仅保留内核」轻量模式；按需开启 Clash API / sing-box API 与内置 **sing-box 仪表板**。

---

## 节点模式与策略组模式

HacBox 提供两种代理模式，可在设置中随时切换：

| 模式 | 代理出口数量 | 适用场景 |
| :--- | :--- | :--- |
| **节点模式** | **单一出口**（仅当前选中的 1 个节点） | 简单直接，所有需要走代理的流量统一经由同一节点转发 |
| **策略组模式** | **同时多个出口**（可并存多个策略组） | 按地区或用途同时维护多个代理出口（如主出口、日本流媒体、美国 AI 服务等），配合路由规则实现精细分流 |

### 如何实现不同应用走不同出口

只需开启 **策略组模式**，再将指定应用的路由规则指向对应策略组即可同时让不同应用走不同地区出口：

1. **开启策略组模式**
   - **Android**：进入「设置 → 入站设置 → 代理模式」，选择 **策略组模式**。
   - **Windows / Linux / macOS**：进入「设置 → 系统集成 → 代理模式」，切换为 **策略组**。
2. **新建专用出口策略组**
   - 进入「代理」（桌面端「代理节点」）页，点击 **新建策略组**（例如创建 `日本出口`、`美国出口`），勾选所需节点或填写地区筛选条件，选择手动选择 / 自动优选 / 故障转移模式并选定出口节点。
3. **为应用添加分流规则**
   - 确认首页出站模式为 **规则**，进入「工具 → 路由」点击新建规则：
     - 在 **选择应用** 中勾选目标应用（Android 按已安装应用选择；Windows / Linux / macOS 可按已安装应用、运行中进程或进程路径正则匹配）；
     - 将 **出站动作 / 目标出站** 设为刚创建的策略组（如 `日本出口`）；
     - 保持该条规则位于更宽泛的通用规则上方（规则按自上而下顺序匹配）；也可直接在「编辑策略组 → 关联路由规则」中快速批量勾选。
4. **确认流量接管方式**
   - **Android**：保持默认的 **VPN (TUN)** 模式，且不要在「分应用代理」中绕过该应用。
   - **Windows / Linux**：开启 **透明代理**（勾选对应应用/进程）或开启 **TUN 模式**。
   - **macOS** 可直接开启系统代理，或在目标应用中填写 `127.0.0.1` 和混合代理端口。需要 TUN 或希望避免反复授权时，先断开连接，再进入“设置 → 系统与性能 → 网络后台服务”，点击“安装并授权”或“重新授权”。

> **提示**：切回首页仪表盘后，点击顶部策略组名称即可在多个策略组间快速切换查看各自的出口 IP 与城市地标；不同订阅还支持在编辑订阅时绑定各自独立的「路由方案」。完整图文教程请参阅 [HacBox 使用文档](https://hacrubin.github.io/HacBox/docs/)。

---

## 下载安装

请前往 [GitHub Releases](https://github.com/hacrubin/HacBox/releases) 页面下载对应平台的安装包，或访问 [HacBox 项目主页](https://hacrubin.github.io/HacBox/) 浏览功能预览、使用文档与更新日志：

| 平台 | 安装包 | 说明 |
| :--- | :--- | :--- |
| **Android** | `HacBox-v*-arm64-v8a.apk` | 支持 Android 8.0 及以上系统 |
| **Windows** | `HacBox-v*-win-x64.msi` / `.zip` | 支持 Windows 10 / 11 (x64)，提供 MSI 安装包与便携 ZIP，支持应用内原地更新 |
| **Linux** | `HacBox-v*-linux-x64.AppImage` / `.deb` / `.tar.gz` | 支持主流 Linux x64 发行版 |
| **macOS（预览）** | [从源码构建](docs/macos.md) | macOS 13 及以上，仅支持 Apple Silicon（ARM64），提供 ZIP 和 DMG |

---

<a id="contributors"></a>

## 贡献者

感谢以下通过文档改进、问题反馈与功能建议帮助 HacBox 不断完善的社区贡献者，欢迎任何形式的参与与反馈。

<!-- ALL-CONTRIBUTORS-LIST:START - Do not remove or modify this section -->
<!-- prettier-ignore-start -->
<!-- markdownlint-disable -->
<p align="center">
  <a href="https://github.com/WenSu577" title="WenSu577 - 问题反馈"><img src="docs/contributors/WenSu577.svg" width="94" height="120" alt="WenSu577" /></a><a href="https://github.com/shionryuu" title="shionryuu - 功能建议"><img src="docs/contributors/shionryuu.svg" width="94" height="120" alt="shionryuu" /></a><a href="https://github.com/xmengnet" title="xmengnet - 功能建议"><img src="docs/contributors/xmengnet.svg" width="94" height="120" alt="xmengnet" /></a><a href="https://github.com/sxljj521-pixel" title="故山河万里 (@sxljj521-pixel) - 功能建议"><img src="docs/contributors/sxljj521-pixel.svg" width="94" height="120" alt="故山河万里" /></a><a href="https://github.com/biankobe24" title="biankobe24 - 问题反馈、功能建议"><img src="docs/contributors/biankobe24.svg" width="94" height="120" alt="biankobe24" /></a><a href="https://github.com/Otis0227" title="Otis0227 - 功能建议"><img src="docs/contributors/Otis0227.svg" width="94" height="120" alt="Otis0227" /></a><a href="https://github.com/ads12333" title="gitvip770 (@ads12333) - 问题反馈、功能建议"><img src="docs/contributors/ads12333.svg" width="94" height="120" alt="gitvip770" /></a>
  <br />
  <a href="https://github.com/zhangxuewen1112" title="Ioco (@zhangxuewen1112) - 问题反馈"><img src="docs/contributors/zhangxuewen1112.svg" width="94" height="120" alt="Ioco" /></a><a href="https://github.com/wanwushequ" title="Michael (@wanwushequ) - 问题反馈"><img src="docs/contributors/wanwushequ.svg" width="94" height="120" alt="Michael" /></a><a href="https://github.com/necrosn" title="necrosn - 功能建议"><img src="docs/contributors/necrosn.svg" width="94" height="120" alt="necrosn" /></a><a href="https://github.com/BitComing" title="BitCom (@BitComing) - 问题反馈"><img src="docs/contributors/BitComing.svg" width="94" height="120" alt="BitCom" /></a><a href="https://github.com/THINK37" title="THINK37 - 功能建议"><img src="docs/contributors/THINK37.svg" width="94" height="120" alt="THINK37" /></a><a href="https://github.com/ssgdplw" title="ssgdplw - 功能建议"><img src="docs/contributors/ssgdplw.svg" width="94" height="120" alt="ssgdplw" /></a><a href="https://github.com/85szhrnb" title="85szhrnb - 功能建议"><img src="docs/contributors/85szhrnb.svg" width="94" height="120" alt="85szhrnb" /></a><a href="https://github.com/EhViewer1" title="灰太狼不吃羊 (@EhViewer1) - 问题反馈"><img src="docs/contributors/EhViewer1.svg" width="94" height="120" alt="灰太狼不吃羊" /></a>
  <br />
  <a href="https://github.com/jimmy-yao" title="jimmy-yao - 问题反馈"><img src="docs/contributors/jimmy-yao.svg" width="94" height="120" alt="jimmy-yao" /></a><a href="https://github.com/Jacksmalse" title="Jacksmalse - 功能建议"><img src="docs/contributors/Jacksmalse.svg" width="94" height="120" alt="Jacksmalse" /></a><a href="https://github.com/humuchen" title="humuchen - 功能建议"><img src="docs/contributors/humuchen.svg" width="94" height="120" alt="humuchen" /></a><a href="https://github.com/uni-earth" title="The Earth (@uni-earth) - 问题反馈、功能建议"><img src="docs/contributors/uni-earth.svg" width="94" height="120" alt="The Earth" /></a><a href="https://github.com/RomanusDev" title="RomanusDev - 问题反馈"><img src="docs/contributors/RomanusDev.svg" width="94" height="120" alt="RomanusDev" /></a><a href="https://github.com/Augus1217" title="Augus (@Augus1217) - 文档改进"><img src="docs/contributors/Augus1217.svg" width="94" height="120" alt="Augus" /></a><a href="https://github.com/qianyiqq" title="qianyiqq - 功能建议"><img src="docs/contributors/qianyiqq.svg" width="94" height="120" alt="qianyiqq" /></a>
</p>
<!-- markdownlint-restore -->
<!-- prettier-ignore-end -->
<!-- ALL-CONTRIBUTORS-LIST:END -->

---

## 致谢

HacBox 的构建离不开以下优秀的开源项目与设计参考：

- [SagerNet/sing-box](https://github.com/SagerNet/sing-box) — 现代化通用代理内核
- [SagerNet/sing-box-dashboard](https://github.com/SagerNet/sing-box-dashboard) — 内置 sing-box 仪表板
- [anomalyco/rune](https://github.com/anomalyco/rune) — 纯 Rust 原生桌面端渲染引擎
- [tailscale/tailscale](https://github.com/tailscale/tailscale) — 内嵌 Tailscale 组网能力
- [XTLS/Xray-core](https://github.com/XTLS/Xray-core) — XHTTP (SplitHTTP) 与 VLESS Encryption 协议支持
- [enfein/mieru](https://github.com/enfein/mieru) & [MetaCubeX/amneziawg-go](https://github.com/MetaCubeX/amneziawg-go) — Mieru 与 AmneziaWG 协议支持
- [basil00/WinDivert](https://github.com/basil00/WinDivert) — Windows 按应用透明代理支持
- [throneproj/Throne](https://github.com/throneproj/Throne) — sing-box API 与内置仪表板交互参考
- [mihomo-party-org/clash-party](https://github.com/mihomo-party-org/clash-party) — 桌面端轻量模式参考
- [MatsuriDayo/NekoBoxForAndroid](https://github.com/MatsuriDayo/NekoBoxForAndroid) — 交互工作流与测速设计参考
- [chen08209/FlClash](https://github.com/concord-net/FlClash) — 现代界面与主题配色参考
- [chrisbanes/haze](https://github.com/chrisbanes/haze) — Android 渐进毛玻璃效果组件
- [MetaCubeX/restls-client-go](https://github.com/MetaCubeX/restls-client-go) — Shadowsocks 的 Restls 插件支持
- [MetaCubeX/metacubexd](https://github.com/MetaCubeX/metacubexd) — Clash API 兼容的外部 Web 面板

---

## 开源协议

本项目基于 [GNU General Public License v3.0](LICENSE) 协议开源，并依据 GPL-3.0 第 7 条附带品牌与名称保护声明（详见 [NOTICE](NOTICE)）：

- 任何二次开发或再分发（包括商业分发）均须同样以 GPL-3.0 协议公开完整对应的源代码。
- 未经版权方书面授权，衍生作品或第三方分发不得使用 **HacBox** 名称、官方应用图标/视觉标识，亦不得暗示与官方项目存在关联或背书。
