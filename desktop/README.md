# HacBox Desktop

Pure-Rust, GPU-native desktop client for **Windows x64** and **Linux x64** (with a clean extension seam for future macOS support), built on [`anomalyco/rune`](https://github.com/anomalyco/rune) and powered by Go `core-daemon` (`sing-box`).

See the root [README](../README.md) ([English](../README.en.md)) for full features and downloads.

## Workspace Architecture

`desktop/` is a Rust Edition 2024 Cargo workspace (pinned to Rust `1.99.1` via [`rust-toolchain.toml`](./rust-toolchain.toml)):

- `crates/hacbox-platform` — OS capability traits (`AppPaths`, `SystemProxyHost`, `SessionEndHost`, `AutostartHost`, `UpdateApplier`, `PrivilegeUiHost`), release asset classification, and `win32/`, `linux/`, plus reserved `macos/` extension seam.
- `crates/hacbox-core-client` — Typed JSON-RPC 2.0 client for `hacbox-core` (loopback TCP, Linux `AF_UNIX` + `SO_PEERCRED`, or stdio child), 80 RPC methods, `SnapshotVersionGuard`, stale-service SHA-256 check, and `stderr` ring buffer.
- `crates/hacbox-win-runtime` — Windows reliability host: hidden `WS_POPUP` `WM_QUERYENDSESSION`/`WM_ENDSESSION` watcher, `UserSessionSysProxy` cross-session orchestration, `LightweightController` (`TRAY`/`CORE`), and zero-UAC `WindowsNativeUpdateApplier` (`HacBox.exe` + `hacbox-core.exe --apply-update`).
- `crates/hacbox-linux-runtime` — Linux reliability host: `$APPIMAGE`-aware XDG autostart, `systemd`/`pkexec` privilege diagnostics, SNI tray host checks, and `.AppImage`/`.deb`/`.tar.gz` update applier.
- `crates/hacbox-updater` — GitHub Pages static manifest (`updates/latest.json`) + GitHub Releases API fallback, proxy-hedged metadata race, resumable downloads, and SHA-256 verification.
- `crates/hacbox-ui` — Rune + `rune-kit` design system: 8 `HACBOX_PALETTES` (Light/Dark/OLED), `ZH_CN`/`ZH_TW`/`EN` i18n, pure-Rust QR decoder (`rqrr` + `image`), panoramic Dashboard landmarks, charts, and reusable widgets.
- `apps/desktop` — `hacbox-desktop` application shell: single-instance lock, native system tray (`Shell_NotifyIcon` / D-Bus SNI), power/wake hooks, off-thread `RuntimeController`, all 13 screens, and 11 interactive modals.

## Prerequisites

- **Rust `1.99.1`** (`rustfmt`, `clippy`; auto-selected by `desktop/rust-toolchain.toml`)
  - **Linux**: zero `-dev` C headers required to compile (Rune dynamically loads Wayland/XKB/Fontconfig/Vulkan at runtime and speaks D-Bus in pure Rust).
  - **Windows**: MSVC Build Tools (`x86_64-pc-windows-msvc`).
- **Go `1.26+`** (to compile `../core-daemon`)
- **Node.js `22+`** *(optional)* — only needed to regenerate icon assets (`node desktop/scripts/generate-icons.mjs`) or fetch offline `sing-box-dashboard` (`node scripts/fetch_singbox_dashboard.mjs`).

## Development & Verification

```bash
cd desktop

# Formatting, lints, and unit + headless Rune UI tests
cargo fmt --all -- --check
cargo clippy --workspace --all-targets -- -D warnings
cargo test --workspace

# Build optimized release-thin binary (low-RAM thin LTO)
cargo build --profile release-thin -p hacbox-desktop

# Run in isolated test directory (does not touch live proxy/config)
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
