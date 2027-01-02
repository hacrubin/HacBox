//! Modular Prism modal overlay dispatcher covering all `ActiveModal` variants
//! (1:1 Electron Prism rebuild; zero legacy widgets, zero colored borders, 100% `CpuFirst::Only`).

#[path = "modals/proxies_modals.rs"]
mod proxies_modals;
#[path = "modals/routing_policy_modals.rs"]
mod routing_policy_modals;
#[path = "modals/settings_tools_modals.rs"]
mod settings_tools_modals;

use std::cell::Cell;

use hacbox_platform::PlatformKind;
use hacbox_ui::{
    AlertTone, DashboardStyleKind, HacGlyph, HacTheme, ModalSheetSpec, PrismButtonSize,
    PrismButtonVariant, ResolvedLocale, UiStrings, dashboard_style_card, hac_icon, hacbox_app_icon,
    inline_alert_banner, modal_sheet, prism_modal_scroll_fade_for, prism_pill_button,
    tiny_tag_pill,
};
use rune::{Color, Cursor, Cx, El, ScrollSpec, col, el, row, text};

use crate::app_state::{ActiveModal, DashboardStyle, HacAppState, OnboardingPreset};
use crate::commands::AppCommand;

thread_local! {
    static MODAL_IS_GPU: Cell<bool> = const { Cell::new(false) };
}

struct ModalGpuScope(bool);

impl ModalGpuScope {
    fn enter(is_gpu: bool) -> Self {
        let prev = MODAL_IS_GPU.with(|cell| cell.replace(is_gpu));
        Self(prev)
    }
}

impl Drop for ModalGpuScope {
    fn drop(&mut self) {
        MODAL_IS_GPU.with(|cell| cell.set(self.0));
    }
}

pub(super) fn modal_is_gpu() -> bool {
    MODAL_IS_GPU.with(Cell::get)
}

/// Shared modal sheet builder ensuring inner `prism_select` / popover layers pushed before
/// calling `prism_modal_sheet` always paint **above** the modal dialog overlay.
#[allow(clippy::too_many_arguments)]
pub(super) fn prism_modal_sheet(
    theme: &HacTheme,
    key: &str,
    title: &str,
    subtitle: Option<&str>,
    width: f32,
    max_height: Option<f32>,
    body: Vec<El>,
    footer: Vec<El>,
    layer: &mut Vec<El>,
) {
    let mut spec = ModalSheetSpec::new(key, title, true).width(width);
    if let Some(sub) = subtitle.filter(|s| !s.trim().is_empty()) {
        spec = spec.subtitle(sub);
    }
    let body_cap = max_height
        .map(|h| (h - 136.0).clamp(240.0, 620.0))
        .unwrap_or(560.0);
    let is_gpu = MODAL_IS_GPU.with(Cell::get);
    let scroll_body = col()
        .key(format!("{key}-body-scroll"))
        .w_full()
        .max_h(body_cap)
        .pt(4.0)
        .pb(6.0)
        .gap(12.0)
        .scroll(ScrollSpec::default())
        .scroll_fade(prism_modal_scroll_fade_for(is_gpu))
        .children(body);

    let popovers_len = layer.len();
    modal_sheet(
        theme,
        &spec,
        vec![scroll_body],
        footer,
        |st: &mut HacAppState| st.close_modal(),
        layer,
    );
    if popovers_len > 0 {
        layer.rotate_left(popovers_len);
    }
}

