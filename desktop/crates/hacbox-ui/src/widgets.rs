//! Reusable HacBox Prism UI components built on `rune` and `rune-kit`.
//!
//! Includes both backward-compatible foundational helpers and 1:1 Electron `PrismKit` equivalents:
//! borderless continuous-corner cards (`prism_card`, `prism_grouped_card`, `settings_group`),
//! `prism_setting_row`, `prism_switch`, `hero_power_capsule`, `hero_connect_orb`,
//! `prism_segmented_control`, `prism_pill_button`, `prism_top_icon_button`, `tool_hub_card`,
//! `profile_traffic_bar`, `theme_mode_preview_tile`, `color_swatch_button`, and vector flags.
//!
//! Every widget obeys the `CpuFirst::Only` safety matrix (zero `.blur`, `.backdrop_blur`,
//! `.drop_shadow`, `.mask_linear`, or `.shader`).

use std::collections::HashMap;
use std::f32::consts::FRAC_PI_2;
use std::sync::{LazyLock, Mutex};

use rune::{
    Color, Cursor, El, IntoPressHandler, LineCap, LoopSpec, Path, Pixels, Shape, Spring,
    SurfaceFit, SvgRasterOptions, Tx, canvas, col, el, row, spacer, svg_rgba_with_options, text,
};
use rune_kit::{
    Badge, BadgeVariant, Button, ButtonSkin, ButtonVariant, ControlSize, Dialog, Select,
    SelectAppearance, SelectOption, SelectState, Switch, Toast,
};

use crate::flags::country_flag_svg;
use crate::format::{format_country_code, format_latency_ms, latency_colors, protocol_short_tag};
use crate::icons::{HacGlyph, hac_icon};
use crate::theme::{HacTheme, PaletteId, ResolvedAppearance, ThemeAppearance, color_to_hex};

/// Semantic visual tone for badges, pills, and indicators.
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq, Hash)]
pub enum StatusTone {
    #[default]
    Neutral,
    Accent,
    Success,
    Warning,
    Danger,
    Info,
}

impl StatusTone {
    pub fn colors(self, theme: &HacTheme) -> (Color, Color) {
        let t = &theme.tokens;
        match self {
            Self::Neutral => (t.text_muted, t.block),
            Self::Accent => (t.primary, t.primary_soft),
            Self::Success => (t.green, t.green_soft),
            Self::Warning => (t.amber, t.amber_soft),
            Self::Danger => (t.red, t.red_soft),
            Self::Info => (t.blue, t.blue_soft),
        }
    }

    pub fn accent_color(self, theme: &HacTheme) -> Color {
        self.colors(theme).0
    }
}

/// Visual tone for [`toast_banner`].
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq, Hash)]
pub enum ToastTone {
    #[default]
    Info,
    Success,
    Warning,
    Error,
}

impl ToastTone {
    pub fn dot_color(self, theme: &HacTheme) -> Color {
        match self {
            Self::Info => theme.tokens.primary,
            Self::Success => theme.tokens.green,
            Self::Warning => theme.tokens.amber,
            Self::Error => theme.tokens.red,
        }
    }
}

/// Button emphasis variant matching Electron `PrismPillButton`.
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq, Hash)]
pub enum PrismButtonVariant {
    Primary,
    #[default]
    Secondary,
    Danger,
    Ghost,
}

/// Button height/padding preset matching Electron `PrismPillButton`.
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq, Hash)]
pub enum PrismButtonSize {
    Sm,
    #[default]
    Md,
    Lg,
}

/// Standard page header with title, optional subtitle, and trailing action controls.
pub fn page_header(
    theme: &HacTheme,
    title: impl Into<String>,
    subtitle: Option<&str>,
    actions: Vec<El>,
) -> El {
    let t = &theme.tokens;
    let mut left = col().grow(1.0).shrink().min_w(0.0).gap(2.0).child(
        text(title.into())
            .font(theme.ty.page_title)
            .color(t.text)
            .single_line(),
    );
    if let Some(sub) = subtitle.filter(|s| !s.trim().is_empty()) {
        left = left.child(
            text(sub.to_owned())
                .font(theme.ty.caption)
                .color(t.text_muted)
                .single_line(),
        );
    }

    let mut hdr = row().w_full().center_y().gap(12.0).pb(8.0).child(left);
    if !actions.is_empty() {
        hdr = hdr.child(row().center_y().gap(8.0).children(actions));
    }
    hdr
}

/// Clean borderless-feel Prism surface card with generous `20pt` padding, continuous squircle
/// corners, and subtle `5.5%` hairline border (1:1 Electron `PrismCard`).
pub fn prism_card(theme: &HacTheme, children: Vec<El>) -> El {
    prism_card_padded(theme, 20.0, children)
}

/// Prism surface card with configurable inner padding and continuous corners.
pub fn prism_card_padded(theme: &HacTheme, padding: f32, children: Vec<El>) -> El {
    let t = &theme.tokens;
    col()
        .w_full()
        .padding(padding)
        .gap(12.0)
        .radius(t.radii.card_lg)
        .continuous_corners()
        .fill(t.card)
        .border(1.0, t.card_border)
        .children(children)
}

/// Interactive Prism card (for selectable nodes, profiles, or quick-jump tiles).
pub fn prism_card_clickable<M>(
    theme: &HacTheme,
    key: impl Into<String>,
    selected: bool,
    on_press: impl IntoPressHandler<M>,
    children: Vec<El>,
) -> El {
    let t = &theme.tokens;
    let fill = if selected {
        rune_kit::over(t.primary.alpha(0.08), t.card)
    } else {
        t.card
    };
    let mut card = col()
        .key(key.into())
        .role("button")
        .focusable(true)
        .cursor(Cursor::Pointer)
        .w_full()
        .padding(16.0)
        .gap(10.0)
        .radius(t.radii.node)
        .continuous_corners()
        .fill(fill)
        .hover_fill(if selected { fill } else { t.hover })
        .on_press(on_press)
        .children(children);
    if !selected {
        card = card.border(1.0, t.card_border);
    }
    card
}

/// Grouped preference / list container (`radius: 24`, continuous corners, zero inner gap so
/// inset hairline dividers sit flush — 1:1 Electron `PrismGroupedCard`).
pub fn prism_grouped_card(theme: &HacTheme, padded: bool, children: Vec<El>) -> El {
    let t = &theme.tokens;
    let mut card = col()
        .w_full()
        .radius(t.radii.card_lg)
        .continuous_corners()
        .clip_rounded(t.radii.card_lg)
        .fill(t.card)
        .border(1.0, t.card_border);
    if padded {
        card = card.padding(6.0).gap(2.0);
    }
    card.children(children)
}

/// Level-2 borderless inset subcard nestled inside a [`prism_grouped_card`] beneath a detached
/// toggle row (1:1 Electron `SettingsPage.tsx` & `ExternalController.tsx`: `t.block`, `radius: 16`,
/// zero colored borders).
pub fn prism_inset_subcard(theme: &HacTheme, children: Vec<El>) -> El {
    let t = &theme.tokens;
    el().w_full().px(12.0).pb(12.0).pt(2.0).child(
        col()
            .w_full()
            .radius(16.0)
            .continuous_corners()
            .clip_rounded(16.0)
            .fill(t.block)
            .children(children),
    )
}

/// Convenience Level-2 [`prism_inset_subcard`] that automatically interleaves `18pt`-indented
/// hairline dividers between rows.
pub fn prism_inset_subcard_rows(theme: &HacTheme, rows: Vec<El>) -> El {
    let mut interleaved = Vec::with_capacity(rows.len().saturating_mul(2));
    for (idx, row_el) in rows.into_iter().enumerate() {
        if idx > 0 {
            interleaved.push(hairline_divider_inset(theme, 18.0, 18.0));
        }
        interleaved.push(row_el);
    }
    prism_inset_subcard(theme, interleaved)
}

/// Borderless Apple/Electron `PrismCheckbox` (`20 × 20pt`, continuous `6pt` squircle, primary fill
/// + crisp white `HacGlyph::Check` when checked; zero colored borders on tinted surfaces).
pub fn prism_checkbox<M>(
    theme: &HacTheme,
    key: impl Into<String>,
    label: impl Into<String>,
    checked: bool,
    disabled: bool,
    on_press: impl IntoPressHandler<M>,
) -> El {
    let t = &theme.tokens;
    let mut box_el = el()
        .key(key.into())
        .role("checkbox")
        .label(label.into())
        .checked(checked)
        .size(20.0, 20.0)
        .radius(6.5)
        .continuous_corners()
        .center();

    if checked {
        box_el = box_el
            .fill(if disabled {
                t.primary.alpha(0.45)
            } else {
                t.primary
            })
            .child(hac_icon(HacGlyph::Check, 12.0, t.on_primary, false));
    } else {
        box_el = box_el.fill(t.card).border(1.4, t.text_faint.alpha(0.45));
    }

    if disabled {
        box_el.disabled(true).opacity(0.5)
    } else {
        box_el
            .focusable(true)
            .cursor(Cursor::Pointer)
            .hover_brightness(if checked { 0.92 } else { 0.97 })
            .on_press(on_press)
    }
}

