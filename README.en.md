<div align="center">
  <h1>HacBox</h1>
  <p><strong>A modern cross-platform proxy client — Pure-Rust Native Desktop (Windows / Linux) &amp; Android</strong></p>
  <p>
    <a href="https://hacrubin.github.io/HacBox/"><img alt="Website" src="https://img.shields.io/badge/Website-HacBox-007AFF?style=flat-square" /></a>
    <a href="https://hacrubin.github.io/HacBox/docs/"><img alt="Docs" src="https://img.shields.io/badge/Docs-User%20Guide-34C759?style=flat-square" /></a>
    <a href="https://github.com/hacrubin/HacBox/releases"><img alt="Release" src="https://img.shields.io/github/v/release/hacrubin/HacBox?style=flat-square&color=007AFF" /></a>
    <img alt="Platforms" src="https://img.shields.io/badge/Platforms-Android%20%7C%20Windows%20%7C%20Linux-34C759?style=flat-square" />
    <img alt="Core" src="https://img.shields.io/badge/Core-sing--box-5856D6?style=flat-square" />
    <a href="LICENSE"><img alt="License" src="https://img.shields.io/badge/License-GPL--3.0-orange?style=flat-square" /></a>
    <!-- ALL-CONTRIBUTORS-BADGE:START - Do not remove or modify this section -->
<a href="#contributors"><img alt="All Contributors" src="https://img.shields.io/badge/All%20Contributors-10-007AFF?style=flat-square" /></a>
<!-- ALL-CONTRIBUTORS-BADGE:END -->
  </p>
  <p>
    <a href="README.md">简体中文</a> &nbsp;|&nbsp; <strong>English</strong> &nbsp;|&nbsp; <a href="https://hacrubin.github.io/HacBox/">Website</a> &nbsp;|&nbsp; <a href="https://hacrubin.github.io/HacBox/docs/">Docs</a>
  </p>
</div>

<p align="center">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="site/shots/landmark-dark.webp" />
    <source media="(prefers-color-scheme: light)" srcset="site/shots/landmark-light.webp" />
    <img src="site/shots/landmark-light.webp" alt="HacBox Desktop Landmark Dashboard Preview" width="74%" />
  </picture>
  &nbsp;
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="site/shots/android-landmark-dark.webp" />
    <source media="(prefers-color-scheme: light)" srcset="site/shots/android-landmark-light.webp" />
    <img src="site/shots/android-landmark-light.webp" alt="HacBox Android Landmark Dashboard Preview" width="22%" />
  </picture>
</p>

**HacBox** is a clean, lightweight, cross-platform proxy client powered by **sing-box** — built with a **pure-Rust native desktop shell** (`Rune`, zero Electron or WebView overhead) and a native **Jetpack Compose** Android app to deliver a cohesive, fast, low-memory experience across **Android**, **Windows**, and **Linux**.

---

## Features

### Modern Native Cross-Platform Design
- **Pure-Rust Native Desktop**: No bundled browser engine — instant cold startup, minimal background RAM footprint, and native GPU rendering with automatic software fallback.
- **Four Curated Home Styles (Landmark Default)**: Switch right from the dashboard header between **Landmark** (city skylines tailored to your active exit region), **Classic Cards**, **Focus Prism**, and **Minimal List** across mobile and desktop.
- **Themes & Localization**: Light, neutral Dark, and pure-black OLED themes with 8 curated accent colors (plus system dynamic colors on Android), and built-in Simplified Chinese, Traditional Chinese, and English localization.

