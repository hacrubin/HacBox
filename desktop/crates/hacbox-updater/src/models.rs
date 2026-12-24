use serde::{Deserialize, Serialize};

pub const GITHUB_OWNER: &str = "hacrubin";
pub const GITHUB_REPO: &str = "HacBox";
pub const GITHUB_RELEASES_URL: &str = "https://github.com/hacrubin/HacBox/releases";
pub const GITHUB_RELEASES_API_URL: &str =
    "https://api.github.com/repos/hacrubin/HacBox/releases?per_page=20";
pub const STATIC_UPDATE_FEED_URL: &str = "https://hacrubin.github.io/HacBox/updates/latest.json";

pub const STATIC_FEED_SCHEMA_VERSION: u32 = 1;
pub const AUTO_CHECK_SUCCESS_COOLDOWN_MS: i64 = 12 * 60 * 60 * 1000;
pub const AUTO_CHECK_FAILURE_RETRY_MS: i64 = 10 * 60 * 1000;
pub const PROXY_RETRY_MIN_INTERVAL_MS: i64 = 60 * 1000;

#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum AutoCheckTrigger {
    Startup,
    Foreground,
    Resume,
    Periodic,
    ProxyConnected,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize, Default)]
#[serde(rename_all = "camelCase")]
pub struct ReleaseAssetInfo {
    #[serde(default)]
    pub asset_id: String,
    #[serde(default)]
    pub name: String,
    #[serde(default)]
    pub size: u64,
    #[serde(default)]
    pub download_url: String,
    #[serde(default)]
    pub sha256: String,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize, Default)]
#[serde(rename_all = "camelCase")]
pub struct DesktopReleaseInfo {
    #[serde(default)]
    pub latest_tag: String,
    #[serde(default)]
    pub latest_version: String,
    #[serde(default)]
    pub sing_box_version: String,
    #[serde(default)]
    pub published_at: String,
    #[serde(default)]
    pub prerelease: bool,
    #[serde(default)]
    pub release_notes: String,
    #[serde(default)]
    pub html_url: String,
    #[serde(default)]
    pub update_asset: Option<ReleaseAssetInfo>,
    #[serde(default)]
    pub installer_asset: Option<ReleaseAssetInfo>,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, Serialize, Deserialize, Default)]
#[serde(rename_all = "SCREAMING_SNAKE_CASE")]
pub enum DesktopUpdatePhase {
    #[default]
    Idle,
    Checking,
    Downloading,
    Paused,
    Verifying,
    Ready,
    Installing,
    Failed,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize, Default)]
#[serde(rename_all = "camelCase")]
pub struct DesktopUpdateState {
    #[serde(default)]
    pub phase: DesktopUpdatePhase,
    #[serde(default)]
    pub current_version: String,
    #[serde(default)]
    pub checked_at_ms: i64,
    #[serde(default)]
    pub has_update: bool,
    #[serde(default)]
    pub release: Option<DesktopReleaseInfo>,
    #[serde(default)]
    pub downloaded_bytes: u64,
    #[serde(default)]
    pub total_bytes: u64,
    #[serde(default)]
    pub speed_bytes_per_sec: u64,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub via_proxy: Option<bool>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub sha256_verified: Option<bool>,
    #[serde(default)]
    pub ready_file_path: String,
    #[serde(default)]
    pub target_version: String,
    #[serde(default)]
    pub download_validator: String,
    #[serde(default)]
    pub error: Option<String>,
    /// Monotonic in-memory state revision assigned under `UpdaterInner` lock so UI/tray
    /// listeners can drop stale out-of-order emissions without holding locks during callbacks.
    #[serde(skip)]
    pub revision: u64,
}
