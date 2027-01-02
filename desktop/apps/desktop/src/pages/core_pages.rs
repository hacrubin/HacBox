//! Core proxy screens (Wave 3B exclusive slice A):
//! Dashboard, Proxies, Policy Groups, Profiles/Subscriptions, Routing, and App Proxy / WinBridge.
//!
//! All 6 public `view_*` signatures are stable contracts wired into `pages::view_active_page`.

#[path = "core/app_proxy.rs"]
mod app_proxy;
#[path = "core/dashboard.rs"]
mod dashboard;
#[path = "core/policy_groups.rs"]
mod policy_groups;
#[path = "core/profiles.rs"]
mod profiles;
#[path = "core/proxies.rs"]
mod proxies;
#[path = "core/routing.rs"]
mod routing;

pub use app_proxy::view_app_proxy;
pub(crate) use dashboard::intake_summary_label;
pub use dashboard::view_dashboard;
pub use policy_groups::view_policy_groups;
pub(crate) use policy_groups::{
    PolicyProjectionCache, RuntimeGroups, primary_test_group, request_group_test,
};
pub use profiles::view_profiles;
pub(crate) use proxies::locate_current_node;
pub use proxies::view_proxies;
pub use routing::view_routing;

use hacbox_ui::{HacGlyph, HacTheme, hac_icon, prism_embedded_header};
use rune::{Color, Cursor, El, IntoPressHandler, el};

/// Compact circular SVG icon button (`28 × 28pt`) with floating Prism hover tooltip
/// for inline card/row actions (zero Unicode/ASCII fake glyphs, `CpuFirst::Only` safe).
pub(super) fn micro_icon_button<M>(
    theme: &HacTheme,
    key: impl Into<String>,
    glyph: HacGlyph,
    label: impl Into<String>,
    danger: bool,
    disabled: bool,
    on_press: impl IntoPressHandler<M>,
) -> El {
    let t = &theme.tokens;
    let label_str = label.into();
    let fg = if danger { t.red } else { t.text_muted };
    let hover = if danger { t.red_soft } else { t.hover };

    let mut btn = el()
        .key(key.into())
        .role("button")
        .label(label_str.clone())
        .help(label_str)
        .size(28.0, 28.0)
        .radius(14.0)
        .fill(Color::TRANSPARENT)
        .center()
        .child(hac_icon(glyph, 15.5, fg, false));

    if disabled {
        btn = btn.disabled(true).opacity(0.35);
    } else {
        btn = btn
            .focusable(true)
            .cursor(Cursor::Pointer)
            .hover_fill(hover)
            .press_fill(t.pressed)
            .on_press(on_press);
    }
    btn
}

/// Sleek pure-typography embedded page subheader (`17pt` Bold title + optional subtitle +
/// trailing controls; zero tinted icon square) matching Electron `PrismLayout.tsx:222-242`.
pub(super) fn embedded_subheader(
    theme: &HacTheme,
    title: impl Into<String>,
    subtitle: Option<&str>,
    actions: Vec<El>,
) -> El {
    prism_embedded_header(theme, title, subtitle, actions)
}

#[cfg(test)]
mod tests {
    use std::collections::BTreeMap;
    use std::sync::mpsc;

    use hacbox_core_client::{
        AppBundleInfo, CoreState, CoreStatus, EgressIpInfo, InstalledAppInfo,
        OutboundGroupSnapshot, PerAppEntry, PolicyGroup, ProxyConfig, ProxyGroup, ProxyProfile,
        RoutingProfile, RoutingRule, RunningProcessInfo, SystemProxyCheck, WinBridgeState,
    };
    use hacbox_platform::PlatformKind;
    use hacbox_updater::{DesktopReleaseInfo, DesktopUpdatePhase};
    use rune::{Env, Runtime};

    use crate::app_state::{
        ActiveModal, DashboardStyle, HacAppState, LaunchOptions, NavPage, TrafficTick,
    };
    use crate::commands::{AppCommand, CommandBus, ProxyMode};
    use crate::view_shell;

    fn make_state_with_bus() -> (HacAppState, mpsc::Receiver<AppCommand>) {
        let (tx, rx) = mpsc::channel();
        let st = HacAppState::new(
            CommandBus::new(tx),
            LaunchOptions::default(),
            "0.3.0".to_string(),
            "C:/Temp/hacbox".to_string(),
        );
        (st, rx)
    }

    fn seed_rich_state(st: &mut HacAppState) {
        st.core_connected = true;
        st.status = CoreStatus {
            state: CoreState::Running,
            active_profile_id: 1,
            active_profile_name: "🇯🇵 Tokyo-01".to_string(),
            connected_since_ms: 1_700_000_000_000,
            system_proxy_active: true,
            mixed_port: 7890,
            active_native_port: Some(9090),
            native_dashboard_ready: Some(true),
            win_bridge_active: true,
            win_bridge_state: Some(WinBridgeState::Active),
            ..Default::default()
        };
        st.settings.selected_group_id = 10;
        st.settings.selected_profile_id = 1;
        st.settings.system_proxy_enabled = true;
        st.settings.win_bridge_enabled = true;
        st.sys_proxy_status = SystemProxyCheck::External;
        st.egress_ip = Some(EgressIpInfo {
            ip: "203.0.113.42".to_string(),
            country_code: "JP".to_string(),
            country: "Japan".to_string(),
            city: "Tokyo".to_string(),
            org: "Example ISP".to_string(),
            ..Default::default()
        });
        st.update_state.has_update = true;
        st.update_state.phase = DesktopUpdatePhase::Idle;
        st.update_state.release = Some(DesktopReleaseInfo {
            latest_version: "0.4.0".to_string(),
            ..Default::default()
        });
        for i in 0..10 {
            st.traffic_history.push(TrafficTick {
                up_bytes_per_sec: (i as f64) * 512.0,
                down_bytes_per_sec: (i as f64) * 4096.0,
                proxy_up_rate: 0.0,
                proxy_down_rate: 0.0,
            });
        }
        st.groups = vec![
            ProxyGroup {
                id: 10,
                name: "Main Sub".to_string(),
                group_type: "SUBSCRIPTION".to_string(),
                subscription_url: Some("https://sub.example.com/clash".to_string()),
                auto_update: true,
                auto_update_interval_hr: 24,
                upload_bytes: 512 * 1024 * 1024,
                download_bytes: 2 * 1024 * 1024 * 1024,
                total_bytes: 10 * 1024 * 1024 * 1024,
                expire_ms: 1_800_000_000_000,
                ..Default::default()
            },
            ProxyGroup {
                id: 20,
                name: "Local Nodes".to_string(),
                group_type: "LOCAL".to_string(),
                ..Default::default()
            },
        ];
        st.profiles = vec![
            ProxyProfile {
                id: 1,
                group_id: 10,
                name: "🇯🇵 Tokyo-01".to_string(),
                protocol: "VLESS".to_string(),
                config: ProxyConfig {
                    server: "jp1.example.com".to_string(),
                    server_port: 443,
                    ..Default::default()
                },
                latency_ms: 48,
                ..Default::default()
            },
            ProxyProfile {
                id: 2,
                group_id: 10,
                name: "🇺🇸 US-West".to_string(),
                protocol: "HYSTERIA2".to_string(),
                config: ProxyConfig {
                    server: "us1.example.com".to_string(),
                    server_port: 8443,
                    ..Default::default()
                },
                latency_ms: 145,
                ..Default::default()
            },
        ];
        let mut delays = BTreeMap::new();
        delays.insert("🇯🇵 Tokyo-01".to_string(), 48);
        delays.insert("🇺🇸 US-West".to_string(), 145);
        st.policy_groups = vec![PolicyGroup {
            id: 1,
            tag: "Proxy".to_string(),
            group_type: "selector".to_string(),
            selected: "🇯🇵 Tokyo-01".to_string(),
            member_refs: vec!["🇯🇵 Tokyo-01".to_string(), "🇺🇸 US-West".to_string()],
            ..Default::default()
        }];
        st.set_runtime_groups(vec![OutboundGroupSnapshot {
            tag: "Proxy".to_string(),
            group_type: "selector".to_string(),
            selected: "🇯🇵 Tokyo-01".to_string(),
            resolved: "🇯🇵 Tokyo-01".to_string(),
            delay_ms: 48,
            selectable: true,
            all: vec!["🇯🇵 Tokyo-01".to_string(), "🇺🇸 US-West".to_string()],
            delays: Some(delays),
            ..Default::default()
        }]);
        st.routing_profiles = vec![RoutingProfile {
            id: "default".to_string(),
            name: "Default".to_string(),
            default_outbound: "PROXY".to_string(),
            ..Default::default()
        }];
        st.rules = vec![
            RoutingRule {
                id: 1,
                name: "Private & LAN Direct".to_string(),
                enabled: true,
                order_index: 0,
                ip_cidrs: "10.0.0.0/8, 192.168.0.0/16".to_string(),
                outbound: "DIRECT".to_string(),
                ..Default::default()
            },
            RoutingRule {
                id: 2,
                name: "Block Ads & Trackers".to_string(),
                enabled: true,
                order_index: 1,
                rule_sets: "geosite-category-ads-all".to_string(),
                outbound: "BLOCK".to_string(),
                ..Default::default()
            },
        ];
        st.app_bundles = vec![AppBundleInfo {
            id: "git".to_string(),
            name: "Git CLI".to_string(),
            category: "Developer".to_string(),
            installed: true,
            enabled: false,
            process_hints: vec!["git.exe".to_string()],
            supports_sync: true,
            sync_active: true,
            sync_target: Some("~/.gitconfig".to_string()),
            ..Default::default()
        }];
        st.installed_apps = vec![InstalledAppInfo {
            id: "firefox".to_string(),
            name: "Firefox".to_string(),
            exec_path: "/usr/bin/firefox".to_string(),
            platform: "linux".to_string(),
            ..Default::default()
        }];
        st.running_processes = vec![RunningProcessInfo {
            pid: 4242,
            name: "curl".to_string(),
            exec_path: "/usr/bin/curl".to_string(),
            ..Default::default()
        }];
        st.settings.per_app_entries = vec![PerAppEntry {
            id: "firefox".to_string(),
            name: "Firefox".to_string(),
            exec_path: "/usr/bin/firefox".to_string(),
            match_mode: "exact_path".to_string(),
            pattern: "/usr/bin/firefox".to_string(),
            icon_path: None,
            enabled: true,
        }];
    }

