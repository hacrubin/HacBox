//! Local and remote agent access and their shared audit history.

#[path = "agent/remote.rs"]
mod remote;

use hacbox_core_client::AgentPermission;
use hacbox_ui::{
    HacGlyph, HacTheme, Placement, PrismButtonSize, PrismButtonVariant, PrismSelectOption,
    PrismSettingRowSpec, UiStrings, format_timestamp_datetime, hac_icon, hairline_divider_inset,
    prism_group_label, prism_grouped_card, prism_inset_subcard_rows, prism_pill_button,
    prism_select_on_block, prism_setting_row, prism_setting_row_static, prism_switch_row,
    prism_switch_row_detached, tiny_tag_pill,
};
use rune::{Cursor, El, Tx, col, el, row, text};

use super::modals::prism_modal_sheet;
use super::settings::save_single_field;
use crate::app_state::{ActiveModal, AgentAudit, HacAppState};
use crate::commands::AppCommand;

fn cli_command() -> (String, Vec<&'static str>) {
    // AppImage mounts are temporary. Keep the launcher path in saved MCP configs.
    if cfg!(target_os = "linux")
        && let Ok(image) = std::env::var("APPIMAGE")
        && std::path::Path::new(&image).is_absolute()
    {
        return (image, vec!["--cli"]);
    }
    if let Ok(exe) = std::env::current_exe() {
        let cli = exe.with_file_name(format!("hacbox-cli{}", std::env::consts::EXE_SUFFIX));
        if cli.is_file() {
            return (cli.to_string_lossy().into_owned(), Vec::new());
        }
    }
    ("hacbox-cli".into(), Vec::new())
}

fn mcp_config(st: &HacAppState) -> String {
    let (command, prefix) = cli_command();
    let mut args: Vec<&str> = prefix;
    if st.launch.data_dir_override.is_some() {
        args.extend(["--data-dir", &st.data_dir]);
    }
    args.push("mcp");
    serde_json::json!({"mcpServers":{"hacbox":{"command":command,"args":args}}}).to_string()
}

// Use the same command line in PowerShell, cmd.exe and Git Bash. Keep the
// path literal across both the outer shell and the PowerShell invocation.
#[cfg(any(windows, test))]
fn windows_skill_command(path: &str) -> String {
    let mut literal = String::new();
    for c in path.chars() {
        match c {
            '\'' => literal.push_str("''"),
            '$' | '%' | '!' | '`' | '"' => {
                literal.push_str(&format!("'+[char]{}+'", c as u32));
            }
            '\\' => literal.push('/'),
            _ => literal.push(c),
        }
    }
    format!(r#"powershell.exe -NoProfile -Command "& ('{literal}') skill print""#)
}

fn skill_command() -> String {
    let (path, mut args) = cli_command();
    #[cfg(windows)]
    if path != "hacbox-cli" {
        return windows_skill_command(&path);
    }
    let exe = if path == "hacbox-cli" {
        path
    } else {
        format!("'{}'", path.replace('\'', "'\\''"))
    };
    args.extend(["skill", "print"]);
    format!("{exe} {}", args.join(" "))
}

#[test]
fn cli_guide_keeps_shell_metacharacters_literal() {
    let command = windows_skill_command(r"Tool's folder\$test%!`\hacbox-cli.exe");
    assert!(command.starts_with("powershell.exe -NoProfile -Command "));
    assert!(command.contains("Tool''s folder/"));
    assert!(!command.contains(['%', '$', '!', '`']));
    assert!(command.ends_with("hacbox-cli.exe') skill print\""));
}

fn permission_value(permission: AgentPermission) -> &'static str {
    match permission {
        AgentPermission::Readonly => "readonly",
        AgentPermission::Control => "control",
        AgentPermission::Admin => "admin",
    }
}

fn permission_from_value(value: &str) -> AgentPermission {
    match value {
        "control" => AgentPermission::Control,
        "admin" => AgentPermission::Admin,
        _ => AgentPermission::Readonly,
    }
}

