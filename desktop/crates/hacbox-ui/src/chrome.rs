//! Frameless Custom TitleBar, 4 / 4+1 Electron Prism Sidebar, Tools Sub-page Back Header,
//! Split Master-Detail Workspace, and Window Chrome Shell (1:1 port of `TitleBar.tsx`,
//! `Sidebar.tsx`, and `PrismLayout.tsx`).
//!
//! Designed for `App::titlebar(Titlebar::new(58.0).controls(false).own_frame(true))` under
//! `CpuFirst::Only`: zero native white titlebar chrome, native OS drag (`El::window_drag()`),
//! double-click maximize, Aero Snap / Linux CSD edges, and crisp rounded vector caption controls.

use rune::{
    Color, Cursor, El, IntoPressHandler, ScrollFade, ScrollSpec, Tx, col, el, row, spacer, text,
};

use crate::flags::flag_text_inline;
use crate::i18n::UiStrings;
use crate::icons::{HacGlyph, hac_icon, hacbox_app_icon};
use crate::theme::HacTheme;
use crate::widgets::{StatusTone, prism_top_icon_button, pulsing_status_dot};

/// Recommended Electron Prism titlebar height in logical points (`58pt`).
pub const PRISM_TITLEBAR_HEIGHT: f32 = 58.0;
/// Expanded sidebar width (`206pt`, matches `Sidebar.tsx`).
pub const PRISM_SIDEBAR_EXPANDED_WIDTH: f32 = 206.0;
/// Collapsed icon-rail sidebar width (`68pt`, matches `Sidebar.tsx`).
pub const PRISM_SIDEBAR_COLLAPSED_WIDTH: f32 = 68.0;
/// Viewport width below which the sidebar auto-folds to icon rail (`780pt`).
pub const PRISM_SIDEBAR_FOLD_BREAKPOINT: f32 = 780.0;
/// Stage width above which Tools switches to side-by-side Master-Detail split (`820pt`).
pub const PRISM_TOOLS_SPLIT_BREAKPOINT: f32 = 820.0;

/// Top-level navigation destinations for HacBox Desktop's clean 4+1 Electron Sidebar.
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq, Hash)]
pub enum PrimaryNavItem {
    #[default]
    Dashboard,
    Proxies,
    Profiles,
    Tools,
    Settings,
}

impl PrimaryNavItem {
    /// The 4 primary top destinations (`Dashboard`, `Proxies`, `Profiles`, `Tools`).
    pub const PRIMARY: [PrimaryNavItem; 4] =
        [Self::Dashboard, Self::Proxies, Self::Profiles, Self::Tools];

    /// All 5 destinations (`4` primary + bottom `Settings` shortcut).
    pub const ALL: [PrimaryNavItem; 5] = [
        Self::Dashboard,
        Self::Proxies,
        Self::Profiles,
        Self::Tools,
        Self::Settings,
    ];

    pub const fn key(self) -> &'static str {
        match self {
            Self::Dashboard => "nav-dashboard",
            Self::Proxies => "nav-proxies",
            Self::Profiles => "nav-profiles",
            Self::Tools => "nav-tools",
            Self::Settings => "nav-settings",
        }
    }

    pub const fn glyph(self) -> HacGlyph {
        match self {
            Self::Dashboard => HacGlyph::Dashboard,
            Self::Proxies => HacGlyph::Proxies,
            Self::Profiles => HacGlyph::Profiles,
            Self::Tools => HacGlyph::Tools,
            Self::Settings => HacGlyph::Settings,
        }
    }

    pub fn label(self, strings: &UiStrings) -> &'static str {
        match self {
            Self::Dashboard => strings.nav_dashboard,
            Self::Proxies => strings.nav_proxies,
            Self::Profiles => strings.nav_profiles,
            Self::Tools => strings.nav_tools,
            Self::Settings => strings.nav_settings,
        }
    }
}

/// Visual state of the collapsible desktop sidebar (`Sidebar.tsx`).
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq, Hash)]
pub enum SidebarMode {
    #[default]
    Expanded,
    Collapsed,
    Hidden,
}

impl SidebarMode {
    pub const fn width(self) -> f32 {
        match self {
            Self::Expanded => PRISM_SIDEBAR_EXPANDED_WIDTH,
            Self::Collapsed => PRISM_SIDEBAR_COLLAPSED_WIDTH,
            Self::Hidden => 0.0,
        }
    }

    pub const fn is_collapsed(self) -> bool {
        matches!(self, Self::Collapsed)
    }

