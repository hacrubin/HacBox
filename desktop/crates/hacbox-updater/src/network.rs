use std::collections::BTreeMap;
use std::io::Read;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Condvar, Mutex, mpsc};
use std::thread;
use std::time::{Duration, Instant};

use thiserror::Error;

pub const PROXY_HEDGE_DELAY_MS: u64 = 1_200;
pub const CHECK_TIMEOUT_MS: u64 = 30_000;
pub const REQUEST_TIMEOUT_MS: u64 = 10_000;
pub const MAX_METADATA_BYTES: usize = 4 * 1024 * 1024;

#[derive(Debug, Error, Clone)]
pub enum UpdateNetError {
    #[error("{0}")]
    Http(String),
    #[error("{0}")]
    Cancelled(String),
    #[error("{0}")]
    Timeout(String),
    #[error("{0}")]
    Transport(String),
}

impl UpdateNetError {
    pub fn is_http(&self) -> bool {
        matches!(self, Self::Http(_))
    }

    pub fn is_cancelled(&self) -> bool {
        matches!(self, Self::Cancelled(_))
    }
}

pub fn pick_failure(primary: UpdateNetError, fallback: UpdateNetError) -> UpdateNetError {
    if primary.is_http() && !fallback.is_http() {
        primary
    } else {
        fallback
    }
}

/// Cooperative cancellation signal supporting hierarchical child tokens and reason propagation.
#[derive(Debug, Clone)]
pub struct CancelToken {
    inner: Arc<CancelInner>,
}

#[derive(Debug)]
struct CancelInner {
    cancelled: AtomicBool,
    reason: Mutex<Option<String>>,
    cv: Condvar,
    parent: Option<Arc<CancelInner>>,
}

impl Default for CancelToken {
    fn default() -> Self {
        Self::new()
    }
}

impl CancelToken {
    pub fn new() -> Self {
        Self {
            inner: Arc::new(CancelInner {
                cancelled: AtomicBool::new(false),
                reason: Mutex::new(None),
                cv: Condvar::new(),
                parent: None,
            }),
        }
    }

    pub fn child(&self) -> Self {
        Self {
            inner: Arc::new(CancelInner {
                cancelled: AtomicBool::new(false),
                reason: Mutex::new(None),
                cv: Condvar::new(),
                parent: Some(Arc::clone(&self.inner)),
            }),
        }
    }

    pub fn cancel(&self, reason: impl Into<String>) {
        if !self.inner.cancelled.swap(true, Ordering::AcqRel) {
            let mut slot = self.inner.reason.lock().unwrap();
            *slot = Some(reason.into());
            self.inner.cv.notify_all();
        }
    }

    pub fn is_cancelled(&self) -> bool {
        if self.inner.cancelled.load(Ordering::Acquire) {
            return true;
        }
        if let Some(ref p) = self.inner.parent {
            return p.cancelled.load(Ordering::Acquire)
                || p.parent
                    .as_ref()
                    .is_some_and(|gp| gp.cancelled.load(Ordering::Acquire));
        }
        false
    }

    pub fn reason(&self) -> String {
        if let Some(r) = self.inner.reason.lock().unwrap().clone() {
            return r;
        }
        if let Some(ref p) = self.inner.parent
            && let Some(r) = p.reason.lock().unwrap().clone()
        {
            return r;
        }
        "检查更新已取消".to_string()
    }

    pub fn check(&self) -> Result<(), UpdateNetError> {
        if self.is_cancelled() {
            Err(UpdateNetError::Cancelled(self.reason()))
        } else {
            Ok(())
        }
    }
}

pub struct HttpResponseStream {
    pub status: u16,
    pub content_length: Option<u64>,
    pub content_range: Option<String>,
    pub etag: Option<String>,
    pub last_modified: Option<String>,
    pub reader: Box<dyn Read + Send>,
}

pub trait UpdateTransport: Send + Sync {
    fn get_stream(
        &self,
        url: &str,
        headers: &BTreeMap<String, String>,
        proxy_port: u16,
        timeout: Duration,
        cancel: &CancelToken,
    ) -> Result<HttpResponseStream, UpdateNetError>;
}

/// Real `ureq` 2.12 HTTP/HTTPS transport (`rustls` + `ring` + `webpki-roots`, zero OpenSSL/CMake).
#[derive(Debug, Default, Clone)]
pub struct UreqTransport;

