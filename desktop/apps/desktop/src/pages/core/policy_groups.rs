//! Policy Groups screen: 1:1 Electron `PolicyGroupsPanel.tsx` rebuild featuring:
//! - Zero duplicate in-page toolbar (`main.rs` TitleBar hosts all Policy Mode actions)
//! - Collapsible accordion `radius(24.0)` group cards (first group expanded by default)
//! - `strip_group_emojis` support, direct `runtime.chain` join display, group `•••` popover menu
//! - 4-column borderless candidate grid (`over(primary 11%, block)` selected / `block` unselected;
//!   quiet 2-letter region code with zero flag SVGs; Row 2 protocol/type + latency; `•••` popover
//!   menu on real profile candidates matching `proxies.rs` Image 1/3 pixel-for-pixel).

use std::collections::{BTreeMap, HashMap, HashSet};

use hacbox_core_client::{OutboundGroupSnapshot, PolicyGroup, ProxyProfile};
use hacbox_ui::{
    HacGlyph, HacTheme, Placement, PrismButtonSize, PrismButtonVariant, PrismMenuItem, UiStrings,
    empty_state, format_latency_ms, hac_icon, hairline_divider_inset,
    infer_country_code_from_node_name, latency_colors, prism_pill_button, prism_popover_menu,
    protocol_short_tag, status_dot,
};
use rune::{Color, Cursor, Cx, El, col, el, row, text};

use crate::app_state::{
    ChainEditorDraft, ConfirmDialogState, HacAppState, NodeEditorDraft, PolicyGroupDraft,
};
use crate::commands::AppCommand;

/// Strips leading pictographic emoji / flag indicators / variation selectors when
/// `settings.strip_group_emojis` is enabled (matching Electron `stripLeadingEmoji`).
fn display_group_name(raw: &str, strip: bool) -> String {
    if !strip {
        return raw.to_string();
    }
    let mut rest = raw.trim_start();
    while let Some(ch) = rest.chars().next() {
        let is_emoji_like = ('\u{1F1E6}'..='\u{1FAFF}').contains(&ch)
            || ('\u{2600}'..='\u{27BF}').contains(&ch)
            || ('\u{FE00}'..='\u{FE0F}').contains(&ch)
            || ch == '\u{200D}'
            || ch == '\u{20E3}';
        if is_emoji_like || ch.is_whitespace() {
            rest = &rest[ch.len_utf8()..];
        } else {
            break;
        }
    }
    let trimmed = rest.trim();
    if trimmed.is_empty() {
        raw.trim().to_string()
    } else {
        trimmed.to_string()
    }
}

fn extract_flag_emoji_code(raw: &str) -> Option<String> {
    let mut chars = raw.chars().peekable();
    while let Some(a) = chars.next() {
        if ('\u{1F1E6}'..='\u{1F1FF}').contains(&a)
            && let Some(&b) = chars.peek()
            && ('\u{1F1E6}'..='\u{1F1FF}').contains(&b)
        {
            let _ = chars.next();
            let c1 = (b'A' + (a as u32 - 0x1F1E6) as u8) as char;
            let c2 = (b'A' + (b as u32 - 0x1F1E6) as u8) as char;
            return Some(format!("{c1}{c2}"));
        }
    }
    None
}

fn leading_ascii_country_code(raw: &str) -> Option<String> {
    let trimmed = raw.trim();
    let bytes = trimmed.as_bytes();
    if bytes.len() < 4 {
        return None;
    }
    if bytes[0].is_ascii_uppercase()
        && bytes[1].is_ascii_uppercase()
        && matches!(bytes[2], b' ' | b'-' | b'_' | b'|')
    {
        let code = &trimmed[..2];
        if matches!(code, "SS" | "WG" | "IP" | "V2" | "IE" | "TT" | "OC") {
            return None;
        }
        return Some(code.to_string());
    }
    None
}

