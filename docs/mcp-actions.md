# HacBox MCP 操作对照表

共 10 个工具，70 个动作。CLI 列省略了命令前缀 `hacbox-cli`。stdio 和两端 Streamable HTTP 共用表中的工具名、`action` 和参数名。中括号内的字段可选。CLI 参数形式见 `hacbox-cli schema <command>`。下表记录源码支持范围，真机网络可用性取决于当前运行配置。

- 写操作可加 `dryRun: true`，CLI 使用 `--dry-run`。预演不发布配置、不写审计或快照。新增订阅预演可访问远端，规则集内容在下载时才校验。避免把密钥和订阅链接写进 shell 历史，优先通过受信任的 MCP 客户端传入。
- `subscription-add` 和 `import-text` 返回分组的 `id` 和 `groupId`，仅实际提交后可用于后续操作。策略组正则以双连字符开头时用 `--include-regex=--prefix`。单独传 `{"replace":true}` 可清空普通覆写字段，保留管理员的 `jsonMergePatch`。读取覆写时隐藏原始 JSON 规则、绝对路径和凭据。
- 成功写入后检查 `snapshotId`。回滚默认恢复当前权限下最新的可见快照，恢复 Admin 快照需要 Admin。快照按设备保存。测速、重置网络、断开连接及核心生命周期动作无法通过快照撤销。
- Android HTTP 依赖运行中的 VPN 核心，不能远程启动自身。远程停机还需本机开启 `allowRemoteStop`。Desktop 的本地 stdio 和 CLI 受本地 Agent 权限控制。Android 测速会排队，Desktop 等待结果。
- 列表参数 `offset` 从零开始，节点、分组、策略组、规则、规则集默认每页 50 条，最多 200 条。历史流量读取已持久化的今天、最近 7 天或最近 30 天，最多 50 条。应用维度在 Android 取包名，在 Desktop 取应用标签。节点维度返回收发字节数。
- 指定出站支持 `node:42`、`pg:demo` 和 `direct`，需已在当前运行配置中编译。未指定时走当前主出口。HTTP 探测默认 HEAD，允许 GET，跟随最多三次重定向，超时上限 8 秒。每次连接都先校验解析结果，再使用 IP 拨号。出口风险信息取自现有 IPQuery 服务，缺少证据时返回 UNKNOWN。
- 规则匹配沿用平台语义。Desktop 支持进程名及路径，Android 使用包名。修改匹配条件时一起传入 `matchType` 和 `value`。更新策略组时传入 ID 以保留未指定字段。覆写默认逐字段更新，`replace` 只重置普通字段。显式写入或清空 `jsonMergePatch` 需要 Admin。
- 订阅使用 `NODES_ONLY` 或 `FULL_CONFIG`，自动更新周期为 1 至 720 小时。文本导入只提取节点，传 `groupId` 追加到手动分组，也可以用 `groupName` 新建。链路按 `hops` 顺序编译。空字符串清除前置代理或分组的路由绑定。

## `hacbox_status`

| Action | Desktop CLI / stdio | Desktop HTTP | Android HTTP | 权限 | dryRun | 快照回滚 | 参数 |
|---|---|---|---|---|---|---|---|
| `status` | `status` ✓ | ✓ | ✓ | Read | — | — | — |

## `hacbox_nodes`

