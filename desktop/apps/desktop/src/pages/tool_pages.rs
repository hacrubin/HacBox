//! Telemetry, diagnostics, system & modal screens (Wave 3B exclusive slice B):
//! Traffic Stats, Connections, Logs, Tailscale, Cloud Sync, Settings, Updates, and Active Modals.
//!
//! All function signatures are stable contracts wired into `pages::view_active_page` and `main.rs`.

#[path = "tools/agent.rs"]
mod agent;
#[path = "tools/hub.rs"]
mod hub;
#[path = "tools/modals.rs"]
mod modals;
#[path = "tools/services.rs"]
mod services;
#[path = "tools/settings.rs"]
mod settings;
#[path = "tools/telemetry.rs"]
mod telemetry;

pub use hub::{show_embedded_detail_header, view_standalone_tool_page, view_tools_workspace};
pub use modals::view_active_modal;
pub use services::{view_cloud_sync, view_tailscale};
pub use settings::{view_settings, view_singbox_dashboard, view_updates};
pub use telemetry::{view_connections, view_logs, view_traffic_stats};
