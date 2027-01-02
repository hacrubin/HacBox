//! Native Rune `Tray` controller (`Shell_NotifyIcon` on Windows, pure-Rust D-Bus SNI on Linux,
//! `NSStatusItem` on macOS) with live `TrayEvent::MenuOpened` menu synthesis and embedded icons.

use std::collections::HashSet;
use std::sync::{Arc, Mutex};

use hacbox_core_client::{
    CoreState, StateSnapshot, SystemProxyCheck, WinBridgeState, resolve_win_bridge_runtime_state,
};
use hacbox_linux_runtime::evaluate_sni_tray_host;
use hacbox_platform::PlatformKind;
use hacbox_ui::{Locale, neutralize_region_flag_text, strings};
use hacbox_updater::{AutoCheckTrigger, DesktopUpdatePhase, DesktopUpdateState};
use rune::{AppHandle, Tray, TrayEvent, TrayIcon, TrayItem, TraySpec};

use crate::app_state::{HacAppState, NavPage, UpdateTab};
use crate::commands::{AppCommand, CommandBus, ProxyMode};

const TRAY_IDLE_PNG: &[u8] = include_bytes!("../../../build/tray-idle.png");
const TRAY_IDLE_2X_PNG: &[u8] = include_bytes!("../../../build/tray-idle@2x.png");
const TRAY_ACTIVE_PNG: &[u8] = include_bytes!("../../../build/tray-active.png");
const TRAY_ACTIVE_2X_PNG: &[u8] = include_bytes!("../../../build/tray-active@2x.png");

/// Lightweight node entry mirrored into the tray quick-picker submenu.
#[derive(Debug, Clone)]
pub struct TrayNodeEntry {
    pub id: i64,
    pub name: String,
    pub latency_ms: i64,
}

/// Compact thread-safe state mirrored from core/updater/sysproxy into the tray menu builder.
#[derive(Debug, Clone)]
pub struct TraySnapshot {
    pub connected: bool,
    pub outbound_mode: String,
    pub system_proxy_enabled: bool,
    pub system_proxy_isolated: bool,
    pub tun_supported: bool,
    pub tun_enabled: bool,
    pub tun_ready: bool,
    pub win_bridge_supported: bool,
    pub win_bridge_available: bool,
    pub win_bridge_enabled: bool,
    pub win_bridge_state: WinBridgeState,
    pub mixed_port: u16,
    pub active_profile_id: i64,
    pub active_profile_name: String,
    pub quick_nodes: Vec<TrayNodeEntry>,
    pub language: String,
    pub sys_proxy_check: SystemProxyCheck,
    pub has_update: bool,
    pub update_ready: bool,
    pub latest_version: String,
    pub update_revision: u64,
}

