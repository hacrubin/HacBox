//! Build script for `hacbox-desktop`:
//! 1. Tracks `HACBOX_APP_VERSION` on all platforms so 4-part hotfix versions (e.g. `0.3.0.1`)
//!    trigger clean recompilation without mutating Cargo's 3-part SemVer package version.
//! 2. On Windows targets, compiles & links a Win32 `.res` resource containing `desktop/build/icon.ico`
//!    and a full `VERSIONINFO` block using the Windows SDK resource compiler (`rc.exe` / `llvm-rc`).

use std::env;
use std::fs;
use std::path::{Path, PathBuf};
use std::process::Command;

fn main() {
    println!("cargo:rerun-if-env-changed=HACBOX_APP_VERSION");

    if env::var("CARGO_CFG_TARGET_OS").as_deref() == Ok("windows") {
        embed_windows_resources();
    }
}

fn parse_quad_version(raw: &str) -> (u16, u16, u16, u16) {
    let cleaned = raw
        .trim()
        .trim_start_matches(['v', 'V'])
        .split(['-', '+'])
        .next()
        .unwrap_or("0.3.0");
    let mut parts = cleaned.split('.').map(|s| s.parse::<u16>().unwrap_or(0));
    let a = parts.next().unwrap_or(0);
    let b = parts.next().unwrap_or(0);
    let c = parts.next().unwrap_or(0);
    let d = parts.next().unwrap_or(0);
    (a, b, c, d)
}

fn find_windows_rc() -> Option<PathBuf> {
    // 1. Explicit env override or PATH lookup
    if let Ok(rc_env) = env::var("RC") {
        let p = PathBuf::from(rc_env);
        if p.is_file() {
            return Some(p);
        }
    }
    if let Some(path_var) = env::var_os("PATH") {
        for dir in env::split_paths(&path_var) {
            for candidate in ["rc.exe", "llvm-rc.exe", "llvm-rc"] {
                let p = dir.join(candidate);
                if p.is_file() {
                    return Some(p);
                }
            }
        }
    }

    // 2. WindowsSdkDir / WindowsSDKVersion environment variables
    let target_arch = env::var("CARGO_CFG_TARGET_ARCH").unwrap_or_else(|_| "x86_64".into());
    let sdk_arch = match target_arch.as_str() {
        "aarch64" => "arm64",
        "x86" => "x86",
        _ => "x64",
    };
    if let Ok(sdk_dir) = env::var("WindowsSdkDir") {
        let bin_root = PathBuf::from(sdk_dir).join("bin");
        if let Ok(ver) = env::var("WindowsSDKVersion") {
            let p = bin_root
                .join(ver.trim_end_matches(['\\', '/']))
                .join(sdk_arch)
                .join("rc.exe");
            if p.is_file() {
                return Some(p);
            }
        }
        if let Some(found) = scan_windows_kits_bin(&bin_root, sdk_arch) {
            return Some(found);
        }
    }

    // 3. Standard Windows 10/11 SDK installation paths
    for root in [
        r"C:\Program Files (x86)\Windows Kits\10\bin",
        r"C:\Program Files\Windows Kits\10\bin",
    ] {
        if let Some(found) = scan_windows_kits_bin(Path::new(root), sdk_arch) {
            return Some(found);
        }
    }
    None
}

fn scan_windows_kits_bin(bin_root: &Path, sdk_arch: &str) -> Option<PathBuf> {
    let entries = fs::read_dir(bin_root).ok()?;
    let mut versions: Vec<(String, PathBuf)> = entries
        .filter_map(Result::ok)
        .filter_map(|e| {
            let name = e.file_name().to_string_lossy().into_owned();
            let candidate = e.path().join(sdk_arch).join("rc.exe");
            candidate.is_file().then_some((name, candidate))
        })
        .collect();
    versions.sort_by(|a, b| a.0.cmp(&b.0));
    versions.pop().map(|(_, p)| p)
}

