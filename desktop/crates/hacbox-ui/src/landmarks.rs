//! Stylized Dashboard style cards, regional landmark vector skylines, node-name country
//! inference, and semantic protocol color badges for HacBox Desktop.

use rune::tok::type_;
use rune::{Color, Cursor, El, IntoPressHandler, Shape, canvas_with, col, el, row, text};

use crate::format::{normalize_country_code, protocol_short_tag};
use crate::i18n::{ResolvedLocale, UiStrings};
use crate::theme::HacTheme;
use crate::widgets::flag_badge;

/// HacBox's 4 Dashboard layouts (aligned with `DashboardStylesDesktop.tsx`).
///
/// Serialization aliases accept both canonical (`LANDMARK`, `BENTO`, `MINIMAL`, `COMPACT`)
/// and legacy (`CLASSIC` -> `Bento`, `FOCUS` -> `Minimal`) identifiers.
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq, Hash)]
pub enum DashboardStyleKind {
    #[default]
    Landmark,
    Bento,
    Minimal,
    Compact,
}

impl DashboardStyleKind {
    pub const ALL: [DashboardStyleKind; 4] = [
        DashboardStyleKind::Landmark,
        DashboardStyleKind::Bento,
        DashboardStyleKind::Minimal,
        DashboardStyleKind::Compact,
    ];

    pub fn from_id(raw: &str) -> Self {
        match raw.trim().to_ascii_uppercase().as_str() {
            "BENTO" | "CLASSIC" => Self::Bento,
            "MINIMAL" | "FOCUS" => Self::Minimal,
            "COMPACT" => Self::Compact,
            _ => Self::Landmark,
        }
    }

    pub fn as_id(self) -> &'static str {
        match self {
            Self::Landmark => "LANDMARK",
            Self::Bento => "CLASSIC",
            Self::Minimal => "FOCUS",
            Self::Compact => "COMPACT",
        }
    }

    pub fn label(self, s: &UiStrings) -> &'static str {
        match self {
            Self::Landmark => s.dashboard_style_landmark,
            Self::Bento => s.dashboard_style_classic,
            Self::Minimal => s.dashboard_style_focus,
            Self::Compact => s.dashboard_style_compact,
        }
    }
}

/// Skyline silhouette family rendered by [`landmark_skyline_art`].
#[derive(Clone, Copy, Debug, PartialEq, Eq, Hash)]
pub enum LandmarkSilhouette {
    MountFuji,
    VictoriaHarbour,
    GoldenGate,
    MarinaBay,
    Taipei101,
    LondonBridge,
    EiffelTower,
    SeoulTower,
    EuropeanSkyline,
    GlobalHorizon,
}

/// Visual metadata for a country/region header card.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct RegionLandmarkMeta {
    pub code: &'static str,
    pub city_en: &'static str,
    pub city_zh: &'static str,
    pub accent_rgb: u32,
    pub silhouette: LandmarkSilhouette,
}

impl RegionLandmarkMeta {
    pub fn city_label(&self, locale: ResolvedLocale) -> &'static str {
        match locale {
            ResolvedLocale::En => self.city_en,
            ResolvedLocale::ZhCn | ResolvedLocale::ZhTw => self.city_zh,
        }
    }
}