/// Renders the currently active modal into `layer` (overlays above the main layout).
pub fn view_active_modal(
    state: &HacAppState,
    theme: &HacTheme,
    s: &'static UiStrings,
    cx: &mut Cx<HacAppState>,
    layer: &mut Vec<El>,
) {
    if matches!(state.modal, ActiveModal::None) {
        return;
    }

    let _gpu_scope = ModalGpuScope::enter(cx.renderer_kind().is_gpu());
    let mut modal_layer: Vec<El> = Vec::new();
    let guide_width = (cx.window_width() - 32.0).clamp(320.0, 576.0);
    match &state.modal {
        ActiveModal::None => {}
        ActiveModal::AgentAudit(audit) => {
            super::agent::view_audit(audit, theme, s, &mut modal_layer)
        }
        ActiveModal::AgentHelp => {
            super::agent::view_help(theme, s, &mut modal_layer);
        }
        ActiveModal::QrImport(draft) => {
            proxies_modals::view_qr_import_modal(state, draft, theme, s, &mut modal_layer);
        }
        ActiveModal::SmartSettings(draft) => {
            proxies_modals::view_smart_settings(state, draft, theme, s, &mut modal_layer)
        }
        ActiveModal::NodeEditor(draft) => {
            proxies_modals::view_node_editor_modal(state, draft, theme, s, &mut modal_layer);
        }
        ActiveModal::ChainEditor(draft) => {
            proxies_modals::view_chain_editor_modal(state, draft, theme, s, &mut modal_layer);
        }
        ActiveModal::ImportDialog(draft) => {
            proxies_modals::view_import_modal(state, draft, theme, s, &mut modal_layer);
        }
        ActiveModal::GroupEditor(draft) => {
            proxies_modals::view_group_editor_modal(state, draft, theme, s, &mut modal_layer);
        }
        ActiveModal::OverridesEditor(draft) => {
            routing_policy_modals::view_overrides_modal(state, draft, theme, s, &mut modal_layer);
        }
        ActiveModal::PolicyGroupEditor(draft) => {
            routing_policy_modals::view_policy_group_modal(
                state,
                draft,
                theme,
                s,
                &mut modal_layer,
            );
        }
        ActiveModal::RoutingRuleEditor(draft) => {
            routing_policy_modals::view_routing_rule_modal(
                state,
                draft,
                theme,
                s,
                &mut modal_layer,
            );
        }
        ActiveModal::RoutingProfilesManager(draft) => {
            routing_policy_modals::view_routing_profiles_manager_modal(
                state,
                draft,
                theme,
                s,
                &mut modal_layer,
            );
        }
        ActiveModal::RuleSetsDialog => {
            routing_policy_modals::view_rule_sets_modal(state, theme, s, &mut modal_layer);
        }
        ActiveModal::PerAppManualRule(draft) => {
            routing_policy_modals::view_per_app_manual_rule_modal(
                state,
                draft,
                theme,
                s,
                &mut modal_layer,
            );
        }
        ActiveModal::QuickRoute(draft) => {
            routing_policy_modals::view_quick_route_modal(state, draft, theme, s, &mut modal_layer);
        }
        ActiveModal::ConnectionDetail(detail) => {
            super::telemetry::view_connection_detail_modal(
                state,
                detail,
                theme,
                s,
                &mut modal_layer,
            );
        }
        ActiveModal::SettingsTextEditor(draft) => {
            settings_tools_modals::view_settings_text_editor_modal(
                state,
                draft,
                theme,
                s,
                &mut modal_layer,
            );
        }
        ActiveModal::ControllerEditor(draft) => {
            settings_tools_modals::view_controller_editor_modal(
                state,
                draft,
                theme,
                s,
                &mut modal_layer,
            );
        }
        ActiveModal::ConfigPreview(draft) => {
            settings_tools_modals::view_config_preview_modal(draft, theme, s, &mut modal_layer);
        }
        ActiveModal::BackupImport => {
            settings_tools_modals::view_backup_import_modal(state, theme, s, &mut modal_layer);
        }
        ActiveModal::LinuxManualPrivilege { command } => {
            settings_tools_modals::view_linux_manual_privilege_modal(
                command,
                theme,
                s,
                &mut modal_layer,
            );
        }
        ActiveModal::ServiceRecovery | ActiveModal::PrivilegePrompt { .. }
            if !state.tun_supported() && !state.bridge_supported() =>
        {
            view_mode_guide_modal(state, theme, s, guide_width, &mut modal_layer);
        }
        ActiveModal::ServiceRecovery => {
            view_privilege_prompt_modal(state, false, theme, s, &mut modal_layer);
        }
        ActiveModal::PrivilegePrompt { for_winbridge } => {
            view_privilege_prompt_modal(state, *for_winbridge, theme, s, &mut modal_layer);
        }
        ActiveModal::CloudSyncEditor(kind) => {
            settings_tools_modals::view_cloud_sync_editor_modal(
                state,
                *kind,
                theme,
                s,
                &mut modal_layer,
            );
        }
        ActiveModal::DataDirEditor => {
            settings_tools_modals::view_data_dir_editor_modal(state, theme, s, &mut modal_layer);
        }
        ActiveModal::LocalProxyDialog => {
            settings_tools_modals::view_local_proxy_modal(state, theme, s, &mut modal_layer);
        }
        ActiveModal::TailscalePeerDetail(stable_id) => {
            settings_tools_modals::view_tailscale_peer_detail_modal(
                state,
                stable_id,
                theme,
                s,
                &mut modal_layer,
            );
        }
        ActiveModal::TrafficFilter => {
            settings_tools_modals::view_traffic_filter_modal(state, theme, s, &mut modal_layer);
        }
        ActiveModal::Onboarding => {
            view_onboarding_modal(state, theme, s, guide_width, &mut modal_layer)
        }
        ActiveModal::StartupUpdate => view_startup_update_modal(state, theme, s, &mut modal_layer),
        ActiveModal::StylePicker => view_style_picker_modal(state, theme, s, &mut modal_layer),
        ActiveModal::ModeGuide => {
            view_mode_guide_modal(state, theme, s, guide_width, &mut modal_layer)
        }
        ActiveModal::Confirm(cfg) => {
            let cmd = cfg.on_confirm.clone();
            let spec = ModalSheetSpec::new("modal-confirm", &cfg.title, true).width(400.0);
            let body = vec![
                text(cfg.description.clone())
                    .font(theme.ty.body)
                    .color(theme.tokens.text_muted)
                    .wrap()
                    .w_full(),
            ];
            let footer = vec![
                prism_pill_button(
                    theme,
                    "modal-confirm-cancel",
                    s.cancel,
                    None,
                    PrismButtonVariant::Ghost,
                    PrismButtonSize::Md,
                    false,
                    |st: &mut HacAppState| st.close_modal(),
                ),
                prism_pill_button(
                    theme,
                    "modal-confirm-confirm",
                    cfg.confirm_label.clone(),
                    Some(if cfg.destructive {
                        HacGlyph::Delete
                    } else {
                        HacGlyph::Check
                    }),
                    if cfg.destructive {
                        PrismButtonVariant::Danger
                    } else {
                        PrismButtonVariant::Primary
                    },
                    PrismButtonSize::Md,
                    false,
                    move |st: &mut HacAppState| {
                        st.close_modal();
                        st.dispatch(cmd.clone());
                    },
                ),
            ];
            modal_sheet(
                theme,
                &spec,
                body,
                footer,
                |st: &mut HacAppState| st.close_modal(),
                &mut modal_layer,
            );
        }
    }
    layer.extend(modal_layer);
}