fn split_region_code_and_name(raw_name: &str) -> (Option<String>, String) {
    let cc = extract_flag_emoji_code(raw_name)
        .or_else(|| leading_ascii_country_code(raw_name))
        .or_else(|| infer_country_code_from_node_name(raw_name).map(str::to_string));
    let cleaned: String = raw_name
        .chars()
        .filter(|&c| !('\u{1F1E6}'..='\u{1F1FF}').contains(&c))
        .collect();
    let mut trimmed = cleaned.trim();
    if let Some(ref code) = cc
        && let Some(rest) = trimmed.strip_prefix(code.as_str())
        && rest
            .chars()
            .next()
            .is_some_and(|ch| ch.is_whitespace() || ch == '-' || ch == '_' || ch == '|')
    {
        let stripped = rest.trim_start_matches([' ', '-', '_', '|']);
        if !stripped.is_empty() {
            trimmed = stripped;
        }
    }
    let display = if trimmed.is_empty() {
        raw_name.trim().to_string()
    } else {
        trimmed.to_string()
    };
    (cc, display)
}

enum CandidateKind<'a> {
    Direct,
    Block,
    Group(&'a str),
    Profile(&'a ProxyProfile),
    Raw,
}

fn resolve_candidate<'a>(
    member: &'a str,
    profiles_by_name: &HashMap<&str, &'a ProxyProfile>,
    profiles_by_id: &HashMap<i64, &'a ProxyProfile>,
    all_group_tags: &HashSet<&str>,
) -> CandidateKind<'a> {
    let upper = member.trim().to_ascii_uppercase();
    if upper == "DIRECT" {
        return CandidateKind::Direct;
    }
    if upper == "BLOCK" || upper == "REJECT" {
        return CandidateKind::Block;
    }
    if let Some(id_str) = member.strip_prefix("node:")
        && let Ok(pid) = id_str.parse::<i64>()
        && let Some(p) = profiles_by_id.get(&pid)
    {
        return CandidateKind::Profile(p);
    }
    if let Some(gtag) = member.strip_prefix("group:") {
        return CandidateKind::Group(gtag);
    }
    if all_group_tags.contains(member) {
        return CandidateKind::Group(member);
    }
    if let Some(p) = profiles_by_name.get(member) {
        return CandidateKind::Profile(p);
    }
    CandidateKind::Raw
}