    pub const fn is_hidden(self) -> bool {
        matches!(self, Self::Hidden)
    }

    /// Cycles Expanded -> Collapsed -> Hidden -> Expanded (matching `Ctrl+B` in `Sidebar.tsx`).
    pub const fn cycle(self) -> Self {
        match self {
            Self::Expanded => Self::Collapsed,
            Self::Collapsed => Self::Hidden,
            Self::Hidden => Self::Expanded,
        }
    }
}

/// Live runtime telemetry displayed in the calm `--hb-sidebar-well` footer card.
#[derive(Clone, Copy, Debug)]
pub struct SidebarStatusSnapshot<'a> {
    pub is_running: bool,
    pub is_busy: bool,
    /// Headline inside status card (e.g. active profile name, `"Connected"`, `"Disconnected"`).
    pub headline: &'a str,
    /// Intake label (e.g. `"TUN"`, `"WinBridge"`, `"System Proxy"`).
    pub intake_label: &'a str,
    /// Outbound mode short label (e.g. `"Rule"`, `"Global"`, `"Direct"`).
    pub mode_label: &'a str,
    /// Tone for intake sublabel (use `Warning` / `Danger` for WinBridge recovery/error).
    pub intake_tone: StatusTone,
    /// Formatted live download speed (e.g. `"1.24 MB/s"`).
    pub down_speed: &'a str,
    /// Formatted live upload speed (e.g. `"128 KB/s"`).
    pub up_speed: &'a str,
    /// Optional [`rune::LiveText`] binding for zero-rebuild 1s download speed ticks.
    pub down_speed_live: Option<&'a rune::LiveText>,
    /// Optional [`rune::LiveText`] binding for zero-rebuild 1s upload speed ticks.
    pub up_speed_live: Option<&'a rune::LiveText>,
    /// Optional compact version tag shown beneath the status card (e.g. `"v0.3.0"`).
    pub version_label: Option<&'a str>,
}

/// Configuration for [`prism_sidebar`].
pub struct PrismSidebarSpec<'a> {
    pub active: PrimaryNavItem,
    pub mode: SidebarMode,
    /// Top padding inset (e.g. `44.0` on macOS for traffic lights, `15.0` on Windows/Linux).
    pub top_inset: f32,
    /// Show the pinned bottom `Settings` destination (`true` = 4+1 sidebar, `false` = strict 4-item).
    pub show_settings_shortcut: bool,
    pub strings: &'a UiStrings,
    pub status: SidebarStatusSnapshot<'a>,
}

