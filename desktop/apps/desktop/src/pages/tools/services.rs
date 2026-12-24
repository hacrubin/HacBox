//! Tailscale Mesh Networking & WebDAV Cloud Sync screens (1:1 Electron `TailscalePage.tsx` & `CloudSyncPage.tsx`):
//! - Tailscale: 7-phase calm Hero when disconnected, Connected Hero + unified `prism_select` Exit Node,
//!   copyable This Device card, Online/Offline Peer lists clicking into Level-3 Peer Detail + Ping modal,
//!   and 5-group validated Settings tab.
//! - CloudSync: WebDAV-only (`hacbox-sync-v1.json`, matching Go `core-daemon`), centered `560pt` calm
//!   2-card layout opening Level-3 WebDAV (w/ 坚果云/Nextcloud/Alist presets), Passphrase, Filename,
//!   and Restore Confirm modals.

use hacbox_core_client::{CoreState, RemoteModuleInfo, TailscaleConfig, TailscalePeerStatus};
use hacbox_platform::PlatformKind;
use hacbox_ui::{
    HacGlyph, HacTheme, Placement, PrismButtonSize, PrismButtonVariant, PrismSelectOption,
    PrismSettingRowSpec, ResolvedLocale, SegmentOption, UiStrings, format_timestamp_datetime,
    hac_icon, hairline_divider_inset, prism_card, prism_embedded_header, prism_group_label,
    prism_grouped_card, prism_pill_button, prism_segmented_control, prism_select,
    prism_setting_row, prism_setting_row_static, prism_sticky_page_for, prism_switch,
    prism_switch_row, prism_top_icon_button, pulsing_status_dot, status_dot, tiny_tag_pill,
};
use rune::{Cx, El, Tx, col, el, row, text};

use crate::app_state::{
    ALL_SYNC_MODULES, CloudSyncEditorKind, ConfirmDialogState, HacAppState,
    SettingsTextEditorDraft, SettingsTextTarget,
};
use crate::commands::AppCommand;
use crate::pages::tool_pages::show_embedded_detail_header;

#[derive(Clone, Copy, PartialEq, Eq)]
enum TailscalePhase {
    Off,
    Idle,
    Inactive,
    NeedsLogin,
    NeedsApproval,
    Failed,
    Connecting,
    Connected,
}

fn classify_tailscale_phase(state: &HacAppState) -> TailscalePhase {
    let enabled = state.settings.tailscale.as_ref().is_some_and(|c| c.enabled);
    if !enabled {
        return TailscalePhase::Off;
    }
    if state.status.state != CoreState::Running {
        return TailscalePhase::Idle;
    }
    let st = &state.tailscale_status;
    if !st.endpoint_active {
        return TailscalePhase::Inactive;
    }
    if st.error.as_deref().is_some_and(|e| !e.trim().is_empty()) {
        return TailscalePhase::Failed;
    }
    let bs = st.backend_state.trim().to_ascii_lowercase();
    if bs == "running" {
        TailscalePhase::Connected
    } else if bs.contains("needslogin") || st.auth_url.as_deref().is_some_and(|u| !u.is_empty()) {
        TailscalePhase::NeedsLogin
    } else if bs.contains("needsmachineauth") || bs.contains("approval") {
        TailscalePhase::NeedsApproval
    } else {
        TailscalePhase::Connecting
    }
}

pub(crate) fn default_machine_hostname(state: &HacAppState) -> String {
    if let Some(name) = state
        .tailscale_status
        .self_peer
        .as_ref()
        .map(|p| p.host_name.trim())
        .filter(|s| !s.is_empty())
    {
        return name.to_string();
    }
    for key in ["COMPUTERNAME", "HOSTNAME"] {
        if let Ok(val) = std::env::var(key) {
            let trimmed = val.trim();
            if !trimmed.is_empty() {
                return trimmed.to_string();
            }
        }
    }
    #[cfg(unix)]
    if let Ok(raw) = std::fs::read_to_string("/etc/hostname") {
        let trimmed = raw.trim();
        if !trimmed.is_empty() {
            return trimmed.to_string();
        }
    }
    "hacbox".to_string()
}

fn compact_control_url_label(raw: Option<&str>, official_label: &str) -> String {
    let trimmed = raw.unwrap_or("").trim();
    if trimmed.is_empty() {
        return official_label.to_string();
    }
    let stripped = trimmed
        .strip_prefix("https://")
        .or_else(|| trimmed.strip_prefix("http://"))
        .unwrap_or(trimmed)
        .trim_end_matches('/');
    if stripped.eq_ignore_ascii_case("controlplane.tailscale.com") {
        return official_label.to_string();
    }
    stripped.to_string()
}

fn save_tailscale_patch(st: &mut HacAppState, edit: impl FnOnce(&mut TailscaleConfig)) {
    let mut cfg = st.settings.tailscale.clone().unwrap_or_default();
    edit(&mut cfg);
    let reload = cfg.enabled;
    st.settings.tailscale = Some(cfg);
    st.dispatch(AppCommand::SaveSettings {
        settings: Box::new(st.settings.clone()),
        fields: vec!["tailscale".into()],
        reload_if_running: reload,
    });
}

