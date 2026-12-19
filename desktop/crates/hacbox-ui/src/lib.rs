//! `hacbox-ui`: Pure-Rust Rune + `rune-kit` design system foundation for HacBox Desktop.
//!
//! Provides calibrated themes (all 8 HacBox palettes × Light / Carbon Dark / OLED),
//! ZH_CN / ZH_TW / EN i18n with OS locale detection, traffic/latency/timestamp formatters,
//! pure-Rust QR image decoding (`rqrr` + `image`), reusable Prism widgets, and chart wrappers.

#![forbid(unsafe_code)]

pub mod charts;
pub mod editors;
pub mod format;
pub mod i18n;
pub mod landmarks;
pub mod qr;
pub mod theme;
pub mod widgets;

pub use charts::{
    ThroughputChartSpec, TrafficBarChartSpec, TrafficBarEntry, throughput_line_chart,
    throughput_line_chart_static, traffic_bar_chart, traffic_bar_chart_static, traffic_split_bar,
};
pub use editors::{
    AlertTone, TableColumnSpec, TextFieldSpec, chip_row, collapsible_section, dialog_footer_row,
    filter_chip, inline_alert_banner, key_value_row, labeled_password_input, labeled_text_input,
    labeled_textarea, modal_dialog_frame, search_bar, segmented_control, table_data_row,
    table_data_row_static, table_header_row,
};
pub use format::{
    LatencyLevel, country_code_to_flag_emoji, format_bytes, format_bytes_f64, format_country_code,
    format_duration_ms, format_latency_ms, format_speed, format_speed_f64, format_timestamp_date,
    format_timestamp_datetime, format_timestamp_hms, latency_colors, latency_level, mask_ip,
    normalize_country_code, protocol_short_tag,
};
pub use i18n::{
    EN, Locale, ProxyHealthBadge, ResolvedLocale, UiStrings, ZH_CN, ZH_TW, resolve_from_tags,
    resolve_os_locale, strings, strings_for,
};
pub use landmarks::{
    DashboardStyleKind, LandmarkSilhouette, RegionHeaderSpec, RegionLandmarkMeta,
    dashboard_style_card, infer_country_code_from_node_name, landmark_skyline_art,
    protocol_badge_colors, protocol_color_badge, region_header_card, region_landmark_meta,
};
pub use qr::{
    QrDecodeError, decode_qr_first_from_bytes, decode_qr_first_from_rgba, decode_qr_image_bytes,
    decode_qr_luma, decode_qr_rgba,
};
pub use theme::{
    HACBOX_PALETTES, HacRadii, HacTheme, HacTokens, PaletteId, PaletteSpec, ResolvedAppearance,
    ThemeAppearance,
};
pub use widgets::{
    StatusTone, ToastTone, action_bar, confirm_dialog_shell, empty_state, flag_badge,
    hairline_divider, latency_pill, latency_pill_static, metric_tile, page_header, pill_button,
    prism_card, prism_card_clickable, prism_card_padded, progress_bar, protocol_tag, section_title,
    setting_select_row, setting_toggle_row, sidebar_nav_item, status_badge, status_dot,
    toast_banner,
};

#[cfg(test)]
mod tests {
    use std::io::Cursor;

    use image::{ImageFormat, Rgba, RgbaImage};
    use qrcode::{Color as QrColor, QrCode};
    use rune::{Color, Cx, El, Env, Runtime, col, text};
    use rune_kit::{SelectOption, SelectState, root};

    use super::*;

