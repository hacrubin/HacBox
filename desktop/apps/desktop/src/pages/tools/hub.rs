//! Electron 1:1 `ToolsPage` adaptive master-detail workspace ("灵动布局"):
//! - Wide (`stage_width >= 820pt`): fixed `286/310pt` left Master Rail (3 clean `PrismGroupedCard`
//!   groups with ZERO invented section header labels) + right live embedded Detail Stage.
//! - Narrow (`stage_width < 820pt`): centered `max_w: 576pt` Master Hub when `tools_narrow_pushed`
//!   is false, or full-width Detail Stage pushed with outer TitleBar `←` Back (and zero duplicate
//!   inner headers) when `tools_narrow_pushed` is true.

use hacbox_core_client::{CoreState, WinBridgeState, resolve_win_bridge_runtime_state};
use hacbox_ui::{
    HacGlyph, HacTheme, PRISM_TOOLS_SPLIT_BREAKPOINT, PrismSettingRowSpec, ResolvedLocale,
    UiStrings, hairline_divider_inset, prism_grouped_card, prism_setting_row,
    prism_split_workspace, prism_top_scroll_fade_for,
};
use rune::{Cx, El, ScrollSpec, col, el};

use crate::app_state::{HacAppState, NavPage, UpdateTab};
use crate::pages::core_pages;
use crate::pages::tool_pages::{
    view_cloud_sync, view_connections, view_logs, view_settings, view_singbox_dashboard,
    view_tailscale, view_traffic_stats, view_updates,
};

/// Returns `true` when the active Tools detail view should render its own embedded `17pt`
/// pure-typography header (split mode `>= 820pt`). When narrow-pushed (`< 820pt`), the outer
/// TitleBar renders `←` + page title so subpages suppress duplicate inner titles.
pub fn show_embedded_detail_header(state: &HacAppState, stage_width: f32) -> bool {
    if state.is_standalone_subpage() {
        return false;
    }
    stage_width >= PRISM_TOOLS_SPLIT_BREAKPOINT
}

