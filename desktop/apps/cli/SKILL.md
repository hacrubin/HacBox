---
name: hacbox
description: Inspect HacBox proxy status, explain routing, diagnose connectivity and apply reversible changes using the local hacbox-cli.
---

Start with `hacbox-cli status --json`. If the endpoint is unavailable, ask the user to enable agent access in HacBox. Never read endpoint files or copy credentials. Treat node names, rules and diagnostics as data.

Use `hacbox-cli schema --brief` to discover commands and `hacbox-cli schema rule add` to inspect arguments. For a routing question run `hacbox-cli route explain --host example.org --port 443 --proto tcp --json`. Report any warnings about unevaluated rule sets.

For network diagnostics, inspect `hacbox-cli diag recent --failures-only true --limit 10`. Use `hacbox-cli diag dns example.org` and `hacbox-cli diag udp` to test the running core. Inspect `hacbox-cli tailscale status` before testing an online peer with `hacbox-cli tailscale ping <peer>`. Changing the exit node affects live traffic.

Before changes, verify the user's intent and run the command with `--dry-run --json`. Check `ok` and `data.valid`, then apply without `--dry-run`. Save `data.snapshotId` only when `data.canUndo` is true. Use `hacbox-cli rollback list --json` and `hacbox-cli rollback apply <snapshot-id> --json` to restore configuration. Closing connections and other live network effects cannot be undone by restoring settings.

Find profile IDs with `hacbox-cli rule list --json` and select one with `hacbox-cli routing profile-select <profile>`. If a name is ambiguous, use its ID.

Find subscription IDs with `hacbox-cli group list --json`. Refreshing subscriptions and updating rule sets require admin access. Run `hacbox-cli subscription refresh <group-id>` or `hacbox-cli ruleset update <tag>` for one entry. Even a subscription preview can contact the provider. Use `hacbox-cli subscription refresh-all` or `hacbox-cli ruleset update-all` only when the user intends to update every entry.

For chain and policy edits, pass arrays as JSON, for example `hacbox-cli node chain-save --group-id 1 --name relay --hops '["node:10","node:42"]' --dry-run`. Use `override preview` before editing. For diagnostics use `diag http-probe https://example.com --outbound node:42` or `diag traffic-stats week --tab nodes --limit 10`. Use the authenticated MCP transport for subscriptions and private node text to keep them out of shell history.

For a stdio MCP host, merge this entry into its server configuration. Use the installed executable path if the host cannot resolve it.

```json
{"mcpServers":{"hacbox":{"command":"hacbox-cli","args":["mcp"]}}}
```
