use std::fs::File;
use std::io::{self, Read};
use std::path::{Path, PathBuf};
use std::time::UNIX_EPOCH;

use hacbox_platform::{PlatformKind, linux::LINUX_INSTALLED_CORE_BIN};
use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};

/// Mirrors `core-daemon/internal/rpc/endpoint.go`'s `ServiceEndpointFile`.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ServiceEndpointFile {
    #[serde(default)]
    pub addr: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub socket_path: Option<String>,
    #[serde(default)]
    pub token: String,
    #[serde(default)]
    pub pid: u32,
    #[serde(default)]
    pub started_at: i64,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub binary_path: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub binary_sha256: Option<String>,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum FreshnessReason {
    Ok,
    MissingHash,
    HashMismatch,
    PathMismatch,
    MtimeStale,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct ServiceEndpointFreshnessResult {
    pub fresh: bool,
    pub reason: FreshnessReason,
}

#[derive(Debug, Clone)]
pub struct ServiceEndpointFreshnessInput<'a> {
    pub endpoint: &'a ServiceEndpointFile,
    pub expected_binary_path: &'a str,
    pub expected_binary_sha256: Option<&'a str>,
    pub expected_binary_mtime_ms: Option<i64>,
    pub platform: PlatformKind,
}

fn normalize_path_for_platform(raw: &str, platform: PlatformKind) -> String {
    let trimmed = raw.trim();
    if trimmed.is_empty() {
        return String::new();
    }
    let normalized = match platform {
        PlatformKind::Windows => trimmed.replace('/', "\\").to_ascii_lowercase(),
        PlatformKind::Linux | PlatformKind::MacOS => trimmed.replace('\\', "/"),
    };
    normalized.trim_end_matches(['\\', '/']).to_string()
}

/// Validates whether a `service-endpoint.json` / `background-endpoint.json` belongs to the
/// currently installed `hacbox-core` binary.
///
/// On Linux, `hacbox-core.service` runs from the staged system path
/// `/usr/local/libexec/hacbox/hacbox-core` (for AppImage/FUSE safety), so a matching
/// `binarySha256` from that staged path is explicitly trusted even when `expected_binary_path`
/// points inside the desktop bundle or AppImage mount.
pub fn is_service_endpoint_fresh(
    input: &ServiceEndpointFreshnessInput<'_>,
) -> ServiceEndpointFreshnessResult {
    let ep_path = input
        .endpoint
        .binary_path
        .as_deref()
        .map(str::trim)
        .unwrap_or("");
    let expected_sha = input
        .expected_binary_sha256
        .map(str::trim)
        .unwrap_or("")
        .to_ascii_lowercase();
    let ep_sha = input
        .endpoint
        .binary_sha256
        .as_deref()
        .map(str::trim)
        .unwrap_or("")
        .to_ascii_lowercase();

    let linux_staged_service = input.platform == PlatformKind::Linux
        && normalize_path_for_platform(ep_path, PlatformKind::Linux)
            == normalize_path_for_platform(LINUX_INSTALLED_CORE_BIN, PlatformKind::Linux);

    if !ep_path.is_empty() && !input.expected_binary_path.trim().is_empty() {
        let same_path = normalize_path_for_platform(ep_path, input.platform)
            == normalize_path_for_platform(input.expected_binary_path, input.platform);
        if !same_path
            && !(linux_staged_service && !expected_sha.is_empty() && ep_sha == expected_sha)
        {
            return ServiceEndpointFreshnessResult {
                fresh: false,
                reason: FreshnessReason::PathMismatch,
            };
        }
    }

    if !expected_sha.is_empty() {
        if ep_sha.is_empty() {
            return ServiceEndpointFreshnessResult {
                fresh: false,
                reason: FreshnessReason::MissingHash,
            };
        }
        if ep_sha != expected_sha {
            return ServiceEndpointFreshnessResult {
                fresh: false,
                reason: FreshnessReason::HashMismatch,
            };
        }
        return ServiceEndpointFreshnessResult {
            fresh: true,
            reason: FreshnessReason::Ok,
        };
    }

    if let Some(mtime_ms) = input.expected_binary_mtime_ms
        && input.endpoint.started_at > 0
        && input.endpoint.started_at + 2000 < mtime_ms
    {
        return ServiceEndpointFreshnessResult {
            fresh: false,
            reason: FreshnessReason::MtimeStale,
        };
    }

    ServiceEndpointFreshnessResult {
        fresh: true,
        reason: FreshnessReason::Ok,
    }
}

pub fn sha256_file(path: &Path) -> io::Result<String> {
    let mut file = File::open(path)?;
    let mut hasher = Sha256::new();
    let mut buf = [0u8; 64 * 1024];
    loop {
        let n = file.read(&mut buf)?;
        if n == 0 {
            break;
        }
        hasher.update(&buf[..n]);
    }
    Ok(hex::encode(hasher.finalize()))
}

#[derive(Debug, Clone)]
pub struct CachedBinaryHash {
    pub path: PathBuf,
    pub size: u64,
    pub mtime_ms: i64,
    pub sha256: String,
}

