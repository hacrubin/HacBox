//! The HTTP transports are independent of the local CLI endpoint.

use std::time::{SystemTime, UNIX_EPOCH};

use hacbox_core_client::{AgentPermission, McpListenerState, RemoteMcpStatus};
use hacbox_ui::{
    HacGlyph, HacTheme, Placement, PrismButtonSize, PrismButtonVariant, PrismSelectOption,
    PrismSettingRowSpec, UiStrings, format_timestamp_hms, hac_icon, prism_inset_subcard_rows,
    prism_pill_button, prism_select_on_block, prism_setting_row, prism_setting_row_static,
    prism_switch, prism_top_icon_button, tiny_tag_pill,
};
use rune::{El, row};

use super::{permission_from_value, permission_value};
use crate::app_state::{
    ConfirmDialogState, HacAppState, SettingsTextEditorDraft, SettingsTextTarget,
};
use crate::commands::{AppCommand, McpTransport, RemoteMcpUpdate};

pub(super) fn append_rows(
    state: &HacAppState,
    theme: &HacTheme,
    s: &'static UiStrings,
    layer: &mut Vec<El>,
    rows: &mut Vec<El>,
) {
    let t = &theme.tokens;
    let expanded = state.remote_mcp_expanded;
    let mut trailing = row().center_y().gap(6.0);
    if let Some(r) = state.remote_mcp.as_ref().filter(|r| r.enabled()) {
        let (label, color) = if r.funnel_enabled {
            (s.mcp_funnel, t.amber)
        } else if r.tailnet_enabled {
            (s.mcp_tailnet, t.primary)
        } else {
            (s.mcp_local, t.primary)
        };
        trailing = trailing.child(tiny_tag_pill(theme, label, Some(color)));
    }
    let arrow = if expanded {
        HacGlyph::ChevronDown
    } else {
        HacGlyph::ChevronRight
    };
    rows.push(prism_setting_row(
        theme,
        &PrismSettingRowSpec::new("agent-remote", s.mcp_title)
            .glyph(HacGlyph::Link)
            .detached(expanded),
        Some(trailing.child(hac_icon(arrow, 15.0, t.text_faint, false))),
        |st: &mut HacAppState| {
            st.close_popover();
            st.remote_mcp_expanded = !st.remote_mcp_expanded;
            if st.remote_mcp_expanded {
                st.dispatch(AppCommand::RefreshRemoteMcp);
            }
        },
    ));
    if !expanded {
        return;
    }

    let title = state.remote_mcp.as_ref().map_or_else(
        || s.agent_waiting.to_owned(),
        |r| s.mcp_requests(r.active_requests, r.total_requests),
    );
    let mut inner = vec![prism_setting_row_static(
        theme,
        &PrismSettingRowSpec::new("mcp-requests", &title).inset(true),
        Some(prism_top_icon_button(
            theme,
            "mcp-refresh",
            HacGlyph::Sync,
            s.refresh,
            false,
            false,
            |st: &mut HacAppState| st.dispatch(AppCommand::RefreshRemoteMcp),
        )),
    )];
    if let Some(r) = state.remote_mcp.as_ref() {
        for target in [
            McpTransport::Local,
            McpTransport::Tailnet,
            McpTransport::Funnel,
        ] {
            inner.push(transport_row(theme, s, r, target));
        }
        inner.push(permission_row(state, theme, s, r, layer));
        if r.enabled() || r.permission != AgentPermission::Readonly {
            inner.push(lease_row(theme, s, r));
        }
        if r.enabled() {
            let mut token_buttons = row()
                .center_y()
                .gap(6.0)
                .child(prism_pill_button(
                    theme,
                    "mcp-copy-token",
                    s.mcp_copy_token,
                    Some(HacGlyph::Copy),
                    PrismButtonVariant::Secondary,
                    PrismButtonSize::Sm,
                    false,
                    |st: &mut HacAppState| st.dispatch(AppCommand::CopyRemoteMcp("token")),
                ))
                .child(prism_top_icon_button(
                    theme,
                    "mcp-rotate-token",
                    HacGlyph::Key,
                    s.agent_rotate,
                    false,
                    false,
                    |st: &mut HacAppState| st.dispatch(AppCommand::RotateRemoteMcp("token")),
                ));
            if r.funnel_enabled {
                token_buttons = token_buttons.child(prism_top_icon_button(
                    theme,
                    "mcp-rotate-path",
                    HacGlyph::Link,
                    s.mcp_rotate_path,
                    false,
                    false,
                    |st: &mut HacAppState| st.dispatch(AppCommand::RotateRemoteMcp("path")),
                ));
            }
            inner.push(prism_setting_row_static(
                theme,
                &PrismSettingRowSpec::new("mcp-credentials", "Bearer Token").inset(true),
                Some(token_buttons),
            ));
        }
        if !state.settings.agent_control.enabled {
            inner.push(prism_setting_row(
                theme,
                &PrismSettingRowSpec::new("mcp-audit", s.agent_audit).inset(true),
                None,
                |st: &mut HacAppState| st.open_agent_audit(),
            ));
        }
    }
    rows.push(prism_inset_subcard_rows(theme, inner).key("agent-remote-controls"));
}