    #[test]
    fn dashboard_renders_all_four_styles_and_banners() {
        let (mut st, _rx) = make_state_with_bus();
        seed_rich_state(&mut st);
        st.linux_tray_host_missing = true;

        let mut rt = Runtime::new(st, view_shell, (1200.0, 780.0), Env::new(true, 1.0));
        for (style, expected_key) in [
            (DashboardStyle::Landmark, "dash-layout-landmark"),
            (DashboardStyle::Classic, "dash-layout-classic"),
            (DashboardStyle::Focus, "dash-layout-focus"),
            (DashboardStyle::Compact, "dash-layout-compact"),
        ] {
            rt.update(|s, _| {
                s.page = NavPage::Dashboard;
                s.dashboard_style = style;
            });
            rt.frame(0.0);
            assert!(
                rt.find(expected_key).is_some(),
                "expected layout key `{expected_key}` for {style:?}"
            );
            assert!(
                rt.find("dash-reclaim-sysproxy").is_some(),
                "expected external takeover reclaim button"
            );
        }
    }

    #[test]
    fn proxies_virtual_grid_handles_three_thousand_nodes_in_o_visible_bounds() {
        let (mut st, _rx) = make_state_with_bus();
        st.page = NavPage::Proxies;
        st.groups = vec![ProxyGroup {
            id: 1,
            name: "Mega Sub".to_string(),
            group_type: "SUBSCRIPTION".to_string(),
            ..Default::default()
        }];
        st.profiles = (1..=3_200_i64)
            .map(|i| ProxyProfile {
                id: i,
                group_id: 1,
                name: format!("HK-Node-{i:04}"),
                protocol: if i % 2 == 0 {
                    "VLESS".to_string()
                } else {
                    "HYSTERIA2".to_string()
                },
                config: ProxyConfig {
                    server: format!("n{i}.example.com"),
                    server_port: 443,
                    ..Default::default()
                },
                latency_ms: (i % 250) + 12,
                order_index: i,
                ..Default::default()
            })
            .collect();

        st.settings.selected_profile_id = 3100;
        let mut rt = Runtime::new(st, view_shell, (1200.0, 760.0), Env::new(true, 1.0));
        rt.frame(0.0);

        let mounted_cards = rt
            .elements()
            .into_iter()
            .filter(|e| {
                e.key
                    .as_deref()
                    .is_some_and(|k| k.starts_with("node-select-"))
            })
            .count();
        assert!(
            mounted_cards > 0 && mounted_cards < 300,
            "expected virtual_grid to mount only visible window + overscan (got {mounted_cards} of 3200)"
        );
        assert!(rt.find("node-select-3100").is_none());
        rt.update(|st, _| {
            st.proxy_search_edit
                .replace_text("no-such-node".to_string());
            super::locate_current_node(st, false);
        });
        for _ in 0..18 {
            rt.frame(0.05);
        }
        let (_, y) = rt.find("node-select-3100").expect("target in virtual grid");
        assert!((0.0..760.0).contains(&y), "target outside viewport: {y}");
        assert!(!rt.state.locate_pending);
        assert_eq!(rt.state.settings.selected_profile_id, 3100);
        let expiry = rt.state.locate_flash.as_ref().expect("pending highlight").1;
        rt.update(move |st, tx| {
            let early = expiry - std::time::Duration::from_millis(20);
            assert!(!st.expire_locate_flash(early, tx));
            assert!(st.locate_flash.is_some());
            assert!(st.expire_locate_flash(expiry, tx));
            assert!(!st.expire_locate_flash(expiry, tx));
        });
        rt.frame(0.05);
        assert!(rt.state.locate_flash.is_none());
        rt.update(|st, _| {
            let smart = &mut st.settings.smart_mode;
            smart.enabled = true;
            smart.active = true;
            smart.active_group_id = 1;
            st.settings.policy_groups_enabled = Some(false);
            st.settings.outbound_mode = "RULE".into();
            super::locate_current_node(st, false);
        });
        for _ in 0..18 {
            rt.frame(0.05);
        }
        let (x, y) = rt.find("smart-select").expect("Smart at index zero");
        let (rx, ry) = rt.find("node-select-1").expect("first real node");
        assert!(y < ry || (y == ry && x < rx));
        assert_eq!(rt.state.profiles.len(), 3200);
        assert_eq!(rt.state.settings.selected_profile_id, 3100);
        for (query, show) in [("HK-Node", false), ("Smart", true), ("智能", true)] {
            rt.update(move |st, _| {
                st.proxy_search_edit.replace_text(query.to_string());
            });
            rt.frame(0.05);
            assert_eq!(rt.find("smart-select").is_some(), show, "search {query}");
        }
        rt.update(|st, _| {
            st.settings.policy_groups_enabled = Some(true);
        });
        rt.frame(0.05);
        assert!(rt.find("smart-select").is_none());
        rt.update(|st, _| {
            st.settings.policy_groups_enabled = Some(false);
            st.open_smart_settings();
        });
        for _ in 0..6 {
            rt.frame(0.05);
        }
        assert!(rt.find("smart-enable").is_some());
        assert!(rt.find("smart-save").is_some());
    }

    #[test]
    fn locate_flash_reschedules_early_wake_and_sleeps_when_none() {
        let (st, _rx) = make_state_with_bus();
        let mut rt = Runtime::new(
            st,
            |_: &HacAppState, _| rune::el(),
            (200.0, 120.0),
            Env::new(true, 1.0),
        );
        rt.frame(0.0);
        let base = std::time::Instant::now();
        rt.update(move |st, tx| {
            assert!(!st.expire_locate_flash(base, tx));
        });
        rt.frame(0.0);
        assert!(
            rt.next_wake().is_none(),
            "expected 0 wakes when locate_flash is None"
        );

        let due = base + std::time::Duration::from_millis(80);
        rt.update(move |st, tx| {
            st.locate_flash = Some(("node-select-1".into(), due));
            assert!(!st.expire_locate_flash(base + std::time::Duration::from_millis(30), tx));
            assert!(st.locate_flash.is_some());
        });
        rt.frame(0.0);
        let wake = rt
            .next_wake()
            .expect("expected re-armed wake when polled before expiry");
        assert!(
            wake <= std::time::Duration::from_millis(50) && wake > std::time::Duration::ZERO,
            "unexpected remaining wake: {wake:?}"
        );

        rt.update(move |st, tx| {
            assert!(st.expire_locate_flash(due, tx));
            assert!(st.locate_flash.is_none());
        });
        rt.frame(0.1);
        rt.update(move |st, tx| {
            assert!(!st.expire_locate_flash(due + std::time::Duration::from_millis(100), tx));
        });
        rt.frame(0.0);
        assert!(
            rt.next_wake().is_none(),
            "expected 0 wakes after locate_flash cleared"
        );
    }

