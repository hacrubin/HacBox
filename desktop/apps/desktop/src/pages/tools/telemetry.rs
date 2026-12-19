//! Telemetry & diagnostics screens (1:1 Electron Prism detail views):
//! Traffic Analytics, Active Connections, and Live Logs.

use std::cmp::Reverse;
use std::time::{SystemTime, UNIX_EPOCH};

use hacbox_core_client::CoreLogEntry;
use hacbox_ui::{
    HacGlyph, HacTheme, PrismButtonSize, PrismButtonVariant, SegmentOption, StatusTone,
    TableColumnSpec, TrafficBarChartSpec, TrafficBarEntry, UiStrings, chip_row, empty_state,
    filter_chip, format_bytes, format_duration_ms, format_timestamp_hms, hac_icon,
    hairline_divider, metric_tile, prism_card, prism_group_label, prism_grouped_card,
    prism_pill_button, prism_segmented_control, prism_toolbar, search_pill, section_header_icon,
    status_badge, table_data_row_static, table_header_row, traffic_bar_chart, traffic_split_bar,
};
use rune::{Color, Cx, El, ScrollSpec, Tx, col, el, row, spacer, text};

use crate::app_state::{ConfirmDialogState, HacAppState};
use crate::commands::AppCommand;

const MAX_RENDERED_CONNECTIONS: usize = 200;
const MAX_RENDERED_LOGS: usize = 300;

fn now_unix_ms() -> i64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_millis() as i64)
        .unwrap_or(0)
}

fn log_level_meta(level: i32, theme: &HacTheme) -> (&'static str, Color, Color) {
    let t = &theme.tokens;
    if level <= 2 {
        ("ERROR", t.red, t.red_soft)
    } else if level == 3 {
        ("WARN", t.amber, t.amber_soft)
    } else if level == 4 {
        ("INFO", t.primary, t.primary_soft)
    } else {
        ("DEBUG", t.text_muted, t.block)
    }
}

fn embedded_detail_header(
    theme: &HacTheme,
    glyph: HacGlyph,
    title: &str,
    subtitle: Option<&str>,
    actions: Vec<El>,
) -> El {
    let t = &theme.tokens;
    let mut copy = col().grow(1.0).shrink().min_w(0.0).gap(2.0).child(
        text(title.to_owned())
            .font(theme.ty.dialog_title)
            .color(t.text)
            .single_line(),
    );
    if let Some(sub) = subtitle.filter(|s| !s.trim().is_empty()) {
        copy = copy.child(
            text(sub.to_owned())
                .font(theme.ty.caption)
                .color(t.text_muted)
                .single_line(),
        );
    }

    let mut hdr = row().w_full().center_y().justify_between().gap(12.0).child(
        row()
            .grow(1.0)
            .shrink()
            .min_w(0.0)
            .center_y()
            .gap(10.0)
            .child(
                el().size(32.0, 32.0)
                    .radius(10.0)
                    .continuous_corners()
                    .fill(t.primary_soft)
                    .center()
                    .child(hac_icon(glyph, 16.0, t.primary, true))
                    .a11y_hidden(),
            )
            .child(copy),
    );

    if !actions.is_empty() {
        hdr = hdr.child(row().center_y().gap(8.0).children(actions));
    }
    hdr
}

struct TrafficBreakdown {
    chart_title: &'static str,
    horizontal: bool,
    entries: Vec<TrafficBarEntry>,
    table_rows: Vec<(String, u64, u64, u64)>,
}

fn log_matches_level(entry: &CoreLogEntry, filter: Option<i32>) -> bool {
    match filter {
        None => true,
        Some(2) => entry.level <= 2,
        Some(3) => entry.level == 3,
        Some(4) => entry.level == 4,
        Some(5) => entry.level >= 5,
        Some(other) => entry.level == other,
    }
}