    #[test]
    fn all_eight_palettes_and_three_appearances_build_valid_themes() {
        assert_eq!(HACBOX_PALETTES.len(), 8);
        assert_eq!(PaletteId::ALL.len(), 8);
        assert_eq!(PaletteId::from_index(0), PaletteId::Blue);
        assert_eq!(PaletteId::from_index(7), PaletteId::Graphite);
        assert_eq!(PaletteId::from_index(99), PaletteId::Graphite);
        assert_eq!(PaletteId::from_name("green"), Some(PaletteId::Green));
        assert_eq!(PaletteId::from_name("unknown"), None);

        for palette in PaletteId::ALL {
            for appearance in [
                ResolvedAppearance::Light,
                ResolvedAppearance::Dark,
                ResolvedAppearance::Oled,
            ] {
                let theme = HacTheme::from_resolved(appearance, palette);
                assert_eq!(theme.is_dark(), appearance != ResolvedAppearance::Light);
                assert_eq!(theme.is_oled(), appearance == ResolvedAppearance::Oled);
                assert_eq!(theme.kit.c.page, theme.tokens.page);
                assert_eq!(theme.kit.c.bg_accent, theme.tokens.primary);
                assert_eq!(theme.kit.c.border_focus, theme.tokens.primary);
                if appearance == ResolvedAppearance::Oled {
                    assert_eq!(theme.tokens.page, Color::BLACK);
                }
            }
        }

        // Yellow / Dark Graphite have high luminance and require dark ink on primary.
        assert_eq!(
            PaletteId::Yellow.spec().on_primary(true),
            Color::srgb(0x141416)
        );
        assert_eq!(PaletteId::Blue.spec().on_primary(false), Color::WHITE);

        // Settings mapping honors pure_black_dark under both DARK and SYSTEM(dark).
        let sys_oled = HacTheme::from_settings("SYSTEM", true, 0, true);
        assert!(sys_oled.is_oled());
        let sys_light = HacTheme::from_settings("SYSTEM", true, 0, false);
        assert!(!sys_light.is_dark());
    }

    #[test]
    fn i18n_locale_resolution_and_string_tables() {
        assert_eq!(Locale::from_code("ZH_CN"), Locale::ZhCn);
        assert_eq!(Locale::from_code("zh-TW"), Locale::ZhTw);
        assert_eq!(Locale::from_code("zh-HK"), Locale::ZhTw);
        assert_eq!(Locale::from_code("en-US"), Locale::En);
        assert_eq!(Locale::from_code("SYSTEM"), Locale::System);

        assert_eq!(
            resolve_from_tags(&["zh-Hant-TW", "en-US"]),
            ResolvedLocale::ZhTw
        );
        assert_eq!(resolve_from_tags(&["zh-Hans-CN"]), ResolvedLocale::ZhCn);
        assert_eq!(resolve_from_tags(&["fr-FR", "en-GB"]), ResolvedLocale::En);
        assert_eq!(resolve_from_tags::<&str>(&[]), ResolvedLocale::En);

        for resolved in [
            ResolvedLocale::ZhCn,
            ResolvedLocale::ZhTw,
            ResolvedLocale::En,
        ] {
            let s = strings_for(resolved);
            assert!(!s.nav_dashboard.is_empty());
            assert!(!s.nav_policy_groups.is_empty());
            assert!(!s.dashboard_style_landmark.is_empty());
            assert!(!s.dashboard_style_classic.is_empty());
            assert!(!s.dashboard_style_focus.is_empty());
            assert!(!s.dashboard_style_compact.is_empty());
            assert!(!s.priv_ready_win.is_empty());
            assert!(!s.priv_ready_linux.is_empty());
            assert!(!s.priv_ready_mac.is_empty());
            assert!(!s.tray_quit.is_empty());
            assert_eq!(s.accent_color_names.len(), 8);
            assert!(s.nodes_count(5).contains('5'));
            assert!(s.exported_all_nodes(3, 1).contains('3'));
            assert!(s.sync_config_toast("git", 7890).contains("7890"));
            assert_eq!(s.system_proxy_badge(ProxyHealthBadge::Ok), None);
            assert!(
                s.system_proxy_badge(ProxyHealthBadge::ExternalTakeover)
                    .is_some()
            );
        }

        assert_eq!(ZH_CN.preset_rule_name("Private & LAN Direct"), "局域网直连");
        assert_eq!(
            ZH_TW.preset_rule_name("Private & LAN Direct"),
            "區域網路直連"
        );
        assert_eq!(
            EN.preset_rule_name("Private & LAN Direct"),
            "Private & LAN Direct"
        );
    }

