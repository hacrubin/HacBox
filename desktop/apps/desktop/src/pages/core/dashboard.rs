//! Dashboard screen: 1:1 Electron Prism rebuild of all 4 authentic HacBox layouts
//! (`Landmark`, `Classic`, `Focus`, `Compact`) with panoramic SVG landmarks, multi-color vector
//! country flags, `HeroPowerCapsule` & `HeroConnectOrb`, live `LineChart`, Egress IP inspector,
//! Quick Toggles (System Proxy takeover detection + reclaim, TUN privilege badge, Windows-only
//! WinBridge, Outbound Mode), and runtime notice banners.
//!
//! Zero Unicode/ASCII fake icons; 100% `CpuFirst::Only` safe.

use std::time::{SystemTime, UNIX_EPOCH};

use hacbox_core_client::{
    CoreState, SystemProxyCheck, WinBridgeState, resolve_win_bridge_runtime_state,
};
use hacbox_platform::PlatformKind;
use hacbox_ui::{
    AlertTone, HacGlyph, HacTheme, PrismButtonSize, PrismButtonVariant, ProxyHealthBadge,
    SegmentOption, StatusTone, ThroughputChartSpec, UiStrings, country_flag_svg, format_bytes,
    format_duration_ms, format_latency_ms, format_speed, hac_icon, hairline_divider,
    hero_connect_orb, hero_power_capsule, infer_country_code_from_node_name, inline_alert_banner,
    latency_colors, latency_pill, mask_ip, panoramic_landmark_art, prism_grouped_card,
    prism_pill_button, prism_segmented_control, prism_switch, protocol_color_badge,
    protocol_short_tag, pulsing_status_dot, throughput_line_chart, tiny_tag_pill,
};
use hacbox_updater::DesktopUpdatePhase;
use rune::{Color, Cursor, Cx, El, Tx, col, el, row, text};

use super::micro_icon_button;
use crate::app_state::{ActiveModal, DashboardStyle, HacAppState, NavPage};
use crate::commands::AppCommand;

