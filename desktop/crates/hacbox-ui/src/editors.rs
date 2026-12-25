//! Form, editor, search pill, toolbar, modal sheet, alert, and tabular primitives built on
//! `rune` and `rune-kit` for HacBox Desktop's screens and modal editors.

use std::rc::Rc;

use rune::{
    Color, Cursor, El, HelpLook, IntoPressHandler, Key, KeyEvent, OverscrollBehavior, ScrollFade,
    ScrollSpec, Side, TextEdit, Tx, col, el, row, spacer, text,
};
use rune_kit::{
    Collapsible, ControlSize, Dialog, Placement, SegmentedControl, TextArea, TextInput, popover,
    scrim,
};

use crate::flags::flag_text_inline;
use crate::icons::{HacGlyph, hac_icon};
use crate::theme::HacTheme;
use crate::widgets::hairline_divider;

/// Semantic tone for [`inline_alert_banner`].
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq, Hash)]
pub enum AlertTone {
    #[default]
    Info,
    Warning,
    Danger,
    Success,
}

/// Configuration for [`labeled_text_input`] and [`labeled_password_input`].
pub struct TextFieldSpec<'a> {
    pub key: &'a str,
    pub label: &'a str,
    pub placeholder: &'a str,
    pub hint: Option<&'a str>,
    pub error: Option<&'a str>,
    pub mono: bool,
    pub disabled: bool,
    pub clear_button: bool,
    /// Use `--hb-card` fill + hairline `--hb-divider` resting border when mounted inside a
    /// `--hb-block` container (`false` = default `--hb-block` filled surface inside cards/modals).
    pub surface_card: bool,
}

impl<'a> TextFieldSpec<'a> {
    pub fn new(key: &'a str, label: &'a str) -> Self {
        Self {
            key,
            label,
            placeholder: "",
            hint: None,
            error: None,
            mono: false,
            disabled: false,
            clear_button: false,
            surface_card: false,
        }
    }

    pub fn placeholder(mut self, p: &'a str) -> Self {
        self.placeholder = p;
        self
    }

    pub fn hint(mut self, h: &'a str) -> Self {
        self.hint = Some(h);
        self
    }

    pub fn error(mut self, e: Option<&'a str>) -> Self {
        self.error = e;
        self
    }

    pub fn mono(mut self) -> Self {
        self.mono = true;
        self
    }

    pub fn disabled(mut self, disabled: bool) -> Self {
        self.disabled = disabled;
        self
    }

    pub fn clear_button(mut self) -> Self {
        self.clear_button = true;
        self
    }

    pub fn surface_card(mut self, surface_card: bool) -> Self {
        self.surface_card = surface_card;
        self
    }
}

/// Labeled single-line text input backed by `rune_kit::TextInput` (`TextEdit`).
pub fn labeled_text_input<S: 'static>(
    theme: &HacTheme,
    spec: &TextFieldSpec<'_>,
    edit: &TextEdit,
    on_edit: impl for<'a> Fn(&'a mut S) -> &'a mut TextEdit + 'static,
) -> El {
    build_labeled_input(theme, spec, edit, false, false, on_edit)
}

/// Labeled password / secret input backed by `rune_kit::TextInput::secure`.
/// Set `revealed = true` to toggle plaintext visibility while keeping the same model.
pub fn labeled_password_input<S: 'static>(
    theme: &HacTheme,
    spec: &TextFieldSpec<'_>,
    edit: &TextEdit,
    revealed: bool,
    on_edit: impl for<'a> Fn(&'a mut S) -> &'a mut TextEdit + 'static,
) -> El {
    build_labeled_input(theme, spec, edit, true, revealed, on_edit)
}

fn build_labeled_input<S: 'static>(
    theme: &HacTheme,
    spec: &TextFieldSpec<'_>,
    edit: &TextEdit,
    secure: bool,
    revealed: bool,
    on_edit: impl for<'a> Fn(&'a mut S) -> &'a mut TextEdit + 'static,
) -> El {
    let t = &theme.tokens;
    let invalid = spec.error.is_some_and(|e| !e.trim().is_empty());
    let focused = edit.focused && !spec.disabled;

    let mut input = TextInput::new(edit)
        .label(spec.label)
        .placeholder(spec.placeholder)
        .plain()
        .height(38.0)
        .width(None)
        .invalid(invalid)
        .on_edit(on_edit);

    if spec.mono {
        input = input.text_style(theme.ty.mono);
    }
    if secure {
        input = input.secure().revealed(revealed);
    }
    if spec.clear_button {
        input = input.clear_button();
    }
    if spec.disabled {
        input = input.disabled(true);
    }

    let bg = if spec.surface_card { t.card } else { t.block };
    let border_color = if invalid {
        t.red
    } else if focused {
        t.primary
    } else if spec.surface_card {
        t.divider
    } else {
        Color::TRANSPARENT
    };

    let mut shell = row()
        .w_full()
        .h(40.0)
        .pl(12.0)
        .pr(if spec.clear_button { 6.0 } else { 12.0 })
        .center_y()
        .radius(14.0)
        .continuous_corners()
        .fill(bg)
        .border(1.3, border_color)
        .child(
            el().grow(1.0)
                .shrink()
                .min_w(0.0)
                .child(input.build(&theme.kit)),
        );

    if spec.disabled {
        shell = shell.opacity(0.6);
    }

    let mut field = col().key(spec.key).w_full().gap(6.0);
    if !spec.label.trim().is_empty() {
        field = field.child(
            el().w_full().pl(4.0).child(
                text(spec.label.to_owned())
                    .font(theme.ty.caption_medium)
                    .color(if invalid { t.red } else { t.text_muted })
                    .single_line(),
            ),
        );
    }
    field = field.child(shell);

    if let Some(err) = spec.error.filter(|s| !s.trim().is_empty()) {
        field = field.child(
            el().w_full().pl(4.0).child(
                text(err.to_owned())
                    .font(theme.ty.caption)
                    .color(t.red)
                    .wrap()
                    .w_full(),
            ),
        );
    } else if let Some(hint) = spec.hint.filter(|s| !s.trim().is_empty()) {
        field = field.child(
            el().w_full().pl(4.0).child(
                text(hint.to_owned())
                    .font(theme.ty.caption)
                    .color(t.text_faint)
                    .wrap()
                    .w_full(),
            ),
        );
    }
    field
}

