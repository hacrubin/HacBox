//! Dashboard screen: 1:1 Electron Prism rebuild of all 4 authentic HacBox layouts
//! (`Landmark`, `Classic`, `Focus`, `Compact`) matching Electron `DashboardStylesDesktop.tsx`
//! and `DashboardPage.tsx` pixel-for-pixel:
//! - Borderless Prism error/degraded notices only (zero privilege/update clutter banners)
//! - Pure-CPU smooth cubic-Bezier `TrafficChart` spline with vertical gradient fill
//! - Spring-animated sliding-capsule `prism_segmented_control`
//! - Exact intake order: System Proxy -> WinBridge [Proxy N] > -> TUN Mode >
//! - Expandable `EgressExpandedDrawer` (`state.dashboard_egress_expanded`)
//! - Sculpted `164×164` Dual-Squircle HacBox Prism Orb in Focus sanctuary
//!
//! Zero Unicode/ASCII fake icons; 100% `CpuFirst::Only` safe.

use std::time::{SystemTime, UNIX_EPOCH};

use hacbox_core_client::{
    CoreState, EgressIpInfo, SystemProxyCheck, WinBridgeState, resolve_win_bridge_runtime_state,
};
use hacbox_platform::PlatformKind;
use hacbox_ui::{
    AlertTone, HacGlyph, HacTheme, Placement, PrismButtonSize, PrismButtonVariant, PrismMenuItem,
    PrismSettingRowSpec, ProxyHealthBadge, ResolvedLocale, SegmentOption, StatusTone,
    ThroughputChartSpec, UiStrings, country_flag_svg, flag_text_inline, format_bytes,
    format_duration_ms, format_latency_ms, format_speed, hac_icon, hairline_divider,
    hairline_divider_inset, hero_connect_orb, hero_power_capsule,
    infer_country_code_from_node_name, inline_alert_banner, latency_colors, mask_ip,
    panoramic_landmark_art, prism_grouped_card, prism_pill_button, prism_popover_menu,
    prism_ring_spinner_paced, prism_segmented_control, prism_setting_row, prism_switch,
    protocol_color_badge, protocol_short_tag, protocol_tag, pulsing_status_dot,
    section_header_icon, strip_matching_leading_flag, throughput_line_chart_static, tiny_tag_pill,
};
use rune::{Color, Cursor, Cx, El, Tx, col, el, row, text};

use super::micro_icon_button;
use super::policy_groups::display_group_name;
use crate::app_state::{DashboardStyle, HacAppState, NavPage};
use crate::commands::{AppCommand, ProxyMode};

fn status_dot_and_label(
    state: &HacAppState,
    theme: &HacTheme,
    s: &'static UiStrings,
) -> (Color, &'static str) {
    let t = &theme.tokens;
    match state.status.state {
        CoreState::Running => (t.primary, s.status_connected),
        CoreState::Starting => (t.amber, s.status_connecting),
        CoreState::Stopping => (t.amber, s.status_disconnecting),
        CoreState::Stopped => (t.text_faint, s.status_disconnected),
    }
}

fn format_compact_duration(ms: u64) -> String {
    let total_secs = ms / 1000;
    let hours = total_secs / 3600;
    let mins = (total_secs % 3600) / 60;
    let secs = total_secs % 60;
    if hours > 0 {
        format!("{hours:02}:{mins:02}:{secs:02}")
    } else {
        format!("{mins:02}:{secs:02}")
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
    let visual_connected = matches!(state.status.state, CoreState::Running | CoreState::Stopping);
    let active_group = if !state.egress_target_group_tag.trim().is_empty() {
        state
            .runtime_groups
            .iter()
            .find(|g| g.tag == state.egress_target_group_tag)
            .or_else(|| state.runtime_groups.first())
    } else {
        state.runtime_groups.first()
    };
    let active_group_is_direct = state.settings.policy_groups_enabled.unwrap_or(false)
        && active_group.is_some_and(|g| {
            g.resolved.trim().eq_ignore_ascii_case("DIRECT")
                || g.selected.trim().eq_ignore_ascii_case("DIRECT")
        });
    let use_proxy_exit = visual_connected && !is_direct_mode(state) && !active_group_is_direct;

    if let Some(ref egress) = state.egress_ip {
        let live = egress.country_code.trim().to_ascii_uppercase();
        let live_matches_route = egress.is_direct == !use_proxy_exit;
        if live_matches_route && live.len() == 2 {
            return live;
        }
    }

    if use_proxy_exit && state.smart_active() {
        return state
            .smart_target()
            .and_then(|(p, _)| infer_country_code_from_node_name(&p.name))
            .unwrap_or("WORLD")
            .to_string();
    }
    if use_proxy_exit {
        if state.settings.policy_groups_enabled.unwrap_or(false)
            && let Some(group) = active_group
            && !group.resolved.trim().is_empty()
        {
            if let Some(pid) = crate::pages::node_reference_id(&group.resolved)
                && let Some(profile) = state.profiles.iter().find(|p| p.id == pid)
                && let Some(inferred) = infer_country_code_from_node_name(&profile.name)
            {
                return inferred.to_string();
            }
            if let Some(inferred) = infer_country_code_from_node_name(&group.resolved) {
                return inferred.to_string();
            }
        }
        if let Some(profile) = state.active_profile()
            && let Some(inferred) = infer_country_code_from_node_name(&profile.name)
        {
            return inferred.to_string();
        }
        if !state.status.active_profile_name.trim().is_empty()
            && let Some(inferred) =
                infer_country_code_from_node_name(&state.status.active_profile_name)
        {
            return inferred.to_string();
        }
    } else if let Some(ref cached) = state.last_direct_country_code {
        let cc = cached.trim().to_ascii_uppercase();
        if cc.len() == 2 {
            return cc;
        }
    }

    "WORLD".to_string()
}

fn select_outbound_mode(st: &mut HacAppState, idx: usize) {
    let code = outbound_mode_code(idx).to_string();
    // Mutate synchronously on the prompted click commit so Rune triggers the spring slide
    // animation immediately instead of snapping later on `tx.unprompted` snapshot sync.
    if !st.settings.outbound_mode.eq_ignore_ascii_case(&code) {
        st.settings.outbound_mode = code.clone();
    }
    st.dispatch(AppCommand::SetOutboundMode(code));
}

fn egress_empty_status_label(state: &HacAppState, s: &'static UiStrings) -> &'static str {
    if state.egress_loading || (!state.egress_has_probed && state.egress_error.is_none()) {
        s.egress_detecting
    } else {
        s.egress_tap_to_retry
    }
}

pub(crate) fn intake_summary_label(state: &HacAppState, s: &'static UiStrings) -> String {
    let mut parts = Vec::new();
    if state.settings.system_proxy_enabled {
        parts.push(s.system_proxy);
    }
    if state.settings.tun_enabled {
        parts.push("TUN");
    } else if state.bridge_supported() && state.settings.win_bridge_enabled {
        parts.push(s.win_bridge_mode);
    }
    if parts.is_empty() {
        let port = effective_mixed_port(state);
        match s.locale {
            ResolvedLocale::En => format!("Local :{port}"),
            ResolvedLocale::ZhTw => format!("僅本地 :{port}"),
            ResolvedLocale::ZhCn => format!("仅本地 :{port}"),
        }
    } else {
        parts.join(" + ")
    }
}

fn effective_mixed_port(state: &HacAppState) -> u16 {
    if state.status.mixed_port > 0 {
        state.status.mixed_port
    } else if state.settings.mixed_port > 0 {
        state.settings.mixed_port
    } else {
        2080
    }
}

fn reclaim_system_proxy(st: &mut HacAppState) {
    st.settings.system_proxy_enabled = true;
    st.sys_proxy_status = SystemProxyCheck::Checking;
    st.dispatch(AppCommand::ReclaimSystemProxy);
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

/// Only surfaces genuine error / degraded states in borderless Prism notice cards
/// (matches Electron `DashboardPage.tsx` & Android `DashboardScreen.kt`: zero privilege or
/// update-available clutter boxes above Dashboard!).
fn build_notices(state: &HacAppState, theme: &HacTheme, s: &'static UiStrings) -> Vec<El> {
    let mut notices = Vec::new();

    if let Some(err) = state.core_error.as_deref().filter(|m| !m.trim().is_empty()) {
        notices.push(
            inline_alert_banner(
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
            )
            .key("dash-notice-core-error"),
        );
    }

    // System proxy external takeover notice with one-click reclaim (keeps `dash-reclaim-sysproxy` key)
    if state.is_running()
        && state.settings.system_proxy_enabled
        && state.sys_proxy_status == SystemProxyCheck::External
    {
        notices.push(
            inline_alert_banner(
                theme,
                AlertTone::Warning,
                Some(s.system_proxy),
                s.proxy_external_tag,
                Some(prism_pill_button(
                    theme,
                    "dash-reclaim-sysproxy",
                    s.sysproxy_reclaim_btn,
                    Some(HacGlyph::Sync),
                    PrismButtonVariant::Primary,
                    PrismButtonSize::Sm,
                    false,
                    reclaim_system_proxy,
                )),
            )
            .key("dash-notice-sysproxy-external"),
        );
    } else if state.is_running()
        && state.settings.system_proxy_enabled
        && state.sys_proxy_status == SystemProxyCheck::Failed
    {
        notices.push(
            inline_alert_banner(
                theme,
                AlertTone::Danger,
                Some(s.system_proxy),
                s.proxy_failed_tag,
                Some(prism_pill_button(
                    theme,
                    "dash-retry-sysproxy",
                    s.sysproxy_reclaim_btn,
                    Some(HacGlyph::Sync),
                    PrismButtonVariant::Danger,
                    PrismButtonSize::Sm,
                    false,
                    reclaim_system_proxy,
                )),
            )
            .key("dash-notice-sysproxy-failed"),
        );
    }

    // Keep recovery visible on every supported backend.
    if state.bridge_supported() {
        let wb = resolve_win_bridge_runtime_state(Some(&state.status), Some(&state.settings));
        match wb {
            WinBridgeState::WaitingNetwork => {
                notices.push(
                    inline_alert_banner(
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
                    )
                    .key("dash-notice-wb-waiting"),
                );
            }
            WinBridgeState::Failed => {
                notices.push(
                    inline_alert_banner(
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
                                st.open_standalone_subpage(NavPage::WinBridge);
                            },
                        )),
                    )
                    .key("dash-notice-wb-failed"),
                );
            }
            _ => {}
        }
    }

    // Linux GNOME tray-host missing guidance notice
    if state.linux_tray_host_missing {
        let guidance = state
            .linux_tray_guidance
            .as_deref()
            .filter(|m| !m.trim().is_empty())
            .unwrap_or(s.linux_tray_unavailable_hint);
        notices.push(
            inline_alert_banner(theme, AlertTone::Info, None, guidance, None)
                .key("dash-notice-linux-tray"),
        );
    }

    notices
}

/// 1:1 Electron Landmark/Compact pill Connect / Disconnect button.
fn landmark_connect_pill(
    state: &HacAppState,
    theme: &HacTheme,
    s: &'static UiStrings,
    key: &str,
    height: f32,
) -> El {
    let t = &theme.tokens;
    let running = state.is_running();
    let busy = state.connection_busy();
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
                t.card_border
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
        .h(height)
        .px(16.0)
        .gap(7.0)
        .center()
        .radius(t.radii.pill)
        .fill(bg)
        .border(1.0, border)
        .child(
            el().key(format!("{key}-icon"))
                .child(hac_icon(glyph, 12.0, icon_color, true)),
        )
        .child(
            text(label)
                .key(format!("{key}-label"))
                .font(theme.ty.body_medium)
                .color(fg)
                .single_line(),
        );

    if running && !theme.is_dark() {
        btn = btn.box_shadow(t.shadows.segment_thumb);
    }

    if busy {
        btn.disabled(true).opacity(0.84)
    } else {
        let interactive = btn.focusable(true).cursor(Cursor::Pointer);
        let interactive = if running {
            interactive.hover_fill(t.hover).press_fill(t.pressed)
        } else {
            interactive.hover_brightness(0.92)
        };
        interactive.on_press(HacAppState::toggle_connection)
    }
}

fn quality_meta(
    info: &EgressIpInfo,
    theme: &HacTheme,
    locale: ResolvedLocale,
) -> Option<(String, Color, usize)> {
    let t = &theme.tokens;
    let q = info.quality.trim().to_ascii_lowercase();
    if q.is_empty() {
        return None;
    }
    let (label, color, lit) = match q.as_str() {
        "clean" | "low" => (
            match locale {
                ResolvedLocale::En => "Clean",
                ResolvedLocale::ZhTw => "極佳",
                ResolvedLocale::ZhCn => "极佳",
            },
            t.green,
            4,
        ),
        "good" => (
            match locale {
                ResolvedLocale::En => "Good",
                ResolvedLocale::ZhTw => "良好",
                ResolvedLocale::ZhCn => "良好",
            },
            t.blue,
            3,
        ),
        "moderate" | "medium" | "fair" => (
            match locale {
                ResolvedLocale::En => "Fair",
                ResolvedLocale::ZhTw => "一般",
                ResolvedLocale::ZhCn => "一般",
            },
            t.amber,
            2,
        ),
        "risky" | "high" | "poor" => (
            match locale {
                ResolvedLocale::En => "Risky",
                ResolvedLocale::ZhTw => "高風險",
                ResolvedLocale::ZhCn => "高风险",
            },
            t.red,
            1,
        ),
        _ => return None,
    };
    Some((label.to_string(), color, lit))
}

fn risk_points(info: &EgressIpInfo) -> Option<f64> {
    info.abuser_score.filter(|v| (0.0..=100.0).contains(v))
}

fn is_ipapi_source(info: &EgressIpInfo) -> bool {
    info.source.trim().eq_ignore_ascii_case("ipapi.is")
}

fn score_text(points: f64) -> String {
    let points = if points == 0.0 { 0.0 } else { points };
    if points > 0.0 && points < 0.01 {
        return "<0.01".into();
    }
    if points > 99.99 && points < 100.0 {
        return ">99.99".into();
    }
    format!("{points:.2}")
        .trim_end_matches('0')
        .trim_end_matches('.')
        .to_owned()
}

fn quality_meter(
    info: &EgressIpInfo,
    theme: &HacTheme,
    s: &UiStrings,
    compact: bool,
) -> Option<El> {
    let (grade, tint, lit) = quality_meta(info, theme, s.locale)?;
    let mut bars = row().center_y().gap(2.0);
    for index in 0..4 {
        bars = bars.child(row().w(8.0).h(5.0).radius(2.0).fill(if index < lit {
            tint
        } else {
            theme.tokens.text.alpha(0.14)
        }));
    }
    let mut meter = row().center_y().gap(6.0).label(grade.clone()).child(bars);
    if let Some(risk) = risk_points(info).filter(|_| !is_ipapi_source(info)) {
        let risk_text = score_text(risk);
        let label = if compact {
            format!("{} {risk_text}%", s.ip_risk)
        } else if lit == 1 {
            format!("{grade} {risk_text}%")
        } else {
            format!("{grade} {} {risk_text}%", s.ip_risk)
        };
        meter = meter.child(text(label).font(theme.ty.caption).color(tint));
    } else if !compact {
        meter = meter.child(text(grade).font(theme.ty.caption).color(tint));
    }
    Some(meter)
}

fn ip_type_label(info: &EgressIpInfo, locale: ResolvedLocale) -> Option<String> {
    let raw = info.ip_type.trim();
    if raw.is_empty() || raw.eq_ignore_ascii_case("unknown") {
        return None;
    }
    let label = match raw.to_ascii_lowercase().as_str() {
        "datacenter" | "hosting" => match locale {
            ResolvedLocale::En => "Datacenter",
            ResolvedLocale::ZhTw => "機房 IP",
            ResolvedLocale::ZhCn => "机房 IP",
        },
        "residential" | "isp" => match locale {
            ResolvedLocale::En => "Residential",
            ResolvedLocale::ZhTw => "住宅 IP",
            ResolvedLocale::ZhCn => "住宅 IP",
        },
        "mobile" => match locale {
            ResolvedLocale::En => "Mobile",
            ResolvedLocale::ZhTw => "行動 IP",
            ResolvedLocale::ZhCn => "移动 IP",
        },
        "education" => match locale {
            ResolvedLocale::En => "Education",
            ResolvedLocale::ZhTw => "教育網",
            ResolvedLocale::ZhCn => "教育网",
        },
        "business" | "corporate" => match locale {
            ResolvedLocale::En => "Business",
            ResolvedLocale::ZhTw => "商寬 IP",
            ResolvedLocale::ZhCn => "商宽 IP",
        },
        _ => raw,
    };
    Some(label.to_string())
}

