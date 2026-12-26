//! Level-3 Settings & Tools modals (1:1 Electron Prism rebuild):
//! - `SettingsTextEditor` (validated numeric/URL targets)
//! - `ControllerEditor` (Clash API Host/Port/Secret/Panel + sing-box API Port/Secret + Go error parsing)
//! - `ConfigPreview`, `BackupImport`, `LinuxManualPrivilege`
//! - `CloudSyncEditor` (WebDAV w/ 坚果云/Nextcloud/Alist presets, Passphrase, Filename, RestoreConfirm)
//! - `TailscalePeerDetail` (copyable fields + live Ping test)
//! - `TrafficFilter` (presets + KB/MB/GB threshold)

use std::path::PathBuf;

use hacbox_ui::{
    AlertTone, HacGlyph, HacTheme, PrismButtonSize, PrismButtonVariant, PrismSettingRowSpec,
    ResolvedLocale, SegmentOption, TextFieldSpec, ToastTone, UiStrings, chip_row, filter_chip,
    format_timestamp_datetime, format_unix_seconds_datetime, hac_icon, hairline_divider_inset,
    inline_alert_banner, labeled_password_input, labeled_text_input, labeled_textarea,
    prism_modal_form_group, prism_pill_button, prism_segmented_control, prism_setting_row,
    prism_setting_row_static, prism_switch, prism_switch_row, prism_top_icon_button, tiny_tag_pill,
};
use rune::{Cursor, El, FileDialogOptions, ScrollSpec, Tx, col, el, row, spacer, text};

use super::super::services::{
    build_sync_module_status_pill, sync_module_meta, sync_platform_label,
};
use super::super::settings::generate_controller_secret_32;
use super::prism_modal_sheet;
use crate::app_state::{
    ALL_SYNC_MODULES, ActiveModal, CloudSyncEditorKind, ConfigPreviewDraft, ControllerEditorDraft,
    ControllerEditorKind, HacAppState, SettingsTextEditorDraft, SettingsTextTarget,
};
use crate::commands::{AppCommand, McpTransport, RemoteMcpUpdate};

fn is_loopback_host(host: &str) -> bool {
    let h = host
        .trim()
        .trim_start_matches('[')
        .trim_end_matches(']')
        .to_ascii_lowercase();
    h.is_empty() || h == "127.0.0.1" || h == "localhost" || h == "::1"
}

fn is_valid_controller_secret(secret: &str) -> bool {
    let len = secret.len();
    if !(8..=128).contains(&len) {
        return false;
    }
    secret.bytes().all(|b| (0x21..=0x7E).contains(&b))
}

fn format_controller_backend_error(raw: &str, locale: ResolvedLocale) -> String {
    let trimmed = raw.trim();
    if let Some(rest) = trimmed.strip_prefix("controller_port_busy:") {
        let mut parts = rest.splitn(2, ':');
        let kind = parts.next().unwrap_or("API");
        let port = parts.next().unwrap_or("");
        return match locale {
            ResolvedLocale::En => {
                format!("Port {port} ({kind}) is already in use by another process.")
            }
            ResolvedLocale::ZhTw => {
                format!("連接埠 {port}（{kind}）已被其他程式佔用，請更換連接埠。")
            }
            ResolvedLocale::ZhCn => format!("端口 {port}（{kind}）已被其他程序占用，请更换端口。"),
        };
    }
    if let Some(rest) = trimmed.strip_prefix("controller_host_unavailable:") {
        let mut parts = rest.splitn(2, ':');
        let kind = parts.next().unwrap_or("API");
        let host = parts.next().unwrap_or("");
        return match locale {
            ResolvedLocale::En => {
                format!("Listen host {host} ({kind}) is unavailable on this machine.")
            }
            ResolvedLocale::ZhTw => {
                format!("監聽位址 {host}（{kind}）無法在本機綁定，請檢查網卡位址。")
            }
            ResolvedLocale::ZhCn => {
                format!("监听地址 {host}（{kind}）无法在本机绑定，请检查网卡地址。")
            }
        };
    }
    trimmed.to_string()
}

fn format_host_port_addr(host: &str, port: &str) -> String {
    let h = if host.trim().is_empty() {
        "127.0.0.1"
    } else {
        host.trim()
    };
    let p = port.trim();
    if h.contains(':') && !h.starts_with('[') {
        format!("[{h}]:{p}")
    } else {
        format!("{h}:{p}")
    }
}

fn validate_panel_url(
    raw: &str,
    clash_host: &str,
    clash_port: u16,
    locale: ResolvedLocale,
) -> Result<(), String> {
    let trimmed = raw.trim();
    if trimmed.is_empty() {
        return Ok(());
    }
    let is_https = trimmed.starts_with("https://");
    let is_http = trimmed.starts_with("http://");
    if !is_https && !is_http {
        return Err(if locale == ResolvedLocale::En {
            "Panel URL must start with https:// (or http:// for localhost).".to_string()
        } else {
            "面板地址必须以 https:// 开头（本地地址支持 http://）。".to_string()
        });
    }
    let after_scheme = trimmed
        .strip_prefix("https://")
        .or_else(|| trimmed.strip_prefix("http://"))
        .unwrap_or("");
    let authority = after_scheme.split('/').next().unwrap_or("");
    if authority.is_empty() {
        return Err(if locale == ResolvedLocale::En {
            "Invalid panel URL.".to_string()
        } else {
            "面板地址格式无效。".to_string()
        });
    }
    let (host_part, port_part) = if let Some(rest) = authority.strip_prefix('[') {
        if let Some(idx) = rest.find(']') {
            let h = &rest[..idx];
            let p = rest[idx + 1..].strip_prefix(':');
            (h, p)
        } else {
            (authority, None)
        }
    } else if let Some((h, p)) = authority.rsplit_once(':') {
        (h, Some(p))
    } else {
        (authority, None)
    };

    if is_http && !is_loopback_host(host_part) {
        return Err(if locale == ResolvedLocale::En {
            "Non-loopback panel URLs must use https://.".to_string()
        } else {
            "非本机面板地址必须使用 https:// 协议。".to_string()
        });
    }
    let url_port: u16 = port_part
        .and_then(|p| p.parse::<u16>().ok())
        .unwrap_or(if is_https { 443 } else { 80 });
    let norm_clash_host = if clash_host.trim().is_empty() {
        "127.0.0.1"
    } else {
        clash_host.trim()
    };
    if url_port == clash_port
        && (host_part.eq_ignore_ascii_case(norm_clash_host)
            || (is_loopback_host(host_part) && is_loopback_host(norm_clash_host)))
    {
        return Err(if locale == ResolvedLocale::En {
            "Panel URL cannot point to the Clash API address itself.".to_string()
        } else {
            "面板地址不能指向 Clash API 自身端口。".to_string()
        });
    }
    Ok(())
}

// ---------------------------------------------------------------------------
// 1. SettingsTextEditor (448pt validated single-field editor)
// ---------------------------------------------------------------------------