// ---------------------------------------------------------------------------
// Two-step onboarding with platform-specific connection choices.
// ---------------------------------------------------------------------------

fn view_onboarding_modal(
    state: &HacAppState,
    theme: &HacTheme,
    s: &'static UiStrings,
    width: f32,
    layer: &mut Vec<El>,
) {
    let t = &theme.tokens;
    let is_en = s.locale == ResolvedLocale::En;
    let isolated = state.launch.isolates_macos_proxy(state.platform);
    let has_bridge = state.platform != PlatformKind::MacOS && !isolated && state.bridge_supported();
    let is_mac = state.platform == PlatformKind::MacOS;
    let step = state.modal_edits.onboarding_step.min(1);

    let step_dots = row()
        .w_full()
        .center_y()
        .justify_center()
        .gap(6.0)
        .child(
            el().size(if step == 0 { 22.0 } else { 6.0 }, 6.0)
                .radius(3.0)
                .fill(if step == 0 {
                    t.primary
                } else {
                    t.text_faint.alpha(0.35)
                }),
        )
        .child(
            el().size(if step == 1 { 22.0 } else { 6.0 }, 6.0)
                .radius(3.0)
                .fill(if step == 1 {
                    t.primary
                } else {
                    t.text_faint.alpha(0.35)
                }),
        );

    let mut body: Vec<El> = vec![step_dots];

    let footer: Vec<El> = if step == 0 {
        let mut cards: Vec<(HacGlyph, &str, &str, &str)> = vec![(
            HacGlyph::LocalProxy,
            s.system_proxy,
            match s.locale {
                ResolvedLocale::En => "Browsers & Apps",
                ResolvedLocale::ZhTw => "瀏覽器與一般應用程式",
                ResolvedLocale::ZhCn => "浏览器与常规软件",
            },
            if isolated {
                s.macos_isolated_proxy
            } else if is_mac {
                s.macos_system_hint
            } else if is_en {
                "Routes browsers and proxy-aware desktop apps with zero driver overhead."
            } else {
                "为浏览器及支持系统代理的软件配置本地端口，无需驱动、零额外开销。"
            },
        )];
        if has_bridge {
            cards.push((
                HacGlyph::Apps,
                s.win_bridge_mode,
                if is_en { "Recommended Pair" } else { "推荐搭配" },
                if is_en {
                    "Transparently captures only the apps you choose (Git, CLI, IDEs) alongside System Proxy."
                } else {
                    "按进程精准接管不走系统代理的软件（Git、终端、IDE、游戏），可与系统代理同开。"
                },
            ));
        }
        if !isolated && state.tun_supported() {
            cards.push((
                HacGlyph::Bolt,
                s.tun_mode,
                if is_mac {
                    s.macos_network_service
                } else if is_en {
                    "Full-Device NIC"
                } else {
                    "全机虚拟网卡"
                },
                if is_mac {
                    s.macos_tun_scope
                } else if is_en {
                    "Creates a virtual network adapter to capture all system traffic including UDP."
                } else {
                    "建立虚拟网卡接管整机流量（含未知子进程与 UDP），适合全机兜底场景。"
                },
            ));
        }
        if state.platform == PlatformKind::MacOS {
            cards.push((
                HacGlyph::Connections,
                s.local_proxy,
                "HTTP / SOCKS",
                s.macos_local_hint,
            ));
        }

        for (glyph, title, badge, desc) in cards {
            body.push(
                row()
                    .w_full()
                    .padding(14.0)
                    .gap(14.0)
                    .items_start()
                    .radius(18.0)
                    .continuous_corners()
                    .fill(t.block)
                    .border(1.0, t.card_border)
                    .child(
                        el().size(38.0, 38.0)
                            .radius(12.0)
                            .continuous_corners()
                            .fill(t.primary_soft)
                            .center()
                            .child(hac_icon(glyph, 19.0, t.primary, false)),
                    )
                    .child(
                        col()
                            .grow(1.0)
                            .shrink()
                            .min_w(0.0)
                            .gap(4.0)
                            .child(
                                row()
                                    .center_y()
                                    .gap(8.0)
                                    .child(
                                        text(title)
                                            .font(theme.ty.row_title_medium)
                                            .color(t.text)
                                            .single_line(),
                                    )
                                    .child(tiny_tag_pill(theme, badge, Some(t.primary))),
                            )
                            .child(
                                text(desc)
                                    .font(theme.ty.caption)
                                    .color(t.text_muted)
                                    .wrap()
                                    .w_full(),
                            ),
                    ),
            );
        }

        vec![
            prism_pill_button(
                theme,
                "onboarding-skip",
                s.onboarding_skip,
                None,
                PrismButtonVariant::Ghost,
                PrismButtonSize::Md,
                false,
                |st: &mut HacAppState| st.close_modal(),
            ),
            prism_pill_button(
                theme,
                "onboarding-next",
                if is_en { "Next" } else { "下一步" },
                Some(HacGlyph::ChevronRight),
                PrismButtonVariant::Primary,
                PrismButtonSize::Md,
                false,
                |st: &mut HacAppState| {
                    st.modal_edits.onboarding_step = 1;
                },
            ),
        ]
    } else {
        let selected = state.modal_edits.onboarding_preset;
        let mut presets: Vec<(OnboardingPreset, &str, &str, &str, bool)> = Vec::new();
        if has_bridge {
            presets.push((
                OnboardingPreset::SysAndBridge,
                if is_en {
                    "System Proxy + App Bridge"
                } else {
                    "系统代理 + 透明代理"
                },
                s.onboarding_preset_recommended,
                if is_en {
                    "Best daily balance: browsers use System Proxy while selected dev tools & CLIs route via App Bridge."
                } else {
                    "日常最佳平衡：浏览器走系统代理，终端与开发工具按进程走透明代理。"
                },
                true,
            ));
        }
        if !is_mac {
            presets.push((
                OnboardingPreset::SysOnly,
                if is_en {
                    "System Proxy Only"
                } else {
                    "仅系统代理"
                },
                s.onboarding_preset_no_uac,
                if is_en {
                    "Lightweight browser & app proxy without installing any background service."
                } else {
                    "零权限、零驱动开销，适合纯浏览器与常规桌面软件使用。"
                },
                false,
            ));
            presets.push((
                OnboardingPreset::TunOnly,
                if is_en {
                    "TUN Mode Only"
                } else {
                    "仅 TUN 虚拟网卡"
                },
                s.onboarding_preset_whole_machine,
                if is_en {
                    "Captures every process & UDP stream via a system virtual network interface."
                } else {
                    "全机接管所有进程与 UDP 流量，适合外服游戏或复杂网络环境。"
                },
                true,
            ));
        } else if !isolated {
            presets.push((
                OnboardingPreset::SysOnly,
                s.system_proxy,
                if has_bridge && state.privilege.win_bridge_available {
                    "HTTP / SOCKS"
                } else {
                    s.onboarding_preset_recommended
                },
                s.macos_system_hint,
                false,
            ));
        }
        if is_mac && !isolated && state.tun_supported() {
            presets.push((
                OnboardingPreset::TunOnly,
                s.macos_tun_preset,
                s.macos_network_service,
                s.macos_tun_scope,
                true,
            ));
        }
        if is_mac {
            presets.push((
                OnboardingPreset::LocalOnly,
                s.local_proxy,
                "HTTP / SOCKS",
                s.macos_local_hint,
                false,
            ));
        }

        let mut needs_elev = false;
        for (idx, (preset, title, tag, desc, elev)) in presets.into_iter().enumerate() {
            let is_sel = selected == preset;
            if is_sel {
                needs_elev = elev;
            }
            let radio_dot = el()
                .size(18.0, 18.0)
                .radius(9.0)
                .fill(if is_sel {
                    t.primary
                } else {
                    Color::TRANSPARENT
                })
                .border(1.5, if is_sel { t.primary } else { t.text_faint })
                .center()
                .child(if is_sel {
                    el().size(6.0, 6.0).radius(3.0).fill(t.on_primary)
                } else {
                    el()
                });

            body.push(
                row()
                    .key(format!("onboarding-preset-{idx}"))
                    .role("radio")
                    .label(title)
                    .focusable(true)
                    .cursor(Cursor::Pointer)
                    .w_full()
                    .padding(14.0)
                    .gap(12.0)
                    .items_start()
                    .radius(18.0)
                    .continuous_corners()
                    .fill(if is_sel { t.primary_soft } else { t.block })
                    .border(1.0, t.card_border)
                    .hover_fill(if is_sel { t.primary_soft } else { t.hover })
                    .on_press(move |st: &mut HacAppState| {
                        st.modal_edits.onboarding_preset = preset;
                    })
                    .child(el().pt(2.0).child(radio_dot))
                    .child(
                        col()
                            .grow(1.0)
                            .shrink()
                            .min_w(0.0)
                            .gap(4.0)
                            .child(
                                row()
                                    .center_y()
                                    .gap(8.0)
                                    .child(
                                        text(title)
                                            .font(theme.ty.row_title_medium)
                                            .color(t.text)
                                            .single_line(),
                                    )
                                    .child(tiny_tag_pill(
                                        theme,
                                        tag,
                                        if is_sel { Some(t.primary) } else { None },
                                    )),
                            )
                            .child(
                                text(desc)
                                    .font(theme.ty.caption)
                                    .color(t.text_muted)
                                    .wrap()
                                    .w_full(),
                            ),
                    ),
            );
        }

        let bridge_auth =
            selected == OnboardingPreset::SysAndBridge && state.bridge_needs_service();
        let require_auth = if selected == OnboardingPreset::SysAndBridge {
            state.win_bridge_needs_auth()
        } else {
            needs_elev && !state.privilege.tun_ready
        };
        if require_auth {
            body.push(inline_alert_banner(
                theme,
                AlertTone::Warning,
                None,
                if is_mac {
                    s.macos_network_approval(state.privilege.service_installed).0
                } else if bridge_auth && state.privilege.service_installed {
                    s.bridge_update_linux
                } else if is_en {
                    "This preset requires core elevation. Clicking Start will request one-time authorization."
                } else {
                    "该方案需要核心系统权限，点击下方按钮将申请一次性授权并完成配置。"
                },
                None,
            ));
        }

        let finish_label = if require_auth {
            s.onboarding_authorize_start
        } else {
            s.onboarding_get_started
        };

        vec![
            prism_pill_button(
                theme,
                "onboarding-back",
                s.back,
                Some(HacGlyph::Back),
                PrismButtonVariant::Ghost,
                PrismButtonSize::Md,
                false,
                |st: &mut HacAppState| {
                    st.modal_edits.onboarding_step = 0;
                },
            ),
            prism_pill_button(
                theme,
                "onboarding-finish",
                finish_label,
                Some(HacGlyph::Check),
                PrismButtonVariant::Primary,
                PrismButtonSize::Md,
                false,
                move |st: &mut HacAppState| {
                    let chosen = st.modal_edits.onboarding_preset;
                    if is_mac && require_auth {
                        // Leave the user's existing intake intact until macOS
                        // has approved the requested component.
                        st.close_modal();
                        st.dispatch(AppCommand::ManageMacNetwork {
                            action: crate::commands::MacNetworkAction::ApplyPreset,
                        });
                        return;
                    }
                    match chosen {
                        OnboardingPreset::SysAndBridge => {
                            st.settings.system_proxy_enabled = true;
                            st.settings.win_bridge_enabled = st.bridge_supported() && !bridge_auth;
                            st.settings.tun_enabled = false;
                        }
                        OnboardingPreset::SysOnly => {
                            st.settings.system_proxy_enabled = true;
                            st.settings.win_bridge_enabled = false;
                            st.settings.tun_enabled = false;
                        }
                        OnboardingPreset::LocalOnly | OnboardingPreset::TunOnly => {
                            st.settings.system_proxy_enabled = false;
                            st.settings.win_bridge_enabled = false;
                            st.settings.tun_enabled =
                                chosen == OnboardingPreset::TunOnly && st.tun_supported();
                        }
                    }
                    st.dispatch(AppCommand::SaveSettings {
                        settings: Box::new(st.settings.clone()),
                        fields: vec![
                            "systemProxyEnabled".into(),
                            "winBridgeEnabled".into(),
                            "tunEnabled".into(),
                        ],
                        reload_if_running: true,
                    });
                    if bridge_auth {
                        st.dispatch(AppCommand::AuthorizeBridge { enable_after: true });
                    } else if require_auth {
                        st.dispatch(AppCommand::InstallService);
                    }
                    st.close_modal();
                },
            ),
        ]
    };

    prism_modal_sheet(
        theme,
        "modal-onboarding",
        s.onboarding_title,
        None,
        width,
        Some(580.0),
        body,
        footer,
        layer,
    );
}

