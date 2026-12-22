mod command;
mod mcp;
mod skill;

use std::io::{self, Write};
use std::path::{Path, PathBuf};
use std::process::{Command, ExitCode, Stdio};
use std::time::{Duration, Instant};

use hacbox_core_client::CoreClientError;
use hacbox_core_client::agent::{AgentClient, data_dir};
use serde_json::{Value, json};

use command::Operation;
type Result<T> = std::result::Result<T, Error>;

const VERSION: &str = match option_env!("HACBOX_APP_VERSION") {
    Some(version) if !version.is_empty() => version,
    _ => env!("CARGO_PKG_VERSION"),
};

#[derive(Debug, PartialEq, Eq)]
enum Error {
    Failed,
    Args,
    Offline,
    Forbidden,
    DesktopRequired,
    AmbiguousName,
    PortConflict,
    CoreStopped,
    Invalid,
    Install,
}

impl Error {
    fn details(&self) -> (u8, &'static str, &'static str, &'static str) {
        match self {
            Self::Failed => (
                1,
                "request_failed",
                "The core rejected this operation.",
                "Check status and sanitized diagnostics.",
            ),
            Self::Install => (
                1,
                "install_failed",
                "Could not install the skill without overwriting a file.",
                "Check the target directory and compare the existing skill with skill print.",
            ),
            Self::Args => (
                2,
                "invalid_arguments",
                "Invalid command or arguments.",
                "Run hacbox-cli schema --brief or hacbox-cli --help.",
            ),
            Self::Offline => (
                3,
                "agent_unavailable",
                "No authenticated local agent endpoint.",
                "Start HacBox, enable agent access and check the data directory.",
            ),
            Self::Forbidden => (
                4,
                "permission_denied",
                "Scope or setting is not permitted.",
                "Check the allowed settings and permission level in HacBox.",
            ),
            Self::DesktopRequired => (
                1,
                "desktop_required",
                "The service needs a desktop session to change the system proxy.",
                "Open the HacBox desktop and retry.",
            ),
            Self::AmbiguousName => (
                2,
                "ambiguous_name",
                "Several entries match that name.",
                "List the entries and retry with the exact ID.",
            ),
            Self::PortConflict => (
                5,
                "port_conflict",
                "The requested port conflicts with another listener.",
                "Choose a different port and retry with --dry-run.",
            ),
            Self::CoreStopped => (
                1,
                "core_stopped",
                "This operation requires a running proxy core.",
                "Check status and start the core before retrying.",
            ),
            Self::Invalid => (
                5,
                "validation_failed",
                "Configuration validation failed.",
                "Review the requested changes and retry with --dry-run.",
            ),
        }
    }
    fn json(&self) -> Value {
        let (_, code, message, hint) = self.details();
        json!({"code":code,"message":message,"hint":hint})
    }
}

impl From<CoreClientError> for Error {
    fn from(err: CoreClientError) -> Self {
        match err {
            CoreClientError::Rpc { code, .. } => match code {
                -32001 => Self::Offline,
                -32003 => Self::Forbidden,
                -32005 => Self::Invalid,
                -32006 => Self::DesktopRequired,
                -32010 => Self::AmbiguousName,
                -32011 => Self::PortConflict,
                -32012 => Self::CoreStopped,
                -32602 => Self::Args,
                _ => Self::Failed,
            },
            _ => Self::Offline,
        }
    }
}

#[derive(Default)]
struct Options {
    json: bool,
    quiet: bool,
    help: bool,
    version: bool,
    dry_run: bool,
    headless: bool,
    data_dir: Option<PathBuf>,
}

impl Options {
    fn parse(&mut self, args: Vec<String>) -> Result<Vec<String>> {
        let mut words = Vec::new();
        let mut args = args.into_iter();
        while let Some(word) = args.next() {
            match word.as_str() {
                "--json" => self.json = true,
                "--quiet" => self.quiet = true,
                "--help" | "-h" => self.help = true,
                "--version" | "-V" => self.version = true,
                "--dry-run" => self.dry_run = true,
                "--headless" if !self.headless => self.headless = true,
                "--data-dir" if self.data_dir.is_none() => {
                    let path = args
                        .next()
                        .filter(|s| !s.starts_with('-') && !s.trim().is_empty())
                        .ok_or(Error::Args)?;
                    self.data_dir = Some(PathBuf::from(path));
                }
                _ => words.push(word),
            }
        }
        Ok(words)
    }
}

