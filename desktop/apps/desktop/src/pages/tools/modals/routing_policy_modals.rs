//! Routing, Policy Group, Overrides, RuleSets, Per-App Manual Rule & Quick-Route modals
//! (1:1 Electron Prism rebuild; zero legacy `pill_button`/`segmented_control`/`setting_toggle_row`).

use std::collections::{BTreeMap, HashSet};
use std::time::{SystemTime, UNIX_EPOCH};

use hacbox_core_client::{
    GroupNodeAppend, OverrideConfig, PerAppEntry, PolicyGroup, RoutingProfile, RoutingRule,
    RuleSetEntry,
};
use hacbox_platform::PlatformKind;
use hacbox_ui::{
    AlertTone, HacGlyph, HacTheme, Placement, PrismButtonSize, PrismButtonVariant,
    PrismSelectOption, PrismSettingRowSpec, ResolvedLocale, SegmentOption, TextFieldSpec,
    ToastTone, UiStrings, chip_row, empty_state, filter_chip, flag_text_inline, format_bytes,
    hac_icon, inline_alert_banner, labeled_text_input, labeled_textarea, prism_checkbox,
    prism_group_label, prism_modal_form_group, prism_pill_button, prism_ring_spinner_paced,
    prism_segmented_control, prism_segmented_control_inset, prism_select, prism_setting_row,
    prism_switch_row, prism_top_icon_button, protocol_short_tag, search_pill, tiny_tag_pill,
};
use rune::{Cursor, El, ScrollSpec, Tx, col, el, row, text};

use super::{modal_is_gpu, prism_modal_sheet};
use crate::app_state::{
    ActiveModal, HacAppState, OverrideSection, OverridesDraft, PerAppManualRuleDraft,
    PolicyGroupDraft, QuickRouteDraft, RoutingProfileEditDraft, RoutingProfilesManagerDraft,
    RoutingRuleDraft,
};
use crate::commands::AppCommand;

const INFO_NODE_FILTER_REGEX: &str = "剩余流量|套餐到期|过期|官网|流量重置";

fn is_valid_ruleset_tag(tag: &str) -> bool {
    let trimmed = tag.trim();
    let bytes = trimmed.as_bytes();
    if bytes.is_empty() || bytes.len() > 64 || trimmed.contains("..") {
        return false;
    }
    let first = bytes[0];
    if !first.is_ascii_alphanumeric() {
        return false;
    }
    bytes
        .iter()
        .all(|&b| b.is_ascii_alphanumeric() || matches!(b, b'_' | b'-' | b'.' | b'!' | b'@'))
}

fn split_non_empty_lines(raw: &str) -> Vec<String> {
    raw.lines()
        .map(str::trim)
        .filter(|l| !l.is_empty())
        .map(ToOwned::to_owned)
        .collect()
}

fn build_override_json_from_state(st: &HacAppState) -> Result<String, String> {
    let ActiveModal::OverridesEditor(ref d) = st.modal else {
        return Ok(String::new());
    };
    let mut cfg: OverrideConfig = d.config.clone();

    let prepend = split_non_empty_lines(&st.modal_edits.overrides_prepend_rules.text);
    cfg.prepend_rules = if prepend.is_empty() {
        None
    } else {
        Some(prepend)
    };

    let append = split_non_empty_lines(&st.modal_edits.overrides_append_rules.text);
    cfg.append_rules = if append.is_empty() {
        None
    } else {
        Some(append)
    };

    let mut hosts_map: BTreeMap<String, Vec<String>> = BTreeMap::new();
    for (domain, ips_raw) in &d.hosts_rows {
        let dom = domain.trim();
        if dom.is_empty() {
            continue;
        }
        let ips: Vec<String> = ips_raw
            .split([',', ';', ' '])
            .map(str::trim)
            .filter(|ip| !ip.is_empty())
            .map(ToOwned::to_owned)
            .collect();
        if !ips.is_empty() {
            hosts_map.insert(dom.to_string(), ips);
        }
    }
    cfg.hosts = if hosts_map.is_empty() {
        None
    } else {
        Some(hosts_map)
    };

    let direct_dns = st.modal_edits.overrides_direct_dns.text.trim();
    cfg.direct_dns = if direct_dns.is_empty() {
        None
    } else {
        Some(direct_dns.to_string())
    };
    let remote_dns = st.modal_edits.overrides_remote_dns.text.trim();
    cfg.remote_dns = if remote_dns.is_empty() {
        None
    } else {
        Some(remote_dns.to_string())
    };

    let merge_patch = st.modal_edits.overrides_merge_patch.text.trim();
    if !merge_patch.is_empty() {
        match serde_json::from_str::<serde_json::Value>(merge_patch) {
            Ok(v) if v.is_object() => {
                cfg.json_merge_patch = Some(merge_patch.to_string());
            }
            Ok(_) => {
                return Err("JSON Merge Patch must be a JSON object ({ ... })".to_string());
            }
            Err(e) => {
                return Err(format!("JSON Merge Patch syntax error: {e}"));
            }
        }
    } else {
        cfg.json_merge_patch = None;
    }

    if cfg.append_node_groups.as_ref().is_some_and(Vec::is_empty) {
        cfg.append_node_groups = None;
    }

    serde_json::to_string(&cfg).map_err(|e| e.to_string())
}

fn subview_back_header(
    theme: &HacTheme,
    key: &str,
    back_label: &str,
    title: &str,
    on_back: impl Fn(&mut HacAppState) + 'static,
) -> El {
    let t = &theme.tokens;
    row()
        .w_full()
        .center_y()
        .gap(10.0)
        .child(prism_pill_button(
            theme,
            key,
            back_label,
            Some(HacGlyph::Back),
            PrismButtonVariant::Ghost,
            PrismButtonSize::Sm,
            false,
            on_back,
        ))
        .child(
            text(title.to_owned())
                .font(theme.ty.card_title)
                .color(t.text)
                .truncate(),
        )
}

// ---------------------------------------------------------------------------
// 1. OverridesEditor (Structured OverrideConfig + 6 Drill-Ins + Preview)
// ---------------------------------------------------------------------------