pub(super) fn view_group(
    state: &HacAppState,
    theme: &HacTheme,
    s: &'static UiStrings,
    layer: &mut Vec<El>,
) -> El {
    let t = &theme.tokens;
    let config = &state.settings.agent_control;
    let status = &state.agent_status;
    let enabled = config.enabled;
    let ready = enabled && status.enabled && status.ready;
    let live_subtitle = if ready {
        if status.connections > 0 {
            Some(s.agent_active_sessions(status.connections))
        } else {
            Some(s.agent_ready.to_string())
        }
    } else if enabled {
        Some(s.agent_waiting.to_string())
    } else {
        None
    };

    let mut card_rows: Vec<El> = vec![
        prism_switch_row_detached(
            theme,
            "settings-agent-enable",
            Some(HacGlyph::Logs),
            s.agent_enable,
            live_subtitle.as_deref(),
            enabled,
            false,
            enabled,
            |st: &mut HacAppState| {
                st.settings.agent_control.enabled = !st.settings.agent_control.enabled;
                st.agent_status = Default::default();
                save_single_field(st, "agentControl.enabled", false);
            },
        )
        .help(s.agent_collapsed_hint),
    ];

    if enabled {
        let perm_opts = [
            PrismSelectOption::new("readonly", s.agent_readonly),
            PrismSelectOption::new("control", s.agent_control),
            PrismSelectOption::new("admin", s.agent_admin),
        ];
        let perm_tip = match config.permission {
            AgentPermission::Readonly => s.agent_readonly_desc,
            AgentPermission::Control => s.agent_control_desc,
            AgentPermission::Admin => s.agent_risk,
        };
        let mut perm_trailing = row().center_y().gap(8.0);
        if config.permission == AgentPermission::Admin {
            perm_trailing = perm_trailing.child(
                tiny_tag_pill(theme, s.agent_admin_tag, Some(t.amber)).key("agent-admin-warning"),
            );
        }
        perm_trailing = perm_trailing.child(prism_select_on_block(
            theme,
            "settings-agent-permission",
            s.agent_permission_label,
            &perm_opts,
            permission_value(config.permission),
            state.is_popover_open("settings-agent-permission"),
            Placement::BottomEnd,
            |st: &mut HacAppState| st.toggle_popover("settings-agent-permission"),
            |st: &mut HacAppState, v: &str| {
                let next = permission_from_value(v);
                if st.settings.agent_control.permission != next {
                    st.settings.agent_control.permission = next;
                    save_single_field(st, "agentControl.permission", false);
                }
            },
            |st: &mut HacAppState| st.close_popover(),
            layer,
        ));
        let perm_row = prism_setting_row_static(
            theme,
            &PrismSettingRowSpec::new("agent-permission-row", s.agent_permission_label)
                .show_chevron(false),
            Some(perm_trailing),
        )
        .help(perm_tip);

        let connect_row = prism_setting_row_static(
            theme,
            &PrismSettingRowSpec::new("agent-connect-row", s.agent_connect_label)
                .show_chevron(false),
            Some(
                row()
                    .key("agent-copy-shortcuts")
                    .center_y()
                    .gap(6.0)
                    .child(prism_pill_button(
                        theme,
                        "agent-copy-mcp",
                        s.agent_copy_mcp,
                        Some(HacGlyph::Copy),
                        PrismButtonVariant::Secondary,
                        PrismButtonSize::Sm,
                        false,
                        |st: &mut HacAppState, tx: &mut Tx| {
                            st.copy_text_with_toast(tx, mcp_config(st))
                        },
                    ))
                    .child(prism_pill_button(
                        theme,
                        "agent-copy-cli",
                        s.agent_copy_cli,
                        Some(HacGlyph::Code),
                        PrismButtonVariant::Secondary,
                        PrismButtonSize::Sm,
                        false,
                        |st: &mut HacAppState, tx: &mut Tx| {
                            st.copy_text_with_toast(tx, skill_command())
                        },
                    )),
            ),
        )
        .help(s.agent_connect_hint);

        let headless_row = prism_switch_row(
            theme,
            "settings-agent-headless",
            None,
            s.agent_headless,
            None,
            config.allow_headless_start,
            false,
            |st: &mut HacAppState| {
                let cfg = &mut st.settings.agent_control;
                cfg.allow_headless_start = !cfg.allow_headless_start;
                save_single_field(st, "agentControl.allowHeadlessStart", false);
            },
        )
        .help(s.agent_headless_hint);

        let rotate_row = prism_setting_row_static(
            theme,
            &PrismSettingRowSpec::new("agent-rotate-row", s.agent_rotate_label).show_chevron(false),
            Some(prism_pill_button(
                theme,
                "agent-rotate",
                s.agent_rotate,
                Some(HacGlyph::Key),
                PrismButtonVariant::Secondary,
                PrismButtonSize::Sm,
                !ready,
                |st: &mut HacAppState| st.dispatch(AppCommand::RotateAgentToken),
            )),
        )
        .help(s.agent_rotate_hint);

        card_rows.push(
            prism_inset_subcard_rows(theme, vec![perm_row, connect_row, headless_row, rotate_row])
                .key("settings-agent-subcard"),
        );
    }

    card_rows.push(hairline_divider_inset(
        theme,
        if enabled { 18.0 } else { 52.0 },
        18.0,
    ));

    remote::append_rows(state, theme, s, layer, &mut card_rows);

    card_rows.push(hairline_divider_inset(
        theme,
        if state.remote_mcp_expanded {
            18.0
        } else {
            52.0
        },
        18.0,
    ));

    card_rows.push(
        prism_switch_row(
            theme,
            "settings-agent-notify",
            Some(HacGlyph::Bell),
            s.agent_notify,
            None,
            config.notify_gui_on_write,
            false,
            |st: &mut HacAppState| {
                let cfg = &mut st.settings.agent_control;
                cfg.notify_gui_on_write = !cfg.notify_gui_on_write;
                save_single_field(st, "agentControl.notifyGuiOnWrite", false);
            },
        )
        .help(s.agent_notify_hint),
    );
    card_rows.push(hairline_divider_inset(theme, 52.0, 18.0));
    card_rows.push(
        prism_setting_row(
            theme,
            &PrismSettingRowSpec::new("agent-open-audit", s.agent_audit)
                .glyph(HacGlyph::Clipboard)
                .show_chevron(true),
            None,
            |st: &mut HacAppState| st.open_agent_audit(),
        )
        .help(s.agent_audit_hint),
    );

    let help_btn = el()
        .key("agent-help-btn")
        .role("button")
        .label(s.agent_help_tip)
        .help(s.agent_help_tip)
        .focusable(true)
        .cursor(Cursor::Pointer)
        .size(22.0, 22.0)
        .radius(11.0)
        .hover_fill(t.hover)
        .press_fill(t.pressed)
        .center()
        .on_press(|st: &mut HacAppState| st.open_agent_help())
        .child(hac_icon(HacGlyph::Help, 13.5, t.text_faint, false));

    let header = row()
        .w_full()
        .center_y()
        .justify_between()
        .pr(6.0)
        .child(prism_group_label(theme, s.agent_title))
        .child(help_btn);

    col()
        .w_full()
        .key("settings-sec-agent")
        .child(header)
        .child(prism_grouped_card(theme, false, card_rows))
}

