//! Pure-Rust typed SVG vector icon catalog (`HacGlyph`), brand emblem (`hacbox_app_icon`),
//! and 23 curated offline vector App Bundle marks (`app_brand_icon`).
//!
//! Every glyph is a 1:1 port of HacBox Desktop Electron's `HacIcon.tsx` (24×24 normalized viewBox,
//! 2.15pt round-capped strokes, soft translucent background fills, and plush active filled states)
//! plus crisp frameless window chrome controls from `TitleBar.tsx`.
//!
//! Renders 100% on CPU (`CpuFirst::Only`) via `rune::icon` + `rune-svg` with zero Unicode
//! symbol icons and zero GPU initialization.

use std::collections::{HashMap, VecDeque};
use std::hash::{Hash, Hasher};
use std::sync::{LazyLock, Mutex};

use rune::{
    Color, El, Icon, Pixels, SurfaceFit, SvgRasterOptions, el, icon, svg_rgba_with_options,
};

use crate::theme::{HacTheme, PaletteId, ResolvedAppearance, color_to_hex};

/// Typed SVG vector glyph catalog (1:1 port of `HacIcon.tsx` + frameless window chrome).
#[derive(Clone, Copy, Debug, PartialEq, Eq, Hash)]
pub enum HacGlyph {
    // Primary navigation
    Dashboard,
    Proxies,
    Profiles,
    Tools,
    Settings,
    // Toolbar & common actions
    Sync,
    Add,
    Search,
    Bolt,
    Grid,
    Cols2,
    Cols3,
    List,
    More,
    Play,
    Pause,
    Stop,
    // Telemetry & diagnostics
    Speed,
    Tune,
    Traffic,
    Connections,
    Memory,
    LocalProxy,
    Logs,
    Route,
    Apps,
    // Import / file / edit
    Link,
    Clipboard,
    Folder,
    Cloud,
    Edit,
    Copy,
    Delete,
    // Navigation arrows & confirmation
    Back,
    ChevronRight,
    ChevronDown,
    Close,
    Check,
    Sort,
    Code,
    ArrowUp,
    ArrowDown,
    // Info, branding & updates
    Info,
    Help,
    Brand,
    Update,
    Download,
    Key,
    QrCode,
    Gallery,
    Sidebar,
    Monitor,
    Eye,
    EyeOff,
    Layout,
    RuleSets,
    Filter,
    Reset,
    BarChart,
    Export,
    Deduplicate,
    Tailscale,
    Mcp,
    Bell,
    Logout,
    // Frameless Windows / Linux custom titlebar caption glyphs
    WinMinimize,
    WinMaximize,
    WinRestore,
    WinClose,
}

impl HacGlyph {
    /// Complete slice of every glyph variant (useful for exhaustive tests and icon catalogs).
    pub const ALL: [HacGlyph; 69] = [
        Self::Dashboard,
        Self::Proxies,
        Self::Profiles,
        Self::Tools,
        Self::Settings,
        Self::Sync,
        Self::Add,
        Self::Search,
        Self::Bolt,
        Self::Grid,
        Self::Cols2,
        Self::Cols3,
        Self::List,
        Self::More,
        Self::Play,
        Self::Pause,
        Self::Stop,
        Self::Speed,
        Self::Tune,
        Self::Traffic,
        Self::Connections,
        Self::Memory,
        Self::LocalProxy,
        Self::Logs,
        Self::Route,
        Self::Apps,
        Self::Link,
        Self::Clipboard,
        Self::Folder,
        Self::Cloud,
        Self::Edit,
        Self::Copy,
        Self::Delete,
        Self::Back,
        Self::ChevronRight,
        Self::ChevronDown,
        Self::Close,
        Self::Check,
        Self::Sort,
        Self::Code,
        Self::ArrowUp,
        Self::ArrowDown,
        Self::Info,
        Self::Help,
        Self::Brand,
        Self::Update,
        Self::Download,
        Self::Key,
        Self::QrCode,
        Self::Gallery,
        Self::Sidebar,
        Self::Monitor,
        Self::Eye,
        Self::EyeOff,
        Self::Layout,
        Self::RuleSets,
        Self::Filter,
        Self::Reset,
        Self::BarChart,
        Self::Export,
        Self::Deduplicate,
        Self::Tailscale,
        Self::Mcp,
        Self::Bell,
        Self::Logout,
        Self::WinMinimize,
        Self::WinMaximize,
        Self::WinRestore,
        Self::WinClose,
    ];

    /// Resolves the static zero-allocation [`rune::Icon`] descriptor for idle or filled state.
    pub fn icon(self, filled: bool) -> &'static Icon {
        if filled {
            self.filled_icon()
        } else {
            self.idle_icon()
        }
    }

    fn idle_icon(self) -> &'static Icon {
        match self {
            Self::Dashboard => &IC_DASHBOARD,
            Self::Proxies => &IC_PROXIES,
            Self::Profiles => &IC_PROFILES,
            Self::Tools => &IC_TOOLS,
            Self::Settings => &IC_SETTINGS,
            Self::Sync => &IC_SYNC,
            Self::Add => &IC_ADD,
            Self::Search => &IC_SEARCH,
            Self::Bolt => &IC_BOLT,
            Self::Grid => &IC_GRID,
            Self::Cols2 => &IC_COLS2,
            Self::Cols3 => &IC_COLS3,
            Self::List => &IC_LIST,
            Self::More => &IC_MORE,
            Self::Play => &IC_PLAY,
            Self::Pause => &IC_PAUSE,
            Self::Stop => &IC_STOP,
            Self::Speed => &IC_SPEED,
            Self::Tune => &IC_TUNE,
            Self::Traffic => &IC_TRAFFIC,
            Self::Connections => &IC_CONNECTIONS,
            Self::Memory => &IC_MEMORY,
            Self::LocalProxy => &IC_LOCAL_PROXY,
            Self::Logs => &IC_LOGS,
            Self::Route => &IC_ROUTE,
            Self::Apps => &IC_APPS,
            Self::Link => &IC_LINK,
            Self::Clipboard => &IC_CLIPBOARD,
            Self::Folder => &IC_FOLDER,
            Self::Cloud => &IC_CLOUD,
            Self::Edit => &IC_EDIT,
            Self::Copy => &IC_COPY,
            Self::Delete => &IC_DELETE,
            Self::Back => &IC_BACK,
            Self::ChevronRight => &IC_CHEVRON_RIGHT,
            Self::ChevronDown => &IC_CHEVRON_DOWN,
            Self::Close => &IC_CLOSE,
            Self::Check => &IC_CHECK,
            Self::Sort => &IC_SORT,
            Self::Code => &IC_CODE,
            Self::ArrowUp => &IC_ARROW_UP,
            Self::ArrowDown => &IC_ARROW_DOWN,
            Self::Info => &IC_INFO,
            Self::Help => &IC_HELP,
            Self::Brand => &IC_BRAND,
            Self::Update => &IC_UPDATE,
            Self::Download => &IC_DOWNLOAD,
            Self::Key => &IC_KEY,
            Self::QrCode => &IC_QR_CODE,
            Self::Gallery => &IC_GALLERY,
            Self::Sidebar => &IC_SIDEBAR,
            Self::Monitor => &IC_MONITOR,
            Self::Eye => &IC_EYE,
            Self::EyeOff => &IC_EYE_OFF,
            Self::Layout => &IC_LAYOUT,
            Self::RuleSets => &IC_RULE_SETS,
            Self::Filter => &IC_FILTER,
            Self::Reset => &IC_RESET,
            Self::BarChart => &IC_BAR_CHART,
            Self::Export => &IC_EXPORT,
            Self::Deduplicate => &IC_DEDUPLICATE,
            Self::Tailscale => &IC_TAILSCALE,
            Self::Mcp => &IC_MCP,
            Self::Bell => &IC_BELL,
            Self::Logout => &IC_LOGOUT,
            Self::WinMinimize => &IC_WIN_MINIMIZE,
            Self::WinMaximize => &IC_WIN_MAXIMIZE,
            Self::WinRestore => &IC_WIN_RESTORE,
            Self::WinClose => &IC_WIN_CLOSE,
        }
    }

    fn filled_icon(self) -> &'static Icon {
        match self {
            Self::Dashboard => &IC_DASHBOARD_FILLED,
            Self::Proxies => &IC_PROXIES_FILLED,
            Self::Profiles => &IC_PROFILES_FILLED,
            Self::Tools => &IC_TOOLS_FILLED,
            Self::Settings => &IC_SETTINGS_FILLED,
            Self::Search => &IC_SEARCH_FILLED,
            Self::Folder => &IC_FOLDER_FILLED,
            Self::Cloud => &IC_CLOUD_FILLED,
            Self::Edit => &IC_EDIT_FILLED,
            Self::Info => &IC_INFO_FILLED,
            Self::Help => &IC_HELP_FILLED,
            Self::Brand => &IC_BRAND_FILLED,
            Self::Update => &IC_UPDATE_FILLED,
            Self::Sidebar => &IC_SIDEBAR_FILLED,
            Self::Monitor => &IC_MONITOR_FILLED,
            Self::Eye => &IC_EYE_FILLED,
            Self::Layout => &IC_LAYOUT_FILLED,
            Self::RuleSets => &IC_RULE_SETS_FILLED,
            Self::Filter => &IC_FILTER_FILLED,
            Self::BarChart => &IC_BAR_CHART_FILLED,
            Self::Deduplicate => &IC_DEDUPLICATE_FILLED,
            other => other.idle_icon(),
        }
    }
}

/// Renders a crisp vector SVG [`HacGlyph`] tinted in `color` at `size × size` points.
///
/// Zero heap allocations; renders purely on CPU under `CpuFirst::Only`.
pub fn hac_icon(glyph: HacGlyph, size: f32, color: Color, filled: bool) -> El {
    icon(glyph.icon(filled), size.max(1.0))
        .color(color)
        .a11y_hidden()
}

macro_rules! def_icon {
    ($ident:ident, $name:literal, $body:literal) => {
        static $ident: Icon = Icon {
            name: $name,
            view: 24.0,
            body: $body,
        };
    };
}

// ============================================================================
// Static 24x24 SVG Glyph Definitions (1:1 port of HacIcon.tsx)
// ============================================================================

def_icon!(
    IC_DASHBOARD,
    "hac-dashboard",
    r#"<rect x="3.2" y="3.2" width="7.6" height="9.2" rx="2.8" fill="currentColor" fill-opacity="0.11"/><rect x="3.2" y="3.2" width="7.6" height="9.2" rx="2.8" fill="none" stroke="currentColor" stroke-width="2.15" stroke-linecap="round" stroke-linejoin="round"/><rect x="13.2" y="3.2" width="7.6" height="6.2" rx="2.8" fill="currentColor" fill-opacity="0.11"/><rect x="13.2" y="3.2" width="7.6" height="6.2" rx="2.8" fill="none" stroke="currentColor" stroke-width="2.15" stroke-linecap="round" stroke-linejoin="round"/><rect x="3.2" y="14.6" width="7.6" height="6.2" rx="2.8" fill="currentColor" fill-opacity="0.11"/><rect x="3.2" y="14.6" width="7.6" height="6.2" rx="2.8" fill="none" stroke="currentColor" stroke-width="2.15" stroke-linecap="round" stroke-linejoin="round"/><rect x="13.2" y="11.6" width="7.6" height="9.2" rx="2.8" fill="currentColor" fill-opacity="0.11"/><rect x="13.2" y="11.6" width="7.6" height="9.2" rx="2.8" fill="none" stroke="currentColor" stroke-width="2.15" stroke-linecap="round" stroke-linejoin="round"/>"#
);
def_icon!(
    IC_DASHBOARD_FILLED,
    "hac-dashboard-filled",
    r#"<rect x="3.2" y="3.2" width="7.6" height="9.2" rx="2.8" fill="currentColor"/><rect x="13.2" y="3.2" width="7.6" height="6.2" rx="2.8" fill="currentColor"/><rect x="3.2" y="14.6" width="7.6" height="6.2" rx="2.8" fill="currentColor"/><rect x="13.2" y="11.6" width="7.6" height="9.2" rx="2.8" fill="currentColor"/>"#
);

def_icon!(
    IC_PROXIES,
    "hac-proxies",
    r#"<circle cx="12" cy="12" r="8.6" fill="currentColor" fill-opacity="0.1"/><circle cx="12" cy="12" r="8.6" fill="none" stroke="currentColor" stroke-width="2.15"/><ellipse cx="12" cy="12" rx="3.8" ry="8.6" fill="none" stroke="currentColor" stroke-width="1.9"/><line x1="4.1" y1="12" x2="19.9" y2="12" stroke="currentColor" stroke-width="1.9" stroke-linecap="round"/>"#
);
def_icon!(
    IC_PROXIES_FILLED,
    "hac-proxies-filled",
    r#"<circle cx="12" cy="12" r="8.6" fill="currentColor" fill-opacity="0.2"/><circle cx="12" cy="12" r="8.6" fill="none" stroke="currentColor" stroke-width="2.15"/><ellipse cx="12" cy="12" rx="3.8" ry="8.6" fill="none" stroke="currentColor" stroke-width="1.9"/><line x1="4.1" y1="12" x2="19.9" y2="12" stroke="currentColor" stroke-width="1.9" stroke-linecap="round"/><circle cx="12" cy="12" r="2.2" fill="currentColor"/>"#
);