fn transport_row(
    theme: &HacTheme,
    s: &'static UiStrings,
    r: &RemoteMcpStatus,
    target: McpTransport,
) -> El {
    let (title, port, enabled, status, config_target) = match target {
        McpTransport::Local => (
            s.mcp_local,
            r.local_port,
            r.local_enabled,
            r.local_state,
            "config-local",
        ),
        McpTransport::Tailnet => (
            s.mcp_tailnet,
            r.tailnet_port,
            r.tailnet_enabled,
            r.tailnet_state,
            "config-tailnet",
        ),
        McpTransport::Funnel => (
            s.mcp_funnel,
            r.funnel_port,
            r.funnel_enabled,
            r.funnel_state,
            "config-funnel",
        ),
    };
    let name = target.name();
    let locked = target == McpTransport::Funnel && enabled;
    let unavailable = target == McpTransport::Funnel && !enabled && !r.funnel_allowed;
    let port_button = prism_pill_button(
        theme,
        format!("mcp-port-{name}"),
        port.to_string(),
        None,
        PrismButtonVariant::Ghost,
        PrismButtonSize::Sm,
        locked,
        move |st: &mut HacAppState| {
            st.open_settings_text_editor(SettingsTextEditorDraft {
                target: SettingsTextTarget::RemoteMcpPort(target),
                title: format!("{title} / {}", s.controller_port),
                value: port.to_string(),
                placeholder: port.to_string(),
                mono: true,
                error: None,
            });
        },
    )
    .help(if locked {
        s.mcp_port_locked
    } else {
        s.controller_port
    });
    let mut actions = row().center_y().gap(6.0).child(port_button);
    if enabled {
        actions = actions.child(prism_top_icon_button(
            theme,
            format!("mcp-copy-{name}"),
            HacGlyph::Copy,
            s.mcp_copy_url,
            false,
            status != McpListenerState::Ready,
            move |st: &mut HacAppState| st.dispatch(AppCommand::CopyRemoteMcp(name)),
        ));
        actions = actions.child(prism_top_icon_button(
            theme,
            format!("mcp-config-{name}"),
            HacGlyph::Code,
            s.mcp_copy_config,
            false,
            status != McpListenerState::Ready,
            move |st: &mut HacAppState| st.dispatch(AppCommand::CopyRemoteMcp(config_target)),
        ));
    }
    actions = actions.child(prism_switch(
        theme,
        format!("mcp-switch-{name}"),
        title,
        enabled,
        unavailable,
        move |st: &mut HacAppState| {
            let action = AppCommand::UpdateRemoteMcp(RemoteMcpUpdate::Enable(target, !enabled));
            if target == McpTransport::Funnel && !enabled {
                if st
                    .remote_mcp
                    .as_ref()
                    .is_some_and(|r| r.funnel_allowed && !r.funnel_enabled)
                {
                    st.open_confirm(ConfirmDialogState {
                        title: s.mcp_funnel.into(),
                        description: s.mcp_funnel_warning.into(),
                        confirm_label: s.mcp_funnel_confirm.into(),
                        destructive: false,
                        on_confirm: action,
                    });
                }
            } else {
                st.dispatch(action);
            }
        },
    ));
    let subtitle = if unavailable {
        s.mcp_wait
    } else if enabled {
        match status {
            McpListenerState::Ready => s.agent_ready,
            McpListenerState::Error => s.mcp_error,
            McpListenerState::Waiting if target != McpTransport::Local => s.mcp_wait,
            _ => s.agent_waiting,
        }
    } else {
        ""
    };
    let key = format!("mcp-row-{name}");
    let element = prism_setting_row_static(
        theme,
        &PrismSettingRowSpec::new(&key, title)
            .inset(true)
            .subtitle(subtitle),
        Some(actions),
    );
    if unavailable {
        element.help(s.mcp_funnel_requirements)
    } else {
        element
    }
}