/// 1:1 Electron Classic Seamless Egress IP Zone (`DashboardPage.tsx` lines 650-740):
/// - Row 1: `[36×24 flag]` + IP + `[代理出口]` (borderless soft-blue pill),
///   IP type and four-segment quality meter,
///   circular `t.block` refresh button on right.
/// - Row 2: dedicated full-width `组织 <org>` row with far-right `ChevronDown` toggling drawer.
fn build_classic_egress_zone(state: &HacAppState, theme: &HacTheme, s: &'static UiStrings) -> El {
    let t = &theme.tokens;
    let refresh_btn = el()
        .key("dash-egress-refresh")
        .role("button")
        .label(s.refresh)
        .focusable(!state.egress_loading)
        .disabled(state.egress_loading)
        .cursor(Cursor::Pointer)
        .size(28.0, 28.0)
        .radius(14.0)
        .fill(t.block)
        .hover_fill(t.hover)
        .center()
        .on_press(|st: &mut HacAppState| {
            st.dispatch(AppCommand::InspectEgress {
                force: true,
                delay_ms: 0,
                retry_step: 0,
            });
        })
        .child(hac_icon(HacGlyph::Sync, 14.0, t.text_muted, false));

    let Some(ref info) = state.egress_ip else {
        let status_label = egress_empty_status_label(state, s);
        let mut retry_row = row()
            .key("dash-egress-retry-text")
            .role("button")
            .label(status_label)
            .focusable(!state.egress_loading)
            .disabled(state.egress_loading)
            .cursor(Cursor::Pointer)
            .center_y()
            .gap(10.0)
            .px(4.0)
            .py(2.0)
            .radius(8.0)
            .hover_fill(t.hover)
            .child(hac_icon(HacGlyph::Proxies, 18.0, t.text_faint, false))
            .child(
                text(status_label)
                    .font(theme.ty.body)
                    .color(t.text_muted)
                    .truncate(),
            );
        if !state.egress_loading {
            retry_row = retry_row.on_press(|st: &mut HacAppState| {
                st.dispatch(AppCommand::InspectEgress {
                    force: true,
                    delay_ms: 0,
                    retry_step: 0,
                });
            });
        }
        return row()
            .w_full()
            .center_y()
            .justify_between()
            .gap(10.0)
            .child(retry_row)
            .child(refresh_btn);
    };

    let shown_ip = if state.dashboard_ip_revealed {
        info.ip.clone()
    } else {
        mask_ip(&info.ip)
    };
    let route_pill = tiny_tag_pill(
        theme,
        if info.is_direct {
            s.egress_direct
        } else {
            s.egress_proxy
        },
        (!info.is_direct).then_some(t.primary),
    );

    let mut sub_tags = row()
        .key("dash-classic-egress-tags")
        .center_y()
        .flex_wrap()
        .gap(12.0);
    let mut has_sub_tags = false;
    if let Some(type_lbl) = ip_type_label(info, s.locale) {
        sub_tags = sub_tags.child(text(type_lbl).font(theme.ty.caption).color(t.text_muted));
        has_sub_tags = true;
    }
    if let Some(meter) = quality_meter(info, theme, s, false) {
        sub_tags = sub_tags.child(meter);
        has_sub_tags = true;
    }

    let mut ip_stack = col().grow(1.0).shrink().min_w(0.0).gap(5.0).child(
        row()
            .key("dash-egress-reveal")
            .role("button")
            .label(s.egress_ip)
            .focusable(true)
            .cursor(Cursor::Pointer)
            .center_y()
            .gap(8.0)
            .min_w(0.0)
            .on_press(|st: &mut HacAppState| {
                st.dashboard_ip_revealed = !st.dashboard_ip_revealed;
            })
            .child(
                text(shown_ip)
                    .font(theme.ty.card_title)
                    .color(t.text)
                    .truncate(),
            )
            .child(route_pill),
    );
    if has_sub_tags {
        ip_stack = ip_stack.child(sub_tags);
    }

    let top_row = row()
        .w_full()
        .center_y()
        .justify_between()
        .gap(10.0)
        .child(
            row()
                .grow(1.0)
                .shrink()
                .min_w(0.0)
                .center_y()
                .gap(12.0)
                .child(country_flag_svg(theme, &info.country_code, 36.0, 24.0))
                .child(ip_stack),
        )
        .child(refresh_btn);

    let org_prefix = match s.locale {
        ResolvedLocale::En => "Org",
        ResolvedLocale::ZhTw => "組織",
        ResolvedLocale::ZhCn => "组织",
    };
    let org_summary = if !info.org.trim().is_empty() {
        info.org.trim().to_string()
    } else if !info.asn.trim().is_empty() {
        info.asn.trim().to_string()
    } else {
        match (info.country.trim(), info.city.trim()) {
            ("", "") => String::new(),
            (c, "") => c.to_string(),
            ("", ci) => ci.to_string(),
            (c, ci) => format!("{c}, {ci}"),
        }
    };

    let mut zone = col()
        .w_full()
        .gap(10.0)
        .child(top_row.key("dash-classic-egress-top"));
    let source_trimmed = info.source.trim();
    if !org_summary.is_empty() || !source_trimmed.is_empty() {
        let (org_prefix, org_summary) = if org_summary.is_empty() {
            let source = match s.locale {
                ResolvedLocale::En => "Source",
                ResolvedLocale::ZhTw => "探測源",
                ResolvedLocale::ZhCn => "探测源",
            };
            (source, source_trimmed.to_string())
        } else {
            (org_prefix, org_summary)
        };
        let expand_glyph = if state.dashboard_egress_expanded {
            HacGlyph::ChevronUp
        } else {
            HacGlyph::ChevronDown
        };
        zone = zone.child(
            row()
                .key("dash-egress-expand")
                .role("button")
                .label(org_summary.clone())
                .focusable(true)
                .cursor(Cursor::Pointer)
                .w_full()
                .py(2.0)
                .center_y()
                .justify_between()
                .gap(8.0)
                .on_press(|st: &mut HacAppState| {
                    st.dashboard_egress_expanded = !st.dashboard_egress_expanded;
                })
                .child(
                    row()
                        .grow(1.0)
                        .shrink()
                        .min_w(0.0)
                        .center_y()
                        .gap(6.0)
                        .child(
                            text(org_prefix)
                                .font(theme.ty.micro)
                                .color(t.text_faint)
                                .single_line(),
                        )
                        .child(
                            text(org_summary)
                                .font(theme.ty.caption_medium)
                                .color(t.text)
                                .truncate(),
                        ),
                )
                .child(hac_icon(expand_glyph, 13.0, t.text_faint, false)),
        );
    }
    if let Some(drawer) = build_egress_expanded_drawer(state, theme, s) {
        zone = zone.child(drawer);
    }
    zone
}

/// 1:1 Electron `InlineEgressControl`: flag + clickable masked/revealed IP + quality meter or route label
/// + org/location line with chevron toggling `dashboard_egress_expanded` + trailing refresh button.
fn build_inline_egress(
    state: &HacAppState,
    theme: &HacTheme,
    s: &'static UiStrings,
    compact: bool,
) -> El {
    let t = &theme.tokens;
    let refresh_btn = micro_icon_button(
        theme,
        "dash-egress-refresh",
        HacGlyph::Sync,
        s.refresh,
        false,
        state.egress_loading,
        |st: &mut HacAppState| {
            st.dispatch(AppCommand::InspectEgress {
                force: true,
                delay_ms: 0,
                retry_step: 0,
            });
        },
    );

    if let Some(ref info) = state.egress_ip {
        let shown_ip = if state.dashboard_ip_revealed {
            info.ip.clone()
        } else {
            mask_ip(&info.ip)
        };
        let sub_text = if !info.org.trim().is_empty() {
            info.org.trim().to_string()
        } else {
            match (info.country.trim(), info.city.trim()) {
                ("", "") => "--".to_string(),
                (c, "") => c.to_string(),
                ("", ci) => ci.to_string(),
                (c, ci) => format!("{c}, {ci}"),
            }
        };

        let route = if info.is_direct {
            s.egress_direct
        } else {
            s.egress_proxy
        };
        let route_color = if info.is_direct {
            t.text_muted
        } else {
            t.primary
        };
        let badge = if let Some(meter) = quality_meter(info, theme, s, compact) {
            row()
                .center_y()
                .gap(6.0)
                .child(text(route).font(theme.ty.micro).color(route_color))
                .child(meter)
        } else {
            tiny_tag_pill(theme, route, (!info.is_direct).then_some(t.primary))
        };

        let ip_btn = row()
            .key("dash-egress-reveal")
            .role("button")
            .label(s.egress_ip)
            .focusable(true)
            .cursor(Cursor::Pointer)
            .center_y()
            .gap(6.0)
            .min_w(0.0)
            .on_press(|st: &mut HacAppState| {
                st.dashboard_ip_revealed = !st.dashboard_ip_revealed;
            })
            .child(text(shown_ip).font(theme.ty.mono).color(t.text).truncate())
            .child(badge);

        let expand_glyph = if state.dashboard_egress_expanded {
            HacGlyph::ChevronUp
        } else {
            HacGlyph::ChevronDown
        };
        let org_toggle = row()
            .key("dash-egress-expand")
            .role("button")
            .label(sub_text.clone())
            .focusable(true)
            .cursor(Cursor::Pointer)
            .center_y()
            .gap(4.0)
            .min_w(0.0)
            .on_press(|st: &mut HacAppState| {
                st.dashboard_egress_expanded = !st.dashboard_egress_expanded;
            })
            .child(
                text(sub_text)
                    .font(theme.ty.micro)
                    .color(t.text_muted)
                    .truncate(),
            )
            .child(hac_icon(expand_glyph, 11.0, t.text_faint, false));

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
                        if compact { 26.0 } else { 32.0 },
                        if compact { 17.0 } else { 21.0 },
                    ))
                    .child(
                        col()
                            .grow(1.0)
                            .shrink()
                            .min_w(0.0)
                            .gap(2.0)
                            .child(ip_btn)
                            .child(org_toggle),
                    ),
            )
            .child(refresh_btn)
    } else {
        let status_label = egress_empty_status_label(state, s);
        let mut retry_row = row()
            .key("dash-inline-egress-retry")
            .role("button")
            .label(status_label)
            .focusable(!state.egress_loading)
            .disabled(state.egress_loading)
            .cursor(Cursor::Pointer)
            .center_y()
            .gap(8.0)
            .px(4.0)
            .py(2.0)
            .radius(8.0)
            .hover_fill(t.hover)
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
                        text(status_label)
                            .font(theme.ty.caption)
                            .color(t.text_faint)
                            .truncate(),
                    ),
            );
        if !state.egress_loading {
            retry_row = retry_row.on_press(|st: &mut HacAppState| {
                st.dispatch(AppCommand::InspectEgress {
                    force: true,
                    delay_ms: 0,
                    retry_step: 0,
                });
            });
        }
        row()
            .w_full()
            .center_y()
            .justify_between()
            .gap(8.0)
            .child(retry_row)
            .child(refresh_btn)
    }
}

/// 1:1 Electron `EgressExpandedDrawer`: clean borderless `t.block` `14pt` inset card displaying
/// Org, ASN, Region, Type, Full IP + Copy button, and Probe Source when expanded.
fn build_egress_expanded_drawer(
    state: &HacAppState,
    theme: &HacTheme,
    s: &'static UiStrings,
) -> Option<El> {
    if !state.dashboard_egress_expanded {
        return None;
    }
    let info = state.egress_ip.as_ref()?;
    let t = &theme.tokens;

    let (l_org, l_region, l_route, l_type, l_full_ip, l_source) = match s.locale {
        ResolvedLocale::En => ("Org", "Region", "Route", "Type", "Full IP", "Source"),
        ResolvedLocale::ZhTw => ("組織", "地區", "出口", "類型", "完整 IP", "探測源"),
        ResolvedLocale::ZhCn => ("组织", "地区", "出口", "类型", "完整 IP", "探测源"),
    };
    let route_val = if info.is_direct {
        s.egress_direct
    } else {
        s.egress_proxy
    };

    let region_val = match (info.country.trim(), info.city.trim()) {
        ("", "") => "--".to_string(),
        (c, "") => c.to_string(),
        ("", ci) => ci.to_string(),
        (c, ci) => format!("{c}, {ci}"),
    };
    let org_val = if info.org.trim().is_empty() {
        "--"
    } else {
        info.org.trim()
    };
    let asn_val = if info.asn.trim().is_empty() {
        "--"
    } else {
        info.asn.trim()
    };
    let type_val = ip_type_label(info, s.locale).unwrap_or_else(|| "--".into());
    let grade = quality_meta(info, theme, s.locale).map(|v| v.0);
    let rating = if is_ipapi_source(info)
        && let Some(rate) = risk_points(info)
    {
        match grade {
            Some(g) => format!("{g} ({} {}%)", s.ip_abuse_rate, score_text(rate)),
            None => format!("{} {}%", s.ip_abuse_rate, score_text(rate)),
        }
    } else if let Some(risk) = risk_points(info) {
        match grade {
            Some(g) => format!("{g} ({} {}/100)", s.ip_risk, score_text(risk)),
            None => format!("{} {}/100", s.ip_risk, score_text(risk)),
        }
    } else {
        grade.unwrap_or_else(|| "--".into())
    };
    let source_val = if info.source.trim().is_empty() {
        "--"
    } else {
        info.source.trim()
    };

    let drawer_field = |label: &str, value: String, mono: bool| {
        col()
            .grow(1.0)
            .shrink()
            .min_w(110.0)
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
                        theme.ty.mono_sm
                    } else {
                        theme.ty.caption_medium
                    })
                    .color(t.text)
                    .truncate(),
            )
    };

    let ip_for_copy = info.ip.clone();
    let copy_disabled = info.ip.trim().is_empty();
    let mut copy_btn = el()
        .key("dash-egress-copy")
        .role("button")
        .label(s.copy_ip)
        .help(s.copy_ip)
        .size(20.0, 20.0)
        .radius(10.0)
        .fill(Color::TRANSPARENT)
        .center()
        .child(hac_icon(HacGlyph::Copy, 13.0, t.text_muted, false));
    if copy_disabled {
        copy_btn = copy_btn.disabled(true).opacity(0.35);
    } else {
        copy_btn = copy_btn
            .focusable(true)
            .cursor(Cursor::Pointer)
            .hover_fill(t.hover)
            .press_fill(t.pressed)
            .on_press(move |st: &mut HacAppState, tx: &mut Tx| {
                st.copy_text_with_toast(tx, ip_for_copy.clone());
            });
    }
    let full_ip_cell = col()
        .grow(1.0)
        .shrink()
        .min_w(140.0)
        .gap(2.0)
        .child(
            text(l_full_ip)
                .font(theme.ty.micro)
                .color(t.text_muted)
                .single_line(),
        )
        .child(
            row()
                .center_y()
                .gap(4.0)
                .child(
                    text(info.ip.clone())
                        .font(theme.ty.mono_sm)
                        .color(t.text)
                        .truncate(),
                )
                .child(copy_btn),
        );

    Some(
        col()
            .key("dash-egress-drawer")
            .w_full()
            .px(14.0)
            .py(11.0)
            .gap(10.0)
            .radius(14.0)
            .continuous_corners()
            .fill(t.block)
            .child(
                row()
                    .w_full()
                    .flex_wrap()
                    .gap(14.0)
                    .child(drawer_field(l_org, org_val.to_string(), false))
                    .child(drawer_field("ASN", asn_val.to_string(), true))
                    .child(drawer_field(l_region, region_val, false))
                    .child(
                        drawer_field(l_route, route_val.to_string(), false)
                            .min_w(84.0)
                            .key("dash-egress-route"),
                    ),
            )
            .child(
                row()
                    .w_full()
                    .flex_wrap()
                    .gap(14.0)
                    .child(drawer_field(l_type, type_val, false).min_w(76.0))
                    .child(
                        drawer_field(s.ip_rating, rating, false)
                            .min_w(148.0)
                            .key("dash-egress-rating"),
                    )
                    .child(full_ip_cell)
                    .child(drawer_field(l_source, source_val.to_string(), true)),
            ),
    )
}

/// 1:1 Electron `DesktopIntakeControlRow`:
/// - Active row fill = `rune_kit::over(t.primary.alpha(0.08), t.card)`, inactive = `t.block`
/// - `28×28` `radius(9.0)` icon well = `t.primary.alpha(0.14)` active / `t.card` inactive
/// - Optional clickable label navigating to WinBridge / TUN Per-App settings with `ChevronRight`
#[allow(clippy::too_many_arguments)]
fn intake_control_row<M1, M2>(
    theme: &HacTheme,
    switch_key: &str,
    glyph: HacGlyph,
    title: &str,
    badge: Option<(String, StatusTone)>,
    checked: bool,
    disabled: bool,
    standalone_card: bool,
    on_label_click: Option<impl rune::IntoPressHandler<M1>>,
    on_toggle: impl rune::IntoPressHandler<M2>,
) -> El {
    let t = &theme.tokens;
    let degraded_accent = if checked && !disabled {
        badge.as_ref().and_then(|(_, tone)| {
            matches!(tone, StatusTone::Warning | StatusTone::Danger)
                .then(|| tone.accent_color(theme))
        })
    } else {
        None
    };
    let active_tint = checked && !disabled && degraded_accent.is_none();

    // 1:1 Electron IntakeSwitchTile & DesktopIntakeControlRow:
    // - Classic standalone cards: pure neutral `t.card` + `t.card_border` + dark `t.text`
    //   (NEVER blue fill, NEVER blue border, NEVER blue title — ONLY icon well + Switch accent!)
    // - Embedded rows (Landmark/Focus/Compact): borderless `t.block` OFF / ultra-soft
    //   borderless `over(primary 6%, card)` ON (or neutral `t.block` + warning/danger icon well
    //   when degraded, e.g. system proxy externally overridden).
    let row_bg = if standalone_card {
        t.card
    } else if active_tint {
        rune_kit::over(t.primary.alpha(0.06), t.card)
    } else {
        t.block
    };
    let well_bg = if let Some(accent) = degraded_accent {
        accent.alpha(0.14)
    } else if active_tint {
        t.primary.alpha(0.13)
    } else if standalone_card {
        t.block
    } else {
        t.card
    };
    let icon_color = if let Some(accent) = degraded_accent {
        accent
    } else if active_tint {
        t.primary
    } else {
        t.text_muted
    };
    let well_sz = if standalone_card { 32.0 } else { 28.0 };
    let well_rad = if standalone_card { 10.0 } else { 9.0 };

    let icon_well = el()
        .key(format!("{switch_key}-icon"))
        .size(well_sz, well_sz)
        .radius(well_rad)
        .continuous_corners()
        .fill(well_bg)
        .center()
        .child(hac_icon(
            glyph,
            if standalone_card { 16.0 } else { 15.0 },
            icon_color,
            active_tint || degraded_accent.is_some(),
        ))
        .a11y_hidden();

    let mut label_row = row()
        .key(format!("{switch_key}-title-row"))
        .grow(1.0)
        .shrink()
        .min_w(0.0)
        .center_y()
        .gap(7.0)
        .child(
            text(title)
                .key(format!("{switch_key}-title"))
                .font(if standalone_card || active_tint {
                    theme.ty.body_medium
                } else {
                    theme.ty.body
                })
                .color(if disabled { t.text_faint } else { t.text })
                .truncate(),
        );
    if let Some((tag, tone)) = badge {
        label_row = label_row.child(
            tiny_tag_pill(
                theme,
                tag,
                (!matches!(tone, StatusTone::Neutral)).then(|| tone.accent_color(theme)),
            )
            .key(format!("{switch_key}-badge")),
        );
    }

    let leading = if let Some(handler) = on_label_click {
        row()
            .key(format!("{switch_key}-label"))
            .grow(1.0)
            .shrink()
            .min_w(0.0)
            .center_y()
            .gap(10.0)
            .role("button")
            .label(title)
            .focusable(true)
            .cursor(Cursor::Pointer)
            .on_press(handler)
            .child(icon_well)
            .child(label_row)
            .child(hac_icon(HacGlyph::ChevronRight, 13.0, t.text_faint, false))
    } else {
        row()
            .key(format!("{switch_key}-label"))
            .grow(1.0)
            .shrink()
            .min_w(0.0)
            .center_y()
            .gap(10.0)
            .child(icon_well)
            .child(label_row)
    };

    let mut container = row()
        .key(format!("{switch_key}-row"))
        .w_full()
        .px(if standalone_card { 15.0 } else { 12.0 })
        .py(if standalone_card { 11.0 } else { 9.0 })
        .gap(10.0)
        .center_y()
        .justify_between()
        .radius(if standalone_card { 22.0 } else { 14.0 })
        .continuous_corners()
        .fill(row_bg)
        .child(leading)
        .child(prism_switch(
            theme, switch_key, title, checked, disabled, on_toggle,
        ));
    if standalone_card {
        container = container
            .grow(1.0)
            .shrink()
            .min_w(205.0)
            .border(1.0, t.card_border);
    }
    container
}

