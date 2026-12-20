//! Unified Platform-Aware Per-App Scope screen (`PerAppScopeView.tsx` 1:1 rebuild):
//! - Cleanly backs BOTH `NavPage::WinBridge` (Windows-only transparent proxy) AND
//!   `NavPage::AppProxy` (all-OS TUN Per-App proxy, strictly mode-scoped via
//!   `state.active_tun_entries()` / `state.active_tun_bundles()`!).
//! - Native file & folder pickers (`Tx::open_file` / `Tx::open_folder`) + `+ 手动添加` modal
//! - 5-category grouped 3-column curated app bundle cards with `app_brand_icon`, green installed
//!   dot, `prism_checkbox`, rich hover tooltip (`detected_paths`, `sync_target`, process hints),
//!   and per-tool CLI Sync (`syncing_tools` guarded)
//! - O(visible) virtualized Installed Apps & Running Processes tabs with `prism_checkbox`
//! - 2-column Selected Rules cards with inline editable `matchMode` `prism_select` + `prism_switch`
//! - Dimmed content when TUN per-app is disabled + borderless allowlist empty hint.

use std::borrow::Cow;
use std::collections::HashSet;
use std::path::Path;
use std::rc::Rc;

use hacbox_core_client::{
    AppBundleInfo, InstalledAppInfo, PerAppEntry, RunningProcessInfo, WinBridgeState,
    resolve_win_bridge_runtime_state,
};
use hacbox_platform::PlatformKind;
use hacbox_ui::{
    AlertTone, HacGlyph, HacTheme, PRISM_TOOLS_SPLIT_BREAKPOINT, Placement, PrismButtonSize,
    PrismButtonVariant, PrismSelectOption, SegmentOption, StatusTone, ToastTone, UiStrings,
    app_brand_icon, empty_state, filter_chip, hac_icon, hairline_divider_inset,
    inline_alert_banner, prism_checkbox, prism_group_label, prism_grouped_card, prism_pill_button,
    prism_segmented_control, prism_select, prism_sticky_page, prism_switch, prism_switch_row,
    prism_toolbar, prism_top_icon_button, prism_top_scroll_fade, search_pill, status_dot,
    tiny_tag_pill,
};
use rune::{Cursor, Cx, El, FileDialogOptions, GrowthSpec, ScrollSpec, Tx, col, el, row, text};

use super::{embedded_subheader, micro_icon_button};
use crate::app_state::{HacAppState, NavPage};
use crate::commands::AppCommand;

fn is_win_bridge_scope(state: &HacAppState) -> bool {
    if state.platform != PlatformKind::Windows {
        return false;
    }
    match state.page {
        NavPage::WinBridge => true,
        NavPage::AppProxy => false,
        _ => state
            .app_proxy_scope
            .trim()
            .eq_ignore_ascii_case("win_bridge"),
    }
}

fn effective_scope(state: &HacAppState) -> &'static str {
    if is_win_bridge_scope(state) {
        "win_bridge"
    } else {
        "tun"
    }
}

fn effective_search(state: &HacAppState) -> &str {
    let from_edit = state.app_proxy_search_edit.text.trim();
    if !from_edit.is_empty() {
        from_edit
    } else {
        state.app_proxy_search.trim()
    }
}

fn active_entries(state: &HacAppState) -> &[PerAppEntry] {
    if is_win_bridge_scope(state) {
        &state.settings.win_bridge_entries
    } else {
        state.active_tun_entries()
    }
}

fn active_bundles(state: &HacAppState) -> &[String] {
    if is_win_bridge_scope(state) {
        &state.settings.win_bridge_bundles
    } else {
        state.active_tun_bundles()
    }
}

fn dispatch_save_scope(
    st: &mut HacAppState,
    win_bridge: bool,
    entries: Vec<PerAppEntry>,
    bundles: Vec<String>,
) {
    if win_bridge {
        st.dispatch(AppCommand::SaveWinBridge {
            enabled: st.settings.win_bridge_enabled,
            entries,
            bundles,
        });
    } else {
        st.dispatch(AppCommand::SaveAppProxy {
            enabled: st.settings.per_app_enabled,
            bypass_mode: st.settings.per_app_bypass_mode,
            entries,
            bundles,
        });
    }
}

fn toggle_bundle(st: &mut HacAppState, win_bridge: bool, bundle_id: &str) {
    let mut bundles = if win_bridge {
        st.settings.win_bridge_bundles.clone()
    } else {
        st.active_tun_bundles().to_vec()
    };
    if let Some(pos) = bundles.iter().position(|b| b == bundle_id) {
        bundles.remove(pos);
    } else {
        bundles.push(bundle_id.to_string());
    }
    let entries = if win_bridge {
        st.settings.win_bridge_entries.clone()
    } else {
        st.active_tun_entries().to_vec()
    };
    dispatch_save_scope(st, win_bridge, entries, bundles);
}

fn append_picked_path(st: &mut HacAppState, win_bridge: bool, path: &Path, is_dir: bool) {
    let raw = path.to_string_lossy().trim().to_string();
    if raw.is_empty() {
        return;
    }
    let name = path
        .file_name()
        .and_then(|n| n.to_str())
        .map(str::trim)
        .filter(|n| !n.is_empty())
        .unwrap_or(&raw)
        .to_string();
    let match_mode = if is_dir {
        if st.platform == PlatformKind::MacOS && raw.ends_with(".app") {
            "bundle_prefix"
        } else {
            "dir_prefix"
        }
    } else {
        "exact_path"
    };

    let mut entries = if win_bridge {
        st.settings.win_bridge_entries.clone()
    } else {
        st.active_tun_entries().to_vec()
    };
    if entries
        .iter()
        .any(|e| e.pattern.eq_ignore_ascii_case(&raw) && e.match_mode == match_mode)
    {
        return;
    }
    entries.push(PerAppEntry {
        id: format!("pick-{match_mode}-{raw}"),
        name,
        exec_path: if is_dir { String::new() } else { raw.clone() },
        match_mode: match_mode.to_string(),
        pattern: raw,
        icon_path: None,
        enabled: true,
    });
    let bundles = if win_bridge {
        st.settings.win_bridge_bundles.clone()
    } else {
        st.active_tun_bundles().to_vec()
    };
    dispatch_save_scope(st, win_bridge, entries, bundles);
}

fn entry_matches_app(entry: &PerAppEntry, app: &InstalledAppInfo) -> bool {
    (!app.id.is_empty() && entry.id == app.id)
        || (!app.exec_path.is_empty()
            && (entry.exec_path.eq_ignore_ascii_case(&app.exec_path)
                || entry.pattern.eq_ignore_ascii_case(&app.exec_path)))
}

