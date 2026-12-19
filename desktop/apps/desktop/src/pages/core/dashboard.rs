//! Dashboard screen: all 4 authentic HacBox layouts (`Landmark`, `Classic`/Bento,
//! `Focus`/Minimal, `Compact`), Hero Connect/Disconnect, live telemetry & `LineChart`,
//! Egress IP inspector, Quick Toggles (System Proxy takeover detection + reclaim, TUN
//! privilege badge, Windows-only WinBridge, Outbound Mode), and runtime notice banners.

use std::time::{SystemTime, UNIX_EPOCH};

use hacbox_core_client::{
    CoreState, SystemProxyCheck, WinBridgeState, resolve_win_bridge_runtime_state,
};
use hacbox_platform::PlatformKind;
use hacbox_ui::{
    AlertTone, HacTheme, ProxyHealthBadge, RegionHeaderSpec, StatusTone, ThroughputChartSpec,
    UiStrings, dashboard_style_card, flag_badge, format_bytes, format_duration_ms, format_speed,
    hairline_divider, infer_country_code_from_node_name, inline_alert_banner, key_value_row,
    latency_pill, mask_ip, metric_tile, page_header, pill_button, prism_card, prism_card_padded,
    protocol_color_badge, region_header_card, section_title, segmented_control, setting_toggle_row,
    status_badge, status_dot, throughput_line_chart, traffic_split_bar,
};
use hacbox_updater::DesktopUpdatePhase;
use rune::tok::type_;
use rune::{Cursor, Cx, El, Tx, col, el, row, text};
use rune_kit::{Button, ButtonSkin, ButtonVariant, ControlSize};

use super::{compact_button, ghost_button};
use crate::app_state::{ActiveModal, DashboardStyle, HacAppState, NavPage};
use crate::commands::AppCommand;

fn core_status_badge(state: &HacAppState, theme: &HacTheme, s: &'static UiStrings) -> El {
    match state.status.state {
        CoreState::Running => status_badge(theme, s.status_connected, StatusTone::Success),
        CoreState::Starting => status_badge(theme, s.status_connecting, StatusTone::Info),
        CoreState::Stopping => status_badge(theme, s.status_disconnecting, StatusTone::Warning),
        CoreState::Stopped => status_badge(theme, s.status_disconnected, StatusTone::Neutral),
    }
}

fn elapsed_connected_ms(state: &HacAppState) -> u64 {
    if !state.is_running() || state.status.connected_since_ms <= 0 {
        return 0;
    }
    let now_ms = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_millis() as i64)
        .unwrap_or(0);
    now_ms
        .saturating_sub(state.status.connected_since_ms)
        .max(0) as u64
}

fn resolved_country_code(state: &HacAppState) -> String {
    if let Some(ref egress) = state.egress_ip
        && !egress.country_code.trim().is_empty()
    {
        return egress.country_code.trim().to_ascii_uppercase();
    }
    if let Some(profile) = state.active_profile()
        && let Some(inferred) = infer_country_code_from_node_name(&profile.name)
    {
        return inferred.to_string();
    }
    if !state.status.active_profile_name.trim().is_empty()
        && let Some(inferred) = infer_country_code_from_node_name(&state.status.active_profile_name)
    {
        return inferred.to_string();
    }
    "WORLD".to_string()
}

fn active_group_name(state: &HacAppState) -> Option<&str> {
    let gid = state
        .active_profile()
        .map(|p| p.group_id)
        .filter(|&id| id > 0)
        .unwrap_or(state.settings.selected_group_id);
    state
        .groups
        .iter()
        .find(|g| g.id == gid)
        .map(|g| g.name.as_str())
}

fn apply_dashboard_style(st: &mut HacAppState, style: DashboardStyle) {
    if st.dashboard_style == style {
        return;
    }
    st.dashboard_style = style;
    st.settings.dashboard_style = style.as_code().to_string();
    st.settings.extra.remove("dashboardStyle");
    let next = st.settings.clone();
    st.dispatch(AppCommand::SaveSettings {
        settings: Box::new(next),
        fields: vec!["dashboardStyle".to_string()],
        reload_if_running: false,
    });
}

fn reclaim_system_proxy(st: &mut HacAppState) {
    let mut next = st.settings.clone();
    next.system_proxy_enabled = true;
    st.dispatch(AppCommand::SaveSettings {
        settings: Box::new(next),
        fields: vec!["systemProxyEnabled".to_string()],
        reload_if_running: true,
    });
}

fn outbound_mode_index(mode: &str) -> usize {
    match mode.trim().to_ascii_uppercase().as_str() {
        "GLOBAL" => 1,
        "DIRECT" => 2,
        _ => 0,
    }
}

fn outbound_mode_code(idx: usize) -> &'static str {
    match idx {
        1 => "GLOBAL",
        2 => "DIRECT",
        _ => "RULE",
    }
}