### Broad Protocol Coverage, Subscriptions & DNS Failover
- **Wide Protocol Support**: Supports `VLESS`, `VLESS Encryption`, `VMess`, `Shadowsocks`, `ShadowsocksR`, `Trojan`, `Hysteria`, `Hysteria2`, `Hysteria2 Realm`, `TUIC`, `NaiveProxy`, `MASQUE`, `Mieru`, `TrustTunnel`, `Juicity`, `WireGuard`, `AmneziaWG`, `OpenVPN`, `OpenConnect`, `AnyTLS`, `ShadowTLS`, `SSH`, `Snell`, `SOCKS4/4a/5`, `HTTP`, custom configurations, and visual **Proxy Chains** — with `XHTTP (SplitHTTP)` (including separate downloads and `xmux`), `WebSocket Early Data`, `gRPC`, `HTTPUpgrade`, `REALITY`, `uTLS`, `ECH`, and `Multiplex`.
- **Shadowsocks Plugins**: Supports `obfs`, `v2ray-plugin`, `shadow-tls` (v1–v3), `gost-plugin` (WebSocket, TLS, SMux), and `restls`.
- **Multi-DoH Failover**: Retains multiple DoH servers per node across Android, Windows, and Linux, automatically failing over to backups without falling back to plaintext DNS.
- **Flexible Subscription & QR Import**: Import single or batch share links, QR codes (camera, gallery, drag-and-drop, or clipboard screenshot), Base64 subscriptions, Clash / Mihomo YAML, sing-box JSON, TrustTunnel official QR/subscriptions, and OpenVPN `.ovpn` profiles — supporting node-only and full-config modes, usage/expiry display, and scheduled auto-updates.
- **Global Config Overrides**: Customize injected nodes, prepended/appended routing rules, static hosts, and DNS overrides that persist across subscription updates.

### Node Mode, Policy Groups & Per-App Traffic Control
- **Node Mode & Policy Group Mode**: Built around native sing-box single-exit **Nodes** mode by default, with optional multi-exit **Policy Groups** mode (`Manual Select`, `Auto Fastest`, `Fallback`) and subscription-scoped private policy group isolation.
- **Routing Profiles & Rule-Set Management**: Create and switch multiple routing profiles (with optional per-subscription binding), manage built-in and custom rule sets (add, update, delete), and define custom domain, IP, port, and app/process rules.
- **Multi-Platform Traffic Intake**:
  - **Windows**: System Proxy, **Transparent Per-App Proxy (WinDivert)** without a virtual network adapter (with curated app bundles, flexible process/path matching, 1-click proxy sync for dev CLI tools, and automatic sleep/network recovery), plus **TUN Mode** with per-app filtering.
  - **Linux**: System Proxy, **Transparent Per-App Proxy**, and **TUN Mode**.
  - **Android**: **VPN (TUN)** with seamless Wi-Fi / cellular switching and adaptive IPv6, **Per-App Proxy** (Bypass / Allowlist lists persisted independently), Local Mixed Proxy, Home Screen Shortcut toggle, and a Quick Settings Tile.

### Embedded Tailscale, AI Agent Integration (CLI / MCP) & Modular Cloud Sync
- **Embedded Tailscale**: Built directly into the proxy core with live peer inspection, Exit Node switching, MagicDNS, and peer latency probing — no extra daemon required.
- **AI Agent Native Integration (CLI & MCP)**: Desktop ships a standalone `hacbox-cli` and local stdio MCP server; both desktop and Android support Remote HTTPS MCP over localhost or Tailscale Tailnet / Funnel (off by default, with read-only / temporary write-lease controls, audit log, and 1-click snapshot rollback). See [Agent Setup Guide](docs/agent-setup.md) and [MCP Actions Matrix](docs/mcp-actions.md).
- **Modular WebDAV Cloud Sync**: Sync across Android, Windows, and Linux via standard WebDAV (Nextcloud, Alist, Jianguoyun, etc.) with 7 independently selectable modules and optional **AES-256 end-to-end encryption**.
  Upgrade every device before pushing an encrypted backup. Updated clients can read older backups. Older clients cannot read new encrypted backups with `aadVersion: 1`.
- **Traffic Analytics, Lightweight Mode & External Control**: Track proxy vs. direct traffic over Today / 7 Days / 30 Days with App, Domain, and Node rankings; automatic **Keep Tray** or **Core Only** desktop lightweight mode; opt-in Clash API / sing-box API and built-in **sing-box Dashboard**.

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
   - **Windows / Linux**: Go to **Settings → System Integration → Proxy Mode** and switch to **Policy**.
2. **Create Dedicated Exit Policy Groups**
   - Open **Proxies**, tap **New Policy Group** (for example, `Japan Exit` or `US Exit`), pick candidate nodes or set regional filter rules (`Manual`, `Auto`, or `Fallback`), and choose the exit node.
3. **Add Per-App Routing Rules**
   - Make sure the dashboard outbound mode is set to **Rule**, then go to **Tools → Routing** and create a new rule:
     - Tap **Pick Apps / Select Apps** to select the target app(s) (installed apps on Android; installed apps, running processes, or process path regex on Windows / Linux).
     - Set **Outbound** to the policy group you just created (e.g., `Japan Exit`).
     - Place the rule above broader fallback rules (rules evaluate top to bottom). You can also batch-bind rules directly inside **Edit Group → Bound Rules**.