fn start_headless(client: &mut AgentClient, dir: &Path) -> Result<()> {
    match client.connect() {
        Ok(()) => return Ok(()),
        Err(CoreClientError::Io(e))
            if matches!(
                e.kind(),
                io::ErrorKind::NotFound
                    | io::ErrorKind::ConnectionRefused
                    | io::ErrorKind::TimedOut
            ) => {}
        Err(e) => return Err(e.into()),
    }
    // Ignore PATH and any executable path in stale endpoint files.
    let paths = hacbox_platform::default_platform_services(true).paths;
    if !paths.core_binary_path.is_absolute() || !paths.core_binary_path.is_file() {
        return Err(Error::Offline);
    }
    #[cfg(windows)]
    hacbox_platform::win32::disable_stdio_inheritance();
    let mut cmd = Command::new(paths.core_binary_path);
    cmd.arg("--headless")
        .arg("--exit-if-not-started")
        .arg("--data-dir")
        .arg(dir)
        .stdin(Stdio::null())
        .stdout(Stdio::null())
        .stderr(Stdio::null());
    #[cfg(windows)]
    {
        use std::os::windows::process::CommandExt;
        const CREATE_NO_WINDOW: u32 = 0x0800_0000;
        const CREATE_NEW_PROCESS_GROUP: u32 = 0x0000_0200;
        cmd.creation_flags(CREATE_NO_WINDOW | CREATE_NEW_PROCESS_GROUP);
    }
    let mut child = cmd.spawn().map_err(|_| Error::Offline)?;
    let deadline = Instant::now() + Duration::from_secs(12);
    loop {
        if client.connect().is_ok() {
            // On success the independent daemon outlives this CLI.
            return Ok(());
        }
        if child.try_wait().map_err(|_| Error::Offline)?.is_some() {
            return Err(Error::Offline);
        }
        if Instant::now() >= deadline {
            // The core exits if unclaimed. A late GUI attachment or a
            // concurrent successful start must survive this CLI timeout.
            return Err(Error::Offline);
        }
        std::thread::sleep(Duration::from_millis(75));
    }
}

fn invoke(client: &mut AgentClient, op: &Operation, params: &Value) -> Result<Value> {
    let result = client.call(op.method, params)?;
    if op.command == "mode get" {
        return Ok(json!({"outboundMode":result["outboundMode"]}));
    }
    Ok(result)
}

fn run(options: &mut Options, args: Vec<String>) -> Result<Value> {
    let words = options.parse(args)?;
    if options.help {
        return Ok(json!(command::help()));
    }
    if options.version {
        return Ok(json!(format!("hacbox-cli {VERSION}")));
    }
    let command = words.first().ok_or(Error::Args)?;
    if options.headless && !(command == "core" && words.get(1).is_some_and(|s| s == "start")) {
        return Err(Error::Args);
    }
    match command.as_str() {
        "schema" => return command::schema(&words[1..]),
        "skill" => return skill::run(&words[1..], options.dry_run),
        _ => {}
    }
    let dir = data_dir(options.data_dir.take());
    let mut client = AgentClient::new(&dir);
    if command == "mcp" && words.len() == 1 {
        options.json = false;
        options.quiet = true;
        mcp::serve(&mut client, options.dry_run).map_err(|_| Error::Failed)?;
        return Ok(Value::Null);
    }
    let (op, args) = command::resolve(&words)?;
    let params = op.parse(args, options.dry_run)?;
    if options.headless && !options.dry_run {
        start_headless(&mut client, &dir)?;
    }
    invoke(&mut client, op, &params)
}

fn main() -> ExitCode {
    let args: Vec<_> = std::env::args().skip(1).collect();
    let mut options = Options {
        json: args.iter().any(|s| s == "--json"),
        ..Default::default()
    };
    let result = run(&mut options, args);
    let mut stdout = io::stdout().lock();
    let mut stderr = io::stderr().lock();
    let code = result.as_ref().err().map_or(0, |e| e.details().0);
    let sent = match result {
        Ok(data) if options.json => {
            writeln!(stdout, "{}", json!({"ok":true,"data":data,"error":null}))
        }
        Err(e) if options.json => writeln!(
            stdout,
            "{}",
            json!({"ok":false,"data":null,"error":e.json()})
        ),
        _ if options.quiet => Ok(()),
        Ok(Value::String(text)) => writeln!(stdout, "{text}"),
        Ok(data) => writeln!(stdout, "{data:#}"),
        Err(e) => {
            let (_, _, message, hint) = e.details();
            writeln!(stderr, "{message} {hint}")
        }
    };
    ExitCode::from(if sent.is_err() { 1 } else { code })
}
