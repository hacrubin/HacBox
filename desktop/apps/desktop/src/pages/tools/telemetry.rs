//! Telemetry & diagnostics screens (1:1 Electron `TrafficStatsPage`, `ConnectionsPage`, `LogsPage`):
//! - TrafficStats: `•••` filter popover (Proxy/Direct toggles + Minimum threshold modal + Reset),
//!   stacked capsule bar chart (`traffic_stacked_bar_chart`), 3-tab (`应用/域名/节点`) ranked rows
//!   with dual split bars and click-to-expand 2×2 breakdown drawers.
//! - Connections: single-row filter + search toolbar, 2-line rich `PrismGroupedCard` rows with
//!   `[分流]` Quick-Route modal trigger, `[+ 透明代理 / + TUN 分应用]` quick-add pill, and red `×`.
//! - Logs: non-destructive Pause (`frozen_logs`), single-row level + search toolbar, newest-first
//!   clean `PrismCard` without redundant badges or nested scroll frames.

use std::time::{SystemTime, UNIX_EPOCH};

use hacbox_core_client::{ActiveConnection, CoreLogEntry, PerAppEntry};
use hacbox_ui::{
    HacGlyph, HacTheme, Placement, PrismButtonSize, PrismButtonVariant, PrismMenuItem,
    ResolvedLocale, SegmentOption, StatusTone, ToastTone, TrafficStackedBarChartSpec,
    TrafficStackedBarEntry, UiStrings, app_icon_tile, empty_state, format_bytes,
    format_timestamp_hms, hac_icon, hairline_divider, hairline_divider_inset, prism_card,
    prism_embedded_header, prism_group_label, prism_grouped_card, prism_pill_button,
    prism_popover_menu, prism_segmented_control, prism_sticky_page_for, prism_toolbar,
    prism_top_icon_button, search_pill, status_badge, status_dot, tiny_tag_pill,
    traffic_split_bar_minimal, traffic_stacked_bar_chart,
};
use rune::{Color, Cursor, Cx, El, Tx, col, el, row, text};

use crate::app_state::{ConfirmDialogState, HacAppState, QuickRouteDraft};
use crate::commands::AppCommand;
use crate::pages::tool_pages::show_embedded_detail_header;

fn extract_domain_suffix(domain: &str) -> String {
    let trimmed = domain.trim().trim_end_matches('.');
    if trimmed.is_empty() || trimmed.parse::<std::net::IpAddr>().is_ok() {
        return String::new();
    }
    let parts: Vec<&str> = trimmed.split('.').filter(|p| !p.is_empty()).collect();
    if parts.len() <= 2 {
        return trimmed.to_string();
    }
    let last2 = format!("{}.{}", parts[parts.len() - 2], parts[parts.len() - 1]);
    let sld = parts[parts.len() - 2].to_ascii_lowercase();
    if matches!(sld.as_str(), "co" | "com" | "net" | "org" | "edu" | "gov") && parts.len() >= 3 {
        format!("{}.{last2}", parts[parts.len() - 3])
    } else {
        last2
    }
}

fn quick_add_connection_app(st: &mut HacAppState, conn: &ActiveConnection) {
    let use_winbridge =
        st.bridge_supported() && st.settings.win_bridge_enabled && !st.settings.tun_enabled;
    let use_tun_per_app = st.settings.tun_enabled && st.settings.per_app_enabled;
    if !use_winbridge && !use_tun_per_app {
        return;
    }
    let proc_path = conn.process.trim();
    let proc_name = conn.process_name.trim();
    let (match_mode, pattern, display_name) = if !proc_path.is_empty() {
        let name = if !proc_name.is_empty() {
            proc_name.to_string()
        } else {
            proc_path
                .rsplit(['\\', '/'])
                .next()
                .unwrap_or(proc_path)
                .to_string()
        };
        ("exact_path".to_string(), proc_path.to_string(), name)
    } else if !proc_name.is_empty() {
        (
            "process_name".to_string(),
            proc_name.to_string(),
            proc_name.to_string(),
        )
    } else {
        return;
    };

    let now_id = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_millis())
        .unwrap_or(0);
    let new_entry = PerAppEntry {
        id: format!("conn-{now_id}-{display_name}"),
        name: display_name.clone(),
        exec_path: proc_path.to_string(),
        match_mode: match_mode.clone(),
        pattern: pattern.clone(),
        icon_path: None,
        enabled: true,
    };

    if use_winbridge {
        let mut entries = st.settings.win_bridge_entries.clone();
        if !entries
            .iter()
            .any(|e| e.pattern.eq_ignore_ascii_case(&pattern))
        {
            entries.push(new_entry);
            st.settings.win_bridge_entries = entries.clone();
            st.dispatch(AppCommand::SaveWinBridge {
                enabled: true,
                entries,
                bundles: st.settings.win_bridge_bundles.clone(),
            });
            st.push_toast(
                ToastTone::Success,
                format!("{}: {display_name}", st.strings().conn_add_winbridge),
            );
        }
    } else {
        let mut entries = st.active_tun_entries().to_vec();
        if !entries
            .iter()
            .any(|e| e.pattern.eq_ignore_ascii_case(&pattern))
        {
            entries.push(new_entry);
            let bundles = st.active_tun_bundles().to_vec();
            let bypass_mode = st.settings.per_app_bypass_mode;
            st.settings.per_app_enabled = true;
            st.settings.per_app_entries = entries.clone();
            if bypass_mode {
                st.settings.per_app_bypass_entries = Some(entries.clone());
            } else {
                st.settings.per_app_proxy_entries = Some(entries.clone());
            }
            st.dispatch(AppCommand::SaveAppProxy {
                enabled: true,
                bypass_mode,
                entries,
                bundles,
            });
            st.push_toast(
                ToastTone::Success,
                format!("{}: {display_name}", st.strings().conn_add_app_proxy),
            );
        }
    }
}

