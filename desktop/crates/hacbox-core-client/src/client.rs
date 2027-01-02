use std::collections::HashMap;
use std::io::{self, BufRead, BufReader, Write};
use std::net::{SocketAddr, TcpStream};
use std::path::{Path, PathBuf};
use std::process::{Child, Command, Stdio};
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::{Arc, Condvar, Mutex, mpsc};
use std::thread;
use std::time::{Duration, Instant};

use hacbox_platform::PlatformKind;
use serde::Deserialize;
use serde::de::DeserializeOwned;
use serde_json::{Value, json};
use thiserror::Error;

use crate::endpoint::{
    CachedBinaryHash, ServiceEndpointFile, ServiceEndpointFreshnessInput, binary_info_cached,
    is_service_endpoint_fresh, parse_loopback_port,
};
use crate::methods::{CoreEvent, CoreTransportMode, default_timeout_ms, rpc_method};
use crate::models::{
    ActiveConnection, AppBundleInfo, AppSettings, CloudRemoteMeta, CoreLogEntry, CoreStatus,
    EgressIpInfo, InstalledAppInfo, OutboundGroupSnapshot, PolicyGroup, PolicyListResponse,
    PreviewConfigResponse, PrivilegeStatus, ProxyGroup, ProxyProfile, RoutingProfile, RoutingRule,
    RuleSetEntry, RuleSetsListResponse, RunningProcessInfo, StateSnapshot, TailscalePingResult,
    TailscaleStatusSnapshot, TrafficStatsResponse,
};
use crate::stderr_ring::StderrLogRing;

