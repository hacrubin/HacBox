//! HacBox Desktop — native Rune application shell for Windows, Linux, and macOS.

#![cfg_attr(not(debug_assertions), windows_subsystem = "windows")]
#![forbid(unsafe_code)]

#[cfg(all(target_os = "linux", feature = "linux-mimalloc"))]
#[global_allocator]
static ALLOC: mimalloc::MiMalloc = mimalloc::MiMalloc;

pub mod app_state;
pub mod commands;
mod group_files;
pub mod memory_reclaim;
pub mod pages;
pub mod renderer;
pub mod runtime;
pub mod tray;

use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, OnceLock, mpsc};
use std::time::Duration;

use hacbox_core_client::{CoreState, SystemProxyCheck};
use hacbox_ui::{
    HacGlyph, HacTheme, PRISM_TITLEBAR_HEIGHT, PRISM_TOOLS_SPLIT_BREAKPOINT, Placement,
    PrimaryNavItem, PrismButtonSize, PrismButtonVariant, PrismMenuItem, PrismSidebarSpec,
    PrismTitleBarSpec, ProxyHealthBadge, ResolvedLocale, SidebarMode, SidebarStatusSnapshot,
    StatusTone, ToastTone, UiStrings, prism_help_look, prism_pill_button, prism_popover_menu,
    prism_sidebar, prism_title_bar, prism_top_icon_button, prism_top_scroll_fade_for,
    prism_window_shell, status_badge, toast_banner,
};
use rune::{
    App, AppSpec, CloseResponse, ColorScheme, Cx, El, GpuBackend, Key, KeyEvent, PowerEvent,
    RenderTier, RendererKind, ResizeSync, ScrollSpec, Titlebar, Tx, col, row,
};
use rune_kit::{ToastRegion, root};

use crate::app_state::{
    ActiveModal, ChainEditorDraft, ConfirmDialogState, HacAppState, ImportDraft, LaunchOptions,
    NavPage, NodeEditorDraft, OverridesDraft, PolicyGroupDraft,
};
use crate::commands::{AppCommand, CommandBus};
use crate::runtime::{RuntimeController, resolve_runtime_services};

const SINGLE_INSTANCE_ID: &str = "com.hacrubin.hacbox";

/// Resolves the full desktop release version, preserving 4-part hotfix versions
/// (e.g. `0.3.0.1`) injected via `HACBOX_APP_VERSION` at build time.
pub fn resolved_app_version() -> &'static str {
    match option_env!("HACBOX_APP_VERSION") {
        Some(v) if !v.is_empty() => v,
        _ => env!("CARGO_PKG_VERSION"),
    }
}

static RUNTIME_CTRL: OnceLock<Arc<RuntimeController>> = OnceLock::new();
static LAST_VIEW_IS_GPU: AtomicBool = AtomicBool::new(false);

fn proxy_health_badge(state: &HacAppState) -> ProxyHealthBadge {
    if !state.is_running() || !state.settings.system_proxy_enabled {
        return ProxyHealthBadge::Ok;
    }
    if state.status.system_proxy_waiting.unwrap_or(false) {
        return ProxyHealthBadge::WaitingNetwork;
    }
    match state.sys_proxy_status {
        SystemProxyCheck::External => ProxyHealthBadge::ExternalTakeover,
        SystemProxyCheck::Failed => ProxyHealthBadge::Failed,
        // Suppress transient Checking probes from shifting TitleBar icons on every connect.
        SystemProxyCheck::Checking | SystemProxyCheck::Active | SystemProxyCheck::Off => {
            ProxyHealthBadge::Ok
        }
    }
}

fn responsive_gutter(stage_w: f32) -> f32 {
    if stage_w < 580.0 {
        16.0
    } else if stage_w >= 1160.0 {
        28.0
    } else {
        24.0
    }
}

fn view_sidebar(
    state: &HacAppState,
    theme: &HacTheme,
    s: &'static UiStrings,
    mode: SidebarMode,
) -> El {
    let is_running = state.is_running();
    let is_busy = state.connection_busy();
    let headline: String = if is_running {
        if state
            .settings
            .outbound_mode
            .trim()
            .eq_ignore_ascii_case("DIRECT")
        {
            s.status_connected.to_string()
        } else if state.smart_active() {
            state.smart_title()
        } else if state.settings.policy_groups_enabled.unwrap_or(false)
            && let Some(rg) = state
                .runtime_groups
                .iter()
                .find(|g| {
                    !state.egress_target_group_tag.trim().is_empty()
                        && g.tag == state.egress_target_group_tag
                })
                .or_else(|| state.runtime_groups.first())
        {
            let raw = if !rg.resolved.trim().is_empty() {
                rg.resolved.as_str()
            } else {
                rg.selected.as_str()
            };
            if raw.trim().eq_ignore_ascii_case("DIRECT") {
                s.mode_direct.to_string()
            } else if raw.trim().eq_ignore_ascii_case("BLOCK")
                || raw.trim().eq_ignore_ascii_case("REJECT")
            {
                s.outbound_block.to_string()
            } else if let Some(pid) = raw
                .trim()
                .strip_prefix("node_")
                .or_else(|| raw.trim().strip_prefix("node:"))
                .and_then(|v| v.parse::<i64>().ok())
                && let Some(p) = state.profiles.iter().find(|p| p.id == pid)
                && !p.name.trim().is_empty()
            {
                p.name.clone()
            } else if !rg.tag.trim().is_empty() {
                rg.tag.clone()
            } else {
                s.status_connected.to_string()
            }
        } else {
            state
                .active_profile()
                .map(|p| p.name.as_str())
                .filter(|n| !n.trim().is_empty())
                .unwrap_or(s.status_connected)
                .to_string()
        }
    } else if state.status.state == CoreState::Starting {
        s.status_connecting.to_string()
    } else if state.status.state == CoreState::Stopping {
        s.status_disconnecting.to_string()
    } else {
        s.status_disconnected.to_string()
    };

    let intake_label = crate::pages::core_pages::intake_summary_label(state, s);
    let intake_tone = match proxy_health_badge(state) {
        ProxyHealthBadge::Failed => StatusTone::Danger,
        ProxyHealthBadge::ExternalTakeover
        | ProxyHealthBadge::Checking
        | ProxyHealthBadge::WaitingNetwork => StatusTone::Warning,
        ProxyHealthBadge::Ok => {
            if is_running {
                StatusTone::Accent
            } else {
                StatusTone::Neutral
            }
        }
    };

    let mode_label = match state
        .settings
        .outbound_mode
        .trim()
        .to_ascii_uppercase()
        .as_str()
    {
        "GLOBAL" => s.mode_global,
        "DIRECT" => s.mode_direct,
        _ => s.mode_rule,
    };

    let down_speed = state.live_stats.down_speed.get();
    let up_speed = state.live_stats.up_speed.get();

    let active_nav = if state.is_standalone_subpage() {
        state.return_page.primary_nav()
    } else {
        state.page.primary_nav()
    };

    let spec = PrismSidebarSpec {
        active: active_nav,
        mode,
        top_inset: if cfg!(target_os = "macos") {
            44.0
        } else {
            15.0
        },
        show_settings_shortcut: false,
        strings: s,
        status: SidebarStatusSnapshot {
            is_running,
            is_busy,
            headline: &headline,
            intake_label: &intake_label,
            mode_label,
            intake_tone,
            down_speed: down_speed.as_ref(),
            up_speed: up_speed.as_ref(),
            down_speed_live: Some(&state.live_stats.down_speed),
            up_speed_live: Some(&state.live_stats.up_speed),
            version_label: None,
        },
    };

    let eff_folded = mode.is_collapsed();
    prism_sidebar(
        theme,
        &spec,
        |st: &mut HacAppState, item: PrimaryNavItem| st.navigate_primary(item),
        move |st: &mut HacAppState| st.cycle_sidebar_mode_effective(eff_folded),
        HacAppState::toggle_connection,
    )
}

fn view_titlebar(
    state: &HacAppState,
    theme: &HacTheme,
    s: &'static UiStrings,
    cx: &Cx<HacAppState>,
    eff_mode: SidebarMode,
    stage_w: f32,
    layer: &mut Vec<El>,
) -> El {
    let is_standalone = state.is_standalone_subpage();
    let is_tool = state.page.is_tool_hub_member() && !is_standalone;
    let is_split_tools = stage_w >= PRISM_TOOLS_SPLIT_BREAKPOINT;
    let show_back = is_standalone || (is_tool && !is_split_tools && state.tools_narrow_pushed);

    let title_str = if is_tool && !show_back {
        s.nav_tools
    } else if state.page == NavPage::PolicyGroups {
        s.nav_proxies
    } else {
        state.page.label(s)
    };

    let subtitle_owned: Option<String> = None;

    let mut actions: Vec<El> = Vec::new();
    if let Some(proxy_msg) = s.system_proxy_badge(proxy_health_badge(state)) {
        actions
            .push(status_badge(theme, proxy_msg, StatusTone::Warning).key("titlebar-proxy-badge"));
    }
    if state.linux_tray_host_missing {
        actions.push(
            status_badge(theme, s.linux_tray_unavailable_hint, StatusTone::Info)
                .key("titlebar-linux-tray-badge"),
        );
    }
    if state.page == NavPage::Dashboard {
        actions.push(prism_top_icon_button(
            theme,
            "titlebar-dashboard-style-btn",
            HacGlyph::Layout,
            s.dashboard_style_title,
            matches!(state.modal, ActiveModal::StylePicker),
            false,
            |st: &mut HacAppState| {
                st.open_style_picker();
            },
        ));
        actions.push(prism_top_icon_button(
            theme,
            "titlebar-mode-guide-btn",
            HacGlyph::Help,
            s.usage_guide_title,
            matches!(state.modal, ActiveModal::ModeGuide),
            false,
            |st: &mut HacAppState| {
                st.open_mode_guide();
            },
        ));
        actions.push(prism_top_icon_button(
            theme,
            "titlebar-settings-btn",
            HacGlyph::Settings,
            s.nav_settings,
            false,
            false,
            |st: &mut HacAppState| st.open_standalone_settings(),
        ));
    } else if matches!(state.page, NavPage::Proxies | NavPage::PolicyGroups) {
        let is_policy_mode = state.page == NavPage::PolicyGroups
            || state.settings.policy_groups_enabled.unwrap_or(false);
        let active_group_id = if is_policy_mode {
            state.active_outbound_group_id()
        } else {
            state.effective_proxy_group_id()
        };
        let visible_count = if active_group_id > 0 {
            state
                .profiles
                .iter()
                .filter(|p| p.group_id == active_group_id)
                .count()
        } else {
            state.profiles.len()
        };
        let is_en = s.locale == ResolvedLocale::En;
        let is_tw = s.locale == ResolvedLocale::ZhTw;

        if !state
            .settings
            .outbound_mode
            .trim()
            .eq_ignore_ascii_case("DIRECT")
            && if is_policy_mode {
                crate::pages::core_pages::primary_test_group(state).is_some()
            } else {
                state.smart_active() || state.active_profile().is_some()
            }
        {
            actions.push(prism_top_icon_button(
                theme,
                "titlebar-locate-current",
                HacGlyph::Locate,
                s.locate_current_node,
                false,
                false,
                move |st: &mut HacAppState| {
                    crate::pages::core_pages::locate_current_node(st, is_policy_mode)
                },
            ));
        }
        let add_key = "titlebar-proxies-add-menu";
        let add_open = state.is_popover_open(add_key);
        actions.push(prism_top_icon_button(
            theme,
            add_key,
            HacGlyph::Add,
            s.add_import,
            add_open,
            false,
            move |st: &mut HacAppState| st.toggle_popover(add_key),
        ));
        if add_open {
            let mut items = Vec::new();
            if is_policy_mode {
                items.push(
                    PrismMenuItem::new(
                        "proxies-add-policy",
                        s.policy_group_add,
                        move |st: &mut HacAppState| {
                            st.open_policy_group_editor(PolicyGroupDraft {
                                group_type: "selector".into(),
                                include_all_nodes: false,
                                node_source: "manual".into(),
                                source_touched: false,
                                source_group_ids: Vec::new(),
                                origin_group_id: st.policy_origin_for_group(active_group_id),
                                ..Default::default()
                            });
                        },
                    )
                    .glyph(HacGlyph::Add),
                );
            }
            items.extend([
                PrismMenuItem::new(
                    "proxies-add-node",
                    s.add_node,
                    move |st: &mut HacAppState| {
                        st.open_node_editor(NodeEditorDraft {
                            group_id: active_group_id,
                            protocol: "VLESS".into(),
                            server_port: "443".into(),
                            ..Default::default()
                        });
                    },
                )
                .glyph(HacGlyph::Edit),
                PrismMenuItem::new(
                    "proxies-add-chain",
                    s.add_chain,
                    move |st: &mut HacAppState| {
                        st.open_chain_editor(ChainEditorDraft {
                            group_id: active_group_id,
                            ..Default::default()
                        });
                    },
                )
                .glyph(HacGlyph::Link),
                group_files::import_item(
                    "proxies-add-file",
                    s.local_file,
                    if is_policy_mode { 0 } else { active_group_id },
                )
                .divider_before(true),
                PrismMenuItem::new_tx(
                    "proxies-add-clipboard",
                    s.import_clipboard,
                    move |st: &mut HacAppState, tx| {
                        st.import_clipboard_text_direct(tx, active_group_id)
                    },
                )
                .glyph(HacGlyph::Clipboard),
                PrismMenuItem::new(
                    "proxies-add-qr",
                    s.import_qr_code,
                    move |st: &mut HacAppState| st.open_qr_import(active_group_id),
                )
                .glyph(HacGlyph::QrCode),
            ]);
            prism_popover_menu(
                theme,
                add_key,
                true,
                Placement::BottomEnd,
                items,
                |st: &mut HacAppState| st.close_popover(),
                layer,
            );
        }

        if !is_policy_mode {
            let max_fit = HacAppState::max_fitting_proxy_grid_columns(stage_w);
            let actual_cols = state.actual_proxy_grid_columns(stage_w);
            let next_cols = if actual_cols >= max_fit {
                1
            } else {
                actual_cols + 1
            };
            let col_glyph = match actual_cols {
                1 => HacGlyph::List,
                2 => HacGlyph::Cols2,
                3 => HacGlyph::Cols3,
                _ => HacGlyph::Grid,
            };
            let col_tip = if is_en {
                format!("Switch Columns ({actual_cols} → {next_cols})")
            } else if is_tw {
                format!("切換列數（{actual_cols} → {next_cols} 列）")
            } else {
                format!("切换列数（{actual_cols} → {next_cols} 列）")
            };
            actions.push(prism_top_icon_button(
                theme,
                "titlebar-proxies-grid-cols",
                col_glyph,
                col_tip,
                false,
                false,
                move |st: &mut HacAppState| {
                    st.close_popover();
                    st.cycle_proxy_grid_columns_for_max(max_fit);
                },
            ));
        } else {
            let scoped_policy_count = state.visible_scoped_policy_group_count();
            if scoped_policy_count >= 2 {
                let reorder_active = state.policy_reorder_mode;
                let reorder_tip = if reorder_active {
                    s.done_reordering
                } else {
                    s.reorder_policy_groups
                };
                actions.push(prism_top_icon_button(
                    theme,
                    "titlebar-proxies-reorder",
                    HacGlyph::Sort,
                    reorder_tip,
                    reorder_active,
                    false,
                    move |st: &mut HacAppState| {
                        st.close_popover();
                        st.policy_reorder_mode = !reorder_active;
                    },
                ));
            }
        }
        let more_key = "titlebar-proxies-more";
        let more_open = state.is_popover_open(more_key);
        let more_tip = if is_en {
            "More Actions"
        } else {
            "更多操作"
        };
        actions.push(prism_top_icon_button(
            theme,
            more_key,
            HacGlyph::More,
            more_tip,
            more_open,
            false,
            move |st: &mut HacAppState| st.toggle_popover(more_key),
        ));
        if more_open {
            let hide_timeout = state.settings.hide_timeout_nodes.unwrap_or(false);
            let hide_timeout_item = PrismMenuItem::new(
                "proxies-more-hide-timeout",
                s.hide_timed_out_nodes,
                move |st: &mut HacAppState| {
                    st.settings.hide_timeout_nodes = Some(!hide_timeout);
                    st.settings.extra.remove("hideTimeoutNodes");
                    st.dispatch(AppCommand::SaveSettings {
                        settings: Box::new(st.settings.clone()),
                        fields: vec!["hideTimeoutNodes".into()],
                        reload_if_running: false,
                    });
                },
            )
            .glyph(HacGlyph::EyeOff)
            .selected(hide_timeout)
            .divider_before(true);

            let dedup_item = PrismMenuItem::new(
                "proxies-more-dedup",
                s.deduplicate_nodes,
                move |st: &mut HacAppState| {
                    st.open_confirm(ConfirmDialogState {
                        title: s.deduplicate_nodes.to_string(),
                        description: s.nodes_count(visible_count),
                        confirm_label: s.confirm.to_string(),
                        destructive: false,
                        on_confirm: AppCommand::DeduplicateNodes(active_group_id),
                    });
                },
            )
            .glyph(HacGlyph::Deduplicate)
            .divider_before(true)
            .disabled(visible_count < 2);

            let clear_item = PrismMenuItem::new(
                "proxies-more-clear",
                s.clear_test_results,
                move |st: &mut HacAppState| {
                    st.dispatch(AppCommand::ClearLatencies(active_group_id));
                },
            )
            .glyph(HacGlyph::Sync)
            .disabled(visible_count == 0);

            let delete_timeout_item = PrismMenuItem::new(
                "proxies-more-delete-timeout",
                s.delete_timed_out_nodes,
                move |st: &mut HacAppState| {
                    st.open_confirm(ConfirmDialogState {
                        title: s.delete_timed_out_nodes.to_string(),
                        description: s.delete_timed_out_nodes.to_string(),
                        confirm_label: s.delete.to_string(),
                        destructive: true,
                        on_confirm: AppCommand::DeleteTimedOut(active_group_id),
                    });
                },
            )
            .glyph(HacGlyph::Delete)
            .danger(true)
            .divider_before(true)
            .disabled(visible_count == 0);

            let menu_items = if is_policy_mode {
                let strip_emojis = state.settings.strip_group_emojis.unwrap_or(true);
                let strip_label = if is_en {
                    "Hide Leading Emoji"
                } else if is_tw {
                    "淨化組名 Emoji"
                } else {
                    "净化组名 Emoji"
                };
                let reset_label = if is_en {
                    "Reset Preset"
                } else if is_tw {
                    "恢復預設範本"
                } else {
                    "恢复默认模板"
                };
                vec![
                    group_files::export_item(
                        "proxies-more-yaml",
                        s.save_policy_yaml,
                        active_group_id,
                        "yaml",
                        true,
                    )
                    .disabled(visible_count == 0),
                    group_files::export_item(
                        "proxies-more-txt",
                        s.save_nodes_txt,
                        active_group_id,
                        "txt",
                        false,
                    )
                    .disabled(visible_count == 0),
                    hide_timeout_item,
                    PrismMenuItem::new(
                        "proxies-more-strip-emoji",
                        strip_label,
                        move |st: &mut HacAppState| {
                            st.settings.strip_group_emojis = Some(!strip_emojis);
                            st.dispatch(AppCommand::SaveSettings {
                                settings: Box::new(st.settings.clone()),
                                fields: vec!["stripGroupEmojis".into()],
                                reload_if_running: false,
                            });
                        },
                    )
                    .glyph(HacGlyph::Filter)
                    .selected(strip_emojis),
                    dedup_item,
                    clear_item,
                    delete_timeout_item,
                    PrismMenuItem::new(
                        "proxies-more-reset-preset",
                        reset_label,
                        |st: &mut HacAppState| {
                            st.dispatch(AppCommand::ApplyDefaultPolicyGroups {
                                language: st.settings.language.clone(),
                            });
                        },
                    )
                    .glyph(HacGlyph::Reset)
                    .divider_before(true),
                ]
            } else {
                vec![
                    group_files::export_item(
                        "proxies-more-txt",
                        s.save_txt,
                        active_group_id,
                        "txt",
                        false,
                    )
                    .disabled(visible_count == 0),
                    group_files::export_item(
                        "proxies-more-yaml",
                        s.save_yaml,
                        active_group_id,
                        "yaml",
                        false,
                    )
                    .disabled(visible_count == 0),
                    PrismMenuItem::new(
                        "proxies-more-export",
                        s.copy_nodes,
                        move |st: &mut HacAppState| {
                            st.dispatch(AppCommand::BatchExportNodes(active_group_id));
                        },
                    )
                    .glyph(HacGlyph::Export)
                    .disabled(visible_count == 0),
                    PrismMenuItem::new(
                        "proxies-more-smart",
                        s.smart_mode_title,
                        |st: &mut HacAppState| st.open_smart_settings(),
                    )
                    .glyph(HacGlyph::Bolt)
                    .divider_before(true),
                    hide_timeout_item,
                    dedup_item,
                    clear_item,
                    delete_timeout_item,
                ]
            };
            prism_popover_menu(
                theme,
                more_key,
                true,
                Placement::BottomEnd,
                menu_items,
                |st: &mut HacAppState| st.close_popover(),
                layer,
            );
        }

        let first_policy_tag = if is_policy_mode {
            pages::core_pages::primary_test_group(state)
        } else {
            None
        };
        let is_testing = !state.testing_profile_ids.is_empty()
            || (is_policy_mode && !state.testing_groups.is_empty());
        let test_disabled = is_testing
            || if is_policy_mode {
                first_policy_tag.is_none()
            } else {
                visible_count == 0
            };
        actions.push(prism_pill_button(
            theme,
            "titlebar-proxies-test-all",
            if is_testing { s.testing } else { s.test_all },
            Some(HacGlyph::Bolt),
            PrismButtonVariant::Primary,
            PrismButtonSize::Sm,
            test_disabled,
            move |st: &mut HacAppState| {
                st.close_popover();
                if let Some(ref tag) = first_policy_tag {
                    pages::core_pages::request_group_test(st, tag);
                } else if !is_policy_mode {
                    let ids: Vec<i64> = st
                        .profiles
                        .iter()
                        .filter(|p| active_group_id <= 0 || p.group_id == active_group_id)
                        .map(|p| p.id)
                        .collect();
                    st.testing_profile_ids.extend(ids);
                    st.dispatch(AppCommand::TestAllNodes(active_group_id));
                }
            },
        ));
    } else if state.page == NavPage::Profiles {
        let has_subs = state.groups.iter().any(|g| {
            g.group_type.eq_ignore_ascii_case("SUBSCRIPTION")
                || g.subscription_url
                    .as_deref()
                    .is_some_and(|u| !u.trim().is_empty())
        });
        let is_policy_mode = state.settings.policy_groups_enabled.unwrap_or(false);

        if has_subs {
            if state.refreshing_all_subscriptions {
                let is_gpu = cx.renderer_kind().is_gpu();
                actions.push(
                    rune::el()
                        .key("titlebar-profiles-refresh-all")
                        .size(34.0, 34.0)
                        .radius(17.0)
                        .fill(theme.tokens.primary_soft)
                        .center()
                        .child(hacbox_ui::prism_ring_spinner_paced(
                            theme,
                            "titlebar-profiles-refresh-spin",
                            16.0,
                            is_gpu,
                        )),
                );
            } else {
                actions.push(prism_top_icon_button(
                    theme,
                    "titlebar-profiles-refresh-all",
                    HacGlyph::Sync,
                    s.refresh_all_subs,
                    false,
                    false,
                    |st: &mut HacAppState| {
                        if !st.refreshing_all_subscriptions {
                            st.refreshing_all_subscriptions = true;
                            st.dispatch(AppCommand::UpdateAllSubscriptions);
                        }
                    },
                ));
            }
        }
        if is_policy_mode {
            actions.push(prism_top_icon_button(
                theme,
                "titlebar-profiles-overrides",
                HacGlyph::Tune,
                s.profile_overrides_btn,
                false,
                false,
                |st: &mut HacAppState| {
                    let raw = st.settings.override_json.clone().unwrap_or_default();
                    st.open_overrides_editor(OverridesDraft::from_raw_json(&raw));
                },
            ));
        }
        let key = "titlebar-profiles-add-menu";
        actions.push(prism_pill_button(
            theme,
            key,
            s.add_subscription,
            Some(HacGlyph::Add),
            PrismButtonVariant::Primary,
            PrismButtonSize::Sm,
            false,
            move |st: &mut HacAppState| st.toggle_popover(key),
        ));
        if state.is_popover_open(key) {
            let dialog = |tab| {
                move |st: &mut HacAppState| {
                    st.open_import_dialog(ImportDraft {
                        initial_tab: Some(tab),
                        auto_update: true,
                        auto_update_interval_hr: 24,
                        import_mode: if is_policy_mode { "full" } else { "nodes" }.into(),
                        ..Default::default()
                    });
                }
            };
            let items = vec![
                PrismMenuItem::new("profiles-add-link", s.add_config_link, dialog(0))
                    .glyph(HacGlyph::Link),
                group_files::import_item("profiles-add-file", s.local_file, 0),
                PrismMenuItem::new_tx(
                    "profiles-add-clipboard",
                    s.import_clipboard,
                    |st: &mut HacAppState, tx| st.import_clipboard_text_direct(tx, 0),
                )
                .glyph(HacGlyph::Clipboard),
                PrismMenuItem::new(
                    "profiles-add-qr",
                    s.import_qr_code,
                    |st: &mut HacAppState| st.open_qr_import(0),
                )
                .glyph(HacGlyph::QrCode),
                PrismMenuItem::new("profiles-add-paste", s.paste_config, dialog(1))
                    .glyph(HacGlyph::Edit),
                PrismMenuItem::new("profiles-add-local", s.new_local_group, dialog(2))
                    .glyph(HacGlyph::Add),
            ];
            prism_popover_menu(
                theme,
                key,
                true,
                Placement::BottomEnd,
                items,
                |st: &mut HacAppState| st.close_popover(),
                layer,
            );
        }
    }

    let mut spec = PrismTitleBarSpec::new(title_str)
        .sidebar_hidden(eff_mode.is_hidden())
        .show_back(show_back)
        .show_window_controls(!cfg!(target_os = "macos"))
        .leading_inset((cx.chrome_insets().leading - eff_mode.width()).max(0.0))
        .trailing_inset(cx.chrome_insets().trailing)
        .maximized(cx.is_maximized())
        .gutter_x(responsive_gutter(stage_w));
    if let Some(sub) = subtitle_owned.as_deref() {
        spec = spec.subtitle(sub);
    }

    prism_title_bar(
        theme,
        &spec,
        actions,
        Some(|st: &mut HacAppState| st.set_sidebar_mode(SidebarMode::Expanded)),
        Some(|st: &mut HacAppState| {
            if st.is_standalone_subpage() {
                st.go_back_from_standalone();
            } else {
                st.tools_narrow_pushed = false;
            }
        }),
        Some(|st: &mut HacAppState, tx: &mut Tx| {
            flush_ui_side_effects(st, tx);
            if st.settings.close_to_tray && !st.linux_tray_host_missing {
                st.window_visible = false;
                st.dispatch(AppCommand::WindowVisibilityChanged(false));
            } else {
                st.dispatch(AppCommand::QuitApp);
            }
            tx.close_window();
        }),
    )
}

fn view_toasts(state: &HacAppState, theme: &HacTheme, layer: &mut Vec<El>) {
    if state.toasts.items().is_empty() {
        return;
    }
    let mut region = ToastRegion::new();
    for toast in state.toasts.items() {
        let id = toast.id;
        region = region.toast(toast_banner(
            theme,
            format!("toast-{id}"),
            toast.message.clone(),
            toast.tone,
            move |st: &mut HacAppState| st.dismiss_toast(id),
        ));
    }
    layer.push(region.build(&theme.kit));
}

