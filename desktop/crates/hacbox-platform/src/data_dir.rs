//! Custom data directory bootstrap pointer (`data-dir.json`), path safety validation,
//! and non-destructive state migration shared across Windows, Linux, and macOS.

use std::fs;
use std::io::Write;
use std::path::{Path, PathBuf};

use serde::{Deserialize, Serialize};
use thiserror::Error;

use crate::target::PlatformKind;
use crate::traits::{PlatformError, PlatformResult};

/// Typed validation errors for custom data directory configuration so the UI
/// can render clear, localized messages instead of raw English fallback strings.
#[derive(Debug, Clone, PartialEq, Eq, Error)]
pub enum DataDirError {
    #[error("data directory path cannot be empty")]
    Empty,
    #[error("data directory path contains invalid control characters")]
    ControlChars,
    #[error("data directory must be an absolute path")]
    NotAbsolute,
    #[error("data directory cannot be a filesystem root")]
    FilesystemRoot,
    #[error("data directory cannot be the application installation folder or contain it")]
    SameOrContainsInstallDir,
    #[error(
        "data directory cannot use a reserved application folder inside the installation directory"
    )]
    ReservedInstallSubdir,
    #[error("data directory target is an existing file")]
    TargetIsFile,
    #[error("migration target cannot be nested inside or contain the current data directory")]
    OverlapsCurrentDir,
}

/// Filename stored inside the OS default config directory pointing to an optional custom data dir.
/// Must stay byte-for-byte compatible with `core-daemon/cmd/hacbox-core/main.go`.
pub const DATA_DIR_POINTER_FILE: &str = "data-dir.json";

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
struct DataDirPointer {
    data_dir: String,
}

/// Returns the canonical OS default data directory before applying any `data-dir.json` pointer
/// or `--data-dir` CLI override.
pub fn default_os_data_dir() -> PathBuf {
    match PlatformKind::current() {
        PlatformKind::Windows => std::env::var_os("APPDATA")
            .map(PathBuf::from)
            .map(|p| p.join("HacBox"))
            .unwrap_or_else(|| PathBuf::from(r"C:\ProgramData\HacBox")),
        PlatformKind::Linux => std::env::var_os("XDG_CONFIG_HOME")
            .filter(|v| !v.is_empty())
            .map(PathBuf::from)
            .or_else(|| std::env::var_os("HOME").map(|h| PathBuf::from(h).join(".config")))
            .unwrap_or_else(|| PathBuf::from("/tmp"))
            .join("HacBox"),
        PlatformKind::MacOS => std::env::var_os("HOME")
            .map(|h| {
                PathBuf::from(h)
                    .join("Library")
                    .join("Application Support")
                    .join("HacBox")
            })
            .unwrap_or_else(|| PathBuf::from("/tmp/HacBox")),
    }
}

/// Reads an optional custom data directory from `<default_dir>/data-dir.json`.
/// Returns `None` if missing, malformed, non-absolute, or pointing to a filesystem root.
pub fn read_custom_data_dir(default_dir: &Path) -> Option<PathBuf> {
    let raw = fs::read_to_string(default_dir.join(DATA_DIR_POINTER_FILE)).ok()?;
    let cleaned = raw.strip_prefix('\u{feff}').unwrap_or(&raw);
    let ptr: DataDirPointer = serde_json::from_str(cleaned).ok()?;
    let trimmed = ptr.data_dir.trim();
    if trimmed.is_empty()
        || trimmed.contains('\0')
        || trimmed.contains('\r')
        || trimmed.contains('\n')
    {
        return None;
    }
    let path = PathBuf::from(trimmed);
    if !path.is_absolute() || path.parent().is_none() {
        return None;
    }
    Some(path)
}