/// Renders HacBox Desktop's borderless, collapsible Electron Prism Sidebar (`Sidebar.tsx`):
/// - Seamless `--hb-sidebar` surface (`#EBEDF3` / `#111113` / `#080809`) with right `1pt` hairline
/// - Draggable brand header with `28×28` [`hacbox_app_icon`] + `"HacBox"` + collapse toggle
/// - 4 primary destinations (`Dashboard`, `Proxies`, `Profiles`, `Tools`) with active tinted pill
///   and filled `HacGlyph` icons
/// - Pinned bottom `Settings` destination (when `show_settings_shortcut` is `true`)
/// - Calm `--hb-sidebar-well` telemetry card (pulsing dot, profile/status, intake/mode, inline
///   Play/Stop circle toggle, live `↓`/`↑` tabular speed, optional version label)
pub fn prism_sidebar<S: 'static>(
    theme: &HacTheme,
    spec: &PrismSidebarSpec<'_>,
    on_select: impl Fn(&mut S, PrimaryNavItem) + Clone + 'static,
    on_toggle_collapse: impl Fn(&mut S) + 'static,
    on_toggle_core: impl Fn(&mut S) + 'static,
) -> El {
    if spec.mode.is_hidden() {
        return el().key("prism-sidebar-hidden").size(0.0, 0.0);
    }

    let t = &theme.tokens;
    let folded = spec.mode.is_collapsed();
    let width = spec.mode.width();
    let pad_x = if folded { 10.0 } else { 12.0 };
    let top_pad = if spec.top_inset > 0.0 {
        spec.top_inset
    } else {
        15.0
    };

    // 1. Brand header + collapse control (draggable window band).
    let collapse_tip = match (spec.strings.locale, folded) {
        (crate::i18n::ResolvedLocale::En, false) => "Collapse Sidebar",
        (crate::i18n::ResolvedLocale::En, true) => "Hide Sidebar",
        (crate::i18n::ResolvedLocale::ZhTw, false) => "收起側欄",
        (crate::i18n::ResolvedLocale::ZhTw, true) => "隱藏側欄",
        (crate::i18n::ResolvedLocale::ZhCn, false) => "收起侧栏",
        (crate::i18n::ResolvedLocale::ZhCn, true) => "隐藏侧栏",
    };
    let collapse_btn = el()
        .key("sidebar-collapse-btn")
        .role("button")
        .label(collapse_tip)
        .help(collapse_tip)
        .focusable(true)
        .cursor(Cursor::Pointer)
        .no_window_drag()
        .size(28.0, 28.0)
        .radius(8.0)
        .continuous_corners()
        .center()
        .hover_fill(t.hover)
        .press_fill(t.pressed)
        .on_press(on_toggle_collapse)
        .child(hac_icon(HacGlyph::Sidebar, 16.0, t.text_muted, false));

    let brand_header = if folded {
        col()
            .w_full()
            .pb(20.0)
            .gap(10.0)
            .items_center()
            .window_drag()
            .child(hacbox_app_icon(theme, 28.0))
            .child(collapse_btn)
    } else {
        row()
            .w_full()
            .px(8.0)
            .pb(20.0)
            .gap(8.0)
            .center_y()
            .justify_between()
            .window_drag()
            .child(
                row()
                    .center_y()
                    .gap(10.0)
                    .min_w(0.0)
                    .child(hacbox_app_icon(theme, 28.0))
                    .child(
                        text("HacBox")
                            .font(theme.ty.card_title)
                            .color(t.text)
                            .single_line(),
                    ),
            )
            .child(collapse_btn)
    };

    // Helper for rendering one sidebar nav item button.
    let render_nav_btn = |item: PrimaryNavItem| {
        let selected = spec.active == item;
        let cb = on_select.clone();
        let label = item.label(spec.strings);
        let fg = if selected { t.primary } else { t.text_muted };
        let fill = if selected {
            t.primary_soft
        } else {
            Color::TRANSPARENT
        };

        let mut btn = row()
            .key(item.key())
            .role("tab")
            .label(label)
            .a11y_selected(selected)
            .focusable(true)
            .cursor(Cursor::Pointer)
            .w_full()
            .h(42.0)
            .radius(14.0)
            .continuous_corners()
            .fill(fill)
            .hover_fill(if selected {
                t.primary_soft
            } else {
                t.sidebar_well
            })
            .press_fill(t.pressed)
            .center_y()
            .on_press(move |s: &mut S| cb(s, item));

        if folded {
            btn =
                btn.help(label)
                    .justify_center()
                    .child(hac_icon(item.glyph(), 18.0, fg, selected));
        } else {
            btn = btn
                .px(12.0)
                .gap(12.0)
                .child(hac_icon(item.glyph(), 18.0, fg, selected))
                .child(
                    text(label)
                        .font(if selected {
                            theme.ty.nav_active
                        } else {
                            theme.ty.nav
                        })
                        .color(fg)
                        .single_line()
                        .grow(1.0)
                        .shrink(),
                );
        }
        btn
    };

    // 2. Primary 4 navigation destinations.
    let mut primary_nav = col().w_full().gap(4.0);
    for item in PrimaryNavItem::PRIMARY {
        primary_nav = primary_nav.child(render_nav_btn(item));
    }

    let top_section = col().w_full().child(brand_header).child(primary_nav);

    // 3. Bottom pinned Settings + calm Prism status telemetry well.
    let st = &spec.status;
    let dot_color = if st.is_running {
        t.primary
    } else if st.is_busy {
        t.amber
    } else {
        t.text_faint
    };

    let intake_color = match st.intake_tone {
        StatusTone::Danger => t.red,
        StatusTone::Warning => t.amber,
        StatusTone::Success | StatusTone::Accent | StatusTone::Info | StatusTone::Neutral => {
            t.text_faint
        }
    };

    let play_stop_glyph = if st.is_running {
        HacGlyph::Stop
    } else {
        HacGlyph::Play
    };
    let toggle_bg = if st.is_running {
        t.primary.alpha(0.14)
    } else {
        t.primary
    };
    let toggle_fg = if st.is_running {
        t.primary
    } else {
        t.on_primary
    };

    let status_footer = if folded {
        let mut btn = el()
            .key("sidebar-quick-toggle")
            .role("button")
            .label(if st.is_running { "Stop" } else { "Start" })
            .size(36.0, 36.0)
            .radius(18.0)
            .fill(toggle_bg)
            .center()
            .child(hac_icon(play_stop_glyph, 13.0, toggle_fg, true));
        if st.is_busy {
            btn = btn.disabled(true).opacity(0.5);
        } else {
            btn = btn
                .focusable(true)
                .cursor(Cursor::Pointer)
                .hover_brightness(0.92)
                .on_press(on_toggle_core);
        }
        col().w_full().items_center().child(btn)
    } else {
        let mut toggle_btn = el()
            .key("sidebar-quick-toggle")
            .role("button")
            .label(if st.is_running { "Stop" } else { "Start" })
            .size(28.0, 28.0)
            .radius(14.0)
            .fill(toggle_bg)
            .center()
            .child(hac_icon(play_stop_glyph, 11.0, toggle_fg, true));
        if st.is_busy {
            toggle_btn = toggle_btn.disabled(true).opacity(0.5);
        } else {
            toggle_btn = toggle_btn
                .focusable(true)
                .cursor(Cursor::Pointer)
                .hover_brightness(0.92)
                .on_press(on_toggle_core);
        }

        let top_row = row()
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
                    .gap(8.0)
                    .child(pulsing_status_dot(dot_color, st.is_running))
                    .child(
                        col()
                            .grow(1.0)
                            .shrink()
                            .min_w(0.0)
                            .gap(2.0)
                            .child(flag_text_inline(
                                theme,
                                st.headline,
                                theme.ty.caption_medium,
                                t.text,
                                15.0,
                                10.0,
                            ))
                            .child(
                                row()
                                    .w_full()
                                    .center_y()
                                    .gap(6.0)
                                    .child(
                                        text(st.intake_label.to_owned())
                                            .font(theme.ty.badge)
                                            .color(intake_color)
                                            .truncate(),
                                    )
                                    .child(
                                        text(st.mode_label.to_owned())
                                            .font(theme.ty.badge)
                                            .color(t.text_faint)
                                            .truncate(),
                                    ),
                            ),
                    ),
            )
            .child(toggle_btn);

        let speed_row = row()
            .w_full()
            .center_y()
            .justify_between()
            .gap(6.0)
            .child(
                row()
                    .center_y()
                    .gap(3.0)
                    .child(hac_icon(
                        HacGlyph::ArrowDown,
                        10.0,
                        if st.is_running {
                            t.primary
                        } else {
                            t.text_faint
                        },
                        false,
                    ))
                    .child({
                        let mut el_down = text(st.down_speed.to_owned())
                            .font(theme.ty.mono_sm)
                            .color(if st.is_running {
                                t.primary
                            } else {
                                t.text_faint
                            })
                            .single_line();
                        if let Some(live) = st.down_speed_live {
                            el_down = el_down.live_text_reflow(live);
                        }
                        el_down
                    }),
            )
            .child(
                row()
                    .center_y()
                    .gap(3.0)
                    .child(hac_icon(HacGlyph::ArrowUp, 10.0, t.text_faint, false))
                    .child({
                        let mut el_up = text(st.up_speed.to_owned())
                            .font(theme.ty.mono_sm)
                            .color(t.text_faint)
                            .single_line();
                        if let Some(live) = st.up_speed_live {
                            el_up = el_up.live_text_reflow(live);
                        }
                        el_up
                    }),
            );

        let mut well = col()
            .w_full()
            .px(12.0)
            .py(10.0)
            .gap(8.0)
            .radius(16.0)
            .continuous_corners()
            .fill(t.sidebar_well)
            .child(top_row)
            .child(speed_row);

        if let Some(ver) = st.version_label.filter(|v| !v.trim().is_empty()) {
            well = well.child(
                row()
                    .w_full()
                    .justify_between()
                    .center_y()
                    .child(
                        text("HacBox")
                            .font(theme.ty.badge)
                            .color(t.text_faint)
                            .single_line(),
                    )
                    .child(
                        text(ver.to_owned())
                            .font(theme.ty.mono_sm)
                            .color(t.text_faint)
                            .single_line(),
                    ),
            );
        }

        well
    };

    let mut bottom_section = col().w_full().gap(8.0);
    if spec.show_settings_shortcut {
        bottom_section = bottom_section.child(render_nav_btn(PrimaryNavItem::Settings));
    }
    bottom_section = bottom_section.child(status_footer);

    col()
        .key("prism-sidebar")
        .w(width)
        .h_full()
        .pl(pad_x)
        .pr(pad_x)
        .pt(top_pad)
        .pb(14.0)
        .justify_between()
        .fill(t.sidebar)
        .border_sides([0.0, 1.0, 0.0, 0.0], t.divider)
        .child(top_section)
        .child(bottom_section)
}

