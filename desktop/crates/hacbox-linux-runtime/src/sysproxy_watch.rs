//! Event-driven Linux desktop system proxy watcher (GNOME `dconf watch` / `gsettings monitor` +
//! KDE `kioslaverc` `inotify`).
//!
//! Strictly read-only and zero-CPU while idle: listens for desktop-environment proxy
//! mutations, coalesces rapid write bursts through a 250ms debounce window (capped at
//! 1000ms), and cleans up child processes and file descriptors synchronously on `stop()`.

use std::sync::Arc;
#[cfg(any(target_os = "linux", test))]
use std::sync::{Condvar, Mutex};
#[cfg(any(target_os = "linux", test))]
use std::thread::{self, JoinHandle};
#[cfg(any(target_os = "linux", test))]
use std::time::{Duration, Instant};

#[cfg(target_os = "linux")]
const DEBOUNCE: Duration = Duration::from_millis(250);
#[cfg(target_os = "linux")]
const MAX_COALESCE: Duration = Duration::from_millis(1_000);

/// Returns `true` when an `inotify` filename inside `$XDG_CONFIG_HOME` / `~/.config`
/// corresponds to KDE's KIO proxy configuration file (`kioslaverc`).
pub fn is_kde_proxy_config_filename(name: &str) -> bool {
    name == "kioslaverc"
}

/// Shared debounce/coalesce worker that folds rapid bursts of OS change events into
/// a single `on_change()` invocation with clean, immediate shutdown.
#[cfg(any(target_os = "linux", test))]
struct ChangeCoalescer {
    state: Arc<(Mutex<CoalescerState>, Condvar)>,
    join: Mutex<Option<JoinHandle<()>>>,
}

#[cfg(any(target_os = "linux", test))]
struct CoalescerState {
    stopped: bool,
    pending: bool,
    first_at: Option<Instant>,
    last_at: Option<Instant>,
}

#[cfg(any(target_os = "linux", test))]
impl ChangeCoalescer {
    fn start(
        debounce: Duration,
        max_coalesce: Duration,
        on_change: Arc<dyn Fn() + Send + Sync>,
    ) -> std::io::Result<Arc<Self>> {
        let state = Arc::new((
            Mutex::new(CoalescerState {
                stopped: false,
                pending: false,
                first_at: None,
                last_at: None,
            }),
            Condvar::new(),
        ));
        let st_bg = Arc::clone(&state);
        let join = thread::Builder::new()
            .name("hacbox-linux-sysproxy-coalesce".to_string())
            .spawn(move || {
                let (lock, cv) = &*st_bg;
                loop {
                    let mut guard = lock.lock().unwrap();
                    while !guard.stopped && !guard.pending {
                        guard = cv.wait(guard).unwrap();
                    }
                    if guard.stopped {
                        break;
                    }
                    let now = Instant::now();
                    let first = guard.first_at.unwrap_or(now);
                    let last = guard.last_at.unwrap_or(now);
                    let quiet_deadline = last + debounce;
                    let cap_deadline = first + max_coalesce;
                    let deadline = quiet_deadline.min(cap_deadline);
                    if now < deadline {
                        let wait_for = deadline.saturating_duration_since(now);
                        let (next_guard, _) = cv.wait_timeout(guard, wait_for).unwrap();
                        drop(next_guard);
                        continue;
                    }
                    guard.pending = false;
                    guard.first_at = None;
                    guard.last_at = None;
                    drop(guard);
                    on_change();
                }
            })?;
        Ok(Arc::new(Self {
            state,
            join: Mutex::new(Some(join)),
        }))
    }

    fn notify(&self) {
        let (lock, cv) = &*self.state;
        let mut guard = lock.lock().unwrap();
        if guard.stopped {
            return;
        }
        let now = Instant::now();
        if !guard.pending {
            guard.pending = true;
            guard.first_at = Some(now);
        }
        guard.last_at = Some(now);
        cv.notify_one();
    }

    fn stop(&self) {
        let (lock, cv) = &*self.state;
        {
            let mut guard = lock.lock().unwrap();
            guard.stopped = true;
            cv.notify_all();
        }
        if let Some(join) = self.join.lock().unwrap().take() {
            let _ = join.join();
        }
    }
}

