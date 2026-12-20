//! Full interactive Rune modal overlays for all 11 `ActiveModal` variants.

use hacbox_core_client::{PolicyGroup, ProxyConfig, ProxyProfile, RoutingRule, RuleSetEntry};
use hacbox_platform::PlatformKind;
use hacbox_ui::{
    AlertTone, DashboardStyleKind, HacGlyph, HacTheme, ModalSheetSpec, PrismButtonSize,
    PrismButtonVariant, ResolvedLocale, StatusTone, TextFieldSpec, ToastTone, UiStrings,
    action_bar, chip_row, collapsible_section, dashboard_style_card, empty_state, filter_chip,
    format_bytes, format_timestamp_datetime, hac_icon, hairline_divider, inline_alert_banner,
    key_value_row, labeled_password_input, labeled_text_input, labeled_textarea, modal_sheet,
    pill_button, prism_card, prism_pill_button, progress_bar, protocol_color_badge, section_title,
    segmented_control, setting_toggle_row, status_badge, tiny_tag_pill,
};
use rune::{Color, Cursor, Cx, El, ScrollSpec, Tx, col, el, row, text};

use crate::app_state::{
    ActiveModal, ChainEditorDraft, DashboardStyle, HacAppState, ImportDraft, NavPage,
    NodeEditorDraft, OverridesDraft, PolicyGroupDraft, RoutingRuleDraft,
};
use crate::commands::AppCommand;

const NODE_PROTOCOLS: [&str; 10] = [
    "VLESS",
    "VMESS",
    "TROJAN",
    "SHADOWSOCKS",
    "HYSTERIA2",
    "TUIC",
    "WIREGUARD",
    "ANYTLS",
    "SOCKS5",
    "HTTP",
];

#[allow(clippy::too_many_arguments)]
fn prism_modal_sheet(
    theme: &HacTheme,
    key: &str,
    title: &str,
    subtitle: Option<&str>,
    width: f32,
    max_height: Option<f32>,
    body: Vec<El>,
    footer: Vec<El>,
    layer: &mut Vec<El>,
) {
    let mut spec = ModalSheetSpec::new(key, title, true).width(width);
    if let Some(sub) = subtitle.filter(|s| !s.trim().is_empty()) {
        spec = spec.subtitle(sub);
    }
    let body_cap = max_height
        .map(|h| (h - 148.0).clamp(200.0, 560.0))
        .unwrap_or(500.0);
    let scroll_body = col()
        .key(format!("{key}-body-scroll"))
        .w_full()
        .max_h(body_cap)
        .gap(12.0)
        .scroll(ScrollSpec::default())
        .children(body);

    modal_sheet(
        theme,
        &spec,
        vec![scroll_body],
        footer,
        |st: &mut HacAppState| st.close_modal(),
        layer,
    );
}

/// Renders the currently active modal into `layer` (overlays above the main layout).
pub fn view_active_modal(
    state: &HacAppState,
    theme: &HacTheme,
    s: &'static UiStrings,
    _cx: &mut Cx<HacAppState>,
    layer: &mut Vec<El>,
) {
    match &state.modal {
        ActiveModal::None => {}
        ActiveModal::NodeEditor(draft) => view_node_editor_modal(state, draft, theme, s, layer),
        ActiveModal::ChainEditor(draft) => view_chain_editor_modal(state, draft, theme, s, layer),
        ActiveModal::ImportDialog(draft) => view_import_modal(state, draft, theme, s, layer),
        ActiveModal::OverridesEditor(draft) => view_overrides_modal(state, draft, theme, s, layer),
        ActiveModal::PolicyGroupEditor(draft) => {
            view_policy_group_modal(state, draft, theme, s, layer);
        }
        ActiveModal::RoutingRuleEditor(draft) => {
            view_routing_rule_modal(state, draft, theme, s, layer);
        }
        ActiveModal::RuleSetsDialog => view_rule_sets_modal(state, theme, s, layer),
        ActiveModal::Onboarding => view_onboarding_modal(state, theme, s, layer),
        ActiveModal::StartupUpdate => view_startup_update_modal(state, theme, s, layer),
        ActiveModal::StylePicker => view_style_picker_modal(state, theme, s, layer),
        ActiveModal::ModeGuide => view_mode_guide_modal(state, theme, s, layer),
        ActiveModal::Confirm(cfg) => {
            let cmd = cfg.on_confirm.clone();
            let spec = ModalSheetSpec::new("modal-confirm", &cfg.title, true).width(400.0);
            let body = vec![
                text(cfg.description.clone())
                    .font(theme.ty.body)
                    .color(theme.tokens.text_muted)
                    .wrap()
                    .w_full(),
            ];
            let footer = vec![
                prism_pill_button(
                    theme,
                    "modal-confirm-cancel",
                    s.cancel,
                    None,
                    PrismButtonVariant::Ghost,
                    PrismButtonSize::Md,
                    false,
                    |st: &mut HacAppState| st.close_modal(),
                ),
                prism_pill_button(
                    theme,
                    "modal-confirm-confirm",
                    cfg.confirm_label.clone(),
                    Some(if cfg.destructive {
                        HacGlyph::Delete
                    } else {
                        HacGlyph::Check
                    }),
                    if cfg.destructive {
                        PrismButtonVariant::Danger
                    } else {
                        PrismButtonVariant::Primary
                    },
                    PrismButtonSize::Md,
                    false,
                    move |st: &mut HacAppState| {
                        st.close_modal();
                        st.dispatch(cmd.clone());
                    },
                ),
            ];
            modal_sheet(
                theme,
                &spec,
                body,
                footer,
                |st: &mut HacAppState| st.close_modal(),
                layer,
            );
        }
    }
}

