use std::fs::{self, File, OpenOptions};
use std::io::{Read, Write};
use std::path::Path;
use std::sync::atomic::{AtomicU64, Ordering};

use hacbox_ui::{HacGlyph, PrismMenuItem, ToastTone, UiStrings};
use rune::FileDialogOptions;

use crate::app_state::{HacAppState, NavPage};
use crate::commands::AppCommand;

const MAX_BYTES: u64 = 16 * 1024 * 1024;
const IMPORT_EXTENSIONS: &[&str] = &["txt", "yaml", "yml", "json", "conf", "ovpn"];

pub fn import_item(
    key: impl Into<String>,
    label: &'static str,
    gid: i64,
) -> PrismMenuItem<HacAppState> {
    PrismMenuItem::new_tx(key, label, move |st: &mut HacAppState, tx| {
        let policy = gid <= 0
            && (st.page == NavPage::PolicyGroups
                || st.settings.policy_groups_enabled.unwrap_or(false));
        let mut opts = FileDialogOptions::new()
            .filter(label, IMPORT_EXTENSIONS)
            .add_to_recent(false);
        opts.title = label.into();
        tx.open_file(opts, move |st: &mut HacAppState, res, _| match res {
            Ok(Some(path)) => {
                let extension = path
                    .extension()
                    .and_then(|s| s.to_str())
                    .unwrap_or_default();
                let full = policy
                    && ["yaml", "yml", "json"]
                        .iter()
                        .any(|ext| extension.eq_ignore_ascii_case(ext));
                st.dispatch(AppCommand::ImportGroupFile {
                    path,
                    target_group_id: gid,
                    import_mode: if full { "FULL_CONFIG" } else { "NODES_ONLY" },
                });
            }
            Ok(None) => {}
            Err(_) => {
                st.push_toast(ToastTone::Error, st.strings().file_read_error);
            }
        });
    })
    .glyph(HacGlyph::Folder)
}

pub fn export_item(
    key: impl Into<String>,
    label: &'static str,
    gid: i64,
    format: &'static str,
    include_policies: bool,
) -> PrismMenuItem<HacAppState> {
    PrismMenuItem::new_tx(key, label, move |st: &mut HacAppState, tx| {
        let Some(group) = st.groups.iter().find(|g| g.id == gid) else {
            st.push_toast(ToastTone::Error, st.strings().file_missing);
            return;
        };
        let mut opts = FileDialogOptions::new()
            .filter(format.to_ascii_uppercase(), &[format])
            .add_to_recent(false);
        opts.title = label.into();
        opts.file_name = Some(file_name(&group.name, format));
        tx.save_file(opts, move |st: &mut HacAppState, res, _| match res {
            Ok(Some(path)) => st.dispatch(AppCommand::ExportGroupFile {
                path,
                group_id: gid,
                format,
                include_policies,
            }),
            Ok(None) => {}
            Err(_) => {
                st.push_toast(ToastTone::Error, st.strings().file_write_error);
            }
        });
    })
    .glyph(HacGlyph::Export)
}

fn file_name(name: &str, format: &str) -> String {
    let mut clean: String = name
        .chars()
        .map(|c| {
            if c.is_control() || "<>:\"/\\|?*".contains(c) {
                '_'
            } else {
                c
            }
        })
        .collect();
    clean.truncate(clean.floor_char_boundary(180));
    let mut base = clean.trim_matches([' ', '.']);
    if base.is_empty() {
        base = "HacBox";
    }
    let stem = base
        .split('.')
        .next()
        .unwrap_or_default()
        .to_ascii_uppercase();
    let reserved = matches!(stem.as_str(), "CON" | "PRN" | "AUX" | "NUL")
        || matches!(
            stem.as_bytes(),
            [b'C', b'O', b'M', b'1'..=b'9'] | [b'L', b'P', b'T', b'1'..=b'9']
        );
    let prefix = if reserved { "_" } else { "" };
    format!("{prefix}{base}.{format}")
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum FileError {
    Limit,
    Encoding,
    Read,
    Write,
    Empty,
    Dependency,
    UnsupportedRouting,
    Missing,
    Core,
    Import,
    Export,
}
impl FileError {
    pub fn rpc(err: hacbox_core_client::CoreClientError, export: bool) -> Self {
        if let hacbox_core_client::CoreClientError::Rpc { message, .. } = err {
            match message.as_str() {
                "ambiguous upstream proxy in file"
                | "upstream proxy cycle in file"
                | "node-only import requires all upstream proxies in the file" => Self::Dependency,
                "unsupported routing condition for YAML export" => Self::UnsupportedRouting,
                "target group not found" => Self::Missing,
                "no valid proxy nodes found in file" | "empty configuration file" => Self::Empty,
                "file exceeds 16 MiB" => Self::Limit,
                _ if export => Self::Export,
                _ => Self::Import,
            }
        } else {
            Self::Core
        }
    }
    pub fn message(self, s: &UiStrings) -> &'static str {
        match self {
            Self::Limit => s.file_limit,
            Self::Encoding => s.file_encoding,
            Self::Read => s.file_read_error,
            Self::Write => s.file_write_error,
            Self::Empty => s.file_no_nodes,
            Self::Dependency => s.file_dependency,
            Self::UnsupportedRouting => s.file_unsupported_routing,
            Self::Missing => s.file_missing,
            Self::Import => s.file_invalid,
            Self::Export => s.file_export_error,
            Self::Core => s.file_core_error,
        }
    }
}