fn build_peer_group_card(
    peers: &[&TailscalePeerStatus],
    theme: &HacTheme,
    s: &'static UiStrings,
    online: bool,
    key_prefix: &str,
) -> El {
    let t = &theme.tokens;
    let mut rows: Vec<El> = Vec::with_capacity(peers.len() * 2);
    for (idx, peer) in peers.iter().enumerate() {
        if idx > 0 {
            rows.push(hairline_divider_inset(theme, 44.0, 18.0));
        }
        let primary_ip = peer
            .tailscale_ips
            .first()
            .map(String::as_str)
            .unwrap_or("--");
        let os_label = peer.os.as_deref().map(str::trim).filter(|o| !o.is_empty());
        let dot_color = if online { t.primary } else { t.text_faint };
        let stable_id = peer.stable_id.clone();

        let mut trailing = row().center_y().gap(6.0);
        if peer.exit_node {
            trailing = trailing.child(tiny_tag_pill(theme, s.ts_current_exit, Some(t.primary)));
        } else if peer.exit_node_option {
            trailing = trailing.child(tiny_tag_pill(theme, s.ts_optional_exit, None));
        }
        trailing = trailing.child(hac_icon(HacGlyph::ChevronRight, 14.0, t.text_faint, false));

        let mut meta_row = row().center_y().gap(8.0).child(
            text(primary_ip.to_owned())
                .font(theme.ty.mono_sm)
                .color(t.text_muted)
                .truncate(),
        );
        if let Some(os) = os_label {
            meta_row = meta_row.child(
                text(os.to_owned())
                    .font(theme.ty.caption)
                    .color(t.text_faint)
                    .single_line(),
            );
        }

        let peer_row = row()
            .key(format!("{key_prefix}-{idx}"))
            .role("button")
            .label(peer.host_name.clone())
            .focusable(true)
            .cursor(rune::Cursor::Pointer)
            .w_full()
            .px(16.0)
            .py(12.0)
            .gap(12.0)
            .center_y()
            .justify_between()
            .hover_fill(t.hover)
            .press_fill(t.pressed)
            .on_press(move |st: &mut HacAppState| {
                st.open_tailscale_peer_detail(stable_id.clone());
            })
            .child(
                row()
                    .grow(1.0)
                    .shrink()
                    .min_w(0.0)
                    .center_y()
                    .gap(12.0)
                    .child(status_dot(dot_color, 10.0))
                    .child(
                        col()
                            .grow(1.0)
                            .shrink()
                            .min_w(0.0)
                            .gap(2.0)
                            .child(
                                text(peer.host_name.clone())
                                    .font(theme.ty.row_title)
                                    .color(t.text)
                                    .truncate(),
                            )
                            .child(meta_row),
                    ),
            )
            .child(trailing);

        rows.push(peer_row);
    }
    prism_grouped_card(theme, false, rows)
}

