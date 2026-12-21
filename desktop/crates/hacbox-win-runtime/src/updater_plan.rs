use std::path::{Path, PathBuf};
use std::process::{Command, Stdio};
use std::time::{SystemTime, UNIX_EPOCH};

use hacbox_platform::{
    PlatformError, PlatformResult, UpdateApplier, UpdateApplyOutcome, UpdateApplyRequest,
};
use serde::{Deserialize, Serialize};

/// Exact JSON payload consumed by `hacbox-updater.exe --apply-update <plan.json>`
/// (zero PowerShell / zero VBS; zero-UAC in-place ZIP or MSI applier).
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct WindowsUpdatePlan {
    pub pid_to_wait: u32,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub target_version: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub source_dir: Option<String>,
    pub install_dir: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub stage_dir: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub pkg_path: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub msi_path: Option<String>,
    pub exe_path: String,
    pub log_path: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub result_path: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub endpoint_path: Option<String>,
    pub relaunch_args: Vec<String>,
}

#[derive(Debug, Clone)]
pub struct WindowsUpdatePlanInput {
    pub pid_to_wait: u32,
    pub target_version: Option<String>,
    pub source_dir: Option<PathBuf>,
    pub install_dir: PathBuf,
    pub stage_dir: Option<PathBuf>,
    pub pkg_path: Option<PathBuf>,
    pub msi_path: Option<PathBuf>,
    pub exe_path: PathBuf,
    pub log_path: PathBuf,
    pub result_path: Option<PathBuf>,
    pub endpoint_path: Option<PathBuf>,
    pub relaunch_args: Vec<String>,
}

pub fn build_windows_update_plan(input: WindowsUpdatePlanInput) -> WindowsUpdatePlan {
    let relaunch_args = if input.relaunch_args.is_empty() {
        vec!["--show".to_string()]
    } else {
        input.relaunch_args
    };
    WindowsUpdatePlan {
        pid_to_wait: input.pid_to_wait,
        target_version: input.target_version,
        source_dir: input.source_dir.map(|p| p.to_string_lossy().into_owned()),
        install_dir: input.install_dir.to_string_lossy().into_owned(),
        stage_dir: input.stage_dir.map(|p| p.to_string_lossy().into_owned()),
        pkg_path: input.pkg_path.map(|p| p.to_string_lossy().into_owned()),
        msi_path: input.msi_path.map(|p| p.to_string_lossy().into_owned()),
        exe_path: input.exe_path.to_string_lossy().into_owned(),
        log_path: input.log_path.to_string_lossy().into_owned(),
        result_path: input.result_path.map(|p| p.to_string_lossy().into_owned()),
        endpoint_path: input
            .endpoint_path
            .map(|p| p.to_string_lossy().into_owned()),
        relaunch_args,
    }
}

/// Native Windows update applier handing off a verified `.zip` or `.msi` to
/// `hacbox-updater.exe --apply-update <update-plan.json>` without PowerShell or VBS.
pub struct WindowsNativeUpdateApplier {
    pub exe_name: String,
}

impl Default for WindowsNativeUpdateApplier {
    fn default() -> Self {
        Self {
            exe_name: "HacBox.exe".to_string(),
        }
    }
}

impl WindowsNativeUpdateApplier {
    fn spawn_native_updater(
        updates_dir: &Path,
        core_source_exe: &Path,
        plan: &WindowsUpdatePlan,
    ) -> PlatformResult<()> {
        let updater_exe = updates_dir.join("hacbox-updater.exe");
        let plan_path = updates_dir.join("update-plan.json");
        if let Some(ref res_path) = plan.result_path {
            let _ = std::fs::remove_file(res_path);
        }
        // Write a pre-spawn diagnostic header before starting the updater so apply-update.log
        // always exists even if AV or OS policy terminates the helper immediately.
        if let Ok(mut f) = std::fs::OpenOptions::new()
            .create(true)
            .append(true)
            .open(&plan.log_path)
        {
            use std::io::Write;
            let _ = writeln!(
                f,
                "--- Handoff to hacbox-updater.exe pid={} target={} installDir={} ---",
                plan.pid_to_wait,
                plan.target_version.as_deref().unwrap_or("unknown"),
                plan.install_dir
            );
        }
        let _ = std::fs::remove_file(&updater_exe);
        std::fs::copy(core_source_exe, &updater_exe)?;
        let json = serde_json::to_string_pretty(plan)
            .map_err(|e| PlatformError::Other(format!("failed to encode update plan: {e}")))?;
        std::fs::write(&plan_path, json)?;

        let mut cmd = Command::new(&updater_exe);
        cmd.arg("--apply-update")
            .arg(&plan_path)
            .stdin(Stdio::null())
            .stdout(Stdio::null())
            .stderr(Stdio::null());

        #[cfg(windows)]
        {
            use std::os::windows::process::CommandExt;
            const CREATE_NO_WINDOW: u32 = 0x0800_0000;
            const DETACHED_PROCESS: u32 = 0x0000_0008;
            cmd.creation_flags(CREATE_NO_WINDOW | DETACHED_PROCESS);
        }

        let mut child = cmd
            .spawn()
            .map_err(|e| PlatformError::Other(format!("启动原生更新组件失败: {e}")))?;
        // Brief early-crash probe: if the detached updater immediately exits with an error
        // (e.g., blocked by antivirus or invalid plan), fail before quitting the GUI.
        std::thread::sleep(std::time::Duration::from_millis(150));
        if let Ok(Some(status)) = child.try_wait()
            && !status.success()
        {
            return Err(PlatformError::Other(format!(
                "原生更新组件启动后立即退出（退出码 {:?}），请检查安全软件拦截或查看 updates/apply-update.log",
                status.code()
            )));
        }
        Ok(())
    }

