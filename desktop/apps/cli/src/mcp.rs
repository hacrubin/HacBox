use std::io::{self, BufRead, Read, Write};

use crate::command::{self, OPERATIONS, STATUS};
use crate::{Error, Result, invoke};
use hacbox_core_client::agent::AgentClient;
use serde_json::{Value, json};

const RESOURCES: [(&str, &str, &str); 3] = [
    ("hacbox://status", "Status", "agent/status"),
    ("hacbox://routing", "Routing", "agent/routing/get"),
    (
        "hacbox://recent-failures",
        "Recent connection failures",
        "agent/diag/recent",
    ),
];

fn call(client: &mut AgentClient, params: &Value, dry_run: bool) -> Result<Value> {
    let name = params["name"].as_str().ok_or(Error::Args)?;
    let mut args = params
        .get("arguments")
        .cloned()
        .unwrap_or_else(|| json!({}));
    let action = args
        .as_object_mut()
        .ok_or(Error::Args)?
        .remove("action")
        .or_else(|| (name == STATUS).then(|| json!("status")))
        .ok_or(Error::Args)?;
    let op = OPERATIONS
        .iter()
        .find(|op| op.tool == name && action == op.action)
        .ok_or(Error::Args)?;
    op.validate(&mut args)?;
    if dry_run && op.write {
        args["dryRun"] = json!(true);
    }
    invoke(client, op, &args)
}

type Fault = (i64, &'static str);

fn dispatch(
    client: &mut AgentClient,
    method: &str,
    params: &Value,
    dry_run: bool,
) -> std::result::Result<Value, Fault> {
    match method {
        "initialize" => {
            let version = params["protocolVersion"]
                .as_str()
                .filter(|v| matches!(*v, "2024-11-05" | "2025-03-26" | "2025-06-18"))
                .unwrap_or("2025-06-18");
            Ok(json!({
                "protocolVersion":version,
                "serverInfo":{"name":"hacbox-cli","version":crate::VERSION},
                "capabilities":{"tools":{},"resources":{}}
            }))
        }
        "ping" => Ok(json!({})),
        "tools/list" => Ok(command::tools()),
        "tools/call" => {
            let (failed, output) = match call(client, params, dry_run) {
                Ok(value) => (false, value),
                Err(Error::Args) => return Err((-32602, "Invalid tool name or arguments")),
                Err(e) => (true, e.json()),
            };
            Ok(json!({"isError":failed,"content":[{"type":"text","text":output.to_string()}]}))
        }
        "resources/list" => {
            let resources: Vec<_> = RESOURCES
                .iter()
                .map(|(uri, name, _)| json!({"uri":uri,"name":name,"mimeType":"application/json"}))
                .collect();
            Ok(json!({"resources":resources}))
        }
        "resources/read" => {
            let (uri, _, rpc) = RESOURCES
                .iter()
                .find(|(uri, _, _)| params["uri"] == *uri)
                .ok_or((-32002, "Resource not found"))?;
            let args = if *uri == "hacbox://recent-failures" {
                json!({"failuresOnly": true})
            } else {
                json!({})
            };
            let value = client
                .call(rpc, &args)
                .map_err(|_| (-32000, "Cannot read local resource"))?;
            Ok(
                json!({"contents":[{"uri":uri,"mimeType":"application/json","text":value.to_string()}]}),
            )
        }
        _ => Err((-32601, "Method not found")),
    }
}

fn response(client: &mut AgentClient, line: &[u8], dry_run: bool) -> Option<Value> {
    let mut id = Value::Null;
    let result = match serde_json::from_slice::<Value>(line) {
        Err(_) => Err((-32700, "Parse error")),
        Ok(req) if req["jsonrpc"] != "2.0" || !req["method"].is_string() => {
            Err((-32600, "Invalid request"))
        }
        // All notifications, including notifications/initialized, are one-way.
        Ok(req) if req.get("id").is_none() => return None,
        Ok(req) if !req["id"].is_string() && !req["id"].is_number() => Err((-32600, "Invalid id")),
        Ok(req) => {
            id = req["id"].clone();
            dispatch(
                client,
                req["method"].as_str().unwrap(),
                &req["params"],
                dry_run,
            )
        }
    };
    Some(match result {
        Ok(value) => json!({"jsonrpc":"2.0","id":id,"result":value}),
        Err((code, message)) => {
            json!({"jsonrpc":"2.0","id":id,"error":{"code":code,"message":message}})
        }
    })
}

pub fn serve(client: &mut AgentClient, dry_run: bool) -> io::Result<()> {
    let mut stdin = io::stdin().lock();
    let mut stdout = io::stdout().lock();
    let mut line = Vec::new();
    loop {
        line.clear();
        let n = (&mut stdin).take(1 << 20).read_until(b'\n', &mut line)?;
        if n == 0 {
            return Ok(());
        }
        if n == 1 << 20 && !line.ends_with(b"\n") {
            return Err(io::ErrorKind::InvalidData.into());
        }
        if let Some(reply) = response(client, &line, dry_run) {
            writeln!(stdout, "{reply}")?;
            stdout.flush()?;
        }
    }
}
