//! Formatting helpers for traffic bytes, throughput speeds, durations, latencies,
//! timestamps, IP masking, country codes, and proxy protocol tags.

use rune::Color;

use crate::theme::HacTokens;

/// Formats a byte count into `B`, `KB`, `MB`, `GB`, or `TB` (1:1 parity with `format.ts`).
pub fn format_bytes(bytes: u64) -> String {
    format_bytes_f64(bytes as f64)
}

/// Formats a floating-point byte count safely (clamping negatives / NaN / infinity to `0 B`).
pub fn format_bytes_f64(bytes: f64) -> String {
    if !bytes.is_finite() || bytes <= 0.0 {
        return "0 B".to_owned();
    }
    if bytes < 1024.0 {
        return format!("{bytes:.0} B");
    }
    const UNITS: [&str; 4] = ["KB", "MB", "GB", "TB"];
    let mut v = bytes / 1024.0;
    let mut i = 0;
    while v >= 1024.0 && i < UNITS.len() - 1 {
        v /= 1024.0;
        i += 1;
    }
    if v >= 100.0 {
        format!("{v:.0} {}", UNITS[i])
    } else if v >= 10.0 {
        format!("{v:.1} {}", UNITS[i])
    } else {
        format!("{v:.2} {}", UNITS[i])
    }
}

/// Formats a throughput speed in bytes/sec (e.g. `12.4 MB/s`).
pub fn format_speed(bytes_per_sec: u64) -> String {
    format!("{}/s", format_bytes(bytes_per_sec))
}

/// Formats a floating-point throughput speed in bytes/sec (useful for chart axis formatters).
pub fn format_speed_f64(bytes_per_sec: f64) -> String {
    format!("{}/s", format_bytes_f64(bytes_per_sec))
}

/// Formats an elapsed duration in milliseconds as `MM:SS` or `HH:MM:SS`.
pub fn format_duration_ms(ms: u64) -> String {
    let total_sec = ms / 1000;
    let h = total_sec / 3600;
    let m = (total_sec % 3600) / 60;
    let s = total_sec % 60;
    if h > 0 {
        format!("{h:02}:{m:02}:{s:02}")
    } else {
        format!("{m:02}:{s:02}")
    }
}

/// Semantic latency bucket for styling latency pills and sorting feedback.
#[derive(Clone, Copy, Debug, PartialEq, Eq, Hash)]
pub enum LatencyLevel {
    /// Untested (`< 0`).
    Unknown,
    /// Timed out or unreachable (`== 0`).
    Timeout,
    /// Fast (`1..350 ms`).
    Good,
    /// Acceptable (`350..800 ms`).
    Moderate,
    /// High latency (`>= 800 ms`).
    Slow,
}

/// Classifies a node latency in milliseconds (`< 0` = untested, `0` = timeout).
/// Uses the unified HacBox thresholds (`< 350ms` green, `< 800ms` amber, `>= 800ms` red)
/// matching Electron `ProxiesPage` / `DashboardPage` and Android.
pub fn latency_level(latency_ms: i64) -> LatencyLevel {
    if latency_ms < 0 {
        LatencyLevel::Unknown
    } else if latency_ms == 0 {
        LatencyLevel::Timeout
    } else if latency_ms < 350 {
        LatencyLevel::Good
    } else if latency_ms < 800 {
        LatencyLevel::Moderate
    } else {
        LatencyLevel::Slow
    }
}

/// Formats a node latency value (`< 0` -> `"--"`, `0` -> `timeout_label`, `> 0` -> `"{ms}ms"`).
pub fn format_latency_ms(latency_ms: i64, timeout_label: &str) -> String {
    if latency_ms < 0 {
        "--".to_owned()
    } else if latency_ms == 0 {
        timeout_label.to_owned()
    } else {
        format!("{latency_ms}ms")
    }
}

/// Returns `(foreground, background)` colors for a latency pill.
pub fn latency_colors(tokens: &HacTokens, latency_ms: i64) -> (Color, Color) {
    match latency_level(latency_ms) {
        LatencyLevel::Unknown => (tokens.text_faint, tokens.block),
        LatencyLevel::Good => (tokens.green, tokens.green_soft),
        LatencyLevel::Moderate => (tokens.amber, tokens.amber_soft),
        LatencyLevel::Slow | LatencyLevel::Timeout => (tokens.red, tokens.red_soft),
    }
}

