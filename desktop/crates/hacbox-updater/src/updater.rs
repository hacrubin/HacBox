use std::collections::BTreeMap;
use std::fs::{self, File, OpenOptions};
use std::io::{Read, Write};
use std::path::{Path, PathBuf};
use std::sync::{Arc, Condvar, Mutex};
use std::thread;
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};

use hacbox_platform::{
    AppPaths, DesktopTarget, UpdateApplier, UpdateApplyOutcome, UpdateApplyRequest, compare_semver,
};

use crate::feed::{decode_static_feed_with_preference, fetch_from_github_api_with_preference};
use crate::models::{
    AUTO_CHECK_FAILURE_RETRY_MS, AUTO_CHECK_SUCCESS_COOLDOWN_MS, AutoCheckTrigger,
    DesktopReleaseInfo, DesktopUpdatePhase, DesktopUpdateState, GITHUB_RELEASES_API_URL,
    PROXY_RETRY_MIN_INTERVAL_MS, ReleaseAssetInfo, STATIC_UPDATE_FEED_URL,
};
use crate::network::{
    CancelToken, HttpResponseStream, NetworkTimings, UpdateNetError, UpdateTransport,
    UreqTransport, fetch_update_metadata,
};
use crate::trust::sha256_file;

pub type ClockFn = Arc<dyn Fn() -> i64 + Send + Sync>;
pub type ProxyPortFn = Arc<dyn Fn() -> Result<u16, String> + Send + Sync>;
pub type StateChangeFn = Arc<dyn Fn(DesktopUpdateState) + Send + Sync>;
pub type QuitForUpdateFn = Arc<dyn Fn() + Send + Sync>;
pub type CanAutoCheckFn = Arc<dyn Fn() -> bool + Send + Sync>;

#[derive(Clone)]
pub struct DesktopUpdaterConfig {
    pub current_version: String,
    pub target: DesktopTarget,
    /// Ordered preferred asset keys (e.g. `["linux-x64-deb", ...]` for Linux `.deb` installs).
    /// When empty, falls back to `select_assets_for_target`'s platform default.
    pub preferred_update_asset_keys: Vec<String>,
    pub updates_dir: PathBuf,
    pub data_dir: PathBuf,
    /// On macOS the presence of --data-dir selects an isolated desktop, even
    /// when it names the normal profile.
    pub explicit_data_dir: bool,
    pub executable_path: PathBuf,
    pub core_binary_path: PathBuf,
    pub is_packaged: bool,
    pub feed_url: Option<String>,
    pub api_url: String,
    pub timings: NetworkTimings,
    pub now: ClockFn,
    pub get_proxy_port: ProxyPortFn,
    pub transport: Arc<dyn UpdateTransport>,
    pub applier: Option<Arc<dyn UpdateApplier>>,
    pub on_state_change: Option<StateChangeFn>,
    pub on_quit_for_update: Option<QuitForUpdateFn>,
}

impl DesktopUpdaterConfig {
    pub fn from_app_paths(
        current_version: impl Into<String>,
        paths: &AppPaths,
        explicit_data_dir: bool,
        get_proxy_port: ProxyPortFn,
        applier: Option<Arc<dyn UpdateApplier>>,
    ) -> Self {
        Self {
            current_version: current_version.into(),
            target: DesktopTarget::current(),
            preferred_update_asset_keys: Vec::new(),
            updates_dir: paths.updates_dir.clone(),
            data_dir: paths.data_dir.clone(),
            explicit_data_dir,
            executable_path: paths.executable_path.clone(),
            core_binary_path: paths.core_binary_path.clone(),
            is_packaged: paths.is_packaged,
            feed_url: Some(STATIC_UPDATE_FEED_URL.to_string()),
            api_url: GITHUB_RELEASES_API_URL.to_string(),
            timings: NetworkTimings::default(),
            now: Arc::new(|| {
                SystemTime::now()
                    .duration_since(UNIX_EPOCH)
                    .map(|d| d.as_millis() as i64)
                    .unwrap_or(0)
            }),
            get_proxy_port,
            transport: Arc::new(UreqTransport),
            applier,
            on_state_change: None,
            on_quit_for_update: None,
        }
    }

    fn relaunch_args(&self) -> Vec<String> {
        let include_dir = if self.target == DesktopTarget::MacOsArm64 {
            self.explicit_data_dir
        } else {
            let default_dir = hacbox_platform::default_os_data_dir();
            let configured_dir =
                hacbox_platform::read_custom_data_dir(&default_dir).unwrap_or(default_dir);
            !hacbox_platform::paths_equal(&self.data_dir, &configured_dir)
        };
        let mut args = Vec::new();
        if include_dir && !self.data_dir.as_os_str().is_empty() {
            args.push("--data-dir".into());
            args.push(self.data_dir.to_string_lossy().into_owned());
        }
        args.push("--show".into());
        args
    }
}

#[derive(Clone)]
pub struct CheckOptions {
    pub silent: bool,
    pub trigger: AutoCheckTrigger,
    pub can_auto_check: Option<CanAutoCheckFn>,
}

impl Default for CheckOptions {
    fn default() -> Self {
        Self {
            silent: false,
            trigger: AutoCheckTrigger::Startup,
            can_auto_check: None,
        }
    }
}

#[derive(Clone, Copy)]
struct PrevProxyRetryState {
    used: bool,
    last_at: i64,
    last_attempt_at: i64,
}

struct UpdaterInner {
    state: DesktopUpdateState,
    // A saved state.json is a download cache, never proof of release origin.
    // Only entries returned by the validated feed/API during this process count.
    mac_release: Option<(String, String)>,
    state_revision: u64,
    checking_active: bool,
    downloading_active: bool,
    check_cancel: Option<CancelToken>,
    download_cancel: Option<CancelToken>,
    check_seq: u64,
    download_seq: u64,
    download_cancelled: bool,
    check_silent_only: bool,
    active_check_used_proxy: bool,
    last_auto_attempt_at_ms: i64,
    last_proxy_retry_at_ms: i64,
    proxy_retry_used_since_last_success: bool,
    pending_proxy_retry: Option<Option<CanAutoCheckFn>>,
}

/// Complete desktop updater state machine mirroring `desktop/src/main/updater.ts`
/// for Windows, Linux and macOS.
pub struct DesktopUpdater {
    config: DesktopUpdaterConfig,
    state_path: PathBuf,
    inner: Arc<Mutex<UpdaterInner>>,
    check_cv: Arc<Condvar>,
    download_cv: Arc<Condvar>,
}

impl DesktopUpdater {
    pub fn new(config: DesktopUpdaterConfig) -> Arc<Self> {
        let _ = fs::create_dir_all(&config.updates_dir);
        let state_path = config.updates_dir.join("state.json");
        let initial =
            load_persisted_state(&config.updates_dir, &state_path, &config.current_version);
        Arc::new(Self {
            config,
            state_path,
            inner: Arc::new(Mutex::new(UpdaterInner {
                state: initial,
                mac_release: None,
                state_revision: 0,
                checking_active: false,
                downloading_active: false,
                check_cancel: None,
                download_cancel: None,
                check_seq: 0,
                download_seq: 0,
                download_cancelled: false,
                check_silent_only: false,
                active_check_used_proxy: false,
                last_auto_attempt_at_ms: 0,
                last_proxy_retry_at_ms: 0,
                proxy_retry_used_since_last_success: false,
                pending_proxy_retry: None,
            })),
            check_cv: Arc::new(Condvar::new()),
            download_cv: Arc::new(Condvar::new()),
        })
    }

    pub fn get_state(&self) -> DesktopUpdateState {
        self.inner.lock().unwrap().state.clone()
    }

    pub fn clear_pending_auto_retries(&self) {
        self.inner.lock().unwrap().pending_proxy_retry = None;
    }

    pub fn is_package_busy(&self) -> bool {
        let st = self.inner.lock().unwrap();
        is_package_busy_locked(&st)
    }

    fn emit(&self, snap: DesktopUpdateState) {
        if let Some(cb) = &self.config.on_state_change {
            cb(snap);
        }
    }

    fn update_state<F>(&self, persist: bool, mutate: F) -> DesktopUpdateState
    where
        F: FnOnce(&mut DesktopUpdateState),
    {
        let snap = {
            let mut inner = self.inner.lock().unwrap();
            mutate(&mut inner.state);
            inner.state_revision += 1;
            inner.state.revision = inner.state_revision;
            let snap = inner.state.clone();
            if persist && let Ok(text) = serde_json::to_string_pretty(&snap) {
                let _ = fs::write(&self.state_path, text);
            }
            snap
        };
        self.emit(snap.clone());
        snap
    }

    fn update_state_if_download_current<F>(
        &self,
        dl_seq: u64,
        persist: bool,
        mutate: F,
    ) -> Option<DesktopUpdateState>
    where
        F: FnOnce(&mut DesktopUpdateState),
    {
        let snap = {
            let mut inner = self.inner.lock().unwrap();
            if inner.download_seq != dl_seq {
                return None;
            }
            mutate(&mut inner.state);
            inner.state_revision += 1;
            inner.state.revision = inner.state_revision;
            let snap = inner.state.clone();
            if persist && let Ok(text) = serde_json::to_string_pretty(&snap) {
                let _ = fs::write(&self.state_path, text);
            }
            snap
        };
        self.emit(snap.clone());
        Some(snap)
    }

    fn partial_path(&self, version: &str) -> PathBuf {
        partial_path_for(&self.config.updates_dir, version)
    }

    fn ready_path(&self, version: &str, file_name: &str) -> PathBuf {
        let safe_ver: String = version
            .chars()
            .map(|c| {
                if c.is_ascii_alphanumeric() || matches!(c, '.' | '_' | '-') {
                    c
                } else {
                    '_'
                }
            })
            .collect();
        let lower = file_name.to_ascii_lowercase();
        let ext = if lower.ends_with(".msi") {
            ".msi"
        } else if lower.ends_with(".dmg") {
            ".dmg"
        } else if lower.ends_with(".appimage") {
            ".AppImage"
        } else if lower.ends_with(".deb") {
            ".deb"
        } else if lower.ends_with(".tar.gz") {
            ".tar.gz"
        } else {
            ".zip"
        };
        self.config.updates_dir.join(format!(
            "HacBox-{safe_ver}-{}{ext}",
            self.config.target.feed_key()
        ))
    }

    fn cleanup_update_files(&self, keep: Option<&Path>) {
        cleanup_update_files_in(&self.config.updates_dir, keep);
    }

    fn is_static_feed_stale_or_conflicting(&self, candidate: &DesktopReleaseInfo) -> bool {
        let inner = self.inner.lock().unwrap();
        let known_ver = inner
            .state
            .release
            .as_ref()
            .map(|r| r.latest_version.as_str())
            .unwrap_or("");
        if !known_ver.is_empty()
            && compare_semver(&candidate.latest_version, known_ver) == std::cmp::Ordering::Less
        {
            return true;
        }
        if matches!(
            inner.state.phase,
            DesktopUpdatePhase::Ready | DesktopUpdatePhase::Paused
        ) && !inner.state.target_version.is_empty()
        {
            let cmp = compare_semver(&candidate.latest_version, &inner.state.target_version);
            if cmp == std::cmp::Ordering::Less {
                return true;
            }
            if cmp == std::cmp::Ordering::Equal
                && let (Some(prev_asset), Some(next_asset)) = (
                    inner
                        .state
                        .release
                        .as_ref()
                        .and_then(|r| r.update_asset.as_ref()),
                    candidate.update_asset.as_ref(),
                )
            {
                let same_asset = prev_asset.name == next_asset.name
                    && (prev_asset.asset_id.is_empty()
                        || next_asset.asset_id.is_empty()
                        || prev_asset.asset_id == next_asset.asset_id)
                    && prev_asset.sha256 == next_asset.sha256;
                if !same_asset {
                    return true;
                }
            }
        }
        false
    }

