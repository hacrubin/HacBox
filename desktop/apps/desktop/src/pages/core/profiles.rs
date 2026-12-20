//! Profiles & Subscriptions screen: 1:1 Electron `ProfilesPage.tsx` rebuild featuring:
//! - TitleBar owns the 5 page actions (`Refresh All`, `Overrides` [Policy], `QR`, `Clipboard`,
//!   `+ Add Subscription`) — zero redundant in-page toolbar
//! - Responsive 1/2/3-column fluid grid (`minItemWidth: 350`, `radius: 24`)
//! - Whole card clickable: inactive activates group; active jumps to `Proxies` viewing that group
//! - Quiet borderless active tint (`over(primary 7%, card)` + neutral `card_border`, zero colored border)
//! - Clean header actions: `✓ 当前` primary pill (if active) + circular `Sync` (if sub) +
//!   `•••` `prism_popover_menu` (`查看节点`, `导入到此分组`, `扫码导入`, `编辑` -> dedicated lossless
//!   `GroupEditor`, `复制订阅链接`, `配置覆写` [Policy], divider, red `删除`).

use std::collections::HashMap;

use hacbox_core_client::ProxyGroup;
use hacbox_ui::{
    HacGlyph, HacTheme, Placement, PrismButtonSize, PrismButtonVariant, PrismMenuItem, UiStrings,
    empty_state, format_bytes, format_timestamp_date, format_timestamp_datetime, hac_icon,
    prism_pill_button, prism_popover_menu, profile_traffic_bar, tiny_tag_pill,
};
use rune::{Cursor, Cx, El, Tx, col, el, row, text};

use super::micro_icon_button;
use crate::app_state::{
    ConfirmDialogState, GroupEditorDraft, HacAppState, ImportDraft, NavPage, OverridesDraft,
};
use crate::commands::AppCommand;

fn is_subscription(g: &ProxyGroup) -> bool {
    g.group_type.trim().eq_ignore_ascii_case("SUBSCRIPTION")
        || g.subscription_url
            .as_deref()
            .is_some_and(|u| !u.trim().is_empty())
}

fn truncate_url(url: &str, max_chars: usize) -> String {
    let trimmed = url.trim();
    if trimmed.chars().count() <= max_chars {
        trimmed.to_string()
    } else {
        let prefix: String = trimmed.chars().take(max_chars.saturating_sub(1)).collect();
        format!("{prefix}…")
    }
}

fn bound_routing_profile_name<'a>(state: &'a HacAppState, group: &ProxyGroup) -> Option<&'a str> {
    let pid = group
        .routing_profile_id
        .as_deref()
        .map(str::trim)
        .filter(|id| !id.is_empty())?;
    state
        .routing_profiles
        .iter()
        .find(|rp| rp.id == pid)
        .map(|rp| rp.name.as_str())
        .filter(|n| !n.trim().is_empty())
}

