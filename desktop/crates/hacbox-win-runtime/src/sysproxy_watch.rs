//! Event-driven Windows user-session system proxy watcher (`RegNotifyChangeKeyValue`).
//!
//! Strictly read-only: opens `HKCU\Software\Microsoft\Windows\CurrentVersion\Internet Settings`
//! with `KEY_NOTIFY` and waits in kernel space (`WaitForMultipleObjects`) for changes to
//! `ProxyEnable`, `ProxyServer`, `AutoConfigURL`, or `Connections\DefaultConnectionSettings`.
//! Consumes 0% CPU while idle, coalesces rapid write bursts via a 250ms debounce window
//! (capped at 1000ms), and shuts down immediately when signaled via `stop()`.

#[cfg(windows)]
use std::time::Duration;

#[cfg(windows)]
const DEBOUNCE_MS: u32 = 250;
#[cfg(windows)]
const MAX_COALESCE: Duration = Duration::from_millis(1_000);

#[cfg(windows)]
mod imp {
    use std::ptr::{null, null_mut};
    use std::sync::{Arc, Mutex};
    use std::thread::{self, JoinHandle};
    use std::time::Instant;

    use hacbox_platform::{PlatformError, PlatformResult, SystemProxyWatcher};
    use windows_sys::Win32::Foundation::{
        CloseHandle, ERROR_SUCCESS, HANDLE, WAIT_OBJECT_0, WAIT_TIMEOUT,
    };
    use windows_sys::Win32::System::Registry::{
        HKEY, HKEY_CURRENT_USER, KEY_NOTIFY, REG_NOTIFY_CHANGE_LAST_SET, REG_NOTIFY_CHANGE_NAME,
        RegCloseKey, RegNotifyChangeKeyValue, RegOpenKeyExW,
    };
    use windows_sys::Win32::System::Threading::{
        CreateEventW, INFINITE, SetEvent, WaitForMultipleObjects,
    };

    use super::{DEBOUNCE_MS, MAX_COALESCE};

    const INTERNET_SETTINGS_SUBKEY: &str =
        "Software\\Microsoft\\Windows\\CurrentVersion\\Internet Settings";

    struct KeyGuard(HKEY);

    impl Drop for KeyGuard {
        fn drop(&mut self) {
            if !self.0.is_null() {
                unsafe {
                    RegCloseKey(self.0);
                }
            }
        }
    }

    struct HandleGuard(HANDLE);

    impl Drop for HandleGuard {
        fn drop(&mut self) {
            if !self.0.is_null() {
                unsafe {
                    CloseHandle(self.0);
                }
            }
        }
    }

    struct WatcherState {
        stop_event: usize,
        join: Option<JoinHandle<()>>,
    }

    /// Watches `HKCU\...\Internet Settings` (and `Connections` subtree) for external proxy edits.
    pub struct Win32SystemProxyWatcher {
        inner: Mutex<Option<WatcherState>>,
    }

    impl Default for Win32SystemProxyWatcher {
        fn default() -> Self {
            Self::new()
        }
    }

    impl Win32SystemProxyWatcher {
        pub fn new() -> Self {
            Self {
                inner: Mutex::new(None),
            }
        }
    }

    fn open_internet_settings_key() -> Result<KeyGuard, u32> {
        let wide: Vec<u16> = INTERNET_SETTINGS_SUBKEY
            .encode_utf16()
            .chain(std::iter::once(0))
            .collect();
        let mut hkey: HKEY = null_mut();
        let rc =
            unsafe { RegOpenKeyExW(HKEY_CURRENT_USER, wide.as_ptr(), 0, KEY_NOTIFY, &mut hkey) };
        if rc != ERROR_SUCCESS || hkey.is_null() {
            return Err(rc);
        }
        Ok(KeyGuard(hkey))
    }

    fn arm_notify(hkey: HKEY, notify_event: HANDLE) -> Result<(), u32> {
        // Watch subtree (`bWatchSubtree = 1`) so edits to
        // `Connections\DefaultConnectionSettings` (used by WinINet / Windows Settings /
        // modern proxy apps) wake the watcher immediately as well.
        let rc = unsafe {
            RegNotifyChangeKeyValue(
                hkey,
                1,
                REG_NOTIFY_CHANGE_LAST_SET | REG_NOTIFY_CHANGE_NAME,
                notify_event,
                1,
            )
        };
        if rc != ERROR_SUCCESS {
            return Err(rc);
        }
        Ok(())
    }