/// Persists or clears the custom data directory bootstrap pointer inside `default_dir`.
/// Passing `None` removes `data-dir.json` so subsequent launches use the OS default directory.
pub fn write_custom_data_dir(default_dir: &Path, custom_dir: Option<&Path>) -> PlatformResult<()> {
    fs::create_dir_all(default_dir)?;
    let ptr_path = default_dir.join(DATA_DIR_POINTER_FILE);
    match custom_dir {
        None => {
            if let Err(err) = fs::remove_file(&ptr_path)
                && err.kind() != std::io::ErrorKind::NotFound
            {
                return Err(PlatformError::Io(err));
            }
            Ok(())
        }
        Some(dir) => {
            let trimmed = dir.to_string_lossy().trim().to_string();
            if trimmed.is_empty()
                || !dir.is_absolute()
                || dir.parent().is_none()
                || trimmed.contains('\0')
                || trimmed.contains('\r')
                || trimmed.contains('\n')
            {
                return Err(PlatformError::InvalidInput(
                    "custom data directory must be a valid non-root absolute path".into(),
                ));
            }
            let payload = serde_json::to_vec_pretty(&DataDirPointer { data_dir: trimmed })
                .map_err(|e| PlatformError::Other(e.to_string()))?;
            let tmp_path = default_dir.join(format!(
                "{DATA_DIR_POINTER_FILE}.tmp.{}",
                std::process::id()
            ));
            {
                let mut f = fs::File::create(&tmp_path)?;
                f.write_all(&payload)?;
                f.sync_all()?;
            }
            if let Err(err) = fs::rename(&tmp_path, &ptr_path) {
                let _ = fs::remove_file(&tmp_path);
                return Err(PlatformError::Io(err));
            }
            Ok(())
        }
    }
}

/// Compares two paths with platform-appropriate canonicalization and case folding.
pub fn paths_equal(a: &Path, b: &Path) -> bool {
    normalize_for_compare(a) == normalize_for_compare(b)
}

/// Returns `true` when `child` equals `parent` or resides inside `parent`.
pub fn path_is_within(child: &Path, parent: &Path) -> bool {
    let c = normalize_for_compare(child);
    let p = normalize_for_compare(parent);
    if p.is_empty() || c.is_empty() {
        return false;
    }
    if c == p {
        return true;
    }
    let sep = if cfg!(windows) { '\\' } else { '/' };
    let prefix = if p.ends_with(sep) {
        p
    } else {
        format!("{p}{sep}")
    };
    c.starts_with(&prefix)
}

fn lexical_clean(path: &Path) -> PathBuf {
    use std::path::Component;
    let mut out = PathBuf::new();
    for comp in path.components() {
        match comp {
            Component::CurDir => {}
            Component::ParentDir => {
                if !out.pop() {
                    out.push(comp);
                }
            }
            _ => out.push(comp),
        }
    }
    out
}

fn canonicalize_deepest_existing(path: &Path) -> PathBuf {
    let cleaned = lexical_clean(path);
    if let Ok(canon) = fs::canonicalize(&cleaned) {
        return canon;
    }
    let mut tail = Vec::new();
    let mut cur = cleaned.as_path();
    while let Some(name) = cur.file_name() {
        tail.push(name.to_os_string());
        let Some(parent) = cur.parent() else {
            break;
        };
        if let Ok(mut canon_parent) = fs::canonicalize(parent) {
            for seg in tail.into_iter().rev() {
                canon_parent.push(seg);
            }
            return canon_parent;
        }
        cur = parent;
    }
    cleaned
}

fn normalize_for_compare(path: &Path) -> String {
    let resolved = canonicalize_deepest_existing(path);
    let mut s = resolved.to_string_lossy().into_owned();
    if cfg!(windows) {
        if let Some(stripped) = s.strip_prefix(r"\\?\UNC\") {
            s = format!(r"\\{stripped}");
        } else if let Some(stripped) = s.strip_prefix(r"\\?\") {
            s = stripped.to_string();
        }
        s = s.replace('/', "\\");
        while s.len() > 3 && s.ends_with('\\') {
            s.pop();
        }
        s.to_ascii_lowercase()
    } else {
        while s.len() > 1 && s.ends_with('/') {
            s.pop();
        }
        s
    }
}

fn is_reserved_install_entry(segment: &str) -> bool {
    let lower = segment.to_ascii_lowercase();
    matches!(
        lower.as_str(),
        "resources"
            | "locales"
            | "swiftshader"
            | "version"
            | "bin"
            | "lib"
            | "usr"
            | "share"
            | "hacbox.exe"
            | "hacbox-cli.exe"
    ) || lower.starts_with("hacbox-cli.exe.")
}

fn check_install_dir_conflict(candidate: &Path, install_dir: &Path) -> Option<DataDirError> {
    let c = normalize_for_compare(candidate);
    let inst = normalize_for_compare(install_dir);
    if c.is_empty() || inst.is_empty() {
        return None;
    }
    if c == inst {
        return Some(DataDirError::SameOrContainsInstallDir);
    }
    let sep = if cfg!(windows) { '\\' } else { '/' };
    let c_prefix = if c.ends_with(sep) {
        c.clone()
    } else {
        format!("{c}{sep}")
    };
    if inst.starts_with(&c_prefix) {
        return Some(DataDirError::SameOrContainsInstallDir);
    }
    let inst_prefix = if inst.ends_with(sep) {
        inst
    } else {
        format!("{inst}{sep}")
    };
    if let Some(rel) = c.strip_prefix(&inst_prefix) {
        let first_seg = rel.split(sep).next().unwrap_or("");
        if first_seg.is_empty() || is_reserved_install_entry(first_seg) {
            return Some(DataDirError::ReservedInstallSubdir);
        }
    }
    None
}

