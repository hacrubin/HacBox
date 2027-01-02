//! Off-thread background runtime owning `CoreClient`, `DesktopUpdater`, `TrayController`,
//! and platform-specific reliability hosts (Windows `Win32SessionEndWatcher` +
//! `UserSessionSysProxy` + `LightweightController`; Linux `XdgAutostartManager` +
//! `LinuxUpdateApplier`; macOS `SMAppService`).

use std::cmp::Reverse;
use std::collections::hash_map::RandomState;
use std::collections::{BinaryHeap, HashMap, VecDeque};
use std::hash::BuildHasher;
use std::io::{Read, Write};
use std::net::TcpListener;
use std::sync::atomic::{AtomicBool, AtomicU64, AtomicUsize, Ordering};
use std::sync::mpsc::Receiver;
use std::sync::{Arc, Condvar, Mutex};
use std::thread;
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};

use hacbox_core_client::{
    AgentAction, AgentStatusSummary, CoreClient, CoreClientConfig, CoreEvent, CoreState,
    CoreStatsSnapshot, CoreStatus, CoreTransportMode, EgressIpInfo, RemoteMcpStatus,
    SnapshotVersionGuard, StateSnapshot, SystemProxyCheck, VersionedPayloadMeta,
    decode_state_snapshot_envelope, extract_snapshot_meta, extract_status_meta, rpc_method,
};
#[cfg(target_os = "windows")]
use hacbox_platform::SessionEndHost;
#[cfg(any(target_os = "windows", target_os = "linux"))]
use hacbox_platform::SystemProxyHost;
use hacbox_platform::{
    AppPaths, AutostartHost, PlatformKind, PlatformServices, SystemProxyWatcher, UpdateApplier,
    UpdateApplyOutcome, default_platform_services,
};
use hacbox_ui::{ResolvedLocale, ToastTone, decode_qr_first_from_bytes};
use hacbox_updater::{AutoCheckTrigger, CheckOptions, DesktopUpdater, DesktopUpdaterConfig};
#[cfg(any(target_os = "windows", target_os = "linux"))]
use hacbox_win_runtime::UserSessionSysProxy;
use hacbox_win_runtime::{
    LightweightAction, LightweightController, LightweightMode, LightweightResult,
    PROXY_CHANGED_EXIT_CODE, PROXY_NOT_APPLIED_EXIT_CODE, WindowsNativeUpdateApplier,
};
#[cfg(target_os = "windows")]
use hacbox_win_runtime::{Win32SessionEndWatcher, Win32SystemProxyWatcher};
use rune::AppHandle;
use serde_json::Value;

use crate::app_state::{
    ActiveModal, AgentAudit, HacAppState, LaunchOptions, LiveStatsHandles, NavPage, QrCameraPhase,
    TRAFFIC_HISTORY_CAPACITY, TrafficTick,
};
use crate::commands::{AppCommand, CommandBus, ProxyMode};
use crate::group_files::FileError;
use crate::tray::TrayController;

/// Pure decision gate for whether synchronous shutdown should clear the Windows WinINet proxy.
/// Returns `false` when detaching into `LightweightMode::Core` (detached core owns the live proxy)
/// or when running under an isolated `--data-dir` test session.
pub const fn should_clear_proxy_on_shutdown(
    detached_for_core_mode: bool,
    isolated_run: bool,
) -> bool {
    !detached_for_core_mode && !isolated_run
}

/// Pure decision gate for whether the Windows desktop GUI owns HKCU WinINet mutations.
/// Elevated `HacBoxCoreService` runs in Session 0 and always delegates HKCU system proxy
/// writes to the interactive GUI, so even `--data-dir` runs MUST manage WinINet when
/// connected to `CoreTransportMode::Service`.
pub const fn should_manage_windows_sys_proxy(
    isolated_run: bool,
    core_mode: CoreTransportMode,
) -> bool {
    !isolated_run || matches!(core_mode, CoreTransportMode::Service)
}

/// A successful switch relaunches the app. On failure keep the current
/// directory active and restore only a connection that was in use.
fn with_migration_stop(
    state: CoreState,
    stop: impl FnOnce() -> hacbox_platform::PlatformResult<()>,
    apply: impl FnOnce() -> hacbox_platform::PlatformResult<()>,
    restore: impl FnOnce(),
) -> hacbox_platform::PlatformResult<()> {
    if state == CoreState::Stopped {
        return apply();
    }
    let result = stop().and_then(|()| apply());
    if result.is_err() && matches!(state, CoreState::Running | CoreState::Starting) {
        restore();
    }
    result
}

/// Publish the selected profile before moving its tool markers. A failed
/// pointer write leaves the tools alone. A failed transfer restores the pointer.
fn switch_data_dir(
    default_dir: &std::path::Path,
    target: &std::path::Path,
    transfer_tools: impl FnOnce() -> hacbox_platform::PlatformResult<()>,
) -> hacbox_platform::PlatformResult<()> {
    use hacbox_platform::{
        PlatformError, paths_equal, read_custom_data_dir, write_custom_data_dir,
    };
    let previous = read_custom_data_dir(default_dir);
    let next = (!paths_equal(target, default_dir)).then_some(target);
    write_custom_data_dir(default_dir, next)?;
    if let Err(err) = transfer_tools() {
        if let Err(rollback) = write_custom_data_dir(default_dir, previous.as_deref()) {
            return Err(PlatformError::Other(format!(
                "{err}. Could not restore the previous data directory: {rollback}"
            )));
        }
        return Err(err);
    }
    Ok(())
}

/// Resolves `PlatformServices` applying optional `--data-dir` CLI override (highest precedence)
/// or persisted `data-dir.json` custom data directory bootstrap pointer.
pub fn resolve_runtime_services(launch: &LaunchOptions) -> PlatformServices {
    let is_packaged = !cfg!(debug_assertions);
    let mut services = default_platform_services(is_packaged);
    if let Some(ref custom_data_dir) = launch.data_dir_override {
        let _ = std::fs::create_dir_all(custom_data_dir);
        services.paths.data_dir = custom_data_dir.clone();
        services.paths.user_data_dir = custom_data_dir.clone();
        services.paths.updates_dir = custom_data_dir.join("updates");
    } else if let Some(custom_data_dir) =
        hacbox_platform::read_custom_data_dir(&services.paths.data_dir)
        && std::fs::create_dir_all(&custom_data_dir).is_ok()
    {
        services.paths.data_dir = custom_data_dir.clone();
        services.paths.user_data_dir = custom_data_dir.clone();
        services.paths.updates_dir = custom_data_dir.join("updates");
    }
    let _ = std::fs::create_dir_all(&services.paths.data_dir);
    let _ = std::fs::create_dir_all(&services.paths.updates_dir);
    services
}

/// 1:1 Android/Electron egress IP probe timing constants.
pub const EGRESS_CONFIRM_RETRY_MS: u64 = 1_200;
pub const EGRESS_RESUME_STALE_MS: u64 = 60_000;
pub const EGRESS_CACHE_TTL_MS: u64 = 300_000;
pub const MAX_EGRESS_CACHE_ENTRIES: usize = 32;
pub const EGRESS_RECHECK_DELAYS_MS: [u64; 2] = [15_000, 45_000];