impl Default for TraySnapshot {
    fn default() -> Self {
        let bridge_supported = matches!(
            PlatformKind::current(),
            PlatformKind::Windows | PlatformKind::Linux
        );
        Self {
            connected: false,
            outbound_mode: "RULE".into(),
            system_proxy_enabled: false,
            system_proxy_isolated: false,
            tun_supported: PlatformKind::current() != PlatformKind::MacOS,
            tun_enabled: false,
            tun_ready: false,
            win_bridge_supported: bridge_supported,
            win_bridge_available: false,
            win_bridge_enabled: false,
            win_bridge_state: WinBridgeState::Off,
            mixed_port: 2080,
            active_profile_id: 0,
            active_profile_name: String::new(),
            quick_nodes: Vec::new(),
            language: "SYSTEM".into(),
            sys_proxy_check: SystemProxyCheck::Off,
            has_update: false,
            update_ready: false,
            latest_version: String::new(),
            update_revision: 0,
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
        self.tun_ready = snap.privilege.tun_ready;
        if PlatformKind::current() == PlatformKind::MacOS {
            let mac = snap.privilege.platform == "darwin";
            self.tun_supported = mac && (snap.privilege.tun_supported || self.tun_enabled);
            // Only the dashboard can clear an inherited transparent preset.
            self.win_bridge_supported = false;
        } else {
            self.win_bridge_supported = snap.privilege.win_bridge_supported.unwrap_or(true);
        }
        self.win_bridge_available = snap.privilege.win_bridge_available;
        self.win_bridge_enabled = snap.settings.win_bridge_enabled;
        self.win_bridge_state =
            resolve_win_bridge_runtime_state(Some(&snap.status), Some(&snap.settings));
        self.mixed_port = if snap.settings.mixed_port > 0 {
            snap.settings.mixed_port
        } else {
            2080
        };
        self.language = snap.settings.language.clone();

        // Mirror Electron `buildTrayState`: collect up to 12 nodes from the active group /
        // compiled primary selector so quick switching stays responsive and focused.
        let selected = snap
            .profiles
            .iter()
            .find(|p| p.id == snap.settings.selected_profile_id);
        let active_sub_id = selected
            .map(|p| p.group_id)
            .unwrap_or(snap.settings.selected_group_id);
        let active_group = if snap.settings.policy_groups_enabled.unwrap_or(false) && self.connected
        {
            snap.runtime_groups.as_deref().and_then(|list| list.first())
        } else {
            None
        };
        let primary =
            active_group.filter(|g| g.selectable && g.group_type.eq_ignore_ascii_case("selector"));

        let mut member_ids: Option<HashSet<i64>> = None;
        let mut tracks_active_sub = false;
        if let Some(pg) = primary {
            let pgs = snap.policy_groups.as_deref().unwrap_or(&[]);
            let cfg = pgs
                .iter()
                .find(|g| g.tag == pg.tag && g.origin_group_id.unwrap_or(0) == active_sub_id)
                .or_else(|| {
                    pgs.iter()
                        .find(|g| g.tag == pg.tag && g.origin_group_id.unwrap_or(0) == 0)
                });
            tracks_active_sub = cfg.is_some_and(|g| g.source_group_ids.contains(&-1));
            let mut set = HashSet::new();
            for tag in &pg.all {
                if let Some(id_str) = tag.strip_prefix("node_")
                    && let Ok(id) = id_str.parse::<i64>()
                {
                    set.insert(id);
                }
            }
            member_ids = Some(set);
        }

        let mut quick = Vec::with_capacity(12);
        for node in &snap.profiles {
            if let Some(ref members) = member_ids {
                if (!tracks_active_sub || node.group_id == active_sub_id)
                    && !members.contains(&node.id)
                {
                    continue;
                }
            } else if active_sub_id > 0 && node.group_id != active_sub_id {
                continue;
            }
            quick.push(TrayNodeEntry {
                id: node.id,
                name: node.name.clone(),
                latency_ms: node.latency_ms,
            });
            if quick.len() >= 12 {
                break;
            }
        }
        if quick.is_empty() {
            for node in snap.profiles.iter().take(12) {
                quick.push(TrayNodeEntry {
                    id: node.id,
                    name: node.name.clone(),
                    latency_ms: node.latency_ms,
                });
            }
        }
        self.quick_nodes = quick;

        let smart = &snap.settings.smart_mode;
        if smart.enabled
            && smart.active
            && smart.active_group_id == active_sub_id
            && !snap.settings.policy_groups_enabled.unwrap_or(false)
            && !snap
                .settings
                .outbound_mode
                .trim()
                .eq_ignore_ascii_case("DIRECT")
        {
            self.active_profile_id = 0;
            self.active_profile_name = snap
                .runtime_groups
                .as_deref()
                .unwrap_or_default()
                .iter()
                .find(|g| self.connected && g.group_type == "smart" && g.tag == "proxy")
                .and_then(|g| {
                    let id = g.resolved.strip_prefix("node_")?.parse::<i64>().ok()?;
                    let p = snap.profiles.iter().find(|p| p.id == id)?;
                    Some(if g.delay_ms > 0 {
                        format!("Smart {} ({} ms)", p.name, g.delay_ms)
                    } else {
                        format!("Smart {}", p.name)
                    })
                })
                .unwrap_or_else(|| "Smart".into());
            return;
        }
        let resolved_builtin = active_group.and_then(|pg| {
            let raw = if !pg.resolved.trim().is_empty() {
                pg.resolved.trim()
            } else {
                pg.selected.trim()
            };
            if raw.eq_ignore_ascii_case("DIRECT") {
                Some("DIRECT")
            } else if raw.eq_ignore_ascii_case("BLOCK") || raw.eq_ignore_ascii_case("REJECT") {
                Some("BLOCK")
            } else {
                None
            }
        });
        if let Some(builtin) = resolved_builtin {
            let s = strings(Locale::from_code(&self.language));
            self.active_profile_id = 0;
            self.active_profile_name = if builtin == "DIRECT" {
                s.mode_direct.to_string()
            } else {
                s.outbound_block.to_string()
            };
        } else {
            let active_resolved_id = active_group
                .and_then(|pg| {
                    let raw = if !pg.resolved.trim().is_empty() {
                        pg.resolved.as_str()
                    } else {
                        pg.selected.as_str()
                    };
                    raw.strip_prefix("node_")
                        .and_then(|s| s.parse::<i64>().ok())
                })
                .or_else(|| selected.map(|p| p.id))
                .unwrap_or(snap.settings.selected_profile_id);
            self.active_profile_id = active_resolved_id;
            self.active_profile_name = snap
                .profiles
                .iter()
                .find(|p| p.id == active_resolved_id)
                .map(|p| p.name.clone())
                .filter(|n| !n.trim().is_empty())
                .unwrap_or_else(|| snap.status.active_profile_name.clone());
        }
    }

    pub fn apply_update_state(&mut self, upd: &DesktopUpdateState) -> bool {
        if upd.revision > 0 && upd.revision < self.update_revision {
            return false;
        }
        if upd.revision > 0 {
            self.update_revision = upd.revision;
        }
        self.has_update = upd.has_update;
        self.update_ready = upd.phase == DesktopUpdatePhase::Ready;
        self.latest_version = upd
            .release
            .as_ref()
            .map(|r| r.latest_version.clone())
            .unwrap_or_default();
        true
    }

    pub fn tooltip(&self) -> String {
        let s = strings(Locale::from_code(&self.language));
        if self.connected {
            let node = if self.active_profile_name.is_empty() {
                std::borrow::Cow::Borrowed(s.status_connected)
            } else {
                neutralize_region_flag_text(&self.active_profile_name)
            };
            format!("HacBox — {node} ({})", self.outbound_mode)
        } else {
            format!("HacBox — {}", s.status_disconnected)
        }
    }
}

/// Formats a shell-ready terminal proxy export snippet for the active platform and mixed port.
pub fn format_terminal_proxy_command(port: u16) -> String {
    let p = if port > 0 { port } else { 2080 };
    if PlatformKind::current() == PlatformKind::Windows {
        format!(
            "$env:HTTP_PROXY=\"http://127.0.0.1:{p}\"; $env:HTTPS_PROXY=\"http://127.0.0.1:{p}\"; $env:ALL_PROXY=\"socks5://127.0.0.1:{p}\""
        )
    } else {
        format!(
            "export http_proxy=http://127.0.0.1:{p} https_proxy=http://127.0.0.1:{p} all_proxy=socks5://127.0.0.1:{p}"
        )
    }
}

/// Truncates a label to at most `max` characters, appending an ellipsis when cut.
fn truncate_label(name: &str, max: usize) -> String {
    if name.chars().count() <= max {
        return name.to_string();
    }
    let mut out: String = name.chars().take(max.saturating_sub(1)).collect();
    out.push('…');
    out
}

/// Builds the localized native tray menu items from a `TraySnapshot`.
pub fn build_tray_menu(snap: &TraySnapshot) -> Vec<TrayItem> {
    let s = strings(Locale::from_code(&snap.language));
    let mode_upper = snap.outbound_mode.to_ascii_uppercase();

    let mode_label = match mode_upper.as_str() {
        "GLOBAL" => s.mode_global,
        "DIRECT" => s.mode_direct,
        _ => s.mode_rule,
    };
    let mode_submenu = TrayItem::submenu(
        format!("{}: {mode_label}", s.outbound_mode),
        [
            TrayItem::check("mode:RULE", s.mode_rule, mode_upper == "RULE"),
            TrayItem::check("mode:GLOBAL", s.mode_global, mode_upper == "GLOBAL"),
            TrayItem::check("mode:DIRECT", s.mode_direct, mode_upper == "DIRECT"),
        ],
    );

    let node_items: Vec<TrayItem> = if snap.quick_nodes.is_empty() {
        vec![TrayItem::action("node:none", s.tray_no_nodes).enabled(false)]
    } else {
        snap.quick_nodes
            .iter()
            .map(|n| {
                let display_name = neutralize_region_flag_text(&n.name);
                let label = if n.latency_ms > 0 {
                    format!(
                        "{}  ({}ms)",
                        truncate_label(&display_name, 22),
                        n.latency_ms
                    )
                } else {
                    truncate_label(&display_name, 22)
                };
                TrayItem::check(
                    format!("node:{}", n.id),
                    label,
                    n.id == snap.active_profile_id,
                )
            })
            .collect()
    };
    let node_submenu = TrayItem::submenu(s.tray_switch_node, node_items);

    let sys_proxy_label = match snap.sys_proxy_check {
        SystemProxyCheck::External => format!("{} ({})", s.system_proxy, s.proxy_external_tag),
        SystemProxyCheck::Failed => format!("{} ({})", s.system_proxy, s.proxy_failed_tag),
        _ => s.system_proxy.to_string(),
    };

    let tun_label = if !snap.tun_ready {
        format!("{} ({})", s.tun_mode, s.tun_need_auth_tag)
    } else {
        s.tun_mode.to_string()
    };

    let mut items = Vec::with_capacity(14);
    items.push(TrayItem::action("show", s.tray_show_window));
    if snap.update_ready {
        items.push(TrayItem::action(
            "open-updates",
            format!("{} (v{})", s.update_ready_title, snap.latest_version),
        ));
    } else if snap.has_update {
        items.push(TrayItem::action(
            "open-updates",
            format!("{} (v{})", s.update_available_title, snap.latest_version),
        ));
    }

    items.push(TrayItem::Separator);
    items.push(TrayItem::action(
        "toggle-connect",
        if snap.connected {
            s.tray_disconnect
        } else {
            s.tray_connect
        },
    ));
    items.push(node_submenu);
    items.push(mode_submenu);

    items.push(TrayItem::Separator);
    if !snap.system_proxy_isolated {
        items.push(TrayItem::check(
            "toggle-sysproxy",
            sys_proxy_label,
            snap.system_proxy_enabled,
        ));
    }
    if snap.win_bridge_supported {
        let bridge_needs_auth = if PlatformKind::current() == PlatformKind::Windows {
            !snap.tun_ready
        } else {
            !snap.win_bridge_available
        };
        let bridge_label = match snap.win_bridge_state {
            WinBridgeState::WaitingNetwork => {
                format!("{} ({})", s.win_bridge_mode, s.win_bridge_waiting_tag)
            }
            WinBridgeState::Recovering => {
                format!("{} ({})", s.win_bridge_mode, s.win_bridge_recovering_tag)
            }
            WinBridgeState::Failed => {
                format!("{} ({})", s.win_bridge_mode, s.win_bridge_failed_tag)
            }
            _ if bridge_needs_auth => {
                format!("{} ({})", s.win_bridge_mode, s.tun_need_auth_tag)
            }
            _ if !snap.win_bridge_available => {
                format!("{} ({})", s.win_bridge_mode, s.win_bridge_missing_tag)
            }
            _ => s.win_bridge_mode.to_string(),
        };
        items.push(
            TrayItem::check("toggle-winbridge", bridge_label, snap.win_bridge_enabled)
                .enabled(!snap.tun_enabled),
        );
    }
    if snap.tun_supported {
        items.push(TrayItem::check("toggle-tun", tun_label, snap.tun_enabled));
    }

    items.push(TrayItem::Separator);
    items.push(TrayItem::action("copy-proxy-cmd", s.tray_copy_proxy_cmd));
    let quick_tools = TrayItem::submenu(
        s.tray_quick_actions,
        [
            TrayItem::action("reload-core", s.tray_restart_core).enabled(snap.connected),
            TrayItem::action("update-rulesets", s.updates_update_rulesets_now),
            TrayItem::Separator,
            TrayItem::action("open-logs", s.nav_logs),
            TrayItem::action("open-settings", s.nav_settings),
            TrayItem::action("open-updates", s.check_updates_now),
        ],
    );
    items.push(quick_tools);

    items.push(TrayItem::Separator);
    items.push(TrayItem::action("quit", s.tray_quit));
    items
}

/// Holds the live Rune `Tray` icon and synchronizes its icon/tooltip/menu from any thread.
pub struct TrayController {
    tray: Arc<Mutex<Option<Tray>>>,
    snapshot: Arc<Mutex<TraySnapshot>>,
    last_connected_icon: Arc<Mutex<bool>>,
}

impl TrayController {
    pub fn start(
        app_handle: AppHandle<HacAppState>,
        bus: CommandBus,
        system_proxy_isolated: bool,
    ) -> Arc<Self> {
        let snapshot = Arc::new(Mutex::new(TraySnapshot {
            system_proxy_isolated,
            ..Default::default()
        }));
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
                    let _ = bus_cb.send(AppCommand::ToggleProxyMode(ProxyMode::System));
                }
                "toggle-winbridge" => {
                    let needs_auth_and_off = {
                        let guard = snap_cb.lock().unwrap();
                        let needs_auth = if PlatformKind::current() == PlatformKind::Windows {
                            !guard.tun_ready
                        } else {
                            !guard.win_bridge_available
                        };
                        needs_auth && !guard.win_bridge_enabled
                    };
                    if needs_auth_and_off {
                        handle_cb.update(|st, _| {
                            st.app_proxy_scope = "win_bridge".to_string();
                            st.open_standalone_subpage(NavPage::WinBridge);
                        });
                        handle_cb.open();
                    } else {
                        let _ = bus_cb.send(AppCommand::ToggleProxyMode(ProxyMode::Transparent));
                    }
                }
                "toggle-tun" => {
                    let needs_auth_and_off = {
                        let guard = snap_cb.lock().unwrap();
                        !guard.tun_ready && !guard.tun_enabled
                    };
                    if needs_auth_and_off {
                        handle_cb.update(|st, _| {
                            st.app_proxy_scope = "tun".to_string();
                            st.open_standalone_subpage(NavPage::AppProxy);
                        });
                        handle_cb.open();
                    } else {
                        let _ = bus_cb.send(AppCommand::ToggleProxyMode(ProxyMode::Tun));
                    }
                }
                "copy-proxy-cmd" => {
                    let port = snap_cb.lock().unwrap().mixed_port;
                    let cmd_str = format_terminal_proxy_command(port);
                    handle_cb.update(move |st, tx| {
                        st.copy_text_with_toast(tx, cmd_str);
                    });
                }
                "reload-core" => {
                    let _ = bus_cb.send(AppCommand::ReloadCore);
                }
                "update-rulesets" => {
                    let _ = bus_cb.send(AppCommand::UpdateAllRuleSets);
                }
                "open-logs" => {
                    handle_cb.update(|st, _| {
                        st.navigate(NavPage::Logs);
                    });
                    handle_cb.open();
                }
                "open-settings" => {
                    handle_cb.update(|st, _| {
                        st.open_standalone_settings();
                    });
                    handle_cb.open();
                }
                "open-updates" => {
                    handle_cb.update(|st, _| {
                        st.open_updates_tab(UpdateTab::App);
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
                other => {
                    if let Some(id_str) = other.strip_prefix("node:")
                        && let Ok(node_id) = id_str.parse::<i64>()
                    {
                        let _ = bus_cb.send(AppCommand::SelectNode(node_id));
                    }
                }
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
        let guard = self.tray.lock().unwrap();
        let (menu, tip, connected) = {
            let mut s = self.snapshot.lock().unwrap();
            s.apply_core_snapshot(snap);
            (build_tray_menu(&s), s.tooltip(), s.connected)
        };
        self.apply_visuals_locked(&guard, menu, &tip, connected);
    }

    pub fn update_sys_proxy_check(&self, check: SystemProxyCheck) {
        let guard = self.tray.lock().unwrap();
        let (menu, tip, connected) = {
            let mut s = self.snapshot.lock().unwrap();
            s.sys_proxy_check = check;
            (build_tray_menu(&s), s.tooltip(), s.connected)
        };
        self.apply_visuals_locked(&guard, menu, &tip, connected);
    }

    pub fn update_from_updater(&self, upd: &DesktopUpdateState) {
        // P2-03: Hold `tray` lock across revision check, snapshot mutation, AND final menu publish
        // so out-of-order threads can never overwrite a newer tray menu with a stale revision.
        let guard = self.tray.lock().unwrap();
        let (menu, tip, connected) = {
            let mut s = self.snapshot.lock().unwrap();
            if !s.apply_update_state(upd) {
                return;
            }
            (build_tray_menu(&s), s.tooltip(), s.connected)
        };
        self.apply_visuals_locked(&guard, menu, &tip, connected);
    }

    fn apply_visuals_locked(
        &self,
        guard: &std::sync::MutexGuard<'_, Option<Tray>>,
        menu: Vec<TrayItem>,
        tooltip: &str,
        connected: bool,
    ) {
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
    let (png_1x, png_2x) = if active {
        (TRAY_ACTIVE_PNG, TRAY_ACTIVE_2X_PNG)
    } else {
        (TRAY_IDLE_PNG, TRAY_IDLE_2X_PNG)
    };
    let icon = TrayIcon::from_png(png_1x).map(|base| match TrayIcon::from_png(png_2x) {
        Ok(hi) => base.with_representation(hi),
        Err(_) => base,
    });
    icon.unwrap_or_else(|_| {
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

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn macos_isolated_tray_omits_system_proxy() {
        for isolated in [true, false] {
            let snap = TraySnapshot {
                system_proxy_isolated: isolated,
                language: "ZH_CN".into(),
                ..Default::default()
            };
            let menu = build_tray_menu(&snap);
            assert_eq!(
                menu.iter().any(
                    |item| matches!(item, TrayItem::Check { label, .. } if label == "系统代理")
                ),
                !isolated
            );
        }
    }

    #[test]
    fn smart_tray_tracks_the_runtime_primary_without_a_synthetic_profile() {
        use hacbox_core_client::{OutboundGroupSnapshot, ProxyProfile};
        let mut snap = StateSnapshot::default();
        snap.status.state = CoreState::Running;
        snap.settings.outbound_mode = "RULE".into();
        snap.settings.policy_groups_enabled = Some(false);
        snap.settings.selected_profile_id = 1;
        snap.settings.smart_mode.enabled = true;
        snap.settings.smart_mode.active = true;
        snap.settings.smart_mode.active_group_id = 42;
        snap.profiles = (1..=2)
            .map(|id| ProxyProfile {
                id,
                group_id: 42,
                name: format!("Exit {id}"),
                ..Default::default()
            })
            .collect();
        let mut tray = TraySnapshot::default();
        for id in [2, 1] {
            snap.runtime_groups = Some(vec![OutboundGroupSnapshot {
                tag: "proxy".into(),
                group_type: "smart".into(),
                resolved: format!("node_{id}"),
                delay_ms: 23,
                ..Default::default()
            }]);
            tray.apply_core_snapshot(&snap);
            assert_eq!(tray.active_profile_name, format!("Smart Exit {id} (23 ms)"));
            assert_eq!(tray.quick_nodes.len(), 2);
            assert_eq!(snap.settings.selected_profile_id, 1);
        }
        snap.status.state = CoreState::Stopped;
        tray.apply_core_snapshot(&snap);
        assert_eq!(tray.active_profile_name, "Smart");
    }

    #[test]
    fn tray_menu_uses_compact_labels_localized_outbound_mode_and_truncates_long_nodes() {
        let snap = TraySnapshot {
            connected: true,
            outbound_mode: "RULE".into(),
            system_proxy_enabled: true,
            tun_supported: true,
            win_bridge_supported: true,
            win_bridge_available: true,
            tun_ready: false,
            mixed_port: 2080,
            active_profile_id: 1,
            active_profile_name: "[美国] 超级超长高速专线节点名称-VMess-01-Tokyo-Relay".into(),
            quick_nodes: vec![TrayNodeEntry {
                id: 1,
                name: "[美国] 超级超长高速专线节点名称-VMess-01-Tokyo-Relay".into(),
                latency_ms: 88,
            }],
            language: "ZH_CN".into(),
            ..Default::default()
        };
        let menu = build_tray_menu(&snap);
        assert!(menu.len() >= 11);

        let titles: Vec<String> = menu
            .iter()
            .filter_map(|item| match item {
                TrayItem::Action { label, .. }
                | TrayItem::Check { label, .. }
                | TrayItem::Submenu { label, .. } => Some(label.clone()),
                TrayItem::Separator => None,
                _ => None,
            })
            .collect();

        // Top-level node switcher stays compact ("切换节点") without embedding the long active node name.
        assert!(titles.iter().any(|t| t == "切换节点"));
        assert!(!titles.iter().any(|t| t.contains("VMess-01")));

        // Outbound mode uses localized Chinese ("出站模式: 规则") instead of raw uppercase "RULE".
        assert!(titles.iter().any(|t| t == "出站模式: 规则"));
        assert!(!titles.iter().any(|t| t.contains("RULE")));

        // Copy proxy command and unauthorized tags stay concise.
        assert!(titles.iter().any(|t| t == "复制代理命令"));
        // Linux eBPF can be available independently of TUN authorization.
        let expected = if cfg!(windows) {
            "透明代理 (未授权)"
        } else {
            "透明代理"
        };
        assert!(titles.iter().any(|t| t == expected));
        let unavailable = TraySnapshot {
            win_bridge_available: false,
            tun_ready: true,
            ..snap
        };
        let expected = if cfg!(windows) {
            "透明代理 (后端不可用)"
        } else {
            "透明代理 (未授权)"
        };
        assert!(
            build_tray_menu(&unavailable)
                .iter()
                .any(|item| { matches!(item, TrayItem::Check { label, .. } if label == expected) })
        );
        assert!(titles.iter().any(|t| t == "TUN 模式 (未授权)"));

        // Long node names inside submenu are truncated to <= 22 chars with '…' + latency.
        let submenu_items = menu
            .iter()
            .find_map(|item| match item {
                TrayItem::Submenu { label, items, .. } if label == "切换节点" => Some(items),
                _ => None,
            })
            .expect("switch node submenu");
        match &submenu_items[0] {
            TrayItem::Check { label, checked, .. } => {
                assert!(*checked);
                assert!(
                    label.contains('…') && label.ends_with("  (88ms)"),
                    "got: {label}"
                );
                let prefix = label.strip_suffix("  (88ms)").unwrap();
                assert_eq!(prefix.chars().count(), 22);
            }
            other => panic!("expected check item, got {other:?}"),
        }
    }

    #[test]
    fn tray_update_state_drops_out_of_order_stale_revisions() {
        let mut snap = TraySnapshot::default();
        let newer = DesktopUpdateState {
            phase: DesktopUpdatePhase::Ready,
            has_update: true,
            release: Some(hacbox_updater::DesktopReleaseInfo {
                latest_version: "0.3.9".into(),
                ..Default::default()
            }),
            revision: 11,
            ..Default::default()
        };
        let older = DesktopUpdateState {
            phase: DesktopUpdatePhase::Downloading,
            has_update: true,
            release: Some(hacbox_updater::DesktopReleaseInfo {
                latest_version: "0.3.8".into(),
                ..Default::default()
            }),
            revision: 10,
            ..Default::default()
        };
        assert!(snap.apply_update_state(&newer));
        assert!(!snap.apply_update_state(&older));
        assert_eq!(snap.update_revision, 11);
        assert!(snap.update_ready);
        assert_eq!(snap.latest_version, "0.3.9");
    }
}
