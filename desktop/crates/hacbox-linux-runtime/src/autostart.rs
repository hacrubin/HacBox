use std::path::{Path, PathBuf};

use hacbox_platform::{AutostartHost, PlatformError, PlatformResult};

pub const AUTOSTART_FILENAME: &str = "hacbox.desktop";

/// Rejects NUL, CR, LF, and ASCII control characters to prevent Desktop Entry key injection.
pub fn validate_desktop_value(raw: &str, field: &str) -> PlatformResult<()> {
    if raw.trim().is_empty() {
        return Err(PlatformError::InvalidInput(format!(
            "{field} must not be empty"
        )));
    }
    if raw
        .chars()
        .any(|c| c == '\0' || c == '\r' || c == '\n' || (c.is_control() && c != '\t'))
    {
        return Err(PlatformError::InvalidInput(format!(
            "{field} contains forbidden control/newline characters"
        )));
    }
    Ok(())
}

/// Escapes a single argument according to the Freedesktop Desktop Entry `Exec=` specification:
/// - Doubles `%` to `%%` (field-code escaping)
/// - Quotes and escapes `"`, `\`, `` ` ``, `$` when whitespace or reserved chars appear.
pub fn escape_freedesktop_exec_arg(arg: &str) -> PlatformResult<String> {
    validate_desktop_value(arg, "Exec argument")?;
    let pct_escaped = arg.replace('%', "%%");
    let needs_quotes = pct_escaped.chars().any(|c| {
        c.is_whitespace()
            || matches!(
                c,
                '"' | '\''
                    | '\\'
                    | '>'
                    | '<'
                    | '~'
                    | '|'
                    | '&'
                    | ';'
                    | '$'
                    | '*'
                    | '?'
                    | '#'
                    | '('
                    | ')'
                    | '`'
                    | '='
            )
    });
    if !needs_quotes {
        return Ok(pct_escaped);
    }
    let mut out = String::with_capacity(pct_escaped.len() + 4);
    out.push('"');
    for ch in pct_escaped.chars() {
        match ch {
            '\\' | '"' | '`' | '$' => {
                out.push('\\');
                out.push(ch);
            }
            _ => out.push(ch),
        }
    }
    out.push('"');
    Ok(out)
}

/// Resolves the preferred executable path for Linux login autostart:
/// prefers `$APPIMAGE` when non-empty, otherwise falls back to `current_exe`.
pub fn resolve_autostart_executable(
    appimage_env: Option<&str>,
    current_exe: &Path,
) -> PlatformResult<PathBuf> {
    if let Some(raw) = appimage_env.map(str::trim).filter(|s| !s.is_empty()) {
        validate_desktop_value(raw, "APPIMAGE")?;
        return Ok(PathBuf::from(raw));
    }
    let s = current_exe.to_string_lossy();
    validate_desktop_value(&s, "executable path")?;
    Ok(current_exe.to_path_buf())
}

/// Resolves `$XDG_CONFIG_HOME/autostart` or `$HOME/.config/autostart`.
pub fn resolve_xdg_autostart_dir(
    xdg_config_home: Option<&Path>,
    home_dir: Option<&Path>,
) -> PlatformResult<PathBuf> {
    if let Some(xdg) = xdg_config_home.filter(|p| !p.as_os_str().is_empty()) {
        return Ok(xdg.join("autostart"));
    }
    if let Some(home) = home_dir.filter(|p| !p.as_os_str().is_empty()) {
        return Ok(home.join(".config").join("autostart"));
    }
    Err(PlatformError::InvalidInput(
        "neither XDG_CONFIG_HOME nor HOME is set".into(),
    ))
}

/// Renders the complete `hacbox.desktop` autostart file content.
pub fn render_autostart_desktop_entry(
    executable: &Path,
    extra_args: &[&str],
) -> PlatformResult<String> {
    let exe_str = executable.to_string_lossy();
    let mut parts = Vec::with_capacity(1 + extra_args.len());
    parts.push(escape_freedesktop_exec_arg(&exe_str)?);
    for &arg in extra_args {
        parts.push(escape_freedesktop_exec_arg(arg)?);
    }
    let exec_line = parts.join(" ");
    Ok(format!(
        "[Desktop Entry]\n\
         Type=Application\n\
         Version=1.0\n\
         Name=HacBox\n\
         Comment=HacBox Network Proxy\n\
         Exec={exec_line}\n\
         Icon=hacbox\n\
         Terminal=false\n\
         Categories=Network;\n\
         X-GNOME-Autostart-enabled=true\n"
    ))
}

/// Hardened Linux XDG autostart host (`$XDG_CONFIG_HOME/autostart/hacbox.desktop`).
#[derive(Debug, Clone)]
pub struct XdgAutostartManager {
    pub autostart_dir: PathBuf,
    pub appimage_env: Option<String>,
    pub current_exe: PathBuf,
    pub silent: bool,
}