fn toggle_installed_app(st: &mut HacAppState, win_bridge: bool, app: &InstalledAppInfo) {
    let mut entries = if win_bridge {
        st.settings.win_bridge_entries.clone()
    } else {
        st.active_tun_entries().to_vec()
    };
    if let Some(pos) = entries.iter().position(|e| entry_matches_app(e, app)) {
        entries.remove(pos);
    } else {
        let (match_mode, pattern) = if !app.exec_path.trim().is_empty() {
            if st.platform == PlatformKind::MacOS && app.exec_path.ends_with(".app") {
                ("bundle_prefix".to_string(), app.exec_path.clone())
            } else {
                ("exact_path".to_string(), app.exec_path.clone())
            }
        } else if !app.install_dir.trim().is_empty() {
            ("dir_prefix".to_string(), app.install_dir.clone())
        } else {
            ("process_name".to_string(), app.name.clone())
        };
        let id = if app.id.trim().is_empty() {
            format!("app-{pattern}")
        } else {
            app.id.clone()
        };
        entries.push(PerAppEntry {
            id,
            name: app.name.clone(),
            exec_path: app.exec_path.clone(),
            match_mode,
            pattern,
            icon_path: None,
            enabled: true,
        });
    }
    let bundles = if win_bridge {
        st.settings.win_bridge_bundles.clone()
    } else {
        st.active_tun_bundles().to_vec()
    };
    dispatch_save_scope(st, win_bridge, entries, bundles);
}

fn entry_matches_proc(entry: &PerAppEntry, proc_info: &RunningProcessInfo) -> bool {
    (!proc_info.exec_path.is_empty()
        && (entry.exec_path.eq_ignore_ascii_case(&proc_info.exec_path)
            || entry.pattern.eq_ignore_ascii_case(&proc_info.exec_path)))
        || (!proc_info.name.is_empty() && entry.pattern.eq_ignore_ascii_case(&proc_info.name))
}

fn toggle_running_process(st: &mut HacAppState, win_bridge: bool, proc_info: &RunningProcessInfo) {
    let mut entries = if win_bridge {
        st.settings.win_bridge_entries.clone()
    } else {
        st.active_tun_entries().to_vec()
    };
    if let Some(pos) = entries
        .iter()
        .position(|e| entry_matches_proc(e, proc_info))
    {
        entries.remove(pos);
    } else {
        let (match_mode, pattern) = if !proc_info.exec_path.trim().is_empty() {
            ("exact_path".to_string(), proc_info.exec_path.clone())
        } else {
            ("process_name".to_string(), proc_info.name.clone())
        };
        entries.push(PerAppEntry {
            id: format!("proc-{}-{}", proc_info.name, proc_info.pid),
            name: proc_info.name.clone(),
            exec_path: proc_info.exec_path.clone(),
            match_mode,
            pattern,
            icon_path: None,
            enabled: true,
        });
    }
    let bundles = if win_bridge {
        st.settings.win_bridge_bundles.clone()
    } else {
        st.active_tun_bundles().to_vec()
    };
    dispatch_save_scope(st, win_bridge, entries, bundles);
}

fn match_mode_options(platform: PlatformKind, s: &'static UiStrings) -> Vec<PrismSelectOption> {
    let mut opts = vec![
        PrismSelectOption::new("dir_prefix", s.match_mode_dir_prefix),
        PrismSelectOption::new("exact_path", s.match_mode_exact_path),
        PrismSelectOption::new("process_name", s.match_mode_process_name),
        PrismSelectOption::new("regex", s.match_mode_regex),
    ];
    if platform == PlatformKind::MacOS {
        opts.insert(
            1,
            PrismSelectOption::new("bundle_prefix", s.match_mode_bundle_prefix),
        );
    }
    opts
}