pub fn view_traffic_stats(
    state: &HacAppState,
    theme: &HacTheme,
    s: &'static UiStrings,
    _cx: &mut Cx<HacAppState>,
    _layer: &mut Vec<El>,
) -> El {
    let stats = &state.traffic_stats;
    let proxy_up = stats.proxy_up.max(0) as u64;
    let proxy_down = stats.proxy_down.max(0) as u64;
    let direct_up = stats.direct_up.max(0) as u64;
    let direct_down = stats.direct_down.max(0) as u64;
    let proxy_total = proxy_up.saturating_add(proxy_down);
    let direct_total = direct_up.saturating_add(direct_down);
    let total = if stats.total_bytes > 0 {
        stats.total_bytes as u64
    } else {
        proxy_total.saturating_add(direct_total)
    };
    let total_str = format_bytes(total);

    let reset_title = s.traffic_reset_history_btn.to_owned();
    let reset_desc = format!("{} ({})", s.traffic_stats_title, total_str);
    let confirm_lbl = s.confirm.to_owned();

    let header = embedded_detail_header(
        theme,
        HacGlyph::BarChart,
        s.traffic_stats_title,
        Some(&total_str),
        vec![
            prism_pill_button(
                theme,
                "traffic-refresh",
                s.refresh,
                Some(HacGlyph::Sync),
                PrismButtonVariant::Secondary,
                PrismButtonSize::Sm,
                false,
                |st: &mut HacAppState| {
                    st.dispatch(AppCommand::RefreshTrafficStats {
                        range: st.traffic_range.clone(),
                    });
                },
            ),
            prism_pill_button(
                theme,
                "traffic-reset-btn",
                s.traffic_reset_history_btn,
                Some(HacGlyph::Delete),
                PrismButtonVariant::Danger,
                PrismButtonSize::Sm,
                total == 0,
                move |st: &mut HacAppState| {
                    st.open_confirm(ConfirmDialogState {
                        title: reset_title.clone(),
                        description: reset_desc.clone(),
                        confirm_label: confirm_lbl.clone(),
                        destructive: true,
                        on_confirm: AppCommand::ResetTrafficStats {
                            include_profiles: true,
                        },
                    });
                },
            ),
        ],
    );

    let range_idx = match state.traffic_range.as_str() {
        "week" => 1,
        "month" => 2,
        _ => 0,
    };
    let range_seg = prism_segmented_control(
        theme,
        "traffic-range-seg",
        &[
            SegmentOption::new(s.traffic_range_day),
            SegmentOption::new(s.traffic_range_week),
            SegmentOption::new(s.traffic_range_month),
        ],
        range_idx,
        false,
        |st: &mut HacAppState, idx| {
            let next_range = match idx {
                1 => "week",
                2 => "month",
                _ => "day",
            };
            st.traffic_range = next_range.to_string();
            st.tools.traffic_hovered = None;
            st.dispatch(AppCommand::RefreshTrafficStats {
                range: next_range.to_string(),
            });
        },
    );

    let dim_seg = prism_segmented_control(
        theme,
        "traffic-dim-seg",
        &[
            SegmentOption::new(s.traffic_session_title),
            SegmentOption::new(s.traffic_tab_apps),
            SegmentOption::new(s.traffic_tab_domains),
            SegmentOption::new(s.traffic_tab_nodes),
        ],
        state.tools.traffic_tab.min(3),
        false,
        |st: &mut HacAppState, idx| {
            st.tools.traffic_tab = idx.min(3);
            st.tools.traffic_hovered = None;
        },
    );

    let toolbar = prism_toolbar(vec![range_seg], vec![dim_seg]);

    let proxy_sub = format!(
        "TX {} / RX {}",
        format_bytes(proxy_up),
        format_bytes(proxy_down)
    );
    let direct_sub = format!(
        "TX {} / RX {}",
        format_bytes(direct_up),
        format_bytes(direct_down)
    );
    let kpis = row()
        .w_full()
        .gap(12.0)
        .child(metric_tile(
            theme,
            s.traffic_total_label,
            total_str,
            Some(match range_idx {
                1 => s.traffic_range_week,
                2 => s.traffic_range_month,
                _ => s.traffic_range_day,
            }),
            Some(theme.tokens.primary),
        ))
        .child(metric_tile(
            theme,
            s.proxy_traffic,
            format_bytes(proxy_total),
            Some(&proxy_sub),
            Some(theme.tokens.primary),
        ))
        .child(metric_tile(
            theme,
            s.direct_traffic,
            format_bytes(direct_total),
            Some(&direct_sub),
            Some(theme.tokens.green),
        ));

    let split_card = prism_card(
        theme,
        vec![traffic_split_bar(
            theme,
            proxy_total,
            direct_total,
            s.traffic_proxy_split_label,
            s.traffic_direct_split_label,
        )],
    );

    let breakdown = match state.tools.traffic_tab {
        0 => {
            let entries = stats
                .buckets
                .iter()
                .map(|b| TrafficBarEntry::new(b.label.clone(), b.total_bytes.max(0) as u64))
                .collect();
            let table_rows = stats
                .buckets
                .iter()
                .map(|b| {
                    (
                        b.label.clone(),
                        b.proxy_bytes.max(0) as u64,
                        b.direct_bytes.max(0) as u64,
                        b.total_bytes.max(0) as u64,
                    )
                })
                .collect();
            TrafficBreakdown {
                chart_title: s.traffic_session_title,
                horizontal: false,
                entries,
                table_rows,
            }
        }
        1 => {
            let mut sorted = stats.apps.clone();
            sorted.sort_by_key(|a| Reverse(a.total_bytes));
            let entries = sorted
                .iter()
                .take(12)
                .map(|a| {
                    let lbl = if a.label.trim().is_empty() {
                        a.app_id.clone()
                    } else {
                        a.label.clone()
                    };
                    TrafficBarEntry::new(lbl, a.total_bytes.max(0) as u64)
                })
                .collect();
            let table_rows = sorted
                .iter()
                .take(25)
                .map(|a| {
                    let lbl = if a.label.trim().is_empty() {
                        a.app_id.clone()
                    } else {
                        a.label.clone()
                    };
                    let p = (a.proxy_up.max(0) + a.proxy_down.max(0)) as u64;
                    let d = (a.direct_up.max(0) + a.direct_down.max(0)) as u64;
                    (lbl, p, d, a.total_bytes.max(0) as u64)
                })
                .collect();
            TrafficBreakdown {
                chart_title: s.traffic_tab_apps,
                horizontal: true,
                entries,
                table_rows,
            }
        }
        2 => {
            let mut sorted = stats.domains.clone().unwrap_or_default();
            sorted.sort_by_key(|d| Reverse(d.total_bytes));
            let entries = sorted
                .iter()
                .take(12)
                .map(|d| TrafficBarEntry::new(d.domain.clone(), d.total_bytes.max(0) as u64))
                .collect();
            let table_rows = sorted
                .iter()
                .take(25)
                .map(|d| {
                    let p = (d.proxy_up.max(0) + d.proxy_down.max(0)) as u64;
                    let dir = (d.direct_up.max(0) + d.direct_down.max(0)) as u64;
                    (d.domain.clone(), p, dir, d.total_bytes.max(0) as u64)
                })
                .collect();
            TrafficBreakdown {
                chart_title: s.traffic_tab_domains,
                horizontal: true,
                entries,
                table_rows,
            }
        }
        _ => {
            let mut table_rows: Vec<(String, u64, u64, u64)> = stats
                .nodes
                .as_ref()
                .map(|map| {
                    map.iter()
                        .map(|(k, v)| {
                            let label = k
                                .parse::<i64>()
                                .ok()
                                .and_then(|id| state.profiles.iter().find(|p| p.id == id))
                                .map(|p| p.name.clone())
                                .unwrap_or_else(|| k.clone());
                            let tx = v.tx_bytes.max(0) as u64;
                            let rx = v.rx_bytes.max(0) as u64;
                            (label, tx, rx, tx.saturating_add(rx))
                        })
                        .collect()
                })
                .unwrap_or_default();
            table_rows.sort_by_key(|r| Reverse(r.3));
            let entries = table_rows
                .iter()
                .take(12)
                .map(|(lbl, _, _, tot)| TrafficBarEntry::new(lbl.clone(), *tot))
                .collect();
            TrafficBreakdown {
                chart_title: s.traffic_tab_nodes,
                horizontal: true,
                entries,
                table_rows,
            }
        }
    };
    let TrafficBreakdown {
        chart_title,
        horizontal,
        entries,
        table_rows,
    } = breakdown;

    let detail_panel = if entries.is_empty() {
        empty_state(theme, chart_title, s.traffic_empty, None)
    } else {
        let chart_height = if horizontal {
            (entries.len() as f32 * 28.0).clamp(140.0, 320.0)
        } else {
            180.0
        };
        let chart = traffic_bar_chart(
            theme,
            &TrafficBarChartSpec {
                key: "traffic-breakdown-chart",
                label: chart_title,
                entries: &entries,
                horizontal,
                height: chart_height,
                color: None,
                hovered: state.tools.traffic_hovered,
            },
            |st: &mut HacAppState, idx| st.tools.traffic_hovered = idx,
        );

        let is_nodes_tab = state.tools.traffic_tab == 3;
        let cols = [
            TableColumnSpec::flex(chart_title, 2.0),
            TableColumnSpec::fixed_right(
                if is_nodes_tab {
                    s.traffic_upload_label
                } else {
                    s.traffic_proxy_split_label
                },
                104.0,
            ),
            TableColumnSpec::fixed_right(
                if is_nodes_tab {
                    s.traffic_download_label
                } else {
                    s.traffic_direct_split_label
                },
                104.0,
            ),
            TableColumnSpec::fixed_right(s.traffic_total_label, 104.0),
        ];

        let mut list = col()
            .w_full()
            .gap(2.0)
            .child(table_header_row(theme, &cols));
        for (idx, (label, col1, col2, tot)) in table_rows.into_iter().take(25).enumerate() {
            list = list.child(table_data_row_static(
                theme,
                format!("traffic-row-{idx}"),
                &cols,
                vec![
                    text(label)
                        .font(theme.ty.body)
                        .color(theme.tokens.text)
                        .truncate(),
                    text(format_bytes(col1))
                        .font(theme.ty.mono_sm)
                        .color(theme.tokens.primary)
                        .truncate(),
                    text(format_bytes(col2))
                        .font(theme.ty.mono_sm)
                        .color(theme.tokens.green)
                        .truncate(),
                    text(format_bytes(tot))
                        .font(theme.ty.mono_sm)
                        .color(theme.tokens.text)
                        .truncate(),
                ],
                idx % 2 == 1,
            ));
        }

        prism_card(
            theme,
            vec![
                section_header_icon(theme, Some(HacGlyph::Traffic), chart_title, None),
                chart,
                hairline_divider(theme),
                list,
            ],
        )
    };

    col()
        .key("page-traffic-stats")
        .w_full()
        .gap(16.0)
        .child(header)
        .child(toolbar)
        .child(kpis)
        .child(split_card)
        .child(detail_panel)
}

