//! Proxies screen: 1:1 Electron Prism rebuild with group filter pill strip, compact SVG icon
//! toolbar (`PrismTopIconButton` + `PrismPillButton`), `SearchPill`, sort selector, and
//! O(visible) virtualized node grid (`El::virtual_grid`) featuring real multi-color SVG
//! country flags (`country_flag_svg`), squircle node cards, protocol tags, latency pills,
//! and zero Unicode/ASCII fake icons.

use std::borrow::Cow;
use std::cmp::Ordering;
use std::collections::HashMap;
use std::hash::{Hash, Hasher};
use std::rc::Rc;

use hacbox_core_client::ProxyProfile;
use hacbox_ui::{
    HacGlyph, HacTheme, PrismButtonSize, PrismButtonVariant, SegmentOption, UiStrings,
    country_flag_svg, empty_state, format_bytes, infer_country_code_from_node_name, latency_pill,
    prism_pill_button, prism_segmented_control, prism_toolbar, prism_top_icon_button,
    protocol_color_badge, search_pill, status_dot,
};
use rune::{Color, Cursor, Cx, El, ScrollSpec, Tx, col, el, row, spacer, text};
use rune_kit::{ControlSize, Select, SelectAppearance, SelectOption};

use super::micro_icon_button;
use crate::app_state::{
    ChainEditorDraft, ConfirmDialogState, HacAppState, ImportDraft, NavPage, NodeEditorDraft,
};
use crate::commands::AppCommand;

fn effective_sort_mode(state: &HacAppState) -> &str {
    let raw = state
        .proxy_sort_local
        .as_deref()
        .unwrap_or(state.settings.proxy_sort_mode.as_str())
        .trim();
    if raw.eq_ignore_ascii_case("latency") {
        "latency"
    } else if raw.eq_ignore_ascii_case("name") {
        "name"
    } else {
        "default"
    }
}

fn effective_search_query(state: &HacAppState) -> &str {
    let from_edit = state.proxy_search_edit.text.trim();
    if !from_edit.is_empty() {
        from_edit
    } else {
        state.proxy_search.trim()
    }
}

fn latency_sort_rank(ms: i64) -> (u8, i64) {
    if ms > 0 {
        (0, ms)
    } else if ms < 0 {
        (1, i64::MAX)
    } else {
        (2, i64::MAX)
    }
}

fn effective_group_filter(state: &HacAppState) -> i64 {
    let raw = state.proxy_group_filter;
    if raw > 0 && !state.groups.is_empty() && !state.groups.iter().any(|g| g.id == raw) {
        0
    } else {
        raw.max(0)
    }
}

/// Computes filtered & sorted `(profile_id, original_index)` pairs without cloning `ProxyProfile`s.
fn compute_visible_nodes(state: &HacAppState) -> Vec<(i64, usize)> {
    let group_filter = effective_group_filter(state);
    let query = effective_search_query(state).to_lowercase();
    let sort_mode = effective_sort_mode(state);

    let group_names: HashMap<i64, String> = if query.is_empty() {
        HashMap::new()
    } else {
        state
            .groups
            .iter()
            .map(|g| (g.id, g.name.to_lowercase()))
            .collect()
    };

    let mut matched: Vec<(i64, usize)> = state
        .profiles
        .iter()
        .enumerate()
        .filter(|(_, p)| {
            if group_filter > 0 && p.group_id != group_filter {
                return false;
            }
            if query.is_empty() {
                return true;
            }
            p.name.to_lowercase().contains(&query)
                || p.protocol.to_lowercase().contains(&query)
                || p.config.server.to_lowercase().contains(&query)
                || group_names
                    .get(&p.group_id)
                    .is_some_and(|gn| gn.contains(&query))
        })
        .map(|(idx, p)| (p.id, idx))
        .collect();

    match sort_mode {
        "latency" => {
            matched.sort_by(|&(_, a), &(_, b)| {
                let pa = &state.profiles[a];
                let pb = &state.profiles[b];
                latency_sort_rank(pa.latency_ms)
                    .cmp(&latency_sort_rank(pb.latency_ms))
                    .then_with(|| pa.order_index.cmp(&pb.order_index))
                    .then_with(|| pa.id.cmp(&pb.id))
            });
        }
        "name" => {
            matched.sort_by(|&(_, a), &(_, b)| {
                let pa = &state.profiles[a];
                let pb = &state.profiles[b];
                pa.name
                    .to_lowercase()
                    .cmp(&pb.name.to_lowercase())
                    .then_with(|| pa.id.cmp(&pb.id))
            });
        }
        _ => {
            matched.sort_by(|&(_, a), &(_, b)| {
                let pa = &state.profiles[a];
                let pb = &state.profiles[b];
                pa.order_index
                    .cmp(&pb.order_index)
                    .then_with(|| pa.id.cmp(&pb.id))
                    .then_with(|| Ordering::Equal)
            });
        }
    }

    matched
}

