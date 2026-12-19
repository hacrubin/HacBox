//! Profiles & Subscriptions screen: subscription cards with traffic usage progress bars,
//! expiry & update timestamps, node counts, single/batch refresh, add/edit/rename/delete,
//! and configuration backup export/import.

use std::collections::HashMap;

use hacbox_core_client::ProxyGroup;
use hacbox_ui::{
    HacTheme, StatusTone, UiStrings, empty_state, format_bytes, format_timestamp_date,
    format_timestamp_datetime, hairline_divider, page_header, pill_button, prism_card,
    progress_bar, status_badge,
};
use rune::{Cx, El, Tx, col, row, text};
use rune_kit::ButtonVariant;

use super::{compact_button, ghost_button};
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

    let mut badges = row()
        .center_y()
        .flex_wrap()
        .gap(6.0)
        .child(status_badge(
            theme,
            if is_sub {
                s.subscription_tag
            } else {
                s.local_group_tag
            },
            if is_sub {
                StatusTone::Info
            } else {
                StatusTone::Neutral
            },
        ))
        .child(status_badge(
            theme,
            s.nodes_count(node_count),
            StatusTone::Neutral,
        ));

    if active {
        badges = badges.child(status_badge(
            theme,
            s.active_profile_badge,
            StatusTone::Success,
        ));
    }
    if is_sub && group.auto_update {
        let iv = group.auto_update_interval_hr.max(1);
        badges = badges.child(status_badge(
            theme,
            format!("{} ({iv}h)", s.auto_update_label),
            StatusTone::Accent,
        ));
    }

    let mut header_actions = row().center_y().gap(6.0);
    if !active {
        header_actions = header_actions.child(compact_button(
            theme,
            format!("prof-activate-{gid}"),
            s.active_profile_badge,
            ButtonVariant::Contrast,
            false,
            move |st: &mut HacAppState| st.dispatch(AppCommand::ActivateGroup(gid)),
        ));
    }
    header_actions = header_actions.child(compact_button(
        theme,
        format!("prof-view-nodes-{gid}"),
        s.nav_proxies,
        ButtonVariant::Neutral,
        false,
        move |st: &mut HacAppState| {
            st.proxy_group_filter = gid;
            st.navigate(NavPage::Proxies);
        },
    ));
    if is_sub {
        header_actions = header_actions.child(compact_button(
            theme,
            format!("prof-update-{gid}"),
            s.refresh,
            ButtonVariant::Neutral,
            false,
            move |st: &mut HacAppState| st.dispatch(AppCommand::UpdateSubscription(gid)),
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

    header_actions = header_actions
        .child(compact_button(
            theme,
            format!("prof-edit-{gid}"),
            s.edit,
            ButtonVariant::Ghost,
            false,
            move |st: &mut HacAppState| {
                st.open_import_dialog(edit_draft.clone());
                st.modal_edits.import_tab = if is_sub { 1 } else { 0 };
            },
        ))
        .child(compact_button(
            theme,
            format!("prof-del-{gid}"),
            s.delete,
            ButtonVariant::GhostMuted,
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

    let title_row = row()
        .w_full()
        .flex_wrap()
        .center_y()
        .justify_between()
        .gap(10.0)
        .child(
            col()
                .grow(1.0)
                .shrink()
                .min_w(180.0)
                .gap(5.0)
                .child(
                    text(group.name.clone())
                        .font(theme.kit.ty.body_medium)
                        .color(if active { t.primary } else { t.text })
                        .single_line(),
                )
                .child(badges),
        )
        .child(header_actions);

    let mut children = vec![title_row];

    // Traffic usage bar & subscription metadata
    if is_sub {
        children.push(hairline_divider(theme));

        if group.total_bytes > 0 {
            let used = group
                .upload_bytes
                .max(0)
                .saturating_add(group.download_bytes.max(0)) as u64;
            let total = group.total_bytes as u64;
            let remaining = total.saturating_sub(used);
            let ratio = if total > 0 {
                (used as f64 / total as f64) as f32
            } else {
                0.0
            };

            children.push(
                col()
                    .w_full()
                    .gap(6.0)
                    .child(progress_bar(theme, ratio, active))
                    .child(
                        row()
                            .w_full()
                            .center_y()
                            .justify_between()
                            .child(
                                text(format!(
                                    "{}: {} / {}",
                                    s.used_label,
                                    format_bytes(used),
                                    format_bytes(total)
                                ))
                                .font(theme.kit.ty.small)
                                .color(t.text_muted)
                                .single_line(),
                            )
                            .child(
                                text(format!(
                                    "{}: {}",
                                    s.remaining_label,
                                    format_bytes(remaining)
                                ))
                                .font(theme.kit.ty.small_medium)
                                .color(t.text)
                                .single_line(),
                            ),
                    ),
            );
        } else {
            children.push(row().w_full().center_y().gap(8.0).child(status_badge(
                theme,
                s.unlimited_traffic,
                StatusTone::Neutral,
            )));
        }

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

        let mut meta_row = row()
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
                            .font(theme.kit.ty.small)
                            .color(t.text_muted)
                            .single_line(),
                    )
                    .child(
                        text(updated_text)
                            .font(theme.kit.ty.small)
                            .color(t.text_muted)
                            .single_line(),
                    ),
            );

        let mut url_actions = row().center_y().gap(8.0);
        if let Some(ref url) = group.subscription_url
            && !url.trim().is_empty()
        {
            let url_copy = url.clone();
            url_actions = url_actions
                .child(
                    text(truncate_url(url, 48))
                        .font(theme.kit.ty.mono)
                        .color(t.text_faint)
                        .single_line(),
                )
                .child(compact_button(
                    theme,
                    format!("prof-copy-url-{gid}"),
                    s.copy_share_link,
                    ButtonVariant::Ghost,
                    false,
                    move |st: &mut HacAppState, tx: &mut Tx| {
                        st.copy_text_with_toast(tx, url_copy.clone());
                    },
                ));
        }
        url_actions = url_actions.child(ghost_button(
            theme,
            format!("prof-toggle-autoupdate-{gid}"),
            format!(
                "{}: {}",
                s.auto_update_label,
                if group.auto_update { "ON" } else { s.off_label }
            ),
            move |st: &mut HacAppState| {
                let mut updated = group_toggle.clone();
                updated.auto_update = !updated.auto_update;
                st.dispatch(AppCommand::SaveGroup(Box::new(updated)));
            },
        ));
        meta_row = meta_row.child(url_actions);
        children.push(meta_row);
    }

    prism_card(theme, children)
}

pub fn view_profiles(
    state: &HacAppState,
    theme: &HacTheme,
    s: &'static UiStrings,
    _cx: &mut Cx<HacAppState>,
    _layer: &mut Vec<El>,
) -> El {
    let mut node_counts: HashMap<i64, usize> = HashMap::new();
    for p in &state.profiles {
        *node_counts.entry(p.group_id).or_insert(0) += 1;
    }

    let has_subscriptions = state.groups.iter().any(is_subscription);
    let subtitle = s.groups_summary(state.groups.len(), state.profiles.len());

    let header = page_header(
        theme,
        s.nav_profiles,
        Some(&subtitle),
        vec![
            pill_button(
                theme,
                "profiles-add-sub",
                s.add_subscription,
                true,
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
            pill_button(
                theme,
                "profiles-new-local",
                s.new_local_group,
                false,
                false,
                |st: &mut HacAppState| {
                    st.open_import_dialog(ImportDraft::default());
                    st.modal_edits.import_tab = 0;
                },
            ),
            pill_button(
                theme,
                "profiles-refresh-all",
                s.refresh_all_subs,
                false,
                !has_subscriptions,
                |st: &mut HacAppState| st.dispatch(AppCommand::UpdateAllSubscriptions),
            ),
            compact_button(
                theme,
                "profiles-export-backup",
                s.export_backup_btn,
                ButtonVariant::Neutral,
                false,
                |st: &mut HacAppState| st.dispatch(AppCommand::ExportBackup),
            ),
            compact_button(
                theme,
                "profiles-import-backup",
                s.import_backup_btn,
                ButtonVariant::Ghost,
                false,
                |st: &mut HacAppState| {
                    st.tools.show_backup_import = true;
                    st.navigate(NavPage::Settings);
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
            Some(pill_button(
                theme,
                "profiles-empty-add-sub",
                s.add_subscription,
                true,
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
        let cards: Vec<El> = groups
            .into_iter()
            .map(|g| {
                let count = node_counts.get(&g.id).copied().unwrap_or(0);
                let active = g.id == state.settings.selected_group_id;
                build_profile_card(g, count, active, theme, s)
            })
            .collect();
        col().w_full().gap(12.0).children(cards)
    };

    col().w_full().gap(14.0).child(header).child(body)
}