/// Muted group label positioned above a [`prism_grouped_card`] (`PrismGroupLabel`).
pub fn prism_group_label(theme: &HacTheme, label: impl Into<String>) -> El {
    el().w_full().px(14.0).pt(4.0).pb(6.0).child(
        text(label.into())
            .font(theme.ty.caption_medium)
            .color(theme.tokens.text_muted)
            .single_line(),
    )
}

/// Complete Apple / Electron Prism grouped settings section: optional muted group header +
/// [`prism_grouped_card`] automatically inserting `18pt`-indented hairline dividers between rows.
pub fn settings_group(theme: &HacTheme, label: Option<&str>, rows: Vec<El>) -> El {
    let mut interleaved = Vec::with_capacity(rows.len().saturating_mul(2));
    for (idx, row_el) in rows.into_iter().enumerate() {
        if idx > 0 {
            interleaved.push(hairline_divider_inset(theme, 18.0, 0.0));
        }
        interleaved.push(row_el);
    }
    let card = prism_grouped_card(theme, false, interleaved);
    let mut section = col().w_full();
    if let Some(title) = label.filter(|s| !s.trim().is_empty()) {
        section = section.child(prism_group_label(theme, title));
    }
    section.child(card)
}

/// Compact KPI / telemetry metric tile (label, prominent monospace/medium value, optional sublabel).
pub fn metric_tile(
    theme: &HacTheme,
    label: impl Into<String>,
    value: impl Into<String>,
    sublabel: Option<&str>,
    accent: Option<Color>,
) -> El {
    let t = &theme.tokens;
    let mut tile = col()
        .grow(1.0)
        .shrink()
        .min_w(130.0)
        .padding(16.0)
        .gap(4.0)
        .radius(t.radii.card)
        .continuous_corners()
        .fill(t.card)
        .border(1.0, t.card_border)
        .child(
            text(label.into())
                .font(theme.ty.caption_medium)
                .color(t.text_muted)
                .single_line(),
        )
        .child(
            text(value.into())
                .font(theme.ty.kpi)
                .color(accent.unwrap_or(t.text))
                .single_line(),
        );
    if let Some(sub) = sublabel.filter(|s| !s.trim().is_empty()) {
        tile = tile.child(
            text(sub.to_owned())
                .font(theme.ty.micro)
                .color(t.text_faint)
                .single_line(),
        );
    }
    tile
}

/// Small circular indicator dot (used inside status badges, toasts, and connection rows).
pub fn status_dot(color: Color, size: f32) -> El {
    el().size(size, size)
        .radius(size * 0.5)
        .fill(color)
        .a11y_hidden()
}

/// Status indicator with soft outer halo ring when `active` (1:1 Electron `PulsingStatusDot`,
/// 100% pure CPU with zero GPU shaders). Always keeps a constant 2-node hierarchy so flipping
/// `active` never remounts sibling elements or causes a 1-frame flicker.
pub fn pulsing_status_dot(color: Color, active: bool) -> El {
    let halo = if active {
        color.alpha(0.24)
    } else {
        Color::TRANSPARENT
    };
    el().size(16.0, 16.0).center().a11y_hidden().child(
        el().size(15.0, 15.0)
            .radius(7.5)
            .fill(halo)
            .center()
            .child(status_dot(color, 9.0)),
    )
}

/// Semantic status pill built on `rune_kit::Badge` with optional status dot.
pub fn status_badge(theme: &HacTheme, label: impl Into<String>, tone: StatusTone) -> El {
    let (fg, bg) = tone.colors(theme);
    let variant = match tone {
        StatusTone::Neutral => BadgeVariant::Neutral,
        StatusTone::Accent | StatusTone::Info => BadgeVariant::Accent,
        StatusTone::Success => BadgeVariant::Success,
        StatusTone::Warning => BadgeVariant::Warning,
        StatusTone::Danger => BadgeVariant::Danger,
    };
    Badge::new(label)
        .variant(variant)
        .leading(status_dot(fg, 6.0))
        .colors(bg, fg, None)
        .build(&theme.kit)
}

/// Compact inline tag pill (`TinyTagPill`, e.g. `"LAN"`, `"NEW"`, `"TUN"`).
pub fn tiny_tag_pill(theme: &HacTheme, label: impl Into<String>, accent: Option<Color>) -> El {
    let t = &theme.tokens;
    let (fg, bg) = match accent {
        Some(c) => (c, c.alpha(0.15)),
        None => (t.text_muted, t.block),
    };
    row()
        .px(7.0)
        .py(2.5)
        .radius(t.radii.badge)
        .center_y()
        .fill(bg)
        .child(crate::flags::flag_text_inline(
            theme,
            &label.into(),
            theme.ty.badge,
            fg,
            15.0,
            10.0,
        ))
}

/// Section heading with muted medium label and optional trailing control.
pub fn section_title(theme: &HacTheme, title: impl Into<String>, trailing: Option<El>) -> El {
    let mut r = row()
        .w_full()
        .center_y()
        .justify_between()
        .px(4.0)
        .pt(4.0)
        .pb(4.0)
        .child(
            text(title.into())
                .font(theme.ty.section_title)
                .color(theme.tokens.text_muted)
                .single_line(),
        );
    if let Some(tail) = trailing {
        r = r.child(tail);
    }
    r
}

/// Section heading with optional leading [`HacGlyph`] SVG icon (`SectionHeader` in `PrismKit.tsx`).
pub fn section_header_icon(
    theme: &HacTheme,
    glyph: Option<HacGlyph>,
    title: impl Into<String>,
    trailing: Option<El>,
) -> El {
    let t = &theme.tokens;
    let mut left = row().center_y().gap(8.0);
    if let Some(g) = glyph {
        left = left.child(hac_icon(g, 16.0, t.text_muted, false));
    }
    left = left.child(
        text(title.into())
            .font(theme.ty.section_title)
            .color(t.text_muted)
            .single_line(),
    );
    let mut r = row().w_full().center_y().justify_between().child(left);
    if let Some(tail) = trailing {
        r = r.child(tail);
    }
    r
}

/// Subtle 1pt horizontal hairline divider.
pub fn hairline_divider(theme: &HacTheme) -> El {
    el().w_full()
        .h(1.0)
        .fill(theme.tokens.divider)
        .a11y_hidden()
}

/// Indented 1pt horizontal hairline divider (`PrismHairlineDivider` in `PrismKit.tsx`).
pub fn hairline_divider_inset(theme: &HacTheme, start_indent: f32, end_indent: f32) -> El {
    el().w_full()
        .pl(start_indent.max(0.0))
        .pr(end_indent.max(0.0))
        .child(hairline_divider(theme))
        .a11y_hidden()
}

/// Configuration for [`prism_setting_row`] and [`prism_setting_row_static`].
pub struct PrismSettingRowSpec<'a> {
    pub key: &'a str,
    pub title: &'a str,
    pub subtitle: Option<&'a str>,
    pub glyph: Option<HacGlyph>,
    pub value_text: Option<&'a str>,
    pub value_live: Option<&'a rune::LiveText>,
    pub show_chevron: bool,
    pub selected: bool,
    pub inset: bool,
    pub detached: bool,
    pub destructive: bool,
}

impl<'a> PrismSettingRowSpec<'a> {
    pub const fn new(key: &'a str, title: &'a str) -> Self {
        Self {
            key,
            title,
            subtitle: None,
            glyph: None,
            value_text: None,
            value_live: None,
            show_chevron: true,
            selected: false,
            inset: false,
            detached: false,
            destructive: false,
        }
    }

    pub const fn subtitle(mut self, subtitle: &'a str) -> Self {
        self.subtitle = Some(subtitle);
        self
    }

    pub const fn glyph(mut self, glyph: HacGlyph) -> Self {
        self.glyph = Some(glyph);
        self
    }

    pub const fn value_text(mut self, value: &'a str) -> Self {
        self.value_text = Some(value);
        self
    }

    pub const fn value_live(mut self, live: &'a rune::LiveText) -> Self {
        self.value_live = Some(live);
        self
    }

    pub const fn show_chevron(mut self, show: bool) -> Self {
        self.show_chevron = show;
        self
    }

    pub const fn selected(mut self, selected: bool) -> Self {
        self.selected = selected;
        self
    }

    pub const fn inset(mut self, inset: bool) -> Self {
        self.inset = inset;
        self
    }

    /// Detached compact header geometry used above an open Level-2 [`prism_inset_subcard`].
    pub const fn detached(mut self, detached: bool) -> Self {
        self.detached = detached;
        self
    }

