//! Settings (1st/2nd/3rd-level Prism hierarchy), 2-Tab Desktop & Core Updates,
//! and Zero-WebView Native sing-box Dashboard launcher card.

use std::collections::hash_map::RandomState;
use std::hash::BuildHasher;
use std::time::{SystemTime, UNIX_EPOCH};

use hacbox_core_client::{CoreState, normalize_core_log_level};
use hacbox_linux_runtime::{
    LinuxPrivilegeEnvironment, LinuxPrivilegeHint, evaluate_linux_privilege_hint,
};
use hacbox_platform::{DesktopTarget, PlatformKind};
use hacbox_ui::{
    AlertTone, HacGlyph, HacTheme, PaletteId, Placement, PrismButtonSize, PrismButtonVariant,
    PrismSelectOption, PrismSettingRowSpec, ResolvedLocale, SegmentOption, StatusTone,
    ThemeAppearance, ToastTone, UiStrings, color_swatch_button, format_bytes, format_speed,
    format_timestamp_datetime, hac_icon, hacbox_art_wordmark, hacbox_emblem_hero_interactive_for,
    hairline_divider, hairline_divider_inset, inline_alert_banner, prism_card,
    prism_embedded_header, prism_group_label, prism_grouped_card, prism_inset_subcard_rows,
    prism_pill_button, prism_segmented_control, prism_segmented_control_glass,
    prism_segmented_control_inset, prism_select, prism_setting_row, prism_setting_row_static,
    prism_sticky_page_for, prism_switch_row, prism_switch_row_detached, prism_top_icon_button,
    prism_top_scroll_fade_for, progress_bar, status_badge, theme_mode_preview_tile,
    updates_atmospheric_backdrop_for,
};
use hacbox_updater::{AutoCheckTrigger, DesktopUpdatePhase};
use rune::{
    Color, Cx, El, RenderTier, RendererKind, ScrollSpec, Shadow, Span, Tx, col, el, rich, row, text,
};

use crate::app_state::{
    ControllerEditorDraft, ControllerEditorKind, HacAppState, NavPage, SettingsTextEditorDraft,
    SettingsTextTarget, UpdateTab,
};
use crate::commands::AppCommand;
use crate::pages::tool_pages::show_embedded_detail_header;
use crate::renderer::{RendererMode, RendererOverride};

/// Generates a 32-character lowercase hexadecimal secret seeded from OS CSPRNG
/// (`std::collections::hash_map::RandomState` uses `BCryptGenRandom` / `getrandom` / `getentropy`)
/// mixed with monotonic timestamp entropy (`#![forbid(unsafe_code)]`, zero extra crates).
pub(crate) fn generate_controller_secret_32() -> String {
    let nanos = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_nanos() as u64)
        .unwrap_or(0x9E37_79B9_7F4A_7C15);
    let pid = std::process::id() as u64;
    let hi = RandomState::new().hash_one((nanos, pid, 1u8));
    let lo = RandomState::new().hash_one((nanos.rotate_left(19), pid, 2u8));
    format!("{hi:016x}{lo:016x}")
}

pub(super) fn save_single_field(st: &HacAppState, field: &str, reload_if_running: bool) {
    st.dispatch(AppCommand::SaveSettings {
        settings: Box::new(st.settings.clone()),
        fields: vec![field.to_string()],
        reload_if_running,
    });
}

fn format_host_port(host: &str, port: u16) -> String {
    let h = if host.trim().is_empty() {
        "127.0.0.1"
    } else {
        host.trim()
    };
    if h.contains(':') && !h.starts_with('[') {
        format!("[{h}]:{port}")
    } else {
        format!("{h}:{port}")
    }
}

fn summarize_panel_url(raw: &str, s: &'static UiStrings) -> String {
    let trimmed = raw.trim();
    if trimmed.is_empty() {
        return s.off_label.to_string();
    }
    let stripped = trimmed
        .strip_prefix("https://")
        .or_else(|| trimmed.strip_prefix("http://"))
        .unwrap_or(trimmed);
    stripped
        .split('/')
        .next()
        .filter(|h| !h.is_empty())
        .unwrap_or(trimmed)
        .to_string()
}

fn view_theme_mode_card(state: &HacAppState, theme: &HacTheme, s: &'static UiStrings) -> El {
    let cur = state.settings.theme_mode.trim().to_ascii_uppercase();
    let is_light = cur == "LIGHT";
    let is_dark = cur == "DARK";
    let is_system = !is_light && !is_dark;
    let oled = state.settings.pure_black_dark;

    // Exact Electron order: Light | Dark | System
    let tiles = row()
        .w_full()
        .gap(12.0)
        .child(theme_mode_preview_tile(
            theme,
            "settings-theme-light",
            ThemeAppearance::Light,
            s.theme_light,
            false,
            is_light,
            |st: &mut HacAppState, tx: &mut Tx| {
                st.settings.theme_mode = "LIGHT".to_string();
                tx.set_color_scheme(rune::ColorScheme::Light);
                save_single_field(st, "themeMode", false);
            },
        ))
        .child(theme_mode_preview_tile(
            theme,
            "settings-theme-dark",
            ThemeAppearance::Dark,
            s.theme_dark,
            oled,
            is_dark,
            |st: &mut HacAppState, tx: &mut Tx| {
                st.settings.theme_mode = "DARK".to_string();
                tx.set_color_scheme(rune::ColorScheme::Dark);
                save_single_field(st, "themeMode", false);
            },
        ))
        .child(theme_mode_preview_tile(
            theme,
            "settings-theme-system",
            ThemeAppearance::System,
            s.theme_system,
            oled,
            is_system,
            |st: &mut HacAppState, tx: &mut Tx| {
                st.settings.theme_mode = "SYSTEM".to_string();
                tx.set_color_scheme(rune::ColorScheme::System);
                save_single_field(st, "themeMode", false);
            },
        ));

    prism_card(theme, vec![tiles])
}

fn view_palette_section(state: &HacAppState, theme: &HacTheme, s: &'static UiStrings) -> El {
    let t = &theme.tokens;
    let active_idx = state.settings.seed_color_index.clamp(0, 7) as usize;
    let active_name = s.accent_color_names[active_idx];

    let header = row()
        .w_full()
        .px(14.0)
        .pb(4.0)
        .center_y()
        .justify_between()
        .child(
            text(s.accent_color)
                .font(theme.ty.caption_medium)
                .color(t.text_muted),
        )
        .child(
            text(active_name)
                .font(theme.ty.caption_medium)
                .color(t.primary),
        );

    let mut swatches = row().w_full().flex_wrap().gap(8.0).center_y();
    for (idx, pal) in PaletteId::ALL.into_iter().enumerate() {
        swatches = swatches.child(color_swatch_button(
            theme,
            format!("settings-palette-{idx}"),
            pal,
            idx == active_idx,
            move |st: &mut HacAppState| {
                st.settings.seed_color_index = idx as i32;
                save_single_field(st, "seedColorIndex", false);
            },
        ));
    }

    col()
        .w_full()
        .gap(2.0)
        .child(header)
        .child(prism_card(theme, vec![swatches]))
}

fn view_privilege_compact_row(state: &HacAppState, theme: &HacTheme, s: &'static UiStrings) -> El {
    let p = &state.privilege;
    let t = &theme.tokens;

    match state.platform {
        PlatformKind::Windows => {
            let service_ok = p.tun_ready || p.is_elevated;
            // Ready state is conveyed by the uninstall button alone; only show amber when action is needed.
            let status_text = if !service_ok && p.service_installed {
                s.settings_privilege_needs_update
            } else {
                ""
            };
            let status_color = t.amber;
            let btn = if service_ok && p.service_installed {
                prism_pill_button(
                    theme,
                    "priv-uninstall-btn",
                    s.priv_uninstall_win,
                    None,
                    PrismButtonVariant::Danger,
                    PrismButtonSize::Sm,
                    false,
                    |st: &mut HacAppState| st.dispatch(AppCommand::UninstallService),
                )
            } else {
                prism_pill_button(
                    theme,
                    "priv-install-btn",
                    if p.service_installed {
                        s.priv_update_win
                    } else {
                        s.priv_install_win
                    },
                    None,
                    PrismButtonVariant::Primary,
                    PrismButtonSize::Sm,
                    false,
                    |st: &mut HacAppState| st.dispatch(AppCommand::InstallService),
                )
            };
            let mut trailing = row().center_y().gap(10.0);
            if !status_text.is_empty() {
                trailing = trailing.child(
                    text(status_text)
                        .font(theme.ty.caption_medium)
                        .color(status_color)
                        .single_line(),
                );
            }
            let trailing = trailing.child(btn);
            prism_setting_row_static(
                theme,
                &PrismSettingRowSpec::new("settings-priv-row", s.settings_privilege_service)
                    .glyph(HacGlyph::Key)
                    .show_chevron(false),
                Some(trailing),
            )
        }
        PlatformKind::Linux => {
            let env = state
                .tools
                .linux_priv_env
                .clone()
                .unwrap_or(LinuxPrivilegeEnvironment {
                    has_systemd: true,
                    has_pkexec: true,
                    unit_installed: p.service_installed,
                    staged_core_present: p.service_installed,
                    service_socket_present: p.service_running,
                });
            let hint = evaluate_linux_privilege_hint(p, &env);
            let is_ready = matches!(
                hint,
                LinuxPrivilegeHint::ReadySystemdService
                    | LinuxPrivilegeHint::ReadyRootOrCapabilities
            );
            let manual_cmd = match &hint {
                LinuxPrivilegeHint::MissingPkexec { manual_command }
                | LinuxPrivilegeHint::MissingSystemd { manual_command } => {
                    Some(manual_command.clone())
                }
                _ => None,
            };
            let status_text = if is_ready {
                ""
            } else {
                s.settings_privilege_unauth
            };
            let status_color = t.amber;
            let btn = if is_ready && p.service_installed {
                prism_pill_button(
                    theme,
                    "priv-uninstall-btn",
                    s.priv_uninstall_linux,
                    None,
                    PrismButtonVariant::Danger,
                    PrismButtonSize::Sm,
                    false,
                    |st: &mut HacAppState| st.dispatch(AppCommand::UninstallService),
                )
            } else {
                prism_pill_button(
                    theme,
                    "priv-install-btn",
                    s.priv_install_linux,
                    None,
                    PrismButtonVariant::Primary,
                    PrismButtonSize::Sm,
                    false,
                    move |st: &mut HacAppState| {
                        if let Some(ref cmd) = manual_cmd {
                            st.open_linux_manual_privilege(cmd.clone());
                        } else {
                            st.dispatch(AppCommand::InstallService);
                        }
                    },
                )
            };
            let mut trailing = row().center_y().gap(10.0);
            if !status_text.is_empty() {
                trailing = trailing.child(
                    text(status_text)
                        .font(theme.ty.caption_medium)
                        .color(status_color)
                        .single_line(),
                );
            }
            let trailing = trailing.child(btn);
            prism_setting_row_static(
                theme,
                &PrismSettingRowSpec::new("settings-priv-row", s.settings_privilege_service)
                    .glyph(HacGlyph::Key)
                    .show_chevron(false),
                Some(trailing),
            )
        }
        PlatformKind::MacOS => prism_setting_row_static(
            theme,
            &PrismSettingRowSpec::new("settings-macos-proxy-row", s.macos_proxy_modes)
                .glyph(HacGlyph::LocalProxy)
                .subtitle(if state.launch.is_isolated_test_run() {
                    s.macos_isolated_proxy
                } else if !state.tun_supported() {
                    s.macos_unavailable
                } else if state.privilege.tun_ready {
                    s.settings_privilege_ready
                } else {
                    s.macos_network_optional
                })
                .show_chevron(false),
            Some(prism_pill_button(
                theme,
                "mac-refresh-privilege",
                s.refresh,
                Some(HacGlyph::Sync),
                PrismButtonVariant::Secondary,
                PrismButtonSize::Sm,
                false,
                |st: &mut HacAppState| st.dispatch(AppCommand::RefreshPrivilegeStatus),
            )),
        ),
    }
}