// ---------------------------------------------------------------------------
// StartupUpdate Hero Modal (396pt Centered Sheet)
// ---------------------------------------------------------------------------

fn clean_release_notes_bullets(raw: &str) -> Vec<String> {
    raw.lines()
        .map(str::trim)
        .filter(|l| !l.is_empty() && !l.starts_with('#'))
        .map(|l| {
            l.trim_start_matches(['-', '*', '•', ' '])
                .replace("**", "")
                .replace('`', "")
        })
        .filter(|l| !l.is_empty())
        .take(8)
        .collect()
}

fn view_startup_update_modal(
    state: &HacAppState,
    theme: &HacTheme,
    s: &'static UiStrings,
    layer: &mut Vec<El>,
) {
    let t = &theme.tokens;
    let is_en = s.locale == ResolvedLocale::En;
    let cur_ver = format!("v{}", state.app_version);
    let latest_ver = state
        .update_state
        .release
        .as_ref()
        .map(|r| r.latest_version.clone())
        .unwrap_or_default();
    let latest_tag = if latest_ver.is_empty() {
        "--".to_string()
    } else {
        format!("v{latest_ver}")
    };
    let notes_raw = state
        .update_state
        .release
        .as_ref()
        .map(|r| r.release_notes.as_str())
        .unwrap_or("");
    let bullets = clean_release_notes_bullets(notes_raw);

    let hero = col()
        .w_full()
        .items_center()
        .gap(10.0)
        .pt(4.0)
        .child(hacbox_app_icon(theme, 52.0))
        .child(
            row()
                .center_y()
                .gap(8.0)
                .child(tiny_tag_pill(theme, cur_ver, None))
                .child(text("→").font(theme.ty.caption).color(t.text_muted))
                .child(tiny_tag_pill(theme, latest_tag, Some(t.primary))),
        );

    let mut body: Vec<El> = vec![hero];
    if !bullets.is_empty() {
        let mut notes_col = col()
            .w_full()
            .padding(14.0)
            .gap(6.0)
            .radius(16.0)
            .continuous_corners()
            .fill(t.block);
        for line in bullets {
            notes_col = notes_col.child(
                row()
                    .w_full()
                    .items_start()
                    .gap(8.0)
                    .child(
                        el().pt(6.0)
                            .child(el().size(4.0, 4.0).radius(2.0).fill(t.primary)),
                    )
                    .child(
                        text(line)
                            .font(theme.ty.caption)
                            .color(t.text)
                            .wrap()
                            .grow(1.0)
                            .shrink()
                            .min_w(0.0),
                    ),
            );
        }
        body.push(notes_col);
    }

    let primary_cta = prism_pill_button(
        theme,
        "modal-startup-upd-download",
        s.update_download_action,
        Some(HacGlyph::Download),
        PrismButtonVariant::Primary,
        PrismButtonSize::Lg,
        false,
        |st: &mut HacAppState| {
            st.close_modal();
            st.open_updates_tab(crate::app_state::UpdateTab::App);
            st.dispatch(AppCommand::DownloadUpdate);
        },
    )
    .w_full();

    let skip_ver = latest_ver.clone();
    let secondary_row = row()
        .w_full()
        .gap(8.0)
        .child(
            prism_pill_button(
                theme,
                "modal-startup-upd-later",
                if is_en { "Later" } else { "稍后提醒" },
                None,
                PrismButtonVariant::Ghost,
                PrismButtonSize::Md,
                false,
                |st: &mut HacAppState| st.close_modal(),
            )
            .grow(1.0)
            .shrink(),
        )
        .child(
            prism_pill_button(
                theme,
                "modal-startup-upd-skip",
                s.update_skip_version,
                None,
                PrismButtonVariant::Ghost,
                PrismButtonSize::Md,
                false,
                move |st: &mut HacAppState| {
                    if !skip_ver.is_empty() {
                        st.dispatch(AppCommand::DismissUpdateVersion(skip_ver.clone()));
                    }
                    st.close_modal();
                },
            )
            .grow(1.0)
            .shrink(),
        );

    body.push(primary_cta);
    body.push(secondary_row);

    prism_modal_sheet(
        theme,
        "modal-startup-update",
        s.startup_update_title,
        None,
        396.0,
        Some(520.0),
        body,
        vec![],
        layer,
    );
}