/// Resolves stylized landmark metadata for an ISO-2 country code (with `WORLD` fallback).
pub fn region_landmark_meta(country_code: &str) -> RegionLandmarkMeta {
    let code = normalize_country_code(country_code);
    match code {
        Some(['J', 'P']) => RegionLandmarkMeta {
            code: "JP",
            city_en: "Tokyo · Japan",
            city_zh: "东京 · 日本",
            accent_rgb: 0xBC002D,
            silhouette: LandmarkSilhouette::MountFuji,
        },
        Some(['H', 'K']) => RegionLandmarkMeta {
            code: "HK",
            city_en: "Hong Kong",
            city_zh: "中国香港",
            accent_rgb: 0xDE2910,
            silhouette: LandmarkSilhouette::VictoriaHarbour,
        },
        Some(['U', 'S']) => RegionLandmarkMeta {
            code: "US",
            city_en: "United States",
            city_zh: "美国",
            accent_rgb: 0x2B6CB0,
            silhouette: LandmarkSilhouette::GoldenGate,
        },
        Some(['S', 'G']) => RegionLandmarkMeta {
            code: "SG",
            city_en: "Singapore",
            city_zh: "新加坡",
            accent_rgb: 0xEF3340,
            silhouette: LandmarkSilhouette::MarinaBay,
        },
        Some(['T', 'W']) => RegionLandmarkMeta {
            code: "TW",
            city_en: "Taipei · Taiwan",
            city_zh: "台北 · 台湾",
            accent_rgb: 0x0066CC,
            silhouette: LandmarkSilhouette::Taipei101,
        },
        Some(['G', 'B']) => RegionLandmarkMeta {
            code: "GB",
            city_en: "London · UK",
            city_zh: "伦敦 · 英国",
            accent_rgb: 0x1D4ED8,
            silhouette: LandmarkSilhouette::LondonBridge,
        },
        Some(['F', 'R']) => RegionLandmarkMeta {
            code: "FR",
            city_en: "Paris · France",
            city_zh: "巴黎 · 法国",
            accent_rgb: 0x2563EB,
            silhouette: LandmarkSilhouette::EiffelTower,
        },
        Some(['K', 'R']) => RegionLandmarkMeta {
            code: "KR",
            city_en: "Seoul · Korea",
            city_zh: "首尔 · 韩国",
            accent_rgb: 0x0047A0,
            silhouette: LandmarkSilhouette::SeoulTower,
        },
        Some(['D', 'E']) => RegionLandmarkMeta {
            code: "DE",
            city_en: "Frankfurt · Germany",
            city_zh: "法兰克福 · 德国",
            accent_rgb: 0xD97706,
            silhouette: LandmarkSilhouette::EuropeanSkyline,
        },
        Some(['N', 'L']) => RegionLandmarkMeta {
            code: "NL",
            city_en: "Amsterdam · Netherlands",
            city_zh: "阿姆斯特丹 · 荷兰",
            accent_rgb: 0xEA580C,
            silhouette: LandmarkSilhouette::EuropeanSkyline,
        },
        Some(['C', 'N']) => RegionLandmarkMeta {
            code: "CN",
            city_en: "China Direct",
            city_zh: "中国大陆",
            accent_rgb: 0xDE2910,
            silhouette: LandmarkSilhouette::VictoriaHarbour,
        },
        _ => RegionLandmarkMeta {
            code: "WORLD",
            city_en: "Global Network",
            city_zh: "全球网络",
            accent_rgb: 0x007AFF,
            silhouette: LandmarkSilhouette::GlobalHorizon,
        },
    }
}

/// Checks whether `haystack` (already lowercase) contains `token` on ASCII word boundaries.
fn contains_word_token(haystack: &str, token: &str) -> bool {
    let bytes = haystack.as_bytes();
    let tbytes = token.as_bytes();
    if tbytes.is_empty() || bytes.len() < tbytes.len() {
        return false;
    }
    let mut start = 0;
    while let Some(pos) = haystack[start..].find(token) {
        let abs = start + pos;
        let left_ok = abs == 0 || !bytes[abs - 1].is_ascii_alphanumeric();
        let right_idx = abs + tbytes.len();
        let right_ok = right_idx == bytes.len() || !bytes[right_idx].is_ascii_alphanumeric();
        if left_ok && right_ok {
            return true;
        }
        start = abs + 1;
    }
    false
}