pub(super) fn view_overrides_modal(
    state: &HacAppState,
    draft: &OverridesDraft,
    theme: &HacTheme,
    s: &'static UiStrings,
    layer: &mut Vec<El>,
) {
    let t = &theme.tokens;
    let is_en = s.locale == ResolvedLocale::En;
    let policy_mode = state.settings.policy_groups_enabled.unwrap_or(false);
    let back_label = if is_en { "Back" } else { "返回" };

    // Preview sub-view (760pt)
    if draft.preview_open {
        let mut body: Vec<El> = vec![subview_back_header(
            theme,
            "modal-overrides-preview-back",
            back_label,
            s.preview_config_btn,
            |st: &mut HacAppState| {
                if let ActiveModal::OverridesEditor(ref mut d) = st.modal {
                    d.preview_open = false;
                }
            },
        )];

        if let Some(err) = draft
            .check_error
            .as_deref()
            .filter(|e| !e.trim().is_empty())
        {
            body.push(inline_alert_banner(
                theme,
                AlertTone::Danger,
                None,
                err,
                None,
            ));
        } else if draft.preview_valid {
            body.push(inline_alert_banner(
                theme,
                AlertTone::Success,
                None,
                s.overrides_valid_banner,
                None,
            ));
        }

        if !draft.preview_warnings.is_empty() {
            let warn_text = draft.preview_warnings.join("\n");
            body.push(inline_alert_banner(
                theme,
                AlertTone::Warning,
                Some(s.overrides_warnings_title),
                warn_text,
                None,
            ));
        }

        let loading_str = if is_en { "Loading..." } else { "加载中..." };
        let copy_str = if is_en { "Copy" } else { "复制" };
        let json_out = draft
            .preview_output
            .as_deref()
            .filter(|j| !j.trim().is_empty())
            .unwrap_or(loading_str);

        body.push(
            col()
                .key("modal-overrides-preview-json-scroll")
                .w_full()
                .max_h(340.0)
                .padding(14.0)
                .radius(14.0)
                .continuous_corners()
                .fill(t.block)
                .border(1.0, t.card_border)
                .scroll(ScrollSpec::default())
                .child(
                    text(json_out.to_owned())
                        .font(theme.ty.mono_sm)
                        .color(t.text)
                        .wrap()
                        .w_full(),
                ),
        );

        let copy_json = draft.preview_output.clone().unwrap_or_default();
        let footer = vec![
            prism_pill_button(
                theme,
                "modal-overrides-preview-copy",
                copy_str,
                Some(HacGlyph::Copy),
                PrismButtonVariant::Secondary,
                PrismButtonSize::Md,
                copy_json.trim().is_empty(),
                move |st: &mut HacAppState, tx: &mut Tx| {
                    st.copy_text_with_toast(tx, copy_json.clone());
                },
            ),
            prism_pill_button(
                theme,
                "modal-overrides-preview-done",
                back_label,
                None,
                PrismButtonVariant::Primary,
                PrismButtonSize::Md,
                false,
                |st: &mut HacAppState| {
                    if let ActiveModal::OverridesEditor(ref mut d) = st.modal {
                        d.preview_open = false;
                    }
                },
            ),
        ];

        prism_modal_sheet(
            theme,
            "modal-overrides",
            s.overrides_editor_title,
            None,
            760.0,
            Some(660.0),
            body,
            footer,
            layer,
        );
        return;
    }

    let mut body: Vec<El> = Vec::new();

    match draft.section {
        OverrideSection::Summary => {
            body.push(prism_modal_form_group(
                theme,
                vec![prism_switch_row(
                    theme,
                    "modal-overrides-enable-toggle",
                    Some(HacGlyph::Tune),
                    s.overrides_enable_label,
                    None,
                    draft.config.enabled,
                    false,
                    |st: &mut HacAppState| {
                        if let ActiveModal::OverridesEditor(ref mut d) = st.modal {
                            d.config.enabled = !d.config.enabled;
                        }
                    },
                )],
            ));

            let inject_count = draft
                .config
                .append_node_groups
                .as_ref()
                .map(|v| v.len())
                .unwrap_or(0);
            let prepend_count =
                split_non_empty_lines(&state.modal_edits.overrides_prepend_rules.text).len();
            let append_count =
                split_non_empty_lines(&state.modal_edits.overrides_append_rules.text).len();
            let hosts_count = draft.hosts_rows.len();
            let dns_configured = !state
                .modal_edits
                .overrides_direct_dns
                .text
                .trim()
                .is_empty()
                || !state
                    .modal_edits
                    .overrides_remote_dns
                    .text
                    .trim()
                    .is_empty();
            let patch_configured = !state
                .modal_edits
                .overrides_merge_patch
                .text
                .trim()
                .is_empty();

            let count_str = |n: usize| -> String {
                if n == 0 {
                    s.off_label.to_string()
                } else {
                    format!("{n}")
                }
            };
            let configured_str = |on: bool| -> &'static str {
                if on {
                    if is_en { "Configured" } else { "已配置" }
                } else {
                    s.off_label
                }
            };

            let mut rows: Vec<El> = Vec::new();
            if policy_mode {
                let inject_val = count_str(inject_count);
                rows.push(prism_setting_row(
                    theme,
                    &PrismSettingRowSpec::new("modal-ov-sec-nodes", s.overrides_inject_nodes)
                        .glyph(HacGlyph::Proxies)
                        .value_text(&inject_val)
                        .show_chevron(true),
                    None,
                    |st: &mut HacAppState| {
                        if let ActiveModal::OverridesEditor(ref mut d) = st.modal {
                            d.section = OverrideSection::AppendNodes;
                            if d.append_node_target.is_empty()
                                && let Some(pg) = st.policy_groups.first()
                            {
                                d.append_node_target = pg.tag.clone();
                            }
                        }
                    },
                ));
            }

            let prepend_val = count_str(prepend_count);
            rows.push(prism_setting_row(
                theme,
                &PrismSettingRowSpec::new("modal-ov-sec-prepend", s.overrides_prepend_rules)
                    .glyph(HacGlyph::Route)
                    .value_text(&prepend_val)
                    .show_chevron(true),
                None,
                |st: &mut HacAppState| {
                    if let ActiveModal::OverridesEditor(ref mut d) = st.modal {
                        d.section = OverrideSection::PrependRules;
                    }
                },
            ));

            let append_val = count_str(append_count);
            rows.push(prism_setting_row(
                theme,
                &PrismSettingRowSpec::new("modal-ov-sec-append", s.overrides_append_rules)
                    .glyph(HacGlyph::Route)
                    .value_text(&append_val)
                    .show_chevron(true),
                None,
                |st: &mut HacAppState| {
                    if let ActiveModal::OverridesEditor(ref mut d) = st.modal {
                        d.section = OverrideSection::AppendRules;
                    }
                },
            ));

            let hosts_val = count_str(hosts_count);
            rows.push(prism_setting_row(
                theme,
                &PrismSettingRowSpec::new("modal-ov-sec-hosts", s.overrides_static_hosts)
                    .glyph(HacGlyph::Connections)
                    .value_text(&hosts_val)
                    .show_chevron(true),
                None,
                |st: &mut HacAppState| {
                    if let ActiveModal::OverridesEditor(ref mut d) = st.modal {
                        d.section = OverrideSection::Hosts;
                    }
                },
            ));

            rows.push(prism_setting_row(
                theme,
                &PrismSettingRowSpec::new("modal-ov-sec-dns", s.overrides_dns_section)
                    .glyph(HacGlyph::Cloud)
                    .value_text(configured_str(dns_configured))
                    .show_chevron(true),
                None,
                |st: &mut HacAppState| {
                    if let ActiveModal::OverridesEditor(ref mut d) = st.modal {
                        d.section = OverrideSection::Dns;
                    }
                },
            ));

            rows.push(prism_setting_row(
                theme,
                &PrismSettingRowSpec::new("modal-ov-sec-patch", s.overrides_json_patch)
                    .glyph(HacGlyph::Code)
                    .value_text(configured_str(patch_configured))
                    .show_chevron(true),
                None,
                |st: &mut HacAppState| {
                    if let ActiveModal::OverridesEditor(ref mut d) = st.modal {
                        d.section = OverrideSection::JsonPatch;
                    }
                },
            ));

            body.push(prism_modal_form_group(theme, rows));
        }

        OverrideSection::AppendNodes => {
            body.push(subview_back_header(
                theme,
                "modal-ov-back",
                back_label,
                s.overrides_inject_nodes,
                |st: &mut HacAppState| {
                    if let ActiveModal::OverridesEditor(ref mut d) = st.modal {
                        d.section = OverrideSection::Summary;
                    }
                },
            ));

            let pg_options: Vec<PrismSelectOption> = state
                .policy_groups
                .iter()
                .map(|g| PrismSelectOption::new(g.tag.clone(), g.tag.clone()))
                .collect();
            if pg_options.is_empty() {
                body.push(empty_state(theme, s.policy_group_empty, "", None));
            } else {
                let target = if draft.append_node_target.is_empty() {
                    pg_options[0].value.clone()
                } else {
                    draft.append_node_target.clone()
                };
                body.push(prism_select(
                    theme,
                    "modal-ov-target-pg",
                    s.overrides_inject_nodes,
                    &pg_options,
                    &target,
                    state.is_popover_open("modal-ov-target-pg"),
                    false,
                    Placement::BottomStart,
                    |st: &mut HacAppState| st.toggle_popover("modal-ov-target-pg"),
                    |st: &mut HacAppState, val: &str| {
                        if let ActiveModal::OverridesEditor(ref mut d) = st.modal {
                            d.append_node_target = val.to_string();
                        }
                    },
                    |st: &mut HacAppState| st.close_popover(),
                    layer,
                ));

                let mut node_chips: Vec<El> = Vec::new();
                for p in state.profiles.iter().take(48) {
                    let node_ref = format!("node:{}", p.id);
                    let active = draft.append_node_refs.contains(&node_ref);
                    node_chips.push(filter_chip(
                        theme,
                        format!("modal-ov-node-{}", p.id),
                        p.name.clone(),
                        None,
                        active,
                        move |st: &mut HacAppState| {
                            if let ActiveModal::OverridesEditor(ref mut d) = st.modal {
                                if let Some(pos) =
                                    d.append_node_refs.iter().position(|r| r == &node_ref)
                                {
                                    d.append_node_refs.remove(pos);
                                } else {
                                    d.append_node_refs.push(node_ref.clone());
                                }
                            }
                        },
                    ));
                }
                body.push(chip_row(node_chips));

                let add_disabled = draft.append_node_refs.is_empty() || target.is_empty();
                let target_for_add = target.clone();
                body.push(row().w_full().justify_end().child(prism_pill_button(
                    theme,
                    "modal-ov-add-inject",
                    if is_en {
                        "Add Injection"
                    } else {
                        "添加注入"
                    },
                    Some(HacGlyph::Add),
                    PrismButtonVariant::Secondary,
                    PrismButtonSize::Sm,
                    add_disabled,
                    move |st: &mut HacAppState| {
                        if let ActiveModal::OverridesEditor(ref mut d) = st.modal {
                            let refs = std::mem::take(&mut d.append_node_refs);
                            if !refs.is_empty() {
                                let list = d.config.append_node_groups.get_or_insert_with(Vec::new);
                                if let Some(existing) = list
                                    .iter_mut()
                                    .find(|item| item.target_group_tag == target_for_add)
                                {
                                    for r in refs {
                                        if !existing.member_refs.contains(&r) {
                                            existing.member_refs.push(r);
                                        }
                                    }
                                } else {
                                    list.push(GroupNodeAppend {
                                        target_group_tag: target_for_add.clone(),
                                        member_refs: refs,
                                    });
                                }
                            }
                        }
                    },
                )));
            }

            if let Some(ref entries) = draft.config.append_node_groups
                && !entries.is_empty()
            {
                let mut list_rows = Vec::new();
                for (idx, item) in entries.iter().enumerate() {
                    let count_str = s.nodes_count(item.member_refs.len());
                    list_rows.push(
                        row()
                            .w_full()
                            .px(16.0)
                            .py(10.0)
                            .center_y()
                            .justify_between()
                            .child(
                                col()
                                    .grow(1.0)
                                    .shrink()
                                    .min_w(0.0)
                                    .gap(2.0)
                                    .child(flag_text_inline(
                                        theme,
                                        &item.target_group_tag,
                                        theme.ty.row_title_medium,
                                        t.text,
                                        18.0,
                                        12.0,
                                    ))
                                    .child(
                                        text(count_str).font(theme.ty.caption).color(t.text_muted),
                                    ),
                            )
                            .child(prism_top_icon_button(
                                theme,
                                format!("modal-ov-rm-inject-{idx}"),
                                HacGlyph::Delete,
                                s.delete,
                                false,
                                false,
                                move |st: &mut HacAppState| {
                                    if let ActiveModal::OverridesEditor(ref mut d) = st.modal
                                        && let Some(ref mut list) = d.config.append_node_groups
                                        && idx < list.len()
                                    {
                                        list.remove(idx);
                                    }
                                },
                            )),
                    );
                }
                body.push(prism_modal_form_group(theme, list_rows));
            }
        }

        OverrideSection::PrependRules => {
            body.push(subview_back_header(
                theme,
                "modal-ov-back",
                back_label,
                s.overrides_prepend_rules,
                |st: &mut HacAppState| {
                    if let ActiveModal::OverridesEditor(ref mut d) = st.modal {
                        d.section = OverrideSection::Summary;
                    }
                },
            ));
            body.push(labeled_textarea(
                theme,
                "modal-ov-prepend-rules",
                s.overrides_prepend_rules,
                "DOMAIN-SUFFIX,example.com,PROXY\nIP-CIDR,10.0.0.0/8,DIRECT",
                None,
                9,
                &state.modal_edits.overrides_prepend_rules,
                |st: &mut HacAppState| &mut st.modal_edits.overrides_prepend_rules,
            ));
        }

        OverrideSection::AppendRules => {
            body.push(subview_back_header(
                theme,
                "modal-ov-back",
                back_label,
                s.overrides_append_rules,
                |st: &mut HacAppState| {
                    if let ActiveModal::OverridesEditor(ref mut d) = st.modal {
                        d.section = OverrideSection::Summary;
                    }
                },
            ));
            body.push(labeled_textarea(
                theme,
                "modal-ov-append-rules",
                s.overrides_append_rules,
                "DOMAIN-KEYWORD,internal,DIRECT",
                None,
                9,
                &state.modal_edits.overrides_append_rules,
                |st: &mut HacAppState| &mut st.modal_edits.overrides_append_rules,
            ));
        }

        OverrideSection::Hosts => {
            body.push(subview_back_header(
                theme,
                "modal-ov-back",
                back_label,
                s.overrides_static_hosts,
                |st: &mut HacAppState| {
                    if let ActiveModal::OverridesEditor(ref mut d) = st.modal {
                        d.section = OverrideSection::Summary;
                    }
                },
            ));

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
                            .child(labeled_text_input(
                                theme,
                                &TextFieldSpec::new(
                                    "modal-ov-host-dom",
                                    if is_en { "Domain" } else { "域名" },
                                )
                                .placeholder("example.local")
                                .mono(),
                                &state.modal_edits.overrides_host_domain,
                                |st: &mut HacAppState| &mut st.modal_edits.overrides_host_domain,
                            )),
                    )
                    .child(
                        col()
                            .grow(1.0)
                            .shrink()
                            .min_w(0.0)
                            .child(labeled_text_input(
                                theme,
                                &TextFieldSpec::new("modal-ov-host-ips", "IP")
                                    .placeholder("127.0.0.1")
                                    .mono(),
                                &state.modal_edits.overrides_host_ips,
                                |st: &mut HacAppState| &mut st.modal_edits.overrides_host_ips,
                            )),
                    )
                    .child(prism_pill_button(
                        theme,
                        "modal-ov-host-add",
                        if is_en { "Add" } else { "添加" },
                        Some(HacGlyph::Add),
                        PrismButtonVariant::Secondary,
                        PrismButtonSize::Md,
                        false,
                        |st: &mut HacAppState| {
                            let dom = st.modal_edits.overrides_host_domain.text.trim().to_string();
                            let ips = st.modal_edits.overrides_host_ips.text.trim().to_string();
                            if !dom.is_empty() && !ips.is_empty() {
                                if let ActiveModal::OverridesEditor(ref mut d) = st.modal {
                                    d.hosts_rows.push((dom, ips));
                                }
                                st.modal_edits.overrides_host_domain.clear();
                                st.modal_edits.overrides_host_ips.clear();
                            }
                        },
                    )),
            );

            if !draft.hosts_rows.is_empty() {
                let mut host_els = Vec::new();
                for (idx, (dom, ips)) in draft.hosts_rows.iter().enumerate() {
                    host_els.push(
                        row()
                            .w_full()
                            .px(16.0)
                            .py(10.0)
                            .center_y()
                            .justify_between()
                            .gap(8.0)
                            .child(
                                col()
                                    .grow(1.0)
                                    .shrink()
                                    .min_w(0.0)
                                    .gap(2.0)
                                    .child(
                                        text(dom.clone())
                                            .font(theme.ty.mono_sm)
                                            .color(t.text)
                                            .truncate(),
                                    )
                                    .child(
                                        text(ips.clone())
                                            .font(theme.ty.caption)
                                            .color(t.text_muted)
                                            .truncate(),
                                    ),
                            )
                            .child(prism_top_icon_button(
                                theme,
                                format!("modal-ov-host-rm-{idx}"),
                                HacGlyph::Delete,
                                s.delete,
                                false,
                                false,
                                move |st: &mut HacAppState| {
                                    if let ActiveModal::OverridesEditor(ref mut d) = st.modal
                                        && idx < d.hosts_rows.len()
                                    {
                                        d.hosts_rows.remove(idx);
                                    }
                                },
                            )),
                    );
                }
                body.push(prism_modal_form_group(theme, host_els));
            }
        }

        OverrideSection::Dns => {
            body.push(subview_back_header(
                theme,
                "modal-ov-back",
                back_label,
                s.overrides_dns_section,
                |st: &mut HacAppState| {
                    if let ActiveModal::OverridesEditor(ref mut d) = st.modal {
                        d.section = OverrideSection::Summary;
                    }
                },
            ));
            body.push(labeled_text_input(
                theme,
                &TextFieldSpec::new("modal-ov-direct-dns", s.direct_dns_label)
                    .placeholder("https://223.5.5.5/dns-query")
                    .mono(),
                &state.modal_edits.overrides_direct_dns,
                |st: &mut HacAppState| &mut st.modal_edits.overrides_direct_dns,
            ));
            body.push(labeled_text_input(
                theme,
                &TextFieldSpec::new("modal-ov-remote-dns", s.remote_dns_label)
                    .placeholder("https://1.1.1.1/dns-query")
                    .mono(),
                &state.modal_edits.overrides_remote_dns,
                |st: &mut HacAppState| &mut st.modal_edits.overrides_remote_dns,
            ));
        }

        OverrideSection::JsonPatch => {
            body.push(subview_back_header(
                theme,
                "modal-ov-back",
                back_label,
                s.overrides_json_patch,
                |st: &mut HacAppState| {
                    if let ActiveModal::OverridesEditor(ref mut d) = st.modal {
                        d.section = OverrideSection::Summary;
                    }
                },
            ));
            body.push(labeled_textarea(
                theme,
                "modal-ov-merge-patch",
                s.overrides_json_patch,
                "{\n  \"log\": { \"level\": \"warn\" }\n}",
                None,
                10,
                &state.modal_edits.overrides_merge_patch,
                |st: &mut HacAppState| &mut st.modal_edits.overrides_merge_patch,
            ));
        }
    }

    if let Some(err) = draft
        .check_error
        .as_deref()
        .filter(|e| !e.trim().is_empty())
    {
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
            "modal-overrides-cancel",
            s.cancel,
            None,
            PrismButtonVariant::Ghost,
            PrismButtonSize::Md,
            false,
            |st: &mut HacAppState| st.close_modal(),
        ),
        prism_pill_button(
            theme,
            "modal-overrides-preview-btn",
            s.overrides_validate_preview,
            Some(HacGlyph::Code),
            PrismButtonVariant::Secondary,
            PrismButtonSize::Md,
            false,
            |st: &mut HacAppState| match build_override_json_from_state(st) {
                Ok(json) => {
                    if let ActiveModal::OverridesEditor(ref mut d) = st.modal {
                        d.check_error = None;
                        d.override_json = json.clone();
                        d.preview_open = true;
                        d.preview_output = None;
                    }
                    st.dispatch(AppCommand::PreviewConfig {
                        override_json: Some(json),
                    });
                }
                Err(e) => {
                    if let ActiveModal::OverridesEditor(ref mut d) = st.modal {
                        d.check_error = Some(e);
                    }
                }
            },
        ),
        prism_pill_button(
            theme,
            "modal-overrides-save",
            s.save,
            Some(HacGlyph::Check),
            PrismButtonVariant::Primary,
            PrismButtonSize::Md,
            false,
            |st: &mut HacAppState| match build_override_json_from_state(st) {
                Ok(json) => {
                    st.settings.override_json = Some(json);
                    st.dispatch(AppCommand::SaveSettings {
                        settings: Box::new(st.settings.clone()),
                        fields: vec!["overrideJson".into()],
                        reload_if_running: true,
                    });
                    st.close_modal();
                }
                Err(e) => {
                    if let ActiveModal::OverridesEditor(ref mut d) = st.modal {
                        d.check_error = Some(e);
                    }
                }
            },
        ),
    ];

    prism_modal_sheet(
        theme,
        "modal-overrides",
        s.overrides_editor_title,
        None,
        560.0,
        Some(620.0),
        body,
        footer,
        layer,
    );
}

fn append_policy_options(opts: &mut Vec<(String, String)>, state: &HacAppState) {
    if state.settings.policy_groups_enabled.unwrap_or(false) {
        let mut seen = HashSet::new();
        for pg in &state.policy_groups {
            if seen.insert(&pg.tag) {
                opts.push((format!("pg:{}", pg.tag), pg.tag.clone()));
            }
        }
    }
}

fn matches_route_option(active: &str, option: &str) -> bool {
    if let Some(tag) = option.strip_prefix("pg:") {
        PolicyGroupDraft::references_policy(active, tag)
    } else {
        active.eq_ignore_ascii_case(option)
    }
}

