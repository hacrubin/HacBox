use std::path::{Path, PathBuf};

use crate::target::{DesktopTarget, PlatformKind};
use crate::traits::{AppPaths, AutostartHost, PlatformError, PlatformResult, PrivilegeUiHost};

pub const WINDOWS_APP_USER_MODEL_ID: &str = "com.hacrubin.hacbox";
pub const WINDOWS_RUN_KEY_PATH: &str = r"Software\Microsoft\Windows\CurrentVersion\Run";
pub const WINDOWS_RUN_VALUE_NAME: &str = "HacBox";
/// Legacy Electron `app.setLoginItemSettings()` Run value names created by v0.2.x Windows installs:
/// - `com.hacrubin.hacbox`: default name when Electron calls `app.setAppUserModelId('com.hacrubin.hacbox')`
/// - `electron.app.HacBox`: fallback name when AppUserModelID is unset
pub const WINDOWS_LEGACY_ELECTRON_RUN_VALUE_NAMES: &[&str] =
    &[WINDOWS_APP_USER_MODEL_ID, "electron.app.HacBox"];

/// Clears `HANDLE_FLAG_INHERIT` on this process's standard handles before spawning a
/// detached background daemon, so caller stdout/stderr pipes close when the launcher exits.
pub fn disable_stdio_inheritance() {
    #[cfg(windows)]
    {
        use windows_sys::Win32::Foundation::{
            HANDLE_FLAG_INHERIT, INVALID_HANDLE_VALUE, SetHandleInformation,
        };
        use windows_sys::Win32::System::Console::{
            GetStdHandle, STD_ERROR_HANDLE, STD_INPUT_HANDLE, STD_OUTPUT_HANDLE,
        };
        for id in [STD_INPUT_HANDLE, STD_OUTPUT_HANDLE, STD_ERROR_HANDLE] {
            // SAFETY: Win32 GetStdHandle / SetHandleInformation only clear the
            // inheritance bit on this process's own standard handles.
            unsafe {
                let handle = GetStdHandle(id);
                if !handle.is_null() && handle != INVALID_HANDLE_VALUE {
                    let _ = SetHandleInformation(handle, HANDLE_FLAG_INHERIT, 0);
                }
            }
        }
    }
}

/// Builds the HKCU Run command string for Windows login autostart.
pub fn format_windows_run_command(exe_path: &Path, silent: bool) -> PlatformResult<String> {
    let raw = exe_path.to_string_lossy();
    let trimmed = raw.trim();
    if trimmed.is_empty()
        || trimmed.contains('\0')
        || trimmed.contains('\r')
        || trimmed.contains('\n')
    {
        return Err(PlatformError::InvalidInput(
            "invalid Windows executable path for autostart".into(),
        ));
    }
    if silent {
        Ok(format!("\"{trimmed}\" --silent"))
    } else {
        Ok(format!("\"{trimmed}\""))
    }
}

/// Resolves canonical Windows `AppPaths` from environment hints (`APPDATA`, executable path).
pub fn resolve_windows_paths(
    appdata: Option<&Path>,
    exe_path: PathBuf,
    is_packaged: bool,
) -> AppPaths {
    let data_dir = appdata
        .map(|p| p.join("HacBox"))
        .unwrap_or_else(|| PathBuf::from(r"C:\ProgramData\HacBox"));
    let user_data_dir = data_dir.clone();
    let updates_dir = user_data_dir.join("updates");

    let exe_dir = exe_path.parent().unwrap_or_else(|| Path::new("."));
    let core_candidates = if is_packaged {
        vec![
            exe_dir
                .join("resources")
                .join("bin")
                .join("hacbox-core.exe"),
            exe_dir.join("bin").join("hacbox-core.exe"),
            exe_dir.join("hacbox-core.exe"),
        ]
    } else {
        vec![
            exe_dir
                .join("resources")
                .join("bin")
                .join("hacbox-core.exe"),
            PathBuf::from("resources")
                .join("bin")
                .join("hacbox-core.exe"),
            PathBuf::from("desktop")
                .join("resources")
                .join("bin")
                .join("hacbox-core.exe"),
        ]
    };
    let core_binary_path = core_candidates
        .iter()
        .find(|p| p.exists())
        .cloned()
        .unwrap_or_else(|| core_candidates[0].clone());

    let ruleset_candidates = if is_packaged {
        vec![exe_dir.join("resources").join("rulesets")]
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
        executable_path: exe_path,
        is_packaged,
    }
}