    fn extract_zip_to_stage(
        installed_core_exe: &Path,
        pkg_path: &Path,
        stage_dir: &Path,
    ) -> PlatformResult<()> {
        std::fs::create_dir_all(stage_dir)?;
        if installed_core_exe.exists() {
            let mut cmd = Command::new(installed_core_exe);
            cmd.args(["--extract-zip"])
                .arg(pkg_path)
                .args(["--extract-dest"])
                .arg(stage_dir);
            #[cfg(windows)]
            {
                use std::os::windows::process::CommandExt;
                cmd.creation_flags(0x0800_0000);
            }
            match cmd.output() {
                Ok(out) if out.status.success() => return Ok(()),
                Ok(out) => {
                    let stderr = String::from_utf8_lossy(&out.stderr);
                    let legacy_unsupported = stderr.contains("flag provided but not defined:")
                        && stderr.contains("extract-zip");
                    let _ = std::fs::remove_dir_all(stage_dir);
                    if !legacy_unsupported {
                        return Err(PlatformError::Other(format!(
                            "解压更新包失败: {}",
                            stderr.trim()
                        )));
                    }
                    std::fs::create_dir_all(stage_dir)?;
                }
                Err(e) if e.kind() == std::io::ErrorKind::NotFound => {
                    let _ = std::fs::remove_dir_all(stage_dir);
                    std::fs::create_dir_all(stage_dir)?;
                }
                Err(e) => {
                    let _ = std::fs::remove_dir_all(stage_dir);
                    return Err(PlatformError::Io(e));
                }
            }
        }

        let mut tar = Command::new("tar.exe");
        tar.arg("-xf").arg(pkg_path).arg("-C").arg(stage_dir);
        #[cfg(windows)]
        {
            use std::os::windows::process::CommandExt;
            tar.creation_flags(0x0800_0000);
        }
        let out = tar.output()?;
        if !out.status.success() {
            let _ = std::fs::remove_dir_all(stage_dir);
            return Err(PlatformError::Other(format!(
                "tar.exe 解压更新包失败: {}",
                String::from_utf8_lossy(&out.stderr).trim()
            )));
        }
        Ok(())
    }
}

impl UpdateApplier for WindowsNativeUpdateApplier {
    fn can_auto_apply(&self, package_path: &Path) -> bool {
        let lower = package_path.to_string_lossy().to_ascii_lowercase();
        lower.ends_with(".zip") || lower.ends_with(".msi")
    }

