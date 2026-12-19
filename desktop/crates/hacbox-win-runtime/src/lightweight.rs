use hacbox_core_client::AppSettings;
use serde::{Deserialize, Serialize};

pub const LIGHTWEIGHT_RETRY_DELAY_MS: u64 = 3_000;
pub const LIGHTWEIGHT_MAX_RETRY_DELAY_MS: u64 = 60_000;

#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, Serialize, Deserialize)]
#[serde(rename_all = "SCREAMING_SNAKE_CASE")]
pub enum LightweightMode {
    Tray,
    Core,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
pub enum LightweightResult {
    Done,
    Busy,
    Blocked,
}

pub fn clamp_lightweight_delay_sec(seconds: Option<i64>) -> u64 {
    match seconds {
        Some(s) if s > 0 => (s as u64).clamp(1, 3600),
        _ => 60,
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum LightweightAction {
    ScheduleTimer {
        generation: u64,
        delay_ms: u64,
        mode: LightweightMode,
        next_backoff_ms: u64,
    },
    CancelTimer,
}

/// Deterministic state machine mirroring `desktop/src/main/lightweight.ts`'s
/// `LightweightController`. Keeps a single `hidden_since_ms` deadline across
/// minimize/hide events and across core transitions while the window stays hidden.
#[derive(Debug, Clone)]
pub struct LightweightController {
    generation: u64,
    hidden_since_ms: Option<u64>,
    entering: bool,
    mode: Option<LightweightMode>,
    delay_sec: u64,
    active_timer: Option<(u64, LightweightMode, u64)>, // (generation, mode, next_backoff_ms)
}

impl Default for LightweightController {
    fn default() -> Self {
        Self::new()
    }
}

impl LightweightController {
    pub fn new() -> Self {
        Self {
            generation: 0,
            hidden_since_ms: None,
            entering: false,
            mode: None,
            delay_sec: 60,
            active_timer: None,
        }
    }

    pub fn is_hidden(&self) -> bool {
        self.hidden_since_ms.is_some()
    }

    pub fn mode(&self) -> Option<LightweightMode> {
        self.mode
    }

    pub fn current_generation(&self) -> u64 {
        self.generation
    }

    pub fn configure(
        &mut self,
        settings: &AppSettings,
        running: bool,
        now_ms: u64,
    ) -> Option<LightweightAction> {
        let keep_core_only = settings
            .lightweight_mode
            .as_deref()
            .is_some_and(|m| m.eq_ignore_ascii_case("CORE"))
            && running;
        let next_mode = if settings.auto_lightweight.unwrap_or(false) {
            Some(if keep_core_only {
                LightweightMode::Core
            } else {
                LightweightMode::Tray
            })
        } else {
            None
        };
        let next_delay = clamp_lightweight_delay_sec(settings.lightweight_delay_sec);
        if self.mode == next_mode && self.delay_sec == next_delay {
            return None;
        }
        self.mode = next_mode;
        self.delay_sec = next_delay;
        Some(self.schedule(now_ms, 0, LIGHTWEIGHT_RETRY_DELAY_MS))
    }

    pub fn set_hidden(&mut self, hidden: bool, now_ms: u64) -> Option<LightweightAction> {
        if hidden == self.is_hidden() {
            return None;
        }
        self.hidden_since_ms = if hidden { Some(now_ms) } else { None };
        Some(self.schedule(now_ms, 0, LIGHTWEIGHT_RETRY_DELAY_MS))
    }

    /// Invoked when the scheduled timer fires. Returns `Some((mode, generation))` if
    /// still current and eligible to enter lightweight mode.
    pub fn on_timer_fired(&mut self, generation: u64) -> Option<(LightweightMode, u64)> {
        let (active_gen, mode, _) = self.active_timer?;
        if active_gen != generation || generation != self.generation {
            return None;
        }
        self.active_timer = None;
        self.entering = true;
        Some((mode, generation))
    }

    /// Invoked once the async enter handoff finishes with `result`.
    pub fn on_enter_finished(
        &mut self,
        generation: u64,
        result: LightweightResult,
        now_ms: u64,
        prev_backoff_ms: u64,
    ) -> Option<LightweightAction> {
        self.entering = false;
        if generation != self.generation {
            return Some(self.schedule(now_ms, 0, LIGHTWEIGHT_RETRY_DELAY_MS));
        }
        match result {
            LightweightResult::Done => None,
            LightweightResult::Busy => Some(self.schedule(
                now_ms,
                LIGHTWEIGHT_RETRY_DELAY_MS,
                LIGHTWEIGHT_RETRY_DELAY_MS,
            )),
            LightweightResult::Blocked => {
                let next_backoff =
                    (prev_backoff_ms.saturating_mul(2)).min(LIGHTWEIGHT_MAX_RETRY_DELAY_MS);
                Some(self.schedule(now_ms, prev_backoff_ms, next_backoff))
            }
        }
    }

    fn schedule(&mut self, now_ms: u64, retry_ms: u64, next_backoff_ms: u64) -> LightweightAction {
        self.active_timer = None;
        self.generation += 1;
        let gen_id = self.generation;
        let (Some(mode), Some(hidden_since)) = (self.mode, self.hidden_since_ms) else {
            return LightweightAction::CancelTimer;
        };
        if self.entering {
            return LightweightAction::CancelTimer;
        }
        let target_ms = hidden_since.saturating_add(self.delay_sec.saturating_mul(1_000));
        let remaining = target_ms.saturating_sub(now_ms);
        let delay_ms = if retry_ms > 0 { retry_ms } else { remaining };
        self.active_timer = Some((gen_id, mode, next_backoff_ms));
        LightweightAction::ScheduleTimer {
            generation: gen_id,
            delay_ms,
            mode,
            next_backoff_ms,
        }
    }
}

/// Coordinates startup visibility (`--silent` vs `--show` vs core-only resume),
/// tray navigation (`openUpdates` painted vs cold `pending_route`), and reconnect/network
/// snapshot refresh deduplication, matching `desktop/src/main/index.ts`.
#[derive(Debug, Default)]
pub struct DesktopShellCoordinator {
    pub force_show_on_launch: bool,
    pub main_window_open: bool,
    pub main_window_painted: bool,
    pub pending_route: Option<String>,
    pub pending_network_resync: bool,
    pub transport_epoch: u64,
    pub quitting: bool,
}

impl DesktopShellCoordinator {
    pub fn new(force_show_on_launch: bool) -> Self {
        Self {
            force_show_on_launch,
            ..Default::default()
        }
    }

    /// Determines whether the desktop should stay windowless on startup (`startMinimized`
    /// without `--show` and without resuming from `CORE` mode).
    pub fn should_start_windowless(
        &self,
        start_minimized: bool,
        resumed_from_core_only: bool,
    ) -> bool {
        if self.force_show_on_launch || resumed_from_core_only {
            return false;
        }
        start_minimized
    }

    /// Routes tray "Open Updates" action: returns `Some(route)` to navigate immediately if
    /// the main window is painted, or queues `pending_route` and returns `None` if cold.
    pub fn request_navigation(&mut self, route: &str) -> Option<String> {
        if self.main_window_open && self.main_window_painted {
            self.pending_route = None;
            Some(route.to_string())
        } else {
            self.pending_route = Some(route.to_string());
            None
        }
    }

    pub fn consume_pending_route(&mut self) -> Option<String> {
        self.pending_route.take()
    }

    pub fn on_network_resume_event(&mut self) {
        self.pending_network_resync = true;
    }

    /// Consumes a pending network resync exactly once when a pushed `event/stateSync` arrives.
    pub fn consume_network_resync_on_snapshot(&mut self) -> bool {
        std::mem::replace(&mut self.pending_network_resync, false)
    }

    pub fn on_transport_reconnected(&mut self) -> u64 {
        self.transport_epoch += 1;
        self.transport_epoch
    }

    pub fn is_transport_reply_current(&self, epoch: u64) -> bool {
        !self.quitting && epoch == self.transport_epoch
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::session_end::{SessionEndDispatcher, WM_ENDSESSION_MSG, WM_QUERYENDSESSION_MSG};
    use std::sync::Arc;
    use std::sync::atomic::{AtomicUsize, Ordering};

    fn settings_with(auto: bool, mode: &str, delay_sec: i64) -> AppSettings {
        AppSettings {
            auto_lightweight: Some(auto),
            lightweight_mode: Some(mode.into()),
            lightweight_delay_sec: Some(delay_sec),
            ..Default::default()
        }
    }

    #[test]
    fn silent_startup_and_explicit_show_override() {
        let silent = DesktopShellCoordinator::new(false);
        assert!(silent.should_start_windowless(true, false));
        // Core-only resume overrides silent startup
        assert!(!silent.should_start_windowless(true, true));
        // Explicit --show overrides silent startup
        let shown = DesktopShellCoordinator::new(true);
        assert!(!shown.should_start_windowless(true, false));
    }

    #[test]
    fn tray_open_updates_navigates_directly_on_painted_and_queues_on_cold() {
        let mut coord = DesktopShellCoordinator::new(false);
        assert_eq!(coord.request_navigation("/updates"), None);
        assert_eq!(coord.consume_pending_route().as_deref(), Some("/updates"));
        assert_eq!(coord.consume_pending_route(), None);

        coord.main_window_open = true;
        coord.main_window_painted = true;
        assert_eq!(
            coord.request_navigation("/updates").as_deref(),
            Some("/updates")
        );
    }

    #[test]
    fn silent_startup_hands_off_when_core_starts_while_hidden() {
        let mut lc = LightweightController::new();
        let st = settings_with(true, "CORE", 30);
        lc.set_hidden(true, 1_000);
        // Core stopped -> schedules TRAY
        let act1 = lc.configure(&st, false, 1_000).unwrap();
        assert!(matches!(
            act1,
            LightweightAction::ScheduleTimer {
                mode: LightweightMode::Tray,
                delay_ms: 30_000,
                ..
            }
        ));
        // Core starts 10s later while still hidden -> keeps single deadline (20s remaining!) and upgrades to CORE
        let act2 = lc.configure(&st, true, 11_000).unwrap();
        assert!(matches!(
            act2,
            LightweightAction::ScheduleTimer {
                mode: LightweightMode::Core,
                delay_ms: 20_000,
                ..
            }
        ));
    }

    #[test]
    fn restoring_window_during_package_work_cancels_retry() {
        let mut lc = LightweightController::new();
        let st = settings_with(true, "TRAY", 10);
        lc.configure(&st, true, 0);
        let act = lc.set_hidden(true, 0).unwrap();
        let LightweightAction::ScheduleTimer { generation, .. } = act else {
            panic!("expected schedule");
        };
        let (mode, gen_id) = lc.on_timer_fired(generation).unwrap();
        assert_eq!(mode, LightweightMode::Tray);
        // Window restored while enter is in progress
        assert_eq!(
            lc.set_hidden(false, 10_500),
            Some(LightweightAction::CancelTimer)
        );
        // Finishing with Busy after restore cancels rather than re-scheduling!
        assert_eq!(
            lc.on_enter_finished(
                gen_id,
                LightweightResult::Busy,
                11_000,
                LIGHTWEIGHT_RETRY_DELAY_MS
            ),
            Some(LightweightAction::CancelTimer)
        );
    }

    #[test]
    fn busy_retries_fixed_and_blocked_exponentially_backs_off() {
        let mut lc = LightweightController::new();
        let st = settings_with(true, "CORE", 5);
        lc.configure(&st, true, 0);
        let LightweightAction::ScheduleTimer {
            generation: g1,
            next_backoff_ms: b1,
            ..
        } = lc.set_hidden(true, 0).unwrap()
        else {
            panic!();
        };
        lc.on_timer_fired(g1).unwrap();
        let LightweightAction::ScheduleTimer {
            generation: g2,
            delay_ms: d2,
            next_backoff_ms: b2,
            ..
        } = lc
            .on_enter_finished(g1, LightweightResult::Busy, 5_000, b1)
            .unwrap()
        else {
            panic!();
        };
        assert_eq!(d2, 3_000);

        lc.on_timer_fired(g2).unwrap();
        let LightweightAction::ScheduleTimer {
            generation: g3,
            delay_ms: d3,
            next_backoff_ms: b3,
            ..
        } = lc
            .on_enter_finished(g2, LightweightResult::Blocked, 8_000, b2)
            .unwrap()
        else {
            panic!();
        };
        assert_eq!(d3, 3_000);
        assert_eq!(b3, 6_000);

        lc.on_timer_fired(g3).unwrap();
        let LightweightAction::ScheduleTimer {
            delay_ms: d4,
            next_backoff_ms: b4,
            ..
        } = lc
            .on_enter_finished(g3, LightweightResult::Blocked, 11_000, b3)
            .unwrap()
        else {
            panic!();
        };
        assert_eq!(d4, 6_000);
        assert_eq!(b4, 12_000);
    }

    #[test]
    fn retry_promotes_released_tray_to_core_and_network_resync_dedups() {
        let mut lc = LightweightController::new();
        let st = settings_with(true, "CORE", 5);
        lc.configure(&st, false, 0);
        let LightweightAction::ScheduleTimer { generation: g1, .. } =
            lc.set_hidden(true, 0).unwrap()
        else {
            panic!();
        };
        let (mode, _) = lc.on_timer_fired(g1).unwrap();
        assert_eq!(mode, LightweightMode::Tray);
        // Core becomes RUNNING before Busy retry finishes -> re-configures to CORE automatically
        lc.configure(&st, true, 5_500);
        let act = lc
            .on_enter_finished(
                g1,
                LightweightResult::Busy,
                6_000,
                LIGHTWEIGHT_RETRY_DELAY_MS,
            )
            .unwrap();
        assert!(matches!(
            act,
            LightweightAction::ScheduleTimer {
                mode: LightweightMode::Core,
                delay_ms: 0,
                ..
            }
        ));

        let mut coord = DesktopShellCoordinator::new(false);
        coord.on_network_resume_event();
        assert!(coord.consume_network_resync_on_snapshot());
        assert!(!coord.consume_network_resync_on_snapshot());

        let old_epoch = coord.on_transport_reconnected();
        let new_epoch = coord.on_transport_reconnected();
        assert!(!coord.is_transport_reply_current(old_epoch));
        assert!(coord.is_transport_reply_current(new_epoch));
    }

    #[test]
    fn windows_session_end_clears_proxy_in_windowed_and_windowless_modes() {
        for window_open in [true, false] {
            let mut coord = DesktopShellCoordinator::new(false);
            coord.main_window_open = window_open;
            let cleared = Arc::new(AtomicUsize::new(0));
            let c = Arc::clone(&cleared);
            let disp = SessionEndDispatcher::new(Arc::new(move || {
                c.fetch_add(1, Ordering::SeqCst);
            }));
            assert_eq!(disp.handle_message(WM_QUERYENDSESSION_MSG, 0), Some(1));
            assert_eq!(cleared.load(Ordering::SeqCst), 0);
            assert_eq!(disp.handle_message(WM_ENDSESSION_MSG, 1), Some(0));
            assert_eq!(cleared.load(Ordering::SeqCst), 1);
        }
    }
}