pub(super) fn view_settings_text_editor_modal(
    state: &HacAppState,
    draft: &SettingsTextEditorDraft,
    theme: &HacTheme,
    s: &'static UiStrings,
    layer: &mut Vec<El>,
) {
    let mut spec = TextFieldSpec::new("modal-settings-text-input", &draft.title)
        .placeholder(&draft.placeholder);
    if draft.mono {
        spec = spec.mono();
    }

    let mut body: Vec<El> = if draft.target == SettingsTextTarget::TailscaleAuthKey {
        vec![
            row()
                .w_full()
                .gap(8.0)
                .items_end()
                .child(
                    el().grow(1.0)
                        .shrink()
                        .min_w(0.0)
                        .child(labeled_password_input(
                            theme,
                            &spec,
                            &state.modal_edits.settings_modal_value,
                            state.tools.ts_auth_key_revealed,
                            |st: &mut HacAppState| &mut st.modal_edits.settings_modal_value,
                        )),
                )
                .child(el().h(40.0).center_y().child(prism_top_icon_button(
                    theme,
                    "modal-settings-text-reveal",
                    if state.tools.ts_auth_key_revealed {
                        HacGlyph::EyeOff
                    } else {
                        HacGlyph::Eye
                    },
                    &draft.title,
                    state.tools.ts_auth_key_revealed,
                    false,
                    |st: &mut HacAppState| {
                        st.tools.ts_auth_key_revealed = !st.tools.ts_auth_key_revealed;
                    },
                ))),
        ]
    } else {
        vec![labeled_text_input(
            theme,
            &spec,
            &state.modal_edits.settings_modal_value,
            |st: &mut HacAppState| &mut st.modal_edits.settings_modal_value,
        )]
    };

    if let Some(err) = draft.error.as_deref().filter(|e| !e.trim().is_empty()) {
        body.push(inline_alert_banner(
            theme,
            AlertTone::Danger,
            None,
            err,
            None,
        ));
    }

    let footer = vec![
        prism_pill_button(
            theme,
            "modal-settings-text-cancel",
            s.cancel,
            None,
            PrismButtonVariant::Ghost,
            PrismButtonSize::Md,
            false,
            |st: &mut HacAppState| st.close_modal(),
        ),
        prism_pill_button(
            theme,
            "modal-settings-text-save",
            s.save,
            Some(HacGlyph::Check),
            PrismButtonVariant::Primary,
            PrismButtonSize::Md,
            false,
            |st: &mut HacAppState| {
                let ActiveModal::SettingsTextEditor(ref d) = st.modal else {
                    return;
                };
                let target = d.target;
                let raw = st.modal_edits.settings_modal_value.text.trim().to_string();
                let is_en = st.strings().locale == ResolvedLocale::En;

                let err_msg: Option<String> = match target {
                    SettingsTextTarget::RemoteMcpPort(target) => {
                        let cfg = &st.settings;
                        let remote = st.remote_mcp.as_ref();
                        let port = raw.parse::<u16>().ok().filter(|&p| match target {
                            McpTransport::Local => {
                                p >= 1024
                                    && p != cfg.mixed_port
                                    && !(cfg.external_controller.enabled
                                        && p == cfg.external_controller.port)
                                    && !(cfg.external_controller.native.enabled
                                        && p == cfg.external_controller.native.port)
                            }
                            McpTransport::Tailnet | McpTransport::Funnel => {
                                matches!(p, 443 | 8443 | 10000)
                                    && remote.is_some_and(|r| match target {
                                        McpTransport::Tailnet => {
                                            !r.funnel_enabled || p != r.funnel_port
                                        }
                                        _ => !r.tailnet_enabled || p != r.tailnet_port,
                                    })
                            }
                        });
                        if let Some(port) = port {
                            st.dispatch(AppCommand::UpdateRemoteMcp(RemoteMcpUpdate::Port(
                                target, port,
                            )));
                            None
                        } else {
                            Some(st.strings().mcp_port_error.to_owned())
                        }
                    }
                    SettingsTextTarget::MixedPort => match raw.parse::<u16>() {
                        Ok(p) if p >= 1024 => {
                            let clash_p = st.settings.external_controller.port;
                            let native_p = st.settings.external_controller.native.port;
                            if st.mcp_uses_port(p) {
                                Some(st.strings().mcp_port_conflict.to_owned())
                            } else if st.settings.external_controller.enabled && p == clash_p {
                                Some(if is_en {
                                    format!("Conflicts with Clash API port {clash_p}.")
                                } else {
                                    format!("与 Clash API 端口 {clash_p} 冲突。")
                                })
                            } else if st.settings.external_controller.native.enabled
                                && p == native_p
                            {
                                Some(if is_en {
                                    format!("Conflicts with sing-box API port {native_p}.")
                                } else {
                                    format!("与 sing-box API 端口 {native_p} 冲突。")
                                })
                            } else {
                                st.settings.mixed_port = p;
                                st.dispatch(AppCommand::SaveSettings {
                                    settings: Box::new(st.settings.clone()),
                                    fields: vec!["mixedPort".into()],
                                    reload_if_running: true,
                                });
                                None
                            }
                        }
                        _ => Some(if is_en {
                            "Port must be between 1024 and 65535.".to_string()
                        } else {
                            "端口必须在 1024 到 65535 之间。".to_string()
                        }),
                    },
                    SettingsTextTarget::TunMtu => match raw.parse::<u32>() {
                        Ok(m) if (1280..=9000).contains(&m) => {
                            st.settings.tun_mtu = m;
                            st.dispatch(AppCommand::SaveSettings {
                                settings: Box::new(st.settings.clone()),
                                fields: vec!["tunMtu".into()],
                                reload_if_running: true,
                            });
                            None
                        }
                        _ => Some(if is_en {
                            "MTU must be between 1280 and 9000.".to_string()
                        } else {
                            "TUN MTU 必须在 1280 到 9000 之间。".to_string()
                        }),
                    },
                    SettingsTextTarget::LightweightDelay => match raw.parse::<i64>() {
                        Ok(sec) if (1..=3600).contains(&sec) => {
                            st.settings.lightweight_delay_sec = Some(sec);
                            st.dispatch(AppCommand::SaveSettings {
                                settings: Box::new(st.settings.clone()),
                                fields: vec!["lightweightDelaySec".into()],
                                reload_if_running: false,
                            });
                            None
                        }
                        _ => Some(if is_en {
                            "Delay must be between 1 and 3600 seconds.".to_string()
                        } else {
                            "延迟时间必须在 1 到 3600 秒之间。".to_string()
                        }),
                    },
                    SettingsTextTarget::RemoteDns => {
                        if raw.is_empty() {
                            Some(if is_en {
                                "Remote DNS address cannot be empty.".to_string()
                            } else {
                                "远程 DNS 地址不能为空。".to_string()
                            })
                        } else {
                            st.settings.remote_dns = raw;
                            st.dispatch(AppCommand::SaveSettings {
                                settings: Box::new(st.settings.clone()),
                                fields: vec!["remoteDns".into()],
                                reload_if_running: true,
                            });
                            None
                        }
                    }
                    SettingsTextTarget::DirectDns => {
                        if raw.is_empty() {
                            Some(if is_en {
                                "Direct DNS address cannot be empty.".to_string()
                            } else {
                                "直连 DNS 地址不能为空。".to_string()
                            })
                        } else {
                            st.settings.direct_dns = raw;
                            st.dispatch(AppCommand::SaveSettings {
                                settings: Box::new(st.settings.clone()),
                                fields: vec!["directDns".into()],
                                reload_if_running: true,
                            });
                            None
                        }
                    }
                    SettingsTextTarget::UrlTestUrl => {
                        if !(raw.starts_with("https://") || raw.starts_with("http://")) {
                            Some(if is_en {
                                "URL must start with https:// or http://.".to_string()
                            } else {
                                "测速地址必须以 https:// 或 http:// 开头。".to_string()
                            })
                        } else {
                            st.settings.url_test_url = raw;
                            st.dispatch(AppCommand::SaveSettings {
                                settings: Box::new(st.settings.clone()),
                                fields: vec!["urlTestUrl".into()],
                                reload_if_running: false,
                            });
                            None
                        }
                    }
                    SettingsTextTarget::UrlTestConcurrency => match raw.parse::<u32>() {
                        Ok(c) if (1..=32).contains(&c) => {
                            st.settings.url_test_concurrency = c;
                            st.dispatch(AppCommand::SaveSettings {
                                settings: Box::new(st.settings.clone()),
                                fields: vec!["urlTestConcurrency".into()],
                                reload_if_running: false,
                            });
                            None
                        }
                        _ => Some(if is_en {
                            "Concurrency must be between 1 and 32.".to_string()
                        } else {
                            "测速并发数必须在 1 到 32 之间。".to_string()
                        }),
                    },
                    SettingsTextTarget::TailscaleHostname => {
                        let mut cfg = st.settings.tailscale.clone().unwrap_or_default();
                        cfg.hostname = (!raw.is_empty()).then_some(raw);
                        let reload = cfg.enabled;
                        st.settings.tailscale = Some(cfg);
                        st.dispatch(AppCommand::SaveSettings {
                            settings: Box::new(st.settings.clone()),
                            fields: vec!["tailscale".into()],
                            reload_if_running: reload,
                        });
                        None
                    }
                    SettingsTextTarget::TailscaleControlUrl => {
                        if !raw.is_empty()
                            && !(raw.starts_with("https://") || raw.starts_with("http://"))
                        {
                            Some(if is_en {
                                "Control server URL must start with http:// or https://."
                                    .to_string()
                            } else {
                                "控制服务器地址必须以 http:// 或 https:// 开头。".to_string()
                            })
                        } else {
                            let mut cfg = st.settings.tailscale.clone().unwrap_or_default();
                            cfg.control_url = (!raw.is_empty()).then_some(raw);
                            let reload = cfg.enabled;
                            st.settings.tailscale = Some(cfg);
                            st.dispatch(AppCommand::SaveSettings {
                                settings: Box::new(st.settings.clone()),
                                fields: vec!["tailscale".into()],
                                reload_if_running: reload,
                            });
                            None
                        }
                    }
                    SettingsTextTarget::TailscaleAuthKey => {
                        let mut cfg = st.settings.tailscale.clone().unwrap_or_default();
                        cfg.auth_key = (!raw.is_empty()).then_some(raw);
                        let reload = cfg.enabled;
                        st.settings.tailscale = Some(cfg);
                        st.dispatch(AppCommand::SaveSettings {
                            settings: Box::new(st.settings.clone()),
                            fields: vec!["tailscale".into()],
                            reload_if_running: reload,
                        });
                        None
                    }
                };

                if let Some(err) = err_msg {
                    if let ActiveModal::SettingsTextEditor(ref mut d) = st.modal {
                        d.error = Some(err);
                    }
                } else {
                    st.close_modal();
                }
            },
        ),
    ];

    prism_modal_sheet(
        theme,
        "modal-settings-text",
        &draft.title,
        None,
        448.0,
        Some(380.0),
        body,
        footer,
        layer,
    );
}

// ---------------------------------------------------------------------------
// 2. ControllerEditor (448pt Clash API + sing-box API Level-3 Modals)
// ---------------------------------------------------------------------------