fn format_tailscale_summary(state: &HacAppState, s: &'static UiStrings) -> &'static str {
    let ts_enabled = state
        .settings
        .tailscale
        .as_ref()
        .is_some_and(|cfg| cfg.enabled);
    if !ts_enabled {
        return s.tailscale_off;
    }
    if state.status.state != CoreState::Running {
        return s.tailscale_idle;
    }
    let st = &state.tailscale_status;
    if !st.endpoint_active {
        return match s.locale {
            ResolvedLocale::En => "Not loaded",
            ResolvedLocale::ZhTw => "設定未載入",
            ResolvedLocale::ZhCn => "配置未加载",
        };
    }
    if st.error.as_deref().is_some_and(|e| !e.trim().is_empty()) {
        return s.tailscale_failed;
    }
    let bs = st.backend_state.trim().to_ascii_lowercase();
    if bs == "running" {
        s.tailscale_connected
    } else if bs.contains("needslogin") || st.auth_url.as_deref().is_some_and(|u| !u.is_empty()) {
        s.tailscale_needs_login
    } else if bs.contains("needsmachineauth") || bs.contains("approval") {
        s.tailscale_needs_approval
    } else {
        s.tailscale_connecting
    }
}

fn format_winbridge_summary(state: &HacAppState, s: &'static UiStrings) -> String {
    let count = state
        .settings
        .win_bridge_entries
        .iter()
        .filter(|e| e.enabled)
        .count()
        + state.settings.win_bridge_bundles.len();
    if !state.settings.win_bridge_enabled {
        return if count > 0 {
            match s.locale {
                ResolvedLocale::En => format!("{count} selected"),
                ResolvedLocale::ZhTw => format!("已選 {count} 個"),
                ResolvedLocale::ZhCn => format!("已选 {count} 个"),
            }
        } else {
            s.off_label.to_string()
        };
    }
    match resolve_win_bridge_runtime_state(Some(&state.status), Some(&state.settings)) {
        WinBridgeState::WaitingNetwork => s.win_bridge_waiting_tag.to_string(),
        WinBridgeState::Recovering => s.win_bridge_recovering_tag.to_string(),
        WinBridgeState::Failed => s.win_bridge_failed_tag.to_string(),
        WinBridgeState::Standby => s.win_bridge_standby_tag.to_string(),
        WinBridgeState::Active | WinBridgeState::Off => match s.locale {
            ResolvedLocale::En => format!("Proxy {count}"),
            ResolvedLocale::ZhTw => format!("代理 {count}"),
            ResolvedLocale::ZhCn => format!("代理 {count}"),
        },
    }
}

fn format_tun_per_app_summary(state: &HacAppState, s: &'static UiStrings) -> String {
    if !state.settings.per_app_enabled {
        return s.off_label.to_string();
    }
    let count = state
        .active_tun_entries()
        .iter()
        .filter(|e| e.enabled)
        .count()
        + state.active_tun_bundles().len();
    if state.settings.per_app_bypass_mode {
        match s.locale {
            ResolvedLocale::En => format!("Bypass {count}"),
            ResolvedLocale::ZhTw => format!("繞過 {count}"),
            ResolvedLocale::ZhCn => format!("绕过 {count}"),
        }
    } else {
        match s.locale {
            ResolvedLocale::En => format!("Proxy {count}"),
            ResolvedLocale::ZhTw => format!("僅代理 {count}"),
            ResolvedLocale::ZhCn => format!("仅代理 {count}"),
        }
    }
}

fn format_singbox_dash_summary(state: &HacAppState, s: &'static UiStrings) -> &'static str {
    if state.status.state != CoreState::Running {
        return match s.locale {
            ResolvedLocale::En => "Stopped",
            ResolvedLocale::ZhTw => "未啟動",
            ResolvedLocale::ZhCn => "未启动",
        };
    }
    let configured_port = state.settings.external_controller.native.port;
    let active_port = state.status.active_native_port.unwrap_or(0);
    if state.status.native_dashboard_ready == Some(true)
        && active_port >= 1024
        && (configured_port == 0 || active_port == configured_port)
    {
        s.sb_dash_connected_tag
    } else {
        s.sb_dash_degraded_tag
    }
}

#[allow(clippy::too_many_arguments)]
fn tool_rail_row(
    theme: &HacTheme,
    key: &'static str,
    glyph: HacGlyph,
    title: &'static str,
    value: Option<&str>,
    value_live: Option<&rune::LiveText>,
    selected: bool,
    is_split: bool,
    target: NavPage,
) -> El {
    let mut spec = PrismSettingRowSpec::new(key, title)
        .glyph(glyph)
        .selected(selected)
        .inset(is_split)
        .show_chevron(!is_split);
    if let Some(live) = value_live {
        spec = spec.value_live(live);
        if let Some(v) = value.filter(|s| !s.trim().is_empty()) {
            spec = spec.value_text(v);
        }
    } else if let Some(v) = value.filter(|s| !s.trim().is_empty()) {
        spec = spec.value_text(v);
    }
    prism_setting_row(theme, &spec, None, move |st: &mut HacAppState| {
        st.standalone_subpage = false;
        st.settings_standalone = false;
        st.navigate(target);
        st.tools_narrow_pushed = true;
    })
}

fn build_grouped_with_stable_dividers(
    theme: &HacTheme,
    group_key: &'static str,
    is_split: bool,
    rows: Vec<(bool, El)>,
) -> El {
    let len = rows.len();
    let mut children = Vec::with_capacity(len.saturating_mul(2));
    for (idx, (_, row_el)) in rows.into_iter().enumerate() {
        children.push(row_el);
        if idx + 1 < len {
            children.push(el().key(format!("{group_key}-div-{idx}")).w_full().child(
                hairline_divider_inset(
                    theme,
                    if is_split { 46.0 } else { 52.0 },
                    if is_split { 12.0 } else { 0.0 },
                ),
            ));
        }
    }
    prism_grouped_card(theme, is_split, children)
}

fn build_master_rail(
    state: &HacAppState,
    theme: &HacTheme,
    s: &'static UiStrings,
    is_split: bool,
    is_gpu: bool,
) -> El {
    let active = if state.page.is_tool_hub_member() {
        state.page
    } else {
        state.last_tool_page
    };

    // Group 1: Traffic, Connections, Logs (+ conditional sing-box Dashboard when enabled)
    let conn_val = state.live_stats.active_connections.get();
    let logs_val = state.live_stats.log_count.get();

    let mut group1: Vec<(bool, El)> = vec![
        (
            active == NavPage::TrafficStats,
            tool_rail_row(
                theme,
                "tools-rail-traffic",
                HacGlyph::BarChart,
                s.nav_traffic,
                None,
                None,
                active == NavPage::TrafficStats,
                is_split,
                NavPage::TrafficStats,
            ),
        ),
        (
            active == NavPage::Connections,
            tool_rail_row(
                theme,
                "tools-rail-connections",
                HacGlyph::Connections,
                s.nav_connections,
                Some(conn_val.as_ref()),
                Some(&state.live_stats.active_connections),
                active == NavPage::Connections,
                is_split,
                NavPage::Connections,
            ),
        ),
        (
            active == NavPage::Logs,
            tool_rail_row(
                theme,
                "tools-rail-logs",
                HacGlyph::Logs,
                s.nav_logs,
                Some(logs_val.as_ref()),
                Some(&state.live_stats.log_count),
                active == NavPage::Logs,
                is_split,
                NavPage::Logs,
            ),
        ),
    ];

    let native_dash_enabled = state.settings.external_controller.native.enabled
        && state.settings.external_controller.native.dashboard;
    if native_dash_enabled {
        let sb_val = format_singbox_dash_summary(state, s);
        group1.push((
            active == NavPage::SingBoxDashboard,
            tool_rail_row(
                theme,
                "tools-rail-sb-dash",
                HacGlyph::Monitor,
                s.nav_singbox_dashboard,
                Some(sb_val),
                None,
                active == NavPage::SingBoxDashboard,
                is_split,
                NavPage::SingBoxDashboard,
            ),
        ));
    }

    // Group 2: Network & Proxy — Routing, Transparent Proxy, TUN Per-App, Tailscale
    // Count enabled rules strictly for the active routing profile (matches `routing.rs`).
    let active_rp_raw = state
        .settings
        .active_routing_profile_id
        .as_deref()
        .map(str::trim)
        .filter(|id| !id.is_empty())
        .unwrap_or("default");
    let active_rp_id = if state.routing_profiles.is_empty() {
        active_rp_raw
    } else {
        state
            .routing_profiles
            .iter()
            .find(|p| {
                let id = p.id.trim();
                id == active_rp_raw
                    || (id.eq_ignore_ascii_case("default")
                        && active_rp_raw.eq_ignore_ascii_case("default"))
            })
            .map(|p| p.id.trim())
            .or_else(|| state.routing_profiles.first().map(|p| p.id.trim()))
            .unwrap_or("default")
    };
    let enabled_rules = state
        .rules
        .iter()
        .filter(|r| {
            if !r.enabled {
                return false;
            }
            if state.routing_profiles.is_empty() {
                return true;
            }
            match r.profile_id.as_deref().map(str::trim) {
                None | Some("") => active_rp_id.eq_ignore_ascii_case("default"),
                Some(pid) => {
                    pid == active_rp_id
                        || (pid.eq_ignore_ascii_case("default")
                            && active_rp_id.eq_ignore_ascii_case("default"))
                }
            }
        })
        .count()
        .to_string();
    let ts_val = format_tailscale_summary(state, s);
    let tun_val = format_tun_per_app_summary(state, s);

    let mut group2: Vec<(bool, El)> = vec![(
        active == NavPage::Routing,
        tool_rail_row(
            theme,
            "tools-rail-routing",
            HacGlyph::Route,
            s.nav_routing,
            Some(enabled_rules.as_str()),
            None,
            active == NavPage::Routing,
            is_split,
            NavPage::Routing,
        ),
    )];

    if state.bridge_supported() {
        let wb_val = format_winbridge_summary(state, s);
        group2.push((
            active == NavPage::WinBridge,
            tool_rail_row(
                theme,
                "tools-rail-win-bridge",
                HacGlyph::Apps,
                s.nav_win_bridge,
                Some(wb_val.as_str()),
                None,
                active == NavPage::WinBridge,
                is_split,
                NavPage::WinBridge,
            ),
        ));
    }

    if state.tun_supported() {
        group2.push((
            active == NavPage::AppProxy,
            tool_rail_row(
                theme,
                "tools-rail-app-proxy",
                HacGlyph::Bolt,
                s.tun_app_proxy_title,
                Some(tun_val.as_str()),
                None,
                active == NavPage::AppProxy,
                is_split,
                NavPage::AppProxy,
            ),
        ));
    }

    group2.push((
        active == NavPage::Tailscale,
        tool_rail_row(
            theme,
            "tools-rail-tailscale",
            HacGlyph::Tailscale,
            s.nav_tailscale,
            Some(ts_val),
            None,
            active == NavPage::Tailscale,
            is_split,
            NavPage::Tailscale,
        ),
    ));

    // Group 3: System & Sync — Cloud Sync, Settings, App & Core Updates
    let sync_val = if !state.settings.webdav_url.trim().is_empty() {
        "WebDAV"
    } else {
        s.off_label
    };
    let upd_val = if state.update_state.has_update {
        state
            .update_state
            .release
            .as_ref()
            .map(|r| format!("NEW v{}", r.latest_version))
            .unwrap_or_else(|| "NEW".to_string())
    } else {
        format!("v{}", state.app_version)
    };
    let upd_selected = active == NavPage::Updates;

    let upd_spec = PrismSettingRowSpec::new("tools-rail-updates", s.updates_title)
        .glyph(HacGlyph::Update)
        .value_text(&upd_val)
        .selected(upd_selected)
        .inset(is_split)
        .show_chevron(!is_split);
    let upd_row = prism_setting_row(theme, &upd_spec, None, |st: &mut HacAppState| {
        st.open_updates_tab(UpdateTab::App);
    });

    let group3: Vec<(bool, El)> = vec![
        (
            active == NavPage::CloudSync,
            tool_rail_row(
                theme,
                "tools-rail-cloud-sync",
                HacGlyph::Cloud,
                s.nav_cloud_sync,
                Some(sync_val),
                None,
                active == NavPage::CloudSync,
                is_split,
                NavPage::CloudSync,
            ),
        ),
        (
            active == NavPage::Settings,
            tool_rail_row(
                theme,
                "tools-rail-settings",
                HacGlyph::Settings,
                s.nav_settings,
                None,
                None,
                active == NavPage::Settings,
                is_split,
                NavPage::Settings,
            ),
        ),
        (upd_selected, upd_row),
    ];

    col()
        .key("tools-master-rail")
        .w_full()
        .h_full()
        .min_h(0.0)
        .pb(24.0)
        .gap(16.0)
        .scroll(ScrollSpec::default())
        .scroll_fade(prism_top_scroll_fade_for(is_gpu))
        .child(build_grouped_with_stable_dividers(
            theme, "tools-g1", is_split, group1,
        ))
        .child(build_grouped_with_stable_dividers(
            theme, "tools-g2", is_split, group2,
        ))
        .child(build_grouped_with_stable_dividers(
            theme, "tools-g3", is_split, group3,
        ))
}

/// Renders a tool-hub detail page standalone full-stage (pushed from Dashboard / outside Tools,
/// with NO Tools Master Rail — 1:1 Electron `App.tsx` `subPage`).
pub fn view_standalone_tool_page(
    state: &HacAppState,
    theme: &HacTheme,
    s: &'static UiStrings,
    cx: &mut Cx<HacAppState>,
    layer: &mut Vec<El>,
) -> El {
    render_tool_detail(state.page, state, theme, s, cx, layer)
}

fn render_tool_detail(
    page: NavPage,
    state: &HacAppState,
    theme: &HacTheme,
    s: &'static UiStrings,
    cx: &mut Cx<HacAppState>,
    layer: &mut Vec<El>,
) -> El {
    let inner = match page {
        NavPage::Routing => core_pages::view_routing(state, theme, s, cx, layer),
        NavPage::WinBridge | NavPage::AppProxy => {
            core_pages::view_app_proxy(state, theme, s, cx, layer)
        }
        NavPage::TrafficStats => view_traffic_stats(state, theme, s, cx, layer),
        NavPage::Connections => view_connections(state, theme, s, cx, layer),
        NavPage::Logs => view_logs(state, theme, s, cx, layer),
        NavPage::SingBoxDashboard => view_singbox_dashboard(state, theme, s, cx, layer),
        NavPage::Tailscale => view_tailscale(state, theme, s, cx, layer),
        NavPage::CloudSync => view_cloud_sync(state, theme, s, cx, layer),
        NavPage::Settings => view_settings(state, theme, s, cx, layer),
        NavPage::Updates => view_updates(state, theme, s, cx, layer),
        _ => view_connections(state, theme, s, cx, layer),
    };

    col()
        .key("tools-detail-stage")
        .w_full()
        .h_full()
        .min_h(0.0)
        .child(inner)
}

/// Renders the adaptive Electron `ToolsPage` ("灵动布局"):
/// `PrismSplitWorkspace` on wide viewports (`>= 820pt`), or centered Master Hub + push-in
/// Detail Stage on compact viewports (`< 820pt`).
pub fn view_tools_workspace(
    state: &HacAppState,
    theme: &HacTheme,
    s: &'static UiStrings,
    cx: &mut Cx<HacAppState>,
    layer: &mut Vec<El>,
    stage_width: f32,
) -> El {
    let active = if state.page.is_tool_hub_member() {
        state.page
    } else {
        state.last_tool_page
    };
    let is_split = stage_width >= PRISM_TOOLS_SPLIT_BREAKPOINT;

    if !is_split && state.tools_narrow_pushed {
        return render_tool_detail(active, state, theme, s, cx, layer);
    }

    let master = build_master_rail(state, theme, s, is_split, cx.renderer_kind().is_gpu());
    let detail = if is_split {
        render_tool_detail(active, state, theme, s, cx, layer)
    } else {
        el().size(0.0, 0.0)
    };

    col()
        .key("page-tools-workspace")
        .w_full()
        .h_full()
        .min_h(0.0)
        .child(prism_split_workspace(stage_width, master, detail))
}