/// Labeled multi-line text area (JSON overrides, raw config, subscription batch paste, routing rules).
#[allow(clippy::too_many_arguments)]
pub fn labeled_textarea<S: 'static>(
    theme: &HacTheme,
    key: impl Into<String>,
    label: impl Into<String>,
    placeholder: impl Into<String>,
    hint: Option<&str>,
    rows: usize,
    edit: &TextEdit,
    on_edit: impl for<'a> Fn(&'a mut S) -> &'a mut TextEdit + 'static,
) -> El {
    let key = key.into();
    let label = label.into();
    let t = &theme.tokens;
    let focused = edit.focused;

    let area = TextArea::new(edit)
        .label(label.clone())
        .placeholder(placeholder)
        .plain()
        .width(None)
        .rows(rows.max(2))
        .return_inserts_newline(true)
        .on_edit(on_edit)
        .build(&theme.kit);

    let shell = el()
        .w_full()
        .px(6.0)
        .py(4.0)
        .radius(14.0)
        .continuous_corners()
        .fill(t.block)
        .border(
            1.3,
            if focused {
                t.primary
            } else {
                Color::TRANSPARENT
            },
        )
        .child(area);

    let mut field = col().key(key).w_full().gap(6.0);
    if !label.trim().is_empty() {
        field = field.child(
            el().w_full().pl(4.0).child(
                text(label)
                    .font(theme.ty.caption_medium)
                    .color(t.text_muted)
                    .single_line(),
            ),
        );
    }
    field = field.child(shell);
    if let Some(h) = hint.filter(|s| !s.trim().is_empty()) {
        field = field.child(
            el().w_full().pl(4.0).child(
                text(h.to_owned())
                    .font(theme.ty.caption)
                    .color(t.text_faint)
                    .wrap()
                    .w_full(),
            ),
        );
    }
    field
}

/// Mutually exclusive segmented control backed by `rune_kit::SegmentedControl`.
pub fn segmented_control<S: 'static, L: AsRef<str>>(
    theme: &HacTheme,
    key: impl Into<String>,
    labels: &[L],
    selected: usize,
    full_width: bool,
    on_pick: impl Fn(&mut S, usize, &mut Tx) + Clone + 'static,
) -> El {
    let mut seg = SegmentedControl::new(labels, Some(selected))
        .key(key)
        .on_pick(on_pick);
    seg = if full_width {
        seg.width(None)
    } else {
        seg.fit()
    };
    seg.build(&theme.kit)
}

/// Clickable filter / category chip pill with optional numeric count badge.
pub fn filter_chip<M>(
    theme: &HacTheme,
    key: impl Into<String>,
    label: impl Into<String>,
    count: Option<usize>,
    active: bool,
    on_press: impl IntoPressHandler<M>,
) -> El {
    let t = &theme.tokens;
    let label_str = label.into();
    let fg = if active { t.primary } else { t.text_muted };
    let bg = if active { t.primary_soft } else { t.block };

    let mut chip = row()
        .key(key.into())
        .role("button")
        .label(label_str.clone())
        .a11y_selected(active)
        .focusable(true)
        .cursor(Cursor::Pointer)
        .px(12.0)
        .py(5.5)
        .gap(6.0)
        .center_y()
        .radius(t.radii.pill)
        .fill(bg)
        .hover_fill(if active { t.primary_soft } else { t.hover })
        .on_press(on_press)
        .child(flag_text_inline(
            theme,
            &label_str,
            if active {
                theme.ty.caption_medium
            } else {
                theme.ty.caption
            },
            fg,
            15.0,
            10.0,
        ));

    if let Some(n) = count {
        chip = chip.child(
            text(n.to_string())
                .font(theme.ty.mono_sm)
                .color(if active { t.primary } else { t.text_faint })
                .single_line(),
        );
    }
    chip
}

/// Wrapping horizontal container for filter chips and tag pills.
pub fn chip_row(chips: Vec<El>) -> El {
    row()
        .w_full()
        .center_y()
        .flex_wrap()
        .gap(6.0)
        .children(chips)
}

/// Responsive Electron `PrismToolbar` action / filter strip.
pub fn prism_toolbar(left: Vec<El>, right: Vec<El>) -> El {
    let mut bar = row().w_full().center_y().flex_wrap().gap(10.0);
    if !left.is_empty() {
        bar = bar.child(row().center_y().flex_wrap().gap(8.0).children(left));
    }
    bar = bar.child(spacer());
    if !right.is_empty() {
        bar = bar.child(row().center_y().flex_wrap().gap(8.0).children(right));
    }
    bar
}