pub(super) fn view_controller_editor_modal(
    state: &HacAppState,
    draft: &ControllerEditorDraft,
    theme: &HacTheme,
    s: &'static UiStrings,
    layer: &mut Vec<El>,
) {
    let is_en = s.locale == ResolvedLocale::En;
    let kind = draft.kind;
    let title = match kind {
        ControllerEditorKind::ClashPort => s.controller_address,
        ControllerEditorKind::ClashSecret | ControllerEditorKind::NativeSecret => {
            s.controller_secret
        }
        ControllerEditorKind::ClashPanel => s.settings_clash_panel_url,
        ControllerEditorKind::NativePort => s.controller_port,
    };

    let mut body: Vec<El> = Vec::new();
    let mut footer: Vec<El> = vec![prism_pill_button(
        theme,
        "modal-ctrl-cancel",
        s.cancel,
        None,
        PrismButtonVariant::Ghost,
        PrismButtonSize::Md,
        false,
        |st: &mut HacAppState| st.close_modal(),
    )];

    match kind {
        ControllerEditorKind::ClashPort => {
            let cur_host = state.modal_edits.ctrl_modal_host.text.trim();
            body.push(labeled_text_input(
                theme,
                &TextFieldSpec::new("modal-ctrl-host", if is_en { "Host" } else { "监听主机" })
                    .placeholder("127.0.0.1")
                    .mono(),
                &state.modal_edits.ctrl_modal_host,
                |st: &mut HacAppState| &mut st.modal_edits.ctrl_modal_host,
            ));
            body.push(chip_row(
                ["127.0.0.1", "0.0.0.0", "::1"]
                    .iter()
                    .enumerate()
                    .map(|(i, h)| {
                        let host_val = *h;
                        filter_chip(
                            theme,
                            format!("modal-ctrl-host-preset-{i}"),
                            host_val,
                            None,
                            cur_host == host_val,
                            move |st: &mut HacAppState| {
                                st.modal_edits.ctrl_modal_host.replace_text(host_val);
                            },
                        )
                    })
                    .collect(),
            ));
            if !is_loopback_host(cur_host) {
                body.push(inline_alert_banner(
                    theme,
                    AlertTone::Warning,
                    None,
                    if is_en {
                        "Listening on a non-loopback address exposes the Clash API on your LAN. Ensure a strong secret is set."
                    } else {
                        "监听非本机地址会将 Clash API 暴露到局域网，请务必设置强密钥。"
                    },
                    None,
                ));
            }
            body.push(labeled_text_input(
                theme,
                &TextFieldSpec::new("modal-ctrl-port", s.controller_port)
                    .placeholder("9090")
                    .mono(),
                &state.modal_edits.ctrl_modal_port,
                |st: &mut HacAppState| &mut st.modal_edits.ctrl_modal_port,
            ));

            let addr_copy = format_host_port_addr(
                &state.modal_edits.ctrl_modal_host.text,
                &state.modal_edits.ctrl_modal_port.text,
            );
            footer.push(prism_pill_button(
                theme,
                "modal-ctrl-copy-addr",
                if is_en { "Copy" } else { "复制" },
                Some(HacGlyph::Copy),
                PrismButtonVariant::Secondary,
                PrismButtonSize::Md,
                false,
                move |st: &mut HacAppState, tx: &mut Tx| {
                    st.copy_text_with_toast(tx, addr_copy.clone());
                },
            ));
        }

        ControllerEditorKind::NativePort => {
            body.push(labeled_text_input(
                theme,
                &TextFieldSpec::new("modal-ctrl-port", s.controller_port)
                    .placeholder("9091")
                    .mono(),
                &state.modal_edits.ctrl_modal_port,
                |st: &mut HacAppState| &mut st.modal_edits.ctrl_modal_port,
            ));
            let addr_copy = format!(
                "127.0.0.1:{}",
                state.modal_edits.ctrl_modal_port.text.trim()
            );
            footer.push(prism_pill_button(
                theme,
                "modal-ctrl-copy-addr",
                if is_en { "Copy" } else { "复制" },
                Some(HacGlyph::Copy),
                PrismButtonVariant::Secondary,
                PrismButtonSize::Md,
                false,
                move |st: &mut HacAppState, tx: &mut Tx| {
                    st.copy_text_with_toast(tx, addr_copy.clone());
                },
            ));
        }

        ControllerEditorKind::ClashSecret | ControllerEditorKind::NativeSecret => {
            let ph = if is_en {
                "8-128 printable ASCII characters"
            } else {
                "8-128 位可见 ASCII 字符"
            };
            body.push(
                row()
                    .w_full()
                    .gap(8.0)
                    .items_end()
                    .child(
                        col()
                            .grow(1.0)
                            .shrink()
                            .min_w(0.0)
                            .child(labeled_password_input(
                                theme,
                                &TextFieldSpec::new("modal-ctrl-secret", s.controller_secret)
                                    .placeholder(ph)
                                    .mono(),
                                &state.modal_edits.ctrl_modal_secret,
                                draft.secret_revealed,
                                |st: &mut HacAppState| &mut st.modal_edits.ctrl_modal_secret,
                            )),
                    )
                    .child(prism_top_icon_button(
                        theme,
                        "modal-ctrl-secret-reveal",
                        if draft.secret_revealed {
                            HacGlyph::EyeOff
                        } else {
                            HacGlyph::Eye
                        },
                        if is_en {
                            "Toggle visibility"
                        } else {
                            "显示/隐藏"
                        },
                        false,
                        false,
                        |st: &mut HacAppState| {
                            if let ActiveModal::ControllerEditor(ref mut d) = st.modal {
                                d.secret_revealed = !d.secret_revealed;
                            }
                        },
                    )),
            );
            let secret_copy = state.modal_edits.ctrl_modal_secret.text.clone();
            body.push(
                row()
                    .w_full()
                    .gap(8.0)
                    .child(prism_pill_button(
                        theme,
                        "modal-ctrl-gen-secret",
                        if is_en {
                            "Generate Random"
                        } else {
                            "随机生成"
                        },
                        Some(HacGlyph::Key),
                        PrismButtonVariant::Secondary,
                        PrismButtonSize::Sm,
                        false,
                        |st: &mut HacAppState| {
                            let generated = generate_controller_secret_32();
                            st.modal_edits.ctrl_modal_secret.replace_text(generated);
                            if let ActiveModal::ControllerEditor(ref mut d) = st.modal {
                                d.error = None;
                            }
                        },
                    ))
                    .child(prism_pill_button(
                        theme,
                        "modal-ctrl-copy-secret",
                        if is_en { "Copy" } else { "复制" },
                        Some(HacGlyph::Copy),
                        PrismButtonVariant::Ghost,
                        PrismButtonSize::Sm,
                        secret_copy.trim().is_empty(),
                        move |st: &mut HacAppState, tx: &mut Tx| {
                            st.copy_text_with_toast(tx, secret_copy.clone());
                        },
                    )),
            );
        }

        ControllerEditorKind::ClashPanel => {
            let cur_panel = state.modal_edits.ctrl_modal_panel_url.text.trim();
            body.push(labeled_text_input(
                theme,
                &TextFieldSpec::new("modal-ctrl-panel-url", s.settings_clash_panel_url)
                    .placeholder("https://d.metacubex.one")
                    .mono(),
                &state.modal_edits.ctrl_modal_panel_url,
                |st: &mut HacAppState| &mut st.modal_edits.ctrl_modal_panel_url,
            ));
            body.push(chip_row(vec![
                filter_chip(
                    theme,
                    "modal-ctrl-panel-metacubexd",
                    "MetaCubeXD",
                    None,
                    cur_panel == "https://d.metacubex.one",
                    |st: &mut HacAppState| {
                        st.modal_edits
                            .ctrl_modal_panel_url
                            .replace_text("https://d.metacubex.one");
                    },
                ),
                filter_chip(
                    theme,
                    "modal-ctrl-panel-none",
                    if is_en { "Disabled" } else { "不使用" },
                    None,
                    cur_panel.is_empty(),
                    |st: &mut HacAppState| {
                        st.modal_edits.ctrl_modal_panel_url.clear();
                    },
                ),
            ]));
            let open_url = cur_panel.to_string();
            if !open_url.is_empty() {
                footer.push(prism_pill_button(
                    theme,
                    "modal-ctrl-open-panel",
                    if is_en { "Open" } else { "打开" },
                    Some(HacGlyph::Link),
                    PrismButtonVariant::Secondary,
                    PrismButtonSize::Md,
                    false,
                    move |st: &mut HacAppState, tx: &mut Tx| {
                        st.open_url_via_tx(tx, open_url.clone());
                    },
                ));
            }
        }
    }

    if let Some(raw_err) = draft.error.as_deref().filter(|e| !e.trim().is_empty()) {
        let formatted = format_controller_backend_error(raw_err, s.locale);
        body.push(inline_alert_banner(
            theme,
            AlertTone::Danger,
            None,
            formatted,
            None,
        ));
    }

    footer.push(prism_pill_button(
        theme,
        "modal-ctrl-save",
        s.save,
        Some(HacGlyph::Check),
        PrismButtonVariant::Primary,
        PrismButtonSize::Md,
        false,
        move |st: &mut HacAppState| {
            let locale = st.strings().locale;
            let is_en = locale == ResolvedLocale::En;
            let mixed_p = if st.settings.mixed_port > 0 {
                st.settings.mixed_port
            } else {
                2080
            };

            let validation_err: Option<String> = match kind {
                ControllerEditorKind::ClashPort => {
                    let host = st.modal_edits.ctrl_modal_host.text.trim().to_string();
                    let final_host = if host.is_empty() {
                        "127.0.0.1".to_string()
                    } else {
                        host
                    };
                    match st.modal_edits.ctrl_modal_port.text.trim().parse::<u16>() {
                        Ok(p) if p >= 1024 => {
                            if st.mcp_uses_port(p) {
                                Some(st.strings().mcp_port_conflict.to_owned())
                            } else if p == mixed_p {
                                Some(if is_en {
                                    format!("Conflicts with Mixed Port {mixed_p}.")
                                } else {
                                    format!("与混合代理端口 {mixed_p} 冲突。")
                                })
                            } else if st.settings.external_controller.native.enabled
                                && p == st.settings.external_controller.native.port
                            {
                                Some(if is_en {
                                    "Conflicts with sing-box API port.".to_string()
                                } else {
                                    "与 sing-box API 端口冲突。".to_string()
                                })
                            } else {
                                st.settings.external_controller.host = Some(final_host);
                                st.settings.external_controller.port = p;
                                None
                            }
                        }
                        _ => Some(if is_en {
                            "Port must be between 1024 and 65535.".to_string()
                        } else {
                            "端口必须在 1024 到 65535 之间。".to_string()
                        }),
                    }
                }
                ControllerEditorKind::NativePort => {
                    match st.modal_edits.ctrl_modal_port.text.trim().parse::<u16>() {
                        Ok(p) if p >= 1024 => {
                            if st.mcp_uses_port(p) {
                                Some(st.strings().mcp_port_conflict.to_owned())
                            } else if p == mixed_p {
                                Some(if is_en {
                                    format!("Conflicts with Mixed Port {mixed_p}.")
                                } else {
                                    format!("与混合代理端口 {mixed_p} 冲突。")
                                })
                            } else if st.settings.external_controller.enabled
                                && p == st.settings.external_controller.port
                            {
                                Some(if is_en {
                                    "Conflicts with Clash API port.".to_string()
                                } else {
                                    "与 Clash API 端口冲突。".to_string()
                                })
                            } else {
                                st.settings.external_controller.native.port = p;
                                None
                            }
                        }
                        _ => Some(if is_en {
                            "Port must be between 1024 and 65535.".to_string()
                        } else {
                            "端口必须在 1024 到 65535 之间。".to_string()
                        }),
                    }
                }
                ControllerEditorKind::ClashSecret => {
                    let secret = st.modal_edits.ctrl_modal_secret.text.trim().to_string();
                    if !is_valid_controller_secret(&secret) {
                        Some(if is_en {
                            "Secret must be 8-128 printable ASCII characters (no spaces)."
                                .to_string()
                        } else {
                            "密钥须为 8-128 位不含空格的可见 ASCII 字符。".to_string()
                        })
                    } else {
                        st.settings.external_controller.secret = secret;
                        None
                    }
                }
                ControllerEditorKind::NativeSecret => {
                    let secret = st.modal_edits.ctrl_modal_secret.text.trim().to_string();
                    if !is_valid_controller_secret(&secret) {
                        Some(if is_en {
                            "Secret must be 8-128 printable ASCII characters (no spaces)."
                                .to_string()
                        } else {
                            "密钥须为 8-128 位不含空格的可见 ASCII 字符。".to_string()
                        })
                    } else {
                        st.settings.external_controller.native.secret = secret;
                        None
                    }
                }
                ControllerEditorKind::ClashPanel => {
                    let url = st.modal_edits.ctrl_modal_panel_url.text.trim().to_string();
                    let clash_h = st
                        .settings
                        .external_controller
                        .host
                        .as_deref()
                        .unwrap_or("127.0.0.1");
                    let clash_p = st.settings.external_controller.port;
                    match validate_panel_url(&url, clash_h, clash_p, locale) {
                        Ok(()) => {
                            st.settings.external_controller.panel_url = url;
                            None
                        }
                        Err(e) => Some(e),
                    }
                }
            };

            if let Some(err) = validation_err {
                if let ActiveModal::ControllerEditor(ref mut d) = st.modal {
                    d.error = Some(err);
                }
                return;
            }
            if let ActiveModal::ControllerEditor(ref mut d) = st.modal {
                d.error = None;
            }
            // Note: runtime.rs closes ControllerEditor on successful SaveSettings, or
            // populates `d.error` inline if Go returns controller_port_busy / host_unavailable.
            // In disconnected unit tests (no runtime), close cleanly if dispatch returns false.
            let sent = st.bus.send(AppCommand::SaveSettings {
                settings: Box::new(st.settings.clone()),
                fields: vec!["externalController".into()],
                reload_if_running: kind != ControllerEditorKind::ClashPanel,
            });
            if !sent {
                st.close_modal();
            }
        },
    ));

    prism_modal_sheet(
        theme,
        "modal-controller-editor",
        title,
        None,
        448.0,
        Some(460.0),
        body,
        footer,
        layer,
    );
}