    #[test]
    fn slice_a_pages_render_and_gate_winbridge_by_platform_and_capabilities() {
        let (mut st, _rx) = make_state_with_bus();
        seed_rich_state(&mut st);

        let mut rt = Runtime::new(st, view_shell, (1200.0, 780.0), Env::new(true, 1.0));
        for page in [
            NavPage::PolicyGroups,
            NavPage::Profiles,
            NavPage::Routing,
            NavPage::AppProxy,
        ] {
            rt.update(|s, _| s.page = page);
            rt.frame(0.0);
        }

        // Windows shows WinBridge controls on NavPage::WinBridge and TUN controls on NavPage::AppProxy.
        rt.update(|s, _| {
            s.platform = PlatformKind::Windows;
            s.page = NavPage::WinBridge;
        });
        rt.frame(0.0);
        assert!(rt.find("app-proxy-winbridge-master").is_some());
        assert!(rt.find("app-proxy-tun-master").is_none());

        rt.update(|s, _| {
            s.platform = PlatformKind::Windows;
            s.page = NavPage::AppProxy;
        });
        rt.frame(0.0);
        assert!(rt.find("app-proxy-winbridge-master").is_none());
        assert!(rt.find("app-proxy-tun-master").is_some());

        // Linux must honor the daemon probe even when the page is opened directly.
        rt.update(|s, _| {
            s.platform = PlatformKind::Linux;
            s.privilege.win_bridge_supported = Some(false);
            s.privilege.win_bridge_available = false;
            s.settings.win_bridge_enabled = false;
            s.app_proxy_scope = "win_bridge".to_string();
            s.page = NavPage::WinBridge;
        });
        rt.frame(0.0);
        assert!(rt.find("app-proxy-winbridge-master").is_none());
        assert!(rt.find("app-proxy-tun-master").is_some());

        rt.update(|s, _| {
            s.privilege.win_bridge_supported = Some(true);
            s.privilege.service_installed = false;
        });
        rt.frame(0.0);
        assert!(rt.find("app-proxy-winbridge-master").is_some());
        assert!(rt.find("app-proxy-win-install-svc").is_some());
        rt.update(|s, _| {
            s.privilege.service_installed = true;
            s.privilege.tun_ready = true;
        });
        rt.frame(0.0);
        assert!(rt.find("app-proxy-win-install-svc").is_some());

        // A previous service version may not report the discovery flag yet.
        rt.update(|s, _| s.privilege.win_bridge_supported = None);
        rt.frame(0.0);
        assert!(rt.find("app-proxy-win-install-svc").is_some());
        rt.update(|s, _| s.privilege.win_bridge_available = true);
        rt.frame(0.0);
        assert!(rt.find("app-proxy-win-install-svc").is_none());
        assert!(rt.find("app-proxy-winbridge-master").is_some());
        assert!(rt.find("app-proxy-tun-master").is_none());

        // macOS must ignore capabilities from a stale snapshot.
        rt.update(|s, _| {
            s.platform = PlatformKind::MacOS;
            s.page = NavPage::AppProxy;
        });
        rt.frame(0.0);
        assert!(rt.find("app-proxy-winbridge-master").is_none());
        assert!(rt.find("app-proxy-tun-master").is_none());
        assert!(rt.find("app-proxy-tun-install-svc").is_none());
    }

    #[test]
    fn app_proxy_sync_guard_disables_button_when_tool_sync_in_flight() {
        let (mut st, rx) = make_state_with_bus();
        seed_rich_state(&mut st);
        st.platform = PlatformKind::Linux;
        st.page = NavPage::AppProxy;
        st.app_proxy_tab = 0;

        let mut rt = Runtime::new(st, view_shell, (1200.0, 780.0), Env::new(true, 1.0));
        rt.frame(0.0);

        let (x, y) = rt.find("bundle-sync-git").expect("git sync button");
        rt.pointer_down(x, y);
        rt.pointer_up(x, y);
        rt.frame(0.0);

        assert!(rt.state.syncing_tools.contains("git"));
        let first_cmd = rx.try_recv().expect("expected SyncLocalTool command");
        assert!(matches!(first_cmd, AppCommand::SyncLocalTool { ref id, .. } if id == "git"));

        // Second click while in-flight must be ignored by `disabled(syncing)` + `syncing_tools` guard.
        rt.pointer_down(x, y);
        rt.pointer_up(x, y);
        rt.frame(0.0);
        assert!(rx.try_recv().is_err());
    }

    #[test]
    fn proxies_stale_group_filter_falls_back_to_all_nodes() {
        let (mut st, _rx) = make_state_with_bus();
        seed_rich_state(&mut st);
        st.page = NavPage::Proxies;
        st.proxy_group_filter = 9999; // deleted group id

        let mut rt = Runtime::new(st, view_shell, (1200.0, 780.0), Env::new(true, 1.0));
        rt.frame(0.0);
        assert!(
            rt.find("node-select-1").is_some(),
            "stale deleted group filter must gracefully fall back to All"
        );
    }

    #[test]
    fn dashboard_external_takeover_reclaim_enables_system_proxy() {
        let (mut st, rx) = make_state_with_bus();
        seed_rich_state(&mut st);
        st.page = NavPage::Dashboard;
        st.sys_proxy_status = SystemProxyCheck::External;

        let mut rt = Runtime::new(st, view_shell, (1200.0, 780.0), Env::new(true, 1.0));
        rt.frame(0.0);

        let (x, y) = rt
            .find("dash-reclaim-sysproxy")
            .expect("reclaim system proxy button");
        rt.pointer_down(x, y);
        rt.pointer_up(x, y);
        rt.frame(0.0);

        let cmd = rx.try_recv().expect("expected ReclaimSystemProxy command");
        assert!(matches!(cmd, AppCommand::ReclaimSystemProxy));
    }

    #[test]
    fn dashboard_egress_drawer_toggles_cleanly_across_styles() {
        let (mut st, _rx) = make_state_with_bus();
        seed_rich_state(&mut st);
        st.page = NavPage::Dashboard;
        st.dashboard_style = DashboardStyle::Landmark;

        let mut rt = Runtime::new(st, view_shell, (1280.0, 800.0), Env::new(false, 1.0));
        rt.frame(0.0);
        assert!(rt.find("dash-egress-drawer").is_none());

        let (x, y) = rt
            .find("dash-egress-expand")
            .expect("egress expand toggle button");
        rt.pointer_down(x, y);
        rt.pointer_up(x, y);
        rt.frame(0.0);

        assert!(rt.state.dashboard_egress_expanded);
        assert!(rt.find("dash-egress-drawer").is_some());

        // Verify expanded drawer renders cleanly under CpuFirst::Only across all 4 styles.
        for style in DashboardStyle::ALL {
            rt.update(|s, _| s.dashboard_style = style);
            rt.frame(0.0);
            rt.frame(0.05);
            let png = rt
                .capture_subtree_pixels("root")
                .expect("expanded egress drawer must pass CpuFirst::Only PNG gate")
                .to_png()
                .expect("encode PNG");
            assert!(png.starts_with(b"\x89PNG\r\n\x1a\n"));
        }
    }