fn mac_network_row(state: &HacAppState, theme: &HacTheme, s: &'static UiStrings) -> El {
    use crate::commands::{MacNetworkAction, mac_network_in_use};
    let p = &state.privilege;
    let busy = mac_network_in_use(&state.status);
    let (key, title, glyph, ready, registered) = (
        "mac-tun",
        s.macos_network_service,
        HacGlyph::Bolt,
        p.tun_ready,
        p.service_installed,
    );
    let mut actions = row().center_y().gap(6.0);
    let isolated = state.launch.is_isolated_test_run();
    if !ready {
        actions = actions.child(prism_pill_button(
            theme,
            format!("{key}-install"),
            if registered {
                s.macos_repair
            } else {
                s.macos_install
            },
            None,
            PrismButtonVariant::Primary,
            PrismButtonSize::Sm,
            busy || isolated,
            move |st: &mut HacAppState| {
                st.dispatch(AppCommand::ManageMacNetwork {
                    action: MacNetworkAction::Register,
                })
            },
        ));
    }
    // Allow explicit cleanup even when the provider no longer reports ready.
    if registered {
        actions = actions.child(prism_pill_button(
            theme,
            format!("{key}-remove"),
            s.macos_remove,
            None,
            PrismButtonVariant::Danger,
            PrismButtonSize::Sm,
            busy || isolated,
            move |st: &mut HacAppState| {
                st.dispatch(AppCommand::ManageMacNetwork {
                    action: MacNetworkAction::Remove,
                })
            },
        ));
    }
    let status = if isolated {
        s.macos_isolated
    } else if busy {
        s.macos_network_in_use
    } else if ready {
        s.macos_network_ready
    } else {
        s.macos_network_approval(registered).0
    };
    prism_setting_row_static(
        theme,
        &PrismSettingRowSpec::new(key, title)
            .glyph(glyph)
            .subtitle(status)
            .show_chevron(false),
        Some(actions),
    )
}

fn append_mac_network_settings(
    rows: &mut Vec<El>,
    state: &HacAppState,
    theme: &HacTheme,
    s: &'static UiStrings,
) {
    if state.tun_supported() {
        rows.push(hairline_divider_inset(theme, 52.0, 18.0));
        rows.push(mac_network_row(state, theme, s));
    }

    let isolated = state.launch.is_isolated_test_run();
    rows.push(hairline_divider_inset(theme, 52.0, 18.0));
    rows.push(prism_setting_row_static(
        theme,
        &PrismSettingRowSpec::new("mac-tools", s.macos_tools)
            .glyph(HacGlyph::LocalProxy)
            .subtitle(if isolated {
                s.macos_isolated
            } else {
                s.macos_tools_hint
            })
            .show_chevron(false),
        Some(prism_pill_button(
            theme,
            "mac-tools-refresh",
            s.refresh,
            Some(HacGlyph::Sync),
            PrismButtonVariant::Secondary,
            PrismButtonSize::Sm,
            false,
            |st: &mut HacAppState| {
                st.dispatch(AppCommand::RefreshAppBundles {
                    force: true,
                    scope: "tun".into(),
                })
            },
        )),
    ));
    for item in state.app_bundles.iter().filter(|item| item.supports_sync) {
        let id = item.id.clone();
        let enable = !item.sync_active;
        rows.push(hairline_divider_inset(theme, 52.0, 18.0));
        rows.push(prism_switch_row(
            theme,
            format!("mac-tool-{id}"),
            None,
            item.name.clone(),
            item.sync_target.as_deref(),
            item.sync_active,
            isolated || state.syncing_tools.contains(&id),
            move |st: &mut HacAppState| {
                if st.begin_tool_sync(&id) {
                    st.dispatch(AppCommand::SyncLocalTool {
                        id: id.clone(),
                        enable,
                        scope: "tun".into(),
                    });
                }
            },
        ));
    }
}