/// Infers an ISO-2 country code from a node remark/name (regional indicator flag emoji pair,
/// multilingual city/country names, or word-bounded ISO codes — 1:1 port of `CountryLandmarkArt.tsx`).
pub fn infer_country_code_from_node_name(name: &str) -> Option<&'static str> {
    let trimmed = name.trim();
    if trimmed.is_empty() {
        return None;
    }

    // 1. Regional indicator flag emoji pair (U+1F1E6..=U+1F1FF).
    let chars: Vec<char> = trimmed.chars().collect();
    for pair in chars.windows(2) {
        let c1 = pair[0] as u32;
        let c2 = pair[1] as u32;
        if (0x1F1E6..=0x1F1FF).contains(&c1) && (0x1F1E6..=0x1F1FF).contains(&c2) {
            let a = (b'A' + (c1 - 0x1F1E6) as u8) as char;
            let b = (b'A' + (c2 - 0x1F1E6) as u8) as char;
            if let Some(code) = match [a, b] {
                ['H', 'K'] => Some("HK"),
                ['T', 'W'] => Some("TW"),
                ['J', 'P'] => Some("JP"),
                ['S', 'G'] => Some("SG"),
                ['U', 'S'] => Some("US"),
                ['G', 'B'] | ['U', 'K'] => Some("GB"),
                ['F', 'R'] => Some("FR"),
                ['D', 'E'] => Some("DE"),
                ['K', 'R'] => Some("KR"),
                ['N', 'L'] => Some("NL"),
                ['C', 'A'] => Some("CA"),
                ['A', 'U'] => Some("AU"),
                ['R', 'U'] => Some("RU"),
                ['C', 'H'] => Some("CH"),
                ['I', 'T'] => Some("IT"),
                ['T', 'R'] => Some("TR"),
                ['I', 'N'] => Some("IN"),
                ['A', 'E'] => Some("AE"),
                ['M', 'Y'] => Some("MY"),
                ['B', 'R'] => Some("BR"),
                ['E', 'S'] => Some("ES"),
                ['F', 'I'] => Some("FI"),
                ['N', 'O'] => Some("NO"),
                ['P', 'L'] => Some("PL"),
                ['I', 'E'] => Some("IE"),
                ['A', 'T'] => Some("AT"),
                ['G', 'R'] => Some("GR"),
                ['V', 'N'] => Some("VN"),
                ['P', 'H'] => Some("PH"),
                ['I', 'D'] => Some("ID"),
                ['T', 'H'] => Some("TH"),
                ['S', 'E'] => Some("SE"),
                ['C', 'N'] => Some("CN"),
                _ => None,
            } {
                return Some(code);
            }
        }
    }

    // 2. Multilingual region/city keywords + word-bounded ISO codes.
    let lower = trimmed.to_lowercase();
    const RULES: &[(&str, &[&str], &[&str])] = &[
        ("HK", &["香港", "hong kong", "hongkong"], &["hk"]),
        ("TW", &["台湾", "台灣", "台北", "taiwan", "taipei"], &["tw"]),
        (
            "JP",
            &[
                "日本",
                "东京",
                "東京",
                "大阪",
                "名古屋",
                "japan",
                "tokyo",
                "osaka",
            ],
            &["jp"],
        ),
        ("SG", &["新加坡", "狮城", "singapore"], &["sg"]),
        (
            "US",
            &[
                "美国",
                "美國",
                "洛杉矶",
                "硅谷",
                "圣何塞",
                "纽约",
                "西雅图",
                "芝加哥",
                "达拉斯",
                "旧金山",
                "united states",
                "america",
                "los angeles",
                "san jose",
                "san francisco",
                "seattle",
                "new york",
                "oregon",
            ],
            &["us", "usa"],
        ),
        (
            "GB",
            &[
                "英国",
                "英國",
                "伦敦",
                "london",
                "united kingdom",
                "britain",
            ],
            &["uk", "gb"],
        ),
        ("FR", &["法国", "法國", "巴黎", "france", "paris"], &["fr"]),
        (
            "DE",
            &[
                "德国",
                "德國",
                "法兰克福",
                "柏林",
                "germany",
                "frankfurt",
                "berlin",
            ],
            &["de"],
        ),
        (
            "KR",
            &["韩国", "韓國", "首尔", "首爾", "korea", "seoul"],
            &["kr"],
        ),
        (
            "NL",
            &["荷兰", "荷蘭", "阿姆斯特丹", "netherlands", "amsterdam"],
            &["nl"],
        ),
        (
            "CA",
            &[
                "加拿大",
                "多伦多",
                "温哥华",
                "canada",
                "toronto",
                "vancouver",
            ],
            &["ca"],
        ),
        (
            "AU",
            &[
                "澳大利亚",
                "澳洲",
                "悉尼",
                "australia",
                "sydney",
                "melbourne",
            ],
            &["au"],
        ),
        (
            "RU",
            &["俄罗斯", "俄羅斯", "莫斯科", "russia", "moscow"],
            &["ru"],
        ),
        (
            "CH",
            &["瑞士", "苏黎世", "switzerland", "zurich", "bern"],
            &["ch"],
        ),
        (
            "IT",
            &["意大利", "義大利", "米兰", "罗马", "italy", "milan", "rome"],
            &["it"],
        ),
        (
            "TR",
            &["土耳其", "伊斯坦布尔", "turkey", "istanbul"],
            &["tr"],
        ),
        (
            "IN",
            &["印度", "孟买", "新德里", "india", "mumbai", "delhi"],
            &["in"],
        ),
        ("AE", &["阿联酋", "迪拜", "dubai", "uae"], &["ae"]),
        (
            "MY",
            &["马来", "馬來", "吉隆坡", "malaysia", "kuala lumpur"],
            &["my"],
        ),
        (
            "BR",
            &["巴西", "圣保罗", "里约", "brazil", "sao paulo", "rio"],
            &["br"],
        ),
        (
            "ES",
            &[
                "西班牙",
                "马德里",
                "巴塞罗那",
                "spain",
                "madrid",
                "barcelona",
            ],
            &["es"],
        ),
        (
            "FI",
            &["芬兰", "芬蘭", "赫尔辛基", "finland", "helsinki"],
            &["fi"],
        ),
        ("NO", &["挪威", "奥斯陆", "norway", "oslo"], &["no"]),
        ("PL", &["波兰", "波蘭", "华沙", "poland", "warsaw"], &["pl"]),
        (
            "IE",
            &["爱尔兰", "愛爾蘭", "都柏林", "ireland", "dublin"],
            &["ie"],
        ),
        (
            "AT",
            &["奥地利", "奧地利", "维也纳", "austria", "vienna"],
            &["at"],
        ),
        ("GR", &["希腊", "希臘", "雅典", "greece", "athens"], &["gr"]),
        (
            "VN",
            &["越南", "河内", "胡志明", "vietnam", "hanoi"],
            &["vn"],
        ),
        (
            "PH",
            &["菲律宾", "菲律賓", "马尼拉", "philippines", "manila"],
            &["ph"],
        ),
        (
            "ID",
            &[
                "印尼",
                "印度尼西亚",
                "雅加达",
                "巴厘",
                "indonesia",
                "jakarta",
                "bali",
            ],
            &["id"],
        ),
        (
            "TH",
            &["泰国", "泰國", "曼谷", "thailand", "bangkok"],
            &["th"],
        ),
        (
            "SE",
            &["瑞典", "斯德哥尔摩", "sweden", "stockholm"],
            &["se"],
        ),
        (
            "CN",
            &[
                "中国", "中國", "北京", "上海", "广州", "深圳", "china", "shanghai", "beijing",
            ],
            &["cn"],
        ),
    ];

    for (code, substrings, words) in RULES {
        if substrings.iter().any(|k| lower.contains(k))
            || words.iter().any(|w| contains_word_token(&lower, w))
        {
            return Some(code);
        }
    }
    None
}

