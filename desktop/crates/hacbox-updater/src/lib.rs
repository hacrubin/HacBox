pub mod feed;
pub mod models;
pub mod network;
pub mod trust;
pub mod updater;

pub use feed::{
    RawGitHubAsset, RawGitHubRelease, decode_github_releases, decode_static_feed,
    decode_static_feed_with_preference, fetch_from_github_api,
    fetch_from_github_api_with_preference, select_assets_for_target,
    select_assets_for_target_with_preference,
};
pub use models::{
    AUTO_CHECK_FAILURE_RETRY_MS, AUTO_CHECK_SUCCESS_COOLDOWN_MS, AutoCheckTrigger,
    DesktopReleaseInfo, DesktopUpdatePhase, DesktopUpdateState, GITHUB_OWNER,
    GITHUB_RELEASES_API_URL, GITHUB_RELEASES_URL, GITHUB_REPO, PROXY_RETRY_MIN_INTERVAL_MS,
    ReleaseAssetInfo, STATIC_FEED_SCHEMA_VERSION, STATIC_UPDATE_FEED_URL,
};
pub use network::{
    CHECK_TIMEOUT_MS, CancelToken, HttpResponseStream, MAX_METADATA_BYTES, NetworkTimings,
    PROXY_HEDGE_DELAY_MS, REQUEST_TIMEOUT_MS, UpdateNetError, UpdateTransport, UreqTransport,
    fetch_update_metadata, pick_failure, read_metadata_response,
};
pub use trust::{
    is_trusted_release_download_url, is_trusted_release_html_url, normalize_sha256,
    parse_sha256_for_asset, sha256_file,
};
pub use updater::{
    CanAutoCheckFn, CheckOptions, ClockFn, DesktopUpdater, DesktopUpdaterConfig, ProxyPortFn,
    QuitForUpdateFn, StateChangeFn,
};
