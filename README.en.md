<div align="center">
  <h1>HacBox</h1>
  <p><strong>A modern cross-platform proxy client for Android, Windows, and macOS</strong></p>
  <p>
    <a href="https://hacrubin.github.io/HacBox/"><img alt="Website" src="https://img.shields.io/badge/Website-HacBox-007AFF?style=flat-square" /></a>
    <a href="https://github.com/hacrubin/HacBox/releases"><img alt="Release" src="https://img.shields.io/github/v/release/hacrubin/HacBox?style=flat-square&color=007AFF" /></a>
    <img alt="Platforms" src="https://img.shields.io/badge/Platforms-Android%20%7C%20Windows%20%7C%20macOS-34C759?style=flat-square" />
    <img alt="Core" src="https://img.shields.io/badge/Core-sing--box-5856D6?style=flat-square" />
    <a href="LICENSE"><img alt="License" src="https://img.shields.io/badge/License-GPL--3.0-orange?style=flat-square" /></a>
  </p>
  <p>
    <a href="README.md">简体中文</a> &nbsp;|&nbsp; <strong>English</strong> &nbsp;|&nbsp; <a href="https://hacrubin.github.io/HacBox/">Website</a>
  </p>
</div>

<p align="center">
  <img src="docs/preview.png" alt="HacBox Desktop & Android Preview" width="900" />
</p>

**HacBox** is a clean, lightweight, cross-platform proxy client powered by **sing-box**, designed with a cohesive modern interface across **Android**, **Windows**, and **macOS**.

---

## Features

### Modern Cross-Platform Design
- **Clean & Adaptive Interface**: Unified borderless card design with smooth animations, responsive desktop layout, floating translucent navigation on mobile, and a lightweight tray menu.
- **Themes & Personalization**: Light mode, neutral Dark mode, pure black OLED mode, 8 curated accent colors, and system dynamic colors on Android.
- **Multi-Language Support**: Built-in Simplified Chinese, Traditional Chinese, English, and automatic system locale detection.

### Broad Protocol Coverage, Subscriptions & DNS Failover
- **Wide Protocol Support**: Supports `VLESS`, `VLESS Encryption`, `VMess`, `Shadowsocks`, `ShadowsocksR`, `Trojan`, `Hysteria`, `Hysteria2`, `Hysteria2 Realm`, `TUIC`, `NaiveProxy`, `MASQUE`, `Mieru`, `TrustTunnel`, `Juicity`, `WireGuard`, `AmneziaWG`, `OpenVPN`, `OpenConnect`, `AnyTLS`, `ShadowTLS`, `SSH`, `Snell`, `SOCKS4/4a/5`, `HTTP`, custom configurations, and visual **Proxy Chains** — with `XHTTP (SplitHTTP)` (including separate downloads and `xmux`), `WebSocket Early Data`, `gRPC`, `HTTPUpgrade`, `REALITY`, `uTLS`, `ECH`, and `Multiplex`.
- **Shadowsocks plugins** include `obfs`, `v2ray-plugin`, `shadow-tls` (v1–v3), `gost-plugin` (WebSocket, TLS, SMux), and `restls`.
- **Multi-DoH Failover**: Retains multiple DoH servers per node across Android, Windows, and macOS, automatically switching to backups when the primary fails or slows down without falling back to plaintext DNS.
- **Flexible Subscription & QR Import**: Import single or batch share links, QR codes (camera, gallery, drag-and-drop, or clipboard screenshot), Base64 subscriptions, Clash / Mihomo YAML, sing-box JSON, TrustTunnel official QR/subscriptions, and OpenVPN `.ovpn` profiles — supporting node-only and full-config modes, usage/expiry display, and scheduled auto-updates.
- **Global Config Overrides**: Customize injected nodes, prepended/appended routing rules, static hosts, and DNS overrides that persist across subscription updates.

### Policy Groups, Transparent Proxy & Per-App Routing
- **Node Mode & Policy Group Mode**: Switch freely between direct node selection and policy groups (`Manual Select`, `Auto Fastest`, `Fallback`).
- **Smart Split Routing**: Built-in rule presets with one-tap online rule-set updates, plus customizable domain, IP, port, and app/process routing rules.
- **Multi-Platform Traffic Intake**:
  - **Windows**: System Proxy, **Transparent Per-App Proxy** without a virtual network adapter (with curated app bundles, flexible process/path matching, 1-click proxy sync for dev CLI tools, and automatic sleep/network recovery), plus **TUN Mode** with per-app filtering.
  - **Android**: **VPN (TUN)** with seamless Wi-Fi / cellular switching and adaptive IPv6, **Per-App Proxy** (Bypass / Allowlist), Local Mixed Proxy, and a Quick Settings Tile.
  - **macOS**: System Proxy and **TUN Mode** with per-app filtering.