fn build_notices(state: &HacAppState, theme: &HacTheme, s: &'static UiStrings) -> Vec<El> {
    let mut notices = Vec::new();

    if let Some(err) = state.core_error.as_deref().filter(|m| !m.trim().is_empty()) {
        notices.push(inline_alert_banner(
            theme,
            AlertTone::Danger,
            Some("Core"),
            err.to_string(),
            Some(compact_button(
                theme,
                "dash-reconnect-core",
                s.refresh,
                ButtonVariant::Danger,
                false,
                |st: &mut HacAppState| st.dispatch(AppCommand::ReconnectCore),
            )),
        ));
    }

    // System proxy external takeover banner with one-click reclaim
    if state.sys_proxy_status == SystemProxyCheck::External {
        notices.push(inline_alert_banner(
            theme,
            AlertTone::Warning,
            Some(s.system_proxy),
            s.proxy_external_tag,
            Some(compact_button(
                theme,
                "dash-reclaim-sysproxy",
                s.refresh,
                ButtonVariant::Warning,
                false,
                reclaim_system_proxy,
            )),
        ));
    } else if state.sys_proxy_status == SystemProxyCheck::Failed
        && state.settings.system_proxy_enabled
    {
        notices.push(inline_alert_banner(
            theme,
            AlertTone::Danger,
            Some(s.system_proxy),
            s.proxy_failed_tag,
            Some(compact_button(
                theme,
                "dash-retry-sysproxy",
                s.refresh,
                ButtonVariant::Warning,
                false,
                reclaim_system_proxy,
            )),
        ));
    }

    // Windows WinBridge degraded state banner (strictly Windows-only)
    if state.platform == PlatformKind::Windows {
        let wb = resolve_win_bridge_runtime_state(Some(&state.status), Some(&state.settings));
        match wb {
            WinBridgeState::WaitingNetwork => {
                notices.push(inline_alert_banner(
                    theme,
                    AlertTone::Warning,
                    Some(s.win_bridge_mode),
                    state
                        .status
                        .win_bridge_message
                        .as_deref()
                        .filter(|m| !m.trim().is_empty())
                        .unwrap_or(s.win_bridge_waiting_hint),
                    None,
                ));
            }
            WinBridgeState::Failed => {
                notices.push(inline_alert_banner(
                    theme,
                    AlertTone::Danger,
                    Some(s.win_bridge_mode),
                    state
                        .status
                        .win_bridge_message
                        .as_deref()
                        .filter(|m| !m.trim().is_empty())
                        .unwrap_or(s.win_bridge_failed_hint),
                    Some(compact_button(
                        theme,
                        "dash-open-winbridge",
                        s.nav_win_bridge,
                        ButtonVariant::Neutral,
                        false,
                        |st: &mut HacAppState| {
                            st.app_proxy_scope = "win_bridge".to_string();
                            st.navigate(NavPage::AppProxy);
                        },
                    )),
                ));
            }
            _ => {}
        }
    }

    // Privilege / Service install banner when TUN/WinBridge is requested or privilege not ready
    let needs_privilege = !state.privilege.tun_ready
        && (state.settings.tun_enabled
            || (state.platform == PlatformKind::Windows && state.settings.win_bridge_enabled)
            || state.privilege.message.is_some());
    if needs_privilege {
        let (msg, install_label) = match state.platform {
            PlatformKind::Windows => (
                state
                    .privilege
                    .message
                    .as_deref()
                    .filter(|m| !m.trim().is_empty())
                    .unwrap_or(s.priv_need_win),
                s.priv_install_win,
            ),
            PlatformKind::Linux => (
                state
                    .privilege
                    .message
                    .as_deref()
                    .filter(|m| !m.trim().is_empty())
                    .unwrap_or(s.priv_need_linux),
                s.priv_install_linux,
            ),
            PlatformKind::MacOS => (
                state
                    .privilege
                    .message
                    .as_deref()
                    .filter(|m| !m.trim().is_empty())
                    .unwrap_or(s.priv_need_mac),
                s.priv_install_mac,
            ),
        };
        notices.push(inline_alert_banner(
            theme,
            AlertTone::Warning,
            Some(s.tun_need_auth_tag),
            msg,
            Some(compact_button(
                theme,
                "dash-install-service",
                install_label,
                ButtonVariant::Contrast,
                false,
                |st: &mut HacAppState| st.dispatch(AppCommand::InstallService),
            )),
        ));
    }

    // Linux GNOME tray-host missing guidance banner
    if state.linux_tray_host_missing {
        let guidance = state
            .linux_tray_guidance
            .as_deref()
            .filter(|m| !m.trim().is_empty())
            .unwrap_or(s.linux_tray_unavailable_hint);
        notices.push(inline_alert_banner(
            theme,
            AlertTone::Info,
            None,
            guidance,
            None,
        ));
    }

    // Startup Update available notice banner
    if state.update_state.has_update {
        let target = state
            .update_state
            .release
            .as_ref()
            .map(|r| r.latest_version.as_str())
            .filter(|v| !v.is_empty())
            .unwrap_or(state.update_state.target_version.as_str());
        let title = if state.update_state.phase == DesktopUpdatePhase::Ready {
            s.update_ready_title
        } else {
            s.update_available_title
        };
        let desc = if target.is_empty() {
            title.to_string()
        } else {
            format!("{title}: v{target}")
        };
        notices.push(inline_alert_banner(
            theme,
            AlertTone::Info,
            Some(s.updates_title),
            desc,
            Some(
                row()
                    .center_y()
                    .gap(6.0)
                    .child(compact_button(
                        theme,
                        "dash-update-details",
                        s.startup_update_notes_label,
                        ButtonVariant::Neutral,
                        false,
                        |st: &mut HacAppState| {
                            st.modal = ActiveModal::StartupUpdate;
                        },
                    ))
                    .child(compact_button(
                        theme,
                        "dash-open-updates",
                        s.nav_updates,
                        ButtonVariant::Contrast,
                        false,
                        |st: &mut HacAppState| st.navigate(NavPage::Updates),
                    )),
            ),
        ));
    }

    notices
}

