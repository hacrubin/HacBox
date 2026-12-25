use std::fs;
use std::io::{self, BufRead, BufReader, Write};
use std::net::TcpListener;
use std::path::PathBuf;
use std::process::{Command, Stdio};
use std::sync::atomic::{AtomicUsize, Ordering};
use std::thread;
use std::time::{Duration, Instant};

use serde_json::{Value, json};

const EXPECTED_VERSION: &str = match option_env!("HACBOX_APP_VERSION") {
    Some(version) if !version.is_empty() => version,
    _ => env!("CARGO_PKG_VERSION"),
};

struct TempDir(PathBuf);

impl TempDir {
    fn new() -> Self {
        static NEXT: AtomicUsize = AtomicUsize::new(1);
        let dir = std::env::temp_dir().join(format!(
            "hacbox-cli-test-{}-{}",
            std::process::id(),
            NEXT.fetch_add(1, Ordering::Relaxed)
        ));
        fs::create_dir(&dir).unwrap();
        Self(dir)
    }
    fn command(&self) -> Command {
        let mut cmd = Command::new(env!("CARGO_BIN_EXE_hacbox-cli"));
        cmd.current_dir(&self.0);
        for key in [
            "HACBOX_DATA_DIR",
            "APPDATA",
            "USERPROFILE",
            "HOME",
            "XDG_CONFIG_HOME",
            "CODEX_HOME",
        ] {
            cmd.env(key, &self.0);
        }
        cmd
    }
    fn json(&self, args: &[&str], code: i32) -> Value {
        let out = self.command().args(args).arg("--json").output().unwrap();
        assert_eq!(out.status.code(), Some(code), "{args:?}");
        let body: Value = serde_json::from_slice(&out.stdout).unwrap();
        assert_eq!(body["ok"], code == 0);
        if code != 0 {
            assert!(body["data"].is_null());
            for key in ["code", "message", "hint"] {
                assert!(body["error"][key].is_string());
            }
        } else {
            assert!(body["error"].is_null())
        }
        body
    }
    fn endpoint(&self, exchanges: Vec<(&'static str, Value, Value)>) -> thread::JoinHandle<()> {
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let pid = std::process::id();
        let token = format!("{pid:064x}");
        let endpoint = json!({"protocolVersion":1,"pid":pid,"token":token,"addr":listener.local_addr().unwrap().to_string()});
        let path = self.0.join("agent-endpoint.json");
        fs::write(&path, endpoint.to_string()).unwrap();
        #[cfg(unix)]
        {
            use std::os::unix::fs::PermissionsExt;
            fs::set_permissions(&path, fs::Permissions::from_mode(0o600)).unwrap();
        }
        thread::spawn(move || {
            listener.set_nonblocking(true).unwrap();
            let deadline = Instant::now() + Duration::from_secs(5);
            let mut stream = loop {
                match listener.accept() {
                    Ok((stream, _)) => break stream,
                    Err(e)
                        if e.kind() == io::ErrorKind::WouldBlock && Instant::now() < deadline =>
                    {
                        thread::sleep(Duration::from_millis(10))
                    }
                    Err(e) => panic!("No CLI connection: {e}"),
                }
            };
            stream.set_nonblocking(false).unwrap();
            stream
                .set_read_timeout(Some(Duration::from_secs(5)))
                .unwrap();
            let mut lines = BufReader::new(stream.try_clone().unwrap()).lines();
            let auth = ("auth", json!({"token":token}), json!({"ok":true,"pid":pid}));
            for (method, params, result) in std::iter::once(auth).chain(exchanges) {
                let req: Value = serde_json::from_str(&lines.next().unwrap().unwrap()).unwrap();
                assert_eq!(req["method"], method);
                assert_eq!(req["params"], params);
                let mut response = json!({"jsonrpc":"2.0","id":req["id"]});
                if result.is_i64() {
                    response["error"] = json!({"code":result,"message":"untrusted diagnostic"});
                } else {
                    response["result"] = result;
                }
                writeln!(stream, "{response}").unwrap();
            }
        })
    }
}
impl Drop for TempDir {
    fn drop(&mut self) {
        fs::remove_dir_all(&self.0).unwrap();
    }
}

#[test]
fn offline_schema_and_argument_errors() {
    let temp = TempDir::new();
    let brief = temp.json(&["schema", "--brief"], 0);
    assert_eq!(brief["data"]["version"], EXPECTED_VERSION);
    assert_eq!(
        temp.json(&["--version"], 0)["data"],
        format!("hacbox-cli {EXPECTED_VERSION}")
    );
    assert!(
        brief["data"]["commands"]
            .as_array()
            .unwrap()
            .contains(&json!("route explain"))
    );
    let schema = temp.json(&["schema", "route", "explain"], 0);
    assert_eq!(
        schema["data"]["commands"][0]["inputSchema"]["properties"]["port"]["maximum"],
        65535
    );
    let sub_schema = temp.json(&["schema", "subscription", "refresh"], 0);
    assert_eq!(
        sub_schema["data"]["commands"][0]["inputSchema"]["properties"]["groupId"]["maximum"],
        9_007_199_254_740_991_i64
    );
    for args in [
        &[
            "rule",
            "add",
            "--match-type",
            "domain",
            "--value",
            "example.org",
        ][..],
        &["rule", "toggle", "7", "yes"],
        &["node", "test", "--id", "5", "--group", "office"],
        &["node", "list", "--search", "x", "--search", "y"],
        &["mode", "set", "invalid"],
        &["subscription", "refresh", "0"],
        &["subscription", "refresh", "9007199254740992"],
        &["subscription", "refresh", "9223372036854775808"],
        &["subscription", "refresh-all", "1"],
        &["subscription", "add", "example"],
        &["subscription", "import-text", "example"],
        &["routing", "profile-select", "  "],
        &["ruleset", "list", "extra"],
        &["ruleset", "update"],
        &["ruleset", "update-all", "extra"],
        &["rule", "move", "7"],
        &["rule", "move", "7", "-1"],
        &["settings", "set", "mixedPort=true"],
        &["settings", "set", "mixedPort=1", "mixedPort=2"],
        &[
            "route",
            "explain",
            "--host",
            "example.org",
            "--port",
            "65536",
        ],
        &["diag", "logs", "--limit", "0"],
        &["diag", "recent", "--limit", "-1"],
        &["diag", "recent", "--failures-only", "1"],
        &["diag", "dns"],
        &["diag", "udp", "--host", "example.org"],
        &["tailscale", "exit-node-set"],
        &["app-proxy", "installed", "--offset", "0"],
        &["app-proxy", "mode-set", "global"],
        &["core", "stop", "--headless"],
        &["core", "start", "--dryrun"],
        &["--data-dir"],
    ] {
        temp.json(args, 2);
    }
    temp.json(&["status"], 3);
    temp.json(&["core", "start", "--headless", "--dry-run"], 3);
    temp.json(&["settings", "set", "agentControl.enabled=true"], 4);
    assert_eq!(fs::read_dir(&temp.0).unwrap().count(), 0);
}

#[test]
fn rpc_exit_codes_never_echo_server_errors() {
    let temp = TempDir::new();
    for (rpc, exit, reason) in [
        (-32000, 1, "request_failed"),
        (-32602, 2, "invalid_arguments"),
        (-32001, 3, "agent_unavailable"),
        (-32003, 4, "permission_denied"),
        (-32005, 5, "validation_failed"),
        (-32006, 1, "desktop_required"),
        (-32010, 2, "ambiguous_name"),
        (-32011, 5, "port_conflict"),
        (-32012, 1, "core_stopped"),
    ] {
        let server = temp.endpoint(vec![(
            "agent/mode/set",
            json!({"mode":"RULE","dryRun":true}),
            json!(rpc),
        )]);
        let body = temp.json(&["--dry-run", "mode", "set", "rule"], exit);
        server.join().unwrap();
        assert_eq!(body["error"]["code"], reason);
        assert!(!body.to_string().contains("untrusted diagnostic"));
    }
}

#[test]
fn typed_cli_arguments_and_data_dir_precedence() {
    let temp = TempDir::new();
    let custom = TempDir::new();
    let server = custom.endpoint(vec![(
        "agent/settings/update",
        json!({"settings":{"bypassLan":false,"mixedPort":1234},"dryRun":true}),
        json!({"valid":true}),
    )]);
    let body = temp.json(
        &[
            "settings",
            "set",
            "mixedPort=1234",
            "bypassLan=false",
            "--data-dir",
            custom.0.to_str().unwrap(),
            "--dry-run",
        ],
        0,
    );
    assert_eq!(body["data"]["valid"], true);
    server.join().unwrap();

    let server = custom.endpoint(vec![(
        "agent/mode/get",
        json!({}),
        json!({"outboundMode":"RULE"}),
    )]);
    let base = if cfg!(target_os = "macos") {
        temp.0.join("Library").join("Application Support")
    } else {
        temp.0.clone()
    }
    .join("HacBox");
    fs::create_dir_all(&base).unwrap();
    fs::write(
        base.join("data-dir.json"),
        json!({"dataDir":custom.0}).to_string(),
    )
    .unwrap();
    let out = temp
        .command()
        .env_remove("HACBOX_DATA_DIR")
        .args(["mode", "get", "--json"])
        .output()
        .unwrap();
    assert!(out.status.success());
    let body: Value = serde_json::from_slice(&out.stdout).unwrap();
    assert_eq!(body["data"]["outboundMode"], "RULE");
    server.join().unwrap();
}

#[test]
fn skill_install_preview_is_atomic_and_preserves_existing_content() {
    let temp = TempDir::new();
    let dest = temp.0.join("skills/hacbox/SKILL.md");
    temp.json(&["skill", "install", "codex", "--dry-run"], 0);
    assert!(!dest.exists());
    temp.json(&["skill", "install", "codex"], 0);
    let skill = fs::read_to_string(&dest).unwrap();
    assert_eq!(temp.json(&["skill", "print"], 0)["data"], skill);
    temp.json(&["skill", "install", "codex"], 0);
    fs::write(&dest, "existing skill").unwrap();
    temp.json(&["skill", "install", "codex"], 1);
    assert_eq!(fs::read_to_string(&dest).unwrap(), "existing skill");
    assert_eq!(fs::read_dir(dest.parent().unwrap()).unwrap().count(), 1);
}

#[test]
fn stdio_mcp_exposes_only_intents_and_readonly_resources() {
    let temp = TempDir::new();
    let server = temp.endpoint(vec![
        ("agent/status", json!({}), json!({"outboundMode":"RULE"})),
        ("agent/routing/get", json!({}), json!({"rules":[]})),
        (
            "agent/appProxy/update",
            json!({"action":"add","app":"demo","mode":"tun","dryRun":true}),
            json!({"valid":true}),
        ),
        ("agent/diag/recent", json!({"failuresOnly":true}), json!([])),
    ]);
    let mut child = temp
        .command()
        .args(["--json", "mcp", "--dry-run"])
        .stdin(Stdio::piped())
        .stdout(Stdio::piped())
        .spawn()
        .unwrap();
    let mut stdin = child.stdin.take().unwrap();
    let versions = ["2024-11-05", "2025-03-26", "2025-06-18"];
    for version in versions {
        writeln!(stdin,"{}",json!({"jsonrpc":"2.0","id":version,"method":"initialize","params":{"protocolVersion":version}})).unwrap();
    }
    writeln!(
        stdin,
        "{}",
        json!({"jsonrpc":"2.0","method":"notifications/initialized"})
    )
    .unwrap();
    let requests = [
        ("ping", json!({})),
        ("tools/list", json!({})),
        ("resources/list", json!({})),
        ("tools/call", json!({"name":"hacbox_status"})),
        ("resources/read", json!({"uri":"hacbox://routing"})),
        (
            "tools/call",
            json!({"name":"hacbox_app_proxy","arguments":{"action":"add","app":"demo","mode":"tun","dryRun":false}}),
        ),
        (
            "tools/call",
            json!({"name":"hacbox_status","arguments":{"method":"state/get"}}),
        ),
        (
            "tools/call",
            json!({"name":"hacbox_settings","arguments":{"action":"set","settings":{"agentControl":{}}}}),
        ),
        ("resources/read", json!({"uri":"hacbox://private"})),
        ("backup/export", json!({})),
        ("resources/read", json!({"uri":"hacbox://recent-failures"})),
        (
            "tools/call",
            json!({"name":"hacbox_tailscale","arguments":{"action":"exit-node-set","peer":"demo"}}),
        ),
        (
            "tools/call",
            json!({"name":"hacbox_diagnostics","arguments":{"action":"recent-connections","method":"agent/remote/copy"}}),
        ),
    ];
    for (id, (method, params)) in requests.iter().enumerate() {
        writeln!(
            stdin,
            "{}",
            json!({"jsonrpc":"2.0","id":id,"method":method,"params":params})
        )
        .unwrap();
    }
    drop(stdin);
    let out = child.wait_with_output().unwrap();
    assert!(out.status.success());
    server.join().unwrap();
    let replies: Vec<Value> = std::str::from_utf8(&out.stdout)
        .unwrap()
        .lines()
        .map(|line| serde_json::from_str(line).unwrap())
        .collect();
    assert_eq!(replies.len(), versions.len() + requests.len());
    for (i, version) in versions.iter().enumerate() {
        assert_eq!(replies[i]["result"]["protocolVersion"], *version);
        assert_eq!(
            replies[i]["result"]["serverInfo"]["version"],
            EXPECTED_VERSION
        );
    }
    let replies = &replies[versions.len()..];
    for (id, reply) in replies.iter().enumerate() {
        assert_eq!(reply["id"], id);
        assert_eq!(reply["jsonrpc"], "2.0");
    }
    assert_eq!(replies[0]["result"], json!({}));
    let tools = replies[1]["result"]["tools"].as_array().unwrap();
    assert_eq!(tools.len(), 10);
    for tool in tools {
        let schema = &tool["inputSchema"];
        assert_eq!(schema["type"], "object");
        assert_eq!(schema["additionalProperties"], false);
        for keyword in ["dependentSchemas", "oneOf", "anyOf", "allOf", "not"] {
            assert!(!schema.to_string().contains(&format!("\"{keyword}\"")));
        }
        let action = &schema["properties"]["action"];
        for value in action["enum"].as_array().unwrap() {
            let signature = format!("{}(", value.as_str().unwrap());
            assert!(action["description"].as_str().unwrap().contains(&signature));
        }
    }
    assert_eq!(
        replies[2]["result"]["resources"].as_array().unwrap().len(),
        3
    );
    assert_eq!(replies[3]["result"]["isError"], false);
    assert_eq!(
        replies[4]["result"]["contents"][0]["uri"],
        "hacbox://routing"
    );
    assert_eq!(replies[5]["result"]["isError"], false);
    assert_eq!(replies[6]["error"]["code"], -32602);
    assert_eq!(replies[7]["result"]["isError"], true);
    assert_eq!(replies[8]["error"]["code"], -32002);
    assert_eq!(replies[9]["error"]["code"], -32601);
    assert_eq!(replies[10]["result"]["contents"][0]["text"], "[]");
    assert_eq!(replies[11]["error"]["code"], -32602);
    assert_eq!(replies[12]["error"]["code"], -32602);
}

#[test]
fn cli_and_mcp_route_profile_and_admin_commands_through_typed_methods() {
    let temp = TempDir::new();
    let cases = [
        (
            "policy save demo --include-regex --prefix --exclude-regex=--dry-run",
            "hacbox_nodes",
            "policy-save",
            "agent/policy/save",
            json!({"tag":"demo","includeRegex":"--prefix","excludeRegex":"--dry-run"}),
        ),
        (
            "override set --replace true",
            "hacbox_override",
            "set",
            "agent/override/set",
            json!({"replace":true}),
        ),
        (
            "diag recent --limit 5 --failures-only true",
            "hacbox_diagnostics",
            "recent-connections",
            "agent/diag/recent",
            json!({"limit":5,"failuresOnly":true}),
        ),
        (
            "diag dns example.org --server direct",
            "hacbox_diagnostics",
            "dns-lookup",
            "agent/diag/dns",
            json!({"domain":"example.org","server":"direct"}),
        ),
        (
            "diag udp --outbound proxy",
            "hacbox_diagnostics",
            "udp-test",
            "agent/diag/udp",
            json!({"outbound":"proxy"}),
        ),
        (
            "tailscale status",
            "hacbox_tailscale",
            "status",
            "agent/tailscale/status",
            json!({}),
        ),
        (
            "tailscale ping demo",
            "hacbox_tailscale",
            "ping",
            "agent/tailscale/ping",
            json!({"peer":"demo"}),
        ),
        (
            "tailscale exit-node-set none",
            "hacbox_tailscale",
            "exit-node-set",
            "agent/tailscale/exitNodeSet",
            json!({"id":"none"}),
        ),
        (
            "app-proxy mode-set tun",
            "hacbox_app_proxy",
            "mode-set",
            "agent/appProxy/update",
            json!({"mode":"tun"}),
        ),
        (
            "app-proxy installed demo --offset 1 --limit 2",
            "hacbox_app_proxy",
            "installed",
            "agent/appProxy/installed",
            json!({"keyword":"demo","offset":1,"limit":2}),
        ),
        (
            "group list",
            "hacbox_nodes",
            "group-list",
            "agent/groups/list",
            json!({}),
        ),
        (
            "subscription refresh 42",
            "hacbox_nodes",
            "subscription-refresh",
            "agent/subscription/refresh",
            json!({"groupId":42}),
        ),
        (
            "subscription refresh-all",
            "hacbox_nodes",
            "subscription-refresh-all",
            "agent/subscription/refreshAll",
            json!({}),
        ),
        (
            "routing profile-select office",
            "hacbox_routing",
            "profile-select",
            "agent/routing/profileSelect",
            json!({"profile":"office"}),
        ),
        (
            "ruleset list",
            "hacbox_routing",
            "ruleset-list",
            "agent/ruleset/list",
            json!({}),
        ),
        (
            "ruleset update geoip",
            "hacbox_routing",
            "ruleset-update",
            "agent/ruleset/update",
            json!({"tag":"geoip"}),
        ),
        (
            "rule move 7 0",
            "hacbox_routing",
            "move",
            "agent/routing/ruleMove",
            json!({"id":"7","position":0}),
        ),
        (
            "ruleset update-all",
            "hacbox_routing",
            "ruleset-update-all",
            "agent/ruleset/updateAll",
            json!({}),
        ),
        (
            "mode set RULE",
            "hacbox_proxy_control",
            "mode-set",
            "agent/mode/set",
            json!({"mode":"RULE"}),
        ),
    ];
    let mut exchanges = Vec::new();
    let mut requests = Vec::new();
    for (cmd, tool, action, method, args) in &cases {
        let mut params = args.clone();
        if *method == "agent/appProxy/update" {
            params["action"] = json!(action);
        }
        if !matches!(
            *action,
            "group-list"
                | "ruleset-list"
                | "recent-connections"
                | "dns-lookup"
                | "udp-test"
                | "status"
                | "ping"
                | "installed"
        ) {
            params["dryRun"] = json!(true);
        }
        let exchange = (*method, params, json!({"valid":true}));
        let server = temp.endpoint(vec![exchange.clone()]);
        let mut words = cmd.split_whitespace().collect::<Vec<_>>();
        words.push("--dry-run");
        temp.json(&words, 0);
        server.join().unwrap();
        exchanges.push(exchange);
        let mut arguments = args.clone();
        arguments["action"] = json!(action);
        requests.push(json!({"name":tool,"arguments":arguments}));
    }
    exchanges.push((
        "agent/subscription/refreshAll",
        json!({"dryRun":true}),
        json!(-32003),
    ));
    requests.push(json!({"name":"hacbox_nodes","arguments":{"action":"subscription-refresh-all"}}));
    exchanges.push((
        "agent/routing/profileSelect",
        json!({"profile":"office","dryRun":true}),
        json!(-32010),
    ));
    requests.push(
        json!({"name":"hacbox_routing","arguments":{"action":"profile-select","profile":"office"}}),
    );

    // These must fail locally even though some fields appear elsewhere in the tool schema.
    requests.extend([
        json!({"name":"hacbox_nodes","arguments":{"action":"subscription-refresh","groupId":"42"}}),
        json!({"name":"hacbox_nodes","arguments":{"action":"subscription-refresh-all","groupId":42}}),
        json!({"name":"hacbox_nodes","arguments":{"action":"subscription-add","url":"example"}}),
        json!({"name":"hacbox_nodes","arguments":{"action":"test","group":"office","id":"3"}}),
        json!({"name":"hacbox_routing","arguments":{"action":"profile-select","id":"2"}}),
        json!({"name":"hacbox_routing","arguments":{"action":"ruleset-update","tag":"geoip","dryRun":"true"}}),
        json!({"name":"hacbox_routing","arguments":{"action":"ruleset-update"}}),
        json!({"name":"hacbox_routing","arguments":{"action":"ruleset-update-all","tag":"geoip"}}),
    ]);
    let server = temp.endpoint(exchanges);
    let mut child = temp
        .command()
        .args(["mcp", "--dry-run"])
        .stdin(Stdio::piped())
        .stdout(Stdio::piped())
        .spawn()
        .unwrap();
    let mut stdin = child.stdin.take().unwrap();
    for (id, params) in requests.iter().enumerate() {
        writeln!(
            stdin,
            "{}",
            json!({"jsonrpc":"2.0","id":id,"method":"tools/call","params":params})
        )
        .unwrap();
    }
    drop(stdin);
    let output = child.wait_with_output().unwrap();
    assert!(output.status.success());
    server.join().unwrap();
    let stdout = std::str::from_utf8(&output.stdout).unwrap();
    assert!(!stdout.contains("untrusted diagnostic"));
    assert_eq!(stdout.lines().count(), requests.len());
    for (id, line) in stdout.lines().enumerate() {
        let response: Value = serde_json::from_str(line).unwrap();
        assert_eq!(response["id"], id);
        if id < cases.len() {
            assert_eq!(response["result"]["isError"], false);
        } else if id < cases.len() + 2 {
            assert_eq!(response["result"]["isError"], true);
            let detail: Value =
                serde_json::from_str(response["result"]["content"][0]["text"].as_str().unwrap())
                    .unwrap();
            assert_eq!(
                detail["code"],
                ["permission_denied", "ambiguous_name"][id - cases.len()]
            );
        } else {
            assert_eq!(response["error"]["code"], -32602);
        }
    }
}

#[test]
fn every_remote_verb_parses_before_discovery() {
    let temp = TempDir::new();
    let examples = [
        "subscription add --name demo --url https://example.test --import-mode NODES_ONLY",
        "node import-text --text demo --group-id 1",
        "group create demo",
        "group delete 2",
        "node delete 1",
        "node remove-failed 1",
        "node deduplicate 1",
        "node chain-save --name demo --group-id 1 --hops [\"node:1\",\"node:2\"]",
        "node detour-set --id 2 --detour node:1",
        "policy save demo --member-refs [\"node:1\"]",
        "policy delete 1",
        "override get",
        "override preview",
        "override set --enabled true",
        "rule edit 1 --enabled false",
        "routing profile-create demo",
        "routing profile-delete demo",
        "routing profile-bind --group-id 1 --profile demo",
        "ruleset add --tag demo --name demo --url https://example.test --format binary",
        "ruleset delete demo",
        "diag http-probe https://example.test --method HEAD",
        "diag traffic-stats day --tab nodes --limit 50",
        "diag close-all-conns",
        "status",
        "core start --headless --dry-run",
        "core stop",
        "core reload",
        "core reset-network",
        "mode get",
        "mode set global",
        "node list --search demo --group office",
        "node select demo",
        "node test --id 2",
        "group list",
        "subscription refresh 42",
        "subscription refresh-all",
        "policy list",
        "policy select office demo",
        "policy test office",
        "route explain --host example.org --port 443 --proto tcp --process demo",
        "routing profile-select default",
        "ruleset list",
        "ruleset update geoip",
        "ruleset update-all",
        "rule list --profile default",
        "rule add --match-type domain-suffix --value example.org --outbound direct --name demo",
        "rule remove 7",
        "rule toggle 7 off",
        "rule move 7 0",
        "app-proxy list",
        "app-proxy installed demo",
        "app-proxy mode-set tun",
        "app-proxy add demo --mode tun",
        "app-proxy remove demo --mode transparent",
        "settings get",
        "settings set mixedPort=1080 sniffEnabled=true",
        "diag logs --level warn --limit 5",
        "diag connections",
        "diag recent",
        "diag dns example.org --server direct",
        "diag udp",
        "diag close-conn all",
        "diag egress",
        "diag traffic",
        "tailscale status",
        "tailscale ping demo",
        "tailscale exit-node-set none",
        "rollback list",
        "rollback apply",
        "audit --limit 3",
    ];
    let brief = temp.json(&["schema", "--brief"], 0);
    let verbs = brief["data"]["commands"].as_array().unwrap();
    assert_eq!(verbs.len(), examples.len());
    for (example, verb) in examples.iter().zip(verbs) {
        assert!(example.starts_with(verb.as_str().unwrap()));
        temp.json(&example.split_whitespace().collect::<Vec<_>>(), 3);
    }
    temp.json(&["rollback", "apply", "placeholder"], 3);
    temp.json(&["node", "test", "--group", "office"], 3);
    temp.json(&["node", "test"], 3);
    assert_eq!(fs::read_dir(&temp.0).unwrap().count(), 0);
}

#[test]
fn invalid_descriptors_never_fall_back_to_desktop_endpoints() {
    let temp = TempDir::new();
    let pid = std::process::id();
    let key = format!("{pid:064x}");
    let file = temp.0.join("agent-endpoint.json");
    for (version, addr) in [(1, "localhost:0"), (1, "127.0.0.1:0"), (2, "127.0.0.1:0")] {
        let descriptor =
            json!({"protocolVersion":version,"pid":pid,"token":key,"addr":addr}).to_string();
        fs::write(&file, &descriptor).unwrap();
        #[cfg(unix)]
        {
            use std::os::unix::fs::PermissionsExt;
            fs::set_permissions(&file, fs::Permissions::from_mode(0o600)).unwrap();
        }
        let body = temp.json(&["status"], 3);
        assert!(!body.to_string().contains(&key));
        assert_eq!(fs::read_to_string(&file).unwrap(), descriptor);
    }
    let listener = TcpListener::bind("127.0.0.1:0").unwrap();
    listener.set_nonblocking(true).unwrap();
    fs::rename(file, temp.0.join("old.json")).unwrap();
    let desktop = json!({"pid":pid,"addr":listener.local_addr().unwrap().to_string(),"token":key});
    for file in ["service-endpoint.json", "background-endpoint.json"] {
        fs::write(temp.0.join(file), desktop.to_string()).unwrap();
    }
    temp.json(&["status"], 3);
    assert_eq!(
        listener.accept().unwrap_err().kind(),
        io::ErrorKind::WouldBlock
    );
}
