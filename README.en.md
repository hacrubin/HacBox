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
- **Customizable Home Styles (Landmark Default)**: Four curated dashboard layouts across mobile and desktop — **Landmark** (city skylines tailored to your active exit region), **Classic Cards**, **Focus Prism**, and **Minimal List** — switchable right from the dashboard header.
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
- **Node Mode & Policy Group Mode**: Switch freely between single-exit **Nodes** mode and multi-exit **Policy Groups** mode (`Manual Select`, `Auto Fastest`, `Fallback`) — see the guide below.
- **Routing Profiles & Rule-Set Management**: Create and switch multiple routing profiles (with optional per-subscription binding), manage built-in and custom rule sets (add, update, delete), and define custom domain, IP, port, and app/process rules.
- **Multi-Platform Traffic Intake**:
  - **Windows**: System Proxy, **Transparent Per-App Proxy** without a virtual network adapter (with curated app bundles, flexible process/path matching, 1-click proxy sync for dev CLI tools, and automatic sleep/network recovery), plus **TUN Mode** with per-app filtering.
  - **Android**: **VPN (TUN)** with seamless Wi-Fi / cellular switching and adaptive IPv6, **Per-App Proxy** (Bypass / Allowlist lists persisted independently), Local Mixed Proxy, Home Screen Shortcut toggle, and a Quick Settings Tile.
  - **macOS**: System Proxy and **TUN Mode** with per-app filtering.

### Traffic Analytics, Lightweight Mode, External Control & Cloud Sync
- **Time-Range Traffic Analytics**: Track proxy vs. direct traffic over Today / 7 Days / 30 Days with rankings by App, Domain, and Node, traffic scope filters, and low-traffic hiding.
- **Desktop Lightweight Mode**: Automatically enter **Keep Tray** or **Core Only** mode after hiding the main window to keep background footprint minimal and resume seamlessly when reopened.
- **External Control & Built-in Dashboard**: Off by default; enable Clash API (with custom listen address, port, secret, and panel URL) or sing-box API on demand under Settings, and use the built-in **sing-box Dashboard** directly from Tools.
- **Live Telemetry, Concurrent Testing & Update Alerts**: Monitor egress IP and quality rating, live upload/download speed charts, active connections, and logs; test nodes, groups, or policy groups in parallel without interrupting active connections; optional silent startup update check alerts (enabled by default).
- **WebDAV Cross-Platform Sync**: Sync subscriptions, nodes, routing profiles, rules, and preferences across Android, Windows, and macOS via any standard WebDAV provider (Nextcloud, Alist, Jianguoyun, etc.) with optional **AES-256 end-to-end encryption**.

---

## Node Mode vs. Policy Group Mode

HacBox offers two proxy modes that you can switch anytime in Settings:

| Mode | Active Proxy Exits | Best For |
| :--- | :--- | :--- |
| **Nodes Mode** | **Single exit** (one selected node at a time) | Simple everyday use where all proxied traffic leaves through a single node |
| **Policy Group Mode** | **Multiple simultaneous exits** (multiple groups active at once) | Maintaining dedicated regional or service exits (e.g., Main, Japan Streaming, US AI) and routing different apps or domains to different exits simultaneously |

### Routing Different Apps Through Different Exits

Enable **Policy Group Mode** and bind per-app routing rules to dedicated policy groups so different apps use different regional exits at the same time:

1. **Enable Policy Group Mode**
   - **Android**: Go to **Settings → Inbound → Proxy Mode** and choose **Policy Groups**.
   - **Windows / macOS**: Go to **Settings → System Integration → Proxy Mode** and switch to **Policy**.
2. **Create Dedicated Exit Policy Groups**
   - Open **Proxies**, tap **New Policy Group** (for example, `Japan Exit` or `US Exit`), pick candidate nodes or set regional filter rules (`Manual`, `Auto`, or `Fallback`), and choose the exit node.
3. **Add Per-App Routing Rules**
   - Make sure the dashboard outbound mode is set to **Rule**, then go to **Tools → Routing** and create a new rule:
     - Tap **Pick Apps / Select Apps** to select the target app(s) (installed apps on Android; installed apps, running processes, or process path regex on Windows / macOS).
     - Set **Outbound** to the policy group you just created (e.g., `Japan Exit`).
     - Place the rule above broader fallback rules (rules evaluate top to bottom). You can also batch-bind rules directly inside **Edit Group → Bound Rules**.
4. **Ensure Traffic Intake Captures the App**
   - **Android**: Use **VPN (TUN)** mode and make sure the app is not bypassed under **Per-App Proxy**.
   - **Windows**: Enable **Transparent Proxy** (with the app/process selected) or **TUN Mode**.
   - **macOS**: Enable **TUN Mode** (or route the app through System Proxy).

> **Tip**: Back on the Dashboard, tap the policy group title at the top to switch between groups and inspect each exit's live IP and city landmark. You can also bind separate **Routing Profiles** to individual subscriptions when editing a subscription.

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