    #[test]
    fn formatters_match_hacbox_rules() {
        assert_eq!(format_bytes(0), "0 B");
        assert_eq!(format_bytes(512), "512 B");
        assert_eq!(format_bytes(1024), "1.00 KB");
        assert_eq!(format_bytes(15 * 1024), "15.0 KB");
        assert_eq!(format_bytes(256 * 1024), "256 KB");
        assert_eq!(format_bytes(1024 * 1024 * 1024), "1.00 GB");
        assert_eq!(format_bytes_f64(-10.0), "0 B");
        assert_eq!(format_bytes_f64(f64::NAN), "0 B");
        assert_eq!(format_speed(2048), "2.00 KB/s");

        assert_eq!(format_duration_ms(0), "00:00");
        assert_eq!(format_duration_ms(65_000), "01:05");
        assert_eq!(format_duration_ms(3_661_000), "01:01:01");

        assert_eq!(latency_level(-1), LatencyLevel::Unknown);
        assert_eq!(latency_level(0), LatencyLevel::Timeout);
        assert_eq!(latency_level(85), LatencyLevel::Good);
        assert_eq!(latency_level(350), LatencyLevel::Moderate);
        assert_eq!(latency_level(920), LatencyLevel::Slow);
        assert_eq!(format_latency_ms(-1, "Timeout"), "--");
        assert_eq!(format_latency_ms(0, "Timeout"), "Timeout");
        assert_eq!(format_latency_ms(42, "Timeout"), "42ms");

        assert_eq!(format_timestamp_date(0), "--");
        // 2026-01-02T03:04:05Z = 1767323045 seconds
        assert_eq!(format_timestamp_date(1_767_323_045_000), "2026-01-02");
        assert_eq!(format_timestamp_hms(1_767_323_045_000), "03:04:05");
        assert_eq!(
            format_timestamp_datetime(1_767_323_045_000),
            "2026-01-02 03:04:05"
        );

        assert_eq!(mask_ip(""), "--");
        assert_eq!(mask_ip("192.168.1.42"), "192.168.•••.42");
        assert_eq!(mask_ip("2001:db8:85a3::8a2e:370:7334"), "2001:••••:7334");

        assert_eq!(format_country_code("uk"), "GB");
        assert_eq!(format_country_code("hk"), "HK");
        assert_eq!(format_country_code("invalid"), "--");
        assert_eq!(country_code_to_flag_emoji("JP"), "🇯🇵");
        assert_eq!(country_code_to_flag_emoji("bad"), "🌐");

        assert_eq!(protocol_short_tag("HYSTERIA2"), "HY2");
        assert_eq!(protocol_short_tag("shadowsocks"), "SS");
        assert_eq!(protocol_short_tag("WIREGUARD"), "WG");
        assert_eq!(protocol_short_tag("CUSTOM"), "JSON");
    }

    fn render_qr_rgba(payload: &str, dark: [u8; 4], light: [u8; 4]) -> RgbaImage {
        let code = QrCode::new(payload.as_bytes()).expect("encode qr");
        let quiet = 4usize;
        let scale = 6usize;
        let side = code.width();
        let img_side = ((side + quiet * 2) * scale) as u32;
        let mut img = RgbaImage::from_pixel(img_side, img_side, Rgba(light));
        for y in 0..side {
            for x in 0..side {
                if code[(x, y)] == QrColor::Dark {
                    let px = ((x + quiet) * scale) as u32;
                    let py = ((y + quiet) * scale) as u32;
                    for dy in 0..scale as u32 {
                        for dx in 0..scale as u32 {
                            img.put_pixel(px + dx, py + dy, Rgba(dark));
                        }
                    }
                }
            }
        }
        img
    }

