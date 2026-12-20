//! Platform memory reclamation policy (Windows `SegmentHeap` off-UI optimize/compact +
//! Linux glibc arena bounding + `procwatch` usage sampling), ported 1:1 from OpenCode Desktop.
//!
//! Keeps `hacbox-desktop` 100% `#![forbid(unsafe_code)]` by delegating OS FFI exclusively to
//! `hacbox_win_runtime::heap` and `hacbox_linux_runtime::heap`.

use std::sync::Mutex;
use std::sync::atomic::{AtomicBool, Ordering};
use std::time::{Duration, Instant};

/// One-shot post-boot `SegmentHeap` optimize + compact delay after the first drawn frame.
pub const POST_BOOT_COMPACT_DELAY: Duration = Duration::from_secs(15);
/// Process-wide minimum cooldown between full Windows `HeapCompact` passes on `App::on_rest`.
pub const REST_COMPACT_COOLDOWN: Duration = Duration::from_secs(90);
/// Minimum interval between off-UI `HeapOptimizeResources` sweeps during sustained active drawing.
pub const ACTIVE_OPTIMIZE_COOLDOWN: Duration = Duration::from_secs(25);

/// Deterministic cooldown & post-boot gating state machine for Windows `SegmentHeap` reclaim.
#[derive(Debug, Default)]
pub struct ReclaimGate {
    first_frame_at: Option<Instant>,
    post_boot_done: bool,
    last_optimize_at: Option<Instant>,
    last_compact_at: Option<Instant>,
}

impl ReclaimGate {
    pub fn new() -> Self {
        Self::default()
    }

    /// Marks the first drawn frame and returns `true` once when the post-boot baseline compaction
    /// window (`>= 15 s` after first frame) becomes due.
    pub fn poll_post_boot(&mut self, now: Instant) -> bool {
        if self.post_boot_done {
            return false;
        }
        let first = *self.first_frame_at.get_or_insert(now);
        if now.saturating_duration_since(first) < POST_BOOT_COMPACT_DELAY {
            return false;
        }
        self.post_boot_done = true;
        self.last_optimize_at = Some(now);
        self.last_compact_at = Some(now);
        true
    }

    /// Returns `true` when an off-UI `HeapOptimizeResources` sweep may run during `on_active_trim`.
    pub fn try_active_optimize(&mut self, now: Instant) -> bool {
        if let Some(prev) = self.last_optimize_at
            && now.saturating_duration_since(prev) < ACTIVE_OPTIMIZE_COOLDOWN
        {
            return false;
        }
        self.last_optimize_at = Some(now);
        true
    }

    /// Returns `true` when `App::on_rest` may run `optimize_and_compact_if_idle()` without
    /// violating the 90 s process-wide compaction cooldown.
    pub fn try_rest_compact(&mut self, now: Instant) -> bool {
        if let Some(prev) = self.last_compact_at
            && now.saturating_duration_since(prev) < REST_COMPACT_COOLDOWN
        {
            return false;
        }
        self.post_boot_done = true;
        self.last_optimize_at = Some(now);
        self.last_compact_at = Some(now);
        true
    }

    pub fn is_post_boot_done(&self) -> bool {
        self.post_boot_done
    }
}

static GATE: Mutex<ReclaimGate> = Mutex::new(ReclaimGate {
    first_frame_at: None,
    post_boot_done: false,
    last_optimize_at: None,
    last_compact_at: None,
});
static POST_BOOT_DONE_FAST: AtomicBool = AtomicBool::new(false);

/// Startup allocator & arena tuning invoked before any background worker threads spin up.
pub fn init_startup() {
    #[cfg(target_os = "linux")]
    hacbox_linux_runtime::bound_glibc_arenas();
}

/// Idle callback registered with `rune::task::on_idle`.
/// Windows (`SegmentHeap`) and macOS (`libmalloc`) scavenge pages automatically across threads;
/// Linux glibc C allocations are trimmed off-UI by `App::trim_c_heap_at_rest(true)`.
pub fn on_worker_idle() {}

/// Current OS process memory counters via `procwatch::memory_usage()` (zero heap allocations).
#[allow(dead_code)]
pub fn current_memory_usage() -> procwatch::Usage {
    procwatch::memory_usage()
}

