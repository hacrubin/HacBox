//! Native Rune `Tray` controller (`Shell_NotifyIcon` on Windows, pure-Rust D-Bus SNI on Linux,
//! `NSStatusItem` on macOS) with live `TrayEvent::MenuOpened` menu synthesis and embedded icons.

use std::sync::{Arc, Mutex};

use hacbox_core_client::{CoreState, StateSnapshot, SystemProxyCheck};
use hacbox_linux_runtime::evaluate_sni_tray_host;
use hacbox_ui::{Locale, strings};
use hacbox_updater::{AutoCheckTrigger, DesktopUpdatePhase, DesktopUpdateState};
use rune::{AppHandle, Tray, TrayEvent, TrayIcon, TrayItem, TraySpec};

use crate::app_state::{HacAppState, NavPage};
use crate::commands::{AppCommand, CommandBus};

const TRAY_IDLE_PNG: &[u8] = include_bytes!("../../../build/tray-idle.png");
const TRAY_ACTIVE_PNG: &[u8] = include_bytes!("../../../build/tray-active.png");

/// Compact thread-safe state mirrored from core/updater/sysproxy into the tray menu builder.
#[derive(Debug, Clone)]
pub struct TraySnapshot {
    pub connected: bool,
    pub outbound_mode: String,
    pub system_proxy_enabled: bool,
    pub tun_enabled: bool,
    pub active_profile_name: String,
    pub language: String,
    pub sys_proxy_check: SystemProxyCheck,
    pub has_update: bool,
    pub update_ready: bool,
    pub latest_version: String,
}

impl Default for TraySnapshot {
    fn default() -> Self {
        Self {
            connected: false,
            outbound_mode: "RULE".into(),
            system_proxy_enabled: false,
            tun_enabled: false,
            active_profile_name: String::new(),
            language: "SYSTEM".into(),
            sys_proxy_check: SystemProxyCheck::Off,
            has_update: false,
            update_ready: false,
            latest_version: String::new(),
        }
    }
}

impl TraySnapshot {
    pub fn apply_core_snapshot(&mut self, snap: &StateSnapshot) {
        self.connected = snap.status.state == CoreState::Running;
        self.outbound_mode = if snap.settings.outbound_mode.trim().is_empty() {
            "RULE".into()
        } else {
            snap.settings.outbound_mode.trim().to_ascii_uppercase()
        };
        self.system_proxy_enabled = snap.settings.system_proxy_enabled;
        self.tun_enabled = snap.settings.tun_enabled;
        self.active_profile_name = snap.status.active_profile_name.clone();
        self.language = snap.settings.language.clone();
    }

    pub fn apply_update_state(&mut self, upd: &DesktopUpdateState) {
        self.has_update = upd.has_update;
        self.update_ready = upd.phase == DesktopUpdatePhase::Ready;
        self.latest_version = upd
            .release
            .as_ref()
            .map(|r| r.latest_version.clone())
            .unwrap_or_default();
    }

    pub fn tooltip(&self) -> String {
        let s = strings(Locale::from_code(&self.language));
        if self.connected {
            let node = if self.active_profile_name.is_empty() {
                s.status_connected
            } else {
                self.active_profile_name.as_str()
            };
            format!("HacBox — {node} ({})", self.outbound_mode)
        } else {
            format!("HacBox — {}", s.status_disconnected)
        }
    }
}