/// Configuration for [`prism_title_bar`] (1:1 port of `TitleBar.tsx`).
pub struct PrismTitleBarSpec<'a> {
    pub title: &'a str,
    pub subtitle: Option<&'a str>,
    pub sidebar_hidden: bool,
    pub show_back: bool,
    pub show_window_controls: bool,
    pub is_maximized: bool,
    /// Horizontal page gutter (`16.0`, `24.0`, or `28.0`).
    pub gutter_x: f32,
    /// Extra leading inset (e.g. macOS traffic lights when sidebar is hidden).
    pub leading_inset: f32,
    /// Extra trailing inset when OS/Rune native caption controls are enabled instead of custom ones.
    pub trailing_inset: f32,
}

impl<'a> PrismTitleBarSpec<'a> {
    pub const fn new(title: &'a str) -> Self {
        Self {
            title,
            subtitle: None,
            sidebar_hidden: false,
            show_back: false,
            show_window_controls: !cfg!(target_os = "macos"),
            is_maximized: false,
            gutter_x: 24.0,
            leading_inset: 0.0,
            trailing_inset: 0.0,
        }
    }

    pub const fn subtitle(mut self, subtitle: &'a str) -> Self {
        self.subtitle = Some(subtitle);
        self
    }

    pub const fn sidebar_hidden(mut self, hidden: bool) -> Self {
        self.sidebar_hidden = hidden;
        self
    }

