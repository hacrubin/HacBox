//! Unified Platform-Aware Per-App Scope screen (`PerAppScopeView.tsx` 1:1 rebuild):
//! - Cleanly backs BOTH `NavPage::WinBridge` (native transparent proxy) AND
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
use std::hash::{Hash, Hasher};
use std::path::Path;
use std::rc::Rc;
use std::time::Duration;

use hacbox_core_client::{
    AppBundleInfo, InstalledAppInfo, PerAppEntry, RunningProcessInfo, WinBridgeState,
    resolve_win_bridge_runtime_state,
};
use hacbox_platform::PlatformKind;
use hacbox_ui::{
    AlertTone, HacGlyph, HacTheme, PRISM_TOOLS_SPLIT_BREAKPOINT, Placement, PrismButtonSize,
    PrismButtonVariant, PrismSelectOption, SegmentOption, StatusTone, ToastTone, UiStrings,
    app_bundle_icon, app_icon_tile, empty_state, filter_chip, hac_icon, hairline_divider,
    hairline_divider_inset, inline_alert_banner, prism_checkbox, prism_group_label,
    prism_grouped_card, prism_pill_button, prism_segmented_control, prism_select,
    prism_sticky_page_for, prism_switch, prism_switch_row, prism_toolbar, prism_top_icon_button,
    search_pill, status_dot, tiny_tag_pill,
};
use rune::{
    Color, Cursor, Cx, El, FileDialogOptions, GrowthSpec, Shadow, Tx, col, el, memo, row, text,
};

use super::{embedded_subheader, micro_icon_button};
use crate::app_state::{HacAppState, NavPage};
use crate::commands::{AppCommand, ProxyMode};

fn is_win_bridge_scope(state: &HacAppState) -> bool {
    if !state.bridge_supported() {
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
        st.dispatch_app_edit(AppCommand::SaveWinBridge {
            enabled: st.settings.win_bridge_enabled,
            entries,
            bundles,
        });
    } else {
        st.dispatch_app_edit(AppCommand::SaveAppProxy {
            enabled: st.settings.per_app_enabled,
            bypass_mode: st.settings.per_app_bypass_mode,
            entries,
            bundles,
        });
    }
}