// ---------------------------------------------------------------------------
// 3. ConfigPreview (672pt Read-Only sing-box Config JSON + Warnings)
// ---------------------------------------------------------------------------

pub(super) fn view_config_preview_modal(
    draft: &ConfigPreviewDraft,
    theme: &HacTheme,
    s: &'static UiStrings,
    layer: &mut Vec<El>,
) {
    let t = &theme.tokens;
    let is_en = s.locale == ResolvedLocale::En;
    let loading_str = if is_en { "Loading..." } else { "加载中..." };
    let copy_str = if is_en { "Copy" } else { "复制" };
    let mut body: Vec<El> = Vec::new();

    if draft.loading {
        body.push(inline_alert_banner(
            theme,
            AlertTone::Info,
            None,
            loading_str,
            None,
        ));
    } else if let Some(err) = draft.error.as_deref().filter(|e| !e.trim().is_empty()) {
        body.push(inline_alert_banner(
            theme,
            AlertTone::Danger,
            None,
            err,
            None,
        ));
    } else if draft.valid {
        body.push(inline_alert_banner(
            theme,
            AlertTone::Success,
            None,
            s.overrides_valid_banner,
            None,
        ));
    }

    if !draft.warnings.is_empty() {
        body.push(inline_alert_banner(
            theme,
            AlertTone::Warning,
            Some(s.overrides_warnings_title),
            draft.warnings.join("\n"),
            None,
        ));
    }

    let json_text = if draft.json.trim().is_empty() {
        loading_str.to_string()
    } else {
        draft.json.clone()
    };
    body.push(
        col()
            .key("modal-config-preview-scroll")
            .w_full()
            .max_h(380.0)
            .padding(14.0)
            .radius(14.0)
            .continuous_corners()
            .fill(t.block)
            .border(1.0, t.card_border)
            .scroll(ScrollSpec::default())
            .child(
                text(json_text)
                    .font(theme.ty.mono_sm)
                    .color(t.text)
                    .wrap()
                    .w_full(),
            ),
    );

    let copy_val = draft.json.clone();
    let footer = vec![
        prism_pill_button(
            theme,
            "modal-config-preview-copy",
            copy_str,
            Some(HacGlyph::Copy),
            PrismButtonVariant::Secondary,
            PrismButtonSize::Md,
            copy_val.trim().is_empty(),
            move |st: &mut HacAppState, tx: &mut Tx| {
                st.copy_text_with_toast(tx, copy_val.clone());
            },
        ),
        prism_pill_button(
            theme,
            "modal-config-preview-close",
            s.close,
            None,
            PrismButtonVariant::Primary,
            PrismButtonSize::Md,
            false,
            |st: &mut HacAppState| st.close_modal(),
        ),
    ];

    prism_modal_sheet(
        theme,
        "modal-config-preview",
        s.preview_config_btn,
        None,
        672.0,
        Some(640.0),
        body,
        footer,
        layer,
    );
}

// ---------------------------------------------------------------------------
// 4. BackupImport (512pt JSON Restore Modal)
// ---------------------------------------------------------------------------

pub(super) fn view_backup_import_modal(
    state: &HacAppState,
    theme: &HacTheme,
    s: &'static UiStrings,
    layer: &mut Vec<El>,
) {
    let body = vec![labeled_textarea(
        theme,
        "modal-backup-import-json",
        s.import_backup_btn,
        "{\"version\": 1, \"groups\": [...], ...}",
        None,
        8,
        &state.tools.backup_import_edit,
        |st: &mut HacAppState| &mut st.tools.backup_import_edit,
    )];

    let footer = vec![
        prism_pill_button(
            theme,
            "modal-backup-import-cancel",
            s.cancel,
            None,
            PrismButtonVariant::Ghost,
            PrismButtonSize::Md,
            false,
            |st: &mut HacAppState| st.close_modal(),
        ),
        prism_pill_button(
            theme,
            "modal-backup-import-submit",
            s.confirm,
            Some(HacGlyph::Check),
            PrismButtonVariant::Primary,
            PrismButtonSize::Md,
            state.tools.backup_import_edit.text.trim().is_empty(),
            |st: &mut HacAppState| {
                let json = st.tools.backup_import_edit.text.trim().to_string();
                if !json.is_empty() {
                    st.dispatch(AppCommand::ImportBackup { json });
                }
            },
        ),
    ];

    prism_modal_sheet(
        theme,
        "modal-backup-import",
        s.import_backup_btn,
        None,
        512.0,
        Some(480.0),
        body,
        footer,
        layer,
    );
}

// ---------------------------------------------------------------------------
// 5. LinuxManualPrivilege (480pt Copyable Manual Elevation Command)
// ---------------------------------------------------------------------------

pub(super) fn view_linux_manual_privilege_modal(
    command: &str,
    theme: &HacTheme,
    s: &'static UiStrings,
    layer: &mut Vec<El>,
) {
    let t = &theme.tokens;
    let is_en = s.locale == ResolvedLocale::En;
    let cmd_owned = command.to_string();
    let body = vec![
        text(if is_en {
            "Run the following command in a terminal to grant TUN capability:"
        } else {
            "请在终端中执行以下命令以授予核心 TUN 网络权限："
        })
        .font(theme.ty.body)
        .color(t.text_muted)
        .wrap()
        .w_full(),
        el().w_full()
            .padding(14.0)
            .radius(14.0)
            .continuous_corners()
            .fill(t.block)
            .border(1.0, t.card_border)
            .child(
                text(cmd_owned.clone())
                    .font(theme.ty.mono_sm)
                    .color(t.text)
                    .wrap()
                    .w_full(),
            ),
    ];

    let footer = vec![
        prism_pill_button(
            theme,
            "modal-linux-priv-copy",
            if is_en { "Copy" } else { "复制" },
            Some(HacGlyph::Copy),
            PrismButtonVariant::Secondary,
            PrismButtonSize::Md,
            false,
            move |st: &mut HacAppState, tx: &mut Tx| {
                st.copy_text_with_toast(tx, cmd_owned.clone());
            },
        ),
        prism_pill_button(
            theme,
            "modal-linux-priv-close",
            s.close,
            None,
            PrismButtonVariant::Primary,
            PrismButtonSize::Md,
            false,
            |st: &mut HacAppState| st.close_modal(),
        ),
    ];

    prism_modal_sheet(
        theme,
        "modal-linux-manual-priv",
        s.settings_privilege_service,
        None,
        480.0,
        Some(380.0),
        body,
        footer,
        layer,
    );
}