| Action | Desktop CLI / stdio | Desktop HTTP | Android HTTP | 权限 | dryRun | 快照回滚 | 参数 |
|---|---|---|---|---|---|---|---|
| `subscription-add` | `subscription add` ✓ | ✓ | ✓ | Admin | 是 | 是 | `name url importMode [userAgent autoUpdate intervalHours]` |
| `import-text` | `node import-text` ✓ | ✓ | ✓ | Admin | 是 | 是 | `text [groupId groupName]` |
| `group-create` | `group create` ✓ | ✓ | ✓ | Admin | 是 | 是 | `name` |
| `group-delete` | `group delete` ✓ | ✓ | ✓ | Admin | 是 | 是 | `groupId` |
| `node-delete` | `node delete` ✓ | ✓ | ✓ | Control | 是 | 是 | `id` |
| `remove-failed` | `node remove-failed` ✓ | ✓ | ✓ | Control | 是 | 是 | `groupId` |
| `deduplicate` | `node deduplicate` ✓ | ✓ | ✓ | Control | 是 | 是 | `groupId` |
| `chain-save` | `node chain-save` ✓ | ✓ | ✓ | Control | 是 | 是 | `name groupId hops [id]` |
| `detour-set` | `node detour-set` ✓ | ✓ | ✓ | Control | 是 | 是 | `id detour` |
| `policy-save` | `policy save` ✓ | ✓ | ✓ | Control | 是 | 是 | `tag [id type includeAllNodes sourceGroupIds memberRefs includeRegex excludeRegex urlTestIntervalSec hidden originGroupId]` |
| `policy-delete` | `policy delete` ✓ | ✓ | ✓ | Control | 是 | 是 | `id` |
| `list` | `node list` ✓ | ✓ | ✓ | Read | — | — | `[group search offset limit]` |
| `group-list` | `group list` ✓ | ✓ | ✓ | Read | — | — | `[offset limit]` |
| `policy-list` | `policy list` ✓ | ✓ | ✓ | Read | — | — | `[offset limit]` |
| `select` | `node select` ✓ | ✓ | ✓ | Control | 是 | 是 | `id` |
| `test` | `node test` ✓ | ✓ | ✓ | Control | 是 | 否 | `[id group]` |
| `policy-select` | `policy select` ✓ | ✓ | ✓ | Control | 是 | 是 | `group target` |
| `policy-test` | `policy test` ✓ | ✓ | ✓ | Control | 是 | 否 | `group` |
| `subscription-refresh` | `subscription refresh` ✓ | ✓ | ✓ | Admin | 是 | 是 | `groupId` |
| `subscription-refresh-all` | `subscription refresh-all` ✓ | ✓ | ✓ | Admin | 是 | 是 | — |

## `hacbox_routing`

| Action | Desktop CLI / stdio | Desktop HTTP | Android HTTP | 权限 | dryRun | 快照回滚 | 参数 |
|---|---|---|---|---|---|---|---|
| `rule-edit` | `rule edit` ✓ | ✓ | ✓ | Control | 是 | 是 | `id [name matchType value outbound enabled]` |
| `profile-create` | `routing profile-create` ✓ | ✓ | ✓ | Control | 是 | 是 | `name [defaultOutbound]` |
| `profile-delete` | `routing profile-delete` ✓ | ✓ | ✓ | Control | 是 | 是 | `profile` |
| `profile-bind` | `routing profile-bind` ✓ | ✓ | ✓ | Control | 是 | 是 | `groupId profile` |
| `ruleset-add` | `ruleset add` ✓ | ✓ | ✓ | Admin | 是 | 是 | `tag name url format` |
| `ruleset-delete` | `ruleset delete` ✓ | ✓ | ✓ | Admin | 是 | 是 | `tag` |
| `list` | `rule list` ✓ | ✓ | ✓ | Read | — | — | `[profile offset limit]` |
| `explain` | `route explain` ✓ | ✓ | ✓ | Read | — | — | `[host ip port protocol process]` |
| `profile-select` | `routing profile-select` ✓ | ✓ | ✓ | Control | 是 | 是 | `profile` |
| `add` | `rule add` ✓ | ✓ | ✓ | Control | 是 | 是 | `matchType value outbound [name]` |
| `remove` | `rule remove` ✓ | ✓ | ✓ | Control | 是 | 是 | `id` |
| `toggle` | `rule toggle` ✓ | ✓ | ✓ | Control | 是 | 是 | `id enabled` |
| `move` | `rule move` ✓ | ✓ | ✓ | Control | 是 | 是 | `id position` |
| `ruleset-list` | `ruleset list` ✓ | ✓ | ✓ | Read | — | — | `[offset limit]` |
| `ruleset-update` | `ruleset update` ✓ | ✓ | ✓ | Admin | 是 | 是 | `tag` |
| `ruleset-update-all` | `ruleset update-all` ✓ | ✓ | ✓ | Admin | 是 | 是 | — |

## `hacbox_proxy_control`

| Action | Desktop CLI / stdio | Desktop HTTP | Android HTTP | 权限 | dryRun | 快照回滚 | 参数 |
|---|---|---|---|---|---|---|---|
| `start` | `core start` ✓ | ✓ | 不支持 | Control | 是 | 否 | — |
| `stop` | `core stop` ✓ | ✓ | ✓ | Admin | 是 | 否 | — |
| `reload` | `core reload` ✓ | ✓ | ✓ | Control | 是 | 否 | — |
| `reset-network` | `core reset-network` ✓ | ✓ | ✓ | Control | 是 | 否 | — |
| `mode-get` | `mode get` ✓ | ✓ | ✓ | Read | — | — | — |
| `mode-set` | `mode set` ✓ | ✓ | ✓ | Control | 是 | 是 | `mode` |

