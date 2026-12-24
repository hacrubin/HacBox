//! Routing screen: 1:1 Electron `RoutingPage.tsx` rebuild featuring:
//! - Pure-typography embedded header (suppressing duplicate title when narrow pushed)
//! - Policy-Mode `配置覆写` button, `规则集管理`, conditional `恢复默认` (hidden
//!   when active routing profile is owned by a full subscription), and primary `+ 新建规则`
//! - Routing Profile card (`radius: 22`) with `当前订阅绑定` soft-primary pill, unified
//!   `prism_select` switcher, and circular `Tune` button opening `ManageRoutingProfiles` modal
//! - Responsive 2-column fluid `radius: 22` rule cards (`>= 840pt` detail pane) with lossless
//!   `RoutingRuleDraft::from_rule`, `process_path_regexes` summary, Tailscale/`[CHAIN]`/PolicyGroup
//!   outbound display, `prism_switch`, priority arrows, edit & delete, plus O(visible) virtualization >60.

use std::borrow::Cow;
use std::rc::Rc;

use hacbox_core_client::{RoutingProfile, RoutingRule};
use hacbox_ui::{
    HacGlyph, HacTheme, PRISM_TOOLS_SPLIT_BREAKPOINT, Placement, PrismButtonSize,
    PrismButtonVariant, PrismMenuItem, StatusTone, UiStrings, empty_state, hac_icon,
    hairline_divider_inset, prism_grouped_card, prism_pill_button, prism_popover_menu,
    prism_sticky_page_for, prism_switch, prism_top_icon_button, prism_top_scroll_fade_for,
    tiny_tag_pill,
};
use rune::{Cursor, Cx, El, GrowthSpec, ScrollSpec, col, el, row, text};

use super::{embedded_subheader, micro_icon_button};
use crate::app_state::{ConfirmDialogState, HacAppState, OverridesDraft, RoutingRuleDraft};
use crate::commands::AppCommand;

fn routing_profile_id_matches(a: &str, b: &str) -> bool {
    let a = a.trim();
    let b = b.trim();
    a == b || (a.eq_ignore_ascii_case("default") && b.eq_ignore_ascii_case("default"))
}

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

fn active_routing_profile_id(state: &HacAppState) -> String {
    let raw = state
        .settings
        .active_routing_profile_id
        .as_deref()
        .map(str::trim)
        .filter(|id| !id.is_empty())
        .unwrap_or("default");

    if state.routing_profiles.is_empty() {
        return raw.to_string();
    }

    if let Some(found) = state
        .routing_profiles
        .iter()
        .find(|p| routing_profile_id_matches(&p.id, raw))
    {
        return found.id.trim().to_string();
    }

    // Stale/dangling active_routing_profile_id: resolve to existing default profile if present,
    // otherwise the first profile by order_index, never synthesizing a duplicate fallback entry.
    if let Some(default_rp) = state
        .routing_profiles
        .iter()
        .find(|p| p.id.trim().eq_ignore_ascii_case("default"))
    {
        return default_rp.id.trim().to_string();
    }

    state
        .routing_profiles
        .iter()
        .min_by_key(|p| (p.order_index, p.id.as_str()))
        .map(|p| p.id.trim().to_string())
        .unwrap_or_else(|| "default".to_string())
}

fn build_routing_profile_entries(state: &HacAppState, s: &UiStrings) -> Vec<(String, String)> {
    if state.routing_profiles.is_empty() {
        return vec![("default".to_string(), s.routing_profile_default.to_string())];
    }

    let mut sorted = state.routing_profiles.clone();
    sorted.sort_by_key(|p| (p.order_index, p.id.clone()));

    let mut entries: Vec<(String, String)> = Vec::with_capacity(sorted.len());
    for p in sorted {
        let id = p.id.trim();
        let canonical_id = if id.is_empty() { "default" } else { id };
        if entries
            .iter()
            .any(|(existing_id, _)| routing_profile_id_matches(existing_id, canonical_id))
        {
            continue;
        }
        let label = display_routing_profile_name(&p, s);
        entries.push((canonical_id.to_string(), label));
    }
    if entries.is_empty() {
        entries.push(("default".to_string(), s.routing_profile_default.to_string()));
    }
    entries
}