// ---------------------------------------------------------------------------
// 6. CloudSyncEditor (WebDAV Presets / Passphrase / Filename / RestoreConfirm)
// ---------------------------------------------------------------------------

pub(super) fn view_cloud_sync_editor_modal(
    state: &HacAppState,
    kind: CloudSyncEditorKind,
    theme: &HacTheme,
    s: &'static UiStrings,
    layer: &mut Vec<El>,
) {
    let t = &theme.tokens;
    let is_en = s.locale == ResolvedLocale::En;

    match kind {
        CloudSyncEditorKind::WebDav => {
            let cur_url = state.tools.sync_url_edit.text.trim();
            let presets = chip_row(vec![
                filter_chip(
                    theme,
                    "modal-sync-preset-jgy",
                    s.cloud_sync_preset_jianguoyun,
                    None,
                    cur_url.contains("jianguoyun.com"),
                    |st: &mut HacAppState| {
                        st.tools
                            .sync_url_edit
                            .replace_text("https://dav.jianguoyun.com/dav/HacBox");
                    },
                ),
                filter_chip(
                    theme,
                    "modal-sync-preset-nextcloud",
                    s.cloud_sync_preset_nextcloud,
                    None,
                    cur_url.contains("/remote.php/dav"),
                    |st: &mut HacAppState| {
                        st.tools.sync_url_edit.replace_text(
                            "https://cloud.example.com/remote.php/dav/files/user/HacBox",
                        );
                    },
                ),
                filter_chip(
                    theme,
                    "modal-sync-preset-alist",
                    s.cloud_sync_preset_alist,
                    None,
                    cur_url.ends_with("/dav/HacBox") && !cur_url.contains("jianguoyun.com"),
                    |st: &mut HacAppState| {
                        st.tools
                            .sync_url_edit
                            .replace_text("https://alist.example.com/dav/HacBox");
                    },
                ),
            ]);

            let body = vec![
                presets,
                labeled_text_input(
                    theme,
                    &TextFieldSpec::new("modal-sync-url", s.cloud_sync_webdav_url)
                        .placeholder("https://dav.jianguoyun.com/dav/HacBox")
                        .mono(),
                    &state.tools.sync_url_edit,
                    |st: &mut HacAppState| &mut st.tools.sync_url_edit,
                ),
                labeled_text_input(
                    theme,
                    &TextFieldSpec::new("modal-sync-user", s.cloud_sync_webdav_user)
                        .placeholder("user@example.com"),
                    &state.tools.sync_user_edit,
                    |st: &mut HacAppState| &mut st.tools.sync_user_edit,
                ),
                row()
                    .w_full()
                    .gap(8.0)
                    .items_end()
                    .child(
                        col()
                            .grow(1.0)
                            .shrink()
                            .min_w(0.0)
                            .child(labeled_password_input(
                                theme,
                                &TextFieldSpec::new("modal-sync-pass", s.cloud_sync_webdav_pass)
                                    .placeholder("••••••••"),
                                &state.tools.sync_pass_edit,
                                state.tools.sync_pass_revealed,
                                |st: &mut HacAppState| &mut st.tools.sync_pass_edit,
                            )),
                    )
                    .child(prism_top_icon_button(
                        theme,
                        "modal-sync-pass-reveal",
                        if state.tools.sync_pass_revealed {
                            HacGlyph::EyeOff
                        } else {
                            HacGlyph::Eye
                        },
                        if is_en {
                            "Toggle visibility"
                        } else {
                            "显示/隐藏"
                        },
                        false,
                        false,
                        |st: &mut HacAppState| {
                            st.tools.sync_pass_revealed = !st.tools.sync_pass_revealed;
                        },
                    )),
            ];

            let footer = vec![
                prism_pill_button(
                    theme,
                    "modal-sync-cancel",
                    s.cancel,
                    None,
                    PrismButtonVariant::Ghost,
                    PrismButtonSize::Md,
                    false,
                    |st: &mut HacAppState| st.close_modal(),
                ),
                prism_pill_button(
                    theme,
                    "modal-sync-test",
                    s.cloud_sync_test_btn,
                    Some(HacGlyph::Bolt),
                    PrismButtonVariant::Secondary,
                    PrismButtonSize::Md,
                    state.cloud_sync_busy,
                    |st: &mut HacAppState| {
                        st.settings.sync_provider = "WEBDAV".to_string();
                        st.settings.webdav_url = st.tools.sync_url_edit.text.trim().to_string();
                        st.settings.webdav_username =
                            st.tools.sync_user_edit.text.trim().to_string();
                        st.settings.webdav_password = st.tools.sync_pass_edit.text.clone();
                        st.dispatch(AppCommand::SaveSettings {
                            settings: Box::new(st.settings.clone()),
                            fields: vec![
                                "syncProvider".into(),
                                "webdavUrl".into(),
                                "webdavUsername".into(),
                                "webdavPassword".into(),
                            ],
                            reload_if_running: false,
                        });
                        st.dispatch(AppCommand::CloudSyncTest);
                    },
                ),
                prism_pill_button(
                    theme,
                    "modal-sync-save",
                    s.save,
                    Some(HacGlyph::Check),
                    PrismButtonVariant::Primary,
                    PrismButtonSize::Md,
                    false,
                    |st: &mut HacAppState| {
                        st.settings.sync_provider = "WEBDAV".to_string();
                        st.settings.webdav_url = st.tools.sync_url_edit.text.trim().to_string();
                        st.settings.webdav_username =
                            st.tools.sync_user_edit.text.trim().to_string();
                        st.settings.webdav_password = st.tools.sync_pass_edit.text.clone();
                        st.dispatch(AppCommand::SaveSettings {
                            settings: Box::new(st.settings.clone()),
                            fields: vec![
                                "syncProvider".into(),
                                "webdavUrl".into(),
                                "webdavUsername".into(),
                                "webdavPassword".into(),
                            ],
                            reload_if_running: false,
                        });
                        st.close_modal();
                    },
                ),
            ];

            prism_modal_sheet(
                theme,
                "modal-cloud-sync-webdav",
                "WebDAV",
                None,
                460.0,
                Some(500.0),
                body,
                footer,
                layer,
            );
        }

        CloudSyncEditorKind::Passphrase => {
            let ph = if is_en {
                "Leave empty for plaintext JSON backup"
            } else {
                "留空则明文保存，填写后将使用 AES-GCM 端到端加密"
            };
            let body = vec![
                row()
                    .w_full()
                    .gap(8.0)
                    .items_end()
                    .child(
                        col()
                            .grow(1.0)
                            .shrink()
                            .min_w(0.0)
                            .child(labeled_password_input(
                                theme,
                                &TextFieldSpec::new(
                                    "modal-sync-enc-pass",
                                    s.cloud_sync_encryption_label,
                                )
                                .placeholder(ph),
                                &state.tools.sync_enc_pass_edit,
                                state.tools.sync_enc_revealed,
                                |st: &mut HacAppState| &mut st.tools.sync_enc_pass_edit,
                            )),
                    )
                    .child(prism_top_icon_button(
                        theme,
                        "modal-sync-enc-reveal",
                        if state.tools.sync_enc_revealed {
                            HacGlyph::EyeOff
                        } else {
                            HacGlyph::Eye
                        },
                        if is_en {
                            "Toggle visibility"
                        } else {
                            "显示/隐藏"
                        },
                        false,
                        false,
                        |st: &mut HacAppState| {
                            st.tools.sync_enc_revealed = !st.tools.sync_enc_revealed;
                        },
                    )),
            ];
            let footer = vec![
                prism_pill_button(
                    theme,
                    "modal-sync-pass-cancel",
                    s.cancel,
                    None,
                    PrismButtonVariant::Ghost,
                    PrismButtonSize::Md,
                    false,
                    |st: &mut HacAppState| st.close_modal(),
                ),
                prism_pill_button(
                    theme,
                    "modal-sync-pass-save",
                    s.save,
                    Some(HacGlyph::Check),
                    PrismButtonVariant::Primary,
                    PrismButtonSize::Md,
                    false,
                    |st: &mut HacAppState| {
                        st.settings.sync_encryption_password =
                            st.tools.sync_enc_pass_edit.text.clone();
                        st.dispatch(AppCommand::SaveSettings {
                            settings: Box::new(st.settings.clone()),
                            fields: vec!["syncEncryptionPassword".into()],
                            reload_if_running: false,
                        });
                        st.close_modal();
                    },
                ),
            ];
            prism_modal_sheet(
                theme,
                "modal-cloud-sync-pass",
                s.cloud_sync_encryption_label,
                None,
                448.0,
                Some(360.0),
                body,
                footer,
                layer,
            );
        }

        CloudSyncEditorKind::FileName => {
            let body = vec![labeled_text_input(
                theme,
                &TextFieldSpec::new("modal-sync-filename", s.cloud_backup_filename)
                    .placeholder("hacbox-sync-v1.json")
                    .mono(),
                &state.tools.sync_file_edit,
                |st: &mut HacAppState| &mut st.tools.sync_file_edit,
            )];
            let footer = vec![
                prism_pill_button(
                    theme,
                    "modal-sync-file-cancel",
                    s.cancel,
                    None,
                    PrismButtonVariant::Ghost,
                    PrismButtonSize::Md,
                    false,
                    |st: &mut HacAppState| st.close_modal(),
                ),
                prism_pill_button(
                    theme,
                    "modal-sync-file-save",
                    s.save,
                    Some(HacGlyph::Check),
                    PrismButtonVariant::Primary,
                    PrismButtonSize::Md,
                    false,
                    |st: &mut HacAppState| {
                        let name = st.tools.sync_file_edit.text.trim();
                        st.settings.sync_file_name = if name.is_empty() {
                            "hacbox-sync-v1.json".to_string()
                        } else {
                            name.to_string()
                        };
                        st.dispatch(AppCommand::SaveSettings {
                            settings: Box::new(st.settings.clone()),
                            fields: vec!["syncFileName".into()],
                            reload_if_running: false,
                        });
                        st.close_modal();
                    },
                ),
            ];
            prism_modal_sheet(
                theme,
                "modal-cloud-sync-file",
                s.cloud_backup_filename,
                None,
                448.0,
                Some(340.0),
                body,
                footer,
                layer,
            );
        }

        CloudSyncEditorKind::RestoreConfirm => {
            let mut body: Vec<El> = Vec::new();
            let selected_restore = &state.tools.sync_restore_modules;
            let can_restore = state.cloud_remote_meta.as_ref().is_some_and(|m| m.exists)
                && !selected_restore.is_empty();
            if let Some(meta) = state.cloud_remote_meta.as_ref().filter(|m| m.exists) {
                let device = if meta.device_name.trim().is_empty() {
                    "--".to_string()
                } else if meta.platform.trim().is_empty() {
                    meta.device_name.trim().to_string()
                } else {
                    format!("{} ({})", meta.device_name.trim(), meta.platform.trim())
                };
                let time_str = if meta.updated_at_ms > 0 {
                    format_timestamp_datetime(meta.updated_at_ms)
                } else {
                    "--".to_string()
                };
                let counts = if is_en {
                    format!("{} groups, {} nodes", meta.group_count, meta.profile_count)
                } else {
                    format!("{} 分组，{} 节点", meta.group_count, meta.profile_count)
                };
                body.push(prism_modal_form_group(
                    theme,
                    vec![
                        prism_setting_row_static(
                            theme,
                            &PrismSettingRowSpec::new(
                                "modal-sync-rc-dev",
                                if is_en {
                                    "Source Device"
                                } else {
                                    "备份设备"
                                },
                            )
                            .value_text(&device)
                            .show_chevron(false),
                            None,
                        ),
                        prism_setting_row_static(
                            theme,
                            &PrismSettingRowSpec::new(
                                "modal-sync-rc-time",
                                if is_en { "Updated" } else { "更新时间" },
                            )
                            .value_text(&time_str)
                            .show_chevron(false),
                            None,
                        ),
                        prism_setting_row_static(
                            theme,
                            &PrismSettingRowSpec::new(
                                "modal-sync-rc-counts",
                                s.cloud_remote_snapshot,
                            )
                            .show_chevron(false),
                            Some(
                                row()
                                    .center_y()
                                    .gap(6.0)
                                    .child(
                                        text(counts)
                                            .font(theme.ty.caption)
                                            .color(t.text_muted)
                                            .single_line(),
                                    )
                                    .child(tiny_tag_pill(
                                        theme,
                                        if meta.engine_version >= 2 {
                                            s.sync_engine_v2_tag
                                        } else {
                                            s.sync_engine_v1_tag
                                        },
                                        if meta.engine_version >= 2 {
                                            Some(t.primary)
                                        } else {
                                            None
                                        },
                                    ))
                                    .child(tiny_tag_pill(
                                        theme,
                                        if meta.encrypted {
                                            s.cloud_sync_encrypted_tag
                                        } else {
                                            s.cloud_sync_plain_tag
                                        },
                                        if meta.encrypted { Some(t.green) } else { None },
                                    )),
                            ),
                        ),
                    ],
                ));

                // Selective per-module restore selector
                let mut mod_rows: Vec<El> = Vec::new();
                let local_plat = sync_platform_label(state.platform);
                for mod_id in ALL_SYNC_MODULES {
                    let (glyph, title, _) = sync_module_meta(mod_id, s);
                    let info = meta
                        .modules
                        .iter()
                        .find(|m| m.id.eq_ignore_ascii_case(mod_id));
                    let eligible = info.map(|m| m.present && m.compatible).unwrap_or(true);
                    let checked = eligible
                        && selected_restore
                            .iter()
                            .any(|x| x.eq_ignore_ascii_case(mod_id));
                    let id_owned = (*mod_id).to_string();
                    let id_toggle = id_owned.clone();

                    let mut trailing = row().center_y().gap(6.0);
                    if *mod_id == "per_app" {
                        trailing = trailing.child(tiny_tag_pill(theme, local_plat, None));
                    }
                    if let Some(pill) = build_sync_module_status_pill(theme, s, info) {
                        trailing = trailing.child(pill);
                    }
                    trailing = trailing.child(prism_switch(
                        theme,
                        format!("modal-sync-rc-mod-{mod_id}"),
                        title,
                        checked,
                        !eligible,
                        move |st: &mut HacAppState| st.toggle_sync_restore_module(&id_toggle),
                    ));
                    let row_key = format!("modal-sync-rc-row-{mod_id}");
                    mod_rows.push(prism_setting_row(
                        theme,
                        &PrismSettingRowSpec::new(&row_key, title)
                            .glyph(glyph)
                            .show_chevron(false),
                        Some(trailing),
                        move |st: &mut HacAppState| {
                            if eligible {
                                st.toggle_sync_restore_module(&id_owned);
                            }
                        },
                    ));
                }

                body.push(
                    col()
                        .w_full()
                        .gap(6.0)
                        .child(
                            text(s.sync_restore_select_hint)
                                .font(theme.ty.caption)
                                .color(t.text_muted)
                                .wrap(),
                        )
                        .child(prism_modal_form_group(theme, mod_rows)),
                );
                body.push(inline_alert_banner(
                    theme,
                    AlertTone::Warning,
                    None,
                    if is_en {
                        format!(
                            "Restoring will overwrite the {} selected module(s) locally; unchecked modules stay unchanged.",
                            selected_restore.len()
                        )
                    } else {
                        format!(
                            "将覆盖本地已勾选的 {} 个模块，未勾选模块对应的本地配置保持不变。",
                            selected_restore.len()
                        )
                    },
                    None,
                ));
            } else {
                body.push(inline_alert_banner(
                    theme,
                    AlertTone::Info,
                    None,
                    s.cloud_sync_no_backup,
                    None,
                ));
            }

            let footer = vec![
                prism_pill_button(
                    theme,
                    "modal-sync-rc-cancel",
                    s.cancel,
                    None,
                    PrismButtonVariant::Ghost,
                    PrismButtonSize::Md,
                    false,
                    |st: &mut HacAppState| st.close_modal(),
                ),
                prism_pill_button(
                    theme,
                    "modal-sync-rc-confirm",
                    s.cloud_sync_download,
                    Some(HacGlyph::Download),
                    PrismButtonVariant::Danger,
                    PrismButtonSize::Md,
                    !can_restore || state.cloud_sync_busy,
                    |st: &mut HacAppState| {
                        let modules = st.tools.sync_restore_modules.clone();
                        st.dispatch(AppCommand::CloudSyncDownload { modules });
                        st.close_modal();
                    },
                ),
            ];
            prism_modal_sheet(
                theme,
                "modal-cloud-sync-restore",
                s.cloud_sync_restore_confirm_title,
                None,
                520.0,
                Some(620.0),
                body,
                footer,
                layer,
            );
        }
    }
}