/// Resolved outbound route signature for egress IP inspection (`target_group_tag == ""` unless
/// running in proxy + policy-groups mode).
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct EgressRouteDescriptor {
    pub core_sig: String,
    pub route_sig: String,
    pub use_proxy: bool,
    pub target_group_tag: String,
    pub expected_direct: bool,
    pub active_leaf: String,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct EgressTrigger {
    pub force: bool,
    pub delay_ms: u64,
    pub retry_step: u8,
}

#[derive(Debug, Clone)]
pub enum EgressPrepareOutcome {
    Deferred {
        clear_stale_ip: bool,
    },
    CacheHit {
        info: EgressIpInfo,
        probe_key: String,
        target_group_tag: String,
    },
    SkipAlreadyFresh,
    Run {
        probe_key: String,
        target_group_tag: String,
        expected_direct: bool,
        clear_stale_ip: bool,
        preview_cached: Option<EgressIpInfo>,
    },
}

/// Computes the exact outbound tag and direct/proxy expectation for `egress/inspect`, matching
/// Go `core-daemon/internal/rpc/server.go:4542-4569` and Electron `useAppStore.ts:1599-1604`.
pub fn resolve_egress_route(snap: &StateSnapshot, wanted_group: &str) -> EgressRouteDescriptor {
    let running = snap.status.state == CoreState::Running;
    let mode = {
        let m = snap.settings.outbound_mode.trim();
        if m.is_empty() {
            "RULE".to_string()
        } else {
            m.to_ascii_uppercase()
        }
    };
    let use_proxy = running && mode != "DIRECT";
    let policy_enabled = snap.settings.policy_groups_enabled.unwrap_or(false);
    let runtime_groups = snap.runtime_groups.as_deref().unwrap_or(&[]);
    let policy_groups = snap.policy_groups.as_deref().unwrap_or(&[]);

    let target_group_tag = if !use_proxy || !policy_enabled {
        String::new()
    } else {
        let wanted = wanted_group.trim();
        let wanted_exists = !wanted.is_empty()
            && (runtime_groups.iter().any(|g| g.tag == wanted)
                || policy_groups.iter().any(|g| g.tag == wanted));
        if wanted_exists {
            wanted.to_string()
        } else {
            runtime_groups
                .first()
                .map(|g| g.tag.clone())
                .or_else(|| policy_groups.first().map(|g| g.tag.clone()))
                .unwrap_or_default()
        }
    };

    let matched_runtime = if !target_group_tag.is_empty() {
        runtime_groups.iter().find(|g| g.tag == target_group_tag)
    } else {
        None
    };

    let expected_direct = if !use_proxy {
        true
    } else if let Some(g) = matched_runtime {
        g.resolved.eq_ignore_ascii_case("direct") || g.selected.eq_ignore_ascii_case("direct")
    } else {
        false
    };

    let active_leaf = if !use_proxy {
        "direct".to_string()
    } else if let Some(smart) = runtime_groups
        .iter()
        .find(|g| g.group_type == "smart" && g.tag == "proxy")
    {
        format!(
            "smart:{}:{}",
            snap.settings.smart_mode.active_group_id, smart.resolved
        )
    } else if let Some(g) = matched_runtime {
        format!("{}->{}", g.selected, g.resolved)
    } else if !target_group_tag.is_empty() {
        target_group_tag.clone()
    } else {
        let pid = if snap.status.active_profile_id > 0 {
            snap.status.active_profile_id
        } else {
            snap.settings.selected_profile_id
        };
        format!("p{pid}")
    };

    let core_sig = format!("{:?}", snap.status.state);
    let route_sig = format!(
        "{mode}:{}:{policy_enabled}:{target_group_tag}:{active_leaf}",
        snap.settings.mixed_port
    );

    EgressRouteDescriptor {
        core_sig,
        route_sig,
        use_proxy,
        target_group_tag,
        expected_direct,
        active_leaf,
    }
}

/// Structured route identity used to detect Smart leaf-only shifts without string parsing.
#[derive(Debug, Clone, PartialEq, Eq)]
struct EgressRouteIdentity {
    mode: String,
    mixed_port: u16,
    policy_enabled: bool,
    target_group_tag: String,
    expected_direct: bool,
    smart_group_id: Option<i64>,
    active_leaf: String,
}

impl EgressRouteIdentity {
    fn from_snapshot(snap: &StateSnapshot, desc: &EgressRouteDescriptor) -> Self {
        let mode = {
            let m = snap.settings.outbound_mode.trim();
            if m.is_empty() {
                "RULE".to_string()
            } else {
                m.to_ascii_uppercase()
            }
        };
        let smart_group_id = desc
            .active_leaf
            .starts_with("smart:")
            .then_some(snap.settings.smart_mode.active_group_id);
        Self {
            mode,
            mixed_port: snap.settings.mixed_port,
            policy_enabled: snap.settings.policy_groups_enabled.unwrap_or(false),
            target_group_tag: desc.target_group_tag.clone(),
            expected_direct: desc.expected_direct,
            smart_group_id,
            active_leaf: desc.active_leaf.clone(),
        }
    }

    fn is_smart_leaf_shift_from(&self, prev: &Self) -> bool {
        prev.smart_group_id.is_some()
            && prev.smart_group_id == self.smart_group_id
            && prev.mode == self.mode
            && prev.mixed_port == self.mixed_port
            && prev.policy_enabled == self.policy_enabled
            && prev.target_group_tag == self.target_group_tag
            && prev.expected_direct == self.expected_direct
            && prev.active_leaf != self.active_leaf
    }
}

#[derive(Debug, Clone)]
struct InFlightEgressProbe {
    key: String,
    core_epoch: u64,
    route_epoch: u64,
    host_epoch: u64,
    target_group_tag: String,
    expected_direct: bool,
    is_smart: bool,
    hydrated_core_snapshot: bool,
}

/// Deterministic, lock-local egress IP probe state machine mirroring Android `CoreController.kt`
/// and Electron `useAppStore.ts` (`EgressProbeScheduler`). Zero I/O runs while locked.
#[derive(Debug)]
pub struct EgressProbeCore {
    pub core_epoch: u64,
    pub route_epoch: u64,
    pub host_epoch: u64,
    pub app_foreground: bool,
    pub dashboard_visible: bool,
    pub pending_resync: bool,
    pub last_success_at: Option<Instant>,
    pub last_error: Option<String>,
    pub in_flight_probe_key: Option<String>,
    in_flight: Option<InFlightEgressProbe>,
    // Tracks an `on_core_status(Running|Stopped)` transition whose accompanying `StateSnapshot`
    // has not yet arrived so `on_snapshot` coalesces into Probe #1 instead of cancelling it.
    pending_core_snapshot_state: Option<CoreState>,
    // Core epoch of a scheduled pre-flight probe timer (before `prepare_scheduled_probe`).
    pending_timer_core_epoch: Option<u64>,
    // Set when a Smart leaf shifts while a Smart probe is already in flight; triggers a quiet
    // follow-up once the in-flight probe settles instead of repeatedly cancelling it.
    deferred_smart_followup: bool,
    // Keep the current proxy IP visible while a quiet Smart leaf follow-up probe refreshes.
    smart_followup_keep_ip: bool,
    // A deduplicated request must not cancel the probe it depends on.
    active_probe_seq: u64,
    // Includes deduplicated probes but excludes requests still waiting on a timer.
    prepared_probe_seq: u64,
    pub last_probe_key: Option<String>,
    pub last_core_sig: Option<String>,
    pub last_route_sig: Option<String>,
    last_route_id: Option<EgressRouteIdentity>,
    pub last_expected_direct: Option<bool>,
    pub selected_target_group: String,
    cache: HashMap<String, (Instant, EgressIpInfo)>,
}

impl EgressProbeCore {
    pub fn new(app_foreground: bool, dashboard_visible: bool) -> Self {
        Self {
            core_epoch: 0,
            route_epoch: 0,
            host_epoch: 0,
            app_foreground,
            dashboard_visible,
            pending_resync: false,
            last_success_at: None,
            last_error: None,
            in_flight_probe_key: None,
            in_flight: None,
            pending_core_snapshot_state: None,
            pending_timer_core_epoch: None,
            deferred_smart_followup: false,
            smart_followup_keep_ip: false,
            active_probe_seq: 0,
            prepared_probe_seq: 0,
            last_probe_key: None,
            last_core_sig: None,
            last_route_sig: None,
            last_route_id: None,
            last_expected_direct: None,
            selected_target_group: String::new(),
            cache: HashMap::new(),
        }
    }

    pub fn probe_key(&self, desc: &EgressRouteDescriptor) -> String {
        format!(
            "c{}:r{}:h{}:{}:{}:{}",
            self.core_epoch,
            self.route_epoch,
            self.host_epoch,
            if desc.expected_direct {
                "direct"
            } else {
                "proxy"
            },
            desc.target_group_tag,
            desc.active_leaf
        )
    }

    fn get_fresh_cache(
        &self,
        key: &str,
        expected_direct: bool,
        now: Instant,
    ) -> Option<EgressIpInfo> {
        let (ts, info) = self.cache.get(key)?;
        if info.is_direct != expected_direct {
            return None;
        }
        if now.saturating_duration_since(*ts) >= Duration::from_millis(EGRESS_CACHE_TTL_MS) {
            return None;
        }
        Some(info.clone())
    }

    fn is_stale(&self, now: Instant) -> bool {
        self.last_success_at.is_none_or(|t| {
            now.saturating_duration_since(t) >= Duration::from_millis(EGRESS_RESUME_STALE_MS)
        })
    }

    pub fn on_snapshot(&mut self, snap: &StateSnapshot) -> Option<EgressTrigger> {
        let desc = resolve_egress_route(snap, &self.selected_target_group);
        let route_id = EgressRouteIdentity::from_snapshot(snap, &desc);
        if self.last_core_sig.is_none() {
            self.last_core_sig = Some(desc.core_sig);
            self.last_route_sig = Some(desc.route_sig);
            self.last_route_id = Some(route_id);
            self.last_expected_direct = Some(desc.expected_direct);
            self.pending_timer_core_epoch = Some(self.core_epoch);
            return Some(EgressTrigger {
                force: false,
                delay_ms: 0,
                retry_step: 0,
            });
        }

        let core_moved = self.last_core_sig.as_deref() != Some(desc.core_sig.as_str());
        let route_moved = self.last_route_sig.as_deref() != Some(desc.route_sig.as_str());
        let smart_leaf_shift = self
            .last_route_id
            .as_ref()
            .is_some_and(|prev| route_id.is_smart_leaf_shift_from(prev));
        self.last_core_sig = Some(desc.core_sig);
        self.last_route_sig = Some(desc.route_sig);
        self.last_route_id = Some(route_id);

        if core_moved && matches!(snap.status.state, CoreState::Running | CoreState::Stopped) {
            self.core_epoch += 1;
            if route_moved {
                self.route_epoch += 1;
            }
            self.pending_core_snapshot_state = None;
            self.deferred_smart_followup = false;
            self.smart_followup_keep_ip = false;
            self.pending_timer_core_epoch = Some(self.core_epoch);
            let delay_ms = if snap.status.state == CoreState::Running {
                80
            } else {
                120
            };
            return Some(EgressTrigger {
                force: false,
                delay_ms,
                retry_step: 0,
            });
        }

        // Coalesce the StateSnapshot accompanying `CoreEvent::CoreState(Running|Stopped)`:
        // `on_core_status` already bumped `core_epoch` and scheduled Probe #1; do NOT bump
        // `route_epoch` and cancel Probe #1 when the matching snapshot hydrates `last_route_sig`.
        if !core_moved && self.pending_core_snapshot_state == Some(snap.status.state) {
            self.pending_core_snapshot_state = None;
            if self.pending_timer_core_epoch == Some(self.core_epoch) && self.in_flight.is_none() {
                return None;
            }
            if let Some(ref mut inflight) = self.in_flight
                && inflight.core_epoch == self.core_epoch
                && inflight.target_group_tag == desc.target_group_tag
                && inflight.expected_direct == desc.expected_direct
            {
                inflight.hydrated_core_snapshot = true;
                if desc.active_leaf.starts_with("smart:") {
                    inflight.is_smart = true;
                }
                return None;
            }
        }

        if route_moved && !matches!(snap.status.state, CoreState::Starting | CoreState::Stopping) {
            // Coalesce Smart cold-start leaf shifts so an in-flight probe is NOT repeatedly
            // cancelled on initial Smart batches.
            if smart_leaf_shift && snap.status.state == CoreState::Running {
                if self.pending_timer_core_epoch == Some(self.core_epoch)
                    && self.in_flight.is_none()
                {
                    return None;
                }
                if self.in_flight.as_ref().is_some_and(|f| {
                    f.is_smart
                        && f.core_epoch == self.core_epoch
                        && f.expected_direct == desc.expected_direct
                }) {
                    self.deferred_smart_followup = true;
                    return None;
                }
                self.route_epoch += 1;
                self.smart_followup_keep_ip = true;
                self.pending_timer_core_epoch = Some(self.core_epoch);
                return Some(EgressTrigger {
                    force: false,
                    delay_ms: 400,
                    retry_step: 0,
                });
            }

            self.route_epoch += 1;
            self.deferred_smart_followup = false;
            self.smart_followup_keep_ip = false;
            self.pending_timer_core_epoch = Some(self.core_epoch);
            let delay_ms = if snap.status.state == CoreState::Running {
                120
            } else {
                0
            };
            return Some(EgressTrigger {
                force: false,
                delay_ms,
                retry_step: 0,
            });
        }

        None
    }

    pub fn on_core_status(&mut self, status: &CoreStatus) -> Option<EgressTrigger> {
        let sig = format!("{:?}", status.state);
        let prev = self.last_core_sig.replace(sig.clone());
        if prev.as_deref() == Some(sig.as_str()) {
            return None;
        }
        match status.state {
            CoreState::Running => {
                self.core_epoch += 1;
                self.pending_core_snapshot_state = Some(CoreState::Running);
                self.pending_timer_core_epoch = Some(self.core_epoch);
                self.deferred_smart_followup = false;
                self.smart_followup_keep_ip = false;
                Some(EgressTrigger {
                    force: false,
                    delay_ms: 80,
                    retry_step: 0,
                })
            }
            CoreState::Stopped if prev.is_some() => {
                self.core_epoch += 1;
                self.pending_core_snapshot_state = Some(CoreState::Stopped);
                self.pending_timer_core_epoch = Some(self.core_epoch);
                self.deferred_smart_followup = false;
                self.smart_followup_keep_ip = false;
                Some(EgressTrigger {
                    force: false,
                    delay_ms: 120,
                    retry_step: 0,
                })
            }
            _ => {
                self.pending_core_snapshot_state = None;
                None
            }
        }
    }

    pub fn on_policy_select(
        &mut self,
        snap: &StateSnapshot,
        group_tag: &str,
    ) -> Option<EgressTrigger> {
        if snap.status.state != CoreState::Running {
            return None;
        }
        let desc = resolve_egress_route(snap, &self.selected_target_group);
        if desc.use_proxy
            && (desc.target_group_tag.is_empty() || desc.target_group_tag == group_tag)
        {
            self.route_epoch += 1;
            self.deferred_smart_followup = false;
            self.smart_followup_keep_ip = false;
            self.pending_timer_core_epoch = Some(self.core_epoch);
            return Some(EgressTrigger {
                force: true,
                delay_ms: 220,
                retry_step: 0,
            });
        }
        None
    }

    pub fn on_set_target_group(&mut self, tag: String) -> EgressTrigger {
        self.selected_target_group = tag;
        self.route_epoch += 1;
        self.deferred_smart_followup = false;
        self.smart_followup_keep_ip = false;
        self.pending_timer_core_epoch = Some(self.core_epoch);
        EgressTrigger {
            force: true,
            delay_ms: 0,
            retry_step: 0,
        }
    }

    pub fn on_host_network_changed(&mut self) -> Option<EgressTrigger> {
        self.host_epoch += 1;
        self.cache.clear();
        self.last_probe_key = None;
        self.in_flight_probe_key = None;
        self.in_flight = None;
        self.deferred_smart_followup = false;
        self.smart_followup_keep_ip = false;
        if self.app_foreground && self.dashboard_visible {
            self.pending_resync = false;
            self.pending_timer_core_epoch = Some(self.core_epoch);
            Some(EgressTrigger {
                force: false,
                delay_ms: 600,
                retry_step: 0,
            })
        } else {
            self.pending_resync = true;
            None
        }
    }

    pub fn on_foreground_changed(&mut self, visible: bool, now: Instant) -> Option<EgressTrigger> {
        let prev = self.app_foreground;
        self.app_foreground = visible;
        if !visible {
            return None;
        }
        let stale = self.is_stale(now);
        let had_err = self.last_error.is_some();
        if self.dashboard_visible && (!prev || self.pending_resync || stale || had_err) {
            let delay_ms = if self.pending_resync || stale || had_err {
                180
            } else {
                0
            };
            self.pending_resync = false;
            Some(EgressTrigger {
                force: stale || had_err,
                delay_ms,
                retry_step: 0,
            })
        } else {
            None
        }
    }

    pub fn on_dashboard_visibility_changed(
        &mut self,
        visible: bool,
        now: Instant,
    ) -> Option<EgressTrigger> {
        let prev = self.dashboard_visible;
        self.dashboard_visible = visible;
        if !visible || !self.app_foreground {
            return None;
        }
        let stale = self.is_stale(now);
        let had_err = self.last_error.is_some();
        if !prev || self.pending_resync || stale || had_err {
            self.pending_resync = false;
            Some(EgressTrigger {
                force: stale || had_err,
                delay_ms: 0,
                retry_step: 0,
            })
        } else {
            None
        }
    }

    fn reserve_retry(&mut self, owner: u64, scheduled: &AtomicU64) -> Option<u64> {
        if self.active_probe_seq != owner {
            return None;
        }
        if !self.app_foreground || !self.dashboard_visible {
            self.pending_resync = true;
            return None;
        }
        // A newer scheduled request has priority over this delayed retry.
        let next = self.prepared_probe_seq + 1;
        scheduled
            .compare_exchange(
                self.prepared_probe_seq,
                next,
                Ordering::AcqRel,
                Ordering::Acquire,
            )
            .ok()
            .map(|_| next)
    }

    fn prepare_scheduled_probe(
        &mut self,
        seq: u64,
        snap: &StateSnapshot,
        force: bool,
        now: Instant,
    ) -> EgressPrepareOutcome {
        self.prepared_probe_seq = seq;
        self.pending_timer_core_epoch = None;
        let outcome = self.prepare_probe(snap, force, now);
        match outcome {
            EgressPrepareOutcome::SkipAlreadyFresh
            | EgressPrepareOutcome::Deferred {
                clear_stale_ip: false,
            } => {}
            EgressPrepareOutcome::Run { .. } => self.active_probe_seq = seq,
            _ => {
                self.in_flight_probe_key = None;
                self.in_flight = None;
                self.active_probe_seq = seq;
            }
        }
        outcome
    }

    pub fn prepare_probe(
        &mut self,
        snap: &StateSnapshot,
        force: bool,
        now: Instant,
    ) -> EgressPrepareOutcome {
        let desc = resolve_egress_route(snap, &self.selected_target_group);
        let path_flipped = self
            .last_expected_direct
            .is_some_and(|prev| prev != desc.expected_direct);
        self.last_expected_direct = Some(desc.expected_direct);
        let key = self.probe_key(&desc);
        let route_changed = self.last_probe_key.as_deref() != Some(key.as_str());
        let keep_ip_for_smart_refresh = std::mem::take(&mut self.smart_followup_keep_ip);
        let clear_stale_ip =
            path_flipped || (!keep_ip_for_smart_refresh && route_changed && desc.use_proxy);

        if !force && (!self.app_foreground || !self.dashboard_visible) {
            self.pending_resync = true;
            if clear_stale_ip {
                self.last_probe_key = None;
            }
            return EgressPrepareOutcome::Deferred { clear_stale_ip };
        }

        if !force && let Some(info) = self.get_fresh_cache(&key, desc.expected_direct, now) {
            self.last_probe_key = Some(key.clone());
            self.last_error = None;
            self.pending_resync = false;
            self.in_flight_probe_key = None;
            self.in_flight = None;
            return EgressPrepareOutcome::CacheHit {
                info,
                probe_key: key,
                target_group_tag: desc.target_group_tag,
            };
        }

        if !force
            && (self.in_flight_probe_key.as_deref() == Some(key.as_str())
                || (self.last_probe_key.as_deref() == Some(key.as_str())
                    && self.last_error.is_none()))
        {
            return EgressPrepareOutcome::SkipAlreadyFresh;
        }

        let preview_cached = if clear_stale_ip {
            self.get_fresh_cache(&key, desc.expected_direct, now)
        } else {
            None
        };

        self.in_flight_probe_key = Some(key.clone());
        self.in_flight = Some(InFlightEgressProbe {
            key: key.clone(),
            core_epoch: self.core_epoch,
            route_epoch: self.route_epoch,
            host_epoch: self.host_epoch,
            target_group_tag: desc.target_group_tag.clone(),
            expected_direct: desc.expected_direct,
            is_smart: desc.active_leaf.starts_with("smart:"),
            hydrated_core_snapshot: false,
        });
        self.pending_resync = false;

        EgressPrepareOutcome::Run {
            probe_key: key,
            target_group_tag: desc.target_group_tag,
            expected_direct: desc.expected_direct,
            clear_stale_ip,
            preview_cached,
        }
    }

    pub fn record_success(&mut self, key: &str, info: EgressIpInfo, now: Instant) {
        if self.in_flight_probe_key.as_deref() == Some(key) {
            self.in_flight_probe_key = None;
            self.in_flight = None;
        }
        self.last_probe_key = Some(key.to_string());
        self.last_success_at = Some(now);
        self.last_error = None;
        if self.cache.len() >= MAX_EGRESS_CACHE_ENTRIES
            && !self.cache.contains_key(key)
            && let Some(oldest_key) = self
                .cache
                .iter()
                .min_by_key(|(_, (ts, _))| *ts)
                .map(|(k, _)| k.clone())
        {
            self.cache.remove(&oldest_key);
        }
        self.cache.insert(key.to_string(), (now, info));
    }

    pub fn record_failure(&mut self, key: &str, err: String, retry_step: u8) -> Option<(u64, u8)> {
        if self.in_flight_probe_key.as_deref() == Some(key) {
            self.in_flight_probe_key = None;
            self.in_flight = None;
        }
        self.last_error = Some(err);
        if self.app_foreground && self.dashboard_visible {
            EGRESS_RECHECK_DELAYS_MS
                .get(retry_step as usize)
                .map(|&delay| (delay, retry_step + 1))
        } else {
            self.pending_resync = true;
            None
        }
    }

    pub fn clear_in_flight(&mut self, key: &str) {
        if self.in_flight_probe_key.as_deref() == Some(key) {
            self.in_flight_probe_key = None;
            self.in_flight = None;
        }
    }

    pub fn take_deferred_smart_followup(
        &mut self,
        snap: Option<&StateSnapshot>,
        completed_key: &str,
        succeeded: bool,
    ) -> Option<EgressTrigger> {
        if !std::mem::take(&mut self.deferred_smart_followup) {
            return None;
        }
        let s = snap?;
        if s.status.state != CoreState::Running {
            return None;
        }
        let desc = resolve_egress_route(s, &self.selected_target_group);
        if !desc.active_leaf.starts_with("smart:") || self.probe_key(&desc) == completed_key {
            return None;
        }
        self.route_epoch += 1;
        self.smart_followup_keep_ip = succeeded;
        self.pending_timer_core_epoch = Some(self.core_epoch);
        Some(EgressTrigger {
            force: false,
            delay_ms: if succeeded { 400 } else { 150 },
            retry_step: 0,
        })
    }

    pub fn accepts_probe(
        &self,
        snap: Option<&StateSnapshot>,
        key: &str,
        info: &EgressIpInfo,
    ) -> bool {
        snap.is_some_and(|s| {
            let desc = resolve_egress_route(s, &self.selected_target_group);
            if info.is_direct != desc.expected_direct {
                return false;
            }
            if key == self.probe_key(&desc) {
                return true;
            }
            // Accept an in-flight probe on the exact same core/route/host epoch & target group
            // when Smart cold-start shifted its leaf mid-flight or when the post-Connect snapshot
            // hydrated runtime_groups after Probe #1 already started.
            self.in_flight.as_ref().is_some_and(|f| {
                f.key == key
                    && f.core_epoch == self.core_epoch
                    && f.route_epoch == self.route_epoch
                    && f.host_epoch == self.host_epoch
                    && f.target_group_tag == desc.target_group_tag
                    && f.expected_direct == desc.expected_direct
                    && ((f.is_smart && desc.active_leaf.starts_with("smart:"))
                        || f.hydrated_core_snapshot)
            })
        })
    }

    #[cfg(test)]
    pub fn cache_len(&self) -> usize {
        self.cache.len()
    }
}

struct ToastDismissQueue {
    heap: BinaryHeap<Reverse<(Instant, u64)>>,
    shutdown: bool,
}

/// Single daemon timer thread driving automatic Toast dismissal (0 threads spawned per toast).
struct ToastDismissScheduler {
    inner: Arc<(Mutex<ToastDismissQueue>, Condvar)>,
}

impl ToastDismissScheduler {
    fn start(app_handle: AppHandle<HacAppState>) -> Self {
        let inner = Arc::new((
            Mutex::new(ToastDismissQueue {
                heap: BinaryHeap::new(),
                shutdown: false,
            }),
            Condvar::new(),
        ));
        let worker = Arc::clone(&inner);
        thread::Builder::new()
            .name("hacbox-toast-timer".into())
            .spawn(move || {
                let (lock, cvar) = &*worker;
                let mut q = lock.lock().unwrap();
                loop {
                    if q.shutdown {
                        break;
                    }
                    let Some(&Reverse((deadline, id))) = q.heap.peek() else {
                        q = cvar.wait(q).unwrap();
                        continue;
                    };
                    let now = Instant::now();
                    if deadline <= now {
                        q.heap.pop();
                        drop(q);
                        app_handle.update(move |st, _| {
                            st.dismiss_toast(id);
                        });
                        q = lock.lock().unwrap();
                    } else {
                        let (guard, _) = cvar.wait_timeout(q, deadline - now).unwrap();
                        q = guard;
                    }
                }
            })
            .ok();
        Self { inner }
    }

    fn schedule(&self, id: u64, delay_ms: u64) {
        let (lock, cvar) = &*self.inner;
        let mut q = lock.lock().unwrap();
        if q.shutdown {
            return;
        }
        q.heap.push(Reverse((
            Instant::now() + Duration::from_millis(delay_ms),
            id,
        )));
        cvar.notify_one();
    }

    fn shutdown(&self) {
        let (lock, cvar) = &*self.inner;
        let mut q = lock.lock().unwrap();
        q.shutdown = true;
        q.heap.clear();
        cvar.notify_all();
    }
}

/// RPC replies and state broadcasts arrive on different threads. Keep the
/// revision check and its side effects ordered, including the proxy helper.
#[derive(Default)]
struct SnapshotPublication(Mutex<SnapshotVersionGuard>);

impl SnapshotPublication {
    fn publish(&self, meta: VersionedPayloadMeta, apply: impl FnOnce()) -> bool {
        let mut order = self.0.lock().unwrap();
        if !order.accept(&meta) {
            return false;
        }
        apply();
        true
    }

    fn publish_latency_clear(
        &self,
        snap: StateSnapshot,
        group_id: i64,
        batch: &TestBatcher,
        apply: impl FnOnce(StateSnapshot),
    ) -> bool {
        self.publish(extract_snapshot_meta(Some(&snap)), || {
            // A newer StateSync can win the race with this reply.
            batch.discard(group_id, &snap);
            apply(snap);
        })
    }

    fn reconnect(&self, reset_ui: impl FnOnce()) {
        let mut order = self.0.lock().unwrap();
        order.reset();
        reset_ui();
    }
}

/// Scoped guard that suppresses transient `CoreState::Stopped` status events emitted by
/// `settings/update` while an intake auto-connect sequence (`settings/update` -> `core/start`)
/// is in flight, preventing the UI from bouncing `Starting -> Stopped -> Starting`.
struct SuppressStoppedGuard(Arc<AtomicUsize>);

impl SuppressStoppedGuard {
    fn new(counter: Arc<AtomicUsize>) -> Self {
        counter.fetch_add(1, Ordering::AcqRel);
        Self(counter)
    }
}

impl Drop for SuppressStoppedGuard {
    fn drop(&mut self) {
        self.0.fetch_sub(1, Ordering::AcqRel);
    }
}

/// Shared handle to the background runtime so OS hooks (`on_quit`, `WM_ENDSESSION`)
/// can trigger synchronous, idempotent shutdown cleanly from any thread.
pub struct RuntimeController {
    test_batcher: TestBatcher,
    app_handle: AppHandle<HacAppState>,
    bus: CommandBus,
    core: Arc<CoreClient>,
    updater: Arc<DesktopUpdater>,
    tray: Arc<TrayController>,
    autostart: Arc<dyn AutostartHost>,
    paths: AppPaths,
    #[cfg(any(target_os = "windows", target_os = "linux"))]
    sys_proxy: Arc<UserSessionSysProxy>,
    #[cfg(target_os = "linux")]
    service_session_proxy: AtomicBool,
    connections_visible: AtomicBool,
    connections_pending: AtomicBool,
    #[cfg(target_os = "windows")]
    session_watcher: Arc<Win32SessionEndWatcher>,
    sys_proxy_watcher: Arc<dyn SystemProxyWatcher>,
    sys_proxy_check_inflight: AtomicBool,
    sys_proxy_check_pending: AtomicBool,
    lightweight: Arc<Mutex<LightweightController>>,
    started_at: Instant,
    isolated_run: bool,
    publication: SnapshotPublication,
    latest_snapshot: Arc<Mutex<Option<StateSnapshot>>>,
    shutdown_started: AtomicBool,
    detached_for_core_mode: AtomicBool,
    startup_autoconnect_done: AtomicBool,
    autostart_sync: Mutex<AutostartSync>,
    service_recovery: Mutex<ServiceRecovery>,
    #[cfg(target_os = "macos")]
    mac_network_busy: AtomicBool,
    last_applied_color_scheme: Mutex<Option<rune::ColorScheme>>,
    suppress_stopped_status_events: Arc<AtomicUsize>,
    apps_seq: AtomicU64,
    procs_seq: AtomicU64,
    bundles_seq: AtomicU64,
    syncing_tools: Arc<Mutex<std::collections::HashSet<String>>>,
    updating_rulesets: Arc<Mutex<std::collections::HashSet<String>>>,
    updating_all_rulesets: Arc<AtomicBool>,
    qr_camera_gen: AtomicU64,
    qr_camera_stop: Mutex<Option<Arc<AtomicBool>>>,
    egress_core: Mutex<EgressProbeCore>,
    egress_probe_seq: AtomicU64,
    toast_timer: ToastDismissScheduler,
    live_stats: LiveStatsHandles,
    pending_stats: Mutex<PendingStatsBuffer>,
}

#[derive(Default)]
struct PendingStatsBuffer {
    latest: Option<CoreStatsSnapshot>,
    ticks: VecDeque<TrafficTick>,
}

impl PendingStatsBuffer {
    fn push(&mut self, stats: CoreStatsSnapshot) {
        if self.ticks.len() >= TRAFFIC_HISTORY_CAPACITY {
            self.ticks.pop_front();
        }
        self.ticks.push_back(TrafficTick {
            up_bytes_per_sec: stats.uplink_rate.max(0) as f64,
            down_bytes_per_sec: stats.downlink_rate.max(0) as f64,
            proxy_up_rate: stats.proxy_up_rate.max(0) as f64,
            proxy_down_rate: stats.proxy_down_rate.max(0) as f64,
        });
        self.latest = Some(stats);
    }

    fn drain(&mut self) -> Option<(CoreStatsSnapshot, Vec<TrafficTick>)> {
        let latest = self.latest.take()?;
        let ticks = self.ticks.drain(..).collect();
        Some((latest, ticks))
    }
}

#[derive(Default)]
struct AutostartSync {
    synced: Option<bool>,
    retry: Option<(bool, Instant, u8)>,
}

impl AutostartSync {
    // A successful registry write followed by a failed legacy delete still
    // needs a retry. Re-read ownership on every attempt, including retries.
    fn sync(
        &mut self,
        host: &dyn AutostartHost,
        silent: bool,
        now: Instant,
    ) -> Result<Option<bool>, (hacbox_platform::PlatformError, Option<Duration>)> {
        if self.synced == Some(silent) {
            return Ok(None);
        }
        let failures = match self.retry {
            Some((want, when, _)) if want == silent && now < when => return Ok(None),
            Some((want, _, count)) if want == silent => count,
            _ => 0,
        };
        let result = host.is_enabled().and_then(|enabled| {
            if enabled {
                host.set_enabled_with_silent(true, silent)
            } else {
                Ok(false)
            }
        });
        match result {
            Ok(actual) => {
                self.synced = Some(silent);
                self.retry = None;
                Ok(Some(actual))
            }
            Err(e) => {
                self.synced = None;
                let delay = Duration::from_secs(match failures {
                    0 => 2,
                    1 => 8,
                    _ => 60,
                });
                self.retry = Some((silent, now + delay, failures.saturating_add(1)));
                Err((e, (failures < 2).then_some(delay)))
            }
        }
    }
}

#[derive(Default)]
struct ServiceRecovery {
    // Captured before privilege/install. A failed reconnect resets the client's
    // stale flag, but must not erase this decision on the next attempt.
    resume: Option<bool>,
    busy: bool,
}

impl ServiceRecovery {
    fn begin(&mut self, initial: Option<bool>) -> bool {
        if self.busy {
            return false;
        }
        if self.resume.is_none() {
            self.resume = initial;
        }
        self.busy = true;
        true
    }

    fn finish(&mut self, success: bool) {
        self.busy = false;
        if success {
            self.resume = None;
        }
    }

    fn cancel(&mut self) {
        self.resume = None;
    }

    fn restore(
        generation: u64,
        resume: bool,
        shutdown: &AtomicBool,
        state: impl FnOnce(u64) -> Result<StateSnapshot, String>,
        start: impl FnOnce(u64) -> Result<StateSnapshot, String>,
    ) -> Result<StateSnapshot, String> {
        let snap = state(generation)?;
        // A service transport alone is not proof that the Windows service is
        // running with the permissions required by TUN / WinBridge.
        if !snap.privilege.service_running || !snap.privilege.tun_ready {
            return Err("Windows service is not ready".into());
        }
        if !resume
            || !should_startup_autoconnect(false, &snap, false)
            || shutdown.load(Ordering::Acquire)
        {
            return Ok(snap);
        }
        start(generation)
    }
}

fn snapshot_can_start_core(snap: &StateSnapshot) -> bool {
    snap.settings
        .outbound_mode
        .trim()
        .eq_ignore_ascii_case("DIRECT")
        || !snap.profiles.is_empty()
}

pub(crate) fn should_startup_autoconnect(
    isolated_run: bool,
    snap: &StateSnapshot,
    resume_blocked: bool,
) -> bool {
    !isolated_run
        && snap.settings.auto_connect
        && snap.status.state == CoreState::Stopped
        && snapshot_can_start_core(snap)
        && !resume_blocked
}

impl RuntimeController {
    pub fn start(
        app_handle: AppHandle<HacAppState>,
        bus: CommandBus,
        rx: Receiver<AppCommand>,
        services: PlatformServices,
        launch: LaunchOptions,
        live_stats: LiveStatsHandles,
    ) -> Arc<Self> {
        let paths = services.paths.clone();
        let tray = TrayController::start(
            app_handle.clone(),
            bus.clone(),
            launch.isolates_macos_proxy(services.platform),
        );

        let core = CoreClient::with_desktop_isolation(
            CoreClientConfig {
                data_dir: paths.data_dir.clone(),
                ruleset_dir: paths.ruleset_dir.clone(),
                core_binary_path: paths.core_binary_path.clone(),
                platform: services.platform,
                auto_reconnect: true,
            },
            launch.is_isolated_test_run(),
        );

        #[cfg(any(target_os = "windows", target_os = "linux"))]
        let sys_proxy = {
            let core_bin = paths.core_binary_path.clone();
            let data_dir = paths.data_dir.clone();
            let handle_cb = app_handle.clone();
            let tray_cb = Arc::clone(&tray);
            UserSessionSysProxy::new(
                Arc::new(move || core_bin.clone()),
                Some(data_dir),
                Some(Arc::new(move |check: SystemProxyCheck| {
                    tray_cb.update_sys_proxy_check(check);
                    handle_cb.update(move |st, _| {
                        st.sys_proxy_status = check;
                    });
                })),
            )
        };

        let autostart: Arc<dyn AutostartHost> = build_platform_autostart(&services);
        let applier: Option<Arc<dyn UpdateApplier>> = build_platform_applier();
        let sys_proxy_watcher: Arc<dyn SystemProxyWatcher> = build_platform_sys_proxy_watcher();

        let latest_snapshot: Arc<Mutex<Option<StateSnapshot>>> = Arc::new(Mutex::new(None));
        let snap_for_proxy = Arc::clone(&latest_snapshot);
        let get_proxy_port = Arc::new(move || -> Result<u16, String> {
            let guard = snap_for_proxy.lock().unwrap();
            if let Some(snap) = guard.as_ref()
                && snap.status.state == CoreState::Running
                && !snap
                    .settings
                    .outbound_mode
                    .trim()
                    .eq_ignore_ascii_case("DIRECT")
            {
                return Ok(if snap.settings.mixed_port > 0 {
                    snap.settings.mixed_port
                } else {
                    2080
                });
            }
            Ok(0)
        });

        let mut upd_cfg = DesktopUpdaterConfig::from_app_paths(
            crate::resolved_app_version(),
            &paths,
            launch.is_isolated_test_run(),
            get_proxy_port,
            applier,
        );
        if services.platform == PlatformKind::Linux {
            let install_kind = hacbox_linux_runtime::detect_linux_install_kind(
                std::env::var("APPIMAGE").ok().as_deref(),
                &paths.executable_path,
            );
            upd_cfg.preferred_update_asset_keys = hacbox_linux_runtime::preferred_linux_asset_keys(
                install_kind,
                services.target.arch(),
            );
        }
        let handle_upd = app_handle.clone();
        let tray_upd = Arc::clone(&tray);
        let last_upd_rev = Arc::new(std::sync::atomic::AtomicU64::new(0));
        upd_cfg.on_state_change = Some(Arc::new(move |upd_state| {
            let rev = upd_state.revision;
            if rev > 0 {
                let mut cur = last_upd_rev.load(std::sync::atomic::Ordering::Acquire);
                loop {
                    if rev < cur {
                        return;
                    }
                    match last_upd_rev.compare_exchange_weak(
                        cur,
                        rev,
                        std::sync::atomic::Ordering::AcqRel,
                        std::sync::atomic::Ordering::Acquire,
                    ) {
                        Ok(_) => break,
                        Err(actual) => cur = actual,
                    }
                }
            }
            tray_upd.update_from_updater(&upd_state);
            handle_upd.update(move |st, _| {
                if upd_state.revision == 0 || upd_state.revision >= st.update_state.revision {
                    st.update_state = upd_state;
                }
            });
        }));
        let bus_quit = bus.clone();
        upd_cfg.on_quit_for_update = Some(Arc::new(move || {
            let _ = bus_quit.send(AppCommand::QuitApp);
        }));
        let updater = DesktopUpdater::new(upd_cfg);

        #[cfg(target_os = "windows")]
        let session_watcher = Arc::new(Win32SessionEndWatcher::new());

        let isolated_run = launch.is_isolated_test_run();
        let started_hidden = launch.start_minimized && !launch.force_show;

        let mut lw_ctrl = LightweightController::new();
        if started_hidden {
            let _ = lw_ctrl.set_hidden(true, 0);
        }

        let toast_timer = ToastDismissScheduler::start(app_handle.clone());

        let controller = Arc::new(Self {
            app_handle: app_handle.clone(),
            bus: bus.clone(),
            core: Arc::clone(&core),
            updater: Arc::clone(&updater),
            tray: Arc::clone(&tray),
            autostart,
            paths,
            #[cfg(any(target_os = "windows", target_os = "linux"))]
            sys_proxy: Arc::clone(&sys_proxy),
            #[cfg(target_os = "linux")]
            service_session_proxy: AtomicBool::new(false),
            connections_visible: AtomicBool::new(false),
            connections_pending: AtomicBool::new(false),
            #[cfg(target_os = "windows")]
            session_watcher: Arc::clone(&session_watcher),
            sys_proxy_watcher: Arc::clone(&sys_proxy_watcher),
            sys_proxy_check_inflight: AtomicBool::new(false),
            sys_proxy_check_pending: AtomicBool::new(false),
            lightweight: Arc::new(Mutex::new(lw_ctrl)),
            started_at: Instant::now(),
            isolated_run,
            publication: SnapshotPublication::default(),
            latest_snapshot,
            shutdown_started: AtomicBool::new(false),
            test_batcher: {
                let handle = app_handle.clone();
                TestBatcher::start(move |latencies| {
                    handle.update(move |st, _| {
                        st.apply_policy_latencies(&latencies);
                        st.testing_profile_ids
                            .retain(|id| !latencies.contains_key(id));
                        for profile in &mut st.profiles {
                            if let Some(ms) = latencies.get(&profile.id) {
                                profile.latency_ms = *ms;
                            }
                        }
                    });
                })
            },
            detached_for_core_mode: AtomicBool::new(false),
            startup_autoconnect_done: AtomicBool::new(false),
            autostart_sync: Mutex::default(),
            service_recovery: Mutex::default(),
            #[cfg(target_os = "macos")]
            mac_network_busy: AtomicBool::new(false),
            last_applied_color_scheme: Mutex::new(None),
            suppress_stopped_status_events: Arc::new(AtomicUsize::new(0)),
            apps_seq: AtomicU64::new(0),
            procs_seq: AtomicU64::new(0),
            bundles_seq: AtomicU64::new(0),
            syncing_tools: Arc::new(Mutex::new(std::collections::HashSet::new())),
            updating_rulesets: Arc::new(Mutex::new(std::collections::HashSet::new())),
            updating_all_rulesets: Arc::new(AtomicBool::new(false)),
            qr_camera_gen: AtomicU64::new(0),
            qr_camera_stop: Mutex::new(None),
            egress_core: Mutex::new(EgressProbeCore::new(!started_hidden, true)),
            egress_probe_seq: AtomicU64::new(0),
            toast_timer,
            live_stats,
            pending_stats: Mutex::new(PendingStatsBuffer::default()),
        });

        // Start dedicated Win32 WM_QUERYENDSESSION / WM_ENDSESSION watcher (non-destructive query,
        // synchronous proxy clear + core shutdown on confirmed session end).
        #[cfg(target_os = "windows")]
        {
            let ctrl_end = Arc::clone(&controller);
            if let Err(err) = session_watcher.start(Arc::new(move || {
                ctrl_end.shutdown_sync();
            })) {
                eprintln!("[hacbox-desktop] failed to start Win32 SessionEndWatcher: {err}");
            }
            // Run provisional startup stale proxy recovery asynchronously (feeding completion
            // back into SysProxyEngine so `active` never wedges) unless running isolated.
            if !isolated_run {
                sys_proxy.recover_stale_async();
            }
        }
        #[cfg(not(target_os = "windows"))]
        let _ = &launch;

        // Start event-driven read-only OS system proxy watcher across all supported
        // platforms (Win32 RegNotifyChangeKeyValue, Linux gsettings/kioslaverc inotify,
        // macOS SCDynamicStore). Always safe even in `--data-dir` preview mode because
        // checks are strictly read-only.
        {
            let ctrl_watch = Arc::clone(&controller);
            if let Err(err) = sys_proxy_watcher.start(Arc::new(move || {
                ctrl_watch.schedule_readonly_sys_proxy_check();
            })) {
                eprintln!("[hacbox-desktop] failed to start SystemProxyWatcher: {err}");
            }
        }

        // Wire core daemon push notifications -> UI state + Tray + Windows sysproxy.
        let ctrl_ev = Arc::clone(&controller);
        core.on_event(Arc::new(move |ev| {
            ctrl_ev.handle_core_event(ev);
        }));

        // Initial autostart + update state sync to UI.
        let autostart_val = controller.autostart.is_enabled().unwrap_or(false);
        let init_upd = controller.updater.get_state();
        app_handle.update(move |st, _| {
            st.autostart_enabled = autostart_val;
            st.update_state = init_upd;
        });

        // Spawn background command loop.
        let ctrl_worker = Arc::clone(&controller);
        thread::Builder::new()
            .name("hacbox-runtime-worker".into())
            .spawn(move || {
                ctrl_worker.initial_bootstrap();
                while let Ok(cmd) = rx.recv() {
                    if ctrl_worker.shutdown_started.load(Ordering::Acquire) {
                        break;
                    }
                    ctrl_worker.handle_command(cmd);
                }
            })
            .expect("failed to spawn hacbox-runtime-worker");

        // Spawn startup + 24h periodic silent update checker (skipped during isolated tests).
        if !launch.is_isolated_test_run() {
            let bus_upd = bus;
            thread::Builder::new()
                .name("hacbox-update-scheduler".into())
                .spawn(move || {
                    thread::sleep(Duration::from_millis(2_500));
                    let _ = bus_upd.send(AppCommand::CheckUpdates {
                        silent: true,
                        trigger: AutoCheckTrigger::Startup,
                    });
                    loop {
                        thread::sleep(Duration::from_secs(24 * 60 * 60));
                        let _ = bus_upd.send(AppCommand::CheckUpdates {
                            silent: true,
                            trigger: AutoCheckTrigger::Periodic,
                        });
                    }
                })
                .ok();
        }

        controller
    }

    fn initial_bootstrap(self: &Arc<Self>) {
        match self.core.connect() {
            Ok(mode) => {
                let stale_service_skipped = self.core.is_stale_service_skipped();
                let upgrade_blocked = self.core.upgrade_resume_blocked();
                self.app_handle.update(move |st, _| {
                    st.core_connected = true;
                    st.core_mode = mode;
                    st.core_error = None;
                    if upgrade_blocked {
                        st.push_toast(ToastTone::Warning, st.strings().macos_resume_blocked);
                    }
                });
                if let Ok(priv_status) = self.core.privilege_status() {
                    self.app_handle
                        .update(move |st, _| st.privilege = priv_status);
                }
                match self.core.get_state() {
                    Ok(snap) => {
                        let prompt_winbridge = snap.settings.win_bridge_enabled;
                        let should_auto_connect =
                            should_startup_autoconnect(
                                self.isolated_run,
                                &snap,
                                stale_service_skipped || upgrade_blocked,
                            ) && !self.startup_autoconnect_done.swap(true, Ordering::AcqRel);
                        if self.publish_if_current(snap, false) && should_auto_connect {
                            let _ = self.bus.send(AppCommand::Connect);
                        }
                        if !self.isolated_run
                            && stale_service_skipped
                            && PlatformKind::current() == PlatformKind::Windows
                        {
                            self.app_handle.update(move |st, _| {
                                st.queue_stale_service_prompt(prompt_winbridge);
                            });
                        }
                        if let Ok(logs) = self.core.logs_recent() {
                            self.live_stats.set_log_count(logs.len());
                        }
                    }
                    Err(err) => {
                        let msg = format!("state/get failed: {err}");
                        eprintln!("[hacbox-desktop] {msg}");
                        let prompt = stale_service_skipped
                            && !self.isolated_run
                            && PlatformKind::current() == PlatformKind::Windows;
                        self.app_handle.update(move |st, _| {
                            st.core_error = Some(msg);
                            if prompt {
                                st.queue_stale_service_prompt(st.settings.win_bridge_enabled);
                            }
                        });
                    }
                }
            }
            Err(err) => {
                let msg = err.to_string();
                self.app_handle.update(move |st, _| {
                    st.core_connected = false;
                    st.core_error = Some(msg);
                });
            }
        }
        #[cfg(target_os = "linux")]
        {
            let env = hacbox_linux_runtime::LinuxPrivilegeEnvironment::probe();
            self.app_handle.update(move |st, _| {
                st.tools.linux_priv_env = Some(env);
            });
        }
    }

    fn sync_autostart(self: &Arc<Self>) {
        if self.isolated_run || self.shutdown_started.load(Ordering::Acquire) {
            return;
        }
        let result = {
            let mut sync = self.autostart_sync.lock().unwrap();
            let silent = self
                .latest_snapshot
                .lock()
                .unwrap()
                .as_ref()
                .is_some_and(|s| s.settings.start_minimized);
            sync.sync(self.autostart.as_ref(), silent, Instant::now())
        };
        match result {
            Ok(Some(enabled)) => {
                self.app_handle
                    .update(move |st, _| st.autostart_enabled = enabled);
            }
            Ok(None) => {}
            Err((err, retry)) => {
                if retry == Some(Duration::from_secs(2)) {
                    self.toast_autostart_error(err);
                }
                if let Some(delay) = retry {
                    let controller = Arc::downgrade(self);
                    thread::spawn(move || {
                        thread::sleep(delay);
                        if let Some(ctrl) = controller.upgrade() {
                            ctrl.sync_autostart();
                        }
                    });
                }
            }
        }
    }

    fn publish_snapshot(self: &Arc<Self>, snap: StateSnapshot) {
        self.publish_if_current(snap, false);
    }

    fn publish_if_current(self: &Arc<Self>, snap: StateSnapshot, force_resync: bool) -> bool {
        self.publication
            .publish(extract_snapshot_meta(Some(&snap)), || {
                self.apply_current_snapshot(snap, force_resync);
            })
    }

    fn apply_current_snapshot(self: &Arc<Self>, snap: StateSnapshot, force_resync: bool) {
        let running = snap.status.state == CoreState::Running;
        let was_proxy_ready = {
            let guard = self.latest_snapshot.lock().unwrap();
            guard.as_ref().is_some_and(|prev| {
                prev.status.state == CoreState::Running
                    && !prev
                        .settings
                        .outbound_mode
                        .trim()
                        .eq_ignore_ascii_case("DIRECT")
            })
        };
        let now_proxy_ready = running
            && !snap
                .settings
                .outbound_mode
                .trim()
                .eq_ignore_ascii_case("DIRECT");

        *self.latest_snapshot.lock().unwrap() = Some(snap.clone());
        self.tray.update_from_core(&snap);

        // A detached user core also speaks the service protocol. Only systemd
        // delegates proxy writes to the Linux desktop session.
        #[cfg(target_os = "linux")]
        let was_delegated = self.service_session_proxy.swap(
            snap.status.running_as_service && self.core.mode() == CoreTransportMode::Service,
            Ordering::AcqRel,
        );
        #[cfg(target_os = "linux")]
        if was_delegated
            && !self.manages_session_sys_proxy()
            && Self::expected_sys_proxy_target(&snap).is_none()
        {
            self.sys_proxy.sync_from_snapshot(&snap);
        }
        #[cfg(any(target_os = "windows", target_os = "linux"))]
        if self.manages_session_sys_proxy() {
            if force_resync {
                self.sys_proxy.force_resync(&snap);
            } else {
                self.sys_proxy.sync_from_snapshot(&snap);
            }
        }
        #[cfg(not(any(target_os = "windows", target_os = "linux")))]
        let _ = force_resync;

        if cfg!(target_os = "linux") || self.uses_core_managed_sys_proxy() {
            if Self::expected_sys_proxy_target(&snap).is_some() {
                self.schedule_readonly_sys_proxy_check();
            } else if !snap.settings.system_proxy_enabled || snap.status.state == CoreState::Stopped
            {
                self.report_sys_proxy_check(SystemProxyCheck::Off);
            }
        }

        self.sync_autostart();

        let now_ms = self.started_at.elapsed().as_millis() as u64;
        let lw_action = self
            .lightweight
            .lock()
            .unwrap()
            .configure(&snap.settings, running, now_ms);
        if let Some(action) = lw_action {
            self.schedule_lightweight_action(action);
        }

        let egress_trigger = self.egress_core.lock().unwrap().on_snapshot(&snap);

        let theme_mode = snap.settings.theme_mode.clone();
        let snap_for_ui = snap;
        self.sync_color_scheme(&theme_mode);
        self.app_handle.update(move |st, _| {
            st.apply_snapshot(snap_for_ui);
        });

        if let Some(trig) = egress_trigger {
            self.schedule_egress_probe(trig.force, trig.delay_ms, trig.retry_step);
        }

        // Trigger proxy_connected silent update check once proxy transitions to available.
        if !self.isolated_run && !was_proxy_ready && now_proxy_ready {
            let bus = self.bus.clone();
            thread::spawn(move || {
                thread::sleep(Duration::from_secs(3));
                let _ = bus.send(AppCommand::CheckUpdates {
                    silent: true,
                    trigger: AutoCheckTrigger::ProxyConnected,
                });
            });
        }
    }

    fn request_connections(&self) {
        if self.connections_visible.load(Ordering::Acquire)
            && self.egress_core.lock().unwrap().app_foreground
            && self
                .latest_snapshot
                .lock()
                .unwrap()
                .as_ref()
                .is_some_and(|snap| snap.status.state == CoreState::Running)
            && !self.connections_pending.swap(true, Ordering::AcqRel)
        {
            let _ = self.bus.send(AppCommand::RefreshConnections);
        }
    }

    fn handle_core_event(self: &Arc<Self>, event: CoreEvent) {
        match event {
            CoreEvent::StateSync(snap) => {
                self.test_batcher.flush();
                self.publish_snapshot(*snap);
            }
            CoreEvent::CoreState(status) => {
                if status.state == CoreState::Stopped
                    && self.suppress_stopped_status_events.load(Ordering::Acquire) > 0
                {
                    return;
                }
                self.publication
                    .publish(extract_status_meta(Some(&status)), || {
                        #[cfg(target_os = "windows")]
                        if self.manages_session_sys_proxy() {
                            self.sys_proxy.observe_core_status(&status);
                        }
                        let (egress_trigger, core_managed_check) = {
                            let mut guard = self.latest_snapshot.lock().unwrap();
                            if let Some(ref mut cached) = *guard {
                                #[cfg(target_os = "linux")]
                                let transition = cached.status.state != status.state
                                    || cached.status.controller_epoch != status.controller_epoch
                                    || cached.status.system_proxy_waiting
                                        != status.system_proxy_waiting;
                                cached.status = status.clone();
                                // Commands from another client can emit only coreState.
                                #[cfg(target_os = "linux")]
                                if transition
                                    && self.manages_session_sys_proxy()
                                    && matches!(
                                        status.state,
                                        CoreState::Running | CoreState::Stopped
                                    )
                                {
                                    self.sys_proxy.sync_from_snapshot(cached);
                                    if Self::expected_sys_proxy_target(cached).is_some() {
                                        self.schedule_readonly_sys_proxy_check();
                                    }
                                }
                            }
                            let check_action = if self.uses_core_managed_sys_proxy() {
                                if let Some(ref cached) = *guard {
                                    if Self::expected_sys_proxy_target(cached).is_some() {
                                        Some(true)
                                    } else if !cached.settings.system_proxy_enabled
                                        || cached.status.state == CoreState::Stopped
                                    {
                                        Some(false)
                                    } else {
                                        None
                                    }
                                } else {
                                    None
                                }
                            } else {
                                None
                            };
                            (
                                self.egress_core.lock().unwrap().on_core_status(&status),
                                check_action,
                            )
                        };
                        self.app_handle.update(move |st, _| {
                            st.apply_status(status);
                        });
                        match core_managed_check {
                            Some(true) => self.schedule_readonly_sys_proxy_check(),
                            Some(false) => self.report_sys_proxy_check(SystemProxyCheck::Off),
                            None => {}
                        }
                        if let Some(trig) = egress_trigger {
                            self.schedule_egress_probe(trig.force, trig.delay_ms, trig.retry_step);
                        }
                    });
            }
            CoreEvent::RuntimeGroups(groups) => {
                let snap = {
                    let mut guard = self.latest_snapshot.lock().unwrap();
                    let Some(snap) = guard.as_mut() else { return };
                    if snap.status.state != CoreState::Running || !snap.settings.smart_mode.active {
                        return;
                    }
                    snap.runtime_groups = Some(groups.clone());
                    snap.clone()
                };
                self.tray.update_from_core(&snap);
                let trigger = self.egress_core.lock().unwrap().on_snapshot(&snap);
                if let Some(trig) = trigger {
                    self.schedule_egress_probe(trig.force, trig.delay_ms, trig.retry_step);
                }
                self.app_handle.update(move |st, _| {
                    if st.is_running() && st.smart_active() {
                        st.set_runtime_groups(groups);
                    }
                });
            }
            CoreEvent::Stats(stats) => {
                // Always update bound `LiveText` handles (Sidebar speed + Tools Hub active
                // connections) in place with zero view rebuilds. Only trigger `app_handle.update`
                // when the Dashboard is actively visible in the foreground; otherwise buffer ticks
                // until the user returns to Dashboard.
                self.live_stats.publish(&stats);
                self.request_connections();
                let needs_dashboard_ui = {
                    let guard = self.egress_core.lock().unwrap();
                    guard.app_foreground && guard.dashboard_visible
                };
                if needs_dashboard_ui {
                    let flushed = {
                        let mut pending = self.pending_stats.lock().unwrap();
                        pending.push(stats);
                        pending.drain()
                    };
                    if let Some((latest, ticks)) = flushed {
                        self.app_handle.update(move |st, _| {
                            st.apply_stats_batch(latest, ticks);
                        });
                    }
                } else {
                    self.pending_stats.lock().unwrap().push(stats);
                }
            }
            CoreEvent::Log(entry) | CoreEvent::StderrLog(entry) => {
                let live_stats = self.live_stats.clone();
                self.app_handle.update(move |st, _| {
                    // Always append to live buffer; when paused, UI reads `frozen_logs`
                    // so resuming immediately catches up with zero dropped lines.
                    st.logs.push(entry);
                    live_stats.set_log_count(st.logs.entries().len());
                });
            }
            CoreEvent::UrlTestResult(payload) => self.test_batcher.push(&payload),
            // The broadcast duplicates egress/inspect without any route identity.
            // Only the correlated RPC response can update the selected route.
            CoreEvent::EgressIp(_) => {}
            CoreEvent::TailscaleStatus(ts) => {
                self.app_handle.update(move |st, _| {
                    st.tailscale_status = *ts;
                    if st.page == NavPage::Settings && st.remote_mcp_expanded {
                        st.dispatch(AppCommand::RefreshRemoteMcp);
                    }
                });
            }
            CoreEvent::NetworkResumed(_) => {
                let this = Arc::clone(self);
                thread::spawn(move || {
                    if let Ok(snap) = this.core.get_state() {
                        this.publish_if_current(snap, true);
                    }
                    this.handle_host_network_changed();
                });
            }
            CoreEvent::CoreReconnected { mode } => {
                let this = Arc::clone(self);
                let upgrade_blocked = self.core.upgrade_resume_blocked();
                let stale_service_skipped = self.core.is_stale_service_skipped()
                    && self.service_recovery.lock().unwrap().resume.is_none();
                let isolated_run = self.isolated_run;
                self.publication.reconnect(|| {
                    self.app_handle.update(move |st, _| {
                        st.snapshot_guard.reset();
                        st.core_connected = true;
                        st.core_mode = mode;
                        st.core_error = None;
                        if upgrade_blocked {
                            st.push_toast(ToastTone::Warning, st.strings().macos_resume_blocked);
                        }
                        if mode == CoreTransportMode::Service {
                            st.pending_stale_service_prompt = None;
                        } else if !isolated_run
                            && stale_service_skipped
                            && PlatformKind::current() == PlatformKind::Windows
                        {
                            let for_winbridge = st.settings.win_bridge_enabled;
                            st.queue_stale_service_prompt(for_winbridge);
                        }
                        if st.page == NavPage::Settings {
                            if st.settings.agent_control.enabled {
                                st.dispatch(AppCommand::RefreshAgentStatus);
                            }
                            st.dispatch(AppCommand::RefreshRemoteMcp);
                        }
                    });
                });
                thread::spawn(move || match this.core.get_state() {
                    Ok(snap) => this.publish_snapshot(snap),
                    Err(err) => {
                        eprintln!("[hacbox-desktop] reconnect state/get failed: {err}");
                    }
                });
            }
            CoreEvent::CoreDisconnected { message } => {
                #[cfg(any(target_os = "windows", target_os = "linux"))]
                self.sys_proxy.cancel_pending();
                self.app_handle.update(move |st, _| {
                    st.core_connected = false;
                    st.agent_status = AgentStatusSummary::default();
                    st.remote_mcp = None;
                    st.core_error = Some(message);
                });
            }
            CoreEvent::AgentStatus(status) => {
                self.app_handle.update(move |st, _| {
                    st.agent_status = status;
                });
            }
            CoreEvent::AgentAction(action) => {
                self.app_handle.update(move |st, _| {
                    st.apply_agent_action(action);
                });
            }
            CoreEvent::Custom { .. } => {}
        }
    }

    fn schedule_lightweight_action(self: &Arc<Self>, action: LightweightAction) {
        if let LightweightAction::ScheduleTimer {
            generation,
            delay_ms,
            mode,
            next_backoff_ms,
        } = action
        {
            let this = Arc::clone(self);
            thread::spawn(move || {
                if delay_ms > 0 {
                    thread::sleep(Duration::from_millis(delay_ms));
                }
                let fired = this.lightweight.lock().unwrap().on_timer_fired(generation);
                if fired.is_none() {
                    return;
                }
                let res = this.try_enter_lightweight(mode);
                let now_ms = this.started_at.elapsed().as_millis() as u64;
                let follow = this.lightweight.lock().unwrap().on_enter_finished(
                    generation,
                    res,
                    now_ms,
                    next_backoff_ms,
                );
                if let Some(next_act) = follow {
                    this.schedule_lightweight_action(next_act);
                }
            });
        }
    }

    fn try_enter_lightweight(self: &Arc<Self>, mode: LightweightMode) -> LightweightResult {
        if self.updater.is_package_busy() {
            return LightweightResult::Busy;
        }
        match mode {
            LightweightMode::Tray => {
                // Closing window under `keep_running + release_gpu_when_closed` drops GPU (~9.5 MB RAM).
                self.app_handle.close();
                LightweightResult::Done
            }
            LightweightMode::Core => {
                let snap = self.latest_snapshot.lock().unwrap().clone();
                #[cfg(any(target_os = "windows", target_os = "linux"))]
                if self.manages_session_sys_proxy()
                    && let Some(ref s) = snap
                    && !self.sys_proxy.ready_for_background(s)
                {
                    return LightweightResult::Blocked;
                }
                #[cfg(not(any(target_os = "windows", target_os = "linux")))]
                let _ = snap;
                if !self.core.prepare_background() {
                    return LightweightResult::Blocked;
                }
                if !self.core.detach_background() {
                    self.core.cancel_background();
                    return LightweightResult::Blocked;
                }
                // Mark handoff BEFORE quitting so `shutdown_sync()` in `main()` does NOT
                // wipe the active WinINet system proxy or stop the detached core daemon!
                self.detached_for_core_mode.store(true, Ordering::Release);
                #[cfg(target_os = "windows")]
                self.session_watcher.stop();
                self.tray.destroy();
                self.app_handle.quit();
                LightweightResult::Done
            }
        }
    }

    fn toast(&self, tone: ToastTone, msg: impl Into<String>) {
        let text = msg.into();
        self.app_handle.update(move |st, _| {
            st.push_toast(tone, text);
        });
    }

    fn toast_autostart_error(&self, err: hacbox_platform::PlatformError) {
        if matches!(err, hacbox_platform::PlatformError::LoginItemConflict) {
            self.app_handle.update(|st, _| {
                st.push_toast(ToastTone::Error, st.strings().autostart_login_item_conflict);
            });
        } else {
            self.toast(ToastTone::Error, err.to_string());
        }
    }

    fn authorize_bridge(self: &Arc<Self>, enable_after: bool) -> Result<(), String> {
        self.core
            .install_linux_service()
            .map_err(|err| err.to_string())?;
        self.core.reconnect().map_err(|err| err.to_string())?;
        let snap = self.core.get_state().map_err(|err| err.to_string())?;
        let ready = snap.privilege.win_bridge_available;
        let mut settings = snap.settings.clone();
        self.publish_snapshot(snap);
        if !ready {
            self.app_handle.update(|st, _| {
                st.push_toast(ToastTone::Error, st.strings().win_bridge_missing_tag);
            });
        } else if enable_after && !settings.tun_enabled && !settings.win_bridge_enabled {
            settings.win_bridge_enabled = true;
            let snap = self
                .core
                .settings_update(&settings, Some(&["winBridgeEnabled"]), None, true)
                .map_err(|err| err.to_string())?;
            self.publish_snapshot(snap);
        }
        Ok(())
    }

    fn begin_service_install(self: &Arc<Self>, retry: bool) {
        let stale = self.core.is_stale_service_skipped()
            && !self.isolated_run
            && PlatformKind::current() == PlatformKind::Windows;
        let initial = stale.then(|| {
            self.latest_snapshot
                .lock()
                .unwrap()
                .as_ref()
                // If bootstrap state/get failed, defer the decision to the
                // authenticated service's settings instead of losing it.
                .is_none_or(|snap| should_startup_autoconnect(false, snap, false))
        });
        let (recover, reconnect_only) = {
            let mut state = self.service_recovery.lock().unwrap();
            let pending = state.resume.is_some();
            if retry && !pending || !state.begin(initial) {
                return;
            }
            (state.resume.is_some(), pending)
        };
        let this = Arc::clone(self);
        thread::spawn(move || {
            if !reconnect_only {
                let install = if PlatformKind::current() == PlatformKind::Linux {
                    this.core.install_linux_service().map(|_| None)
                } else {
                    this.core.privilege_install().map(Some)
                };
                match install {
                    Ok(Some(status)) => this.app_handle.update(move |st, _| st.privilege = status),
                    Ok(None) => {}
                    Err(err) => {
                        this.service_recovery.lock().unwrap().finish(true);
                        this.toast(ToastTone::Error, err.to_string());
                        return;
                    }
                };
            }
            let result = this.core.reconnect();
            if let Err(err) = &result {
                let message = err.to_string();
                this.app_handle.update(move |st, _| {
                    st.core_connected = false;
                    st.core_error = Some(message);
                });
            }
            if recover {
                let ready = result.map_err(|e| e.to_string()).and_then(|_| {
                    this.core
                        .ready_service_generation()
                        .ok_or_else(|| "Service endpoint unavailable".to_string())
                });
                this.bus.send(AppCommand::ServiceRecoveryReady(ready));
                return;
            }
            this.service_recovery.lock().unwrap().finish(true);
            match result {
                Ok(_) => match this.core.get_state() {
                    Ok(snap) => this.publish_snapshot(snap),
                    Err(e) => this.toast(ToastTone::Error, e.to_string()),
                },
                Err(e) => this.toast(ToastTone::Error, e.to_string()),
            }
        });
    }

    fn finish_service_recovery(self: &Arc<Self>, ready: Result<u64, String>) {
        let pending = self.service_recovery.lock().unwrap().resume;
        let Some(resume) = pending else {
            self.service_recovery.lock().unwrap().finish(true);
            return;
        };
        // Run on the command worker so earlier user disconnects take precedence.
        // State and start both require this exact authenticated service writer.
        let result = ready.and_then(|generation| {
            ServiceRecovery::restore(
                generation,
                resume && !self.isolated_run,
                &self.shutdown_started,
                |id| self.core.service_state(id).map_err(|e| e.to_string()),
                |id| self.core.start_on_service(id).map_err(|e| e.to_string()),
            )
        });
        self.service_recovery.lock().unwrap().finish(result.is_ok());
        match result {
            Ok(snap) => {
                self.startup_autoconnect_done.store(true, Ordering::Release);
                self.publish_snapshot(snap);
                self.app_handle.update(|st, _| {
                    st.pending_stale_service_prompt = None;
                    st.clear_service_retry();
                });
            }
            Err(err) => {
                eprintln!("[hacbox-desktop] service recovery failed: {err}");
                self.app_handle.update(|st, _| st.queue_service_retry());
            }
        }
    }

    fn undo_optimistic_state(self: &Arc<Self>) {
        let snapshot = self.latest_snapshot.lock().unwrap().clone();
        if let Some(snap) = &snapshot {
            self.sync_color_scheme(&snap.settings.theme_mode);
        }
        self.app_handle.update(move |st, _| {
            if let Some(snapshot) = snapshot {
                st.status = snapshot.status;
                st.restore_settings(snapshot.settings);
            } else {
                st.status.state = CoreState::Stopped;
            }
        });
        let _ = self.bus.send(AppCommand::RefreshState);
    }

    fn handle_command(self: &Arc<Self>, cmd: AppCommand) {
        if matches!(cmd, AppCommand::UninstallService)
            && !self.service_recovery.lock().unwrap().begin(None)
        {
            return;
        }
        if matches!(
            cmd,
            AppCommand::Connect
                | AppCommand::Disconnect
                | AppCommand::ToggleConnect
                | AppCommand::CancelServiceRecovery
                | AppCommand::UninstallService
        ) {
            self.service_recovery.lock().unwrap().cancel();
            self.app_handle.update(|st, _| st.clear_service_retry());
        }
        match cmd {
            AppCommand::CancelServiceRecovery => {}
            AppCommand::ServiceRecoveryReady(result) => self.finish_service_recovery(result),
            AppCommand::RetryServiceRecovery => self.begin_service_install(true),
            AppCommand::ReconnectCore if self.service_recovery.lock().unwrap().resume.is_some() => {
                self.begin_service_install(true);
            }
            AppCommand::ReconnectCore => {
                if let Err(err) = self.core.reconnect() {
                    self.toast(ToastTone::Error, err.to_string());
                } else {
                    match self.core.get_state() {
                        Ok(snap) => self.publish_snapshot(snap),
                        Err(e) => {
                            eprintln!("[hacbox-desktop] reconnect state/get failed: {e}");
                            self.toast(ToastTone::Error, e.to_string());
                        }
                    }
                }
            }
            AppCommand::RefreshState => match self.core.get_state() {
                Ok(snap) => self.publish_snapshot(snap),
                Err(e) => {
                    eprintln!("[hacbox-desktop] refresh state/get failed: {e}");
                    self.toast(ToastTone::Error, e.to_string());
                }
            },
            AppCommand::Connect => match self.core.core_start() {
                Ok(snap) => self.publish_snapshot(snap),
                Err(e) => {
                    self.undo_optimistic_state();
                    self.toast(ToastTone::Error, e.to_string());
                }
            },
            AppCommand::Disconnect => match self.core.core_stop() {
                Ok(snap) => self.publish_snapshot(snap),
                Err(e) => {
                    self.undo_optimistic_state();
                    self.toast(ToastTone::Error, e.to_string());
                }
            },
            AppCommand::ToggleConnect => {
                let is_running = self
                    .latest_snapshot
                    .lock()
                    .unwrap()
                    .as_ref()
                    .is_some_and(|s| s.status.state == CoreState::Running);
                let res = if is_running {
                    self.core.core_stop()
                } else {
                    self.core.core_start()
                };
                match res {
                    Ok(snap) => self.publish_snapshot(snap),
                    Err(e) => {
                        self.undo_optimistic_state();
                        self.toast(ToastTone::Error, e.to_string());
                    }
                }
            }
            AppCommand::ReloadCore => match self.core.core_reload() {
                Ok(snap) => self.publish_snapshot(snap),
                Err(e) => self.toast(ToastTone::Error, e.to_string()),
            },
            AppCommand::ResetNetwork => {
                if let Err(e) = self.core.core_reset_network() {
                    self.toast(ToastTone::Error, e.to_string());
                }
            }
            AppCommand::PowerEvent { event, source } => {
                let is_resume = event == "resume" || event == "unlock";
                let _ = self.core.core_power_event(&event, &source);
                if is_resume {
                    if let Ok(snap) = self.core.get_state() {
                        self.publish_if_current(snap, true);
                    }
                    self.handle_host_network_changed();
                    let bus = self.bus.clone();
                    thread::spawn(move || {
                        thread::sleep(Duration::from_secs(3));
                        let _ = bus.send(AppCommand::CheckUpdates {
                            silent: true,
                            trigger: AutoCheckTrigger::Resume,
                        });
                    });
                }
            }
            AppCommand::CheckConfig { config_json } => {
                match self.core.core_check_config(&config_json) {
                    Ok(_) => self.toast(ToastTone::Success, "Configuration valid"),
                    Err(e) => self.toast(ToastTone::Error, e.to_string()),
                }
            }
            AppCommand::PreviewConfig { override_json } => {
                match self.core.core_preview_config(override_json.as_deref()) {
                    Ok(resp) => {
                        let pretty = if resp.config_json.trim().is_empty() {
                            String::new()
                        } else if let Ok(parsed) = serde_json::from_str::<Value>(&resp.config_json)
                        {
                            serde_json::to_string_pretty(&parsed)
                                .unwrap_or_else(|_| resp.config_json.clone())
                        } else {
                            resp.config_json.clone()
                        };
                        let valid = resp.valid;
                        let warnings = resp.warnings;
                        let err_opt = (!resp.error.trim().is_empty()).then(|| resp.error.clone());
                        self.app_handle.update(move |st, _| match st.modal {
                            crate::app_state::ActiveModal::OverridesEditor(ref mut d) => {
                                d.preview_output = (!pretty.is_empty()).then_some(pretty);
                                d.preview_valid = valid;
                                d.preview_warnings = warnings;
                                d.check_error = err_opt;
                                d.preview_open = true;
                            }
                            crate::app_state::ActiveModal::ConfigPreview(ref mut d) => {
                                d.json = pretty;
                                d.valid = valid;
                                d.warnings = warnings;
                                d.error = err_opt;
                                d.loading = false;
                            }
                            _ => {}
                        });
                    }
                    Err(e) => {
                        let err = e.to_string();
                        self.app_handle.update(move |st, _| match st.modal {
                            crate::app_state::ActiveModal::OverridesEditor(ref mut d) => {
                                d.check_error = Some(err);
                                d.preview_valid = false;
                                d.preview_open = true;
                            }
                            crate::app_state::ActiveModal::ConfigPreview(ref mut d) => {
                                d.error = Some(err);
                                d.valid = false;
                                d.loading = false;
                            }
                            _ => {}
                        });
                    }
                }
            }

            // Nodes & Groups
            AppCommand::SelectSmart(group_id) => match self.core.smart_select(group_id) {
                Ok(snap) => self.publish_snapshot(snap),
                Err(e) => self.toast(ToastTone::Error, e.to_string()),
            },
            AppCommand::SmartAction { reset } => match self.core.smart_action(reset) {
                Ok(snap) => self.publish_snapshot(snap),
                Err(e) => self.toast(ToastTone::Error, e.to_string()),
            },
            AppCommand::SelectNode(id) => match self.core.profile_select(id) {
                Ok(snap) => self.publish_snapshot(snap),
                Err(e) => self.toast(ToastTone::Error, e.to_string()),
            },
            AppCommand::ActivateGroup(id) => match self.core.group_activate(id) {
                Ok(snap) => self.publish_snapshot(snap),
                Err(e) => self.toast(ToastTone::Error, e.to_string()),
            },
            AppCommand::SaveNode(profile) => match self.core.profile_save(&profile) {
                Ok(val) => self.maybe_publish_nested_state(&val),
                Err(e) => self.toast(ToastTone::Error, e.to_string()),
            },
            AppCommand::DeleteNode(id) => match self.core.profile_delete(id) {
                Ok(snap) => self.publish_snapshot(snap),
                Err(e) => self.toast(ToastTone::Error, e.to_string()),
            },
            AppCommand::ClearLatencies(gid) => match self.core.profiles_clear_latencies(gid) {
                Ok(snap) => {
                    self.publication
                        .publish_latency_clear(snap, gid, &self.test_batcher, |snap| {
                            self.apply_current_snapshot(snap, false);
                        });
                }
                Err(e) => self.toast(ToastTone::Error, e.to_string()),
            },
            AppCommand::ResetProfileTraffic => match self.core.profiles_reset_traffic() {
                Ok(snap) => self.publish_snapshot(snap),
                Err(e) => self.toast(ToastTone::Error, e.to_string()),
            },
            AppCommand::DeleteTimedOut(gid) => match self.core.profiles_delete_timed_out(gid) {
                Ok(val) => self.maybe_publish_nested_state(&val),
                Err(e) => self.toast(ToastTone::Error, e.to_string()),
            },
            AppCommand::DeduplicateNodes(gid) => match self.core.profiles_deduplicate(gid) {
                Ok(val) => self.maybe_publish_nested_state(&val),
                Err(e) => self.toast(ToastTone::Error, e.to_string()),
            },
            AppCommand::ImportGroupFile {
                path,
                target_group_id,
                import_mode,
            } => {
                let result = crate::group_files::read_text(&path).and_then(|text| {
                    let file_name = path
                        .file_name()
                        .and_then(|n| n.to_str())
                        .unwrap_or_default();
                    let mut response = self
                        .core
                        .group_import_file(file_name, &text, target_group_id, import_mode)
                        .map_err(|e| FileError::rpc(e, false))?;
                    let counts = file_counts(&response, "count")?;
                    if let Some(state) = response.get_mut("state")
                        && let Ok(snapshot) = serde_json::from_value::<StateSnapshot>(state.take())
                    {
                        self.publish_snapshot(snapshot);
                    } else if let Ok(snapshot) = self.core.get_state() {
                        self.publish_snapshot(snapshot);
                    }
                    Ok(counts)
                });
                self.file_feedback(false, result);
            }
            AppCommand::ExportGroupFile {
                group_id,
                format,
                path,
                include_policies,
            } => {
                let result = self
                    .core
                    .group_export_file(group_id, format, include_policies)
                    .map_err(|e| FileError::rpc(e, true))
                    .and_then(|response| {
                        let counts = file_counts(&response, "exported")?;
                        if counts.0 > 0 {
                            let text = response
                                .get("content")
                                .and_then(Value::as_str)
                                .filter(|text| !text.is_empty())
                                .ok_or(FileError::Export)?;
                            crate::group_files::save_text(&path, text)?;
                        }
                        Ok(counts)
                    });
                self.file_feedback(true, result);
            }
            AppCommand::BatchExportNodes(gid) => match self.core.profiles_export_links(gid) {
                Ok(val) => {
                    if let Some(links) = val.get("links").and_then(Value::as_str)
                        && !links.is_empty()
                    {
                        let text = links.to_string();
                        self.app_handle.update(move |st, tx| {
                            tx.copy(text);
                            st.push_toast(ToastTone::Success, st.strings().copied);
                        });
                    } else {
                        self.app_handle.update(|st, _| {
                            st.push_toast(ToastTone::Warning, st.strings().export_no_nodes);
                        });
                    }
                }
                Err(e) => self.toast(ToastTone::Error, e.to_string()),
            },
            AppCommand::ExportSingleNode(pid) => match self.core.profile_export_link(pid) {
                Ok(val) => {
                    if let Some(link) = val
                        .get("link")
                        .and_then(Value::as_str)
                        .or_else(|| val.as_str())
                        && !link.is_empty()
                    {
                        let text = link.to_string();
                        self.app_handle.update(move |st, tx| {
                            tx.copy(text);
                            st.push_toast(ToastTone::Success, st.strings().copied);
                        });
                    }
                }
                Err(e) => self.toast(ToastTone::Error, e.to_string()),
            },
            AppCommand::ImportLinks {
                text,
                group_id,
                group_name,
            } => match self.core.import_text(&text, group_id, &group_name) {
                Ok(val) => {
                    self.maybe_publish_nested_state(&val);
                    if let Ok(snap) = self.core.get_state() {
                        self.publish_snapshot(snap);
                    }
                    self.app_handle.update(|st, _| {
                        if matches!(st.modal, crate::app_state::ActiveModal::QrImport(_)) {
                            st.close_modal();
                        }
                    });
                }
                Err(e) => {
                    let msg = e.to_string();
                    self.app_handle.update(move |st, _| {
                        if let crate::app_state::ActiveModal::QrImport(ref mut d) = st.modal {
                            d.stage = None;
                            d.error = Some(msg);
                        } else {
                            st.push_toast(ToastTone::Error, msg);
                        }
                    });
                }
            },
            AppCommand::ImportQrImageBytes {
                png_bytes,
                group_id,
            } => match decode_qr_first_from_bytes(&png_bytes) {
                Ok(decoded) => match self.core.import_text(&decoded, group_id, "") {
                    Ok(val) => {
                        self.maybe_publish_nested_state(&val);
                        if let Ok(snap) = self.core.get_state() {
                            self.publish_snapshot(snap);
                        }
                        self.app_handle.update(|st, _| {
                            if matches!(st.modal, crate::app_state::ActiveModal::QrImport(_)) {
                                st.close_modal();
                            }
                        });
                    }
                    Err(e) => {
                        let msg = e.to_string();
                        self.app_handle.update(move |st, _| {
                            if let crate::app_state::ActiveModal::QrImport(ref mut d) = st.modal {
                                d.stage = None;
                                d.error = Some(msg);
                            } else {
                                st.push_toast(ToastTone::Error, msg);
                            }
                        });
                    }
                },
                Err(_e) => {
                    self.app_handle.update(move |st, _| {
                        let msg = match st.strings().locale {
                            ResolvedLocale::ZhCn => "未识别到二维码",
                            ResolvedLocale::ZhTw => "未辨識到 QR 碼",
                            ResolvedLocale::En => "No QR code found in image",
                        }
                        .to_string();
                        if let crate::app_state::ActiveModal::QrImport(ref mut d) = st.modal {
                            d.stage = None;
                            d.error = Some(msg);
                        } else {
                            st.push_toast(ToastTone::Warning, msg);
                        }
                    });
                }
            },
            AppCommand::ImportQrImageFile { path, group_id } => match std::fs::read(&path) {
                Ok(bytes) => {
                    let _ = self.bus.send(AppCommand::ImportQrImageBytes {
                        png_bytes: bytes,
                        group_id,
                    });
                }
                Err(e) => {
                    let detail = e.to_string();
                    self.app_handle.update(move |st, _| {
                        let msg = match st.strings().locale {
                            ResolvedLocale::ZhCn => format!("读取图片失败：{detail}"),
                            ResolvedLocale::ZhTw => format!("讀取圖片失敗：{detail}"),
                            ResolvedLocale::En => format!("Failed to read image: {detail}"),
                        };
                        if let crate::app_state::ActiveModal::QrImport(ref mut d) = st.modal {
                            d.stage = None;
                            d.error = Some(msg);
                        } else {
                            st.push_toast(ToastTone::Error, msg);
                        }
                    });
                }
            },
            AppCommand::StartQrCameraScan { group_id } => {
                self.start_qr_camera_scan(group_id);
            }
            AppCommand::StopQrCameraScan => {
                self.stop_qr_camera_scan();
            }
            AppCommand::AddSubscription {
                url,
                name,
                import_mode,
                user_agent,
                auto_update,
                interval_hr,
            } => match self.core.subscription_add(
                &url,
                &name,
                &import_mode,
                &user_agent,
                Some(auto_update),
                interval_hr,
            ) {
                Ok(val) => {
                    self.maybe_publish_nested_state(&val);
                    if let Ok(snap) = self.core.get_state() {
                        self.publish_snapshot(snap);
                    }
                }
                Err(e) => self.toast(ToastTone::Error, e.to_string()),
            },
            AppCommand::ImportRawSubscription {
                name,
                content,
                import_mode,
            } => match self
                .core
                .subscription_import_raw(&name, &content, &import_mode)
            {
                Ok(val) => {
                    self.maybe_publish_nested_state(&val);
                    if let Ok(snap) = self.core.get_state() {
                        self.publish_snapshot(snap);
                    }
                }
                Err(e) => self.toast(ToastTone::Error, e.to_string()),
            },
            AppCommand::UpdateSubscription(gid) => {
                let this = Arc::clone(self);
                self.app_handle.update(move |st, _| {
                    st.refreshing_group_ids.insert(gid);
                });
                thread::spawn(move || {
                    let res = this.core.subscription_refresh(gid);
                    match res {
                        Ok(val) => {
                            this.maybe_publish_nested_state(&val);
                            if let Ok(snap) = this.core.get_state() {
                                this.publish_snapshot(snap);
                            }
                            this.app_handle.update(move |st, _| {
                                st.refreshing_group_ids.remove(&gid);
                                let msg = match st.strings().locale {
                                    ResolvedLocale::ZhCn => "订阅已更新",
                                    ResolvedLocale::ZhTw => "訂閱已更新",
                                    ResolvedLocale::En => "Subscription updated",
                                };
                                st.push_toast(ToastTone::Success, msg);
                            });
                        }
                        Err(e) => {
                            let err_msg = e.to_string();
                            this.app_handle.update(move |st, _| {
                                st.refreshing_group_ids.remove(&gid);
                                st.push_toast(ToastTone::Error, err_msg);
                            });
                        }
                    }
                });
            }
            AppCommand::UpdateAllSubscriptions => {
                let this = Arc::clone(self);
                self.app_handle.update(|st, _| {
                    st.refreshing_all_subscriptions = true;
                });
                thread::spawn(move || {
                    let res = this.core.subscription_refresh_all();
                    match res {
                        Ok(val) => {
                            this.maybe_publish_nested_state(&val);
                            if let Ok(snap) = this.core.get_state() {
                                this.publish_snapshot(snap);
                            }
                            let updated_groups = val
                                .get("updatedGroups")
                                .and_then(|v| v.as_u64())
                                .unwrap_or(0);
                            let failed_groups = val
                                .get("failedGroups")
                                .and_then(|v| v.as_u64())
                                .unwrap_or(0);
                            this.app_handle.update(move |st, _| {
                                st.refreshing_all_subscriptions = false;
                                if failed_groups > 0 && updated_groups > 0 {
                                    let msg = match st.strings().locale {
                                        ResolvedLocale::ZhCn => {
                                            format!("已更新 {updated_groups} 个订阅，{failed_groups} 个失败")
                                        }
                                        ResolvedLocale::ZhTw => {
                                            format!("已更新 {updated_groups} 個訂閱，{failed_groups} 個失敗")
                                        }
                                        ResolvedLocale::En => {
                                            format!("Updated {updated_groups} subscription(s), {failed_groups} failed")
                                        }
                                    };
                                    st.push_toast(ToastTone::Warning, msg);
                                } else if failed_groups > 0 {
                                    let msg = match st.strings().locale {
                                        ResolvedLocale::ZhCn => "全部订阅更新失败".to_string(),
                                        ResolvedLocale::ZhTw => "全部訂閱更新失敗".to_string(),
                                        ResolvedLocale::En => {
                                            "All subscription updates failed".to_string()
                                        }
                                    };
                                    st.push_toast(ToastTone::Error, msg);
                                } else {
                                    let msg = match st.strings().locale {
                                        ResolvedLocale::ZhCn => "全部订阅已更新",
                                        ResolvedLocale::ZhTw => "全部訂閱已更新",
                                        ResolvedLocale::En => "All subscriptions updated",
                                    };
                                    st.push_toast(ToastTone::Success, msg);
                                }
                            });
                        }
                        Err(e) => {
                            let err_msg = e.to_string();
                            this.app_handle.update(move |st, _| {
                                st.refreshing_all_subscriptions = false;
                                st.push_toast(ToastTone::Error, err_msg);
                            });
                        }
                    }
                });
            }
            AppCommand::SaveGroup(group) => match self.core.group_save(&group) {
                Ok(snap) => self.publish_snapshot(snap),
                Err(e) => {
                    self.undo_optimistic_state();
                    self.toast(ToastTone::Error, e.to_string());
                }
            },
            AppCommand::DeleteGroup(gid) => match self.core.group_delete(gid) {
                Ok(snap) => self.publish_snapshot(snap),
                Err(e) => self.toast(ToastTone::Error, e.to_string()),
            },

            // URL Tests (spawn off worker so UI stays responsive during long batch tests)
            AppCommand::TestNode(pid) => {
                self.spawn_url_test(vec![pid]);
            }
            AppCommand::TestNodes(pids) => {
                self.spawn_url_test(pids);
            }
            AppCommand::TestAllNodes(gid) => {
                let ids: Vec<i64> = self
                    .latest_snapshot
                    .lock()
                    .unwrap()
                    .as_ref()
                    .map(|s| {
                        s.profiles
                            .iter()
                            .filter(|p| gid <= 0 || p.group_id == gid)
                            .map(|p| p.id)
                            .collect()
                    })
                    .unwrap_or_default();
                if !ids.is_empty() {
                    self.spawn_url_test(ids);
                }
            }
            AppCommand::CancelUrlTests => {
                let _ = self.core.urltest_cancel();
                self.test_batcher.flush();
                self.app_handle.update(|st, _| {
                    st.testing_profile_ids.clear();
                    st.testing_groups.clear();
                });
            }

            // Policy Groups
            AppCommand::RefreshPolicyGroups => match self.core.policy_list() {
                Ok(resp) => {
                    let runtime_groups = if resp.runtime_groups.is_empty() {
                        self.core.policy_runtime_groups().unwrap_or_default()
                    } else {
                        resp.runtime_groups
                    };
                    let policy_groups = resp.policy_groups;
                    self.app_handle.update(move |st, _| {
                        st.policy_groups = policy_groups;
                        st.set_runtime_groups(runtime_groups);
                    });
                }
                Err(e) => self.toast(ToastTone::Error, e.to_string()),
            },
            AppCommand::SavePolicyGroup { group, rule_edits } => {
                match self.core.policy_save_with_rules(&group, &rule_edits) {
                    Ok(snap) => self.publish_snapshot(snap),
                    Err(e) => self.toast(ToastTone::Error, e.to_string()),
                }
            }
            AppCommand::DeletePolicyGroup(id) => match self.core.policy_delete(id) {
                Ok(snap) => self.publish_snapshot(snap),
                Err(e) => self.toast(ToastTone::Error, e.to_string()),
            },
            AppCommand::ReorderPolicyGroups(ids) => match self.core.policy_reorder(&ids) {
                Ok(snap) => self.publish_snapshot(snap),
                Err(e) => self.toast(ToastTone::Error, e.to_string()),
            },
            AppCommand::ApplyDefaultPolicyGroups { language } => {
                match self.core.policy_apply_template(&language) {
                    Ok(snap) => self.publish_snapshot(snap),
                    Err(e) => self.toast(ToastTone::Error, e.to_string()),
                }
            }
            AppCommand::SelectGroupMember {
                group_tag,
                target_tag,
                sub_group_id,
            } => match self
                .core
                .policy_select(&group_tag, &target_tag, sub_group_id)
            {
                Ok(snap) => {
                    let trig = self
                        .egress_core
                        .lock()
                        .unwrap()
                        .on_policy_select(&snap, &group_tag);
                    self.publish_snapshot(snap);
                    if let Some(t) = trig {
                        self.schedule_egress_probe(t.force, t.delay_ms, t.retry_step);
                    }
                }
                Err(e) => self.toast(ToastTone::Error, e.to_string()),
            },
            AppCommand::TestPolicyGroup {
                group_tag,
                timeout_ms,
                offline_ids,
            } => {
                let this = Arc::clone(self);
                let tag_ui = group_tag.clone();
                self.app_handle.update(move |st, _| {
                    st.testing_groups.insert(tag_ui);
                });
                thread::spawn(move || {
                    let res = match &offline_ids {
                        Some(ids) => this.core.urltest_batch(ids),
                        None => this.core.policy_test_group(&group_tag, timeout_ms),
                    };
                    this.test_batcher.flush();
                    let tag_done = group_tag.clone();
                    this.app_handle.update(move |st, _| {
                        st.testing_groups.remove(&tag_done);
                        if let Some(ids) = offline_ids {
                            for id in ids {
                                st.testing_profile_ids.remove(&id);
                            }
                        }
                    });
                    match res {
                        Ok(val) => this.maybe_publish_nested_state(&val),
                        Err(e) => this.toast(ToastTone::Error, e.to_string()),
                    }
                });
            }

            // Routing & RuleSets
            AppCommand::SaveRoutingRule(rule) => {
                let result = self.core.rule_save(&rule);
                let error = match result {
                    Ok(snap) => {
                        self.publish_snapshot(snap);
                        self.request_connections();
                        None
                    }
                    Err(e) => Some(e.to_string()),
                };
                self.app_handle.update(move |st, _| {
                    st.finish_rule_save(&rule, error.as_deref());
                });
            }
            AppCommand::SwapRoutingRules(rule_a, rule_b) => {
                match self.core.rule_swap_order(&rule_a, &rule_b) {
                    Ok(snap) => self.publish_snapshot(snap),
                    Err(e) => self.toast(ToastTone::Error, e.to_string()),
                }
            }
            AppCommand::DeleteRoutingRule(id) => match self.core.rule_delete(id) {
                Ok(snap) => self.publish_snapshot(snap),
                Err(e) => self.toast(ToastTone::Error, e.to_string()),
            },
            AppCommand::ToggleRoutingRule { rule_id, enabled } => {
                let found = self
                    .latest_snapshot
                    .lock()
                    .unwrap()
                    .as_ref()
                    .and_then(|s| s.rules.iter().find(|r| r.id == rule_id).cloned());
                if let Some(mut rule) = found {
                    rule.enabled = enabled;
                    match self.core.rule_save(&rule) {
                        Ok(snap) => self.publish_snapshot(snap),
                        Err(e) => self.toast(ToastTone::Error, e.to_string()),
                    }
                }
            }
            AppCommand::ResetDefaultRules { profile_id } => {
                match self.core.rule_reset_defaults(&profile_id) {
                    Ok(snap) => self.publish_snapshot(snap),
                    Err(e) => self.toast(ToastTone::Error, e.to_string()),
                }
            }
            AppCommand::SaveRoutingProfile {
                profile,
                seed_default_rules,
            } => match self.core.routing_profile_save(&profile, seed_default_rules) {
                Ok(snap) => self.publish_snapshot(snap),
                Err(e) => self.toast(ToastTone::Error, e.to_string()),
            },
            AppCommand::DuplicateRoutingProfile { source_id, name } => {
                match self.core.routing_profile_duplicate(&source_id, &name) {
                    Ok(snap) => self.publish_snapshot(snap),
                    Err(e) => self.toast(ToastTone::Error, e.to_string()),
                }
            }
            AppCommand::DeleteRoutingProfile(id) => match self.core.routing_profile_delete(&id) {
                Ok(snap) => self.publish_snapshot(snap),
                Err(e) => self.toast(ToastTone::Error, e.to_string()),
            },
            AppCommand::SelectRoutingProfile(id) => match self.core.routing_profile_select(&id) {
                Ok(snap) => self.publish_snapshot(snap),
                Err(e) => self.toast(ToastTone::Error, e.to_string()),
            },
            AppCommand::RefreshRuleSets => match self.core.ruleset_list() {
                Ok(list) => {
                    self.app_handle.update(move |st, _| {
                        st.rule_sets = list;
                    });
                }
                Err(e) => self.toast(ToastTone::Error, e.to_string()),
            },
            AppCommand::SaveRuleSet(entry) => {
                let tag = entry.tag.trim().to_ascii_lowercase();
                if tag.is_empty() {
                    return;
                }
                if self.updating_all_rulesets.load(Ordering::Acquire) {
                    let tag_clear = tag.clone();
                    self.app_handle.update(move |st, _| {
                        st.updating_ruleset_tags.remove(&tag_clear);
                    });
                    return;
                }
                let acquired = {
                    let mut active = self.updating_rulesets.lock().unwrap();
                    if self.updating_all_rulesets.load(Ordering::Acquire) {
                        false
                    } else {
                        active.insert(tag.clone())
                    }
                };
                if !acquired {
                    return;
                }
                let tag_ui = tag.clone();
                self.app_handle.update(move |st, _| {
                    st.updating_ruleset_tags.insert(tag_ui);
                });
                let this = Arc::clone(self);
                thread::spawn(move || {
                    let res = this.core.ruleset_save(&entry);
                    if let Ok(list) = this.core.ruleset_list() {
                        this.app_handle.update(move |st, _| {
                            st.rule_sets = list;
                        });
                    }
                    this.updating_rulesets.lock().unwrap().remove(&tag);
                    let tag_done = tag.clone();
                    this.app_handle.update(move |st, _| {
                        st.updating_ruleset_tags.remove(&tag_done);
                    });
                    match res {
                        Ok(_) => {
                            let lang = this
                                .latest_snapshot
                                .lock()
                                .unwrap()
                                .as_ref()
                                .map(|s| s.settings.language.clone())
                                .unwrap_or_default();
                            let msg = if lang.eq_ignore_ascii_case("EN") {
                                format!("Rule set '{tag}' downloaded")
                            } else if lang.eq_ignore_ascii_case("ZH_TW") {
                                format!("規則集 {tag} 已下載")
                            } else {
                                format!("规则集 {tag} 已下载")
                            };
                            this.toast(ToastTone::Success, msg);
                        }
                        Err(e) => this.toast(ToastTone::Error, e.to_string()),
                    }
                });
            }
            AppCommand::UpdateRuleSet(tag) => {
                if self.updating_all_rulesets.load(Ordering::Acquire) {
                    return;
                }
                let acquired = {
                    let mut active = self.updating_rulesets.lock().unwrap();
                    if self.updating_all_rulesets.load(Ordering::Acquire) {
                        false
                    } else {
                        active.insert(tag.clone())
                    }
                };
                if !acquired {
                    return;
                }
                let tag_ui = tag.clone();
                self.app_handle.update(move |st, _| {
                    st.updating_ruleset_tags.insert(tag_ui);
                });
                let this = Arc::clone(self);
                thread::spawn(move || {
                    let res = this.core.ruleset_update(&tag);
                    if let Ok(list) = this.core.ruleset_list() {
                        this.app_handle.update(move |st, _| {
                            st.rule_sets = list;
                        });
                    }
                    this.updating_rulesets.lock().unwrap().remove(&tag);
                    let tag_done = tag.clone();
                    this.app_handle.update(move |st, _| {
                        st.updating_ruleset_tags.remove(&tag_done);
                    });
                    match res {
                        Ok(_) => {
                            let is_en = this
                                .latest_snapshot
                                .lock()
                                .unwrap()
                                .as_ref()
                                .is_some_and(|s| s.settings.language.eq_ignore_ascii_case("EN"));
                            let msg = if is_en {
                                format!("Rule set '{tag}' updated")
                            } else {
                                format!("规则集 {tag} 已更新")
                            };
                            this.toast(ToastTone::Success, msg);
                        }
                        Err(e) => this.toast(ToastTone::Error, e.to_string()),
                    }
                });
            }
            AppCommand::DeleteRuleSet(tag) => match self.core.ruleset_delete(&tag) {
                Ok(_) => {
                    let _ = self.bus.send(AppCommand::RefreshRuleSets);
                    let lang = self
                        .latest_snapshot
                        .lock()
                        .unwrap()
                        .as_ref()
                        .map(|s| s.settings.language.clone())
                        .unwrap_or_default();
                    let msg = if lang.eq_ignore_ascii_case("EN") {
                        format!("Rule set '{tag}' deleted")
                    } else if lang.eq_ignore_ascii_case("ZH_TW") {
                        format!("規則集 {tag} 已刪除")
                    } else {
                        format!("规则集 {tag} 已删除")
                    };
                    self.toast(ToastTone::Success, msg);
                }
                Err(e) => self.toast(ToastTone::Error, e.to_string()),
            },
            AppCommand::UpdateAllRuleSets => {
                {
                    let active = self.updating_rulesets.lock().unwrap();
                    if !active.is_empty() {
                        return;
                    }
                    if self
                        .updating_all_rulesets
                        .compare_exchange(false, true, Ordering::AcqRel, Ordering::Acquire)
                        .is_err()
                    {
                        return;
                    }
                }
                self.app_handle.update(|st, _| {
                    st.updating_all_rulesets = true;
                });
                let this = Arc::clone(self);
                thread::spawn(move || {
                    let res = this.core.ruleset_update_all();
                    if let Ok(list) = this.core.ruleset_list() {
                        this.app_handle.update(move |st, _| {
                            st.rule_sets = list;
                        });
                    }
                    this.updating_all_rulesets.store(false, Ordering::Release);
                    this.app_handle.update(|st, _| {
                        st.updating_all_rulesets = false;
                    });
                    match res {
                        Ok(val) => {
                            let updated = val.get("updated").and_then(|v| v.as_u64()).unwrap_or(0);
                            let changed = val.get("changed").and_then(|v| v.as_u64());
                            let is_en = this
                                .latest_snapshot
                                .lock()
                                .unwrap()
                                .as_ref()
                                .is_some_and(|s| s.settings.language.eq_ignore_ascii_case("EN"));
                            let msg = match changed {
                                Some(0) if updated > 0 => {
                                    if is_en {
                                        format!("All {updated} rule sets are already up to date")
                                    } else {
                                        format!("全部 {updated} 个规则集已是最新")
                                    }
                                }
                                Some(c) if c > 0 => {
                                    if is_en {
                                        format!("Updated {c}/{updated} rule sets")
                                    } else {
                                        format!("已更新 {c} 个规则集（共检查 {updated} 个）")
                                    }
                                }
                                _ => {
                                    if is_en {
                                        format!("Updated {updated} rule sets")
                                    } else {
                                        format!("已更新 {updated} 个规则集")
                                    }
                                }
                            };
                            this.toast(ToastTone::Success, msg);
                        }
                        Err(e) => this.toast(ToastTone::Error, e.to_string()),
                    }
                });
            }

            // Apps, Bundles & Concurrent-Safe Local CLI Tool Sync
            AppCommand::RefreshInstalledApps { force } => {
                let seq = self.apps_seq.fetch_add(1, Ordering::AcqRel) + 1;
                self.app_handle.update(|st, _| st.apps_loading = true);
                let this = Arc::clone(self);
                thread::spawn(move || match this.core.apps_installed(Some(force)) {
                    Ok(apps) => {
                        this.app_handle.update(move |st, _| {
                            st.apply_installed_apps(seq, apps);
                        });
                    }
                    Err(e) => {
                        this.app_handle.update(|st, _| st.apps_loading = false);
                        this.toast(ToastTone::Error, e.to_string());
                    }
                });
            }
            AppCommand::RefreshRunningProcesses => {
                let seq = self.procs_seq.fetch_add(1, Ordering::AcqRel) + 1;
                let this = Arc::clone(self);
                thread::spawn(move || match this.core.apps_running() {
                    Ok(procs) => {
                        this.app_handle.update(move |st, _| {
                            st.apply_running_processes(seq, procs);
                        });
                    }
                    Err(e) => this.toast(ToastTone::Error, e.to_string()),
                });
            }
            AppCommand::RefreshAppBundles { force, scope } => {
                let seq = self.bundles_seq.fetch_add(1, Ordering::AcqRel) + 1;
                let this = Arc::clone(self);
                thread::spawn(move || match this.core.apps_bundles(force, &scope) {
                    Ok(bundles) => {
                        this.app_handle.update(move |st, _| {
                            st.apply_app_bundles(seq, bundles);
                        });
                    }
                    Err(e) => this.toast(ToastTone::Error, e.to_string()),
                });
            }
            AppCommand::SyncLocalTool { id, enable, scope } => {
                if self.isolated_run && PlatformKind::current() == PlatformKind::MacOS {
                    self.app_handle.update(move |st, _| {
                        st.finish_tool_sync(&id);
                        st.push_toast(ToastTone::Warning, st.strings().macos_isolated);
                    });
                    return;
                }
                let acquired = self.syncing_tools.lock().unwrap().insert(id.clone());
                if !acquired {
                    return;
                }
                let id_ui = id.clone();
                self.app_handle.update(move |st, _| {
                    st.begin_tool_sync(&id_ui);
                });
                let this = Arc::clone(self);
                thread::spawn(move || {
                    let res = this.core.apps_sync_local_tool(&id, enable, &scope);
                    this.syncing_tools.lock().unwrap().remove(&id);
                    let id_done = id.clone();
                    this.app_handle.update(move |st, _| {
                        st.finish_tool_sync(&id_done);
                    });
                    match res {
                        Ok(_) => {
                            let _ = this.bus.send(AppCommand::RefreshAppBundles {
                                force: false,
                                scope,
                            });
                        }
                        Err(e) => this.toast(ToastTone::Error, e.to_string()),
                    }
                });
            }
            AppCommand::SaveAppProxy {
                enabled,
                bypass_mode,
                entries,
                bundles,
            } => {
                let Some(mut settings) = self
                    .latest_snapshot
                    .lock()
                    .unwrap()
                    .as_ref()
                    .map(|s| s.settings.clone())
                else {
                    self.app_handle.update(|st, _| st.finish_app_edit());
                    return;
                };
                settings.per_app_enabled = enabled;
                settings.per_app_bypass_mode = bypass_mode;
                settings.per_app_entries = entries.clone();
                settings.tun_app_bundles = bundles.clone();
                let fields: &[&str] = if bypass_mode {
                    settings.per_app_bypass_entries = Some(entries);
                    settings.tun_bypass_bundles = Some(bundles);
                    &[
                        "perAppEnabled",
                        "perAppBypassMode",
                        "perAppBypassEntries",
                        "tunBypassBundles",
                        "perAppEntries",
                        "tunAppBundles",
                    ]
                } else {
                    settings.per_app_proxy_entries = Some(entries);
                    settings.tun_proxy_bundles = Some(bundles);
                    &[
                        "perAppEnabled",
                        "perAppBypassMode",
                        "perAppProxyEntries",
                        "tunProxyBundles",
                        "perAppEntries",
                        "tunAppBundles",
                    ]
                };
                match self
                    .core
                    .settings_update(&settings, Some(fields), None, true)
                {
                    Ok(snap) => {
                        self.app_handle.update(|st, _| st.finish_app_edit());
                        self.publish_snapshot(snap);
                    }
                    Err(e) => {
                        self.app_handle.update(|st, _| st.finish_app_edit());
                        self.undo_optimistic_state();
                        self.toast(ToastTone::Error, e.to_string());
                    }
                }
            }
            AppCommand::SaveWinBridge {
                enabled,
                entries,
                bundles,
            } => {
                let Some(mut settings) = self
                    .latest_snapshot
                    .lock()
                    .unwrap()
                    .as_ref()
                    .map(|s| s.settings.clone())
                else {
                    self.app_handle.update(|st, _| st.finish_app_edit());
                    return;
                };
                settings.win_bridge_enabled = enabled;
                settings.win_bridge_entries = entries;
                settings.win_bridge_bundles = bundles;
                match self.core.settings_update(
                    &settings,
                    Some(&["winBridgeEnabled", "winBridgeEntries", "winBridgeBundles"]),
                    None,
                    true,
                ) {
                    Ok(snap) => {
                        self.app_handle.update(|st, _| st.finish_app_edit());
                        self.publish_snapshot(snap);
                    }
                    Err(e) => {
                        self.app_handle.update(|st, _| st.finish_app_edit());
                        self.undo_optimistic_state();
                        self.toast(ToastTone::Error, e.to_string());
                    }
                }
            }

            // Traffic, Connections, Logs & Egress
            AppCommand::RefreshTrafficStats { range } => match self.core.traffic_stats(&range) {
                Ok(stats) => {
                    self.app_handle.update(move |st, _| {
                        st.traffic_range = range;
                        st.traffic_stats = stats;
                    });
                }
                Err(e) => self.toast(ToastTone::Error, e.to_string()),
            },
            AppCommand::ResetTrafficStats { include_profiles } => {
                match self.core.traffic_reset(include_profiles) {
                    Ok(_) => {
                        let _ = self.bus.send(AppCommand::RefreshTrafficStats {
                            range: "day".into(),
                        });
                    }
                    Err(e) => self.toast(ToastTone::Error, e.to_string()),
                }
            }
            AppCommand::ConnectionsVisibilityChanged(visible) => {
                self.connections_visible.store(visible, Ordering::Release);
                if visible {
                    self.request_connections();
                }
            }
            AppCommand::RefreshConnections => {
                if self.connections_visible.load(Ordering::Acquire)
                    && let Ok(conns) = self.core.connections_list()
                {
                    let now_ms = crate::app_state::current_unix_ms();
                    self.app_handle.update(move |st, _| {
                        if st.page == NavPage::Connections && st.status.state == CoreState::Running
                        {
                            st.apply_connections(conns, now_ms);
                        }
                    });
                }
                self.connections_pending.store(false, Ordering::Release);
            }
            AppCommand::CloseConnection(id) => {
                if let Err(e) = self.core.connections_close(&id) {
                    self.toast(ToastTone::Error, e.to_string());
                } else {
                    self.request_connections();
                }
            }
            AppCommand::CloseAllConnections => {
                if let Err(e) = self.core.connections_close_all() {
                    self.toast(ToastTone::Error, e.to_string());
                } else {
                    self.request_connections();
                }
            }
            AppCommand::SetLogStream(enabled) => {
                let _ = self.core.logs_set_stream(enabled);
            }
            AppCommand::RefreshRecentLogs => match self.core.logs_recent() {
                Ok(logs) => {
                    let count = logs.len();
                    self.live_stats.set_log_count(count);
                    self.app_handle.update(move |st, _| {
                        st.logs.replace_all(logs);
                    });
                }
                Err(e) => self.toast(ToastTone::Error, e.to_string()),
            },
            AppCommand::ClearLogs => {
                if let Err(e) = self.core.logs_clear() {
                    self.toast(ToastTone::Error, e.to_string());
                } else {
                    self.live_stats.set_log_count(0);
                    self.app_handle.update(|st, _| st.logs.clear());
                }
            }
            AppCommand::InspectEgress {
                force,
                delay_ms,
                retry_step,
            } => {
                self.schedule_egress_probe(force, delay_ms, retry_step);
            }
            AppCommand::DashboardVisibilityChanged(visible) => {
                let (trig, should_flush) = {
                    let mut guard = self.egress_core.lock().unwrap();
                    let t = guard.on_dashboard_visibility_changed(visible, Instant::now());
                    (t, visible && guard.app_foreground)
                };
                if should_flush {
                    self.flush_pending_stats_to_ui();
                }
                if let Some(t) = trig {
                    self.schedule_egress_probe(t.force, t.delay_ms, t.retry_step);
                }
            }
            AppCommand::SetEgressTargetGroup(tag) => {
                let tag_ui = tag.clone();
                self.app_handle.update(move |st, _| {
                    st.egress_target_group_tag = tag_ui;
                });
                let trig = self.egress_core.lock().unwrap().on_set_target_group(tag);
                self.schedule_egress_probe(trig.force, trig.delay_ms, trig.retry_step);
            }
            AppCommand::ScheduleToastDismiss { id, delay_ms } => {
                self.toast_timer.schedule(id, delay_ms);
            }

            // Tailscale
            AppCommand::RefreshTailscale => match self.core.tailscale_status() {
                Ok(ts) => {
                    self.app_handle.update(move |st, _| {
                        st.tailscale_status = ts;
                    });
                }
                Err(e) => self.toast(ToastTone::Error, e.to_string()),
            },
            AppCommand::TailscaleLogin { config } => {
                let Some(mut settings) = self
                    .latest_snapshot
                    .lock()
                    .unwrap()
                    .as_ref()
                    .map(|s| s.settings.clone())
                else {
                    return;
                };
                settings.tailscale = Some(config);
                match self
                    .core
                    .settings_update(&settings, Some(&["tailscale"]), None, true)
                {
                    Ok(snap) => self.publish_snapshot(snap),
                    Err(e) => self.toast(ToastTone::Error, e.to_string()),
                }
            }
            AppCommand::TailscaleLogout => match self.core.tailscale_logout() {
                Ok(snap) => self.publish_snapshot(snap),
                Err(e) => self.toast(ToastTone::Error, e.to_string()),
            },
            AppCommand::TailscaleSetExitNode {
                stable_id,
                exit_node,
            } => match self.core.tailscale_set_exit_node(&stable_id, &exit_node) {
                Ok(snap) => self.publish_snapshot(snap),
                Err(e) => self.toast(ToastTone::Error, e.to_string()),
            },
            AppCommand::TailscalePing {
                peer_ip,
                timeout_ms,
            } => {
                let this = Arc::clone(self);
                thread::spawn(
                    move || match this.core.tailscale_ping(&peer_ip, timeout_ms) {
                        Ok(res) => {
                            this.app_handle.update(move |st, _| {
                                st.tailscale_pings.insert(peer_ip, res);
                            });
                        }
                        Err(e) => this.toast(ToastTone::Error, e.to_string()),
                    },
                );
            }

            // Cloud Sync & Backup
            AppCommand::CloudSyncTest {
                url,
                username,
                password,
            } => self.run_cloud_sync(move |c| c.sync_test(&url, &username, &password).map(|_| ())),
            AppCommand::CloudSyncInspect => {
                self.app_handle.update(|st, _| st.cloud_sync_busy = true);
                let this = Arc::clone(self);
                thread::spawn(move || {
                    let res = this.core.sync_inspect();
                    this.app_handle.update(|st, _| st.cloud_sync_busy = false);
                    match res {
                        Ok(meta) => {
                            this.app_handle.update(move |st, _| {
                                st.cloud_remote_meta = Some(meta);
                                if st.tools.sync_pending_restore_prompt {
                                    st.tools.sync_pending_restore_prompt = false;
                                    st.open_cloud_sync_editor(
                                        crate::app_state::CloudSyncEditorKind::RestoreConfirm,
                                    );
                                }
                            });
                        }
                        Err(e) => {
                            this.app_handle.update(|st, _| {
                                st.tools.sync_pending_restore_prompt = false;
                            });
                            this.toast(ToastTone::Error, e.to_string());
                        }
                    }
                });
            }
            AppCommand::CloudSyncUpload { modules } => {
                let this = Arc::clone(self);
                self.app_handle.update(|st, _| st.cloud_sync_busy = true);
                thread::spawn(move || {
                    let mod_slice = if modules.is_empty() {
                        None
                    } else {
                        Some(modules.as_slice())
                    };
                    let res = this.core.sync_push(mod_slice);
                    match res {
                        Ok(val) => {
                            this.maybe_publish_nested_state(&val);
                            if let Ok(snap) = this.core.get_state() {
                                this.publish_snapshot(snap);
                            }
                            if let Ok(meta) = this.core.sync_inspect() {
                                this.app_handle.update(move |st, _| {
                                    st.cloud_remote_meta = Some(meta);
                                });
                            }
                            this.app_handle.update(|st, _| {
                                st.cloud_sync_busy = false;
                                st.push_toast(
                                    ToastTone::Success,
                                    st.strings().cloud_sync_status_ok,
                                );
                            });
                        }
                        Err(e) => {
                            this.app_handle.update(|st, _| st.cloud_sync_busy = false);
                            this.toast(ToastTone::Error, e.to_string());
                        }
                    }
                });
            }
            AppCommand::CloudSyncDownload { modules } => {
                let this = Arc::clone(self);
                self.app_handle.update(|st, _| st.cloud_sync_busy = true);
                thread::spawn(move || {
                    let mod_slice = if modules.is_empty() {
                        None
                    } else {
                        Some(modules.as_slice())
                    };
                    let res = this.core.sync_pull(mod_slice);
                    match res {
                        Ok(val) => {
                            this.maybe_publish_nested_state(&val);
                            if let Ok(snap) = this.core.get_state() {
                                this.publish_snapshot(snap);
                            }
                            if let Ok(meta) = this.core.sync_inspect() {
                                this.app_handle.update(move |st, _| {
                                    st.cloud_remote_meta = Some(meta);
                                });
                            }
                            let failed_rulesets: Vec<String> = val
                                .get("failedRuleSets")
                                .and_then(|v| v.as_array())
                                .map(|arr| {
                                    arr.iter()
                                        .filter_map(|v| v.as_str().map(str::to_string))
                                        .collect()
                                })
                                .unwrap_or_default();
                            this.app_handle.update(move |st, _| {
                                st.cloud_sync_busy = false;
                                if failed_rulesets.is_empty() {
                                    st.push_toast(
                                        ToastTone::Success,
                                        st.strings().cloud_sync_status_ok,
                                    );
                                } else {
                                    let msg = format!(
                                        "{}: {}",
                                        st.strings().cloud_sync_partial_rulesets_failed,
                                        failed_rulesets.join(", ")
                                    );
                                    st.push_toast(ToastTone::Warning, msg);
                                }
                            });
                        }
                        Err(e) => {
                            this.app_handle.update(|st, _| st.cloud_sync_busy = false);
                            this.toast(ToastTone::Error, e.to_string());
                        }
                    }
                });
            }
            AppCommand::ExportBackup => match self.core.backup_export() {
                Ok(raw_json) => {
                    self.app_handle.update(move |st, tx| {
                        tx.copy(raw_json);
                        st.push_toast(ToastTone::Success, st.strings().backup_copied);
                    });
                }
                Err(e) => self.toast(ToastTone::Error, e.to_string()),
            },
            AppCommand::ImportBackup { json } => match self.core.backup_import(&json) {
                Ok(snap) => {
                    self.publish_snapshot(snap);
                    self.app_handle.update(|st, _| {
                        if matches!(st.modal, ActiveModal::BackupImport) {
                            st.close_modal();
                        }
                        let msg = if st.strings().locale == ResolvedLocale::En {
                            "Backup imported"
                        } else if st.strings().locale == ResolvedLocale::ZhTw {
                            "備份已匯入"
                        } else {
                            "备份已导入"
                        };
                        st.push_toast(ToastTone::Success, msg);
                    });
                }
                Err(e) => self.toast(ToastTone::Error, e.to_string()),
            },

            AppCommand::CopyRemoteMcp(target) => {
                // Only a direct user action may fetch a secret. Never retain it in app state.
                let result = self.core.call::<String>(
                    rpc_method::REMOTE_MCP_COPY,
                    serde_json::json!({"target":target}),
                    None,
                );
                self.app_handle.update(move |st, tx| match result {
                    Ok(value) if !value.is_empty() => st.copy_text_with_toast(tx, value),
                    _ => {
                        st.push_toast(ToastTone::Error, st.strings().mcp_failed);
                    }
                });
            }
            AppCommand::RefreshRemoteMcp
            | AppCommand::UpdateRemoteMcp(_)
            | AppCommand::RotateRemoteMcp(_) => {
                let (method, params) = match cmd {
                    AppCommand::UpdateRemoteMcp(change) => {
                        (rpc_method::REMOTE_MCP_UPDATE, change.params())
                    }
                    AppCommand::RotateRemoteMcp(target) => (
                        rpc_method::REMOTE_MCP_ROTATE,
                        serde_json::json!({"target":target}),
                    ),
                    _ => (rpc_method::REMOTE_MCP_STATUS, serde_json::json!({})),
                };
                let result = self.core.call::<RemoteMcpStatus>(method, params, None);
                let handle = self.app_handle.clone();
                self.app_handle.update(move |st, _| match result {
                    Ok(status) => {
                        // One UI refresh at expiry. The daemon checks the lease on every request.
                        let until = status.write_lease_until_ms;
                        if until > 0
                            && st
                                .remote_mcp
                                .as_ref()
                                .is_none_or(|prev| prev.write_lease_until_ms != until)
                            && let Some(end) =
                                UNIX_EPOCH.checked_add(Duration::from_millis(until as u64))
                            && let Ok(delay) = end.duration_since(SystemTime::now())
                        {
                            let _ = rune::task::spawn_after("mcp-lease", delay, move || {
                                handle.update(move |st, _| {
                                    if st.page == NavPage::Settings
                                        && st
                                            .remote_mcp
                                            .as_ref()
                                            .is_some_and(|v| v.write_lease_until_ms == until)
                                    {
                                        st.dispatch(AppCommand::RefreshRemoteMcp);
                                    }
                                });
                            });
                        }
                        st.remote_mcp = Some(status);
                        if method == rpc_method::REMOTE_MCP_ROTATE {
                            st.push_toast(ToastTone::Success, st.strings().mcp_rotated);
                        }
                    }
                    Err(_) if method == rpc_method::REMOTE_MCP_STATUS => st.remote_mcp = None,
                    Err(_) => {
                        st.push_toast(ToastTone::Error, st.strings().mcp_failed);
                        st.dispatch(AppCommand::RefreshRemoteMcp);
                    }
                });
            }
            AppCommand::RefreshAgentStatus | AppCommand::RotateAgentToken => {
                let rotate = matches!(cmd, AppCommand::RotateAgentToken);
                let method = if rotate {
                    rpc_method::AGENT_ROTATE
                } else {
                    rpc_method::AGENT_STATUS
                };
                let result =
                    self.core
                        .call::<AgentStatusSummary>(method, serde_json::json!({}), None);
                self.app_handle.update(move |st, _| match result {
                    Ok(status) => {
                        st.agent_status = status;
                        if rotate {
                            st.push_toast(ToastTone::Success, st.strings().agent_rotated);
                        }
                    }
                    Err(_) => {
                        st.agent_status = AgentStatusSummary::default();
                        if rotate {
                            st.push_toast(ToastTone::Error, st.strings().agent_rotate_failed);
                            st.dispatch(AppCommand::RefreshAgentStatus);
                        }
                    }
                });
            }
            AppCommand::RefreshAgentAudit => {
                let result = self.core.call::<Option<Vec<AgentAction>>>(
                    rpc_method::AGENT_AUDIT,
                    serde_json::json!({ "limit": 50 }),
                    None,
                );
                self.app_handle.update(move |st, _| {
                    if let ActiveModal::AgentAudit(ref mut audit) = st.modal
                        && !matches!(
                            audit,
                            AgentAudit::Ready {
                                restoring: true,
                                ..
                            }
                        )
                    {
                        *audit = match result {
                            Ok(entries) => AgentAudit::Ready {
                                entries: entries.unwrap_or_default(),
                                restoring: false,
                            },
                            Err(_) => AgentAudit::Failed,
                        };
                    }
                });
            }
            AppCommand::RollbackAgentAction(snapshot_id) => {
                let result = self.core.call_raw(
                    rpc_method::AGENT_ROLLBACK,
                    serde_json::json!({ "snapshotId": snapshot_id }),
                    None,
                );
                self.app_handle.update(move |st, _| {
                    match result {
                        Ok(_) => {
                            if !st.settings.agent_control.notify_gui_on_write {
                                st.push_toast(ToastTone::Success, st.strings().agent_restored);
                            }
                            st.dispatch(AppCommand::RefreshState);
                        }
                        Err(_) => {
                            st.push_toast(ToastTone::Error, st.strings().agent_rollback_failed);
                        }
                    }
                    if matches!(st.modal, ActiveModal::AgentAudit(_)) {
                        st.open_agent_audit();
                    }
                });
            }

            // Settings, Modes & Privileges
            AppCommand::SaveSettings {
                settings,
                fields,
                reload_if_running,
            } => {
                // Immediately synchronize native window/tray menu color scheme when themeMode is saved,
                // without waiting for the core RPC round-trip.
                if fields.is_empty()
                    || fields
                        .iter()
                        .any(|f| f.eq_ignore_ascii_case("themeMode") || f == "theme_mode")
                {
                    self.sync_color_scheme(&settings.theme_mode);
                }
                let field_refs: Vec<&str> = fields.iter().map(String::as_str).collect();
                let fields_opt = if field_refs.is_empty() {
                    None
                } else {
                    Some(field_refs.as_slice())
                };
                let agent_changed = fields
                    .iter()
                    .any(|field| field == "agentControl" || field.starts_with("agentControl."));
                match self
                    .core
                    .settings_update(&settings, fields_opt, None, reload_if_running)
                {
                    Ok(snap) => {
                        let refresh_agent = agent_changed && snap.settings.agent_control.enabled;
                        self.publish_snapshot(snap);
                        if refresh_agent {
                            let _ = self.bus.send(AppCommand::RefreshAgentStatus);
                        }
                        self.app_handle.update(|st, _| {
                            if matches!(
                                st.modal,
                                crate::app_state::ActiveModal::ControllerEditor(_)
                            ) {
                                st.close_modal();
                            }
                        });
                    }
                    Err(e) => {
                        let ports_changed = fields
                            .iter()
                            .any(|f| matches!(f.as_str(), "mixedPort" | "externalController"));
                        self.undo_optimistic_state();
                        if ports_changed {
                            let _ = self.bus.send(AppCommand::RefreshRemoteMcp);
                        }
                        let raw = e.to_string();
                        self.app_handle.update(move |st, _| {
                            if let crate::app_state::ActiveModal::ControllerEditor(ref mut d) =
                                st.modal
                            {
                                d.error = Some(raw);
                            } else {
                                st.push_toast(ToastTone::Error, raw);
                            }
                        });
                    }
                }
            }
            AppCommand::SetOutboundMode(mode) => {
                let Some(mut settings) = self
                    .latest_snapshot
                    .lock()
                    .unwrap()
                    .as_ref()
                    .map(|s| s.settings.clone())
                else {
                    return;
                };
                settings.outbound_mode = mode;
                match self
                    .core
                    .settings_update(&settings, Some(&["outboundMode"]), None, true)
                {
                    Ok(snap) => self.publish_snapshot(snap),
                    Err(e) => {
                        self.undo_optimistic_state();
                        self.toast(ToastTone::Error, e.to_string());
                    }
                }
            }
            AppCommand::ToggleProxyMode(mode) => {
                self.apply_proxy_mode(mode, None, false, false);
            }
            AppCommand::SetProxyMode {
                mode,
                enabled,
                auto_connect,
                disconnect_if_last,
            } => {
                self.apply_proxy_mode(mode, Some(enabled), auto_connect, disconnect_if_last);
            }
            AppCommand::ReclaimSystemProxy => {
                let rollback = || {
                    self.report_sys_proxy_check(SystemProxyCheck::External);
                    self.undo_optimistic_state();
                };
                #[cfg(any(target_os = "windows", target_os = "linux"))]
                if self.manages_session_sys_proxy() {
                    let current = self.latest_snapshot.lock().unwrap().clone();
                    let Some(mut snap) = current else {
                        rollback();
                        return;
                    };
                    if !snap.settings.system_proxy_enabled {
                        snap.settings.system_proxy_enabled = true;
                        match self.core.settings_update(
                            &snap.settings,
                            Some(&["systemProxyEnabled"]),
                            None,
                            false,
                        ) {
                            Ok(updated) => {
                                snap = updated.clone();
                                self.publish_snapshot(updated);
                            }
                            Err(e) => {
                                rollback();
                                self.toast(ToastTone::Error, e.to_string());
                                return;
                            }
                        }
                    }
                    self.sys_proxy.reclaim(&snap);
                    #[cfg(target_os = "linux")]
                    self.schedule_readonly_sys_proxy_check();
                    return;
                }
                match self.core.core_reclaim_system_proxy() {
                    Ok(snap) => {
                        self.publish_snapshot(snap);
                        self.schedule_readonly_sys_proxy_check();
                    }
                    Err(e) => {
                        self.toast(ToastTone::Error, e.to_string());
                        rollback();
                    }
                }
            }
            AppCommand::AuthorizeBridge { enable_after } => {
                if PlatformKind::current() != PlatformKind::Linux || self.isolated_run {
                    return;
                }
                let this = Arc::clone(self);
                thread::spawn(move || {
                    if let Err(err) = this.authorize_bridge(enable_after) {
                        this.toast(ToastTone::Error, err);
                    }
                });
            }
            AppCommand::ManageMacNetwork { action } => {
                #[cfg(target_os = "macos")]
                self.manage_mac_network(action);
                #[cfg(not(target_os = "macos"))]
                let _ = action;
            }
            AppCommand::InstallService => self.begin_service_install(false),
            AppCommand::UninstallService => {
                let this = Arc::clone(self);
                thread::spawn(move || {
                    let result = this.core.privilege_uninstall().and_then(|()| {
                        this.core.reconnect()?;
                        this.core.get_state()
                    });
                    this.service_recovery.lock().unwrap().finish(true);
                    match result {
                        Ok(snap) => this.publish_snapshot(snap),
                        Err(e) => this.toast(ToastTone::Error, e.to_string()),
                    }
                });
            }
            AppCommand::RefreshPrivilegeStatus => {
                let this = Arc::clone(self);
                thread::spawn(move || {
                    match this
                        .core
                        .refresh_privilege_status()
                        .and_then(|_| this.core.get_state())
                    {
                        Ok(snap) => this.publish_snapshot(snap),
                        Err(err) => this.toast(ToastTone::Error, err.to_string()),
                    }
                });
            }
            AppCommand::SetAutostart(enabled) => {
                let mut sync = self.autostart_sync.lock().unwrap();
                let silent = self
                    .latest_snapshot
                    .lock()
                    .unwrap()
                    .as_ref()
                    .is_some_and(|s| s.settings.start_minimized);
                match self.autostart.set_enabled_by_user(enabled, silent) {
                    Ok(actual) => {
                        sync.synced = Some(silent);
                        sync.retry = None;
                        self.app_handle.update(move |st, _| {
                            st.autostart_enabled = actual;
                            if st.platform == PlatformKind::MacOS
                                && st.settings.launch_at_login != actual
                            {
                                st.settings.launch_at_login = actual;
                                st.dispatch(AppCommand::SaveSettings {
                                    settings: Box::new(st.settings.clone()),
                                    fields: vec!["launchAtLogin".into()],
                                    reload_if_running: false,
                                });
                            }
                        });
                    }
                    Err(e) => {
                        #[cfg(target_os = "macos")]
                        {
                            let actual = self.autostart.is_enabled().unwrap_or(!enabled);
                            self.app_handle
                                .update(move |st, _| st.autostart_enabled = actual);
                        }
                        self.toast_autostart_error(e);
                    }
                }
            }

            // Desktop Updater
            AppCommand::CheckUpdates { silent, trigger } => {
                let upd = Arc::clone(&self.updater);
                let latest = Arc::clone(&self.latest_snapshot);
                thread::spawn(move || {
                    let can_auto = if silent {
                        Some(Arc::new(move || {
                            latest
                                .lock()
                                .unwrap()
                                .as_ref()
                                .and_then(|s| s.settings.auto_check_update)
                                .unwrap_or(true)
                        }) as hacbox_updater::CanAutoCheckFn)
                    } else {
                        None
                    };
                    let _ = upd.check(CheckOptions {
                        silent,
                        trigger,
                        can_auto_check: can_auto,
                    });
                });
            }
            AppCommand::DownloadUpdate => {
                let upd = Arc::clone(&self.updater);
                thread::spawn(move || {
                    let _ = upd.download();
                });
            }
            AppCommand::PauseUpdate => {
                let _ = self.updater.pause();
            }
            AppCommand::CancelUpdate => {
                let _ = self.updater.cancel();
            }
            AppCommand::ApplyUpdate => {
                let this = Arc::clone(self);
                thread::spawn(move || match this.updater.install_and_restart() {
                    Ok(UpdateApplyOutcome::RestartRequired) => {}
                    Ok(UpdateApplyOutcome::ManualInstallRequired {
                        package_path,
                        reason,
                    }) => {
                        let _ = rune::reveal_path(&package_path);
                        this.toast(ToastTone::Info, reason);
                    }
                    Err(msg) => this.toast(ToastTone::Error, msg),
                });
            }
            AppCommand::DismissUpdateVersion(ver) => {
                let Some(mut settings) = self
                    .latest_snapshot
                    .lock()
                    .unwrap()
                    .as_ref()
                    .map(|s| s.settings.clone())
                else {
                    return;
                };
                settings.dismissed_update_version = Some(ver);
                if let Ok(snap) = self.core.settings_update(
                    &settings,
                    Some(&["dismissedUpdateVersion"]),
                    None,
                    false,
                ) {
                    self.publish_snapshot(snap);
                }
            }

            // External URLs, Sing-Box Dashboard & Shell Lifecycle
            AppCommand::OpenSingBoxDashboard => {
                let target = {
                    let guard = self.latest_snapshot.lock().unwrap();
                    guard.as_ref().and_then(|snap| {
                        if snap.status.state == CoreState::Running
                            && snap.status.native_dashboard_ready == Some(true)
                        {
                            let port = snap.status.active_native_port.unwrap_or(0);
                            if port >= 1024 {
                                return Some((
                                    port,
                                    snap.settings.external_controller.native.secret.clone(),
                                    snap.settings.theme_mode.clone(),
                                    snap.settings.language.clone(),
                                ));
                            }
                        }
                        None
                    })
                };
                if let Some((port, secret, theme_mode, language)) = target {
                    let api_origin = format!("http://127.0.0.1:{port}");
                    let open_url = if let Some((handoff_port, nonce)) =
                        spawn_dashboard_handoff_server(
                            api_origin.clone(),
                            secret,
                            theme_mode,
                            language,
                        ) {
                        format!("{api_origin}/dashboard/?hacbox_handoff={handoff_port}:{nonce}")
                    } else {
                        format!("{api_origin}/dashboard/")
                    };
                    self.open_external_url_safe(&open_url);
                } else {
                    self.toast(
                        ToastTone::Warning,
                        "Sing-Box Dashboard is not active on localhost",
                    );
                }
            }
            AppCommand::OpenExternalUrl(url) => {
                self.open_external_url_safe(&url);
            }
            AppCommand::OpenDataDir => {
                if let Err(e) = rune::open_path(&self.paths.data_dir) {
                    self.toast(ToastTone::Error, format!("Failed to open data dir: {e}"));
                }
            }
            AppCommand::ChangeDataDir {
                target_dir,
                migrate,
                tailscale_choice,
            } => {
                use hacbox_platform::{DataDirError, PlatformError, PlatformResult};
                let default_dir = hacbox_platform::default_os_data_dir();
                let current = &self.paths.data_dir;
                let op_result: PlatformResult<std::path::PathBuf> = (|| {
                    let target = hacbox_platform::validate_custom_data_dir(
                        target_dir.as_deref().unwrap_or(&default_dir),
                        self.paths.executable_path.parent(),
                        current,
                        migrate,
                    )?;
                    let copy = migrate && !hacbox_platform::paths_equal(current, &target);
                    let state = if copy && !self.isolated_run {
                        hacbox_platform::data_dir::check_tailscale_migration(
                            current,
                            &target,
                            tailscale_choice,
                        )?;
                        // If the core is already down or unreachable, allow switching data
                        // directories to recover instead of failing on status lookup.
                        self.core
                            .get_state()
                            .map(|snap| snap.status.state)
                            .unwrap_or(CoreState::Stopped)
                    } else {
                        CoreState::Stopped
                    };

                    with_migration_stop(
                        state,
                        || {
                            self.core
                                .core_stop()
                                .map(|_| ())
                                .map_err(|e| PlatformError::Other(e.to_string()))
                        },
                        || {
                            if copy {
                                hacbox_platform::migrate_data_dir_contents(
                                    current,
                                    &target,
                                    tailscale_choice,
                                )?;
                            }
                            switch_data_dir(&default_dir, &target, || {
                                if copy
                                    && !self.isolated_run
                                    && PlatformKind::current() == PlatformKind::MacOS
                                {
                                    self.core
                                        .apps_migrate_local_tools(&target)
                                        .map_err(|e| PlatformError::Other(e.to_string()))?;
                                }
                                Ok(())
                            })
                        },
                        || {
                            // A stop RPC can fail after the core has already stopped.
                            let restored = self.core.get_state().and_then(|snap| {
                                if snap.status.state == CoreState::Stopped {
                                    self.core.core_start()
                                } else {
                                    Ok(snap)
                                }
                            });
                            match restored {
                                Ok(snap) => self.publish_snapshot(snap),
                                Err(err) => self.toast(ToastTone::Error, err.to_string()),
                            }
                        },
                    )?;
                    Ok(target)
                })();

                match op_result {
                    Ok(target) => {
                        if self.isolated_run {
                            let display = target.to_string_lossy().into_owned();
                            self.app_handle.update(move |st, _| {
                                st.close_modal();
                                st.push_toast(
                                    ToastTone::Success,
                                    format!("{} ({display})", st.strings().custom_data_dir),
                                );
                            });
                        } else {
                            crate::renderer::disarm_gpu_probe_on_quit();
                            self.shutdown_sync();
                            self.app_handle.relaunch();
                        }
                    }
                    Err(
                        err @ PlatformError::DataDir(DataDirError::TailscaleConfirmation(choice)),
                    ) => {
                        self.app_handle.update(move |st, _| {
                            let s = st.strings();
                            st.open_confirm(crate::app_state::ConfirmDialogState {
                                title: s.custom_data_dir.to_string(),
                                description: s.data_dir_error(&err),
                                confirm_label: s.confirm.to_string(),
                                destructive: false,
                                on_confirm: AppCommand::ChangeDataDir {
                                    target_dir,
                                    migrate,
                                    tailscale_choice: Some(choice),
                                },
                            });
                        });
                    }
                    Err(err) => {
                        self.app_handle.update(move |st, _| {
                            let msg = st.strings().data_dir_error(&err);
                            st.modal_edits.data_dir_error = Some(msg.clone());
                            st.push_toast(ToastTone::Error, msg);
                        });
                    }
                }
            }
            AppCommand::WindowVisibilityChanged(visible) => {
                // The user may have approved or removed the login item in
                // System Settings while HacBox was in the menu bar.
                #[cfg(target_os = "macos")]
                if visible
                    && !self.isolated_run
                    && let Ok(enabled) = self.autostart.is_enabled()
                {
                    self.app_handle
                        .update(move |st, _| st.autostart_enabled = enabled);
                }
                if !visible {
                    self.app_handle.update(|st, _| {
                        st.hovered_bundle_id = None;
                    });
                }
                let (egress_trig, should_flush) = {
                    let mut guard = self.egress_core.lock().unwrap();
                    let t = guard.on_foreground_changed(visible, Instant::now());
                    (t, visible && guard.dashboard_visible)
                };
                if should_flush {
                    self.flush_pending_stats_to_ui();
                }
                if let Some(t) = egress_trig {
                    self.schedule_egress_probe(t.force, t.delay_ms, t.retry_step);
                }
                let now_ms = self.started_at.elapsed().as_millis() as u64;
                let action = self
                    .lightweight
                    .lock()
                    .unwrap()
                    .set_hidden(!visible, now_ms);
                if let Some(act) = action {
                    self.schedule_lightweight_action(act);
                }
                if visible && self.started_at.elapsed() >= Duration::from_secs(5) {
                    let _ = self.bus.send(AppCommand::CheckUpdates {
                        silent: true,
                        trigger: AutoCheckTrigger::Foreground,
                    });
                }
            }
            AppCommand::ShowMainWindow => {
                self.app_handle.open();
            }
            AppCommand::HideToTray => {
                self.app_handle.close();
            }
            AppCommand::RelaunchApp => {
                crate::renderer::disarm_gpu_probe_on_quit();
                self.shutdown_sync();
                self.app_handle.relaunch();
            }
            AppCommand::QuitApp => {
                crate::renderer::disarm_gpu_probe_on_quit();
                self.shutdown_sync();
                self.app_handle.quit();
            }
        }
    }

    fn flush_pending_stats_to_ui(&self) {
        let flushed = self.pending_stats.lock().unwrap().drain();
        if let Some((latest, ticks)) = flushed {
            self.app_handle.update(move |st, _| {
                st.apply_stats_batch(latest, ticks);
            });
        }
    }

    fn handle_host_network_changed(self: &Arc<Self>) {
        self.app_handle.update(|st, _| {
            st.last_direct_country_code = None;
        });
        let trig = self.egress_core.lock().unwrap().on_host_network_changed();
        if let Some(t) = trig {
            self.schedule_egress_probe(t.force, t.delay_ms, t.retry_step);
        }
    }

    fn schedule_egress_probe(self: &Arc<Self>, force: bool, delay_ms: u64, retry_step: u8) {
        if self.shutdown_started.load(Ordering::Acquire) {
            return;
        }
        let seq = self.egress_probe_seq.fetch_add(1, Ordering::AcqRel) + 1;
        let this = Arc::clone(self);
        thread::spawn(move || {
            if delay_ms > 0 {
                let deadline = Instant::now() + Duration::from_millis(delay_ms);
                while Instant::now() < deadline {
                    if this.shutdown_started.load(Ordering::Acquire)
                        || this.egress_probe_seq.load(Ordering::Acquire) != seq
                    {
                        return;
                    }
                    let rem = deadline.saturating_duration_since(Instant::now());
                    thread::sleep(rem.min(Duration::from_millis(50)));
                }
            }
            if this.shutdown_started.load(Ordering::Acquire)
                || this.egress_probe_seq.load(Ordering::Acquire) != seq
            {
                return;
            }
            this.execute_egress_probe(seq, force, retry_step);
        });
    }

    fn execute_egress_probe(self: &Arc<Self>, seq: u64, force: bool, retry_step: u8) {
        let snap = self
            .latest_snapshot
            .lock()
            .unwrap()
            .clone()
            .unwrap_or_default();
        let outcome = {
            let mut core = self.egress_core.lock().unwrap();
            if self.egress_probe_seq.load(Ordering::Acquire) != seq {
                return;
            }
            core.prepare_scheduled_probe(seq, &snap, force, Instant::now())
        };
        let (probe_key, target_group_tag, expected_direct, clear_stale_ip, preview_cached) =
            match outcome {
                EgressPrepareOutcome::Deferred { clear_stale_ip } => {
                    if clear_stale_ip {
                        self.app_handle
                            .update(move |st, _| st.defer_egress_probe(seq));
                    } else {
                        self.app_handle.update(move |st, _| {
                            if st.egress_probe_seq <= seq {
                                st.egress_loading = false;
                            }
                        });
                    }
                    return;
                }
                EgressPrepareOutcome::CacheHit {
                    info,
                    probe_key,
                    target_group_tag,
                } => {
                    self.app_handle.update(move |st, _| {
                        if !st.begin_egress_probe(seq) {
                            return;
                        }
                        st.egress_route_key = probe_key;
                        st.egress_target_group_tag = target_group_tag;
                        st.apply_egress_result(info);
                    });
                    return;
                }
                EgressPrepareOutcome::SkipAlreadyFresh => {
                    self.app_handle.update(move |st, _| {
                        if st.egress_probe_seq <= seq {
                            st.egress_loading = false;
                        }
                    });
                    return;
                }
                EgressPrepareOutcome::Run {
                    probe_key,
                    target_group_tag,
                    expected_direct,
                    clear_stale_ip,
                    preview_cached,
                } => (
                    probe_key,
                    target_group_tag,
                    expected_direct,
                    clear_stale_ip,
                    preview_cached,
                ),
            };

        let key_ui = probe_key.clone();
        let tag_ui = target_group_tag.clone();
        self.app_handle.update(move |st, _| {
            if !st.begin_egress_probe(seq) {
                return;
            }
            st.egress_route_key = key_ui;
            st.egress_target_group_tag = tag_ui;
            st.egress_loading = true;
            st.egress_error = None;
            if clear_stale_ip {
                st.egress_ip = preview_cached;
            }
        });

        let mut result = self.core.egress_inspect(&target_group_tag);
        if result.is_err() && !force && retry_step == 0 {
            // Skip confirm-retry sleep when a newer probe or a deferred Smart leaf shift is
            // already waiting so we switch immediately to the fresher route.
            let should_confirm_retry = {
                let core = self.egress_core.lock().unwrap();
                core.active_probe_seq == seq
                    && !core.deferred_smart_followup
                    && self.egress_probe_seq.load(Ordering::Acquire) <= seq
            };
            if should_confirm_retry {
                // Two-stage silent confirm retry (1200ms) matching Android/Electron before surfacing error.
                let deadline = Instant::now() + Duration::from_millis(EGRESS_CONFIRM_RETRY_MS);
                let mut aborted = false;
                while Instant::now() < deadline {
                    if self.shutdown_started.load(Ordering::Acquire) {
                        return;
                    }
                    {
                        let core = self.egress_core.lock().unwrap();
                        if core.active_probe_seq != seq {
                            return;
                        }
                        if core.deferred_smart_followup
                            || self.egress_probe_seq.load(Ordering::Acquire) > seq
                        {
                            aborted = true;
                            break;
                        }
                    }
                    let rem = deadline.saturating_duration_since(Instant::now());
                    thread::sleep(rem.min(Duration::from_millis(50)));
                }
                if !aborted {
                    if self.shutdown_started.load(Ordering::Acquire)
                        || self.egress_core.lock().unwrap().active_probe_seq != seq
                    {
                        return;
                    }
                    result = self.core.egress_inspect(&target_group_tag);
                }
            }
        }

        if self.shutdown_started.load(Ordering::Acquire) {
            return;
        }
        match result {
            Ok(info) => {
                let current = self.latest_snapshot.lock().unwrap().clone();
                let newer_scheduled = self.egress_probe_seq.load(Ordering::Acquire) > seq;
                let (accepted, followup) = {
                    let mut core = self.egress_core.lock().unwrap();
                    if core.active_probe_seq != seq {
                        return;
                    }
                    let accepted = info.is_direct == expected_direct
                        && core.accepts_probe(current.as_ref(), &probe_key, &info);
                    if accepted {
                        core.record_success(&probe_key, info.clone(), Instant::now());
                    } else {
                        core.clear_in_flight(&probe_key);
                    }
                    let followup =
                        core.take_deferred_smart_followup(current.as_ref(), &probe_key, accepted);
                    (accepted, followup)
                };
                let keep_loading = newer_scheduled || followup.is_some();
                self.app_handle.update(move |st, _| {
                    if st.egress_probe_seq != seq {
                        return;
                    }
                    if accepted {
                        st.apply_egress_result(info);
                    } else if !keep_loading {
                        st.egress_loading = false;
                    }
                });
                if let Some(trig) = followup {
                    self.schedule_egress_probe(trig.force, trig.delay_ms, trig.retry_step);
                }
            }
            Err(e) => {
                let err_msg = e.to_string();
                let current = self.latest_snapshot.lock().unwrap().clone();
                let newer_scheduled = self.egress_probe_seq.load(Ordering::Acquire) > seq;
                let (followup, next_backoff) = {
                    let mut core = self.egress_core.lock().unwrap();
                    if core.active_probe_seq != seq {
                        return;
                    }
                    if let Some(trig) =
                        core.take_deferred_smart_followup(current.as_ref(), &probe_key, false)
                    {
                        core.clear_in_flight(&probe_key);
                        (Some(trig), None)
                    } else if newer_scheduled {
                        core.clear_in_flight(&probe_key);
                        (None, None)
                    } else {
                        (
                            None,
                            core.record_failure(&probe_key, err_msg.clone(), retry_step),
                        )
                    }
                };
                if let Some(trig) = followup {
                    self.schedule_egress_probe(trig.force, trig.delay_ms, trig.retry_step);
                    return;
                }
                if newer_scheduled {
                    return;
                }
                // Quiet inline error state on Dashboard (ZERO ToastTone::Error spam!).
                self.app_handle.update(move |st, _| {
                    if st.egress_probe_seq != seq {
                        return;
                    }
                    st.egress_loading = false;
                    st.egress_has_probed = true;
                    st.egress_error = Some(err_msg);
                });
                if let Some((backoff_ms, next_step)) = next_backoff {
                    let this = Arc::clone(self);
                    thread::spawn(move || {
                        let deadline = Instant::now() + Duration::from_millis(backoff_ms);
                        while Instant::now() < deadline {
                            if this.shutdown_started.load(Ordering::Acquire)
                                || this.egress_core.lock().unwrap().active_probe_seq != seq
                            {
                                return;
                            }
                            let rem = deadline.saturating_duration_since(Instant::now());
                            thread::sleep(rem.min(Duration::from_millis(200)));
                        }
                        if this.shutdown_started.load(Ordering::Acquire) {
                            return;
                        }
                        let retry = this
                            .egress_core
                            .lock()
                            .unwrap()
                            .reserve_retry(seq, &this.egress_probe_seq);
                        if let Some(next) = retry {
                            this.execute_egress_probe(next, true, next_step);
                        }
                    });
                }
            }
        }
    }

    fn file_feedback(&self, export: bool, result: Result<(usize, usize), FileError>) {
        self.app_handle.update(move |st, _| {
            let s = st.strings();
            match result {
                Ok((count, skipped)) => {
                    st.push_toast(
                        if count == 0 {
                            ToastTone::Warning
                        } else {
                            ToastTone::Success
                        },
                        s.file_node_counts(export, count, skipped),
                    );
                }
                Err(err) => {
                    st.push_toast(ToastTone::Error, err.message(s));
                }
            }
        });
    }

    fn spawn_url_test(self: &Arc<Self>, ids: Vec<i64>) {
        let ids_ui = ids.clone();
        self.app_handle.update(move |st, _| {
            for id in ids_ui {
                st.testing_profile_ids.insert(id);
            }
        });
        let this = Arc::clone(self);
        thread::spawn(move || {
            let res = this.core.urltest_batch(&ids);
            this.test_batcher.flush();
            this.app_handle.update(move |st, _| {
                for id in ids {
                    st.testing_profile_ids.remove(&id);
                }
            });
            if let Err(e) = res {
                this.toast(ToastTone::Error, e.to_string());
            }
        });
    }

    fn run_cloud_sync<F>(self: &Arc<Self>, op: F)
    where
        F: FnOnce(&Arc<CoreClient>) -> hacbox_core_client::CoreResult<()> + Send + 'static,
    {
        self.app_handle.update(|st, _| st.cloud_sync_busy = true);
        let this = Arc::clone(self);
        thread::spawn(move || {
            let res = op(&this.core);
            this.app_handle.update(|st, _| st.cloud_sync_busy = false);
            match res {
                Ok(()) => this.toast(ToastTone::Success, "Cloud sync completed"),
                Err(e) => this.toast(ToastTone::Error, e.to_string()),
            }
        });
    }

    fn maybe_publish_nested_state(self: &Arc<Self>, val: &Value) {
        if let Ok(snap) = decode_state_snapshot_envelope(val.clone()) {
            self.publish_snapshot(snap);
        }
    }

    fn open_external_url_safe(&self, raw: &str) {
        let trimmed = raw.trim();
        if !(trimmed.starts_with("https://") || trimmed.starts_with("http://")) {
            return;
        }
        let url = trimmed.to_string();
        self.app_handle.update(move |st, tx| {
            let _ = tx.open_url_then(&url, |s: &mut HacAppState, res, _| {
                if let Err(e) = res {
                    s.push_toast(ToastTone::Error, format!("Failed to open URL: {e}"));
                }
            });
            let _ = st;
        });
    }

    fn stop_qr_camera_scan(&self) {
        self.qr_camera_gen.fetch_add(1, Ordering::AcqRel);
        if let Ok(mut guard) = self.qr_camera_stop.lock()
            && let Some(flag) = guard.take()
        {
            flag.store(true, Ordering::Release);
        }
    }

    fn start_qr_camera_scan(self: &Arc<Self>, group_id: i64) {
        self.stop_qr_camera_scan();
        let session = self.qr_camera_gen.fetch_add(1, Ordering::AcqRel) + 1;
        let stop = Arc::new(AtomicBool::new(false));
        if let Ok(mut guard) = self.qr_camera_stop.lock() {
            *guard = Some(Arc::clone(&stop));
        }

        self.app_handle.update(move |st, _| {
            st.qr_camera_preview = None;
            if let ActiveModal::QrImport(ref mut d) = st.modal {
                d.camera_session = session;
                d.camera_phase = QrCameraPhase::Opening;
                d.camera_error = None;
            }
        });

        let this = Arc::clone(self);
        thread::Builder::new()
            .name("hacbox-qr-camera".into())
            .spawn(move || {
                this.run_qr_camera_worker(group_id, session, stop);
            })
            .ok();
    }

    fn run_qr_camera_worker(self: &Arc<Self>, group_id: i64, session: u64, stop: Arc<AtomicBool>) {
        #[cfg(not(any(target_os = "windows", target_os = "linux", target_os = "macos")))]
        {
            let _ = (group_id, stop);
            self.app_handle.update(move |st, _| {
                if let ActiveModal::QrImport(ref mut d) = st.modal
                    && d.camera_session == session
                {
                    d.camera_phase = QrCameraPhase::Unavailable;
                }
            });
        }

        #[cfg(any(target_os = "windows", target_os = "linux", target_os = "macos"))]
        {
            if rune::Camera::devices().is_empty() {
                self.app_handle.update(move |st, _| {
                    if let ActiveModal::QrImport(ref mut d) = st.modal
                        && d.camera_session == session
                    {
                        d.camera_phase = QrCameraPhase::Unavailable;
                    }
                });
                return;
            }

            let camera =
                match rune::Camera::start(rune::CameraConfig::new().size(1280, 720).fps(15)) {
                    Ok(cam) => cam,
                    Err(err) => {
                        let (phase, msg) = match err {
                            rune::CameraError::PermissionDenied(m) => {
                                (QrCameraPhase::PermissionDenied, Some(m))
                            }
                            rune::CameraError::DeviceNotFound(m)
                            | rune::CameraError::Unsupported(m) => {
                                (QrCameraPhase::Unavailable, Some(m))
                            }
                            other => (QrCameraPhase::Error, Some(other.to_string())),
                        };
                        self.app_handle.update(move |st, _| {
                            if let ActiveModal::QrImport(ref mut d) = st.modal
                                && d.camera_session == session
                            {
                                d.camera_phase = phase;
                                d.camera_error = msg;
                            }
                        });
                        return;
                    }
                };

            let mut tick: u32 = 0;
            while !stop.load(Ordering::Acquire)
                && !self.shutdown_started.load(Ordering::Acquire)
                && self.qr_camera_gen.load(Ordering::Acquire) == session
            {
                thread::sleep(Duration::from_millis(100));
                if stop.load(Ordering::Acquire)
                    || self.qr_camera_gen.load(Ordering::Acquire) != session
                {
                    break;
                }

                if let Some(frame) = camera.surface().latest_video_frame()
                    && let Some((preview, lw, lh, luma)) =
                        hacbox_ui::video_frame_to_preview_and_luma(&frame, 420)
                {
                    self.app_handle.update(move |st, _| {
                        if let ActiveModal::QrImport(ref mut d) = st.modal
                            && d.camera_session == session
                            && d.tab == 1
                        {
                            d.camera_phase = QrCameraPhase::Streaming;
                            d.camera_error = None;
                            st.qr_camera_preview = Some(preview);
                        }
                    });

                    tick = tick.wrapping_add(1);
                    if tick.is_multiple_of(2)
                        && let Ok(decoded) = hacbox_ui::decode_qr_luma(lw, lh, &luma)
                        && let Some(first) = decoded
                            .into_iter()
                            .map(|s| s.trim().to_string())
                            .find(|s| !s.is_empty())
                    {
                        camera.stop();
                        stop.store(true, Ordering::Release);
                        self.app_handle.update(move |st, _| {
                            st.qr_camera_preview = None;
                            if let ActiveModal::QrImport(ref mut d) = st.modal
                                && d.camera_session == session
                            {
                                d.camera_phase = QrCameraPhase::Idle;
                                d.stage = Some("importing".to_string());
                            }
                        });
                        let _ = self.bus.send(AppCommand::ImportLinks {
                            text: first,
                            group_id,
                            group_name: String::new(),
                        });
                        return;
                    }
                } else if camera.is_stopped() {
                    let err_msg = camera.last_error().map(|e| e.to_string());
                    self.app_handle.update(move |st, _| {
                        if let ActiveModal::QrImport(ref mut d) = st.modal
                            && d.camera_session == session
                        {
                            d.camera_phase = QrCameraPhase::Error;
                            d.camera_error = err_msg;
                        }
                    });
                    break;
                }
            }

            camera.stop();
        }
    }

    /// Idempotent synchronous shutdown invoked on `QuitApp`, `RelaunchApp`, `App::on_quit`,
    /// `on_fast_exit_last`, and Win32 `WM_ENDSESSION` (`wParam != 0`).
    pub fn shutdown_sync(&self) {
        // Always disarm any pending `renderer-gpu-probe` marker before OS shutdown/logoff or
        // orderly exit (including headless `--start-minimized` sessions where `on_frame_drawn`
        // never ran) so next boot never triggers false GPU crash recovery.
        crate::renderer::disarm_gpu_probe_on_quit();
        if self.shutdown_started.swap(true, Ordering::AcqRel) {
            return;
        }
        self.stop_qr_camera_scan();
        self.sys_proxy_watcher.stop();
        self.test_batcher.shutdown();
        self.toast_timer.shutdown();
        self.egress_probe_seq.fetch_add(1, Ordering::AcqRel);
        let detached = self.detached_for_core_mode.load(Ordering::Acquire);
        #[cfg(any(target_os = "windows", target_os = "linux"))]
        if should_clear_proxy_on_shutdown(detached, !self.manages_session_sys_proxy()) {
            self.sys_proxy.clear_sync();
        }
        #[cfg(target_os = "windows")]
        self.session_watcher.stop();
        self.tray.destroy();
        if !detached {
            self.core.shutdown();
        }
    }

    pub fn navigate_from_external(&self, page: NavPage) {
        self.app_handle.update(move |st, _| {
            st.navigate(page);
        });
        self.app_handle.open();
    }

    /// Deduplicates Win32 `set_color_scheme` calls so routine snapshots (connect, disconnect,
    /// switch toggles) never trigger redundant `FlushMenuThemes` window flashes.
    fn sync_color_scheme(&self, theme_mode: &str) {
        let scheme = if theme_mode.eq_ignore_ascii_case("DARK") {
            rune::ColorScheme::Dark
        } else if theme_mode.eq_ignore_ascii_case("LIGHT") {
            rune::ColorScheme::Light
        } else {
            rune::ColorScheme::System
        };
        let changed = {
            let mut prev = self.last_applied_color_scheme.lock().unwrap();
            let diff = *prev != Some(scheme);
            *prev = Some(scheme);
            diff
        };
        if changed {
            self.app_handle.set_color_scheme(scheme);
        }
    }

    fn apply_proxy_mode(
        self: &Arc<Self>,
        mode: ProxyMode,
        requested: Option<bool>,
        auto_connect: bool,
        disconnect_if_last: bool,
    ) {
        let Some((mut settings, state)) = self
            .latest_snapshot
            .lock()
            .unwrap()
            .as_ref()
            .map(|s| (s.settings.clone(), s.status.state))
        else {
            return;
        };
        let enabled = requested.unwrap_or_else(|| !mode.enabled(&settings));
        let fields = mode.set(&mut settings, enabled);
        let start = enabled && auto_connect && state == CoreState::Stopped;
        let stop = !enabled
            && disconnect_if_last
            && state == CoreState::Running
            && !ProxyMode::any_enabled(&settings);
        let guard = start
            .then(|| SuppressStoppedGuard::new(Arc::clone(&self.suppress_stopped_status_events)));
        let result = (|| {
            // Stop first so disabling the last TUN/transparent mode cannot restart
            // the engine with just a local listener. System proxy changes are live.
            let mut snapshot = if stop {
                Some(self.core.core_stop()?)
            } else {
                None
            };
            if !fields.is_empty() {
                let reload = mode != ProxyMode::System && state == CoreState::Running && !stop;
                snapshot =
                    Some(
                        self.core
                            .settings_update(&settings, Some(fields), None, reload)?,
                    );
            }
            if start {
                if let Some(snap) = snapshot {
                    *self.latest_snapshot.lock().unwrap() = Some(snap);
                }
                return self.core.core_start().map(Some);
            }
            Ok(snapshot)
        })();
        drop(guard);
        match result {
            Ok(Some(snap)) => self.publish_snapshot(snap),
            Ok(None) => {}
            Err(e) => {
                self.toast(ToastTone::Error, e.to_string());
                self.undo_optimistic_state();
            }
        }
    }

    #[cfg(target_os = "windows")]
    fn manages_session_sys_proxy(&self) -> bool {
        should_manage_windows_sys_proxy(self.isolated_run, self.core.mode())
    }

    #[cfg(target_os = "linux")]
    fn manages_session_sys_proxy(&self) -> bool {
        self.service_session_proxy.load(Ordering::Acquire)
    }

    fn uses_core_managed_sys_proxy(&self) -> bool {
        #[cfg(any(target_os = "windows", target_os = "linux"))]
        {
            !self.manages_session_sys_proxy()
        }
        #[cfg(not(any(target_os = "windows", target_os = "linux")))]
        {
            true
        }
    }

    fn expected_sys_proxy_target(snap: &StateSnapshot) -> Option<String> {
        if snap.status.state != CoreState::Running
            || !snap.settings.system_proxy_enabled
            || snap.status.system_proxy_waiting.unwrap_or(false)
        {
            return None;
        }
        let port = if snap.status.mixed_port > 0 {
            snap.status.mixed_port
        } else {
            snap.settings.mixed_port
        };
        if port == 0 {
            return None;
        }
        Some(format!("127.0.0.1:{port}"))
    }

    fn report_sys_proxy_check(&self, check: SystemProxyCheck) {
        self.tray.update_sys_proxy_check(check);
        self.app_handle.update(move |st, _| {
            st.sys_proxy_status = check;
        });
    }

    /// Runs a serialized, single-in-flight read-only `--check-sysproxy` verification off the UI
    /// thread whenever the OS system proxy watcher detects a change (or when core enters Running
    /// in core-managed mode).
    fn schedule_readonly_sys_proxy_check(self: &Arc<Self>) {
        if self.shutdown_started.load(Ordering::Acquire) {
            return;
        }
        if self
            .sys_proxy_check_inflight
            .compare_exchange(false, true, Ordering::AcqRel, Ordering::Acquire)
            .is_err()
        {
            self.sys_proxy_check_pending.store(true, Ordering::Release);
            return;
        }
        let this = Arc::clone(self);
        thread::spawn(move || {
            loop {
                this.sys_proxy_check_pending.store(false, Ordering::Release);
                if this.shutdown_started.load(Ordering::Acquire) {
                    break;
                }
                let expected = {
                    let guard = this.latest_snapshot.lock().unwrap();
                    guard.as_ref().and_then(Self::expected_sys_proxy_target)
                };
                if let Some(target) = expected {
                    // Read back only after the session helper has finished writing.
                    #[cfg(target_os = "linux")]
                    let service = this.core.ready_service_generation().zip(
                        this.latest_snapshot
                            .lock()
                            .unwrap()
                            .as_ref()
                            .and_then(|s| s.status.controller_epoch),
                    );
                    #[cfg(any(target_os = "windows", target_os = "linux"))]
                    if this.manages_session_sys_proxy() {
                        let wait_start = Instant::now();
                        while !this.sys_proxy.is_idle()
                            && !this.shutdown_started.load(Ordering::Acquire)
                            && wait_start.elapsed()
                                < Duration::from_millis(if cfg!(target_os = "linux") {
                                    10_000
                                } else {
                                    1_500
                                })
                        {
                            thread::sleep(Duration::from_millis(50));
                        }
                        if !this.sys_proxy.is_idle()
                            || this.shutdown_started.load(Ordering::Acquire)
                        {
                            // Still writing or shutting down; skip stale check.
                            if !this.sys_proxy_check_pending.load(Ordering::Acquire) {
                                break;
                            }
                            continue;
                        }
                    }

                    if let Some(check) =
                        run_readonly_sys_proxy_check(&this.paths.core_binary_path, &target)
                    {
                        // Re-verify expected target after the subprocess finishes (TOCTOU guard)
                        // so a concurrent stop/port switch never publishes a stale status.
                        let still_matches = {
                            let guard = this.latest_snapshot.lock().unwrap();
                            guard
                                .as_ref()
                                .and_then(Self::expected_sys_proxy_target)
                                .as_deref()
                                == Some(target.as_str())
                        };
                        if still_matches && !this.shutdown_started.load(Ordering::Acquire) {
                            #[cfg(any(target_os = "windows", target_os = "linux"))]
                            if this.manages_session_sys_proxy() {
                                this.sys_proxy.note_external_check(&target, check);
                                #[cfg(target_os = "linux")]
                                if let Some((generation, epoch)) = service
                                    && this.sys_proxy.state() == check
                                {
                                    this.core.report_service_proxy(
                                        generation,
                                        epoch,
                                        &target,
                                        check == SystemProxyCheck::Active,
                                    );
                                }
                            } else {
                                this.report_sys_proxy_check(check);
                            }
                            #[cfg(not(any(target_os = "windows", target_os = "linux")))]
                            this.report_sys_proxy_check(check);
                        }
                    }
                } else if this.uses_core_managed_sys_proxy() {
                    let should_clear = {
                        let guard = this.latest_snapshot.lock().unwrap();
                        guard.as_ref().is_some_and(|s| {
                            !s.settings.system_proxy_enabled || s.status.state == CoreState::Stopped
                        })
                    };
                    if should_clear {
                        this.report_sys_proxy_check(SystemProxyCheck::Off);
                    }
                }

                if !this.sys_proxy_check_pending.load(Ordering::Acquire)
                    || this.shutdown_started.load(Ordering::Acquire)
                {
                    break;
                }
                thread::sleep(Duration::from_millis(150));
            }
            this.sys_proxy_check_inflight
                .store(false, Ordering::Release);
            // Close the race window if a new event set `pending` right before `inflight = false`.
            if this.sys_proxy_check_pending.swap(false, Ordering::AcqRel)
                && !this.shutdown_started.load(Ordering::Acquire)
            {
                this.schedule_readonly_sys_proxy_check();
            }
        });
    }
}

fn build_platform_sys_proxy_watcher() -> Arc<dyn SystemProxyWatcher> {
    #[cfg(target_os = "windows")]
    {
        Arc::new(Win32SystemProxyWatcher::new())
    }
    #[cfg(target_os = "linux")]
    {
        Arc::new(hacbox_linux_runtime::LinuxSystemProxyWatcher::new())
    }
    #[cfg(target_os = "macos")]
    {
        Arc::new(hacbox_platform::macos::MacOsSystemProxyWatcher::default())
    }
    #[cfg(not(any(target_os = "windows", target_os = "linux", target_os = "macos")))]
    {
        Arc::new(hacbox_platform::NoopSystemProxyWatcher)
    }
}

fn run_readonly_sys_proxy_check(
    core_bin: &std::path::Path,
    target: &str,
) -> Option<SystemProxyCheck> {
    if !core_bin.is_file() {
        return None;
    }
    let mut cmd = std::process::Command::new(core_bin);
    cmd.arg("--check-sysproxy")
        .arg(target)
        .stdin(std::process::Stdio::null())
        .stdout(std::process::Stdio::null())
        .stderr(std::process::Stdio::null());
    #[cfg(target_os = "windows")]
    {
        use std::os::windows::process::CommandExt;
        const CREATE_NO_WINDOW: u32 = 0x0800_0000;
        cmd.creation_flags(CREATE_NO_WINDOW);
    }
    let status = cmd.status().ok()?;
    match status.code()? {
        0 => Some(SystemProxyCheck::Active),
        code if code == PROXY_CHANGED_EXIT_CODE => Some(SystemProxyCheck::External),
        code if code == PROXY_NOT_APPLIED_EXIT_CODE => Some(SystemProxyCheck::Failed),
        _ => None,
    }
}

fn generate_handoff_nonce_64() -> String {
    let nanos = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_nanos() as u64)
        .unwrap_or(0x9E37_79B9_7F4A_7C15);
    let pid = std::process::id();
    let w0 = RandomState::new().hash_one((nanos, pid, 1u8));
    let w1 = RandomState::new().hash_one((nanos.rotate_left(17), pid, 2u8));
    let w2 = RandomState::new().hash_one((nanos.rotate_left(33), pid, 3u8));
    let w3 = RandomState::new().hash_one((nanos.rotate_left(49), pid, 4u8));
    format!("{w0:016x}{w1:016x}{w2:016x}{w3:016x}")
}