    /// Executes an update check (blocking caller until completion, sharing single-flight check).
    pub fn check(self: &Arc<Self>, opts: CheckOptions) -> DesktopUpdateState {
        let now = (self.config.now)();
        let (seq, cancel, prev_retry_state, prev_phase, prev_error, prev_asset) = {
            let mut inner = self.inner.lock().unwrap();
            if is_package_busy_locked(&inner) {
                return inner.state.clone();
            }
            let prev_retry = PrevProxyRetryState {
                used: inner.proxy_retry_used_since_last_success,
                last_at: inner.last_proxy_retry_at_ms,
                last_attempt_at: inner.last_auto_attempt_at_ms,
            };

            if opts.silent {
                let checked_at = inner.state.checked_at_ms;
                if checked_at > 0
                    && now >= checked_at
                    && now - checked_at < AUTO_CHECK_SUCCESS_COOLDOWN_MS
                {
                    return inner.state.clone();
                }
                let proxy_cooling = inner.last_proxy_retry_at_ms > 0
                    && now >= inner.last_proxy_retry_at_ms
                    && now - inner.last_proxy_retry_at_ms < PROXY_RETRY_MIN_INTERVAL_MS;

                if inner.checking_active {
                    if opts.trigger == AutoCheckTrigger::ProxyConnected
                        && !inner.active_check_used_proxy
                        && !inner.proxy_retry_used_since_last_success
                        && !proxy_cooling
                    {
                        inner.pending_proxy_retry = Some(opts.can_auto_check.clone());
                    }
                    while inner.checking_active {
                        inner = self.check_cv.wait(inner).unwrap();
                    }
                    return inner.state.clone();
                }

                if opts.trigger == AutoCheckTrigger::ProxyConnected {
                    if inner.proxy_retry_used_since_last_success || proxy_cooling {
                        return inner.state.clone();
                    }
                    inner.proxy_retry_used_since_last_success = true;
                    inner.last_proxy_retry_at_ms = now;
                    inner.last_auto_attempt_at_ms = now;
                } else {
                    let attempt_cooling = inner.last_auto_attempt_at_ms > 0
                        && now >= inner.last_auto_attempt_at_ms
                        && now - inner.last_auto_attempt_at_ms < AUTO_CHECK_FAILURE_RETRY_MS;
                    if attempt_cooling {
                        return inner.state.clone();
                    }
                    inner.last_auto_attempt_at_ms = now;
                }
                inner.pending_proxy_retry = None;
            } else if inner.checking_active {
                let upgrade_ui = if inner.check_silent_only {
                    inner.check_silent_only = false;
                    inner.state.phase = DesktopUpdatePhase::Checking;
                    inner.state.error = None;
                    Some(inner.state.clone())
                } else {
                    None
                };
                if let Some(snap) = upgrade_ui {
                    drop(inner);
                    self.emit(snap);
                    inner = self.inner.lock().unwrap();
                }
                while inner.checking_active {
                    inner = self.check_cv.wait(inner).unwrap();
                }
                return inner.state.clone();
            }

            inner.check_seq += 1;
            let seq = inner.check_seq;
            inner.checking_active = true;
            inner.check_silent_only = opts.silent;
            inner.active_check_used_proxy = false;
            let cancel = CancelToken::new();
            inner.check_cancel = Some(cancel.clone());
            let prev_phase = inner.state.phase;
            let prev_error = inner.state.error.clone();
            let prev_asset = inner
                .state
                .release
                .as_ref()
                .and_then(|r| r.update_asset.clone());
            (seq, cancel, prev_retry, prev_phase, prev_error, prev_asset)
        };

        let result = self.run_check(
            seq,
            opts.trigger,
            cancel,
            prev_retry_state,
            prev_phase,
            prev_error,
            prev_asset,
        );

        let (follow_up_proxy_retry, should_notify) = {
            let mut inner = self.inner.lock().unwrap();
            let is_current = inner.check_seq == seq && inner.checking_active;
            let used_proxy = inner.active_check_used_proxy;
            let queued = if is_current {
                inner.pending_proxy_retry.take()
            } else {
                None
            };
            if is_current {
                inner.checking_active = false;
                inner.check_cancel = None;
                inner.check_silent_only = false;
                inner.active_check_used_proxy = false;
            }
            let checked_at = inner.state.checked_at_ms;
            let now_after = (self.config.now)();
            let within_cooldown = checked_at > 0
                && now_after >= checked_at
                && now_after - checked_at < AUTO_CHECK_SUCCESS_COOLDOWN_MS;
            let follow_up = if let Some(can_auto_fn) = queued
                && !used_proxy
                && !is_package_busy_locked(&inner)
                && !within_cooldown
            {
                let allowed = can_auto_fn.as_ref().is_none_or(|f| f());
                if allowed { Some(can_auto_fn) } else { None }
            } else {
                None
            };
            (follow_up, is_current)
        };
        if should_notify {
            self.check_cv.notify_all();
        }
        if let Some(can_auto_check) = follow_up_proxy_retry {
            let me = Arc::clone(self);
            thread::spawn(move || {
                let _ = me.check(CheckOptions {
                    silent: true,
                    trigger: AutoCheckTrigger::ProxyConnected,
                    can_auto_check,
                });
            });
        }

        result
    }

    #[allow(clippy::too_many_arguments)]
    fn run_check(
        &self,
        seq: u64,
        trigger: AutoCheckTrigger,
        cancel: CancelToken,
        prev_retry_state: PrevProxyRetryState,
        prev_phase: DesktopUpdatePhase,
        prev_error: Option<String>,
        prev_asset: Option<ReleaseAssetInfo>,
    ) -> DesktopUpdateState {
        let is_silent_start = self.inner.lock().unwrap().check_silent_only;
        if !is_silent_start {
            self.update_state(false, |st| {
                st.phase = DesktopUpdatePhase::Checking;
                st.error = None;
            });
        }

        let deadline = Instant::now() + self.config.timings.check_timeout;
        let fetch_res: Result<Option<DesktopReleaseInfo>, UpdateNetError> = (|| {
            cancel.check()?;
            let proxy_port = (self.config.get_proxy_port)().map_err(UpdateNetError::Transport)?;
            if Instant::now() >= deadline {
                return Err(UpdateNetError::Timeout("检查更新超时，请稍后重试".into()));
            }
            cancel.check()?;
            {
                let mut inner = self.inner.lock().unwrap();
                if seq != inner.check_seq || is_package_busy_locked(&inner) {
                    return Err(UpdateNetError::Cancelled("superseded".into()));
                }
                if trigger == AutoCheckTrigger::ProxyConnected
                    && inner.check_silent_only
                    && proxy_port == 0
                {
                    inner.proxy_retry_used_since_last_success = prev_retry_state.used;
                    inner.last_proxy_retry_at_ms = prev_retry_state.last_at;
                    inner.last_auto_attempt_at_ms = prev_retry_state.last_attempt_at;
                    return Err(UpdateNetError::Cancelled("proxy_disconnected".into()));
                }
                inner.active_check_used_proxy = proxy_port > 0;
            }
            let verify_authoritative_on_no_update = !self.inner.lock().unwrap().check_silent_only;
            self.fetch_release(&cancel, proxy_port, verify_authoritative_on_no_update)
        })();

        match fetch_res {
            Ok(release_opt) => {
                {
                    let mut inner = self.inner.lock().unwrap();
                    if seq != inner.check_seq || is_package_busy_locked(&inner) {
                        return inner.state.clone();
                    }
                    inner.proxy_retry_used_since_last_success = false;
                    inner.pending_proxy_retry = None;
                    if self.config.target == DesktopTarget::MacOsArm64 {
                        inner.mac_release = release_opt.as_ref().and_then(mac_release_digest);
                    }
                }
                let Some(release) = release_opt else {
                    return self.update_state(true, |st| {
                        st.phase = DesktopUpdatePhase::Idle;
                        st.checked_at_ms = (self.config.now)();
                        st.has_update = false;
                        st.release = None;
                        st.error = None;
                    });
                };

                let has_update = release.update_asset.is_some()
                    && compare_semver(&release.latest_version, &self.config.current_version)
                        == std::cmp::Ordering::Greater;
                let same_asset = match (prev_asset.as_ref(), release.update_asset.as_ref()) {
                    (Some(p), Some(n)) => {
                        p.name == n.name
                            && (p.asset_id.is_empty()
                                || n.asset_id.is_empty()
                                || p.asset_id == n.asset_id)
                            && p.sha256 == n.sha256
                    }
                    _ => false,
                };
                let (silent_now, cur_target, cur_ready_path, cur_sha_verified) = {
                    let inner = self.inner.lock().unwrap();
                    (
                        inner.check_silent_only,
                        inner.state.target_version.clone(),
                        inner.state.ready_file_path.clone(),
                        inner.state.sha256_verified.unwrap_or(false),
                    )
                };
                let same_target = has_update && same_asset && cur_target == release.latest_version;
                let keep_ready = same_target
                    && prev_phase == DesktopUpdatePhase::Ready
                    && !cur_ready_path.is_empty()
                    && Path::new(&cur_ready_path).exists();
                let keep_paused = same_target
                    && prev_phase == DesktopUpdatePhase::Paused
                    && self.partial_path(&release.latest_version).exists();

                let missing_sha_warn = !silent_now
                    && has_update
                    && release
                        .update_asset
                        .as_ref()
                        .is_some_and(|a| a.sha256.is_empty());
                let total_bytes = release.update_asset.as_ref().map(|a| a.size).unwrap_or(0);

                self.update_state(true, |st| {
                    st.phase = if keep_ready {
                        DesktopUpdatePhase::Ready
                    } else if keep_paused {
                        DesktopUpdatePhase::Paused
                    } else {
                        DesktopUpdatePhase::Idle
                    };
                    st.checked_at_ms = (self.config.now)();
                    st.has_update = has_update;
                    st.release = Some(release);
                    st.error = if missing_sha_warn {
                        Some("此版本未提供 SHA-256 校验信息".into())
                    } else {
                        None
                    };
                    st.sha256_verified = Some(keep_ready && cur_sha_verified);
                    if !keep_ready && !keep_paused {
                        st.ready_file_path.clear();
                        st.download_validator.clear();
                        st.downloaded_bytes = 0;
                        st.total_bytes = total_bytes;
                    }
                })
            }
            Err(err) => {
                let silent_now = {
                    let mut inner = self.inner.lock().unwrap();
                    if seq != inner.check_seq || is_package_busy_locked(&inner) {
                        return inner.state.clone();
                    }
                    if err.is_cancelled() && err.to_string() == "proxy_disconnected" {
                        return inner.state.clone();
                    }
                    if inner.active_check_used_proxy {
                        inner.last_proxy_retry_at_ms = (self.config.now)();
                    } else {
                        inner.proxy_retry_used_since_last_success = false;
                    }
                    inner.check_silent_only
                };
                if silent_now {
                    return self.update_state(false, |st| {
                        st.phase = if prev_phase == DesktopUpdatePhase::Checking {
                            DesktopUpdatePhase::Idle
                        } else {
                            prev_phase
                        };
                        st.error = prev_error;
                    });
                }
                self.update_state(false, |st| {
                    st.phase = if matches!(
                        prev_phase,
                        DesktopUpdatePhase::Ready | DesktopUpdatePhase::Paused
                    ) {
                        prev_phase
                    } else {
                        DesktopUpdatePhase::Failed
                    };
                    st.error = Some(err.to_string());
                })
            }
        }
    }

    fn fetch_release(
        &self,
        cancel: &CancelToken,
        proxy_port: u16,
        verify_authoritative_on_no_update: bool,
    ) -> Result<Option<DesktopReleaseInfo>, UpdateNetError> {
        let mut headers = BTreeMap::new();
        headers.insert(
            "User-Agent".into(),
            format!("HacBox-Desktop-Updater/{}", self.config.current_version),
        );

        if let Some(ref feed_url) = self.config.feed_url {
            let loopback_hint = if feed_url != STATIC_UPDATE_FEED_URL {
                Some(feed_url.clone())
            } else {
                None
            };
            let mut feed_headers = headers.clone();
            feed_headers.insert("Accept".into(), "application/json".into());
            let target = self.config.target;
            let preferred_keys = self.config.preferred_update_asset_keys.clone();
            let feed_res = fetch_update_metadata(
                &self.config.transport,
                feed_url,
                &feed_headers,
                proxy_port,
                cancel,
                self.config.timings,
                move |text| {
                    decode_static_feed_with_preference(
                        text,
                        target,
                        loopback_hint.as_deref(),
                        &preferred_keys,
                    )
                },
            );

            match feed_res {
                Ok(feed_release) => {
                    if self.is_static_feed_stale_or_conflicting(&feed_release) {
                        return fetch_from_github_api_with_preference(
                            &self.config.transport,
                            &self.config.api_url,
                            &headers,
                            proxy_port,
                            self.config.target,
                            &self.config.preferred_update_asset_keys,
                            cancel,
                            self.config.timings,
                        );
                    }
                    let feed_has_update = feed_release.update_asset.is_some()
                        && compare_semver(
                            &feed_release.latest_version,
                            &self.config.current_version,
                        ) == std::cmp::Ordering::Greater;
                    if verify_authoritative_on_no_update && !feed_has_update {
                        match fetch_from_github_api_with_preference(
                            &self.config.transport,
                            &self.config.api_url,
                            &headers,
                            proxy_port,
                            self.config.target,
                            &self.config.preferred_update_asset_keys,
                            cancel,
                            self.config.timings,
                        ) {
                            Ok(auth_rel) => return Ok(auth_rel),
                            Err(e) if e.is_cancelled() => return Err(e),
                            Err(_) => return Ok(Some(feed_release)),
                        }
                    }
                    return Ok(Some(feed_release));
                }
                Err(e) if e.is_cancelled() => return Err(e),
                Err(_) => {
                    // Fall back to GitHub Releases API
                }
            }
        }

        fetch_from_github_api_with_preference(
            &self.config.transport,
            &self.config.api_url,
            &headers,
            proxy_port,
            self.config.target,
            &self.config.preferred_update_asset_keys,
            cancel,
            self.config.timings,
        )
    }