// ---------------------------------------------------------------------------
// StylePicker (2×2 Dashboard Style Wireframe Modal)
// ---------------------------------------------------------------------------

fn view_style_picker_modal(
    state: &HacAppState,
    theme: &HacTheme,
    s: &'static UiStrings,
    layer: &mut Vec<El>,
) {
    let current = state.dashboard_style.to_kind();
    let make_card = |kind: DashboardStyleKind| {
        let key = format!("modal-style-picker-{}", kind.as_id().to_ascii_lowercase());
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
                let settings = Box::new(st.settings.clone());
                st.dispatch(AppCommand::SaveSettings {
                    settings,
                    fields: vec!["dashboardStyle".to_string()],
                    reload_if_running: false,
                });
                st.close_modal();
            },
        )
    };

    let grid = col()
        .w_full()
        .pt(2.0)
        .gap(14.0)
        .child(
            row()
                .w_full()
                .gap(14.0)
                .child(make_card(DashboardStyleKind::Landmark))
                .child(make_card(DashboardStyleKind::Bento)),
        )
        .child(
            row()
                .w_full()
                .gap(14.0)
                .child(make_card(DashboardStyleKind::Minimal))
                .child(make_card(DashboardStyleKind::Compact)),
        );

    let spec =
        ModalSheetSpec::new("modal-style-picker", s.dashboard_style_title, true).width(512.0);
    modal_sheet(
        theme,
        &spec,
        vec![grid],
        vec![],
        |st: &mut HacAppState| st.close_modal(),
        layer,
    );
}