def_icon!(
    IC_PROFILES,
    "hac-profiles",
    r#"<rect x="5.6" y="3.2" width="12.8" height="5" rx="2.4" fill="currentColor" fill-opacity="0.14"/><rect x="3.5" y="6.6" width="17" height="14.2" rx="4.2" fill="currentColor" fill-opacity="0.11"/><rect x="3.5" y="6.6" width="17" height="14.2" rx="4.2" fill="none" stroke="currentColor" stroke-width="2.15"/><line x1="7.8" y1="11.8" x2="16.2" y2="11.8" stroke="currentColor" stroke-width="1.9" stroke-linecap="round"/><line x1="7.8" y1="15.6" x2="13.2" y2="15.6" stroke="currentColor" stroke-width="1.9" stroke-linecap="round"/>"#
);
def_icon!(
    IC_PROFILES_FILLED,
    "hac-profiles-filled",
    r##"<rect x="5.6" y="3.2" width="12.8" height="5" rx="2.4" fill="currentColor" fill-opacity="0.35"/><rect x="3.5" y="6.6" width="17" height="14.2" rx="4.2" fill="currentColor"/><line x1="7.8" y1="11.8" x2="16.2" y2="11.8" stroke="#FFFFFF" stroke-opacity="0.92" stroke-width="2.1" stroke-linecap="round"/><line x1="7.8" y1="15.8" x2="13.5" y2="15.8" stroke="#FFFFFF" stroke-opacity="0.72" stroke-width="2.1" stroke-linecap="round"/>"##
);

def_icon!(
    IC_TOOLS,
    "hac-tools",
    r#"<path d="M8.5 7.6V5.6C8.5 4.3 9.4 3.6 10.6 3.6H13.4C14.6 3.6 15.5 4.3 15.5 5.6V7.6" fill="none" stroke="currentColor" stroke-width="2.15" stroke-linecap="round" stroke-linejoin="round"/><rect x="3.2" y="7.6" width="17.6" height="12.6" rx="3.8" fill="currentColor" fill-opacity="0.11"/><rect x="3.2" y="7.6" width="17.6" height="12.6" rx="3.8" fill="none" stroke="currentColor" stroke-width="2.15" stroke-linecap="round" stroke-linejoin="round"/><line x1="3.8" y1="12.6" x2="20.2" y2="12.6" stroke="currentColor" stroke-width="1.8" stroke-linecap="round"/><line x1="10.2" y1="12.6" x2="13.8" y2="12.6" stroke="currentColor" stroke-width="2.8" stroke-linecap="round"/>"#
);
def_icon!(
    IC_TOOLS_FILLED,
    "hac-tools-filled",
    r##"<path d="M8.5 7.6V5.6C8.5 4.3 9.4 3.6 10.6 3.6H13.4C14.6 3.6 15.5 4.3 15.5 5.6V7.6" fill="none" stroke="currentColor" stroke-width="2.15" stroke-linecap="round" stroke-linejoin="round"/><rect x="3.2" y="7.6" width="17.6" height="12.6" rx="3.8" fill="currentColor"/><line x1="9.2" y1="13" x2="14.8" y2="13" stroke="#FFFFFF" stroke-opacity="0.88" stroke-width="2.0" stroke-linecap="round"/>"##
);

def_icon!(
    IC_SETTINGS,
    "hac-settings",
    r#"<circle cx="12" cy="12" r="6.8" fill="currentColor" fill-opacity="0.11"/><circle cx="12" cy="12" r="6.8" fill="none" stroke="currentColor" stroke-width="2.15"/><circle cx="12" cy="12" r="2.6" fill="none" stroke="currentColor" stroke-width="2.15"/><line x1="12" y1="2.8" x2="12" y2="4.8" stroke="currentColor" stroke-width="2.3" stroke-linecap="round"/><line x1="12" y1="19.2" x2="12" y2="21.2" stroke="currentColor" stroke-width="2.3" stroke-linecap="round"/><line x1="2.8" y1="12" x2="4.8" y2="12" stroke="currentColor" stroke-width="2.3" stroke-linecap="round"/><line x1="19.2" y1="12" x2="21.2" y2="12" stroke="currentColor" stroke-width="2.3" stroke-linecap="round"/><line x1="5.5" y1="5.5" x2="6.9" y2="6.9" stroke="currentColor" stroke-width="2.3" stroke-linecap="round"/><line x1="17.1" y1="17.1" x2="18.5" y2="18.5" stroke="currentColor" stroke-width="2.3" stroke-linecap="round"/><line x1="18.5" y1="5.5" x2="17.1" y2="6.9" stroke="currentColor" stroke-width="2.3" stroke-linecap="round"/><line x1="6.9" y1="17.1" x2="5.5" y2="18.5" stroke="currentColor" stroke-width="2.3" stroke-linecap="round"/>"#
);
def_icon!(
    IC_SETTINGS_FILLED,
    "hac-settings-filled",
    r#"<circle cx="12" cy="12" r="6.8" fill="currentColor" fill-opacity="0.22"/><circle cx="12" cy="12" r="6.8" fill="none" stroke="currentColor" stroke-width="2.15"/><circle cx="12" cy="12" r="2.6" fill="currentColor"/><line x1="12" y1="2.8" x2="12" y2="4.8" stroke="currentColor" stroke-width="2.3" stroke-linecap="round"/><line x1="12" y1="19.2" x2="12" y2="21.2" stroke="currentColor" stroke-width="2.3" stroke-linecap="round"/><line x1="2.8" y1="12" x2="4.8" y2="12" stroke="currentColor" stroke-width="2.3" stroke-linecap="round"/><line x1="19.2" y1="12" x2="21.2" y2="12" stroke="currentColor" stroke-width="2.3" stroke-linecap="round"/><line x1="5.5" y1="5.5" x2="6.9" y2="6.9" stroke="currentColor" stroke-width="2.3" stroke-linecap="round"/><line x1="17.1" y1="17.1" x2="18.5" y2="18.5" stroke="currentColor" stroke-width="2.3" stroke-linecap="round"/><line x1="18.5" y1="5.5" x2="17.1" y2="6.9" stroke="currentColor" stroke-width="2.3" stroke-linecap="round"/><line x1="6.9" y1="17.1" x2="5.5" y2="18.5" stroke="currentColor" stroke-width="2.3" stroke-linecap="round"/>"#
);

def_icon!(
    IC_SYNC,
    "hac-sync",
    r#"<path d="M5.6 8.3A7.4 7.4 0 0 1 18.7 8.9" fill="none" stroke="currentColor" stroke-width="2.15" stroke-linecap="round"/><path d="M18.4 15.7A7.4 7.4 0 0 1 5.3 15.1" fill="none" stroke="currentColor" stroke-width="2.15" stroke-linecap="round"/><path d="M19.1 5.2L18.7 8.9L15.2 8.4" fill="none" stroke="currentColor" stroke-width="2.15" stroke-linecap="round" stroke-linejoin="round"/><path d="M4.9 18.8L5.3 15.1L8.8 15.6" fill="none" stroke="currentColor" stroke-width="2.15" stroke-linecap="round" stroke-linejoin="round"/>"#
);

def_icon!(
    IC_ADD,
    "hac-add",
    r#"<line x1="12" y1="5.2" x2="12" y2="18.8" stroke="currentColor" stroke-width="2.45" stroke-linecap="round"/><line x1="5.2" y1="12" x2="18.8" y2="12" stroke="currentColor" stroke-width="2.45" stroke-linecap="round"/>"#
);

def_icon!(
    IC_SEARCH,
    "hac-search",
    r#"<circle cx="10.6" cy="10.6" r="6.6" fill="currentColor" fill-opacity="0.11"/><circle cx="10.6" cy="10.6" r="6.6" fill="none" stroke="currentColor" stroke-width="2.15"/><line x1="15.7" y1="15.7" x2="20" y2="20" stroke="currentColor" stroke-width="2.45" stroke-linecap="round"/>"#
);
def_icon!(
    IC_SEARCH_FILLED,
    "hac-search-filled",
    r#"<circle cx="10.6" cy="10.6" r="6.6" fill="currentColor" fill-opacity="0.22"/><circle cx="10.6" cy="10.6" r="6.6" fill="none" stroke="currentColor" stroke-width="2.15"/><line x1="15.7" y1="15.7" x2="20" y2="20" stroke="currentColor" stroke-width="2.45" stroke-linecap="round"/>"#
);

def_icon!(
    IC_BOLT,
    "hac-bolt",
    r#"<path d="M13.6 3L6 13H11.6L10.4 21L18 11H12.4Z" fill="currentColor" fill-opacity="0.2" stroke="currentColor" stroke-width="2.15" stroke-linecap="round" stroke-linejoin="round"/>"#
);

def_icon!(
    IC_GRID,
    "hac-grid",
    r#"<rect x="3.6" y="3.6" width="7" height="7" rx="2.4" fill="currentColor" fill-opacity="0.11"/><rect x="3.6" y="3.6" width="7" height="7" rx="2.4" fill="none" stroke="currentColor" stroke-width="2.15" stroke-linecap="round" stroke-linejoin="round"/><rect x="13.4" y="3.6" width="7" height="7" rx="2.4" fill="currentColor" fill-opacity="0.11"/><rect x="13.4" y="3.6" width="7" height="7" rx="2.4" fill="none" stroke="currentColor" stroke-width="2.15" stroke-linecap="round" stroke-linejoin="round"/><rect x="3.6" y="13.4" width="7" height="7" rx="2.4" fill="currentColor" fill-opacity="0.11"/><rect x="3.6" y="13.4" width="7" height="7" rx="2.4" fill="none" stroke="currentColor" stroke-width="2.15" stroke-linecap="round" stroke-linejoin="round"/><rect x="13.4" y="13.4" width="7" height="7" rx="2.4" fill="currentColor" fill-opacity="0.11"/><rect x="13.4" y="13.4" width="7" height="7" rx="2.4" fill="none" stroke="currentColor" stroke-width="2.15" stroke-linecap="round" stroke-linejoin="round"/>"#
);

def_icon!(
    IC_COLS2,
    "hac-cols2",
    r#"<rect x="3.6" y="4.0" width="7.0" height="16.0" rx="2.6" fill="currentColor" fill-opacity="0.11"/><rect x="3.6" y="4.0" width="7.0" height="16.0" rx="2.6" fill="none" stroke="currentColor" stroke-width="2.15" stroke-linecap="round" stroke-linejoin="round"/><rect x="13.4" y="4.0" width="7.0" height="16.0" rx="2.6" fill="currentColor" fill-opacity="0.11"/><rect x="13.4" y="4.0" width="7.0" height="16.0" rx="2.6" fill="none" stroke="currentColor" stroke-width="2.15" stroke-linecap="round" stroke-linejoin="round"/>"#
);

def_icon!(
    IC_COLS3,
    "hac-cols3",
    r#"<rect x="3.0" y="4.0" width="4.4" height="16.0" rx="2.0" fill="currentColor" fill-opacity="0.11"/><rect x="3.0" y="4.0" width="4.4" height="16.0" rx="2.0" fill="none" stroke="currentColor" stroke-width="2.15" stroke-linecap="round" stroke-linejoin="round"/><rect x="9.8" y="4.0" width="4.4" height="16.0" rx="2.0" fill="currentColor" fill-opacity="0.11"/><rect x="9.8" y="4.0" width="4.4" height="16.0" rx="2.0" fill="none" stroke="currentColor" stroke-width="2.15" stroke-linecap="round" stroke-linejoin="round"/><rect x="16.6" y="4.0" width="4.4" height="16.0" rx="2.0" fill="currentColor" fill-opacity="0.11"/><rect x="16.6" y="4.0" width="4.4" height="16.0" rx="2.0" fill="none" stroke="currentColor" stroke-width="2.15" stroke-linecap="round" stroke-linejoin="round"/>"#
);

