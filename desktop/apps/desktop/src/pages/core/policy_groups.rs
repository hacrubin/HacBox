//! Policy group headers and candidate rows share one virtual scroll viewport.

#[path = "policy_projection.rs"]
mod projection;
pub(crate) use projection::{PolicyProjectionCache, RuntimeGroups};
use projection::{Projection, Scope, Section, group_ref, node_id, protocol};
use std::collections::HashSet;
use std::hash::{DefaultHasher, Hash, Hasher};
use std::rc::Rc;

use hacbox_core_client::{OutboundGroupSnapshot, PolicyGroup, ProxyProfile};
use hacbox_ui::{
    HacGlyph, HacTheme, Placement, PrismButtonSize, PrismButtonVariant, PrismMenuItem, UiStrings,
    empty_state, flag_text_inline, format_latency_ms, hac_icon, latency_colors, prism_pill_button,
    prism_popover_menu, prism_ring_spinner_paced, prism_sticky_page_for, protocol_short_tag,
    status_dot,
};
use rune::{Color, Cursor, Cx, El, GridSection, GridSectionItem, Spring, col, el, memo, row, text};

use crate::app_state::{
    ChainEditorDraft, ConfirmDialogState, HacAppState, NodeEditorDraft, PolicyGroupDraft,
};
use crate::commands::AppCommand;

/// Strips leading pictographic emoji / flag indicators / variation selectors when
/// `settings.strip_group_emojis` is enabled (matching Electron `stripLeadingEmoji`).
pub(super) fn display_group_name(raw: &str, strip: bool) -> String {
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

enum CandidateKind<'a> {
    Direct,
    Block,
    Group(&'a str),
    Profile(&'a ProxyProfile),
    Raw,
}

fn resolve_candidate<'a>(
    member: &'a str,
    state: &'a HacAppState,
    projection: &Projection,
) -> CandidateKind<'a> {
    if member.eq_ignore_ascii_case("DIRECT") {
        return CandidateKind::Direct;
    }
    if member.eq_ignore_ascii_case("BLOCK") || member.eq_ignore_ascii_case("REJECT") {
        return CandidateKind::Block;
    }
    if projection.tags.contains(group_ref(member)) {
        return CandidateKind::Group(group_ref(member));
    }
    if let Some(p) = projection.profile(state, member) {
        return CandidateKind::Profile(p);
    }
    CandidateKind::Raw
}

fn candidate_name(
    state: &HacAppState,
    projection: &Projection,
    tag: &str,
    strip: bool,
    s: &'static UiStrings,
) -> String {
    match resolve_candidate(tag, state, projection) {
        CandidateKind::Direct => s.outbound_direct.to_string(),
        CandidateKind::Block => s.outbound_block.to_string(),
        CandidateKind::Profile(p) => p.name.clone(),
        CandidateKind::Group(g) => display_group_name(g, strip),
        CandidateKind::Raw => display_group_name(tag, strip),
    }
}

const CELL_H: f32 = 82.0;
const GAP: f32 = 12.0;
const HEADER_H: f32 = 58.0;
const EMPTY_H: f32 = 36.0;

struct GroupRow<'a> {
    section: &'a Section,
    cfg: Option<&'a PolicyGroup>,
    runtime: Option<&'a OutboundGroupSnapshot>,
}

impl<'a> GroupRow<'a> {
    fn new(section: &'a Section, state: &'a HacAppState) -> Self {
        Self {
            section,
            cfg: section.config(state),
            runtime: section.runtime(state),
        }
    }

    fn group_type(&self) -> &str {
        self.cfg
            .map(|g| g.group_type.as_str())
            .filter(|g| !g.trim().is_empty())
            .or_else(|| self.runtime.map(|g| g.group_type.as_str()))
            .unwrap_or("selector")
    }

    fn selected(&self) -> &str {
        self.runtime
            .map(|r| r.selected.as_str())
            .filter(|s| !s.trim().is_empty())
            .or_else(|| self.cfg.map(|g| g.selected.as_str()))
            .unwrap_or("")
    }

    fn active(&self, tag: &str) -> bool {
        let selected = self.selected();
        group_ref(selected) == tag
            || node_id(selected).is_some_and(|id| node_id(tag) == Some(id))
            || (matches!(tag, "direct" | "block") && selected.eq_ignore_ascii_case(tag))
    }