fn hero_connect_button(
    state: &HacAppState,
    theme: &HacTheme,
    s: &'static UiStrings,
    key: &str,
) -> El {
    let running = state.is_running();
    let busy = matches!(
        state.status.state,
        CoreState::Starting | CoreState::Stopping
    );
    let label = match state.status.state {
        CoreState::Running => s.dashboard_action_disconnect,
        CoreState::Starting => s.status_connecting,
        CoreState::Stopping => s.status_disconnecting,
        CoreState::Stopped => s.dashboard_action_connect,
    };

    if running {
        Button::new(label)
            .variant(ButtonVariant::Danger)
            .control_size(ControlSize::ExtraLarge)
            .disabled(busy)
            .on_press(|st: &mut HacAppState| st.dispatch(AppCommand::ToggleConnect))
            .build(&theme.kit)
            .key(key)
    } else {
        let skin = ButtonSkin::for_variant(&theme.kit, ButtonVariant::Contrast)
            .fill(theme.tokens.primary)
            .ink(theme.tokens.on_primary)
            .icon(theme.tokens.on_primary);
        Button::new(label)
            .control_size(ControlSize::ExtraLarge)
            .skin(skin)
            .disabled(busy)
            .on_press(|st: &mut HacAppState| st.dispatch(AppCommand::ToggleConnect))
            .build(&theme.kit)
            .key(key)
    }
}

fn build_active_node_strip(state: &HacAppState, theme: &HacTheme, s: &'static UiStrings) -> El {
    let t = &theme.tokens;
    let direct_mode = state
        .settings
        .outbound_mode
        .trim()
        .eq_ignore_ascii_case("DIRECT");

    if direct_mode {
        return row()
            .w_full()
            .center_y()
            .justify_between()
            .gap(10.0)
            .padding(10.0)
            .radius(t.radii.panel)
            .fill(t.block)
            .child(
                row()
                    .center_y()
                    .gap(8.0)
                    .child(status_badge(theme, s.mode_direct, StatusTone::Success))
                    .child(
                        text(s.direct_mode_active_hint)
                            .font(theme.kit.ty.small)
                            .color(t.text_muted)
                            .single_line(),
                    ),
            )
            .child(ghost_button(
                theme,
                "dash-direct-proxies",
                s.nav_proxies,
                |st: &mut HacAppState| st.navigate(NavPage::Proxies),
            ));
    }

    let Some(profile) = state.active_profile() else {
        return row()
            .w_full()
            .center_y()
            .justify_between()
            .gap(10.0)
            .padding(10.0)
            .radius(t.radii.panel)
            .fill(t.block)
            .child(
                col()
                    .grow(1.0)
                    .shrink()
                    .min_w(0.0)
                    .gap(2.0)
                    .child(
                        text(s.no_node_selected)
                            .font(theme.kit.ty.ui_medium)
                            .color(t.text)
                            .single_line(),
                    )
                    .child(
                        text(s.no_node_selected_hint)
                            .font(theme.kit.ty.small)
                            .color(t.text_muted)
                            .single_line(),
                    ),
            )
            .child(pill_button(
                theme,
                "dash-select-node-empty",
                s.nav_proxies,
                true,
                false,
                |st: &mut HacAppState| st.navigate(NavPage::Proxies),
            ));
    };

    let pid = profile.id;
    let cc = infer_country_code_from_node_name(&profile.name).unwrap_or("--");
    let group_label = active_group_name(state).unwrap_or("");
    let testing = state.testing_profile_ids.contains(&pid);

    let main_strip = row()
        .w_full()
        .center_y()
        .justify_between()
        .gap(10.0)
        .padding(10.0)
        .radius(t.radii.panel)
        .fill(t.block)
        .child(
            row()
                .grow(1.0)
                .shrink()
                .min_w(0.0)
                .center_y()
                .gap(8.0)
                .child(flag_badge(theme, cc))
                .child(
                    col()
                        .grow(1.0)
                        .shrink()
                        .min_w(0.0)
                        .gap(2.0)
                        .child(
                            text(profile.name.clone())
                                .font(theme.kit.ty.ui_medium)
                                .color(t.text)
                                .single_line(),
                        )
                        .child(
                            row()
                                .center_y()
                                .gap(6.0)
                                .child(protocol_color_badge(theme, &profile.protocol))
                                .child(
                                    text(if group_label.is_empty() {
                                        format!(
                                            "{}:{}",
                                            profile.config.server, profile.config.server_port
                                        )
                                    } else {
                                        format!(
                                            "{group_label} · {}:{}",
                                            profile.config.server, profile.config.server_port
                                        )
                                    })
                                    .font(theme.kit.ty.small)
                                    .color(t.text_muted)
                                    .single_line(),
                                ),
                        ),
                ),
        )
        .child(
            row()
                .center_y()
                .gap(6.0)
                .child(latency_pill(
                    theme,
                    format!("dash-active-ping-{pid}"),
                    profile.latency_ms,
                    testing,
                    s.timeout,
                    Some(move |st: &mut HacAppState| {
                        st.testing_profile_ids.insert(pid);
                        st.dispatch(AppCommand::TestNode(pid));
                    }),
                ))
                .child(ghost_button(
                    theme,
                    "dash-switch-node",
                    s.nav_proxies,
                    |st: &mut HacAppState| st.navigate(NavPage::Proxies),
                ))
                .child(if !state.policy_groups.is_empty() {
                    ghost_button(
                        theme,
                        "dash-goto-policy-groups",
                        s.nav_policy_groups,
                        |st: &mut HacAppState| st.navigate(NavPage::PolicyGroups),
                    )
                } else {
                    el().size(0.0, 0.0)
                }),
        );

    if state.groups.len() > 1 {
        let mut sorted_groups: Vec<_> = state.groups.iter().collect();
        sorted_groups.sort_by_key(|g| (g.order_index, g.id));
        let group_chips: Vec<El> = sorted_groups
            .into_iter()
            .map(|g| {
                let gid = g.id;
                let is_active_group = gid == state.settings.selected_group_id;
                hacbox_ui::filter_chip(
                    theme,
                    format!("dash-active-group-{gid}"),
                    g.name.clone(),
                    None,
                    is_active_group,
                    move |st: &mut HacAppState| {
                        st.dispatch(AppCommand::ActivateGroup(gid));
                    },
                )
            })
            .collect();
        col()
            .w_full()
            .gap(6.0)
            .child(main_strip)
            .child(hacbox_ui::chip_row(group_chips))
    } else {
        main_strip
    }
}