pub struct WindowsPrivilegeUiHost;

impl PrivilegeUiHost for WindowsPrivilegeUiHost {
    fn platform(&self) -> PlatformKind {
        PlatformKind::Windows
    }

    fn desktop_target(&self) -> DesktopTarget {
        DesktopTarget::Win32X64
    }

    fn service_display_name(&self) -> &'static str {
        "HacBoxCoreService"
    }

    fn elevation_mechanism(&self) -> &'static str {
        "Windows Service (UAC)"
    }

    fn supports_win_bridge(&self) -> bool {
        true
    }

    fn supports_tun_service(&self) -> bool {
        true
    }

    fn requires_user_session_sysproxy(&self) -> bool {
        true
    }
}

/// Windows `HKCU\Software\Microsoft\Windows\CurrentVersion\Run` autostart host.
pub struct WindowsRegistryAutostart {
    pub exe_path: PathBuf,
    pub silent: bool,
}

impl WindowsRegistryAutostart {
    pub fn new(exe_path: PathBuf, silent: bool) -> Self {
        Self { exe_path, silent }
    }
}

// A Run value is shared by every installation under this Windows account.
// Never identify its owner by basename or resolve arbitrary user-supplied
// network paths. Compare full, absolute paths conservatively.
fn run_path(raw: &str) -> Option<String> {
    let path = raw.replace('/', "\\");
    let path = path.strip_prefix(r"\\?\").unwrap_or(&path);
    let path = path
        .strip_prefix(r"UNC\")
        .map(|unc| format!(r"\\{unc}"))
        .unwrap_or_else(|| path.to_owned());
    let drive = path.as_bytes().first().is_some_and(u8::is_ascii_alphabetic)
        && path.get(1..3) == Some(":\\");
    if !(drive || path.starts_with(r"\\")) || path.split('\\').any(|p| p == "." || p == "..") {
        return None;
    }
    Some(path)
}

fn parse_run_command_exe(raw_cmd: &str) -> Option<String> {
    let cmd = raw_cmd.trim();
    let exe = if let Some(quoted) = cmd.strip_prefix('"') {
        let (path, rest) = quoted.split_once('"')?;
        if !rest.is_empty() && !rest.starts_with(char::is_whitespace) {
            return None;
        }
        path
    } else {
        // Unquoted paths containing spaces are ambiguous on Windows.
        cmd.split_whitespace().next().unwrap_or_default()
    };
    run_path(exe)
}

pub fn run_command_matches_hacbox(raw_cmd: &str, expected_exe: &Path) -> bool {
    let Some(expected) = expected_exe.to_str().and_then(run_path) else {
        return false;
    };
    parse_run_command_exe(raw_cmd).is_some_and(|path| path.eq_ignore_ascii_case(&expected))
}

/// Returns true only when `raw_cmd` parses to a valid absolute Windows path
/// whose executable filename is `HacBox.exe` (case-insensitive).
pub fn run_command_is_hacbox_binary(raw_cmd: &str) -> bool {
    parse_run_command_exe(raw_cmd).is_some_and(|path| {
        path.rsplit('\\')
            .next()
            .is_some_and(|base| base.eq_ignore_ascii_case("hacbox.exe"))
    })
}

#[cfg(any(windows, test))]
trait RunRegistryBackend {
    fn read_value(&self, name: &str) -> PlatformResult<Option<String>>;
    fn write_value(&self, name: &str, value: &str) -> PlatformResult<()>;
    fn delete_value(&self, name: &str) -> PlatformResult<()>;
}

#[cfg(any(windows, test))]
fn is_autostart_enabled_with(
    backend: &dyn RunRegistryBackend,
    expected_exe: &Path,
) -> PlatformResult<bool> {
    for name in std::iter::once(WINDOWS_RUN_VALUE_NAME)
        .chain(WINDOWS_LEGACY_ELECTRON_RUN_VALUE_NAMES.iter().copied())
    {
        if let Some(val) = backend.read_value(name)?
            && run_command_matches_hacbox(&val, expected_exe)
        {
            return Ok(true);
        }
    }
    Ok(false)
}

#[cfg(any(windows, test))]
fn set_autostart_enabled_with(
    backend: &dyn RunRegistryBackend,
    expected_exe: &Path,
    enabled: bool,
    silent: bool,
    allow_takeover: bool,
) -> PlatformResult<bool> {
    if enabled {
        let cmd = format_windows_run_command(expected_exe, silent)?;
        let primary = backend.read_value(WINDOWS_RUN_VALUE_NAME)?;
        if let Some(current) = &primary {
            let owned = run_command_matches_hacbox(current, expected_exe)
                || (allow_takeover && run_command_is_hacbox_binary(current));
            if !owned {
                return Err(PlatformError::LoginItemConflict);
            }
        }
        if primary.as_deref() != Some(cmd.as_str()) {
            backend.write_value(WINDOWS_RUN_VALUE_NAME, &cmd)?;
        }
        for &legacy in WINDOWS_LEGACY_ELECTRON_RUN_VALUE_NAMES {
            if let Some(val) = backend.read_value(legacy)?
                && (run_command_matches_hacbox(&val, expected_exe)
                    || (allow_takeover && run_command_is_hacbox_binary(&val)))
            {
                backend.delete_value(legacy)?;
            }
        }
        Ok(true)
    } else {
        for name in std::iter::once(WINDOWS_RUN_VALUE_NAME)
            .chain(WINDOWS_LEGACY_ELECTRON_RUN_VALUE_NAMES.iter().copied())
        {
            if let Some(val) = backend.read_value(name)?
                && run_command_matches_hacbox(&val, expected_exe)
            {
                backend.delete_value(name)?;
            }
        }
        Ok(false)
    }
}

#[cfg(windows)]
struct Win32RunRegistry;

#[cfg(windows)]
impl RunRegistryBackend for Win32RunRegistry {
    fn read_value(&self, name: &str) -> PlatformResult<Option<String>> {
        use std::ffi::OsStr;
        use std::os::windows::ffi::OsStrExt;
        use windows_sys::Win32::Foundation::{ERROR_FILE_NOT_FOUND, ERROR_SUCCESS};
        use windows_sys::Win32::System::Registry::{
            HKEY, HKEY_CURRENT_USER, KEY_QUERY_VALUE, REG_EXPAND_SZ, REG_SZ, REG_VALUE_TYPE,
            RegCloseKey, RegOpenKeyExW, RegQueryValueExW,
        };

        let subkey: Vec<u16> = OsStr::new(WINDOWS_RUN_KEY_PATH)
            .encode_wide()
            .chain(std::iter::once(0))
            .collect();
        let val_name: Vec<u16> = OsStr::new(name)
            .encode_wide()
            .chain(std::iter::once(0))
            .collect();

        let mut hkey: HKEY = std::ptr::null_mut();
        // SAFETY: Valid NUL-terminated UTF-16 subkey path and out-pointer.
        let rc = unsafe {
            RegOpenKeyExW(
                HKEY_CURRENT_USER,
                subkey.as_ptr(),
                0,
                KEY_QUERY_VALUE,
                &mut hkey,
            )
        };
        if rc == ERROR_FILE_NOT_FOUND {
            return Ok(None);
        }
        if rc != ERROR_SUCCESS {
            return Err(PlatformError::Other(format!(
                "RegOpenKeyExW failed with code {rc}"
            )));
        }

        let mut reg_type: REG_VALUE_TYPE = 0;
        let mut byte_len: u32 = 0;
        // SAFETY: `hkey` is open; query buffer size first.
        let qrc = unsafe {
            RegQueryValueExW(
                hkey,
                val_name.as_ptr(),
                std::ptr::null(),
                &mut reg_type,
                std::ptr::null_mut(),
                &mut byte_len,
            )
        };
        if qrc == ERROR_FILE_NOT_FOUND {
            unsafe { RegCloseKey(hkey) };
            return Ok(None);
        }
        if qrc != ERROR_SUCCESS {
            unsafe { RegCloseKey(hkey) };
            return Err(PlatformError::Other(format!(
                "RegQueryValueExW failed with code {qrc}"
            )));
        }
        if reg_type != REG_SZ && reg_type != REG_EXPAND_SZ
            || byte_len == 0
            || !byte_len.is_multiple_of(2)
        {
            unsafe { RegCloseKey(hkey) };
            // Occupied but not an identifiable command. Never overwrite this value.
            return Ok(Some(String::new()));
        }
        let u16_len = (byte_len as usize).div_ceil(2);
        let mut buf = vec![0u16; u16_len];
        let mut out_len = (buf.len() * std::mem::size_of::<u16>()) as u32;
        // SAFETY: `buf` is large enough for `out_len` bytes.
        let qrc2 = unsafe {
            RegQueryValueExW(
                hkey,
                val_name.as_ptr(),
                std::ptr::null(),
                &mut reg_type,
                buf.as_mut_ptr() as *mut u8,
                &mut out_len,
            )
        };
        unsafe { RegCloseKey(hkey) };
        if qrc2 == ERROR_FILE_NOT_FOUND {
            return Ok(None);
        }
        if qrc2 != ERROR_SUCCESS {
            return Err(PlatformError::Other(format!(
                "RegQueryValueExW read failed with code {qrc2}"
            )));
        }
        if reg_type != REG_SZ && reg_type != REG_EXPAND_SZ || !out_len.is_multiple_of(2) {
            return Ok(Some(String::new()));
        }
        let used = (out_len as usize / 2).min(buf.len());
        let nul_pos = buf[..used].iter().position(|&c| c == 0).unwrap_or(used);
        Ok(Some(
            String::from_utf16(&buf[..nul_pos]).unwrap_or_default(),
        ))
    }

    fn write_value(&self, name: &str, value: &str) -> PlatformResult<()> {
        use std::ffi::OsStr;
        use std::os::windows::ffi::OsStrExt;
        use windows_sys::Win32::Foundation::ERROR_SUCCESS;
        use windows_sys::Win32::System::Registry::{
            HKEY, HKEY_CURRENT_USER, KEY_SET_VALUE, REG_SZ, RegCloseKey, RegCreateKeyExW,
            RegSetValueExW,
        };

        let subkey: Vec<u16> = OsStr::new(WINDOWS_RUN_KEY_PATH)
            .encode_wide()
            .chain(std::iter::once(0))
            .collect();
        let val_name: Vec<u16> = OsStr::new(name)
            .encode_wide()
            .chain(std::iter::once(0))
            .collect();
        let wide: Vec<u16> = OsStr::new(value)
            .encode_wide()
            .chain(std::iter::once(0))
            .collect();
        let byte_len = (wide.len() * std::mem::size_of::<u16>()) as u32;

        let mut hkey: HKEY = std::ptr::null_mut();
        // SAFETY: Valid UTF-16 subkey path and out-pointer.
        let rc = unsafe {
            RegCreateKeyExW(
                HKEY_CURRENT_USER,
                subkey.as_ptr(),
                0,
                std::ptr::null(),
                0,
                KEY_SET_VALUE,
                std::ptr::null(),
                &mut hkey,
                std::ptr::null_mut(),
            )
        };
        if rc != ERROR_SUCCESS {
            return Err(PlatformError::Other(format!(
                "RegCreateKeyExW failed with code {rc}"
            )));
        }
        // SAFETY: Valid open key handle and UTF-16 NUL-terminated buffer.
        let wrc = unsafe {
            RegSetValueExW(
                hkey,
                val_name.as_ptr(),
                0,
                REG_SZ,
                wide.as_ptr() as *const u8,
                byte_len,
            )
        };
        unsafe { RegCloseKey(hkey) };
        if wrc == ERROR_SUCCESS {
            Ok(())
        } else {
            Err(PlatformError::Other(format!(
                "RegSetValueExW failed with code {wrc}"
            )))
        }
    }

    fn delete_value(&self, name: &str) -> PlatformResult<()> {
        use std::ffi::OsStr;
        use std::os::windows::ffi::OsStrExt;
        use windows_sys::Win32::Foundation::{ERROR_FILE_NOT_FOUND, ERROR_SUCCESS};
        use windows_sys::Win32::System::Registry::{
            HKEY, HKEY_CURRENT_USER, KEY_SET_VALUE, RegCloseKey, RegDeleteValueW, RegOpenKeyExW,
        };

        let subkey: Vec<u16> = OsStr::new(WINDOWS_RUN_KEY_PATH)
            .encode_wide()
            .chain(std::iter::once(0))
            .collect();
        let val_name: Vec<u16> = OsStr::new(name)
            .encode_wide()
            .chain(std::iter::once(0))
            .collect();

        let mut hkey: HKEY = std::ptr::null_mut();
        // SAFETY: Valid UTF-16 subkey path and out-pointer.
        let rc = unsafe {
            RegOpenKeyExW(
                HKEY_CURRENT_USER,
                subkey.as_ptr(),
                0,
                KEY_SET_VALUE,
                &mut hkey,
            )
        };
        if rc == ERROR_FILE_NOT_FOUND {
            return Ok(());
        }
        if rc != ERROR_SUCCESS {
            return Err(PlatformError::Other(format!(
                "RegOpenKeyExW(SET) failed with code {rc}"
            )));
        }
        // SAFETY: Valid open key handle and UTF-16 value name.
        let drc = unsafe { RegDeleteValueW(hkey, val_name.as_ptr()) };
        unsafe { RegCloseKey(hkey) };
        if drc == ERROR_SUCCESS || drc == ERROR_FILE_NOT_FOUND {
            Ok(())
        } else {
            Err(PlatformError::Other(format!(
                "RegDeleteValueW failed with code {drc}"
            )))
        }
    }
}

#[cfg(windows)]
impl AutostartHost for WindowsRegistryAutostart {
    fn is_enabled(&self) -> PlatformResult<bool> {
        is_autostart_enabled_with(&Win32RunRegistry, &self.exe_path)
    }

    fn set_enabled(&self, enabled: bool) -> PlatformResult<bool> {
        self.set_enabled_with_silent(enabled, self.silent)
    }

    fn set_enabled_with_silent(&self, enabled: bool, silent: bool) -> PlatformResult<bool> {
        set_autostart_enabled_with(&Win32RunRegistry, &self.exe_path, enabled, silent, false)
    }

    fn set_enabled_by_user(&self, enabled: bool, silent: bool) -> PlatformResult<bool> {
        set_autostart_enabled_with(&Win32RunRegistry, &self.exe_path, enabled, silent, true)
    }
}

#[cfg(not(windows))]
impl AutostartHost for WindowsRegistryAutostart {
    fn is_enabled(&self) -> PlatformResult<bool> {
        Err(PlatformError::Unsupported {
            platform: PlatformKind::current(),
            reason: "Windows registry autostart is only available on Windows",
        })
    }

    fn set_enabled(&self, _enabled: bool) -> PlatformResult<bool> {
        Err(PlatformError::Unsupported {
            platform: PlatformKind::current(),
            reason: "Windows registry autostart is only available on Windows",
        })
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn formats_windows_run_command_and_rejects_control_chars() {
        let cmd =
            format_windows_run_command(Path::new(r"C:\Program Files\HacBox\HacBox.exe"), true)
                .unwrap();
        assert_eq!(cmd, r#""C:\Program Files\HacBox\HacBox.exe" --silent"#);
        let cmd2 =
            format_windows_run_command(Path::new(r"C:\Program Files\HacBox\HacBox.exe"), false)
                .unwrap();
        assert_eq!(cmd2, r#""C:\Program Files\HacBox\HacBox.exe""#);
        assert!(format_windows_run_command(Path::new("C:\\Bad\nPath.exe"), false).is_err());
    }

    #[test]
    fn resolves_windows_paths() {
        // Forward slashes are valid on Windows and preserve path components on Unix hosts.
        let paths = resolve_windows_paths(
            Some(Path::new("C:/Users/alice/AppData/Roaming")),
            PathBuf::from("C:/Program Files/HacBox/HacBox.exe"),
            true,
        );
        assert_eq!(
            paths.data_dir,
            Path::new("C:/Users/alice/AppData/Roaming/HacBox")
        );
        assert_eq!(
            paths.updates_dir,
            Path::new("C:/Users/alice/AppData/Roaming/HacBox/updates")
        );
        assert_eq!(
            paths.ruleset_dir,
            Path::new("C:/Program Files/HacBox/resources/rulesets")
        );
    }

    #[test]
    fn autostart_migrates_legacy_aumid_and_electron_entries_safely() {
        use std::collections::BTreeMap;
        use std::sync::Mutex;

        struct MockRunReg {
            values: Mutex<BTreeMap<String, String>>,
            fail_delete_for: Mutex<Option<String>>,
        }
        impl MockRunReg {
            fn new(initial: &[(&str, &str)]) -> Self {
                let mut m = BTreeMap::new();
                for (k, v) in initial {
                    m.insert((*k).to_string(), (*v).to_string());
                }
                Self {
                    values: Mutex::new(m),
                    fail_delete_for: Mutex::new(None),
                }
            }
        }
        impl RunRegistryBackend for MockRunReg {
            fn read_value(&self, name: &str) -> PlatformResult<Option<String>> {
                Ok(self.values.lock().unwrap().get(name).cloned())
            }
            fn write_value(&self, name: &str, value: &str) -> PlatformResult<()> {
                self.values
                    .lock()
                    .unwrap()
                    .insert(name.to_string(), value.to_string());
                Ok(())
            }
            fn delete_value(&self, name: &str) -> PlatformResult<()> {
                if self.fail_delete_for.lock().unwrap().as_deref() == Some(name) {
                    return Err(PlatformError::Other(format!("delete blocked for {name}")));
                }
                self.values.lock().unwrap().remove(name);
                Ok(())
            }
        }

        let exe = Path::new(r"C:\Program Files\HacBox\HacBox.exe");

        // 1. Legacy AUMID (`com.hacrubin.hacbox`) alone is detected as enabled and migrated cleanly.
        let reg = MockRunReg::new(&[(
            "com.hacrubin.hacbox",
            r#""C:\Program Files\HacBox\HacBox.exe""#,
        )]);
        assert!(is_autostart_enabled_with(&reg, exe).unwrap());
        assert!(set_autostart_enabled_with(&reg, exe, true, true, false).unwrap());
        {
            let map = reg.values.lock().unwrap();
            assert_eq!(
                map.get("HacBox").map(String::as_str),
                Some(r#""C:\Program Files\HacBox\HacBox.exe" --silent"#)
            );
            assert!(!map.contains_key("com.hacrubin.hacbox"));
        }

        // 2. All three entries coexisting are all removed when disabling autostart.
        let reg_all = MockRunReg::new(&[
            ("HacBox", r#""C:\Program Files\HacBox\HacBox.exe" --silent"#),
            (
                "com.hacrubin.hacbox",
                r#""C:\Program Files\HacBox\HacBox.exe""#,
            ),
            (
                "electron.app.HacBox",
                r#""C:\Program Files\HacBox\HacBox.exe" --silent"#,
            ),
        ]);
        assert!(!set_autostart_enabled_with(&reg_all, exe, false, false, false).unwrap());
        assert!(reg_all.values.lock().unwrap().is_empty());
        assert!(!is_autostart_enabled_with(&reg_all, exe).unwrap());

        // 3. Failure deleting legacy entry propagates error, then succeeds on retry.
        let reg_fail = MockRunReg::new(&[(
            "com.hacrubin.hacbox",
            r#""C:\Program Files\HacBox\HacBox.exe""#,
        )]);
        *reg_fail.fail_delete_for.lock().unwrap() = Some("com.hacrubin.hacbox".into());
        assert!(set_autostart_enabled_with(&reg_fail, exe, true, false, false).is_err());
        *reg_fail.fail_delete_for.lock().unwrap() = None;
        assert!(set_autostart_enabled_with(&reg_fail, exe, true, false, false).unwrap());
        assert!(
            !reg_fail
                .values
                .lock()
                .unwrap()
                .contains_key("com.hacrubin.hacbox")
        );

        // 4. Unrelated executable under `HacBox` is not misidentified or deleted on disable.
        let reg_other = MockRunReg::new(&[("HacBox", r#""C:\OtherApp\other.exe""#)]);
        assert!(!is_autostart_enabled_with(&reg_other, exe).unwrap());
        assert!(!set_autostart_enabled_with(&reg_other, exe, false, false, false).unwrap());
        assert!(reg_other.values.lock().unwrap().contains_key("HacBox"));

        // 5. Background sync (`allow_takeover = false`) never overwrites foreign or other-install entries.
        for foreign in [
            r"D:\Old\HacBox.exe",
            r"C:\OtherApp\other.exe",
            "HacBox.exe",
            "",
        ] {
            let mixed = MockRunReg::new(&[
                ("HacBox", foreign),
                (
                    "com.hacrubin.hacbox",
                    r#""C:\Program Files\HacBox\HacBox.exe""#,
                ),
            ]);
            let before = mixed.values.lock().unwrap().clone();
            assert!(is_autostart_enabled_with(&mixed, exe).unwrap());
            assert!(matches!(
                set_autostart_enabled_with(&mixed, exe, true, false, false),
                Err(PlatformError::LoginItemConflict)
            ));
            assert_eq!(*mixed.values.lock().unwrap(), before);
            assert!(!set_autostart_enabled_with(&mixed, exe, false, false, false).unwrap());
            assert!(!is_autostart_enabled_with(&mixed, exe).unwrap());
            assert_eq!(mixed.values.lock().unwrap()["HacBox"], foreign);
        }
        let other = MockRunReg::new(&[("electron.app.HacBox", r"D:\Old\HacBox.exe")]);
        assert!(!is_autostart_enabled_with(&other, exe).unwrap());
        assert!(set_autostart_enabled_with(&other, exe, true, false, false).unwrap());
        assert!(
            other
                .values
                .lock()
                .unwrap()
                .contains_key("electron.app.HacBox")
        );

        // 6. Explicit user toggle (`allow_takeover = true`) takes over moved portable HacBox.exe
        //    and cleans up stale legacy HacBox.exe keys, while still protecting non-HacBox entries.
        let moved = MockRunReg::new(&[
            ("HacBox", r#""D:\Downloads\HacBox\HacBox.exe" --silent"#),
            ("com.hacrubin.hacbox", r#""D:\Old\HacBox.exe""#),
            ("electron.app.HacBox", r#""C:\OtherApp\other.exe""#),
        ]);
        assert!(!is_autostart_enabled_with(&moved, exe).unwrap());
        assert!(set_autostart_enabled_with(&moved, exe, true, true, true).unwrap());
        {
            let map = moved.values.lock().unwrap();
            assert_eq!(
                map.get("HacBox").map(String::as_str),
                Some(r#""C:\Program Files\HacBox\HacBox.exe" --silent"#)
            );
            assert!(!map.contains_key("com.hacrubin.hacbox"));
            assert_eq!(
                map.get("electron.app.HacBox").map(String::as_str),
                Some(r#""C:\OtherApp\other.exe""#)
            );
        }
        for non_hacbox in [
            r#""C:\OtherApp\other.exe""#,
            "HacBox.exe",
            r#""C:\Apps\..\HacBox.exe""#,
            r#""C:\Apps\HacBox.exe"bad"#,
            "",
        ] {
            let protected = MockRunReg::new(&[("HacBox", non_hacbox)]);
            assert!(matches!(
                set_autostart_enabled_with(&protected, exe, true, false, true),
                Err(PlatformError::LoginItemConflict)
            ));
            assert_eq!(protected.values.lock().unwrap()["HacBox"], non_hacbox);
        }

        assert!(run_command_matches_hacbox(
            r#""c:/program files/HacBox/HACBOX.EXE" --silent"#,
            exe
        ));
        assert!(run_command_matches_hacbox(
            r#""\\?\C:\Program Files\HacBox\HacBox.exe""#,
            exe
        ));
        assert!(!run_command_matches_hacbox(
            r#""C:\Program Files\HacBox\HacBox.exe"bad"#,
            exe
        ));
        assert!(!run_command_matches_hacbox(
            r"C:\Program Files\HacBox\HacBox.exe",
            exe
        ));
        assert!(run_command_is_hacbox_binary(
            r#""D:\Portable\HacBox\HacBox.exe" --silent"#
        ));
        assert!(!run_command_is_hacbox_binary(r#""C:\OtherApp\other.exe""#));
        assert!(!run_command_is_hacbox_binary("HacBox.exe"));
    }
}