fn permission_row(
    state: &HacAppState,
    theme: &HacTheme,
    s: &'static UiStrings,
    r: &RemoteMcpStatus,
    layer: &mut Vec<El>,
) -> El {
    const KEY: &str = "mcp-permission";
    let choices = [
        PrismSelectOption::new("readonly", s.agent_readonly),
        PrismSelectOption::new("control", s.agent_control),
        PrismSelectOption::new("admin", s.agent_admin),
    ];
    let select = prism_select_on_block(
        theme,
        KEY,
        s.mcp_permission,
        &choices,
        permission_value(r.permission),
        state.is_popover_open(KEY),
        Placement::BottomEnd,
        |st: &mut HacAppState| st.toggle_popover(KEY),
        |st: &mut HacAppState, value| {
            let level = permission_from_value(value);
            st.dispatch(AppCommand::UpdateRemoteMcp(RemoteMcpUpdate::Permission(
                level,
            )));
        },
        |st: &mut HacAppState| st.close_popover(),
        layer,
    );
    prism_setting_row_static(
        theme,
        &PrismSettingRowSpec::new("mcp-permission-row", s.mcp_permission).inset(true),
        Some(select),
    )
    .help(s.mcp_permission_hint)
}

fn lease_row(theme: &HacTheme, s: &'static UiStrings, r: &RemoteMcpStatus) -> El {
    let now = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .unwrap_or_default()
        .as_millis() as i64;
    let active = r.write_lease_until_ms > now;
    let until = s.mcp_until(&format_timestamp_hms(r.write_lease_until_ms));
    let title = if active {
        &until
    } else if r.permission != AgentPermission::Readonly {
        s.mcp_permission
    } else {
        s.mcp_lease
    };
    let mut actions = row().center_y().gap(6.0);
    if active || r.permission != AgentPermission::Readonly {
        actions = actions.child(prism_pill_button(
            theme,
            "mcp-revoke",
            s.mcp_revoke,
            None,
            PrismButtonVariant::Danger,
            PrismButtonSize::Sm,
            false,
            |st: &mut HacAppState| {
                st.dispatch(AppCommand::UpdateRemoteMcp(RemoteMcpUpdate::Lease(0)))
            },
        ));
    } else {
        for (minutes, label) in [(15, s.mcp_lease_short), (60, s.mcp_lease_long)] {
            actions = actions.child(prism_pill_button(
                theme,
                format!("mcp-lease-{minutes}"),
                label,
                None,
                PrismButtonVariant::Secondary,
                PrismButtonSize::Sm,
                false,
                move |st: &mut HacAppState| {
                    st.dispatch(AppCommand::UpdateRemoteMcp(RemoteMcpUpdate::Lease(minutes)))
                },
            ));
        }
    }
    prism_setting_row_static(
        theme,
        &PrismSettingRowSpec::new("mcp-lease", title).inset(true),
        Some(actions),
    )
    .help(s.mcp_permission_hint)
}