fn dashboard_theme_token(theme_mode: &str) -> &'static str {
    match theme_mode.trim().to_ascii_uppercase().as_str() {
        "DARK" => "dark",
        "LIGHT" => "light",
        _ => "system",
    }
}

fn dashboard_lang_token(language: &str) -> &'static str {
    match language.trim().to_ascii_uppercase().as_str() {
        "ZH_CN" | "ZH-CN" => "zh-Hans",
        "ZH_TW" | "ZH-TW" => "zh-Hant",
        "EN" | "EN_US" | "EN-US" => "en",
        _ => "system",
    }
}

/// Spawns a short-lived (20s), single-use, IPv4-loopback HTTP handoff listener that serves the
/// sing-box API origin + secret strictly to `Origin == api_origin` presenting a matching 256-bit
/// nonce. Keeps persistent secrets out of browser URLs, OS command lines, and history logs.
fn spawn_dashboard_handoff_server(
    api_origin: String,
    secret: String,
    theme_mode: String,
    language: String,
) -> Option<(u16, String)> {
    let listener = TcpListener::bind("127.0.0.1:0").ok()?;
    let port = listener.local_addr().ok()?.port();
    let _ = listener.set_nonblocking(true);
    let nonce = generate_handoff_nonce_64();
    let expected_nonce = nonce.clone();
    let payload_body = serde_json::json!({
        "url": api_origin,
        "secret": secret,
        "theme": dashboard_theme_token(&theme_mode),
        "lang": dashboard_lang_token(&language),
    })
    .to_string();

    thread::spawn(move || {
        let deadline = Instant::now() + Duration::from_secs(20);
        while Instant::now() < deadline {
            match listener.accept() {
                Ok((mut stream, _)) => {
                    let _ = stream.set_nonblocking(false);
                    let _ = stream.set_read_timeout(Some(Duration::from_millis(800)));
                    let _ = stream.set_write_timeout(Some(Duration::from_millis(800)));
                    let mut buf = [0u8; 4096];
                    let mut n = 0usize;
                    while n < buf.len() {
                        match stream.read(&mut buf[n..]) {
                            Ok(0) => break,
                            Ok(k) => {
                                n += k;
                                if buf[..n].windows(4).any(|w| w == b"\r\n\r\n") {
                                    break;
                                }
                            }
                            Err(_) => break,
                        }
                    }
                    if n == 0 {
                        continue;
                    }
                    let req = String::from_utf8_lossy(&buf[..n]);
                    let mut lines = req.lines();
                    let first_line = lines.next().unwrap_or("");
                    let mut parts = first_line.split_whitespace();
                    let method = parts.next().unwrap_or("");
                    let target = parts.next().unwrap_or("");
                    let mut origin_hdr: Option<&str> = None;
                    for line in lines {
                        if line.trim().is_empty() {
                            break;
                        }
                        if let Some((k, v)) = line.split_once(':')
                            && k.trim().eq_ignore_ascii_case("origin")
                        {
                            origin_hdr = Some(v.trim());
                        }
                    }

                    let origin_ok =
                        origin_hdr.is_some_and(|o| o.eq_ignore_ascii_case(api_origin.as_str()));

                    if method.eq_ignore_ascii_case("OPTIONS") && origin_ok {
                        let resp = format!(
                            "HTTP/1.1 204 No Content\r\nAccess-Control-Allow-Origin: {api_origin}\r\nAccess-Control-Allow-Methods: GET, OPTIONS\r\nAccess-Control-Allow-Headers: Content-Type\r\nAccess-Control-Max-Age: 30\r\nVary: Origin\r\nConnection: close\r\n\r\n"
                        );
                        let _ = stream.write_all(resp.as_bytes());
                        let _ = stream.flush();
                        continue;
                    }

                    let expected_target = format!("/bootstrap?nonce={expected_nonce}");
                    if method.eq_ignore_ascii_case("GET") && origin_ok && target == expected_target
                    {
                        let resp = format!(
                            "HTTP/1.1 200 OK\r\nContent-Type: application/json; charset=utf-8\r\nCache-Control: no-store\r\nAccess-Control-Allow-Origin: {api_origin}\r\nVary: Origin\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{}",
                            payload_body.len(),
                            payload_body
                        );
                        let _ = stream.write_all(resp.as_bytes());
                        let _ = stream.flush();
                        break;
                    }

                    let _ = stream.write_all(
                        b"HTTP/1.1 403 Forbidden\r\nContent-Length: 0\r\nConnection: close\r\n\r\n",
                    );
                    let _ = stream.flush();
                }
                Err(err) if err.kind() == std::io::ErrorKind::WouldBlock => {
                    thread::sleep(Duration::from_millis(25));
                }
                Err(_) => break,
            }
        }
    });

    Some((port, nonce))
}