fn toggle_dashboard_mode(st: &mut HacAppState, mode: ProxyMode) {
    if st.connection_busy() {
        return;
    }
    let running = st.status.state == CoreState::Running;
    let needs_auth = match mode {
        ProxyMode::System => false,
        ProxyMode::Tun => !st.privilege.tun_ready,
        ProxyMode::Transparent => st.win_bridge_needs_auth(),
    };
    // A Mac can inherit a transparent preset but cannot start the extension.
    // Keep the off switch usable while stopped, even with stale capability data.
    let revoked =
        st.platform == PlatformKind::MacOS && (needs_auth || mode == ProxyMode::Transparent);
    let enabled = !(mode.enabled(&st.settings) && (running || revoked));
    if enabled && needs_auth {
        st.open_privilege_prompt(mode == ProxyMode::Transparent);
        return;
    }
    mode.set(&mut st.settings, enabled);
    if mode == ProxyMode::System {
        st.sys_proxy_status = SystemProxyCheck::Off;
    }
    let auto_connect = enabled && !running;
    let disconnect_if_last = !enabled && running;
    if auto_connect {
        st.status.state = CoreState::Starting;
    } else if disconnect_if_last && !ProxyMode::any_enabled(&st.settings) {
        st.status.state = CoreState::Stopping;
    }
    st.dispatch(AppCommand::SetProxyMode {
        mode,
        enabled,
        auto_connect,
        disconnect_if_last,
    });
}

/// Exact Electron intake order:
/// 1. System Proxy (`系统代理`)
/// 2. WinBridge (`透明代理 [代理 N] >`, native backend)
/// 3. TUN Mode (`TUN 模式 >`, with inline amber badge when unprivileged)
fn build_intake_rows(state: &HacAppState, theme: &HacTheme, s: &'static UiStrings) -> Vec<El> {
    build_intake_rows_styled(state, theme, s, false)
}

fn build_intake_rows_styled(
    state: &HacAppState,
    theme: &HacTheme,
    s: &'static UiStrings,
    standalone_cards: bool,
) -> Vec<El> {
    let is_running = state.status.state == CoreState::Running;
    let is_stopped = state.status.state == CoreState::Stopped;

    // Unified mental model & zero-flicker transitions:
    // - While stopped (`is_stopped`): all 3 switches render OFF (gray, zero blue fill),
    //   remembered presets show a quiet neutral `待机 / Standby` tag, and toggling any switch
    //   optimistically enters `Starting` and auto-connects the core in one clean glide.
    // - While running or transitioning (`!is_stopped`): switches stay crisp (never grayed-out
    //   by `disabled = is_busy`) and mirror live/target intake state without bouncing during
    //   hot-reloads. The last running mode also controls the connection.
    let isolated = state.launch.isolates_macos_proxy(state.platform);
    let sys_armed = is_stopped && state.settings.system_proxy_enabled;
    let sys_checked = !isolated && !is_stopped && state.settings.system_proxy_enabled;
    let sys_badge = if isolated {
        Some((s.macos_isolated_tag.to_string(), StatusTone::Neutral))
    } else if is_running && state.settings.system_proxy_enabled {
        let sys_badge_state = if state.status.system_proxy_waiting.unwrap_or(false) {
            ProxyHealthBadge::WaitingNetwork
        } else {
            match state.sys_proxy_status {
                SystemProxyCheck::External => ProxyHealthBadge::ExternalTakeover,
                SystemProxyCheck::Failed => ProxyHealthBadge::Failed,
                // Suppress transient Checking probes so enabling System Proxy never flashes a badge.
                SystemProxyCheck::Checking | SystemProxyCheck::Active | SystemProxyCheck::Off => {
                    ProxyHealthBadge::Ok
                }
            }
        };
        s.system_proxy_badge(sys_badge_state).map(|label| {
            let tone = match sys_badge_state {
                ProxyHealthBadge::ExternalTakeover | ProxyHealthBadge::WaitingNetwork => {
                    StatusTone::Warning
                }
                ProxyHealthBadge::Failed => StatusTone::Danger,
                ProxyHealthBadge::Checking => StatusTone::Info,
                ProxyHealthBadge::Ok => StatusTone::Neutral,
            };
            (label.to_string(), tone)
        })
    } else if sys_armed {
        Some((s.win_bridge_standby_tag.to_string(), StatusTone::Neutral))
    } else {
        None
    };

    let mut rows = vec![intake_control_row(
        theme,
        "dash-toggle-sysproxy",
        HacGlyph::LocalProxy,
        s.system_proxy,
        sys_badge,
        sys_checked,
        isolated,
        standalone_cards,
        None::<fn(&mut HacAppState)>,
        |st: &mut HacAppState| toggle_dashboard_mode(st, ProxyMode::System),
    )];

    if state.platform == PlatformKind::MacOS && state.settings.win_bridge_enabled {
        // An inherited preset blocks startup. Offer only removal, without a
        // link to the Windows/Linux backend or its authorization flow.
        rows.push(intake_control_row(
            theme,
            "dash-toggle-winbridge",
            HacGlyph::Apps,
            s.win_bridge_mode,
            Some((s.win_bridge_missing_tag.to_string(), StatusTone::Warning)),
            true,
            false,
            standalone_cards,
            None::<fn(&mut HacAppState)>,
            |st: &mut HacAppState| toggle_dashboard_mode(st, ProxyMode::Transparent),
        ));
    } else if state.bridge_supported() {
        let wb_state = resolve_win_bridge_runtime_state(Some(&state.status), Some(&state.settings));
        let wb_app_count = state
            .settings
            .win_bridge_entries
            .iter()
            .filter(|e| e.enabled)
            .count()
            + state.settings.win_bridge_bundles.len();
        let wb_armed = is_stopped && state.settings.win_bridge_enabled;
        let wb_checked = !is_stopped && state.settings.win_bridge_enabled;
        let wb_badge = if is_running {
            match wb_state {
                WinBridgeState::WaitingNetwork => {
                    Some((s.win_bridge_waiting_tag.to_string(), StatusTone::Warning))
                }
                WinBridgeState::Recovering => {
                    Some((s.win_bridge_recovering_tag.to_string(), StatusTone::Info))
                }
                WinBridgeState::Failed => {
                    Some((s.win_bridge_failed_tag.to_string(), StatusTone::Danger))
                }
                WinBridgeState::Standby => {
                    Some((s.win_bridge_standby_tag.to_string(), StatusTone::Neutral))
                }
                _ if state.win_bridge_needs_auth() => {
                    Some((s.tun_need_auth_tag.to_string(), StatusTone::Warning))
                }
                _ if !state.privilege.win_bridge_available => {
                    Some((s.win_bridge_missing_tag.to_string(), StatusTone::Warning))
                }
                _ if wb_app_count > 0 => {
                    let tag = match s.locale {
                        ResolvedLocale::En => format!("Proxy {wb_app_count}"),
                        _ => format!("代理 {wb_app_count}"),
                    };
                    Some((
                        tag,
                        if wb_checked {
                            StatusTone::Accent
                        } else {
                            StatusTone::Neutral
                        },
                    ))
                }
                _ => None,
            }
        } else if state.win_bridge_needs_auth() {
            Some((s.tun_need_auth_tag.to_string(), StatusTone::Warning))
        } else if !state.privilege.win_bridge_available {
            Some((s.win_bridge_missing_tag.to_string(), StatusTone::Warning))
        } else if wb_armed {
            Some((s.win_bridge_standby_tag.to_string(), StatusTone::Neutral))
        } else if wb_app_count > 0 {
            let tag = match s.locale {
                ResolvedLocale::En => format!("Proxy {wb_app_count}"),
                _ => format!("代理 {wb_app_count}"),
            };
            Some((
                tag,
                if wb_checked {
                    StatusTone::Accent
                } else {
                    StatusTone::Neutral
                },
            ))
        } else {
            None
        };
        rows.push(intake_control_row(
            theme,
            "dash-toggle-winbridge",
            HacGlyph::Apps,
            s.win_bridge_mode,
            wb_badge,
            wb_checked,
            false,
            standalone_cards,
            Some(|st: &mut HacAppState| {
                st.app_proxy_scope = "win_bridge".to_string();
                st.open_standalone_subpage(NavPage::WinBridge);
            }),
            |st: &mut HacAppState| toggle_dashboard_mode(st, ProxyMode::Transparent),
        ));
    }

    if state.platform == PlatformKind::MacOS {
        let address = format!("127.0.0.1:{}", effective_mixed_port(state));
        let t = &theme.tokens;
        let radius = if standalone_cards { 22.0 } else { 14.0 };
        let mut local = prism_setting_row(
            theme,
            &PrismSettingRowSpec::new("dash-local-proxy", s.local_proxy)
                .glyph(HacGlyph::Connections)
                .subtitle(&address)
                .inset(!standalone_cards),
            None,
            |st: &mut HacAppState| st.open_local_proxy_dialog(),
        )
        .radius(radius)
        .continuous_corners()
        .clip_rounded(radius)
        .fill(if standalone_cards { t.card } else { t.block });
        if standalone_cards {
            local = local
                .grow(1.0)
                .shrink()
                .min_w(205.0)
                .border(1.0, t.card_border);
        }
        rows.push(local);
    }
    if !state.tun_supported() {
        return rows;
    }

    // TUN Mode third (inline amber badge only when unprivileged; label opens AppProxy TUN tab)
    let tun_armed = is_stopped && state.settings.tun_enabled;
    let tun_revoked = state.platform == PlatformKind::MacOS && !state.privilege.tun_ready;
    let tun_checked = (!is_stopped || tun_revoked) && state.settings.tun_enabled;
    let tun_badge = if !state.privilege.tun_ready {
        Some((s.tun_need_auth_tag.to_string(), StatusTone::Warning))
    } else if tun_armed {
        Some((s.win_bridge_standby_tag.to_string(), StatusTone::Neutral))
    } else {
        let tun_app_count = state
            .settings
            .per_app_entries
            .iter()
            .filter(|e| e.enabled)
            .count()
            + state.settings.tun_app_bundles.len();
        if state.settings.per_app_enabled && tun_app_count > 0 {
            let tag = match s.locale {
                ResolvedLocale::En => format!("{tun_app_count} apps"),
                ResolvedLocale::ZhTw => format!("分應用 {tun_app_count}"),
                ResolvedLocale::ZhCn => format!("分应用 {tun_app_count}"),
            };
            Some((
                tag,
                if tun_checked {
                    StatusTone::Accent
                } else {
                    StatusTone::Neutral
                },
            ))
        } else {
            None
        }
    };
    rows.push(intake_control_row(
        theme,
        "dash-toggle-tun",
        HacGlyph::Bolt,
        s.tun_mode,
        tun_badge,
        tun_checked,
        false,
        standalone_cards,
        Some(|st: &mut HacAppState| {
            st.app_proxy_scope = "tun".to_string();
            st.open_standalone_subpage(NavPage::AppProxy);
        }),
        |st: &mut HacAppState| toggle_dashboard_mode(st, ProxyMode::Tun),
    ));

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
        select_outbound_mode,
    );

    let intake_stack = col()
        .key("dash-intake-stack")
        .w_full()
        .gap(8.0)
        .children(build_intake_rows(state, theme, s));

    prism_grouped_card(
        theme,
        false,
        vec![
            col()
                .w_full()
                .h_full()
                .padding(18.0)
                .gap(13.0)
                .child(col().w_full().gap(10.0).child(header).child(seg))
                .child(hairline_divider(theme))
                .child(intake_stack),
        ],
    )
    .h_full()
}

fn collect_speed_series(state: &HacAppState) -> (Vec<f32>, Vec<f32>, Vec<String>) {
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
    (down, up, timestamps)
}

fn build_speed_header(state: &HacAppState, theme: &HacTheme, s: &'static UiStrings) -> El {
    let t = &theme.tokens;
    row()
        .w_full()
        .flex_wrap()
        .center_y()
        .justify_between()
        .gap(8.0)
        .child(
            row()
                .center_y()
                .gap(7.0)
                .child(hac_icon(HacGlyph::Speed, 16.0, t.text_muted, false))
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
                .gap(14.0)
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
        )
}

/// Crisp 4-column `FooterStatLink` strip (zero clipping at `1280×800`, clickable cells with chevron).
fn build_four_metric_footer(state: &HacAppState, theme: &HacTheme, s: &'static UiStrings) -> El {
    let t = &theme.tokens;
    let total_session = state
        .stats
        .downlink_total
        .max(0)
        .saturating_add(state.stats.uplink_total.max(0)) as u64;
    let mem_value = if state.is_running() && state.stats.memory_bytes > 0 {
        format_bytes(state.stats.memory_bytes as u64)
    } else {
        "--".to_string()
    };
    let port = effective_mixed_port(state);

    let stat_link = |key: &str,
                     label: &str,
                     value: String,
                     tag: Option<&str>,
                     on_press: Option<fn(&mut HacAppState)>| {
        let mut top = row().center_y().gap(3.0).min_w(0.0).child(
            text(label)
                .font(theme.ty.body_medium)
                .color(t.text_muted)
                .truncate(),
        );
        if on_press.is_some() {
            top = top.child(hac_icon(HacGlyph::ChevronRight, 11.5, t.text_faint, false));
        }

        let mut val_row = row().center_y().gap(6.0).min_w(0.0);
        if let Some(tg) = tag {
            val_row = val_row.child(tiny_tag_pill(theme, tg, Some(t.primary)));
        }
        val_row = val_row.child(
            text(value)
                .font(theme.ty.mono_metric)
                .color(t.text)
                .truncate(),
        );

        let mut cell = col()
            .key(key)
            .grow(1.0)
            .shrink()
            .min_w(0.0)
            .gap(4.0)
            .px(8.0)
            .py(6.0)
            .radius(10.0)
            .child(top)
            .child(val_row);

        if let Some(cb) = on_press {
            cell = cell
                .role("button")
                .label(label)
                .focusable(true)
                .cursor(Cursor::Pointer)
                .hover_fill(t.hover)
                .on_press(cb);
        }
        cell
    };

    row()
        .w_full()
        .center_y()
        .gap(6.0)
        .child(stat_link(
            "dash-kpi-traffic",
            s.session_traffic,
            format_bytes(total_session),
            None,
            Some(|st: &mut HacAppState| st.open_standalone_subpage(NavPage::TrafficStats)),
        ))
        .child(stat_link(
            "dash-kpi-connections",
            s.active_connections,
            state.stats.active_connections.max(0).to_string(),
            None,
            Some(|st: &mut HacAppState| st.open_standalone_subpage(NavPage::Connections)),
        ))
        .child(stat_link(
            "dash-kpi-memory",
            s.core_memory,
            mem_value,
            None,
            None,
        ))
        .child(stat_link(
            "dash-kpi-local-proxy",
            s.local_proxy,
            format!(":{port}"),
            state.settings.allow_lan.then_some("LAN"),
            Some(|st: &mut HacAppState| st.open_local_proxy_dialog()),
        ))
}