    pub const fn show_back(mut self, show_back: bool) -> Self {
        self.show_back = show_back;
        self
    }

    pub const fn show_window_controls(mut self, show: bool) -> Self {
        self.show_window_controls = show;
        self
    }

    pub const fn maximized(mut self, maximized: bool) -> Self {
        self.is_maximized = maximized;
        self
    }

    pub const fn gutter_x(mut self, gutter_x: f32) -> Self {
        self.gutter_x = gutter_x;
        self
    }

    pub const fn leading_inset(mut self, inset: f32) -> Self {
        self.leading_inset = inset;
        self
    }

    pub const fn trailing_inset(mut self, inset: f32) -> Self {
        self.trailing_inset = inset;
        self
    }
}

/// Renders the frameless custom Electron Prism TitleBar (`58pt` tall, `.window_drag()`,
/// crisp Win/Linux `36×32` `rounded-[12px]` vector caption buttons calling `tx.minimize()`,
/// `tx.toggle_maximized()`, and `on_close` / `tx.close_window()`).
pub fn prism_title_bar<S: 'static>(
    theme: &HacTheme,
    spec: &PrismTitleBarSpec<'_>,
    actions: Vec<El>,
    on_reveal_sidebar: Option<impl Fn(&mut S) + 'static>,
    on_back: Option<impl Fn(&mut S) + 'static>,
    on_close: Option<impl Fn(&mut S, &mut Tx) + 'static>,
) -> El {
    let t = &theme.tokens;
    let left_pad = spec.gutter_x.max(spec.leading_inset);
    let right_pad = if spec.show_window_controls {
        12.0
    } else {
        spec.gutter_x.max(spec.trailing_inset)
    };

    let mut left_group = row()
        .key("prism-titlebar-left")
        .grow(1.0)
        .shrink()
        .min_w(0.0)
        .center_y()
        .gap(10.0);

    if spec.sidebar_hidden
        && let Some(reveal) = on_reveal_sidebar
    {
        left_group = left_group.child(
            el().key("prism-titlebar-reveal-wrap")
                .no_window_drag()
                .child(prism_top_icon_button(
                    theme,
                    "titlebar-reveal-sidebar",
                    HacGlyph::Sidebar,
                    "Show Sidebar",
                    false,
                    false,
                    reveal,
                )),
        );
    }

    if spec.show_back
        && let Some(back) = on_back
    {
        left_group = left_group.child(el().key("prism-titlebar-back-wrap").no_window_drag().child(
            prism_top_icon_button(
                theme,
                "titlebar-back-btn",
                HacGlyph::Back,
                "Back",
                false,
                false,
                back,
            ),
        ));
    }

    let mut title_row = row()
        .key("prism-titlebar-title")
        .grow(1.0)
        .shrink()
        .min_w(0.0)
        .center_y()
        .gap(10.0)
        .child(
            text(spec.title.to_owned())
                .key("prism-titlebar-heading")
                .font(theme.ty.page_title)
                .color(t.text)
                .single_line(),
        );
    if let Some(sub) = spec.subtitle.filter(|s| !s.trim().is_empty()) {
        title_row = title_row.child(
            text(sub.to_owned())
                .key("prism-titlebar-subtitle")
                .font(theme.ty.caption)
                .color(t.text_muted)
                .single_line()
                .shrink(),
        );
    }
    left_group = left_group.child(title_row);

    let mut bar = row()
        .key("prism-titlebar")
        .w_full()
        .h(PRISM_TITLEBAR_HEIGHT)
        .shrink_by(0.0)
        .pl(left_pad)
        .pr(right_pad)
        .pt(4.0)
        .center_y()
        .gap(12.0)
        .window_drag()
        .child(left_group);

    if !actions.is_empty() {
        bar = bar.child(
            row()
                .key("prism-titlebar-actions")
                .no_window_drag()
                .center_y()
                .gap(8.0)
                .children(actions),
        );
    }

    if spec.show_window_controls {
        bar = bar.child(
            window_caption_controls(theme, spec.is_maximized, on_close)
                .key("prism-titlebar-window-controls"),
        );
    }

    bar
}