def_icon!(
    IC_LIST,
    "hac-list",
    r#"<rect x="3.6" y="4.4" width="16.8" height="6.2" rx="2.6" fill="currentColor" fill-opacity="0.11"/><rect x="3.6" y="4.4" width="16.8" height="6.2" rx="2.6" fill="none" stroke="currentColor" stroke-width="2.15" stroke-linecap="round" stroke-linejoin="round"/><rect x="3.6" y="13.4" width="16.8" height="6.2" rx="2.6" fill="currentColor" fill-opacity="0.11"/><rect x="3.6" y="13.4" width="16.8" height="6.2" rx="2.6" fill="none" stroke="currentColor" stroke-width="2.15" stroke-linecap="round" stroke-linejoin="round"/>"#
);

def_icon!(
    IC_MORE,
    "hac-more",
    r#"<circle cx="6.2" cy="12" r="1.9" fill="currentColor"/><circle cx="12" cy="12" r="1.9" fill="currentColor"/><circle cx="17.8" cy="12" r="1.9" fill="currentColor"/>"#
);

def_icon!(
    IC_PLAY,
    "hac-play",
    r#"<path d="M7.4 5.4L18.8 12L7.4 18.6Z" fill="currentColor" stroke="currentColor" stroke-width="2.4" stroke-linejoin="round" stroke-linecap="round"/>"#
);

def_icon!(
    IC_PAUSE,
    "hac-pause",
    r#"<rect x="6.5" y="5.4" width="3.8" height="13.2" rx="1.9" fill="currentColor"/><rect x="13.7" y="5.4" width="3.8" height="13.2" rx="1.9" fill="currentColor"/>"#
);

def_icon!(
    IC_STOP,
    "hac-stop",
    r#"<rect x="6" y="6" width="12" height="12" rx="3.8" fill="currentColor"/>"#
);

def_icon!(
    IC_SIDEBAR,
    "hac-sidebar",
    r#"<rect x="3.5" y="4.5" width="17" height="15" rx="3.6" fill="none" stroke="currentColor" stroke-width="2.15"/><rect x="4.6" y="5.6" width="4.6" height="12.8" rx="2.1" fill="currentColor" fill-opacity="0.11"/><line x1="9.6" y1="4.8" x2="9.6" y2="19.2" stroke="currentColor" stroke-width="2.15" stroke-linecap="round"/>"#
);
def_icon!(
    IC_SIDEBAR_FILLED,
    "hac-sidebar-filled",
    r#"<rect x="3.5" y="4.5" width="17" height="15" rx="3.6" fill="none" stroke="currentColor" stroke-width="2.15"/><rect x="4.6" y="5.6" width="4.6" height="12.8" rx="2.1" fill="currentColor" fill-opacity="0.24"/><line x1="9.6" y1="4.8" x2="9.6" y2="19.2" stroke="currentColor" stroke-width="2.15" stroke-linecap="round"/>"#
);

def_icon!(
    IC_SPEED,
    "hac-speed",
    r#"<path d="M3.2 14.8C6 14.8 6.8 7 9.8 7C12.6 7 13.2 16.8 16 16.8C18.2 16.8 18.8 11.4 20.8 11.4" fill="none" stroke="currentColor" stroke-width="2.15" stroke-linecap="round" stroke-linejoin="round"/>"#
);

def_icon!(
    IC_TUNE,
    "hac-tune",
    r#"<line x1="4" y1="8.2" x2="20" y2="8.2" stroke="currentColor" stroke-width="2.1" stroke-linecap="round"/><line x1="4" y1="15.8" x2="20" y2="15.8" stroke="currentColor" stroke-width="2.1" stroke-linecap="round"/><circle cx="9.2" cy="8.2" r="2.7" fill="currentColor"/><circle cx="14.8" cy="15.8" r="2.7" fill="currentColor"/>"#
);

def_icon!(
    IC_TRAFFIC,
    "hac-traffic",
    r#"<line x1="8.2" y1="18.2" x2="8.2" y2="6.2" stroke="currentColor" stroke-width="2.1" stroke-linecap="round"/><path d="M5 9.2L8.2 5.8L11.4 9.2" fill="none" stroke="currentColor" stroke-width="2.15" stroke-linecap="round" stroke-linejoin="round"/><line x1="15.8" y1="5.8" x2="15.8" y2="17.8" stroke="currentColor" stroke-width="2.1" stroke-linecap="round"/><path d="M12.6 14.8L15.8 18.2L19 14.8" fill="none" stroke="currentColor" stroke-width="2.15" stroke-linecap="round" stroke-linejoin="round"/>"#
);

def_icon!(
    IC_CONNECTIONS,
    "hac-connections",
    r#"<line x1="12" y1="5.8" x2="6.2" y2="17.2" stroke="currentColor" stroke-width="2" stroke-linecap="round"/><line x1="12" y1="5.8" x2="17.8" y2="17.2" stroke="currentColor" stroke-width="2" stroke-linecap="round"/><line x1="6.2" y1="17.2" x2="17.8" y2="17.2" stroke="currentColor" stroke-width="2" stroke-linecap="round"/><circle cx="12" cy="5.8" r="2.7" fill="currentColor"/><circle cx="6.2" cy="17.2" r="2.7" fill="currentColor"/><circle cx="17.8" cy="17.2" r="2.7" fill="currentColor"/>"#
);

def_icon!(
    IC_MEMORY,
    "hac-memory",
    r#"<rect x="5.6" y="5.6" width="12.8" height="12.8" rx="3.4" fill="currentColor" fill-opacity="0.11"/><rect x="5.6" y="5.6" width="12.8" height="12.8" rx="3.4" fill="none" stroke="currentColor" stroke-width="2.15" stroke-linecap="round" stroke-linejoin="round"/><rect x="9.2" y="9.2" width="5.6" height="5.6" rx="1.8" fill="currentColor"/><line x1="9.5" y1="3" x2="9.5" y2="5.2" stroke="currentColor" stroke-width="2" stroke-linecap="round"/><line x1="9.5" y1="18.8" x2="9.5" y2="21" stroke="currentColor" stroke-width="2" stroke-linecap="round"/><line x1="3" y1="9.5" x2="5.2" y2="9.5" stroke="currentColor" stroke-width="2" stroke-linecap="round"/><line x1="18.8" y1="9.5" x2="21" y2="9.5" stroke="currentColor" stroke-width="2" stroke-linecap="round"/><line x1="14.5" y1="3" x2="14.5" y2="5.2" stroke="currentColor" stroke-width="2" stroke-linecap="round"/><line x1="14.5" y1="18.8" x2="14.5" y2="21" stroke="currentColor" stroke-width="2" stroke-linecap="round"/><line x1="3" y1="14.5" x2="5.2" y2="14.5" stroke="currentColor" stroke-width="2" stroke-linecap="round"/><line x1="18.8" y1="14.5" x2="21" y2="14.5" stroke="currentColor" stroke-width="2" stroke-linecap="round"/>"#
);

def_icon!(
    IC_LOCAL_PROXY,
    "hac-local-proxy",
    r#"<rect x="3.6" y="4.4" width="16.8" height="6.2" rx="2.8" fill="currentColor" fill-opacity="0.11"/><rect x="3.6" y="4.4" width="16.8" height="6.2" rx="2.8" fill="none" stroke="currentColor" stroke-width="2.15" stroke-linecap="round" stroke-linejoin="round"/><rect x="3.6" y="13.4" width="16.8" height="6.2" rx="2.8" fill="currentColor" fill-opacity="0.11"/><rect x="3.6" y="13.4" width="16.8" height="6.2" rx="2.8" fill="none" stroke="currentColor" stroke-width="2.15" stroke-linecap="round" stroke-linejoin="round"/><circle cx="7.2" cy="7.5" r="1.3" fill="currentColor"/><circle cx="7.2" cy="16.5" r="1.3" fill="currentColor"/>"#
);

def_icon!(
    IC_LOGS,
    "hac-logs",
    r#"<rect x="3.4" y="4.2" width="17.2" height="15.6" rx="4.2" fill="currentColor" fill-opacity="0.11"/><rect x="3.4" y="4.2" width="17.2" height="15.6" rx="4.2" fill="none" stroke="currentColor" stroke-width="2.15" stroke-linecap="round" stroke-linejoin="round"/><path d="M7.4 9.6L10.6 12.2L7.4 14.8" fill="none" stroke="currentColor" stroke-width="2.15" stroke-linecap="round" stroke-linejoin="round"/><line x1="12.6" y1="14.8" x2="16.6" y2="14.8" stroke="currentColor" stroke-width="2.1" stroke-linecap="round"/>"#
);

def_icon!(
    IC_ROUTE,
    "hac-route",
    r#"<circle cx="6.5" cy="6.5" r="2.3" fill="currentColor"/><circle cx="17.5" cy="17.5" r="2.3" fill="currentColor"/><path d="M6.5 9C6.5 14.5 17.5 9.5 17.5 15" fill="none" stroke="currentColor" stroke-width="2.15" stroke-linecap="round"/>"#
);

def_icon!(
    IC_APPS,
    "hac-apps",
    r#"<rect x="3.8" y="3.8" width="6.8" height="6.8" rx="2.6" fill="currentColor" fill-opacity="0.11"/><rect x="3.8" y="3.8" width="6.8" height="6.8" rx="2.6" fill="none" stroke="currentColor" stroke-width="2.15" stroke-linecap="round" stroke-linejoin="round"/><rect x="13.4" y="3.8" width="6.8" height="6.8" rx="2.6" fill="currentColor" fill-opacity="0.11"/><rect x="13.4" y="3.8" width="6.8" height="6.8" rx="2.6" fill="none" stroke="currentColor" stroke-width="2.15" stroke-linecap="round" stroke-linejoin="round"/><rect x="3.8" y="13.4" width="6.8" height="6.8" rx="2.6" fill="currentColor" fill-opacity="0.11"/><rect x="3.8" y="13.4" width="6.8" height="6.8" rx="2.6" fill="none" stroke="currentColor" stroke-width="2.15" stroke-linecap="round" stroke-linejoin="round"/><rect x="13.4" y="13.4" width="6.8" height="6.8" rx="2.6" fill="currentColor" fill-opacity="0.11"/><rect x="13.4" y="13.4" width="6.8" height="6.8" rx="2.6" fill="none" stroke="currentColor" stroke-width="2.15" stroke-linecap="round" stroke-linejoin="round"/>"#
);

def_icon!(
    IC_LINK,
    "hac-link",
    r#"<rect x="3.4" y="8.2" width="9.4" height="7.6" rx="3.8" fill="none" stroke="currentColor" stroke-width="2.15"/><rect x="11.2" y="8.2" width="9.4" height="7.6" rx="3.8" fill="none" stroke="currentColor" stroke-width="2.15"/>"#
);

def_icon!(
    IC_CLIPBOARD,
    "hac-clipboard",
    r#"<rect x="5.2" y="5.2" width="13.6" height="15.6" rx="3.6" fill="currentColor" fill-opacity="0.11"/><rect x="5.2" y="5.2" width="13.6" height="15.6" rx="3.6" fill="none" stroke="currentColor" stroke-width="2.15" stroke-linecap="round" stroke-linejoin="round"/><rect x="8.6" y="3.2" width="6.8" height="3.8" rx="1.8" fill="currentColor"/><line x1="8.6" y1="11.8" x2="15.4" y2="11.8" stroke="currentColor" stroke-width="2" stroke-linecap="round"/><line x1="8.6" y1="15.6" x2="13.4" y2="15.6" stroke="currentColor" stroke-width="2" stroke-linecap="round"/>"#
);

def_icon!(
    IC_FOLDER,
    "hac-folder",
    r#"<path d="M3.6 7.2Q3.6 4.8 6 4.8H9.4L11.4 7.2H18Q20.4 7.2 20.4 9.6V16.8Q20.4 19.2 18 19.2H6Q3.6 19.2 3.6 16.8Z" fill="currentColor" fill-opacity="0.11" stroke="currentColor" stroke-width="2.15" stroke-linejoin="round"/>"#
);
def_icon!(
    IC_FOLDER_FILLED,
    "hac-folder-filled",
    r#"<path d="M3.6 7.2Q3.6 4.8 6 4.8H9.4L11.4 7.2H18Q20.4 7.2 20.4 9.6V16.8Q20.4 19.2 18 19.2H6Q3.6 19.2 3.6 16.8Z" fill="currentColor" fill-opacity="0.22" stroke="currentColor" stroke-width="2.15" stroke-linejoin="round"/>"#
);

def_icon!(
    IC_CLOUD,
    "hac-cloud",
    r#"<path d="M7.4 17.6H17.2C20 17.6 20.8 13.6 18.2 12.2C18.4 8.2 14 5.8 10.6 7.8C7.2 7.4 4.4 10.4 5.2 13.4C3.4 14.6 4.4 17.6 7.4 17.6Z" fill="currentColor" fill-opacity="0.11" stroke="currentColor" stroke-width="2.15" stroke-linejoin="round"/>"#
);
def_icon!(
    IC_CLOUD_FILLED,
    "hac-cloud-filled",
    r#"<path d="M7.4 17.6H17.2C20 17.6 20.8 13.6 18.2 12.2C18.4 8.2 14 5.8 10.6 7.8C7.2 7.4 4.4 10.4 5.2 13.4C3.4 14.6 4.4 17.6 7.4 17.6Z" fill="currentColor" fill-opacity="0.22" stroke="currentColor" stroke-width="2.15" stroke-linejoin="round"/>"#
);

