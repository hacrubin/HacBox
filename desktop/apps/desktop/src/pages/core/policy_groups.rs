//! Policy Groups screen: 1:1 Electron `PolicyGroupsPanel` rebuild with `prism_grouped_card`
//! containers, typed SVG glyphs, multi-color country flags on inferred member nodes,
//! selectable squircle member chips with tabular latency readouts, group URL-test triggers,
//! CRUD modals, and default template seeding.

use std::collections::{BTreeMap, HashSet};

use hacbox_core_client::{OutboundGroupSnapshot, PolicyGroup};
use hacbox_ui::{
    HacGlyph, HacTheme, PrismButtonSize, PrismButtonVariant, SegmentOption, StatusTone, UiStrings,
    chip_row, country_flag_svg, empty_state, format_latency_ms, hac_icon, hairline_divider_inset,
    infer_country_code_from_node_name, latency_colors, prism_grouped_card, prism_pill_button,
    prism_segmented_control, prism_toolbar, prism_top_icon_button, status_dot, tiny_tag_pill,
};
use rune::{Cursor, Cx, El, col, row, text};

use super::micro_icon_button;
use crate::app_state::{ConfirmDialogState, HacAppState, NavPage, PolicyGroupDraft};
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

struct MemberChipSpec<'a> {
    group_tag: &'a str,
    member_tag: &'a str,
    sub_group_id: i64,
    active: bool,
    selectable: bool,
    delay_ms: Option<i64>,
}