fn find_profile(state: &HacAppState, id: i64, hint_idx: usize) -> Option<&ProxyProfile> {
    state
        .profiles
        .get(hint_idx)
        .filter(|p| p.id == id)
        .or_else(|| state.profiles.iter().find(|p| p.id == id))
}

fn group_filter_pill<M>(
    theme: &HacTheme,
    key: impl Into<String>,
    label: impl Into<String>,
    count: Option<usize>,
    active: bool,
    live_dot: bool,
    on_press: impl rune::IntoPressHandler<M>,
) -> El {
    let t = &theme.tokens;
    let label_str = label.into();
    let bg = if active { t.primary } else { t.card };
    let fg = if active { t.on_primary } else { t.text_muted };
    let border = if active {
        Color::TRANSPARENT
    } else {
        t.card_border
    };

    let mut pill = row()
        .key(key.into())
        .role("tab")
        .label(label_str.clone())
        .a11y_selected(active)
        .focusable(true)
        .cursor(Cursor::Pointer)
        .px(13.0)
        .py(6.0)
        .gap(6.0)
        .center_y()
        .radius(t.radii.pill)
        .fill(bg)
        .border(1.0, border)
        .on_press(on_press);

    if active {
        pill = pill.hover_brightness(0.92);
    } else {
        pill = pill.hover_fill(t.hover).press_fill(t.pressed);
    }

    if live_dot && !active {
        pill = pill.child(status_dot(t.primary, 6.0));
    }
    pill = pill.child(
        text(label_str)
            .font(if active {
                theme.ty.caption_medium
            } else {
                theme.ty.caption
            })
            .color(fg)
            .single_line(),
    );
    if let Some(n) = count {
        pill = pill.child(
            text(n.to_string())
                .font(theme.ty.mono_sm)
                .color(if active {
                    t.on_primary.alpha(0.82)
                } else {
                    t.text_faint
                })
                .single_line(),
        );
    }
    pill
}