def_icon!(
    IC_EDIT,
    "hac-edit",
    r#"<path d="M4.8 19.2L9 18.2L18.8 8.4Q20.2 7 18.8 5.6L18.4 5.2Q17 3.8 15.6 5.2L5.8 15Z" fill="currentColor" fill-opacity="0.11" stroke="currentColor" stroke-width="2.15" stroke-linejoin="round"/>"#
);
def_icon!(
    IC_EDIT_FILLED,
    "hac-edit-filled",
    r#"<path d="M4.8 19.2L9 18.2L18.8 8.4Q20.2 7 18.8 5.6L18.4 5.2Q17 3.8 15.6 5.2L5.8 15Z" fill="currentColor" fill-opacity="0.22" stroke="currentColor" stroke-width="2.15" stroke-linejoin="round"/>"#
);

def_icon!(
    IC_COPY,
    "hac-copy",
    r#"<rect x="8.4" y="8.4" width="11.4" height="11.4" rx="3" fill="currentColor" fill-opacity="0.11"/><rect x="8.4" y="8.4" width="11.4" height="11.4" rx="3" fill="none" stroke="currentColor" stroke-width="2.15" stroke-linecap="round" stroke-linejoin="round"/><rect x="4.2" y="4.2" width="11.4" height="11.4" rx="3" fill="none" stroke="currentColor" stroke-width="2.15"/>"#
);

def_icon!(
    IC_DELETE,
    "hac-delete",
    r#"<line x1="4.5" y1="7" x2="19.5" y2="7" stroke="currentColor" stroke-width="2.1" stroke-linecap="round"/><rect x="9.2" y="3.8" width="5.6" height="3" rx="1.5" fill="none" stroke="currentColor" stroke-width="2.15"/><rect x="6.4" y="7.4" width="11.2" height="12.8" rx="3" fill="currentColor" fill-opacity="0.11"/><rect x="6.4" y="7.4" width="11.2" height="12.8" rx="3" fill="none" stroke="currentColor" stroke-width="2.15" stroke-linecap="round" stroke-linejoin="round"/><line x1="10" y1="11.2" x2="10" y2="16.4" stroke="currentColor" stroke-width="1.9" stroke-linecap="round"/><line x1="14" y1="11.2" x2="14" y2="16.4" stroke="currentColor" stroke-width="1.9" stroke-linecap="round"/>"#
);

def_icon!(
    IC_BACK,
    "hac-back",
    r#"<path d="M14.8 6L8.8 12L14.8 18" fill="none" stroke="currentColor" stroke-width="2.4" stroke-linecap="round" stroke-linejoin="round"/>"#
);

def_icon!(
    IC_CHEVRON_RIGHT,
    "hac-chevron-right",
    r#"<path d="M9.4 6.4L15 12L9.4 17.6" fill="none" stroke="currentColor" stroke-width="2.3" stroke-linecap="round" stroke-linejoin="round"/>"#
);

def_icon!(
    IC_CHEVRON_DOWN,
    "hac-chevron-down",
    r#"<path d="M6.4 9.4L12 15L17.6 9.4" fill="none" stroke="currentColor" stroke-width="2.3" stroke-linecap="round" stroke-linejoin="round"/>"#
);

def_icon!(
    IC_CLOSE,
    "hac-close",
    r#"<line x1="6.5" y1="6.5" x2="17.5" y2="17.5" stroke="currentColor" stroke-width="2.4" stroke-linecap="round"/><line x1="17.5" y1="6.5" x2="6.5" y2="17.5" stroke="currentColor" stroke-width="2.4" stroke-linecap="round"/>"#
);

def_icon!(
    IC_CHECK,
    "hac-check",
    r#"<path d="M5.6 12.4L10.2 17L18.6 7.6" fill="none" stroke="currentColor" stroke-width="2.6" stroke-linecap="round" stroke-linejoin="round"/>"#
);

def_icon!(
    IC_SORT,
    "hac-sort",
    r#"<line x1="8.2" y1="18.2" x2="8.2" y2="5.8" stroke="currentColor" stroke-width="2.15" stroke-linecap="round"/><path d="M5 9L8.2 5.8L11.4 9" fill="none" stroke="currentColor" stroke-width="2.15" stroke-linecap="round" stroke-linejoin="round"/><line x1="15.8" y1="5.8" x2="15.8" y2="18.2" stroke="currentColor" stroke-width="2.15" stroke-linecap="round"/><path d="M12.6 15L15.8 18.2L19 15" fill="none" stroke="currentColor" stroke-width="2.15" stroke-linecap="round" stroke-linejoin="round"/>"#
);

def_icon!(
    IC_CODE,
    "hac-code",
    r#"<path d="M8.8 7.2L4.2 12L8.8 16.8" fill="none" stroke="currentColor" stroke-width="2.15" stroke-linecap="round" stroke-linejoin="round"/><path d="M15.2 7.2L19.8 12L15.2 16.8" fill="none" stroke="currentColor" stroke-width="2.15" stroke-linecap="round" stroke-linejoin="round"/>"#
);

def_icon!(
    IC_ARROW_UP,
    "hac-arrow-up",
    r#"<line x1="12" y1="18.2" x2="12" y2="6.2" stroke="currentColor" stroke-width="2.3" stroke-linecap="round"/><path d="M7.4 10.6L12 5.8L16.6 10.6" fill="none" stroke="currentColor" stroke-width="2.15" stroke-linecap="round" stroke-linejoin="round"/>"#
);

def_icon!(
    IC_ARROW_DOWN,
    "hac-arrow-down",
    r#"<line x1="12" y1="5.8" x2="12" y2="17.8" stroke="currentColor" stroke-width="2.3" stroke-linecap="round"/><path d="M7.4 13.4L12 18.2L16.6 13.4" fill="none" stroke="currentColor" stroke-width="2.15" stroke-linecap="round" stroke-linejoin="round"/>"#
);

def_icon!(
    IC_INFO,
    "hac-info",
    r#"<circle cx="12" cy="12" r="8.4" fill="none" stroke="currentColor" stroke-width="2.15"/><circle cx="12" cy="8.2" r="1.25" fill="currentColor"/><line x1="12" y1="11.4" x2="12" y2="16" stroke="currentColor" stroke-width="2.1" stroke-linecap="round"/>"#
);
def_icon!(
    IC_INFO_FILLED,
    "hac-info-filled",
    r#"<circle cx="12" cy="12" r="8.4" fill="currentColor" fill-opacity="0.16"/><circle cx="12" cy="8.2" r="1.25" fill="currentColor"/><line x1="12" y1="11.4" x2="12" y2="16" stroke="currentColor" stroke-width="2.1" stroke-linecap="round"/>"#
);

def_icon!(
    IC_HELP,
    "hac-help",
    r#"<circle cx="12" cy="12" r="8.4" fill="currentColor" fill-opacity="0.11"/><circle cx="12" cy="12" r="8.4" fill="none" stroke="currentColor" stroke-width="2.15"/><path d="M9.6 9.5C9.6 8.1 10.7 7.1 12.1 7.1C13.5 7.1 14.6 8 14.6 9.3C14.6 10.4 13.8 11 12.9 11.5C12.2 11.9 12 12.3 12 13.1" fill="none" stroke="currentColor" stroke-width="2.05" stroke-linecap="round"/><circle cx="12" cy="16.4" r="1.15" fill="currentColor"/>"#
);
def_icon!(
    IC_HELP_FILLED,
    "hac-help-filled",
    r#"<circle cx="12" cy="12" r="8.4" fill="currentColor" fill-opacity="0.22"/><circle cx="12" cy="12" r="8.4" fill="none" stroke="currentColor" stroke-width="2.15"/><path d="M9.6 9.5C9.6 8.1 10.7 7.1 12.1 7.1C13.5 7.1 14.6 8 14.6 9.3C14.6 10.4 13.8 11 12.9 11.5C12.2 11.9 12 12.3 12 13.1" fill="none" stroke="currentColor" stroke-width="2.05" stroke-linecap="round"/><circle cx="12" cy="16.4" r="1.15" fill="currentColor"/>"#
);

def_icon!(
    IC_BRAND,
    "hac-brand",
    r#"<path d="M12 3.6L19.2 7.8V16.2L12 20.4L4.8 16.2V7.8Z" fill="none" stroke="currentColor" stroke-width="2" stroke-linejoin="round"/><line x1="12" y1="12" x2="12" y2="20" stroke="currentColor" stroke-width="1.9" stroke-linecap="round"/><line x1="12" y1="12" x2="18.8" y2="8.1" stroke="currentColor" stroke-width="1.9" stroke-linecap="round"/><line x1="12" y1="12" x2="5.2" y2="8.1" stroke="currentColor" stroke-width="1.9" stroke-linecap="round"/>"#
);
def_icon!(
    IC_BRAND_FILLED,
    "hac-brand-filled",
    r#"<path d="M12 3.6L19.2 7.8V16.2L12 20.4L4.8 16.2V7.8Z" fill="currentColor" fill-opacity="0.16" stroke="currentColor" stroke-width="2" stroke-linejoin="round"/><line x1="12" y1="12" x2="12" y2="20" stroke="currentColor" stroke-width="1.9" stroke-linecap="round"/><line x1="12" y1="12" x2="18.8" y2="8.1" stroke="currentColor" stroke-width="1.9" stroke-linecap="round"/><line x1="12" y1="12" x2="5.2" y2="8.1" stroke="currentColor" stroke-width="1.9" stroke-linecap="round"/>"#
);

def_icon!(
    IC_UPDATE,
    "hac-update",
    r#"<circle cx="12" cy="12" r="8.6" fill="none" stroke="currentColor" stroke-width="2.15"/><line x1="12" y1="15.8" x2="12" y2="8.4" stroke="currentColor" stroke-width="2.2" stroke-linecap="round"/><path d="M8.6 11.4L12 8L15.4 11.4" fill="none" stroke="currentColor" stroke-width="2.2" stroke-linecap="round" stroke-linejoin="round"/>"#
);
def_icon!(
    IC_UPDATE_FILLED,
    "hac-update-filled",
    r#"<circle cx="12" cy="12" r="8.6" fill="currentColor" fill-opacity="0.18"/><line x1="12" y1="15.8" x2="12" y2="8.4" stroke="currentColor" stroke-width="2.2" stroke-linecap="round"/><path d="M8.6 11.4L12 8L15.4 11.4" fill="none" stroke="currentColor" stroke-width="2.2" stroke-linecap="round" stroke-linejoin="round"/>"#
);

def_icon!(
    IC_DOWNLOAD,
    "hac-download",
    r#"<line x1="12" y1="4.8" x2="12" y2="15.2" stroke="currentColor" stroke-width="2.2" stroke-linecap="round"/><path d="M8 11.6L12 15.6L16 11.6" fill="none" stroke="currentColor" stroke-width="2.15" stroke-linecap="round" stroke-linejoin="round"/><path d="M5.4 17.6V18.4Q5.4 19.6 6.8 19.6H17.2Q18.6 19.6 18.6 18.4V17.6" fill="none" stroke="currentColor" stroke-width="2.15" stroke-linecap="round"/>"#
);

def_icon!(
    IC_KEY,
    "hac-key",
    r#"<circle cx="8.4" cy="12" r="4" fill="none" stroke="currentColor" stroke-width="2.15"/><line x1="12.4" y1="12" x2="19.6" y2="12" stroke="currentColor" stroke-width="2.2" stroke-linecap="round"/><line x1="16.6" y1="12" x2="16.6" y2="15.2" stroke="currentColor" stroke-width="2.1" stroke-linecap="round"/><line x1="19.2" y1="12" x2="19.2" y2="14.5" stroke="currentColor" stroke-width="2.1" stroke-linecap="round"/>"#
);

