//! Custom data directory bootstrap pointer (`data-dir.json`), path safety validation,
//! and non-destructive state migration shared across Windows, Linux, and macOS.

use std::fs;
use std::io::Write;
use std::path::{Path, PathBuf};

use serde::{Deserialize, Serialize};
use thiserror::Error;

use crate::target::PlatformKind;
use crate::traits::{PlatformError, PlatformResult};

/// These choices apply only to the directory pair the user confirmed.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum TailscaleChoice {
    SignInAgain,
    KeepDestination,
}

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
    #[error("target data directory is not writable")]
    TargetNotWritable,
    #[error("cannot read source data directory entry: {0}")]
    MigrationSourceReadDenied(String),
    #[error("Tailscale identity requires confirmation: {0:?}")]
    TailscaleConfirmation(TailscaleChoice),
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
        PlatformKind::MacOS => std::env::home_dir()
            .unwrap_or_else(std::env::temp_dir)
            .join("Library/Application Support/HacBox"),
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
    // A macOS bundle is sealed as one unit, including Contents/Resources
    // and sibling directories of the executable. A profile belongs outside it.
    if install_dir.ends_with("Contents/MacOS")
        && let Some(bundle) = install_dir.ancestors().nth(2)
        && bundle
            .extension()
            .is_some_and(|ext| ext.eq_ignore_ascii_case("app"))
        && path_is_within(candidate, bundle)
    {
        return Some(DataDirError::ReservedInstallSubdir);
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
    if let Err(err) = fs::create_dir_all(&candidate) {
        if err.kind() == std::io::ErrorKind::PermissionDenied {
            return Err(DataDirError::TargetNotWritable.into());
        }
        return Err(PlatformError::Io(err));
    }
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
        if err.kind() == std::io::ErrorKind::PermissionDenied {
            return Err(DataDirError::TargetNotWritable.into());
        }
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
            | "macos-proxy.json"
            | "renderer-gpu-probe"
            | "hacbox-core.sock"
            | "tmp"
    ) || lower.ends_with(".sock")
        || lower.ends_with(".lock")
        || lower.ends_with(".tmp")
        || lower.starts_with(".hacbox-write-probe")
}

/// Leftover Chromium / Electron profile caches from v0.2.x that Rune never uses.
fn is_legacy_electron_entry(name: &str) -> bool {
    let lower = name.to_ascii_lowercase();
    matches!(
        lower.as_str(),
        "blob_storage"
            | "cache"
            | "code cache"
            | "crashpad"
            | "dawngraphitecache"
            | "dawnwebgpucache"
            | "dictionaries"
            | "dips"
            | "dips-shm"
            | "dips-wal"
            | "gpucache"
            | "local state"
            | "local storage"
            | "network"
            | "preferences"
            | "session storage"
            | "shared dictionary"
            | "sharedstorage"
            | "sharedstorage-wal"
            | "transportsecurity"
            | "visited links"
    )
}

fn is_access_or_lock_error(err: &std::io::Error) -> bool {
    err.kind() == std::io::ErrorKind::PermissionDenied
        || (cfg!(windows) && matches!(err.raw_os_error(), Some(32 | 33)))
}

fn source_error(path: &str, err: std::io::Error) -> PlatformError {
    if is_access_or_lock_error(&err) {
        if path == TS_PATH || path.starts_with("runtime/tailscale/") {
            return DataDirError::TailscaleConfirmation(TailscaleChoice::SignInAgain).into();
        }
        return DataDirError::MigrationSourceReadDenied(path.to_owned()).into();
    }
    err.into()
}

fn target_error(err: std::io::Error) -> PlatformError {
    if err.kind() == std::io::ErrorKind::PermissionDenied {
        DataDirError::TargetNotWritable.into()
    } else {
        err.into()
    }
}

const TS_PATH: &str = "runtime/tailscale";