fn build_throughput_card(
    state: &HacAppState,
    theme: &HacTheme,
    s: &'static UiStrings,
    chart_height: f32,
) -> El {
    let mut down: Vec<f32> = state
        .traffic_history
        .download_series()
        .into_iter()
        .map(|v| {
            if v.is_finite() && v > 0.0 {
                v as f32
            } else {
                0.0
            }
        })
        .collect();
    let mut up: Vec<f32> = state
        .traffic_history
        .upload_series()
        .into_iter()
        .map(|v| {
            if v.is_finite() && v > 0.0 {
                v as f32
            } else {
                0.0
            }
        })
        .collect();

    if down.len() < 2 {
        while down.len() < 2 {
            down.push(0.0);
        }
    }
    if up.len() < 2 {
        while up.len() < 2 {
            up.push(0.0);
        }
    }

    let timestamps: Vec<String> = (0..down.len())
        .map(|i| {
            let ago = down.len().saturating_sub(1 + i);
            if ago == 0 {
                "now".to_string()
            } else {
                format!("-{ago}s")
            }
        })
        .collect();

    let spec = ThroughputChartSpec {
        key: "dashboard-throughput-chart",
        label: s.traffic_live_throughput_title,
        timestamps: &timestamps,
        download_bps: &down,
        upload_bps: &up,
        download_label: s.traffic_download_label,
        upload_label: s.traffic_upload_label,
        height: chart_height,
        hovered: state.dashboard_chart_hover,
    };

    let chart = throughput_line_chart(theme, &spec, |st: &mut HacAppState, idx| {
        st.dashboard_chart_hover = idx;
    });

    let proxy_total = state
        .stats
        .proxy_uplink_total
        .max(0)
        .saturating_add(state.stats.proxy_downlink_total.max(0)) as u64;
    let direct_total = state
        .stats
        .direct_uplink_total
        .max(0)
        .saturating_add(state.stats.direct_downlink_total.max(0)) as u64;

    let header = row()
        .w_full()
        .center_y()
        .justify_between()
        .child(
            text(s.traffic_live_throughput_title)
                .font(theme.kit.ty.ui_medium)
                .color(theme.tokens.text)
                .single_line(),
        )
        .child(
            row()
                .center_y()
                .gap(10.0)
                .child(
                    text(format!(
                        "↓ {}",
                        format_speed(state.stats.downlink_rate.max(0) as u64)
                    ))
                    .font(theme.kit.ty.mono)
                    .color(theme.tokens.primary)
                    .single_line(),
                )
                .child(
                    text(format!(
                        "↑ {}",
                        format_speed(state.stats.uplink_rate.max(0) as u64)
                    ))
                    .font(theme.kit.ty.mono)
                    .color(theme.tokens.tertiary)
                    .single_line(),
                ),
        );

    prism_card(
        theme,
        vec![
            header,
            chart,
            hairline_divider(theme),
            traffic_split_bar(
                theme,
                proxy_total,
                direct_total,
                s.traffic_proxy_split_label,
                s.traffic_direct_split_label,
            ),
        ],
    )
}