fn build_scope_control_card(
    state: &HacAppState,
    theme: &HacTheme,
    s: &'static UiStrings,
    win_bridge: bool,
    selected_count: usize,
) -> El {
    let t = &theme.tokens;

    if win_bridge {
        let wb_state = resolve_win_bridge_runtime_state(Some(&state.status), Some(&state.settings));
        let (wb_tag, _wb_tone) = match wb_state {
            WinBridgeState::Active => (s.win_bridge_ready_tag, StatusTone::Success),
            WinBridgeState::Standby => (s.win_bridge_standby_tag, StatusTone::Neutral),
            WinBridgeState::WaitingNetwork => (s.win_bridge_waiting_tag, StatusTone::Warning),
            WinBridgeState::Recovering => (s.win_bridge_recovering_tag, StatusTone::Info),
            WinBridgeState::Failed => (s.win_bridge_failed_tag, StatusTone::Danger),
            WinBridgeState::Off => (
                if state.privilege.win_bridge_available {
                    s.off_label
                } else {
                    s.win_bridge_missing_tag
                },
                StatusTone::Neutral,
            ),
        };

        let mut children = vec![prism_switch_row(
            theme,
            "app-proxy-winbridge-master",
            Some(HacGlyph::Bolt),
            s.win_bridge_mode,
            Some(wb_tag),
            state.settings.win_bridge_enabled,
            state.settings.tun_enabled,
            |st: &mut HacAppState| st.dispatch(AppCommand::ToggleWinBridge),
        )];

        if wb_state == WinBridgeState::WaitingNetwork {
            children.push(
                el().w_full().px(16.0).pb(14.0).child(inline_alert_banner(
                    theme,
                    AlertTone::Warning,
                    None,
                    state
                        .status
                        .win_bridge_message
                        .as_deref()
                        .unwrap_or(s.win_bridge_waiting_hint),
                    None,
                )),
            );
        } else if wb_state == WinBridgeState::Failed {
            children.push(
                el().w_full().px(16.0).pb(14.0).child(inline_alert_banner(
                    theme,
                    AlertTone::Danger,
                    None,
                    state
                        .status
                        .win_bridge_message
                        .as_deref()
                        .unwrap_or(s.win_bridge_failed_hint),
                    None,
                )),
            );
        } else if !state.privilege.tun_ready {
            children.push(el().w_full().px(16.0).pb(14.0).child(inline_alert_banner(
                theme,
                AlertTone::Warning,
                Some(s.tun_need_auth_tag),
                s.priv_need_win,
                Some(prism_pill_button(
                    theme,
                    "app-proxy-win-install-svc",
                    s.priv_install_win,
                    Some(HacGlyph::Key),
                    PrismButtonVariant::Primary,
                    PrismButtonSize::Sm,
                    false,
                    |st: &mut HacAppState| st.dispatch(AppCommand::InstallService),
                )),
            )));
        }

        return prism_grouped_card(theme, false, children);
    }

    // TUN Per-App scope across Windows, Linux, and macOS
    let mode_opts = [
        SegmentOption::new(s.app_proxy_bypass),
        SegmentOption::new(s.app_proxy_allowlist),
    ];
    let mode_idx = if state.settings.per_app_bypass_mode {
        0
    } else {
        1
    };

    let mut children = Vec::new();
    if state.platform == PlatformKind::MacOS {
        children.push(el().w_full().px(16.0).pt(14.0).child(inline_alert_banner(
            theme,
            AlertTone::Info,
            Some(s.tun_app_proxy_title),
            s.macos_app_bundle_hint,
            None,
        )));
    }

    children.push(prism_switch_row(
        theme,
        "app-proxy-tun-master",
        Some(HacGlyph::Apps),
        s.tun_per_app_enabled,
        (state.platform == PlatformKind::Linux).then_some(s.linux_desktop_apps_hint),
        state.settings.per_app_enabled,
        false,
        |st: &mut HacAppState| {
            st.dispatch(AppCommand::SaveAppProxy {
                enabled: !st.settings.per_app_enabled,
                bypass_mode: st.settings.per_app_bypass_mode,
                entries: st.active_tun_entries().to_vec(),
                bundles: st.active_tun_bundles().to_vec(),
            });
        },
    ));

    children.push(hairline_divider_inset(theme, 18.0, 18.0));
    children.push(
        row()
            .w_full()
            .flex_wrap()
            .px(18.0)
            .py(12.0)
            .center_y()
            .justify_between()
            .gap(10.0)
            .child(
                text(s.app_proxy_enabled)
                    .font(theme.ty.caption_medium)
                    .color(t.text_muted)
                    .single_line(),
            )
            .child(prism_segmented_control(
                theme,
                "app-proxy-bypass-seg",
                &mode_opts,
                mode_idx,
                false,
                |st: &mut HacAppState, idx: usize| {
                    let next_bypass = idx == 0;
                    let entries = if next_bypass {
                        st.settings
                            .per_app_bypass_entries
                            .clone()
                            .unwrap_or_else(|| st.settings.per_app_entries.clone())
                    } else {
                        st.settings
                            .per_app_proxy_entries
                            .clone()
                            .unwrap_or_default()
                    };
                    let bundles = if next_bypass {
                        st.settings
                            .tun_bypass_bundles
                            .clone()
                            .unwrap_or_else(|| st.settings.tun_app_bundles.clone())
                    } else {
                        st.settings.tun_proxy_bundles.clone().unwrap_or_default()
                    };
                    st.dispatch(AppCommand::SaveAppProxy {
                        enabled: st.settings.per_app_enabled,
                        bypass_mode: next_bypass,
                        entries,
                        bundles,
                    });
                },
            )),
    );

    if state.settings.per_app_enabled && !state.settings.per_app_bypass_mode && selected_count == 0
    {
        children.push(el().w_full().px(16.0).pb(14.0).child(inline_alert_banner(
            theme,
            AlertTone::Info,
            None,
            s.app_proxy_allowlist_empty_hint,
            None,
        )));
    }

    if !state.privilege.tun_ready {
        let (priv_desc, install_label) = match state.platform {
            PlatformKind::Windows => (s.priv_need_win, s.priv_install_win),
            PlatformKind::Linux => (s.priv_need_linux, s.priv_install_linux),
            PlatformKind::MacOS => (s.priv_need_mac, s.priv_install_mac),
        };
        children.push(el().w_full().px(16.0).pb(14.0).child(inline_alert_banner(
            theme,
            AlertTone::Warning,
            Some(s.tun_need_auth_tag),
            priv_desc,
            Some(prism_pill_button(
                theme,
                "app-proxy-tun-install-svc",
                install_label,
                Some(HacGlyph::Key),
                PrismButtonVariant::Primary,
                PrismButtonSize::Sm,
                false,
                |st: &mut HacAppState| st.dispatch(AppCommand::InstallService),
            )),
        )));
    }

    prism_grouped_card(theme, false, children)
}

fn bundle_category_bucket(raw: &str) -> &'static str {
    match raw.trim().to_ascii_lowercase().as_str() {
        "ai_ide" | "ai" | "ide" => "ai_ide",
        "dev_tools" | "dev" | "cli" | "terminal" => "dev_tools",
        "chat_media" | "chat" | "media" | "social" => "chat_media",
        "browser" | "browsers" => "browser",
        "gaming" | "game" | "games" => "gaming",
        _ => "dev_tools",
    }
}

