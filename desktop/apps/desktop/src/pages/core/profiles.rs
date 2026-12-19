//! Profiles & Subscriptions screen: 1:1 Electron `ProfilesPage` rebuild featuring squircle
//! subscription cards with `40×40` tinted SVG badges, `ProfileTrafficBar` (quota bar + Silk-Aurora
//! unlimited ribbon), active primary pill indicator, SVG icon controls, and 2-column fluid layout.

use std::collections::HashMap;

use hacbox_core_client::ProxyGroup;
use hacbox_ui::{
    HacGlyph, HacTheme, PrismButtonSize, PrismButtonVariant, UiStrings, empty_state, format_bytes,
    format_timestamp_date, format_timestamp_datetime, hac_icon, prism_pill_button, prism_toolbar,
    prism_top_icon_button, profile_traffic_bar, tiny_tag_pill,
};
use rune::{Cursor, Cx, El, Tx, col, el, row, text};

use super::micro_icon_button;
use crate::app_state::{ConfirmDialogState, HacAppState, ImportDraft, NavPage};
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

fn build_profile_card(
    group: &ProxyGroup,
    node_count: usize,
    active: bool,
    theme: &HacTheme,
    s: &'static UiStrings,
) -> El {
    let t = &theme.tokens;
    let gid = group.id;
    let is_sub = is_subscription(group);

    let card_fill = if active {
        rune_kit::over(t.primary.alpha(0.08), t.card)
    } else {
        t.card
    };
    let card_border = if active {
        t.primary_border
    } else {
        t.card_border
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
    if is_sub && group.auto_update {
        let iv = group.auto_update_interval_hr.max(1);
        meta_pills = meta_pills.child(tiny_tag_pill(
            theme,
            format!("{} {iv}h", s.auto_update_label),
            Some(t.primary),
        ));
    }

    let edit_draft = ImportDraft {
        text: String::new(),
        group_id: gid,
        group_name: group.name.clone(),
        subscription_url: group.subscription_url.clone().unwrap_or_default(),
        import_mode: group
            .import_mode
            .clone()
            .unwrap_or_else(|| "nodes".to_string()),
        user_agent: group.user_agent.clone().unwrap_or_default(),
        auto_update: group.auto_update,
        auto_update_interval_hr: if group.auto_update_interval_hr > 0 {
            group.auto_update_interval_hr
        } else {
            24
        },
    };
    let group_toggle = group.clone();
    let delete_name = group.name.clone();

    let mut right_actions = row().center_y().gap(4.0);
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
    } else {
        right_actions = right_actions.child(prism_pill_button(
            theme,
            format!("prof-activate-{gid}"),
            s.active_profile_badge,
            None,
            PrismButtonVariant::Secondary,
            PrismButtonSize::Sm,
            false,
            move |st: &mut HacAppState| st.dispatch(AppCommand::ActivateGroup(gid)),
        ));
    }

    right_actions = right_actions.child(micro_icon_button(
        theme,
        format!("prof-view-nodes-{gid}"),
        HacGlyph::Proxies,
        s.nav_proxies,
        false,
        false,
        move |st: &mut HacAppState| {
            st.proxy_group_filter = gid;
            st.navigate(NavPage::Proxies);
        },
    ));
    if is_sub {
        right_actions = right_actions.child(micro_icon_button(
            theme,
            format!("prof-update-{gid}"),
            HacGlyph::Sync,
            s.refresh,
            false,
            false,
            move |st: &mut HacAppState| st.dispatch(AppCommand::UpdateSubscription(gid)),
        ));
    }
    if let Some(ref url) = group.subscription_url
        && !url.trim().is_empty()
    {
        let url_copy = url.clone();
        right_actions = right_actions.child(micro_icon_button(
            theme,
            format!("prof-copy-url-{gid}"),
            HacGlyph::Copy,
            s.copy_share_link,
            false,
            false,
            move |st: &mut HacAppState, tx: &mut Tx| {
                st.copy_text_with_toast(tx, url_copy.clone());
            },
        ));
    }
    right_actions = right_actions
        .child(micro_icon_button(
            theme,
            format!("prof-edit-{gid}"),
            HacGlyph::Edit,
            s.edit,
            false,
            false,
            move |st: &mut HacAppState| {
                st.open_import_dialog(edit_draft.clone());
                st.modal_edits.import_tab = if is_sub { 1 } else { 0 };
            },
        ))
        .child(micro_icon_button(
            theme,
            format!("prof-del-{gid}"),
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
                    on_confirm: AppCommand::DeleteGroup(gid),
                });
            },
        ));

    let header = row()
        .w_full()
        .flex_wrap()
        .center_y()
        .justify_between()
        .gap(12.0)
        .child(
            row()
                .grow(1.0)
                .shrink()
                .min_w(180.0)
                .center_y()
                .gap(12.0)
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
                ),
        )
        .child(right_actions);

    let mut card = col()
        .w_full()
        .padding(20.0)
        .gap(14.0)
        .radius(t.radii.card_lg)
        .continuous_corners()
        .fill(card_fill)
        .border(if active { 1.4 } else { 1.0 }, card_border)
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
                        truncate_url(url, 38)
                    } else {
                        String::new()
                    })
                    .font(theme.ty.mono_sm)
                    .color(t.text_faint)
                    .single_line(),
                )
        };

        let expire_text = if group.expire_ms > 0 {
            format!(
                "{} {}",
                s.expire_prefix,
                format_timestamp_date(group.expire_ms)
            )
        } else {
            format!("{} {}", s.expire_prefix, s.never_expire)
        };
        let updated_text = if group.last_updated_ms > 0 {
            format!(
                "{} {}",
                s.updated_prefix,
                format_timestamp_datetime(group.last_updated_ms)
            )
        } else {
            format!("{} --", s.updated_prefix)
        };

        let auto_btn = row()
            .key(format!("prof-toggle-autoupdate-{gid}"))
            .role("switch")
            .label(s.auto_update_label)
            .checked(group.auto_update)
            .focusable(true)
            .cursor(Cursor::Pointer)
            .px(9.0)
            .py(3.5)
            .gap(5.0)
            .center_y()
            .radius(t.radii.pill)
            .fill(if group.auto_update {
                t.primary_soft
            } else {
                t.block
            })
            .hover_fill(t.hover)
            .on_press(move |st: &mut HacAppState| {
                let mut updated = group_toggle.clone();
                updated.auto_update = !updated.auto_update;
                st.dispatch(AppCommand::SaveGroup(Box::new(updated)));
            })
            .child(hac_icon(
                HacGlyph::Sync,
                11.0,
                if group.auto_update {
                    t.primary
                } else {
                    t.text_muted
                },
                false,
            ))
            .child(
                text(format!(
                    "{}: {}",
                    s.auto_update_label,
                    if group.auto_update { "ON" } else { s.off_label }
                ))
                .font(theme.ty.badge)
                .color(if group.auto_update {
                    t.primary
                } else {
                    t.text_muted
                })
                .single_line(),
            );

        let meta_footer = row()
            .w_full()
            .flex_wrap()
            .center_y()
            .justify_between()
            .gap(10.0)
            .child(
                row()
                    .center_y()
                    .flex_wrap()
                    .gap(14.0)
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
                    ),
            )
            .child(auto_btn);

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

