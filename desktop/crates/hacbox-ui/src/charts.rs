//! Reusable HacBox telemetry charts:
//! - Custom pure-CPU cubic Bezier spline [`prism_traffic_spline_chart`] / [`throughput_line_chart`]
//!   matching Electron `TrafficChart.tsx` 1:1 (zero legend, zero Y/X clutter, 2 horizontal
//!   hairlines, smooth Bezier curves + vertical linear gradient fills, 100% `CpuFirst::Only` safe).
//! - Byte-formatted `BarChart` wrappers for daily/app/domain/node traffic rankings.

use rune::{
    Color, Cursor, El, LineCap, Path, Shape, ShapeGradient, canvas_with, col, el, row, text,
};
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
    prism_traffic_spline_chart_on_surface(
        key,
        label,
        download_bps,
        upload_bps,
        height,
        primary,
        divider,
        Color::WHITE,
    )
}

#[allow(clippy::too_many_arguments)]
fn prism_traffic_spline_chart_on_surface(
    key: impl Into<String>,
    label: impl Into<String>,
    download_bps: Vec<f32>,
    upload_bps: Vec<f32>,
    height: f32,
    primary: Color,
    divider: Color,
    surface_bg: Color,
) -> El {
    let gray = Color::srgb(0x8E8E93);
    // Pre-composite stroke tints onto the opaque card surface (`alpha = 1.0`) so Rune's
    // `Op::Stroke` takes the zero-triangulation `KIND_SEGMENT` fast path (`fill[3] >= 0.9995`)
    // instead of expanding every translucent polyline join into triangles.
    let upload_stroke = rune_kit::over(gray.alpha(0.50), surface_bg);
    let download_stroke = rune_kit::over(primary.alpha(0.92), surface_bg);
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

                // Sample each Fritsch-Carlson monotone cubic Hermite span directly via
                // `Path::line_to` instead of `Path::cubic_to` (`TOLERANCE=0.1` emits 5-10+
                // vertices/span -> 5,200-7,400 triangles):
                // - Foreground stroke uses 3 substeps/span on the zero-triangulation
                //   `KIND_SEGMENT` path (silky-smooth C1 cubic curve).
                // - Subtle translucent gradient fill (`alpha 0.06..0.14`) uses 1 span/sample so
                //   Rune's gradient band slicer stays well under 1,500 triangles even on wide
                //   Classic/Compact charts (zero visible gap under the 1.5-2.0pt stroke).
                const STROKE_SUBSTEPS: usize = 3;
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
                    let c1_x = x0 + step_x / 3.0;
                    let c2_x = x1 - step_x / 3.0;
                    let eval = |t: f32| -> [f32; 2] {
                        let u = 1.0 - t;
                        let b0 = u * u * u;
                        let b1 = 3.0 * u * u * t;
                        let b2 = 3.0 * u * t * t;
                        let b3 = t * t * t;
                        [
                            b0 * x0 + b1 * c1_x + b2 * c2_x + b3 * x1,
                            (b0 * y0 + b1 * c1_y + b2 * c2_y + b3 * y1).clamp(lo, hi),
                        ]
                    };
                    for k in 1..=STROKE_SUBSTEPS {
                        let pt = if k == STROKE_SUBSTEPS {
                            [x1, y1]
                        } else {
                            eval(k as f32 / STROKE_SUBSTEPS as f32)
                        };
                        stroke_p = stroke_p.line_to(pt);
                    }
                    fill_p = fill_p.line_to([x1, y1]);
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
            upload_stroke,
            gray.alpha(0.06),
            gray.alpha(0.0),
            1.5,
        );
        draw_series(
            &download_bps,
            download_stroke,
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
    prism_traffic_spline_chart_on_surface(
        spec.key,
        spec.label,
        spec.download_bps.to_vec(),
        spec.upload_bps.to_vec(),
        spec.height,
        t.primary,
        t.divider,
        t.card,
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

/// Clean 1:1 Electron `TrafficStatsPage` collapsed ranking progress bar (`5pt` full-width
/// `t.block` track with proportional Proxy + Direct split fill and ZERO inline `• 代理 / • 直连`
/// legend text clutter — detailed breakdown reveals only when the row is clicked/expanded).
///
/// `proxy_ratio` and `direct_ratio` are each expressed as fractions of the maximum row's total
/// bytes in `[0.0, 1.0]` (`proxy_ratio + direct_ratio <= 1.0`).
pub fn traffic_split_bar_minimal(theme: &HacTheme, proxy_ratio: f32, direct_ratio: f32) -> El {
    let t = &theme.tokens;
    let raw_p = if proxy_ratio.is_finite() {
        proxy_ratio.max(0.0)
    } else {
        0.0
    };
    let raw_d = if direct_ratio.is_finite() {
        direct_ratio.max(0.0)
    } else {
        0.0
    };
    let raw_sum = raw_p + raw_d;
    let (p_frac, d_frac) = if raw_sum <= 0.0 {
        (0.0_f32, 0.0_f32)
    } else {
        let clamped_sum = raw_sum.clamp(0.03, 1.0);
        let scale = clamped_sum / raw_sum;
        (raw_p * scale, raw_d * scale)
    };

    let has_both = p_frac > 0.0 && d_frac > 0.0;
    let mut track = row()
        .w_full()
        .h(5.0)
        .gap(if has_both { 1.5 } else { 0.0 })
        .radius(t.radii.pill)
        .clip_rounded(t.radii.pill)
        .fill(t.block);

    if p_frac > 0.0 {
        track = track.child(
            el().h_full()
                .min_w(4.0)
                .flex_basis_frac(p_frac)
                .radius(t.radii.pill)
                .fill(t.primary),
        );
    }
    if d_frac > 0.0 {
        track = track.child(
            el().h_full()
                .min_w(4.0)
                .flex_basis_frac(d_frac)
                .radius(t.radii.pill)
                .fill(t.chart_direct),
        );
    }
    track
}

/// One stacked bucket entry for [`traffic_stacked_bar_chart`] (`TrafficStatsPage`).
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct TrafficStackedBarEntry {
    pub label: String,
    pub proxy_bytes: u64,
    pub direct_bytes: u64,
    pub show_axis_label: bool,
}

impl TrafficStackedBarEntry {
    pub fn new(
        label: impl Into<String>,
        proxy_bytes: u64,
        direct_bytes: u64,
        show_axis_label: bool,
    ) -> Self {
        Self {
            label: label.into(),
            proxy_bytes,
            direct_bytes,
            show_axis_label,
        }
    }

    pub fn total_bytes(&self) -> u64 {
        self.proxy_bytes.saturating_add(self.direct_bytes)
    }
}

/// Configuration for [`traffic_stacked_bar_chart`].
pub struct TrafficStackedBarChartSpec<'a> {
    pub key: &'a str,
    pub entries: &'a [TrafficStackedBarEntry],
    pub show_proxy: bool,
    pub show_direct: bool,
    pub selected: Option<usize>,
    pub height: f32,
}

/// 1:1 Electron `TrafficStatsPage` stacked Proxy + Direct rounded capsule bar chart
/// (`100% CpuFirst::Only` pure layout capsules, clickable bucket inspection, zero GPU shaders).
pub fn traffic_stacked_bar_chart<S: 'static>(
    theme: &HacTheme,
    spec: &TrafficStackedBarChartSpec<'_>,
    on_select: impl Fn(&mut S, Option<usize>) + Clone + 'static,
) -> El {
    let t = &theme.tokens;
    let bar_area_h = spec.height.max(88.0);
    let max_total = spec
        .entries
        .iter()
        .map(|e| {
            let p = if spec.show_proxy { e.proxy_bytes } else { 0 };
            let d = if spec.show_direct { e.direct_bytes } else { 0 };
            p.saturating_add(d)
        })
        .max()
        .unwrap_or(0)
        .max(1);

    let bar_gap = if spec.entries.len() > 20 { 4.0 } else { 8.0 };
    let bar_max_w = if spec.entries.len() > 20 {
        12.0
    } else if spec.entries.len() > 10 {
        18.0
    } else {
        28.0
    };

    let mut cols_row = row().key(spec.key).w_full().gap(bar_gap).items_end();

    for (idx, entry) in spec.entries.iter().enumerate() {
        let p_bytes = if spec.show_proxy {
            entry.proxy_bytes
        } else {
            0
        };
        let d_bytes = if spec.show_direct {
            entry.direct_bytes
        } else {
            0
        };
        let total = p_bytes.saturating_add(d_bytes);
        let is_selected = spec.selected == Some(idx);
        let dimmed = spec.selected.is_some() && !is_selected;
        let cb = on_select.clone();

        let capsule = if total == 0 {
            el().w_full()
                .max_w(bar_max_w)
                .h(3.0)
                .radius(1.5)
                .fill(t.inset)
        } else {
            let total_h =
                ((total as f64 / max_total as f64) as f32 * bar_area_h).clamp(6.0, bar_area_h);
            let proxy_h = if p_bytes > 0 {
                let raw = (p_bytes as f64 / total as f64) as f32 * total_h;
                if d_bytes > 0 {
                    raw.clamp(3.0, (total_h - 3.0).max(3.0))
                } else {
                    total_h
                }
            } else {
                0.0
            };
            let direct_h = (total_h - proxy_h).max(0.0);

            let mut stack = col()
                .w_full()
                .max_w(bar_max_w)
                .h(total_h)
                .radius(5.0)
                .continuous_corners()
                .clip_rounded(5.0);
            if direct_h > 0.5 {
                stack = stack.child(el().w_full().h(direct_h).fill(t.chart_direct));
            }
            if proxy_h > 0.5 {
                stack = stack.child(el().w_full().h(proxy_h).fill(t.primary));
            }
            stack
        };

        let axis_label = if entry.show_axis_label {
            entry.label.as_str()
        } else {
            ""
        };

        let tip = format!("{} · {}", entry.label, format_bytes(total));
        let mut bucket = col()
            .key(format!("{}-b-{idx}", spec.key))
            .role("button")
            .label(tip.clone())
            .help(tip)
            .focusable(true)
            .cursor(Cursor::Pointer)
            .grow(1.0)
            .shrink()
            .min_w(0.0)
            .items_center()
            .gap(6.0)
            .on_press(move |st: &mut S| {
                let next = if is_selected { None } else { Some(idx) };
                cb(st, next);
            })
            .child(
                col()
                    .w_full()
                    .h(bar_area_h)
                    .justify_end()
                    .items_center()
                    .child(capsule),
            )
            .child(
                text(axis_label.to_owned())
                    .font(theme.ty.micro)
                    .color(if is_selected { t.primary } else { t.text_faint })
                    .single_line(),
            );

        if dimmed {
            bucket = bucket.opacity(0.42);
        }
        cols_row = cols_row.child(bucket);
    }

    cols_row
}
