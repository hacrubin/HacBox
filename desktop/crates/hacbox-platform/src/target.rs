use serde::{Deserialize, Serialize};

/// Supported and reserved desktop operating systems.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, Serialize, Deserialize)]
#[serde(rename_all = "lowercase")]
pub enum PlatformKind {
    Windows,
    Linux,
    /// Reserved extension seam for future macOS support.
    MacOS,
}

impl PlatformKind {
    pub const fn current() -> Self {
        #[cfg(target_os = "windows")]
        {
            Self::Windows
        }
        #[cfg(target_os = "linux")]
        {
            Self::Linux
        }
        #[cfg(target_os = "macos")]
        {
            Self::MacOS
        }
        #[cfg(not(any(target_os = "windows", target_os = "linux", target_os = "macos")))]
        {
            Self::Linux
        }
    }

    /// Node/Electron-compatible platform identifier used in IPC/meta compatibility.
    pub const fn node_platform_str(self) -> &'static str {
        match self {
            Self::Windows => "win32",
            Self::Linux => "linux",
            Self::MacOS => "darwin",
        }
    }

    pub const fn core_binary_name(self) -> &'static str {
        match self {
            Self::Windows => "hacbox-core.exe",
            Self::Linux | Self::MacOS => "hacbox-core",
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, Serialize, Deserialize)]
#[serde(rename_all = "lowercase")]
pub enum CpuArch {
    X64,
    Arm64,
}

impl CpuArch {
    pub const fn current() -> Self {
        #[cfg(target_arch = "aarch64")]
        {
            Self::Arm64
        }
        #[cfg(not(target_arch = "aarch64"))]
        {
            Self::X64
        }
    }

    pub const fn as_str(self) -> &'static str {
        match self {
            Self::X64 => "x64",
            Self::Arm64 => "arm64",
        }
    }
}

/// Canonical desktop distribution target used by the static update feed and asset classifier.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, Serialize, Deserialize)]
pub enum DesktopTarget {
    Win32X64,
    LinuxX64,
    /// Reserved for future Linux ARM64 packaging.
    LinuxArm64,
    /// Reserved extension seam for future macOS Apple Silicon support.
    MacOsArm64,
    /// Reserved extension seam for future macOS Intel support.
    MacOsX64,
}

impl DesktopTarget {
    pub const fn current() -> Self {
        match (PlatformKind::current(), CpuArch::current()) {
            (PlatformKind::Windows, _) => Self::Win32X64,
            (PlatformKind::Linux, CpuArch::Arm64) => Self::LinuxArm64,
            (PlatformKind::Linux, CpuArch::X64) => Self::LinuxX64,
            (PlatformKind::MacOS, CpuArch::Arm64) => Self::MacOsArm64,
            (PlatformKind::MacOS, CpuArch::X64) => Self::MacOsX64,
        }
    }

    pub const fn feed_key(self) -> &'static str {
        match self {
            Self::Win32X64 => "win32-x64",
            Self::LinuxX64 => "linux-x64",
            Self::LinuxArm64 => "linux-arm64",
            Self::MacOsArm64 => "darwin-arm64",
            Self::MacOsX64 => "darwin-x64",
        }
    }

    pub const fn asset_prefix(self) -> &'static str {
        match self {
            Self::Win32X64 => "win32-x64-",
            Self::LinuxX64 => "linux-x64-",
            Self::LinuxArm64 => "linux-arm64-",
            Self::MacOsArm64 => "darwin-arm64-",
            Self::MacOsX64 => "darwin-x64-",
        }
    }

    pub const fn platform(self) -> PlatformKind {
        match self {
            Self::Win32X64 => PlatformKind::Windows,
            Self::LinuxX64 | Self::LinuxArm64 => PlatformKind::Linux,
            Self::MacOsArm64 | Self::MacOsX64 => PlatformKind::MacOS,
        }
    }

    pub const fn arch(self) -> CpuArch {
        match self {
            Self::Win32X64 | Self::LinuxX64 | Self::MacOsX64 => CpuArch::X64,
            Self::LinuxArm64 | Self::MacOsArm64 => CpuArch::Arm64,
        }
    }
}