### Lightweight Mode, External Control & Cloud Sync
- **Desktop Lightweight Mode**: Automatically enter **Keep Tray** or **Core Only** mode after hiding the main window to keep background footprint minimal and resume seamlessly when reopened.
- **External Control & Built-in Dashboard**: Off by default; enable Clash API (with custom listen address, port, secret, and panel URL) or sing-box API on demand under Settings, and use the built-in **sing-box Dashboard** directly from Tools.
- **Live Telemetry & Concurrent Latency Testing**: Monitor egress IP and quality rating, live upload/download speed charts, active connections, and logs; test nodes, groups, or policy groups in parallel without interrupting active connections.
- **WebDAV Cross-Platform Sync**: Sync subscriptions, nodes, routing rules, and preferences across Android, Windows, and macOS via any standard WebDAV provider (Nextcloud, Alist, Jianguoyun, etc.) with optional **AES-256 end-to-end encryption**.

---

## Downloads

Download the latest installers and APKs from [GitHub Releases](https://github.com/hacrubin/HacBox/releases), or explore interactive previews and changelogs on the [HacBox Website](https://hacrubin.github.io/HacBox/):

| Platform | Package | Notes |
| :--- | :--- | :--- |
| **Android** | `HacBox-v*-arm64-v8a.apk` | Android 8.0+ (API 26+) |
| **Windows** | `HacBox-v*-win-x64.msi` / `.zip` | Windows 10 / 11 (x64) |
| **macOS** | `HacBox-v*-macos-arm64.dmg` / `x64.dmg` | Apple Silicon & Intel |

> **macOS Tip**: Because release builds are not notarized with a commercial Apple Developer certificate, if macOS reports the app cannot be opened on first launch, run the following command in Terminal after dragging **HacBox** to Applications:
> ```bash
> sudo xattr -rd com.apple.quarantine /Applications/HacBox.app
> ```

---

## Acknowledgements

HacBox builds upon and draws inspiration from the following open-source projects:

- [SagerNet/sing-box](https://github.com/SagerNet/sing-box) — Universal proxy platform core
- [SagerNet/sing-box-dashboard](https://github.com/SagerNet/sing-box-dashboard) — Built-in sing-box dashboard
- [XTLS/Xray-core](https://github.com/XTLS/Xray-core) — XHTTP (SplitHTTP) and VLESS Encryption protocol support
- [enfein/mieru](https://github.com/enfein/mieru) & [MetaCubeX/amneziawg-go](https://github.com/MetaCubeX/amneziawg-go) — Mieru and AmneziaWG protocol support
- [basil00/WinDivert](https://github.com/basil00/WinDivert) — Windows transparent per-app proxy support
- [throneproj/Throne](https://github.com/throneproj/Throne) — sing-box API and built-in dashboard UX inspiration
- [mihomo-party-org/clash-party](https://github.com/mihomo-party-org/clash-party) — Desktop lightweight mode inspiration
- [MatsuriDayo/NekoBoxForAndroid](https://github.com/MatsuriDayo/NekoBoxForAndroid) — Workflow and latency testing inspiration
- [chen08209/FlClash](https://github.com/chen08209/FlClash) — Modern UI and theme design inspiration
- [chrisbanes/haze](https://github.com/chrisbanes/haze) — Progressive frosted glass blur for Jetpack Compose
- [MetaCubeX/restls-client-go](https://github.com/MetaCubeX/restls-client-go) — Restls support for Shadowsocks
- [MetaCubeX/metacubexd](https://github.com/MetaCubeX/metacubexd) — Clash API compatible web dashboard

---

## License

HacBox is open-source software licensed under the [GNU General Public License v3.0](LICENSE), with additional brand and trademark terms pursuant to Section 7 of GPL-3.0 documented in [NOTICE](NOTICE):

- Redistributing or modifying HacBox (including commercial redistribution) requires releasing the complete corresponding source code under GPL-3.0.
- The **HacBox** name, official app icons/logos, and brand identity are not granted for third-party derivative distributions or implied official affiliation without prior written consent.
