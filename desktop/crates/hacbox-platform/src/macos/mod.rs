//! macOS app bundle, login item, privileged network services and updates.
//! The Go core coordinates proxy changes with the optional network service.

#[cfg(target_os = "macos")]
mod watcher;
#[cfg(target_os = "macos")]
pub use watcher::MacOsSystemProxyWatcher;
#[cfg(target_os = "macos")]
mod update;

use std::path::{Path, PathBuf};

use crate::{
    AppPaths, AutostartHost, DesktopTarget, PlatformError, PlatformKind, PlatformResult,
    PrivilegeUiHost, UpdateApplier, UpdateApplyOutcome, UpdateApplyRequest,
};

pub fn resolve_macos_paths(
    home_dir: Option<&Path>,
    exe_path: PathBuf,
    is_packaged: bool,
) -> AppPaths {
    let base = home_dir
        .map(Path::to_path_buf)
        .or_else(std::env::home_dir)
        .unwrap_or_else(std::env::temp_dir)
        .join("Library/Application Support/HacBox");
    let bin = exe_path.parent().unwrap_or_else(|| Path::new("."));
    let contents = bin
        .parent()
        .filter(|p| p.ends_with("Contents") && bin.ends_with("MacOS"));
    // Never search the working directory for an executable, including when invoked by the CLI.
    let (core_binary_path, ruleset_dir) = if let Some(contents) = contents {
        (bin.join("hacbox-core"), contents.join("Resources/rulesets"))
    } else if !is_packaged {
        let desktop = Path::new(env!("CARGO_MANIFEST_DIR")).join("../..");
        (
            desktop.join("resources/bin/hacbox-core"),
            desktop.join("../app/src/main/assets/rulesets"),
        )
    } else {
        (bin.join("hacbox-core"), bin.join("rulesets"))
    };
    AppPaths {
        data_dir: base.clone(),
        user_data_dir: base.clone(),
        updates_dir: base.join("updates"),
        core_binary_path,
        ruleset_dir,
        is_packaged: is_packaged || contents.is_some(),
        executable_path: exe_path,
    }
}

#[derive(Debug, Clone, Copy)]
pub struct MacOsHost;

impl PrivilegeUiHost for MacOsHost {
    fn platform(&self) -> PlatformKind {
        PlatformKind::MacOS
    }

    fn desktop_target(&self) -> DesktopTarget {
        DesktopTarget::MacOsArm64
    }

    fn service_display_name(&self) -> &'static str {
        "HacBox"
    }

    fn elevation_mechanism(&self) -> &'static str {
        "launchd"
    }

    fn supports_win_bridge(&self) -> bool {
        false
    }

    fn supports_tun_service(&self) -> bool {
        bundled_component("Library/LaunchServices/hacbox-tun-helper").is_some_and(|p| p.is_file())
    }

    fn requires_user_session_sysproxy(&self) -> bool {
        false
    }
}

fn bundled_component(relative: &str) -> Option<PathBuf> {
    let exe = std::env::current_exe().ok()?;
    let bin = exe.parent()?;
    let contents = bin.parent()?;
    (bin.ends_with("MacOS") && contents.ends_with("Contents")).then(|| contents.join(relative))
}

#[cfg(target_os = "macos")]
fn login_item() -> rune_shell::login_item::LoginItemOptions {
    rune_shell::login_item::LoginItemOptions::new()
        .macos_agent_plist("com.hacrubin.hacbox.login.plist")
}

#[cfg(target_os = "macos")]
impl AutostartHost for MacOsHost {
    fn is_enabled(&self) -> PlatformResult<bool> {
        Ok(rune_shell::login_item::status_with(&login_item()).is_enabled())
    }

    fn set_enabled(&self, enabled: bool) -> PlatformResult<bool> {
        use rune_shell::login_item::{self, LoginItemStatus};

        // The bundled agent reads startMinimized at launch. Changing that preference
        // must not re-register an active job or override a denial in System Settings.
        let options = login_item();
        let current = login_item::status_with(&options);
        if current.is_enabled() == enabled {
            return Ok(enabled);
        }
        let status = login_item::set_enabled_with(enabled, &options)
            .map_err(|e| PlatformError::Other(e.to_string()))?;
        if status == LoginItemStatus::RequiresApproval {
            let _ = login_item::open_settings();
        }
        Ok(status.is_enabled())
    }
}

