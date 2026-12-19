//! Tailscale overlay networking & Cloud Sync (WebDAV / Gist) screens
//! (1:1 Electron Prism detail workspace views).

use hacbox_core_client::TailscaleConfig;
use hacbox_ui::{
    AlertTone, HacGlyph, HacTheme, PrismButtonSize, PrismButtonVariant, SegmentOption, StatusTone,
    TableColumnSpec, TextFieldSpec, UiStrings, empty_state, format_bytes,
    format_timestamp_datetime, hac_icon, hairline_divider, hairline_divider_inset,
    inline_alert_banner, key_value_row, labeled_password_input, labeled_text_input, prism_card,
    prism_group_label, prism_grouped_card, prism_pill_button, prism_segmented_control,
    prism_switch_row, prism_toolbar, prism_top_icon_button, section_header_icon, status_badge,
    table_data_row_static, table_header_row,
};
use rune::{Cx, El, ScrollSpec, Tx, col, el, row, text};

use crate::app_state::{ConfirmDialogState, HacAppState};
use crate::commands::AppCommand;

fn service_detail_header(
    theme: &HacTheme,
    glyph: HacGlyph,
    title: &str,
    subtitle: Option<&str>,
    actions: Vec<El>,
) -> El {
    let t = &theme.tokens;
    let mut copy = col().grow(1.0).shrink().min_w(0.0).gap(2.0).child(
        text(title.to_owned())
            .font(theme.ty.dialog_title)
            .color(t.text)
            .single_line(),
    );
    if let Some(sub) = subtitle.filter(|s| !s.trim().is_empty()) {
        copy = copy.child(
            text(sub.to_owned())
                .font(theme.ty.caption)
                .color(t.text_muted)
                .single_line(),
        );
    }

    let mut hdr = row().w_full().center_y().justify_between().gap(12.0).child(
        row()
            .grow(1.0)
            .shrink()
            .min_w(0.0)
            .center_y()
            .gap(10.0)
            .child(
                el().size(32.0, 32.0)
                    .radius(10.0)
                    .continuous_corners()
                    .fill(t.primary_soft)
                    .center()
                    .child(hac_icon(glyph, 16.0, t.primary, true))
                    .a11y_hidden(),
            )
            .child(copy),
    );

    if !actions.is_empty() {
        hdr = hdr.child(row().center_y().gap(8.0).children(actions));
    }
    hdr
}

fn tailscale_status_label_and_tone(
    backend_state: &str,
    enabled: bool,
    s: &'static UiStrings,
) -> (&'static str, StatusTone) {
    if !enabled && backend_state.trim().is_empty() {
        return (s.tailscale_off, StatusTone::Neutral);
    }
    match backend_state.trim().to_ascii_lowercase().as_str() {
        "running" => (s.tailscale_connected, StatusTone::Success),
        "needslogin" | "needs_login" => (s.tailscale_needs_login, StatusTone::Warning),
        "needsmachineauth" | "needs_approval" => (s.tailscale_needs_approval, StatusTone::Warning),
        "starting" => (s.tailscale_connecting, StatusTone::Info),
        "stopped" | "nostate" | "" => (s.tailscale_idle, StatusTone::Neutral),
        _ => (s.tailscale_failed, StatusTone::Danger),
    }
}

fn build_tailscale_config_from_ui(st: &HacAppState, enabled: bool) -> TailscaleConfig {
    let existing = st.settings.tailscale.clone().unwrap_or_default();
    let hostname = st.tools.ts_hostname_edit.text.trim();
    let control_url = st.tools.ts_control_url_edit.text.trim();
    let auth_key = st.tools.ts_auth_key_edit.text.trim();
    TailscaleConfig {
        enabled,
        hostname: (!hostname.is_empty()).then(|| hostname.to_string()),
        control_url: (!control_url.is_empty()).then(|| control_url.to_string()),
        auth_key: (!auth_key.is_empty()).then(|| auth_key.to_string()),
        ephemeral: Some(st.tools.ts_ephemeral),
        accept_routes: Some(st.tools.ts_accept_routes),
        exit_node: existing.exit_node,
        exit_node_allow_lan_access: Some(st.tools.ts_exit_lan),
        detour_mode: Some(if st.tools.ts_detour_proxy {
            "PROXY".to_string()
        } else {
            "DIRECT".to_string()
        }),
    }
}