/// Prism filled rounded search bar (`40pt` `r:14` `t.block` shell with borderless `.plain()`
/// `TextInput`, crisp vector [`HacGlyph::Search`] SVG icon, and built-in clear button).
pub fn search_bar<S: 'static>(
    theme: &HacTheme,
    key: impl Into<String>,
    placeholder: impl Into<String>,
    edit: &TextEdit,
    on_edit: impl for<'a> Fn(&'a mut S) -> &'a mut TextEdit + 'static,
) -> El {
    let t = &theme.tokens;
    let key = key.into();
    let ph = placeholder.into();
    let leading = hac_icon(HacGlyph::Search, 15.0, t.text_muted, false);

    let input = TextInput::new(edit)
        .label(ph.clone())
        .placeholder(ph)
        .leading(leading)
        .plain()
        .height(38.0)
        .width(None)
        .clear_button()
        .on_edit(on_edit)
        .build(&theme.kit)
        .key(key);

    row()
        .w_full()
        .h(40.0)
        .pl(6.0)
        .pr(6.0)
        .center_y()
        .radius(14.0)
        .continuous_corners()
        .fill(t.block)
        .border(
            1.3,
            if edit.focused {
                t.primary
            } else {
                Color::TRANSPARENT
            },
        )
        .child(el().grow(1.0).shrink().min_w(0.0).child(input))
}

/// Apple Spotlight / Electron `PrismSearchBar` (`36pt` tall smooth capsule pill with crisp
/// vector [`HacGlyph::Search`] icon and borderless `.plain()` `TextInput` inside).
///
/// While the field has text, a compact `20×20` circular [`HacGlyph::Close`] button
/// (`{key}-clear`) is rendered as a trailing sibling; pressing it clears the `TextEdit`.
/// (`rune-kit`'s built-in `.clear_button()` is intentionally not used: it renders an oversized
/// bare `×` and does not clear the field inside a `.plain()` input.)
pub fn search_pill<S: 'static>(
    theme: &HacTheme,
    key: impl Into<String>,
    placeholder: impl Into<String>,
    surface_block: bool,
    edit: &TextEdit,
    on_edit: impl for<'a> Fn(&'a mut S) -> &'a mut TextEdit + Clone + 'static,
) -> El {
    let t = &theme.tokens;
    let key = key.into();
    let ph = placeholder.into();
    let leading = hac_icon(HacGlyph::Search, 15.0, t.text_muted, false);
    let on_clear = on_edit.clone();

    let input = TextInput::new(edit)
        .label(ph.clone())
        .placeholder(ph)
        .leading(leading)
        .plain()
        .height(34.0)
        .width(None)
        .on_edit(on_edit)
        .build(&theme.kit)
        .key(key.clone());

    let mut shell = row()
        .w_full()
        .h(36.0)
        .px(6.0)
        .center_y()
        .gap(4.0)
        .radius(t.radii.pill)
        .fill(if surface_block { t.block } else { t.card })
        .border(
            1.0,
            if surface_block {
                t.divider
            } else {
                t.card_border
            },
        )
        .child(el().grow(1.0).shrink().min_w(0.0).child(input));

    if !edit.text.is_empty() {
        shell = shell.child(
            el().key(format!("{key}-clear"))
                .role("button")
                .label("Clear")
                .focusable(true)
                .cursor(Cursor::Pointer)
                .size(20.0, 20.0)
                .radius(10.0)
                .fill(if surface_block { t.hover } else { t.block })
                .hover_fill(t.text.alpha(0.12))
                .press_fill(t.pressed)
                .center()
                .on_press(move |s: &mut S| {
                    on_clear(s).clear();
                })
                .child(hac_icon(HacGlyph::Close, 10.0, t.text_muted, false)),
        );
    }
    shell
}

#[cfg(test)]
mod search_pill_tests {
    use rune::{Cx, El, Env, Runtime, TextEdit};
    use rune_kit::root;

    use super::search_pill;
    use crate::theme::{HacTheme, PaletteId, ResolvedAppearance};

    #[derive(Default)]
    struct PillState {
        search: TextEdit,
    }

    fn pill_view(s: &PillState, _cx: &mut Cx<PillState>) -> El {
        let theme = HacTheme::from_resolved(ResolvedAppearance::Dark, PaletteId::Blue);
        let page = rune::col().w_full().padding(16.0).child(search_pill(
            &theme,
            "pill",
            "Search",
            true,
            &s.search,
            |st: &mut PillState| &mut st.search,
        ));
        root(page, Vec::new())
    }

    #[test]
    fn search_pill_clear_button_clears_text_only_when_non_empty() {
        let env = Env {
            system_dark: true,
            scale: 1.0,
        };
        let mut rt = Runtime::new(PillState::default(), pill_view, (480.0, 200.0), env);
        rt.frame(0.0);
        assert!(
            rt.find("pill-clear").is_none(),
            "no clear button when empty"
        );

        rt.update(|st, _| {
            st.search.replace_text("hello");
        });
        rt.frame(1.0 / 60.0);
        let (x, y) = rt.find("pill-clear").expect("clear button laid out");
        rt.pointer_move(x, y);
        rt.pointer_down(x, y);
        rt.pointer_up(x, y);
        rt.frame(1.0 / 60.0);
        assert_eq!(rt.state.search.text, "");

        rt.frame(1.0 / 60.0);
        assert!(rt.find("pill-clear").is_none(), "clear button hidden again");
    }
}

/// Clean horizontal key-value inspector row (optional monospace value + trailing action).
pub fn key_value_row(
    theme: &HacTheme,
    label: impl Into<String>,
    value: impl Into<String>,
    mono: bool,
    trailing: Option<El>,
) -> El {
    let t = &theme.tokens;
    let value_font = if mono { theme.ty.mono } else { theme.ty.body };

    let mut right = row()
        .center_y()
        .min_w(0.0)
        .gap(8.0)
        .child(text(value.into()).font(value_font).color(t.text).truncate());
    if let Some(tail) = trailing {
        right = right.child(tail);
    }

    row()
        .w_full()
        .min_h(36.0)
        .px(12.0)
        .py(6.0)
        .gap(12.0)
        .center_y()
        .justify_between()
        .child(
            text(label.into())
                .font(theme.ty.caption_medium)
                .color(t.text_muted)
                .single_line(),
        )
        .child(right)
}