#[derive(Debug, Error)]
pub enum CoreClientError {
    #[error("core client is shutting down")]
    ShuttingDown,
    #[error("hacbox-core binary not found at {0}")]
    BinaryNotFound(PathBuf),
    #[error("hacbox-core transport is not connected")]
    NotConnected,
    #[error("RPC timeout ({method})")]
    Timeout { method: String },
    #[error("core RPC error ({code}): {message}")]
    Rpc { code: i64, message: String },
    #[error("transport error: {0}")]
    Transport(String),
    #[error("serialization error: {0}")]
    Json(#[from] serde_json::Error),
    #[error("i/o error: {0}")]
    Io(#[from] io::Error),
}

pub type CoreResult<T> = Result<T, CoreClientError>;

#[derive(Debug, Clone)]
pub struct CoreClientConfig {
    pub data_dir: PathBuf,
    pub ruleset_dir: PathBuf,
    pub core_binary_path: PathBuf,
    pub platform: PlatformKind,
    pub auto_reconnect: bool,
}

#[derive(Debug, Clone, Copy)]
struct BackgroundOwner {
    pid: u32,
    legacy: bool,
}

#[derive(Debug, Deserialize)]
struct AuthResponse {
    ok: bool,
    #[serde(default, rename = "isolatedDesktop")]
    isolated_desktop: bool,
    #[serde(default)]
    background: Option<bool>,
    #[serde(default)]
    pid: Option<u32>,
}

#[derive(Debug, Deserialize)]
struct RpcErrorObj {
    #[serde(default)]
    code: i64,
    #[serde(default)]
    message: String,
}

#[derive(Debug, Deserialize)]
struct InboundFrame {
    #[serde(default)]
    id: Option<u64>,
    #[serde(default)]
    method: Option<String>,
    #[serde(default)]
    params: Option<Value>,
    #[serde(default)]
    result: Option<Value>,
    #[serde(default)]
    error: Option<RpcErrorObj>,
}

struct PendingEntry {
    tx: mpsc::Sender<CoreResult<Value>>,
}

trait TransportWriter: Send {
    fn write_frame(&mut self, data: &[u8]) -> io::Result<()>;
    fn close_write(&mut self);
}

struct TcpWriter(TcpStream);

impl TransportWriter for TcpWriter {
    fn write_frame(&mut self, data: &[u8]) -> io::Result<()> {
        self.0.write_all(data)?;
        self.0.flush()
    }

    fn close_write(&mut self) {
        let _ = self.0.shutdown(std::net::Shutdown::Both);
    }
}

#[cfg(unix)]
struct UnixWriter(std::os::unix::net::UnixStream);

#[cfg(unix)]
impl TransportWriter for UnixWriter {
    fn write_frame(&mut self, data: &[u8]) -> io::Result<()> {
        self.0.write_all(data)?;
        self.0.flush()
    }

    fn close_write(&mut self) {
        let _ = self.0.shutdown(std::net::Shutdown::Both);
    }
}

struct ChildStdinWriter(Option<std::process::ChildStdin>);

impl TransportWriter for ChildStdinWriter {
    fn write_frame(&mut self, data: &[u8]) -> io::Result<()> {
        let stdin = self
            .0
            .as_mut()
            .ok_or_else(|| io::Error::new(io::ErrorKind::BrokenPipe, "stdin closed"))?;
        stdin.write_all(data)?;
        stdin.flush()
    }

    fn close_write(&mut self) {
        self.0.take();
    }
}

struct ActiveTransport {
    generation: u64,
    mode: CoreTransportMode,
    writer: Arc<Mutex<Box<dyn TransportWriter>>>,
    child: Option<Child>,
}

#[derive(Debug, Clone, Copy)]
struct RunningModes {
    tun: bool,
    transparent: bool,
    system: bool,
}

impl RunningModes {
    fn capture(snap: &StateSnapshot) -> Option<Self> {
        (snap.status.state == crate::models::CoreState::Running).then_some(Self {
            tun: snap.settings.tun_enabled || snap.status.tun_active,
            transparent: snap.settings.win_bridge_enabled || snap.status.win_bridge_active,
            system: snap.settings.system_proxy_enabled || snap.status.system_proxy_active,
        })
    }

    // A replacement macOS core may have dropped a preset after its signature
    // changed. A manually started session can still resume with AutoConnect off.
    fn can_restore(self, snap: &StateSnapshot) -> bool {
        self.tun == snap.settings.tun_enabled
            && self.transparent == snap.settings.win_bridge_enabled
            && self.system == snap.settings.system_proxy_enabled
            && (!self.tun || snap.privilege.tun_ready)
            && (!self.transparent || snap.privilege.win_bridge_available)
    }
}

struct InnerState {
    transport: Option<ActiveTransport>,
    mode: CoreTransportMode,
    pending: HashMap<u64, PendingEntry>,
    shutting_down: bool,
    connecting: bool,
    stale_service_skipped: bool,
    background: Option<BackgroundOwner>,
    privilege_changed: bool,
    resume_after_upgrade: Option<RunningModes>,
    upgrade_resume_blocked: bool,
    has_connected_once: bool,
    desired_log_stream: bool,
    log_stream_seq: u64,
    binary_hash_cache: Option<CachedBinaryHash>,
    stderr_ring: StderrLogRing,
    listeners: Vec<Arc<dyn Fn(CoreEvent) + Send + Sync>>,
}

impl InnerState {
    // Detached background cores also use the Service wire protocol.
    fn ready_service_generation(&self) -> Option<u64> {
        let tr = self.transport.as_ref()?;
        (tr.mode == CoreTransportMode::Service
            && self.background.is_none()
            && !self.stale_service_skipped
            && !self.connecting
            && !self.shutting_down
            && !self.privilege_changed)
            .then_some(tr.generation)
    }

    fn new() -> Self {
        Self {
            transport: None,
            mode: CoreTransportMode::Stdio,
            pending: HashMap::new(),
            shutting_down: false,
            connecting: false,
            stale_service_skipped: false,
            background: None,
            privilege_changed: false,
            resume_after_upgrade: None,
            upgrade_resume_blocked: false,
            has_connected_once: false,
            desired_log_stream: false,
            log_stream_seq: 0,
            binary_hash_cache: None,
            stderr_ring: StderrLogRing::new(),
            listeners: Vec::new(),
        }
    }
}

/// Pure-Rust JSON-RPC 2.0 client for `hacbox-core`, supporting:
/// - Loopback TCP (`background-endpoint.json` / `service-endpoint.json`)
/// - Linux `AF_UNIX` domain socket (`socketPath` + `SO_PEERCRED`)
/// - Direct stdio child process (`hacbox-core --stdio`)
pub struct CoreClient {
    config: CoreClientConfig,
    isolated_desktop: bool,
    state: Arc<Mutex<InnerState>>,
    connect_cv: Arc<Condvar>,
    next_id: AtomicU64,
    next_gen: AtomicU64,
}

impl CoreClient {
    pub fn new(config: CoreClientConfig) -> Arc<Self> {
        Self::with_desktop_isolation(config, false)
    }

    pub fn with_desktop_isolation(config: CoreClientConfig, isolated_desktop: bool) -> Arc<Self> {
        Arc::new(Self {
            config,
            isolated_desktop,
            state: Arc::new(Mutex::new(InnerState::new())),
            connect_cv: Arc::new(Condvar::new()),
            next_id: AtomicU64::new(1),
            next_gen: AtomicU64::new(1),
        })
    }

    pub fn data_dir(&self) -> &Path {
        &self.config.data_dir
    }

    pub fn ruleset_dir(&self) -> &Path {
        &self.config.ruleset_dir
    }

    pub fn core_binary_path(&self) -> &Path {
        &self.config.core_binary_path
    }

    pub fn mode(&self) -> CoreTransportMode {
        self.state.lock().unwrap().mode
    }

    pub fn ready_service_generation(&self) -> Option<u64> {
        self.state.lock().unwrap().ready_service_generation()
    }

    pub fn is_stale_service_skipped(&self) -> bool {
        self.state.lock().unwrap().stale_service_skipped
    }

    pub fn upgrade_resume_blocked(&self) -> bool {
        self.state.lock().unwrap().upgrade_resume_blocked
    }

    pub fn on_event(&self, listener: Arc<dyn Fn(CoreEvent) + Send + Sync>) {
        self.state.lock().unwrap().listeners.push(listener);
    }

    fn emit(&self, generation: Option<u64>, mut event: CoreEvent) {
        let listeners = {
            let st = self.state.lock().unwrap();
            // A retired reader can still have buffered state notifications
            // after disconnect. Apply the same generation check as RPC replies.
            if let Some(generation) = generation
                && st
                    .transport
                    .as_ref()
                    .is_none_or(|t| t.generation != generation)
            {
                return;
            }
            if let CoreEvent::Stats(ref mut stats) = event {
                st.stderr_ring.augment_stats(stats);
            }
            st.listeners.clone()
        };
        for cb in listeners {
            cb(event.clone());
        }
    }

    pub fn connect(self: &Arc<Self>) -> CoreResult<CoreTransportMode> {
        self.start(false)
    }

    pub fn reconnect(self: &Arc<Self>) -> CoreResult<CoreTransportMode> {
        self.start(true)
    }

    fn start(self: &Arc<Self>, reconnect: bool) -> CoreResult<CoreTransportMode> {
        {
            let mut st = self.state.lock().unwrap();
            if st.shutting_down {
                return Err(CoreClientError::ShuttingDown);
            }
            while st.connecting {
                st = self.connect_cv.wait(st).unwrap();
                if st.shutting_down {
                    return Err(CoreClientError::ShuttingDown);
                }
                if !reconnect && st.transport.is_some() {
                    return Ok(st.mode);
                }
            }
            if !reconnect && st.transport.is_some() {
                return Ok(st.mode);
            }
            st.connecting = true;
        }

        let result = self.do_connect(reconnect);
        {
            let mut st = self.state.lock().unwrap();
            st.connecting = false;
            self.connect_cv.notify_all();
        }
        result.map(|()| self.mode())
    }

    fn do_connect(self: &Arc<Self>, reconnect: bool) -> CoreResult<()> {
        if reconnect {
            let exit_bg = {
                let st = self.state.lock().unwrap();
                if st.privilege_changed && st.transport.is_some() {
                    st.background
                } else {
                    None
                }
            };
            if let Some(owner) = exit_bg {
                let _ = self.exit_background(owner);
            }
            self.disconnect_transport(true, CoreClientError::Transport("Reconnecting".into()));
        }

        if self.state.lock().unwrap().transport.is_some() {
            return Ok(());
        }

        {
            let mut st = self.state.lock().unwrap();
            st.stale_service_skipped = false;
            st.upgrade_resume_blocked = false;
            st.background = None;
        }

        let connected = self.try_connect_service(true)? || self.try_connect_service(false)?;
        if self.state.lock().unwrap().shutting_down {
            return Ok(());
        }
        if connected {
            self.state.lock().unwrap().mode = CoreTransportMode::Service;
        } else {
            self.spawn_stdio_core()?;
            self.state.lock().unwrap().mode = CoreTransportMode::Stdio;
        }

        let (resume, is_reconnect, desired_log, mode) = {
            let mut st = self.state.lock().unwrap();
            st.privilege_changed = false;
            let resume = st.resume_after_upgrade.take();
            let is_reconnect = st.has_connected_once;
            st.has_connected_once = true;
            (resume, is_reconnect, st.desired_log_stream, st.mode)
        };

        if let Some(previous) = resume
            && !self.state.lock().unwrap().shutting_down
            && !self.is_stale_service_skipped()
        {
            let next =
                self.send_raw_call::<StateSnapshot>(rpc_method::STATE_GET, json!({}), 10_000);
            if self.config.platform == PlatformKind::MacOS
                && !next.as_ref().is_ok_and(|snap| previous.can_restore(snap))
            {
                // Also gate the desktop's independent startup auto-connect path.
                self.state.lock().unwrap().upgrade_resume_blocked = true;
            } else if let Ok(snap) = next
                && snap.status.state == crate::models::CoreState::Stopped
                && !self.state.lock().unwrap().shutting_down
            {
                let _ = self.send_raw_call::<Value>(rpc_method::CORE_START, json!({}), 15_000);
            }
        }

        if desired_log {
            let _ = self.send_raw_call::<Value>(
                rpc_method::LOGS_SET_STREAM,
                json!({ "enabled": true }),
                2_500,
            );
            if !self.state.lock().unwrap().desired_log_stream {
                let _ = self.send_raw_call::<Value>(
                    rpc_method::LOGS_SET_STREAM,
                    json!({ "enabled": false }),
                    2_500,
                );
            }
        }

        if is_reconnect {
            self.emit(None, CoreEvent::CoreReconnected { mode });
        }
        Ok(())
    }

    fn get_expected_binary_info(&self) -> (Option<String>, Option<i64>) {
        let mut st = self.state.lock().unwrap();
        binary_info_cached(&self.config.core_binary_path, &mut st.binary_hash_cache)
    }

    fn try_connect_service(self: &Arc<Self>, background: bool) -> CoreResult<bool> {
        let ep_name = if background {
            "background-endpoint.json"
        } else {
            "service-endpoint.json"
        };
        let ep_path = self.config.data_dir.join(ep_name);
        let raw = match std::fs::read_to_string(&ep_path) {
            Ok(s) => s,
            Err(err) if err.kind() == io::ErrorKind::NotFound => return Ok(false),
            Err(_) if background => {
                return Err(CoreClientError::Transport(
                    "Cannot read the background core endpoint".into(),
                ));
            }
            Err(_) => return Ok(false),
        };
        let ep: ServiceEndpointFile = match serde_json::from_str(&raw) {
            Ok(ep) => ep,
            Err(_) => return Ok(false),
        };

        let port = parse_loopback_port(&ep.addr);
        let has_unix = ep
            .socket_path
            .as_deref()
            .map(str::trim)
            .is_some_and(|s| !s.is_empty());

        if (port.is_none() && !has_unix) || ep.token.trim().is_empty() || ep.pid == 0 {
            if background {
                return Err(CoreClientError::Transport(
                    "Invalid background core endpoint".into(),
                ));
            }
            return Ok(false);
        }

        let (expected_sha, expected_mtime) = self.get_expected_binary_info();
        let expected_path_str = self.config.core_binary_path.to_string_lossy();
        let check = is_service_endpoint_fresh(&ServiceEndpointFreshnessInput {
            endpoint: &ep,
            expected_binary_path: &expected_path_str,
            expected_binary_sha256: expected_sha.as_deref(),
            expected_binary_mtime_ms: expected_mtime,
            platform: self.config.platform,
        });
        if !background && !check.fresh {
            self.state.lock().unwrap().stale_service_skipped = true;
            return Ok(false);
        }

        let timeout = Duration::from_millis(if background { 4_000 } else { 1_200 });
        let (writer, reader): (Box<dyn TransportWriter>, Box<dyn io::Read + Send>) =
            match self.open_endpoint_stream(&ep, port, timeout) {
                Ok(pair) => pair,
                Err(err) => {
                    if !background {
                        return Ok(false);
                    }
                    if err.kind() != io::ErrorKind::ConnectionRefused
                        && err.kind() != io::ErrorKind::NotFound
                    {
                        return Err(CoreClientError::Transport(
                            "Background core did not respond".into(),
                        ));
                    }
                    // Verify endpoint file unchanged before deleting stale background file.
                    match std::fs::read_to_string(&ep_path) {
                        Ok(cur_raw) => {
                            let cur: ServiceEndpointFile =
                                serde_json::from_str(&cur_raw).map_err(|_| {
                                    CoreClientError::Transport(
                                        "Cannot discard the stale background endpoint".into(),
                                    )
                                })?;
                            if cur.token != ep.token || cur.addr != ep.addr {
                                return Err(CoreClientError::Transport(
                                    "Background core changed".into(),
                                ));
                            }
                            if let Err(rm_err) = std::fs::remove_file(&ep_path)
                                && rm_err.kind() != io::ErrorKind::NotFound
                            {
                                return Err(CoreClientError::Transport(
                                    "Cannot discard the stale background endpoint".into(),
                                ));
                            }
                        }
                        Err(e) if e.kind() == io::ErrorKind::NotFound => {}
                        Err(_) => {
                            return Err(CoreClientError::Transport(
                                "Cannot discard the stale background endpoint".into(),
                            ));
                        }
                    }
                    return Ok(false);
                }
            };

        let gen_id = self.next_gen.fetch_add(1, Ordering::Relaxed);
        let events_accepted = Arc::new(AtomicBool::new(false));
        let writer_arc = Arc::new(Mutex::new(writer));
        {
            let mut st = self.state.lock().unwrap();
            st.transport = Some(ActiveTransport {
                generation: gen_id,
                mode: CoreTransportMode::Service,
                writer: writer_arc,
                child: None,
            });
        }
        self.spawn_reader_thread(gen_id, reader, events_accepted.clone(), true, None);

        let isolated = self.config.platform == PlatformKind::MacOS && self.isolated_desktop;
        let auth_res = self.send_raw_call::<AuthResponse>(
            rpc_method::AUTH,
            json!({ "token": ep.token, "isolatedDesktop": isolated }),
            2_500,
        );
        let auth = match auth_res {
            Ok(a) => a,
            Err(err) => {
                self.disconnect_generation(
                    gen_id,
                    true,
                    CoreClientError::Transport(err.to_string()),
                );
                if background {
                    return Err(err);
                }
                return Ok(false);
            }
        };

        // Older cores don't advertise isolation. An isolated window cannot
        // adopt one or ask it to stop as part of a binary upgrade.
        let identity_ok = auth.ok
            && auth.isolated_desktop == isolated
            && auth.background.is_none_or(|b| b == background)
            && auth.pid.is_none_or(|p| p == ep.pid);
        if !identity_ok {
            let err = CoreClientError::Transport("Unexpected core endpoint identity".into());
            self.disconnect_generation(gen_id, true, CoreClientError::Transport(err.to_string()));
            if background {
                return Err(err);
            }
            return Ok(false);
        }

        let owner = if background {
            Some(BackgroundOwner {
                pid: ep.pid,
                legacy: auth.background.is_none(),
            })
        } else {
            None
        };
        let priv_changed = self.state.lock().unwrap().privilege_changed;
        if let Some(bg_owner) = owner
            && (!check.fresh || priv_changed)
        {
            if expected_sha.is_none() {
                self.disconnect_generation(
                    gen_id,
                    true,
                    CoreClientError::Transport("Replacement core unavailable".into()),
                );
                return Err(CoreClientError::Transport(
                    "Replacement core unavailable".into(),
                ));
            }
            let resume = if priv_changed {
                None
            } else {
                let snap = self
                    .send_raw_call::<StateSnapshot>(rpc_method::STATE_GET, json!({}), 5_000)
                    .inspect_err(|err| {
                        // Without a snapshot we cannot restore a manual connection.
                        self.disconnect_generation(
                            gen_id,
                            true,
                            CoreClientError::Transport(err.to_string()),
                        );
                    })?;
                RunningModes::capture(&snap)
            };
            self.exit_background(bg_owner)?;
            self.state.lock().unwrap().resume_after_upgrade = resume;
            return Ok(false);
        }

        {
            let mut st = self.state.lock().unwrap();
            st.background = owner;
        }
        events_accepted.store(true, Ordering::Release);
        Ok(true)
    }

    fn open_endpoint_stream(
        &self,
        ep: &ServiceEndpointFile,
        port: Option<u16>,
        timeout: Duration,
    ) -> io::Result<(Box<dyn TransportWriter>, Box<dyn io::Read + Send>)> {
        #[cfg(unix)]
        if let Some(sock_path) = ep
            .socket_path
            .as_deref()
            .map(str::trim)
            .filter(|s| !s.is_empty())
            && let Ok(stream) = std::os::unix::net::UnixStream::connect(sock_path)
        {
            let reader = stream.try_clone()?;
            return Ok((Box::new(UnixWriter(stream)), Box::new(reader)));
        }

        #[cfg(not(unix))]
        let _ = &ep.socket_path;

        let port = port.ok_or_else(|| {
            io::Error::new(
                io::ErrorKind::ConnectionRefused,
                "no valid TCP endpoint port",
            )
        })?;
        let addr: SocketAddr = format!("127.0.0.1:{port}").parse().map_err(|_| {
            io::Error::new(io::ErrorKind::InvalidInput, "invalid loopback TCP address")
        })?;
        let stream = TcpStream::connect_timeout(&addr, timeout)?;
        let _ = stream.set_nodelay(true);
        let reader = stream.try_clone()?;
        Ok((Box::new(TcpWriter(stream)), Box::new(reader)))
    }

    fn exit_background(self: &Arc<Self>, owner: BackgroundOwner) -> CoreResult<()> {
        let accepted =
            self.send_raw_call::<bool>(rpc_method::CORE_EXIT_BACKGROUND, json!({}), 5_000)?;
        if !accepted {
            return Err(CoreClientError::Transport(
                "Core declined background exit".into(),
            ));
        }
        self.disconnect_transport(
            true,
            CoreClientError::Transport("Background core exited".into()),
        );
        let path = self.config.data_dir.join("background-endpoint.json");
        // The exit acknowledgement precedes Shutdown and any macOS prompt.
        let timeout = if self.config.platform == PlatformKind::MacOS {
            Duration::from_millis(default_timeout_ms(rpc_method::CORE_STOP))
        } else {
            Duration::from_secs(6)
        };
        let deadline = Instant::now() + timeout;
        while Instant::now() < deadline {
            if !path.exists() {
                if !owner.legacy {
                    return Ok(());
                }
                if !is_pid_alive(owner.pid) {
                    return Ok(());
                }
            }
            thread::sleep(Duration::from_millis(50));
        }
        Err(CoreClientError::Transport(
            "Background core has not finished shutting down".into(),
        ))
    }

    fn spawn_stdio_core(self: &Arc<Self>) -> CoreResult<()> {
        if !self.config.core_binary_path.exists() {
            return Err(CoreClientError::BinaryNotFound(
                self.config.core_binary_path.clone(),
            ));
        }

        let mut cmd = Command::new(&self.config.core_binary_path);
        if self.config.platform == PlatformKind::MacOS && self.isolated_desktop {
            cmd.env("HACBOX_ISOLATED_DESKTOP", "1");
        }
        cmd.args([
            "--stdio",
            "--data-dir",
            &self.config.data_dir.to_string_lossy(),
            "--ruleset-dir",
            &self.config.ruleset_dir.to_string_lossy(),
        ])
        .stdin(Stdio::piped())
        .stdout(Stdio::piped())
        .stderr(Stdio::piped());

        #[cfg(windows)]
        {
            use std::os::windows::process::CommandExt;
            const CREATE_NO_WINDOW: u32 = 0x0800_0000;
            const CREATE_NEW_PROCESS_GROUP: u32 = 0x0000_0200;
            cmd.creation_flags(CREATE_NO_WINDOW | CREATE_NEW_PROCESS_GROUP);
        }

        // On macOS stale-proxy recovery may need the user to approve
        // preferences before the core can begin serving stdio requests.
        let (ready_tx, ready_rx) = if cfg!(any(target_os = "linux", target_os = "macos")) {
            cmd.env("HACBOX_STDIO_READY", "1");
            let (tx, rx) = mpsc::channel();
            (Some(tx), Some(rx))
        } else {
            (None, None)
        };
        let mut child = cmd
            .spawn()
            .map_err(|e| CoreClientError::Transport(format!("failed to spawn hacbox-core: {e}")))?;
        let stdin = child
            .stdin
            .take()
            .ok_or_else(|| CoreClientError::Transport("missing child stdin".into()))?;
        let stdout = child
            .stdout
            .take()
            .ok_or_else(|| CoreClientError::Transport("missing child stdout".into()))?;
        let stderr = child
            .stderr
            .take()
            .ok_or_else(|| CoreClientError::Transport("missing child stderr".into()))?;

        let gen_id = self.next_gen.fetch_add(1, Ordering::Relaxed);
        let events_accepted = Arc::new(AtomicBool::new(true));
        let writer_arc: Arc<Mutex<Box<dyn TransportWriter>>> =
            Arc::new(Mutex::new(Box::new(ChildStdinWriter(Some(stdin)))));

        {
            let mut st = self.state.lock().unwrap();
            st.transport = Some(ActiveTransport {
                generation: gen_id,
                mode: CoreTransportMode::Stdio,
                writer: writer_arc,
                child: Some(child),
            });
        }

        self.spawn_reader_thread(gen_id, Box::new(stdout), events_accepted, false, ready_tx);
        self.spawn_stderr_thread(stderr);

        if let Err(err) =
            self.send_bound_call::<Value>(rpc_method::PING, json!({}), 5_000, None, ready_rx)
        {
            self.disconnect_generation(gen_id, true, CoreClientError::Transport(err.to_string()));
            return Err(err);
        }
        Ok(())
    }

    fn spawn_reader_thread(
        self: &Arc<Self>,
        gen_id: u64,
        reader: Box<dyn io::Read + Send>,
        events_accepted: Arc<AtomicBool>,
        is_service: bool,
        mut ready: Option<mpsc::Sender<()>>,
    ) {
        let client = Arc::clone(self);
        thread::spawn(move || {
            let mut buf_reader = BufReader::new(reader);
            let mut line = String::new();
            loop {
                line.clear();
                match buf_reader.read_line(&mut line) {
                    Ok(0) => break,
                    Ok(_) => {
                        let trimmed = line.trim();
                        if trimmed.is_empty() {
                            continue;
                        }
                        let frame: InboundFrame = match serde_json::from_str(trimmed) {
                            Ok(f) => f,
                            Err(_) => continue,
                        };
                        // A legacy core answers the queued ping without announcing readiness.
                        let announces_ready = !is_service
                            && frame.id.is_none()
                            && frame.method.as_deref() == Some("event/stdioReady");
                        if (announces_ready || frame.id.is_some())
                            && let Some(tx) = ready.take()
                        {
                            let _ = tx.send(());
                        }
                        if announces_ready {
                            continue;
                        }
                        if let Some(id) = frame.id {
                            let pending = {
                                let mut st = client.state.lock().unwrap();
                                if st
                                    .transport
                                    .as_ref()
                                    .is_some_and(|t| t.generation == gen_id)
                                {
                                    st.pending.remove(&id)
                                } else {
                                    None
                                }
                            };
                            if let Some(entry) = pending {
                                let res = if let Some(err) = frame.error {
                                    Err(CoreClientError::Rpc {
                                        code: err.code,
                                        message: if err.message.is_empty() {
                                            "Core RPC error".into()
                                        } else {
                                            err.message
                                        },
                                    })
                                } else {
                                    Ok(frame.result.unwrap_or(Value::Null))
                                };
                                let _ = entry.tx.send(res);
                            }
                        } else if let Some(method) = frame.method
                            && events_accepted.load(Ordering::Acquire)
                        {
                            let event = CoreEvent::from_notification(
                                &method,
                                frame.params.unwrap_or(Value::Null),
                            );
                            client.emit(Some(gen_id), event);
                        }
                    }
                    Err(_) => break,
                }
            }

            // Determine exit message (prefer child exit status over generic EOF/EPIPE).
            let exit_msg = client.extract_child_exit_message(gen_id, is_service);
            let was_attached = events_accepted.load(Ordering::Acquire);
            let should_reconnect = client.disconnect_generation(
                gen_id,
                !was_attached,
                CoreClientError::Transport(exit_msg),
            );
            if should_reconnect && was_attached && client.config.auto_reconnect {
                let delay_ms = if is_service { 800 } else { 1_000 };
                let reconnect_client = Arc::clone(&client);
                thread::spawn(move || {
                    thread::sleep(Duration::from_millis(delay_ms));
                    let _ = reconnect_client.connect();
                });
            }
        });
    }

    fn extract_child_exit_message(&self, gen_id: u64, is_service: bool) -> String {
        if is_service {
            return "Core service disconnected".into();
        }
        let mut st = self.state.lock().unwrap();
        if let Some(tr) = st.transport.as_mut()
            && tr.generation == gen_id
            && let Some(child) = tr.child.as_mut()
        {
            // Give the exiting child a brief window to expose its exact exit code/signal
            // before falling back to a generic transport disconnect message.
            for _ in 0..10 {
                if let Ok(Some(status)) = child.try_wait() {
                    return format_exit_status(status);
                }
                thread::sleep(Duration::from_millis(5));
            }
        }
        "hacbox-core transport disconnected".into()
    }

    fn spawn_stderr_thread(self: &Arc<Self>, stderr: std::process::ChildStderr) {
        let client = Arc::clone(self);
        thread::spawn(move || {
            let mut reader = BufReader::new(stderr);
            let mut line = String::new();
            loop {
                line.clear();
                match reader.read_line(&mut line) {
                    Ok(0) => break,
                    Ok(_) => {
                        let text = line.trim();
                        if !text.is_empty() {
                            let entry = {
                                let mut st = client.state.lock().unwrap();
                                st.stderr_ring.record(format!("[core] {text}"))
                            };
                            client.emit(None, CoreEvent::StderrLog(entry));
                        }
                    }
                    Err(_) => break,
                }
            }
        });
    }

    /// Disconnects ONLY if the active transport matches `gen_id`, guaranteeing that a late
    /// EPIPE or child exit on an old transport never disrupts a newly connected replacement.
    fn disconnect_generation(&self, gen_id: u64, silent: bool, err: CoreClientError) -> bool {
        let (should_emit, should_reconnect, pending_to_reject, old_transport) = {
            let mut st = self.state.lock().unwrap();
            let matches = st
                .transport
                .as_ref()
                .is_some_and(|t| t.generation == gen_id);
            if !matches {
                return false;
            }
            let tr = st.transport.take();
            st.background = None;
            let pending: Vec<PendingEntry> = st.pending.drain().map(|(_, v)| v).collect();
            let shutting_down = st.shutting_down;
            (!shutting_down && !silent, !shutting_down, pending, tr)
        };

        let msg = err.to_string();
        for p in pending_to_reject {
            let _ = p.tx.send(Err(CoreClientError::Transport(msg.clone())));
        }
        if let Some(mut tr) = old_transport {
            if let Ok(mut w) = tr.writer.lock() {
                w.close_write();
            }
            if let Some(mut child) = tr.child.take() {
                // After EOF the macOS core removes its local endpoints and
                // flushes its state in a deferred Shutdown. Only an orderly
                // quit should wait for this, never a reconnect or failed spawn.
                if !should_reconnect && self.config.platform == PlatformKind::MacOS {
                    let deadline = Instant::now() + Duration::from_secs(2);
                    while Instant::now() < deadline {
                        match child.try_wait() {
                            Ok(Some(_)) => return false,
                            Ok(None) => thread::sleep(Duration::from_millis(20)),
                            Err(_) => break,
                        }
                    }
                }
                let _ = child.kill();
                let _ = child.wait();
            }
        }
        if should_emit {
            self.emit(None, CoreEvent::CoreDisconnected { message: msg });
        }
        should_reconnect
    }

    fn disconnect_transport(&self, silent: bool, err: CoreClientError) {
        let gen_id = {
            let st = self.state.lock().unwrap();
            st.transport.as_ref().map(|t| t.generation)
        };
        if let Some(id) = gen_id {
            let _ = self.disconnect_generation(id, silent, err);
        }
    }

    pub fn call_raw(
        self: &Arc<Self>,
        method: &str,
        params: Value,
        timeout_ms: Option<u64>,
    ) -> CoreResult<Value> {
        let timeout = timeout_ms.unwrap_or_else(|| default_timeout_ms(method));

        if method == rpc_method::LOGS_SET_STREAM {
            let enabled = params
                .get("enabled")
                .and_then(Value::as_bool)
                .unwrap_or(false);
            let seq = {
                let mut st = self.state.lock().unwrap();
                st.log_stream_seq += 1;
                st.desired_log_stream = enabled;
                st.log_stream_seq
            };
            self.ensure_connected()?;
            let (current_seq, current_enabled) = {
                let st = self.state.lock().unwrap();
                (st.log_stream_seq, st.desired_log_stream)
            };
            if seq != current_seq {
                return Ok(json!({ "enabled": current_enabled }));
            }
            return self.send_raw_call(method, json!({ "enabled": current_enabled }), timeout);
        }

        if method == rpc_method::LOGS_RECENT {
            let attempt = (|| -> CoreResult<Vec<CoreLogEntry>> {
                self.ensure_connected()?;
                self.send_raw_call(method, params.clone(), timeout)
            })();
            return match attempt {
                Ok(recent) => {
                    let merged = self
                        .state
                        .lock()
                        .unwrap()
                        .stderr_ring
                        .merge_with_core_logs(recent);
                    Ok(serde_json::to_value(merged)?)
                }
                Err(err) => {
                    let fallback = {
                        let st = self.state.lock().unwrap();
                        if !st.stderr_ring.is_empty() {
                            Some(st.stderr_ring.snapshot())
                        } else {
                            None
                        }
                    };
                    if let Some(logs) = fallback {
                        Ok(serde_json::to_value(logs)?)
                    } else {
                        Err(err)
                    }
                }
            };
        }

        if method == rpc_method::LOGS_CLEAR {
            let watermark = self.state.lock().unwrap().stderr_ring.watermark();
            self.ensure_connected()?;
            let res = self.send_raw_call(method, params, timeout)?;
            self.state
                .lock()
                .unwrap()
                .stderr_ring
                .clear_up_to(watermark);
            return Ok(res);
        }

        self.ensure_connected()?;
        let res = self.send_raw_call(method, params, timeout)?;
        // macOS only changes the helper's registration. Its user-owned core
        // must retain the same transport, even with active proxy connections.
        if self.config.platform != PlatformKind::MacOS
            && (method == rpc_method::PRIVILEGE_INSTALL
                || method == rpc_method::PRIVILEGE_UNINSTALL)
        {
            self.state.lock().unwrap().privilege_changed = true;
        }
        Ok(res)
    }

    pub fn call<T: DeserializeOwned>(
        self: &Arc<Self>,
        method: &str,
        params: Value,
        timeout_ms: Option<u64>,
    ) -> CoreResult<T> {
        let val = self.call_raw(method, params, timeout_ms)?;
        Ok(serde_json::from_value(val)?)
    }

    fn ensure_connected(self: &Arc<Self>) -> CoreResult<()> {
        let needs_connect = {
            let st = self.state.lock().unwrap();
            st.connecting || st.transport.is_none()
        };
        if needs_connect {
            self.connect()?;
        }
        Ok(())
    }

    fn send_raw_call<T: DeserializeOwned>(
        &self,
        method: &str,
        params: Value,
        timeout_ms: u64,
    ) -> CoreResult<T> {
        self.send_bound_call(method, params, timeout_ms, None, None)
    }

    // Check ownership and capture the writer under the same lock. A reconnect
    // after this point can only retire that writer, never redirect this RPC.
    fn send_bound_call<T: DeserializeOwned>(
        &self,
        method: &str,
        params: Value,
        timeout_ms: u64,
        service: Option<u64>,
        startup: Option<mpsc::Receiver<()>>,
    ) -> CoreResult<T> {
        let id = self.next_id.fetch_add(1, Ordering::Relaxed);
        let (tx, rx) = mpsc::channel();
        let (gen_id, writer) = {
            let mut st = self.state.lock().unwrap();
            let tr = st.transport.as_ref().ok_or(CoreClientError::NotConnected)?;
            if let Some(required) = service
                && st.ready_service_generation() != Some(required)
            {
                return Err(CoreClientError::Transport(
                    "Service connection changed during recovery".into(),
                ));
            }
            let gen_id = tr.generation;
            let writer = Arc::clone(&tr.writer);
            st.pending.insert(id, PendingEntry { tx });
            (gen_id, writer)
        };

        let mut frame = serde_json::to_string(&json!({
            "jsonrpc": "2.0",
            "id": id,
            "method": method,
            "params": params,
        }))?;
        frame.push('\n');

        let write_res = {
            let mut w = writer.lock().unwrap();
            w.write_frame(frame.as_bytes())
        };
        if let Err(err) = write_res {
            let exit_msg = self.extract_child_exit_message(gen_id, false);
            let combined = if exit_msg.contains("exited") {
                exit_msg
            } else {
                format!("write error ({method}): {err}")
            };
            self.disconnect_generation(gen_id, false, CoreClientError::Transport(combined.clone()));
            return Err(CoreClientError::Transport(combined));
        }

        // Queue the ping immediately, but don't charge process startup to its
        // response deadline. EOF is delivered through the pending call below.
        if let Some(ready) = startup
            && matches!(
                ready.recv_timeout(Duration::from_millis(
                    crate::methods::DEFAULT_RPC_TIMEOUT_MS
                )),
                Err(mpsc::RecvTimeoutError::Timeout)
            )
        {
            self.state.lock().unwrap().pending.remove(&id);
            return Err(CoreClientError::Transport(
                "Core startup timed out before stdio was ready".into(),
            ));
        }
        match rx.recv_timeout(Duration::from_millis(timeout_ms)) {
            Ok(Ok(val)) => Ok(serde_json::from_value(val)?),
            Ok(Err(err)) => Err(err),
            Err(mpsc::RecvTimeoutError::Timeout) => {
                self.state.lock().unwrap().pending.remove(&id);
                Err(CoreClientError::Timeout {
                    method: method.to_string(),
                })
            }
            Err(mpsc::RecvTimeoutError::Disconnected) => Err(CoreClientError::Transport(
                "Core transport closed while awaiting response".into(),
            )),
        }
    }

    pub fn prepare_background(self: &Arc<Self>) -> bool {
        let (is_service, gen_id) = {
            let st = self.state.lock().unwrap();
            if st.shutting_down
                || st.connecting
                || !st.pending.is_empty()
                || st.stale_service_skipped
                || st.privilege_changed
            {
                return false;
            }
            let Some(tr) = st.transport.as_ref() else {
                return false;
            };
            (tr.mode == CoreTransportMode::Service, tr.generation)
        };
        if is_service {
            return true;
        }
        match self.send_raw_call::<bool>(rpc_method::CORE_PREPARE_BACKGROUND, json!({}), 5_000) {
            Ok(true) => {
                let st = self.state.lock().unwrap();
                !st.shutting_down
                    && st
                        .transport
                        .as_ref()
                        .is_some_and(|t| t.generation == gen_id)
            }
            _ => {
                self.cancel_background();
                false
            }
        }
    }

    pub fn cancel_background(&self) {
        let has_stdio = {
            let st = self.state.lock().unwrap();
            !st.shutting_down
                && st
                    .transport
                    .as_ref()
                    .is_some_and(|t| t.mode == CoreTransportMode::Stdio)
        };
        if has_stdio {
            let _ =
                self.send_raw_call::<Value>(rpc_method::CORE_CANCEL_BACKGROUND, json!({}), 2_500);
        }
    }

    /// Detaches an already-prepared stdio core child so it keeps running in `CORE` lightweight mode.
    pub fn detach_background(&self) -> bool {
        let mut st = self.state.lock().unwrap();
        if st.shutting_down || st.connecting || !st.pending.is_empty() || st.privilege_changed {
            return false;
        }
        let Some(mut tr) = st.transport.take() else {
            return false;
        };
        st.shutting_down = true;
        st.background = None;
        drop(st);

        // Close stdin EOF cleanly without killing the detached child!
        if let Ok(mut w) = tr.writer.lock() {
            w.close_write();
        }
        // Explicitly forget Child without killing so OS keeps detached core running.
        let _detached_child = tr.child.take();
        true
    }

    pub fn shutdown(self: &Arc<Self>) {
        let (has_stdio, bg_owner, has_transport) = {
            let mut st = self.state.lock().unwrap();
            st.shutting_down = true;
            let has_stdio = st
                .transport
                .as_ref()
                .is_some_and(|t| t.mode == CoreTransportMode::Stdio);
            let bg = st.background;
            let has_tr = st.transport.is_some();
            (has_stdio, bg, has_tr)
        };
        if has_stdio {
            let _ =
                self.send_raw_call::<Value>(rpc_method::CORE_CANCEL_BACKGROUND, json!({}), 2_500);
        }
        if let Some(owner) = bg_owner {
            let _ = self.exit_background(owner);
        } else if has_transport {
            // Restoring the previous network preferences may need a macOS
            // authorization dialog. Allow the same deadline as Disconnect.
            let timeout = if has_stdio && self.config.platform == PlatformKind::MacOS {
                default_timeout_ms(rpc_method::CORE_STOP)
            } else {
                3_000
            };
            let _ = self.send_raw_call::<Value>(rpc_method::CORE_STOP, json!({}), timeout);
        }
        self.disconnect_transport(true, CoreClientError::ShuttingDown);
    }

    // -----------------------------------------------------------------------
    // Typed convenience wrappers for all 80 Go RPC methods
    // -----------------------------------------------------------------------

    fn call_state_snapshot(
        self: &Arc<Self>,
        method: &str,
        params: Value,
        timeout_ms: Option<u64>,
    ) -> CoreResult<StateSnapshot> {
        let raw = self.call_raw(method, params, timeout_ms)?;
        decode_state_snapshot_envelope(raw)
    }

    fn call_vec<T: DeserializeOwned>(
        self: &Arc<Self>,
        method: &str,
        params: Value,
        timeout_ms: Option<u64>,
    ) -> CoreResult<Vec<T>> {
        let raw = self.call_raw(method, params, timeout_ms)?;
        if raw.is_null() {
            return Ok(Vec::new());
        }
        serde_json::from_value(raw).map_err(CoreClientError::from)
    }

    pub fn ping(self: &Arc<Self>) -> CoreResult<Value> {
        self.call_raw(rpc_method::PING, json!({}), None)
    }

    pub fn get_state(self: &Arc<Self>) -> CoreResult<StateSnapshot> {
        self.call_state_snapshot(rpc_method::STATE_GET, json!({}), None)
    }

    // No ensure_connected() here: recovery cannot silently switch to Stdio.
    fn service_snapshot(&self, generation: u64, method: &str) -> CoreResult<StateSnapshot> {
        let raw: Value = self.send_bound_call(
            method,
            json!({}),
            default_timeout_ms(method),
            Some(generation),
            None,
        )?;
        if self.ready_service_generation() != Some(generation) {
            return Err(CoreClientError::NotConnected);
        }
        decode_state_snapshot_envelope(raw)
    }

    #[cfg(target_os = "linux")]
    pub fn report_service_proxy(&self, generation: u64, epoch: i64, target: &str, active: bool) {
        // A check belongs to one connection. Never reconnect just to report it.
        let _ = self.send_bound_call::<Value>(
            "core/reportSystemProxy",
            json!({"controllerEpoch": epoch, "target": target, "active": active}),
            2_500,
            Some(generation),
            None,
        );
    }

    pub fn service_state(&self, generation: u64) -> CoreResult<StateSnapshot> {
        self.service_snapshot(generation, rpc_method::STATE_GET)
    }

    pub fn start_on_service(&self, generation: u64) -> CoreResult<StateSnapshot> {
        self.service_snapshot(generation, rpc_method::CORE_START)
    }

    pub fn core_start(self: &Arc<Self>) -> CoreResult<StateSnapshot> {
        self.call_state_snapshot(rpc_method::CORE_START, json!({}), None)
    }

    pub fn core_stop(self: &Arc<Self>) -> CoreResult<StateSnapshot> {
        self.call_state_snapshot(rpc_method::CORE_STOP, json!({}), None)
    }

    pub fn core_reload(self: &Arc<Self>) -> CoreResult<StateSnapshot> {
        self.call_state_snapshot(rpc_method::CORE_RELOAD, json!({}), None)
    }

    pub fn core_reclaim_system_proxy(self: &Arc<Self>) -> CoreResult<StateSnapshot> {
        self.call_state_snapshot(rpc_method::CORE_RECLAIM_SYSTEM_PROXY, json!({}), None)
    }

    pub fn core_reset_network(self: &Arc<Self>) -> CoreResult<Value> {
        self.call_raw(rpc_method::CORE_RESET_NETWORK, json!({}), None)
    }

    pub fn core_power_event(self: &Arc<Self>, event: &str, source: &str) -> CoreResult<Value> {
        self.call_raw(
            rpc_method::CORE_POWER_EVENT,
            json!({ "event": event, "source": source }),
            None,
        )
    }

    pub fn core_check_config(self: &Arc<Self>, config_json: &str) -> CoreResult<Value> {
        self.call_raw(
            rpc_method::CORE_CHECK_CONFIG,
            json!({ "configJson": config_json }),
            None,
        )
    }

    pub fn core_preview_config(
        self: &Arc<Self>,
        override_json: Option<&str>,
    ) -> CoreResult<PreviewConfigResponse> {
        self.call(
            rpc_method::CORE_PREVIEW_CONFIG,
            json!({ "overrideJson": override_json }),
            None,
        )
    }

    pub fn settings_update(
        self: &Arc<Self>,
        settings: &AppSettings,
        fields: Option<&[&str]>,
        tailscale_fields: Option<&[&str]>,
        reload_if_running: bool,
    ) -> CoreResult<StateSnapshot> {
        self.call_state_snapshot(
            rpc_method::SETTINGS_UPDATE,
            json!({
                "settings": settings,
                "fields": fields,
                "tailscaleFields": tailscale_fields,
                "reloadIfRunning": reload_if_running,
            }),
            None,
        )
    }

    pub fn smart_select(self: &Arc<Self>, group_id: i64) -> CoreResult<StateSnapshot> {
        self.call_state_snapshot(rpc_method::SMART_SELECT, json!({"groupId":group_id}), None)
    }

    pub fn smart_action(self: &Arc<Self>, reset: bool) -> CoreResult<StateSnapshot> {
        self.call_state_snapshot(
            if reset {
                rpc_method::SMART_RESET
            } else {
                rpc_method::SMART_PROBE
            },
            json!({}),
            None,
        )
    }

    pub fn profile_select(self: &Arc<Self>, profile_id: i64) -> CoreResult<StateSnapshot> {
        self.call_state_snapshot(
            rpc_method::PROFILE_SELECT,
            json!({ "profileId": profile_id }),
            None,
        )
    }

    pub fn group_activate(self: &Arc<Self>, group_id: i64) -> CoreResult<StateSnapshot> {
        self.call_state_snapshot(
            rpc_method::GROUP_ACTIVATE,
            json!({ "groupId": group_id }),
            None,
        )
    }

    pub fn profile_save(self: &Arc<Self>, profile: &ProxyProfile) -> CoreResult<Value> {
        self.call_raw(
            rpc_method::PROFILE_SAVE,
            serde_json::to_value(profile)?,
            None,
        )
    }

    pub fn profile_delete(self: &Arc<Self>, profile_id: i64) -> CoreResult<StateSnapshot> {
        self.call_state_snapshot(
            rpc_method::PROFILE_DELETE,
            json!({ "profileId": profile_id }),
            None,
        )
    }

    pub fn profiles_clear_latencies(self: &Arc<Self>, group_id: i64) -> CoreResult<StateSnapshot> {
        self.call_state_snapshot(
            rpc_method::PROFILES_CLEAR_LATENCIES,
            json!({ "groupId": group_id }),
            None,
        )
    }

    pub fn profiles_reset_traffic(self: &Arc<Self>) -> CoreResult<StateSnapshot> {
        self.call_state_snapshot(rpc_method::PROFILES_RESET_TRAFFIC, json!({}), None)
    }

    pub fn profiles_delete_timed_out(self: &Arc<Self>, group_id: i64) -> CoreResult<Value> {
        self.call_raw(
            rpc_method::PROFILES_DELETE_TIMED_OUT,
            json!({ "groupId": group_id }),
            None,
        )
    }

    pub fn profiles_deduplicate(self: &Arc<Self>, group_id: i64) -> CoreResult<Value> {
        self.call_raw(
            rpc_method::PROFILES_DEDUPLICATE,
            json!({ "groupId": group_id }),
            None,
        )
    }

    pub fn profiles_export_links(self: &Arc<Self>, group_id: i64) -> CoreResult<Value> {
        self.call_raw(
            rpc_method::PROFILES_EXPORT_LINKS,
            json!({ "groupId": group_id }),
            None,
        )
    }

    pub fn profile_export_link(self: &Arc<Self>, profile_id: i64) -> CoreResult<Value> {
        self.call_raw(
            rpc_method::PROFILE_EXPORT_LINK,
            json!({ "profileId": profile_id }),
            None,
        )
    }

    pub fn import_text(
        self: &Arc<Self>,
        text: &str,
        group_id: i64,
        group_name: &str,
    ) -> CoreResult<Value> {
        self.call_raw(
            rpc_method::IMPORT_TEXT,
            json!({ "text": text, "groupId": group_id, "groupName": group_name }),
            None,
        )
    }

    pub fn subscription_add(
        self: &Arc<Self>,
        url: &str,
        name: &str,
        import_mode: &str,
        user_agent: &str,
        auto_update: Option<bool>,
        auto_update_interval_hr: i64,
    ) -> CoreResult<Value> {
        self.call_raw(
            rpc_method::SUBSCRIPTION_ADD,
            json!({
                "url": url,
                "name": name,
                "importMode": import_mode,
                "userAgent": user_agent,
                "autoUpdate": auto_update,
                "autoUpdateIntervalHr": auto_update_interval_hr,
            }),
            None,
        )
    }

    pub fn group_import_file(
        self: &Arc<Self>,
        file_name: &str,
        content: &str,
        target_group_id: i64,
        import_mode: &str,
    ) -> CoreResult<Value> {
        self.call_raw(
            rpc_method::GROUP_IMPORT_FILE,
            json!({
                "fileName": file_name,
                "content": content,
                "targetGroupId": target_group_id,
                "importMode": import_mode,
            }),
            None,
        )
    }

    pub fn group_export_file(
        self: &Arc<Self>,
        group_id: i64,
        format: &str,
        include_policies: bool,
    ) -> CoreResult<Value> {
        self.call_raw(
            rpc_method::GROUP_EXPORT_FILE,
            json!({"groupId":group_id,"format":format,"includePolicies":include_policies}),
            None,
        )
    }

    pub fn subscription_import_raw(
        self: &Arc<Self>,
        name: &str,
        content: &str,
        import_mode: &str,
    ) -> CoreResult<Value> {
        self.call_raw(
            rpc_method::SUBSCRIPTION_IMPORT_RAW,
            json!({ "name": name, "content": content, "importMode": import_mode }),
            None,
        )
    }

    pub fn subscription_refresh(self: &Arc<Self>, group_id: i64) -> CoreResult<Value> {
        self.call_raw(
            rpc_method::SUBSCRIPTION_REFRESH,
            json!({ "groupId": group_id }),
            None,
        )
    }

    pub fn subscription_refresh_all(self: &Arc<Self>) -> CoreResult<Value> {
        self.call_raw(rpc_method::SUBSCRIPTION_REFRESH_ALL, json!({}), None)
    }

    pub fn group_save(self: &Arc<Self>, group: &ProxyGroup) -> CoreResult<StateSnapshot> {
        self.call_state_snapshot(rpc_method::GROUP_SAVE, serde_json::to_value(group)?, None)
    }

    pub fn group_delete(self: &Arc<Self>, group_id: i64) -> CoreResult<StateSnapshot> {
        self.call_state_snapshot(
            rpc_method::GROUP_DELETE,
            json!({ "groupId": group_id }),
            None,
        )
    }

    pub fn traffic_stats(self: &Arc<Self>, range: &str) -> CoreResult<TrafficStatsResponse> {
        self.call(rpc_method::TRAFFIC_STATS, json!({ "range": range }), None)
    }

    pub fn traffic_reset(self: &Arc<Self>, include_profiles: bool) -> CoreResult<Value> {
        self.call_raw(
            rpc_method::TRAFFIC_RESET,
            json!({ "includeProfiles": include_profiles }),
            None,
        )
    }

    pub fn tailscale_status(self: &Arc<Self>) -> CoreResult<TailscaleStatusSnapshot> {
        self.call(rpc_method::TAILSCALE_STATUS, json!({}), None)
    }

    pub fn tailscale_set_exit_node(
        self: &Arc<Self>,
        stable_id: &str,
        exit_node: &str,
    ) -> CoreResult<StateSnapshot> {
        self.call_state_snapshot(
            rpc_method::TAILSCALE_SET_EXIT_NODE,
            json!({ "stableId": stable_id, "exitNode": exit_node }),
            None,
        )
    }

    pub fn tailscale_ping(
        self: &Arc<Self>,
        peer_ip: &str,
        timeout_ms: u32,
    ) -> CoreResult<TailscalePingResult> {
        self.call(
            rpc_method::TAILSCALE_PING,
            json!({ "peerIp": peer_ip, "timeoutMs": timeout_ms }),
            None,
        )
    }

    pub fn tailscale_logout(self: &Arc<Self>) -> CoreResult<StateSnapshot> {
        self.call_state_snapshot(rpc_method::TAILSCALE_LOGOUT, json!({}), None)
    }

    pub fn rule_save(self: &Arc<Self>, rule: &RoutingRule) -> CoreResult<StateSnapshot> {
        self.call_state_snapshot(rpc_method::RULE_SAVE, serde_json::to_value(rule)?, None)
    }

    pub fn rule_swap_order(
        self: &Arc<Self>,
        rule_a: &RoutingRule,
        rule_b: &RoutingRule,
    ) -> CoreResult<StateSnapshot> {
        self.call_state_snapshot(
            rpc_method::RULE_SWAP_ORDER,
            json!({ "ruleA": rule_a, "ruleB": rule_b }),
            None,
        )
    }

    pub fn rule_delete(self: &Arc<Self>, rule_id: i64) -> CoreResult<StateSnapshot> {
        self.call_state_snapshot(rpc_method::RULE_DELETE, json!({ "ruleId": rule_id }), None)
    }

    pub fn rule_reset_defaults(self: &Arc<Self>, profile_id: &str) -> CoreResult<StateSnapshot> {
        self.call_state_snapshot(
            rpc_method::RULE_RESET_DEFAULTS,
            json!({ "profileId": profile_id }),
            None,
        )
    }

    pub fn routing_profile_save(
        self: &Arc<Self>,
        profile: &RoutingProfile,
        seed_default_rules: bool,
    ) -> CoreResult<StateSnapshot> {
        self.call_state_snapshot(
            rpc_method::ROUTING_PROFILE_SAVE,
            json!({ "profile": profile, "seedDefaultRules": seed_default_rules }),
            None,
        )
    }

    pub fn routing_profile_duplicate(
        self: &Arc<Self>,
        source_id: &str,
        name: &str,
    ) -> CoreResult<StateSnapshot> {
        self.call_state_snapshot(
            rpc_method::ROUTING_PROFILE_DUPLICATE,
            json!({ "sourceId": source_id, "name": name }),
            None,
        )
    }

    pub fn routing_profile_delete(self: &Arc<Self>, id: &str) -> CoreResult<StateSnapshot> {
        self.call_state_snapshot(
            rpc_method::ROUTING_PROFILE_DELETE,
            json!({ "id": id }),
            None,
        )
    }

    pub fn routing_profile_select(self: &Arc<Self>, id: &str) -> CoreResult<StateSnapshot> {
        self.call_state_snapshot(
            rpc_method::ROUTING_PROFILE_SELECT,
            json!({ "id": id }),
            None,
        )
    }

    pub fn ruleset_list(self: &Arc<Self>) -> CoreResult<RuleSetsListResponse> {
        self.call(rpc_method::RULESET_LIST, json!({}), None)
    }

    pub fn ruleset_save(self: &Arc<Self>, entry: &RuleSetEntry) -> CoreResult<Value> {
        self.call_raw(rpc_method::RULESET_SAVE, serde_json::to_value(entry)?, None)
    }

    pub fn ruleset_update(self: &Arc<Self>, tag: &str) -> CoreResult<Value> {
        self.call_raw(rpc_method::RULESET_UPDATE, json!({ "tag": tag }), None)
    }

    pub fn ruleset_delete(self: &Arc<Self>, tag: &str) -> CoreResult<Value> {
        self.call_raw(rpc_method::RULESET_DELETE, json!({ "tag": tag }), None)
    }

    pub fn ruleset_update_all(self: &Arc<Self>) -> CoreResult<Value> {
        self.call_raw(rpc_method::RULESET_UPDATE_ALL, json!({}), None)
    }

    pub fn urltest_batch(self: &Arc<Self>, profile_ids: &[i64]) -> CoreResult<Value> {
        self.call_raw(
            rpc_method::URLTEST_BATCH,
            json!({ "profileIds": profile_ids }),
            None,
        )
    }

    pub fn urltest_cancel(self: &Arc<Self>) -> CoreResult<Value> {
        self.call_raw(rpc_method::URLTEST_CANCEL, json!({}), None)
    }

    pub fn connections_list(self: &Arc<Self>) -> CoreResult<Vec<ActiveConnection>> {
        self.call_vec(rpc_method::CONNECTIONS_LIST, json!({}), None)
    }

    pub fn connections_close(self: &Arc<Self>, id: &str) -> CoreResult<Value> {
        self.call_raw(rpc_method::CONNECTIONS_CLOSE, json!({ "id": id }), None)
    }

    pub fn connections_close_all(self: &Arc<Self>) -> CoreResult<Value> {
        self.call_raw(rpc_method::CONNECTIONS_CLOSE_ALL, json!({}), None)
    }

    pub fn logs_set_stream(self: &Arc<Self>, enabled: bool) -> CoreResult<Value> {
        self.call_raw(
            rpc_method::LOGS_SET_STREAM,
            json!({ "enabled": enabled }),
            None,
        )
    }

    pub fn logs_recent(self: &Arc<Self>) -> CoreResult<Vec<CoreLogEntry>> {
        self.call_vec(rpc_method::LOGS_RECENT, json!({}), None)
    }

    pub fn logs_clear(self: &Arc<Self>) -> CoreResult<Value> {
        self.call_raw(rpc_method::LOGS_CLEAR, json!({}), None)
    }

    pub fn egress_inspect(self: &Arc<Self>, outbound_tag: &str) -> CoreResult<EgressIpInfo> {
        self.call(
            rpc_method::EGRESS_INSPECT,
            json!({ "outboundTag": outbound_tag }),
            None,
        )
    }

    pub fn apps_installed(
        self: &Arc<Self>,
        refresh: Option<bool>,
    ) -> CoreResult<Vec<InstalledAppInfo>> {
        self.call_vec(
            rpc_method::APPS_INSTALLED,
            json!({ "refresh": refresh }),
            None,
        )
    }

    pub fn apps_running(self: &Arc<Self>) -> CoreResult<Vec<RunningProcessInfo>> {
        self.call_vec(rpc_method::APPS_RUNNING, json!({}), None)
    }

    pub fn apps_bundles(
        self: &Arc<Self>,
        refresh: bool,
        scope: &str,
    ) -> CoreResult<Vec<AppBundleInfo>> {
        self.call_vec(
            rpc_method::APPS_BUNDLES,
            json!({ "refresh": refresh, "scope": scope }),
            None,
        )
    }

    pub fn apps_sync_local_tool(
        self: &Arc<Self>,
        id: &str,
        enable: bool,
        scope: &str,
    ) -> CoreResult<Value> {
        self.call_raw(
            rpc_method::APPS_SYNC_LOCAL_TOOL,
            json!({ "id": id, "enable": enable, "scope": scope }),
            None,
        )
    }

    pub fn apps_migrate_local_tools(self: &Arc<Self>, target: &Path) -> CoreResult<()> {
        let accepted: bool = self.call(
            rpc_method::APPS_MIGRATE_LOCAL_TOOLS,
            json!({ "targetDir": target }),
            None,
        )?;
        if !accepted {
            return Err(CoreClientError::Transport(
                "Core declined developer tool proxy migration".into(),
            ));
        }
        Ok(())
    }

    pub fn privilege_status(self: &Arc<Self>) -> CoreResult<PrivilegeStatus> {
        self.call(rpc_method::PRIVILEGE_STATUS, json!({}), None)
    }

    pub fn refresh_privilege_status(self: &Arc<Self>) -> CoreResult<PrivilegeStatus> {
        self.call(rpc_method::PRIVILEGE_STATUS, json!({"refresh": true}), None)
    }

    pub fn privilege_install(self: &Arc<Self>) -> CoreResult<PrivilegeStatus> {
        self.call(rpc_method::PRIVILEGE_INSTALL, json!({}), None)
    }

    /// The protected systemd unit cannot replace itself. Launch the bundled
    /// core as the desktop user and follow the normal privilege handoff so a
    /// detached background core cannot take precedence over the new service.
    pub fn install_linux_service(&self) -> CoreResult<()> {
        self.request_linux_service("--request-install-service")
    }

    fn request_linux_service(&self, action: &str) -> CoreResult<()> {
        let output = Command::new(&self.config.core_binary_path)
            .arg(action)
            .arg("--data-dir")
            .arg(&self.config.data_dir)
            .arg("--ruleset-dir")
            .arg(&self.config.ruleset_dir)
            .output()?;
        if !output.status.success() {
            return Err(CoreClientError::Transport(
                String::from_utf8_lossy(&output.stderr).trim().to_owned(),
            ));
        }
        self.state.lock().unwrap().privilege_changed = true;
        Ok(())
    }

    pub fn privilege_uninstall(self: &Arc<Self>) -> CoreResult<()> {
        if self.config.platform == PlatformKind::Linux {
            // The service stops during removal. Its RPC connection cannot
            // carry the result, so wait for the independent desktop helper.
            return self.request_linux_service("--request-uninstall-service");
        }
        self.call_raw(rpc_method::PRIVILEGE_UNINSTALL, json!({}), None)?;
        Ok(())
    }

    pub fn backup_export(self: &Arc<Self>) -> CoreResult<String> {
        let val = self.call_raw(rpc_method::BACKUP_EXPORT, json!({}), None)?;
        decode_backup_export_envelope(&val)
    }

    pub fn backup_import(self: &Arc<Self>, json_payload: &str) -> CoreResult<StateSnapshot> {
        self.call_state_snapshot(
            rpc_method::BACKUP_IMPORT,
            json!({ "json": json_payload }),
            None,
        )
    }

    pub fn policy_list(self: &Arc<Self>) -> CoreResult<PolicyListResponse> {
        let val = self.call_raw(rpc_method::POLICY_LIST, json!({}), None)?;
        decode_policy_list_envelope(val)
    }

    pub fn policy_runtime_groups(self: &Arc<Self>) -> CoreResult<Vec<OutboundGroupSnapshot>> {
        self.call_vec(rpc_method::POLICY_RUNTIME_GROUPS, json!({}), None)
    }

    pub fn policy_save(self: &Arc<Self>, group: &PolicyGroup) -> CoreResult<StateSnapshot> {
        self.call_state_snapshot(rpc_method::POLICY_SAVE, json!({ "group": group }), None)
    }

    pub fn policy_save_with_rules(
        self: &Arc<Self>,
        group: &PolicyGroup,
        edits: &[crate::models::PolicyRuleEdit],
    ) -> CoreResult<StateSnapshot> {
        if edits.is_empty() {
            return self.policy_save(group);
        }
        // An older daemon must reject the whole edit instead of ignoring a new field.
        self.call_state_snapshot(
            rpc_method::POLICY_SAVE_WITH_RULES,
            json!({ "group": group, "edits": edits }),
            None,
        )
    }

    pub fn policy_delete(self: &Arc<Self>, id: i64) -> CoreResult<StateSnapshot> {
        self.call_state_snapshot(rpc_method::POLICY_DELETE, json!({ "id": id }), None)
    }

    pub fn policy_reorder(self: &Arc<Self>, ids: &[i64]) -> CoreResult<StateSnapshot> {
        self.call_state_snapshot(rpc_method::POLICY_REORDER, json!({ "ids": ids }), None)
    }

    pub fn policy_apply_template(self: &Arc<Self>, language: &str) -> CoreResult<StateSnapshot> {
        self.call_state_snapshot(
            rpc_method::POLICY_APPLY_TEMPLATE,
            json!({ "language": language }),
            None,
        )
    }

    pub fn policy_select(
        self: &Arc<Self>,
        group_tag: &str,
        target_tag: &str,
        sub_group_id: i64,
    ) -> CoreResult<StateSnapshot> {
        self.call_state_snapshot(
            rpc_method::POLICY_SELECT,
            json!({ "groupTag": group_tag, "targetTag": target_tag, "subGroupId": sub_group_id }),
            None,
        )
    }

    pub fn policy_test_group(
        self: &Arc<Self>,
        group_tag: &str,
        timeout_ms: u32,
    ) -> CoreResult<Value> {
        self.call_raw(
            rpc_method::POLICY_TEST_GROUP,
            json!({ "groupTag": group_tag, "timeoutMs": timeout_ms }),
            None,
        )
    }

    pub fn sync_test(
        self: &Arc<Self>,
        url: &str,
        username: &str,
        password: &str,
    ) -> CoreResult<Value> {
        self.call_raw(
            rpc_method::SYNC_TEST,
            json!({"draft":{"url":url,"username":username,"password":password}}),
            None,
        )
    }

    pub fn sync_inspect(self: &Arc<Self>) -> CoreResult<CloudRemoteMeta> {
        self.call(rpc_method::SYNC_INSPECT, json!({}), None)
    }

    pub fn sync_push(self: &Arc<Self>, modules: Option<&[String]>) -> CoreResult<Value> {
        let params = match modules {
            Some(list) if !list.is_empty() => json!({ "modules": list }),
            _ => json!({}),
        };
        self.call_raw(rpc_method::SYNC_PUSH, params, None)
    }

    pub fn sync_pull(self: &Arc<Self>, modules: Option<&[String]>) -> CoreResult<Value> {
        let params = match modules {
            Some(list) if !list.is_empty() => json!({ "modules": list }),
            _ => json!({}),
        };
        self.call_raw(rpc_method::SYNC_PULL, params, None)
    }

    pub fn core_probe_status(self: &Arc<Self>, token: &str) -> CoreResult<CoreStatus> {
        self.call(
            rpc_method::CORE_PROBE_STATUS,
            json!({ "token": token }),
            None,
        )
    }

    pub fn record_stderr_for_test(&self, msg: &str) -> CoreLogEntry {
        self.state.lock().unwrap().stderr_ring.record(msg)
    }
}

fn format_exit_status(status: std::process::ExitStatus) -> String {
    if let Some(code) = status.code() {
        return format!("hacbox-core exited (code {code})");
    }
    #[cfg(unix)]
    {
        use std::os::unix::process::ExitStatusExt;
        if let Some(sig) = status.signal() {
            return format!("hacbox-core exited (signal {sig})");
        }
    }
    "hacbox-core exited".into()
}

fn is_pid_alive(pid: u32) -> bool {
    if pid == 0 {
        return false;
    }
    #[cfg(target_os = "macos")]
    {
        let Ok(pid) = libc::pid_t::try_from(pid) else {
            return false;
        };
        // SAFETY: the PID is positive. Signal 0 only probes existence,
        // including processes that the current user may not signal.
        (unsafe { libc::kill(pid, 0) } == 0)
            || io::Error::last_os_error().raw_os_error() == Some(libc::EPERM)
    }
    #[cfg(all(unix, not(target_os = "macos")))]
    {
        Path::new(&format!("/proc/{pid}")).exists()
    }
    #[cfg(not(unix))]
    {
        // On Windows we rely primarily on background-endpoint.json removal; legacy fallback returns false.
        let _ = pid;
        false
    }
}

/// Unwraps either a Go `{"state": StateSnapshot, ...}` wrapper envelope or a bare
/// `StateSnapshot`, rejecting unrelated objects so silent empty-state corruption cannot happen.
pub fn decode_state_snapshot_envelope(val: Value) -> CoreResult<StateSnapshot> {
    if let Some(inner) = val.get("state")
        && inner.is_object()
    {
        return serde_json::from_value(inner.clone()).map_err(CoreClientError::from);
    }
    if val.get("settings").is_some() || val.get("status").is_some() {
        return serde_json::from_value(val).map_err(CoreClientError::from);
    }
    Err(CoreClientError::Transport(
        "unexpected state snapshot envelope (missing state/settings/status)".into(),
    ))
}

/// Decodes Go's `policy/list` envelope (`{"policyGroups": [...], "runtimeGroups": [...]}`),
/// also tolerating a bare `PolicyGroup[]` array or JSON `null`.
pub fn decode_policy_list_envelope(val: Value) -> CoreResult<PolicyListResponse> {
    if val.is_null() {
        return Ok(PolicyListResponse::default());
    }
    if val.is_array() {
        let policy_groups: Vec<PolicyGroup> = serde_json::from_value(val)?;
        return Ok(PolicyListResponse {
            policy_groups,
            runtime_groups: Vec::new(),
        });
    }
    serde_json::from_value(val).map_err(CoreClientError::from)
}

/// Extracts the raw backup JSON payload from Go's `backup/export` envelope (`{"json": "..."}`).
pub fn decode_backup_export_envelope(val: &Value) -> CoreResult<String> {
    if let Some(raw) = val.get("json").and_then(Value::as_str) {
        return Ok(raw.to_string());
    }
    if let Some(raw) = val.as_str() {
        return Ok(raw.to_string());
    }
    Err(CoreClientError::Transport(
        "backup/export response missing json string".into(),
    ))
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::net::TcpListener;

    #[test]
    fn mac_upgrade_preserves_running_modes_even_for_manual_connections() {
        let mut previous = StateSnapshot::default();
        assert!(RunningModes::capture(&previous).is_none());
        previous.status.state = crate::models::CoreState::Running;
        let mut next = StateSnapshot::default();
        next.settings.auto_connect = false;
        assert!(RunningModes::capture(&previous).unwrap().can_restore(&next));

        previous.status.tun_active = true;
        let tun = RunningModes::capture(&previous).unwrap();
        assert!(!tun.can_restore(&next));
        next.settings.tun_enabled = true;
        assert!(!tun.can_restore(&next));
        next.privilege.tun_ready = true;
        assert!(tun.can_restore(&next));

        previous.status.tun_active = false;
        previous.settings.win_bridge_enabled = true;
        previous.settings.system_proxy_enabled = true;
        let combined = RunningModes::capture(&previous).unwrap();
        next.settings = previous.settings;
        assert!(!combined.can_restore(&next));
        next.privilege.win_bridge_available = true;
        assert!(combined.can_restore(&next));
        next.settings.system_proxy_enabled = false;
        assert!(!combined.can_restore(&next));
    }

    #[cfg(target_os = "macos")]
    #[test]
    fn packaged_macos_background_handoff_and_reconnect() {
        let Some(bundle) = std::env::var_os("HACBOX_TEST_MACOS_APP") else {
            return; // The distribution smoke job supplies the native app.
        };
        let contents = PathBuf::from(bundle)
            .join("Contents")
            .canonicalize()
            .unwrap();
        for isolated in [true, false] {
            verify_mac_background(&contents, isolated);
        }
    }

    #[cfg(target_os = "macos")]
    fn verify_mac_background(contents: &Path, isolated: bool) {
        let dir = temp_dir("mac-background");
        let connect = |isolated| {
            CoreClient::with_desktop_isolation(
                CoreClientConfig {
                    data_dir: dir.clone(),
                    ruleset_dir: contents.join("Resources/rulesets"),
                    core_binary_path: contents.join("MacOS/hacbox-core"),
                    platform: PlatformKind::MacOS,
                    auto_reconnect: false,
                },
                isolated,
            )
        };
        let first = connect(isolated);
        assert_eq!(first.connect().unwrap(), CoreTransportMode::Stdio);
        let mut settings = first.get_state().unwrap().settings;
        settings.system_proxy_enabled = false;
        settings.outbound_mode = "DIRECT".into();
        settings.mixed_port = std::net::TcpListener::bind("127.0.0.1:0")
            .unwrap()
            .local_addr()
            .unwrap()
            .port();
        first
            .settings_update(
                &settings,
                Some(&["systemProxyEnabled", "outboundMode", "mixedPort"]),
                None,
                false,
            )
            .unwrap();
        let running = first.core_start().unwrap();
        // This only probes packaging. Installation always needs an explicit action.
        assert_eq!(running.privilege.tun_supported, !isolated);
        assert!(!running.privilege.win_bridge_available);
        assert_eq!(running.status.state, crate::CoreState::Running);
        assert!(first.prepare_background());
        first.cancel_background();
        assert!(!dir.join("background-endpoint.json").exists());
        assert!(first.prepare_background());
        assert!(first.detach_background());
        let mismatched = connect(!isolated);
        let rejected = mismatched.connect().is_err();
        mismatched.shutdown();
        let second = connect(isolated);
        let result = second
            .connect()
            .and_then(|mode| second.get_state().map(|snap| (mode, snap)));
        let listener = std::net::TcpStream::connect(("127.0.0.1", settings.mixed_port));
        second.shutdown();
        let (mode, snap) = result.unwrap();
        assert!(rejected, "adopted a core with a different isolation policy");
        assert!(listener.is_ok());
        assert_eq!(mode, CoreTransportMode::Service);
        assert!(snap.server_instance_id.is_some());
        assert_eq!(snap.server_instance_id, running.server_instance_id);
        assert_eq!(snap.status.state, crate::CoreState::Running);
        assert!(!dir.join("background-endpoint.json").exists());
        assert!(!dir.join("macos-proxy.json").exists());
        std::fs::remove_dir_all(dir).unwrap();
    }

    #[cfg(target_os = "macos")]
    #[test]
    fn legacy_background_probe_uses_positive_macos_pids() {
        assert!(is_pid_alive(std::process::id()));
        assert!(!is_pid_alive(0));
        assert!(!is_pid_alive(u32::MAX));
    }

    fn temp_dir(label: &str) -> PathBuf {
        // macOS wall-clock resolution can put parallel stdio fixtures in the
        // same microsecond. Each fixture writes a different executable.
        static NEXT_DIR: AtomicU64 = AtomicU64::new(0);
        let mut p = std::env::temp_dir();
        p.push(format!(
            "hacbox-core-client-test-{}-{}-{}-{}",
            label,
            std::process::id(),
            NEXT_DIR.fetch_add(1, Ordering::Relaxed),
            std::time::SystemTime::now()
                .duration_since(std::time::UNIX_EPOCH)
                .unwrap()
                .as_nanos()
        ));
        std::fs::create_dir_all(&p).unwrap();
        p
    }

    #[cfg(any(target_os = "linux", target_os = "macos"))]
    fn stdio_fixture(behavior: &str, platform: PlatformKind) -> (Arc<CoreClient>, PathBuf) {
        use std::os::unix::fs::PermissionsExt;

        let dir = temp_dir("stdio-ready");
        let core = dir.join("core");
        // Read the queued ping first, as an old core would. Keep stdin open
        // after the reply so the test can distinguish a timeout from EOF.
        let script = format!(
            r#"#!/bin/sh
[ "$HACBOX_STDIO_READY" = 1 ] || exit 2
read -r request || exit 3
case "$request" in *ping*) ;; *) exit 4 ;; esac
ready() {{ echo '{{"jsonrpc":"2.0","method":"event/stdioReady","params":{{}}}}'; }}
pong() {{ echo '{{"jsonrpc":"2.0","id":1,"result":{{"pong":true}}}}'; }}
{behavior}
while read -r line; do :; done
"#
        );
        std::fs::write(&core, script).unwrap();
        std::fs::set_permissions(&core, std::fs::Permissions::from_mode(0o700)).unwrap();
        let client = CoreClient::new(CoreClientConfig {
            data_dir: dir.clone(),
            ruleset_dir: dir.clone(),
            core_binary_path: core,
            platform,
            auto_reconnect: false,
        });
        (client, dir)
    }