fn build_profile_card(
    state: &HacAppState,
    group: &ProxyGroup,
    node_count: usize,
    active: bool,
    theme: &HacTheme,
    s: &'static UiStrings,
) -> El {
    let t = &theme.tokens;
    let gid = group.id;
    let is_sub = is_subscription(group);
    let more_key = format!("prof-more-{gid}");
    let more_open = state.is_popover_open(&more_key);

    let card_fill = if active {
        rune_kit::over(t.primary.alpha(0.07), t.card)
    } else {
        t.card
    };

    let icon_well = el()
        .size(40.0, 40.0)
        .radius(13.0)
        .continuous_corners()
        .fill(if active { t.primary_soft } else { t.block })
        .center()
        .child(hac_icon(
            if is_sub {
                HacGlyph::Cloud
            } else {
                HacGlyph::Folder
            },
            20.0,
            if active { t.primary } else { t.text_muted },
            active,
        ))
        .a11y_hidden();

    let mut meta_pills = row()
        .center_y()
        .flex_wrap()
        .gap(6.0)
        .child(
            text(s.nodes_count(node_count))
                .font(theme.ty.caption)
                .color(t.text_muted)
                .single_line(),
        )
        .child(tiny_tag_pill(
            theme,
            if is_sub {
                s.subscription_tag
            } else {
                s.local_group_tag
            },
            None,
        ));

    if is_sub
        && group
            .import_mode
            .as_deref()
            .is_some_and(|m| m.eq_ignore_ascii_case("full"))
        && state.settings.policy_groups_enabled.unwrap_or(false)
    {
        meta_pills = meta_pills.child(tiny_tag_pill(
            theme,
            s.profile_import_mode_full,
            Some(t.primary),
        ));
    }

    if is_sub && group.auto_update {
        let iv = group.auto_update_interval_hr.max(1);
        let iv_label = if iv >= 24 && iv % 24 == 0 {
            format!("{}d", iv / 24)
        } else {
            format!("{iv}h")
        };
        meta_pills = meta_pills.child(tiny_tag_pill(
            theme,
            format!("{} {iv_label}", s.auto_update_label),
            None,
        ));
    }

    if let Some(rp_name) = bound_routing_profile_name(state, group) {
        meta_pills = meta_pills.child(tiny_tag_pill(
            theme,
            format!("{}: {rp_name}", s.profile_bound_routing_badge),
            Some(t.primary),
        ));
    }

    let mut right_actions = row().center_y().gap(6.0);
    if active {
        right_actions = right_actions.child(
            row()
                .px(10.0)
                .py(4.0)
                .gap(4.0)
                .center_y()
                .radius(t.radii.pill)
                .fill(t.primary)
                .child(hac_icon(HacGlyph::Check, 11.0, t.on_primary, false))
                .child(
                    text(s.active_profile_badge)
                        .font(theme.ty.badge)
                        .color(t.on_primary)
                        .single_line(),
                ),
        );
    }

    if is_sub {
        right_actions = right_actions.child(micro_icon_button(
            theme,
            format!("prof-update-{gid}"),
            HacGlyph::Sync,
            s.refresh,
            false,
            false,
            move |st: &mut HacAppState| {
                st.close_popover();
                st.dispatch(AppCommand::UpdateSubscription(gid));
            },
        ));
    }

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
            rune::Color::TRANSPARENT
        })
        .hover_fill(if more_open { t.primary_soft } else { t.hover })
        .press_fill(t.pressed)
        .center()
        .on_press(move |st: &mut HacAppState| st.toggle_popover(more_key_press.clone()))
        .child(hac_icon(
            HacGlyph::More,
            15.0,
            if more_open { t.primary } else { t.text_muted },
            false,
        ));
    right_actions = right_actions.child(more_btn);

    let title_trigger = row()
        .key(format!("profile-card-select-{gid}"))
        .role("button")
        .label(group.name.clone())
        .a11y_selected(active)
        .focusable(true)
        .cursor(Cursor::Pointer)
        .grow(1.0)
        .shrink()
        .min_w(0.0)
        .center_y()
        .gap(12.0)
        .on_press(move |st: &mut HacAppState| {
            st.close_popover();
            if active {
                st.proxy_group_filter = gid;
                st.navigate(NavPage::Proxies);
            } else {
                st.dispatch(AppCommand::ActivateGroup(gid));
            }
        })
        .child(icon_well)
        .child(
            col()
                .grow(1.0)
                .shrink()
                .min_w(0.0)
                .gap(4.0)
                .child(
                    text(group.name.clone())
                        .font(theme.ty.row_title_medium)
                        .color(if active { t.primary } else { t.text })
                        .truncate(),
                )
                .child(meta_pills),
        );

    let header = row()
        .w_full()
        .center_y()
        .justify_between()
        .gap(10.0)
        .child(title_trigger)
        .child(right_actions);

    let mut card = col()
        .key(format!("profile-card-{gid}"))
        .w_full()
        .padding(20.0)
        .gap(14.0)
        .radius(t.radii.card_lg)
        .continuous_corners()
        .fill(card_fill)
        .hover_fill(if active { card_fill } else { t.hover })
        .border(1.0, t.card_border)
        .child(header);

    if is_sub {
        let used = group
            .upload_bytes
            .max(0)
            .saturating_add(group.download_bytes.max(0)) as u64;
        let has_quota = group.total_bytes > 0;
        let total = group.total_bytes.max(0) as u64;
        let remaining = total.saturating_sub(used);
        let ratio = if has_quota && total > 0 {
            (used as f64 / total as f64) as f32
        } else {
            0.0
        };

        let usage_line = if has_quota {
            row()
                .w_full()
                .center_y()
                .justify_between()
                .gap(8.0)
                .child(
                    text(format!(
                        "{}: {} / {}",
                        s.used_label,
                        format_bytes(used),
                        format_bytes(total)
                    ))
                    .font(theme.ty.mono_sm)
                    .color(t.text_muted)
                    .single_line(),
                )
                .child(
                    text(format!(
                        "{}: {}",
                        s.remaining_label,
                        format_bytes(remaining)
                    ))
                    .font(theme.ty.mono_sm)
                    .color(t.text)
                    .single_line(),
                )
        } else {
            row()
                .w_full()
                .center_y()
                .justify_between()
                .gap(8.0)
                .child(
                    text(s.unlimited_traffic)
                        .font(theme.ty.caption_medium)
                        .color(if active { t.primary } else { t.text_muted })
                        .single_line(),
                )
                .child(
                    text(if let Some(ref url) = group.subscription_url {
                        truncate_url(url, 34)
                    } else {
                        String::new()
                    })
                    .font(theme.ty.mono_sm)
                    .color(t.text_faint)
                    .truncate(),
                )
        };

        let expire_text = if group.expire_ms > 0 {
            format!(
                "{}{}",
                s.expire_prefix,
                format_timestamp_date(group.expire_ms)
            )
        } else {
            format!("{}{}", s.expire_prefix, s.never_expire)
        };
        let updated_text = if group.last_updated_ms > 0 {
            format!(
                "{}{}",
                s.updated_prefix,
                format_timestamp_datetime(group.last_updated_ms)
            )
        } else {
            format!("{}--", s.updated_prefix)
        };

        let meta_footer = row()
            .w_full()
            .flex_wrap()
            .center_y()
            .justify_between()
            .gap(10.0)
            .child(
                text(expire_text)
                    .font(theme.ty.micro)
                    .color(t.text_muted)
                    .single_line(),
            )
            .child(
                text(updated_text)
                    .font(theme.ty.micro)
                    .color(t.text_faint)
                    .single_line(),
            );

        card = card.child(
            col()
                .w_full()
                .gap(8.0)
                .child(profile_traffic_bar(theme, has_quota, ratio, active))
                .child(usage_line)
                .child(meta_footer),
        );
    }

    card
}