/// Collapsible disclosure section backed by `rune_kit::Collapsible` inside a Prism surface.
pub fn collapsible_section<S: 'static>(
    theme: &HacTheme,
    key: impl Into<String>,
    title: impl Into<String>,
    open: bool,
    trailing: Option<El>,
    children: Vec<El>,
    on_toggle: impl Fn(&mut S) + 'static,
) -> El {
    let t = &theme.tokens;
    let mut section = Collapsible::new(title, open)
        .key(key)
        .control_size(ControlSize::Large)
        .arrow_always()
        .fill(t.card)
        .header_fill(Color::TRANSPARENT)
        .radius(t.radii.panel)
        .on_toggle(on_toggle);

    if let Some(tail) = trailing {
        section = section.trailing(tail);
    }
    for child in children {
        section = section.child(child);
    }

    el().w_full()
        .radius(t.radii.panel)
        .continuous_corners()
        .border(1.0, t.card_border)
        .child(section.build(&theme.kit))
}

/// Full modal editor/sheet dialog frame (scrim + centered card + title + close button +
/// scrollable body + footer actions) backed by `rune_kit::Dialog`.
#[allow(clippy::too_many_arguments)]
pub fn modal_dialog_frame<S: 'static>(
    theme: &HacTheme,
    key: impl Into<String>,
    title: impl Into<String>,
    description: Option<&str>,
    width: f32,
    height: Option<f32>,
    open: bool,
    body: Vec<El>,
    footer_actions: Vec<El>,
    on_close: impl Fn(&mut S) + 'static,
    layer: &mut Vec<El>,
) {
    let mut dialog = Dialog::new(key, title)
        .open(open)
        .width(width.clamp(320.0, 960.0))
        .body_padded(true)
        .body_scrollable(true)
        .on_close(on_close);

    dialog = match height {
        Some(h) if h > 0.0 => dialog.height(h),
        _ => dialog.fit(),
    };

    if let Some(desc) = description.filter(|s| !s.trim().is_empty()) {
        dialog = dialog.description(desc);
    }

    for child in body {
        dialog = dialog.child(child);
    }

    if !footer_actions.is_empty() {
        dialog = dialog.footer(
            row()
                .w_full()
                .justify_end()
                .center_y()
                .gap(8.0)
                .children(footer_actions),
        );
    }

    dialog.build(&theme.kit, layer);
}

/// Configuration for [`modal_sheet`] (1:1 Electron `PrismDialog` with `26pt` continuous corners,
/// crisp circular Close button, generous padding, and pure-CPU scrim/shadow).
pub struct ModalSheetSpec<'a> {
    pub key: &'a str,
    pub title: &'a str,
    pub subtitle: Option<&'a str>,
    pub width: f32,
    pub max_height: Option<f32>,
    pub open: bool,
}

impl<'a> ModalSheetSpec<'a> {
    pub const fn new(key: &'a str, title: &'a str, open: bool) -> Self {
        Self {
            key,
            title,
            subtitle: None,
            width: 512.0,
            max_height: None,
            open,
        }
    }

    pub const fn subtitle(mut self, subtitle: &'a str) -> Self {
        self.subtitle = Some(subtitle);
        self
    }

    pub const fn width(mut self, width: f32) -> Self {
        self.width = width;
        self
    }

    pub const fn max_height(mut self, max_height: f32) -> Self {
        self.max_height = Some(max_height);
        self
    }
}

/// Renders an Electron-grade Prism modal sheet overlay into `layer` (scrim `rgba(0,0,0,0.38)`
/// without `backdrop_blur` so `CpuFirst::Only` never escalates to GPU, `26pt` continuous-corner
/// card, `16.5pt` header + `32×32` circular Close button with `HacGlyph::Close`, body & footer).
pub fn modal_sheet<S: 'static>(
    theme: &HacTheme,
    spec: &ModalSheetSpec<'_>,
    body: Vec<El>,
    footer: Vec<El>,
    on_close: impl Fn(&mut S) + Clone + 'static,
    layer: &mut Vec<El>,
) {
    if !spec.open {
        return;
    }
    let t = &theme.tokens;
    let sheet_w = spec.width.clamp(320.0, 960.0);

    let mut title_block = col().grow(1.0).shrink().min_w(0.0).gap(2.0).child(
        text(spec.title.to_owned())
            .font(theme.ty.dialog_title)
            .color(t.text)
            .truncate(),
    );
    if let Some(sub) = spec.subtitle.filter(|s| !s.trim().is_empty()) {
        title_block = title_block.child(
            text(sub.to_owned())
                .font(theme.ty.caption)
                .color(t.text_muted)
                .truncate(),
        );
    }

    let close_cb = on_close.clone();
    let close_btn = el()
        .key(format!("{}-close", spec.key))
        .role("button")
        .label("Close")
        .focusable(true)
        .cursor(Cursor::Pointer)
        .size(32.0, 32.0)
        .radius(16.0)
        .fill(t.block)
        .hover_fill(t.hover)
        .press_fill(t.pressed)
        .center()
        .on_press(close_cb)
        .child(hac_icon(HacGlyph::Close, 14.0, t.text_muted, false));

    let header = row()
        .w_full()
        .shrink_by(0.0)
        .center_y()
        .justify_between()
        .gap(12.0)
        .child(title_block)
        .child(close_btn);

    let mut sheet = col()
        .key(format!("{}-sheet", spec.key))
        .role("dialog")
        .label(spec.title.to_owned())
        .w(sheet_w)
        .padding(22.0)
        .gap(16.0)
        .radius(t.radii.card_hero)
        .continuous_corners()
        .fill(t.card)
        .border(1.0, t.popover_border)
        .box_shadow(t.shadows.popover)
        .box_shadow(t.shadows.popover_ambient)
        .hit()
        .on_press(|_: &mut S| {})
        .child(header)
        .child(col().w_full().min_h(0.0).shrink().gap(12.0).children(body));

    if let Some(mh) = spec.max_height.filter(|h| *h > 120.0) {
        sheet = sheet.max_h(mh);
    }

    if !footer.is_empty() {
        sheet = sheet.child(
            row()
                .w_full()
                .shrink_by(0.0)
                .pt(4.0)
                .justify_end()
                .center_y()
                .gap(10.0)
                .children(footer),
        );
    }

    // Mount the dismiss scrim as a sibling behind `sheet` so clicking disabled controls
    // or empty whitespace inside the dialog never bubbles to `on_close`.
    let backdrop = el()
        .key(format!("{}-backdrop", spec.key))
        .pin(Some(0.0), Some(0.0), Some(0.0), Some(0.0))
        .fill(t.scrim)
        .on_press(on_close);

    let overlay = el()
        .key(format!("{}-overlay", spec.key))
        .pin(Some(0.0), Some(0.0), Some(0.0), Some(0.0))
        .center()
        .padding(20.0)
        .child(backdrop)
        .child(sheet);

    layer.push(overlay);
}

