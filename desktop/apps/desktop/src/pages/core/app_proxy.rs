//! Platform-aware App Proxy & Transparent Proxy screen:
//! - **Windows**: WinBridge transparent proxy toggle/status + TUN Per-App mode + Common App
//!   Bundles with per-tool CLI Sync (`sync_active`, `sync_target`, `syncing_tools` guard) +
//!   Installed Apps + Running Processes + Selected Rules.
//! - **Linux**: Strictly hides Windows-only WinBridge controls; exposes TUN Per-App mode,
//!   Common App Bundles + CLI Tool Sync, Installed `.desktop` Apps, Running `/proc` Processes,
//!   and Selected Rules.
//! - **macOS**: Clean platform seam banner (`s.macos_app_bundle_hint`) + TUN Per-App rules.

use std::borrow::Cow;
use std::collections::HashSet;
use std::rc::Rc;

use hacbox_core_client::{
    AppBundleInfo, InstalledAppInfo, PerAppEntry, RunningProcessInfo, WinBridgeState,
    resolve_win_bridge_runtime_state,
};
use hacbox_platform::PlatformKind;
use hacbox_ui::{
    AlertTone, HacTheme, StatusTone, UiStrings, action_bar, empty_state, filter_chip,
    hairline_divider, inline_alert_banner, page_header, pill_button, prism_card, prism_card_padded,
    search_bar, segmented_control, setting_toggle_row, status_badge,
};
use rune::{Cx, El, GrowthSpec, ScrollSpec, col, el, row, text};
use rune_kit::{ButtonVariant, ControlSize, Switch};

use super::compact_button;
use crate::app_state::HacAppState;
use crate::commands::AppCommand;