fn build_platform_autostart(services: &PlatformServices) -> Arc<dyn AutostartHost> {
    #[cfg(target_os = "linux")]
    {
        if let Ok(mgr) = hacbox_linux_runtime::XdgAutostartManager::from_env(false) {
            return Arc::new(mgr);
        }
    }
    Arc::clone(&services.autostart)
}

fn build_platform_applier() -> Option<Arc<dyn UpdateApplier>> {
    match PlatformKind::current() {
        PlatformKind::Windows => Some(Arc::new(WindowsNativeUpdateApplier::default())),
        PlatformKind::Linux => Some(Arc::new(
            hacbox_linux_runtime::LinuxUpdateApplier::from_env(),
        )),
        PlatformKind::MacOS => Some(Arc::new(hacbox_platform::macos::MacOsHost)),
    }
}

fn file_counts(response: &Value, key: &str) -> Result<(usize, usize), FileError> {
    let count = response
        .get(key)
        .and_then(Value::as_u64)
        .ok_or(FileError::Core)?;
    let skipped = response.get("skipped").and_then(Value::as_u64).unwrap_or(0);
    Ok((count as usize, skipped as usize))
}

type Latencies = HashMap<i64, i64>;
enum TestUpdate {
    Result(i64, i64),
    Flush(std::sync::mpsc::Sender<()>),
    Discard(Option<Vec<i64>>, std::sync::mpsc::Sender<()>),
    Stop,
}

