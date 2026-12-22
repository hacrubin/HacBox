//! Synchronous, scoped transport for short-lived CLI and stdio MCP calls.
use std::fs;
use std::io::{BufRead, BufReader, Read, Write};
use std::net::{Ipv4Addr, SocketAddr, TcpStream};
use std::path::{Path, PathBuf};
use std::time::Duration;

use hacbox_platform::{default_os_data_dir, read_custom_data_dir};
use serde::Deserialize;
use serde_json::{Value, json};

use crate::{
    CoreClientError, CoreResult, LONG_RUNNING_RPC_TIMEOUT_MS, ServiceEndpointFile,
    parse_loopback_port, rpc_method,
};

pub fn data_dir(explicit: Option<PathBuf>) -> PathBuf {
    explicit
        .or_else(|| {
            std::env::var_os("HACBOX_DATA_DIR")
                .filter(|p| !p.is_empty())
                .map(PathBuf::from)
        })
        .unwrap_or_else(|| {
            let default = default_os_data_dir();
            read_custom_data_dir(&default).unwrap_or(default)
        })
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct Endpoint {
    protocol_version: u32,
    #[serde(flatten)]
    service: ServiceEndpointFile,
}

trait Stream: Read + Write + Send {}
impl<T: Read + Write + Send> Stream for T {}

struct Connection {
    stream: BufReader<Box<dyn Stream>>,
    id: u64,
    endpoint: ServiceEndpointFile,
}

fn invalid() -> CoreClientError {
    CoreClientError::Transport("Invalid agent endpoint or response".into())
}

fn open(ep: &ServiceEndpointFile, path: &Path) -> CoreResult<Box<dyn Stream>> {
    let timeout = Some(Duration::from_millis(LONG_RUNNING_RPC_TIMEOUT_MS));
    #[cfg(unix)]
    {
        use std::os::unix::fs::{FileTypeExt, MetadataExt};
        if let Some(sock) = ep.socket_path.as_ref()
            && Path::new(sock).is_absolute()
            && let Ok(meta) = fs::symlink_metadata(sock)
            && meta.file_type().is_socket()
            && meta.mode() & 0o077 == 0
            && meta.uid() == fs::metadata(path)?.uid()
            && let Ok(stream) = std::os::unix::net::UnixStream::connect(sock)
        {
            stream.set_read_timeout(timeout)?;
            stream.set_write_timeout(timeout)?;
            return Ok(Box::new(stream));
        }
    }
    #[cfg(not(unix))]
    let _ = path;
    let port = parse_loopback_port(&ep.addr).ok_or_else(invalid)?;
    let addr = SocketAddr::from((Ipv4Addr::LOCALHOST, port));
    let stream = TcpStream::connect_timeout(&addr, Duration::from_secs(1))?;
    stream.set_read_timeout(timeout)?;
    stream.set_write_timeout(timeout)?;
    stream.set_nodelay(true)?;
    Ok(Box::new(stream))
}

impl Connection {
    fn request(&mut self, method: &str, params: &Value) -> CoreResult<Value> {
        self.id += 1;
        let mut frame = serde_json::to_vec(&json!({
            "jsonrpc":"2.0", "id":self.id, "method":method, "params":params
        }))?;
        frame.push(b'\n');
        self.stream.get_mut().write_all(&frame)?;
        let mut line = Vec::new();
        (&mut self.stream)
            .take(16 << 20)
            .read_until(b'\n', &mut line)?;
        if line.last() != Some(&b'\n') {
            return Err(invalid());
        }
        let mut response: Value = serde_json::from_slice(&line)?;
        if response["id"] != self.id || response["jsonrpc"] != "2.0" {
            return Err(invalid());
        }
        if let Some(error) = response.get("error") {
            return Err(CoreClientError::Rpc {
                code: error["code"].as_i64().ok_or_else(invalid)?,
                message: "Agent request rejected".into(),
            });
        }
        Ok(response.get_mut("result").ok_or_else(invalid)?.take())
    }
}

pub struct AgentClient {
    path: PathBuf,
    connection: Option<Connection>,
}

impl AgentClient {
    pub fn new(dir: &Path) -> Self {
        Self {
            path: dir.join("agent-endpoint.json"),
            connection: None,
        }
    }

    /// Check the current descriptor on each call so rotation invalidates idle MCP connections.
    pub fn connect(&mut self) -> CoreResult<()> {
        let file = fs::File::open(&self.path)?;
        let meta = file.metadata()?;
        if !meta.is_file() || meta.len() > 65536 {
            return Err(invalid());
        }
        #[cfg(unix)]
        {
            use std::os::unix::fs::MetadataExt;
            if meta.mode() & 0o077 != 0 {
                return Err(invalid());
            }
        }
        let ep: Endpoint = serde_json::from_reader(BufReader::new(file))?;
        let endpoint = ep.service;
        if ep.protocol_version != 1
            || endpoint.pid == 0
            || endpoint.token.len() != 64
            || !endpoint.token.bytes().all(|c| c.is_ascii_hexdigit())
        {
            return Err(invalid());
        }
        if self
            .connection
            .as_ref()
            .is_some_and(|c| c.endpoint == endpoint)
        {
            return Ok(());
        }
        self.connection = None;
        let stream = BufReader::new(open(&endpoint, &self.path)?);
        let auth = json!({"token": &endpoint.token});
        let mut conn = Connection {
            stream,
            id: 0,
            endpoint,
        };
        let reply = conn.request(rpc_method::AUTH, &auth)?;
        if reply["ok"] != true || reply["pid"] != conn.endpoint.pid {
            return Err(invalid());
        }
        self.connection = Some(conn);
        Ok(())
    }

    /// Never replay a mutation after a transport error, even when a new endpoint appears.
    pub fn call(&mut self, method: &str, params: &Value) -> CoreResult<Value> {
        if !method.starts_with("agent/") || method.starts_with("agent/remote/") {
            return Err(invalid());
        }
        self.connect()?;
        let result = self
            .connection
            .as_mut()
            .ok_or(CoreClientError::NotConnected)?
            .request(method, params);
        if !matches!(result, Ok(_) | Err(CoreClientError::Rpc { .. })) {
            self.connection = None;
        }
        result
    }
}
