//! Routing screen: routing profile selector, Rule Sets manager & batch refresh,
//! ordered routing rules table with enable/disable switches, up/down priority reordering,
//! add/edit/delete rule modals, and reset-to-defaults confirmation.

use std::borrow::Cow;
use std::rc::Rc;

use hacbox_core_client::RoutingRule;
use hacbox_ui::{
    HacTheme, StatusTone, TableColumnSpec, UiStrings, action_bar, empty_state, page_header,
    pill_button, prism_card_padded, status_badge, table_data_row_static, table_header_row,
};
use rune::{Cx, El, GrowthSpec, ScrollSpec, col, el, row, text};
use rune_kit::{ButtonVariant, ControlSize, Select, SelectAppearance, SelectOption, Switch};

use super::compact_button;
use crate::app_state::{ConfirmDialogState, HacAppState, RoutingRuleDraft};
use crate::commands::AppCommand;

fn active_routing_profile_id(state: &HacAppState) -> String {
    state
        .settings
        .active_routing_profile_id
        .as_deref()
        .map(str::trim)
        .filter(|id| !id.is_empty())
        .unwrap_or("default")
        .to_string()
}

fn outbound_display<'a>(outbound: &'a str, s: &'static UiStrings) -> (&'a str, StatusTone) {
    match outbound.trim().to_ascii_uppercase().as_str() {
        "DIRECT" => (s.outbound_direct, StatusTone::Success),
        "PROXY" => (s.outbound_proxy, StatusTone::Accent),
        "BLOCK" | "REJECT" => (s.outbound_block, StatusTone::Danger),
        _ => (outbound, StatusTone::Info),
    }
}

fn summarize_rule_matchers(r: &RoutingRule) -> String {
    let mut parts = Vec::new();
    let mut push_part = |prefix: &str, raw: &str| {
        let trimmed = raw.trim();
        if !trimmed.is_empty() {
            let items: Vec<&str> = trimmed
                .split([',', '\n'])
                .map(str::trim)
                .filter(|v| !v.is_empty())
                .collect();
            if items.len() <= 2 {
                parts.push(format!("{prefix}: {}", items.join(", ")));
            } else {
                parts.push(format!(
                    "{prefix}: {}, {} +{}",
                    items[0],
                    items[1],
                    items.len() - 2
                ));
            }
        }
    };

    push_part("set", &r.rule_sets);
    push_part("suffix", &r.domain_suffixes);
    push_part("domain", &r.domains);
    push_part("kw", &r.domain_keywords);
    push_part("cidr", &r.ip_cidrs);
    push_part("port", &r.ports);
    push_part("proc", &r.process_names);
    push_part("path", &r.process_paths);
    if !r.network.trim().is_empty() {
        parts.push(format!("net: {}", r.network.trim()));
    }

    if parts.is_empty() {
        "*".to_string()
    } else {
        parts.join(" · ")
    }
}

fn rule_to_draft(r: &RoutingRule) -> RoutingRuleDraft {
    RoutingRuleDraft {
        id: r.id,
        name: r.name.clone(),
        enabled: r.enabled,
        outbound: r.outbound.clone(),
        domains: r.domains.clone(),
        domain_suffixes: r.domain_suffixes.clone(),
        domain_keywords: r.domain_keywords.clone(),
        ip_cidrs: r.ip_cidrs.clone(),
        rule_sets: r.rule_sets.clone(),
        ports: r.ports.clone(),
        process_names: r.process_names.clone(),
        process_paths: r.process_paths.clone(),
        profile_id: r.profile_id.clone().unwrap_or_default(),
    }
}