    pub const fn destructive(mut self, destructive: bool) -> Self {
        self.destructive = destructive;
        self
    }
}

fn build_setting_row_shell(
    theme: &HacTheme,
    spec: &PrismSettingRowSpec<'_>,
    clickable: bool,
    trailing: Option<El>,
) -> El {
    let t = &theme.tokens;
    let has_sub = spec.subtitle.is_some_and(|s| !s.trim().is_empty());
    let (min_h, px, py, radius) = if spec.detached {
        (46.0, 12.0, 8.0, 14.0)
    } else if spec.inset {
        (44.0, 13.0, 8.0, 16.0)
    } else {
        (if has_sub { 58.0 } else { 54.0 }, 18.0, 10.0, 0.0)
    };

    let icon_color = if spec.destructive {
        t.red
    } else if spec.selected {
        t.primary
    } else {
        t.text_muted
    };
    let title_color = if spec.destructive {
        t.red
    } else if spec.selected {
        t.primary
    } else {
        t.text
    };

    let mut copy = col().grow(1.0).shrink().min_w(0.0).gap(2.0).child(
        text(spec.title.to_owned())
            .font(if spec.selected {
                theme.ty.row_title_medium
            } else {
                theme.ty.row_title
            })
            .color(title_color)
            .truncate(),
    );
    if let Some(sub) = spec.subtitle.filter(|s| !s.trim().is_empty()) {
        copy = copy.child(
            text(sub.to_owned())
                .font(theme.ty.caption)
                .color(t.text_muted)
                .truncate(),
        );
    }

    let mut left = row().grow(1.0).shrink().min_w(0.0).center_y().gap(14.0);
    if let Some(g) = spec.glyph {
        left = left.child(hac_icon(g, 19.0, icon_color, spec.selected));
    }
    left = left.child(copy);

    let right = if let Some(tail) = trailing {
        tail
    } else {
        let mut r = row().center_y().gap(6.0);
        if let Some(live) = spec.value_live {
            let fallback = spec.value_text.unwrap_or("0");
            r = r.child(
                text(fallback.to_owned())
                    .font(theme.ty.body)
                    .color(if spec.selected {
                        t.primary
                    } else {
                        t.text_muted
                    })
                    .single_line()
                    .live_text_reflow(live),
            );
        } else if let Some(val) = spec.value_text.filter(|s| !s.trim().is_empty()) {
            r = r.child(
                text(val.to_owned())
                    .font(theme.ty.body)
                    .color(if spec.selected {
                        t.primary
                    } else {
                        t.text_muted
                    })
                    .single_line(),
            );
        }
        if spec.show_chevron && clickable {
            r = r.child(hac_icon(
                HacGlyph::ChevronRight,
                15.0,
                if spec.selected {
                    t.primary
                } else {
                    t.text_faint
                },
                false,
            ));
        }
        r
    };

    let fill = if spec.selected {
        t.primary_soft
    } else {
        Color::TRANSPARENT
    };
    let mut r = row()
        .key(spec.key.to_owned())
        .w_full()
        .min_h(min_h)
        .px(px)
        .py(py)
        .gap(14.0)
        .center_y()
        .justify_between()
        .fill(fill)
        .child(left)
        .child(right);
    if radius > 0.0 {
        r = r.radius(radius).continuous_corners();
    }
    r
}

/// Interactive Electron `PrismSettingRow` (leading SVG glyph, title/subtitle, value text or
/// custom trailing control, and crisp `HacGlyph::ChevronRight` indicator).
pub fn prism_setting_row<M>(
    theme: &HacTheme,
    spec: &PrismSettingRowSpec<'_>,
    trailing: Option<El>,
    on_press: impl IntoPressHandler<M>,
) -> El {
    let t = &theme.tokens;
    let hover = if spec.selected {
        t.primary_soft
    } else if theme.is_dark() {
        Color::WHITE.alpha(0.035)
    } else {
        Color::srgb(0x1C1C1E).alpha(0.028)
    };
    let row_el = build_setting_row_shell(theme, spec, true, trailing)
        .role("button")
        .label(spec.title.to_owned())
        .a11y_selected(spec.selected)
        .focusable(true)
        .cursor(Cursor::Pointer)
        .hover_fill(hover)
        .press_fill(t.pressed)
        .on_press(on_press);
    let wrap = el()
        .key(format!("{}-wrap", spec.key))
        .w_full()
        .child(row_el);
    if spec.detached {
        wrap.px(6.0).py(4.0)
    } else {
        wrap
    }
}

/// Non-interactive `PrismSettingRow` (for rows whose trailing control owns interaction, or info rows).
pub fn prism_setting_row_static(
    theme: &HacTheme,
    spec: &PrismSettingRowSpec<'_>,
    trailing: Option<El>,
) -> El {
    let row_el = build_setting_row_shell(theme, spec, false, trailing);
    let wrap = el()
        .key(format!("{}-wrap", spec.key))
        .w_full()
        .child(row_el);
    if spec.detached {
        wrap.px(6.0).py(4.0)
    } else {
        wrap
    }
}

/// Authentic Electron/Apple `PrismSwitch` (`48 × 28pt` capsule track, `22 × 22pt` elevated white
/// circular thumb — 100% pure CPU with zero `NeedsGpu`).
pub fn prism_switch<M>(
    theme: &HacTheme,
    key: impl Into<String>,
    label: impl Into<String>,
    checked: bool,
    disabled: bool,
    on_press: impl IntoPressHandler<M>,
) -> El {
    let t = &theme.tokens;
    let track_fill = if checked {
        if disabled {
            t.primary.alpha(0.45)
        } else {
            t.primary
        }
    } else if disabled {
        t.inset.alpha(0.55)
    } else {
        t.inset
    };

    let thumb = el()
        .size(22.0, 22.0)
        .radius(11.0)
        .fill(Color::WHITE)
        .box_shadow(t.shadows.switch_thumb)
        .a11y_hidden();

    let mut track = row()
        .key(key.into())
        .role("switch")
        .label(label.into())
        .checked(checked)
        .size(48.0, 28.0)
        .padding(3.0)
        .center_y()
        .radius(t.radii.pill)
        .fill(track_fill);

    if checked {
        track = track.justify_end();
    } else {
        track = track.justify_start();
    }
    track = track.child(thumb);

    if disabled {
        track.disabled(true)
    } else {
        track
            .focusable(true)
            .cursor(Cursor::Pointer)
            .on_press(on_press)
    }
}

/// Full Electron `PrismSwitchRow`: leading optional SVG glyph + title/subtitle + [`prism_switch`].
#[allow(clippy::too_many_arguments)]
pub fn prism_switch_row<M>(
    theme: &HacTheme,
    key: impl Into<String>,
    glyph: Option<HacGlyph>,
    title: impl Into<String>,
    subtitle: Option<&str>,
    checked: bool,
    disabled: bool,
    on_toggle: impl IntoPressHandler<M> + Clone,
) -> El {
    prism_switch_row_detached(
        theme, key, glyph, title, subtitle, checked, disabled, false, on_toggle,
    )
}

/// Full Electron `PrismSwitchRow` with explicit `detached` geometry for Level-2 inset headers.
#[allow(clippy::too_many_arguments)]
pub fn prism_switch_row_detached<M>(
    theme: &HacTheme,
    key: impl Into<String>,
    glyph: Option<HacGlyph>,
    title: impl Into<String>,
    subtitle: Option<&str>,
    checked: bool,
    disabled: bool,
    detached: bool,
    on_toggle: impl IntoPressHandler<M> + Clone,
) -> El {
    let key_str = key.into();
    let title_str = title.into();
    let switch = prism_switch(
        theme,
        key_str.clone(),
        title_str.clone(),
        checked,
        disabled,
        on_toggle.clone(),
    );
    let mut spec = PrismSettingRowSpec::new(&key_str, &title_str)
        .show_chevron(false)
        .detached(detached);
    if let Some(g) = glyph {
        spec = spec.glyph(g);
    }
    if let Some(sub) = subtitle {
        spec = spec.subtitle(sub);
    }
    let row_key = format!("{key_str}-row");
    spec.key = &row_key;
    if disabled {
        prism_setting_row_static(theme, &spec, Some(switch))
    } else {
        prism_setting_row(theme, &spec, Some(switch), on_toggle)
    }
}

