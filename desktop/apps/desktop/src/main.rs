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
use hacbox_platform::PlatformKind;
use hacbox_ui::{
    HacGlyph, HacTheme, PRISM_TITLEBAR_HEIGHT, PRISM_TOOLS_SPLIT_BREAKPOINT, PrimaryNavItem,
    PrismButtonSize, PrismButtonVariant, PrismSidebarSpec, PrismTitleBarSpec, ProxyHealthBadge,
    SidebarMode, SidebarStatusSnapshot, StatusTone, ToastTone, UiStrings, format_speed,
    prism_pill_button, prism_sidebar, prism_title_bar, prism_top_icon_button, prism_window_shell,
    status_badge, toast_banner,
};
use rune::{
    App, AppSpec, CloseResponse, ColorScheme, CpuFirst, Cx, El, PowerEvent, ScrollSpec, Titlebar,
    Tx, col, row,
};
use rune_kit::{ToastRegion, root};

use crate::app_state::{
    ActiveModal, ChainEditorDraft, ConfirmDialogState, HacAppState, ImportDraft, LaunchOptions,
    NavPage, NodeEditorDraft, OverridesDraft, PolicyGroupDraft,
};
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

fn responsive_gutter(stage_w: f32) -> f32 {
    if stage_w < 580.0 {
        16.0
    } else if stage_w >= 1160.0 {
        28.0
    } else {
        24.0
    }
}

fn view_sidebar(
    state: &HacAppState,
    theme: &HacTheme,
    s: &'static UiStrings,
    mode: SidebarMode,
) -> El {
    let is_running = state.is_running();
    let is_busy = matches!(
        state.status.state,
        CoreState::Starting | CoreState::Stopping
    );
    let headline = if is_running {
        state
            .active_profile()
            .map(|p| p.name.as_str())
            .filter(|n| !n.trim().is_empty())
            .unwrap_or(s.status_connected)
    } else if state.status.state == CoreState::Starting {
        s.status_connecting
    } else if state.status.state == CoreState::Stopping {
        s.status_disconnecting
    } else {
        s.status_disconnected
    };

    let intake_label = if state.settings.tun_enabled {
        "TUN"
    } else if state.platform == PlatformKind::Windows && state.settings.win_bridge_enabled {
        "WinBridge"
    } else if state.settings.system_proxy_enabled {
        s.system_proxy
    } else {
        s.off_label
    };
    let intake_tone = match proxy_health_badge(state) {
        ProxyHealthBadge::Failed => StatusTone::Danger,
        ProxyHealthBadge::ExternalTakeover
        | ProxyHealthBadge::Checking
        | ProxyHealthBadge::WaitingNetwork => StatusTone::Warning,
        ProxyHealthBadge::Ok => {
            if is_running {
                StatusTone::Accent
            } else {
                StatusTone::Neutral
            }
        }
    };

    let mode_label = match state
        .settings
        .outbound_mode
        .trim()
        .to_ascii_uppercase()
        .as_str()
    {
        "GLOBAL" => s.mode_global,
        "DIRECT" => s.mode_direct,
        _ => s.mode_rule,
    };

    let down_speed = format_speed(state.stats.downlink_rate.max(0) as u64);
    let up_speed = format_speed(state.stats.uplink_rate.max(0) as u64);

    let spec = PrismSidebarSpec {
        active: state.page.primary_nav(),
        mode,
        top_inset: if cfg!(target_os = "macos") {
            44.0
        } else {
            15.0
        },
        show_settings_shortcut: false,
        strings: s,
        status: SidebarStatusSnapshot {
            is_running,
            is_busy,
            headline,
            intake_label,
            mode_label,
            intake_tone,
            down_speed: &down_speed,
            up_speed: &up_speed,
            version_label: None,
        },
    };

    prism_sidebar(
        theme,
        &spec,
        |st: &mut HacAppState, item: PrimaryNavItem| st.navigate_primary(item),
        |st: &mut HacAppState| st.cycle_sidebar_mode(),
        |st: &mut HacAppState| st.dispatch(AppCommand::ToggleConnect),
    )
}

