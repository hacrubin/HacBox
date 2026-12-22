use std::fs::{self, OpenOptions};
use std::io::{self, Write};
use std::path::{Path, PathBuf};

use serde_json::{Value, json};

use crate::{Error, Result};

const SKILL: &str = include_str!("../SKILL.md");

fn directory(target: &str) -> Result<PathBuf> {
    let home = std::env::home_dir().ok_or(Error::Install)?;
    let root = match target {
        "claude" => home.join(".claude"),
        "codex" => std::env::var_os("CODEX_HOME")
            .filter(|p| !p.is_empty())
            .map(PathBuf::from)
            .unwrap_or_else(|| home.join(".codex")),
        "cursor" => home.join(".cursor"),
        "opencode" => std::env::var_os("XDG_CONFIG_HOME")
            .filter(|p| !p.is_empty())
            .map(PathBuf::from)
            .unwrap_or_else(|| home.join(".config"))
            .join("opencode"),
        "generic" => home.join(".agents"),
        _ => return Err(Error::Args),
    };
    if !root.is_absolute() {
        return Err(Error::Install);
    }
    Ok(root.join("skills").join("hacbox"))
}

fn install(dir: &Path, dest: &Path) -> io::Result<()> {
    if fs::read(dest).is_ok_and(|bytes| bytes == SKILL.as_bytes()) {
        return Ok(());
    }
    fs::create_dir_all(dir)?;
    let tmp = dir.join(format!(".SKILL-{}.tmp", std::process::id()));
    let mut file = OpenOptions::new().write(true).create_new(true).open(&tmp)?;
    let result = (|| {
        file.write_all(SKILL.as_bytes())?;
        file.sync_all()?;
        drop(file);
        // A same-directory hard link publishes a complete file only if the name is unused.
        fs::hard_link(&tmp, dest)
    })();
    let cleanup = fs::remove_file(tmp);
    result.and(cleanup)
}

pub fn run(args: &[String], dry_run: bool) -> Result<Value> {
    match args {
        [verb] if verb == "print" => Ok(json!(SKILL)),
        [verb, target] if verb == "install" => {
            let dir = directory(target)?;
            let path = dir.join("SKILL.md");
            if !dry_run {
                install(&dir, &path).map_err(|_| Error::Install)?;
            }
            Ok(json!({"path":path,"dryRun":dry_run,"skill":SKILL,
                "mcpServers":{"hacbox":{"command":"hacbox-cli","args":["mcp"]}}}))
        }
        _ => Err(Error::Args),
    }
}