/// 1:1 Electron/Android `HeroPowerCapsule` (`64 × 39pt` borderless pill):
/// - Running: soft borderless primary tint (`0.14` light / `0.22` dark) + filled `Stop` icon
/// - Transitioning: soft borderless primary tint + `Sync` vector icon
/// - Stopped: vibrant solid primary capsule + filled `Play` icon
pub fn hero_power_capsule<M>(
    theme: &HacTheme,
    key: impl Into<String>,
    is_running: bool,
    is_transitioning: bool,
    label: impl Into<String>,
    on_press: impl IntoPressHandler<M>,
) -> El {
    let t = &theme.tokens;
    let key_str = key.into();
    let label_str = label.into();

    let icon_key = format!("{key_str}-icon");
    if is_running {
        let p = t.primary;
        let fill_bg = p.alpha(if theme.is_dark() { 0.22 } else { 0.14 });
        return el()
            .key(key_str)
            .role("button")
            .label(label_str)
            .focusable(true)
            .cursor(Cursor::Pointer)
            .size(64.0, 39.0)
            .radius(t.radii.pill)
            .fill(fill_bg)
            .hover_brightness(if theme.is_dark() { 1.08 } else { 0.96 })
            .on_press(on_press)
            .center()
            .child(
                el().key(icon_key)
                    .child(hac_icon(HacGlyph::Stop, 15.0, p, true)),
            );
    }

    if is_transitioning {
        return el()
            .key(key_str)
            .role("button")
            .label(label_str)
            .disabled(true)
            .size(64.0, 39.0)
            .radius(t.radii.pill)
            .fill(t.primary.alpha(if theme.is_dark() { 0.20 } else { 0.14 }))
            .center()
            .child(
                el().key(icon_key)
                    .child(hac_icon(HacGlyph::Sync, 16.0, t.primary, false)),
            );
    }

    el().key(key_str)
        .role("button")
        .label(label_str)
        .focusable(true)
        .cursor(Cursor::Pointer)
        .size(64.0, 39.0)
        .radius(t.radii.pill)
        .fill(t.primary)
        .hover_brightness(0.92)
        .on_press(on_press)
        .center()
        .child(
            el().key(icon_key)
                .child(hac_icon(HacGlyph::Play, 17.0, t.on_primary, true)),
        )
}

const MAX_FOCUS_ORB_CACHE: usize = 32;
type FocusOrbKey = (ResolvedAppearance, PaletteId, bool, bool, u32);
type FocusOrbCache = Mutex<HashMap<FocusOrbKey, Pixels>>;

static FOCUS_ORB_CACHE: LazyLock<FocusOrbCache> = LazyLock::new(|| Mutex::new(HashMap::new()));

fn focus_orb_svg(theme: &HacTheme, is_running: bool, is_transitioning: bool) -> String {
    let dark = theme.is_dark();
    let primary_hex = color_to_hex(theme.tokens.primary);
    let glow_opacity = if is_running {
        if dark { "0.34" } else { "0.24" }
    } else {
        "0.06"
    };
    let rear_fill = if is_running || is_transitioning {
        primary_hex.as_str()
    } else if dark {
        "#3A3A3E"
    } else {
        "#BAC3D2"
    };
    let shadow_fill = if is_running {
        primary_hex.as_str()
    } else {
        "#000000"
    };
    let shadow_opacity = if dark { "0.28" } else { "0.12" };
    let (front_fill, front_opacity, stroke_opacity) = if dark {
        ("#3C4048", "0.80", "0.36")
    } else {
        ("#FFFFFF", "0.88", "0.96")
    };

    format!(
        concat!(
            r##"<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 164 164" width="164" height="164" fill="none">"##,
            r##"<defs>"##,
            r##"<radialGradient id="focus-hero-glow" cx="50%" cy="50%" r="50%">"##,
            r##"<stop offset="0%" stop-color="{primary_hex}" stop-opacity="{glow_opacity}"/>"##,
            r##"<stop offset="100%" stop-color="{primary_hex}" stop-opacity="0"/>"##,
            r##"</radialGradient>"##,
            r##"</defs>"##,
            r##"<circle cx="82" cy="82" r="82" fill="url(#focus-hero-glow)"/>"##,
            r##"<rect x="56" y="24" width="86" height="86" rx="24" fill="{rear_fill}"/>"##,
            r##"<rect x="28" y="55" width="82" height="82" rx="23" fill="{shadow_fill}" fill-opacity="{shadow_opacity}"/>"##,
            r##"<rect x="28" y="50" width="82" height="82" rx="23" fill="{front_fill}" fill-opacity="{front_opacity}" stroke="#FFFFFF" stroke-opacity="{stroke_opacity}" stroke-width="1.8"/>"##,
            r##"</svg>"##
        ),
        primary_hex = primary_hex,
        glow_opacity = glow_opacity,
        rear_fill = rear_fill,
        shadow_fill = shadow_fill,
        shadow_opacity = shadow_opacity,
        front_fill = front_fill,
        front_opacity = front_opacity,
        stroke_opacity = stroke_opacity,
    )
}

/// 1:1 Electron Focus Dashboard sculpted Dual-Squircle HacBox Prism Power Hero Button
/// (`164 × 164pt` SVG radial glow + rear blue squircle + frosted-white front squircle +
/// centered Stop/Play glyph — 100% pure CPU under `CpuFirst::Only`).
#[allow(clippy::too_many_arguments)]
pub fn hero_connect_orb<M>(
    theme: &HacTheme,
    key: impl Into<String>,
    is_running: bool,
    is_transitioning: bool,
    size: f32,
    label: impl Into<String>,
    on_press: impl IntoPressHandler<M>,
) -> El {
    let t = &theme.tokens;
    let outer = size.max(56.0);
    let px_bucket: u32 = if outer <= 96.0 { 164 } else { 328 };
    let cache_key = (
        theme.appearance,
        theme.palette,
        is_running,
        is_transitioning,
        px_bucket,
    );

    let pixels = {
        let mut cache = FOCUS_ORB_CACHE
            .lock()
            .unwrap_or_else(std::sync::PoisonError::into_inner);
        if let Some(existing) = cache.get(&cache_key) {
            Some(existing.clone())
        } else {
            let svg = focus_orb_svg(theme, is_running, is_transitioning);
            let decoded = svg_rgba_with_options(svg.as_bytes(), &SvgRasterOptions::new(px_bucket))
                .ok()
                .map(|(w, h, rgba)| Pixels::from_rgba(w, h, rgba));
            if let Some(ref px) = decoded {
                if cache.len() >= MAX_FOCUS_ORB_CACHE {
                    cache.clear();
                }
                cache.insert(cache_key, px.clone());
            }
            decoded
        }
    };

    // Center the Play/Stop glyph inside the front frosted squircle (`x=28..110, y=50..132`).
    let icon_sz = (outer * 24.0 / 164.0).clamp(14.0, 28.0);
    let center_x = outer * (28.0 + 41.0) / 164.0;
    let center_y = outer * (50.0 + 41.0) / 164.0;
    let glyph = if is_transitioning {
        HacGlyph::Sync
    } else if is_running {
        HacGlyph::Stop
    } else {
        HacGlyph::Play
    };
    let icon_color = if is_running || is_transitioning {
        t.primary
    } else {
        t.text_muted
    };

    let key_str = key.into();
    let glyph_key = format!("{key_str}-glyph");
    let mut btn = el()
        .key(key_str)
        .role("button")
        .label(label.into())
        .size(outer, outer)
        .radius(outer * 0.5);

    if let Some(ref px) = pixels {
        btn = btn.pixels_fit(px, SurfaceFit::Fill);
    } else {
        btn = btn.fill(t.primary_soft);
    }

    btn = btn.child(
        el().key(glyph_key)
            .pin(
                Some((center_x - icon_sz * 0.5).round()),
                Some((center_y - icon_sz * 0.5).round()),
                None,
                None,
            )
            .size(icon_sz, icon_sz)
            .center()
            .child(hac_icon(glyph, icon_sz, icon_color, !is_transitioning))
            .a11y_hidden(),
    );

    if is_transitioning {
        btn.disabled(true)
    } else {
        btn.focusable(true)
            .cursor(Cursor::Pointer)
            .hover_brightness(if is_running { 1.04 } else { 0.96 })
            .on_press(on_press)
    }
}

/// Circular `34 × 34pt` icon button matching Electron `PrismTopIconButton` (for TitleBar actions,
/// back navigation, toolbar quick triggers).
pub fn prism_top_icon_button<M>(
    theme: &HacTheme,
    key: impl Into<String>,
    glyph: HacGlyph,
    label: impl Into<String>,
    active: bool,
    disabled: bool,
    on_press: impl IntoPressHandler<M>,
) -> El {
    let t = &theme.tokens;
    let label_str = label.into();
    let bg = if active { t.primary_soft } else { t.card };
    let fg = if active { t.primary } else { t.text_muted };

    let mut btn = el()
        .key(key.into())
        .role("button")
        .label(label_str.clone())
        .help(label_str)
        .a11y_selected(active)
        .size(34.0, 34.0)
        .radius(17.0)
        .fill(bg)
        .center()
        .child(hac_icon(glyph, 16.0, fg, active));
    if !active {
        btn = btn.border(1.0, t.card_border);
    }

    if disabled {
        btn = btn.disabled(true).opacity(0.45);
    } else {
        btn = btn
            .focusable(true)
            .cursor(Cursor::Pointer)
            .hover_fill(if active {
                t.primary.alpha(0.18)
            } else {
                t.hover
            })
            .press_fill(t.pressed)
            .on_press(on_press);
    }
    btn
}

