use std::path::{Path, PathBuf};
use std::sync::Arc;

use serde::{Deserialize, Serialize};
use thiserror::Error;

use crate::data_dir::DataDirError;
use crate::target::{DesktopTarget, PlatformKind};

#[derive(Debug, Error)]
pub enum PlatformError {
    #[error("operation not supported on {platform:?}: {reason}")]
    Unsupported {
        platform: PlatformKind,
        reason: &'static str,
    },
    #[error("invalid platform input: {0}")]
    InvalidInput(String),
    #[error("{0}")]
    DataDir(#[from] DataDirError),
    #[error("i/o error: {0}")]
    Io(#[from] std::io::Error),
    #[error("the HacBox login item is already used by another installation or application")]
    LoginItemConflict,
    #[error("{0}")]
    Other(String),
}

pub type PlatformResult<T> = Result<T, PlatformError>;

/// Canonical filesystem paths for the HacBox desktop application.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct AppPaths {
    /// Core daemon data directory (`%APPDATA%/HacBox`, `$XDG_CONFIG_HOME/HacBox` or `~/Library/Application Support/HacBox`).
    pub data_dir: PathBuf,
    /// Desktop UI user data directory (often same as `data_dir`).
    pub user_data_dir: PathBuf,
    /// Directory storing downloaded update archives, partial files, and `state.json`.
    pub updates_dir: PathBuf,
    /// Path to the bundled or development `hacbox-core` executable.
    pub core_binary_path: PathBuf,
    /// Path to bundled sing-box rule-set assets.
    pub ruleset_dir: PathBuf,
    /// Path to the current desktop executable (or `$APPIMAGE` when running as an AppImage).
    pub executable_path: PathBuf,
    /// Whether the application is running from a packaged installation rather than a dev workspace.
    pub is_packaged: bool,
}

/// High-level proxy verification state reported to the UI and tray.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, Serialize, Deserialize)]
#[serde(rename_all = "SCREAMING_SNAKE_CASE")]
pub enum SystemProxyCheckState {
    Off,
    Checking,
    Active,
    External,
    Failed,
}

/// Platform-owned user-session system proxy host (critical on Windows where
/// `HacBoxCoreService` runs in Session 0 and cannot write interactive HKCU WinINet directly).
pub trait SystemProxyHost: Send + Sync {
    fn state(&self) -> SystemProxyCheckState;
    fn recover_stale(&self);
    fn clear_sync(&self);
}

/// Event-driven OS system proxy change watcher.
///
/// Implementations must be strictly read-only and zero-CPU while idle (e.g.
/// Win32 `RegNotifyChangeKeyValue`, Linux `gsettings monitor` / `inotify` on
/// `kioslaverc`, macOS `SCDynamicStore`). Rapid bursts of OS writes should be
/// coalesced before invoking `on_change`.
pub trait SystemProxyWatcher: Send + Sync {
    fn start(&self, on_change: Arc<dyn Fn() + Send + Sync>) -> PlatformResult<()>;
    fn stop(&self);
}

/// No-op [`SystemProxyWatcher`] fallback for platforms without an active watcher backend.
#[derive(Debug, Default, Clone, Copy)]
pub struct NoopSystemProxyWatcher;

impl SystemProxyWatcher for NoopSystemProxyWatcher {
    fn start(&self, _on_change: Arc<dyn Fn() + Send + Sync>) -> PlatformResult<()> {
        Ok(())
    }

    fn stop(&self) {}
}

/// OS shutdown / logoff session-end watcher (e.g. Win32 `WM_QUERYENDSESSION`/`WM_ENDSESSION`).
pub trait SessionEndHost: Send + Sync {
    /// Starts watching OS session termination. Must NOT perform destructive cleanup
    /// during pre-shutdown query phases (such as `WM_QUERYENDSESSION`); invoke
    /// `on_session_end` synchronously and at most once when termination is confirmed.
    fn start(&self, on_session_end: Arc<dyn Fn() + Send + Sync>) -> PlatformResult<()>;
    fn stop(&self);
}

/// Login autostart integration (Windows `HKCU\...\Run`, Linux XDG `.desktop`, macOS `SMAppService`).
pub trait AutostartHost: Send + Sync {
    fn is_enabled(&self) -> PlatformResult<bool>;
    fn set_enabled(&self, enabled: bool) -> PlatformResult<bool>;

    /// Enables or disables login autostart while explicitly controlling the `--silent` flag.
    fn set_enabled_with_silent(&self, enabled: bool, silent: bool) -> PlatformResult<bool> {
        let _ = silent;
        self.set_enabled(enabled)
    }

    /// Explicit user-initiated toggle of login autostart.
    /// Unlike background sync, platforms may take over an existing login item
    /// that clearly points to another HacBox executable (e.g. a moved portable folder).
    fn set_enabled_by_user(&self, enabled: bool, silent: bool) -> PlatformResult<bool> {
        self.set_enabled_with_silent(enabled, silent)
    }
}

/// Platform-neutral request handed to an `UpdateApplier` once an archive has passed SHA-256 verification.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct UpdateApplyRequest {
    /// The running desktop version, including a possible fourth hotfix component.
    #[serde(skip)]
    pub current_version: String,
    pub package_path: PathBuf,
    #[serde(default)]
    pub sha256: String,
    pub target_version: String,
    pub updates_dir: PathBuf,
    pub data_dir: PathBuf,
    pub executable_path: PathBuf,
    pub core_binary_path: PathBuf,
    pub current_pid: u32,
    pub relaunch_args: Vec<String>,
}

/// Outcome of applying a verified desktop update package.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub enum UpdateApplyOutcome {
    /// Background updater launched; the caller should quit cleanly now.
    RestartRequired,
    /// Automatic replacement is not possible (e.g. non-writable AppImage dir); UI should open/reveal path.
    ManualInstallRequired {
        package_path: PathBuf,
        reason: String,
    },
}

/// Applies a verified downloaded package for the active OS/packaging format.
pub trait UpdateApplier: Send + Sync {
    fn can_auto_apply(&self, package_path: &Path) -> bool;
    fn apply_update(&self, req: &UpdateApplyRequest) -> PlatformResult<UpdateApplyOutcome>;
}

/// Platform capability & UX copy metadata for privilege/TUN/WinBridge UI sections.
pub trait PrivilegeUiHost: Send + Sync {
    fn platform(&self) -> PlatformKind;
    fn desktop_target(&self) -> DesktopTarget;
    fn service_display_name(&self) -> &'static str;
    fn elevation_mechanism(&self) -> &'static str;
    /// Linux also needs the daemon’s runtime probe before exposing the switch.
    fn supports_win_bridge(&self) -> bool;
    fn supports_tun_service(&self) -> bool;
    fn requires_user_session_sysproxy(&self) -> bool;
}

/// Unified platform service facade consumed by `apps/desktop` and upper crates.
pub struct PlatformServices {
    pub platform: PlatformKind,
    pub target: DesktopTarget,
    pub paths: AppPaths,
    pub autostart: Arc<dyn AutostartHost>,
    pub privilege_ui: Arc<dyn PrivilegeUiHost>,
}