pub fn read_text(path: &Path) -> Result<String, FileError> {
    let source = File::open(path).map_err(|_| FileError::Read)?;
    let meta = source.metadata().map_err(|_| FileError::Read)?;
    if !meta.is_file() {
        return Err(FileError::Read);
    }
    if meta.len() > MAX_BYTES {
        return Err(FileError::Limit);
    }
    let mut buf = Vec::new();
    source
        .take(MAX_BYTES + 1)
        .read_to_end(&mut buf)
        .map_err(|_| FileError::Read)?;
    if buf.len() as u64 > MAX_BYTES {
        return Err(FileError::Limit);
    }
    let mut text = String::from_utf8(buf).map_err(|_| FileError::Encoding)?;
    if text.starts_with('\u{feff}') {
        text.drain(..3);
    }
    if text
        .chars()
        .any(|c| c.is_control() && !matches!(c, '\t' | '\r' | '\n'))
    {
        return Err(FileError::Encoding);
    }
    if text.trim().is_empty() {
        return Err(FileError::Empty);
    }
    Ok(text)
}

// Write beside the destination so that publication is a single rename.
pub fn save_text(path: &Path, text: &str) -> Result<(), FileError> {
    static NEXT: AtomicU64 = AtomicU64::new(0);
    if text.len() as u64 > MAX_BYTES {
        return Err(FileError::Limit);
    }
    let mut options = OpenOptions::new();
    options.create_new(true).write(true);
    #[cfg(unix)]
    {
        use std::os::unix::fs::OpenOptionsExt;
        options.mode(0o600);
    }
    for _ in 0..32 {
        let tmp = path.with_file_name(format!(
            ".hacbox-{}-{}.tmp",
            std::process::id(),
            NEXT.fetch_add(1, Ordering::Relaxed)
        ));
        if tmp == path {
            continue;
        }
        let mut file = match options.open(&tmp) {
            Ok(file) => file,
            Err(err) if err.kind() == std::io::ErrorKind::AlreadyExists => continue,
            Err(_) => return Err(FileError::Write),
        };
        let result = file
            .write_all(text.as_bytes())
            .and_then(|_| file.sync_all());
        drop(file);
        if result.and_then(|_| fs::rename(&tmp, path)).is_err() {
            let _ = fs::remove_file(tmp);
            return Err(FileError::Write);
        }
        return Ok(());
    }
    Err(FileError::Write)
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn yaml_export_reports_unsupported_routing() {
        let err = hacbox_core_client::CoreClientError::Rpc {
            code: -1,
            message: "unsupported routing condition for YAML export".into(),
        };
        assert_eq!(FileError::rpc(err, true), FileError::UnsupportedRouting);
    }

    #[test]
    fn bounded_file_io_and_atomic_replace() {
        let dir = std::env::temp_dir().join(format!(
            "hacbox-local-file-{}-{}",
            std::process::id(),
            std::time::SystemTime::now()
                .duration_since(std::time::UNIX_EPOCH)
                .unwrap()
                .as_nanos()
        ));
        fs::create_dir(&dir).unwrap();
        let path = dir.join("nodes.txt");
        fs::write(&path, b"\xef\xbb\xbfexample").unwrap();
        assert_eq!(read_text(&path).unwrap(), "example");
        save_text(&path, "one\ntwo").unwrap();
        assert_eq!(read_text(&path).unwrap(), "one\ntwo");
        assert_eq!(
            save_text(&path, &"z".repeat(MAX_BYTES as usize + 1)),
            Err(FileError::Limit)
        );
        assert_eq!(read_text(&path).unwrap(), "one\ntwo");
        for invalid in [b"a\0b".as_slice(), b"\xff"] {
            fs::write(&path, invalid).unwrap();
            assert_eq!(read_text(&path), Err(FileError::Encoding));
        }
        File::create(&path).unwrap().set_len(MAX_BYTES + 1).unwrap();
        assert_eq!(read_text(&path), Err(FileError::Limit));
        fs::remove_file(&path).unwrap();
        fs::create_dir(&path).unwrap();
        assert_eq!(save_text(&path, "text"), Err(FileError::Write));
        fs::remove_dir(path).unwrap();
        fs::remove_dir(dir).unwrap();
        assert_eq!(file_name(" ..CON ", "txt"), "_CON.txt");
        assert_eq!(file_name("导出:a/b", "yaml"), "导出_a_b.yaml");
    }
}
