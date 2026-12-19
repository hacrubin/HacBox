//! Policy Groups screen: configured & runtime policy groups (`Selector`, `URLTest`,
//! `Fallback`, `LoadBalance`), interactive member selection pills with live latency readouts,
//! group URL-test triggers, CRUD modals, and default template seeding.

use std::collections::{BTreeMap, HashSet};

use hacbox_core_client::{OutboundGroupSnapshot, PolicyGroup};
use hacbox_ui::{
    HacTheme, StatusTone, UiStrings, chip_row, empty_state, format_latency_ms, hairline_divider,
    latency_colors, page_header, pill_button, prism_card, status_badge, status_dot,
};
use rune::{Cursor, Cx, El, col, row, text};
use rune_kit::ButtonVariant;

use super::compact_button;
use crate::app_state::{ConfirmDialogState, HacAppState, PolicyGroupDraft};
use crate::commands::AppCommand;

fn group_type_label<'a>(group_type: &'a str, s: &'static UiStrings) -> &'a str {
    match group_type.trim().to_ascii_lowercase().as_str() {
        "selector" | "select" => s.policy_group_selector,
        "urltest" | "url-test" => s.policy_group_urltest,
        "fallback" => s.policy_group_fallback,
        "load-balance" | "loadbalance" => s.policy_group_load_balance,
        _ => group_type,
    }
}

fn group_type_tone(group_type: &str) -> StatusTone {
    match group_type.trim().to_ascii_lowercase().as_str() {
        "selector" | "select" => StatusTone::Accent,
        "urltest" | "url-test" => StatusTone::Success,
        "fallback" => StatusTone::Warning,
        "load-balance" | "loadbalance" => StatusTone::Info,
        _ => StatusTone::Neutral,
    }
}

struct MemberPillSpec<'a> {
    group_tag: &'a str,
    member_tag: &'a str,
    sub_group_id: i64,
    active: bool,
    selectable: bool,
    delay_ms: Option<i64>,
}

fn member_pill(theme: &HacTheme, s: &'static UiStrings, spec: &MemberPillSpec<'_>) -> El {
    let t = &theme.tokens;
    let active = spec.active;
    let fg = if active { t.primary } else { t.text };
    let bg = if active { t.primary_soft } else { t.block };
    let border = if active {
        t.primary_border
    } else {
        t.card_border
    };

    let mut pill = row()
        .key(format!("pg-member-{}-{}", spec.group_tag, spec.member_tag))
        .px(10.0)
        .py(6.0)
        .gap(6.0)
        .center_y()
        .radius(t.radii.control)
        .fill(bg)
        .border(if active { 1.3 } else { 1.0 }, border)
        .child(status_dot(
            if active { t.primary } else { t.text_faint },
            6.0,
        ))
        .child(
            text(spec.member_tag.to_string())
                .font(if active {
                    theme.kit.ty.small_medium
                } else {
                    theme.kit.ty.small
                })
                .color(fg)
                .single_line(),
        );

    if let Some(ms) = spec.delay_ms {
        let (lat_fg, _) = latency_colors(t, ms);
        pill = pill.child(
            text(format_latency_ms(ms, s.timeout))
                .font(theme.kit.ty.mono)
                .color(lat_fg)
                .single_line(),
        );
    }

    if spec.selectable {
        let g_tag = spec.group_tag.to_string();
        let m_tag = spec.member_tag.to_string();
        let sub_group_id = spec.sub_group_id;
        pill = pill
            .role("button")
            .a11y_selected(active)
            .focusable(true)
            .cursor(Cursor::Pointer)
            .hover_fill(if active { t.primary_soft } else { t.hover })
            .on_press(move |st: &mut HacAppState| {
                st.dispatch(AppCommand::SelectGroupMember {
                    group_tag: g_tag.clone(),
                    target_tag: m_tag.clone(),
                    sub_group_id,
                });
            });
    }

    pill
}