    #[test]
    fn editor_round_trip_preserves_wire_types_and_chain_counters() {
        use crate::app_state::{ChainEditorDraft, NodeEditorDraft};
        use hacbox_core_client::ProxyProfile;
        let (mut st, rx) = make_state_with_bus();
        seed_rich_state(&mut st);
        st.page = NavPage::Proxies;
        let mut rt = Runtime::new(st, view_shell, (1350.0, 920.0), Env::new(true, 1.0));
        let mut save = |profile: ProxyProfile| {
            let chain = profile.protocol == "CHAIN";
            rt.update(move |st, _| {
                if chain {
                    st.profiles.push(profile);
                    st.open_chain_editor(ChainEditorDraft {
                        id: 77,
                        hops: vec!["node:1".into(), "node:2".into()],
                        ..Default::default()
                    });
                } else {
                    st.open_node_editor(NodeEditorDraft::from_profile(&profile));
                }
            });
            rt.frame(0.016);
            let (x, y) = rt
                .find(if chain {
                    "modal-chain-save"
                } else {
                    "modal-node-save"
                })
                .unwrap();
            rt.pointer_down(x, y);
            rt.pointer_up(x, y);
            rt.frame(0.016);
            rx.try_iter()
                .find_map(|cmd| {
                    if let AppCommand::SaveNode(p) = cmd {
                        Some(*p)
                    } else {
                        None
                    }
                })
                .expect("save dispatched")
        };
        for (proto, fields) in [
            (
                "VLESS",
                serde_json::json!({"transportHost":"ws.example","transportPath":"/edge","wsEarlyData":2048,"wsEarlyDataHeader":"X-Test"}),
            ),
            (
                "WIREGUARD",
                serde_json::json!({"wgReserved":[1,2,255],"wgLocalAddresses":["192.0.2.4/32","2001:db8::4/128"],"wgPrivateKey":"fixture","wgPeerPublicKey":"peer","wgPreSharedKey":"psk","wgMtu":1380}),
            ),
            (
                "HYSTERIA2",
                serde_json::json!({"serverPorts":["443","6500:6600"]}),
            ),
            (
                "TUIC",
                serde_json::json!({"uuid":"test-id","password":"test-password"}),
            ),
            (
                "JUICITY",
                serde_json::json!({"uuid":"test-id","password":"test-password"}),
            ),
        ] {
            let mut p = ProxyProfile {
                protocol: proto.into(),
                name: "fixture".into(),
                ..Default::default()
            };
            p.config = serde_json::from_value(fields.clone()).unwrap();
            p.config.server = "fixture.example".into();
            p.config.server_port = 443;
            p.config.protocol = proto.into();
            let out = serde_json::to_value(save(p).config).unwrap();
            for (k, v) in fields.as_object().unwrap() {
                assert_eq!(&out[k], v, "{proto} {k}");
            }
        }
        let saved = save(ProxyProfile {
            id: 77,
            protocol: "CHAIN".into(),
            order_index: 8,
            latency_ms: 30,
            rx_bytes: 42,
            tx_bytes: 16,
            ..Default::default()
        });
        assert_eq!(
            (
                saved.order_index,
                saved.latency_ms,
                saved.rx_bytes,
                saved.tx_bytes
            ),
            (8, 30, 42, 16)
        );
    }

    #[test]
    fn pending_app_edits_survive_intermediate_snapshot() {
        let (mut st, _rx) = make_state_with_bus();
        let previous = st.settings.clone();
        for bundles in [vec!["a".into()], vec!["a".into(), "b".into()]] {
            st.dispatch_app_edit(AppCommand::SaveWinBridge {
                enabled: true,
                entries: vec![],
                bundles,
            });
        }
        st.finish_app_edit();
        st.restore_settings(previous.clone());
        assert_eq!(st.settings.win_bridge_bundles, ["a", "b"]);
        st.finish_app_edit();
        st.restore_settings(previous);
        assert!(st.settings.win_bridge_bundles.is_empty());
    }

    #[test]
    fn virtual_routing_reorder_dispatches_pair() {
        let (mut st, rx) = make_state_with_bus();
        seed_rich_state(&mut st);
        st.page = NavPage::Routing;
        let seed = st.rules[0].clone();
        st.rules = (1..=65)
            .map(|id| hacbox_core_client::RoutingRule {
                id,
                order_index: 0,
                ..seed.clone()
            })
            .collect();
        let mut rt = Runtime::new(st, view_shell, (1200.0, 780.0), Env::new(true, 1.0));
        rt.frame(0.0);
        let (x, y) = rt.find("rule-down-1").expect("virtual move-down");
        rt.pointer_down(x, y);
        rt.pointer_up(x, y);
        rt.frame(0.016);
        assert!(
            rx.try_iter()
                .any(|cmd| matches!(cmd,AppCommand::SwapRoutingRules(a,b) if a.id==1 && b.id==2))
        );
    }

    #[test]
    fn routing_reorder_down_dispatches_updated_order_index() {
        let (mut st, rx) = make_state_with_bus();
        seed_rich_state(&mut st);
        st.page = NavPage::Routing;
        // Both rules start with equal order_index = 0.
        st.rules[0].order_index = 0;
        st.rules[1].order_index = 0;

        let mut rt = Runtime::new(st, view_shell, (1200.0, 780.0), Env::new(true, 1.0));
        rt.frame(0.0);

        let (x, y) = rt.find("rule-down-1").expect("rule move-down button");
        rt.pointer_down(x, y);
        rt.pointer_up(x, y);
        rt.frame(0.0);

        let cmd = rx.try_recv().expect("expected SwapRoutingRules command");
        assert!(matches!(
            cmd,
            AppCommand::SwapRoutingRules(ref a, ref b) if a.id == 1 && b.id == 2
        ));
    }

    #[test]
    fn core_pages_pass_cpu_first_only_png_gate_in_light_and_dark() {
        for is_dark in [false, true] {
            let (mut st, _rx) = make_state_with_bus();
            seed_rich_state(&mut st);

            let mut rt = Runtime::new(st, view_shell, (1280.0, 800.0), Env::new(is_dark, 1.0));

            for style in DashboardStyle::ALL {
                rt.update(|s, _| {
                    s.page = NavPage::Dashboard;
                    s.dashboard_style = style;
                });
                rt.frame(0.0);
                rt.frame(0.05);
                let png = rt
                    .capture_subtree_pixels("root")
                    .unwrap_or_else(|e| {
                        panic!("Dashboard {style:?} failed CpuFirst::Only PNG gate (dark={is_dark}): {e}")
                    })
                    .to_png()
                    .expect("encode PNG");
                assert!(png.starts_with(b"\x89PNG\r\n\x1a\n"));
            }

            for page in [
                NavPage::Proxies,
                NavPage::PolicyGroups,
                NavPage::Profiles,
                NavPage::Routing,
                NavPage::WinBridge,
                NavPage::AppProxy,
            ] {
                rt.update(|s, _| s.page = page);
                rt.frame(0.0);
                rt.frame(0.05);
                let png = rt
                    .capture_subtree_pixels("root")
                    .unwrap_or_else(|e| {
                        panic!("Page {page:?} failed CpuFirst::Only PNG gate (dark={is_dark}): {e}")
                    })
                    .to_png()
                    .expect("encode PNG");
                assert!(png.starts_with(b"\x89PNG\r\n\x1a\n"));
            }
        }
    }

    #[test]
    fn proxies_mode_split_no_all_tab_sort_dropdown_and_node_menu() {
        let (mut st, rx) = make_state_with_bus();
        seed_rich_state(&mut st);
        st.page = NavPage::Proxies;
        st.settings.policy_groups_enabled = Some(false);
        st.settings.language = "zh-CN".to_string();
        st.groups.push(ProxyGroup {
            id: 30,
            name: "iKuuu_V2".to_string(),
            group_type: "SUBSCRIPTION".to_string(),
            order_index: 2,
            ..Default::default()
        });
        for (idx, (name, proto, ms)) in [
            ("🇦🇷 阿根廷A01", "SHADOWSOCKS", 450_i64),
            ("🇦🇺 澳大利亚A01", "SHADOWSOCKS", 269),
            ("🇨🇦 加拿大A01", "SHADOWSOCKS", 295),
            ("🇭🇰 香港A02 | IEPL", "SHADOWSOCKS", 42),
            ("🇫🇷 法国A01", "SHADOWSOCKS", 1083),
            ("🇯🇵 免费-日本1-Ver.7", "VMESS", 0),
        ]
        .into_iter()
        .enumerate()
        {
            st.profiles.push(ProxyProfile {
                id: 100 + idx as i64,
                group_id: 10,
                name: name.to_string(),
                protocol: proto.to_string(),
                config: ProxyConfig {
                    server: format!("s{idx}.example.com"),
                    server_port: 443,
                    ..Default::default()
                },
                latency_ms: ms,
                order_index: 10 + idx as i64,
                ..Default::default()
            });
        }

        let dump_dir =
            std::env::var_os("HACBOX_DUMP_PROXIES_NODE_QA").map(std::path::PathBuf::from);
        let maybe_dump = |rt: &mut Runtime<HacAppState>, filename: &str| {
            let Some(ref dir) = dump_dir else {
                return;
            };
            std::thread::sleep(std::time::Duration::from_millis(50));
            rt.frame(0.05);
            let png = rt
                .capture_subtree_pixels("kit-root")
                .expect("capture_subtree_pixels(kit-root)")
                .to_png()
                .expect("encode PNG");
            std::fs::create_dir_all(dir).expect("create dump dir");
            std::fs::write(dir.join(filename), png).expect("write PNG");
        };

        let mut rt = Runtime::new(st, view_shell, (1280.0, 800.0), Env::new(false, 1.0));
        rt.frame(0.0);
        maybe_dump(&mut rt, "node-mode-light.png");

        // No mixed Node/Policy switcher and no "All" tab on ProxiesPage.
        assert!(rt.find("proxies-subtab-seg").is_none());
        assert!(rt.find("proxies-group-all").is_none());
        assert!(rt.find("proxies-group-10").is_some());
        assert!(rt.find("node-select-1").is_some());

        // Unified pill sort dropdown opens and selects "name".
        let (sx, sy) = rt.find("proxies-sort-select").expect("sort select trigger");
        rt.pointer_down(sx, sy);
        rt.pointer_up(sx, sy);
        rt.frame(0.05);
        assert!(rt.find("proxies-sort-select-menu").is_some());
        maybe_dump(&mut rt, "node-sort-open-light.png");
        let (ox, oy) = rt.find("proxies-sort-select-opt-2").expect("sort by name");
        rt.pointer_down(ox, oy);
        rt.pointer_up(ox, oy);
        rt.frame(0.05);
        assert!(rt.state.active_popover.is_none());
        assert_eq!(rt.state.settings.proxy_sort_mode, "name");
        let _ = rx.try_recv();

        // Node card `•••` menu opens under CpuFirst::Only and triggers TestNode.
        let (mx, my) = rt.find("node-more-1").expect("node card more button");
        rt.pointer_down(mx, my);
        rt.pointer_up(mx, my);
        rt.frame(0.05);
        assert!(rt.find("node-more-1-menu").is_some());
        maybe_dump(&mut rt, "node-menu-open-light.png");
        let png = rt
            .capture_subtree_pixels("kit-root")
            .expect("open node card popover must pass CpuFirst::Only PNG gate")
            .to_png()
            .expect("encode PNG");
        assert!(png.starts_with(b"\x89PNG\r\n\x1a\n"));

        let (tx_x, tx_y) = rt.find("node-menu-test-1").expect("node menu test latency");
        rt.pointer_down(tx_x, tx_y);
        rt.pointer_up(tx_x, tx_y);
        rt.frame(0.05);
        assert!(rt.state.active_popover.is_none());
        let cmd = rx.try_recv().expect("expected TestNode command");
        assert!(matches!(cmd, AppCommand::TestNode(1)));

        // Switching Settings `policy_groups_enabled = true` renders Policy Groups on NavPage::Proxies.
        rt.update(|s, _| s.settings.policy_groups_enabled = Some(true));
        rt.frame(0.0);
        assert!(rt.find("node-select-1").is_none());
        assert!(rt.find("pg-subtab-seg").is_none());
        assert!(rt.find("titlebar-proxies-add-menu").is_some());
        assert!(rt.find("pg-card-Proxy").is_some());
    }

