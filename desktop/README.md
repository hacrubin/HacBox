# HacBox Desktop

Rust desktop client for **Windows x64**, **Linux x64** and **macOS (Apple Silicon)**, built on [`anomalyco/rune`](https://github.com/anomalyco/rune) and powered by Go `core-daemon` (`sing-box`).

See the root [README](../README.md) ([English](../README.en.md)) for full features and downloads.

## Workspace Architecture

`desktop/` is a Rust Edition 2024 Cargo workspace (pinned to Rust `1.99.1` via [`rust-toolchain.toml`](./rust-toolchain.toml)):

- `crates/hacbox-platform` — OS capability traits (`AppPaths`, `SystemProxyHost`, `SessionEndHost`, `AutostartHost`, `UpdateApplier`, `PrivilegeUiHost`), release asset classification, and `win32/`, `linux/` and `macos/` backends. The macOS backend resolves bundle paths, monitors the system proxy and manages the login item.
- `crates/hacbox-core-client` — Typed JSON-RPC 2.0 client for `hacbox-core` (loopback TCP, Linux `AF_UNIX` + `SO_PEERCRED`, or stdio child), 80 RPC methods, `SnapshotVersionGuard`, stale-service SHA-256 check, and `stderr` ring buffer.
- `crates/hacbox-win-runtime` — Windows reliability host: hidden `WS_POPUP` `WM_QUERYENDSESSION`/`WM_ENDSESSION` watcher, `UserSessionSysProxy` cross-session orchestration, `LightweightController` (`TRAY`/`CORE`), and zero-UAC `WindowsNativeUpdateApplier` (`HacBox.exe` + `hacbox-core.exe --apply-update`).
- `crates/hacbox-linux-runtime` — Linux reliability host: `$APPIMAGE`-aware XDG autostart, `systemd`/`pkexec` privilege diagnostics, SNI tray host checks, and `.AppImage`/`.deb`/`.tar.gz` update applier.
- `crates/hacbox-updater` — GitHub Pages static manifest (`updates/latest.json`) + GitHub Releases API fallback, proxy-hedged metadata race, resumable downloads, and SHA-256 verification.
- `crates/hacbox-ui` — Rune + `rune-kit` design system: 8 `HACBOX_PALETTES` (Light/Dark/OLED), `ZH_CN`/`ZH_TW`/`EN` i18n, pure-Rust QR decoder (`rqrr` + `image`), panoramic Dashboard landmarks, charts, and reusable widgets.
- `apps/desktop` — `hacbox-desktop` application shell: single-instance lock, native system tray (`Shell_NotifyIcon` / D-Bus SNI / `NSStatusItem`), power/wake hooks, off-thread `RuntimeController`, all 13 screens, and 11 interactive modals.

## Prerequisites

- **Rust `1.99.1`** (`rustfmt`, `clippy`; auto-selected by `desktop/rust-toolchain.toml`)
  - **Linux**: zero `-dev` C headers required to compile (Rune dynamically loads Wayland/XKB/Fontconfig/Vulkan at runtime and speaks D-Bus in pure Rust).
  - **Windows**: MSVC Build Tools (`x86_64-pc-windows-msvc`).
  - **macOS** requires Xcode Command Line Tools and a native Go toolchain with CGO.
- **Go `1.26+`** (to compile `../core-daemon`)
- **Node.js `22+`** *(optional)* — only needed to regenerate icon assets (`node desktop/scripts/generate-icons.mjs`) or fetch offline `sing-box-dashboard` (`node scripts/fetch_singbox_dashboard.mjs`).

## Development & Verification

```bash
cd desktop
bash scripts/sync-rune-patch.sh

# Formatting, lints, and unit + headless Rune UI tests
cargo fmt --all -- --check
cargo clippy --workspace --all-targets -- -D warnings
cargo test --workspace

# Build optimized release-thin binary (low-RAM thin LTO)
cargo build --profile release-thin -p hacbox-desktop

# Run with a separate profile. Leave System Proxy off to preserve host network settings.
cargo run -p hacbox-desktop -- --data-dir /tmp/hacbox-dev
```

## Packaging & Installation

- **Windows x64** (compiles `hacbox-core.exe` + `hacbox-desktop.exe` -> `HacBox.exe`, stages `WinDivert`/rulesets/icons, and installs locally):
  ```powershell
  powershell -ExecutionPolicy Bypass -File .\scripts\install_desktop_win.ps1
  ```
- **Linux x64** (compiles `hacbox-core` + `hacbox-desktop` and builds `.tar.gz`, `.deb`, and `.AppImage` + `.sha256` sidecars in `desktop/dist/`):
  ```bash
  ./scripts/build_desktop_linux.sh
  ```

### macOS

The preview targets macOS 13 or later. Use an Apple Silicon Mac with Xcode Command Line Tools, Git, rustup, Go 1.26, Python 3 and Node.js 22 or later. From the repository root, run

```bash
./scripts/build_desktop_macos.sh
(cd desktop/dist && shasum -a 256 -c ./*-macos-*.sha256)
```

The ARM64 build syncs the pinned Rune checkout and fetches the dashboard if needed. It writes `HacBox-v<version>-macos-arm64.{zip,dmg}` and SHA-256 files to `desktop/dist/`. Open the DMG and drag the complete app to Applications. The GUI, CLI and core live in `Contents/MacOS`, with rulesets, dashboard and notices in `Contents/Resources`.

For a development run, build only the core, sync Rune and use a separate profile. Leave System Proxy off during testing.

```bash
./scripts/build_desktop_macos.sh --core-only
cd desktop
bash scripts/sync-rune-patch.sh
cargo run --locked -p hacbox-desktop -- --data-dir "$(mktemp -d)"
```

On macOS the isolated dashboard disables **System Proxy** and marks it **Isolated**. To use the system proxy, quit the isolated window and open the app normally or run `cargo run --locked -p hacbox-desktop -- --show` from `desktop`. A regular launch reads the default or configured data directory. It does not import the temporary profile automatically.

- Choose **Local Proxy** on the dashboard to copy the HTTP or SOCKS5 address, or enable **System Proxy** for apps that follow macOS preferences. The dashboard uses the same behavior as Windows. Enabling a mode starts the connection. Turning off the last mode stops the local listener. **Disconnect** retains selected modes for the next connection. To use just the local listener, connect with all modes off. The menu bar has separate controls for modes and connection state.
- The [network service](installer/macos/TUN.md) manages **TUN**, temporary DNS and routes, and the **system proxy** for the local core. Disconnect, then approve the service in Settings. Only the service runs as root. Reauthorize after upgrading from a TUN-only service or changing either executable. Without an approved service, the ordinary core can still configure the system proxy and macOS may request authorization. Launching with `--data-dir` isolates the desktop from system proxy changes, service installation and tool configuration.
- For **proxy recovery**, the service keeps a private journal under `/private/var/db/com.hacrubin.hacbox.network/`. It restores owned settings by network service ID on disconnect, XPC invalidation or relaunch after a crash. User edits are preserved. Direct changes use `~/Library/Application Support/HacBox/macos-proxy.json` across profiles. Reopening the app retries direct recovery once the old port is inactive. To retry after quitting, run `/Applications/HacBox.app/Contents/MacOS/hacbox-core --recover-sysproxy`. Include the original `--data-dir` to recover an older record in a custom directory.
- Process rules match a process name, path or app bundle for traffic reaching the core. Settings can configure and restore Git, npm, pip and Cargo proxy entries in the current user's home.
- Set **login preferences** on the installed app and approve the background item when prompted. **In-place updates** use the ARM64 ZIP and the SHA-256 from the release feed or GitHub. The updater verifies the bundle, swaps it in a writable installation directory and rolls back on launch failure or early exit. If the download is a DMG or the directory is read-only, quit HacBox and replace the complete app manually.
- All macOS builds use **ad hoc signatures** for Apple Silicon. No Developer ID, provisioning profile or notarization credentials are required. macOS may warn on first launch. Download from a trusted release and verify its checksum. The transparent proxy Network Extension requires separate Apple authorization and is excluded from the app. See the [build and acceptance guide](../docs/macos.md) and [NOTICE](../NOTICE).
- The [macOS Desktop workflow](../.github/workflows/macos.yml) runs the Go and Rust suites and checks minimum OS versions. Run `./scripts/test_macos_distribution.sh desktop/dist/*-macos-arm64.zip` from the repository root to reproduce its package checks. These verify local signatures and checksums, compare the ZIP and DMG, exercise upgrade and rollback on a disposable app, launch the app and CLI, reconnect to a background core, and test HTTP and SOCKS5 with local TCP and UDP servers.
- Ordinary checks do not publish packages. The desktop release workflow stages the ARM64 ZIP and DMG when maintainers select `macos` or `all`. In automatic mode, add `macos` or `darwin` to `release-notes/<tag>.platforms` to opt in. The `all` hint also includes macOS.