    fn fetch_download_with_fallback(
        &self,
        url: &str,
        headers: &BTreeMap<String, String>,
        proxy_port: u16,
        cancel: &CancelToken,
    ) -> Result<(HttpResponseStream, bool), UpdateNetError> {
        let timeout = Duration::from_secs(30);
        if proxy_port > 0 {
            match self
                .config
                .transport
                .get_stream(url, headers, proxy_port, timeout, cancel)
            {
                Ok(resp) if (200..300).contains(&resp.status) || resp.status == 416 => {
                    return Ok((resp, true));
                }
                Ok(_) => {}
                Err(err) if err.is_cancelled() => return Err(err),
                Err(_) => {}
            }
        }
        let resp = self
            .config
            .transport
            .get_stream(url, headers, 0, timeout, cancel)?;
        Ok((resp, false))
    }

    /// Downloads (or resumes via HTTP `Range`) and verifies SHA-256 of the update asset.
    pub fn download(self: &Arc<Self>) -> DesktopUpdateState {
        let dl_seq = {
            let mut inner = self.inner.lock().unwrap();
            if inner.downloading_active {
                while inner.downloading_active {
                    inner = self.download_cv.wait(inner).unwrap();
                }
                return inner.state.clone();
            }
            if is_package_busy_locked(&inner) {
                return inner.state.clone();
            }
            if inner.checking_active {
                if !inner.check_silent_only {
                    return inner.state.clone();
                }
                // Manual download preempts an in-flight silent background check immediately!
                inner.check_seq += 1;
                if let Some(c) = inner.check_cancel.take() {
                    c.cancel("download_preempted");
                }
                inner.checking_active = false;
                inner.check_silent_only = false;
                inner.active_check_used_proxy = false;
                inner.pending_proxy_retry = None;
                self.check_cv.notify_all();
            }
            inner.download_seq += 1;
            inner.download_cancelled = false;
            inner.downloading_active = true;
            inner.download_seq
        };

        let result = self.run_download(dl_seq);
        {
            let mut inner = self.inner.lock().unwrap();
            inner.downloading_active = false;
            inner.download_cancel = None;
        }
        self.download_cv.notify_all();
        result
    }

    fn is_download_stale(&self, dl_seq: u64) -> bool {
        let inner = self.inner.lock().unwrap();
        dl_seq != inner.download_seq || inner.download_cancelled
    }

    fn run_download(&self, dl_seq: u64) -> DesktopUpdateState {
        let (release, asset) = {
            let inner = self.inner.lock().unwrap();
            let rel = inner.state.release.clone();
            let ast = rel.as_ref().and_then(|r| r.update_asset.clone());
            (rel, ast)
        };
        let (Some(release), Some(asset)) = (release, asset) else {
            return self.update_state(false, |st| {
                st.phase = DesktopUpdatePhase::Failed;
                st.error = Some("当前平台暂无可用的更新包".into());
            });
        };
        if asset.download_url.is_empty() {
            return self.update_state(false, |st| {
                st.phase = DesktopUpdatePhase::Failed;
                st.error = Some("当前平台暂无可用的更新包".into());
            });
        }

        let proxy_port = match (self.config.get_proxy_port)() {
            Ok(p) => p,
            Err(e) => {
                if self.is_download_stale(dl_seq) {
                    return self.get_state();
                }
                return self.update_state(false, |st| {
                    st.phase = DesktopUpdatePhase::Failed;
                    st.error = Some(e);
                });
            }
        };
        if self.is_download_stale(dl_seq) {
            return self.get_state();
        }

        let part_file = self.partial_path(&release.latest_version);
        let dest_file = self.ready_path(&release.latest_version, &asset.name);
        if dest_file.exists() {
            let cached_ok = asset.sha256.is_empty()
                || sha256_file(&dest_file)
                    .map(|h| h == asset.sha256.to_ascii_lowercase())
                    .unwrap_or(false);
            if cached_ok {
                let size = fs::metadata(&dest_file).map(|m| m.len()).unwrap_or(0);
                return self
                    .update_state_if_download_current(dl_seq, true, |st| {
                        st.phase = DesktopUpdatePhase::Ready;
                        st.ready_file_path = dest_file.to_string_lossy().into_owned();
                        st.target_version = release.latest_version.clone();
                        st.downloaded_bytes = size;
                        st.total_bytes = size;
                        st.speed_bytes_per_sec = 0;
                        st.sha256_verified = Some(!asset.sha256.is_empty());
                        st.error = None;
                    })
                    .unwrap_or_else(|| self.get_state());
            }
            let _ = fs::remove_file(&dest_file);
        }

        if self.is_download_stale(dl_seq) {
            return self.get_state();
        }

        let mut validator = self.inner.lock().unwrap().state.download_validator.clone();
        let mut resume_from = fs::metadata(&part_file).map(|m| m.len()).unwrap_or(0);
        if asset.size > 0 && resume_from > asset.size {
            resume_from = 0;
            validator.clear();
            let _ = fs::remove_file(&part_file);
        }

        let cancel = CancelToken::new();
        {
            let mut inner = self.inner.lock().unwrap();
            if dl_seq != inner.download_seq || inner.download_cancelled {
                return inner.state.clone();
            }
            inner.download_cancel = Some(cancel.clone());
        }

        self.update_state(true, |st| {
            st.phase = DesktopUpdatePhase::Downloading;
            st.target_version = release.latest_version.clone();
            st.downloaded_bytes = resume_from;
            st.total_bytes = asset.size;
            st.speed_bytes_per_sec = 0;
            st.download_validator = validator.clone();
            st.error = None;
        });

        let outcome = (|| -> Result<DesktopUpdateState, UpdateNetError> {
            let mut downloaded = resume_from;
            let mut total_bytes = asset.size;

            // Allow one automatic recovery from HTTP 416 (Range Not Satisfiable) by resetting
            // the stale partial file and restarting cleanly from byte 0.
            let need_transfer = asset.size == 0 || resume_from < asset.size;
            if need_transfer {
                let mut completed_transfer = false;
                for attempt in 0..2 {
                    let mut headers = BTreeMap::new();
                    headers.insert(
                        "User-Agent".into(),
                        format!("HacBox-Desktop-Updater/{}", self.config.current_version),
                    );
                    headers.insert("Accept-Encoding".into(), "identity".into());
                    if resume_from > 0 {
                        headers.insert("Range".into(), format!("bytes={resume_from}-"));
                        if !validator.is_empty() {
                            headers.insert("If-Range".into(), validator.clone());
                        }
                    }

                    let (mut resp, via_proxy) = self.fetch_download_with_fallback(
                        &asset.download_url,
                        &headers,
                        proxy_port,
                        &cancel,
                    )?;
                    if self.is_download_stale(dl_seq) {
                        return Err(UpdateNetError::Cancelled("download_cancelled".into()));
                    }
                    self.update_state(false, |st| {
                        st.via_proxy = Some(via_proxy);
                    });

                    if resp.status == 416 && attempt == 0 && resume_from > 0 {
                        let _ = fs::remove_file(&part_file);
                        resume_from = 0;
                        downloaded = 0;
                        validator.clear();
                        self.update_state(true, |st| {
                            st.downloaded_bytes = 0;
                            st.download_validator.clear();
                        });
                        continue;
                    }

                    if resp.status != 200 && resp.status != 206 {
                        return Err(UpdateNetError::Http(format!(
                            "下载失败（HTTP {}）",
                            resp.status
                        )));
                    }

                    let is_partial = resp.status == 206 && resume_from > 0;
                    let parsed_range = resp.content_range.as_deref().and_then(parse_content_range);
                    if resp.status == 206 {
                        match parsed_range {
                            Some((start, _)) if start == resume_from => {}
                            _ => {
                                let _ = fs::remove_file(&part_file);
                                resume_from = 0;
                                downloaded = 0;
                                validator.clear();
                                self.update_state(true, |st| {
                                    st.downloaded_bytes = 0;
                                    st.download_validator.clear();
                                });
                                if attempt == 0 {
                                    continue;
                                }
                                return Err(UpdateNetError::Transport(
                                    "服务器返回的续传位置无效，请重试".into(),
                                ));
                            }
                        }
                    }

                    if !is_partial && resume_from > 0 {
                        resume_from = 0;
                        let _ = fs::remove_file(&part_file);
                    }

                    let new_validator = resp
                        .etag
                        .as_deref()
                        .map(str::trim)
                        .filter(|v| !v.is_empty() && !v.starts_with("W/"))
                        .or_else(|| {
                            resp.last_modified
                                .as_deref()
                                .map(str::trim)
                                .filter(|v| !v.is_empty())
                        })
                        .unwrap_or("")
                        .to_string();
                    if is_partial
                        && !validator.is_empty()
                        && !new_validator.is_empty()
                        && validator != new_validator
                    {
                        let _ = fs::remove_file(&part_file);
                        self.update_state(true, |st| {
                            st.downloaded_bytes = 0;
                            st.download_validator.clear();
                        });
                        return Err(UpdateNetError::Transport(
                            "服务器安装包已变化，请重新检查更新".into(),
                        ));
                    }
                    validator = new_validator;
                    self.update_state(false, |st| {
                        st.download_validator = validator.clone();
                    });

                    let content_len = resp.content_length.unwrap_or(0);
                    total_bytes = parsed_range
                        .map(|(_, total)| total)
                        .filter(|&t| t > 0)
                        .or_else(|| {
                            if content_len > 0 {
                                Some(if is_partial {
                                    resume_from.saturating_add(content_len)
                                } else {
                                    content_len
                                })
                            } else {
                                None
                            }
                        })
                        .unwrap_or(asset.size);
                    if asset.size > 0 && total_bytes > 0 && total_bytes != asset.size {
                        return Err(UpdateNetError::Transport(
                            "安装包大小与更新信息不符，请重新检查更新".into(),
                        ));
                    }

                    let mut file = if is_partial {
                        OpenOptions::new()
                            .create(true)
                            .append(true)
                            .open(&part_file)
                    } else {
                        File::create(&part_file)
                    }
                    .map_err(|e| UpdateNetError::Transport(format!("创建更新临时文件失败: {e}")))?;

                    downloaded = resume_from;
                    let mut last_tick = Instant::now();
                    let mut last_tick_bytes = downloaded;
                    let mut buf = [0u8; 32 * 1024];

                    loop {
                        cancel.check()?;
                        if self.is_download_stale(dl_seq) {
                            return Err(UpdateNetError::Cancelled("download_cancelled".into()));
                        }
                        match resp.reader.read(&mut buf) {
                            Ok(0) => break,
                            Ok(n) => {
                                file.write_all(&buf[..n]).map_err(|e| {
                                    UpdateNetError::Transport(format!("写入更新文件失败: {e}"))
                                })?;
                                downloaded = downloaded.saturating_add(n as u64);
                                let elapsed = last_tick.elapsed();
                                if elapsed >= Duration::from_millis(220) {
                                    let secs = elapsed.as_secs_f64();
                                    let speed = if secs > 0.0 {
                                        ((downloaded - last_tick_bytes) as f64 / secs).round()
                                            as u64
                                    } else {
                                        0
                                    };
                                    last_tick = Instant::now();
                                    last_tick_bytes = downloaded;
                                    self.update_state(false, |st| {
                                        st.downloaded_bytes = downloaded;
                                        st.total_bytes = if total_bytes > 0 {
                                            total_bytes
                                        } else {
                                            downloaded
                                        };
                                        st.speed_bytes_per_sec = speed;
                                    });
                                }
                            }
                            Err(e) => {
                                if cancel.is_cancelled() {
                                    return Err(UpdateNetError::Cancelled(cancel.reason()));
                                }
                                return Err(UpdateNetError::Transport(format!("下载中断: {e}")));
                            }
                        }
                    }
                    let _ = file.flush();
                    drop(file);

                    if self.is_download_stale(dl_seq) {
                        let _ = fs::remove_file(&part_file);
                        return Err(UpdateNetError::Cancelled("download_cancelled".into()));
                    }
                    if total_bytes > 0 && downloaded != total_bytes {
                        return Err(UpdateNetError::Transport("下载连接中断，可继续下载".into()));
                    }
                    if downloaded == 0 {
                        return Err(UpdateNetError::Transport("安装包为空".into()));
                    }
                    completed_transfer = true;
                    break;
                }
                if !completed_transfer {
                    return Err(UpdateNetError::Transport("无法恢复下载，请重试".into()));
                }
            }

            self.update_state(false, |st| {
                st.phase = DesktopUpdatePhase::Verifying;
                st.downloaded_bytes = downloaded;
                st.total_bytes = if total_bytes > 0 {
                    total_bytes
                } else {
                    downloaded
                };
                st.speed_bytes_per_sec = 0;
            });

            if !asset.sha256.is_empty() {
                let actual = sha256_file(&part_file)
                    .map_err(|e| UpdateNetError::Transport(format!("校验读取失败: {e}")))?;
                if self.is_download_stale(dl_seq) {
                    let _ = fs::remove_file(&part_file);
                    return Err(UpdateNetError::Cancelled("download_cancelled".into()));
                }
                if actual != asset.sha256.to_ascii_lowercase() {
                    let _ = fs::remove_file(&part_file);
                    return Err(UpdateNetError::Transport(
                        "更新包 SHA-256 校验失败，已清理损坏文件，请重新下载".into(),
                    ));
                }
            }

            self.cleanup_update_files(Some(&part_file));
            fs::rename(&part_file, &dest_file)
                .map_err(|e| UpdateNetError::Transport(format!("保存更新包失败: {e}")))?;
            let final_size = fs::metadata(&dest_file)
                .map(|m| m.len())
                .unwrap_or(downloaded);
            match self.update_state_if_download_current(dl_seq, true, |st| {
                st.phase = DesktopUpdatePhase::Ready;
                st.ready_file_path = dest_file.to_string_lossy().into_owned();
                st.target_version = release.latest_version.clone();
                st.downloaded_bytes = final_size;
                st.total_bytes = final_size;
                st.speed_bytes_per_sec = 0;
                st.sha256_verified = Some(!asset.sha256.is_empty());
                st.error = None;
            }) {
                Some(snap) => Ok(snap),
                None => {
                    let _ = fs::remove_file(&dest_file);
                    Err(UpdateNetError::Cancelled("download_cancelled".into()))
                }
            }
        })();

        match outcome {
            Ok(st) => st,
            Err(err) => {
                if self.is_download_stale(dl_seq) {
                    if self.inner.lock().unwrap().download_cancelled {
                        let _ = fs::remove_file(&part_file);
                    }
                    return self.get_state();
                }
                let cur_bytes = fs::metadata(&part_file).map(|m| m.len()).unwrap_or(0);
                let is_paused = err.is_cancelled();
                self.update_state(true, |st| {
                    st.phase = if is_paused {
                        DesktopUpdatePhase::Paused
                    } else {
                        DesktopUpdatePhase::Failed
                    };
                    st.downloaded_bytes = cur_bytes;
                    st.speed_bytes_per_sec = 0;
                    st.error = if is_paused {
                        None
                    } else {
                        Some(err.to_string())
                    };
                })
            }
        }
    }