/// Renders a crisp, layout-adaptive vector landmark skyline using `rune::canvas_with` + `Shape`.
pub fn landmark_skyline_art(
    theme: &HacTheme,
    country_code: &str,
    connected: bool,
    height: f32,
) -> El {
    let meta = region_landmark_meta(country_code);
    let primary = theme.tokens.primary;
    let dark = theme.is_dark();
    let silhouette = meta.silhouette;

    let far_alpha = if connected {
        if dark { 0.24 } else { 0.16 }
    } else if dark {
        0.14
    } else {
        0.10
    };
    let mid_alpha = if connected {
        if dark { 0.36 } else { 0.24 }
    } else if dark {
        0.20
    } else {
        0.14
    };
    let front_alpha = if connected {
        if dark { 0.56 } else { 0.38 }
    } else if dark {
        0.28
    } else {
        0.20
    };
    let sun_color = if dark {
        primary.alpha(if connected { 0.34 } else { 0.16 })
    } else {
        primary.alpha(if connected { 0.24 } else { 0.14 })
    };

    canvas_with(move |[w, h], _| {
        if w <= 1.0 || h <= 1.0 {
            return Shape::new();
        }
        let far_c = primary.alpha(far_alpha);
        let mid_c = primary.alpha(mid_alpha);
        let front_c = primary.alpha(front_alpha);

        // Sun / moon glow disk
        let sun_r = (h * 0.14).clamp(8.0, 22.0);
        let sun_x = w * 0.80;
        let sun_y = h * 0.28;
        let mut s = Shape::new()
            .rounded_rect(
                [
                    sun_x - sun_r * 1.7,
                    sun_y - sun_r * 1.7,
                    sun_r * 3.4,
                    sun_r * 3.4,
                ],
                sun_r * 1.7,
                sun_color.alpha(sun_color.a * 0.45),
            )
            .rounded_rect(
                [sun_x - sun_r, sun_y - sun_r, sun_r * 2.0, sun_r * 2.0],
                sun_r,
                sun_color,
            );

        // Far ridge / mountain silhouette
        let far_pts: Vec<[f32; 2]> = match silhouette {
            LandmarkSilhouette::MountFuji => vec![
                [0.0, h],
                [0.0, h * 0.70],
                [w * 0.25, h * 0.64],
                [w * 0.46, h * 0.54],
                [w * 0.60, h * 0.22],
                [w * 0.65, h * 0.22],
                [w * 0.79, h * 0.56],
                [w, h * 0.62],
                [w, h],
            ],
            _ => vec![
                [0.0, h],
                [0.0, h * 0.66],
                [w * 0.22, h * 0.52],
                [w * 0.48, h * 0.62],
                [w * 0.74, h * 0.48],
                [w, h * 0.60],
                [w, h],
            ],
        };
        s = s.fill(far_pts, far_c);

        // Mid urban skyline blocks
        let blocks: &[(f32, f32, f32)] = match silhouette {
            LandmarkSilhouette::MarinaBay => &[
                (0.06, 0.08, 0.34),
                (0.18, 0.06, 0.44),
                (0.38, 0.07, 0.56),
                (0.50, 0.07, 0.56),
                (0.62, 0.07, 0.56),
                (0.80, 0.08, 0.38),
            ],
            LandmarkSilhouette::Taipei101 => &[
                (0.08, 0.09, 0.30),
                (0.24, 0.08, 0.40),
                (0.47, 0.06, 0.78),
                (0.62, 0.08, 0.42),
                (0.78, 0.09, 0.32),
            ],
            LandmarkSilhouette::GoldenGate => {
                &[(0.26, 0.03, 0.68), (0.66, 0.03, 0.68), (0.0, 1.0, 0.22)]
            }
            LandmarkSilhouette::EiffelTower => &[
                (0.10, 0.10, 0.32),
                (0.26, 0.09, 0.36),
                (0.68, 0.10, 0.34),
                (0.82, 0.09, 0.28),
            ],
            _ => &[
                (0.05, 0.07, 0.36),
                (0.14, 0.06, 0.48),
                (0.23, 0.08, 0.34),
                (0.36, 0.07, 0.54),
                (0.48, 0.06, 0.64),
                (0.58, 0.09, 0.44),
                (0.71, 0.07, 0.52),
                (0.83, 0.08, 0.38),
            ],
        };
        for &(x_frac, w_frac, h_frac) in blocks {
            let bx = w * x_frac;
            let bw = (w * w_frac).max(4.0);
            let bh = h * h_frac;
            s = s.rect([bx, h - bh, bw, bh], mid_c);
        }

        // Front iconic centerpiece + ground band
        s = match silhouette {
            LandmarkSilhouette::MarinaBay => s.rounded_rect(
                [w * 0.34, h * 0.38, w * 0.39, (h * 0.07).max(5.0)],
                4.0,
                front_c,
            ),
            LandmarkSilhouette::EiffelTower | LandmarkSilhouette::SeoulTower => {
                let cx = w * 0.48;
                s.fill(
                    vec![
                        [cx - w * 0.06, h],
                        [cx - w * 0.012, h * 0.20],
                        [cx + w * 0.012, h * 0.20],
                        [cx + w * 0.06, h],
                    ],
                    front_c,
                )
            }
            LandmarkSilhouette::GoldenGate => {
                let deck_y = h * 0.72;
                s.rect([0.0, deck_y, w, (h * 0.06).max(4.0)], front_c)
                    .stroke(
                        vec![
                            [0.0, deck_y],
                            [w * 0.275, h * 0.34],
                            [w * 0.47, deck_y],
                            [w * 0.675, h * 0.34],
                            [w, deck_y],
                        ],
                        2.0,
                        front_c,
                    )
            }
            _ => s,
        };

        // Ground strip
        s.rect([0.0, h * 0.84, w, h * 0.16], front_c)
    })
    .w_full()
    .h(height.max(48.0))
    .a11y_hidden()
}

