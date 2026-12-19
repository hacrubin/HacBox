//! Page view dispatchers split cleanly into two zero-overlap modules for Wave 3B:
//! - `core_pages`: Dashboard, Proxies, Policy Groups, Profiles, Routing, App Proxy
//! - `tool_pages`: Traffic Stats, Connections, Logs, Tailscale, Cloud Sync, Settings, Updates, Modals

pub mod core_pages;
pub mod tool_pages;

use hacbox_ui::{HacTheme, UiStrings};
use rune::{Cx, El};

use crate::app_state::{HacAppState, NavPage};

/// Routes the active `NavPage` to its page builder function.
pub fn view_active_page(
    state: &HacAppState,
    theme: &HacTheme,
    s: &'static UiStrings,
    cx: &mut Cx<HacAppState>,
    layer: &mut Vec<El>,
) -> El {
    match state.page {
        NavPage::Dashboard => core_pages::view_dashboard(state, theme, s, cx, layer),
        NavPage::Proxies => core_pages::view_proxies(state, theme, s, cx, layer),
        NavPage::PolicyGroups => core_pages::view_policy_groups(state, theme, s, cx, layer),
        NavPage::Profiles => core_pages::view_profiles(state, theme, s, cx, layer),
        NavPage::Routing => core_pages::view_routing(state, theme, s, cx, layer),
        NavPage::AppProxy => core_pages::view_app_proxy(state, theme, s, cx, layer),
        NavPage::TrafficStats => tool_pages::view_traffic_stats(state, theme, s, cx, layer),
        NavPage::Connections => tool_pages::view_connections(state, theme, s, cx, layer),
        NavPage::Logs => tool_pages::view_logs(state, theme, s, cx, layer),
        NavPage::Tailscale => tool_pages::view_tailscale(state, theme, s, cx, layer),
        NavPage::CloudSync => tool_pages::view_cloud_sync(state, theme, s, cx, layer),
        NavPage::Settings => tool_pages::view_settings(state, theme, s, cx, layer),
        NavPage::Updates => tool_pages::view_updates(state, theme, s, cx, layer),
    }
}