fn outbound_display(
    state: &HacAppState,
    outbound: &str,
    s: &'static UiStrings,
) -> (String, StatusTone) {
    let trimmed = outbound.trim();
    match trimmed.to_ascii_uppercase().as_str() {
        "DIRECT" => (s.outbound_direct.to_string(), StatusTone::Success),
        "PROXY" => (s.outbound_proxy.to_string(), StatusTone::Accent),
        "BLOCK" | "REJECT" => (s.outbound_block.to_string(), StatusTone::Danger),
        "TAILSCALE" => ("Tailscale".to_string(), StatusTone::Info),
        _ => {
            if let Some(id_str) = trimmed.strip_prefix("node:")
                && let Ok(pid) = id_str.parse::<i64>()
                && let Some(p) = state.profiles.iter().find(|p| p.id == pid)
            {
                return (format!("[CHAIN] {}", p.name), StatusTone::Accent);
            }
            (trimmed.to_string(), StatusTone::Info)
        }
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
    push_part("regex", &r.process_path_regexes);
    if !r.network.trim().is_empty() {
        parts.push(format!("net: {}", r.network.trim().to_ascii_uppercase()));
    }

    if parts.is_empty() {
        "*".to_string()
    } else {
        parts.join(", ")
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
        st.dispatch(AppCommand::SwapRoutingRules(Box::new(a), Box::new(b)));
    }
}

fn build_rule_card(
    state: &HacAppState,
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
    let (out_label, out_tone) = outbound_display(state, &rule.outbound, s);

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
    let draft_for_edit = RoutingRuleDraft::from_rule(rule);
    let del_desc = display_name.clone();

    let header_left = row()
        .grow(1.0)
        .shrink()
        .min_w(0.0)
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
                .truncate(),
        )
        .child(tiny_tag_pill(
            theme,
            out_label,
            Some(out_tone.accent_color(theme)),
        ));

    let actions = row()
        .center_y()
        .gap(4.0)
        .child(micro_icon_button(
            theme,
            format!("rule-up-{rid}"),
            HacGlyph::ArrowUp,
            s.chain_move_up,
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
            s.chain_move_down,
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
        ))
        .child(el().pl(2.0).child(toggle));

    let mut card = col()
        .key(format!("routing-rule-card-{rid}"))
        .w_full()
        .px(16.0)
        .py(14.0)
        .gap(8.0)
        .radius(22.0)
        .continuous_corners()
        .fill(t.card)
        .border(1.0, t.card_border)
        .child(
            row()
                .w_full()
                .center_y()
                .justify_between()
                .gap(8.0)
                .child(header_left)
                .child(actions),
        )
        .child(
            text(matcher_summary)
                .font(theme.ty.mono_sm)
                .color(if enabled { t.text_muted } else { t.text_faint })
                .truncate(),
        );

    if !enabled {
        card = card.opacity(0.62);
    }
    card
}

fn build_virtual_rule_row(
    state: &HacAppState,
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
    let (out_label, out_tone) = outbound_display(state, &rule.outbound, s);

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

    let draft_for_edit = RoutingRuleDraft::from_rule(rule);
    let del_desc = display_name.clone();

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
        .child(
            col()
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
                                .truncate(),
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
                        .truncate(),
                ),
        )
        .child(
            row()
                .center_y()
                .gap(2.0)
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
                )),
        )
}