fn build_node_card(
    state: &HacAppState,
    profile: &ProxyProfile,
    active_id: i64,
    theme: &HacTheme,
    s: &'static UiStrings,
    cell_w: f32,
) -> El {
    let t = &theme.tokens;
    let pid = profile.id;
    let selected = pid == active_id;
    let testing = state.testing_profile_ids.contains(&pid);
    let cc = infer_country_code_from_node_name(&profile.name).unwrap_or("--");
    let total_bytes = profile
        .tx_bytes
        .max(0)
        .saturating_add(profile.rx_bytes.max(0)) as u64;
    let is_chain = profile.protocol.trim().eq_ignore_ascii_case("CHAIN");
    let server_label = if is_chain {
        let hops = profile
            .config
            .chain_hops
            .as_ref()
            .map(|h| h.len())
            .unwrap_or(0);
        format!("Chain ({hops} hops)")
    } else if profile.config.server.trim().is_empty() {
        "--".to_string()
    } else {
        format!("{}:{}", profile.config.server, profile.config.server_port)
    };

    // Exact Electron sRGB selected tint: `color-mix(in srgb, primary 11%, card)`
    let fill = if selected {
        rune_kit::over(t.primary.alpha(0.11), t.card)
    } else {
        t.card
    };
    let border = if selected {
        t.primary_border
    } else {
        t.card_border
    };

    // Clickable upper identity region (keeps `node-select-{pid}` test key)
    let mut name_row = row().w_full().center_y().gap(8.0);
    if selected {
        name_row = name_row.child(status_dot(t.primary, 6.0));
    }
    name_row = name_row
        .child(country_flag_svg(theme, cc, 24.0, 16.0))
        .child(
            text(profile.name.clone())
                .font(if selected {
                    theme.ty.row_title_medium
                } else {
                    theme.ty.row_title
                })
                .color(if selected { t.primary } else { t.text })
                .truncate()
                .grow(1.0),
        );

    let select_region = col()
        .key(format!("node-select-{pid}"))
        .role("button")
        .label(profile.name.clone())
        .a11y_selected(selected)
        .focusable(true)
        .cursor(Cursor::Pointer)
        .w_full()
        .gap(5.0)
        .radius(10.0)
        .padding(4.0)
        .hover_fill(if selected {
            Color::TRANSPARENT
        } else {
            t.hover
        })
        .on_press(move |st: &mut HacAppState| {
            st.dispatch(AppCommand::SelectNode(pid));
        })
        .child(name_row)
        .child(
            text(server_label)
                .font(theme.ty.mono_sm)
                .color(t.text_muted)
                .truncate(),
        );

    let profile_for_edit = profile.clone();
    let delete_name = profile.name.clone();

    let mut left_meta = row()
        .center_y()
        .gap(6.0)
        .child(protocol_color_badge(theme, &profile.protocol))
        .child(latency_pill(
            theme,
            format!("node-ping-{pid}"),
            profile.latency_ms,
            testing,
            s.timeout,
            Some(move |st: &mut HacAppState| {
                st.testing_profile_ids.insert(pid);
                st.dispatch(AppCommand::TestNode(pid));
            }),
        ));
    if !selected && total_bytes > 0 {
        left_meta = left_meta.child(
            text(format_bytes(total_bytes))
                .font(theme.ty.micro)
                .color(t.text_faint)
                .single_line(),
        );
    }

    let footer = row()
        .w_full()
        .center_y()
        .justify_between()
        .gap(6.0)
        .child(left_meta)
        .child(
            row()
                .center_y()
                .gap(2.0)
                .child(micro_icon_button(
                    theme,
                    format!("node-edit-{pid}"),
                    HacGlyph::Edit,
                    s.edit,
                    false,
                    false,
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
                            });
                        } else {
                            st.open_node_editor(NodeEditorDraft::from_profile(&profile_for_edit));
                        }
                    },
                ))
                .child(micro_icon_button(
                    theme,
                    format!("node-share-{pid}"),
                    HacGlyph::Export,
                    s.copy_share_link,
                    false,
                    false,
                    move |st: &mut HacAppState| {
                        st.dispatch(AppCommand::ExportSingleNode(pid));
                    },
                ))
                .child(micro_icon_button(
                    theme,
                    format!("node-del-{pid}"),
                    HacGlyph::Delete,
                    s.delete,
                    true,
                    false,
                    move |st: &mut HacAppState| {
                        st.open_confirm(ConfirmDialogState {
                            title: s.delete.to_string(),
                            description: delete_name.clone(),
                            confirm_label: s.delete.to_string(),
                            destructive: true,
                            on_confirm: AppCommand::DeleteNode(pid),
                        });
                    },
                )),
        );

    col()
        .w(cell_w)
        .h(108.0)
        .px(14.0)
        .py(11.0)
        .gap(6.0)
        .justify_between()
        .radius(t.radii.node)
        .continuous_corners()
        .fill(fill)
        .border(if selected { 1.4 } else { 1.0 }, border)
        .child(select_region)
        .child(footer)
}