/// Configuration for [`region_header_card`].
pub struct RegionHeaderSpec<'a> {
    pub country_code: &'a str,
    pub title: &'a str,
    pub subtitle: &'a str,
    pub connected: bool,
    pub locale: ResolvedLocale,
}

/// Stylized country/region visual header card combining panoramic vector landmark art,
/// flag badge, headline/city metadata, and trailing action controls (e.g. Connect button).
pub fn region_header_card(theme: &HacTheme, spec: &RegionHeaderSpec<'_>, trailing: Vec<El>) -> El {
    let t = &theme.tokens;
    let meta = region_landmark_meta(spec.country_code);
    let accent_border = if spec.connected {
        t.primary_border
    } else {
        t.card_border
    };

    let banner = landmark_skyline_art(theme, spec.country_code, spec.connected, 84.0);

    let meta_row = row()
        .w_full()
        .center_y()
        .gap(8.0)
        .child(flag_badge(theme, spec.country_code))
        .child(
            text(meta.city_label(spec.locale).to_owned())
                .font(theme.kit.ty.small_medium)
                .color(t.text_muted)
                .single_line(),
        );

    let copy = col()
        .grow(1.0)
        .shrink()
        .min_w(0.0)
        .gap(4.0)
        .child(meta_row)
        .child(
            text(spec.title.to_owned())
                .font(type_::TITLE)
                .color(t.text)
                .single_line(),
        )
        .child(
            text(spec.subtitle.to_owned())
                .font(theme.kit.ty.small)
                .color(t.text_muted)
                .single_line(),
        );

    let mut content = row()
        .w_full()
        .px(16.0)
        .py(14.0)
        .gap(12.0)
        .center_y()
        .child(copy);
    if !trailing.is_empty() {
        content = content.child(row().center_y().gap(8.0).children(trailing));
    }

    col()
        .w_full()
        .radius(t.radii.card)
        .fill(t.card)
        .border(if spec.connected { 1.3 } else { 1.0 }, accent_border)
        .child(
            el().w_full()
                .fill(t.primary.alpha(if theme.is_dark() { 0.08 } else { 0.05 }))
                .child(banner),
        )
        .child(content)
}