4. **Ensure Traffic Intake Captures the App**
   - **Android**: Use **VPN (TUN)** mode and make sure the app is not bypassed under **Per-App Proxy**.
   - **Windows / Linux**: Enable **Transparent Proxy** (with the app/process selected) or **TUN Mode**.

> **Tip**: Back on the Dashboard, tap the policy group title at the top to switch between groups and inspect each exit's live IP and city landmark. You can also bind separate **Routing Profiles** to individual subscriptions when editing a subscription. See the full [HacBox User Guide](https://hacrubin.github.io/HacBox/docs/) for detailed walkthroughs.

---

## Downloads

Download the latest packages and APKs from [GitHub Releases](https://github.com/hacrubin/HacBox/releases), or visit the [HacBox Website](https://hacrubin.github.io/HacBox/) for interactive previews, documentation, and changelogs:

| Platform | Package | Notes |
| :--- | :--- | :--- |
| **Android** | `HacBox-v*-arm64-v8a.apk` | Android 8.0+ (API 26+) |
| **Windows** | `HacBox-v*-win-x64.msi` / `.zip` | Windows 10 / 11 (x64), MSI installer & portable ZIP with in-app updates |
| **Linux** | `HacBox-v*-linux-x64.AppImage` / `.deb` / `.tar.gz` | Linux x64 distributions |

---

## Contributors

Thanks goes to these wonderful people ([emoji key](https://allcontributors.org/en/reference/emoji-key/)):

<!-- ALL-CONTRIBUTORS-LIST:START - Do not remove or modify this section -->
<!-- prettier-ignore-start -->
<!-- markdownlint-disable -->
<table>
  <tbody>
    <tr>
      <td align="center" valign="top" width="20%"><a href="https://github.com/WenSu577"><img src="https://avatars.githubusercontent.com/u/57711961?v=4&size=100" width="100px" height="100px" alt="WenSu577"/><br /><sub><b>WenSu577</b></sub></a><br /><a href="https://github.com/hacrubin/HacBox/issues?q=author%3AWenSu577" title="Bug reports">🐛</a></td>
      <td align="center" valign="top" width="20%"><a href="https://github.com/shionryuu"><img src="https://avatars.githubusercontent.com/u/8946974?v=4&size=100" width="100px" height="100px" alt="shionryuu"/><br /><sub><b>shionryuu</b></sub></a><br /><a href="#ideas-shionryuu" title="Ideas, Planning, & Feedback">🤔</a></td>
      <td align="center" valign="top" width="20%"><a href="https://github.com/xmengnet"><img src="https://avatars.githubusercontent.com/u/51263043?v=4&size=100" width="100px" height="100px" alt="xmengnet"/><br /><sub><b>xmengnet</b></sub></a><br /><a href="#ideas-xmengnet" title="Ideas, Planning, & Feedback">🤔</a></td>
      <td align="center" valign="top" width="20%"><a href="https://github.com/sxljj521-pixel"><img src="https://avatars.githubusercontent.com/u/271796666?v=4&size=100" width="100px" height="100px" alt="故山河万里"/><br /><sub><b>故山河万里</b></sub></a><br /><a href="#ideas-sxljj521-pixel" title="Ideas, Planning, & Feedback">🤔</a></td>
      <td align="center" valign="top" width="20%"><a href="https://github.com/biankobe24"><img src="https://avatars.githubusercontent.com/u/9103468?v=4&size=100" width="100px" height="100px" alt="biankobe24"/><br /><sub><b>biankobe24</b></sub></a><br /><a href="https://github.com/hacrubin/HacBox/issues?q=author%3Abiankobe24" title="Bug reports">🐛</a> <a href="#ideas-biankobe24" title="Ideas, Planning, & Feedback">🤔</a></td>
    </tr>
    <tr>
      <td align="center" valign="top" width="20%"><a href="https://github.com/Otis0227"><img src="https://avatars.githubusercontent.com/u/106000651?v=4&size=100" width="100px" height="100px" alt="Otis0227"/><br /><sub><b>Otis0227</b></sub></a><br /><a href="#ideas-Otis0227" title="Ideas, Planning, & Feedback">🤔</a></td>
      <td align="center" valign="top" width="20%"><a href="https://github.com/ads12333"><img src="https://avatars.githubusercontent.com/u/195622540?v=4&size=100" width="100px" height="100px" alt="gitvip770"/><br /><sub><b>gitvip770</b></sub></a><br /><a href="https://github.com/hacrubin/HacBox/issues?q=author%3Aads12333" title="Bug reports">🐛</a> <a href="#ideas-ads12333" title="Ideas, Planning, & Feedback">🤔</a></td>
      <td align="center" valign="top" width="20%"><a href="https://github.com/zhangxuewen1112"><img src="https://avatars.githubusercontent.com/u/33448454?v=4&size=100" width="100px" height="100px" alt="Ioco"/><br /><sub><b>Ioco</b></sub></a><br /><a href="https://github.com/hacrubin/HacBox/issues/9" title="Bug reports">🐛</a></td>
      <td align="center" valign="top" width="20%"><a href="https://github.com/wanwushequ"><img src="https://avatars.githubusercontent.com/u/233606456?v=4&size=100" width="100px" height="100px" alt="Michael"/><br /><sub><b>Michael</b></sub></a><br /><a href="https://github.com/hacrubin/HacBox/issues?q=author%3Awanwushequ" title="Bug reports">🐛</a></td>
      <td align="center" valign="top" width="20%"><a href="https://github.com/necrosn"><img src="https://avatars.githubusercontent.com/u/72331367?v=4&size=100" width="100px" height="100px" alt="necrosn"/><br /><sub><b>necrosn</b></sub></a><br /><a href="#ideas-necrosn" title="Ideas, Planning, & Feedback">🤔</a></td>
    </tr>
  </tbody>
</table>

<!-- markdownlint-restore -->
<!-- prettier-ignore-end -->

<!-- ALL-CONTRIBUTORS-LIST:END -->

This project follows the [all-contributors](https://github.com/all-contributors/allcontributors.org) specification. Contributions of any kind are welcome!

---

## Acknowledgements

HacBox builds upon and draws inspiration from the following open-source projects:

- [SagerNet/sing-box](https://github.com/SagerNet/sing-box) — Universal proxy platform core
- [SagerNet/sing-box-dashboard](https://github.com/SagerNet/sing-box-dashboard) — Built-in sing-box dashboard
- [anomalyco/rune](https://github.com/anomalyco/rune) — Pure-Rust native desktop UI runtime
- [tailscale/tailscale](https://github.com/tailscale/tailscale) — Embedded Tailscale networking
- [XTLS/Xray-core](https://github.com/XTLS/Xray-core) — XHTTP (SplitHTTP) and VLESS Encryption protocol support
- [enfein/mieru](https://github.com/enfein/mieru) & [MetaCubeX/amneziawg-go](https://github.com/MetaCubeX/amneziawg-go) — Mieru and AmneziaWG protocol support
- [basil00/WinDivert](https://github.com/basil00/WinDivert) — Windows transparent per-app proxy support
- [throneproj/Throne](https://github.com/throneproj/Throne) — sing-box API and built-in dashboard UX inspiration
- [mihomo-party-org/clash-party](https://github.com/mihomo-party-org/clash-party) — Desktop lightweight mode inspiration
- [MatsuriDayo/NekoBoxForAndroid](https://github.com/MatsuriDayo/NekoBoxForAndroid) — Workflow and latency testing inspiration
- [chen08209/FlClash](https://github.com/concord-net/FlClash) — Modern UI and theme design inspiration
- [chrisbanes/haze](https://github.com/chrisbanes/haze) — Progressive frosted glass blur for Jetpack Compose
- [MetaCubeX/restls-client-go](https://github.com/MetaCubeX/restls-client-go) — Restls support for Shadowsocks
- [MetaCubeX/metacubexd](https://github.com/MetaCubeX/metacubexd) — Clash API compatible web dashboard

---

## License

HacBox is open-source software licensed under the [GNU General Public License v3.0](LICENSE), with additional brand and trademark terms pursuant to Section 7 of GPL-3.0 documented in [NOTICE](NOTICE):

- Redistributing or modifying HacBox (including commercial redistribution) requires releasing the complete corresponding source code under GPL-3.0.
- The **HacBox** name, official app icons/logos, and brand identity are not granted for third-party derivative distributions or implied official affiliation without prior written consent.
