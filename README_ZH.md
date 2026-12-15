<div align="center">
  <h1>HacBox</h1>
  <p><strong>现代化跨平台代理客户端 · 支持 Android、Windows 与 macOS</strong></p>
  <p>
    <a href="https://github.com/hacrubin/HacBox/releases"><img alt="Release" src="https://img.shields.io/github/v/release/hacrubin/HacBox?style=flat-square&color=007AFF" /></a>
    <img alt="Platforms" src="https://img.shields.io/badge/Platforms-Android%20%7C%20Windows%20%7C%20macOS-34C759?style=flat-square" />
    <img alt="Core" src="https://img.shields.io/badge/Core-sing--box-5856D6?style=flat-square" />
    <a href="LICENSE"><img alt="License" src="https://img.shields.io/badge/License-GPL--3.0-orange?style=flat-square" /></a>
  </p>
  <p>
    <a href="README.md">English</a> &nbsp;|&nbsp; <strong>简体中文</strong>
  </p>
</div>

<p align="center">
  <img src="docs/preview.png" alt="HacBox 桌面端与移动端界面预览" width="900" />
</p>

**HacBox** 是一款基于 **sing-box** 内核打造的现代跨平台代理客户端，致力于在 **Android**、**Windows** 与 **macOS** 上提供简洁、统一、顺滑的使用体验。

---

## 核心特性

### 现代统一的跨平台界面
- **极简卡片与流畅动效**：统一的无边框圆角卡片布局、自适应宽屏仪表盘与移动端悬浮毛玻璃底栏，操作直观顺手。
- **丰富的主题与外观**：内置浅色、深色、OLED 纯黑三种主题模式，提供 8 套精选强调色，并支持 Android 动态取色。
- **多语言支持**：支持简体中文、繁體中文、English，默认跟随系统语言自动切换。

### 全面的协议与订阅管理
- **丰富协议支持**：支持 `VLESS`、`VLESS Encryption`、`VMess`、`Shadowsocks`、`ShadowsocksR`、`Trojan`、`Hysteria`、`Hysteria2`、`Hysteria2 Realm`、`TUIC`、`NaiveProxy`、`MASQUE`、`Mieru`、`TrustTunnel`、`Juicity`、`WireGuard`、`AmneziaWG`、`OpenVPN`、`OpenConnect`、`AnyTLS`、`ShadowTLS`、`SSH`、`Snell`、`SOCKS4/4a/5`、`HTTP`、自定义配置以及可视化 **链式代理**，并支持 `XHTTP (SplitHTTP)`（含独立下行与 `xmux`）、`WebSocket Early Data`、`ECH` 与多路复用。
- **多格式订阅与扫码导入**：兼容单条/批量分享链接、扫码导入（相机、相册选图、拖入图片或直接粘贴截图）、Base64 订阅、Clash / Mihomo YAML、sing-box JSON、TrustTunnel 官方二维码/订阅及 OpenVPN `.ovpn` 配置；支持「仅导入节点」与「完整配置导入」双模式，自动解析剩余流量与到期时间，支持自定义定时自动更新。
- **全局配置覆写**：支持自定义注入节点、前后置分流规则、静态 Hosts 与 DNS 覆写，订阅刷新后自动保留你的个性化设置。

### 策略组、智能分流与分应用代理
- **节点模式与策略组模式自由切换**：既可直接单选节点，也可开启策略组（手动选择 / 自动优选 / 故障转移）实现按场景自动分流。
- **开箱即用的智能分流**：内置国内外与常用服务分流规则，支持一键在线更新规则集与自定义域名、IP、端口、应用规则。
- **多形态流量接管**：
  - **Android**：VPN 隧道（支持 Wi-Fi / 移动网络无感切换与自适应 IPv6）、分应用代理（绕过 / 仅代理模式）、本地混合代理与系统快捷设置磁贴。
  - **Windows**：系统代理、无需虚拟网卡的 **按应用透明代理**，以及支持分应用过滤的 **TUN 模式**。
  - **macOS**：系统代理与支持分应用过滤的 **TUN 模式**。

### 实时诊断与跨平台云同步
- **外部控制**。在「设置 → 外部控制」中，Clash API 和 sing-box API 默认关闭。开启任一项即可展开对应的端口、访问密钥和面板设置。两个接口可同时开启，随核心启停，均仅监听本机，不受「允许局域网连接」影响。两个接口和混合代理需使用不同端口。
  - **Clash API** 默认监听 `http://127.0.0.1:9090`。在「面板网址」填写浏览器实际打开的可信站点，例如 `https://d.metacubex.one`。进入面板后再填写控制地址和密钥。仅使用原生客户端时可选「不使用」。
  - **sing-box API** 默认监听 `127.0.0.1:9091`。启用「内嵌仪表板」后，发行版会离线解包内置的 `sing-box-dashboard`，并在「工具」页展示自动接入本机地址与密钥的 **sing-box 仪表板** 内嵌页；只用原生 gRPC 时可关闭。
  - 每个接口单独生成密钥，点「访问密钥」可复制或修改。外部控制设置仅保存在本机。关闭开关会保留自定义 JSON 自带的接口配置。如需在面板中切换多个节点，请启用策略组模式并使用手动选择组。
- **可视化网络仪表盘**：实时展示出口 IP 与网络质量、上下行速率波形图、活跃连接列表与实时日志。
- **高速并发测速**：支持单节点、分组及策略组并发测速，测速期间不中断当前网络连接。
- **WebDAV 跨平台云同步**：支持通过坚果云、Nextcloud、Alist 等任意 WebDAV 服务在 Android、Windows 与 macOS 间一键同步订阅、节点、规则与设置，并可选 **AES-256 端到端加密**。

---

## 下载安装

请前往 [GitHub Releases](https://github.com/hacrubin/HacBox/releases) 页面下载对应平台的安装包：

| 平台 | 安装包 | 说明 |
| :--- | :--- | :--- |
| **Android** | `HacBox-v*-arm64-v8a.apk` | 支持 Android 8.0 及以上系统 |
| **Windows** | `HacBox-v*-win-x64.msi` / `.zip` | 支持 Windows 10 / 11 (x64) |
| **macOS** | `HacBox-v*-macos-arm64.dmg` / `x64.dmg` | 支持 Apple Silicon 与 Intel 芯片 |

> **macOS 提示**：由于桌面版未购买商业开发者证书签名，首次打开若提示应用已损坏或无法验证开发者，请将 **HacBox** 拖入「应用程序」后在终端执行：
> ```bash
> sudo xattr -rd com.apple.quarantine /Applications/HacBox.app
> ```

---

## 致谢

- [SagerNet/sing-box](https://github.com/SagerNet/sing-box) — 现代化通用代理内核
- [MatsuriDayo/NekoBoxForAndroid](https://github.com/MatsuriDayo/NekoBoxForAndroid) — 交互工作流与测速设计参考
- [chen08209/FlClash](https://github.com/chen08209/FlClash) — 现代界面与主题配色参考

---

## 开源协议

本项目基于 [GNU General Public License v3.0](LICENSE) 协议开源，并依据 GPL-3.0 第 7 条附带品牌与名称保护声明（详见 [NOTICE](NOTICE)）：

- 任何二次开发或再分发（包括商业分发）均须同样以 GPL-3.0 协议公开完整对应的源代码。
- 未经版权方书面授权，衍生作品或第三方分发不得使用 **HacBox** 名称、官方应用图标/视觉标识，亦不得暗示与官方项目存在关联或背书。