pub fn view_connections(
    state: &HacAppState,
    theme: &HacTheme,
    s: &'static UiStrings,
    _cx: &mut Cx<HacAppState>,
    _layer: &mut Vec<El>,
) -> El {
    let raw_query = if !state.tools.conn_search_edit.text.trim().is_empty() {
        state.tools.conn_search_edit.text.trim()
    } else {
        state.conn_search.trim()
    };
    let query = raw_query.to_ascii_lowercase();

    let total_count = state.connections.len();
    let direct_count = state
        .connections
        .iter()
        .filter(|c| c.outbound.eq_ignore_ascii_case("DIRECT"))
        .count();
    let proxy_count = state
        .connections
        .iter()
        .filter(|c| {
            !c.outbound.eq_ignore_ascii_case("DIRECT") && !c.outbound.eq_ignore_ascii_case("BLOCK")
        })
        .count();

    let filtered: Vec<_> = state
        .connections
        .iter()
        .filter(|c| match state.tools.conn_outbound_filter {
            1 => {
                !c.outbound.eq_ignore_ascii_case("DIRECT")
                    && !c.outbound.eq_ignore_ascii_case("BLOCK")
            }
            2 => c.outbound.eq_ignore_ascii_case("DIRECT"),
            _ => true,
        })
        .filter(|c| {
            if query.is_empty() {
                return true;
            }
            c.domain.to_ascii_lowercase().contains(&query)
                || c.destination.to_ascii_lowercase().contains(&query)
                || c.process_name.to_ascii_lowercase().contains(&query)
                || c.process.to_ascii_lowercase().contains(&query)
                || c.outbound.to_ascii_lowercase().contains(&query)
                || c.rule.to_ascii_lowercase().contains(&query)
                || c.network.to_ascii_lowercase().contains(&query)
        })
        .collect();

    let subtitle = s.connections_active(total_count);
    let header = embedded_detail_header(
        theme,
        HacGlyph::Connections,
        s.nav_connections,
        Some(&subtitle),
        vec![
            prism_pill_button(
                theme,
                "conn-refresh",
                s.refresh,
                Some(HacGlyph::Sync),
                PrismButtonVariant::Secondary,
                PrismButtonSize::Sm,
                false,
                |st: &mut HacAppState| st.dispatch(AppCommand::RefreshConnections),
            ),
            prism_pill_button(
                theme,
                "conn-close-all",
                s.close_all,
                Some(HacGlyph::Close),
                PrismButtonVariant::Danger,
                PrismButtonSize::Sm,
                state.connections.is_empty(),
                |st: &mut HacAppState| st.dispatch(AppCommand::CloseAllConnections),
            ),
        ],
    );

    let filters = chip_row(vec![
        filter_chip(
            theme,
            "conn-filter-all",
            s.filter_all,
            Some(total_count),
            state.tools.conn_outbound_filter == 0,
            |st: &mut HacAppState| st.tools.conn_outbound_filter = 0,
        ),
        filter_chip(
            theme,
            "conn-filter-proxy",
            s.filter_proxy,
            Some(proxy_count),
            state.tools.conn_outbound_filter == 1,
            |st: &mut HacAppState| st.tools.conn_outbound_filter = 1,
        ),
        filter_chip(
            theme,
            "conn-filter-direct",
            s.filter_direct,
            Some(direct_count),
            state.tools.conn_outbound_filter == 2,
            |st: &mut HacAppState| st.tools.conn_outbound_filter = 2,
        ),
    ]);

    let search_bar_el = col()
        .w_full()
        .gap(10.0)
        .child(search_pill(
            theme,
            "conn-search-input",
            s.search_placeholder,
            false,
            &state.tools.conn_search_edit,
            |st: &mut HacAppState| &mut st.tools.conn_search_edit,
        ))
        .child(filters);

    let table_section = if filtered.is_empty() {
        empty_state(theme, s.nav_connections, s.no_active_connections, None)
    } else {
        let now_ms = now_unix_ms();
        let cols = [
            TableColumnSpec::flex(s.conn_col_target, 1.8),
            TableColumnSpec::flex(s.conn_col_network_rule, 1.25),
            TableColumnSpec::fixed(s.conn_col_outbound, 136.0),
            TableColumnSpec::flex(s.conn_col_process, 0.9),
            TableColumnSpec::fixed_right(s.conn_col_traffic, 118.0),
            TableColumnSpec::fixed_right(s.conn_col_duration, 58.0),
            TableColumnSpec::fixed_right("", 72.0),
        ];

        let mut rows_col = col()
            .key("conn-table-scroll")
            .w_full()
            .max_h(520.0)
            .gap(2.0)
            .scroll(ScrollSpec::default());

        for (idx, conn) in filtered.iter().take(MAX_RENDERED_CONNECTIONS).enumerate() {
            let host = if !conn.domain.trim().is_empty() {
                conn.domain.clone()
            } else {
                conn.destination.clone()
            };
            let net_rule = if conn.rule.trim().is_empty() {
                conn.network.to_ascii_uppercase()
            } else {
                format!(
                    "{} · {}{}",
                    conn.network.to_ascii_uppercase(),
                    s.rule_prefix,
                    conn.rule
                )
            };
            let outbound_tone = if conn.outbound.eq_ignore_ascii_case("DIRECT") {
                StatusTone::Success
            } else if conn.outbound.eq_ignore_ascii_case("BLOCK") {
                StatusTone::Danger
            } else {
                StatusTone::Info
            };
            let proc_name = if !conn.process_name.trim().is_empty() {
                conn.process_name.clone()
            } else if !conn.process.trim().is_empty() {
                conn.process.clone()
            } else {
                s.unknown_process.to_owned()
            };
            let traffic_str = format!(
                "{} / {}",
                format_bytes(conn.upload.max(0) as u64),
                format_bytes(conn.download.max(0) as u64)
            );
            let elapsed_ms = if conn.start_time_ms > 0 && now_ms >= conn.start_time_ms {
                (now_ms - conn.start_time_ms) as u64
            } else {
                0
            };
            let conn_id = conn.id.clone();

            rows_col = rows_col.child(table_data_row_static(
                theme,
                format!("conn-row-{idx}"),
                &cols,
                vec![
                    text(host)
                        .font(theme.ty.mono)
                        .color(theme.tokens.text)
                        .truncate(),
                    text(net_rule)
                        .font(theme.ty.caption)
                        .color(theme.tokens.text_muted)
                        .truncate(),
                    status_badge(theme, &conn.outbound, outbound_tone),
                    text(proc_name)
                        .font(theme.ty.caption)
                        .color(theme.tokens.text)
                        .truncate(),
                    text(traffic_str)
                        .font(theme.ty.mono_sm)
                        .color(theme.tokens.text_muted)
                        .truncate(),
                    text(format_duration_ms(elapsed_ms))
                        .font(theme.ty.mono_sm)
                        .color(theme.tokens.text_faint)
                        .truncate(),
                    prism_pill_button(
                        theme,
                        format!("conn-close-{idx}"),
                        s.close,
                        Some(HacGlyph::Close),
                        PrismButtonVariant::Ghost,
                        PrismButtonSize::Sm,
                        false,
                        move |st: &mut HacAppState| {
                            st.dispatch(AppCommand::CloseConnection(conn_id.clone()));
                        },
                    ),
                ],
                idx % 2 == 1,
            ));
        }

        prism_grouped_card(
            theme,
            true,
            vec![
                table_header_row(theme, &cols),
                hairline_divider(theme),
                rows_col,
            ],
        )
    };

    col()
        .key("page-connections")
        .w_full()
        .gap(16.0)
        .child(header)
        .child(search_bar_el)
        .child(table_section)
}