// ---------------------------------------------------------------------------
// 6b. DataDirEditor (Custom Data Directory + Safe Migration + Restart)
// ---------------------------------------------------------------------------

pub fn view_data_dir_editor_modal(
    state: &HacAppState,
    theme: &HacTheme,
    s: &'static UiStrings,
    layer: &mut Vec<El>,
) {
    let t = &theme.tokens;
    let is_custom = state.is_using_custom_data_dir();
    let default_dir_str = hacbox_platform::default_os_data_dir()
        .to_string_lossy()
        .into_owned();
    let mut body: Vec<El> = Vec::new();

    // Section 1: Path input paired cleanly with a height-matched folder picker pill
    let path_spec = TextFieldSpec::new("modal-data-dir-path", s.custom_data_dir_path_label)
        .placeholder(&default_dir_str)
        .mono();
    let path_row = row()
        .w_full()
        .items_end()
        .gap(8.0)
        .child(el().grow(1.0).shrink().min_w(0.0).child(labeled_text_input(
            theme,
            &path_spec,
            &state.modal_edits.data_dir_path,
            |st: &mut HacAppState| {
                st.modal_edits.data_dir_error = None;
                &mut st.modal_edits.data_dir_path
            },
        )))
        .child(el().h(40.0).center_y().child(prism_pill_button(
            theme,
            "modal-data-dir-pick",
            s.custom_data_dir_pick_folder,
            Some(HacGlyph::Folder),
            PrismButtonVariant::Secondary,
            PrismButtonSize::Md,
            false,
            move |_st: &mut HacAppState, tx: &mut Tx| {
                let opts = FileDialogOptions {
                    title: s.custom_data_dir_pick_folder.to_string(),
                    ..Default::default()
                };
                tx.open_folder(opts, move |st: &mut HacAppState, result, _| match result {
                    Ok(Some(path)) => {
                        st.modal_edits
                            .data_dir_path
                            .replace_text(path.to_string_lossy().into_owned());
                        st.modal_edits.data_dir_error = None;
                    }
                    Ok(None) => {}
                    Err(e) => {
                        st.modal_edits.data_dir_error = Some(e.to_string());
                    }
                });
            },
        )));
    body.push(path_row);

    // Section 2: Crisp single-line migration toggle (zero truncated subtitle essay)
    body.push(prism_modal_form_group(
        theme,
        vec![prism_switch_row(
            theme,
            "modal-data-dir-migrate",
            Some(HacGlyph::Sync),
            s.custom_data_dir_migrate,
            None,
            state.modal_edits.data_dir_migrate,
            false,
            |st: &mut HacAppState| {
                st.modal_edits.data_dir_migrate = !st.modal_edits.data_dir_migrate;
                st.modal_edits.data_dir_error = None;
            },
        )],
    ));

    // Quiet single-line caption note (plain muted typography, zero info alert boxes)
    let note = if state.launch.data_dir_override.is_some() {
        s.custom_data_dir_cli_override_hint
    } else {
        s.custom_data_dir_service_hint
    };
    body.push(
        text(note)
            .font(theme.ty.caption)
            .color(t.text_muted)
            .px(4.0)
            .wrap(),
    );

    if let Some(err) = state
        .modal_edits
        .data_dir_error
        .as_deref()
        .filter(|e| !e.trim().is_empty())
    {
        body.push(
            inline_alert_banner(theme, AlertTone::Danger, None, err, None)
                .key("modal-data-dir-error"),
        );
    }

    let can_reset = is_custom
        || !hacbox_platform::paths_equal(
            std::path::Path::new(state.modal_edits.data_dir_path.text.trim()),
            std::path::Path::new(&default_dir_str),
        );
    let can_save = !state.modal_edits.data_dir_path.text.trim().is_empty();

    let footer = vec![
        prism_pill_button(
            theme,
            "modal-data-dir-reset",
            s.custom_data_dir_reset_default,
            Some(HacGlyph::Reset),
            PrismButtonVariant::Ghost,
            PrismButtonSize::Md,
            !can_reset,
            |st: &mut HacAppState| {
                let migrate = st.modal_edits.data_dir_migrate;
                st.modal_edits.data_dir_error = None;
                st.dispatch(AppCommand::ChangeDataDir {
                    target_dir: None,
                    migrate,
                    tailscale_choice: None,
                });
            },
        ),
        spacer(),
        prism_pill_button(
            theme,
            "modal-data-dir-cancel",
            s.cancel,
            None,
            PrismButtonVariant::Ghost,
            PrismButtonSize::Md,
            false,
            |st: &mut HacAppState| st.close_modal(),
        ),
        prism_pill_button(
            theme,
            "modal-data-dir-save",
            s.custom_data_dir_apply_restart,
            Some(HacGlyph::Check),
            PrismButtonVariant::Primary,
            PrismButtonSize::Md,
            !can_save,
            |st: &mut HacAppState| {
                let raw = st.modal_edits.data_dir_path.text.trim().to_string();
                if raw.is_empty() {
                    return;
                }
                let migrate = st.modal_edits.data_dir_migrate;
                st.modal_edits.data_dir_error = None;
                st.dispatch(AppCommand::ChangeDataDir {
                    target_dir: Some(PathBuf::from(raw)),
                    migrate,
                    tailscale_choice: None,
                });
            },
        ),
    ];

    prism_modal_sheet(
        theme,
        "modal-data-dir-editor",
        s.custom_data_dir,
        None,
        468.0,
        Some(380.0),
        body,
        footer,
        layer,
    );
}