#[allow(clippy::too_many_arguments)]
fn build_candidate_card(
    state: &HacAppState,
    theme: &HacTheme,
    s: &'static UiStrings,
    group_tag: &str,
    member_tag: &str,
    sub_group_id: i64,
    active: bool,
    selectable: bool,
    delay_ms: Option<i64>,
    kind: CandidateKind<'_>,
    strip_emojis: bool,
) -> El {
    let t = &theme.tokens;
    let bg = if active {
        rune_kit::over(t.primary.alpha(0.11), t.block)
    } else {
        t.block
    };
    let fg = if active { t.primary } else { t.text };

    let (region_code, title_text, proto_label, right_text, right_color, profile_id) = match kind {
        CandidateKind::Direct => (
            None,
            s.outbound_direct.to_string(),
            s.outbound_direct.to_string(),
            s.pg_member_direct.to_string(),
            t.green,
            None,
        ),
        CandidateKind::Block => (
            None,
            s.outbound_block.to_string(),
            s.outbound_block.to_string(),
            s.pg_member_block.to_string(),
            t.red,
            None,
        ),
        CandidateKind::Group(gtag) => {
            let (lat_str, lat_c) = match delay_ms {
                Some(ms) => {
                    let (c, _) = latency_colors(t, ms);
                    (format_latency_ms(ms, s.timeout), c)
                }
                None => (String::new(), t.text_faint),
            };
            (
                None,
                display_group_name(gtag, strip_emojis),
                s.pg_member_group.to_string(),
                lat_str,
                lat_c,
                None,
            )
        }
        CandidateKind::Profile(p) => {
            let (cc, clean) = split_region_code_and_name(&p.name);
            let effective_ms = delay_ms.unwrap_or(p.latency_ms);
            let is_testing = state.testing_profile_ids.contains(&p.id);
            let (lat_str, lat_c) = if is_testing {
                (s.testing.to_string(), t.primary)
            } else if effective_ms >= 0 {
                let (c, _) = latency_colors(t, effective_ms);
                (format_latency_ms(effective_ms, s.timeout), c)
            } else {
                (String::new(), t.text_faint)
            };
            (
                cc,
                clean,
                protocol_short_tag(&p.protocol).to_string(),
                lat_str,
                lat_c,
                Some(p.id),
            )
        }
        CandidateKind::Raw => {
            let (cc, clean) = split_region_code_and_name(member_tag);
            let (lat_str, lat_c) = match delay_ms {
                Some(ms) => {
                    let (c, _) = latency_colors(t, ms);
                    (format_latency_ms(ms, s.timeout), c)
                }
                None => (String::new(), t.text_faint),
            };
            (cc, clean, String::new(), lat_str, lat_c, None)
        }
    };

    let mut card_select = col()
        .key(format!("pg-cand-{group_tag}-{member_tag}"))
        .grow(1.0)
        .shrink()
        .min_w(0.0)
        .gap(6.0);

    if selectable {
        let g_tag = group_tag.to_string();
        let m_tag = member_tag.to_string();
        card_select = card_select
            .role("button")
            .label(member_tag.to_string())
            .a11y_selected(active)
            .focusable(true)
            .cursor(Cursor::Pointer)
            .on_press(move |st: &mut HacAppState| {
                st.close_popover();
                st.dispatch(AppCommand::SelectGroupMember {
                    group_tag: g_tag.clone(),
                    target_tag: m_tag.clone(),
                    sub_group_id,
                });
            });
    }

    let more_btn = profile_id.map(|pid| {
        let more_key = format!("pg-cand-more-{group_tag}-{pid}");
        let more_open = state.is_popover_open(&more_key);
        let mk_press = more_key.clone();
        el().key(more_key)
            .role("button")
            .label(s.edit)
            .help(s.edit)
            .focusable(true)
            .cursor(Cursor::Pointer)
            .size(22.0, 22.0)
            .radius(11.0)
            .fill(if more_open {
                t.primary_soft
            } else {
                Color::TRANSPARENT
            })
            .hover_fill(t.hover)
            .center()
            .on_press(move |st: &mut HacAppState| st.toggle_popover(mk_press.clone()))
            .child(hac_icon(
                HacGlyph::More,
                12.5,
                if more_open { t.primary } else { t.text_faint },
                false,
            ))
    });

    let mut row_top_inner = row().w_full().center_y().gap(5.0);
    if active {
        row_top_inner = row_top_inner.child(status_dot(t.primary, 5.0));
    }
    if let Some(code) = region_code {
        row_top_inner = row_top_inner.child(
            text(code)
                .font(theme.ty.badge)
                .color(if active {
                    t.primary.alpha(0.75)
                } else {
                    t.text_muted
                })
                .single_line(),
        );
    }
    row_top_inner = row_top_inner.child(
        text(title_text)
            .font(if active {
                theme.ty.body_medium
            } else {
                theme.ty.body
            })
            .color(fg)
            .truncate()
            .grow(1.0)
            .shrink()
            .min_w(0.0),
    );

    let row_bottom = row()
        .w_full()
        .center_y()
        .justify_between()
        .gap(6.0)
        .child(
            text(proto_label)
                .font(theme.ty.micro)
                .color(t.text_muted)
                .single_line(),
        )
        .child(
            text(right_text)
                .font(theme.ty.mono_sm)
                .color(right_color)
                .single_line(),
        );

    card_select = card_select.child(row_top_inner).child(row_bottom);

    let mut card = row()
        .w_full()
        .px(12.0)
        .py(10.0)
        .gap(4.0)
        .items_start()
        .radius(16.0)
        .continuous_corners()
        .fill(bg)
        .hover_fill(if active { bg } else { t.hover })
        .child(card_select);

    if let Some(btn) = more_btn {
        card = card.child(btn);
    }

    card
}

