//! HacBox Desktop — Pure-Rust / `anomalyco/rune` application shell for Windows & Linux
//! (with clean `hacbox-platform` extension seam for future macOS support).

#![cfg_attr(not(debug_assertions), windows_subsystem = "windows")]
#![forbid(unsafe_code)]

pub mod app_state;
pub mod commands;
pub mod pages;
pub mod runtime;
pub mod tray;

use std::sync::{Arc, OnceLock, mpsc};

use hacbox_core_client::{CoreState, SystemProxyCheck};
use hacbox_ui::{
    HacTheme, ProxyHealthBadge, StatusTone, ToastTone, UiStrings, hairline_divider, pill_button,
    sidebar_nav_item, status_badge, status_dot, toast_banner,
};
use rune::tok::type_;
use rune::{
    App, AppSpec, CloseResponse, Color, ColorScheme, CpuFirst, Cursor, Cx, El, PowerEvent,
    ScrollSpec, Tx, col, el, row, spacer, text,
};
use rune_kit::{ToastRegion, root};

use crate::app_state::{HacAppState, LaunchOptions, NavPage};
use crate::commands::{AppCommand, CommandBus};
use crate::runtime::{RuntimeController, resolve_runtime_services};

const SINGLE_INSTANCE_ID: &str = "com.hacrubin.hacbox";

/// Resolves the full desktop release version, preserving 4-part hotfix versions
/// (e.g. `0.3.0.1`) injected via `HACBOX_APP_VERSION` at build time.
pub fn resolved_app_version() -> &'static str {
    match option_env!("HACBOX_APP_VERSION") {
        Some(v) if !v.is_empty() => v,
        _ => env!("CARGO_PKG_VERSION"),
    }
}

static RUNTIME_CTRL: OnceLock<Arc<RuntimeController>> = OnceLock::new();

fn proxy_health_badge(state: &HacAppState) -> ProxyHealthBadge {
    if state.status.system_proxy_waiting.unwrap_or(false) {
        return ProxyHealthBadge::WaitingNetwork;
    }
    match state.sys_proxy_status {
        SystemProxyCheck::Checking => ProxyHealthBadge::Checking,
        SystemProxyCheck::External => ProxyHealthBadge::ExternalTakeover,
        SystemProxyCheck::Failed => ProxyHealthBadge::Failed,
        SystemProxyCheck::Active | SystemProxyCheck::Off => ProxyHealthBadge::Ok,
    }
}

fn nav_badge_for(state: &HacAppState, page: NavPage) -> Option<String> {
    match page {
        NavPage::Proxies if !state.profiles.is_empty() => Some(state.profiles.len().to_string()),
        NavPage::Connections if state.stats.active_connections > 0 => {
            Some(state.stats.active_connections.to_string())
        }
        NavPage::Updates if state.update_state.has_update => Some("NEW".to_string()),
        _ => None,
    }
}

fn view_sidebar(state: &HacAppState, theme: &HacTheme, s: &'static UiStrings) -> El {
    let t = &theme.tokens;
    let collapsed = state.sidebar_collapsed;
    let width = if collapsed { 64.0 } else { 224.0 };

    let brand = row()
        .w_full()
        .h(44.0)
        .px(if collapsed { 8.0 } else { 12.0 })
        .center_y()
        .justify_between()
        .child(
            row()
                .center_y()
                .gap(8.0)
                .child(status_dot(
                    if state.is_running() {
                        t.green
                    } else if state.core_connected {
                        t.primary
                    } else {
                        t.amber
                    },
                    9.0,
                ))
                .child(if collapsed {
                    el().size(0.0, 0.0)
                } else {
                    text("HacBox")
                        .font(type_::TITLE)
                        .color(t.text)
                        .single_line()
                }),
        )
        .child(
            el().key("sidebar-collapse-btn")
                .role("button")
                .focusable(true)
                .cursor(Cursor::Pointer)
                .px(6.0)
                .py(4.0)
                .radius(t.radii.control)
                .hover_fill(t.hover)
                .on_press(|st: &mut HacAppState| {
                    st.sidebar_collapsed = !st.sidebar_collapsed;
                })
                .child(
                    text(if collapsed { "»" } else { "«" })
                        .font(theme.kit.ty.ui_medium)
                        .color(t.text_muted),
                ),
        );

    let mut nav_col = col()
        .key("hacbox-sidebar-nav")
        .w_full()
        .grow(1.0)
        .min_h(0.0)
        .gap(3.0)
        .scroll(ScrollSpec::default());
    for page in NavPage::ALL {
        let badge = nav_badge_for(state, page);
        nav_col = nav_col.child(sidebar_nav_item(
            theme,
            page.key(),
            page.glyph(),
            page.label(s),
            badge.as_deref(),
            state.page == page,
            collapsed,
            move |st: &mut HacAppState| {
                st.navigate(page);
            },
        ));
    }

    let running = state.is_running();
    let footer = col()
        .w_full()
        .gap(8.0)
        .pt(8.0)
        .child(hairline_divider(theme))
        .child(pill_button(
            theme,
            "sidebar-connect-btn",
            if collapsed {
                if running { "■" } else { "▶" }
            } else if running {
                s.dashboard_action_disconnect
            } else {
                s.dashboard_action_connect
            },
            !running,
            false,
            |st: &mut HacAppState| st.dispatch(AppCommand::ToggleConnect),
        ));

    col()
        .key("hacbox-sidebar")
        .w(width)
        .h_full()
        .padding(10.0)
        .gap(8.0)
        .fill(t.sidebar)
        .child(brand)
        .child(nav_col)
        .child(footer)
}