fn window_caption_controls<S: 'static>(
    theme: &HacTheme,
    is_maximized: bool,
    on_close: Option<impl Fn(&mut S, &mut Tx) + 'static>,
) -> El {
    let t = &theme.tokens;
    let cap_hover = if theme.is_dark() {
        Color::WHITE.alpha(0.08)
    } else {
        Color::BLACK.alpha(0.06)
    };

    let min_btn = el()
        .key("win-ctrl-minimize")
        .role("button")
        .label("Minimize")
        .focusable(true)
        .cursor(Cursor::Pointer)
        .size(36.0, 32.0)
        .radius(12.0)
        .continuous_corners()
        .hover_fill(cap_hover)
        .press_fill(t.pressed)
        .center()
        .on_press(|_: &mut S, tx: &mut Tx| tx.minimize())
        .child(hac_icon(HacGlyph::WinMinimize, 11.0, t.text_muted, false));

    let max_glyph = if is_maximized {
        HacGlyph::WinRestore
    } else {
        HacGlyph::WinMaximize
    };
    let max_btn = el()
        .key("win-ctrl-maximize")
        .role("button")
        .label(if is_maximized { "Restore" } else { "Maximize" })
        .focusable(true)
        .cursor(Cursor::Pointer)
        .size(36.0, 32.0)
        .radius(12.0)
        .continuous_corners()
        .hover_fill(cap_hover)
        .press_fill(t.pressed)
        .center()
        .on_press(|_: &mut S, tx: &mut Tx| tx.toggle_maximized())
        .child(hac_icon(max_glyph, 11.0, t.text_muted, false));

    let close_red = Color::srgb(0xFF3B30);
    let close_icon =
        hac_icon(HacGlyph::WinClose, 13.0, t.text_muted, false).group_color(Color::WHITE);

    let mut close_btn = el()
        .key("win-ctrl-close")
        .role("button")
        .label("Close")
        .focusable(true)
        .cursor(Cursor::Pointer)
        .size(36.0, 32.0)
        .radius(12.0)
        .continuous_corners()
        .hover_group()
        .hover_fill(close_red)
        .press_fill(close_red.alpha(0.85))
        .center()
        .child(close_icon);

    if let Some(close_cb) = on_close {
        close_btn = close_btn.on_press(close_cb);
    } else {
        close_btn = close_btn.on_press(|_: &mut S, tx: &mut Tx| tx.close_window());
    }

    row()
        .key("win-caption-controls")
        .no_window_drag()
        .pl(6.0)
        .center_y()
        .gap(2.0)
        .child(min_btn)
        .child(max_btn)
        .child(close_btn)
}