#[allow(clippy::too_many_arguments)]
fn build_policy_group_card(
    state: &HacAppState,
    theme: &HacTheme,
    s: &'static UiStrings,
    cfg: Option<&PolicyGroup>,
    runtime: Option<&OutboundGroupSnapshot>,
    expanded: bool,
    idx: usize,
    cols: usize,
    profiles_by_name: &HashMap<&str, &ProxyProfile>,
    profiles_by_id: &HashMap<i64, &ProxyProfile>,
    all_group_tags: &HashSet<&str>,
) -> El {
    let t = &theme.tokens;
    let strip_emojis = state.settings.strip_group_emojis.unwrap_or(true);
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

    let chain_text = if let Some(rt) = runtime
        && !rt.chain.is_empty()
    {
        rt.chain
            .iter()
            .map(|c| display_group_name(c, strip_emojis))
            .collect::<Vec<_>>()
            .join(" → ")
    } else if !resolved.is_empty() {
        display_group_name(resolved, strip_emojis)
    } else {
        String::new()
    };

    let dot_color = match group_type.trim().to_ascii_lowercase().as_str() {
        "urltest" | "url-test" => t.green,
        "fallback" => t.amber,
        _ => t.primary,
    };

    let mut header_left = row()
        .grow(1.0)
        .shrink()
        .min_w(0.0)
        .center_y()
        .gap(8.0)
        .child(status_dot(dot_color, 7.0))
        .child(
            text(display_group_name(tag, strip_emojis))
                .font(theme.ty.row_title_medium)
                .color(t.text)
                .single_line(),
        );

    if !chain_text.is_empty() {
        header_left = header_left.child(
            text(chain_text)
                .font(theme.ty.caption)
                .color(t.text_muted)
                .truncate()
                .shrink(),
        );
    }

    let tag_for_test = tag.to_string();
    let delay_ms = runtime.map(|r| r.delay_ms).unwrap_or(-1);
    let test_pill = if testing {
        row()
            .px(8.0)
            .py(4.0)
            .radius(t.radii.pill)
            .fill(t.primary_soft)
            .center_y()
            .gap(4.0)
            .child(hac_icon(HacGlyph::Bolt, 12.0, t.primary, false))
            .child(
                text(s.testing)
                    .font(theme.ty.mono_sm)
                    .color(t.primary)
                    .single_line(),
            )
    } else if delay_ms > 0 {
        let (lat_fg, _) = latency_colors(t, delay_ms);
        row()
            .key(format!("pg-test-{tag}"))
            .role("button")
            .label(s.pg_test_group)
            .help(s.pg_test_group)
            .focusable(true)
            .cursor(Cursor::Pointer)
            .px(8.0)
            .py(4.0)
            .radius(t.radii.pill)
            .fill(t.block)
            .hover_fill(t.hover)
            .center_y()
            .on_press(move |st: &mut HacAppState| {
                st.testing_groups.insert(tag_for_test.clone());
                st.dispatch(AppCommand::TestPolicyGroup {
                    group_tag: tag_for_test.clone(),
                    timeout_ms: 5_000,
                });
            })
            .child(
                text(format_latency_ms(delay_ms, s.timeout))
                    .font(theme.ty.mono_sm)
                    .color(lat_fg)
                    .single_line(),
            )
    } else {
        el().key(format!("pg-test-{tag}"))
            .role("button")
            .label(s.pg_test_group)
            .help(s.pg_test_group)
            .focusable(true)
            .cursor(Cursor::Pointer)
            .size(28.0, 28.0)
            .radius(14.0)
            .hover_fill(t.hover)
            .center()
            .on_press(move |st: &mut HacAppState| {
                st.testing_groups.insert(tag_for_test.clone());
                st.dispatch(AppCommand::TestPolicyGroup {
                    group_tag: tag_for_test.clone(),
                    timeout_ms: 5_000,
                });
            })
            .child(hac_icon(HacGlyph::Bolt, 14.0, t.text_muted, false))
    };

    let more_key = format!("pg-more-{tag}");
    let more_open = state.is_popover_open(&more_key);
    let more_key_press = more_key.clone();
    let more_btn = el()
        .key(more_key)
        .role("button")
        .label(s.edit)
        .help(s.edit)
        .focusable(true)
        .cursor(Cursor::Pointer)
        .size(28.0, 28.0)
        .radius(14.0)
        .fill(if more_open {
            t.primary_soft
        } else {
            Color::TRANSPARENT
        })
        .hover_fill(if more_open { t.primary_soft } else { t.hover })
        .center()
        .on_press(move |st: &mut HacAppState| st.toggle_popover(more_key_press.clone()))
        .child(hac_icon(
            HacGlyph::More,
            14.5,
            if more_open { t.primary } else { t.text_muted },
            false,
        ));

    let chevron = hac_icon(
        if expanded {
            HacGlyph::ChevronDown
        } else {
            HacGlyph::ChevronRight
        },
        15.0,
        t.text_faint,
        false,
    );

    let tag_toggle = tag.to_string();
    let header_trigger = row()
        .key(format!("pg-hdr-{tag}"))
        .role("button")
        .label(tag.to_string())
        .focusable(true)
        .cursor(Cursor::Pointer)
        .grow(1.0)
        .shrink()
        .min_w(0.0)
        .center_y()
        .gap(8.0)
        .on_press(move |st: &mut HacAppState| {
            st.close_popover();
            if !st.policy_groups_initialized {
                st.policy_groups_initialized = true;
                // Group 0 was visually open via initial fallback; clicking it collapses it.
                if idx != 0 {
                    st.expanded_policy_groups.insert(tag_toggle.clone());
                }
            } else if !st.expanded_policy_groups.remove(&tag_toggle) {
                st.expanded_policy_groups.insert(tag_toggle.clone());
            }
        })
        .child(header_left)
        .child(chevron);

    let header_row = row()
        .w_full()
        .px(20.0)
        .py(15.0)
        .center_y()
        .justify_between()
        .gap(10.0)
        .hover_fill(t.hover)
        .child(header_trigger)
        .child(row().center_y().gap(6.0).child(test_pill).child(more_btn));

    let mut card = col()
        .key(format!("pg-card-{tag}"))
        .w_full()
        .radius(t.radii.card_lg)
        .continuous_corners()
        .clip_rounded(t.radii.card_lg)
        .fill(t.card)
        .border(1.0, t.card_border)
        .child(header_row);

    if expanded {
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

        let body_el = if members.is_empty() {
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
            let cand_cards: Vec<El> = members
                .iter()
                .map(|m| {
                    let is_sel = !selected.is_empty() && m == selected;
                    let ms = delays.and_then(|map| map.get(m).copied());
                    let kind =
                        resolve_candidate(m, profiles_by_name, profiles_by_id, all_group_tags);
                    build_candidate_card(
                        state,
                        theme,
                        s,
                        tag,
                        m,
                        sub_group_id,
                        is_sel,
                        selectable,
                        ms,
                        kind,
                        strip_emojis,
                    )
                })
                .collect();

            let mut grid_rows = Vec::new();
            let mut iter = cand_cards.into_iter();
            let eff_cols = cols.max(1);
            loop {
                let mut r = row().w_full().gap(10.0);
                let mut pushed = 0usize;
                for _ in 0..eff_cols {
                    if let Some(c) = iter.next() {
                        r = r.child(el().grow(1.0).shrink().min_w(0.0).child(c));
                        pushed += 1;
                    } else if pushed > 0 {
                        r = r.child(el().grow(1.0).shrink().min_w(0.0));
                    }
                }
                if pushed == 0 {
                    break;
                }
                grid_rows.push(r);
            }
            col().w_full().gap(10.0).children(grid_rows)
        };

        card = card
            .child(hairline_divider_inset(theme, 20.0, 20.0))
            .child(col().w_full().px(16.0).py(14.0).child(body_el));
    }

    card
}