fn view_node_editor_modal(
    state: &HacAppState,
    draft: &NodeEditorDraft,
    theme: &HacTheme,
    s: &'static UiStrings,
    layer: &mut Vec<El>,
) {
    let is_edit = draft.id > 0;
    let title = if is_edit { s.edit_node } else { s.add_node };
    let active_proto = if draft.protocol.trim().is_empty() {
        "VLESS"
    } else {
        draft.protocol.as_str()
    };

    let proto_chips = chip_row(
        NODE_PROTOCOLS
            .iter()
            .map(|proto| {
                let p = *proto;
                filter_chip(
                    theme,
                    format!("modal-node-proto-{p}"),
                    p,
                    None,
                    active_proto.eq_ignore_ascii_case(p),
                    move |st: &mut HacAppState| {
                        if let ActiveModal::NodeEditor(ref mut d) = st.modal {
                            d.protocol = p.to_string();
                        }
                    },
                )
            })
            .collect(),
    );

    let auth_label = if matches!(
        active_proto.to_ascii_uppercase().as_str(),
        "VLESS" | "VMESS" | "TUIC"
    ) {
        s.node_uuid_label
    } else {
        s.node_password_label
    };

    let auth_row = row()
        .w_full()
        .gap(8.0)
        .child(
            col()
                .grow(1.0)
                .shrink()
                .min_w(0.0)
                .child(labeled_password_input(
                    theme,
                    &TextFieldSpec::new("modal-node-auth", auth_label).mono(),
                    &state.modal_edits.node_auth,
                    state.modal_edits.node_auth_revealed,
                    |st: &mut HacAppState| &mut st.modal_edits.node_auth,
                )),
        )
        .child(col().pt(20.0).child(pill_button(
            theme,
            "modal-node-auth-reveal",
            if state.modal_edits.node_auth_revealed {
                "Hide"
            } else {
                "Show"
            },
            false,
            false,
            |st: &mut HacAppState| {
                st.modal_edits.node_auth_revealed = !st.modal_edits.node_auth_revealed;
            },
        )));

    let body = vec![
        col()
            .w_full()
            .gap(4.0)
            .child(
                text(s.node_protocol_label)
                    .font(theme.kit.ty.small_medium)
                    .color(theme.tokens.text_muted),
            )
            .child(proto_chips),
        labeled_text_input(
            theme,
            &TextFieldSpec::new("modal-node-name", s.node_remark_label).placeholder("HK-01 · IEPL"),
            &state.modal_edits.node_name,
            |st: &mut HacAppState| &mut st.modal_edits.node_name,
        ),
        row()
            .w_full()
            .gap(10.0)
            .child(
                col()
                    .grow(2.0)
                    .shrink()
                    .min_w(0.0)
                    .child(labeled_text_input(
                        theme,
                        &TextFieldSpec::new("modal-node-server", s.node_server_label)
                            .placeholder("node.example.com")
                            .mono(),
                        &state.modal_edits.node_server,
                        |st: &mut HacAppState| &mut st.modal_edits.node_server,
                    )),
            )
            .child(
                col()
                    .grow(1.0)
                    .shrink()
                    .min_w(0.0)
                    .child(labeled_text_input(
                        theme,
                        &TextFieldSpec::new("modal-node-port", s.node_port_label)
                            .placeholder("443")
                            .mono(),
                        &state.modal_edits.node_port,
                        |st: &mut HacAppState| &mut st.modal_edits.node_port,
                    )),
            ),
        auth_row,
        row()
            .w_full()
            .gap(10.0)
            .child(
                col()
                    .grow(1.0)
                    .shrink()
                    .min_w(0.0)
                    .child(labeled_text_input(
                        theme,
                        &TextFieldSpec::new("modal-node-user", s.node_username_label).mono(),
                        &state.modal_edits.node_username,
                        |st: &mut HacAppState| &mut st.modal_edits.node_username,
                    )),
            )
            .child(
                col()
                    .grow(1.0)
                    .shrink()
                    .min_w(0.0)
                    .child(labeled_text_input(
                        theme,
                        &TextFieldSpec::new("modal-node-method", s.node_cipher_label)
                            .placeholder("aes-256-gcm")
                            .mono(),
                        &state.modal_edits.node_method,
                        |st: &mut HacAppState| &mut st.modal_edits.node_method,
                    )),
            ),
        labeled_text_input(
            theme,
            &TextFieldSpec::new("modal-node-transport", s.node_transport_label)
                .placeholder("tcp / ws / grpc / httpupgrade")
                .mono(),
            &state.modal_edits.node_transport,
            |st: &mut HacAppState| &mut st.modal_edits.node_transport,
        ),
        hairline_divider(theme),
        section_title(theme, s.node_tls_section, None),
        setting_toggle_row(
            theme,
            "modal-node-tls-toggle",
            s.node_enable_tls,
            None,
            draft.tls_enabled,
            false,
            |st: &mut HacAppState| {
                if let ActiveModal::NodeEditor(ref mut d) = st.modal {
                    d.tls_enabled = !d.tls_enabled;
                }
            },
        ),
        labeled_text_input(
            theme,
            &TextFieldSpec::new("modal-node-sni", s.node_sni_label)
                .placeholder("example.com")
                .mono(),
            &state.modal_edits.node_sni,
            |st: &mut HacAppState| &mut st.modal_edits.node_sni,
        ),
        setting_toggle_row(
            theme,
            "modal-node-insecure-toggle",
            s.node_allow_insecure,
            None,
            draft.allow_insecure,
            false,
            |st: &mut HacAppState| {
                if let ActiveModal::NodeEditor(ref mut d) = st.modal {
                    d.allow_insecure = !d.allow_insecure;
                }
            },
        ),
        collapsible_section(
            theme,
            "modal-node-raw-sec",
            s.node_raw_json_label,
            state.modal_edits.node_advanced_open,
            None,
            vec![labeled_textarea(
                theme,
                "modal-node-raw-json",
                s.node_raw_json_label,
                "{ \"type\": \"vless\", ... }",
                None,
                5,
                &state.modal_edits.node_raw_json,
                |st: &mut HacAppState| &mut st.modal_edits.node_raw_json,
            )],
            |st: &mut HacAppState| {
                st.modal_edits.node_advanced_open = !st.modal_edits.node_advanced_open;
            },
        ),
    ];

    let mut footer = Vec::new();
    if is_edit {
        let del_id = draft.id;
        footer.push(pill_button(
            theme,
            "modal-node-delete",
            s.delete,
            false,
            false,
            move |st: &mut HacAppState| {
                st.close_modal();
                st.dispatch(AppCommand::DeleteNode(del_id));
            },
        ));
    }
    footer.push(pill_button(
        theme,
        "modal-node-cancel",
        s.cancel,
        false,
        false,
        |st: &mut HacAppState| st.close_modal(),
    ));
    footer.push(pill_button(
        theme,
        "modal-node-save",
        s.save,
        true,
        false,
        |st: &mut HacAppState| {
            let ActiveModal::NodeEditor(d) = &st.modal else {
                return;
            };
            let existing = st.profiles.iter().find(|p| p.id == d.id).cloned();
            let proto = if d.protocol.trim().is_empty() {
                "VLESS".to_string()
            } else {
                d.protocol.trim().to_ascii_uppercase()
            };
            let name = st.modal_edits.node_name.text.trim();
            let server = st.modal_edits.node_server.text.trim();
            let port = st
                .modal_edits
                .node_port
                .text
                .trim()
                .parse::<u16>()
                .unwrap_or(443);
            let auth = st.modal_edits.node_auth.text.trim();
            let user = st.modal_edits.node_username.text.trim();
            let method = st.modal_edits.node_method.text.trim();
            let transport = st.modal_edits.node_transport.text.trim();
            let sni = st.modal_edits.node_sni.text.trim();
            let raw_json = st.modal_edits.node_raw_json.text.trim();

            let mut cfg = existing
                .as_ref()
                .map(|p| p.config.clone())
                .unwrap_or_default();
            cfg.protocol = proto.clone();
            cfg.server = server.to_string();
            cfg.server_port = port;
            if matches!(proto.as_str(), "VLESS" | "VMESS" | "TUIC") {
                cfg.uuid = (!auth.is_empty()).then(|| auth.to_string());
            } else {
                cfg.password = (!auth.is_empty()).then(|| auth.to_string());
            }
            cfg.username = (!user.is_empty()).then(|| user.to_string());
            cfg.method = (!method.is_empty()).then(|| method.to_string());
            cfg.transport = (!transport.is_empty()).then(|| transport.to_string());
            cfg.tls_enabled = Some(d.tls_enabled);
            cfg.sni = (!sni.is_empty()).then(|| sni.to_string());
            cfg.allow_insecure = Some(d.allow_insecure);
            cfg.raw_sing_box_json = (!raw_json.is_empty()).then(|| raw_json.to_string());

            let profile = ProxyProfile {
                id: d.id,
                group_id: if d.group_id > 0 {
                    d.group_id
                } else {
                    st.settings.selected_group_id
                },
                name: if name.is_empty() {
                    format!("{server}:{port}")
                } else {
                    name.to_string()
                },
                protocol: proto,
                config: cfg,
                latency_ms: existing.as_ref().map_or(-1, |p| p.latency_ms),
                order_index: existing.as_ref().map_or(0, |p| p.order_index),
                created_at: existing.as_ref().map_or(0, |p| p.created_at),
                tx_bytes: existing.as_ref().map_or(0, |p| p.tx_bytes),
                rx_bytes: existing.as_ref().map_or(0, |p| p.rx_bytes),
            };
            st.close_modal();
            st.dispatch(AppCommand::SaveNode(Box::new(profile)));
            st.push_toast(ToastTone::Success, st.strings().saved_node_msg);
        },
    ));

    prism_modal_sheet(
        theme,
        "modal-node-editor",
        title,
        None,
        600.0,
        Some(640.0),
        body,
        footer,
        layer,
    );
}