/// Crisp Tools Sub-page breadcrumb back header (`← Tools / Subpage Title`) with circular
/// vector Back button, muted parent crumb, bold subpage title, optional subtitle, and trailing actions.
pub fn tools_back_header<M>(
    theme: &HacTheme,
    parent_label: impl Into<String>,
    subpage_title: impl Into<String>,
    subtitle: Option<&str>,
    back_key: impl Into<String>,
    on_back: impl IntoPressHandler<M>,
    actions: Vec<El>,
) -> El {
    let t = &theme.tokens;
    let parent_str = parent_label.into();
    let title_str = subpage_title.into();

    let back_btn = prism_top_icon_button(
        theme,
        back_key,
        HacGlyph::Back,
        format!("Back to {parent_str}"),
        false,
        false,
        on_back,
    );

    let mut breadcrumb = row()
        .center_y()
        .gap(8.0)
        .min_w(0.0)
        .child(
            text(parent_str)
                .font(theme.ty.section_title)
                .color(t.text_muted)
                .single_line(),
        )
        .child(hac_icon(HacGlyph::ChevronRight, 13.0, t.text_faint, false))
        .child(
            text(title_str)
                .font(theme.ty.dialog_title)
                .color(t.text)
                .single_line()
                .shrink(),
        );

    if let Some(sub) = subtitle.filter(|s| !s.trim().is_empty()) {
        breadcrumb = breadcrumb.child(
            text(sub.to_owned())
                .font(theme.ty.caption)
                .color(t.text_muted)
                .single_line()
                .shrink(),
        );
    }

    let mut hdr = row()
        .w_full()
        .center_y()
        .gap(10.0)
        .pb(12.0)
        .child(back_btn)
        .child(breadcrumb.grow(1.0).shrink());

    if !actions.is_empty() {
        hdr = hdr
            .child(spacer())
            .child(row().center_y().gap(8.0).children(actions));
    }

    hdr
}

/// Computes the effective horizontal width available to the active Detail Stage inside
/// [`prism_split_workspace`] (or full stage width minus horizontal gutters when narrow).
pub fn prism_split_detail_width(stage_width: f32, gutter_x: f32) -> f32 {
    let inner = (stage_width.min(1600.0) - 2.0 * gutter_x).max(320.0);
    if stage_width >= PRISM_TOOLS_SPLIT_BREAKPOINT {
        let master_w = if stage_width >= 1220.0 { 310.0 } else { 286.0 };
        (inner - master_w - 22.0).max(320.0)
    } else {
        inner
    }
}

/// Pure-typography embedded detail stage header matching Electron `PrismLayout.tsx:222-242`
/// (`17pt` bold title + optional muted baseline subtitle + trailing actions; zero tinted icon box).
pub fn prism_embedded_header(
    theme: &HacTheme,
    title: impl Into<String>,
    subtitle: Option<&str>,
    actions: Vec<El>,
) -> El {
    let t = &theme.tokens;
    let mut left = row()
        .grow(1.0)
        .shrink()
        .min_w(0.0)
        .center_y()
        .gap(10.0)
        .child(
            text(title.into())
                .font(theme.ty.dialog_title)
                .color(t.text)
                .single_line(),
        );
    if let Some(sub) = subtitle.filter(|s| !s.trim().is_empty()) {
        left = left.child(
            text(sub.to_owned())
                .font(theme.ty.caption)
                .color(t.text_muted)
                .single_line()
                .shrink(),
        );
    }

    let mut hdr = row()
        .w_full()
        .min_h(28.0)
        .shrink_by(0.0)
        .flex_wrap()
        .center_y()
        .justify_between()
        .gap(10.0)
        .pb(4.0)
        .child(left);
    if !actions.is_empty() {
        hdr = hdr.child(row().center_y().flex_wrap().gap(8.0).children(actions));
    }
    hdr
}

/// Adaptive Master-Detail workspace matching Electron `PrismSplitWorkspace` (`ToolsPage.tsx`):
/// - When `stage_width >= PRISM_TOOLS_SPLIT_BREAKPOINT` (`820pt`): side-by-side Master Rail
///   (`286pt`, or `310pt` on `>= 1220pt` wide stages) + live embedded Detail stage.
/// - When narrow: centered single-column Master Hub (`max_w: 576pt`).
pub fn prism_split_workspace(stage_width: f32, master: El, detail: El) -> El {
    if stage_width < PRISM_TOOLS_SPLIT_BREAKPOINT {
        return row().w_full().h_full().min_h(0.0).justify_center().child(
            col()
                .w_full()
                .max_w(576.0)
                .h_full()
                .min_h(0.0)
                .child(master),
        );
    }

    let master_w = if stage_width >= 1220.0 { 310.0 } else { 286.0 };
    row()
        .w_full()
        .h_full()
        .min_h(0.0)
        .gap(22.0)
        .child(col().w(master_w).h_full().min_h(0.0).child(master))
        .child(
            col()
                .grow(1.0)
                .shrink()
                .min_w(0.0)
                .h_full()
                .min_h(0.0)
                .child(detail),
        )
}