pub fn view_tailscale(
    state: &HacAppState,
    theme: &HacTheme,
    s: &'static UiStrings,
    _cx: &mut Cx<HacAppState>,
    _layer: &mut Vec<El>,
) -> El {
    let ts_cfg = state.settings.tailscale.clone().unwrap_or_default();
    let ts_enabled = ts_cfg.enabled;
    let ts_status = &state.tailscale_status;
    let (status_label, status_tone) =
        tailscale_status_label_and_tone(&ts_status.backend_state, ts_enabled, s);

    let logout_title = s.tailscale_sign_out_btn.to_owned();
    let logout_desc = s.tailscale_title.to_owned();
    let confirm_lbl = s.confirm.to_owned();

    let header = service_detail_header(
        theme,
        HacGlyph::Tailscale,
        s.tailscale_title,
        Some(status_label),
        vec![
            prism_pill_button(
                theme,
                "ts-refresh",
                s.refresh,
                Some(HacGlyph::Sync),
                PrismButtonVariant::Secondary,
                PrismButtonSize::Sm,
                false,
                |st: &mut HacAppState| st.dispatch(AppCommand::RefreshTailscale),
            ),
            prism_pill_button(
                theme,
                "ts-logout-btn",
                s.tailscale_sign_out_btn,
                Some(HacGlyph::Logout),
                PrismButtonVariant::Danger,
                PrismButtonSize::Sm,
                !ts_status.running && ts_status.self_peer.is_none(),
                move |st: &mut HacAppState| {
                    st.open_confirm(ConfirmDialogState {
                        title: logout_title.clone(),
                        description: logout_desc.clone(),
                        confirm_label: confirm_lbl.clone(),
                        destructive: true,
                        on_confirm: AppCommand::TailscaleLogout,
                    });
                },
            ),
        ],
    );

    let enable_card = prism_grouped_card(
        theme,
        false,
        vec![prism_switch_row(
            theme,
            "ts-enable-toggle",
            Some(HacGlyph::Tailscale),
            s.tailscale_enable_label,
            ts_status.network_name.as_deref(),
            ts_enabled,
            false,
            |st: &mut HacAppState| {
                let next_enabled = !st.settings.tailscale.as_ref().is_some_and(|t| t.enabled);
                let cfg = build_tailscale_config_from_ui(st, next_enabled);
                st.settings.tailscale = Some(cfg.clone());
                st.dispatch(AppCommand::TailscaleLogin { config: cfg });
            },
        )],
    );

    let tabs = prism_segmented_control(
        theme,
        "ts-tab-seg",
        &[
            SegmentOption::with_glyph(s.tailscale_tab_status, HacGlyph::Monitor),
            SegmentOption::with_glyph(s.tailscale_tab_settings, HacGlyph::Settings),
        ],
        state.tools.ts_tab.min(1),
        false,
        |st: &mut HacAppState, idx| st.tools.ts_tab = idx.min(1),
    );

    let mut content = col()
        .key("page-tailscale")
        .w_full()
        .gap(16.0)
        .child(header)
        .child(enable_card)
        .child(prism_toolbar(
            vec![tabs],
            vec![status_badge(theme, status_label, status_tone)],
        ));

    if let Some(err) = ts_status.error.as_deref().filter(|e| !e.trim().is_empty()) {
        content = content.child(
            inline_alert_banner(
                theme,
                AlertTone::Danger,
                Some(s.tailscale_failed),
                err,
                None,
            )
            .key("ts-error-banner"),
        );
    }

    if let Some(auth_url) = ts_status
        .auth_url
        .as_deref()
        .filter(|u| !u.trim().is_empty())
    {
        let open_url = auth_url.to_string();
        let copy_url = auth_url.to_string();
        content = content.child(
            inline_alert_banner(
                theme,
                AlertTone::Warning,
                Some(s.tailscale_needs_login),
                auth_url,
                Some(
                    row()
                        .center_y()
                        .gap(8.0)
                        .child(prism_pill_button(
                            theme,
                            "ts-open-login-url",
                            s.tailscale_open_browser_login,
                            Some(HacGlyph::Link),
                            PrismButtonVariant::Primary,
                            PrismButtonSize::Sm,
                            false,
                            move |st: &mut HacAppState| {
                                st.dispatch(AppCommand::OpenExternalUrl(open_url.clone()));
                            },
                        ))
                        .child(prism_pill_button(
                            theme,
                            "ts-copy-login-url",
                            s.tailscale_copy_login_link,
                            Some(HacGlyph::Copy),
                            PrismButtonVariant::Secondary,
                            PrismButtonSize::Sm,
                            false,
                            move |st: &mut HacAppState, tx: &mut Tx| {
                                st.copy_text_with_toast(tx, copy_url.clone());
                            },
                        )),
                ),
            )
            .key("ts-auth-url-banner"),
        );
    }

    if state.tools.ts_tab == 0 {
        let mut status_rows = vec![section_header_icon(
            theme,
            Some(HacGlyph::Info),
            s.tailscale_tab_status,
            None,
        )];
        if let Some(self_peer) = &ts_status.self_peer {
            let self_ip = self_peer
                .tailscale_ips
                .first()
                .cloned()
                .unwrap_or_else(|| "--".to_string());
            status_rows.push(key_value_row(
                theme,
                s.tailscale_hostname_label,
                &self_peer.host_name,
                false,
                None,
            ));
            let self_ip_copy = self_ip.clone();
            status_rows.push(key_value_row(
                theme,
                "Tailscale IP",
                &self_ip,
                true,
                Some(prism_pill_button(
                    theme,
                    "ts-copy-self-ip",
                    s.copy_ip,
                    Some(HacGlyph::Copy),
                    PrismButtonVariant::Ghost,
                    PrismButtonSize::Sm,
                    false,
                    move |st: &mut HacAppState, tx: &mut Tx| {
                        st.copy_text_with_toast(tx, self_ip_copy.clone());
                    },
                )),
            ));
        }
        if let Some(magic) = ts_status
            .magic_dns_suffix
            .as_deref()
            .filter(|m| !m.trim().is_empty())
        {
            status_rows.push(key_value_row(
                theme,
                s.tailscale_magic_dns_label,
                magic,
                true,
                None,
            ));
        }
        let exit_display = ts_status
            .exit_node
            .as_ref()
            .map(|p| p.host_name.as_str())
            .or_else(|| ts_cfg.exit_node.as_deref().filter(|e| !e.trim().is_empty()))
            .unwrap_or(s.tailscale_exit_node_none);
        let has_exit = ts_status.exit_node.is_some()
            || ts_cfg
                .exit_node
                .as_deref()
                .is_some_and(|e| !e.trim().is_empty());
        status_rows.push(key_value_row(
            theme,
            s.tailscale_exit_node_label,
            exit_display,
            false,
            has_exit.then(|| {
                prism_pill_button(
                    theme,
                    "ts-clear-exit-node",
                    s.tailscale_exit_node_none,
                    Some(HacGlyph::Close),
                    PrismButtonVariant::Ghost,
                    PrismButtonSize::Sm,
                    false,
                    |st: &mut HacAppState| {
                        st.dispatch(AppCommand::TailscaleSetExitNode {
                            stable_id: String::new(),
                            exit_node: String::new(),
                        });
                    },
                )
            }),
        ));

        content = content.child(prism_card(theme, status_rows).key("ts-status-card"));

        if ts_status.peers.is_empty() {
            content = content.child(
                empty_state(
                    theme,
                    s.tailscale_devices_section,
                    s.tailscale_no_peers,
                    None,
                )
                .key("ts-peers-empty"),
            );
        } else {
            let cols = [
                TableColumnSpec::flex(s.ts_col_device, 1.5),
                TableColumnSpec::fixed("IP", 122.0),
                TableColumnSpec::fixed(s.tailscale_peer_os_label, 80.0),
                TableColumnSpec::fixed(s.ts_col_status, 86.0),
                TableColumnSpec::fixed("Ping", 108.0),
                TableColumnSpec::fixed_right(s.tailscale_exit_node_label, 120.0),
            ];

            let mut peers_col = col()
                .key("ts-peers-scroll")
                .w_full()
                .max_h(400.0)
                .gap(2.0)
                .scroll(ScrollSpec::default());

            for (idx, peer) in ts_status.peers.iter().enumerate() {
                let peer_ip = peer
                    .tailscale_ips
                    .first()
                    .cloned()
                    .unwrap_or_else(|| "--".to_string());
                let ping_label = state
                    .tailscale_pings
                    .get(&peer_ip)
                    .map(|res| {
                        if let Some(err) = res.error.as_deref().filter(|e| !e.is_empty()) {
                            err.to_string()
                        } else {
                            let ms = if res.latency_ms.is_finite() && res.latency_ms >= 0.0 {
                                format!("{}ms", res.latency_ms.round() as i64)
                            } else {
                                "--".to_string()
                            };
                            if res.is_direct {
                                format!("{ms} (P2P)")
                            } else {
                                let derp = res.derp_region_code.as_deref().unwrap_or("DERP");
                                format!("{ms} ({derp})")
                            }
                        }
                    })
                    .unwrap_or_else(|| s.tailscale_ping_btn.to_owned());

                let ping_ip = peer_ip.clone();
                let ping_disabled = peer_ip == "--" || !peer.online;

                let exit_cell = if peer.exit_node_option || peer.exit_node {
                    let is_active = peer.exit_node;
                    let stable_id = peer.stable_id.clone();
                    let exit_ip = peer_ip.clone();
                    prism_pill_button(
                        theme,
                        format!("ts-peer-exit-{idx}"),
                        if is_active {
                            s.tailscale_exit_node_none
                        } else {
                            s.tailscale_exit_node_label
                        },
                        None,
                        if is_active {
                            PrismButtonVariant::Primary
                        } else {
                            PrismButtonVariant::Secondary
                        },
                        PrismButtonSize::Sm,
                        false,
                        move |st: &mut HacAppState| {
                            if is_active {
                                st.dispatch(AppCommand::TailscaleSetExitNode {
                                    stable_id: String::new(),
                                    exit_node: String::new(),
                                });
                            } else {
                                st.dispatch(AppCommand::TailscaleSetExitNode {
                                    stable_id: stable_id.clone(),
                                    exit_node: exit_ip.clone(),
                                });
                            }
                        },
                    )
                } else {
                    text("--")
                        .font(theme.ty.caption)
                        .color(theme.tokens.text_faint)
                        .single_line()
                };

                peers_col = peers_col.child(table_data_row_static(
                    theme,
                    format!("ts-peer-row-{idx}"),
                    &cols,
                    vec![
                        text(peer.host_name.clone())
                            .font(theme.ty.body_medium)
                            .color(theme.tokens.text)
                            .truncate(),
                        text(peer_ip)
                            .font(theme.ty.mono_sm)
                            .color(theme.tokens.text_muted)
                            .truncate(),
                        text(peer.os.clone().unwrap_or_else(|| "--".to_string()))
                            .font(theme.ty.caption)
                            .color(theme.tokens.text_muted)
                            .truncate(),
                        status_badge(
                            theme,
                            if peer.online {
                                s.ts_status_online
                            } else {
                                s.ts_status_offline
                            },
                            if peer.online {
                                StatusTone::Success
                            } else {
                                StatusTone::Neutral
                            },
                        ),
                        prism_pill_button(
                            theme,
                            format!("ts-peer-ping-{idx}"),
                            ping_label,
                            Some(HacGlyph::Bolt),
                            PrismButtonVariant::Ghost,
                            PrismButtonSize::Sm,
                            ping_disabled,
                            move |st: &mut HacAppState| {
                                st.dispatch(AppCommand::TailscalePing {
                                    peer_ip: ping_ip.clone(),
                                    timeout_ms: 4000,
                                });
                            },
                        ),
                        exit_cell,
                    ],
                    idx % 2 == 1,
                ));
            }

            content = content.child(
                prism_card(
                    theme,
                    vec![
                        section_header_icon(
                            theme,
                            Some(HacGlyph::Monitor),
                            s.tailscale_devices_section,
                            Some(status_badge(
                                theme,
                                ts_status.peers.len().to_string(),
                                StatusTone::Neutral,
                            )),
                        ),
                        table_header_row(theme, &cols),
                        peers_col,
                    ],
                )
                .key("ts-peers-card"),
            );
        }
    } else {
        // Settings / Auth Configuration tab
        let auth_key_row = row()
            .w_full()
            .gap(8.0)
            .center_y()
            .child(
                col()
                    .grow(1.0)
                    .shrink()
                    .min_w(0.0)
                    .child(labeled_password_input(
                        theme,
                        &TextFieldSpec::new("ts-auth-key-input", s.tailscale_auth_key_label)
                            .placeholder("tskey-auth-...")
                            .mono(),
                        &state.tools.ts_auth_key_edit,
                        state.tools.ts_auth_key_revealed,
                        |st: &mut HacAppState| &mut st.tools.ts_auth_key_edit,
                    )),
            )
            .child(col().pt(20.0).child(prism_top_icon_button(
                theme,
                "ts-auth-key-reveal",
                if state.tools.ts_auth_key_revealed {
                    HacGlyph::EyeOff
                } else {
                    HacGlyph::Eye
                },
                "Toggle Auth Key Visibility",
                state.tools.ts_auth_key_revealed,
                false,
                |st: &mut HacAppState| {
                    st.tools.ts_auth_key_revealed = !st.tools.ts_auth_key_revealed;
                },
            )));

        let detour_row = row()
            .w_full()
            .px(18.0)
            .py(10.0)
            .center_y()
            .justify_between()
            .gap(12.0)
            .child(
                text(s.tailscale_detour_label)
                    .font(theme.ty.row_title)
                    .color(theme.tokens.text),
            )
            .child(prism_segmented_control(
                theme,
                "ts-detour-seg",
                &[
                    SegmentOption::new(s.tailscale_detour_direct),
                    SegmentOption::new(s.tailscale_detour_proxy),
                ],
                usize::from(state.tools.ts_detour_proxy),
                false,
                |st: &mut HacAppState, idx| st.tools.ts_detour_proxy = idx == 1,
            ));

        let form_card = prism_card(
            theme,
            vec![
                section_header_icon(theme, Some(HacGlyph::Key), s.tailscale_tab_settings, None),
                labeled_text_input(
                    theme,
                    &TextFieldSpec::new("ts-hostname-input", s.tailscale_hostname_label)
                        .placeholder("hacbox-desktop")
                        .mono(),
                    &state.tools.ts_hostname_edit,
                    |st: &mut HacAppState| &mut st.tools.ts_hostname_edit,
                ),
                labeled_text_input(
                    theme,
                    &TextFieldSpec::new("ts-control-url-input", s.tailscale_control_url_label)
                        .placeholder("https://controlplane.tailscale.com")
                        .mono(),
                    &state.tools.ts_control_url_edit,
                    |st: &mut HacAppState| &mut st.tools.ts_control_url_edit,
                ),
                auth_key_row,
            ],
        );

        let toggles_card = prism_grouped_card(
            theme,
            false,
            vec![
                prism_switch_row(
                    theme,
                    "ts-ephemeral-toggle",
                    None,
                    s.tailscale_ephemeral_label,
                    None,
                    state.tools.ts_ephemeral,
                    false,
                    |st: &mut HacAppState| st.tools.ts_ephemeral = !st.tools.ts_ephemeral,
                ),
                hairline_divider_inset(theme, 18.0, 18.0),
                prism_switch_row(
                    theme,
                    "ts-accept-routes-toggle",
                    None,
                    s.tailscale_accept_routes_label,
                    None,
                    state.tools.ts_accept_routes,
                    false,
                    |st: &mut HacAppState| st.tools.ts_accept_routes = !st.tools.ts_accept_routes,
                ),
                hairline_divider_inset(theme, 18.0, 18.0),
                prism_switch_row(
                    theme,
                    "ts-exit-lan-toggle",
                    None,
                    s.tailscale_exit_lan_label,
                    None,
                    state.tools.ts_exit_lan,
                    false,
                    |st: &mut HacAppState| st.tools.ts_exit_lan = !st.tools.ts_exit_lan,
                ),
                hairline_divider_inset(theme, 18.0, 18.0),
                detour_row,
            ],
        );

        let save_bar = prism_toolbar(
            vec![],
            vec![prism_pill_button(
                theme,
                "ts-save-settings-btn",
                s.tailscale_save_settings,
                Some(HacGlyph::Check),
                PrismButtonVariant::Primary,
                PrismButtonSize::Md,
                false,
                |st: &mut HacAppState| {
                    let enabled = st.settings.tailscale.as_ref().is_some_and(|t| t.enabled);
                    let cfg = build_tailscale_config_from_ui(st, enabled);
                    st.settings.tailscale = Some(cfg.clone());
                    st.dispatch(AppCommand::TailscaleLogin { config: cfg });
                },
            )],
        );

        content = content
            .child(form_card.key("ts-settings-card"))
            .child(toggles_card)
            .child(save_bar);
    }

    content
}