// ---------------------------------------------------------------------------
// 7. TailscalePeerDetail (448pt Copyable Peer Info + Live Ping Test)
// ---------------------------------------------------------------------------

pub(super) fn view_tailscale_peer_detail_modal(
    state: &HacAppState,
    stable_id: &str,
    theme: &HacTheme,
    s: &'static UiStrings,
    layer: &mut Vec<El>,
) {
    let t = &theme.tokens;
    let is_en = s.locale == ResolvedLocale::En;
    let peer = state
        .tailscale_status
        .peers
        .iter()
        .find(|p| p.stable_id == stable_id);

    let Some(peer) = peer else {
        prism_modal_sheet(
            theme,
            "modal-ts-peer-detail",
            s.tailscale_title,
            None,
            448.0,
            Some(300.0),
            vec![
                text(s.tailscale_no_peers)
                    .font(theme.ty.body)
                    .color(t.text_muted),
            ],
            vec![prism_pill_button(
                theme,
                "modal-ts-peer-close",
                s.close,
                None,
                PrismButtonVariant::Primary,
                PrismButtonSize::Md,
                false,
                |st: &mut HacAppState| st.close_modal(),
            )],
            layer,
        );
        return;
    };

    let ipv4 = peer
        .tailscale_ips
        .iter()
        .find(|ip| !ip.contains(':'))
        .cloned()
        .unwrap_or_default();
    let ipv6 = peer
        .tailscale_ips
        .iter()
        .find(|ip| ip.contains(':'))
        .cloned()
        .unwrap_or_default();
    let primary_ip = peer.tailscale_ips.first().cloned().unwrap_or_default();

    let copy_row = |key: &str, label: &str, val: String| -> El {
        let copy_val = val.clone();
        prism_setting_row(
            theme,
            &PrismSettingRowSpec::new(key, label)
                .value_text(&val)
                .show_chevron(false),
            None,
            move |st: &mut HacAppState, tx: &mut Tx| {
                if !copy_val.is_empty() && copy_val != "--" {
                    st.copy_text_with_toast(tx, copy_val.clone());
                }
            },
        )
    };

    let mut rows: Vec<El> = vec![copy_row(
        "modal-ts-peer-host",
        if is_en { "Host Name" } else { "设备名称" },
        peer.host_name.clone(),
    )];

    if peer.exit_node || peer.exit_node_option {
        rows.push(prism_setting_row_static(
            theme,
            &PrismSettingRowSpec::new("modal-ts-peer-exit-status", s.tailscale_exit_node_label)
                .show_chevron(false),
            Some(tiny_tag_pill(
                theme,
                if peer.exit_node {
                    s.ts_current_exit
                } else {
                    s.ts_optional_exit
                },
                if peer.exit_node {
                    Some(t.primary)
                } else {
                    None
                },
            )),
        ));
    }

    if !ipv4.is_empty() {
        rows.push(copy_row("modal-ts-peer-ipv4", "IPv4", ipv4));
    }
    if !ipv6.is_empty() {
        rows.push(copy_row("modal-ts-peer-ipv6", "IPv6", ipv6));
    }
    if !peer.dns_name.trim().is_empty() {
        rows.push(copy_row(
            "modal-ts-peer-dns",
            "MagicDNS",
            peer.dns_name.trim_end_matches('.').to_string(),
        ));
    }
    if let Some(os) = peer.os.as_deref().filter(|o| !o.trim().is_empty()) {
        rows.push(prism_setting_row_static(
            theme,
            &PrismSettingRowSpec::new("modal-ts-peer-os", "OS")
                .value_text(os)
                .show_chevron(false),
            None,
        ));
    }
    if let Some(last_seen) = peer.last_seen.filter(|&ts| ts > 0) {
        let ts_str = format_unix_seconds_datetime(last_seen);
        rows.push(prism_setting_row_static(
            theme,
            &PrismSettingRowSpec::new(
                "modal-ts-peer-last-seen",
                if is_en { "Last Seen" } else { "最近在线" },
            )
            .value_text(&ts_str)
            .show_chevron(false),
            None,
        ));
    }
    if let Some(expiry) = peer.key_expiry.filter(|&ts| ts > 0) {
        let exp_str = format_unix_seconds_datetime(expiry);
        rows.push(prism_setting_row_static(
            theme,
            &PrismSettingRowSpec::new(
                "modal-ts-peer-key-exp",
                if is_en { "Key Expiry" } else { "密钥到期" },
            )
            .value_text(&exp_str)
            .show_chevron(false),
            None,
        ));
    }

    // Ping test row
    let ping_res = state.tailscale_pings.get(&primary_ip);
    let ping_val = if let Some(res) = ping_res {
        if let Some(err) = res.error.as_deref().filter(|e| !e.trim().is_empty()) {
            err.to_string()
        } else if res.is_direct {
            format!("{} {:.0} ms", s.ts_peer_direct, res.latency_ms)
        } else {
            let derp = res.derp_region_code.as_deref().unwrap_or("DERP");
            format!("{} {derp} {:.0} ms", s.ts_peer_relay, res.latency_ms)
        }
    } else if is_en {
        "Click to test".to_string()
    } else {
        "点击测速".to_string()
    };
    let ping_ip = primary_ip.clone();
    rows.push(prism_setting_row(
        theme,
        &PrismSettingRowSpec::new("modal-ts-peer-ping-row", s.tailscale_ping_btn)
            .glyph(HacGlyph::Bolt)
            .value_text(&ping_val)
            .show_chevron(true),
        None,
        move |st: &mut HacAppState| {
            if !ping_ip.is_empty() {
                st.dispatch(AppCommand::TailscalePing {
                    peer_ip: ping_ip.clone(),
                    timeout_ms: 4000,
                });
            }
        },
    ));

    let body = vec![prism_modal_form_group(theme, rows)];
    let footer = vec![prism_pill_button(
        theme,
        "modal-ts-peer-close",
        s.close,
        None,
        PrismButtonVariant::Primary,
        PrismButtonSize::Md,
        false,
        |st: &mut HacAppState| st.close_modal(),
    )];

    prism_modal_sheet(
        theme,
        "modal-ts-peer-detail",
        &peer.host_name,
        None,
        448.0,
        Some(540.0),
        body,
        footer,
        layer,
    );
}