struct RankRowData {
    key: String,
    label: String,
    glyph: HacGlyph,
    icon_data: Option<String>,
    protocol_badge: Option<String>,
    proxy_up: u64,
    proxy_down: u64,
    direct_up: u64,
    direct_down: u64,
    is_node_tab: bool,
}

fn find_installed_app_icon(
    state: &HacAppState,
    process_path: Option<&str>,
    app_id: &str,
    label: &str,
) -> Option<String> {
    let norm = |s: &str| s.trim().replace('/', "\\").to_ascii_lowercase();
    let basename = |s: &str| {
        s.trim()
            .rsplit(['\\', '/'])
            .next()
            .unwrap_or("")
            .to_ascii_lowercase()
    };
    let target_path = process_path.map(norm).filter(|p| !p.is_empty());
    let target_base = process_path
        .map(basename)
        .filter(|b| !b.is_empty())
        .or_else(|| {
            let b = basename(app_id);
            (!b.is_empty()).then_some(b)
        });
    let label_lower = label.trim().to_ascii_lowercase();

    for app in &state.installed_apps {
        let Some(ref icon) = app.icon_data else {
            continue;
        };
        if icon.trim().is_empty() {
            continue;
        }
        if let Some(ref tp) = target_path
            && norm(&app.exec_path) == *tp
        {
            return Some(icon.clone());
        }
        if let Some(ref tb) = target_base
            && basename(&app.exec_path) == *tb
        {
            return Some(icon.clone());
        }
        if !label_lower.is_empty() && app.name.trim().to_ascii_lowercase() == label_lower {
            return Some(icon.clone());
        }
    }
    None
}

impl RankRowData {
    fn filtered_total(&self, show_proxy: bool, show_direct: bool) -> u64 {
        let p = if show_proxy {
            self.proxy_up.saturating_add(self.proxy_down)
        } else {
            0
        };
        let d = if show_direct {
            self.direct_up.saturating_add(self.direct_down)
        } else {
            0
        };
        p.saturating_add(d)
    }

    fn proxy_total(&self) -> u64 {
        self.proxy_up.saturating_add(self.proxy_down)
    }

    fn direct_total(&self) -> u64 {
        self.direct_up.saturating_add(self.direct_down)
    }

    fn total_down(&self, show_proxy: bool, show_direct: bool) -> u64 {
        (if show_proxy { self.proxy_down } else { 0 }).saturating_add(if show_direct {
            self.direct_down
        } else {
            0
        })
    }

    fn total_up(&self, show_proxy: bool, show_direct: bool) -> u64 {
        (if show_proxy { self.proxy_up } else { 0 }).saturating_add(if show_direct {
            self.direct_up
        } else {
            0
        })
    }
}