fn mount_open_policy_menus(
    state: &HacAppState,
    theme: &HacTheme,
    s: &'static UiStrings,
    layer: &mut Vec<El>,
) {
    let Some(open_key) = state.active_popover.as_deref() else {
        return;
    };

    if let Some(tag) = open_key.strip_prefix("pg-more-") {
        let cfg = state.policy_groups.iter().find(|g| g.tag == tag);
        let tag_test = tag.to_string();
        let mut items = vec![
            PrismMenuItem::new(
                format!("pg-menu-test-{tag}"),
                s.pg_test_group,
                move |st: &mut HacAppState| {
                    st.testing_groups.insert(tag_test.clone());
                    st.dispatch(AppCommand::TestPolicyGroup {
                        group_tag: tag_test.clone(),
                        timeout_ms: 5_000,
                    });
                },
            )
            .glyph(HacGlyph::Bolt),
        ];

        if let Some(pg) = cfg {
            let pg_clone = pg.clone();
            let pg_id = pg.id;
            let pg_tag = pg.tag.clone();
            items.push(
                PrismMenuItem::new(
                    format!("pg-menu-edit-{pg_id}"),
                    s.policy_group_edit,
                    move |st: &mut HacAppState| {
                        let draft = PolicyGroupDraft::from_policy_group(&pg_clone, &st.rules);
                        st.open_policy_group_editor(draft);
                    },
                )
                .glyph(HacGlyph::Edit),
            );
            items.push(
                PrismMenuItem::new(
                    format!("pg-menu-del-{pg_id}"),
                    s.delete,
                    move |st: &mut HacAppState| {
                        st.open_confirm(ConfirmDialogState {
                            title: s.delete.to_string(),
                            description: pg_tag.clone(),
                            confirm_label: s.delete.to_string(),
                            destructive: true,
                            on_confirm: AppCommand::DeletePolicyGroup(pg_id),
                        });
                    },
                )
                .glyph(HacGlyph::Delete)
                .danger(true)
                .divider_before(true),
            );
        }

        prism_popover_menu(
            theme,
            open_key,
            true,
            Placement::BottomEnd,
            items,
            |st: &mut HacAppState| st.close_popover(),
            layer,
        );
        return;
    }

    if let Some(rest) = open_key.strip_prefix("pg-cand-more-")
        && let Some((_, pid_str)) = rest.rsplit_once('-')
        && let Ok(pid) = pid_str.parse::<i64>()
        && let Some(profile) = state.profiles.iter().find(|p| p.id == pid)
    {
        let profile_for_edit = profile.clone();
        let delete_name = profile.name.clone();
        let items = vec![
            PrismMenuItem::new(
                format!("pg-cand-test-{pid}"),
                s.test_latency,
                move |st: &mut HacAppState| {
                    st.testing_profile_ids.insert(pid);
                    st.dispatch(AppCommand::TestNode(pid));
                },
            )
            .glyph(HacGlyph::Bolt),
            PrismMenuItem::new(
                format!("pg-cand-edit-{pid}"),
                s.edit,
                move |st: &mut HacAppState| {
                    if profile_for_edit
                        .protocol
                        .trim()
                        .eq_ignore_ascii_case("CHAIN")
                    {
                        st.open_chain_editor(ChainEditorDraft {
                            id: profile_for_edit.id,
                            group_id: profile_for_edit.group_id,
                            name: profile_for_edit.name.clone(),
                            hops: profile_for_edit
                                .config
                                .chain_hops
                                .clone()
                                .unwrap_or_default(),
                            ..Default::default()
                        });
                    } else {
                        st.open_node_editor(NodeEditorDraft::from_profile(&profile_for_edit));
                    }
                },
            )
            .glyph(HacGlyph::Edit),
            PrismMenuItem::new(
                format!("pg-cand-share-{pid}"),
                s.copy_share_link,
                move |st: &mut HacAppState| {
                    st.dispatch(AppCommand::ExportSingleNode(pid));
                },
            )
            .glyph(HacGlyph::Copy),
            PrismMenuItem::new(
                format!("pg-cand-del-{pid}"),
                s.delete,
                move |st: &mut HacAppState| {
                    st.open_confirm(ConfirmDialogState {
                        title: s.delete.to_string(),
                        description: delete_name.clone(),
                        confirm_label: s.delete.to_string(),
                        destructive: true,
                        on_confirm: AppCommand::DeleteNode(pid),
                    });
                },
            )
            .glyph(HacGlyph::Delete)
            .danger(true)
            .divider_before(true),
        ];

        prism_popover_menu(
            theme,
            open_key,
            true,
            Placement::BottomEnd,
            items,
            |st: &mut HacAppState| st.close_popover(),
            layer,
        );
    }
}