    #[test]
    fn wave_b1_profiles_policy_routing_and_app_proxy_interactions() {
        let (mut st, _rx) = make_state_with_bus();
        seed_rich_state(&mut st);
        st.settings.per_app_enabled = true;
        st.rules[0].network = "tcp".to_string();
        st.rules[0].process_path_regexes = ".*chrome.*".to_string();

        let mut rt = Runtime::new(st, view_shell, (1280.0, 800.0), Env::new(false, 1.0));

        // 1. Profiles `•••` popover -> Edit opens dedicated GroupEditor (NOT ImportDialog).
        rt.update(|s, _| s.page = NavPage::Profiles);
        rt.frame(0.0);
        let (mx, my) = rt.find("prof-more-10").expect("profile card more button");
        rt.pointer_down(mx, my);
        rt.pointer_up(mx, my);
        rt.frame(0.05);
        let (ex, ey) = rt
            .find("prof-menu-edit-10")
            .expect("profile menu edit item");
        rt.pointer_down(ex, ey);
        rt.pointer_up(ex, ey);
        rt.frame(0.05);
        assert!(matches!(rt.state.modal, ActiveModal::GroupEditor(ref d) if d.id == 10));
        rt.update(|s, _| s.close_modal());

        // 2. Policy Groups collapsible accordion + 4-col candidate menu.
        rt.update(|s, _| {
            s.settings.policy_groups_enabled = Some(true);
            s.page = NavPage::Proxies;
        });
        rt.frame(0.0);
        assert!(rt.find("pg-cand-Proxy-🇯🇵 Tokyo-01").is_some());
        assert!(rt.find("pg-cand-more-Proxy-1").is_some());
        let (hx, hy) = rt.find("pg-hdr-Proxy").expect("policy group header");
        rt.pointer_down(hx, hy);
        rt.pointer_up(hx, hy);
        rt.frame(0.05);
        assert!(rt.find("pg-cand-Proxy-🇯🇵 Tokyo-01").is_none());
        rt.pointer_down(hx, hy);
        rt.pointer_up(hx, hy);
        rt.frame(0.05);
        assert!(rt.find("pg-cand-Proxy-🇯🇵 Tokyo-01").is_some());

        // 3. Routing Manage Profiles button + lossless rule editor draft.
        rt.update(|s, _| s.page = NavPage::Routing);
        rt.frame(0.0);
        let (rx_x, rx_y) = rt
            .find("routing-manage-profiles")
            .expect("manage routing profiles button");
        rt.pointer_down(rx_x, rx_y);
        rt.pointer_up(rx_x, rx_y);
        rt.frame(0.05);
        assert!(matches!(
            rt.state.modal,
            ActiveModal::RoutingProfilesManager(_)
        ));
        rt.update(|s, _| s.close_modal());
        rt.frame(0.0);

        let (re_x, re_y) = rt.find("rule-edit-1").expect("rule edit button");
        rt.pointer_down(re_x, re_y);
        rt.pointer_up(re_x, re_y);
        rt.frame(0.05);
        assert!(matches!(
            rt.state.modal,
            ActiveModal::RoutingRuleEditor(ref d)
            if d.id == 1 && d.network == "tcp" && d.process_path_regexes == ".*chrome.*"
        ));
        rt.update(|s, _| s.close_modal());

        // 4. Linux TUN manual rules open the PerAppManualRule modal.
        rt.update(|s, _| {
            s.platform = PlatformKind::Linux;
            s.page = NavPage::AppProxy;
        });
        rt.frame(0.0);
        let (am_x, am_y) = rt
            .find("app-proxy-add-manual")
            .expect("add manual app rule button");
        rt.pointer_down(am_x, am_y);
        rt.pointer_up(am_x, am_y);
        rt.frame(0.05);
        assert!(matches!(
            rt.state.modal,
            ActiveModal::PerAppManualRule(ref d) if d.scope == "tun"
        ));
    }

