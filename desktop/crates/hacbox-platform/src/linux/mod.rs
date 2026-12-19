use std::path::{Path, PathBuf};

use crate::target::{CpuArch, DesktopTarget, PlatformKind};
use crate::traits::{AppPaths, AutostartHost, PlatformError, PlatformResult, PrivilegeUiHost};

pub const LINUX_SERVICE_NAME: &str = "hacbox-core.service";
pub const LINUX_INSTALLED_CORE_BIN: &str = "/usr/local/libexec/hacbox/hacbox-core";
pub const LINUX_DESKTOP_ENTRY_NAME: &str = "hacbox.desktop";

/// Resolves canonical Linux XDG paths (`$XDG_CONFIG_HOME/HacBox` or `$HOME/.config/HacBox`),
/// honoring `$APPIMAGE` as the effective executable path when running inside an AppImage.
pub fn resolve_linux_paths(
    xdg_config_home: Option<&Path>,
    home_dir: Option<&Path>,
    appimage_env: Option<&str>,
    current_exe: PathBuf,
    is_packaged: bool,
) -> AppPaths {
    let config_root = xdg_config_home
        .filter(|p| !p.as_os_str().is_empty())
        .map(Path::to_path_buf)
        .or_else(|| home_dir.map(|h| h.join(".config")))
        .unwrap_or_else(|| PathBuf::from("/tmp"));

    let data_dir = config_root.join("HacBox");
    let user_data_dir = data_dir.clone();
    let updates_dir = user_data_dir.join("updates");

    let effective_exe = appimage_env
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(PathBuf::from)
        .unwrap_or_else(|| current_exe.clone());

    let exe_dir = current_exe.parent().unwrap_or_else(|| Path::new("."));
    let core_candidates = if is_packaged {
        vec![
            exe_dir.join("resources").join("bin").join("hacbox-core"),
            exe_dir.join("bin").join("hacbox-core"),
            PathBuf::from("/usr/lib/hacbox/resources/bin/hacbox-core"),
            PathBuf::from(LINUX_INSTALLED_CORE_BIN),
        ]
    } else {
        vec![
            exe_dir.join("resources").join("bin").join("hacbox-core"),
            PathBuf::from("resources").join("bin").join("hacbox-core"),
            PathBuf::from("desktop")
                .join("resources")
                .join("bin")
                .join("hacbox-core"),
        ]
    };
    let core_binary_path = core_candidates
        .iter()
        .find(|p| p.exists())
        .cloned()
        .unwrap_or_else(|| core_candidates[0].clone());

    let ruleset_candidates = if is_packaged {
        vec![
            exe_dir.join("resources").join("rulesets"),
            PathBuf::from("/usr/lib/hacbox/resources/rulesets"),
            PathBuf::from("/usr/local/libexec/hacbox/rulesets"),
        ]
    } else {
        vec![
            exe_dir.join("resources").join("rulesets"),
            PathBuf::from("resources").join("rulesets"),
            PathBuf::from("desktop").join("resources").join("rulesets"),
        ]
    };
    let ruleset_dir = ruleset_candidates
        .iter()
        .find(|p| p.exists())
        .cloned()
        .unwrap_or_else(|| ruleset_candidates[0].clone());

    AppPaths {
        data_dir,
        user_data_dir,
        updates_dir,
        core_binary_path,
        ruleset_dir,
        executable_path: effective_exe,
        is_packaged,
    }
}

pub struct LinuxPrivilegeUiHost {
    pub arch: CpuArch,
}

impl Default for LinuxPrivilegeUiHost {
    fn default() -> Self {
        Self {
            arch: CpuArch::current(),
        }
    }
}

impl PrivilegeUiHost for LinuxPrivilegeUiHost {
    fn platform(&self) -> PlatformKind {
        PlatformKind::Linux
    }

    fn desktop_target(&self) -> DesktopTarget {
        match self.arch {
            CpuArch::Arm64 => DesktopTarget::LinuxArm64,
            CpuArch::X64 => DesktopTarget::LinuxX64,
        }
    }

    fn service_display_name(&self) -> &'static str {
        LINUX_SERVICE_NAME
    }

    fn elevation_mechanism(&self) -> &'static str {
        "systemd + pkexec"
    }

    fn supports_win_bridge(&self) -> bool {
        false
    }

    fn supports_tun_service(&self) -> bool {
        true
    }

    fn requires_user_session_sysproxy(&self) -> bool {
        // Core daemon handles Linux gsettings/kwriteconfig directly (and drops credentials
        // to the desktop user on wake/shutdown when running as root systemd service).
        false
    }
}

/// Basic XDG desktop-file autostart seam (`hacbox-linux-runtime` supplies the full
/// hardened implementation with `$APPIMAGE` preference & Freedesktop `Exec=` escaping).
pub struct LinuxXdgAutostart {
    pub autostart_dir: PathBuf,
    pub exec_line: String,
}

impl LinuxXdgAutostart {
    pub fn desktop_file_path(&self) -> PathBuf {
        self.autostart_dir.join(LINUX_DESKTOP_ENTRY_NAME)
    }
}

impl AutostartHost for LinuxXdgAutostart {
    fn is_enabled(&self) -> PlatformResult<bool> {
        Ok(self.desktop_file_path().is_file())
    }

    fn set_enabled(&self, enabled: bool) -> PlatformResult<bool> {
        self.set_enabled_with_silent(enabled, false)
    }

    fn set_enabled_with_silent(&self, enabled: bool, silent: bool) -> PlatformResult<bool> {
        let path = self.desktop_file_path();
        if !enabled {
            if path.exists() {
                std::fs::remove_file(&path)?;
            }
            return Ok(false);
        }
        if self.exec_line.contains('\0')
            || self.exec_line.contains('\r')
            || self.exec_line.contains('\n')
        {
            return Err(PlatformError::InvalidInput(
                "autostart Exec line contains control characters".into(),
            ));
        }
        std::fs::create_dir_all(&self.autostart_dir)?;
        let exec = if silent {
            format!("{} --silent", self.exec_line)
        } else {
            self.exec_line.clone()
        };
        let content = format!(
            "[Desktop Entry]\nType=Application\nVersion=1.0\nName=HacBox\nExec={exec}\nX-GNOME-Autostart-enabled=true\n"
        );
        std::fs::write(&path, content)?;
        Ok(true)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn prefers_appimage_env_and_xdg_config_home() {
        let paths = resolve_linux_paths(
            Some(Path::new("/home/alice/.custom-config")),
            Some(Path::new("/home/alice")),
            Some("/home/alice/Applications/HacBox.AppImage"),
            PathBuf::from("/tmp/.mount_HacBox123/usr/bin/hacbox"),
            true,
        );
        assert_eq!(
            paths.data_dir,
            PathBuf::from("/home/alice/.custom-config/HacBox")
        );
        assert_eq!(
            paths.executable_path,
            PathBuf::from("/home/alice/Applications/HacBox.AppImage")
        );
    }
}
