use std::path::{Path, PathBuf};

use hacbox_core_client::{PrivilegeStatus, ServiceEndpointFile};
use serde::{Deserialize, Serialize};

pub const LINUX_SERVICE_NAME: &str = "hacbox-core.service";
pub const LINUX_UNIT_PATH: &str = "/etc/systemd/system/hacbox-core.service";
pub const LINUX_INSTALLED_DIR: &str = "/usr/local/libexec/hacbox";
pub const LINUX_INSTALLED_BIN_PATH: &str = "/usr/local/libexec/hacbox/hacbox-core";
pub const LINUX_SERVICE_SOCKET_PATH: &str = "/run/hacbox/core.sock";

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub enum LinuxEndpointTransport {
    UnixSocket(PathBuf),
    LoopbackTcp(String),
}

/// Selects the preferred IPC transport for a Linux `ServiceEndpointFile`:
/// prefers the `SO_PEERCRED`-verified `AF_UNIX` socket (`socketPath`) when present,
/// falling back to loopback TCP (`addr`) for backward compatibility.
pub fn select_linux_endpoint_transport(ep: &ServiceEndpointFile) -> Option<LinuxEndpointTransport> {
    if let Some(sock) = ep
        .socket_path
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty())
    {
        return Some(LinuxEndpointTransport::UnixSocket(PathBuf::from(sock)));
    }
    let addr = ep.addr.trim();
    if !addr.is_empty() {
        return Some(LinuxEndpointTransport::LoopbackTcp(addr.to_string()));
    }
    None
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct LinuxPrivilegeEnvironment {
    pub has_systemd: bool,
    pub has_pkexec: bool,
    pub unit_installed: bool,
    pub staged_core_present: bool,
    pub service_socket_present: bool,
}

impl LinuxPrivilegeEnvironment {
    pub fn probe() -> Self {
        Self {
            has_systemd: Path::new("/run/systemd/system").is_dir() && command_in_path("systemctl"),
            has_pkexec: command_in_path("pkexec"),
            unit_installed: Path::new(LINUX_UNIT_PATH).is_file(),
            staged_core_present: Path::new(LINUX_INSTALLED_BIN_PATH).is_file(),
            service_socket_present: Path::new(LINUX_SERVICE_SOCKET_PATH).exists(),
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub enum LinuxPrivilegeHint {
    ReadyRootOrCapabilities,
    ReadySystemdService,
    CanInstallViaPkexec,
    MissingPkexec { manual_command: String },
    MissingSystemd { manual_command: String },
}

/// Evaluates `PrivilegeStatus` + host tooling to drive Linux Settings -> Privilege UI copy.
pub fn evaluate_linux_privilege_hint(
    status: &PrivilegeStatus,
    env: &LinuxPrivilegeEnvironment,
) -> LinuxPrivilegeHint {
    if status.service_running {
        return LinuxPrivilegeHint::ReadySystemdService;
    }
    if status.tun_ready || status.is_elevated {
        return LinuxPrivilegeHint::ReadyRootOrCapabilities;
    }
    let bin = if status.core_executable_path.trim().is_empty() {
        LINUX_INSTALLED_BIN_PATH
    } else {
        status.core_executable_path.trim()
    };
    if !env.has_systemd {
        return LinuxPrivilegeHint::MissingSystemd {
            manual_command: format!("sudo setcap cap_net_admin,cap_net_bind_service=+ep \"{bin}\""),
        };
    }
    if !env.has_pkexec {
        return LinuxPrivilegeHint::MissingPkexec {
            manual_command: format!("sudo \"{bin}\" --install-service"),
        };
    }
    LinuxPrivilegeHint::CanInstallViaPkexec
}

fn command_in_path(name: &str) -> bool {
    let Some(path_var) = std::env::var_os("PATH") else {
        return false;
    };
    for dir in std::env::split_paths(&path_var) {
        if dir.join(name).is_file() {
            return true;
        }
    }
    false
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn prefers_unix_socket_over_tcp_when_present() {
        let ep = ServiceEndpointFile {
            addr: "127.0.0.1:42000".into(),
            socket_path: Some(LINUX_SERVICE_SOCKET_PATH.into()),
            token: "tok".into(),
            pid: 42,
            started_at: 1,
            binary_path: Some(LINUX_INSTALLED_BIN_PATH.into()),
            binary_sha256: Some("abc".into()),
        };
        assert_eq!(
            select_linux_endpoint_transport(&ep),
            Some(LinuxEndpointTransport::UnixSocket(PathBuf::from(
                LINUX_SERVICE_SOCKET_PATH
            )))
        );
    }

    #[test]
    fn evaluates_pkexec_and_non_systemd_hints() {
        let unpriv = PrivilegeStatus {
            platform: "linux".into(),
            core_executable_path: "/opt/hacbox/hacbox-core".into(),
            ..Default::default()
        };
        let with_both = LinuxPrivilegeEnvironment {
            has_systemd: true,
            has_pkexec: true,
            unit_installed: false,
            staged_core_present: false,
            service_socket_present: false,
        };
        assert_eq!(
            evaluate_linux_privilege_hint(&unpriv, &with_both),
            LinuxPrivilegeHint::CanInstallViaPkexec
        );

        let no_systemd = LinuxPrivilegeEnvironment {
            has_systemd: false,
            ..with_both
        };
        assert!(matches!(
            evaluate_linux_privilege_hint(&unpriv, &no_systemd),
            LinuxPrivilegeHint::MissingSystemd { .. }
        ));
    }
}