fn view_titlebar(
    state: &HacAppState,
    theme: &HacTheme,
    s: &'static UiStrings,
    cx: &Cx<HacAppState>,
    eff_mode: SidebarMode,
    stage_w: f32,
) -> El {
    let is_tool = state.page.is_tool_hub_member();
    let is_split_tools = stage_w >= PRISM_TOOLS_SPLIT_BREAKPOINT;
    let show_back = is_tool && !is_split_tools && state.tools_narrow_pushed;

    let title_str = if is_tool && !show_back {
        s.nav_tools
    } else if state.page == NavPage::PolicyGroups {
        s.nav_proxies
    } else {
        state.page.label(s)
    };

    let subtitle_owned = match state.page {
        NavPage::Proxies | NavPage::PolicyGroups if !state.profiles.is_empty() => {
            Some(s.nodes_count(state.profiles.len()))
        }
        NavPage::Profiles if !state.groups.is_empty() => Some(format!("{}", state.groups.len())),
        _ => None,
    };

    let mut actions: Vec<El> = Vec::new();
    if let Some(proxy_msg) = s.system_proxy_badge(proxy_health_badge(state)) {
        actions.push(status_badge(theme, proxy_msg, StatusTone::Warning));
    }
    if state.linux_tray_host_missing {
        actions.push(status_badge(
            theme,
            s.linux_tray_unavailable_hint,
            StatusTone::Info,
        ));
    }
    if state.page == NavPage::Dashboard {
        actions.push(prism_top_icon_button(
            theme,
            "titlebar-dashboard-style-btn",
            HacGlyph::Layout,
            s.dashboard_style_title,
            matches!(state.modal, ActiveModal::StylePicker),
            false,
            |st: &mut HacAppState| {
                st.modal = ActiveModal::StylePicker;
            },
        ));
        actions.push(prism_top_icon_button(
            theme,
            "titlebar-mode-guide-btn",
            HacGlyph::Help,
            s.usage_guide_title,
            matches!(state.modal, ActiveModal::ModeGuide),
            false,
            |st: &mut HacAppState| {
                st.modal = ActiveModal::ModeGuide;
                st.sync_modal_edits_from_active();
            },
        ));
        actions.push(prism_top_icon_button(
            theme,
            "titlebar-settings-btn",
            HacGlyph::Settings,
            s.nav_settings,
            false,
            false,
            |st: &mut HacAppState| st.navigate(NavPage::Settings),
        ));
    } else if state.page == NavPage::Proxies {
        let filter_gid = if state.proxy_group_filter > 0
            && state
                .groups
                .iter()
                .any(|g| g.id == state.proxy_group_filter)
        {
            state.proxy_group_filter
        } else {
            0
        };
        let active_group_id = if filter_gid > 0 {
            filter_gid
        } else if state.settings.selected_group_id > 0 {
            state.settings.selected_group_id
        } else {
            state.groups.first().map(|g| g.id).unwrap_or(0)
        };
        let visible_count = if filter_gid > 0 {
            state
                .profiles
                .iter()
                .filter(|p| p.group_id == filter_gid)
                .count()
        } else {
            state.profiles.len()
        };
        let is_testing = !state.testing_profile_ids.is_empty();

        actions.push(prism_top_icon_button(
            theme,
            "titlebar-proxies-import-uri",
            HacGlyph::Clipboard,
            s.import_dialog_title,
            false,
            false,
            move |st: &mut HacAppState| {
                st.open_import_dialog(ImportDraft {
                    group_id: filter_gid.max(0),
                    ..Default::default()
                });
            },
        ));
        actions.push(prism_top_icon_button(
            theme,
            "titlebar-proxies-import-qr",
            HacGlyph::QrCode,
            s.import_qr_code,
            false,
            false,
            move |st: &mut HacAppState, tx: &mut Tx| {
                st.read_qr_clipboard(tx, filter_gid.max(0));
            },
        ));
        actions.push(prism_top_icon_button(
            theme,
            "titlebar-proxies-add-node",
            HacGlyph::Add,
            s.add_node,
            false,
            false,
            move |st: &mut HacAppState| {
                st.open_node_editor(NodeEditorDraft {
                    group_id: active_group_id.max(0),
                    protocol: "VLESS".to_string(),
                    server_port: "443".to_string(),
                    ..Default::default()
                });
            },
        ));
        actions.push(prism_top_icon_button(
            theme,
            "titlebar-proxies-add-chain",
            HacGlyph::Link,
            s.chain_editor_title,
            false,
            false,
            move |st: &mut HacAppState| {
                st.open_chain_editor(ChainEditorDraft {
                    group_id: active_group_id.max(0),
                    ..Default::default()
                });
            },
        ));
        actions.push(prism_top_icon_button(
            theme,
            "titlebar-proxies-overrides",
            HacGlyph::Tune,
            s.overrides_editor_title,
            false,
            false,
            |st: &mut HacAppState| {
                let raw = st.settings.override_json.clone().unwrap_or_default();
                st.open_overrides_editor(OverridesDraft {
                    override_json: raw,
                    preview_output: None,
                    check_error: None,
                });
            },
        ));
        actions.push(prism_top_icon_button(
            theme,
            "titlebar-proxies-batch-export",
            HacGlyph::Export,
            s.export_all_nodes,
            false,
            visible_count == 0,
            move |st: &mut HacAppState| st.dispatch(AppCommand::BatchExportNodes(filter_gid)),
        ));
        actions.push(prism_top_icon_button(
            theme,
            "titlebar-proxies-dedup",
            HacGlyph::Deduplicate,
            s.deduplicate_nodes,
            false,
            visible_count < 2,
            move |st: &mut HacAppState| {
                st.open_confirm(ConfirmDialogState {
                    title: s.deduplicate_nodes.to_string(),
                    description: s.nodes_count(visible_count),
                    confirm_label: s.confirm.to_string(),
                    destructive: false,
                    on_confirm: AppCommand::DeduplicateNodes(filter_gid),
                });
            },
        ));
        actions.push(prism_top_icon_button(
            theme,
            "titlebar-proxies-delete-timed-out",
            HacGlyph::Delete,
            s.delete_timed_out_nodes,
            false,
            visible_count == 0,
            move |st: &mut HacAppState| {
                st.open_confirm(ConfirmDialogState {
                    title: s.delete_timed_out_nodes.to_string(),
                    description: s.delete_timed_out_nodes.to_string(),
                    confirm_label: s.delete.to_string(),
                    destructive: true,
                    on_confirm: AppCommand::DeleteTimedOut(filter_gid),
                });
            },
        ));
        if is_testing {
            actions.push(prism_pill_button(
                theme,
                "titlebar-proxies-cancel-tests",
                format!("{} ({})", s.cancel, state.testing_profile_ids.len()),
                Some(HacGlyph::Stop),
                PrismButtonVariant::Danger,
                PrismButtonSize::Sm,
                false,
                |st: &mut HacAppState| st.dispatch(AppCommand::CancelUrlTests),
            ));
        } else {
            actions.push(prism_pill_button(
                theme,
                "titlebar-proxies-test-all",
                s.test_all,
                Some(HacGlyph::Bolt),
                PrismButtonVariant::Primary,
                PrismButtonSize::Sm,
                visible_count == 0,
                move |st: &mut HacAppState| st.dispatch(AppCommand::TestAllNodes(filter_gid)),
            ));
        }
    } else if state.page == NavPage::PolicyGroups {
        actions.push(prism_top_icon_button(
            theme,
            "titlebar-pg-refresh",
            HacGlyph::Sync,
            s.refresh,
            false,
            false,
            |st: &mut HacAppState| st.dispatch(AppCommand::RefreshPolicyGroups),
        ));
        actions.push(prism_top_icon_button(
            theme,
            "titlebar-pg-add",
            HacGlyph::Add,
            s.create,
            false,
            false,
            |st: &mut HacAppState| {
                st.open_policy_group_editor(PolicyGroupDraft {
                    group_type: "selector".to_string(),
                    include_all_nodes: true,
                    ..Default::default()
                });
            },
        ));
    }

    let mut spec = PrismTitleBarSpec::new(title_str)
        .sidebar_hidden(eff_mode.is_hidden())
        .show_back(show_back)
        .show_window_controls(!cfg!(target_os = "macos"))
        .maximized(cx.is_maximized())
        .gutter_x(responsive_gutter(stage_w));
    if let Some(sub) = subtitle_owned.as_deref() {
        spec = spec.subtitle(sub);
    }

    prism_title_bar(
        theme,
        &spec,
        actions,
        Some(|st: &mut HacAppState| st.set_sidebar_mode(SidebarMode::Expanded)),
        Some(|st: &mut HacAppState| st.tools_narrow_pushed = false),
        Some(|st: &mut HacAppState, tx: &mut Tx| {
            flush_ui_side_effects(st, tx);
            if st.settings.close_to_tray && !st.linux_tray_host_missing {
                st.window_visible = false;
                st.dispatch(AppCommand::WindowVisibilityChanged(false));
            } else {
                st.dispatch(AppCommand::QuitApp);
            }
            tx.close_window();
        }),
    )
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

/// Root Rune view function rendering the Frameless 4+1 Prism Shell + Active Page + Modals + Toasts.
pub fn view_shell(state: &HacAppState, cx: &mut Cx<HacAppState>) -> El {
    let theme = state.theme(cx.system_dark());
    let s = state.strings();
    let vp_w = cx.window_width();
    let eff_mode = state.effective_sidebar_mode(vp_w);
    let stage_w = state.stage_width(vp_w);
    let gutter = responsive_gutter(stage_w);
    let mut layer = Vec::new();

    let page_el = pages::view_active_page(state, &theme, s, cx, &mut layer, stage_w);
    pages::tool_pages::view_active_modal(state, &theme, s, cx, &mut layer);
    view_toasts(state, &theme, &mut layer);

    let sidebar = view_sidebar(state, &theme, s, eff_mode);
    let titlebar = view_titlebar(state, &theme, s, cx, eff_mode, stage_w);

    let page_content = if state.page.is_tool_hub_member() {
        // Tools split workspace owns its own independent master + detail scroll regions.
        row()
            .w_full()
            .h_full()
            .min_h(0.0)
            .justify_center()
            .pl(gutter)
            .pr(gutter)
            .pt(6.0)
            .child(
                col()
                    .w_full()
                    .max_w(1600.0)
                    .h_full()
                    .min_h(0.0)
                    .child(page_el),
            )
    } else {
        col()
            .key("hacbox-page-scroll")
            .w_full()
            .h_full()
            .min_h(0.0)
            .scroll(ScrollSpec::default())
            .child(
                row()
                    .w_full()
                    .justify_center()
                    .pl(gutter)
                    .pr(gutter)
                    .pt(6.0)
                    .pb(28.0)
                    .child(col().w_full().max_w(1600.0).child(page_el)),
            )
    };

    let shell = prism_window_shell(&theme, sidebar, titlebar, page_content);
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
    let mut spec = AppSpec::new("HacBox", (1120.0, 740.0), HacAppState::default, view_shell);
    spec.min_size = Some((540.0, 560.0));

    let mut app = App::new(spec)
        .with_state(init_state)
        .cpu_first(CpuFirst::Only)
        .titlebar(
            Titlebar::new(PRISM_TITLEBAR_HEIGHT)
                .controls(false)
                .own_frame(true),
        )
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

        // Strictly 4-item Electron sidebar (no redundant bottom Settings row)
        assert!(
            rt.find(NavPage::Settings.key()).is_none(),
            "4-item Electron sidebar must not show bottom nav-settings"
        );
        // Click Dashboard TitleBar Settings button to navigate to Settings
        let (x, y) = rt
            .find("titlebar-settings-btn")
            .expect("Dashboard titlebar settings button should be laid out");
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
            .find("sidebar-quick-toggle")
            .expect("sidebar quick toggle button should be laid out");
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

        // (10) StylePicker (Image 2 2x2 wireframe modal)
        rt.update(|st, _| st.modal = ActiveModal::StylePicker);
        rt.frame(1.0 / 60.0);
        click_key(&mut rt, "modal-style-picker-focus");
        assert_eq!(rt.state.dashboard_style, DashboardStyle::Focus);
        assert!(matches!(rt.state.modal, ActiveModal::None));

        // (11) ModeGuide (Image 6 3-card intake guide + rerun onboarding + done)
        rt.update(|st, _| {
            st.modal = ActiveModal::ModeGuide;
            st.sync_modal_edits_from_active();
        });
        rt.frame(1.0 / 60.0);
        click_key(&mut rt, "mode-guide-rerun-onboarding");
        assert!(matches!(rt.state.modal, ActiveModal::Onboarding));
        rt.update(|st, _| st.modal = ActiveModal::ModeGuide);
        rt.frame(1.0 / 60.0);
        click_key(&mut rt, "modal-mode-guide-done");
        assert!(matches!(rt.state.modal, ActiveModal::None));

        // (12) Confirm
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
        assert!(cmds.iter().any(|c| matches!(
            c,
            AppCommand::SaveSettings { fields, .. } if fields.iter().any(|f| f == "dashboardStyle")
        )));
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

    fn build_qa_showcase_state() -> HacAppState {
        use hacbox_core_client::{
            ActiveConnection, AppBundleInfo, AppTrafficRankItem, CoreLogEntry,
            DomainTrafficRankItem, EgressIpInfo, OutboundGroupSnapshot, PolicyGroup, ProxyConfig,
            ProxyGroup, ProxyProfile, RoutingRule, TailscaleConfig, TailscalePeerStatus,
            TailscalePingResult, TailscaleStatusSnapshot, TrafficStatsResponse, TrafficTimeBucket,
        };
        use hacbox_updater::{DesktopReleaseInfo, DesktopUpdatePhase};

        let mut st = HacAppState::new(
            CommandBus::disconnected(),
            LaunchOptions::default(),
            "0.3.0".into(),
            "C:\\Users\\demo\\AppData\\Roaming\\HacBox".into(),
        );
        st.core_connected = true;
        st.settings.language = "ZH_CN".into();
        st.settings.outbound_mode = "RULE".into();
        st.settings.system_proxy_enabled = true;
        st.settings.tun_enabled = false;
        st.settings.mixed_port = 7890;
        st.settings.selected_group_id = 1;
        st.settings.selected_profile_id = 101;
        st.settings.policy_groups_enabled = Some(true);
        st.settings.sync_provider = "WEBDAV".into();
        st.settings.tailscale = Some(TailscaleConfig {
            enabled: true,
            hostname: Some("hacbox-win".into()),
            ..Default::default()
        });
        let now_ms = std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .map(|d| d.as_millis() as i64)
            .unwrap_or(1_700_005_058_000);
        st.status = CoreStatus {
            state: CoreState::Running,
            active_profile_id: 101,
            active_profile_name: "JP Tokyo IEPL 01".into(),
            connected_since_ms: now_ms.saturating_sub(5_058_000),
            system_proxy_active: true,
            mixed_port: 7890,
            core_version: "0.3.0".into(),
            sing_box_version: "1.14.6".into(),
            ..Default::default()
        };
        st.stats = hacbox_core_client::CoreStatsSnapshot {
            running: true,
            uplink_total: 420_000_000,
            downlink_total: 3_850_000_000,
            proxy_uplink_total: 310_000_000,
            proxy_downlink_total: 2_950_000_000,
            direct_uplink_total: 110_000_000,
            direct_downlink_total: 900_000_000,
            uplink_rate: 1_240_000,
            downlink_rate: 18_400_000,
            active_connections: 34,
            memory_bytes: 48 * 1024 * 1024,
            ..Default::default()
        };
        st.egress_ip = Some(EgressIpInfo {
            ip: "203.0.113.42".into(),
            country_code: "JP".into(),
            country: "Japan".into(),
            city: "Tokyo".into(),
            org: "Equinix Japan".into(),
            asn: "AS15169".into(),
            ip_type: "hosting".into(),
            quality: "good".into(),
            is_proxy_or_vpn: true,
            source: "ipapi.is".into(),
            ..Default::default()
        });
        for i in 0..48 {
            let wave = ((i as f64) * 0.35).sin() * 0.5 + 0.5;
            st.traffic_history.push(TrafficTick {
                up_bytes_per_sec: 420_000.0 + wave * 1_100_000.0,
                down_bytes_per_sec: 4_500_000.0 + wave * 16_000_000.0,
                ..Default::default()
            });
        }
        st.groups = vec![
            ProxyGroup {
                id: 1,
                name: "Prism Cloud Global".into(),
                group_type: "SUBSCRIPTION".into(),
                subscription_url: Some("https://sub.example.com/prism".into()),
                auto_update: true,
                auto_update_interval_hr: 24,
                upload_bytes: 85_000_000_000,
                download_bytes: 340_000_000_000,
                total_bytes: 1_000_000_000_000,
                expire_ms: 1_820_000_000_000,
                ..Default::default()
            },
            ProxyGroup {
                id: 2,
                name: "Self-Hosted Unlimited".into(),
                group_type: "SUBSCRIPTION".into(),
                subscription_url: Some("https://sub.example.com/self".into()),
                auto_update: false,
                total_bytes: 0,
                ..Default::default()
            },
        ];
        st.profiles = vec![
            ProxyProfile {
                id: 101,
                group_id: 1,
                name: "JP Tokyo IEPL 01".into(),
                protocol: "VLESS".into(),
                config: ProxyConfig {
                    protocol: "VLESS".into(),
                    server: "jp01.example.com".into(),
                    server_port: 443,
                    ..Default::default()
                },
                latency_ms: 42,
                ..Default::default()
            },
            ProxyProfile {
                id: 102,
                group_id: 1,
                name: "HK Victoria BGP 02".into(),
                protocol: "HYSTERIA2".into(),
                config: ProxyConfig {
                    protocol: "HYSTERIA2".into(),
                    server: "hk02.example.com".into(),
                    server_port: 8443,
                    ..Default::default()
                },
                latency_ms: 28,
                ..Default::default()
            },
            ProxyProfile {
                id: 103,
                group_id: 1,
                name: "SG Marina Bay 03".into(),
                protocol: "TROJAN".into(),
                config: ProxyConfig {
                    protocol: "TROJAN".into(),
                    server: "sg03.example.com".into(),
                    server_port: 443,
                    ..Default::default()
                },
                latency_ms: 68,
                ..Default::default()
            },
            ProxyProfile {
                id: 104,
                group_id: 1,
                name: "US San Jose 04".into(),
                protocol: "ANYTLS".into(),
                config: ProxyConfig {
                    protocol: "ANYTLS".into(),
                    server: "us04.example.com".into(),
                    server_port: 443,
                    ..Default::default()
                },
                latency_ms: 148,
                ..Default::default()
            },
            ProxyProfile {
                id: 105,
                group_id: 1,
                name: "GB London Direct 05".into(),
                protocol: "SHADOWSOCKS".into(),
                config: ProxyConfig {
                    protocol: "SHADOWSOCKS".into(),
                    server: "gb05.example.com".into(),
                    server_port: 8388,
                    ..Default::default()
                },
                latency_ms: 235,
                ..Default::default()
            },
            ProxyProfile {
                id: 106,
                group_id: 2,
                name: "TW Taipei Home 06".into(),
                protocol: "WIREGUARD".into(),
                config: ProxyConfig {
                    protocol: "WIREGUARD".into(),
                    server: "tw06.example.com".into(),
                    server_port: 51820,
                    ..Default::default()
                },
                latency_ms: 54,
                ..Default::default()
            },
        ];
        st.policy_groups = vec![PolicyGroup {
            id: 1,
            tag: "Proxy".into(),
            group_type: "selector".into(),
            include_all_nodes: true,
            ..Default::default()
        }];
        st.runtime_groups = vec![OutboundGroupSnapshot {
            tag: "Proxy".into(),
            group_type: "selector".into(),
            selected: "JP Tokyo IEPL 01".into(),
            resolved: "JP Tokyo IEPL 01".into(),
            delay_ms: 42,
            selectable: true,
            all: vec![
                "JP Tokyo IEPL 01".into(),
                "HK Victoria BGP 02".into(),
                "SG Marina Bay 03".into(),
                "US San Jose 04".into(),
            ],
            ..Default::default()
        }];
        st.rules = vec![
            RoutingRule {
                id: 1,
                name: "Private & LAN Direct".into(),
                enabled: true,
                outbound: "DIRECT".into(),
                ip_cidrs: "10.0.0.0/8,192.168.0.0/16".into(),
                ..Default::default()
            },
            RoutingRule {
                id: 2,
                name: "OpenAI & Claude".into(),
                enabled: true,
                outbound: "PROXY".into(),
                rule_sets: "geosite-openai,geosite-anthropic".into(),
                ..Default::default()
            },
        ];
        st.app_bundles = vec![
            AppBundleInfo {
                id: "chrome".into(),
                name: "Google Chrome".into(),
                category: "browser".into(),
                installed: true,
                enabled: true,
                process_hints: vec!["chrome.exe".into()],
                ..Default::default()
            },
            AppBundleInfo {
                id: "vscode".into(),
                name: "VS Code".into(),
                category: "dev".into(),
                installed: true,
                enabled: true,
                process_hints: vec!["Code.exe".into()],
                ..Default::default()
            },
            AppBundleInfo {
                id: "git".into(),
                name: "Git CLI".into(),
                category: "cli".into(),
                installed: true,
                enabled: false,
                supports_sync: true,
                sync_active: true,
                process_hints: vec!["git.exe".into()],
                ..Default::default()
            },
            AppBundleInfo {
                id: "telegram".into(),
                name: "Telegram".into(),
                category: "chat".into(),
                installed: true,
                enabled: true,
                process_hints: vec!["Telegram.exe".into()],
                ..Default::default()
            },
        ];
        st.traffic_stats = TrafficStatsResponse {
            range: "day".into(),
            total_bytes: 4_270_000_000,
            proxy_up: 310_000_000,
            proxy_down: 2_950_000_000,
            direct_up: 110_000_000,
            direct_down: 900_000_000,
            buckets: vec![
                TrafficTimeBucket {
                    key: "00".into(),
                    label: "00:00".into(),
                    proxy_bytes: 540_000_000,
                    direct_bytes: 180_000_000,
                    total_bytes: 720_000_000,
                },
                TrafficTimeBucket {
                    key: "06".into(),
                    label: "06:00".into(),
                    proxy_bytes: 820_000_000,
                    direct_bytes: 290_000_000,
                    total_bytes: 1_110_000_000,
                },
                TrafficTimeBucket {
                    key: "12".into(),
                    label: "12:00".into(),
                    proxy_bytes: 1_100_000_000,
                    direct_bytes: 340_000_000,
                    total_bytes: 1_440_000_000,
                },
                TrafficTimeBucket {
                    key: "18".into(),
                    label: "18:00".into(),
                    proxy_bytes: 800_000_000,
                    direct_bytes: 200_000_000,
                    total_bytes: 1_000_000_000,
                },
            ],
            apps: vec![AppTrafficRankItem {
                app_id: "chrome.exe".into(),
                label: "Google Chrome".into(),
                proxy_up: 120_000_000,
                proxy_down: 1_650_000_000,
                total_bytes: 1_770_000_000,
                ..Default::default()
            }],
            domains: Some(vec![DomainTrafficRankItem {
                domain: "github.com".into(),
                proxy_up: 45_000_000,
                proxy_down: 680_000_000,
                direct_up: 0,
                direct_down: 0,
                total_bytes: 725_000_000,
            }]),
            nodes: None,
        };
        st.connections = vec![
            ActiveConnection {
                id: "c1".into(),
                network: "tcp".into(),
                domain: "api.github.com".into(),
                destination: "140.82.114.6:443".into(),
                outbound: "JP Tokyo IEPL 01".into(),
                rule: "geosite-github".into(),
                process_name: "Code.exe".into(),
                upload: 245_000,
                download: 3_480_000,
                ..Default::default()
            },
            ActiveConnection {
                id: "c2".into(),
                network: "udp".into(),
                domain: "dns.alidns.com".into(),
                destination: "223.5.5.5:443".into(),
                outbound: "DIRECT".into(),
                rule: "geosite-cn".into(),
                process_name: "chrome.exe".into(),
                upload: 12_400,
                download: 38_200,
                ..Default::default()
            },
        ];
        st.logs.replace_all(vec![
            CoreLogEntry {
                id: 1,
                timestamp_ms: 1_700_000_001_000,
                level: 4,
                message: "inbound/mixed[mixed-in]: tcp connection accepted 127.0.0.1:7890".into(),
            },
            CoreLogEntry {
                id: 2,
                timestamp_ms: 1_700_000_002_000,
                level: 3,
                message: "dns: fallback query timed out, retrying via direct-dns".into(),
            },
        ]);
        st.tailscale_status = TailscaleStatusSnapshot {
            running: true,
            endpoint_active: true,
            backend_state: "Running".into(),
            network_name: Some("hacbox.ts.net".into()),
            magic_dns_suffix: Some("tail9012.ts.net".into()),
            self_peer: Some(TailscalePeerStatus {
                stable_id: "self".into(),
                host_name: "hacbox-win".into(),
                tailscale_ips: vec!["100.64.0.1".into()],
                online: true,
                ..Default::default()
            }),
            peers: vec![TailscalePeerStatus {
                stable_id: "p1".into(),
                host_name: "tokyo-relay".into(),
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
                latency_ms: 14.6,
                is_direct: true,
                ..Default::default()
            },
        );
        st.update_state.has_update = true;
        st.update_state.phase = DesktopUpdatePhase::Idle;
        st.update_state.release = Some(DesktopReleaseInfo {
            latest_tag: "v0.3.1".into(),
            latest_version: "0.3.1".into(),
            sing_box_version: "1.14.6".into(),
            published_at: "2026-12-20T00:00:00Z".into(),
            release_notes: "- Pure-Rust Rune Prism UI 1:1 visual parity\n- 13.7x lower RAM".into(),
            html_url: "https://github.com/hacrubin/HacBox/releases/tag/v0.3.1".into(),
            ..Default::default()
        });
        st.sync_tool_edits_from_settings(true);
        st
    }

    fn capture_shell_png(
        state: HacAppState,
        is_dark: bool,
        size: (f32, f32),
        out_path: Option<&std::path::Path>,
    ) -> Vec<u8> {
        let mut rt = Runtime::new(state, view_shell, size, Env::new(is_dark, 1.0));
        rt.frame(0.0);
        if out_path.is_some() {
            // Allow background Windows CJK font fallback (Microsoft YaHei) to settle for QA PNGs.
            std::thread::sleep(std::time::Duration::from_millis(60));
        }
        rt.frame(0.05);
        // Capture `kit-root` (from `rune_kit::root(shell, layer)`) so overlays (modals, toasts,
        // popovers) are included alongside the Prism shell!
        let pixels = rt.capture_subtree_pixels("kit-root").expect(
            "CpuFirst::Only capture_subtree_pixels(\"kit-root\") MUST succeed without NeedsGpu",
        );
        let png = pixels.to_png().expect("PNG encode must succeed");
        assert!(
            png.len() > 1024 && &png[..8] == b"\x89PNG\r\n\x1a\n",
            "captured PNG must have valid header and payload"
        );
        if let Some(path) = out_path {
            if let Some(parent) = path.parent() {
                std::fs::create_dir_all(parent).expect("create screenshot output dir");
            }
            std::fs::write(path, &png).expect("write QA screenshot PNG");
        }
        png
    }

    #[test]
    fn headless_prism_cpu_png_screenshot_gate() {
        use crate::app_state::DashboardStyle;

        #[derive(Clone, Copy)]
        enum ModalShot {
            None,
            StylePicker,
            ModeGuide,
            ImportDialog,
        }

        let dump_dir = std::env::var_os("HACBOX_DUMP_SHOTS_DIR").map(std::path::PathBuf::from);
        let size = (1280.0, 800.0);

        // Always verify core representative pages + Light/Dark modals as an automated CpuFirst::Only gate.
        let mut shots: Vec<(&str, bool, NavPage, Option<DashboardStyle>, ModalShot)> = vec![
            (
                "dashboard-landmark-light.png",
                false,
                NavPage::Dashboard,
                Some(DashboardStyle::Landmark),
                ModalShot::None,
            ),
            (
                "dashboard-landmark-dark.png",
                true,
                NavPage::Dashboard,
                Some(DashboardStyle::Landmark),
                ModalShot::None,
            ),
            (
                "modal-style-picker-light.png",
                false,
                NavPage::Dashboard,
                Some(DashboardStyle::Landmark),
                ModalShot::StylePicker,
            ),
            (
                "modal-mode-guide-light.png",
                false,
                NavPage::Dashboard,
                Some(DashboardStyle::Landmark),
                ModalShot::ModeGuide,
            ),
            (
                "modal-mode-guide-dark.png",
                true,
                NavPage::Dashboard,
                Some(DashboardStyle::Landmark),
                ModalShot::ModeGuide,
            ),
            (
                "modal-import-light.png",
                false,
                NavPage::Proxies,
                None,
                ModalShot::ImportDialog,
            ),
            (
                "proxies-dark.png",
                true,
                NavPage::Proxies,
                None,
                ModalShot::None,
            ),
            (
                "tools-traffic-dark.png",
                true,
                NavPage::TrafficStats,
                None,
                ModalShot::None,
            ),
            (
                "settings-light.png",
                false,
                NavPage::Settings,
                None,
                ModalShot::None,
            ),
            (
                "settings-dark.png",
                true,
                NavPage::Settings,
                None,
                ModalShot::None,
            ),
        ];

        // When HACBOX_DUMP_SHOTS_DIR is set (visual QA), render ALL 4 Dashboard styles in Light & Dark + full suite!
        if dump_dir.is_some() {
            shots.extend([
                (
                    "dashboard-classic-light.png",
                    false,
                    NavPage::Dashboard,
                    Some(DashboardStyle::Classic),
                    ModalShot::None,
                ),
                (
                    "dashboard-focus-light.png",
                    false,
                    NavPage::Dashboard,
                    Some(DashboardStyle::Focus),
                    ModalShot::None,
                ),
                (
                    "dashboard-compact-light.png",
                    false,
                    NavPage::Dashboard,
                    Some(DashboardStyle::Compact),
                    ModalShot::None,
                ),
                (
                    "dashboard-classic-dark.png",
                    true,
                    NavPage::Dashboard,
                    Some(DashboardStyle::Classic),
                    ModalShot::None,
                ),
                (
                    "dashboard-focus-dark.png",
                    true,
                    NavPage::Dashboard,
                    Some(DashboardStyle::Focus),
                    ModalShot::None,
                ),
                (
                    "dashboard-compact-dark.png",
                    true,
                    NavPage::Dashboard,
                    Some(DashboardStyle::Compact),
                    ModalShot::None,
                ),
                (
                    "proxies-light.png",
                    false,
                    NavPage::Proxies,
                    None,
                    ModalShot::None,
                ),
                (
                    "policy-groups-dark.png",
                    true,
                    NavPage::PolicyGroups,
                    None,
                    ModalShot::None,
                ),
                (
                    "profiles-light.png",
                    false,
                    NavPage::Profiles,
                    None,
                    ModalShot::None,
                ),
                (
                    "profiles-dark.png",
                    true,
                    NavPage::Profiles,
                    None,
                    ModalShot::None,
                ),
                (
                    "tools-traffic-light.png",
                    false,
                    NavPage::TrafficStats,
                    None,
                    ModalShot::None,
                ),
                (
                    "tools-routing-dark.png",
                    true,
                    NavPage::Routing,
                    None,
                    ModalShot::None,
                ),
                (
                    "tools-app-proxy-dark.png",
                    true,
                    NavPage::AppProxy,
                    None,
                    ModalShot::None,
                ),
                (
                    "tools-connections-dark.png",
                    true,
                    NavPage::Connections,
                    None,
                    ModalShot::None,
                ),
                (
                    "tools-logs-dark.png",
                    true,
                    NavPage::Logs,
                    None,
                    ModalShot::None,
                ),
                (
                    "tools-tailscale-dark.png",
                    true,
                    NavPage::Tailscale,
                    None,
                    ModalShot::None,
                ),
                (
                    "tools-cloud-sync-dark.png",
                    true,
                    NavPage::CloudSync,
                    None,
                    ModalShot::None,
                ),
                (
                    "tools-updates-dark.png",
                    true,
                    NavPage::Updates,
                    None,
                    ModalShot::None,
                ),
            ]);
        }

        let mut dash_light_png: Option<Vec<u8>> = None;
        let mut dash_dark_png: Option<Vec<u8>> = None;
        let mut style_picker_light_png: Option<Vec<u8>> = None;
        let mut mode_guide_light_png: Option<Vec<u8>> = None;
        let mut modal_dark_png: Option<Vec<u8>> = None;

        for (file, is_dark, page, dash_style, modal_shot) in shots {
            let mut st = build_qa_showcase_state();
            st.settings.theme_mode = if is_dark {
                "DARK".into()
            } else {
                "LIGHT".into()
            };
            st.navigate(page);
            if let Some(style) = dash_style {
                st.dashboard_style = style;
                st.settings.dashboard_style = style.as_code().to_string();
            }
            match modal_shot {
                ModalShot::None => {}
                ModalShot::StylePicker => {
                    st.modal = ActiveModal::StylePicker;
                }
                ModalShot::ModeGuide => {
                    st.modal = ActiveModal::ModeGuide;
                    st.sync_modal_edits_from_active();
                }
                ModalShot::ImportDialog => {
                    st.open_import_dialog(ImportDraft {
                        group_id: 1,
                        ..Default::default()
                    });
                }
            }
            let out = dump_dir.as_ref().map(|d| d.join(file));
            let png = capture_shell_png(st, is_dark, size, out.as_deref());
            match file {
                "dashboard-landmark-light.png" => dash_light_png = Some(png),
                "dashboard-landmark-dark.png" => dash_dark_png = Some(png),
                "modal-style-picker-light.png" => style_picker_light_png = Some(png),
                "modal-mode-guide-light.png" => mode_guide_light_png = Some(png),
                "modal-mode-guide-dark.png" => modal_dark_png = Some(png),
                _ => {}
            }
        }

        // Regression guard: modal overlays MUST visibly render in `kit-root` captures!
        let base_light = dash_light_png.expect("dashboard-landmark-light.png captured");
        assert_ne!(
            base_light,
            style_picker_light_png.expect("modal-style-picker-light.png captured"),
            "modal-style-picker-light.png must visibly differ from dashboard-landmark-light.png"
        );
        assert_ne!(
            base_light,
            mode_guide_light_png.expect("modal-mode-guide-light.png captured"),
            "modal-mode-guide-light.png must visibly differ from dashboard-landmark-light.png"
        );
        let base_dark = dash_dark_png.expect("dashboard-landmark-dark.png captured");
        let with_modal = modal_dark_png.expect("modal-mode-guide-dark.png captured");
        assert_ne!(
            base_dark, with_modal,
            "modal-mode-guide-dark.png must visibly differ from dashboard-landmark-dark.png"
        );
    }
}