    fn apply_update(&self, req: &UpdateApplyRequest) -> PlatformResult<UpdateApplyOutcome> {
        let install_dir = req
            .executable_path
            .parent()
            .ok_or_else(|| PlatformError::InvalidInput("cannot resolve Windows installDir".into()))?
            .to_path_buf();
        let exe_path = install_dir.join(&self.exe_name);
        let installed_core_exe = if req.core_binary_path.exists() {
            req.core_binary_path.clone()
        } else {
            install_dir
                .join("resources")
                .join("bin")
                .join("hacbox-core.exe")
        };
        let log_path = req.updates_dir.join("apply-update.log");
        let result_path = req.updates_dir.join("last-apply-result.json");

        let pkg_lower = req.package_path.to_string_lossy().to_ascii_lowercase();
        if pkg_lower.ends_with(".msi") {
            if !installed_core_exe.exists() {
                return Err(PlatformError::Other(
                    "未找到本地更新组件 hacbox-core.exe".into(),
                ));
            }
            let plan = build_windows_update_plan(WindowsUpdatePlanInput {
                pid_to_wait: req.current_pid,
                target_version: Some(req.target_version.clone()),
                source_dir: None,
                install_dir,
                stage_dir: None,
                pkg_path: None,
                msi_path: Some(req.package_path.clone()),
                exe_path,
                log_path,
                result_path: Some(result_path),
                endpoint_path: None,
                relaunch_args: req.relaunch_args.clone(),
            });
            Self::spawn_native_updater(&req.updates_dir, &installed_core_exe, &plan)?;
            return Ok(UpdateApplyOutcome::RestartRequired);
        }

        // Clean leftover staged-* directories from previous interrupted attempts.
        if let Ok(entries) = std::fs::read_dir(&req.updates_dir) {
            for entry in entries.flatten() {
                let name = entry.file_name();
                if name.to_string_lossy().starts_with("staged-") && entry.path().is_dir() {
                    let _ = std::fs::remove_dir_all(entry.path());
                }
            }
        }

        let stamp = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .map(|d| d.as_millis())
            .unwrap_or(0);
        let stage_dir = req.updates_dir.join(format!("staged-{stamp}"));
        Self::extract_zip_to_stage(&installed_core_exe, &req.package_path, &stage_dir)?;

        let mut source_dir = stage_dir.clone();
        if !source_dir.join(&self.exe_name).exists()
            && let Ok(entries) = std::fs::read_dir(&stage_dir)
        {
            for entry in entries.flatten() {
                let path = entry.path();
                if path.is_dir() && path.join(&self.exe_name).exists() {
                    source_dir = path;
                    break;
                }
            }
        }
        if !source_dir.join(&self.exe_name).exists() {
            let _ = std::fs::remove_dir_all(&stage_dir);
            return Err(PlatformError::Other(format!(
                "更新包中未找到 {}",
                self.exe_name
            )));
        }

        let staged_core = source_dir
            .join("resources")
            .join("bin")
            .join("hacbox-core.exe");
        let helper_source = if staged_core.exists() {
            staged_core
        } else {
            installed_core_exe
        };
        if !helper_source.exists() {
            let _ = std::fs::remove_dir_all(&stage_dir);
            return Err(PlatformError::Other(
                "更新包中未找到 hacbox-core.exe".into(),
            ));
        }

        let plan = build_windows_update_plan(WindowsUpdatePlanInput {
            pid_to_wait: req.current_pid,
            target_version: Some(req.target_version.clone()),
            source_dir: Some(source_dir),
            install_dir,
            stage_dir: Some(stage_dir),
            pkg_path: Some(req.package_path.clone()),
            msi_path: None,
            exe_path,
            log_path,
            result_path: Some(result_path),
            endpoint_path: Some(req.data_dir.join("service-endpoint.json")),
            relaunch_args: req.relaunch_args.clone(),
        });
        Self::spawn_native_updater(&req.updates_dir, &helper_source, &plan)?;
        Ok(UpdateApplyOutcome::RestartRequired)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn windows_native_update_plan_defaults_to_show_and_contains_no_powershell() {
        let plan = build_windows_update_plan(WindowsUpdatePlanInput {
            pid_to_wait: 4321,
            target_version: Some("0.3.1".into()),
            source_dir: Some(PathBuf::from(
                r"C:\Users\u\AppData\Roaming\HacBox\updates\staged-1",
            )),
            install_dir: PathBuf::from(r"C:\Program Files\HacBox"),
            stage_dir: Some(PathBuf::from(
                r"C:\Users\u\AppData\Roaming\HacBox\updates\staged-1",
            )),
            pkg_path: Some(PathBuf::from(
                r"C:\Users\u\AppData\Roaming\HacBox\updates\HacBox.zip",
            )),
            msi_path: None,
            exe_path: PathBuf::from(r"C:\Program Files\HacBox\HacBox.exe"),
            log_path: PathBuf::from(r"C:\Users\u\AppData\Roaming\HacBox\updates\apply-update.log"),
            result_path: Some(PathBuf::from(
                r"C:\Users\u\AppData\Roaming\HacBox\updates\last-apply-result.json",
            )),
            endpoint_path: Some(PathBuf::from(
                r"C:\Users\u\AppData\Roaming\HacBox\service-endpoint.json",
            )),
            relaunch_args: vec![],
        });
        assert_eq!(plan.relaunch_args, vec!["--show"]);
        let serialized = serde_json::to_string(&plan).unwrap().to_ascii_lowercase();
        assert!(!serialized.contains("powershell"));
        assert!(!serialized.contains("vbscript"));
        assert!(!serialized.contains("wscript"));
    }
}