fn view_chain_editor_modal(
    state: &HacAppState,
    draft: &ChainEditorDraft,
    theme: &HacTheme,
    s: &'static UiStrings,
    layer: &mut Vec<El>,
) {
    let mut hops_list = col().w_full().gap(6.0);
    if draft.hops.is_empty() {
        hops_list = hops_list.child(empty_state(
            theme,
            s.chain_editor_title,
            s.chain_empty_hint,
            None,
        ));
    } else {
        let len = draft.hops.len();
        for (idx, hop) in draft.hops.iter().enumerate() {
            let role_tag = if idx == 0 {
                s.chain_entry_label
            } else if idx + 1 == len {
                s.chain_exit_label
            } else {
                "Relay"
            };
            let resolved_name = hop
                .strip_prefix("node:")
                .and_then(|id| id.parse::<i64>().ok())
                .and_then(|id| state.profiles.iter().find(|p| p.id == id))
                .map(|p| format!("{} ({})", p.name, hop))
                .unwrap_or_else(|| hop.clone());

            hops_list = hops_list.child(
                row()
                    .key(format!("chain-hop-row-{idx}"))
                    .w_full()
                    .px(10.0)
                    .py(6.0)
                    .gap(8.0)
                    .center_y()
                    .radius(theme.tokens.radii.control)
                    .fill(theme.tokens.block)
                    .child(status_badge(
                        theme,
                        format!("#{} {role_tag}", idx + 1),
                        if idx == 0 {
                            StatusTone::Info
                        } else if idx + 1 == len {
                            StatusTone::Success
                        } else {
                            StatusTone::Neutral
                        },
                    ))
                    .child(
                        text(resolved_name)
                            .font(theme.kit.ty.mono)
                            .color(theme.tokens.text)
                            .single_line()
                            .grow(1.0)
                            .shrink(),
                    )
                    .child(pill_button(
                        theme,
                        format!("chain-hop-up-{idx}"),
                        s.chain_move_up,
                        false,
                        idx == 0,
                        move |st: &mut HacAppState| {
                            if let ActiveModal::ChainEditor(ref mut d) = st.modal
                                && idx > 0
                                && idx < d.hops.len()
                            {
                                d.hops.swap(idx - 1, idx);
                            }
                        },
                    ))
                    .child(pill_button(
                        theme,
                        format!("chain-hop-down-{idx}"),
                        s.chain_move_down,
                        false,
                        idx + 1 >= len,
                        move |st: &mut HacAppState| {
                            if let ActiveModal::ChainEditor(ref mut d) = st.modal
                                && idx + 1 < d.hops.len()
                            {
                                d.hops.swap(idx, idx + 1);
                            }
                        },
                    ))
                    .child(pill_button(
                        theme,
                        format!("chain-hop-rm-{idx}"),
                        s.chain_remove_hop,
                        false,
                        false,
                        move |st: &mut HacAppState| {
                            if let ActiveModal::ChainEditor(ref mut d) = st.modal
                                && idx < d.hops.len()
                            {
                                d.hops.remove(idx);
                            }
                        },
                    )),
            );
        }
    }

    let quick_nodes: Vec<El> = state
        .profiles
        .iter()
        .filter(|p| !p.protocol.eq_ignore_ascii_case("CHAIN") && p.id != draft.id)
        .take(12)
        .map(|p| {
            let hop_ref = format!("node:{}", p.id);
            let label = p.name.clone();
            filter_chip(
                theme,
                format!("chain-add-node-{}", p.id),
                format!("+ {label}"),
                None,
                draft.hops.contains(&hop_ref),
                move |st: &mut HacAppState| {
                    if let ActiveModal::ChainEditor(ref mut d) = st.modal {
                        d.hops.push(hop_ref.clone());
                    }
                },
            )
        })
        .collect();

    let mut body = vec![
        labeled_text_input(
            theme,
            &TextFieldSpec::new("modal-chain-name", s.node_remark_label)
                .placeholder("HK -> JP Relay"),
            &state.modal_edits.chain_name,
            |st: &mut HacAppState| &mut st.modal_edits.chain_name,
        ),
        hops_list,
        row()
            .w_full()
            .gap(8.0)
            .child(
                col()
                    .grow(1.0)
                    .shrink()
                    .min_w(0.0)
                    .child(labeled_text_input(
                        theme,
                        &TextFieldSpec::new("modal-chain-hop-input", s.chain_add_hop)
                            .placeholder("node:12 or group tag")
                            .mono(),
                        &state.modal_edits.chain_hop_input,
                        |st: &mut HacAppState| &mut st.modal_edits.chain_hop_input,
                    )),
            )
            .child(col().pt(20.0).child(pill_button(
                theme,
                "modal-chain-add-hop-btn",
                s.chain_add_hop,
                false,
                false,
                |st: &mut HacAppState| {
                    let val = st.modal_edits.chain_hop_input.text.trim().to_string();
                    if !val.is_empty()
                        && let ActiveModal::ChainEditor(ref mut d) = st.modal
                    {
                        d.hops.push(val);
                        st.modal_edits.chain_hop_input.clear();
                    }
                },
            ))),
    ];
    if !quick_nodes.is_empty() {
        body.push(chip_row(quick_nodes));
    }

    let can_save = draft.hops.len() >= 2;
    let footer = vec![
        pill_button(
            theme,
            "modal-chain-cancel",
            s.cancel,
            false,
            false,
            |st: &mut HacAppState| st.close_modal(),
        ),
        pill_button(
            theme,
            "modal-chain-save",
            s.save,
            true,
            !can_save,
            |st: &mut HacAppState| {
                let ActiveModal::ChainEditor(d) = &st.modal else {
                    return;
                };
                if d.hops.len() < 2 {
                    return;
                }
                let name = st.modal_edits.chain_name.text.trim();
                let profile = ProxyProfile {
                    id: d.id,
                    group_id: if d.group_id > 0 {
                        d.group_id
                    } else {
                        st.settings.selected_group_id
                    },
                    name: if name.is_empty() {
                        format!("Chain ({} hops)", d.hops.len())
                    } else {
                        name.to_string()
                    },
                    protocol: "CHAIN".to_string(),
                    config: ProxyConfig {
                        protocol: "CHAIN".to_string(),
                        chain_hops: Some(d.hops.clone()),
                        ..Default::default()
                    },
                    latency_ms: -1,
                    ..Default::default()
                };
                st.close_modal();
                st.dispatch(AppCommand::SaveNode(Box::new(profile)));
            },
        ),
    ];

    prism_modal_sheet(
        theme,
        "modal-chain-editor",
        s.chain_editor_title,
        None,
        580.0,
        Some(560.0),
        body,
        footer,
        layer,
    );
}

fn view_import_modal(
    state: &HacAppState,
    draft: &ImportDraft,
    theme: &HacTheme,
    s: &'static UiStrings,
    layer: &mut Vec<El>,
) {
    let tab = state.modal_edits.import_tab.min(1);
    let tab_seg = segmented_control(
        theme,
        "modal-import-tab",
        &[s.import_clipboard, s.add_subscription],
        tab,
        true,
        |st: &mut HacAppState, idx, _| st.modal_edits.import_tab = idx.min(1),
    );

    let group_id = draft.group_id;
    let body = if tab == 0 {
        vec![
            tab_seg,
            labeled_text_input(
                theme,
                &TextFieldSpec::new("modal-import-group-name", s.group_name_label)
                    .placeholder("Imported Nodes"),
                &state.modal_edits.import_group_name,
                |st: &mut HacAppState| &mut st.modal_edits.import_group_name,
            ),
            labeled_textarea(
                theme,
                "modal-import-links",
                s.import_dialog_title,
                s.import_links_placeholder,
                None,
                7,
                &state.modal_edits.import_links,
                |st: &mut HacAppState| &mut st.modal_edits.import_links,
            ),
            action_bar(
                theme,
                vec![pill_button(
                    theme,
                    "modal-import-qr-clipboard",
                    s.import_qr_code,
                    false,
                    false,
                    move |st: &mut HacAppState, tx: &mut Tx| {
                        st.pending_qr_clipboard_group_id = Some(group_id);
                        st.read_qr_clipboard(tx, group_id);
                        st.pending_qr_clipboard_group_id = None;
                    },
                )],
                vec![],
            ),
        ]
    } else {
        let mode = if draft.import_mode.trim().is_empty() {
            "AUTO"
        } else {
            draft.import_mode.as_str()
        };
        let mode_chips = chip_row(
            ["AUTO", "STANDARD", "PROFILE"]
                .iter()
                .map(|m| {
                    let m_str = *m;
                    filter_chip(
                        theme,
                        format!("modal-import-mode-{m_str}"),
                        m_str,
                        None,
                        mode.eq_ignore_ascii_case(m_str),
                        move |st: &mut HacAppState| {
                            if let ActiveModal::ImportDialog(ref mut d) = st.modal {
                                d.import_mode = m_str.to_string();
                            }
                        },
                    )
                })
                .collect(),
        );
        vec![
            tab_seg,
            labeled_text_input(
                theme,
                &TextFieldSpec::new("modal-import-sub-url", s.sub_url_label)
                    .placeholder("https://sub.example.com/api/v1/client/subscribe?token=...")
                    .mono(),
                &state.modal_edits.import_sub_url,
                |st: &mut HacAppState| &mut st.modal_edits.import_sub_url,
            ),
            labeled_text_input(
                theme,
                &TextFieldSpec::new("modal-import-sub-name", s.group_name_label)
                    .placeholder("My Subscription"),
                &state.modal_edits.import_sub_name,
                |st: &mut HacAppState| &mut st.modal_edits.import_sub_name,
            ),
            row()
                .w_full()
                .gap(10.0)
                .child(
                    col()
                        .grow(1.5)
                        .shrink()
                        .min_w(0.0)
                        .child(labeled_text_input(
                            theme,
                            &TextFieldSpec::new("modal-import-sub-ua", s.custom_ua_label)
                                .placeholder("sing-box / clash-verge")
                                .mono(),
                            &state.modal_edits.import_sub_ua,
                            |st: &mut HacAppState| &mut st.modal_edits.import_sub_ua,
                        )),
                )
                .child(
                    col()
                        .grow(1.0)
                        .shrink()
                        .min_w(0.0)
                        .child(labeled_text_input(
                            theme,
                            &TextFieldSpec::new(
                                "modal-import-sub-interval",
                                s.auto_update_interval_label,
                            )
                            .placeholder("24")
                            .mono(),
                            &state.modal_edits.import_sub_interval,
                            |st: &mut HacAppState| &mut st.modal_edits.import_sub_interval,
                        )),
                ),
            setting_toggle_row(
                theme,
                "modal-import-sub-auto",
                s.auto_update_label,
                None,
                draft.auto_update,
                false,
                |st: &mut HacAppState| {
                    if let ActiveModal::ImportDialog(ref mut d) = st.modal {
                        d.auto_update = !d.auto_update;
                    }
                },
            ),
            mode_chips,
        ]
    };

    let footer = vec![
        pill_button(
            theme,
            "modal-import-cancel",
            s.cancel,
            false,
            false,
            |st: &mut HacAppState| st.close_modal(),
        ),
        pill_button(
            theme,
            "modal-import-submit",
            if tab == 0 {
                s.confirm
            } else {
                s.add_subscription
            },
            true,
            false,
            move |st: &mut HacAppState| {
                let ActiveModal::ImportDialog(d) = &st.modal else {
                    return;
                };
                if tab == 0 {
                    let txt = st.modal_edits.import_links.text.trim().to_string();
                    if txt.is_empty() {
                        st.push_toast(ToastTone::Warning, st.strings().clipboard_empty);
                        return;
                    }
                    let gname = st.modal_edits.import_group_name.text.trim().to_string();
                    let gid = d.group_id;
                    st.close_modal();
                    st.dispatch(AppCommand::ImportLinks {
                        text: txt,
                        group_id: gid,
                        group_name: gname,
                    });
                } else {
                    let url = st.modal_edits.import_sub_url.text.trim().to_string();
                    if url.is_empty() {
                        return;
                    }
                    let name = st.modal_edits.import_sub_name.text.trim().to_string();
                    let ua = st.modal_edits.import_sub_ua.text.trim().to_string();
                    let interval_hr = st
                        .modal_edits
                        .import_sub_interval
                        .text
                        .trim()
                        .parse::<i64>()
                        .unwrap_or(24)
                        .clamp(1, 720);
                    let import_mode = if d.import_mode.is_empty() {
                        "AUTO".to_string()
                    } else {
                        d.import_mode.clone()
                    };
                    let auto_update = d.auto_update;
                    st.close_modal();
                    st.dispatch(AppCommand::AddSubscription {
                        url,
                        name,
                        import_mode,
                        user_agent: ua,
                        auto_update,
                        interval_hr,
                    });
                }
            },
        ),
    ];

    prism_modal_sheet(
        theme,
        "modal-import-dialog",
        s.import_dialog_title,
        None,
        580.0,
        None,
        body,
        footer,
        layer,
    );
}

