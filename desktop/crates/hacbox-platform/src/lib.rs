pub mod data_dir;
pub mod linux;
pub mod local_time;
pub mod macos;
pub mod target;
pub mod traits;
pub mod version;
pub mod win32;

use std::path::PathBuf;
use std::sync::Arc;

pub use data_dir::{
    DATA_DIR_POINTER_FILE, DataDirError, default_os_data_dir, migrate_data_dir_contents,
    path_is_within, paths_equal, read_custom_data_dir, validate_custom_data_dir,
    write_custom_data_dir,
};
pub use local_time::os_local_calendar_from_unix_secs;
pub use target::{CpuArch, DesktopTarget, PlatformKind, classify_desktop_asset_key};
pub use traits::{
    AppPaths, AutostartHost, NoopSystemProxyWatcher, PlatformError, PlatformResult,
    PlatformServices, PrivilegeUiHost, SessionEndHost, SystemProxyCheckState, SystemProxyHost,
    SystemProxyWatcher, UpdateApplier, UpdateApplyOutcome, UpdateApplyRequest,
};
pub use version::{AppVersion, VersionParseError, compare_semver, is_prerelease_tag};

/// Builds the default `PlatformServices` bundle for the active operating system.
pub fn default_platform_services(is_packaged: bool) -> PlatformServices {
    let exe = std::env::current_exe().unwrap_or_else(|_| PathBuf::from("hacbox"));
    match PlatformKind::current() {
        PlatformKind::Windows => {
            let appdata = std::env::var_os("APPDATA").map(PathBuf::from);
            let paths = win32::resolve_windows_paths(appdata.as_deref(), exe.clone(), is_packaged);
            PlatformServices {
                platform: PlatformKind::Windows,
                target: DesktopTarget::current(),
                autostart: Arc::new(win32::WindowsRegistryAutostart::new(
                    paths.executable_path.clone(),
                    false,
                )),
                privilege_ui: Arc::new(win32::WindowsPrivilegeUiHost),
                paths,
            }
        }
        PlatformKind::Linux => {
            let xdg_cfg = std::env::var_os("XDG_CONFIG_HOME").map(PathBuf::from);
            let home = std::env::var_os("HOME").map(PathBuf::from);
            let appimage = std::env::var("APPIMAGE").ok();
            let paths = linux::resolve_linux_paths(
                xdg_cfg.as_deref(),
                home.as_deref(),
                appimage.as_deref(),
                exe,
                is_packaged,
            );
            let autostart_dir = xdg_cfg
                .or_else(|| home.map(|h| h.join(".config")))
                .unwrap_or_else(|| PathBuf::from("/tmp"))
                .join("autostart");
            let exec_line = paths.executable_path.to_string_lossy().into_owned();
            PlatformServices {
                platform: PlatformKind::Linux,
                target: DesktopTarget::current(),
                autostart: Arc::new(linux::LinuxXdgAutostart {
                    autostart_dir,
                    exec_line,
                }),
                privilege_ui: Arc::new(linux::LinuxPrivilegeUiHost::default()),
                paths,
            }
        }
        PlatformKind::MacOS => {
            let home = std::env::var_os("HOME").map(PathBuf::from);
            let paths = macos::resolve_macos_paths(home.as_deref(), exe, is_packaged);
            let stub = Arc::new(macos::MacOsPlatformStub {
                arch: CpuArch::current(),
            });
            PlatformServices {
                platform: PlatformKind::MacOS,
                target: DesktopTarget::current(),
                autostart: stub.clone(),
                privilege_ui: stub,
                paths,
            }
        }
    }
}
