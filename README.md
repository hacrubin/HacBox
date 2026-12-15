<div align="center">
  <h1>HacBox</h1>
  <p><strong>A modern cross-platform proxy client for Android, Windows, and macOS</strong></p>
  <p>
    <a href="https://github.com/hacrubin/HacBox/releases"><img alt="Release" src="https://img.shields.io/github/v/release/hacrubin/HacBox?style=flat-square&color=007AFF" /></a>
    <img alt="Platforms" src="https://img.shields.io/badge/Platforms-Android%20%7C%20Windows%20%7C%20macOS-34C759?style=flat-square" />
    <img alt="Core" src="https://img.shields.io/badge/Core-sing--box-5856D6?style=flat-square" />
    <a href="LICENSE"><img alt="License" src="https://img.shields.io/badge/License-GPL--3.0-orange?style=flat-square" /></a>
  </p>
  <p>
    <strong>English</strong> &nbsp;|&nbsp; <a href="README_ZH.md">简体中文</a>
  </p>
</div>

<p align="center">
  <img src="docs/preview.png" alt="HacBox Desktop & Android Preview" width="900" />
</p>

**HacBox** is a clean, lightweight, cross-platform proxy client powered by **sing-box**, designed with a cohesive modern interface across **Android**, **Windows**, and **macOS**.

---

## Features

### Modern Cross-Platform Design
- **Clean & Adaptive Interface**: Unified card-based design language with smooth animations, responsive desktop layout, and floating translucent navigation on mobile.
- **Themes & Personalization**: Light mode, neutral Dark mode, pure black OLED mode, 8 curated accent colors, and system dynamic colors on Android.
- **Multi-Language Support**: Built-in English, Simplified Chinese, Traditional Chinese, and automatic system locale detection.

### Broad Protocol & Subscription Support
- **Wide Protocol Coverage**: Supports `VLESS`, `VLESS Encryption`, `VMess`, `Shadowsocks`, `ShadowsocksR`, `Trojan`, `Hysteria`, `Hysteria2`, `Hysteria2 Realm`, `TUIC`, `NaiveProxy`, `MASQUE`, `Mieru`, `TrustTunnel`, `Juicity`, `WireGuard`, `AmneziaWG`, `OpenVPN`, `OpenConnect`, `AnyTLS`, `ShadowTLS`, `SSH`, `Snell`, `SOCKS4/4a/5`, `HTTP`, custom configurations, and visual **Proxy Chains** — with `XHTTP (SplitHTTP)` (including separate downloads and `xmux`), `WebSocket Early Data`, `ECH`, and `Multiplex` support.
- **Flexible Subscription & QR Import**: Import single or batch share links, QR codes (camera, photo library, drag-and-drop, or clipboard screenshot), Base64 subscriptions, Clash / Mihomo YAML, sing-box JSON, TrustTunnel official QR/subscriptions, and OpenVPN `.ovpn` profiles — supporting both node-only and full-configuration import modes with traffic usage, expiration info, and customizable scheduled auto-updates.
- **Global Config Overrides**: Customize injected nodes, prepended/appended routing rules, static hosts, and DNS overrides that persist cleanly across subscription updates.

### Policy Groups, Smart Routing & Per-App Proxy
- **Node Mode & Policy Group Mode**: Switch freely between simple direct node selection and flexible policy groups (`Manual Select`, `Auto Fastest`, `Fallback`).
- **Smart Split Routing**: Built-in rule presets with one-tap online rule-set updates, plus customizable domain, IP CIDR, port, and application routing rules.
- **Multi-Mode Traffic Intake**:
  - **Android**: VPN Tunnel with seamless Wi-Fi / cellular network switching and adaptive IPv6 handling, Per-App Proxy (Bypass / Allowlist), Local Proxy, and Quick Settings Tile.
  - **Windows**: System Proxy, Driver-based **Transparent Per-App Proxy** (no virtual network adapter required), and full **TUN Mode** with Per-App filtering.
  - **macOS**: System Proxy and **TUN Mode** with Per-App filtering.

### Real-Time Diagnostics & WebDAV Cloud Sync
- **External control** is available in Settings. Clash API and sing-box API are off by default. Turn either one on to reveal its port, secret and dashboard. Both work on this device while the core is running, even when LAN access is on. Use different ports for the two APIs and the mixed proxy.
  - **Clash API** listens at `http://127.0.0.1:9090` by default. Set the panel URL to the trusted site you open in your browser, such as `https://d.metacubex.one`. Enter the API address and the copied secret in that panel. Choose None to use only native clients.
  - **sing-box API** listens at `127.0.0.1:9091` by default. With **Embedded dashboard** enabled, release builds unpack the bundled `sing-box-dashboard` offline and expose an in-app **sing-box Dashboard** page under **Tools** (auto-connected to your local endpoint and secret). Disable it if you only need raw gRPC.
  - Each API generates its own secret. Select Access secret to copy or change it. The settings stay on this device. The switches leave any API settings in custom JSON intact when off. To switch between nodes in a dashboard, enable Policy mode and use a selector group.
- **Live Dashboard & Telemetry**: Monitor egress IP & network quality, real-time upload/download speed waveforms, active connections, and live logs.
- **Fast Concurrent Latency Testing**: Test individual nodes, groups, or policy groups in parallel without interrupting your active connection.
- **Cross-Platform WebDAV Sync**: Sync your subscriptions, nodes, routing rules, and preferences seamlessly across Android, Windows, and macOS using any WebDAV provider (Nextcloud, Jianguoyun, Alist, etc.) with optional **AES-256 end-to-end encryption**.

---

## Downloads

Download the latest installers and APKs from the [GitHub Releases](https://github.com/hacrubin/HacBox/releases) page:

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

- [SagerNet/sing-box](https://github.com/SagerNet/sing-box) — Universal proxy platform core
- [MatsuriDayo/NekoBoxForAndroid](https://github.com/MatsuriDayo/NekoBoxForAndroid) — Workflow and latency testing inspiration
- [chen08209/FlClash](https://github.com/chen08209/FlClash) — Modern UI and theme design inspiration

---

## License

HacBox is open-source software licensed under the [GNU General Public License v3.0](LICENSE), with additional brand and trademark terms pursuant to Section 7 of GPL-3.0 documented in [NOTICE](NOTICE):

- Redistributing or modifying HacBox (including commercial redistribution) requires releasing the complete corresponding source code under GPL-3.0.
- The **HacBox** name, official app icons/logos, and brand identity are not granted for third-party derivative distributions or implied official affiliation without prior written consent.
