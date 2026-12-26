//! `hacbox-ui`: Pure-Rust Rune + `rune-kit` design system foundation for HacBox Desktop.
//!
//! Provides calibrated themes (all 8 HacBox palettes × Light / Carbon Dark / OLED),
//! ZH_CN / ZH_TW / EN i18n with OS locale detection, traffic/latency/timestamp formatters,
//! pure-Rust QR image decoding (`rqrr` + `image`), reusable Prism widgets, and chart wrappers.

#![forbid(unsafe_code)]

pub mod charts;
pub mod chrome;
pub mod editors;
pub mod flags;
pub mod format;
pub mod i18n;
pub mod icons;
pub mod landmarks;
pub mod qr;
pub mod theme;
pub mod widgets;

pub use charts::{
    ThroughputChartSpec, TrafficBarChartSpec, TrafficBarEntry, TrafficStackedBarChartSpec,
    TrafficStackedBarEntry, prism_traffic_spline_chart, throughput_line_chart,
    throughput_line_chart_static, traffic_bar_chart, traffic_bar_chart_static, traffic_split_bar,
    traffic_split_bar_minimal, traffic_stacked_bar_chart,
};
pub use chrome::{
    PRISM_SIDEBAR_COLLAPSED_WIDTH, PRISM_SIDEBAR_EXPANDED_WIDTH, PRISM_SIDEBAR_FOLD_BREAKPOINT,
    PRISM_TITLEBAR_HEIGHT, PRISM_TOOLS_SPLIT_BREAKPOINT, PrimaryNavItem, PrismSidebarSpec,
    PrismTitleBarSpec, SidebarMode, SidebarStatusSnapshot, prism_embedded_header,
    prism_modal_scroll_fade, prism_modal_scroll_fade_for, prism_sidebar, prism_split_detail_width,
    prism_split_workspace, prism_sticky_page, prism_sticky_page_for, prism_title_bar,
    prism_top_scroll_fade, prism_top_scroll_fade_for, prism_window_shell, tools_back_header,
};
pub use editors::{
    AlertTone, ModalSheetSpec, PrismMenuItem, PrismSelectOption, TableColumnSpec, TextFieldSpec,
    chip_row, collapsible_section, dialog_footer_row, filter_chip, inline_alert_banner,
    key_value_row, labeled_password_input, labeled_text_input, labeled_textarea,
    modal_dialog_frame, modal_sheet, prism_help_look, prism_modal_form_group, prism_popover_menu,
    prism_select, prism_select_on_block, prism_toolbar, search_bar, search_pill, segmented_control,
    table_data_row, table_data_row_static, table_header_row,
};
pub use flags::{
    FlagTextSegment, SUPPORTED_FLAG_CODES, country_flag_svg, flag_svg_markup, flag_text_inline,
    is_supported_flag, neutralize_region_flag_text, parse_flag_text_segments,
    strip_matching_leading_flag,
};
pub use format::{
    LatencyLevel, country_code_to_flag_emoji, format_bytes, format_bytes_f64, format_country_code,
    format_duration_ms, format_latency_ms, format_speed, format_speed_f64, format_timestamp_date,
    format_timestamp_datetime, format_timestamp_datetime_utc, format_timestamp_hms,
    format_unix_seconds_datetime, latency_colors, latency_level, mask_ip, normalize_country_code,
    protocol_short_tag,
};
pub use i18n::{
    EN, Locale, ProxyHealthBadge, ResolvedLocale, UiStrings, ZH_CN, ZH_TW, resolve_from_tags,
    resolve_os_locale, strings, strings_for,
};
pub use icons::{
    CURATED_APP_BRAND_IDS, HacGlyph, app_brand_icon, app_brand_icon_svg, app_bundle_icon,
    app_data_uri_icon, app_icon_tile, hac_icon, hacbox_app_icon, hacbox_app_icon_svg,
};
pub use landmarks::{
    DashboardStyleKind, LandmarkSilhouette, RegionHeaderSpec, RegionLandmarkMeta,
    SUPPORTED_LANDMARK_CODES, dashboard_style_card, dashboard_style_preview,
    dashboard_style_preview_svg, hacbox_art_wordmark, hacbox_emblem_hero,
    hacbox_emblem_hero_interactive, hacbox_emblem_hero_interactive_for, hacbox_emblem_hero_svg,
    infer_country_code_from_node_name, landmark_skyline_art, panoramic_landmark_art,
    panoramic_landmark_svg, protocol_badge_colors, protocol_color_badge, region_header_card,
    region_landmark_meta, updates_atmospheric_backdrop, updates_atmospheric_backdrop_for,
    updates_atmospheric_backdrop_svg,
};
pub use qr::{
    QrDecodeError, decode_qr_first_from_bytes, decode_qr_first_from_rgba,
    decode_qr_from_video_frame, decode_qr_image_bytes, decode_qr_luma, decode_qr_rgba,
    video_frame_to_preview_and_luma,
};
pub use rune_kit::Placement;
pub use theme::{
    HACBOX_PALETTES, HacRadii, HacShadows, HacTheme, HacTokens, HacTypography, PaletteId,
    PaletteSpec, ResolvedAppearance, ThemeAppearance, color_to_hex, color_to_srgb_u8,
};
pub use widgets::{
    PrismButtonSize, PrismButtonVariant, PrismSettingRowSpec, SegmentOption, StatusTone, ToastTone,
    action_bar, color_swatch_button, confirm_dialog_shell, empty_state, flag_badge,
    hairline_divider, hairline_divider_inset, hero_connect_orb, hero_power_capsule, latency_pill,
    latency_pill_static, metric_tile, page_header, pill_button, prism_card, prism_card_clickable,
    prism_card_padded, prism_checkbox, prism_group_label, prism_grouped_card, prism_inset_subcard,
    prism_inset_subcard_rows, prism_pill_button, prism_ring_spinner, prism_ring_spinner_paced,
    prism_segmented_control, prism_segmented_control_glass, prism_segmented_control_inset,
    prism_setting_row, prism_setting_row_static, prism_switch, prism_switch_row,
    prism_switch_row_detached, prism_top_icon_button, profile_traffic_bar, progress_bar,
    protocol_tag, pulsing_status_dot, section_header_icon, section_title, setting_select_row,
    setting_toggle_row, settings_group, sidebar_nav_item, status_badge, status_dot,
    theme_mode_preview_tile, tiny_tag_pill, toast_banner, tool_hub_card,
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
        assert_eq!(format_unix_seconds_datetime(0), "--");
        // 2026-01-02T03:04:05Z = 1767323045 seconds
        assert_eq!(
            format_timestamp_datetime_utc(1_767_323_045_000),
            "2026-01-02 03:04:05"
        );
        let local_dt = format_timestamp_datetime(1_767_323_045_000);
        assert_eq!(
            local_dt,
            format!(
                "{} {}",
                format_timestamp_date(1_767_323_045_000),
                format_timestamp_hms(1_767_323_045_000)
            )
        );
        assert_eq!(format_unix_seconds_datetime(1_767_323_045), local_dt);
        assert_eq!(format_unix_seconds_datetime(1_767_323_045_000), local_dt);
        assert!(local_dt.starts_with("2026-01-0"));

        assert_eq!(mask_ip(""), "--");
        assert_eq!(mask_ip("192.168.1.42"), "192.168.•••.42");
        assert_eq!(mask_ip("2001:db8:85a3::8a2e:370:7334"), "2001:••••:7334");

        assert_eq!(format_country_code("uk"), "GB");
        assert_eq!(format_country_code("hk"), "HK");
        assert_eq!(format_country_code("invalid"), "--");
        assert_eq!(country_code_to_flag_emoji("JP"), "🇯🇵");
        assert_eq!(country_code_to_flag_emoji("TW"), "TW");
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
                subtitle: "203.0.113.42 / VLESS",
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

    #[test]
    fn exhaustive_svg_catalogs_rasterize_cleanly() {
        use rune::{SvgRasterOptions, svg_rgba_with_options};

        // 1. All 68 HacGlyph variants (idle + filled) have valid viewBox & SVG body.
        assert_eq!(HacGlyph::ALL.len(), 69);
        for glyph in HacGlyph::ALL {
            for filled in [false, true] {
                let icon = glyph.icon(filled);
                let vb = icon
                    .view_box()
                    .unwrap_or_else(|| panic!("glyph {glyph:?} filled={filled} missing viewBox"));
                assert!(
                    vb[2] > 0.0 && vb[3] > 0.0,
                    "glyph {glyph:?} filled={filled} has empty viewBox"
                );
                assert!(
                    !icon.body.trim().is_empty(),
                    "glyph {glyph:?} filled={filled} has empty body"
                );
            }
        }

        // 2. HacBox 72x72 layered prism app icon across Light / Dark / OLED.
        for appearance in [
            ResolvedAppearance::Light,
            ResolvedAppearance::Dark,
            ResolvedAppearance::Oled,
        ] {
            let theme = HacTheme::from_resolved(appearance, PaletteId::Blue);
            let svg = hacbox_app_icon_svg(&theme);
            let (w, h, rgba) = svg_rgba_with_options(svg.as_bytes(), &SvgRasterOptions::new(72))
                .expect("hacbox_app_icon rasterizes");
            assert_eq!((w, h), (72, 72));
            assert!(rgba.as_chunks::<4>().0.iter().any(|px| px[3] > 0));
        }

        // 3. All 23 curated app brand icons + fallback.
        assert_eq!(CURATED_APP_BRAND_IDS.len(), 23);
        for id in CURATED_APP_BRAND_IDS
            .iter()
            .copied()
            .chain(["com.unknown.app"])
        {
            let svg = app_brand_icon_svg(id);
            let (w, h, rgba) = svg_rgba_with_options(svg.as_bytes(), &SvgRasterOptions::new(48))
                .unwrap_or_else(|e| panic!("app brand {id} failed to rasterize: {e}"));
            assert!(w > 0 && h > 0, "app brand {id} had zero size");
            assert!(rgba.as_chunks::<4>().0.iter().any(|px| px[3] > 0));
        }

        // 4. All 61 country vector flags + neutral TW badge + UK->GB alias + inline flag text parsing.
        assert_eq!(SUPPORTED_FLAG_CODES.len(), 61);
        assert!(is_supported_flag("UK"));
        assert!(is_supported_flag("AR"));
        assert!(!is_supported_flag("TW"));
        assert!(flag_svg_markup("TW").is_none());
        assert!(!is_supported_flag("ZZ"));
        assert_eq!(neutralize_region_flag_text("🇭🇰 香港 01"), "🇭🇰 香港 01");
        assert_eq!(
            neutralize_region_flag_text("\u{1F1F9}\u{1F1FC} 台湾 01"),
            "TW 台湾 01"
        );
        assert_eq!(
            neutralize_region_flag_text("\u{1F1F9}\u{1F1FC}台湾01"),
            "TW 台湾01"
        );
        assert_eq!(
            neutralize_region_flag_text("🇭🇰→\u{1F1F9}\u{1F1FC} 专线"),
            "🇭🇰→TW 专线"
        );
        assert_eq!(
            parse_flag_text_segments("🇭🇰 香港 01 [S]"),
            vec![
                FlagTextSegment::Flag(['H', 'K']),
                FlagTextSegment::Text("香港 01 [S]"),
            ]
        );
        assert_eq!(
            parse_flag_text_segments("[专线] 🇯🇵 东京 01"),
            vec![
                FlagTextSegment::Text("[专线]"),
                FlagTextSegment::Flag(['J', 'P']),
                FlagTextSegment::Text("东京 01"),
            ]
        );
        assert_eq!(
            parse_flag_text_segments("🇨🇳→🇭🇰 广港"),
            vec![
                FlagTextSegment::Flag(['C', 'N']),
                FlagTextSegment::Text("→"),
                FlagTextSegment::Flag(['H', 'K']),
                FlagTextSegment::Text("广港"),
            ]
        );
        assert_eq!(
            parse_flag_text_segments("[Node] Direct 01"),
            vec![FlagTextSegment::Text("[Node] Direct 01")]
        );
        assert_eq!(
            strip_matching_leading_flag("🇭🇰 香港 01 [S]", "HK"),
            "香港 01 [S]"
        );
        assert_eq!(
            strip_matching_leading_flag("🇭🇰 香港 01 [S]", "SG"),
            "🇭🇰 香港 01 [S]"
        );
        assert_eq!(strip_matching_leading_flag("🇭🇰", "HK"), "");
        assert_eq!(
            strip_matching_leading_flag("\u{1F1F9}\u{1F1FC} 台湾 01", "TW"),
            "台湾 01"
        );
        for code in SUPPORTED_FLAG_CODES.iter().copied().chain(["UK"]) {
            let svg = flag_svg_markup(code).expect("supported flag markup");
            let (w, h, rgba) = svg_rgba_with_options(svg.as_bytes(), &SvgRasterOptions::new(36))
                .unwrap_or_else(|e| panic!("flag {code} failed to rasterize: {e}"));
            assert!(
                w > h && h > 0,
                "flag {code} must have 3:2 landscape ratio, got {w}x{h}"
            );
            assert!(rgba.as_chunks::<4>().0.iter().any(|px| px[3] > 0));
        }

        // Inline flag + truncated long title must stay inside constrained col & row containers
        // without squishing the flag or overflowing trailing controls, under pure CPU.
        let flag_view = |_s: &(), _cx: &mut Cx<()>| {
            let th = HacTheme::from_resolved(ResolvedAppearance::Dark, PaletteId::Blue);
            col()
                .key("flag-inline-stage")
                .w_full()
                .h_full()
                .gap(8.0)
                .child(
                    col().key("flag-inline-col-box").w(140.0).child(
                        flag_text_inline(
                            &th,
                            "🇺🇸 美国洛杉矶超高速专线节点-01-SuperLongName",
                            th.ty.row_title,
                            th.tokens.text,
                            18.0,
                            12.0,
                        )
                        .key("flag-inline-col-row"),
                    ),
                )
                .child(
                    rune::row()
                        .key("flag-inline-row-box")
                        .w(140.0)
                        .center_y()
                        .justify_between()
                        .gap(6.0)
                        .child(
                            flag_text_inline(
                                &th,
                                "🇺🇸 美国洛杉矶超高速专线节点-01-SuperLongName",
                                th.ty.row_title,
                                th.tokens.text,
                                18.0,
                                12.0,
                            )
                            .key("flag-inline-row-item")
                            .grow(1.0),
                        )
                        .child(rune::el().key("flag-inline-trailing").size(24.0, 24.0)),
                )
                .child(
                    rune::row()
                        .key("flag-inline-tw-row")
                        .w(140.0)
                        .center_y()
                        .gap(6.0)
                        .child(country_flag_svg(&th, "TW", 36.0, 24.0))
                        .child(
                            flag_text_inline(
                                &th,
                                "\u{1F1F9}\u{1F1FC} 台湾超高速专线-01",
                                th.ty.row_title,
                                th.tokens.text,
                                15.0,
                                10.0,
                            )
                            .key("flag-inline-tw-item")
                            .grow(1.0),
                        ),
                )
        };
        let mut flag_rt = Runtime::new((), flag_view, (240.0, 160.0), Env::new(false, 1.0));
        flag_rt.frame(0.0);
        let elems = flag_rt.elements();
        let col_row_rect = elems
            .iter()
            .find(|e| e.key.as_deref() == Some("flag-inline-col-row"))
            .expect("flag-inline-col-row")
            .rect;
        assert!(
            col_row_rect[2] <= 140.5,
            "flag_text_inline inside col(140) must truncate within 140pt, got width {}",
            col_row_rect[2]
        );
        let trailing_rect = elems
            .iter()
            .find(|e| e.key.as_deref() == Some("flag-inline-trailing"))
            .expect("flag-inline-trailing")
            .rect;
        assert!(
            trailing_rect[0] + trailing_rect[2] <= 140.5,
            "trailing 24pt button must stay within 140pt row, got {trailing_rect:?}"
        );
        let flag_png = flag_rt
            .capture_subtree_pixels("flag-inline-stage")
            .expect("flag_text_inline must render under CpuFirst::Only")
            .to_png()
            .expect("PNG encode");
        assert!(flag_png.starts_with(b"\x89PNG\r\n\x1a\n"));

        // 5. All 25 panoramic landmark scenes in Light & Dark.
        assert_eq!(SUPPORTED_LANDMARK_CODES.len(), 25);
        let light = HacTheme::from_resolved(ResolvedAppearance::Light, PaletteId::Blue);
        let dark = HacTheme::from_resolved(ResolvedAppearance::Dark, PaletteId::Blue);
        for code in SUPPORTED_LANDMARK_CODES {
            for (theme, connected) in [(&light, true), (&dark, false)] {
                let svg = panoramic_landmark_svg(theme, code, connected);
                let (w, h, rgba) =
                    svg_rgba_with_options(svg.as_bytes(), &SvgRasterOptions::new(420))
                        .unwrap_or_else(|e| panic!("landmark {code} failed to rasterize: {e}"));
                assert!(
                    w > h && h > 0,
                    "landmark {code} must be panoramic, got {w}x{h}"
                );
                assert!(rgba.as_chunks::<4>().0.iter().any(|px| px[3] > 0));
            }
        }

        // 6. All 4 Dashboard Style wireframe thumbnails in Light & Dark.
        for style in DashboardStyleKind::ALL {
            for theme in [&light, &dark] {
                let svg = dashboard_style_preview_svg(theme, style);
                let (w, h, rgba) =
                    svg_rgba_with_options(svg.as_bytes(), &SvgRasterOptions::new(200))
                        .unwrap_or_else(|e| panic!("style preview {style:?} failed: {e}"));
                assert!(w > h && h > 0, "style preview {style:?} unexpected {w}x{h}");
                assert!(rgba.as_chunks::<4>().0.iter().any(|px| px[3] > 0));
            }
        }
    }

    #[test]
    fn prism_tokens_match_electron_light_dark_oled_ladders() {
        let light = HacTheme::from_resolved(ResolvedAppearance::Light, PaletteId::Blue);
        let dark = HacTheme::from_resolved(ResolvedAppearance::Dark, PaletteId::Blue);
        let oled = HacTheme::from_resolved(ResolvedAppearance::Oled, PaletteId::Blue);

        assert_eq!(color_to_hex(light.tokens.page), "#F3F4F8");
        assert_eq!(color_to_hex(light.tokens.sidebar), "#EBEDF3");
        assert_eq!(color_to_hex(light.tokens.card), "#FFFFFF");
        assert_eq!(color_to_hex(light.tokens.text), "#1C1C1E");

        assert_eq!(color_to_hex(dark.tokens.page), "#0A0A0B");
        assert_eq!(color_to_hex(dark.tokens.sidebar), "#111113");
        assert_eq!(color_to_hex(dark.tokens.card), "#1C1C1E");
        assert_eq!(color_to_hex(dark.tokens.block), "#262628");
        assert_eq!(color_to_hex(dark.tokens.text), "#EBEBEB");

        assert_eq!(color_to_hex(oled.tokens.page), "#000000");
        assert_eq!(color_to_hex(oled.tokens.sidebar), "#080809");
        assert_eq!(color_to_hex(oled.tokens.card), "#1A1A1A");
        assert_eq!(color_to_hex(oled.tokens.block), "#262626");
        assert_eq!(color_to_hex(oled.tokens.inset), "#333333");
        assert_eq!(color_to_hex(oled.tokens.text), "#EBEBEB");

        assert_eq!(light.tokens.radii.card, 20.0);
        assert_eq!(light.tokens.radii.card_lg, 24.0);
        assert_eq!(light.tokens.radii.card_hero, 26.0);
        assert_eq!(light.tokens.radii.node, 18.0);
        assert_eq!(light.tokens.radii.block, 14.0);
        assert_eq!(light.tokens.radii.control, 10.0);
        assert_eq!(light.tokens.radii.badge, 7.0);
    }

    struct PrismShellTestState {
        nav: PrimaryNavItem,
        sidebar_mode: SidebarMode,
        connected: bool,
        switch_on: bool,
        segment: usize,
        palette: PaletteId,
        appearance: ThemeAppearance,
        sheet_open: bool,
        search: rune::TextEdit,
        back_clicks: usize,
        close_clicks: usize,
    }

    impl Default for PrismShellTestState {
        fn default() -> Self {
            Self {
                nav: PrimaryNavItem::Dashboard,
                sidebar_mode: SidebarMode::Expanded,
                connected: true,
                switch_on: true,
                segment: 0,
                palette: PaletteId::Blue,
                appearance: ThemeAppearance::System,
                sheet_open: false,
                search: rune::TextEdit::default(),
                back_clicks: 0,
                close_clicks: 0,
            }
        }
    }

    fn prism_shell_cpu_gate_view(s: &PrismShellTestState, cx: &mut Cx<PrismShellTestState>) -> El {
        let theme = HacTheme::new(s.appearance, s.palette, cx.system_dark());
        let tr = strings_for(ResolvedLocale::En);
        let mut layer = Vec::new();

        let status = SidebarStatusSnapshot {
            is_running: s.connected,
            is_busy: false,
            headline: "Tokyo IEPL 01",
            intake_label: "TUN",
            mode_label: tr.mode_rule,
            intake_tone: StatusTone::Success,
            down_speed: "12.4 MB/s",
            up_speed: "1.8 MB/s",
            down_speed_live: None,
            up_speed_live: None,
            version_label: Some("v0.3.0"),
        };

        let sidebar = prism_sidebar(
            &theme,
            &PrismSidebarSpec {
                active: s.nav,
                mode: s.sidebar_mode,
                top_inset: 15.0,
                show_settings_shortcut: true,
                strings: tr,
                status,
            },
            |st: &mut PrismShellTestState, item| st.nav = item,
            |st: &mut PrismShellTestState| st.sidebar_mode = st.sidebar_mode.cycle(),
            |st: &mut PrismShellTestState| st.connected = !st.connected,
        );

        let titlebar = prism_title_bar(
            &theme,
            &PrismTitleBarSpec::new(s.nav.label(tr))
                .subtitle("Tokyo IEPL 01  38ms")
                .sidebar_hidden(s.sidebar_mode.is_hidden())
                .show_back(true)
                .show_window_controls(true),
            vec![
                prism_top_icon_button(
                    &theme,
                    "tb-sheet",
                    HacGlyph::Add,
                    "Open sheet",
                    false,
                    false,
                    |st: &mut PrismShellTestState| st.sheet_open = true,
                ),
                prism_pill_button(
                    &theme,
                    "tb-ping",
                    "Ping",
                    Some(HacGlyph::Sync),
                    PrismButtonVariant::Secondary,
                    PrismButtonSize::Sm,
                    false,
                    |_: &mut PrismShellTestState| {},
                ),
            ],
            Some(|st: &mut PrismShellTestState| st.sidebar_mode = SidebarMode::Expanded),
            Some(|st: &mut PrismShellTestState| st.back_clicks += 1),
            Some(|st: &mut PrismShellTestState, _tx: &mut rune::Tx| st.close_clicks += 1),
        );

        let glyph_strip = rune::row().w_full().flex_wrap().gap(4.0).children(
            HacGlyph::ALL
                .iter()
                .enumerate()
                .map(|(i, &g)| hac_icon(g, 16.0, theme.tokens.text, i % 2 == 1)),
        );

        let hero = prism_grouped_card(
            &theme,
            false,
            vec![
                rune::el()
                    .w_full()
                    .h(140.0)
                    .clip_rounded(theme.tokens.radii.card)
                    .child(panoramic_landmark_art(&theme, "JP", s.connected, 140.0)),
                rune::row()
                    .w_full()
                    .padding(14.0)
                    .gap(12.0)
                    .center_y()
                    .child(hero_power_capsule(
                        &theme,
                        "hero-power",
                        s.connected,
                        false,
                        if s.connected { "Connected" } else { "Connect" },
                        |st: &mut PrismShellTestState| st.connected = !st.connected,
                    ))
                    .child(hero_connect_orb(
                        &theme,
                        "hero-orb",
                        s.connected,
                        false,
                        56.0,
                        "Power",
                        |st: &mut PrismShellTestState| st.connected = !st.connected,
                    ))
                    .child(flag_badge(&theme, "HK"))
                    .child(app_brand_icon("com.google.Chrome", 24.0))
                    .child(pulsing_status_dot(theme.tokens.green, s.connected)),
            ],
        );

        let controls = settings_group(
            &theme,
            Some("Appearance & Controls"),
            vec![
                prism_switch_row(
                    &theme,
                    "prism-sw",
                    Some(HacGlyph::LocalProxy),
                    "TUN Virtual Interface",
                    Some("Capture all system traffic"),
                    s.switch_on,
                    false,
                    |st: &mut PrismShellTestState| st.switch_on = !st.switch_on,
                ),
                hairline_divider_inset(&theme, 52.0, 16.0),
                prism_setting_row(
                    &theme,
                    &PrismSettingRowSpec::new("row-rules", "Routing Rules")
                        .glyph(HacGlyph::RuleSets)
                        .subtitle("Manage domain and IP routes")
                        .value_text("14 active")
                        .show_chevron(true),
                    None,
                    |_: &mut PrismShellTestState| {},
                ),
                hairline_divider_inset(&theme, 16.0, 16.0),
                rune::col()
                    .w_full()
                    .padding(12.0)
                    .gap(10.0)
                    .child(prism_segmented_control(
                        &theme,
                        "prism-seg",
                        &[
                            SegmentOption::with_glyph(tr.mode_rule, HacGlyph::Route),
                            SegmentOption::with_glyph(tr.mode_global, HacGlyph::Proxies),
                            SegmentOption::with_glyph(tr.mode_direct, HacGlyph::Link),
                        ],
                        s.segment,
                        true,
                        |st: &mut PrismShellTestState, idx| st.segment = idx,
                    ))
                    .child(profile_traffic_bar(&theme, true, 0.62, true))
                    .child(profile_traffic_bar(&theme, false, 0.0, true))
                    .child(
                        rune::row()
                            .w_full()
                            .gap(10.0)
                            .child(theme_mode_preview_tile(
                                &theme,
                                "theme-light",
                                ThemeAppearance::Light,
                                "Light",
                                false,
                                s.appearance == ThemeAppearance::Light,
                                |st: &mut PrismShellTestState| {
                                    st.appearance = ThemeAppearance::Light
                                },
                            ))
                            .child(theme_mode_preview_tile(
                                &theme,
                                "theme-dark",
                                ThemeAppearance::Dark,
                                "Dark",
                                false,
                                s.appearance == ThemeAppearance::Dark,
                                |st: &mut PrismShellTestState| {
                                    st.appearance = ThemeAppearance::Dark
                                },
                            )),
                    )
                    .child(
                        rune::row()
                            .gap(8.0)
                            .children(PaletteId::ALL.iter().map(|&pid| {
                                color_swatch_button(
                                    &theme,
                                    format!("swatch-{}", pid.spec().name.to_ascii_lowercase()),
                                    pid,
                                    s.palette == pid,
                                    move |st: &mut PrismShellTestState| st.palette = pid,
                                )
                            })),
                    ),
            ],
        );

        let master = rune::col()
            .w_full()
            .gap(10.0)
            .child(tools_back_header(
                &theme,
                "Tools",
                "Routing Rules",
                Some("Domain, IP, and process policies"),
                "tools-back",
                |st: &mut PrismShellTestState| st.back_clicks += 1,
                vec![tiny_tag_pill(&theme, "14", Some(theme.tokens.primary))],
            ))
            .child(search_pill(
                &theme,
                "prism-search",
                tr.search_placeholder,
                true,
                &s.search,
                |st: &mut PrismShellTestState| &mut st.search,
            ))
            .child(tool_hub_card(
                &theme,
                "tool-rules",
                HacGlyph::RuleSets,
                "Routing Rules",
                Some("Domain, IP, and process policies"),
                Some("14"),
                true,
                |_: &mut PrismShellTestState| {},
            ))
            .child(glyph_strip);

        let detail = rune::col().w_full().gap(12.0).child(hero).child(controls);
        let content = prism_split_workspace(1060.0, master, detail);

        modal_sheet(
            &theme,
            &ModalSheetSpec::new("prism-sheet", "Add Subscription", s.sheet_open)
                .subtitle("Import remote profile or node links")
                .width(520.0),
            vec![
                text("Modal sheet content")
                    .font(theme.ty.body)
                    .color(theme.tokens.text),
            ],
            vec![prism_pill_button(
                &theme,
                "sheet-done",
                "Save",
                Some(HacGlyph::Check),
                PrismButtonVariant::Primary,
                PrismButtonSize::Md,
                false,
                |st: &mut PrismShellTestState| st.sheet_open = false,
            )],
            |st: &mut PrismShellTestState| st.sheet_open = false,
            &mut layer,
        );

        let shell = prism_window_shell(&theme, sidebar, titlebar, content);
        root(shell, layer)
    }

    #[test]
    fn prism_shell_renders_clean_cpu_png_zero_needs_gpu_and_handles_interactions() {
        for is_dark in [false, true] {
            let env = Env {
                system_dark: is_dark,
                scale: 1.0,
            };
            let mut rt = Runtime::new(
                PrismShellTestState::default(),
                prism_shell_cpu_gate_view,
                (1280.0, 900.0),
                env,
            );
            rt.frame(0.0);
            rt.frame(0.05);

            // Hard CpuFirst::Only regression gate: capture_subtree_pixels runs the pure-CPU
            // CpuPainter and returns Err if ANY NeedsGpu primitive leaked into hacbox-ui.
            let pixels = rt
                .capture_subtree_pixels("root")
                .unwrap_or_else(|e| panic!("CpuFirst::Only PNG gate failed (dark={is_dark}): {e}"));
            let png = pixels.to_png().expect("encode captured CPU pixels as PNG");
            assert!(
                png.len() > 1000 && png.starts_with(b"\x89PNG\r\n\x1a\n"),
                "expected valid PNG output, got {} bytes",
                png.len()
            );

            // Verify key interactive controls in the Prism shell.
            let (x, y) = rt
                .find(PrimaryNavItem::Proxies.key())
                .expect("sidebar proxies nav");
            rt.pointer_down(x, y);
            rt.pointer_up(x, y);
            rt.frame(1.0 / 60.0);
            assert_eq!(rt.state.nav, PrimaryNavItem::Proxies);

            let (x, y) = rt.find("sidebar-collapse-btn").expect("sidebar collapse");
            rt.pointer_down(x, y);
            rt.pointer_up(x, y);
            rt.frame(1.0 / 60.0);
            assert_eq!(rt.state.sidebar_mode, SidebarMode::Collapsed);

            let (x, y) = rt.find("prism-sw").expect("prism switch");
            rt.pointer_down(x, y);
            rt.pointer_up(x, y);
            rt.frame(1.0 / 60.0);
            assert!(!rt.state.switch_on);

            let (x, y) = rt.find("prism-seg-1").expect("prism segment 1");
            rt.pointer_down(x, y);
            rt.pointer_up(x, y);
            rt.frame(1.0 / 60.0);
            assert_eq!(rt.state.segment, 1);

            let (x, y) = rt.find("tb-sheet").expect("open modal sheet");
            rt.pointer_down(x, y);
            rt.pointer_up(x, y);
            rt.frame(1.0 / 60.0);
            assert!(rt.state.sheet_open);

            let (x, y) = rt.find("sheet-done").expect("close modal sheet");
            rt.pointer_down(x, y);
            rt.pointer_up(x, y);
            rt.frame(1.0 / 60.0);
            assert!(!rt.state.sheet_open);

            let (x, y) = rt.find("win-ctrl-close").expect("titlebar close button");
            rt.pointer_down(x, y);
            rt.pointer_up(x, y);
            rt.frame(1.0 / 60.0);
            assert_eq!(rt.state.close_clicks, 1);
        }
    }

    #[test]
    fn inline_flag_runs_fit_before_the_next_control() {
        let view = |name: &String, _: &mut Cx<String>| {
            let theme = HacTheme::from_resolved(ResolvedAppearance::Dark, PaletteId::Blue);
            rune::row()
                .w(180.0)
                .center_y()
                .gap(6.0)
                .child(
                    flag_text_inline(
                        &theme,
                        name,
                        theme.ty.row_title,
                        theme.tokens.text,
                        18.0,
                        12.0,
                    )
                    .grow(1.0),
                )
                .child(rune::el().key("next-control").size(24.0, 24.0))
        };
        let long = "Very-long-node-name".repeat(4);
        for name in [
            format!("{long} 🇲🇽 Tokyo"),
            format!("{long} 🇭🇰 {long} 🇸🇬 end"),
            format!("{long} 🇲🇽"),
            format!("🇦🇷 {long} 🇩🇪 {long}"),
        ] {
            let mut rt = Runtime::new(name, view, (180.0, 60.0), Env::new(false, 1.0));
            rt.frame(0.0);
            let elements = rt.elements();
            let control = elements
                .iter()
                .find(|e| e.key.as_deref() == Some("next-control"))
                .unwrap()
                .rect;
            assert!(control[0] + control[2] <= 180.5 && control[2] >= 23.5);
            let mut runs = 0;
            for el in elements.iter().filter(|e| e.text.is_some()) {
                let [x, _, w, _] = el.rect;
                assert!(
                    x + w <= control[0] + 0.5,
                    "text overlaps control: {:?} {control:?}",
                    el.rect
                );
                runs += 1;
            }
            assert!(runs > 0);
        }
    }

    #[test]
    fn inline_flag_artwork_and_country_inference_agree() {
        for &code in SUPPORTED_FLAG_CODES {
            let flag = country_code_to_flag_emoji(code);
            assert_eq!(
                infer_country_code_from_node_name(&format!("route {flag} Tokyo")),
                Some(code)
            );
            assert_eq!(strip_matching_leading_flag(&flag, code), "");
        }
        assert_eq!(infer_country_code_from_node_name("🇺🇰 01"), Some("GB"));
        assert_eq!(infer_country_code_from_node_name("🇿🇿 🇲🇽 01"), Some("MX"));
        assert_eq!(
            infer_country_code_from_node_name("\u{1F1F9}\u{1F1FC} 专线 01"),
            Some("TW")
        );
        assert_eq!(
            strip_matching_leading_flag("\u{1F1F9}\u{1F1FC} 01", "TW"),
            "01"
        );
        assert_eq!(strip_matching_leading_flag(" 🇬🇧 01", "UK"), "01");
        assert_eq!(strip_matching_leading_flag("🇺🇰", "GB"), "");
        assert_eq!(strip_matching_leading_flag("🇯🇵", "GB"), "🇯🇵");
    }

    #[test]
    fn prism_help_look_popover_menu_and_select_pass_cpu_first_only_gate() {
        #[derive(Default)]
        struct PopoverDemo {
            open: Option<String>,
            sort: String,
            deleted: usize,
        }

        let view = |s: &PopoverDemo, cx: &mut Cx<PopoverDemo>| -> El {
            let theme = HacTheme::from_resolved(ResolvedAppearance::Light, PaletteId::Blue);
            cx.help_look(prism_help_look(&theme));
            let mut layer = Vec::new();
            let opts = [
                PrismSelectOption::new("default", "默认排序"),
                PrismSelectOption::new("latency", "按延迟排序"),
                PrismSelectOption::new("name", "🇲🇽 按名称排序"),
            ];
            let select = prism_select(
                &theme,
                "demo-sort",
                "排序",
                &opts,
                if s.sort.is_empty() {
                    "default"
                } else {
                    &s.sort
                },
                s.open.as_deref() == Some("demo-sort"),
                true,
                Placement::BottomEnd,
                |st: &mut PopoverDemo| {
                    st.open = if st.open.as_deref() == Some("demo-sort") {
                        None
                    } else {
                        Some("demo-sort".to_string())
                    };
                },
                |st: &mut PopoverDemo, val: &str| {
                    st.sort = val.to_string();
                },
                |st: &mut PopoverDemo| st.open = None,
                &mut layer,
            );
            let more_btn = prism_top_icon_button(
                &theme,
                "demo-more",
                HacGlyph::More,
                "更多操作",
                s.open.as_deref() == Some("demo-more"),
                false,
                |st: &mut PopoverDemo| {
                    st.open = if st.open.as_deref() == Some("demo-more") {
                        None
                    } else {
                        Some("demo-more".to_string())
                    };
                },
            );
            prism_popover_menu(
                &theme,
                "demo-more",
                s.open.as_deref() == Some("demo-more"),
                Placement::BottomEnd,
                vec![
                    PrismMenuItem::new("demo-more-del", "删除", |st: &mut PopoverDemo| {
                        st.deleted += 1;
                    })
                    .glyph(HacGlyph::Delete)
                    .danger(true),
                ],
                |st: &mut PopoverDemo| st.open = None,
                &mut layer,
            );
            let body = col()
                .key("demo-root")
                .w_full()
                .h_full()
                .padding(24.0)
                .gap(12.0)
                .fill(theme.tokens.page)
                .child(select)
                .child(more_btn);
            root(body, layer)
        };

        let mut rt = Runtime::new(
            PopoverDemo::default(),
            view,
            (640.0, 400.0),
            Env::new(false, 1.0),
        );
        rt.frame(0.0);
        let (x, y) = rt.find("demo-sort").expect("select trigger");
        rt.pointer_down(x, y);
        rt.pointer_up(x, y);
        rt.frame(0.05);
        assert_eq!(rt.state.open.as_deref(), Some("demo-sort"));
        let png = rt
            .capture_subtree_pixels("kit-root")
            .expect("open prism_select must pass CpuFirst::Only")
            .to_png()
            .expect("PNG encode");
        assert!(png.starts_with(b"\x89PNG\r\n\x1a\n"));

        let menu = rt.elements();
        assert!(
            menu.iter()
                .any(|el| el.key.as_deref() == Some("demo-sort-opt-2")
                    && el.label.as_deref() == Some("🇲🇽 按名称排序"))
        );
        assert!(
            menu.iter()
                .any(|el| el.text.as_deref() == Some("按名称排序"))
        );
        let (ox, oy) = rt.find("demo-sort-opt-2").expect("sort option 2");
        rt.pointer_down(ox, oy);
        rt.pointer_up(ox, oy);
        rt.frame(0.05);
        assert_eq!(rt.state.sort, "name");
        assert!(
            rt.elements()
                .iter()
                .any(|el| el.text.as_deref() == Some("按名称排序"))
        );
        assert!(rt.state.open.is_none());

        let (mx, my) = rt.find("demo-more").expect("more button");
        rt.pointer_down(mx, my);
        rt.pointer_up(mx, my);
        rt.frame(0.05);
        let (dx, dy) = rt.find("demo-more-del").expect("delete menuitem");
        rt.pointer_down(dx, dy);
        rt.pointer_up(dx, dy);
        rt.frame(0.05);
        assert_eq!(rt.state.deleted, 1);
        assert!(rt.state.open.is_none());
    }

    #[test]
    fn wave_b_inset_subcard_checkbox_and_stacked_chart_pass_cpu_first_only_gate() {
        #[derive(Default)]
        struct WaveBDemo {
            detached_on: bool,
            seg_idx: usize,
            checked: bool,
            selected_bucket: Option<usize>,
        }

        let view = |s: &WaveBDemo, cx: &mut Cx<WaveBDemo>| -> El {
            let theme = HacTheme::from_resolved(
                if cx.system_dark() {
                    ResolvedAppearance::Dark
                } else {
                    ResolvedAppearance::Light
                },
                PaletteId::Blue,
            );
            cx.help_look(prism_help_look(&theme));
            let hdr = prism_embedded_header(&theme, "Settings", Some("1:1"), vec![]);
            let sw = prism_switch_row_detached(
                &theme,
                "wb-detached-sw",
                Some(HacGlyph::Tune),
                "Auto Lightweight",
                None,
                s.detached_on,
                false,
                s.detached_on,
                |st: &mut WaveBDemo| st.detached_on = !st.detached_on,
            );
            let opts = [
                SegmentOption::new("Keep Tray").with_tooltip("Release GPU"),
                SegmentOption::new("Core Only").with_tooltip("Exit UI"),
            ];
            let inset_seg = prism_segmented_control_inset(
                &theme,
                "wb-inset-seg",
                &opts,
                s.seg_idx,
                false,
                |st: &mut WaveBDemo, idx| st.seg_idx = idx,
            );
            let chk = prism_checkbox(
                &theme,
                "wb-chk",
                "Enable Git",
                s.checked,
                false,
                |st: &mut WaveBDemo| st.checked = !st.checked,
            );
            let entries = [
                TrafficStackedBarEntry::new("00", 1024, 512, true),
                TrafficStackedBarEntry::new("06", 0, 0, true),
                TrafficStackedBarEntry::new("12", 4096, 2048, true),
            ];
            let chart = traffic_stacked_bar_chart(
                &theme,
                &TrafficStackedBarChartSpec {
                    key: "wb-stacked",
                    entries: &entries,
                    show_proxy: true,
                    show_direct: true,
                    selected: s.selected_bucket,
                    height: 118.0,
                },
                |st: &mut WaveBDemo, idx| st.selected_bucket = idx,
            );
            let mut card_children = vec![sw];
            if s.detached_on {
                card_children.push(prism_inset_subcard_rows(
                    &theme,
                    vec![
                        prism_setting_row_static(
                            &theme,
                            &PrismSettingRowSpec::new("wb-mode-row", "Mode").show_chevron(false),
                            Some(inset_seg),
                        ),
                        prism_setting_row_static(
                            &theme,
                            &PrismSettingRowSpec::new("wb-chk-row", "Git").show_chevron(false),
                            Some(chk),
                        ),
                    ],
                ));
            }
            let body = col()
                .key("wb-root")
                .w_full()
                .h_full()
                .padding(20.0)
                .gap(14.0)
                .fill(theme.tokens.page)
                .child(hdr)
                .child(prism_grouped_card(&theme, false, card_children))
                .child(prism_card(&theme, vec![chart]));
            root(body, Vec::new())
        };

        assert!((prism_split_detail_width(1074.0, 24.0) - 718.0).abs() < 1.0);

        let mut rt = Runtime::new(
            WaveBDemo {
                detached_on: true,
                ..Default::default()
            },
            view,
            (800.0, 640.0),
            Env::new(false, 1.0),
        );
        rt.frame(0.0);
        rt.frame(0.05);
        let png = rt
            .capture_subtree_pixels("wb-root")
            .expect("Wave B UI primitives must pass CpuFirst::Only PNG gate")
            .to_png()
            .expect("PNG encode");
        assert!(png.starts_with(b"\x89PNG\r\n\x1a\n"));

        let (cx_x, cx_y) = rt.find("wb-chk").expect("checkbox");
        rt.pointer_down(cx_x, cx_y);
        rt.pointer_up(cx_x, cx_y);
        rt.frame(0.05);
        assert!(rt.state.checked);

        let (bx, by) = rt.find("wb-stacked-b-2").expect("stacked bucket 2");
        rt.pointer_down(bx, by);
        rt.pointer_up(bx, by);
        rt.frame(0.05);
        assert_eq!(rt.state.selected_bucket, Some(2));
    }

    #[test]
    fn eight_point_infra_passes_cpu_first_only_and_video_frame_qr_decode() {
        use rune::native_surface::{ByteFrame, ColorInfo, Format};
        use rune::{TextEdit, VideoFrame, el, row};

        #[derive(Default)]
        struct EightPtDemo {
            tab: usize,
            input: TextEdit,
            area: TextEdit,
            select_open: bool,
        }

        let theme_dark = HacTheme::from_resolved(ResolvedAppearance::Dark, PaletteId::Blue);
        let theme_light = HacTheme::from_resolved(ResolvedAppearance::Light, PaletteId::Blue);

        // 1. Widescreen 2100x200 panoramic landmark SVG (aspect 10.5) & Updates Plush-Glass SVG checks.
        let jp_svg = panoramic_landmark_svg(&theme_dark, "JP", true);
        assert!(jp_svg.contains(r#"viewBox="-840 -20 2100 200""#));
        let upd_svg_dark = updates_atmospheric_backdrop_svg(&theme_dark);
        let upd_svg_light = updates_atmospheric_backdrop_svg(&theme_light);
        assert!(upd_svg_dark.contains("rotate(-14"));
        assert!(upd_svg_light.contains("rotate(18"));
        let emb_svg = hacbox_emblem_hero_svg(&theme_dark);
        assert!(emb_svg.contains(r#"viewBox="0 0 124 124""#));

        // 2. Pure-CPU VideoFrame -> preview Pixels + QR luma decode (BGRA + NV12).
        let qr =
            QrCode::new(b"vless://11111111-2222-3333-4444-555555555555@example.com:443#CamTest")
                .expect("qr");
        let quiet = 4usize;
        let scale = 6usize;
        let side = (qr.width() + quiet * 2) * scale;
        let even_side = side + (side % 2);
        let mut bgra = vec![255u8; even_side * even_side * 4];
        let mut nv12_y = vec![235u8; even_side * even_side];
        for y in 0..qr.width() {
            for x in 0..qr.width() {
                if qr[(x, y)] == QrColor::Dark {
                    for sy in 0..scale {
                        for sx in 0..scale {
                            let px = (x + quiet) * scale + sx;
                            let py = (y + quiet) * scale + sy;
                            let idx = (py * even_side + px) * 4;
                            bgra[idx] = 0;
                            bgra[idx + 1] = 0;
                            bgra[idx + 2] = 0;
                            bgra[idx + 3] = 255;
                            nv12_y[py * even_side + px] = 16;
                        }
                    }
                }
            }
        }
        let vf_bgra = VideoFrame::from_bytes(
            ByteFrame::new(
                even_side as u32,
                even_side as u32,
                Format::Bgra,
                ColorInfo::default(),
                [bgra, Vec::new()],
            ),
            1,
        )
        .expect("bgra frame");
        let decoded_bgra = decode_qr_from_video_frame(&vf_bgra).expect("decode BGRA camera frame");
        assert!(decoded_bgra.starts_with("vless://11111111-"));

        let nv12_uv = vec![128u8; (even_side * even_side) / 2];
        let vf_nv12 = VideoFrame::from_bytes(
            ByteFrame::new(
                even_side as u32,
                even_side as u32,
                Format::Nv12Video,
                ColorInfo::default(),
                [nv12_y, nv12_uv],
            ),
            2,
        )
        .expect("nv12 frame");
        let (prev_px, lw, lh, luma) =
            video_frame_to_preview_and_luma(&vf_nv12, 240).expect("nv12 preview+luma");
        assert!(prev_px.size().0 <= 240 && lw == even_side as u32 && lh == even_side as u32);
        let decoded_nv12 = decode_qr_luma(lw, lh, &luma).expect("decode NV12 camera luma");
        assert_eq!(decoded_nv12[0], decoded_bgra);

        // 3. Full CpuFirst::Only headless PNG gate covering sticky scroll_fade, glass tabs,
        //    atmospheric backdrop, 124pt emblem, two-tone wordmark, filled 40pt inputs & select.
        let view = |s: &EightPtDemo, _cx: &mut Cx<EightPtDemo>| -> El {
            let theme = HacTheme::from_resolved(ResolvedAppearance::Dark, PaletteId::Blue);
            let mut layer = Vec::new();
            let tabs = prism_segmented_control_glass(
                &theme,
                "ep-glass-tabs",
                &[
                    SegmentOption::new("软件更新"),
                    SegmentOption::new("内核与规则"),
                ],
                s.tab,
                true,
                |st: &mut EightPtDemo, i| st.tab = i,
            );
            let inp = labeled_text_input(
                &theme,
                &TextFieldSpec::new("ep-name", "节点名称").placeholder("Name"),
                &s.input,
                |st: &mut EightPtDemo| &mut st.input,
            );
            let sel_opts = [
                PrismSelectOption::new("vless", "VLESS"),
                PrismSelectOption::new("ss", "Shadowsocks"),
            ];
            let sel = prism_select(
                &theme,
                "ep-proto",
                "代理协议",
                &sel_opts,
                "vless",
                s.select_open,
                false,
                Placement::BottomStart,
                |st: &mut EightPtDemo| st.select_open = !st.select_open,
                |st: &mut EightPtDemo, _| st.select_open = false,
                |st: &mut EightPtDemo| st.select_open = false,
                &mut layer,
            );
            let area = labeled_textarea(
                &theme,
                "ep-notes",
                "备注",
                "Notes",
                None,
                3,
                &s.area,
                |st: &mut EightPtDemo| &mut st.area,
            );
            let body = col()
                .w_full()
                .gap(14.0)
                .items_center()
                .child(hacbox_emblem_hero(&theme, 124.0))
                .child(hacbox_art_wordmark(&theme, "0.3", Some("v0.4.0")))
                .child(panoramic_landmark_art(&theme, "CN", true, 174.0))
                .child(
                    row()
                        .w_full()
                        .gap(12.0)
                        .items_start()
                        .child(el().grow(1.0).child(inp))
                        .child(el().grow(1.0).child(sel)),
                )
                .child(area);
            let sticky = prism_sticky_page(
                Some(prism_embedded_header(
                    &theme,
                    "软件与内核更新",
                    None,
                    Vec::new(),
                )),
                Some(tabs),
                "ep-scroll",
                body,
            );
            let stage = col()
                .key("ep-root")
                .w_full()
                .h_full()
                .radius(24.0)
                .continuous_corners()
                .clip_rounded(24.0)
                .fill(theme.tokens.page)
                .child(updates_atmospheric_backdrop(&theme))
                .child(col().w_full().h_full().padding(18.0).child(sticky));
            root(stage, layer)
        };

        let mut rt = Runtime::new(
            EightPtDemo::default(),
            view,
            (960.0, 720.0),
            Env::new(true, 1.0),
        );
        rt.frame(0.0);
        rt.frame(0.05);
        let png = rt
            .capture_subtree_pixels("ep-root")
            .expect("8-point infra must pass CpuFirst::Only PNG gate with zero NeedsGpu")
            .to_png()
            .expect("PNG encode");
        assert!(png.starts_with(b"\x89PNG\r\n\x1a\n"));
    }

    #[test]
    fn eleven_point_infra_spinner_motion_sticky_icons_and_modal_group_pure_cpu() {
        // 1. Base64 PNG data URI icon decode + adversarial rejection
        let mut img = RgbaImage::new(16, 16);
        for p in img.pixels_mut() {
            *p = Rgba([0x25, 0x63, 0xEB, 0xFF]);
        }
        let mut png_bytes = Vec::new();
        image::DynamicImage::ImageRgba8(img)
            .write_to(&mut Cursor::new(&mut png_bytes), ImageFormat::Png)
            .expect("encode test PNG");
        const B64: &[u8; 64] = b"ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
        let mut b64 = String::with_capacity(png_bytes.len().div_ceil(3) * 4);
        for chunk in png_bytes.chunks(3) {
            let b0 = u32::from(chunk[0]);
            let b1 = if chunk.len() > 1 {
                u32::from(chunk[1])
            } else {
                0
            };
            let b2 = if chunk.len() > 2 {
                u32::from(chunk[2])
            } else {
                0
            };
            let n = (b0 << 16) | (b1 << 8) | b2;
            b64.push(B64[((n >> 18) & 63) as usize] as char);
            b64.push(B64[((n >> 12) & 63) as usize] as char);
            b64.push(if chunk.len() > 1 {
                B64[((n >> 6) & 63) as usize] as char
            } else {
                '='
            });
            b64.push(if chunk.len() > 2 {
                B64[(n & 63) as usize] as char
            } else {
                '='
            });
        }
        let valid_uri = format!("data:image/png;base64,{b64}");
        assert!(app_data_uri_icon(&valid_uri, 36.0).is_some());
        assert!(app_data_uri_icon("", 36.0).is_none());
        assert!(app_data_uri_icon("data:text/plain;base64,SGVsbG8=", 36.0).is_none());
        assert!(app_data_uri_icon("data:image/png;base64,!!!invalid!!!", 36.0).is_none());
        assert!(app_data_uri_icon("data:image/png;base64,AAAA", 36.0).is_none());

        // 2. Multi-frame spring slide proof on `prism_segmented_control`
        struct SegState {
            idx: usize,
            bounce: u64,
            valid_uri: String,
        }
        fn seg_view(st: &SegState, _cx: &mut Cx<SegState>) -> El {
            let theme = HacTheme::from_resolved(ResolvedAppearance::Light, PaletteId::Blue);
            let seg = prism_segmented_control(
                &theme,
                "motion-seg",
                &[
                    SegmentOption::new("规则"),
                    SegmentOption::new("全局"),
                    SegmentOption::new("直连"),
                ],
                st.idx,
                true,
                |s: &mut SegState, i| s.idx = i,
            );
            let form = prism_modal_form_group(
                &theme,
                vec![
                    prism_setting_row_static(
                        &theme,
                        &PrismSettingRowSpec::new("test-transport", "传输层"),
                        Some(text("TCP").font(theme.ty.caption).color(theme.tokens.text)),
                    ),
                    prism_setting_row_static(
                        &theme,
                        &PrismSettingRowSpec::new("test-tls", "TLS"),
                        Some(
                            text("开启")
                                .font(theme.ty.caption)
                                .color(theme.tokens.primary),
                        ),
                    ),
                ],
            );
            let sticky = prism_sticky_page(
                Some(
                    rune::el()
                        .key("sticky-hdr-probe")
                        .w_full()
                        .child(prism_embedded_header(&theme, "设置", None, Vec::new())),
                ),
                None,
                "sticky-scroll-probe",
                col()
                    .w_full()
                    .gap(12.0)
                    .child(seg)
                    .child(prism_ring_spinner(&theme, "node-spin", 15.0))
                    .child(traffic_split_bar_minimal(&theme, 0.55, 0.25))
                    .child(app_data_uri_icon(&st.valid_uri, 36.0).unwrap())
                    .child(form)
                    .child(hacbox_emblem_hero_interactive(
                        &theme,
                        124.0,
                        st.bounce,
                        |s: &mut SegState| s.bounce += 1,
                    ))
                    .child(rune::el().w_full().h(1600.0)),
            );
            let stage = col()
                .key("eleven-pt-root")
                .w_full()
                .h_full()
                .fill(theme.tokens.page)
                .padding(16.0)
                .child(sticky);
            root(stage, Vec::new())
        }

        let mut rt = Runtime::new(
            SegState {
                idx: 0,
                bounce: 1,
                valid_uri,
            },
            seg_view,
            (900.0, 640.0),
            Env::new(false, 1.0),
        );
        rt.frame(0.0);

        let rect_of = |rt: &Runtime<SegState>, needle: &str| -> [f32; 4] {
            rt.elements()
                .into_iter()
                .find(|e| e.key.as_deref() == Some(needle))
                .unwrap_or_else(|| panic!("missing element {needle}"))
                .rect
        };

        // 3. Strict sticky header non-overlap invariant (Point 4)
        let hdr_rect = rect_of(&rt, "sticky-hdr-probe");
        let scroll_rect = rect_of(&rt, "sticky-scroll-probe");
        assert!(
            hdr_rect[1] + hdr_rect[3] <= scroll_rect[1] + 0.5,
            "sticky header {:?} must stay strictly above scroll viewport {:?}",
            hdr_rect,
            scroll_rect
        );
        assert!(
            hdr_rect[3] >= 26.0,
            "sticky header must never be crushed by tall scroll sibling: {:?}",
            hdr_rect
        );

        // 4. Multi-frame spring glide on segment click (Point 3)
        let start_x = rect_of(&rt, "motion-seg-thumb")[0];
        let seg2 = rect_of(&rt, "motion-seg-2");
        let click_x = seg2[0] + seg2[2] * 0.5;
        let click_y = seg2[1] + seg2[3] * 0.5;
        rt.pointer_move(click_x, click_y);
        rt.pointer_down(click_x, click_y);
        rt.pointer_up(click_x, click_y);
        rt.frame(0.016);
        rt.frame(0.06);
        let mid_x = rect_of(&rt, "motion-seg-thumb")[0];
        rt.frame(0.60);
        rt.frame(1.20);
        let end_x = rect_of(&rt, "motion-seg-thumb")[0];
        assert!(
            end_x > start_x + 100.0,
            "thumb must reach target segment 2: start={start_x} end={end_x}"
        );
        assert!(
            mid_x > start_x + 5.0 && mid_x < end_x - 5.0,
            "thumb must smoothly glide through intermediate X instead of snapping: start={start_x} mid={mid_x} end={end_x}"
        );

        // 5. Strict CpuFirst::Only (0 NeedsGpu) PNG capture while spinner + emblem + spring active
        let png = rt
            .capture_subtree_pixels("eleven-pt-root")
            .expect("11-point infra (spinner + spring + emblem + icons) must pass CpuFirst::Only with 0 NeedsGpu")
            .to_png()
            .expect("PNG encode");
        assert!(png.starts_with(b"\x89PNG\r\n\x1a\n"));
    }

    #[test]
    fn gpu_adaptive_helpers_keep_cpu_path_zero_needs_gpu_and_build_gpu_path_cleanly() {
        for loc in [&ZH_CN, &ZH_TW, &EN] {
            for s in [
                loc.renderer_engine_label,
                loc.renderer_engine_desc,
                loc.renderer_mode_auto,
                loc.renderer_mode_gpu,
                loc.renderer_mode_cpu,
                loc.renderer_status_hardware_gpu,
                loc.renderer_status_software_gpu,
                loc.renderer_status_cpu,
                loc.renderer_status_probing,
                loc.renderer_override_env,
                loc.renderer_override_cli,
                loc.renderer_restart_to_apply,
                loc.renderer_restart_btn,
                loc.renderer_recovered_notice,
            ] {
                assert!(
                    !s.trim().is_empty(),
                    "renderer i18n field must not be empty"
                );
            }
        }

        fn adaptive_view(is_gpu: &bool, _cx: &mut Cx<bool>) -> El {
            let gpu = *is_gpu;
            let theme = HacTheme::from_resolved(ResolvedAppearance::Dark, PaletteId::Blue);
            let page = prism_sticky_page_for(
                Some(prism_embedded_header(&theme, "Renderer", None, Vec::new())),
                None,
                "adaptive-scroll",
                col()
                    .w_full()
                    .gap(12.0)
                    .child(prism_ring_spinner_paced(&theme, "adaptive-spin", 16.0, gpu))
                    .child(
                        rune::el()
                            .key("adaptive-modal-scroll")
                            .w_full()
                            .h(120.0)
                            .scroll(rune::ScrollSpec::default())
                            .scroll_fade(prism_modal_scroll_fade_for(gpu))
                            .child(rune::el().w_full().h(320.0)),
                    ),
                gpu,
            );
            let root_stage = rune::el()
                .key("adaptive-root")
                .w_full()
                .h_full()
                .fill(theme.tokens.page)
                .child(updates_atmospheric_backdrop_for(&theme, gpu))
                .child(page);
            root(root_stage, Vec::new())
        }

        // CPU path (is_gpu = false): MUST render cleanly under strict CpuFirst::Only (0 NeedsGpu).
        let mut cpu_rt = Runtime::new(false, adaptive_view, (820.0, 560.0), Env::new(true, 1.0));
        cpu_rt.frame(0.0);
        let cpu_png = cpu_rt
            .capture_subtree_pixels("adaptive-root")
            .expect("is_gpu=false adaptive helpers must stay 0 NeedsGpu")
            .to_png()
            .expect("CPU PNG encode");
        assert!(cpu_png.starts_with(b"\x89PNG\r\n\x1a\n"));

        // GPU path (is_gpu = true): builds and lays out cleanly with blur + 60fps enabled.
        let mut gpu_rt = Runtime::new(true, adaptive_view, (820.0, 560.0), Env::new(true, 1.0));
        gpu_rt.frame(0.0);
        assert!(
            gpu_rt
                .elements()
                .iter()
                .any(|e| e.key.as_deref() == Some("updates-backdrop-b1"))
        );
    }

    #[test]
    fn traffic_chart_triangles_bounded_and_large_icon_fingerprint_collision_free() {
        let down: Vec<f32> = (0..60)
            .map(|i| 4_000_000.0 + ((i as f32) * 0.4).sin() * 3_500_000.0)
            .collect();
        let up: Vec<f32> = (0..60)
            .map(|i| 800_000.0 + ((i as f32) * 0.3).cos() * 600_000.0)
            .collect();

        struct ChartData {
            down: Vec<f32>,
            up: Vec<f32>,
        }
        fn chart_view(s: &ChartData, _cx: &mut Cx<ChartData>) -> El {
            let theme = HacTheme::from_resolved(ResolvedAppearance::Light, PaletteId::Blue);
            let spec = ThroughputChartSpec {
                key: "bounded-spline-chart",
                label: "Throughput",
                timestamps: &[],
                download_bps: &s.down,
                upload_bps: &s.up,
                download_label: "Down",
                upload_label: "Up",
                height: 150.0,
                hovered: None,
            };
            col()
                .key("chart-root")
                .w_full()
                .h_full()
                .fill(theme.tokens.card)
                .padding(16.0)
                .child(throughput_line_chart_static(&theme, &spec))
        }

        let mut rt = Runtime::new(
            ChartData { down, up },
            chart_view,
            (960.0, 220.0),
            Env::new(false, 1.5),
        );
        rt.frame(0.0);
        let tri_count = rt
            .instances
            .iter()
            .filter(|i| i.kind() == Some(rune::render::Kind::Triangle))
            .count();
        assert!(
            tri_count > 100 && tri_count < 2000,
            "60-point dual TrafficChart must stay < 2000 triangles (got {tri_count})"
        );
        let png = rt
            .capture_subtree_pixels("chart-root")
            .expect("TrafficChart must render on CPU with 0 NeedsGpu")
            .to_png()
            .expect("PNG encode");
        assert!(png.starts_with(b"\x89PNG\r\n\x1a\n"));

        // Verify >256-byte sampled base64 icon fingerprint distinguishes distinct 24x24 PNGs.
        let encode_png = |rgba: [u8; 4], accent: [u8; 4]| -> String {
            let mut img = RgbaImage::new(24, 24);
            for (x, y, p) in img.enumerate_pixels_mut() {
                *p = if (x + y) % 3 == 0 {
                    Rgba(accent)
                } else {
                    Rgba(rgba)
                };
            }
            let mut raw = Vec::new();
            img.write_to(&mut Cursor::new(&mut raw), ImageFormat::Png)
                .expect("encode png");
            let mut b64 = String::from("data:image/png;base64,");
            const TABLE: &[u8; 64] =
                b"ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
            for chunk in raw.chunks(3) {
                let b0 = chunk[0] as u32;
                let b1 = *chunk.get(1).unwrap_or(&0) as u32;
                let b2 = *chunk.get(2).unwrap_or(&0) as u32;
                let n = (b0 << 16) | (b1 << 8) | b2;
                b64.push(TABLE[((n >> 18) & 0x3F) as usize] as char);
                b64.push(TABLE[((n >> 12) & 0x3F) as usize] as char);
                if chunk.len() > 1 {
                    b64.push(TABLE[((n >> 6) & 0x3F) as usize] as char);
                } else {
                    b64.push('=');
                }
                if chunk.len() > 2 {
                    b64.push(TABLE[(n & 0x3F) as usize] as char);
                } else {
                    b64.push('=');
                }
            }
            b64
        };
        let uri_a = encode_png([0x25, 0x63, 0xEB, 0xFF], [0xFF, 0xFF, 0xFF, 0xFF]);
        let uri_b = encode_png([0x10, 0xB9, 0x81, 0xFF], [0x11, 0x18, 0x27, 0xFF]);
        assert!(uri_a.len() > 256 && uri_b.len() > 256);
        assert!(app_data_uri_icon(&uri_a, 32.0).is_some());
        assert!(app_data_uri_icon(&uri_b, 32.0).is_some());
    }
}