/// Schedules off-UI Windows `HeapOptimizeResources` on a Rune task worker (never blocks UI thread
/// and never calls `EmptyWorkingSet`).
pub fn optimize_windows_heaps_bg() {
    #[cfg(target_os = "windows")]
    {
        if hacbox_win_runtime::is_heap_op_running() {
            return;
        }
        let _ = rune::task::spawn("win-heap-opt", || {
            let _ = hacbox_win_runtime::optimize_if_idle();
        });
    }
}

/// Schedules off-UI Windows `HeapOptimizeResources + HeapCompact` on a Rune task worker under
/// `hacbox_win_runtime`'s single-flight atomic guard.
pub fn compact_windows_heap_bg() {
    #[cfg(target_os = "windows")]
    {
        if hacbox_win_runtime::is_heap_op_running() {
            return;
        }
        let _ = rune::task::spawn("win-heap-compact", || {
            let _ = hacbox_win_runtime::optimize_and_compact_if_idle();
        });
    }
}

/// Passive hook invoked from `App::on_frame_drawn` driving the one-shot post-boot `SegmentHeap`
/// compaction ~15 s after the first drawn frame (1 ns atomic no-op once completed).
pub fn poll_post_boot() {
    if POST_BOOT_DONE_FAST.load(Ordering::Acquire) {
        return;
    }
    let due = {
        let mut gate = GATE.lock().unwrap_or_else(|e| e.into_inner());
        let fired = gate.poll_post_boot(Instant::now());
        if gate.is_post_boot_done() {
            POST_BOOT_DONE_FAST.store(true, Ordering::Release);
        }
        fired
    };
    if due {
        compact_windows_heap_bg();
    }
}

/// Hook for `App::on_active_trim` (~30 s sustained drawing cadence).
pub fn on_active_trim() {
    let should_opt = {
        let mut gate = GATE.lock().unwrap_or_else(|e| e.into_inner());
        gate.try_active_optimize(Instant::now())
    };
    if should_opt {
        optimize_windows_heaps_bg();
    }
}

/// Hook for `App::on_rest`: triggers cooldown-gated `SegmentHeap` compaction on Windows.
/// Returns `false` (no UI redraw requested).
pub fn on_rest() -> bool {
    #[cfg(target_os = "windows")]
    {
        let should_compact = {
            let mut gate = GATE.lock().unwrap_or_else(|e| e.into_inner());
            let ok = gate.try_rest_compact(Instant::now());
            if gate.is_post_boot_done() {
                POST_BOOT_DONE_FAST.store(true, Ordering::Release);
            }
            ok
        };
        if should_compact {
            compact_windows_heap_bg();
        }
    }
    false
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn post_boot_fires_once_after_fifteen_seconds_and_arms_rest_cooldown() {
        let t0 = Instant::now();
        let mut gate = ReclaimGate::new();

        assert!(!gate.poll_post_boot(t0));
        assert!(!gate.poll_post_boot(t0 + Duration::from_secs(14)));
        assert!(gate.poll_post_boot(t0 + Duration::from_secs(15)));
        assert!(gate.is_post_boot_done());
        // Strictly one-shot.
        assert!(!gate.poll_post_boot(t0 + Duration::from_secs(120)));

        // 90 s rest cooldown starts from the post-boot compact timestamp.
        assert!(!gate.try_rest_compact(t0 + Duration::from_secs(60)));
        assert!(!gate.try_rest_compact(t0 + Duration::from_secs(104)));
        assert!(gate.try_rest_compact(t0 + Duration::from_secs(105)));
        assert!(!gate.try_rest_compact(t0 + Duration::from_secs(150)));
        assert!(gate.try_rest_compact(t0 + Duration::from_secs(195)));
    }

    #[test]
    fn active_optimize_respects_cooldown_and_early_rest_disarms_post_boot() {
        let t0 = Instant::now();
        let mut gate = ReclaimGate::new();

        assert!(gate.try_active_optimize(t0));
        assert!(!gate.try_active_optimize(t0 + Duration::from_secs(24)));
        assert!(gate.try_active_optimize(t0 + Duration::from_secs(25)));

        // Full rest before 15 s also marks post-boot done so we don't double-compact.
        assert!(gate.try_rest_compact(t0 + Duration::from_secs(5)));
        assert!(gate.is_post_boot_done());
        assert!(!gate.poll_post_boot(t0 + Duration::from_secs(30)));
    }
}
