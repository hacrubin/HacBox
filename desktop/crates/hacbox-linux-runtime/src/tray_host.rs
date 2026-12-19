use serde::{Deserialize, Serialize};

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
pub enum LinuxDesktopEnvironment {
    Gnome,
    Kde,
    Xfce,
    Wlroots,
    Other,
}

/// Classifies `XDG_CURRENT_DESKTOP` (colon-separated per Freedesktop spec).
pub fn detect_desktop_environment(xdg_current_desktop: Option<&str>) -> LinuxDesktopEnvironment {
    let raw = xdg_current_desktop.unwrap_or("").to_ascii_lowercase();
    for token in raw.split(':').map(str::trim) {
        if token.contains("gnome") || token == "ubuntu" || token == "pop" {
            return LinuxDesktopEnvironment::Gnome;
        }
        if token.contains("kde") || token.contains("plasma") {
            return LinuxDesktopEnvironment::Kde;
        }
        if token.contains("xfce") {
            return LinuxDesktopEnvironment::Xfce;
        }
        if matches!(token, "sway" | "hyprland" | "wayfire" | "river" | "niri") {
            return LinuxDesktopEnvironment::Wlroots;
        }
    }
    LinuxDesktopEnvironment::Other
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct TrayHostDiagnostic {
    pub desktop: LinuxDesktopEnvironment,
    pub host_shown: bool,
    pub should_warn_close_to_tray: bool,
    pub guidance: Option<String>,
}

/// Evaluates Rune `Tray::host_shown()` status on Linux so GNOME users without
/// AppIndicator/KStatusNotifierItem extension get a clear notice instead of losing
/// access to the window when `closeToTray` is enabled.
pub fn evaluate_sni_tray_host(
    xdg_current_desktop: Option<&str>,
    host_shown: bool,
) -> TrayHostDiagnostic {
    let desktop = detect_desktop_environment(xdg_current_desktop);
    if host_shown {
        return TrayHostDiagnostic {
            desktop,
            host_shown: true,
            should_warn_close_to_tray: false,
            guidance: None,
        };
    }
    let guidance = match desktop {
        LinuxDesktopEnvironment::Gnome => Some(
            "GNOME requires the AppIndicator and KStatusNotifierItem Support extension to show the tray icon."
                .to_string(),
        ),
        _ => Some(
            "No StatusNotifierItem (SNI) system tray host detected; keep main window open or enable a tray bar (e.g. waybar/KDE)."
                .to_string(),
        ),
    };
    TrayHostDiagnostic {
        desktop,
        host_shown: false,
        should_warn_close_to_tray: true,
        guidance,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn detects_gnome_without_sni_host_and_warns() {
        let diag = evaluate_sni_tray_host(Some("ubuntu:GNOME"), false);
        assert_eq!(diag.desktop, LinuxDesktopEnvironment::Gnome);
        assert!(diag.should_warn_close_to_tray);
        assert!(diag.guidance.unwrap().contains("AppIndicator"));

        let ok = evaluate_sni_tray_host(Some("KDE"), true);
        assert_eq!(ok.desktop, LinuxDesktopEnvironment::Kde);
        assert!(!ok.should_warn_close_to_tray);
        assert!(ok.guidance.is_none());
    }
}
