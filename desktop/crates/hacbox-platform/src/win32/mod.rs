use std::path::{Path, PathBuf};

use crate::target::{DesktopTarget, PlatformKind};
use crate::traits::{AppPaths, AutostartHost, PlatformError, PlatformResult, PrivilegeUiHost};

pub const WINDOWS_APP_USER_MODEL_ID: &str = "com.hacrubin.hacbox";
pub const WINDOWS_RUN_KEY_PATH: &str = r"Software\Microsoft\Windows\CurrentVersion\Run";
pub const WINDOWS_RUN_VALUE_NAME: &str = "HacBox";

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

#[cfg(windows)]
impl AutostartHost for WindowsRegistryAutostart {
    fn is_enabled(&self) -> PlatformResult<bool> {
        use std::ffi::OsStr;
        use std::os::windows::ffi::OsStrExt;
        use windows_sys::Win32::Foundation::ERROR_SUCCESS;
        use windows_sys::Win32::System::Registry::{
            HKEY, HKEY_CURRENT_USER, KEY_QUERY_VALUE, REG_VALUE_TYPE, RegCloseKey, RegOpenKeyExW,
            RegQueryValueExW,
        };

        let subkey: Vec<u16> = OsStr::new(WINDOWS_RUN_KEY_PATH)
            .encode_wide()
            .chain(std::iter::once(0))
            .collect();
        let val_name: Vec<u16> = OsStr::new(WINDOWS_RUN_VALUE_NAME)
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
        if rc != ERROR_SUCCESS {
            return Ok(false);
        }
        let mut reg_type: REG_VALUE_TYPE = 0;
        let mut size: u32 = 0;
        // SAFETY: `hkey` was opened above and is closed immediately after querying.
        let qrc = unsafe {
            RegQueryValueExW(
                hkey,
                val_name.as_ptr(),
                std::ptr::null(),
                &mut reg_type,
                std::ptr::null_mut(),
                &mut size,
            )
        };
        unsafe { RegCloseKey(hkey) };
        Ok(qrc == ERROR_SUCCESS && size > 2)
    }

    fn set_enabled(&self, enabled: bool) -> PlatformResult<bool> {
        self.set_enabled_with_silent(enabled, self.silent)
    }

    fn set_enabled_with_silent(&self, enabled: bool, silent: bool) -> PlatformResult<bool> {
        use std::ffi::OsStr;
        use std::os::windows::ffi::OsStrExt;
        use windows_sys::Win32::Foundation::{ERROR_FILE_NOT_FOUND, ERROR_SUCCESS};
        use windows_sys::Win32::System::Registry::{
            HKEY, HKEY_CURRENT_USER, KEY_SET_VALUE, REG_SZ, RegCloseKey, RegCreateKeyExW,
            RegDeleteValueW, RegSetValueExW,
        };

        let subkey: Vec<u16> = OsStr::new(WINDOWS_RUN_KEY_PATH)
            .encode_wide()
            .chain(std::iter::once(0))
            .collect();
        let val_name: Vec<u16> = OsStr::new(WINDOWS_RUN_VALUE_NAME)
            .encode_wide()
            .chain(std::iter::once(0))
            .collect();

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

        let res = if enabled {
            let cmd = format_windows_run_command(&self.exe_path, silent)?;
            let wide: Vec<u16> = OsStr::new(&cmd)
                .encode_wide()
                .chain(std::iter::once(0))
                .collect();
            let byte_len = (wide.len() * std::mem::size_of::<u16>()) as u32;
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
            if wrc == ERROR_SUCCESS {
                Ok(true)
            } else {
                Err(PlatformError::Other(format!(
                    "RegSetValueExW failed with code {wrc}"
                )))
            }
        } else {
            // SAFETY: Valid open key handle and UTF-16 value name.
            let drc = unsafe { RegDeleteValueW(hkey, val_name.as_ptr()) };
            if drc == ERROR_SUCCESS || drc == ERROR_FILE_NOT_FOUND {
                Ok(false)
            } else {
                Err(PlatformError::Other(format!(
                    "RegDeleteValueW failed with code {drc}"
                )))
            }
        };

        unsafe { RegCloseKey(hkey) };
        res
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
        let paths = resolve_windows_paths(
            Some(Path::new(r"C:\Users\alice\AppData\Roaming")),
            PathBuf::from(r"C:\Program Files\HacBox\HacBox.exe"),
            true,
        );
        assert_eq!(
            paths.data_dir,
            PathBuf::from(r"C:\Users\alice\AppData\Roaming\HacBox")
        );
        assert_eq!(
            paths.updates_dir,
            PathBuf::from(r"C:\Users\alice\AppData\Roaming\HacBox\updates")
        );
    }
}