// ---------------------------------------------------------------------------
// ModeGuide (3-Card Intake Guide Modal — Electron Image 6)
// ---------------------------------------------------------------------------

struct GuideModeItem {
    glyph: HacGlyph,
    title: &'static str,
    badge: &'static str,
    badge_accent: Option<Color>,
    summary: &'static str,
    detail: &'static str,
}

fn view_mode_guide_modal(
    state: &HacAppState,
    theme: &HacTheme,
    s: &'static UiStrings,
    width: f32,
    layer: &mut Vec<El>,
) {
    let t = &theme.tokens;
    let is_windows = state.platform == PlatformKind::Windows;

    let (modes, combo_label, combo_body, tip_label, tip_body, rerun_label) = match s.locale {
        _ if state.platform == PlatformKind::MacOS => (
            {
                let mut modes = Vec::new();
                if state.tun_supported() {
                    modes.push(GuideModeItem {
                        glyph: HacGlyph::Bolt,
                        title: s.tun_mode,
                        badge: s.macos_network_service,
                        badge_accent: Some(t.primary),
                        summary: s.macos_tun_scope,
                        detail: s.macos_network_hint,
                    });
                }
                modes
            },
            s.system_proxy,
            s.macos_system_hint,
            s.local_proxy,
            s.macos_local_hint,
            match s.locale {
                ResolvedLocale::En => "Run setup again",
                ResolvedLocale::ZhTw => "重新設定引導",
                ResolvedLocale::ZhCn => "重新配置引导",
            },
        ),
        ResolvedLocale::En => {
            let mut m = vec![GuideModeItem {
                glyph: HacGlyph::LocalProxy,
                title: "System Proxy",
                badge: "Browsers & Apps",
                badge_accent: Some(t.primary),
                summary: "Routes Chrome, Edge, and proxy-aware desktop apps through the local HTTP/SOCKS5 port.",
                detail: "Zero driver overhead. Best kept on for daily browsing.",
            }];
            if is_windows {
                m.push(GuideModeItem {
                    glyph: HacGlyph::Apps,
                    title: "App Bridge",
                    badge: "Recommended Pair",
                    badge_accent: Some(t.green),
                    summary: "Transparently captures only the apps you check (Git, CLI tools, IDEs, games) without creating a virtual NIC.",
                    detail: "Works alongside System Proxy. Supports 1-click CLI config sync for Git, npm, pip, and Cargo/Go.",
                });
            }
            m.push(GuideModeItem {
                glyph: HacGlyph::Bolt,
                title: "TUN Mode",
                badge: "Full-Device NIC",
                badge_accent: None,
                summary: "Creates a virtual network interface to capture all system traffic, including hidden child processes and UDP.",
                detail: if is_windows {
                    "Mutually exclusive with App Bridge. Configure Bypass / Proxy-Only lists independently in TUN Per-App."
                } else {
                    "Configure Bypass / Proxy-Only rules independently in TUN Per-App."
                },
            });
            (
                m,
                "Recommended Setup: ",
                if is_windows {
                    "Each mode works independently (System Proxy is not required by the others). For daily use, keep System Proxy + App Bridge together; switch to TUN Mode alone for whole-machine capture or UDP games."
                } else {
                    "System Proxy and TUN Mode work independently. Keep System Proxy on for browsers, or switch to TUN Mode when non-proxy-aware terminals or IDEs need routing."
                },
                "Quick Discovery: ",
                "If an app fails to route, open Tools -> Connections to inspect its active process and add it to App Bridge / TUN.",
                "Setup Wizard",
            )
        }
        ResolvedLocale::ZhTw => {
            let mut m = vec![GuideModeItem {
                glyph: HacGlyph::LocalProxy,
                title: "系統代理",
                badge: "瀏覽器與常規軟體",
                badge_accent: Some(t.primary),
                summary: "設定系統 HTTP / SOCKS5 代理連接埠，瀏覽器及支援系統代理的桌面軟體會自動套用。",
                detail: "無需驅動、零額外開銷，建議日常常駐開啟。",
            }];
            if is_windows {
                m.push(GuideModeItem {
                    glyph: HacGlyph::Apps,
                    title: "透明代理",
                    badge: "Windows 推薦搭配",
                    badge_accent: Some(t.green),
                    summary: "針對不走系統代理的軟體（如 Git、終端 CLI、開發工具、遊戲客戶端）按處理程序精準接管並嗅探網域。",
                    detail: "不建立虛擬網卡，可與「系統代理」同時開啟；支援一鍵「同步設定」寫入本地工具。",
                });
            }
            m.push(GuideModeItem {
                glyph: HacGlyph::Bolt,
                title: "TUN 模式",
                badge: "全機虛擬網卡",
                badge_accent: None,
                summary: "建立虛擬網卡接管整機流量（含未知子處理程序與 UDP），適合需要全局兜底的場景。",
                detail: if is_windows {
                    "與「透明代理」互斥；可在「TUN 分應用」中單獨設定略過或僅代理名單。"
                } else {
                    "可在「TUN 分應用」中單獨設定略過或僅代理名單。"
                },
            });
            (
                m,
                "日常推薦組合：",
                if is_windows {
                    "三個開關可獨立啟用（系統代理並非透明代理或 TUN 的前提）。日常推薦「系統代理 + 透明代理」同開；若需整機接管或 UDP 遊戲，可單開「TUN 模式」。"
                } else {
                    "系統代理與 TUN 模式可獨立啟用。日常開啟「系統代理」，需要接管終端或底層程式時可單開「TUN 模式」。"
                },
                "排障小技巧：",
                "若某軟體走不通，前往「工具 → 活躍連線」檢視實際連網處理程序並加入透明代理或 TUN 分應用。",
                "重新引導",
            )
        }
        ResolvedLocale::ZhCn => {
            let mut m = vec![GuideModeItem {
                glyph: HacGlyph::LocalProxy,
                title: "系统代理",
                badge: "浏览器与常规软件",
                badge_accent: Some(t.primary),
                summary: "配置系统 HTTP / SOCKS5 代理端口，浏览器及支持系统代理的桌面软件会自动生效。",
                detail: "无需驱动、零额外开销，建议日常常驻开启。",
            }];
            if is_windows {
                m.push(GuideModeItem {
                    glyph: HacGlyph::Apps,
                    title: "透明代理",
                    badge: "Windows 推荐搭配",
                    badge_accent: Some(t.green),
                    summary: "针对不走系统代理的软件（如 Git、终端 CLI、开发工具、游戏客户端）按进程精准接管并嗅探域名。",
                    detail: "不创建虚拟网卡，可与「系统代理」同时开启；支持一键「同步配置」写入本地工具。",
                });
            }
            m.push(GuideModeItem {
                glyph: HacGlyph::Bolt,
                title: "TUN 模式",
                badge: "全机虚拟网卡",
                badge_accent: None,
                summary: "创建虚拟网卡接管整机流量（含未知子进程与 UDP），适合需要全机兜底或外服游戏的场景。",
                detail: if is_windows {
                    "与「透明代理」互斥；可在「TUN 分应用」单独设置绕过或仅代理白名单。"
                } else {
                    "可在「TUN 分应用」单独设置绕过或仅代理白名单。"
                },
            });
            (
                m,
                "日常推荐组合：",
                if is_windows {
                    "三个开关互相独立（系统代理并非另外两种的前提）。日常推荐「系统代理 + 透明代理」同开；若需整机兜底或 UDP 游戏，直接单开「TUN 模式」即可。"
                } else {
                    "系统代理与 TUN 模式互相独立。日常开启「系统代理」，需要接管终端或底层不走代理的程序时可单开「TUN 模式」。"
                },
                "排障小技巧：",
                "若某软件走不通，去「工具 → 活跃连接」找到实际连网进程，点击加入透明代理或 TUN 分应用即可一键收录。",
                "重新配置引导",
            )
        }
    };

    let mut mode_cards = col().w_full().gap(10.0);
    for m in modes {
        let icon_well = el()
            .size(36.0, 36.0)
            .radius(11.0)
            .continuous_corners()
            .fill(t.primary.alpha(0.12))
            .center()
            .child(hac_icon(m.glyph, 18.0, t.primary, false))
            .a11y_hidden();

        let copy_col = col()
            .grow(1.0)
            .shrink()
            .min_w(0.0)
            .gap(4.0)
            .child(
                row()
                    .w_full()
                    .center_y()
                    .flex_wrap()
                    .gap(8.0)
                    .child(
                        text(m.title)
                            .font(theme.ty.row_title_medium)
                            .color(t.text)
                            .single_line(),
                    )
                    .child(tiny_tag_pill(theme, m.badge, m.badge_accent)),
            )
            .child(
                text(m.summary)
                    .font(theme.ty.caption)
                    .color(t.text)
                    .wrap()
                    .w_full(),
            )
            .child(
                text(m.detail)
                    .font(theme.ty.micro)
                    .color(t.text_muted)
                    .wrap()
                    .w_full(),
            );

        mode_cards = mode_cards.child(
            row()
                .w_full()
                .padding(14.0)
                .gap(14.0)
                .items_start()
                .radius(18.0)
                .continuous_corners()
                .fill(t.block)
                .border(1.0, t.card_border)
                .child(icon_well)
                .child(copy_col),
        );
    }

    let tip_box = col()
        .w_full()
        .px(16.0)
        .py(12.0)
        .gap(8.0)
        .radius(16.0)
        .continuous_corners()
        .fill(t.primary.alpha(0.07))
        .child(
            col()
                .w_full()
                .gap(2.0)
                .child(
                    text(combo_label)
                        .font(theme.ty.caption_medium)
                        .color(t.primary),
                )
                .child(
                    text(combo_body)
                        .font(theme.ty.caption)
                        .color(t.text)
                        .wrap()
                        .w_full(),
                ),
        )
        .child(
            col()
                .w_full()
                .gap(2.0)
                .child(
                    text(tip_label)
                        .font(theme.ty.caption_medium)
                        .color(t.primary),
                )
                .child(
                    text(tip_body)
                        .font(theme.ty.caption)
                        .color(t.text_muted)
                        .wrap()
                        .w_full(),
                ),
        );

    let footer_row = row()
        .w_full()
        .pt(4.0)
        .center_y()
        .justify_between()
        .child(prism_pill_button(
            theme,
            "mode-guide-rerun-onboarding",
            rerun_label,
            None,
            PrismButtonVariant::Ghost,
            PrismButtonSize::Sm,
            false,
            |st: &mut HacAppState| {
                st.open_onboarding();
            },
        ))
        .child(prism_pill_button(
            theme,
            "modal-mode-guide-done",
            s.done,
            None,
            PrismButtonVariant::Primary,
            PrismButtonSize::Sm,
            false,
            |st: &mut HacAppState| st.close_modal(),
        ));

    let spec = ModalSheetSpec::new("modal-mode-guide", s.usage_guide_title, true).width(width);
    modal_sheet(
        theme,
        &spec,
        vec![mode_cards, tip_box, footer_row],
        vec![],
        |st: &mut HacAppState| st.close_modal(),
        layer,
    );
}