pub(super) fn view_help(theme: &HacTheme, s: &'static UiStrings, layer: &mut Vec<El>) {
    let t = &theme.tokens;
    let item = |title: &'static str, desc: &'static str, warn: bool| {
        col()
            .w_full()
            .gap(3.0)
            .child(text(title).font(theme.ty.body_medium).color(if warn {
                t.amber
            } else {
                t.text
            }))
            .child(
                text(desc)
                    .font(theme.ty.caption)
                    .color(t.text_muted)
                    .wrap()
                    .w_full(),
            )
    };

    let perms_box = col()
        .w_full()
        .px(14.0)
        .py(14.0)
        .gap(10.0)
        .radius(16.0)
        .continuous_corners()
        .fill(t.block)
        .child(item(s.agent_readonly, s.agent_readonly_desc, false))
        .child(item(s.agent_control, s.agent_control_desc, false))
        .child(item(s.agent_admin, s.agent_risk, true));

    let opts_box = col()
        .w_full()
        .px(14.0)
        .py(14.0)
        .gap(10.0)
        .radius(16.0)
        .continuous_corners()
        .fill(t.block)
        .child(item(s.agent_enable, s.agent_collapsed_hint, false))
        .child(item(s.mcp_title, s.mcp_permission_hint, false))
        .child(item(s.agent_connect_label, s.agent_connect_hint, false))
        .child(item(s.agent_headless, s.agent_headless_hint, false))
        .child(item(s.agent_notify, s.agent_notify_hint, false))
        .child(item(s.agent_rotate_label, s.agent_rotate_hint, false))
        .child(item(s.mcp_funnel, s.mcp_funnel_warning, true));

    let body = vec![
        text(s.agent_collapsed_hint)
            .font(theme.ty.body)
            .color(t.text_muted)
            .wrap()
            .w_full(),
        perms_box,
        opts_box,
    ];
    let footer = vec![prism_pill_button(
        theme,
        "agent-help-close",
        s.done,
        None,
        PrismButtonVariant::Primary,
        PrismButtonSize::Md,
        false,
        |st: &mut HacAppState| st.close_modal(),
    )];
    prism_modal_sheet(
        theme,
        "modal-agent-help",
        s.agent_help_title,
        None,
        460.0,
        Some(560.0),
        body,
        footer,
        layer,
    );
}