fn view_topbar(state: &HacAppState, theme: &HacTheme, s: &'static UiStrings) -> El {
    let t = &theme.tokens;
    let core_badge = match state.status.state {
        CoreState::Running => status_badge(theme, s.status_connected, StatusTone::Success),
        CoreState::Starting => status_badge(theme, s.status_connecting, StatusTone::Info),
        CoreState::Stopping => status_badge(theme, s.status_disconnecting, StatusTone::Warning),
        CoreState::Stopped => status_badge(theme, s.status_disconnected, StatusTone::Neutral),
    };

    let current_mode = state.settings.outbound_mode.to_ascii_uppercase();
    let mode_btn = |mode_code: &'static str, label: &'static str| {
        let active = current_mode == mode_code;
        el().key(format!("topbar-mode-{mode_code}"))
            .role("button")
            .focusable(true)
            .cursor(Cursor::Pointer)
            .px(10.0)
            .py(4.0)
            .radius(t.radii.pill)
            .fill(if active {
                t.primary
            } else {
                Color::TRANSPARENT
            })
            .hover_fill(if active { t.primary } else { t.hover })
            .on_press(move |st: &mut HacAppState| {
                st.dispatch(AppCommand::SetOutboundMode(mode_code.to_string()));
            })
            .child(
                text(label)
                    .font(theme.kit.ty.small_medium)
                    .color(if active { t.on_primary } else { t.text_muted })
                    .single_line(),
            )
    };

    let mode_switcher = row()
        .center_y()
        .gap(2.0)
        .padding(2.0)
        .radius(t.radii.pill)
        .fill(t.block)
        .child(mode_btn("RULE", s.mode_rule))
        .child(mode_btn("GLOBAL", s.mode_global))
        .child(mode_btn("DIRECT", s.mode_direct));

    let mut bar = row()
        .key("hacbox-topbar")
        .w_full()
        .h(52.0)
        .px(20.0)
        .gap(10.0)
        .center_y()
        .fill(t.page)
        .child(core_badge)
        .child(mode_switcher);

    if let Some(proxy_msg) = s.system_proxy_badge(proxy_health_badge(state)) {
        bar = bar.child(status_badge(theme, proxy_msg, StatusTone::Warning));
    }
    if state.linux_tray_host_missing {
        bar = bar.child(status_badge(
            theme,
            s.linux_tray_unavailable_hint,
            StatusTone::Info,
        ));
    }

    bar = bar.child(spacer());

    if state.singbox_dashboard_url().is_some() {
        bar = bar.child(pill_button(
            theme,
            "topbar-open-sb-dash",
            s.sb_dash_open_browser,
            false,
            false,
            |st: &mut HacAppState| st.dispatch(AppCommand::OpenSingBoxDashboard),
        ));
    }

    bar
}

fn view_toasts(state: &HacAppState, theme: &HacTheme, layer: &mut Vec<El>) {
    if state.toasts.items().is_empty() {
        return;
    }
    let mut region = ToastRegion::new();
    for toast in state.toasts.items() {
        let id = toast.id;
        region = region.toast(toast_banner(
            theme,
            format!("toast-{id}"),
            toast.message.clone(),
            toast.tone,
            move |st: &mut HacAppState| st.dismiss_toast(id),
        ));
    }
    layer.push(region.build(&theme.kit));
}

/// Root Rune view function rendering Sidebar + Topbar + Active Page + Modals + Toasts.
pub fn view_shell(state: &HacAppState, cx: &mut Cx<HacAppState>) -> El {
    let theme = state.theme(cx.system_dark());
    let s = state.strings();
    let mut layer = Vec::new();

    let page_el = pages::view_active_page(state, &theme, s, cx, &mut layer);
    pages::tool_pages::view_active_modal(state, &theme, s, cx, &mut layer);
    view_toasts(state, &theme, &mut layer);

    let main_pane = col()
        .grow(1.0)
        .shrink()
        .min_w(0.0)
        .h_full()
        .fill(theme.tokens.page)
        .child(view_topbar(state, &theme, s))
        .child(hairline_divider(&theme))
        .child(
            col()
                .key("hacbox-page-scroll")
                .w_full()
                .grow(1.0)
                .shrink()
                .min_h(0.0)
                .padding(20.0)
                .scroll(ScrollSpec::default())
                .child(page_el),
        );

    let sidebar_divider = el()
        .w(1.0)
        .h_full()
        .fill(theme.tokens.divider)
        .a11y_hidden();

    let shell = row()
        .w_full()
        .h_full()
        .fill(theme.tokens.page)
        .child(view_sidebar(state, &theme, s))
        .child(sidebar_divider)
        .child(main_pane);

    root(shell, layer)
}

/// Flushes queued clipboard / external-URL / clipboard-QR `Tx` requests on the UI thread.
pub fn flush_ui_side_effects(state: &mut HacAppState, tx: &mut Tx) {
    if let Some(text) = state.pending_clipboard_copy.take() {
        tx.copy(text);
    }
    if let Some(url) = state.pending_open_url.take() {
        let _ = tx.open_url_then(&url, |st: &mut HacAppState, res, _| {
            if let Err(e) = res {
                st.push_toast(ToastTone::Error, format!("Failed to open URL: {e}"));
            }
        });
    }
    if let Some(group_id) = state.pending_qr_clipboard_group_id.take() {
        tx.read_clipboard(move |st: &mut HacAppState, content, _| {
            if let Some(img) = content.image() {
                st.dispatch(AppCommand::ImportQrImageBytes {
                    png_bytes: img.png().to_vec(),
                    group_id,
                });
            } else if !content.text().trim().is_empty() {
                st.dispatch(AppCommand::ImportLinks {
                    text: content.text().to_string(),
                    group_id,
                    group_name: String::new(),
                });
            } else {
                st.push_toast(ToastTone::Warning, st.strings().clipboard_empty);
            }
        });
    }
}