def_icon!(
    IC_QR_CODE,
    "hac-qrcode",
    r#"<rect x="3.6" y="3.6" width="6.4" height="6.4" rx="1.8" fill="currentColor" fill-opacity="0.11"/><rect x="3.6" y="3.6" width="6.4" height="6.4" rx="1.8" fill="none" stroke="currentColor" stroke-width="2.15" stroke-linecap="round" stroke-linejoin="round"/><rect x="14" y="3.6" width="6.4" height="6.4" rx="1.8" fill="currentColor" fill-opacity="0.11"/><rect x="14" y="3.6" width="6.4" height="6.4" rx="1.8" fill="none" stroke="currentColor" stroke-width="2.15" stroke-linecap="round" stroke-linejoin="round"/><rect x="3.6" y="14" width="6.4" height="6.4" rx="1.8" fill="currentColor" fill-opacity="0.11"/><rect x="3.6" y="14" width="6.4" height="6.4" rx="1.8" fill="none" stroke="currentColor" stroke-width="2.15" stroke-linecap="round" stroke-linejoin="round"/><circle cx="6.8" cy="6.8" r="1.15" fill="currentColor"/><circle cx="17.2" cy="6.8" r="1.15" fill="currentColor"/><circle cx="6.8" cy="17.2" r="1.15" fill="currentColor"/><rect x="14" y="14" width="2.5" height="2.5" rx="0.8" fill="currentColor"/><rect x="18" y="14" width="2.4" height="2.4" rx="0.8" fill="currentColor"/><rect x="14" y="18" width="2.4" height="2.4" rx="0.8" fill="currentColor"/><rect x="17.6" y="17.6" width="2.8" height="2.8" rx="0.9" fill="currentColor"/>"#
);

def_icon!(
    IC_GALLERY,
    "hac-gallery",
    r#"<rect x="3.6" y="4.6" width="16.8" height="14.8" rx="3.2" fill="currentColor" fill-opacity="0.11"/><rect x="3.6" y="4.6" width="16.8" height="14.8" rx="3.2" fill="none" stroke="currentColor" stroke-width="2.15" stroke-linecap="round" stroke-linejoin="round"/><circle cx="8.6" cy="9.4" r="1.55" fill="currentColor"/><path d="M4.6 17L9.4 12.6L12.6 15.4L15.6 11.8L19.6 16.6" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"/>"#
);

def_icon!(
    IC_MONITOR,
    "hac-monitor",
    r#"<rect x="2.8" y="3.8" width="18.4" height="12.6" rx="3.2" fill="currentColor" fill-opacity="0.11"/><rect x="2.8" y="3.8" width="18.4" height="12.6" rx="3.2" fill="none" stroke="currentColor" stroke-width="2.15" stroke-linecap="round" stroke-linejoin="round"/><path d="M6.6 10.6H9.1L10.6 7.8L12.7 13.0L14.3 9.8H17.4" fill="none" stroke="currentColor" stroke-width="1.85" stroke-linecap="round" stroke-linejoin="round"/><line x1="9.2" y1="20.0" x2="14.8" y2="20.0" stroke="currentColor" stroke-width="2.15" stroke-linecap="round"/><line x1="12.0" y1="16.4" x2="12.0" y2="20.0" stroke="currentColor" stroke-width="2.15" stroke-linecap="round"/>"#
);
def_icon!(
    IC_MONITOR_FILLED,
    "hac-monitor-filled",
    r##"<rect x="2.8" y="3.8" width="18.4" height="12.6" rx="3.2" fill="currentColor"/><path d="M6.6 10.6H9.1L10.6 7.8L12.7 13.0L14.3 9.8H17.4" fill="none" stroke="#FFFFFF" stroke-opacity="0.94" stroke-width="1.85" stroke-linecap="round" stroke-linejoin="round"/><line x1="9.2" y1="20.0" x2="14.8" y2="20.0" stroke="currentColor" stroke-width="2.15" stroke-linecap="round"/><line x1="12.0" y1="16.4" x2="12.0" y2="20.0" stroke="currentColor" stroke-width="2.15" stroke-linecap="round"/>"##
);

def_icon!(
    IC_EYE,
    "hac-eye",
    r#"<path d="M2.8 12C4.9 7.8 8.2 6 12 6C15.8 6 19.1 7.8 21.2 12C19.1 16.2 15.8 18 12 18C8.2 18 4.9 16.2 2.8 12Z" fill="currentColor" fill-opacity="0.11" stroke="currentColor" stroke-width="2.15" stroke-linejoin="round"/><circle cx="12" cy="12" r="2.8" fill="none" stroke="currentColor" stroke-width="2.15"/>"#
);
def_icon!(
    IC_EYE_FILLED,
    "hac-eye-filled",
    r#"<path d="M2.8 12C4.9 7.8 8.2 6 12 6C15.8 6 19.1 7.8 21.2 12C19.1 16.2 15.8 18 12 18C8.2 18 4.9 16.2 2.8 12Z" fill="currentColor" fill-opacity="0.22" stroke="currentColor" stroke-width="2.15" stroke-linejoin="round"/><circle cx="12" cy="12" r="2.8" fill="currentColor"/>"#
);

def_icon!(
    IC_EYE_OFF,
    "hac-eye-off",
    r#"<path d="M9.9 6.3C10.6 6.1 11.3 6 12 6C15.8 6 19.1 7.8 21.2 12C20.4 13.6 19.4 14.9 18.2 15.9M14.3 17.7C13.5 17.9 12.8 18 12 18C8.2 18 4.9 16.2 2.8 12C3.9 9.8 5.4 8.2 7.1 7.2" fill="none" stroke="currentColor" stroke-width="2.15" stroke-linecap="round" stroke-linejoin="round"/><line x1="4.2" y1="4.2" x2="19.8" y2="19.8" stroke="currentColor" stroke-width="2.15" stroke-linecap="round"/>"#
);

def_icon!(
    IC_LAYOUT,
    "hac-layout",
    r#"<rect x="3.2" y="3.4" width="17.6" height="7.0" rx="2.8" fill="currentColor" fill-opacity="0.11"/><rect x="3.2" y="3.4" width="17.6" height="7.0" rx="2.8" fill="none" stroke="currentColor" stroke-width="2.15" stroke-linecap="round" stroke-linejoin="round"/><rect x="3.2" y="12.8" width="7.6" height="7.8" rx="2.6" fill="currentColor" fill-opacity="0.11"/><rect x="3.2" y="12.8" width="7.6" height="7.8" rx="2.6" fill="none" stroke="currentColor" stroke-width="2.15" stroke-linecap="round" stroke-linejoin="round"/><rect x="13.2" y="12.8" width="7.6" height="7.8" rx="2.6" fill="currentColor" fill-opacity="0.11"/><rect x="13.2" y="12.8" width="7.6" height="7.8" rx="2.6" fill="none" stroke="currentColor" stroke-width="2.15" stroke-linecap="round" stroke-linejoin="round"/>"#
);
def_icon!(
    IC_LAYOUT_FILLED,
    "hac-layout-filled",
    r#"<rect x="3.2" y="3.4" width="17.6" height="7.0" rx="2.8" fill="currentColor"/><rect x="3.2" y="12.8" width="7.6" height="7.8" rx="2.6" fill="currentColor"/><rect x="13.2" y="12.8" width="7.6" height="7.8" rx="2.6" fill="currentColor" fill-opacity="0.22"/><rect x="13.2" y="12.8" width="7.6" height="7.8" rx="2.6" fill="none" stroke="currentColor" stroke-width="2.15" stroke-linecap="round" stroke-linejoin="round"/>"#
);

def_icon!(
    IC_RULE_SETS,
    "hac-rule-sets",
    r#"<path d="M12 3.6L20.2 8.1L12 12.6L3.8 8.1Z" fill="currentColor" fill-opacity="0.11" stroke="currentColor" stroke-width="2.15" stroke-linecap="round" stroke-linejoin="round"/><path d="M4 12.4L12 16.7L20 12.4" fill="none" stroke="currentColor" stroke-width="2.15" stroke-linecap="round" stroke-linejoin="round"/><path d="M4 16.4L12 20.6L20 16.4" fill="none" stroke="currentColor" stroke-width="2.15" stroke-linecap="round" stroke-linejoin="round"/>"#
);
def_icon!(
    IC_RULE_SETS_FILLED,
    "hac-rule-sets-filled",
    r#"<path d="M12 3.6L20.2 8.1L12 12.6L3.8 8.1Z" fill="currentColor" stroke="currentColor" stroke-width="2.15" stroke-linecap="round" stroke-linejoin="round"/><path d="M4 12.4L12 16.7L20 12.4" fill="none" stroke="currentColor" stroke-width="2.15" stroke-linecap="round" stroke-linejoin="round"/><path d="M4 16.4L12 20.6L20 16.4" fill="none" stroke="currentColor" stroke-width="2.15" stroke-linecap="round" stroke-linejoin="round"/>"#
);

def_icon!(
    IC_FILTER,
    "hac-filter",
    r#"<path d="M3.8 5.2H20.2L14.1 12.2V17.6L9.9 19.6V12.2Z" fill="currentColor" fill-opacity="0.11" stroke="currentColor" stroke-width="2.15" stroke-linecap="round" stroke-linejoin="round"/>"#
);
def_icon!(
    IC_FILTER_FILLED,
    "hac-filter-filled",
    r#"<path d="M3.8 5.2H20.2L14.1 12.2V17.6L9.9 19.6V12.2Z" fill="currentColor" stroke="currentColor" stroke-width="2.15" stroke-linecap="round" stroke-linejoin="round"/>"#
);

def_icon!(
    IC_RESET,
    "hac-reset",
    r#"<path d="M6.1 7.9A7.2 7.2 0 1 1 5.6 15.4" fill="none" stroke="currentColor" stroke-width="2.15" stroke-linecap="round" stroke-linejoin="round"/><path d="M4.6 4.6V9.2H9.2" fill="none" stroke="currentColor" stroke-width="2.15" stroke-linecap="round" stroke-linejoin="round"/>"#
);

def_icon!(
    IC_BAR_CHART,
    "hac-bar-chart",
    r#"<rect x="4.2" y="12.6" width="3.8" height="7.6" rx="1.9" fill="currentColor" fill-opacity="0.11"/><rect x="4.2" y="12.6" width="3.8" height="7.6" rx="1.9" fill="none" stroke="currentColor" stroke-width="2.15" stroke-linecap="round" stroke-linejoin="round"/><rect x="10.1" y="4.2" width="3.8" height="16.0" rx="1.9" fill="currentColor" fill-opacity="0.11"/><rect x="10.1" y="4.2" width="3.8" height="16.0" rx="1.9" fill="none" stroke="currentColor" stroke-width="2.15" stroke-linecap="round" stroke-linejoin="round"/><rect x="16.0" y="8.8" width="3.8" height="11.4" rx="1.9" fill="currentColor" fill-opacity="0.11"/><rect x="16.0" y="8.8" width="3.8" height="11.4" rx="1.9" fill="none" stroke="currentColor" stroke-width="2.15" stroke-linecap="round" stroke-linejoin="round"/>"#
);
def_icon!(
    IC_BAR_CHART_FILLED,
    "hac-bar-chart-filled",
    r#"<rect x="4.2" y="12.6" width="3.8" height="7.6" rx="1.9" fill="currentColor"/><rect x="10.1" y="4.2" width="3.8" height="16.0" rx="1.9" fill="currentColor"/><rect x="16.0" y="8.8" width="3.8" height="11.4" rx="1.9" fill="currentColor"/>"#
);

def_icon!(
    IC_EXPORT,
    "hac-export",
    r#"<line x1="12" y1="14.5" x2="12" y2="4.6" stroke="currentColor" stroke-width="2.15" stroke-linecap="round"/><path d="M8.2 8.4L12 4.6L15.8 8.4" fill="none" stroke="currentColor" stroke-width="2.15" stroke-linecap="round" stroke-linejoin="round"/><path d="M5 13.8V16.8C5 18.4 6.1 19.5 7.7 19.5H16.3C17.9 19.5 19 18.4 19 16.8V13.8" fill="none" stroke="currentColor" stroke-width="2.15" stroke-linecap="round" stroke-linejoin="round"/>"#
);

def_icon!(
    IC_DEDUPLICATE,
    "hac-deduplicate",
    r#"<path d="M8.5 7.4V5.9C8.5 4.7 9.4 3.8 10.6 3.8H18.1C19.3 3.8 20.2 4.7 20.2 5.9V13.4C20.2 14.6 19.3 15.5 18.1 15.5H16.6" fill="none" stroke="currentColor" stroke-width="2.15" stroke-linecap="round" stroke-linejoin="round" stroke-opacity="0.65"/><rect x="3.8" y="8.5" width="11.7" height="11.7" rx="2.8" fill="currentColor" fill-opacity="0.11"/><rect x="3.8" y="8.5" width="11.7" height="11.7" rx="2.8" fill="none" stroke="currentColor" stroke-width="2.15" stroke-linecap="round" stroke-linejoin="round"/><line x1="7.2" y1="14.35" x2="12.1" y2="14.35" stroke="currentColor" stroke-width="2.15" stroke-linecap="round"/>"#
);
def_icon!(
    IC_DEDUPLICATE_FILLED,
    "hac-deduplicate-filled",
    r##"<path d="M8.5 7.4V5.9C8.5 4.7 9.4 3.8 10.6 3.8H18.1C19.3 3.8 20.2 4.7 20.2 5.9V13.4C20.2 14.6 19.3 15.5 18.1 15.5H16.6" fill="none" stroke="currentColor" stroke-width="2.15" stroke-linecap="round" stroke-linejoin="round" stroke-opacity="0.65"/><rect x="3.8" y="8.5" width="11.7" height="11.7" rx="2.8" fill="currentColor"/><line x1="7.2" y1="14.35" x2="12.1" y2="14.35" stroke="#FFFFFF" stroke-width="2.15" stroke-linecap="round"/>"##
);