/// Validates a candidate custom data directory:
/// - non-empty, no control characters, absolute, non-root;
/// - cannot be the application installation folder, contain it, or occupy reserved app
///   subdirectories (`resources/`, `locales/`, etc.), while allowing portable custom subfolders
///   such as `<install_dir>/profile` or `<install_dir>/data`;
/// - when `migrate` is true, cannot be nested inside or contain `current_dir`;
/// - creatable and writable (verified via a temporary probe file).
pub fn validate_custom_data_dir(
    target: &Path,
    install_dir: Option<&Path>,
    current_dir: &Path,
    migrate: bool,
) -> PlatformResult<PathBuf> {
    let raw = target.to_string_lossy();
    let trimmed = raw.trim();
    if trimmed.is_empty() {
        return Err(DataDirError::Empty.into());
    }
    if trimmed.contains('\0') || trimmed.contains('\r') || trimmed.contains('\n') {
        return Err(DataDirError::ControlChars.into());
    }
    let candidate = lexical_clean(Path::new(trimmed));
    if !candidate.is_absolute() {
        return Err(DataDirError::NotAbsolute.into());
    }
    if candidate.parent().is_none() {
        return Err(DataDirError::FilesystemRoot.into());
    }
    if let Ok(meta) = fs::metadata(&candidate)
        && !meta.is_dir()
    {
        return Err(DataDirError::TargetIsFile.into());
    }
    if let Some(inst) = install_dir
        && !inst.as_os_str().is_empty()
        && let Some(conflict) = check_install_dir_conflict(&candidate, inst)
    {
        return Err(conflict.into());
    }
    if migrate
        && !paths_equal(&candidate, current_dir)
        && (path_is_within(&candidate, current_dir) || path_is_within(current_dir, &candidate))
    {
        return Err(DataDirError::OverlapsCurrentDir.into());
    }

    let existed_before = candidate.exists();
    fs::create_dir_all(&candidate)?;
    let cleanup_if_created = || {
        if !existed_before {
            let _ = fs::remove_dir(&candidate);
        }
    };
    // Re-check overlap after directory creation to defeat symlink/junction tricks.
    if let Some(inst) = install_dir
        && !inst.as_os_str().is_empty()
        && let Some(conflict) = check_install_dir_conflict(&candidate, inst)
    {
        cleanup_if_created();
        return Err(conflict.into());
    }
    if migrate
        && !paths_equal(&candidate, current_dir)
        && (path_is_within(&candidate, current_dir) || path_is_within(current_dir, &candidate))
    {
        cleanup_if_created();
        return Err(DataDirError::OverlapsCurrentDir.into());
    }
    let probe = candidate.join(format!(".hacbox-write-probe.{}", std::process::id()));
    let write_res = (|| -> std::io::Result<()> {
        let mut f = fs::File::create(&probe)?;
        f.write_all(b"ok")
    })();
    let _ = fs::remove_file(&probe);
    if let Err(err) = write_res {
        cleanup_if_created();
        return Err(PlatformError::Io(err));
    }

    Ok(candidate)
}

/// Session-specific files and private rollback data remain in the original data directory.
fn is_local_data_entry(name: &str) -> bool {
    let lower = name.to_ascii_lowercase();
    matches!(
        lower.as_str(),
        "data-dir.json"
            | "service-endpoint.json"
            | "background-endpoint.json"
            | "agent-endpoint.json"
            | "agent-snapshots"
            | "sysproxy-ownership.json"
            | "renderer-gpu-probe"
            | "hacbox-core.sock"
    ) || lower.ends_with(".sock")
        || lower.ends_with(".lock")
        || lower.ends_with(".tmp")
        || lower.starts_with(".hacbox-write-probe")
}