/// Unified borderless modal form group (`t.block`, `18pt` continuous corners, zero outer border)
/// automatically interleaving `16pt`-inset hairlines between rows.
///
/// Replaces stacked white-on-white bordered `prism_grouped_card` pills inside `modal_sheet`
/// (Image 11 — Point 10). Pair inner controls with `TextFieldSpec::surface_card(true)` and
/// [`prism_select_on_block`] so fields pop cleanly against the `t.block` group well.
pub fn prism_modal_form_group(theme: &HacTheme, rows: Vec<El>) -> El {
    let mut interleaved = Vec::with_capacity(rows.len().saturating_mul(2));
    for (idx, row_el) in rows.into_iter().enumerate() {
        if idx > 0 {
            interleaved.push(crate::widgets::hairline_divider_inset(theme, 16.0, 16.0));
        }
        interleaved.push(row_el);
    }
    col()
        .w_full()
        .radius(18.0)
        .continuous_corners()
        .fill(theme.tokens.block)
        .children(interleaved)
}

/// Borderless Android/Electron Prism inline notice card (`Info`, `Warning`, `Danger`, `Success`).
/// Uses a clean flat translucent surface (`radius 18pt`, zero hard borders) with a soft tinted
/// icon badge, crisp title/body typography, and optional trailing pill actions.
pub fn inline_alert_banner(
    theme: &HacTheme,
    tone: AlertTone,
    title: Option<&str>,
    description: impl Into<String>,
    action: Option<El>,
) -> El {
    let t = &theme.tokens;
    let (bg, accent, glyph) = match tone {
        AlertTone::Info => (t.primary.alpha(0.08), t.primary, HacGlyph::Info),
        AlertTone::Warning => (t.amber.alpha(0.14), t.amber, HacGlyph::Bolt),
        AlertTone::Danger => (t.red.alpha(0.12), t.red, HacGlyph::Close),
        AlertTone::Success => (t.green.alpha(0.12), t.green, HacGlyph::Check),
    };

    let icon_well = el()
        .size(28.0, 28.0)
        .radius(9.0)
        .continuous_corners()
        .fill(accent.alpha(0.16))
        .center()
        .child(hac_icon(glyph, 14.0, accent, false))
        .a11y_hidden();

    let mut copy = col().grow(1.0).shrink().min_w(0.0).gap(2.0);
    if let Some(heading) = title.filter(|s| !s.trim().is_empty()) {
        copy = copy.child(
            text(heading.to_owned())
                .font(theme.ty.body_medium)
                .color(t.text)
                .truncate(),
        );
    }
    copy = copy.child(
        text(description.into())
            .font(theme.ty.caption)
            .color(t.text_muted)
            .wrap(),
    );

    let mut card = row()
        .w_full()
        .px(16.0)
        .py(12.0)
        .gap(12.0)
        .center_y()
        .justify_between()
        .radius(18.0)
        .continuous_corners()
        .fill(bg)
        .child(icon_well)
        .child(copy);

    if let Some(act) = action {
        card = card.child(act);
    }
    if matches!(tone, AlertTone::Danger) {
        card = card.role("alert");
    }
    card
}

/// Column definition for [`table_header_row`] and [`table_data_row`].
#[derive(Clone, Copy, Debug)]
pub struct TableColumnSpec<'a> {
    pub label: &'a str,
    /// Fixed width in points when `Some`, otherwise flex-grows by `grow`.
    pub width: Option<f32>,
    pub grow: f32,
    pub align_right: bool,
}

impl<'a> TableColumnSpec<'a> {
    pub const fn fixed(label: &'a str, width: f32) -> Self {
        Self {
            label,
            width: Some(width),
            grow: 0.0,
            align_right: false,
        }
    }

    pub const fn fixed_right(label: &'a str, width: f32) -> Self {
        Self {
            label,
            width: Some(width),
            grow: 0.0,
            align_right: true,
        }
    }

    pub const fn flex(label: &'a str, grow: f32) -> Self {
        Self {
            label,
            width: None,
            grow,
            align_right: false,
        }
    }
}