fn format_rule_outbound_label(state: &HacAppState, s: &'static UiStrings, raw: &str) -> String {
    let trimmed = raw.trim();
    if trimmed.eq_ignore_ascii_case("direct") {
        s.outbound_direct.to_string()
    } else if trimmed.eq_ignore_ascii_case("block") || trimmed.eq_ignore_ascii_case("reject") {
        s.outbound_block.to_string()
    } else if trimmed.eq_ignore_ascii_case("proxy") {
        s.outbound_proxy.to_string()
    } else if let Some(pg) = trimmed.strip_prefix("pg:") {
        pg.trim().to_string()
    } else if let Some(pid_str) = trimmed
        .strip_prefix("node:")
        .or_else(|| trimmed.strip_prefix("node_"))
        && let Ok(pid) = pid_str.trim().parse::<i64>()
        && let Some(p) = state.profiles.iter().find(|p| p.id == pid)
    {
        p.name.clone()
    } else {
        trimmed.to_string()
    }
}

fn rule_match_preview(r: &RoutingRule) -> Option<String> {
    for raw in [
        r.rule_sets.as_str(),
        r.domains.as_str(),
        r.domain_suffixes.as_str(),
        r.domain_keywords.as_str(),
        r.process_names.as_str(),
        r.process_paths.as_str(),
        r.ip_cidrs.as_str(),
        r.ports.as_str(),
        r.network.as_str(),
    ] {
        let items: Vec<&str> = raw
            .split([',', '\n', ';'])
            .map(str::trim)
            .filter(|v| !v.is_empty())
            .collect();
        if !items.is_empty() {
            return if items.len() <= 2 {
                Some(items.join(", "))
            } else {
                Some(format!("{}, {} +{}", items[0], items[1], items.len() - 2))
            };
        }
    }
    None
}

#[allow(clippy::too_many_arguments)]
fn checkbox_picker_row<F>(
    theme: &HacTheme,
    key: String,
    title: String,
    subtitle: Option<String>,
    checked: bool,
    right: El,
    on_toggle: F,
) -> El
where
    F: Fn(&mut HacAppState) + Clone + 'static,
{
    let t = &theme.tokens;
    let chk_key = format!("{key}-chk");
    let mut text_col = col()
        .grow(1.0)
        .shrink()
        .min_w(0.0)
        .gap(2.0)
        .child(flag_text_inline(
            theme,
            &title,
            if checked {
                theme.ty.row_title_medium
            } else {
                theme.ty.row_title
            },
            if checked { t.primary } else { t.text },
            18.0,
            12.0,
        ));
    if let Some(sub) = subtitle
        && !sub.trim().is_empty()
    {
        text_col = text_col.child(
            text(sub)
                .font(theme.ty.mono_sm)
                .color(t.text_muted)
                .truncate(),
        );
    }

    let on_chk = on_toggle.clone();
    row()
        .key(key)
        .role("button")
        .label(title.clone())
        .focusable(true)
        .cursor(Cursor::Pointer)
        .w_full()
        .px(16.0)
        .py(10.0)
        .center_y()
        .justify_between()
        .gap(12.0)
        .hover_fill(t.hover)
        .press_fill(t.pressed)
        .on_press(on_toggle)
        .child(
            row()
                .grow(1.0)
                .shrink()
                .min_w(0.0)
                .center_y()
                .gap(12.0)
                .child(prism_checkbox(
                    theme, chk_key, title, checked, false, on_chk,
                ))
                .child(text_col),
        )
        .child(right)
}

// ---------------------------------------------------------------------------
// 2. PolicyGroupEditor (Lossless Clone-Before-Mutate + 4 Node Sources + Sub-Views)
// ---------------------------------------------------------------------------