pub fn view_proxies(
    state: &HacAppState,
    theme: &HacTheme,
    s: &'static UiStrings,
    cx: &mut Cx<HacAppState>,
    layer: &mut Vec<El>,
) -> El {
    let filter_gid = effective_group_filter(state);
    let active_group_id = if filter_gid > 0 {
        filter_gid
    } else {
        state.settings.selected_group_id
    };
    let visible = compute_visible_nodes(state);
    let visible_count = visible.len();
    let total_count = state.profiles.len();

    // Group filter pill strip (Nodes/PolicyGroups switcher + All + each ProxyGroup)
    let mut group_counts: HashMap<i64, usize> = HashMap::new();
    for p in &state.profiles {
        *group_counts.entry(p.group_id).or_insert(0) += 1;
    }

    let subtab_switch = prism_segmented_control(
        theme,
        "proxies-subtab-seg",
        &[
            SegmentOption::with_glyph(s.nav_proxies, HacGlyph::Proxies),
            SegmentOption::with_glyph(s.nav_policy_groups, HacGlyph::RuleSets),
        ],
        0,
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

    let mut group_pills = Vec::with_capacity(state.groups.len() + 2);
    group_pills.push(subtab_switch);
    group_pills.push(group_filter_pill(
        theme,
        "proxies-group-all",
        s.filter_all,
        Some(total_count),
        filter_gid == 0,
        false,
        |st: &mut HacAppState| {
            st.proxy_group_filter = 0;
        },
    ));
    let mut sorted_groups: Vec<_> = state.groups.iter().collect();
    sorted_groups.sort_by_key(|g| (g.order_index, g.id));
    for g in sorted_groups {
        let gid = g.id;
        let count = group_counts.get(&gid).copied().unwrap_or(0);
        let is_live = gid == state.settings.selected_group_id && state.is_running();
        group_pills.push(group_filter_pill(
            theme,
            format!("proxies-group-{gid}"),
            g.name.clone(),
            Some(count),
            filter_gid == gid,
            is_live,
            move |st: &mut HacAppState| {
                st.proxy_group_filter = gid;
            },
        ));
    }

    // Search + Sort + Clear Latencies on right (compact utility actions live in TitleBar)
    let sort_options = [
        SelectOption::new("default", s.sort_default),
        SelectOption::new("latency", s.sort_latency),
        SelectOption::new("name", s.sort_name),
    ];
    let current_sort = effective_sort_mode(state);
    let sort_select = Select::options("proxies-sort-select", sort_options)
        .appearance(SelectAppearance::Field)
        .control_size(ControlSize::Regular)
        .width(142.0)
        .current(Some(current_sort))
        .open_state(
            &state.select_states.proxy_sort_mode,
            |st: &mut HacAppState| &mut st.select_states.proxy_sort_mode,
        )
        .on_choose(|st: &mut HacAppState, id: &str, _| {
            st.proxy_sort_local = Some(id.to_string());
            st.settings.proxy_sort_mode = id.to_string();
            let next = st.settings.clone();
            st.dispatch(AppCommand::SaveSettings {
                settings: Box::new(next),
                fields: vec!["proxySortMode".to_string()],
                reload_if_running: false,
            });
        })
        .build(&theme.kit, layer);

    let search = el().w(210.0).child(search_pill(
        theme,
        "proxies-search-bar",
        s.search_placeholder,
        false,
        &state.proxy_search_edit,
        |st: &mut HacAppState| &mut st.proxy_search_edit,
    ));

    let toolbar = prism_toolbar(
        group_pills,
        vec![
            search,
            sort_select,
            prism_top_icon_button(
                theme,
                "proxies-clear-latencies",
                HacGlyph::Reset,
                s.clear_test_results,
                false,
                visible_count == 0,
                move |st: &mut HacAppState| st.dispatch(AppCommand::ClearLatencies(filter_gid)),
            ),
        ],
    );

    let body = if visible_count == 0 {
        empty_state(
            theme,
            s.no_nodes_yet,
            s.no_nodes_hint,
            Some(
                row()
                    .center_y()
                    .flex_wrap()
                    .gap(10.0)
                    .child(prism_pill_button(
                        theme,
                        "proxies-empty-import",
                        s.import_dialog_title,
                        Some(HacGlyph::Clipboard),
                        PrismButtonVariant::Primary,
                        PrismButtonSize::Md,
                        false,
                        move |st: &mut HacAppState| {
                            st.open_import_dialog(ImportDraft {
                                group_id: filter_gid.max(0),
                                ..Default::default()
                            });
                        },
                    ))
                    .child(prism_pill_button(
                        theme,
                        "proxies-empty-qr",
                        s.import_qr_code,
                        Some(HacGlyph::QrCode),
                        PrismButtonVariant::Secondary,
                        PrismButtonSize::Md,
                        false,
                        move |st: &mut HacAppState, tx: &mut Tx| {
                            st.read_qr_clipboard(tx, filter_gid.max(0));
                        },
                    ))
                    .child(prism_pill_button(
                        theme,
                        "proxies-empty-add",
                        s.add_node,
                        Some(HacGlyph::Add),
                        PrismButtonVariant::Secondary,
                        PrismButtonSize::Md,
                        false,
                        move |st: &mut HacAppState| {
                            st.open_node_editor(NodeEditorDraft {
                                group_id: active_group_id.max(0),
                                protocol: "VLESS".to_string(),
                                server_port: "443".to_string(),
                                ..Default::default()
                            });
                        },
                    )),
            ),
        )
    } else {
        // Responsive column width & bounded scroll viewport for O(visible) `El::virtual_grid`
        let (win_w, win_h) = cx.window_size();
        let avail_w = (state.stage_width(win_w) - 56.0).max(260.0);
        let gap = 12.0_f32;
        let cols = if state.settings.proxy_grid_columns > 0 {
            (state.settings.proxy_grid_columns as usize).clamp(1, 5)
        } else {
            ((avail_w + gap) / 278.0).floor().clamp(1.0, 4.0) as usize
        };
        let cell_w = ((avail_w - gap * (cols.saturating_sub(1) as f32)) / cols as f32)
            .floor()
            .max(210.0);
        let viewport_h = (win_h - 156.0).clamp(360.0, 980.0);

        let active_id = if state.status.active_profile_id > 0 {
            state.status.active_profile_id
        } else {
            state.settings.selected_profile_id
        };

        let mut key_hasher = std::collections::hash_map::DefaultHasher::new();
        filter_gid.hash(&mut key_hasher);
        current_sort.hash(&mut key_hasher);
        visible_count.hash(&mut key_hasher);
        for &(id, _) in &visible {
            id.hash(&mut key_hasher);
        }
        let keys_version = key_hasher.finish();

        let visible_rc = Rc::new(visible);
        let keys_rc = Rc::clone(&visible_rc);
        let build_rc = Rc::clone(&visible_rc);
        let theme_owned = theme.clone();

        col()
            .key("proxies-virtual-viewport")
            .w_full()
            .h(viewport_h)
            .scroll(ScrollSpec {
                stick_bottom: false,
            })
            .child(
                col()
                    .key("proxies-virtual-grid")
                    .w_full()
                    .gap(gap)
                    .virtual_grid_cols(cols)
                    .virtual_grid(
                        visible_count,
                        (cell_w, 108.0),
                        move |_st: &HacAppState, i: usize| {
                            let id = keys_rc.get(i).map(|&(pid, _)| pid).unwrap_or(i as i64);
                            Cow::Owned(format!("node-card-{id}"))
                        },
                        move |st: &HacAppState, i: usize| {
                            let Some(&(pid, hint_idx)) = build_rc.get(i) else {
                                return el().size(cell_w, 108.0);
                            };
                            let Some(profile) = find_profile(st, pid, hint_idx) else {
                                return el().size(cell_w, 108.0);
                            };
                            build_node_card(st, profile, active_id, &theme_owned, s, cell_w)
                        },
                    )
                    .virtual_rows_version(keys_version),
            )
    };

    col()
        .w_full()
        .gap(12.0)
        .child(toolbar)
        .child(body)
        .child(spacer())
}
