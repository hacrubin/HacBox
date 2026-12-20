//! Page view dispatchers split cleanly into two zero-overlap modules for Wave 3B:
//! - `core_pages`: Dashboard, Proxies, Policy Groups, Profiles, Routing, App Proxy
//! - `tool_pages`: Traffic Stats, Connections, Logs, Tailscale, Cloud Sync, Settings, Updates, Modals

pub mod core_pages;
pub mod tool_pages;

use hacbox_ui::{HacTheme, UiStrings};
use rune::{Cx, El};

use crate::app_state::{HacAppState, NavPage};

/// Routes the active `NavPage` to its page builder function (handling the Tools
/// `PrismSplitWorkspace` cleanly while keeping all `core_pages::view_*` contracts intact).
pub fn view_active_page(
    state: &HacAppState,
    theme: &HacTheme,
    s: &'static UiStrings,
    cx: &mut Cx<HacAppState>,
    layer: &mut Vec<El>,
    stage_width: f32,
) -> El {
    // Standalone Settings (pushed from Dashboard gear) renders full-stage outside the Tools Split.
    if state.page == NavPage::Settings && state.settings_standalone {
        return tool_pages::view_settings(state, theme, s, cx, layer);
    }
    if state.page.is_tool_hub_member() {
        return tool_pages::view_tools_workspace(state, theme, s, cx, layer, stage_width);
    }
    match state.page {
        NavPage::Dashboard => core_pages::view_dashboard(state, theme, s, cx, layer),
        NavPage::Proxies => core_pages::view_proxies(state, theme, s, cx, layer),
        NavPage::PolicyGroups => core_pages::view_policy_groups(state, theme, s, cx, layer),
        NavPage::Profiles => core_pages::view_profiles(state, theme, s, cx, layer),
        _ => tool_pages::view_tools_workspace(state, theme, s, cx, layer, stage_width),
    }
}