fn map_color_scheme(theme_mode: &str) -> ColorScheme {
    if theme_mode.eq_ignore_ascii_case("DARK") {
        ColorScheme::Dark
    } else if theme_mode.eq_ignore_ascii_case("LIGHT") {
        ColorScheme::Light
    } else {
        ColorScheme::System
    }
}

fn main() {
    let launch = LaunchOptions::from_env();

    // Enforce single instance for normal launches; skip when `--data-dir` isolates a test run.
    if !launch.is_isolated_test_run() && !rune::single_instance(SINGLE_INSTANCE_ID) {
        return;
    }

    let services = resolve_runtime_services(&launch);
    let data_dir_str = services.paths.data_dir.to_string_lossy().into_owned();
    let (cmd_tx, cmd_rx) = mpsc::channel::<AppCommand>();
    let bus = CommandBus::new(cmd_tx);

    let init_state = HacAppState::new(
        bus.clone(),
        launch.clone(),
        resolved_app_version().to_string(),
        data_dir_str,
    );
    let mut spec = AppSpec::new("HacBox", (1180.0, 760.0), HacAppState::default, view_shell);
    spec.min_size = Some((860.0, 580.0));

    let mut app = App::new(spec)
        .with_state(init_state)
        .cpu_first(CpuFirst::Only)
        .keep_running()
        .release_gpu_when_closed()
        .on_close_request(|st: &mut HacAppState, tx: &mut Tx| {
            flush_ui_side_effects(st, tx);
            if st.settings.close_to_tray && !st.linux_tray_host_missing {
                st.window_visible = false;
                st.dispatch(AppCommand::WindowVisibilityChanged(false));
                CloseResponse::Close
            } else {
                st.dispatch(AppCommand::QuitApp);
                CloseResponse::Close
            }
        })
        .on_close(|st: &mut HacAppState, _| {
            st.window_visible = false;
            st.dispatch(AppCommand::WindowVisibilityChanged(false));
        })
        .on_visibility(|st: &mut HacAppState, visible: bool, tx: &mut Tx| {
            st.window_visible = visible;
            flush_ui_side_effects(st, tx);
            st.dispatch(AppCommand::WindowVisibilityChanged(visible));
        })
        .on_power(|st: &mut HacAppState, ev: PowerEvent, _| {
            let event_name = match ev {
                PowerEvent::WillSleep => "suspend",
                PowerEvent::DidWake { .. } => "resume",
                PowerEvent::ScreenLocked => "lock",
                PowerEvent::ScreenUnlocked => "unlock",
                _ => return,
            };
            st.dispatch(AppCommand::PowerEvent {
                event: event_name.to_string(),
                source: "rune-power".to_string(),
            });
        })
        .on_reopen(|st: &mut HacAppState, _has_visible: bool, _| {
            st.window_visible = true;
            st.dispatch(AppCommand::WindowVisibilityChanged(true));
            false
        })
        .on_quit(|st: &mut HacAppState, _| {
            // Note: on Windows `on_quit` can run during WM_QUERYENDSESSION where another app
            // might still abort shutdown; destructive WinINet clear is handled by
            // `Win32SessionEndWatcher` on confirmed `WM_ENDSESSION` (`wParam != 0`) or explicit
            // `AppCommand::QuitApp`.
            let _ = st;
        });

    if launch.start_minimized && !launch.force_show {
        app = app.windowless();
    }

    let handle = app.handle();
    handle.set_color_scheme(map_color_scheme("SYSTEM"));
    let ctrl = RuntimeController::start(handle, bus, cmd_rx, services, launch);
    let _ = RUNTIME_CTRL.set(Arc::clone(&ctrl));

    app.run();

    // Ensure clean teardown when event loop exits normally.
    ctrl.shutdown_sync();
    rune::release_instance();
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::app_state::TrafficTick;
    use crate::tray::{TraySnapshot, build_tray_menu};
    use hacbox_core_client::{CoreStatus, StateSnapshot};
    use rune::{Env, Runtime};

    #[test]
    fn launch_options_parses_flags_and_data_dir() {
        let opts = LaunchOptions::parse_args([
            "--start-minimized",
            "--data-dir",
            r"C:\Temp\hacbox-isolated",
        ]);
        assert!(opts.start_minimized);
        assert!(!opts.force_show);
        assert!(opts.is_isolated_test_run());
        assert_eq!(
            opts.data_dir_override.as_deref(),
            Some(std::path::Path::new(r"C:\Temp\hacbox-isolated"))
        );

        let show = LaunchOptions::parse_args(["--show", "--data-dir=/tmp/hb"]);
        assert!(show.force_show);
        assert_eq!(
            show.data_dir_override.as_deref(),
            Some(std::path::Path::new("/tmp/hb"))
        );
    }

    #[test]
    fn headless_shell_renders_and_navigates_all_13_pages() {
        let (tx, rx) = mpsc::channel();
        let state = HacAppState::new(
            CommandBus::new(tx),
            LaunchOptions::default(),
            "0.3.0".into(),
            "C:\\Temp\\hacbox-test".into(),
        );
        let env = Env {
            system_dark: true,
            scale: 1.0,
        };
        let mut rt = Runtime::new(state, view_shell, (1180.0, 760.0), env);
        rt.frame(0.0);
        assert_eq!(rt.state.page, NavPage::Dashboard);

        // Click sidebar item to navigate to Settings
        let (x, y) = rt
            .find(NavPage::Settings.key())
            .expect("settings nav item should be laid out");
        rt.pointer_down(x, y);
        rt.pointer_up(x, y);
        rt.frame(1.0 / 60.0);
        assert_eq!(rt.state.page, NavPage::Settings);

        // Render every single page cleanly without panics
        for page in NavPage::ALL {
            rt.update(|st, _| st.navigate(page));
            rt.frame(1.0 / 60.0);
        }

        // Click sidebar connect button and verify AppCommand::ToggleConnect dispatched
        let (cx, cy) = rt
            .find("sidebar-connect-btn")
            .expect("connect button should be laid out");
        rt.pointer_down(cx, cy);
        rt.pointer_up(cx, cy);
        rt.frame(1.0 / 60.0);

        let mut saw_toggle = false;
        while let Ok(cmd) = rx.try_recv() {
            if matches!(cmd, AppCommand::ToggleConnect) {
                saw_toggle = true;
            }
        }
        assert!(saw_toggle);
    }

    #[test]
    fn state_snapshot_guard_and_traffic_ring_and_tool_sync_guards_work() {
        let mut st = HacAppState::default();
        let s1 = StateSnapshot {
            snapshot_revision: Some(10),
            server_instance_id: Some("daemon-1".into()),
            status: CoreStatus {
                state: CoreState::Running,
                status_revision: Some(10),
                server_instance_id: Some("daemon-1".into()),
                active_native_port: Some(19090),
                native_dashboard_ready: Some(true),
                ..Default::default()
            },
            ..Default::default()
        };
        assert!(st.apply_snapshot(s1));
        assert_eq!(
            st.singbox_dashboard_url().as_deref(),
            Some("http://127.0.0.1:19090/dashboard/")
        );

        // Older revision rejected
        let stale = StateSnapshot {
            snapshot_revision: Some(9),
            server_instance_id: Some("daemon-1".into()),
            ..Default::default()
        };
        assert!(!st.apply_snapshot(stale));

        // Traffic history caps cleanly at 60 ticks
        for i in 0..80 {
            st.traffic_history.push(TrafficTick {
                up_bytes_per_sec: i as f64,
                down_bytes_per_sec: (i * 2) as f64,
                ..Default::default()
            });
        }
        assert_eq!(
            st.traffic_history.len(),
            app_state::TRAFFIC_HISTORY_CAPACITY
        );
        assert_eq!(st.traffic_history.upload_series()[0], 20.0);

        // Concurrent per-tool sync protection
        assert!(st.begin_tool_sync("git"));
        assert!(!st.begin_tool_sync("git"));
        st.finish_tool_sync("git");
        assert!(st.begin_tool_sync("git"));
    }

    #[test]
    fn tray_menu_reflects_live_connection_mode_and_updates() {
        let snap = TraySnapshot {
            connected: true,
            outbound_mode: "GLOBAL".into(),
            system_proxy_enabled: true,
            update_ready: true,
            latest_version: "0.3.1".into(),
            language: "EN".into(),
            ..Default::default()
        };

        let menu = build_tray_menu(&snap);
        assert!(menu.len() >= 8);
        assert!(snap.tooltip().contains("GLOBAL"));
    }

    fn click_key(rt: &mut Runtime<HacAppState>, key: &str) {
        let (x, y) = rt
            .find(key)
            .unwrap_or_else(|| panic!("expected key '{key}' to be laid out"));
        rt.pointer_down(x, y);
        rt.pointer_up(x, y);
        rt.frame(1.0 / 60.0);
    }

    fn drain_commands(rx: &mpsc::Receiver<AppCommand>) -> Vec<AppCommand> {
        let mut out = Vec::new();
        while let Ok(cmd) = rx.try_recv() {
            out.push(cmd);
        }
        out
    }

    #[test]
    fn headless_slice_b_telemetry_and_services_pages_interact_cleanly() {
        use hacbox_core_client::{
            ActiveConnection, AppTrafficRankItem, CloudRemoteMeta, CoreLogEntry,
            DomainTrafficRankItem, NodeTrafficTotals, ProxyConfig, ProxyProfile, TailscaleConfig,
            TailscalePeerStatus, TailscalePingResult, TailscaleStatusSnapshot,
            TrafficStatsResponse, TrafficTimeBucket,
        };
        use std::collections::BTreeMap;

        let (tx, rx) = mpsc::channel();
        let mut st = HacAppState::new(
            CommandBus::new(tx),
            LaunchOptions::default(),
            "0.3.0".into(),
            "C:\\Temp\\hacbox-test".into(),
        );
        st.profiles.push(ProxyProfile {
            id: 11,
            group_id: 1,
            name: "JP-Tokyo-01".into(),
            protocol: "VLESS".into(),
            config: ProxyConfig {
                protocol: "VLESS".into(),
                server: "jp.example.com".into(),
                server_port: 443,
                ..Default::default()
            },
            latency_ms: 42,
            ..Default::default()
        });
        let mut node_map = BTreeMap::new();
        node_map.insert(
            "11".into(),
            NodeTrafficTotals {
                tx_bytes: 1_500_000,
                rx_bytes: 9_200_000,
            },
        );
        st.traffic_stats = TrafficStatsResponse {
            range: "day".into(),
            total_bytes: 12_000_000,
            proxy_up: 2_000_000,
            proxy_down: 8_000_000,
            direct_up: 500_000,
            direct_down: 1_500_000,
            buckets: vec![
                TrafficTimeBucket {
                    key: "01".into(),
                    label: "00:00".into(),
                    proxy_bytes: 6_000_000,
                    direct_bytes: 1_000_000,
                    total_bytes: 7_000_000,
                },
                TrafficTimeBucket {
                    key: "02".into(),
                    label: "12:00".into(),
                    proxy_bytes: 4_000_000,
                    direct_bytes: 1_000_000,
                    total_bytes: 5_000_000,
                },
            ],
            apps: vec![AppTrafficRankItem {
                app_id: "chrome.exe".into(),
                label: "Chrome".into(),
                proxy_up: 1_000_000,
                proxy_down: 5_000_000,
                direct_up: 100_000,
                direct_down: 200_000,
                total_bytes: 6_300_000,
                ..Default::default()
            }],
            domains: Some(vec![DomainTrafficRankItem {
                domain: "github.com".into(),
                proxy_up: 500_000,
                proxy_down: 3_000_000,
                direct_up: 0,
                direct_down: 0,
                total_bytes: 3_500_000,
            }]),
            nodes: Some(node_map),
        };

        st.connections = vec![
            ActiveConnection {
                id: "c-1".into(),
                network: "tcp".into(),
                domain: "github.com".into(),
                destination: "140.82.114.4:443".into(),
                outbound: "PROXY".into(),
                rule: "geosite-github".into(),
                process_name: "git.exe".into(),
                upload: 1024,
                download: 8192,
                ..Default::default()
            },
            ActiveConnection {
                id: "c-2".into(),
                network: "udp".into(),
                domain: "dns.alidns.com".into(),
                destination: "223.5.5.5:443".into(),
                outbound: "DIRECT".into(),
                rule: "geosite-cn".into(),
                process_name: "svchost.exe".into(),
                upload: 256,
                download: 512,
                ..Default::default()
            },
        ];

        st.logs.replace_all(vec![
            CoreLogEntry {
                id: 1,
                timestamp_ms: 1_700_000_001_000,
                level: 2,
                message: "dial tcp timeout".into(),
            },
            CoreLogEntry {
                id: 2,
                timestamp_ms: 1_700_000_002_000,
                level: 3,
                message: "dns cache miss".into(),
            },
            CoreLogEntry {
                id: 3,
                timestamp_ms: 1_700_000_003_000,
                level: 4,
                message: "sing-box started".into(),
            },
            CoreLogEntry {
                id: 4,
                timestamp_ms: 1_700_000_004_000,
                level: 5,
                message: "verbose trace".into(),
            },
        ]);

        st.settings.tailscale = Some(TailscaleConfig {
            enabled: true,
            hostname: Some("hacbox-win".into()),
            ..Default::default()
        });
        st.tailscale_status = TailscaleStatusSnapshot {
            running: true,
            endpoint_active: true,
            backend_state: "Running".into(),
            auth_url: Some("https://login.tailscale.com/a/test123".into()),
            network_name: Some("example.ts.net".into()),
            magic_dns_suffix: Some("tail1234.ts.net".into()),
            self_peer: Some(TailscalePeerStatus {
                stable_id: "self".into(),
                host_name: "hacbox-win".into(),
                tailscale_ips: vec!["100.64.0.1".into()],
                online: true,
                ..Default::default()
            }),
            peers: vec![TailscalePeerStatus {
                stable_id: "peer-1".into(),
                host_name: "tokyo-exit".into(),
                os: Some("linux".into()),
                tailscale_ips: vec!["100.64.0.9".into()],
                online: true,
                exit_node_option: true,
                ..Default::default()
            }],
            ..Default::default()
        };
        st.tailscale_pings.insert(
            "100.64.0.9".into(),
            TailscalePingResult {
                latency_ms: 28.4,
                is_direct: true,
                ..Default::default()
            },
        );

        st.settings.sync_provider = "WEBDAV".into();
        st.cloud_remote_meta = Some(CloudRemoteMeta {
            exists: true,
            encrypted: true,
            updated_at_ms: 1_700_000_000_000,
            device_name: "Workstation".into(),
            platform: "windows".into(),
            group_count: 2,
            profile_count: 14,
            rule_count: 8,
            size_bytes: 24_576,
        });
        st.sync_tool_edits_from_settings(true);

        let env = Env {
            system_dark: true,
            scale: 1.0,
        };
        let mut rt = Runtime::new(st, view_shell, (1280.0, 960.0), env);

        // 1. Traffic Analytics: render all 4 dimension tabs + trigger reset confirm
        rt.update(|st, _| st.navigate(NavPage::TrafficStats));
        rt.frame(0.0);
        for tab in 0..4 {
            rt.update(|st, _| st.tools.traffic_tab = tab);
            rt.frame(1.0 / 60.0);
        }
        click_key(&mut rt, "traffic-reset-btn");
        assert!(matches!(rt.state.modal, app_state::ActiveModal::Confirm(_)));
        click_key(&mut rt, "modal-confirm-confirm");
        assert!(matches!(rt.state.modal, app_state::ActiveModal::None));
        let cmds = drain_commands(&rx);
        assert!(cmds.iter().any(|c| matches!(
            c,
            AppCommand::ResetTrafficStats {
                include_profiles: true
            }
        )));

        // 2. Connections: filter chips + close single + close all
        rt.update(|st, _| st.navigate(NavPage::Connections));
        rt.frame(1.0 / 60.0);
        click_key(&mut rt, "conn-filter-proxy");
        assert_eq!(rt.state.tools.conn_outbound_filter, 1);
        click_key(&mut rt, "conn-close-0");
        click_key(&mut rt, "conn-filter-all");
        assert_eq!(rt.state.tools.conn_outbound_filter, 0);
        click_key(&mut rt, "conn-close-all");
        let cmds = drain_commands(&rx);
        assert!(
            cmds.iter()
                .any(|c| matches!(c, AppCommand::CloseConnection(id) if id == "c-1"))
        );
        assert!(
            cmds.iter()
                .any(|c| matches!(c, AppCommand::CloseAllConnections))
        );

        // 3. Logs: level filter chips + pause toggle + clear
        rt.update(|st, _| st.navigate(NavPage::Logs));
        rt.frame(1.0 / 60.0);
        click_key(&mut rt, "logs-level-error");
        assert_eq!(rt.state.log_level_filter, Some(2));
        click_key(&mut rt, "logs-level-warn");
        assert_eq!(rt.state.log_level_filter, Some(3));
        click_key(&mut rt, "logs-level-all");
        assert_eq!(rt.state.log_level_filter, None);
        click_key(&mut rt, "logs-pause-toggle");
        assert!(rt.state.tools.log_paused);
        click_key(&mut rt, "logs-clear");
        assert!(rt.state.logs.entries().is_empty());
        let cmds = drain_commands(&rx);
        assert!(cmds.iter().any(|c| matches!(c, AppCommand::ClearLogs)));

        // 4. Tailscale: ping peer + set exit node + settings tab save
        rt.update(|st, _| st.navigate(NavPage::Tailscale));
        rt.frame(1.0 / 60.0);
        click_key(&mut rt, "ts-peer-ping-0");
        click_key(&mut rt, "ts-peer-exit-0");
        rt.update(|st, _| st.tools.ts_tab = 1);
        rt.frame(1.0 / 60.0);
        click_key(&mut rt, "ts-save-settings-btn");
        let cmds = drain_commands(&rx);
        assert!(cmds.iter().any(
            |c| matches!(c, AppCommand::TailscalePing { peer_ip, .. } if peer_ip == "100.64.0.9")
        ));
        assert!(cmds.iter().any(|c| matches!(
            c,
            AppCommand::TailscaleSetExitNode { stable_id, .. } if stable_id == "peer-1"
        )));
        assert!(
            cmds.iter()
                .any(|c| matches!(c, AppCommand::TailscaleLogin { .. }))
        );

        // 5. Cloud Sync: test + download confirm safety guard
        rt.update(|st, _| st.navigate(NavPage::CloudSync));
        rt.frame(1.0 / 60.0);
        click_key(&mut rt, "sync-test");
        click_key(&mut rt, "sync-download");
        assert!(matches!(rt.state.modal, app_state::ActiveModal::Confirm(_)));
        click_key(&mut rt, "modal-confirm-confirm");
        let cmds = drain_commands(&rx);
        assert!(cmds.iter().any(|c| matches!(c, AppCommand::CloudSyncTest)));
        assert!(
            cmds.iter()
                .any(|c| matches!(c, AppCommand::CloudSyncDownload))
        );
    }

    #[test]
    fn headless_slice_b_settings_updates_and_all_11_modals_work() {
        use crate::app_state::{
            ActiveModal, ChainEditorDraft, ConfirmDialogState, DashboardStyle, ImportDraft,
            NodeEditorDraft, OverridesDraft, PolicyGroupDraft, RoutingRuleDraft,
        };
        use hacbox_core_client::{CatalogRuleSet, RuleSetEntry, RuleSetsListResponse};
        use hacbox_platform::PlatformKind;
        use hacbox_updater::{DesktopReleaseInfo, DesktopUpdatePhase, ReleaseAssetInfo};

        let (tx, rx) = mpsc::channel();
        let mut st = HacAppState::new(
            CommandBus::new(tx),
            LaunchOptions::default(),
            "0.3.0".into(),
            "C:\\Temp\\hacbox-test".into(),
        );
        st.status = CoreStatus {
            state: CoreState::Running,
            active_native_port: Some(19090),
            native_dashboard_ready: Some(true),
            core_version: "0.3.0".into(),
            sing_box_version: "1.12.0".into(),
            ..Default::default()
        };
        st.update_state.has_update = true;
        st.update_state.phase = DesktopUpdatePhase::Ready;
        st.update_state.downloaded_bytes = 25_000_000;
        st.update_state.total_bytes = 25_000_000;
        st.update_state.sha256_verified = Some(true);
        st.update_state.release = Some(DesktopReleaseInfo {
            latest_tag: "v0.3.1".into(),
            latest_version: "0.3.1".into(),
            sing_box_version: "1.12.1".into(),
            published_at: "2026-12-20T00:00:00Z".into(),
            release_notes: "Pure-Rust Rune desktop release".into(),
            html_url: "https://github.com/hacrubin/HacBox/releases/tag/v0.3.1".into(),
            update_asset: Some(ReleaseAssetInfo {
                asset_id: "win32-x64-zip".into(),
                name: "HacBox-v0.3.1-win32-x64.zip".into(),
                size: 25_000_000,
                sha256: "abcdef".into(),
                ..Default::default()
            }),
            ..Default::default()
        });
        st.rule_sets = RuleSetsListResponse {
            entries: vec![RuleSetEntry {
                tag: "geosite-cn".into(),
                name: "China Sites".into(),
                ready: true,
                file_size_bytes: 512_000,
                ..Default::default()
            }],
            catalog: vec![CatalogRuleSet {
                tag: "geosite-openai".into(),
                name: "OpenAI".into(),
                category: "AI".into(),
            }],
        };

        let env = Env {
            system_dark: true,
            scale: 1.0,
        };
        let mut rt = Runtime::new(st, view_shell, (1280.0, 1200.0), env);

        // 1. Settings interactions (Appearance: OLED + palette + dashboard style; 3 OS privilege layouts)
        rt.update(|st, _| st.navigate(NavPage::Settings));
        rt.frame(0.0);
        click_key(&mut rt, "settings-oled-toggle");
        assert!(rt.state.settings.pure_black_dark);
        click_key(&mut rt, "settings-palette-3");
        assert_eq!(rt.state.settings.seed_color_index, 3);
        click_key(&mut rt, "settings-dash-style-classic");
        assert_eq!(rt.state.dashboard_style, DashboardStyle::Classic);

        for plat in [
            PlatformKind::Windows,
            PlatformKind::Linux,
            PlatformKind::MacOS,
        ] {
            rt.update(|st, _| st.platform = plat);
            rt.frame(1.0 / 60.0);
        }
        let cmds = drain_commands(&rx);
        assert!(
            cmds.iter()
                .any(|c| matches!(c, AppCommand::SaveSettings { .. }))
        );

        // 2. Updates: render Ready, Downloading, Paused, Failed phases & trigger ApplyUpdate
        rt.update(|st, _| st.navigate(NavPage::Updates));
        rt.frame(1.0 / 60.0);
        click_key(&mut rt, "updates-install-btn");
        rt.update(|st, _| st.update_state.phase = DesktopUpdatePhase::Downloading);
        rt.frame(1.0 / 60.0);
        click_key(&mut rt, "updates-pause-btn");
        rt.update(|st, _| st.update_state.phase = DesktopUpdatePhase::Paused);
        rt.frame(1.0 / 60.0);
        click_key(&mut rt, "updates-resume-btn");
        rt.update(|st, _| {
            st.update_state.phase = DesktopUpdatePhase::Failed;
            st.update_state.error = Some("checksum mismatch".into());
        });
        rt.frame(1.0 / 60.0);
        let cmds = drain_commands(&rx);
        assert!(cmds.iter().any(|c| matches!(c, AppCommand::ApplyUpdate)));
        assert!(cmds.iter().any(|c| matches!(c, AppCommand::PauseUpdate)));
        assert!(cmds.iter().any(|c| matches!(c, AppCommand::DownloadUpdate)));

        // 3. Exercise ALL 11 ActiveModal variants in headless Runtime
        // (1) NodeEditor
        rt.update(|st, _| {
            st.open_node_editor(NodeEditorDraft {
                name: "HK-01".into(),
                protocol: "VLESS".into(),
                server: "hk.example.com".into(),
                server_port: "443".into(),
                ..Default::default()
            });
        });
        rt.frame(1.0 / 60.0);
        click_key(&mut rt, "modal-node-proto-HYSTERIA2");
        click_key(&mut rt, "modal-node-save");
        assert!(matches!(rt.state.modal, ActiveModal::None));

        // (2) ChainEditor
        rt.update(|st, _| {
            st.open_chain_editor(ChainEditorDraft {
                name: "Relay".into(),
                hops: vec!["node:1".into(), "node:2".into()],
                ..Default::default()
            });
        });
        rt.frame(1.0 / 60.0);
        click_key(&mut rt, "modal-chain-save");
        assert!(matches!(rt.state.modal, ActiveModal::None));

        // (3) ImportDialog
        rt.update(|st, _| {
            st.open_import_dialog(ImportDraft {
                text: "vless://uuid@example.com:443#Demo".into(),
                group_id: 1,
                ..Default::default()
            });
        });
        rt.frame(1.0 / 60.0);
        click_key(&mut rt, "modal-import-submit");
        assert!(matches!(rt.state.modal, ActiveModal::None));

        // (4) OverridesEditor
        rt.update(|st, _| {
            st.open_overrides_editor(OverridesDraft {
                override_json: "{\"log\":{\"level\":\"warn\"}}".into(),
                preview_output: Some("{\"inbounds\":[]}".into()),
                check_error: None,
            });
        });
        rt.frame(1.0 / 60.0);
        click_key(&mut rt, "modal-overrides-preview-btn");
        click_key(&mut rt, "modal-overrides-save");
        assert!(matches!(rt.state.modal, ActiveModal::None));

        // (5) PolicyGroupEditor
        rt.update(|st, _| {
            st.open_policy_group_editor(PolicyGroupDraft {
                tag: "AutoBest".into(),
                group_type: "urltest".into(),
                include_all_nodes: true,
                ..Default::default()
            });
        });
        rt.frame(1.0 / 60.0);
        click_key(&mut rt, "modal-pg-save");
        assert!(matches!(rt.state.modal, ActiveModal::None));

        // (6) RoutingRuleEditor
        rt.update(|st, _| {
            st.open_routing_rule_editor(RoutingRuleDraft {
                name: "Proxy GitHub".into(),
                enabled: true,
                outbound: "PROXY".into(),
                domain_suffixes: ".github.com".into(),
                ..Default::default()
            });
        });
        rt.frame(1.0 / 60.0);
        click_key(&mut rt, "modal-rule-save");
        assert!(matches!(rt.state.modal, ActiveModal::None));

        // (7) RuleSetsDialog
        rt.update(|st, _| st.open_rule_sets_dialog());
        rt.frame(1.0 / 60.0);
        click_key(&mut rt, "modal-rs-update-all");
        rt.update(|st, _| st.modal_edits.ruleset_tab = 1);
        rt.frame(1.0 / 60.0);
        rt.update(|st, _| st.modal_edits.ruleset_tab = 2);
        rt.frame(1.0 / 60.0);
        click_key(&mut rt, "modal-rs-close");
        assert!(matches!(rt.state.modal, ActiveModal::None));

        // (8) Onboarding
        rt.update(|st, _| {
            st.modal = ActiveModal::Onboarding;
            st.sync_modal_edits_from_active();
        });
        rt.frame(1.0 / 60.0);
        click_key(&mut rt, "onboarding-next");
        assert_eq!(rt.state.modal_edits.onboarding_step, 1);
        click_key(&mut rt, "onboarding-next");
        assert_eq!(rt.state.modal_edits.onboarding_step, 2);
        click_key(&mut rt, "onboarding-finish");
        assert!(matches!(rt.state.modal, ActiveModal::None));

        // (9) StartupUpdate
        rt.update(|st, _| st.modal = ActiveModal::StartupUpdate);
        rt.frame(1.0 / 60.0);
        click_key(&mut rt, "modal-startup-upd-skip");
        assert!(matches!(rt.state.modal, ActiveModal::None));

        // (10) ModeGuide
        rt.update(|st, _| {
            st.modal = ActiveModal::ModeGuide;
            st.sync_modal_edits_from_active();
        });
        rt.frame(1.0 / 60.0);
        click_key(&mut rt, "mode-guide-set-global");
        click_key(&mut rt, "modal-mode-guide-done");
        assert!(matches!(rt.state.modal, ActiveModal::None));

        // (11) Confirm
        rt.update(|st, _| {
            st.open_confirm(ConfirmDialogState {
                title: "Confirm?".into(),
                description: "Proceed".into(),
                confirm_label: "Yes".into(),
                destructive: false,
                on_confirm: AppCommand::ReloadCore,
            });
        });
        rt.frame(1.0 / 60.0);
        click_key(&mut rt, "modal-confirm-confirm");
        assert!(matches!(rt.state.modal, ActiveModal::None));

        let cmds = drain_commands(&rx);
        assert!(
            cmds.iter()
                .any(|c| matches!(c, AppCommand::SaveNode(p) if p.protocol == "HYSTERIA2"))
        );
        assert!(
            cmds.iter()
                .any(|c| matches!(c, AppCommand::SaveNode(p) if p.protocol == "CHAIN"))
        );
        assert!(
            cmds.iter()
                .any(|c| matches!(c, AppCommand::ImportLinks { .. }))
        );
        assert!(
            cmds.iter()
                .any(|c| matches!(c, AppCommand::PreviewConfig { .. }))
        );
        assert!(
            cmds.iter()
                .any(|c| matches!(c, AppCommand::SavePolicyGroup(_)))
        );
        assert!(
            cmds.iter()
                .any(|c| matches!(c, AppCommand::SaveRoutingRule(_)))
        );
        assert!(
            cmds.iter()
                .any(|c| matches!(c, AppCommand::UpdateAllRuleSets))
        );
        assert!(
            cmds.iter()
                .any(|c| matches!(c, AppCommand::DismissUpdateVersion(v) if v == "0.3.1"))
        );
        assert!(
            cmds.iter()
                .any(|c| matches!(c, AppCommand::SetOutboundMode(m) if m == "GLOBAL"))
        );
        assert!(cmds.iter().any(|c| matches!(c, AppCommand::ReloadCore)));
    }

    #[test]
    fn wave5_shutdown_proxy_gate_version_and_silent_visibility_invariants() {
        // P0 #3 + P2: CORE detach and isolated --data-dir runs MUST NOT clear WinINet proxy.
        assert!(runtime::should_clear_proxy_on_shutdown(false, false));
        assert!(!runtime::should_clear_proxy_on_shutdown(true, false));
        assert!(!runtime::should_clear_proxy_on_shutdown(false, true));
        assert!(!runtime::should_clear_proxy_on_shutdown(true, true));

        // P1 #6: resolved_app_version falls back to CARGO_PKG_VERSION (or HACBOX_APP_VERSION)
        assert!(!resolved_app_version().is_empty());

        // P1 #8: silent launch initializes window_visible = false unless --show overrides it
        let silent_st = HacAppState::new(
            CommandBus::disconnected(),
            LaunchOptions::parse_args(["--start-minimized"]),
            "0.3.0.1".into(),
            String::new(),
        );
        assert!(!silent_st.window_visible);

        let mut show_override_st = HacAppState::new(
            CommandBus::disconnected(),
            LaunchOptions::parse_args(["--start-minimized", "--show"]),
            "0.3.0.1".into(),
            String::new(),
        );
        assert!(show_override_st.window_visible);

        // P2: dashboardStyle syncs from typed AppSettings on snapshot load
        let snap = StateSnapshot {
            snapshot_revision: Some(1),
            settings: hacbox_core_client::AppSettings {
                dashboard_style: "focus".into(),
                ..Default::default()
            },
            ..Default::default()
        };
        assert!(show_override_st.apply_snapshot(snap));
        assert_eq!(
            show_override_st.dashboard_style,
            crate::app_state::DashboardStyle::Focus
        );
        assert_eq!(show_override_st.settings.dashboard_style, "focus");
    }
}