/// Visual preview selector tile for choosing among HacBox's 4 Dashboard styles.
pub fn dashboard_style_card<M>(
    theme: &HacTheme,
    style: DashboardStyleKind,
    label: impl Into<String>,
    selected: bool,
    key: impl Into<String>,
    on_press: impl IntoPressHandler<M>,
) -> El {
    let t = &theme.tokens;
    let label_str = label.into();
    let accent = t.primary;
    let tile_bg = t.block;

    let preview = match style {
        DashboardStyleKind::Landmark => col()
            .w_full()
            .h(48.0)
            .padding(6.0)
            .gap(4.0)
            .radius(8.0)
            .fill(tile_bg)
            .child(el().w_full().h(22.0).radius(5.0).fill(accent.alpha(0.24)))
            .child(
                row()
                    .w_full()
                    .gap(4.0)
                    .child(el().grow(1.0).h(10.0).radius(4.0).fill(t.card))
                    .child(el().grow(1.0).h(10.0).radius(4.0).fill(t.card)),
            ),
        DashboardStyleKind::Bento => col()
            .w_full()
            .h(48.0)
            .padding(6.0)
            .gap(4.0)
            .radius(8.0)
            .fill(tile_bg)
            .child(
                row()
                    .w_full()
                    .gap(4.0)
                    .child(el().grow(1.4).h(16.0).radius(4.0).fill(accent.alpha(0.24)))
                    .child(el().grow(1.0).h(16.0).radius(4.0).fill(t.card)),
            )
            .child(
                row()
                    .w_full()
                    .gap(4.0)
                    .child(el().grow(1.0).h(16.0).radius(4.0).fill(t.card))
                    .child(el().grow(1.4).h(16.0).radius(4.0).fill(t.card)),
            ),
        DashboardStyleKind::Minimal => col()
            .w_full()
            .h(48.0)
            .padding(6.0)
            .center()
            .gap(5.0)
            .radius(8.0)
            .fill(tile_bg)
            .child(el().size(20.0, 20.0).radius(10.0).fill(accent.alpha(0.32)))
            .child(el().w(44.0).h(6.0).radius(3.0).fill(t.card)),
        DashboardStyleKind::Compact => col()
            .w_full()
            .h(48.0)
            .padding(6.0)
            .gap(4.0)
            .radius(8.0)
            .fill(tile_bg)
            .child(el().w_full().h(9.0).radius(3.0).fill(accent.alpha(0.24)))
            .child(el().w_full().h(9.0).radius(3.0).fill(t.card))
            .child(el().w_full().h(9.0).radius(3.0).fill(t.card)),
    };

    col()
        .key(key.into())
        .role("radio")
        .label(label_str.clone())
        .a11y_selected(selected)
        .focusable(true)
        .cursor(Cursor::Pointer)
        .grow(1.0)
        .shrink()
        .min_w(110.0)
        .padding(8.0)
        .gap(6.0)
        .radius(t.radii.panel)
        .fill(if selected { t.primary_soft } else { t.card })
        .border(
            if selected { 1.6 } else { 1.0 },
            if selected { t.primary } else { t.card_border },
        )
        .hover_fill(if selected { t.primary_soft } else { t.hover })
        .on_press(on_press)
        .child(preview.a11y_hidden())
        .child(
            text(label_str)
                .font(if selected {
                    theme.kit.ty.small_medium
                } else {
                    theme.kit.ty.small
                })
                .color(if selected { t.primary } else { t.text_muted })
                .single_line(),
        )
}