struct TestBatcher {
    tx: std::sync::mpsc::SyncSender<TestUpdate>,
    worker: Mutex<Option<thread::JoinHandle<()>>>,
}

impl TestBatcher {
    fn start(mut publish: impl FnMut(Latencies) + Send + 'static) -> Self {
        use std::sync::mpsc::{RecvTimeoutError, sync_channel};
        const CAP: usize = 2048;
        let (tx, rx) = sync_channel(CAP);
        let worker = thread::Builder::new()
            .name("hacbox-latency".into())
            .spawn(move || {
                let mut pending = Latencies::new();
                let mut deadline = Instant::now();
                loop {
                    let message = if pending.is_empty() {
                        rx.recv().ok()
                    } else if pending.len() >= CAP || Instant::now() >= deadline {
                        publish(std::mem::take(&mut pending));
                        continue;
                    } else {
                        match rx.recv_timeout(deadline.saturating_duration_since(Instant::now())) {
                            Ok(value) => Some(value),
                            Err(RecvTimeoutError::Timeout) => continue,
                            Err(RecvTimeoutError::Disconnected) => None,
                        }
                    };
                    match message {
                        Some(TestUpdate::Result(id, ms)) => {
                            if pending.is_empty() {
                                deadline = Instant::now() + Duration::from_millis(64)
                            }
                            pending.insert(id, ms);
                        }
                        Some(TestUpdate::Flush(ack)) => {
                            if !pending.is_empty() {
                                publish(std::mem::take(&mut pending));
                            }
                            let _ = ack.send(());
                        }
                        Some(TestUpdate::Discard(ids, ack)) => {
                            if let Some(ids) = ids {
                                for id in ids {
                                    pending.remove(&id);
                                }
                            } else {
                                pending.clear();
                            }
                            let _ = ack.send(());
                        }
                        Some(TestUpdate::Stop) | None => {
                            if !pending.is_empty() {
                                publish(pending);
                            }
                            return;
                        }
                    }
                }
            })
            .expect("latency worker");
        Self {
            tx,
            worker: Mutex::new(Some(worker)),
        }
    }