pub fn view_tailscale(
    state: &HacAppState,
    theme: &HacTheme,
    s: &'static UiStrings,
    cx: &mut Cx<HacAppState>,
    layer: &mut Vec<El>,
) -> El {
    let stage_w = state.stage_width(cx.window_width());
    let show_embed_hdr = show_embedded_detail_header(state, stage_w);
    let t = &theme.tokens;
    let tab = state.tools.ts_tab.min(1);
    let phase = classify_tailscale_phase(state);
    let is_en = s.locale == ResolvedLocale::En;
    let is_tw = s.locale == ResolvedLocale::ZhTw;

    let tab_seg = prism_segmented_control(
        theme,
        "ts-tab-seg",
        &[
            SegmentOption::new(s.tailscale_tab_status),
            SegmentOption::new(s.tailscale_tab_settings),
        ],
        tab,
        false,
        |st: &mut HacAppState, idx| {
            st.tools.ts_tab = idx;
        },
    );

    let body = if tab == 0 {
        if phase != TailscalePhase::Connected {
            let (title, desc, primary_cta, secondary_cta) = match phase {
                TailscalePhase::Off => (
                    s.tailscale_title.to_string(),
                    if is_en {
                        "Connect your devices over an encrypted WireGuard mesh network."
                    } else if is_tw {
                        "透過加密的 WireGuard 網狀網路安全存取您的裝置與出口節點。"
                    } else {
                        "通过加密的 WireGuard 网状网络安全访问您的设备与出口节点。"
                    }
                    .to_string(),
                    Some(prism_pill_button(
                        theme,
                        "ts-hero-enable",
                        s.tailscale_enable_label,
                        Some(HacGlyph::Tailscale),
                        PrismButtonVariant::Primary,
                        PrismButtonSize::Md,
                        false,
                        |st: &mut HacAppState| {
                            let mut cfg = st.settings.tailscale.clone().unwrap_or_default();
                            cfg.enabled = true;
                            st.settings.tailscale = Some(cfg);
                            st.dispatch(AppCommand::SaveSettings {
                                settings: Box::new(st.settings.clone()),
                                fields: vec!["tailscale".into()],
                                reload_if_running: true,
                            });
                        },
                    )),
                    None,
                ),
                TailscalePhase::Idle => (
                    s.tailscale_idle.to_string(),
                    if is_en {
                        "Start HacBox core connection to join your Tailscale tailnet."
                    } else if is_tw {
                        "啟動 HacBox 核心連線後將自動加入 Tailscale 網路。"
                    } else {
                        "启动 HacBox 核心连接后将自动加入 Tailscale 网络。"
                    }
                    .to_string(),
                    Some(prism_pill_button(
                        theme,
                        "ts-hero-connect",
                        s.dashboard_action_connect,
                        Some(HacGlyph::Play),
                        PrismButtonVariant::Primary,
                        PrismButtonSize::Md,
                        false,
                        |st: &mut HacAppState| st.dispatch(AppCommand::ToggleConnect),
                    )),
                    None,
                ),
                TailscalePhase::Inactive => (
                    if is_en {
                        "Tailscale Not Loaded"
                    } else if is_tw {
                        "設定未載入"
                    } else {
                        "配置未加载"
                    }
                    .to_string(),
                    if is_en {
                        "Reload the core to apply your Tailscale configuration."
                    } else if is_tw {
                        "重新載入核心以套用 Tailscale 設定。"
                    } else {
                        "重载核心以应用 Tailscale 配置。"
                    }
                    .to_string(),
                    Some(prism_pill_button(
                        theme,
                        "ts-hero-reload",
                        s.refresh,
                        Some(HacGlyph::Sync),
                        PrismButtonVariant::Primary,
                        PrismButtonSize::Md,
                        false,
                        |st: &mut HacAppState| st.dispatch(AppCommand::ReloadCore),
                    )),
                    None,
                ),
                TailscalePhase::NeedsLogin => {
                    let auth_url = state.tailscale_status.auth_url.clone().unwrap_or_default();
                    let open_u = auth_url.clone();
                    let copy_u = auth_url.clone();
                    let has_key = state
                        .settings
                        .tailscale
                        .as_ref()
                        .and_then(|t| t.auth_key.as_deref())
                        .is_some_and(|k| !k.trim().is_empty());
                    let desc = if !auth_url.is_empty() {
                        if is_en {
                            "Complete authentication in your browser to authorize this device."
                        } else if is_tw {
                            "請在瀏覽器中完成登入授權以加入您的 Tailnet。"
                        } else {
                            "请在浏览器中完成登录授权以加入您的 Tailnet。"
                        }
                    } else if has_key {
                        if is_en {
                            "Auth key did not sign in. Check if it expired or switch to browser sign-in."
                        } else if is_tw {
                            "認證金鑰尚未生效，請檢查是否過期或改用瀏覽器登入。"
                        } else {
                            "认证密钥尚未生效，请检查是否过期或改用浏览器登录。"
                        }
                    } else if is_en {
                        "Requesting browser sign-in link from control server..."
                    } else if is_tw {
                        "正在向控制伺服器取得瀏覽器登入連結…"
                    } else {
                        "正在向控制服务器获取浏览器登录链接…"
                    };
                    let primary_btn = if !auth_url.is_empty() {
                        Some(prism_pill_button(
                            theme,
                            "ts-open-auth-url",
                            s.tailscale_open_browser_login,
                            Some(HacGlyph::Link),
                            PrismButtonVariant::Primary,
                            PrismButtonSize::Md,
                            false,
                            move |st: &mut HacAppState, tx: &mut Tx| {
                                st.open_url_via_tx(tx, open_u.clone());
                            },
                        ))
                    } else if has_key {
                        let label = if is_en {
                            "Switch to Browser Login"
                        } else if is_tw {
                            "改用瀏覽器登入"
                        } else {
                            "改用浏览器登录"
                        };
                        Some(prism_pill_button(
                            theme,
                            "ts-switch-browser-login",
                            label,
                            Some(HacGlyph::Link),
                            PrismButtonVariant::Primary,
                            PrismButtonSize::Md,
                            false,
                            |st: &mut HacAppState| {
                                st.settings
                                    .tailscale
                                    .get_or_insert_with(Default::default)
                                    .auth_key = None;
                                super::settings::save_single_field(st, "tailscale.authKey", true);
                            },
                        ))
                    } else {
                        let label = if is_en {
                            "Retry Login Link"
                        } else if is_tw {
                            "重新取得連結"
                        } else {
                            "重新获取链接"
                        };
                        Some(prism_pill_button(
                            theme,
                            "ts-retry-auth-url",
                            label,
                            Some(HacGlyph::Sync),
                            PrismButtonVariant::Primary,
                            PrismButtonSize::Md,
                            false,
                            |st: &mut HacAppState| st.dispatch(AppCommand::TailscaleLogout),
                        ))
                    };
                    let secondary_btn = (!auth_url.is_empty()).then(|| {
                        prism_pill_button(
                            theme,
                            "ts-copy-auth-url",
                            s.tailscale_copy_login_link,
                            Some(HacGlyph::Copy),
                            PrismButtonVariant::Ghost,
                            PrismButtonSize::Md,
                            false,
                            move |st: &mut HacAppState, tx: &mut Tx| {
                                st.copy_text_with_toast(tx, copy_u.clone());
                            },
                        )
                    });
                    (
                        s.tailscale_needs_login.to_string(),
                        desc.to_string(),
                        primary_btn,
                        secondary_btn,
                    )
                }
                TailscalePhase::NeedsApproval => (
                    s.tailscale_needs_approval.to_string(),
                    if is_en {
                        "Approve this device from your Tailscale Admin Console."
                    } else if is_tw {
                        "請在 Tailscale 管理主控台核准此裝置加入網路。"
                    } else {
                        "请在 Tailscale 管理控制台批准此设备加入网络。"
                    }
                    .to_string(),
                    None,
                    None,
                ),
                TailscalePhase::Failed => (
                    s.tailscale_failed.to_string(),
                    state
                        .tailscale_status
                        .error
                        .clone()
                        .unwrap_or_else(|| s.tailscale_failed.to_string()),
                    Some(prism_pill_button(
                        theme,
                        "ts-hero-go-settings",
                        s.tailscale_tab_settings,
                        Some(HacGlyph::Settings),
                        PrismButtonVariant::Secondary,
                        PrismButtonSize::Md,
                        false,
                        |st: &mut HacAppState| st.tools.ts_tab = 1,
                    )),
                    None,
                ),
                TailscalePhase::Connecting | TailscalePhase::Connected => (
                    s.tailscale_connecting.to_string(),
                    if is_en {
                        "Negotiating encrypted session with Tailscale control server..."
                    } else if is_tw {
                        "正在與控制伺服器建立加密連線..."
                    } else {
                        "正在与控制服务器建立加密连接..."
                    }
                    .to_string(),
                    None,
                    None,
                ),
            };

            let mut hero_items: Vec<El> = vec![
                el().size(56.0, 56.0)
                    .radius(18.0)
                    .continuous_corners()
                    .fill(if phase == TailscalePhase::Failed {
                        t.red_soft
                    } else {
                        t.primary_soft
                    })
                    .center()
                    .child(hac_icon(
                        HacGlyph::Tailscale,
                        26.0,
                        if phase == TailscalePhase::Failed {
                            t.red
                        } else {
                            t.primary
                        },
                        true,
                    )),
                text(title).font(theme.ty.section_title).color(t.text),
                text(desc).font(theme.ty.caption).color(t.text_muted).wrap(),
            ];

            let mut btn_row = row().center_y().gap(8.0);
            let mut has_btns = false;
            if let Some(p) = primary_cta {
                btn_row = btn_row.child(p);
                has_btns = true;
            }
            if let Some(sec) = secondary_cta {
                btn_row = btn_row.child(sec);
                has_btns = true;
            }
            if has_btns {
                hero_items.push(btn_row);
            }

            let mut stack = col().w_full().gap(14.0).child(prism_card(
                theme,
                vec![
                    col()
                        .w_full()
                        .py(14.0)
                        .items_center()
                        .gap(12.0)
                        .children(hero_items),
                ],
            ));

            if state
                .settings
                .tailscale
                .as_ref()
                .and_then(|c| c.exit_node.as_deref())
                .is_some_and(|e| !e.trim().is_empty())
            {
                stack = stack.child(prism_grouped_card(
                    theme,
                    false,
                    vec![prism_setting_row(
                        theme,
                        &PrismSettingRowSpec::new("ts-clear-exit-node", s.ts_clear_exit_node)
                            .glyph(HacGlyph::Route)
                            .show_chevron(false),
                        None,
                        |st: &mut HacAppState| {
                            if let Some(ref mut cfg) = st.settings.tailscale {
                                cfg.exit_node = None;
                            }
                            st.dispatch(AppCommand::TailscaleSetExitNode {
                                stable_id: String::new(),
                                exit_node: String::new(),
                            });
                        },
                    )],
                ));
            }
            stack
        } else {
            // Connected Phase
            let ts = &state.tailscale_status;
            let online_peers: Vec<&TailscalePeerStatus> =
                ts.peers.iter().filter(|p| p.online).collect();
            let offline_peers: Vec<&TailscalePeerStatus> =
                ts.peers.iter().filter(|p| !p.online).collect();
            let hero_status_label = if online_peers.is_empty() {
                s.tailscale_connected.to_string()
            } else {
                format!("{} {}", online_peers.len(), s.ts_status_online)
            };

            let net_title = ts
                .network_name
                .as_deref()
                .filter(|n| !n.trim().is_empty())
                .unwrap_or("Tailscale");
            let dns_suffix = ts.magic_dns_suffix.as_deref().unwrap_or("");

            let hero_card = prism_card(
                theme,
                vec![
                    row()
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
                                .gap(12.0)
                                .child(
                                    el().size(44.0, 44.0)
                                        .radius(14.0)
                                        .continuous_corners()
                                        .fill(t.primary_soft)
                                        .center()
                                        .child(hac_icon(
                                            HacGlyph::Tailscale,
                                            22.0,
                                            t.primary,
                                            true,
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
                                                .child(pulsing_status_dot(t.primary, true))
                                                .child(
                                                    text(net_title.to_owned())
                                                        .font(theme.ty.card_title)
                                                        .color(t.text)
                                                        .truncate(),
                                                ),
                                        )
                                        .child(
                                            text(dns_suffix.to_owned())
                                                .font(theme.ty.mono_sm)
                                                .color(t.text_muted)
                                                .truncate(),
                                        ),
                                ),
                        )
                        .child(
                            text(hero_status_label)
                                .font(theme.ty.caption_medium)
                                .color(t.primary)
                                .single_line(),
                        ),
                ],
            );

            // Exit Node PrismSelect card
            let mut exit_options = vec![PrismSelectOption::new("", s.tailscale_exit_node_none)];
            for p in ts
                .peers
                .iter()
                .filter(|p| p.exit_node_option || p.exit_node)
            {
                let ip = p.tailscale_ips.first().cloned().unwrap_or_default();
                let label = if ip.is_empty() {
                    p.host_name.clone()
                } else {
                    format!("{} ({ip})", p.host_name)
                };
                exit_options.push(PrismSelectOption::new(p.stable_id.clone(), label));
            }
            let cur_exit_id = ts
                .exit_node
                .as_ref()
                .map(|p| p.stable_id.clone())
                .or_else(|| {
                    ts.peers
                        .iter()
                        .find(|p| p.exit_node)
                        .map(|p| p.stable_id.clone())
                })
                .unwrap_or_default();

            let exit_select_key = "ts-exit-node-select";
            let exit_card = prism_grouped_card(
                theme,
                false,
                vec![prism_setting_row_static(
                    theme,
                    &PrismSettingRowSpec::new("ts-exit-node-row", s.tailscale_exit_node_label)
                        .glyph(HacGlyph::Route)
                        .show_chevron(false),
                    Some(prism_select(
                        theme,
                        exit_select_key,
                        s.tailscale_exit_node_label,
                        &exit_options,
                        &cur_exit_id,
                        state.is_popover_open(exit_select_key),
                        false,
                        Placement::BottomEnd,
                        move |st: &mut HacAppState| st.toggle_popover(exit_select_key),
                        |st: &mut HacAppState, stable_id: &str| {
                            let exit_ip = st
                                .tailscale_status
                                .peers
                                .iter()
                                .find(|p| p.stable_id == stable_id)
                                .and_then(|p| p.tailscale_ips.first().cloned())
                                .unwrap_or_default();
                            st.dispatch(AppCommand::TailscaleSetExitNode {
                                stable_id: stable_id.to_string(),
                                exit_node: exit_ip,
                            });
                        },
                        |st: &mut HacAppState| st.close_popover(),
                        layer,
                    )),
                )],
            );

            let mut stack = col().w_full().gap(16.0).child(hero_card).child(exit_card);

            // This Device copyable card
            if let Some(self_peer) = &ts.self_peer {
                let mut self_rows: Vec<El> = Vec::new();
                let self_name = self_peer.host_name.clone();
                let self_name_copy = self_name.clone();
                self_rows.push(prism_setting_row(
                    theme,
                    &PrismSettingRowSpec::new("ts-self-name", s.tailscale_hostname_label)
                        .show_chevron(false),
                    Some(
                        row()
                            .center_y()
                            .gap(8.0)
                            .child(
                                text(self_name)
                                    .font(theme.ty.mono_sm)
                                    .color(t.text_muted)
                                    .single_line(),
                            )
                            .child(hac_icon(HacGlyph::Copy, 14.0, t.text_faint, false)),
                    ),
                    move |st: &mut HacAppState, tx: &mut Tx| {
                        st.copy_text_with_toast(tx, self_name_copy.clone());
                    },
                ));
                for (i, ip) in self_peer.tailscale_ips.iter().enumerate() {
                    self_rows.push(hairline_divider_inset(theme, 18.0, 18.0));
                    let ip_copy = ip.clone();
                    let label = if ip.contains(':') { "IPv6" } else { "IPv4" };
                    self_rows.push(prism_setting_row(
                        theme,
                        &PrismSettingRowSpec::new(&format!("ts-self-ip-{i}"), label)
                            .show_chevron(false),
                        Some(
                            row()
                                .center_y()
                                .gap(8.0)
                                .child(
                                    text(ip.clone())
                                        .font(theme.ty.mono_sm)
                                        .color(t.text_muted)
                                        .single_line(),
                                )
                                .child(hac_icon(HacGlyph::Copy, 14.0, t.text_faint, false)),
                        ),
                        move |st: &mut HacAppState, tx: &mut Tx| {
                            st.copy_text_with_toast(tx, ip_copy.clone());
                        },
                    ));
                }
                stack = stack.child(
                    col()
                        .w_full()
                        .child(prism_group_label(theme, s.ts_this_device))
                        .child(prism_grouped_card(theme, false, self_rows)),
                );
            }

            if !online_peers.is_empty() {
                let lbl = format!("{} ({})", s.ts_online_devices, online_peers.len());
                stack = stack.child(col().w_full().child(prism_group_label(theme, &lbl)).child(
                    build_peer_group_card(&online_peers, theme, s, true, "ts-peer-online"),
                ));
            }
            if !offline_peers.is_empty() {
                let lbl = format!("{} ({})", s.ts_offline_devices, offline_peers.len());
                stack = stack.child(col().w_full().child(prism_group_label(theme, &lbl)).child(
                    build_peer_group_card(&offline_peers, theme, s, false, "ts-peer-offline"),
                ));
            }

            stack
        }
    } else {
        // Settings Tab (Android-aligned calm grouped rows + modal field editors + instant switches)
        let ts_cfg = state.settings.tailscale.clone().unwrap_or_default();
        let is_proxy_detour = ts_cfg
            .detour_mode
            .as_deref()
            .is_some_and(|m| m.eq_ignore_ascii_case("PROXY"));
        let ephemeral = ts_cfg.ephemeral.unwrap_or(false);
        let accept_routes = ts_cfg.accept_routes.unwrap_or(false);
        let exit_lan = ts_cfg.exit_node_allow_lan_access.unwrap_or(false);
        let machine_host = default_machine_hostname(state);
        let host_display = ts_cfg
            .hostname
            .as_deref()
            .map(str::trim)
            .filter(|h| !h.is_empty())
            .map(ToOwned::to_owned)
            .unwrap_or_else(|| machine_host.clone());
        let host_edit_val = ts_cfg.hostname.clone().unwrap_or_default();
        let host_placeholder = machine_host.clone();
        let ctrl_display =
            compact_control_url_label(ts_cfg.control_url.as_deref(), s.tailscale_official_server);
        let ctrl_edit_val = ts_cfg.control_url.clone().unwrap_or_default();
        let key_set = ts_cfg
            .auth_key
            .as_deref()
            .is_some_and(|k| !k.trim().is_empty());
        let key_display = if key_set {
            "••••••••"
        } else {
            s.tailscale_not_set
        };
        let key_edit_val = ts_cfg.auth_key.clone().unwrap_or_default();

        // Group 1: Enable Tailscale + Control-plane Detour Mode
        let core_card = prism_grouped_card(
            theme,
            false,
            vec![
                prism_switch_row(
                    theme,
                    "ts-enable-toggle",
                    Some(HacGlyph::Tailscale),
                    s.tailscale_enable_label,
                    None,
                    ts_cfg.enabled,
                    false,
                    |st: &mut HacAppState| {
                        let mut cfg = st.settings.tailscale.clone().unwrap_or_default();
                        cfg.enabled = !cfg.enabled;
                        st.settings.tailscale = Some(cfg);
                        st.dispatch(AppCommand::SaveSettings {
                            settings: Box::new(st.settings.clone()),
                            fields: vec!["tailscale".into()],
                            reload_if_running: true,
                        });
                    },
                ),
                hairline_divider_inset(theme, 52.0, 18.0),
                prism_setting_row_static(
                    theme,
                    &PrismSettingRowSpec::new("ts-detour-row", s.tailscale_detour_label)
                        .glyph(HacGlyph::Route)
                        .show_chevron(false),
                    Some(prism_segmented_control(
                        theme,
                        "ts-detour-seg",
                        &[
                            SegmentOption::new(s.tailscale_detour_direct),
                            SegmentOption::new(s.tailscale_detour_proxy),
                        ],
                        usize::from(is_proxy_detour),
                        false,
                        |st: &mut HacAppState, idx| {
                            save_tailscale_patch(st, |cfg| {
                                cfg.detour_mode = Some(if idx == 1 {
                                    "PROXY".to_string()
                                } else {
                                    "DIRECT".to_string()
                                });
                            });
                        },
                    )),
                ),
            ],
        );

        let mut core_section = col().w_full().gap(6.0).child(core_card);
        if ts_cfg.enabled && !state.settings.tun_enabled {
            let tun_note = if is_en {
                "Enable TUN mode for full MagicDNS and subnet routing support."
            } else if is_tw {
                "建議開啟 TUN 模式以完整支援 MagicDNS 與子網路路由。"
            } else {
                "建议开启 TUN 模式以完整支持 MagicDNS 与子网路由。"
            };
            core_section = core_section.child(
                text(tun_note)
                    .font(theme.ty.caption)
                    .color(t.text_muted)
                    .px(14.0)
                    .wrap(),
            );
        }

        // Group 2: This Device (Device Name modal row + Ephemeral switch)
        let device_section = col()
            .w_full()
            .child(prism_group_label(theme, s.ts_this_device))
            .child(prism_grouped_card(
                theme,
                false,
                vec![
                    prism_setting_row(
                        theme,
                        &PrismSettingRowSpec::new("ts-hostname-row", s.tailscale_hostname_label)
                            .value_text(&host_display)
                            .show_chevron(false),
                        None,
                        move |st: &mut HacAppState| {
                            st.open_settings_text_editor(SettingsTextEditorDraft {
                                target: SettingsTextTarget::TailscaleHostname,
                                title: s.tailscale_hostname_label.to_string(),
                                value: host_edit_val.clone(),
                                placeholder: host_placeholder.clone(),
                                mono: true,
                                error: None,
                            });
                        },
                    ),
                    hairline_divider_inset(theme, 18.0, 18.0),
                    prism_switch_row(
                        theme,
                        "ts-ephemeral-toggle",
                        None,
                        s.tailscale_ephemeral_label,
                        None,
                        ephemeral,
                        false,
                        |st: &mut HacAppState| {
                            save_tailscale_patch(st, |cfg| {
                                cfg.ephemeral = Some(!cfg.ephemeral.unwrap_or(false));
                            });
                        },
                    ),
                ],
            ));

        // Group 3: Routing (Accept Subnet Routes + Allow LAN with Exit Node)
        let route_section = col()
            .w_full()
            .child(prism_group_label(theme, s.tailscale_route_section))
            .child(prism_grouped_card(
                theme,
                false,
                vec![
                    prism_switch_row(
                        theme,
                        "ts-accept-routes",
                        None,
                        s.tailscale_accept_routes_label,
                        None,
                        accept_routes,
                        false,
                        |st: &mut HacAppState| {
                            save_tailscale_patch(st, |cfg| {
                                cfg.accept_routes = Some(!cfg.accept_routes.unwrap_or(false));
                            });
                        },
                    ),
                    hairline_divider_inset(theme, 18.0, 18.0),
                    prism_switch_row(
                        theme,
                        "ts-exit-lan",
                        None,
                        s.tailscale_exit_lan_label,
                        None,
                        exit_lan,
                        false,
                        |st: &mut HacAppState| {
                            save_tailscale_patch(st, |cfg| {
                                cfg.exit_node_allow_lan_access =
                                    Some(!cfg.exit_node_allow_lan_access.unwrap_or(false));
                            });
                        },
                    ),
                ],
            ));

        // Group 4: Sign-in (Control Server modal row + Auth Key modal row)
        let login_section = col()
            .w_full()
            .child(prism_group_label(theme, s.tailscale_login_section))
            .child(prism_grouped_card(
                theme,
                false,
                vec![
                    prism_setting_row(
                        theme,
                        &PrismSettingRowSpec::new(
                            "ts-control-url-row",
                            s.tailscale_control_url_label,
                        )
                        .value_text(&ctrl_display)
                        .show_chevron(false),
                        None,
                        move |st: &mut HacAppState| {
                            st.open_settings_text_editor(SettingsTextEditorDraft {
                                target: SettingsTextTarget::TailscaleControlUrl,
                                title: s.tailscale_control_url_label.to_string(),
                                value: ctrl_edit_val.clone(),
                                placeholder: "https://controlplane.tailscale.com".to_string(),
                                mono: true,
                                error: None,
                            });
                        },
                    ),
                    hairline_divider_inset(theme, 18.0, 18.0),
                    prism_setting_row(
                        theme,
                        &PrismSettingRowSpec::new("ts-auth-key-row", s.tailscale_auth_key_label)
                            .value_text(key_display)
                            .show_chevron(false),
                        None,
                        move |st: &mut HacAppState| {
                            st.tools.ts_auth_key_revealed = false;
                            st.open_settings_text_editor(SettingsTextEditorDraft {
                                target: SettingsTextTarget::TailscaleAuthKey,
                                title: s.tailscale_auth_key_label.to_string(),
                                value: key_edit_val.clone(),
                                placeholder: "tskey-auth-...".to_string(),
                                mono: true,
                                error: None,
                            });
                        },
                    ),
                ],
            ));

        let mut settings_stack = col()
            .w_full()
            .gap(16.0)
            .child(core_section)
            .child(device_section)
            .child(route_section)
            .child(login_section);

        if phase == TailscalePhase::Connected {
            settings_stack = settings_stack.child(prism_grouped_card(
                theme,
                false,
                vec![prism_setting_row(
                    theme,
                    &PrismSettingRowSpec::new("ts-logout-btn", s.tailscale_sign_out_btn)
                        .glyph(HacGlyph::Logout)
                        .destructive(true)
                        .show_chevron(false),
                    None,
                    move |st: &mut HacAppState| {
                        st.open_confirm(ConfirmDialogState {
                            title: s.tailscale_sign_out_btn.to_string(),
                            description: s.tailscale_title.to_string(),
                            confirm_label: s.confirm.to_string(),
                            destructive: true,
                            on_confirm: AppCommand::TailscaleLogout,
                        });
                    },
                )],
            ));
        }

        settings_stack
    };

    let hdr = row()
        .w_full()
        .justify_center()
        .child(el().w_full().max_w(640.0).child(if show_embed_hdr {
            prism_embedded_header(theme, s.tailscale_title, None, vec![tab_seg])
        } else {
            row().w_full().justify_end().child(tab_seg)
        }));
    let centered_body = row().w_full().justify_center().child(body.max_w(640.0));
    col()
        .key("page-tailscale")
        .w_full()
        .h_full()
        .min_h(0.0)
        .child(prism_sticky_page_for(
            Some(hdr),
            None,
            "tailscale-scroll",
            centered_body,
            cx.renderer_kind().is_gpu(),
        ))
}