pub fn view_policy_groups(
    state: &HacAppState,
    theme: &HacTheme,
    s: &'static UiStrings,
    cx: &mut Cx<HacAppState>,
    layer: &mut Vec<El>,
) -> El {
    mount_open_policy_menus(state, theme, s, layer);

    let runtime_by_tag: BTreeMap<&str, &OutboundGroupSnapshot> = state
        .runtime_groups
        .iter()
        .map(|rg| (rg.tag.as_str(), rg))
        .collect();

    let mut configured: Vec<&PolicyGroup> = state.policy_groups.iter().collect();
    configured.sort_by_key(|g| (g.order_index, g.id));

    let profiles_by_name: HashMap<&str, &ProxyProfile> = state
        .profiles
        .iter()
        .map(|p| (p.name.as_str(), p))
        .collect();
    let profiles_by_id: HashMap<i64, &ProxyProfile> =
        state.profiles.iter().map(|p| (p.id, p)).collect();

    let mut all_group_tags: HashSet<&str> = HashSet::new();
    for pg in &configured {
        all_group_tags.insert(pg.tag.as_str());
    }
    for rg in &state.runtime_groups {
        all_group_tags.insert(rg.tag.as_str());
    }

    let avail_w = (state.stage_width(cx.window_width()) - 92.0).max(220.0);
    let cols = (((avail_w + 10.0) / (205.0 + 10.0)).floor() as usize).clamp(1, 4);

    let mut ordered: Vec<(Option<&PolicyGroup>, Option<&OutboundGroupSnapshot>)> = Vec::new();
    let mut seen_tags: HashSet<&str> = HashSet::new();
    for pg in &configured {
        if pg.hidden {
            continue;
        }
        seen_tags.insert(pg.tag.as_str());
        let rt = runtime_by_tag.get(pg.tag.as_str()).copied();
        ordered.push((Some(pg), rt));
    }
    for rg in &state.runtime_groups {
        if !seen_tags.contains(rg.tag.as_str()) {
            ordered.push((None, Some(rg)));
        }
    }

    if ordered.is_empty() {
        let lang_empty = state.settings.language.clone();
        return empty_state(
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
        );
    }

    let fallback_first =
        !state.policy_groups_initialized && state.expanded_policy_groups.is_empty();
    let mut cards: Vec<El> = Vec::with_capacity(ordered.len());
    for (idx, (cfg, rt)) in ordered.into_iter().enumerate() {
        let tag = cfg
            .map(|g| g.tag.as_str())
            .or_else(|| rt.map(|r| r.tag.as_str()))
            .unwrap_or("Group");
        let expanded = if fallback_first {
            idx == 0
        } else {
            state.expanded_policy_groups.contains(tag)
        };
        cards.push(build_policy_group_card(
            state,
            theme,
            s,
            cfg,
            rt,
            expanded,
            idx,
            cols,
            &profiles_by_name,
            &profiles_by_id,
            &all_group_tags,
        ));
    }

    col().w_full().gap(14.0).children(cards)
}