pub(super) fn view_policy_group_modal(
    state: &HacAppState,
    draft: &PolicyGroupDraft,
    theme: &HacTheme,
    s: &'static UiStrings,
    layer: &mut Vec<El>,
) {
    let t = &theme.tokens;
    let is_en = s.locale == ResolvedLocale::En;
    let is_edit = draft.id > 0;
    let title = if is_edit { s.edit } else { s.policy_group_add };
    let back_label = if is_en { "Back" } else { "返回" };

    // Sub-view 1: Select Manual / Pinned Nodes
    if draft.sub_view == 1 {
        let query = state
            .modal_edits
            .pg_node_search
            .text
            .trim()
            .to_ascii_lowercase();
        let show_group_sub = state.groups.len() > 1;
        let group_names: BTreeMap<i64, &str> = state
            .groups
            .iter()
            .map(|g| (g.id, g.name.as_str()))
            .collect();
        let mut list_rows: Vec<El> = Vec::new();
        let mut shown = 0usize;
        for p in &state.profiles {
            if p.protocol.trim().eq_ignore_ascii_case("CUSTOM") {
                continue;
            }
            let group_label = group_names.get(&p.group_id).copied();
            if !query.is_empty()
                && !p.name.to_ascii_lowercase().contains(&query)
                && !p.protocol.to_ascii_lowercase().contains(&query)
                && !group_label.is_some_and(|gn| gn.to_ascii_lowercase().contains(&query))
            {
                continue;
            }
            shown += 1;
            let node_ref = format!("node:{}", p.id);
            let checked = draft.member_refs.contains(&node_ref);
            let subtitle = show_group_sub
                .then_some(group_label)
                .flatten()
                .map(str::to_string);
            list_rows.push(checkbox_picker_row(
                theme,
                format!("modal-pg-pick-node-{}", p.id),
                p.name.clone(),
                subtitle,
                checked,
                tiny_tag_pill(theme, protocol_short_tag(&p.protocol), None),
                move |st: &mut HacAppState| {
                    if let ActiveModal::PolicyGroupEditor(ref mut d) = st.modal {
                        if let Some(pos) = d.member_refs.iter().position(|r| r == &node_ref) {
                            d.member_refs.remove(pos);
                        } else {
                            d.member_refs.push(node_ref.clone());
                        }
                        d.source_touched = true;
                    }
                },
            ));
            if shown >= 200 {
                break;
            }
        }

        let picker_title = if draft.node_source == "manual" {
            s.pg_select_nodes
        } else if is_en {
            "Pinned Nodes"
        } else {
            "额外固定节点"
        };
        let body = vec![
            subview_back_header(
                theme,
                "modal-pg-sub-back",
                back_label,
                picker_title,
                |st: &mut HacAppState| {
                    if let ActiveModal::PolicyGroupEditor(ref mut d) = st.modal {
                        d.sub_view = 0;
                    }
                },
            ),
            search_pill(
                theme,
                "modal-pg-node-search",
                s.search_placeholder,
                true,
                &state.modal_edits.pg_node_search,
                |st: &mut HacAppState| &mut st.modal_edits.pg_node_search,
            ),
            if list_rows.is_empty() {
                empty_state(theme, s.no_nodes_yet, "", None)
            } else {
                prism_modal_form_group(theme, list_rows)
            },
        ];

        prism_modal_sheet(
            theme,
            "modal-policy-group",
            title,
            None,
            560.0,
            Some(620.0),
            body,
            vec![prism_pill_button(
                theme,
                "modal-pg-sub-done",
                s.done,
                Some(HacGlyph::Check),
                PrismButtonVariant::Primary,
                PrismButtonSize::Md,
                false,
                |st: &mut HacAppState| {
                    if let ActiveModal::PolicyGroupEditor(ref mut d) = st.modal {
                        d.sub_view = 0;
                    }
                },
            )],
            layer,
        );
        return;
    }

    // Sub-view 2: Bind Routing Rules
    if draft.sub_view == 2 {
        let active_rp = state
            .settings
            .active_routing_profile_id
            .as_deref()
            .filter(|id| !id.trim().is_empty())
            .unwrap_or("default");
        let original_ids: HashSet<_> = draft.initial_rules.iter().map(|r| r.id).collect();
        let mut rule_rows: Vec<El> = Vec::new();
        for r in &state.rules {
            let r_pid = r
                .profile_id
                .as_deref()
                .filter(|id| !id.trim().is_empty())
                .unwrap_or("default");
            let origin = draft.origin_group_id.unwrap_or_default();
            if r.origin_group_id.unwrap_or_default() != origin
                || (origin == 0 && r_pid != active_rp)
            {
                continue;
            }
            let rid = r.id;
            if !original_ids.contains(&rid) {
                continue;
            }
            let checked = draft.bound_rule_ids.contains(&rid);
            let preview = rule_match_preview(r);
            let localized = s.preset_rule_name(r.name.trim());
            let (display_title, subtitle) = if !localized.is_empty() {
                (localized.to_string(), preview)
            } else if let Some(p) = preview {
                (p, None)
            } else {
                (format!("#{rid}"), None)
            };
            let outbound_label = format_rule_outbound_label(state, s, &r.outbound);
            rule_rows.push(checkbox_picker_row(
                theme,
                format!("modal-pg-bind-rule-{rid}"),
                display_title,
                subtitle,
                checked,
                tiny_tag_pill(theme, outbound_label, checked.then_some(t.primary)),
                move |st: &mut HacAppState| {
                    if let ActiveModal::PolicyGroupEditor(ref mut d) = st.modal {
                        if let Some(pos) = d.bound_rule_ids.iter().position(|&id| id == rid) {
                            d.bound_rule_ids.remove(pos);
                        } else {
                            d.bound_rule_ids.push(rid);
                        }
                    }
                },
            ));
        }

        let body = vec![
            subview_back_header(
                theme,
                "modal-pg-rules-back",
                back_label,
                s.pg_bound_rules,
                |st: &mut HacAppState| {
                    if let ActiveModal::PolicyGroupEditor(ref mut d) = st.modal {
                        d.sub_view = 0;
                    }
                },
            ),
            if rule_rows.is_empty() {
                empty_state(
                    theme,
                    if is_en {
                        "No routing rules"
                    } else {
                        "暂无分流规则"
                    },
                    "",
                    None,
                )
            } else {
                prism_modal_form_group(theme, rule_rows)
            },
        ];

        prism_modal_sheet(
            theme,
            "modal-policy-group",
            title,
            None,
            560.0,
            Some(620.0),
            body,
            vec![prism_pill_button(
                theme,
                "modal-pg-rules-done",
                s.done,
                Some(HacGlyph::Check),
                PrismButtonVariant::Primary,
                PrismButtonSize::Md,
                false,
                |st: &mut HacAppState| {
                    if let ActiveModal::PolicyGroupEditor(ref mut d) = st.modal {
                        d.sub_view = 0;
                    }
                },
            )],
            layer,
        );
        return;
    }

    // Main Form (sub_view == 0)
    let type_idx = match draft.group_type.trim().to_ascii_lowercase().as_str() {
        "urltest" => 1,
        "fallback" => 2,
        _ => 0,
    };

    let node_source = if draft.node_source.is_empty() {
        "manual"
    } else {
        draft.node_source.as_str()
    };
    let manual_node_count = draft
        .member_refs
        .iter()
        .filter(|r| r.starts_with("node:"))
        .count();
    let active_gid = draft
        .origin_group_id
        .filter(|&id| id > 0)
        .unwrap_or_else(|| state.active_outbound_group_id());
    let active_sub_count = state
        .profiles
        .iter()
        .filter(|p| p.group_id == active_gid && !p.protocol.eq_ignore_ascii_case("CUSTOM"))
        .count();
    let all_sub_count = state
        .profiles
        .iter()
        .filter(|p| !p.protocol.eq_ignore_ascii_case("CUSTOM"))
        .count();
    let specific_sub_count = state
        .profiles
        .iter()
        .filter(|p| {
            (draft.source_group_ids.contains(&p.group_id)
                || (draft.source_group_ids.contains(&-1) && p.group_id == active_gid))
                && !p.protocol.eq_ignore_ascii_case("CUSTOM")
        })
        .count();
    let fmt_src = |base: &str, count: usize, show_zero: bool| -> String {
        if !show_zero && count == 0 {
            base.to_string()
        } else if is_en {
            format!("{base} · {count}")
        } else {
            format!("{base} · {count} 个")
        }
    };
    let source_options = vec![
        PrismSelectOption::new(
            "manual",
            fmt_src(s.pg_source_manual, manual_node_count, false),
        ),
        PrismSelectOption::new(
            "current_sub",
            fmt_src(s.pg_source_current_sub, active_sub_count, true),
        ),
        PrismSelectOption::new(
            "sub",
            fmt_src(s.pg_source_specific_sub, specific_sub_count, false),
        ),
        PrismSelectOption::new("all", fmt_src(s.pg_source_all_subs, all_sub_count, true)),
    ];
    let bound_rule_count = draft.bound_rule_ids.len();

    let pg_tag_lbl = if is_en {
        "Group Name"
    } else {
        "策略组名称"
    };
    let pg_type_lbl = if is_en { "Group Type" } else { "策略类型" };
    let mut body: Vec<El> = vec![
        labeled_text_input(
            theme,
            &TextFieldSpec::new("modal-pg-tag", pg_tag_lbl).placeholder("Proxy"),
            &state.modal_edits.pg_tag,
            |st: &mut HacAppState| &mut st.modal_edits.pg_tag,
        ),
        col()
            .w_full()
            .gap(6.0)
            .child(
                text(pg_type_lbl)
                    .font(theme.ty.caption_medium)
                    .color(t.text_muted),
            )
            .child(prism_segmented_control(
                theme,
                "modal-pg-type-seg",
                &[
                    SegmentOption::new(s.policy_group_selector),
                    SegmentOption::new(s.policy_group_urltest),
                    SegmentOption::new(s.policy_group_fallback),
                ],
                type_idx,
                true,
                |st: &mut HacAppState, idx| {
                    if let ActiveModal::PolicyGroupEditor(ref mut d) = st.modal {
                        d.group_type = match idx {
                            1 => "urltest".to_string(),
                            2 => "fallback".to_string(),
                            _ => "selector".to_string(),
                        };
                        if !d.source_touched {
                            if idx == 0 {
                                d.node_source = "manual".to_string();
                                d.include_all_nodes = false;
                                d.source_group_ids.clear();
                            } else if let Some(oid) = d.origin_group_id.filter(|&id| id > 0) {
                                d.node_source = "sub".to_string();
                                d.include_all_nodes = true;
                                d.source_group_ids = vec![oid];
                            } else {
                                d.node_source = "current_sub".to_string();
                                d.include_all_nodes = true;
                                d.source_group_ids = vec![-1];
                            }
                        }
                    }
                },
            )),
        col()
            .w_full()
            .gap(6.0)
            .child(
                text(s.pg_node_source_label)
                    .font(theme.ty.caption_medium)
                    .color(t.text_muted),
            )
            .child(prism_select(
                theme,
                "modal-pg-source-select",
                s.pg_node_source_label,
                &source_options,
                node_source,
                state.is_popover_open("modal-pg-source-select"),
                false,
                Placement::BottomStart,
                |st: &mut HacAppState| st.toggle_popover("modal-pg-source-select"),
                |st: &mut HacAppState, val: &str| {
                    if let ActiveModal::PolicyGroupEditor(ref mut d) = st.modal {
                        if val == "sub" && d.node_source != val {
                            d.source_group_ids.retain(|&id| id > 0);
                        }
                        d.node_source = val.to_string();
                        d.include_all_nodes = val != "manual";
                        d.source_touched = true;
                    }
                },
                |st: &mut HacAppState| st.close_popover(),
                layer,
            )),
    ];

    if node_source == "sub" {
        let mut chips: Vec<El> = state
            .groups
            .iter()
            .map(|g| {
                let gid = g.id;
                let active = draft.source_group_ids.contains(&gid);
                filter_chip(
                    theme,
                    format!("modal-pg-src-grp-{gid}"),
                    g.name.clone(),
                    None,
                    active,
                    move |st: &mut HacAppState| {
                        if let ActiveModal::PolicyGroupEditor(ref mut d) = st.modal {
                            if let Some(pos) = d.source_group_ids.iter().position(|&id| id == gid) {
                                d.source_group_ids.remove(pos);
                            } else {
                                d.source_group_ids.push(gid);
                            }
                            d.source_touched = true;
                        }
                    },
                )
            })
            .collect();
        chips.insert(
            0,
            filter_chip(
                theme,
                "modal-pg-src-active",
                s.pg_source_current_sub,
                None,
                draft.source_group_ids.contains(&-1),
                |st: &mut HacAppState| {
                    if let ActiveModal::PolicyGroupEditor(ref mut d) = st.modal {
                        if d.source_group_ids.contains(&-1) {
                            d.source_group_ids.retain(|&id| id != -1);
                        } else {
                            d.source_group_ids.push(-1);
                        }
                        d.source_touched = true;
                    }
                },
            ),
        );
        body.push(chip_row(chips));
    }

    // Drill-in card: Select Nodes (manual) or Pinned Nodes (dynamic, 1:1 Android) + Bound Rules
    let mut nav_rows: Vec<El> = Vec::new();
    let (nodes_row_label, count_txt) = if node_source == "manual" {
        (s.pg_select_nodes, s.nodes_count(manual_node_count))
    } else {
        let lbl = if is_en {
            "Pinned Nodes"
        } else {
            "额外固定节点"
        };
        let val = if manual_node_count > 0 {
            s.nodes_count(manual_node_count)
        } else if is_en {
            "None".to_string()
        } else {
            "无".to_string()
        };
        (lbl, val)
    };
    nav_rows.push(prism_setting_row(
        theme,
        &PrismSettingRowSpec::new("modal-pg-open-nodes", nodes_row_label)
            .glyph(HacGlyph::Proxies)
            .value_text(&count_txt)
            .show_chevron(true),
        None,
        |st: &mut HacAppState| {
            if let ActiveModal::PolicyGroupEditor(ref mut d) = st.modal {
                d.sub_view = 1;
            }
        },
    ));
    let rules_txt = format!("{bound_rule_count}");
    nav_rows.push(prism_setting_row(
        theme,
        &PrismSettingRowSpec::new("modal-pg-open-rules", s.pg_bound_rules)
            .glyph(HacGlyph::Route)
            .value_text(&rules_txt)
            .show_chevron(true),
        None,
        |st: &mut HacAppState| {
            if let ActiveModal::PolicyGroupEditor(ref mut d) = st.modal {
                d.sub_view = 2;
            }
        },
    ));
    body.push(prism_modal_form_group(theme, nav_rows));

    // Include Outbounds toggle chips (direct, block, other Policy Groups)
    let mut outbound_chips: Vec<El> = vec![
        filter_chip(
            theme,
            "modal-pg-ref-direct",
            s.pg_member_direct,
            None,
            draft.member_refs.iter().any(|r| r == "direct"),
            |st: &mut HacAppState| {
                if let ActiveModal::PolicyGroupEditor(ref mut d) = st.modal {
                    if let Some(pos) = d.member_refs.iter().position(|r| r == "direct") {
                        d.member_refs.remove(pos);
                    } else {
                        d.member_refs.push("direct".to_string());
                    }
                    d.source_touched = true;
                }
            },
        ),
        filter_chip(
            theme,
            "modal-pg-ref-block",
            s.pg_member_block,
            None,
            draft.member_refs.iter().any(|r| r == "block"),
            |st: &mut HacAppState| {
                if let ActiveModal::PolicyGroupEditor(ref mut d) = st.modal {
                    if let Some(pos) = d.member_refs.iter().position(|r| r == "block") {
                        d.member_refs.remove(pos);
                    } else {
                        d.member_refs.push("block".to_string());
                    }
                    d.source_touched = true;
                }
            },
        ),
    ];
    for pg in &state.policy_groups {
        if pg.id == draft.id
            || pg.tag == draft.tag
            || pg.origin_group_id.unwrap_or_default() != draft.origin_group_id.unwrap_or_default()
        {
            continue;
        }
        let target = pg.tag.clone();
        let gref = format!("pg:{target}");
        let active = draft
            .member_refs
            .iter()
            .any(|r| PolicyGroupDraft::references_policy(r, &target));
        outbound_chips.push(filter_chip(
            theme,
            format!("modal-pg-ref-grp-{}", pg.id),
            format!("{} {}", s.pg_member_group, pg.tag),
            None,
            active,
            move |st: &mut HacAppState| {
                if let ActiveModal::PolicyGroupEditor(ref mut d) = st.modal {
                    if active {
                        d.member_refs
                            .retain(|r| !PolicyGroupDraft::references_policy(r, &target));
                    } else {
                        d.member_refs.push(gref.clone());
                    }
                    d.source_touched = true;
                }
            },
        ));
    }
    body.push(
        col()
            .w_full()
            .gap(6.0)
            .child(
                text(s.pg_include_outbounds)
                    .font(theme.ty.caption_medium)
                    .color(t.text_muted),
            )
            .child(chip_row(outbound_chips)),
    );
    if node_source == "manual" && draft.member_refs.is_empty() {
        body.push(
            text(if is_en {
                "Select at least one node or extra outbound (e.g. Direct, Reject, or another group)."
            } else {
                "请至少选择一个节点或附加出站（如直连、拦截或其他策略组）。"
            })
            .key("modal-pg-manual-empty-hint")
            .font(theme.ty.caption)
            .color(t.text_muted),
        );
    } else if node_source == "sub" && !draft.source_group_ids.iter().any(|&id| id > 0 || id == -1) {
        body.push(
            text(if is_en {
                "Select at least one subscription."
            } else {
                "请至少选择一个订阅。"
            })
            .key("modal-pg-sub-empty-hint")
            .font(theme.ty.caption)
            .color(t.text_muted),
        );
    }

    // Collapsible Advanced section
    let adv_toggle = row()
        .key("modal-pg-adv-toggle")
        .role("button")
        .label(s.pg_advanced_section)
        .focusable(true)
        .cursor(Cursor::Pointer)
        .w_full()
        .px(14.0)
        .py(10.0)
        .center_y()
        .justify_between()
        .radius(14.0)
        .continuous_corners()
        .fill(t.block)
        .hover_fill(t.hover)
        .on_press(|st: &mut HacAppState| {
            if let ActiveModal::PolicyGroupEditor(ref mut d) = st.modal {
                d.advanced_open = !d.advanced_open;
            }
        })
        .child(
            text(s.pg_advanced_section)
                .font(theme.ty.caption_medium)
                .color(t.text),
        )
        .child(hac_icon(
            if draft.advanced_open {
                HacGlyph::ChevronDown
            } else {
                HacGlyph::ChevronRight
            },
            14.0,
            t.text_muted,
            false,
        ));
    body.push(adv_toggle);

    if draft.advanced_open {
        let mut adv_items: Vec<El> = vec![
            prism_switch_row(
                theme,
                "modal-pg-filter-info",
                None,
                s.pg_filter_info_nodes,
                None,
                draft.filter_info_nodes,
                false,
                |st: &mut HacAppState| {
                    if let ActiveModal::PolicyGroupEditor(ref mut d) = st.modal {
                        d.filter_info_nodes = !d.filter_info_nodes;
                        let cur = st.modal_edits.pg_exclude_regex.text.trim().to_string();
                        let updated = if d.filter_info_nodes {
                            if cur.is_empty() {
                                INFO_NODE_FILTER_REGEX.to_string()
                            } else if !cur.contains("剩余流量") {
                                format!("{cur}|{INFO_NODE_FILTER_REGEX}")
                            } else {
                                cur
                            }
                        } else {
                            cur.replace(&format!("|{INFO_NODE_FILTER_REGEX}"), "")
                                .replace(&format!("{INFO_NODE_FILTER_REGEX}|"), "")
                                .replace(INFO_NODE_FILTER_REGEX, "")
                        };
                        st.modal_edits.pg_exclude_regex.replace_text(updated);
                    }
                },
            ),
            labeled_text_input(
                theme,
                &TextFieldSpec::new(
                    "modal-pg-include-regex",
                    if is_en {
                        "Include Regex"
                    } else {
                        "节点筛选正则"
                    },
                )
                .placeholder("HK|JP|SG")
                .surface_card(true)
                .mono(),
                &state.modal_edits.pg_include_regex,
                |st: &mut HacAppState| &mut st.modal_edits.pg_include_regex,
            ),
            labeled_text_input(
                theme,
                &TextFieldSpec::new(
                    "modal-pg-exclude-regex",
                    if is_en {
                        "Exclude Regex"
                    } else {
                        "节点排除正则"
                    },
                )
                .placeholder(INFO_NODE_FILTER_REGEX)
                .surface_card(true)
                .mono(),
                &state.modal_edits.pg_exclude_regex,
                |st: &mut HacAppState| &mut st.modal_edits.pg_exclude_regex,
            ),
        ];

        if type_idx != 0 {
            adv_items.push(labeled_text_input(
                theme,
                &TextFieldSpec::new("modal-pg-url", s.settings_url_test_url)
                    .placeholder("https://www.gstatic.com/generate_204")
                    .surface_card(true)
                    .mono(),
                &state.modal_edits.pg_url,
                |st: &mut HacAppState| &mut st.modal_edits.pg_url,
            ));
            adv_items.push(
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
                                &TextFieldSpec::new(
                                    "modal-pg-interval",
                                    if is_en {
                                        "Interval (s)"
                                    } else {
                                        "测速间隔 (秒)"
                                    },
                                )
                                .placeholder("600")
                                .surface_card(true)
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
                                &TextFieldSpec::new(
                                    "modal-pg-tolerance",
                                    if is_en {
                                        "Tolerance (ms)"
                                    } else {
                                        "容差 (ms)"
                                    },
                                )
                                .placeholder("50")
                                .surface_card(true)
                                .mono(),
                                &state.modal_edits.pg_tolerance,
                                |st: &mut HacAppState| &mut st.modal_edits.pg_tolerance,
                            )),
                    )
                    .child(
                        col()
                            .grow(1.0)
                            .shrink()
                            .min_w(0.0)
                            .child(labeled_text_input(
                                theme,
                                &TextFieldSpec::new("modal-pg-idle", s.pg_idle_timeout_label)
                                    .placeholder("1800")
                                    .surface_card(true)
                                    .mono(),
                                &state.modal_edits.pg_idle_timeout,
                                |st: &mut HacAppState| &mut st.modal_edits.pg_idle_timeout,
                            )),
                    ),
            );
            adv_items.push(prism_switch_row(
                theme,
                "modal-pg-interrupt",
                None,
                s.pg_interrupt_conns_label,
                None,
                draft.interrupt_exist_connections,
                false,
                |st: &mut HacAppState| {
                    if let ActiveModal::PolicyGroupEditor(ref mut d) = st.modal {
                        d.interrupt_exist_connections = !d.interrupt_exist_connections;
                    }
                },
            ));
        }

        body.push(
            col()
                .w_full()
                .padding(14.0)
                .gap(12.0)
                .radius(18.0)
                .continuous_corners()
                .fill(t.block)
                .children(adv_items),
        );
    }

    let footer = vec![
        prism_pill_button(
            theme,
            "modal-pg-cancel",
            s.cancel,
            None,
            PrismButtonVariant::Ghost,
            PrismButtonSize::Md,
            false,
            |st: &mut HacAppState| st.close_modal(),
        ),
        prism_pill_button(
            theme,
            "modal-pg-save",
            s.save,
            Some(HacGlyph::Check),
            PrismButtonVariant::Primary,
            PrismButtonSize::Md,
            !draft.can_save(),
            |st: &mut HacAppState| {
                let ActiveModal::PolicyGroupEditor(d) = st.modal.clone() else {
                    return;
                };
                let tag = st.modal_edits.pg_tag.text.trim().to_string();
                if tag.is_empty() {
                    st.push_toast(
                        ToastTone::Warning,
                        if st.strings().locale == ResolvedLocale::En {
                            "Group name is required"
                        } else {
                            "请输入策略组名称"
                        },
                    );
                    return;
                }
                if !d.can_save() {
                    st.push_toast(
                        ToastTone::Warning,
                        if st.strings().locale == ResolvedLocale::En {
                            "Select at least one node or extra outbound"
                        } else {
                            "请至少选择一个节点或附加出站"
                        },
                    );
                    return;
                }

                let Some((include_all, source_gids)) = d.sources() else {
                    return;
                };
                let mut pg = if d.id > 0 {
                    let Some(existing) = st.policy_groups.iter().find(|g| {
                        g.id == d.id
                            && g.origin_group_id.unwrap_or_default()
                                == d.origin_group_id.unwrap_or_default()
                    }) else {
                        st.push_toast(ToastTone::Warning, st.strings().file_missing);
                        return;
                    };
                    existing.clone()
                } else {
                    PolicyGroup {
                        origin_group_id: d.origin_group_id,
                        order_index: st.policy_groups.len() as i64,
                        ..Default::default()
                    }
                };

                pg.tag = tag.clone();
                pg.group_type = if d.group_type.trim().is_empty() {
                    "selector".to_string()
                } else {
                    d.group_type.clone()
                };
                pg.include_all_nodes = include_all;
                pg.source_group_ids = source_gids;
                pg.member_refs = d.member_refs.clone();
                pg.include_regex = st.modal_edits.pg_include_regex.text.trim().to_string();
                pg.exclude_regex = st.modal_edits.pg_exclude_regex.text.trim().to_string();
                pg.url = st.modal_edits.pg_url.text.trim().to_string();
                pg.interval_sec = st
                    .modal_edits
                    .pg_interval
                    .text
                    .trim()
                    .parse::<i64>()
                    .unwrap_or(600)
                    .clamp(30, 86_400);
                pg.tolerance_ms = st
                    .modal_edits
                    .pg_tolerance
                    .text
                    .trim()
                    .parse::<i64>()
                    .unwrap_or(50)
                    .clamp(0, 5_000);
                pg.idle_timeout_sec = st
                    .modal_edits
                    .pg_idle_timeout
                    .text
                    .trim()
                    .parse::<i64>()
                    .unwrap_or(1800)
                    .clamp(60, 86_400);
                pg.interrupt_exist_connections = d.interrupt_exist_connections;

                st.dispatch(AppCommand::SavePolicyGroup {
                    group: Box::new(pg),
                    rule_edits: d.rule_edits(),
                });
                st.close_modal();
            },
        ),
    ];

    prism_modal_sheet(
        theme,
        "modal-policy-group",
        title,
        None,
        560.0,
        Some(640.0),
        body,
        footer,
        layer,
    );
}