// ---------------------------------------------------------------------------
// 8. TrafficFilter (420pt Minimum Byte Threshold Modal)
// ---------------------------------------------------------------------------

pub(super) fn view_traffic_filter_modal(
    state: &HacAppState,
    theme: &HacTheme,
    s: &'static UiStrings,
    layer: &mut Vec<El>,
) {
    let presets: [(u64, &str, usize, &str); 5] = [
        (0, s.traffic_filter_unlimited, 1, "0"),
        (100 * 1024, "100 KB", 0, "100"),
        (1024 * 1024, "1 MB", 1, "1"),
        (10 * 1024 * 1024, "10 MB", 1, "10"),
        (100 * 1024 * 1024, "100 MB", 1, "100"),
    ];

    let preset_chips = chip_row(
        presets
            .iter()
            .enumerate()
            .map(|(idx, (bytes, label, unit, edit_str))| {
                let b = *bytes;
                let u = *unit;
                let es = *edit_str;
                filter_chip(
                    theme,
                    format!("modal-tf-preset-{idx}"),
                    *label,
                    None,
                    state.tools.traffic_min_bytes == b,
                    move |st: &mut HacAppState| {
                        st.tools.traffic_min_bytes = b;
                        st.tools.traffic_threshold_unit = u;
                        st.tools.traffic_threshold_edit.replace_text(es);
                    },
                )
            })
            .collect(),
    );

    let body = vec![
        preset_chips,
        row()
            .w_full()
            .gap(10.0)
            .items_end()
            .child(
                col()
                    .grow(1.0)
                    .shrink()
                    .min_w(0.0)
                    .child(labeled_text_input(
                        theme,
                        &TextFieldSpec::new("modal-tf-value", s.traffic_filter_min_label)
                            .placeholder("0")
                            .mono(),
                        &state.tools.traffic_threshold_edit,
                        |st: &mut HacAppState| &mut st.tools.traffic_threshold_edit,
                    )),
            )
            .child(prism_segmented_control(
                theme,
                "modal-tf-unit-seg",
                &[
                    SegmentOption::new("KB"),
                    SegmentOption::new("MB"),
                    SegmentOption::new("GB"),
                ],
                state.tools.traffic_threshold_unit.min(2),
                false,
                |st: &mut HacAppState, idx| {
                    st.tools.traffic_threshold_unit = idx;
                },
            )),
    ];

    let footer = vec![
        prism_pill_button(
            theme,
            "modal-tf-cancel",
            s.cancel,
            None,
            PrismButtonVariant::Ghost,
            PrismButtonSize::Md,
            false,
            |st: &mut HacAppState| st.close_modal(),
        ),
        prism_pill_button(
            theme,
            "modal-tf-apply",
            s.confirm,
            Some(HacGlyph::Check),
            PrismButtonVariant::Primary,
            PrismButtonSize::Md,
            false,
            |st: &mut HacAppState| {
                let val = st
                    .tools
                    .traffic_threshold_edit
                    .text
                    .trim()
                    .parse::<f64>()
                    .unwrap_or(0.0)
                    .max(0.0);
                let mult: f64 = match st.tools.traffic_threshold_unit {
                    0 => 1024.0,
                    2 => 1024.0 * 1024.0 * 1024.0,
                    _ => 1024.0 * 1024.0,
                };
                st.tools.traffic_min_bytes = (val * mult) as u64;
                st.close_modal();
            },
        ),
    ];

    prism_modal_sheet(
        theme,
        "modal-traffic-filter",
        s.traffic_filter_min_label,
        None,
        420.0,
        Some(360.0),
        body,
        footer,
        layer,
    );
}

// ---------------------------------------------------------------------------
// 7. LocalProxyDialog (1:1 Electron & Android Quick Local Proxy Settings)
// ---------------------------------------------------------------------------

pub(super) fn view_local_proxy_modal(
    state: &HacAppState,
    theme: &HacTheme,
    s: &'static UiStrings,
    layer: &mut Vec<El>,
) {
    let t = &theme.tokens;
    let raw_port = state.modal_edits.local_proxy_port.text.trim();
    let parsed_port = raw_port
        .parse::<u32>()
        .ok()
        .filter(|&p| (1024..=65535).contains(&p))
        .map(|p| p as u16);

    let api = &state.settings.external_controller;
    let has_mcp_conflict = parsed_port.is_some_and(|p| state.mcp_uses_port(p));
    let has_controller_conflict = parsed_port.is_some_and(|p| {
        (api.enabled && api.port == p) || (api.native.enabled && api.native.port == p)
    });

    let inline_error: Option<String> = if parsed_port.is_none() {
        Some(s.controller_port_error.to_string())
    } else if has_mcp_conflict {
        Some(s.mcp_port_conflict.to_owned())
    } else if has_controller_conflict {
        Some(s.controller_conflict.to_string())
    } else {
        state.modal_edits.local_proxy_error.clone()
    };

    let fallback_port = if state.settings.mixed_port > 0 {
        state.settings.mixed_port
    } else {
        2080
    };
    let display_port = parsed_port.unwrap_or(fallback_port);
    let allow_lan = state.modal_edits.local_proxy_allow_lan;
    let http_addr = format!("127.0.0.1:{display_port}");
    let socks_addr = format!("127.0.0.1:{display_port}");
    let http_copy = format!("http://127.0.0.1:{display_port}");
    let socks_copy = format!("socks5://127.0.0.1:{display_port}");

    let copy_row = |key: &str, label: &str, addr: String, copy_val: String| {
        row()
            .key(key)
            .role("button")
            .label(label)
            .w_full()
            .px(16.0)
            .py(12.0)
            .center_y()
            .justify_between()
            .gap(10.0)
            .focusable(true)
            .cursor(Cursor::Pointer)
            .hover_fill(t.hover)
            .press_fill(t.pressed)
            .on_press(move |st: &mut HacAppState, tx: &mut Tx| {
                st.copy_text_with_toast(tx, copy_val.clone());
            })
            .child(text(label).font(theme.ty.body).color(t.text).single_line())
            .child(
                row()
                    .center_y()
                    .gap(6.0)
                    .child(
                        text(addr)
                            .font(theme.ty.mono)
                            .color(t.text_muted)
                            .single_line(),
                    )
                    .child(hac_icon(HacGlyph::Copy, 13.5, t.text_faint, false)),
            )
    };

    let lan_and_endpoints_group = col()
        .w_full()
        .radius(18.0)
        .continuous_corners()
        .clip_rounded(18.0)
        .fill(t.block)
        .child(prism_switch_row(
            theme,
            "modal-local-proxy-allow-lan",
            None,
            s.allow_lan_label,
            None,
            allow_lan,
            false,
            |st: &mut HacAppState| {
                st.modal_edits.local_proxy_allow_lan = !st.modal_edits.local_proxy_allow_lan;
                st.modal_edits.local_proxy_error = None;
            },
        ))
        .child(hairline_divider_inset(theme, 16.0, 0.0))
        .child(copy_row(
            "modal-local-proxy-copy-http",
            "HTTP",
            http_addr,
            http_copy,
        ))
        .child(hairline_divider_inset(theme, 16.0, 0.0))
        .child(copy_row(
            "modal-local-proxy-copy-socks",
            "SOCKS5",
            socks_addr,
            socks_copy,
        ));

    let mut body: Vec<El> = vec![
        labeled_text_input(
            theme,
            &TextFieldSpec::new("modal-local-proxy-port", s.mixed_port_label)
                .placeholder("2080")
                .mono(),
            &state.modal_edits.local_proxy_port,
            |st: &mut HacAppState| {
                st.modal_edits.local_proxy_error = None;
                &mut st.modal_edits.local_proxy_port
            },
        ),
        lan_and_endpoints_group,
    ];

    if let Some(err) = inline_error.as_deref() {
        body.push(inline_alert_banner(
            theme,
            AlertTone::Danger,
            None,
            err,
            None,
        ));
    }

    let can_save = parsed_port.is_some() && !has_controller_conflict && !has_mcp_conflict;
    let footer = vec![
        prism_pill_button(
            theme,
            "modal-local-proxy-cancel",
            s.cancel,
            None,
            PrismButtonVariant::Ghost,
            PrismButtonSize::Md,
            false,
            |st: &mut HacAppState| st.close_modal(),
        ),
        prism_pill_button(
            theme,
            "modal-local-proxy-save",
            s.save,
            Some(HacGlyph::Check),
            PrismButtonVariant::Primary,
            PrismButtonSize::Md,
            !can_save,
            move |st: &mut HacAppState| {
                let Some(next_port) = st
                    .modal_edits
                    .local_proxy_port
                    .text
                    .trim()
                    .parse::<u32>()
                    .ok()
                    .filter(|&p| (1024..=65535).contains(&p))
                    .map(|p| p as u16)
                else {
                    return;
                };
                let next_lan = st.modal_edits.local_proxy_allow_lan;
                let changed =
                    st.settings.mixed_port != next_port || st.settings.allow_lan != next_lan;
                if changed {
                    st.settings.mixed_port = next_port;
                    st.settings.allow_lan = next_lan;
                    st.dispatch(AppCommand::SaveSettings {
                        settings: Box::new(st.settings.clone()),
                        fields: vec!["mixedPort".into(), "allowLan".into()],
                        reload_if_running: true,
                    });
                }
                let saved_msg = st.strings().local_proxy_saved.to_string();
                st.close_modal();
                st.push_toast(ToastTone::Success, saved_msg);
            },
        ),
    ];

    prism_modal_sheet(
        theme,
        "modal-local-proxy",
        s.local_proxy_dialog_title,
        None,
        448.0,
        Some(460.0),
        body,
        footer,
        layer,
    );
}