fn category_display_label(bucket: &str, s: &'static UiStrings) -> &'static str {
    match bucket {
        "ai_ide" => s.cat_ai_ide,
        "dev_tools" => s.cat_dev_tools,
        "chat_media" => s.cat_chat_media,
        "browser" => s.cat_browser,
        "gaming" => s.cat_gaming,
        _ => s.cat_dev_tools,
    }
}

fn build_bundle_tooltip(b: &AppBundleInfo, s: &'static UiStrings) -> String {
    let mut lines = Vec::new();
    let header = if b.installed {
        format!("{} · ● {}", b.name, s.installed_badge)
    } else {
        b.name.clone()
    };
    lines.push(header);
    if !b.process_hints.is_empty() {
        lines.push(format!(
            "{}: {}",
            s.bundle_processes_label,
            b.process_hints.join(", ")
        ));
    }
    let paths: Vec<&str> = b
        .detected_paths
        .iter()
        .map(String::as_str)
        .filter(|p| !p.trim().is_empty())
        .take(2)
        .collect();
    if !paths.is_empty() {
        lines.push(format!(
            "{}: {}",
            s.bundle_install_dir_label,
            paths.join("\n")
        ));
    }
    if let Some(ref target) = b.sync_target
        && !target.trim().is_empty()
    {
        lines.push(format!("{}: {target}", s.bundle_synced_proxy_label));
    }
    lines.join("\n")
}

fn build_bundles_tab(
    state: &HacAppState,
    theme: &HacTheme,
    s: &'static UiStrings,
    detail_w: f32,
    query: &str,
    win_bridge: bool,
) -> El {
    let t = &theme.tokens;
    let scope = effective_scope(state).to_string();
    let active_set: HashSet<&str> = active_bundles(state).iter().map(String::as_str).collect();

    let mut filtered: Vec<&AppBundleInfo> = state
        .app_bundles
        .iter()
        .filter(|b| {
            let is_on = active_set.contains(b.id.as_str());
            if state.app_proxy_only_selected && !is_on && !b.sync_active {
                return false;
            }
            if query.is_empty() {
                return true;
            }
            b.name.to_lowercase().contains(query)
                || b.category.to_lowercase().contains(query)
                || b.process_hints
                    .iter()
                    .any(|p| p.to_lowercase().contains(query))
        })
        .collect();

    if filtered.is_empty() {
        let scope_refresh = scope.clone();
        return empty_state(
            theme,
            s.tab_common_apps,
            s.no_per_app_rules_hint,
            Some(prism_pill_button(
                theme,
                "app-bundles-empty-refresh",
                s.refresh,
                Some(HacGlyph::Sync),
                PrismButtonVariant::Secondary,
                PrismButtonSize::Md,
                false,
                move |st: &mut HacAppState| {
                    st.dispatch(AppCommand::RefreshAppBundles {
                        force: true,
                        scope: scope_refresh.clone(),
                    });
                },
            )),
        );
    }

    // Sort installed-first, then alphabetically (matching Electron `PerAppScopeView.tsx`)
    filtered.sort_by(|a, b| {
        b.installed
            .cmp(&a.installed)
            .then_with(|| a.name.to_lowercase().cmp(&b.name.to_lowercase()))
    });

    let cols = if detail_w >= 860.0 {
        3
    } else if detail_w >= 540.0 {
        2
    } else {
        1
    };

    let category_order = ["ai_ide", "dev_tools", "chat_media", "browser", "gaming"];
    let mut sections = col().w_full().gap(14.0);

    for cat in category_order {
        let items: Vec<&AppBundleInfo> = filtered
            .iter()
            .copied()
            .filter(|b| bundle_category_bucket(&b.category) == cat)
            .collect();
        if items.is_empty() {
            continue;
        }

        let mut cards = Vec::with_capacity(items.len());
        for b in items {
            let bid = b.id.clone();
            let enabled = active_set.contains(b.id.as_str());
            let syncing = state.syncing_tools.contains(&b.id);
            let sync_active = b.sync_active;
            let tip = build_bundle_tooltip(b, s);

            let card_fill = if enabled {
                rune_kit::over(t.primary.alpha(0.08), t.card)
            } else {
                t.card
            };

            let toggle_id_cb = bid.clone();
            let toggle_id_card = bid.clone();

            let mut title_row = row().w_full().min_w(0.0).center_y().gap(6.0).child(
                text(b.name.clone())
                    .font(theme.ty.body_medium)
                    .color(if enabled { t.primary } else { t.text })
                    .truncate(),
            );
            if b.installed {
                title_row = title_row.child(status_dot(t.green, 6.0));
            }

            let hints_text = if b.process_hints.is_empty() {
                String::new()
            } else {
                b.process_hints.join(", ")
            };

            let mut right_controls = row().center_y().gap(8.0);
            if b.supports_sync {
                let sync_id = bid.clone();
                let sync_scope = scope.clone();
                let pill_label = if syncing {
                    "…"
                } else if sync_active {
                    s.sync_config_active
                } else {
                    s.sync_config_btn
                };
                let mut sync_btn = row()
                    .key(format!("bundle-sync-{bid}"))
                    .role("button")
                    .label(pill_label)
                    .h(28.0)
                    .px(10.0)
                    .gap(4.0)
                    .center_y()
                    .radius(t.radii.pill)
                    .fill(if sync_active { t.green_soft } else { t.block });

                if sync_active && !syncing {
                    sync_btn = sync_btn.child(hac_icon(HacGlyph::Check, 11.0, t.green, false));
                }
                sync_btn = sync_btn.child(
                    text(pill_label)
                        .font(theme.ty.badge)
                        .color(if sync_active { t.green } else { t.text_muted })
                        .single_line(),
                );

                if syncing {
                    sync_btn = sync_btn.disabled(true).opacity(0.55);
                } else {
                    sync_btn = sync_btn
                        .focusable(true)
                        .cursor(Cursor::Pointer)
                        .hover_brightness(if sync_active { 0.92 } else { 0.96 })
                        .press_fill(t.pressed)
                        .on_press(move |st: &mut HacAppState| {
                            if !st.syncing_tools.contains(&sync_id) {
                                st.begin_tool_sync(&sync_id);
                                st.dispatch(AppCommand::SyncLocalTool {
                                    id: sync_id.clone(),
                                    enable: !sync_active,
                                    scope: sync_scope.clone(),
                                });
                            }
                        });
                }
                right_controls = right_controls.child(sync_btn);
            }
            right_controls = right_controls.child(prism_checkbox(
                theme,
                format!("bundle-chk-{bid}"),
                b.name.clone(),
                enabled,
                false,
                move |st: &mut HacAppState| toggle_bundle(st, win_bridge, &toggle_id_cb),
            ));

            let mut card = row()
                .key(format!("bundle-card-{bid}"))
                .w_full()
                .min_h(64.0)
                .padding(14.0)
                .gap(12.0)
                .center_y()
                .justify_between()
                .radius(20.0)
                .continuous_corners()
                .fill(card_fill)
                .hover_fill(if enabled { card_fill } else { t.hover })
                .help(tip)
                .child(
                    row()
                        .role("button")
                        .label(b.name.clone())
                        .a11y_selected(enabled)
                        .focusable(true)
                        .cursor(Cursor::Pointer)
                        .grow(1.0)
                        .shrink()
                        .min_w(0.0)
                        .center_y()
                        .gap(12.0)
                        .on_press(move |st: &mut HacAppState| {
                            toggle_bundle(st, win_bridge, &toggle_id_card);
                        })
                        .child(app_brand_icon(&b.id, 36.0))
                        .child(
                            col()
                                .grow(1.0)
                                .shrink()
                                .min_w(0.0)
                                .gap(2.0)
                                .child(title_row)
                                .child(
                                    text(hints_text)
                                        .font(theme.ty.mono_sm)
                                        .color(t.text_muted)
                                        .truncate(),
                                ),
                        ),
                )
                .child(right_controls);

            if !enabled {
                card = card.border(1.0, t.card_border);
            }

            cards.push(card);
        }

        let mut grid_rows = Vec::new();
        let mut iter = cards.into_iter();
        loop {
            let mut r = row().w_full().gap(10.0).items_start();
            let mut pushed = 0usize;
            for _ in 0..cols {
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

        sections = sections.child(
            col()
                .w_full()
                .gap(4.0)
                .child(prism_group_label(theme, category_display_label(cat, s)))
                .child(col().w_full().gap(10.0).children(grid_rows)),
        );
    }

    sections
}

fn build_installed_apps_tab(
    state: &HacAppState,
    theme: &HacTheme,
    s: &'static UiStrings,
    cx: &mut Cx<HacAppState>,
    query: &str,
    win_bridge: bool,
) -> El {
    let entries = active_entries(state);
    let filtered: Vec<InstalledAppInfo> = state
        .installed_apps
        .iter()
        .filter(|app| {
            let selected = entries.iter().any(|e| entry_matches_app(e, app));
            if state.app_proxy_only_selected && !selected {
                return false;
            }
            if query.is_empty() {
                return true;
            }
            app.name.to_lowercase().contains(query)
                || app.exec_path.to_lowercase().contains(query)
                || app
                    .bundle_id
                    .as_deref()
                    .is_some_and(|b| b.to_lowercase().contains(query))
        })
        .cloned()
        .collect();

    if filtered.is_empty() {
        return empty_state(
            theme,
            s.tab_installed_apps,
            if state.platform == PlatformKind::Linux {
                s.linux_desktop_apps_hint
            } else {
                s.no_per_app_rules_hint
            },
            Some(prism_pill_button(
                theme,
                "apps-installed-empty-refresh",
                s.refresh,
                Some(HacGlyph::Sync),
                PrismButtonVariant::Secondary,
                PrismButtonSize::Md,
                state.apps_loading,
                |st: &mut HacAppState| {
                    st.dispatch(AppCommand::RefreshInstalledApps { force: true })
                },
            )),
        );
    }

    let count = filtered.len();
    let apps_rc = Rc::new(filtered);
    let keys_rc = Rc::clone(&apps_rc);
    let build_rc = Rc::clone(&apps_rc);
    let theme_owned = theme.clone();
    let viewport_h = (cx.window_height() - 330.0).clamp(280.0, 860.0);

    prism_grouped_card(
        theme,
        false,
        vec![
            col()
                .key("apps-installed-virtual-viewport")
                .w_full()
                .h(viewport_h)
                .scroll(ScrollSpec {
                    stick_bottom: false,
                })
                .scroll_fade(prism_top_scroll_fade())
                .child(
                    col()
                        .key("apps-installed-virtual-rows")
                        .w_full()
                        .growth(GrowthSpec::default())
                        .virtual_rows(
                            count,
                            58.0,
                            move |_st: &HacAppState, i: usize| {
                                let k = keys_rc
                                    .get(i)
                                    .map(|a| format!("iapp-{}-{}", a.id, a.exec_path))
                                    .unwrap_or_else(|| format!("iapp-{i}"));
                                Cow::Owned(k)
                            },
                            move |st: &HacAppState, i: usize| {
                                let Some(app) = build_rc.get(i) else {
                                    return el().h(58.0);
                                };
                                let t = &theme_owned.tokens;
                                let checked =
                                    active_entries(st).iter().any(|e| entry_matches_app(e, app));
                                let app_clone = app.clone();
                                let app_row_clone = app.clone();
                                let subtitle = if !app.exec_path.trim().is_empty() {
                                    app.exec_path.as_str()
                                } else {
                                    app.bundle_id.as_deref().unwrap_or("")
                                };
                                let brand_key = app
                                    .bundle_id
                                    .as_deref()
                                    .filter(|b| !b.is_empty())
                                    .unwrap_or(&app.id);
                                let row_fill = if checked {
                                    rune_kit::over(t.primary.alpha(0.07), t.card)
                                } else {
                                    t.card
                                };

                                col()
                                    .w_full()
                                    .child(
                                        row()
                                            .w_full()
                                            .min_h(56.0)
                                            .px(16.0)
                                            .py(9.0)
                                            .gap(12.0)
                                            .center_y()
                                            .justify_between()
                                            .fill(row_fill)
                                            .hover_fill(if checked { row_fill } else { t.hover })
                                            .child(
                                                row()
                                                    .role("button")
                                                    .label(app.name.clone())
                                                    .focusable(true)
                                                    .cursor(Cursor::Pointer)
                                                    .grow(1.0)
                                                    .shrink()
                                                    .min_w(0.0)
                                                    .center_y()
                                                    .gap(12.0)
                                                    .on_press(move |st: &mut HacAppState| {
                                                        toggle_installed_app(
                                                            st,
                                                            win_bridge,
                                                            &app_row_clone,
                                                        );
                                                    })
                                                    .child(app_brand_icon(brand_key, 32.0))
                                                    .child(
                                                        col()
                                                            .grow(1.0)
                                                            .shrink()
                                                            .min_w(0.0)
                                                            .gap(2.0)
                                                            .child(
                                                                text(app.name.clone())
                                                                    .font(
                                                                        theme_owned
                                                                            .ty
                                                                            .row_title_medium,
                                                                    )
                                                                    .color(if checked {
                                                                        t.primary
                                                                    } else {
                                                                        t.text
                                                                    })
                                                                    .truncate(),
                                                            )
                                                            .child(
                                                                text(subtitle.to_string())
                                                                    .font(theme_owned.ty.mono_sm)
                                                                    .color(t.text_muted)
                                                                    .truncate(),
                                                            ),
                                                    ),
                                            )
                                            .child(prism_checkbox(
                                                &theme_owned,
                                                format!("iapp-chk-{i}"),
                                                app.name.clone(),
                                                checked,
                                                false,
                                                move |st: &mut HacAppState| {
                                                    toggle_installed_app(
                                                        st, win_bridge, &app_clone,
                                                    );
                                                },
                                            )),
                                    )
                                    .child(hairline_divider_inset(&theme_owned, 60.0, 16.0))
                            },
                        ),
                ),
        ],
    )
}

fn build_running_processes_tab(
    state: &HacAppState,
    theme: &HacTheme,
    s: &'static UiStrings,
    cx: &mut Cx<HacAppState>,
    query: &str,
    win_bridge: bool,
) -> El {
    let entries = active_entries(state);
    let filtered: Vec<RunningProcessInfo> = state
        .running_processes
        .iter()
        .filter(|p| {
            let selected = entries.iter().any(|e| entry_matches_proc(e, p));
            if state.app_proxy_only_selected && !selected {
                return false;
            }
            if query.is_empty() {
                return true;
            }
            p.name.to_lowercase().contains(query)
                || p.exec_path.to_lowercase().contains(query)
                || p.pid.to_string().contains(query)
        })
        .cloned()
        .collect();

    if filtered.is_empty() {
        return empty_state(
            theme,
            s.tab_running_procs,
            s.no_per_app_rules_hint,
            Some(prism_pill_button(
                theme,
                "apps-procs-empty-refresh",
                s.refresh,
                Some(HacGlyph::Sync),
                PrismButtonVariant::Secondary,
                PrismButtonSize::Md,
                false,
                |st: &mut HacAppState| st.dispatch(AppCommand::RefreshRunningProcesses),
            )),
        );
    }

    let count = filtered.len();
    let procs_rc = Rc::new(filtered);
    let keys_rc = Rc::clone(&procs_rc);
    let build_rc = Rc::clone(&procs_rc);
    let theme_owned = theme.clone();
    let viewport_h = (cx.window_height() - 330.0).clamp(280.0, 860.0);

    prism_grouped_card(
        theme,
        false,
        vec![
            col()
                .key("apps-procs-virtual-viewport")
                .w_full()
                .h(viewport_h)
                .scroll(ScrollSpec {
                    stick_bottom: false,
                })
                .scroll_fade(prism_top_scroll_fade())
                .child(
                    col()
                        .key("apps-procs-virtual-rows")
                        .w_full()
                        .growth(GrowthSpec::default())
                        .virtual_rows(
                            count,
                            56.0,
                            move |_st: &HacAppState, i: usize| {
                                let k = keys_rc
                                    .get(i)
                                    .map(|p| format!("proc-{}-{}", p.pid, p.name))
                                    .unwrap_or_else(|| format!("proc-{i}"));
                                Cow::Owned(k)
                            },
                            move |st: &HacAppState, i: usize| {
                                let Some(proc_info) = build_rc.get(i) else {
                                    return el().h(56.0);
                                };
                                let t = &theme_owned.tokens;
                                let checked = active_entries(st)
                                    .iter()
                                    .any(|e| entry_matches_proc(e, proc_info));
                                let proc_clone = proc_info.clone();
                                let proc_row_clone = proc_info.clone();
                                let row_fill = if checked {
                                    rune_kit::over(t.primary.alpha(0.07), t.card)
                                } else {
                                    t.card
                                };

                                col()
                                    .w_full()
                                    .child(
                                        row()
                                            .w_full()
                                            .min_h(54.0)
                                            .px(16.0)
                                            .py(9.0)
                                            .gap(12.0)
                                            .center_y()
                                            .justify_between()
                                            .fill(row_fill)
                                            .hover_fill(if checked { row_fill } else { t.hover })
                                            .child(
                                                row()
                                                    .role("button")
                                                    .label(proc_info.name.clone())
                                                    .focusable(true)
                                                    .cursor(Cursor::Pointer)
                                                    .grow(1.0)
                                                    .shrink()
                                                    .min_w(0.0)
                                                    .center_y()
                                                    .gap(12.0)
                                                    .on_press(move |st: &mut HacAppState| {
                                                        toggle_running_process(
                                                            st,
                                                            win_bridge,
                                                            &proc_row_clone,
                                                        );
                                                    })
                                                    .child(
                                                        el().size(32.0, 32.0)
                                                            .radius(9.0)
                                                            .continuous_corners()
                                                            .fill(if checked {
                                                                t.primary_soft
                                                            } else {
                                                                t.block
                                                            })
                                                            .center()
                                                            .child(hac_icon(
                                                                HacGlyph::Memory,
                                                                16.0,
                                                                if checked {
                                                                    t.primary
                                                                } else {
                                                                    t.text_muted
                                                                },
                                                                false,
                                                            )),
                                                    )
                                                    .child(
                                                        col()
                                                            .grow(1.0)
                                                            .shrink()
                                                            .min_w(0.0)
                                                            .gap(2.0)
                                                            .child(
                                                                row()
                                                                    .center_y()
                                                                    .gap(7.0)
                                                                    .child(
                                                                        text(
                                                                            proc_info.name.clone(),
                                                                        )
                                                                        .font(
                                                                            theme_owned
                                                                                .ty
                                                                                .row_title_medium,
                                                                        )
                                                                        .color(if checked {
                                                                            t.primary
                                                                        } else {
                                                                            t.text
                                                                        })
                                                                        .truncate(),
                                                                    )
                                                                    .child(tiny_tag_pill(
                                                                        &theme_owned,
                                                                        format!(
                                                                            "PID {}",
                                                                            proc_info.pid
                                                                        ),
                                                                        None,
                                                                    )),
                                                            )
                                                            .child(
                                                                text(proc_info.exec_path.clone())
                                                                    .font(theme_owned.ty.mono_sm)
                                                                    .color(t.text_muted)
                                                                    .truncate(),
                                                            ),
                                                    ),
                                            )
                                            .child(prism_checkbox(
                                                &theme_owned,
                                                format!("proc-chk-{}-{}", proc_info.pid, i),
                                                proc_info.name.clone(),
                                                checked,
                                                false,
                                                move |st: &mut HacAppState| {
                                                    toggle_running_process(
                                                        st,
                                                        win_bridge,
                                                        &proc_clone,
                                                    );
                                                },
                                            )),
                                    )
                                    .child(hairline_divider_inset(&theme_owned, 60.0, 16.0))
                            },
                        ),
                ),
        ],
    )
}

#[allow(clippy::too_many_arguments)]
fn build_selected_rules_tab(
    state: &HacAppState,
    theme: &HacTheme,
    s: &'static UiStrings,
    detail_w: f32,
    query: &str,
    win_bridge: bool,
    layer: &mut Vec<El>,
) -> El {
    let t = &theme.tokens;
    let entries = active_entries(state);
    let selected_bundle_ids = active_bundles(state);
    let mode_opts = match_mode_options(state.platform, s);

    let filtered_bundles: Vec<(String, String)> = selected_bundle_ids
        .iter()
        .map(|bid| {
            let name = state
                .app_bundles
                .iter()
                .find(|b| b.id == *bid)
                .map(|b| b.name.clone())
                .unwrap_or_else(|| bid.clone());
            (bid.clone(), name)
        })
        .filter(|(bid, name)| {
            query.is_empty()
                || bid.to_lowercase().contains(query)
                || name.to_lowercase().contains(query)
        })
        .collect();

    let filtered_entries: Vec<(usize, &PerAppEntry)> = entries
        .iter()
        .enumerate()
        .filter(|(_, e)| {
            if state.app_proxy_only_selected && !e.enabled {
                return false;
            }
            if query.is_empty() {
                return true;
            }
            e.name.to_lowercase().contains(query)
                || e.pattern.to_lowercase().contains(query)
                || e.exec_path.to_lowercase().contains(query)
        })
        .collect();

    if filtered_bundles.is_empty() && filtered_entries.is_empty() {
        return empty_state(theme, s.tab_custom_rules, s.no_per_app_rules_hint, None);
    }

    let mut content = col().w_full().gap(14.0);

    if !filtered_bundles.is_empty() {
        let mut pills = row().w_full().flex_wrap().gap(8.0);
        for (bid, bname) in filtered_bundles {
            let bid_rm = bid.clone();
            pills = pills.child(
                row()
                    .key(format!("sel-bundle-{bid}"))
                    .role("button")
                    .label(bname.clone())
                    .focusable(true)
                    .cursor(Cursor::Pointer)
                    .px(10.0)
                    .py(6.0)
                    .gap(7.0)
                    .center_y()
                    .radius(t.radii.pill)
                    .fill(t.primary_soft)
                    .hover_fill(t.primary.alpha(0.18))
                    .on_press(move |st: &mut HacAppState| toggle_bundle(st, win_bridge, &bid_rm))
                    .child(app_brand_icon(&bid, 18.0))
                    .child(
                        text(bname)
                            .font(theme.ty.caption_medium)
                            .color(t.primary)
                            .single_line(),
                    )
                    .child(hac_icon(HacGlyph::Close, 11.0, t.primary, false)),
            );
        }
        content = content.child(
            col()
                .w_full()
                .gap(6.0)
                .child(prism_group_label(theme, s.bundle_tag))
                .child(
                    el().w_full()
                        .padding(14.0)
                        .radius(20.0)
                        .continuous_corners()
                        .fill(t.card)
                        .border(1.0, t.card_border)
                        .child(pills),
                ),
        );
    }

    if !filtered_entries.is_empty() {
        let mut cards = Vec::with_capacity(filtered_entries.len());
        for (orig_idx, entry) in filtered_entries {
            let entry_id = entry.id.clone();
            let entry_pattern = entry.pattern.clone();
            let enabled = entry.enabled;

            let mode_key = format!("sel-rule-mode-{orig_idx}");
            let mode_key_toggle = mode_key.clone();
            let mode_id = entry_id.clone();
            let mode_pat = entry_pattern.clone();

            let mode_select = el().w(122.0).child(prism_select(
                theme,
                &mode_key,
                s.manual_mode_label,
                &mode_opts,
                entry.match_mode.as_str(),
                state.is_popover_open(&mode_key),
                false,
                Placement::BottomEnd,
                move |st: &mut HacAppState| st.toggle_popover(mode_key_toggle.clone()),
                move |st: &mut HacAppState, next_mode: &str| {
                    let mut next = if win_bridge {
                        st.settings.win_bridge_entries.clone()
                    } else {
                        st.active_tun_entries().to_vec()
                    };
                    if let Some(item) = next
                        .iter_mut()
                        .find(|e| e.id == mode_id && e.pattern == mode_pat)
                    {
                        item.match_mode = next_mode.to_string();
                    }
                    let bundles = if win_bridge {
                        st.settings.win_bridge_bundles.clone()
                    } else {
                        st.active_tun_bundles().to_vec()
                    };
                    dispatch_save_scope(st, win_bridge, next, bundles);
                },
                |st: &mut HacAppState| st.close_popover(),
                layer,
            ));

            let toggle_id = entry_id.clone();
            let toggle_pat = entry_pattern.clone();
            let del_id = entry_id.clone();
            let del_pat = entry_pattern.clone();

            let mut card = row()
                .key(format!("selected-rule-{orig_idx}-{entry_id}"))
                .w_full()
                .flex_wrap()
                .px(16.0)
                .py(14.0)
                .gap(10.0)
                .center_y()
                .justify_between()
                .radius(20.0)
                .continuous_corners()
                .fill(t.card)
                .border(1.0, t.card_border)
                .child(
                    col()
                        .grow(1.0)
                        .shrink()
                        .min_w(140.0)
                        .gap(3.0)
                        .child(
                            text(entry.name.clone())
                                .font(theme.ty.row_title_medium)
                                .color(if enabled { t.text } else { t.text_faint })
                                .truncate(),
                        )
                        .child(
                            text(entry.pattern.clone())
                                .font(theme.ty.mono_sm)
                                .color(t.text_muted)
                                .truncate(),
                        ),
                )
                .child(
                    row()
                        .center_y()
                        .gap(8.0)
                        .child(mode_select)
                        .child(prism_switch(
                            theme,
                            format!("sel-rule-sw-{orig_idx}"),
                            entry.name.clone(),
                            enabled,
                            false,
                            move |st: &mut HacAppState| {
                                let mut next = if win_bridge {
                                    st.settings.win_bridge_entries.clone()
                                } else {
                                    st.active_tun_entries().to_vec()
                                };
                                if let Some(item) = next
                                    .iter_mut()
                                    .find(|e| e.id == toggle_id && e.pattern == toggle_pat)
                                {
                                    item.enabled = !item.enabled;
                                }
                                let bundles = if win_bridge {
                                    st.settings.win_bridge_bundles.clone()
                                } else {
                                    st.active_tun_bundles().to_vec()
                                };
                                dispatch_save_scope(st, win_bridge, next, bundles);
                            },
                        ))
                        .child(micro_icon_button(
                            theme,
                            format!("sel-rule-del-{orig_idx}"),
                            HacGlyph::Delete,
                            s.delete,
                            true,
                            false,
                            move |st: &mut HacAppState| {
                                let mut next = if win_bridge {
                                    st.settings.win_bridge_entries.clone()
                                } else {
                                    st.active_tun_entries().to_vec()
                                };
                                next.retain(|e| !(e.id == del_id && e.pattern == del_pat));
                                let bundles = if win_bridge {
                                    st.settings.win_bridge_bundles.clone()
                                } else {
                                    st.active_tun_bundles().to_vec()
                                };
                                dispatch_save_scope(st, win_bridge, next, bundles);
                            },
                        )),
                );

            if !enabled {
                card = card.opacity(0.60);
            }
            cards.push(card);
        }

        let two_cols = detail_w >= 860.0 && cards.len() > 1;
        let cards_grid = if two_cols {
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
        };
        content = content.child(cards_grid);
    }

    content
}

pub fn view_app_proxy(
    state: &HacAppState,
    theme: &HacTheme,
    s: &'static UiStrings,
    cx: &mut Cx<HacAppState>,
    layer: &mut Vec<El>,
) -> El {
    let t = &theme.tokens;
    let win_bridge = is_win_bridge_scope(state);
    let scope_str = effective_scope(state).to_string();
    let entries_slice = active_entries(state);
    let bundles_slice = active_bundles(state);
    let selected_count = entries_slice.iter().filter(|e| e.enabled).count() + bundles_slice.len();

    let title = if win_bridge {
        s.win_bridge_page_title
    } else {
        s.tun_app_proxy_title
    };
    let subtitle = s.app_proxy_selected_count(selected_count);
    let tab = state.app_proxy_tab.min(3);

    let scope_manual = scope_str.clone();
    let header_actions = vec![
        prism_pill_button(
            theme,
            "app-proxy-pick-file",
            s.add_by_file,
            Some(HacGlyph::Folder),
            PrismButtonVariant::Secondary,
            PrismButtonSize::Sm,
            false,
            move |_st: &mut HacAppState, tx: &mut Tx| {
                let mut opts = FileDialogOptions {
                    title: s.add_by_file.to_string(),
                    ..Default::default()
                };
                if cfg!(target_os = "windows") {
                    opts = opts.filter("Executables", &["exe", "com", "bat", "cmd"]);
                }
                tx.open_file(opts, move |st: &mut HacAppState, result, _| match result {
                    Ok(Some(path)) => append_picked_path(st, win_bridge, &path, false),
                    Ok(None) => {}
                    Err(e) => {
                        st.push_toast(ToastTone::Error, e.to_string());
                    }
                });
            },
        ),
        prism_pill_button(
            theme,
            "app-proxy-pick-dir",
            s.add_by_dir,
            Some(HacGlyph::Folder),
            PrismButtonVariant::Secondary,
            PrismButtonSize::Sm,
            false,
            move |_st: &mut HacAppState, tx: &mut Tx| {
                let opts = FileDialogOptions {
                    title: s.add_by_dir.to_string(),
                    ..Default::default()
                };
                tx.open_folder(opts, move |st: &mut HacAppState, result, _| match result {
                    Ok(Some(path)) => append_picked_path(st, win_bridge, &path, true),
                    Ok(None) => {}
                    Err(e) => {
                        st.push_toast(ToastTone::Error, e.to_string());
                    }
                });
            },
        ),
        prism_pill_button(
            theme,
            "app-proxy-add-manual",
            s.add_manual_rule,
            Some(HacGlyph::Add),
            PrismButtonVariant::Primary,
            PrismButtonSize::Sm,
            false,
            move |st: &mut HacAppState| {
                st.open_per_app_manual_rule(scope_manual.clone());
            },
        ),
    ];

    let vp_w = cx.window_width();
    let detail_w = state.detail_pane_width(vp_w);
    let is_narrow_pushed =
        state.stage_width(vp_w) < PRISM_TOOLS_SPLIT_BREAKPOINT && state.tools_narrow_pushed;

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
        embedded_subheader(theme, title, Some(&subtitle), header_actions)
    };

    let control_card = build_scope_control_card(state, theme, s, win_bridge, selected_count);

    let tab_labels = [
        format!("{} ({})", s.tab_common_apps, state.app_bundles.len()),
        format!("{} ({})", s.tab_installed_apps, state.installed_apps.len()),
        format!(
            "{} ({})",
            s.tab_running_procs,
            state.running_processes.len()
        ),
        format!("{} ({})", s.tab_custom_rules, selected_count),
    ];
    let tab_opts = [
        SegmentOption::new(&tab_labels[0]),
        SegmentOption::new(&tab_labels[1]),
        SegmentOption::new(&tab_labels[2]),
        SegmentOption::new(&tab_labels[3]),
    ];
    let scope_for_tab = scope_str.clone();
    let tabs = prism_segmented_control(
        theme,
        "app-proxy-tabs",
        &tab_opts,
        tab,
        false,
        move |st: &mut HacAppState, idx: usize| {
            st.app_proxy_tab = idx;
            match idx {
                0 if st.app_bundles.is_empty() => st.dispatch(AppCommand::RefreshAppBundles {
                    force: false,
                    scope: scope_for_tab.clone(),
                }),
                1 if st.installed_apps.is_empty() => {
                    st.dispatch(AppCommand::RefreshInstalledApps { force: false })
                }
                2 if st.running_processes.is_empty() => {
                    st.dispatch(AppCommand::RefreshRunningProcesses)
                }
                _ => {}
            }
        },
    );

    let search = el().w(210.0).child(search_pill(
        theme,
        "app-proxy-search-bar",
        s.search_placeholder,
        false,
        &state.app_proxy_search_edit,
        |st: &mut HacAppState| &mut st.app_proxy_search_edit,
    ));

    let only_selected_chip = filter_chip(
        theme,
        "app-proxy-only-selected",
        s.only_selected_filter,
        Some(selected_count),
        state.app_proxy_only_selected,
        |st: &mut HacAppState| {
            st.app_proxy_only_selected = !st.app_proxy_only_selected;
        },
    );

    let scope_for_refresh = scope_str;
    let refresh_btn = prism_top_icon_button(
        theme,
        "app-proxy-refresh",
        HacGlyph::Sync,
        s.refresh,
        false,
        state.apps_loading && tab == 1,
        move |st: &mut HacAppState| match st.app_proxy_tab {
            0 => st.dispatch(AppCommand::RefreshAppBundles {
                force: true,
                scope: scope_for_refresh.clone(),
            }),
            1 => st.dispatch(AppCommand::RefreshInstalledApps { force: true }),
            2 => st.dispatch(AppCommand::RefreshRunningProcesses),
            _ => {
                st.dispatch(AppCommand::RefreshAppBundles {
                    force: true,
                    scope: scope_for_refresh.clone(),
                });
                st.dispatch(AppCommand::RefreshInstalledApps { force: true });
            }
        },
    );

    let toolbar = prism_toolbar(vec![tabs], vec![only_selected_chip, search, refresh_btn]);

    let query = effective_search(state).to_lowercase();
    let content = match tab {
        0 => build_bundles_tab(state, theme, s, detail_w, &query, win_bridge),
        1 => build_installed_apps_tab(state, theme, s, cx, &query, win_bridge),
        2 => build_running_processes_tab(state, theme, s, cx, &query, win_bridge),
        _ => build_selected_rules_tab(state, theme, s, detail_w, &query, win_bridge, layer),
    };

    let mut body_stack = col().w_full().gap(14.0).child(toolbar).child(content);
    if !win_bridge && !state.settings.per_app_enabled {
        body_stack = body_stack.opacity(0.48);
    }

    let scroll_body = col()
        .w_full()
        .gap(14.0)
        .child(control_card)
        .child(body_stack);

    prism_sticky_page(Some(header), None, "app-proxy-page-scroll", scroll_body)
}