fn status_dot_and_label(
    state: &HacAppState,
    theme: &HacTheme,
    s: &'static UiStrings,
) -> (Color, &'static str) {
    let t = &theme.tokens;
    match state.status.state {
        CoreState::Running => (t.green, s.status_connected),
        CoreState::Starting => (t.primary, s.status_connecting),
        CoreState::Stopping => (t.amber, s.status_disconnecting),
        CoreState::Stopped => (t.text_faint, s.status_disconnected),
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

fn intake_summary_label(state: &HacAppState, s: &'static UiStrings) -> String {
    if state
        .settings
        .outbound_mode
        .trim()
        .eq_ignore_ascii_case("DIRECT")
    {
        return s.mode_direct.to_string();
    }
    let mut parts = Vec::new();
    if state.settings.tun_enabled {
        parts.push("TUN");
    } else if state.platform == PlatformKind::Windows && state.settings.win_bridge_enabled {
        parts.push("WinBridge");
    }
    if state.settings.system_proxy_enabled {
        parts.push(s.system_proxy);
    }
    if parts.is_empty() {
        let port = if state.status.mixed_port > 0 {
            state.status.mixed_port
        } else {
            state.settings.mixed_port.max(7890)
        };
        format!(":{port}")
    } else {
        parts.join(" + ")
    }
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

fn is_direct_mode(state: &HacAppState) -> bool {
    state
        .settings
        .outbound_mode
        .trim()
        .eq_ignore_ascii_case("DIRECT")
}

fn is_transitioning(state: &HacAppState) -> bool {
    matches!(
        state.status.state,
        CoreState::Starting | CoreState::Stopping
    )
}

fn build_notices(state: &HacAppState, theme: &HacTheme, s: &'static UiStrings) -> Vec<El> {
    let mut notices = Vec::new();

    if let Some(err) = state.core_error.as_deref().filter(|m| !m.trim().is_empty()) {
        notices.push(inline_alert_banner(
            theme,
            AlertTone::Danger,
            Some("Core"),
            err.to_string(),
            Some(prism_pill_button(
                theme,
                "dash-reconnect-core",
                s.refresh,
                Some(HacGlyph::Sync),
                PrismButtonVariant::Danger,
                PrismButtonSize::Sm,
                false,
                |st: &mut HacAppState| st.dispatch(AppCommand::ReconnectCore),
            )),
        ));
    }

    // System proxy external takeover banner with one-click reclaim (keeps `dash-reclaim-sysproxy` key)
    if state.sys_proxy_status == SystemProxyCheck::External {
        notices.push(inline_alert_banner(
            theme,
            AlertTone::Warning,
            Some(s.system_proxy),
            s.proxy_external_tag,
            Some(prism_pill_button(
                theme,
                "dash-reclaim-sysproxy",
                s.refresh,
                Some(HacGlyph::Sync),
                PrismButtonVariant::Primary,
                PrismButtonSize::Sm,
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
            Some(prism_pill_button(
                theme,
                "dash-retry-sysproxy",
                s.refresh,
                Some(HacGlyph::Sync),
                PrismButtonVariant::Danger,
                PrismButtonSize::Sm,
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
                    Some(prism_pill_button(
                        theme,
                        "dash-open-winbridge",
                        s.nav_win_bridge,
                        Some(HacGlyph::Bolt),
                        PrismButtonVariant::Secondary,
                        PrismButtonSize::Sm,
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
            Some(prism_pill_button(
                theme,
                "dash-install-service",
                install_label,
                Some(HacGlyph::Key),
                PrismButtonVariant::Primary,
                PrismButtonSize::Sm,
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
                    .child(prism_pill_button(
                        theme,
                        "dash-update-details",
                        s.startup_update_notes_label,
                        Some(HacGlyph::Info),
                        PrismButtonVariant::Secondary,
                        PrismButtonSize::Sm,
                        false,
                        |st: &mut HacAppState| {
                            st.modal = ActiveModal::StartupUpdate;
                        },
                    ))
                    .child(prism_pill_button(
                        theme,
                        "dash-open-updates",
                        s.nav_updates,
                        Some(HacGlyph::Update),
                        PrismButtonVariant::Primary,
                        PrismButtonSize::Sm,
                        false,
                        |st: &mut HacAppState| st.navigate(NavPage::Updates),
                    )),
            ),
        ));
    }

    notices
}

/// 1:1 Electron Landmark/Compact `36pt`-tall pill Connect / Disconnect button.
fn landmark_connect_pill(
    state: &HacAppState,
    theme: &HacTheme,
    s: &'static UiStrings,
    key: &str,
) -> El {
    let t = &theme.tokens;
    let running = state.is_running();
    let busy = is_transitioning(state);
    let label = match state.status.state {
        CoreState::Running => s.dashboard_action_disconnect,
        CoreState::Starting => s.status_connecting,
        CoreState::Stopping => s.status_disconnecting,
        CoreState::Stopped => s.dashboard_action_connect,
    };

    let (bg, fg, icon_color, border) = if running || busy {
        (
            t.card,
            t.text,
            t.primary,
            if theme.is_dark() {
                Color::WHITE.alpha(0.10)
            } else {
                t.primary.alpha(0.18)
            },
        )
    } else {
        (t.primary, t.on_primary, t.on_primary, Color::TRANSPARENT)
    };

    let glyph = if running {
        HacGlyph::Stop
    } else {
        HacGlyph::Play
    };

    let mut btn = row()
        .key(key)
        .role("button")
        .label(label)
        .h(36.0)
        .px(16.0)
        .gap(7.0)
        .center()
        .radius(t.radii.pill)
        .fill(bg)
        .border(1.0, border)
        .child(hac_icon(glyph, 12.0, icon_color, true))
        .child(
            text(label)
                .font(theme.ty.body_medium)
                .color(fg)
                .single_line(),
        );

    if running && !theme.is_dark() {
        btn = btn.box_shadow(t.shadows.segment_thumb);
    }

    if busy {
        btn.disabled(true).opacity(0.65)
    } else {
        let interactive = btn.focusable(true).cursor(Cursor::Pointer);
        let interactive = if running {
            interactive.hover_fill(t.hover).press_fill(t.pressed)
        } else {
            interactive.hover_brightness(0.92)
        };
        interactive.on_press(|st: &mut HacAppState| st.dispatch(AppCommand::ToggleConnect))
    }
}

/// Compact inline Egress IP control used inside the Landmark telemetry dock, Focus sanctuary footer,
/// Classic hero footer, and Compact inspector.
fn build_inline_egress(
    state: &HacAppState,
    theme: &HacTheme,
    s: &'static UiStrings,
    compact: bool,
) -> El {
    let t = &theme.tokens;
    let outbound_tag = if is_direct_mode(state) {
        "direct".to_string()
    } else {
        "proxy".to_string()
    };

    let refresh_btn = micro_icon_button(
        theme,
        "dash-egress-refresh",
        HacGlyph::Sync,
        s.refresh,
        false,
        state.egress_loading,
        move |st: &mut HacAppState| {
            st.dispatch(AppCommand::InspectEgress {
                outbound_tag: outbound_tag.clone(),
            });
        },
    );

    if let Some(ref info) = state.egress_ip {
        let shown_ip = if state.dashboard_ip_revealed {
            info.ip.clone()
        } else {
            mask_ip(&info.ip)
        };
        let ip_for_copy = info.ip.clone();
        let loc = match (info.country.trim(), info.city.trim()) {
            ("", "") => info.org.trim().to_string(),
            (c, "") => c.to_string(),
            ("", ci) => ci.to_string(),
            (c, ci) => format!("{c} · {ci}"),
        };

        let reveal_btn = micro_icon_button(
            theme,
            "dash-egress-reveal",
            if state.dashboard_ip_revealed {
                HacGlyph::EyeOff
            } else {
                HacGlyph::Eye
            },
            s.egress_ip,
            false,
            false,
            |st: &mut HacAppState| {
                st.dashboard_ip_revealed = !st.dashboard_ip_revealed;
            },
        );
        let copy_btn = micro_icon_button(
            theme,
            "dash-egress-copy",
            HacGlyph::Copy,
            s.copy_ip,
            false,
            info.ip.trim().is_empty(),
            move |st: &mut HacAppState, tx: &mut Tx| {
                st.copy_text_with_toast(tx, ip_for_copy.clone());
            },
        );

        row()
            .w_full()
            .center_y()
            .justify_between()
            .gap(8.0)
            .child(
                row()
                    .grow(1.0)
                    .shrink()
                    .min_w(0.0)
                    .center_y()
                    .gap(9.0)
                    .child(country_flag_svg(
                        theme,
                        &info.country_code,
                        if compact { 24.0 } else { 30.0 },
                        if compact { 16.0 } else { 20.0 },
                    ))
                    .child(
                        col()
                            .grow(1.0)
                            .shrink()
                            .min_w(0.0)
                            .gap(1.0)
                            .child(
                                row()
                                    .center_y()
                                    .gap(6.0)
                                    .child(
                                        text(shown_ip)
                                            .font(theme.ty.mono)
                                            .color(t.text)
                                            .single_line(),
                                    )
                                    .child(tiny_tag_pill(
                                        theme,
                                        if info.is_direct {
                                            s.egress_direct
                                        } else {
                                            s.egress_proxy
                                        },
                                        (!info.is_direct).then_some(t.primary),
                                    )),
                            )
                            .child(
                                text(if loc.is_empty() {
                                    "--".to_string()
                                } else {
                                    loc
                                })
                                .font(theme.ty.micro)
                                .color(t.text_muted)
                                .truncate(),
                            ),
                    ),
            )
            .child(
                row()
                    .center_y()
                    .gap(2.0)
                    .child(reveal_btn)
                    .child(copy_btn)
                    .child(refresh_btn),
            )
    } else {
        row()
            .w_full()
            .center_y()
            .justify_between()
            .gap(8.0)
            .child(
                row()
                    .center_y()
                    .gap(8.0)
                    .child(hac_icon(HacGlyph::Proxies, 16.0, t.text_faint, false))
                    .child(
                        col()
                            .gap(1.0)
                            .child(
                                text(s.egress_ip)
                                    .font(theme.ty.micro)
                                    .color(t.text_muted)
                                    .single_line(),
                            )
                            .child(
                                text(if state.egress_loading {
                                    s.egress_detecting
                                } else {
                                    s.egress_tap_to_retry
                                })
                                .font(theme.ty.caption)
                                .color(t.text_faint)
                                .single_line(),
                            ),
                    ),
            )
            .child(refresh_btn)
    }
}

/// 1:1 Electron `DesktopIntakeControlRow`: `14pt` radius inset row with `28×28` tinted SVG icon well,
/// title, optional semantic status pill, and `prism_switch`.
#[allow(clippy::too_many_arguments)]
fn intake_control_row<M>(
    theme: &HacTheme,
    switch_key: &str,
    glyph: HacGlyph,
    title: &str,
    badge: Option<(&str, StatusTone)>,
    checked: bool,
    disabled: bool,
    on_toggle: impl rune::IntoPressHandler<M>,
) -> El {
    let t = &theme.tokens;
    let active_tint = checked && !disabled;

    let icon_well = el()
        .size(28.0, 28.0)
        .radius(9.0)
        .continuous_corners()
        .fill(if active_tint { t.primary_soft } else { t.card })
        .center()
        .child(hac_icon(
            glyph,
            15.0,
            if active_tint { t.primary } else { t.text_muted },
            active_tint,
        ))
        .a11y_hidden();

    let mut label_col = row()
        .grow(1.0)
        .shrink()
        .min_w(0.0)
        .center_y()
        .gap(8.0)
        .child(
            text(title)
                .font(theme.ty.body_medium)
                .color(if disabled { t.text_faint } else { t.text })
                .single_line(),
        );
    if let Some((tag, tone)) = badge {
        label_col = label_col.child(tiny_tag_pill(
            theme,
            tag,
            (!matches!(tone, StatusTone::Neutral)).then(|| tone.accent_color(theme)),
        ));
    }

    row()
        .w_full()
        .px(12.0)
        .py(9.0)
        .gap(10.0)
        .center_y()
        .justify_between()
        .radius(14.0)
        .continuous_corners()
        .fill(t.block)
        .child(icon_well)
        .child(label_col)
        .child(prism_switch(
            theme, switch_key, title, checked, disabled, on_toggle,
        ))
}

fn build_intake_rows(state: &HacAppState, theme: &HacTheme, s: &'static UiStrings) -> Vec<El> {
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
    let sys_badge = s.system_proxy_badge(sys_badge_state).map(|label| {
        let tone = match sys_badge_state {
            ProxyHealthBadge::ExternalTakeover | ProxyHealthBadge::WaitingNetwork => {
                StatusTone::Warning
            }
            ProxyHealthBadge::Failed => StatusTone::Danger,
            ProxyHealthBadge::Checking => StatusTone::Info,
            ProxyHealthBadge::Ok => StatusTone::Neutral,
        };
        (label, tone)
    });

    let mut rows = vec![intake_control_row(
        theme,
        "dash-toggle-sysproxy",
        HacGlyph::LocalProxy,
        s.system_proxy,
        sys_badge,
        state.settings.system_proxy_enabled,
        false,
        |st: &mut HacAppState| st.dispatch(AppCommand::ToggleSystemProxy),
    )];

    let tun_tag = if state.privilege.tun_ready {
        (s.tun_ready_tag, StatusTone::Success)
    } else {
        (s.tun_need_auth_tag, StatusTone::Warning)
    };
    rows.push(intake_control_row(
        theme,
        "dash-toggle-tun",
        HacGlyph::Route,
        s.tun_mode,
        Some(tun_tag),
        state.settings.tun_enabled,
        false,
        |st: &mut HacAppState| st.dispatch(AppCommand::ToggleTun),
    ));

    if state.platform == PlatformKind::Windows {
        let wb_state = resolve_win_bridge_runtime_state(Some(&state.status), Some(&state.settings));
        let wb_badge = match wb_state {
            WinBridgeState::Active => Some((s.win_bridge_ready_tag, StatusTone::Success)),
            WinBridgeState::Standby => Some((s.win_bridge_standby_tag, StatusTone::Neutral)),
            WinBridgeState::WaitingNetwork => Some((s.win_bridge_waiting_tag, StatusTone::Warning)),
            WinBridgeState::Recovering => Some((s.win_bridge_recovering_tag, StatusTone::Info)),
            WinBridgeState::Failed => Some((s.win_bridge_failed_tag, StatusTone::Danger)),
            WinBridgeState::Off => {
                if !state.privilege.win_bridge_available {
                    Some((s.win_bridge_missing_tag, StatusTone::Warning))
                } else {
                    None
                }
            }
        };
        rows.push(intake_control_row(
            theme,
            "dash-toggle-winbridge",
            HacGlyph::Bolt,
            s.win_bridge_mode,
            wb_badge,
            state.settings.win_bridge_enabled,
            state.settings.tun_enabled,
            |st: &mut HacAppState| st.dispatch(AppCommand::ToggleWinBridge),
        ));
    }

    rows
}

fn build_outbound_and_intake_card(
    state: &HacAppState,
    theme: &HacTheme,
    s: &'static UiStrings,
) -> El {
    let t = &theme.tokens;
    let mode_idx = outbound_mode_index(&state.settings.outbound_mode);
    let options = [
        SegmentOption::new(s.mode_rule),
        SegmentOption::new(s.mode_global),
        SegmentOption::new(s.mode_direct),
    ];

    let header = text(s.outbound_mode)
        .font(theme.ty.row_title_medium)
        .color(t.text)
        .truncate();

    let seg = prism_segmented_control(
        theme,
        "dash-outbound-mode-seg",
        &options,
        mode_idx,
        true,
        |st: &mut HacAppState, idx: usize| {
            st.dispatch(AppCommand::SetOutboundMode(
                outbound_mode_code(idx).to_string(),
            ));
        },
    );

    let intake_stack = col()
        .w_full()
        .gap(7.0)
        .children(build_intake_rows(state, theme, s));

    prism_grouped_card(
        theme,
        false,
        vec![
            col()
                .w_full()
                .padding(16.0)
                .gap(12.0)
                .child(col().w_full().gap(8.0).child(header).child(seg))
                .child(hairline_divider(theme))
                .child(intake_stack),
        ],
    )
}

/// 1:1 Electron Live Throughput Card (`radius: 24`, `p: 20`) with speed readout, smooth Bezier
/// `throughput_line_chart`, divider, and crisp 4-column compact telemetry footer.
fn build_throughput_and_footer_card(
    state: &HacAppState,
    theme: &HacTheme,
    s: &'static UiStrings,
    chart_height: f32,
) -> El {
    let t = &theme.tokens;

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
    while down.len() < 2 {
        down.push(0.0);
    }
    while up.len() < 2 {
        up.push(0.0);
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
        label: s.network_speed,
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

    let header = row()
        .w_full()
        .flex_wrap()
        .center_y()
        .justify_between()
        .gap(8.0)
        .child(
            row()
                .center_y()
                .gap(7.0)
                .child(hac_icon(HacGlyph::Speed, 16.0, t.primary, false))
                .child(
                    text(s.network_speed)
                        .font(theme.ty.row_title_medium)
                        .color(t.text)
                        .single_line(),
                ),
        )
        .child(
            row()
                .center_y()
                .gap(12.0)
                .child(
                    row()
                        .center_y()
                        .gap(4.0)
                        .child(hac_icon(HacGlyph::ArrowDown, 12.0, t.primary, false))
                        .child(
                            text(format_speed(state.stats.downlink_rate.max(0) as u64))
                                .font(theme.ty.mono)
                                .color(t.primary)
                                .single_line(),
                        ),
                )
                .child(
                    row()
                        .center_y()
                        .gap(4.0)
                        .child(hac_icon(HacGlyph::ArrowUp, 12.0, t.text_muted, false))
                        .child(
                            text(format_speed(state.stats.uplink_rate.max(0) as u64))
                                .font(theme.ty.mono)
                                .color(t.text_muted)
                                .single_line(),
                        ),
                ),
        );

    let total_session = state
        .stats
        .downlink_total
        .max(0)
        .saturating_add(state.stats.uplink_total.max(0)) as u64;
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

    let footer_item = |label: &str, value: String, accent: Option<Color>| {
        col()
            .grow(1.0)
            .shrink()
            .min_w(88.0)
            .gap(2.0)
            .child(
                text(label)
                    .font(theme.ty.micro)
                    .color(t.text_muted)
                    .single_line(),
            )
            .child(
                text(value)
                    .font(theme.ty.mono)
                    .color(accent.unwrap_or(t.text))
                    .single_line(),
            )
    };

    let conns_item = col()
        .key("dash-kpi-connections")
        .role("button")
        .label(s.active_connections)
        .focusable(true)
        .cursor(Cursor::Pointer)
        .grow(1.0)
        .shrink()
        .min_w(88.0)
        .gap(2.0)
        .px(6.0)
        .py(3.0)
        .radius(8.0)
        .hover_fill(t.hover)
        .on_press(|st: &mut HacAppState| st.navigate(NavPage::Connections))
        .child(
            text(s.active_connections)
                .font(theme.ty.micro)
                .color(t.text_muted)
                .single_line(),
        )
        .child(
            text(state.stats.active_connections.max(0).to_string())
                .font(theme.ty.mono)
                .color(t.primary)
                .single_line(),
        );

    let footer = row()
        .w_full()
        .flex_wrap()
        .center_y()
        .gap(12.0)
        .child(footer_item(
            s.session_traffic,
            format_bytes(total_session),
            None,
        ))
        .child(conns_item)
        .child(footer_item(s.core_memory, mem_value, None))
        .child(footer_item(s.local_proxy, format!(":{port}"), None));

    prism_grouped_card(
        theme,
        false,
        vec![
            col()
                .w_full()
                .padding(16.0)
                .gap(12.0)
                .child(header)
                .child(chart)
                .child(hairline_divider(theme))
                .child(footer),
        ],
    )
}

fn build_active_node_selector_card(
    state: &HacAppState,
    theme: &HacTheme,
    s: &'static UiStrings,
) -> El {
    let t = &theme.tokens;
    if is_direct_mode(state) {
        return row()
            .key("dash-direct-proxies")
            .role("button")
            .label(s.mode_direct)
            .focusable(true)
            .cursor(Cursor::Pointer)
            .w_full()
            .px(14.0)
            .py(12.0)
            .gap(10.0)
            .center_y()
            .justify_between()
            .radius(16.0)
            .continuous_corners()
            .fill(t.block)
            .hover_fill(t.hover)
            .on_press(|st: &mut HacAppState| st.navigate(NavPage::Proxies))
            .child(
                row()
                    .center_y()
                    .gap(8.0)
                    .child(tiny_tag_pill(theme, s.mode_direct, Some(t.green)))
                    .child(
                        text(s.direct_mode_active_hint)
                            .font(theme.ty.caption)
                            .color(t.text_muted)
                            .single_line(),
                    ),
            )
            .child(hac_icon(HacGlyph::ChevronRight, 15.0, t.text_faint, false));
    }

    let Some(profile) = state.active_profile() else {
        return row()
            .key("dash-select-node-empty")
            .role("button")
            .label(s.no_node_selected)
            .focusable(true)
            .cursor(Cursor::Pointer)
            .w_full()
            .px(14.0)
            .py(12.0)
            .gap(10.0)
            .center_y()
            .justify_between()
            .radius(16.0)
            .continuous_corners()
            .fill(t.block)
            .hover_fill(t.hover)
            .on_press(|st: &mut HacAppState| st.navigate(NavPage::Proxies))
            .child(
                col()
                    .grow(1.0)
                    .shrink()
                    .min_w(0.0)
                    .gap(2.0)
                    .child(
                        text(s.no_node_selected)
                            .font(theme.ty.row_title_medium)
                            .color(t.text)
                            .single_line(),
                    )
                    .child(
                        text(s.no_node_selected_hint)
                            .font(theme.ty.caption)
                            .color(t.text_muted)
                            .single_line(),
                    ),
            )
            .child(hac_icon(HacGlyph::ChevronRight, 15.0, t.text_faint, false));
    };

    let pid = profile.id;
    let cc = infer_country_code_from_node_name(&profile.name).unwrap_or("--");
    let group_label = active_group_name(state).unwrap_or("");
    let testing = state.testing_profile_ids.contains(&pid);

    row()
        .w_full()
        .px(14.0)
        .py(11.0)
        .gap(10.0)
        .center_y()
        .justify_between()
        .radius(16.0)
        .continuous_corners()
        .fill(t.block)
        .child(
            row()
                .key("dash-switch-node")
                .role("button")
                .label(profile.name.clone())
                .focusable(true)
                .cursor(Cursor::Pointer)
                .grow(1.0)
                .shrink()
                .min_w(0.0)
                .center_y()
                .gap(10.0)
                .on_press(|st: &mut HacAppState| st.navigate(NavPage::Proxies))
                .child(country_flag_svg(theme, cc, 28.0, 19.0))
                .child(
                    col()
                        .grow(1.0)
                        .shrink()
                        .min_w(0.0)
                        .gap(2.0)
                        .child(
                            text(profile.name.clone())
                                .font(theme.ty.row_title_medium)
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
                                        group_label.to_string()
                                    })
                                    .font(theme.ty.micro)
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
                .child(hac_icon(HacGlyph::ChevronRight, 15.0, t.text_faint, false)),
        )
}

// ============================================================================
// Style 1 (Default): LANDMARK — Panoramic Skyline Hero + 1.45:1 Bento Workspace
// ============================================================================

fn build_landmark_layout(
    state: &HacAppState,
    theme: &HacTheme,
    s: &'static UiStrings,
    wide: bool,
) -> El {
    let t = &theme.tokens;
    let cc = resolved_country_code(state);
    let running = state.is_running();
    let (dot_color, status_text) = status_dot_and_label(state, theme, s);

    let active_profile = state.active_profile();
    let headline = if is_direct_mode(state) {
        s.mode_direct
    } else {
        active_profile
            .map(|p| p.name.as_str())
            .filter(|n| !n.trim().is_empty())
            .unwrap_or(s.no_node_selected)
    };
    let protocol_short = if is_direct_mode(state) {
        s.mode_direct.to_string()
    } else {
        active_profile
            .map(|p| protocol_short_tag(&p.protocol))
            .unwrap_or_else(|| "--".to_string())
    };

    let (sky_top, sky_bot) = match (theme.is_dark(), running) {
        (true, true) => (t.primary.alpha(0.20), t.primary.alpha(0.08)),
        (true, false) => (t.primary.alpha(0.09), t.primary.alpha(0.03)),
        (false, true) => (t.primary.alpha(0.14), t.primary.alpha(0.05)),
        (false, false) => (t.primary.alpha(0.06), t.primary.alpha(0.02)),
    };

    let mut status_sub = row().center_y().gap(10.0).child(
        row()
            .center_y()
            .gap(6.0)
            .child(pulsing_status_dot(dot_color, running))
            .child(
                text(status_text)
                    .font(theme.ty.caption_medium)
                    .color(t.text_muted)
                    .single_line(),
            ),
    );
    if !is_direct_mode(state)
        && let Some(p) = active_profile
    {
        let pid = p.id;
        let testing = state.testing_profile_ids.contains(&pid);
        let (lat_fg, _) = latency_colors(t, p.latency_ms);
        let lat_txt = if testing {
            "…".to_string()
        } else {
            format_latency_ms(p.latency_ms, s.timeout)
        };
        status_sub = status_sub.child(
            el().key(format!("dash-active-ping-{pid}"))
                .role("button")
                .label(s.test_latency)
                .focusable(true)
                .cursor(Cursor::Pointer)
                .px(6.0)
                .py(2.0)
                .radius(7.0)
                .hover_fill(t.hover)
                .on_press(move |st: &mut HacAppState| {
                    st.testing_profile_ids.insert(pid);
                    st.dispatch(AppCommand::TestNode(pid));
                })
                .child(
                    text(lat_txt)
                        .font(theme.ty.mono_sm)
                        .color(if testing { t.text_faint } else { lat_fg })
                        .single_line(),
                ),
        );
    }

    let hero_header = row()
        .w_full()
        .px(22.0)
        .pt(14.0)
        .pb(2.0)
        .center_y()
        .justify_between()
        .gap(16.0)
        .child(
            col()
                .grow(1.0)
                .shrink()
                .min_w(0.0)
                .gap(4.0)
                .child(
                    row()
                        .key("dash-landmark-node-btn")
                        .role("button")
                        .label(headline)
                        .focusable(true)
                        .cursor(Cursor::Pointer)
                        .center_y()
                        .gap(6.0)
                        .on_press(|st: &mut HacAppState| st.navigate(NavPage::Proxies))
                        .child(
                            text(headline)
                                .font(theme.ty.hero_title)
                                .color(t.text)
                                .truncate(),
                        )
                        .child(hac_icon(HacGlyph::ChevronRight, 16.0, t.text_muted, false)),
                )
                .child(status_sub),
        )
        .child(landmark_connect_pill(
            state,
            theme,
            s,
            "dash-landmark-connect",
        ));

    // Integrated lower telemetry dock (4 balanced columns separated by subtle vertical hairlines)
    let duration_val = if running {
        format_duration_ms(elapsed_connected_ms(state))
    } else {
        "--:--".to_string()
    };
    let dock_cell = |label: &str, value: String, mono: bool, grow: f32, border_left: bool| {
        let mut cell = col()
            .grow(grow)
            .shrink()
            .min_w(90.0)
            .gap(2.0)
            .child(
                text(label)
                    .font(theme.ty.micro)
                    .color(t.text_muted)
                    .single_line(),
            )
            .child(
                text(value)
                    .font(if mono {
                        theme.ty.mono
                    } else {
                        theme.ty.row_title_medium
                    })
                    .color(t.text)
                    .truncate(),
            );
        if border_left {
            cell = cell.pl(18.0).border_sides([0.0, 0.0, 0.0, 1.0], t.divider);
        }
        cell
    };

    let dock_row = if wide {
        row()
            .w_full()
            .px(22.0)
            .py(11.0)
            .center_y()
            .gap(16.0)
            .child(dock_cell(
                s.dashboard_duration_label,
                duration_val,
                true,
                0.7,
                false,
            ))
            .child(dock_cell(
                s.dashboard_intake_label,
                intake_summary_label(state, s),
                false,
                1.0,
                true,
            ))
            .child(dock_cell(
                s.dashboard_protocol_label,
                protocol_short,
                true,
                0.65,
                true,
            ))
            .child(
                el().grow(1.7)
                    .shrink()
                    .min_w(200.0)
                    .pl(16.0)
                    .border_sides([0.0, 0.0, 0.0, 1.0], t.divider)
                    .child(build_inline_egress(state, theme, s, true)),
            )
    } else {
        col()
            .w_full()
            .px(18.0)
            .py(11.0)
            .gap(10.0)
            .child(
                row()
                    .w_full()
                    .gap(12.0)
                    .child(dock_cell(
                        s.dashboard_duration_label,
                        duration_val,
                        true,
                        1.0,
                        false,
                    ))
                    .child(dock_cell(
                        s.dashboard_intake_label,
                        intake_summary_label(state, s),
                        false,
                        1.0,
                        false,
                    ))
                    .child(dock_cell(
                        s.dashboard_protocol_label,
                        protocol_short,
                        true,
                        0.8,
                        false,
                    )),
            )
            .child(hairline_divider(theme))
            .child(build_inline_egress(state, theme, s, true))
    };

    let hero_card = col()
        .w_full()
        .radius(t.radii.card_hero)
        .continuous_corners()
        .clip_rounded(t.radii.card_hero)
        .fill(t.card)
        .border(1.0, t.card_border)
        .child(
            col()
                .w_full()
                .gradient(sky_top, sky_bot)
                .child(hero_header)
                .child(panoramic_landmark_art(theme, &cc, running, 134.0)),
        )
        .child(
            col()
                .w_full()
                .fill(t.card)
                .border_sides([1.0, 0.0, 0.0, 0.0], t.divider)
                .child(dock_row),
        );

    let left_traffic = build_throughput_and_footer_card(state, theme, s, 126.0);
    let right_controls = build_outbound_and_intake_card(state, theme, s);

    let lower_workspace = if wide {
        row()
            .w_full()
            .gap(14.0)
            .child(col().grow(1.45).shrink().min_w(360.0).child(left_traffic))
            .child(col().grow(1.0).shrink().min_w(280.0).child(right_controls))
    } else {
        col()
            .w_full()
            .gap(14.0)
            .child(left_traffic)
            .child(right_controls)
    };

    col()
        .key("dash-layout-landmark")
        .w_full()
        .gap(14.0)
        .child(hero_card)
        .child(lower_workspace)
}

// ============================================================================
// Style 2: CLASSIC (Bento) — 7:5 Top Split + Intake Strip + Throughput Chart
// ============================================================================

fn build_classic_bento_layout(
    state: &HacAppState,
    theme: &HacTheme,
    s: &'static UiStrings,
    wide: bool,
) -> El {
    let t = &theme.tokens;
    let running = state.is_running();
    let busy = is_transitioning(state);
    let (dot_color, status_text) = status_dot_and_label(state, theme, s);
    let duration_str = if running {
        format_duration_ms(elapsed_connected_ms(state))
    } else {
        "00:00".to_string()
    };

    let hero_left = prism_grouped_card(
        theme,
        false,
        vec![
            col()
                .w_full()
                .padding(22.0)
                .gap(16.0)
                .child(
                    row()
                        .w_full()
                        .center_y()
                        .justify_between()
                        .gap(14.0)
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
                                        .child(pulsing_status_dot(dot_color, running))
                                        .child(
                                            text(status_text)
                                                .font(theme.ty.hero_title)
                                                .color(t.text)
                                                .single_line(),
                                        ),
                                )
                                .child(
                                    text(if running {
                                        format!("{} {duration_str}", s.dashboard_duration_label)
                                    } else {
                                        s.tap_to_connect.to_string()
                                    })
                                    .font(theme.ty.mono)
                                    .color(t.text_muted)
                                    .single_line(),
                                ),
                        )
                        .child(hero_power_capsule(
                            theme,
                            "dash-classic-connect",
                            running,
                            busy,
                            if running {
                                s.dashboard_action_disconnect
                            } else {
                                s.dashboard_action_connect
                            },
                            |st: &mut HacAppState| st.dispatch(AppCommand::ToggleConnect),
                        )),
                )
                .child(hairline_divider(theme))
                .child(build_inline_egress(state, theme, s, false)),
        ],
    );

    let mode_idx = outbound_mode_index(&state.settings.outbound_mode);
    let mode_opts = [
        SegmentOption::new(s.mode_rule),
        SegmentOption::new(s.mode_global),
        SegmentOption::new(s.mode_direct),
    ];
    let hero_right = prism_grouped_card(
        theme,
        false,
        vec![
            col()
                .w_full()
                .padding(20.0)
                .gap(12.0)
                .child(
                    text(s.outbound_mode)
                        .font(theme.ty.row_title_medium)
                        .color(t.text)
                        .truncate(),
                )
                .child(prism_segmented_control(
                    theme,
                    "dash-outbound-mode-seg",
                    &mode_opts,
                    mode_idx,
                    true,
                    |st: &mut HacAppState, idx: usize| {
                        st.dispatch(AppCommand::SetOutboundMode(
                            outbound_mode_code(idx).to_string(),
                        ));
                    },
                ))
                .child(build_active_node_selector_card(state, theme, s)),
        ],
    );

    let top_row = if wide {
        row()
            .w_full()
            .gap(16.0)
            .child(col().grow(7.0).shrink().min_w(320.0).child(hero_left))
            .child(col().grow(5.0).shrink().min_w(280.0).child(hero_right))
    } else {
        col().w_full().gap(16.0).child(hero_left).child(hero_right)
    };

    let intake_strip = row().w_full().flex_wrap().gap(12.0).children(
        build_intake_rows(state, theme, s)
            .into_iter()
            .map(|r| el().grow(1.0).shrink().min_w(210.0).child(r)),
    );

    col()
        .key("dash-layout-classic")
        .w_full()
        .gap(16.0)
        .child(top_row)
        .child(intake_strip)
        .child(build_throughput_and_footer_card(state, theme, s, 134.0))
}

// ============================================================================
// Style 3: FOCUS (Minimal Sanctuary) — 316px Orb Column + Stacked Telemetry
// ============================================================================

fn build_focus_minimal_layout(
    state: &HacAppState,
    theme: &HacTheme,
    s: &'static UiStrings,
    wide: bool,
) -> El {
    let t = &theme.tokens;
    let running = state.is_running();
    let busy = is_transitioning(state);
    let (dot_color, status_text) = status_dot_and_label(state, theme, s);
    let timer_str = if running {
        format_duration_ms(elapsed_connected_ms(state))
    } else {
        "00:00".to_string()
    };

    let sanctuary_card = prism_grouped_card(
        theme,
        false,
        vec![
            col()
                .w_full()
                .padding(24.0)
                .gap(20.0)
                .items_center()
                .child(
                    col()
                        .items_center()
                        .gap(6.0)
                        .child(
                            row()
                                .center_y()
                                .gap(8.0)
                                .child(pulsing_status_dot(dot_color, running))
                                .child(
                                    text(status_text)
                                        .font(theme.ty.row_title_medium)
                                        .color(t.text_muted)
                                        .single_line(),
                                ),
                        )
                        .child(
                            text(timer_str)
                                .font(theme.ty.hero_timer)
                                .color(if running { t.text } else { t.text_faint })
                                .single_line(),
                        ),
                )
                .child(
                    col()
                        .items_center()
                        .gap(10.0)
                        .child(hero_connect_orb(
                            theme,
                            "dash-focus-connect",
                            running,
                            busy,
                            132.0,
                            if running {
                                s.tap_to_disconnect
                            } else {
                                s.tap_to_connect
                            },
                            |st: &mut HacAppState| st.dispatch(AppCommand::ToggleConnect),
                        ))
                        .child(
                            text(if running {
                                s.tap_to_disconnect
                            } else {
                                s.tap_to_connect
                            })
                            .font(theme.ty.caption_medium)
                            .color(t.text_muted)
                            .single_line(),
                        ),
                )
                .child(hairline_divider(theme))
                .child(build_inline_egress(state, theme, s, true)),
        ],
    );

    let mode_idx = outbound_mode_index(&state.settings.outbound_mode);
    let mode_opts = [
        SegmentOption::new(s.mode_rule),
        SegmentOption::new(s.mode_global),
        SegmentOption::new(s.mode_direct),
    ];

    let right_controls = prism_grouped_card(
        theme,
        false,
        vec![
            col()
                .w_full()
                .padding(20.0)
                .gap(14.0)
                .child(build_active_node_selector_card(state, theme, s))
                .child(prism_segmented_control(
                    theme,
                    "dash-focus-mode-seg",
                    &mode_opts,
                    mode_idx,
                    true,
                    |st: &mut HacAppState, idx: usize| {
                        st.dispatch(AppCommand::SetOutboundMode(
                            outbound_mode_code(idx).to_string(),
                        ));
                    },
                ))
                .child(
                    col()
                        .w_full()
                        .gap(8.0)
                        .children(build_intake_rows(state, theme, s)),
                ),
        ],
    );

    let right_col = col()
        .grow(1.0)
        .shrink()
        .min_w(320.0)
        .gap(16.0)
        .child(right_controls)
        .child(build_throughput_and_footer_card(state, theme, s, 148.0));

    if wide {
        row()
            .key("dash-layout-focus")
            .w_full()
            .gap(16.0)
            .child(el().w(316.0).shrink_by(0.0).child(sanctuary_card))
            .child(right_col)
    } else {
        col()
            .key("dash-layout-focus")
            .w_full()
            .gap(16.0)
            .child(sanctuary_card)
            .child(right_col)
    }
}

// ============================================================================
// Style 4: COMPACT — Single Unified Executive Inspector Card
// ============================================================================

fn build_compact_layout(
    state: &HacAppState,
    theme: &HacTheme,
    s: &'static UiStrings,
    wide: bool,
) -> El {
    let t = &theme.tokens;
    let running = state.is_running();
    let (dot_color, _) = status_dot_and_label(state, theme, s);
    let active_profile = state.active_profile();
    let active_name = if is_direct_mode(state) {
        s.mode_direct
    } else {
        active_profile
            .map(|p| p.name.as_str())
            .unwrap_or(s.no_node_selected)
    };
    let cc = resolved_country_code(state);
    let mode_idx = outbound_mode_index(&state.settings.outbound_mode);
    let mode_opts = [
        SegmentOption::new(s.mode_rule),
        SegmentOption::new(s.mode_global),
        SegmentOption::new(s.mode_direct),
    ];

    let mut top_left = row()
        .grow(1.0)
        .shrink()
        .min_w(0.0)
        .center_y()
        .gap(10.0)
        .child(pulsing_status_dot(dot_color, running))
        .child(country_flag_svg(theme, &cc, 24.0, 16.0))
        .child(
            text(active_name)
                .font(theme.ty.row_title_medium)
                .color(t.text)
                .single_line(),
        );
    if let Some(p) = active_profile
        && !is_direct_mode(state)
    {
        let pid = p.id;
        top_left = top_left.child(latency_pill(
            theme,
            format!("dash-compact-ping-{pid}"),
            p.latency_ms,
            state.testing_profile_ids.contains(&pid),
            s.timeout,
            Some(move |st: &mut HacAppState| {
                st.testing_profile_ids.insert(pid);
                st.dispatch(AppCommand::TestNode(pid));
            }),
        ));
    }

    let top_bar = row()
        .w_full()
        .flex_wrap()
        .px(20.0)
        .py(14.0)
        .center_y()
        .justify_between()
        .gap(12.0)
        .child(top_left)
        .child(
            row()
                .center_y()
                .gap(10.0)
                .child(el().w(220.0).child(prism_segmented_control(
                    theme,
                    "dash-compact-mode-seg",
                    &mode_opts,
                    mode_idx,
                    true,
                    |st: &mut HacAppState, idx: usize| {
                        st.dispatch(AppCommand::SetOutboundMode(
                            outbound_mode_code(idx).to_string(),
                        ));
                    },
                )))
                .child(landmark_connect_pill(
                    state,
                    theme,
                    s,
                    "dash-compact-connect",
                )),
        );

    let total_session = state
        .stats
        .downlink_total
        .max(0)
        .saturating_add(state.stats.uplink_total.max(0)) as u64;
    let mem_value = if running && state.stats.memory_bytes > 0 {
        format_bytes(state.stats.memory_bytes as u64)
    } else {
        s.core_idle.to_string()
    };
    let port = if state.status.mixed_port > 0 {
        state.status.mixed_port
    } else {
        state.settings.mixed_port.max(7890)
    };
    let duration_val = if running {
        format_duration_ms(elapsed_connected_ms(state))
    } else {
        "--:--".to_string()
    };
    let protocol_short = active_profile
        .map(|p| protocol_short_tag(&p.protocol))
        .unwrap_or_else(|| "--".to_string());

    let compact_kv = |label: &str, value: String| {
        row()
            .w_full()
            .py(5.0)
            .center_y()
            .justify_between()
            .gap(10.0)
            .child(
                text(label)
                    .font(theme.ty.caption)
                    .color(t.text_muted)
                    .single_line(),
            )
            .child(text(value).font(theme.ty.mono).color(t.text).single_line())
    };

    // Left pane: throughput chart + inline egress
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
    while down.len() < 2 {
        down.push(0.0);
    }
    while up.len() < 2 {
        up.push(0.0);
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

    let left_pane = col()
        .grow(1.38)
        .shrink()
        .min_w(300.0)
        .padding(18.0)
        .gap(14.0)
        .child(
            row()
                .w_full()
                .center_y()
                .justify_between()
                .child(
                    text(s.network_speed)
                        .font(theme.ty.caption_medium)
                        .color(t.text_muted)
                        .single_line(),
                )
                .child(
                    row()
                        .center_y()
                        .gap(10.0)
                        .child(
                            text(format_speed(state.stats.downlink_rate.max(0) as u64))
                                .font(theme.ty.mono)
                                .color(t.primary)
                                .single_line(),
                        )
                        .child(
                            text(format_speed(state.stats.uplink_rate.max(0) as u64))
                                .font(theme.ty.mono)
                                .color(t.text_muted)
                                .single_line(),
                        ),
                ),
        )
        .child(throughput_line_chart(
            theme,
            &ThroughputChartSpec {
                key: "dashboard-compact-chart",
                label: s.network_speed,
                timestamps: &timestamps,
                download_bps: &down,
                upload_bps: &up,
                download_label: s.traffic_download_label,
                upload_label: s.traffic_upload_label,
                height: 176.0,
                hovered: state.dashboard_chart_hover,
            },
            |st: &mut HacAppState, idx| st.dashboard_chart_hover = idx,
        ))
        .child(hairline_divider(theme))
        .child(build_inline_egress(state, theme, s, true));

    let mut right_pane = col()
        .grow(1.0)
        .shrink()
        .min_w(250.0)
        .padding(18.0)
        .gap(10.0)
        .child(
            col()
                .w_full()
                .gap(7.0)
                .children(build_intake_rows(state, theme, s)),
        )
        .child(hairline_divider(theme))
        .child(
            col()
                .w_full()
                .gap(2.0)
                .child(compact_kv(s.dashboard_duration_label, duration_val))
                .child(compact_kv(s.session_traffic, format_bytes(total_session)))
                .child(compact_kv(
                    s.active_connections,
                    state.stats.active_connections.max(0).to_string(),
                ))
                .child(compact_kv(s.core_memory, mem_value))
                .child(compact_kv(s.local_proxy, format!("127.0.0.1:{port}")))
                .child(compact_kv(s.dashboard_protocol_label, protocol_short)),
        );
    if wide {
        right_pane = right_pane.border_sides([0.0, 0.0, 0.0, 1.0], t.divider);
    }

    let split_body = if wide {
        row().w_full().child(left_pane).child(right_pane)
    } else {
        col()
            .w_full()
            .child(left_pane)
            .child(hairline_divider(theme))
            .child(right_pane)
    };

    col()
        .key("dash-layout-compact")
        .w_full()
        .child(prism_grouped_card(
            theme,
            false,
            vec![top_bar, hairline_divider(theme), split_body],
        ))
}

pub fn view_dashboard(
    state: &HacAppState,
    theme: &HacTheme,
    s: &'static UiStrings,
    cx: &mut Cx<HacAppState>,
    _layer: &mut Vec<El>,
) -> El {
    let wide = state.stage_width(cx.window_width()) >= 820.0;
    let notices = build_notices(state, theme, s);

    let body = match state.dashboard_style {
        DashboardStyle::Landmark => build_landmark_layout(state, theme, s, wide),
        DashboardStyle::Classic => build_classic_bento_layout(state, theme, s, wide),
        DashboardStyle::Focus => build_focus_minimal_layout(state, theme, s, wide),
        DashboardStyle::Compact => build_compact_layout(state, theme, s, wide),
    };

    let mut root = col().w_full().gap(12.0);
    if !notices.is_empty() {
        root = root.child(col().w_full().gap(8.0).children(notices));
    }
    root.child(body)
}