/// Builds the localized native tray menu items from a `TraySnapshot`.
pub fn build_tray_menu(snap: &TraySnapshot) -> Vec<TrayItem> {
    let s = strings(Locale::from_code(&snap.language));
    let mode_upper = snap.outbound_mode.to_ascii_uppercase();

    let mode_submenu = TrayItem::submenu(
        format!("{} ({mode_upper})", s.outbound_mode),
        [
            TrayItem::check("mode:RULE", s.mode_rule, mode_upper == "RULE"),
            TrayItem::check("mode:GLOBAL", s.mode_global, mode_upper == "GLOBAL"),
            TrayItem::check("mode:DIRECT", s.mode_direct, mode_upper == "DIRECT"),
        ],
    );

    let update_label = if snap.update_ready {
        format!("{} (v{})", s.update_ready_title, snap.latest_version)
    } else if snap.has_update {
        format!("{} (v{})", s.update_available_title, snap.latest_version)
    } else {
        s.check_updates_now.to_string()
    };

    let sys_proxy_label = match snap.sys_proxy_check {
        SystemProxyCheck::External => format!("{} [{}]", s.system_proxy, s.proxy_external_tag),
        SystemProxyCheck::Failed => format!("{} [{}]", s.system_proxy, s.proxy_failed_tag),
        _ => s.system_proxy.to_string(),
    };

    vec![
        TrayItem::action("show", s.tray_show_window),
        TrayItem::Separator,
        TrayItem::action(
            "toggle-connect",
            if snap.connected {
                s.tray_disconnect
            } else {
                s.tray_connect
            },
        ),
        mode_submenu,
        TrayItem::check(
            "toggle-sysproxy",
            sys_proxy_label,
            snap.system_proxy_enabled,
        ),
        TrayItem::check("toggle-tun", s.tun_mode, snap.tun_enabled),
        TrayItem::Separator,
        TrayItem::action("open-updates", update_label),
        TrayItem::Separator,
        TrayItem::action("quit", s.tray_quit),
    ]
}

/// Holds the live Rune `Tray` icon and synchronizes its icon/tooltip/menu from any thread.
pub struct TrayController {
    tray: Arc<Mutex<Option<Tray>>>,
    snapshot: Arc<Mutex<TraySnapshot>>,
    last_connected_icon: Arc<Mutex<bool>>,
}

impl TrayController {
    pub fn start(app_handle: AppHandle<HacAppState>, bus: CommandBus) -> Arc<Self> {
        let snapshot = Arc::new(Mutex::new(TraySnapshot::default()));
        let tray_slot: Arc<Mutex<Option<Tray>>> = Arc::new(Mutex::new(None));

        let idle_icon = load_tray_icon(false);
        let initial_menu = build_tray_menu(&snapshot.lock().unwrap());
        let spec = TraySpec::new("com.hacrubin.hacbox", "HacBox", idle_icon)
            .tooltip("HacBox")
            .menu(initial_menu);

        let snap_cb = Arc::clone(&snapshot);
        let tray_cb = Arc::clone(&tray_slot);
        let handle_cb = app_handle.clone();
        let bus_cb = bus.clone();

        let created = Tray::new(spec, move |event| match event {
            TrayEvent::Activate { token } => {
                if let Some(tok) = token {
                    handle_cb.activate(tok);
                } else {
                    handle_cb.open();
                }
            }
            TrayEvent::MenuOpened => {
                let menu = {
                    let guard = snap_cb.lock().unwrap();
                    build_tray_menu(&guard)
                };
                if let Some(t) = tray_cb.lock().unwrap().as_ref() {
                    t.set_menu(menu);
                }
            }
            TrayEvent::Menu(id) => match id.as_str() {
                "show" => handle_cb.open(),
                "toggle-connect" => {
                    let _ = bus_cb.send(AppCommand::ToggleConnect);
                }
                "mode:RULE" => {
                    let _ = bus_cb.send(AppCommand::SetOutboundMode("RULE".into()));
                }
                "mode:GLOBAL" => {
                    let _ = bus_cb.send(AppCommand::SetOutboundMode("GLOBAL".into()));
                }
                "mode:DIRECT" => {
                    let _ = bus_cb.send(AppCommand::SetOutboundMode("DIRECT".into()));
                }
                "toggle-sysproxy" => {
                    let _ = bus_cb.send(AppCommand::ToggleSystemProxy);
                }
                "toggle-tun" => {
                    let _ = bus_cb.send(AppCommand::ToggleTun);
                }
                "open-updates" => {
                    handle_cb.update(|st, _| {
                        st.navigate(NavPage::Updates);
                    });
                    handle_cb.open();
                    let _ = bus_cb.send(AppCommand::CheckUpdates {
                        silent: false,
                        trigger: AutoCheckTrigger::Foreground,
                    });
                }
                "quit" => {
                    let _ = bus_cb.send(AppCommand::QuitApp);
                }
                _ => {}
            },
            TrayEvent::HostChanged(shown) => {
                #[cfg(target_os = "linux")]
                {
                    let desktop = std::env::var("XDG_CURRENT_DESKTOP").ok();
                    let diag = evaluate_sni_tray_host(desktop.as_deref(), shown);
                    handle_cb.update(move |st, _| {
                        st.linux_tray_host_missing = diag.should_warn_close_to_tray;
                        st.linux_tray_guidance = diag.guidance;
                    });
                }
                #[cfg(not(target_os = "linux"))]
                {
                    let _ = shown;
                    let _ = evaluate_sni_tray_host;
                }
            }
            _ => {}
        });

        match created {
            Ok(t) => {
                #[cfg(target_os = "linux")]
                if let Some(shown) = t.host_shown() {
                    let desktop = std::env::var("XDG_CURRENT_DESKTOP").ok();
                    let diag = evaluate_sni_tray_host(desktop.as_deref(), shown);
                    app_handle.update(move |st, _| {
                        st.linux_tray_host_missing = diag.should_warn_close_to_tray;
                        st.linux_tray_guidance = diag.guidance;
                    });
                }
                *tray_slot.lock().unwrap() = Some(t);
            }
            Err(err) => {
                eprintln!("[hacbox-desktop] system tray unavailable: {err}");
            }
        }

        Arc::new(Self {
            tray: tray_slot,
            snapshot,
            last_connected_icon: Arc::new(Mutex::new(false)),
        })
    }