#[cfg(not(target_os = "macos"))]
impl AutostartHost for MacOsHost {
    fn is_enabled(&self) -> PlatformResult<bool> {
        Ok(false)
    }

    fn set_enabled(&self, _enabled: bool) -> PlatformResult<bool> {
        Err(PlatformError::Unsupported {
            platform: PlatformKind::MacOS,
            reason: "SMAppService requires macOS",
        })
    }
}

impl UpdateApplier for MacOsHost {
    fn can_auto_apply(&self, _package_path: &Path) -> bool {
        #[cfg(target_os = "macos")]
        {
            update::supported(_package_path)
        }
        #[cfg(not(target_os = "macos"))]
        {
            false
        }
    }

    fn apply_update(&self, req: &UpdateApplyRequest) -> PlatformResult<UpdateApplyOutcome> {
        #[cfg(target_os = "macos")]
        if self.can_auto_apply(&req.package_path) {
            return update::apply(req);
        }
        Ok(UpdateApplyOutcome::ManualInstallRequired {
            package_path: req.package_path.clone(),
            reason:
                "Quit HacBox and replace HacBox.app in Applications using the downloaded package."
                    .into(),
        })
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn gui_and_cli_use_the_same_bundle_resources_even_in_debug_builds() {
        for name in ["HacBox", "hacbox-cli"] {
            let contents = Path::new("/Users/张 三/Applications/HacBox.app/Contents");
            let paths = resolve_macos_paths(
                Some(Path::new("/Users/张 三")),
                contents.join("MacOS").join(name),
                false,
            );
            assert!(paths.is_packaged);
            assert_eq!(paths.core_binary_path, contents.join("MacOS/hacbox-core"));
            assert_eq!(paths.ruleset_dir, contents.join("Resources/rulesets"));
            assert_eq!(
                paths.data_dir,
                Path::new("/Users/张 三/Library/Application Support/HacBox")
            );
            assert_eq!(paths.updates_dir, paths.data_dir.join("updates"));
        }
    }

    #[cfg(target_os = "macos")]
    #[test]
    fn login_item_round_trip_with_memory_backend() {
        if std::env::var("RUNE_LOGIN_ITEM").as_deref() != Ok("memory") {
            return; // Never register or remove an actual login item in tests.
        }
        assert!(MacOsHost.set_enabled(true).unwrap());
        assert!(MacOsHost.is_enabled().unwrap());
        assert!(!MacOsHost.set_enabled(false).unwrap());
        assert!(!MacOsHost.is_enabled().unwrap());
    }

    #[test]
    fn manual_install_preserves_the_verified_package_path() {
        let req = UpdateApplyRequest {
            current_version: "0.3.0".into(),
            package_path: "/Users/test/Updates/HacBox.dmg".into(),
            sha256: String::new(),
            target_version: "0.3.3".into(),
            updates_dir: "/Users/test/Updates".into(),
            data_dir: "/Users/test/Data".into(),
            executable_path: "/Applications/HacBox.app/Contents/MacOS/HacBox".into(),
            core_binary_path: "/Applications/HacBox.app/Contents/MacOS/hacbox-core".into(),
            current_pid: std::process::id(),
            relaunch_args: vec![],
        };
        assert!(matches!(MacOsHost.apply_update(&req).unwrap(),
            UpdateApplyOutcome::ManualInstallRequired { package_path, .. } if package_path == req.package_path
        ));
    }

    #[test]
    fn standalone_release_only_trusts_adjacent_core() {
        let exe = Path::new("/opt/bin/hacbox-cli");
        let paths = resolve_macos_paths(None, exe.into(), true);
        assert_eq!(paths.core_binary_path, Path::new("/opt/bin/hacbox-core"));
        assert!(!MacOsHost.supports_win_bridge());
        assert!(!MacOsHost.supports_tun_service());
        assert_eq!(MacOsHost.desktop_target(), DesktopTarget::MacOsArm64);
        assert!(!MacOsHost.can_auto_apply(Path::new("HacBox.zip")));
    }
}
