//! Windows `SegmentHeap` / process-heap reclamation primitives modeled 1:1 on OpenCode's
//! `shell/memory_reclaim` maintenance pass:
//! - [`optimize_windows_heaps`]: `HeapSetInformation(NULL, HeapOptimizeResources, ...)` to trim
//!   front-end LFH/VS caches and decommit already-freed pages across eligible process heaps.
//! - [`compact_process_heap`]: `HeapCompact(GetProcessHeap(), 0)` to coalesce and decommit freed
//!   backend subsegments on the default Windows process heap.
//! - Single-flight atomic [`WIN_HEAP_OPT_RUNNING`] guard ([`try_acquire_heap_op`],
//!   [`optimize_if_idle`], [`optimize_and_compact_if_idle`]) so concurrent background/rest sweeps
//!   never contend on internal Windows heap locks.
//! - NEVER calls `EmptyWorkingSet` or `SetProcessWorkingSetSizeEx`.

use std::sync::atomic::{AtomicBool, Ordering};

static WIN_HEAP_OPT_RUNNING: AtomicBool = AtomicBool::new(false);

/// RAII token holding the single-flight Windows heap optimization/compaction slot.
///
/// Releases [`WIN_HEAP_OPT_RUNNING`] automatically on drop (including unwind).
#[derive(Debug)]
pub struct WinHeapOpGuard {
    _private: (),
}

impl Drop for WinHeapOpGuard {
    fn drop(&mut self) {
        WIN_HEAP_OPT_RUNNING.store(false, Ordering::Release);
    }
}

/// Attempts to acquire the single-flight Windows heap maintenance slot without blocking.
///
/// Returns `None` if another optimization or compaction pass is already running.
pub fn try_acquire_heap_op() -> Option<WinHeapOpGuard> {
    WIN_HEAP_OPT_RUNNING
        .compare_exchange(false, true, Ordering::AcqRel, Ordering::Acquire)
        .ok()
        .map(|_| WinHeapOpGuard { _private: () })
}

/// Returns `true` while a Windows heap optimization or compaction pass is currently active.
pub fn is_heap_op_running() -> bool {
    WIN_HEAP_OPT_RUNNING.load(Ordering::Acquire)
}

/// Trims front-end LFH/VS allocation caches and decommits already-freed pages across eligible
/// Windows process heaps via `HeapSetInformation(NULL, HeapOptimizeResources, ...)` without
/// calling `HeapCompact`, `EmptyWorkingSet`, or `SetProcessWorkingSetSizeEx`.
///
/// No-op on non-Windows targets.
#[cfg(windows)]
pub fn optimize_windows_heaps() {
    // SAFETY: Passing a null heap handle with `HeapOptimizeResources` is the documented Win32 form
    // to trim front-end allocation caches across all eligible heaps in the current process; `info`
    // is stack-initialized with `HEAP_OPTIMIZE_RESOURCES_CURRENT_VERSION` and its exact byte size.
    unsafe {
        use windows_sys::Win32::System::Memory::{HeapOptimizeResources, HeapSetInformation};
        use windows_sys::Win32::System::SystemServices::{
            HEAP_OPTIMIZE_RESOURCES_CURRENT_VERSION, HEAP_OPTIMIZE_RESOURCES_INFORMATION,
        };
        let info = HEAP_OPTIMIZE_RESOURCES_INFORMATION {
            Version: HEAP_OPTIMIZE_RESOURCES_CURRENT_VERSION,
            Flags: 0,
        };
        let _ = HeapSetInformation(
            std::ptr::null_mut(),
            HeapOptimizeResources,
            std::ptr::from_ref(&info).cast(),
            std::mem::size_of::<HEAP_OPTIMIZE_RESOURCES_INFORMATION>(),
        );
    }
}

/// No-op on non-Windows targets.
#[cfg(not(windows))]
pub fn optimize_windows_heaps() {}

/// Coalesces and decommits freed backend subsegments on the default Windows process heap via
/// `HeapCompact(GetProcessHeap(), 0)` (never calling `EmptyWorkingSet` or
/// `SetProcessWorkingSetSizeEx`).
///
/// No-op on non-Windows targets.
#[cfg(windows)]
pub fn compact_process_heap() {
    // SAFETY: `GetProcessHeap()` returns the current process's default heap handle (checked
    // non-null), which remains valid for the entire lifetime of the process; `HeapCompact` safely
    // acquires the heap lock before coalescing and decommitting freed backend subsegments.
    unsafe {
        use windows_sys::Win32::System::Memory::{GetProcessHeap, HeapCompact};
        let heap = GetProcessHeap();
        if !heap.is_null() {
            let _ = HeapCompact(heap, 0);
        }
    }
}

/// No-op on non-Windows targets.
#[cfg(not(windows))]
pub fn compact_process_heap() {}

/// Acquires the single-flight guard non-blockingly and runs [`optimize_windows_heaps`].
///
/// Returns `true` if the optimization ran, or `false` if skipped because another heap pass is
/// already in flight.
pub fn optimize_if_idle() -> bool {
    let Some(_guard) = try_acquire_heap_op() else {
        return false;
    };
    optimize_windows_heaps();
    true
}

/// Acquires the single-flight guard non-blockingly and runs [`optimize_windows_heaps`] followed by
/// [`compact_process_heap`].
///
/// Returns `true` if the optimize+compact pass ran, or `false` if skipped because another heap
/// pass is already in flight.
pub fn optimize_and_compact_if_idle() -> bool {
    let Some(_guard) = try_acquire_heap_op() else {
        return false;
    };
    optimize_windows_heaps();
    compact_process_heap();
    true
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn single_flight_heap_guard_blocks_overlap_and_runs_cleanly_when_idle() {
        let guard = try_acquire_heap_op().expect("acquire heap guard");
        assert!(is_heap_op_running());
        assert!(try_acquire_heap_op().is_none());
        assert!(!optimize_if_idle());
        assert!(!optimize_and_compact_if_idle());
        drop(guard);

        assert!(!is_heap_op_running());
        assert!(optimize_if_idle());
        assert!(!is_heap_op_running());
        assert!(optimize_and_compact_if_idle());
        assert!(!is_heap_op_running());
    }
}