/// Authentic Electron `PrismPillButton` with optional leading [`HacGlyph`], semantic variants
/// (`Primary`, `Secondary`, `Danger`, `Ghost`), and `Sm` / `Md` / `Lg` sizing.
#[allow(clippy::too_many_arguments)]
pub fn prism_pill_button<M>(
    theme: &HacTheme,
    key: impl Into<String>,
    label: impl Into<String>,
    glyph: Option<HacGlyph>,
    variant: PrismButtonVariant,
    size: PrismButtonSize,
    disabled: bool,
    on_press: impl IntoPressHandler<M>,
) -> El {
    let t = &theme.tokens;
    let label_str = label.into();

    let (bg, fg, border) = match variant {
        PrismButtonVariant::Primary => (t.primary, t.on_primary, None),
        PrismButtonVariant::Secondary => (t.card, t.text, Some(t.card_border)),
        PrismButtonVariant::Danger => (t.red_soft, t.red, None),
        PrismButtonVariant::Ghost => (t.block, t.text_muted, None),
    };

    let (h, px, font) = match size {
        PrismButtonSize::Sm => (34.0, 14.0, theme.ty.caption_medium),
        PrismButtonSize::Md => (38.0, 16.0, theme.ty.body_medium),
        PrismButtonSize::Lg => (44.0, 20.0, theme.ty.row_title_medium),
    };

    let mut btn = row()
        .key(key.into())
        .role("button")
        .label(label_str.clone())
        .h(h)
        .px(px)
        .gap(6.0)
        .center()
        .radius(t.radii.pill)
        .fill(bg);

    if let Some(b) = border {
        btn = btn.border(1.0, b);
    }
    if let Some(g) = glyph {
        btn = btn.child(hac_icon(
            g,
            15.0,
            fg,
            matches!(variant, PrismButtonVariant::Primary),
        ));
    }
    btn = btn.child(text(label_str).font(font).color(fg).single_line());

    if disabled {
        btn.disabled(true).opacity(0.45)
    } else {
        let mut interactive = btn.focusable(true).cursor(Cursor::Pointer);
        interactive = match variant {
            PrismButtonVariant::Primary => interactive.hover_brightness(0.92),
            _ => interactive.hover_fill(t.hover).press_fill(t.pressed),
        };
        interactive.on_press(on_press)
    }
}

/// Option descriptor for [`prism_segmented_control`] and [`prism_segmented_control_inset`].
#[derive(Clone, Copy, Debug)]
pub struct SegmentOption<'a> {
    pub label: &'a str,
    pub glyph: Option<HacGlyph>,
    pub tooltip: Option<&'a str>,
}

impl<'a> SegmentOption<'a> {
    pub const fn new(label: &'a str) -> Self {
        Self {
            label,
            glyph: None,
            tooltip: None,
        }
    }

    pub const fn with_glyph(label: &'a str, glyph: HacGlyph) -> Self {
        Self {
            label,
            glyph: Some(glyph),
            tooltip: None,
        }
    }

    pub const fn with_tooltip(mut self, tooltip: &'a str) -> Self {
        self.tooltip = Some(tooltip);
        self
    }
}

/// Authentic Electron/Apple spring-animated sliding-capsule `PrismSegmentedControl`:
/// `15pt` continuous-corner `--hb-block` track (`equal_columns(n)`) with a persistent keyed
/// elevated `--hb-card` sliding pill thumb (`Spring::new(0.26, 0.08)`, 100% pure CPU).
pub fn prism_segmented_control<S: 'static>(
    theme: &HacTheme,
    key: impl Into<String>,
    options: &[SegmentOption<'_>],
    selected: usize,
    full_width: bool,
    on_select: impl Fn(&mut S, usize) + Clone + 'static,
) -> El {
    build_prism_segmented_control(
        theme,
        key,
        options,
        selected,
        full_width,
        SegmentSurface::Standard,
        on_select,
    )
}

/// Variant of [`prism_segmented_control`] using `--hb-inset` as its track fill so it maintains
/// crisp surface contrast when placed inside a `--hb-block` Level-2 [`prism_inset_subcard`].
pub fn prism_segmented_control_inset<S: 'static>(
    theme: &HacTheme,
    key: impl Into<String>,
    options: &[SegmentOption<'_>],
    selected: usize,
    full_width: bool,
    on_select: impl Fn(&mut S, usize) + Clone + 'static,
) -> El {
    build_prism_segmented_control(
        theme,
        key,
        options,
        selected,
        full_width,
        SegmentSurface::Inset,
        on_select,
    )
}

/// Frosted pill-shaped glass segmented switcher matching Electron `PrismSegmentedControl`
/// `variant="glass"` (used over atmospheric backdrops such as `软件与内核更新`).
pub fn prism_segmented_control_glass<S: 'static>(
    theme: &HacTheme,
    key: impl Into<String>,
    options: &[SegmentOption<'_>],
    selected: usize,
    full_width: bool,
    on_select: impl Fn(&mut S, usize) + Clone + 'static,
) -> El {
    build_prism_segmented_control(
        theme,
        key,
        options,
        selected,
        full_width,
        SegmentSurface::Glass,
        on_select,
    )
}

/// Adaptive continuous rotating circular ring spinner matching Electron `QuietLatencySpan`
/// (latency probe / async loading indicator).
///
/// Renders via Rune's `DirectTurn::Shape` fast path (pure leaf `canvas(Shape)` with no fill,
/// border, shadow, icon, or `clip_rounded` ancestor) -> **0 offscreen layers, 0 `NeedsGpu`**.
/// Runs at `60fps` when `is_gpu` is `true` and `30fps` on CPU to minimize software redraw load.
pub fn prism_ring_spinner_paced(
    theme: &HacTheme,
    key: impl Into<String>,
    size: f32,
    is_gpu: bool,
) -> El {
    let side = size.max(10.0);
    let half = side * 0.5;
    let stroke_w = (side * 0.135).clamp(1.75, 2.5);
    let r = (half - stroke_w).max(2.0);
    let color = theme.tokens.primary;

    let track_path = Path::arc([half, half], r, 0.0, std::f32::consts::TAU - 0.001);
    let arc_path = Path::arc([half, half], r, -FRAC_PI_2, -FRAC_PI_2 + 2.1);
    let track = Shape::new().stroke_path(&track_path, stroke_w, LineCap::Round, color.alpha(0.20));
    let arc = Shape::new().stroke_path(&arc_path, stroke_w, LineCap::Round, color);
    let fps = if is_gpu { 60.0 } else { 30.0 };
    let spin = LoopSpec::rotation(0.85).fps(fps).essential(true);

    el().key(key.into())
        .role("progressbar")
        .label("Loading")
        .size(side, side)
        .child(
            canvas(track)
                .key("track")
                .size(side, side)
                .pin(Some(0.0), None, None, Some(0.0)),
        )
        .child(
            canvas(arc)
                .key("arc")
                .size(side, side)
                .pin(Some(0.0), None, None, Some(0.0))
                .looping(spin),
        )
}

/// Pure-CPU (`30fps`, `0 NeedsGpu`) continuous rotating circular ring spinner.
pub fn prism_ring_spinner(theme: &HacTheme, key: impl Into<String>, size: f32) -> El {
    prism_ring_spinner_paced(theme, key, size, false)
}

#[derive(Clone, Copy, PartialEq, Eq)]
enum SegmentSurface {
    Standard,
    Inset,
    Glass,
}