    #[test]
    fn qr_decodes_rgba_png_jpeg_transparent_and_inverted() {
        let uri =
            "vless://11111111-2222-3333-4444-555555555555@example.com:443?security=reality#HK-01";

        // 1. Standard black-on-white RGBA + PNG + JPEG
        let img = render_qr_rgba(uri, [0, 0, 0, 255], [255, 255, 255, 255]);
        assert_eq!(
            decode_qr_first_from_rgba(img.width(), img.height(), img.as_raw()).unwrap(),
            uri
        );

        let mut png_bytes = Vec::new();
        img.write_to(&mut Cursor::new(&mut png_bytes), ImageFormat::Png)
            .unwrap();
        assert_eq!(decode_qr_first_from_bytes(&png_bytes).unwrap(), uri);

        let mut jpg_bytes = Vec::new();
        image::DynamicImage::ImageRgba8(img)
            .to_rgb8()
            .write_to(&mut Cursor::new(&mut jpg_bytes), ImageFormat::Jpeg)
            .unwrap();
        assert_eq!(decode_qr_first_from_bytes(&jpg_bytes).unwrap(), uri);

        // 2. Transparent background QR (alpha=0 light modules composited onto white)
        let trans = render_qr_rgba(uri, [12, 12, 14, 255], [0, 0, 0, 0]);
        assert_eq!(
            decode_qr_first_from_rgba(trans.width(), trans.height(), trans.as_raw()).unwrap(),
            uri
        );

        // 3. Dark-mode inverted QR (white modules on black background)
        let inverted = render_qr_rgba(uri, [255, 255, 255, 255], [10, 10, 11, 255]);
        assert_eq!(
            decode_qr_first_from_rgba(inverted.width(), inverted.height(), inverted.as_raw())
                .unwrap(),
            uri
        );

        // 4. Error paths
        assert!(matches!(
            decode_qr_rgba(0, 10, &[]),
            Err(QrDecodeError::EmptyDimensions)
        ));
        assert!(matches!(
            decode_qr_rgba(4, 4, &[0u8; 8]),
            Err(QrDecodeError::BufferSizeMismatch { .. })
        ));
        assert!(matches!(
            decode_qr_image_bytes(b"not an image"),
            Err(QrDecodeError::InvalidImage(_))
        ));
        let blank = vec![255u8; 64 * 64 * 4];
        assert_eq!(
            decode_qr_rgba(64, 64, &blank),
            Err(QrDecodeError::NoQrFound)
        );
    }

    #[derive(Default)]
    struct WidgetTestState {
        tab: usize,
        tun_enabled: bool,
        mode: String,
        mode_select: SelectState,
        confirm_open: bool,
        confirmed: bool,
        toast_visible: bool,
        ping_clicks: usize,
        hovered_point: Option<usize>,
    }