pub fn view_settings(
    state: &HacAppState,
    theme: &HacTheme,
    s: &'static UiStrings,
    cx: &mut Cx<HacAppState>,
    layer: &mut Vec<El>,
) -> El {
    let is_gpu = cx.renderer_kind().is_gpu();
    let vp_w = cx.window_width();
    let stage_w = state.stage_width(vp_w);
    let detail_w = state.detail_pane_width(vp_w);
    let two_col = detail_w >= 820.0;
    let show_embed_hdr = show_embedded_detail_header(state, stage_w);
    let is_en = s.locale == ResolvedLocale::En;
    let is_tw = s.locale == ResolvedLocale::ZhTw;

    // --- GROUP 1: APPEARANCE ---
    let lang_idx = match state.settings.language.trim().to_ascii_uppercase().as_str() {
        "ZH_CN" | "ZH-CN" => 1,
        "ZH_TW" | "ZH-TW" => 2,
        "EN" | "EN_US" | "EN-US" => 3,
        _ => 0,
    };
    let lang_row = prism_setting_row_static(
        theme,
        &PrismSettingRowSpec::new("settings-lang-row", s.language)
            .glyph(HacGlyph::Info)
            .show_chevron(false),
        Some(prism_segmented_control(
            theme,
            "settings-lang-seg",
            &[
                SegmentOption::new(s.lang_system),
                SegmentOption::new("简中"),
                SegmentOption::new("繁中"),
                SegmentOption::new("EN"),
            ],
            lang_idx,
            false,
            |st: &mut HacAppState, idx| {
                st.settings.language = match idx {
                    1 => "ZH_CN".to_string(),
                    2 => "ZH_TW".to_string(),
                    3 => "EN".to_string(),
                    _ => "SYSTEM".to_string(),
                };
                save_single_field(st, "language", false);
            },
        )),
    );

    let effective_kind = if is_gpu {
        RendererKind::Gpu
    } else {
        state.active_renderer
    };
    let effective_tier = cx.render_tier().or(state.render_tier);
    let effective_launch = state
        .renderer_override
        .map(RendererOverride::mode)
        .unwrap_or(state.launch_renderer);
    let renderer_status = match (effective_kind, effective_tier) {
        (_, Some(RenderTier::HardwareGpu)) => s.renderer_status_hardware_gpu,
        (_, Some(RenderTier::SoftwareGpu)) => s.renderer_status_software_gpu,
        (_, Some(RenderTier::SoftwareCpu)) => s.renderer_status_cpu,
        (kind, _) if kind.is_gpu() => s.renderer_status_hardware_gpu,
        _ => match effective_launch {
            RendererMode::Cpu => s.renderer_status_cpu,
            RendererMode::Auto | RendererMode::Gpu => s.renderer_status_probing,
        },
    };
    let renderer_subtitle = match state.renderer_override {
        Some(RendererOverride::Env(_)) => match s.locale {
            ResolvedLocale::En => format!("{renderer_status} ({})", s.renderer_override_env),
            _ => format!("{renderer_status}（{}）", s.renderer_override_env),
        },
        Some(RendererOverride::Flag(_)) => match s.locale {
            ResolvedLocale::En => format!("{renderer_status} ({})", s.renderer_override_cli),
            _ => format!("{renderer_status}（{}）", s.renderer_override_cli),
        },
        None => renderer_status.to_string(),
    };
    let renderer_row = prism_setting_row_static(
        theme,
        &PrismSettingRowSpec::new("settings-renderer-row", s.renderer_engine_label)
            .subtitle(&renderer_subtitle)
            .glyph(HacGlyph::Monitor)
            .show_chevron(false),
        Some(prism_segmented_control(
            theme,
            "settings-renderer-seg",
            &[
                SegmentOption::new(s.renderer_mode_auto),
                SegmentOption::new(s.renderer_mode_gpu),
                SegmentOption::new(s.renderer_mode_cpu),
            ],
            state.saved_renderer.index(),
            false,
            |st: &mut HacAppState, idx| {
                st.set_renderer_mode(RendererMode::from_index(idx));
            },
        )),
    )
    .help(s.renderer_engine_desc);

    let appearance_opts_rows = vec![
        prism_switch_row(
            theme,
            "settings-oled-toggle",
            Some(HacGlyph::Tune),
            s.pure_black,
            None,
            state.settings.pure_black_dark,
            false,
            |st: &mut HacAppState| {
                st.settings.pure_black_dark = !st.settings.pure_black_dark;
                save_single_field(st, "pureBlackDark", false);
            },
        ),
        hairline_divider_inset(theme, 52.0, 18.0),
        lang_row,
    ];

    let appearance_opts_card = prism_grouped_card(theme, false, appearance_opts_rows);

    let appearance_group = col()
        .key("settings-sec-appearance")
        .w_full()
        .gap(12.0)
        .child(prism_group_label(theme, s.settings_appearance))
        .child(view_theme_mode_card(state, theme, s))
        .child(view_palette_section(state, theme, s))
        .child(appearance_opts_card);

    // --- GROUP 2: SYSTEM & PERFORMANCE ---
    let auto_lw = state.settings.auto_lightweight.unwrap_or(false);
    let lw_behavior_idx = usize::from(
        state
            .settings
            .lightweight_mode
            .as_deref()
            .is_some_and(|m| m.eq_ignore_ascii_case("CORE")),
    );
    let lw_delay_val = state
        .settings
        .lightweight_delay_sec
        .unwrap_or(60)
        .clamp(1, 3600);
    let lw_delay_display = format!("{lw_delay_val}s");

    let mut sys_rows: Vec<El> = vec![
        prism_switch_row(
            theme,
            "settings-autostart-toggle",
            Some(HacGlyph::Play),
            s.launch_at_login_label,
            None,
            state.autostart_enabled,
            false,
            |st: &mut HacAppState| {
                let next = !st.autostart_enabled;
                st.autostart_enabled = next;
                st.dispatch(AppCommand::SetAutostart(next));
                // SMAppService registration can require approval in System Settings.
                if st.platform != PlatformKind::MacOS {
                    st.settings.launch_at_login = next;
                    save_single_field(st, "launchAtLogin", false);
                }
            },
        ),
        hairline_divider_inset(theme, 52.0, 18.0),
        prism_switch_row(
            theme,
            "settings-autoconnect-toggle",
            Some(HacGlyph::Bolt),
            s.auto_connect_label,
            None,
            state.settings.auto_connect,
            false,
            |st: &mut HacAppState| {
                st.settings.auto_connect = !st.settings.auto_connect;
                save_single_field(st, "autoConnect", false);
            },
        ),
        hairline_divider_inset(theme, 52.0, 18.0),
        prism_switch_row(
            theme,
            "settings-close-tray-toggle",
            Some(HacGlyph::Apps),
            s.close_to_tray_label,
            None,
            state.settings.close_to_tray,
            false,
            |st: &mut HacAppState| {
                st.settings.close_to_tray = !st.settings.close_to_tray;
                save_single_field(st, "closeToTray", false);
            },
        ),
        hairline_divider_inset(theme, 52.0, 18.0),
        prism_switch_row(
            theme,
            "settings-start-min-toggle",
            Some(HacGlyph::Dashboard),
            s.start_minimized_label,
            None,
            state.settings.start_minimized,
            false,
            |st: &mut HacAppState| {
                st.settings.start_minimized = !st.settings.start_minimized;
                save_single_field(st, "startMinimized", false);
            },
        ),
        hairline_divider_inset(theme, 52.0, 18.0),
        prism_switch_row_detached(
            theme,
            "settings-auto-lw-toggle",
            Some(HacGlyph::Tune),
            s.auto_lightweight_label,
            None,
            auto_lw,
            false,
            auto_lw,
            |st: &mut HacAppState| {
                let next = !st.settings.auto_lightweight.unwrap_or(false);
                st.settings.auto_lightweight = Some(next);
                if next
                    && st
                        .settings
                        .lightweight_mode
                        .as_deref()
                        .unwrap_or("")
                        .is_empty()
                {
                    st.settings.lightweight_mode = Some("TRAY".to_string());
                }
                st.dispatch(AppCommand::SaveSettings {
                    settings: Box::new(st.settings.clone()),
                    fields: vec!["autoLightweight".into(), "lightweightMode".into()],
                    reload_if_running: false,
                });
            },
        ),
    ];

    if auto_lw {
        let lw_delay_title = s.lightweight_delay_label.to_string();
        let lw_sub = prism_inset_subcard_rows(
            theme,
            vec![
                prism_setting_row_static(
                    theme,
                    &PrismSettingRowSpec::new("settings-lw-behavior-row", s.lightweight_mode_label)
                        .show_chevron(false),
                    Some(prism_segmented_control_inset(
                        theme,
                        "settings-lw-seg",
                        &[
                            SegmentOption::new(s.lightweight_tray)
                                .with_tooltip(s.lightweight_tray_hint),
                            SegmentOption::new(s.lightweight_core)
                                .with_tooltip(s.lightweight_core_hint),
                        ],
                        lw_behavior_idx,
                        false,
                        |st: &mut HacAppState, idx| {
                            st.settings.lightweight_mode = Some(if idx == 1 {
                                "CORE".to_string()
                            } else {
                                "TRAY".to_string()
                            });
                            save_single_field(st, "lightweightMode", false);
                        },
                    )),
                ),
                prism_setting_row(
                    theme,
                    &PrismSettingRowSpec::new("settings-lw-delay-row", s.lightweight_delay_label)
                        .value_text(&lw_delay_display)
                        .show_chevron(true),
                    None,
                    move |st: &mut HacAppState| {
                        let cur = st
                            .settings
                            .lightweight_delay_sec
                            .unwrap_or(60)
                            .clamp(1, 3600);
                        st.open_settings_text_editor(SettingsTextEditorDraft {
                            target: SettingsTextTarget::LightweightDelay,
                            title: lw_delay_title.clone(),
                            value: cur.to_string(),
                            placeholder: "60".to_string(),
                            mono: true,
                            error: None,
                        });
                    },
                ),
            ],
        );
        sys_rows.push(lw_sub);
    }

    sys_rows.push(hairline_divider_inset(
        theme,
        if auto_lw { 18.0 } else { 52.0 },
        18.0,
    ));
    sys_rows.push(renderer_row);
    if state.renderer_recovered_notice {
        sys_rows.push(
            el().key("settings-renderer-recovered-wrap")
                .w_full()
                .px(18.0)
                .pb(12.0)
                .child(
                    inline_alert_banner(
                        theme,
                        AlertTone::Warning,
                        None,
                        s.renderer_recovered_notice,
                        None,
                    )
                    .key("settings-renderer-recovered"),
                ),
        );
    }
    if state.renderer_override.is_none() && state.saved_renderer != state.launch_renderer {
        let t = &theme.tokens;
        sys_rows.push(
            el().key("settings-renderer-restart-wrap")
                .w_full()
                .px(18.0)
                .pb(12.0)
                .child(
                    row()
                        .key("settings-renderer-restart-bar")
                        .w_full()
                        .px(14.0)
                        .py(10.0)
                        .gap(12.0)
                        .center_y()
                        .radius(14.0)
                        .continuous_corners()
                        .fill(t.block)
                        .child(
                            text(s.renderer_restart_to_apply)
                                .font(theme.ty.caption)
                                .color(t.text_muted)
                                .wrap()
                                .grow(1.0)
                                .shrink()
                                .min_w(0.0),
                        )
                        .child(prism_pill_button(
                            theme,
                            "settings-renderer-restart",
                            s.renderer_restart_btn,
                            Some(HacGlyph::Sync),
                            PrismButtonVariant::Primary,
                            PrismButtonSize::Sm,
                            false,
                            |st: &mut HacAppState| st.dispatch(AppCommand::RelaunchApp),
                        )),
                ),
        );
    }

    sys_rows.push(hairline_divider_inset(theme, 52.0, 18.0));
    sys_rows.push(view_privilege_compact_row(state, theme, s));
    if state.platform == PlatformKind::MacOS {
        append_mac_network_settings(&mut sys_rows, state, theme, s);
    }

    let system_group = col()
        .key("settings-sec-system")
        .w_full()
        .child(prism_group_label(theme, s.settings_system))
        .child(prism_grouped_card(theme, false, sys_rows));

    // --- GROUP 3: ABOUT & UPDATES (calm 3-row card) ---
    let upd_badge_str = if state.update_state.has_update {
        state
            .update_state
            .release
            .as_ref()
            .map(|r| format!("NEW v{}", r.latest_version))
            .unwrap_or_else(|| "NEW".to_string())
    } else {
        format!("v{}", state.app_version)
    };

    let about_rows = vec![
        prism_setting_row(
            theme,
            &PrismSettingRowSpec::new("settings-check-updates-row", s.updates_title)
                .glyph(HacGlyph::Update)
                .value_text(&upd_badge_str)
                .show_chevron(true),
            None,
            |st: &mut HacAppState| st.open_updates_tab(UpdateTab::App),
        ),
        hairline_divider_inset(theme, 52.0, 18.0),
        prism_switch_row(
            theme,
            "settings-auto-check-update",
            Some(HacGlyph::Sync),
            s.auto_check_update_label,
            None,
            state.settings.auto_check_update.unwrap_or(true),
            false,
            |st: &mut HacAppState| {
                let next = !st.settings.auto_check_update.unwrap_or(true);
                st.settings.auto_check_update = Some(next);
                save_single_field(st, "autoCheckUpdate", false);
            },
        ),
        hairline_divider_inset(theme, 52.0, 18.0),
        prism_setting_row(
            theme,
            &PrismSettingRowSpec::new("settings-mode-guide-btn", s.usage_guide_title)
                .glyph(HacGlyph::Help)
                .show_chevron(true),
            None,
            |st: &mut HacAppState| st.open_mode_guide(),
        ),
    ];

    let about_group = col()
        .key("settings-sec-about")
        .w_full()
        .child(prism_group_label(theme, s.settings_about))
        .child(prism_grouped_card(theme, false, about_rows));

    // --- GROUP 7: DATA & BACKUP (dedicated right-column bottom card balancing 2-col layout) ---
    let data_dir_row = prism_setting_row_static(
        theme,
        &PrismSettingRowSpec::new("settings-data-dir-row", s.settings_data_dir_label)
            .glyph(HacGlyph::Folder)
            .subtitle(&state.data_dir)
            .show_chevron(false),
        Some(
            row()
                .center_y()
                .gap(8.0)
                .child(prism_top_icon_button(
                    theme,
                    "settings-open-data-dir",
                    HacGlyph::Folder,
                    s.open_data_dir,
                    false,
                    false,
                    |st: &mut HacAppState| st.dispatch(AppCommand::OpenDataDir),
                ))
                .child(prism_pill_button(
                    theme,
                    "settings-custom-data-dir",
                    s.settings_data_dir_change,
                    None,
                    PrismButtonVariant::Secondary,
                    PrismButtonSize::Sm,
                    false,
                    |st: &mut HacAppState| st.open_data_dir_editor(),
                )),
        ),
    );

    let data_backup_rows = vec![
        data_dir_row,
        hairline_divider_inset(theme, 52.0, 18.0),
        prism_setting_row(
            theme,
            &PrismSettingRowSpec::new("settings-export-backup", s.export_backup_btn)
                .glyph(HacGlyph::Download)
                .show_chevron(true),
            None,
            |st: &mut HacAppState| st.dispatch(AppCommand::ExportBackup),
        ),
        hairline_divider_inset(theme, 52.0, 18.0),
        prism_setting_row(
            theme,
            &PrismSettingRowSpec::new("settings-import-backup-toggle", s.import_backup_btn)
                .glyph(HacGlyph::Clipboard)
                .show_chevron(true),
            None,
            |st: &mut HacAppState| st.open_backup_import(),
        ),
        hairline_divider_inset(theme, 52.0, 18.0),
        prism_setting_row(
            theme,
            &PrismSettingRowSpec::new("settings-preview-config", s.preview_config_btn)
                .glyph(HacGlyph::Code)
                .show_chevron(true),
            None,
            |st: &mut HacAppState| st.open_config_preview(),
        ),
    ];

    let data_backup_group = col()
        .key("settings-sec-data")
        .w_full()
        .child(prism_group_label(theme, s.settings_data_backup))
        .child(prism_grouped_card(theme, false, data_backup_rows));

    // --- GROUP 4: CORE & NETWORK ---
    let policy_mode_idx = usize::from(state.settings.policy_groups_enabled.unwrap_or(false));
    let proxy_mode_row = prism_setting_row_static(
        theme,
        &PrismSettingRowSpec::new("settings-proxy-mode-row", s.settings_proxy_mode)
            .glyph(HacGlyph::Route)
            .show_chevron(false),
        Some(prism_segmented_control(
            theme,
            "settings-proxy-mode-seg",
            &[
                SegmentOption::new(s.proxy_mode_node),
                SegmentOption::new(s.proxy_mode_policy),
            ],
            policy_mode_idx,
            false,
            |st: &mut HacAppState, idx| {
                let enabled = idx == 1;
                if enabled == st.settings.policy_groups_enabled.unwrap_or(false) {
                    return;
                }
                st.settings.policy_groups_enabled = Some(enabled);
                if enabled {
                    let has_nodes_only_sub = st.groups.iter().any(|g| {
                        g.group_type.eq_ignore_ascii_case("SUBSCRIPTION")
                            && !g
                                .import_mode
                                .as_deref()
                                .is_some_and(|m| m.eq_ignore_ascii_case("FULL_CONFIG"))
                            && !st
                                .policy_groups
                                .iter()
                                .any(|pg| pg.origin_group_id == Some(g.id))
                    });
                    if has_nodes_only_sub {
                        st.push_toast(
                            ToastTone::Info,
                            st.strings().policy_mode_sub_full_config_hint,
                        );
                    }
                }
                if enabled && st.policy_groups.is_empty() {
                    st.dispatch(AppCommand::ApplyDefaultPolicyGroups {
                        language: st.settings.language.clone(),
                    });
                } else {
                    save_single_field(st, "policyGroupsEnabled", true);
                }
            },
        )),
    );
    let mixed_port = if state.settings.mixed_port > 0 {
        state.settings.mixed_port
    } else {
        2080
    };
    let mixed_port_str = mixed_port.to_string();
    let tun_mtu = if state.settings.tun_mtu > 0 {
        state.settings.tun_mtu
    } else {
        9000
    };
    let tun_mtu_str = tun_mtu.to_string();

    let tun_stack_idx = match state
        .settings
        .tun_stack
        .trim()
        .to_ascii_lowercase()
        .as_str()
    {
        "gvisor" => 0,
        "mixed" => 1,
        _ => 2,
    };
    let ipv6_idx = match state
        .settings
        .ipv6_mode
        .trim()
        .to_ascii_uppercase()
        .as_str()
    {
        "ENABLE" => 1,
        "PREFER" => 2,
        "ONLY" => 3,
        _ => 0,
    };
    let ruleset_src_idx = usize::from(
        state
            .settings
            .rule_set_source
            .trim()
            .eq_ignore_ascii_case("GITHUB_FIRST"),
    );
    let cur_log_level = normalize_core_log_level(state.settings.core_log_level.as_deref());
    let log_level_opts = [
        PrismSelectOption::new("disabled", s.log_level_disabled),
        PrismSelectOption::new("error", "Error"),
        PrismSelectOption::new("warn", "Warn"),
        PrismSelectOption::new("info", "Info"),
        PrismSelectOption::new("debug", "Debug"),
    ];
    let log_level_select = prism_select(
        theme,
        "settings-core-log-level-select",
        s.settings_core_log_level,
        &log_level_opts,
        cur_log_level,
        state.is_popover_open("settings-core-log-level-select"),
        false,
        Placement::BottomEnd,
        |st: &mut HacAppState| st.toggle_popover("settings-core-log-level-select"),
        |st: &mut HacAppState, v: &str| {
            let next = normalize_core_log_level(Some(v));
            if normalize_core_log_level(st.settings.core_log_level.as_deref()) == next {
                return;
            }
            st.settings.core_log_level = Some(next.to_string());
            save_single_field(st, "coreLogLevel", true);
        },
        |st: &mut HacAppState| st.close_popover(),
        layer,
    );

    let mixed_port_title = s.mixed_port_label.to_string();
    let tun_mtu_title = s.tun_mtu_label.to_string();

    let mut core_rows = vec![
        proxy_mode_row,
        hairline_divider_inset(theme, 52.0, 18.0),
        prism_setting_row(
            theme,
            &PrismSettingRowSpec::new("settings-mixed-port-row", s.mixed_port_label)
                .glyph(HacGlyph::LocalProxy)
                .value_text(&mixed_port_str)
                .show_chevron(true),
            None,
            move |st: &mut HacAppState| {
                let cur = if st.settings.mixed_port > 0 {
                    st.settings.mixed_port
                } else {
                    2080
                };
                st.open_settings_text_editor(SettingsTextEditorDraft {
                    target: SettingsTextTarget::MixedPort,
                    title: mixed_port_title.clone(),
                    value: cur.to_string(),
                    placeholder: "2080".to_string(),
                    mono: true,
                    error: None,
                });
            },
        ),
        hairline_divider_inset(theme, 52.0, 18.0),
        prism_switch_row(
            theme,
            "settings-allow-lan",
            Some(HacGlyph::Connections),
            s.allow_lan_label,
            None,
            state.settings.allow_lan,
            false,
            |st: &mut HacAppState| {
                st.settings.allow_lan = !st.settings.allow_lan;
                save_single_field(st, "allowLan", true);
            },
        ),
    ];
    if state.tun_supported() {
        core_rows.extend([
            hairline_divider_inset(theme, 52.0, 18.0),
            prism_setting_row_static(
                theme,
                &PrismSettingRowSpec::new("settings-tun-stack-row", s.tun_stack_label)
                    .glyph(HacGlyph::Memory)
                    .show_chevron(false),
                Some(prism_segmented_control(
                    theme,
                    "settings-tun-stack-seg",
                    &[
                        SegmentOption::new(s.tun_stack_gvisor),
                        SegmentOption::new(s.tun_stack_mixed),
                        SegmentOption::new(s.tun_stack_system),
                    ],
                    tun_stack_idx,
                    false,
                    |st: &mut HacAppState, idx| {
                        st.settings.tun_stack = match idx {
                            0 => "gvisor".to_string(),
                            1 => "mixed".to_string(),
                            _ => "system".to_string(),
                        };
                        save_single_field(st, "tunStack", true);
                    },
                )),
            ),
            hairline_divider_inset(theme, 52.0, 18.0),
            prism_setting_row(
                theme,
                &PrismSettingRowSpec::new("settings-tun-mtu-row", s.tun_mtu_label)
                    .glyph(HacGlyph::Tune)
                    .value_text(&tun_mtu_str)
                    .show_chevron(true),
                None,
                move |st: &mut HacAppState| {
                    let cur = if st.settings.tun_mtu > 0 {
                        st.settings.tun_mtu
                    } else {
                        9000
                    };
                    st.open_settings_text_editor(SettingsTextEditorDraft {
                        target: SettingsTextTarget::TunMtu,
                        title: tun_mtu_title.clone(),
                        value: cur.to_string(),
                        placeholder: "9000".to_string(),
                        mono: true,
                        error: None,
                    });
                },
            ),
            hairline_divider_inset(theme, 52.0, 18.0),
            prism_switch_row(
                theme,
                "settings-strict-route",
                Some(HacGlyph::Route),
                s.strict_route_label,
                (state.platform == PlatformKind::MacOS).then_some(s.macos_strict_route),
                state.settings.strict_route,
                false,
                |st: &mut HacAppState| {
                    st.settings.strict_route = !st.settings.strict_route;
                    save_single_field(st, "strictRoute", true);
                },
            ),
        ]);
    }
    core_rows.extend([
        hairline_divider_inset(theme, 52.0, 18.0),
        prism_switch_row(
            theme,
            "settings-sniff",
            Some(HacGlyph::Search),
            s.sniff_label,
            None,
            state.settings.sniff_enabled,
            false,
            |st: &mut HacAppState| {
                st.settings.sniff_enabled = !st.settings.sniff_enabled;
                save_single_field(st, "sniffEnabled", true);
            },
        ),
        hairline_divider_inset(theme, 52.0, 18.0),
        prism_switch_row(
            theme,
            "settings-bypass-lan",
            Some(HacGlyph::Filter),
            s.bypass_lan_label,
            None,
            state.settings.bypass_lan,
            false,
            |st: &mut HacAppState| {
                let next = !st.settings.bypass_lan;
                st.settings.bypass_lan = next;
                st.settings.bypass_lan_in_core = next;
                st.dispatch(AppCommand::SaveSettings {
                    settings: Box::new(st.settings.clone()),
                    fields: vec!["bypassLan".into(), "bypassLanInCore".into()],
                    reload_if_running: true,
                });
            },
        ),
        hairline_divider_inset(theme, 52.0, 18.0),
        prism_setting_row_static(
            theme,
            &PrismSettingRowSpec::new("settings-ipv6-row", s.settings_ipv6_mode)
                .glyph(HacGlyph::Traffic)
                .show_chevron(false),
            Some(prism_segmented_control(
                theme,
                "settings-ipv6-seg",
                &[
                    SegmentOption::new(s.settings_ipv6_disable),
                    SegmentOption::new(s.settings_ipv6_enable),
                    SegmentOption::new(s.settings_ipv6_prefer),
                    SegmentOption::new(s.settings_ipv6_only),
                ],
                ipv6_idx,
                false,
                |st: &mut HacAppState, idx| {
                    st.settings.ipv6_mode = match idx {
                        1 => "ENABLE".to_string(),
                        2 => "PREFER".to_string(),
                        3 => "ONLY".to_string(),
                        _ => "DISABLE".to_string(),
                    };
                    save_single_field(st, "ipv6Mode", true);
                },
            )),
        ),
        hairline_divider_inset(theme, 52.0, 18.0),
        prism_setting_row_static(
            theme,
            &PrismSettingRowSpec::new("settings-ruleset-src-row", s.settings_rule_set_source)
                .glyph(HacGlyph::Cloud)
                .show_chevron(false),
            Some(prism_segmented_control(
                theme,
                "settings-ruleset-src-seg",
                &[SegmentOption::new("jsDelivr"), SegmentOption::new("GitHub")],
                ruleset_src_idx,
                false,
                |st: &mut HacAppState, idx| {
                    st.settings.rule_set_source = if idx == 1 {
                        "GITHUB_FIRST".to_string()
                    } else {
                        "JSDELIVR_FIRST".to_string()
                    };
                    save_single_field(st, "ruleSetSource", false);
                },
            )),
        ),
        hairline_divider_inset(theme, 52.0, 18.0),
        prism_setting_row_static(
            theme,
            &PrismSettingRowSpec::new("settings-core-log-level-row", s.settings_core_log_level)
                .glyph(HacGlyph::Logs)
                .show_chevron(false),
            Some(log_level_select),
        ),
    ]);
    let core_group = col()
        .key("settings-sec-core")
        .w_full()
        .child(prism_group_label(theme, s.settings_core))
        .child(prism_grouped_card(theme, false, core_rows));

    // --- GROUP 5: EXTERNAL CONTROLLER (Clash API + sing-box API Level-2 Detached Cards) ---
    let clash_on = state.settings.external_controller.enabled;
    let clash_host = state
        .settings
        .external_controller
        .host
        .as_deref()
        .filter(|h| !h.trim().is_empty())
        .unwrap_or("127.0.0.1");
    let clash_port = if state.settings.external_controller.port > 0 {
        state.settings.external_controller.port
    } else {
        9090
    };
    let clash_addr = format_host_port(clash_host, clash_port);
    let clash_secret_mask = if state.settings.external_controller.secret.trim().is_empty() {
        s.off_label
    } else {
        "••••••••"
    };
    let clash_panel_summary = summarize_panel_url(&state.settings.external_controller.panel_url, s);

    let native_on = state.settings.external_controller.native.enabled;
    let native_port = if state.settings.external_controller.native.port > 0 {
        state.settings.external_controller.native.port
    } else {
        9091
    };
    let native_addr = format!("127.0.0.1:{native_port}");
    let native_secret_mask = if state
        .settings
        .external_controller
        .native
        .secret
        .trim()
        .is_empty()
    {
        s.off_label
    } else {
        "••••••••"
    };

    let mut ctrl_rows: Vec<El> = vec![prism_switch_row_detached(
        theme,
        "settings-ctrl-enable",
        Some(HacGlyph::Tune),
        s.settings_clash_api,
        None,
        clash_on,
        false,
        clash_on,
        |st: &mut HacAppState| {
            let next = !st.settings.external_controller.enabled;
            let port = st.settings.external_controller.port;
            if next && st.mcp_uses_port(if port < 1024 { 9090 } else { port }) {
                st.push_toast(ToastTone::Error, st.strings().mcp_port_conflict);
                return;
            }
            st.settings.external_controller.enabled = next;
            if next {
                if st.settings.external_controller.port < 1024 {
                    st.settings.external_controller.port = 9090;
                }
                if st.settings.external_controller.secret.trim().is_empty() {
                    st.settings.external_controller.secret = generate_controller_secret_32();
                }
            }
            save_single_field(st, "externalController", true);
        },
    )];

    if clash_on {
        ctrl_rows.push(
            prism_inset_subcard_rows(
                theme,
                vec![
                    prism_setting_row(
                        theme,
                        &PrismSettingRowSpec::new("settings-clash-addr-row", s.controller_address)
                            .value_text(&clash_addr)
                            .show_chevron(true),
                        None,
                        |st: &mut HacAppState| {
                            let host = st
                                .settings
                                .external_controller
                                .host
                                .clone()
                                .filter(|h| !h.trim().is_empty())
                                .unwrap_or_else(|| "127.0.0.1".to_string());
                            let port = if st.settings.external_controller.port > 0 {
                                st.settings.external_controller.port
                            } else {
                                9090
                            };
                            st.open_controller_editor(ControllerEditorDraft {
                                kind: ControllerEditorKind::ClashPort,
                                host,
                                port: port.to_string(),
                                secret: st.settings.external_controller.secret.clone(),
                                panel_url: st.settings.external_controller.panel_url.clone(),
                                secret_revealed: false,
                                error: None,
                            });
                        },
                    ),
                    prism_setting_row(
                        theme,
                        &PrismSettingRowSpec::new("settings-clash-secret-row", s.controller_secret)
                            .value_text(clash_secret_mask)
                            .show_chevron(true),
                        None,
                        |st: &mut HacAppState| {
                            st.open_controller_editor(ControllerEditorDraft {
                                kind: ControllerEditorKind::ClashSecret,
                                host: st
                                    .settings
                                    .external_controller
                                    .host
                                    .clone()
                                    .unwrap_or_else(|| "127.0.0.1".to_string()),
                                port: st.settings.external_controller.port.to_string(),
                                secret: st.settings.external_controller.secret.clone(),
                                panel_url: st.settings.external_controller.panel_url.clone(),
                                secret_revealed: false,
                                error: None,
                            });
                        },
                    ),
                    prism_setting_row(
                        theme,
                        &PrismSettingRowSpec::new(
                            "settings-clash-panel-row",
                            s.settings_clash_panel_url,
                        )
                        .value_text(&clash_panel_summary)
                        .show_chevron(true),
                        None,
                        |st: &mut HacAppState| {
                            st.open_controller_editor(ControllerEditorDraft {
                                kind: ControllerEditorKind::ClashPanel,
                                host: st
                                    .settings
                                    .external_controller
                                    .host
                                    .clone()
                                    .unwrap_or_else(|| "127.0.0.1".to_string()),
                                port: st.settings.external_controller.port.to_string(),
                                secret: st.settings.external_controller.secret.clone(),
                                panel_url: st.settings.external_controller.panel_url.clone(),
                                secret_revealed: false,
                                error: None,
                            });
                        },
                    ),
                ],
            )
            .key("settings-clash-subcard"),
        );
    }

    ctrl_rows.push(
        hairline_divider_inset(theme, if clash_on { 18.0 } else { 52.0 }, 18.0)
            .key("settings-ctrl-divider"),
    );

    ctrl_rows.push(
        prism_switch_row_detached(
            theme,
            "settings-native-api-enable",
            Some(HacGlyph::Code),
            s.settings_singbox_api,
            None,
            native_on,
            false,
            native_on,
            |st: &mut HacAppState| {
                let next = !st.settings.external_controller.native.enabled;
                let port = st.settings.external_controller.native.port;
                if next && st.mcp_uses_port(if port < 1024 { 9091 } else { port }) {
                    st.push_toast(ToastTone::Error, st.strings().mcp_port_conflict);
                    return;
                }
                st.settings.external_controller.native.enabled = next;
                if next {
                    if st.settings.external_controller.native.port < 1024 {
                        st.settings.external_controller.native.port = 9091;
                    }
                    if st
                        .settings
                        .external_controller
                        .native
                        .secret
                        .trim()
                        .is_empty()
                    {
                        st.settings.external_controller.native.secret =
                            generate_controller_secret_32();
                    }
                }
                save_single_field(st, "externalController", true);
            },
        )
        .key("settings-native-api-row"),
    );

    if native_on {
        ctrl_rows.push(
            prism_inset_subcard_rows(
                theme,
                vec![
                    prism_setting_row(
                        theme,
                        &PrismSettingRowSpec::new("settings-native-port-row", s.controller_port)
                            .value_text(&native_addr)
                            .show_chevron(true),
                        None,
                        |st: &mut HacAppState| {
                            let port = if st.settings.external_controller.native.port > 0 {
                                st.settings.external_controller.native.port
                            } else {
                                9091
                            };
                            st.open_controller_editor(ControllerEditorDraft {
                                kind: ControllerEditorKind::NativePort,
                                host: "127.0.0.1".to_string(),
                                port: port.to_string(),
                                secret: st.settings.external_controller.native.secret.clone(),
                                panel_url: String::new(),
                                secret_revealed: false,
                                error: None,
                            });
                        },
                    ),
                    prism_setting_row(
                        theme,
                        &PrismSettingRowSpec::new(
                            "settings-native-secret-row",
                            s.controller_secret,
                        )
                        .value_text(native_secret_mask)
                        .show_chevron(true),
                        None,
                        |st: &mut HacAppState| {
                            st.open_controller_editor(ControllerEditorDraft {
                                kind: ControllerEditorKind::NativeSecret,
                                host: "127.0.0.1".to_string(),
                                port: st.settings.external_controller.native.port.to_string(),
                                secret: st.settings.external_controller.native.secret.clone(),
                                panel_url: String::new(),
                                secret_revealed: false,
                                error: None,
                            });
                        },
                    ),
                    prism_switch_row(
                        theme,
                        "settings-native-dashboard-toggle",
                        None,
                        s.settings_native_dashboard,
                        None,
                        state.settings.external_controller.native.dashboard,
                        false,
                        |st: &mut HacAppState| {
                            st.settings.external_controller.native.dashboard =
                                !st.settings.external_controller.native.dashboard;
                            save_single_field(st, "externalController", true);
                        },
                    ),
                ],
            )
            .key("settings-native-subcard"),
        );
    }

    let controller_group = col()
        .key("settings-sec-controller")
        .w_full()
        .child(prism_group_label(theme, s.controller_title))
        .child(prism_grouped_card(theme, false, ctrl_rows));

    // --- GROUP 6: DNS & SPEED TEST ---
    let remote_dns_val = if state.settings.remote_dns.trim().is_empty() {
        "https://1.1.1.1/dns-query"
    } else {
        state.settings.remote_dns.as_str()
    };
    let direct_dns_val = if state.settings.direct_dns.trim().is_empty() {
        "https://223.5.5.5/dns-query"
    } else {
        state.settings.direct_dns.as_str()
    };
    let url_test_url_val = if state.settings.url_test_url.trim().is_empty() {
        "https://www.gstatic.com/generate_204"
    } else {
        state.settings.url_test_url.as_str()
    };
    let url_test_conc = if state.settings.url_test_concurrency > 0 {
        state.settings.url_test_concurrency
    } else {
        6
    };
    let url_test_conc_str = url_test_conc.to_string();

    let remote_dns_title = s.remote_dns_label.to_string();
    let direct_dns_title = s.direct_dns_label.to_string();
    let url_test_title = s.settings_url_test_url.to_string();
    let url_conc_title = s.settings_url_test_concurrency.to_string();

    let dns_group_label = if is_en {
        "DNS & Speed Test"
    } else if is_tw {
        "DNS 與測速"
    } else {
        "DNS 与测速"
    };

    let dns_group = col()
        .key("settings-sec-dns")
        .w_full()
        .child(prism_group_label(theme, dns_group_label))
        .child(prism_grouped_card(
            theme,
            false,
            vec![
                prism_switch_row(
                    theme,
                    "settings-dns-routing",
                    Some(HacGlyph::Route),
                    s.settings_enable_dns_routing,
                    None,
                    state.settings.enable_dns_routing,
                    false,
                    |st: &mut HacAppState| {
                        st.settings.enable_dns_routing = !st.settings.enable_dns_routing;
                        save_single_field(st, "enableDnsRouting", true);
                    },
                ),
                hairline_divider_inset(theme, 52.0, 18.0),
                prism_switch_row(
                    theme,
                    "settings-fakedns",
                    Some(HacGlyph::Bolt),
                    s.enable_fake_dns_label,
                    (!state.tun_supported()).then_some(s.macos_unavailable),
                    state.settings.enable_fake_dns,
                    !state.tun_supported(),
                    |st: &mut HacAppState| {
                        st.settings.enable_fake_dns = !st.settings.enable_fake_dns;
                        save_single_field(st, "enableFakeDns", true);
                    },
                ),
                hairline_divider_inset(theme, 52.0, 18.0),
                prism_setting_row(
                    theme,
                    &PrismSettingRowSpec::new("settings-remote-dns-row", s.remote_dns_label)
                        .glyph(HacGlyph::Cloud)
                        .value_text(remote_dns_val)
                        .show_chevron(true),
                    None,
                    move |st: &mut HacAppState| {
                        let cur = if st.settings.remote_dns.trim().is_empty() {
                            "https://1.1.1.1/dns-query".to_string()
                        } else {
                            st.settings.remote_dns.clone()
                        };
                        st.open_settings_text_editor(SettingsTextEditorDraft {
                            target: SettingsTextTarget::RemoteDns,
                            title: remote_dns_title.clone(),
                            value: cur,
                            placeholder: "https://1.1.1.1/dns-query".to_string(),
                            mono: true,
                            error: None,
                        });
                    },
                ),
                hairline_divider_inset(theme, 52.0, 18.0),
                prism_setting_row(
                    theme,
                    &PrismSettingRowSpec::new("settings-direct-dns-row", s.direct_dns_label)
                        .glyph(HacGlyph::LocalProxy)
                        .value_text(direct_dns_val)
                        .show_chevron(true),
                    None,
                    move |st: &mut HacAppState| {
                        let cur = if st.settings.direct_dns.trim().is_empty() {
                            "https://223.5.5.5/dns-query".to_string()
                        } else {
                            st.settings.direct_dns.clone()
                        };
                        st.open_settings_text_editor(SettingsTextEditorDraft {
                            target: SettingsTextTarget::DirectDns,
                            title: direct_dns_title.clone(),
                            value: cur,
                            placeholder: "https://223.5.5.5/dns-query".to_string(),
                            mono: true,
                            error: None,
                        });
                    },
                ),
                hairline_divider_inset(theme, 52.0, 18.0),
                prism_setting_row(
                    theme,
                    &PrismSettingRowSpec::new("settings-url-test-row", s.settings_url_test_url)
                        .glyph(HacGlyph::Speed)
                        .value_text(url_test_url_val)
                        .show_chevron(true),
                    None,
                    move |st: &mut HacAppState| {
                        let cur = if st.settings.url_test_url.trim().is_empty() {
                            "https://www.gstatic.com/generate_204".to_string()
                        } else {
                            st.settings.url_test_url.clone()
                        };
                        st.open_settings_text_editor(SettingsTextEditorDraft {
                            target: SettingsTextTarget::UrlTestUrl,
                            title: url_test_title.clone(),
                            value: cur,
                            placeholder: "https://www.gstatic.com/generate_204".to_string(),
                            mono: true,
                            error: None,
                        });
                    },
                ),
                hairline_divider_inset(theme, 52.0, 18.0),
                prism_setting_row(
                    theme,
                    &PrismSettingRowSpec::new(
                        "settings-url-conc-row",
                        s.settings_url_test_concurrency,
                    )
                    .glyph(HacGlyph::Bolt)
                    .value_text(&url_test_conc_str)
                    .show_chevron(true),
                    None,
                    move |st: &mut HacAppState| {
                        let cur = if st.settings.url_test_concurrency > 0 {
                            st.settings.url_test_concurrency
                        } else {
                            6
                        };
                        st.open_settings_text_editor(SettingsTextEditorDraft {
                            target: SettingsTextTarget::UrlTestConcurrency,
                            title: url_conc_title.clone(),
                            value: cur.to_string(),
                            placeholder: "6".to_string(),
                            mono: true,
                            error: None,
                        });
                    },
                ),
            ],
        ));

    let agent_group = super::agent::view_group(state, theme, s, layer);
    let body = if two_col {
        // Fixed 2-column assignment (1:1 Electron SettingsPage spatial stability):
        // expanding Clash API, sing-box API, Auto-Lightweight, or AI Agent grows smoothly
        // within its own column and NEVER teleports cards across columns.
        let left_col = col()
            .key("settings-col-left")
            .grow(1.0)
            .shrink()
            .min_w(0.0)
            .gap(18.0)
            .child(appearance_group)
            .child(system_group)
            .child(data_backup_group)
            .child(about_group);

        let right_col = col()
            .key("settings-col-right")
            .grow(1.0)
            .shrink()
            .min_w(0.0)
            .gap(18.0)
            .child(core_group)
            .child(dns_group)
            .child(controller_group)
            .child(agent_group);

        row()
            .w_full()
            .gap(18.0)
            .items_start()
            .child(left_col)
            .child(right_col)
    } else {
        col()
            .w_full()
            .gap(18.0)
            .child(appearance_group)
            .child(system_group)
            .child(core_group)
            .child(dns_group)
            .child(controller_group)
            .child(agent_group)
            .child(data_backup_group)
            .child(about_group)
    };

    if state.settings_standalone {
        col().key("page-settings").w_full().gap(14.0).child(body)
    } else {
        let hdr = if show_embed_hdr {
            Some(prism_embedded_header(theme, s.nav_settings, None, vec![]))
        } else {
            None
        };
        col()
            .key("page-settings")
            .w_full()
            .h_full()
            .min_h(0.0)
            .child(prism_sticky_page_for(
                hdr,
                None,
                "settings-detail-scroll",
                body,
                is_gpu,
            ))
    }
}