/// Root Rune view function rendering the Frameless 4+1 Prism Shell + Active Page + Modals + Toasts.
pub fn view_shell(state: &HacAppState, cx: &mut Cx<HacAppState>) -> El {
    LAST_VIEW_IS_GPU.store(cx.renderer_kind().is_gpu(), Ordering::Relaxed);
    let theme = state.theme(cx.system_dark());
    cx.help_look(prism_help_look(&theme));
    let s = state.strings();
    let vp_w = cx.window_width();
    let eff_mode = state.effective_sidebar_mode(vp_w);
    let stage_w = state.stage_width(vp_w);
    let gutter = responsive_gutter(stage_w);
    let mut layer = Vec::new();

    let titlebar = view_titlebar(state, &theme, s, cx, eff_mode, stage_w, &mut layer);
    let page_el = pages::view_active_page(state, &theme, s, cx, &mut layer, stage_w);
    pages::tool_pages::view_active_modal(state, &theme, s, cx, &mut layer);
    view_toasts(state, &theme, &mut layer);

    let sidebar = view_sidebar(state, &theme, s, eff_mode);

    let is_bounded_viewport_page = (state.page.is_tool_hub_member()
        && !(state.page == NavPage::Settings && state.is_standalone_subpage()))
        || matches!(state.page, NavPage::Proxies | NavPage::PolicyGroups);
    let page_content = if is_bounded_viewport_page {
        // Tools split workspace, Proxies (pinned toolbar + virtual viewport), and PolicyGroups
        // own their own pinned headers + fading scroll viewports.
        row()
            .w_full()
            .h_full()
            .min_h(0.0)
            .justify_center()
            .pl(gutter)
            .pr(gutter)
            .pt(6.0)
            .child(
                col()
                    .w_full()
                    .max_w(1600.0)
                    .h_full()
                    .min_h(0.0)
                    .child(page_el),
            )
    } else {
        col()
            .key("hacbox-page-scroll")
            .w_full()
            .h_full()
            .min_h(0.0)
            .scroll(ScrollSpec::default())
            .scroll_fade(prism_top_scroll_fade_for(cx.renderer_kind().is_gpu()))
            .child(
                row()
                    .w_full()
                    .justify_center()
                    .pl(gutter)
                    .pr(gutter)
                    .pt(6.0)
                    .pb(28.0)
                    .child(
                        col()
                            .key(format!("page-content-{}", state.page.key()))
                            .w_full()
                            .max_w(1600.0)
                            .child(page_el),
                    ),
            )
    };

    let shell = prism_window_shell(&theme, sidebar, titlebar, page_content);
    let eff_folded_for_key = eff_mode.is_collapsed();
    root(shell, layer).on_key_preview(move |st: &mut HacAppState, ev: &KeyEvent, tx: &mut Tx| {
        if ev.key == Key::Escape && !tx.key_repeat() && st.active_popover.is_some() {
            st.close_popover();
            return true;
        }
        if ev.is_command('b') && !tx.key_repeat() {
            st.cycle_sidebar_mode_effective(eff_folded_for_key);
            return true;
        }
        if ev.is_command('v')
            && !tx.key_repeat()
            && let ActiveModal::QrImport(ref d) = st.modal
        {
            let gid = d.group_id;
            st.read_qr_clipboard(tx, gid);
            return true;
        }
        false
    })
}

/// Flushes queued clipboard / external-URL / clipboard-QR `Tx` requests on the UI thread.
pub fn flush_ui_side_effects(state: &mut HacAppState, tx: &mut Tx) {
    if let Some(text) = state.pending_clipboard_copy.take() {
        tx.copy(text);
    }
    if let Some(url) = state.pending_open_url.take() {
        let _ = tx.open_url_then(&url, |st: &mut HacAppState, res, _| {
            if let Err(e) = res {
                st.push_toast(ToastTone::Error, format!("Failed to open URL: {e}"));
            }
        });
    }
    if let Some(group_id) = state.pending_qr_clipboard_group_id.take() {
        tx.read_clipboard(move |st: &mut HacAppState, content, _| {
            if let Some(img) = content.image() {
                st.dispatch(AppCommand::ImportQrImageBytes {
                    png_bytes: img.png().to_vec(),
                    group_id,
                });
            } else if !content.text().trim().is_empty() {
                st.dispatch(AppCommand::ImportLinks {
                    text: content.text().to_string(),
                    group_id,
                    group_name: String::new(),
                });
            } else {
                st.push_toast(ToastTone::Warning, st.strings().clipboard_empty);
            }
        });
    }
}

fn map_color_scheme(theme_mode: &str) -> ColorScheme {
    if theme_mode.eq_ignore_ascii_case("DARK") {
        ColorScheme::Dark
    } else if theme_mode.eq_ignore_ascii_case("LIGHT") {
        ColorScheme::Light
    } else {
        ColorScheme::System
    }
}

fn on_fast_exit_last() {
    renderer::disarm_gpu_probe_on_quit();
    if let Some(ctrl) = RUNTIME_CTRL.get() {
        ctrl.shutdown_sync();
    }
    rune::release_instance();
}

fn on_app_rest(_st: &mut HacAppState, _tx: &mut Tx) -> bool {
    memory_reclaim::on_rest()
}

fn on_app_active_trim(_st: &mut HacAppState, _tx: &mut Tx) -> bool {
    memory_reclaim::on_active_trim();
    false
}

// The signed macOS LaunchAgent has fixed arguments. Only its --login launch
// reads the preference, after resolving custom data directories and before App::new.
fn apply_login_preference(launch: &mut LaunchOptions, data_dir: &std::path::Path) {
    if !launch.login || launch.force_show || launch.start_minimized {
        return;
    }
    #[derive(serde::Deserialize)]
    struct LoginSettings {
        #[serde(rename = "startMinimized")]
        minimized: bool,
    }
    #[derive(serde::Deserialize)]
    struct Bootstrap {
        settings: LoginSettings,
    }
    if let Ok(raw) = std::fs::read(data_dir.join("hacbox-state.json"))
        && let Ok(state) = serde_json::from_slice::<Bootstrap>(&raw)
    {
        launch.start_minimized = state.settings.minimized;
    }
}