    fn widget_showcase_view(s: &WidgetTestState, cx: &mut Cx<WidgetTestState>) -> El {
        let theme = HacTheme::new(ThemeAppearance::System, PaletteId::Blue, cx.system_dark());
        let tr = strings_for(ResolvedLocale::En);
        let mut layer = Vec::new();

        let mode_options = [
            SelectOption::new("rule", tr.mode_rule),
            SelectOption::new("global", tr.mode_global),
            SelectOption::new("direct", tr.mode_direct),
        ];

        let header = page_header(
            &theme,
            tr.nav_dashboard,
            Some(tr.status_connected),
            vec![
                status_badge(&theme, tr.status_connected, StatusTone::Success),
                pill_button(
                    &theme,
                    "open-confirm",
                    tr.delete,
                    true,
                    false,
                    |s: &mut WidgetTestState| s.confirm_open = true,
                ),
            ],
        );

        let nav = sidebar_nav_item(
            &theme,
            "nav-proxies",
            "P",
            tr.nav_proxies,
            Some("12"),
            s.tab == 1,
            false,
            |s: &mut WidgetTestState| s.tab = 1,
        );

        let toggle = setting_toggle_row(
            &theme,
            "tun-switch",
            tr.tun_mode,
            Some(tr.priv_ready_win),
            s.tun_enabled,
            false,
            |s: &mut WidgetTestState| s.tun_enabled = !s.tun_enabled,
        );

        let select = setting_select_row(
            &theme,
            "mode-select",
            tr.outbound_mode,
            None,
            &mode_options,
            Some(s.mode.as_str()),
            &s.mode_select,
            |s: &mut WidgetTestState| &mut s.mode_select,
            |s: &mut WidgetTestState, id, _| s.mode = id.to_owned(),
            &mut layer,
        );

        let metrics = rune::row()
            .w_full()
            .gap(12.0)
            .child(metric_tile(
                &theme,
                tr.network_speed,
                format_speed(1_500_000),
                Some("↑ 240 KB/s"),
                Some(theme.tokens.primary),
            ))
            .child(metric_tile(
                &theme,
                tr.active_connections,
                "18",
                Some(tr.tap_to_inspect),
                None,
            ));

        let badges = action_bar(
            &theme,
            vec![
                flag_badge(&theme, "JP"),
                protocol_tag(&theme, "HYSTERIA2"),
                latency_pill(
                    &theme,
                    "ping-btn",
                    48,
                    false,
                    tr.timeout,
                    Some(|s: &mut WidgetTestState| s.ping_clicks += 1),
                ),
            ],
            vec![latency_pill_static(&theme, 0, tr.timeout)],
        );

        let timestamps = vec!["10:00".into(), "10:05".into(), "10:10".into()];
        let dl = [120_000.0_f32, 480_000.0, 920_000.0];
        let ul = [24_000.0_f32, 68_000.0, 110_000.0];
        let throughput = throughput_line_chart(
            &theme,
            &ThroughputChartSpec {
                key: "live-speed",
                label: tr.traffic_live_throughput_title,
                timestamps: &timestamps,
                download_bps: &dl,
                upload_bps: &ul,
                download_label: tr.traffic_download_label,
                upload_label: tr.traffic_upload_label,
                height: 110.0,
                hovered: s.hovered_point,
            },
            |s: &mut WidgetTestState, idx| s.hovered_point = idx,
        );

        let bar_entries = [
            TrafficBarEntry::new("Chrome", 520_000_000),
            TrafficBarEntry::new("Code", 180_000_000),
        ];
        let app_bars = traffic_bar_chart_static(
            &theme,
            &TrafficBarChartSpec {
                key: "app-bars",
                label: tr.traffic_tab_apps,
                entries: &bar_entries,
                horizontal: true,
                height: 100.0,
                color: None,
                hovered: None,
            },
        );

        let split = traffic_split_bar(
            &theme,
            700_000_000,
            300_000_000,
            tr.traffic_proxy_split_label,
            tr.traffic_direct_split_label,
        );

        confirm_dialog_shell(
            &theme,
            "reset-confirm",
            "Reset history?",
            "Clears saved traffic totals.",
            tr.confirm,
            tr.cancel,
            true,
            s.confirm_open,
            Some(
                text("This cannot be undone.")
                    .font(theme.kit.ty.small)
                    .color(theme.tokens.text_muted),
            ),
            |s: &mut WidgetTestState| {
                s.confirmed = true;
                s.confirm_open = false;
            },
            |s: &mut WidgetTestState| s.confirm_open = false,
            &mut layer,
        );

        if s.toast_visible {
            layer.push(toast_banner(
                &theme,
                "copied-toast",
                tr.copied,
                ToastTone::Success,
                |s: &mut WidgetTestState| s.toast_visible = false,
            ));
        }

        let card = prism_card(
            &theme,
            vec![
                section_title(&theme, tr.settings_core, None),
                toggle,
                hairline_divider(&theme),
                select,
                progress_bar(&theme, 0.65, true),
                badges,
                throughput,
                app_bars,
                split,
                empty_state(&theme, tr.no_nodes_yet, tr.no_nodes_hint, None),
            ],
        );

        let main = col()
            .w_full()
            .h_full()
            .padding(16.0)
            .gap(12.0)
            .fill(theme.tokens.page)
            .child(header)
            .child(nav)
            .child(metrics)
            .child(card);

        root(main, layer)
    }