def_icon!(
    IC_TAILSCALE,
    "hac-tailscale",
    r#"<circle cx="6.2" cy="6.2" r="2.0" fill="currentColor" fill-opacity="0.28"/><circle cx="12" cy="6.2" r="2.0" fill="currentColor" fill-opacity="0.28"/><circle cx="17.8" cy="6.2" r="2.0" fill="currentColor" fill-opacity="0.28"/><circle cx="6.2" cy="12" r="2.1" fill="currentColor"/><circle cx="12" cy="12" r="2.1" fill="currentColor"/><circle cx="17.8" cy="12" r="2.1" fill="currentColor"/><circle cx="6.2" cy="17.8" r="2.0" fill="currentColor" fill-opacity="0.28"/><circle cx="12" cy="17.8" r="2.1" fill="currentColor"/><circle cx="17.8" cy="17.8" r="2.0" fill="currentColor" fill-opacity="0.28"/>"#
);

def_icon!(
    IC_MCP,
    "hac-mcp",
    r#"<path d="M4.2 12.3L11.8 4.7A2.55 2.55 0 0 1 15.4 8.3L7.8 15.9" fill="none" stroke="currentColor" stroke-width="2.05" stroke-linecap="round" stroke-linejoin="round"/><path d="M15.4 8.3A2.55 2.55 0 0 1 19 11.9L13.5 17.4Q12.8 18.1 13.5 18.8L14.8 20.1" fill="none" stroke="currentColor" stroke-width="2.05" stroke-linecap="round" stroke-linejoin="round"/>"#
);

def_icon!(
    IC_BELL,
    "hac-bell",
    r#"<path d="M6.4 10.6C6.4 7.5 8.9 5 12 5C15.1 5 17.6 7.5 17.6 10.6V14.2L19.1 16.3C19.5 16.9 19.1 17.7 18.3 17.7H5.7C4.9 17.7 4.5 16.9 4.9 16.3L6.4 14.2V10.6Z" fill="currentColor" fill-opacity="0.11"/><path d="M6.4 10.6C6.4 7.5 8.9 5 12 5C15.1 5 17.6 7.5 17.6 10.6V14.2L19.1 16.3C19.5 16.9 19.1 17.7 18.3 17.7H5.7C4.9 17.7 4.5 16.9 4.9 16.3L6.4 14.2V10.6Z" fill="none" stroke="currentColor" stroke-width="2.15" stroke-linecap="round" stroke-linejoin="round"/><path d="M9.8 18.2C10.2 19.4 11 20.2 12 20.2C13 20.2 13.8 19.4 14.2 18.2" fill="none" stroke="currentColor" stroke-width="2.15" stroke-linecap="round"/>"#
);

def_icon!(
    IC_LOGOUT,
    "hac-logout",
    r#"<path d="M10.2 4.6H6.8C5.4 4.6 4.4 5.6 4.4 7V17C4.4 18.4 5.4 19.4 6.8 19.4H10.2" fill="none" stroke="currentColor" stroke-width="2.15" stroke-linecap="round" stroke-linejoin="round"/><line x1="10.4" y1="12" x2="19.6" y2="12" stroke="currentColor" stroke-width="2.15" stroke-linecap="round"/><path d="M16 8.4L19.6 12L16 15.6" fill="none" stroke="currentColor" stroke-width="2.15" stroke-linecap="round" stroke-linejoin="round"/>"#
);

// Frameless Windows / Linux custom caption icons (1:1 port of TitleBar.tsx 12x12 scaled to 24x24)
def_icon!(
    IC_WIN_MINIMIZE,
    "hac-win-minimize",
    r#"<line x1="4" y1="12" x2="20" y2="12" stroke="currentColor" stroke-width="2.4" stroke-linecap="round"/>"#
);
def_icon!(
    IC_WIN_MAXIMIZE,
    "hac-win-maximize",
    r#"<rect x="4" y="4" width="16" height="16" rx="3.4" fill="none" stroke="currentColor" stroke-width="2.3"/>"#
);
def_icon!(
    IC_WIN_RESTORE,
    "hac-win-restore",
    r#"<rect x="4.4" y="7.6" width="12" height="12" rx="2.8" fill="none" stroke="currentColor" stroke-width="2.2"/><path d="M8.4 7.6V5.6C8.4 4.4 9.2 3.6 10.4 3.6H18.4C19.6 3.6 20.4 4.4 20.4 5.6V13.6C20.4 14.8 19.6 15.6 18.4 15.6H16.4" fill="none" stroke="currentColor" stroke-width="2.2" stroke-linecap="round" stroke-linejoin="round"/>"#
);
def_icon!(
    IC_WIN_CLOSE,
    "hac-win-close",
    r#"<line x1="6.2" y1="6.2" x2="17.8" y2="17.8" stroke="currentColor" stroke-width="2.3" stroke-linecap="round"/><line x1="17.8" y1="6.2" x2="6.2" y2="17.8" stroke="currentColor" stroke-width="2.3" stroke-linecap="round"/>"#
);

// ============================================================================
// HacBoxAppIcon (72x72 layered rounded prism cube emblem, 1:1 with HacIcon.tsx)
// ============================================================================

const MAX_APP_ICON_CACHE: usize = 32;

type AppIconCacheKey = (ResolvedAppearance, PaletteId, u32);
type AppIconCache = Mutex<HashMap<AppIconCacheKey, Pixels>>;

static APP_ICON_CACHE: LazyLock<AppIconCache> = LazyLock::new(|| Mutex::new(HashMap::new()));

/// Builds the raw SVG string for [`hacbox_app_icon`] (exposed for testing & verification).
pub fn hacbox_app_icon_svg(theme: &HacTheme) -> String {
    let t = &theme.tokens;
    let card_hex = color_to_hex(t.card);
    let block_hex = color_to_hex(t.block);
    let primary_hex = color_to_hex(t.primary);
    let divider_stroke = if theme.is_dark() {
        "rgba(255,255,255,0.12)"
    } else {
        "rgba(28,28,30,0.08)"
    };
    format!(
        concat!(
            r#"<svg xmlns="http://www.w3.org/2000/svg" width="72" height="72" viewBox="0 0 72 72" fill="none">"#,
            r#"<defs>"#,
            r#"<linearGradient id="bg" x1="0" y1="0" x2="72" y2="72" gradientUnits="userSpaceOnUse">"#,
            r#"<stop offset="0%" stop-color="{card_hex}"/>"#,
            r#"<stop offset="100%" stop-color="{block_hex}"/>"#,
            r#"</linearGradient>"#,
            r#"<linearGradient id="cube" x1="16" y1="12" x2="60" y2="57" gradientUnits="userSpaceOnUse">"#,
            r#"<stop offset="0%" stop-color="{primary_hex}" stop-opacity="0.72"/>"#,
            r#"<stop offset="55%" stop-color="{primary_hex}" stop-opacity="1"/>"#,
            r#"<stop offset="100%" stop-color="{primary_hex}" stop-opacity="0.86"/>"#,
            r#"</linearGradient>"#,
            r#"</defs>"#,
            r#"<rect x="0" y="0" width="72" height="72" rx="18" fill="url(#bg)"/>"#,
            r#"<rect x="15" y="12" width="45" height="45" rx="11" fill="url(#cube)"/>"#,
            r##"<rect x="9" y="24" width="39" height="39" rx="10" fill="#FFFFFF" fill-opacity="0.82"/>"##,
            r##"<rect x="9.8" y="24.8" width="37.4" height="37.4" rx="9.5" stroke="#FFFFFF" stroke-opacity="0.94" stroke-width="1.6"/>"##,
            r#"<rect x="19" y="31" width="25" height="25" rx="6" fill="{primary_hex}" fill-opacity="0.28"/>"#,
            r#"<rect x="0.5" y="0.5" width="71" height="71" rx="17.5" stroke="{divider_stroke}" stroke-width="1"/>"#,
            r#"</svg>"#
        ),
        card_hex = card_hex,
        block_hex = block_hex,
        primary_hex = primary_hex,
        divider_stroke = divider_stroke,
    )
}

fn raster_bucket(pt: f32) -> u32 {
    let target = (pt.max(12.0) * 2.0).round() as u32;
    match target {
        0..=64 => 64,
        65..=96 => 96,
        97..=144 => 144,
        _ => 192,
    }
}

/// Renders the official HacBox layered Prism Cube brand emblem (`HacBoxAppIcon`, 72×72 viewBox).
///
/// Rasterized once per `(appearance, palette, size_bucket)` via pure-Rust `rune-svg` and cached
/// in a bounded CPU `Pixels` map (`CpuFirst::Only`, zero GPU init).
pub fn hacbox_app_icon(theme: &HacTheme, size: f32) -> El {
    let side = size.max(12.0);
    let px_bucket = raster_bucket(side);
    let key = (theme.appearance, theme.palette, px_bucket);

    let pixels = {
        let mut cache = APP_ICON_CACHE
            .lock()
            .unwrap_or_else(std::sync::PoisonError::into_inner);
        if let Some(existing) = cache.get(&key) {
            Some(existing.clone())
        } else {
            let svg = hacbox_app_icon_svg(theme);
            let decoded = svg_rgba_with_options(svg.as_bytes(), &SvgRasterOptions::new(px_bucket))
                .ok()
                .map(|(w, h, rgba)| Pixels::from_rgba(w, h, rgba));
            if let Some(ref p) = decoded {
                if cache.len() >= MAX_APP_ICON_CACHE {
                    cache.clear();
                }
                cache.insert(key, p.clone());
            }
            decoded
        }
    };

    let radius = (side * 0.28).round();
    if let Some(px) = pixels {
        el().size(side, side)
            .radius(radius)
            .continuous_corners()
            .pixels_fit(&px, SurfaceFit::Fill)
            .a11y_hidden()
    } else {
        el().size(side, side)
            .radius(radius)
            .continuous_corners()
            .fill(theme.tokens.primary)
            .center()
            .child(hac_icon(
                HacGlyph::Brand,
                side * 0.62,
                theme.tokens.on_primary,
                true,
            ))
            .a11y_hidden()
    }
}

// ============================================================================
// 23 Curated Offline Vector App Brand Icons (1:1 port of AppBrandIcons.tsx)
// ============================================================================

/// All 23 curated bundle identifiers with bespoke offline vector brand marks.
pub const CURATED_APP_BRAND_IDS: &[&str] = &[
    "antigravity",
    "cursor",
    "vscode",
    "windsurf",
    "trae",
    "codex_claude",
    "jetbrains",
    "git",
    "npm_pnpm",
    "python_uv",
    "docker",
    "cargo_go",
    "telegram",
    "discord",
    "slack",
    "notion",
    "chrome",
    "edge",
    "firefox",
    "brave_arc",
    "steam",
    "epic",
    "battlenet",
];

const MAX_BRAND_ICON_CACHE: usize = 64;

static BRAND_ICON_CACHE: LazyLock<Mutex<HashMap<(&'static str, u32), Pixels>>> =
    LazyLock::new(|| Mutex::new(HashMap::new()));

fn canonical_brand_id(bundle_id: &str) -> &'static str {
    match bundle_id.trim().to_ascii_lowercase().as_str() {
        "antigravity" => "antigravity",
        "cursor" => "cursor",
        "vscode" => "vscode",
        "windsurf" => "windsurf",
        "trae" => "trae",
        "codex_claude" => "codex_claude",
        "jetbrains" => "jetbrains",
        "git" => "git",
        "npm_pnpm" => "npm_pnpm",
        "python_uv" => "python_uv",
        "docker" => "docker",
        "cargo_go" => "cargo_go",
        "telegram" => "telegram",
        "discord" => "discord",
        "slack" => "slack",
        "notion" => "notion",
        "chrome" => "chrome",
        "edge" => "edge",
        "firefox" => "firefox",
        "brave_arc" => "brave_arc",
        "steam" => "steam",
        "epic" => "epic",
        "battlenet" => "battlenet",
        _ => "default",
    }
}

