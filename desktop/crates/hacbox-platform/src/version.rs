use std::cmp::Ordering;
use std::fmt;
use std::str::FromStr;

use serde::{Deserialize, Serialize};
use thiserror::Error;

#[derive(Debug, Error, Clone, PartialEq, Eq)]
pub enum VersionParseError {
    #[error("empty version string")]
    Empty,
    #[error("invalid numeric version segment: {0}")]
    InvalidSegment(String),
}

/// Release version supporting both standard 3-part SemVer (`0.2.9`) and HacBox's
/// 4-part hotfix release versions (`0.2.9.1`), optional `v`/`V` prefix,
/// pre-release identifiers (`-beta.1`), and ignored build metadata (`+abc`).
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct AppVersion {
    pub raw: String,
    pub core: Vec<u64>,
    pub prerelease: Vec<String>,
}

impl AppVersion {
    pub fn parse(raw: &str) -> Result<Self, VersionParseError> {
        let trimmed = raw.trim();
        if trimmed.is_empty() {
            return Err(VersionParseError::Empty);
        }
        let no_prefix = trimmed
            .strip_prefix('v')
            .or_else(|| trimmed.strip_prefix('V'))
            .unwrap_or(trimmed);
        let no_build = no_prefix.split('+').next().unwrap_or("");
        let (core_str, pre_str) = match no_build.find('-') {
            Some(idx) => (&no_build[..idx], &no_build[idx + 1..]),
            None => (no_build, ""),
        };
        if core_str.is_empty() {
            return Err(VersionParseError::Empty);
        }
        let mut core = Vec::new();
        for part in core_str.split('.') {
            if part.is_empty() || !part.bytes().all(|b| b.is_ascii_digit()) {
                return Err(VersionParseError::InvalidSegment(part.to_string()));
            }
            let num = part
                .parse::<u64>()
                .map_err(|_| VersionParseError::InvalidSegment(part.to_string()))?;
            core.push(num);
        }
        let prerelease: Vec<String> = pre_str
            .split('.')
            .filter(|s| !s.is_empty())
            .map(|s| s.to_string())
            .collect();
        Ok(Self {
            raw: trimmed.to_string(),
            core,
            prerelease,
        })
    }

    pub fn is_prerelease(&self) -> bool {
        !self.prerelease.is_empty()
    }
}

impl FromStr for AppVersion {
    type Err = VersionParseError;

    fn from_str(s: &str) -> Result<Self, Self::Err> {
        Self::parse(s)
    }
}

impl fmt::Display for AppVersion {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str(&self.raw)
    }
}

impl Ord for AppVersion {
    fn cmp(&self, other: &Self) -> Ordering {
        let max_len = self.core.len().max(other.core.len());
        for i in 0..max_len {
            let a = self.core.get(i).copied().unwrap_or(0);
            let b = other.core.get(i).copied().unwrap_or(0);
            if a != b {
                return a.cmp(&b);
            }
        }

        match (self.prerelease.is_empty(), other.prerelease.is_empty()) {
            (true, true) => Ordering::Equal,
            (true, false) => Ordering::Greater, // stable > pre-release
            (false, true) => Ordering::Less,
            (false, false) => {
                let m = self.prerelease.len().max(other.prerelease.len());
                for i in 0..m {
                    match (self.prerelease.get(i), other.prerelease.get(i)) {
                        (None, Some(_)) => return Ordering::Less,
                        (Some(_), None) => return Ordering::Greater,
                        (Some(ia), Some(ib)) => {
                            let na = parse_ascii_u64(ia);
                            let nb = parse_ascii_u64(ib);
                            let ord = match (na, nb) {
                                (Some(x), Some(y)) => x.cmp(&y),
                                (Some(_), None) => Ordering::Less,
                                (None, Some(_)) => Ordering::Greater,
                                (None, None) => {
                                    ia.to_ascii_lowercase().cmp(&ib.to_ascii_lowercase())
                                }
                            };
                            if ord != Ordering::Equal {
                                return ord;
                            }
                        }
                        (None, None) => break,
                    }
                }
                Ordering::Equal
            }
        }
    }
}

