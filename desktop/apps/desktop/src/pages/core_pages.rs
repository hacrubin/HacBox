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
pub use dashboard::view_dashboard;
pub use policy_groups::view_policy_groups;
pub use profiles::view_profiles;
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
        .child(hac_icon(glyph, 14.5, fg, false));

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
    use crate::commands::{AppCommand, CommandBus};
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
        st.runtime_groups = vec![OutboundGroupSnapshot {
            tag: "Proxy".to_string(),
            group_type: "selector".to_string(),
            selected: "🇯🇵 Tokyo-01".to_string(),
            resolved: "🇯🇵 Tokyo-01".to_string(),
            delay_ms: 48,
            selectable: true,
            all: vec!["🇯🇵 Tokyo-01".to_string(), "🇺🇸 US-West".to_string()],
            delays: Some(delays),
            ..Default::default()
        }];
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
    }

    #[test]
    fn slice_a_pages_render_and_platform_guards_hide_winbridge_on_linux_and_macos() {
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

        // Linux MUST hide Windows-only WinBridge controls cleanly even if WinBridge page is forced.
        rt.update(|s, _| {
            s.platform = PlatformKind::Linux;
            s.app_proxy_scope = "win_bridge".to_string();
            s.page = NavPage::WinBridge;
        });
        rt.frame(0.0);
        assert!(rt.find("app-proxy-winbridge-master").is_none());
        assert!(rt.find("app-proxy-tun-master").is_some());

        // macOS MUST also hide Windows-only WinBridge controls.
        rt.update(|s, _| {
            s.platform = PlatformKind::MacOS;
            s.page = NavPage::AppProxy;
        });
        rt.frame(0.0);
        assert!(rt.find("app-proxy-winbridge-master").is_none());
        assert!(rt.find("app-proxy-tun-master").is_some());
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

        let cmd = rx
            .try_recv()
            .expect("expected SaveSettings reclaim command");
        assert!(matches!(
            cmd,
            AppCommand::SaveSettings { ref settings, reload_if_running: true, .. }
            if settings.system_proxy_enabled
        ));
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

        let cmd = rx.try_recv().expect("expected SaveRoutingRule command");
        assert!(matches!(
            cmd,
            AppCommand::SaveRoutingRule(ref rule) if rule.id == 1 && rule.order_index == 1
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
        assert!(rt.find("titlebar-pg-add").is_some());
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

        // 4. AppProxy manual rule button opens PerAppManualRule modal.
        rt.update(|s, _| s.page = NavPage::AppProxy);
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
}