/// Builds the full 36×36 squircle SVG markup for one curated App Bundle brand mark.
pub fn app_brand_icon_svg(bundle_id: &str) -> String {
    let id = canonical_brand_id(bundle_id);
    let (stops, body): (&str, &str) = match id {
        "antigravity" => (
            r##"<stop offset="0%" stop-color="#2563EB"/><stop offset="100%" stop-color="#6366F1"/>"##,
            r##"<path d="M12 3.2L19.4 18.8H15.6L12 10.9L8.4 18.8H4.6L12 3.2Z" fill="#FFFFFF"/><ellipse cx="12" cy="14.4" rx="8.5" ry="2.6" transform="rotate(-14 12 14.4)" fill="none" stroke="#93C5FD" stroke-width="1.7"/>"##,
        ),
        "cursor" => (
            r##"<stop offset="0%" stop-color="#18181B"/><stop offset="100%" stop-color="#27272A"/>"##,
            r##"<polygon points="12,2.8 20.2,7.5 20.2,16.5 12,21.2 3.8,16.5 3.8,7.5" fill="#3F3F46"/><polygon points="12,2.8 20.2,7.5 12,12.2 3.8,7.5" fill="#F4F4F5"/><polygon points="12,12.2 20.2,7.5 20.2,16.5 12,21.2" fill="#A1A1AA"/>"##,
        ),
        "vscode" => (
            r##"<stop offset="0%" stop-color="#007ACC"/><stop offset="100%" stop-color="#1F9CF0"/>"##,
            r##"<path d="M17.6 3.4L20.8 5V19L17.6 20.6L8.8 13.7L4.7 16.8L3.2 15.9V8.1L4.7 7.2L8.8 10.3L17.6 3.4Z" fill="#FFFFFF"/><polygon points="17.2,7.8 11.7,12 17.2,16.2" fill="#007ACC"/>"##,
        ),
        "windsurf" => (
            r##"<stop offset="0%" stop-color="#0891B2"/><stop offset="100%" stop-color="#10B981"/>"##,
            r##"<path d="M3.5 15.5C5.8 15.5 7.2 8.5 10.2 8.5C12.8 8.5 13.2 14.2 15.8 14.2C17.8 14.2 19 10.4 20.8 7.5" fill="none" stroke="#FFFFFF" stroke-width="2.8" stroke-linecap="round" stroke-linejoin="round"/>"##,
        ),
        "trae" => (
            r##"<stop offset="0%" stop-color="#111827"/><stop offset="100%" stop-color="#1F2937"/>"##,
            r##"<rect x="4" y="4.5" width="16" height="4.2" rx="1.6" fill="#FF3B5C"/><rect x="9.6" y="8.7" width="4.8" height="11.2" rx="1.6" fill="#FFFFFF"/>"##,
        ),
        "codex_claude" => (
            r##"<stop offset="0%" stop-color="#D97757"/><stop offset="100%" stop-color="#C25E3E"/>"##,
            r##"<path d="M12 3V21M3 12H21M5.6 5.6L18.4 18.4M18.4 5.6L5.6 18.4" fill="none" stroke="#FFFFFF" stroke-width="2.3" stroke-linecap="round"/>"##,
        ),
        "jetbrains" => (
            r##"<stop offset="0%" stop-color="#FE315D"/><stop offset="52%" stop-color="#F97A12"/><stop offset="100%" stop-color="#6B57FF"/>"##,
            r##"<rect x="3.5" y="3.5" width="17" height="17" rx="3.2" fill="#111827"/><path d="M6.8 16.6H14.2" fill="none" stroke="#FFFFFF" stroke-width="2.2" stroke-linecap="round"/><path d="M7 9.5H10.6M8.8 7.6V12.2" fill="none" stroke="#FFFFFF" stroke-width="1.9" stroke-linecap="round"/><path d="M13.5 7.6H16.2C17.1 7.6 17.6 8.1 17.6 8.9C17.6 9.6 17.1 10 16.4 10.1C17.3 10.2 17.8 10.7 17.8 11.4C17.8 12.2 17.2 12.7 16.2 12.7H13.5V7.6Z" fill="none" stroke="#FFFFFF" stroke-width="1.5" stroke-linejoin="round"/>"##,
        ),
        "git" => (
            r##"<stop offset="0%" stop-color="#F05032"/><stop offset="100%" stop-color="#DE3B1D"/>"##,
            r##"<path d="M8.5 6.5V17.5M8.5 9.5L15.5 14.5" fill="none" stroke="#FFFFFF" stroke-width="2.2" stroke-linecap="round"/><circle cx="8.5" cy="6.5" r="2.3" fill="#FFFFFF"/><circle cx="8.5" cy="17.5" r="2.3" fill="#FFFFFF"/><circle cx="15.5" cy="14.5" r="2.3" fill="#FFFFFF"/>"##,
        ),
        "npm_pnpm" => (
            r##"<stop offset="0%" stop-color="#CB3837"/><stop offset="100%" stop-color="#E04F3E"/>"##,
            r##"<rect x="3.5" y="6" width="17" height="12" rx="2.4" fill="#FFFFFF"/><path d="M6.5 15V9H10.5V15M8.5 10.8V15M12.5 9H17.5V15M15 10.8V15" fill="none" stroke="#CB3837" stroke-width="1.8" stroke-linecap="square"/>"##,
        ),
        "python_uv" => (
            r##"<stop offset="0%" stop-color="#3776AB"/><stop offset="100%" stop-color="#2B5B84"/>"##,
            r##"<path d="M11.8 3.5H14.5C16.2 3.5 17 4.4 17 6V9.2C17 10.6 15.9 11.6 14.5 11.6H9.5C7.9 11.6 6.8 12.6 6.8 14.1V15.5H5.4C4.2 15.5 3.5 14.5 3.5 12.8V10.6C3.5 8.9 4.5 7.9 6.2 7.9H11.5V6.6H7.2V5.8C7.2 4.3 8.5 3.5 11.8 3.5Z" fill="#FFFFFF"/><path d="M12.2 20.5H9.5C7.8 20.5 7 19.6 7 18V14.8C7 13.4 8.1 12.4 9.5 12.4H14.5C16.1 12.4 17.2 11.4 17.2 9.9V8.5H18.6C19.8 8.5 20.5 9.5 20.5 11.2V13.4C20.5 15.1 19.5 16.1 17.8 16.1H12.5V17.4H16.8V18.2C16.8 19.7 15.5 20.5 12.2 20.5Z" fill="#FFD43B"/><circle cx="9.2" cy="5.7" r="1" fill="#3776AB"/><circle cx="14.8" cy="18.3" r="1" fill="#3776AB"/>"##,
        ),
        "docker" => (
            r##"<stop offset="0%" stop-color="#2496ED"/><stop offset="100%" stop-color="#0D74D1"/>"##,
            r##"<rect x="6" y="9.2" width="2.7" height="2.4" rx="0.5" fill="#FFFFFF"/><rect x="9.4" y="9.2" width="2.7" height="2.4" rx="0.5" fill="#FFFFFF"/><rect x="12.8" y="9.2" width="2.7" height="2.4" rx="0.5" fill="#FFFFFF"/><rect x="9.4" y="6.1" width="2.7" height="2.4" rx="0.5" fill="#FFFFFF"/><rect x="12.8" y="6.1" width="2.7" height="2.4" rx="0.5" fill="#FFFFFF"/><path d="M3.5 12.8H18.5C19.6 12.8 20.5 12 20.8 11.1C21.3 12 21.2 13.4 20.3 14.3C19.2 17.5 16.2 19.2 11.6 19.2C6.8 19.2 3.8 16.8 3.5 12.8Z" fill="#FFFFFF"/>"##,
        ),
        "cargo_go" => (
            r##"<stop offset="0%" stop-color="#00ADD8"/><stop offset="100%" stop-color="#007D9C"/>"##,
            r##"<circle cx="12" cy="12" r="5.2" fill="none" stroke="#FFFFFF" stroke-width="2.3"/><path d="M12 3.5V6.2M12 17.8V20.5M3.5 12H6.2M17.8 12H20.5M6 6L7.9 7.9M16.1 16.1L18 18M18 6L16.1 7.9M7.9 16.1L6 18" fill="none" stroke="#FFFFFF" stroke-width="2.1" stroke-linecap="round"/>"##,
        ),
        "telegram" => (
            r##"<stop offset="0%" stop-color="#2AABEE"/><stop offset="100%" stop-color="#229ED9"/>"##,
            r##"<path d="M20.2 4.6L3.4 11.1C2.6 11.4 2.6 12.5 3.4 12.8L7.6 14.1L16.8 8.3L10.3 14.9L10.1 18.8C10.1 19.4 10.8 19.7 11.2 19.3L13.5 17.1L17.4 19.9C18 20.3 18.8 20 19 19.3L21.3 5.8C21.4 5 20.9 4.3 20.2 4.6Z" fill="#FFFFFF"/>"##,
        ),
        "discord" => (
            r##"<stop offset="0%" stop-color="#5865F2"/><stop offset="100%" stop-color="#4752C4"/>"##,
            r##"<path d="M18.4 6.6C17.1 6 15.8 5.6 14.4 5.4L13.9 6.4C12.6 6.2 11.4 6.2 10.1 6.4L9.6 5.4C8.2 5.6 6.9 6 5.6 6.6C3.4 9.9 2.8 13.1 3.1 16.3C4.6 17.4 6.1 18.1 7.7 18.6L8.7 17.1C8.1 16.9 7.6 16.6 7.1 16.3L7.5 16C10.4 17.3 13.6 17.3 16.5 16L16.9 16.3C16.4 16.6 15.9 16.9 15.3 17.1L16.3 18.6C17.9 18.1 19.4 17.4 20.9 16.3C21.3 12.6 20.2 9.4 18.4 6.6Z" fill="#FFFFFF"/><circle cx="9.1" cy="12.7" r="1.4" fill="#5865F2"/><circle cx="14.9" cy="12.7" r="1.4" fill="#5865F2"/>"##,
        ),
        "slack" => (
            r##"<stop offset="0%" stop-color="#4A154B"/><stop offset="100%" stop-color="#611F69"/>"##,
            r##"<rect x="9.3" y="3.5" width="2.7" height="7.5" rx="1.35" fill="#36C5F0"/><rect x="13" y="9.3" width="7.5" height="2.7" rx="1.35" fill="#2EB67D"/><rect x="12" y="13" width="2.7" height="7.5" rx="1.35" fill="#ECB22E"/><rect x="3.5" y="12" width="7.5" height="2.7" rx="1.35" fill="#E01E5A"/>"##,
        ),
        "notion" => (
            r##"<stop offset="0%" stop-color="#222222"/><stop offset="100%" stop-color="#3F3F46"/>"##,
            r##"<rect x="4.2" y="4.2" width="15.6" height="15.6" rx="2.6" fill="none" stroke="#FFFFFF" stroke-width="1.9"/><path d="M8.6 16.2V7.8L15.4 16.2V7.8" fill="none" stroke="#FFFFFF" stroke-width="2.1" stroke-linecap="round" stroke-linejoin="round"/>"##,
        ),
        "chrome" => (
            r##"<stop offset="0%" stop-color="#FFFFFF"/><stop offset="100%" stop-color="#F1F5F9"/>"##,
            r##"<circle cx="12" cy="12" r="8.8" fill="#FBBC05"/><path d="M12 3.2A8.8 8.8 0 0 1 19.6 7.6H12V3.2Z" fill="#EA4335"/><path d="M4.4 7.6A8.8 8.8 0 0 1 19.6 7.6H12A4.4 4.4 0 0 0 8.2 9.8L4.4 7.6Z" fill="#EA4335"/><path d="M4.4 7.6A8.8 8.8 0 0 0 12 20.8L15.8 14.2A4.4 4.4 0 0 1 8.2 9.8L4.4 7.6Z" fill="#34A853"/><circle cx="12" cy="12" r="4.6" fill="#FFFFFF"/><circle cx="12" cy="12" r="3.4" fill="#4285F4"/>"##,
        ),
        "edge" => (
            r##"<stop offset="0%" stop-color="#0078D4"/><stop offset="100%" stop-color="#00C6B2"/>"##,
            r##"<path d="M18.8 15.2C17.4 18 14.4 19.8 11 19.6C6.4 19.3 3.4 15.2 4.2 10.6C5 6.4 8.8 3.6 13.1 4.1C17.2 4.6 19.8 7.8 19.8 11.4C19.8 12.1 19.2 12.6 18.5 12.6H9.6C9.8 14.4 11.4 15.6 13.4 15.6C15.1 15.6 16.7 15 17.9 14.1" fill="none" stroke="#FFFFFF" stroke-width="2.4" stroke-linecap="round" stroke-linejoin="round"/>"##,
        ),
        "firefox" => (
            r##"<stop offset="0%" stop-color="#FF7139"/><stop offset="55%" stop-color="#E6396F"/><stop offset="100%" stop-color="#7B3FE4"/>"##,
            r##"<circle cx="12" cy="12.4" r="7.4" fill="none" stroke="#FFFFFF" stroke-width="2.3"/><path d="M17.5 7.4C16.2 5.4 13.4 4.4 11.2 5.4C9.4 6.2 8.7 8.4 9.9 10.1C11 11.7 13.6 11.5 14.6 10.2" fill="none" stroke="#FFE066" stroke-width="2.1" stroke-linecap="round"/>"##,
        ),
        "brave_arc" => (
            r##"<stop offset="0%" stop-color="#FB542B"/><stop offset="100%" stop-color="#F59E0B"/>"##,
            r##"<path d="M12 3.4L19 6.6L17.4 15.6L12 20.6L6.6 15.6L5 6.6L12 3.4Z" fill="#FFFFFF" fill-opacity="0.16" stroke="#FFFFFF" stroke-width="2.1" stroke-linejoin="round"/>"##,
        ),
        "steam" => (
            r##"<stop offset="0%" stop-color="#171A21"/><stop offset="55%" stop-color="#1B2838"/><stop offset="100%" stop-color="#2A475E"/>"##,
            r##"<circle cx="15.3" cy="8.7" r="3.4" fill="none" stroke="#FFFFFF" stroke-width="2"/><circle cx="15.3" cy="8.7" r="1.3" fill="#FFFFFF"/><circle cx="8.2" cy="15.6" r="2.7" fill="none" stroke="#FFFFFF" stroke-width="2"/><path d="M12.7 10.6L10.3 13.6M4 13.8L7.4 15.1" fill="none" stroke="#FFFFFF" stroke-width="2.2" stroke-linecap="round"/>"##,
        ),
        "epic" => (
            r##"<stop offset="0%" stop-color="#1F2937"/><stop offset="100%" stop-color="#111827"/>"##,
            r##"<path d="M5.5 4.2H18.5V15.5L12 19.8L5.5 15.5V4.2Z" fill="none" stroke="#FFFFFF" stroke-width="1.9" stroke-linejoin="round"/><path d="M9.4 8.2H14.6M9.4 11.4H13.6M9.4 14.6H14.6M9.4 8.2V14.6" fill="none" stroke="#FFFFFF" stroke-width="1.9" stroke-linecap="round"/>"##,
        ),
        "battlenet" => (
            r##"<stop offset="0%" stop-color="#009AE4"/><stop offset="100%" stop-color="#0066CC"/>"##,
            r##"<ellipse cx="12" cy="12" rx="8.4" ry="3.4" transform="rotate(30 12 12)" fill="none" stroke="#FFFFFF" stroke-width="1.8"/><ellipse cx="12" cy="12" rx="8.4" ry="3.4" transform="rotate(-30 12 12)" fill="none" stroke="#FFFFFF" stroke-width="1.8"/><ellipse cx="12" cy="12" rx="8.4" ry="3.4" transform="rotate(90 12 12)" fill="none" stroke="#FFFFFF" stroke-width="1.8"/><circle cx="12" cy="12" r="2" fill="#FFFFFF"/>"##,
        ),
        _ => (
            r##"<stop offset="0%" stop-color="#3B82F6"/><stop offset="100%" stop-color="#2563EB"/>"##,
            r##"<rect x="5" y="5" width="14" height="14" rx="4" fill="none" stroke="#FFFFFF" stroke-width="2.1"/>"##,
        ),
    };

    format!(
        concat!(
            r#"<svg xmlns="http://www.w3.org/2000/svg" width="36" height="36" viewBox="0 0 36 36" fill="none">"#,
            r#"<defs><linearGradient id="g" x1="0" y1="0" x2="36" y2="36" gradientUnits="userSpaceOnUse">{stops}</linearGradient></defs>"#,
            r#"<rect x="0" y="0" width="36" height="36" rx="11" fill="url(#g)"/>"#,
            r#"<g transform="translate(6.8,6.8) scale(0.933)">{body}</g>"#,
            r#"</svg>"#
        ),
        stops = stops,
        body = body,
    )
}