/// 1:1 Electron Live Speed Card (`radius: 24`, `p: 18`) with custom pure-CPU Bezier spline chart
/// and clean 4-column `FooterStatLink` strip.
///
/// `fill_height` MUST only be `true` when the card is a direct child of an equal-height
/// side-by-side row cell (Landmark wide bento), where `h_full` + `justify_between` stretches the
/// card to match its sibling. In vertical stacks (Classic, Focus, Landmark narrow) it is `false`
/// so the card sizes naturally to `header + chart + divider + footer` (a `h_full` there resolves
/// against the whole viewport/column and leaves a blank void under the chart).
fn build_throughput_and_footer_card(
    state: &HacAppState,
    theme: &HacTheme,
    s: &'static UiStrings,
    chart_key: &'static str,
    chart_height: f32,
    include_footer: bool,
    fill_height: bool,
) -> El {
    let (down, up, timestamps) = collect_speed_series(state);
    let chart = throughput_line_chart_static(
        theme,
        &ThroughputChartSpec {
            key: chart_key,
            label: s.network_speed,
            timestamps: &timestamps,
            download_bps: &down,
            upload_bps: &up,
            download_label: s.traffic_download_label,
            upload_label: s.traffic_upload_label,
            height: chart_height,
            hovered: None,
        },
    );

    let mut inner = col().w_full().padding(18.0).gap(12.0).child(
        col()
            .w_full()
            .gap(12.0)
            .child(build_speed_header(state, theme, s))
            .child(chart),
    );
    if fill_height {
        inner = inner.h_full().justify_between();
    }

    if include_footer {
        inner = inner.child(
            col()
                .w_full()
                .gap(10.0)
                .child(hairline_divider(theme))
                .child(build_four_metric_footer(state, theme, s)),
        );
    }

    let card = prism_grouped_card(theme, false, vec![inner]);
    if fill_height { card.h_full() } else { card }
}

struct DashboardActiveTarget<'a> {
    headline: String,
    secondary: String,
    protocol_label: String,
    protocol_badge: Option<String>,
    host_sub: Option<String>,
    latency_ms: i64,
    testing: bool,
    profile_id: Option<i64>,
    policy_group_tag: Option<String>,
    is_policy_group: bool,
    is_smart: bool,
    has_target: bool,
    _marker: std::marker::PhantomData<&'a ()>,
}

fn smart_strategy_label(strategy: &str, s: &'static UiStrings) -> &'static str {
    match strategy {
        "low_latency" => s.smart_latency,
        "throughput" => s.smart_throughput,
        "stability" => s.smart_stability,
        "custom" => s.smart_custom,
        _ => s.smart_balanced,
    }
}

fn dashboard_policy_group_choices(state: &HacAppState) -> Vec<String> {
    if is_direct_mode(state) || !state.settings.policy_groups_enabled.unwrap_or(false) {
        return Vec::new();
    }
    if state.is_running() && !state.runtime_groups.is_empty() {
        return state.runtime_groups.iter().map(|g| g.tag.clone()).collect();
    }
    let active_sub = state.active_outbound_group_id();
    let origin = state.policy_origin_for_group(active_sub).unwrap_or(0);
    let mut groups: Vec<_> = state
        .policy_groups
        .iter()
        .filter(|g| g.origin_group_id.unwrap_or(0) == origin && !g.hidden)
        .collect();
    groups.sort_by_key(|g| (g.order_index, g.id));
    groups.into_iter().map(|g| g.tag.clone()).collect()
}

fn active_dashboard_node_btn_key(style: DashboardStyle) -> &'static str {
    match style {
        DashboardStyle::Landmark => "dash-landmark-node-btn",
        DashboardStyle::Classic => "dash-switch-node",
        DashboardStyle::Focus => "dash-focus-node-btn",
        DashboardStyle::Compact => "dash-compact-node-btn",
    }
}

fn on_dashboard_target_press(st: &mut HacAppState, anchor_key: &'static str) {
    if dashboard_policy_group_choices(st).len() > 1 {
        st.toggle_popover(anchor_key);
    } else if st.settings.policy_groups_enabled.unwrap_or(false) {
        st.navigate(NavPage::PolicyGroups);
        super::proxies::locate_current_node(st, true);
    } else {
        st.navigate(NavPage::Proxies);
        super::proxies::locate_current_node(st, false);
    }
}

fn resolve_offline_policy_leaf(
    state: &HacAppState,
    origin: i64,
    start_tag: &str,
    s: &'static UiStrings,
) -> (String, String, Option<String>, Option<i64>, i64) {
    let mut visited = std::collections::HashSet::new();
    let mut current_tag = start_tag.to_string();
    for _ in 0..6 {
        if !visited.insert(current_tag.clone()) {
            break;
        }
        let Some(pg) = state
            .policy_groups
            .iter()
            .find(|g| g.origin_group_id.unwrap_or(0) == origin && g.tag == current_tag)
        else {
            break;
        };
        let sel = pg.selected.trim();
        let candidate = if !sel.is_empty() {
            sel.to_string()
        } else if let Some(first_ref) = pg.member_refs.first() {
            first_ref.trim().to_string()
        } else {
            String::new()
        };
        if candidate.is_empty() {
            if let Some(p) = state.active_profile() {
                return (
                    p.name.clone(),
                    protocol_short_tag(&p.protocol),
                    Some(p.protocol.clone()),
                    Some(p.id),
                    p.latency_ms,
                );
            }
            return ("--".to_string(), "--".to_string(), None, None, -1);
        }
        if candidate.eq_ignore_ascii_case("DIRECT") {
            return (
                s.mode_direct.to_string(),
                s.mode_direct.to_string(),
                None,
                None,
                -1,
            );
        }
        if candidate.eq_ignore_ascii_case("BLOCK") || candidate.eq_ignore_ascii_case("REJECT") {
            return (
                s.outbound_block.to_string(),
                s.outbound_block.to_string(),
                None,
                None,
                -1,
            );
        }
        if let Some(pid) = crate::pages::node_reference_id(&candidate)
            && let Some(p) = state.profiles.iter().find(|p| p.id == pid)
        {
            return (
                p.name.clone(),
                protocol_short_tag(&p.protocol),
                Some(p.protocol.clone()),
                Some(p.id),
                p.latency_ms,
            );
        }
        let next_group = candidate.strip_prefix("pg:").unwrap_or(&candidate).trim();
        if state
            .policy_groups
            .iter()
            .any(|g| g.origin_group_id.unwrap_or(0) == origin && g.tag == next_group)
        {
            current_tag = next_group.to_string();
            continue;
        }
        return (next_group.to_string(), "--".to_string(), None, None, -1);
    }
    ("--".to_string(), "--".to_string(), None, None, -1)
}

fn resolve_dashboard_active_target<'a>(
    state: &'a HacAppState,
    s: &'static UiStrings,
) -> DashboardActiveTarget<'a> {
    if is_direct_mode(state) {
        return DashboardActiveTarget {
            headline: s.mode_direct.to_string(),
            secondary: s.mode_direct.to_string(),
            protocol_label: s.mode_direct.to_string(),
            protocol_badge: None,
            host_sub: None,
            latency_ms: -1,
            testing: false,
            profile_id: None,
            policy_group_tag: None,
            is_policy_group: false,
            is_smart: false,
            has_target: true,
            _marker: std::marker::PhantomData,
        };
    }

    let strip_emojis = state.settings.strip_group_emojis.unwrap_or(true);

    if state.settings.policy_groups_enabled.unwrap_or(false) {
        let rt_group = if !state.is_running() {
            None
        } else if !state.egress_target_group_tag.trim().is_empty() {
            state
                .runtime_groups
                .iter()
                .find(|g| g.tag == state.egress_target_group_tag)
                .or_else(|| state.runtime_groups.first())
        } else {
            state.runtime_groups.first()
        };

        if let Some(rg) = rt_group {
            let raw_target = if !rg.resolved.trim().is_empty() {
                rg.resolved.as_str()
            } else {
                rg.selected.as_str()
            };
            let (resolved_name, protocol_label, proto_badge, leaf_id, leaf_latency) =
                if raw_target.trim().eq_ignore_ascii_case("DIRECT") {
                    (
                        s.mode_direct.to_string(),
                        s.mode_direct.to_string(),
                        None,
                        None,
                        -1,
                    )
                } else if raw_target.trim().eq_ignore_ascii_case("BLOCK")
                    || raw_target.trim().eq_ignore_ascii_case("REJECT")
                {
                    (
                        s.outbound_block.to_string(),
                        s.outbound_block.to_string(),
                        None,
                        None,
                        -1,
                    )
                } else if let Some(pid) = crate::pages::node_reference_id(raw_target) {
                    if let Some(p) = state.profiles.iter().find(|p| p.id == pid) {
                        (
                            p.name.clone(),
                            protocol_short_tag(&p.protocol),
                            Some(p.protocol.clone()),
                            Some(p.id),
                            p.latency_ms,
                        )
                    } else {
                        (
                            s.traffic_deleted_node.to_string(),
                            "--".to_string(),
                            None,
                            None,
                            -1,
                        )
                    }
                } else {
                    let clean = raw_target
                        .trim()
                        .strip_prefix("pg:")
                        .unwrap_or(raw_target.trim());
                    (
                        if clean.is_empty() {
                            "--".to_string()
                        } else {
                            display_group_name(clean, strip_emojis)
                        },
                        "--".to_string(),
                        None,
                        None,
                        -1,
                    )
                };
            let latency_ms = if rg.delay_ms > 0 {
                rg.delay_ms
            } else {
                leaf_latency
            };
            let testing = state.testing_groups.contains(&rg.tag)
                || leaf_id.is_some_and(|id| state.testing_profile_ids.contains(&id));
            return DashboardActiveTarget {
                headline: display_group_name(&rg.tag, strip_emojis),
                secondary: resolved_name.clone(),
                protocol_label,
                protocol_badge: proto_badge,
                host_sub: Some(resolved_name),
                latency_ms,
                testing,
                profile_id: leaf_id,
                policy_group_tag: Some(rg.tag.clone()),
                is_policy_group: true,
                is_smart: false,
                has_target: true,
                _marker: std::marker::PhantomData,
            };
        }

        // Offline Policy Group Mode: prefer user-selected egress target group, else first in scope.
        let active_sub = state.active_outbound_group_id();
        let origin = state.policy_origin_for_group(active_sub).unwrap_or(0);
        let target_tag = state.egress_target_group_tag.trim();
        let cfg_group = (!target_tag.is_empty())
            .then(|| {
                state.policy_groups.iter().find(|g| {
                    g.origin_group_id.unwrap_or(0) == origin && !g.hidden && g.tag == target_tag
                })
            })
            .flatten()
            .or_else(|| {
                state
                    .policy_groups
                    .iter()
                    .filter(|g| g.origin_group_id.unwrap_or(0) == origin && !g.hidden)
                    .min_by_key(|g| (g.order_index, g.id))
            });
        if let Some(pg) = cfg_group {
            let (resolved_name, protocol_label, proto_badge, leaf_id, leaf_latency) =
                resolve_offline_policy_leaf(state, origin, &pg.tag, s);
            let testing = state.testing_groups.contains(&pg.tag)
                || leaf_id.is_some_and(|id| state.testing_profile_ids.contains(&id));
            return DashboardActiveTarget {
                headline: display_group_name(&pg.tag, strip_emojis),
                secondary: resolved_name.clone(),
                protocol_label,
                protocol_badge: proto_badge,
                host_sub: Some(resolved_name),
                latency_ms: leaf_latency,
                testing,
                profile_id: leaf_id,
                policy_group_tag: Some(pg.tag.clone()),
                is_policy_group: true,
                is_smart: false,
                has_target: true,
                _marker: std::marker::PhantomData,
            };
        }
    }

    if state.smart_active() {
        let target = state.smart_target();
        let eff_group = state
            .settings
            .smart_mode
            .effective_group_config(state.settings.smart_mode.active_group_id);
        let strategy = smart_strategy_label(&eff_group.strategy, s);
        let sub_label = target
            .map(|(p, _)| p.name.as_str())
            .filter(|name| !name.trim().is_empty())
            .unwrap_or(strategy)
            .to_string();
        let proto_short = target
            .map(|(p, _)| protocol_short_tag(&p.protocol))
            .unwrap_or_else(|| "Smart".to_string());
        return DashboardActiveTarget {
            headline: s.smart_mode_title.to_string(),
            secondary: sub_label.clone(),
            protocol_label: proto_short,
            protocol_badge: target.map(|(p, _)| p.protocol.clone()),
            host_sub: Some(sub_label),
            latency_ms: target.map_or(-1, |(_, ms)| ms),
            testing: false,
            profile_id: target.map(|(p, _)| p.id),
            policy_group_tag: None,
            is_policy_group: false,
            is_smart: true,
            has_target: true,
            _marker: std::marker::PhantomData,
        };
    }
    if let Some(p) = state.active_profile() {
        let host_text = if p.protocol.trim().eq_ignore_ascii_case("CHAIN") {
            let hops = p.config.chain_hops.as_ref().map(|h| h.len()).unwrap_or(0);
            match s.locale {
                ResolvedLocale::En => format!("{hops} hops"),
                _ => format!("{hops} 跳"),
            }
        } else if p.config.server.trim().is_empty() {
            "--".to_string()
        } else {
            format!("{}:{}", p.config.server, p.config.server_port)
        };
        let proto_short = protocol_short_tag(&p.protocol);
        DashboardActiveTarget {
            headline: if p.name.trim().is_empty() {
                s.no_node_selected.to_string()
            } else {
                p.name.clone()
            },
            secondary: proto_short.clone(),
            protocol_label: proto_short,
            protocol_badge: Some(p.protocol.clone()),
            host_sub: Some(host_text),
            latency_ms: p.latency_ms,
            testing: state.testing_profile_ids.contains(&p.id),
            profile_id: Some(p.id),
            policy_group_tag: None,
            is_policy_group: false,
            is_smart: false,
            has_target: true,
            _marker: std::marker::PhantomData,
        }
    } else {
        DashboardActiveTarget {
            headline: s.no_node_selected.to_string(),
            secondary: "--".to_string(),
            protocol_label: "--".to_string(),
            protocol_badge: None,
            host_sub: None,
            latency_ms: -1,
            testing: false,
            profile_id: None,
            policy_group_tag: None,
            is_policy_group: false,
            is_smart: false,
            has_target: false,
            _marker: std::marker::PhantomData,
        }
    }
}

fn mount_dashboard_policy_group_menu(
    state: &HacAppState,
    theme: &HacTheme,
    s: &'static UiStrings,
    layer: &mut Vec<El>,
) {
    let anchor_key = active_dashboard_node_btn_key(state.dashboard_style);
    if !state.is_popover_open(anchor_key) {
        return;
    }
    let choices = dashboard_policy_group_choices(state);
    if choices.len() <= 1 {
        return;
    }
    let strip_emojis = state.settings.strip_group_emojis.unwrap_or(true);
    let active_tag = resolve_dashboard_active_target(state, s).policy_group_tag;
    let mut items: Vec<PrismMenuItem<HacAppState>> = choices
        .into_iter()
        .map(|tag| {
            let selected = active_tag.as_deref() == Some(tag.as_str());
            let label = display_group_name(&tag, strip_emojis);
            let tag_click = tag.clone();
            PrismMenuItem::new(
                format!("dash-pg-switch-{tag}"),
                label,
                move |st: &mut HacAppState| {
                    st.egress_target_group_tag = tag_click.clone();
                    st.dispatch(AppCommand::SetEgressTargetGroup(tag_click.clone()));
                },
            )
            .selected(selected)
        })
        .collect();
    items.insert(
        0,
        PrismMenuItem::new(
            "dash-pg-locate",
            s.locate_current_node,
            |st: &mut HacAppState| {
                st.navigate(NavPage::PolicyGroups);
                super::proxies::locate_current_node(st, true);
            },
        )
        .glyph(HacGlyph::Locate),
    );
    prism_popover_menu(
        theme,
        anchor_key,
        true,
        Placement::BottomStart,
        items,
        |st: &mut HacAppState| st.close_popover(),
        layer,
    );
}

#[allow(clippy::too_many_arguments)]
fn build_dashboard_target_latency_button(
    theme: &HacTheme,
    key: String,
    target: &DashboardActiveTarget<'_>,
    timeout_label: &str,
    aria_label: &str,
    is_gpu: bool,
) -> Option<El> {
    if let Some(ref group_tag) = target.policy_group_tag {
        let t = &theme.tokens;
        let content = if target.testing {
            prism_ring_spinner_paced(theme, format!("{key}-spin"), 14.0, is_gpu)
        } else {
            let fg = if target.latency_ms > 0 {
                latency_colors(t, target.latency_ms).0
            } else {
                t.text_faint
            };
            text(format_latency_ms(target.latency_ms, timeout_label))
                .font(theme.ty.mono_sm)
                .color(fg)
                .single_line()
        };
        let gtag = group_tag.clone();
        return Some(
            el().key(key)
                .role("button")
                .label(aria_label)
                .focusable(true)
                .cursor(Cursor::Pointer)
                .px(6.0)
                .py(3.0)
                .radius(8.0)
                .hover_fill(t.hover)
                .on_press(move |st: &mut HacAppState| {
                    crate::pages::core_pages::policy_groups::request_group_test(st, &gtag);
                })
                .child(content),
        );
    }
    let pid = target.profile_id?;
    Some(build_dashboard_latency_button(
        theme,
        key,
        pid,
        target.latency_ms,
        target.testing,
        timeout_label,
        aria_label,
        is_gpu,
    ))
}

/// Unified Dashboard active-node latency trigger matching node cards (`proxies.rs`) 1:1:
/// same `<350ms` green / `<800ms` amber / `>=800ms` red palette and GPU-paced ring spinner while
/// testing.
#[allow(clippy::too_many_arguments)]
fn build_dashboard_latency_button(
    theme: &HacTheme,
    key: String,
    pid: i64,
    latency_ms: i64,
    testing: bool,
    timeout_label: &str,
    aria_label: &str,
    is_gpu: bool,
) -> El {
    let t = &theme.tokens;
    let content = if testing {
        prism_ring_spinner_paced(theme, format!("{key}-spin"), 14.0, is_gpu)
    } else {
        let fg = if latency_ms > 0 {
            latency_colors(t, latency_ms).0
        } else {
            t.text_faint
        };
        text(format_latency_ms(latency_ms, timeout_label))
            .font(theme.ty.mono_sm)
            .color(fg)
            .single_line()
    };

    el().key(key)
        .role("button")
        .label(aria_label)
        .focusable(true)
        .cursor(Cursor::Pointer)
        .px(6.0)
        .py(3.0)
        .radius(8.0)
        .hover_fill(t.hover)
        .on_press(move |st: &mut HacAppState| {
            if st.smart_active() {
                st.dispatch(AppCommand::SmartAction { reset: false });
            } else {
                st.testing_profile_ids.insert(pid);
                st.dispatch(AppCommand::TestNode(pid));
            }
        })
        .child(content)
}

