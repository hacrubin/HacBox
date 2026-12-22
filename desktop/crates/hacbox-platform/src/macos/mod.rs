//! Reserved macOS extension seam (`#[cfg(target_os = "macos")]` plug-in point).
//!
//! Upper layers (`hacbox-core-client`, `hacbox-updater`, `hacbox-ui`, `apps/desktop`)
//! interact strictly through the OS-neutral traits in `crate::traits`. Future macOS
//! support can replace these stub implementations with `SMAppService`, `networksetup`
//! / `SystemConfiguration`, `.app` bundle replacement, and `NSApplication` termination
//! hooks without modifying upper-layer state machines.

use std::path::{Path, PathBuf};
use std::sync::Arc;

use crate::target::{CpuArch, DesktopTarget, PlatformKind};
use crate::traits::{
    AppPaths, AutostartHost, PlatformError, PlatformResult, PrivilegeUiHost, SessionEndHost,
    SystemProxyCheckState, SystemProxyHost, SystemProxyWatcher, UpdateApplier, UpdateApplyOutcome,
    UpdateApplyRequest,
};

/// Resolves canonical macOS paths (`~/Library/Application Support/HacBox`).
pub fn resolve_macos_paths(
    home_dir: Option<&Path>,
    exe_path: PathBuf,
    is_packaged: bool,
) -> AppPaths {
    let base = home_dir
        .map(|h| h.join("Library").join("Application Support").join("HacBox"))
        .unwrap_or_else(|| PathBuf::from("/tmp/HacBox"));
    let exe_dir = exe_path.parent().unwrap_or_else(|| Path::new("."));
    AppPaths {
        data_dir: base.clone(),
        user_data_dir: base.clone(),
        updates_dir: base.join("updates"),
        core_binary_path: exe_dir.join("hacbox-core"),
        ruleset_dir: exe_dir.join("rulesets"),
        executable_path: exe_path,
        is_packaged,
    }
}

/// Clean stub implementing all platform traits for future macOS integration.
#[derive(Debug, Clone)]
pub struct MacOsPlatformStub {
    pub arch: CpuArch,
}

impl Default for MacOsPlatformStub {
    fn default() -> Self {
        Self {
            arch: CpuArch::Arm64,
        }
    }
}

impl PrivilegeUiHost for MacOsPlatformStub {
    fn platform(&self) -> PlatformKind {
        PlatformKind::MacOS
    }

    fn desktop_target(&self) -> DesktopTarget {
        match self.arch {
            CpuArch::Arm64 => DesktopTarget::MacOsArm64,
            CpuArch::X64 => DesktopTarget::MacOsX64,
        }
    }

    fn service_display_name(&self) -> &'static str {
        "com.hacrubin.hacbox.core"
    }

    fn elevation_mechanism(&self) -> &'static str {
        "SMAppService / LaunchDaemon (reserved)"
    }

    fn supports_win_bridge(&self) -> bool {
        false
    }

    fn supports_tun_service(&self) -> bool {
        true
    }

    fn requires_user_session_sysproxy(&self) -> bool {
        false
    }
}

impl AutostartHost for MacOsPlatformStub {
    fn is_enabled(&self) -> PlatformResult<bool> {
        Ok(false)
    }

    fn set_enabled(&self, _enabled: bool) -> PlatformResult<bool> {
        Err(PlatformError::Unsupported {
            platform: PlatformKind::MacOS,
            reason: "macOS login item backend is reserved for future implementation",
        })
    }
}

impl SystemProxyHost for MacOsPlatformStub {
    fn state(&self) -> SystemProxyCheckState {
        SystemProxyCheckState::Off
    }

    fn recover_stale(&self) {}

    fn clear_sync(&self) {}
}

impl SystemProxyWatcher for MacOsPlatformStub {
    fn start(&self, _on_change: Arc<dyn Fn() + Send + Sync>) -> PlatformResult<()> {
        Ok(())
    }

    fn stop(&self) {}
}

impl SessionEndHost for MacOsPlatformStub {
    fn start(&self, _on_session_end: Arc<dyn Fn() + Send + Sync>) -> PlatformResult<()> {
        Ok(())
    }

    fn stop(&self) {}
}

impl UpdateApplier for MacOsPlatformStub {
    fn can_auto_apply(&self, _package_path: &Path) -> bool {
        false
    }

    fn apply_update(&self, req: &UpdateApplyRequest) -> PlatformResult<UpdateApplyOutcome> {
        Ok(UpdateApplyOutcome::ManualInstallRequired {
            package_path: req.package_path.clone(),
            reason: "macOS in-place update applier is reserved for future implementation".into(),
        })
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn macos_extension_seam_conforms_to_all_platform_traits() {
        let stub = MacOsPlatformStub::default();
        assert_eq!(stub.platform(), PlatformKind::MacOS);
        assert_eq!(stub.desktop_target(), DesktopTarget::MacOsArm64);
        assert!(!stub.supports_win_bridge());
        assert!(stub.supports_tun_service());
        assert!(!stub.is_enabled().unwrap());
        assert!(matches!(
            stub.set_enabled(true),
            Err(PlatformError::Unsupported {
                platform: PlatformKind::MacOS,
                ..
            })
        ));
        assert_eq!(stub.state(), SystemProxyCheckState::Off);
        SessionEndHost::start(&stub, Arc::new(|| {})).unwrap();
        SessionEndHost::stop(&stub);
        SystemProxyWatcher::start(&stub, Arc::new(|| {})).unwrap();
        SystemProxyWatcher::stop(&stub);

        let paths = resolve_macos_paths(
            Some(Path::new("/Users/alice")),
            PathBuf::from("/Applications/HacBox.app/Contents/MacOS/HacBox"),
            true,
        );
        assert_eq!(
            paths.data_dir,
            PathBuf::from("/Users/alice/Library/Application Support/HacBox")
        );

        let req = UpdateApplyRequest {
            package_path: PathBuf::from("/tmp/HacBox.dmg"),
            target_version: "0.3.1".into(),
            updates_dir: paths.updates_dir.clone(),
            data_dir: paths.data_dir.clone(),
            executable_path: paths.executable_path.clone(),
            core_binary_path: paths.core_binary_path.clone(),
            current_pid: 1,
            relaunch_args: vec!["--show".into()],
        };
        assert!(!stub.can_auto_apply(&req.package_path));
        assert!(matches!(
            stub.apply_update(&req).unwrap(),
            UpdateApplyOutcome::ManualInstallRequired { .. }
        ));
    }
}