pub fn view_traffic_stats(
    state: &HacAppState,
    theme: &HacTheme,
    s: &'static UiStrings,
    cx: &mut Cx<HacAppState>,
    layer: &mut Vec<El>,
) -> El {
    let stage_w = state.stage_width(cx.window_width());
    let show_embed_hdr = show_embedded_detail_header(state, stage_w);
    let t = &theme.tokens;
    let ts = &state.traffic_stats;
    let show_proxy = state.tools.traffic_show_proxy;
    let show_direct = state.tools.traffic_show_direct;
    let min_bytes = state.tools.traffic_min_bytes;

    let proxy_up = ts.proxy_up.max(0) as u64;
    let proxy_down = ts.proxy_down.max(0) as u64;
    let direct_up = ts.direct_up.max(0) as u64;
    let direct_down = ts.direct_down.max(0) as u64;

    let proxy_total = proxy_up.saturating_add(proxy_down);
    let direct_total = direct_up.saturating_add(direct_down);
    let visible_total = (if show_proxy { proxy_total } else { 0 }).saturating_add(if show_direct {
        direct_total
    } else {
        0
    });
    let visible_down = (if show_proxy { proxy_down } else { 0 }).saturating_add(if show_direct {
        direct_down
    } else {
        0
    });
    let visible_up = (if show_proxy { proxy_up } else { 0 }).saturating_add(if show_direct {
        direct_up
    } else {
        0
    });
    let has_any_history = ts.total_bytes > 0 || !ts.apps.is_empty() || !ts.buckets.is_empty();

    // Header `•••` filter popover menu
    let more_key = "traffic-more-btn";
    let more_open = state.is_popover_open(more_key);
    let more_btn = prism_top_icon_button(
        theme,
        more_key,
        HacGlyph::More,
        s.traffic_filter_min_label,
        more_open,
        false,
        move |st: &mut HacAppState| st.toggle_popover(more_key),
    );
    if more_open {
        let min_label = if min_bytes > 0 {
            format!(
                "{} (≥ {})",
                s.traffic_filter_min_label,
                format_bytes(min_bytes)
            )
        } else {
            s.traffic_filter_min_label.to_string()
        };
        let mut items = vec![
            PrismMenuItem::new(
                "traffic-more-proxy",
                s.proxy_traffic,
                |st: &mut HacAppState| {
                    if st.tools.traffic_show_direct {
                        st.tools.traffic_show_proxy = !st.tools.traffic_show_proxy;
                    }
                },
            )
            .selected(show_proxy)
            .disabled(show_proxy && !show_direct),
            PrismMenuItem::new(
                "traffic-more-direct",
                s.direct_traffic,
                |st: &mut HacAppState| {
                    if st.tools.traffic_show_proxy {
                        st.tools.traffic_show_direct = !st.tools.traffic_show_direct;
                    }
                },
            )
            .selected(show_direct)
            .disabled(show_direct && !show_proxy),
            PrismMenuItem::new(
                "traffic-more-threshold",
                min_label,
                |st: &mut HacAppState| {
                    st.open_traffic_filter();
                },
            )
            .glyph(HacGlyph::Filter)
            .divider_before(true),
        ];
        if has_any_history {
            items.push(
                PrismMenuItem::new(
                    "traffic-more-reset",
                    s.traffic_reset_history_btn,
                    move |st: &mut HacAppState| {
                        st.open_confirm(ConfirmDialogState {
                            title: s.traffic_reset_history_btn.to_string(),
                            description: s.traffic_stats_title.to_string(),
                            confirm_label: s.confirm.to_string(),
                            destructive: true,
                            on_confirm: AppCommand::ResetTrafficStats {
                                include_profiles: true,
                            },
                        });
                    },
                )
                .glyph(HacGlyph::Delete)
                .danger(true)
                .divider_before(true),
            );
        }
        prism_popover_menu(
            theme,
            more_key,
            true,
            Placement::BottomEnd,
            items,
            |st: &mut HacAppState| st.close_popover(),
            layer,
        );
    }

    // Range segmented control (Today | Week | Month)
    let range_idx = match state.traffic_range.as_str() {
        "week" => 1,
        "month" => 2,
        _ => 0,
    };
    let range_bar = prism_segmented_control(
        theme,
        "traffic-range-seg",
        &[
            SegmentOption::new(s.traffic_range_day),
            SegmentOption::new(s.traffic_range_week),
            SegmentOption::new(s.traffic_range_month),
        ],
        range_idx,
        true,
        |st: &mut HacAppState, idx| {
            let next = match idx {
                1 => "week",
                2 => "month",
                _ => "day",
            };
            st.traffic_range = next.to_string();
            st.tools.traffic_hovered = None;
            st.dispatch(AppCommand::RefreshTrafficStats {
                range: next.to_string(),
            });
        },
    );

    // Card 1: Total + Legend + Stacked Capsule Bar Chart + Download/Upload Footer
    let total_buckets = ts.buckets.len();
    let chart_entries: Vec<TrafficStackedBarEntry> = ts
        .buckets
        .iter()
        .enumerate()
        .map(|(i, b)| {
            let show_label = match state.traffic_range.as_str() {
                "week" => true,
                "month" => i == 0 || i == 7 || i == 14 || i == 21 || i + 1 == total_buckets,
                _ => {
                    total_buckets <= 8
                        || i == 0
                        || i == 6
                        || i == 12
                        || i == 18
                        || i + 1 == total_buckets
                }
            };
            TrafficStackedBarEntry::new(
                b.label.clone(),
                b.proxy_bytes.max(0) as u64,
                b.direct_bytes.max(0) as u64,
                show_label,
            )
        })
        .collect();

    let selected_pill = state
        .tools
        .traffic_hovered
        .and_then(|idx| chart_entries.get(idx))
        .map(|e| {
            let bytes = (if show_proxy { e.proxy_bytes } else { 0 })
                .saturating_add(if show_direct { e.direct_bytes } else { 0 });
            status_badge(
                theme,
                format!("{}  {}", e.label, format_bytes(bytes)),
                StatusTone::Accent,
            )
        });

    let mut legend = row().center_y().gap(14.0).flex_wrap();
    if show_proxy {
        legend = legend.child(
            row()
                .center_y()
                .gap(5.0)
                .child(status_dot(t.primary, 7.0))
                .child(
                    text(format!("{} {}", s.proxy_traffic, format_bytes(proxy_total)))
                        .font(theme.ty.caption)
                        .color(t.text_muted),
                ),
        );
    }
    if show_direct {
        legend = legend.child(
            row()
                .center_y()
                .gap(5.0)
                .child(status_dot(t.chart_direct, 7.0))
                .child(
                    text(format!(
                        "{} {}",
                        s.direct_traffic,
                        format_bytes(direct_total)
                    ))
                    .font(theme.ty.caption)
                    .color(t.text_muted),
                ),
        );
    }

    let mut summary_top = row().w_full().center_y().justify_between().gap(12.0).child(
        col()
            .gap(6.0)
            .child(
                text(format_bytes(visible_total))
                    .font(theme.ty.hero_title)
                    .color(t.text),
            )
            .child(legend),
    );
    if let Some(pill) = selected_pill {
        summary_top = summary_top.child(pill);
    }

    let chart_el = if chart_entries.is_empty() {
        empty_state(theme, s.traffic_empty, "", None)
    } else {
        traffic_stacked_bar_chart(
            theme,
            &TrafficStackedBarChartSpec {
                key: "traffic-stacked-chart",
                entries: &chart_entries,
                show_proxy,
                show_direct,
                selected: state.tools.traffic_hovered,
                height: 118.0,
            },
            |st: &mut HacAppState, next| {
                st.tools.traffic_hovered = next;
            },
        )
    };

    let footer_row = row()
        .w_full()
        .center_y()
        .justify_between()
        .child(
            row()
                .center_y()
                .gap(6.0)
                .child(hac_icon(HacGlyph::ArrowDown, 13.0, t.primary, false))
                .child(
                    text(format!(
                        "{} {}",
                        s.traffic_download_label,
                        format_bytes(visible_down)
                    ))
                    .font(theme.ty.mono_sm)
                    .color(t.text_muted),
                ),
        )
        .child(
            row()
                .center_y()
                .gap(6.0)
                .child(hac_icon(HacGlyph::ArrowUp, 13.0, t.text_muted, false))
                .child(
                    text(format!(
                        "{} {}",
                        s.traffic_upload_label,
                        format_bytes(visible_up)
                    ))
                    .font(theme.ty.mono_sm)
                    .color(t.text_muted),
                ),
        );

    let overview_card = prism_card(
        theme,
        vec![summary_top, chart_el, hairline_divider(theme), footer_row],
    );

    // Card 2: 3-Tab Traffic Ranking (Apps | Domains | Nodes) w/ click-to-expand 2×2 breakdown
    let rank_tab = state.tools.traffic_tab.min(2);
    let mut rank_header = row()
        .w_full()
        .center_y()
        .justify_between()
        .gap(8.0)
        .child(prism_group_label(theme, s.traffic_ranking_title));
    let mut rank_badges = row().center_y().gap(6.0);
    if rank_tab == 2 {
        rank_badges = rank_badges.child(tiny_tag_pill(theme, s.traffic_last_30_days, None));
    }
    if min_bytes > 0 {
        rank_badges = rank_badges.child(prism_pill_button(
            theme,
            "traffic-min-badge",
            format!("≥ {}", format_bytes(min_bytes)),
            Some(HacGlyph::Filter),
            PrismButtonVariant::Secondary,
            PrismButtonSize::Sm,
            false,
            |st: &mut HacAppState| st.open_traffic_filter(),
        ));
    }
    rank_header = rank_header.child(rank_badges);

    let rank_tabs = prism_segmented_control(
        theme,
        "traffic-rank-seg",
        &[
            SegmentOption::new(s.traffic_tab_apps),
            SegmentOption::new(s.traffic_tab_domains),
            SegmentOption::new(s.traffic_tab_nodes),
        ],
        rank_tab,
        true,
        |st: &mut HacAppState, idx| {
            st.tools.traffic_tab = idx;
            st.tools.traffic_expanded_key = None;
        },
    );

    let mut rows_data: Vec<RankRowData> = match rank_tab {
        0 => ts
            .apps
            .iter()
            .map(|a| {
                let display_label = if a.label.trim().is_empty() {
                    a.app_id.clone()
                } else {
                    a.label.clone()
                };
                let icon_data = find_installed_app_icon(
                    state,
                    a.process_path.as_deref(),
                    &a.app_id,
                    &display_label,
                );
                RankRowData {
                    key: format!("app:{}", a.app_id),
                    label: display_label,
                    glyph: HacGlyph::Apps,
                    icon_data,
                    protocol_badge: None,
                    proxy_up: a.proxy_up.max(0) as u64,
                    proxy_down: a.proxy_down.max(0) as u64,
                    direct_up: a.direct_up.max(0) as u64,
                    direct_down: a.direct_down.max(0) as u64,
                    is_node_tab: false,
                }
            })
            .collect(),
        1 => ts
            .domains
            .as_deref()
            .unwrap_or(&[])
            .iter()
            .map(|d| RankRowData {
                key: format!("dom:{}", d.domain),
                label: d.domain.clone(),
                glyph: HacGlyph::Proxies,
                icon_data: None,
                protocol_badge: None,
                proxy_up: d.proxy_up.max(0) as u64,
                proxy_down: d.proxy_down.max(0) as u64,
                direct_up: d.direct_up.max(0) as u64,
                direct_down: d.direct_down.max(0) as u64,
                is_node_tab: false,
            })
            .collect(),
        _ => ts
            .nodes
            .as_ref()
            .map(|map| {
                map.iter()
                    .map(|(pid_str, totals)| {
                        let matched = pid_str
                            .parse::<i64>()
                            .ok()
                            .and_then(|pid| state.profiles.iter().find(|p| p.id == pid));
                        let name = matched
                            .map(|p| p.name.clone())
                            .unwrap_or_else(|| format!("#{pid_str}"));
                        let protocol_badge = matched
                            .map(|p| p.protocol.trim().to_ascii_uppercase())
                            .filter(|proto| !proto.is_empty());
                        RankRowData {
                            key: format!("node:{pid_str}"),
                            label: name,
                            glyph: HacGlyph::Proxies,
                            icon_data: None,
                            protocol_badge,
                            proxy_up: totals.tx_bytes.max(0) as u64,
                            proxy_down: totals.rx_bytes.max(0) as u64,
                            direct_up: 0,
                            direct_down: 0,
                            is_node_tab: true,
                        }
                    })
                    .collect()
            })
            .unwrap_or_default(),
    };

    rows_data.retain(|r| {
        let tot = r.filtered_total(show_proxy, show_direct);
        tot > 0 && tot >= min_bytes
    });
    rows_data.sort_by(|a, b| {
        b.filtered_total(show_proxy, show_direct)
            .cmp(&a.filtered_total(show_proxy, show_direct))
    });

    let max_row_total = rows_data
        .first()
        .map(|r| r.filtered_total(show_proxy, show_direct))
        .unwrap_or(1)
        .max(1);

    let mut rank_list = col().w_full().gap(0.0);
    if rows_data.is_empty() {
        rank_list = rank_list.child(empty_state(theme, s.traffic_empty, "", None));
    } else {
        for (idx, item) in rows_data.iter().take(60).enumerate() {
            if idx > 0 {
                rank_list = rank_list.child(hairline_divider_inset(
                    theme,
                    if rank_tab == 2 { 16.0 } else { 64.0 },
                    16.0,
                ));
            }
            let expanded = state.tools.traffic_expanded_key.as_deref() == Some(item.key.as_str());
            let row_key = item.key.clone();
            let tot = item.filtered_total(show_proxy, show_direct);
            let p_part = if show_proxy { item.proxy_total() } else { 0 };
            let d_part = if show_direct { item.direct_total() } else { 0 };
            let total_ratio = (tot as f32 / max_row_total as f32).clamp(0.03, 1.0);
            let parts_sum = (p_part + d_part).max(1) as f32;
            let proxy_ratio = total_ratio * (p_part as f32 / parts_sum);
            let direct_ratio = total_ratio * (d_part as f32 / parts_sum);

            let mut title_left = row()
                .grow(1.0)
                .shrink()
                .min_w(0.0)
                .center_y()
                .gap(6.0)
                .child(
                    text(item.label.clone())
                        .font(theme.ty.body_medium)
                        .color(t.text)
                        .truncate()
                        .shrink(),
                );
            if let Some(ref proto) = item.protocol_badge {
                title_left = title_left.child(tiny_tag_pill(theme, proto, None));
            }

            let mut top_row = row()
                .key(format!("traffic-rank-row-{idx}"))
                .role("button")
                .label(item.label.clone())
                .focusable(true)
                .cursor(Cursor::Pointer)
                .w_full()
                .px(10.0)
                .py(11.0)
                .gap(12.0)
                .center_y()
                .radius(14.0)
                .continuous_corners()
                .hover_fill(t.hover)
                .press_fill(t.pressed)
                .on_press(move |st: &mut HacAppState| {
                    if st.tools.traffic_expanded_key.as_deref() == Some(row_key.as_str()) {
                        st.tools.traffic_expanded_key = None;
                    } else {
                        st.tools.traffic_expanded_key = Some(row_key.clone());
                    }
                });

            if !item.is_node_tab {
                top_row = top_row.child(app_icon_tile(
                    theme,
                    item.icon_data.as_deref(),
                    item.glyph,
                    36.0,
                    10.0,
                    17.0,
                ));
            }

            top_row = top_row.child(
                col()
                    .grow(1.0)
                    .shrink()
                    .min_w(0.0)
                    .gap(8.0)
                    .child(
                        row()
                            .w_full()
                            .center_y()
                            .justify_between()
                            .gap(8.0)
                            .child(title_left)
                            .child(
                                text(format_bytes(tot))
                                    .font(theme.ty.mono_sm)
                                    .color(t.text)
                                    .single_line(),
                            ),
                    )
                    .child(traffic_split_bar_minimal(theme, proxy_ratio, direct_ratio)),
            );

            let mut wrap = col().w_full().gap(4.0).child(top_row);
            if expanded {
                let cell = |label: &str, val: u64, accent: Color| {
                    row()
                        .grow(1.0)
                        .shrink()
                        .min_w(0.0)
                        .justify_between()
                        .center_y()
                        .child(
                            text(label.to_owned())
                                .font(theme.ty.caption)
                                .color(t.text_muted)
                                .single_line(),
                        )
                        .child(
                            text(format_bytes(val))
                                .font(theme.ty.mono_sm)
                                .color(accent)
                                .single_line(),
                        )
                };
                let mut drawer = col()
                    .w_full()
                    .px(12.0)
                    .py(8.0)
                    .gap(8.0)
                    .radius(12.0)
                    .continuous_corners()
                    .fill(t.block);
                if !item.is_node_tab {
                    drawer = drawer.child(
                        row()
                            .w_full()
                            .gap(16.0)
                            .child(cell(s.proxy_traffic, item.proxy_total(), t.primary))
                            .child(cell(s.direct_traffic, item.direct_total(), t.chart_direct)),
                    );
                }
                drawer = drawer.child(
                    row()
                        .w_full()
                        .gap(16.0)
                        .child(cell(
                            s.traffic_download_label,
                            item.total_down(show_proxy, show_direct),
                            t.text,
                        ))
                        .child(cell(
                            s.traffic_upload_label,
                            item.total_up(show_proxy, show_direct),
                            t.text,
                        )),
                );
                let indent_l = if item.is_node_tab { 10.0 } else { 58.0 };
                wrap = wrap.child(el().w_full().pl(indent_l).pr(10.0).pb(8.0).child(drawer));
            }
            rank_list = rank_list.child(wrap);
        }
    }

    let rank_card = prism_card(theme, vec![rank_tabs, rank_list]);

    let hdr = if show_embed_hdr {
        prism_embedded_header(theme, s.traffic_stats_title, None, vec![more_btn])
    } else {
        row().w_full().justify_end().child(more_btn)
    };
    let scroll_body = col()
        .w_full()
        .gap(16.0)
        .child(overview_card)
        .child(col().w_full().gap(4.0).child(rank_header).child(rank_card));

    col()
        .key("page-traffic-stats")
        .w_full()
        .max_w(920.0)
        .h_full()
        .min_h(0.0)
        .child(prism_sticky_page_for(
            Some(hdr),
            Some(range_bar),
            "traffic-stats-scroll",
            scroll_body,
            cx.renderer_kind().is_gpu(),
        ))
}

