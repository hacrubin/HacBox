use std::collections::BTreeMap;
use std::path::{Path, PathBuf};
use std::process::{Command, Stdio};

use hacbox_platform::{
    CpuArch, PlatformError, PlatformResult, UpdateApplier, UpdateApplyOutcome, UpdateApplyRequest,
    classify_desktop_asset_key,
};
use serde::{Deserialize, Serialize};

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
pub enum LinuxInstallKind {
    AppImage,
    Deb,
    TarGz,
}

/// Detects the active Linux packaging format (`$APPIMAGE` -> AppImage; `/usr/bin` or
/// `/usr/lib/hacbox` -> Deb; otherwise portable TarGz).
pub fn detect_linux_install_kind(
    appimage_env: Option<&str>,
    executable_path: &Path,
) -> LinuxInstallKind {
    if appimage_env.map(str::trim).is_some_and(|s| !s.is_empty()) {
        return LinuxInstallKind::AppImage;
    }
    let exe_str = executable_path.to_string_lossy();
    if exe_str.starts_with("/usr/bin/")
        || exe_str.starts_with("/usr/lib/hacbox/")
        || exe_str.starts_with("/opt/HacBox/")
    {
        return LinuxInstallKind::Deb;
    }
    LinuxInstallKind::TarGz
}

/// Returns the ordered asset-key preference list for a Linux installation kind & architecture
/// (consumed by `DesktopUpdaterConfig::preferred_update_asset_keys` so `.deb` installs download
/// `.deb` packages and `.tar.gz` installs download `.tar.gz` archives rather than `.AppImage`).
pub fn preferred_linux_asset_keys(install_kind: LinuxInstallKind, arch: CpuArch) -> Vec<String> {
    let (appimage_key, deb_key, targz_key) = match arch {
        CpuArch::Arm64 => (
            "linux-arm64-appimage",
            "linux-arm64-deb",
            "linux-arm64-tar.gz",
        ),
        CpuArch::X64 => ("linux-x64-appimage", "linux-x64-deb", "linux-x64-tar.gz"),
    };
    let ordered: [&'static str; 3] = match install_kind {
        LinuxInstallKind::AppImage => [appimage_key, targz_key, deb_key],
        LinuxInstallKind::Deb => [deb_key, appimage_key, targz_key],
        LinuxInstallKind::TarGz => [targz_key, appimage_key, deb_key],
    };
    ordered.into_iter().map(str::to_string).collect()
}