/// Converts days since Unix epoch (`1970-01-01`) to proleptic Gregorian `(year, month, day)`.
/// Uses Howard Hinnant's civil-from-days algorithm (zero external date crates).
fn civil_from_days(days_since_epoch: i64) -> (i64, u32, u32) {
    let z = days_since_epoch + 719_468;
    let era = z.div_euclid(146_097);
    let doe = z.rem_euclid(146_097) as u64;
    let yoe = (doe - doe / 1460 + doe / 36_524 - doe / 146_096) / 365;
    let y = yoe as i64 + era * 400;
    let doy = doe - (365 * yoe + yoe / 4 - yoe / 100);
    let mp = (5 * doy + 2) / 153;
    let d = doy - (153 * mp + 2) / 5 + 1;
    let m = if mp < 10 { mp + 3 } else { mp - 9 };
    let year = if m <= 2 { y + 1 } else { y };
    (year, m as u32, d as u32)
}

fn utc_calendar_from_unix_secs(total_secs: i64) -> (i64, u32, u32, u32, u32, u32) {
    let days = total_secs.div_euclid(86_400);
    let (y, m, d) = civil_from_days(days);
    let secs_of_day = total_secs.rem_euclid(86_400) as u32;
    (
        y,
        m,
        d,
        secs_of_day / 3600,
        (secs_of_day % 3600) / 60,
        secs_of_day % 60,
    )
}

fn local_calendar_from_unix_ms(unix_ms: i64) -> (i64, u32, u32, u32, u32, u32) {
    let total_secs = unix_ms.div_euclid(1000);
    hacbox_platform::os_local_calendar_from_unix_secs(total_secs)
        .unwrap_or_else(|| utc_calendar_from_unix_secs(total_secs))
}

/// Formats a Unix timestamp in milliseconds as UTC `YYYY-MM-DD HH:MM:SS`.
pub fn format_timestamp_datetime_utc(unix_ms: i64) -> String {
    if unix_ms <= 0 {
        return "--".to_owned();
    }
    let (y, m, d, h, min, s) = utc_calendar_from_unix_secs(unix_ms.div_euclid(1000));
    format!("{y:04}-{m:02}-{d:02} {h:02}:{min:02}:{s:02}")
}

/// Formats a Unix timestamp in milliseconds as system-local `YYYY-MM-DD` (returns `"--"` for `<= 0`).
pub fn format_timestamp_date(unix_ms: i64) -> String {
    if unix_ms <= 0 {
        return "--".to_owned();
    }
    let (y, m, d, _, _, _) = local_calendar_from_unix_ms(unix_ms);
    format!("{y:04}-{m:02}-{d:02}")
}

/// Formats a Unix timestamp in milliseconds as system-local `HH:MM:SS` (returns `"--"` for `<= 0`).
pub fn format_timestamp_hms(unix_ms: i64) -> String {
    if unix_ms <= 0 {
        return "--".to_owned();
    }
    let (_, _, _, h, m, s) = local_calendar_from_unix_ms(unix_ms);
    format!("{h:02}:{m:02}:{s:02}")
}

/// Formats a Unix timestamp in milliseconds as system-local `YYYY-MM-DD HH:MM:SS`.
pub fn format_timestamp_datetime(unix_ms: i64) -> String {
    if unix_ms <= 0 {
        return "--".to_owned();
    }
    let (y, m, d, h, min, s) = local_calendar_from_unix_ms(unix_ms);
    format!("{y:04}-{m:02}-{d:02} {h:02}:{min:02}:{s:02}")
}

/// Formats a Unix timestamp in seconds (e.g. Tailscale `LastSeen`/`KeyExpiry`) as system-local
/// `YYYY-MM-DD HH:MM:SS`. Defensively passes millisecond-scale inputs (`>= 100_000_000_000`) through.
pub fn format_unix_seconds_datetime(unix_secs: i64) -> String {
    if unix_secs <= 0 {
        return "--".to_owned();
    }
    let unix_ms = if unix_secs < 100_000_000_000 {
        unix_secs.saturating_mul(1000)
    } else {
        unix_secs
    };
    format_timestamp_datetime(unix_ms)
}