    #[test]
    fn headless_runtime_renders_and_interacts_with_all_widgets_and_charts() {
        let initial = WidgetTestState {
            mode: "rule".to_owned(),
            toast_visible: true,
            ..Default::default()
        };
        let env = Env {
            system_dark: true,
            scale: 1.0,
        };
        let mut rt = Runtime::new(initial, widget_showcase_view, (1024.0, 1200.0), env);
        rt.frame(0.0);

        // 1. Sidebar nav click
        let (x, y) = rt.find("nav-proxies").expect("nav-proxies laid out");
        rt.pointer_down(x, y);
        rt.pointer_up(x, y);
        rt.frame(1.0 / 60.0);
        assert_eq!(rt.state.tab, 1);

        // 2. Setting toggle switch click
        let (x, y) = rt.find("tun-switch").expect("tun-switch laid out");
        rt.pointer_down(x, y);
        rt.pointer_up(x, y);
        rt.frame(1.0 / 60.0);
        assert!(rt.state.tun_enabled);

        // 3. Latency pill click
        let (x, y) = rt.find("ping-btn").expect("ping-btn laid out");
        rt.pointer_down(x, y);
        rt.pointer_up(x, y);
        rt.frame(1.0 / 60.0);
        assert_eq!(rt.state.ping_clicks, 1);

        // 4. Open modal confirm dialog & confirm
        let (x, y) = rt.find("open-confirm").expect("open-confirm laid out");
        rt.pointer_down(x, y);
        rt.pointer_up(x, y);
        rt.frame(1.0 / 60.0);
        assert!(rt.state.confirm_open);

        let (x, y) = rt
            .find("reset-confirm-confirm")
            .expect("confirm button laid out in dialog");
        rt.pointer_down(x, y);
        rt.pointer_up(x, y);
        rt.frame(1.0 / 60.0);
        assert!(rt.state.confirmed);
        assert!(!rt.state.confirm_open);

        // 5. Open setting_select_row dropdown & pick "global"
        let (x, y) = rt
            .find("mode-select-trigger")
            .expect("mode-select trigger laid out");
        rt.pointer_down(x, y);
        rt.pointer_up(x, y);
        rt.frame(1.0 / 60.0);
        assert!(rt.state.mode_select.is_open());

        let (x, y) = rt
            .find("mode-select-option-global")
            .expect("global select option laid out");
        rt.pointer_down(x, y);
        rt.pointer_up(x, y);
        rt.frame(1.0 / 60.0);
        assert_eq!(rt.state.mode, "global");
        assert!(!rt.state.mode_select.is_open());
    }

    #[test]
    fn landmark_inference_styles_and_protocol_colors() {
        assert_eq!(DashboardStyleKind::ALL.len(), 4);
        assert_eq!(
            DashboardStyleKind::from_id("CLASSIC"),
            DashboardStyleKind::Bento
        );
        assert_eq!(
            DashboardStyleKind::from_id("BENTO"),
            DashboardStyleKind::Bento
        );
        assert_eq!(
            DashboardStyleKind::from_id("FOCUS"),
            DashboardStyleKind::Minimal
        );
        assert_eq!(
            DashboardStyleKind::from_id("MINIMAL"),
            DashboardStyleKind::Minimal
        );
        assert_eq!(
            DashboardStyleKind::from_id("COMPACT"),
            DashboardStyleKind::Compact
        );
        assert_eq!(
            DashboardStyleKind::from_id("LANDMARK"),
            DashboardStyleKind::Landmark
        );
        assert_eq!(DashboardStyleKind::Bento.label(&EN), "Classic Cards");

        assert_eq!(
            infer_country_code_from_node_name("🇭🇰 Hong Kong IEPL 01"),
            Some("HK")
        );
        assert_eq!(infer_country_code_from_node_name("🇯🇵 Tokyo-03"), Some("JP"));
        assert_eq!(
            infer_country_code_from_node_name("新加坡 狮城 02"),
            Some("SG")
        );
        assert_eq!(
            infer_country_code_from_node_name("Los Angeles US-01"),
            Some("US")
        );
        assert_eq!(
            infer_country_code_from_node_name("UK London BGP"),
            Some("GB")
        );
        // Word-boundary guard: "Custom Node" must not match "us".
        assert_eq!(infer_country_code_from_node_name("Custom Relay"), None);

        assert_eq!(
            region_landmark_meta("JP").silhouette,
            LandmarkSilhouette::MountFuji
        );
        assert_eq!(
            region_landmark_meta("US").silhouette,
            LandmarkSilhouette::GoldenGate
        );
        assert_eq!(region_landmark_meta("ZZ").code, "WORLD");

        let dark = HacTheme::from_resolved(ResolvedAppearance::Dark, PaletteId::Blue);
        let light = HacTheme::from_resolved(ResolvedAppearance::Light, PaletteId::Blue);
        let (vless_fg, vless_bg) = protocol_badge_colors(&dark, "VLESS");
        let (hy2_fg, _) = protocol_badge_colors(&dark, "HYSTERIA2");
        assert_ne!(vless_fg, hy2_fg);
        assert!(vless_bg.a > 0.0 && vless_bg.a < 0.5);
        assert_ne!(
            protocol_badge_colors(&dark, "VLESS").0,
            protocol_badge_colors(&light, "VLESS").0
        );
    }