fn view_overrides_modal(
    state: &HacAppState,
    draft: &OverridesDraft,
    theme: &HacTheme,
    s: &'static UiStrings,
    layer: &mut Vec<El>,
) {
    let mut body = vec![labeled_textarea(
        theme,
        "modal-overrides-json",
        s.overrides_editor_title,
        "{ \"log\": { \"level\": \"info\" } }",
        Some(s.overrides_editor_hint),
        8,
        &state.modal_edits.overrides_json,
        |st: &mut HacAppState| &mut st.modal_edits.overrides_json,
    )];

    if let Some(err) = draft
        .check_error
        .as_deref()
        .filter(|e| !e.trim().is_empty())
    {
        body.push(inline_alert_banner(
            theme,
            AlertTone::Danger,
            Some("Validation Error"),
            err,
            None,
        ));
    }

    if let Some(preview) = draft
        .preview_output
        .as_deref()
        .filter(|p| !p.trim().is_empty())
    {
        let preview_copy = preview.to_string();
        body.push(
            col()
                .w_full()
                .gap(6.0)
                .child(section_title(
                    theme,
                    s.preview_config_btn,
                    Some(pill_button(
                        theme,
                        "modal-overrides-copy-preview",
                        s.copy_logs,
                        false,
                        false,
                        move |st: &mut HacAppState, tx: &mut Tx| {
                            st.copy_text_with_toast(tx, preview_copy.clone());
                        },
                    )),
                ))
                .child(
                    col()
                        .key("modal-overrides-preview-scroll")
                        .w_full()
                        .max_h(220.0)
                        .padding(10.0)
                        .radius(theme.tokens.radii.control)
                        .fill(theme.tokens.block)
                        .scroll(ScrollSpec::default())
                        .child(
                            text(preview.to_owned())
                                .font(theme.kit.ty.mono)
                                .color(theme.tokens.text)
                                .wrap()
                                .w_full(),
                        ),
                ),
        );
    }

    let footer = vec![
        pill_button(
            theme,
            "modal-overrides-preview-btn",
            s.preview_config_btn,
            false,
            false,
            |st: &mut HacAppState| {
                let raw = st.modal_edits.overrides_json.text.trim().to_string();
                st.dispatch(AppCommand::PreviewConfig {
                    override_json: (!raw.is_empty()).then_some(raw),
                });
            },
        ),
        pill_button(
            theme,
            "modal-overrides-check-btn",
            "Validate",
            false,
            false,
            |st: &mut HacAppState| {
                let raw = st.modal_edits.overrides_json.text.trim().to_string();
                if !raw.is_empty() {
                    st.dispatch(AppCommand::CheckConfig { config_json: raw });
                }
            },
        ),
        pill_button(
            theme,
            "modal-overrides-cancel",
            s.cancel,
            false,
            false,
            |st: &mut HacAppState| st.close_modal(),
        ),
        pill_button(
            theme,
            "modal-overrides-save",
            s.save,
            true,
            false,
            |st: &mut HacAppState| {
                let raw = st.modal_edits.overrides_json.text.trim().to_string();
                st.settings.override_json = (!raw.is_empty()).then_some(raw);
                st.close_modal();
                st.dispatch(AppCommand::SaveSettings {
                    settings: Box::new(st.settings.clone()),
                    fields: vec!["overrideJson".into()],
                    reload_if_running: true,
                });
            },
        ),
    ];

    prism_modal_sheet(
        theme,
        "modal-overrides-editor",
        s.overrides_editor_title,
        Some(s.overrides_editor_hint),
        680.0,
        Some(640.0),
        body,
        footer,
        layer,
    );
}

fn view_policy_group_modal(
    state: &HacAppState,
    draft: &PolicyGroupDraft,
    theme: &HacTheme,
    s: &'static UiStrings,
    layer: &mut Vec<El>,
) {
    let is_edit = draft.id > 0;
    let title = if is_edit {
        s.policy_group_edit
    } else {
        s.policy_group_add
    };
    let gtype = if draft.group_type.trim().is_empty() {
        "selector"
    } else {
        draft.group_type.as_str()
    };

    let type_idx = match gtype.to_ascii_lowercase().as_str() {
        "urltest" => 1,
        "fallback" => 2,
        "loadbalance" | "load_balance" => 3,
        _ => 0,
    };

    let mut body = vec![
        labeled_text_input(
            theme,
            &TextFieldSpec::new("modal-pg-tag", "Group Tag").placeholder("Proxy / Auto / Media"),
            &state.modal_edits.pg_tag,
            |st: &mut HacAppState| &mut st.modal_edits.pg_tag,
        ),
        segmented_control(
            theme,
            "modal-pg-type-seg",
            &[
                s.policy_group_selector,
                s.policy_group_urltest,
                s.policy_group_fallback,
                s.policy_group_load_balance,
            ],
            type_idx,
            true,
            |st: &mut HacAppState, idx, _| {
                if let ActiveModal::PolicyGroupEditor(ref mut d) = st.modal {
                    d.group_type = match idx {
                        1 => "urltest",
                        2 => "fallback",
                        3 => "loadbalance",
                        _ => "selector",
                    }
                    .to_string();
                }
            },
        ),
        setting_toggle_row(
            theme,
            "modal-pg-include-all",
            "Include All Nodes",
            None,
            draft.include_all_nodes,
            false,
            |st: &mut HacAppState| {
                if let ActiveModal::PolicyGroupEditor(ref mut d) = st.modal {
                    d.include_all_nodes = !d.include_all_nodes;
                }
            },
        ),
        row()
            .w_full()
            .gap(10.0)
            .child(
                col()
                    .grow(1.0)
                    .shrink()
                    .min_w(0.0)
                    .child(labeled_text_input(
                        theme,
                        &TextFieldSpec::new("modal-pg-include-re", "Include Regex")
                            .placeholder("HK|JP|SG")
                            .mono(),
                        &state.modal_edits.pg_include_regex,
                        |st: &mut HacAppState| &mut st.modal_edits.pg_include_regex,
                    )),
            )
            .child(
                col()
                    .grow(1.0)
                    .shrink()
                    .min_w(0.0)
                    .child(labeled_text_input(
                        theme,
                        &TextFieldSpec::new("modal-pg-exclude-re", "Exclude Regex")
                            .placeholder("Expire|Traffic")
                            .mono(),
                        &state.modal_edits.pg_exclude_regex,
                        |st: &mut HacAppState| &mut st.modal_edits.pg_exclude_regex,
                    )),
            ),
    ];

    if type_idx != 0 {
        body.push(labeled_text_input(
            theme,
            &TextFieldSpec::new("modal-pg-url", "Probe URL")
                .placeholder("https://www.gstatic.com/generate_204")
                .mono(),
            &state.modal_edits.pg_url,
            |st: &mut HacAppState| &mut st.modal_edits.pg_url,
        ));
        body.push(
            row()
                .w_full()
                .gap(10.0)
                .child(
                    col()
                        .grow(1.0)
                        .shrink()
                        .min_w(0.0)
                        .child(labeled_text_input(
                            theme,
                            &TextFieldSpec::new("modal-pg-interval", "Interval (sec)")
                                .placeholder("300")
                                .mono(),
                            &state.modal_edits.pg_interval,
                            |st: &mut HacAppState| &mut st.modal_edits.pg_interval,
                        )),
                )
                .child(
                    col()
                        .grow(1.0)
                        .shrink()
                        .min_w(0.0)
                        .child(labeled_text_input(
                            theme,
                            &TextFieldSpec::new("modal-pg-tolerance", "Tolerance (ms)")
                                .placeholder("50")
                                .mono(),
                            &state.modal_edits.pg_tolerance,
                            |st: &mut HacAppState| &mut st.modal_edits.pg_tolerance,
                        )),
                ),
        );
    }

    let member_chips = chip_row(
        draft
            .member_refs
            .iter()
            .enumerate()
            .map(|(idx, m)| {
                row()
                    .key(format!("modal-pg-member-rm-{idx}"))
                    .role("button")
                    .label(m.clone())
                    .focusable(true)
                    .cursor(Cursor::Pointer)
                    .px(10.0)
                    .py(5.0)
                    .gap(6.0)
                    .center_y()
                    .radius(theme.tokens.radii.pill)
                    .fill(theme.tokens.primary_soft)
                    .border(1.0, theme.tokens.primary_border)
                    .hover_fill(theme.tokens.primary.alpha(0.18))
                    .on_press(move |st: &mut HacAppState| {
                        if let ActiveModal::PolicyGroupEditor(ref mut d) = st.modal
                            && idx < d.member_refs.len()
                        {
                            d.member_refs.remove(idx);
                        }
                    })
                    .child(
                        text(m.clone())
                            .font(theme.ty.caption_medium)
                            .color(theme.tokens.primary)
                            .single_line(),
                    )
                    .child(hac_icon(HacGlyph::Close, 11.0, theme.tokens.primary, false))
            })
            .collect(),
    );

    body.push(
        row()
            .w_full()
            .gap(8.0)
            .child(
                col()
                    .grow(1.0)
                    .shrink()
                    .min_w(0.0)
                    .child(labeled_text_input(
                        theme,
                        &TextFieldSpec::new("modal-pg-member-input", "Add Member Ref")
                            .placeholder("DIRECT / group:Auto / node:1")
                            .mono(),
                        &state.modal_edits.pg_member_input,
                        |st: &mut HacAppState| &mut st.modal_edits.pg_member_input,
                    )),
            )
            .child(col().pt(20.0).child(pill_button(
                theme,
                "modal-pg-member-add",
                s.create,
                false,
                false,
                |st: &mut HacAppState| {
                    let m = st.modal_edits.pg_member_input.text.trim().to_string();
                    if !m.is_empty()
                        && let ActiveModal::PolicyGroupEditor(ref mut d) = st.modal
                    {
                        if !d.member_refs.contains(&m) {
                            d.member_refs.push(m);
                        }
                        st.modal_edits.pg_member_input.clear();
                    }
                },
            ))),
    );
    if !draft.member_refs.is_empty() {
        body.push(member_chips);
    }

    let mut footer = Vec::new();
    if is_edit {
        let del_id = draft.id;
        footer.push(pill_button(
            theme,
            "modal-pg-delete",
            s.delete,
            false,
            false,
            move |st: &mut HacAppState| {
                st.close_modal();
                st.dispatch(AppCommand::DeletePolicyGroup(del_id));
            },
        ));
    }
    footer.push(pill_button(
        theme,
        "modal-pg-cancel",
        s.cancel,
        false,
        false,
        |st: &mut HacAppState| st.close_modal(),
    ));
    footer.push(pill_button(
        theme,
        "modal-pg-save",
        s.save,
        true,
        false,
        |st: &mut HacAppState| {
            let ActiveModal::PolicyGroupEditor(d) = &st.modal else {
                return;
            };
            let tag = st.modal_edits.pg_tag.text.trim().to_string();
            if tag.is_empty() {
                return;
            }
            let group = PolicyGroup {
                id: d.id,
                tag,
                group_type: if d.group_type.is_empty() {
                    "selector".to_string()
                } else {
                    d.group_type.clone()
                },
                member_refs: d.member_refs.clone(),
                include_all_nodes: d.include_all_nodes,
                include_regex: st.modal_edits.pg_include_regex.text.trim().to_string(),
                exclude_regex: st.modal_edits.pg_exclude_regex.text.trim().to_string(),
                url: st.modal_edits.pg_url.text.trim().to_string(),
                interval_sec: st
                    .modal_edits
                    .pg_interval
                    .text
                    .trim()
                    .parse::<i64>()
                    .unwrap_or(300),
                tolerance_ms: st
                    .modal_edits
                    .pg_tolerance
                    .text
                    .trim()
                    .parse::<i64>()
                    .unwrap_or(50),
                ..Default::default()
            };
            st.close_modal();
            st.dispatch(AppCommand::SavePolicyGroup(Box::new(group)));
        },
    ));

    prism_modal_sheet(
        theme,
        "modal-policy-group-editor",
        title,
        None,
        580.0,
        Some(600.0),
        body,
        footer,
        layer,
    );
}