    #[test]
    fn eight_point_core_pages_parity_gates() {
        let (mut st, _rx) = make_state_with_bus();
        seed_rich_state(&mut st);
        st.settings.language = "ZH_CN".to_string();
        st.settings.per_app_enabled = true;
        // Point 1: CLI sync card + normal card in same category (`dev_tools`)
        st.app_bundles = vec![
            AppBundleInfo {
                id: "git".to_string(),
                name: "Git".to_string(),
                category: "dev_tools".to_string(),
                installed: true,
                enabled: false,
                process_hints: vec!["git.exe".to_string()],
                supports_sync: true,
                sync_active: true,
                sync_target: Some("http://127.0.0.1:7890".to_string()),
                ..Default::default()
            },
            AppBundleInfo {
                id: "docker".to_string(),
                name: "Docker".to_string(),
                category: "dev_tools".to_string(),
                installed: true,
                enabled: false,
                process_hints: vec!["docker.exe".to_string()],
                supports_sync: false,
                sync_active: false,
                sync_target: None,
                ..Default::default()
            },
        ];
        // Point 7: Node name containing region word ("新加坡") must render verbatim with ZERO "SG" prefix.
        st.profiles = vec![ProxyProfile {
            id: 42,
            group_id: 10,
            name: "[新加坡] SS-01".to_string(),
            protocol: "SHADOWSOCKS".to_string(),
            config: ProxyConfig {
                server: "sg1.example.com".to_string(),
                server_port: 8388,
                ..Default::default()
            },
            latency_ms: 58,
            ..Default::default()
        }];
        st.settings.selected_profile_id = 42;
        st.status.active_profile_id = 42;
        st.policy_groups = vec![PolicyGroup {
            id: 1,
            tag: "Proxy".to_string(),
            group_type: "selector".to_string(),
            selected: "[新加坡] SS-01".to_string(),
            member_refs: vec!["[新加坡] SS-01".to_string()],
            ..Default::default()
        }];
        st.set_runtime_groups(vec![OutboundGroupSnapshot {
            tag: "Proxy".to_string(),
            group_type: "selector".to_string(),
            selected: "[新加坡] SS-01".to_string(),
            resolved: "[新加坡] SS-01".to_string(),
            delay_ms: 58,
            selectable: true,
            all: vec!["[新加坡] SS-01".to_string()],
            ..Default::default()
        }]);
        // Point 8: Single unlimited subscription group must stay 1/3 width and never leak URL.
        st.groups = vec![ProxyGroup {
            id: 10,
            name: "Main Sub".to_string(),
            group_type: "SUBSCRIPTION".to_string(),
            subscription_url: Some("https://secret-sub.example.com/token".to_string()),
            upload_bytes: 0,
            download_bytes: 0,
            total_bytes: 0,
            expire_ms: 0,
            last_updated_ms: 0,
            ..Default::default()
        }];

        let mut rt = Runtime::new(st, view_shell, (1600.0, 900.0), Env::new(true, 1.0));

        // 1. Point 1: Uniform single-row height & no raw sync_target text on card face.
        rt.update(|s, _| {
            s.platform = PlatformKind::Windows;
            s.page = NavPage::WinBridge;
            s.app_proxy_tab = 0;
        });
        rt.frame(0.0);
        let elems = rt.elements();
        let git_rect = elems
            .iter()
            .find(|e| e.key.as_deref() == Some("bundle-card-git"))
            .expect("bundle-card-git")
            .rect;
        let docker_rect = elems
            .iter()
            .find(|e| e.key.as_deref() == Some("bundle-card-docker"))
            .expect("bundle-card-docker")
            .rect;
        assert!(
            (git_rect[3] - docker_rect[3]).abs() <= 1.0,
            "CLI sync card ({}) and normal card ({}) must have identical single-row height",
            git_rect[3],
            docker_rect[3]
        );
        assert!(
            !elems
                .iter()
                .filter_map(|e| e.text.as_deref())
                .any(|t| t.contains("http://127.0.0.1:7890")),
            "sync_target URL must live only in hover tooltip, never on card face"
        );
        assert!(rt.find("bundle-sync-git").is_some());

        // 2. Point 4: Fullscreen 1600x900 Landmark hero passes CpuFirst::Only PNG gate.
        rt.update(|s, _| {
            s.page = NavPage::Dashboard;
            s.dashboard_style = DashboardStyle::Landmark;
        });
        rt.frame(0.0);
        let dash_png = rt
            .capture_subtree_pixels("kit-root")
            .expect("1600x900 Landmark hero must pass CpuFirst::Only PNG gate")
            .to_png()
            .expect("encode PNG");
        assert!(dash_png.starts_with(b"\x89PNG\r\n\x1a\n"));

        // 3. Point 7: Both Proxies (Node Mode) & Policy Groups render verbatim node name with ZERO "SG" prefix.
        rt.update(|s, _| {
            s.settings.policy_groups_enabled = Some(false);
            s.page = NavPage::Proxies;
        });
        rt.frame(0.0);
        let node_texts: Vec<String> = rt.elements().into_iter().filter_map(|e| e.text).collect();
        assert!(node_texts.iter().any(|t| t == "[新加坡] SS-01"));
        assert!(
            !node_texts.iter().any(|t| t == "SG"),
            "fabricated SG prefix must not appear on Proxies node cards"
        );

        rt.update(|s, _| {
            s.settings.policy_groups_enabled = Some(true);
            s.page = NavPage::Proxies;
        });
        rt.frame(0.0);
        let pg_texts: Vec<String> = rt.elements().into_iter().filter_map(|e| e.text).collect();
        assert!(pg_texts.iter().any(|t| t == "[新加坡] SS-01"));
        assert!(
            !pg_texts.iter().any(|t| t == "SG"),
            "fabricated SG prefix must not appear on Policy Groups cards"
        );

        // 4. Point 8: Profiles 1-card grid stays 1/3 width at 1600x900, starts collapsed to align
        //    height with local manual groups, and reveals `已用 0 B` + `不限流量` on expand (never leaks URL).
        rt.update(|s, _| {
            s.settings.policy_groups_enabled = Some(false);
            s.page = NavPage::Profiles;
        });
        rt.frame(0.0);
        let prof_elems = rt.elements();
        let card_rect = prof_elems
            .iter()
            .find(|e| e.key.as_deref() == Some("profile-card-10"))
            .expect("profile-card-10")
            .rect;
        assert!(
            card_rect[2] > 300.0 && card_rect[2] < 540.0,
            "single profile card at 1600x900 must stay ~1/3 width (got {:.1}pt)",
            card_rect[2]
        );
        let collapsed_texts: Vec<&str> = prof_elems
            .iter()
            .filter_map(|e| e.text.as_deref())
            .collect();
        assert!(
            !collapsed_texts.contains(&"不限流量"),
            "subscription traffic details must start collapsed by default"
        );
        assert!(
            !collapsed_texts
                .iter()
                .any(|t| t.contains("secret-sub.example.com")),
            "raw subscription_url must never render on collapsed profile card face"
        );
        rt.update(|s, _| {
            s.expanded_profile_groups.insert(10);
        });
        rt.frame(0.0);
        let prof_elems_exp = rt.elements();
        let prof_texts: Vec<&str> = prof_elems_exp
            .iter()
            .filter_map(|e| e.text.as_deref())
            .collect();
        assert!(prof_texts.contains(&"已用 0 B"));
        assert!(prof_texts.contains(&"不限流量"));
        assert!(
            !prof_texts
                .iter()
                .any(|t| t.contains("secret-sub.example.com")),
            "raw subscription_url must never render on expanded profile card face"
        );

        // Collapsed subscription card (even in English with FULL_CONFIG + auto-update + bound routing profile)
        // and local group card stay equal height at the narrowest 2-column viewport (1000pt -> 2 cols of ~355pt each).
        let mut narrow_state = HacAppState::default();
        narrow_state.settings.language = "en".into();
        narrow_state.settings.policy_groups_enabled = Some(true);
        narrow_state.routing_profiles = vec![hacbox_core_client::RoutingProfile {
            id: "work-long".into(),
            name: "Very Long Custom Routing Profile Name".into(),
            default_outbound: "proxy".into(),
            origin_group_id: Some(0),
            order_index: 1,
        }];
        narrow_state.groups = vec![
            ProxyGroup {
                id: 10,
                name: "Own".into(),
                group_type: "SUBSCRIPTION".into(),
                import_mode: Some("FULL_CONFIG".into()),
                subscription_url: Some("https://secret-sub.example.com/sub".into()),
                routing_profile_id: Some("work-long".into()),
                auto_update: true,
                auto_update_interval_hr: 24,
                order_index: 0,
                ..Default::default()
            },
            ProxyGroup {
                id: 11,
                name: "Local".into(),
                group_type: "MANUAL".into(),
                order_index: 1,
                ..Default::default()
            },
        ];
        narrow_state.settings.selected_group_id = 10;
        narrow_state.page = NavPage::Profiles;
        let mut narrow_rt = Runtime::new(
            narrow_state,
            view_shell,
            (1000.0, 720.0),
            Env::new(true, 1.0),
        );
        narrow_rt.frame(0.0);
        let narrow_elems = narrow_rt.elements();
        let sub_rect = narrow_elems
            .iter()
            .find(|e| e.key.as_deref() == Some("profile-card-10"))
            .expect("profile-card-10")
            .rect;
        let local_rect = narrow_elems
            .iter()
            .find(|e| e.key.as_deref() == Some("profile-card-11"))
            .expect("profile-card-11")
            .rect;
        assert!(
            local_rect[0] > sub_rect[0] && (sub_rect[1] - local_rect[1]).abs() < 1.0,
            "1000pt viewport must lay out 2 side-by-side profile cards: sub={sub_rect:?}, local={local_rect:?}"
        );
        assert!(
            (sub_rect[3] - local_rect[3]).abs() < 1.0,
            "collapsed sub ({:.1}pt) and local ({:.1}pt) cards must match height at narrow 2-column width (1000pt, EN + FULL_CONFIG + routing)",
            sub_rect[3],
            local_rect[3]
        );
        assert!(
            narrow_elems
                .iter()
                .all(|e| e.key.as_deref() != Some("prof-routing-10")),
            "long bound-routing badge stays tucked into expanded details while collapsed"
        );
        narrow_rt.update(|s, _| {
            s.expanded_profile_groups.insert(10);
        });
        narrow_rt.frame(0.0);
        assert!(
            narrow_rt
                .elements()
                .iter()
                .any(|e| e.key.as_deref() == Some("prof-routing-10")),
            "expanding the subscription card reveals the full bound-routing badge"
        );
    }

