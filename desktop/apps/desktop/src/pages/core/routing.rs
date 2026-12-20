//! Routing screen: 1:1 Electron Prism rebuild tailored for the Tools Split Workspace Detail Stage
//! (`embedded_subheader`, routing profile `prism_grouped_card`, Apple-style grouped rule rows with
//! `prism_switch`, semantic outbound pills, SVG priority/edit/delete buttons, Rule Sets manager,
//! and O(visible) virtualization when >60 rules). Zero Unicode fake icons.

use std::borrow::Cow;
use std::rc::Rc;

use hacbox_core_client::RoutingRule;
use hacbox_ui::{
    HacGlyph, HacTheme, Placement, PrismButtonSize, PrismButtonVariant, PrismSelectOption,
    StatusTone, UiStrings, empty_state, hac_icon, hairline_divider_inset, prism_grouped_card,
    prism_pill_button, prism_select, prism_switch, prism_top_icon_button, tiny_tag_pill,
};
use rune::{Cx, El, GrowthSpec, ScrollSpec, col, el, row, text};

use super::{embedded_subheader, micro_icon_button};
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

    let toggle = prism_switch(
        theme,
        format!("rule-toggle-{rid}"),
        display_name.clone(),
        enabled,
        false,
        move |st: &mut HacAppState| {
            st.dispatch(AppCommand::ToggleRoutingRule {
                rule_id: rid,
                enabled: !enabled,
            });
        },
    );

    let prev_rule = idx.checked_sub(1).and_then(|p| rules.get(p).cloned());
    let next_rule = rules.get(idx + 1).cloned();
    let cur_for_up = rule.clone();
    let cur_for_down = rule.clone();
    let draft_for_edit = rule_to_draft(rule);
    let del_desc = display_name.clone();

    let copy = col()
        .grow(1.0)
        .shrink()
        .min_w(0.0)
        .gap(3.0)
        .child(
            row()
                .center_y()
                .gap(8.0)
                .child(
                    text(display_name)
                        .font(if enabled {
                            theme.ty.row_title_medium
                        } else {
                            theme.ty.row_title
                        })
                        .color(if enabled { t.text } else { t.text_faint })
                        .single_line(),
                )
                .child(tiny_tag_pill(
                    theme,
                    out_label,
                    Some(out_tone.accent_color(theme)),
                )),
        )
        .child(
            text(matcher_summary)
                .font(theme.ty.mono_sm)
                .color(if enabled { t.text_muted } else { t.text_faint })
                .single_line(),
        );

    let actions = row()
        .center_y()
        .gap(2.0)
        .child(micro_icon_button(
            theme,
            format!("rule-up-{rid}"),
            HacGlyph::ArrowUp,
            s.back,
            false,
            prev_rule.is_none(),
            move |st: &mut HacAppState| {
                if let Some(prev) = prev_rule.clone() {
                    dispatch_swap_rules(st, cur_for_up.clone(), prev, idx, idx.saturating_sub(1));
                }
            },
        ))
        .child(micro_icon_button(
            theme,
            format!("rule-down-{rid}"),
            HacGlyph::ArrowDown,
            s.sort_default,
            false,
            next_rule.is_none(),
            move |st: &mut HacAppState| {
                if let Some(next) = next_rule.clone() {
                    dispatch_swap_rules(st, cur_for_down.clone(), next, idx, idx + 1);
                }
            },
        ))
        .child(micro_icon_button(
            theme,
            format!("rule-edit-{rid}"),
            HacGlyph::Edit,
            s.edit,
            false,
            false,
            move |st: &mut HacAppState| {
                st.open_routing_rule_editor(draft_for_edit.clone());
            },
        ))
        .child(micro_icon_button(
            theme,
            format!("rule-del-{rid}"),
            HacGlyph::Delete,
            s.delete,
            true,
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

    row()
        .key(format!("routing-rule-row-{rid}"))
        .w_full()
        .min_h(56.0)
        .px(16.0)
        .py(10.0)
        .gap(12.0)
        .center_y()
        .justify_between()
        .hover_fill(t.hover)
        .child(toggle)
        .child(copy)
        .child(actions)
}

pub fn view_routing(
    state: &HacAppState,
    theme: &HacTheme,
    s: &'static UiStrings,
    cx: &mut Cx<HacAppState>,
    layer: &mut Vec<El>,
) -> El {
    let t = &theme.tokens;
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

    let header = embedded_subheader(
        theme,
        s.rules_title,
        Some(&subtitle),
        vec![
            prism_pill_button(
                theme,
                "routing-open-rulesets",
                rulesets_btn_label,
                Some(HacGlyph::RuleSets),
                PrismButtonVariant::Secondary,
                PrismButtonSize::Sm,
                false,
                |st: &mut HacAppState| st.open_rule_sets_dialog(),
            ),
            prism_top_icon_button(
                theme,
                "routing-update-rulesets",
                HacGlyph::Sync,
                s.update_rulesets,
                false,
                false,
                |st: &mut HacAppState| st.dispatch(AppCommand::UpdateAllRuleSets),
            ),
            prism_top_icon_button(
                theme,
                "routing-reset-defaults",
                HacGlyph::Reset,
                s.reset_defaults,
                false,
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
            prism_pill_button(
                theme,
                "routing-add-rule",
                s.add_rule,
                Some(HacGlyph::Add),
                PrismButtonVariant::Primary,
                PrismButtonSize::Sm,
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
        ],
    );

    // Routing profile selector card (1:1 Electron `RoutingPage` card w/ unified `prism_select`)
    let mut profile_options: Vec<PrismSelectOption> = if state.routing_profiles.is_empty() {
        vec![PrismSelectOption::new("default", s.routing_profile_default)]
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
                PrismSelectOption::new(p.id, label)
            })
            .collect()
    };
    if !profile_options.iter().any(|o| o.value == active_pid) {
        profile_options.insert(
            0,
            PrismSelectOption::new(active_pid.clone(), s.routing_profile_default),
        );
    }

    let profile_select = el().w(210.0).child(prism_select(
        theme,
        "routing-profile-select",
        s.routing_profile_label,
        &profile_options,
        active_pid.as_str(),
        state.is_popover_open("routing-profile-select"),
        false,
        Placement::BottomEnd,
        |st: &mut HacAppState| st.toggle_popover("routing-profile-select"),
        |st: &mut HacAppState, id: &str| {
            st.dispatch(AppCommand::SelectRoutingProfile(id.to_string()));
        },
        |st: &mut HacAppState| st.close_popover(),
        layer,
    ));

    let profile_card = prism_grouped_card(
        theme,
        false,
        vec![
            row()
                .w_full()
                .flex_wrap()
                .px(18.0)
                .py(12.0)
                .center_y()
                .justify_between()
                .gap(10.0)
                .child(
                    row()
                        .center_y()
                        .gap(10.0)
                        .child(
                            el().size(30.0, 30.0)
                                .radius(9.0)
                                .continuous_corners()
                                .fill(t.primary_soft)
                                .center()
                                .child(hac_icon(HacGlyph::Route, 16.0, t.primary, false)),
                        )
                        .child(
                            text(s.routing_profile_label)
                                .font(theme.ty.row_title_medium)
                                .color(t.text)
                                .single_line(),
                        ),
                )
                .child(profile_select),
        ],
    );

    let body = if filtered_rules.is_empty() {
        let pid_empty = active_pid;
        empty_state(
            theme,
            s.rules_title,
            &subtitle,
            Some(prism_pill_button(
                theme,
                "routing-empty-reset",
                s.reset_defaults,
                Some(HacGlyph::Reset),
                PrismButtonVariant::Primary,
                PrismButtonSize::Md,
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
        let viewport_h = (cx.window_height() - 260.0).clamp(320.0, 900.0);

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
                    .growth(GrowthSpec::default())
                    .virtual_rows(
                        count,
                        58.0,
                        move |_st: &HacAppState, i: usize| {
                            let id = keys_rc.get(i).map(|r| r.id).unwrap_or(i as i64);
                            Cow::Owned(format!("vrule-{id}"))
                        },
                        move |_st: &HacAppState, i: usize| {
                            if i < build_rc.len() {
                                col()
                                    .w_full()
                                    .child(build_rule_row(&build_rc, i, &theme_owned, s))
                                    .child(hairline_divider_inset(&theme_owned, 16.0, 16.0))
                            } else {
                                el().h(58.0)
                            }
                        },
                    ),
            );
        prism_grouped_card(theme, false, vec![list])
    } else {
        let mut children = Vec::with_capacity(filtered_rules.len() * 2);
        for idx in 0..filtered_rules.len() {
            if idx > 0 {
                children.push(hairline_divider_inset(theme, 16.0, 16.0));
            }
            children.push(build_rule_row(&filtered_rules, idx, theme, s));
        }
        prism_grouped_card(theme, false, children)
    };

    col()
        .w_full()
        .gap(14.0)
        .child(header)
        .child(profile_card)
        .child(body)
}