/// Compact table header row aligned with [`table_data_row`].
pub fn table_header_row(theme: &HacTheme, columns: &[TableColumnSpec<'_>]) -> El {
    let t = &theme.tokens;
    let mut r = row()
        .w_full()
        .h(32.0)
        .px(12.0)
        .gap(10.0)
        .center_y()
        .radius(t.radii.control)
        .fill(t.block);

    for col_spec in columns {
        let mut cell = row().center_y().min_w(0.0).clip_rounded(0.0);
        if let Some(w) = col_spec.width {
            cell = cell.w(w);
        } else {
            cell = cell.grow(col_spec.grow.max(0.1)).shrink();
        }
        if col_spec.align_right {
            cell = cell.justify_end();
        }
        cell = cell.child(
            text(col_spec.label.to_owned())
                .font(theme.ty.caption_medium)
                .color(t.text_muted)
                .truncate(),
        );
        r = r.child(cell);
    }
    r
}

/// Compact table data row aligned with [`table_header_row`]; supports optional press handler
/// and alternating / selected row highlights.
pub fn table_data_row<M>(
    theme: &HacTheme,
    key: impl Into<String>,
    columns: &[TableColumnSpec<'_>],
    cells: Vec<El>,
    selected: bool,
    striped: bool,
    on_press: Option<impl IntoPressHandler<M>>,
) -> El {
    let t = &theme.tokens;
    let fill = if selected {
        t.primary_soft
    } else if striped {
        t.sidebar_well
    } else {
        Color::TRANSPARENT
    };

    let mut r = row()
        .key(key.into())
        .w_full()
        .min_h(36.0)
        .px(12.0)
        .py(6.0)
        .gap(10.0)
        .center_y()
        .radius(t.radii.control)
        .fill(fill)
        .hover_fill(if selected { t.primary_soft } else { t.hover });

    if let Some(handler) = on_press {
        r = r
            .role("row")
            .focusable(true)
            .cursor(Cursor::Pointer)
            .on_press(handler);
    }

    for (idx, cell_el) in cells.into_iter().enumerate() {
        let mut slot = row().center_y().min_w(0.0).clip_rounded(0.0);
        if let Some(col_spec) = columns.get(idx) {
            if let Some(w) = col_spec.width {
                slot = slot.w(w);
            } else {
                slot = slot.grow(col_spec.grow.max(0.1)).shrink();
            }
            if col_spec.align_right {
                slot = slot.justify_end();
            }
        } else {
            slot = slot.grow(1.0).shrink();
        }
        r = r.child(slot.child(cell_el));
    }

    r
}

/// Non-interactive data row helper for read-only tables (logs, traffic rankings, peers).
pub fn table_data_row_static(
    theme: &HacTheme,
    key: impl Into<String>,
    columns: &[TableColumnSpec<'_>],
    cells: Vec<El>,
    striped: bool,
) -> El {
    let t = &theme.tokens;
    let fill = if striped {
        t.sidebar_well
    } else {
        Color::TRANSPARENT
    };

    let mut r = row()
        .key(key.into())
        .w_full()
        .min_h(34.0)
        .px(12.0)
        .py(5.0)
        .gap(10.0)
        .center_y()
        .radius(t.radii.control)
        .fill(fill);

    for (idx, cell_el) in cells.into_iter().enumerate() {
        let mut slot = row().center_y().min_w(0.0).clip_rounded(0.0);
        if let Some(col_spec) = columns.get(idx) {
            if let Some(w) = col_spec.width {
                slot = slot.w(w);
            } else {
                slot = slot.grow(col_spec.grow.max(0.1)).shrink();
            }
            if col_spec.align_right {
                slot = slot.justify_end();
            }
        } else {
            slot = slot.grow(1.0).shrink();
        }
        r = r.child(slot.child(cell_el));
    }

    r
}

/// Small spacer-backed right-aligned row for modal action footers.
pub fn dialog_footer_row(leading: Option<El>, trailing: Vec<El>) -> El {
    let mut r = row().w_full().center_y().gap(8.0);
    if let Some(lead) = leading {
        r = r.child(lead);
    }
    r.child(spacer())
        .child(row().center_y().gap(8.0).children(trailing))
}

// ============================================================================
// Global Prism Floating Tooltip (`HelpLook`), Popover Menu & Pill/Field Select
// (100% pure CPU under `CpuFirst::Only`, zero `NeedsGpu` primitives)
// ============================================================================

/// Authentic Electron/Apple floating pill hover tooltip look (`PrismTooltip`).
///
/// Configure once at the top of the root shell via `cx.help_look(prism_help_look(&theme))`,
/// then attach `.help(tooltip_text)` to any icon button or interactive control.
/// Uses `scale = 1.0` in `.fade(...)` so pure-CPU rendering never triggers `NeedsGpu::TurnedLayer`.
pub fn prism_help_look(theme: &HacTheme) -> HelpLook {
    let t = &theme.tokens;
    let surface = rune_kit::over(t.popover, t.card);
    HelpLook::system(theme.is_dark())
        .fill(surface)
        .ink(t.text)
        .ring(1.0, t.popover_border)
        .radius(12.0)
        .padding(11.0, 6.0)
        .font(theme.ty.caption_medium)
        .gap(8.0)
        .margin(10.0)
        .delay(0.22)
        .skip_delay(0.35)
        .fade(0.14, 0.10, 1.0)
        .side(Side::Bottom)
        .arrow(0.0)
        .shadows([t.shadows.popover, t.shadows.popover_ambient])
}

type MenuPressFn<S> = Rc<dyn Fn(&mut S, &mut Tx)>;

/// Action entry for [`prism_popover_menu`].
pub struct PrismMenuItem<S: 'static> {
    pub key: String,
    pub label: String,
    pub glyph: Option<HacGlyph>,
    pub selected: bool,
    pub danger: bool,
    pub disabled: bool,
    pub divider_before: bool,
    on_press: MenuPressFn<S>,
}

impl<S: 'static> PrismMenuItem<S> {
    /// Creates a menu item whose handler receives `&mut S`.
    pub fn new(
        key: impl Into<String>,
        label: impl Into<String>,
        on_press: impl Fn(&mut S) + 'static,
    ) -> Self {
        Self {
            key: key.into(),
            label: label.into(),
            glyph: None,
            selected: false,
            danger: false,
            disabled: false,
            divider_before: false,
            on_press: Rc::new(move |s, _| on_press(s)),
        }
    }

    /// Creates a menu item whose handler also receives `&mut Tx` (e.g. clipboard write / toast).
    pub fn new_tx(
        key: impl Into<String>,
        label: impl Into<String>,
        on_press: impl Fn(&mut S, &mut Tx) + 'static,
    ) -> Self {
        Self {
            key: key.into(),
            label: label.into(),
            glyph: None,
            selected: false,
            danger: false,
            disabled: false,
            divider_before: false,
            on_press: Rc::new(on_press),
        }
    }

    pub fn glyph(mut self, glyph: HacGlyph) -> Self {
        self.glyph = Some(glyph);
        self
    }

    pub fn selected(mut self, selected: bool) -> Self {
        self.selected = selected;
        self
    }

    pub fn danger(mut self, danger: bool) -> Self {
        self.danger = danger;
        self
    }

    pub fn disabled(mut self, disabled: bool) -> Self {
        self.disabled = disabled;
        self
    }

    pub fn divider_before(mut self, divider_before: bool) -> Self {
        self.divider_before = divider_before;
        self
    }
}

/// Mounts an anchored floating Prism popover menu (`radius: 16`, `t.popover`, neutral
/// `t.popover_border`, ambient shadows, checkmark on `selected`, red ink on `danger`,
/// zero colored borders) into `layer` when `open` is `true`.
///
/// Clicking outside (transparent full-window scrim) or pressing `Escape` closes the menu;
/// clicking any enabled item closes the menu and executes its handler atomically.
pub fn prism_popover_menu<S: 'static>(
    theme: &HacTheme,
    anchor_key: &str,
    open: bool,
    placement: Placement,
    items: Vec<PrismMenuItem<S>>,
    on_close: impl Fn(&mut S) + Clone + 'static,
    layer: &mut Vec<El>,
) {
    if !open {
        return;
    }

    const POPOVER_MAX_SCROLL_H: f32 = 264.0;
    let t = &theme.tokens;
    let surface = rune_kit::over(t.popover, t.card);
    let esc_close = on_close.clone();

    let item_count = items.len();
    let divider_count = items.iter().filter(|i| i.divider_before).count();
    let selected_key = items.iter().find(|i| i.selected).map(|i| i.key.clone());
    let estimated_content_h = (item_count as f32) * 35.0
        + (divider_count as f32) * 7.0
        + item_count.saturating_sub(1) as f32 * 2.0;
    let needs_scroll = estimated_content_h > POPOVER_MAX_SCROLL_H;

    let mut items_col = col().w_full().gap(2.0);

    for item in items {
        if item.divider_before {
            items_col =
                items_col.child(el().w_full().px(6.0).py(3.0).child(hairline_divider(theme)));
        }
        let fg = if item.disabled {
            t.text_faint
        } else if item.danger {
            t.red
        } else if item.selected {
            t.primary
        } else {
            t.text
        };
        let icon_fg = if item.disabled {
            t.text_faint
        } else if item.danger {
            t.red
        } else if item.selected {
            t.primary
        } else {
            t.text_muted
        };

        let mut left = row().grow(1.0).shrink().min_w(0.0).center_y().gap(9.0);
        if let Some(g) = item.glyph {
            left = left.child(hac_icon(g, 15.0, icon_fg, item.selected));
        }
        left = left.child(flag_text_inline(
            theme,
            &item.label,
            if item.selected {
                theme.ty.caption_medium
            } else {
                theme.ty.caption
            },
            fg,
            15.0,
            10.0,
        ));

        let mut row_el = row()
            .key(item.key)
            .role("menuitem")
            .label(item.label)
            .w_full()
            .px(11.0)
            .py(8.0)
            .gap(10.0)
            .center_y()
            .justify_between()
            .radius(11.0)
            .continuous_corners()
            .child(left);

        if item.selected {
            row_el = row_el.child(hac_icon(HacGlyph::Check, 13.0, t.primary, false));
        }

        if item.disabled {
            row_el = row_el.disabled(true).opacity(0.45);
        } else {
            let close_cb = on_close.clone();
            let action_cb = item.on_press;
            row_el = row_el
                .focusable(true)
                .cursor(Cursor::Pointer)
                .hover_fill(if item.danger { t.red_soft } else { t.hover })
                .press_fill(t.pressed)
                .on_press(move |s: &mut S, tx: &mut Tx| {
                    close_cb(s);
                    action_cb(s, tx);
                });
        }
        items_col = items_col.child(row_el);
    }

    let menu_body = if needs_scroll {
        let scroll_scope = format!("{anchor_key}-menu-scroll");
        let mut scroller = col()
            .key(scroll_scope.clone())
            .w_full()
            .h(POPOVER_MAX_SCROLL_H)
            .min_h(0.0)
            .scroll(ScrollSpec::default())
            .overscroll_behavior_y(OverscrollBehavior::Contain)
            .always_bounce_y(true)
            .scroll_mouse_drag(true)
            .scroll_fade(ScrollFade::feather(18.0))
            .child(items_col);
        if let Some(sel_key) = selected_key {
            scroller = scroller.on_mount_any(move |tx: &mut Tx| {
                tx.scroll_center_in(scroll_scope.clone(), sel_key.clone());
            });
        }
        scroller
    } else {
        items_col
    };

    let card = col()
        .key(format!("{anchor_key}-menu"))
        .role("menu")
        .min_w(168.0)
        .max_w(268.0)
        .max_h(POPOVER_MAX_SCROLL_H + 12.0)
        .padding(5.0)
        .radius(16.0)
        .continuous_corners()
        .clip_rounded(16.0)
        .fill(surface)
        .border(1.0, t.popover_border)
        .box_shadow(t.shadows.popover)
        .box_shadow(t.shadows.popover_ambient)
        .hit()
        .on_key(move |s: &mut S, ev: &KeyEvent, _| {
            if ev.key == Key::Escape {
                esc_close(s);
                return true;
            }
            false
        })
        .child(menu_body);

    layer.push(scrim(format!("{anchor_key}-scrim"), on_close));
    layer.push(popover::anchored(
        &theme.kit, card, anchor_key, placement, 6.0,
    ));
}