pub fn view_connections(
    state: &HacAppState,
    theme: &HacTheme,
    s: &'static UiStrings,
    cx: &mut Cx<HacAppState>,
    _layer: &mut Vec<El>,
) -> El {
    let stage_w = state.stage_width(cx.window_width());
    let show_embed_hdr = show_embedded_detail_header(state, stage_w);
    let t = &theme.tokens;
    let query = state.tools.conn_search_edit.text.trim().to_lowercase();
    let filter_idx = state.tools.conn_outbound_filter.min(2);

    let filtered: Vec<&ActiveConnection> = state
        .connections
        .iter()
        .filter(|c| {
            let is_direct = c.outbound.trim().eq_ignore_ascii_case("DIRECT");
            let pass_filter = match filter_idx {
                1 => !is_direct,
                2 => is_direct,
                _ => true,
            };
            if !pass_filter {
                return false;
            }
            if query.is_empty() {
                return true;
            }
            c.domain.to_lowercase().contains(&query)
                || c.destination.to_lowercase().contains(&query)
                || c.process_name.to_lowercase().contains(&query)
                || c.outbound.to_lowercase().contains(&query)
                || c.rule.to_lowercase().contains(&query)
        })
        .collect();

    let close_all_btn = prism_pill_button(
        theme,
        "conn-close-all",
        s.close_all,
        Some(HacGlyph::Close),
        PrismButtonVariant::Danger,
        PrismButtonSize::Sm,
        state.connections.is_empty(),
        |st: &mut HacAppState| st.dispatch(AppCommand::CloseAllConnections),
    );

    let all_label = format!("{} ({})", s.filter_all, state.connections.len());
    let toolbar = prism_toolbar(
        vec![prism_segmented_control(
            theme,
            "conn-filter-seg",
            &[
                SegmentOption::new(&all_label),
                SegmentOption::new(s.filter_proxy),
                SegmentOption::new(s.filter_direct),
            ],
            filter_idx,
            false,
            |st: &mut HacAppState, idx| {
                st.tools.conn_outbound_filter = idx;
            },
        )],
        vec![el().w(240.0).child(search_pill(
            theme,
            "conn-search",
            s.search_placeholder,
            false,
            &state.tools.conn_search_edit,
            |st: &mut HacAppState| &mut st.tools.conn_search_edit,
        ))],
    );

    let use_winbridge = state.bridge_supported()
        && state.settings.win_bridge_enabled
        && !state.settings.tun_enabled;
    let use_tun_per_app = state.settings.tun_enabled && state.settings.per_app_enabled;
    let add_app_label = if use_winbridge {
        Some(s.conn_add_winbridge)
    } else if use_tun_per_app {
        Some(s.conn_add_app_proxy)
    } else {
        None
    };

    let list_el = if filtered.is_empty() {
        prism_card(
            theme,
            vec![empty_state(theme, s.no_active_connections, "", None)],
        )
    } else {
        let mut rows: Vec<El> = Vec::with_capacity(filtered.len() * 2);
        for (idx, conn) in filtered.iter().take(120).enumerate() {
            if idx > 0 {
                rows.push(hairline_divider_inset(theme, 18.0, 18.0));
            }
            let target = if !conn.domain.trim().is_empty() {
                conn.domain.as_str()
            } else {
                conn.destination.as_str()
            };
            let is_direct = conn.outbound.trim().eq_ignore_ascii_case("DIRECT");
            let out_accent = if is_direct {
                Some(t.green)
            } else if conn.outbound.trim().eq_ignore_ascii_case("BLOCK") {
                Some(t.red)
            } else {
                Some(t.primary)
            };
            let proc_display = if !conn.process_name.trim().is_empty() {
                conn.process_name.as_str()
            } else {
                s.unknown_process
            };

            let mut line1 = row()
                .w_full()
                .center_y()
                .gap(8.0)
                .child(
                    text(target.to_owned())
                        .font(theme.ty.mono_sm)
                        .color(t.text)
                        .truncate()
                        .shrink(),
                )
                .child(tiny_tag_pill(
                    theme,
                    if is_direct {
                        s.outbound_direct
                    } else {
                        conn.outbound.as_str()
                    },
                    out_accent,
                ));
            if !conn.network.trim().is_empty() {
                line1 = line1.child(tiny_tag_pill(
                    theme,
                    conn.network.to_ascii_uppercase(),
                    None,
                ));
            }

            let mut meta_parts = vec![proc_display.to_string()];
            if !conn.rule.trim().is_empty() {
                meta_parts.push(format!("{}{}", s.rule_prefix, conn.rule));
            }
            meta_parts.push(format!(
                "↓ {}  ↑ {}",
                format_bytes(conn.download.max(0) as u64),
                format_bytes(conn.upload.max(0) as u64)
            ));
            let line2 = text(meta_parts.join("  "))
                .font(theme.ty.caption)
                .color(t.text_muted)
                .truncate()
                .w_full();

            let mut action_row = row().center_y().gap(6.0);

            // 1. `[Route 分流]` Quick-Route Dialog button
            let dom_suffix = extract_domain_suffix(&conn.domain);
            let proc_for_route = conn.process_name.trim().to_string();
            if !dom_suffix.is_empty() || !proc_for_route.is_empty() {
                let d_suf = dom_suffix.clone();
                let p_name = proc_for_route.clone();
                let cur_profile_id = state
                    .settings
                    .active_routing_profile_id
                    .clone()
                    .unwrap_or_else(|| "default".to_string());
                action_row = action_row.child(prism_pill_button(
                    theme,
                    format!("conn-route-{idx}"),
                    s.conn_route_via_btn,
                    Some(HacGlyph::Route),
                    PrismButtonVariant::Ghost,
                    PrismButtonSize::Sm,
                    false,
                    move |st: &mut HacAppState| {
                        let mode_by_domain = p_name.is_empty();
                        st.open_quick_route(QuickRouteDraft {
                            process_name: p_name.clone(),
                            domain_suffix: d_suf.clone(),
                            mode_by_domain,
                            outbound: "PROXY".to_string(),
                            profile_id: cur_profile_id.clone(),
                        });
                    },
                ));
            }

            // 2. `[+ 加入透明代理 / + 加入分应用]` quick-add pill — only when the
            // corresponding app-level intake mode is actually enabled.
            if let Some(label) = add_app_label
                && (!conn.process.trim().is_empty() || !conn.process_name.trim().is_empty())
            {
                let conn_clone = (*conn).clone();
                let tip = if !conn.process.trim().is_empty() {
                    conn.process.clone()
                } else {
                    conn.process_name.clone()
                };
                action_row = action_row.child(
                    prism_pill_button(
                        theme,
                        format!("conn-add-app-{idx}"),
                        label,
                        Some(HacGlyph::Add),
                        PrismButtonVariant::Ghost,
                        PrismButtonSize::Sm,
                        false,
                        move |st: &mut HacAppState| quick_add_connection_app(st, &conn_clone),
                    )
                    .help(tip),
                );
            }

            // 3. Circular soft-red close button
            let conn_id = conn.id.clone();
            let close_btn = el()
                .key(format!("conn-close-{idx}"))
                .role("button")
                .label(s.conn_close_tip)
                .help(s.conn_close_tip)
                .focusable(true)
                .cursor(Cursor::Pointer)
                .size(28.0, 28.0)
                .radius(14.0)
                .fill(t.red.alpha(0.12))
                .hover_fill(t.red.alpha(0.20))
                .press_fill(t.red.alpha(0.28))
                .center()
                .on_press(move |st: &mut HacAppState| {
                    st.dispatch(AppCommand::CloseConnection(conn_id.clone()));
                })
                .child(hac_icon(HacGlyph::Close, 13.0, t.red, false));
            action_row = action_row.child(close_btn);

            rows.push(
                row()
                    .w_full()
                    .px(16.0)
                    .py(13.0)
                    .gap(12.0)
                    .center_y()
                    .justify_between()
                    .child(
                        col()
                            .grow(1.0)
                            .shrink()
                            .min_w(0.0)
                            .gap(4.0)
                            .child(line1)
                            .child(line2),
                    )
                    .child(action_row),
            );
        }
        prism_grouped_card(theme, false, rows)
    };

    let sub_str = format!("{}", filtered.len());
    let hdr = if show_embed_hdr {
        prism_embedded_header(
            theme,
            s.nav_connections,
            Some(sub_str.as_str()),
            vec![close_all_btn],
        )
    } else {
        row().w_full().justify_end().child(close_all_btn)
    };
    col()
        .key("page-connections")
        .w_full()
        .h_full()
        .min_h(0.0)
        .child(prism_sticky_page_for(
            Some(hdr),
            Some(toolbar),
            "connections-scroll",
            list_el,
            cx.renderer_kind().is_gpu(),
        ))
}