/// 1:1 Electron Classic active node row (`DashboardPage.tsx` lines 855-920):
/// Integrated flat directly on the white/dark card (NO heavy `#F2F3F7` wrapper box),
/// `36×36` soft-blue globe icon well, bold name, neutral gray `t.block` protocol tag,
/// muted `server:port` host, plain semantic green/amber/red latency + `>` chevron.
fn build_active_node_selector_card(
    state: &HacAppState,
    theme: &HacTheme,
    s: &'static UiStrings,
    is_gpu: bool,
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
            .px(4.0)
            .py(6.0)
            .gap(10.0)
            .center_y()
            .justify_between()
            .radius(12.0)
            .hover_fill(t.hover)
            .on_press(|st: &mut HacAppState| st.navigate(NavPage::Proxies))
            .child(
                row()
                    .center_y()
                    .gap(8.0)
                    .child(hac_icon(HacGlyph::Route, 15.0, t.text_faint, false))
                    .child(
                        text(s.direct_mode_active_hint)
                            .font(theme.ty.caption)
                            .color(t.text_muted)
                            .truncate(),
                    ),
            )
            .child(hac_icon(HacGlyph::ChevronRight, 14.0, t.text_faint, false));
    }

    let target = resolve_dashboard_active_target(state, s);
    if !target.has_target {
        return row()
            .key("dash-select-node-empty")
            .role("button")
            .label(s.no_node_selected)
            .focusable(true)
            .cursor(Cursor::Pointer)
            .w_full()
            .px(4.0)
            .py(6.0)
            .gap(10.0)
            .center_y()
            .justify_between()
            .radius(12.0)
            .hover_fill(t.hover)
            .on_press(|st: &mut HacAppState| st.navigate(NavPage::Proxies))
            .child(
                row()
                    .grow(1.0)
                    .shrink()
                    .min_w(0.0)
                    .center_y()
                    .gap(12.0)
                    .child(
                        el().size(36.0, 36.0)
                            .radius(11.0)
                            .continuous_corners()
                            .fill(t.block)
                            .center()
                            .child(hac_icon(HacGlyph::Proxies, 17.0, t.text_muted, false))
                            .a11y_hidden(),
                    )
                    .child(
                        text(s.no_node_selected_hint)
                            .font(theme.ty.caption)
                            .color(t.text_muted)
                            .truncate(),
                    ),
            )
            .child(hac_icon(HacGlyph::ChevronRight, 14.0, t.text_faint, false));
    }

    let ping_key = if let Some(ref gtag) = target.policy_group_tag {
        format!("dash-active-pg-ping-{gtag}")
    } else {
        format!("dash-active-ping-{}", target.profile_id.unwrap_or(0))
    };
    let lat_btn = build_dashboard_target_latency_button(
        theme,
        ping_key,
        &target,
        s.timeout,
        s.test_latency,
        is_gpu,
    );
    let mut sub_row = row().center_y().gap(6.0).min_w(0.0);
    if let Some(ref proto) = target.protocol_badge {
        sub_row = sub_row.child(protocol_tag(theme, proto));
    }
    if let Some(ref host_text) = target.host_sub {
        sub_row = sub_row.child(if target.is_policy_group || target.is_smart {
            flag_text_inline(theme, host_text, theme.ty.caption, t.text_muted, 15.0, 10.0)
        } else {
            text(host_text.clone())
                .font(theme.ty.mono_sm)
                .color(t.text_muted)
                .truncate()
        });
    }
    let can_switch_pg = dashboard_policy_group_choices(state).len() > 1;
    let mut right_row = row().center_y().gap(4.0);
    if let Some(btn) = lat_btn {
        right_row = right_row.child(btn);
    }
    right_row = right_row.child(hac_icon(
        if can_switch_pg {
            HacGlyph::ChevronDown
        } else {
            HacGlyph::ChevronRight
        },
        14.0,
        t.text_faint,
        false,
    ));

    row()
        .w_full()
        .px(4.0)
        .py(4.0)
        .gap(10.0)
        .center_y()
        .justify_between()
        .radius(12.0)
        .hover_fill(t.hover)
        .child(
            row()
                .key("dash-switch-node")
                .role("button")
                .label(target.headline.clone())
                .focusable(true)
                .cursor(Cursor::Pointer)
                .grow(1.0)
                .shrink()
                .min_w(0.0)
                .center_y()
                .gap(12.0)
                .on_press(|st: &mut HacAppState| {
                    on_dashboard_target_press(st, "dash-switch-node");
                })
                .child(
                    el().size(36.0, 36.0)
                        .radius(11.0)
                        .continuous_corners()
                        .fill(t.primary.alpha(0.11))
                        .center()
                        .child(hac_icon(
                            if target.is_smart {
                                HacGlyph::Bolt
                            } else if target.is_policy_group {
                                HacGlyph::Route
                            } else {
                                HacGlyph::Proxies
                            },
                            18.0,
                            t.primary,
                            false,
                        ))
                        .a11y_hidden(),
                )
                .child(
                    col()
                        .grow(1.0)
                        .shrink()
                        .min_w(0.0)
                        .gap(3.0)
                        .child(flag_text_inline(
                            theme,
                            &target.headline,
                            theme.ty.row_title_medium,
                            t.text,
                            18.0,
                            12.0,
                        ))
                        .child(sub_row),
                ),
        )
        .child(right_row)
}

// ============================================================================
// Style 1 (Default, Image 1): LANDMARK — Panoramic Skyline + 1.45:1 Bento
// ============================================================================

fn build_landmark_layout(
    state: &HacAppState,
    theme: &HacTheme,
    s: &'static UiStrings,
    wide: bool,
    is_gpu: bool,
) -> El {
    let t = &theme.tokens;
    let cc = resolved_country_code(state);
    let running = state.is_running();
    let (dot_color, status_text) = status_dot_and_label(state, theme, s);

    let target = resolve_dashboard_active_target(state, s);
    let headline = target.headline.clone();
    let protocol_short = target.protocol_label.clone();
    let can_switch_pg = dashboard_policy_group_choices(state).len() > 1;

    let (sky_top_tint, sky_bot_tint) = match (theme.is_dark(), running) {
        (true, true) => (t.primary.alpha(0.20), t.primary.alpha(0.08)),
        (true, false) => (t.primary.alpha(0.09), t.primary.alpha(0.03)),
        (false, true) => (t.primary.alpha(0.14), t.primary.alpha(0.05)),
        (false, false) => (t.primary.alpha(0.06), t.primary.alpha(0.02)),
    };
    let sky_top = rune_kit::over(sky_top_tint, t.card);
    let sky_bot = rune_kit::over(sky_bot_tint, t.card);

    let mut status_sub = row()
        .key("dash-landmark-status-sub")
        .center_y()
        .gap(10.0)
        .child(
            row()
                .key("dash-landmark-status-pill")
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
    if !is_direct_mode(state) {
        if target.is_smart && !target.secondary.trim().is_empty() {
            status_sub = status_sub.child(
                flag_text_inline(
                    theme,
                    &target.secondary,
                    theme.ty.caption,
                    t.text_muted,
                    15.0,
                    10.0,
                )
                .key("dash-landmark-smart-sub"),
            );
        }
        let ping_key = if let Some(ref gtag) = target.policy_group_tag {
            format!("dash-active-pg-ping-{gtag}")
        } else {
            format!("dash-active-ping-{}", target.profile_id.unwrap_or(0))
        };
        if let Some(btn) = build_dashboard_target_latency_button(
            theme,
            ping_key,
            &target,
            s.timeout,
            s.test_latency,
            is_gpu,
        ) {
            status_sub = status_sub.child(btn);
        }
    }

    let hero_header = row()
        .w_full()
        .px(24.0)
        .pt(16.0)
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
                        .label(headline.clone())
                        .focusable(true)
                        .cursor(Cursor::Pointer)
                        .center_y()
                        .gap(6.0)
                        .on_press(|st: &mut HacAppState| {
                            on_dashboard_target_press(st, "dash-landmark-node-btn");
                        })
                        .child(flag_text_inline(
                            theme,
                            &headline,
                            theme.ty.hero_title,
                            t.text,
                            24.0,
                            16.0,
                        ))
                        .child(hac_icon(
                            if can_switch_pg {
                                HacGlyph::ChevronDown
                            } else {
                                HacGlyph::ChevronRight
                            },
                            16.0,
                            t.text_muted,
                            false,
                        )),
                )
                .child(status_sub),
        )
        .child(landmark_connect_pill(
            state,
            theme,
            s,
            "dash-landmark-connect",
            36.0,
        ));

    // Integrated lower telemetry dock (4 balanced columns + expandable EgressExpandedDrawer)
    let duration_val = if running {
        format_duration_ms(elapsed_connected_ms(state))
    } else {
        "--:--:--".to_string()
    };
    let dock_cell = |label: &str, value: String, mono: bool, grow: f32, border_left: bool| {
        let mut cell = col()
            .grow(grow)
            .shrink()
            .min_w(86.0)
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
            cell = cell.pl(16.0).border_sides([0.0, 0.0, 0.0, 1.0], t.divider);
        }
        cell
    };

    let dock_top = if wide {
        row()
            .w_full()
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
                el().grow(1.75)
                    .shrink()
                    .min_w(210.0)
                    .pl(16.0)
                    .border_sides([0.0, 0.0, 0.0, 1.0], t.divider)
                    .child(build_inline_egress(state, theme, s, true)),
            )
    } else {
        col()
            .w_full()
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

    let mut dock_section = col()
        .key("dash-landmark-dock")
        .w_full()
        .px(22.0)
        .py(13.0)
        .gap(12.0)
        .corners([22.0, 22.0, 0.0, 0.0])
        .continuous_corners()
        .fill(t.card)
        .child(dock_top.key("dash-dock-top"));
    if let Some(drawer) = build_egress_expanded_drawer(state, theme, s) {
        dock_section = dock_section.child(drawer);
    }

    // Continuous full-bleed sky stage behind `hero_header` + ultra-wide panoramic landmark art
    // (`2100×200`, aspect 10.5 -> zero vertical zoom or spire/sun cropping at fullscreen)
    // overlapping 28pt cleanly behind the top-rounded `rounded-t-[22px]` telemetry dock.
    let scenic_and_dock = col()
        .w_full()
        .pt(146.0)
        .child(
            el().key("dash-landmark-art")
                .pin(Some(0.0), Some(0.0), Some(0.0), None)
                .h(174.0)
                .child(panoramic_landmark_art(theme, &cc, running, 174.0)),
        )
        .child(dock_section);

    let hero_card = col()
        .w_full()
        .radius(t.radii.card_hero)
        .continuous_corners()
        .clip_rounded(t.radii.card_hero)
        .gradient(sky_top, sky_bot)
        .border(1.0, t.card_border)
        .child(hero_header)
        .child(scenic_and_dock);

    let left_traffic = build_throughput_and_footer_card(
        state,
        theme,
        s,
        "dashboard-landmark-chart",
        176.0,
        true,
        wide,
    );
    let right_controls = build_outbound_and_intake_card(state, theme, s);

    let lower_workspace = if wide {
        row()
            .w_full()
            .items_stretch()
            .gap(16.0)
            .child(
                col()
                    .grow(1.45)
                    .shrink()
                    .min_w(360.0)
                    .h_full()
                    .child(left_traffic),
            )
            .child(
                col()
                    .grow(1.0)
                    .shrink()
                    .min_w(280.0)
                    .h_full()
                    .child(right_controls),
            )
    } else {
        col()
            .w_full()
            .gap(16.0)
            .child(left_traffic)
            .child(right_controls)
    };

    col()
        .key("dash-layout-landmark")
        .w_full()
        .gap(16.0)
        .child(hero_card)
        .child(lower_workspace)
}

// ============================================================================
// Style 2 (Image 3): CLASSIC — 7:5 Split + 3-Col Intake Bar + Chart + 4 KPIs
// ============================================================================

fn build_classic_bento_layout(
    state: &HacAppState,
    theme: &HacTheme,
    s: &'static UiStrings,
    wide: bool,
    is_gpu: bool,
) -> El {
    let t = &theme.tokens;
    let running = state.is_running();
    let busy = state.connection_busy();
    let (dot_color, status_text) = status_dot_and_label(state, theme, s);
    let duration_str = format_compact_duration(elapsed_connected_ms(state));
    let mode_label = match outbound_mode_index(&state.settings.outbound_mode) {
        1 => s.mode_global,
        2 => s.mode_direct,
        _ => s.mode_rule,
    };
    let status_chip_text = if is_direct_mode(state) {
        mode_label.to_string()
    } else {
        intake_summary_label(state, s)
    };

    let mut sub_meta_row = row()
        .key("dash-classic-meta-row")
        .pl(24.0)
        .center_y()
        .gap(8.0)
        .child(tiny_tag_pill(theme, status_chip_text, None).key("dash-classic-intake-chip"));
    if running {
        sub_meta_row = sub_meta_row.child(
            text(duration_str)
                .key("dash-classic-duration")
                .font(theme.ty.mono_sm)
                .color(t.text_muted)
                .single_line(),
        );
    }

    // Top-Left Hero Card (zero horizontal divider cutting the card in half, 1:1 Electron Classic)
    // Only equalize the side-by-side cards. In a vertical stack each
    // card must contribute its own height before the proxy controls.
    let card_height = |item: El| if wide { item.h_full() } else { item };
    let hero_left_col = card_height(col().w_full())
        .padding(20.0)
        .gap(16.0)
        .justify_between()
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
                        .gap(6.0)
                        .child(
                            row()
                                .center_y()
                                .gap(8.0)
                                .child(pulsing_status_dot(dot_color, running))
                                .child(
                                    text(status_text)
                                        .font(theme.ty.hero_title)
                                        .color(t.text)
                                        .truncate(),
                                ),
                        )
                        .child(sub_meta_row),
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
                    HacAppState::toggle_connection,
                )),
        )
        .child(build_classic_egress_zone(state, theme, s));

    let hero_left = card_height(prism_grouped_card(theme, false, vec![hero_left_col]));

    let mode_idx = outbound_mode_index(&state.settings.outbound_mode);
    let mode_opts = [
        SegmentOption::new(s.mode_rule),
        SegmentOption::new(s.mode_global),
        SegmentOption::new(s.mode_direct),
    ];
    let hero_right = card_height(prism_grouped_card(
        theme,
        false,
        vec![
            card_height(col().w_full())
                .padding(20.0)
                .gap(14.0)
                .justify_between()
                .child(
                    col()
                        .w_full()
                        .gap(12.0)
                        .child(section_header_icon(
                            theme,
                            Some(HacGlyph::Tune),
                            s.outbound_mode,
                            None,
                        ))
                        .child(prism_segmented_control(
                            theme,
                            "dash-outbound-mode-seg",
                            &mode_opts,
                            mode_idx,
                            true,
                            select_outbound_mode,
                        )),
                )
                .child(build_active_node_selector_card(state, theme, s, is_gpu)),
        ],
    ));

    let top_row = if wide {
        row()
            .w_full()
            .items_stretch()
            .gap(16.0)
            .child(col().grow(7.0).shrink().min_w(320.0).child(hero_left))
            .child(col().grow(5.0).shrink().min_w(280.0).child(hero_right))
    } else {
        col().w_full().gap(16.0).child(hero_left).child(hero_right)
    };

    // Middle: 3-column pure white/dark neutral-border intake cards (1:1 Electron Classic)
    let intake_strip = row()
        .key("dash-classic-intake-strip")
        .w_full()
        .flex_wrap()
        .gap(14.0)
        .children(build_intake_rows_styled(state, theme, s, true));

    // Full-width spline chart card
    let chart_card = build_throughput_and_footer_card(
        state,
        theme,
        s,
        "dashboard-classic-chart",
        124.0,
        false,
        false,
    );

    // Bottom: 4 quiet 2-line minimal MetricTile cards (zero noisy 3rd sub-label lines!)
    let total_session = state
        .stats
        .downlink_total
        .max(0)
        .saturating_add(state.stats.uplink_total.max(0)) as u64;
    let mem_value = if running && state.stats.memory_bytes > 0 {
        format_bytes(state.stats.memory_bytes as u64)
    } else {
        "--".to_string()
    };
    let port = effective_mixed_port(state);

    let kpi_card = |key: &str,
                    glyph: HacGlyph,
                    label: &str,
                    value: String,
                    inline_tag: Option<&str>,
                    on_press: Option<fn(&mut HacAppState)>| {
        let mut val_row = row()
            .center_y()
            .gap(7.0)
            .min_w(0.0)
            .child(text(value).font(theme.ty.kpi).color(t.text).truncate());
        if let Some(tg) = inline_tag {
            val_row = val_row.child(tiny_tag_pill(theme, tg, Some(t.primary)));
        }

        let mut card = col()
            .key(key)
            .grow(1.0)
            .shrink()
            .min_w(160.0)
            .px(16.0)
            .py(14.0)
            .gap(10.0)
            .radius(22.0)
            .continuous_corners()
            .fill(t.card)
            .border(1.0, t.card_border)
            .child(
                row()
                    .w_full()
                    .center_y()
                    .justify_between()
                    .gap(6.0)
                    .child(
                        row()
                            .center_y()
                            .gap(6.0)
                            .child(hac_icon(glyph, 15.0, t.text_muted, false))
                            .child(
                                text(label)
                                    .font(theme.ty.caption_medium)
                                    .color(t.text_muted)
                                    .truncate(),
                            ),
                    )
                    .child(if on_press.is_some() {
                        hac_icon(HacGlyph::ChevronRight, 13.0, t.text_faint, false)
                    } else {
                        el().size(0.0, 0.0)
                    }),
            )
            .child(val_row);
        if let Some(cb) = on_press {
            card = card
                .role("button")
                .label(label)
                .focusable(true)
                .cursor(Cursor::Pointer)
                .hover_fill(t.hover)
                .on_press(cb);
        }
        card
    };

    let kpi_row = row()
        .w_full()
        .flex_wrap()
        .gap(14.0)
        .child(kpi_card(
            "dash-classic-kpi-traffic",
            HacGlyph::Traffic,
            s.session_traffic,
            format_bytes(total_session),
            None,
            Some(|st: &mut HacAppState| st.open_standalone_subpage(NavPage::TrafficStats)),
        ))
        .child(kpi_card(
            "dash-kpi-connections",
            HacGlyph::Connections,
            s.active_connections,
            state.stats.active_connections.max(0).to_string(),
            None,
            Some(|st: &mut HacAppState| st.open_standalone_subpage(NavPage::Connections)),
        ))
        .child(kpi_card(
            "dash-classic-kpi-memory",
            HacGlyph::Memory,
            s.core_memory,
            mem_value,
            None,
            None,
        ))
        .child(kpi_card(
            "dash-classic-kpi-local-proxy",
            HacGlyph::LocalProxy,
            s.local_proxy,
            format!(":{port}"),
            state.settings.allow_lan.then_some("LAN"),
            Some(|st: &mut HacAppState| st.open_local_proxy_dialog()),
        ));

    col()
        .key("dash-layout-classic")
        .w_full()
        .gap(14.0)
        .child(top_row)
        .child(intake_strip)
        .child(chart_card)
        .child(kpi_row)
}