fn toggle_bundle(st: &mut HacAppState, win_bridge: bool, bundle_id: &str) {
    st.hovered_bundle_id = None;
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
            WinBridgeState::Active => (
                if state.platform == PlatformKind::Linux {
                    "eBPF"
                } else {
                    s.win_bridge_ready_tag
                },
                StatusTone::Success,
            ),
            WinBridgeState::Standby => (s.win_bridge_standby_tag, StatusTone::Neutral),
            WinBridgeState::WaitingNetwork => (s.win_bridge_waiting_tag, StatusTone::Warning),
            WinBridgeState::Recovering => (s.win_bridge_recovering_tag, StatusTone::Info),
            WinBridgeState::Failed => (s.win_bridge_failed_tag, StatusTone::Danger),
            WinBridgeState::Off => (
                if state.win_bridge_needs_auth() {
                    s.tun_need_auth_tag
                } else if state.privilege.win_bridge_available {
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
            false,
            |st: &mut HacAppState| {
                let next = !st.settings.win_bridge_enabled;
                if next && st.win_bridge_needs_auth() {
                    st.open_privilege_prompt(true);
                    return;
                }
                st.settings.win_bridge_enabled = next;
                if next {
                    st.settings.tun_enabled = false;
                }
                st.dispatch(AppCommand::ToggleProxyMode(ProxyMode::Transparent));
            },
        )];

        if wb_state == WinBridgeState::WaitingNetwork {
            children.push(
                el().key("wb-alert-waiting")
                    .w_full()
                    .px(16.0)
                    .pb(14.0)
                    .child(inline_alert_banner(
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
                el().key("wb-alert-failed")
                    .w_full()
                    .px(16.0)
                    .pb(14.0)
                    .child(inline_alert_banner(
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
        }
        let linux_auth = state.bridge_needs_service();
        if state.win_bridge_needs_auth() {
            let (hint, label) = if linux_auth {
                if state.privilege.service_installed {
                    (s.bridge_update_linux, s.bridge_reinstall_linux)
                } else {
                    (s.bridge_auth_linux, s.priv_install_linux)
                }
            } else if state.privilege.service_installed {
                (s.priv_mismatch_win, s.priv_update_win)
            } else {
                (s.bridge_need_win, s.priv_install_win)
            };
            children.push(el().key("wb-alert-priv").w_full().px(16.0).pb(14.0).child(
                inline_alert_banner(
                    theme,
                    AlertTone::Warning,
                    Some(s.tun_need_auth_tag),
                    hint,
                    Some(prism_pill_button(
                        theme,
                        "app-proxy-win-install-svc",
                        label,
                        Some(HacGlyph::Key),
                        PrismButtonVariant::Primary,
                        PrismButtonSize::Sm,
                        false,
                        move |st: &mut HacAppState| {
                            st.dispatch(if linux_auth {
                                AppCommand::AuthorizeBridge {
                                    enable_after: false,
                                }
                            } else {
                                AppCommand::InstallService
                            })
                        },
                    )),
                ),
            ));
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
    children.push(prism_switch_row(
        theme,
        "app-proxy-tun-master",
        Some(HacGlyph::Apps),
        s.tun_per_app_enabled,
        (state.platform == PlatformKind::Linux).then_some(s.linux_desktop_apps_hint),
        state.settings.per_app_enabled,
        false,
        |st: &mut HacAppState| {
            st.dispatch_app_edit(AppCommand::SaveAppProxy {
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
                    st.dispatch_app_edit(AppCommand::SaveAppProxy {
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
        let service_busy = state.platform == PlatformKind::MacOS
            && crate::commands::mac_network_in_use(&state.status);
        let (priv_desc, install_label) = match state.platform {
            PlatformKind::Windows if state.privilege.service_installed => {
                (s.priv_mismatch_win, s.priv_update_win)
            }
            PlatformKind::Windows => (s.priv_need_win, s.priv_install_win),
            PlatformKind::Linux => (s.priv_need_linux, s.priv_install_linux),
            PlatformKind::MacOS => s.macos_network_approval(state.privilege.service_installed),
        };
        children.push(el().w_full().px(16.0).pb(14.0).child(inline_alert_banner(
            theme,
            AlertTone::Warning,
            Some(s.tun_need_auth_tag),
            if service_busy {
                s.macos_network_in_use
            } else {
                priv_desc
            },
            Some(prism_pill_button(
                theme,
                "app-proxy-tun-install-svc",
                install_label,
                Some(HacGlyph::Key),
                PrismButtonVariant::Primary,
                PrismButtonSize::Sm,
                service_busy,
                |st: &mut HacAppState| {
                    st.dispatch(if st.platform == PlatformKind::MacOS {
                        AppCommand::ManageMacNetwork {
                            action: crate::commands::MacNetworkAction::Register,
                        }
                    } else {
                        AppCommand::InstallService
                    })
                },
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

/// Builds the 1:1 Electron `PrismTooltip rich` floating card for a Common App Bundle
/// (`PerAppScopeView.tsx:526-590`, Image 6): header (`name` + green `• 已安装` pill),
/// `匹配进程` wrapped mono chips, `安装路径` wrapped mono paths, and `1px` divider + green
/// `同步代理` URL. Mounted via pure-CPU `rune_kit::popover::anchored` (`0 NeedsGpu`, non-blocking).
fn mount_bundle_hover_card(
    theme: &HacTheme,
    s: &'static UiStrings,
    b: &AppBundleInfo,
    is_gpu: bool,
    layer: &mut Vec<El>,
) {
    let t = &theme.tokens;
    let mut sections: Vec<El> = Vec::new();

    // 1. Header: Bundle Name + optional green `• 已安装` badge
    let mut hdr = row().w_full().center_y().justify_between().gap(8.0).child(
        text(b.name.clone())
            .font(theme.ty.caption_medium)
            .color(t.text)
            .truncate()
            .grow(1.0)
            .shrink(),
    );
    if b.installed {
        hdr = hdr.child(
            row()
                .px(6.0)
                .py(2.0)
                .gap(4.0)
                .center_y()
                .radius(6.0)
                .fill(t.green_soft)
                .child(status_dot(t.green, 5.5))
                .child(
                    text(s.installed_badge)
                        .font(theme.ty.micro)
                        .color(t.green)
                        .single_line(),
                ),
        );
    }
    sections.push(hdr);

    // 2. Matched process hints as wrapped mono pills
    if !b.process_hints.is_empty() {
        let mut chips = row().w_full().min_w(0.0).flex_wrap().gap(4.0);
        for proc_name in &b.process_hints {
            chips = chips.child(
                el().px(6.0)
                    .py(2.0)
                    .max_w(292.0)
                    .radius(6.0)
                    .fill(t.block)
                    .child(
                        text(proc_name.clone())
                            .font(theme.ty.mono_sm)
                            .color(t.text)
                            .truncate(),
                    ),
            );
        }
        sections.push(
            col()
                .w_full()
                .min_w(0.0)
                .gap(4.0)
                .child(
                    text(s.bundle_processes_label)
                        .font(theme.ty.micro)
                        .color(t.text_faint)
                        .single_line(),
                )
                .child(chips),
        );
    }

    // 3. Detected installation directories (break long unspaced Windows paths inside popover bounds)
    let paths: Vec<&str> = b
        .detected_paths
        .iter()
        .map(String::as_str)
        .map(str::trim)
        .filter(|p| !p.is_empty())
        .collect();
    if !paths.is_empty() {
        let mut path_list = col().w_full().min_w(0.0).gap(2.0);
        for (idx, p) in paths.into_iter().enumerate() {
            path_list = path_list.child(
                text(p.to_owned())
                    .key(format!("bundle-hover-path-{}-{idx}", b.id))
                    .font(theme.ty.mono_sm)
                    .color(t.text_muted)
                    .wrap_anywhere()
                    .w_full()
                    .min_w(0.0),
            );
        }
        sections.push(
            col()
                .w_full()
                .min_w(0.0)
                .gap(2.0)
                .child(
                    text(s.bundle_install_dir_label)
                        .font(theme.ty.micro)
                        .color(t.text_faint)
                        .single_line(),
                )
                .child(path_list),
        );
    }

    // 4. Synced proxy target footer (`1px` divider + green URL)
    if let Some(ref target) = b.sync_target
        && !target.trim().is_empty()
    {
        sections.push(
            col()
                .w_full()
                .min_w(0.0)
                .gap(6.0)
                .child(hairline_divider(theme))
                .child(
                    row()
                        .w_full()
                        .min_w(0.0)
                        .center_y()
                        .justify_between()
                        .gap(8.0)
                        .child(
                            text(s.bundle_synced_proxy_label)
                                .font(theme.ty.micro)
                                .color(t.text_faint)
                                .single_line(),
                        )
                        .child(
                            text(target.trim().to_owned())
                                .font(theme.ty.mono_sm)
                                .color(t.green)
                                .truncate(),
                        ),
                ),
        );
    }

    let surface = rune_kit::over(t.popover, t.card);
    let mut tip_card = col()
        .key(format!("bundle-hover-card-{}", b.id))
        .role("tooltip")
        .min_w(220.0)
        .max_w(320.0)
        .px(14.0)
        .py(12.0)
        .gap(8.0)
        .radius(16.0)
        .continuous_corners()
        .fill(surface)
        .children(sections);
    if is_gpu {
        tip_card = tip_card
            .border(1.0, t.popover_border)
            .box_shadow(t.shadows.popover)
            .box_shadow(t.shadows.popover_ambient);
    } else {
        // CPU mode: crisp 0.5pt border + single lightweight blur-10 shadow avoids dual
        // 28+6px Gaussian raster passes across ~36% of the viewport on pointer hover.
        let cpu_shadow = Shadow {
            x: 0.0,
            y: 4.0,
            blur: 10.0,
            spread: 0.0,
            color: Color::srgb(0x0F172A).alpha(if theme.is_dark() { 0.28 } else { 0.10 }),
            inset: false,
        };
        tip_card = tip_card
            .border(0.5, t.popover_border)
            .box_shadow(cpu_shadow);
    }

    layer.push(rune_kit::popover::anchored(
        &theme.kit,
        tip_card,
        &format!("bundle-card-{}", b.id),
        Placement::Bottom,
        8.0,
    ));
}

fn bundle_matches_filter(
    b: &AppBundleInfo,
    active_set: &HashSet<&str>,
    only_selected: bool,
    query: &str,
) -> bool {
    let is_on = active_set.contains(b.id.as_str());
    if only_selected && !is_on && !b.sync_active {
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
}

#[allow(clippy::too_many_arguments)]
fn build_bundles_tab(
    state: &HacAppState,
    theme: &HacTheme,
    s: &'static UiStrings,
    detail_w: f32,
    query: &str,
    win_bridge: bool,
    is_gpu: bool,
    layer: &mut Vec<El>,
) -> El {
    let t = &theme.tokens;
    let scope = effective_scope(state).to_string();
    let active_bundles_slice = active_bundles(state);
    let cols = (((detail_w + 12.0) / (270.0 + 12.0)).floor() as usize).clamp(1, 3);

    // Mount rich floating hover card in overlay layer OUTSIDE `memo` so pointer hover across
    // cards never invalidates or rebuilds the underlying bundle grid.
    if let Some(hovered_id) = state.hovered_bundle_id.as_deref()
        && let Some(hovered_bundle) = state.app_bundles.iter().find(|b| b.id == hovered_id)
    {
        let active_set: HashSet<&str> = active_bundles_slice.iter().map(String::as_str).collect();
        if bundle_matches_filter(
            hovered_bundle,
            &active_set,
            state.app_proxy_only_selected,
            query,
        ) {
            mount_bundle_hover_card(theme, s, hovered_bundle, is_gpu, layer);
        }
    }

    let bundles_version = {
        let mut h = std::collections::hash_map::DefaultHasher::new();
        win_bridge.hash(&mut h);
        scope.hash(&mut h);
        cols.hash(&mut h);
        query.hash(&mut h);
        state.app_proxy_only_selected.hash(&mut h);
        theme.appearance.hash(&mut h);
        theme.palette.hash(&mut h);
        s.locale.hash(&mut h);
        active_bundles_slice.len().hash(&mut h);
        for id in active_bundles_slice {
            id.hash(&mut h);
        }
        state.syncing_tools.len().hash(&mut h);
        let mut sync_mix = 0u64;
        for id in &state.syncing_tools {
            let mut sh = std::collections::hash_map::DefaultHasher::new();
            id.hash(&mut sh);
            sync_mix = sync_mix.wrapping_add(sh.finish());
        }
        sync_mix.hash(&mut h);
        state.app_bundles.len().hash(&mut h);
        for b in &state.app_bundles {
            b.id.hash(&mut h);
            b.name.hash(&mut h);
            b.category.hash(&mut h);
            b.installed.hash(&mut h);
            b.supports_sync.hash(&mut h);
            b.sync_active.hash(&mut h);
            b.process_hints.hash(&mut h);
            b.icon_data.as_deref().map(str::len).hash(&mut h);
        }
        h.finish()
    };

    memo("app-proxy-bundles-grid", bundles_version, || {
        let active_set: HashSet<&str> = active_bundles_slice.iter().map(String::as_str).collect();
        let mut filtered: Vec<&AppBundleInfo> = state
            .app_bundles
            .iter()
            .filter(|b| bundle_matches_filter(b, &active_set, state.app_proxy_only_selected, query))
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

                let card_fill = if enabled {
                    rune_kit::over(t.primary.alpha(0.08), t.card)
                } else {
                    t.card
                };

                let toggle_id_cb = bid.clone();
                let toggle_id_card = bid.clone();
                let hover_bid = bid.clone();

                let mut title_row = row().w_full().min_w(0.0).center_y().gap(6.0).child(
                    text(b.name.clone())
                        .font(theme.ty.body_medium)
                        .color(if enabled { t.primary } else { t.text })
                        .truncate(),
                );
                if b.installed {
                    title_row = title_row.child(status_dot(t.green, 6.0));
                }

                let hints_text = if b.process_hints.len() <= 2 {
                    b.process_hints.join(", ")
                } else {
                    format!(
                        "{} +{}",
                        b.process_hints[..2].join(", "),
                        b.process_hints.len() - 2
                    )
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
                                st.hovered_bundle_id = None;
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
                    .hover_delays(Duration::from_millis(260), Duration::from_millis(40))
                    .on_hover_change(move |st: &mut HacAppState, inside: bool, _tx: &mut Tx| {
                        if inside {
                            st.hovered_bundle_id = Some(hover_bid.clone());
                        } else if st.hovered_bundle_id.as_deref() == Some(hover_bid.as_str()) {
                            st.hovered_bundle_id = None;
                        }
                    })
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
                            .child(app_bundle_icon(&b.id, b.icon_data.as_deref(), 36.0))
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
                let mut r = row().w_full().gap(12.0).items_start();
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
                    .child(col().w_full().gap(12.0).children(grid_rows)),
            );
        }

        sections
    })
}

fn build_installed_apps_tab(
    state: &HacAppState,
    theme: &HacTheme,
    s: &'static UiStrings,
    detail_w: f32,
    query: &str,
    win_bridge: bool,
) -> El {
    let entries = active_entries(state);
    let cols = (((detail_w + 12.0) / (240.0 + 12.0)).floor() as usize).clamp(1, 4);

    let installed_version = {
        let mut h = std::collections::hash_map::DefaultHasher::new();
        win_bridge.hash(&mut h);
        cols.hash(&mut h);
        query.hash(&mut h);
        state.app_proxy_only_selected.hash(&mut h);
        state.apps_loading.hash(&mut h);
        state.platform.hash(&mut h);
        theme.appearance.hash(&mut h);
        theme.palette.hash(&mut h);
        s.locale.hash(&mut h);
        entries.len().hash(&mut h);
        for e in entries {
            e.enabled.hash(&mut h);
            e.match_mode.hash(&mut h);
            e.pattern.hash(&mut h);
            e.exec_path.hash(&mut h);
            e.name.hash(&mut h);
        }
        state.installed_apps.len().hash(&mut h);
        for app in &state.installed_apps {
            app.id.hash(&mut h);
            app.name.hash(&mut h);
            app.exec_path.hash(&mut h);
            app.install_dir.hash(&mut h);
            app.bundle_id.hash(&mut h);
            app.icon_data.as_deref().map(str::len).hash(&mut h);
        }
        h.finish()
    };

    memo("app-proxy-installed-grid", installed_version, || {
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
                    || app.install_dir.to_lowercase().contains(query)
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

        // 1:1 Electron `PrismFluidGrid minItemWidth={240} maxCols={4} gap={12}`, row-virtualized
        // directly inside outer `app-proxy-page-scroll` (zero nested scroll box, zero bottom clip).
        let row_count = filtered.len().div_ceil(cols);
        let mut vh = std::collections::hash_map::DefaultHasher::new();
        cols.hash(&mut vh);
        filtered.len().hash(&mut vh);
        query.hash(&mut vh);
        state.app_proxy_only_selected.hash(&mut vh);
        if let Some(first) = filtered.first() {
            first.id.hash(&mut vh);
        }
        if let Some(last) = filtered.last() {
            last.id.hash(&mut vh);
        }
        let version = vh.finish();

        let apps_rc = Rc::new(filtered);
        let keys_rc = Rc::clone(&apps_rc);
        let build_rc = Rc::clone(&apps_rc);
        let theme_owned = theme.clone();

        col()
            .key("apps-installed-fluid-grid")
            .w_full()
            .growth(GrowthSpec::default())
            .virtual_rows(
                row_count,
                78.0,
                move |_st: &HacAppState, row_idx: usize| {
                    let start = row_idx * cols;
                    let first_id = keys_rc.get(start).map(|a| a.id.as_str()).unwrap_or("");
                    Cow::Owned(format!("iapp-r-{cols}-{row_idx}-{first_id}"))
                },
                move |st: &HacAppState, row_idx: usize| {
                    let start = row_idx * cols;
                    let mut r = row().w_full().pb(12.0).gap(12.0).items_start();
                    for col_i in 0..cols {
                        let idx = start + col_i;
                        let Some(app) = build_rc.get(idx) else {
                            r = r.child(el().grow(1.0).shrink().min_w(0.0));
                            continue;
                        };
                        let t = &theme_owned.tokens;
                        let checked = active_entries(st).iter().any(|e| entry_matches_app(e, app));
                        let app_clone = app.clone();
                        let app_row_clone = app.clone();
                        let subtitle = if !app.install_dir.trim().is_empty() {
                            app.install_dir.as_str()
                        } else if !app.exec_path.trim().is_empty() {
                            app.exec_path.as_str()
                        } else {
                            app.bundle_id.as_deref().unwrap_or("")
                        };
                        let card_fill = if checked {
                            rune_kit::over(t.primary.alpha(0.08), t.card)
                        } else {
                            t.card
                        };

                        let mut card = row()
                            .key(format!("iapp-card-{idx}"))
                            .w_full()
                            .min_h(66.0)
                            .padding(14.0)
                            .gap(12.0)
                            .center_y()
                            .justify_between()
                            .radius(20.0)
                            .continuous_corners()
                            .fill(card_fill)
                            .hover_fill(if checked { card_fill } else { t.hover })
                            .child(
                                row()
                                    .role("button")
                                    .label(app.name.clone())
                                    .a11y_selected(checked)
                                    .focusable(true)
                                    .cursor(Cursor::Pointer)
                                    .grow(1.0)
                                    .shrink()
                                    .min_w(0.0)
                                    .center_y()
                                    .gap(12.0)
                                    .on_press(move |st: &mut HacAppState| {
                                        toggle_installed_app(st, win_bridge, &app_row_clone);
                                    })
                                    .child(app_icon_tile(
                                        &theme_owned,
                                        app.icon_data.as_deref(),
                                        HacGlyph::Apps,
                                        36.0,
                                        11.0,
                                        18.0,
                                    ))
                                    .child(
                                        col()
                                            .grow(1.0)
                                            .shrink()
                                            .min_w(0.0)
                                            .gap(2.0)
                                            .child(
                                                text(app.name.clone())
                                                    .font(theme_owned.ty.body_medium)
                                                    .color(if checked { t.primary } else { t.text })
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
                                format!("iapp-chk-{idx}"),
                                app.name.clone(),
                                checked,
                                false,
                                move |st: &mut HacAppState| {
                                    toggle_installed_app(st, win_bridge, &app_clone);
                                },
                            ));

                        if !checked {
                            card = card.border(1.0, t.card_border);
                        }
                        r = r.child(el().grow(1.0).shrink().min_w(0.0).child(card));
                    }
                    r
                },
            )
            .virtual_rows_version(version)
    })
}

fn build_running_processes_tab(
    state: &HacAppState,
    theme: &HacTheme,
    s: &'static UiStrings,
    detail_w: f32,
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

    // 1:1 Electron `PrismFluidGrid minItemWidth={290} maxCols={3} gap={12}`, row-virtualized
    // directly inside outer `app-proxy-page-scroll` (zero nested scroll box).
    let cols = (((detail_w + 12.0) / (290.0 + 12.0)).floor() as usize).clamp(1, 3);
    let row_count = filtered.len().div_ceil(cols);
    let mut vh = std::collections::hash_map::DefaultHasher::new();
    cols.hash(&mut vh);
    filtered.len().hash(&mut vh);
    query.hash(&mut vh);
    state.app_proxy_only_selected.hash(&mut vh);
    if let Some(first) = filtered.first() {
        first.pid.hash(&mut vh);
    }
    if let Some(last) = filtered.last() {
        last.pid.hash(&mut vh);
    }
    let version = vh.finish();

    let procs_rc = Rc::new(filtered);
    let keys_rc = Rc::clone(&procs_rc);
    let build_rc = Rc::clone(&procs_rc);
    let theme_owned = theme.clone();

    col()
        .key("apps-procs-fluid-grid")
        .w_full()
        .growth(GrowthSpec::default())
        .virtual_rows(
            row_count,
            78.0,
            move |_st: &HacAppState, row_idx: usize| {
                let start = row_idx * cols;
                let first_pid = keys_rc.get(start).map(|p| p.pid).unwrap_or(0);
                Cow::Owned(format!("proc-r-{cols}-{row_idx}-{first_pid}"))
            },
            move |st: &HacAppState, row_idx: usize| {
                let start = row_idx * cols;
                let mut r = row().w_full().pb(12.0).gap(12.0).items_start();
                for col_i in 0..cols {
                    let idx = start + col_i;
                    let Some(proc_info) = build_rc.get(idx) else {
                        r = r.child(el().grow(1.0).shrink().min_w(0.0));
                        continue;
                    };
                    let t = &theme_owned.tokens;
                    let checked = active_entries(st)
                        .iter()
                        .any(|e| entry_matches_proc(e, proc_info));
                    let proc_clone = proc_info.clone();
                    let proc_row_clone = proc_info.clone();
                    let card_fill = if checked {
                        rune_kit::over(t.primary.alpha(0.08), t.card)
                    } else {
                        t.card
                    };

                    let mut card = row()
                        .key(format!("proc-card-{}-{idx}", proc_info.pid))
                        .w_full()
                        .min_h(66.0)
                        .padding(14.0)
                        .gap(12.0)
                        .center_y()
                        .justify_between()
                        .radius(20.0)
                        .continuous_corners()
                        .fill(card_fill)
                        .hover_fill(if checked { card_fill } else { t.hover })
                        .child(
                            row()
                                .role("button")
                                .label(proc_info.name.clone())
                                .a11y_selected(checked)
                                .focusable(true)
                                .cursor(Cursor::Pointer)
                                .grow(1.0)
                                .shrink()
                                .min_w(0.0)
                                .center_y()
                                .gap(12.0)
                                .on_press(move |st: &mut HacAppState| {
                                    toggle_running_process(st, win_bridge, &proc_row_clone);
                                })
                                .child(app_icon_tile(
                                    &theme_owned,
                                    proc_info.icon_data.as_deref(),
                                    HacGlyph::Memory,
                                    32.0,
                                    10.0,
                                    16.0,
                                ))
                                .child(
                                    col()
                                        .grow(1.0)
                                        .shrink()
                                        .min_w(0.0)
                                        .gap(2.0)
                                        .child(
                                            row()
                                                .w_full()
                                                .min_w(0.0)
                                                .center_y()
                                                .gap(7.0)
                                                .child(
                                                    text(proc_info.name.clone())
                                                        .font(theme_owned.ty.body_medium)
                                                        .color(if checked {
                                                            t.primary
                                                        } else {
                                                            t.text
                                                        })
                                                        .truncate()
                                                        .shrink(),
                                                )
                                                .child(tiny_tag_pill(
                                                    &theme_owned,
                                                    format!("PID {}", proc_info.pid),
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
                            format!("proc-chk-{}-{idx}", proc_info.pid),
                            proc_info.name.clone(),
                            checked,
                            false,
                            move |st: &mut HacAppState| {
                                toggle_running_process(st, win_bridge, &proc_clone);
                            },
                        ));

                    if !checked {
                        card = card.border(1.0, t.card_border);
                    }
                    r = r.child(el().grow(1.0).shrink().min_w(0.0).child(card));
                }
                r
            },
        )
        .virtual_rows_version(version)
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
            let b_icon_data = state
                .app_bundles
                .iter()
                .find(|b| b.id == bid)
                .and_then(|b| b.icon_data.as_deref());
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
                    .child(app_bundle_icon(&bid, b_icon_data, 18.0))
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

            let mode_select = prism_select(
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
            );

            let toggle_id = entry_id.clone();
            let toggle_pat = entry_pattern.clone();
            let del_id = entry_id.clone();
            let del_pat = entry_pattern.clone();

            let entry_icon_data = state
                .installed_apps
                .iter()
                .find(|a| entry_matches_app(entry, a))
                .and_then(|a| a.icon_data.as_deref())
                .or_else(|| {
                    state
                        .running_processes
                        .iter()
                        .find(|p| entry_matches_proc(entry, p))
                        .and_then(|p| p.icon_data.as_deref())
                });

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
                    row()
                        .grow(1.0)
                        .shrink()
                        .min_w(160.0)
                        .center_y()
                        .gap(10.0)
                        .child(app_icon_tile(
                            theme,
                            entry_icon_data,
                            HacGlyph::Apps,
                            32.0,
                            10.0,
                            16.0,
                        ))
                        .child(
                            col()
                                .grow(1.0)
                                .shrink()
                                .min_w(0.0)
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
                        ),
                )
                .child(
                    row()
                        .center_y()
                        .gap(10.0)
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
    // Ignore stale deep links and capabilities from a previously installed core.
    if !state.tun_supported() && !is_win_bridge_scope(state) {
        return inline_alert_banner(theme, AlertTone::Info, None, s.macos_unavailable, None);
    }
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
    let is_narrow_pushed = state.is_standalone_subpage()
        || (state.stage_width(vp_w) < PRISM_TOOLS_SPLIT_BREAKPOINT && state.tools_narrow_pushed);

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
            st.hovered_bundle_id = None;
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

    let is_gpu = cx.renderer_kind().is_gpu();
    let query = effective_search(state).to_lowercase();
    let content = match tab {
        0 => build_bundles_tab(state, theme, s, detail_w, &query, win_bridge, is_gpu, layer),
        1 => build_installed_apps_tab(state, theme, s, detail_w, &query, win_bridge),
        2 => build_running_processes_tab(state, theme, s, detail_w, &query, win_bridge),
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

    let (page_key, scroll_key) = if win_bridge {
        ("page-win-bridge", "win-bridge-page-scroll")
    } else {
        ("page-app-proxy", "app-proxy-page-scroll")
    };

    col()
        .key(page_key)
        .w_full()
        .h_full()
        .min_h(0.0)
        .child(prism_sticky_page_for(
            Some(header),
            None,
            scroll_key,
            scroll_body,
            cx.renderer_kind().is_gpu(),
        ))
}

#[cfg(test)]
mod tests {
    use std::sync::mpsc;

    use super::*;
    use crate::app_state::LaunchOptions;
    use crate::commands::CommandBus;
    use hacbox_ui::{PaletteId, ResolvedAppearance};
    use rune::{Env, Runtime};

    fn test_png_data_uri() -> String {
        // Minimal valid 1x1 blue PNG encoded as standard base64
        "data:image/png;base64,iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mNk+M9QDwADhgGAWjR9awAAAABJRU5ErkJggg==".to_string()
    }

    #[test]
    fn app_proxy_hover_card_and_fluid_installed_running_grids_pure_cpu() {
        let (tx, _rx) = mpsc::channel();
        let mut st = HacAppState::new(
            CommandBus::new(tx),
            LaunchOptions::default(),
            "0.3.0".to_string(),
            "/tmp/hacbox".to_string(),
        );
        st.platform = PlatformKind::Windows;
        st.page = NavPage::WinBridge;
        st.app_proxy_scope = "win_bridge".to_string();
        let icon_uri = test_png_data_uri();
        st.app_bundles = vec![AppBundleInfo {
            id: "git".to_string(),
            name: "Git".to_string(),
            category: "dev_tools".to_string(),
            process_hints: vec![
                "git.exe".to_string(),
                "git-remote-https.exe".to_string(),
                "ssh.exe".to_string(),
            ],
            installed: true,
            enabled: false,
            detected_paths: vec![
                r"C:\Program Files\Git".to_string(),
                r"C:\Users\developer\AppData\Local\Programs\Antigravity\resources\extra-long-unspaced-segment".to_string(),
            ],
            icon_data: Some(icon_uri.clone()),
            supports_sync: true,
            sync_active: true,
            sync_target: Some("http://127.0.0.1:7890".to_string()),
        }];
        st.installed_apps = (0..12)
            .map(|i| InstalledAppInfo {
                id: format!("app-{i}"),
                name: format!("Demo App {i}"),
                exec_path: format!(r"C:\Program Files\DemoApp{i}\demo{i}.exe"),
                install_dir: format!(r"C:\Program Files\DemoApp{i}"),
                platform: "windows".to_string(),
                bundle_id: None,
                icon_data: Some(icon_uri.clone()),
            })
            .collect();
        st.running_processes = vec![RunningProcessInfo {
            pid: 4321,
            name: "demo0.exe".to_string(),
            exec_path: r"C:\Program Files\DemoApp0\demo0.exe".to_string(),
            dir: r"C:\Program Files\DemoApp0".to_string(),
            icon_data: Some(icon_uri),
        }];

        fn proxy_view(s: &HacAppState, cx: &mut Cx<HacAppState>) -> El {
            let theme = HacTheme::from_resolved(ResolvedAppearance::Light, PaletteId::Blue);
            let mut layer = Vec::new();
            let ui = view_app_proxy(s, &theme, s.strings(), cx, &mut layer);
            rune_kit::root(
                col()
                    .key("app-proxy-test-root")
                    .w_full()
                    .h_full()
                    .padding(16.0)
                    .fill(theme.tokens.page)
                    .child(ui),
                layer,
            )
        }

        let mut rt = Runtime::new(st, proxy_view, (1200.0, 780.0), Env::new(false, 1.0));
        rt.frame(0.0);

        // Point 6: Hover `bundle-card-git` -> closed before 260ms, opens rich floating card >= 260ms!
        let card_rect = rt
            .elements()
            .into_iter()
            .find(|e| e.key.as_deref() == Some("bundle-card-git"))
            .expect("bundle-card-git")
            .rect;
        rt.pointer_move(card_rect[0] + 20.0, card_rect[1] + 20.0);
        rt.frame(0.10);
        assert!(
            rt.state.hovered_bundle_id.is_none(),
            "hover card must respect 260ms delay"
        );
        rt.frame(0.32);
        rt.frame(0.35);
        assert_eq!(rt.state.hovered_bundle_id.as_deref(), Some("git"));
        let hover_elems = rt.elements();
        let tip_rect = hover_elems
            .iter()
            .find(|e| e.key.as_deref() == Some("bundle-hover-card-git"))
            .expect("rich bundle hover card must mount in overlay layer")
            .rect;
        let long_path_rect = hover_elems
            .iter()
            .find(|e| e.key.as_deref() == Some("bundle-hover-path-git-1"))
            .expect("bundle-hover-path-git-1")
            .rect;
        assert!(
            long_path_rect[0] + long_path_rect[2] <= tip_rect[0] + tip_rect[2] + 0.5,
            "long unspaced path must wrap within popover bounds: path={long_path_rect:?} tip={tip_rect:?}"
        );
        assert!(
            long_path_rect[3] > 20.0,
            "long unspaced path must wrap onto multiple lines: path={long_path_rect:?}"
        );
        let hover_png = rt
            .capture_subtree_pixels("app-proxy-test-root")
            .expect("hover card must pass CpuFirst::Only with 0 NeedsGpu")
            .to_png()
            .expect("PNG encode");
        assert!(hover_png.starts_with(b"\x89PNG\r\n\x1a\n"));

        // Point 5: Click `已安装` tab -> clears hover card + multi-col fluid cards, zero nested scroll, 0 NeedsGpu
        let tab1_rect = rt
            .elements()
            .into_iter()
            .find(|e| e.key.as_deref() == Some("app-proxy-tabs-1"))
            .expect("app-proxy-tabs-1")
            .rect;
        rt.pointer_move(
            tab1_rect[0] + tab1_rect[2] * 0.5,
            tab1_rect[1] + tab1_rect[3] * 0.5,
        );
        rt.pointer_down(
            tab1_rect[0] + tab1_rect[2] * 0.5,
            tab1_rect[1] + tab1_rect[3] * 0.5,
        );
        rt.pointer_up(
            tab1_rect[0] + tab1_rect[2] * 0.5,
            tab1_rect[1] + tab1_rect[3] * 0.5,
        );
        rt.frame(0.40);
        rt.frame(0.42);
        assert!(
            rt.state.hovered_bundle_id.is_none(),
            "tab switch must dismiss open bundle hover card"
        );
        let elems = rt.elements();
        assert!(
            !elems
                .iter()
                .any(|e| e.key.as_deref() == Some("apps-installed-virtual-viewport")),
            "nested scroll viewport must be removed"
        );
        let c0 = elems
            .iter()
            .find(|e| e.key.as_deref() == Some("iapp-card-0"))
            .expect("iapp-card-0")
            .rect;
        let c1 = elems
            .iter()
            .find(|e| e.key.as_deref() == Some("iapp-card-1"))
            .expect("iapp-card-1")
            .rect;
        assert!(
            (c0[1] - c1[1]).abs() < 2.0 && c1[0] > c0[0] + 150.0,
            "installed tab must lay out as multi-column fluid cards: c0={c0:?} c1={c1:?}"
        );
        let installed_png = rt
            .capture_subtree_pixels("app-proxy-test-root")
            .expect("installed fluid grid must pass CpuFirst::Only with 0 NeedsGpu")
            .to_png()
            .expect("PNG encode");
        assert!(installed_png.starts_with(b"\x89PNG\r\n\x1a\n"));

        // Click `运行中` tab -> multi-col fluid cards with PID pill + real icon, 0 NeedsGpu
        let tab2_rect = rt
            .elements()
            .into_iter()
            .find(|e| e.key.as_deref() == Some("app-proxy-tabs-2"))
            .expect("app-proxy-tabs-2")
            .rect;
        rt.pointer_move(
            tab2_rect[0] + tab2_rect[2] * 0.5,
            tab2_rect[1] + tab2_rect[3] * 0.5,
        );
        rt.pointer_down(
            tab2_rect[0] + tab2_rect[2] * 0.5,
            tab2_rect[1] + tab2_rect[3] * 0.5,
        );
        rt.pointer_up(
            tab2_rect[0] + tab2_rect[2] * 0.5,
            tab2_rect[1] + tab2_rect[3] * 0.5,
        );
        rt.frame(0.45);
        rt.frame(0.48);
        assert!(
            rt.elements()
                .iter()
                .any(|e| e.key.as_deref() == Some("proc-card-4321-0"))
        );
        let running_png = rt
            .capture_subtree_pixels("app-proxy-test-root")
            .expect("running fluid grid must pass CpuFirst::Only with 0 NeedsGpu")
            .to_png()
            .expect("PNG encode");
        assert!(running_png.starts_with(b"\x89PNG\r\n\x1a\n"));
        assert!(rt.find("page-win-bridge").is_some());
        assert!(rt.find("win-bridge-page-scroll").is_some());
        assert!(rt.find("page-app-proxy").is_none());

        // Switching scope to TUN Per-App Proxy must expose distinct page & scroll keys.
        rt.update(|st, _| {
            st.page = NavPage::AppProxy;
            st.app_proxy_scope = "tun".to_string();
        });
        rt.frame(0.50);
        assert!(rt.find("page-app-proxy").is_some());
        assert!(rt.find("app-proxy-page-scroll").is_some());
    }
}