pub fn view_routing(
    state: &HacAppState,
    theme: &HacTheme,
    s: &'static UiStrings,
    cx: &mut Cx<HacAppState>,
    layer: &mut Vec<El>,
) -> El {
    let is_gpu = cx.renderer_kind().is_gpu();
    let t = &theme.tokens;
    let active_pid = active_routing_profile_id(state);
    let policy_mode = state.settings.policy_groups_enabled.unwrap_or(false);

    let active_rp_is_sub_owned = state
        .routing_profiles
        .iter()
        .find(|p| routing_profile_id_matches(&p.id, &active_pid))
        .and_then(|p| p.origin_group_id)
        .is_some_and(|gid| gid > 0);

    let active_group_id = state.active_outbound_group_id();
    let is_bound_to_active_sub = state
        .groups
        .iter()
        .find(|g| g.id == active_group_id)
        .and_then(|g| g.routing_profile_id.as_deref())
        .is_some_and(|rp_id| routing_profile_id_matches(rp_id, &active_pid));

    let mut filtered_rules: Vec<RoutingRule> = state
        .rules
        .iter()
        .filter(|r| {
            if state.routing_profiles.is_empty() {
                return true;
            }
            match r.profile_id.as_deref().map(str::trim) {
                None | Some("") => active_pid.eq_ignore_ascii_case("default"),
                Some(pid) => routing_profile_id_matches(pid, &active_pid),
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

    let mut header_actions = Vec::new();
    if policy_mode {
        header_actions.push(prism_pill_button(
            theme,
            "routing-open-overrides",
            s.profile_overrides_btn,
            Some(HacGlyph::Tune),
            PrismButtonVariant::Secondary,
            PrismButtonSize::Sm,
            false,
            |st: &mut HacAppState| {
                let raw = st.settings.override_json.clone().unwrap_or_default();
                st.open_overrides_editor(OverridesDraft::from_raw_json(&raw));
            },
        ));
    }
    header_actions.push(prism_pill_button(
        theme,
        "routing-open-rulesets",
        rulesets_btn_label,
        Some(HacGlyph::RuleSets),
        PrismButtonVariant::Secondary,
        PrismButtonSize::Sm,
        false,
        |st: &mut HacAppState| st.open_rule_sets_dialog(),
    ));
    if !active_rp_is_sub_owned {
        header_actions.push(prism_top_icon_button(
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
        ));
    }
    header_actions.push(prism_pill_button(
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
    ));

    let vp_w = cx.window_width();
    let is_narrow_pushed = state.is_standalone_subpage()
        || (state.stage_width(vp_w) < PRISM_TOOLS_SPLIT_BREAKPOINT && state.tools_narrow_pushed);

    let header = if is_narrow_pushed {
        row()
            .w_full()
            .flex_wrap()
            .center_y()
            .justify_between()
            .gap(8.0)
            .child(
                text(subtitle.clone())
                    .font(theme.ty.caption)
                    .color(t.text_muted)
                    .single_line(),
            )
            .child(
                row()
                    .center_y()
                    .flex_wrap()
                    .gap(8.0)
                    .children(header_actions),
            )
    } else {
        embedded_subheader(theme, s.rules_title, Some(&subtitle), header_actions)
    };

    // Routing profile bar (`radius: 22`) with bound badge + compact right-aligned Prism switcher +
    // circular `Tune` Manage Profiles button (1:1 Electron `RoutingPage.tsx` inline switcher).
    let profile_entries = build_routing_profile_entries(state, s);

    let active_profile_label = profile_entries
        .iter()
        .find(|(id, _)| routing_profile_id_matches(id, &active_pid))
        .map(|(_, lbl)| lbl.clone())
        .unwrap_or_else(|| s.routing_profile_default.to_string());
    let profile_menu_open = state.is_popover_open("routing-profile-select");

    if profile_menu_open {
        let menu_items: Vec<PrismMenuItem<HacAppState>> = profile_entries
            .iter()
            .enumerate()
            .map(|(idx, (id, label))| {
                let target_id = id.clone();
                PrismMenuItem::new(
                    format!("routing-profile-select-opt-{idx}"),
                    label.clone(),
                    move |st: &mut HacAppState| {
                        st.dispatch(AppCommand::SelectRoutingProfile(target_id.clone()));
                    },
                )
                .selected(routing_profile_id_matches(id, &active_pid))
            })
            .collect();
        prism_popover_menu(
            theme,
            "routing-profile-select",
            true,
            Placement::BottomEnd,
            menu_items,
            |st: &mut HacAppState| st.close_popover(),
            layer,
        );
    }

    let profile_select = row()
        .key("routing-profile-select")
        .role("combobox")
        .label(s.routing_profile_label)
        .focusable(true)
        .cursor(Cursor::Pointer)
        .h(34.0)
        .px(13.0)
        .max_w(220.0)
        .center_y()
        .gap(6.0)
        .radius(t.radii.pill)
        .fill(if profile_menu_open {
            t.primary_soft
        } else {
            t.block
        })
        .hover_fill(t.hover)
        .press_fill(t.pressed)
        .on_press(|st: &mut HacAppState| st.toggle_popover("routing-profile-select"))
        .child(
            text(active_profile_label)
                .font(theme.ty.caption_medium)
                .color(if profile_menu_open { t.primary } else { t.text })
                .truncate(),
        )
        .child(hac_icon(
            HacGlyph::ChevronDown,
            13.0,
            if profile_menu_open {
                t.primary
            } else {
                t.text_muted
            },
            false,
        ));

    let manage_profiles_btn = prism_top_icon_button(
        theme,
        "routing-manage-profiles",
        HacGlyph::Tune,
        s.routing_manage_profiles,
        false,
        false,
        |st: &mut HacAppState| st.open_routing_profiles_manager(),
    );

    let mut profile_left = row()
        .grow(1.0)
        .shrink()
        .min_w(0.0)
        .center_y()
        .flex_wrap()
        .gap(8.0)
        .child(hac_icon(HacGlyph::Route, 17.0, t.primary, false))
        .child(
            text(s.routing_profile_label)
                .font(theme.ty.row_title_medium)
                .color(t.text)
                .single_line(),
        );
    if is_bound_to_active_sub {
        profile_left = profile_left.child(tiny_tag_pill(
            theme,
            s.routing_bound_sub_badge,
            Some(t.primary),
        ));
    }

    let profile_card = row()
        .w_full()
        .px(18.0)
        .py(11.0)
        .center_y()
        .justify_between()
        .gap(12.0)
        .radius(22.0)
        .continuous_corners()
        .fill(t.card)
        .border(1.0, t.card_border)
        .child(profile_left)
        .child(
            row()
                .shrink_by(0.0)
                .center_y()
                .gap(8.0)
                .child(profile_select)
                .child(manage_profiles_btn),
        );

    let detail_w = state.detail_pane_width(vp_w);
    let body = if filtered_rules.is_empty() {
        let pid_empty = active_pid;
        empty_state(
            theme,
            s.rules_title,
            &subtitle,
            (!active_rp_is_sub_owned).then(|| {
                prism_pill_button(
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
                )
            }),
        )
    } else if filtered_rules.len() > 60 {
        let count = filtered_rules.len();
        let rules_rc = Rc::new(filtered_rules);
        let keys_rc = Rc::clone(&rules_rc);
        let build_rc = Rc::clone(&rules_rc);
        let theme_owned = theme.clone();

        let list = col()
            .key("routing-virtual-viewport")
            .w_full()
            .grow(1.0)
            .shrink()
            .min_h(0.0)
            .scroll(ScrollSpec {
                stick_bottom: false,
            })
            .scroll_fade(prism_top_scroll_fade_for(is_gpu))
            .child(
                col()
                    .key("routing-virtual-rows")
                    .w_full()
                    .pb(20.0)
                    .growth(GrowthSpec::default())
                    .virtual_rows(
                        count,
                        58.0,
                        move |_st: &HacAppState, i: usize| {
                            let id = keys_rc.get(i).map(|r| r.id).unwrap_or(i as i64);
                            Cow::Owned(format!("vrule-{id}"))
                        },
                        move |st: &HacAppState, i: usize| {
                            if i < build_rc.len() {
                                col()
                                    .w_full()
                                    .child(build_virtual_rule_row(
                                        st,
                                        &build_rc,
                                        i,
                                        &theme_owned,
                                        s,
                                    ))
                                    .child(hairline_divider_inset(&theme_owned, 16.0, 16.0))
                            } else {
                                el().h(58.0)
                            }
                        },
                    ),
            );
        return col()
            .key("page-routing")
            .w_full()
            .h_full()
            .min_h(0.0)
            .gap(12.0)
            .child(header)
            .child(profile_card)
            .child(
                col().w_full().grow(1.0).shrink().min_h(0.0).pb(16.0).child(
                    prism_grouped_card(theme, false, vec![list])
                        .h_full()
                        .min_h(0.0),
                ),
            );
    } else {
        let two_cols = detail_w >= 840.0 && filtered_rules.len() > 1;
        let cards: Vec<El> = (0..filtered_rules.len())
            .map(|idx| build_rule_card(state, &filtered_rules, idx, theme, s))
            .collect();

        if two_cols {
            let mut rows = Vec::new();
            let mut iter = cards.into_iter();
            while let Some(first) = iter.next() {
                if let Some(second) = iter.next() {
                    rows.push(
                        row()
                            .w_full()
                            .gap(12.0)
                            .items_start()
                            .child(el().grow(1.0).shrink().min_w(0.0).child(first))
                            .child(el().grow(1.0).shrink().min_w(0.0).child(second)),
                    );
                } else {
                    rows.push(
                        row()
                            .w_full()
                            .gap(12.0)
                            .items_start()
                            .child(el().grow(1.0).shrink().min_w(0.0).child(first))
                            .child(el().grow(1.0).shrink().min_w(0.0)),
                    );
                }
            }
            col().w_full().gap(12.0).children(rows)
        } else {
            col().w_full().gap(12.0).children(cards)
        }
    };

    col()
        .key("page-routing")
        .w_full()
        .h_full()
        .min_h(0.0)
        .child(prism_sticky_page_for(
            Some(header),
            Some(profile_card),
            "routing-rules-scroll",
            body,
            is_gpu,
        ))
}

#[cfg(test)]
mod tests {
    use std::sync::mpsc;

    use hacbox_core_client::RoutingProfile;
    use hacbox_ui::{PaletteId, ResolvedAppearance, ResolvedLocale, strings_for};
    use rune::{Env, Runtime};

    use super::*;
    use crate::app_state::LaunchOptions;
    use crate::commands::CommandBus;

    fn make_state() -> HacAppState {
        let (tx, _rx) = mpsc::channel();
        HacAppState::new(
            CommandBus::new(tx),
            LaunchOptions::default(),
            "0.3.0".to_string(),
            "/tmp/hacbox".to_string(),
        )
    }

    #[test]
    fn routing_profile_entries_deduplicate_and_localize_default() {
        let zh = strings_for(ResolvedLocale::ZhCn);
        let en = strings_for(ResolvedLocale::En);

        let mut st = make_state();
        st.routing_profiles = vec![RoutingProfile {
            id: "default".to_string(),
            name: "Default".to_string(),
            default_outbound: "proxy".to_string(),
            order_index: 0,
            origin_group_id: None,
        }];

        // Exact "default", uppercase "DEFAULT", stale deleted id, or None must NEVER produce
        // duplicate ("默认方案" + "Default") entries.
        for active in [
            Some("default".to_string()),
            Some("DEFAULT".to_string()),
            Some("deleted-profile-id".to_string()),
            None,
        ] {
            st.settings.active_routing_profile_id = active;
            assert_eq!(active_routing_profile_id(&st), "default");
            let entries_zh = build_routing_profile_entries(&st, zh);
            assert_eq!(
                entries_zh,
                vec![(
                    "default".to_string(),
                    zh.routing_profile_default.to_string()
                )]
            );
            let entries_en = build_routing_profile_entries(&st, en);
            assert_eq!(
                entries_en,
                vec![(
                    "default".to_string(),
                    en.routing_profile_default.to_string()
                )]
            );
        }

        // Custom name on default profile is preserved verbatim; second profile appears after it.
        st.routing_profiles[0].name = "主力分流".to_string();
        st.routing_profiles.push(RoutingProfile {
            id: "work".to_string(),
            name: "Work".to_string(),
            default_outbound: "direct".to_string(),
            order_index: 1,
            origin_group_id: None,
        });
        let entries = build_routing_profile_entries(&st, zh);
        assert_eq!(
            entries,
            vec![
                ("default".to_string(), "主力分流".to_string()),
                ("work".to_string(), "Work".to_string()),
            ]
        );
    }

    #[test]
    fn routing_header_omits_redundant_update_rulesets_button() {
        let mut st = make_state();
        st.routing_profiles = vec![RoutingProfile {
            id: "default".to_string(),
            name: "Default".to_string(),
            default_outbound: "proxy".to_string(),
            order_index: 0,
            origin_group_id: None,
        }];

        fn routing_view(s: &HacAppState, cx: &mut Cx<HacAppState>) -> El {
            let theme = HacTheme::from_resolved(ResolvedAppearance::Light, PaletteId::Blue);
            let mut layer = Vec::new();
            let ui = view_routing(s, &theme, s.strings(), cx, &mut layer);
            rune_kit::root(col().w_full().h_full().child(ui), layer)
        }

        let mut rt = Runtime::new(st, routing_view, (1120.0, 740.0), Env::new(false, 1.0));
        rt.frame(0.0);
        assert!(rt.find("page-routing").is_some());
        assert!(rt.find("routing-rules-scroll").is_some());
        assert!(rt.find("routing-update-rulesets").is_none());
        assert!(rt.find("routing-open-rulesets").is_some());
        assert!(rt.find("routing-reset-defaults").is_some());
        assert!(rt.find("routing-add-rule").is_some());

        // >60 rules virtualized branch must keep the same `"page-routing"` root key.
        rt.update(|s, _| {
            s.rules = (1..=65)
                .map(|id| RoutingRule {
                    id,
                    profile_id: Some("default".to_string()),
                    name: format!("Rule {id}"),
                    outbound: "PROXY".to_string(),
                    enabled: true,
                    order_index: id,
                    ..Default::default()
                })
                .collect();
        });
        rt.frame(0.016);
        assert!(rt.find("page-routing").is_some());
        assert!(rt.find("routing-virtual-viewport").is_some());
    }
}