fn embed_windows_resources() {
    let manifest_dir = PathBuf::from(env::var("CARGO_MANIFEST_DIR").unwrap_or_default());
    if env::var("CARGO_CFG_TARGET_ENV").as_deref() == Ok("msvc") {
        // Reserve 8 MiB main-thread stack matching macOS/Linux (committed lazily on demand).
        println!("cargo:rustc-link-arg-bin=hacbox-desktop=/STACK:8388608");
    }
    let icon_path = manifest_dir
        .join("..")
        .join("..")
        .join("build")
        .join("icon.ico");
    let app_manifest_path = manifest_dir
        .join("assets")
        .join("windows")
        .join("app.manifest");
    println!("cargo:rerun-if-changed={}", icon_path.display());
    println!("cargo:rerun-if-changed={}", app_manifest_path.display());

    let Some(rc_bin) = find_windows_rc() else {
        println!(
            "cargo:warning=Windows SDK rc.exe not found; skipping PE icon/VERSIONINFO resource embedding"
        );
        return;
    };

    let version_str = env::var("HACBOX_APP_VERSION")
        .ok()
        .filter(|v| !v.trim().is_empty())
        .unwrap_or_else(|| env::var("CARGO_PKG_VERSION").unwrap_or_else(|_| "0.3.0".into()));
    let (v1, v2, v3, v4) = parse_quad_version(&version_str);

    let out_dir = PathBuf::from(env::var("OUT_DIR").unwrap_or_default());
    let rc_path = out_dir.join("hacbox.rc");
    let res_path = out_dir.join("hacbox.res");

    let mut rc_src = String::new();
    if icon_path.is_file() {
        let abs_icon = fs::canonicalize(&icon_path).unwrap_or(icon_path);
        // Strip Windows verbatim prefix `\\?\` if present; rc.exe rejects `\\?\` paths.
        let icon_str = abs_icon
            .to_string_lossy()
            .trim_start_matches(r"\\?\")
            .replace('\\', "\\\\");
        rc_src.push_str(&format!("1 ICON \"{icon_str}\"\n"));
    }
    if app_manifest_path.is_file() {
        let abs_manifest = fs::canonicalize(&app_manifest_path).unwrap_or(app_manifest_path);
        let manifest_str = abs_manifest
            .to_string_lossy()
            .trim_start_matches(r"\\?\")
            .replace('\\', "\\\\");
        // Resource ID 1, type 24 (`RT_MANIFEST`): embeds SegmentHeap + PerMonitorV2 manifest.
        rc_src.push_str(&format!("1 24 \"{manifest_str}\"\n"));
    }

    let safe_ver = version_str.replace('"', "");
    rc_src.push_str(&format!(
        r#"
1 VERSIONINFO
FILEVERSION {v1},{v2},{v3},{v4}
PRODUCTVERSION {v1},{v2},{v3},{v4}
FILEFLAGSMASK 0x3fL
FILEFLAGS 0x0L
FILEOS 0x00040004L
FILETYPE 0x1L
FILESUBTYPE 0x0L
BEGIN
    BLOCK "StringFileInfo"
    BEGIN
        BLOCK "040904b0"
        BEGIN
            VALUE "CompanyName", "HacBox\0"
            VALUE "FileDescription", "HacBox Desktop\0"
            VALUE "FileVersion", "{safe_ver}\0"
            VALUE "InternalName", "HacBox\0"
            VALUE "OriginalFilename", "HacBox.exe\0"
            VALUE "ProductName", "HacBox\0"
            VALUE "ProductVersion", "{safe_ver}\0"
        END
    END
    BLOCK "VarFileInfo"
    BEGIN
        VALUE "Translation", 0x0409, 1200
    END
END
"#
    ));

    if let Err(err) = fs::write(&rc_path, rc_src) {
        println!("cargo:warning=failed to write {}: {err}", rc_path.display());
        return;
    }

    let status = Command::new(&rc_bin)
        .arg("/nologo")
        .arg("/fo")
        .arg(&res_path)
        .arg(&rc_path)
        .status();

    match status {
        Ok(st) if st.success() && res_path.is_file() => {
            println!(
                "cargo:rustc-link-arg-bin=hacbox-desktop={}",
                res_path.display()
            );
        }
        Ok(st) => {
            println!(
                "cargo:warning=Windows resource compiler {} exited with {st}",
                rc_bin.display()
            );
        }
        Err(err) => {
            println!("cargo:warning=failed to invoke {}: {err}", rc_bin.display());
        }
    }
}
