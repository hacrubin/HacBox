pub mod bypass;
pub mod heap;
pub mod lightweight;
pub mod session_end;
pub mod sysproxy;
pub mod sysproxy_watch;
pub mod updater_plan;

pub use bypass::{extract_direct_bypass_arg, resolve_active_scoped_rules};
pub use heap::{
    WinHeapOpGuard, compact_process_heap, is_heap_op_running, optimize_and_compact_if_idle,
    optimize_if_idle, optimize_windows_heaps, try_acquire_heap_op,
};
pub use lightweight::{
    DesktopShellCoordinator, LIGHTWEIGHT_MAX_RETRY_DELAY_MS, LIGHTWEIGHT_RETRY_DELAY_MS,
    LightweightAction, LightweightController, LightweightMode, LightweightResult,
    clamp_lightweight_delay_sec,
};
pub use session_end::{
    SessionEndDispatcher, WM_ENDSESSION_MSG, WM_QUERYENDSESSION_MSG, Win32SessionEndWatcher,
};
pub use sysproxy::{
    HelperError, PROXY_CHANGED_EXIT_CODE, PROXY_NOT_APPLIED_EXIT_CODE,
    PROXY_RECOVERY_DEFERRED_EXIT_CODE, ProxyTarget, RETRY_DELAYS_MS, SysProxyCommand,
    SysProxyEngine, UserSessionSysProxy, VERIFY_DELAY_MS,
};
pub use sysproxy_watch::Win32SystemProxyWatcher;
pub use updater_plan::{
    WindowsNativeUpdateApplier, WindowsUpdatePlan, WindowsUpdatePlanInput,
    build_windows_update_plan,
};