fn build_quick_toggles_card(state: &HacAppState, theme: &HacTheme, s: &'static UiStrings) -> El {
    let t = &theme.tokens;
    let mode_idx = outbound_mode_index(&state.settings.outbound_mode);
    let mode_labels = [s.mode_rule, s.mode_global, s.mode_direct];

    let mode_row = col()
        .w_full()
        .gap(8.0)
        .child(
            row()
                .w_full()
                .center_y()
                .justify_between()
                .child(
                    text(s.outbound_mode)
                        .font(theme.kit.ty.ui_medium)
                        .color(t.text)
                        .single_line(),
                )
                .child(ghost_button(
                    theme,
                    "dash-mode-guide-btn",
                    s.mode_guide_title,
                    |st: &mut HacAppState| {
                        st.modal = ActiveModal::ModeGuide;
                    },
                )),
        )
        .child(segmented_control(
            theme,
            "dash-outbound-mode-seg",
            &mode_labels,
            mode_idx,
            true,
            |st: &mut HacAppState, idx: usize, _| {
                st.dispatch(AppCommand::SetOutboundMode(
                    outbound_mode_code(idx).to_string(),
                ));
            },
        ));

    // System proxy badge & reclaim action
    let sys_badge_state = if state.status.system_proxy_waiting.unwrap_or(false) {
        ProxyHealthBadge::WaitingNetwork
    } else {
        match state.sys_proxy_status {
            SystemProxyCheck::Checking => ProxyHealthBadge::Checking,
            SystemProxyCheck::External => ProxyHealthBadge::ExternalTakeover,
            SystemProxyCheck::Failed => ProxyHealthBadge::Failed,
            SystemProxyCheck::Active | SystemProxyCheck::Off => ProxyHealthBadge::Ok,
        }
    };
    let sys_subtitle = s.system_proxy_badge(sys_badge_state);
    let mut sys_section = col().w_full().gap(4.0).child(setting_toggle_row(
        theme,
        "dash-toggle-sysproxy",
        s.system_proxy,
        sys_subtitle,
        state.settings.system_proxy_enabled,
        false,
        |st: &mut HacAppState| st.dispatch(AppCommand::ToggleSystemProxy),
    ));
    if state.sys_proxy_status == SystemProxyCheck::External {
        sys_section = sys_section.child(
            row()
                .w_full()
                .px(12.0)
                .pb(4.0)
                .center_y()
                .justify_between()
                .child(status_badge(
                    theme,
                    s.proxy_external_tag,
                    StatusTone::Warning,
                ))
                .child(compact_button(
                    theme,
                    "dash-sysproxy-reclaim-inline",
                    s.refresh,
                    ButtonVariant::Warning,
                    false,
                    reclaim_system_proxy,
                )),
        );
    }

    // TUN toggle with privilege badge
    let tun_sub = if state.privilege.tun_ready {
        s.tun_ready_tag
    } else {
        s.tun_need_auth_tag
    };
    let tun_section = col()
        .w_full()
        .gap(4.0)
        .child(setting_toggle_row(
            theme,
            "dash-toggle-tun",
            s.tun_mode,
            Some(tun_sub),
            state.settings.tun_enabled,
            false,
            |st: &mut HacAppState| st.dispatch(AppCommand::ToggleTun),
        ))
        .child(
            row()
                .w_full()
                .px(12.0)
                .pb(4.0)
                .center_y()
                .gap(6.0)
                .child(status_badge(
                    theme,
                    tun_sub,
                    if state.privilege.tun_ready {
                        StatusTone::Success
                    } else {
                        StatusTone::Warning
                    },
                )),
        );

    let mut children = vec![
        mode_row,
        hairline_divider(theme),
        sys_section,
        hairline_divider(theme),
        tun_section,
    ];

    // Windows-only WinBridge quick toggle
    if state.platform == PlatformKind::Windows {
        let wb_state = resolve_win_bridge_runtime_state(Some(&state.status), Some(&state.settings));
        let (wb_tag, wb_tone) = match wb_state {
            WinBridgeState::Active => (s.win_bridge_ready_tag, StatusTone::Success),
            WinBridgeState::Standby => (s.win_bridge_standby_tag, StatusTone::Neutral),
            WinBridgeState::WaitingNetwork => (s.win_bridge_waiting_tag, StatusTone::Warning),
            WinBridgeState::Recovering => (s.win_bridge_recovering_tag, StatusTone::Info),
            WinBridgeState::Failed => (s.win_bridge_failed_tag, StatusTone::Danger),
            WinBridgeState::Off => (
                if state.privilege.win_bridge_available {
                    s.off_label
                } else {
                    s.win_bridge_missing_tag
                },
                if state.privilege.win_bridge_available {
                    StatusTone::Neutral
                } else {
                    StatusTone::Warning
                },
            ),
        };
        children.push(hairline_divider(theme));
        children.push(
            col()
                .w_full()
                .gap(4.0)
                .child(setting_toggle_row(
                    theme,
                    "dash-toggle-winbridge",
                    s.win_bridge_mode,
                    Some(wb_tag),
                    state.settings.win_bridge_enabled,
                    state.settings.tun_enabled,
                    |st: &mut HacAppState| st.dispatch(AppCommand::ToggleWinBridge),
                ))
                .child(
                    row()
                        .w_full()
                        .px(12.0)
                        .pb(4.0)
                        .center_y()
                        .justify_between()
                        .child(status_badge(theme, wb_tag, wb_tone))
                        .child(ghost_button(
                            theme,
                            "dash-goto-winbridge",
                            s.nav_win_bridge,
                            |st: &mut HacAppState| {
                                st.app_proxy_scope = "win_bridge".to_string();
                                st.navigate(NavPage::AppProxy);
                            },
                        )),
                ),
        );
    }

    prism_card(theme, children)
}

fn build_egress_card(state: &HacAppState, theme: &HacTheme, s: &'static UiStrings) -> El {
    let t = &theme.tokens;
    let outbound_tag = if state
        .settings
        .outbound_mode
        .trim()
        .eq_ignore_ascii_case("DIRECT")
    {
        "direct".to_string()
    } else {
        "proxy".to_string()
    };

    let header = row()
        .w_full()
        .center_y()
        .justify_between()
        .child(
            text(s.egress_ip)
                .font(theme.kit.ty.ui_medium)
                .color(t.text)
                .single_line(),
        )
        .child(compact_button(
            theme,
            "dash-egress-refresh",
            if state.egress_loading {
                s.egress_detecting
            } else {
                s.refresh
            },
            ButtonVariant::Ghost,
            state.egress_loading,
            move |st: &mut HacAppState| {
                st.dispatch(AppCommand::InspectEgress {
                    outbound_tag: outbound_tag.clone(),
                });
            },
        ));

    let body = if let Some(ref info) = state.egress_ip {
        let shown_ip = if state.dashboard_ip_revealed {
            info.ip.clone()
        } else {
            mask_ip(&info.ip)
        };
        let ip_for_copy = info.ip.clone();
        let loc = match (info.country.trim(), info.city.trim()) {
            ("", "") => "--".to_string(),
            (c, "") => c.to_string(),
            ("", ci) => ci.to_string(),
            (c, ci) => format!("{c} · {ci}"),
        };
        let route_badge = if info.is_direct {
            status_badge(theme, s.egress_direct, StatusTone::Neutral)
        } else {
            status_badge(theme, s.egress_proxy, StatusTone::Accent)
        };

        col()
            .w_full()
            .gap(6.0)
            .child(
                row()
                    .w_full()
                    .center_y()
                    .justify_between()
                    .gap(8.0)
                    .child(
                        row()
                            .center_y()
                            .gap(8.0)
                            .child(flag_badge(theme, &info.country_code))
                            .child(
                                text(shown_ip)
                                    .font(theme.kit.ty.mono)
                                    .color(t.text)
                                    .single_line(),
                            )
                            .child(route_badge),
                    )
                    .child(
                        row()
                            .center_y()
                            .gap(6.0)
                            .child(compact_button(
                                theme,
                                "dash-egress-reveal",
                                if state.dashboard_ip_revealed {
                                    "•••"
                                } else {
                                    "123"
                                },
                                ButtonVariant::Ghost,
                                false,
                                |st: &mut HacAppState| {
                                    st.dashboard_ip_revealed = !st.dashboard_ip_revealed;
                                },
                            ))
                            .child(compact_button(
                                theme,
                                "dash-egress-copy",
                                s.copy_ip,
                                ButtonVariant::Neutral,
                                info.ip.trim().is_empty(),
                                move |st: &mut HacAppState, tx: &mut Tx| {
                                    st.copy_text_with_toast(tx, ip_for_copy.clone());
                                },
                            )),
                    ),
            )
            .child(key_value_row(
                theme,
                loc,
                if info.org.trim().is_empty() {
                    info.asn.clone()
                } else {
                    info.org.clone()
                },
                false,
                None,
            ))
    } else {
        row()
            .w_full()
            .py(6.0)
            .center_y()
            .justify_between()
            .child(
                text(if state.egress_loading {
                    s.egress_detecting
                } else {
                    s.egress_tap_to_retry
                })
                .font(theme.kit.ty.small)
                .color(t.text_muted)
                .single_line(),
            )
            .child(status_badge(
                theme,
                format!("127.0.0.1:{}", state.settings.mixed_port.max(7890)),
                StatusTone::Neutral,
            ))
    };

    prism_card(theme, vec![header, body])
}