/// Adaptive top-only scroll feather:
/// - When `is_gpu` is `true` (active hardware GPU), adds progressive Gaussian edge blur
///   (`ScrollFade::blur(8.0)`, zero allocation at `scrollTop == 0`, skips blur under OS
///   Reduced Transparency).
/// - When `is_gpu` is `false` (CPU Frame 1 or CPU-only mode), stays 100% pure-CPU alpha
///   feather (`0 NeedsGpu`).
pub fn prism_top_scroll_fade_for(is_gpu: bool) -> ScrollFade {
    let base = ScrollFade::feather(24.0);
    let styled = if is_gpu { base.blur(8.0) } else { base };
    styled.with_end(ScrollFade::strength(0.0))
}

/// Pure-CPU progressive top-only scroll feather (`CpuFirst::Only`, 0 `NeedsGpu`).
/// Zero fade (`0px`) at `scrollTop == 0`, ramping linearly with scroll distance up to `24pt`.
pub fn prism_top_scroll_fade() -> ScrollFade {
    prism_top_scroll_fade_for(false)
}

/// Adaptive top+bottom scroll feather for scrollable modal dialog bodies:
/// - When `is_gpu` is `true`, adds subtle progressive Gaussian blur (`sigma = 5.0`).
/// - When `is_gpu` is `false`, stays 100% pure-CPU alpha feather (`0 NeedsGpu`).
pub fn prism_modal_scroll_fade_for(is_gpu: bool) -> ScrollFade {
    let base = ScrollFade::feather(14.0);
    if is_gpu { base.blur(5.0) } else { base }
}

/// Pure-CPU subtle top+bottom scroll feather for scrollable modal dialog bodies
/// (`CpuFirst::Only`, 0 `NeedsGpu`). Zero washout at `scrollTop == 0`.
pub fn prism_modal_scroll_fade() -> ScrollFade {
    prism_modal_scroll_fade_for(false)
}

/// Pins optional `header` and `toolbar` strictly ABOVE a `.scroll_fade(...)` viewport so
/// titles/controls NEVER shrink or overlap scrolled cards. Uses [`prism_top_scroll_fade_for`]
/// so hardware GPU sessions get progressive scroll blur while CPU frames stay `0 NeedsGpu`.
pub fn prism_sticky_page_for(
    header: Option<El>,
    toolbar: Option<El>,
    scroll_key: impl Into<String>,
    body: El,
    is_gpu: bool,
) -> El {
    let mut root = col().w_full().h_full().min_h(0.0).gap(8.0);
    if let Some(hdr) = header {
        root = root.child(el().w_full().shrink_by(0.0).child(hdr));
    }
    if let Some(tb) = toolbar {
        root = root.child(el().w_full().shrink_by(0.0).child(tb));
    }
    root.child(
        col()
            .key(scroll_key.into())
            .w_full()
            .h(0.0)
            .grow(1.0)
            .shrink()
            .min_h(0.0)
            .scroll(ScrollSpec::default())
            .scroll_fade(prism_top_scroll_fade_for(is_gpu))
            .child(col().w_full().pt(4.0).pb(24.0).child(body)),
    )
}

/// Pins optional `header` and `toolbar` strictly ABOVE a pure-CPU `.scroll_fade(...)`
/// viewport (`CpuFirst::Only`, 0 `NeedsGpu`) so titles/controls NEVER shrink or overlap
/// scrolled cards.
pub fn prism_sticky_page(
    header: Option<El>,
    toolbar: Option<El>,
    scroll_key: impl Into<String>,
    body: El,
) -> El {
    prism_sticky_page_for(header, toolbar, scroll_key, body, false)
}

/// Full-window Electron Prism root shell combining the left `--hb-sidebar` column and right
/// `--hb-page` stage (anchored with `.key("root")` for headless CPU PNG QA captures).
pub fn prism_window_shell(theme: &HacTheme, sidebar: El, titlebar: El, page_content: El) -> El {
    let stage = col()
        .key("prism-stage")
        .grow(1.0)
        .shrink()
        .min_w(0.0)
        .h_full()
        .fill(theme.tokens.page)
        .child(el().w_full().shrink_by(0.0).child(titlebar))
        .child(
            col()
                .h(0.0)
                .grow(1.0)
                .shrink()
                .min_w(0.0)
                .min_h(0.0)
                .w_full()
                .child(page_content),
        );

    row()
        .key("root")
        .w_full()
        .h_full()
        .fill(theme.tokens.page)
        .child(sidebar)
        .child(stage)
}
