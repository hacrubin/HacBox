//! Reusable `rune-kit` `LineChart` and `BarChart` wrappers for HacBox real-time
//! throughput telemetry and daily/app/domain/node traffic analytics.

use rune::{Color, El, col, el, row, text};
use rune_kit::{BarChart, LineChart};

use crate::format::{format_bytes, format_bytes_f64, format_speed_f64};
use crate::theme::HacTheme;
use crate::widgets::status_dot;

/// Configuration for [`throughput_line_chart`].
pub struct ThroughputChartSpec<'a> {
    pub key: &'a str,
    pub label: &'a str,
    pub timestamps: &'a [String],
    pub download_bps: &'a [f32],
    pub upload_bps: &'a [f32],
    pub download_label: &'a str,
    pub upload_label: &'a str,
    pub height: f32,
    pub hovered: Option<usize>,
}

/// Builds a dual-series (`Download` + `Upload`) real-time throughput `LineChart` with hover support.
pub fn throughput_line_chart<S: 'static>(
    theme: &HacTheme,
    spec: &ThroughputChartSpec<'_>,
    on_hover: impl Fn(&mut S, Option<usize>) + 'static,
) -> El {
    let chart = build_throughput_base(theme, spec)
        .hovered(spec.hovered)
        .on_hover(on_hover)
        .build(&theme.kit);
    wrap_throughput_legend(theme, spec, chart)
}

/// Static (non-interactive) dual-series throughput `LineChart`.
pub fn throughput_line_chart_static(theme: &HacTheme, spec: &ThroughputChartSpec<'_>) -> El {
    let chart = build_throughput_base(theme, spec)
        .hovered(spec.hovered)
        .build(&theme.kit);
    wrap_throughput_legend(theme, spec, chart)
}

fn build_throughput_base(theme: &HacTheme, spec: &ThroughputChartSpec<'_>) -> LineChart {
    let t = &theme.tokens;
    let mut chart = LineChart::new(spec.key)
        .label(spec.label)
        .height(spec.height.max(80.0))
        .line_width(2.0)
        .series_colored(spec.download_label, spec.download_bps.to_vec(), t.primary)
        .series_colored(spec.upload_label, spec.upload_bps.to_vec(), t.tertiary)
        .format(|v| format_speed_f64(f64::from(v)));

    if !spec.timestamps.is_empty() {
        chart = chart.labels(spec.timestamps.iter().cloned());
    }
    chart
}

fn wrap_throughput_legend(theme: &HacTheme, spec: &ThroughputChartSpec<'_>, chart: El) -> El {
    let t = &theme.tokens;
    let legend = row()
        .w_full()
        .center_y()
        .gap(14.0)
        .child(
            row()
                .center_y()
                .gap(6.0)
                .child(status_dot(t.primary, 7.0))
                .child(
                    text(spec.download_label.to_owned())
                        .font(theme.kit.ty.small_medium)
                        .color(t.text_muted)
                        .single_line(),
                ),
        )
        .child(
            row()
                .center_y()
                .gap(6.0)
                .child(status_dot(t.tertiary, 7.0))
                .child(
                    text(spec.upload_label.to_owned())
                        .font(theme.kit.ty.small_medium)
                        .color(t.text_muted)
                        .single_line(),
                ),
        );

    col().w_full().gap(8.0).child(legend).child(chart)
}

/// One labeled bar entry for daily, per-app, per-domain, or per-node traffic rankings.
#[derive(Clone, Debug, PartialEq)]
pub struct TrafficBarEntry {
    pub label: String,
    pub bytes: u64,
}

impl TrafficBarEntry {
    pub fn new(label: impl Into<String>, bytes: u64) -> Self {
        Self {
            label: label.into(),
            bytes,
        }
    }
}

/// Configuration for [`traffic_bar_chart`].
pub struct TrafficBarChartSpec<'a> {
    pub key: &'a str,
    pub label: &'a str,
    pub entries: &'a [TrafficBarEntry],
    pub horizontal: bool,
    pub height: f32,
    pub color: Option<Color>,
    pub hovered: Option<usize>,
}

/// Builds a byte-formatted `BarChart` (upright for daily history, or horizontal for rankings).
pub fn traffic_bar_chart<S: 'static>(
    theme: &HacTheme,
    spec: &TrafficBarChartSpec<'_>,
    on_hover: impl Fn(&mut S, Option<usize>) + 'static,
) -> El {
    build_traffic_bar_base(theme, spec)
        .hovered(spec.hovered)
        .on_hover(on_hover)
        .build(&theme.kit)
}

/// Static (non-interactive) byte-formatted `BarChart`.
pub fn traffic_bar_chart_static(theme: &HacTheme, spec: &TrafficBarChartSpec<'_>) -> El {
    build_traffic_bar_base(theme, spec)
        .hovered(spec.hovered)
        .build(&theme.kit)
}

fn build_traffic_bar_base(theme: &HacTheme, spec: &TrafficBarChartSpec<'_>) -> BarChart {
    let mut chart = BarChart::new(spec.key)
        .label(spec.label)
        .color(spec.color.unwrap_or(theme.tokens.primary))
        .height(spec.height.max(80.0))
        .format(|v| format_bytes_f64(f64::from(v)));

    if spec.horizontal {
        chart = chart.horizontal();
    }
    for entry in spec.entries {
        chart = chart.bar(entry.label.clone(), entry.bytes as f32);
    }
    chart
}

/// Two-segment Proxy vs Direct traffic split bar with formatted totals.
pub fn traffic_split_bar(
    theme: &HacTheme,
    proxy_bytes: u64,
    direct_bytes: u64,
    proxy_label: &str,
    direct_label: &str,
) -> El {
    let t = &theme.tokens;
    let total = proxy_bytes.saturating_add(direct_bytes);
    let proxy_frac = if total == 0 {
        0.5
    } else {
        (proxy_bytes as f32 / total as f32).clamp(0.0, 1.0)
    };
    let direct_frac = (1.0 - proxy_frac).clamp(0.0, 1.0);

    let bar = row()
        .w_full()
        .h(8.0)
        .gap(2.0)
        .radius(t.radii.pill)
        .fill(t.inset)
        .child(
            el().h_full()
                .flex_basis_frac(proxy_frac)
                .radius(t.radii.pill)
                .fill(t.primary),
        )
        .child(
            el().h_full()
                .flex_basis_frac(direct_frac)
                .radius(t.radii.pill)
                .fill(t.chart_direct),
        );

    let meta = row()
        .w_full()
        .justify_between()
        .center_y()
        .child(
            row()
                .center_y()
                .gap(6.0)
                .child(status_dot(t.primary, 7.0))
                .child(
                    text(format!("{proxy_label}: {}", format_bytes(proxy_bytes)))
                        .font(theme.kit.ty.small)
                        .color(t.text_muted)
                        .single_line(),
                ),
        )
        .child(
            row()
                .center_y()
                .gap(6.0)
                .child(status_dot(t.chart_direct, 7.0))
                .child(
                    text(format!("{direct_label}: {}", format_bytes(direct_bytes)))
                        .font(theme.kit.ty.small)
                        .color(t.text_muted)
                        .single_line(),
                ),
        );

    col().w_full().gap(6.0).child(bar).child(meta)
}