fn view_routing_rule_modal(
    state: &HacAppState,
    draft: &RoutingRuleDraft,
    theme: &HacTheme,
    s: &'static UiStrings,
    layer: &mut Vec<El>,
) {
    let is_edit = draft.id > 0;
    let title = if is_edit { s.edit_rule } else { s.add_rule };
    let active_outbound = if draft.outbound.trim().is_empty() {
        "PROXY"
    } else {
        draft.outbound.as_str()
    };

    let mut outbounds = vec![
        "PROXY".to_string(),
        "DIRECT".to_string(),
        "BLOCK".to_string(),
    ];
    for pg in &state.policy_groups {
        if !outbounds.contains(&pg.tag) {
            outbounds.push(pg.tag.clone());
        }
    }
    let outbound_chips = chip_row(
        outbounds
            .into_iter()
            .enumerate()
            .map(|(idx, ob)| {
                let is_sel = active_outbound.eq_ignore_ascii_case(&ob);
                let label = match ob.as_str() {
                    "PROXY" => s.outbound_proxy.to_owned(),
                    "DIRECT" => s.outbound_direct.to_owned(),
                    "BLOCK" => s.outbound_block.to_owned(),
                    _ => ob.clone(),
                };
                filter_chip(
                    theme,
                    format!("modal-rule-ob-{idx}"),
                    label,
                    None,
                    is_sel,
                    move |st: &mut HacAppState| {
                        if let ActiveModal::RoutingRuleEditor(ref mut d) = st.modal {
                            d.outbound = ob.clone();
                        }
                    },
                )
            })
            .collect(),
    );

    let body = vec![
        labeled_text_input(
            theme,
            &TextFieldSpec::new("modal-rule-name", s.rule_name_label)
                .placeholder("Bypass China / Proxy AI"),
            &state.modal_edits.rule_name,
            |st: &mut HacAppState| &mut st.modal_edits.rule_name,
        ),
        setting_toggle_row(
            theme,
            "modal-rule-enabled",
            s.status_connected,
            None,
            draft.enabled,
            false,
            |st: &mut HacAppState| {
                if let ActiveModal::RoutingRuleEditor(ref mut d) = st.modal {
                    d.enabled = !d.enabled;
                }
            },
        ),
        col()
            .w_full()
            .gap(4.0)
            .child(
                text(s.rule_outbound_label)
                    .font(theme.kit.ty.small_medium)
                    .color(theme.tokens.text_muted),
            )
            .child(outbound_chips),
        labeled_text_input(
            theme,
            &TextFieldSpec::new("modal-rule-sets", s.rule_sets_label)
                .placeholder("geosite-cn, geoip-cn")
                .mono(),
            &state.modal_edits.rule_sets,
            |st: &mut HacAppState| &mut st.modal_edits.rule_sets,
        ),
        labeled_text_input(
            theme,
            &TextFieldSpec::new("modal-rule-suffixes", s.rule_suffixes_label)
                .placeholder(".google.com, .github.com")
                .mono(),
            &state.modal_edits.rule_suffixes,
            |st: &mut HacAppState| &mut st.modal_edits.rule_suffixes,
        ),
        labeled_text_input(
            theme,
            &TextFieldSpec::new("modal-rule-domains", s.rule_domains_label)
                .placeholder("api.openai.com")
                .mono(),
            &state.modal_edits.rule_domains,
            |st: &mut HacAppState| &mut st.modal_edits.rule_domains,
        ),
        labeled_text_input(
            theme,
            &TextFieldSpec::new("modal-rule-keywords", s.rule_keywords_label)
                .placeholder("openai, anthropic")
                .mono(),
            &state.modal_edits.rule_keywords,
            |st: &mut HacAppState| &mut st.modal_edits.rule_keywords,
        ),
        row()
            .w_full()
            .gap(10.0)
            .child(
                col()
                    .grow(1.4)
                    .shrink()
                    .min_w(0.0)
                    .child(labeled_text_input(
                        theme,
                        &TextFieldSpec::new("modal-rule-cidrs", s.rule_cidrs_label)
                            .placeholder("10.0.0.0/8, 192.168.0.0/16")
                            .mono(),
                        &state.modal_edits.rule_cidrs,
                        |st: &mut HacAppState| &mut st.modal_edits.rule_cidrs,
                    )),
            )
            .child(
                col()
                    .grow(1.0)
                    .shrink()
                    .min_w(0.0)
                    .child(labeled_text_input(
                        theme,
                        &TextFieldSpec::new("modal-rule-ports", s.rule_ports_label)
                            .placeholder("443, 8443")
                            .mono(),
                        &state.modal_edits.rule_ports,
                        |st: &mut HacAppState| &mut st.modal_edits.rule_ports,
                    )),
            ),
        labeled_text_input(
            theme,
            &TextFieldSpec::new("modal-rule-proc-names", s.rule_process_name_label)
                .placeholder("chrome.exe, code.exe")
                .mono(),
            &state.modal_edits.rule_proc_names,
            |st: &mut HacAppState| &mut st.modal_edits.rule_proc_names,
        ),
        labeled_text_input(
            theme,
            &TextFieldSpec::new("modal-rule-proc-paths", s.rule_process_regex_label)
                .placeholder("C:\\Program Files\\...")
                .mono(),
            &state.modal_edits.rule_proc_paths,
            |st: &mut HacAppState| &mut st.modal_edits.rule_proc_paths,
        ),
    ];

    let mut footer = Vec::new();
    if is_edit {
        let del_id = draft.id;
        footer.push(pill_button(
            theme,
            "modal-rule-delete",
            s.delete,
            false,
            false,
            move |st: &mut HacAppState| {
                st.close_modal();
                st.dispatch(AppCommand::DeleteRoutingRule(del_id));
            },
        ));
    }
    footer.push(pill_button(
        theme,
        "modal-rule-cancel",
        s.cancel,
        false,
        false,
        |st: &mut HacAppState| st.close_modal(),
    ));
    footer.push(pill_button(
        theme,
        "modal-rule-save",
        s.save,
        true,
        false,
        |st: &mut HacAppState| {
            let ActiveModal::RoutingRuleEditor(d) = &st.modal else {
                return;
            };
            let name = st.modal_edits.rule_name.text.trim();
            let outbound = if d.outbound.trim().is_empty() {
                "PROXY".to_string()
            } else {
                d.outbound.clone()
            };
            let rule = RoutingRule {
                id: d.id,
                name: if name.is_empty() {
                    format!("Rule ({outbound})")
                } else {
                    name.to_string()
                },
                enabled: d.enabled,
                outbound,
                domains: st.modal_edits.rule_domains.text.trim().to_string(),
                domain_suffixes: st.modal_edits.rule_suffixes.text.trim().to_string(),
                domain_keywords: st.modal_edits.rule_keywords.text.trim().to_string(),
                ip_cidrs: st.modal_edits.rule_cidrs.text.trim().to_string(),
                rule_sets: st.modal_edits.rule_sets.text.trim().to_string(),
                ports: st.modal_edits.rule_ports.text.trim().to_string(),
                process_names: st.modal_edits.rule_proc_names.text.trim().to_string(),
                process_paths: st.modal_edits.rule_proc_paths.text.trim().to_string(),
                profile_id: (!d.profile_id.trim().is_empty()).then(|| d.profile_id.clone()),
                ..Default::default()
            };
            st.close_modal();
            st.dispatch(AppCommand::SaveRoutingRule(Box::new(rule)));
        },
    ));

    prism_modal_sheet(
        theme,
        "modal-routing-rule-editor",
        title,
        None,
        620.0,
        Some(640.0),
        body,
        footer,
        layer,
    );
}