/// Returns `(foreground, background)` colors tuned for each proxy protocol family.
pub fn protocol_badge_colors(theme: &HacTheme, protocol: &str) -> (Color, Color) {
    let dark = theme.is_dark();
    let rgb = match protocol.trim().to_ascii_uppercase().as_str() {
        "VLESS" => {
            if dark {
                0x60A5FA
            } else {
                0x0066CC
            }
        }
        "VMESS" => {
            if dark {
                0xA78BFA
            } else {
                0x6D28D9
            }
        }
        "TROJAN" => {
            if dark {
                0xFB7185
            } else {
                0xBE123C
            }
        }
        "HYSTERIA2" | "HY2" | "HYSTERIA" | "HY1" => {
            if dark {
                0x34D399
            } else {
                0x047857
            }
        }
        "TUIC" | "ANYTLS" => {
            if dark {
                0x2DD4BF
            } else {
                0x0F766E
            }
        }
        "SHADOWSOCKS" | "SS" | "SHADOWSOCKSR" | "SSR" => {
            if dark {
                0xFBBF24
            } else {
                0xB45309
            }
        }
        "WIREGUARD" | "WG" | "MASQUE" => {
            if dark {
                0xF97316
            } else {
                0xC2410C
            }
        }
        "CHAIN" => {
            if dark {
                0xE879F9
            } else {
                0xA21CAF
            }
        }
        "SOCKS5" | "SOCKS" | "HTTP" | "HTTPS" | "SSH" => {
            if dark {
                0x94A3B8
            } else {
                0x475569
            }
        }
        _ => return (theme.tokens.text_muted, theme.tokens.block),
    };
    let fg = Color::srgb(rgb);
    let bg = fg.alpha(if dark { 0.16 } else { 0.12 });
    (fg, bg)
}

/// Protocol tag pill styled with per-protocol semantic colors from [`protocol_badge_colors`].
pub fn protocol_color_badge(theme: &HacTheme, protocol: &str) -> El {
    let (fg, bg) = protocol_badge_colors(theme, protocol);
    row()
        .px(7.0)
        .py(2.5)
        .radius(theme.tokens.radii.badge)
        .center_y()
        .fill(bg)
        .child(
            text(protocol_short_tag(protocol))
                .font(theme.kit.ty.small_medium)
                .color(fg)
                .single_line(),
        )
}