pub(super) fn view_audit(
    audit: &AgentAudit,
    theme: &HacTheme,
    s: &'static UiStrings,
    layer: &mut Vec<El>,
) {
    let message = |label: &'static str| {
        text(label)
            .font(theme.ty.body_medium)
            .color(theme.tokens.text_muted)
    };
    let body = match audit {
        AgentAudit::Loading => vec![message(s.agent_audit_loading)],
        AgentAudit::Failed => vec![message(s.agent_audit_failed)],
        AgentAudit::Ready { entries, .. } if entries.is_empty() => {
            vec![message(s.agent_audit_empty)]
        }
        AgentAudit::Ready { entries, restoring } => entries
            .iter()
            .map(|action| {
                let details = col()
                    .grow(1.0)
                    .shrink()
                    .min_w(0.0)
                    .gap(4.0)
                    .child(
                        text(s.agent_action(&action.method))
                            .font(theme.ty.body_medium)
                            .color(theme.tokens.text),
                    )
                    .child(
                        text(format_timestamp_datetime(action.timestamp_ms))
                            .font(theme.ty.caption_medium)
                            .color(theme.tokens.text_muted),
                    );
                let mut line = row()
                    .key(format!("agent-action-{}", action.id))
                    .w_full()
                    .center_y()
                    .gap(12.0)
                    .child(details);
                if action.can_undo && !action.snapshot_id.is_empty() {
                    let snapshot_id = action.snapshot_id.clone();
                    line = line.child(prism_pill_button(
                        theme,
                        format!("agent-undo-{}", action.id),
                        s.agent_rollback,
                        Some(HacGlyph::Reset),
                        PrismButtonVariant::Ghost,
                        PrismButtonSize::Sm,
                        *restoring,
                        move |st: &mut HacAppState| {
                            if let ActiveModal::AgentAudit(AgentAudit::Ready { restoring, .. }) =
                                &mut st.modal
                                && !*restoring
                            {
                                *restoring = true;
                                st.dispatch(AppCommand::RollbackAgentAction(snapshot_id.clone()));
                            }
                        },
                    ));
                }
                line
            })
            .collect(),
    };
    let refresh = prism_pill_button(
        theme,
        "agent-audit-refresh",
        s.refresh,
        Some(HacGlyph::Sync),
        PrismButtonVariant::Ghost,
        PrismButtonSize::Sm,
        matches!(
            audit,
            AgentAudit::Loading
                | AgentAudit::Ready {
                    restoring: true,
                    ..
                }
        ),
        |st: &mut HacAppState| st.open_agent_audit(),
    );
    let close = prism_pill_button(
        theme,
        "agent-audit-close",
        s.close,
        None,
        PrismButtonVariant::Primary,
        PrismButtonSize::Sm,
        false,
        |st: &mut HacAppState| st.close_modal(),
    );
    prism_modal_sheet(
        theme,
        "modal-agent-audit",
        s.agent_audit_title,
        Some(s.agent_audit_hint),
        520.0,
        Some(560.0),
        body,
        vec![refresh, close],
        layer,
    );
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::app_state::LaunchOptions;
    use crate::commands::CommandBus;

    #[test]
    fn clipboard_uses_cli_and_preserves_explicit_data_dir_without_credentials() {
        let path = "isolated data";
        let state = HacAppState::new(
            CommandBus::new(std::sync::mpsc::channel().0),
            LaunchOptions::parse_args(["--data-dir", path]),
            String::new(),
            path.into(),
        );
        let config: serde_json::Value = serde_json::from_str(&mcp_config(&state)).unwrap();
        let (command, mut prefix) = cli_command();
        prefix.extend(["--data-dir", path, "mcp"]);
        assert_eq!(
            config,
            serde_json::json!({"mcpServers":{"hacbox":{"command":command,"args":prefix}}}),
        );
        assert!(skill_command().ends_with("skill print"));
    }
}