fn view_privilege_prompt_modal(
    state: &HacAppState,
    for_winbridge: bool,
    theme: &HacTheme,
    s: &'static UiStrings,
    layer: &mut Vec<El>,
) {
    let is_linux = state.platform == PlatformKind::Linux;
    let retry = matches!(state.modal, ActiveModal::ServiceRecovery);
    let service_busy = state.platform == PlatformKind::MacOS
        && !retry
        && !for_winbridge
        && crate::commands::mac_network_in_use(&state.status);
    let (mac_desc, mac_cta) = s.macos_network_approval(state.privilege.service_installed);
    let desc = if retry {
        s.service_retry_body
    } else if service_busy {
        s.macos_network_in_use
    } else if state.platform == PlatformKind::MacOS {
        mac_desc
    } else if is_linux {
        if for_winbridge {
            if state.privilege.service_installed {
                s.bridge_update_linux
            } else {
                s.priv_prompt_linux_bridge
            }
        } else {
            s.priv_prompt_linux_tun
        }
    } else if state.privilege.service_installed {
        s.priv_mismatch_win
    } else if for_winbridge {
        s.priv_prompt_win_bridge
    } else {
        s.priv_prompt_win_tun
    };

    let cta_label = if retry {
        s.service_retry_button
    } else if state.platform == PlatformKind::MacOS {
        mac_cta
    } else if is_linux {
        if for_winbridge && state.privilege.service_installed {
            s.bridge_reinstall_linux
        } else {
            s.priv_install_linux
        }
    } else if state.privilege.service_installed {
        s.priv_update_win
    } else {
        s.priv_install_win
    };

    let body = vec![
        text(desc)
            .font(theme.ty.body)
            .color(theme.tokens.text_muted)
            .wrap()
            .w_full(),
    ];
    let footer = vec![
        prism_pill_button(
            theme,
            "modal-priv-cancel",
            s.cancel,
            None,
            PrismButtonVariant::Ghost,
            PrismButtonSize::Md,
            false,
            |st: &mut HacAppState| st.close_modal(),
        ),
        prism_pill_button(
            theme,
            "modal-priv-install",
            cta_label,
            Some(HacGlyph::Key),
            PrismButtonVariant::Primary,
            PrismButtonSize::Md,
            service_busy,
            move |st: &mut HacAppState| {
                if retry {
                    st.clear_service_retry();
                    st.dispatch(AppCommand::RetryServiceRecovery);
                    return;
                }
                st.close_modal();
                if st.platform == PlatformKind::MacOS {
                    st.dispatch(AppCommand::ManageMacNetwork {
                        action: crate::commands::MacNetworkAction::Enable,
                    });
                } else if st.platform == PlatformKind::Linux && for_winbridge {
                    st.dispatch(AppCommand::AuthorizeBridge { enable_after: true });
                } else {
                    st.dispatch(AppCommand::InstallService);
                }
            },
        ),
    ];
    prism_modal_sheet(
        theme,
        "modal-privilege-prompt",
        if retry {
            s.service_retry_title
        } else if state.platform == PlatformKind::MacOS {
            s.macos_network_service
        } else {
            s.priv_prompt_title
        },
        None,
        430.0,
        None,
        body,
        footer,
        layer,
    );
}