    fn selectable(&self) -> bool {
        self.runtime.map(|g| g.selectable).unwrap_or_else(|| {
            matches!(
                self.group_type().trim().to_ascii_lowercase().as_str(),
                "selector" | "select" | "fallback"
            )
        })
    }
}

fn candidate_latency_display(
    theme: &HacTheme,
    latency_ms: i64,
    testing: bool,
    timeout_label: &str,
    show_dash_when_untested: bool,
) -> (String, Color) {
    let t = &theme.tokens;
    if testing {
        return ("…".to_string(), t.text_faint);
    }
    if latency_ms > 0 {
        let (fg, _) = latency_colors(t, latency_ms);
        (format_latency_ms(latency_ms, timeout_label), fg)
    } else if latency_ms == 0 {
        // Match Node Mode (`proxies.rs` `node_latency_display`): quiet muted gray for timeout.
        (timeout_label.to_string(), t.text_faint)
    } else if show_dash_when_untested {
        ("--".to_string(), t.text_faint)
    } else {
        (String::new(), t.text_faint)
    }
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
    is_gpu: bool,
) -> El {
    let t = &theme.tokens;
    let is_direct_mode = state
        .settings
        .outbound_mode
        .trim()
        .eq_ignore_ascii_case("DIRECT");
    let bg = if active && !is_direct_mode {
        rune_kit::over(t.primary.alpha(0.11), t.card)
    } else {
        t.card
    };
    let fg = if active && !is_direct_mode {
        t.primary
    } else {
        t.text
    };

    let (title_text, proto_label, right_text, right_color, profile_id, is_testing) = match kind {
        CandidateKind::Direct => (
            s.outbound_direct.to_string(),
            s.outbound_direct.to_string(),
            s.pg_member_direct.to_string(),
            t.green,
            None,
            false,
        ),
        CandidateKind::Block => (
            s.outbound_block.to_string(),
            s.outbound_block.to_string(),
            s.pg_member_block.to_string(),
            t.red,
            None,
            false,
        ),
        CandidateKind::Group(gtag) => {
            let (lat_str, lat_c) =
                candidate_latency_display(theme, delay_ms.unwrap_or(-1), false, s.timeout, false);
            (
                display_group_name(gtag, strip_emojis),
                s.pg_member_group.to_string(),
                lat_str,
                lat_c,
                None,
                false,
            )
        }
        CandidateKind::Profile(p) => {
            let verbatim = p.name.trim();
            let display = if verbatim.is_empty() {
                p.name.clone()
            } else {
                verbatim.to_string()
            };
            let effective_ms = delay_ms.unwrap_or(p.latency_ms);
            let testing_now = state.testing_profile_ids.contains(&p.id);
            let (lat_str, lat_c) =
                candidate_latency_display(theme, effective_ms, testing_now, s.timeout, true);
            (
                display,
                protocol_short_tag(protocol(p)),
                lat_str,
                lat_c,
                Some(p.id),
                testing_now,
            )
        }
        CandidateKind::Raw => {
            let verbatim = member_tag.trim();
            let display = if verbatim.is_empty() {
                member_tag.to_string()
            } else {
                verbatim.to_string()
            };
            let (lat_str, lat_c) =
                candidate_latency_display(theme, delay_ms.unwrap_or(-1), false, s.timeout, false);
            (display, String::new(), lat_str, lat_c, None, false)
        }
    };

    // Row 1 (1:1 Node Mode `build_node_card`): optional selected dot + verbatim name | `•••` button
    let mut title_left = row().grow(1.0).shrink().min_w(0.0).center_y().gap(6.0);
    if active && !is_direct_mode {
        title_left = title_left
            .child(status_dot(t.primary, 6.0).key(format!("pg-selected-{group_tag}-{member_tag}")));
    }
    title_left = title_left.child(
        flag_text_inline(
            theme,
            &title_text,
            if active && !is_direct_mode {
                theme.ty.row_title_medium
            } else {
                theme.ty.row_title
            },
            fg,
            18.0,
            12.0,
        )
        .key(format!("pg-title-{group_tag}-{member_tag}"))
        .grow(1.0),
    );

    let mut row_top = row()
        .key(format!("pg-top-{group_tag}-{member_tag}"))
        .w_full()
        .center_y()
        .justify_between()
        .gap(6.0)
        .child(title_left);

    if let Some(pid) = profile_id {
        let more_key = format!("pg-cand-more-{group_tag}-{pid}");
        let more_open = state.is_popover_open(&more_key);
        let mk_press = more_key.clone();
        row_top = row_top.child(
            el().key(more_key)
                .role("button")
                .label(s.edit)
                .help(s.edit)
                .focusable(true)
                .cursor(Cursor::Pointer)
                .size(24.0, 24.0)
                .radius(12.0)
                .fill(if more_open {
                    t.hover
                } else {
                    Color::TRANSPARENT
                })
                .hover_fill(t.hover)
                .press_fill(t.pressed)
                .center()
                .on_press(move |st: &mut HacAppState| st.toggle_popover(mk_press.clone()))
                .child(hac_icon(HacGlyph::More, 14.0, t.text_muted, false)),
        );
    }

    // Row 2 (1:1 Node Mode `build_node_card`): muted protocol label | clickable single-node latency
    let right_indicator = if let Some(pid) = profile_id {
        let latency_content = if is_testing {
            prism_ring_spinner_paced(theme, format!("pg-spin-{group_tag}-{pid}"), 15.0, is_gpu)
        } else {
            text(right_text.clone())
                .key(format!("pg-delay-{group_tag}-{member_tag}"))
                .font(theme.ty.mono_sm)
                .color(right_color)
                .single_line()
        };
        el().key(format!("pg-ping-{group_tag}-{pid}"))
            .role("button")
            .label(if is_testing {
                s.testing.to_string()
            } else {
                right_text
            })
            .focusable(true)
            .cursor(Cursor::Pointer)
            .px(4.0)
            .py(2.0)
            .radius(6.0)
            .hover_fill(t.hover)
            .on_press(move |st: &mut HacAppState| {
                st.testing_profile_ids.insert(pid);
                st.dispatch(AppCommand::TestNode(pid));
            })
            .child(latency_content)
    } else {
        text(right_text)
            .key(format!("pg-delay-{group_tag}-{member_tag}"))
            .font(theme.ty.mono_sm)
            .color(right_color)
            .single_line()
    };

    let row_bottom = row()
        .key(format!("pg-bottom-{group_tag}-{member_tag}"))
        .w_full()
        .center_y()
        .justify_between()
        .gap(8.0)
        .child(
            text(proto_label)
                .key(format!("pg-protocol-{group_tag}-{member_tag}"))
                .font(theme.ty.caption)
                .color(t.text_muted)
                .truncate(),
        )
        .child(right_indicator);

    let mut card = col()
        .key(format!("pg-cand-{group_tag}-{member_tag}"))
        .w_full()
        .h_full()
        .px(16.0)
        .py(12.0)
        .justify_between()
        .radius(t.radii.node)
        .continuous_corners()
        .fill(bg)
        .border(1.0, t.card_border)
        .hover_fill(if active && !is_direct_mode {
            bg
        } else {
            t.hover
        });

    if selectable {
        let g_tag = group_tag.to_string();
        let m_tag = member_tag.to_string();
        card = card
            .role("button")
            .label(member_tag.to_string())
            .a11y_selected(active && !is_direct_mode)
            .focusable(true)
            .cursor(Cursor::Pointer)
            .press_fill(if active && !is_direct_mode {
                bg
            } else {
                t.pressed
            })
            .on_press(move |st: &mut HacAppState| {
                st.close_popover();
                st.dispatch(AppCommand::SelectGroupMember {
                    group_tag: g_tag.clone(),
                    target_tag: m_tag.clone(),
                    sub_group_id,
                });
            });
    }

    card = card.child(row_top).child(row_bottom);
    if is_direct_mode {
        card = card.opacity(0.68);
    }
    card
}