fn build_kpi_strip(state: &HacAppState, theme: &HacTheme, s: &'static UiStrings) -> El {
    let t = &theme.tokens;
    let total_session = state
        .stats
        .downlink_total
        .max(0)
        .saturating_add(state.stats.uplink_total.max(0)) as u64;
    let total_sub = format!(
        "↓ {}  ↑ {}",
        format_bytes(state.stats.downlink_total.max(0) as u64),
        format_bytes(state.stats.uplink_total.max(0) as u64),
    );
    let mem_value = if state.is_running() && state.stats.memory_bytes > 0 {
        format_bytes(state.stats.memory_bytes as u64)
    } else {
        s.core_idle.to_string()
    };
    let port = if state.status.mixed_port > 0 {
        state.status.mixed_port
    } else {
        state.settings.mixed_port.max(7890)
    };
    let local_sub = if state.settings.allow_lan {
        s.lan_exposed
    } else {
        s.local_only
    };
    let duration_str = if state.is_running() {
        format_duration_ms(elapsed_connected_ms(state))
    } else {
        "00:00".to_string()
    };

    let conns_tile = el()
        .key("dash-kpi-connections")
        .grow(1.0)
        .shrink()
        .min_w(130.0)
        .role("button")
        .focusable(true)
        .cursor(Cursor::Pointer)
        .on_press(|st: &mut HacAppState| st.navigate(NavPage::Connections))
        .child(metric_tile(
            theme,
            s.active_connections,
            state.stats.active_connections.max(0).to_string(),
            Some(s.tap_to_inspect),
            Some(t.primary),
        ));

    row()
        .w_full()
        .flex_wrap()
        .gap(10.0)
        .child(metric_tile(
            theme,
            s.session_traffic,
            format_bytes(total_session),
            Some(&total_sub),
            Some(t.primary),
        ))
        .child(conns_tile)
        .child(metric_tile(
            theme,
            s.core_memory,
            mem_value,
            Some(&format!("{} {duration_str}", s.dashboard_duration_label)),
            None,
        ))
        .child(metric_tile(
            theme,
            s.local_proxy,
            format!("127.0.0.1:{port}"),
            Some(local_sub),
            None,
        ))
}

fn build_style_picker_section(state: &HacAppState, theme: &HacTheme, s: &'static UiStrings) -> El {
    let cards: Vec<El> = DashboardStyle::ALL
        .into_iter()
        .map(|style| {
            dashboard_style_card(
                theme,
                style.to_kind(),
                style.label(s),
                state.dashboard_style == style,
                format!("dash-style-card-{}", style.as_code()),
                move |st: &mut HacAppState| apply_dashboard_style(st, style),
            )
        })
        .collect();

    col()
        .w_full()
        .gap(6.0)
        .child(section_title(theme, s.dashboard_style_title, None))
        .child(row().w_full().flex_wrap().gap(10.0).children(cards))
}

fn build_landmark_layout(
    state: &HacAppState,
    theme: &HacTheme,
    s: &'static UiStrings,
    wide: bool,
) -> El {
    let cc = resolved_country_code(state);
    let active_name = state
        .active_profile()
        .map(|p| p.name.as_str())
        .filter(|n| !n.trim().is_empty())
        .unwrap_or(s.no_node_selected);
    let running = state.is_running();
    let subtitle = if running {
        format!(
            "{} · {} {} · {}",
            s.status_connected,
            s.dashboard_duration_label,
            format_duration_ms(elapsed_connected_ms(state)),
            state.settings.outbound_mode
        )
    } else {
        format!("{} · {}", s.status_disconnected, s.tap_to_connect)
    };

    let region_spec = RegionHeaderSpec {
        country_code: &cc,
        title: active_name,
        subtitle: &subtitle,
        connected: running,
        locale: s.locale,
    };

    let mut hero_trailing = vec![core_status_badge(state, theme, s)];
    if state.singbox_dashboard_url().is_some() {
        hero_trailing.push(compact_button(
            theme,
            "dash-landmark-sb-dash",
            s.sb_dash_open_browser,
            ButtonVariant::Neutral,
            false,
            |st: &mut HacAppState| st.dispatch(AppCommand::OpenSingBoxDashboard),
        ));
    }
    hero_trailing.push(hero_connect_button(
        state,
        theme,
        s,
        "dash-landmark-connect",
    ));

    let hero = region_header_card(theme, &region_spec, hero_trailing);
    let active_strip = build_active_node_strip(state, theme, s);
    let kpis = build_kpi_strip(state, theme, s);
    let chart_card = build_throughput_card(state, theme, s, 165.0);
    let right_col = col()
        .grow(1.0)
        .shrink()
        .min_w(280.0)
        .gap(12.0)
        .child(build_quick_toggles_card(state, theme, s))
        .child(build_egress_card(state, theme, s));

    let middle = if wide {
        row()
            .w_full()
            .gap(12.0)
            .child(col().grow(1.35).shrink().min_w(340.0).child(chart_card))
            .child(right_col)
    } else {
        col().w_full().gap(12.0).child(chart_card).child(right_col)
    };

    col()
        .key("dash-layout-landmark")
        .w_full()
        .gap(12.0)
        .child(hero)
        .child(active_strip)
        .child(kpis)
        .child(middle)
        .child(build_style_picker_section(state, theme, s))
}

