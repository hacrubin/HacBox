//! Settings & Desktop Self-Updater screens (1:1 Electron `SettingsPage.tsx` Prism grouped layout).

use std::time::{SystemTime, UNIX_EPOCH};

use hacbox_linux_runtime::{
    LinuxPrivilegeEnvironment, LinuxPrivilegeHint, evaluate_linux_privilege_hint,
};
use hacbox_platform::{DesktopTarget, PlatformKind};
use hacbox_ui::{
    AlertTone, DashboardStyleKind, HacGlyph, HacTheme, PaletteId, Placement, PrismButtonSize,
    PrismButtonVariant, PrismSelectOption, PrismSettingRowSpec, ResolvedLocale, SegmentOption,
    StatusTone, TextFieldSpec, ThemeAppearance, ToastTone, UiStrings, chip_row,
    color_swatch_button, dashboard_style_card, filter_chip, format_bytes, format_speed,
    format_timestamp_datetime, hac_icon, hairline_divider, hairline_divider_inset,
    inline_alert_banner, key_value_row, labeled_password_input, labeled_text_input,
    labeled_textarea, prism_card, prism_group_label, prism_grouped_card, prism_pill_button,
    prism_segmented_control, prism_select, prism_setting_row, prism_setting_row_static,
    prism_switch_row, prism_toolbar, prism_top_icon_button, progress_bar, section_header_icon,
    status_badge, theme_mode_preview_tile,
};
use hacbox_updater::{AutoCheckTrigger, DesktopUpdatePhase};
use rune::{Cx, El, ScrollSpec, Tx, col, el, row, text};

use crate::app_state::{ActiveModal, DashboardStyle, HacAppState, OverridesDraft};
use crate::commands::AppCommand;

fn generate_controller_secret() -> String {
    let nanos = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_nanos())
        .unwrap_or(0x9E37_79B9_7F4A_7C15);
    let mix = nanos ^ (nanos.rotate_left(37).wrapping_mul(0x517C_C1B7_2722_0A95));
    format!("{mix:024x}")
}

fn save_single_field(st: &HacAppState, field: &str, reload_if_running: bool) {
    st.dispatch(AppCommand::SaveSettings {
        settings: Box::new(st.settings.clone()),
        fields: vec![field.to_string()],
        reload_if_running,
    });
}