/// Renders an offline HiDPI squircle brand emblem for any of the 23 curated App Bundles
/// (`antigravity`, `cursor`, `vscode`, `chrome`, `telegram`, `discord`, `steam`, etc.).
pub fn app_brand_icon(bundle_id: &str, size: f32) -> El {
    let side = size.max(16.0);
    let key_id = canonical_brand_id(bundle_id);
    let px_bucket = raster_bucket(side);
    let key = (key_id, px_bucket);

    let pixels = {
        let mut cache = BRAND_ICON_CACHE
            .lock()
            .unwrap_or_else(std::sync::PoisonError::into_inner);
        if let Some(existing) = cache.get(&key) {
            Some(existing.clone())
        } else {
            let svg = app_brand_icon_svg(key_id);
            let decoded = svg_rgba_with_options(svg.as_bytes(), &SvgRasterOptions::new(px_bucket))
                .ok()
                .map(|(w, h, rgba)| Pixels::from_rgba(w, h, rgba));
            if let Some(ref p) = decoded {
                if cache.len() >= MAX_BRAND_ICON_CACHE {
                    cache.clear();
                }
                cache.insert(key, p.clone());
            }
            decoded
        }
    };

    let radius = (side * 0.30).round();
    if let Some(px) = pixels {
        el().size(side, side)
            .radius(radius)
            .continuous_corners()
            .pixels_fit(&px, SurfaceFit::Fill)
            .a11y_hidden()
    } else {
        el().size(side, side)
            .radius(radius)
            .continuous_corners()
            .fill(Color::srgb(0x2563EB))
            .center()
            .child(hac_icon(HacGlyph::Apps, side * 0.56, Color::WHITE, false))
            .a11y_hidden()
    }
}

const MAX_DATA_URI_ICON_CACHE: usize = 256;
const MAX_DATA_URI_BYTES: usize = 512 * 1024;

#[derive(Default)]
struct DataUriIconCache {
    map: HashMap<(u64, u64, usize), Option<Pixels>>,
    order: VecDeque<(u64, u64, usize)>,
}

impl DataUriIconCache {
    fn get_or_decode(&mut self, data_uri: &str) -> Option<Pixels> {
        let key = data_uri_cache_key(data_uri);
        if let Some(existing) = self.map.get(&key) {
            return existing.clone();
        }
        let decoded = decode_data_uri_to_pixels(data_uri);
        if self.map.len() >= MAX_DATA_URI_ICON_CACHE
            && let Some(oldest) = self.order.pop_front()
        {
            self.map.remove(&oldest);
        }
        self.order.push_back(key);
        self.map.insert(key, decoded.clone());
        decoded
    }
}

static DATA_URI_ICON_CACHE: LazyLock<Mutex<DataUriIconCache>> =
    LazyLock::new(|| Mutex::new(DataUriIconCache::default()));

fn data_uri_cache_key(s: &str) -> (u64, u64, usize) {
    let bytes = s.as_bytes();
    let len = bytes.len();
    let mut h1 = std::collections::hash_map::DefaultHasher::new();
    len.hash(&mut h1);
    if len <= 256 {
        bytes.hash(&mut h1);
        let primary = h1.finish();
        let mut h2: u64 = 0xcbf29ce484222325 ^ (len as u64);
        for &b in bytes {
            h2 ^= u64::from(b);
            h2 = h2.wrapping_mul(0x100000001b3);
        }
        return (h2, primary, len);
    }

    // O(1) 256-byte sampled fingerprint (head + two interior windows + tail) avoids scanning
    // multi-KB base64 PNG strings twice on every view build while keeping collision safety
    // across distinct icons sharing identical PNG IHDR prefixes.
    let w1 = len / 3;
    let w2 = (len * 2) / 3;
    let head = &bytes[..64];
    let mid1 = &bytes[w1..w1 + 64];
    let mid2 = &bytes[w2.min(len - 64)..w2.min(len - 64) + 64];
    let tail = &bytes[len - 64..];

    head.hash(&mut h1);
    mid1.hash(&mut h1);
    mid2.hash(&mut h1);
    tail.hash(&mut h1);
    let sip = h1.finish();

    let mut fnv: u64 = 0xcbf29ce484222325 ^ (len as u64);
    for slice in [head, mid1, mid2, tail] {
        for &b in slice {
            fnv ^= u64::from(b);
            fnv = fnv.wrapping_mul(0x100000001b3);
        }
    }
    (fnv, sip, len)
}

fn decode_base64_standard(input: &str) -> Option<Vec<u8>> {
    let mut out = Vec::with_capacity((input.len() / 4).saturating_mul(3));
    let mut buf: u32 = 0;
    let mut bits: u8 = 0;
    let mut seen_pad = false;

    for &b in input.as_bytes() {
        if b.is_ascii_whitespace() {
            continue;
        }
        if b == b'=' {
            seen_pad = true;
            continue;
        }
        if seen_pad {
            return None;
        }
        let val: u32 = match b {
            b'A'..=b'Z' => u32::from(b - b'A'),
            b'a'..=b'z' => u32::from(b - b'a') + 26,
            b'0'..=b'9' => u32::from(b - b'0') + 52,
            b'+' | b'-' => 62,
            b'/' | b'_' => 63,
            _ => return None,
        };
        buf = (buf << 6) | val;
        bits += 6;
        if bits >= 8 {
            bits -= 8;
            out.push(((buf >> bits) & 0xFF) as u8);
            if out.len() > MAX_DATA_URI_BYTES {
                return None;
            }
        }
    }

    if bits >= 6 {
        return None;
    }
    Some(out)
}

fn decode_data_uri_to_pixels(data_uri: &str) -> Option<Pixels> {
    let trimmed = data_uri.trim();
    if trimmed.is_empty() || trimmed.len() > MAX_DATA_URI_BYTES.saturating_mul(2) {
        return None;
    }
    let (header, payload) = trimmed.split_once(',')?;
    let header_lower = header.to_ascii_lowercase();
    if !header_lower.starts_with("data:image/") || !header_lower.contains(";base64") {
        return None;
    }
    let bytes = decode_base64_standard(payload)?;
    if bytes.is_empty() {
        return None;
    }
    let img = image::load_from_memory(&bytes).ok()?;
    let rgba = img.to_rgba8();
    let (w, h) = rgba.dimensions();
    if w == 0 || h == 0 || w > 1024 || h > 1024 {
        return None;
    }
    Some(Pixels::from_rgba(w, h, rgba.into_raw()))
}

/// Pure-CPU decoder/renderer for OS-extracted `data:image/png;base64,...` app icons backed by a
/// bounded 256-entry LRU `rune::Pixels` cache (`#![forbid(unsafe_code)]`, 0 new deps, 0 `NeedsGpu`).
///
/// Returns `None` when `data_uri` is empty, malformed, oversized, or fails PNG/image decoding
/// (negative-cached so invalid strings never re-decode on subsequent frames).
pub fn app_data_uri_icon(data_uri: &str, size: f32) -> Option<El> {
    let px = {
        let mut cache = DATA_URI_ICON_CACHE
            .lock()
            .unwrap_or_else(std::sync::PoisonError::into_inner);
        cache.get_or_decode(data_uri)?
    };
    let side = size.max(12.0);
    let radius = (side * 0.30).round();
    Some(
        el().size(side, side)
            .radius(radius)
            .continuous_corners()
            .pixels_fit(&px, SurfaceFit::Fit)
            .a11y_hidden(),
    )
}

/// Renders an OS-extracted `icon_data` PNG when present and valid, falling back to a calm neutral
/// `t.block` squircle tile containing `fallback_glyph` in `t.text_muted` (1:1 Electron
/// `PerAppScopeView.tsx` installed/running cards & `TrafficStatsPage.tsx` app rows).
pub fn app_icon_tile(
    theme: &HacTheme,
    icon_data: Option<&str>,
    fallback_glyph: HacGlyph,
    size: f32,
    radius: f32,
    glyph_size: f32,
) -> El {
    let side = size.max(16.0);
    if let Some(uri) = icon_data
        && let Some(px) = {
            let mut cache = DATA_URI_ICON_CACHE
                .lock()
                .unwrap_or_else(std::sync::PoisonError::into_inner);
            cache.get_or_decode(uri)
        }
    {
        return el()
            .size(side, side)
            .radius(radius)
            .continuous_corners()
            .pixels_fit(&px, SurfaceFit::Fit)
            .a11y_hidden();
    }

    let t = &theme.tokens;
    el().size(side, side)
        .radius(radius)
        .continuous_corners()
        .fill(t.block)
        .center()
        .child(hac_icon(fallback_glyph, glyph_size, t.text_muted, false))
        .a11y_hidden()
}

/// 1:1 Electron `AppBundleIcon`: renders the real installed executable's `icon_data` when available,
/// falling back to the curated vector squircle emblem [`app_brand_icon`].
pub fn app_bundle_icon(bundle_id: &str, icon_data: Option<&str>, size: f32) -> El {
    if let Some(uri) = icon_data
        && let Some(el_icon) = app_data_uri_icon(uri, size)
    {
        return el_icon;
    }
    app_brand_icon(bundle_id, size)
}
