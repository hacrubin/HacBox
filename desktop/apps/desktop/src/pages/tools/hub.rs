//! Electron 1:1 `ToolsPage` `PrismSplitWorkspace` master-detail hub.
//!
//! Renders the 3-group Master Rail (`Monitoring & Insights`, `Network & Rules`, `System & Sync`)
//! alongside a live embedded Detail Stage on wide viewports (`>= 820pt`), or a centered Master
//! Hub with narrow push-in navigation on compact viewports (`< 820pt`).

use hacbox_platform::PlatformKind;
use hacbox_ui::{
    HacGlyph, HacTheme, PRISM_TOOLS_SPLIT_BREAKPOINT, PrismSettingRowSpec, UiStrings, format_bytes,
    hairline_divider_inset, prism_group_label, prism_grouped_card, prism_setting_row,
    prism_setting_row_static, prism_split_workspace,
};
use rune::{Cx, El, ScrollSpec, col, el};

use crate::app_state::{HacAppState, NavPage};
use crate::commands::AppCommand;
use crate::pages::core_pages;
use crate::pages::tool_pages::{
    view_cloud_sync, view_connections, view_logs, view_tailscale, view_traffic_stats, view_updates,
};

#[allow(clippy::too_many_arguments)]
fn tool_rail_row(
    theme: &HacTheme,
    key: &'static str,
    glyph: HacGlyph,
    title: &'static str,
    value: Option<&str>,
    selected: bool,
    is_split: bool,
    target: NavPage,
) -> El {
    let mut spec = PrismSettingRowSpec::new(key, title)
        .glyph(glyph)
        .selected(selected)
        .inset(is_split)
        .show_chevron(!is_split);
    if let Some(v) = value.filter(|s| !s.trim().is_empty()) {
        spec = spec.value_text(v);
    }
    prism_setting_row(theme, &spec, None, move |st: &mut HacAppState| {
        st.navigate(target);
        st.tools_narrow_pushed = true;
    })
}