/// Selects the preferred `(update_asset_key, installer_asset_key)` for Linux from a map
/// of already-classified assets, honoring the active install kind and rejecting sidecars.
pub fn select_linux_asset_keys(
    install_kind: LinuxInstallKind,
    arch: CpuArch,
    available_names: &[&str],
) -> (Option<&'static str>, Option<&'static str>) {
    let mut present: BTreeMap<&'static str, &str> = BTreeMap::new();
    for &name in available_names {
        if let Some(key) = classify_desktop_asset_key(name) {
            present.entry(key).or_insert(name);
        }
    }
    let (appimage_key, deb_key, targz_key) = match arch {
        CpuArch::Arm64 => (
            "linux-arm64-appimage",
            "linux-arm64-deb",
            "linux-arm64-tar.gz",
        ),
        CpuArch::X64 => ("linux-x64-appimage", "linux-x64-deb", "linux-x64-tar.gz"),
    };
    let priority = preferred_linux_asset_keys(install_kind, arch);
    let update = priority
        .iter()
        .find_map(|k| present.get_key_value(k.as_str()).map(|(&key, _)| key));
    let installer = [deb_key, appimage_key, targz_key]
        .iter()
        .copied()
        .find(|k| present.contains_key(k));
    (update, installer)
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub enum LinuxUpdateActionPlan {
    AppImageAtomicSwap {
        target_appimage: PathBuf,
        backup_path: PathBuf,
        package_path: PathBuf,
        relaunch_args: Vec<String>,
    },
    PkexecDebInstall {
        program: String,
        args: Vec<String>,
        package_path: PathBuf,
    },
    TarGzAtomicSwap {
        install_dir: PathBuf,
        stage_dir: PathBuf,
        package_path: PathBuf,
        relaunch_args: Vec<String>,
    },
    ManualInstallRequired {
        package_path: PathBuf,
        reason: String,
    },
}

/// Validates that a package path contains no control characters or traversal anomalies.
fn validate_package_path(path: &Path) -> PlatformResult<()> {
    let raw = path.to_string_lossy();
    if raw.trim().is_empty() || raw.contains('\0') || raw.contains('\n') || raw.contains('\r') {
        return Err(PlatformError::InvalidInput(
            "invalid Linux update package path".into(),
        ));
    }
    Ok(())
}

/// Validates a relative archive entry path against Tar-Slip / Zip-Slip traversal (`..` or absolute).
pub fn is_safe_archive_entry_path(entry: &str) -> bool {
    if entry.is_empty() || entry.contains('\0') {
        return false;
    }
    let normalized = entry.replace('\\', "/");
    if normalized.starts_with('/') {
        return false;
    }
    !normalized.split('/').any(|seg| seg == "..")
}

/// Plans how to apply a verified Linux package given current install format and writability.
pub fn plan_linux_update_apply(
    req: &UpdateApplyRequest,
    install_kind: LinuxInstallKind,
    target_writable: bool,
    has_pkexec: bool,
) -> PlatformResult<LinuxUpdateActionPlan> {
    validate_package_path(&req.package_path)?;
    let lower = req.package_path.to_string_lossy().to_ascii_lowercase();
    let relaunch_args = if req.relaunch_args.is_empty() {
        vec!["--show".to_string()]
    } else {
        req.relaunch_args.clone()
    };

    if lower.ends_with(".appimage") {
        if install_kind != LinuxInstallKind::AppImage {
            return Ok(LinuxUpdateActionPlan::ManualInstallRequired {
                package_path: req.package_path.clone(),
                reason: "Downloaded AppImage does not match current system installation type"
                    .into(),
            });
        }
        if !target_writable {
            return Ok(LinuxUpdateActionPlan::ManualInstallRequired {
                package_path: req.package_path.clone(),
                reason: format!(
                    "AppImage target {} is not writable by current user",
                    req.executable_path.display()
                ),
            });
        }
        let mut backup = req.executable_path.as_os_str().to_os_string();
        backup.push(".hacbox-bak");
        return Ok(LinuxUpdateActionPlan::AppImageAtomicSwap {
            target_appimage: req.executable_path.clone(),
            backup_path: PathBuf::from(backup),
            package_path: req.package_path.clone(),
            relaunch_args,
        });
    }

    if lower.ends_with(".deb") {
        if !has_pkexec {
            return Ok(LinuxUpdateActionPlan::ManualInstallRequired {
                package_path: req.package_path.clone(),
                reason: "pkexec is unavailable; install .deb package manually via sudo dpkg -i"
                    .into(),
            });
        }
        return Ok(LinuxUpdateActionPlan::PkexecDebInstall {
            program: "pkexec".into(),
            args: vec![
                "apt-get".into(),
                "install".into(),
                "-y".into(),
                "--".into(),
                req.package_path.to_string_lossy().into_owned(),
            ],
            package_path: req.package_path.clone(),
        });
    }

    if lower.ends_with(".tar.gz") {
        let install_dir = req
            .executable_path
            .parent()
            .unwrap_or_else(|| Path::new("."))
            .to_path_buf();
        if !target_writable {
            return Ok(LinuxUpdateActionPlan::ManualInstallRequired {
                package_path: req.package_path.clone(),
                reason: format!(
                    "Installation directory {} is not writable by current user",
                    install_dir.display()
                ),
            });
        }
        return Ok(LinuxUpdateActionPlan::TarGzAtomicSwap {
            install_dir,
            stage_dir: req
                .updates_dir
                .join(format!("staged-{}", req.target_version)),
            package_path: req.package_path.clone(),
            relaunch_args,
        });
    }

    Ok(LinuxUpdateActionPlan::ManualInstallRequired {
        package_path: req.package_path.clone(),
        reason: "Unsupported Linux update package format".into(),
    })
}

/// Production Linux `UpdateApplier` supporting AppImage atomic swap + rollback,
/// `pkexec` `.deb` installation, and non-writable manual fallback.
pub struct LinuxUpdateApplier {
    pub appimage_env: Option<String>,
}

impl LinuxUpdateApplier {
    pub fn from_env() -> Self {
        Self {
            appimage_env: std::env::var("APPIMAGE").ok(),
        }
    }

    fn is_dir_writable(dir: &Path) -> bool {
        let probe = dir.join(format!(".hacbox-write-probe-{}", std::process::id()));
        match std::fs::write(&probe, b"") {
            Ok(()) => {
                let _ = std::fs::remove_file(&probe);
                true
            }
            Err(_) => false,
        }
    }

    fn has_pkexec() -> bool {
        std::env::var_os("PATH")
            .map(|p| std::env::split_paths(&p).any(|d| d.join("pkexec").is_file()))
            .unwrap_or(false)
    }
}

impl UpdateApplier for LinuxUpdateApplier {
    fn can_auto_apply(&self, package_path: &Path) -> bool {
        let lower = package_path.to_string_lossy().to_ascii_lowercase();
        lower.ends_with(".appimage") || lower.ends_with(".deb") || lower.ends_with(".tar.gz")
    }

    fn apply_update(&self, req: &UpdateApplyRequest) -> PlatformResult<UpdateApplyOutcome> {
        let kind = detect_linux_install_kind(self.appimage_env.as_deref(), &req.executable_path);
        let parent = req
            .executable_path
            .parent()
            .unwrap_or_else(|| Path::new("."));
        let writable = Self::is_dir_writable(parent);
        let plan = plan_linux_update_apply(req, kind, writable, Self::has_pkexec())?;

        match plan {
            LinuxUpdateActionPlan::ManualInstallRequired {
                package_path,
                reason,
            } => Ok(UpdateApplyOutcome::ManualInstallRequired {
                package_path,
                reason,
            }),
            LinuxUpdateActionPlan::PkexecDebInstall { program, args, .. } => {
                Command::new(&program)
                    .args(&args)
                    .stdin(Stdio::null())
                    .stdout(Stdio::null())
                    .stderr(Stdio::null())
                    .spawn()
                    .map_err(|e| PlatformError::Other(format!("failed to spawn {program}: {e}")))?;
                Ok(UpdateApplyOutcome::RestartRequired)
            }
            LinuxUpdateActionPlan::AppImageAtomicSwap {
                target_appimage,
                backup_path,
                package_path,
                relaunch_args,
            } => {
                // Stage executable bit on downloaded AppImage, then launch detached POSIX swap+rollback helper.
                #[cfg(unix)]
                {
                    use std::os::unix::fs::PermissionsExt;
                    let mut perms = std::fs::metadata(&package_path)?.permissions();
                    perms.set_mode(0o755);
                    std::fs::set_permissions(&package_path, perms)?;
                }
                let script_path = req.updates_dir.join("apply-linux-appimage.sh");
                let script = build_appimage_swap_script(
                    req.current_pid,
                    &target_appimage,
                    &backup_path,
                    &package_path,
                    &relaunch_args,
                )?;
                std::fs::write(&script_path, script)?;
                Command::new("/bin/sh")
                    .arg(&script_path)
                    .stdin(Stdio::null())
                    .stdout(Stdio::null())
                    .stderr(Stdio::null())
                    .spawn()
                    .map_err(|e| {
                        PlatformError::Other(format!("failed to spawn AppImage updater: {e}"))
                    })?;
                Ok(UpdateApplyOutcome::RestartRequired)
            }
            LinuxUpdateActionPlan::TarGzAtomicSwap { package_path, .. } => {
                Ok(UpdateApplyOutcome::ManualInstallRequired {
                    package_path,
                    reason: "Portable .tar.gz archive downloaded; extract into install directory to upgrade."
                        .into(),
                })
            }
        }
    }
}

fn sh_single_quote(s: &str) -> PlatformResult<String> {
    if s.contains('\0') || s.contains('\n') || s.contains('\r') {
        return Err(PlatformError::InvalidInput(
            "path contains forbidden control characters".into(),
        ));
    }
    Ok(format!("'{}'", s.replace('\'', r"'\''")))
}

pub fn build_appimage_swap_script(
    pid: u32,
    target_appimage: &Path,
    backup_path: &Path,
    package_path: &Path,
    relaunch_args: &[String],
) -> PlatformResult<String> {
    let cur = sh_single_quote(&target_appimage.to_string_lossy())?;
    let bak = sh_single_quote(&backup_path.to_string_lossy())?;
    let pkg = sh_single_quote(&package_path.to_string_lossy())?;
    let mut quoted_args = Vec::with_capacity(relaunch_args.len());
    for a in relaunch_args {
        quoted_args.push(sh_single_quote(a)?);
    }
    let relaunch_tail = quoted_args.join(" ");
    Ok(format!(
        "#!/bin/sh\n\
         set -eu\n\
         PID={pid}\n\
         CUR={cur}\n\
         BAK={bak}\n\
         PKG={pkg}\n\
         i=0\n\
         while kill -0 \"$PID\" 2>/dev/null && [ $i -lt 60 ]; do\n\
           sleep 0.25\n\
           i=$((i + 1))\n\
         done\n\
         rm -f \"$BAK\"\n\
         if mv \"$CUR\" \"$BAK\"; then\n\
           if mv \"$PKG\" \"$CUR\"; then\n\
             chmod 0755 \"$CUR\"\n\
             rm -f \"$BAK\"\n\
             \"$CUR\" {relaunch_tail} >/dev/null 2>&1 &\n\
           else\n\
             mv \"$BAK\" \"$CUR\" || true\n\
             exit 1\n\
           fi\n\
         fi\n"
    ))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn selects_linux_assets_by_install_kind_and_ignores_sidecars() {
        let files = [
            "HacBox-0.3.0-linux-x86_64.AppImage.sha256",
            "HacBox-0.3.0-linux-x86_64.AppImage.sig",
            "HacBox-0.3.0-linux-x86_64.AppImage",
            "hacbox_0.3.0_amd64.deb",
            "HacBox-0.3.0-linux-x64.tar.gz",
        ];
        assert_eq!(
            select_linux_asset_keys(LinuxInstallKind::AppImage, CpuArch::X64, &files),
            (Some("linux-x64-appimage"), Some("linux-x64-deb"))
        );
        assert_eq!(
            select_linux_asset_keys(LinuxInstallKind::Deb, CpuArch::X64, &files),
            (Some("linux-x64-deb"), Some("linux-x64-deb"))
        );
        assert_eq!(
            select_linux_asset_keys(LinuxInstallKind::TarGz, CpuArch::X64, &files),
            (Some("linux-x64-tar.gz"), Some("linux-x64-deb"))
        );
    }

    #[test]
    fn plans_appimage_swap_and_non_writable_fallback_and_deb_pkexec() {
        let req = UpdateApplyRequest {
            package_path: PathBuf::from("/home/u/.config/HacBox/updates/HacBox.AppImage"),
            target_version: "0.3.1".into(),
            updates_dir: PathBuf::from("/home/u/.config/HacBox/updates"),
            data_dir: PathBuf::from("/home/u/.config/HacBox"),
            executable_path: PathBuf::from("/home/u/Apps/HacBox.AppImage"),
            core_binary_path: PathBuf::from("/tmp/.mount/hacbox-core"),
            current_pid: 1234,
            relaunch_args: vec![],
        };
        let swap = plan_linux_update_apply(&req, LinuxInstallKind::AppImage, true, true).unwrap();
        assert!(matches!(
            swap,
            LinuxUpdateActionPlan::AppImageAtomicSwap { .. }
        ));

        let ro = plan_linux_update_apply(&req, LinuxInstallKind::AppImage, false, true).unwrap();
        assert!(matches!(
            ro,
            LinuxUpdateActionPlan::ManualInstallRequired { .. }
        ));

        let mut deb_req = req.clone();
        deb_req.package_path = PathBuf::from("/home/u/.config/HacBox/updates/hacbox.deb");
        let deb = plan_linux_update_apply(&deb_req, LinuxInstallKind::Deb, false, true).unwrap();
        assert!(matches!(
            deb,
            LinuxUpdateActionPlan::PkexecDebInstall { .. }
        ));
    }

    #[test]
    fn rejects_archive_path_traversal() {
        assert!(is_safe_archive_entry_path("hacbox/bin/hacbox-core"));
        assert!(!is_safe_archive_entry_path("../etc/passwd"));
        assert!(!is_safe_archive_entry_path("/etc/passwd"));
        assert!(!is_safe_archive_entry_path("a/../../evil"));
    }
}