fn sync_provider_index(raw: &str) -> usize {
    match raw.trim().to_ascii_uppercase().as_str() {
        "WEBDAV" => 1,
        "GIST" => 2,
        _ => 0,
    }
}

fn save_cloud_sync_settings(st: &mut HacAppState) {
    st.settings.webdav_url = st.tools.sync_url_edit.text.trim().to_string();
    st.settings.webdav_username = st.tools.sync_user_edit.text.trim().to_string();
    st.settings.webdav_password = st.tools.sync_pass_edit.text.clone();
    st.settings.sync_encryption_password = st.tools.sync_enc_pass_edit.text.clone();
    let fname = st.tools.sync_file_edit.text.trim();
    st.settings.sync_file_name = if fname.is_empty() {
        "hacbox-backup.json".to_string()
    } else {
        fname.to_string()
    };
    st.dispatch(AppCommand::SaveSettings {
        settings: Box::new(st.settings.clone()),
        fields: vec![
            "syncProvider".into(),
            "webdavUrl".into(),
            "webdavUsername".into(),
            "webdavPassword".into(),
            "syncEncryptionPassword".into(),
            "syncFileName".into(),
        ],
        reload_if_running: false,
    });
}

pub fn view_cloud_sync(
    state: &HacAppState,
    theme: &HacTheme,
    s: &'static UiStrings,
    _cx: &mut Cx<HacAppState>,
    _layer: &mut Vec<El>,
) -> El {
    let provider_idx = sync_provider_index(&state.settings.sync_provider);
    let provider_active = provider_idx != 0;
    let busy = state.cloud_sync_busy;

    let last_sync_display = if state.settings.sync_last_at_ms > 0 {
        format!(
            "{} ({})",
            format_timestamp_datetime(state.settings.sync_last_at_ms),
            if state.settings.sync_last_device.is_empty() {
                "-"
            } else {
                state.settings.sync_last_device.as_str()
            }
        )
    } else {
        s.cloud_sync_never.to_owned()
    };

    let restore_title = s.cloud_sync_download.to_owned();
    let restore_desc = format!("{} -> {}", s.cloud_sync_title, s.confirm);
    let confirm_lbl = s.confirm.to_owned();

    let header = service_detail_header(
        theme,
        HacGlyph::Cloud,
        s.cloud_sync_title,
        Some(&last_sync_display),
        vec![
            prism_pill_button(
                theme,
                "sync-test",
                s.cloud_sync_test_btn,
                Some(HacGlyph::Bolt),
                PrismButtonVariant::Secondary,
                PrismButtonSize::Sm,
                busy || !provider_active,
                |st: &mut HacAppState| {
                    save_cloud_sync_settings(st);
                    st.dispatch(AppCommand::CloudSyncTest);
                },
            ),
            prism_pill_button(
                theme,
                "sync-inspect",
                s.refresh,
                Some(HacGlyph::Sync),
                PrismButtonVariant::Secondary,
                PrismButtonSize::Sm,
                busy || !provider_active,
                |st: &mut HacAppState| {
                    save_cloud_sync_settings(st);
                    st.dispatch(AppCommand::CloudSyncInspect);
                },
            ),
        ],
    );

    let sync_actions_bar = prism_toolbar(
        vec![],
        vec![
            prism_pill_button(
                theme,
                "sync-upload",
                s.cloud_sync_upload,
                Some(HacGlyph::ArrowUp),
                PrismButtonVariant::Primary,
                PrismButtonSize::Sm,
                busy || !provider_active,
                |st: &mut HacAppState| {
                    save_cloud_sync_settings(st);
                    st.dispatch(AppCommand::CloudSyncUpload);
                },
            ),
            prism_pill_button(
                theme,
                "sync-download",
                s.cloud_sync_download,
                Some(HacGlyph::Download),
                PrismButtonVariant::Secondary,
                PrismButtonSize::Sm,
                busy || !provider_active,
                move |st: &mut HacAppState| {
                    save_cloud_sync_settings(st);
                    st.open_confirm(ConfirmDialogState {
                        title: restore_title.clone(),
                        description: restore_desc.clone(),
                        confirm_label: confirm_lbl.clone(),
                        destructive: true,
                        on_confirm: AppCommand::CloudSyncDownload,
                    });
                },
            ),
        ],
    );

    let provider_seg = prism_segmented_control(
        theme,
        "sync-provider-seg",
        &[
            SegmentOption::new(s.off_label),
            SegmentOption::new(s.cloud_sync_webdav),
            SegmentOption::new(s.cloud_sync_gist),
        ],
        provider_idx,
        true,
        |st: &mut HacAppState, idx| {
            st.settings.sync_provider = match idx {
                1 => "WEBDAV".to_string(),
                2 => "GIST".to_string(),
                _ => "NONE".to_string(),
            };
            st.dispatch(AppCommand::SaveSettings {
                settings: Box::new(st.settings.clone()),
                fields: vec!["syncProvider".into()],
                reload_if_running: false,
            });
        },
    );

    let provider_card = prism_card(
        theme,
        vec![
            section_header_icon(
                theme,
                Some(HacGlyph::Cloud),
                s.cloud_sync_provider,
                Some(status_badge(
                    theme,
                    if busy {
                        "Syncing..."
                    } else if provider_active {
                        state.settings.sync_provider.as_str()
                    } else {
                        s.off_label
                    },
                    if provider_active {
                        StatusTone::Info
                    } else {
                        StatusTone::Neutral
                    },
                )),
            ),
            provider_seg,
            key_value_row(
                theme,
                s.cloud_sync_last_sync,
                &last_sync_display,
                false,
                None,
            ),
            hairline_divider(theme),
            sync_actions_bar,
        ],
    )
    .key("sync-provider-card");

    let mut page = col()
        .key("page-cloud-sync")
        .w_full()
        .gap(16.0)
        .child(header)
        .child(provider_card);

    if provider_active {
        let is_gist = provider_idx == 2;
        let pass_row = row()
            .w_full()
            .gap(8.0)
            .center_y()
            .child(
                col()
                    .grow(1.0)
                    .shrink()
                    .min_w(0.0)
                    .child(labeled_password_input(
                        theme,
                        &TextFieldSpec::new(
                            "sync-pass-input",
                            if is_gist {
                                s.cloud_sync_gist_token
                            } else {
                                s.cloud_sync_webdav_pass
                            },
                        )
                        .mono(),
                        &state.tools.sync_pass_edit,
                        state.tools.sync_pass_revealed,
                        |st: &mut HacAppState| &mut st.tools.sync_pass_edit,
                    )),
            )
            .child(col().pt(20.0).child(prism_top_icon_button(
                theme,
                "sync-pass-reveal",
                if state.tools.sync_pass_revealed {
                    HacGlyph::EyeOff
                } else {
                    HacGlyph::Eye
                },
                "Toggle Password Visibility",
                state.tools.sync_pass_revealed,
                false,
                |st: &mut HacAppState| {
                    st.tools.sync_pass_revealed = !st.tools.sync_pass_revealed;
                },
            )));

        let enc_row = row()
            .w_full()
            .gap(8.0)
            .center_y()
            .child(
                col()
                    .grow(1.0)
                    .shrink()
                    .min_w(0.0)
                    .child(labeled_password_input(
                        theme,
                        &TextFieldSpec::new("sync-enc-input", s.cloud_sync_encrypt_key)
                            .placeholder("Optional AES-256-GCM passphrase")
                            .mono(),
                        &state.tools.sync_enc_pass_edit,
                        state.tools.sync_enc_revealed,
                        |st: &mut HacAppState| &mut st.tools.sync_enc_pass_edit,
                    )),
            )
            .child(col().pt(20.0).child(prism_top_icon_button(
                theme,
                "sync-enc-reveal",
                if state.tools.sync_enc_revealed {
                    HacGlyph::EyeOff
                } else {
                    HacGlyph::Eye
                },
                "Toggle Encryption Key Visibility",
                state.tools.sync_enc_revealed,
                false,
                |st: &mut HacAppState| {
                    st.tools.sync_enc_revealed = !st.tools.sync_enc_revealed;
                },
            )));

        let mut form_fields = vec![
            section_header_icon(
                theme,
                Some(HacGlyph::Key),
                if is_gist {
                    s.cloud_sync_gist
                } else {
                    s.cloud_sync_webdav
                },
                None,
            ),
            labeled_text_input(
                theme,
                &TextFieldSpec::new(
                    "sync-url-input",
                    if is_gist {
                        s.cloud_sync_gist_id
                    } else {
                        s.cloud_sync_webdav_url
                    },
                )
                .placeholder(if is_gist {
                    "Gist ID (leave blank to create)"
                } else {
                    "https://dav.example.com/hacbox/"
                })
                .mono(),
                &state.tools.sync_url_edit,
                |st: &mut HacAppState| &mut st.tools.sync_url_edit,
            ),
        ];

        if !is_gist {
            form_fields.push(labeled_text_input(
                theme,
                &TextFieldSpec::new("sync-user-input", s.cloud_sync_webdav_user)
                    .placeholder("username"),
                &state.tools.sync_user_edit,
                |st: &mut HacAppState| &mut st.tools.sync_user_edit,
            ));
        }

        form_fields.push(pass_row);
        form_fields.push(enc_row);
        form_fields.push(labeled_text_input(
            theme,
            &TextFieldSpec::new("sync-file-input", s.cloud_backup_filename)
                .placeholder("hacbox-backup.json")
                .mono(),
            &state.tools.sync_file_edit,
            |st: &mut HacAppState| &mut st.tools.sync_file_edit,
        ));
        form_fields.push(prism_toolbar(
            vec![],
            vec![prism_pill_button(
                theme,
                "sync-save-btn",
                s.save,
                Some(HacGlyph::Check),
                PrismButtonVariant::Primary,
                PrismButtonSize::Md,
                busy,
                |st: &mut HacAppState| save_cloud_sync_settings(st),
            )],
        ));

        page = page.child(prism_card(theme, form_fields).key("sync-form-card"));
    }

    if let Some(meta) = &state.cloud_remote_meta {
        let meta_card = col()
            .w_full()
            .child(prism_group_label(theme, s.cloud_remote_snapshot))
            .child(prism_card(
                theme,
                vec![
                    section_header_icon(
                        theme,
                        Some(HacGlyph::Cloud),
                        s.cloud_remote_snapshot,
                        Some(status_badge(
                            theme,
                            if meta.exists {
                                s.cloud_sync_status_ok
                            } else {
                                s.cloud_sync_never
                            },
                            if meta.exists {
                                StatusTone::Success
                            } else {
                                StatusTone::Neutral
                            },
                        )),
                    ),
                    key_value_row(
                        theme,
                        "Updated",
                        format_timestamp_datetime(meta.updated_at_ms),
                        true,
                        None,
                    ),
                    key_value_row(
                        theme,
                        "Device / Platform",
                        format!("{} ({})", meta.device_name, meta.platform),
                        false,
                        None,
                    ),
                    key_value_row(
                        theme,
                        "Contents",
                        format!(
                            "{} groups · {} nodes · {} rules ({})",
                            meta.group_count,
                            meta.profile_count,
                            meta.rule_count,
                            format_bytes(meta.size_bytes.max(0) as u64)
                        ),
                        false,
                        Some(status_badge(
                            theme,
                            if meta.encrypted { "Encrypted" } else { "Plain" },
                            if meta.encrypted {
                                StatusTone::Success
                            } else {
                                StatusTone::Warning
                            },
                        )),
                    ),
                ],
            ));
        page = page.child(meta_card.key("sync-meta-card"));
    }

    page
}