#[cfg(target_os = "linux")]
mod imp {
    use std::ffi::{CStr, CString};
    use std::io::{BufRead, BufReader};
    use std::os::unix::ffi::OsStrExt;
    use std::path::PathBuf;
    use std::process::{Child, Command, Stdio};
    use std::sync::atomic::{AtomicBool, Ordering};
    use std::sync::{Arc, Mutex};
    use std::thread::{self, JoinHandle};

    use hacbox_platform::{PlatformError, PlatformResult, SystemProxyWatcher};

    use super::{ChangeCoalescer, DEBOUNCE, MAX_COALESCE, is_kde_proxy_config_filename};

    struct WatcherRuntime {
        stopped: Arc<AtomicBool>,
        coalescer: Arc<ChangeCoalescer>,
        gsettings_child: Arc<Mutex<Option<Child>>>,
        gsettings_join: Option<JoinHandle<()>>,
        kde_stop_wr_fd: Option<libc::c_int>,
        kde_join: Option<JoinHandle<()>>,
    }

    pub struct LinuxSystemProxyWatcher {
        inner: Mutex<Option<WatcherRuntime>>,
    }

    impl Default for LinuxSystemProxyWatcher {
        fn default() -> Self {
            Self::new()
        }
    }

    impl LinuxSystemProxyWatcher {
        pub fn new() -> Self {
            Self {
                inner: Mutex::new(None),
            }
        }
    }

    fn resolve_kde_config_dir() -> Option<PathBuf> {
        if let Some(xdg) = std::env::var_os("XDG_CONFIG_HOME")
            && !xdg.is_empty()
        {
            let p = PathBuf::from(xdg);
            if p.is_dir() {
                return Some(p);
            }
        }
        if let Some(home) = std::env::var_os("HOME")
            && !home.is_empty()
        {
            let p = PathBuf::from(home).join(".config");
            if p.is_dir() {
                return Some(p);
            }
        }
        None
    }

    fn spawn_gsettings_monitor(
        stopped: Arc<AtomicBool>,
        coalescer: Arc<ChangeCoalescer>,
    ) -> (Arc<Mutex<Option<Child>>>, Option<JoinHandle<()>>) {
        let child_slot: Arc<Mutex<Option<Child>>> = Arc::new(Mutex::new(None));
        // The parent GSettings schema misses http/https/socks host and
        // port edits. Watch the whole proxy subtree with a single process.
        let monitor = |program: &str, args: &[&str]| {
            Command::new(program)
                .args(args)
                .stdin(Stdio::null())
                .stdout(Stdio::piped())
                .stderr(Stdio::null())
                .spawn()
        };
        let mut child = match monitor("dconf", &["watch", "/system/proxy/"])
            .or_else(|_| monitor("gsettings", &["monitor", "org.gnome.system.proxy"]))
        {
            Ok(ch) => ch,
            Err(_) => return (child_slot, None),
        };
        let Some(stdout) = child.stdout.take() else {
            let _ = child.kill();
            let _ = child.wait();
            return (child_slot, None);
        };
        *child_slot.lock().unwrap() = Some(child);
        let child_bg = Arc::clone(&child_slot);
        let join = thread::Builder::new()
            .name("hacbox-linux-gsettings-watch".to_string())
            .spawn(move || {
                let mut reader = BufReader::new(stdout);
                let mut line = String::new();
                while !stopped.load(Ordering::Acquire) {
                    line.clear();
                    match reader.read_line(&mut line) {
                        Ok(0) => break,
                        Ok(_) => {
                            if !stopped.load(Ordering::Acquire) {
                                coalescer.notify();
                            }
                        }
                        Err(_) => break,
                    }
                }
                if let Some(mut ch) = child_bg.lock().unwrap().take() {
                    let _ = ch.kill();
                    let _ = ch.wait();
                }
            })
            .ok();
        (child_slot, join)
    }