fn build_prism_segmented_control<S: 'static>(
    theme: &HacTheme,
    key: impl Into<String>,
    options: &[SegmentOption<'_>],
    selected: usize,
    full_width: bool,
    surface: SegmentSurface,
    on_select: impl Fn(&mut S, usize) + Clone + 'static,
) -> El {
    let t = &theme.tokens;
    let key_str = key.into();
    let n = options.len().max(1);
    let sel = selected.min(n - 1);
    let is_glass = surface == SegmentSurface::Glass;

    let thumb_radius = if is_glass { t.radii.pill } else { 12.0 };
    let (track_fill, track_border, thumb_fill, thumb_rim) = match (surface, theme.appearance) {
        (SegmentSurface::Standard, ResolvedAppearance::Light) => (
            Color::srgb(0x1C1C1E).alpha(0.065),
            None,
            Color::WHITE,
            Some((0.5, Color::srgb(0x0F172A).alpha(0.06))),
        ),
        (SegmentSurface::Standard, ResolvedAppearance::Dark) => (
            Color::WHITE.alpha(0.065),
            None,
            Color::srgb(0x36363A),
            Some((0.5, Color::WHITE.alpha(0.08))),
        ),
        (SegmentSurface::Standard, ResolvedAppearance::Oled) => (
            Color::WHITE.alpha(0.085),
            None,
            Color::srgb(0x2C2C30),
            Some((0.5, Color::WHITE.alpha(0.10))),
        ),
        (SegmentSurface::Inset, ResolvedAppearance::Light) => (
            Color::srgb(0x1C1C1E).alpha(0.085),
            None,
            Color::WHITE,
            Some((0.5, Color::srgb(0x0F172A).alpha(0.06))),
        ),
        (SegmentSurface::Inset, ResolvedAppearance::Dark) => (
            Color::WHITE.alpha(0.085),
            None,
            Color::srgb(0x36363A),
            Some((0.5, Color::WHITE.alpha(0.08))),
        ),
        (SegmentSurface::Inset, ResolvedAppearance::Oled) => (
            Color::WHITE.alpha(0.11),
            None,
            Color::srgb(0x2C2C30),
            Some((0.5, Color::WHITE.alpha(0.10))),
        ),
        (SegmentSurface::Glass, ResolvedAppearance::Light) => (
            Color::WHITE.alpha(0.56),
            Some((1.0, Color::WHITE.alpha(0.78))),
            Color::WHITE.alpha(0.94),
            None,
        ),
        (SegmentSurface::Glass, ResolvedAppearance::Dark | ResolvedAppearance::Oled) => (
            Color::WHITE.alpha(0.09),
            Some((1.0, Color::WHITE.alpha(0.15))),
            Color::WHITE.alpha(0.17),
            Some((0.5, Color::WHITE.alpha(0.16))),
        ),
    };

    let slide_spring = Spring::new(0.28, 0.08);
    let mut thumb = el()
        .key(format!("{key_str}-thumb"))
        .grid_cell(sel)
        .w_full()
        .h(32.0)
        .radius(thumb_radius)
        .continuous_corners()
        .fill(thumb_fill)
        .motion(slide_spring)
        .frame_motion(slide_spring)
        .a11y_hidden();

    if let Some((bw, bc)) = thumb_rim {
        thumb = thumb.border(bw, bc);
    }

    let mut track = row()
        .key(key_str.clone())
        .role("radiogroup")
        .equal_columns(n)
        .padding(if is_glass { 4.0 } else { 3.0 })
        .radius(if is_glass { t.radii.pill } else { 15.0 })
        .continuous_corners()
        .fill(track_fill)
        .child(thumb);

    if let Some((bw, bc)) = track_border {
        track = track.border(bw, bc);
    }

    if full_width {
        track = track.w_full();
    }

    for (idx, opt) in options.iter().enumerate() {
        let active = idx == sel;
        let cb = on_select.clone();
        let fg = if active { t.primary } else { t.text_muted };

        let mut seg = row()
            .key(format!("{key_str}-{idx}"))
            .grid_cell(idx)
            .role("radio")
            .label(opt.label.to_owned())
            .a11y_selected(active)
            .focusable(true)
            .cursor(Cursor::Pointer)
            .w_full()
            .h(32.0)
            .px(12.0)
            .gap(6.0)
            .center()
            .radius(thumb_radius)
            .continuous_corners()
            .fill(Color::TRANSPARENT)
            .on_press(move |s: &mut S| cb(s, idx));

        if let Some(tip) = opt.tooltip.filter(|s| !s.trim().is_empty()) {
            seg = seg.help(tip.to_owned());
        }

        if !active {
            seg = seg.hover_fill(if is_glass {
                Color::WHITE.alpha(if theme.is_dark() { 0.06 } else { 0.35 })
            } else {
                t.hover
            });
        }

        if let Some(g) = opt.glyph {
            seg = seg.child(hac_icon(g, 14.0, fg, active));
        }
        seg = seg.child(
            text(opt.label.to_owned())
                .font(if active {
                    theme.ty.caption_medium
                } else {
                    theme.ty.caption
                })
                .color(fg)
                .truncate(),
        );
        track = track.child(seg);
    }

    track
}

/// Clean Tools Hub card with tinted icon well, title/subtitle, optional right value pill,
/// and `HacGlyph::ChevronRight` indicator.
#[allow(clippy::too_many_arguments)]
pub fn tool_hub_card<M>(
    theme: &HacTheme,
    key: impl Into<String>,
    glyph: HacGlyph,
    title: impl Into<String>,
    subtitle: Option<&str>,
    value_badge: Option<&str>,
    selected: bool,
    on_press: impl IntoPressHandler<M>,
) -> El {
    let t = &theme.tokens;
    let title_str = title.into();

    let icon_well = el()
        .size(38.0, 38.0)
        .radius(12.0)
        .continuous_corners()
        .fill(if selected { t.primary_soft } else { t.block })
        .center()
        .child(hac_icon(
            glyph,
            19.0,
            if selected { t.primary } else { t.text_muted },
            selected,
        ))
        .a11y_hidden();

    let mut copy = col().grow(1.0).shrink().min_w(0.0).gap(2.0).child(
        text(title_str.clone())
            .font(if selected {
                theme.ty.row_title_medium
            } else {
                theme.ty.row_title
            })
            .color(if selected { t.primary } else { t.text })
            .truncate(),
    );
    if let Some(sub) = subtitle.filter(|s| !s.trim().is_empty()) {
        copy = copy.child(
            text(sub.to_owned())
                .font(theme.ty.caption)
                .color(t.text_muted)
                .truncate(),
        );
    }

    let mut tail = row().center_y().gap(8.0);
    if let Some(val) = value_badge.filter(|s| !s.trim().is_empty()) {
        tail = tail.child(tiny_tag_pill(theme, val, selected.then_some(t.primary)));
    }
    tail = tail.child(hac_icon(
        HacGlyph::ChevronRight,
        15.0,
        if selected { t.primary } else { t.text_faint },
        false,
    ));

    let mut card = row()
        .key(key.into())
        .role("button")
        .label(title_str)
        .a11y_selected(selected)
        .focusable(true)
        .cursor(Cursor::Pointer)
        .w_full()
        .padding(14.0)
        .gap(12.0)
        .center_y()
        .radius(t.radii.card)
        .continuous_corners()
        .fill(if selected { t.primary_soft } else { t.card })
        .hover_fill(if selected { t.primary_soft } else { t.hover })
        .on_press(on_press)
        .child(icon_well)
        .child(copy)
        .child(tail);
    if !selected {
        card = card.border(1.0, t.card_border);
    }
    card
}

/// 1:1 Electron/Android `ProfileTrafficBar`: solid quota ratio bar OR Silk-Aurora horizontal
/// linear gradient ribbon for unlimited subscription plans (`CpuFirst::Only` safe).
pub fn profile_traffic_bar(theme: &HacTheme, has_quota: bool, ratio: f32, active: bool) -> El {
    let t = &theme.tokens;
    if has_quota {
        return progress_bar(theme, ratio, active);
    }

    let base = if active {
        t.primary
    } else {
        Color::srgb(0x8E929E)
    };
    let stops = if active {
        [
            (0.0, base.alpha(0.14)),
            (0.28, base.alpha(0.52)),
            (0.50, base.alpha(0.85)),
            (0.72, base.alpha(0.52)),
            (1.0, base.alpha(0.14)),
        ]
    } else {
        [
            (0.0, base.alpha(0.25)),
            (0.28, base.alpha(0.58)),
            (0.50, base.alpha(0.82)),
            (0.72, base.alpha(0.58)),
            (1.0, base.alpha(0.25)),
        ]
    };

    el().w_full()
        .h(7.0)
        .radius(t.radii.pill)
        .fill(t.inset)
        .child(
            el().w_full()
                .h_full()
                .radius(t.radii.pill)
                .linear_gradient(FRAC_PI_2, stops),
        )
        .a11y_hidden()
}