impl XdgAutostartManager {
    pub fn from_env(silent: bool) -> PlatformResult<Self> {
        let xdg = std::env::var_os("XDG_CONFIG_HOME").map(PathBuf::from);
        let home = std::env::var_os("HOME").map(PathBuf::from);
        let autostart_dir = resolve_xdg_autostart_dir(xdg.as_deref(), home.as_deref())?;
        let appimage_env = std::env::var("APPIMAGE").ok();
        let current_exe = std::env::current_exe()?;
        Ok(Self {
            autostart_dir,
            appimage_env,
            current_exe,
            silent,
        })
    }

    pub fn desktop_file_path(&self) -> PathBuf {
        self.autostart_dir.join(AUTOSTART_FILENAME)
    }
}

impl AutostartHost for XdgAutostartManager {
    fn is_enabled(&self) -> PlatformResult<bool> {
        Ok(self.desktop_file_path().is_file())
    }

    fn set_enabled(&self, enabled: bool) -> PlatformResult<bool> {
        self.set_enabled_with_silent(enabled, self.silent)
    }

    fn set_enabled_with_silent(&self, enabled: bool, silent: bool) -> PlatformResult<bool> {
        let target = self.desktop_file_path();
        if !enabled {
            match std::fs::remove_file(&target) {
                Ok(()) => {}
                Err(e) if e.kind() == std::io::ErrorKind::NotFound => {}
                Err(e) => return Err(PlatformError::Io(e)),
            }
            return Ok(false);
        }
        let exe = resolve_autostart_executable(self.appimage_env.as_deref(), &self.current_exe)?;
        let args: &[&str] = if silent { &["--silent"] } else { &[] };
        let content = render_autostart_desktop_entry(&exe, args)?;
        std::fs::create_dir_all(&self.autostart_dir)?;

        // Atomic write via sibling temp file + rename
        let tmp = self
            .autostart_dir
            .join(format!(".{AUTOSTART_FILENAME}.tmp.{}", std::process::id()));
        std::fs::write(&tmp, content)?;
        if let Err(e) = std::fs::rename(&tmp, &target) {
            let _ = std::fs::remove_file(&tmp);
            return Err(PlatformError::Io(e));
        }
        Ok(true)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn prefers_appimage_over_current_exe_and_escapes_spaces_and_specials() {
        let exe = resolve_autostart_executable(
            Some("/home/alice/My Apps/HacBox 100%$x.AppImage"),
            Path::new("/tmp/.mount_123/usr/bin/hacbox"),
        )
        .unwrap();
        let entry = render_autostart_desktop_entry(&exe, &["--silent"]).unwrap();
        assert!(entry.contains(r#"Exec="/home/alice/My Apps/HacBox 100%%\$x.AppImage" --silent"#));
        assert!(entry.contains("X-GNOME-Autostart-enabled=true"));
    }

    #[test]
    fn rejects_newline_and_nul_injection() {
        assert!(escape_freedesktop_exec_arg("/usr/bin/hacbox\nExec=/bin/evil").is_err());
        assert!(escape_freedesktop_exec_arg("/usr/bin/hacbox\r\nHidden=false").is_err());
        assert!(escape_freedesktop_exec_arg("/usr/bin/hacbox\0arg").is_err());
        assert!(
            resolve_autostart_executable(Some("/bad\npath"), Path::new("/usr/bin/hacbox")).is_err()
        );
    }

    #[test]
    fn enable_disable_round_trip_in_temp_xdg_dir() {
        let mut dir = std::env::temp_dir();
        dir.push(format!("hacbox-xdg-test-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&dir);
        let mgr = XdgAutostartManager {
            autostart_dir: dir.clone(),
            appimage_env: Some("/opt/HacBox.AppImage".into()),
            current_exe: PathBuf::from("/tmp/.mount/hacbox"),
            silent: true,
        };
        assert!(!mgr.is_enabled().unwrap());
        assert!(mgr.set_enabled(true).unwrap());
        assert!(mgr.is_enabled().unwrap());
        let text = std::fs::read_to_string(mgr.desktop_file_path()).unwrap();
        assert!(text.contains("Exec=/opt/HacBox.AppImage --silent"));
        assert!(mgr.set_enabled_with_silent(true, false).unwrap());
        let text_visible = std::fs::read_to_string(mgr.desktop_file_path()).unwrap();
        assert!(text_visible.contains("Exec=/opt/HacBox.AppImage\n"));
        assert!(!text_visible.contains("--silent"));
        assert!(mgr.set_enabled_with_silent(true, true).unwrap());
        let text_silent = std::fs::read_to_string(mgr.desktop_file_path()).unwrap();
        assert!(text_silent.contains("Exec=/opt/HacBox.AppImage --silent"));
        assert!(!mgr.set_enabled(false).unwrap());
        assert!(!mgr.is_enabled().unwrap());
        let _ = std::fs::remove_dir_all(&dir);
    }
}
