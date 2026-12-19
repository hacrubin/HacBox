//! Reusable HacBox Prism UI components built on `rune` and `rune-kit`.
//!
//! Every widget reads its colors, typography, and radii from [`HacTheme`] so all screens
//! automatically stay synchronized across Light / Carbon Dark / OLED and all 8 accent palettes.

use rune::tok::type_;
use rune::{Color, Cursor, El, IntoPressHandler, Tx, col, el, row, spacer, text};
use rune_kit::{
    Badge, BadgeVariant, Button, ButtonSkin, ButtonVariant, ControlSize, Dialog, Select,
    SelectAppearance, SelectOption, SelectState, Switch, Toast,
};

use crate::format::{
    format_country_code, format_latency_ms, latency_colors, normalize_country_code,
    protocol_short_tag,
};
use crate::theme::HacTheme;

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
            .font(type_::TITLE)
            .color(t.text)
            .single_line(),
    );
    if let Some(sub) = subtitle.filter(|s| !s.trim().is_empty()) {
        left = left.child(
            text(sub.to_owned())
                .font(theme.kit.ty.small)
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

/// Clean borderless-feel Prism surface card with hairline border and rounded corners.
pub fn prism_card(theme: &HacTheme, children: Vec<El>) -> El {
    prism_card_padded(theme, 16.0, children)
}

/// Prism surface card with configurable inner padding.
pub fn prism_card_padded(theme: &HacTheme, padding: f32, children: Vec<El>) -> El {
    let t = &theme.tokens;
    col()
        .w_full()
        .padding(padding)
        .gap(12.0)
        .radius(t.radii.card)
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
    let fill = if selected { t.primary_soft } else { t.card };
    let border = if selected {
        t.primary_border
    } else {
        t.card_border
    };
    col()
        .key(key.into())
        .role("button")
        .focusable(true)
        .cursor(Cursor::Pointer)
        .w_full()
        .padding(14.0)
        .gap(10.0)
        .radius(t.radii.card)
        .fill(fill)
        .border(if selected { 1.4 } else { 1.0 }, border)
        .hover_fill(if selected { t.primary_soft } else { t.hover })
        .on_press(on_press)
        .children(children)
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
        .padding(14.0)
        .gap(4.0)
        .radius(t.radii.panel)
        .fill(t.card)
        .border(1.0, t.card_border)
        .child(
            text(label.into())
                .font(theme.kit.ty.small_medium)
                .color(t.text_muted)
                .single_line(),
        )
        .child(
            text(value.into())
                .font(type_::TITLE)
                .color(accent.unwrap_or(t.text))
                .single_line(),
        );
    if let Some(sub) = sublabel.filter(|s| !s.trim().is_empty()) {
        tile = tile.child(
            text(sub.to_owned())
                .font(theme.kit.ty.small)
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
                .font(theme.kit.ty.ui_medium)
                .color(theme.tokens.text_muted)
                .single_line(),
        );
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
            .font(theme.kit.ty.ui)
            .color(if disabled { t.text_faint } else { t.text })
            .single_line(),
    );
    if let Some(sub) = subtitle.filter(|s| !s.trim().is_empty()) {
        copy = copy.child(
            text(sub.to_owned())
                .font(theme.kit.ty.small)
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
        .min_h(44.0)
        .px(12.0)
        .py(8.0)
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
            .font(theme.kit.ty.ui)
            .color(t.text)
            .single_line(),
    );
    if let Some(sub) = subtitle.filter(|s| !s.trim().is_empty()) {
        copy = copy.child(
            text(sub.to_owned())
                .font(theme.kit.ty.small)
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
        .min_h(44.0)
        .px(12.0)
        .py(8.0)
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
        .py(36.0)
        .px(24.0)
        .center()
        .gap(8.0)
        .radius(t.radii.card)
        .fill(t.card)
        .border(1.0, t.card_border)
        .child(
            text(title.into())
                .font(theme.kit.ty.body_medium)
                .color(t.text),
        )
        .child(
            text(hint.into())
                .font(theme.kit.ty.small)
                .color(t.text_muted),
        );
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

/// Sidebar navigation row supporting expanded and icon-rail collapsed modes, active accent pill,
/// and optional right-aligned count/status badge.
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
                .font(theme.kit.ty.small_medium)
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
        .h(36.0)
        .px(if collapsed { 6.0 } else { 10.0 })
        .gap(10.0)
        .center_y()
        .radius(t.radii.control)
        .fill(fill)
        .hover_fill(if selected { t.primary_soft } else { t.hover })
        .on_press(on_press);

    if collapsed {
        item = item.justify_center().child(glyph);
    } else {
        item = item.child(glyph).child(
            text(label_str)
                .font(if selected {
                    theme.kit.ty.ui_medium
                } else {
                    theme.kit.ty.ui
                })
                .color(if selected { t.primary } else { t.text })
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
                            .font(theme.kit.ty.small_medium)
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
    let (label, fg, bg) = if testing {
        ("…".to_owned(), t.text_muted, t.block)
    } else {
        let (fg, bg) = latency_colors(t, latency_ms);
        (format_latency_ms(latency_ms, timeout_label), fg, bg)
    };

    let mut pill = row()
        .key(key.into())
        .px(8.0)
        .py(3.0)
        .radius(t.radii.badge)
        .center_y()
        .fill(bg)
        .child(text(label).font(theme.kit.ty.mono).color(fg).single_line());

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
        .radius(t.radii.badge)
        .center_y()
        .fill(bg)
        .child(text(label).font(theme.kit.ty.mono).color(fg).single_line())
}

/// Compact proxy protocol tag (`VLESS`, `HY2`, `SS`, `WG`, etc.).
pub fn protocol_tag(theme: &HacTheme, protocol: &str) -> El {
    let t = &theme.tokens;
    row()
        .px(7.0)
        .py(2.5)
        .radius(t.radii.badge)
        .center_y()
        .fill(t.block)
        .child(
            text(protocol_short_tag(protocol))
                .font(theme.kit.ty.small_medium)
                .color(t.text_muted)
                .single_line(),
        )
}

/// Returns authentic primary/secondary flag accent bands `[top, bottom]` for common regions so
/// [`flag_badge`] renders crisply across Windows & Linux without relying on monochrome flag emojis.
fn region_flag_stripes(code: [char; 2]) -> [u32; 2] {
    match code {
        ['C', 'N'] => [0xDE2910, 0xFFDE00],
        ['H', 'K'] => [0xDE2910, 0xFFFFFF],
        ['T', 'W'] => [0x000095, 0xFE0000],
        ['J', 'P'] => [0xFFFFFF, 0xBC002D],
        ['K', 'R'] => [0x0047A0, 0xCD2E3A],
        ['S', 'G'] => [0xEF3340, 0xFFFFFF],
        ['U', 'S'] => [0x3C3B6E, 0xB22234],
        ['G', 'B'] => [0x012169, 0xC8102E],
        ['D', 'E'] => [0xDD0000, 0xFFCE00],
        ['F', 'R'] => [0x002395, 0xED2939],
        ['N', 'L'] => [0xAE1C28, 0x21468B],
        ['C', 'A'] => [0xFF0000, 0xFFFFFF],
        ['A', 'U'] => [0x00008B, 0xFF0000],
        ['R', 'U'] => [0x0039A6, 0xD52B1E],
        ['I', 'N'] => [0xFF9933, 0x138808],
        ['T', 'R'] => [0xE30A17, 0xFFFFFF],
        ['B', 'R'] => [0x009C3B, 0xFFDF00],
        ['C', 'H'] => [0xFF0000, 0xFFFFFF],
        ['S', 'E'] => [0x006AA7, 0xFECC00],
        ['P', 'L'] => [0xFFFFFF, 0xDC143C],
        ['I', 'T'] => [0x009246, 0xCE2B37],
        ['E', 'S'] => [0xAA151B, 0xF1BF00],
        ['V', 'N'] => [0xDA251D, 0xFFFF00],
        ['T', 'H'] => [0x2D2A4A, 0xA51931],
        ['M', 'Y'] => [0x010066, 0xCC0001],
        ['P', 'H'] => [0x0038A8, 0xCE1126],
        ['I', 'D'] => [0xCE1126, 0xFFFFFF],
        ['A', 'E'] => [0x00732F, 0xFF0000],
        ['Z', 'A'] => [0x007749, 0xFFB81C],
        _ => [0x636366, 0x8E8E93],
    }
}

/// Crisp vector-accented country/region badge (`HK`, `JP`, `US`, `SG`, …) that never degrades
/// into monochrome two-letter emoji glyphs on Windows.
pub fn flag_badge(theme: &HacTheme, country_code: &str) -> El {
    let t = &theme.tokens;
    let code_text = format_country_code(country_code);
    let stripes = normalize_country_code(country_code)
        .map(region_flag_stripes)
        .unwrap_or([0x636366, 0x8E8E93]);

    let swatch = col()
        .size(12.0, 9.0)
        .radius(2.0)
        .border(0.5, t.card_border)
        .child(el().w_full().h(4.5).fill(Color::srgb(stripes[0])))
        .child(el().w_full().h(4.5).fill(Color::srgb(stripes[1])))
        .a11y_hidden();

    row()
        .px(7.0)
        .py(3.0)
        .gap(5.0)
        .radius(t.radii.badge)
        .center_y()
        .fill(t.block)
        .child(swatch)
        .child(
            text(code_text)
                .font(theme.kit.ty.mono)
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
