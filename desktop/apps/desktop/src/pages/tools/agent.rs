//! Local agent controls and the corresponding audit history.

use hacbox_core_client::AgentPermission;
use hacbox_ui::{
    AlertTone, HacGlyph, HacTheme, PrismButtonSize, PrismButtonVariant, PrismSettingRowSpec,
    SegmentOption, UiStrings, format_timestamp_datetime, hairline_divider_inset,
    inline_alert_banner, prism_group_label, prism_grouped_card, prism_pill_button,
    prism_segmented_control, prism_setting_row, prism_switch_row,
};
use rune::{El, Tx, col, row, text};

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

pub(super) fn view_group(state: &HacAppState, theme: &HacTheme, s: &'static UiStrings) -> El {
    let config = &state.settings.agent_control;
    let status = &state.agent_status;
    let ready = config.enabled && status.enabled && status.ready;
    let subtitle = if ready {
        format!(
            "{} · {} {}",
            s.agent_ready, s.active_connections, status.connections
        )
    } else if config.enabled {
        s.agent_waiting.into()
    } else {
        s.off_label.into()
    };
    let enable = prism_switch_row(
        theme,
        "settings-agent-enable",
        Some(HacGlyph::Code),
        s.agent_enable,
        Some(&subtitle),
        config.enabled,
        false,
        |st: &mut HacAppState| {
            st.settings.agent_control.enabled = !st.settings.agent_control.enabled;
            st.agent_status = Default::default();
            save_single_field(st, "agentControl.enabled", false);
        },
    );
    let permissions = [
        AgentPermission::Readonly,
        AgentPermission::Control,
        AgentPermission::Admin,
    ];
    let selected = permissions
        .iter()
        .position(|p| *p == config.permission)
        .unwrap_or_default();
    let mut controls = col()
        .w_full()
        .px(16.0)
        .pb(12.0)
        .gap(10.0)
        .child(prism_segmented_control(
            theme,
            "settings-agent-permission",
            &[
                SegmentOption::new(s.agent_readonly),
                SegmentOption::new(s.agent_control),
                SegmentOption::new(s.agent_admin),
            ],
            selected,
            true,
            move |st: &mut HacAppState, idx| {
                if st.settings.agent_control.permission != permissions[idx] {
                    st.settings.agent_control.permission = permissions[idx];
                    save_single_field(st, "agentControl.permission", false);
                }
            },
        ));
    if config.permission == AgentPermission::Admin {
        controls = controls.child(
            inline_alert_banner(theme, AlertTone::Warning, None, s.agent_risk, None)
                .key("agent-admin-warning"),
        );
    }
    controls = controls.child(
        row()
            .w_full()
            .key("agent-copy-shortcuts")
            .equal_columns(2)
            .gap(8.0)
            .child(prism_pill_button(
                theme,
                "agent-copy-mcp",
                s.agent_copy_mcp,
                Some(HacGlyph::Copy),
                PrismButtonVariant::Ghost,
                PrismButtonSize::Sm,
                false,
                |st: &mut HacAppState, tx: &mut Tx| st.copy_text_with_toast(tx, mcp_config(st)),
            ))
            .child(prism_pill_button(
                theme,
                "agent-copy-cli",
                s.agent_copy_cli,
                Some(HacGlyph::Code),
                PrismButtonVariant::Ghost,
                PrismButtonSize::Sm,
                false,
                |st: &mut HacAppState, tx: &mut Tx| st.copy_text_with_toast(tx, skill_command()),
            )),
    );
    let headless_row = prism_switch_row(
        theme,
        "settings-agent-headless",
        Some(HacGlyph::Bolt),
        s.agent_headless,
        None,
        config.allow_headless_start,
        false,
        |st: &mut HacAppState| {
            let cfg = &mut st.settings.agent_control;
            cfg.allow_headless_start = !cfg.allow_headless_start;
            save_single_field(st, "agentControl.allowHeadlessStart", false);
        },
    );
    let notify_row = prism_switch_row(
        theme,
        "settings-agent-notify",
        Some(HacGlyph::Info),
        s.agent_notify,
        None,
        config.notify_gui_on_write,
        false,
        |st: &mut HacAppState| {
            let cfg = &mut st.settings.agent_control;
            cfg.notify_gui_on_write = !cfg.notify_gui_on_write;
            save_single_field(st, "agentControl.notifyGuiOnWrite", false);
        },
    );
    let audit = prism_setting_row(
        theme,
        &PrismSettingRowSpec::new("agent-open-audit", s.agent_audit).glyph(HacGlyph::Logs),
        Some(prism_pill_button(
            theme,
            "agent-rotate",
            s.agent_rotate,
            Some(HacGlyph::Key),
            PrismButtonVariant::Ghost,
            PrismButtonSize::Sm,
            !ready,
            |st: &mut HacAppState| st.dispatch(AppCommand::RotateAgentToken),
        )),
        |st: &mut HacAppState| st.open_agent_audit(),
    );
    col()
        .w_full()
        .key("settings-sec-agent")
        .child(prism_group_label(theme, s.agent_title))
        .child(prism_grouped_card(
            theme,
            false,
            vec![
                enable,
                controls,
                hairline_divider_inset(theme, 52.0, 18.0),
                headless_row,
                hairline_divider_inset(theme, 52.0, 18.0),
                notify_row,
                hairline_divider_inset(theme, 52.0, 18.0),
                audit,
            ],
        ))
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