impl UpdateTransport for UreqTransport {
    fn get_stream(
        &self,
        url: &str,
        headers: &BTreeMap<String, String>,
        proxy_port: u16,
        timeout: Duration,
        cancel: &CancelToken,
    ) -> Result<HttpResponseStream, UpdateNetError> {
        cancel.check()?;
        let mut builder = ureq::AgentBuilder::new()
            .timeout_connect(timeout.min(Duration::from_secs(10)))
            .timeout_read(timeout)
            .timeout_write(timeout);
        if proxy_port > 0 {
            let proxy = ureq::Proxy::new(format!("http://127.0.0.1:{proxy_port}"))
                .map_err(|e| UpdateNetError::Transport(format!("invalid proxy: {e}")))?;
            builder = builder.proxy(proxy);
        }
        let agent = builder.build();
        let mut req = agent.get(url);
        for (k, v) in headers {
            req = req.set(k, v);
        }
        cancel.check()?;
        match req.call() {
            Ok(resp) => {
                let status = resp.status();
                let content_length = resp
                    .header("content-length")
                    .and_then(|v| v.trim().parse::<u64>().ok());
                let content_range = resp.header("content-range").map(str::to_string);
                let etag = resp.header("etag").map(str::to_string);
                let last_modified = resp.header("last-modified").map(str::to_string);
                Ok(HttpResponseStream {
                    status,
                    content_length,
                    content_range,
                    etag,
                    last_modified,
                    reader: resp.into_reader(),
                })
            }
            Err(ureq::Error::Status(code, resp)) => {
                let content_length = resp
                    .header("content-length")
                    .and_then(|v| v.trim().parse::<u64>().ok());
                let content_range = resp.header("content-range").map(str::to_string);
                let etag = resp.header("etag").map(str::to_string);
                let last_modified = resp.header("last-modified").map(str::to_string);
                Ok(HttpResponseStream {
                    status: code,
                    content_length,
                    content_range,
                    etag,
                    last_modified,
                    reader: resp.into_reader(),
                })
            }
            Err(ureq::Error::Transport(t)) => {
                if cancel.is_cancelled() {
                    return Err(UpdateNetError::Cancelled(cancel.reason()));
                }
                if t.kind() == ureq::ErrorKind::Io {
                    return Err(UpdateNetError::Timeout(format!("检查更新连接超时: {t}")));
                }
                Err(UpdateNetError::Transport(format!("网络请求失败: {t}")))
            }
        }
    }
}

pub fn read_metadata_response(
    mut resp: HttpResponseStream,
    cancel: &CancelToken,
    deadline: Instant,
) -> Result<String, UpdateNetError> {
    cancel.check()?;
    if !(200..300).contains(&resp.status) {
        if resp.status == 403 || resp.status == 429 {
            return Err(UpdateNetError::Http(
                "GitHub API 请求频率受限，请稍后重试或开启代理后再检查".into(),
            ));
        }
        if resp.status == 404 {
            return Err(UpdateNetError::Http("未找到更新资源".into()));
        }
        return Err(UpdateNetError::Http(format!(
            "检查更新失败（HTTP {}）",
            resp.status
        )));
    }

    let mut out = Vec::new();
    let mut chunk = [0u8; 8192];
    loop {
        cancel.check()?;
        if Instant::now() >= deadline {
            return Err(UpdateNetError::Timeout("检查更新连接超时".into()));
        }
        match resp.reader.read(&mut chunk) {
            Ok(0) => break,
            Ok(n) => {
                if out.len() + n > MAX_METADATA_BYTES {
                    return Err(UpdateNetError::Transport("更新信息过大".into()));
                }
                out.extend_from_slice(&chunk[..n]);
            }
            Err(e) => {
                if cancel.is_cancelled() {
                    return Err(UpdateNetError::Cancelled(cancel.reason()));
                }
                if matches!(
                    e.kind(),
                    std::io::ErrorKind::TimedOut | std::io::ErrorKind::WouldBlock
                ) {
                    return Err(UpdateNetError::Timeout("检查更新连接超时".into()));
                }
                return Err(UpdateNetError::Transport(format!("读取更新信息失败: {e}")));
            }
        }
    }
    cancel.check()?;
    String::from_utf8(out).map_err(|_| UpdateNetError::Transport("更新响应不是有效 UTF-8".into()))
}

#[derive(Debug, Clone, Copy)]
pub struct NetworkTimings {
    pub hedge_delay: Duration,
    pub request_timeout: Duration,
    pub check_timeout: Duration,
}

impl Default for NetworkTimings {
    fn default() -> Self {
        Self {
            hedge_delay: Duration::from_millis(PROXY_HEDGE_DELAY_MS),
            request_timeout: Duration::from_millis(REQUEST_TIMEOUT_MS),
            check_timeout: Duration::from_millis(CHECK_TIMEOUT_MS),
        }
    }
}