    #[test]
    fn full_card_node_click_connections_gating_and_symmetric_tun_bridge_toggles() {
        use crate::app_state::ActiveModal;
        use hacbox_core_client::ActiveConnection;

        let (mut st, rx) = make_state_with_bus();
        seed_rich_state(&mut st);
        st.platform = PlatformKind::Windows;

        let mut rt = Runtime::new(st, view_shell, (1280.0, 820.0), Env::new(true, 1.0));

        // 1. Proxies full-card click: clicking bottom-left area of node card selects the node,
        // while clicking latency badge (`node-ping-2`) only tests latency without switching node.
        rt.update(|s, _| {
            s.settings.policy_groups_enabled = Some(false);
            s.page = NavPage::Proxies;
        });
        rt.frame(0.0);
        let card_rect = rt
            .elements()
            .into_iter()
            .find(|e| e.key.as_deref() == Some("node-select-2"))
            .expect("node-select-2 card")
            .rect;
        // Click near bottom-left interior (well below title row, on protocol/empty space).
        let click_x = card_rect[0] + 18.0;
        let click_y = card_rect[1] + card_rect[3] - 12.0;
        rt.pointer_down(click_x, click_y);
        rt.pointer_up(click_x, click_y);
        rt.frame(0.0);
        let cmds: Vec<_> = std::iter::from_fn(|| rx.try_recv().ok()).collect();
        assert!(
            cmds.iter().any(|c| matches!(c, AppCommand::SelectNode(2))),
            "clicking lower card area must select node 2, got {cmds:?}"
        );

        // Clicking latency pill must ONLY dispatch TestNode(2), never SelectNode(2).
        let (px, py) = rt.find("node-ping-2").expect("node-ping-2");
        rt.pointer_down(px, py);
        rt.pointer_up(px, py);
        rt.frame(0.0);
        let cmds: Vec<_> = std::iter::from_fn(|| rx.try_recv().ok()).collect();
        assert!(cmds.iter().any(|c| matches!(c, AppCommand::TestNode(2))));
        assert!(!cmds.iter().any(|c| matches!(c, AppCommand::SelectNode(_))));

        // 2. Connections page `+ 加入透明代理` / `+ 加入分应用` visibility gating.
        rt.update(|s, _| {
            s.page = NavPage::Connections;
            s.settings.win_bridge_enabled = false;
            s.settings.tun_enabled = false;
            s.settings.per_app_enabled = false;
            s.connections = vec![ActiveConnection {
                id: "c1".into(),
                domain: "example.com".into(),
                destination: "93.184.216.34:443".into(),
                network: "tcp".into(),
                outbound: "PROXY".into(),
                process: r"C:\App\browser.exe".into(),
                process_name: "browser.exe".into(),
                rule: "geosite-cn".into(),
                download: 1024,
                upload: 512,
                ..Default::default()
            }];
        });
        rt.frame(0.0);
        assert!(
            rt.find("conn-add-app-c1").is_none(),
            "quick-add button must stay hidden when neither Transparent Proxy nor TUN Per-App is active"
        );

        rt.update(|s, _| {
            s.settings.win_bridge_enabled = true;
            s.settings.tun_enabled = false;
        });
        rt.frame(0.0);
        assert!(rt.find("conn-add-app-c1").is_some());

        rt.update(|s, _| {
            s.settings.win_bridge_enabled = false;
            s.settings.tun_enabled = true;
            s.settings.per_app_enabled = false;
        });
        rt.frame(0.0);
        assert!(
            rt.find("conn-add-app-c1").is_none(),
            "TUN enabled without Per-App must NOT show + 加入分应用"
        );

        rt.update(|s, _| {
            s.settings.per_app_enabled = true;
        });
        rt.frame(0.0);
        assert!(rt.find("conn-add-app-c1").is_some());

        // 3. Dashboard unauthorized click opens PrivilegePrompt modal (no WinDivert crash / flash).
        rt.update(|s, _| {
            s.page = NavPage::Dashboard;
            s.settings.tun_enabled = false;
            s.settings.win_bridge_enabled = false;
            s.privilege.tun_ready = false;
            s.privilege.win_bridge_available = true;
            s.modal = ActiveModal::None;
        });
        rt.frame(0.0);
        let _ = std::iter::from_fn(|| rx.try_recv().ok()).count();

        let (wx, wy) = rt.find("dash-toggle-winbridge").expect("winbridge switch");
        rt.pointer_down(wx, wy);
        rt.pointer_up(wx, wy);
        rt.frame(0.0);
        assert!(matches!(
            rt.state.modal,
            ActiveModal::PrivilegePrompt {
                for_winbridge: true
            }
        ));
        assert!(!rt.state.settings.win_bridge_enabled);
        assert!(rx.try_recv().is_err());

        // 4. Disconnected + armed System Proxy shows Standby badge & clicking optimistically
        // enters Starting (zero Standby bounce!) and dispatches SetProxyMode { auto_connect: true }.
        rt.update(|s, _| {
            s.modal = ActiveModal::None;
            s.status.state = CoreState::Stopped;
            s.settings.system_proxy_enabled = true;
            s.settings.tun_enabled = false;
            s.settings.win_bridge_enabled = false;
        });
        rt.frame(0.0);
        let texts: Vec<String> = rt.elements().into_iter().filter_map(|e| e.text).collect();
        let standby = rt.state.strings().win_bridge_standby_tag;
        assert!(
            texts.iter().any(|t| t == standby),
            "disconnected armed System Proxy must display Standby badge"
        );
        let (sx, sy) = rt.find("dash-toggle-sysproxy").expect("sysproxy switch");
        rt.pointer_down(sx, sy);
        rt.pointer_up(sx, sy);
        rt.frame(0.0);
        assert_eq!(
            rt.state.status.state,
            CoreState::Starting,
            "clicking disconnected System Proxy must optimistically enter Starting (no Standby flash)"
        );
        let starting_texts: Vec<String> =
            rt.elements().into_iter().filter_map(|e| e.text).collect();
        assert!(
            !starting_texts.iter().any(|t| t == standby),
            "Standby badge must vanish immediately during Starting"
        );
        let cmds: Vec<_> = std::iter::from_fn(|| rx.try_recv().ok()).collect();
        assert!(
            cmds.iter().any(|c| matches!(
                c,
                AppCommand::SetProxyMode {
                    mode: ProxyMode::System,
                    enabled: true,
                    auto_connect: true,
                    disconnect_if_last: false,
                }
            )),
            "clicking disconnected armed System Proxy must enable+auto_connect, got {cmds:?}"
        );

        // 5. Running + ONLY System Proxy ON -> turning OFF System Proxy must optimistically enter
        // Stopping and dispatch SetProxyMode { enabled: false, disconnect_if_last: true }!
        rt.update(|s, _| {
            s.status.state = CoreState::Running;
            s.settings.system_proxy_enabled = true;
            s.settings.tun_enabled = false;
            s.settings.win_bridge_enabled = false;
        });
        rt.frame(0.0);
        let (sx, sy) = rt.find("dash-toggle-sysproxy").expect("sysproxy switch");
        rt.pointer_down(sx, sy);
        rt.pointer_up(sx, sy);
        rt.frame(0.0);
        assert!(!rt.state.settings.system_proxy_enabled);
        assert_eq!(
            rt.state.status.state,
            CoreState::Stopping,
            "turning off the last active intake switch (System Proxy) must disconnect core"
        );
        let cmds: Vec<_> = std::iter::from_fn(|| rx.try_recv().ok()).collect();
        assert!(
            cmds.iter().any(|c| matches!(
                c,
                AppCommand::SetProxyMode {
                    mode: ProxyMode::System,
                    enabled: false,
                    auto_connect: false,
                    disconnect_if_last: true,
                }
            )),
            "expected SetProxyMode disconnect_if_last=true, got {cmds:?}"
        );

        // 6. Running + System Proxy + WinBridge ON -> turning OFF System Proxy keeps Running
        // (does NOT enter Stopping because WinBridge is still active).
        rt.update(|s, _| {
            s.status.state = CoreState::Running;
            s.privilege.tun_ready = true;
            s.settings.system_proxy_enabled = true;
            s.settings.win_bridge_enabled = true;
            s.settings.tun_enabled = false;
        });
        rt.frame(0.0);
        let (sx, sy) = rt.find("dash-toggle-sysproxy").expect("sysproxy switch");
        rt.pointer_down(sx, sy);
        rt.pointer_up(sx, sy);
        rt.frame(0.0);
        assert!(!rt.state.settings.system_proxy_enabled);
        assert_eq!(
            rt.state.status.state,
            CoreState::Running,
            "turning off System Proxy while WinBridge is active must stay Running"
        );
        let _ = std::iter::from_fn(|| rx.try_recv().ok()).count();

        // 7. Authorized Running + TUN ON -> clicking Transparent Proxy MUST NOT be disabled; switches cleanly.
        rt.update(|s, _| {
            s.modal = ActiveModal::None;
            s.status.state = CoreState::Running;
            s.privilege.tun_ready = true;
            s.settings.system_proxy_enabled = false;
            s.settings.tun_enabled = true;
            s.settings.win_bridge_enabled = false;
        });
        rt.frame(0.0);
        assert!(rt.find("dash-root").is_some());
        assert!(rt.find("dash-body").is_some());

        let (wx, wy) = rt.find("dash-toggle-winbridge").expect("winbridge switch");
        rt.pointer_down(wx, wy);
        rt.pointer_up(wx, wy);
        rt.frame(0.0);
        assert!(rt.state.settings.win_bridge_enabled);
        assert!(!rt.state.settings.tun_enabled);
        let cmds: Vec<_> = std::iter::from_fn(|| rx.try_recv().ok()).collect();
        assert!(
            cmds.iter().any(|c| matches!(
                c,
                AppCommand::SetProxyMode {
                    mode: ProxyMode::Transparent,
                    enabled: true,
                    auto_connect: false,
                    disconnect_if_last: false,
                }
            )),
            "switching from TUN -> Transparent Proxy while running must dispatch SetProxyMode, got {cmds:?}"
        );

        // 8. Turning OFF WinBridge (now the ONLY active switch) disconnects core; also verify
        // zero Checking badge flash and zero panic across all 4 Dashboard styles and states.
        let (wx, wy) = rt.find("dash-toggle-winbridge").expect("winbridge switch");
        rt.pointer_down(wx, wy);
        rt.pointer_up(wx, wy);
        rt.frame(0.0);
        assert!(!rt.state.settings.win_bridge_enabled);
        assert_eq!(rt.state.status.state, CoreState::Stopping);
        let cmds: Vec<_> = std::iter::from_fn(|| rx.try_recv().ok()).collect();
        assert!(cmds.iter().any(|c| matches!(
            c,
            AppCommand::SetProxyMode {
                mode: ProxyMode::Transparent,
                enabled: false,
                auto_connect: false,
                disconnect_if_last: true,
            }
        )));

        for style in [
            DashboardStyle::Landmark,
            DashboardStyle::Classic,
            DashboardStyle::Focus,
            DashboardStyle::Compact,
        ] {
            for st_val in [
                CoreState::Stopped,
                CoreState::Starting,
                CoreState::Running,
                CoreState::Stopping,
                CoreState::Stopped,
            ] {
                rt.update(|s, _| {
                    s.dashboard_style = style;
                    s.status.state = st_val;
                    s.settings.system_proxy_enabled = st_val != CoreState::Stopped;
                    s.sys_proxy_status = hacbox_core_client::SystemProxyCheck::Checking;
                });
                rt.frame(1.0 / 60.0);
                let checking_tag = rt.state.strings().proxy_checking_tag;
                let frame_texts: Vec<String> =
                    rt.elements().into_iter().filter_map(|e| e.text).collect();
                assert!(
                    !frame_texts.iter().any(|t| t == checking_tag),
                    "transient Checking badge must never flash in {style:?}/{st_val:?}"
                );
            }
        }
    }