/// Classifies a release asset filename into its canonical HacBox update manifest key.
///
/// Explicitly rejects signature, checksum, and delta sidecar files (`.sha256`, `.sig`,
/// `.asc`, `.zsync`, `.blockmap`, `.txt`, `.json`).
pub fn classify_desktop_asset_key(name: &str) -> Option<&'static str> {
    let lower = name.trim().to_ascii_lowercase();
    if lower.is_empty() {
        return None;
    }
    // Reject sidecar checksum/signature/metadata suffixes before inspecting package suffixes.
    for blocked in [
        ".sha256",
        ".sha256sum",
        ".sha512",
        ".sig",
        ".asc",
        ".minisig",
        ".zsync",
        ".blockmap",
        ".txt",
        ".json",
    ] {
        if lower.ends_with(blocked) {
            return None;
        }
    }

    // Windows x64
    if lower.ends_with("-win-x64.msi") || (lower.ends_with(".msi") && !lower.contains("arm64")) {
        return Some("win32-x64-msi");
    }
    if lower.ends_with("-win-x64.zip") || lower.ends_with("-win32-x64.zip") {
        return Some("win32-x64-zip");
    }

    // Linux x64 / arm64
    let is_arm64 = lower.contains("arm64") || lower.contains("aarch64");
    let is_x64 = lower.contains("x64") || lower.contains("x86_64") || lower.contains("amd64");
    if lower.ends_with(".appimage") {
        if is_arm64 {
            return Some("linux-arm64-appimage");
        }
        if is_x64 || !is_arm64 {
            return Some("linux-x64-appimage");
        }
    }
    if lower.ends_with(".deb") {
        if is_arm64 {
            return Some("linux-arm64-deb");
        }
        return Some("linux-x64-deb");
    }
    if lower.ends_with("-linux-x64.tar.gz")
        || lower.ends_with("-linux-amd64.tar.gz")
        || lower.ends_with("-linux-x86_64.tar.gz")
    {
        return Some("linux-x64-tar.gz");
    }
    if lower.ends_with("-linux-arm64.tar.gz") || lower.ends_with("-linux-aarch64.tar.gz") {
        return Some("linux-arm64-tar.gz");
    }

    // Reserved macOS extension seam
    if lower.ends_with("-macos-arm64.dmg") || lower.ends_with("-darwin-arm64.dmg") {
        return Some("darwin-arm64-dmg");
    }
    if lower.ends_with("-macos-arm64.zip") || lower.ends_with("-darwin-arm64.zip") {
        return Some("darwin-arm64-zip");
    }
    if lower.ends_with("-macos-x64.dmg") || lower.ends_with("-darwin-x64.dmg") {
        return Some("darwin-x64-dmg");
    }
    if lower.ends_with("-macos-x64.zip") || lower.ends_with("-darwin-x64.zip") {
        return Some("darwin-x64-zip");
    }

    None
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn classifies_windows_linux_and_reserved_macos_assets() {
        assert_eq!(
            classify_desktop_asset_key("HacBox-0.3.0-win-x64.zip"),
            Some("win32-x64-zip")
        );
        assert_eq!(
            classify_desktop_asset_key("HacBox-0.3.0-win-x64.msi"),
            Some("win32-x64-msi")
        );
        assert_eq!(
            classify_desktop_asset_key("HacBox-0.3.0-linux-x86_64.AppImage"),
            Some("linux-x64-appimage")
        );
        assert_eq!(
            classify_desktop_asset_key("hacbox_0.3.0_amd64.deb"),
            Some("linux-x64-deb")
        );
        assert_eq!(
            classify_desktop_asset_key("HacBox-0.3.0-linux-x64.tar.gz"),
            Some("linux-x64-tar.gz")
        );
        assert_eq!(
            classify_desktop_asset_key("HacBox-0.3.0-macos-arm64.zip"),
            Some("darwin-arm64-zip")
        );
        assert_eq!(
            classify_desktop_asset_key("HacBox-0.3.0-darwin-x64.dmg"),
            Some("darwin-x64-dmg")
        );
    }

    #[test]
    fn rejects_checksum_and_signature_sidecars() {
        assert_eq!(
            classify_desktop_asset_key("HacBox-0.3.0-linux-x86_64.AppImage.sha256"),
            None
        );
        assert_eq!(
            classify_desktop_asset_key("HacBox-0.3.0-linux-x86_64.AppImage.sig"),
            None
        );
        assert_eq!(
            classify_desktop_asset_key("HacBox-0.3.0-linux-x86_64.AppImage.zsync"),
            None
        );
        assert_eq!(
            classify_desktop_asset_key("hacbox_0.3.0_amd64.deb.asc"),
            None
        );
        assert_eq!(
            classify_desktop_asset_key("HacBox-0.3.0-win-x64.zip.sha256"),
            None
        );
        assert_eq!(classify_desktop_asset_key("SHA256SUMS-desktop.txt"), None);
        assert_eq!(
            classify_desktop_asset_key("desktop-release-meta.json"),
            None
        );
    }
}