## `hacbox_app_proxy`

| Action | Desktop CLI / stdio | Desktop HTTP | Android HTTP | 权限 | dryRun | 快照回滚 | 参数 |
|---|---|---|---|---|---|---|---|
| `list` | `app-proxy list` ✓ | ✓ | ✓ | Read | — | — | — |
| `installed` | `app-proxy installed` ✓ | ✓ | ✓ | Read | — | — | `keyword [offset limit]` |
| `add` | `app-proxy add` ✓ | ✓ | ✓ | Control | 是 | 是 | `app [mode]` |
| `remove` | `app-proxy remove` ✓ | ✓ | ✓ | Control | 是 | 是 | `app [mode]` |
| `mode-set` | `app-proxy mode-set` ✓ | ✓ | ✓ | Control | 是 | 是 | `mode` |

## `hacbox_diagnostics`

| Action | Desktop CLI / stdio | Desktop HTTP | Android HTTP | 权限 | dryRun | 快照回滚 | 参数 |
|---|---|---|---|---|---|---|---|
| `logs` | `diag logs` ✓ | ✓ | ✓ | Read | — | — | `[level limit]` |
| `connections` | `diag connections` ✓ | ✓ | ✓ | Read | — | — | `[limit]` |
| `recent-connections` | `diag recent` ✓ | ✓ | ✓ | Read | — | — | `[limit failuresOnly]` |
| `dns-lookup` | `diag dns` ✓ | ✓ | ✓ | Read | — | — | `domain [server]` |
| `udp-test` | `diag udp` ✓ | ✓ | ✓ | Read | — | — | `[outbound]` |
| `http-probe` | `diag http-probe` ✓ | ✓ | ✓ | Read | — | — | `url [outbound method]` |
| `traffic-stats` | `diag traffic-stats` ✓ | ✓ | ✓ | Read | — | — | `period [tab limit]` |
| `close-all-conns` | `diag close-all-conns` ✓ | ✓ | ✓ | Control | 是 | 否 | — |
| `egress` | `diag egress` ✓ | ✓ | ✓ | Read | — | — | `[outbound]` |
| `traffic` | `diag traffic` ✓ | ✓ | ✓ | Read | — | — | — |
| `close-conn` | `diag close-conn` ✓ | ✓ | ✓ | Control | 是 | 否 | `id` |

## `hacbox_tailscale`

| Action | Desktop CLI / stdio | Desktop HTTP | Android HTTP | 权限 | dryRun | 快照回滚 | 参数 |
|---|---|---|---|---|---|---|---|
| `status` | `tailscale status` ✓ | ✓ | ✓ | Read | — | — | — |
| `ping` | `tailscale ping` ✓ | ✓ | ✓ | Read | — | — | `peer` |
| `exit-node-set` | `tailscale exit-node-set` ✓ | ✓ | ✓ | Control | 是 | 仅 Android | `id` |

## `hacbox_override`

| Action | Desktop CLI / stdio | Desktop HTTP | Android HTTP | 权限 | dryRun | 快照回滚 | 参数 |
|---|---|---|---|---|---|---|---|
| `get` | `override get` ✓ | ✓ | ✓ | Read | — | — | — |
| `preview` | `override preview` ✓ | ✓ | ✓ | Read | — | — | — |
| `set` | `override set` ✓ | ✓ | ✓ | Control / Admin¹ | 是 | 是 | `[enabled prependRules appendRules hosts appendNodeGroups directDns remoteDns jsonMergePatch replace]` |

## `hacbox_settings`

| Action | Desktop CLI / stdio | Desktop HTTP | Android HTTP | 权限 | dryRun | 快照回滚 | 参数 |
|---|---|---|---|---|---|---|---|
| `get` | `settings get` ✓ | ✓ | ✓ | Read | — | — | — |
| `set` | `settings set` ✓ | ✓ | ✓ | Control | 是 | 是 | `settings` |

## `hacbox_rollback`

| Action | Desktop CLI / stdio | Desktop HTTP | Android HTTP | 权限 | dryRun | 快照回滚 | 参数 |
|---|---|---|---|---|---|---|---|
| `audit` | `audit` ✓ | ✓ | ✓ | Read | — | — | `[limit]` |
| `list` | `rollback list` ✓ | ✓ | ✓ | Read | — | — | `[limit]` |
| `apply` | `rollback apply` ✓ | ✓ | ✓ | Control | 是 | 是 | `[snapshotId]` |

¹ 由是否显式传入原始合并补丁决定。