    fn push(&self, payload: &Value) {
        if let Some(id) = payload.get("profileId").and_then(Value::as_i64) {
            let ms = payload
                .get("latencyMs")
                .and_then(Value::as_i64)
                .unwrap_or_default();
            let _ = self.tx.send(TestUpdate::Result(id, ms));
        }
    }

    // Queue the final UI update before the completion marker or authoritative snapshot.
    fn flush(&self) {
        self.sync(TestUpdate::Flush);
    }

    fn discard(&self, group_id: i64, snap: &StateSnapshot) {
        let ids = (group_id > 0).then(|| {
            snap.profiles
                .iter()
                .filter(|profile| profile.group_id == group_id)
                .map(|profile| profile.id)
                .collect()
        });
        self.sync(|ack| TestUpdate::Discard(ids, ack));
    }

    // Wait for any in-flight timer publication to enqueue its UI update first.
    fn sync(&self, command: impl FnOnce(std::sync::mpsc::Sender<()>) -> TestUpdate) {
        let (tx, rx) = std::sync::mpsc::channel();
        if self.tx.send(command(tx)).is_ok() {
            let _ = rx.recv();
        }
    }

    fn shutdown(&self) {
        if let Some(thread) = self.worker.lock().unwrap().take() {
            let _ = self.tx.send(TestUpdate::Stop);
            let _ = thread.join();
        }
    }
}
impl Drop for TestBatcher {
    fn drop(&mut self) {
        self.shutdown();
    }
}