fn main() {
    #[cfg(target_os = "macos")]
    if let Some(status) = hacbox_platform::macos::dispatch_network_host() {
        std::process::exit(status);
    }
    // OpenCode Windows handoff hygiene: shed PCA compat layers and leave install folder before
    // spawning any child processes or relaunches.
    #[cfg(windows)]
    {
        rune::handoff::shed_pca_compat_layers();
        rune::handoff::leave_install_folder();
        hacbox_platform::win32::set_windows_app_user_model_id();
    }

    // Linux glibc arena cap + shared worker idle hook before worker threads start.
    memory_reclaim::init_startup();
    rune::task::on_idle(memory_reclaim::on_worker_idle);

    let mut launch = LaunchOptions::from_env();

    // Enforce single instance for normal launches; skip when `--data-dir` isolates a test run.
    if !launch.is_isolated_test_run() && !rune::single_instance(SINGLE_INSTANCE_ID) {
        return;
    }

    let services = resolve_runtime_services(&launch);
    apply_login_preference(&mut launch, &services.paths.data_dir);
    // Resolve launch renderer (RUNE_CPU_FIRST > --renderer > 1-byte `renderer-boot` + crash-safe
    // `renderer-gpu-probe`) BEFORE GPU prewarm and `App::new`.
    renderer::init(&services.paths.data_dir, launch.renderer_override, true);

    // Linux: warms fontconfig collection + common fallback families on a background thread before
    // frame 1 (no-op on Windows and macOS; Windows keeps frame 1 strictly GPU-free for fast start).
    rune::text::prewarm_system_fonts();

    // Overlap Metal device/metallib prewarm with startup unless CPU-only mode.
    #[cfg(target_os = "macos")]
    if renderer::effective_launch_renderer() != renderer::RendererMode::Cpu {
        rune::prewarm_gpu();
    }

    // Ensure clean proxy/core teardown and GPU probe disarm on Rune's fast-exit path.
    rune::fast_exit(on_fast_exit_last);

    let data_dir_str = services.paths.data_dir.to_string_lossy().into_owned();
    let (cmd_tx, cmd_rx) = mpsc::channel::<AppCommand>();
    let bus = CommandBus::new(cmd_tx);

    let init_state = HacAppState::new(
        bus.clone(),
        launch.clone(),
        resolved_app_version().to_string(),
        data_dir_str,
    );
    // Register native OS app identity and brand icon (Windows taskbar/titlebar/Alt+Tab + Linux
    // Wayland/X11 window icon) before `App::run` so OS surfaces never fall back to a default icon.
    rune::set_app_id(SINGLE_INSTANCE_ID);
    // macOS uses CFBundleIconFile. Decoding an NSImage here would precede AppKit startup.
    #[cfg(not(target_os = "macos"))]
    if let Err(err) = rune::set_app_icon(include_bytes!("../../../build/icon.png").to_vec()) {
        eprintln!("[hacbox-desktop] set_app_icon warning: {err}");
        #[cfg(target_os = "windows")]
        rune::set_app_icon_resource(1);
    }

    let mut spec = AppSpec::new("HacBox", (1120.0, 740.0), HacAppState::default, view_shell);
    spec.min_size = Some((540.0, 560.0));
    spec.poll = Some(|st, _, tx| st.expire_locate_flash(std::time::Instant::now(), tx));

    let live_stats = init_state.live_stats.clone();
    let mut app = App::new(spec)
        .with_state(init_state)
        .cpu_first(renderer::launch_cpu_first())
        .gpu_backend(GpuBackend::Metal)
        .prewarm_effects(renderer::launch_prewarm_effects())
        .font_smoothing(renderer::launch_font_smoothing())
        .ambient_fps(60.0)
        .reveal_fps(30.0)
        .unfocused_fps(30.0)
        .resize_sync(ResizeSync::On)
        .trackpad_momentum(true)
        .trim_c_heap_at_rest(true)
        .virtual_row_cold_budget(4 << 20, 2048)
        .titlebar(
            Titlebar::new(PRISM_TITLEBAR_HEIGHT)
                .controls(cfg!(target_os = "macos"))
                .own_frame(true),
        )
        .keep_running()
        .release_gpu_when_minimized(Duration::from_secs(30))
        .release_gpu_when_closed()
        .on_rest(on_app_rest)
        .on_active_trim(on_app_active_trim)
        .on_close_request(|st: &mut HacAppState, tx: &mut Tx| {
            flush_ui_side_effects(st, tx);
            if st.settings.close_to_tray && !st.linux_tray_host_missing {
                st.window_visible = false;
                st.dispatch(AppCommand::WindowVisibilityChanged(false));
                CloseResponse::Close
            } else {
                st.dispatch(AppCommand::QuitApp);
                CloseResponse::Close
            }
        })
        .on_close(|st: &mut HacAppState, _| {
            st.window_visible = false;
            st.dispatch(AppCommand::WindowVisibilityChanged(false));
        })
        .on_visibility(|st: &mut HacAppState, visible: bool, tx: &mut Tx| {
            st.window_visible = visible;
            flush_ui_side_effects(st, tx);
            st.dispatch(AppCommand::WindowVisibilityChanged(visible));
        })
        .on_power(|st: &mut HacAppState, ev: PowerEvent, _| {
            let event_name = match ev {
                PowerEvent::WillSleep => "suspend",
                PowerEvent::DidWake { .. } => "resume",
                PowerEvent::ScreenLocked => "lock",
                PowerEvent::ScreenUnlocked => "unlock",
                _ => return,
            };
            st.dispatch(AppCommand::PowerEvent {
                event: event_name.to_string(),
                source: "rune-power".to_string(),
            });
        })
        .on_reopen(|st: &mut HacAppState, _has_visible: bool, _| {
            st.window_visible = true;
            st.dispatch(AppCommand::WindowVisibilityChanged(true));
            false
        })
        .on_quit(|st: &mut HacAppState, _| {
            #[cfg(target_os = "macos")]
            on_fast_exit_last();
            // Note: on Windows `on_quit` can run during WM_QUERYENDSESSION where another app
            // might still abort shutdown; destructive WinINet clear is handled by
            // `Win32SessionEndWatcher` on confirmed `WM_ENDSESSION` (`wParam != 0`) or explicit
            // `AppCommand::QuitApp` / `on_fast_exit_last`.
            let _ = st;
        });

    if launch.start_minimized && !launch.force_show {
        app = app.windowless();
    }

    let handle = app.handle();
    let frame_handle = handle.clone();
    let app = app.on_frame_drawn(move |rt| {
        let tier = rt.render_tier();
        let active = match tier {
            Some(RenderTier::HardwareGpu | RenderTier::SoftwareGpu) => RendererKind::Gpu,
            Some(RenderTier::SoftwareCpu) => RendererKind::Cpu,
            _ => {
                if LAST_VIEW_IS_GPU.load(Ordering::Relaxed) {
                    RendererKind::Gpu
                } else {
                    RendererKind::Cpu
                }
            }
        };
        renderer::confirm_renderer_frame(active, tier);
        memory_reclaim::poll_post_boot();
        if rt.state.active_renderer != active || rt.state.render_tier != tier {
            frame_handle.update(move |st, _| {
                st.sync_renderer_telemetry(active, tier);
            });
        }
    });

    // The tray needs an initialized AppKit connection to the window server. Rune drains
    // queued updates on the main thread after launch, including for a windowless login.
    #[cfg(target_os = "macos")]
    let ui = handle.clone();
    let start_runtime = move || {
        handle.set_color_scheme(map_color_scheme("SYSTEM"));
        let ctrl = RuntimeController::start(handle, bus, cmd_rx, services, launch, live_stats);
        let _ = RUNTIME_CTRL.set(ctrl);
    };
    #[cfg(target_os = "macos")]
    ui.update_if(move |_, _| {
        start_runtime();
        false
    });
    #[cfg(not(target_os = "macos"))]
    start_runtime();

    app.run();

    // Fallback teardown if Rune exits via orderly/error path instead of `fast_exit`.
    on_fast_exit_last();
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::app_state::TrafficTick;
    use crate::commands::ProxyMode;
    use crate::tray::{TraySnapshot, build_tray_menu};
    use hacbox_core_client::{CoreStatus, StateSnapshot};
    use rune::{Env, Runtime};

    #[test]
    fn login_respects_start_minimized_and_explicit_show() {
        let dir = std::env::temp_dir().join(format!("hacbox-login-{}", std::process::id()));
        std::fs::create_dir(&dir).unwrap();
        let path = dir.join("hacbox-state.json");
        std::fs::write(&path, r#"{"settings":{"startMinimized":true}}"#).unwrap();
        for (args, relaunch, expected) in [
            (vec!["--login"], false, true),
            (vec!["--login", "--show"], false, false),
            (vec!["--login"], true, false),
            (vec![], false, false),
        ] {
            let mut opts = LaunchOptions::parse_args_with_relaunch(args, relaunch);
            apply_login_preference(&mut opts, &dir);
            assert_eq!(opts.start_minimized, expected);
        }
        std::fs::write(&path, "{").unwrap();
        let mut login = LaunchOptions::parse_args_with_relaunch(["--login"], false);
        apply_login_preference(&mut login, &dir);
        assert!(!login.start_minimized);
        std::fs::remove_file(path).unwrap();
        std::fs::remove_dir(dir).unwrap();
    }

    #[test]
    fn macos_narrow_dashboards_keep_proxy_controls_separate() {
        use crate::app_state::DashboardStyle;
        for (style, width, above, below) in [
            (
                DashboardStyle::Classic,
                950.0,
                "dash-outbound-mode-seg",
                "dash-classic-intake-strip",
            ),
            (
                DashboardStyle::Compact,
                770.0,
                "dash-compact-duration",
                "dash-compact-mode-seg",
            ),
        ] {
            let mut state = build_qa_showcase_state();
            state.platform = hacbox_platform::PlatformKind::MacOS;
            state.dashboard_style = style;
            state.settings.language = "EN".into();
            state.navigate(NavPage::Dashboard);
            let mut rt = Runtime::new(state, view_shell, (width, 1040.0), Env::new(false, 1.0));
            rt.frame(0.0);
            let rect = |key: &str| {
                rt.elements()
                    .into_iter()
                    .find(|el| el.key.as_deref() == Some(key))
                    .unwrap_or_else(|| panic!("missing {key}"))
                    .rect
            };
            let top = rect(above);
            let bottom = rect(below);
            assert!(
                top[1] + top[3] <= bottom[1],
                "{above} {top:?} overlaps {below} {bottom:?}"
            );
            assert!(rt.find("dash-local-proxy").is_some());
        }
    }

    #[test]
    fn macos_all_four_controls_fit_each_dashboard() {
        use crate::app_state::DashboardStyle;
        for style in DashboardStyle::ALL {
            for width in [770.0, 950.0, 1280.0] {
                let mut state = build_qa_showcase_state();
                state.platform = hacbox_platform::PlatformKind::MacOS;
                state.dashboard_style = style;
                state.settings.language = "EN".into();
                state.privilege.platform = "darwin".into();
                state.privilege.tun_supported = true;
                state.privilege.win_bridge_supported = Some(true);
                state.navigate(NavPage::Dashboard);
                let mut rt = Runtime::new(state, view_shell, (width, 2048.0), Env::new(false, 1.0));
                rt.frame(0.0);
                let elements = rt.elements();
                let controls = [
                    "dash-toggle-sysproxy-row",
                    "dash-toggle-winbridge-row",
                    "dash-local-proxy",
                    "dash-toggle-tun-row",
                ]
                .map(|key| {
                    elements
                        .iter()
                        .find(|el| el.key.as_deref() == Some(key))
                        .unwrap_or_else(|| panic!("missing {key} in {style:?}"))
                        .rect
                });
                for (i, &[x, y, w, h]) in controls.iter().enumerate() {
                    assert!(
                        x >= 0.0 && w > 0.0 && h > 0.0 && x + w <= width + 1.0,
                        "offscreen in {style:?} at {width} {controls:?}"
                    );
                    for &[left, top, other_w, other_h] in &controls[..i] {
                        assert!(
                            x + w <= left
                                || left + other_w <= x
                                || y + h <= top
                                || top + other_h <= y,
                            "overlap in {style:?} at {width} {controls:?}"
                        );
                    }
                }
            }
        }
    }

    #[test]
    fn macos_onboarding_respects_each_permission_and_keeps_local_mode() {
        use crate::commands::MacNetworkAction;
        for approved in [false, true] {
            for (idx, sys, tunnel, bridge) in [
                (0, true, false, true),
                (1, true, false, false),
                (2, false, true, false),
                (3, false, false, false),
            ] {
                let (tx, rx) = mpsc::channel();
                let mut state = HacAppState::default();
                state.platform = hacbox_platform::PlatformKind::MacOS;
                state.bus = CommandBus::new(tx);
                state.privilege.platform = "darwin".into();
                state.privilege.tun_supported = true;
                state.privilege.win_bridge_supported = Some(true);
                // Leave the other component in the opposite state.
                state.privilege.tun_ready = if tunnel { approved } else { !approved };
                state.privilege.win_bridge_available = if bridge { approved } else { !approved };
                state.settings.system_proxy_enabled = false;
                state.open_onboarding();
                let mut rt = Runtime::new(state, view_shell, (1180.0, 760.0), Env::new(false, 1.0));
                rt.frame(0.0);
                click_key(&mut rt, "onboarding-next");
                click_key(&mut rt, &format!("onboarding-preset-{idx}"));
                click_key(&mut rt, "onboarding-finish");
                let saved = &rt.state.settings;
                let modes = (
                    saved.system_proxy_enabled,
                    saved.tun_enabled,
                    saved.win_bridge_enabled,
                );
                let commands = drain_commands(&rx);
                if (tunnel || bridge) && !approved {
                    assert_eq!(modes, (false, false, false));
                    assert!(commands.iter().any(
                        |cmd| matches!(cmd, AppCommand::ManageMacNetwork {
                        transparent, action: MacNetworkAction::ApplyPreset
                    } if *transparent == bridge)
                    ));
                    assert!(
                        !commands
                            .iter()
                            .any(|cmd| matches!(cmd, AppCommand::SaveSettings { .. }))
                    );
                } else {
                    assert_eq!(
                        modes,
                        (sys, tunnel, bridge),
                        "preset {idx}, approval {approved}"
                    );
                    assert!(
                        commands
                            .iter()
                            .any(|cmd| matches!(cmd, AppCommand::SaveSettings { .. }))
                    );
                    assert!(
                        !commands
                            .iter()
                            .any(|cmd| matches!(cmd, AppCommand::ManageMacNetwork { .. }))
                    );
                }
            }
        }
    }

    #[test]
    fn dashboard_and_sidebar_toggle_the_same_connection_once() {
        use crate::app_state::DashboardStyle;
        for style in DashboardStyle::ALL {
            let (tx, rx) = mpsc::channel();
            let mut state = HacAppState::default();
            state.bus = CommandBus::new(tx);
            state.dashboard_style = style;
            state.status.state = CoreState::Running;
            state.settings.tun_enabled = true;
            let mut rt = Runtime::new(state, view_shell, (1280.0, 1150.0), Env::new(false, 1.0));
            rt.frame(0.0);
            let button = format!("dash-{}-connect", style.as_code());
            click_key(&mut rt, &button);
            assert_eq!(rt.state.status.state, CoreState::Stopping);
            click_key(&mut rt, "sidebar-quick-toggle");
            assert_eq!(rt.state.status.state, CoreState::Stopping);
            assert!(rt.state.settings.tun_enabled);
            rt.update(|st, _| st.status.state = CoreState::Stopped);
            rt.frame(0.0);
            click_key(&mut rt, "sidebar-quick-toggle");
            assert_eq!(rt.state.status.state, CoreState::Starting);
            click_key(&mut rt, &button);
            assert_eq!(rt.state.status.state, CoreState::Starting);
            assert_eq!(
                rx.try_iter()
                    .filter(|cmd| matches!(cmd, AppCommand::ToggleConnect))
                    .count(),
                2
            );
        }
    }

    #[test]
    fn dashboard_modes_share_connection_lifecycle_on_windows_and_macos() {
        use hacbox_platform::PlatformKind;
        for platform in [PlatformKind::Windows, PlatformKind::MacOS] {
            for (mode, key) in [
                (ProxyMode::System, "dash-toggle-sysproxy"),
                (ProxyMode::Tun, "dash-toggle-tun"),
                (ProxyMode::Transparent, "dash-toggle-winbridge"),
            ] {
                let (tx, rx) = mpsc::channel();
                let mut state = HacAppState::default();
                state.platform = platform;
                state.bus = CommandBus::new(tx);
                state.privilege.platform = if platform == PlatformKind::MacOS {
                    "darwin"
                } else {
                    "windows"
                }
                .into();
                state.privilege.win_bridge_supported = Some(true);
                state.privilege.win_bridge_available = true;
                state.privilege.tun_supported = true;
                state.privilege.tun_ready = true;
                state.status.state = CoreState::Stopped;
                state.settings.system_proxy_enabled = false;
                state.settings.tun_enabled = false;
                state.settings.win_bridge_enabled = false;
                let mut rt =
                    Runtime::new(state, view_shell, (1280.0, 1440.0), Env::new(false, 1.0));
                rt.frame(0.0);
                click_key(&mut rt, key);
                assert_eq!(rt.state.status.state, CoreState::Starting);
                assert!(
                    rx.try_iter()
                        .any(|cmd| matches!(cmd, AppCommand::SetProxyMode {
                    mode: m, enabled: true, auto_connect: true, disconnect_if_last: false,
                } if m == mode))
                );

                rt.update(|st, _| st.status.state = CoreState::Running);
                rt.frame(0.0);
                click_key(&mut rt, key);
                assert_eq!(
                    rt.state.status.state,
                    CoreState::Stopping,
                    "{platform:?} {mode:?}"
                );
                assert!(!ProxyMode::any_enabled(&rt.state.settings));
                assert!(
                    rx.try_iter()
                        .any(|cmd| matches!(cmd, AppCommand::SetProxyMode {
                    mode: m, enabled: false, auto_connect: false, disconnect_if_last: true,
                } if m == mode))
                );

                rt.update(move |st, _| {
                    st.status.state = CoreState::Running;
                    st.settings.system_proxy_enabled = true;
                    st.settings.tun_enabled = mode != ProxyMode::Transparent;
                    st.settings.win_bridge_enabled = mode == ProxyMode::Transparent;
                });
                rt.frame(0.0);
                click_key(&mut rt, key);
                assert_eq!(rt.state.status.state, CoreState::Running);
                assert!(!mode.enabled(&rt.state.settings));
                assert!(ProxyMode::any_enabled(&rt.state.settings));
            }
        }
    }

    #[test]
    fn macos_can_disable_a_disconnected_mode_after_revocation() {
        for bridge in [false, true] {
            let (tx, rx) = mpsc::channel();
            let mut state = HacAppState::default();
            state.platform = hacbox_platform::PlatformKind::MacOS;
            state.bus = CommandBus::new(tx);
            state.privilege.platform = "darwin".into();
            state.privilege.win_bridge_supported = Some(false);
            state.status.state = CoreState::Stopped;
            state.settings.tun_enabled = !bridge;
            state.settings.win_bridge_enabled = bridge;
            let mut rt = Runtime::new(state, view_shell, (1180.0, 1040.0), Env::new(false, 1.0));
            rt.frame(0.0);
            click_key(
                &mut rt,
                if bridge {
                    "dash-toggle-winbridge"
                } else {
                    "dash-toggle-tun"
                },
            );
            assert!(!rt.state.settings.tun_enabled && !rt.state.settings.win_bridge_enabled);
            assert!(rt.find("modal-priv-install").is_none());
            assert!(rx.try_iter().any(|cmd| match cmd {
                AppCommand::SetProxyMode {
                    mode: ProxyMode::Transparent,
                    enabled: false,
                    ..
                } => bridge,
                AppCommand::SetProxyMode {
                    mode: ProxyMode::Tun,
                    enabled: false,
                    ..
                } => !bridge,
                _ => false,
            }));
        }
    }

    #[test]
    fn macos_isolated_dashboard_and_onboarding_only_offer_local_proxy() {
        let (tx, rx) = mpsc::channel();
        let mut state = HacAppState::default();
        state.platform = hacbox_platform::PlatformKind::MacOS;
        state.launch = LaunchOptions::parse_args(["--data-dir", "/tmp/test-profile"]);
        state.bus = CommandBus::new(tx);
        state.status.state = CoreState::Stopped;
        state.settings.system_proxy_enabled = false;
        let mut rt = Runtime::new(state, view_shell, (1280.0, 1600.0), Env::new(false, 1.0));
        rt.frame(0.0);
        assert!(rt.find("dash-toggle-sysproxy-badge").is_some());
        click_key(&mut rt, "dash-toggle-sysproxy");
        assert!(!rt.state.settings.system_proxy_enabled);
        assert_eq!(rt.state.status.state, CoreState::Stopped);
        assert!(!rx.try_iter().any(|cmd| matches!(
            cmd,
            AppCommand::SetProxyMode {
                mode: ProxyMode::System,
                ..
            }
        )));
        rt.update(|st, _| st.open_onboarding());
        rt.frame(0.0);
        click_key(&mut rt, "onboarding-next");
        assert!(rt.find("onboarding-preset-0").is_some());
        assert!(rt.find("onboarding-preset-1").is_none());
        click_key(&mut rt, "onboarding-finish");
        assert!(!rt.state.settings.system_proxy_enabled);
        assert!(rx.try_iter().any(|cmd| matches!(cmd,
            AppCommand::SaveSettings { settings, .. } if !settings.system_proxy_enabled
        )));
    }

    #[test]
    fn macos_exposes_only_supported_proxy_controls() {
        let (tx, rx) = mpsc::channel();
        let mut state = HacAppState::default();
        state.bus = CommandBus::new(tx);
        state.platform = hacbox_platform::PlatformKind::MacOS;
        state.privilege.win_bridge_supported = Some(true);
        state.privilege.tun_ready = true;
        let mut rt = Runtime::new(state, view_shell, (1280.0, 2048.0), Env::new(false, 1.0));
        rt.frame(0.0);
        assert!(rt.find("dash-toggle-sysproxy-label").is_some());
        assert!(rt.find("dash-toggle-tun-label").is_none());
        assert!(rt.find("dash-toggle-winbridge-label").is_none());
        click_key(&mut rt, "dash-local-proxy");
        assert!(rt.find("modal-local-proxy-copy-http").is_some());
        assert!(rt.find("modal-local-proxy-copy-socks").is_some());
        rt.update(|st, _| {
            st.close_modal();
            st.status.state = CoreState::Running;
            st.settings.system_proxy_enabled = true;
        });
        rt.frame(0.0);
        click_key(&mut rt, "dash-toggle-sysproxy");
        assert!(!rt.state.settings.system_proxy_enabled);
        assert_eq!(rt.state.status.state, CoreState::Stopping);
        assert!(rx.try_iter().any(|cmd| matches!(
            cmd,
            AppCommand::SetProxyMode {
                mode: ProxyMode::System,
                enabled: false,
                disconnect_if_last: true,
                ..
            }
        )));
        rt.update(|st, _| st.open_standalone_settings());
        rt.frame(0.0);
        assert!(rt.find("settings-macos-proxy-row").is_some());
        assert!(rt.find("priv-install-btn").is_none());
        assert!(rt.find("settings-tun-stack-row").is_none());
        assert!(rt.find("settings-tun-mtu-row").is_none());
        rt.update(|st, _| st.open_onboarding());
        rt.frame(0.0);
        click_key(&mut rt, "onboarding-next");
        assert!(rt.find("onboarding-preset-2").is_none());
        click_key(&mut rt, "onboarding-preset-1");
        click_key(&mut rt, "onboarding-finish");
        assert!(!rt.state.settings.system_proxy_enabled);
        assert!(!rt.state.settings.tun_enabled);
        assert!(!rt.state.settings.win_bridge_enabled);
        rt.update(|st, _| st.open_onboarding());
        rt.frame(0.0);
        click_key(&mut rt, "onboarding-next");
        click_key(&mut rt, "onboarding-finish");
        assert!(rt.state.settings.system_proxy_enabled);
        assert!(!rt.state.settings.tun_enabled);
        assert!(!rt.state.settings.win_bridge_enabled);
    }

    #[test]
    fn macos_service_reapproval_requires_idle_modes_but_allows_saved_presets() {
        for (tun, system) in [(false, false), (true, false), (false, true), (true, true)] {
            let (tx, rx) = mpsc::channel();
            let mut state = HacAppState::default();
            state.platform = hacbox_platform::PlatformKind::MacOS;
            state.bus = CommandBus::new(tx);
            state.privilege.platform = "darwin".into();
            state.privilege.tun_supported = true;
            state.privilege.service_installed = true;
            state.settings.system_proxy_enabled = true;
            state.settings.tun_enabled = true;
            state.status.tun_active = tun;
            state.status.system_proxy_active = system;
            state.open_standalone_settings();
            let mut rt = Runtime::new(state, view_shell, (1280.0, 2200.0), Env::new(false, 1.0));
            rt.frame(0.0);
            for key in ["mac-tun-install", "mac-tun-remove"] {
                click_key(&mut rt, key);
                assert_eq!(
                    rx.try_iter().any(|cmd| matches!(
                        cmd,
                        AppCommand::ManageMacNetwork {
                            transparent: false,
                            ..
                        }
                    )),
                    !tun && !system
                );
            }
        }
    }

    #[test]
    fn macos_network_controls_follow_each_available_component_independently() {
        use crate::commands::MacNetworkAction;
        for (tun, bridge) in [(false, false), (true, false), (false, true), (true, true)] {
            let (tx, rx) = mpsc::channel();
            let mut state = HacAppState::default();
            state.platform = hacbox_platform::PlatformKind::MacOS;
            state.bus = CommandBus::new(tx);
            state.privilege.platform = "darwin".into();
            state.privilege.win_bridge_supported = Some(bridge);
            state.privilege.tun_supported = tun;
            state.app_bundles.push(hacbox_core_client::AppBundleInfo {
                id: "git".into(),
                name: "Git".into(),
                supports_sync: true,
                ..Default::default()
            });
            let mut rt = Runtime::new(state, view_shell, (1280.0, 2800.0), Env::new(false, 1.0));
            rt.frame(0.0);
            assert!(rt.find("dash-local-proxy").is_some());
            assert_eq!(rt.find("dash-toggle-tun-label").is_some(), tun);
            assert_eq!(rt.find("dash-toggle-winbridge-label").is_some(), bridge);
            if tun || bridge {
                click_key(
                    &mut rt,
                    if tun {
                        "dash-toggle-tun"
                    } else {
                        "dash-toggle-winbridge"
                    },
                );
                assert!(rt.find("modal-priv-install").is_some());
                click_key(&mut rt, "modal-priv-install");
                assert!(
                    rx.try_iter()
                        .any(|cmd| matches!(cmd, AppCommand::ManageMacNetwork {
                    transparent, action: MacNetworkAction::Enable
                } if transparent != tun))
                );
                assert!(!rt.state.settings.tun_enabled && !rt.state.settings.win_bridge_enabled);
            }
            rt.update(|st, _| st.open_standalone_settings());
            rt.frame(0.0);
            assert!(rt.find("mac-tool-git").is_some());
            assert_eq!(rt.find("mac-tun-install").is_some(), tun);
            assert_eq!(rt.find("mac-extension-install").is_some(), bridge);
            assert!(rt.find("mac-extension-remove").is_none());
            assert_eq!(rt.find("settings-tun-stack-row").is_some(), tun);
            rt.update(move |st, _| {
                st.privilege.service_installed = tun;
                st.privilege.win_bridge_installed = bridge;
            });
            rt.frame(0.0);
            assert_eq!(rt.find("mac-extension-remove").is_some(), bridge);
            assert_eq!(rt.find("mac-extension-install").is_some(), bridge);
            assert_eq!(rt.find("mac-tun-remove").is_some(), tun);
            assert_eq!(rt.find("mac-tun-install").is_some(), tun);
            rt.update(move |st, _| {
                st.privilege.tun_ready = tun;
                st.privilege.win_bridge_available = bridge;
            });
            rt.frame(0.0);
            assert_eq!(rt.find("mac-tun-remove").is_some(), tun);
            assert!(rt.find("mac-extension-install").is_none());
            assert!(rt.find("mac-tun-install").is_none());
        }
    }

    #[test]
    fn launch_options_parses_flags_and_data_dir() {
        let opts = LaunchOptions::parse_args([
            "--start-minimized",
            "--data-dir",
            r"C:\Temp\hacbox-isolated",
        ]);
        assert!(opts.start_minimized);
        assert!(!opts.force_show);
        assert!(opts.is_isolated_test_run());
        assert_eq!(
            opts.data_dir_override.as_deref(),
            Some(std::path::Path::new(r"C:\Temp\hacbox-isolated"))
        );

        let show = LaunchOptions::parse_args(["--show", "--data-dir=/tmp/hb"]);
        assert!(show.force_show);
        assert_eq!(
            show.data_dir_override.as_deref(),
            Some(std::path::Path::new("/tmp/hb"))
        );
    }

    #[test]
    fn headless_shell_renders_and_navigates_all_13_pages() {
        let (tx, rx) = mpsc::channel();
        let state = HacAppState::new(
            CommandBus::new(tx),
            LaunchOptions::default(),
            "0.3.0".into(),
            "C:\\Temp\\hacbox-test".into(),
        );
        let env = Env {
            system_dark: true,
            scale: 1.0,
        };
        let mut rt = Runtime::new(state, view_shell, (1180.0, 760.0), env);
        rt.frame(0.0);
        assert_eq!(rt.state.page, NavPage::Dashboard);

        // Strictly 4-item Electron sidebar (no redundant bottom Settings row)
        assert!(
            rt.find(NavPage::Settings.key()).is_none(),
            "4-item Electron sidebar must not show bottom nav-settings"
        );
        // Click Dashboard TitleBar Settings button -> standalone full-stage Settings w/ Back button
        let (x, y) = rt
            .find("titlebar-settings-btn")
            .expect("Dashboard titlebar settings button should be laid out");
        rt.pointer_down(x, y);
        rt.pointer_up(x, y);
        rt.frame(1.0 / 60.0);
        assert_eq!(rt.state.page, NavPage::Settings);
        assert!(rt.state.settings_standalone);

        let (bx, by) = rt
            .find("titlebar-back-btn")
            .expect("standalone Settings should render titlebar back button");
        rt.pointer_down(bx, by);
        rt.pointer_up(bx, by);
        rt.frame(1.0 / 60.0);
        assert_eq!(rt.state.page, NavPage::Dashboard);
        assert!(!rt.state.settings_standalone);

        // Render every single page (all 15 NavPage variants) cleanly without panics
        for page in NavPage::ALL {
            rt.update(|st, _| st.navigate(page));
            rt.frame(1.0 / 60.0);
        }

        // Click sidebar connect button and verify AppCommand::ToggleConnect dispatched
        let (cx, cy) = rt
            .find("sidebar-quick-toggle")
            .expect("sidebar quick toggle button should be laid out");
        rt.pointer_down(cx, cy);
        rt.pointer_up(cx, cy);
        rt.frame(1.0 / 60.0);

        let mut saw_toggle = false;
        while let Ok(cmd) = rx.try_recv() {
            if matches!(cmd, AppCommand::ToggleConnect) {
                saw_toggle = true;
            }
        }
        assert!(saw_toggle);
    }

    #[test]
    fn state_snapshot_guard_and_traffic_ring_and_tool_sync_guards_work() {
        let mut st = HacAppState::default();
        let s1 = StateSnapshot {
            snapshot_revision: Some(10),
            server_instance_id: Some("daemon-1".into()),
            status: CoreStatus {
                state: CoreState::Running,
                status_revision: Some(10),
                server_instance_id: Some("daemon-1".into()),
                active_native_port: Some(19090),
                native_dashboard_ready: Some(true),
                ..Default::default()
            },
            ..Default::default()
        };
        assert!(st.apply_snapshot(s1));
        assert_eq!(
            st.singbox_api_origin().as_deref(),
            Some("http://127.0.0.1:19090")
        );
        assert_eq!(
            st.singbox_dashboard_url().as_deref(),
            Some("http://127.0.0.1:19090/dashboard/")
        );

        // Older revision rejected
        let stale = StateSnapshot {
            snapshot_revision: Some(9),
            server_instance_id: Some("daemon-1".into()),
            ..Default::default()
        };
        assert!(!st.apply_snapshot(stale));

        // Traffic history caps cleanly at 60 ticks
        for i in 0..80 {
            st.traffic_history.push(TrafficTick {
                up_bytes_per_sec: i as f64,
                down_bytes_per_sec: (i * 2) as f64,
                ..Default::default()
            });
        }
        assert_eq!(
            st.traffic_history.len(),
            app_state::TRAFFIC_HISTORY_CAPACITY
        );
        assert_eq!(st.traffic_history.upload_series()[0], 20.0);

        // Concurrent per-tool sync protection
        assert!(st.begin_tool_sync("git"));
        assert!(!st.begin_tool_sync("git"));
        st.finish_tool_sync("git");
        assert!(st.begin_tool_sync("git"));
    }

    #[test]
    fn tray_menu_reflects_live_connection_mode_and_updates() {
        let snap = TraySnapshot {
            connected: true,
            outbound_mode: "GLOBAL".into(),
            system_proxy_enabled: true,
            update_ready: true,
            latest_version: "0.3.1".into(),
            language: "EN".into(),
            ..Default::default()
        };

        let menu = build_tray_menu(&snap);
        assert!(menu.len() >= 8);
        assert!(snap.tooltip().contains("GLOBAL"));
    }

    fn click_key(rt: &mut Runtime<HacAppState>, key: &str) {
        let (x, y) = rt
            .find(key)
            .unwrap_or_else(|| panic!("expected key '{key}' to be laid out"));
        rt.pointer_down(x, y);
        rt.pointer_up(x, y);
        rt.frame(1.0 / 60.0);
    }

    fn drain_commands(rx: &mpsc::Receiver<AppCommand>) -> Vec<AppCommand> {
        let mut out = Vec::new();
        while let Ok(cmd) = rx.try_recv() {
            out.push(cmd);
        }
        out
    }

    #[test]
    fn agent_controls_and_audit_are_cpu_only_and_dispatch_scoped_commands() {
        use crate::app_state::{ActiveModal, AgentAudit};
        use hacbox_core_client::{AgentPermission, AgentStatusSummary, CoreEvent};
        use rune::{RenderTier, RendererKind};
        let (tx, rx) = mpsc::channel();
        let mut st = HacAppState::new(
            CommandBus::new(tx),
            LaunchOptions::default(),
            env!("CARGO_PKG_VERSION").into(),
            String::new(),
        );
        st.open_standalone_settings();
        let mut rt = Runtime::new(st, view_shell, (1220.0, 2048.0), Env::new(false, 1.0));
        rt.set_renderer_kind(RendererKind::Cpu);
        rt.set_render_tier(Some(RenderTier::SoftwareCpu));
        rt.frame(0.0);
        assert!(!rt.state.settings.agent_control.enabled);
        // Collapsed when OFF: inner permission dropdown / copy / rotate controls must stay hidden,
        // while shared write-alerts and audit/rollback rows stay accessible at card level.
        assert!(rt.find("settings-agent-permission").is_none());
        assert!(rt.find("agent-copy-mcp").is_none());
        assert!(rt.find("agent-rotate").is_none());
        assert!(rt.find("settings-agent-notify").is_some());
        assert!(rt.find("agent-open-audit").is_some());
        assert!(rt.find("agent-help-btn").is_some());

        // Verify fixed 2-column Settings spatial stability: toggling Clash API, sing-box API,
        // or AI Agent must NEVER move any section to the opposite column!
        let section_keys = [
            "settings-sec-appearance",
            "settings-sec-system",
            "settings-sec-data",
            "settings-sec-about",
            "settings-sec-core",
            "settings-sec-dns",
            "settings-sec-controller",
            "settings-sec-agent",
        ];
        let baseline_xs: Vec<f32> = {
            let elems = rt.elements();
            section_keys
                .iter()
                .map(|k| {
                    elems
                        .iter()
                        .find(|e| e.key.as_deref() == Some(*k))
                        .unwrap_or_else(|| panic!("missing section {k}"))
                        .rect[0]
                })
                .collect()
        };
        for clash_on in [false, true] {
            for native_on in [false, true] {
                for agent_on in [false, true] {
                    rt.update(|st, _| {
                        st.settings.external_controller.enabled = clash_on;
                        st.settings.external_controller.native.enabled = native_on;
                        st.settings.agent_control.enabled = agent_on;
                    });
                    rt.frame(0.0);
                    let elems = rt.elements();
                    for (idx, k) in section_keys.iter().enumerate() {
                        let x = elems
                            .iter()
                            .find(|e| e.key.as_deref() == Some(*k))
                            .unwrap_or_else(|| panic!("missing section {k}"))
                            .rect[0];
                        assert!(
                            (x - baseline_xs[idx]).abs() < 1.0,
                            "section {k} jumped columns for clash={clash_on} native={native_on} agent={agent_on}: baseline_x={:.1} now={:.1}",
                            baseline_xs[idx],
                            x
                        );
                    }
                }
            }
        }

        // Reset to clean OFF state and exercise expand -> dropdown permission -> collapse -> expand flow.
        rt.update(|st, _| {
            st.settings.external_controller.enabled = false;
            st.settings.external_controller.native.enabled = false;
            st.settings.agent_control.enabled = false;
        });
        rt.frame(0.0);
        let _ = drain_commands(&rx);

        click_key(&mut rt, "settings-agent-enable");
        // Advance past Rune's spring layout expansion animation on the newly opened subcard.
        rt.frame(0.5);
        assert!(rt.state.settings.agent_control.enabled);
        assert!(rt.find("settings-agent-permission").is_some());
        click_key(&mut rt, "settings-agent-permission");
        assert_eq!(
            rt.state.active_popover.as_deref(),
            Some("settings-agent-permission")
        );
        click_key(&mut rt, "settings-agent-permission-opt-0");
        assert_eq!(
            rt.state.settings.agent_control.permission,
            AgentPermission::Readonly
        );
        click_key(&mut rt, "settings-agent-permission");
        click_key(&mut rt, "settings-agent-permission-opt-2");
        assert_eq!(
            rt.state.settings.agent_control.permission,
            AgentPermission::Admin
        );
        click_key(&mut rt, "settings-agent-enable");
        rt.frame(0.5);
        assert!(!rt.state.settings.agent_control.enabled);
        assert!(rt.find("settings-agent-permission").is_none());
        click_key(&mut rt, "settings-agent-enable");
        rt.frame(0.5);
        assert!(rt.state.settings.agent_control.enabled);
        click_key(&mut rt, "settings-agent-headless");
        click_key(&mut rt, "settings-agent-notify");
        assert!(!rt.state.settings.agent_control.allow_headless_start);
        assert!(!rt.state.settings.agent_control.notify_gui_on_write);
        let saves: Vec<_> = drain_commands(&rx)
            .into_iter()
            .filter_map(|cmd| {
                let AppCommand::SaveSettings {
                    fields,
                    settings,
                    reload_if_running,
                } = cmd
                else {
                    return None;
                };
                assert!(!reload_if_running);
                assert_eq!(fields.len(), 1);
                Some((fields[0].clone(), settings.agent_control))
            })
            .collect();
        assert_eq!(
            saves
                .iter()
                .map(|(field, _)| field.as_str())
                .collect::<Vec<_>>(),
            [
                "agentControl.enabled",
                "agentControl.permission",
                "agentControl.permission",
                "agentControl.enabled",
                "agentControl.enabled",
                "agentControl.allowHeadlessStart",
                "agentControl.notifyGuiOnWrite"
            ]
        );
        assert!(saves[0].1.enabled);
        assert_eq!(saves[1].1.permission, AgentPermission::Readonly);
        assert_eq!(saves[2].1.permission, AgentPermission::Admin);
        assert!(!saves[3].1.enabled);
        assert!(saves[4].1.enabled);
        for lang in ["ZH_CN", "ZH_TW", "EN"] {
            rt.update(|st, _| {
                st.settings.language = lang.into();
                st.agent_status = AgentStatusSummary {
                    ready: true,
                    enabled: true,
                    connections: 0,
                    permission: AgentPermission::Admin,
                };
            });
            rt.frame(1.0 / 60.0);
            let labels = rt.state.strings();
            let idle_texts: Vec<_> = rt.elements().into_iter().filter_map(|e| e.text).collect();
            assert!(idle_texts.iter().any(|t| t == labels.agent_ready));
            assert!(
                !idle_texts.iter().any(|t| t.contains(" · ")),
                "Settings/Agent status must never use AI-style middot concatenation ({lang})"
            );

            rt.update(|st, _| {
                st.agent_status.connections = 3;
            });
            rt.frame(1.0 / 60.0);
            let texts: Vec<_> = rt.elements().into_iter().filter_map(|e| e.text).collect();
            let expected_sessions = labels.agent_active_sessions(3);
            assert!(
                texts.iter().any(|t| t == &expected_sessions),
                "expected active session text `{expected_sessions}` for {lang}, got {texts:?}"
            );
            assert!(!texts.iter().any(|t| t.contains(" · ")));
            // Pure single-line Prism card: ZERO explanatory small-print subtitles on card face.
            assert!(!texts.iter().any(|t| t.contains(labels.agent_headless_hint)));
            assert!(!texts.iter().any(|t| t.contains(labels.agent_notify_hint)));
            assert!(!texts.iter().any(|t| t.contains(labels.agent_rotate_hint)));
            assert!(rt.find("agent-admin-warning").is_some());
            assert!(texts.iter().any(|t| t.contains(labels.agent_headless)));
            assert!(texts.iter().any(|t| t.contains(labels.agent_notify)));
            assert!(rt.find("agent-copy-mcp").is_some() && rt.find("agent-copy-cli").is_some());
            assert!(rt.capture_subtree_pixels("kit-root").is_ok());
        }
        // Clicking the subtle `?` icon opens the AgentHelp modal with full permission docs.
        click_key(&mut rt, "agent-help-btn");
        assert!(matches!(rt.state.modal, ActiveModal::AgentHelp));
        let help_texts: Vec<_> = rt.elements().into_iter().filter_map(|e| e.text).collect();
        let help_labels = rt.state.strings();
        assert!(
            help_texts
                .iter()
                .any(|t| t.contains(help_labels.agent_risk))
        );
        assert!(
            help_texts
                .iter()
                .any(|t| t.contains(help_labels.agent_readonly_desc))
        );
        click_key(&mut rt, "agent-help-close");
        assert!(matches!(rt.state.modal, ActiveModal::None));
        click_key(&mut rt, "agent-rotate");
        assert!(
            drain_commands(&rx)
                .iter()
                .any(|cmd| matches!(cmd, AppCommand::RotateAgentToken))
        );
        assert!(matches!(rt.state.modal, ActiveModal::None));
        click_key(&mut rt, "agent-open-audit");
        assert!(
            drain_commands(&rx)
                .iter()
                .any(|cmd| matches!(cmd, AppCommand::RefreshAgentAudit))
        );
        let CoreEvent::AgentAction(action) = CoreEvent::from_notification(
            "agent/action",
            serde_json::json!({
                "method":"agent/mode/set","id":"change","timestampMs":1,"summary":"Mode changed",
                "snapshotId":"before","scope":"control","canUndo":true
            }),
        ) else {
            panic!("agent action rejected")
        };
        rt.update(move |st, _| {
            st.settings.agent_control.notify_gui_on_write = false;
            st.apply_agent_action(action.clone());
            assert!(st.toasts.items().is_empty());
            st.settings.agent_control.notify_gui_on_write = true;
            st.apply_agent_action(action.clone());
            assert!(
                st.toasts
                    .items()
                    .back()
                    .unwrap()
                    .message
                    .contains(st.strings().agent_action(&action.method))
            );
            let mut expired = action.clone();
            expired.id = "expired".into();
            expired.can_undo = false;
            st.modal = ActiveModal::AgentAudit(AgentAudit::Ready {
                entries: vec![action, expired],
                restoring: false,
            });
        });
        rt.frame(1.0 / 60.0);
        assert!(rt.find("agent-undo-expired").is_none());
        assert!(rt.capture_subtree_pixels("kit-root").is_ok());
        click_key(&mut rt, "agent-undo-change");
        click_key(&mut rt, "agent-undo-change");
        assert_eq!(
            drain_commands(&rx)
                .iter()
                .filter(|cmd| matches!(cmd, AppCommand::RollbackAgentAction(id) if id == "before"))
                .count(),
            1
        );
    }

    fn remote_mcp_fixture() -> serde_json::Value {
        serde_json::json!({
            "localEnabled":true,"localState":"ready","localPort":19890,
            "tailnetEnabled":true,"tailnetState":"waiting","tailnetPort":443,
            "funnelEnabled":false,"funnelState":"off","funnelPort":8443,
            "permission":"readonly","writeLeaseUntilMs":0,
            "funnelAllowed":false,"activeRequests":1,"totalRequests":9
        })
    }

    #[test]
    fn remote_mcp_keeps_ports_disjoint_and_private_status_out_of_settings() {
        use crate::app_state::ActiveModal;
        use crate::commands::{McpTransport, RemoteMcpUpdate};
        use hacbox_core_client::{RemoteMcpStatus, StateSnapshot};
        use serde_json::json;

        let (tx, rx) = mpsc::channel();
        let mut st = HacAppState::new(
            CommandBus::new(tx),
            LaunchOptions::default(),
            String::new(),
            String::new(),
        );
        let mut status = remote_mcp_fixture();
        status["bearerToken"] = json!("transient-only-marker");
        status["funnelPathSlug"] = json!("transient-only-marker");
        let projected: RemoteMcpStatus = serde_json::from_value(status).unwrap();
        assert!(!format!("{projected:?}").contains("transient-only-marker"));
        st.remote_mcp = Some(projected.clone());
        let mut snap = StateSnapshot::default();
        snap.settings.mixed_port = 2080;
        snap.settings.external_controller.port = projected.local_port;
        snap.settings.external_controller.native.port = projected.local_port;
        assert!(st.apply_snapshot(snap));
        assert_eq!(st.remote_mcp.as_ref(), Some(&projected));
        let settings = serde_json::to_value(&st.settings).unwrap();
        for key in [
            "remoteMcp",
            "bearerToken",
            "funnelPathSlug",
            "localEnabled",
            "writeLeaseUntilMs",
        ] {
            assert!(settings.get(key).is_none());
        }

        st.open_standalone_settings();
        let mut rt = Runtime::new(st, view_shell, (1220.0, 2700.0), Env::new(false, 1.0));
        rt.frame(0.0);
        click_key(&mut rt, "agent-remote");
        rt.frame(0.5);
        drain_commands(&rx);
        click_key(&mut rt, "settings-ctrl-enable");
        click_key(&mut rt, "settings-native-api-enable");
        assert!(!rt.state.settings.external_controller.enabled);
        assert!(!rt.state.settings.external_controller.native.enabled);
        assert!(
            drain_commands(&rx)
                .iter()
                .all(|cmd| matches!(cmd, AppCommand::ScheduleToastDismiss { .. }))
        );

        for (key, port) in [
            ("settings-mixed-port-row", "19890"),
            ("mcp-port-local", "2080"),
            ("mcp-port-funnel", "443"),
            ("mcp-port-tailnet", "9000"),
        ] {
            click_key(&mut rt, key);
            rt.update(|st, _| {
                st.modal_edits
                    .settings_modal_value
                    .replace_text(port.to_string())
            });
            rt.frame(0.5);
            click_key(&mut rt, "modal-settings-text-save");
            assert!(
                matches!(&rt.state.modal,ActiveModal::SettingsTextEditor(d) if d.error.is_some()),
                "invalid port accepted by {key}"
            );
            assert_eq!(rt.state.settings.mixed_port, 2080);
            assert!(drain_commands(&rx).is_empty());
            click_key(&mut rt, "modal-settings-text-cancel");
            rt.frame(0.5);
        }
        click_key(&mut rt, "mcp-port-tailnet");
        rt.update(|st, _| {
            st.modal_edits
                .settings_modal_value
                .replace_text("10000".to_string())
        });
        rt.frame(0.5);
        click_key(&mut rt, "modal-settings-text-save");
        assert!(matches!(
            drain_commands(&rx).as_slice(),
            [AppCommand::UpdateRemoteMcp(RemoteMcpUpdate::Port(
                McpTransport::Tailnet,
                10000
            ))]
        ));
    }

    #[test]
    fn remote_mcp_controls_require_funnel_consent_and_never_save_cli_settings() {
        use crate::app_state::ActiveModal;
        use crate::commands::{McpTransport, RemoteMcpUpdate};
        use hacbox_core_client::{AgentPermission, RemoteMcpStatus};
        use rune::{RenderTier, RendererKind};
        use serde_json::json;

        let (tx, rx) = mpsc::channel();
        let mut st = HacAppState::new(
            CommandBus::new(tx),
            LaunchOptions::default(),
            String::new(),
            String::new(),
        );
        st.open_standalone_settings();
        let mut data = remote_mcp_fixture();
        st.remote_mcp = Some(serde_json::from_value::<RemoteMcpStatus>(data.clone()).unwrap());
        let mut rt = Runtime::new(st, view_shell, (1220.0, 2700.0), Env::new(false, 1.0));
        rt.set_renderer_kind(RendererKind::Cpu);
        rt.set_render_tier(Some(RenderTier::SoftwareCpu));
        rt.frame(0.0);
        assert!(rt.find("agent-remote-controls").is_none());
        click_key(&mut rt, "agent-remote");
        rt.frame(0.5);
        assert!(rt.find("mcp-audit").is_none());
        assert!(rt.find("agent-open-audit").is_some());
        assert!(rt.find("settings-agent-notify").is_some());
        assert!(rt.find("mcp-copy-token").is_some());
        assert!(rt.find("mcp-rotate-path").is_none());
        assert!(rt.find("mcp-config-funnel").is_none());
        assert!(rt.find("agent-copy-mcp").is_none());
        assert!(
            drain_commands(&rx)
                .iter()
                .any(|cmd| matches!(cmd, AppCommand::RefreshRemoteMcp))
        );
        click_key(&mut rt, "mcp-switch-funnel");
        click_key(&mut rt, "mcp-copy-tailnet");
        click_key(&mut rt, "mcp-config-tailnet");
        assert!(matches!(rt.state.modal, ActiveModal::None));
        assert!(drain_commands(&rx).is_empty());

        click_key(&mut rt, "mcp-copy-local");
        click_key(&mut rt, "mcp-config-local");
        click_key(&mut rt, "mcp-copy-token");
        click_key(&mut rt, "mcp-rotate-token");
        click_key(&mut rt, "mcp-lease-15");
        click_key(&mut rt, "mcp-lease-60");
        click_key(&mut rt, "mcp-switch-local");
        click_key(&mut rt, "mcp-permission");
        click_key(&mut rt, "mcp-permission-opt-1");
        assert!(matches!(
            drain_commands(&rx).as_slice(),
            [
                AppCommand::CopyRemoteMcp("local"),
                AppCommand::CopyRemoteMcp("config-local"),
                AppCommand::CopyRemoteMcp("token"),
                AppCommand::RotateRemoteMcp("token"),
                AppCommand::UpdateRemoteMcp(RemoteMcpUpdate::Lease(15)),
                AppCommand::UpdateRemoteMcp(RemoteMcpUpdate::Lease(60)),
                AppCommand::UpdateRemoteMcp(RemoteMcpUpdate::Enable(McpTransport::Local, false)),
                AppCommand::UpdateRemoteMcp(RemoteMcpUpdate::Permission(AgentPermission::Control)),
            ]
        ));

        data["funnelAllowed"] = json!(true);
        rt.update(|st, _| st.remote_mcp = Some(serde_json::from_value(data.clone()).unwrap()));
        rt.frame(0.5);
        click_key(&mut rt, "mcp-switch-funnel");
        assert!(matches!(rt.state.modal, ActiveModal::Confirm(_)));
        assert!(drain_commands(&rx).is_empty());
        click_key(&mut rt, "modal-confirm-cancel");
        assert!(drain_commands(&rx).is_empty());
        click_key(&mut rt, "mcp-switch-funnel");
        click_key(&mut rt, "modal-confirm-confirm");
        let commands = drain_commands(&rx);
        let [AppCommand::UpdateRemoteMcp(update)] = commands.as_slice() else {
            panic!("Funnel confirmation should send one scoped update");
        };
        assert_eq!(
            update.params(),
            json!({"funnelEnabled":true,"confirmFunnel":true})
        );

        data["tailnetState"] = json!("ready");
        data["funnelEnabled"] = json!(true);
        data["funnelState"] = json!("ready");
        data["funnelAllowed"] = json!(false);
        data["writeLeaseUntilMs"] = json!(i64::MAX);
        for lang in ["ZH_CN", "ZH_TW", "EN"] {
            rt.update(|st, _| {
                st.settings.language = lang.into();
                st.remote_mcp = Some(serde_json::from_value(data.clone()).unwrap());
            });
            rt.frame(0.5);
            let labels = rt.state.strings();
            let texts: Vec<_> = rt.elements().into_iter().filter_map(|e| e.text).collect();
            assert!(texts.contains(&labels.mcp_requests(1, 9)));
            assert!(texts.iter().any(|v| v == labels.mcp_revoke));
            assert_eq!(rt.state.settings.agent_control, Default::default());
            assert!(rt.capture_subtree_pixels("agent-remote-controls").is_ok());
        }
        click_key(&mut rt, "mcp-config-tailnet");
        click_key(&mut rt, "mcp-copy-funnel");
        click_key(&mut rt, "mcp-config-funnel");
        click_key(&mut rt, "mcp-rotate-path");
        click_key(&mut rt, "mcp-revoke");
        click_key(&mut rt, "mcp-switch-funnel");
        assert!(matches!(
            drain_commands(&rx).as_slice(),
            [
                AppCommand::CopyRemoteMcp("config-tailnet"),
                AppCommand::CopyRemoteMcp("funnel"),
                AppCommand::CopyRemoteMcp("config-funnel"),
                AppCommand::RotateRemoteMcp("path"),
                AppCommand::UpdateRemoteMcp(RemoteMcpUpdate::Lease(0)),
                AppCommand::UpdateRemoteMcp(RemoteMcpUpdate::Enable(McpTransport::Funnel, false)),
            ]
        ));
        assert_eq!(
            RemoteMcpUpdate::Lease(0).params(),
            json!({"permission":"readonly","leaseMinutes":0})
        );
        assert_eq!(
            RemoteMcpUpdate::Port(McpTransport::Tailnet, 10000).params(),
            json!({"tailnetPort":10000})
        );
    }

    #[test]
    fn headless_slice_b_telemetry_and_services_pages_interact_cleanly() {
        use hacbox_core_client::{
            ActiveConnection, AppTrafficRankItem, CloudRemoteMeta, CoreLogEntry,
            DomainTrafficRankItem, NodeTrafficTotals, ProxyConfig, ProxyProfile, TailscaleConfig,
            TailscalePeerStatus, TailscalePingResult, TailscaleStatusSnapshot,
            TrafficStatsResponse, TrafficTimeBucket,
        };
        use std::collections::BTreeMap;

        let (tx, rx) = mpsc::channel();
        let mut st = HacAppState::new(
            CommandBus::new(tx),
            LaunchOptions::default(),
            "0.3.0".into(),
            "C:\\Temp\\hacbox-test".into(),
        );
        st.profiles.push(ProxyProfile {
            id: 11,
            group_id: 1,
            name: "JP-Tokyo-01".into(),
            protocol: "VLESS".into(),
            config: ProxyConfig {
                protocol: "VLESS".into(),
                server: "jp.example.com".into(),
                server_port: 443,
                ..Default::default()
            },
            latency_ms: 42,
            ..Default::default()
        });
        let mut node_map = BTreeMap::new();
        node_map.insert(
            "11".into(),
            NodeTrafficTotals {
                tx_bytes: 1_500_000,
                rx_bytes: 9_200_000,
                ..Default::default()
            },
        );
        st.traffic_stats = TrafficStatsResponse {
            range: "day".into(),
            total_bytes: 12_000_000,
            proxy_up: 2_000_000,
            proxy_down: 8_000_000,
            direct_up: 500_000,
            direct_down: 1_500_000,
            buckets: vec![
                TrafficTimeBucket {
                    key: "01".into(),
                    label: "00:00".into(),
                    proxy_bytes: 6_000_000,
                    direct_bytes: 1_000_000,
                    total_bytes: 7_000_000,
                },
                TrafficTimeBucket {
                    key: "02".into(),
                    label: "12:00".into(),
                    proxy_bytes: 4_000_000,
                    direct_bytes: 1_000_000,
                    total_bytes: 5_000_000,
                },
            ],
            apps: vec![AppTrafficRankItem {
                app_id: "chrome.exe".into(),
                label: "Chrome".into(),
                proxy_up: 1_000_000,
                proxy_down: 5_000_000,
                direct_up: 100_000,
                direct_down: 200_000,
                total_bytes: 6_300_000,
                ..Default::default()
            }],
            domains: Some(vec![DomainTrafficRankItem {
                domain: "github.com".into(),
                proxy_up: 500_000,
                proxy_down: 3_000_000,
                direct_up: 0,
                direct_down: 0,
                total_bytes: 3_500_000,
            }]),
            nodes: Some(node_map),
        };

        st.connections = vec![
            ActiveConnection {
                id: "c-1".into(),
                network: "tcp".into(),
                domain: "github.com".into(),
                destination: "140.82.114.4:443".into(),
                outbound: "PROXY".into(),
                rule: "geosite-github".into(),
                process_name: "git.exe".into(),
                upload: 1024,
                download: 8192,
                ..Default::default()
            },
            ActiveConnection {
                id: "c-2".into(),
                network: "udp".into(),
                domain: "dns.alidns.com".into(),
                destination: "223.5.5.5:443".into(),
                outbound: "DIRECT".into(),
                rule: "geosite-cn".into(),
                process_name: "svchost.exe".into(),
                upload: 256,
                download: 512,
                ..Default::default()
            },
        ];

        st.logs.replace_all(vec![
            CoreLogEntry {
                id: 1,
                timestamp_ms: 1_700_000_001_000,
                level: 2,
                message: "dial tcp timeout".into(),
            },
            CoreLogEntry {
                id: 2,
                timestamp_ms: 1_700_000_002_000,
                level: 3,
                message: "dns cache miss".into(),
            },
            CoreLogEntry {
                id: 3,
                timestamp_ms: 1_700_000_003_000,
                level: 4,
                message: "sing-box started".into(),
            },
            CoreLogEntry {
                id: 4,
                timestamp_ms: 1_700_000_004_000,
                level: 5,
                message: "verbose trace".into(),
            },
        ]);

        st.status.state = CoreState::Running;
        st.settings.tailscale = Some(TailscaleConfig {
            enabled: true,
            hostname: Some("hacbox-win".into()),
            ..Default::default()
        });
        st.tailscale_status = TailscaleStatusSnapshot {
            running: true,
            endpoint_active: true,
            backend_state: "Running".into(),
            auth_url: None,
            network_name: Some("example.ts.net".into()),
            magic_dns_suffix: Some("tail1234.ts.net".into()),
            self_peer: Some(TailscalePeerStatus {
                stable_id: "self".into(),
                host_name: "hacbox-win".into(),
                tailscale_ips: vec!["100.64.0.1".into()],
                online: true,
                ..Default::default()
            }),
            peers: vec![TailscalePeerStatus {
                stable_id: "peer-1".into(),
                host_name: "tokyo-exit".into(),
                os: Some("linux".into()),
                tailscale_ips: vec!["100.64.0.9".into()],
                online: true,
                exit_node_option: true,
                ..Default::default()
            }],
            ..Default::default()
        };
        st.tailscale_pings.insert(
            "100.64.0.9".into(),
            TailscalePingResult {
                latency_ms: 28.4,
                is_direct: true,
                ..Default::default()
            },
        );

        st.settings.sync_provider = "WEBDAV".into();
        st.settings.webdav_url = "https://dav.example.com/HacBox".into();
        st.cloud_remote_meta = Some(CloudRemoteMeta {
            exists: true,
            encrypted: true,
            updated_at_ms: 1_700_000_000_000,
            device_name: "Workstation".into(),
            platform: "windows".into(),
            group_count: 2,
            profile_count: 14,
            rule_count: 8,
            size_bytes: 24_576,
            ..Default::default()
        });
        st.sync_tool_edits_from_settings(true);

        let env = Env {
            system_dark: true,
            scale: 1.0,
        };
        let mut rt = Runtime::new(st, view_shell, (1280.0, 960.0), env);

        // 1. Traffic Analytics: render 3 dimension tabs + ••• filter menu reset confirm
        rt.update(|st, _| st.navigate(NavPage::TrafficStats));
        rt.frame(0.0);
        for tab in 0..3 {
            rt.update(|st, _| st.tools.traffic_tab = tab);
            rt.frame(1.0 / 60.0);
        }
        click_key(&mut rt, "traffic-more-btn");
        click_key(&mut rt, "traffic-more-reset");
        assert!(matches!(rt.state.modal, app_state::ActiveModal::Confirm(_)));
        click_key(&mut rt, "modal-confirm-confirm");
        assert!(matches!(rt.state.modal, app_state::ActiveModal::None));
        let cmds = drain_commands(&rx);
        assert!(cmds.iter().any(|c| matches!(
            c,
            AppCommand::ResetTrafficStats {
                include_profiles: true
            }
        )));

        // 2. Connections: segmented filter + close single + close all
        rt.update(|st, _| st.navigate(NavPage::Connections));
        rt.frame(1.0 / 60.0);
        click_key(&mut rt, "conn-filter-seg-1");
        assert_eq!(rt.state.tools.conn_outbound_filter, 1);
        click_key(&mut rt, "conn-close-c-1");
        click_key(&mut rt, "conn-filter-seg-0");
        assert_eq!(rt.state.tools.conn_outbound_filter, 0);
        click_key(&mut rt, "conn-close-all");
        let cmds = drain_commands(&rx);
        assert!(
            cmds.iter()
                .any(|c| matches!(c, AppCommand::CloseConnection(id) if id == "c-1"))
        );
        assert!(
            cmds.iter()
                .any(|c| matches!(c, AppCommand::CloseAllConnections))
        );

        assert!(
            cmds.iter()
                .any(|c| matches!(c, AppCommand::ConnectionsVisibilityChanged(true)))
        );
        rt.update(|st, _| {
            st.settings.outbound_mode = "RULE".into();
            st.groups = vec![hacbox_core_client::ProxyGroup {
                id: 1,
                ..Default::default()
            }];
            st.connections[0].domain = "Demo.Github.IO.".into();
            st.connections[0].process_name.clear();
        });
        rt.frame(1.0 / 60.0);
        click_key(&mut rt, "conn-route-c-1");
        click_key(&mut rt, "modal-quick-route-save");
        let rule = drain_commands(&rx)
            .into_iter()
            .find_map(|cmd| match cmd {
                AppCommand::SaveRoutingRule(rule) => Some(rule),
                _ => None,
            })
            .unwrap();
        // Feed the exact rule/save body to the Go loopback regression when run together.
        if let Some(dir) = std::env::var_os("HACBOX_ROUTING_FIXTURES") {
            std::fs::write(
                std::path::PathBuf::from(dir).join("quick.json"),
                serde_json::to_vec(&rule).unwrap(),
            )
            .unwrap();
        }
        assert_eq!(rule.domains, "demo.github.io");
        assert!(rule.domain_suffixes.is_empty());
        assert_eq!(rule.outbound, "direct");
        assert_eq!(
            rule.quick_group_id,
            Some(rt.state.active_outbound_group_id())
        );
        assert!(
            matches!(&rt.state.modal, app_state::ActiveModal::QuickRoute(draft) if draft.saving)
        );
        rt.update(|st, _| st.finish_rule_save(&rule, Some("save failed")));
        assert!(
            matches!(&rt.state.modal, app_state::ActiveModal::QuickRoute(draft) if !draft.saving)
        );
        rt.frame(1.0 / 60.0);
        click_key(&mut rt, "modal-quick-route-save");
        rt.update(|st, _| st.finish_rule_save(&rule, None));
        assert!(matches!(rt.state.modal, app_state::ActiveModal::None));

        // 3. Logs: level segmented filter + non-destructive pause toggle + clear
        rt.update(|st, _| st.navigate(NavPage::Logs));
        assert!(rt.state.connections.is_empty());
        assert!(
            drain_commands(&rx)
                .iter()
                .any(|c| matches!(c, AppCommand::ConnectionsVisibilityChanged(false)))
        );
        rt.frame(1.0 / 60.0);
        click_key(&mut rt, "logs-level-seg-3");
        assert_eq!(rt.state.log_level_filter, Some(2));
        click_key(&mut rt, "logs-level-seg-2");
        assert_eq!(rt.state.log_level_filter, Some(3));
        click_key(&mut rt, "logs-level-seg-0");
        assert_eq!(rt.state.log_level_filter, None);
        click_key(&mut rt, "logs-pause-toggle");
        assert!(rt.state.tools.log_paused);
        assert_eq!(rt.state.tools.frozen_logs.len(), 4);
        click_key(&mut rt, "logs-clear");
        assert!(rt.state.logs.entries().is_empty());
        let cmds = drain_commands(&rx);
        assert!(cmds.iter().any(|c| matches!(c, AppCommand::ClearLogs)));

        // 4. Tailscale: Level-3 peer detail ping + prism_select exit node + settings tab save
        rt.update(|st, _| st.navigate(NavPage::Tailscale));
        rt.frame(1.0 / 60.0);
        click_key(&mut rt, "ts-peer-online-0");
        assert!(matches!(
            rt.state.modal,
            app_state::ActiveModal::TailscalePeerDetail(_)
        ));
        click_key(&mut rt, "modal-ts-peer-ping-row");
        click_key(&mut rt, "modal-ts-peer-close");
        click_key(&mut rt, "ts-exit-node-select");
        click_key(&mut rt, "ts-exit-node-select-opt-1");
        rt.update(|st, _| st.tools.ts_tab = 1);
        rt.frame(1.0 / 60.0);
        click_key(&mut rt, "ts-hostname-row");
        click_key(&mut rt, "modal-settings-text-save");
        let cmds = drain_commands(&rx);
        assert!(cmds.iter().any(
            |c| matches!(c, AppCommand::TailscalePing { peer_ip, .. } if peer_ip == "100.64.0.9")
        ));
        assert!(cmds.iter().any(|c| matches!(
            c,
            AppCommand::TailscaleSetExitNode { stable_id, .. } if stable_id == "peer-1"
        )));
        assert!(
            cmds.iter()
                .any(|c| matches!(c, AppCommand::SaveSettings { fields, .. } if fields.iter().any(|f| f == "tailscale")))
        );

        // 5. Cloud Sync: Level-3 WebDAV test + RestoreConfirm modal safety guard
        rt.update(|st, _| st.navigate(NavPage::CloudSync));
        rt.frame(1.0 / 60.0);
        click_key(&mut rt, "sync-configure-btn");
        assert!(matches!(
            rt.state.modal,
            app_state::ActiveModal::CloudSyncEditor(app_state::CloudSyncEditorKind::WebDav)
        ));
        let saved_url = rt.state.settings.webdav_url.clone();
        rt.update(|st, _| {
            st.tools
                .sync_url_edit
                .replace_text("https://dav.example".to_owned())
        });
        click_key(&mut rt, "modal-sync-test");
        assert_eq!(rt.state.settings.webdav_url, saved_url);
        click_key(&mut rt, "modal-sync-cancel");
        click_key(&mut rt, "sync-download");
        assert!(matches!(
            rt.state.modal,
            app_state::ActiveModal::CloudSyncEditor(app_state::CloudSyncEditorKind::RestoreConfirm)
        ));
        click_key(&mut rt, "modal-sync-rc-confirm");
        let cmds = drain_commands(&rx);
        assert!(
            cmds.iter().any(
                |c| matches!(c, AppCommand::CloudSyncTest{url,..} if url=="https://dav.example")
            )
        );
        assert!(
            cmds.iter()
                .any(|c| matches!(c, AppCommand::CloudSyncDownload { .. }))
        );
    }

    #[test]
    fn headless_slice_b_settings_updates_and_all_11_modals_work() {
        use crate::app_state::{
            ActiveModal, ChainEditorDraft, ConfirmDialogState, DashboardStyle, ImportDraft,
            NodeEditorDraft, OverridesDraft, PolicyGroupDraft, RoutingRuleDraft,
        };
        use hacbox_core_client::{CatalogRuleSet, RuleSetEntry, RuleSetsListResponse};
        use hacbox_platform::PlatformKind;
        use hacbox_updater::{DesktopReleaseInfo, DesktopUpdatePhase, ReleaseAssetInfo};

        let (tx, rx) = mpsc::channel();
        let mut st = HacAppState::new(
            CommandBus::new(tx),
            LaunchOptions::default(),
            "0.3.0".into(),
            "C:\\Temp\\hacbox-test".into(),
        );
        st.status = CoreStatus {
            state: CoreState::Running,
            active_native_port: Some(19090),
            native_dashboard_ready: Some(true),
            core_version: "0.3.0".into(),
            sing_box_version: "1.12.0".into(),
            ..Default::default()
        };
        st.update_state.has_update = true;
        st.update_state.phase = DesktopUpdatePhase::Ready;
        st.update_state.downloaded_bytes = 25_000_000;
        st.update_state.total_bytes = 25_000_000;
        st.update_state.sha256_verified = Some(true);
        st.update_state.release = Some(DesktopReleaseInfo {
            latest_tag: "v0.3.1".into(),
            latest_version: "0.3.1".into(),
            sing_box_version: "1.12.1".into(),
            published_at: "2026-12-20T00:00:00Z".into(),
            release_notes: "Pure-Rust Rune desktop release".into(),
            html_url: "https://github.com/hacrubin/HacBox/releases/tag/v0.3.1".into(),
            update_asset: Some(ReleaseAssetInfo {
                asset_id: "win32-x64-zip".into(),
                name: "HacBox-v0.3.1-win32-x64.zip".into(),
                size: 25_000_000,
                sha256: "abcdef".into(),
                ..Default::default()
            }),
            ..Default::default()
        });
        st.rule_sets = RuleSetsListResponse {
            entries: vec![RuleSetEntry {
                tag: "geosite-cn".into(),
                name: "China Sites".into(),
                ready: true,
                file_size_bytes: 512_000,
                ..Default::default()
            }],
            catalog: vec![CatalogRuleSet {
                tag: "geosite-openai".into(),
                name: "OpenAI".into(),
                category: "AI".into(),
            }],
        };

        let env = Env {
            system_dark: true,
            scale: 1.0,
        };
        let mut rt = Runtime::new(st, view_shell, (1280.0, 1200.0), env);

        // 1. Settings interactions (Appearance: OLED + palette; 3 OS privilege layouts)
        rt.update(|st, _| st.open_standalone_settings());
        rt.frame(0.0);
        click_key(&mut rt, "settings-oled-toggle");
        assert!(rt.state.settings.pure_black_dark);
        click_key(&mut rt, "settings-palette-3");
        assert_eq!(rt.state.settings.seed_color_index, 3);

        for plat in [
            PlatformKind::Windows,
            PlatformKind::Linux,
            PlatformKind::MacOS,
        ] {
            rt.update(|st, _| st.platform = plat);
            rt.frame(1.0 / 60.0);
        }
        let cmds = drain_commands(&rx);
        assert!(
            cmds.iter()
                .any(|c| matches!(c, AppCommand::SaveSettings { .. }))
        );

        // 2. Updates: render Ready, Downloading, Paused, Failed phases + Core tab & trigger ApplyUpdate
        rt.update(|st, _| st.navigate(NavPage::Updates));
        rt.frame(1.0 / 60.0);
        click_key(&mut rt, "updates-install-btn");
        rt.update(|st, _| st.update_state.phase = DesktopUpdatePhase::Downloading);
        rt.frame(1.0 / 60.0);
        click_key(&mut rt, "updates-pause-btn");
        rt.update(|st, _| st.update_state.phase = DesktopUpdatePhase::Paused);
        rt.frame(1.0 / 60.0);
        click_key(&mut rt, "updates-resume-btn");
        rt.update(|st, _| {
            st.update_state.phase = DesktopUpdatePhase::Failed;
            st.update_state.error = Some("checksum mismatch".into());
        });
        rt.frame(1.0 / 60.0);
        rt.update(|st, _| st.open_updates_tab(app_state::UpdateTab::Core));
        rt.frame(1.0 / 60.0);
        let cmds = drain_commands(&rx);
        assert!(cmds.iter().any(|c| matches!(c, AppCommand::ApplyUpdate)));
        assert!(cmds.iter().any(|c| matches!(c, AppCommand::PauseUpdate)));
        assert!(cmds.iter().any(|c| matches!(c, AppCommand::DownloadUpdate)));

        // 3. Exercise Wave B2 ActiveModal variants in headless Runtime (incl. prism_select z-order)
        // (1) NodeEditor + prism_select protocol picker (index 5 = HYSTERIA2)
        rt.update(|st, _| {
            st.open_node_editor(NodeEditorDraft {
                name: "HK-01".into(),
                protocol: "VLESS".into(),
                server: "hk.example.com".into(),
                server_port: "443".into(),
                ..Default::default()
            });
        });
        rt.frame(1.0 / 60.0);
        click_key(&mut rt, "modal-node-proto-select");
        click_key(&mut rt, "modal-node-proto-select-opt-5");
        click_key(&mut rt, "modal-node-save");
        assert!(matches!(rt.state.modal, ActiveModal::None));

        // (2) ChainEditor
        rt.update(|st, _| {
            st.open_chain_editor(ChainEditorDraft {
                name: "Relay".into(),
                hops: vec!["node:1".into(), "node:2".into()],
                ..Default::default()
            });
        });
        rt.frame(1.0 / 60.0);
        click_key(&mut rt, "modal-chain-save");
        assert!(matches!(rt.state.modal, ActiveModal::None));

        // (3) ImportDialog (Paste Import tab)
        rt.update(|st, _| {
            st.open_import_dialog(ImportDraft {
                text: "vless://uuid@example.com:443#Demo".into(),
                group_id: 1,
                initial_tab: Some(1),
                ..Default::default()
            });
        });
        rt.frame(1.0 / 60.0);
        click_key(&mut rt, "modal-import-submit");
        assert!(matches!(rt.state.modal, ActiveModal::None));

        // (4) OverridesEditor (structured summary + preview sub-view + save)
        rt.update(|st, _| {
            st.open_overrides_editor(OverridesDraft::from_raw_json(
                "{\"enabled\":true,\"prependRules\":[\"DOMAIN-SUFFIX,example.com,PROXY\"]}",
            ));
        });
        rt.frame(1.0 / 60.0);
        click_key(&mut rt, "modal-overrides-preview-btn");
        click_key(&mut rt, "modal-overrides-preview-back");
        click_key(&mut rt, "modal-overrides-save");
        assert!(matches!(rt.state.modal, ActiveModal::None));

        // (5) PolicyGroupEditor
        rt.update(|st, _| {
            st.open_policy_group_editor(PolicyGroupDraft {
                tag: "AutoBest".into(),
                group_type: "urltest".into(),
                include_all_nodes: true,
                ..Default::default()
            });
        });
        rt.frame(1.0 / 60.0);
        click_key(&mut rt, "modal-pg-save");
        assert!(matches!(rt.state.modal, ActiveModal::None));

        // (6) RoutingRuleEditor
        rt.update(|st, _| {
            st.open_routing_rule_editor(RoutingRuleDraft {
                name: "Proxy GitHub".into(),
                enabled: true,
                outbound: "PROXY".into(),
                domain_suffixes: ".github.com".into(),
                ..Default::default()
            });
        });
        rt.frame(1.0 / 60.0);
        click_key(&mut rt, "modal-rule-save");
        assert!(matches!(&rt.state.modal, ActiveModal::RoutingRuleEditor(draft) if draft.saving));
        rt.update(|st, _| st.finish_rule_save(&Default::default(), None));
        assert!(matches!(rt.state.modal, ActiveModal::None));

        // (7) RuleSetsDialog (unified 672pt sheet)
        rt.update(|st, _| st.open_rule_sets_dialog());
        rt.frame(1.0 / 60.0);
        click_key(&mut rt, "modal-rs-update-all");
        click_key(&mut rt, "modal-rs-toggle-add");
        click_key(&mut rt, "modal-rs-close");
        assert!(matches!(rt.state.modal, ActiveModal::None));

        // (8) 2-Step Onboarding
        rt.update(|st, _| st.open_onboarding());
        rt.frame(1.0 / 60.0);
        click_key(&mut rt, "onboarding-next");
        assert_eq!(rt.state.modal_edits.onboarding_step, 1);
        click_key(&mut rt, "onboarding-finish");
        assert!(matches!(rt.state.modal, ActiveModal::None));

        // (9) StartupUpdate (396pt centered sheet)
        rt.update(|st, _| st.modal = ActiveModal::StartupUpdate);
        rt.frame(1.0 / 60.0);
        click_key(&mut rt, "modal-startup-upd-skip");
        assert!(matches!(rt.state.modal, ActiveModal::None));

        // (10) QrImport (incl. Camera tab -> StartQrCameraScan & close -> StopQrCameraScan),
        //      RoutingProfilesManager, PerAppManualRule, QuickRoute, ConfigPreview, TrafficFilter
        rt.update(|st, _| st.open_qr_import(1));
        rt.frame(1.0 / 60.0);
        assert!(rt.find("modal-qr-pick-file").is_some());
        click_key(&mut rt, "modal-qr-tab-seg-1");
        assert!(rt.find("modal-qr-camera-viewport").is_some());
        rt.update(|st, _| st.close_modal());
        rt.frame(1.0 / 60.0);
        rt.update(|st, _| st.open_routing_profiles_manager());
        rt.frame(1.0 / 60.0);
        click_key(&mut rt, "modal-rp-close");
        rt.update(|st, _| st.open_per_app_manual_rule("tun"));
        rt.frame(1.0 / 60.0);
        click_key(&mut rt, "modal-per-app-cancel");
        rt.update(|st, _| {
            st.open_quick_route(app_state::QuickRouteDraft {
                process_name: "git.exe".into(),
                domain: "github.com".into(),
                mode_by_domain: false,
                outbound: "direct".into(),
                group_id: st.active_outbound_group_id(),
                saving: false,
            });
        });
        rt.frame(1.0 / 60.0);
        click_key(&mut rt, "modal-quick-route-save");
        rt.update(|st, _| st.open_config_preview());
        rt.frame(1.0 / 60.0);
        click_key(&mut rt, "modal-config-preview-close");
        rt.update(|st, _| st.open_traffic_filter());
        rt.frame(1.0 / 60.0);
        click_key(&mut rt, "modal-tf-apply");

        // (11) StylePicker (Image 2 2x2 wireframe modal)
        rt.update(|st, _| st.modal = ActiveModal::StylePicker);
        rt.frame(1.0 / 60.0);
        click_key(&mut rt, "modal-style-picker-focus");
        assert_eq!(rt.state.dashboard_style, DashboardStyle::Focus);
        assert!(matches!(rt.state.modal, ActiveModal::None));

        // (11) ModeGuide (Image 6 3-card intake guide + rerun onboarding + done)
        rt.update(|st, _| {
            st.modal = ActiveModal::ModeGuide;
            st.sync_modal_edits_from_active();
        });
        rt.frame(1.0 / 60.0);
        click_key(&mut rt, "mode-guide-rerun-onboarding");
        assert!(matches!(rt.state.modal, ActiveModal::Onboarding));
        rt.update(|st, _| st.modal = ActiveModal::ModeGuide);
        rt.frame(1.0 / 60.0);
        click_key(&mut rt, "modal-mode-guide-done");
        assert!(matches!(rt.state.modal, ActiveModal::None));

        // (12) Confirm
        rt.update(|st, _| {
            st.open_confirm(ConfirmDialogState {
                title: "Confirm?".into(),
                description: "Proceed".into(),
                confirm_label: "Yes".into(),
                destructive: false,
                on_confirm: AppCommand::ReloadCore,
            });
        });
        rt.frame(1.0 / 60.0);
        click_key(&mut rt, "modal-confirm-confirm");
        assert!(matches!(rt.state.modal, ActiveModal::None));

        let cmds = drain_commands(&rx);
        assert!(
            cmds.iter()
                .any(|c| matches!(c, AppCommand::SaveNode(p) if p.protocol == "HYSTERIA2"))
        );
        assert!(
            cmds.iter()
                .any(|c| matches!(c, AppCommand::SaveNode(p) if p.protocol == "CHAIN"))
        );
        assert!(
            cmds.iter()
                .any(|c| matches!(c, AppCommand::ImportLinks { .. }))
        );
        assert!(
            cmds.iter()
                .any(|c| matches!(c, AppCommand::PreviewConfig { .. }))
        );
        assert!(
            cmds.iter()
                .any(|c| matches!(c, AppCommand::SavePolicyGroup { .. }))
        );
        assert!(
            cmds.iter()
                .any(|c| matches!(c, AppCommand::SaveRoutingRule(_)))
        );
        assert!(
            cmds.iter()
                .any(|c| matches!(c, AppCommand::UpdateAllRuleSets))
        );
        assert!(
            cmds.iter()
                .any(|c| matches!(c, AppCommand::DismissUpdateVersion(v) if v == "0.3.1"))
        );
        assert!(cmds.iter().any(|c| matches!(
            c,
            AppCommand::SaveSettings { fields, .. } if fields.iter().any(|f| f == "dashboardStyle")
        )));
        assert!(cmds.iter().any(|c| matches!(c, AppCommand::ReloadCore)));
        assert!(
            cmds.iter()
                .any(|c| matches!(c, AppCommand::StartQrCameraScan { group_id: 1 }))
        );
        assert!(
            cmds.iter()
                .any(|c| matches!(c, AppCommand::StopQrCameraScan))
        );
    }

    #[test]
    fn wave5_shutdown_proxy_gate_version_and_silent_visibility_invariants() {
        // P0 #3 + P2: CORE detach and isolated --data-dir runs MUST NOT clear WinINet proxy.
        assert!(runtime::should_clear_proxy_on_shutdown(false, false));
        assert!(!runtime::should_clear_proxy_on_shutdown(true, false));
        assert!(!runtime::should_clear_proxy_on_shutdown(false, true));
        assert!(!runtime::should_clear_proxy_on_shutdown(true, true));
        // Windows Service delegates HKCU WinINet to GUI even when launched with `--data-dir`.
        assert!(runtime::should_manage_windows_sys_proxy(
            false,
            hacbox_core_client::CoreTransportMode::Stdio
        ));
        assert!(!runtime::should_manage_windows_sys_proxy(
            true,
            hacbox_core_client::CoreTransportMode::Stdio
        ));
        assert!(runtime::should_manage_windows_sys_proxy(
            true,
            hacbox_core_client::CoreTransportMode::Service
        ));

        // Responsive proxy grid column clamping & cycling without dead clicks on narrower widths.
        let mut grid_st = HacAppState::new(
            CommandBus::disconnected(),
            LaunchOptions::default(),
            "0.3.0.1".into(),
            String::new(),
        );
        // At stage width 720pt: avail = 664pt -> max_fit = 3 columns; default pref 4 clamps to 3.
        assert_eq!(HacAppState::max_fitting_proxy_grid_columns(720.0), 3);
        assert_eq!(grid_st.actual_proxy_grid_columns(720.0), 3);
        grid_st.cycle_proxy_grid_columns_for_max(3);
        assert_eq!(grid_st.actual_proxy_grid_columns(720.0), 1);
        grid_st.cycle_proxy_grid_columns_for_max(3);
        assert_eq!(grid_st.actual_proxy_grid_columns(720.0), 2);
        grid_st.cycle_proxy_grid_columns_for_max(3);
        assert_eq!(grid_st.actual_proxy_grid_columns(720.0), 3);

        // P1 #6: resolved_app_version falls back to CARGO_PKG_VERSION (or HACBOX_APP_VERSION)
        assert!(!resolved_app_version().is_empty());

        // P1 #8: silent launch initializes window_visible = false unless --show overrides it
        let silent_st = HacAppState::new(
            CommandBus::disconnected(),
            LaunchOptions::parse_args(["--start-minimized"]),
            "0.3.0.1".into(),
            String::new(),
        );
        assert!(!silent_st.window_visible);

        let mut show_override_st = HacAppState::new(
            CommandBus::disconnected(),
            LaunchOptions::parse_args(["--start-minimized", "--show"]),
            "0.3.0.1".into(),
            String::new(),
        );
        assert!(show_override_st.window_visible);

        // P2: dashboardStyle syncs from typed AppSettings on snapshot load
        let snap = StateSnapshot {
            snapshot_revision: Some(1),
            settings: hacbox_core_client::AppSettings {
                dashboard_style: "focus".into(),
                ..Default::default()
            },
            ..Default::default()
        };
        assert!(show_override_st.apply_snapshot(snap));
        assert_eq!(
            show_override_st.dashboard_style,
            crate::app_state::DashboardStyle::Focus
        );
        assert_eq!(show_override_st.settings.dashboard_style, "focus");
    }

    fn build_qa_showcase_state() -> HacAppState {
        use hacbox_core_client::{
            ActiveConnection, AppBundleInfo, AppTrafficRankItem, CoreLogEntry,
            DomainTrafficRankItem, EgressIpInfo, OutboundGroupSnapshot, ProxyConfig, ProxyGroup,
            ProxyProfile, RoutingRule, TailscaleConfig, TailscalePeerStatus, TailscalePingResult,
            TailscaleStatusSnapshot, TrafficStatsResponse, TrafficTimeBucket,
        };
        use hacbox_updater::{DesktopReleaseInfo, DesktopUpdatePhase};

        let mut st = HacAppState::new(
            CommandBus::disconnected(),
            LaunchOptions::default(),
            "0.3.0".into(),
            "C:\\Users\\demo\\AppData\\Roaming\\HacBox".into(),
        );
        st.core_connected = true;
        st.settings.language = "ZH_CN".into();
        st.settings.outbound_mode = "RULE".into();
        st.settings.system_proxy_enabled = true;
        st.settings.tun_enabled = false;
        st.settings.mixed_port = 7890;
        st.settings.selected_group_id = 2;
        st.settings.selected_profile_id = 201;
        st.settings.policy_groups_enabled = Some(false);
        st.proxy_group_filter = 1;
        st.settings.sync_provider = "WEBDAV".into();
        st.settings.tailscale = Some(TailscaleConfig {
            enabled: true,
            hostname: Some("hacbox-win".into()),
            ..Default::default()
        });
        let now_ms = std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .map(|d| d.as_millis() as i64)
            .unwrap_or(1_700_005_058_000);
        st.status = CoreStatus {
            state: CoreState::Running,
            active_profile_id: 201,
            active_profile_name: "JP Tokyo IEPL 01".into(),
            connected_since_ms: now_ms.saturating_sub(5_058_000),
            system_proxy_active: true,
            mixed_port: 7890,
            core_version: "0.3.0".into(),
            sing_box_version: "1.14.6".into(),
            ..Default::default()
        };
        st.stats = hacbox_core_client::CoreStatsSnapshot {
            running: true,
            uplink_total: 420_000_000,
            downlink_total: 3_850_000_000,
            proxy_uplink_total: 310_000_000,
            proxy_downlink_total: 2_950_000_000,
            direct_uplink_total: 110_000_000,
            direct_downlink_total: 900_000_000,
            uplink_rate: 1_240_000,
            downlink_rate: 18_400_000,
            active_connections: 34,
            memory_bytes: 48 * 1024 * 1024,
            ..Default::default()
        };
        st.live_stats.publish(&st.stats);
        st.egress_ip = Some(EgressIpInfo {
            ip: "203.0.113.42".into(),
            country_code: "JP".into(),
            country: "Japan".into(),
            city: "Tokyo".into(),
            org: "Equinix Japan".into(),
            asn: "AS15169".into(),
            ip_type: "hosting".into(),
            quality: "good".into(),
            is_proxy_or_vpn: true,
            source: "ipapi.is".into(),
            ..Default::default()
        });
        for i in 0..48 {
            let wave = ((i as f64) * 0.35).sin() * 0.5 + 0.5;
            st.traffic_history.push(TrafficTick {
                up_bytes_per_sec: 420_000.0 + wave * 1_100_000.0,
                down_bytes_per_sec: 4_500_000.0 + wave * 16_000_000.0,
                ..Default::default()
            });
        }
        st.groups = vec![
            ProxyGroup {
                id: 1,
                name: "Prism Cloud Global".into(),
                group_type: "SUBSCRIPTION".into(),
                subscription_url: Some("https://sub.example.com/prism".into()),
                auto_update: true,
                auto_update_interval_hr: 24,
                upload_bytes: 85_000_000_000,
                download_bytes: 340_000_000_000,
                total_bytes: 1_000_000_000_000,
                expire_ms: 1_820_000_000_000,
                ..Default::default()
            },
            ProxyGroup {
                id: 2,
                name: "Self-Hosted".into(),
                group_type: "LOCAL".into(),
                auto_update: false,
                total_bytes: 0,
                ..Default::default()
            },
            ProxyGroup {
                id: 3,
                name: "Self-Hosted Backup".into(),
                group_type: "SUBSCRIPTION".into(),
                subscription_url: Some("https://sub.example.com/backup".into()),
                auto_update: false,
                total_bytes: 500_000_000_000,
                download_bytes: 62_000_000_000,
                ..Default::default()
            },
        ];
        let mk_node =
            |id: i64, group_id: i64, name: &str, proto: &str, host: &str, port: u16, ms: i64| {
                ProxyProfile {
                    id,
                    group_id,
                    name: name.into(),
                    protocol: proto.into(),
                    config: ProxyConfig {
                        protocol: proto.into(),
                        server: host.into(),
                        server_port: port,
                        ..Default::default()
                    },
                    latency_ms: ms,
                    order_index: id,
                    ..Default::default()
                }
            };
        st.profiles = vec![
            mk_node(
                101,
                1,
                "AR 阿根廷 01",
                "SHADOWSOCKS",
                "ar01.example.com",
                8388,
                1083,
            ),
            mk_node(
                102,
                1,
                "AU 澳大利亚 01",
                "SHADOWSOCKS",
                "au01.example.com",
                8388,
                368,
            ),
            mk_node(
                103,
                1,
                "CA 加拿大 01",
                "VLESS",
                "ca01.example.com",
                443,
                214,
            ),
            mk_node(
                104,
                1,
                "DE 法兰克福 01",
                "VMESS",
                "de01.example.com",
                443,
                392,
            ),
            mk_node(
                105,
                1,
                "FR 巴黎高速 01",
                "TROJAN",
                "fr01.example.com",
                443,
                412,
            ),
            mk_node(
                106,
                1,
                "GB 伦敦直连 01",
                "SHADOWSOCKS",
                "gb01.example.com",
                8388,
                235,
            ),
            mk_node(
                107,
                1,
                "HK 香港 IEPL 01",
                "HYSTERIA2",
                "hk01.example.com",
                8443,
                28,
            ),
            mk_node(
                108,
                1,
                "HK 香港 BGP 02",
                "VLESS",
                "hk02.example.com",
                443,
                42,
            ),
            mk_node(
                109,
                1,
                "JP 东京 IEPL 01",
                "VLESS",
                "jp01.example.com",
                443,
                56,
            ),
            mk_node(
                110,
                1,
                "KR 首尔直连 01",
                "ANYTLS",
                "kr01.example.com",
                443,
                84,
            ),
            mk_node(
                111,
                1,
                "NL 阿姆斯特丹 01",
                "VMESS",
                "nl01.example.com",
                443,
                940,
            ),
            mk_node(
                112,
                1,
                "SG 新加坡 01",
                "TROJAN",
                "sg01.example.com",
                443,
                68,
            ),
            mk_node(
                113,
                1,
                "TW 台北原生 01",
                "WIREGUARD",
                "tw01.example.com",
                51820,
                -1,
            ),
            mk_node(
                114,
                1,
                "US 圣何塞 01",
                "VLESS",
                "us01.example.com",
                443,
                148,
            ),
            mk_node(
                201,
                2,
                "JP Tokyo IEPL 01",
                "VLESS",
                "jp01.example.com",
                443,
                42,
            ),
            mk_node(
                202,
                2,
                "HK Victoria Home 02",
                "HYSTERIA2",
                "hk02.example.com",
                8443,
                24,
            ),
            mk_node(
                301,
                3,
                "SG Backup Relay 01",
                "TROJAN",
                "bk-sg.example.com",
                443,
                79,
            ),
        ];
        st.policy_groups = vec![hacbox_core_client::PolicyGroup {
            id: 1,
            tag: "Proxy".into(),
            group_type: "selector".into(),
            include_all_nodes: true,
            ..Default::default()
        }];
        st.set_runtime_groups(vec![OutboundGroupSnapshot {
            tag: "Proxy".into(),
            group_type: "selector".into(),
            selected: "JP Tokyo IEPL 01".into(),
            resolved: "JP Tokyo IEPL 01".into(),
            delay_ms: 42,
            selectable: true,
            all: vec![
                "JP Tokyo IEPL 01".into(),
                "HK Victoria BGP 02".into(),
                "SG Marina Bay 03".into(),
                "US San Jose 04".into(),
            ],
            ..Default::default()
        }]);
        st.rules = vec![
            RoutingRule {
                id: 1,
                name: "Private & LAN Direct".into(),
                enabled: true,
                outbound: "DIRECT".into(),
                ip_cidrs: "10.0.0.0/8,192.168.0.0/16".into(),
                ..Default::default()
            },
            RoutingRule {
                id: 2,
                name: "OpenAI & Claude".into(),
                enabled: true,
                outbound: "PROXY".into(),
                rule_sets: "geosite-openai,geosite-anthropic".into(),
                ..Default::default()
            },
        ];
        let synthetic_png_icon = "data:image/png;base64,iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mNk+M9QDwADhgGAWjR9awAAAABJRU5ErkJggg==";
        st.app_bundles = vec![
            AppBundleInfo {
                id: "chrome".into(),
                name: "Google Chrome".into(),
                category: "browser".into(),
                installed: true,
                enabled: true,
                process_hints: vec!["chrome.exe".into()],
                detected_paths: vec![r"C:\Program Files\Google\Chrome\Application".into()],
                ..Default::default()
            },
            AppBundleInfo {
                id: "vscode".into(),
                name: "VS Code".into(),
                category: "dev".into(),
                installed: true,
                enabled: true,
                process_hints: vec!["Code.exe".into()],
                detected_paths: vec![r"C:\Apps\VSCode".into()],
                ..Default::default()
            },
            AppBundleInfo {
                id: "git".into(),
                name: "Git CLI".into(),
                category: "cli".into(),
                installed: true,
                enabled: false,
                supports_sync: true,
                sync_active: true,
                sync_target: Some("http://127.0.0.1:7890".into()),
                process_hints: vec![
                    "git.exe".into(),
                    "ssh.exe".into(),
                    "git-remote-https.exe".into(),
                ],
                detected_paths: vec![r"C:\Program Files\Git".into()],
                ..Default::default()
            },
            AppBundleInfo {
                id: "telegram".into(),
                name: "Telegram".into(),
                category: "chat".into(),
                installed: true,
                enabled: true,
                process_hints: vec!["Telegram.exe".into()],
                detected_paths: vec![r"C:\Apps\Telegram".into()],
                ..Default::default()
            },
        ];
        st.installed_apps = vec![
            hacbox_core_client::InstalledAppInfo {
                id: "app-chrome".into(),
                name: "Google Chrome".into(),
                exec_path: r"C:\Apps\Chrome\chrome.exe".into(),
                install_dir: r"C:\Apps\Chrome".into(),
                icon_data: Some(synthetic_png_icon.into()),
                ..Default::default()
            },
            hacbox_core_client::InstalledAppInfo {
                id: "app-vscode".into(),
                name: "VS Code".into(),
                exec_path: r"C:\Apps\VSCode\Code.exe".into(),
                install_dir: r"C:\Apps\VSCode".into(),
                icon_data: Some(synthetic_png_icon.into()),
                ..Default::default()
            },
            hacbox_core_client::InstalledAppInfo {
                id: "app-git".into(),
                name: "Git".into(),
                exec_path: r"C:\Program Files\Git\cmd\git.exe".into(),
                install_dir: r"C:\Program Files\Git".into(),
                icon_data: Some(synthetic_png_icon.into()),
                ..Default::default()
            },
            hacbox_core_client::InstalledAppInfo {
                id: "app-tg".into(),
                name: "Telegram Desktop".into(),
                exec_path: r"C:\Apps\Telegram\Telegram.exe".into(),
                install_dir: r"C:\Apps\Telegram".into(),
                icon_data: Some(synthetic_png_icon.into()),
                ..Default::default()
            },
            hacbox_core_client::InstalledAppInfo {
                id: "app-discord".into(),
                name: "Discord".into(),
                exec_path: r"C:\Apps\Discord\Discord.exe".into(),
                install_dir: r"C:\Apps\Discord".into(),
                icon_data: None,
                ..Default::default()
            },
            hacbox_core_client::InstalledAppInfo {
                id: "app-terminal".into(),
                name: "Windows Terminal".into(),
                exec_path: r"C:\Apps\Terminal\wt.exe".into(),
                install_dir: r"C:\Apps\Terminal".into(),
                icon_data: Some(synthetic_png_icon.into()),
                ..Default::default()
            },
        ];
        st.running_processes = vec![
            hacbox_core_client::RunningProcessInfo {
                pid: 4120,
                name: "chrome.exe".into(),
                exec_path: r"C:\Apps\Chrome\chrome.exe".into(),
                icon_data: Some(synthetic_png_icon.into()),
                ..Default::default()
            },
            hacbox_core_client::RunningProcessInfo {
                pid: 8832,
                name: "Code.exe".into(),
                exec_path: r"C:\Apps\VSCode\Code.exe".into(),
                icon_data: Some(synthetic_png_icon.into()),
                ..Default::default()
            },
        ];
        st.traffic_stats = TrafficStatsResponse {
            range: "day".into(),
            total_bytes: 4_270_000_000,
            proxy_up: 310_000_000,
            proxy_down: 2_950_000_000,
            direct_up: 110_000_000,
            direct_down: 900_000_000,
            buckets: vec![
                TrafficTimeBucket {
                    key: "00".into(),
                    label: "00:00".into(),
                    proxy_bytes: 540_000_000,
                    direct_bytes: 180_000_000,
                    total_bytes: 720_000_000,
                },
                TrafficTimeBucket {
                    key: "06".into(),
                    label: "06:00".into(),
                    proxy_bytes: 820_000_000,
                    direct_bytes: 290_000_000,
                    total_bytes: 1_110_000_000,
                },
                TrafficTimeBucket {
                    key: "12".into(),
                    label: "12:00".into(),
                    proxy_bytes: 1_100_000_000,
                    direct_bytes: 340_000_000,
                    total_bytes: 1_440_000_000,
                },
                TrafficTimeBucket {
                    key: "18".into(),
                    label: "18:00".into(),
                    proxy_bytes: 800_000_000,
                    direct_bytes: 200_000_000,
                    total_bytes: 1_000_000_000,
                },
            ],
            apps: vec![AppTrafficRankItem {
                app_id: "chrome.exe".into(),
                label: "Google Chrome".into(),
                proxy_up: 120_000_000,
                proxy_down: 1_650_000_000,
                total_bytes: 1_770_000_000,
                ..Default::default()
            }],
            domains: Some(vec![DomainTrafficRankItem {
                domain: "github.com".into(),
                proxy_up: 45_000_000,
                proxy_down: 680_000_000,
                direct_up: 0,
                direct_down: 0,
                total_bytes: 725_000_000,
            }]),
            nodes: None,
        };
        st.connections = vec![
            ActiveConnection {
                id: "c1".into(),
                network: "tcp".into(),
                domain: "api.github.com".into(),
                destination: "140.82.114.6:443".into(),
                outbound: "JP Tokyo IEPL 01".into(),
                rule: "geosite-github".into(),
                process_name: "Code.exe".into(),
                upload: 245_000,
                download: 3_480_000,
                ..Default::default()
            },
            ActiveConnection {
                id: "c2".into(),
                network: "udp".into(),
                domain: "dns.alidns.com".into(),
                destination: "223.5.5.5:443".into(),
                outbound: "DIRECT".into(),
                rule: "geosite-cn".into(),
                process_name: "chrome.exe".into(),
                upload: 12_400,
                download: 38_200,
                ..Default::default()
            },
        ];
        st.logs.replace_all(vec![
            CoreLogEntry {
                id: 1,
                timestamp_ms: 1_700_000_001_000,
                level: 4,
                message: "inbound/mixed[mixed-in]: tcp connection accepted 127.0.0.1:7890".into(),
            },
            CoreLogEntry {
                id: 2,
                timestamp_ms: 1_700_000_002_000,
                level: 3,
                message: "dns: fallback query timed out, retrying via direct-dns".into(),
            },
        ]);
        st.tailscale_status = TailscaleStatusSnapshot {
            running: true,
            endpoint_active: true,
            backend_state: "Running".into(),
            network_name: Some("hacbox.ts.net".into()),
            magic_dns_suffix: Some("tail9012.ts.net".into()),
            self_peer: Some(TailscalePeerStatus {
                stable_id: "self".into(),
                host_name: "hacbox-win".into(),
                tailscale_ips: vec!["100.64.0.1".into()],
                online: true,
                ..Default::default()
            }),
            peers: vec![TailscalePeerStatus {
                stable_id: "p1".into(),
                host_name: "tokyo-relay".into(),
                os: Some("linux".into()),
                tailscale_ips: vec!["100.64.0.9".into()],
                online: true,
                exit_node_option: true,
                ..Default::default()
            }],
            ..Default::default()
        };
        st.tailscale_pings.insert(
            "100.64.0.9".into(),
            TailscalePingResult {
                latency_ms: 14.6,
                is_direct: true,
                ..Default::default()
            },
        );
        st.update_state.has_update = true;
        st.update_state.phase = DesktopUpdatePhase::Idle;
        st.update_state.release = Some(DesktopReleaseInfo {
            latest_tag: "v0.3.1".into(),
            latest_version: "0.3.1".into(),
            sing_box_version: "1.14.6".into(),
            published_at: "2026-12-20T00:00:00Z".into(),
            release_notes: "## 更新内容\n- 1. **修复后台异常耗电与发热**：修复后台及息屏运行期间高频保活导致的资源占用问题，确保切换 `sing-box 1.14.6` 内核与规则集时稳定可靠。\n- 2. 新增 **纯 CPU 摄像头二维码扫描** 与 `PrismTextField` 全局圆角表单组件。".into(),
            html_url: "https://github.com/hacrubin/HacBox/releases/tag/v0.3.1".into(),
            ..Default::default()
        });
        st.sync_tool_edits_from_settings(true);
        st
    }

    fn capture_shell_png(
        state: HacAppState,
        is_dark: bool,
        size: (f32, f32),
        out_path: Option<&std::path::Path>,
    ) -> Vec<u8> {
        let mut rt = Runtime::new(state, view_shell, size, Env::new(is_dark, 1.0));
        rt.set_renderer_kind(RendererKind::Cpu);
        rt.set_render_tier(Some(RenderTier::SoftwareCpu));
        rt.frame(0.0);
        if out_path.is_some() {
            // Allow background Windows CJK font fallback (Microsoft YaHei) to settle for QA PNGs.
            std::thread::sleep(std::time::Duration::from_millis(60));
        }
        rt.frame(0.05);
        // Capture `kit-root` (from `rune_kit::root(shell, layer)`) so overlays (modals, toasts,
        // popovers) are included alongside the Prism shell!
        let pixels = rt.capture_subtree_pixels("kit-root").expect(
            "CpuFirst::Only capture_subtree_pixels(\"kit-root\") MUST succeed without NeedsGpu",
        );
        let png = pixels.to_png().expect("PNG encode must succeed");
        assert!(
            png.len() > 1024 && &png[..8] == b"\x89PNG\r\n\x1a\n",
            "captured PNG must have valid header and payload"
        );
        if let Some(path) = out_path {
            if let Some(parent) = path.parent() {
                std::fs::create_dir_all(parent).expect("create screenshot output dir");
            }
            std::fs::write(path, &png).expect("write QA screenshot PNG");
        }
        png
    }

    #[test]
    fn macos_network_settings_and_approval_render_without_a_signed_host() {
        use crate::app_state::{DashboardStyle, OnboardingPreset};

        // Render the signed-package UI with test data, without registering
        // a service or requesting system permission on the runner.
        let dump = std::env::var_os("HACBOX_DUMP_SHOTS_DIR").map(std::path::PathBuf::from);
        for (screen, language, size) in [
            ("network", "ZH_CN", (1180.0, 760.0)),
            ("network-settings", "ZH_CN", (1180.0, 1350.0)),
            ("network-repair", "ZH_CN", (1024.0, 1350.0)),
            ("network-preset", "ZH_CN", (1024.0, 720.0)),
            ("network-authorize", "EN", (960.0, 700.0)),
            ("network-guide", "ZH_TW", (1024.0, 760.0)),
        ] {
            let mut state = build_qa_showcase_state();
            state.platform = hacbox_platform::PlatformKind::MacOS;
            state.settings.language = language.into();
            state.data_dir = "/Users/demo/Library/Application Support/HacBox".into();
            state.settings.win_bridge_enabled = false;
            state.dashboard_style = DashboardStyle::Landmark;
            state.privilege = hacbox_core_client::PrivilegeStatus {
                platform: "darwin".into(),
                tun_supported: true,
                win_bridge_supported: Some(true),
                ..Default::default()
            };
            state.navigate(NavPage::Dashboard);
            match screen {
                "network-settings" => state.open_standalone_settings(),
                "network-repair" => {
                    state.privilege.service_installed = true;
                    state.status.tun_active = false;
                    state.status.system_proxy_active = false;
                    state.open_standalone_settings();
                }
                "network-preset" => {
                    state.open_onboarding();
                    state.modal_edits.onboarding_step = 1;
                    state.modal_edits.onboarding_preset = OnboardingPreset::SysAndBridge;
                }
                "network-authorize" => state.open_privilege_prompt(true),
                "network-guide" => state.open_mode_guide(),
                _ => (),
            }
            let dest = dump.as_ref().map(|d| d.join(format!("macos-{screen}.png")));
            capture_shell_png(state, screen == "network-authorize", size, dest.as_deref());
        }
    }

    #[test]
    fn headless_prism_cpu_png_screenshot_gate() {
        use crate::app_state::DashboardStyle;

        #[derive(Clone, Copy)]
        enum OverlayShot {
            None,
            StylePicker,
            ModeGuide,
            ImportDialog,
            ProxiesMoreMenu,
            QrImport,
            QrCamera,
            NodeEditor,
            ChainEditor,
            OverridesEditor,
            RuleSets,
            Onboarding,
            StartupUpdate,
            StandaloneSettings,
            ProxiesTesting,
            WinBridgeHover,
            WinBridgeInstalled,
        }

        let dump_dir = std::env::var_os("HACBOX_DUMP_SHOTS_DIR").map(std::path::PathBuf::from);
        let size = (1280.0, 800.0);

        // Always verify core representative pages + Light/Dark modals + Popover menu as an automated CpuFirst::Only gate.
        let mut shots: Vec<(&str, bool, NavPage, Option<DashboardStyle>, OverlayShot)> = vec![
            (
                "dashboard-landmark-light.png",
                false,
                NavPage::Dashboard,
                Some(DashboardStyle::Landmark),
                OverlayShot::None,
            ),
            (
                "dashboard-landmark-dark.png",
                true,
                NavPage::Dashboard,
                Some(DashboardStyle::Landmark),
                OverlayShot::None,
            ),
            (
                "modal-style-picker-light.png",
                false,
                NavPage::Dashboard,
                Some(DashboardStyle::Landmark),
                OverlayShot::StylePicker,
            ),
            (
                "modal-mode-guide-light.png",
                false,
                NavPage::Dashboard,
                Some(DashboardStyle::Landmark),
                OverlayShot::ModeGuide,
            ),
            (
                "modal-mode-guide-dark.png",
                true,
                NavPage::Dashboard,
                Some(DashboardStyle::Landmark),
                OverlayShot::ModeGuide,
            ),
            (
                "modal-import-light.png",
                false,
                NavPage::Proxies,
                None,
                OverlayShot::ImportDialog,
            ),
            (
                "proxies-light.png",
                false,
                NavPage::Proxies,
                None,
                OverlayShot::None,
            ),
            (
                "proxies-menu-light.png",
                false,
                NavPage::Proxies,
                None,
                OverlayShot::ProxiesMoreMenu,
            ),
            (
                "proxies-testing-light.png",
                false,
                NavPage::Proxies,
                None,
                OverlayShot::ProxiesTesting,
            ),
            (
                "tools-winbridge-hover-light.png",
                false,
                NavPage::WinBridge,
                None,
                OverlayShot::WinBridgeHover,
            ),
            (
                "tools-winbridge-installed-light.png",
                false,
                NavPage::WinBridge,
                None,
                OverlayShot::WinBridgeInstalled,
            ),
            (
                "modal-node-editor-light.png",
                false,
                NavPage::Proxies,
                None,
                OverlayShot::NodeEditor,
            ),
            (
                "proxies-dark.png",
                true,
                NavPage::Proxies,
                None,
                OverlayShot::None,
            ),
            (
                "tools-traffic-dark.png",
                true,
                NavPage::TrafficStats,
                None,
                OverlayShot::None,
            ),
            (
                "settings-light.png",
                false,
                NavPage::Settings,
                None,
                OverlayShot::StandaloneSettings,
            ),
            (
                "settings-dark.png",
                true,
                NavPage::Settings,
                None,
                OverlayShot::StandaloneSettings,
            ),
        ];

        // When HACBOX_DUMP_SHOTS_DIR is set (visual QA), render ALL 4 Dashboard styles + Tools Split + Wave B2 modals!
        if dump_dir.is_some() {
            shots.extend([
                (
                    "dashboard-classic-light.png",
                    false,
                    NavPage::Dashboard,
                    Some(DashboardStyle::Classic),
                    OverlayShot::None,
                ),
                (
                    "dashboard-focus-light.png",
                    false,
                    NavPage::Dashboard,
                    Some(DashboardStyle::Focus),
                    OverlayShot::None,
                ),
                (
                    "dashboard-compact-light.png",
                    false,
                    NavPage::Dashboard,
                    Some(DashboardStyle::Compact),
                    OverlayShot::None,
                ),
                (
                    "dashboard-classic-dark.png",
                    true,
                    NavPage::Dashboard,
                    Some(DashboardStyle::Classic),
                    OverlayShot::None,
                ),
                (
                    "dashboard-focus-dark.png",
                    true,
                    NavPage::Dashboard,
                    Some(DashboardStyle::Focus),
                    OverlayShot::None,
                ),
                (
                    "dashboard-compact-dark.png",
                    true,
                    NavPage::Dashboard,
                    Some(DashboardStyle::Compact),
                    OverlayShot::None,
                ),
                (
                    "policy-groups-dark.png",
                    true,
                    NavPage::PolicyGroups,
                    None,
                    OverlayShot::None,
                ),
                (
                    "tools-settings-split-light.png",
                    false,
                    NavPage::Settings,
                    None,
                    OverlayShot::None,
                ),
                (
                    "profiles-light.png",
                    false,
                    NavPage::Profiles,
                    None,
                    OverlayShot::None,
                ),
                (
                    "profiles-dark.png",
                    true,
                    NavPage::Profiles,
                    None,
                    OverlayShot::None,
                ),
                (
                    "tools-traffic-light.png",
                    false,
                    NavPage::TrafficStats,
                    None,
                    OverlayShot::None,
                ),
                (
                    "tools-routing-dark.png",
                    true,
                    NavPage::Routing,
                    None,
                    OverlayShot::None,
                ),
                (
                    "tools-app-proxy-dark.png",
                    true,
                    NavPage::AppProxy,
                    None,
                    OverlayShot::None,
                ),
                (
                    "tools-connections-dark.png",
                    true,
                    NavPage::Connections,
                    None,
                    OverlayShot::None,
                ),
                (
                    "tools-logs-dark.png",
                    true,
                    NavPage::Logs,
                    None,
                    OverlayShot::None,
                ),
                (
                    "tools-tailscale-dark.png",
                    true,
                    NavPage::Tailscale,
                    None,
                    OverlayShot::None,
                ),
                (
                    "tools-cloud-sync-dark.png",
                    true,
                    NavPage::CloudSync,
                    None,
                    OverlayShot::None,
                ),
                (
                    "tools-updates-light.png",
                    false,
                    NavPage::Updates,
                    None,
                    OverlayShot::None,
                ),
                (
                    "tools-updates-dark.png",
                    true,
                    NavPage::Updates,
                    None,
                    OverlayShot::None,
                ),
                (
                    "tools-winbridge-dark.png",
                    true,
                    NavPage::WinBridge,
                    None,
                    OverlayShot::None,
                ),
                (
                    "modal-qr-import-light.png",
                    false,
                    NavPage::Proxies,
                    None,
                    OverlayShot::QrImport,
                ),
                (
                    "modal-qr-camera-light.png",
                    false,
                    NavPage::Proxies,
                    None,
                    OverlayShot::QrCamera,
                ),
                (
                    "modal-node-editor-dark.png",
                    true,
                    NavPage::Proxies,
                    None,
                    OverlayShot::NodeEditor,
                ),
                (
                    "modal-chain-light.png",
                    false,
                    NavPage::Proxies,
                    None,
                    OverlayShot::ChainEditor,
                ),
                (
                    "modal-overrides-light.png",
                    false,
                    NavPage::Routing,
                    None,
                    OverlayShot::OverridesEditor,
                ),
                (
                    "modal-rulesets-light.png",
                    false,
                    NavPage::Routing,
                    None,
                    OverlayShot::RuleSets,
                ),
                (
                    "modal-onboarding-light.png",
                    false,
                    NavPage::Dashboard,
                    Some(DashboardStyle::Landmark),
                    OverlayShot::Onboarding,
                ),
                (
                    "modal-startup-update-light.png",
                    false,
                    NavPage::Dashboard,
                    Some(DashboardStyle::Landmark),
                    OverlayShot::StartupUpdate,
                ),
            ]);
        }

        let mut dash_light_png: Option<Vec<u8>> = None;
        let mut dash_dark_png: Option<Vec<u8>> = None;
        let mut style_picker_light_png: Option<Vec<u8>> = None;
        let mut mode_guide_light_png: Option<Vec<u8>> = None;
        let mut modal_dark_png: Option<Vec<u8>> = None;
        let mut proxies_light_png: Option<Vec<u8>> = None;
        let mut proxies_menu_light_png: Option<Vec<u8>> = None;

        for (file, is_dark, page, dash_style, overlay_shot) in shots {
            let mut st = build_qa_showcase_state();
            st.settings.theme_mode = if is_dark {
                "DARK".into()
            } else {
                "LIGHT".into()
            };
            if page == NavPage::PolicyGroups {
                st.settings.policy_groups_enabled = Some(true);
            }
            if matches!(overlay_shot, OverlayShot::StandaloneSettings) {
                st.open_standalone_settings();
            } else {
                st.navigate(page);
            }
            if let Some(style) = dash_style {
                st.dashboard_style = style;
                st.settings.dashboard_style = style.as_code().to_string();
            }
            match overlay_shot {
                OverlayShot::None | OverlayShot::StandaloneSettings => {}
                OverlayShot::StylePicker => {
                    st.open_style_picker();
                }
                OverlayShot::ModeGuide => {
                    st.open_mode_guide();
                }
                OverlayShot::ImportDialog => {
                    st.open_import_dialog(ImportDraft {
                        group_id: 1,
                        ..Default::default()
                    });
                }
                OverlayShot::ProxiesMoreMenu => {
                    st.active_popover = Some("titlebar-proxies-more".into());
                }
                OverlayShot::QrImport => {
                    st.open_qr_import(1);
                }
                OverlayShot::QrCamera => {
                    st.open_qr_import(1);
                    if let ActiveModal::QrImport(ref mut d) = st.modal {
                        d.tab = 1;
                        d.camera_phase = app_state::QrCameraPhase::Opening;
                    }
                }
                OverlayShot::NodeEditor => {
                    st.open_node_editor(NodeEditorDraft {
                        group_id: 1,
                        name: "[香港] IEPL 01".into(),
                        protocol: "VLESS".into(),
                        server: "hk.example.com".into(),
                        server_port: "443".into(),
                        flow: "xtls-rprx-vision".into(),
                        ..Default::default()
                    });
                }
                OverlayShot::ChainEditor => {
                    st.open_chain_editor(ChainEditorDraft {
                        group_id: 1,
                        name: "HK → JP".into(),
                        hops: vec!["node:1".into(), "node:2".into()],
                        ..Default::default()
                    });
                }
                OverlayShot::OverridesEditor => {
                    st.open_overrides_editor(OverridesDraft::from_raw_json(
                        "{\"enabled\":true,\"prependRules\":[\"DOMAIN-SUFFIX,openai.com,PROXY\"]}",
                    ));
                }
                OverlayShot::RuleSets => {
                    st.open_rule_sets_dialog();
                }
                OverlayShot::Onboarding => {
                    st.open_onboarding();
                }
                OverlayShot::StartupUpdate => {
                    st.modal = ActiveModal::StartupUpdate;
                }
                OverlayShot::ProxiesTesting => {
                    st.testing_profile_ids.insert(101);
                    st.testing_profile_ids.insert(107);
                }
                OverlayShot::WinBridgeHover => {
                    st.hovered_bundle_id = Some("git".into());
                }
                OverlayShot::WinBridgeInstalled => {
                    st.app_proxy_tab = 1;
                }
            }
            let out = dump_dir.as_ref().map(|d| d.join(file));
            let png = capture_shell_png(st, is_dark, size, out.as_deref());
            match file {
                "dashboard-landmark-light.png" => dash_light_png = Some(png),
                "dashboard-landmark-dark.png" => dash_dark_png = Some(png),
                "modal-style-picker-light.png" => style_picker_light_png = Some(png),
                "modal-mode-guide-light.png" => mode_guide_light_png = Some(png),
                "modal-mode-guide-dark.png" => modal_dark_png = Some(png),
                "proxies-light.png" => proxies_light_png = Some(png),
                "proxies-menu-light.png" => proxies_menu_light_png = Some(png),
                _ => {}
            }
        }

        // Also verify narrow 740×800 pushed Tools detail, fullscreen 1600×900 Landmark Dark,
        // and single-card Profiles Dark width parity (Point 4 & Point 8!)
        if let Some(ref d) = dump_dir {
            let mut narrow_st = build_qa_showcase_state();
            narrow_st.settings.theme_mode = "LIGHT".into();
            narrow_st.navigate(NavPage::Connections);
            narrow_st.tools_narrow_pushed = true;
            let out = d.join("tools-narrow-pushed-light.png");
            let _ = capture_shell_png(narrow_st, false, (740.0, 800.0), Some(&out));

            let mut wide_st = build_qa_showcase_state();
            wide_st.settings.theme_mode = "DARK".into();
            wide_st.dashboard_style = DashboardStyle::Landmark;
            wide_st.navigate(NavPage::Dashboard);
            let out = d.join("dashboard-landmark-wide-dark.png");
            let _ = capture_shell_png(wide_st, true, (1600.0, 900.0), Some(&out));

            let mut single_prof = build_qa_showcase_state();
            single_prof.settings.theme_mode = "DARK".into();
            single_prof.groups.truncate(1);
            if let Some(g) = single_prof.groups.first_mut() {
                g.total_bytes = 0;
                g.upload_bytes = 0;
                g.download_bytes = 0;
            }
            single_prof.navigate(NavPage::Profiles);
            let out = d.join("profiles-single-dark.png");
            let _ = capture_shell_png(single_prof, true, (1600.0, 900.0), Some(&out));
        }

        // Regression guard: modal & popover overlays MUST visibly render in `kit-root` captures!
        let base_light = dash_light_png.expect("dashboard-landmark-light.png captured");
        assert_ne!(
            base_light,
            style_picker_light_png.expect("modal-style-picker-light.png captured"),
            "modal-style-picker-light.png must visibly differ from dashboard-landmark-light.png"
        );
        assert_ne!(
            base_light,
            mode_guide_light_png.expect("modal-mode-guide-light.png captured"),
            "modal-mode-guide-light.png must visibly differ from dashboard-landmark-light.png"
        );
        let base_dark = dash_dark_png.expect("dashboard-landmark-dark.png captured");
        let with_modal = modal_dark_png.expect("modal-mode-guide-dark.png captured");
        assert_ne!(
            base_dark, with_modal,
            "modal-mode-guide-dark.png must visibly differ from dashboard-landmark-dark.png"
        );
        assert_ne!(
            proxies_light_png.expect("proxies-light.png captured"),
            proxies_menu_light_png.expect("proxies-menu-light.png captured"),
            "proxies-menu-light.png must visibly differ from proxies-light.png"
        );
    }

    #[test]
    fn new_policy_saves_in_active_subscription_with_scoped_sources_and_refs() {
        use hacbox_core_client::PolicyGroup;

        let (tx, rx) = mpsc::channel();
        let mut state = build_qa_showcase_state();
        state.bus = CommandBus::new(tx);
        state.settings.policy_groups_enabled = Some(true);
        state.navigate(NavPage::PolicyGroups);
        let gid = state.active_outbound_group_id();
        state
            .groups
            .iter_mut()
            .find(|g| g.id == gid)
            .unwrap()
            .import_mode = Some("FULL_CONFIG".into());
        state.policy_groups = vec![
            PolicyGroup {
                id: 1,
                tag: "Pool".into(),
                origin_group_id: Some(gid),
                ..Default::default()
            },
            PolicyGroup {
                id: 2,
                tag: "Pool".into(),
                ..Default::default()
            },
        ];
        let mut rt = Runtime::new(state, view_shell, (1280.0, 1000.0), Env::new(false, 1.0));
        rt.enable_key_warnings();
        rt.frame(0.0);
        click_key(&mut rt, "titlebar-proxies-add-menu");
        click_key(&mut rt, "proxies-add-policy");
        rt.update(|s, _| s.modal_edits.pg_tag.text = "Extra".into());
        rt.frame(0.05);
        // P1-02: empty manual group must refuse saving until at least one member/outbound is selected.
        assert!(rt.find("modal-pg-manual-empty-hint").is_some());
        let _ = drain_commands(&rx);
        click_key(&mut rt, "modal-pg-save");
        assert!(
            !drain_commands(&rx)
                .iter()
                .any(|cmd| matches!(cmd, AppCommand::SavePolicyGroup { .. })),
            "empty manual policy group must not dispatch SavePolicyGroup"
        );
        assert!(matches!(rt.state.modal, ActiveModal::PolicyGroupEditor(_)));
        let shows_foreign_group = rt.find("modal-pg-ref-grp-2").is_some();
        click_key(&mut rt, "modal-pg-ref-grp-1");
        click_key(&mut rt, "modal-pg-save");
        let saved = drain_commands(&rx)
            .into_iter()
            .find_map(|cmd| match cmd {
                AppCommand::SavePolicyGroup { group, rule_edits } => {
                    assert!(rule_edits.is_empty());
                    Some(group)
                }
                _ => None,
            })
            .unwrap();
        assert!(saved.source_group_ids.is_empty());
        assert!(!saved.include_all_nodes);
        assert_eq!(saved.origin_group_id, Some(gid));
        assert_eq!(saved.member_refs, ["pg:Pool"]);
        assert!(!shows_foreign_group);
        assert_eq!(
            PolicyGroupDraft::from_policy_group(&saved, &[]).node_source,
            "manual"
        );
        // Switching an untouched new group to urltest auto-selects dynamic subscription scope,
        // and once the user explicitly toggles a subscription chip, switching to fallback preserves it (P1-03).
        click_key(&mut rt, "titlebar-proxies-add-menu");
        click_key(&mut rt, "proxies-add-policy");
        click_key(&mut rt, "modal-pg-type-seg-1");
        let other_gid = rt
            .state
            .groups
            .iter()
            .find(|g| g.id != gid)
            .map(|g| g.id)
            .unwrap();
        click_key(&mut rt, &format!("modal-pg-src-grp-{other_gid}"));
        click_key(&mut rt, &format!("modal-pg-src-grp-{gid}"));
        click_key(&mut rt, "modal-pg-type-seg-2");
        rt.update(|s, _| s.modal_edits.pg_tag.text = "FallbackOther".into());
        rt.frame(0.05);
        click_key(&mut rt, "modal-pg-save");
        let saved_auto = drain_commands(&rx)
            .into_iter()
            .find_map(|cmd| match cmd {
                AppCommand::SavePolicyGroup { group, .. } => Some(group),
                _ => None,
            })
            .unwrap();
        assert!(saved_auto.include_all_nodes);
        assert_eq!(saved_auto.group_type, "fallback");
        assert_eq!(saved_auto.source_group_ids, [other_gid]);
        assert!(rt.key_warnings().unwrap().is_empty());
    }

    #[test]
    fn policy_rule_changes_travel_with_the_save_and_stay_in_scope() {
        use hacbox_core_client::{PolicyGroup, RoutingRule};

        let (tx, rx) = mpsc::channel();
        let mut state = build_qa_showcase_state();
        state.bus = CommandBus::new(tx);
        let gid = state.active_outbound_group_id();
        let group = PolicyGroup {
            id: 1,
            tag: "Pool".into(),
            origin_group_id: Some(gid),
            member_refs: vec!["DIRECT".into()],
            ..Default::default()
        };
        state.policy_groups = vec![group.clone()];
        state.rules = vec![
            RoutingRule {
                id: 1,
                outbound: "pg:Pool".into(),
                origin_group_id: Some(gid),
                ..Default::default()
            },
            RoutingRule {
                id: 2,
                outbound: "Pool".into(),
                ..Default::default()
            },
            RoutingRule {
                id: 3,
                outbound: "PROXY".into(),
                origin_group_id: Some(gid),
                ..Default::default()
            },
        ];
        let mut draft = PolicyGroupDraft::from_policy_group(&group, &state.rules);
        assert_eq!(draft.bound_rule_ids, [1]);
        draft.bound_rule_ids = vec![3];
        state.open_policy_group_editor(draft);
        let mut rt = Runtime::new(state, view_shell, (1280.0, 1000.0), Env::new(false, 1.0));
        rt.frame(0.0);
        click_key(&mut rt, "modal-pg-save");
        let commands = drain_commands(&rx);
        assert!(
            !commands
                .iter()
                .any(|cmd| matches!(cmd, AppCommand::SaveRoutingRule(_)))
        );
        assert!(commands.iter().any(|cmd| matches!(cmd,
            AppCommand::SavePolicyGroup { rule_edits, .. }
            if rule_edits.iter().map(|e| (e.id, e.expected_outbound.as_str(), e.bind)).collect::<Vec<_>>()
                == [(1, "pg:Pool", false), (3, "PROXY", true)]
        )));
    }

    #[test]
    fn group_file_menus_dispatch_scoped_commands() {
        let (tx, rx) = mpsc::channel();
        let mut state = build_qa_showcase_state();
        state.bus = CommandBus::new(tx);
        state.settings.policy_groups_enabled = Some(false);
        state.navigate(NavPage::Proxies);
        let gid = state.effective_proxy_group_id();
        let group = state.groups.iter_mut().find(|g| g.id == gid).unwrap();
        group.name = "Test: Config".into();
        group.import_mode = Some("FULL_CONFIG".into());
        let mut rt = Runtime::new(state, view_shell, (1280.0, 1000.0), Env::new(false, 1.0));
        rt.enable_key_warnings();
        rt.frame(0.0);
        click_key(&mut rt, "titlebar-proxies-add-menu");
        for k in [
            "proxies-add-node",
            "proxies-add-chain",
            "proxies-add-qr",
            "proxies-add-clipboard",
        ] {
            assert!(rt.find(k).is_some(), "{k}");
        }
        assert!(rt.find("proxies-add-policy").is_none());
        rt.capture_subtree_pixels("kit-root").expect("CPU add menu");
        click_key(&mut rt, "proxies-add-file");
        let (_, opts) = rt.file_dialog().unwrap();
        assert_eq!(
            opts.filters[0].1,
            ["txt", "yaml", "yml", "json", "conf", "ovpn"]
        );
        assert!(!opts.add_to_recent);
        rt.resolve_file_dialog(Some("example.yaml".into())).unwrap();
        rt.frame(0.05);
        assert!(drain_commands(&rx).iter().any(|cmd|matches!(cmd,AppCommand::ImportGroupFile{target_group_id,import_mode:"NODES_ONLY",..} if *target_group_id==gid)));
        click_key(&mut rt, "titlebar-proxies-more");
        assert!(rt.find("proxies-more-export").is_some());
        click_key(&mut rt, "proxies-more-txt");
        assert_eq!(
            rt.file_dialog().unwrap().1.file_name.as_deref(),
            Some("Test_ Config.txt")
        );
        rt.resolve_file_dialog(Some("nodes.txt".into())).unwrap();
        rt.frame(0.05);
        assert!(drain_commands(&rx).iter().any(|cmd|matches!(cmd,AppCommand::ExportGroupFile{group_id,format:"txt",include_policies:false,..} if *group_id==gid)));
        click_key(&mut rt, "titlebar-proxies-more");
        click_key(&mut rt, "proxies-more-yaml");
        rt.resolve_file_dialog(Some("nodes.yaml".into())).unwrap();
        rt.frame(0.05);
        assert!(drain_commands(&rx).iter().any(|cmd|matches!(cmd,AppCommand::ExportGroupFile{group_id,format:"yaml",include_policies:false,..} if *group_id==gid)));
        rt.update(|s, _| {
            s.settings.policy_groups_enabled = Some(true);
            s.navigate(NavPage::PolicyGroups);
        });
        rt.frame(0.05);
        assert!(rt.find("titlebar-proxies-grid-cols").is_none());
        click_key(&mut rt, "titlebar-proxies-add-menu");
        assert!(rt.find("proxies-add-policy").is_some());
        click_key(&mut rt, "proxies-add-file");
        rt.resolve_file_dialog(Some("policy.yaml".into())).unwrap();
        rt.frame(0.05);
        assert!(drain_commands(&rx).iter().any(|cmd| matches!(
            cmd,
            AppCommand::ImportGroupFile {
                target_group_id: 0,
                import_mode: "FULL_CONFIG",
                ..
            }
        )));
        click_key(&mut rt, "titlebar-proxies-more");
        assert!(rt.find("proxies-more-strip-emoji").is_some());
        click_key(&mut rt, "proxies-more-yaml");
        rt.resolve_file_dialog(Some("config.yaml".into())).unwrap();
        rt.frame(0.05);
        assert!(drain_commands(&rx).iter().any(|cmd| matches!(
            cmd,
            AppCommand::ExportGroupFile {
                format: "yaml",
                include_policies: true,
                ..
            }
        )));
        rt.update(|s, _| s.navigate(NavPage::Profiles));
        rt.frame(0.05);
        for (tab, key) in [
            "profiles-add-link",
            "profiles-add-paste",
            "profiles-add-local",
        ]
        .into_iter()
        .enumerate()
        {
            click_key(&mut rt, "titlebar-profiles-add-menu");
            assert!(rt.find("profiles-add-qr").is_some());
            click_key(&mut rt, key);
            assert!(matches!(rt.state.modal, ActiveModal::ImportDialog(_)));
            assert_eq!(rt.state.modal_edits.import_tab, tab);
            rt.update(|s, _| s.close_modal());
            rt.frame(0.1);
        }
        click_key(&mut rt, "titlebar-profiles-add-menu");
        rt.capture_subtree_pixels("kit-root")
            .expect("CPU profile menu");
        click_key(&mut rt, "profiles-add-file");
        rt.resolve_file_dialog(Some("config.YML".into())).unwrap();
        rt.frame(0.05);
        assert!(drain_commands(&rx).iter().any(|cmd| matches!(
            cmd,
            AppCommand::ImportGroupFile {
                target_group_id: 0,
                import_mode: "FULL_CONFIG",
                ..
            }
        )));
        click_key(&mut rt, &format!("prof-more-{gid}"));
        assert!(rt.find(&format!("prof-menu-file-{gid}")).is_some());
        assert!(rt.find(&format!("prof-menu-txt-{gid}")).is_some());
        click_key(&mut rt, &format!("prof-menu-yaml-{gid}"));
        rt.resolve_file_dialog(Some("configuration.yaml".into()))
            .unwrap();
        rt.frame(0.05);
        assert!(drain_commands(&rx).iter().any(|cmd|matches!(cmd,AppCommand::ExportGroupFile{group_id,format:"yaml",include_policies:true,..} if *group_id==gid)));
        rt.update(|s, _| {
            s.groups.clear();
            s.profiles.clear();
            s.settings.policy_groups_enabled = Some(false);
        });
        rt.frame(0.05);
        assert!(rt.find("titlebar-profiles-refresh-all").is_none());
        assert!(rt.find("titlebar-profiles-overrides").is_none());
        click_key(&mut rt, "profiles-empty-add");
        click_key(&mut rt, "profiles-add-file");
        rt.resolve_file_dialog(None).unwrap();
        rt.frame(0.05);
        assert!(
            !drain_commands(&rx)
                .iter()
                .any(|cmd| matches!(cmd, AppCommand::ImportGroupFile { .. }))
        );
        assert!(
            rt.key_warnings().unwrap().is_empty(),
            "{:?}",
            rt.key_warnings()
        );
    }

    #[test]
    fn headless_proxies_titlebar_popovers_and_settings_proxy_mode_work() {
        let (tx, rx) = mpsc::channel();
        let mut st = build_qa_showcase_state();
        st.bus = CommandBus::new(tx);
        st.policy_groups.clear();
        st.settings.policy_groups_enabled = Some(false);
        st.navigate(NavPage::Proxies);

        let mut rt = Runtime::new(st, view_shell, (1280.0, 1400.0), Env::new(false, 1.0));
        rt.frame(0.0);

        for key in [
            "titlebar-proxies-add-menu",
            "titlebar-proxies-grid-cols",
            "titlebar-proxies-more",
            "titlebar-proxies-test-all",
        ] {
            assert!(
                rt.find(key).is_some(),
                "expected Proxies TitleBar control '{key}' to be laid out"
            );
        }

        // 2. Column cycle button cycles 4 -> 1 -> 2 -> 3 -> 4 and persists proxyGridColumns
        assert_eq!(rt.state.effective_proxy_grid_columns(), 4);
        click_key(&mut rt, "titlebar-proxies-grid-cols");
        assert_eq!(rt.state.proxy_grid_columns, 1);
        click_key(&mut rt, "titlebar-proxies-grid-cols");
        assert_eq!(rt.state.proxy_grid_columns, 2);

        // 3. More popover menu opens, Escape dismisses it, and menu item dispatches & closes
        click_key(&mut rt, "titlebar-proxies-more");
        assert_eq!(
            rt.state.active_popover.as_deref(),
            Some("titlebar-proxies-more")
        );
        rt.frame(1.0 / 60.0);
        assert!(rt.find("proxies-more-clear").is_some());
        rt.key(KeyEvent::from(Key::Escape));
        rt.frame(1.0 / 60.0);
        assert!(rt.state.active_popover.is_none());

        click_key(&mut rt, "titlebar-proxies-more");
        rt.frame(1.0 / 60.0);
        click_key(&mut rt, "proxies-more-clear");
        assert!(rt.state.active_popover.is_none());

        // 4. Settings: Proxy Mode segmented control switches to Policy Mode (seeding default template)
        //    and localized IPv6 segmented control updates IPv6 mode cleanly.
        rt.update(|s, _| s.open_standalone_settings());
        rt.frame(1.0 / 60.0);
        click_key(&mut rt, "settings-proxy-mode-seg-1");
        assert_eq!(rt.state.settings.policy_groups_enabled, Some(true));

        click_key(&mut rt, "settings-ipv6-seg-2");
        assert_eq!(rt.state.settings.ipv6_mode, "PREFER");

        rt.update(|s, _| s.navigate(NavPage::Profiles));
        rt.frame(1.0 / 60.0);
        for key in [
            "titlebar-profiles-refresh-all",
            "titlebar-profiles-overrides",
            "titlebar-profiles-add-menu",
        ] {
            assert!(
                rt.find(key).is_some(),
                "expected Profiles TitleBar control '{key}' to be laid out"
            );
        }
        click_key(&mut rt, "titlebar-profiles-add-menu");
        rt.frame(0.05);
        click_key(&mut rt, "profiles-add-clipboard");
        assert!(
            matches!(rt.state.modal, ActiveModal::None),
            "Clipboard import button must import directly without opening ImportDialog"
        );
        assert_eq!(rt.state.sidebar_mode, SidebarMode::Expanded);
        rt.key(KeyEvent::from(Key::Command('b')));
        rt.frame(1.0 / 60.0);
        assert_eq!(rt.state.sidebar_mode, SidebarMode::Collapsed);

        let cmds = drain_commands(&rx);
        assert!(cmds.iter().any(|c| matches!(
            c,
            AppCommand::SaveSettings { fields, .. } if fields.iter().any(|f| f == "proxyGridColumns")
        )));
        assert!(
            cmds.iter()
                .any(|c| matches!(c, AppCommand::ClearLatencies(1)))
        );
        assert!(
            cmds.iter()
                .any(|c| matches!(c, AppCommand::ApplyDefaultPolicyGroups { .. }))
        );
        assert!(cmds.iter().any(|c| matches!(
            c,
            AppCommand::SaveSettings { fields, .. } if fields.iter().any(|f| f == "ipv6Mode")
        )));
    }

    #[test]
    fn headless_eleven_point_slice_b_gates() {
        let (tx, rx) = mpsc::channel();
        let mut st = build_qa_showcase_state();
        st.bus = CommandBus::new(tx);
        st.settings.policy_groups_enabled = Some(false);
        st.navigate(NavPage::Proxies);

        let mut rt = Runtime::new(st, view_shell, (1280.0, 900.0), Env::new(false, 1.0));
        rt.frame(0.0);

        // Point 1: Clicking `并发测速` keeps `titlebar-proxies-test-all` (never swaps to red cancel)
        // and synchronously populates `testing_profile_ids` for frame-1 ring spinners.
        click_key(&mut rt, "titlebar-proxies-test-all");
        assert!(
            !rt.state.testing_profile_ids.is_empty(),
            "clicking Test All must synchronously populate testing_profile_ids"
        );
        assert!(
            rt.find("titlebar-proxies-test-all").is_some(),
            "Test All button must keep its Primary pill key while testing"
        );
        assert!(
            rt.find("titlebar-proxies-cancel-tests").is_none(),
            "Test All button must never swap into a red Danger cancel button"
        );

        // Point 7: Clicking UpdatePage emblem increments bounce generation cleanly with 0 NeedsGpu.
        rt.update(|s, _| s.navigate(NavPage::Updates));
        rt.frame(1.0 / 60.0);
        let gen0 = rt.state.updates_emblem_bounce_gen;
        click_key(&mut rt, "hacbox-emblem-hero-btn");
        assert_eq!(rt.state.updates_emblem_bounce_gen, gen0 + 1);
        assert!(
            rt.capture_subtree_pixels("kit-root").is_ok(),
            "UpdatePage with animated squircles + rune::rich notes must stay CpuFirst::Only"
        );

        // Point 8: TrafficStats collapsed rank rows expand/collapse on click cleanly with 0 NeedsGpu.
        rt.update(|s, _| s.navigate(NavPage::TrafficStats));
        rt.frame(1.0 / 60.0);
        assert!(rt.state.tools.traffic_expanded_key.is_none());
        click_key(&mut rt, "traffic-rank-row-0");
        assert!(rt.state.tools.traffic_expanded_key.is_some());
        click_key(&mut rt, "traffic-rank-row-0");
        assert!(rt.state.tools.traffic_expanded_key.is_none());

        // Point 10: NodeEditor modal with unified prism_modal_form_group stays CpuFirst::Only.
        rt.update(|s, _| {
            s.open_node_editor(NodeEditorDraft {
                group_id: 1,
                name: "HK-01 · IEPL".into(),
                protocol: "VLESS".into(),
                server: "hk.example.com".into(),
                server_port: "443".into(),
                ..Default::default()
            });
        });
        rt.frame(1.0 / 60.0);
        assert!(rt.find("modal-node-editor-body-scroll").is_some());
        assert!(rt.capture_subtree_pixels("kit-root").is_ok());

        let cmds = drain_commands(&rx);
        assert!(
            cmds.iter()
                .any(|c| matches!(c, AppCommand::TestAllNodes(_)))
        );
    }

    #[test]
    fn launch_options_parses_renderer_override() {
        let gpu = LaunchOptions::parse_args(["hacbox", "--renderer", "gpu"]);
        assert_eq!(gpu.renderer_override, Some(renderer::RendererMode::Gpu));

        let cpu = LaunchOptions::parse_args(["hacbox", "--renderer=CPU"]);
        assert_eq!(cpu.renderer_override, Some(renderer::RendererMode::Cpu));

        let last_wins =
            LaunchOptions::parse_args(["hacbox", "--renderer", "cpu", "--renderer=auto"]);
        assert_eq!(
            last_wins.renderer_override,
            Some(renderer::RendererMode::Auto)
        );

        let ignored = LaunchOptions::parse_args(["hacbox", "--renderer", "vulkan"]);
        assert_eq!(ignored.renderer_override, None);
    }

    #[test]
    fn launch_options_relaunch_after_overrides_start_minimized() {
        let normal_autostart =
            LaunchOptions::parse_args_with_relaunch(["--start-minimized"], false);
        assert!(normal_autostart.start_minimized);
        assert!(!normal_autostart.force_show);

        let relaunched_min = LaunchOptions::parse_args_with_relaunch(["--start-minimized"], true);
        assert!(relaunched_min.start_minimized);
        assert!(relaunched_min.force_show);

        let relaunched_silent = LaunchOptions::parse_args_with_relaunch(["--silent"], true);
        assert!(relaunched_silent.start_minimized);
        assert!(relaunched_silent.force_show);
    }

    #[test]
    fn headless_settings_renderer_engine_controls_and_relaunch() {
        let (tx, rx) = mpsc::channel();
        let mut st = build_qa_showcase_state();
        st.bus = CommandBus::new(tx);
        st.saved_renderer = renderer::RendererMode::Auto;
        st.launch_renderer = renderer::RendererMode::Auto;
        st.renderer_override = None;
        st.renderer_recovered_notice = false;
        st.open_standalone_settings();

        let mut rt = Runtime::new(st, view_shell, (1280.0, 1200.0), Env::new(false, 1.0));
        // Explicitly exercise CPU Frame 1 / CPU-only renderer path (0 NeedsGpu).
        rt.set_renderer_kind(RendererKind::Cpu);
        rt.set_render_tier(Some(RenderTier::SoftwareCpu));
        rt.frame(0.0);

        assert!(rt.find("settings-renderer-row").is_some());
        assert!(rt.find("settings-renderer-seg").is_some());
        assert!(rt.find("settings-renderer-restart").is_none());
        assert!(
            rt.capture_subtree_pixels("kit-root").is_ok(),
            "Settings renderer controls must stay 0 NeedsGpu on CPU frames"
        );

        // Also exercise hardware GPU handover telemetry path.
        rt.set_renderer_kind(RendererKind::Gpu);
        rt.set_render_tier(Some(RenderTier::HardwareGpu));
        rt.frame(1.0 / 60.0);
        assert!(rt.find("settings-renderer-row").is_some());
        rt.set_renderer_kind(RendererKind::Cpu);
        rt.frame(1.0 / 60.0);

        // Selecting GPU saves preference and reveals the Restart Now CTA.
        click_key(&mut rt, "settings-renderer-seg-1");
        assert_eq!(rt.state.saved_renderer, renderer::RendererMode::Gpu);
        // Settle Rune's mount/layout spring before clicking the newly revealed restart bar.
        for _ in 0..30 {
            rt.frame(1.0 / 60.0);
        }
        assert!(rt.find("settings-renderer-restart").is_some());

        // Clicking Restart Now dispatches AppCommand::RelaunchApp.
        click_key(&mut rt, "settings-renderer-restart");
        let cmds = drain_commands(&rx);
        assert!(cmds.iter().any(|c| matches!(c, AppCommand::RelaunchApp)));

        // External CLI/env override suppresses the restart prompt while preserving status.
        rt.update(|s, _| {
            s.renderer_override = Some(renderer::RendererOverride::Flag(
                renderer::RendererMode::Cpu,
            ));
        });
        rt.frame(1.0 / 60.0);
        assert!(rt.find("settings-renderer-restart").is_none());

        // Crash recovery notice renders cleanly and clears when user switches away from GPU.
        rt.update(|s, _| {
            s.renderer_override = None;
            s.renderer_recovered_notice = true;
        });
        rt.frame(1.0 / 60.0);
        assert!(rt.find("settings-renderer-recovered").is_some());
        assert!(rt.capture_subtree_pixels("kit-root").is_ok());

        click_key(&mut rt, "settings-renderer-seg-2");
        assert_eq!(rt.state.saved_renderer, renderer::RendererMode::Cpu);
        assert!(!rt.state.renderer_recovered_notice);
        assert!(rt.find("settings-renderer-recovered").is_none());
    }

    #[test]
    fn track2_update_page_cpu_is_idle_quiet_and_dashboard_instances_bounded() {
        use crate::app_state::DashboardStyle;
        use hacbox_updater::{DesktopReleaseInfo, DesktopUpdatePhase};
        use rune::render::cpu_boot::{CpuPainter, Scene, Target};

        let mut st = build_qa_showcase_state();
        let mut notes = String::from("## What's New in v0.4.0\n\n");
        for i in 1..=26 {
            notes.push_str(&format!(
                "- **Release item #{i:02}**: Faster pure-CPU rendering and scroll reuse.\n"
            ));
        }
        st.update_state.phase = DesktopUpdatePhase::Idle;
        st.update_state.has_update = true;
        st.update_state.release = Some(DesktopReleaseInfo {
            latest_tag: "v0.4.0".into(),
            latest_version: "0.4.0".into(),
            sing_box_version: "1.14.6".into(),
            release_notes: notes,
            html_url: "https://github.com/hacrubin/HacBox/releases/tag/v0.4.0".into(),
            ..Default::default()
        });
        st.navigate(NavPage::Updates);

        let mut rt = Runtime::new(st, view_shell, (1280.0, 800.0), Env::new(false, 1.0));
        rt.set_renderer_kind(RendererKind::Cpu);
        rt.set_render_tier(Some(RenderTier::SoftwareCpu));
        let mut painter = CpuPainter::new(2);
        let mut buf = vec![0u8; 1280 * 800 * 4];

        let paint_one =
            |rt: &mut Runtime<HacAppState>, painter: &mut CpuPainter, buf: &mut [u8]| {
                if rt.text.atlas.has_pending_fills() {
                    let _ = painter.fill_masks(&mut rt.text.atlas);
                }
                let spatial = rt.spatial_nodes();
                let mut scene = Scene::new(
                    &rt.instances,
                    &rt.text.atlas,
                    &rt.images,
                    (1280, 800),
                    rt.clear_color(),
                )
                .lcd(rt.text.atlas.lcd)
                .srgb_blend(rt.srgb_blend())
                .fade_stops(rt.fade_stops())
                .backdrop_filters(rt.backdrop_filters())
                .effect_backdrops(rt.effect_backdrops())
                .font_smoothing(rt.font_smoothing());
                if !spatial.is_empty() {
                    scene = scene.spatial_nodes(spatial);
                }
                painter
                    .paint(&scene, &mut Target::new(buf, 1280, 800))
                    .expect("UpdatePage CPU must have 0 NeedsGpu")
            };

        // Initial render + settle any mount transitions.
        rt.frame(0.0);
        let _ = paint_one(&mut rt, &mut painter, &mut buf);
        for _ in 0..8 {
            rt.frame(1.0 / 24.0);
            let _ = paint_one(&mut rt, &mut painter, &mut buf);
        }
        assert!(
            rt.find("updates-cpu-hero-backdrop").is_some(),
            "CPU UpdatePage must host static hero wash inside scroll content"
        );

        // Idle check: 12 consecutive frames at rest MUST produce 0 dirty tiles (no 24fps loop burn!).
        let mut idle_dirty = 0usize;
        for _ in 0..12 {
            rt.frame(1.0 / 24.0);
            let p = paint_one(&mut rt, &mut painter, &mut buf);
            idle_dirty += p.dirty_tiles;
        }
        assert_eq!(
            idle_dirty, 0,
            "CPU UpdatePage must emit 0 dirty tiles at rest (no continuous 24fps backdrop/emblem loops)"
        );

        // Interactive emblem click Q-elastic recoil still triggers on CPU and settles back to 0!
        click_key(&mut rt, "hacbox-emblem-hero-btn");
        assert_eq!(rt.state.updates_emblem_bounce_gen, 1);
        let mut recoil_dirty = 0usize;
        for _ in 0..10 {
            rt.frame(1.0 / 60.0);
            recoil_dirty += paint_one(&mut rt, &mut painter, &mut buf).dirty_tiles;
        }
        assert!(
            recoil_dirty > 0,
            "Clicking emblem on CPU must still animate Q-elastic recoil"
        );
        // Let recoil finish and verify UpdatePage scroll achieves ScrollBlit reuse when spatial
        // nodes are disabled (CPU ScrollBlit path).
        for _ in 0..45 {
            rt.frame(1.0 / 60.0);
            let _ = paint_one(&mut rt, &mut painter, &mut buf);
        }
        if rt.spatial_nodes().is_empty() {
            rt.wheel_event(
                rune::WheelEvent::new(0.0, -96.0)
                    .at(760.0, 500.0)
                    .notch(true),
            );
            for _ in 0..6 {
                rt.frame(1.0 / 60.0);
                let _ = paint_one(&mut rt, &mut painter, &mut buf);
            }
            let mut blits = 0usize;
            for f in 0..20 {
                if f % 5 == 0 {
                    rt.wheel_event(
                        rune::WheelEvent::new(0.0, -96.0)
                            .at(760.0, 500.0)
                            .notch(true),
                    );
                }
                rt.frame(1.0 / 60.0);
                if paint_one(&mut rt, &mut painter, &mut buf)
                    .scrolled
                    .is_some()
                {
                    blits += 1;
                }
            }
            assert!(
                blits >= 16,
                "CPU UpdatePage scroll must achieve high ScrollBlit reuse (got {blits}/20)"
            );
        }

        // Dashboard Landmark + Classic + Compact must keep total instances bounded (< 2,500 vs 5,786-7,409!).
        for style in [
            DashboardStyle::Landmark,
            DashboardStyle::Classic,
            DashboardStyle::Focus,
            DashboardStyle::Compact,
        ] {
            rt.update(move |s, _| {
                s.dashboard_style = style;
                s.navigate(NavPage::Dashboard);
            });
            // Advance past any layout switch exit transition so we measure settled instances.
            rt.frame(1.0);
            rt.frame(1.0 / 60.0);
            let tri_count = rt
                .instances
                .iter()
                .filter(|i| i.kind() == Some(rune::render::Kind::Triangle))
                .count();
            assert!(
                tri_count > 50 && tri_count < 2000,
                "Dashboard {style:?} TrafficChart triangles must stay < 2000 (got {tri_count}, total instances {})",
                rt.instances.len()
            );
            let _ = paint_one(&mut rt, &mut painter, &mut buf);
        }

        // LiveStatsHandles + apply_stats_batch keep Sidebar & Tools Hub live text synced without drops.
        rt.update(|s, _| {
            let ticks = (0..5)
                .map(|i| TrafficTick {
                    up_bytes_per_sec: (100_000 * (i + 1)) as f64,
                    down_bytes_per_sec: (2_000_000 * (i + 1)) as f64,
                    ..Default::default()
                })
                .collect();
            s.apply_stats_batch(
                hacbox_core_client::CoreStatsSnapshot {
                    uplink_rate: 512 * 1024,
                    downlink_rate: 10 * 1024 * 1024,
                    active_connections: 42,
                    ..s.stats.clone()
                },
                ticks,
            );
        });
        assert_eq!(rt.state.live_stats.active_connections.get().as_ref(), "42");
        assert!(rt.state.live_stats.down_speed.get().contains("MB/s"));
        assert!(rt.state.live_stats.up_speed.get().contains("KB/s"));
    }

    #[test]
    fn headless_dashboard_local_proxy_standalone_dropdown_dividers_and_rulesets() {
        use crate::app_state::{ActiveModal, NodeEditorDraft};
        use hacbox_core_client::{ProxyConfig, ProxyProfile, RuleSetEntry, RuleSetsListResponse};
        use hacbox_ui::{LatencyLevel, latency_level};

        // Item 2: Unified latency color thresholds (<350ms green, <800ms amber, >=800ms red).
        assert_eq!(latency_level(320), LatencyLevel::Good);
        assert_eq!(latency_level(349), LatencyLevel::Good);
        assert_eq!(latency_level(350), LatencyLevel::Moderate);
        assert_eq!(latency_level(799), LatencyLevel::Moderate);
        assert_eq!(latency_level(800), LatencyLevel::Slow);

        let (tx, _rx) = mpsc::channel();
        let mut st = HacAppState::new(
            CommandBus::new(tx),
            LaunchOptions::default(),
            "0.3.0".into(),
            "C:\\Temp\\hacbox-test".into(),
        );
        st.settings.mixed_port = 2080;
        st.settings.allow_lan = false;
        // Exercise both privileged intake modes independently of the test host.
        st.platform = hacbox_platform::PlatformKind::Windows;
        st.privilege.win_bridge_supported = Some(true);
        st.privilege.win_bridge_available = true;
        st.profiles = (1..=18)
            .map(|i| ProxyProfile {
                id: i,
                group_id: 1,
                name: format!("Node {i:02}"),
                protocol: "VMESS".into(),
                latency_ms: 320,
                config: ProxyConfig {
                    server: format!("node{i}.example.com"),
                    server_port: 443,
                    ..ProxyConfig::default()
                },
                ..ProxyProfile::default()
            })
            .collect();
        st.settings.selected_profile_id = 1;
        st.rule_sets = RuleSetsListResponse {
            entries: vec![RuleSetEntry {
                tag: "geosite-cn".into(),
                name: "geosite-cn".into(),
                source_type: "BUNDLED".into(),
                format: "binary".into(),
                ready: true,
                file_size_bytes: 61195,
                ..RuleSetEntry::default()
            }],
            catalog: Vec::new(),
        };
        st.navigate(NavPage::Dashboard);

        let mut rt = Runtime::new(st, view_shell, (1280.0, 900.0), Env::new(true, 1.0));
        rt.frame(0.0);

        // Item 4: Dashboard Local Proxy opens modal dialog instead of navigating to Settings.
        click_key(&mut rt, "dash-kpi-local-proxy");
        assert_eq!(rt.state.page, NavPage::Dashboard);
        assert!(matches!(rt.state.modal, ActiveModal::LocalProxyDialog));
        assert_eq!(rt.state.modal_edits.local_proxy_port.text, "2080");
        assert!(rt.find("modal-local-proxy-port").is_some());
        rt.update(|st, _| st.close_modal());
        rt.frame(1.0 / 60.0);

        // Item 5: Dashboard Traffic / Connections / Transparent Proxy / TUN open standalone
        // full-stage subpages WITHOUT the Tools Master Rail, and Transparent Proxy routes to WinBridge.
        for (trigger, expected_page) in [
            ("dash-kpi-traffic", NavPage::TrafficStats),
            ("dash-kpi-connections", NavPage::Connections),
            ("dash-toggle-winbridge-label", NavPage::WinBridge),
            ("dash-toggle-tun-label", NavPage::AppProxy),
        ] {
            click_key(&mut rt, trigger);
            assert_eq!(
                rt.state.page, expected_page,
                "Dashboard `{trigger}` must open {expected_page:?}"
            );
            assert!(
                rt.state.is_standalone_subpage(),
                "`{trigger}` must open as a standalone subpage"
            );
            assert!(
                rt.find("tools-master-rail").is_none(),
                "Standalone `{trigger}` subpage must NOT show Tools Master Rail"
            );
            assert!(
                rt.find("titlebar-back-btn").is_some(),
                "Standalone `{trigger}` subpage must show TitleBar back button"
            );
            click_key(&mut rt, "titlebar-back-btn");
            assert_eq!(rt.state.page, NavPage::Dashboard);
            assert!(!rt.state.is_standalone_subpage());
        }

        // Item 6: Long dropdown popover (18 nodes + direct) caps height with bounded internal scroll.
        rt.update(|st, _| {
            st.open_node_editor(NodeEditorDraft {
                group_id: 1,
                name: "Test".into(),
                protocol: "VLESS".into(),
                server: "example.com".into(),
                server_port: "443".into(),
                ..Default::default()
            });
            st.active_popover = Some("modal-node-detour-select".into());
        });
        rt.frame(1.0 / 60.0);
        let elems = rt.elements();
        let menu_scroll = elems
            .iter()
            .find(|e| e.key.as_deref() == Some("modal-node-detour-select-menu-scroll"))
            .expect("long popover menu must mount bounded scroll viewport");
        let menu_card = elems
            .iter()
            .find(|e| e.key.as_deref() == Some("modal-node-detour-select-menu"))
            .expect("popover menu card must be laid out");
        assert!(
            menu_scroll.rect[3] <= 361.0 && menu_card.rect[3] <= 374.0,
            "long popover must stay bounded (scroll={}, card={})",
            menu_scroll.rect[3],
            menu_card.rect[3]
        );
        rt.update(|st, _| {
            st.close_popover();
            st.close_modal();
        });

        // Item 7 & Item 1: Tools rail dividers remain persistently mounted across selection changes.
        rt.update(|st, _| st.navigate(NavPage::TrafficStats));
        rt.frame(1.0 / 60.0);
        assert!(rt.find("tools-g1-div-0").is_some());
        assert!(rt.find("tools-g1-div-1").is_some());
        click_key(&mut rt, "tools-rail-connections");
        assert!(
            rt.find("tools-g1-div-0").is_some() && rt.find("tools-g1-div-1").is_some(),
            "Selecting Connections must keep adjacent dividers stably mounted"
        );

        // Item 9: RuleSets modal displays active spinners for updating all and individual tags.
        rt.update(|st, _| {
            st.updating_all_rulesets = true;
            st.updating_ruleset_tags.insert("geosite-cn".into());
            st.open_rule_sets_dialog();
        });
        rt.frame(1.0 / 60.0);
        assert!(rt.find("modal-rs-update-all-spin").is_some());
        assert!(rt.find("modal-rs-sync-spin-0").is_some());
    }

    #[test]
    fn headless_six_item_v03_parity_and_modular_sync_regression() {
        use crate::app_state::{ActiveModal, DashboardStyle, NodeEditorDraft, UpdateTab};
        use crate::tray::{TrayNodeEntry, TraySnapshot, build_tray_menu};
        use hacbox_core_client::{
            CloudRemoteMeta, CoreLogEntry, CoreState, ProxyConfig, ProxyGroup, ProxyProfile,
            RemoteModuleInfo,
        };
        use hacbox_platform::PlatformKind;
        use hacbox_ui::hacbox_emblem_hero_svg;
        use hacbox_updater::DesktopUpdatePhase;
        use rune::{Env, Runtime};

        let (tx, rx) = mpsc::channel();
        let mut st = HacAppState::new(
            CommandBus::new(tx),
            LaunchOptions::default(),
            "0.3.0".into(),
            "C:\\Users\\Test\\AppData\\Roaming\\HacBox".into(),
        );
        st.platform = PlatformKind::Windows;
        st.privilege.tun_ready = false;
        st.privilege.win_bridge_available = false;
        st.settings.language = "ZH_CN".into();
        st.settings.webdav_url = "https://dav.jianguoyun.com/dav/HacBox/".into();
        st.settings.selected_group_id = 1;
        st.settings.selected_profile_id = 1;
        st.groups = vec![ProxyGroup {
            id: 1,
            name: "Main".into(),
            ..Default::default()
        }];
        st.profiles = vec![ProxyProfile {
            id: 1,
            group_id: 1,
            name: "HK-01".into(),
            protocol: "VLESS".into(),
            latency_ms: 88,
            config: ProxyConfig {
                server: "hk.example.com".into(),
                server_port: 443,
                ..Default::default()
            },
            ..Default::default()
        }];
        st.cloud_remote_meta = Some(CloudRemoteMeta {
            exists: true,
            encrypted: true,
            schema_version: 1,
            engine_version: 2,
            updated_at_ms: 1_766_000_000_000,
            device_name: "Pixel".into(),
            platform: "android".into(),
            group_count: 2,
            profile_count: 14,
            rule_count: 9,
            size_bytes: 8192,
            modules: vec![
                RemoteModuleInfo {
                    id: "subscriptions".into(),
                    scope: "shared".into(),
                    version: 1,
                    present: true,
                    compatible: true,
                    item_count: 14,
                    local_count: 1,
                    changed: true,
                    ..Default::default()
                },
                RemoteModuleInfo {
                    id: "per_app".into(),
                    scope: "platform".into(),
                    version: 1,
                    present: true,
                    compatible: false,
                    item_count: 5,
                    local_count: 0,
                    platform: "android".into(),
                    ..Default::default()
                },
                RemoteModuleInfo {
                    id: "appearance".into(),
                    scope: "shared".into(),
                    version: 1,
                    present: true,
                    compatible: true,
                    item_count: 1,
                    local_count: 1,
                    changed: false,
                    ..Default::default()
                },
            ],
        });

        let env = Env {
            system_dark: true,
            scale: 1.0,
        };
        let mut rt = Runtime::new(st, view_shell, (1280.0, 900.0), env);

        // 1. Transparent Proxy unauthorized banner uses bridge_need_win (never mentions "TUN").
        rt.update(|s, _| s.open_standalone_subpage(NavPage::WinBridge));
        rt.frame(1.0 / 60.0);
        assert!(rt.find("wb-alert-priv").is_some());
        assert!(!rt.state.strings().bridge_need_win.contains("TUN"));

        // 2. Scrollable protocol dropdown with bottom item (WIREGUARD) selected mounts cleanly.
        rt.update(|s, _| {
            s.open_node_editor(NodeEditorDraft {
                group_id: 1,
                name: "WG-01".into(),
                protocol: "WIREGUARD".into(),
                server: "wg.example.com".into(),
                server_port: "51820".into(),
                ..Default::default()
            });
            s.active_popover = Some("modal-node-proto-select".into());
        });
        rt.frame(1.0 / 60.0);
        assert!(rt.find("modal-node-proto-select-menu-scroll").is_some());
        rt.update(|s, _| {
            s.close_popover();
            s.close_modal();
        });

        // 3. System Tray menu includes Transparent Proxy, Quick Node Switcher, Copy Proxy Cmd, Quick Tools.
        let tray_snap = TraySnapshot {
            connected: true,
            outbound_mode: "RULE".into(),
            system_proxy_enabled: true,
            win_bridge_supported: true,
            win_bridge_available: true,
            tun_ready: true,
            mixed_port: 2080,
            active_profile_id: 1,
            active_profile_name: "HK-01".into(),
            quick_nodes: vec![TrayNodeEntry {
                id: 1,
                name: "HK-01".into(),
                latency_ms: 88,
            }],
            language: "ZH_CN".into(),
            ..Default::default()
        };
        let tray_menu = build_tray_menu(&tray_snap);
        assert!(tray_menu.len() >= 11);

        // 4. v0.3 Update Page Hero emblem has NO offset shadow ghosting rect and shows open-log CTA on error.
        let theme = rt.state.theme(true);
        let hero_svg = hacbox_emblem_hero_svg(&theme);
        assert!(
            !hero_svg.contains("y=\"27\""),
            "v0.3 hero emblem must not contain old offset shadow ghosting rect"
        );
        rt.update(|s, _| {
            s.update_state.phase = DesktopUpdatePhase::Failed;
            s.update_state.error = Some("mirror failed".into());
            s.navigate(NavPage::Updates);
        });
        rt.frame(1.0 / 60.0);
        assert!(rt.find("updates-error-banner").is_some());
        assert!(rt.find("updates-open-log-dir").is_some());

        // 5a. Modular Cloud Sync toggles & selective RestoreConfirm (excludes incompatible android per_app).
        rt.update(|s, _| s.navigate(NavPage::CloudSync));
        rt.frame(1.0 / 60.0);
        click_key(&mut rt, "sync-mod-appearance");
        assert!(!rt.state.is_sync_module_selected("appearance"));
        click_key(&mut rt, "sync-download");
        assert!(matches!(
            rt.state.modal,
            ActiveModal::CloudSyncEditor(app_state::CloudSyncEditorKind::RestoreConfirm)
        ));
        assert!(
            !rt.state
                .tools
                .sync_restore_modules
                .iter()
                .any(|m| m == "per_app"),
            "cross-platform incompatible per_app must not be preselected for restore"
        );
        click_key(&mut rt, "modal-sync-rc-confirm");
        let cmds = drain_commands(&rx);
        assert!(cmds.iter().any(|c| matches!(
            c,
            AppCommand::CloudSyncDownload { modules } if !modules.is_empty() && !modules.iter().any(|m| m == "per_app")
        )));

        // 5b. Custom Data Directory row is present in Settings and DataDirEditor dispatches ChangeDataDir.
        rt.update(|s, _| s.open_standalone_settings());
        rt.frame(1.0 / 60.0);
        assert!(rt.find("settings-custom-data-dir").is_some());
        rt.update(|s, _| s.open_data_dir_editor());
        rt.frame(1.0 / 60.0);
        assert!(matches!(rt.state.modal, ActiveModal::DataDirEditor));
        assert!(rt.find("modal-data-dir-pick").is_some());
        click_key(&mut rt, "modal-data-dir-save");
        let cmds = drain_commands(&rx);
        assert!(cmds.iter().any(|c| matches!(
            c,
            AppCommand::ChangeDataDir {
                target_dir: Some(_),
                migrate: true,
                tailscale_choice: None
            }
        )));
        rt.update(|s, _| s.close_modal());

        // 5c. Core Logs pause survives tab switches (Logs -> Dashboard -> Connections -> Logs).
        rt.update(|s, _| {
            s.logs.push(CoreLogEntry {
                id: 1,
                timestamp_ms: 1_766_000_000_000,
                level: 1,
                message: "initial".into(),
            });
            s.navigate(NavPage::Logs);
        });
        rt.frame(1.0 / 60.0);
        click_key(&mut rt, "logs-pause-toggle");
        assert!(rt.state.tools.log_paused);
        rt.update(|s, _| {
            s.navigate(NavPage::Dashboard);
            s.navigate(NavPage::Connections);
            s.navigate(NavPage::Logs);
        });
        rt.frame(1.0 / 60.0);
        assert!(
            rt.state.tools.log_paused,
            "logs pause must persist across tab switches"
        );

        // 6a. Standalone stack: Dashboard -> Settings -> Updates -> Back -> Settings -> Back -> Dashboard.
        rt.update(|s, _| {
            s.navigate(NavPage::Dashboard);
            s.open_standalone_settings();
            s.open_updates_tab(UpdateTab::App);
        });
        assert_eq!(rt.state.page, NavPage::Updates);
        assert!(rt.state.is_standalone_subpage());
        rt.update(|s, _| s.go_back_from_standalone());
        assert_eq!(rt.state.page, NavPage::Settings);
        assert!(rt.state.is_standalone_subpage());
        rt.update(|s, _| s.go_back_from_standalone());
        assert_eq!(rt.state.page, NavPage::Dashboard);
        assert!(!rt.state.is_standalone_subpage());

        // 6b. Focus & Compact layouts render unified latency ping buttons cleanly.
        for (style, key) in [
            (DashboardStyle::Focus, "dash-focus-ping-1"),
            (DashboardStyle::Compact, "dash-compact-ping-1"),
        ] {
            rt.update(|s, _| {
                s.status.state = CoreState::Running;
                s.dashboard_style = style;
            });
            rt.frame(1.0 / 60.0);
            assert!(
                rt.find(key).is_some(),
                "expected unified latency button `{key}` in {style:?} layout"
            );
        }

        // 7. Refactored Tools rail (slimmed to 3 cohesive groups, no redundant core-ver / data-dir rows),
        //    balanced 7-card Settings (with dedicated Data & Backup card), and sing-box API root copy URL.
        rt.update(|s, _| {
            s.status.state = CoreState::Running;
            s.status.active_native_port = Some(19090);
            s.status.native_dashboard_ready = Some(true);
            s.settings.external_controller.native.enabled = true;
            s.settings.external_controller.native.dashboard = true;
            s.navigate(NavPage::TrafficStats);
        });
        rt.frame(1.0 / 60.0);
        assert!(rt.find("tools-rail-routing").is_some());
        assert!(rt.find("tools-rail-win-bridge").is_some());
        assert!(rt.find("tools-rail-app-proxy").is_some());
        assert!(rt.find("tools-rail-tailscale").is_some());
        assert!(rt.find("tools-rail-cloud-sync").is_some());
        assert!(rt.find("tools-rail-settings").is_some());
        assert!(rt.find("tools-rail-updates").is_some());
        assert!(rt.find("tools-rail-sb-dash").is_some());
        assert!(
            rt.find("tools-rail-core-ver").is_none(),
            "redundant tools-rail-core-ver must be removed"
        );
        assert!(
            rt.find("tools-rail-data-dir").is_none(),
            "external action tools-rail-data-dir must live in Settings Data & Backup card"
        );

        // Open Settings standalone so detail_w >= 820pt triggers the balanced two-column layout.
        rt.update(|s, _| s.open_standalone_settings());
        rt.frame(1.0 / 60.0);
        let sec_app = rt
            .find("settings-sec-appearance")
            .expect("appearance card must render");
        assert!(rt.find("settings-sec-system").is_some());
        let sec_about = rt
            .find("settings-sec-about")
            .expect("about card must render");
        let sec_core = rt.find("settings-sec-core").expect("core card must render");
        let sec_data = rt.find("settings-sec-data").expect("data card must render");
        assert!(rt.find("settings-open-data-dir").is_some());
        assert!(rt.find("settings-custom-data-dir").is_some());
        assert!(
            (sec_data.0 - sec_app.0).abs() < 2.0
                && (sec_about.0 - sec_app.0).abs() < 2.0
                && sec_data.0 < sec_core.0,
            "two-column Settings must place Data & Backup in the left column alongside Appearance/About for visual balance (app={}, data={}, about={}, core={})",
            sec_app.0,
            sec_data.0,
            sec_about.0,
            sec_core.0
        );

        // sing-box Dashboard page exposes API root origin (not /dashboard/) to prevent gRPC-Web 404/unimplemented.
        assert_eq!(
            rt.state.singbox_api_origin().as_deref(),
            Some("http://127.0.0.1:19090")
        );
        rt.update(|s, _| s.navigate(NavPage::SingBoxDashboard));
        rt.frame(1.0 / 60.0);
        assert!(rt.find("sbdash-copy-url").is_some());
        let before_toasts = rt.state.toasts.items().len();
        click_key(&mut rt, "sbdash-copy-url");
        assert!(
            rt.state.toasts.items().len() > before_toasts,
            "clicking sbdash-copy-url must copy API origin and emit toast feedback"
        );
    }

    #[test]
    fn headless_ruleset_modal_update_all_and_custom_form_ux() {
        let (tx, _rx) = mpsc::channel();
        let mut st = build_qa_showcase_state();
        st.bus = CommandBus::new(tx);
        st.rule_sets = hacbox_core_client::RuleSetsListResponse {
            entries: vec![hacbox_core_client::RuleSetEntry {
                tag: "geosite-private".into(),
                name: "geosite-private".into(),
                source_type: "BUNDLED".into(),
                ready: true,
                ..Default::default()
            }],
            catalog: vec![
                hacbox_core_client::CatalogRuleSet {
                    tag: "geosite-youtube".into(),
                    name: "YouTube".into(),
                    category: "Media".into(),
                },
                hacbox_core_client::CatalogRuleSet {
                    tag: "geosite-netflix".into(),
                    name: "Netflix".into(),
                    category: "Media".into(),
                },
            ],
        };
        st.modal = ActiveModal::RuleSetsDialog;
        st.updating_all_rulesets = true;

        let mut rt = Runtime::new(st, view_shell, (1180.0, 820.0), Env::new(false, 1.0));
        rt.frame(0.0);

        // Update-all must spin installed rows, NEVER uninstalled catalog items.
        assert!(rt.find("modal-rs-sync-spin-0").is_some());
        assert!(rt.find("modal-rs-cat-spin-geosite-youtube").is_none());
        assert!(rt.find("modal-rs-cat-spin-geosite-netflix").is_none());

        // Single catalog download spins ONLY that tag.
        rt.update(|s, _| {
            s.updating_all_rulesets = false;
            s.updating_ruleset_tags.insert("geosite-youtube".into());
        });
        rt.frame(1.0 / 60.0);
        assert!(rt.find("modal-rs-cat-spin-geosite-youtube").is_some());
        assert!(rt.find("modal-rs-cat-spin-geosite-netflix").is_none());

        // Custom add form opens via toggle and can be closed cleanly via cancel button or toggle.
        assert!(!rt.state.modal_edits.ruleset_add_open);
        click_key(&mut rt, "modal-rs-toggle-add");
        rt.frame(1.0 / 60.0);
        assert!(rt.state.modal_edits.ruleset_add_open);
        assert!(rt.find("modal-rs-cancel-custom").is_some());
        click_key(&mut rt, "modal-rs-cancel-custom");
        rt.frame(1.0 / 60.0);
        assert!(!rt.state.modal_edits.ruleset_add_open);
    }

    #[test]
    fn titlebar_proxies_more_exposes_hide_timeout_node_mgmt_and_reorder_in_both_modes() {
        // Verify camelCase JSON contract for AppSettings.hide_timeout_nodes.
        let sample = hacbox_core_client::AppSettings {
            hide_timeout_nodes: Some(true),
            ..Default::default()
        };
        let encoded = serde_json::to_string(&sample).expect("serialize AppSettings");
        assert!(encoded.contains("\"hideTimeoutNodes\":true"));
        let decoded: hacbox_core_client::AppSettings =
            serde_json::from_str(&encoded).expect("deserialize AppSettings");
        assert_eq!(decoded.hide_timeout_nodes, Some(true));

        let (tx, rx) = mpsc::channel();
        let mut st = build_qa_showcase_state();
        st.bus = CommandBus::new(tx);
        st.settings.language = "zh-CN".to_string();
        st.settings.policy_groups_enabled = Some(false);
        st.settings.hide_timeout_nodes = Some(false);
        st.policy_groups = vec![hacbox_core_client::PolicyGroup {
            id: 1,
            tag: "Proxy".into(),
            group_type: "selector".into(),
            include_all_nodes: true,
            ..Default::default()
        }];
        st.navigate(NavPage::Proxies);

        let mut rt = Runtime::new(st, view_shell, (1280.0, 900.0), Env::new(false, 1.0));
        rt.frame(0.0);

        // 1. Node Mode: More menu exposes hide-timeout toggle and node management items.
        click_key(&mut rt, "titlebar-proxies-more");
        assert!(rt.find("proxies-more-hide-timeout").is_some());
        assert!(rt.find("proxies-more-dedup").is_some());
        assert!(rt.find("proxies-more-clear").is_some());
        assert!(rt.find("proxies-more-delete-timeout").is_some());
        click_key(&mut rt, "proxies-more-hide-timeout");
        assert_eq!(rt.state.settings.hide_timeout_nodes, Some(true));
        let cmds = drain_commands(&rx);
        assert!(cmds.iter().any(|c| matches!(
            c,
            AppCommand::SaveSettings {
                fields,
                reload_if_running: false,
                ..
            } if fields.iter().any(|f| f == "hideTimeoutNodes")
        )));

        // 2. Policy Group Mode (<2 visible groups): exposes hide-timeout + restored node management,
        //    and omits top-bar reorder button when <2 groups exist.
        rt.update(|s, _| {
            s.settings.policy_groups_enabled = Some(true);
            s.navigate(NavPage::PolicyGroups);
        });
        rt.frame(0.05);
        assert!(rt.find("titlebar-proxies-reorder").is_none());
        click_key(&mut rt, "titlebar-proxies-more");
        assert!(rt.find("proxies-more-hide-timeout").is_some());
        assert!(rt.find("proxies-more-strip-emoji").is_some());
        assert!(rt.find("proxies-more-dedup").is_some());
        assert!(rt.find("proxies-more-clear").is_some());
        assert!(rt.find("proxies-more-delete-timeout").is_some());
        assert!(rt.find("proxies-more-reset-preset").is_some());
        assert!(rt.find("proxies-more-reorder-policy").is_none());
        click_key(&mut rt, "proxies-more-clear");
        assert!(
            drain_commands(&rx)
                .iter()
                .any(|c| matches!(c, AppCommand::ClearLatencies(_)))
        );

        // 3. Policy Group Mode (>=2 visible groups): top-bar reorder button enters/exits reorder mode
        //    and no duplicate reorder entry remains inside the overflow menu.
        rt.update(|s, _| {
            s.policy_groups.push(hacbox_core_client::PolicyGroup {
                id: 2,
                tag: "Auto".into(),
                group_type: "urltest".into(),
                include_all_nodes: true,
                order_index: 1,
                ..Default::default()
            });
        });
        rt.frame(0.05);
        assert!(rt.find("titlebar-proxies-reorder").is_some());
        click_key(&mut rt, "titlebar-proxies-more");
        assert!(rt.find("proxies-more-reorder-policy").is_none());
        rt.key(KeyEvent::from(Key::Escape));
        rt.frame(0.05);
        click_key(&mut rt, "titlebar-proxies-reorder");
        assert!(rt.state.policy_reorder_mode);
        assert!(rt.find("pg-reorder-banner").is_some());

        click_key(&mut rt, "titlebar-proxies-reorder");
        assert!(!rt.state.policy_reorder_mode);

        // 4. Smart modal priority rules field shows direction & first-match hint.
        rt.update(|s, _| {
            s.settings.policy_groups_enabled = Some(false);
            s.settings.smart_mode.enabled = true;
            s.open_smart_settings();
        });
        rt.frame(0.05);
        let hint = rt.state.strings().smart_priority_hint;
        assert!(
            rt.elements()
                .iter()
                .any(|e| e.text.as_deref() == Some(hint)),
            "expected Smart priority rule hint `{hint}` to render"
        );
    }

    #[test]
    fn headless_traffic_node_ranking_renders_snapshots_and_tombstones_safely() {
        use hacbox_core_client::{NodeTrafficTotals, TrafficStatsResponse};
        use std::collections::BTreeMap;

        let (tx, rx) = mpsc::channel();
        let mut st = build_qa_showcase_state();
        st.bus = CommandBus::new(tx);
        st.settings.language = "ZH_CN".into();
        st.navigate(NavPage::TrafficStats);
        st.tools.traffic_tab = 2;

        let mut nodes = BTreeMap::new();
        nodes.insert(
            "-1".to_string(),
            NodeTrafficTotals {
                tx_bytes: 500_000,
                rx_bytes: 1_500_000,
                profile_name: "Retired Tokyo".into(),
                protocol: "VLESS".into(),
            },
        );
        nodes.insert(
            "497".to_string(),
            NodeTrafficTotals {
                tx_bytes: 200_000,
                rx_bytes: 400_000,
                profile_name: String::new(),
                protocol: String::new(),
            },
        );
        nodes.insert(
            "-2".to_string(),
            NodeTrafficTotals {
                tx_bytes: 100_000,
                rx_bytes: 150_000,
                profile_name: String::new(),
                protocol: String::new(),
            },
        );
        st.traffic_stats = TrafficStatsResponse {
            range: "week".into(),
            total_bytes: 2_850_000,
            proxy_up: 800_000,
            proxy_down: 2_050_000,
            nodes: Some(nodes),
            ..Default::default()
        };

        let mut rt = Runtime::new(st, view_shell, (1280.0, 900.0), Env::new(false, 1.0));
        rt.frame(0.05);

        let all_texts: Vec<String> = rt
            .elements()
            .iter()
            .filter_map(|e| e.text.clone())
            .collect();
        assert!(
            all_texts.iter().any(|t| t == "Retired Tokyo"),
            "expected persisted tombstone snapshot name in {all_texts:?}"
        );
        assert!(
            all_texts.iter().any(|t| t == "VLESS"),
            "expected persisted tombstone protocol badge in {all_texts:?}"
        );
        assert!(
            all_texts.iter().any(|t| t == "已删除节点 #497"),
            "expected localized legacy deleted fallback in {all_texts:?}"
        );
        assert!(
            all_texts.iter().any(|t| t == "已删除节点"),
            "expected localized tombstone fallback without #-2 in {all_texts:?}"
        );
        assert!(
            !all_texts
                .iter()
                .any(|t| t.contains("#-1") || t.contains("#-2")),
            "negative tombstone IDs must never appear in UI text: {all_texts:?}"
        );

        // Clicking a deleted tombstone row expands its breakdown drawer safely and dispatches zero commands.
        let _ = drain_commands(&rx);
        click_key(&mut rt, "traffic-rank-row-0");
        assert_eq!(
            rt.state.tools.traffic_expanded_key.as_deref(),
            Some("node:-1")
        );
        click_key(&mut rt, "traffic-rank-row-2");
        assert_eq!(
            rt.state.tools.traffic_expanded_key.as_deref(),
            Some("node:-2")
        );
        click_key(&mut rt, "traffic-rank-row-2");
        assert!(rt.state.tools.traffic_expanded_key.is_none());
        assert!(
            drain_commands(&rx).is_empty(),
            "clicking deleted/tombstone traffic rows must not dispatch selection commands"
        );
    }

    #[test]
    fn headless_platform_font_smoothing_cpu_and_dpi_matrix() {
        use rune::render::cpu_boot::{CpuPainter, Scene, Target};
        use rune::{FontSmoothing, SubpixelOrder};

        let expected_mode = renderer::launch_font_smoothing();
        #[cfg(target_os = "windows")]
        assert_eq!(expected_mode, FontSmoothing::ClearType);
        #[cfg(target_os = "macos")]
        assert_eq!(expected_mode, FontSmoothing::On);
        #[cfg(not(any(target_os = "windows", target_os = "macos")))]
        assert_eq!(expected_mode, FontSmoothing::Hinted);

        let mut painter = CpuPainter::new(2);
        let size_pt = (960.0f32, 640.0f32);

        // Exercise both the active OS mode and Linux's `Hinted` mode across 100%/125%/150%/200%
        // DPI, Light/Dark themes, and popover/Updates scenes on `CpuPainter` (0 `NeedsGpu`).
        let cases: &[(FontSmoothing, f32, bool, NavPage, bool)] = &[
            (expected_mode, 1.0, false, NavPage::Dashboard, false),
            (expected_mode, 1.25, true, NavPage::Settings, false),
            (expected_mode, 1.5, false, NavPage::Proxies, true),
            (expected_mode, 2.0, true, NavPage::Updates, false),
            (FontSmoothing::Hinted, 1.0, false, NavPage::Dashboard, false),
            (FontSmoothing::Hinted, 1.25, true, NavPage::Settings, false),
        ];

        for &(mode, scale, dark, page, open_popover) in cases {
            let mut st = build_qa_showcase_state();
            st.settings.theme_mode = if dark { "DARK".into() } else { "LIGHT".into() };
            st.navigate(page);
            if open_popover {
                st.active_popover = Some("titlebar-proxies-more".into());
            }

            let pw = (size_pt.0 * scale).round() as u32;
            let ph = (size_pt.1 * scale).round() as u32;
            let mut rt = Runtime::new(st, view_shell, size_pt, Env::new(dark, scale));
            rt.set_font_smoothing(mode);
            assert_eq!(rt.font_smoothing(), mode);
            rt.set_renderer_kind(RendererKind::Cpu);
            rt.set_render_tier(Some(RenderTier::SoftwareCpu));
            rt.frame(0.0);
            rt.frame(0.05);

            {
                let core = rt.core_mut();
                if core.text.atlas.has_pending_fills() {
                    let _ = painter.fill_masks(&mut core.text.atlas);
                }
            }
            let core = rt.core();
            let spatial = rt.spatial_nodes();
            let mut scene = Scene::new(
                &core.instances,
                &core.text.atlas,
                &core.images,
                (pw, ph),
                core.clear_color_for([pw as f32, ph as f32]),
            )
            .lcd(core.text.atlas.lcd)
            .srgb_blend(core.srgb_blend())
            .fade_stops(rt.fade_stops())
            .backdrop_filters(rt.backdrop_filters())
            .effect_backdrops(rt.effect_backdrops())
            .font_smoothing(rt.font_smoothing());
            if !spatial.is_empty() {
                scene = scene.spatial_nodes(spatial);
            }
            assert_eq!(
                scene.needs_gpu(),
                None,
                "CPU frame must stay 0 NeedsGpu for mode={mode:?} scale={scale} page={page:?}"
            );
            let mut buf = vec![0u8; (pw * ph * 4) as usize];
            painter
                .paint(&scene, &mut Target::new(&mut buf, pw, ph))
                .expect("CpuPainter paint must succeed without NeedsGpu");
            assert!(
                buf.as_chunks::<4>().0.iter().any(|px| px[3] == 255),
                "painted CPU buffer must contain opaque pixels"
            );

            // Verify monitor subpixel order transitions (RGB -> BGR -> Flat) stay panic-free
            // and keep 0 NeedsGpu when a window moves across monitors or disables ClearType.
            if mode == expected_mode && scale == 1.0 {
                for order in [SubpixelOrder::Rgb, SubpixelOrder::Bgr, SubpixelOrder::Flat] {
                    rt.set_subpixel_order(order);
                    assert_eq!(rt.subpixel_order(), order);
                    rt.frame(0.1);
                    let core = rt.core();
                    let check = Scene::new(
                        &core.instances,
                        &core.text.atlas,
                        &core.images,
                        (pw, ph),
                        core.clear_color_for([pw as f32, ph as f32]),
                    )
                    .lcd(core.text.atlas.lcd)
                    .srgb_blend(core.srgb_blend())
                    .font_smoothing(rt.font_smoothing());
                    assert_eq!(
                        check.needs_gpu(),
                        None,
                        "subpixel order {order:?} must stay 0 NeedsGpu"
                    );
                }
            }
        }
    }
}