pub fn binary_info_cached(
    path: &Path,
    cache: &mut Option<CachedBinaryHash>,
) -> (Option<String>, Option<i64>) {
    let meta = match std::fs::metadata(path) {
        Ok(m) if m.is_file() => m,
        _ => return (None, None),
    };
    let size = meta.len();
    let mtime_ms = meta
        .modified()
        .ok()
        .and_then(|t| t.duration_since(UNIX_EPOCH).ok())
        .map(|d| d.as_millis() as i64)
        .unwrap_or(0);
    if let Some(c) = cache.as_ref()
        && c.path == path
        && c.size == size
        && c.mtime_ms == mtime_ms
    {
        return (Some(c.sha256.clone()), Some(mtime_ms));
    }
    match sha256_file(path) {
        Ok(sha) => {
            *cache = Some(CachedBinaryHash {
                path: path.to_path_buf(),
                size,
                mtime_ms,
                sha256: sha.clone(),
            });
            (Some(sha), Some(mtime_ms))
        }
        Err(_) => (None, Some(mtime_ms)),
    }
}

/// Parses a strictly validated loopback `127.0.0.1:<port>` address.
pub fn parse_loopback_port(addr: &str) -> Option<u16> {
    let rest = addr.trim().strip_prefix("127.0.0.1:")?;
    if rest.is_empty() || !rest.bytes().all(|b| b.is_ascii_digit()) {
        return None;
    }
    let port: u16 = rest.parse().ok()?;
    if port == 0 { None } else { Some(port) }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn sample_ep(bin: &str, sha: Option<&str>) -> ServiceEndpointFile {
        ServiceEndpointFile {
            addr: "127.0.0.1:43210".into(),
            socket_path: None,
            token: "abc".into(),
            pid: 1234,
            started_at: 10_000,
            binary_path: Some(bin.into()),
            binary_sha256: sha.map(str::to_string),
        }
    }

    #[test]
    fn checks_windows_case_insensitive_path_and_sha() {
        let ep = sample_ep(
            r"C:\Program Files\HacBox\resources\bin\hacbox-core.exe",
            Some("deadbeef"),
        );
        let res = is_service_endpoint_fresh(&ServiceEndpointFreshnessInput {
            endpoint: &ep,
            expected_binary_path: r"c:\program files\hacbox\resources\bin\hacbox-core.exe",
            expected_binary_sha256: Some("DEADBEEF"),
            expected_binary_mtime_ms: Some(9_000),
            platform: PlatformKind::Windows,
        });
        assert_eq!(res.reason, FreshnessReason::Ok);
        assert!(res.fresh);
    }

    #[test]
    fn rejects_missing_or_mismatched_sha_and_stale_mtime() {
        let ep = sample_ep(r"C:\Program Files\HacBox\hacbox-core.exe", None);
        let r1 = is_service_endpoint_fresh(&ServiceEndpointFreshnessInput {
            endpoint: &ep,
            expected_binary_path: r"C:\Program Files\HacBox\hacbox-core.exe",
            expected_binary_sha256: Some("aaaa"),
            expected_binary_mtime_ms: None,
            platform: PlatformKind::Windows,
        });
        assert_eq!(r1.reason, FreshnessReason::MissingHash);

        let ep2 = sample_ep(r"C:\Program Files\HacBox\hacbox-core.exe", Some("bbbb"));
        let r2 = is_service_endpoint_fresh(&ServiceEndpointFreshnessInput {
            endpoint: &ep2,
            expected_binary_path: r"C:\Program Files\HacBox\hacbox-core.exe",
            expected_binary_sha256: Some("aaaa"),
            expected_binary_mtime_ms: None,
            platform: PlatformKind::Windows,
        });
        assert_eq!(r2.reason, FreshnessReason::HashMismatch);

        let ep3 = sample_ep(r"C:\Program Files\HacBox\hacbox-core.exe", None);
        let r3 = is_service_endpoint_fresh(&ServiceEndpointFreshnessInput {
            endpoint: &ep3,
            expected_binary_path: r"C:\Program Files\HacBox\hacbox-core.exe",
            expected_binary_sha256: None,
            expected_binary_mtime_ms: Some(15_000),
            platform: PlatformKind::Windows,
        });
        assert_eq!(r3.reason, FreshnessReason::MtimeStale);
    }

    #[test]
    fn linux_trusts_staged_libexec_service_when_sha_matches() {
        let mut ep = sample_ep(LINUX_INSTALLED_CORE_BIN, Some("cafebabe"));
        ep.socket_path = Some("/run/hacbox/core.sock".into());
        let ok = is_service_endpoint_fresh(&ServiceEndpointFreshnessInput {
            endpoint: &ep,
            expected_binary_path: "/tmp/.mount_HacBox/resources/bin/hacbox-core",
            expected_binary_sha256: Some("cafebabe"),
            expected_binary_mtime_ms: None,
            platform: PlatformKind::Linux,
        });
        assert!(ok.fresh);
        assert_eq!(ok.reason, FreshnessReason::Ok);

        // If SHA differs, staged Linux service MUST still be rejected!
        let stale = is_service_endpoint_fresh(&ServiceEndpointFreshnessInput {
            endpoint: &ep,
            expected_binary_path: "/tmp/.mount_HacBox/resources/bin/hacbox-core",
            expected_binary_sha256: Some("different"),
            expected_binary_mtime_ms: None,
            platform: PlatformKind::Linux,
        });
        assert!(!stale.fresh);
    }
}
