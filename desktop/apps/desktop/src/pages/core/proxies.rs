//! Proxies screen: 1:1 Electron `ProxiesPage.tsx` rebuild matching Images 1 & 3 pixel-for-pixel:
//! - Mode strictly controlled by Settings (`policy_groups_enabled`): Node Mode OR Policy Group Mode
//!   (no mixed switcher pills on ProxiesPage)
//! - Clean group pill strip showing ONLY real subscription/local groups (no `"全部"` tab, no counts;
//!   tiny primary dot `•` on the inactive group holding the active outbound node)
//! - Right toolbar: pure capsule `search_pill` + pill `prism_select` sort dropdown
//! - O(visible) 4-column `El::virtual_grid` of quiet 2-row cards:
//!   Row 1: optional selected blue dot + muted 2-letter region code + node name + `•••` popover menu
//!   Row 2: plain muted gray protocol label on left + plain semantic latency readout on right
//!   (no colorful flags, no hostname clutter except 1-col list/CHAIN, no colored borders or pills).

use std::borrow::Cow;
use std::cmp::Ordering;
use std::collections::HashMap;
use std::hash::{Hash, Hasher};
use std::rc::Rc;

use hacbox_core_client::ProxyProfile;
use hacbox_ui::{
    HacGlyph, HacTheme, Placement, PrismButtonSize, PrismButtonVariant, PrismMenuItem,
    PrismSelectOption, ResolvedLocale, UiStrings, empty_state, hac_icon,
    infer_country_code_from_node_name, prism_pill_button, prism_popover_menu, prism_select,
    prism_toolbar, protocol_short_tag, search_pill, status_dot,
};
use rune::{Color, Cursor, Cx, El, ScrollSpec, col, el, row, spacer, text};

use crate::app_state::{
    ChainEditorDraft, ConfirmDialogState, HacAppState, ImportDraft, NodeEditorDraft,
};
use crate::commands::AppCommand;