/// Transient runtime/cache/journal files that must never be copied across data directories.
fn is_transient_entry(name: &str) -> bool {
    let lower = name.to_ascii_lowercase();
    matches!(
        lower.as_str(),
        "cache.db"
            | "cache.db-wal"
            | "cache.db-shm"
            | ".publish-journal.json"
            | ".sync-ruleset-publish.json"
    ) || lower.ends_with(".tmp")
        || lower.ends_with(".lock")
        || lower.ends_with(".bak")
        || lower.starts_with(".runtime-")
}

/// Non-destructively copies persistent state and assets (`hacbox-state.json`, `hacbox-traffic.json`,
/// `rulesets/`, `runtime/`, `updates/`, `app-icons/`, etc.) from `src` to `dst`, skipping transient
/// lock/socket/endpoint/journal/cache files, agent credentials and history. Returns the number of files copied.
pub fn migrate_data_dir_contents(src: &Path, dst: &Path) -> PlatformResult<usize> {
    if !src.exists() {
        fs::create_dir_all(dst)?;
        return Ok(0);
    }
    if paths_equal(src, dst) {
        return Ok(0);
    }
    if path_is_within(dst, src) || path_is_within(src, dst) {
        return Err(DataDirError::OverlapsCurrentDir.into());
    }
    fs::create_dir_all(dst)?;
    if path_is_within(dst, src) || path_is_within(src, dst) {
        return Err(DataDirError::OverlapsCurrentDir.into());
    }
    copy_dir_filtered(src, dst, true)
}