fn is_win_bridge_scope(state: &HacAppState) -> bool {
    state.platform == PlatformKind::Windows
        && state
            .app_proxy_scope
            .trim()
            .eq_ignore_ascii_case("win_bridge")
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

fn match_mode_label<'a>(mode: &'a str, s: &'static UiStrings) -> &'a str {
    match mode.trim().to_ascii_lowercase().as_str() {
        "dir_prefix" => s.match_mode_dir_prefix,
        "bundle_prefix" => s.match_mode_bundle_prefix,
        "exact_path" => s.match_mode_exact_path,
        "process_name" => s.match_mode_process_name,
        "regex" => s.match_mode_regex,
        _ => mode,
    }
}

fn active_entries(state: &HacAppState) -> &[PerAppEntry] {
    if is_win_bridge_scope(state) {
        &state.settings.win_bridge_entries
    } else {
        &state.settings.per_app_entries
    }
}

fn active_bundles(state: &HacAppState) -> &[String] {
    if is_win_bridge_scope(state) {
        &state.settings.win_bridge_bundles
    } else {
        &state.settings.tun_app_bundles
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
        st.settings.tun_app_bundles.clone()
    };
    if let Some(pos) = bundles.iter().position(|b| b == bundle_id) {
        bundles.remove(pos);
    } else {
        bundles.push(bundle_id.to_string());
    }
    let entries = if win_bridge {
        st.settings.win_bridge_entries.clone()
    } else {
        st.settings.per_app_entries.clone()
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
        st.settings.per_app_entries.clone()
    };
    if let Some(pos) = entries.iter().position(|e| entry_matches_app(e, app)) {
        entries.remove(pos);
    } else {
        let (match_mode, pattern) = if !app.exec_path.trim().is_empty() {
            ("exact_path".to_string(), app.exec_path.clone())
        } else if !app.install_dir.trim().is_empty() {
            ("dir_prefix".to_string(), app.install_dir.clone())
        } else {
            ("process_name".to_string(), app.name.clone())
        };
        let id = if app.id.trim().is_empty() {
            format!("app-{}", pattern)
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
        st.settings.tun_app_bundles.clone()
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
        st.settings.per_app_entries.clone()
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
        st.settings.tun_app_bundles.clone()
    };
    dispatch_save_scope(st, win_bridge, entries, bundles);
}

fn build_platform_header_card(state: &HacAppState, theme: &HacTheme, s: &'static UiStrings) -> El {
    let t = &theme.tokens;
    let win_bridge = is_win_bridge_scope(state);

    match state.platform {
        PlatformKind::Windows => {
            let scope_labels = [s.win_bridge_page_title, s.tun_app_proxy_title];
            let scope_idx = if win_bridge { 0 } else { 1 };
            let scope_seg = segmented_control(
                theme,
                "app-proxy-win-scope",
                &scope_labels,
                scope_idx,
                false,
                |st: &mut HacAppState, idx: usize, _| {
                    let next_scope = if idx == 0 { "win_bridge" } else { "tun" };
                    st.app_proxy_scope = next_scope.to_string();
                    st.dispatch(AppCommand::RefreshAppBundles {
                        force: false,
                        scope: next_scope.to_string(),
                    });
                },
            );

            if win_bridge {
                let wb_state =
                    resolve_win_bridge_runtime_state(Some(&state.status), Some(&state.settings));
                let (wb_tag, wb_tone) = match wb_state {
                    WinBridgeState::Active => (s.win_bridge_ready_tag, StatusTone::Success),
                    WinBridgeState::Standby => (s.win_bridge_standby_tag, StatusTone::Neutral),
                    WinBridgeState::WaitingNetwork => {
                        (s.win_bridge_waiting_tag, StatusTone::Warning)
                    }
                    WinBridgeState::Recovering => (s.win_bridge_recovering_tag, StatusTone::Info),
                    WinBridgeState::Failed => (s.win_bridge_failed_tag, StatusTone::Danger),
                    WinBridgeState::Off => (
                        if state.privilege.win_bridge_available {
                            s.off_label
                        } else {
                            s.win_bridge_missing_tag
                        },
                        if state.privilege.win_bridge_available {
                            StatusTone::Neutral
                        } else {
                            StatusTone::Warning
                        },
                    ),
                };

                let mut children = vec![
                    row()
                        .w_full()
                        .flex_wrap()
                        .center_y()
                        .justify_between()
                        .gap(10.0)
                        .child(scope_seg)
                        .child(status_badge(theme, wb_tag, wb_tone)),
                    hairline_divider(theme),
                    setting_toggle_row(
                        theme,
                        "app-proxy-winbridge-master",
                        s.win_bridge_mode,
                        Some(wb_tag),
                        state.settings.win_bridge_enabled,
                        state.settings.tun_enabled,
                        |st: &mut HacAppState| st.dispatch(AppCommand::ToggleWinBridge),
                    ),
                ];

                if wb_state == WinBridgeState::WaitingNetwork {
                    children.push(inline_alert_banner(
                        theme,
                        AlertTone::Warning,
                        None,
                        state
                            .status
                            .win_bridge_message
                            .as_deref()
                            .unwrap_or(s.win_bridge_waiting_hint),
                        None,
                    ));
                } else if wb_state == WinBridgeState::Failed {
                    children.push(inline_alert_banner(
                        theme,
                        AlertTone::Danger,
                        None,
                        state
                            .status
                            .win_bridge_message
                            .as_deref()
                            .unwrap_or(s.win_bridge_failed_hint),
                        None,
                    ));
                } else if !state.privilege.tun_ready {
                    children.push(inline_alert_banner(
                        theme,
                        AlertTone::Warning,
                        Some(s.tun_need_auth_tag),
                        s.priv_need_win,
                        Some(compact_button(
                            theme,
                            "app-proxy-win-install-svc",
                            s.priv_install_win,
                            ButtonVariant::Contrast,
                            false,
                            |st: &mut HacAppState| st.dispatch(AppCommand::InstallService),
                        )),
                    ));
                }

                prism_card(theme, children)
            } else {
                let mode_labels = [s.app_proxy_bypass, s.app_proxy_allowlist];
                let mode_idx = if state.settings.per_app_bypass_mode {
                    0
                } else {
                    1
                };
                prism_card(
                    theme,
                    vec![
                        row()
                            .w_full()
                            .flex_wrap()
                            .center_y()
                            .justify_between()
                            .gap(10.0)
                            .child(scope_seg)
                            .child(status_badge(
                                theme,
                                if state.privilege.tun_ready {
                                    s.tun_ready_tag
                                } else {
                                    s.tun_need_auth_tag
                                },
                                if state.privilege.tun_ready {
                                    StatusTone::Success
                                } else {
                                    StatusTone::Warning
                                },
                            )),
                        hairline_divider(theme),
                        setting_toggle_row(
                            theme,
                            "app-proxy-tun-master",
                            s.tun_per_app_enabled,
                            None,
                            state.settings.per_app_enabled,
                            false,
                            |st: &mut HacAppState| {
                                st.dispatch(AppCommand::SaveAppProxy {
                                    enabled: !st.settings.per_app_enabled,
                                    bypass_mode: st.settings.per_app_bypass_mode,
                                    entries: st.settings.per_app_entries.clone(),
                                    bundles: st.settings.tun_app_bundles.clone(),
                                });
                            },
                        ),
                        row()
                            .w_full()
                            .px(12.0)
                            .center_y()
                            .justify_between()
                            .gap(10.0)
                            .child(
                                text(s.app_proxy_enabled)
                                    .font(theme.kit.ty.small_medium)
                                    .color(t.text_muted)
                                    .single_line(),
                            )
                            .child(segmented_control(
                                theme,
                                "app-proxy-bypass-seg",
                                &mode_labels,
                                mode_idx,
                                false,
                                |st: &mut HacAppState, idx: usize, _| {
                                    st.dispatch(AppCommand::SaveAppProxy {
                                        enabled: st.settings.per_app_enabled,
                                        bypass_mode: idx == 0,
                                        entries: st.settings.per_app_entries.clone(),
                                        bundles: st.settings.tun_app_bundles.clone(),
                                    });
                                },
                            )),
                    ],
                )
            }
        }
        PlatformKind::Linux => {
            // Strictly hide all Windows-only WinBridge controls on Linux!
            let mode_labels = [s.app_proxy_bypass, s.app_proxy_allowlist];
            let mode_idx = if state.settings.per_app_bypass_mode {
                0
            } else {
                1
            };
            let mut children = vec![
                row()
                    .w_full()
                    .center_y()
                    .justify_between()
                    .child(
                        text(s.tun_app_proxy_title)
                            .font(theme.kit.ty.body_medium)
                            .color(t.text)
                            .single_line(),
                    )
                    .child(status_badge(
                        theme,
                        if state.privilege.tun_ready {
                            s.tun_ready_tag
                        } else {
                            s.tun_need_auth_tag
                        },
                        if state.privilege.tun_ready {
                            StatusTone::Success
                        } else {
                            StatusTone::Warning
                        },
                    )),
                inline_alert_banner(
                    theme,
                    AlertTone::Info,
                    None,
                    s.linux_desktop_apps_hint,
                    None,
                ),
                setting_toggle_row(
                    theme,
                    "app-proxy-linux-tun-master",
                    s.tun_per_app_enabled,
                    None,
                    state.settings.per_app_enabled,
                    false,
                    |st: &mut HacAppState| {
                        st.dispatch(AppCommand::SaveAppProxy {
                            enabled: !st.settings.per_app_enabled,
                            bypass_mode: st.settings.per_app_bypass_mode,
                            entries: st.settings.per_app_entries.clone(),
                            bundles: st.settings.tun_app_bundles.clone(),
                        });
                    },
                ),
                row()
                    .w_full()
                    .px(12.0)
                    .center_y()
                    .justify_between()
                    .child(
                        text(s.app_proxy_enabled)
                            .font(theme.kit.ty.small_medium)
                            .color(t.text_muted)
                            .single_line(),
                    )
                    .child(segmented_control(
                        theme,
                        "app-proxy-linux-bypass-seg",
                        &mode_labels,
                        mode_idx,
                        false,
                        |st: &mut HacAppState, idx: usize, _| {
                            st.dispatch(AppCommand::SaveAppProxy {
                                enabled: st.settings.per_app_enabled,
                                bypass_mode: idx == 0,
                                entries: st.settings.per_app_entries.clone(),
                                bundles: st.settings.tun_app_bundles.clone(),
                            });
                        },
                    )),
            ];
            if !state.privilege.tun_ready {
                children.push(inline_alert_banner(
                    theme,
                    AlertTone::Warning,
                    Some(s.tun_need_auth_tag),
                    s.priv_need_linux,
                    Some(compact_button(
                        theme,
                        "app-proxy-linux-install-svc",
                        s.priv_install_linux,
                        ButtonVariant::Contrast,
                        false,
                        |st: &mut HacAppState| st.dispatch(AppCommand::InstallService),
                    )),
                ));
            }
            prism_card(theme, children)
        }
        PlatformKind::MacOS => {
            // Clean platform seam fallback on macOS (no Windows-only controls).
            prism_card(
                theme,
                vec![
                    inline_alert_banner(
                        theme,
                        AlertTone::Info,
                        Some(s.app_proxy_title),
                        s.macos_app_bundle_hint,
                        None,
                    ),
                    setting_toggle_row(
                        theme,
                        "app-proxy-mac-tun-master",
                        s.tun_per_app_enabled,
                        None,
                        state.settings.per_app_enabled,
                        false,
                        |st: &mut HacAppState| {
                            st.dispatch(AppCommand::SaveAppProxy {
                                enabled: !st.settings.per_app_enabled,
                                bypass_mode: st.settings.per_app_bypass_mode,
                                entries: st.settings.per_app_entries.clone(),
                                bundles: st.settings.tun_app_bundles.clone(),
                            });
                        },
                    ),
                ],
            )
        }
    }
}

fn build_bundles_tab(
    state: &HacAppState,
    theme: &HacTheme,
    s: &'static UiStrings,
    query: &str,
    win_bridge: bool,
) -> El {
    let t = &theme.tokens;
    let scope = effective_scope(state).to_string();
    let active_set: HashSet<&str> = active_bundles(state).iter().map(String::as_str).collect();

    let filtered: Vec<&AppBundleInfo> = state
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
            Some(pill_button(
                theme,
                "app-bundles-empty-refresh",
                s.refresh,
                false,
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

    let cards: Vec<El> = filtered
        .into_iter()
        .map(|b| {
            let bid = b.id.clone();
            let enabled = active_set.contains(b.id.as_str());
            let syncing = state.syncing_tools.contains(&b.id);
            let sync_active = b.sync_active;

            let mut badges = row().center_y().flex_wrap().gap(6.0);
            if !b.category.trim().is_empty() {
                badges = badges.child(status_badge(theme, b.category.clone(), StatusTone::Neutral));
            }
            if b.installed {
                badges = badges.child(status_badge(theme, s.installed_badge, StatusTone::Success));
            }
            if b.supports_sync && sync_active {
                badges = badges.child(status_badge(
                    theme,
                    s.sync_config_active,
                    StatusTone::Accent,
                ));
            }

            let hints = if b.process_hints.is_empty() {
                String::new()
            } else {
                b.process_hints.join(", ")
            };

            let mut info = col().grow(1.0).shrink().min_w(180.0).gap(4.0).child(
                row()
                    .center_y()
                    .flex_wrap()
                    .gap(8.0)
                    .child(
                        text(b.name.clone())
                            .font(theme.kit.ty.ui_medium)
                            .color(t.text)
                            .single_line(),
                    )
                    .child(badges),
            );
            if !hints.is_empty() {
                info = info.child(
                    text(hints)
                        .font(theme.kit.ty.mono)
                        .color(t.text_muted)
                        .single_line(),
                );
            }
            if let Some(ref target) = b.sync_target
                && !target.trim().is_empty()
            {
                info = info.child(
                    text(target.clone())
                        .font(theme.kit.ty.small)
                        .color(t.text_faint)
                        .single_line(),
                );
            }

            let mut controls = row().center_y().gap(8.0);
            if b.supports_sync {
                let sync_id = bid.clone();
                let sync_scope = scope.clone();
                controls = controls.child(compact_button(
                    theme,
                    format!("bundle-sync-{bid}"),
                    if syncing {
                        "…"
                    } else if sync_active {
                        s.sync_config_active
                    } else {
                        s.sync_config_btn
                    },
                    if sync_active {
                        ButtonVariant::Contrast
                    } else {
                        ButtonVariant::Neutral
                    },
                    syncing,
                    move |st: &mut HacAppState| {
                        if !st.syncing_tools.contains(&sync_id) {
                            st.begin_tool_sync(&sync_id);
                            st.dispatch(AppCommand::SyncLocalTool {
                                id: sync_id.clone(),
                                enable: !sync_active,
                                scope: sync_scope.clone(),
                            });
                        }
                    },
                ));
            }

            let toggle_id = bid.clone();
            let switch = Switch::new(enabled)
                .key(format!("bundle-toggle-{bid}"))
                .label(b.name.clone())
                .hide_label()
                .track_on_color(t.primary)
                .control_size(ControlSize::Regular)
                .on_toggle(move |st: &mut HacAppState| {
                    toggle_bundle(st, win_bridge, &toggle_id);
                })
                .build(&theme.kit);
            controls = controls.child(switch);

            prism_card_padded(
                theme,
                12.0,
                vec![
                    row()
                        .w_full()
                        .flex_wrap()
                        .center_y()
                        .justify_between()
                        .gap(10.0)
                        .child(info)
                        .child(controls),
                ],
            )
        })
        .collect();

    col().w_full().gap(8.0).children(cards)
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
            Some(pill_button(
                theme,
                "apps-installed-empty-refresh",
                s.refresh,
                false,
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
    let viewport_h = (cx.window_height() - 340.0).clamp(280.0, 860.0);

    prism_card_padded(
        theme,
        10.0,
        vec![
            col()
                .key("apps-installed-virtual-viewport")
                .w_full()
                .h(viewport_h)
                .scroll(ScrollSpec {
                    stick_bottom: false,
                })
                .child(
                    col()
                        .key("apps-installed-virtual-rows")
                        .w_full()
                        .gap(4.0)
                        .growth(GrowthSpec::default())
                        .virtual_rows(
                            count,
                            52.0,
                            move |_st: &HacAppState, i: usize| {
                                let k = keys_rc
                                    .get(i)
                                    .map(|a| format!("iapp-{}-{}", a.id, a.exec_path))
                                    .unwrap_or_else(|| format!("iapp-{i}"));
                                Cow::Owned(k)
                            },
                            move |st: &HacAppState, i: usize| {
                                let Some(app) = build_rc.get(i) else {
                                    return el().h(52.0);
                                };
                                let t = &theme_owned.tokens;
                                let checked =
                                    active_entries(st).iter().any(|e| entry_matches_app(e, app));
                                let app_clone = app.clone();
                                let subtitle = if !app.exec_path.trim().is_empty() {
                                    app.exec_path.as_str()
                                } else {
                                    app.bundle_id.as_deref().unwrap_or("")
                                };

                                row()
                                    .w_full()
                                    .min_h(48.0)
                                    .px(10.0)
                                    .py(6.0)
                                    .gap(10.0)
                                    .center_y()
                                    .justify_between()
                                    .radius(t.radii.control)
                                    .fill(if checked {
                                        t.primary_soft
                                    } else {
                                        t.sidebar_well
                                    })
                                    .child(
                                        col()
                                            .grow(1.0)
                                            .shrink()
                                            .min_w(0.0)
                                            .gap(2.0)
                                            .child(
                                                text(app.name.clone())
                                                    .font(theme_owned.kit.ty.ui_medium)
                                                    .color(t.text)
                                                    .single_line(),
                                            )
                                            .child(
                                                text(subtitle.to_string())
                                                    .font(theme_owned.kit.ty.mono)
                                                    .color(t.text_muted)
                                                    .single_line(),
                                            ),
                                    )
                                    .child(
                                        Switch::new(checked)
                                            .key(format!("iapp-sw-{i}"))
                                            .label(app.name.clone())
                                            .hide_label()
                                            .track_on_color(t.primary)
                                            .control_size(ControlSize::Regular)
                                            .on_toggle(move |st: &mut HacAppState| {
                                                toggle_installed_app(st, win_bridge, &app_clone);
                                            })
                                            .build(&theme_owned.kit),
                                    )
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
            Some(pill_button(
                theme,
                "apps-procs-empty-refresh",
                s.refresh,
                false,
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
    let viewport_h = (cx.window_height() - 340.0).clamp(280.0, 860.0);

    prism_card_padded(
        theme,
        10.0,
        vec![
            col()
                .key("apps-procs-virtual-viewport")
                .w_full()
                .h(viewport_h)
                .scroll(ScrollSpec {
                    stick_bottom: false,
                })
                .child(
                    col()
                        .key("apps-procs-virtual-rows")
                        .w_full()
                        .gap(4.0)
                        .growth(GrowthSpec::default())
                        .virtual_rows(
                            count,
                            50.0,
                            move |_st: &HacAppState, i: usize| {
                                let k = keys_rc
                                    .get(i)
                                    .map(|p| format!("proc-{}-{}", p.pid, p.name))
                                    .unwrap_or_else(|| format!("proc-{i}"));
                                Cow::Owned(k)
                            },
                            move |st: &HacAppState, i: usize| {
                                let Some(proc_info) = build_rc.get(i) else {
                                    return el().h(50.0);
                                };
                                let t = &theme_owned.tokens;
                                let checked = active_entries(st)
                                    .iter()
                                    .any(|e| entry_matches_proc(e, proc_info));
                                let proc_clone = proc_info.clone();

                                row()
                                    .w_full()
                                    .min_h(46.0)
                                    .px(10.0)
                                    .py(6.0)
                                    .gap(10.0)
                                    .center_y()
                                    .justify_between()
                                    .radius(t.radii.control)
                                    .fill(if checked {
                                        t.primary_soft
                                    } else {
                                        t.sidebar_well
                                    })
                                    .child(
                                        col()
                                            .grow(1.0)
                                            .shrink()
                                            .min_w(0.0)
                                            .gap(2.0)
                                            .child(
                                                row()
                                                    .center_y()
                                                    .gap(8.0)
                                                    .child(
                                                        text(proc_info.name.clone())
                                                            .font(theme_owned.kit.ty.ui_medium)
                                                            .color(t.text)
                                                            .single_line(),
                                                    )
                                                    .child(status_badge(
                                                        &theme_owned,
                                                        format!("PID {}", proc_info.pid),
                                                        StatusTone::Neutral,
                                                    )),
                                            )
                                            .child(
                                                text(proc_info.exec_path.clone())
                                                    .font(theme_owned.kit.ty.mono)
                                                    .color(t.text_muted)
                                                    .single_line(),
                                            ),
                                    )
                                    .child(
                                        Switch::new(checked)
                                            .key(format!("proc-sw-{}-{}", proc_info.pid, i))
                                            .label(proc_info.name.clone())
                                            .hide_label()
                                            .track_on_color(t.primary)
                                            .control_size(ControlSize::Regular)
                                            .on_toggle(move |st: &mut HacAppState| {
                                                toggle_running_process(st, win_bridge, &proc_clone);
                                            })
                                            .build(&theme_owned.kit),
                                    )
                            },
                        ),
                ),
        ],
    )
}

fn build_selected_rules_tab(
    state: &HacAppState,
    theme: &HacTheme,
    s: &'static UiStrings,
    query: &str,
    win_bridge: bool,
) -> El {
    let t = &theme.tokens;
    let entries = active_entries(state);

    let filtered: Vec<(usize, &PerAppEntry)> = entries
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

    if filtered.is_empty() {
        return empty_state(theme, s.tab_custom_rules, s.no_per_app_rules_hint, None);
    }

    let rows: Vec<El> = filtered
        .into_iter()
        .map(|(orig_idx, entry)| {
            let entry_id = entry.id.clone();
            let entry_pattern = entry.pattern.clone();
            let enabled = entry.enabled;

            let toggle_id = entry_id.clone();
            let toggle_pat = entry_pattern.clone();
            let del_id = entry_id.clone();
            let del_pat = entry_pattern.clone();

            row()
                .key(format!("selected-rule-{orig_idx}-{entry_id}"))
                .w_full()
                .min_h(48.0)
                .px(10.0)
                .py(8.0)
                .gap(10.0)
                .center_y()
                .justify_between()
                .radius(t.radii.control)
                .fill(if orig_idx % 2 == 1 {
                    t.sidebar_well
                } else {
                    t.card
                })
                .child(
                    row()
                        .grow(1.0)
                        .shrink()
                        .min_w(0.0)
                        .center_y()
                        .gap(10.0)
                        .child(
                            Switch::new(enabled)
                                .key(format!("sel-rule-sw-{orig_idx}"))
                                .label(entry.name.clone())
                                .hide_label()
                                .track_on_color(t.primary)
                                .control_size(ControlSize::Small)
                                .on_toggle(move |st: &mut HacAppState| {
                                    let mut next = if win_bridge {
                                        st.settings.win_bridge_entries.clone()
                                    } else {
                                        st.settings.per_app_entries.clone()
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
                                        st.settings.tun_app_bundles.clone()
                                    };
                                    dispatch_save_scope(st, win_bridge, next, bundles);
                                })
                                .build(&theme.kit),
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
                                        .gap(6.0)
                                        .child(
                                            text(entry.name.clone())
                                                .font(theme.kit.ty.ui_medium)
                                                .color(if enabled { t.text } else { t.text_faint })
                                                .single_line(),
                                        )
                                        .child(status_badge(
                                            theme,
                                            match_mode_label(&entry.match_mode, s),
                                            StatusTone::Neutral,
                                        )),
                                )
                                .child(
                                    text(entry.pattern.clone())
                                        .font(theme.kit.ty.mono)
                                        .color(t.text_muted)
                                        .single_line(),
                                ),
                        ),
                )
                .child(compact_button(
                    theme,
                    format!("sel-rule-del-{orig_idx}"),
                    s.delete,
                    ButtonVariant::GhostMuted,
                    false,
                    move |st: &mut HacAppState| {
                        let mut next = if win_bridge {
                            st.settings.win_bridge_entries.clone()
                        } else {
                            st.settings.per_app_entries.clone()
                        };
                        next.retain(|e| !(e.id == del_id && e.pattern == del_pat));
                        let bundles = if win_bridge {
                            st.settings.win_bridge_bundles.clone()
                        } else {
                            st.settings.tun_app_bundles.clone()
                        };
                        dispatch_save_scope(st, win_bridge, next, bundles);
                    },
                ))
        })
        .collect();

    prism_card_padded(theme, 10.0, rows)
}

pub fn view_app_proxy(
    state: &HacAppState,
    theme: &HacTheme,
    s: &'static UiStrings,
    cx: &mut Cx<HacAppState>,
    _layer: &mut Vec<El>,
) -> El {
    let win_bridge = is_win_bridge_scope(state);
    let scope_str = effective_scope(state).to_string();
    let selected_count =
        active_entries(state).iter().filter(|e| e.enabled).count() + active_bundles(state).len();

    let title = if win_bridge {
        s.win_bridge_page_title
    } else {
        s.app_proxy_title
    };
    let subtitle = s.app_proxy_selected_count(selected_count);
    let tab = state.app_proxy_tab.min(3);

    let scope_for_refresh = scope_str.clone();
    let header = page_header(
        theme,
        title,
        Some(&subtitle),
        vec![pill_button(
            theme,
            "app-proxy-refresh",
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
        )],
    );

    let platform_card = build_platform_header_card(state, theme, s);

    let tab_labels = [
        s.tab_common_apps,
        s.tab_installed_apps,
        s.tab_running_procs,
        s.tab_custom_rules,
    ];
    let scope_for_tab = scope_str;
    let tabs = segmented_control(
        theme,
        "app-proxy-tabs",
        &tab_labels,
        tab,
        false,
        move |st: &mut HacAppState, idx: usize, _| {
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

    let search = el().w(240.0).child(search_bar(
        theme,
        "app-proxy-search-bar",
        s.search_placeholder,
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

    let toolbar = action_bar(theme, vec![tabs], vec![search, only_selected_chip]);

    let query = effective_search(state).to_lowercase();
    let content = match tab {
        0 => build_bundles_tab(state, theme, s, &query, win_bridge),
        1 => build_installed_apps_tab(state, theme, s, cx, &query, win_bridge),
        2 => build_running_processes_tab(state, theme, s, cx, &query, win_bridge),
        _ => build_selected_rules_tab(state, theme, s, &query, win_bridge),
    };

    col()
        .w_full()
        .gap(12.0)
        .child(header)
        .child(platform_card)
        .child(toolbar)
        .child(content)
}