fn effective_sort_mode(state: &HacAppState) -> &str {
    let raw = state
        .proxy_sort_local
        .as_deref()
        .unwrap_or(state.settings.proxy_sort_mode.as_str())
        .trim();
    if raw.eq_ignore_ascii_case("latency") || raw.eq_ignore_ascii_case("LATENCY_ASC") {
        "latency"
    } else if raw.eq_ignore_ascii_case("name") || raw.eq_ignore_ascii_case("NAME_ASC") {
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

/// Decodes any pair of Unicode Regional Indicator flag characters (`🇦🇷` -> `"AR"`, `🇮🇳` -> `"IN"`)
/// directly into an ISO-3166 2-letter uppercase country code.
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

/// Detects a leading explicit 2-letter uppercase ISO country prefix (`"AR 阿根廷 01"`, `"IN 印度"`),
/// skipping common non-country tokens (`"SS"`, `"WG"`, `"IP"`, `"V2"`, `"IE"`).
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

/// Strips raw Unicode regional-indicator flag codepoints (`U+1F1E6..=U+1F1FF`) and avoids
/// duplicating a leading `"CC "` country prefix when we already display the muted 2-letter code.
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

/// Computes filtered & sorted `(profile_id, original_index)` pairs without cloning `ProxyProfile`s.
fn compute_visible_nodes(state: &HacAppState, group_filter: i64) -> Vec<(i64, usize)> {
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
    active: bool,
    live_dot: bool,
    on_press: impl rune::IntoPressHandler<M>,
) -> El {
    let t = &theme.tokens;
    let label_str = label.into();
    let bg = if active { t.primary } else { t.card };
    let fg = if active { t.on_primary } else { t.text_muted };

    let mut pill = row()
        .key(key.into())
        .role("tab")
        .label(label_str.clone())
        .a11y_selected(active)
        .focusable(true)
        .cursor(Cursor::Pointer)
        .h(34.0)
        .px(14.0)
        .gap(6.0)
        .center_y()
        .radius(t.radii.pill)
        .fill(bg)
        .on_press(on_press);

    if active {
        pill = pill.hover_brightness(0.92);
    } else {
        pill = pill
            .border(1.0, t.divider)
            .hover_fill(t.hover)
            .press_fill(t.pressed);
    }

    if live_dot && !active {
        pill = pill.child(status_dot(t.primary, 6.0));
    }
    pill.child(
        text(label_str)
            .font(if active {
                theme.ty.caption_medium
            } else {
                theme.ty.caption
            })
            .color(fg)
            .single_line(),
    )
}

fn node_latency_display(
    theme: &HacTheme,
    latency_ms: i64,
    testing: bool,
    timeout_label: &str,
) -> (String, Color) {
    let t = &theme.tokens;
    if testing {
        return ("…".to_string(), t.text_faint);
    }
    if latency_ms > 0 {
        let color = if latency_ms < 350 {
            t.green
        } else if latency_ms < 800 {
            t.amber
        } else {
            t.red
        };
        (format!("{latency_ms}ms"), color)
    } else if latency_ms == 0 {
        (timeout_label.to_string(), t.text_faint)
    } else {
        ("--".to_string(), t.text_faint)
    }
}

#[allow(clippy::too_many_arguments)]
fn build_node_card(
    state: &HacAppState,
    profile: &ProxyProfile,
    active_id: i64,
    cols: usize,
    theme: &HacTheme,
    s: &'static UiStrings,
    cell_w: f32,
    cell_h: f32,
) -> El {
    let t = &theme.tokens;
    let pid = profile.id;
    let is_direct = state
        .settings
        .outbound_mode
        .trim()
        .eq_ignore_ascii_case("DIRECT");
    let selected = !is_direct && pid == active_id;
    let testing = state.testing_profile_ids.contains(&pid);
    let is_chain = profile.protocol.trim().eq_ignore_ascii_case("CHAIN");
    let (region_code, display_name) = split_region_code_and_name(&profile.name);

    let fill = if selected {
        rune_kit::over(t.primary.alpha(0.11), t.card)
    } else {
        t.card
    };

    // Row 1: optional selected dot + muted 2-letter region code + node name | `•••` popover button
    let mut title_left = row()
        .key(format!("node-select-{pid}"))
        .role("button")
        .label(profile.name.clone())
        .a11y_selected(selected)
        .focusable(true)
        .cursor(Cursor::Pointer)
        .grow(1.0)
        .shrink()
        .min_w(0.0)
        .center_y()
        .gap(6.0)
        .on_press(move |st: &mut HacAppState| {
            st.dispatch(AppCommand::SelectNode(pid));
        });

    if selected {
        title_left = title_left.child(status_dot(t.primary, 6.0));
    }
    if let Some(cc) = region_code {
        title_left = title_left.child(
            text(cc)
                .font(theme.ty.badge)
                .color(if selected {
                    t.primary.alpha(0.75)
                } else {
                    t.text_muted
                })
                .single_line(),
        );
    }
    title_left = title_left.child(
        text(display_name)
            .font(if selected {
                theme.ty.row_title_medium
            } else {
                theme.ty.row_title
            })
            .color(if selected { t.primary } else { t.text })
            .truncate()
            .grow(1.0),
    );

    let more_key = format!("node-more-{pid}");
    let more_open = state.is_popover_open(&more_key);
    let more_btn = el()
        .key(more_key.clone())
        .role("button")
        .label(s.edit)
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
        .on_press(move |st: &mut HacAppState| {
            st.toggle_popover(more_key.clone());
        })
        .child(hac_icon(HacGlyph::More, 14.0, t.text_muted, false));

    let row_top = row()
        .key("top")
        .w_full()
        .center_y()
        .justify_between()
        .gap(6.0)
        .child(title_left)
        .child(more_btn);

    // Optional detail line ONLY in 1-column list view or CHAIN nodes (1:1 Electron `ProxiesPage.tsx`)
    let detail_line = if cols == 1 || is_chain {
        let subtitle = if is_chain {
            let hops = profile
                .config
                .chain_hops
                .as_ref()
                .map(|h| h.len())
                .unwrap_or(0);
            match s.locale {
                ResolvedLocale::En => format!("{hops} hops"),
                _ => format!("{hops} 跳"),
            }
        } else if profile.config.server.trim().is_empty() {
            "--".to_string()
        } else {
            format!("{}:{}", profile.config.server, profile.config.server_port)
        };
        Some(
            text(subtitle)
                .key("detail")
                .font(theme.ty.mono_sm)
                .color(t.text_muted)
                .truncate(),
        )
    } else {
        None
    };

    // Row 2: plain muted gray protocol label on left | plain semantic latency text on right
    let (lat_text, lat_color) = node_latency_display(theme, profile.latency_ms, testing, s.timeout);
    let latency_btn = el()
        .key(format!("node-ping-{pid}"))
        .role("button")
        .label(lat_text.clone())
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
        .child(
            text(lat_text)
                .font(theme.ty.mono_sm)
                .color(lat_color)
                .single_line(),
        );

    let row_bottom = row()
        .key("bottom")
        .w_full()
        .center_y()
        .justify_between()
        .gap(8.0)
        .child(
            text(protocol_short_tag(&profile.protocol))
                .font(theme.ty.caption)
                .color(t.text_muted)
                .truncate(),
        )
        .child(latency_btn);

    let mut card = col()
        .w(cell_w)
        .h(cell_h)
        .px(16.0)
        .py(12.0)
        .justify_between()
        .radius(t.radii.node)
        .continuous_corners()
        .fill(fill)
        .border(1.0, t.card_border)
        .child(row_top);

    if let Some(detail) = detail_line {
        card = card.child(detail);
    }
    card = card.child(row_bottom);

    if is_direct {
        card = card.opacity(0.68);
    }
    card
}

/// Mounts the open node card `•••` popover menu into `layer` (`O(1)` lookup outside `virtual_grid`).
fn mount_open_node_menu(
    state: &HacAppState,
    theme: &HacTheme,
    s: &'static UiStrings,
    layer: &mut Vec<El>,
) {
    let Some(open_key) = state.active_popover.as_deref() else {
        return;
    };
    let Some(pid_str) = open_key.strip_prefix("node-more-") else {
        return;
    };
    let Ok(pid) = pid_str.parse::<i64>() else {
        return;
    };
    let Some(profile) = state.profiles.iter().find(|p| p.id == pid) else {
        return;
    };

    let test_label = match s.locale {
        ResolvedLocale::En => "Test Latency",
        ResolvedLocale::ZhTw => "測試延遲",
        ResolvedLocale::ZhCn => "测试延迟",
    };

    let profile_for_edit = profile.clone();
    let delete_name = profile.name.clone();
    let items = vec![
        PrismMenuItem::new(
            format!("node-menu-test-{pid}"),
            test_label,
            move |st: &mut HacAppState| {
                st.testing_profile_ids.insert(pid);
                st.dispatch(AppCommand::TestNode(pid));
            },
        )
        .glyph(HacGlyph::Bolt),
        PrismMenuItem::new(
            format!("node-edit-{pid}"),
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
            format!("node-share-{pid}"),
            s.copy_share_link,
            move |st: &mut HacAppState| {
                st.dispatch(AppCommand::ExportSingleNode(pid));
            },
        )
        .glyph(HacGlyph::Copy),
        PrismMenuItem::new(
            format!("node-del-{pid}"),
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

pub fn view_proxies(
    state: &HacAppState,
    theme: &HacTheme,
    s: &'static UiStrings,
    cx: &mut Cx<HacAppState>,
    layer: &mut Vec<El>,
) -> El {
    // Mode split strictly controlled by Settings (`policy_groups_enabled`):
    // NEVER mix a Node | Policy switcher bar into ProxiesPage.
    if state.settings.policy_groups_enabled.unwrap_or(false) {
        return super::policy_groups::view_policy_groups(state, theme, s, cx, layer);
    }

    let filter_gid = state.effective_proxy_group_id();
    let active_outbound_gid = state.active_outbound_group_id();
    let visible = compute_visible_nodes(state, filter_gid);
    let visible_count = visible.len();

    // Left toolbar: ONLY real subscription/local group pills (NO "全部" tab, NO numeric counts!)
    let mut sorted_groups: Vec<_> = state.groups.iter().collect();
    sorted_groups.sort_by_key(|g| (g.order_index, g.id));
    let show_live_dot = sorted_groups.len() > 1;

    let mut group_pills = Vec::with_capacity(sorted_groups.len());
    for g in sorted_groups {
        let gid = g.id;
        let is_live = show_live_dot && gid == active_outbound_gid;
        group_pills.push(group_filter_pill(
            theme,
            format!("proxies-group-{gid}"),
            g.name.clone(),
            filter_gid == gid,
            is_live,
            move |st: &mut HacAppState| {
                st.proxy_group_filter = gid;
            },
        ));
    }

    // Right toolbar: smooth white capsule search bar + unified pill `prism_select` sort dropdown
    let sort_options = [
        PrismSelectOption::new("default", s.sort_default),
        PrismSelectOption::new("latency", s.sort_latency),
        PrismSelectOption::new("name", s.sort_name),
    ];
    let current_sort = effective_sort_mode(state);
    let sort_select = prism_select(
        theme,
        "proxies-sort-select",
        s.sort_default,
        &sort_options,
        current_sort,
        state.is_popover_open("proxies-sort-select"),
        true,
        Placement::BottomEnd,
        |st: &mut HacAppState| st.toggle_popover("proxies-sort-select"),
        |st: &mut HacAppState, id: &str| {
            st.proxy_sort_local = Some(id.to_string());
            st.settings.proxy_sort_mode = id.to_string();
            let next = st.settings.clone();
            st.dispatch(AppCommand::SaveSettings {
                settings: Box::new(next),
                fields: vec!["proxySortMode".to_string()],
                reload_if_running: false,
            });
        },
        |st: &mut HacAppState| st.close_popover(),
        layer,
    );

    let search = el().w(220.0).child(search_pill(
        theme,
        "proxies-search-bar",
        s.search_placeholder,
        false,
        &state.proxy_search_edit,
        |st: &mut HacAppState| &mut st.proxy_search_edit,
    ));

    let toolbar = prism_toolbar(group_pills, vec![search, sort_select]);

    // Mount open node card `•••` popover menu if active
    mount_open_node_menu(state, theme, s, layer);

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
                        move |st: &mut HacAppState| {
                            st.open_qr_import(filter_gid.max(0));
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
                                group_id: filter_gid.max(0),
                                protocol: "VLESS".to_string(),
                                server_port: "443".to_string(),
                                ..Default::default()
                            });
                        },
                    )),
            ),
        )
    } else {
        // 1:1 Electron 4-column fluid grid (`minItemWidth: 205`, default 4 cols at 1280px)
        let (win_w, win_h) = cx.window_size();
        let avail_w = (state.stage_width(win_w) - 56.0).max(240.0);
        let gap = 12.0_f32;
        let preferred_cols = state.effective_proxy_grid_columns();
        let max_fit = ((avail_w + gap) / (205.0 + gap)).floor().max(1.0) as usize;
        let cols = preferred_cols.min(max_fit).max(1);
        let cell_w = ((avail_w - gap * (cols.saturating_sub(1) as f32)) / cols as f32)
            .floor()
            .max(200.0);
        let cell_h = if cols == 1 { 98.0 } else { 82.0 };
        let viewport_h = (win_h - 150.0).clamp(360.0, 980.0);

        let active_id = if state.status.active_profile_id > 0 {
            state.status.active_profile_id
        } else {
            state.settings.selected_profile_id
        };

        let mut key_hasher = std::collections::hash_map::DefaultHasher::new();
        filter_gid.hash(&mut key_hasher);
        current_sort.hash(&mut key_hasher);
        cols.hash(&mut key_hasher);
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
                        (cell_w, cell_h),
                        move |_st: &HacAppState, i: usize| {
                            let id = keys_rc.get(i).map(|&(pid, _)| pid).unwrap_or(i as i64);
                            Cow::Owned(format!("node-card-{id}"))
                        },
                        move |st: &HacAppState, i: usize| {
                            let Some(&(pid, hint_idx)) = build_rc.get(i) else {
                                return el().size(cell_w, cell_h);
                            };
                            let Some(profile) = find_profile(st, pid, hint_idx) else {
                                return el().size(cell_w, cell_h);
                            };
                            build_node_card(
                                st,
                                profile,
                                active_id,
                                cols,
                                &theme_owned,
                                s,
                                cell_w,
                                cell_h,
                            )
                        },
                    )
                    .virtual_rows_version(keys_version),
            )
    };

    col()
        .w_full()
        .gap(14.0)
        .child(toolbar)
        .child(body)
        .child(spacer())
}