    pub fn pause(&self) -> DesktopUpdateState {
        let cancel = {
            let mut inner = self.inner.lock().unwrap();
            inner.download_cancelled = false;
            inner.download_cancel.clone()
        };
        if let Some(c) = cancel {
            c.cancel("paused");
        }
        self.get_state()
    }

    pub fn cancel(&self) -> DesktopUpdateState {
        let (check_cancel, dl_cancel) = {
            let mut inner = self.inner.lock().unwrap();
            inner.check_seq += 1;
            inner.download_seq += 1;
            inner.download_cancelled = true;
            inner.checking_active = false;
            inner.check_silent_only = false;
            (inner.check_cancel.take(), inner.download_cancel.take())
        };
        if let Some(c) = check_cancel {
            c.cancel("cancelled");
        }
        if let Some(c) = dl_cancel {
            c.cancel("cancelled");
        }
        self.check_cv.notify_all();
        self.cleanup_update_files(None);
        self.update_state(true, |st| {
            let total = st
                .release
                .as_ref()
                .and_then(|r| r.update_asset.as_ref())
                .map(|a| a.size)
                .unwrap_or(0);
            st.phase = DesktopUpdatePhase::Idle;
            st.ready_file_path.clear();
            st.download_validator.clear();
            st.downloaded_bytes = 0;
            st.total_bytes = total;
            st.speed_bytes_per_sec = 0;
            st.error = None;
        })
    }

    fn validate_mac_zip(&self, path: &Path, version: &str, sha: &str) -> Result<(), String> {
        if path != self.ready_path(version, "update.zip")
            || !path.symlink_metadata().is_ok_and(|m| m.is_file())
            || compare_semver(version, &self.config.current_version) != std::cmp::Ordering::Greater
        {
            return Err("macOS 更新包的路径、文件类型或版本无效".into());
        }
        let expected = (version.to_owned(), sha.to_owned());
        if self.inner.lock().unwrap().mac_release.as_ref() == Some(&expected) {
            return Ok(());
        }
        // A download may survive an app restart. Re-establish the digest from
        // the normal trusted source instead of trusting the cached JSON and ZIP.
        let port = (self.config.get_proxy_port)()?;
        let release = self
            .fetch_release(&CancelToken::new(), port, false)
            .map_err(|e| format!("无法重新核对 macOS 更新包，请重试。{e}"))?;
        if release.as_ref().and_then(mac_release_digest).as_ref() != Some(&expected) {
            return Err("macOS 更新包与发布清单不一致，请重新检查更新".into());
        }
        Ok(())
    }

    /// Re-verifies SHA-256 and delegates to the active OS `UpdateApplier`.
    pub fn install_and_restart(&self) -> Result<UpdateApplyOutcome, String> {
        let (pkg_path, expected_sha, target_version) = {
            let mut inner = self.inner.lock().unwrap();
            if inner.state.phase != DesktopUpdatePhase::Ready
                || inner.state.ready_file_path.is_empty()
                || !Path::new(&inner.state.ready_file_path).exists()
            {
                return Err("更新包尚未就绪，请先下载完成".into());
            }
            if !self.config.is_packaged {
                return Err("开发模式无法执行原地重启更新，请在打包安装版本中使用".into());
            }
            let pkg = PathBuf::from(&inner.state.ready_file_path);
            let sha = inner
                .state
                .release
                .as_ref()
                .and_then(|r| r.update_asset.as_ref())
                .map(|a| a.sha256.trim().to_ascii_lowercase())
                .unwrap_or_default();
            let ver = inner.state.target_version.clone();

            // Claim INSTALLING synchronously before any I/O so silent checks cannot race!
            inner.check_seq += 1;
            if let Some(c) = inner.check_cancel.take() {
                c.cancel("installing");
            }
            inner.checking_active = false;
            inner.check_silent_only = false;
            inner.state.phase = DesktopUpdatePhase::Installing;
            inner.state.error = None;
            let snap = inner.state.clone();
            drop(inner);
            self.emit(snap);
            (pkg, sha, ver)
        };

        if expected_sha.is_empty() {
            let msg = "该版本缺少 SHA-256 校验信息，为保证安全不支持自动原地安装，请前往发布页手动核验后下载".to_string();
            self.update_state(false, |st| {
                st.phase = DesktopUpdatePhase::Ready;
                st.sha256_verified = Some(false);
                st.error = Some(msg.clone());
            });
            return Err(msg);
        }

        if self.config.target == DesktopTarget::MacOsArm64
            && pkg_path
                .extension()
                .is_some_and(|e| e.eq_ignore_ascii_case("zip"))
            && let Err(msg) = self.validate_mac_zip(&pkg_path, &target_version, &expected_sha)
        {
            self.update_state(false, |st| {
                st.phase = DesktopUpdatePhase::Ready;
                st.error = Some(msg.clone());
            });
            return Err(msg);
        }

        let actual = sha256_file(&pkg_path).map_err(|e| {
            let msg = format!("读取安装包失败: {e}");
            self.update_state(false, |st| {
                st.phase = DesktopUpdatePhase::Ready;
                st.error = Some(msg.clone());
            });
            msg
        })?;
        if actual != expected_sha {
            // Invalidate state BEFORE attempting file removal so EBUSY/locked-file errors
            // can never leave a corrupted archive stuck in INSTALLING or READY!
            let err_msg = match fs::remove_file(&pkg_path) {
                Ok(()) => "安装包 SHA-256 复核失败，已清理损坏文件，请重新下载".to_string(),
                Err(rm_err) => {
                    format!("安装包 SHA-256 复核失败，且清理损坏文件受阻（{rm_err}），请重新下载")
                }
            };
            self.update_state(true, |st| {
                st.phase = DesktopUpdatePhase::Failed;
                st.ready_file_path.clear();
                st.download_validator.clear();
                st.downloaded_bytes = 0;
                st.sha256_verified = Some(false);
                st.error = Some(err_msg.clone());
            });
            return Err(err_msg);
        }

        let Some(applier) = &self.config.applier else {
            let msg = "当前平台暂不支持自动重启更新".to_string();
            self.update_state(false, |st| {
                st.phase = DesktopUpdatePhase::Ready;
                st.error = Some(msg.clone());
            });
            return Err(msg);
        };

        let req = UpdateApplyRequest {
            current_version: self.config.current_version.clone(),
            package_path: pkg_path,
            sha256: expected_sha,
            target_version,
            updates_dir: self.config.updates_dir.clone(),
            data_dir: self.config.data_dir.clone(),
            executable_path: self.config.executable_path.clone(),
            core_binary_path: self.config.core_binary_path.clone(),
            current_pid: std::process::id(),
            relaunch_args: self.config.relaunch_args(),
        };

        match applier.apply_update(&req) {
            Ok(outcome) => {
                if matches!(outcome, UpdateApplyOutcome::RestartRequired)
                    && let Some(on_quit) = &self.config.on_quit_for_update
                {
                    on_quit();
                } else if matches!(outcome, UpdateApplyOutcome::ManualInstallRequired { .. }) {
                    self.update_state(false, |st| {
                        st.phase = DesktopUpdatePhase::Ready;
                        st.error = None;
                    });
                }
                Ok(outcome)
            }
            Err(err) => {
                let msg = err.to_string();
                self.update_state(false, |st| {
                    st.phase = DesktopUpdatePhase::Ready;
                    st.error = Some(msg.clone());
                });
                Err(msg)
            }
        }
    }
}

fn mac_release_digest(release: &DesktopReleaseInfo) -> Option<(String, String)> {
    let asset = release.update_asset.as_ref()?;
    let version = release.latest_version.trim_start_matches(['v', 'V']);
    let tag = &release.latest_tag;
    let name = &asset.name;
    let sha = crate::trust::normalize_sha256(Some(&asset.sha256));
    let file_version = name
        .strip_prefix("HacBox-")
        .and_then(|s| {
            s.strip_suffix("-macos-arm64.zip")
                .or_else(|| s.strip_suffix("-darwin-arm64.zip"))
        })
        .map(|s| s.trim_start_matches(['v', 'V']));
    if sha.is_empty()
        || release.prerelease
        || file_version != Some(version)
        || version != tag.trim_start_matches(['v', 'V'])
        || version.is_empty()
        || !version.bytes().all(|b| b.is_ascii_digit() || b == b'.')
        || !crate::trust::is_trusted_release_download_url(&asset.download_url, None)
        || asset.download_url
            != format!(
                "{}/download/{tag}/{name}",
                crate::models::GITHUB_RELEASES_URL
            )
    {
        return None;
    }
    Some((release.latest_version.clone(), sha))
}

fn parse_content_range(raw: &str) -> Option<(u64, u64)> {
    let rest = raw.trim().strip_prefix("bytes ")?;
    let (span, total_str) = rest.split_once('/')?;
    let (start_str, end_str) = span.split_once('-')?;
    let start: u64 = start_str.trim().parse().ok()?;
    let end: u64 = end_str.trim().parse().ok()?;
    let total: u64 = total_str.trim().parse().ok()?;
    if start <= end && end < total {
        Some((start, total))
    } else {
        None
    }
}

fn is_package_busy_locked(inner: &UpdaterInner) -> bool {
    inner.downloading_active
        || matches!(
            inner.state.phase,
            DesktopUpdatePhase::Downloading
                | DesktopUpdatePhase::Verifying
                | DesktopUpdatePhase::Installing
        )
}

fn partial_path_for(updates_dir: &Path, version: &str) -> PathBuf {
    let safe: String = version
        .chars()
        .map(|c| {
            if c.is_ascii_alphanumeric() || matches!(c, '.' | '_' | '-') {
                c
            } else {
                '_'
            }
        })
        .collect();
    updates_dir.join(format!("pending-{safe}.part"))
}

#[derive(Debug, Clone, serde::Deserialize)]
#[serde(rename_all = "camelCase")]
struct LastApplyResult {
    #[serde(default)]
    ok: bool,
    #[serde(default)]
    target_version: String,
    #[serde(default)]
    error: String,
}