    #[cfg(any(target_os = "linux", target_os = "macos"))]
    fn stdio_handshake(behavior: &str) -> CoreResult<()> {
        let (client, dir) = stdio_fixture(behavior, PlatformKind::current());
        let result = client.spawn_stdio_core();
        assert!(client.state.lock().unwrap().pending.is_empty());
        if result.is_err() {
            assert!(client.state.lock().unwrap().transport.is_none());
        }
        client.disconnect_transport(true, CoreClientError::NotConnected);
        std::fs::remove_dir_all(dir).unwrap();
        result
    }

    #[cfg(any(target_os = "linux", target_os = "macos"))]
    #[test]
    fn macos_quit_allows_proxy_restore_and_cleanup_after_eof() {
        let (client, dir) = stdio_fixture(
            r#"
ready; pong
read -r cancel || exit 5
case "$cancel" in *core/cancelBackground*) ;; *) exit 6 ;; esac
echo '{"jsonrpc":"2.0","id":2,"result":true}'
read -r stop || exit 7
case "$stop" in *core/stop*) ;; *) exit 8 ;; esac
sleep 5.3
echo '{"jsonrpc":"2.0","id":3,"result":{}}'
while read -r line; do :; done
: > "$3/cleaned"
"#,
            PlatformKind::MacOS,
        );
        client.spawn_stdio_core().unwrap();
        client.shutdown();
        assert!(dir.join("cleaned").is_file());
        std::fs::remove_dir_all(dir).unwrap();
    }

    #[cfg(any(target_os = "linux", target_os = "macos"))]
    #[test]
    fn cold_start_does_not_consume_ping_deadline() {
        stdio_handshake("sleep 5.3; ready; pong").unwrap();
    }

    #[cfg(any(target_os = "linux", target_os = "macos"))]
    #[test]
    fn ready_is_not_pong_and_does_not_extend_ping_deadline() {
        let start = std::time::Instant::now();
        let result = stdio_handshake("ready; ready");
        assert!(matches!(result, Err(CoreClientError::Timeout { method }) if method == "ping"));
        assert!(start.elapsed() < Duration::from_secs(15));
    }

    #[cfg(any(target_os = "linux", target_os = "macos"))]
    #[test]
    fn legacy_pong_and_early_exit_do_not_wait_for_ready() {
        let start = std::time::Instant::now();
        stdio_handshake("pong").unwrap();
        assert!(stdio_handshake("exit 1").is_err());
        assert!(start.elapsed() < Duration::from_secs(10));
    }

    #[cfg(target_os = "linux")]
    #[test]
    fn linux_service_removal_uses_desktop_helper_and_propagates_cancellation() {
        use std::os::unix::fs::PermissionsExt;

        let dir = temp_dir("uninstall");
        let helper = dir.join("test core");
        let client = CoreClient::new(CoreClientConfig {
            data_dir: dir.clone(),
            ruleset_dir: dir.clone(),
            core_binary_path: helper.clone(),
            platform: PlatformKind::Linux,
            auto_reconnect: false,
        });
        for (code, success) in [(1, false), (0, true)] {
            let script = format!(
                "#!/bin/sh
[ \"$1\" = --request-uninstall-service ] || exit 2
exit {code}
"
            );
            std::fs::write(&helper, script).unwrap();
            std::fs::set_permissions(&helper, std::fs::Permissions::from_mode(0o700)).unwrap();
            assert_eq!(client.privilege_uninstall().is_ok(), success);
            assert_eq!(client.state.lock().unwrap().privilege_changed, success);
        }
        std::fs::remove_dir_all(dir).unwrap();
    }

    #[test]
    fn spawn_failure_rejects_missing_binary_without_retrying() {
        let dir = temp_dir("missing-bin");
        let client = CoreClient::new(CoreClientConfig {
            data_dir: dir.clone(),
            ruleset_dir: dir.clone(),
            core_binary_path: dir.join("does-not-exist-core.exe"),
            platform: PlatformKind::current(),
            auto_reconnect: false,
        });
        let err = client.connect().unwrap_err();
        assert!(matches!(err, CoreClientError::BinaryNotFound(_)));
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn recovery_never_switches_transport_or_uses_a_background_core() {
        struct RejectWrites;
        impl TransportWriter for RejectWrites {
            fn write_frame(&mut self, _: &[u8]) -> io::Result<()> {
                panic!("unexpected recovery write")
            }
            fn close_write(&mut self) {}
        }
        let client = CoreClient::new(CoreClientConfig {
            data_dir: PathBuf::new(),
            ruleset_dir: PathBuf::new(),
            core_binary_path: PathBuf::new(),
            platform: PlatformKind::current(),
            auto_reconnect: false,
        });
        assert!(matches!(
            client.start_on_service(7),
            Err(CoreClientError::NotConnected)
        ));
        {
            let mut st = client.state.lock().unwrap();
            st.transport = Some(ActiveTransport {
                generation: 7,
                mode: CoreTransportMode::Service,
                writer: Arc::new(Mutex::new(Box::new(RejectWrites))),
                child: None,
            });
            st.background = Some(BackgroundOwner {
                pid: 1,
                legacy: false,
            });
        }
        assert!(client.ready_service_generation().is_none());
        assert!(client.start_on_service(7).is_err());
        client.state.lock().unwrap().background = None;
        let generation = client.ready_service_generation().unwrap();
        client
            .state
            .lock()
            .unwrap()
            .transport
            .as_mut()
            .unwrap()
            .generation += 1;
        assert!(client.start_on_service(generation).is_err());
        assert!(client.service_state(generation).is_err());
        client.state.lock().unwrap().connecting = true;
        assert!(client.start_on_service(8).is_err());
        {
            let mut st = client.state.lock().unwrap();
            st.connecting = false;
            st.transport.as_mut().unwrap().mode = CoreTransportMode::Stdio;
        }
        assert!(client.start_on_service(8).is_err());
        assert!(client.state.lock().unwrap().pending.is_empty());
    }

    #[test]
    fn tcp_service_auth_rpc_events_and_log_stream_resync() {
        let dir = temp_dir("tcp-service");
        let fake_bin = dir.join("hacbox-core.bin");
        std::fs::write(&fake_bin, b"fake-core-binary-v1").unwrap();
        let sha = crate::endpoint::sha256_file(&fake_bin).unwrap();

        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let addr = listener.local_addr().unwrap();
        let ep = ServiceEndpointFile {
            addr: addr.to_string(),
            socket_path: None,
            token: "secret-token-123".into(),
            pid: std::process::id(),
            started_at: 1000,
            binary_path: Some(fake_bin.to_string_lossy().into_owned()),
            binary_sha256: Some(sha),
        };
        std::fs::write(
            dir.join("service-endpoint.json"),
            serde_json::to_string(&ep).unwrap(),
        )
        .unwrap();

        let server_thread = thread::spawn(move || {
            let (mut stream, _) = listener.accept().unwrap();
            let mut reader = BufReader::new(stream.try_clone().unwrap());
            let mut line = String::new();
            while reader.read_line(&mut line).unwrap_or(0) > 0 {
                let req: Value = serde_json::from_str(line.trim()).unwrap();
                let id = req["id"].as_u64().unwrap();
                let method = req["method"].as_str().unwrap();
                let resp = match method {
                    "auth" => json!({
                        "jsonrpc": "2.0",
                        "id": id,
                        "result": { "ok": true, "background": false, "pid": ep.pid }
                    }),
                    "ping" => json!({ "jsonrpc": "2.0", "id": id, "result": { "pong": true } }),
                    "logs/setStream" => {
                        let enabled = req["params"]["enabled"].as_bool().unwrap_or(false);
                        json!({ "jsonrpc": "2.0", "id": id, "result": { "enabled": enabled } })
                    }
                    "logs/recent" => json!({
                        "jsonrpc": "2.0",
                        "id": id,
                        "result": [{ "id": 1, "timestampMs": 100, "level": 2, "message": "from-go" }]
                    }),
                    "state/get" | "core/start" => json!({"jsonrpc":"2.0","id":id,"result":{
                        "settings":{}, "status":{"state": if method=="core/start" {"RUNNING"} else {"STOPPED"}}
                    }}),
                    "core/stop" => json!({ "jsonrpc": "2.0", "id": id, "result": {} }),
                    _ => json!({ "jsonrpc": "2.0", "id": id, "result": {} }),
                };
                let mut out = serde_json::to_string(&resp).unwrap();
                out.push('\n');
                stream.write_all(out.as_bytes()).unwrap();
                if method == "ping" {
                    let notif = json!({
                        "jsonrpc": "2.0",
                        "method": "event/stats",
                        "params": { "running": true, "logCount": 5 }
                    });
                    let mut n = serde_json::to_string(&notif).unwrap();
                    n.push('\n');
                    stream.write_all(n.as_bytes()).unwrap();
                }
                line.clear();
            }
        });

        let client = CoreClient::new(CoreClientConfig {
            data_dir: dir.clone(),
            ruleset_dir: dir.clone(),
            core_binary_path: fake_bin,
            platform: PlatformKind::current(),
            auto_reconnect: false,
        });
        let seen_stats = Arc::new(Mutex::new(Vec::<crate::models::CoreStatsSnapshot>::new()));
        let seen_clone = Arc::clone(&seen_stats);
        client.on_event(Arc::new(move |ev| {
            if let CoreEvent::Stats(s) = ev {
                seen_clone.lock().unwrap().push(s);
            }
        }));

        client.record_stderr_for_test("[core] local stderr diagnostic");
        let mode = client.connect().unwrap();
        assert_eq!(mode, CoreTransportMode::Service);
        let service = client.ready_service_generation().unwrap();
        assert_eq!(
            client.service_state(service).unwrap().status.state,
            crate::models::CoreState::Stopped
        );
        assert_eq!(
            client.start_on_service(service).unwrap().status.state,
            crate::models::CoreState::Running
        );
        let pong = client.ping().unwrap();
        assert_eq!(pong["pong"], json!(true));

        let logs = client.logs_recent().unwrap();
        assert_eq!(logs.len(), 2);
        assert!(logs.iter().any(|l| l.message == "from-go"));
        assert!(
            logs.iter()
                .any(|l| l.message == "[core] local stderr diagnostic")
        );

        let stream_res = client.logs_set_stream(true).unwrap();
        assert_eq!(stream_res["enabled"], json!(true));

        // Give event thread a moment to observe stats notification with augmented logCount (5 + 1 = 6)
        for _ in 0..40 {
            if !seen_stats.lock().unwrap().is_empty() {
                break;
            }
            thread::sleep(Duration::from_millis(10));
        }
        assert_eq!(seen_stats.lock().unwrap()[0].log_count, Some(6));

        client.shutdown();
        let _ = server_thread.join();
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn stale_generation_disconnect_does_not_reject_new_transport() {
        let dir = temp_dir("stale-gen");
        let fake_bin = dir.join("hacbox-core.bin");
        std::fs::write(&fake_bin, b"v1").unwrap();
        let sha = crate::endpoint::sha256_file(&fake_bin).unwrap();

        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let addr = listener.local_addr().unwrap();
        let ep = ServiceEndpointFile {
            addr: addr.to_string(),
            socket_path: None,
            token: "tok".into(),
            pid: std::process::id(),
            started_at: 1000,
            binary_path: Some(fake_bin.to_string_lossy().into_owned()),
            binary_sha256: Some(sha),
        };
        std::fs::write(
            dir.join("service-endpoint.json"),
            serde_json::to_string(&ep).unwrap(),
        )
        .unwrap();

        let srv = thread::spawn(move || {
            let (mut stream, _) = listener.accept().unwrap();
            let mut reader = BufReader::new(stream.try_clone().unwrap());
            let mut line = String::new();
            while reader.read_line(&mut line).unwrap_or(0) > 0 {
                let req: Value = serde_json::from_str(line.trim()).unwrap();
                let id = req["id"].as_u64().unwrap();
                let method = req["method"].as_str().unwrap();
                let result = if method == "auth" {
                    json!({ "ok": true, "background": false, "pid": ep.pid })
                } else {
                    json!({ "ok": true })
                };
                let mut out =
                    serde_json::to_string(&json!({ "jsonrpc": "2.0", "id": id, "result": result }))
                        .unwrap();
                out.push('\n');
                let _ = stream.write_all(out.as_bytes());
                line.clear();
            }
        });

        let client = CoreClient::new(CoreClientConfig {
            data_dir: dir.clone(),
            ruleset_dir: dir.clone(),
            core_binary_path: fake_bin,
            platform: PlatformKind::current(),
            auto_reconnect: false,
        });
        client.connect().unwrap();
        let (tx, rx) = mpsc::channel();
        client.on_event(Arc::new(move |event| {
            if let CoreEvent::CoreState(status) = event {
                tx.send(status.status_revision).unwrap();
            }
        }));
        let current = client
            .state
            .lock()
            .unwrap()
            .transport
            .as_ref()
            .unwrap()
            .generation;
        for generation in [9999, current] {
            let event = CoreEvent::from_notification(
                "event/coreState",
                json!({"state": "RUNNING", "statusRevision": generation}),
            );
            client.emit(Some(generation), event);
        }
        assert_eq!(
            rx.try_iter().collect::<Vec<_>>(),
            vec![Some(current as i64)]
        );

        // Calling disconnect on an obsolete generation (9999) MUST be a no-op!
        assert!(!client.disconnect_generation(
            9999,
            false,
            CoreClientError::Transport("stale".into())
        ));
        // Live transport still responds cleanly!
        assert_eq!(client.ping().unwrap()["ok"], json!(true));
        client.shutdown();
        let _ = srv.join();
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn go_null_slices_deserialize_cleanly_in_fresh_snapshot_and_bundles() {
        let fresh_go_snapshot = json!({
            "snapshotRevision": 1,
            "serverInstanceId": "inst-fresh",
            "settings": {
                "outboundMode": "RULE",
                "mixedPort": 7890,
                "perAppEntries": null,
                "tunAppBundles": null,
                "winBridgeBundles": null,
                "winBridgeEntries": null,
                "externalController": null
            },
            "groups": null,
            "profiles": null,
            "rules": null,
            "routingProfiles": null,
            "policyGroups": [
                {
                    "id": 1,
                    "tag": "Proxy",
                    "type": "selector",
                    "memberRefs": null,
                    "sourceGroupIds": null
                }
            ],
            "runtimeGroups": [
                {
                    "tag": "Proxy",
                    "type": "selector",
                    "chain": null,
                    "all": null
                }
            ],
            "tailscaleStatus": {
                "running": false,
                "peers": null,
                "self": {
                    "hostName": "desktop",
                    "tailscaleIps": null
                }
            },
            "status": { "state": "STOPPED" },
            "privilege": { "platform": "windows" },
            "timestamp": 1700000000
        });

        let snap: StateSnapshot = serde_json::from_value(fresh_go_snapshot.clone()).unwrap();
        assert_eq!(snap.settings.mixed_port, 7890);
        assert!(snap.settings.per_app_entries.is_empty());
        assert!(snap.settings.tun_app_bundles.is_empty());
        assert!(snap.settings.win_bridge_bundles.is_empty());
        assert!(snap.settings.win_bridge_entries.is_empty());
        assert!(snap.groups.is_empty());
        assert!(snap.profiles.is_empty());
        assert!(snap.rules.is_empty());
        assert!(snap.policy_groups.unwrap()[0].member_refs.is_empty());
        assert!(snap.runtime_groups.unwrap()[0].all.is_empty());
        assert!(snap.tailscale_status.unwrap().peers.is_empty());

        // Event decoder also decodes null-slice stateSync cleanly (not CoreEvent::Custom!)
        let ev = CoreEvent::from_notification("event/stateSync", fresh_go_snapshot);
        assert!(matches!(ev, CoreEvent::StateSync(_)));

        // Uninstalled AppBundleInfo with null detectedPaths / processHints
        let bundle_json = json!({
            "id": "git",
            "name": "Git",
            "installed": false,
            "processHints": null,
            "detectedPaths": null
        });
        let bundle: AppBundleInfo = serde_json::from_value(bundle_json).unwrap();
        assert_eq!(bundle.id, "git");
        assert!(bundle.detected_paths.is_empty());
        assert!(bundle.process_hints.is_empty());
    }

    #[test]
    fn rpc_envelopes_decode_all_go_wrapper_shapes_and_reject_empty_objects() {
        use crate::models::CoreState;
        let inner_snap = json!({
            "snapshotRevision": 7,
            "settings": { "outboundMode": "GLOBAL", "mixedPort": 7890 },
            "status": { "state": "RUNNING", "mixedPort": 7890 }
        });

        // 1. All 6 wrapped {"state": snap, ...} Go responses decode cleanly
        for envelope in [
            json!({ "ok": true, "outboundChanged": true, "state": inner_snap }),
            json!({ "group": { "id": 1, "tag": "Proxy" }, "state": inner_snap }),
            json!({ "profile": { "id": "default", "name": "Default" }, "state": inner_snap }),
            json!({ "status": { "running": false }, "state": inner_snap }),
        ] {
            let decoded = decode_state_snapshot_envelope(envelope).unwrap();
            assert_eq!(decoded.snapshot_revision, Some(7));
            assert_eq!(decoded.status.state, CoreState::Running);
        }

        // 2. Direct StateSnapshot also decodes cleanly
        let direct = decode_state_snapshot_envelope(inner_snap).unwrap();
        assert_eq!(direct.status.state, CoreState::Running);

        // 3. Unrecognized wrapper without `state`/`settings`/`status` MUST error (never silent Stopped)
        assert!(decode_state_snapshot_envelope(json!({ "ok": true })).is_err());

        // 4. policy/list object envelope with null slices
        let pol = decode_policy_list_envelope(json!({
            "policyGroups": [{ "id": 2, "tag": "Auto", "type": "urltest", "memberRefs": null }],
            "runtimeGroups": null
        }))
        .unwrap();
        assert_eq!(pol.policy_groups.len(), 1);
        assert_eq!(pol.policy_groups[0].tag, "Auto");
        assert!(pol.runtime_groups.is_empty());

        // 5. backup/export {"json": raw} unwraps exact raw string
        let raw_backup = r#"{"version":1,"groups":[]}"#;
        let exported = decode_backup_export_envelope(&json!({ "json": raw_backup })).unwrap();
        assert_eq!(exported, raw_backup);

        // 6. core/previewConfig envelope
        let preview: PreviewConfigResponse = serde_json::from_value(json!({
            "configJson": "{\"inbounds\":[]}",
            "valid": false,
            "error": "invalid dns",
            "warnings": null
        }))
        .unwrap();
        assert_eq!(preview.config_json, "{\"inbounds\":[]}");
        assert!(!preview.valid);
        assert_eq!(preview.error, "invalid dns");
        assert!(preview.warnings.is_empty());

        // 7. TailscalePingResult decodes Go float64 latencyMs (both fractional and integer)
        let ping_float: TailscalePingResult = serde_json::from_value(json!({
            "latencyMs": 12.45,
            "isDirect": true,
            "endpoint": "203.0.113.5:41641"
        }))
        .unwrap();
        assert!((ping_float.latency_ms - 12.45).abs() < 1e-6);
        assert!(ping_float.is_direct);
        let ping_int: TailscalePingResult = serde_json::from_value(json!({
            "latencyMs": 28,
            "isDirect": false,
            "derpRegionCode": "tok"
        }))
        .unwrap();
        assert!((ping_int.latency_ms - 28.0).abs() < 1e-6);
        assert_eq!(ping_int.derp_region_code.as_deref(), Some("tok"));

        // 8. AppSettings.dashboard_style decodes & serializes as camelCase `dashboardStyle` without duplicating into `extra`
        let settings: AppSettings = serde_json::from_value(json!({
            "outboundMode": "RULE",
            "dashboardStyle": "focus"
        }))
        .unwrap();
        assert_eq!(settings.dashboard_style, "focus");
        assert!(!settings.extra.contains_key("dashboardStyle"));
        let serialized = serde_json::to_value(&settings).unwrap();
        assert_eq!(serialized.get("dashboardStyle"), Some(&json!("focus")));

        let default_settings = AppSettings::default();
        let default_serialized = serde_json::to_value(&default_settings).unwrap();
        assert!(default_serialized.get("dashboardStyle").is_none());
    }
}