fn view_rule_sets_modal(
    state: &HacAppState,
    theme: &HacTheme,
    s: &'static UiStrings,
    layer: &mut Vec<El>,
) {
    let tab = state.modal_edits.ruleset_tab.min(2);
    let tab_seg = segmented_control(
        theme,
        "modal-ruleset-tab",
        &[
            s.rule_sets_installed,
            s.rule_sets_catalog,
            s.rule_sets_add_custom,
        ],
        tab,
        true,
        |st: &mut HacAppState, idx, _| st.modal_edits.ruleset_tab = idx.min(2),
    );

    let tab_body = match tab {
        0 => {
            if state.rule_sets.entries.is_empty() {
                empty_state(theme, s.rule_sets_installed, s.rule_sets_missing_tag, None)
            } else {
                let mut list = col().w_full().gap(6.0);
                for (idx, rs) in state.rule_sets.entries.iter().enumerate() {
                    let tag_upd = rs.tag.clone();
                    let tag_del = rs.tag.clone();
                    let meta_str = format!(
                        "{} · {} · {}",
                        rs.tag,
                        format_bytes(rs.file_size_bytes.max(0) as u64),
                        format_timestamp_datetime(rs.last_updated_ms)
                    );
                    list = list.child(
                        row()
                            .key(format!("modal-rs-entry-{idx}"))
                            .w_full()
                            .px(10.0)
                            .py(8.0)
                            .gap(8.0)
                            .center_y()
                            .radius(theme.tokens.radii.control)
                            .fill(theme.tokens.block)
                            .child(
                                col()
                                    .grow(1.0)
                                    .shrink()
                                    .min_w(0.0)
                                    .gap(2.0)
                                    .child(
                                        text(if rs.name.is_empty() {
                                            rs.tag.clone()
                                        } else {
                                            rs.name.clone()
                                        })
                                        .font(theme.kit.ty.ui_medium)
                                        .color(theme.tokens.text)
                                        .single_line(),
                                    )
                                    .child(
                                        text(meta_str)
                                            .font(theme.kit.ty.small)
                                            .color(theme.tokens.text_muted)
                                            .single_line(),
                                    ),
                            )
                            .child(status_badge(
                                theme,
                                if rs.ready {
                                    s.rule_sets_ready_tag
                                } else {
                                    s.rule_sets_missing_tag
                                },
                                if rs.ready {
                                    StatusTone::Success
                                } else {
                                    StatusTone::Warning
                                },
                            ))
                            .child(pill_button(
                                theme,
                                format!("modal-rs-update-{idx}"),
                                s.refresh,
                                false,
                                false,
                                move |st: &mut HacAppState| {
                                    st.dispatch(AppCommand::UpdateRuleSet(tag_upd.clone()));
                                },
                            ))
                            .child(pill_button(
                                theme,
                                format!("modal-rs-delete-{idx}"),
                                s.delete,
                                false,
                                false,
                                move |st: &mut HacAppState| {
                                    st.dispatch(AppCommand::DeleteRuleSet(tag_del.clone()));
                                },
                            )),
                    );
                }
                list
            }
        }
        1 => {
            if state.rule_sets.catalog.is_empty() {
                empty_state(theme, s.rule_sets_catalog, s.rule_sets_missing_tag, None)
            } else {
                let mut list = col().w_full().gap(6.0);
                for (idx, item) in state.rule_sets.catalog.iter().enumerate() {
                    let already = state
                        .rule_sets
                        .entries
                        .iter()
                        .any(|e| e.tag == item.tag && e.ready);
                    let entry = RuleSetEntry {
                        tag: item.tag.clone(),
                        name: item.name.clone(),
                        source_type: "remote".to_string(),
                        format: "binary".to_string(),
                        mirror_aware: true,
                        auto_update_interval_hr: 168,
                        ..Default::default()
                    };
                    let tag_dl = item.tag.clone();
                    list = list.child(
                        row()
                            .key(format!("modal-rs-cat-{idx}"))
                            .w_full()
                            .px(10.0)
                            .py(8.0)
                            .gap(8.0)
                            .center_y()
                            .radius(theme.tokens.radii.control)
                            .fill(theme.tokens.block)
                            .child(
                                col()
                                    .grow(1.0)
                                    .shrink()
                                    .min_w(0.0)
                                    .gap(2.0)
                                    .child(
                                        text(item.name.clone())
                                            .font(theme.kit.ty.ui_medium)
                                            .color(theme.tokens.text)
                                            .single_line(),
                                    )
                                    .child(
                                        text(format!("{} · {}", item.tag, item.category))
                                            .font(theme.kit.ty.mono)
                                            .color(theme.tokens.text_muted)
                                            .single_line(),
                                    ),
                            )
                            .child(pill_button(
                                theme,
                                format!("modal-rs-cat-add-{idx}"),
                                if already {
                                    s.rule_sets_ready_tag
                                } else {
                                    s.rule_sets_download_btn
                                },
                                !already,
                                false,
                                move |st: &mut HacAppState| {
                                    st.dispatch(AppCommand::SaveRuleSet(Box::new(entry.clone())));
                                    st.dispatch(AppCommand::UpdateRuleSet(tag_dl.clone()));
                                },
                            )),
                    );
                }
                list
            }
        }
        _ => col()
            .w_full()
            .gap(10.0)
            .child(labeled_text_input(
                theme,
                &TextFieldSpec::new("modal-rs-custom-tag", "Rule-Set Tag")
                    .placeholder("custom-ads")
                    .mono(),
                &state.modal_edits.ruleset_tag,
                |st: &mut HacAppState| &mut st.modal_edits.ruleset_tag,
            ))
            .child(labeled_text_input(
                theme,
                &TextFieldSpec::new("modal-rs-custom-name", "Display Name")
                    .placeholder("Custom Block List"),
                &state.modal_edits.ruleset_name,
                |st: &mut HacAppState| &mut st.modal_edits.ruleset_name,
            ))
            .child(labeled_text_input(
                theme,
                &TextFieldSpec::new("modal-rs-custom-url", "SRS / JSON URL")
                    .placeholder("https://example.com/rules.srs")
                    .mono(),
                &state.modal_edits.ruleset_url,
                |st: &mut HacAppState| &mut st.modal_edits.ruleset_url,
            ))
            .child(action_bar(
                theme,
                vec![],
                vec![pill_button(
                    theme,
                    "modal-rs-custom-save",
                    s.create,
                    true,
                    false,
                    |st: &mut HacAppState| {
                        let tag = st.modal_edits.ruleset_tag.text.trim().to_string();
                        let url = st.modal_edits.ruleset_url.text.trim().to_string();
                        if tag.is_empty() || url.is_empty() {
                            return;
                        }
                        let name = st.modal_edits.ruleset_name.text.trim();
                        let entry = RuleSetEntry {
                            tag: tag.clone(),
                            name: if name.is_empty() {
                                tag.clone()
                            } else {
                                name.to_string()
                            },
                            source_type: "remote".to_string(),
                            format: if url.ends_with(".json") {
                                "source".to_string()
                            } else {
                                "binary".to_string()
                            },
                            url: Some(url),
                            mirror_aware: false,
                            auto_update_interval_hr: 168,
                            ..Default::default()
                        };
                        st.dispatch(AppCommand::SaveRuleSet(Box::new(entry)));
                        st.dispatch(AppCommand::UpdateRuleSet(tag));
                        st.modal_edits.ruleset_tag.clear();
                        st.modal_edits.ruleset_name.clear();
                        st.modal_edits.ruleset_url.clear();
                        st.modal_edits.ruleset_tab = 0;
                    },
                )],
            )),
    };

    let footer = vec![
        pill_button(
            theme,
            "modal-rs-refresh",
            s.refresh,
            false,
            false,
            |st: &mut HacAppState| st.dispatch(AppCommand::RefreshRuleSets),
        ),
        pill_button(
            theme,
            "modal-rs-update-all",
            s.update_rulesets,
            false,
            false,
            |st: &mut HacAppState| st.dispatch(AppCommand::UpdateAllRuleSets),
        ),
        pill_button(
            theme,
            "modal-rs-close",
            s.done,
            true,
            false,
            |st: &mut HacAppState| st.close_modal(),
        ),
    ];

    prism_modal_sheet(
        theme,
        "modal-rule-sets-dialog",
        s.rule_sets_manager_title,
        None,
        640.0,
        Some(580.0),
        vec![tab_seg, tab_body],
        footer,
        layer,
    );
}