pub fn view_profiles(
    state: &HacAppState,
    theme: &HacTheme,
    s: &'static UiStrings,
    cx: &mut Cx<HacAppState>,
    _layer: &mut Vec<El>,
) -> El {
    let t = &theme.tokens;
    let mut node_counts: HashMap<i64, usize> = HashMap::new();
    for p in &state.profiles {
        *node_counts.entry(p.group_id).or_insert(0) += 1;
    }

    let has_subscriptions = state.groups.iter().any(is_subscription);
    let summary = s.groups_summary(state.groups.len(), state.profiles.len());

    let toolbar = prism_toolbar(
        vec![
            text(summary)
                .font(theme.ty.caption)
                .color(t.text_muted)
                .single_line(),
        ],
        vec![
            prism_top_icon_button(
                theme,
                "profiles-refresh-all",
                HacGlyph::Sync,
                s.refresh_all_subs,
                false,
                !has_subscriptions,
                |st: &mut HacAppState| st.dispatch(AppCommand::UpdateAllSubscriptions),
            ),
            prism_top_icon_button(
                theme,
                "profiles-new-local",
                HacGlyph::Folder,
                s.new_local_group,
                false,
                false,
                |st: &mut HacAppState| {
                    st.open_import_dialog(ImportDraft::default());
                    st.modal_edits.import_tab = 0;
                },
            ),
            prism_top_icon_button(
                theme,
                "profiles-export-backup",
                HacGlyph::Export,
                s.export_backup_btn,
                false,
                false,
                |st: &mut HacAppState| st.dispatch(AppCommand::ExportBackup),
            ),
            prism_top_icon_button(
                theme,
                "profiles-import-backup",
                HacGlyph::Download,
                s.import_backup_btn,
                false,
                false,
                |st: &mut HacAppState| {
                    st.tools.show_backup_import = true;
                    st.navigate(NavPage::Settings);
                },
            ),
            prism_pill_button(
                theme,
                "profiles-add-sub",
                s.add_subscription,
                Some(HacGlyph::Add),
                PrismButtonVariant::Primary,
                PrismButtonSize::Sm,
                false,
                |st: &mut HacAppState| {
                    st.open_import_dialog(ImportDraft {
                        auto_update: true,
                        auto_update_interval_hr: 24,
                        import_mode: "nodes".to_string(),
                        ..Default::default()
                    });
                    st.modal_edits.import_tab = 1;
                },
            ),
        ],
    );

    let mut groups: Vec<&ProxyGroup> = state.groups.iter().collect();
    groups.sort_by_key(|g| (g.order_index, g.id));

    let body = if groups.is_empty() {
        empty_state(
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
                        ..Default::default()
                    });
                    st.modal_edits.import_tab = 1;
                },
            )),
        )
    } else {
        let two_cols = state.stage_width(cx.window_width()) >= 820.0 && groups.len() > 1;

        let cards: Vec<El> = groups
            .into_iter()
            .map(|g| {
                let count = node_counts.get(&g.id).copied().unwrap_or(0);
                let active = g.id == state.settings.selected_group_id;
                build_profile_card(g, count, active, theme, s)
            })
            .collect();

        if two_cols {
            let mut rows = Vec::new();
            let mut iter = cards.into_iter();
            while let Some(first) = iter.next() {
                if let Some(second) = iter.next() {
                    rows.push(
                        row()
                            .w_full()
                            .gap(16.0)
                            .child(el().grow(1.0).shrink().min_w(300.0).child(first))
                            .child(el().grow(1.0).shrink().min_w(300.0).child(second)),
                    );
                } else {
                    rows.push(
                        row()
                            .w_full()
                            .gap(16.0)
                            .child(el().grow(1.0).shrink().min_w(300.0).child(first))
                            .child(el().grow(1.0).shrink().min_w(300.0)),
                    );
                }
            }
            col().w_full().gap(16.0).children(rows)
        } else {
            col().w_full().gap(14.0).children(cards)
        }
    };

    col().w_full().gap(14.0).child(toolbar).child(body)
}