    #[derive(Default)]
    struct EditorShowcaseState {
        search: rune::TextEdit,
        host: rune::TextEdit,
        secret: rune::TextEdit,
        raw_json: rune::TextEdit,
        seg: usize,
        chip_active: bool,
        section_open: bool,
        modal_open: bool,
        selected_row: Option<usize>,
        style: DashboardStyleKind,
    }

    fn editor_showcase_view(s: &EditorShowcaseState, cx: &mut Cx<EditorShowcaseState>) -> El {
        let theme = HacTheme::new(ThemeAppearance::Dark, PaletteId::Purple, cx.system_dark());
        let tr = strings_for(ResolvedLocale::En);
        let mut layer = Vec::new();

        let cols = [
            TableColumnSpec::flex("Host", 1.5),
            TableColumnSpec::fixed("Protocol", 80.0),
            TableColumnSpec::fixed_right("Latency", 80.0),
        ];

        let region = region_header_card(
            &theme,
            &RegionHeaderSpec {
                country_code: "JP",
                title: "Tokyo-01",
                subtitle: "203.0.113.42 · VLESS",
                connected: true,
                locale: ResolvedLocale::En,
            },
            vec![protocol_color_badge(&theme, "VLESS")],
        );

        let styles = rune::row()
            .w_full()
            .gap(8.0)
            .child(dashboard_style_card(
                &theme,
                DashboardStyleKind::Landmark,
                DashboardStyleKind::Landmark.label(tr),
                s.style == DashboardStyleKind::Landmark,
                "style-landmark",
                |s: &mut EditorShowcaseState| s.style = DashboardStyleKind::Landmark,
            ))
            .child(dashboard_style_card(
                &theme,
                DashboardStyleKind::Bento,
                DashboardStyleKind::Bento.label(tr),
                s.style == DashboardStyleKind::Bento,
                "style-bento",
                |s: &mut EditorShowcaseState| s.style = DashboardStyleKind::Bento,
            ));

        let form = prism_card(
            &theme,
            vec![
                search_bar(
                    &theme,
                    "node-search",
                    tr.search_placeholder,
                    &s.search,
                    |s: &mut EditorShowcaseState| &mut s.search,
                ),
                labeled_text_input(
                    &theme,
                    &TextFieldSpec::new("host-field", tr.node_server_label)
                        .placeholder("example.com")
                        .mono(),
                    &s.host,
                    |s: &mut EditorShowcaseState| &mut s.host,
                ),
                labeled_password_input(
                    &theme,
                    &TextFieldSpec::new("secret-field", tr.controller_secret).placeholder("secret"),
                    &s.secret,
                    false,
                    |s: &mut EditorShowcaseState| &mut s.secret,
                ),
                labeled_textarea(
                    &theme,
                    "json-field",
                    tr.overrides_editor_title,
                    "{}",
                    Some(tr.overrides_editor_hint),
                    3,
                    &s.raw_json,
                    |s: &mut EditorShowcaseState| &mut s.raw_json,
                ),
                segmented_control(
                    &theme,
                    "mode-seg",
                    &[tr.mode_rule, tr.mode_global, tr.mode_direct],
                    s.seg,
                    true,
                    |s: &mut EditorShowcaseState, idx, _| s.seg = idx,
                ),
                chip_row(vec![filter_chip(
                    &theme,
                    "chip-proxy",
                    tr.filter_proxy,
                    Some(4),
                    s.chip_active,
                    |s: &mut EditorShowcaseState| s.chip_active = !s.chip_active,
                )]),
                key_value_row(&theme, tr.controller_address, "127.0.0.1:9090", true, None),
                inline_alert_banner(
                    &theme,
                    AlertTone::Warning,
                    Some(tr.win_bridge_waiting_tag),
                    tr.win_bridge_waiting_hint,
                    None,
                ),
                collapsible_section(
                    &theme,
                    "tls-section",
                    tr.node_tls_section,
                    s.section_open,
                    None,
                    vec![
                        text("TLS details")
                            .font(theme.kit.ty.small)
                            .color(theme.tokens.text_muted),
                    ],
                    |s: &mut EditorShowcaseState| s.section_open = !s.section_open,
                ),
                table_header_row(&theme, &cols),
                table_data_row(
                    &theme,
                    "row-0",
                    &cols,
                    vec![
                        text("jp-01.example.com")
                            .font(theme.kit.ty.ui)
                            .color(theme.tokens.text),
                        protocol_color_badge(&theme, "HYSTERIA2"),
                        latency_pill_static(&theme, 62, tr.timeout),
                    ],
                    s.selected_row == Some(0),
                    false,
                    Some(|s: &mut EditorShowcaseState| s.selected_row = Some(0)),
                ),
                table_data_row_static(
                    &theme,
                    "row-1",
                    &cols,
                    vec![
                        text("sg-02.example.com")
                            .font(theme.kit.ty.ui)
                            .color(theme.tokens.text),
                        protocol_color_badge(&theme, "TUIC"),
                        latency_pill_static(&theme, 94, tr.timeout),
                    ],
                    true,
                ),
                pill_button(
                    &theme,
                    "open-editor-modal",
                    tr.edit_node,
                    true,
                    false,
                    |s: &mut EditorShowcaseState| s.modal_open = true,
                ),
            ],
        );

        modal_dialog_frame(
            &theme,
            "node-modal",
            tr.edit_node,
            Some(tr.overrides_editor_hint),
            480.0,
            None,
            s.modal_open,
            vec![
                text("Modal body")
                    .font(theme.kit.ty.ui)
                    .color(theme.tokens.text),
            ],
            vec![pill_button(
                &theme,
                "modal-done",
                tr.done,
                true,
                false,
                |s: &mut EditorShowcaseState| s.modal_open = false,
            )],
            |s: &mut EditorShowcaseState| s.modal_open = false,
            &mut layer,
        );

        let page = col()
            .w_full()
            .h_full()
            .padding(16.0)
            .gap(12.0)
            .fill(theme.tokens.page)
            .child(region)
            .child(styles)
            .child(form);

        root(page, layer)
    }