// ---------------------------------------------------------------------------
// 3. RoutingRuleEditor (Lossless Clone-Before-Mutate + Network + RuleSets + App Picker)
// ---------------------------------------------------------------------------

fn toggle_csv_token(raw: &str, token: &str) -> String {
    let mut parts: Vec<String> = raw
        .split([',', '\n'])
        .map(str::trim)
        .filter(|p| !p.is_empty())
        .map(ToOwned::to_owned)
        .collect();
    if let Some(pos) = parts.iter().position(|p| p.eq_ignore_ascii_case(token)) {
        parts.remove(pos);
    } else {
        parts.push(token.to_string());
    }
    parts.join(", ")
}

fn csv_contains_token(raw: &str, token: &str) -> bool {
    raw.split([',', '\n'])
        .map(str::trim)
        .any(|p| p.eq_ignore_ascii_case(token))
}

pub(super) fn view_routing_rule_modal(
    state: &HacAppState,
    draft: &RoutingRuleDraft,
    theme: &HacTheme,
    s: &'static UiStrings,
    layer: &mut Vec<El>,
) {
    let t = &theme.tokens;
    let is_en = s.locale == ResolvedLocale::En;
    let is_edit = draft.id > 0;
    let title = if is_edit { s.edit_rule } else { s.add_rule };
    let back_label = if is_en { "Back" } else { "返回" };

    // App Picker sub-view
    if draft.app_picker_open {
        let query = state
            .modal_edits
            .rule_app_search
            .text
            .trim()
            .to_ascii_lowercase();
        let tab = draft.app_picker_tab.min(1);
        let mut picker_rows: Vec<El> = Vec::new();
        let mut shown = 0usize;

        if tab == 0 {
            for app in &state.installed_apps {
                if !query.is_empty()
                    && !app.name.to_ascii_lowercase().contains(&query)
                    && !app.exec_path.to_ascii_lowercase().contains(&query)
                {
                    continue;
                }
                shown += 1;
                let proc_token = app
                    .exec_path
                    .rsplit(['\\', '/'])
                    .next()
                    .filter(|n| !n.is_empty())
                    .unwrap_or(&app.name)
                    .to_string();
                let checked =
                    csv_contains_token(&state.modal_edits.rule_proc_names.text, &proc_token);
                let token_for_click = proc_token.clone();
                picker_rows.push(checkbox_picker_row(
                    theme,
                    format!("modal-rule-pick-app-{shown}"),
                    app.name.clone(),
                    None,
                    checked,
                    text(proc_token)
                        .font(theme.ty.mono_sm)
                        .color(t.text_muted)
                        .truncate(),
                    move |st: &mut HacAppState| {
                        let updated = toggle_csv_token(
                            &st.modal_edits.rule_proc_names.text,
                            &token_for_click,
                        );
                        st.modal_edits.rule_proc_names.replace_text(updated);
                    },
                ));
                if shown >= 60 {
                    break;
                }
            }
        } else {
            for proc_item in &state.running_processes {
                if !query.is_empty()
                    && !proc_item.name.to_ascii_lowercase().contains(&query)
                    && !proc_item.exec_path.to_ascii_lowercase().contains(&query)
                {
                    continue;
                }
                shown += 1;
                let token = proc_item.name.clone();
                let checked = csv_contains_token(&state.modal_edits.rule_proc_names.text, &token);
                let token_for_click = token.clone();
                picker_rows.push(checkbox_picker_row(
                    theme,
                    format!("modal-rule-pick-proc-{shown}"),
                    proc_item.name.clone(),
                    (!proc_item.exec_path.trim().is_empty()).then(|| proc_item.exec_path.clone()),
                    checked,
                    text(format!("PID {}", proc_item.pid))
                        .font(theme.ty.mono_sm)
                        .color(t.text_muted),
                    move |st: &mut HacAppState| {
                        let updated = toggle_csv_token(
                            &st.modal_edits.rule_proc_names.text,
                            &token_for_click,
                        );
                        st.modal_edits.rule_proc_names.replace_text(updated);
                    },
                ));
                if shown >= 60 {
                    break;
                }
            }
        }

        let body = vec![
            subview_back_header(
                theme,
                "modal-rule-picker-back",
                back_label,
                s.routing_pick_apps,
                |st: &mut HacAppState| {
                    if let ActiveModal::RoutingRuleEditor(ref mut d) = st.modal {
                        d.app_picker_open = false;
                    }
                },
            ),
            prism_segmented_control(
                theme,
                "modal-rule-picker-tab",
                &[
                    SegmentOption::new(s.tab_installed_apps),
                    SegmentOption::new(s.tab_running_procs),
                ],
                tab,
                true,
                |st: &mut HacAppState, idx| {
                    if let ActiveModal::RoutingRuleEditor(ref mut d) = st.modal {
                        d.app_picker_tab = idx;
                    }
                    if idx == 1 {
                        st.dispatch(AppCommand::RefreshRunningProcesses);
                    } else if st.installed_apps.is_empty() {
                        st.dispatch(AppCommand::RefreshInstalledApps { force: false });
                    }
                },
            ),
            search_pill(
                theme,
                "modal-rule-app-search",
                s.search_placeholder,
                true,
                &state.modal_edits.rule_app_search,
                |st: &mut HacAppState| &mut st.modal_edits.rule_app_search,
            ),
            if picker_rows.is_empty() {
                empty_state(
                    theme,
                    if is_en {
                        "No apps found"
                    } else {
                        "暂无匹配应用"
                    },
                    "",
                    None,
                )
            } else {
                prism_modal_form_group(theme, picker_rows)
            },
        ];

        prism_modal_sheet(
            theme,
            "modal-routing-rule",
            title,
            None,
            560.0,
            Some(620.0),
            body,
            vec![prism_pill_button(
                theme,
                "modal-rule-picker-done",
                s.done,
                Some(HacGlyph::Check),
                PrismButtonVariant::Primary,
                PrismButtonSize::Md,
                false,
                |st: &mut HacAppState| {
                    if let ActiveModal::RoutingRuleEditor(ref mut d) = st.modal {
                        d.app_picker_open = false;
                    }
                },
            )],
            layer,
        );
        return;
    }

    // Main Form
    let active_outbound = if draft.outbound.trim().is_empty() {
        "PROXY"
    } else {
        draft.outbound.as_str()
    };
    let mut outbound_opts: Vec<(String, String)> = vec![
        ("PROXY".to_string(), s.outbound_proxy.to_string()),
        ("DIRECT".to_string(), s.outbound_direct.to_string()),
        ("BLOCK".to_string(), s.outbound_block.to_string()),
    ];
    if state
        .settings
        .tailscale
        .as_ref()
        .is_some_and(|ts| ts.enabled)
    {
        outbound_opts.push(("TAILSCALE".to_string(), "Tailscale".to_string()));
    }
    append_policy_options(&mut outbound_opts, state);
    for p in &state.profiles {
        if p.protocol.eq_ignore_ascii_case("CHAIN") {
            outbound_opts.push((format!("chain:{}", p.id), format!("[CHAIN] {}", p.name)));
        }
    }

    let outbound_chips = chip_row(
        outbound_opts
            .into_iter()
            .enumerate()
            .map(|(idx, (val, label))| {
                let selected = matches_route_option(active_outbound, &val);
                filter_chip(
                    theme,
                    format!("modal-rule-out-{idx}"),
                    label,
                    None,
                    selected,
                    move |st: &mut HacAppState| {
                        if let ActiveModal::RoutingRuleEditor(ref mut d) = st.modal {
                            d.outbound = val.clone();
                        }
                    },
                )
            })
            .collect(),
    );

    let net_idx = match draft.network.trim().to_ascii_lowercase().as_str() {
        "tcp" => 1,
        "udp" => 2,
        _ => 0,
    };

    let mut body: Vec<El> = vec![
        labeled_text_input(
            theme,
            &TextFieldSpec::new("modal-rule-name", s.rule_name_label).placeholder("Proxy GitHub"),
            &state.modal_edits.rule_name,
            |st: &mut HacAppState| &mut st.modal_edits.rule_name,
        ),
        prism_modal_form_group(
            theme,
            vec![prism_switch_row(
                theme,
                "modal-rule-enabled",
                None,
                if is_en { "Enabled" } else { "启用规则" },
                None,
                draft.enabled,
                false,
                |st: &mut HacAppState| {
                    if let ActiveModal::RoutingRuleEditor(ref mut d) = st.modal {
                        d.enabled = !d.enabled;
                    }
                },
            )],
        ),
        col()
            .w_full()
            .gap(6.0)
            .child(
                text(s.rule_outbound_label)
                    .font(theme.ty.caption_medium)
                    .color(t.text_muted),
            )
            .child(outbound_chips),
        col()
            .w_full()
            .gap(6.0)
            .child(
                text(if is_en { "Network" } else { "网络协议" })
                    .font(theme.ty.caption_medium)
                    .color(t.text_muted),
            )
            .child(prism_segmented_control(
                theme,
                "modal-rule-network-seg",
                &[
                    SegmentOption::new(s.routing_network_any),
                    SegmentOption::new("TCP"),
                    SegmentOption::new("UDP"),
                ],
                net_idx,
                true,
                |st: &mut HacAppState, idx| {
                    if let ActiveModal::RoutingRuleEditor(ref mut d) = st.modal {
                        d.network = match idx {
                            1 => "tcp".to_string(),
                            2 => "udp".to_string(),
                            _ => String::new(),
                        };
                    }
                },
            )),
        labeled_text_input(
            theme,
            &TextFieldSpec::new("modal-rule-domains", s.rule_domains_label)
                .placeholder("example.com, api.example.com")
                .mono(),
            &state.modal_edits.rule_domains,
            |st: &mut HacAppState| &mut st.modal_edits.rule_domains,
        ),
        labeled_text_input(
            theme,
            &TextFieldSpec::new("modal-rule-suffixes", s.rule_suffixes_label)
                .placeholder(".github.com, .openai.com")
                .mono(),
            &state.modal_edits.rule_suffixes,
            |st: &mut HacAppState| &mut st.modal_edits.rule_suffixes,
        ),
        labeled_text_input(
            theme,
            &TextFieldSpec::new("modal-rule-keywords", s.rule_keywords_label)
                .placeholder("google, youtube")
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
                            .placeholder("443, 8080")
                            .mono(),
                        &state.modal_edits.rule_ports,
                        |st: &mut HacAppState| &mut st.modal_edits.rule_ports,
                    )),
            ),
        labeled_text_input(
            theme,
            &TextFieldSpec::new("modal-rule-sets", s.rule_sets_label)
                .placeholder("geosite-cn, geoip-cn")
                .mono(),
            &state.modal_edits.rule_sets,
            |st: &mut HacAppState| &mut st.modal_edits.rule_sets,
        ),
    ];

    // Clickable installed RuleSet tags beneath ruleSets input
    if !state.rule_sets.entries.is_empty() {
        let rs_chips: Vec<El> = state
            .rule_sets
            .entries
            .iter()
            .enumerate()
            .map(|(idx, entry)| {
                let tag = entry.tag.clone();
                let active = csv_contains_token(&state.modal_edits.rule_sets.text, &tag);
                filter_chip(
                    theme,
                    format!("modal-rule-rs-chip-{idx}"),
                    tag.clone(),
                    None,
                    active,
                    move |st: &mut HacAppState| {
                        let updated = toggle_csv_token(&st.modal_edits.rule_sets.text, &tag);
                        st.modal_edits.rule_sets.replace_text(updated);
                    },
                )
            })
            .collect();
        body.push(chip_row(rs_chips));
    }

    // Process matching section + App Picker button
    body.push(
        row()
            .w_full()
            .center_y()
            .justify_between()
            .child(
                text(s.rule_process_name_label)
                    .font(theme.ty.caption_medium)
                    .color(t.text_muted),
            )
            .child(prism_pill_button(
                theme,
                "modal-rule-open-app-picker",
                s.routing_pick_apps,
                Some(HacGlyph::Apps),
                PrismButtonVariant::Secondary,
                PrismButtonSize::Sm,
                false,
                |st: &mut HacAppState| {
                    if let ActiveModal::RoutingRuleEditor(ref mut d) = st.modal {
                        d.app_picker_open = true;
                    }
                    if st.installed_apps.is_empty() {
                        st.dispatch(AppCommand::RefreshInstalledApps { force: false });
                    }
                    st.dispatch(AppCommand::RefreshRunningProcesses);
                },
            )),
    );
    body.push(labeled_text_input(
        theme,
        &TextFieldSpec::new("modal-rule-proc-names", s.rule_process_name_label)
            .placeholder("git.exe, code.exe")
            .mono(),
        &state.modal_edits.rule_proc_names,
        |st: &mut HacAppState| &mut st.modal_edits.rule_proc_names,
    ));
    body.push(labeled_text_input(
        theme,
        &TextFieldSpec::new(
            "modal-rule-proc-paths",
            if is_en {
                "Process Paths"
            } else {
                "进程路径"
            },
        )
        .placeholder("C:\\Program Files\\Git\\bin\\git.exe")
        .mono(),
        &state.modal_edits.rule_proc_paths,
        |st: &mut HacAppState| &mut st.modal_edits.rule_proc_paths,
    ));
    body.push(labeled_text_input(
        theme,
        &TextFieldSpec::new("modal-rule-proc-regexes", s.rule_process_regex_label)
            .placeholder(".*\\\\cursor\\\\.*\\.exe$")
            .mono(),
        &state.modal_edits.rule_proc_regexes,
        |st: &mut HacAppState| &mut st.modal_edits.rule_proc_regexes,
    ));

    let footer = vec![
        prism_pill_button(
            theme,
            "modal-rule-cancel",
            s.cancel,
            None,
            PrismButtonVariant::Ghost,
            PrismButtonSize::Md,
            false,
            |st: &mut HacAppState| st.close_modal(),
        ),
        prism_pill_button(
            theme,
            "modal-rule-save",
            s.save,
            Some(HacGlyph::Check),
            PrismButtonVariant::Primary,
            PrismButtonSize::Md,
            false,
            |st: &mut HacAppState| {
                let ActiveModal::RoutingRuleEditor(d) = st.modal.clone() else {
                    return;
                };
                let name = st.modal_edits.rule_name.text.trim().to_string();
                let final_name = if name.is_empty() {
                    "Rule".to_string()
                } else {
                    name
                };

                // P0 Bug #2 fix: clone existing RoutingRule by id before mutating
                // so `order_index`, `origin_group_id`, `packages` are never wiped!
                let mut rule = if d.id > 0 {
                    st.rules
                        .iter()
                        .find(|r| r.id == d.id)
                        .cloned()
                        .unwrap_or_else(|| RoutingRule {
                            id: d.id,
                            ..Default::default()
                        })
                } else {
                    let pid = if !d.profile_id.trim().is_empty() {
                        Some(d.profile_id.clone())
                    } else {
                        st.settings.active_routing_profile_id.clone()
                    };
                    RoutingRule {
                        order_index: st.rules.len() as i64,
                        profile_id: pid,
                        ..Default::default()
                    }
                };

                rule.name = final_name;
                rule.enabled = d.enabled;
                rule.outbound = if d.outbound.trim().is_empty() {
                    "PROXY".to_string()
                } else {
                    d.outbound
                };
                rule.network = d.network;
                rule.domains = st.modal_edits.rule_domains.text.trim().to_string();
                rule.domain_suffixes = st.modal_edits.rule_suffixes.text.trim().to_string();
                rule.domain_keywords = st.modal_edits.rule_keywords.text.trim().to_string();
                rule.ip_cidrs = st.modal_edits.rule_cidrs.text.trim().to_string();
                rule.rule_sets = st.modal_edits.rule_sets.text.trim().to_string();
                rule.ports = st.modal_edits.rule_ports.text.trim().to_string();
                rule.process_names = st.modal_edits.rule_proc_names.text.trim().to_string();
                rule.process_paths = st.modal_edits.rule_proc_paths.text.trim().to_string();
                rule.process_path_regexes =
                    st.modal_edits.rule_proc_regexes.text.trim().to_string();

                st.dispatch(AppCommand::SaveRoutingRule(Box::new(rule)));
                st.close_modal();
            },
        ),
    ];

    prism_modal_sheet(
        theme,
        "modal-routing-rule",
        title,
        None,
        580.0,
        Some(650.0),
        body,
        footer,
        layer,
    );
}

