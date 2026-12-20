//! Reusable HacBox telemetry charts:
//! - Custom pure-CPU cubic Bezier spline [`prism_traffic_spline_chart`] / [`throughput_line_chart`]
//!   matching Electron `TrafficChart.tsx` 1:1 (zero legend, zero Y/X clutter, 2 horizontal
//!   hairlines, smooth Bezier curves + vertical linear gradient fills, 100% `CpuFirst::Only` safe).
//! - Byte-formatted `BarChart` wrappers for daily/app/domain/node traffic rankings.

use rune::{Color, El, LineCap, Path, Shape, ShapeGradient, canvas_with, col, el, row, text};
use rune_kit::BarChart;

use crate::format::{format_bytes, format_bytes_f64};
use crate::theme::HacTheme;
use crate::widgets::status_dot;

/// Configuration for [`throughput_line_chart`] and [`throughput_line_chart_static`].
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

/// 1:1 Electron `TrafficChart.tsx` smooth dual cubic-Bezier spline chart rendered purely on CPU
/// via `canvas_with` + `Shape::fill_path_gradient` (`ShapeGradient`) + `Shape::stroke_path`:
/// - Zero legend, zero Y-axis / X-axis tick text
/// - 2 crisp `1pt` horizontal hairlines at `h/3` and `2h/3`
/// - `max_rate = 16_384.0_f32.max(max_down).max(max_up)` floor so idle flatlines stay calm
/// - Download: `primary.alpha(0.96)` `2.3pt` round stroke + vertical `0.26 -> 0.01` fill
/// - Upload: `#8E8E93` `alpha(0.62)` `1.8pt` round stroke + vertical `0.16 -> 0.01` fill
pub fn prism_traffic_spline_chart(
    key: impl Into<String>,
    label: impl Into<String>,
    download_bps: Vec<f32>,
    upload_bps: Vec<f32>,
    height: f32,
    primary: Color,
    divider: Color,
) -> El {
    let gray = Color::srgb(0x8E8E93);
    canvas_with(move |[w, h], _scale| {
        let mut shape = Shape::new();
        if w <= 2.0 || h <= 2.0 {
            return shape;
        }
        // Subtle 1/3 & 2/3 horizontal hairlines matching Electron TrafficChart.tsx
        for i in 1..=2 {
            let y = (h * (i as f32) / 3.0).round() + 0.5;
            shape = shape.segment([0.0, y], [w, y], 1.0, LineCap::Butt, divider);
        }

        let n = download_bps.len().max(upload_bps.len());
        if n < 2 {
            return shape;
        }

        let max_rate = download_bps
            .iter()
            .chain(upload_bps.iter())
            .copied()
            .filter(|v| v.is_finite() && *v > 0.0)
            .fold(16_384.0_f32, f32::max);
        let usable_h = h * 0.86;
        let bottom_pad = h * 0.06;
        let step_x = w / (n - 1) as f32;

        let mut draw_series =
            |vals: &[f32], stroke_c: Color, top_c: Color, bot_c: Color, sw: f32| {
                let m = vals.len();
                if m < 2 {
                    return;
                }
                let ys: Vec<f32> = vals
                    .iter()
                    .map(|&v| {
                        let norm = if v.is_finite() && v > 0.0 {
                            (v / max_rate).clamp(0.0, 1.0)
                        } else {
                            0.0
                        };
                        h - norm * usable_h - bottom_pad
                    })
                    .collect();

                // Fritsch-Carlson harmonic-mean monotone cubic Hermite tangents:
                // C1 silky-smooth on waves while strictly monotonic (zero peak/floor overshoot).
                let secants: Vec<f32> = (0..m - 1).map(|i| ys[i + 1] - ys[i]).collect();
                let mut tangents = vec![0.0_f32; m];
                tangents[0] = secants[0];
                tangents[m - 1] = secants[m - 2];
                for i in 1..m - 1 {
                    let d0 = secants[i - 1];
                    let d1 = secants[i];
                    if d0 * d1 > 0.0 {
                        tangents[i] = (2.0 * d0 * d1) / (d0 + d1);
                    }
                }

                let mut stroke_p = Path::new().move_to([0.0, ys[0]]);
                let mut fill_p = Path::new().move_to([0.0, h]).line_to([0.0, ys[0]]);
                for i in 0..m - 1 {
                    let x0 = i as f32 * step_x;
                    let x1 = (i + 1) as f32 * step_x;
                    let y0 = ys[i];
                    let y1 = ys[i + 1];
                    let (lo, hi) = if y0 <= y1 { (y0, y1) } else { (y1, y0) };
                    let c1_y = (y0 + tangents[i] / 3.0).clamp(lo, hi);
                    let c2_y = (y1 - tangents[i + 1] / 3.0).clamp(lo, hi);
                    let c1 = [x0 + step_x / 3.0, c1_y];
                    let c2 = [x1 - step_x / 3.0, c2_y];
                    stroke_p = stroke_p.cubic_to(c1, c2, [x1, y1]);
                    fill_p = fill_p.cubic_to(c1, c2, [x1, y1]);
                }
                let end_x = (m - 1) as f32 * step_x;
                fill_p = fill_p.line_to([end_x, h]).close();
                let grad =
                    ShapeGradient::linear([0.0, 0.0], [0.0, h], [(0.0, top_c), (1.0, bot_c)]);
                shape = std::mem::take(&mut shape)
                    .fill_path_gradient(&fill_p, grad)
                    .stroke_path(&stroke_p, sw, LineCap::Round, stroke_c);
            };

        // Upload behind, download crisp primary curve on top (delicate sleek Electron curve)
        draw_series(
            &upload_bps,
            gray.alpha(0.50),
            gray.alpha(0.06),
            gray.alpha(0.0),
            1.5,
        );
        draw_series(
            &download_bps,
            primary.alpha(0.92),
            primary.alpha(0.14),
            primary.alpha(0.0),
            2.0,
        );
        shape
    })
    .key(key.into())
    .label(label.into())
    .w_full()
    .h(height.max(80.0))
}

/// Builds the Electron-parity dual-series (`Download` + `Upload`) real-time throughput spline chart
/// (preserves existing signature for backward compatibility across Dashboard and Traffic pages).
pub fn throughput_line_chart<S: 'static>(
    theme: &HacTheme,
    spec: &ThroughputChartSpec<'_>,
    _on_hover: impl Fn(&mut S, Option<usize>) + 'static,
) -> El {
    throughput_line_chart_static(theme, spec)
}

/// Static dual-series smooth cubic-Bezier spline throughput chart (`CpuFirst::Only` safe).
pub fn throughput_line_chart_static(theme: &HacTheme, spec: &ThroughputChartSpec<'_>) -> El {
    let t = &theme.tokens;
    prism_traffic_spline_chart(
        spec.key,
        spec.label,
        spec.download_bps.to_vec(),
        spec.upload_bps.to_vec(),
        spec.height,
        t.primary,
        t.divider,
    )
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
                        .truncate(),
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
                        .truncate(),
                ),
        );

    col().w_full().gap(6.0).child(bar).child(meta)
}
