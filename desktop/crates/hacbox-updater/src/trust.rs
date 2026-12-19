use std::fs::File;
use std::io::{self, Read};
use std::path::Path;

use sha2::{Digest, Sha256};
use url::Url;

use crate::models::{GITHUB_OWNER, GITHUB_REPO};

/// Exact Rust port of `isTrustedReleaseDownloadUrl` from `desktop/src/main/updater.ts`,
/// checking BOTH the raw unnormalized URL path (before WHATWG dot-segment collapsing)
/// and the parsed path so `/../`, `\`, and percent-encoded traversal are strictly rejected.
pub fn is_trusted_release_download_url(
    raw_url: &str,
    allow_loopback_feed_url: Option<&str>,
) -> bool {
    let trimmed = raw_url.trim();
    if let Some((_, after_scheme)) = trimmed.split_once("://") {
        let after_host = after_scheme
            .find('/')
            .map(|i| &after_scheme[i..])
            .unwrap_or("");
        let unnormalized_path = after_host.split(['?', '#']).next().unwrap_or("");
        let lower_unnorm = unnormalized_path.to_ascii_lowercase();
        if unnormalized_path.is_empty()
            || unnormalized_path.contains('\\')
            || unnormalized_path.contains("..")
            || lower_unnorm.contains("%2e")
            || lower_unnorm.contains("%2f")
            || lower_unnorm.contains("%5c")
        {
            return false;
        }
    } else {
        return false;
    }

    let Ok(parsed) = Url::parse(trimmed) else {
        return false;
    };
    let raw_path = parsed.path();
    let lower_path = raw_path.to_ascii_lowercase();
    if raw_path.is_empty()
        || raw_path.contains('\\')
        || raw_path.contains("..")
        || lower_path.contains("%2e")
        || lower_path.contains("%2f")
        || lower_path.contains("%5c")
    {
        return false;
    }

    if parsed.scheme() == "https"
        && parsed
            .host_str()
            .is_some_and(|h| h.eq_ignore_ascii_case("github.com"))
        && parsed.port().is_none()
        && parsed.username().is_empty()
        && parsed.password().is_none()
    {
        let prefix =
            format!("/{GITHUB_OWNER}/{GITHUB_REPO}/releases/download/").to_ascii_lowercase();
        return lower_path.starts_with(&prefix) && raw_path.len() > prefix.len();
    }

    if let Some(origin_raw) = allow_loopback_feed_url
        && let Ok(origin) = Url::parse(origin_raw.trim())
        && origin.scheme() == "http"
        && origin.host_str() == Some("127.0.0.1")
        && origin.port().is_some()
    {
        return parsed.scheme() == "http"
            && parsed.host_str() == Some("127.0.0.1")
            && parsed.port() == origin.port()
            && parsed.username().is_empty()
            && parsed.password().is_none();
    }

    false
}

/// Exact Rust port of `isTrustedReleaseHtmlUrl` from `desktop/src/main/updater.ts`.
pub fn is_trusted_release_html_url(raw_url: &str) -> bool {
    let Ok(parsed) = Url::parse(raw_url.trim()) else {
        return false;
    };
    if parsed.scheme() != "https"
        || !parsed
            .host_str()
            .is_some_and(|h| h.eq_ignore_ascii_case("github.com"))
        || parsed.port().is_some()
        || !parsed.username().is_empty()
        || parsed.password().is_some()
    {
        return false;
    }
    let prefix = format!("/{GITHUB_OWNER}/{GITHUB_REPO}/releases").to_ascii_lowercase();
    let path = parsed.path().to_ascii_lowercase();
    path == prefix || path.starts_with(&format!("{prefix}/"))
}

pub fn normalize_sha256(raw: Option<&str>) -> String {
    let Some(s) = raw else {
        return String::new();
    };
    let trimmed = s.trim();
    let stripped = if trimmed.len() >= 7 && trimmed[..7].eq_ignore_ascii_case("sha256:") {
        &trimmed[7..]
    } else {
        trimmed
    };
    let clean = stripped.to_ascii_lowercase();
    if clean.len() == 64 && clean.bytes().all(|b| b.is_ascii_hexdigit()) {
        clean
    } else {
        String::new()
    }
}

/// Parses a `SHA256SUMS` file and extracts the hex digest matching `target_name` (exact filename).
pub fn parse_sha256_for_asset(text: &str, target_name: &str) -> String {
    if text.is_empty() {
        return String::new();
    }
    for line in text.lines() {
        let trimmed = line.trim();
        if trimmed.len() < 66 {
            continue;
        }
        let hex_part = &trimmed[..64];
        if !hex_part.bytes().all(|b| b.is_ascii_hexdigit()) {
            continue;
        }
        let rest = &trimmed[64..];
        if !rest.starts_with(char::is_whitespace) {
            continue;
        }
        let file_token = rest.trim_start().trim_start_matches('*').trim();
        if file_token.is_empty() {
            continue;
        }
        let basename = file_token.rsplit(['/', '\\']).next().unwrap_or(file_token);
        if target_name.is_empty() || basename.eq_ignore_ascii_case(target_name) {
            return hex_part.to_ascii_lowercase();
        }
    }
    String::new()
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

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn validates_trusted_download_and_html_urls() {
        assert!(is_trusted_release_download_url(
            "https://github.com/hacrubin/HacBox/releases/download/v0.3.0/HacBox-0.3.0-win-x64.zip",
            None
        ));
        assert!(!is_trusted_release_download_url(
            "https://evil.example/hacrubin/HacBox/releases/download/v0.3.0/a.zip",
            None
        ));
        assert!(!is_trusted_release_download_url(
            "https://github.com/hacrubin/HacBox/releases/download/v0.3.0/../other/a.zip",
            None
        ));
        assert!(!is_trusted_release_download_url(
            "https://github.com/hacrubin/HacBox/releases/download/v0.3.0/%2e%2e/a.zip",
            None
        ));
        assert!(is_trusted_release_download_url(
            "http://127.0.0.1:45555/assets/HacBox.zip",
            Some("http://127.0.0.1:45555/updates/latest.json")
        ));
        assert!(!is_trusted_release_download_url(
            "http://127.0.0.1:45556/assets/HacBox.zip",
            Some("http://127.0.0.1:45555/updates/latest.json")
        ));
        assert!(is_trusted_release_html_url(
            "https://github.com/hacrubin/HacBox/releases/tag/v0.3.0"
        ));
        assert!(!is_trusted_release_html_url(
            "https://github.com/other/HacBox/releases/tag/v0.3.0"
        ));
    }

    #[test]
    fn normalizes_and_parses_sha256_entries() {
        let digest = "a".repeat(64);
        assert_eq!(normalize_sha256(Some(&format!("SHA256:{digest}"))), digest);
        assert_eq!(normalize_sha256(Some("not-hex")), "");
        let sums = format!("{digest}  dist/HacBox-0.3.0-linux-x86_64.AppImage\n");
        assert_eq!(
            parse_sha256_for_asset(&sums, "HacBox-0.3.0-linux-x86_64.AppImage"),
            digest
        );
        assert_eq!(parse_sha256_for_asset(&sums, "other.AppImage"), "");
    }
}