    #[test]
    fn profiles_active_badge_follows_running_profile_and_allows_activating_new_group() {
        let (mut st, rx) = make_state_with_bus();
        seed_rich_state(&mut st);
        // Simulate a connected session running group 10 (profile 1) when a newly imported
        // group 20 exists and selected_group_id drifted to 20.
        st.page = NavPage::Profiles;
        st.settings.selected_group_id = 20;
        let mut rt = Runtime::new(st, view_shell, (1280.0, 820.0), Env::new(true, 1.0));
        rt.frame(0.0);

        assert!(
            rt.find("prof-active-10").is_some(),
            "running outbound group 10 must carry the active badge"
        );
        assert!(
            rt.find("prof-active-20").is_none(),
            "inactive group 20 must not falsely show the active badge"
        );

        let (x, y) = rt
            .find("profile-card-select-20")
            .expect("group 20 card trigger");
        rt.pointer_down(x, y);
        rt.pointer_up(x, y);
        rt.frame(0.0);

        let cmds: Vec<_> = std::iter::from_fn(|| rx.try_recv().ok()).collect();
        assert!(
            cmds.iter()
                .any(|c| matches!(c, AppCommand::ActivateGroup(20))),
            "clicking newly imported group 20 must dispatch ActivateGroup(20), got {cmds:?}"
        );
    }

    #[test]
    fn proxies_hide_timeout_nodes_filters_keeps_active_and_testing_and_unhides() {
        let (mut st, rx) = make_state_with_bus();
        seed_rich_state(&mut st);
        st.page = NavPage::Proxies;
        st.settings.policy_groups_enabled = Some(false);
        st.settings.language = "zh-CN".to_string();
        st.settings.hide_timeout_nodes = Some(true);
        st.status.active_profile_id = 1;
        st.settings.selected_profile_id = 1;
        st.profiles = vec![
            // Active node with timeout (0ms) -> MUST stay visible
            ProxyProfile {
                id: 1,
                group_id: 10,
                name: "Active-TimedOut".into(),
                protocol: "VLESS".into(),
                latency_ms: 0,
                order_index: 0,
                ..Default::default()
            },
            // Testing node with timeout (0ms) -> MUST stay visible
            ProxyProfile {
                id: 2,
                group_id: 10,
                name: "Testing-TimedOut".into(),
                protocol: "VLESS".into(),
                latency_ms: 0,
                order_index: 1,
                ..Default::default()
            },
            // Untested node (-1ms) -> MUST stay visible
            ProxyProfile {
                id: 3,
                group_id: 10,
                name: "Untested-Node".into(),
                protocol: "TROJAN".into(),
                latency_ms: -1,
                order_index: 2,
                ..Default::default()
            },
            // Reachable node (52ms) -> MUST stay visible
            ProxyProfile {
                id: 4,
                group_id: 10,
                name: "Reachable-Node".into(),
                protocol: "HYSTERIA2".into(),
                latency_ms: 52,
                order_index: 3,
                ..Default::default()
            },
            // Two inactive non-testing timed-out nodes -> MUST be hidden
            ProxyProfile {
                id: 5,
                group_id: 10,
                name: "Hidden-Dead-1".into(),
                protocol: "VMESS".into(),
                latency_ms: 0,
                order_index: 4,
                ..Default::default()
            },
            ProxyProfile {
                id: 6,
                group_id: 10,
                name: "Hidden-Dead-2".into(),
                protocol: "SHADOWSOCKS".into(),
                latency_ms: 0,
                order_index: 5,
                ..Default::default()
            },
            // Group 20 has ONLY a timed-out inactive node -> tests all-hidden empty state
            ProxyProfile {
                id: 7,
                group_id: 20,
                name: "Only-Dead-In-Group20".into(),
                protocol: "VLESS".into(),
                latency_ms: 0,
                order_index: 0,
                ..Default::default()
            },
        ];
        st.testing_profile_ids.insert(2);

        let mut rt = Runtime::new(st, view_shell, (1280.0, 800.0), Env::new(false, 1.0));
        rt.frame(0.0);

        assert!(rt.find("node-select-1").is_some());
        assert!(rt.find("node-select-2").is_some());
        assert!(rt.find("node-select-3").is_some());
        assert!(rt.find("node-select-4").is_some());
        assert!(rt.find("node-select-5").is_none());
        assert!(rt.find("node-select-6").is_none());
        assert!(rt.find("proxies-hidden-timeout-banner").is_some());
        let texts: Vec<String> = rt.elements().into_iter().filter_map(|e| e.text).collect();
        assert!(texts.iter().any(|t| t == "已隐藏 2 个超时节点"));
        assert!(!texts.iter().any(|t| t.contains('·')));

        rt.capture_subtree_pixels("root")
            .expect("Node Mode hidden-timeout banner must pass CpuFirst::Only");

        // Switch to Group 20 where all nodes are timed-out & inactive -> hidden empty state.
        rt.update(|s, _| s.proxy_group_filter = 20);
        rt.frame(0.05);
        assert!(rt.find("proxies-empty-hidden").is_some());
        assert!(rt.find("proxies-empty-show-all").is_some());
        assert!(rt.find("node-select-7").is_none());

        // Click "显示全部" -> disables hide_timeout_nodes and restores node 7!
        let (x, y) = rt.find("proxies-empty-show-all").expect("show-all button");
        rt.pointer_down(x, y);
        rt.pointer_up(x, y);
        rt.frame(0.05);
        assert_eq!(rt.state.settings.hide_timeout_nodes, Some(false));
        assert!(rt.find("node-select-7").is_some());
        let cmds: Vec<_> = std::iter::from_fn(|| rx.try_recv().ok()).collect();
        assert!(cmds.iter().any(|c| matches!(
            c,
            AppCommand::SaveSettings {
                fields,
                reload_if_running: false,
                ..
            } if fields.iter().any(|f| f == "hideTimeoutNodes")
        )));
    }
}