/// Races complete, decoded metadata between local proxy (primary, given `hedge_delay` head start)
/// and direct connection (fallback). Mirrors `fetchUpdateMetadata` in `update-network.ts`:
/// - If proxy fails early, direct starts immediately.
/// - First valid decoded response wins and cancels the loser.
/// - If both fail, explicit `UpdateNetError::Http` takes precedence over transport noise.
pub fn fetch_update_metadata<T, F>(
    transport: &Arc<dyn UpdateTransport>,
    url: &str,
    headers: &BTreeMap<String, String>,
    proxy_port: u16,
    cancel: &CancelToken,
    timings: NetworkTimings,
    decode: F,
) -> Result<T, UpdateNetError>
where
    T: Send + 'static,
    F: Fn(&str) -> Result<T, UpdateNetError> + Send + Sync + 'static,
{
    cancel.check()?;
    let decode = Arc::new(decode);

    let run_attempt = |port: u16, local_cancel: CancelToken| -> Result<T, UpdateNetError> {
        let deadline = Instant::now() + timings.request_timeout;
        let resp =
            transport.get_stream(url, headers, port, timings.request_timeout, &local_cancel)?;
        let text = read_metadata_response(resp, &local_cancel, deadline)?;
        local_cancel.check()?;
        decode(&text)
    };

    if proxy_port == 0 {
        return run_attempt(0, cancel.child());
    }

    let proxy_cancel = cancel.child();
    let direct_cancel = cancel.child();
    let (tx, rx) = mpsc::channel::<(bool, Result<T, UpdateNetError>)>();
    let (release_tx, release_rx) = mpsc::channel::<()>();

    // Spawn primary (proxy) attempt
    {
        let t = Arc::clone(transport);
        let u = url.to_string();
        let h = headers.clone();
        let d = Arc::clone(&decode);
        let pc = proxy_cancel.clone();
        let tx_p = tx.clone();
        let rel = release_tx.clone();
        thread::spawn(move || {
            let deadline = Instant::now() + timings.request_timeout;
            let res = (|| -> Result<T, UpdateNetError> {
                let resp = t.get_stream(&u, &h, proxy_port, timings.request_timeout, &pc)?;
                let text = read_metadata_response(resp, &pc, deadline)?;
                pc.check()?;
                d(&text)
            })();
            if res.is_err() {
                let _ = rel.send(());
            }
            let _ = tx_p.send((true, res));
        });
    }

    // Spawn hedged direct attempt (waits up to hedge_delay or early proxy failure)
    {
        let t = Arc::clone(transport);
        let u = url.to_string();
        let h = headers.clone();
        let d = Arc::clone(&decode);
        let dc = direct_cancel.clone();
        let tx_d = tx;
        thread::spawn(move || {
            let _ = release_rx.recv_timeout(timings.hedge_delay);
            if dc.is_cancelled() {
                let _ = tx_d.send((false, Err(UpdateNetError::Cancelled(dc.reason()))));
                return;
            }
            let deadline = Instant::now() + timings.request_timeout;
            let res = (|| -> Result<T, UpdateNetError> {
                let resp = t.get_stream(&u, &h, 0, timings.request_timeout, &dc)?;
                let text = read_metadata_response(resp, &dc, deadline)?;
                dc.check()?;
                d(&text)
            })();
            let _ = tx_d.send((false, res));
        });
    }

    let mut proxy_err: Option<UpdateNetError> = None;
    let mut direct_err: Option<UpdateNetError> = None;
    let overall_deadline = Instant::now() + timings.check_timeout;

    for _ in 0..2 {
        let rem = overall_deadline.saturating_duration_since(Instant::now());
        if rem.is_zero() || cancel.is_cancelled() {
            proxy_cancel.cancel("检查更新超时，请稍后重试");
            direct_cancel.cancel("检查更新超时，请稍后重试");
            let _ = release_tx.send(());
            return Err(if cancel.is_cancelled() {
                UpdateNetError::Cancelled(cancel.reason())
            } else {
                UpdateNetError::Timeout("检查更新超时，请稍后重试".into())
            });
        }
        match rx.recv_timeout(rem) {
            Ok((is_proxy, Ok(val))) => {
                if is_proxy {
                    direct_cancel.cancel("proxy_won");
                } else {
                    proxy_cancel.cancel("direct_won");
                }
                let _ = release_tx.send(());
                return Ok(val);
            }
            Ok((is_proxy, Err(err))) => {
                if is_proxy {
                    proxy_err = Some(err);
                } else {
                    direct_err = Some(err);
                }
            }
            Err(_) => {
                proxy_cancel.cancel("检查更新超时，请稍后重试");
                direct_cancel.cancel("检查更新超时，请稍后重试");
                let _ = release_tx.send(());
                return Err(UpdateNetError::Timeout("检查更新超时，请稍后重试".into()));
            }
        }
    }

    if cancel.is_cancelled() {
        return Err(UpdateNetError::Cancelled(cancel.reason()));
    }
    match (proxy_err, direct_err) {
        (Some(p), Some(d)) => Err(pick_failure(p, d)),
        (Some(p), None) => Err(p),
        (None, Some(d)) => Err(d),
        (None, None) => Err(UpdateNetError::Transport("检查更新失败".into())),
    }
}