fn build_classic_bento_layout(
    state: &HacAppState,
    theme: &HacTheme,
    s: &'static UiStrings,
    wide: bool,
) -> El {
    let t = &theme.tokens;
    let running = state.is_running();
    let active_name = state
        .active_profile()
        .map(|p| p.name.as_str())
        .unwrap_or(s.no_node_selected);

    let hero_card = prism_card(
        theme,
        vec![
            row()
                .w_full()
                .center_y()
                .justify_between()
                .gap(10.0)
                .child(
                    col()
                        .grow(1.0)
                        .shrink()
                        .min_w(0.0)
                        .gap(4.0)
                        .child(
                            row()
                                .center_y()
                                .gap(8.0)
                                .child(core_status_badge(state, theme, s))
                                .child(status_badge(
                                    theme,
                                    &state.settings.outbound_mode,
                                    StatusTone::Accent,
                                )),
                        )
                        .child(
                            text(active_name.to_string())
                                .font(type_::TITLE)
                                .color(t.text)
                                .single_line(),
                        )
                        .child(
                            text(if running {
                                format!(
                                    "{} {}",
                                    s.dashboard_duration_label,
                                    format_duration_ms(elapsed_connected_ms(state))
                                )
                            } else {
                                s.tap_to_connect.to_string()
                            })
                            .font(theme.kit.ty.small)
                            .color(t.text_muted)
                            .single_line(),
                        ),
                )
                .child(hero_connect_button(state, theme, s, "dash-classic-connect")),
            build_active_node_strip(state, theme, s),
        ],
    );

    let toggles = build_quick_toggles_card(state, theme, s);
    let top_row = if wide {
        row()
            .w_full()
            .gap(12.0)
            .child(col().grow(1.25).shrink().min_w(320.0).child(hero_card))
            .child(col().grow(1.0).shrink().min_w(280.0).child(toggles))
    } else {
        col().w_full().gap(12.0).child(hero_card).child(toggles)
    };

    col()
        .key("dash-layout-classic")
        .w_full()
        .gap(12.0)
        .child(top_row)
        .child(build_kpi_strip(state, theme, s))
        .child(build_throughput_card(state, theme, s, 155.0))
        .child(build_egress_card(state, theme, s))
        .child(build_style_picker_section(state, theme, s))
}

fn build_focus_minimal_layout(state: &HacAppState, theme: &HacTheme, s: &'static UiStrings) -> El {
    let t = &theme.tokens;
    let running = state.is_running();
    let active_name = state
        .active_profile()
        .map(|p| p.name.as_str())
        .unwrap_or(s.no_node_selected);
    let mode_idx = outbound_mode_index(&state.settings.outbound_mode);
    let mode_labels = [s.mode_rule, s.mode_global, s.mode_direct];

    let zen_hero = prism_card_padded(
        theme,
        24.0,
        vec![
            col()
                .w_full()
                .center()
                .gap(12.0)
                .child(core_status_badge(state, theme, s))
                .child(
                    text(active_name.to_string())
                        .font(type_::TITLE)
                        .color(t.text)
                        .single_line(),
                )
                .child(
                    text(if running {
                        format!(
                            "↓ {}   ·   ↑ {}   ·   {}",
                            format_speed(state.stats.downlink_rate.max(0) as u64),
                            format_speed(state.stats.uplink_rate.max(0) as u64),
                            format_duration_ms(elapsed_connected_ms(state))
                        )
                    } else {
                        s.tap_to_connect.to_string()
                    })
                    .font(theme.kit.ty.mono)
                    .color(t.text_muted)
                    .single_line(),
                )
                .child(hero_connect_button(state, theme, s, "dash-focus-connect"))
                .child(el().w(340.0).child(segmented_control(
                    theme,
                    "dash-focus-mode-seg",
                    &mode_labels,
                    mode_idx,
                    true,
                    |st: &mut HacAppState, idx: usize, _| {
                        st.dispatch(AppCommand::SetOutboundMode(
                            outbound_mode_code(idx).to_string(),
                        ));
                    },
                ))),
        ],
    );

    let quick_bar = prism_card_padded(
        theme,
        12.0,
        vec![
            row()
                .w_full()
                .flex_wrap()
                .center_y()
                .justify_between()
                .gap(10.0)
                .child(
                    row()
                        .center_y()
                        .gap(8.0)
                        .child(compact_button(
                            theme,
                            "dash-focus-sysproxy",
                            format!(
                                "{}: {}",
                                s.system_proxy,
                                if state.settings.system_proxy_enabled {
                                    "ON"
                                } else {
                                    s.off_label
                                }
                            ),
                            if state.settings.system_proxy_enabled {
                                ButtonVariant::Contrast
                            } else {
                                ButtonVariant::Neutral
                            },
                            false,
                            |st: &mut HacAppState| st.dispatch(AppCommand::ToggleSystemProxy),
                        ))
                        .child(compact_button(
                            theme,
                            "dash-focus-tun",
                            format!(
                                "{}: {}",
                                s.tun_mode,
                                if state.settings.tun_enabled {
                                    "ON"
                                } else {
                                    s.off_label
                                }
                            ),
                            if state.settings.tun_enabled {
                                ButtonVariant::Contrast
                            } else {
                                ButtonVariant::Neutral
                            },
                            false,
                            |st: &mut HacAppState| st.dispatch(AppCommand::ToggleTun),
                        )),
                )
                .child(ghost_button(
                    theme,
                    "dash-focus-proxies",
                    s.nav_proxies,
                    |st: &mut HacAppState| st.navigate(NavPage::Proxies),
                )),
        ],
    );

    col()
        .key("dash-layout-focus")
        .w_full()
        .gap(12.0)
        .child(zen_hero)
        .child(quick_bar)
        .child(build_egress_card(state, theme, s))
        .child(build_style_picker_section(state, theme, s))
}