/// 1:1 Electron/Android `ThemeModePreviewTile` (Light / Dark / Split-System preview tile).
#[allow(clippy::too_many_arguments)]
pub fn theme_mode_preview_tile<M>(
    theme: &HacTheme,
    key: impl Into<String>,
    mode: ThemeAppearance,
    label: impl Into<String>,
    pure_black: bool,
    selected: bool,
    on_press: impl IntoPressHandler<M>,
) -> El {
    let t = &theme.tokens;
    let label_str = label.into();

    let half = |dark: bool| {
        let bg = if !dark {
            Color::srgb(0xE5E7EE)
        } else if pure_black {
            Color::BLACK
        } else {
            Color::srgb(0x0A0A0B)
        };
        let card = if !dark {
            Color::WHITE
        } else if pure_black {
            Color::srgb(0x1A1A1A)
        } else {
            Color::srgb(0x1C1C1E)
        };

        col()
            .grow(1.0)
            .h_full()
            .padding(8.0)
            .justify_between()
            .fill(bg)
            .child(
                col()
                    .w_full()
                    .gap(5.0)
                    .child(
                        row()
                            .w_full()
                            .h(14.0)
                            .px(5.0)
                            .radius(5.0)
                            .fill(card)
                            .center_y()
                            .justify_end()
                            .child(el().size(7.0, 7.0).radius(3.5).fill(t.primary)),
                    )
                    .child(el().w_frac(0.75).h(9.0).radius(4.0).fill(card)),
            )
            .child(
                row()
                    .w_full()
                    .h(10.0)
                    .padding(2.0)
                    .radius(5.0)
                    .fill(card)
                    .center_y()
                    .child(
                        el().w_frac(0.36)
                            .h_full()
                            .radius(3.0)
                            .fill(t.primary.alpha(0.30)),
                    ),
            )
    };

    let preview = match mode {
        ThemeAppearance::Light => row().w_full().h(68.0).child(half(false)),
        ThemeAppearance::Dark | ThemeAppearance::Oled => row().w_full().h(68.0).child(half(true)),
        ThemeAppearance::System => row().w_full().h(68.0).child(half(false)).child(half(true)),
    };

    col()
        .key(key.into())
        .role("radio")
        .label(label_str.clone())
        .a11y_selected(selected)
        .focusable(true)
        .cursor(Cursor::Pointer)
        .grow(1.0)
        .shrink()
        .min_w(88.0)
        .gap(7.0)
        .items_center()
        .on_press(on_press)
        .child(
            preview
                .radius(16.0)
                .continuous_corners()
                .clip_rounded(16.0)
                .border(
                    if selected { 2.2 } else { 1.0 },
                    if selected { t.primary } else { t.card_border },
                )
                .a11y_hidden(),
        )
        .child(
            text(label_str)
                .font(if selected {
                    theme.ty.caption_medium
                } else {
                    theme.ty.caption
                })
                .color(if selected { t.primary } else { t.text_muted })
                .single_line(),
        )
}

/// 1:1 Electron/Android `FlClashColorSwatch` (`44 × 44pt` selection ring + `32 × 32pt` dot +
/// crisp white `HacGlyph::Check` SVG icon when selected).
pub fn color_swatch_button<M>(
    theme: &HacTheme,
    key: impl Into<String>,
    palette: PaletteId,
    selected: bool,
    on_press: impl IntoPressHandler<M>,
) -> El {
    let spec = palette.spec();
    let dot_color = spec.primary(theme.is_dark());
    let check_ink = spec.on_primary(theme.is_dark());

    let mut dot = el().size(32.0, 32.0).radius(16.0).fill(dot_color).center();
    if selected {
        dot = dot.child(hac_icon(HacGlyph::Check, 15.0, check_ink, false));
    }

    el().key(key.into())
        .role("radio")
        .label(spec.name.to_owned())
        .a11y_selected(selected)
        .focusable(true)
        .cursor(Cursor::Pointer)
        .size(44.0, 44.0)
        .radius(22.0)
        .border(
            2.4,
            if selected {
                dot_color
            } else {
                Color::TRANSPARENT
            },
        )
        .hover_fill(dot_color.alpha(0.10))
        .center()
        .on_press(on_press)
        .child(dot)
}

/// Settings toggle row pairing title + optional subtitle with a `rune_kit::Switch`.
pub fn setting_toggle_row<S: 'static>(
    theme: &HacTheme,
    key: impl Into<String>,
    title: impl Into<String>,
    subtitle: Option<&str>,
    checked: bool,
    disabled: bool,
    on_toggle: impl Fn(&mut S) + 'static,
) -> El {
    let key = key.into();
    let title = title.into();
    let t = &theme.tokens;

    let mut copy = col().grow(1.0).shrink().min_w(0.0).gap(2.0).child(
        text(title.clone())
            .font(theme.ty.row_title)
            .color(if disabled { t.text_faint } else { t.text })
            .single_line(),
    );
    if let Some(sub) = subtitle.filter(|s| !s.trim().is_empty()) {
        copy = copy.child(
            text(sub.to_owned())
                .font(theme.ty.caption)
                .color(t.text_muted)
                .wrap()
                .w_full(),
        );
    }

    let mut switch = Switch::new(checked)
        .key(key.clone())
        .label(title)
        .hide_label()
        .track_on_color(t.primary)
        .control_size(ControlSize::Regular);
    if disabled {
        switch = switch.disabled(true);
    } else {
        switch = switch.on_toggle(on_toggle);
    }

    row()
        .key(format!("{key}-row"))
        .w_full()
        .min_h(52.0)
        .px(16.0)
        .py(10.0)
        .gap(12.0)
        .center_y()
        .justify_between()
        .child(copy)
        .child(switch.build(&theme.kit))
}

/// Settings dropdown row pairing title + optional subtitle with a `rune_kit::Select`.
#[allow(clippy::too_many_arguments)]
pub fn setting_select_row<S: 'static>(
    theme: &HacTheme,
    key: impl Into<String>,
    title: impl Into<String>,
    subtitle: Option<&str>,
    options: &[SelectOption],
    current: Option<&str>,
    open_state: &SelectState,
    access: impl for<'a> Fn(&'a mut S) -> &'a mut SelectState + 'static,
    on_choose: impl Fn(&mut S, &str, &mut Tx) + Clone + 'static,
    layer: &mut Vec<El>,
) -> El {
    let key = key.into();
    let title = title.into();
    let t = &theme.tokens;

    let mut copy = col().grow(1.0).shrink().min_w(0.0).gap(2.0).child(
        text(title.clone())
            .font(theme.ty.row_title)
            .color(t.text)
            .single_line(),
    );
    if let Some(sub) = subtitle.filter(|s| !s.trim().is_empty()) {
        copy = copy.child(
            text(sub.to_owned())
                .font(theme.ty.caption)
                .color(t.text_muted)
                .wrap()
                .w_full(),
        );
    }

    let select = Select::options(key.clone(), options.iter().cloned())
        .appearance(SelectAppearance::Field)
        .control_size(ControlSize::Regular)
        .width(196.0)
        .label(title)
        .current(current)
        .open_state(open_state, access)
        .on_choose(on_choose)
        .build(&theme.kit, layer);

    row()
        .key(format!("{key}-row"))
        .w_full()
        .min_h(52.0)
        .px(16.0)
        .py(10.0)
        .gap(12.0)
        .center_y()
        .justify_between()
        .child(copy)
        .child(select)
}

/// Responsive toolbar row splitting left filters/tabs from right primary actions.
pub fn action_bar(theme: &HacTheme, left: Vec<El>, right: Vec<El>) -> El {
    let _ = theme;
    let mut bar = row().w_full().center_y().flex_wrap().gap(8.0);
    if !left.is_empty() {
        bar = bar.child(row().center_y().flex_wrap().gap(8.0).children(left));
    }
    bar = bar.child(spacer());
    if !right.is_empty() {
        bar = bar.child(row().center_y().flex_wrap().gap(8.0).children(right));
    }
    bar
}

/// Centered empty-state panel with title, helper hint, and optional primary action.
pub fn empty_state(
    theme: &HacTheme,
    title: impl Into<String>,
    hint: impl Into<String>,
    action: Option<El>,
) -> El {
    let t = &theme.tokens;
    let mut body = col()
        .w_full()
        .py(40.0)
        .px(24.0)
        .center()
        .gap(8.0)
        .radius(t.radii.card_lg)
        .continuous_corners()
        .fill(t.card)
        .border(1.0, t.card_border)
        .child(
            text(title.into())
                .font(theme.ty.row_title_medium)
                .color(t.text),
        )
        .child(text(hint.into()).font(theme.ty.caption).color(t.text_muted));
    if let Some(btn) = action {
        body = body.child(el().mt(6.0).child(btn));
    }
    body
}

/// Modal confirmation dialog backed by `rune_kit::Dialog::alert` (appends into `layer`).
#[allow(clippy::too_many_arguments)]
pub fn confirm_dialog_shell<S: 'static>(
    theme: &HacTheme,
    key: impl Into<String>,
    title: impl Into<String>,
    description: impl Into<String>,
    confirm_label: impl Into<String>,
    cancel_label: impl Into<String>,
    destructive: bool,
    open: bool,
    body: Option<El>,
    on_confirm: impl Fn(&mut S) + 'static,
    on_cancel: impl Fn(&mut S) + Clone + 'static,
    layer: &mut Vec<El>,
) {
    let key = key.into();
    let cancel_btn = Button::new(cancel_label)
        .variant(ButtonVariant::Ghost)
        .control_size(ControlSize::Large)
        .on_press(on_cancel.clone())
        .build(&theme.kit)
        .key(format!("{key}-cancel"));

    let confirm_btn = if destructive {
        Button::new(confirm_label)
            .variant(ButtonVariant::Danger)
            .control_size(ControlSize::Large)
            .on_press(on_confirm)
            .build(&theme.kit)
            .key(format!("{key}-confirm"))
    } else {
        let skin = ButtonSkin::for_variant(&theme.kit, ButtonVariant::Contrast)
            .fill(theme.tokens.primary)
            .ink(theme.tokens.on_primary)
            .icon(theme.tokens.on_primary);
        Button::new(confirm_label)
            .control_size(ControlSize::Large)
            .skin(skin)
            .on_press(on_confirm)
            .build(&theme.kit)
            .key(format!("{key}-confirm"))
    };

    let footer = row()
        .w_full()
        .justify_end()
        .gap(8.0)
        .child(cancel_btn)
        .child(confirm_btn);

    let mut dialog = Dialog::alert(key, title)
        .open(open)
        .width(400.0)
        .fit()
        .body_padded(true)
        .description(description)
        .on_close(on_cancel)
        .footer(footer);

    if let Some(content) = body {
        dialog = dialog.child(content);
    }

    dialog.build(&theme.kit, layer);
}