fn view_onboarding_modal(
    state: &HacAppState,
    theme: &HacTheme,
    s: &'static UiStrings,
    layer: &mut Vec<El>,
) {
    let step = state.modal_edits.onboarding_step.min(2);
    let step_card = match step {
        0 => prism_card(
            theme,
            vec![
                section_title(theme, s.onboarding_welcome, None),
                text("HacBox brings sing-box core speed, native Windows & Linux desktop integration, and zero-webview efficiency.")
                    .font(theme.kit.ty.ui)
                    .color(theme.tokens.text_muted)
                    .wrap()
                    .w_full(),
                row()
                    .w_full()
                    .gap(8.0)
                    .child(protocol_color_badge(theme, "VLESS"))
                    .child(protocol_color_badge(theme, "HYSTERIA2"))
                    .child(protocol_color_badge(theme, "TUIC"))
                    .child(protocol_color_badge(theme, "WIREGUARD")),
            ],
        ),
        1 => prism_card(
            theme,
            vec![
                section_title(theme, s.onboarding_step_import, None),
                text(s.no_nodes_hint)
                    .font(theme.kit.ty.ui)
                    .color(theme.tokens.text_muted)
                    .wrap()
                    .w_full(),
                pill_button(
                    theme,
                    "onboarding-open-import",
                    s.import_dialog_title,
                    true,
                    false,
                    |st: &mut HacAppState| {
                        let gid = st.settings.selected_group_id;
                        st.open_import_dialog(ImportDraft {
                            group_id: gid,
                            auto_update: true,
                            auto_update_interval_hr: 24,
                            ..Default::default()
                        });
                    },
                ),
            ],
        ),
        _ => prism_card(
            theme,
            vec![
                section_title(theme, s.onboarding_step_connect, None),
                text(s.mode_guide_rule_desc)
                    .font(theme.kit.ty.ui)
                    .color(theme.tokens.text_muted)
                    .wrap()
                    .w_full(),
                pill_button(
                    theme,
                    "onboarding-connect-now",
                    s.dashboard_action_connect,
                    true,
                    false,
                    |st: &mut HacAppState| {
                        st.close_modal();
                        st.dispatch(AppCommand::Connect);
                    },
                ),
            ],
        ),
    };

    let progress = progress_bar(theme, (step + 1) as f32 / 3.0, false);
    let mut footer = vec![pill_button(
        theme,
        "onboarding-skip",
        s.onboarding_skip,
        false,
        false,
        |st: &mut HacAppState| st.close_modal(),
    )];
    if step > 0 {
        footer.push(pill_button(
            theme,
            "onboarding-back",
            s.back,
            false,
            false,
            |st: &mut HacAppState| {
                st.modal_edits.onboarding_step = st.modal_edits.onboarding_step.saturating_sub(1);
            },
        ));
    }
    if step < 2 {
        footer.push(pill_button(
            theme,
            "onboarding-next",
            s.confirm,
            true,
            false,
            |st: &mut HacAppState| {
                st.modal_edits.onboarding_step = (st.modal_edits.onboarding_step + 1).min(2);
            },
        ));
    } else {
        footer.push(pill_button(
            theme,
            "onboarding-finish",
            s.onboarding_get_started,
            true,
            false,
            |st: &mut HacAppState| st.close_modal(),
        ));
    }

    prism_modal_sheet(
        theme,
        "modal-onboarding",
        s.onboarding_title,
        None,
        520.0,
        None,
        vec![progress, step_card],
        footer,
        layer,
    );
}

fn view_startup_update_modal(
    state: &HacAppState,
    theme: &HacTheme,
    s: &'static UiStrings,
    layer: &mut Vec<El>,
) {
    let rel = state.update_state.release.as_ref();
    let ver = rel
        .map(|r| r.latest_version.clone())
        .unwrap_or_else(|| state.update_state.target_version.clone());
    let notes = rel
        .map(|r| r.release_notes.clone())
        .filter(|n| !n.trim().is_empty())
        .unwrap_or_else(|| format!("HacBox v{ver} is ready to download."));

    let ver_skip = ver.clone();
    let body = vec![
        key_value_row(
            theme,
            s.update_available_title,
            format!("v{} -> v{ver}", state.app_version),
            true,
            None,
        ),
        text(s.startup_update_notes_label)
            .font(theme.kit.ty.small_medium)
            .color(theme.tokens.text_muted),
        col()
            .key("modal-startup-update-notes")
            .w_full()
            .max_h(240.0)
            .padding(10.0)
            .radius(theme.tokens.radii.control)
            .fill(theme.tokens.block)
            .scroll(ScrollSpec::default())
            .child(
                text(notes)
                    .font(theme.kit.ty.small)
                    .color(theme.tokens.text)
                    .wrap()
                    .w_full(),
            ),
    ];

    let footer = vec![
        pill_button(
            theme,
            "modal-startup-upd-skip",
            s.update_skip_version,
            false,
            ver_skip.is_empty(),
            move |st: &mut HacAppState| {
                st.dispatch(AppCommand::DismissUpdateVersion(ver_skip.clone()));
                st.close_modal();
            },
        ),
        pill_button(
            theme,
            "modal-startup-upd-later",
            s.update_later,
            false,
            false,
            |st: &mut HacAppState| st.close_modal(),
        ),
        pill_button(
            theme,
            "modal-startup-upd-download",
            s.update_download_action,
            true,
            false,
            |st: &mut HacAppState| {
                st.close_modal();
                st.navigate(NavPage::Updates);
                st.dispatch(AppCommand::DownloadUpdate);
            },
        ),
    ];

    prism_modal_sheet(
        theme,
        "modal-startup-update",
        s.startup_update_title,
        None,
        520.0,
        None,
        body,
        footer,
        layer,
    );
}

fn view_style_picker_modal(
    state: &HacAppState,
    theme: &HacTheme,
    s: &'static UiStrings,
    layer: &mut Vec<El>,
) {
    let current = state.dashboard_style.to_kind();
    let make_card = |kind: DashboardStyleKind| {
        let key = format!("modal-style-picker-{}", kind.as_id().to_ascii_lowercase());
        dashboard_style_card(
            theme,
            kind,
            kind.label(s),
            current == kind,
            key,
            move |st: &mut HacAppState| {
                let next = DashboardStyle::from_kind(kind);
                st.dashboard_style = next;
                st.settings.dashboard_style = next.as_code().to_string();
                st.settings.extra.remove("dashboardStyle");
                let settings = Box::new(st.settings.clone());
                st.dispatch(AppCommand::SaveSettings {
                    settings,
                    fields: vec!["dashboardStyle".to_string()],
                    reload_if_running: false,
                });
                st.close_modal();
            },
        )
    };

    let grid = col()
        .w_full()
        .pt(2.0)
        .gap(14.0)
        .child(
            row()
                .w_full()
                .gap(14.0)
                .child(make_card(DashboardStyleKind::Landmark))
                .child(make_card(DashboardStyleKind::Bento)),
        )
        .child(
            row()
                .w_full()
                .gap(14.0)
                .child(make_card(DashboardStyleKind::Minimal))
                .child(make_card(DashboardStyleKind::Compact)),
        );

    let spec =
        ModalSheetSpec::new("modal-style-picker", s.dashboard_style_title, true).width(512.0);
    modal_sheet(
        theme,
        &spec,
        vec![grid],
        vec![],
        |st: &mut HacAppState| st.close_modal(),
        layer,
    );
}

struct GuideModeItem {
    glyph: HacGlyph,
    title: &'static str,
    badge: &'static str,
    badge_accent: Option<Color>,
    summary: &'static str,
    detail: &'static str,
}