/// Masks middle octets/segments of an IPv4 or IPv6 address for privacy display.
pub fn mask_ip(ip: &str) -> String {
    let trimmed = ip.trim();
    if trimmed.is_empty() {
        return "--".to_owned();
    }
    if trimmed.contains(':') {
        let parts: Vec<&str> = trimmed.split(':').collect();
        if parts.len() <= 2 {
            return trimmed.to_owned();
        }
        return format!("{}:••••:{}", parts[0], parts[parts.len() - 1]);
    }
    let parts: Vec<&str> = trimmed.split('.').collect();
    if parts.len() != 4 {
        return trimmed.to_owned();
    }
    format!("{}.{}.•••.{}", parts[0], parts[1], parts[3])
}

/// Normalizes an ISO 3166-1 alpha-2 country code (e.g. `"us"` -> `Some(['U', 'S'])`, `"UK"` -> `['G', 'B']`).
pub fn normalize_country_code(code: &str) -> Option<[char; 2]> {
    let trimmed = code.trim();
    let mut chars = trimmed.chars();
    let a = chars.next()?;
    let b = chars.next()?;
    if chars.next().is_some() || !a.is_ascii_alphabetic() || !b.is_ascii_alphabetic() {
        return None;
    }
    let pair = [a.to_ascii_uppercase(), b.to_ascii_uppercase()];
    if pair == ['U', 'K'] {
        Some(['G', 'B'])
    } else {
        Some(pair)
    }
}

/// Formats a normalized 2-letter uppercase country code (`"US"`, `"HK"`) or `"--"` if invalid.
pub fn format_country_code(code: &str) -> String {
    match normalize_country_code(code) {
        Some([a, b]) => {
            let mut s = String::with_capacity(2);
            s.push(a);
            s.push(b);
            s
        }
        None => "--".to_owned(),
    }
}

/// Converts a 2-letter ISO country code into its Unicode regional indicator flag emoji,
/// returning neutral `"TW"` for Taiwan and `"🌐"` for invalid codes.
pub fn country_code_to_flag_emoji(code: &str) -> String {
    let Some([a, b]) = normalize_country_code(code) else {
        return "🌐".to_owned();
    };
    if [a, b] == ['T', 'W'] {
        return "TW".to_owned();
    }
    let base = 0x1F1E6_u32;
    let ca = char::from_u32(base + (a as u32 - 'A' as u32)).unwrap_or('?');
    let cb = char::from_u32(base + (b as u32 - 'A' as u32)).unwrap_or('?');
    let mut out = String::with_capacity(8);
    out.push(ca);
    out.push(cb);
    out
}

/// Maps a sing-box / HacBox protocol identifier into its compact badge label (case-insensitive).
pub fn protocol_short_tag(protocol: &str) -> String {
    let upper = protocol.trim().to_ascii_uppercase();
    let tag = match upper.as_str() {
        "VLESS" => "VLESS",
        "VMESS" => "VMess",
        "SHADOWSOCKS" | "SS" => "SS",
        "TROJAN" => "Trojan",
        "HYSTERIA2" | "HY2" => "HY2",
        "HYSTERIA" | "HY1" => "HY1",
        "TUIC" => "TUIC",
        "ANYTLS" => "AnyTLS",
        "SHADOWTLS" => "STLS",
        "SSH" => "SSH",
        "SNELL" => "Snell",
        "WIREGUARD" | "WG" => "WG",
        "NAIVE" => "Naive",
        "SHADOWSOCKSR" | "SSR" => "SSR",
        "JUICITY" => "Juicity",
        "MIERU" => "Mieru",
        "TRUSTTUNNEL" => "TT",
        "MASQUE" => "MASQUE",
        "OPENCONNECT" => "OC",
        "OPENVPN" => "OVPN",
        "SOCKS5" | "SOCKS" => "SOCKS",
        "HTTP" | "HTTPS" => "HTTP",
        "CHAIN" => "CHAIN",
        "CUSTOM" => "JSON",
        "" => "--",
        _ => return protocol.trim().to_owned(),
    };
    tag.to_owned()
}