// ---------------------------------------------------------------------------
// 4. RoutingProfilesManager (Level-2 Profile List + Level-3 Create/Edit Form)
// ---------------------------------------------------------------------------

fn display_routing_profile_name(profile: &RoutingProfile, s: &UiStrings) -> String {
    let trimmed = profile.name.trim();
    if trimmed.is_empty()
        || (profile.id.trim().eq_ignore_ascii_case("default")
            && trimmed.eq_ignore_ascii_case("default"))
    {
        s.routing_profile_default.to_string()
    } else {
        trimmed.to_string()
    }
}

pub(super) fn view_routing_profiles_manager_modal(
    state: &HacAppState,
    draft: &RoutingProfilesManagerDraft,
    theme: &HacTheme,
    s: &'static UiStrings,
    layer: &mut Vec<El>,
) {
    let t = &theme.tokens;
    let is_en = s.locale == ResolvedLocale::En;
    let back_label = if is_en { "Back" } else { "返回" };

    if let Some(ref edit) = draft.editing {
        let form_title = if edit.is_new {
            s.routing_new_profile
        } else {
            s.routing_edit_profile
        };
        let def_idx = usize::from(edit.default_outbound.eq_ignore_ascii_case("DIRECT"));

        let mut body: Vec<El> = vec![
            subview_back_header(
                theme,
                "modal-rp-edit-back",
                back_label,
                form_title,
                |st: &mut HacAppState| {
                    if let ActiveModal::RoutingProfilesManager(ref mut m) = st.modal {
                        m.editing = None;
                    }
                },
            ),
            labeled_text_input(
                theme,
                &TextFieldSpec::new("modal-rp-edit-name", s.group_name_label)
                    .placeholder(if is_en { "Work Rules" } else { "办公分流" }),
                &state.modal_edits.rp_edit_name,
                |st: &mut HacAppState| &mut st.modal_edits.rp_edit_name,
            ),
            col()
                .w_full()
                .gap(6.0)
                .child(
                    text(s.routing_default_outbound)
                        .font(theme.ty.caption_medium)
                        .color(t.text_muted),
                )
                .child(prism_segmented_control(
                    theme,
                    "modal-rp-def-out-seg",
                    &[
                        SegmentOption::new(s.outbound_proxy),
                        SegmentOption::new(s.outbound_direct),
                    ],
                    def_idx,
                    true,
                    |st: &mut HacAppState, idx| {
                        if let ActiveModal::RoutingProfilesManager(ref mut m) = st.modal
                            && let Some(ref mut e) = m.editing
                        {
                            e.default_outbound = if idx == 1 {
                                "DIRECT".to_string()
                            } else {
                                "PROXY".to_string()
                            };
                        }
                    },
                )),
        ];

        if edit.is_new {
            body.push(prism_modal_form_group(
                theme,
                vec![prism_switch_row(
                    theme,
                    "modal-rp-seed-defaults",
                    None,
                    s.routing_seed_defaults,
                    None,
                    edit.seed_default_rules,
                    false,
                    |st: &mut HacAppState| {
                        if let ActiveModal::RoutingProfilesManager(ref mut m) = st.modal
                            && let Some(ref mut e) = m.editing
                        {
                            e.seed_default_rules = !e.seed_default_rules;
                        }
                    },
                )],
            ));
        }

        let footer = vec![
            prism_pill_button(
                theme,
                "modal-rp-edit-cancel",
                s.cancel,
                None,
                PrismButtonVariant::Ghost,
                PrismButtonSize::Md,
                false,
                |st: &mut HacAppState| {
                    if let ActiveModal::RoutingProfilesManager(ref mut m) = st.modal {
                        m.editing = None;
                    }
                },
            ),
            prism_pill_button(
                theme,
                "modal-rp-edit-save",
                s.save,
                Some(HacGlyph::Check),
                PrismButtonVariant::Primary,
                PrismButtonSize::Md,
                false,
                |st: &mut HacAppState| {
                    let ActiveModal::RoutingProfilesManager(ref m) = st.modal else {
                        return;
                    };
                    let Some(edit) = m.editing.clone() else {
                        return;
                    };
                    let name = st.modal_edits.rp_edit_name.text.trim().to_string();
                    if name.is_empty() {
                        st.push_toast(ToastTone::Warning, st.strings().group_name_label);
                        return;
                    }
                    let mut profile = if !edit.is_new {
                        st.routing_profiles
                            .iter()
                            .find(|p| p.id == edit.id)
                            .cloned()
                            .unwrap_or_else(|| RoutingProfile {
                                id: edit.id.clone(),
                                ..Default::default()
                            })
                    } else {
                        RoutingProfile {
                            order_index: st.routing_profiles.len() as i64,
                            ..Default::default()
                        }
                    };
                    profile.name = name;
                    profile.default_outbound = if edit.default_outbound.is_empty() {
                        "PROXY".to_string()
                    } else {
                        edit.default_outbound
                    };
                    st.dispatch(AppCommand::SaveRoutingProfile {
                        profile,
                        seed_default_rules: edit.is_new && edit.seed_default_rules,
                    });
                    if let ActiveModal::RoutingProfilesManager(ref mut m) = st.modal {
                        m.editing = None;
                    }
                },
            ),
        ];

        prism_modal_sheet(
            theme,
            "modal-routing-profiles",
            s.routing_manage_profiles,
            None,
            480.0,
            Some(540.0),
            body,
            footer,
            layer,
        );
        return;
    }

    // Level-2 list of routing profiles
    let active_rp = state
        .settings
        .active_routing_profile_id
        .as_deref()
        .map(str::trim)
        .filter(|id| !id.is_empty())
        .unwrap_or("default");

    let mut sorted_profiles: Vec<&RoutingProfile> = state.routing_profiles.iter().collect();
    sorted_profiles.sort_by_key(|p| (p.order_index, p.id.as_str()));

    let mut rows: Vec<El> = Vec::new();
    for (idx, rp) in sorted_profiles.into_iter().enumerate() {
        let rp_id_trimmed = rp.id.trim();
        let rp_is_default = rp_id_trimmed.eq_ignore_ascii_case("default");
        let is_active = rp_id_trimmed == active_rp
            || (rp_is_default && active_rp.eq_ignore_ascii_case("default"));
        let is_protected = rp_is_default || rp.origin_group_id.is_some();
        let rule_count = state
            .rules
            .iter()
            .filter(|r| match r.profile_id.as_deref().map(str::trim) {
                None | Some("") => rp_is_default,
                Some(pid) => {
                    if pid.eq_ignore_ascii_case("default") {
                        rp_is_default
                    } else {
                        pid == rp_id_trimmed
                    }
                }
            })
            .count();
        let outbound_label = if rp.default_outbound.eq_ignore_ascii_case("direct") {
            s.outbound_direct
        } else {
            s.outbound_proxy
        };
        let sub_str = format!(
            "{}  {} {}",
            outbound_label,
            rule_count,
            if is_en { "rules" } else { "条规则" }
        );

        let display_name = display_routing_profile_name(rp, s);
        let rp_for_edit = rp.clone();
        let edit_initial_name = display_name.clone();
        let rp_id_dup = rp.id.clone();
        let rp_name_dup = format!("{display_name} (Copy)");
        let rp_id_del = rp.id.clone();

        let mut title_row = row().center_y().gap(6.0).child(
            text(display_name)
                .font(theme.ty.row_title_medium)
                .color(t.text)
                .truncate(),
        );
        if is_active {
            title_row = title_row.child(tiny_tag_pill(
                theme,
                if is_en { "Active" } else { "当前" },
                Some(t.primary),
            ));
        }

        let actions = row()
            .center_y()
            .gap(4.0)
            .child(prism_top_icon_button(
                theme,
                format!("modal-rp-edit-{idx}"),
                HacGlyph::Edit,
                s.edit,
                false,
                false,
                move |st: &mut HacAppState| {
                    let edit_draft = RoutingProfileEditDraft {
                        id: rp_for_edit.id.clone(),
                        name: edit_initial_name.clone(),
                        default_outbound: rp_for_edit.default_outbound.clone(),
                        is_new: false,
                        seed_default_rules: false,
                    };
                    st.modal_edits
                        .rp_edit_name
                        .replace_text(edit_draft.name.clone());
                    if let ActiveModal::RoutingProfilesManager(ref mut m) = st.modal {
                        m.editing = Some(edit_draft);
                    }
                },
            ))
            .child(prism_top_icon_button(
                theme,
                format!("modal-rp-dup-{idx}"),
                HacGlyph::Copy,
                s.routing_duplicate_profile,
                false,
                false,
                move |st: &mut HacAppState| {
                    st.dispatch(AppCommand::DuplicateRoutingProfile {
                        source_id: rp_id_dup.clone(),
                        name: rp_name_dup.clone(),
                    });
                },
            ))
            .child(prism_top_icon_button(
                theme,
                format!("modal-rp-del-{idx}"),
                HacGlyph::Delete,
                s.delete,
                false,
                is_protected,
                move |st: &mut HacAppState| {
                    st.dispatch(AppCommand::DeleteRoutingProfile(rp_id_del.clone()));
                },
            ));

        rows.push(
            row()
                .w_full()
                .px(16.0)
                .py(12.0)
                .center_y()
                .justify_between()
                .gap(10.0)
                .child(
                    col()
                        .grow(1.0)
                        .shrink()
                        .min_w(0.0)
                        .gap(2.0)
                        .child(title_row)
                        .child(
                            text(sub_str)
                                .font(theme.ty.caption)
                                .color(t.text_muted)
                                .truncate(),
                        ),
                )
                .child(actions),
        );
    }

    let body = vec![if rows.is_empty() {
        empty_state(
            theme,
            if is_en {
                "No routing profiles"
            } else {
                "暂无分流方案"
            },
            "",
            None,
        )
    } else {
        prism_modal_form_group(theme, rows)
    }];

    let footer = vec![
        prism_pill_button(
            theme,
            "modal-rp-new",
            s.routing_new_profile,
            Some(HacGlyph::Add),
            PrismButtonVariant::Secondary,
            PrismButtonSize::Md,
            false,
            |st: &mut HacAppState| {
                st.modal_edits.rp_edit_name.clear();
                if let ActiveModal::RoutingProfilesManager(ref mut m) = st.modal {
                    m.editing = Some(RoutingProfileEditDraft {
                        id: String::new(),
                        name: String::new(),
                        default_outbound: "PROXY".to_string(),
                        is_new: true,
                        seed_default_rules: true,
                    });
                }
            },
        ),
        prism_pill_button(
            theme,
            "modal-rp-close",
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
        "modal-routing-profiles",
        s.routing_manage_profiles,
        None,
        520.0,
        Some(560.0),
        body,
        footer,
        layer,
    );
}

// ---------------------------------------------------------------------------
// 5. RuleSetsDialog (Unified 672pt Sheet: Installed + Recommended + Add Custom)
// ---------------------------------------------------------------------------

pub(super) fn view_rule_sets_modal(
    state: &HacAppState,
    theme: &HacTheme,
    s: &'static UiStrings,
    layer: &mut Vec<El>,
) {
    let t = &theme.tokens;
    let is_en = s.locale == ResolvedLocale::En;
    let is_gpu = modal_is_gpu();
    let updating_all = state.updating_all_rulesets;
    let installed_tags: HashSet<&str> = state
        .rule_sets
        .entries
        .iter()
        .map(|e| e.tag.as_str())
        .collect();

    let update_all_btn = if updating_all {
        row()
            .key("modal-rs-update-all")
            .h(32.0)
            .px(12.0)
            .gap(7.0)
            .center_y()
            .radius(t.radii.pill)
            .fill(t.block)
            .border(1.0, t.card_border)
            .child(prism_ring_spinner_paced(
                theme,
                "modal-rs-update-all-spin",
                13.0,
                is_gpu,
            ))
            .child(
                text(if is_en {
                    "Updating…"
                } else {
                    "正在更新…"
                })
                .font(theme.ty.caption_medium)
                .color(t.text_muted)
                .single_line(),
            )
    } else {
        prism_pill_button(
            theme,
            "modal-rs-update-all",
            s.update_rulesets,
            Some(HacGlyph::Sync),
            PrismButtonVariant::Secondary,
            PrismButtonSize::Sm,
            false,
            |st: &mut HacAppState| st.dispatch(AppCommand::UpdateAllRuleSets),
        )
    };

    let add_open = state.modal_edits.ruleset_add_open;
    let add_toggle_label = if add_open {
        if is_en {
            "Close Form"
        } else if s.locale == ResolvedLocale::ZhTw {
            "收起新增"
        } else {
            "收起添加"
        }
    } else {
        s.rule_sets_add_custom
    };
    let top_actions = row()
        .w_full()
        .center_y()
        .justify_between()
        .gap(8.0)
        .child(update_all_btn)
        .child(prism_pill_button(
            theme,
            "modal-rs-toggle-add",
            add_toggle_label,
            Some(if add_open {
                HacGlyph::Close
            } else {
                HacGlyph::Add
            }),
            if add_open {
                PrismButtonVariant::Secondary
            } else {
                PrismButtonVariant::Primary
            },
            PrismButtonSize::Sm,
            false,
            |st: &mut HacAppState| {
                st.modal_edits.ruleset_add_open = !st.modal_edits.ruleset_add_open;
                st.modal_edits.ruleset_error = None;
            },
        ));

    let mut body: Vec<El> = vec![top_actions];

    // Toggleable Add Custom RuleSet sub-sheet
    if state.modal_edits.ruleset_add_open {
        let url_lower = state
            .modal_edits
            .ruleset_url
            .text
            .trim()
            .to_ascii_lowercase();
        let auto_is_json = url_lower.ends_with(".json")
            || state
                .modal_edits
                .ruleset_format
                .eq_ignore_ascii_case("source");
        let fmt_idx = usize::from(auto_is_json);

        let mut add_items: Vec<El> = vec![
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
                            &TextFieldSpec::new(
                                "modal-rs-tag",
                                if is_en { "Tag" } else { "规则集标签" },
                            )
                            .placeholder("my-custom-sites")
                            .surface_card(true)
                            .mono(),
                            &state.modal_edits.ruleset_tag,
                            |st: &mut HacAppState| &mut st.modal_edits.ruleset_tag,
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
                                "modal-rs-name",
                                if is_en {
                                    "Display Name"
                                } else {
                                    "显示名称"
                                },
                            )
                            .placeholder("My Custom Sites")
                            .surface_card(true),
                            &state.modal_edits.ruleset_name,
                            |st: &mut HacAppState| &mut st.modal_edits.ruleset_name,
                        )),
                ),
            labeled_text_input(
                theme,
                &TextFieldSpec::new("modal-rs-url", "URL")
                    .placeholder("https://example.com/rules.srs")
                    .surface_card(true)
                    .mono(),
                &state.modal_edits.ruleset_url,
                |st: &mut HacAppState| &mut st.modal_edits.ruleset_url,
            ),
            row()
                .w_full()
                .center_y()
                .justify_between()
                .gap(10.0)
                .child(prism_segmented_control_inset(
                    theme,
                    "modal-rs-fmt-seg",
                    &[SegmentOption::new("SRS"), SegmentOption::new("JSON")],
                    fmt_idx,
                    false,
                    |st: &mut HacAppState, idx| {
                        st.modal_edits.ruleset_format = if idx == 1 {
                            "source".to_string()
                        } else {
                            "binary".to_string()
                        };
                    },
                ))
                .child(
                    row()
                        .center_y()
                        .gap(8.0)
                        .child(prism_pill_button(
                            theme,
                            "modal-rs-cancel-custom",
                            s.cancel,
                            None,
                            PrismButtonVariant::Ghost,
                            PrismButtonSize::Sm,
                            false,
                            |st: &mut HacAppState| {
                                st.modal_edits.ruleset_add_open = false;
                                st.modal_edits.ruleset_error = None;
                            },
                        ))
                        .child(prism_pill_button(
                            theme,
                            "modal-rs-save-custom",
                            s.save,
                            Some(HacGlyph::Check),
                            PrismButtonVariant::Primary,
                            PrismButtonSize::Sm,
                            false,
                            |st: &mut HacAppState| {
                                let tag = st.modal_edits.ruleset_tag.text.trim().to_string();
                                let name = st.modal_edits.ruleset_name.text.trim().to_string();
                                let url = st.modal_edits.ruleset_url.text.trim().to_string();
                                if !is_valid_ruleset_tag(&tag) {
                                    st.modal_edits.ruleset_error =
                                        Some(if st.strings().locale == ResolvedLocale::En {
                                            "Tag must match ^[a-z0-9][a-z0-9_-]{1,47}$".to_string()
                                        } else {
                                            "标签须为 2-48 位小写字母、数字、下划线或连字符"
                                                .to_string()
                                        });
                                    return;
                                }
                                if !(url.starts_with("https://") || url.starts_with("http://")) {
                                    st.modal_edits.ruleset_error =
                                        Some(if st.strings().locale == ResolvedLocale::En {
                                            "URL must start with https:// or http://".to_string()
                                        } else {
                                            "URL 必须以 https:// 或 http:// 开头".to_string()
                                        });
                                    return;
                                }
                                let fmt = if url.to_ascii_lowercase().ends_with(".json")
                                    || st.modal_edits.ruleset_format.eq_ignore_ascii_case("source")
                                {
                                    "source".to_string()
                                } else {
                                    "binary".to_string()
                                };
                                let entry = RuleSetEntry {
                                    tag: tag.clone(),
                                    name: if name.is_empty() { tag.clone() } else { name },
                                    source_type: "REMOTE_URL".to_string(),
                                    format: fmt,
                                    url: Some(url),
                                    mirror_aware: false,
                                    auto_update_interval_hr: 24,
                                    ..Default::default()
                                };
                                st.updating_ruleset_tags.insert(tag);
                                st.dispatch(AppCommand::SaveRuleSet(Box::new(entry)));
                                st.modal_edits.ruleset_add_open = false;
                                st.modal_edits.ruleset_tag.clear();
                                st.modal_edits.ruleset_name.clear();
                                st.modal_edits.ruleset_url.clear();
                                st.modal_edits.ruleset_error = None;
                            },
                        )),
                ),
        ];
        if let Some(err) = state.modal_edits.ruleset_error.as_deref() {
            add_items.push(inline_alert_banner(
                theme,
                AlertTone::Danger,
                None,
                err,
                None,
            ));
        }
        body.push(
            col()
                .w_full()
                .padding(14.0)
                .gap(12.0)
                .radius(18.0)
                .continuous_corners()
                .fill(t.block)
                .children(add_items),
        );
    }

    // Section 1: Installed RuleSets
    let mut inst_rows: Vec<El> = Vec::new();
    for (idx, entry) in state.rule_sets.entries.iter().enumerate() {
        let is_bundled = entry.source_type.eq_ignore_ascii_case("bundled");
        let badge_label = if is_bundled {
            "Bundled"
        } else if entry.format.eq_ignore_ascii_case("source") {
            "JSON"
        } else {
            "SRS"
        };
        let status_color = if entry.ready { t.green } else { t.red };
        let status_label = if entry.ready {
            if entry.file_size_bytes > 0 {
                format_bytes(entry.file_size_bytes as u64)
            } else if is_en {
                "Ready".to_string()
            } else {
                "就绪".to_string()
            }
        } else if is_en {
            "Missing".to_string()
        } else {
            "未就绪".to_string()
        };

        let tag_sync = entry.tag.clone();
        let tag_del = entry.tag.clone();

        let mut info = col()
            .grow(1.0)
            .shrink()
            .min_w(0.0)
            .gap(2.0)
            .child(
                row()
                    .center_y()
                    .gap(6.0)
                    .child(
                        text(if entry.name.trim().is_empty() {
                            entry.tag.clone()
                        } else {
                            entry.name.clone()
                        })
                        .font(theme.ty.row_title_medium)
                        .color(t.text)
                        .truncate(),
                    )
                    .child(tiny_tag_pill(theme, badge_label, None))
                    .child(tiny_tag_pill(theme, status_label, Some(status_color))),
            )
            .child(
                text(entry.tag.clone())
                    .font(theme.ty.mono_sm)
                    .color(t.text_muted)
                    .truncate(),
            );
        if let Some(err) = entry.last_error.as_deref().filter(|e| !e.trim().is_empty()) {
            info = info.child(
                text(err.to_owned())
                    .font(theme.ty.micro)
                    .color(t.red)
                    .truncate(),
            );
        }

        let row_updating = updating_all || state.updating_ruleset_tags.contains(&entry.tag);
        let sync_btn = if row_updating {
            el().key(format!("modal-rs-sync-{idx}"))
                .size(34.0, 34.0)
                .radius(17.0)
                .fill(t.card)
                .border(1.0, t.card_border)
                .center()
                .child(prism_ring_spinner_paced(
                    theme,
                    format!("modal-rs-sync-spin-{idx}"),
                    15.0,
                    is_gpu,
                ))
        } else {
            prism_top_icon_button(
                theme,
                format!("modal-rs-sync-{idx}"),
                HacGlyph::Sync,
                s.refresh,
                false,
                false,
                move |st: &mut HacAppState| {
                    st.dispatch(AppCommand::UpdateRuleSet(tag_sync.clone()));
                },
            )
        };
        let mut row_actions = row().center_y().gap(4.0).child(sync_btn);
        if !is_bundled {
            row_actions = row_actions.child(prism_top_icon_button(
                theme,
                format!("modal-rs-del-{idx}"),
                HacGlyph::Delete,
                s.delete,
                false,
                false,
                move |st: &mut HacAppState| {
                    st.dispatch(AppCommand::DeleteRuleSet(tag_del.clone()));
                },
            ));
        }

        inst_rows.push(
            row()
                .w_full()
                .px(16.0)
                .py(11.0)
                .center_y()
                .justify_between()
                .gap(10.0)
                .child(info)
                .child(row_actions),
        );
    }

    body.push(
        col()
            .w_full()
            .child(prism_group_label(theme, s.rule_sets_installed))
            .child(if inst_rows.is_empty() {
                empty_state(
                    theme,
                    if is_en {
                        "No rule sets installed"
                    } else {
                        "暂无已安装规则集"
                    },
                    "",
                    None,
                )
            } else {
                prism_modal_form_group(theme, inst_rows)
            }),
    );

    // Section 2: Recommended Catalog
    let cat_query = state
        .modal_edits
        .ruleset_catalog_search
        .text
        .trim()
        .to_ascii_lowercase();
    let mut cat_rows: Vec<El> = Vec::new();
    for item in &state.rule_sets.catalog {
        if !cat_query.is_empty()
            && !item.tag.to_ascii_lowercase().contains(&cat_query)
            && !item.name.to_ascii_lowercase().contains(&cat_query)
            && !item.category.to_ascii_lowercase().contains(&cat_query)
        {
            continue;
        }
        let already = installed_tags.contains(item.tag.as_str());
        let item_tag = item.tag.clone();
        let item_name = item.name.clone();
        // `UpdateAllRuleSets` only refreshes installed rule sets; never spin uninstalled catalog rows.
        let item_downloading = state
            .updating_ruleset_tags
            .contains(&item.tag.to_ascii_lowercase());

        let trailing = if already {
            tiny_tag_pill(
                theme,
                if is_en { "Installed" } else { "已安装" },
                Some(t.green),
            )
        } else if item_downloading {
            row()
                .key(format!("modal-rs-cat-add-{}", item.tag))
                .h(30.0)
                .px(12.0)
                .gap(6.0)
                .center_y()
                .radius(t.radii.pill)
                .fill(t.card)
                .border(1.0, t.card_border)
                .child(prism_ring_spinner_paced(
                    theme,
                    format!("modal-rs-cat-spin-{}", item.tag),
                    12.0,
                    is_gpu,
                ))
                .child(
                    text(if is_en {
                        "Downloading…"
                    } else if s.locale == ResolvedLocale::ZhTw {
                        "下載中…"
                    } else {
                        "下载中…"
                    })
                    .font(theme.ty.caption_medium)
                    .color(t.text_muted)
                    .single_line(),
                )
        } else {
            prism_pill_button(
                theme,
                format!("modal-rs-cat-add-{}", item.tag),
                s.rule_sets_download_btn,
                Some(HacGlyph::Download),
                PrismButtonVariant::Secondary,
                PrismButtonSize::Sm,
                updating_all,
                move |st: &mut HacAppState| {
                    st.updating_ruleset_tags
                        .insert(item_tag.to_ascii_lowercase());
                    st.dispatch(AppCommand::SaveRuleSet(Box::new(RuleSetEntry {
                        tag: item_tag.clone(),
                        name: item_name.clone(),
                        source_type: "CATALOG".to_string(),
                        format: "binary".to_string(),
                        mirror_aware: true,
                        auto_update_interval_hr: 24,
                        ..Default::default()
                    })));
                },
            )
        };

        cat_rows.push(
            row()
                .w_full()
                .px(16.0)
                .py(10.0)
                .center_y()
                .justify_between()
                .gap(10.0)
                .child(
                    col()
                        .grow(1.0)
                        .shrink()
                        .min_w(0.0)
                        .gap(2.0)
                        .child(
                            row()
                                .center_y()
                                .gap(6.0)
                                .child(
                                    text(item.name.clone())
                                        .font(theme.ty.row_title_medium)
                                        .color(t.text)
                                        .truncate(),
                                )
                                .child(tiny_tag_pill(theme, item.category.clone(), None)),
                        )
                        .child(
                            text(item.tag.clone())
                                .font(theme.ty.mono_sm)
                                .color(t.text_muted)
                                .truncate(),
                        ),
                )
                .child(trailing),
        );
    }

    body.push(
        col()
            .w_full()
            .gap(8.0)
            .child(prism_group_label(theme, s.rule_sets_catalog))
            .child(search_pill(
                theme,
                "modal-rs-catalog-search",
                s.search_placeholder,
                true,
                &state.modal_edits.ruleset_catalog_search,
                |st: &mut HacAppState| &mut st.modal_edits.ruleset_catalog_search,
            ))
            .child(if cat_rows.is_empty() {
                empty_state(
                    theme,
                    if is_en {
                        "No matching rule sets"
                    } else {
                        "暂无匹配规则集"
                    },
                    "",
                    None,
                )
            } else {
                prism_modal_form_group(theme, cat_rows)
            }),
    );

    let footer = vec![prism_pill_button(
        theme,
        "modal-rs-close",
        s.close,
        None,
        PrismButtonVariant::Primary,
        PrismButtonSize::Md,
        false,
        |st: &mut HacAppState| st.close_modal(),
    )];

    prism_modal_sheet(
        theme,
        "modal-rule-sets",
        s.rule_sets_manager_title,
        None,
        672.0,
        Some(650.0),
        body,
        footer,
        layer,
    );
}