/// Option entry for [`prism_select`].
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct PrismSelectOption {
    pub value: String,
    pub label: String,
}

impl PrismSelectOption {
    pub fn new(value: impl Into<String>, label: impl Into<String>) -> Self {
        Self {
            value: value.into(),
            label: label.into(),
        }
    }
}

/// Unified Electron/Apple Prism dropdown select trigger + anchored floating popover menu:
/// - `pill = true` (toolbars, e.g. `按名称排序 ⌄`): `h(36.0)` pure pill `t.card` trigger
/// - `pill = false` (Settings / Routing / Modal fields): `h(40.0)` `14pt` continuous-corner
///   `t.block` trigger matching [`labeled_text_input`] pixel-for-pixel.
///
/// 100% pure CPU under `CpuFirst::Only`, zero colored borders.
#[allow(clippy::too_many_arguments)]
pub fn prism_select<S: 'static>(
    theme: &HacTheme,
    key: impl Into<String>,
    aria_label: impl Into<String>,
    options: &[PrismSelectOption],
    selected_value: &str,
    open: bool,
    pill: bool,
    placement: Placement,
    on_toggle: impl Fn(&mut S) + 'static,
    on_pick: impl Fn(&mut S, &str) + Clone + 'static,
    on_close: impl Fn(&mut S) + Clone + 'static,
    layer: &mut Vec<El>,
) -> El {
    build_prism_select(
        theme,
        key,
        aria_label,
        options,
        selected_value,
        open,
        pill,
        false,
        placement,
        on_toggle,
        on_pick,
        on_close,
        layer,
    )
}