/// Renders inline Markdown spans (`code` mono pills + **bold** emphasis) in a single native
/// wrapping `rune::rich` paragraph so numbered/bulleted clauses never split or overflow the card.
fn render_markdown_inline_line(theme: &HacTheme, raw: &str, base_color: Color) -> El {
    let t = &theme.tokens;
    let mut plain = String::with_capacity(raw.len());
    let mut spans: Vec<Span> = Vec::new();
    let mut rest = raw;

    while !rest.is_empty() {
        let next_code = rest.find('`');
        let next_bold = rest.find("**");
        if let Some(ci) = next_code
            && next_bold.is_none_or(|b| ci < b)
        {
            plain.push_str(&rest[..ci]);
            let after = &rest[ci + 1..];
            if let Some(end) = after.find('`') {
                let start_b = plain.len();
                plain.push_str(&after[..end]);
                let end_b = plain.len();
                if end_b > start_b {
                    spans.push(
                        Span::new(start_b, end_b)
                            .mono()
                            .color(t.primary)
                            .bg(t.primary_soft, 3.5),
                    );
                }
                rest = &after[end + 1..];
            } else {
                plain.push_str(&rest[ci..]);
                break;
            }
        } else if let Some(bi) = next_bold {
            plain.push_str(&rest[..bi]);
            let after = &rest[bi + 2..];
            if let Some(end) = after.find("**") {
                let start_b = plain.len();
                plain.push_str(&after[..end]);
                let end_b = plain.len();
                if end_b > start_b {
                    spans.push(Span::new(start_b, end_b).bold().color(t.text));
                }
                rest = &after[end + 2..];
            } else {
                plain.push_str(&rest[bi..]);
                break;
            }
        } else {
            plain.push_str(rest);
            break;
        }
    }

    rich(plain, spans)
        .font(theme.ty.caption)
        .color(base_color)
        .w_full()
        .min_w(0.0)
}