/// Floating toast notification banner backed by `rune_kit::Toast`.
pub fn toast_banner<S: 'static>(
    theme: &HacTheme,
    key: impl Into<String>,
    message: impl Into<String>,
    tone: ToastTone,
    on_dismiss: impl Fn(&mut S) + 'static,
) -> El {
    let mut toast = Toast::new(key, message)
        .lead(status_dot(tone.dot_color(theme), 8.0))
        .wrap_title(true)
        .on_close(on_dismiss);
    if matches!(tone, ToastTone::Error) {
        toast = toast.role("alert");
    }
    toast.build(&theme.kit)
}

/// Legacy sidebar navigation row supporting expanded and icon-rail collapsed modes, active accent
/// pill, and optional right-aligned count/status badge.
///
/// New Phase UI-2 screens should prefer [`crate::chrome::prism_sidebar`] which uses vector
/// [`HacGlyph`] icons.
#[allow(clippy::too_many_arguments)]
pub fn sidebar_nav_item<M>(
    theme: &HacTheme,
    key: impl Into<String>,
    glyph_label: &str,
    label: impl Into<String>,
    badge: Option<&str>,
    selected: bool,
    collapsed: bool,
    on_press: impl IntoPressHandler<M>,
) -> El {
    let t = &theme.tokens;
    let label_str = label.into();
    let fg = if selected { t.primary } else { t.text_muted };
    let fill = if selected {
        t.primary_soft
    } else {
        Color::TRANSPARENT
    };

    let glyph = el()
        .size(22.0, 22.0)
        .radius(6.0)
        .center()
        .fill(if selected {
            t.primary.alpha(0.16)
        } else {
            t.sidebar_well
        })
        .child(
            text(glyph_label.to_owned())
                .font(theme.ty.micro)
                .color(fg)
                .single_line(),
        )
        .a11y_hidden();

    let mut item = row()
        .key(key.into())
        .role("tab")
        .label(label_str.clone())
        .a11y_selected(selected)
        .focusable(true)
        .cursor(Cursor::Pointer)
        .w_full()
        .h(40.0)
        .px(if collapsed { 6.0 } else { 12.0 })
        .gap(12.0)
        .center_y()
        .radius(14.0)
        .continuous_corners()
        .fill(fill)
        .hover_fill(if selected { t.primary_soft } else { t.hover })
        .on_press(on_press);

    if collapsed {
        item = item.justify_center().child(glyph);
    } else {
        item = item.child(glyph).child(
            text(label_str)
                .font(if selected {
                    theme.ty.nav_active
                } else {
                    theme.ty.nav
                })
                .color(if selected { t.primary } else { t.text_muted })
                .single_line()
                .grow(1.0)
                .shrink(),
        );
        if let Some(badge_text) = badge.filter(|b| !b.is_empty()) {
            item = item.child(
                el().px(6.0)
                    .py(2.0)
                    .radius(t.radii.pill)
                    .fill(if selected { t.primary } else { t.block })
                    .child(
                        text(badge_text.to_owned())
                            .font(theme.ty.badge)
                            .color(if selected { t.on_primary } else { t.text_muted })
                            .single_line(),
                    ),
            );
        }
    }
    item
}

/// Interactive latency badge (color-coded by latency threshold; supports click-to-retest).
pub fn latency_pill<M>(
    theme: &HacTheme,
    key: impl Into<String>,
    latency_ms: i64,
    testing: bool,
    timeout_label: &str,
    on_press: Option<impl IntoPressHandler<M>>,
) -> El {
    let t = &theme.tokens;
    let key_str = key.into();
    let (bg, content) = if testing {
        (
            t.block,
            prism_ring_spinner(theme, format!("{key_str}-spin"), 13.0),
        )
    } else {
        let (fg, bg) = latency_colors(t, latency_ms);
        let label = format_latency_ms(latency_ms, timeout_label);
        (
            bg,
            text(label).font(theme.ty.mono_sm).color(fg).single_line(),
        )
    };

    let mut pill = row()
        .key(key_str)
        .px(8.0)
        .py(3.0)
        .radius(9.0)
        .center_y()
        .fill(bg)
        .child(content);

    if let Some(handler) = on_press {
        pill = pill
            .role("button")
            .focusable(true)
            .cursor(Cursor::Pointer)
            .hover_fill(bg.alpha((bg.a + 0.08).min(1.0)))
            .on_press(handler);
    }
    pill
}

/// Non-interactive latency badge for read-only rows.
pub fn latency_pill_static(theme: &HacTheme, latency_ms: i64, timeout_label: &str) -> El {
    let t = &theme.tokens;
    let (fg, bg) = latency_colors(t, latency_ms);
    let label = format_latency_ms(latency_ms, timeout_label);
    row()
        .px(8.0)
        .py(3.0)
        .radius(9.0)
        .center_y()
        .fill(bg)
        .child(text(label).font(theme.ty.mono_sm).color(fg).single_line())
}

/// Compact proxy protocol tag (`VLESS`, `HY2`, `SS`, `WG`, etc.).
pub fn protocol_tag(theme: &HacTheme, protocol: &str) -> El {
    let t = &theme.tokens;
    row()
        .px(7.0)
        .py(3.0)
        .radius(t.radii.badge)
        .center_y()
        .fill(t.block)
        .child(
            text(protocol_short_tag(protocol))
                .font(theme.ty.badge)
                .color(t.text_muted)
                .single_line(),
        )
}

/// Crisp vector-flag country/region badge (`HK`, `JP`, `US`, `SG`, …) embedding a real
/// multi-color SVG [`country_flag_svg`] (never monochrome flag emojis or crude 2-stripe blocks).
pub fn flag_badge(theme: &HacTheme, country_code: &str) -> El {
    let t = &theme.tokens;
    let code_text = format_country_code(country_code);
    let flag = country_flag_svg(theme, country_code, 18.0, 12.0);

    row()
        .px(7.0)
        .py(3.0)
        .gap(6.0)
        .radius(t.radii.badge)
        .center_y()
        .fill(t.block)
        .child(flag)
        .child(
            text(code_text)
                .font(theme.ty.mono_sm)
                .color(t.text)
                .single_line(),
        )
}

/// Accent or neutral pill button helper using HacBox's primary accent skin.
pub fn pill_button<M>(
    theme: &HacTheme,
    key: impl Into<String>,
    label: impl Into<String>,
    primary: bool,
    disabled: bool,
    on_press: impl IntoPressHandler<M>,
) -> El {
    let mut btn = Button::new(label)
        .control_size(ControlSize::Large)
        .disabled(disabled)
        .on_press(on_press);
    if primary {
        let skin = ButtonSkin::for_variant(&theme.kit, ButtonVariant::Contrast)
            .fill(theme.tokens.primary)
            .ink(theme.tokens.on_primary)
            .icon(theme.tokens.on_primary);
        btn = btn.skin(skin);
    } else {
        btn = btn.variant(ButtonVariant::Neutral);
    }
    btn.build(&theme.kit).key(key.into())
}

/// Simple ratio progress bar (`ratio` clamped to `0.0..=1.0`; switches to danger red above 90%).
pub fn progress_bar(theme: &HacTheme, ratio: f32, active: bool) -> El {
    let t = &theme.tokens;
    let clamped = if ratio.is_finite() {
        ratio.clamp(0.0, 1.0)
    } else {
        0.0
    };
    let fill_color = if !active {
        t.text_muted
    } else if clamped > 0.9 {
        t.red
    } else {
        t.primary
    };
    let bar_frac = if clamped > 0.0 {
        clamped.max(0.03)
    } else {
        0.0
    };

    row()
        .w_full()
        .h(7.0)
        .radius(t.radii.pill)
        .fill(t.inset)
        .child(
            el().h_full()
                .flex_basis_frac(bar_frac)
                .radius(t.radii.pill)
                .fill(fill_color),
        )
}