/// Mounts the open profile card `•••` popover menu cleanly into `layer`.
fn mount_open_profile_menu(
    state: &HacAppState,
    theme: &HacTheme,
    s: &'static UiStrings,
    layer: &mut Vec<El>,
) {
    let Some(open_key) = state.active_popover.as_deref() else {
        return;
    };
    let Some(gid_str) = open_key.strip_prefix("prof-more-") else {
        return;
    };
    let Ok(gid) = gid_str.parse::<i64>() else {
        return;
    };
    let Some(group) = state.groups.iter().find(|g| g.id == gid) else {
        return;
    };

    let group_for_edit = group.clone();
    let delete_name = group.name.clone();
    let sub_url = group
        .subscription_url
        .clone()
        .filter(|u| !u.trim().is_empty());
    let is_sub = is_subscription(group);
    let policy_mode = state.settings.policy_groups_enabled.unwrap_or(false);

    let mut items = vec![
        PrismMenuItem::new(
            format!("prof-menu-view-{gid}"),
            s.profile_view_nodes,
            move |st: &mut HacAppState| {
                st.proxy_group_filter = gid;
                st.navigate(NavPage::Proxies);
            },
        )
        .glyph(HacGlyph::Proxies),
        PrismMenuItem::new(
            format!("prof-menu-import-{gid}"),
            s.profile_import_into_group,
            move |st: &mut HacAppState| {
                st.open_import_dialog(ImportDraft {
                    group_id: gid,
                    initial_tab: Some(1),
                    ..Default::default()
                });
            },
        )
        .glyph(HacGlyph::Clipboard),
        PrismMenuItem::new(
            format!("prof-menu-qr-{gid}"),
            s.profile_scan_qr_into_group,
            move |st: &mut HacAppState| {
                st.open_qr_import(gid);
            },
        )
        .glyph(HacGlyph::QrCode),
        PrismMenuItem::new(
            format!("prof-menu-edit-{gid}"),
            s.edit,
            move |st: &mut HacAppState| {
                st.open_group_editor(GroupEditorDraft::from_group(&group_for_edit));
            },
        )
        .glyph(HacGlyph::Edit)
        .divider_before(true),
    ];

    if let Some(url_copy) = sub_url {
        items.push(
            PrismMenuItem::new_tx(
                format!("prof-menu-copy-url-{gid}"),
                s.copy_share_link,
                move |st: &mut HacAppState, tx: &mut Tx| {
                    st.copy_text_with_toast(tx, url_copy.clone());
                },
            )
            .glyph(HacGlyph::Copy),
        );
    }

    if is_sub {
        items.push(
            PrismMenuItem::new(
                format!("prof-menu-refresh-{gid}"),
                s.refresh,
                move |st: &mut HacAppState| {
                    st.dispatch(AppCommand::UpdateSubscription(gid));
                },
            )
            .glyph(HacGlyph::Sync),
        );
    }

    if policy_mode {
        items.push(
            PrismMenuItem::new(
                format!("prof-menu-overrides-{gid}"),
                s.profile_overrides_btn,
                |st: &mut HacAppState| {
                    let raw = st.settings.override_json.clone().unwrap_or_default();
                    st.open_overrides_editor(OverridesDraft::from_raw_json(&raw));
                },
            )
            .glyph(HacGlyph::Tune),
        );
    }

    items.push(
        PrismMenuItem::new(
            format!("prof-menu-delete-{gid}"),
            s.delete,
            move |st: &mut HacAppState| {
                st.open_confirm(ConfirmDialogState {
                    title: s.delete.to_string(),
                    description: delete_name.clone(),
                    confirm_label: s.delete.to_string(),
                    destructive: true,
                    on_confirm: AppCommand::DeleteGroup(gid),
                });
            },
        )
        .glyph(HacGlyph::Delete)
        .danger(true)
        .divider_before(true),
    );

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

pub fn view_profiles(
    state: &HacAppState,
    theme: &HacTheme,
    s: &'static UiStrings,
    cx: &mut Cx<HacAppState>,
    layer: &mut Vec<El>,
) -> El {
    let mut node_counts: HashMap<i64, usize> = HashMap::new();
    for p in &state.profiles {
        *node_counts.entry(p.group_id).or_insert(0) += 1;
    }

    mount_open_profile_menu(state, theme, s, layer);

    let mut groups: Vec<&ProxyGroup> = state.groups.iter().collect();
    groups.sort_by_key(|g| (g.order_index, g.id));

    if groups.is_empty() {
        return empty_state(
            theme,
            s.no_profiles_yet,
            s.no_profiles_hint,
            Some(prism_pill_button(
                theme,
                "profiles-empty-add-sub",
                s.add_subscription,
                Some(HacGlyph::Add),
                PrismButtonVariant::Primary,
                PrismButtonSize::Md,
                false,
                |st: &mut HacAppState| {
                    st.open_import_dialog(ImportDraft {
                        auto_update: true,
                        auto_update_interval_hr: 24,
                        import_mode: "nodes".to_string(),
                        initial_tab: Some(0),
                        ..Default::default()
                    });
                },
            )),
        );
    }

    let stage_w = state.stage_width(cx.window_width());
    let cols = if stage_w >= 1100.0 && groups.len() >= 3 {
        3
    } else if stage_w >= 720.0 && groups.len() > 1 {
        2
    } else {
        1
    };

    let cards: Vec<El> = groups
        .into_iter()
        .map(|g| {
            let count = node_counts.get(&g.id).copied().unwrap_or(0);
            let active = g.id == state.settings.selected_group_id;
            build_profile_card(state, g, count, active, theme, s)
        })
        .collect();

    if cols == 1 {
        return col().w_full().gap(14.0).children(cards);
    }

    let mut rows = Vec::new();
    let mut iter = cards.into_iter();
    loop {
        let mut r = row().w_full().gap(14.0).items_start();
        let mut pushed = 0usize;
        for _ in 0..cols {
            if let Some(card) = iter.next() {
                r = r.child(el().grow(1.0).shrink().min_w(0.0).child(card));
                pushed += 1;
            } else if pushed > 0 {
                r = r.child(el().grow(1.0).shrink().min_w(0.0));
            }
        }
        if pushed == 0 {
            break;
        }
        rows.push(r);
    }

    col().w_full().gap(14.0).children(rows)
}
