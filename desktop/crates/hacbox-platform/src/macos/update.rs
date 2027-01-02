use crate::{AppVersion, PlatformError, PlatformResult, UpdateApplyOutcome, UpdateApplyRequest};
use serde::Deserialize;
use std::io::{BufRead, BufReader, Read, Write};
use std::path::Path;
use std::process::{Command, Stdio};
use std::sync::mpsc;
use std::time::Duration;

unsafe extern "C" {
    fn hacbox_can_update() -> std::ffi::c_int;
}

pub(super) fn supported(package: &Path) -> bool {
    package.extension().is_some_and(|e| e.eq_ignore_ascii_case("zip"))
        && super::bundled_component("MacOS/hacbox-update").is_some_and(|p| p.is_file())
        // SAFETY: this checks the code signature of our bundle without taking any pointers.
        && unsafe { hacbox_can_update() == 1 }
}

#[derive(Deserialize)]
struct Handshake {
    status: String,
    message: String,
}

fn normalize_version(version: &str, current: &str) -> PlatformResult<String> {
    let parse = |s| AppVersion::parse(s).map_err(|e| PlatformError::InvalidInput(e.to_string()));
    let target = parse(version)?;
    if !(3..=4).contains(&target.core.len()) || target <= parse(current)? {
        return Err(PlatformError::InvalidInput(
            "Expected a newer HacBox version".into(),
        ));
    }
    Ok(version.trim().trim_start_matches(['v', 'V']).to_owned())
}

pub(super) fn apply(req: &UpdateApplyRequest) -> PlatformResult<UpdateApplyOutcome> {
    let exe = std::env::current_exe()?;
    if exe != req.executable_path
        || req.current_pid != std::process::id()
        || !exe.ends_with("Contents/MacOS/HacBox")
        || req.sha256.len() != 64
        || !req.sha256.bytes().all(|b| b.is_ascii_hexdigit())
    {
        return Err(PlatformError::InvalidInput(
            "Invalid macOS update handoff".into(),
        ));
    }
    let mut plan = req.clone();
    plan.target_version = normalize_version(&req.target_version, &req.current_version)?;
    let mut data =
        serde_json::to_vec(&plan).map_err(|e| PlatformError::InvalidInput(e.to_string()))?;
    data.push(b'\n');
    if data.len() > 64 * 1024 {
        return Err(PlatformError::InvalidInput(
            "Update request too long".into(),
        ));
    }
    let mut child = Command::new(exe.with_file_name("hacbox-update"))
        .arg("--apply")
        .current_dir("/")
        .stdin(Stdio::piped())
        .stdout(Stdio::piped())
        .stderr(Stdio::null())
        .spawn()?;
    let result = (|| -> PlatformResult<UpdateApplyOutcome> {
        let mut input = child.stdin.take().expect("piped stdin");
        input.write_all(&data)?;
        let output = child.stdout.take().expect("piped stdout");
        let (tx, rx) = mpsc::sync_channel(1);
        std::thread::spawn(move || {
            let mut line = String::new();
            let result = BufReader::new(output.take(16 * 1024))
                .read_line(&mut line)
                .map(|_| line);
            let _ = tx.send(result);
        });
        let line = rx
            .recv_timeout(Duration::from_secs(120))
            .map_err(|_| PlatformError::Other("Timed out verifying the macOS update".into()))??;
        let reply: Handshake = serde_json::from_str(&line)
            .map_err(|_| PlatformError::Other("No valid response from hacbox-update".into()))?;
        match reply.status.as_str() {
            "ready" => {
                // Without this explicit acknowledgement the helper always aborts.
                input.write_all(b"apply\n")?;
                Ok(UpdateApplyOutcome::RestartRequired)
            }
            "manual" => Ok(UpdateApplyOutcome::ManualInstallRequired {
                package_path: req.package_path.clone(),
                reason: reply.message,
            }),
            _ => Err(PlatformError::Other(reply.message)),
        }
    })();
    if !matches!(result, Ok(UpdateApplyOutcome::RestartRequired)) {
        // Closing stdin cancels a pending handoff. Let the child remove its own staging directory.
        std::thread::spawn(move || {
            let _ = child.wait();
        });
    }
    result
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn accepts_hotfix_and_prerelease_but_rejects_replay() {
        assert_eq!(normalize_version("v0.3.2.1", "0.3.2").unwrap(), "0.3.2.1");
        assert_eq!(
            normalize_version("0.3.3-beta.1", "0.3.2.1").unwrap(),
            "0.3.3-beta.1"
        );
        for invalid in ["0.3.1", "0.3.2", "0.3.2-beta.1", "not-a-version", "4.1"] {
            assert!(normalize_version(invalid, "0.3.2").is_err());
        }
    }
}