impl PartialOrd for AppVersion {
    fn partial_cmp(&self, other: &Self) -> Option<Ordering> {
        Some(self.cmp(other))
    }
}

fn parse_ascii_u64(s: &str) -> Option<u64> {
    if !s.is_empty() && s.bytes().all(|b| b.is_ascii_digit()) {
        s.parse::<u64>().ok()
    } else {
        None
    }
}

/// Loose semver comparator matching `desktop/src/main/updater.ts`'s `compareSemver`,
/// tolerating partial/unparseable segments gracefully (`0`).
pub fn compare_semver(a: &str, b: &str) -> Ordering {
    let parse_loose = |raw: &str| -> (Vec<u64>, Vec<String>) {
        let clean = raw
            .trim()
            .strip_prefix('v')
            .or_else(|| raw.trim().strip_prefix('V'))
            .unwrap_or(raw.trim());
        let no_build = clean.split('+').next().unwrap_or("");
        let (core_str, pre_str) = match no_build.find('-') {
            Some(idx) => (&no_build[..idx], &no_build[idx + 1..]),
            None => (no_build, ""),
        };
        let core = core_str
            .split('.')
            .map(|p| {
                let digits: String = p.chars().take_while(|c| c.is_ascii_digit()).collect();
                digits.parse::<u64>().unwrap_or(0)
            })
            .collect();
        let pre = pre_str
            .split('.')
            .filter(|s| !s.is_empty())
            .map(|s| s.to_string())
            .collect();
        (core, pre)
    };
    let (ca, pa) = parse_loose(a);
    let (cb, pb) = parse_loose(b);
    let va = AppVersion {
        raw: a.to_string(),
        core: ca,
        prerelease: pa,
    };
    let vb = AppVersion {
        raw: b.to_string(),
        core: cb,
        prerelease: pb,
    };
    va.cmp(&vb)
}

/// Mirrors `isPrereleaseTag` in `desktop/src/main/updater.ts`.
pub fn is_prerelease_tag(raw: &str) -> bool {
    let trimmed = raw.trim();
    let stripped = trimmed
        .strip_prefix('v')
        .or_else(|| trimmed.strip_prefix('V'))
        .unwrap_or(trimmed);
    let before_build = stripped.split('+').next().unwrap_or("");
    before_build.contains('-')
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn compares_three_and_four_part_versions() {
        assert_eq!(compare_semver("0.2.9.1", "0.2.9"), Ordering::Greater);
        assert_eq!(compare_semver("v0.2.9.0", "0.2.9"), Ordering::Equal);
        assert_eq!(compare_semver("0.2.10", "0.2.9.9"), Ordering::Greater);
        assert_eq!(compare_semver("0.3.0-rc.1", "0.3.0"), Ordering::Less);
        assert_eq!(
            compare_semver("0.3.0-beta.2", "0.3.0-beta.10"),
            Ordering::Less
        );
        assert_eq!(compare_semver("0.3.0-1", "0.3.0-alpha"), Ordering::Less);
        assert_eq!(
            compare_semver("0.3.0+build123", "0.3.0+build456"),
            Ordering::Equal
        );
    }

    #[test]
    fn detects_prerelease_tags() {
        assert!(is_prerelease_tag("v0.3.0-beta.1"));
        assert!(is_prerelease_tag("0.3.0-rc1+20261219"));
        assert!(!is_prerelease_tag("v0.2.9.1"));
        assert!(!is_prerelease_tag("0.2.9+build-42"));
    }

    #[test]
    fn strict_app_version_parsing() {
        let v = AppVersion::parse("v0.2.9.1").unwrap();
        assert_eq!(v.core, vec![0, 2, 9, 1]);
        assert!(!v.is_prerelease());
        assert!(AppVersion::parse("").is_err());
        assert!(AppVersion::parse("0.2.x").is_err());
    }
}