fn cleanup_update_files_in(updates_dir: &Path, keep: Option<&Path>) {
    let Ok(entries) = fs::read_dir(updates_dir) else {
        return;
    };
    for entry in entries.flatten() {
        let name = entry.file_name();
        // Preserve persisted state and update forensic logs/results across restarts & manual upgrades.
        if name == "state.json" || name == "apply-update.log" || name == "last-apply-result.json" {
            continue;
        }
        let path = entry.path();
        if keep.is_some_and(|k| k == path) {
            continue;
        }
        if path.is_dir() {
            let _ = fs::remove_dir_all(&path);
        } else {
            let _ = fs::remove_file(&path);
        }
    }
}

fn load_persisted_state(
    updates_dir: &Path,
    state_path: &Path,
    current_version: &str,
) -> DesktopUpdateState {
    let base = DesktopUpdateState {
        phase: DesktopUpdatePhase::Idle,
        current_version: current_version.to_string(),
        ..Default::default()
    };
    let Ok(text) = fs::read_to_string(state_path) else {
        return base;
    };
    let Ok(mut merged) = serde_json::from_str::<DesktopUpdateState>(&text) else {
        return base;
    };
    merged.current_version = current_version.to_string();
    merged.speed_bytes_per_sec = 0;

    if !merged.target_version.is_empty()
        && compare_semver(&merged.target_version, current_version) != std::cmp::Ordering::Greater
    {
        cleanup_update_files_in(updates_dir, None);
        merged.phase = DesktopUpdatePhase::Idle;
        merged.ready_file_path.clear();
        merged.downloaded_bytes = 0;
        merged.total_bytes = 0;
        merged.target_version.clear();
        merged.error = None;
    } else if merged.phase == DesktopUpdatePhase::Ready
        && (merged.ready_file_path.is_empty() || !Path::new(&merged.ready_file_path).exists())
    {
        merged.phase = DesktopUpdatePhase::Idle;
        merged.ready_file_path.clear();
    } else if matches!(
        merged.phase,
        DesktopUpdatePhase::Downloading
            | DesktopUpdatePhase::Verifying
            | DesktopUpdatePhase::Installing
            | DesktopUpdatePhase::Checking
    ) {
        let ver = if !merged.target_version.is_empty() {
            merged.target_version.as_str()
        } else {
            merged
                .release
                .as_ref()
                .map(|r| r.latest_version.as_str())
                .unwrap_or("latest")
        };
        let part = partial_path_for(updates_dir, ver);
        if !merged.ready_file_path.is_empty() && Path::new(&merged.ready_file_path).exists() {
            merged.phase = DesktopUpdatePhase::Ready;
        } else if part.exists() {
            merged.phase = DesktopUpdatePhase::Paused;
            merged.downloaded_bytes = fs::metadata(&part).map(|m| m.len()).unwrap_or(0);
        } else {
            merged.phase = DesktopUpdatePhase::Idle;
            merged.downloaded_bytes = 0;
        }
    }

    // Surface any failed native update handoff recorded by the platform helper so the user
    // immediately sees why the restart rolled back instead of silently landing on the old version.
    let result_path = updates_dir.join("last-apply-result.json");
    if let Ok(raw_res) = fs::read_to_string(&result_path)
        && let Ok(res) = serde_json::from_str::<LastApplyResult>(&raw_res)
        && !res.ok
        && !res.error.trim().is_empty()
    {
        let still_behind = res.target_version.trim().is_empty()
            || compare_semver(&res.target_version, current_version) == std::cmp::Ordering::Greater;
        if still_behind {
            merged.error = Some(format!(
                "上次原地更新未完成，{}（可查看 updates/apply-update.log）",
                res.error.trim()
            ));
        }
    }

    merged.has_update = merged.release.as_ref().is_some_and(|r| {
        compare_semver(&r.latest_version, current_version) == std::cmp::Ordering::Greater
    });
    merged
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;
    use sha2::{Digest, Sha256};
    use std::io::{BufRead, BufReader};
    use std::net::TcpListener;
    use std::sync::atomic::{AtomicI64, AtomicU16, AtomicUsize, Ordering};

    fn temp_dir(name: &str) -> PathBuf {
        let mut p = std::env::temp_dir();
        p.push(format!(
            "hacbox-updater-test-{}-{}-{}",
            name,
            std::process::id(),
            SystemTime::now()
                .duration_since(UNIX_EPOCH)
                .unwrap()
                .as_nanos()
        ));
        fs::create_dir_all(&p).unwrap();
        p
    }

    fn sha256_hex(data: &[u8]) -> String {
        let mut h = Sha256::new();
        h.update(data);
        hex::encode(h.finalize())
    }

    type HandlerFn = Arc<dyn Fn(&str, &BTreeMap<String, String>) -> MockHttpResp + Send + Sync>;

    struct MockHttpResp {
        status: u16,
        headers: Vec<(String, String)>,
        body: Vec<u8>,
        delay_ms: u64,
        stall_body: bool,
    }

    impl MockHttpResp {
        fn ok_json(v: serde_json::Value) -> Self {
            Self {
                status: 200,
                headers: vec![("Content-Type".into(), "application/json".into())],
                body: serde_json::to_vec(&v).unwrap(),
                delay_ms: 0,
                stall_body: false,
            }
        }

        fn status(code: u16, body: &str) -> Self {
            Self {
                status: code,
                headers: vec![],
                body: body.as_bytes().to_vec(),
                delay_ms: 0,
                stall_body: false,
            }
        }
    }

    fn spawn_mock_http_server(handler: HandlerFn) -> (String, u16) {
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let port = listener.local_addr().unwrap().port();
        thread::spawn(move || {
            for stream in listener.incoming().flatten() {
                let h = Arc::clone(&handler);
                thread::spawn(move || {
                    let mut reader = BufReader::new(stream.try_clone().unwrap());
                    let mut req_line = String::new();
                    if reader.read_line(&mut req_line).unwrap_or(0) == 0 {
                        return;
                    }
                    let path = req_line
                        .split_whitespace()
                        .nth(1)
                        .unwrap_or("/")
                        .to_string();
                    let mut hdrs = BTreeMap::new();
                    let mut line = String::new();
                    while reader.read_line(&mut line).unwrap_or(0) > 0 {
                        let trimmed = line.trim();
                        if trimmed.is_empty() {
                            break;
                        }
                        if let Some((k, v)) = trimmed.split_once(':') {
                            hdrs.insert(k.trim().to_ascii_lowercase(), v.trim().to_string());
                        }
                        line.clear();
                    }

                    let resp = h(&path, &hdrs);
                    if resp.delay_ms > 0 {
                        thread::sleep(Duration::from_millis(resp.delay_ms));
                    }
                    let mut out = stream;
                    let reason = match resp.status {
                        200 => "OK",
                        206 => "Partial Content",
                        403 => "Forbidden",
                        404 => "Not Found",
                        416 => "Range Not Satisfiable",
                        429 => "Too Many Requests",
                        500 => "Internal Server Error",
                        _ => "Status",
                    };
                    let mut head = format!("HTTP/1.1 {} {}\r\n", resp.status, reason);
                    let content_len = if resp.stall_body {
                        resp.body.len() + 1024
                    } else {
                        resp.body.len()
                    };
                    head.push_str(&format!(
                        "Content-Length: {content_len}\r\nConnection: close\r\n"
                    ));
                    for (k, v) in resp.headers {
                        head.push_str(&format!("{k}: {v}\r\n"));
                    }
                    head.push_str("\r\n");
                    let _ = out.write_all(head.as_bytes());
                    let _ = out.write_all(&resp.body);
                    let _ = out.flush();
                    if resp.stall_body {
                        thread::sleep(Duration::from_secs(5));
                    }
                });
            }
        });
        (format!("http://127.0.0.1:{port}"), port)
    }

    fn base_cfg(
        dir: &Path,
        target: DesktopTarget,
        feed: Option<String>,
        api: String,
    ) -> DesktopUpdaterConfig {
        DesktopUpdaterConfig {
            current_version: "0.2.9".into(),
            target,
            preferred_update_asset_keys: Vec::new(),
            updates_dir: dir.join("updates"),
            data_dir: dir.to_path_buf(),
            explicit_data_dir: false,
            executable_path: dir.join("HacBox.exe"),
            core_binary_path: dir.join("hacbox-core.exe"),
            is_packaged: true,
            feed_url: feed,
            api_url: api,
            timings: NetworkTimings {
                hedge_delay: Duration::from_millis(60),
                request_timeout: Duration::from_millis(800),
                check_timeout: Duration::from_millis(2_500),
            },
            now: Arc::new(|| 1_700_000_000_000),
            get_proxy_port: Arc::new(|| Ok(0)),
            transport: Arc::new(UreqTransport),
            applier: None,
            on_state_change: None,
            on_quit_for_update: None,
        }
    }

    #[test]
    fn mac_update_keeps_explicit_data_dir_even_for_the_default_profile() {
        let default = hacbox_platform::default_os_data_dir();
        for dir in [default.clone(), default.join("Separate Profile")] {
            let mut cfg = base_cfg(&dir, DesktopTarget::MacOsArm64, None, String::new());
            assert_eq!(cfg.relaunch_args(), ["--show"]);
            cfg.explicit_data_dir = true;
            assert_eq!(
                cfg.relaunch_args(),
                ["--data-dir", dir.to_str().unwrap(), "--show"]
            );
        }
    }

    #[test]
    fn mac_zip_requires_a_live_release_digest_and_bundled_asset() {
        let dir = temp_dir("mac-verified-zip");
        let sha = sha256_hex(b"new archive");
        let name = "HacBox-v0.3.5-macos-arm64.zip";
        let url = format!("https://github.com/hacrubin/HacBox/releases/download/v0.3.5/{name}");
        let feed = json!({
            "schemaVersion": 1,
            "desktop": { "darwin-arm64": {
                "tag": "v0.3.5", "version": "0.3.5",
                "assets": { "darwin-arm64-zip": {
                    "name": name, "downloadUrl": url, "sha256": sha
                }}
            }}
        });
        let hits = Arc::new(AtomicUsize::new(0));
        let count = Arc::clone(&hits);
        let (origin, _) = spawn_mock_http_server(Arc::new(move |_, _| {
            count.fetch_add(1, Ordering::Relaxed);
            MockHttpResp::ok_json(feed.clone())
        }));
        let cfg = base_cfg(
            &dir,
            DesktopTarget::MacOsArm64,
            Some(format!("{origin}/latest")),
            format!("{origin}/api"),
        );
        let updater = DesktopUpdater::new(cfg.clone());
        let mut release = updater.check(CheckOptions::default()).release.unwrap();
        assert_eq!(
            mac_release_digest(&release),
            Some(("0.3.5".into(), sha.clone()))
        );
        let path = updater.ready_path("0.3.5", name);
        fs::write(&path, b"new archive").unwrap();
        updater.validate_mac_zip(&path, "0.3.5", &sha).unwrap();
        assert_eq!(hits.load(Ordering::Relaxed), 1);
        assert!(
            updater
                .validate_mac_zip(&dir.join("other.zip"), "0.3.5", &sha)
                .is_err()
        );
        assert!(updater.validate_mac_zip(&path, "0.2.9", &sha).is_err());
        for bad in [
            url.replace("hacrubin/", "other/"),
            url.replace("/v0.3.5/", "/v0.3.6/"),
            url.replace("/v0.3.5/", "/extra/v0.3.5/"),
            url.replace("arm64.zip", "arm64.dmg"),
        ] {
            release.update_asset.as_mut().unwrap().download_url = bad;
            assert!(mac_release_digest(&release).is_none());
        }
        let asset = release.update_asset.as_mut().unwrap();
        asset.name = name.replace("0.3.5", "0.3.4");
        asset.download_url = url.replace(name, &asset.name);
        assert!(mac_release_digest(&release).is_none());

        // A new process must not rely on a local state file that was edited
        // alongside the archive, even when the two cached digests agree.
        let cached = DesktopUpdater::new(cfg);
        cached.validate_mac_zip(&path, "0.3.5", &sha).unwrap();
        assert_eq!(hits.load(Ordering::Relaxed), 2);
        fs::write(&path, b"changed").unwrap();
        let forged = sha256_hex(b"changed");
        cached.update_state(false, |state| {
            state.phase = DesktopUpdatePhase::Ready;
            state.ready_file_path = path.to_string_lossy().into_owned();
            state.target_version = "0.3.5".into();
            state
                .release
                .as_mut()
                .unwrap()
                .update_asset
                .as_mut()
                .unwrap()
                .sha256 = forged;
        });
        assert!(
            cached
                .install_and_restart()
                .unwrap_err()
                .contains("发布清单")
        );
        assert_eq!(cached.get_state().phase, DesktopUpdatePhase::Ready);
        let _ = fs::remove_dir_all(dir);
    }

    #[test]
    fn static_feed_resolves_windows_and_linux_in_one_request_without_github_api() {
        let dir = temp_dir("static-one-req");
        let zip_bytes = b"fake-win-zip-content";
        let appimage_bytes = b"fake-linux-appimage-content";
        let zip_sha = sha256_hex(zip_bytes);
        let app_sha = sha256_hex(appimage_bytes);
        let api_hits = Arc::new(AtomicUsize::new(0));
        let api_hits_srv = Arc::clone(&api_hits);

        let origin_slot = Arc::new(Mutex::new(String::new()));
        let origin_srv = Arc::clone(&origin_slot);
        let (origin, _) = spawn_mock_http_server(Arc::new(move |path, _| {
            if path.contains("releases") {
                api_hits_srv.fetch_add(1, Ordering::SeqCst);
                return MockHttpResp::status(500, "should not call github api");
            }
            let base = origin_srv.lock().unwrap().clone();
            MockHttpResp::ok_json(json!({
                "schemaVersion": 1,
                "desktop": {
                    "win32-x64": {
                        "tag": "v0.3.0",
                        "version": "0.3.0",
                        "assets": {
                            "win32-x64-zip": {
                                "assetId": "101",
                                "name": "HacBox-0.3.0-win-x64.zip",
                                "size": zip_bytes.len(),
                                "downloadUrl": format!("{base}/dl/HacBox-0.3.0-win-x64.zip"),
                                "sha256": zip_sha
                            }
                        }
                    },
                    "linux-x64": {
                        "tag": "v0.3.0",
                        "version": "0.3.0",
                        "assets": {
                            "linux-x64-appimage": {
                                "assetId": "201",
                                "name": "HacBox-0.3.0-linux-x86_64.AppImage",
                                "size": appimage_bytes.len(),
                                "downloadUrl": format!("{base}/dl/HacBox-0.3.0-linux-x86_64.AppImage"),
                                "sha256": app_sha
                            }
                        }
                    }
                }
            }))
        }));
        *origin_slot.lock().unwrap() = origin.clone();

        // Windows check
        let u_win = DesktopUpdater::new(base_cfg(
            &dir.join("win"),
            DesktopTarget::Win32X64,
            Some(format!("{origin}/updates/latest.json")),
            format!("{origin}/releases"),
        ));
        let st_win = u_win.check(CheckOptions::default());
        assert!(st_win.has_update);
        assert_eq!(st_win.release.as_ref().unwrap().latest_version, "0.3.0");
        assert_eq!(
            st_win.release.unwrap().update_asset.unwrap().name,
            "HacBox-0.3.0-win-x64.zip"
        );
        assert_eq!(api_hits.load(Ordering::SeqCst), 0);

        // Linux check
        let u_lin = DesktopUpdater::new(base_cfg(
            &dir.join("lin"),
            DesktopTarget::LinuxX64,
            Some(format!("{origin}/updates/latest.json")),
            format!("{origin}/releases"),
        ));
        let st_lin = u_lin.check(CheckOptions::default());
        assert!(st_lin.has_update);
        assert_eq!(
            st_lin.release.unwrap().update_asset.unwrap().name,
            "HacBox-0.3.0-linux-x86_64.AppImage"
        );
        assert_eq!(api_hits.load(Ordering::SeqCst), 0);
        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn invalid_or_untrusted_static_feed_falls_back_to_github_api_and_ignores_sidecars() {
        let dir = temp_dir("fallback-api");
        let payload = b"linux-deb-archive-data";
        let sha = sha256_hex(payload);
        let sha_srv = sha.clone();
        let origin_slot = Arc::new(Mutex::new(String::new()));
        let origin_srv = Arc::clone(&origin_slot);

        let (origin, _) = spawn_mock_http_server(Arc::new(move |path, _| {
            let base = origin_srv.lock().unwrap().clone();
            if path == "/updates/latest.json" {
                // Untrusted download URL triggers fallback
                return MockHttpResp::ok_json(json!({
                    "schemaVersion": 1,
                    "desktop": {
                        "linux-x64": {
                            "tag": "v0.3.1",
                            "version": "0.3.1",
                            "assets": {
                                "linux-x64-deb": {
                                    "name": "hacbox_0.3.1_amd64.deb",
                                    "size": payload.len(),
                                    "downloadUrl": "https://evil.example/hacbox.deb",
                                    "sha256": sha_srv
                                }
                            }
                        }
                    }
                }));
            }
            if path == "/releases" {
                return MockHttpResp::ok_json(json!([{
                    "tag_name": "v0.3.1",
                    "draft": false,
                    "prerelease": false,
                    "assets": [
                        { "id": 1, "name": "hacbox_0.3.1_amd64.deb.sha256", "size": 64, "browser_download_url": format!("{base}/bad.sha256") },
                        { "id": 2, "name": "hacbox_0.3.1_amd64.deb.sig", "size": 64, "browser_download_url": format!("{base}/bad.sig") },
                        { "id": 3, "name": "hacbox_0.3.1_amd64.deb", "size": payload.len(), "browser_download_url": format!("{base}/hacbox.deb"), "digest": format!("sha256:{sha_srv}") }
                    ]
                }]));
            }
            MockHttpResp::status(404, "not found")
        }));
        *origin_slot.lock().unwrap() = origin.clone();

        let u = DesktopUpdater::new(base_cfg(
            &dir,
            DesktopTarget::LinuxX64,
            Some(format!("{origin}/updates/latest.json")),
            format!("{origin}/releases"),
        ));
        let st = u.check(CheckOptions::default());
        assert!(st.has_update);
        let asset = st.release.unwrap().update_asset.unwrap();
        assert_eq!(asset.name, "hacbox_0.3.1_amd64.deb");
        assert_eq!(asset.sha256, sha);
        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn resumable_range_download_verifies_sha256_and_handles_corrupted_install() {
        let dir = temp_dir("range-dl");
        let full_data: Vec<u8> = (0..1024u32).map(|i| (i % 251) as u8).collect();
        let full_sha = sha256_hex(&full_data);
        let data_srv = full_data.clone();
        let sha_srv = full_sha.clone();
        let seen_range = Arc::new(Mutex::new(Option::<String>::None));
        let seen_range_srv = Arc::clone(&seen_range);
        let origin_slot = Arc::new(Mutex::new(String::new()));
        let origin_srv = Arc::clone(&origin_slot);

        let (origin, _) = spawn_mock_http_server(Arc::new(move |path, hdrs| {
            let base = origin_srv.lock().unwrap().clone();
            if path == "/updates/latest.json" {
                return MockHttpResp::ok_json(json!({
                    "schemaVersion": 1,
                    "desktop": {
                        "win32-x64": {
                            "tag": "v0.3.2",
                            "version": "0.3.2",
                            "assets": {
                                "win32-x64-zip": {
                                    "assetId": "302",
                                    "name": "HacBox-0.3.2-win-x64.zip",
                                    "size": data_srv.len(),
                                    "downloadUrl": format!("{base}/pkg.zip"),
                                    "sha256": sha_srv
                                }
                            }
                        }
                    }
                }));
            }
            if path == "/pkg.zip" {
                if let Some(r) = hdrs.get("range") {
                    *seen_range_srv.lock().unwrap() = Some(r.clone());
                    let start: usize = r
                        .trim_start_matches("bytes=")
                        .trim_end_matches('-')
                        .parse()
                        .unwrap_or(0);
                    return MockHttpResp {
                        status: 206,
                        headers: vec![(
                            "Content-Range".into(),
                            format!("bytes {start}-{}/{}", data_srv.len() - 1, data_srv.len()),
                        )],
                        body: data_srv[start..].to_vec(),
                        delay_ms: 0,
                        stall_body: false,
                    };
                }
                return MockHttpResp {
                    status: 200,
                    headers: vec![],
                    body: data_srv.clone(),
                    delay_ms: 0,
                    stall_body: false,
                };
            }
            MockHttpResp::status(404, "missing")
        }));
        *origin_slot.lock().unwrap() = origin.clone();

        let u = DesktopUpdater::new(base_cfg(
            &dir,
            DesktopTarget::Win32X64,
            Some(format!("{origin}/updates/latest.json")),
            format!("{origin}/releases"),
        ));
        let st1 = u.check(CheckOptions::default());
        assert!(st1.has_update);

        // Seed partial download (first 300 bytes) to verify Range resume!
        let part = dir.join("updates").join("pending-0.3.2.part");
        fs::write(&part, &full_data[..300]).unwrap();

        let st2 = u.download();
        assert_eq!(st2.phase, DesktopUpdatePhase::Ready);
        assert_eq!(st2.sha256_verified, Some(true));
        assert_eq!(seen_range.lock().unwrap().as_deref(), Some("bytes=300-"));
        assert_eq!(fs::read(&st2.ready_file_path).unwrap(), full_data);

        // Corrupt downloaded file on disk -> install_and_restart MUST detect mismatch and transition to FAILED!
        fs::write(&st2.ready_file_path, b"corrupted").unwrap();
        let err = u.install_and_restart().unwrap_err();
        assert!(err.contains("SHA-256"));
        let st3 = u.get_state();
        assert_eq!(st3.phase, DesktopUpdatePhase::Failed);
        assert!(st3.ready_file_path.is_empty());
        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn stale_static_feed_verifies_against_github_api_and_never_drops_ready_package() {
        let dir = temp_dir("stale-feed");
        let pkg = b"ready-v0.3.5-package";
        let sha = sha256_hex(pkg);
        let feed_ver = Arc::new(Mutex::new("0.3.5".to_string()));
        let feed_ver_srv = Arc::clone(&feed_ver);
        let sha_srv = sha.clone();
        let origin_slot = Arc::new(Mutex::new(String::new()));
        let origin_srv = Arc::clone(&origin_slot);

        let (origin, _) = spawn_mock_http_server(Arc::new(move |path, _| {
            let base = origin_srv.lock().unwrap().clone();
            if path == "/updates/latest.json" {
                let v = feed_ver_srv.lock().unwrap().clone();
                return MockHttpResp::ok_json(json!({
                    "schemaVersion": 1,
                    "desktop": {
                        "win32-x64": {
                            "tag": format!("v{v}"),
                            "version": v,
                            "assets": {
                                "win32-x64-zip": {
                                    "name": format!("HacBox-{v}-win-x64.zip"),
                                    "size": pkg.len(),
                                    "downloadUrl": format!("{base}/pkg.zip"),
                                    "sha256": sha_srv
                                }
                            }
                        }
                    }
                }));
            }
            if path == "/pkg.zip" {
                return MockHttpResp {
                    status: 200,
                    headers: vec![],
                    body: pkg.to_vec(),
                    delay_ms: 0,
                    stall_body: false,
                };
            }
            // GitHub API temporarily failing when verifying stale static feed
            MockHttpResp::status(429, "rate limited")
        }));
        *origin_slot.lock().unwrap() = origin.clone();

        let u = DesktopUpdater::new(base_cfg(
            &dir,
            DesktopTarget::Win32X64,
            Some(format!("{origin}/updates/latest.json")),
            format!("{origin}/releases"),
        ));
        u.check(CheckOptions::default());
        let ready = u.download();
        assert_eq!(ready.phase, DesktopUpdatePhase::Ready);

        // CDN serves stale older 0.3.4 while GitHub API returns 429 -> READY package MUST be preserved!
        *feed_ver.lock().unwrap() = "0.3.4".into();
        let after = u.check(CheckOptions::default());
        assert_eq!(after.phase, DesktopUpdatePhase::Ready);
        assert_eq!(after.ready_file_path, ready.ready_file_path);
        assert!(Path::new(&ready.ready_file_path).exists());
        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn silent_auto_checks_enforce_12h_cooldown_10m_backoff_and_proxy_connected_abort() {
        let dir = temp_dir("cooldowns");
        let clock = Arc::new(AtomicI64::new(10_000_000));
        let proxy_port = Arc::new(AtomicU16::new(0));
        let hits = Arc::new(AtomicUsize::new(0));
        let hits_srv = Arc::clone(&hits);
        let fail_feed = Arc::new(std::sync::atomic::AtomicBool::new(true));
        let fail_srv = Arc::clone(&fail_feed);
        let origin_slot = Arc::new(Mutex::new(String::new()));
        let origin_srv = Arc::clone(&origin_slot);
        let sha = sha256_hex(b"ok");

        let (origin, _) = spawn_mock_http_server(Arc::new(move |path, _| {
            hits_srv.fetch_add(1, Ordering::SeqCst);
            if fail_srv.load(Ordering::SeqCst) {
                return MockHttpResp::status(500, "down");
            }
            let base = origin_srv.lock().unwrap().clone();
            if path == "/updates/latest.json" {
                return MockHttpResp::ok_json(json!({
                    "schemaVersion": 1,
                    "desktop": {
                        "win32-x64": {
                            "tag": "v0.3.6",
                            "version": "0.3.6",
                            "assets": {
                                "win32-x64-zip": {
                                    "name": "HacBox-0.3.6-win-x64.zip",
                                    "size": 2,
                                    "downloadUrl": format!("{base}/ok.zip"),
                                    "sha256": sha
                                }
                            }
                        }
                    }
                }));
            }
            MockHttpResp::status(500, "err")
        }));
        *origin_slot.lock().unwrap() = origin.clone();

        let mut cfg = base_cfg(
            &dir,
            DesktopTarget::Win32X64,
            Some(format!("{origin}/updates/latest.json")),
            format!("{origin}/releases"),
        );
        let clk_ref = Arc::clone(&clock);
        cfg.now = Arc::new(move || clk_ref.load(Ordering::SeqCst));
        let pp_ref = Arc::clone(&proxy_port);
        cfg.get_proxy_port = Arc::new(move || Ok(pp_ref.load(Ordering::SeqCst)));

        let u = DesktopUpdater::new(cfg);

        // 1st silent startup fails -> sets 10m failure backoff
        u.check(CheckOptions {
            silent: true,
            trigger: AutoCheckTrigger::Startup,
            can_auto_check: None,
        });
        let hits_after_first = hits.load(Ordering::SeqCst);
        assert!(hits_after_first > 0);

        // Within 10m backoff, Foreground silent check is skipped!
        clock.fetch_add(60_000, Ordering::SeqCst);
        u.check(CheckOptions {
            silent: true,
            trigger: AutoCheckTrigger::Foreground,
            can_auto_check: None,
        });
        assert_eq!(hits.load(Ordering::SeqCst), hits_after_first);

        // proxy_connected with proxyPort == 0 aborts WITHOUT making a direct request!
        u.check(CheckOptions {
            silent: true,
            trigger: AutoCheckTrigger::ProxyConnected,
            can_auto_check: None,
        });
        assert_eq!(hits.load(Ordering::SeqCst), hits_after_first);

        // After 10m backoff expires and feed succeeds -> sets 12h success cooldown!
        fail_feed.store(false, Ordering::SeqCst);
        clock.fetch_add(AUTO_CHECK_FAILURE_RETRY_MS, Ordering::SeqCst);
        let st = u.check(CheckOptions {
            silent: true,
            trigger: AutoCheckTrigger::Resume,
            can_auto_check: None,
        });
        assert!(st.has_update);
        let hits_after_ok = hits.load(Ordering::SeqCst);

        // 1 hour later (< 12h cooldown) -> Periodic silent check skipped!
        clock.fetch_add(60 * 60 * 1000, Ordering::SeqCst);
        u.check(CheckOptions {
            silent: true,
            trigger: AutoCheckTrigger::Periodic,
            can_auto_check: None,
        });
        assert_eq!(hits.load(Ordering::SeqCst), hits_after_ok);
        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn dual_route_failure_prefers_explicit_http_error_over_transport_noise() {
        let http = UpdateNetError::Http("检查更新失败（HTTP 429）".into());
        let transport = UpdateNetError::Transport("connection reset".into());
        assert!(crate::network::pick_failure(http.clone(), transport.clone()).is_http());
        assert!(crate::network::pick_failure(transport, http).is_http());
    }

    #[test]
    fn body_timeout_closes_stalled_stream_and_releases_check_lock() {
        let dir = temp_dir("stalled-body");
        let (origin, _) = spawn_mock_http_server(Arc::new(|_, _| MockHttpResp {
            status: 200,
            headers: vec![],
            body: b"partial".to_vec(),
            delay_ms: 0,
            stall_body: true,
        }));
        let mut cfg = base_cfg(
            &dir,
            DesktopTarget::Win32X64,
            None,
            format!("{origin}/releases"),
        );
        cfg.timings.request_timeout = Duration::from_millis(200);
        cfg.timings.check_timeout = Duration::from_millis(600);
        let u = DesktopUpdater::new(cfg);
        let st = u.check(CheckOptions::default());
        assert_eq!(st.phase, DesktopUpdatePhase::Failed);
        // Lock released: a follow-up cancel/check does not deadlock.
        let st2 = u.cancel();
        assert_eq!(st2.phase, DesktopUpdatePhase::Idle);
        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn proxy_hedged_race_cancels_loser_when_direct_wins_fast() {
        let dir = temp_dir("hedge-race");
        struct MockHedgeTransport {
            direct_calls: AtomicUsize,
            proxy_calls: AtomicUsize,
        }
        impl UpdateTransport for MockHedgeTransport {
            fn get_stream(
                &self,
                _url: &str,
                _headers: &BTreeMap<String, String>,
                proxy_port: u16,
                _timeout: Duration,
                cancel: &CancelToken,
            ) -> Result<HttpResponseStream, UpdateNetError> {
                if proxy_port > 0 {
                    self.proxy_calls.fetch_add(1, Ordering::SeqCst);
                    // Simulate slow proxy that checks cancellation
                    for _ in 0..30 {
                        cancel.check()?;
                        thread::sleep(Duration::from_millis(20));
                    }
                    return Err(UpdateNetError::Timeout("proxy slow".into()));
                }
                self.direct_calls.fetch_add(1, Ordering::SeqCst);
                let body = b"{\"ok\":true}".to_vec();
                Ok(HttpResponseStream {
                    status: 200,
                    content_length: Some(body.len() as u64),
                    content_range: None,
                    etag: None,
                    last_modified: None,
                    reader: Box::new(std::io::Cursor::new(body)),
                })
            }
        }
        let tr = Arc::new(MockHedgeTransport {
            direct_calls: AtomicUsize::new(0),
            proxy_calls: AtomicUsize::new(0),
        });
        let dyn_tr: Arc<dyn UpdateTransport> = tr.clone();
        let res = fetch_update_metadata(
            &dyn_tr,
            "http://127.0.0.1/test",
            &BTreeMap::new(),
            7890,
            &CancelToken::new(),
            NetworkTimings {
                hedge_delay: Duration::from_millis(40),
                request_timeout: Duration::from_millis(1000),
                check_timeout: Duration::from_millis(2000),
            },
            |s| Ok(s.to_string()),
        )
        .unwrap();
        assert_eq!(res, "{\"ok\":true}");
        assert_eq!(tr.proxy_calls.load(Ordering::SeqCst), 1);
        assert_eq!(tr.direct_calls.load(Ordering::SeqCst), 1);
        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn slow_proxy_wins_after_direct_fails_and_oversized_metadata_rejected() {
        struct SlowProxyTransport;
        impl UpdateTransport for SlowProxyTransport {
            fn get_stream(
                &self,
                _url: &str,
                _headers: &BTreeMap<String, String>,
                proxy_port: u16,
                _timeout: Duration,
                _cancel: &CancelToken,
            ) -> Result<HttpResponseStream, UpdateNetError> {
                if proxy_port == 0 {
                    return Err(UpdateNetError::Transport("direct refused".into()));
                }
                thread::sleep(Duration::from_millis(80));
                let body = b"{\"winner\":\"proxy\"}".to_vec();
                Ok(HttpResponseStream {
                    status: 200,
                    content_length: Some(body.len() as u64),
                    content_range: None,
                    etag: None,
                    last_modified: None,
                    reader: Box::new(std::io::Cursor::new(body)),
                })
            }
        }
        let tr: Arc<dyn UpdateTransport> = Arc::new(SlowProxyTransport);
        let res = fetch_update_metadata(
            &tr,
            "http://127.0.0.1/test",
            &BTreeMap::new(),
            7890,
            &CancelToken::new(),
            NetworkTimings {
                hedge_delay: Duration::from_millis(20),
                request_timeout: Duration::from_millis(1000),
                check_timeout: Duration::from_millis(2000),
            },
            |s| Ok(s.to_string()),
        )
        .unwrap();
        assert_eq!(res, "{\"winner\":\"proxy\"}");

        // Oversized metadata (>4 MiB) MUST be rejected before buffering unbounded memory
        let huge = vec![b'x'; crate::network::MAX_METADATA_BYTES + 128];
        let stream = HttpResponseStream {
            status: 200,
            content_length: Some(huge.len() as u64),
            content_range: None,
            etag: None,
            last_modified: None,
            reader: Box::new(std::io::Cursor::new(huge)),
        };
        let err = crate::network::read_metadata_response(
            stream,
            &CancelToken::new(),
            Instant::now() + Duration::from_secs(5),
        )
        .unwrap_err();
        assert!(err.to_string().contains("过大"));
    }

    #[test]
    fn legacy_release_warns_missing_sha_only_when_newer_and_macos_rejects_unrelated_manifest_hash()
    {
        let dir = temp_dir("legacy-macos");
        let sha_good = sha256_hex(b"good-macos");
        let sha_wrong = sha256_hex(b"wrong-file");
        let origin_slot = Arc::new(Mutex::new(String::new()));
        let origin_srv = Arc::clone(&origin_slot);
        let sha_wrong_srv = sha_wrong.clone();

        let (origin, _) = spawn_mock_http_server(Arc::new(move |path, _| {
            let base = origin_srv.lock().unwrap().clone();
            if path == "/legacy-releases" {
                return MockHttpResp::ok_json(json!([{
                    "tag_name": "v0.3.3",
                    "draft": false,
                    "prerelease": false,
                    "assets": [
                        { "id": 1, "name": "HacBox-0.3.3-win-x64.zip", "size": 100, "browser_download_url": format!("{base}/old.zip") }
                    ]
                }]));
            }
            if path == "/macos-releases" {
                return MockHttpResp::ok_json(json!([{
                    "tag_name": "v0.3.3",
                    "draft": false,
                    "prerelease": false,
                    "assets": [
                        { "id": 1, "name": "HacBox-0.3.3-macos-arm64.zip", "size": 100, "browser_download_url": format!("{base}/mac.zip") },
                        { "id": 2, "name": "desktop-release-meta.json", "size": 100, "browser_download_url": format!("{base}/meta.json") }
                    ]
                }]));
            }
            if path == "/meta.json" {
                // Mismatched filename inside meta.assets MUST be rejected!
                return MockHttpResp::ok_json(json!({
                    "version": "0.3.3",
                    "assets": {
                        "darwin-arm64-zip": {
                            "name": "unrelated-other-file.zip",
                            "sha256": sha_wrong_srv
                        }
                    }
                }));
            }
            MockHttpResp::status(404, "missing")
        }));
        *origin_slot.lock().unwrap() = origin.clone();

        // Legacy release with no checksum source warns when update is available
        let u_legacy = DesktopUpdater::new(base_cfg(
            &dir.join("legacy"),
            DesktopTarget::Win32X64,
            None,
            format!("{origin}/legacy-releases"),
        ));
        let st = u_legacy.check(CheckOptions::default());
        assert!(st.has_update);
        assert!(st.error.as_deref().unwrap_or("").contains("SHA-256"));

        // macOS target rejects unrelated manifest hash filename
        let u_mac = DesktopUpdater::new(base_cfg(
            &dir.join("mac"),
            DesktopTarget::MacOsArm64,
            None,
            format!("{origin}/macos-releases"),
        ));
        let st_mac = u_mac.check(CheckOptions::default());
        assert_eq!(st_mac.phase, DesktopUpdatePhase::Failed);
        assert_ne!(sha_good, sha_wrong);
        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn recheck_preserves_paused_progress_on_network_failure_and_cancel_vs_pause_during_headers() {
        let dir = temp_dir("pause-cancel");
        let payload = b"0123456789abcdef";
        let sha = sha256_hex(payload);
        let fail_check = Arc::new(std::sync::atomic::AtomicBool::new(false));
        let fail_srv = Arc::clone(&fail_check);
        let delay_dl_ms = Arc::new(AtomicU16::new(250));
        let delay_srv = Arc::clone(&delay_dl_ms);
        let origin_slot = Arc::new(Mutex::new(String::new()));
        let origin_srv = Arc::clone(&origin_slot);
        let sha_srv = sha.clone();

        let (origin, _) = spawn_mock_http_server(Arc::new(move |path, _| {
            let base = origin_srv.lock().unwrap().clone();
            if path == "/updates/latest.json" {
                if fail_srv.load(Ordering::SeqCst) {
                    return MockHttpResp::status(500, "net down");
                }
                return MockHttpResp::ok_json(json!({
                    "schemaVersion": 1,
                    "desktop": {
                        "win32-x64": {
                            "tag": "v0.3.7",
                            "version": "0.3.7",
                            "assets": {
                                "win32-x64-zip": {
                                    "name": "HacBox-0.3.7-win-x64.zip",
                                    "size": payload.len(),
                                    "downloadUrl": format!("{base}/slow.zip"),
                                    "sha256": sha_srv
                                }
                            }
                        }
                    }
                }));
            }
            if path == "/slow.zip" {
                return MockHttpResp {
                    status: 200,
                    headers: vec![],
                    body: payload.to_vec(),
                    delay_ms: delay_srv.load(Ordering::SeqCst) as u64,
                    stall_body: false,
                };
            }
            MockHttpResp::status(500, "err")
        }));
        *origin_slot.lock().unwrap() = origin.clone();

        let u = DesktopUpdater::new(base_cfg(
            &dir,
            DesktopTarget::Win32X64,
            Some(format!("{origin}/updates/latest.json")),
            format!("{origin}/releases"),
        ));
        u.check(CheckOptions::default());

        // Seed partial file, start download, then PAUSE while awaiting headers -> PAUSED
        let part = dir.join("updates").join("pending-0.3.7.part");
        fs::write(&part, &payload[..4]).unwrap();
        let u_dl = Arc::clone(&u);
        let handle = thread::spawn(move || u_dl.download());
        thread::sleep(Duration::from_millis(50));
        u.pause();
        let paused = handle.join().unwrap();
        assert_eq!(paused.phase, DesktopUpdatePhase::Paused);
        assert!(part.exists());

        // Rechecking while network fails MUST preserve PAUSED phase & partial progress!
        fail_check.store(true, Ordering::SeqCst);
        let after_fail = u.check(CheckOptions::default());
        assert_eq!(after_fail.phase, DesktopUpdatePhase::Paused);
        assert!(part.exists());

        // Start download again and CANCEL while awaiting headers -> IDLE & partial removed!
        let u_dl2 = Arc::clone(&u);
        let handle2 = thread::spawn(move || u_dl2.download());
        thread::sleep(Duration::from_millis(50));
        let cancelled = u.cancel();
        let _ = handle2.join().unwrap();
        assert_eq!(cancelled.phase, DesktopUpdatePhase::Idle);
        assert_eq!(u.get_state().phase, DesktopUpdatePhase::Idle);
        assert!(!part.exists());
        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn manual_download_preempts_inflight_silent_check() {
        let dir = temp_dir("preempt-silent");
        let payload = b"fast-package-bytes";
        let sha = sha256_hex(payload);
        let sha_srv = sha.clone();
        let delay_feed = Arc::new(AtomicU16::new(0));
        let delay_srv = Arc::clone(&delay_feed);
        let origin_slot = Arc::new(Mutex::new(String::new()));
        let origin_srv = Arc::clone(&origin_slot);

        let (origin, _) = spawn_mock_http_server(Arc::new(move |path, _| {
            let base = origin_srv.lock().unwrap().clone();
            if path == "/updates/latest.json" {
                return MockHttpResp {
                    status: 200,
                    headers: vec![("Content-Type".into(), "application/json".into())],
                    body: serde_json::to_vec(&json!({
                        "schemaVersion": 1,
                        "desktop": {
                            "win32-x64": {
                                "tag": "v0.3.8",
                                "version": "0.3.8",
                                "assets": {
                                    "win32-x64-zip": {
                                        "name": "HacBox-0.3.8-win-x64.zip",
                                        "size": payload.len(),
                                        "downloadUrl": format!("{base}/pkg.zip"),
                                        "sha256": sha_srv
                                    }
                                }
                            }
                        }
                    }))
                    .unwrap(),
                    delay_ms: delay_srv.load(Ordering::SeqCst) as u64,
                    stall_body: false,
                };
            }
            if path == "/pkg.zip" {
                return MockHttpResp {
                    status: 200,
                    headers: vec![],
                    body: payload.to_vec(),
                    delay_ms: 0,
                    stall_body: false,
                };
            }
            MockHttpResp::status(404, "missing")
        }));
        *origin_slot.lock().unwrap() = origin.clone();

        let clock = Arc::new(AtomicI64::new(100_000));
        let mut cfg = base_cfg(
            &dir,
            DesktopTarget::Win32X64,
            Some(format!("{origin}/updates/latest.json")),
            format!("{origin}/releases"),
        );
        let clk_ref = Arc::clone(&clock);
        cfg.now = Arc::new(move || clk_ref.load(Ordering::SeqCst));

        let u = DesktopUpdater::new(cfg);
        // Initial check discovers release
        assert!(u.check(CheckOptions::default()).has_update);

        // Advance past 12h cooldown and launch a slow silent check
        clock.fetch_add(AUTO_CHECK_SUCCESS_COOLDOWN_MS + 1000, Ordering::SeqCst);
        delay_feed.store(400, Ordering::SeqCst);
        let u_chk = Arc::clone(&u);
        let chk_thread = thread::spawn(move || {
            u_chk.check(CheckOptions {
                silent: true,
                trigger: AutoCheckTrigger::Periodic,
                can_auto_check: None,
            })
        });
        thread::sleep(Duration::from_millis(50));

        // Manual download immediately preempts silent check and completes READY!
        let dl_state = u.download();
        assert_eq!(dl_state.phase, DesktopUpdatePhase::Ready);
        let _ = chk_thread.join().unwrap();
        assert_eq!(u.get_state().phase, DesktopUpdatePhase::Ready);
        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn cleanup_preserves_forensic_logs_and_load_surfaces_failed_apply_result() {
        let dir = temp_dir("apply-forensics");
        let updates_dir = dir.join("updates");
        fs::create_dir_all(&updates_dir).unwrap();

        let pkg = updates_dir.join("HacBox-0.3.9-win-x64.zip");
        fs::write(&pkg, b"verified-zip").unwrap();
        let stale_zip = updates_dir.join("HacBox-0.3.1-win-x64.zip");
        fs::write(&stale_zip, b"stale").unwrap();
        let log_file = updates_dir.join("apply-update.log");
        fs::write(&log_file, "[2026-12-21] apply started\n").unwrap();
        let result_file = updates_dir.join("last-apply-result.json");
        fs::write(
            &result_file,
            serde_json::to_vec(&json!({
                "ok": false,
                "targetVersion": "0.3.9",
                "error": "mirror failed: file locked by hacbox-core.exe",
                "rolledBack": true,
                "timestamp": "2026-12-21T12:00:00Z"
            }))
            .unwrap(),
        )
        .unwrap();

        // cleanup_update_files_in must remove stale archives while preserving logs & result JSON.
        cleanup_update_files_in(&updates_dir, Some(&pkg));
        assert!(pkg.exists());
        assert!(!stale_zip.exists());
        assert!(log_file.exists(), "apply-update.log must be preserved");
        assert!(
            result_file.exists(),
            "last-apply-result.json must be preserved"
        );

        // Persisting Ready state + creating DesktopUpdater must surface the failed apply error.
        let persisted = DesktopUpdateState {
            phase: DesktopUpdatePhase::Ready,
            target_version: "0.3.9".into(),
            ready_file_path: pkg.to_string_lossy().into_owned(),
            downloaded_bytes: 12,
            total_bytes: 12,
            sha256_verified: Some(true),
            checked_at_ms: 1_700_000_000_000,
            ..Default::default()
        };
        fs::write(
            updates_dir.join("state.json"),
            serde_json::to_vec_pretty(&persisted).unwrap(),
        )
        .unwrap();

        let cfg = base_cfg(
            &dir,
            DesktopTarget::Win32X64,
            None,
            "http://127.0.0.1:1".into(),
        );
        let updater = DesktopUpdater::new(cfg);
        let st = updater.get_state();
        assert_eq!(st.phase, DesktopUpdatePhase::Ready);
        let err = st
            .error
            .as_deref()
            .expect("failed last-apply-result.json must surface error on restart");
        assert!(err.contains("hacbox-core.exe") && err.contains("apply-update.log"));
        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn http_416_resets_stale_partial_and_recovers_cleanly() {
        let dir = temp_dir("http-416");
        let full_data: Vec<u8> = (0..512u32).map(|i| ((i * 7) % 251) as u8).collect();
        let full_sha = sha256_hex(&full_data);
        let data_srv = full_data.clone();
        let sha_srv = full_sha.clone();
        let range_hits = Arc::new(AtomicUsize::new(0));
        let range_hits_srv = Arc::clone(&range_hits);
        let origin_slot = Arc::new(Mutex::new(String::new()));
        let origin_srv = Arc::clone(&origin_slot);

        let (origin, _) = spawn_mock_http_server(Arc::new(move |path, hdrs| {
            let base = origin_srv.lock().unwrap().clone();
            if path == "/updates/latest.json" {
                return MockHttpResp::ok_json(json!({
                    "schemaVersion": 1,
                    "desktop": {
                        "win32-x64": {
                            "tag": "v0.3.10",
                            "version": "0.3.10",
                            "assets": {
                                "win32-x64-zip": {
                                    "name": "HacBox-0.3.10-win-x64.zip",
                                    "size": 0,
                                    "downloadUrl": format!("{base}/pkg.zip"),
                                    "sha256": sha_srv
                                }
                            }
                        }
                    }
                }));
            }
            if path == "/pkg.zip" {
                if hdrs.contains_key("range") {
                    range_hits_srv.fetch_add(1, Ordering::SeqCst);
                    return MockHttpResp::status(416, "range not satisfiable");
                }
                return MockHttpResp {
                    status: 200,
                    headers: vec![("ETag".into(), "\"v10\"".into())],
                    body: data_srv.clone(),
                    delay_ms: 0,
                    stall_body: false,
                };
            }
            MockHttpResp::status(404, "missing")
        }));
        *origin_slot.lock().unwrap() = origin.clone();

        let u = DesktopUpdater::new(base_cfg(
            &dir,
            DesktopTarget::Win32X64,
            Some(format!("{origin}/updates/latest.json")),
            format!("{origin}/releases"),
        ));
        u.check(CheckOptions::default());
        // Seed stale oversized .part file (asset.size is 0 in manifest so server returns 416).
        let part = dir.join("updates").join("pending-0.3.10.part");
        fs::write(&part, vec![0xAA; 900]).unwrap();

        let st = u.download();
        assert_eq!(range_hits.load(Ordering::SeqCst), 1);
        assert_eq!(st.phase, DesktopUpdatePhase::Ready);
        assert_eq!(st.sha256_verified, Some(true));
        assert_eq!(fs::read(&st.ready_file_path).unwrap(), full_data);
        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn empty_sha256_is_blocked_at_install_and_untrusted_github_api_url_rejected() {
        let dir = temp_dir("sha-fail-closed");
        let origin_slot = Arc::new(Mutex::new(String::new()));
        let origin_srv = Arc::clone(&origin_slot);
        let (origin, _) = spawn_mock_http_server(Arc::new(move |path, _| {
            let base = origin_srv.lock().unwrap().clone();
            if path == "/releases" {
                return MockHttpResp::ok_json(json!([
                    {
                        "tag_name": "v0.3.11",
                        "draft": false,
                        "prerelease": false,
                        "html_url": "https://evil.example/releases/v0.3.11",
                        "assets": [
                            {
                                "id": 1,
                                "name": "HacBox-0.3.11-win-x64.zip",
                                "size": 7,
                                "browser_download_url": "https://evil.example/hacrubin/HacBox/releases/download/v0.3.11/evil.zip"
                            },
                            {
                                "id": 2,
                                "name": "HacBox-0.3.11-win-x64.msi",
                                "size": 7,
                                "browser_download_url": format!("{base}/pkg.msi")
                            }
                        ]
                    }
                ]));
            }
            if path == "/pkg.msi" {
                return MockHttpResp {
                    status: 200,
                    headers: vec![],
                    body: b"payload".to_vec(),
                    delay_ms: 0,
                    stall_body: false,
                };
            }
            MockHttpResp::status(404, "missing")
        }));
        *origin_slot.lock().unwrap() = origin.clone();

        let u = DesktopUpdater::new(base_cfg(
            &dir,
            DesktopTarget::Win32X64,
            None,
            format!("{origin}/releases"),
        ));
        let st = u.check(CheckOptions::default());
        let rel = st.release.expect("release parsed");
        // Untrusted foreign ZIP must be skipped; only trusted loopback MSI survives.
        assert_eq!(
            rel.update_asset.as_ref().map(|a| a.name.as_str()),
            Some("HacBox-0.3.11-win-x64.msi")
        );
        // Untrusted html_url must fall back to official GitHub releases URL.
        assert_eq!(rel.html_url, crate::GITHUB_RELEASES_URL);

        let dl = u.download();
        assert_eq!(dl.phase, DesktopUpdatePhase::Ready);
        assert_eq!(dl.sha256_verified, Some(false));
        // Fail-closed: install_and_restart MUST refuse unverified packages without SHA-256!
        let err = u.install_and_restart().unwrap_err();
        assert!(err.contains("SHA-256"));

        // P2-03: State revisions must increase strictly monotonically across state transitions.
        let r1 = u.get_state().revision;
        let r2 = u.cancel().revision;
        assert!(
            r2 > r1,
            "expected monotonic revision increase: r1={r1} r2={r2}"
        );
        let _ = fs::remove_dir_all(&dir);
    }
}
