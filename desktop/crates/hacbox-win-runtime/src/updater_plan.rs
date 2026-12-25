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
    fn append_apply_log(log_path: &Path, line: &str) {
        if let Some(parent) = log_path.parent() {
            let _ = std::fs::create_dir_all(parent);
        }
        if let Ok(mut f) = std::fs::OpenOptions::new()
            .create(true)
            .append(true)
            .open(log_path)
        {
            use std::io::Write;
            let _ = writeln!(f, "{line}");
        }
    }

    fn write_early_failure(
        log_path: &Path,
        result_path: &Path,
        target_version: &str,
        err: &PlatformError,
    ) {
        Self::append_apply_log(log_path, &format!("PRE-SPAWN ERROR: {err}"));
        let ts = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .map(|d| d.as_millis() as i64)
            .unwrap_or(0);
        let payload = serde_json::json!({
            "ok": false,
            "targetVersion": target_version,
            "error": err.to_string(),
            "timestampMs": ts,
            "logPath": log_path.to_string_lossy(),
        });
        if let Ok(text) = serde_json::to_string_pretty(&payload) {
            let _ = std::fs::write(result_path, text);
        }
    }

    fn spawn_native_updater(
        updates_dir: &Path,
        core_source_exe: &Path,
        plan: &WindowsUpdatePlan,
    ) -> PlatformResult<()> {
        let stamp = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .map(|d| d.as_millis())
            .unwrap_or(0);
        let updater_exe = updates_dir.join(format!("hacbox-updater-{stamp}.exe"));
        let plan_path = updates_dir.join(format!("update-plan-{stamp}.json"));
        if let Some(ref res_path) = plan.result_path {
            let _ = std::fs::remove_file(res_path);
        }
        Self::append_apply_log(
            Path::new(&plan.log_path),
            &format!(
                "--- Handoff to {} pid={} target={} installDir={} ---",
                updater_exe
                    .file_name()
                    .and_then(|n| n.to_str())
                    .unwrap_or("hacbox-updater.exe"),
                plan.pid_to_wait,
                plan.target_version.as_deref().unwrap_or("unknown"),
                plan.install_dir
            ),
        );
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

        // Preflight tar archive entries against Zip-Slip/absolute paths before extracting.
        let mut list_cmd = Command::new("tar.exe");
        list_cmd.arg("-tf").arg(pkg_path);
        #[cfg(windows)]
        {
            use std::os::windows::process::CommandExt;
            list_cmd.creation_flags(0x0800_0000);
        }
        let list_out = list_cmd.output()?;
        if !list_out.status.success() {
            let _ = std::fs::remove_dir_all(stage_dir);
            return Err(PlatformError::Other(format!(
                "tar.exe 校验更新包条目失败: {}",
                String::from_utf8_lossy(&list_out.stderr).trim()
            )));
        }
        for line in String::from_utf8_lossy(&list_out.stdout).lines() {
            let entry = line.trim();
            if entry.is_empty() {
                continue;
            }
            let norm = entry.replace('\\', "/");
            let has_drive = norm.as_bytes().get(1) == Some(&b':');
            if norm.starts_with('/') || has_drive || norm.split('/').any(|seg| seg == "..") {
                let _ = std::fs::remove_dir_all(stage_dir);
                return Err(PlatformError::Other(format!(
                    "拒绝包含非法路径的更新包条目: {entry}"
                )));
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
        let _preparation = lock_preparation(&install_dir)?;
        let log_path = req.updates_dir.join("apply-update.log");
        let result_path = req.updates_dir.join("last-apply-result.json");
        // Always record pre-flight start in apply-update.log so even early ZIP/path failures
        // leave a clear diagnostic trail (never an empty updates/ folder with only state.json).
        Self::append_apply_log(
            &log_path,
            &format!(
                "=== ApplyUpdate requested pid={} target={} pkg={} installDir={} ===",
                req.current_pid,
                req.target_version,
                req.package_path.display(),
                install_dir.display()
            ),
        );
        let res = self.apply_update_inner(
            req,
            install_dir,
            exe_path,
            installed_core_exe,
            log_path.clone(),
            result_path.clone(),
        );
        if let Err(ref err) = res {
            Self::write_early_failure(&log_path, &result_path, &req.target_version, err);
        }
        res
    }
}

fn lock_preparation(install_dir: &Path) -> PlatformResult<std::fs::File> {
    let path = std::env::temp_dir().join(format!(
        "HacBox-Updates-{}.lock",
        install_scope_hash(install_dir)
    ));
    let lock = std::fs::OpenOptions::new()
        .create(true)
        .write(true)
        .truncate(false)
        .open(path)?;
    lock.try_lock()
        .map_err(|e| PlatformError::Other(format!("无法独占更新目录: {e}")))?;
    Ok(lock)
}

// The detached helper can outlive the GUI. Only remove our own failed
// preparation, never a sibling's package, executable or pending plan.
struct UpdateTask {
    dir: PathBuf,
    handed_off: bool,
}

impl UpdateTask {
    fn create(root: &Path) -> PlatformResult<Self> {
        std::fs::create_dir_all(root)?;
        if let Ok(entries) = std::fs::read_dir(root) {
            for entry in entries.flatten() {
                if entry.file_name().to_string_lossy().starts_with("task-")
                    && entry.file_type().is_ok_and(|ty| ty.is_dir())
                    && entry.path().join(".hacbox-finished").is_file()
                {
                    let _ = std::fs::remove_dir_all(entry.path());
                }
            }
        }
        let stamp = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .unwrap_or_default()
            .as_nanos();
        let dir = root.join(format!("task-{}-{stamp}", std::process::id()));
        std::fs::create_dir(&dir)?;
        Ok(Self {
            dir,
            handed_off: false,
        })
    }
}

impl Drop for UpdateTask {
    fn drop(&mut self) {
        if !self.handed_off {
            let _ = std::fs::remove_dir_all(&self.dir);
        }
    }
}

fn install_scope_hash(install_dir: &Path) -> String {
    let norm = install_dir
        .to_string_lossy()
        .replace('/', "\\")
        .trim_end_matches('\\')
        .to_ascii_lowercase();
    let mut hash: u64 = 0xcbf29ce484222325;
    for b in norm.as_bytes() {
        hash ^= u64::from(*b);
        hash = hash.wrapping_mul(0x100000001b3);
    }
    format!("{hash:016x}")
}

/// Chooses the working directory for transient updater artifacts (`staged-*`, `hacbox-updater-*.exe`,
/// `update-plan-*.json`, and copied MSI payloads when needed). When `updates_dir` resides inside
/// `install_dir` (portable custom data directory layout such as `D:\Apps\HacBox\profile`), staging
/// is isolated under a per-installation OS temp folder so separate portable installations never
/// collide and the updater never extracts or runs inside `install_dir`.
pub fn resolve_windows_updater_runtime_dir(updates_dir: &Path, install_dir: &Path) -> PathBuf {
    if hacbox_platform::path_is_within(updates_dir, install_dir) {
        std::env::temp_dir().join(format!(
            "HacBox-Updates-{}",
            install_scope_hash(install_dir)
        ))
    } else {
        updates_dir.to_path_buf()
    }
}

impl WindowsNativeUpdateApplier {
    fn apply_update_inner(
        &self,
        req: &UpdateApplyRequest,
        install_dir: PathBuf,
        exe_path: PathBuf,
        installed_core_exe: PathBuf,
        log_path: PathBuf,
        result_path: PathBuf,
    ) -> PlatformResult<UpdateApplyOutcome> {
        let root = resolve_windows_updater_runtime_dir(&req.updates_dir, &install_dir);
        let mut task = UpdateTask::create(&root)?;
        let runtime_dir = &task.dir;

        let stamp = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .map(|d| d.as_millis())
            .unwrap_or(0);

        let pkg_lower = req.package_path.to_string_lossy().to_ascii_lowercase();
        if pkg_lower.ends_with(".msi") {
            if !installed_core_exe.exists() {
                return Err(PlatformError::Other(
                    "未找到本地更新组件 hacbox-core.exe".into(),
                ));
            }
            let msi_path = if hacbox_platform::path_is_within(&req.package_path, &install_dir) {
                let copied = runtime_dir.join(format!("hacbox-update-{stamp}.msi"));
                std::fs::copy(&req.package_path, &copied)?;
                copied
            } else {
                req.package_path.clone()
            };
            let plan = build_windows_update_plan(WindowsUpdatePlanInput {
                pid_to_wait: req.current_pid,
                target_version: Some(req.target_version.clone()),
                source_dir: None,
                install_dir,
                stage_dir: None,
                pkg_path: None,
                msi_path: Some(msi_path),
                exe_path,
                log_path,
                result_path: Some(result_path),
                endpoint_path: None,
                relaunch_args: req.relaunch_args.clone(),
            });
            Self::spawn_native_updater(runtime_dir, &installed_core_exe, &plan)?;
            task.handed_off = true;
            return Ok(UpdateApplyOutcome::RestartRequired);
        }

        let stage_dir = runtime_dir.join(format!("staged-{stamp}"));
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
        Self::spawn_native_updater(runtime_dir, &helper_source, &plan)?;
        task.handed_off = true;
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

    #[test]
    fn update_preparation_is_exclusive_and_failure_only_cleans_own_task() {
        let root = std::env::temp_dir().join(format!("hacbox-prepare-test-{}", std::process::id()));
        let lock = lock_preparation(&root).unwrap();
        assert!(lock_preparation(&root).is_err());
        let first = UpdateTask::create(&root).unwrap();
        let second = UpdateTask::create(&root).unwrap();
        let plan = first.dir.join("update-plan.json");
        std::fs::write(&plan, "{}").unwrap();
        let second_dir = second.dir.clone();
        drop(second);
        let mut finished = UpdateTask::create(&root).unwrap();
        std::fs::write(finished.dir.join(".hacbox-finished"), "").unwrap();
        finished.handed_off = true;
        let next = UpdateTask::create(&root).unwrap();
        assert!(!finished.dir.exists());
        assert!(plan.exists());
        drop(next);
        assert!(!second_dir.exists());
        drop(first);
        drop(lock);
        assert!(lock_preparation(&root).is_ok());
        let _ = std::fs::remove_dir(&root);
    }

    #[test]
    fn updater_runtime_dir_escapes_install_dir_for_portable_data_subfolders() {
        let install_dir = PathBuf::from(r"D:\Apps\HacBox");
        let portable_updates = install_dir.join("profile").join("updates");
        let external_updates = PathBuf::from(r"C:\Users\u\AppData\Roaming\HacBox\updates");

        let resolved_portable =
            resolve_windows_updater_runtime_dir(&portable_updates, &install_dir);
        assert!(
            !hacbox_platform::path_is_within(&resolved_portable, &install_dir),
            "runtime staging dir must stay outside install_dir when data_dir is nested inside it"
        );
        let second_install = PathBuf::from(r"D:\PortableB\HacBox");
        let second_updates = second_install.join("profile").join("updates");
        let resolved_second = resolve_windows_updater_runtime_dir(&second_updates, &second_install);
        assert_ne!(
            resolved_portable, resolved_second,
            "separate portable installs must use isolated temp updater runtime directories"
        );
        assert_eq!(
            resolve_windows_updater_runtime_dir(&external_updates, &install_dir),
            external_updates
        );
    }
}