fn log_level_meta(level: i32, theme: &HacTheme) -> (&'static str, Option<Color>) {
    let t = &theme.tokens;
    match level {
        0..=2 => ("ERROR", Some(t.red)),
        3 => ("WARN", Some(t.amber)),
        4 => ("INFO", Some(t.primary)),
        _ => ("DEBUG", None),
    }
}

pub fn view_logs(
    state: &HacAppState,
    theme: &HacTheme,
    s: &'static UiStrings,
    cx: &mut Cx<HacAppState>,
    _layer: &mut Vec<El>,
) -> El {
    let stage_w = state.stage_width(cx.window_width());
    let show_embed_hdr = show_embedded_detail_header(state, stage_w);
    let t = &theme.tokens;
    let query = state.tools.log_search_edit.text.trim().to_lowercase();
    let source: &[CoreLogEntry] = if state.tools.log_paused {
        &state.tools.frozen_logs
    } else {
        state.logs.entries()
    };

    let level_seg_idx = match state.log_level_filter {
        Some(4) => 1,
        Some(3) => 2,
        Some(2) => 3,
        _ => 0,
    };

    let filtered: Vec<&CoreLogEntry> = source
        .iter()
        .rev()
        .filter(|entry| {
            let pass_lvl = match state.log_level_filter {
                Some(2) => entry.level <= 2,
                Some(3) => entry.level == 3,
                Some(4) => entry.level == 4,
                _ => true,
            };
            if !pass_lvl {
                return false;
            }
            query.is_empty() || entry.message.to_lowercase().contains(&query)
        })
        .take(500)
        .collect();

    let copy_payload: String = filtered
        .iter()
        .map(|e| {
            let (lvl, _) = log_level_meta(e.level, theme);
            format!(
                "[{}] [{}] {}",
                format_timestamp_hms(e.timestamp_ms),
                lvl,
                e.message
            )
        })
        .collect::<Vec<_>>()
        .join("\n");

    let actions = vec![
        prism_pill_button(
            theme,
            "logs-pause-toggle",
            if state.tools.log_paused {
                s.resume_logs
            } else {
                s.pause_logs
            },
            Some(if state.tools.log_paused {
                HacGlyph::Play
            } else {
                HacGlyph::Pause
            }),
            if state.tools.log_paused {
                PrismButtonVariant::Secondary
            } else {
                PrismButtonVariant::Ghost
            },
            PrismButtonSize::Sm,
            false,
            |st: &mut HacAppState| {
                let next = !st.tools.log_paused;
                st.tools.log_paused = next;
                if next {
                    st.tools.frozen_logs = st.logs.entries().to_vec();
                    st.tools.log_paused_at_seq = st.logs.total_pushed();
                } else {
                    st.tools.frozen_logs.clear();
                    st.tools.log_paused_at_seq = 0;
                }
            },
        ),
        prism_pill_button(
            theme,
            "logs-copy",
            s.copy_logs,
            Some(HacGlyph::Copy),
            PrismButtonVariant::Ghost,
            PrismButtonSize::Sm,
            copy_payload.is_empty(),
            move |st: &mut HacAppState, tx: &mut Tx| {
                st.copy_text_with_toast(tx, copy_payload.clone());
            },
        ),
        prism_pill_button(
            theme,
            "logs-clear",
            s.clear_logs,
            Some(HacGlyph::Delete),
            PrismButtonVariant::Danger,
            PrismButtonSize::Sm,
            false,
            |st: &mut HacAppState| {
                st.logs.clear();
                st.tools.frozen_logs.clear();
                if st.tools.log_paused {
                    st.tools.log_paused_at_seq = st.logs.total_pushed();
                }
                st.dispatch(AppCommand::ClearLogs);
            },
        ),
    ];

    let toolbar = prism_toolbar(
        vec![prism_segmented_control(
            theme,
            "logs-level-seg",
            &[
                SegmentOption::new(s.level_all),
                SegmentOption::new("INFO"),
                SegmentOption::new("WARN"),
                SegmentOption::new("ERROR"),
            ],
            level_seg_idx,
            false,
            |st: &mut HacAppState, idx| {
                st.log_level_filter = match idx {
                    1 => Some(4),
                    2 => Some(3),
                    3 => Some(2),
                    _ => None,
                };
            },
        )],
        vec![el().w(240.0).child(search_pill(
            theme,
            "logs-search",
            s.search_placeholder,
            false,
            &state.tools.log_search_edit,
            |st: &mut HacAppState| &mut st.tools.log_search_edit,
        ))],
    );

    let list_card = if filtered.is_empty() {
        prism_card(theme, vec![empty_state(theme, s.no_log_output, "", None)])
    } else {
        let mut rows = Vec::with_capacity(filtered.len());
        for entry in filtered {
            let (lvl, accent) = log_level_meta(entry.level, theme);
            rows.push(
                row()
                    .w_full()
                    .px(8.0)
                    .py(5.0)
                    .gap(10.0)
                    .items_start()
                    .radius(10.0)
                    .continuous_corners()
                    .hover_fill(t.hover)
                    .child(
                        text(format_timestamp_hms(entry.timestamp_ms))
                            .font(theme.ty.mono_sm)
                            .color(t.text_faint)
                            .single_line(),
                    )
                    .child(tiny_tag_pill(theme, lvl, accent))
                    .child(
                        text(entry.message.clone())
                            .font(theme.ty.mono_sm)
                            .color(t.text)
                            .wrap()
                            .grow(1.0)
                            .shrink(),
                    ),
            );
        }
        prism_card(theme, rows)
    };

    let count_sub = if state.tools.log_paused {
        let frozen_len = state.tools.frozen_logs.len();
        let delta = state
            .logs
            .total_pushed()
            .saturating_sub(state.tools.log_paused_at_seq);
        if delta > 0 {
            match s.locale {
                ResolvedLocale::En => format!("{frozen_len} (Paused, +{delta} buffered)"),
                ResolvedLocale::ZhTw => format!("{frozen_len}（已暫停，+{delta} 條新日誌）"),
                ResolvedLocale::ZhCn => format!("{frozen_len}（已暂停，+{delta} 条新日志）"),
            }
        } else {
            match s.locale {
                ResolvedLocale::En => format!("{frozen_len} (Paused)"),
                ResolvedLocale::ZhTw => format!("{frozen_len}（已暫停）"),
                ResolvedLocale::ZhCn => format!("{frozen_len}（已暂停）"),
            }
        }
    } else {
        format!("{}", source.len())
    };
    let hdr = if show_embed_hdr {
        prism_embedded_header(theme, s.nav_logs, Some(count_sub.as_str()), actions)
    } else {
        row()
            .w_full()
            .justify_end()
            .center_y()
            .gap(8.0)
            .children(actions)
    };
    col()
        .key("page-logs")
        .w_full()
        .h_full()
        .min_h(0.0)
        .child(prism_sticky_page_for(
            Some(hdr),
            Some(toolbar),
            "logs-scroll",
            list_card,
            cx.renderer_kind().is_gpu(),
        ))
}