/// Renders lightweight formatted Markdown release notes (headings, primary bullet dots,
/// inline `` `code` `` mono pills, and `**bold**` spans; strips redundant leading `## 更新内容`).
fn render_markdown_release_notes(theme: &HacTheme, raw: &str) -> El {
    let t = &theme.tokens;
    let mut lines_col = col().w_full().gap(8.0);
    let mut first_heading_checked = false;

    for raw_line in raw.lines() {
        let line = raw_line.trim();
        if line.is_empty() {
            continue;
        }
        if let Some(h) = line
            .strip_prefix("### ")
            .or_else(|| line.strip_prefix("## "))
            .or_else(|| line.strip_prefix("# "))
        {
            let h_clean = h.trim().replace("**", "");
            if !first_heading_checked {
                first_heading_checked = true;
                let lower = h_clean.to_ascii_lowercase();
                if lower.contains("更新内容")
                    || lower.contains("更新说明")
                    || lower.contains("what's new")
                    || lower.contains("changelog")
                {
                    continue;
                }
            }
            lines_col = lines_col.child(
                text(h_clean)
                    .font(theme.ty.body_medium)
                    .color(t.text)
                    .wrap()
                    .w_full(),
            );
            continue;
        }
        first_heading_checked = true;
        if let Some(item) = line
            .strip_prefix("- ")
            .or_else(|| line.strip_prefix("* "))
            .or_else(|| line.strip_prefix("• "))
        {
            lines_col =
                lines_col.child(
                    row()
                        .w_full()
                        .gap(9.0)
                        .items_start()
                        .child(el().mt(7.0).size(5.0, 5.0).radius(2.5).fill(t.primary))
                        .child(el().grow(1.0).shrink().min_w(0.0).child(
                            render_markdown_inline_line(theme, item.trim(), t.text_muted),
                        )),
                );
        } else {
            lines_col = lines_col.child(render_markdown_inline_line(theme, line, t.text_muted));
        }
    }

    lines_col
}

