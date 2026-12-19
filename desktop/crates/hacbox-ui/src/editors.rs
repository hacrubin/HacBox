//! Form, editor, filter, modal, alert, and tabular primitives built on `rune` and `rune-kit`
//! for HacBox Desktop's 13 full screens and modal editors.

use rune::{Color, Cursor, El, IntoPressHandler, TextEdit, Tx, col, el, row, spacer, text};
use rune_kit::{
    Callout, CalloutVariant, Collapsible, ControlSize, Dialog, SegmentedControl, TextArea,
    TextInput,
};

use crate::theme::HacTheme;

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

    let mut input = TextInput::new(edit)
        .label(spec.label)
        .placeholder(spec.placeholder)
        .width(None)
        .large()
        .invalid(invalid)
        .on_edit(on_edit);

    if spec.mono {
        input = input.text_style(theme.kit.ty.mono);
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

    let mut field = col().key(spec.key).w_full().gap(5.0);
    if !spec.label.trim().is_empty() {
        field = field.child(
            text(spec.label.to_owned())
                .font(theme.kit.ty.small_medium)
                .color(if invalid { t.red } else { t.text_muted })
                .single_line(),
        );
    }
    field = field.child(input.build(&theme.kit));

    if let Some(err) = spec.error.filter(|s| !s.trim().is_empty()) {
        field = field.child(
            text(err.to_owned())
                .font(theme.kit.ty.small)
                .color(t.red)
                .wrap()
                .w_full(),
        );
    } else if let Some(hint) = spec.hint.filter(|s| !s.trim().is_empty()) {
        field = field.child(
            text(hint.to_owned())
                .font(theme.kit.ty.small)
                .color(t.text_faint)
                .wrap()
                .w_full(),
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

    let area = TextArea::new(edit)
        .label(label.clone())
        .placeholder(placeholder)
        .width(None)
        .rows(rows.max(2))
        .return_inserts_newline(true)
        .on_edit(on_edit)
        .build(&theme.kit);

    let mut field = col().key(key).w_full().gap(5.0);
    if !label.trim().is_empty() {
        field = field.child(
            text(label)
                .font(theme.kit.ty.small_medium)
                .color(t.text_muted)
                .single_line(),
        );
    }
    field = field.child(area);
    if let Some(h) = hint.filter(|s| !s.trim().is_empty()) {
        field = field.child(
            text(h.to_owned())
                .font(theme.kit.ty.small)
                .color(t.text_faint)
                .wrap()
                .w_full(),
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
    let border = if active {
        t.primary_border
    } else {
        t.card_border
    };

    let mut chip = row()
        .key(key.into())
        .role("button")
        .label(label_str.clone())
        .a11y_selected(active)
        .focusable(true)
        .cursor(Cursor::Pointer)
        .px(11.0)
        .py(5.0)
        .gap(6.0)
        .center_y()
        .radius(t.radii.pill)
        .fill(bg)
        .border(1.0, border)
        .hover_fill(if active { t.primary_soft } else { t.hover })
        .on_press(on_press)
        .child(
            text(label_str)
                .font(if active {
                    theme.kit.ty.small_medium
                } else {
                    theme.kit.ty.small
                })
                .color(fg)
                .single_line(),
        );

    if let Some(n) = count {
        chip = chip.child(
            text(n.to_string())
                .font(theme.kit.ty.mono)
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

/// Prism search bar backed by `rune_kit::TextInput` with built-in clear button.
pub fn search_bar<S: 'static>(
    theme: &HacTheme,
    key: impl Into<String>,
    placeholder: impl Into<String>,
    edit: &TextEdit,
    on_edit: impl for<'a> Fn(&'a mut S) -> &'a mut TextEdit + 'static,
) -> El {
    let key = key.into();
    let ph = placeholder.into();
    let leading = text("⌕")
        .font(theme.kit.ty.ui)
        .color(theme.tokens.text_faint)
        .single_line();

    TextInput::new(edit)
        .label(ph.clone())
        .placeholder(ph)
        .leading(leading)
        .width(None)
        .large()
        .clear_button()
        .on_edit(on_edit)
        .build(&theme.kit)
        .key(key)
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
    let value_font = if mono {
        theme.kit.ty.mono
    } else {
        theme.kit.ty.ui
    };

    let mut right = row().center_y().gap(8.0).child(
        text(value.into())
            .font(value_font)
            .color(t.text)
            .single_line(),
    );
    if let Some(tail) = trailing {
        right = right.child(tail);
    }

    row()
        .w_full()
        .min_h(34.0)
        .px(10.0)
        .py(6.0)
        .gap(12.0)
        .center_y()
        .justify_between()
        .child(
            text(label.into())
                .font(theme.kit.ty.small_medium)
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

/// Inline alert banner (`Info`, `Warning`, `Danger`, `Success`) backed by `rune_kit::Callout`.
pub fn inline_alert_banner(
    theme: &HacTheme,
    tone: AlertTone,
    title: Option<&str>,
    description: impl Into<String>,
    action: Option<El>,
) -> El {
    let variant = match tone {
        AlertTone::Info => CalloutVariant::Info,
        AlertTone::Warning => CalloutVariant::Warning,
        AlertTone::Danger => CalloutVariant::Danger,
        AlertTone::Success => CalloutVariant::Success,
    };

    let mut callout = Callout::new().variant(variant).description(description);
    if let Some(t) = title.filter(|s| !s.trim().is_empty()) {
        callout = callout.title(t);
    }
    if let Some(act) = action {
        callout = callout.action(act);
    }
    if matches!(tone, AlertTone::Danger) {
        callout = callout.role("alert");
    }
    callout.build(&theme.kit)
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
        let mut cell = row().center_y().min_w(0.0);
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
                .font(theme.kit.ty.small_medium)
                .color(t.text_muted)
                .single_line(),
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
        let mut slot = row().center_y().min_w(0.0);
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
        let mut slot = row().center_y().min_w(0.0);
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