fn view_mode_guide_modal(
    state: &HacAppState,
    theme: &HacTheme,
    s: &'static UiStrings,
    layer: &mut Vec<El>,
) {
    let t = &theme.tokens;
    let is_windows = state.platform == PlatformKind::Windows;

    let (modes, combo_label, combo_body, tip_label, tip_body, rerun_label) = match s.locale {
        ResolvedLocale::En => {
            let mut m = vec![GuideModeItem {
                glyph: HacGlyph::LocalProxy,
                title: "System Proxy",
                badge: "Browsers & Apps",
                badge_accent: Some(t.primary),
                summary: "Routes Chrome, Edge, and proxy-aware desktop apps through the local HTTP/SOCKS5 port.",
                detail: "Zero driver overhead. Best kept on for daily browsing.",
            }];
            if is_windows {
                m.push(GuideModeItem {
                    glyph: HacGlyph::Apps,
                    title: "App Bridge",
                    badge: "Recommended Pair",
                    badge_accent: Some(t.green),
                    summary: "Transparently captures only the apps you check (Git, CLI tools, IDEs, games) without creating a virtual NIC.",
                    detail: "Works alongside System Proxy. Supports 1-click CLI config sync for Git, npm, pip, and Cargo/Go.",
                });
            }
            m.push(GuideModeItem {
                glyph: HacGlyph::Bolt,
                title: "TUN Mode",
                badge: "Full-Device NIC",
                badge_accent: None,
                summary: "Creates a virtual network interface to capture all system traffic, including hidden child processes and UDP.",
                detail: if is_windows {
                    "Mutually exclusive with App Bridge. Configure Bypass / Proxy-Only lists independently in TUN Per-App."
                } else {
                    "Configure Bypass / Proxy-Only rules independently in TUN Per-App."
                },
            });
            (
                m,
                "Recommended Setup: ",
                if is_windows {
                    "Each mode works independently (System Proxy is not required by the others). For daily use, keep System Proxy + App Bridge together; switch to TUN Mode alone for whole-machine capture or UDP games."
                } else {
                    "System Proxy and TUN Mode work independently. Keep System Proxy on for browsers, or switch to TUN Mode when non-proxy-aware terminals or IDEs need routing."
                },
                "Quick Discovery: ",
                "If an app fails to route, open Tools -> Connections to inspect its active process and add it to App Bridge / TUN.",
                "Setup Wizard",
            )
        }
        ResolvedLocale::ZhTw => {
            let mut m = vec![GuideModeItem {
                glyph: HacGlyph::LocalProxy,
                title: "系統代理",
                badge: "瀏覽器與常規軟體",
                badge_accent: Some(t.primary),
                summary: "設定系統 HTTP / SOCKS5 代理連接埠，瀏覽器及支援系統代理的桌面軟體會自動套用。",
                detail: "無需驅動、零額外開銷，建議日常常駐開啟。",
            }];
            if is_windows {
                m.push(GuideModeItem {
                    glyph: HacGlyph::Apps,
                    title: "透明代理",
                    badge: "Windows 推薦搭配",
                    badge_accent: Some(t.green),
                    summary: "針對不走系統代理的軟體（如 Git、終端 CLI、開發工具、遊戲客戶端）按處理程序精準接管並嗅探網域。",
                    detail: "不建立虛擬網卡，可與「系統代理」同時開啟；支援一鍵「同步設定」寫入本地工具。",
                });
            }
            m.push(GuideModeItem {
                glyph: HacGlyph::Bolt,
                title: "TUN 模式",
                badge: "全機虛擬網卡",
                badge_accent: None,
                summary: "建立虛擬網卡接管整機流量（含未知子處理程序與 UDP），適合需要全局兜底的場景。",
                detail: if is_windows {
                    "與「透明代理」互斥；可在「TUN 分應用」中單獨設定略過或僅代理名單。"
                } else {
                    "可在「TUN 分應用」中單獨設定略過或僅代理名單。"
                },
            });
            (
                m,
                "日常推薦組合：",
                if is_windows {
                    "三個開關可獨立啟用（系統代理並非透明代理或 TUN 的前提）。日常推薦「系統代理 + 透明代理」同開；若需整機接管或 UDP 遊戲，可單開「TUN 模式」。"
                } else {
                    "系統代理與 TUN 模式可獨立啟用。日常開啟「系統代理」，需要接管終端或底層程式時可單開「TUN 模式」。"
                },
                "排障小技巧：",
                "若某軟體走不通，前往「工具 → 活躍連線」檢視實際連網處理程序並加入透明代理或 TUN 分應用。",
                "重新引導",
            )
        }
        ResolvedLocale::ZhCn => {
            let mut m = vec![GuideModeItem {
                glyph: HacGlyph::LocalProxy,
                title: "系统代理",
                badge: "浏览器与常规软件",
                badge_accent: Some(t.primary),
                summary: "配置系统 HTTP / SOCKS5 代理端口，浏览器及支持系统代理的桌面软件会自动生效。",
                detail: "无需驱动、零额外开销，建议日常常驻开启。",
            }];
            if is_windows {
                m.push(GuideModeItem {
                    glyph: HacGlyph::Apps,
                    title: "透明代理",
                    badge: "Windows 推荐搭配",
                    badge_accent: Some(t.green),
                    summary: "针对不走系统代理的软件（如 Git、终端 CLI、开发工具、游戏客户端）按进程精准接管并嗅探域名。",
                    detail: "不创建虚拟网卡，可与「系统代理」同时开启；支持一键「同步配置」写入本地工具。",
                });
            }
            m.push(GuideModeItem {
                glyph: HacGlyph::Bolt,
                title: "TUN 模式",
                badge: "全机虚拟网卡",
                badge_accent: None,
                summary: "创建虚拟网卡接管整机流量（含未知子进程与 UDP），适合需要全机兜底或外服游戏的场景。",
                detail: if is_windows {
                    "与「透明代理」互斥；可在「TUN 分应用」单独设置绕过或仅代理白名单。"
                } else {
                    "可在「TUN 分应用」单独设置绕过或仅代理白名单。"
                },
            });
            (
                m,
                "日常推荐组合：",
                if is_windows {
                    "三个开关互相独立（系统代理并非另外两种的前提）。日常推荐「系统代理 + 透明代理」同开；若需整机兜底或 UDP 游戏，直接单开「TUN 模式」即可。"
                } else {
                    "系统代理与 TUN 模式互相独立。日常开启「系统代理」，需要接管终端或底层不走代理的程序时可单开「TUN 模式」。"
                },
                "排障小技巧：",
                "若某软件走不通，去「工具 → 活跃连接」找到实际连网进程，点击加入透明代理或 TUN 分应用即可一键收录。",
                "重新配置引导",
            )
        }
    };

    let mut mode_cards = col().w_full().gap(10.0);
    for m in modes {
        let icon_well = el()
            .size(36.0, 36.0)
            .radius(11.0)
            .continuous_corners()
            .fill(t.primary.alpha(0.12))
            .center()
            .child(hac_icon(m.glyph, 18.0, t.primary, false))
            .a11y_hidden();

        let copy_col = col()
            .grow(1.0)
            .shrink()
            .min_w(0.0)
            .gap(4.0)
            .child(
                row()
                    .w_full()
                    .center_y()
                    .flex_wrap()
                    .gap(8.0)
                    .child(
                        text(m.title)
                            .font(theme.ty.row_title_medium)
                            .color(t.text)
                            .single_line(),
                    )
                    .child(tiny_tag_pill(theme, m.badge, m.badge_accent)),
            )
            .child(
                text(m.summary)
                    .font(theme.ty.caption)
                    .color(t.text)
                    .wrap()
                    .w_full(),
            )
            .child(
                text(m.detail)
                    .font(theme.ty.micro)
                    .color(t.text_muted)
                    .wrap()
                    .w_full(),
            );

        mode_cards = mode_cards.child(
            row()
                .w_full()
                .padding(14.0)
                .gap(14.0)
                .items_start()
                .radius(18.0)
                .continuous_corners()
                .fill(t.block)
                .border(1.0, t.card_border)
                .child(icon_well)
                .child(copy_col),
        );
    }

    // Borderless soft-blue tip strip matching Electron Image 6
    let tip_box = col()
        .w_full()
        .px(16.0)
        .py(12.0)
        .gap(8.0)
        .radius(16.0)
        .continuous_corners()
        .fill(t.primary.alpha(0.07))
        .child(
            col()
                .w_full()
                .gap(2.0)
                .child(
                    text(combo_label)
                        .font(theme.ty.caption_medium)
                        .color(t.primary),
                )
                .child(
                    text(combo_body)
                        .font(theme.ty.caption)
                        .color(t.text)
                        .wrap()
                        .w_full(),
                ),
        )
        .child(
            col()
                .w_full()
                .gap(2.0)
                .child(
                    text(tip_label)
                        .font(theme.ty.caption_medium)
                        .color(t.primary),
                )
                .child(
                    text(tip_body)
                        .font(theme.ty.caption)
                        .color(t.text_muted)
                        .wrap()
                        .w_full(),
                ),
        );

    let footer_row = row()
        .w_full()
        .pt(4.0)
        .center_y()
        .justify_between()
        .child(prism_pill_button(
            theme,
            "mode-guide-rerun-onboarding",
            rerun_label,
            None,
            PrismButtonVariant::Ghost,
            PrismButtonSize::Sm,
            false,
            |st: &mut HacAppState| {
                st.modal = ActiveModal::Onboarding;
                st.sync_modal_edits_from_active();
            },
        ))
        .child(prism_pill_button(
            theme,
            "modal-mode-guide-done",
            s.done,
            None,
            PrismButtonVariant::Primary,
            PrismButtonSize::Sm,
            false,
            |st: &mut HacAppState| st.close_modal(),
        ));

    let spec = ModalSheetSpec::new("modal-mode-guide", s.usage_guide_title, true).width(576.0);
    modal_sheet(
        theme,
        &spec,
        vec![mode_cards, tip_box, footer_row],
        vec![],
        |st: &mut HacAppState| st.close_modal(),
        layer,
    );
}