/// Elevated card used on the Updates page:
/// - When `is_gpu` is `true`, keeps the frosted translucent glass surface (`alpha(0.78)`) +
///   rim highlight + soft ambient elevation shadow over the 60fps blurred backdrop.
/// - When `is_gpu` is `false` (CPU mode), uses opaque `t.card` + crisp `0.5pt` `t.card_border`
///   with zero blur-28/34 shadow or translucent alpha over-blending so `CpuPainter` hits fast
///   `ScrollBlit` reuse instead of re-shading hundreds of tiles per scroll frame.
fn updates_frosted_card(theme: &HacTheme, is_gpu: bool, children: Vec<El>) -> El {
    let t = &theme.tokens;
    if !is_gpu {
        return col()
            .w_full()
            .min_w(0.0)
            .padding(20.0)
            .gap(14.0)
            .radius(26.0)
            .continuous_corners()
            .fill(t.card)
            .border(0.5, t.card_border)
            .children(children);
    }

    let is_dark = theme.is_dark();
    let fill = if is_dark {
        Color::srgb(0x1C1C20).alpha(0.78)
    } else {
        Color::WHITE.alpha(0.78)
    };
    let rim = if is_dark {
        Color::WHITE.alpha(0.11)
    } else {
        Color::WHITE.alpha(0.88)
    };
    let elevation = if is_dark {
        Shadow {
            x: 0.0,
            y: 14.0,
            blur: 34.0,
            spread: 0.0,
            color: Color::BLACK.alpha(0.34),
            inset: false,
        }
    } else {
        Shadow {
            x: 0.0,
            y: 10.0,
            blur: 28.0,
            spread: 0.0,
            color: Color::srgb(0x0F172A).alpha(0.055),
            inset: false,
        }
    };
    col()
        .w_full()
        .min_w(0.0)
        .padding(20.0)
        .gap(14.0)
        .radius(26.0)
        .continuous_corners()
        .fill(fill)
        .border(1.0, rim)
        .box_shadow(elevation)
        .children(children)
}

fn extract_major_minor(version: &str) -> String {
    let base = version.trim().trim_start_matches(['v', 'V']);
    let core = base.split('-').next().unwrap_or(base);
    let mut parts = core.split('.');
    match (parts.next(), parts.next()) {
        (Some(maj), Some(min)) if !maj.is_empty() && !min.is_empty() => format!("{maj}.{min}"),
        _ => core.to_string(),
    }
}

