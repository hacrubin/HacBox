use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex};

use hacbox_platform::{PlatformResult, SessionEndHost};

pub const WM_QUERYENDSESSION_MSG: u32 = 0x0011;
pub const WM_ENDSESSION_MSG: u32 = 0x0016;

/// Platform-neutral state machine mirroring Win32 `WM_QUERYENDSESSION` / `WM_ENDSESSION`
/// semantics so both the real Win32 WndProc and cross-OS unit tests share the exact logic.
///
/// - `WM_QUERYENDSESSION`: returns `1` (allow shutdown) WITHOUT invoking destructive cleanup,
///   because the user or another app can still cancel Windows shutdown.
/// - `WM_ENDSESSION` with `wparam == 0`: shutdown was cancelled -> no-op, returns `0`.
/// - `WM_ENDSESSION` with `wparam != 0`: confirmed logoff/shutdown -> synchronously invokes
///   `on_end` AT MOST ONCE, returns `0`.
pub struct SessionEndDispatcher {
    on_end: Arc<dyn Fn() + Send + Sync>,
    triggered: AtomicBool,
}

impl SessionEndDispatcher {
    pub fn new(on_end: Arc<dyn Fn() + Send + Sync>) -> Self {
        Self {
            on_end,
            triggered: AtomicBool::new(false),
        }
    }

    /// Handles a Win32 message; returns `Some(lresult)` if handled, or `None` to pass to `DefWindowProcW`.
    pub fn handle_message(&self, msg: u32, wparam: usize) -> Option<isize> {
        match msg {
            WM_QUERYENDSESSION_MSG => {
                // Non-destructive! Never clear WinINet proxy during query phase.
                Some(1)
            }
            WM_ENDSESSION_MSG => {
                if wparam != 0 {
                    self.trigger_once();
                }
                Some(0)
            }
            _ => None,
        }
    }

    pub fn trigger_once(&self) {
        if !self.triggered.swap(true, Ordering::AcqRel) {
            (self.on_end)();
        }
    }

    pub fn was_triggered(&self) -> bool {
        self.triggered.load(Ordering::Acquire)
    }
}

/// Dedicated Win32 hidden unparented top-level (`WS_POPUP`, NEVER `HWND_MESSAGE`) window
/// watcher catching Windows `WM_QUERYENDSESSION` and `WM_ENDSESSION` even when all Rune UI
/// windows are closed in `TRAY` lightweight mode.
///
/// Closes the verified gap in `anomalyco/rune` (whose `power/win32.rs` only handles
/// `WM_POWERBROADCAST` + `WM_WTSSESSION_CHANGE` and `on_quit_request` is macOS-only).
pub struct Win32SessionEndWatcher {
    inner: Mutex<Option<WatcherHandle>>,
}

impl Default for Win32SessionEndWatcher {
    fn default() -> Self {
        Self::new()
    }
}

impl Win32SessionEndWatcher {
    pub fn new() -> Self {
        Self {
            inner: Mutex::new(None),
        }
    }
}

#[cfg(windows)]
mod win32_impl {
    use super::*;
    use std::collections::HashMap;
    use std::ffi::OsStr;
    use std::os::windows::ffi::OsStrExt;
    use std::sync::{OnceLock, RwLock, mpsc};
    use std::thread::{self, JoinHandle, ThreadId};

    use hacbox_platform::PlatformError;
    use windows_sys::Win32::Foundation::{
        ERROR_CLASS_ALREADY_EXISTS, GetLastError, HWND, LPARAM, LRESULT, WPARAM,
    };
    use windows_sys::Win32::System::LibraryLoader::GetModuleHandleW;
    use windows_sys::Win32::UI::WindowsAndMessaging::{
        CreateWindowExW, DefWindowProcW, DestroyWindow, DispatchMessageW, GetMessageW, MSG,
        PostMessageW, PostQuitMessage, RegisterClassExW, TranslateMessage, WM_CLOSE, WM_DESTROY,
        WNDCLASSEXW, WS_POPUP,
    };

    const CLASS_NAME: &str = "HacBoxDesktopSessionEndWatcher";