#[cfg(target_os = "macos")]
mod macos;

#[cfg(test)]
mod tests {
    use super::*;
    use hacbox_core_client::{AppSettings, OutboundGroupSnapshot};

    #[test]
    fn tool_migration_and_profile_switch_roll_back_together() {
        use hacbox_platform::{PlatformError, read_custom_data_dir, write_custom_data_dir};
        let root = std::env::temp_dir().join(format!(
            "hacbox-migration-{}-{}",
            std::process::id(),
            SystemTime::now()
                .duration_since(UNIX_EPOCH)
                .unwrap()
                .as_nanos()
        ));
        let old = root.join("old");
        let new = root.join("new");
        for previous in [None, Some(old.as_path())] {
            write_custom_data_dir(&root, previous).unwrap();
            let target = if previous.is_none() { &new } else { &root };
            let result = switch_data_dir(&root, target, || {
                assert_ne!(read_custom_data_dir(&root).as_deref(), previous);
                Err(PlatformError::Other("tool config changed".into()))
            });
            assert!(result.is_err());
            assert_eq!(read_custom_data_dir(&root).as_deref(), previous);
        }
        switch_data_dir(&root, &new, || Ok(())).unwrap();
        assert_eq!(read_custom_data_dir(&root), Some(new));
        let file = root.join("file");
        std::fs::write(&file, b"").unwrap();
        assert!(switch_data_dir(&file, &old, || panic!("pointer write failed")).is_err());
        std::fs::remove_dir_all(root).unwrap();
    }

    #[test]
    fn migration_recovers_only_an_interrupted_connection() {
        use hacbox_platform::PlatformError;
        for state in [CoreState::Running, CoreState::Stopped, CoreState::Stopping] {
            let mut restored = false;
            let mut stopped = false;
            let result = with_migration_stop(
                state,
                || {
                    stopped = true;
                    Ok(())
                },
                || Err(PlatformError::Other("pointer write failed".into())),
                || restored = true,
            );
            assert!(result.is_err());
            assert_eq!(stopped, state != CoreState::Stopped);
            assert_eq!(restored, state == CoreState::Running);
        }
        let mut recovered = false;
        let result = with_migration_stop(
            CoreState::Running,
            || Err(PlatformError::Other("stop failed".into())),
            || panic!("must not copy or switch directories after a failed stop"),
            || recovered = true,
        );
        assert!(result.is_err() && recovered);
        with_migration_stop(
            CoreState::Running,
            || Ok(()),
            || Ok(()),
            || panic!("a successful switch relaunches the app"),
        )
        .unwrap();
    }

    fn make_snap(
        state: CoreState,
        mode: &str,
        policy_enabled: bool,
        profile_id: i64,
    ) -> StateSnapshot {
        StateSnapshot {
            settings: AppSettings {
                outbound_mode: mode.into(),
                mixed_port: 7890,
                selected_profile_id: profile_id,
                policy_groups_enabled: Some(policy_enabled),
                ..Default::default()
            },
            status: CoreStatus {
                state,
                active_profile_id: if state == CoreState::Running {
                    profile_id
                } else {
                    0
                },
                ..Default::default()
            },
            runtime_groups: if policy_enabled {
                Some(vec![OutboundGroupSnapshot {
                    tag: "Proxy".into(),
                    group_type: "selector".into(),
                    selected: "JP-01".into(),
                    resolved: "JP-01".into(),
                    selectable: true,
                    all: vec!["JP-01".into(), "SG-01".into(), "DIRECT".into()],
                    ..Default::default()
                }])
            } else {
                None
            },
            ..Default::default()
        }
    }

    #[test]
    fn stale_gui_reply_cannot_reverse_newer_agent_proxy_state() {
        let order = SnapshotPublication::default();
        let mut earlier = make_snap(CoreState::Running, "RULE", false, 1);
        earlier.server_instance_id = Some("first".into());
        earlier.snapshot_revision = Some(5);
        earlier.settings.system_proxy_enabled = true;
        let mut agent_change = earlier.clone();
        agent_change.snapshot_revision = Some(6);
        agent_change.settings.system_proxy_enabled = false;

        let mut proxy_states = vec![];
        for snap in [&agent_change, &earlier] {
            order.publish(extract_snapshot_meta(Some(snap)), || {
                assert!(order.0.try_lock().is_err());
                proxy_states.push(snap.settings.system_proxy_enabled);
            });
        }
        assert_eq!(proxy_states, [false]);
        let mut status = earlier.status.clone();
        status.server_instance_id = earlier.server_instance_id.clone();
        status.status_revision = Some(7);
        assert!(order.publish(extract_status_meta(Some(&status)), || {}));
        assert!(
            !order.publish(extract_snapshot_meta(Some(&agent_change)), || panic!(
                "late RPC"
            ))
        );
        order.reconnect(|| {});
        let mut replacement = earlier.clone();
        replacement.server_instance_id = Some("replacement".into());
        replacement.snapshot_revision = Some(1);
        assert!(order.publish(extract_snapshot_meta(Some(&replacement)), || {}));
        assert!(
            !order.publish(extract_status_meta(Some(&status)), || panic!(
                "retired core"
            ))
        );
    }

    fn make_egress(ip: &str, cc: &str, is_direct: bool) -> EgressIpInfo {
        EgressIpInfo {
            ip: ip.into(),
            country_code: cc.into(),
            is_direct,
            ..Default::default()
        }
    }