    impl SystemProxyWatcher for Win32SystemProxyWatcher {
        fn start(&self, on_change: Arc<dyn Fn() + Send + Sync>) -> PlatformResult<()> {
            let mut slot = self.inner.lock().unwrap();
            if slot.is_some() {
                return Ok(());
            }

            let hkey = open_internet_settings_key().map_err(|rc| {
                PlatformError::Other(format!(
                    "RegOpenKeyExW(Internet Settings, KEY_NOTIFY) failed with code {rc}"
                ))
            })?;

            let stop_event = unsafe { CreateEventW(null(), 1, 0, null()) };
            if stop_event.is_null() {
                return Err(PlatformError::Other(
                    "CreateEventW(stop_event) failed".to_string(),
                ));
            }
            let notify_event = unsafe { CreateEventW(null(), 0, 0, null()) };
            if notify_event.is_null() {
                unsafe {
                    CloseHandle(stop_event);
                }
                return Err(PlatformError::Other(
                    "CreateEventW(notify_event) failed".to_string(),
                ));
            }

            let hkey_raw = hkey.0 as usize;
            std::mem::forget(hkey); // Ownership transfers into worker thread.
            let stop_raw = stop_event as usize;
            let notify_raw = notify_event as usize;

            let join = thread::Builder::new()
                .name("hacbox-win-sysproxy-watch".to_string())
                .spawn(move || {
                    let mut key_guard = KeyGuard(hkey_raw as HKEY);
                    let notify_guard = HandleGuard(notify_raw as HANDLE);
                    let stop_h = stop_raw as HANDLE;
                    let handles = [stop_h, notify_guard.0];

                    let mut armed = arm_notify(key_guard.0, notify_guard.0).is_ok();
                    loop {
                        if !armed {
                            // Back off briefly while still honoring immediate stop_event.
                            let w = unsafe { WaitForMultipleObjects(1, handles.as_ptr(), 0, 500) };
                            if w == WAIT_OBJECT_0 {
                                break;
                            }
                            match open_internet_settings_key() {
                                Ok(new_key) => {
                                    key_guard = new_key;
                                    if arm_notify(key_guard.0, notify_guard.0).is_err() {
                                        break;
                                    }
                                }
                                Err(_) => break,
                            }
                        }

                        let wait_res =
                            unsafe { WaitForMultipleObjects(2, handles.as_ptr(), 0, INFINITE) };
                        if wait_res == WAIT_OBJECT_0 {
                            break;
                        }
                        if wait_res != WAIT_OBJECT_0 + 1 {
                            armed = false;
                            continue;
                        }

                        // Re-arm BEFORE debouncing and invoking `on_change` so no registry edit
                        // arriving during debounce or callback execution can be missed.
                        armed = arm_notify(key_guard.0, notify_guard.0).is_ok();

                        let burst_start = Instant::now();
                        let mut stopped = false;
                        while armed {
                            let elapsed = burst_start.elapsed();
                            if elapsed >= MAX_COALESCE {
                                break;
                            }
                            let rem_cap = (MAX_COALESCE - elapsed)
                                .as_millis()
                                .min(u128::from(DEBOUNCE_MS))
                                as u32;
                            if rem_cap == 0 {
                                break;
                            }
                            let w =
                                unsafe { WaitForMultipleObjects(2, handles.as_ptr(), 0, rem_cap) };
                            if w == WAIT_OBJECT_0 {
                                stopped = true;
                                break;
                            } else if w == WAIT_OBJECT_0 + 1 {
                                armed = arm_notify(key_guard.0, notify_guard.0).is_ok();
                                continue;
                            } else if w == WAIT_TIMEOUT {
                                break;
                            } else {
                                armed = false;
                                break;
                            }
                        }
                        if stopped {
                            break;
                        }

                        on_change();
                    }
                })
                .map_err(|err| {
                    unsafe {
                        RegCloseKey(hkey_raw as HKEY);
                        CloseHandle(notify_raw as HANDLE);
                        CloseHandle(stop_raw as HANDLE);
                    }
                    PlatformError::Io(err)
                })?;

            *slot = Some(WatcherState {
                stop_event: stop_raw,
                join: Some(join),
            });
            Ok(())
        }

        fn stop(&self) {
            let state = self.inner.lock().unwrap().take();
            if let Some(mut st) = state {
                unsafe {
                    SetEvent(st.stop_event as HANDLE);
                }
                if let Some(join) = st.join.take() {
                    let _ = join.join();
                }
                // Worker has exited; safe to close `stop_event` now with zero UAF.
                unsafe {
                    CloseHandle(st.stop_event as HANDLE);
                }
            }
        }
    }

    impl Drop for Win32SystemProxyWatcher {
        fn drop(&mut self) {
            self.stop();
        }
    }

    #[cfg(test)]
    mod tests {
        use std::sync::atomic::{AtomicUsize, Ordering};
        use std::time::Duration;

        use super::*;

        #[test]
        fn win32_watcher_starts_and_stops_cleanly() {
            let watcher = Win32SystemProxyWatcher::new();
            let hits = Arc::new(AtomicUsize::new(0));
            let hits_cb = Arc::clone(&hits);
            watcher
                .start(Arc::new(move || {
                    hits_cb.fetch_add(1, Ordering::SeqCst);
                }))
                .expect("start Win32 system proxy watcher");
            // Second start must be an idempotent no-op.
            watcher.start(Arc::new(|| {})).expect("idempotent start");
            thread::sleep(Duration::from_millis(30));
            let started = Instant::now();
            watcher.stop();
            assert!(
                started.elapsed() < Duration::from_secs(2),
                "stop() must wake WaitForMultipleObjects immediately"
            );
            // Second stop must be an idempotent no-op.
            watcher.stop();
            let _ = hits.load(Ordering::SeqCst);
        }
    }
}

#[cfg(not(windows))]
mod imp {
    use std::sync::Arc;

    use hacbox_platform::{PlatformResult, SystemProxyWatcher};

    #[derive(Debug, Default)]
    pub struct Win32SystemProxyWatcher;

    impl Win32SystemProxyWatcher {
        pub fn new() -> Self {
            Self
        }
    }

    impl SystemProxyWatcher for Win32SystemProxyWatcher {
        fn start(&self, _on_change: Arc<dyn Fn() + Send + Sync>) -> PlatformResult<()> {
            Ok(())
        }

        fn stop(&self) {}
    }
}

pub use imp::Win32SystemProxyWatcher;