    #[test]
    fn headless_runtime_exercises_editors_modals_tables_and_landmarks() {
        let env = Env {
            system_dark: true,
            scale: 1.0,
        };
        let mut rt = Runtime::new(
            EditorShowcaseState::default(),
            editor_showcase_view,
            (960.0, 1400.0),
            env,
        );
        rt.frame(0.0);

        // 1. Dashboard style selector click
        let (x, y) = rt.find("style-bento").expect("style-bento laid out");
        rt.pointer_down(x, y);
        rt.pointer_up(x, y);
        rt.frame(1.0 / 60.0);
        assert_eq!(rt.state.style, DashboardStyleKind::Bento);

        // 2. Filter chip click
        let (x, y) = rt.find("chip-proxy").expect("chip-proxy laid out");
        rt.pointer_down(x, y);
        rt.pointer_up(x, y);
        rt.frame(1.0 / 60.0);
        assert!(rt.state.chip_active);

        // 3. Collapsible disclosure toggle
        let (x, y) = rt
            .find("tls-section-trigger")
            .expect("tls-section trigger laid out");
        rt.pointer_down(x, y);
        rt.pointer_up(x, y);
        rt.frame(1.0 / 60.0);
        assert!(rt.state.section_open);

        // 4. Table data row selection
        let (x, y) = rt.find("row-0").expect("table row-0 laid out");
        rt.pointer_down(x, y);
        rt.pointer_up(x, y);
        rt.frame(1.0 / 60.0);
        assert_eq!(rt.state.selected_row, Some(0));

        // 5. Open modal_dialog_frame and dismiss via footer action
        let (x, y) = rt
            .find("open-editor-modal")
            .expect("open-editor-modal laid out");
        rt.pointer_down(x, y);
        rt.pointer_up(x, y);
        rt.frame(1.0 / 60.0);
        assert!(rt.state.modal_open);

        let (x, y) = rt.find("modal-done").expect("modal-done button laid out");
        rt.pointer_down(x, y);
        rt.pointer_up(x, y);
        rt.frame(1.0 / 60.0);
        assert!(!rt.state.modal_open);
    }
}