pub(crate) fn primary_test_group(state: &HacAppState) -> Option<String> {
    if state.is_running() {
        return state.runtime_groups.first().map(|g| g.tag.clone());
    }
    let scope = Scope::new(state);
    state
        .policy_groups
        .iter()
        .filter(|group| scope.contains(group) && !group.hidden)
        .min_by_key(|group| (group.order_index, group.id))
        .map(|group| group.tag.clone())
}

pub(crate) fn request_group_test(state: &mut HacAppState, tag: &str) {
    if state.testing_groups.contains(tag) {
        return;
    }
    let offline_ids = if state.is_running() {
        None
    } else {
        let scope = Scope::new(state);
        let projection = state
            .policy_projection
            .resolve(state, scope, scope.version(state));
        let ids = projection.offline_probe_ids(state, scope, tag);
        if ids.is_empty() {
            state.push_toast(hacbox_ui::ToastTone::Warning, state.strings().no_nodes_yet);
            return;
        }
        state.testing_profile_ids.extend(ids.iter().copied());
        Some(ids)
    };
    state.testing_groups.insert(tag.to_string());
    state.dispatch(AppCommand::TestPolicyGroup {
        group_tag: tag.to_string(),
        timeout_ms: 5_000,
        offline_ids,
    });
}

fn build_header(
    state: &HacAppState,
    theme: &HacTheme,
    s: &'static UiStrings,
    group: &GroupRow<'_>,
    projection: &Projection,
    expanded: bool,
    is_gpu: bool,
) -> El {
    let t = &theme.tokens;
    let strip_emojis = state.settings.strip_group_emojis.unwrap_or(true);
    let tag = group.section.tag.as_str();
    let group_type = group.group_type();
    let runtime = group.runtime;
    let resolved = runtime
        .map(|r| r.resolved.as_str())
        .filter(|res| !res.trim().is_empty())
        .unwrap_or_else(|| group.selected());
    let testing = state.testing_groups.contains(tag);

    // Align with Android (`PolicyGroupsView.kt`): show ONLY the group's direct selection
    // (no redundant `→ leaf` chain expansion).
    let selected_tag = group.selected();
    let chain_text = if !selected_tag.is_empty() {
        candidate_name(state, projection, selected_tag, strip_emojis, s)
    } else if !resolved.is_empty() {
        candidate_name(state, projection, resolved, strip_emojis, s)
    } else {
        String::new()
    };

    let dot_color = match group_type.trim().to_ascii_lowercase().as_str() {
        "urltest" | "url-test" => t.green,
        "fallback" => t.amber,
        _ => t.primary,
    };

    let group_label = display_group_name(tag, strip_emojis);
    let mut header_left = row()
        .grow(1.0)
        .shrink()
        .min_w(0.0)
        .center_y()
        .gap(8.0)
        .child(status_dot(dot_color, 7.0).key(format!("pg-status-{tag}")))
        .child(
            flag_text_inline(
                theme,
                &group_label,
                theme.ty.row_title_medium,
                t.text,
                18.0,
                12.0,
            )
            .key(format!("pg-name-{tag}")),
        );

    if !chain_text.is_empty() {
        header_left = header_left.child(
            flag_text_inline(
                theme,
                &chain_text,
                theme.ty.caption,
                t.text_muted,
                15.0,
                10.0,
            )
            .key(format!("pg-chain-{tag}"))
            .shrink(),
        );
    }

    let tag_for_test = tag.to_string();
    let delay_ms = state
        .runtime_groups
        .latest(resolved)
        .or_else(|| runtime.map(|r| r.delay_ms))
        .unwrap_or(-1);
    let test_pill = if testing {
        row()
            .key(format!("pg-testing-{tag}"))
            .px(8.0)
            .py(4.0)
            .radius(t.radii.pill)
            .fill(t.primary_soft)
            .center_y()
            .gap(4.0)
            .child(prism_ring_spinner_paced(
                theme,
                format!("pg-group-spin-{tag}"),
                12.0,
                is_gpu,
            ))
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
                request_group_test(st, &tag_for_test);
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
                request_group_test(st, &tag_for_test);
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
    )
    .key(format!("pg-chevron-{tag}"))
    .scale(if expanded { 1.0 } else { 0.82 })
    .scale_motion(Spring::new(0.2, 0.06));

    let origin = projection.origin;
    let first_tag = projection.sections[0].tag.clone();
    let tag_toggle = tag.to_string();
    let header_trigger = row()
        .key(format!("pg-hdr-{tag}"))
        .role("button")
        .label(tag.to_string())
        .focusable(true)
        .cursor(Cursor::Pointer)
        .h_full()
        .pl(20.0)
        .pr(8.0)
        .grow(1.0)
        .shrink()
        .min_w(0.0)
        .center_y()
        .gap(8.0)
        .on_press(move |st: &mut HacAppState| {
            st.close_popover();
            let expanded = st
                .expanded_policy_groups
                .entry(origin)
                .or_insert_with(|| HashSet::from([first_tag.clone()]));
            if !expanded.remove(&tag_toggle) {
                expanded.insert(tag_toggle.clone());
            }
        })
        .child(header_left)
        .child(chevron);

    let header_row = row()
        .key(format!("pg-heading-{tag}"))
        .w_full()
        .h(HEADER_H)
        .pr(16.0)
        .center_y()
        .justify_between()
        .gap(6.0)
        .radius(t.radii.card_lg)
        .continuous_corners()
        .hover_fill(t.hover)
        .press_fill(t.pressed)
        .child(header_trigger)
        .child(row().center_y().gap(6.0).child(test_pill).child(more_btn));

    let mut card = col()
        .key(format!("pg-card-{tag}"))
        .w_full()
        .radius(t.radii.card_lg)
        .continuous_corners()
        .fill(t.card)
        .border(1.0, t.card_border)
        .reflow_motion(Spring::new(0.22, 0.06))
        .child(header_row);

    if expanded && group.section.count(state) == 0 {
        card = card.child(
            row()
                .key(format!("pg-empty-{tag}"))
                .h(EMPTY_H)
                .px(20.0)
                .child(
                    text(s.policy_group_empty)
                        .font(theme.ty.caption)
                        .color(t.text_muted)
                        .single_line(),
                ),
        );
    }
    card
}