pub fn view_logs(
    state: &HacAppState,
    theme: &HacTheme,
    s: &'static UiStrings,
    _cx: &mut Cx<HacAppState>,
    _layer: &mut Vec<El>,
) -> El {
    let entries = state.logs.entries();
    let raw_query = if !state.tools.log_search_edit.text.trim().is_empty() {
        state.tools.log_search_edit.text.trim()
    } else {
        state.log_search.trim()
    };
    let query = raw_query.to_ascii_lowercase();

    let count_err = entries.iter().filter(|e| e.level <= 2).count();
    let count_warn = entries.iter().filter(|e| e.level == 3).count();
    let count_info = entries.iter().filter(|e| e.level == 4).count();
    let count_debug = entries.iter().filter(|e| e.level >= 5).count();

    let filtered: Vec<&CoreLogEntry> = entries
        .iter()
        .filter(|e| log_matches_level(e, state.log_level_filter))
        .filter(|e| query.is_empty() || e.message.to_ascii_lowercase().contains(&query))
        .collect();

    let copy_payload = filtered
        .iter()
        .map(|e| {
            let (tag, _, _) = log_level_meta(e.level, theme);
            format!(
                "[{}] [{}] {}",
                format_timestamp_hms(e.timestamp_ms),
                tag,
                e.message
            )
        })
        .collect::<Vec<_>>()
        .join("\n");

    let subtitle = s.logs_buffered(entries.len());
    let paused = state.tools.log_paused;

    let header = embedded_detail_header(
        theme,
        HacGlyph::Logs,
        s.nav_logs,
        Some(&subtitle),
        vec![
            prism_pill_button(
                theme,
                "logs-pause-toggle",
                if paused { s.resume_logs } else { s.pause_logs },
                Some(if paused {
                    HacGlyph::Play
                } else {
                    HacGlyph::Pause
                }),
                if paused {
                    PrismButtonVariant::Primary
                } else {
                    PrismButtonVariant::Secondary
                },
                PrismButtonSize::Sm,
                false,
                |st: &mut HacAppState| {
                    st.tools.log_paused = !st.tools.log_paused;
                    let enable_stream = !st.tools.log_paused;
                    st.log_stream_enabled = enable_stream;
                    st.dispatch(AppCommand::SetLogStream(enable_stream));
                    if enable_stream {
                        st.dispatch(AppCommand::RefreshRecentLogs);
                    }
                },
            ),
            prism_pill_button(
                theme,
                "logs-copy-all",
                s.copy_logs,
                Some(HacGlyph::Copy),
                PrismButtonVariant::Secondary,
                PrismButtonSize::Sm,
                filtered.is_empty(),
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
                entries.is_empty(),
                |st: &mut HacAppState| {
                    st.logs.clear();
                    st.dispatch(AppCommand::ClearLogs);
                },
            ),
        ],
    );

    let level_chips = chip_row(vec![
        filter_chip(
            theme,
            "logs-level-all",
            s.level_all,
            Some(entries.len()),
            state.log_level_filter.is_none(),
            |st: &mut HacAppState| st.log_level_filter = None,
        ),
        filter_chip(
            theme,
            "logs-level-error",
            "ERROR",
            Some(count_err),
            state.log_level_filter == Some(2),
            |st: &mut HacAppState| st.log_level_filter = Some(2),
        ),
        filter_chip(
            theme,
            "logs-level-warn",
            "WARN",
            Some(count_warn),
            state.log_level_filter == Some(3),
            |st: &mut HacAppState| st.log_level_filter = Some(3),
        ),
        filter_chip(
            theme,
            "logs-level-info",
            "INFO",
            Some(count_info),
            state.log_level_filter == Some(4),
            |st: &mut HacAppState| st.log_level_filter = Some(4),
        ),
        filter_chip(
            theme,
            "logs-level-debug",
            "DEBUG",
            Some(count_debug),
            state.log_level_filter == Some(5),
            |st: &mut HacAppState| st.log_level_filter = Some(5),
        ),
    ]);

    let controls = col()
        .w_full()
        .gap(10.0)
        .child(search_pill(
            theme,
            "logs-search-input",
            s.search_placeholder,
            false,
            &state.tools.log_search_edit,
            |st: &mut HacAppState| &mut st.tools.log_search_edit,
        ))
        .child(
            row()
                .w_full()
                .center_y()
                .gap(8.0)
                .child(level_chips)
                .child(spacer())
                .child(if paused {
                    status_badge(theme, s.pause_logs, StatusTone::Warning)
                } else {
                    status_badge(theme, "LIVE", StatusTone::Success)
                }),
        );

    let log_list = if filtered.is_empty() {
        empty_state(theme, s.nav_logs, s.no_log_output, None)
    } else {
        let start = filtered.len().saturating_sub(MAX_RENDERED_LOGS);
        let mut list = col()
            .key("logs-scroll-list")
            .w_full()
            .max_h(540.0)
            .gap(3.0)
            .scroll(ScrollSpec::default());

        for (idx, entry) in filtered[start..].iter().rev().enumerate() {
            let (tag, fg, bg) = log_level_meta(entry.level, theme);
            let ts = format_timestamp_hms(entry.timestamp_ms);
            list = list.child(
                row()
                    .key(format!("log-row-{idx}"))
                    .w_full()
                    .px(12.0)
                    .py(6.0)
                    .gap(10.0)
                    .radius(10.0)
                    .continuous_corners()
                    .fill(if idx % 2 == 1 {
                        theme.tokens.sidebar_well
                    } else {
                        Color::TRANSPARENT
                    })
                    .child(
                        text(ts)
                            .font(theme.ty.mono_sm)
                            .color(theme.tokens.text_faint)
                            .single_line(),
                    )
                    .child(
                        row()
                            .px(7.0)
                            .py(2.0)
                            .radius(theme.tokens.radii.badge)
                            .fill(bg)
                            .child(text(tag).font(theme.ty.mono_sm).color(fg).single_line()),
                    )
                    .child(
                        text(entry.message.clone())
                            .font(theme.ty.mono)
                            .color(if entry.level <= 2 {
                                theme.tokens.red
                            } else if entry.level == 3 {
                                theme.tokens.amber
                            } else {
                                theme.tokens.text
                            })
                            .wrap()
                            .grow(1.0)
                            .shrink()
                            .min_w(0.0),
                    ),
            );
        }

        col()
            .w_full()
            .child(prism_group_label(theme, s.nav_logs))
            .child(prism_grouped_card(theme, true, vec![list]))
    };

    col()
        .key("page-logs")
        .w_full()
        .gap(16.0)
        .child(header)
        .child(controls)
        .child(log_list)
}