pub(crate) fn sync_module_meta(
    id: &str,
    s: &'static UiStrings,
) -> (HacGlyph, &'static str, &'static str) {
    match id {
        "subscriptions" => (
            HacGlyph::Proxies,
            s.sync_mod_subscriptions,
            s.sync_mod_subscriptions_desc,
        ),
        "policy_groups" => (
            HacGlyph::Grid,
            s.sync_mod_policy_groups,
            s.sync_mod_policy_groups_desc,
        ),
        "routing" => (HacGlyph::Route, s.sync_mod_routing, s.sync_mod_routing_desc),
        "custom_rulesets" => (
            HacGlyph::RuleSets,
            s.sync_mod_custom_rulesets,
            s.sync_mod_custom_rulesets_desc,
        ),
        "proxy_network" => (
            HacGlyph::Tune,
            s.sync_mod_proxy_network,
            s.sync_mod_proxy_network_desc,
        ),
        "per_app" => (HacGlyph::Apps, s.sync_mod_per_app, s.sync_mod_per_app_desc),
        "appearance" => (
            HacGlyph::Layout,
            s.sync_mod_appearance,
            s.sync_mod_appearance_desc,
        ),
        _ => (HacGlyph::Cloud, s.cloud_sync_title, ""),
    }
}

pub(crate) fn sync_platform_label(platform: PlatformKind) -> &'static str {
    match platform {
        PlatformKind::Windows => "Windows",
        PlatformKind::Linux => "Linux",
        PlatformKind::MacOS => "macOS",
    }
}