fn view_theme_mode_card(state: &HacAppState, theme: &HacTheme, s: &'static UiStrings) -> El {
    let cur = state.settings.theme_mode.trim().to_ascii_uppercase();
    let is_light = cur == "LIGHT";
    let is_dark = cur == "DARK";
    let is_system = !is_light && !is_dark;
    let oled = state.settings.pure_black_dark;

    let tiles = row()
        .w_full()
        .gap(12.0)
        .child(theme_mode_preview_tile(
            theme,
            "settings-theme-system",
            ThemeAppearance::System,
            s.theme_system,
            oled,
            is_system,
            |st: &mut HacAppState| {
                st.settings.theme_mode = "SYSTEM".to_string();
                save_single_field(st, "themeMode", false);
            },
        ))
        .child(theme_mode_preview_tile(
            theme,
            "settings-theme-light",
            ThemeAppearance::Light,
            s.theme_light,
            false,
            is_light,
            |st: &mut HacAppState| {
                st.settings.theme_mode = "LIGHT".to_string();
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
            |st: &mut HacAppState| {
                st.settings.theme_mode = "DARK".to_string();
                save_single_field(st, "themeMode", false);
            },
        ));

    prism_card(theme, vec![tiles])
}

fn view_palette_card(state: &HacAppState, theme: &HacTheme, s: &'static UiStrings) -> El {
    let active_idx = state.settings.seed_color_index.clamp(0, 7) as usize;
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

    prism_card(
        theme,
        vec![
            section_header_icon(theme, Some(HacGlyph::Brand), s.accent_color, None),
            swatches,
        ],
    )
}

fn view_dashboard_style_card(state: &HacAppState, theme: &HacTheme, s: &'static UiStrings) -> El {
    let current = state.dashboard_style.to_kind();
    let make_card = |kind: DashboardStyleKind| {
        let key = format!("settings-dash-style-{}", kind.as_id().to_ascii_lowercase());
        dashboard_style_card(
            theme,
            kind,
            kind.label(s),
            current == kind,
            key,
            move |st: &mut HacAppState| {
                let next = DashboardStyle::from_kind(kind);
                st.dashboard_style = next;
                st.settings.dashboard_style = next.as_code().to_string();
                st.settings.extra.remove("dashboardStyle");
                save_single_field(st, "dashboardStyle", false);
            },
        )
    };

    let row1 = row()
        .w_full()
        .gap(12.0)
        .child(make_card(DashboardStyleKind::Landmark))
        .child(make_card(DashboardStyleKind::Bento));
    let row2 = row()
        .w_full()
        .gap(12.0)
        .child(make_card(DashboardStyleKind::Minimal))
        .child(make_card(DashboardStyleKind::Compact));

    prism_card(
        theme,
        vec![
            section_header_icon(theme, Some(HacGlyph::Layout), s.dashboard_style_title, None),
            row1,
            row2,
        ],
    )
}

fn view_privilege_card(state: &HacAppState, theme: &HacTheme, s: &'static UiStrings) -> El {
    let p = &state.privilege;
    let mut rows = vec![section_header_icon(
        theme,
        Some(HacGlyph::Key),
        s.settings_privilege_service,
        Some(status_badge(
            theme,
            if p.tun_ready || p.service_running {
                s.tun_ready_tag
            } else {
                s.tun_need_auth_tag
            },
            if p.tun_ready || p.service_running {
                StatusTone::Success
            } else {
                StatusTone::Warning
            },
        )),
    )];

    match state.platform {
        PlatformKind::Windows => {
            let service_ok = p.service_running || p.is_elevated;
            let status_text = if service_ok {
                s.priv_ready_win
            } else if p.service_installed {
                s.priv_need_update_win
            } else {
                s.priv_need_win
            };
            rows.push(inline_alert_banner(
                theme,
                if service_ok {
                    AlertTone::Success
                } else {
                    AlertTone::Warning
                },
                Some("HacBoxCoreService (Windows)"),
                status_text,
                None,
            ));
            rows.push(key_value_row(
                theme,
                s.tun_mode,
                if p.tun_ready {
                    s.tun_ready_tag
                } else {
                    s.tun_need_auth_tag
                },
                false,
                Some(status_badge(
                    theme,
                    if p.tun_ready {
                        s.tun_ready_tag
                    } else {
                        s.tun_need_auth_tag
                    },
                    if p.tun_ready {
                        StatusTone::Success
                    } else {
                        StatusTone::Warning
                    },
                )),
            ));
            rows.push(key_value_row(
                theme,
                s.win_bridge_mode,
                if p.win_bridge_available {
                    s.win_bridge_ready_tag
                } else {
                    s.win_bridge_missing_tag
                },
                false,
                Some(status_badge(
                    theme,
                    if p.win_bridge_available {
                        s.win_bridge_ready_tag
                    } else {
                        s.win_bridge_missing_tag
                    },
                    if p.win_bridge_available {
                        StatusTone::Success
                    } else {
                        StatusTone::Neutral
                    },
                )),
            ));
            if let Some(msg) = p.message.as_deref().filter(|m| !m.trim().is_empty()) {
                rows.push(
                    text(msg.to_owned())
                        .font(theme.ty.caption)
                        .color(theme.tokens.text_muted)
                        .wrap()
                        .w_full(),
                );
            }
            rows.push(prism_toolbar(
                vec![prism_pill_button(
                    theme,
                    "priv-refresh",
                    s.refresh,
                    Some(HacGlyph::Sync),
                    PrismButtonVariant::Ghost,
                    PrismButtonSize::Sm,
                    false,
                    |st: &mut HacAppState| st.dispatch(AppCommand::RefreshPrivilegeStatus),
                )],
                vec![
                    prism_pill_button(
                        theme,
                        "priv-install-btn",
                        if p.service_installed {
                            s.priv_update_win
                        } else {
                            s.priv_install_win
                        },
                        Some(HacGlyph::Key),
                        if !service_ok {
                            PrismButtonVariant::Primary
                        } else {
                            PrismButtonVariant::Secondary
                        },
                        PrismButtonSize::Sm,
                        false,
                        |st: &mut HacAppState| st.dispatch(AppCommand::InstallService),
                    ),
                    prism_pill_button(
                        theme,
                        "priv-uninstall-btn",
                        s.priv_uninstall_win,
                        Some(HacGlyph::Delete),
                        PrismButtonVariant::Danger,
                        PrismButtonSize::Sm,
                        !p.service_installed,
                        |st: &mut HacAppState| st.dispatch(AppCommand::UninstallService),
                    ),
                ],
            ));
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
            let (tone, desc, manual_cmd) = match &hint {
                LinuxPrivilegeHint::ReadySystemdService
                | LinuxPrivilegeHint::ReadyRootOrCapabilities => {
                    (AlertTone::Success, s.priv_ready_linux, None)
                }
                LinuxPrivilegeHint::CanInstallViaPkexec => {
                    (AlertTone::Warning, s.priv_need_linux, None)
                }
                LinuxPrivilegeHint::MissingPkexec { manual_command }
                | LinuxPrivilegeHint::MissingSystemd { manual_command } => (
                    AlertTone::Warning,
                    s.priv_need_linux,
                    Some(manual_command.clone()),
                ),
            };
            rows.push(inline_alert_banner(
                theme,
                tone,
                Some("Linux Service / CAP_NET_ADMIN"),
                desc,
                None,
            ));
            if let Some(cmd_text) = manual_cmd {
                let copy_cmd = cmd_text.clone();
                rows.push(key_value_row(
                    theme,
                    "Manual Command",
                    cmd_text,
                    true,
                    Some(prism_pill_button(
                        theme,
                        "priv-copy-linux-cmd",
                        s.copy_ip,
                        Some(HacGlyph::Copy),
                        PrismButtonVariant::Ghost,
                        PrismButtonSize::Sm,
                        false,
                        move |st: &mut HacAppState, tx: &mut Tx| {
                            st.copy_text_with_toast(tx, copy_cmd.clone());
                        },
                    )),
                ));
            }
            rows.push(prism_toolbar(
                vec![prism_pill_button(
                    theme,
                    "priv-refresh",
                    s.refresh,
                    Some(HacGlyph::Sync),
                    PrismButtonVariant::Ghost,
                    PrismButtonSize::Sm,
                    false,
                    |st: &mut HacAppState| st.dispatch(AppCommand::RefreshPrivilegeStatus),
                )],
                vec![
                    prism_pill_button(
                        theme,
                        "priv-install-btn",
                        s.priv_install_linux,
                        Some(HacGlyph::Key),
                        if !p.tun_ready && !p.service_running {
                            PrismButtonVariant::Primary
                        } else {
                            PrismButtonVariant::Secondary
                        },
                        PrismButtonSize::Sm,
                        false,
                        |st: &mut HacAppState| st.dispatch(AppCommand::InstallService),
                    ),
                    prism_pill_button(
                        theme,
                        "priv-uninstall-btn",
                        s.priv_uninstall_linux,
                        Some(HacGlyph::Delete),
                        PrismButtonVariant::Danger,
                        PrismButtonSize::Sm,
                        !p.service_installed,
                        |st: &mut HacAppState| st.dispatch(AppCommand::UninstallService),
                    ),
                ],
            ));
        }
        PlatformKind::MacOS => {
            let ok = p.tun_ready || p.mac_setuid_granted || p.is_elevated;
            rows.push(inline_alert_banner(
                theme,
                if ok {
                    AlertTone::Success
                } else {
                    AlertTone::Info
                },
                Some("macOS Privilege Seam"),
                if ok {
                    s.priv_ready_mac
                } else {
                    s.priv_need_mac
                },
                None,
            ));
            rows.push(prism_toolbar(
                vec![prism_pill_button(
                    theme,
                    "priv-refresh",
                    s.refresh,
                    Some(HacGlyph::Sync),
                    PrismButtonVariant::Ghost,
                    PrismButtonSize::Sm,
                    false,
                    |st: &mut HacAppState| st.dispatch(AppCommand::RefreshPrivilegeStatus),
                )],
                vec![
                    prism_pill_button(
                        theme,
                        "priv-install-btn",
                        s.priv_install_mac,
                        Some(HacGlyph::Key),
                        if !ok {
                            PrismButtonVariant::Primary
                        } else {
                            PrismButtonVariant::Secondary
                        },
                        PrismButtonSize::Sm,
                        false,
                        |st: &mut HacAppState| st.dispatch(AppCommand::InstallService),
                    ),
                    prism_pill_button(
                        theme,
                        "priv-uninstall-btn",
                        s.priv_uninstall_mac,
                        Some(HacGlyph::Delete),
                        PrismButtonVariant::Danger,
                        PrismButtonSize::Sm,
                        !p.mac_setuid_granted,
                        |st: &mut HacAppState| st.dispatch(AppCommand::UninstallService),
                    ),
                ],
            ));
        }
    }

    prism_card(theme, rows).key("settings-sec-privilege")
}

pub fn view_settings(
    state: &HacAppState,
    theme: &HacTheme,
    s: &'static UiStrings,
    cx: &mut Cx<HacAppState>,
    layer: &mut Vec<El>,
) -> El {
    let stage_w = state.stage_width(cx.window_width());
    let two_col = stage_w >= 820.0;
    let is_en = s.locale == ResolvedLocale::En;
    let is_tw = s.locale == ResolvedLocale::ZhTw;

    // --- LEFT COLUMN: Appearance + System & Startup + Privilege + About ---
    let lang_idx = match state.settings.language.trim().to_ascii_uppercase().as_str() {
        "ZH_CN" | "ZH-CN" => 1,
        "ZH_TW" | "ZH-TW" => 2,
        "EN" | "EN_US" | "EN-US" => 3,
        _ => 0,
    };
    let lang_row = row()
        .w_full()
        .px(18.0)
        .py(12.0)
        .center_y()
        .justify_between()
        .gap(12.0)
        .child(
            text(s.language)
                .font(theme.ty.row_title)
                .color(theme.tokens.text),
        )
        .child(prism_segmented_control(
            theme,
            "settings-lang-seg",
            &[
                SegmentOption::new(s.lang_system),
                SegmentOption::new("简体中文"),
                SegmentOption::new("繁體中文"),
                SegmentOption::new("English"),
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
        ));

    let appearance_opts_card = prism_grouped_card(
        theme,
        false,
        vec![
            prism_switch_row(
                theme,
                "settings-oled-toggle",
                Some(HacGlyph::Eye),
                s.pure_black,
                Some(s.pure_black_sub),
                state.settings.pure_black_dark,
                false,
                |st: &mut HacAppState| {
                    st.settings.pure_black_dark = !st.settings.pure_black_dark;
                    save_single_field(st, "pureBlackDark", false);
                },
            ),
            hairline_divider_inset(theme, 52.0, 18.0),
            lang_row,
        ],
    );

    let appearance_group = col()
        .key("settings-sec-appearance")
        .w_full()
        .gap(12.0)
        .child(prism_group_label(theme, s.settings_appearance))
        .child(view_theme_mode_card(state, theme, s))
        .child(view_palette_card(state, theme, s))
        .child(appearance_opts_card)
        .child(view_dashboard_style_card(state, theme, s));

    // System & Startup
    let lw_mode_idx = if !state.settings.auto_lightweight.unwrap_or(false) {
        0
    } else if state
        .settings
        .lightweight_mode
        .as_deref()
        .is_some_and(|m| m.eq_ignore_ascii_case("CORE"))
    {
        2
    } else {
        1
    };

    let lw_hint = match lw_mode_idx {
        1 => Some(s.lightweight_tray_hint),
        2 => Some(s.lightweight_core_hint),
        _ => None,
    };

    let lw_row = col()
        .w_full()
        .px(18.0)
        .py(12.0)
        .gap(8.0)
        .child(
            row()
                .w_full()
                .center_y()
                .justify_between()
                .gap(12.0)
                .child(
                    text(s.lightweight_mode_label)
                        .font(theme.ty.row_title)
                        .color(theme.tokens.text),
                )
                .child(prism_segmented_control(
                    theme,
                    "settings-lw-seg",
                    &[
                        SegmentOption::new(s.off_label),
                        SegmentOption::new(s.lightweight_tray),
                        SegmentOption::new(s.lightweight_core),
                    ],
                    lw_mode_idx,
                    false,
                    |st: &mut HacAppState, idx| {
                        match idx {
                            0 => {
                                st.settings.auto_lightweight = Some(false);
                            }
                            1 => {
                                st.settings.auto_lightweight = Some(true);
                                st.settings.lightweight_mode = Some("TRAY".to_string());
                            }
                            _ => {
                                st.settings.auto_lightweight = Some(true);
                                st.settings.lightweight_mode = Some("CORE".to_string());
                            }
                        }
                        st.dispatch(AppCommand::SaveSettings {
                            settings: Box::new(st.settings.clone()),
                            fields: vec!["autoLightweight".into(), "lightweightMode".into()],
                            reload_if_running: false,
                        });
                    },
                )),
        )
        .child(if let Some(h) = lw_hint {
            text(h)
                .font(theme.ty.caption)
                .color(theme.tokens.text_muted)
                .wrap()
                .w_full()
        } else {
            el().size(0.0, 0.0)
        });

    let policy_mode_idx = usize::from(state.settings.policy_groups_enabled.unwrap_or(false));
    let proxy_mode_title = if is_en { "Proxy Mode" } else { "代理模式" };
    let proxy_mode_nodes_label = if is_en {
        "Nodes"
    } else if is_tw {
        "節點"
    } else {
        "节点"
    };
    let proxy_mode_policy_label = if is_en {
        "Policy"
    } else if is_tw {
        "策略組"
    } else {
        "策略组"
    };
    let proxy_mode_row = prism_setting_row_static(
        theme,
        &PrismSettingRowSpec::new("settings-proxy-mode-row", proxy_mode_title)
            .glyph(HacGlyph::Route)
            .show_chevron(false),
        Some(prism_segmented_control(
            theme,
            "settings-proxy-mode-seg",
            &[
                SegmentOption::new(proxy_mode_nodes_label),
                SegmentOption::new(proxy_mode_policy_label),
            ],
            policy_mode_idx,
            false,
            |st: &mut HacAppState, idx| {
                let enabled = idx == 1;
                if enabled == st.settings.policy_groups_enabled.unwrap_or(false) {
                    return;
                }
                st.settings.policy_groups_enabled = Some(enabled);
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

    let mut sys_rows = vec![
        proxy_mode_row,
        hairline_divider_inset(theme, 52.0, 18.0),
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
                st.settings.launch_at_login = next;
                st.dispatch(AppCommand::SetAutostart(next));
                save_single_field(st, "launchAtLogin", false);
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
            Some(HacGlyph::Close),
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
            Some(HacGlyph::WinMinimize),
            s.start_minimized_label,
            None,
            state.settings.start_minimized,
            false,
            |st: &mut HacAppState| {
                st.settings.start_minimized = !st.settings.start_minimized;
                save_single_field(st, "startMinimized", false);
            },
        ),
        hairline_divider_inset(theme, 18.0, 18.0),
        lw_row,
    ];

    if lw_mode_idx != 0 {
        let cur_delay = state.settings.lightweight_delay_sec.unwrap_or(120);
        let delay_presets = chip_row(vec![
            filter_chip(
                theme,
                "lw-delay-60",
                "60s",
                None,
                cur_delay == 60,
                |st: &mut HacAppState| {
                    st.settings.lightweight_delay_sec = Some(60);
                    st.tools.lw_delay_edit.replace_text("60");
                    save_single_field(st, "lightweightDelaySec", false);
                },
            ),
            filter_chip(
                theme,
                "lw-delay-120",
                "120s",
                None,
                cur_delay == 120,
                |st: &mut HacAppState| {
                    st.settings.lightweight_delay_sec = Some(120);
                    st.tools.lw_delay_edit.replace_text("120");
                    save_single_field(st, "lightweightDelaySec", false);
                },
            ),
            filter_chip(
                theme,
                "lw-delay-300",
                "300s",
                None,
                cur_delay == 300,
                |st: &mut HacAppState| {
                    st.settings.lightweight_delay_sec = Some(300);
                    st.tools.lw_delay_edit.replace_text("300");
                    save_single_field(st, "lightweightDelaySec", false);
                },
            ),
            filter_chip(
                theme,
                "lw-delay-600",
                "600s",
                None,
                cur_delay == 600,
                |st: &mut HacAppState| {
                    st.settings.lightweight_delay_sec = Some(600);
                    st.tools.lw_delay_edit.replace_text("600");
                    save_single_field(st, "lightweightDelaySec", false);
                },
            ),
        ]);
        sys_rows.push(
            col()
                .w_full()
                .px(18.0)
                .pb(14.0)
                .gap(8.0)
                .child(
                    row()
                        .w_full()
                        .gap(8.0)
                        .center_y()
                        .child(
                            col()
                                .grow(1.0)
                                .shrink()
                                .min_w(0.0)
                                .child(labeled_text_input(
                                    theme,
                                    &TextFieldSpec::new(
                                        "settings-lw-delay-input",
                                        s.lightweight_delay_label,
                                    )
                                    .placeholder("120")
                                    .mono(),
                                    &state.tools.lw_delay_edit,
                                    |st: &mut HacAppState| &mut st.tools.lw_delay_edit,
                                )),
                        )
                        .child(col().pt(20.0).child(prism_pill_button(
                            theme,
                            "settings-lw-delay-save",
                            s.save,
                            Some(HacGlyph::Check),
                            PrismButtonVariant::Secondary,
                            PrismButtonSize::Sm,
                            false,
                            |st: &mut HacAppState| {
                                if let Ok(sec) = st.tools.lw_delay_edit.text.trim().parse::<i64>() {
                                    let clamped = sec.clamp(10, 86_400);
                                    st.settings.lightweight_delay_sec = Some(clamped);
                                    st.tools.lw_delay_edit.replace_text(clamped.to_string());
                                    save_single_field(st, "lightweightDelaySec", false);
                                }
                            },
                        ))),
                )
                .child(delay_presets),
        );
    }

    let system_group = col()
        .key("settings-sec-system")
        .w_full()
        .child(prism_group_label(theme, s.settings_system))
        .child(prism_grouped_card(theme, false, sys_rows));

    // About & Maintenance
    let core_ver_str = format!(
        "{} / {}",
        if state.status.core_version.is_empty() {
            "--"
        } else {
            state.status.core_version.as_str()
        },
        if state.status.sing_box_version.is_empty() {
            "--"
        } else {
            state.status.sing_box_version.as_str()
        }
    );
    let target_str = DesktopTarget::current().feed_key();

    let mut about_rows = vec![
        prism_setting_row(
            theme,
            &PrismSettingRowSpec::new("settings-preview-config", s.preview_config_btn)
                .glyph(HacGlyph::Code)
                .show_chevron(true),
            None,
            |st: &mut HacAppState| {
                let existing = st.settings.override_json.clone().unwrap_or_default();
                st.open_overrides_editor(OverridesDraft {
                    override_json: existing.clone(),
                    preview_output: None,
                    check_error: None,
                });
                st.dispatch(AppCommand::PreviewConfig {
                    override_json: (!existing.trim().is_empty()).then_some(existing),
                });
            },
        ),
        hairline_divider_inset(theme, 52.0, 18.0),
        prism_setting_row(
            theme,
            &PrismSettingRowSpec::new("settings-export-backup", s.export_backup_btn)
                .glyph(HacGlyph::Export)
                .show_chevron(true),
            None,
            |st: &mut HacAppState| st.dispatch(AppCommand::ExportBackup),
        ),
        hairline_divider_inset(theme, 52.0, 18.0),
        prism_setting_row(
            theme,
            &PrismSettingRowSpec::new("settings-import-backup-toggle", s.import_backup_btn)
                .glyph(HacGlyph::Download)
                .show_chevron(true),
            None,
            |st: &mut HacAppState| {
                st.tools.show_backup_import = !st.tools.show_backup_import;
            },
        ),
    ];

    if state.tools.show_backup_import {
        about_rows.push(
            col()
                .w_full()
                .px(18.0)
                .py(10.0)
                .gap(8.0)
                .child(labeled_textarea(
                    theme,
                    "settings-backup-import-json",
                    s.import_backup_btn,
                    "{ \"settings\": ... }",
                    None,
                    4,
                    &state.tools.backup_import_edit,
                    |st: &mut HacAppState| &mut st.tools.backup_import_edit,
                ))
                .child(prism_toolbar(
                    vec![],
                    vec![prism_pill_button(
                        theme,
                        "settings-import-backup-apply",
                        s.confirm,
                        Some(HacGlyph::Check),
                        PrismButtonVariant::Primary,
                        PrismButtonSize::Sm,
                        state.tools.backup_import_edit.text.trim().is_empty(),
                        |st: &mut HacAppState| {
                            let json = st.tools.backup_import_edit.text.trim().to_string();
                            if !json.is_empty() {
                                st.dispatch(AppCommand::ImportBackup { json });
                                st.tools.backup_import_edit.clear();
                                st.tools.show_backup_import = false;
                            }
                        },
                    )],
                )),
        );
    }

    about_rows.extend([
        hairline_divider_inset(theme, 52.0, 18.0),
        prism_setting_row(
            theme,
            &PrismSettingRowSpec::new("settings-open-data-dir", s.open_data_dir)
                .glyph(HacGlyph::Folder)
                .subtitle(&state.data_dir)
                .show_chevron(true),
            None,
            |st: &mut HacAppState| st.dispatch(AppCommand::OpenDataDir),
        ),
        hairline_divider_inset(theme, 52.0, 18.0),
        prism_setting_row(
            theme,
            &PrismSettingRowSpec::new("settings-mode-guide-btn", s.mode_guide_title)
                .glyph(HacGlyph::Help)
                .show_chevron(true),
            None,
            |st: &mut HacAppState| {
                st.modal = ActiveModal::ModeGuide;
                st.sync_modal_edits_from_active();
            },
        ),
        hairline_divider_inset(theme, 52.0, 18.0),
        prism_setting_row(
            theme,
            &PrismSettingRowSpec::new("settings-onboarding-btn", s.onboarding_title)
                .glyph(HacGlyph::Info)
                .show_chevron(true),
            None,
            |st: &mut HacAppState| {
                st.modal = ActiveModal::Onboarding;
                st.sync_modal_edits_from_active();
            },
        ),
        hairline_divider_inset(theme, 52.0, 18.0),
        prism_setting_row_static(
            theme,
            &PrismSettingRowSpec::new("settings-about-ver", "HacBox Desktop")
                .glyph(HacGlyph::Brand)
                .subtitle(target_str)
                .value_text(&format!("v{}", state.app_version))
                .show_chevron(false),
            None,
        ),
        hairline_divider_inset(theme, 52.0, 18.0),
        prism_setting_row_static(
            theme,
            &PrismSettingRowSpec::new("settings-about-core", "Core / sing-box")
                .glyph(HacGlyph::Memory)
                .value_text(&core_ver_str)
                .show_chevron(false),
            None,
        ),
    ]);

    let about_group = col()
        .w_full()
        .child(prism_group_label(theme, s.settings_about))
        .child(prism_grouped_card(theme, false, about_rows));

    // --- RIGHT COLUMN: Core & Network + DNS + External Controller ---
    let ipv6_options = [
        PrismSelectOption::new("DISABLE", s.settings_ipv6_disable),
        PrismSelectOption::new("ENABLE", "Enable"),
        PrismSelectOption::new("PREFER", "Prefer"),
        PrismSelectOption::new("ONLY", "IPv6 Only"),
    ];
    let cur_ipv6 = if state.settings.ipv6_mode.is_empty() {
        "DISABLE"
    } else {
        state.settings.ipv6_mode.as_str()
    };

    let tun_stack_options = [
        PrismSelectOption::new("system", s.settings_ipv6_system),
        PrismSelectOption::new("gvisor", "gVisor"),
        PrismSelectOption::new("mixed", "Mixed"),
    ];
    let cur_stack = if state.settings.tun_stack.is_empty() {
        "system"
    } else {
        state.settings.tun_stack.as_str()
    };

    let core_ports_card = prism_card(
        theme,
        vec![
            row()
                .w_full()
                .gap(12.0)
                .child(
                    col()
                        .grow(1.0)
                        .shrink()
                        .min_w(0.0)
                        .child(labeled_text_input(
                            theme,
                            &TextFieldSpec::new("settings-mixed-port", s.mixed_port_label)
                                .placeholder("7890")
                                .mono(),
                            &state.tools.mixed_port_edit,
                            |st: &mut HacAppState| &mut st.tools.mixed_port_edit,
                        )),
                )
                .child(
                    col()
                        .grow(1.0)
                        .shrink()
                        .min_w(0.0)
                        .child(labeled_text_input(
                            theme,
                            &TextFieldSpec::new("settings-tun-mtu", s.tun_mtu_label)
                                .placeholder("9000")
                                .mono(),
                            &state.tools.tun_mtu_edit,
                            |st: &mut HacAppState| &mut st.tools.tun_mtu_edit,
                        )),
                ),
            prism_toolbar(
                vec![],
                vec![prism_pill_button(
                    theme,
                    "settings-save-core-btn",
                    s.save,
                    Some(HacGlyph::Check),
                    PrismButtonVariant::Primary,
                    PrismButtonSize::Sm,
                    false,
                    |st: &mut HacAppState| {
                        if let Ok(port) = st.tools.mixed_port_edit.text.trim().parse::<u16>()
                            && port >= 1024
                        {
                            st.settings.mixed_port = port;
                        }
                        if let Ok(mtu) = st.tools.tun_mtu_edit.text.trim().parse::<u32>()
                            && (1280..=65535).contains(&mtu)
                        {
                            st.settings.tun_mtu = mtu;
                        }
                        st.settings.remote_dns = st.tools.remote_dns_edit.text.trim().to_string();
                        st.settings.direct_dns = st.tools.direct_dns_edit.text.trim().to_string();
                        st.dispatch(AppCommand::SaveSettings {
                            settings: Box::new(st.settings.clone()),
                            fields: vec![
                                "mixedPort".into(),
                                "tunMtu".into(),
                                "remoteDns".into(),
                                "directDns".into(),
                            ],
                            reload_if_running: true,
                        });
                    },
                )],
            ),
        ],
    );

    let core_switches_card = prism_grouped_card(
        theme,
        false,
        vec![
            prism_switch_row(
                theme,
                "settings-allow-lan",
                Some(HacGlyph::LocalProxy),
                s.allow_lan_label,
                None,
                state.settings.allow_lan,
                false,
                |st: &mut HacAppState| {
                    st.settings.allow_lan = !st.settings.allow_lan;
                    save_single_field(st, "allowLan", true);
                },
            ),
            hairline_divider_inset(theme, 52.0, 18.0),
            prism_setting_row_static(
                theme,
                &PrismSettingRowSpec::new("settings-ipv6-row", s.settings_ipv6_mode)
                    .glyph(HacGlyph::Link)
                    .show_chevron(false),
                Some(prism_select(
                    theme,
                    "settings-ipv6-select",
                    s.settings_ipv6_mode,
                    &ipv6_options,
                    cur_ipv6,
                    state.is_popover_open("settings-ipv6-select"),
                    false,
                    Placement::BottomEnd,
                    |st: &mut HacAppState| st.toggle_popover("settings-ipv6-select"),
                    |st: &mut HacAppState, val: &str| {
                        st.settings.ipv6_mode = val.to_string();
                        save_single_field(st, "ipv6Mode", true);
                    },
                    |st: &mut HacAppState| st.close_popover(),
                    layer,
                )),
            ),
            hairline_divider_inset(theme, 52.0, 18.0),
            prism_setting_row_static(
                theme,
                &PrismSettingRowSpec::new("settings-tun-stack-row", s.tun_stack_label)
                    .glyph(HacGlyph::Memory)
                    .show_chevron(false),
                Some(prism_select(
                    theme,
                    "settings-tun-stack-select",
                    s.tun_stack_label,
                    &tun_stack_options,
                    cur_stack,
                    state.is_popover_open("settings-tun-stack-select"),
                    false,
                    Placement::BottomEnd,
                    |st: &mut HacAppState| st.toggle_popover("settings-tun-stack-select"),
                    |st: &mut HacAppState, val: &str| {
                        st.settings.tun_stack = val.to_string();
                        save_single_field(st, "tunStack", true);
                    },
                    |st: &mut HacAppState| st.close_popover(),
                    layer,
                )),
            ),
            hairline_divider_inset(theme, 52.0, 18.0),
            prism_switch_row(
                theme,
                "settings-strict-route",
                Some(HacGlyph::Route),
                s.strict_route_label,
                None,
                state.settings.strict_route,
                false,
                |st: &mut HacAppState| {
                    st.settings.strict_route = !st.settings.strict_route;
                    save_single_field(st, "strictRoute", true);
                },
            ),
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
                    st.settings.bypass_lan = !st.settings.bypass_lan;
                    save_single_field(st, "bypassLan", true);
                },
            ),
            hairline_divider_inset(theme, 52.0, 18.0),
            prism_switch_row(
                theme,
                "settings-fakedns",
                Some(HacGlyph::Tune),
                s.enable_fake_dns_label,
                None,
                state.settings.enable_fake_dns,
                false,
                |st: &mut HacAppState| {
                    st.settings.enable_fake_dns = !st.settings.enable_fake_dns;
                    save_single_field(st, "enableFakeDns", true);
                },
            ),
        ],
    );

    let core_group = col()
        .key("settings-sec-core")
        .w_full()
        .gap(12.0)
        .child(prism_group_label(theme, s.settings_core))
        .child(core_ports_card)
        .child(core_switches_card);

    let dns_group = col()
        .w_full()
        .child(prism_group_label(theme, s.settings_dns))
        .child(prism_card(
            theme,
            vec![
                labeled_text_input(
                    theme,
                    &TextFieldSpec::new("settings-remote-dns", s.remote_dns_label)
                        .placeholder("https://1.1.1.1/dns-query")
                        .mono(),
                    &state.tools.remote_dns_edit,
                    |st: &mut HacAppState| &mut st.tools.remote_dns_edit,
                ),
                labeled_text_input(
                    theme,
                    &TextFieldSpec::new("settings-direct-dns", s.direct_dns_label)
                        .placeholder("223.5.5.5")
                        .mono(),
                    &state.tools.direct_dns_edit,
                    |st: &mut HacAppState| &mut st.tools.direct_dns_edit,
                ),
                prism_toolbar(
                    vec![],
                    vec![prism_pill_button(
                        theme,
                        "settings-save-dns-btn",
                        s.save,
                        Some(HacGlyph::Check),
                        PrismButtonVariant::Secondary,
                        PrismButtonSize::Sm,
                        false,
                        |st: &mut HacAppState| {
                            st.settings.remote_dns =
                                st.tools.remote_dns_edit.text.trim().to_string();
                            st.settings.direct_dns =
                                st.tools.direct_dns_edit.text.trim().to_string();
                            st.dispatch(AppCommand::SaveSettings {
                                settings: Box::new(st.settings.clone()),
                                fields: vec!["remoteDns".into(), "directDns".into()],
                                reload_if_running: true,
                            });
                        },
                    )],
                ),
            ],
        ));

    // External Controller
    let sb_dash_url = state.singbox_dashboard_url();
    let ctrl_host_display = state
        .settings
        .external_controller
        .host
        .as_deref()
        .filter(|h| !h.trim().is_empty())
        .unwrap_or("127.0.0.1");
    let ctrl_port_display = if state.settings.external_controller.port > 0 {
        state.settings.external_controller.port
    } else {
        9090
    };
    let ctrl_addr = format!("http://{ctrl_host_display}:{ctrl_port_display}");
    let ctrl_addr_copy = ctrl_addr.clone();
    let ctrl_secret_copy = state.settings.external_controller.secret.clone();

    let controller_group = col()
        .w_full()
        .gap(12.0)
        .child(prism_group_label(theme, s.controller_title))
        .child(prism_card(
            theme,
            vec![
                section_header_icon(
                    theme,
                    Some(HacGlyph::Monitor),
                    s.controller_title,
                    Some(status_badge(
                        theme,
                        if sb_dash_url.is_some() {
                            s.sb_dash_running_tag
                        } else {
                            s.sb_dash_stopped_tag
                        },
                        if sb_dash_url.is_some() {
                            StatusTone::Success
                        } else {
                            StatusTone::Neutral
                        },
                    )),
                ),
                prism_switch_row(
                    theme,
                    "settings-ctrl-enable",
                    None,
                    s.controller_title,
                    Some(s.sb_dash_browser_hint),
                    state.settings.external_controller.enabled,
                    false,
                    |st: &mut HacAppState| {
                        st.settings.external_controller.enabled =
                            !st.settings.external_controller.enabled;
                        save_single_field(st, "externalController", true);
                    },
                ),
                row()
                    .w_full()
                    .gap(12.0)
                    .child(
                        col()
                            .grow(1.5)
                            .shrink()
                            .min_w(0.0)
                            .child(labeled_text_input(
                                theme,
                                &TextFieldSpec::new("settings-ctrl-host", s.controller_host)
                                    .placeholder("127.0.0.1")
                                    .mono(),
                                &state.tools.ctrl_host_edit,
                                |st: &mut HacAppState| &mut st.tools.ctrl_host_edit,
                            )),
                    )
                    .child(
                        col()
                            .grow(1.0)
                            .shrink()
                            .min_w(0.0)
                            .child(labeled_text_input(
                                theme,
                                &TextFieldSpec::new("settings-ctrl-port", s.controller_port)
                                    .placeholder("9090")
                                    .mono(),
                                &state.tools.ctrl_port_edit,
                                |st: &mut HacAppState| &mut st.tools.ctrl_port_edit,
                            )),
                    ),
                row()
                    .w_full()
                    .gap(8.0)
                    .center_y()
                    .child(
                        col()
                            .grow(1.0)
                            .shrink()
                            .min_w(0.0)
                            .child(labeled_password_input(
                                theme,
                                &TextFieldSpec::new("settings-ctrl-secret", s.controller_secret)
                                    .mono(),
                                &state.tools.ctrl_secret_edit,
                                state.tools.ctrl_secret_revealed,
                                |st: &mut HacAppState| &mut st.tools.ctrl_secret_edit,
                            )),
                    )
                    .child(
                        row()
                            .pt(20.0)
                            .gap(6.0)
                            .child(prism_top_icon_button(
                                theme,
                                "settings-ctrl-reveal",
                                if state.tools.ctrl_secret_revealed {
                                    HacGlyph::EyeOff
                                } else {
                                    HacGlyph::Eye
                                },
                                if is_en {
                                    "Toggle Secret Visibility"
                                } else if is_tw {
                                    "顯示/隱藏密鑰"
                                } else {
                                    "显示/隐藏密钥"
                                },
                                state.tools.ctrl_secret_revealed,
                                false,
                                |st: &mut HacAppState| {
                                    st.tools.ctrl_secret_revealed = !st.tools.ctrl_secret_revealed;
                                },
                            ))
                            .child(prism_top_icon_button(
                                theme,
                                "settings-ctrl-gen",
                                HacGlyph::Key,
                                s.controller_generate,
                                false,
                                false,
                                |st: &mut HacAppState| {
                                    let sec = generate_controller_secret();
                                    st.tools.ctrl_secret_edit.replace_text(sec.clone());
                                    st.settings.external_controller.secret = sec;
                                },
                            )),
                    ),
                key_value_row(
                    theme,
                    s.controller_address,
                    &ctrl_addr,
                    true,
                    Some(
                        row()
                            .center_y()
                            .gap(6.0)
                            .child(prism_top_icon_button(
                                theme,
                                "settings-ctrl-copy-url",
                                HacGlyph::Copy,
                                s.controller_copy_address,
                                false,
                                false,
                                move |st: &mut HacAppState, tx: &mut Tx| {
                                    st.copy_text_with_toast(tx, ctrl_addr_copy.clone());
                                },
                            ))
                            .child(prism_pill_button(
                                theme,
                                "settings-ctrl-copy-secret",
                                s.controller_secret,
                                Some(HacGlyph::Copy),
                                PrismButtonVariant::Ghost,
                                PrismButtonSize::Sm,
                                ctrl_secret_copy.is_empty(),
                                move |st: &mut HacAppState, tx: &mut Tx| {
                                    st.copy_text_with_toast(tx, ctrl_secret_copy.clone());
                                },
                            )),
                    ),
                ),
                prism_toolbar(
                    vec![prism_pill_button(
                        theme,
                        "settings-open-sb-dash",
                        s.sb_dash_open_browser,
                        Some(HacGlyph::Monitor),
                        if sb_dash_url.is_some() {
                            PrismButtonVariant::Primary
                        } else {
                            PrismButtonVariant::Ghost
                        },
                        PrismButtonSize::Sm,
                        sb_dash_url.is_none(),
                        |st: &mut HacAppState| st.dispatch(AppCommand::OpenSingBoxDashboard),
                    )],
                    vec![prism_pill_button(
                        theme,
                        "settings-save-ctrl-btn",
                        s.save,
                        Some(HacGlyph::Check),
                        PrismButtonVariant::Secondary,
                        PrismButtonSize::Sm,
                        false,
                        |st: &mut HacAppState| {
                            let host = st.tools.ctrl_host_edit.text.trim();
                            st.settings.external_controller.host =
                                (!host.is_empty()).then(|| host.to_string());
                            if let Ok(p) = st.tools.ctrl_port_edit.text.trim().parse::<u16>()
                                && p >= 1024
                            {
                                st.settings.external_controller.port = p;
                            }
                            st.settings.external_controller.secret =
                                st.tools.ctrl_secret_edit.text.trim().to_string();
                            save_single_field(st, "externalController", true);
                        },
                    )],
                ),
            ],
        ));

    let priv_card = view_privilege_card(state, theme, s);

    if two_col {
        let left_col = col()
            .grow(1.0)
            .shrink()
            .min_w(0.0)
            .gap(18.0)
            .child(appearance_group)
            .child(system_group)
            .child(about_group);

        let right_col = col()
            .grow(1.0)
            .shrink()
            .min_w(0.0)
            .gap(18.0)
            .child(core_group)
            .child(dns_group)
            .child(controller_group)
            .child(priv_card);

        row()
            .key("page-settings")
            .w_full()
            .gap(18.0)
            .items_start()
            .child(left_col)
            .child(right_col)
    } else {
        col()
            .key("page-settings")
            .w_full()
            .gap(18.0)
            .child(appearance_group)
            .child(system_group)
            .child(core_group)
            .child(dns_group)
            .child(controller_group)
            .child(priv_card)
            .child(about_group)
    }
}

pub fn view_updates(
    state: &HacAppState,
    theme: &HacTheme,
    s: &'static UiStrings,
    _cx: &mut Cx<HacAppState>,
    _layer: &mut Vec<El>,
) -> El {
    let upd = &state.update_state;
    let checking = upd.phase == DesktopUpdatePhase::Checking;
    let downloading = upd.phase == DesktopUpdatePhase::Downloading;
    let paused = upd.phase == DesktopUpdatePhase::Paused;
    let verifying = upd.phase == DesktopUpdatePhase::Verifying;
    let ready = upd.phase == DesktopUpdatePhase::Ready;
    let installing = upd.phase == DesktopUpdatePhase::Installing;

    let (phase_label, phase_tone) = match upd.phase {
        DesktopUpdatePhase::Checking => (s.update_checking, StatusTone::Info),
        DesktopUpdatePhase::Downloading => (s.update_downloading, StatusTone::Info),
        DesktopUpdatePhase::Paused => ("Paused", StatusTone::Warning),
        DesktopUpdatePhase::Verifying => ("Verifying SHA-256", StatusTone::Info),
        DesktopUpdatePhase::Ready => (s.update_ready_title, StatusTone::Success),
        DesktopUpdatePhase::Installing => ("Installing...", StatusTone::Info),
        DesktopUpdatePhase::Failed => ("Failed", StatusTone::Danger),
        DesktopUpdatePhase::Idle => {
            if upd.has_update {
                (s.update_available_title, StatusTone::Info)
            } else {
                (s.update_up_to_date, StatusTone::Success)
            }
        }
    };

    let target_key = DesktopTarget::current().feed_key();
    let t = &theme.tokens;
    let header = row()
        .w_full()
        .center_y()
        .justify_between()
        .gap(12.0)
        .child(
            row()
                .grow(1.0)
                .shrink()
                .min_w(0.0)
                .center_y()
                .gap(10.0)
                .child(
                    el().size(32.0, 32.0)
                        .radius(10.0)
                        .continuous_corners()
                        .fill(t.primary_soft)
                        .center()
                        .child(hac_icon(HacGlyph::Update, 16.0, t.primary, true))
                        .a11y_hidden(),
                )
                .child(
                    col()
                        .grow(1.0)
                        .shrink()
                        .min_w(0.0)
                        .gap(2.0)
                        .child(
                            text(s.updates_title)
                                .font(theme.ty.dialog_title)
                                .color(t.text)
                                .single_line(),
                        )
                        .child(
                            text(format!("v{} · {target_key}", state.app_version))
                                .font(theme.ty.caption)
                                .color(t.text_muted)
                                .single_line(),
                        ),
                ),
        )
        .child(prism_pill_button(
            theme,
            "updates-check-now",
            if checking {
                s.update_checking
            } else {
                s.check_updates_now
            },
            Some(HacGlyph::Sync),
            PrismButtonVariant::Primary,
            PrismButtonSize::Sm,
            checking || downloading || verifying || installing,
            |st: &mut HacAppState| {
                st.dispatch(AppCommand::CheckUpdates {
                    silent: false,
                    trigger: AutoCheckTrigger::Foreground,
                });
            },
        ));

    let status_card = prism_card(
        theme,
        vec![
            section_header_icon(
                theme,
                Some(HacGlyph::Update),
                s.updates_title,
                Some(status_badge(theme, phase_label, phase_tone)),
            ),
            key_value_row(
                theme,
                s.updates_current_version,
                format!("v{}", state.app_version),
                true,
                None,
            ),
            key_value_row(theme, s.updates_platform_target, target_key, true, None),
            key_value_row(
                theme,
                s.updates_last_checked,
                format_timestamp_datetime(upd.checked_at_ms),
                true,
                None,
            ),
            hairline_divider(theme),
            prism_switch_row(
                theme,
                "updates-auto-check-toggle",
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
        ],
    );

    let mut page = col()
        .key("page-updates")
        .w_full()
        .gap(16.0)
        .child(header)
        .child(status_card);

    if let Some(err) = upd.error.as_deref().filter(|e| !e.trim().is_empty()) {
        page = page.child(
            inline_alert_banner(theme, AlertTone::Danger, Some("Update Error"), err, None)
                .key("updates-error-banner"),
        );
    }

    if let Some(rel) = &upd.release {
        let mut release_rows = vec![section_header_icon(
            theme,
            Some(HacGlyph::Download),
            format!("{} v{}", s.update_available_title, rel.latest_version),
            Some(status_badge(
                theme,
                match upd.sha256_verified {
                    Some(true) => "SHA-256 Verified",
                    Some(false) => "SHA-256 Mismatch",
                    None if rel
                        .update_asset
                        .as_ref()
                        .is_some_and(|a| !a.sha256.is_empty()) =>
                    {
                        "SHA-256 Protected"
                    }
                    None => "GitHub Release",
                },
                match upd.sha256_verified {
                    Some(true) => StatusTone::Success,
                    Some(false) => StatusTone::Danger,
                    None => StatusTone::Info,
                },
            )),
        )];

        if !rel.sing_box_version.is_empty() {
            release_rows.push(key_value_row(
                theme,
                "sing-box Core",
                &rel.sing_box_version,
                true,
                None,
            ));
        }
        if !rel.published_at.is_empty() {
            release_rows.push(key_value_row(
                theme,
                s.updates_published,
                &rel.published_at,
                true,
                None,
            ));
        }
        if let Some(via_proxy) = upd.via_proxy {
            release_rows.push(key_value_row(
                theme,
                "Route",
                if via_proxy { "Local Proxy" } else { "Direct" },
                false,
                None,
            ));
        }

        if downloading || paused || verifying || ready {
            let ratio = if upd.total_bytes > 0 {
                (upd.downloaded_bytes as f32 / upd.total_bytes as f32).clamp(0.0, 1.0)
            } else if ready {
                1.0
            } else {
                0.0
            };
            let pct = (ratio * 100.0).round() as u32;
            let progress_meta = format!(
                "{} / {} ({pct}%) · {}",
                format_bytes(upd.downloaded_bytes),
                format_bytes(upd.total_bytes),
                format_speed(upd.speed_bytes_per_sec)
            );
            release_rows.push(
                col()
                    .w_full()
                    .gap(6.0)
                    .child(progress_bar(theme, ratio, true))
                    .child(
                        text(progress_meta)
                            .font(theme.ty.mono_sm)
                            .color(theme.tokens.text_muted),
                    ),
            );
        }

        if !rel.release_notes.trim().is_empty() {
            release_rows.push(hairline_divider(theme));
            release_rows.push(
                text(s.startup_update_notes_label)
                    .font(theme.ty.caption_medium)
                    .color(theme.tokens.text_muted),
            );
            release_rows.push(
                col()
                    .key("updates-notes-scroll")
                    .w_full()
                    .max_h(220.0)
                    .padding(12.0)
                    .radius(14.0)
                    .continuous_corners()
                    .fill(theme.tokens.block)
                    .scroll(ScrollSpec::default())
                    .child(
                        text(rel.release_notes.clone())
                            .font(theme.ty.caption)
                            .color(theme.tokens.text)
                            .wrap()
                            .w_full(),
                    ),
            );
        }

        let mut left_actions = Vec::new();
        if !rel.html_url.trim().is_empty() {
            let html_url = rel.html_url.clone();
            left_actions.push(prism_pill_button(
                theme,
                "updates-open-release-url",
                s.updates_release_page,
                Some(HacGlyph::Link),
                PrismButtonVariant::Ghost,
                PrismButtonSize::Sm,
                false,
                move |st: &mut HacAppState| {
                    st.dispatch(AppCommand::OpenExternalUrl(html_url.clone()));
                },
            ));
        }
        if upd.has_update && !ready && !downloading && !verifying && !installing {
            let ver = rel.latest_version.clone();
            left_actions.push(prism_pill_button(
                theme,
                "updates-skip-version",
                s.update_skip_version,
                None,
                PrismButtonVariant::Ghost,
                PrismButtonSize::Sm,
                false,
                move |st: &mut HacAppState| {
                    st.dispatch(AppCommand::DismissUpdateVersion(ver.clone()));
                    st.push_toast(ToastTone::Info, format!("Skipped v{ver}"));
                },
            ));
        }

        let mut right_actions = Vec::new();
        if downloading {
            right_actions.push(prism_pill_button(
                theme,
                "updates-pause-btn",
                s.pause_logs,
                Some(HacGlyph::Pause),
                PrismButtonVariant::Secondary,
                PrismButtonSize::Sm,
                false,
                |st: &mut HacAppState| st.dispatch(AppCommand::PauseUpdate),
            ));
            right_actions.push(prism_pill_button(
                theme,
                "updates-cancel-btn",
                s.cancel,
                Some(HacGlyph::Close),
                PrismButtonVariant::Danger,
                PrismButtonSize::Sm,
                false,
                |st: &mut HacAppState| st.dispatch(AppCommand::CancelUpdate),
            ));
        } else if paused {
            right_actions.push(prism_pill_button(
                theme,
                "updates-resume-btn",
                s.resume_logs,
                Some(HacGlyph::Play),
                PrismButtonVariant::Primary,
                PrismButtonSize::Sm,
                false,
                |st: &mut HacAppState| st.dispatch(AppCommand::DownloadUpdate),
            ));
            right_actions.push(prism_pill_button(
                theme,
                "updates-cancel-btn",
                s.cancel,
                Some(HacGlyph::Close),
                PrismButtonVariant::Danger,
                PrismButtonSize::Sm,
                false,
                |st: &mut HacAppState| st.dispatch(AppCommand::CancelUpdate),
            ));
        } else if ready {
            right_actions.push(prism_pill_button(
                theme,
                "updates-install-btn",
                s.update_install_action,
                Some(HacGlyph::Check),
                PrismButtonVariant::Primary,
                PrismButtonSize::Sm,
                false,
                |st: &mut HacAppState| st.dispatch(AppCommand::ApplyUpdate),
            ));
        } else if upd.has_update {
            right_actions.push(prism_pill_button(
                theme,
                "updates-download-btn",
                s.update_download_action,
                Some(HacGlyph::Download),
                PrismButtonVariant::Primary,
                PrismButtonSize::Sm,
                checking || verifying || installing,
                |st: &mut HacAppState| st.dispatch(AppCommand::DownloadUpdate),
            ));
        }

        release_rows.push(hairline_divider(theme));
        release_rows.push(prism_toolbar(left_actions, right_actions));

        page = page.child(prism_card(theme, release_rows).key("updates-release-card"));
    }

    page
}