fn build_policy_group_card(
    state: &HacAppState,
    theme: &HacTheme,
    s: &'static UiStrings,
    cfg: Option<&PolicyGroup>,
    runtime: Option<&OutboundGroupSnapshot>,
) -> El {
    let t = &theme.tokens;
    let tag = cfg
        .map(|g| g.tag.as_str())
        .or_else(|| runtime.map(|r| r.tag.as_str()))
        .unwrap_or("Group");
    let group_type = cfg
        .map(|g| g.group_type.as_str())
        .filter(|gt| !gt.trim().is_empty())
        .or_else(|| runtime.map(|r| r.group_type.as_str()))
        .unwrap_or("selector");
    let selected = runtime
        .map(|r| r.selected.as_str())
        .filter(|sel| !sel.trim().is_empty())
        .or_else(|| cfg.map(|g| g.selected.as_str()))
        .unwrap_or("");
    let resolved = runtime
        .map(|r| r.resolved.as_str())
        .filter(|res| !res.trim().is_empty())
        .unwrap_or(selected);
    let selectable = runtime.map(|r| r.selectable).unwrap_or_else(|| {
        matches!(
            group_type.trim().to_ascii_lowercase().as_str(),
            "selector" | "select" | "fallback"
        )
    });
    let sub_group_id = cfg.and_then(|g| g.origin_group_id).unwrap_or(0);
    let testing = state.testing_groups.contains(tag);

    let mut header_left = row()
        .grow(1.0)
        .shrink()
        .min_w(0.0)
        .center_y()
        .flex_wrap()
        .gap(8.0)
        .child(
            text(tag.to_string())
                .font(theme.kit.ty.body_medium)
                .color(t.text)
                .single_line(),
        )
        .child(status_badge(
            theme,
            group_type_label(group_type, s),
            group_type_tone(group_type),
        ));

    if !resolved.is_empty() {
        header_left = header_left.child(status_badge(
            theme,
            format!("→ {resolved}"),
            StatusTone::Neutral,
        ));
    }
    if let Some(rt) = runtime
        && rt.delay_ms > 0
    {
        header_left = header_left.child(status_badge(
            theme,
            format_latency_ms(rt.delay_ms, s.timeout),
            StatusTone::Success,
        ));
    }

    let tag_for_test = tag.to_string();
    let mut actions = row().center_y().gap(6.0).child(compact_button(
        theme,
        format!("pg-test-{tag}"),
        if testing { s.testing } else { s.test_latency },
        ButtonVariant::Neutral,
        testing,
        move |st: &mut HacAppState| {
            st.testing_groups.insert(tag_for_test.clone());
            st.dispatch(AppCommand::TestPolicyGroup {
                group_tag: tag_for_test.clone(),
                timeout_ms: 5_000,
            });
        },
    ));

    if let Some(pg) = cfg {
        let draft = PolicyGroupDraft {
            id: pg.id,
            tag: pg.tag.clone(),
            group_type: pg.group_type.clone(),
            include_all_nodes: pg.include_all_nodes,
            include_regex: pg.include_regex.clone(),
            exclude_regex: pg.exclude_regex.clone(),
            url: pg.url.clone(),
            interval_sec: pg.interval_sec,
            tolerance_ms: pg.tolerance_ms,
            member_refs: pg.member_refs.clone(),
        };
        let pg_id = pg.id;
        let pg_tag = pg.tag.clone();

        actions = actions
            .child(compact_button(
                theme,
                format!("pg-edit-{pg_id}"),
                s.edit,
                ButtonVariant::Ghost,
                false,
                move |st: &mut HacAppState| {
                    st.open_policy_group_editor(draft.clone());
                },
            ))
            .child(compact_button(
                theme,
                format!("pg-del-{pg_id}"),
                s.delete,
                ButtonVariant::GhostMuted,
                false,
                move |st: &mut HacAppState| {
                    st.open_confirm(ConfirmDialogState {
                        title: s.delete.to_string(),
                        description: pg_tag.clone(),
                        confirm_label: s.delete.to_string(),
                        destructive: true,
                        on_confirm: AppCommand::DeletePolicyGroup(pg_id),
                    });
                },
            ));
    }

    let members: Vec<String> = if let Some(rt) = runtime
        && !rt.all.is_empty()
    {
        rt.all.clone()
    } else if let Some(pg) = cfg {
        pg.member_refs.clone()
    } else {
        Vec::new()
    };

    let delays = runtime.and_then(|r| r.delays.as_ref());

    let members_el = if members.is_empty() {
        let hint = if cfg.is_some_and(|g| g.include_all_nodes) {
            s.nodes_count(state.profiles.len())
        } else {
            s.policy_group_empty.to_string()
        };
        text(hint)
            .font(theme.kit.ty.small)
            .color(t.text_muted)
            .single_line()
    } else {
        let pills: Vec<El> = members
            .iter()
            .map(|m| {
                let is_sel = !selected.is_empty() && m == selected;
                let ms = delays.and_then(|map| map.get(m).copied());
                member_pill(
                    theme,
                    s,
                    &MemberPillSpec {
                        group_tag: tag,
                        member_tag: m,
                        sub_group_id,
                        active: is_sel,
                        selectable,
                        delay_ms: ms,
                    },
                )
            })
            .collect();
        chip_row(pills)
    };

    prism_card(
        theme,
        vec![
            row()
                .w_full()
                .center_y()
                .justify_between()
                .gap(10.0)
                .child(header_left)
                .child(actions),
            hairline_divider(theme),
            members_el,
        ],
    )
}