fn dispatch_swap_rules(
    st: &mut HacAppState,
    mut a: RoutingRule,
    mut b: RoutingRule,
    idx_a: usize,
    idx_b: usize,
) {
    if a.order_index == b.order_index {
        if idx_b < idx_a {
            a.order_index = b.order_index.saturating_sub(1);
        } else {
            a.order_index = b.order_index.saturating_add(1);
        }
        st.dispatch(AppCommand::SaveRoutingRule(Box::new(a)));
    } else {
        std::mem::swap(&mut a.order_index, &mut b.order_index);
        st.dispatch(AppCommand::SaveRoutingRule(Box::new(a)));
        st.dispatch(AppCommand::SaveRoutingRule(Box::new(b)));
    }
}

fn build_rule_row(
    rules: &[RoutingRule],
    idx: usize,
    columns: &[TableColumnSpec<'_>],
    theme: &HacTheme,
    s: &'static UiStrings,
) -> El {
    let t = &theme.tokens;
    let rule = &rules[idx];
    let rid = rule.id;
    let enabled = rule.enabled;
    let display_name = s.preset_rule_name(&rule.name).to_string();
    let matcher_summary = summarize_rule_matchers(rule);
    let (out_label, out_tone) = outbound_display(&rule.outbound, s);

    let toggle = Switch::new(enabled)
        .key(format!("rule-toggle-{rid}"))
        .label(display_name.clone())
        .hide_label()
        .track_on_color(t.primary)
        .control_size(ControlSize::Small)
        .on_toggle(move |st: &mut HacAppState| {
            st.dispatch(AppCommand::ToggleRoutingRule {
                rule_id: rid,
                enabled: !enabled,
            });
        })
        .build(&theme.kit);

    let name_cell = text(display_name.clone())
        .font(if enabled {
            theme.kit.ty.ui_medium
        } else {
            theme.kit.ty.ui
        })
        .color(if enabled { t.text } else { t.text_faint })
        .single_line();

    let match_cell = text(matcher_summary)
        .font(theme.kit.ty.mono)
        .color(if enabled { t.text_muted } else { t.text_faint })
        .single_line();

    let outbound_cell = status_badge(theme, out_label, out_tone);

    let prev_rule = idx.checked_sub(1).and_then(|p| rules.get(p).cloned());
    let next_rule = rules.get(idx + 1).cloned();
    let cur_for_up = rule.clone();
    let cur_for_down = rule.clone();
    let draft_for_edit = rule_to_draft(rule);
    let del_desc = display_name;

    let actions_cell = row()
        .center_y()
        .gap(4.0)
        .child(compact_button(
            theme,
            format!("rule-up-{rid}"),
            "↑",
            ButtonVariant::Ghost,
            prev_rule.is_none(),
            move |st: &mut HacAppState| {
                if let Some(prev) = prev_rule.clone() {
                    dispatch_swap_rules(st, cur_for_up.clone(), prev, idx, idx.saturating_sub(1));
                }
            },
        ))
        .child(compact_button(
            theme,
            format!("rule-down-{rid}"),
            "↓",
            ButtonVariant::Ghost,
            next_rule.is_none(),
            move |st: &mut HacAppState| {
                if let Some(next) = next_rule.clone() {
                    dispatch_swap_rules(st, cur_for_down.clone(), next, idx, idx + 1);
                }
            },
        ))
        .child(compact_button(
            theme,
            format!("rule-edit-{rid}"),
            s.edit,
            ButtonVariant::Ghost,
            false,
            move |st: &mut HacAppState| {
                st.open_routing_rule_editor(draft_for_edit.clone());
            },
        ))
        .child(compact_button(
            theme,
            format!("rule-del-{rid}"),
            "×",
            ButtonVariant::GhostMuted,
            false,
            move |st: &mut HacAppState| {
                st.open_confirm(ConfirmDialogState {
                    title: s.delete.to_string(),
                    description: del_desc.clone(),
                    confirm_label: s.delete.to_string(),
                    destructive: true,
                    on_confirm: AppCommand::DeleteRoutingRule(rid),
                });
            },
        ));

    table_data_row_static(
        theme,
        format!("routing-rule-row-{rid}"),
        columns,
        vec![toggle, name_cell, match_cell, outbound_cell, actions_cell],
        idx % 2 == 1,
    )
}

pub fn view_routing(
    state: &HacAppState,
    theme: &HacTheme,
    s: &'static UiStrings,
    cx: &mut Cx<HacAppState>,
    layer: &mut Vec<El>,
) -> El {
    let active_pid = active_routing_profile_id(state);

    let mut filtered_rules: Vec<RoutingRule> = state
        .rules
        .iter()
        .filter(|r| {
            if state.routing_profiles.is_empty() {
                return true;
            }
            match r.profile_id.as_deref().map(str::trim) {
                None | Some("") => active_pid == "default",
                Some(pid) => pid == active_pid,
            }
        })
        .cloned()
        .collect();
    filtered_rules.sort_by_key(|r| (r.order_index, r.id));

    let enabled_count = filtered_rules.iter().filter(|r| r.enabled).count();
    let subtitle = s.rules_active_summary(enabled_count, filtered_rules.len());

    let ruleset_ready = state.rule_sets.entries.iter().filter(|e| e.ready).count();
    let ruleset_total = state.rule_sets.entries.len();
    let rulesets_btn_label = if ruleset_total > 0 {
        format!(
            "{} ({ruleset_ready}/{ruleset_total})",
            s.rule_sets_manager_title
        )
    } else {
        s.rule_sets_manager_title.to_string()
    };

    let pid_for_add = active_pid.clone();
    let pid_for_reset = active_pid.clone();

    let header = page_header(
        theme,
        s.rules_title,
        Some(&subtitle),
        vec![
            pill_button(
                theme,
                "routing-add-rule",
                s.add_rule,
                true,
                false,
                move |st: &mut HacAppState| {
                    st.open_routing_rule_editor(RoutingRuleDraft {
                        enabled: true,
                        outbound: "PROXY".to_string(),
                        profile_id: pid_for_add.clone(),
                        ..Default::default()
                    });
                },
            ),
            pill_button(
                theme,
                "routing-open-rulesets",
                rulesets_btn_label,
                false,
                false,
                |st: &mut HacAppState| st.open_rule_sets_dialog(),
            ),
            compact_button(
                theme,
                "routing-update-rulesets",
                s.update_rulesets,
                ButtonVariant::Neutral,
                false,
                |st: &mut HacAppState| st.dispatch(AppCommand::UpdateAllRuleSets),
            ),
            compact_button(
                theme,
                "routing-reset-defaults",
                s.reset_defaults,
                ButtonVariant::GhostMuted,
                false,
                move |st: &mut HacAppState| {
                    st.open_confirm(ConfirmDialogState {
                        title: s.reset_defaults.to_string(),
                        description: s.rules_title.to_string(),
                        confirm_label: s.confirm.to_string(),
                        destructive: true,
                        on_confirm: AppCommand::ResetDefaultRules {
                            profile_id: pid_for_reset.clone(),
                        },
                    });
                },
            ),
        ],
    );

    // Routing profile selector bar
    let mut profile_options: Vec<SelectOption> = if state.routing_profiles.is_empty() {
        vec![SelectOption::new("default", s.routing_profile_default)]
    } else {
        let mut sorted = state.routing_profiles.clone();
        sorted.sort_by_key(|p| (p.order_index, p.id.clone()));
        sorted
            .into_iter()
            .map(|p| {
                let label = if p.name.trim().is_empty() {
                    s.routing_profile_default.to_string()
                } else {
                    p.name
                };
                SelectOption::new(p.id, label)
            })
            .collect()
    };
    if !profile_options.iter().any(|o| o.id() == active_pid) {
        profile_options.insert(
            0,
            SelectOption::new(active_pid.clone(), s.routing_profile_default),
        );
    }

    let profile_select = Select::options("routing-profile-select", profile_options)
        .appearance(SelectAppearance::Field)
        .control_size(ControlSize::Regular)
        .width(210.0)
        .current(Some(active_pid.as_str()))
        .open_state(
            &state.select_states.routing_profile,
            |st: &mut HacAppState| &mut st.select_states.routing_profile,
        )
        .on_choose(|st: &mut HacAppState, id: &str, _| {
            st.dispatch(AppCommand::SelectRoutingProfile(id.to_string()));
        })
        .build(&theme.kit, layer);

    let toolbar = action_bar(
        theme,
        vec![
            text(s.routing_profile_label)
                .font(theme.kit.ty.small_medium)
                .color(theme.tokens.text_muted)
                .single_line(),
            profile_select,
        ],
        vec![status_badge(theme, subtitle.clone(), StatusTone::Neutral)],
    );

    let columns = [
        TableColumnSpec::fixed("", 50.0),
        TableColumnSpec::flex(s.rule_name_label, 1.15),
        TableColumnSpec::flex(s.rule_sets_label, 1.55),
        TableColumnSpec::fixed(s.rule_outbound_label, 112.0),
        TableColumnSpec::fixed_right("", 164.0),
    ];

    let body = if filtered_rules.is_empty() {
        let pid_empty = active_pid;
        empty_state(
            theme,
            s.rules_title,
            &subtitle,
            Some(pill_button(
                theme,
                "routing-empty-reset",
                s.reset_defaults,
                true,
                false,
                move |st: &mut HacAppState| {
                    st.dispatch(AppCommand::ResetDefaultRules {
                        profile_id: pid_empty.clone(),
                    });
                },
            )),
        )
    } else if filtered_rules.len() > 60 {
        let count = filtered_rules.len();
        let rules_rc = Rc::new(filtered_rules);
        let keys_rc = Rc::clone(&rules_rc);
        let build_rc = Rc::clone(&rules_rc);
        let theme_owned = theme.clone();
        let viewport_h = (cx.window_height() - 280.0).clamp(320.0, 920.0);

        let list = col()
            .key("routing-virtual-viewport")
            .w_full()
            .h(viewport_h)
            .scroll(ScrollSpec {
                stick_bottom: false,
            })
            .child(
                col()
                    .key("routing-virtual-rows")
                    .w_full()
                    .gap(2.0)
                    .growth(GrowthSpec::default())
                    .virtual_rows(
                        count,
                        40.0,
                        move |_st: &HacAppState, i: usize| {
                            let id = keys_rc.get(i).map(|r| r.id).unwrap_or(i as i64);
                            Cow::Owned(format!("vrule-{id}"))
                        },
                        move |_st: &HacAppState, i: usize| {
                            let cols = [
                                TableColumnSpec::fixed("", 50.0),
                                TableColumnSpec::flex(s.rule_name_label, 1.15),
                                TableColumnSpec::flex(s.rule_sets_label, 1.55),
                                TableColumnSpec::fixed(s.rule_outbound_label, 112.0),
                                TableColumnSpec::fixed_right("", 164.0),
                            ];
                            if i < build_rc.len() {
                                build_rule_row(&build_rc, i, &cols, &theme_owned, s)
                            } else {
                                el().h(40.0)
                            }
                        },
                    ),
            );
        prism_card_padded(theme, 10.0, vec![table_header_row(theme, &columns), list])
    } else {
        let mut rows_vec = Vec::with_capacity(filtered_rules.len());
        for idx in 0..filtered_rules.len() {
            rows_vec.push(build_rule_row(&filtered_rules, idx, &columns, theme, s));
        }
        prism_card_padded(
            theme,
            10.0,
            vec![
                table_header_row(theme, &columns),
                col().w_full().gap(2.0).children(rows_vec),
            ],
        )
    };

    col()
        .w_full()
        .gap(12.0)
        .child(header)
        .child(toolbar)
        .child(body)
}