/// Check before stopping the core. Never merge two devices' state or switch
/// identities based only on whether the desktop process could open a folder.
pub fn check_tailscale_migration(
    src: &Path,
    dst: &Path,
    choice: Option<TailscaleChoice>,
) -> PlatformResult<bool> {
    let occupied = match fs::read_dir(dst.join(TS_PATH)) {
        Ok(mut entries) => entries.next().is_some(),
        Err(e) if e.kind() == std::io::ErrorKind::NotFound => false,
        Err(e) if is_access_or_lock_error(&e) => true,
        Err(e) => return Err(target_error(e)),
    };
    if occupied {
        if choice != Some(TailscaleChoice::KeepDestination) {
            return Err(
                DataDirError::TailscaleConfirmation(TailscaleChoice::KeepDestination).into(),
            );
        }
        return Ok(false);
    }
    if choice != Some(TailscaleChoice::SignInAgain) {
        match fs::symlink_metadata(src.join(TS_PATH)) {
            Ok(meta) if meta.is_symlink() => {
                return Err(
                    DataDirError::TailscaleConfirmation(TailscaleChoice::SignInAgain).into(),
                );
            }
            Ok(_) => {
                fs::read_dir(src.join(TS_PATH)).map_err(|e| source_error(TS_PATH, e))?;
                return Ok(true);
            }
            Err(e) if e.kind() == std::io::ErrorKind::NotFound => {}
            Err(e) => return Err(source_error(TS_PATH, e)),
        }
    }
    Ok(false)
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

/// Copy persistent data while leaving the original directory intact. Session
/// files, agent credentials and history stay local to the source.
pub fn migrate_data_dir_contents(
    src: &Path,
    dst: &Path,
    choice: Option<TailscaleChoice>,
) -> PlatformResult<usize> {
    if paths_equal(src, dst) {
        return Ok(0);
    }
    if path_is_within(dst, src) || path_is_within(src, dst) {
        return Err(DataDirError::OverlapsCurrentDir.into());
    }
    let entries = fs::read_dir(src).map_err(|e| source_error(".", e))?;
    fs::create_dir_all(dst).map_err(target_error)?;
    if path_is_within(dst, src) || path_is_within(src, dst) {
        return Err(DataDirError::OverlapsCurrentDir.into());
    }
    if !check_tailscale_migration(src, dst, choice)? {
        return copy_dir_filtered(entries, dst, "");
    }

    // Stage the identity before touching existing configuration. A locked file
    // may still require confirmation even when the directory itself is readable.
    let ts = fs::read_dir(src.join(TS_PATH)).map_err(|e| source_error(TS_PATH, e))?;
    fs::create_dir_all(dst.join("runtime")).map_err(target_error)?;
    let target = dst.join(TS_PATH);
    let staging = dst.join("runtime").join(migration_temp_name());
    let mut builder = fs::DirBuilder::new();
    builder.recursive(false);
    #[cfg(unix)]
    {
        use std::os::unix::fs::DirBuilderExt;
        builder.mode(0o700);
    }
    builder.create(&staging).map_err(target_error)?;
    let result = (|| {
        let n = copy_dir_filtered(ts, &staging, TS_PATH)?;
        let copied = copy_dir_filtered(entries, dst, "")?;
        // Windows cannot rename a directory over an empty directory left by
        // an earlier migration. remove_dir never removes a populated folder.
        if let Err(err) = fs::remove_dir(&target)
            && err.kind() != std::io::ErrorKind::NotFound
        {
            return Err(target_error(err));
        }
        fs::rename(&staging, &target).map_err(target_error)?;
        Ok(copied + n)
    })();
    if result.is_err() {
        let _ = fs::remove_dir_all(&staging);
    }
    result
}

fn migration_temp_name() -> String {
    use std::sync::atomic::{AtomicU64, Ordering};
    static NEXT: AtomicU64 = AtomicU64::new(0);
    format!(
        ".runtime-migrate-{}-{}",
        std::process::id(),
        NEXT.fetch_add(1, Ordering::Relaxed)
    )
}

/// A failed read, write or rename must leave an existing destination intact.
#[cfg(test)]
fn copy_file_atomic(src: &mut fs::File, dst: &Path) -> PlatformResult<()> {
    copy_file_atomic_with_sync(src, dst, true)
}

fn copy_file_atomic_with_sync(
    src: &mut fs::File,
    dst: &Path,
    durable_sync: bool,
) -> PlatformResult<()> {
    let tmp = dst.with_file_name(migration_temp_name());
    let mut options = fs::OpenOptions::new();
    options.write(true).create_new(true);
    #[cfg(unix)]
    {
        use std::os::unix::fs::{OpenOptionsExt, PermissionsExt};
        options.mode(src.metadata()?.permissions().mode() & 0o777);
    }
    let mut file = options.open(&tmp).map_err(target_error)?;
    let result = (|| {
        std::io::copy(src, &mut file)?;
        if durable_sync {
            file.sync_all()?;
        }
        drop(file);
        fs::rename(&tmp, dst).map_err(target_error)
    })();
    if result.is_err() {
        let _ = fs::remove_file(&tmp);
    }
    result
}

/// Rebuildable icon and dashboard asset caches still use atomic temp+rename,
/// but skip per-file fsync to avoid hundreds of barrier flushes on HDD/USB.
fn needs_durable_sync(rel: &str) -> bool {
    let lower = rel.to_ascii_lowercase();
    !(lower.starts_with("app-icons/") || lower.starts_with("runtime/sb-dashboard/"))
}

fn copy_dir_filtered(entries: fs::ReadDir, dst: &Path, rel_prefix: &str) -> PlatformResult<usize> {
    let mut copied = 0usize;
    for entry in entries {
        let entry = entry.map_err(|e| source_error(rel_prefix, e))?;
        let file_name = entry.file_name();
        let name = file_name.to_string_lossy();
        if (rel_prefix.is_empty()
            && (is_local_data_entry(&name) || is_legacy_electron_entry(&name)))
            || is_transient_entry(&name)
            || name.eq_ignore_ascii_case("agent-remote-secrets.json")
            || name.eq_ignore_ascii_case("agent-audit.jsonl")
            || name.starts_with(".agent-")
        {
            continue;
        }
        let rel = if rel_prefix.is_empty() {
            name.to_string()
        } else {
            format!("{rel_prefix}/{name}")
        };
        if rel == TS_PATH || (cfg!(windows) && rel.eq_ignore_ascii_case(TS_PATH)) {
            continue;
        }
        let src_path = entry.path();
        let dst_path = dst.join(&file_name);
        let optional = rel.eq_ignore_ascii_case("runtime/taildrop")
            || rel.to_ascii_lowercase().starts_with("runtime/taildrop/")
            || name.to_ascii_lowercase().ends_with(".log");
        let ft = entry.file_type().map_err(|e| source_error(&rel, e))?;
        if ft.is_symlink() {
            continue;
        }
        if ft.is_dir() {
            let children = match fs::read_dir(&src_path) {
                Ok(entries) => entries,
                Err(err) if optional && is_access_or_lock_error(&err) => continue,
                Err(err) => return Err(source_error(&rel, err)),
            };
            fs::create_dir_all(&dst_path).map_err(target_error)?;
            copied += copy_dir_filtered(children, &dst_path, &rel)?;
        } else if ft.is_file() {
            let mut src_file = match fs::File::open(&src_path) {
                Ok(file) => file,
                Err(err) if optional && is_access_or_lock_error(&err) => continue,
                Err(err) => return Err(source_error(&rel, err)),
            };
            copy_file_atomic_with_sync(&mut src_file, &dst_path, needs_durable_sync(&rel))?;
            copied += 1;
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
        assert_eq!(migrate_data_dir_contents(&src, &dst, None).unwrap(), 1);
        assert!(dst.join("logs/application.log").is_file());
        assert!(!dst.join("agent-snapshots").exists());
        for name in private {
            assert_eq!(fs::read(src.join(name)).unwrap(), b"private");
            assert!(!dst.join(name).exists());
        }
        let _ = fs::remove_dir_all(base);
    }

    #[test]
    fn macos_signed_bundle_cannot_contain_a_profile() {
        let base = unique_tmp_dir("macos-bundle");
        let bundle = base.join("HacBox.app");
        let bin = bundle.join("Contents/MacOS");
        fs::create_dir_all(&bin).unwrap();
        for rel in ["Contents/Resources", "Contents/MacOS/profile", "data"] {
            assert!(matches!(
                validate_custom_data_dir(&bundle.join(rel), Some(&bin), &base, false),
                Err(PlatformError::DataDir(DataDirError::ReservedInstallSubdir))
            ));
            assert!(!bundle.join(rel).exists());
        }
        assert!(validate_custom_data_dir(&base.join("Data"), Some(&bin), &base, false).is_ok());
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
        fs::write(src.join("macos-proxy.json"), b"private snapshot").unwrap();
        fs::write(src.join("data-dir.json"), r#"{"dataDir":"x"}"#).unwrap();
        fs::write(src.join("renderer-gpu-probe"), b"1").unwrap();

        let count = migrate_data_dir_contents(&src, &dst, None).unwrap();
        assert_eq!(count, 2);
        assert!(dst.join("hacbox-state.json").is_file());
        assert!(dst.join("rulesets").join("cn.srs").is_file());
        assert!(!dst.join("service-endpoint.json").exists());
        assert!(!dst.join("background-endpoint.json").exists());
        assert!(!dst.join("macos-proxy.json").exists());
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
        let copied = migrate_data_dir_contents(&current, &dst, None).unwrap();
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

    #[test]
    fn migrating_into_existing_identity_requires_the_matching_choice() {
        let base = unique_tmp_dir("identity");
        let src = base.join("source");
        let dst = base.join("target");
        for (root, id) in [(&src, "current"), (&dst, "previous")] {
            fs::create_dir_all(root.join(TS_PATH)).unwrap();
            fs::write(root.join(TS_PATH).join("tailscaled.state"), id).unwrap();
            fs::write(root.join("hacbox-state.json"), id).unwrap();
        }
        for choice in [None, Some(TailscaleChoice::SignInAgain)] {
            assert!(matches!(
                migrate_data_dir_contents(&src, &dst, choice),
                Err(PlatformError::DataDir(DataDirError::TailscaleConfirmation(
                    TailscaleChoice::KeepDestination
                )))
            ));
            assert_eq!(
                fs::read(dst.join("hacbox-state.json")).unwrap(),
                b"previous"
            );
        }
        migrate_data_dir_contents(&src, &dst, Some(TailscaleChoice::KeepDestination)).unwrap();
        assert_eq!(fs::read(dst.join("hacbox-state.json")).unwrap(), b"current");
        assert_eq!(
            fs::read(dst.join(TS_PATH).join("tailscaled.state")).unwrap(),
            b"previous"
        );
        assert_eq!(
            fs::read(src.join(TS_PATH).join("tailscaled.state")).unwrap(),
            b"current"
        );
        fs::remove_dir_all(base).unwrap();
    }

    #[test]
    fn failed_read_preserves_previous_file_and_allows_retry() {
        let base = unique_tmp_dir("retry");
        let dst = base.join("hacbox-state.json");
        let src = base.join("source");
        fs::write(&dst, b"previous").unwrap();
        let mut write_only = fs::File::create(&src).unwrap();
        write_only.write_all(b"current").unwrap();
        assert!(copy_file_atomic(&mut write_only, &dst).is_err());
        drop(write_only);
        assert_eq!(fs::read(&dst).unwrap(), b"previous");
        assert_eq!(fs::read_dir(&base).unwrap().count(), 2);
        copy_file_atomic(&mut fs::File::open(src).unwrap(), &dst).unwrap();
        assert_eq!(fs::read(dst).unwrap(), b"current");
        fs::remove_dir_all(base).unwrap();
    }

    #[test]
    fn missing_source_is_not_a_successful_empty_migration() {
        let base = unique_tmp_dir("missing-root");
        let dst = base.join("target");
        assert!(migrate_data_dir_contents(&base.join("missing"), &dst, None).is_err());
        assert!(!dst.exists());
        fs::remove_dir_all(base).unwrap();
    }

    #[cfg(unix)]
    #[test]
    fn migrated_private_files_remain_private() {
        use std::os::unix::fs::PermissionsExt;
        let base = unique_tmp_dir("private");
        let src = base.join("src");
        let dst = base.join("dst");
        fs::create_dir_all(src.join(TS_PATH)).unwrap();
        let paths = ["hacbox-state.json", "runtime/tailscale/tailscaled.state"];
        for path in paths {
            fs::write(src.join(path), b"private").unwrap();
            fs::set_permissions(src.join(path), fs::Permissions::from_mode(0o600)).unwrap();
        }
        migrate_data_dir_contents(&src, &dst, None).unwrap();
        for path in paths {
            assert_eq!(
                fs::metadata(dst.join(path)).unwrap().permissions().mode() & 0o777,
                0o600
            );
        }
        assert_eq!(
            fs::metadata(dst.join(TS_PATH))
                .unwrap()
                .permissions()
                .mode()
                & 0o077,
            0
        );
        fs::remove_dir_all(base).unwrap();
    }

    #[cfg(windows)]
    #[test]
    fn locked_identity_file_does_not_publish_a_partial_directory() {
        use std::os::windows::fs::OpenOptionsExt;
        let base = unique_tmp_dir("locked-state");
        let src = base.join("src");
        let dst = base.join("dst");
        fs::create_dir_all(src.join(TS_PATH)).unwrap();
        fs::create_dir_all(dst.join(TS_PATH)).unwrap();
        fs::write(src.join("hacbox-state.json"), b"current").unwrap();
        fs::write(dst.join("hacbox-state.json"), b"backup").unwrap();
        let state = src.join(TS_PATH).join("tailscaled.state");
        fs::write(&state, b"identity").unwrap();
        fs::write(src.join(TS_PATH).join("other"), b"other").unwrap();
        let locked = fs::OpenOptions::new()
            .read(true)
            .share_mode(0)
            .open(state)
            .unwrap();
        assert!(matches!(
            migrate_data_dir_contents(&src, &dst, None),
            Err(PlatformError::DataDir(DataDirError::TailscaleConfirmation(
                TailscaleChoice::SignInAgain
            )))
        ));
        assert_eq!(fs::read_dir(dst.join(TS_PATH)).unwrap().count(), 0);
        assert_eq!(fs::read_dir(dst.join("runtime")).unwrap().count(), 1);
        assert_eq!(fs::read(dst.join("hacbox-state.json")).unwrap(), b"backup");
        drop(locked);
        assert_eq!(migrate_data_dir_contents(&src, &dst, None).unwrap(), 3);
        assert_eq!(fs::read(dst.join("hacbox-state.json")).unwrap(), b"current");
        assert_eq!(
            fs::read(dst.join(TS_PATH).join("tailscaled.state")).unwrap(),
            b"identity"
        );
        fs::remove_dir_all(base).unwrap();
    }

    #[test]
    fn migrate_skips_legacy_electron_caches_and_preserves_readable_tailscale() {
        let base = unique_tmp_dir("legacy-electron");
        let src = base.join("src");
        let dst = base.join("dst");
        fs::create_dir_all(src.join("Cache/Cache_Data")).unwrap();
        fs::create_dir_all(src.join("Code Cache/js")).unwrap();
        fs::create_dir_all(src.join("GPUCache")).unwrap();
        fs::create_dir_all(src.join("Network")).unwrap();
        fs::create_dir_all(src.join("tmp")).unwrap();
        fs::create_dir_all(src.join("runtime/tailscale")).unwrap();
        fs::write(src.join("Cache/Cache_Data/data_0"), b"junk").unwrap();
        fs::write(src.join("Code Cache/js/idx"), b"junk").unwrap();
        fs::write(src.join("GPUCache/index"), b"junk").unwrap();
        fs::write(src.join("Network/Cookies"), b"junk").unwrap();
        fs::write(src.join("tmp/stage.bin"), b"junk").unwrap();
        fs::write(src.join("Preferences"), b"{}").unwrap();
        fs::write(src.join("DIPS"), b"db").unwrap();
        fs::write(src.join("hacbox-state.json"), b"{}").unwrap();
        fs::write(src.join("runtime/tailscale/tailscaled.state"), b"ts").unwrap();

        let copied = migrate_data_dir_contents(&src, &dst, None).unwrap();
        assert_eq!(copied, 2);
        assert!(dst.join("hacbox-state.json").is_file());
        assert!(dst.join("runtime/tailscale/tailscaled.state").is_file());
        assert!(!dst.join("Cache").exists());
        assert!(!dst.join("Code Cache").exists());
        assert!(!dst.join("GPUCache").exists());
        assert!(!dst.join("Network").exists());
        assert!(!dst.join("tmp").exists());
        assert!(!dst.join("Preferences").exists());
        assert!(!dst.join("DIPS").exists());

        let _ = fs::remove_dir_all(&base);
    }

    #[cfg(windows)]
    #[test]
    fn migrate_confirms_unreadable_tailscale_and_classifies_source_read_denied() {
        use std::os::windows::fs::OpenOptionsExt;
        use std::process::Command;

        struct DenyAclGuard(PathBuf);
        impl Drop for DenyAclGuard {
            fn drop(&mut self) {
                let _ = Command::new("icacls")
                    .arg(&self.0)
                    .args(["/remove:d", "*S-1-1-0"])
                    .output();
            }
        }

        // Always verify PermissionDenied classification directly, independent of runner elevation.
        let denied_io = || std::io::Error::new(std::io::ErrorKind::PermissionDenied, "denied");
        assert!(matches!(
            source_error(TS_PATH, denied_io()),
            PlatformError::DataDir(DataDirError::TailscaleConfirmation(
                TailscaleChoice::SignInAgain
            ))
        ));
        assert!(matches!(
            source_error("runtime/tailscale/tailscaled.state", denied_io()),
            PlatformError::DataDir(DataDirError::TailscaleConfirmation(
                TailscaleChoice::SignInAgain
            ))
        ));
        assert!(matches!(
            source_error("rulesets/locked", denied_io()),
            PlatformError::DataDir(DataDirError::MigrationSourceReadDenied(ref p))
                if p == "rulesets/locked"
        ));
        assert!(matches!(
            target_error(denied_io()),
            PlatformError::DataDir(DataDirError::TargetNotWritable)
        ));

        let base = unique_tmp_dir("win-tailscale-acl");
        let src = base.join("src");
        let dst = base.join("dst");
        let ts_dir = src.join("runtime").join("tailscale");
        let ts_state = ts_dir.join("tailscaled.state");
        fs::create_dir_all(&ts_dir).unwrap();
        fs::write(src.join("hacbox-state.json"), b"{\"ok\":true}").unwrap();
        fs::write(&ts_state, b"secret").unwrap();

        // Kernel share_mode(0) locks cannot be bypassed even by elevated Windows CI runners.
        let locked_ts = fs::OpenOptions::new()
            .read(true)
            .share_mode(0)
            .open(&ts_state)
            .unwrap();
        assert!(matches!(
            migrate_data_dir_contents(&src, &dst, None),
            Err(PlatformError::DataDir(DataDirError::TailscaleConfirmation(
                TailscaleChoice::SignInAgain
            )))
        ));
        assert!(!dst.join("hacbox-state.json").exists());
        let copied =
            migrate_data_dir_contents(&src, &dst, Some(TailscaleChoice::SignInAgain)).unwrap();
        assert_eq!(copied, 1);
        assert!(dst.join("hacbox-state.json").is_file());
        assert!(!dst.join("runtime").join("tailscale").exists());
        drop(locked_ts);

        // A non-skippable unreadable source file must surface MigrationSourceReadDenied
        // rather than misreporting TargetNotWritable.
        let dst_locked_file = base.join("dst-locked-file");
        let locked_ruleset = src.join("rulesets").join("locked.srs");
        fs::create_dir_all(locked_ruleset.parent().unwrap()).unwrap();
        fs::write(&locked_ruleset, b"ruleset").unwrap();
        let locked_rs = fs::OpenOptions::new()
            .read(true)
            .share_mode(0)
            .open(&locked_ruleset)
            .unwrap();
        let err =
            migrate_data_dir_contents(&src, &dst_locked_file, Some(TailscaleChoice::SignInAgain))
                .unwrap_err();
        assert!(
            matches!(
                err,
                PlatformError::DataDir(DataDirError::MigrationSourceReadDenied(ref p))
                    if p == "rulesets/locked.srs"
            ),
            "expected MigrationSourceReadDenied(rulesets/locked.srs), got {err:?}"
        );
        drop(locked_rs);
        fs::remove_file(&locked_ruleset).unwrap();

        // When the host enforces NTFS directory deny ACLs (standard non-elevated Windows sessions),
        // also exercise live directory-level PermissionDenied on both Tailscale and rulesets.
        let _ts_guard = DenyAclGuard(ts_dir.clone());
        let deny = Command::new("icacls")
            .arg(&ts_dir)
            .args(["/deny", "*S-1-1-0:(F)"])
            .status()
            .expect("icacls must run");
        if deny.success() && fs::read_dir(&ts_dir).is_err() {
            let dst_acl = base.join("dst-acl");
            assert!(matches!(
                migrate_data_dir_contents(&src, &dst_acl, None),
                Err(PlatformError::DataDir(DataDirError::TailscaleConfirmation(
                    TailscaleChoice::SignInAgain
                )))
            ));
            assert!(!dst_acl.join("hacbox-state.json").exists());
            let copied =
                migrate_data_dir_contents(&src, &dst_acl, Some(TailscaleChoice::SignInAgain))
                    .unwrap();
            assert_eq!(copied, 1);
            assert!(dst_acl.join("hacbox-state.json").is_file());
            assert!(!dst_acl.join("runtime").join("tailscale").exists());

            let dst2 = base.join("dst2");
            let locked_dir = src.join("rulesets").join("locked");
            fs::create_dir_all(&locked_dir).unwrap();
            let _locked_guard = DenyAclGuard(locked_dir.clone());
            let deny2 = Command::new("icacls")
                .arg(&locked_dir)
                .args(["/deny", "*S-1-1-0:(F)"])
                .status()
                .expect("icacls must run");
            if deny2.success() && fs::read_dir(&locked_dir).is_err() {
                let err =
                    migrate_data_dir_contents(&src, &dst2, Some(TailscaleChoice::SignInAgain))
                        .unwrap_err();
                assert!(
                    matches!(
                        err,
                        PlatformError::DataDir(DataDirError::MigrationSourceReadDenied(ref p))
                            if p == "rulesets/locked"
                    ),
                    "expected MigrationSourceReadDenied(rulesets/locked), got {err:?}"
                );
            }
        }

        drop(_ts_guard);
        let _ = fs::remove_dir_all(&base);
    }
}