    fn watchers() -> &'static RwLock<HashMap<usize, Arc<SessionEndDispatcher>>> {
        static MAP: OnceLock<RwLock<HashMap<usize, Arc<SessionEndDispatcher>>>> = OnceLock::new();
        MAP.get_or_init(|| RwLock::new(HashMap::new()))
    }

    unsafe extern "system" fn session_wnd_proc(
        hwnd: HWND,
        msg: u32,
        wparam: WPARAM,
        lparam: LPARAM,
    ) -> LRESULT {
        match msg {
            WM_QUERYENDSESSION_MSG => 1,
            WM_ENDSESSION_MSG => {
                if wparam != 0 {
                    let dispatcher = watchers()
                        .read()
                        .ok()
                        .and_then(|m| m.get(&(hwnd as usize)).cloned());
                    if let Some(d) = dispatcher {
                        d.trigger_once();
                    }
                }
                0
            }
            WM_CLOSE => {
                // SAFETY: Valid HWND belonging to this thread's message loop.
                unsafe { DestroyWindow(hwnd) };
                0
            }
            WM_DESTROY => {
                // SAFETY: Exits `GetMessageW` loop on this dedicated thread.
                unsafe { PostQuitMessage(0) };
                0
            }
            _ => {
                // SAFETY: Standard fallback window procedure.
                unsafe { DefWindowProcW(hwnd, msg, wparam, lparam) }
            }
        }
    }

    fn ensure_class_registered() -> Result<Vec<u16>, PlatformError> {
        static REG_RESULT: OnceLock<Result<(), String>> = OnceLock::new();
        let wide: Vec<u16> = OsStr::new(CLASS_NAME)
            .encode_wide()
            .chain(std::iter::once(0))
            .collect();
        let res = REG_RESULT.get_or_init(|| {
            // SAFETY: Valid null module handle & zeroed WNDCLASSEXW struct.
            let hinst = unsafe { GetModuleHandleW(std::ptr::null()) };
            let wc = WNDCLASSEXW {
                cbSize: std::mem::size_of::<WNDCLASSEXW>() as u32,
                style: 0,
                lpfnWndProc: Some(session_wnd_proc),
                cbClsExtra: 0,
                cbWndExtra: 0,
                hInstance: hinst,
                hIcon: std::ptr::null_mut(),
                hCursor: std::ptr::null_mut(),
                hbrBackground: std::ptr::null_mut(),
                lpszMenuName: std::ptr::null(),
                lpszClassName: wide.as_ptr(),
                hIconSm: std::ptr::null_mut(),
            };
            // SAFETY: Class struct and wide name live through registration call.
            let atom = unsafe { RegisterClassExW(&wc) };
            if atom == 0 {
                let err = unsafe { GetLastError() };
                if err != ERROR_CLASS_ALREADY_EXISTS {
                    return Err(format!("RegisterClassExW failed with win32 error {err}"));
                }
            }
            Ok(())
        });
        match res {
            Ok(()) => Ok(wide),
            Err(e) => Err(PlatformError::Other(e.clone())),
        }
    }

    pub(super) struct WatcherHandle {
        hwnd_raw: usize,
        thread_id: ThreadId,
        join: Option<JoinHandle<()>>,
    }

    impl WatcherHandle {
        pub(super) fn spawn(on_end: Arc<dyn Fn() + Send + Sync>) -> PlatformResult<Self> {
            let class_wide = ensure_class_registered()?;
            let dispatcher = Arc::new(SessionEndDispatcher::new(on_end));
            let (tx, rx) = mpsc::channel::<Result<(usize, ThreadId), PlatformError>>();

            let join = thread::Builder::new()
                .name("hacbox-win32-session-end".into())
                .spawn(move || {
                    // SAFETY: Null module handle & registered class name.
                    let hinst = unsafe { GetModuleHandleW(std::ptr::null()) };
                    // Top-level unparented hidden WS_POPUP window (NOT HWND_MESSAGE!) so Windows
                    // delivers broadcast WM_QUERYENDSESSION / WM_ENDSESSION messages.
                    let hwnd = unsafe {
                        CreateWindowExW(
                            0,
                            class_wide.as_ptr(),
                            std::ptr::null(),
                            WS_POPUP,
                            0,
                            0,
                            0,
                            0,
                            std::ptr::null_mut(),
                            std::ptr::null_mut(),
                            hinst,
                            std::ptr::null(),
                        )
                    };
                    if hwnd.is_null() {
                        let err = unsafe { GetLastError() };
                        let _ = tx.send(Err(PlatformError::Other(format!(
                            "CreateWindowExW failed with win32 error {err}"
                        ))));
                        return;
                    }
                    let hwnd_key = hwnd as usize;
                    if let Ok(mut map) = watchers().write() {
                        map.insert(hwnd_key, dispatcher);
                    }
                    let _ = tx.send(Ok((hwnd_key, thread::current().id())));

                    let mut msg: MSG = unsafe { std::mem::zeroed() };
                    loop {
                        // SAFETY: Valid MSG pointer on this window's thread.
                        let ret = unsafe { GetMessageW(&mut msg, std::ptr::null_mut(), 0, 0) };
                        if ret <= 0 {
                            break;
                        }
                        unsafe {
                            TranslateMessage(&msg);
                            DispatchMessageW(&msg);
                        }
                    }

                    if let Ok(mut map) = watchers().write() {
                        map.remove(&hwnd_key);
                    }
                })
                .map_err(|e| {
                    PlatformError::Other(format!("failed to spawn session watcher: {e}"))
                })?;

            match rx.recv() {
                Ok(Ok((hwnd_raw, thread_id))) => Ok(Self {
                    hwnd_raw,
                    thread_id,
                    join: Some(join),
                }),
                Ok(Err(e)) => {
                    let _ = join.join();
                    Err(e)
                }
                Err(_) => {
                    let _ = join.join();
                    Err(PlatformError::Other(
                        "session watcher thread terminated before creating window".into(),
                    ))
                }
            }
        }

        pub(super) fn stop(mut self) {
            let hwnd = self.hwnd_raw as HWND;
            if !hwnd.is_null() {
                // SAFETY: Posting WM_CLOSE to a live HWND is thread-safe.
                unsafe { PostMessageW(hwnd, WM_CLOSE, 0, 0) };
            }
            if let Some(handle) = self.join.take()
                && thread::current().id() != self.thread_id
            {
                let _ = handle.join();
            }
        }
    }

    impl Drop for WatcherHandle {
        fn drop(&mut self) {
            let hwnd = self.hwnd_raw as HWND;
            if !hwnd.is_null() {
                unsafe { PostMessageW(hwnd, WM_CLOSE, 0, 0) };
            }
            if let Some(handle) = self.join.take()
                && thread::current().id() != self.thread_id
            {
                let _ = handle.join();
            }
        }
    }
}