// ---------------------------------------------------------------------------
// 6. PerAppManualRule (Mode-Scoped WinBridge / TUN Manual Rule Entry)
// ---------------------------------------------------------------------------

pub(super) fn view_per_app_manual_rule_modal(
    state: &HacAppState,
    draft: &PerAppManualRuleDraft,
    theme: &HacTheme,
    s: &'static UiStrings,
    layer: &mut Vec<El>,
) {
    let t = &theme.tokens;
    let is_en = s.locale == ResolvedLocale::En;
    let mut mode_options = vec![
        PrismSelectOption::new(
            "process_name",
            if is_en {
                "Process Name"
            } else {
                "进程名称"
            },
        ),
        PrismSelectOption::new("exact_path", if is_en { "Exact Path" } else { "精确路径" }),
        PrismSelectOption::new(
            "dir_prefix",
            if is_en {
                "Directory Prefix"
            } else {
                "目录前缀"
            },
        ),
        PrismSelectOption::new("regex", if is_en { "Regex" } else { "正则表达式" }),
    ];
    if state.platform == PlatformKind::MacOS {
        mode_options.insert(
            0,
            PrismSelectOption::new(
                "bundle_prefix",
                if is_en {
                    "App Bundle Prefix"
                } else {
                    "应用包前缀"
                },
            ),
        );
    }

    let cur_mode = if draft.match_mode.is_empty() {
        "process_name"
    } else {
        draft.match_mode.as_str()
    };
    let pattern_placeholder = match cur_mode {
        "dir_prefix" => {
            if state.platform == PlatformKind::Windows {
                r"C:\Program Files\Git\"
            } else {
                "/usr/local/bin/"
            }
        }
        "bundle_prefix" => "/Applications/Cursor.app",
        "exact_path" => {
            if state.platform == PlatformKind::Windows {
                r"C:\Program Files\Git\bin\git.exe"
            } else {
                "/usr/bin/git"
            }
        }
        "regex" if state.platform == PlatformKind::Windows => r".*\\cursor\\.*\.exe$",
        "regex" => r".*/bin/git$",
        _ if state.platform != PlatformKind::Windows => "git",
        _ => "git.exe",
    };

    let body = vec![
        labeled_text_input(
            theme,
            &TextFieldSpec::new(
                "modal-per-app-name",
                if is_en {
                    "Display Name"
                } else {
                    "显示名称"
                },
            )
            .placeholder("Git"),
            &state.modal_edits.per_app_name,
            |st: &mut HacAppState| &mut st.modal_edits.per_app_name,
        ),
        col()
            .w_full()
            .gap(6.0)
            .child(
                text(if is_en { "Match Mode" } else { "匹配方式" })
                    .font(theme.ty.caption_medium)
                    .color(t.text_muted),
            )
            .child(prism_select(
                theme,
                "modal-per-app-mode-select",
                if is_en { "Match Mode" } else { "匹配方式" },
                &mode_options,
                cur_mode,
                state.is_popover_open("modal-per-app-mode-select"),
                false,
                Placement::BottomStart,
                |st: &mut HacAppState| st.toggle_popover("modal-per-app-mode-select"),
                |st: &mut HacAppState, val: &str| {
                    if let ActiveModal::PerAppManualRule(ref mut d) = st.modal {
                        d.match_mode = val.to_string();
                    }
                },
                |st: &mut HacAppState| st.close_popover(),
                layer,
            )),
        labeled_text_input(
            theme,
            &TextFieldSpec::new(
                "modal-per-app-pattern",
                if is_en { "Pattern" } else { "匹配内容" },
            )
            .placeholder(pattern_placeholder)
            .mono(),
            &state.modal_edits.per_app_pattern,
            |st: &mut HacAppState| &mut st.modal_edits.per_app_pattern,
        ),
    ];

    let footer = vec![
        prism_pill_button(
            theme,
            "modal-per-app-cancel",
            s.cancel,
            None,
            PrismButtonVariant::Ghost,
            PrismButtonSize::Md,
            false,
            |st: &mut HacAppState| st.close_modal(),
        ),
        prism_pill_button(
            theme,
            "modal-per-app-save",
            s.save,
            Some(HacGlyph::Check),
            PrismButtonVariant::Primary,
            PrismButtonSize::Md,
            false,
            |st: &mut HacAppState| {
                let ActiveModal::PerAppManualRule(d) = st.modal.clone() else {
                    return;
                };
                let pattern = st.modal_edits.per_app_pattern.text.trim().to_string();
                if pattern.is_empty() {
                    st.push_toast(
                        ToastTone::Warning,
                        if st.strings().locale == ResolvedLocale::En {
                            "Pattern is required"
                        } else {
                            "请输入匹配内容"
                        },
                    );
                    return;
                }
                let raw_name = st.modal_edits.per_app_name.text.trim().to_string();
                let name = if raw_name.is_empty() {
                    pattern
                        .rsplit(['\\', '/'])
                        .find(|p| !p.is_empty())
                        .unwrap_or(&pattern)
                        .to_string()
                } else {
                    raw_name
                };
                let now_id = SystemTime::now()
                    .duration_since(UNIX_EPOCH)
                    .map(|dur| dur.as_millis())
                    .unwrap_or(0);
                let entry = PerAppEntry {
                    id: format!("manual-{now_id}"),
                    name,
                    exec_path: if d.match_mode == "exact_path" {
                        pattern.clone()
                    } else {
                        String::new()
                    },
                    match_mode: if d.match_mode.is_empty() {
                        "process_name".to_string()
                    } else {
                        d.match_mode
                    },
                    pattern,
                    icon_path: None,
                    enabled: true,
                };

                if d.scope.eq_ignore_ascii_case("win_bridge") {
                    let mut entries = st.settings.win_bridge_entries.clone();
                    entries.push(entry);
                    st.settings.win_bridge_entries = entries.clone();
                    st.dispatch(AppCommand::SaveWinBridge {
                        enabled: st.settings.win_bridge_enabled,
                        entries,
                        bundles: st.settings.win_bridge_bundles.clone(),
                    });
                } else {
                    let mut entries = st.active_tun_entries().to_vec();
                    entries.push(entry);
                    let bundles = st.active_tun_bundles().to_vec();
                    let bypass = st.settings.per_app_bypass_mode;
                    st.settings.per_app_entries = entries.clone();
                    if bypass {
                        st.settings.per_app_bypass_entries = Some(entries.clone());
                    } else {
                        st.settings.per_app_proxy_entries = Some(entries.clone());
                    }
                    st.dispatch(AppCommand::SaveAppProxy {
                        enabled: st.settings.per_app_enabled,
                        bypass_mode: bypass,
                        entries,
                        bundles,
                    });
                }
                st.close_modal();
            },
        ),
    ];

    prism_modal_sheet(
        theme,
        "modal-per-app-manual",
        s.add_manual_rule,
        None,
        460.0,
        Some(480.0),
        body,
        footer,
        layer,
    );
}

