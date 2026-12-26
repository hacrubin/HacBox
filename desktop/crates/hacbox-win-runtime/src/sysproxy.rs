use std::collections::VecDeque;
use std::path::{Path, PathBuf};
use std::process::{Child, Command, Stdio};
use std::sync::{Arc, Condvar, Mutex};
use std::thread;
use std::time::{Duration, Instant};

use hacbox_core_client::{CoreState, CoreStatus, StateSnapshot};
use hacbox_platform::{SystemProxyCheckState, SystemProxyHost};

use crate::bypass::extract_direct_bypass_arg;

pub const VERIFY_DELAY_MS: u64 = 2_500;
pub const RETRY_DELAYS_MS: [u64; 2] = [1_000, 3_000];
pub const PROXY_CHANGED_EXIT_CODE: i32 = 3;
pub const PROXY_NOT_APPLIED_EXIT_CODE: i32 = 5;
pub const PROXY_RECOVERY_DEFERRED_EXIT_CODE: i32 = 6;

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ProxyTarget {
    pub target: Option<String>,
    pub bypass: String,
    pub key: Option<String>,
}

impl ProxyTarget {
    pub fn off() -> Self {
        Self {
            target: None,
            bypass: String::new(),
            key: None,
        }
    }

    pub fn from_snapshot(snap: &StateSnapshot) -> Self {
        let port = if snap.status.mixed_port > 0 {
            snap.status.mixed_port
        } else {
            snap.settings.mixed_port
        };
        if snap.status.state != CoreState::Running
            || !snap.settings.system_proxy_enabled
            || port == 0
        {
            return Self::off();
        }
        let target = format!("127.0.0.1:{port}");
        let bypass = extract_direct_bypass_arg(snap);
        let key = format!("{target}|{bypass}");
        Self {
            target: Some(target),
            bypass,
            key: Some(key),
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
struct DesiredEntry {
    id: u64,
    proxy: ProxyTarget,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct HelperError {
    pub code: Option<i32>,
    pub message: String,
}

impl HelperError {
    pub fn exit_code(code: i32) -> Self {
        Self {
            code: Some(code),
            message: format!("helper exited with code {code}"),
        }
    }

    pub fn other(msg: impl Into<String>) -> Self {
        Self {
            code: None,
            message: msg.into(),
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum SysProxyCommand {
    StartAsyncHelper { run_id: u64, args: Vec<String> },
    KillActiveHelper { run_id: u64 },
    ScheduleTimer { timer_id: u64, delay_ms: u64 },
    CancelTimer { timer_id: u64 },
    ExecSyncHelper { args: Vec<String> },
    ReportCheck(SystemProxyCheckState),
}

#[derive(Debug, Clone)]
struct QueuedTask {
    desired: DesiredEntry,
    restore: bool,
    attempt: usize,
    verify: bool,
    allow_stale_recovery: bool,
    disabled_port_target: Option<String>,
}

#[derive(Debug, Clone)]
enum ActivePhase {
    SetTarget {
        target: String,
    },
    ClearTargets {
        remaining: VecDeque<String>,
        current: String,
    },
    RecoveryDisablePort,
    RecoveryRecoverStale,
}

#[derive(Debug, Clone)]
struct ActiveRun {
    run_id: u64,
    task: QueuedTask,
    phase: ActivePhase,
    report_off_after_recovery: bool,
}

/// Sans-IO deterministic state machine faithfully mirroring `desktop/src/main/sysproxy.ts`'s
/// `UserSessionSysProxy`, preserving every Windows reliability fix and edge case.
pub struct SysProxyEngine {
    enabled_on_platform: bool,
    data_dir: Option<String>,
    next_desired_id: u64,
    next_run_id: u64,
    next_timer_id: u64,

    desired: Option<DesiredEntry>,
    before_restart: Option<DesiredEntry>,
    check: SystemProxyCheckState,
    owned_target: Option<String>,
    uncertain_targets: Vec<String>,
    disabled_port_candidate: Option<String>,
    inflight_target: Option<String>,
    inflight_recovery: bool,
    provisional_recovery: bool,
    stale_recovery_checked: bool,
    stale_recovery_pending: bool,
    recovery_attempts: usize,
    shutting_down: bool,

    queue: VecDeque<QueuedTask>,
    active: Option<ActiveRun>,
    scheduled_timer: Option<(u64, QueuedTask)>,
}

impl SysProxyEngine {
    pub fn new(enabled_on_platform: bool, data_dir: Option<String>) -> Self {
        Self {
            enabled_on_platform,
            data_dir: data_dir
                .map(|s| s.trim().to_string())
                .filter(|s| !s.is_empty()),
            next_desired_id: 1,
            next_run_id: 1,
            next_timer_id: 1,
            desired: None,
            before_restart: None,
            check: SystemProxyCheckState::Off,
            owned_target: None,
            uncertain_targets: Vec::new(),
            disabled_port_candidate: None,
            inflight_target: None,
            inflight_recovery: false,
            provisional_recovery: false,
            stale_recovery_checked: false,
            stale_recovery_pending: false,
            recovery_attempts: 0,
            shutting_down: false,
            queue: VecDeque::new(),
            active: None,
            scheduled_timer: None,
        }
    }

    pub fn state(&self) -> SystemProxyCheckState {
        self.check
    }

    pub fn is_idle(&self) -> bool {
        self.active.is_none() && self.queue.is_empty()
    }

    pub fn has_pending_timer(&self) -> bool {
        self.scheduled_timer.is_some()
    }

    fn alloc_desired(&mut self, proxy: ProxyTarget) -> DesiredEntry {
        let id = self.next_desired_id;
        self.next_desired_id += 1;
        DesiredEntry { id, proxy }
    }

    fn report(&mut self, next: SystemProxyCheckState, cmds: &mut Vec<SysProxyCommand>) {
        if self.check == next || self.shutting_down {
            return;
        }
        self.check = next;
        cmds.push(SysProxyCommand::ReportCheck(next));
    }

    fn with_data_dir(&self, mut args: Vec<String>) -> Vec<String> {
        if let Some(dir) = &self.data_dir {
            args.push("--data-dir".to_string());
            args.push(dir.clone());
        }
        args
    }

    fn clear_args(&self, endpoint: &str) -> Vec<String> {
        self.with_data_dir(vec![
            "--clear-sysproxy".into(),
            "--sync-sysproxy".into(),
            endpoint.to_string(),
        ])
    }

    fn set_or_sync_args(&self, endpoint: &str, bypass: &str, restore: bool) -> Vec<String> {
        let mut args = vec![
            if restore {
                "--sync-sysproxy".into()
            } else {
                "--set-sysproxy".into()
            },
            endpoint.to_string(),
        ];
        if !bypass.is_empty() {
            args.push("--sysproxy-bypass".into());
            args.push(bypass.to_string());
        }
        self.with_data_dir(args)
    }

    fn recover_args(&self) -> Vec<String> {
        self.with_data_dir(vec!["--recover-sysproxy".into()])
    }

    fn add_uncertain(&mut self, target: &str) {
        if !self.uncertain_targets.iter().any(|t| t == target) {
            self.uncertain_targets.push(target.to_string());
        }
    }

    fn remove_uncertain(&mut self, target: &str) {
        self.uncertain_targets.retain(|t| t != target);
    }

    fn collect_clear_targets(&self, pending: Option<&str>) -> Vec<String> {
        let mut out = Vec::new();
        let mut add = |cand: Option<&str>| {
            if let Some(c) = cand
                && !c.is_empty()
                && !out.iter().any(|x| x == c)
            {
                out.push(c.to_string());
            }
        };
        add(pending);
        for c in self.uncertain_targets.iter().rev() {
            add(Some(c.as_str()));
        }
        add(self.owned_target.as_deref());
        out
    }

    pub fn sync_from_snapshot(&mut self, snap: &StateSnapshot) -> Vec<SysProxyCommand> {
        self.sync_snapshot(snap, false)
    }

    pub fn force_resync(&mut self, snap: &StateSnapshot) -> Vec<SysProxyCommand> {
        self.sync_snapshot(snap, true)
    }

    /// Actively reclaims the Windows user-session proxy (`--set-sysproxy`, `restore = false`)
    /// after an explicit user click on "Reclaim". Unlike `force_resync`, this overwrites a
    /// third-party proxy or re-enables an externally disabled proxy.
    pub fn reclaim(&mut self, snap: &StateSnapshot) -> Vec<SysProxyCommand> {
        let mut cmds = Vec::new();
        if !self.enabled_on_platform || self.shutting_down {
            return cmds;
        }
        let next_proxy = ProxyTarget::from_snapshot(snap);
        if next_proxy.target.is_none() {
            return cmds;
        }
        cmds.extend(self.cancel_pending());
        let next = self.alloc_desired(next_proxy);
        self.desired = Some(next.clone());
        self.report(SystemProxyCheckState::Checking, &mut cmds);
        self.enqueue(
            QueuedTask {
                desired: next,
                restore: false,
                attempt: 0,
                verify: true,
                allow_stale_recovery: false,
                disabled_port_target: None,
            },
            &mut cmds,
        );
        cmds
    }

    /// Incorporates an asynchronous read-only watcher check (`--check-sysproxy`) ONLY if the
    /// engine is currently idle and still targeting `target`. Stale checks racing with an
    /// in-flight write or target transition are dropped safely.
    pub fn note_external_check(
        &mut self,
        target: &str,
        check: SystemProxyCheckState,
    ) -> Vec<SysProxyCommand> {
        let mut cmds = Vec::new();
        if !self.enabled_on_platform || self.shutting_down || !self.is_idle() {
            return cmds;
        }
        let current_target = self
            .desired
            .as_ref()
            .and_then(|d| d.proxy.target.as_deref());
        if current_target != Some(target) {
            return cmds;
        }
        self.report(check, &mut cmds);
        cmds
    }

    pub fn recover_stale(&mut self) -> Vec<SysProxyCommand> {
        let mut cmds = Vec::new();
        if !self.enabled_on_platform
            || self.shutting_down
            || self.owned_target.is_some()
            || !self.uncertain_targets.is_empty()
            || self.stale_recovery_checked
        {
            return cmds;
        }
        let marker = self.alloc_desired(ProxyTarget::off());
        self.stale_recovery_pending = true;
        self.provisional_recovery = true;
        self.desired = Some(marker.clone());
        self.enqueue(
            QueuedTask {
                desired: marker,
                restore: false,
                attempt: 0,
                verify: false,
                allow_stale_recovery: true,
                disabled_port_target: None,
            },
            &mut cmds,
        );
        cmds
    }

    pub fn observe_core_status(&mut self, status: &CoreStatus) -> Vec<SysProxyCommand> {
        if !self.enabled_on_platform || self.shutting_down {
            return Vec::new();
        }
        if status.state == CoreState::Starting
            || (status.state == CoreState::Stopped && status.system_proxy_waiting.unwrap_or(false))
        {
            return self.reset_stale_recovery_cycle();
        }
        Vec::new()
    }

    pub fn reset_stale_recovery_cycle(&mut self) -> Vec<SysProxyCommand> {
        let mut cmds = Vec::new();
        if !self.enabled_on_platform
            || self.shutting_down
            || self.owned_target.is_some()
            || !self.uncertain_targets.is_empty()
            || self.stale_recovery_checked
        {
            return cmds;
        }
        let previous = self.desired.clone().or_else(|| self.before_restart.clone());
        self.cancel_timer(&mut cmds);
        self.desired = None;
        self.before_restart = previous;
        self.recovery_attempts = 0;
        cmds
    }

    pub fn cancel_pending(&mut self) -> Vec<SysProxyCommand> {
        let mut cmds = Vec::new();
        self.cancel_timer(&mut cmds);
        self.desired = None;
        self.before_restart = None;
        cmds
    }

    fn cancel_timer(&mut self, cmds: &mut Vec<SysProxyCommand>) {
        if let Some((tid, _)) = self.scheduled_timer.take() {
            cmds.push(SysProxyCommand::CancelTimer { timer_id: tid });
        }
    }

    fn sync_snapshot(&mut self, snap: &StateSnapshot, force: bool) -> Vec<SysProxyCommand> {
        let mut cmds = Vec::new();
        if !self.enabled_on_platform || self.shutting_down {
            return cmds;
        }
        let settings = &snap.settings;
        let status = &snap.status;

        if self.provisional_recovery {
            self.provisional_recovery = false;
            cmds.extend(self.cancel_pending());
            self.stale_recovery_checked = false;
            self.recovery_attempts = 0;
        }

        let previous = self.desired.clone().or_else(|| self.before_restart.clone());
        let waiting_or_starting = status.state == CoreState::Starting
            || (status.state == CoreState::Stopped && status.system_proxy_waiting.unwrap_or(false));

        if settings.system_proxy_enabled && waiting_or_starting {
            cmds.extend(self.cancel_pending());
            self.before_restart = previous;
            self.recovery_attempts = 0;
            return cmds;
        }
        if self.owned_target.is_none() && self.uncertain_targets.is_empty() && waiting_or_starting {
            cmds.extend(self.reset_stale_recovery_cycle());
            return cmds;
        }

        let next_proxy = ProxyTarget::from_snapshot(snap);
        let disabled_port_target = if status.state == CoreState::Running
            && !settings.system_proxy_enabled
            && settings.mixed_port > 0
        {
            Some(format!("127.0.0.1:{}", settings.mixed_port))
        } else {
            None
        };
        let allow_stale_recovery = next_proxy.target.is_none()
            && !status.system_proxy_waiting.unwrap_or(false)
            && matches!(status.state, CoreState::Stopped | CoreState::Running);

        if allow_stale_recovery
            && self.owned_target.is_none()
            && self.uncertain_targets.is_empty()
            && !self.stale_recovery_checked
        {
            self.stale_recovery_pending = true;
            if let Some(ref dp) = disabled_port_target {
                self.disabled_port_candidate = Some(dp.clone());
            }
        }

        let retry_pending_recovery = allow_stale_recovery
            && self.owned_target.is_none()
            && self.uncertain_targets.is_empty()
            && !self.stale_recovery_checked
            && !self.inflight_recovery
            && self.recovery_attempts < RETRY_DELAYS_MS.len() + 1;

        if !force
            && self
                .desired
                .as_ref()
                .is_some_and(|d| d.proxy.key == next_proxy.key)
            && !retry_pending_recovery
        {
            return cmds;
        }

        let restore = force
            || previous.is_none()
            || previous
                .as_ref()
                .is_some_and(|p| p.proxy.target == next_proxy.target);
        cmds.extend(self.cancel_pending());
        let next = self.alloc_desired(next_proxy.clone());
        self.desired = Some(next.clone());
        self.report(
            if next_proxy.target.is_some() {
                SystemProxyCheckState::Checking
            } else {
                SystemProxyCheckState::Off
            },
            &mut cmds,
        );
        self.enqueue(
            QueuedTask {
                desired: next,
                restore,
                attempt: 0,
                verify: restore && next_proxy.target.is_some(),
                allow_stale_recovery,
                disabled_port_target,
            },
            &mut cmds,
        );
        cmds
    }

    fn enqueue(&mut self, task: QueuedTask, cmds: &mut Vec<SysProxyCommand>) {
        self.queue.push_back(task);
        self.pump_queue(cmds);
    }

    fn schedule_timer(&mut self, delay_ms: u64, task: QueuedTask, cmds: &mut Vec<SysProxyCommand>) {
        self.cancel_timer(cmds);
        let timer_id = self.next_timer_id;
        self.next_timer_id += 1;
        self.scheduled_timer = Some((timer_id, task));
        cmds.push(SysProxyCommand::ScheduleTimer { timer_id, delay_ms });
    }

    pub fn clear_unscheduled_timer(&mut self, timer_id: u64) {
        if self
            .scheduled_timer
            .as_ref()
            .is_some_and(|(id, _)| *id == timer_id)
        {
            self.scheduled_timer = None;
        }
    }

    pub fn on_timer_fired(&mut self, timer_id: u64) -> Vec<SysProxyCommand> {
        let mut cmds = Vec::new();
        let Some((id, task)) = self.scheduled_timer.take() else {
            return cmds;
        };
        if id != timer_id {
            self.scheduled_timer = Some((id, task));
            return cmds;
        }
        self.enqueue(task, &mut cmds);
        cmds
    }

    fn is_current_desired(&self, desired_id: u64) -> bool {
        !self.shutting_down && self.desired.as_ref().is_some_and(|d| d.id == desired_id)
    }

    fn pump_queue(&mut self, cmds: &mut Vec<SysProxyCommand>) {
        while self.active.is_none() {
            let Some(task) = self.queue.pop_front() else {
                break;
            };
            if !self.is_current_desired(task.desired.id) {
                continue;
            }
            if let Some(ref target) = task.desired.proxy.target {
                let run_id = self.alloc_run_id();
                let args = self.set_or_sync_args(target, &task.desired.proxy.bypass, task.restore);
                self.inflight_target = Some(target.clone());
                self.active = Some(ActiveRun {
                    run_id,
                    phase: ActivePhase::SetTarget {
                        target: target.clone(),
                    },
                    task,
                    report_off_after_recovery: false,
                });
                cmds.push(SysProxyCommand::StartAsyncHelper { run_id, args });
                break;
            }

            // Target is OFF
            let clear_targets = self.collect_clear_targets(None);
            if !clear_targets.is_empty() {
                let mut remaining: VecDeque<String> = clear_targets.into();
                let first = remaining.pop_front().unwrap();
                let run_id = self.alloc_run_id();
                let args = self.clear_args(&first);
                self.inflight_target = None;
                self.active = Some(ActiveRun {
                    run_id,
                    phase: ActivePhase::ClearTargets {
                        remaining,
                        current: first,
                    },
                    task,
                    report_off_after_recovery: false,
                });
                cmds.push(SysProxyCommand::StartAsyncHelper { run_id, args });
                break;
            }

            if task.allow_stale_recovery && !self.stale_recovery_checked {
                self.start_stale_recovery_step(task, false, cmds);
                break;
            }
        }
    }

    fn alloc_run_id(&mut self) -> u64 {
        let id = self.next_run_id;
        self.next_run_id += 1;
        id
    }

    fn start_stale_recovery_step(
        &mut self,
        task: QueuedTask,
        report_off_after_recovery: bool,
        cmds: &mut Vec<SysProxyCommand>,
    ) {
        self.recovery_attempts += 1;
        self.inflight_recovery = true;
        let run_id = self.alloc_run_id();
        if let Some(disabled_port) = task.disabled_port_target.clone() {
            let args = self.clear_args(&disabled_port);
            self.active = Some(ActiveRun {
                run_id,
                phase: ActivePhase::RecoveryDisablePort,
                task,
                report_off_after_recovery,
            });
            cmds.push(SysProxyCommand::StartAsyncHelper { run_id, args });
        } else {
            let args = self.recover_args();
            self.active = Some(ActiveRun {
                run_id,
                phase: ActivePhase::RecoveryRecoverStale,
                task,
                report_off_after_recovery,
            });
            cmds.push(SysProxyCommand::StartAsyncHelper { run_id, args });
        }
    }

    pub fn on_helper_completed(
        &mut self,
        run_id: u64,
        result: Result<(), HelperError>,
    ) -> Vec<SysProxyCommand> {
        let mut cmds = Vec::new();
        let Some(active) = self.active.take() else {
            return cmds;
        };
        if active.run_id != run_id {
            self.active = Some(active);
            return cmds;
        }
        self.inflight_target = None;

        match active.phase {
            ActivePhase::SetTarget { target } => {
                match result {
                    Ok(()) => {
                        if self.shutting_down {
                            // Mirrors applyAsync: if a write finished just after shutdown began, clear it immediately!
                            cmds.push(SysProxyCommand::ExecSyncHelper {
                                args: self.clear_args(&target),
                            });
                            return cmds;
                        }
                        self.owned_target = Some(target);
                        self.uncertain_targets.clear();
                        self.disabled_port_candidate = None;
                        self.stale_recovery_checked = true;
                        self.stale_recovery_pending = false;
                        if self.is_current_desired(active.task.desired.id) {
                            self.report(SystemProxyCheckState::Active, &mut cmds);
                            if active.task.verify {
                                self.schedule_timer(
                                    VERIFY_DELAY_MS,
                                    QueuedTask {
                                        desired: active.task.desired,
                                        restore: true,
                                        attempt: 0,
                                        verify: false,
                                        allow_stale_recovery: false,
                                        disabled_port_target: None,
                                    },
                                    &mut cmds,
                                );
                            }
                        }
                    }
                    Err(err) => {
                        if err.code == Some(PROXY_CHANGED_EXIT_CODE) {
                            self.disabled_port_candidate = None;
                            self.stale_recovery_checked = true;
                            self.stale_recovery_pending = false;
                            if self.is_current_desired(active.task.desired.id) {
                                self.report(SystemProxyCheckState::External, &mut cmds);
                            }
                        } else {
                            if self.owned_target.is_none() {
                                self.owned_target = Some(target);
                            } else if self.owned_target.as_deref() != Some(target.as_str()) {
                                self.add_uncertain(&target);
                            }
                            if self.is_current_desired(active.task.desired.id) {
                                if active.task.attempt < RETRY_DELAYS_MS.len() {
                                    let delay = RETRY_DELAYS_MS[active.task.attempt];
                                    self.schedule_timer(
                                        delay,
                                        QueuedTask {
                                            desired: active.task.desired,
                                            // CRITICAL FIX: preserve restore mode (--set-sysproxy stays --set-sysproxy!)
                                            restore: active.task.restore,
                                            attempt: active.task.attempt + 1,
                                            verify: active.task.verify,
                                            allow_stale_recovery: false,
                                            disabled_port_target: None,
                                        },
                                        &mut cmds,
                                    );
                                } else {
                                    self.report(SystemProxyCheckState::Failed, &mut cmds);
                                }
                            }
                        }
                    }
                }
            }
            ActivePhase::ClearTargets {
                mut remaining,
                current,
            } => match result {
                Ok(()) => {
                    self.remove_uncertain(&current);
                    if self.owned_target.as_deref() == Some(current.as_str()) {
                        self.owned_target = None;
                    }
                    if !self.is_current_desired(active.task.desired.id) {
                        self.pump_queue(&mut cmds);
                        return cmds;
                    }
                    if let Some(next_cand) = remaining.pop_front() {
                        let next_run_id = self.alloc_run_id();
                        let args = self.clear_args(&next_cand);
                        self.active = Some(ActiveRun {
                            run_id: next_run_id,
                            phase: ActivePhase::ClearTargets {
                                remaining,
                                current: next_cand,
                            },
                            task: active.task,
                            report_off_after_recovery: false,
                        });
                        cmds.push(SysProxyCommand::StartAsyncHelper {
                            run_id: next_run_id,
                            args,
                        });
                        return cmds;
                    }
                    if self.stale_recovery_pending && !self.stale_recovery_checked {
                        self.start_stale_recovery_step(active.task, true, &mut cmds);
                        return cmds;
                    }
                    self.stale_recovery_checked = true;
                    self.stale_recovery_pending = false;
                    self.disabled_port_candidate = None;
                    self.report(SystemProxyCheckState::Off, &mut cmds);
                }
                Err(err) => {
                    if err.code != Some(PROXY_CHANGED_EXIT_CODE)
                        && self.is_current_desired(active.task.desired.id)
                    {
                        if active.task.attempt < RETRY_DELAYS_MS.len() {
                            let delay = RETRY_DELAYS_MS[active.task.attempt];
                            self.schedule_timer(
                                delay,
                                QueuedTask {
                                    desired: active.task.desired,
                                    restore: true,
                                    attempt: active.task.attempt + 1,
                                    verify: false,
                                    allow_stale_recovery: active.task.allow_stale_recovery,
                                    disabled_port_target: active.task.disabled_port_target,
                                },
                                &mut cmds,
                            );
                        } else {
                            self.report(SystemProxyCheckState::Failed, &mut cmds);
                        }
                    }
                }
            },
            ActivePhase::RecoveryDisablePort => match result {
                Ok(()) => {
                    if !self.is_current_desired(active.task.desired.id)
                        || self.owned_target.is_some()
                        || !self.uncertain_targets.is_empty()
                    {
                        self.inflight_recovery = false;
                        self.pump_queue(&mut cmds);
                        return cmds;
                    }
                    let next_run_id = self.alloc_run_id();
                    let args = self.recover_args();
                    self.active = Some(ActiveRun {
                        run_id: next_run_id,
                        phase: ActivePhase::RecoveryRecoverStale,
                        task: active.task,
                        report_off_after_recovery: active.report_off_after_recovery,
                    });
                    cmds.push(SysProxyCommand::StartAsyncHelper {
                        run_id: next_run_id,
                        args,
                    });
                    return cmds;
                }
                Err(_) => {
                    self.inflight_recovery = false;
                    self.handle_recovery_failure(
                        active.task,
                        active.report_off_after_recovery,
                        &mut cmds,
                    );
                }
            },
            ActivePhase::RecoveryRecoverStale => {
                self.inflight_recovery = false;
                match result {
                    Ok(()) => {
                        if self.is_current_desired(active.task.desired.id)
                            && self.owned_target.is_none()
                            && self.uncertain_targets.is_empty()
                        {
                            self.stale_recovery_checked = true;
                            self.stale_recovery_pending = false;
                            self.disabled_port_candidate = None;
                            if active.report_off_after_recovery {
                                self.report(SystemProxyCheckState::Off, &mut cmds);
                            }
                        }
                    }
                    Err(_) => {
                        self.handle_recovery_failure(
                            active.task,
                            active.report_off_after_recovery,
                            &mut cmds,
                        );
                    }
                }
            }
        }

        self.pump_queue(&mut cmds);
        cmds
    }

    fn handle_recovery_failure(
        &mut self,
        task: QueuedTask,
        report_off_after_recovery: bool,
        cmds: &mut Vec<SysProxyCommand>,
    ) {
        if !self.is_current_desired(task.desired.id)
            || self.owned_target.is_some()
            || !self.uncertain_targets.is_empty()
        {
            return;
        }
        if let Some(&next_delay) = self
            .recovery_attempts
            .checked_sub(1)
            .and_then(|idx| RETRY_DELAYS_MS.get(idx))
        {
            self.schedule_timer(
                next_delay,
                QueuedTask {
                    desired: task.desired,
                    restore: false,
                    attempt: task.attempt + 1,
                    verify: false,
                    allow_stale_recovery: true,
                    disabled_port_target: task.disabled_port_target,
                },
                cmds,
            );
        } else if report_off_after_recovery {
            self.report(SystemProxyCheckState::Off, cmds);
        }
    }

    /// Prepares the fresh WinINet verification required before entering `CORE` lightweight mode.
    /// Returns `(desired_id, commands)` when eligible for verification, or `None` if not ready.
    pub fn begin_ready_for_background(
        &mut self,
        snap: &StateSnapshot,
    ) -> Option<(u64, Vec<SysProxyCommand>)> {
        if !self.enabled_on_platform {
            return Some((0, Vec::new()));
        }
        let expected = ProxyTarget::from_snapshot(snap);
        let desired = self.desired.clone()?;
        if desired.proxy.key != expected.key {
            return None;
        }
        if self.shutting_down
            || !self.is_idle()
            || self.has_pending_timer()
            || self.check == SystemProxyCheckState::External
        {
            return None;
        }
        let mut cmds = Vec::new();
        if desired.proxy.target.is_some() {
            self.enqueue(
                QueuedTask {
                    desired: desired.clone(),
                    restore: true,
                    attempt: 0,
                    verify: false,
                    allow_stale_recovery: false,
                    disabled_port_target: None,
                },
                &mut cmds,
            );
        }
        Some((desired.id, cmds))
    }

    pub fn is_ready_for_background_after_drain(&self, desired_id: u64) -> bool {
        if !self.enabled_on_platform {
            return true;
        }
        let Some(cur) = self.desired.as_ref() else {
            return false;
        };
        if self.shutting_down || cur.id != desired_id || !self.is_idle() || self.has_pending_timer()
        {
            return false;
        }
        if cur.proxy.target.is_some() {
            self.check == SystemProxyCheckState::Active
        } else {
            self.check == SystemProxyCheckState::Off
                && self.owned_target.is_none()
                && self.uncertain_targets.is_empty()
        }
    }

    /// Synchronous shutdown / session-end cleanup: kills any active helper, clears all
    /// owned/uncertain/inflight/disabled-port targets, and finishes deferred stale recovery.
    pub fn clear_sync(&mut self) -> Vec<SysProxyCommand> {
        let mut cmds = Vec::new();
        if !self.enabled_on_platform {
            return cmds;
        }
        self.shutting_down = true;
        cmds.extend(self.cancel_pending());
        self.queue.clear();
        if let Some(active) = self.active.take() {
            cmds.push(SysProxyCommand::KillActiveHelper {
                run_id: active.run_id,
            });
        }
        let pending = self.inflight_target.take();
        let pending_recovery = std::mem::replace(&mut self.inflight_recovery, false);
        let mut targets = self.collect_clear_targets(pending.as_deref());
        if !self.stale_recovery_checked
            && let Some(cand) = self.disabled_port_candidate.as_deref()
            && !targets.iter().any(|t| t == cand)
        {
            targets.push(cand.to_string());
        }
        self.disabled_port_candidate = None;

        for owner in &targets {
            cmds.push(SysProxyCommand::ExecSyncHelper {
                args: self.clear_args(owner),
            });
            self.remove_uncertain(owner);
            if self.owned_target.as_deref() == Some(owner.as_str()) {
                self.owned_target = None;
            }
        }

        let needs_recovery = if targets.is_empty() {
            pending_recovery || !self.stale_recovery_checked
        } else {
            (pending_recovery || self.stale_recovery_pending) && !self.stale_recovery_checked
        };
        if needs_recovery {
            self.stale_recovery_checked = true;
            self.stale_recovery_pending = false;
            cmds.push(SysProxyCommand::ExecSyncHelper {
                args: self.recover_args(),
            });
        }
        cmds
    }
}

#[cfg(test)]
type TestHelperRunner = Arc<dyn Fn(&[String]) -> Result<(), HelperError> + Send + Sync>;

/// Runs the core proxy helper in the interactive Windows or Linux session.
/// The desktop decides whether the connected service delegates proxy writes.
pub struct UserSessionSysProxy {
    core_binary_path: Arc<dyn Fn() -> PathBuf + Send + Sync>,
    on_check: Option<Arc<dyn Fn(SystemProxyCheckState) + Send + Sync>>,
    engine: Arc<Mutex<SysProxyEngine>>,
    active_child: Arc<Mutex<Option<(u64, Child)>>>,
    idle_cv: Arc<Condvar>,
    #[cfg(test)]
    test_runner: Option<TestHelperRunner>,
}

impl UserSessionSysProxy {
    pub fn new(
        core_binary_path: Arc<dyn Fn() -> PathBuf + Send + Sync>,
        data_dir: Option<PathBuf>,
        on_check: Option<Arc<dyn Fn(SystemProxyCheckState) + Send + Sync>>,
    ) -> Arc<Self> {
        let enabled = cfg!(any(windows, target_os = "linux"));
        Arc::new(Self {
            core_binary_path,
            on_check,
            engine: Arc::new(Mutex::new(SysProxyEngine::new(
                enabled,
                data_dir.map(|p| p.to_string_lossy().into_owned()),
            ))),
            active_child: Arc::new(Mutex::new(None)),
            idle_cv: Arc::new(Condvar::new()),
            #[cfg(test)]
            test_runner: None,
        })
    }

    #[cfg(test)]
    fn new_with_test_runner(runner: TestHelperRunner) -> Arc<Self> {
        Arc::new(Self {
            core_binary_path: Arc::new(|| PathBuf::from("mock-core.exe")),
            on_check: None,
            engine: Arc::new(Mutex::new(SysProxyEngine::new(true, None))),
            active_child: Arc::new(Mutex::new(None)),
            idle_cv: Arc::new(Condvar::new()),
            test_runner: Some(runner),
        })
    }

    pub fn recover_stale_async(self: &Arc<Self>) {
        let cmds = self.engine.lock().unwrap().recover_stale();
        self.execute_commands(cmds);
    }

    pub fn sync_from_snapshot(self: &Arc<Self>, snap: &StateSnapshot) {
        let cmds = self.engine.lock().unwrap().sync_from_snapshot(snap);
        self.execute_commands(cmds);
    }

    pub fn force_resync(self: &Arc<Self>, snap: &StateSnapshot) {
        let cmds = self.engine.lock().unwrap().force_resync(snap);
        self.execute_commands(cmds);
    }

    pub fn reclaim(self: &Arc<Self>, snap: &StateSnapshot) {
        let cmds = self.engine.lock().unwrap().reclaim(snap);
        self.execute_commands(cmds);
    }

    pub fn note_external_check(self: &Arc<Self>, target: &str, check: SystemProxyCheckState) {
        let cmds = self
            .engine
            .lock()
            .unwrap()
            .note_external_check(target, check);
        self.execute_commands(cmds);
    }

    pub fn is_idle(&self) -> bool {
        self.engine.lock().unwrap().is_idle()
    }

    pub fn observe_core_status(self: &Arc<Self>, status: &CoreStatus) {
        let cmds = self.engine.lock().unwrap().observe_core_status(status);
        self.execute_commands(cmds);
    }

    pub fn cancel_pending(self: &Arc<Self>) {
        let cmds = self.engine.lock().unwrap().cancel_pending();
        self.execute_commands(cmds);
    }

    pub fn ready_for_background(self: &Arc<Self>, snap: &StateSnapshot) -> bool {
        if !cfg!(any(windows, target_os = "linux")) {
            return true;
        }
        // Wait for any in-flight queue work to drain first.
        {
            let mut eng = self.engine.lock().unwrap();
            let deadline = Instant::now() + Duration::from_secs(5);
            while !eng.is_idle() {
                let rem = deadline.saturating_duration_since(Instant::now());
                if rem.is_zero() {
                    return false;
                }
                let (guard, _) = self.idle_cv.wait_timeout(eng, rem).unwrap();
                eng = guard;
            }
        }

        let Some((desired_id, cmds)) = self.engine.lock().unwrap().begin_ready_for_background(snap)
        else {
            return false;
        };
        self.execute_commands(cmds);

        let mut eng = self.engine.lock().unwrap();
        let deadline = Instant::now() + Duration::from_secs(5);
        while !eng.is_idle() {
            let rem = deadline.saturating_duration_since(Instant::now());
            if rem.is_zero() {
                return false;
            }
            let (guard, _) = self.idle_cv.wait_timeout(eng, rem).unwrap();
            eng = guard;
        }
        eng.is_ready_for_background_after_drain(desired_id)
    }

    fn execute_commands(self: &Arc<Self>, cmds: Vec<SysProxyCommand>) {
        for cmd in cmds {
            match cmd {
                SysProxyCommand::ReportCheck(st) => {
                    if let Some(cb) = &self.on_check {
                        cb(st);
                    }
                }
                SysProxyCommand::KillActiveHelper { run_id } => {
                    let mut slot = self.active_child.lock().unwrap();
                    if let Some((id, mut ch)) = slot.take() {
                        if id == run_id {
                            let _ = ch.kill();
                            let _ = ch.wait();
                        } else {
                            *slot = Some((id, ch));
                        }
                    }
                }
                SysProxyCommand::ExecSyncHelper { args } => {
                    let bin = (self.core_binary_path)();
                    if bin.exists() {
                        let _ = run_helper_sync(&bin, &args);
                    }
                }
                SysProxyCommand::StartAsyncHelper { run_id, args } => {
                    let this = Arc::clone(self);
                    let bin = (self.core_binary_path)();
                    thread::spawn(move || {
                        #[cfg(test)]
                        let res = if let Some(ref runner) = this.test_runner {
                            runner(&args)
                        } else {
                            run_helper_tracked(&bin, &args, run_id, &this.active_child)
                        };
                        #[cfg(not(test))]
                        let res = run_helper_tracked(&bin, &args, run_id, &this.active_child);
                        let next_cmds = {
                            let mut eng = this.engine.lock().unwrap();
                            let c = eng.on_helper_completed(run_id, res);
                            if eng.is_idle() {
                                this.idle_cv.notify_all();
                            }
                            c
                        };
                        this.execute_commands(next_cmds);
                    });
                }
                SysProxyCommand::ScheduleTimer { timer_id, delay_ms } => {
                    let this = Arc::clone(self);
                    thread::spawn(move || {
                        thread::sleep(Duration::from_millis(delay_ms));
                        let next_cmds = {
                            let mut eng = this.engine.lock().unwrap();
                            let c = eng.on_timer_fired(timer_id);
                            if eng.is_idle() {
                                this.idle_cv.notify_all();
                            }
                            c
                        };
                        this.execute_commands(next_cmds);
                    });
                }
                SysProxyCommand::CancelTimer { .. } => {
                    // Stale timer_id is ignored when the sleeper wakes up.
                }
            }
        }
    }
}

impl SystemProxyHost for UserSessionSysProxy {
    fn state(&self) -> SystemProxyCheckState {
        self.engine.lock().unwrap().state()
    }

    fn recover_stale(&self) {
        let mut pending = self.engine.lock().unwrap().recover_stale();
        // Execute queued helpers synchronously and feed every completion back into
        // `SysProxyEngine::on_helper_completed` so `self.active` never wedges!
        while !pending.is_empty() {
            let mut next_batch = Vec::new();
            for cmd in pending {
                match cmd {
                    SysProxyCommand::ReportCheck(st) => {
                        if let Some(cb) = &self.on_check {
                            cb(st);
                        }
                    }
                    SysProxyCommand::StartAsyncHelper { run_id, args } => {
                        #[cfg(test)]
                        let res = if let Some(ref runner) = self.test_runner {
                            runner(&args)
                        } else {
                            let bin = (self.core_binary_path)();
                            if bin.exists() {
                                run_helper_sync(&bin, &args)
                            } else {
                                Err(HelperError::other("core binary not found"))
                            }
                        };
                        #[cfg(not(test))]
                        let res = {
                            let bin = (self.core_binary_path)();
                            if bin.exists() {
                                run_helper_sync(&bin, &args)
                            } else {
                                Err(HelperError::other("core binary not found"))
                            }
                        };
                        let follow = {
                            let mut eng = self.engine.lock().unwrap();
                            let c = eng.on_helper_completed(run_id, res);
                            if eng.is_idle() {
                                self.idle_cv.notify_all();
                            }
                            c
                        };
                        next_batch.extend(follow);
                    }
                    SysProxyCommand::ExecSyncHelper { args } => {
                        let bin = (self.core_binary_path)();
                        if bin.exists() {
                            let _ = run_helper_sync(&bin, &args);
                        }
                    }
                    SysProxyCommand::KillActiveHelper { run_id } => {
                        let mut slot = self.active_child.lock().unwrap();
                        if let Some((id, mut ch)) = slot.take() {
                            if id == run_id {
                                let _ = ch.kill();
                                let _ = ch.wait();
                            } else {
                                *slot = Some((id, ch));
                            }
                        }
                    }
                    SysProxyCommand::ScheduleTimer { timer_id, .. } => {
                        // Do not block synchronous trait recovery on backoff timers; clear the
                        // unscheduled timer so `has_pending_timer()` does not wedge idle checks.
                        self.engine
                            .lock()
                            .unwrap()
                            .clear_unscheduled_timer(timer_id);
                    }
                    SysProxyCommand::CancelTimer { .. } => {}
                }
            }
            pending = next_batch;
        }
        self.idle_cv.notify_all();
    }

    fn clear_sync(&self) {
        let cmds = self.engine.lock().unwrap().clear_sync();
        for cmd in cmds {
            match cmd {
                SysProxyCommand::KillActiveHelper { run_id } => {
                    let mut slot = self.active_child.lock().unwrap();
                    if let Some((id, mut ch)) = slot.take() {
                        if id == run_id {
                            let _ = ch.kill();
                            let _ = ch.wait();
                        } else {
                            *slot = Some((id, ch));
                        }
                    }
                }
                SysProxyCommand::ExecSyncHelper { args } => {
                    let bin = (self.core_binary_path)();
                    if bin.exists() {
                        let _ = run_helper_sync(&bin, &args);
                    }
                }
                _ => {}
            }
        }
        self.idle_cv.notify_all();
    }
}

fn spawn_hidden_helper(bin: &Path, args: &[String]) -> std::io::Result<Child> {
    let mut cmd = Command::new(bin);
    cmd.args(args)
        .stdin(Stdio::null())
        .stdout(Stdio::null())
        .stderr(Stdio::null());
    #[cfg(windows)]
    {
        use std::os::windows::process::CommandExt;
        cmd.creation_flags(0x0800_0000);
    }
    cmd.spawn()
}

fn run_helper_sync(bin: &Path, args: &[String]) -> Result<(), HelperError> {
    let mut child =
        spawn_hidden_helper(bin, args).map_err(|e| HelperError::other(e.to_string()))?;
    let deadline = Instant::now() + Duration::from_millis(3_000);
    loop {
        if let Some(st) = child
            .try_wait()
            .map_err(|e| HelperError::other(e.to_string()))?
        {
            if st.success() {
                return Ok(());
            }
            return Err(HelperError {
                code: st.code(),
                message: format!("helper exited with {st}"),
            });
        }
        if Instant::now() >= deadline {
            let _ = child.kill();
            let _ = child.wait();
            return Err(HelperError::other("helper timed out"));
        }
        thread::sleep(Duration::from_millis(15));
    }
}

fn run_helper_tracked(
    bin: &Path,
    args: &[String],
    run_id: u64,
    active_child: &Arc<Mutex<Option<(u64, Child)>>>,
) -> Result<(), HelperError> {
    if !bin.exists() {
        return Err(HelperError::other("hacbox-core binary not found"));
    }
    let child = spawn_hidden_helper(bin, args).map_err(|e| HelperError::other(e.to_string()))?;
    *active_child.lock().unwrap() = Some((run_id, child));
    let deadline = Instant::now() + Duration::from_millis(4_000);
    loop {
        let poll = {
            let mut slot = active_child.lock().unwrap();
            match slot.as_mut() {
                Some((id, ch)) if *id == run_id => ch.try_wait(),
                _ => return Err(HelperError::other("helper killed")),
            }
        };
        match poll {
            Ok(Some(st)) => {
                let mut slot = active_child.lock().unwrap();
                if slot.as_ref().is_some_and(|(id, _)| *id == run_id) {
                    *slot = None;
                }
                if st.success() {
                    return Ok(());
                }
                return Err(HelperError {
                    code: st.code(),
                    message: format!("helper exited with {st}"),
                });
            }
            Ok(None) => {
                if Instant::now() >= deadline {
                    let mut slot = active_child.lock().unwrap();
                    if let Some((id, mut ch)) = slot.take() {
                        if id == run_id {
                            let _ = ch.kill();
                            let _ = ch.wait();
                        } else {
                            *slot = Some((id, ch));
                        }
                    }
                    return Err(HelperError::other("helper timed out"));
                }
                thread::sleep(Duration::from_millis(15));
            }
            Err(e) => {
                let mut slot = active_child.lock().unwrap();
                if slot.as_ref().is_some_and(|(id, _)| *id == run_id) {
                    *slot = None;
                }
                return Err(HelperError::other(e.to_string()));
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    /// Deterministic virtual-clock harness executing ALL 27 scenarios of `desktop/scripts/test-sysproxy.cjs`.
    struct Harness {
        eng: SysProxyEngine,
        now_ms: u64,
        inflight: Option<(u64, Vec<String>)>,
        timer: Option<(u64, u64)>, // (timer_id, fire_at_ms)
        async_calls: Vec<Vec<String>>,
        sync_calls: Vec<Vec<String>>,
        killed_runs: Vec<u64>,
        reports: Vec<SystemProxyCheckState>,
    }

    impl Harness {
        fn new() -> Self {
            Self {
                eng: SysProxyEngine::new(true, None),
                now_ms: 0,
                inflight: None,
                timer: None,
                async_calls: Vec::new(),
                sync_calls: Vec::new(),
                killed_runs: Vec::new(),
                reports: Vec::new(),
            }
        }

        fn apply(&mut self, cmds: Vec<SysProxyCommand>) {
            for cmd in cmds {
                match cmd {
                    SysProxyCommand::StartAsyncHelper { run_id, args } => {
                        self.async_calls.push(args.clone());
                        self.inflight = Some((run_id, args));
                    }
                    SysProxyCommand::KillActiveHelper { run_id } => {
                        self.killed_runs.push(run_id);
                        if self.inflight.as_ref().is_some_and(|(id, _)| *id == run_id) {
                            self.inflight = None;
                        }
                    }
                    SysProxyCommand::ScheduleTimer { timer_id, delay_ms } => {
                        self.timer = Some((timer_id, self.now_ms + delay_ms));
                    }
                    SysProxyCommand::CancelTimer { timer_id } => {
                        if self.timer.is_some_and(|(id, _)| id == timer_id) {
                            self.timer = None;
                        }
                    }
                    SysProxyCommand::ExecSyncHelper { args } => {
                        self.sync_calls.push(args);
                    }
                    SysProxyCommand::ReportCheck(st) => {
                        self.reports.push(st);
                    }
                }
            }
        }

        fn sync(&mut self, snap: &StateSnapshot) {
            let c = self.eng.sync_from_snapshot(snap);
            self.apply(c);
        }

        fn force_resync(&mut self, snap: &StateSnapshot) {
            let c = self.eng.force_resync(snap);
            self.apply(c);
        }

        fn finish(&mut self, res: Result<(), HelperError>) {
            let (id, _) = self.inflight.take().expect("no inflight helper");
            let c = self.eng.on_helper_completed(id, res);
            self.apply(c);
        }

        fn advance(&mut self, delta_ms: u64) {
            self.now_ms += delta_ms;
            if let Some((tid, due)) = self.timer
                && self.now_ms >= due
            {
                self.timer = None;
                let c = self.eng.on_timer_fired(tid);
                self.apply(c);
            }
        }

        fn clear_sync(&mut self) {
            let c = self.eng.clear_sync();
            self.apply(c);
        }
    }

    fn snap(state: CoreState, enabled: bool, port: u16, waiting: bool) -> StateSnapshot {
        let mut s = StateSnapshot::default();
        s.settings.outbound_mode = "RULE".into();
        s.settings.system_proxy_enabled = enabled;
        s.settings.mixed_port = port;
        s.status.state = state;
        s.status.system_proxy_waiting = Some(waiting);
        s
    }

    #[cfg(target_os = "linux")]
    #[test]
    fn linux_session_helper_tracks_live_port_and_clears_on_stop() {
        use std::fs;
        use std::os::unix::fs::PermissionsExt;

        let dir = std::env::temp_dir().join(format!("hb-session-{}", std::process::id()));
        fs::create_dir(&dir).unwrap();
        let helper = dir.join("helper");
        fs::write(&helper, "#!/bin/sh\necho \"$@\" >> \"$0.log\"\n").unwrap();
        fs::set_permissions(&helper, fs::Permissions::from_mode(0o700)).unwrap();
        let proxy =
            UserSessionSysProxy::new(Arc::new(move || helper.clone()), Some(dir.clone()), None);
        let drain = || {
            let started = Instant::now();
            while !proxy.is_idle() {
                assert!(started.elapsed() < Duration::from_secs(5));
                thread::sleep(Duration::from_millis(10));
            }
        };
        let mut s = snap(CoreState::Running, true, 2081, false);
        s.status.mixed_port = 2080;
        proxy.sync_from_snapshot(&s);
        drain();
        assert_eq!(proxy.state(), SystemProxyCheckState::Active);
        s.status.mixed_port = 2081;
        proxy.sync_from_snapshot(&s);
        drain();
        proxy.note_external_check("127.0.0.1:2081", SystemProxyCheckState::External);
        proxy.reclaim(&s);
        drain();
        s.status.state = CoreState::Stopped;
        proxy.sync_from_snapshot(&s);
        drain();
        let calls = fs::read_to_string(dir.join("helper.log")).unwrap();
        assert!(calls.starts_with("--sync-sysproxy 127.0.0.1:2080"));
        assert_eq!(calls.matches("--set-sysproxy 127.0.0.1:2081").count(), 2);
        assert!(calls.contains("--clear-sysproxy --sync-sysproxy 127.0.0.1:2081"));
        assert_eq!(proxy.state(), SystemProxyCheckState::Off);
        fs::remove_dir_all(dir).unwrap();
    }

    #[test]
    fn t01_earlier_completion_cannot_consume_second_wake_same_endpoint() {
        let mut h = Harness::new();
        let on = snap(CoreState::Running, true, 2080, false);
        h.sync(&on);
        h.finish(Ok(()));
        assert_eq!(h.eng.state(), SystemProxyCheckState::Active);
        assert!(h.timer.is_some()); // 2500ms verify timer

        h.force_resync(&on); // wake #1
        assert_eq!(h.async_calls.len(), 2);
        h.force_resync(&on); // wake #2 while wake #1 is still in flight
        h.finish(Ok(())); // wake #1 finishes -> must NOT consume wake #2!
        assert_eq!(h.async_calls.len(), 3);
        assert_eq!(h.eng.state(), SystemProxyCheckState::Checking);
        h.finish(Ok(())); // wake #2 finishes
        assert_eq!(h.eng.state(), SystemProxyCheckState::Active);
    }

    #[test]
    fn t02_temporary_helper_failures_recover_without_another_snapshot() {
        let mut h = Harness::new();
        let on = snap(CoreState::Running, true, 2080, false);
        h.sync(&on);
        h.finish(Err(HelperError::other("transient")));
        assert_eq!(h.eng.state(), SystemProxyCheckState::Checking);
        h.advance(1_000);
        h.finish(Ok(()));
        assert_eq!(h.eng.state(), SystemProxyCheckState::Active);
    }

    #[test]
    fn t03_persistent_failure_is_visible_and_stops_retrying() {
        let mut h = Harness::new();
        let on = snap(CoreState::Running, true, 2080, false);
        h.sync(&on);
        h.finish(Err(HelperError::other("err1")));
        h.advance(1_000);
        h.finish(Err(HelperError::other("err2")));
        h.advance(3_000);
        h.finish(Err(HelperError::other("err3")));
        assert_eq!(h.eng.state(), SystemProxyCheckState::Failed);
        assert!(h.timer.is_none());
        assert_eq!(h.async_calls.len(), 3);
    }

    #[test]
    fn t04_turning_off_cancels_verification_and_clears_owned_endpoint() {
        let mut h = Harness::new();
        let on = snap(CoreState::Running, true, 2080, false);
        let off = snap(CoreState::Stopped, true, 2080, false);
        h.sync(&on);
        h.finish(Ok(()));
        assert!(h.timer.is_some());
        h.sync(&off);
        assert!(h.timer.is_none());
        assert_eq!(
            h.async_calls.last().unwrap(),
            &vec!["--clear-sysproxy", "--sync-sysproxy", "127.0.0.1:2080"]
        );
        h.finish(Ok(()));
        assert_eq!(h.eng.state(), SystemProxyCheckState::Off);
    }

    #[test]
    fn t05_external_proxy_never_retried_and_exit_only_checks_original_endpoint() {
        let mut h = Harness::new();
        let on = snap(CoreState::Running, true, 2080, false);
        h.sync(&on);
        h.finish(Ok(()));
        h.force_resync(&on);
        h.finish(Err(HelperError::exit_code(PROXY_CHANGED_EXIT_CODE)));
        assert_eq!(h.eng.state(), SystemProxyCheckState::External);
        assert!(h.timer.is_none());
        h.clear_sync();
        assert_eq!(
            h.sync_calls,
            vec![vec![
                "--clear-sysproxy",
                "--sync-sysproxy",
                "127.0.0.1:2080"
            ]]
        );
    }

    #[test]
    fn t06_starting_and_pending_retries_leave_wininet_alone() {
        let mut h = Harness::new();
        let on = snap(CoreState::Running, true, 2080, false);
        h.sync(&on);
        h.finish(Ok(()));
        h.sync(&snap(CoreState::Starting, true, 2080, false));
        h.sync(&snap(CoreState::Stopped, true, 2080, true));
        assert_eq!(h.async_calls.len(), 1);
    }

    #[test]
    fn t07_restart_preserves_external_ownership_until_explicit_port_change() {
        let mut h = Harness::new();
        h.sync(&snap(CoreState::Running, true, 2080, false));
        h.finish(Ok(()));
        h.sync(&snap(CoreState::Starting, true, 2080, false));
        h.sync(&snap(CoreState::Running, true, 2080, false));
        assert_eq!(h.async_calls.last().unwrap()[0], "--sync-sysproxy");
        h.finish(Ok(()));

        // Port change uses explicit --set-sysproxy
        h.sync(&snap(CoreState::Running, true, 7890, false));
        assert_eq!(h.async_calls.last().unwrap()[0], "--set-sysproxy");
    }

    #[test]
    fn t08_disabled_setting_still_releases_proxy_during_startup() {
        let mut h = Harness::new();
        h.sync(&snap(CoreState::Running, true, 2080, false));
        h.finish(Ok(()));
        h.sync(&snap(CoreState::Starting, false, 2080, false));
        assert_eq!(h.async_calls.last().unwrap()[0], "--clear-sysproxy");
    }

    #[test]
    fn t09_disconnected_transport_drops_delayed_work_but_retains_owned_endpoint() {
        let mut h = Harness::new();
        h.sync(&snap(CoreState::Running, true, 2080, false));
        h.finish(Ok(()));
        assert!(h.timer.is_some());
        let c = h.eng.cancel_pending();
        h.apply(c);
        assert!(h.timer.is_none());
        h.clear_sync();
        assert_eq!(
            h.sync_calls,
            vec![vec![
                "--clear-sysproxy",
                "--sync-sysproxy",
                "127.0.0.1:2080"
            ]]
        );
    }

    #[test]
    fn t10_timed_out_write_cleaned_up_without_waiting_for_retry() {
        let mut h = Harness::new();
        h.sync(&snap(CoreState::Running, true, 2080, false));
        h.finish(Err(HelperError::other("timeout")));
        h.clear_sync();
        assert_eq!(
            h.sync_calls[0],
            vec!["--clear-sysproxy", "--sync-sysproxy", "127.0.0.1:2080"]
        );
    }

    #[test]
    fn t11_bypass_only_change_uses_guarded_update() {
        let mut h = Harness::new();
        let on = snap(CoreState::Running, true, 2080, false);
        h.sync(&on);
        h.finish(Ok(()));
        let mut with_bypass = on.clone();
        with_bypass.effective_sys_proxy_bypass = Some(vec!["local.example".into()]);
        h.sync(&with_bypass);
        assert_eq!(
            h.async_calls.last().unwrap(),
            &vec![
                "--sync-sysproxy",
                "127.0.0.1:2080",
                "--sysproxy-bypass",
                "local.example"
            ]
        );
    }

    #[test]
    fn t12_core_only_handoff_checks_current_port_and_bypass_after_last_write() {
        let mut h = Harness::new();
        let mut on = snap(CoreState::Running, true, 2080, false);
        on.effective_sys_proxy_bypass = Some(vec!["test.example".into()]);
        h.sync(&on);
        h.finish(Ok(()));
        h.advance(VERIFY_DELAY_MS);
        h.finish(Ok(())); // verification done, no pending timer
        let (id, cmds) = h.eng.begin_ready_for_background(&on).unwrap();
        h.apply(cmds);
        assert_eq!(h.async_calls.last().unwrap()[0], "--sync-sysproxy");
        h.finish(Ok(()));
        assert!(h.eng.is_ready_for_background_after_drain(id));
    }

    #[test]
    fn t13_newer_off_snapshot_wins_while_helper_writing() {
        let mut h = Harness::new();
        h.sync(&snap(CoreState::Running, true, 2080, false));
        h.sync(&snap(CoreState::Stopped, false, 2080, false));
        h.finish(Ok(())); // old set finishes -> queued off immediately starts clear!
        assert_eq!(h.async_calls.last().unwrap()[0], "--clear-sysproxy");
        h.finish(Ok(()));
        assert_eq!(h.eng.state(), SystemProxyCheckState::Off);
    }

    #[test]
    fn t14_fresh_stopped_runs_stale_recovery_once() {
        let mut h = Harness::new();
        let stopped = snap(CoreState::Stopped, true, 2080, false);
        h.sync(&stopped);
        assert_eq!(h.async_calls, vec![vec!["--recover-sysproxy"]]);
        h.finish(Ok(()));
        h.sync(&stopped);
        assert_eq!(h.async_calls.len(), 1);
    }

    #[test]
    fn t15_cancelled_startup_stale_recovery_retries_if_autoconnect_fails_back_to_stopped() {
        let mut h = Harness::new();
        h.sync(&snap(CoreState::Stopped, false, 2080, false));
        h.sync(&snap(CoreState::Starting, false, 2080, false));
        h.finish(Ok(())); // overlapped STARTING -> staleRecoveryChecked stays false!
        h.sync(&snap(CoreState::Stopped, false, 2080, false));
        assert_eq!(h.async_calls.len(), 2);
        h.finish(Ok(()));
    }

    #[test]
    fn t16_clear_sync_finishes_inflight_stale_recovery_synchronously() {
        let mut h = Harness::new();
        h.sync(&snap(CoreState::Stopped, false, 2080, false));
        assert!(h.inflight.is_some());
        h.clear_sync();
        assert_eq!(h.killed_runs.len(), 1);
        assert_eq!(h.sync_calls, vec![vec!["--recover-sysproxy"]]);
    }

    #[test]
    fn t17_autoconnect_failure_rechecks_stale_proxy_after_overlap() {
        let mut h = Harness::new();
        h.sync(&snap(CoreState::Stopped, true, 2080, false));
        h.sync(&snap(CoreState::Starting, true, 2080, false));
        h.finish(Err(HelperError::exit_code(
            PROXY_RECOVERY_DEFERRED_EXIT_CODE,
        )));
        h.sync(&snap(CoreState::Stopped, true, 2080, false));
        assert_eq!(h.async_calls.len(), 2);
        h.finish(Ok(()));
    }

    #[test]
    fn t18_deferred_recovery_retries_via_bounded_timer() {
        let mut h = Harness::new();
        h.sync(&snap(CoreState::Stopped, false, 2080, false));
        h.finish(Err(HelperError::exit_code(
            PROXY_RECOVERY_DEFERRED_EXIT_CODE,
        )));
        h.advance(1_000);
        h.finish(Err(HelperError::exit_code(
            PROXY_RECOVERY_DEFERRED_EXIT_CODE,
        )));
        h.advance(3_000);
        h.finish(Err(HelperError::exit_code(
            PROXY_RECOVERY_DEFERRED_EXIT_CODE,
        )));
        assert!(h.timer.is_none());
        assert_eq!(h.async_calls.len(), 3);
    }

    #[test]
    fn t19_first_time_external_refusal_never_records_ownership_or_clears_on_exit() {
        let mut h = Harness::new();
        h.sync(&snap(CoreState::Running, true, 2080, false));
        h.finish(Err(HelperError::exit_code(PROXY_CHANGED_EXIT_CODE)));
        assert_eq!(h.eng.state(), SystemProxyCheckState::External);
        h.clear_sync();
        assert!(h.sync_calls.is_empty());
    }

    #[test]
    fn t20_observe_core_status_starting_resets_recovery_attempts_for_post_failure() {
        let mut h = Harness::new();
        let stopped = snap(CoreState::Stopped, false, 2080, false);
        h.sync(&stopped);
        h.finish(Err(HelperError::exit_code(
            PROXY_RECOVERY_DEFERRED_EXIT_CODE,
        )));
        h.advance(1_000);
        h.finish(Err(HelperError::exit_code(
            PROXY_RECOVERY_DEFERRED_EXIT_CODE,
        )));
        h.advance(3_000);
        h.finish(Err(HelperError::exit_code(
            PROXY_RECOVERY_DEFERRED_EXIT_CODE,
        )));
        // Bounded at 3 attempts; repeating STOPPED does not retry.
        h.sync(&stopped);
        assert_eq!(h.async_calls.len(), 3);

        // observeCoreStatus(STARTING) resets attempt budget
        let c = h.eng.observe_core_status(&CoreStatus {
            state: CoreState::Starting,
            ..Default::default()
        });
        h.apply(c);
        h.sync(&stopped);
        assert_eq!(h.async_calls.len(), 4);
    }

    #[test]
    fn t21_reset_stale_recovery_cycle_preserves_prior_target_intent() {
        let mut h = Harness::new();
        let stopped = snap(CoreState::Stopped, true, 2080, false);
        h.sync(&stopped);
        let c = h.eng.observe_core_status(&CoreStatus {
            state: CoreState::Starting,
            ..Default::default()
        });
        h.apply(c);
        h.finish(Ok(()));
        // Transitioning STOPPED -> STARTING -> RUNNING must use --set-sysproxy (prior target was None!)
        h.sync(&snap(CoreState::Running, true, 2080, false));
        assert_eq!(h.async_calls.last().unwrap()[0], "--set-sysproxy");
    }

    #[test]
    fn t22_deferred_startup_recovery_finishes_when_running_with_proxy_disabled() {
        let mut h = Harness::new();
        let running_off = snap(CoreState::Running, false, 2080, false);
        h.sync(&running_off);
        assert_eq!(
            h.async_calls[0],
            vec!["--clear-sysproxy", "--sync-sysproxy", "127.0.0.1:2080"]
        );
        h.finish(Ok(()));
        assert_eq!(h.async_calls[1], vec!["--recover-sysproxy"]);
        h.finish(Ok(()));
    }

    #[test]
    fn t23_port_switch_with_lost_reply_clears_both_new_and_old_targets() {
        let mut h = Harness::new();
        h.sync(&snap(CoreState::Running, true, 2080, false));
        h.finish(Ok(()));
        // Switch port to 7890 and fail with lost reply
        h.sync(&snap(CoreState::Running, true, 7890, false));
        h.finish(Err(HelperError::other("timeout")));
        // Disconnect (OFF) clears BOTH 7890 (uncertain) AND 2080 (owned)!
        h.sync(&snap(CoreState::Stopped, true, 7890, false));
        assert_eq!(
            h.async_calls.last().unwrap(),
            &vec!["--clear-sysproxy", "--sync-sysproxy", "127.0.0.1:7890"]
        );
        h.finish(Ok(()));
        assert_eq!(
            h.async_calls.last().unwrap(),
            &vec!["--clear-sysproxy", "--sync-sysproxy", "127.0.0.1:2080"]
        );
        h.finish(Ok(()));
        assert_eq!(h.eng.state(), SystemProxyCheckState::Off);
    }

    #[test]
    fn t24_deferred_startup_recovery_completes_after_failed_first_write() {
        let mut h = Harness::new();
        let c = h.eng.recover_stale();
        h.apply(c);
        h.finish(Err(HelperError::exit_code(
            PROXY_RECOVERY_DEFERRED_EXIT_CODE,
        )));
        // Next snapshot tries to turn ON (and fails)
        h.sync(&snap(CoreState::Running, true, 2080, false));
        h.finish(Err(HelperError::other("write fail")));
        // Exit synchronously clears 2080 AND runs --recover-sysproxy
        h.clear_sync();
        assert_eq!(
            h.sync_calls,
            vec![
                vec!["--clear-sysproxy", "--sync-sysproxy", "127.0.0.1:2080"],
                vec!["--recover-sysproxy"],
            ]
        );
    }

    #[test]
    fn t25_clear_sync_during_inflight_disabled_running_clears_port_before_stale_recovery() {
        let mut h = Harness::new();
        h.sync(&snap(CoreState::Running, false, 2080, false));
        assert!(h.inflight.is_some());
        h.clear_sync();
        assert_eq!(
            h.sync_calls,
            vec![
                vec!["--clear-sysproxy", "--sync-sysproxy", "127.0.0.1:2080"],
                vec!["--recover-sysproxy"],
            ]
        );
    }

    #[test]
    fn t26_provisional_recover_stale_does_not_pollute_first_running_snapshot() {
        let mut h = Harness::new();
        let c = h.eng.recover_stale();
        h.apply(c);
        h.finish(Ok(()));
        // First real RUNNING snapshot must use --sync-sysproxy (no prior user intent)
        h.sync(&snap(CoreState::Running, true, 2080, false));
        assert_eq!(h.async_calls.last().unwrap()[0], "--sync-sysproxy");
    }

    #[test]
    fn t27_explicit_set_sysproxy_retries_preserve_set_sysproxy() {
        let mut h = Harness::new();
        h.sync(&snap(CoreState::Running, true, 2080, false));
        h.finish(Ok(()));
        // Explicit port change -> --set-sysproxy
        h.sync(&snap(CoreState::Running, true, 7890, false));
        assert_eq!(h.async_calls.last().unwrap()[0], "--set-sysproxy");
        // Transient failure -> retry MUST still use --set-sysproxy (never downgrade to --sync-sysproxy!)
        h.finish(Err(HelperError::other("transient")));
        h.advance(1_000);
        assert_eq!(h.async_calls.last().unwrap()[0], "--set-sysproxy");
        assert_eq!(h.async_calls.last().unwrap()[1], "127.0.0.1:7890");
    }

    #[test]
    fn t28_user_session_recover_stale_clears_active_and_allows_sync_and_background() {
        let calls: Arc<Mutex<Vec<Vec<String>>>> = Arc::new(Mutex::new(Vec::new()));
        let calls_rec = Arc::clone(&calls);
        let proxy = UserSessionSysProxy::new_with_test_runner(Arc::new(move |args| {
            calls_rec.lock().unwrap().push(args.to_vec());
            Ok(())
        }));

        // 1. Trait `recover_stale()` MUST feed completion back into `SysProxyEngine` so
        // `active` does not stay wedged at Some(ActiveRun { run_id: 1, .. }).
        proxy.recover_stale();
        assert!(
            proxy.engine.lock().unwrap().is_idle(),
            "UserSessionSysProxy::recover_stale must leave engine idle after completion"
        );

        // 2. Subsequent `sync_from_snapshot` with proxy OFF MUST drain cleanly and
        // allow `ready_for_background` (which would time out if `active` stayed wedged).
        let running_proxy_off = snap(CoreState::Running, false, 7890, false);
        proxy.sync_from_snapshot(&running_proxy_off);
        assert!(proxy.ready_for_background(&running_proxy_off));

        // 3. Subsequent `sync_from_snapshot` with proxy ON MUST actually dispatch
        // `--sync-sysproxy 127.0.0.1:7890` and reach `Active` (impossible when wedged!).
        let running_proxy_on = snap(CoreState::Running, true, 7890, false);
        proxy.sync_from_snapshot(&running_proxy_on);
        let deadline = Instant::now() + Duration::from_secs(2);
        while proxy.state() != SystemProxyCheckState::Active && Instant::now() < deadline {
            thread::sleep(Duration::from_millis(10));
        }
        assert_eq!(proxy.state(), SystemProxyCheckState::Active);

        let recorded = calls.lock().unwrap();
        assert!(recorded.iter().any(|c| c[0] == "--recover-sysproxy"));
        assert!(
            recorded
                .iter()
                .any(|c| c[0] == "--set-sysproxy" && c[1] == "127.0.0.1:7890")
        );
    }

    #[test]
    fn t29_reclaim_uses_set_sysproxy_and_note_external_check_respects_idle_and_target() {
        let mut h = Harness::new();
        let running_on = snap(CoreState::Running, true, 2080, false);
        h.sync(&running_on);
        h.finish(Ok(()));
        // Complete the initial 2.5s verify timer so engine is completely idle.
        h.advance(VERIFY_DELAY_MS);
        h.finish(Ok(()));
        assert!(h.eng.is_idle());
        assert_eq!(h.eng.state(), SystemProxyCheckState::Active);

        // Wrong target must be ignored.
        let cmds = h
            .eng
            .note_external_check("127.0.0.1:9999", SystemProxyCheckState::External);
        assert!(cmds.is_empty());
        assert_eq!(h.eng.state(), SystemProxyCheckState::Active);

        // Matching target while idle reports External immediately.
        let cmds = h
            .eng
            .note_external_check("127.0.0.1:2080", SystemProxyCheckState::External);
        h.apply(cmds);
        assert_eq!(h.eng.state(), SystemProxyCheckState::External);

        // Explicit reclaim MUST issue `--set-sysproxy` (not `--sync-sysproxy`) to take back ownership.
        let cmds = h.eng.reclaim(&running_on);
        h.apply(cmds);
        assert_eq!(h.eng.state(), SystemProxyCheckState::Checking);
        assert_eq!(h.async_calls.last().unwrap()[0], "--set-sysproxy");
        assert_eq!(h.async_calls.last().unwrap()[1], "127.0.0.1:2080");

        // While reclaim write is in-flight, stale external checks must be dropped.
        assert!(!h.eng.is_idle());
        let stale = h
            .eng
            .note_external_check("127.0.0.1:2080", SystemProxyCheckState::Failed);
        assert!(stale.is_empty());

        h.finish(Ok(()));
        assert_eq!(h.eng.state(), SystemProxyCheckState::Active);
    }
}