pub fn view_updates(
    state: &HacAppState,
    theme: &HacTheme,
    s: &'static UiStrings,
    cx: &mut Cx<HacAppState>,
    _layer: &mut Vec<El>,
) -> El {
    let is_gpu = cx.renderer_kind().is_gpu();
    let stage_w = state.stage_width(cx.window_width());
    let show_embed_hdr = show_embedded_detail_header(state, stage_w);
    let upd = &state.update_state;
    let t = &theme.tokens;
    let checking = upd.phase == DesktopUpdatePhase::Checking;
    let downloading = upd.phase == DesktopUpdatePhase::Downloading;
    let paused = upd.phase == DesktopUpdatePhase::Paused;
    let verifying = upd.phase == DesktopUpdatePhase::Verifying;
    let ready = upd.phase == DesktopUpdatePhase::Ready;
    let installing = upd.phase == DesktopUpdatePhase::Installing;

    let release_page_url = upd
        .release
        .as_ref()
        .map(|r| r.html_url.clone())
        .filter(|u| !u.trim().is_empty())
        .unwrap_or_else(|| "https://github.com/hacrubin/HacBox/releases".to_string());

    let hdr_actions = vec![
        prism_top_icon_button(
            theme,
            "updates-open-release-url",
            HacGlyph::Link,
            s.updates_release_page,
            false,
            false,
            move |st: &mut HacAppState| {
                st.dispatch(AppCommand::OpenExternalUrl(release_page_url.clone()));
            },
        ),
        prism_top_icon_button(
            theme,
            "updates-check-now",
            HacGlyph::Sync,
            if checking {
                s.update_checking
            } else {
                s.check_updates_now
            },
            true,
            checking || downloading || verifying || installing,
            |st: &mut HacAppState| {
                st.updates_emblem_bounce_gen = st.updates_emblem_bounce_gen.wrapping_add(1);
                st.dispatch(AppCommand::CheckUpdates {
                    silent: false,
                    trigger: AutoCheckTrigger::Foreground,
                });
            },
        ),
    ];

    let tab_idx = usize::from(state.update_tab == UpdateTab::Core);
    let tabs_bar = row()
        .w_full()
        .justify_center()
        .child(
            col()
                .w_full()
                .max_w(460.0)
                .child(prism_segmented_control_glass(
                    theme,
                    "updates-tab-seg",
                    &[
                        SegmentOption::new(s.updates_tab_app),
                        SegmentOption::new(s.updates_tab_core),
                    ],
                    tab_idx,
                    true,
                    |st: &mut HacAppState, idx| {
                        st.update_tab = if idx == 1 {
                            UpdateTab::Core
                        } else {
                            UpdateTab::App
                        };
                    },
                )),
        );

    let tab_body = if state.update_tab == UpdateTab::Core {
        let sb_ver = if state.status.sing_box_version.trim().is_empty() {
            "--"
        } else {
            state.status.sing_box_version.as_str()
        };
        let target_key = DesktopTarget::current().feed_key();
        let ready_count = state.rule_sets.entries.iter().filter(|e| e.ready).count();
        let total_count = state.rule_sets.entries.len();

        let core_card = updates_frosted_card(
            theme,
            is_gpu,
            vec![
                row()
                    .w_full()
                    .center_y()
                    .gap(12.0)
                    .child(
                        el().size(40.0, 40.0)
                            .radius(13.0)
                            .continuous_corners()
                            .fill(t.primary_soft)
                            .center()
                            .child(hac_icon(HacGlyph::Memory, 20.0, t.primary, true)),
                    )
                    .child(
                        col()
                            .grow(1.0)
                            .shrink()
                            .min_w(0.0)
                            .gap(2.0)
                            .child(text("sing-box").font(theme.ty.card_title).color(t.text))
                            .child(
                                text(format!("v{sb_ver}  {target_key}"))
                                    .font(theme.ty.mono_sm)
                                    .color(t.text_muted),
                            ),
                    ),
                prism_inset_subcard_rows(
                    theme,
                    vec![prism_setting_row_static(
                        theme,
                        &PrismSettingRowSpec::new(
                            "updates-core-ver-row",
                            s.updates_current_version,
                        )
                        .value_text(&format!("v{sb_ver}"))
                        .show_chevron(false),
                        None,
                    )],
                ),
            ],
        );

        let rules_sub = if total_count > 0 {
            format!("{ready_count} / {total_count}")
        } else {
            s.rule_sets_manager_title.to_string()
        };
        let rules_card = updates_frosted_card(
            theme,
            is_gpu,
            vec![
                row()
                    .w_full()
                    .center_y()
                    .gap(12.0)
                    .child(
                        el().size(40.0, 40.0)
                            .radius(13.0)
                            .continuous_corners()
                            .fill(t.primary_soft)
                            .center()
                            .child(hac_icon(HacGlyph::RuleSets, 20.0, t.primary, true)),
                    )
                    .child(
                        col()
                            .grow(1.0)
                            .shrink()
                            .min_w(0.0)
                            .gap(2.0)
                            .child(
                                text(s.updates_core_rules_card)
                                    .font(theme.ty.card_title)
                                    .color(t.text),
                            )
                            .child(text(rules_sub).font(theme.ty.caption).color(t.text_muted)),
                    ),
                prism_pill_button(
                    theme,
                    "updates-update-rulesets-btn",
                    if state.updating_all_rulesets {
                        if s.locale == ResolvedLocale::En {
                            "Updating…"
                        } else {
                            "正在更新…"
                        }
                    } else {
                        s.updates_update_rulesets_now
                    },
                    Some(HacGlyph::Sync),
                    PrismButtonVariant::Secondary,
                    PrismButtonSize::Lg,
                    state.updating_all_rulesets,
                    |st: &mut HacAppState| st.dispatch(AppCommand::UpdateAllRuleSets),
                )
                .w_full(),
            ],
        );

        row().w_full().justify_center().pt(12.0).child(
            col()
                .w_full()
                .max_w(520.0)
                .gap(16.0)
                .child(core_card)
                .child(rules_card),
        )
    } else {
        let phase_headline = match upd.phase {
            DesktopUpdatePhase::Checking => s.update_checking.to_string(),
            DesktopUpdatePhase::Downloading => s.update_downloading.to_string(),
            DesktopUpdatePhase::Paused => s.updates_phase_paused.to_string(),
            DesktopUpdatePhase::Verifying => s.updates_phase_verifying.to_string(),
            DesktopUpdatePhase::Ready => s.update_ready_title.to_string(),
            DesktopUpdatePhase::Installing => s.updates_phase_installing.to_string(),
            DesktopUpdatePhase::Failed => s.updates_phase_failed.to_string(),
            DesktopUpdatePhase::Idle => {
                if upd.has_update {
                    upd.release
                        .as_ref()
                        .map(|r| format!("{} v{}", s.update_available_title, r.latest_version))
                        .unwrap_or_else(|| s.update_available_title.to_string())
                } else {
                    s.update_up_to_date.to_string()
                }
            }
        };

        let subline = if let Some(rel) = &upd.release
            && upd.has_update
        {
            let size_part = rel
                .update_asset
                .as_ref()
                .filter(|a| a.size > 0)
                .map(|a| format!(" ({})", format_bytes(a.size)))
                .unwrap_or_default();
            format!(
                "v{} → v{}{}",
                state.app_version, rel.latest_version, size_part
            )
        } else if upd.checked_at_ms > 0 {
            format!(
                "v{}  {}",
                state.app_version,
                format_timestamp_datetime(upd.checked_at_ms)
            )
        } else {
            format!(
                "v{}  {}",
                state.app_version,
                DesktopTarget::current().feed_key()
            )
        };

        let major_minor = extract_major_minor(&state.app_version);
        let new_ver_badge = if upd.has_update {
            upd.release
                .as_ref()
                .map(|r| format!("v{}", r.latest_version))
        } else {
            None
        };

        // Open floating hero directly over the atmospheric Plush-Glass backdrop (NO enclosing dark box!)
        let mut floating_hero = col()
            .key("updates-floating-hero")
            .w_full()
            .items_center()
            .gap(12.0)
            .pt(14.0)
            .pb(6.0)
            .child(hacbox_emblem_hero_interactive_for(
                theme,
                124.0,
                state.updates_emblem_bounce_gen,
                is_gpu,
                |st: &mut HacAppState| {
                    st.updates_emblem_bounce_gen = st.updates_emblem_bounce_gen.wrapping_add(1);
                },
            ))
            .child(hacbox_art_wordmark(
                theme,
                &major_minor,
                new_ver_badge.as_deref(),
            ))
            .child(
                col()
                    .w_full()
                    .items_center()
                    .gap(4.0)
                    .pt(2.0)
                    .child(
                        text(phase_headline)
                            .font(theme.ty.section_title)
                            .color(t.text),
                    )
                    .child(text(subline).font(theme.ty.mono_sm).color(t.text_muted)),
            );

        if let Some(err) = upd.error.as_deref().filter(|e| !e.trim().is_empty()) {
            let open_log_btn = prism_pill_button(
                theme,
                "updates-open-log-dir",
                s.updates_open_log_dir,
                Some(HacGlyph::Folder),
                PrismButtonVariant::Secondary,
                PrismButtonSize::Sm,
                false,
                |st: &mut HacAppState| st.dispatch(AppCommand::OpenDataDir),
            );
            floating_hero = floating_hero.child(
                col().w_full().max_w(480.0).child(
                    inline_alert_banner(
                        theme,
                        AlertTone::Danger,
                        Some(s.updates_error_title),
                        err,
                        Some(open_log_btn),
                    )
                    .key("updates-error-banner"),
                ),
            );
        }

        if downloading || paused || verifying || ready {
            let ratio = if upd.total_bytes > 0 {
                (upd.downloaded_bytes as f32 / upd.total_bytes as f32).clamp(0.0, 1.0)
            } else if ready {
                1.0
            } else {
                0.0
            };
            let route_str = match upd.via_proxy {
                Some(true) => s.updates_route_proxy,
                Some(false) => s.updates_route_direct,
                None => "",
            };
            let right_meta = if route_str.is_empty() {
                format_speed(upd.speed_bytes_per_sec)
            } else {
                format!("{route_str}  {}", format_speed(upd.speed_bytes_per_sec))
            };
            let mut transfer_col = col()
                .w_full()
                .max_w(360.0)
                .gap(6.0)
                .pt(2.0)
                .child(progress_bar(theme, ratio, true))
                .child(
                    row()
                        .w_full()
                        .justify_between()
                        .child(
                            text(format!(
                                "{} / {}",
                                format_bytes(upd.downloaded_bytes),
                                format_bytes(upd.total_bytes)
                            ))
                            .font(theme.ty.mono_sm)
                            .color(t.text_muted),
                        )
                        .child(text(right_meta).font(theme.ty.mono_sm).color(t.text_muted)),
                );
            if ready && upd.sha256_verified == Some(true) {
                transfer_col = transfer_col.child(
                    row()
                        .w_full()
                        .justify_center()
                        .center_y()
                        .gap(6.0)
                        .child(hac_icon(HacGlyph::Check, 13.0, t.green, false))
                        .child(
                            text(s.updates_sha256_verified)
                                .font(theme.ty.caption_medium)
                                .color(t.green),
                        ),
                );
            }
            floating_hero = floating_hero.child(transfer_col);
        }

        // Centered 360pt floating Pill CTA
        let primary_cta = if downloading {
            prism_pill_button(
                theme,
                "updates-pause-btn",
                s.updates_pause_btn,
                Some(HacGlyph::Pause),
                PrismButtonVariant::Secondary,
                PrismButtonSize::Lg,
                false,
                |st: &mut HacAppState| st.dispatch(AppCommand::PauseUpdate),
            )
            .w_full()
        } else if paused {
            prism_pill_button(
                theme,
                "updates-resume-btn",
                s.updates_resume_btn,
                Some(HacGlyph::Play),
                PrismButtonVariant::Primary,
                PrismButtonSize::Lg,
                false,
                |st: &mut HacAppState| st.dispatch(AppCommand::DownloadUpdate),
            )
            .w_full()
        } else if ready {
            prism_pill_button(
                theme,
                "updates-install-btn",
                s.update_install_action,
                Some(HacGlyph::Check),
                PrismButtonVariant::Primary,
                PrismButtonSize::Lg,
                false,
                |st: &mut HacAppState| st.dispatch(AppCommand::ApplyUpdate),
            )
            .w_full()
        } else if upd.has_update {
            prism_pill_button(
                theme,
                "updates-download-btn",
                s.update_download_action,
                Some(HacGlyph::Download),
                PrismButtonVariant::Primary,
                PrismButtonSize::Lg,
                checking || verifying || installing,
                |st: &mut HacAppState| st.dispatch(AppCommand::DownloadUpdate),
            )
            .w_full()
        } else {
            prism_pill_button(
                theme,
                "updates-hero-check",
                if checking {
                    s.update_checking
                } else {
                    s.check_updates_now
                },
                Some(HacGlyph::Sync),
                PrismButtonVariant::Primary,
                PrismButtonSize::Lg,
                checking || verifying || installing,
                |st: &mut HacAppState| {
                    st.updates_emblem_bounce_gen = st.updates_emblem_bounce_gen.wrapping_add(1);
                    st.dispatch(AppCommand::CheckUpdates {
                        silent: false,
                        trigger: AutoCheckTrigger::Foreground,
                    });
                },
            )
            .w_full()
        };

        floating_hero = floating_hero.child(col().w_full().max_w(360.0).pt(4.0).child(primary_cta));

        if downloading || paused {
            floating_hero = floating_hero.child(prism_pill_button(
                theme,
                "updates-cancel-btn",
                s.cancel,
                None,
                PrismButtonVariant::Ghost,
                PrismButtonSize::Sm,
                false,
                |st: &mut HacAppState| st.dispatch(AppCommand::CancelUpdate),
            ));
        } else if ready {
            floating_hero = floating_hero.child(prism_pill_button(
                theme,
                "updates-cancel-btn",
                s.updates_clear_cache_btn,
                None,
                PrismButtonVariant::Ghost,
                PrismButtonSize::Sm,
                false,
                |st: &mut HacAppState| st.dispatch(AppCommand::CancelUpdate),
            ));
        } else if upd.has_update
            && let Some(rel) = &upd.release
        {
            let ver = rel.latest_version.clone();
            floating_hero = floating_hero.child(prism_pill_button(
                theme,
                "updates-skip-version",
                s.update_skip_version,
                None,
                PrismButtonVariant::Ghost,
                PrismButtonSize::Sm,
                false,
                move |st: &mut HacAppState| {
                    st.dispatch(AppCommand::DismissUpdateVersion(ver.clone()));
                    st.push_toast(ToastTone::Info, format!("{} v{ver}", s.update_skip_version));
                },
            ));
        }

        let mut col_inner = col().w_full().max_w(520.0).gap(18.0).child(floating_hero);

        if let Some(rel) = &upd.release
            && !rel.release_notes.trim().is_empty()
        {
            let ver_pill_fill = if theme.is_dark() {
                Color::WHITE.alpha(0.09)
            } else {
                Color::WHITE.alpha(0.68)
            };
            let ver_pill_rim = if theme.is_dark() {
                Color::WHITE.alpha(0.14)
            } else {
                Color::WHITE.alpha(0.88)
            };
            let ver_pill = el()
                .px(10.0)
                .py(3.0)
                .radius(t.radii.pill)
                .fill(ver_pill_fill)
                .border(1.0, ver_pill_rim)
                .child(
                    text(format!("v{}", rel.latest_version))
                        .font(theme.ty.mono_sm)
                        .color(t.text_muted)
                        .single_line(),
                );
            col_inner = col_inner.child(
                updates_frosted_card(
                    theme,
                    is_gpu,
                    vec![
                        row()
                            .w_full()
                            .center_y()
                            .justify_between()
                            .gap(8.0)
                            .child(
                                text(s.startup_update_notes_label)
                                    .font(theme.ty.card_title)
                                    .color(t.text),
                            )
                            .child(ver_pill),
                        hairline_divider(theme),
                        render_markdown_release_notes(theme, &rel.release_notes),
                    ],
                )
                .key("updates-release-card"),
            );
        }

        row().w_full().justify_center().child(col_inner)
    };

    let top_hdr = if show_embed_hdr {
        prism_embedded_header(theme, s.updates_title, None, hdr_actions)
    } else {
        row()
            .w_full()
            .justify_end()
            .center_y()
            .gap(8.0)
            .children(hdr_actions)
    };

    if is_gpu {
        let fg = col()
            .w_full()
            .h_full()
            .min_h(0.0)
            .px(20.0)
            .pt(14.0)
            .gap(12.0)
            .child(el().w_full().shrink_by(0.0).child(top_hdr))
            .child(el().w_full().shrink_by(0.0).child(tabs_bar))
            .child(
                col()
                    .key("updates-body-scroll")
                    .w_full()
                    .h(0.0)
                    .grow(1.0)
                    .shrink()
                    .min_h(0.0)
                    .scroll(ScrollSpec::default())
                    .scroll_fade(prism_top_scroll_fade_for(true))
                    .child(col().w_full().pt(4.0).pb(28.0).child(tab_body)),
            );

        col()
            .key("page-updates")
            .w_full()
            .h_full()
            .min_h(0.0)
            .radius(24.0)
            .continuous_corners()
            .clip_rounded(24.0)
            .fill(t.page)
            .child(updates_atmospheric_backdrop_for(theme, true))
            .child(fg)
    } else {
        // CPU mode: keep `updates-body-scroll` opaque (`t.page`) and host the static atmospheric
        // Plush-Glass wash + header + tabs + hero together inside the scrolling content so:
        // 1. At rest, the rounded 24pt card is visually seamless from top header through release
        //    notes (zero hard horizontal seam below the tab bar) with 0% idle CPU.
        // 2. While scrolling, every pixel in `updates-body-scroll` translates rigidly by `(0, dy)`,
        //    unlocking 100% `CpuPainter` `ScrollBlit` reuse instead of re-rasterizing over a
        //    pinned background image (`0/24` blits).
        let scroll_content = col()
            .key("updates-scroll-content")
            .w_full()
            .min_h(680.0)
            .fill(t.page)
            .child(
                el().key("updates-cpu-hero-backdrop")
                    .pin(Some(0.0), Some(0.0), Some(0.0), None)
                    .h(680.0)
                    .clip_rounded(0.0)
                    .a11y_hidden()
                    .child(updates_atmospheric_backdrop_for(theme, false)),
            )
            .child(
                col()
                    .w_full()
                    .px(20.0)
                    .pt(14.0)
                    .pb(28.0)
                    .gap(12.0)
                    .child(top_hdr)
                    .child(tabs_bar)
                    .child(col().w_full().pt(4.0).child(tab_body)),
            );

        col()
            .key("page-updates")
            .w_full()
            .h_full()
            .min_h(0.0)
            .radius(24.0)
            .continuous_corners()
            .clip_rounded(24.0)
            .fill(t.page)
            .child(
                col()
                    .key("updates-body-scroll")
                    .w_full()
                    .h_full()
                    .min_h(0.0)
                    .fill(t.page)
                    .scroll(ScrollSpec::default())
                    .scroll_fade(prism_top_scroll_fade_for(false))
                    .child(scroll_content),
            )
    }
}