fn copy_dir_filtered(src: &Path, dst: &Path, is_root: bool) -> PlatformResult<usize> {
    let mut copied = 0usize;
    for entry_res in fs::read_dir(src)? {
        let entry = entry_res?;
        let file_name = entry.file_name();
        let name_str = file_name.to_string_lossy();
        if (is_root && is_local_data_entry(&name_str))
            || is_transient_entry(&name_str)
            || name_str.eq_ignore_ascii_case("agent-remote-secrets.json")
            || name_str.eq_ignore_ascii_case("agent-audit.jsonl")
            || name_str.starts_with(".agent-")
        {
            continue;
        }
        let src_path = entry.path();
        let dst_path = dst.join(&file_name);
        let ft = entry.file_type()?;
        if ft.is_symlink() {
            continue;
        }
        if ft.is_dir() {
            fs::create_dir_all(&dst_path)?;
            copied += copy_dir_filtered(&src_path, &dst_path, false)?;
        } else if ft.is_file() {
            match fs::copy(&src_path, &dst_path) {
                Ok(_) => copied += 1,
                Err(err)
                    if name_str.to_ascii_lowercase().ends_with(".log")
                        && (err.kind() == std::io::ErrorKind::PermissionDenied
                            || err.raw_os_error() == Some(32)
                            || err.raw_os_error() == Some(33)) =>
                {
                    // Skip actively locked rotating log files rather than aborting state migration.
                    continue;
                }
                Err(err) => return Err(PlatformError::Io(err)),
            }
        }
    }
    Ok(copied)
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::time::{SystemTime, UNIX_EPOCH};

    fn unique_tmp_dir(tag: &str) -> PathBuf {
        let nanos = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .unwrap()
            .as_nanos();
        let dir = std::env::temp_dir().join(format!(
            "hacbox-platform-{tag}-{}-{nanos}",
            std::process::id()
        ));
        fs::create_dir_all(&dir).unwrap();
        dir
    }

    #[test]
    fn pointer_roundtrip_and_clear() {
        let def_dir = unique_tmp_dir("ptr");
        let custom = unique_tmp_dir("custom");

        assert_eq!(read_custom_data_dir(&def_dir), None);
        write_custom_data_dir(&def_dir, Some(&custom)).unwrap();
        assert_eq!(read_custom_data_dir(&def_dir), Some(custom.clone()));

        // Verify JSON schema matches Go `core-daemon/cmd/hacbox-core/main.go`.
        let raw = fs::read_to_string(def_dir.join(DATA_DIR_POINTER_FILE)).unwrap();
        assert!(raw.contains("\"dataDir\""));

        write_custom_data_dir(&def_dir, None).unwrap();
        assert_eq!(read_custom_data_dir(&def_dir), None);

        let _ = fs::remove_dir_all(&def_dir);
        let _ = fs::remove_dir_all(&custom);
    }

    #[test]
    fn validation_allows_portable_install_subdir_and_rejects_unsafe_paths() {
        let base = unique_tmp_dir("val");
        let install = base.join("install");
        let current = base.join("current");
        let ok_target = base.join("new-data");
        let portable_target = install.join("profile");
        let existing_file = base.join("file.txt");
        fs::create_dir_all(&install).unwrap();
        fs::create_dir_all(&current).unwrap();
        fs::write(&existing_file, b"not-a-dir").unwrap();

        assert!(matches!(
            validate_custom_data_dir(Path::new("relative/dir"), Some(&install), &current, true),
            Err(PlatformError::DataDir(DataDirError::NotAbsolute))
        ));
        assert!(matches!(
            validate_custom_data_dir(&install, Some(&install), &current, true),
            Err(PlatformError::DataDir(
                DataDirError::SameOrContainsInstallDir
            ))
        ));
        assert!(matches!(
            validate_custom_data_dir(&base, Some(&install), &current, true),
            Err(PlatformError::DataDir(
                DataDirError::SameOrContainsInstallDir
            ))
        ));
        for reserved in [
            "resources",
            "Resources",
            "locales",
            "swiftshader",
            "version",
        ] {
            assert!(matches!(
                validate_custom_data_dir(&install.join(reserved), Some(&install), &current, true),
                Err(PlatformError::DataDir(DataDirError::ReservedInstallSubdir))
            ));
            assert!(matches!(
                validate_custom_data_dir(
                    &install.join(reserved).join("nested"),
                    Some(&install),
                    &current,
                    true
                ),
                Err(PlatformError::DataDir(DataDirError::ReservedInstallSubdir))
            ));
        }
        assert!(matches!(
            validate_custom_data_dir(&existing_file, Some(&install), &current, true),
            Err(PlatformError::DataDir(DataDirError::TargetIsFile))
        ));
        assert!(matches!(
            validate_custom_data_dir(&current.join("nested"), Some(&install), &current, true),
            Err(PlatformError::DataDir(DataDirError::OverlapsCurrentDir))
        ));

        // Portable custom subfolder inside install dir (e.g., D:\Apps\HacBox\profile) is allowed.
        let portable_validated =
            validate_custom_data_dir(&portable_target, Some(&install), &current, true).unwrap();
        assert_eq!(portable_validated, portable_target);
        assert!(portable_target.is_dir());

        let validated =
            validate_custom_data_dir(&ok_target, Some(&install), &current, true).unwrap();
        assert_eq!(validated, ok_target);
        assert!(ok_target.is_dir());

        let _ = fs::remove_dir_all(&base);
    }

    #[test]
    fn migrate_leaves_agent_endpoint_credentials_and_history_in_place() {
        let base = unique_tmp_dir("agent-migration");
        let src = base.join("src");
        let dst = base.join("dst");
        let private = [
            "agent-endpoint.json",
            "agent-remote-secrets.json",
            "nested/Agent-Remote-Secrets.json",
            "agent-remote.lock",
            "agent-snapshots/snapshot.json",
            "agent.lock",
            "core.lock",
            "agent-session.sock",
            ".agent-pending",
            "logs/.agent-pending",
            "logs/agent-audit.jsonl",
        ];
        for name in private {
            let path = src.join(name);
            fs::create_dir_all(path.parent().unwrap()).unwrap();
            fs::write(path, b"private").unwrap();
        }
        fs::write(src.join("logs/application.log"), b"public").unwrap();
        assert_eq!(migrate_data_dir_contents(&src, &dst).unwrap(), 1);
        assert!(dst.join("logs/application.log").is_file());
        assert!(!dst.join("agent-snapshots").exists());
        for name in private {
            assert_eq!(fs::read(src.join(name)).unwrap(), b"private");
            assert!(!dst.join(name).exists());
        }
        let _ = fs::remove_dir_all(base);
    }

    #[test]
    fn migrate_copies_persistent_state_and_skips_transient_endpoints() {
        let base = unique_tmp_dir("mig");
        let src = base.join("src");
        let dst = base.join("dst");
        fs::create_dir_all(src.join("rulesets")).unwrap();
        fs::write(src.join("hacbox-state.json"), r#"{"ok":true}"#).unwrap();
        fs::write(src.join("rulesets").join("cn.srs"), b"srs").unwrap();
        fs::write(src.join("service-endpoint.json"), r#"{"pid":1}"#).unwrap();
        fs::write(src.join("background-endpoint.json"), r#"{"pid":2}"#).unwrap();
        fs::write(src.join("data-dir.json"), r#"{"dataDir":"x"}"#).unwrap();
        fs::write(src.join("renderer-gpu-probe"), b"1").unwrap();

        let count = migrate_data_dir_contents(&src, &dst).unwrap();
        assert_eq!(count, 2);
        assert!(dst.join("hacbox-state.json").is_file());
        assert!(dst.join("rulesets").join("cn.srs").is_file());
        assert!(!dst.join("service-endpoint.json").exists());
        assert!(!dst.join("background-endpoint.json").exists());
        assert!(!dst.join("data-dir.json").exists());
        assert!(!dst.join("renderer-gpu-probe").exists());
        // Source remains completely untouched.
        assert!(src.join("hacbox-state.json").is_file());

        let _ = fs::remove_dir_all(&base);
    }

    #[test]
    fn validation_blocks_dotdot_traversal_and_parent_migration_and_handles_bom() {
        let base = unique_tmp_dir("adv-val");
        let install = base.join("install");
        let current = base.join("parent").join("current");
        let sibling = base.join("other");
        fs::create_dir_all(&install).unwrap();
        fs::create_dir_all(&current).unwrap();
        fs::create_dir_all(&sibling).unwrap();

        // Non-existent path containing `..` resolving to `install` itself or a reserved app subdir MUST be rejected!
        let sneaky_install_root = sibling.join("..").join("install");
        assert!(matches!(
            validate_custom_data_dir(&sneaky_install_root, Some(&install), &current, true),
            Err(PlatformError::DataDir(
                DataDirError::SameOrContainsInstallDir
            ))
        ));
        let sneaky_resources = sibling
            .join("..")
            .join("install")
            .join("resources")
            .join("sub");
        assert!(matches!(
            validate_custom_data_dir(&sneaky_resources, Some(&install), &current, true),
            Err(PlatformError::DataDir(DataDirError::ReservedInstallSubdir))
        ));

        let sneaky_nested = sibling
            .join("..")
            .join("parent")
            .join("current")
            .join("nonexistent-nested");
        assert!(matches!(
            validate_custom_data_dir(&sneaky_nested, Some(&install), &current, true),
            Err(PlatformError::DataDir(DataDirError::OverlapsCurrentDir))
        ));

        // Migrating into an ancestor containing `current` MUST also be rejected.
        let parent_dir = base.join("parent");
        assert!(matches!(
            validate_custom_data_dir(&parent_dir, Some(&install), &current, true),
            Err(PlatformError::DataDir(DataDirError::OverlapsCurrentDir))
        ));

        // UTF-8 BOM in data-dir.json must still parse cleanly.
        let ptr_home = base.join("bom-home");
        let custom = base.join("bom-target");
        fs::create_dir_all(&ptr_home).unwrap();
        fs::create_dir_all(&custom).unwrap();
        let bom_json = format!(
            "\u{feff}{}",
            serde_json::json!({ "dataDir": custom.to_string_lossy() })
        );
        fs::write(ptr_home.join(DATA_DIR_POINTER_FILE), bom_json).unwrap();
        assert_eq!(read_custom_data_dir(&ptr_home), Some(custom));

        // Transient journals, .bak files, .runtime-* dirs, and root cache.db* must be skipped.
        let dst = base.join("clean-dst");
        fs::create_dir_all(current.join("rulesets").join(".runtime-abc")).unwrap();
        fs::write(current.join("hacbox-state.json"), b"{}").unwrap();
        fs::write(current.join("cache.db"), b"root-cache").unwrap();
        fs::write(current.join("rulesets").join("cn.srs"), b"ok").unwrap();
        fs::write(current.join("rulesets").join(".publish-journal.json"), b"j").unwrap();
        fs::write(
            current.join("rulesets").join(".sync-ruleset-publish.json"),
            b"j",
        )
        .unwrap();
        fs::write(current.join("rulesets").join("cn.srs.123.bak"), b"b").unwrap();
        fs::write(
            current.join("rulesets").join(".runtime-abc").join("cn.srs"),
            b"snap",
        )
        .unwrap();
        let copied = migrate_data_dir_contents(&current, &dst).unwrap();
        assert_eq!(copied, 2);
        assert!(dst.join("hacbox-state.json").is_file());
        assert!(dst.join("rulesets").join("cn.srs").is_file());
        assert!(!dst.join("cache.db").exists());
        assert!(!dst.join("rulesets").join(".publish-journal.json").exists());
        assert!(
            !dst.join("rulesets")
                .join(".sync-ruleset-publish.json")
                .exists()
        );
        assert!(!dst.join("rulesets").join("cn.srs.123.bak").exists());
        assert!(!dst.join("rulesets").join(".runtime-abc").exists());

        let _ = fs::remove_dir_all(&base);
    }
}