pub fn view_policy_groups(
    state: &HacAppState,
    theme: &HacTheme,
    s: &'static UiStrings,
    _cx: &mut Cx<HacAppState>,
    _layer: &mut Vec<El>,
) -> El {
    let runtime_by_tag: BTreeMap<&str, &OutboundGroupSnapshot> = state
        .runtime_groups
        .iter()
        .map(|rg| (rg.tag.as_str(), rg))
        .collect();

    let mut configured: Vec<&PolicyGroup> = state.policy_groups.iter().collect();
    configured.sort_by_key(|g| (g.order_index, g.id));

    let mut seen_tags: HashSet<&str> = HashSet::new();
    let mut cards: Vec<El> = Vec::new();

    for pg in &configured {
        seen_tags.insert(pg.tag.as_str());
        let rt = runtime_by_tag.get(pg.tag.as_str()).copied();
        cards.push(build_policy_group_card(state, theme, s, Some(pg), rt));
    }

    // Include runtime-only groups (e.g. imported from Clash/sing-box full subscriptions).
    for rg in &state.runtime_groups {
        if !seen_tags.contains(rg.tag.as_str()) {
            cards.push(build_policy_group_card(state, theme, s, None, Some(rg)));
        }
    }

    let subtitle = s.groups_summary(cards.len(), state.profiles.len());
    let lang_for_defaults = state.settings.language.clone();

    let header = page_header(
        theme,
        s.policy_groups_title,
        Some(&subtitle),
        vec![
            pill_button(
                theme,
                "pg-add-group",
                s.policy_group_add,
                true,
                false,
                |st: &mut HacAppState| {
                    st.open_policy_group_editor(PolicyGroupDraft {
                        group_type: "selector".to_string(),
                        include_all_nodes: true,
                        url: "https://www.gstatic.com/generate_204".to_string(),
                        interval_sec: 300,
                        tolerance_ms: 50,
                        ..Default::default()
                    });
                },
            ),
            pill_button(
                theme,
                "pg-apply-defaults",
                s.policy_group_auto_best,
                false,
                false,
                move |st: &mut HacAppState| {
                    st.dispatch(AppCommand::ApplyDefaultPolicyGroups {
                        language: lang_for_defaults.clone(),
                    });
                },
            ),
            compact_button(
                theme,
                "pg-refresh",
                s.refresh,
                ButtonVariant::Ghost,
                false,
                |st: &mut HacAppState| st.dispatch(AppCommand::RefreshPolicyGroups),
            ),
        ],
    );

    let body = if cards.is_empty() {
        let lang_empty = state.settings.language.clone();
        empty_state(
            theme,
            s.policy_groups_title,
            s.policy_group_empty,
            Some(pill_button(
                theme,
                "pg-empty-apply-defaults",
                s.policy_group_auto_best,
                true,
                false,
                move |st: &mut HacAppState| {
                    st.dispatch(AppCommand::ApplyDefaultPolicyGroups {
                        language: lang_empty.clone(),
                    });
                },
            )),
        )
    } else {
        col().w_full().gap(12.0).children(cards)
    };

    col().w_full().gap(14.0).child(header).child(body)
}