/// Zero-WebView native sing-box Dashboard status & browser launcher card
/// (rendered inside Tools Group 1 whenever `external_controller.native.enabled && dashboard`).
pub fn view_singbox_dashboard(
    state: &HacAppState,
    theme: &HacTheme,
    s: &'static UiStrings,
    cx: &mut Cx<HacAppState>,
    _layer: &mut Vec<El>,
) -> El {
    let is_gpu = cx.renderer_kind().is_gpu();
    let stage_w = state.stage_width(cx.window_width());
    let show_embed_hdr = show_embedded_detail_header(state, stage_w);
    let t = &theme.tokens;
    let native_cfg = &state.settings.external_controller.native;
    let enabled = native_cfg.enabled && native_cfg.dashboard;
    let dash_url = state.singbox_dashboard_url();

    let (title, desc, badge_text, badge_tone, cta) = if !enabled {
        (
            s.sb_dash_disabled_title,
            s.sb_dash_browser_hint,
            s.off_label,
            StatusTone::Neutral,
            Some(prism_pill_button(
                theme,
                "sbdash-go-settings",
                s.sb_dash_go_settings,
                Some(HacGlyph::Settings),
                PrismButtonVariant::Primary,
                PrismButtonSize::Md,
                false,
                |st: &mut HacAppState| {
                    if st.is_standalone_subpage() {
                        st.open_standalone_subpage(NavPage::Settings);
                    } else {
                        st.navigate(NavPage::Settings);
                    }
                },
            )),
        )
    } else if matches!(
        state.status.state,
        CoreState::Starting | CoreState::Stopping
    ) {
        (
            s.sb_dash_connecting,
            s.sb_dash_browser_hint,
            s.status_connecting,
            StatusTone::Info,
            None,
        )
    } else if state.status.state != CoreState::Running {
        (
            s.sb_dash_core_stopped,
            s.sb_dash_browser_hint,
            s.status_disconnected,
            StatusTone::Neutral,
            Some(prism_pill_button(
                theme,
                "sbdash-connect",
                s.dashboard_action_connect,
                Some(HacGlyph::Play),
                PrismButtonVariant::Primary,
                PrismButtonSize::Md,
                false,
                |st: &mut HacAppState| st.dispatch(AppCommand::ToggleConnect),
            )),
        )
    } else if dash_url.is_none() {
        (
            s.sb_dash_not_ready,
            s.sb_dash_browser_hint,
            s.sb_dash_degraded_tag,
            StatusTone::Warning,
            Some(prism_pill_button(
                theme,
                "sbdash-go-settings",
                s.sb_dash_go_settings,
                Some(HacGlyph::Settings),
                PrismButtonVariant::Secondary,
                PrismButtonSize::Md,
                false,
                |st: &mut HacAppState| {
                    if st.is_standalone_subpage() {
                        st.open_standalone_subpage(NavPage::Settings);
                    } else {
                        st.navigate(NavPage::Settings);
                    }
                },
            )),
        )
    } else {
        (
            s.nav_singbox_dashboard,
            s.sb_dash_browser_hint,
            s.sb_dash_connected_tag,
            StatusTone::Success,
            Some(prism_pill_button(
                theme,
                "sbdash-open-browser",
                s.sb_dash_open_browser,
                Some(HacGlyph::Link),
                PrismButtonVariant::Primary,
                PrismButtonSize::Md,
                false,
                |st: &mut HacAppState| st.dispatch(AppCommand::OpenSingBoxDashboard),
            )),
        )
    };

    let mut card_children: Vec<El> = vec![
        col()
            .w_full()
            .items_center()
            .gap(10.0)
            .pt(6.0)
            .child(
                el().size(52.0, 52.0)
                    .radius(16.0)
                    .continuous_corners()
                    .fill(t.primary_soft)
                    .center()
                    .child(hac_icon(HacGlyph::Monitor, 24.0, t.primary, true)),
            )
            .child(status_badge(theme, badge_text, badge_tone))
            .child(text(title).font(theme.ty.section_title).color(t.text))
            .child(text(desc).font(theme.ty.caption).color(t.text_muted).wrap()),
    ];

    if let Some(api_origin) = state.singbox_api_origin() {
        let url_copy = api_origin.clone();
        let secret_copy = native_cfg.secret.clone();
        let mut info_rows = vec![prism_setting_row(
            theme,
            &PrismSettingRowSpec::new("sbdash-copy-url", s.sb_dash_api_url_label)
                .show_chevron(false),
            Some(
                row()
                    .center_y()
                    .gap(8.0)
                    .child(
                        text(api_origin)
                            .font(theme.ty.mono_sm)
                            .color(t.text_muted)
                            .single_line(),
                    )
                    .child(hac_icon(HacGlyph::Copy, 14.0, t.text_faint, false)),
            ),
            move |st: &mut HacAppState, tx: &mut Tx| {
                st.copy_text_with_toast(tx, url_copy.clone());
            },
        )];
        if !secret_copy.trim().is_empty() {
            info_rows.push(prism_setting_row(
                theme,
                &PrismSettingRowSpec::new("sbdash-copy-secret", s.controller_secret)
                    .show_chevron(false),
                Some(
                    row()
                        .center_y()
                        .gap(8.0)
                        .child(
                            text("••••••••")
                                .font(theme.ty.mono_sm)
                                .color(t.text_muted)
                                .single_line(),
                        )
                        .child(hac_icon(HacGlyph::Copy, 14.0, t.text_faint, false)),
                ),
                move |st: &mut HacAppState, tx: &mut Tx| {
                    st.copy_text_with_toast(tx, secret_copy.clone());
                },
            ));
        }
        card_children.push(prism_inset_subcard_rows(theme, info_rows));
    }

    if let Some(btn) = cta {
        card_children.push(row().w_full().justify_center().child(btn));
    }

    let hdr_actions = if state.singbox_dashboard_url().is_some() {
        vec![prism_top_icon_button(
            theme,
            "sbdash-hdr-open",
            HacGlyph::Link,
            s.sb_dash_open_browser,
            false,
            false,
            |st: &mut HacAppState| st.dispatch(AppCommand::OpenSingBoxDashboard),
        )]
    } else {
        vec![]
    };

    let hdr = if show_embed_hdr {
        Some(prism_embedded_header(
            theme,
            s.nav_singbox_dashboard,
            None,
            hdr_actions,
        ))
    } else {
        None
    };
    let card_body = row().w_full().justify_center().pt(12.0).child(
        col()
            .w_full()
            .max_w(440.0)
            .child(prism_card(theme, card_children)),
    );
    col()
        .key("page-singbox-dashboard")
        .w_full()
        .h_full()
        .min_h(0.0)
        .child(prism_sticky_page_for(
            hdr,
            None,
            "singbox-dash-scroll",
            card_body,
            is_gpu,
        ))
}

#[cfg(test)]
mod tests {
    use std::sync::mpsc;

    use super::*;
    use crate::app_state::LaunchOptions;
    use crate::commands::CommandBus;
    use hacbox_ui::{Locale, PaletteId, ResolvedAppearance, strings};
    use rune::{Env, Runtime};

    fn settings_row_view(s: &HacAppState, _cx: &mut Cx<HacAppState>) -> El {
        let theme = HacTheme::from_resolved(ResolvedAppearance::Light, PaletteId::Blue);
        let ui = view_privilege_compact_row(s, &theme, strings(Locale::ZhCn));
        rune_kit::root(
            col().key("priv-test-root").w_full().h_full().child(ui),
            vec![],
        )
    }

    #[test]
    fn windows_privilege_row_uses_tun_ready_and_omits_redundant_green_ready_text() {
        let (tx, _rx) = mpsc::channel();
        let mut st = HacAppState::new(
            CommandBus::new(tx),
            LaunchOptions::default(),
            "0.3.0".to_string(),
            "C:\\Temp\\hacbox".to_string(),
        );
        st.platform = PlatformKind::Windows;

        // 1. Not installed -> primary "安装服务" button only, no status label.
        st.privilege.service_installed = false;
        st.privilege.service_running = false;
        st.privilege.tun_ready = false;
        st.privilege.is_elevated = false;
        let mut rt = Runtime::new(st, settings_row_view, (640.0, 120.0), Env::new(false, 1.0));
        rt.frame(0.0);
        assert!(rt.find("priv-install-btn").is_some());
        assert!(rt.find("priv-uninstall-btn").is_none());
        let texts_uninstalled: Vec<String> =
            rt.elements().into_iter().filter_map(|e| e.text).collect();
        assert!(
            !texts_uninstalled
                .iter()
                .any(|t| t.contains("已就绪") || t.contains("未授权"))
        );

        // 2. Installed & SCM running from another HacBox path, but preview core tun_ready == false
        //    -> must NOT falsely report ready; must show amber "需更新" + primary update button!
        rt.update(|s, _| {
            s.privilege.service_installed = true;
            s.privilege.service_running = true;
            s.privilege.tun_ready = false;
        });
        rt.frame(0.0);
        assert!(rt.find("priv-install-btn").is_some());
        assert!(rt.find("priv-uninstall-btn").is_none());
        let texts_mismatch: Vec<String> =
            rt.elements().into_iter().filter_map(|e| e.text).collect();
        assert!(texts_mismatch.iter().any(|t| t == "需更新"));
        assert!(!texts_mismatch.iter().any(|t| t == "已就绪"));

        // 3. Connected & tun_ready == true -> danger "卸载服务" button ONLY, NO green "已就绪" text!
        rt.update(|s, _| {
            s.privilege.tun_ready = true;
        });
        rt.frame(0.0);
        assert!(rt.find("priv-uninstall-btn").is_some());
        assert!(rt.find("priv-install-btn").is_none());
        let texts_ready: Vec<String> = rt.elements().into_iter().filter_map(|e| e.text).collect();
        assert!(!texts_ready.iter().any(|t| t == "已就绪"));
    }

    #[test]
    fn settings_core_log_level_and_v01_policy_mode_toast() {
        use hacbox_core_client::ProxyGroup;

        let (tx, rx) = mpsc::channel();
        let mut st = HacAppState::new(
            CommandBus::new(tx),
            LaunchOptions::default(),
            "0.3.2".to_string(),
            "C:\\Temp\\hacbox".to_string(),
        );
        st.settings.language = "en".into();
        st.settings.policy_groups_enabled = Some(false);
        st.groups.push(ProxyGroup {
            id: 1,
            name: "Main Sub".into(),
            group_type: "SUBSCRIPTION".into(),
            import_mode: Some("NODES_ONLY".into()),
            ..Default::default()
        });

        fn full_settings_view(s: &HacAppState, cx: &mut Cx<HacAppState>) -> El {
            let theme = HacTheme::from_resolved(ResolvedAppearance::Light, PaletteId::Blue);
            let mut layer = Vec::new();
            let ui = view_settings(s, &theme, strings(Locale::En), cx, &mut layer);
            rune_kit::root(
                col().key("settings-test-root").w_full().h_full().child(ui),
                layer,
            )
        }

        let mut rt = Runtime::new(
            st,
            full_settings_view,
            (1100.0, 900.0),
            Env::new(false, 1.0),
        );
        rt.frame(0.0);
        assert!(rt.find("settings-core-log-level-select").is_some());

        // Toggle Policy Groups ON with existing NODES_ONLY subscription -> emits concise hint toast.
        let (px, py) = rt
            .find("settings-proxy-mode-seg-1")
            .expect("missing Policy mode segment");
        rt.pointer_down(px, py);
        rt.pointer_up(px, py);
        rt.frame(0.05);
        assert_eq!(rt.state.settings.policy_groups_enabled, Some(true));
        assert!(
            rt.state
                .toasts
                .items()
                .iter()
                .any(|t| t.message == strings(Locale::En).policy_mode_sub_full_config_hint),
            "expected V-01 Full Config hint toast"
        );
        while rx.try_recv().is_ok() {}

        // Open Core Log Level dropdown and pick "disabled".
        let (lx, ly) = rt
            .find("settings-core-log-level-select")
            .expect("missing log level select");
        rt.pointer_down(lx, ly);
        rt.pointer_up(lx, ly);
        rt.frame(0.05);
        let (dx, dy) = rt
            .find("settings-core-log-level-select-opt-0")
            .expect("missing disabled option");
        rt.pointer_down(dx, dy);
        rt.pointer_up(dx, dy);
        rt.frame(0.05);
        assert_eq!(
            rt.state.settings.core_log_level.as_deref(),
            Some("disabled")
        );
        match rx.try_recv().expect("must dispatch SaveSettings") {
            AppCommand::SaveSettings {
                settings,
                fields,
                reload_if_running,
            } => {
                assert_eq!(settings.core_log_level.as_deref(), Some("disabled"));
                assert_eq!(fields, vec!["coreLogLevel".to_string()]);
                assert!(reload_if_running);
            }
            other => panic!("unexpected command: {other:?}"),
        }
    }
}