fn mount_open_policy_menus(
    state: &HacAppState,
    theme: &HacTheme,
    s: &'static UiStrings,
    layer: &mut Vec<El>,
    scope: Scope,
) {
    let Some(open_key) = state.active_popover.as_deref() else {
        return;
    };

    if let Some(tag) = open_key.strip_prefix("pg-more-") {
        let cfg = state
            .policy_groups
            .iter()
            .find(|g| scope.contains(g) && g.tag == tag);
        let tag_test = tag.to_string();
        let mut items = vec![
            PrismMenuItem::new(
                format!("pg-menu-test-{tag}"),
                s.pg_test_group,
                move |st: &mut HacAppState| {
                    request_group_test(st, &tag_test);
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

fn hash_set<T: Hash>(set: &HashSet<T>, h: &mut DefaultHasher) {
    set.len().hash(h);
    let fingerprint = set.iter().fold(0u64, |sum, item| {
        let mut part = DefaultHasher::new();
        item.hash(&mut part);
        sum.wrapping_add(part.finish())
    });
    fingerprint.hash(h);
}

fn expansion_version(state: &HacAppState, scope: Scope) -> u64 {
    let mut h = DefaultHasher::new();
    if let Some(tags) = state.expanded_policy_groups.get(&scope.origin) {
        hash_set(tags, &mut h);
    }
    h.finish()
}

fn display_version(state: &HacAppState, scope: Scope) -> u64 {
    let mut h = DefaultHasher::new();
    state
        .settings
        .outbound_mode
        .trim()
        .eq_ignore_ascii_case("DIRECT")
        .hash(&mut h);
    state
        .settings
        .strip_group_emojis
        .unwrap_or(true)
        .hash(&mut h);
    state
        .active_popover
        .as_deref()
        .filter(|k| k.starts_with("pg-"))
        .hash(&mut h);
    hash_set(&state.testing_profile_ids, &mut h);
    hash_set(&state.testing_groups, &mut h);
    for pg in state.policy_groups.iter().filter(|g| scope.contains(g)) {
        pg.group_type.hash(&mut h);
        pg.selected.hash(&mut h);
    }
    state.runtime_groups.hash_display(&mut h);
    for p in &state.profiles {
        p.latency_ms.hash(&mut h);
    }
    h.finish()
}

fn is_expanded(state: &HacAppState, projection: &Projection, idx: usize) -> bool {
    state
        .expanded_policy_groups
        .get(&projection.origin)
        .map_or(idx == 0, |tags| {
            tags.contains(&projection.sections[idx].tag)
        })
}

fn section_row_key(projection: &Projection, state: &HacAppState, item: GridSectionItem) -> String {
    match item {
        GridSectionItem::Header(idx) => format!("pg-card-{}", projection.sections[idx].tag),
        GridSectionItem::Tile { section, index } => {
            let section = &projection.sections[section];
            let member = section.member(state, index).unwrap_or_default();
            format!("pg-cand-{}-{member}", section.tag)
        }
    }
}

fn build_row(
    projection: &Projection,
    state: &HacAppState,
    theme: &HacTheme,
    s: &'static UiStrings,
    item: GridSectionItem,
    cell_w: f32,
    is_gpu: bool,
) -> El {
    match item {
        GridSectionItem::Header(idx) => {
            let section = &projection.sections[idx];
            build_header(
                state,
                theme,
                s,
                &GroupRow::new(section, state),
                projection,
                is_expanded(state, projection, idx),
                is_gpu,
            )
        }
        GridSectionItem::Tile { section, index } => {
            let section = &projection.sections[section];
            let Some(member) = section.member(state, index) else {
                return el()
                    .key(format!("pg-missing-{}-{index}", section.tag))
                    .size(cell_w, CELL_H);
            };
            let group = GroupRow::new(section, state);
            let ms = state.runtime_groups.latest(member).or_else(|| {
                group
                    .runtime
                    .and_then(|r| r.delays.as_ref()?.get(member))
                    .copied()
            });
            build_candidate_card(
                state,
                theme,
                s,
                &section.tag,
                member,
                group.cfg.and_then(|g| g.origin_group_id).unwrap_or(0),
                group.active(member),
                group.selectable(),
                ms,
                resolve_candidate(member, state, projection),
                state.settings.strip_group_emojis.unwrap_or(true),
                is_gpu,
            )
            .size(cell_w, CELL_H)
        }
    }
}

pub fn view_policy_groups(
    state: &HacAppState,
    theme: &HacTheme,
    s: &'static UiStrings,
    cx: &mut Cx<HacAppState>,
    layer: &mut Vec<El>,
) -> El {
    let scope = Scope::new(state);
    mount_open_policy_menus(state, theme, s, layer, scope);
    let avail_w = (state.stage_width(cx.window_width()) - 56.0).max(220.0);
    let cols = (((avail_w + GAP) / (205.0 + GAP)).floor() as usize).clamp(1, 4);
    let cell_w = ((avail_w - GAP * (cols - 1) as f32) / cols as f32).floor();
    let is_gpu = cx.renderer_kind().is_gpu();
    let projection_version = scope.version(state);
    let keys_version = (projection_version, expansion_version(state, scope), cols);
    let version = (
        keys_version,
        display_version(state, scope),
        cell_w.to_bits(),
        is_gpu,
        theme.appearance,
        theme.palette,
        s.locale,
        &state.settings.language,
    );
    let body = memo("policy-groups-virtual-body", version, || {
        let projection = state
            .policy_projection
            .resolve(state, scope, projection_version);
        if projection.sections.is_empty() {
            let language = state.settings.language.clone();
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
                            language: language.clone(),
                        });
                    },
                )),
            );
        }
        let sections = projection
            .sections
            .iter()
            .enumerate()
            .map(|(idx, section)| {
                let expanded = is_expanded(state, &projection, idx);
                let count = if expanded { section.count(state) } else { 0 };
                let height = if expanded && count == 0 {
                    HEADER_H + EMPTY_H
                } else {
                    HEADER_H
                };
                GridSection::new(count).header_height(height)
            });
        let keys = Rc::clone(&projection);
        let rows = Rc::clone(&projection);
        let theme = theme.clone();
        let grid = col()
            .key("policy-groups-grid")
            .w_full()
            .gap(GAP)
            .virtual_grid_cols(cols)
            .virtual_grid_sections(
                sections,
                (cell_w, CELL_H),
                move |st: &HacAppState, item| section_row_key(&keys, st, item).into(),
                move |st: &HacAppState, item| build_row(&rows, st, &theme, s, item, cell_w, is_gpu),
            )
            .virtual_rows_version(keys_version);
        prism_sticky_page_for(None, None, "policy-groups-scroll", grid, is_gpu)
    });

    col()
        .key("page-policy-groups")
        .w_full()
        .h_full()
        .min_h(0.0)
        .child(body)
}

#[cfg(test)]
#[path = "policy_groups_tests.rs"]
mod tests;