    fn spawn_kde_inotify_watcher(
        stopped: Arc<AtomicBool>,
        coalescer: Arc<ChangeCoalescer>,
    ) -> (Option<libc::c_int>, Option<JoinHandle<()>>) {
        let Some(cfg_dir) = resolve_kde_config_dir() else {
            return (None, None);
        };
        let Ok(c_path) = CString::new(cfg_dir.as_os_str().as_bytes()) else {
            return (None, None);
        };
        let inotify_fd = unsafe { libc::inotify_init1(libc::IN_NONBLOCK | libc::IN_CLOEXEC) };
        if inotify_fd < 0 {
            return (None, None);
        }
        let mask = libc::IN_CLOSE_WRITE
            | libc::IN_MOVED_TO
            | libc::IN_CREATE
            | libc::IN_DELETE
            | libc::IN_ATTRIB;
        let wd = unsafe { libc::inotify_add_watch(inotify_fd, c_path.as_ptr(), mask) };
        if wd < 0 {
            unsafe {
                libc::close(inotify_fd);
            }
            return (None, None);
        }
        let mut pipe_fds = [0 as libc::c_int; 2];
        if unsafe { libc::pipe(pipe_fds.as_mut_ptr()) } != 0 {
            unsafe {
                libc::close(inotify_fd);
            }
            return (None, None);
        }
        let stop_rd = pipe_fds[0];
        let stop_wr = pipe_fds[1];
        unsafe {
            libc::fcntl(stop_rd, libc::F_SETFD, libc::FD_CLOEXEC);
            libc::fcntl(stop_wr, libc::F_SETFD, libc::FD_CLOEXEC);
        }

        let join = thread::Builder::new()
            .name("hacbox-linux-kde-watch".to_string())
            .spawn(move || {
                let mut buf = [0u8; 4096];
                let mut fds = [
                    libc::pollfd {
                        fd: stop_rd,
                        events: libc::POLLIN,
                        revents: 0,
                    },
                    libc::pollfd {
                        fd: inotify_fd,
                        events: libc::POLLIN,
                        revents: 0,
                    },
                ];
                while !stopped.load(Ordering::Acquire) {
                    fds[0].revents = 0;
                    fds[1].revents = 0;
                    let rc = unsafe { libc::poll(fds.as_mut_ptr(), 2, -1) };
                    if rc < 0 {
                        let err = std::io::Error::last_os_error();
                        if err.kind() == std::io::ErrorKind::Interrupted {
                            continue;
                        }
                        break;
                    }
                    if (fds[0].revents & (libc::POLLIN | libc::POLLHUP | libc::POLLERR)) != 0 {
                        break;
                    }
                    if (fds[1].revents & libc::POLLIN) != 0 {
                        let n = unsafe {
                            libc::read(inotify_fd, buf.as_mut_ptr() as *mut libc::c_void, buf.len())
                        };
                        if n <= 0 {
                            continue;
                        }
                        let n = n as usize;
                        let mut offset = 0usize;
                        let hdr_size = std::mem::size_of::<libc::inotify_event>();
                        let mut matched = false;
                        while offset + hdr_size <= n {
                            let ev = unsafe {
                                std::ptr::read_unaligned(
                                    buf.as_ptr().add(offset) as *const libc::inotify_event
                                )
                            };
                            let name_start = offset + hdr_size;
                            let name_end = (name_start + ev.len as usize).min(n);
                            if ev.len > 0 && name_start < name_end {
                                let name_slice = &buf[name_start..name_end];
                                if let Some(nul) = name_slice.iter().position(|&b| b == 0)
                                    && let Ok(cstr) = CStr::from_bytes_with_nul(&name_slice[..=nul])
                                    && let Ok(name) = cstr.to_str()
                                    && is_kde_proxy_config_filename(name)
                                {
                                    matched = true;
                                }
                            }
                            offset = name_end;
                        }
                        if matched && !stopped.load(Ordering::Acquire) {
                            coalescer.notify();
                        }
                    }
                }
                unsafe {
                    libc::close(stop_rd);
                    libc::close(inotify_fd);
                }
            });

        match join {
            Ok(h) => (Some(stop_wr), Some(h)),
            Err(_) => {
                unsafe {
                    libc::close(stop_rd);
                    libc::close(stop_wr);
                    libc::close(inotify_fd);
                }
                (None, None)
            }
        }
    }