// ---------------------------------------------------------------------------
// 7. QuickRoute (400pt Connections -> One-Click Routing Rule Creator)
// ---------------------------------------------------------------------------

pub(super) fn view_quick_route_modal(
    state: &HacAppState,
    draft: &QuickRouteDraft,
    theme: &HacTheme,
    s: &'static UiStrings,
    layer: &mut Vec<El>,
) {
    let t = &theme.tokens;
    let has_proc = !draft.process_name.trim().is_empty();
    let has_dom = !draft.domain_suffix.trim().is_empty();
    let by_domain = if has_proc && has_dom {
        draft.mode_by_domain
    } else {
        has_dom
    };

    let matched_val = if by_domain {
        draft.domain_suffix.as_str()
    } else {
        draft.process_name.as_str()
    };

    let mut body: Vec<El> = Vec::new();
    if has_proc && has_dom {
        body.push(prism_segmented_control(
            theme,
            "modal-qr-mode-seg",
            &[
                SegmentOption::new(s.conn_route_by_app),
                SegmentOption::new(s.conn_route_by_domain),
            ],
            usize::from(by_domain),
            true,
            |st: &mut HacAppState, idx| {
                if let ActiveModal::QuickRoute(ref mut d) = st.modal {
                    d.mode_by_domain = idx == 1;
                }
            },
        ));
    }

    body.push(
        el().w_full()
            .px(14.0)
            .py(12.0)
            .radius(14.0)
            .continuous_corners()
            .fill(t.block)
            .child(
                text(matched_val.to_owned())
                    .font(theme.ty.mono_sm)
                    .color(t.text)
                    .truncate(),
            ),
    );

    let active_out = if draft.outbound.trim().is_empty() {
        "PROXY"
    } else {
        draft.outbound.as_str()
    };
    let mut out_opts: Vec<(String, String)> = vec![
        ("PROXY".to_string(), s.outbound_proxy.to_string()),
        ("DIRECT".to_string(), s.outbound_direct.to_string()),
        ("BLOCK".to_string(), s.outbound_block.to_string()),
    ];
    append_policy_options(&mut out_opts, state);
    body.push(
        col()
            .w_full()
            .gap(6.0)
            .child(
                text(s.rule_outbound_label)
                    .font(theme.ty.caption_medium)
                    .color(t.text_muted),
            )
            .child(chip_row(
                out_opts
                    .into_iter()
                    .enumerate()
                    .map(|(idx, (val, label))| {
                        let sel = matches_route_option(active_out, &val);
                        filter_chip(
                            theme,
                            format!("modal-quick-route-out-{idx}"),
                            label,
                            None,
                            sel,
                            move |st: &mut HacAppState| {
                                if let ActiveModal::QuickRoute(ref mut d) = st.modal {
                                    d.outbound = val.clone();
                                }
                            },
                        )
                    })
                    .collect(),
            )),
    );

    let footer = vec![
        prism_pill_button(
            theme,
            "modal-quick-route-cancel",
            s.cancel,
            None,
            PrismButtonVariant::Ghost,
            PrismButtonSize::Md,
            false,
            |st: &mut HacAppState| st.close_modal(),
        ),
        prism_pill_button(
            theme,
            "modal-quick-route-save",
            s.save,
            Some(HacGlyph::Check),
            PrismButtonVariant::Primary,
            PrismButtonSize::Md,
            matched_val.trim().is_empty(),
            |st: &mut HacAppState| {
                let ActiveModal::QuickRoute(d) = st.modal.clone() else {
                    return;
                };
                let by_dom =
                    if !d.process_name.trim().is_empty() && !d.domain_suffix.trim().is_empty() {
                        d.mode_by_domain
                    } else {
                        !d.domain_suffix.trim().is_empty()
                    };
                let outbound = if d.outbound.trim().is_empty() {
                    "PROXY".to_string()
                } else {
                    d.outbound
                };
                let pid = if !d.profile_id.trim().is_empty() {
                    Some(d.profile_id)
                } else {
                    st.settings.active_routing_profile_id.clone()
                };
                let mut rule = RoutingRule {
                    enabled: true,
                    order_index: st.rules.len() as i64,
                    outbound: outbound.clone(),
                    profile_id: pid,
                    ..Default::default()
                };
                if by_dom {
                    let dom = d.domain_suffix.trim().to_string();
                    rule.name = format!("{dom} → {outbound}");
                    rule.domain_suffixes = dom;
                } else {
                    let proc_name = d.process_name.trim().to_string();
                    rule.name = format!("{proc_name} → {outbound}");
                    rule.process_names = proc_name;
                }
                let toast_msg = rule.name.clone();
                st.dispatch(AppCommand::SaveRoutingRule(Box::new(rule)));
                st.push_toast(ToastTone::Success, toast_msg);
                st.close_modal();
            },
        ),
    ];

    prism_modal_sheet(
        theme,
        "modal-quick-route",
        s.conn_quick_route_title,
        None,
        400.0,
        Some(440.0),
        body,
        footer,
        layer,
    );
}

#[test]
fn policy_route_options_keep_builtin_and_tag_identity_separate() {
    assert!(matches_route_option("proxy", "PROXY"));
    assert!(!matches_route_option("PROXY", "pg:PROXY"));
    assert!(matches_route_option("pg:PROXY", "pg:PROXY"));
    assert!(!matches_route_option("pg:Proxy", "pg:PROXY"));
    assert!(!matches_route_option("node:42", "pg:node:42"));
    assert!(matches_route_option("Pool", "pg:Pool"));
}