pub(crate) fn build_sync_module_status_pill(
    theme: &HacTheme,
    s: &'static UiStrings,
    info: Option<&RemoteModuleInfo>,
) -> Option<El> {
    let info = info?;
    let t = &theme.tokens;
    if !info.present {
        return Some(tiny_tag_pill(theme, s.sync_badge_absent, None));
    }
    if !info.compatible {
        return Some(tiny_tag_pill(theme, s.sync_badge_incompatible, None));
    }
    if info.changed {
        let label = if info.item_count > 0 || info.local_count > 0 {
            format!(
                "{} {}/{}",
                s.sync_badge_changed, info.local_count, info.item_count
            )
        } else {
            s.sync_badge_changed.to_string()
        };
        return Some(tiny_tag_pill(theme, label, Some(t.primary)));
    }
    let label = if info.item_count > 0 {
        format!("{} {}", s.sync_badge_synced, info.item_count)
    } else {
        s.sync_badge_synced.to_string()
    };
    Some(tiny_tag_pill(theme, label, None))
}

pub fn view_cloud_sync(
    state: &HacAppState,
    theme: &HacTheme,
    s: &'static UiStrings,
    cx: &mut Cx<HacAppState>,
    _layer: &mut Vec<El>,
) -> El {
    let stage_w = state.stage_width(cx.window_width());
    let show_embed_hdr = show_embedded_detail_header(state, stage_w);
    let t = &theme.tokens;
    let busy = state.cloud_sync_busy;
    let webdav_url = state.settings.webdav_url.trim();
    let webdav_ready = !webdav_url.is_empty();
    let user_title = if state.settings.webdav_username.trim().is_empty() {
        "WebDAV"
    } else {
        state.settings.webdav_username.trim()
    };
    let url_subtitle = if webdav_ready {
        webdav_url
    } else {
        s.cloud_sync_unconfigured
    };

    let refresh_btn = prism_top_icon_button(
        theme,
        "sync-refresh-btn",
        HacGlyph::Sync,
        s.refresh,
        false,
        !webdav_ready || busy,
        |st: &mut HacAppState| {
            st.tools.sync_pending_restore_prompt = false;
            st.dispatch(AppCommand::CloudSyncInspect);
        },
    );

    // Card 1: Server Summary + Configure pill + 2-col Upload / Restore CTA
    let server_row = row()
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
                .gap(12.0)
                .child(
                    el().size(40.0, 40.0)
                        .radius(13.0)
                        .continuous_corners()
                        .fill(t.primary_soft)
                        .center()
                        .child(hac_icon(HacGlyph::Cloud, 20.0, t.primary, true)),
                )
                .child(
                    col()
                        .grow(1.0)
                        .shrink()
                        .min_w(0.0)
                        .gap(2.0)
                        .child(
                            text(user_title.to_owned())
                                .font(theme.ty.card_title)
                                .color(t.text)
                                .truncate(),
                        )
                        .child(
                            text(url_subtitle.to_owned())
                                .font(theme.ty.mono_sm)
                                .color(t.text_muted)
                                .truncate(),
                        ),
                ),
        )
        .child(prism_pill_button(
            theme,
            "sync-configure-btn",
            s.cloud_sync_configure_btn,
            None,
            PrismButtonVariant::Secondary,
            PrismButtonSize::Sm,
            false,
            |st: &mut HacAppState| st.open_cloud_sync_editor(CloudSyncEditorKind::WebDav),
        ));

    let action_row = row()
        .w_full()
        .gap(10.0)
        .child(
            prism_pill_button(
                theme,
                "sync-upload",
                s.cloud_sync_upload,
                Some(HacGlyph::ArrowUp),
                PrismButtonVariant::Primary,
                PrismButtonSize::Md,
                !webdav_ready || busy,
                |st: &mut HacAppState| {
                    let modules = st.effective_sync_modules();
                    st.dispatch(AppCommand::CloudSyncUpload { modules });
                },
            )
            .grow(1.0)
            .shrink(),
        )
        .child(
            prism_pill_button(
                theme,
                "sync-download",
                s.cloud_sync_download,
                Some(HacGlyph::Download),
                PrismButtonVariant::Secondary,
                PrismButtonSize::Md,
                !webdav_ready || busy,
                |st: &mut HacAppState| {
                    if st.cloud_remote_meta.is_some() {
                        st.open_cloud_sync_editor(CloudSyncEditorKind::RestoreConfirm);
                    } else {
                        st.tools.sync_pending_restore_prompt = true;
                        st.dispatch(AppCommand::CloudSyncInspect);
                    }
                },
            )
            .grow(1.0)
            .shrink(),
        );

    let card1 = prism_card(theme, vec![server_row, action_row]);

    // Card 2: Modular Sync Selector (7 decoupled domains with per-module diff & platform isolation)
    let active_mods = state.effective_sync_modules();
    let remote_modules: &[RemoteModuleInfo] = state
        .cloud_remote_meta
        .as_ref()
        .filter(|m| m.exists)
        .map(|m| m.modules.as_slice())
        .unwrap_or(&[]);
    let mut mod_rows: Vec<El> = Vec::new();
    let plat_label = sync_platform_label(state.platform);
    for (idx, mod_id) in ALL_SYNC_MODULES.iter().enumerate() {
        if idx > 0 {
            mod_rows.push(hairline_divider_inset(theme, 52.0, 18.0));
        }
        let (glyph, title, _desc) = sync_module_meta(mod_id, s);
        let checked = state.is_sync_module_selected(mod_id);
        let disable_uncheck = checked && active_mods.len() <= 1;
        let info = remote_modules
            .iter()
            .find(|m| m.id.eq_ignore_ascii_case(mod_id));
        let id_owned = (*mod_id).to_string();
        let id_toggle = id_owned.clone();

        let mut trailing = row().center_y().gap(8.0);
        if *mod_id == "per_app" {
            trailing = trailing.child(tiny_tag_pill(theme, plat_label, None));
        }
        if let Some(pill) = build_sync_module_status_pill(theme, s, info) {
            trailing = trailing.child(pill);
        }
        trailing = trailing.child(prism_switch(
            theme,
            format!("sync-mod-{mod_id}"),
            title,
            checked,
            busy || disable_uncheck,
            move |st: &mut HacAppState| st.toggle_sync_module(&id_toggle),
        ));

        let row_key = format!("sync-mod-row-{mod_id}");
        mod_rows.push(prism_setting_row(
            theme,
            &PrismSettingRowSpec::new(&row_key, title)
                .glyph(glyph)
                .show_chevron(false),
            Some(trailing),
            move |st: &mut HacAppState| {
                if !st.cloud_sync_busy {
                    st.toggle_sync_module(&id_owned);
                }
            },
        ));
    }

    let modules_section = col()
        .w_full()
        .child(prism_group_label(theme, s.sync_modules_title))
        .child(prism_grouped_card(theme, false, mod_rows));

    // Card 3: Calm PrismGroupedCard (Last Sync, Conditional Snapshot, Encryption, Filename)
    let last_sync_val = if state.settings.sync_last_at_ms > 0 {
        let ts_str = format_timestamp_datetime(state.settings.sync_last_at_ms);
        if state.settings.sync_last_device.trim().is_empty() {
            ts_str
        } else {
            format!("{ts_str} ({})", state.settings.sync_last_device.trim())
        }
    } else {
        s.cloud_sync_never.to_string()
    };

    let enc_val = if state.settings.sync_encryption_password.trim().is_empty() {
        s.cloud_sync_plain_tag
    } else {
        s.cloud_sync_encrypted_tag
    };
    let file_val = if state.settings.sync_file_name.trim().is_empty() {
        "hacbox-sync-v1.json"
    } else {
        state.settings.sync_file_name.as_str()
    };

    let mut card2_rows: Vec<El> = vec![prism_setting_row_static(
        theme,
        &PrismSettingRowSpec::new("sync-last-row", s.cloud_sync_last_sync)
            .glyph(HacGlyph::Sync)
            .value_text(&last_sync_val)
            .show_chevron(false),
        None,
    )];

    if let Some(meta) = &state.cloud_remote_meta {
        let snap_val = if meta.exists {
            let enc_suffix = if meta.encrypted {
                format!(" ({})", s.cloud_sync_encrypted_tag)
            } else {
                String::new()
            };
            match s.locale {
                ResolvedLocale::En => format!(
                    "{} groups, {} nodes{enc_suffix}",
                    meta.group_count, meta.profile_count
                ),
                ResolvedLocale::ZhTw => format!(
                    "{} 分組，{} 節點{enc_suffix}",
                    meta.group_count, meta.profile_count
                ),
                ResolvedLocale::ZhCn => format!(
                    "{} 分组，{} 节点{enc_suffix}",
                    meta.group_count, meta.profile_count
                ),
            }
        } else {
            s.cloud_sync_no_backup.to_string()
        };
        let engine_tag = if meta.exists {
            Some(tiny_tag_pill(
                theme,
                if meta.engine_version >= 2 {
                    s.sync_engine_v2_tag
                } else {
                    s.sync_engine_v1_tag
                },
                if meta.engine_version >= 2 {
                    Some(t.primary)
                } else {
                    None
                },
            ))
        } else {
            None
        };
        card2_rows.push(hairline_divider_inset(theme, 52.0, 18.0));
        card2_rows.push(prism_setting_row_static(
            theme,
            &PrismSettingRowSpec::new("sync-remote-meta-row", s.cloud_remote_snapshot)
                .glyph(HacGlyph::Cloud)
                .value_text(&snap_val)
                .show_chevron(false),
            engine_tag,
        ));
    }

    card2_rows.push(hairline_divider_inset(theme, 52.0, 18.0));
    card2_rows.push(prism_setting_row(
        theme,
        &PrismSettingRowSpec::new("sync-enc-row", s.cloud_sync_encryption_label)
            .glyph(HacGlyph::Key)
            .value_text(enc_val)
            .show_chevron(true),
        None,
        |st: &mut HacAppState| st.open_cloud_sync_editor(CloudSyncEditorKind::Passphrase),
    ));

    card2_rows.push(hairline_divider_inset(theme, 52.0, 18.0));
    card2_rows.push(prism_setting_row(
        theme,
        &PrismSettingRowSpec::new("sync-filename-row", s.cloud_backup_filename)
            .glyph(HacGlyph::Folder)
            .value_text(file_val)
            .show_chevron(true),
        None,
        |st: &mut HacAppState| st.open_cloud_sync_editor(CloudSyncEditorKind::FileName),
    ));

    let card2 = prism_grouped_card(theme, false, card2_rows);

    let hdr = if show_embed_hdr {
        prism_embedded_header(theme, s.cloud_sync_title, None, vec![refresh_btn])
    } else {
        row().w_full().justify_end().child(refresh_btn)
    };
    let sync_body = row().w_full().justify_center().child(
        col()
            .w_full()
            .max_w(640.0)
            .gap(16.0)
            .child(card1)
            .child(modules_section)
            .child(card2),
    );
    col()
        .key("page-cloud-sync")
        .w_full()
        .h_full()
        .min_h(0.0)
        .child(prism_sticky_page_for(
            Some(hdr),
            None,
            "cloud-sync-scroll",
            sync_body,
            cx.renderer_kind().is_gpu(),
        ))
}