    #[test]
    fn smart_changes_the_exit_cache_identity() {
        let mut snap = make_snap(CoreState::Running, "RULE", false, 1);
        let ordinary = resolve_egress_route(&snap, "");
        snap.settings.smart_mode.active = true;
        snap.settings.smart_mode.active_group_id = 42;
        snap.runtime_groups = Some(vec![OutboundGroupSnapshot {
            group_type: "smart".into(),
            tag: "proxy".into(),
            resolved: "node_1".into(),
            ..Default::default()
        }]);
        let first = resolve_egress_route(&snap, "");
        assert_ne!(ordinary.route_sig, first.route_sig);
        snap.runtime_groups.as_mut().unwrap()[0].resolved = "node_2".into();
        assert_ne!(resolve_egress_route(&snap, "").route_sig, first.route_sig);
        let legacy: AppSettings = serde_json::from_str(r#"{"smartMode":null}"#).unwrap();
        assert_eq!(legacy.smart_mode, Default::default());
    }

    #[test]
    fn probe_retry_survives_dedup_but_cannot_replace_a_new_request() {
        let mut core = EgressProbeCore::new(true, true);
        let now = Instant::now();
        let snap = make_snap(CoreState::Running, "RULE", false, 1);
        core.prepare_scheduled_probe(1, &snap, false, now);
        core.prepare_scheduled_probe(2, &snap, false, now);
        let key = core.in_flight_probe_key.clone().unwrap();
        assert!(core.record_failure(&key, "offline".into(), 0).is_some());
        let scheduled = AtomicU64::new(2);
        assert_eq!(core.reserve_retry(1, &scheduled), Some(3));
        assert_eq!(core.reserve_retry(1, &scheduled), None);
        core.prepare_scheduled_probe(3, &snap, true, now);
        assert_eq!(core.reserve_retry(1, &scheduled), None);
        core.dashboard_visible = false;
        assert_eq!(core.reserve_retry(3, &scheduled), None);
        assert!(core.pending_resync);
    }

    #[test]
    fn probe_dedup_keeps_owner_and_late_ui_callbacks_cannot_cancel_newer_probe() {
        let mut core = EgressProbeCore::new(true, true);
        let now = Instant::now();
        let snap = make_snap(CoreState::Running, "RULE", false, 1);
        assert!(matches!(
            core.prepare_scheduled_probe(1, &snap, false, now),
            EgressPrepareOutcome::Run { .. }
        ));
        assert!(matches!(
            core.prepare_scheduled_probe(2, &snap, false, now),
            EgressPrepareOutcome::SkipAlreadyFresh
        ));
        assert_eq!(core.active_probe_seq, 1);
        core.prepare_scheduled_probe(3, &snap, true, now);
        assert_eq!(core.active_probe_seq, 3);
        let mut st = crate::app_state::HacAppState::default();
        assert!(st.begin_egress_probe(3));
        st.egress_loading = true;
        st.egress_has_probed = true;
        st.defer_egress_probe(1);
        assert!(st.egress_loading);
        assert!(!st.begin_egress_probe(2));
        st.defer_egress_probe(4);
        assert!(!st.egress_loading && !st.egress_has_probed);
        st.settings.outbound_mode = "DIRECT".into();
        st.settings.system_proxy_enabled = true;
        assert_ne!(
            crate::pages::core_pages::intake_summary_label(&st, st.strings()),
            st.strings().mode_direct
        );
    }

    #[test]
    fn egress_scheduler_startup_stopped_and_rapid_transitions() {
        let now = Instant::now();
        let mut core = EgressProbeCore::new(true, true);

        // 1. Frame-0 STOPPED snapshot triggers immediate direct probe with empty outboundTag.
        let stopped = make_snap(CoreState::Stopped, "RULE", false, 1);
        let t0 = core
            .on_snapshot(&stopped)
            .expect("startup snapshot must trigger immediate probe");
        assert_eq!(t0.delay_ms, 0);
        assert!(!t0.force);
        let desc = resolve_egress_route(&stopped, "");
        assert_eq!(desc.target_group_tag, "");
        assert!(desc.expected_direct);

        match core.prepare_probe(&stopped, false, now) {
            EgressPrepareOutcome::Run {
                probe_key,
                target_group_tag,
                expected_direct,
                ..
            } => {
                assert_eq!(target_group_tag, "");
                assert!(expected_direct);
                core.record_success(&probe_key, make_egress("192.0.2.1", "CN", true), now);
            }
            other => panic!("expected Run on startup, got {other:?}"),
        }

        // 2. Starting is transitional -> ignored; Running triggers 80ms + path_flipped clears IP.
        let starting = make_snap(CoreState::Starting, "RULE", false, 1);
        assert!(core.on_snapshot(&starting).is_none());

        let running = make_snap(CoreState::Running, "RULE", false, 1);
        let t_run = core
            .on_snapshot(&running)
            .expect("Running must trigger 80ms probe");
        assert_eq!(t_run.delay_ms, 80);
        match core.prepare_probe(&running, false, now) {
            EgressPrepareOutcome::Run {
                probe_key,
                target_group_tag,
                expected_direct,
                clear_stale_ip,
                ..
            } => {
                assert_eq!(target_group_tag, "");
                assert!(!expected_direct);
                assert!(clear_stale_ip, "direct->proxy flip must clear stale IP");
                // Result from a stale direct probe must be rejected while running proxy.
                assert!(!core.accepts_probe(
                    Some(&running),
                    &probe_key,
                    &make_egress("192.0.2.1", "CN", true)
                ));
                assert!(core.accepts_probe(
                    Some(&running),
                    &probe_key,
                    &make_egress("198.51.100.2", "JP", false)
                ));
                core.record_success(&probe_key, make_egress("198.51.100.2", "JP", false), now);
            }
            other => panic!("expected Run on Running, got {other:?}"),
        }

        // 3. Stopped triggers 120ms + path_flipped clears stale proxy IP.
        let t_stop = core
            .on_snapshot(&stopped)
            .expect("Stopped must trigger 120ms probe");
        assert_eq!(t_stop.delay_ms, 120);
        match core.prepare_probe(&stopped, false, now) {
            EgressPrepareOutcome::Run {
                expected_direct,
                clear_stale_ip,
                ..
            } => {
                assert!(expected_direct);
                assert!(clear_stale_ip);
            }
            other => panic!("expected Run on Stopped, got {other:?}"),
        }
    }

    #[test]
    fn egress_scheduler_policy_group_tag_deferral_backoff_and_cache() {
        let t0 = Instant::now();
        let mut core = EgressProbeCore::new(true, true);
        let policy_run = make_snap(CoreState::Running, "RULE", true, 1);
        let _ = core.on_snapshot(&policy_run);

        let desc = resolve_egress_route(&policy_run, "");
        assert_eq!(desc.target_group_tag, "Proxy");
        assert!(!desc.expected_direct);

        let pol_trig = core
            .on_policy_select(&policy_run, "Proxy")
            .expect("policy group switch must schedule 220ms probe");
        assert!(pol_trig.force);
        assert_eq!(pol_trig.delay_ms, 220);

        // Foreground + Dashboard failure schedules [15s, 45s] then stops.
        assert_eq!(
            core.record_failure("k", "timeout".into(), 0),
            Some((15_000, 1))
        );
        assert_eq!(
            core.record_failure("k", "timeout".into(), 1),
            Some((45_000, 2))
        );
        assert_eq!(core.record_failure("k", "timeout".into(), 2), None);

        // Off-Dashboard failure schedules 0 backoff timers and marks pending_resync.
        assert!(core.on_dashboard_visibility_changed(false, t0).is_none());
        assert_eq!(core.record_failure("k", "timeout".into(), 0), None);
        assert!(core.pending_resync);
        match core.prepare_probe(&policy_run, false, t0) {
            EgressPrepareOutcome::Deferred { .. } => {}
            other => panic!("expected Deferred off-dashboard, got {other:?}"),
        }

        // Returning to Dashboard immediately probes with delay_ms = 0.
        let back = core
            .on_dashboard_visibility_changed(true, t0)
            .expect("returning to dashboard must resync");
        assert_eq!(back.delay_ms, 0);

        // LRU cache bounded at 32 entries and cleared on host network change.
        for i in 0..(MAX_EGRESS_CACHE_ENTRIES + 8) {
            core.record_success(
                &format!("key-{i}"),
                make_egress("8.8.8.8", "US", false),
                t0 + Duration::from_millis(i as u64),
            );
        }
        assert_eq!(core.cache_len(), MAX_EGRESS_CACHE_ENTRIES);
        let net_trig = core
            .on_host_network_changed()
            .expect("fg+dashboard host network change schedules 600ms");
        assert_eq!(net_trig.delay_ms, 600);
        assert_eq!(core.cache_len(), 0);
    }

    #[test]
    fn egress_connect_coalesces_core_status_with_accompanying_snapshot() {
        let now = Instant::now();
        let mut core = EgressProbeCore::new(true, true);

        let stopped = make_snap(CoreState::Stopped, "RULE", false, 1);
        assert!(core.on_snapshot(&stopped).is_some());
        if let EgressPrepareOutcome::Run { probe_key, .. } =
            core.prepare_scheduled_probe(1, &stopped, false, now)
        {
            core.record_success(&probe_key, make_egress("192.0.2.1", "CN", true), now);
        }

        // CoreState(Running) arrives first and schedules Probe #1 (delay=80ms).
        let running = make_snap(CoreState::Running, "RULE", false, 1);
        let t1 = core
            .on_core_status(&running.status)
            .expect("CoreState(Running) must schedule Probe #1");
        assert_eq!(t1.delay_ms, 80);
        let route_epoch_before = core.route_epoch;

        // Accompanying StateSnapshot arrives before Probe #1 fires -> MUST coalesce without
        // bumping route_epoch or scheduling Probe #2!
        assert!(
            core.on_snapshot(&running).is_none(),
            "accompanying StateSnapshot must not cancel Probe #1"
        );
        assert_eq!(core.route_epoch, route_epoch_before);

        // Probe #1 runs against the already-hydrated snapshot and succeeds cleanly.
        match core.prepare_scheduled_probe(2, &running, false, now) {
            EgressPrepareOutcome::Run {
                probe_key,
                expected_direct,
                clear_stale_ip,
                ..
            } => {
                assert!(!expected_direct);
                assert!(clear_stale_ip);
                assert!(core.accepts_probe(
                    Some(&running),
                    &probe_key,
                    &make_egress("198.51.100.2", "JP", false)
                ));
                core.record_success(&probe_key, make_egress("198.51.100.2", "JP", false), now);
            }
            other => panic!("expected Run for Probe #1, got {other:?}"),
        }

        // A real subsequent route change (node switch p1 -> p2) still bumps route_epoch.
        let switched = make_snap(CoreState::Running, "RULE", false, 2);
        let t_sw = core
            .on_snapshot(&switched)
            .expect("subsequent node switch must re-probe");
        assert_eq!(t_sw.delay_ms, 120);
        assert_eq!(core.route_epoch, route_epoch_before + 1);
    }

    #[test]
    fn egress_smart_cold_start_coalesces_in_flight_leaf_shifts_and_schedules_followup() {
        let now = Instant::now();
        let mut core = EgressProbeCore::new(true, true);

        let make_smart_snap = |leaf: &str| {
            let mut s = make_snap(CoreState::Running, "RULE", false, 1);
            s.settings.smart_mode.enabled = true;
            s.settings.smart_mode.active = true;
            s.settings.smart_mode.active_group_id = 1;
            s.runtime_groups = Some(vec![OutboundGroupSnapshot {
                tag: "proxy".into(),
                group_type: "smart".into(),
                selected: leaf.into(),
                resolved: leaf.into(),
                ..Default::default()
            }]);
            s
        };

        let stopped = make_snap(CoreState::Stopped, "RULE", false, 1);
        let _ = core.on_snapshot(&stopped);
        let snap1 = make_smart_snap("node_1");
        assert!(core.on_core_status(&snap1.status).is_some());
        assert!(core.on_snapshot(&snap1).is_none());

        // Probe #1 starts for node_1.
        let probe1_key = match core.prepare_scheduled_probe(2, &snap1, false, now) {
            EgressPrepareOutcome::Run { probe_key, .. } => probe_key,
            other => panic!("expected Run for Smart Probe #1, got {other:?}"),
        };
        let route_epoch_during_flight = core.route_epoch;

        // Smart shifts leaf twice during initial batches (node_1 -> node_5 -> node_9).
        // Neither shift may cancel Probe #1 or bump route_epoch mid-flight!
        let snap2 = make_smart_snap("node_5");
        let snap3 = make_smart_snap("node_9");
        assert!(core.on_snapshot(&snap2).is_none());
        assert!(core.on_snapshot(&snap3).is_none());
        assert_eq!(core.route_epoch, route_epoch_during_flight);

        // Probe #1 finishes with valid proxy egress IP -> MUST be accepted immediately,
        // and schedules a quiet 400ms follow-up for node_9 without clearing the displayed IP.
        let info1 = make_egress("198.51.100.10", "HK", false);
        assert!(
            core.accepts_probe(Some(&snap3), &probe1_key, &info1),
            "in-flight Smart probe must not be discarded on leaf drift"
        );
        core.record_success(&probe1_key, info1, now);
        let followup = core
            .take_deferred_smart_followup(Some(&snap3), &probe1_key, true)
            .expect("must schedule follow-up after Smart leaf drifted mid-flight");
        assert_eq!(followup.delay_ms, 400);
        assert!(!followup.force);

        match core.prepare_scheduled_probe(3, &snap3, false, now) {
            EgressPrepareOutcome::Run {
                clear_stale_ip,
                expected_direct,
                ..
            } => {
                assert!(!expected_direct);
                assert!(
                    !clear_stale_ip,
                    "Smart follow-up refresh must keep current proxy IP visible"
                );
            }
            other => panic!("expected Run for Smart follow-up, got {other:?}"),
        }
    }

    #[test]
    fn push_toast_auto_dismiss_and_eager_page_navigation_commands() {
        let (tx, rx) = std::sync::mpsc::channel();
        let mut st = HacAppState::new(
            CommandBus::new(tx),
            LaunchOptions::default(),
            "0.3.0".into(),
            String::new(),
        );

        let id1 = st.push_toast(ToastTone::Info, "info");
        let id2 = st.push_toast(ToastTone::Error, "err");
        assert_eq!(st.toasts.items().len(), 2);

        let c1 = rx.try_recv().expect("info toast must schedule dismiss");
        let c2 = rx.try_recv().expect("error toast must schedule dismiss");
        assert!(matches!(
            c1,
            AppCommand::ScheduleToastDismiss { id, delay_ms: 3_500 } if id == id1
        ));
        assert!(matches!(
            c2,
            AppCommand::ScheduleToastDismiss { id, delay_ms: 5_000 } if id == id2
        ));

        st.dismiss_toast(id1);
        assert_eq!(st.toasts.items().len(), 1);
        assert_eq!(st.toasts.items()[0].id, id2);
        st.dismiss_toast(id1); // idempotent
        assert_eq!(st.toasts.items().len(), 1);

        // Navigating to WinBridge eagerly dispatches DashboardVisibilityChanged(false) +
        // RefreshInstalledApps + RefreshRunningProcesses + RefreshAppBundles.
        st.hovered_bundle_id = Some("git".into());
        st.navigate(NavPage::WinBridge);
        assert!(st.hovered_bundle_id.is_none());
        let cmds: Vec<AppCommand> = rx.try_iter().collect();
        assert!(
            cmds.iter()
                .any(|c| matches!(c, AppCommand::DashboardVisibilityChanged(false)))
        );
        assert!(
            cmds.iter()
                .any(|c| matches!(c, AppCommand::RefreshInstalledApps { force: false }))
        );
        assert!(
            cmds.iter()
                .any(|c| matches!(c, AppCommand::RefreshRunningProcesses))
        );
        assert!(cmds.iter().any(
            |c| matches!(c, AppCommand::RefreshAppBundles { scope, .. } if scope == "win_bridge")
        ));
    }

    #[test]
    fn dashboard_handoff_server_enforces_origin_nonce_and_single_use() {
        use std::net::TcpStream;

        fn send_raw_http(port: u16, req: &str) -> std::io::Result<String> {
            let mut stream = TcpStream::connect(("127.0.0.1", port))?;
            stream.set_read_timeout(Some(Duration::from_secs(2)))?;
            stream.set_write_timeout(Some(Duration::from_secs(2)))?;
            stream.write_all(req.as_bytes())?;
            stream.flush()?;
            let mut out = String::new();
            let _ = stream.read_to_string(&mut out);
            Ok(out)
        }

        let origin = "http://127.0.0.1:9091";
        let secret = "top-secret-123456";
        let (port, nonce) = spawn_dashboard_handoff_server(
            origin.into(),
            secret.into(),
            "DARK".into(),
            "ZH_CN".into(),
        )
        .expect("loopback handoff listener must bind");
        assert_eq!(nonce.len(), 64);

        // 1. Wrong Origin -> 403 Forbidden, zero secret leakage.
        let bad_origin = send_raw_http(
            port,
            &format!(
                "GET /bootstrap?nonce={nonce} HTTP/1.1\r\nHost: 127.0.0.1:{port}\r\nOrigin: http://evil.example\r\nConnection: close\r\n\r\n"
            ),
        )
        .expect("wrong-origin request must reach server");
        assert!(bad_origin.starts_with("HTTP/1.1 403 Forbidden"));
        assert!(!bad_origin.contains(secret));

        // 2. Right Origin + wrong nonce -> 403 Forbidden, zero secret leakage.
        let bad_nonce = send_raw_http(
            port,
            &format!(
                "GET /bootstrap?nonce=deadbeef HTTP/1.1\r\nHost: 127.0.0.1:{port}\r\nOrigin: {origin}\r\nConnection: close\r\n\r\n"
            ),
        )
        .expect("wrong-nonce request must reach server");
        assert!(bad_nonce.starts_with("HTTP/1.1 403 Forbidden"));
        assert!(!bad_nonce.contains(secret));

        // 3. CORS preflight OPTIONS with matching Origin -> 204 No Content without consuming nonce.
        let preflight = send_raw_http(
            port,
            &format!(
                "OPTIONS /bootstrap?nonce={nonce} HTTP/1.1\r\nHost: 127.0.0.1:{port}\r\nOrigin: {origin}\r\nConnection: close\r\n\r\n"
            ),
        )
        .expect("preflight OPTIONS must succeed");
        assert!(preflight.starts_with("HTTP/1.1 204 No Content"));
        assert!(preflight.contains(&format!("Access-Control-Allow-Origin: {origin}")));

        // 4. Valid GET with matching Origin + nonce -> 200 OK JSON payload + no-store.
        let ok_resp = send_raw_http(
            port,
            &format!(
                "GET /bootstrap?nonce={nonce} HTTP/1.1\r\nHost: 127.0.0.1:{port}\r\nOrigin: {origin}\r\nConnection: close\r\n\r\n"
            ),
        )
        .expect("valid GET must succeed");
        assert!(ok_resp.starts_with("HTTP/1.1 200 OK"));
        assert!(ok_resp.contains("Cache-Control: no-store"));
        assert!(ok_resp.contains(&format!("Access-Control-Allow-Origin: {origin}")));
        let body = ok_resp
            .split_once("\r\n\r\n")
            .map(|(_, b)| b)
            .expect("HTTP response must include body");
        let parsed: serde_json::Value =
            serde_json::from_str(body).expect("handoff body must be valid JSON");
        assert_eq!(parsed["url"], origin);
        assert_eq!(parsed["secret"], secret);
        assert_eq!(parsed["theme"], "dark");
        assert_eq!(parsed["lang"], "zh-Hans");

        // 5. Listener shuts down immediately after single successful exchange (single-use).
        let mut closed = false;
        for _ in 0..20 {
            if TcpStream::connect(("127.0.0.1", port)).is_err() {
                closed = true;
                break;
            }
            thread::sleep(Duration::from_millis(15));
        }
        assert!(
            closed,
            "handoff listener must close immediately after serving one valid bootstrap"
        );
    }
    #[test]
    fn url_test_clear_drops_old_results_only_for_the_cleared_group() {
        let shown = Arc::new(Mutex::new(Latencies::new()));
        let ui = Arc::clone(&shown);
        let batch = TestBatcher::start(move |updates| ui.lock().unwrap().extend(updates));
        let order = SnapshotPublication::default();
        let mut snap = make_snap(CoreState::Stopped, "RULE", false, 1);
        snap.snapshot_revision = Some(8);
        snap.profiles = [(1, 10), (2, 20)]
            .into_iter()
            .map(|(id, group_id)| hacbox_core_client::ProxyProfile {
                id,
                group_id,
                latency_ms: -1,
                ..Default::default()
            })
            .collect();
        batch.push(&serde_json::json!({"profileId":1,"latencyMs":13}));
        batch.push(&serde_json::json!({"profileId":2,"latencyMs":23}));
        assert!(order.publish_latency_clear(snap.clone(), 10, &batch, |_| {
            shown.lock().unwrap().remove(&1);
        }));
        batch.flush();
        assert_eq!(*shown.lock().unwrap(), Latencies::from([(2, 23)]));

        batch.push(&serde_json::json!({"profileId":1,"latencyMs":17}));
        batch.push(&serde_json::json!({"profileId":2,"latencyMs":29}));
        snap.snapshot_revision = Some(9);
        assert!(order.publish_latency_clear(snap.clone(), 0, &batch, |_| {
            shown.lock().unwrap().clear();
        }));
        batch.flush();
        assert!(shown.lock().unwrap().is_empty());

        // A late clear response cannot erase results after a newer StateSync.
        batch.push(&serde_json::json!({"profileId":1,"latencyMs":19}));
        snap.snapshot_revision = Some(8);
        assert!(!order.publish_latency_clear(snap, 10, &batch, |_| panic!("stale clear applied")));
        batch.flush();
        assert_eq!(*shown.lock().unwrap(), Latencies::from([(1, 19)]));
    }

    #[test]
    fn url_test_batches_coalesce_flush_and_join() {
        let (tx, rx) = std::sync::mpsc::channel();
        let batch = TestBatcher::start(move |pending| tx.send(pending).unwrap());
        for id in 1..=1500 {
            batch.push(&serde_json::json!({"profileId":id,"latencyMs":10}));
        }
        batch.push(&serde_json::json!({"profileId":1,"latencyMs":17}));
        batch.flush();
        let updates: Vec<_> = rx.try_iter().collect();
        assert!(updates.len() < 10);
        let combined: Latencies = updates.into_iter().flatten().collect();
        assert_eq!(combined.len(), 1500);
        assert_eq!(combined[&1], 17);
        batch.push(&serde_json::json!({"profileId":2,"latencyMs":29}));
        assert_eq!(rx.recv_timeout(Duration::from_secs(2)).unwrap()[&2], 29);
        batch.push(&serde_json::json!({"profileId":3,"latencyMs":0}));
        batch.shutdown();
        assert_eq!(rx.recv().unwrap()[&3], 0);
        assert!(rx.recv().is_err());
    }

    #[test]
    fn failed_autostart_migration_retries_only_until_committed() {
        use hacbox_platform::{PlatformError, PlatformResult};
        #[derive(Default)]
        struct Mock(AtomicUsize);
        impl AutostartHost for Mock {
            fn is_enabled(&self) -> PlatformResult<bool> {
                Ok(true)
            }
            fn set_enabled(&self, _: bool) -> PlatformResult<bool> {
                if self.0.fetch_add(1, Ordering::Relaxed) == 0 {
                    Err(PlatformError::Other("legacy delete failed".into()))
                } else {
                    Ok(true)
                }
            }
        }
        let host = Mock::default();
        let mut sync = AutostartSync::default();
        let now = Instant::now();
        let (_, Some(delay)) = sync.sync(&host, true, now).unwrap_err() else {
            panic!("no retry")
        };
        assert_eq!(sync.synced, None);
        assert_eq!(sync.sync(&host, true, now).unwrap(), None);
        assert_eq!(sync.sync(&host, true, now + delay).unwrap(), Some(true));
        assert_eq!(sync.sync(&host, true, now + delay).unwrap(), None);
        assert_eq!(host.0.load(Ordering::Relaxed), 2);
    }

    #[test]
    fn failed_reconnect_retains_intent_across_retries_and_honors_cancel() {
        let mut recovery = ServiceRecovery::default();
        assert!(recovery.begin(Some(true)));
        assert!(!recovery.begin(Some(false)));
        recovery.finish(false);
        assert!(recovery.begin(None)); // Stale flag cleared by the first reconnect.
        assert_eq!(recovery.resume, Some(true));
        recovery.finish(false); // state/get failure
        assert!(recovery.begin(Some(false)));
        assert_eq!(recovery.resume, Some(true));
        recovery.finish(true);
        assert_eq!(recovery.resume, None);
        assert!(recovery.begin(Some(true)));
        recovery.cancel();
        assert_eq!(recovery.resume, None);
        recovery.finish(false);
        assert_eq!(recovery.resume, None);
    }

    #[test]
    fn startup_and_stale_service_autoconnect_honor_direct_mode_and_service_transport() {
        let mut direct_empty = make_snap(CoreState::Stopped, "DIRECT", false, 0);
        direct_empty.settings.auto_connect = true;
        direct_empty.profiles.clear();
        assert!(
            should_startup_autoconnect(false, &direct_empty, false),
            "DIRECT mode with 0 profiles must allow startup auto-connect"
        );
        assert!(
            !should_startup_autoconnect(false, &direct_empty, true),
            "stale service skip must pause startup auto-connect even in DIRECT mode"
        );

        let mut rule_empty = make_snap(CoreState::Stopped, "RULE", false, 0);
        rule_empty.settings.auto_connect = true;
        rule_empty.profiles.clear();
        assert!(
            !should_startup_autoconnect(false, &rule_empty, false),
            "RULE mode with 0 profiles must not auto-connect"
        );

        let mut rule_with_node = rule_empty.clone();
        rule_with_node
            .profiles
            .push(hacbox_core_client::ProxyProfile {
                id: 1,
                group_id: 1,
                ..Default::default()
            });
        assert!(should_startup_autoconnect(false, &rule_with_node, false));
        let shutdown = AtomicBool::new(false);
        let never_start = |_| panic!("must not start a non-ready service");
        assert!(
            ServiceRecovery::restore(
                1,
                true,
                &shutdown,
                |_| Err("state unavailable".into()),
                never_start
            )
            .is_err()
        );
        assert!(
            ServiceRecovery::restore(
                1,
                true,
                &shutdown,
                |_| Ok(rule_with_node.clone()),
                never_start
            )
            .is_err()
        );
        for mut snap in [rule_with_node, direct_empty] {
            snap.privilege.service_running = true;
            snap.privilege.tun_ready = true;
            let read = |id| {
                assert_eq!(id, 42);
                Ok(snap.clone())
            };
            assert!(ServiceRecovery::restore(42, false, &shutdown, read, never_start).is_ok());
            let running = ServiceRecovery::restore(42, true, &shutdown, read, |id| {
                assert_eq!(id, 42);
                let mut started = snap.clone();
                started.status.state = CoreState::Running;
                Ok(started)
            })
            .unwrap();
            assert_eq!(running.status.state, CoreState::Running);
            assert!(
                ServiceRecovery::restore(42, true, &shutdown, |_| Ok(running), never_start).is_ok()
            );
            shutdown.store(true, Ordering::Release);
            assert!(ServiceRecovery::restore(42, true, &shutdown, read, never_start).is_ok());
            shutdown.store(false, Ordering::Release);
            snap.settings.auto_connect = false;
            assert!(
                ServiceRecovery::restore(42, true, &shutdown, |_| Ok(snap), never_start).is_ok()
            );
        }
    }

    #[test]
    fn stale_service_prompt_defers_while_another_modal_is_open_and_clears_on_service_mode() {
        let (tx, _rx) = std::sync::mpsc::channel();
        let mut st = crate::app_state::HacAppState::new(
            CommandBus::new(tx),
            crate::app_state::LaunchOptions::default(),
            "0.3.0".into(),
            String::new(),
        );
        st.core_mode = CoreTransportMode::Stdio;
        st.modal = crate::app_state::ActiveModal::Onboarding;

        // Another modal is open -> defer instead of dropping.
        st.queue_stale_service_prompt(true);
        assert!(matches!(
            st.modal,
            crate::app_state::ActiveModal::Onboarding
        ));
        assert_eq!(st.pending_stale_service_prompt, Some(true));

        // Closing Onboarding surfaces the deferred stale-service PrivilegePrompt.
        st.close_modal();
        assert!(matches!(
            st.modal,
            crate::app_state::ActiveModal::PrivilegePrompt {
                for_winbridge: true
            }
        ));
        assert_eq!(st.pending_stale_service_prompt, None);

        // If core reconnects to Service before close_modal, queued prompt is dropped.
        st.modal = crate::app_state::ActiveModal::StartupUpdate;
        st.queue_stale_service_prompt(false);
        assert_eq!(st.pending_stale_service_prompt, Some(false));
        st.core_mode = CoreTransportMode::Service;
        st.close_modal();
        assert!(matches!(st.modal, crate::app_state::ActiveModal::None));

        // state/get can fail even after Service transport was established.
        st.modal = ActiveModal::Onboarding;
        st.queue_service_retry();
        assert!(st.pending_service_retry);
        st.close_modal();
        assert!(matches!(st.modal, ActiveModal::ServiceRecovery));
        st.close_modal();
        assert!(matches!(
            _rx.try_recv(),
            Ok(AppCommand::CancelServiceRecovery)
        ));
    }
}