// ============================================================================
// Style 3 (Image 4): FOCUS — 316pt Dual-Squircle Sanctuary + Right Stack
// ============================================================================

fn build_focus_minimal_layout(
    state: &HacAppState,
    theme: &HacTheme,
    s: &'static UiStrings,
    wide: bool,
    is_gpu: bool,
) -> El {
    let t = &theme.tokens;
    let running = state.is_running();
    let busy = state.connection_busy();
    let (dot_color, status_text) = status_dot_and_label(state, theme, s);
    let timer_str = if running {
        format_duration_ms(elapsed_connected_ms(state))
    } else {
        "00:00:00".to_string()
    };

    let mut sanctuary_footer = col()
        .w_full()
        .pt(14.0)
        .gap(10.0)
        .border_sides([1.0, 0.0, 0.0, 0.0], t.divider)
        .child(
            el().key("dash-focus-sanctuary-egress")
                .w_full()
                .child(build_inline_egress(state, theme, s, true)),
        );
    if let Some(drawer) = build_egress_expanded_drawer(state, theme, s) {
        sanctuary_footer = sanctuary_footer.child(drawer);
    }

    let sanctuary_card = prism_grouped_card(
        theme,
        false,
        vec![
            col()
                .w_full()
                .h_full()
                .padding(22.0)
                .gap(20.0)
                .justify_between()
                .items_center()
                .child(
                    col()
                        .items_center()
                        .gap(6.0)
                        .pt(6.0)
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
                            164.0,
                            if running {
                                s.tap_to_disconnect
                            } else {
                                s.tap_to_connect
                            },
                            HacAppState::toggle_connection,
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
                .child(sanctuary_footer),
        ],
    );

    let mode_idx = outbound_mode_index(&state.settings.outbound_mode);
    let mode_opts = [
        SegmentOption::new(s.mode_rule),
        SegmentOption::new(s.mode_global),
        SegmentOption::new(s.mode_direct),
    ];

    // Right top card: inline Node/Group + Protocol/Resolved + Latency left | 216pt sliding mode control right + 3 intake rows
    let target = resolve_dashboard_active_target(state, s);
    let cc = resolved_country_code(state);
    let node_title = target.headline.clone();
    let can_switch_pg = dashboard_policy_group_choices(state).len() > 1;

    let shown_focus_title = strip_matching_leading_flag(&node_title, &cc);
    let mut focus_node_left = row()
        .key("dash-focus-node-btn")
        .role("button")
        .label(node_title.clone())
        .focusable(true)
        .cursor(Cursor::Pointer)
        .grow(1.0)
        .shrink()
        .min_w(160.0)
        .center_y()
        .gap(9.0)
        .on_press(|st: &mut HacAppState| {
            on_dashboard_target_press(st, "dash-focus-node-btn");
        })
        .child(country_flag_svg(theme, &cc, 26.0, 17.0));
    if !shown_focus_title.is_empty() {
        focus_node_left = focus_node_left.child(flag_text_inline(
            theme,
            shown_focus_title,
            theme.ty.row_title_medium,
            t.text,
            18.0,
            12.0,
        ));
    }
    focus_node_left = focus_node_left.child(hac_icon(
        if can_switch_pg {
            HacGlyph::ChevronDown
        } else {
            HacGlyph::ChevronRight
        },
        14.0,
        t.text_faint,
        false,
    ));

    if !is_direct_mode(state) {
        if target.is_policy_group || target.is_smart {
            if target.is_smart
                && let Some(ref proto) = target.protocol_badge
            {
                focus_node_left = focus_node_left.child(protocol_color_badge(theme, proto));
            }
            let shown_secondary = strip_matching_leading_flag(&target.secondary, &cc);
            if !shown_secondary.is_empty() {
                focus_node_left = focus_node_left.child(flag_text_inline(
                    theme,
                    shown_secondary,
                    theme.ty.caption,
                    t.text_muted,
                    15.0,
                    10.0,
                ));
            }
        } else if let Some(ref proto) = target.protocol_badge {
            focus_node_left = focus_node_left.child(protocol_color_badge(theme, proto));
        }
    }

    let mut focus_top_right = row().center_y().gap(8.0);
    if !is_direct_mode(state) {
        let ping_key = if let Some(ref gtag) = target.policy_group_tag {
            format!("dash-focus-pg-ping-{gtag}")
        } else {
            format!("dash-focus-ping-{}", target.profile_id.unwrap_or(0))
        };
        if let Some(btn) = build_dashboard_target_latency_button(
            theme,
            ping_key,
            &target,
            s.timeout,
            s.test_latency,
            is_gpu,
        ) {
            focus_top_right = focus_top_right.child(btn);
        }
    }
    focus_top_right = focus_top_right.child(el().w(216.0).child(prism_segmented_control(
        theme,
        "dash-focus-mode-seg",
        &mode_opts,
        mode_idx,
        true,
        select_outbound_mode,
    )));

    let right_controls = prism_grouped_card(
        theme,
        false,
        vec![
            col()
                .w_full()
                .padding(18.0)
                .gap(13.0)
                .child(
                    row()
                        .w_full()
                        .flex_wrap()
                        .center_y()
                        .justify_between()
                        .gap(10.0)
                        .child(focus_node_left)
                        .child(focus_top_right),
                )
                .child(
                    col()
                        .key("dash-focus-intake-stack")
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
        .child(build_throughput_and_footer_card(
            state,
            theme,
            s,
            "dashboard-focus-chart",
            150.0,
            true,
            false,
        ));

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
// Style 4 (Image 5): COMPACT — Unified Inspector Card w/ 7-Row KV Table
// ============================================================================

fn build_compact_layout(
    state: &HacAppState,
    theme: &HacTheme,
    s: &'static UiStrings,
    wide: bool,
    is_gpu: bool,
) -> El {
    let t = &theme.tokens;
    let running = state.is_running();
    let (dot_color, _) = status_dot_and_label(state, theme, s);
    let target = resolve_dashboard_active_target(state, s);
    let active_name = target.headline.clone();
    let mode_idx = outbound_mode_index(&state.settings.outbound_mode);
    let mode_opts = [
        SegmentOption::new(s.mode_rule),
        SegmentOption::new(s.mode_global),
        SegmentOption::new(s.mode_direct),
    ];
    let duration_val = if running {
        format_duration_ms(elapsed_connected_ms(state))
    } else {
        "--:--:--".to_string()
    };

    let can_switch_pg = dashboard_policy_group_choices(state).len() > 1;
    let mut top_left = if wide {
        row().grow(1.0).shrink()
    } else {
        row().w_full()
    }
    .min_w(0.0)
    .center_y()
    .gap(10.0)
    .child(pulsing_status_dot(dot_color, running))
    .child(
        row()
            .key("dash-compact-node-btn")
            .shrink()
            .role("button")
            .label(active_name.clone())
            .focusable(true)
            .cursor(Cursor::Pointer)
            .center_y()
            .gap(5.0)
            .min_w(0.0)
            .on_press(|st: &mut HacAppState| {
                on_dashboard_target_press(st, "dash-compact-node-btn");
            })
            .child(flag_text_inline(
                theme,
                &active_name,
                theme.ty.card_title,
                t.text,
                18.0,
                12.0,
            ))
            .child(hac_icon(
                if can_switch_pg {
                    HacGlyph::ChevronDown
                } else {
                    HacGlyph::ChevronRight
                },
                14.0,
                t.text_faint,
                false,
            )),
    );
    if !is_direct_mode(state) {
        if target.is_smart && !target.secondary.trim().is_empty() {
            top_left = top_left.child(
                flag_text_inline(
                    theme,
                    &target.secondary,
                    theme.ty.caption,
                    t.text_muted,
                    15.0,
                    10.0,
                )
                .key("dash-compact-smart-sub"),
            );
        }
        let ping_key = if let Some(ref gtag) = target.policy_group_tag {
            format!("dash-compact-pg-ping-{gtag}")
        } else {
            format!("dash-compact-ping-{}", target.profile_id.unwrap_or(0))
        };
        if let Some(btn) = build_dashboard_target_latency_button(
            theme,
            ping_key,
            &target,
            s.timeout,
            s.test_latency,
            is_gpu,
        ) {
            top_left = top_left.child(btn);
        }
    }
    top_left = top_left.child(
        text(duration_val.clone())
            .key("dash-compact-duration")
            .font(theme.ty.mono_sm)
            .color(t.text_muted)
            .single_line(),
    );

    let top_bar = row()
        .w_full()
        .flex_wrap()
        .px(22.0)
        .py(14.0)
        .center_y()
        .justify_between()
        .gap(12.0)
        .child(top_left)
        .child(
            row()
                .center_y()
                .gap(10.0)
                .child(el().w(210.0).child(prism_segmented_control(
                    theme,
                    "dash-compact-mode-seg",
                    &mode_opts,
                    mode_idx,
                    true,
                    select_outbound_mode,
                )))
                .child(landmark_connect_pill(
                    state,
                    theme,
                    s,
                    "dash-compact-connect",
                    34.0,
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
        "--".to_string()
    };
    let port = effective_mixed_port(state);
    let protocol_short = target.protocol_label.clone();

    let (down, up, timestamps) = collect_speed_series(state);
    let mut left_egress = col()
        .w_full()
        .pt(14.0)
        .gap(10.0)
        .border_sides([1.0, 0.0, 0.0, 0.0], t.divider)
        .child(
            el().key("dash-compact-egress-inline")
                .w_full()
                .child(build_inline_egress(state, theme, s, false)),
        );
    if let Some(drawer) = build_egress_expanded_drawer(state, theme, s) {
        left_egress = left_egress.child(drawer);
    }

    let left_pane = col()
        .grow(1.38)
        .shrink()
        .min_w(320.0)
        .padding(20.0)
        .gap(14.0)
        .child(build_speed_header(state, theme, s))
        .child(el().grow(1.0).w_full().child(throughput_line_chart_static(
            theme,
            &ThroughputChartSpec {
                key: "dashboard-compact-chart",
                label: s.network_speed,
                timestamps: &timestamps,
                download_bps: &down,
                upload_bps: &up,
                download_label: s.traffic_download_label,
                upload_label: s.traffic_upload_label,
                height: 290.0,
                hovered: None,
            },
        )))
        .child(left_egress);

    // 7-row Electron CompactRow key-value inspector with 18pt inset hairlines
    let compact_row = |key: &str,
                       label: &str,
                       value: String,
                       tag: Option<&str>,
                       on_press: Option<fn(&mut HacAppState)>| {
        let mut right = row().center_y().gap(6.0);
        if let Some(tg) = tag {
            right = right.child(tiny_tag_pill(theme, tg, Some(t.primary)));
        }
        right = right.child(text(value).font(theme.ty.mono).color(t.text).single_line());
        if on_press.is_some() {
            right = right.child(hac_icon(HacGlyph::ChevronRight, 13.0, t.text_faint, false));
        }

        let mut r = row()
            .key(key)
            .w_full()
            .px(18.0)
            .py(10.0)
            .center_y()
            .justify_between()
            .gap(12.0)
            .child(
                text(label)
                    .font(theme.ty.caption)
                    .color(t.text_muted)
                    .truncate(),
            )
            .child(right);
        if let Some(cb) = on_press {
            r = r
                .role("button")
                .label(label)
                .focusable(true)
                .cursor(Cursor::Pointer)
                .hover_fill(t.hover)
                .on_press(cb);
        }
        r
    };

    let kv_rows = col()
        .w_full()
        .pb(4.0)
        .child(compact_row(
            "dash-compact-kv-intake",
            s.dashboard_intake_label,
            intake_summary_label(state, s),
            None,
            None,
        ))
        .child(hairline_divider_inset(theme, 18.0, 18.0))
        .child(compact_row(
            "dash-compact-kv-protocol",
            s.dashboard_protocol_label,
            protocol_short,
            None,
            None,
        ))
        .child(hairline_divider_inset(theme, 18.0, 18.0))
        .child(compact_row(
            "dash-compact-kv-duration",
            s.dashboard_duration_label,
            duration_val,
            None,
            None,
        ))
        .child(hairline_divider_inset(theme, 18.0, 18.0))
        .child(compact_row(
            "dash-compact-kv-traffic",
            s.session_traffic,
            format_bytes(total_session),
            None,
            Some(|st: &mut HacAppState| st.open_standalone_subpage(NavPage::TrafficStats)),
        ))
        .child(hairline_divider_inset(theme, 18.0, 18.0))
        .child(compact_row(
            "dash-kpi-connections",
            s.active_connections,
            state.stats.active_connections.max(0).to_string(),
            None,
            Some(|st: &mut HacAppState| st.open_standalone_subpage(NavPage::Connections)),
        ))
        .child(hairline_divider_inset(theme, 18.0, 18.0))
        .child(compact_row(
            "dash-compact-kv-memory",
            s.core_memory,
            mem_value,
            None,
            None,
        ))
        .child(hairline_divider_inset(theme, 18.0, 18.0))
        .child(compact_row(
            "dash-compact-kv-proxy",
            s.local_proxy,
            format!(":{port}"),
            state.settings.allow_lan.then_some("LAN"),
            Some(|st: &mut HacAppState| st.open_local_proxy_dialog()),
        ));

    let mut right_pane = col()
        .grow(1.0)
        .shrink()
        .min_w(260.0)
        .justify_between()
        .child(
            col()
                .key("dash-compact-intake-stack")
                .w_full()
                .padding(18.0)
                .gap(8.0)
                .children(build_intake_rows(state, theme, s)),
        )
        .child(hairline_divider(theme))
        .child(kv_rows);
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
    layer: &mut Vec<El>,
) -> El {
    mount_dashboard_policy_group_menu(state, theme, s, layer);
    let wide = state.stage_width(cx.window_width()) >= 820.0;
    let is_gpu = cx.renderer_kind().is_gpu();
    let notices = build_notices(state, theme, s);

    let body = match state.dashboard_style {
        DashboardStyle::Landmark => build_landmark_layout(state, theme, s, wide, is_gpu),
        DashboardStyle::Classic => build_classic_bento_layout(state, theme, s, wide, is_gpu),
        DashboardStyle::Focus => build_focus_minimal_layout(state, theme, s, wide, is_gpu),
        DashboardStyle::Compact => build_compact_layout(state, theme, s, wide, is_gpu),
    };

    // Keep stable keys on both the optional notices container and dashboard body so
    // appearing/disappearing notices never shift child indices and remount `body` (zero flicker).
    let mut root = col().key("dash-root").w_full().gap(12.0);
    if !notices.is_empty() {
        root = root.child(
            col()
                .key("dash-notices")
                .w_full()
                .gap(8.0)
                .children(notices),
        );
    }
    root.child(el().key("dash-body").w_full().child(body))
}

#[cfg(test)]
mod tests {
    use std::sync::mpsc;

    use super::*;
    use crate::app_state::LaunchOptions;
    use crate::commands::CommandBus;
    use hacbox_core_client::{CoreState, EgressIpInfo, ProxyProfile};
    use hacbox_ui::{PaletteId, ResolvedAppearance};
    use rune::{Env, Runtime};

    #[test]
    fn local_address_uses_the_configured_port_until_the_listener_reports_one() {
        let mut st = HacAppState::default();
        st.status.mixed_port = 0;
        st.settings.mixed_port = 0;
        assert_eq!(effective_mixed_port(&st), 2080);
        st.settings.mixed_port = 3128;
        assert_eq!(effective_mixed_port(&st), 3128);
        st.status.mixed_port = 1080;
        assert_eq!(effective_mixed_port(&st), 1080);
    }

    #[test]
    fn ip_meter_never_synthesizes_a_score() {
        let theme = HacTheme::from_resolved(ResolvedAppearance::Light, PaletteId::Blue);
        let mut info = EgressIpInfo::default();
        assert_eq!(risk_points(&info), None);
        for (key, word, zh_cn, zh_tw, lit) in [
            ("CLEAN", "Clean", "极佳", "極佳", 4),
            ("GOOD", "Good", "良好", "良好", 3),
            ("MODERATE", "Fair", "一般", "一般", 2),
            ("RISKY", "Risky", "高风险", "高風險", 1),
        ] {
            info.quality = key.into();
            let (level, _, count) = quality_meta(&info, &theme, ResolvedLocale::En).unwrap();
            assert_eq!((level.as_str(), count), (word, lit));
            let (cn_level, _, _) = quality_meta(&info, &theme, ResolvedLocale::ZhCn).unwrap();
            assert_eq!(cn_level.as_str(), zh_cn);
            let (tw_level, _, _) = quality_meta(&info, &theme, ResolvedLocale::ZhTw).unwrap();
            assert_eq!(tw_level.as_str(), zh_tw);
            assert_eq!(risk_points(&info), None);
        }
        for risk in [0., 0.12, 8., 100.] {
            info.abuser_score = Some(risk);
            assert_eq!(risk_points(&info), Some(risk));
        }
    }

    #[test]
    fn inline_egress_keeps_the_grade_when_space_allows() {
        fn view(st: &HacAppState, _: &mut Cx<HacAppState>) -> El {
            let theme = HacTheme::from_resolved(ResolvedAppearance::Light, PaletteId::Blue);
            let s = hacbox_ui::i18n::strings_for(ResolvedLocale::En);
            build_inline_egress(st, &theme, s, false)
        }
        let (tx, _rx) = mpsc::channel();
        let mut st = HacAppState::new(
            CommandBus::new(tx),
            LaunchOptions::default(),
            String::new(),
            String::new(),
        );
        st.egress_ip = Some(EgressIpInfo {
            ip: "192.0.2.1".into(),
            quality: "GOOD".into(),
            source: "ip-api.com".into(),
            ..Default::default()
        });
        let mut rt = Runtime::new(st, view, (520., 160.), Env::new(false, 1.));
        rt.frame(0.);
        let labels: Vec<_> = rt.elements().into_iter().filter_map(|e| e.text).collect();
        assert!(labels.iter().any(|v| v == "Good"));
        assert!(!labels.iter().any(|v| v.contains('%')));
    }

    #[test]
    fn classic_meter_and_drawer_show_only_the_winning_source_score() {
        fn view(st: &HacAppState, _: &mut Cx<HacAppState>) -> El {
            let theme = HacTheme::from_resolved(ResolvedAppearance::Light, PaletteId::Blue);
            let s = hacbox_ui::i18n::strings_for(ResolvedLocale::En);
            build_classic_egress_zone(st, &theme, s)
        }
        let (tx, _rx) = mpsc::channel();
        let mut st = HacAppState::new(
            CommandBus::new(tx),
            LaunchOptions::default(),
            String::new(),
            String::new(),
        );
        st.egress_ip = Some(EgressIpInfo {
            ip: "192.0.2.1".into(),
            ip_type: "DATACENTER".into(),
            quality: "GOOD".into(),
            source: "ip-api.com".into(),
            is_direct: true,
            ..Default::default()
        });
        // Classic's half-width card at 1280px leaves 549px for the drawer.
        let mut rt = Runtime::new(st, view, (549., 420.), Env::new(false, 1.));
        rt.frame(0.);
        let (x, y) = rt
            .find("dash-egress-expand")
            .expect("expand without org or ASN");
        rt.pointer_down(x, y);
        rt.pointer_up(x, y);
        rt.frame(0.05);
        assert!(rt.state.dashboard_egress_expanded);
        let texts = |rt: &Runtime<HacAppState>| {
            rt.elements()
                .into_iter()
                .filter_map(|e| e.text)
                .collect::<Vec<_>>()
        };
        let unscored = texts(&rt);
        let rating = rt
            .elements()
            .into_iter()
            .find(|e| e.key.as_deref() == Some("dash-egress-rating"))
            .unwrap();
        assert!(
            rating.rect[2] >= 148.,
            "rating column clipped: {:?}",
            rating.rect
        );
        assert!(unscored.iter().any(|t| t == "Good"));
        assert!(!unscored.iter().any(|t| t.contains('%')));
        for (quality, risk, meter, rating) in [
            ("GOOD", 0., "Good Risk 0%", "Good (Risk 0/100)"),
            ("GOOD", 8., "Good Risk 8%", "Good (Risk 8/100)"),
            ("GOOD", 0.12, "Good Risk 0.12%", "Good (Risk 0.12/100)"),
            ("RISKY", 78., "Risky 78%", "Risky (Risk 78/100)"),
        ] {
            rt.update(|st, _| {
                let info = st.egress_ip.as_mut().unwrap();
                info.source = "ipquery.io".into();
                info.quality = quality.into();
                info.abuser_score = Some(risk);
            });
            rt.frame(0.05);
            let scored = texts(&rt);
            assert!(
                !scored.iter().any(|t| t.contains('·')),
                "unexpected middle dot: {scored:?}"
            );
            for item in [meter, rating, "Datacenter", "ipquery.io"] {
                assert!(
                    scored.iter().any(|t| t == item),
                    "missing {item}: {scored:?}"
                );
            }
        }
        rt.update(|st, _| {
            let info = st.egress_ip.as_mut().unwrap();
            info.source = "ipapi.is".into();
            info.quality = "RISKY".into();
            info.abuser_score = Some(8.);
        });
        rt.frame(0.05);
        let labels = texts(&rt);
        assert!(labels.iter().any(|v| v == "Risky"));
        assert!(labels.iter().any(|v| v == "Risky (Abuse rate 8%)"));
        assert!(!labels.iter().any(|v| v == "Risky 8%"));
        assert!(!labels.iter().any(|v| v.contains("92%")));
    }

    #[test]
    fn egress_quality_scheme_a_localized_and_compact_inline_labels() {
        fn classic_zh_cn(st: &HacAppState, _: &mut Cx<HacAppState>) -> El {
            let theme = HacTheme::from_resolved(ResolvedAppearance::Light, PaletteId::Blue);
            let s = hacbox_ui::i18n::strings_for(ResolvedLocale::ZhCn);
            build_classic_egress_zone(st, &theme, s)
        }
        fn classic_zh_tw(st: &HacAppState, _: &mut Cx<HacAppState>) -> El {
            let theme = HacTheme::from_resolved(ResolvedAppearance::Light, PaletteId::Blue);
            let s = hacbox_ui::i18n::strings_for(ResolvedLocale::ZhTw);
            build_classic_egress_zone(st, &theme, s)
        }
        fn compact_inline(st: &HacAppState, _: &mut Cx<HacAppState>) -> El {
            let theme = HacTheme::from_resolved(ResolvedAppearance::Light, PaletteId::Blue);
            let s = st.strings();
            build_inline_egress(st, &theme, s, true)
        }

        let make_state = |lang: &str, quality: &str, risk: Option<f64>, source: &str| {
            let (tx, _rx) = mpsc::channel();
            let mut st = HacAppState::new(
                CommandBus::new(tx),
                LaunchOptions::default(),
                String::new(),
                String::new(),
            );
            st.settings.language = lang.into();
            st.dashboard_egress_expanded = true;
            st.egress_ip = Some(EgressIpInfo {
                ip: "192.0.2.10".into(),
                ip_type: "DATACENTER".into(),
                quality: quality.into(),
                source: source.into(),
                abuser_score: risk,
                ..Default::default()
            });
            st
        };

        let texts = |rt: &Runtime<HacAppState>| -> Vec<String> {
            rt.elements().into_iter().filter_map(|e| e.text).collect()
        };

        // ZH-CN: CLEAN / GOOD / FAIR / RISK + expanded drawer, zero middle dots.
        for (quality, risk, want_meter, want_drawer) in [
            ("CLEAN", 0., "极佳 风险 0%", "极佳 (风险 0/100)"),
            ("GOOD", 0., "良好 风险 0%", "良好 (风险 0/100)"),
            ("MODERATE", 45., "一般 风险 45%", "一般 (风险 45/100)"),
            ("RISKY", 78., "高风险 78%", "高风险 (风险 78/100)"),
        ] {
            let mut rt = Runtime::new(
                make_state("zh-CN", quality, Some(risk), "ipquery.io"),
                classic_zh_cn,
                (720., 420.),
                Env::new(false, 1.),
            );
            rt.frame(0.);
            let labels = texts(&rt);
            assert!(
                !labels.iter().any(|t| t.contains('·')),
                "unexpected middle dot: {labels:?}"
            );
            assert!(
                labels.iter().any(|t| t == want_meter),
                "missing meter {want_meter:?} in {labels:?}"
            );
            assert!(
                labels.iter().any(|t| t == want_drawer),
                "missing drawer {want_drawer:?} in {labels:?}"
            );
        }

        // ZH-TW: GOOD / RISK
        for (quality, risk, want_meter, want_drawer) in [
            ("GOOD", 0., "良好 風險 0%", "良好 (風險 0/100)"),
            ("RISKY", 78., "高風險 78%", "高風險 (風險 78/100)"),
        ] {
            let mut rt = Runtime::new(
                make_state("zh-TW", quality, Some(risk), "ipquery.io"),
                classic_zh_tw,
                (720., 420.),
                Env::new(false, 1.),
            );
            rt.frame(0.);
            let labels = texts(&rt);
            assert!(!labels.iter().any(|t| t.contains('·')));
            assert!(labels.iter().any(|t| t == want_meter), "{labels:?}");
            assert!(labels.iter().any(|t| t == want_drawer), "{labels:?}");
        }

        // Compact inline mode: explicit risk label instead of bare 100%, and no % on ipapi.is.
        for (lang, risk, want) in [
            ("zh-CN", 0., "风险 0%"),
            ("zh-TW", 0., "風險 0%"),
            ("en", 8., "Risk 8%"),
        ] {
            let mut rt = Runtime::new(
                make_state(lang, "GOOD", Some(risk), "ipquery.io"),
                compact_inline,
                (480., 160.),
                Env::new(false, 1.),
            );
            rt.frame(0.);
            let labels = texts(&rt);
            assert!(labels.iter().any(|t| t == want), "{labels:?}");
            assert!(!labels.iter().any(|t| t == "100%"), "{labels:?}");
            assert!(!labels.iter().any(|t| t.contains('·')), "{labels:?}");
        }
        let mut rt_ipapi = Runtime::new(
            make_state("zh-CN", "GOOD", Some(0.), "ipapi.is"),
            compact_inline,
            (480., 160.),
            Env::new(false, 1.),
        );
        rt_ipapi.frame(0.);
        assert!(!texts(&rt_ipapi).iter().any(|t| t.contains('%')));
    }

    #[test]
    fn dashboard_outbound_mode_glides_and_egress_retry_works_pure_cpu() {
        let (tx, rx) = mpsc::channel();
        let mut st = HacAppState::new(
            CommandBus::new(tx),
            LaunchOptions::default(),
            "0.3.0".to_string(),
            "/tmp/hacbox".to_string(),
        );
        st.platform = PlatformKind::Windows;
        st.settings.outbound_mode = "RULE".to_string();
        st.status.state = CoreState::Stopped;
        st.last_direct_country_code = Some("CN".to_string());
        st.profiles.push(ProxyProfile {
            id: 1,
            name: "[新加坡] VLESS-01".to_string(),
            protocol: "vless".to_string(),
            latency_ms: 42,
            ..Default::default()
        });
        st.settings.selected_profile_id = 1;

        // Point 11: When stopped, landmark MUST use `last_direct_country_code` ("CN"),
        // NEVER infer "SG" from `selected_profile.name`!
        assert_eq!(resolved_country_code(&st), "CN");
        // Before first probe completes (`egress_has_probed == false`), show detecting (NOT failed!)
        assert_eq!(
            egress_empty_status_label(&st, st.strings()),
            st.strings().egress_detecting
        );

        // When proxy connected, live direct egress MUST NOT match proxy route -> infer node "SG"
        st.status.state = CoreState::Running;
        st.egress_ip = Some(EgressIpInfo {
            ip: "203.0.113.10".to_string(),
            country_code: "CN".to_string(),
            is_direct: true,
            ..Default::default()
        });
        assert_eq!(resolved_country_code(&st), "SG");

        // Reset to stopped + failed probe to test clickable retry + Point 3 mode spring glide
        st.status.state = CoreState::Stopped;
        st.egress_ip = None;
        st.egress_loading = false;
        st.egress_has_probed = true;
        st.egress_error = Some("timeout".to_string());
        assert_eq!(
            egress_empty_status_label(&st, st.strings()),
            st.strings().egress_tap_to_retry
        );

        fn dash_view(s: &HacAppState, cx: &mut Cx<HacAppState>) -> El {
            let theme = HacTheme::from_resolved(ResolvedAppearance::Light, PaletteId::Blue);
            let mut layer = Vec::new();
            let ui = view_dashboard(s, &theme, s.strings(), cx, &mut layer);
            rune_kit::root(
                col()
                    .key("dash-test-root")
                    .w_full()
                    .h_full()
                    .padding(16.0)
                    .fill(theme.tokens.page)
                    .child(ui),
                layer,
            )
        }

        let mut rt = Runtime::new(st, dash_view, (1100.0, 760.0), Env::new(false, 1.0));
        rt.frame(0.0);

        let rect_of = |rt: &Runtime<HacAppState>, key: &str| -> [f32; 4] {
            rt.elements()
                .into_iter()
                .find(|e| e.key.as_deref() == Some(key))
                .unwrap_or_else(|| panic!("missing element {key}"))
                .rect
        };

        // Click clickable retry label -> dispatches forced InspectEgress
        let retry_r = rect_of(&rt, "dash-inline-egress-retry");
        rt.pointer_move(retry_r[0] + 10.0, retry_r[1] + 10.0);
        rt.pointer_down(retry_r[0] + 10.0, retry_r[1] + 10.0);
        rt.pointer_up(retry_r[0] + 10.0, retry_r[1] + 10.0);
        rt.frame(0.016);
        let cmds: Vec<AppCommand> = rx.try_iter().collect();
        assert!(
            cmds.iter().any(|c| matches!(
                c,
                AppCommand::InspectEgress {
                    force: true,
                    delay_ms: 0,
                    retry_step: 0
                }
            )),
            "clicking retry label must dispatch forced InspectEgress: {cmds:?}"
        );

        // Point 3: Click segment 2 ("直连") -> optimistic mutation + multi-frame spring glide!
        let start_x = rect_of(&rt, "dash-outbound-mode-seg-thumb")[0];
        let seg2 = rect_of(&rt, "dash-outbound-mode-seg-2");
        rt.pointer_move(seg2[0] + seg2[2] * 0.5, seg2[1] + seg2[3] * 0.5);
        rt.pointer_down(seg2[0] + seg2[2] * 0.5, seg2[1] + seg2[3] * 0.5);
        rt.pointer_up(seg2[0] + seg2[2] * 0.5, seg2[1] + seg2[3] * 0.5);
        rt.frame(0.032);
        assert_eq!(rt.state.settings.outbound_mode, "DIRECT");
        rt.frame(0.075);
        let mid_x = rect_of(&rt, "dash-outbound-mode-seg-thumb")[0];
        rt.frame(0.60);
        rt.frame(1.20);
        let end_x = rect_of(&rt, "dash-outbound-mode-seg-thumb")[0];
        assert!(
            end_x > start_x + 40.0 && mid_x > start_x + 2.0 && mid_x < end_x - 2.0,
            "outbound mode thumb must slide smoothly: start={start_x} mid={mid_x} end={end_x}"
        );

        let png = rt
            .capture_subtree_pixels("dash-test-root")
            .expect("dashboard must pass CpuFirst::Only with 0 NeedsGpu")
            .to_png()
            .expect("PNG encode");
        assert!(png.starts_with(b"\x89PNG\r\n\x1a\n"));
    }

    #[test]
    fn classic_and_focus_throughput_cards_do_not_stretch_or_clip_footer() {
        let (tx, _rx) = mpsc::channel();
        let make_state = |style: DashboardStyle| {
            let mut st = HacAppState::new(
                CommandBus::new(tx.clone()),
                LaunchOptions::default(),
                "0.3.0".to_string(),
                "/tmp/hacbox".to_string(),
            );
            st.platform = PlatformKind::Windows;
            st.dashboard_style = style;
            st.settings.dashboard_style = style.as_code().to_string();
            st.settings.outbound_mode = "RULE".to_string();
            st.status.state = CoreState::Running;
            st.profiles.push(ProxyProfile {
                id: 1,
                name: "[SG] VLESS-01".to_string(),
                protocol: "vless".to_string(),
                latency_ms: 42,
                ..Default::default()
            });
            st.settings.selected_profile_id = 1;
            st
        };

        fn dash_view(s: &HacAppState, cx: &mut Cx<HacAppState>) -> El {
            let theme = HacTheme::from_resolved(ResolvedAppearance::Light, PaletteId::Blue);
            let mut layer = Vec::new();
            let ui = view_dashboard(s, &theme, s.strings(), cx, &mut layer);
            rune_kit::root(
                col()
                    .key("dash-test-root")
                    .w_full()
                    .h_full()
                    .padding(16.0)
                    .fill(theme.tokens.page)
                    .child(ui),
                layer,
            )
        }

        let rect_of = |rt: &Runtime<HacAppState>, key: &str| -> [f32; 4] {
            rt.elements()
                .into_iter()
                .find(|e| e.key.as_deref() == Some(key))
                .unwrap_or_else(|| panic!("missing element {key}"))
                .rect
        };

        for (vw, vh) in [(1120.0, 740.0), (1280.0, 800.0)] {
            // Classic Bento: chart card must stay compact and KPI row must sit directly below it
            // inside the viewport (no 100% h_full blank void pushing KPIs offscreen).
            let mut rt = Runtime::new(
                make_state(DashboardStyle::Classic),
                dash_view,
                (vw, vh),
                Env::new(false, 1.0),
            );
            rt.frame(0.0);
            let chart_r = rect_of(&rt, "dashboard-classic-chart");
            let kpi_r = rect_of(&rt, "dash-classic-kpi-traffic");
            let gap_below_chart = kpi_r[1] - (chart_r[1] + chart_r[3]);
            assert!(
                (0.0..80.0).contains(&gap_below_chart),
                "Classic ({vw}x{vh}): huge blank void below chart ({gap_below_chart}pt), chart={chart_r:?}, kpi={kpi_r:?}"
            );
            assert!(
                kpi_r[1] + kpi_r[3] <= vh + 24.0,
                "Classic ({vw}x{vh}): KPI row pushed outside viewport: kpi={kpi_r:?}"
            );

            // Focus Minimal: 4-metric footer must sit right below the chart and stay inside viewport.
            let mut rt_focus = Runtime::new(
                make_state(DashboardStyle::Focus),
                dash_view,
                (vw, vh),
                Env::new(false, 1.0),
            );
            rt_focus.frame(0.0);
            let f_chart = rect_of(&rt_focus, "dashboard-focus-chart");
            let f_kpi = rect_of(&rt_focus, "dash-kpi-traffic");
            let f_gap = f_kpi[1] - (f_chart[1] + f_chart[3]);
            assert!(
                (0.0..60.0).contains(&f_gap),
                "Focus ({vw}x{vh}): huge blank void between chart and footer ({f_gap}pt), chart={f_chart:?}, footer={f_kpi:?}"
            );
            assert!(
                f_kpi[1] + f_kpi[3] <= vh,
                "Focus ({vw}x{vh}): 4-metric footer clipped below viewport: footer={f_kpi:?}"
            );
        }
    }

    #[test]
    fn policy_mode_dashboard_opens_switcher_popover_and_shows_leaf_protocol() {
        use hacbox_core_client::{OutboundGroupSnapshot, PolicyGroup};

        let (tx, rx) = mpsc::channel();
        let mut st = HacAppState::new(
            CommandBus::new(tx),
            LaunchOptions::default(),
            "0.3.0".to_string(),
            "/tmp/hacbox".to_string(),
        );
        st.platform = PlatformKind::Windows;
        st.page = NavPage::Dashboard;
        st.dashboard_style = DashboardStyle::Landmark;
        st.settings.outbound_mode = "RULE".to_string();
        st.settings.policy_groups_enabled = Some(true);
        st.status.state = CoreState::Running;
        st.profiles.push(ProxyProfile {
            id: 1,
            group_id: 1,
            name: "[新加坡] VMess".to_string(),
            protocol: "vmess".to_string(),
            latency_ms: 95,
            ..Default::default()
        });
        st.profiles.push(ProxyProfile {
            id: 2,
            group_id: 1,
            name: "[东京] SS".to_string(),
            protocol: "shadowsocks".to_string(),
            latency_ms: 120,
            ..Default::default()
        });
        st.set_runtime_groups(vec![
            OutboundGroupSnapshot {
                tag: "主选择".to_string(),
                group_type: "selector".to_string(),
                selected: "自动优选".to_string(),
                resolved: "node_1".to_string(),
                chain: vec!["自动优选".to_string(), "node_1".to_string()],
                delay_ms: 95,
                selectable: true,
                all: vec!["自动优选".to_string()],
                delays: None,
            },
            OutboundGroupSnapshot {
                tag: "AI 服务".to_string(),
                group_type: "selector".to_string(),
                selected: "node_2".to_string(),
                resolved: "node_2".to_string(),
                chain: vec!["node_2".to_string()],
                delay_ms: 120,
                selectable: true,
                all: vec!["node_2".to_string()],
                delays: None,
            },
        ]);

        // Landmark country inference resolves `node_1` -> `[新加坡] VMess` -> "SG"
        assert_eq!(resolved_country_code(&st), "SG");
        // Protocol cell must show true protocol ("VMess"), NOT node name ("[新加坡] VMess")
        let target = resolve_dashboard_active_target(&st, st.strings());
        assert_eq!(target.headline, "主选择");
        assert_eq!(target.protocol_label, "VMess");

        fn dash_view(s: &HacAppState, cx: &mut Cx<HacAppState>) -> El {
            let theme = HacTheme::from_resolved(ResolvedAppearance::Light, PaletteId::Blue);
            let mut layer = Vec::new();
            let ui = view_dashboard(s, &theme, s.strings(), cx, &mut layer);
            rune_kit::root(
                col()
                    .key("dash-pg-test-root")
                    .w_full()
                    .h_full()
                    .padding(16.0)
                    .fill(theme.tokens.page)
                    .child(ui),
                layer,
            )
        }

        let mut rt = Runtime::new(st, dash_view, (1200.0, 760.0), Env::new(false, 1.0));
        rt.frame(0.0);

        // Landmark dock renders "VMess" and does NOT render "[新加坡] VMess" in the protocol slot
        assert!(
            rt.elements()
                .iter()
                .any(|e| e.text.as_deref() == Some("VMess"))
        );
        assert!(
            !rt.elements()
                .iter()
                .any(|e| e.text.as_deref() == Some("[新加坡] VMess"))
        );

        // Clicking hero headline opens Policy Group switcher popover (does NOT jump to Proxies!)
        let (x, y) = rt.find("dash-landmark-node-btn").expect("hero btn");
        rt.pointer_down(x, y);
        rt.pointer_up(x, y);
        rt.frame(0.05);
        assert_eq!(rt.state.page, NavPage::Dashboard);
        assert!(rt.find("dash-pg-switch-AI 服务").is_some());
        assert!(rt.find("dash-pg-locate").is_some());

        // Picking "AI 服务" switches active target group and updates protocol to "SS"
        let (sx, sy) = rt.find("dash-pg-switch-AI 服务").expect("AI option");
        rt.pointer_down(sx, sy);
        rt.pointer_up(sx, sy);
        rt.frame(0.05);
        assert_eq!(rt.state.egress_target_group_tag, "AI 服务");
        assert!(matches!(
            rx.try_recv(),
            Ok(AppCommand::SetEgressTargetGroup(ref tag)) if tag == "AI 服务"
        ));
        assert!(
            rt.elements()
                .iter()
                .any(|e| e.text.as_deref() == Some("SS"))
        );

        // Offline nested chain resolution: 主选择 -> pg:自动优选 -> node:1 resolves "VMess"
        rt.update(|s, _| {
            s.status.state = CoreState::Stopped;
            s.set_runtime_groups(vec![]);
            s.egress_target_group_tag.clear();
            s.policy_groups = vec![
                PolicyGroup {
                    id: 1,
                    tag: "主选择".to_string(),
                    selected: "pg:自动优选".to_string(),
                    order_index: 0,
                    ..Default::default()
                },
                PolicyGroup {
                    id: 2,
                    tag: "自动优选".to_string(),
                    selected: "node:1".to_string(),
                    order_index: 1,
                    ..Default::default()
                },
            ];
        });
        let offline_target = resolve_dashboard_active_target(&rt.state, rt.state.strings());
        assert_eq!(offline_target.protocol_label, "VMess");

        // Single-group policy mode navigates to NavPage::PolicyGroups (not NavPage::Proxies)
        rt.update(|s, _| {
            s.policy_groups.truncate(1);
            s.close_popover();
        });
        rt.frame(0.05);
        let (x2, y2) = rt.find("dash-landmark-node-btn").expect("hero btn");
        rt.pointer_down(x2, y2);
        rt.pointer_up(x2, y2);
        rt.frame(0.05);
        assert_eq!(rt.state.page, NavPage::PolicyGroups);
    }

    #[test]
    fn score_text_normalizes_negative_zero_and_trims_ipapi_source() {
        assert_eq!(score_text(-0.0), "0");
        assert_eq!(score_text(0.0), "0");
        assert_eq!(score_text(0.004), "<0.01");
        assert_eq!(score_text(99.995), ">99.99");
        assert_eq!(score_text(8.5), "8.5");

        let info = EgressIpInfo {
            source: " ipapi.is ".into(),
            quality: "GOOD".into(),
            abuser_score: Some(-0.0),
            ..Default::default()
        };
        assert!(is_ipapi_source(&info));

        let (tx, _rx) = mpsc::channel();
        let mut st = HacAppState::new(
            CommandBus::new(tx),
            LaunchOptions::default(),
            String::new(),
            String::new(),
        );
        st.settings.language = "zh-CN".into();
        st.dashboard_egress_expanded = true;
        st.egress_ip = Some(EgressIpInfo {
            ip: "198.51.100.42".into(),
            country_code: "US".into(),
            org: "Example Cloud".into(),
            ip_type: "DATACENTER".into(),
            quality: "GOOD".into(),
            source: " ipapi.is ".into(),
            abuser_score: Some(-0.0),
            ..Default::default()
        });

        fn classic_egress(st: &HacAppState, _: &mut Cx<HacAppState>) -> El {
            let theme = HacTheme::from_resolved(ResolvedAppearance::Light, PaletteId::Blue);
            let s = hacbox_ui::i18n::strings_for(ResolvedLocale::ZhCn);
            build_classic_egress_zone(st, &theme, s)
        }

        let mut rt = Runtime::new(st, classic_egress, (840.0, 420.0), Env::new(false, 1.0));
        rt.frame(0.0);
        let elems = rt.elements();
        let labels: Vec<&str> = elems.iter().filter_map(|e| e.text.as_deref()).collect();
        // Trimmed ipapi.is suppresses `%` on the meter and uses `滥用率 0%` (not `-0%`) in drawer.
        assert!(labels.contains(&"良好"), "missing grade: {labels:?}");
        assert!(
            labels.contains(&"良好 (滥用率 0%)"),
            "expected trimmed ipapi.is + normalized 0%: {labels:?}"
        );
        assert!(
            !labels.iter().any(|l| l.contains("-0")),
            "must never format -0.0 as -0: {labels:?}"
        );

        // Row 2 column headers (`类型`, `IP 评级`, `完整 IP`, `探测源`) must top-align cleanly.
        let y_of = |label: &str| -> f32 {
            elems
                .iter()
                .find(|e| e.text.as_deref() == Some(label))
                .unwrap_or_else(|| panic!("missing drawer header {label:?}"))
                .rect[1]
        };
        let y_type = y_of("类型");
        let y_rating = y_of("IP 评级");
        let y_full_ip = y_of("完整 IP");
        let y_source = y_of("探测源");
        assert!(
            (y_type - y_full_ip).abs() <= 0.5
                && (y_rating - y_full_ip).abs() <= 0.5
                && (y_source - y_full_ip).abs() <= 0.5,
            "egress drawer Row 2 headers must top-align: type={y_type}, rating={y_rating}, full_ip={y_full_ip}, source={y_source}"
        );
        // V-06: Row 1 displays 4th Route ("出口") field with proxy/direct provenance and zero middle dots.
        assert!(
            labels.contains(&"出口") && labels.contains(&"代理出口"),
            "expected V-06 Route field in expanded drawer Row 1: {labels:?}"
        );
        assert!(
            !labels.iter().any(|l| l.contains('·')
                || l.contains('・')
                || (l.contains('•') && !l.contains("•••"))),
            "egress drawer must never contain middle dots: {labels:?}"
        );
    }

    #[test]
    fn smart_dashboard_classic_sub_row_and_focus_duplicate_flag_stripping() {
        use hacbox_core_client::{OutboundGroupSnapshot, ProxyGroup};

        let make_smart_state = |style: DashboardStyle, running: bool| {
            let (tx, _rx) = mpsc::channel();
            let mut st = HacAppState::new(
                CommandBus::new(tx),
                LaunchOptions::default(),
                "0.3.2".to_string(),
                "/tmp/hacbox".to_string(),
            );
            st.platform = PlatformKind::Windows;
            st.page = NavPage::Dashboard;
            st.dashboard_style = style;
            st.settings.language = "zh-CN".to_string();
            st.settings.outbound_mode = "RULE".to_string();
            st.settings.policy_groups_enabled = Some(false);
            st.settings.selected_group_id = 1;
            st.settings.smart_mode.enabled = true;
            st.settings.smart_mode.active = true;
            st.settings.smart_mode.active_group_id = 1;
            st.settings.smart_mode.strategy = "balanced".to_string();
            st.status.state = if running {
                CoreState::Running
            } else {
                CoreState::Stopped
            };
            st.groups = vec![ProxyGroup {
                id: 1,
                name: "Alpha".to_string(),
                ..Default::default()
            }];
            st.profiles = vec![ProxyProfile {
                id: 101,
                group_id: 1,
                name: "🇭🇰 HK-VLESS-01".to_string(),
                protocol: "VLESS".to_string(),
                latency_ms: 88,
                ..Default::default()
            }];
            if running {
                st.set_runtime_groups(vec![OutboundGroupSnapshot {
                    tag: "proxy".to_string(),
                    group_type: "smart".to_string(),
                    selected: "node_101".to_string(),
                    resolved: "node_101".to_string(),
                    delay_ms: 88,
                    ..Default::default()
                }]);
            }
            st
        };

        fn dash_view(s: &HacAppState, cx: &mut Cx<HacAppState>) -> El {
            let theme = HacTheme::from_resolved(ResolvedAppearance::Light, PaletteId::Blue);
            let mut layer = Vec::new();
            let ui = view_dashboard(s, &theme, s.strings(), cx, &mut layer);
            rune_kit::root(
                col()
                    .key("dash-smart-test-root")
                    .w_full()
                    .h_full()
                    .padding(16.0)
                    .fill(theme.tokens.page)
                    .child(ui),
                layer,
            )
        }

        // Running Classic: headline is "Smart 节点", sub-row shows [VLESS] + HK-VLESS-01 (via flag_text_inline).
        let st_classic = make_smart_state(DashboardStyle::Classic, true);
        let target = resolve_dashboard_active_target(&st_classic, st_classic.strings());
        assert!(target.is_smart);
        assert_eq!(target.headline, "Smart 节点");
        assert_eq!(target.protocol_badge.as_deref(), Some("VLESS"));
        assert_eq!(target.host_sub.as_deref(), Some("🇭🇰 HK-VLESS-01"));
        assert_eq!(target.protocol_label, "VLESS");

        let mut rt_classic =
            Runtime::new(st_classic, dash_view, (1200.0, 760.0), Env::new(false, 1.0));
        rt_classic.frame(0.0);
        let classic_texts: Vec<String> = rt_classic
            .elements()
            .into_iter()
            .filter_map(|e| e.text)
            .collect();
        assert!(classic_texts.iter().any(|t| t == "Smart 节点"));
        assert!(classic_texts.iter().any(|t| t == "VLESS"));
        assert!(classic_texts.iter().any(|t| t == "HK-VLESS-01"));
        assert!(!classic_texts.iter().any(|t| t == "🇭🇰 HK-VLESS-01"));

        // Stopped Classic: sub-row shows strategy fallback ("均衡"), never empty.
        let st_stopped = make_smart_state(DashboardStyle::Classic, false);
        let stopped_target = resolve_dashboard_active_target(&st_stopped, st_stopped.strings());
        assert_eq!(stopped_target.headline, "Smart 节点");
        assert_eq!(stopped_target.host_sub.as_deref(), Some("均衡"));

        // Running Focus: matching leading HK flag is stripped so Focus renders a single HK flag + "Smart 节点" + "VLESS" + "HK-VLESS-01".
        let st_focus = make_smart_state(DashboardStyle::Focus, true);
        assert_eq!(resolved_country_code(&st_focus), "HK");
        let mut rt_focus = Runtime::new(st_focus, dash_view, (1200.0, 760.0), Env::new(false, 1.0));
        rt_focus.frame(0.0);
        let focus_texts: Vec<String> = rt_focus
            .elements()
            .into_iter()
            .filter_map(|e| e.text)
            .collect();
        assert!(focus_texts.iter().any(|t| t == "Smart 节点"));
        assert!(focus_texts.iter().any(|t| t == "VLESS"));
        assert!(focus_texts.iter().any(|t| t == "HK-VLESS-01"));
        assert!(!focus_texts.iter().any(|t| t.contains("🇭🇰")));
    }

    #[test]
    fn resolved_country_code_returns_world_on_smart_miss_or_untagged_target() {
        use hacbox_core_client::{OutboundGroupSnapshot, ProxyGroup};

        let (tx, _rx) = mpsc::channel();
        let mut st = HacAppState::new(
            CommandBus::new(tx),
            LaunchOptions::default(),
            "0.3.2".to_string(),
            "/tmp/hacbox".to_string(),
        );
        st.settings.outbound_mode = "RULE".to_string();
        st.settings.policy_groups_enabled = Some(false);
        st.settings.selected_group_id = 1;
        st.settings.selected_profile_id = 101;
        st.settings.smart_mode.enabled = true;
        st.settings.smart_mode.active = true;
        st.settings.smart_mode.active_group_id = 1;
        st.status.state = CoreState::Running;
        st.groups = vec![ProxyGroup {
            id: 1,
            name: "Alpha".to_string(),
            ..Default::default()
        }];
        st.profiles = vec![
            ProxyProfile {
                id: 101,
                group_id: 1,
                name: "🇺🇸 US-Selected-Stale".to_string(),
                protocol: "VLESS".to_string(),
                ..Default::default()
            },
            ProxyProfile {
                id: 102,
                group_id: 1,
                name: "Relay-NoCountry-01".to_string(),
                protocol: "VLESS".to_string(),
                ..Default::default()
            },
        ];

        // 1. Smart active with no smart_target yet: must return "WORLD", never "" or stale "US".
        assert!(st.smart_target().is_none());
        assert_eq!(resolved_country_code(&st), "WORLD");

        // 2. Smart target resolves to a profile lacking any country token: must return "WORLD".
        st.set_runtime_groups(vec![OutboundGroupSnapshot {
            tag: "proxy".to_string(),
            group_type: "smart".to_string(),
            selected: "node_102".to_string(),
            resolved: "node_102".to_string(),
            ..Default::default()
        }]);
        assert!(st.smart_target().is_some());
        assert_eq!(resolved_country_code(&st), "WORLD");

        // 3. Matching live egress_ip overrides the fallback with its country code.
        st.egress_ip = Some(EgressIpInfo {
            country_code: "jp".to_string(),
            is_direct: false,
            ..Default::default()
        });
        assert_eq!(resolved_country_code(&st), "JP");
    }
}