#[cfg(not(windows))]
mod win32_impl {
    use super::*;

    pub(super) struct WatcherHandle;

    impl WatcherHandle {
        pub(super) fn spawn(_on_end: Arc<dyn Fn() + Send + Sync>) -> PlatformResult<Self> {
            Ok(Self)
        }

        pub(super) fn stop(self) {}
    }
}

use win32_impl::WatcherHandle;

impl SessionEndHost for Win32SessionEndWatcher {
    fn start(&self, on_session_end: Arc<dyn Fn() + Send + Sync>) -> PlatformResult<()> {
        let mut slot = self.inner.lock().unwrap();
        if slot.is_some() {
            return Ok(());
        }
        *slot = Some(WatcherHandle::spawn(on_session_end)?);
        Ok(())
    }

    fn stop(&self) {
        if let Some(handle) = self.inner.lock().unwrap().take() {
            handle.stop();
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::sync::atomic::AtomicUsize;

    #[test]
    fn query_end_session_is_non_destructive_and_end_session_runs_once() {
        let calls = Arc::new(AtomicUsize::new(0));
        let calls_ref = Arc::clone(&calls);
        let dispatcher = SessionEndDispatcher::new(Arc::new(move || {
            calls_ref.fetch_add(1, Ordering::SeqCst);
        }));

        // WM_QUERYENDSESSION returns 1 and MUST NOT clear proxy
        assert_eq!(
            dispatcher.handle_message(WM_QUERYENDSESSION_MSG, 0),
            Some(1)
        );
        assert_eq!(calls.load(Ordering::SeqCst), 0);

        // Cancelled shutdown (wParam == 0) MUST NOT clear proxy
        assert_eq!(dispatcher.handle_message(WM_ENDSESSION_MSG, 0), Some(0));
        assert_eq!(calls.load(Ordering::SeqCst), 0);

        // Confirmed shutdown (wParam == 1) clears proxy synchronously once
        assert_eq!(dispatcher.handle_message(WM_ENDSESSION_MSG, 1), Some(0));
        assert_eq!(calls.load(Ordering::SeqCst), 1);

        // Repeated WM_ENDSESSION is idempotent
        assert_eq!(dispatcher.handle_message(WM_ENDSESSION_MSG, 1), Some(0));
        assert_eq!(calls.load(Ordering::SeqCst), 1);
    }

    #[cfg(windows)]
    #[test]
    fn real_win32_hidden_session_watcher_starts_and_stops_cleanly() {
        let watcher = Win32SessionEndWatcher::new();
        watcher.start(Arc::new(|| {})).unwrap();
        watcher.stop();
    }
}