    pub fn update_from_core(&self, snap: &StateSnapshot) {
        let (menu, tip, connected) = {
            let mut s = self.snapshot.lock().unwrap();
            s.apply_core_snapshot(snap);
            (build_tray_menu(&s), s.tooltip(), s.connected)
        };
        self.apply_visuals(menu, &tip, connected);
    }

    pub fn update_sys_proxy_check(&self, check: SystemProxyCheck) {
        let (menu, tip, connected) = {
            let mut s = self.snapshot.lock().unwrap();
            s.sys_proxy_check = check;
            (build_tray_menu(&s), s.tooltip(), s.connected)
        };
        self.apply_visuals(menu, &tip, connected);
    }

    pub fn update_from_updater(&self, upd: &DesktopUpdateState) {
        let (menu, tip, connected) = {
            let mut s = self.snapshot.lock().unwrap();
            s.apply_update_state(upd);
            (build_tray_menu(&s), s.tooltip(), s.connected)
        };
        self.apply_visuals(menu, &tip, connected);
    }

    fn apply_visuals(&self, menu: Vec<TrayItem>, tooltip: &str, connected: bool) {
        let guard = self.tray.lock().unwrap();
        let Some(tray) = guard.as_ref() else {
            return;
        };
        tray.set_tooltip(tooltip);
        tray.set_menu(menu);
        let mut last = self.last_connected_icon.lock().unwrap();
        if *last != connected {
            *last = connected;
            let _ = tray.set_icon(load_tray_icon(connected));
        }
    }

    pub fn destroy(&self) {
        let _ = self.tray.lock().unwrap().take();
    }
}

fn load_tray_icon(active: bool) -> TrayIcon {
    let png = if active {
        TRAY_ACTIVE_PNG
    } else {
        TRAY_IDLE_PNG
    };
    TrayIcon::from_png(png).unwrap_or_else(|_| {
        // Fallback 16x16 solid accent RGBA square if PNG decode ever fails
        let mut rgba = Vec::with_capacity(16 * 16 * 4);
        let px = if active {
            [0x00, 0x7A, 0xFF, 0xFF]
        } else {
            [0x8E, 0x8E, 0x93, 0xFF]
        };
        for _ in 0..(16 * 16) {
            rgba.extend_from_slice(&px);
        }
        TrayIcon::rgba(16, 16, rgba)
    })
}