fn build_compact_layout(
    state: &HacAppState,
    theme: &HacTheme,
    s: &'static UiStrings,
    wide: bool,
) -> El {
    let t = &theme.tokens;
    let running = state.is_running();
    let active_name = state
        .active_profile()
        .map(|p| p.name.as_str())
        .unwrap_or(s.no_node_selected);

    let status_strip = prism_card_padded(
        theme,
        12.0,
        vec![
            row()
                .w_full()
                .flex_wrap()
                .center_y()
                .justify_between()
                .gap(10.0)
                .child(
                    row()
                        .center_y()
                        .gap(8.0)
                        .child(status_dot(
                            if running { t.green } else { t.text_faint },
                            9.0,
                        ))
                        .child(
                            text(active_name.to_string())
                                .font(theme.kit.ty.body_medium)
                                .color(t.text)
                                .single_line(),
                        )
                        .child(core_status_badge(state, theme, s))
                        .child(
                            text(format!(
                                "↓ {} · ↑ {}",
                                format_speed(state.stats.downlink_rate.max(0) as u64),
                                format_speed(state.stats.uplink_rate.max(0) as u64),
                            ))
                            .font(theme.kit.ty.mono)
                            .color(t.text_muted)
                            .single_line(),
                        ),
                )
                .child(hero_connect_button(state, theme, s, "dash-compact-connect")),
        ],
    );

    let split_body = if wide {
        row()
            .w_full()
            .gap(10.0)
            .child(
                col()
                    .grow(1.25)
                    .shrink()
                    .min_w(320.0)
                    .child(build_throughput_card(state, theme, s, 118.0)),
            )
            .child(
                col()
                    .grow(1.0)
                    .shrink()
                    .min_w(260.0)
                    .gap(10.0)
                    .child(build_quick_toggles_card(state, theme, s))
                    .child(build_egress_card(state, theme, s)),
            )
    } else {
        col()
            .w_full()
            .gap(10.0)
            .child(build_throughput_card(state, theme, s, 118.0))
            .child(build_quick_toggles_card(state, theme, s))
            .child(build_egress_card(state, theme, s))
    };

    col()
        .key("dash-layout-compact")
        .w_full()
        .gap(10.0)
        .child(status_strip)
        .child(build_kpi_strip(state, theme, s))
        .child(split_body)
        .child(build_style_picker_section(state, theme, s))
}

pub fn view_dashboard(
    state: &HacAppState,
    theme: &HacTheme,
    s: &'static UiStrings,
    cx: &mut Cx<HacAppState>,
    _layer: &mut Vec<El>,
) -> El {
    let win_w = cx.window_width();
    let sidebar_w = if state.sidebar_collapsed { 64.0 } else { 224.0 };
    let wide = (win_w - sidebar_w) >= 820.0;

    let style_labels = [
        s.dashboard_style_landmark,
        s.dashboard_style_classic,
        s.dashboard_style_focus,
        s.dashboard_style_compact,
    ];
    let style_idx = match state.dashboard_style {
        DashboardStyle::Landmark => 0,
        DashboardStyle::Classic => 1,
        DashboardStyle::Focus => 2,
        DashboardStyle::Compact => 3,
    };

    let mut header_actions = vec![segmented_control(
        theme,
        "dash-style-header-seg",
        &style_labels,
        style_idx,
        false,
        |st: &mut HacAppState, idx: usize, _| {
            let next = match idx {
                1 => DashboardStyle::Classic,
                2 => DashboardStyle::Focus,
                3 => DashboardStyle::Compact,
                _ => DashboardStyle::Landmark,
            };
            apply_dashboard_style(st, next);
        },
    )];

    if state.singbox_dashboard_url().is_some() {
        header_actions.push(pill_button(
            theme,
            "dash-header-sb-dash",
            s.sb_dash_open_browser,
            false,
            false,
            |st: &mut HacAppState| st.dispatch(AppCommand::OpenSingBoxDashboard),
        ));
    }

    let subtitle = active_group_name(state).or_else(|| {
        state
            .active_profile()
            .map(|p| p.name.as_str())
            .filter(|n| !n.trim().is_empty())
    });
    let header = page_header(theme, s.nav_dashboard, subtitle, header_actions);

    let notices = build_notices(state, theme, s);
    let body = match state.dashboard_style {
        DashboardStyle::Landmark => build_landmark_layout(state, theme, s, wide),
        DashboardStyle::Classic => build_classic_bento_layout(state, theme, s, wide),
        DashboardStyle::Focus => build_focus_minimal_layout(state, theme, s),
        DashboardStyle::Compact => build_compact_layout(state, theme, s, wide),
    };

    let mut page = col().w_full().gap(12.0).child(header);
    for notice in notices {
        page = page.child(notice);
    }
    page.child(body)
}