fn build_grouped_with_smart_dividers(
    theme: &HacTheme,
    is_split: bool,
    rows: Vec<(bool, El)>,
) -> El {
    let selected_flags: Vec<bool> = rows.iter().map(|(sel, _)| *sel).collect();
    let mut children = Vec::with_capacity(rows.len() * 2);
    for (idx, (_, row_el)) in rows.into_iter().enumerate() {
        children.push(row_el);
        if idx + 1 < selected_flags.len() && !selected_flags[idx] && !selected_flags[idx + 1] {
            children.push(hairline_divider_inset(
                theme,
                if is_split { 46.0 } else { 52.0 },
                if is_split { 12.0 } else { 18.0 },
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
) -> El {
    let active = if state.page.is_tool_hub_member() {
        state.page
    } else {
        state.last_tool_page
    };
    let is_zh = !matches!(s.locale, hacbox_ui::ResolvedLocale::En);

    // Group 1: Monitoring & Insights
    let traffic_val = if state.traffic_stats.total_bytes > 0 {
        Some(format_bytes(state.traffic_stats.total_bytes.max(0) as u64))
    } else {
        None
    };
    let conn_val = if state.stats.active_connections > 0 {
        Some(state.stats.active_connections.to_string())
    } else {
        None
    };
    let logs_val = if !state.logs.entries().is_empty() {
        Some(state.logs.entries().len().to_string())
    } else {
        None
    };

    let mut diag_rows: Vec<(bool, El)> = vec![
        (
            active == NavPage::TrafficStats,
            tool_rail_row(
                theme,
                "tools-rail-traffic",
                HacGlyph::BarChart,
                s.nav_traffic,
                traffic_val.as_deref(),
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
                conn_val.as_deref(),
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
                logs_val.as_deref(),
                active == NavPage::Logs,
                is_split,
                NavPage::Logs,
            ),
        ),
    ];

    if state.singbox_dashboard_url().is_some() {
        let sb_spec = PrismSettingRowSpec::new("tools-rail-sb-dash", s.nav_singbox_dashboard)
            .glyph(HacGlyph::Monitor)
            .value_text(s.sb_dash_running_tag)
            .inset(is_split)
            .show_chevron(true);
        diag_rows.push((
            false,
            prism_setting_row(theme, &sb_spec, None, |st: &mut HacAppState| {
                st.dispatch(AppCommand::OpenSingBoxDashboard);
            }),
        ));
    }

    // Group 2: Network & Rules
    let enabled_rules = state.rules.iter().filter(|r| r.enabled).count();
    let rules_val = if enabled_rules > 0 {
        Some(enabled_rules.to_string())
    } else {
        None
    };
    let app_proxy_title = if state.platform == PlatformKind::Windows {
        s.nav_win_bridge
    } else {
        s.nav_app_proxy
    };
    let app_proxy_glyph = if state.platform == PlatformKind::Windows {
        HacGlyph::Bolt
    } else {
        HacGlyph::Apps
    };
    let app_proxy_val = if state.platform == PlatformKind::Windows {
        if state.settings.win_bridge_enabled {
            Some("ON".to_string())
        } else {
            Some(s.off_label.to_string())
        }
    } else if state.settings.per_app_enabled {
        Some("ON".to_string())
    } else {
        Some(s.off_label.to_string())
    };
    let ts_val = if state.tailscale_status.running {
        Some(s.status_connected.to_string())
    } else if state
        .settings
        .tailscale
        .as_ref()
        .is_some_and(|cfg| cfg.enabled)
    {
        Some(s.status_disconnected.to_string())
    } else {
        Some(s.off_label.to_string())
    };

    let cfg_rows: Vec<(bool, El)> = vec![
        (
            active == NavPage::Routing,
            tool_rail_row(
                theme,
                "tools-rail-routing",
                HacGlyph::Route,
                s.nav_routing,
                rules_val.as_deref(),
                active == NavPage::Routing,
                is_split,
                NavPage::Routing,
            ),
        ),
        (
            active == NavPage::AppProxy,
            tool_rail_row(
                theme,
                "tools-rail-app-proxy",
                app_proxy_glyph,
                app_proxy_title,
                app_proxy_val.as_deref(),
                active == NavPage::AppProxy,
                is_split,
                NavPage::AppProxy,
            ),
        ),
        (
            active == NavPage::Tailscale,
            tool_rail_row(
                theme,
                "tools-rail-tailscale",
                HacGlyph::Tailscale,
                s.nav_tailscale,
                ts_val.as_deref(),
                active == NavPage::Tailscale,
                is_split,
                NavPage::Tailscale,
            ),
        ),
        (
            false,
            tool_rail_row(
                theme,
                "tools-rail-settings",
                HacGlyph::Settings,
                s.nav_settings,
                None,
                false,
                is_split,
                NavPage::Settings,
            ),
        ),
    ];

    // Group 3: System & Sync
    let sync_val = if state.settings.sync_provider.is_empty()
        || state.settings.sync_provider.eq_ignore_ascii_case("NONE")
    {
        s.off_label.to_string()
    } else {
        state.settings.sync_provider.clone()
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

    let mut sys_rows: Vec<(bool, El)> = vec![
        (
            active == NavPage::CloudSync,
            tool_rail_row(
                theme,
                "tools-rail-cloud-sync",
                HacGlyph::Cloud,
                s.nav_cloud_sync,
                Some(sync_val.as_str()),
                active == NavPage::CloudSync,
                is_split,
                NavPage::CloudSync,
            ),
        ),
        (
            active == NavPage::Updates,
            tool_rail_row(
                theme,
                "tools-rail-updates",
                HacGlyph::Update,
                s.nav_updates,
                Some(upd_val.as_str()),
                active == NavPage::Updates,
                is_split,
                NavPage::Updates,
            ),
        ),
    ];

    if !state.status.sing_box_version.trim().is_empty() {
        let sb_ver = format!("sing-box {}", state.status.sing_box_version);
        let core_spec = PrismSettingRowSpec::new(
            "tools-rail-core-ver",
            if is_zh {
                "内置内核"
            } else {
                "Built-in Core"
            },
        )
        .glyph(HacGlyph::Memory)
        .value_text(&sb_ver)
        .inset(is_split)
        .show_chevron(false);
        sys_rows.push((false, prism_setting_row_static(theme, &core_spec, None)));
    }

    let dir_spec = PrismSettingRowSpec::new("tools-rail-data-dir", s.open_data_dir)
        .glyph(HacGlyph::Folder)
        .inset(is_split)
        .show_chevron(true);
    sys_rows.push((
        false,
        prism_setting_row(theme, &dir_spec, None, |st: &mut HacAppState| {
            st.dispatch(AppCommand::OpenDataDir);
        }),
    ));

    let diag_label = if is_zh {
        "诊断与洞察"
    } else {
        "Monitoring & Insights"
    };
    let net_label = if is_zh {
        "网络与规则"
    } else {
        "Network & Rules"
    };
    let sys_label = if is_zh {
        "系统与同步"
    } else {
        "System & Sync"
    };

    col()
        .key("tools-master-rail")
        .w_full()
        .h_full()
        .min_h(0.0)
        .pb(24.0)
        .gap(14.0)
        .scroll(ScrollSpec::default())
        .child(
            col()
                .w_full()
                .child(prism_group_label(theme, diag_label))
                .child(build_grouped_with_smart_dividers(
                    theme, is_split, diag_rows,
                )),
        )
        .child(
            col()
                .w_full()
                .child(prism_group_label(theme, net_label))
                .child(build_grouped_with_smart_dividers(theme, is_split, cfg_rows)),
        )
        .child(
            col()
                .w_full()
                .child(prism_group_label(theme, sys_label))
                .child(build_grouped_with_smart_dividers(theme, is_split, sys_rows)),
        )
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
        NavPage::AppProxy => core_pages::view_app_proxy(state, theme, s, cx, layer),
        NavPage::TrafficStats => view_traffic_stats(state, theme, s, cx, layer),
        NavPage::Connections => view_connections(state, theme, s, cx, layer),
        NavPage::Logs => view_logs(state, theme, s, cx, layer),
        NavPage::Tailscale => view_tailscale(state, theme, s, cx, layer),
        NavPage::CloudSync => view_cloud_sync(state, theme, s, cx, layer),
        NavPage::Updates => view_updates(state, theme, s, cx, layer),
        _ => view_traffic_stats(state, theme, s, cx, layer),
    };

    col()
        .key("tools-detail-stage")
        .w_full()
        .h_full()
        .min_h(0.0)
        .pb(28.0)
        .scroll(ScrollSpec::default())
        .child(inner)
}

/// Renders the adaptive Electron `ToolsPage` (`PrismSplitWorkspace` on wide viewports `>= 820pt`,
/// centered Master Hub + push-in Detail Stage on compact viewports `< 820pt`).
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

    let master = build_master_rail(state, theme, s, is_split);
    let detail = if is_split {
        render_tool_detail(active, state, theme, s, cx, layer)
    } else {
        el().size(0.0, 0.0)
    };

    prism_split_workspace(stage_width, master, detail)
}