/// Variant of [`prism_select`] for controls nestled inside a `t.block` [`prism_modal_form_group`]:
/// uses elevated `t.card` fill with subtle neutral `t.divider` rim (focus ring `t.primary` when open)
/// so the trigger never merges into the surrounding `t.block` well.
#[allow(clippy::too_many_arguments)]
pub fn prism_select_on_block<S: 'static>(
    theme: &HacTheme,
    key: impl Into<String>,
    aria_label: impl Into<String>,
    options: &[PrismSelectOption],
    selected_value: &str,
    open: bool,
    placement: Placement,
    on_toggle: impl Fn(&mut S) + 'static,
    on_pick: impl Fn(&mut S, &str) + Clone + 'static,
    on_close: impl Fn(&mut S) + Clone + 'static,
    layer: &mut Vec<El>,
) -> El {
    build_prism_select(
        theme,
        key,
        aria_label,
        options,
        selected_value,
        open,
        false,
        true,
        placement,
        on_toggle,
        on_pick,
        on_close,
        layer,
    )
}

#[allow(clippy::too_many_arguments)]
fn build_prism_select<S: 'static>(
    theme: &HacTheme,
    key: impl Into<String>,
    aria_label: impl Into<String>,
    options: &[PrismSelectOption],
    selected_value: &str,
    open: bool,
    pill: bool,
    surface_card: bool,
    placement: Placement,
    on_toggle: impl Fn(&mut S) + 'static,
    on_pick: impl Fn(&mut S, &str) + Clone + 'static,
    on_close: impl Fn(&mut S) + Clone + 'static,
    layer: &mut Vec<El>,
) -> El {
    let t = &theme.tokens;
    let key_str = key.into();
    let aria_str = aria_label.into();
    let current_label = options
        .iter()
        .find(|o| o.value == selected_value)
        .or_else(|| options.first())
        .map(|o| o.label.as_str())
        .unwrap_or("");

    let chevron_color = if open { t.primary } else { t.text_muted };

    let mut trigger = row()
        .key(key_str.clone())
        .role("combobox")
        .label(aria_str)
        .focusable(true)
        .cursor(Cursor::Pointer)
        .center_y()
        .justify_between()
        .gap(8.0)
        .hover_fill(t.hover)
        .press_fill(t.pressed)
        .on_press(on_toggle)
        .child(flag_text_inline(
            theme,
            current_label,
            if pill {
                theme.ty.caption_medium
            } else {
                theme.ty.body
            },
            t.text,
            15.0,
            10.0,
        ))
        .child(hac_icon(HacGlyph::ChevronDown, 13.0, chevron_color, false));

    trigger = if pill {
        trigger
            .h(36.0)
            .px(14.0)
            .radius(t.radii.pill)
            .fill(t.card)
            .border(1.0, t.card_border)
    } else if surface_card {
        trigger
            .h(40.0)
            .min_w(148.0)
            .px(14.0)
            .radius(14.0)
            .continuous_corners()
            .fill(t.card)
            .border(
                if open { 1.3 } else { 1.0 },
                if open { t.primary } else { t.divider },
            )
    } else {
        trigger
            .h(40.0)
            .min_w(148.0)
            .px(14.0)
            .radius(14.0)
            .continuous_corners()
            .fill(t.block)
            .border(1.3, if open { t.primary } else { Color::TRANSPARENT })
    };

    if open {
        let items: Vec<PrismMenuItem<S>> = options
            .iter()
            .enumerate()
            .map(|(idx, opt)| {
                let val = opt.value.clone();
                let pick = on_pick.clone();
                PrismMenuItem::new(
                    format!("{key_str}-opt-{idx}"),
                    opt.label.clone(),
                    move |s| {
                        pick(s, &val);
                    },
                )
                .selected(opt.value == selected_value)
            })
            .collect();
        prism_popover_menu(theme, &key_str, true, placement, items, on_close, layer);
    }

    trigger
}