    impl SystemProxyWatcher for LinuxSystemProxyWatcher {
        fn start(&self, on_change: Arc<dyn Fn() + Send + Sync>) -> PlatformResult<()> {
            let mut slot = self.inner.lock().unwrap();
            if slot.is_some() {
                return Ok(());
            }
            let stopped = Arc::new(AtomicBool::new(false));
            let coalescer = ChangeCoalescer::start(DEBOUNCE, MAX_COALESCE, on_change)
                .map_err(PlatformError::Io)?;
            let (gsettings_child, gsettings_join) =
                spawn_gsettings_monitor(Arc::clone(&stopped), Arc::clone(&coalescer));
            let (kde_stop_wr_fd, kde_join) =
                spawn_kde_inotify_watcher(Arc::clone(&stopped), Arc::clone(&coalescer));
            *slot = Some(WatcherRuntime {
                stopped,
                coalescer,
                gsettings_child,
                gsettings_join,
                kde_stop_wr_fd,
                kde_join,
            });
            Ok(())
        }

        fn stop(&self) {
            let runtime = self.inner.lock().unwrap().take();
            if let Some(mut rt) = runtime {
                rt.stopped.store(true, Ordering::Release);
                if let Some(mut ch) = rt.gsettings_child.lock().unwrap().take() {
                    let _ = ch.kill();
                    let _ = ch.wait();
                }
                if let Some(wr_fd) = rt.kde_stop_wr_fd.take() {
                    let byte: u8 = 1;
                    unsafe {
                        let _ = libc::write(wr_fd, &byte as *const u8 as *const libc::c_void, 1);
                        libc::close(wr_fd);
                    }
                }
                if let Some(j) = rt.gsettings_join.take() {
                    let _ = j.join();
                }
                if let Some(j) = rt.kde_join.take() {
                    let _ = j.join();
                }
                rt.coalescer.stop();
            }
        }
    }

    impl Drop for LinuxSystemProxyWatcher {
        fn drop(&mut self) {
            self.stop();
        }
    }
}

#[cfg(not(target_os = "linux"))]
mod imp {
    use super::Arc;
    use hacbox_platform::{PlatformResult, SystemProxyWatcher};

    #[derive(Debug, Default)]
    pub struct LinuxSystemProxyWatcher;

    impl LinuxSystemProxyWatcher {
        pub fn new() -> Self {
            Self
        }
    }

    impl SystemProxyWatcher for LinuxSystemProxyWatcher {
        fn start(&self, _on_change: Arc<dyn Fn() + Send + Sync>) -> PlatformResult<()> {
            Ok(())
        }

        fn stop(&self) {}
    }
}

pub use imp::LinuxSystemProxyWatcher;

#[cfg(test)]
mod tests {
    use std::sync::atomic::{AtomicBool, AtomicUsize, Ordering};

    use super::*;

    #[test]
    fn kde_filename_filter_matches_only_kioslaverc() {
        assert!(is_kde_proxy_config_filename("kioslaverc"));
        assert!(!is_kde_proxy_config_filename("kioslaverc.lock"));
        assert!(!is_kde_proxy_config_filename("kdeglobals"));
    }

    #[test]
    fn coalescer_folds_burst_into_single_callback_and_stops_cleanly() {
        let count = Arc::new(AtomicUsize::new(0));
        let fired = Arc::new(AtomicBool::new(false));
        let c_cb = Arc::clone(&count);
        let f_cb = Arc::clone(&fired);
        let coalescer = ChangeCoalescer::start(
            Duration::from_millis(60),
            Duration::from_millis(300),
            Arc::new(move || {
                c_cb.fetch_add(1, Ordering::SeqCst);
                f_cb.store(true, Ordering::Release);
            }),
        )
        .expect("start coalescer");

        for _ in 0..8 {
            coalescer.notify();
            thread::sleep(Duration::from_millis(10));
        }

        let deadline = Instant::now() + Duration::from_secs(2);
        while !fired.load(Ordering::Acquire) && Instant::now() < deadline {
            thread::sleep(Duration::from_millis(15));
        }
        assert_eq!(count.load(Ordering::SeqCst), 1);

        coalescer.stop();
        // Post-stop notify is ignored.
        coalescer.notify();
        thread::sleep(Duration::from_millis(80));
        assert_eq!(count.load(Ordering::SeqCst), 1);
    }
}