fn member_chip(theme: &HacTheme, s: &'static UiStrings, spec: &MemberChipSpec<'_>) -> El {
    let t = &theme.tokens;
    let active = spec.active;
    let fg = if active { t.primary } else { t.text };
    let bg = if active {
        rune_kit::over(t.primary.alpha(0.11), t.card)
    } else {
        t.block
    };
    let border = if active {
        t.primary_border
    } else {
        t.card_border
    };

    let mut chip = row()
        .key(format!("pg-member-{}-{}", spec.group_tag, spec.member_tag))
        .px(12.0)
        .py(8.0)
        .gap(7.0)
        .center_y()
        .radius(14.0)
        .continuous_corners()
        .fill(bg)
        .border(if active { 1.35 } else { 1.0 }, border)
        .child(status_dot(
            if active { t.primary } else { t.text_faint },
            6.0,
        ));

    if let Some(cc) = infer_country_code_from_node_name(spec.member_tag) {
        chip = chip.child(country_flag_svg(theme, cc, 20.0, 13.0));
    }

    chip = chip.child(
        text(spec.member_tag.to_string())
            .font(if active {
                theme.ty.body_medium
            } else {
                theme.ty.body
            })
            .color(fg)
            .single_line(),
    );

    if let Some(ms) = spec.delay_ms {
        let (lat_fg, _) = latency_colors(t, ms);
        chip = chip.child(
            text(format_latency_ms(ms, s.timeout))
                .font(theme.ty.mono_sm)
                .color(lat_fg)
                .single_line(),
        );
    }

    if spec.selectable {
        let g_tag = spec.group_tag.to_string();
        let m_tag = spec.member_tag.to_string();
        let sub_group_id = spec.sub_group_id;
        chip = chip
            .role("button")
            .label(spec.member_tag.to_string())
            .a11y_selected(active)
            .focusable(true)
            .cursor(Cursor::Pointer)
            .hover_fill(if active { bg } else { t.hover })
            .press_fill(t.pressed)
            .on_press(move |st: &mut HacAppState| {
                st.dispatch(AppCommand::SelectGroupMember {
                    group_tag: g_tag.clone(),
                    target_tag: m_tag.clone(),
                    sub_group_id,
                });
            });
    }

    chip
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
    let tone = group_type_tone(group_type);
    let tone_accent = tone.accent_color(theme);

    let mut header_left = row()
        .grow(1.0)
        .shrink()
        .min_w(0.0)
        .center_y()
        .flex_wrap()
        .gap(8.0)
        .child(status_dot(tone_accent, 7.0))
        .child(
            text(tag.to_string())
                .font(theme.ty.row_title_medium)
                .color(t.text)
                .single_line(),
        )
        .child(tiny_tag_pill(
            theme,
            group_type_label(group_type, s),
            Some(tone_accent),
        ));

    if !resolved.is_empty() {
        header_left = header_left.child(
            row()
                .center_y()
                .gap(4.0)
                .px(8.0)
                .py(3.0)
                .radius(t.radii.badge)
                .fill(t.block)
                .child(hac_icon(HacGlyph::ChevronRight, 11.0, t.text_faint, false))
                .child(
                    text(resolved.to_string())
                        .font(theme.ty.caption_medium)
                        .color(t.text_muted)
                        .single_line(),
                ),
        );
    }
    if let Some(rt) = runtime
        && rt.delay_ms > 0
    {
        let (lat_fg, _) = latency_colors(t, rt.delay_ms);
        header_left = header_left.child(tiny_tag_pill(
            theme,
            format_latency_ms(rt.delay_ms, s.timeout),
            Some(lat_fg),
        ));
    }

    let tag_for_test = tag.to_string();
    let mut actions = row().center_y().gap(4.0).child(micro_icon_button(
        theme,
        format!("pg-test-{tag}"),
        HacGlyph::Bolt,
        if testing { s.testing } else { s.test_latency },
        false,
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
            .child(micro_icon_button(
                theme,
                format!("pg-edit-{pg_id}"),
                HacGlyph::Edit,
                s.edit,
                false,
                false,
                move |st: &mut HacAppState| {
                    st.open_policy_group_editor(draft.clone());
                },
            ))
            .child(micro_icon_button(
                theme,
                format!("pg-del-{pg_id}"),
                HacGlyph::Delete,
                s.delete,
                true,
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
            .font(theme.ty.caption)
            .color(t.text_muted)
            .single_line()
    } else {
        let pills: Vec<El> = members
            .iter()
            .map(|m| {
                let is_sel = !selected.is_empty() && m == selected;
                let ms = delays.and_then(|map| map.get(m).copied());
                member_chip(
                    theme,
                    s,
                    &MemberChipSpec {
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

    prism_grouped_card(
        theme,
        false,
        vec![
            row()
                .w_full()
                .px(18.0)
                .py(14.0)
                .center_y()
                .justify_between()
                .gap(10.0)
                .child(header_left)
                .child(actions),
            hairline_divider_inset(theme, 18.0, 18.0),
            col().w_full().px(18.0).py(14.0).child(members_el),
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
    let t = &theme.tokens;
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

    // Include runtime-only groups (e.g. imported from Clash/sing-box full subscriptions)
    for rg in &state.runtime_groups {
        if !seen_tags.contains(rg.tag.as_str()) {
            cards.push(build_policy_group_card(state, theme, s, None, Some(rg)));
        }
    }

    let summary = s.groups_summary(cards.len(), state.profiles.len());
    let lang_for_defaults = state.settings.language.clone();

    let subtab_switch = prism_segmented_control(
        theme,
        "pg-subtab-seg",
        &[
            SegmentOption::with_glyph(s.nav_proxies, HacGlyph::Proxies),
            SegmentOption::with_glyph(s.nav_policy_groups, HacGlyph::RuleSets),
        ],
        1,
        false,
        |st: &mut HacAppState, idx: usize| {
            st.proxies_subtab = idx;
            st.navigate(if idx == 1 {
                NavPage::PolicyGroups
            } else {
                NavPage::Proxies
            });
        },
    );

    let toolbar = prism_toolbar(
        vec![
            subtab_switch,
            text(summary)
                .font(theme.ty.caption)
                .color(t.text_muted)
                .single_line(),
        ],
        vec![
            prism_top_icon_button(
                theme,
                "pg-refresh",
                HacGlyph::Sync,
                s.refresh,
                false,
                false,
                |st: &mut HacAppState| st.dispatch(AppCommand::RefreshPolicyGroups),
            ),
            prism_pill_button(
                theme,
                "pg-apply-defaults",
                s.policy_group_auto_best,
                Some(HacGlyph::Bolt),
                PrismButtonVariant::Secondary,
                PrismButtonSize::Sm,
                false,
                move |st: &mut HacAppState| {
                    st.dispatch(AppCommand::ApplyDefaultPolicyGroups {
                        language: lang_for_defaults.clone(),
                    });
                },
            ),
            prism_pill_button(
                theme,
                "pg-add-group",
                s.policy_group_add,
                Some(HacGlyph::Add),
                PrismButtonVariant::Primary,
                PrismButtonSize::Sm,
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
        ],
    );

    let body = if cards.is_empty() {
        let lang_empty = state.settings.language.clone();
        empty_state(
            theme,
            s.policy_groups_title,
            s.policy_group_empty,
            Some(prism_pill_button(
                theme,
                "pg-empty-apply-defaults",
                s.policy_group_auto_best,
                Some(HacGlyph::Bolt),
                PrismButtonVariant::Primary,
                PrismButtonSize::Md,
                false,
                move |st: &mut HacAppState| {
                    st.dispatch(AppCommand::ApplyDefaultPolicyGroups {
                        language: lang_empty.clone(),
                    });
                },
            )),
        )
    } else {
        col().w_full().gap(14.0).children(cards)
    };

    col().w_full().gap(14.0).child(toolbar).child(body)
}
