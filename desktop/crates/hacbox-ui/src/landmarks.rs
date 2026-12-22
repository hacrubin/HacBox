//! Authentic panoramic multi-layered SVG regional landmarks (25 countries/regions, 1:1 port of
//! `CountryLandmarkArt.tsx`), 4 Dashboard style widescreen wireframe preview cards (1:1 port of
//! `DashboardStylesDesktop.tsx`), node-name country inference, and semantic protocol color badges.
//!
//! Renders 100% on CPU (`CpuFirst::Only`) via `rune::svg_rgba_with_options` + bounded `Pixels`
//! cache + `SurfaceFit::Fill` anchored `(Align::Center, Align::End)` (exact `xMidYMax slice`).

use std::collections::HashMap;
#[cfg(not(test))]
use std::collections::HashSet;
use std::fmt::Write as _;
use std::sync::{LazyLock, Mutex};
#[cfg(not(test))]
use std::thread;

use rune::tok::type_;
use rune::{
    Align, Beat, Color, Cursor, Easing, El, Gradient, IntoPressHandler, LoopSpec, Pixels, Sequence,
    SurfaceFit, SvgRasterOptions, TextStyle, col, el, row, svg_rgba_with_options, text,
};

use crate::flags::country_flag_svg;
use crate::format::{normalize_country_code, protocol_short_tag};
use crate::i18n::{ResolvedLocale, UiStrings};
use crate::icons::{HacGlyph, hac_icon};
use crate::theme::{HacTheme, PaletteId, ResolvedAppearance, color_to_hex, color_to_srgb_u8};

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

/// Skyline silhouette family resolved by [`region_landmark_meta`].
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

/// All 25 country/region codes with dedicated multi-layer panoramic SVG artwork.
pub const SUPPORTED_LANDMARK_CODES: &[&str] = &[
    "JP", "HK", "US", "SG", "TW", "GB", "FR", "DE", "KR", "CN", "AU", "CA", "NL", "RU", "CH", "IT",
    "TR", "IN", "AE", "MY", "BR", "ES", "SE", "TH", "WORLD",
];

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
            city_en: "Berlin · Germany",
            city_zh: "柏林 · 德国",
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
            city_en: "Shanghai · China",
            city_zh: "上海 · 中国",
            accent_rgb: 0xDE2910,
            silhouette: LandmarkSilhouette::VictoriaHarbour,
        },
        Some(['A', 'U']) => RegionLandmarkMeta {
            code: "AU",
            city_en: "Sydney · Australia",
            city_zh: "悉尼 · 澳大利亚",
            accent_rgb: 0x00008B,
            silhouette: LandmarkSilhouette::GlobalHorizon,
        },
        Some(['C', 'A']) => RegionLandmarkMeta {
            code: "CA",
            city_en: "Toronto · Canada",
            city_zh: "多伦多 · 加拿大",
            accent_rgb: 0xDC2626,
            silhouette: LandmarkSilhouette::GlobalHorizon,
        },
        Some(['R', 'U']) => RegionLandmarkMeta {
            code: "RU",
            city_en: "Moscow · Russia",
            city_zh: "莫斯科 · 俄罗斯",
            accent_rgb: 0x0039A6,
            silhouette: LandmarkSilhouette::EuropeanSkyline,
        },
        Some(['C', 'H']) => RegionLandmarkMeta {
            code: "CH",
            city_en: "Zurich · Switzerland",
            city_zh: "苏黎世 · 瑞士",
            accent_rgb: 0xD52B1E,
            silhouette: LandmarkSilhouette::EuropeanSkyline,
        },
        Some(['I', 'T']) => RegionLandmarkMeta {
            code: "IT",
            city_en: "Rome · Italy",
            city_zh: "罗马 · 意大利",
            accent_rgb: 0x009246,
            silhouette: LandmarkSilhouette::EuropeanSkyline,
        },
        Some(['T', 'R']) => RegionLandmarkMeta {
            code: "TR",
            city_en: "Istanbul · Turkey",
            city_zh: "伊斯坦布尔 · 土耳其",
            accent_rgb: 0xE30A17,
            silhouette: LandmarkSilhouette::EuropeanSkyline,
        },
        Some(['I', 'N']) => RegionLandmarkMeta {
            code: "IN",
            city_en: "New Delhi · India",
            city_zh: "新德里 · 印度",
            accent_rgb: 0xFF9933,
            silhouette: LandmarkSilhouette::GlobalHorizon,
        },
        Some(['A', 'E']) => RegionLandmarkMeta {
            code: "AE",
            city_en: "Dubai · UAE",
            city_zh: "迪拜 · 阿联酋",
            accent_rgb: 0x00732F,
            silhouette: LandmarkSilhouette::GlobalHorizon,
        },
        Some(['M', 'Y']) => RegionLandmarkMeta {
            code: "MY",
            city_en: "Kuala Lumpur · Malaysia",
            city_zh: "吉隆坡 · 马来西亚",
            accent_rgb: 0x010066,
            silhouette: LandmarkSilhouette::GlobalHorizon,
        },
        Some(['B', 'R']) => RegionLandmarkMeta {
            code: "BR",
            city_en: "Rio · Brazil",
            city_zh: "里约 · 巴西",
            accent_rgb: 0x009C3B,
            silhouette: LandmarkSilhouette::GlobalHorizon,
        },
        Some(['E', 'S']) => RegionLandmarkMeta {
            code: "ES",
            city_en: "Barcelona · Spain",
            city_zh: "巴塞罗那 · 西班牙",
            accent_rgb: 0xAA151B,
            silhouette: LandmarkSilhouette::EuropeanSkyline,
        },
        Some(['S', 'E']) => RegionLandmarkMeta {
            code: "SE",
            city_en: "Stockholm · Sweden",
            city_zh: "斯德哥尔摩 · 瑞典",
            accent_rgb: 0x006AA7,
            silhouette: LandmarkSilhouette::EuropeanSkyline,
        },
        Some(['T', 'H']) => RegionLandmarkMeta {
            code: "TH",
            city_en: "Bangkok · Thailand",
            city_zh: "曼谷 · 泰国",
            accent_rgb: 0x2D2A4A,
            silhouette: LandmarkSilhouette::GlobalHorizon,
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

// ============================================================================
// Panoramic Multi-Layer Landmark Artwork (1:1 port of CountryLandmarkArt.tsx)
// ============================================================================

type WindowGridSpec = (f32, f32, u8, u8, f32, f32, f32, f32);
type ArchRowSpec = (&'static [f32], f32, f32, f32, f32);

struct PanoramicScene {
    key: &'static str,
    sun_x: f32,
    sun_y: f32,
    sun_r: f32,
    left_far_y: f32,
    right_far_y: f32,
    clouds: &'static str,
    far: &'static str,
    snow: Option<&'static str>,
    mid: &'static str,
    front: &'static str,
    detail_static: &'static str,
    accent: Option<&'static str>,
    win_grids: &'static [WindowGridSpec],
    arch_rows: &'static [ArchRowSpec],
}

const CLOUDS_A: &str = concat!(
    "M26,38h44a4.5,4.5 0 0 0 0,-9h-8a7,7 0 0 0 -14,-3a6,6 0 0 0 -12,3h-10a4.5,4.5 0 0 0 0,9z ",
    "M272,28h38a4,4 0 0 0 0,-8h-6a6,6 0 0 0 -12,-3a5,5 0 0 0 -10,3h-10a4,4 0 0 0 0,8z"
);

const CLOUDS_B: &str = concat!(
    "M118,32h46a4.5,4.5 0 0 0 0,-9h-8a7,7 0 0 0 -15,-3a6,6 0 0 0 -12,3h-11a4.5,4.5 0 0 0 0,9z ",
    "M326,44h42a4,4 0 0 0 0,-8h-7a6.5,6.5 0 0 0 -13,-3a5.5,5.5 0 0 0 -11,3h-11a4,4 0 0 0 0,8z"
);

const FLANK_CLOUDS: &str = concat!(
    "M-690,42h42a4.5,4.5 0 0 0 0,-9h-7a6.5,6.5 0 0 0 -13,-3a5.5,5.5 0 0 0 -11,3h-11a4.5,4.5 0 0 0 0,9z ",
    "M-496,30h38a4,4 0 0 0 0,-8h-7a6,6 0 0 0 -12,-3a5,5 0 0 0 -10,3h-9a4,4 0 0 0 0,8z ",
    "M-235,38h44a4.5,4.5 0 0 0 0,-9h-8a7,7 0 0 0 -14,-3a6,6 0 0 0 -12,3h-10a4.5,4.5 0 0 0 0,9z ",
    "M-92,50h34a4,4 0 0 0 0,-8h-6a6,6 0 0 0 -11,-3a5,5 0 0 0 -9,3h-8a4,4 0 0 0 0,8z ",
    "M488,36h38a4,4 0 0 0 0,-8h-7a6,6 0 0 0 -12,-3a5,5 0 0 0 -10,3h-9a4,4 0 0 0 0,8z ",
    "M636,48h46a4.5,4.5 0 0 0 0,-9h-8a7,7 0 0 0 -14,-3a6,6 0 0 0 -12,3h-12a4.5,4.5 0 0 0 0,9z ",
    "M892,32h40a4,4 0 0 0 0,-8h-7a6,6 0 0 0 -13,-3a5,5 0 0 0 -10,3h-10a4,4 0 0 0 0,8z ",
    "M1084,44h44a4.5,4.5 0 0 0 0,-9h-8a7,7 0 0 0 -14,-3a5.5,5.5 0 0 0 -11,3h-11a4.5,4.5 0 0 0 0,9z"
);

const FLANK_MID_LEFT: &str = concat!(
    "M-840,180 L-840,146 L-796,146 L-796,136 L-764,136 L-764,144 L-728,144 L-728,132 L-694,132 ",
    "L-694,142 L-656,142 L-656,130 L-622,130 L-622,140 L-582,140 L-582,128 L-548,128 L-548,138 ",
    "L-510,138 L-510,132 L-476,132 L-476,142 L-446,142 L-446,136 L-420,136 L-420,144 L-382,144 ",
    "L-382,134 L-354,134 L-354,142 L-326,142 L-326,128 L-298,128 ",
    "L-298,138 L-266,138 L-266,124 L-240,124 L-240,136 L-204,136 L-204,122 L-176,122 L-176,134 ",
    "L-142,134 L-142,126 L-114,126 L-114,138 L-84,138 L-84,124 L-58,124 L-58,136 L-30,136 L-30,128 ",
    "L1,128 L1,180 Z"
);

const FLANK_MID_RIGHT: &str = concat!(
    "M419,180 L419,128 L448,128 L448,136 L474,136 L474,122 L502,122 L502,136 L534,136 ",
    "L534,126 L562,126 L562,138 L596,138 L596,124 L624,124 L624,136 L658,136 L658,128 L688,128 ",
    "L688,140 L722,140 L722,132 L754,132 L754,142 L788,142 L788,136 L840,136 L840,142 L878,142 ",
    "L878,132 L914,132 L914,140 L954,140 L954,128 L990,128 L990,138 L1030,138 L1030,132 ",
    "L1068,132 L1068,142 L1110,142 L1110,134 L1150,134 L1150,144 L1196,144 L1196,138 L1260,138 L1260,180 Z"
);

const FLANK_FRONT: &str = concat!(
    "M-840,152 H1260 V180 H-840 Z ",
    "M-752,154 V144 H-724 V154 Z M-640,154 V142 H-610 V154 Z M-536,154 V140 H-506 V154 Z M-452,154 V144 H-424 V154 Z ",
    "M-346,154 V142 H-318 V154 Z M-258,154 V138 H-230 V154 Z M-188,154 V140 H-156 V154 Z ",
    "M-110,154 V136 H-80 V154 Z M-54,154 V142 H-22 V154 Z ",
    "M444,154 V140 H474 V154 Z M496,154 V136 H528 V154 Z M576,154 V140 H608 V154 Z ",
    "M654,154 V138 H684 V154 Z M736,154 V142 H766 V154 Z ",
    "M856,154 V142 H888 V154 Z M962,154 V140 H992 V154 Z M1064,154 V142 H1096 V154 Z M1168,154 V144 H1198 V154 Z"
);

const FLANK_WIN_GRIDS: &[WindowGridSpec] = &[
    (-636.0, 144.0, 3, 2, 3.0, 2.0, 2.5, 2.5),
    (-532.0, 143.0, 3, 2, 3.0, 2.0, 2.5, 2.5),
    (-254.0, 142.0, 3, 2, 3.0, 2.0, 2.5, 2.5),
    (-106.0, 140.0, 3, 2, 3.0, 2.0, 2.5, 2.5),
    (500.0, 140.0, 3, 2, 3.0, 2.0, 2.5, 2.5),
    (658.0, 142.0, 3, 2, 3.0, 2.0, 2.5, 2.5),
    (966.0, 143.0, 3, 2, 3.0, 2.0, 2.5, 2.5),
    (1068.0, 144.0, 3, 2, 3.0, 2.0, 2.5, 2.5),
];

const IT_ARCH_XS_LONG: &[f32] = &[
    120.0, 142.0, 164.0, 186.0, 208.0, 230.0, 252.0, 274.0, 294.0,
];
const IT_ARCH_XS_SHORT: &[f32] = &[120.0, 142.0, 164.0, 186.0, 208.0];
const SE_ARCH_XS: &[f32] = &[162.0, 174.0, 186.0, 198.0];

fn panoramic_scene(country_code: &str) -> &'static PanoramicScene {
    let code = normalize_country_code(country_code);
    match code {
        Some(['J', 'P']) => &SCENE_JP,
        Some(['H', 'K']) => &SCENE_HK,
        Some(['U', 'S']) => &SCENE_US,
        Some(['S', 'G']) => &SCENE_SG,
        Some(['T', 'W']) => &SCENE_TW,
        Some(['G', 'B']) => &SCENE_GB,
        Some(['F', 'R']) => &SCENE_FR,
        Some(['D', 'E']) => &SCENE_DE,
        Some(['K', 'R']) => &SCENE_KR,
        Some(['C', 'N']) => &SCENE_CN,
        Some(['A', 'U']) => &SCENE_AU,
        Some(['C', 'A']) => &SCENE_CA,
        Some(['N', 'L']) => &SCENE_NL,
        Some(['R', 'U']) => &SCENE_RU,
        Some(['C', 'H']) => &SCENE_CH,
        Some(['I', 'T']) => &SCENE_IT,
        Some(['T', 'R']) => &SCENE_TR,
        Some(['I', 'N']) => &SCENE_IN,
        Some(['A', 'E']) => &SCENE_AE,
        Some(['M', 'Y']) => &SCENE_MY,
        Some(['B', 'R']) => &SCENE_BR,
        Some(['E', 'S']) => &SCENE_ES,
        Some(['S', 'E']) => &SCENE_SE,
        Some(['T', 'H']) => &SCENE_TH,
        _ => &SCENE_WORLD,
    }
}

static SCENE_JP: PanoramicScene = PanoramicScene {
    key: "JP",
    sun_x: 332.0,
    sun_y: 42.0,
    sun_r: 15.0,
    left_far_y: 118.0,
    right_far_y: 100.0,
    clouds: concat!(
        "M24,42h46a5,5 0 0 0 0,-10h-8a8,8 0 0 0 -15,-4a7,7 0 0 0 -13,4h-10a5,5 0 0 0 0,10z ",
        "M170,28h36a4,4 0 0 0 0,-8h-6a6,6 0 0 0 -12,-3a5,5 0 0 0 -9,3h-9a4,4 0 0 0 0,8z ",
        "M356,56h42a4.5,4.5 0 0 0 0,-9h-8a7,7 0 0 0 -13,-3a6,6 0 0 0 -11,3h-10a4.5,4.5 0 0 0 0,9z"
    ),
    far: "M0,180 L0,118 Q55,98 118,116 Q165,104 218,86 L252,48 Q266,34 278,34 L290,34 Q302,34 316,48 L368,104 Q396,108 420,100 L420,180 Z",
    snow: Some(
        "M262,40 L278,34 L290,34 L306,40 L318,56 L305,52 L296,60 L285,51 L274,60 L264,51 L252,56 Z",
    ),
    mid: "M0,180 L0,132 L14,132 L14,116 L32,116 L32,126 L44,126 L44,104 L58,104 L58,122 L76,122 L76,112 L94,112 L94,128 L128,128 L128,114 L148,114 L148,100 L166,100 L166,118 L188,118 L188,126 L216,126 L216,112 L238,112 L238,128 L266,128 L266,116 L286,116 L286,126 L316,126 L316,110 L338,110 L338,124 L352,124 L356,74 L359,74 L359,46 L361,46 L361,74 L364,74 L368,124 L388,124 L388,108 L408,108 L408,122 L420,122 L420,180 Z",
    front: concat!(
        "M0,180 L0,144 L18,144 L18,128 L40,128 L40,140 L52,140 L52,180 Z ",
        "M138,180 L138,136 L154,136 L154,112 L174,112 L174,130 L194,130 L194,120 L214,120 L214,138 L244,138 L244,144 L274,144 L274,132 L294,132 L294,122 L316,122 L316,136 L340,136 L340,144 L376,144 L376,126 L398,126 L398,138 L420,138 L420,180 Z ",
        "M92.5,20 L95.5,20 L96.2,48 L99,48 L99,54 L97,54 L100.5,82 L106,82 L106,90 L103,90 C106.5,114 114,138 124,160 L124,180 L108,180 L108,158 C105,142 100,132 94,132 C88,132 83,142 80,158 L80,180 L64,180 L64,160 C74,138 81.5,114 85,90 L82,90 L82,82 L87.5,82 L91,54 L89,54 L89,48 L91.8,48 Z ",
        "M0,152 L420,152 L420,180 L0,180 Z"
    ),
    detail_static: "M92.5,58 L95.5,58 L97,78 L91,78 Z M89,94 L99,94 L102,118 L86,118 Z ",
    accent: None,
    win_grids: &[
        (22.0, 133.0, 3, 4, 3.0, 2.0, 2.5, 3.0),
        (158.0, 117.0, 3, 6, 3.0, 2.2, 2.5, 3.2),
        (198.0, 125.0, 3, 5, 3.0, 2.0, 2.5, 3.0),
        (298.0, 127.0, 3, 5, 3.2, 2.0, 2.5, 3.0),
        (380.0, 131.0, 3, 4, 3.2, 2.0, 2.5, 3.0),
    ],
    arch_rows: &[],
};

static SCENE_HK: PanoramicScene = PanoramicScene {
    key: "HK",
    sun_x: 342.0,
    sun_y: 40.0,
    sun_r: 15.0,
    left_far_y: 104.0,
    right_far_y: 108.0,
    clouds: CLOUDS_A,
    far: "M0,180 L0,104 Q56,74 128,88 Q186,62 252,78 Q318,68 378,94 L420,108 L420,180 Z",
    snow: None,
    mid: "M0,180 L0,122 L20,122 L20,96 L38,96 L38,118 L54,118 L54,84 L74,84 L74,112 L94,112 L94,94 L112,94 L112,120 L146,120 L146,72 L152,72 L152,58 L155,58 L155,44 L157,44 L157,58 L160,58 L160,72 L166,72 L166,118 L244,118 L244,86 L264,86 L264,110 L282,110 L282,66 L306,66 L306,104 L326,104 L326,90 L346,90 L346,114 L368,114 L368,100 L392,100 L392,118 L420,118 L420,180 Z",
    front: concat!(
        "M0,180 L0,136 L26,136 L26,112 L52,112 L52,128 L78,128 L78,102 L104,102 L104,132 L134,132 L134,120 L158,120 L158,140 L176,140 L176,180 Z ",
        "M180,180 L180,98 L197,81 L197,56 L214,39 L231,26 L231,180 Z ",
        "M207,44 L207,18 L209.2,18 L209.2,44 Z M221,34 L221,13 L223.2,13 L223.2,34 Z ",
        "M252,180 L252,48 L258,48 L258,40 L264,40 L264,34 L278,34 L278,40 L284,40 L284,48 L290,48 L290,180 Z ",
        "M302,180 L302,118 L328,118 L328,104 L354,104 L354,132 Q374,122 394,132 L394,116 L420,116 L420,180 Z ",
        "M0,152 L420,152 L420,180 L0,180 Z"
    ),
    detail_static: concat!(
        "M182,100 L196,114 L196,116.5 L182,102.5 Z M196,100 L182,114 L182,116.5 L196,102.5 Z ",
        "M198,82 L213,97 L213,99.5 L198,84.5 Z M213,82 L198,97 L198,99.5 L213,84.5 Z ",
        "M198,102 L213,117 L213,119.5 L198,104.5 Z M213,102 L198,117 L198,119.5 L213,104.5 Z ",
        "M215,58 L229,72 L229,74.5 L215,60.5 Z M229,58 L215,72 L215,74.5 L229,60.5 Z ",
        "M215,82 L229,96 L229,98.5 L215,84.5 Z M229,82 L215,96 L215,98.5 L229,84.5 Z ",
        "M215,102 L229,116 L229,118.5 L215,104.5 Z M229,102 L215,116 L215,118.5 L229,104.5 Z ",
        "M196,56 h1.8 v94 h-1.8 z M213,39 h1.8 v111 h-1.8 z ",
        "M260,52 h2.2 v96 h-2.2 z M268,42 h2.2 v106 h-2.2 z M276,42 h2.2 v106 h-2.2 z M283,52 h2.2 v96 h-2.2 z "
    ),
    accent: None,
    win_grids: &[
        (30.0, 118.0, 3, 5, 3.5, 2.2, 3.0, 3.5),
        (82.0, 108.0, 3, 6, 3.5, 2.2, 3.0, 3.5),
        (332.0, 110.0, 3, 6, 3.5, 2.2, 3.0, 3.5),
    ],
    arch_rows: &[],
};

static SCENE_US: PanoramicScene = PanoramicScene {
    key: "US",
    sun_x: 68.0,
    sun_y: 40.0,
    sun_r: 15.0,
    left_far_y: 96.0,
    right_far_y: 112.0,
    clouds: CLOUDS_B,
    far: "M0,180 L0,96 Q48,74 108,94 Q170,114 238,104 Q312,86 380,104 L420,112 L420,180 Z",
    snow: None,
    mid: "M0,180 L0,134 Q60,126 120,136 L252,136 L252,114 L272,114 L272,126 L286,126 L296,46 L306,126 L318,126 L318,100 L338,100 L338,118 L348,118 L348,66 Q358,52 368,66 L368,116 L382,116 L382,94 L402,94 L402,116 L420,116 L420,180 Z",
    front: concat!(
        "M100,156 L100,48 L104,48 L104,40 L108,40 L108,156 Z M116,156 L116,40 L120,40 L120,48 L124,48 L124,156 Z ",
        "M104,54 H120 V61 H104 Z M102,74 H122 V82 H102 Z M101,96 H123 V104 H101 Z M96,144 H128 V158 H96 Z ",
        "M268,156 L268,48 L272,48 L272,40 L276,40 L276,156 Z M284,156 L284,40 L288,40 L288,48 L292,48 L292,156 Z ",
        "M272,54 H288 V61 H272 Z M270,74 H290 V82 H270 Z M269,96 H291 V104 H269 Z M264,144 H296 V158 H264 Z ",
        "M0,126 H420 V135 H0 Z ",
        "M0,121 Q58,114 108,45 L114,47 Q62,120 0,126 Z ",
        "M114,47 Q196,140 278,47 L282,45 Q196,148 110,45 Z ",
        "M282,45 Q346,114 420,121 L420,126 Q342,120 278,47 Z ",
        "M32,115 h2 v14 h-2 z M52,106 h2 v23 h-2 z M72,92 h2 v37 h-2 z M90,72 h2 v57 h-2 z ",
        "M138,76 h2 v53 h-2 z M158,96 h2 v33 h-2 z M178,108 h2 v21 h-2 z M196,112 h2 v17 h-2 z M214,108 h2 v21 h-2 z M234,96 h2 v33 h-2 z M254,76 h2 v53 h-2 z ",
        "M306,72 h2 v57 h-2 z M324,92 h2 v37 h-2 z M344,106 h2 v23 h-2 z M366,115 h2 v14 h-2 z ",
        "M0,150 L420,150 L420,180 L0,180 Z"
    ),
    detail_static: "",
    accent: None,
    win_grids: &[
        (10.0, 129.0, 28, 1, 7.0, 2.5, 7.5, 0.0),
        (322.0, 106.0, 3, 4, 3.0, 2.0, 2.5, 3.0),
        (353.0, 72.0, 3, 8, 2.8, 2.0, 2.4, 3.5),
        (386.0, 100.0, 3, 4, 3.0, 2.0, 2.5, 3.0),
    ],
    arch_rows: &[],
};

static SCENE_SG: PanoramicScene = PanoramicScene {
    key: "SG",
    sun_x: 348.0,
    sun_y: 36.0,
    sun_r: 14.0,
    left_far_y: 132.0,
    right_far_y: 130.0,
    clouds: CLOUDS_A,
    far: "M0,180 L0,132 Q110,118 220,128 Q325,118 420,130 L420,180 Z",
    snow: None,
    mid: concat!(
        "M0,180 L0,114 L20,114 L20,94 L40,94 L40,108 L56,108 L56,74 L78,74 L78,104 L96,104 L96,88 L114,88 L114,122 L320,122 L320,130 L420,130 L420,180 Z ",
        "M372,60 A33,33 0 1,0 372,126 A33,33 0 1,0 372,60 Z M372,65.5 A27.5,27.5 0 1,1 372,120.5 A27.5,27.5 0 1,1 372,65.5 Z M358,148 L372,93 L386,148 Z"
    ),
    front: concat!(
        "M108,50 L264,50 Q280,50 288,43 Q282,59 264,60 L122,60 Q112,60 108,50 Z ",
        "M130,59 L154,59 L158,158 L122,158 Z M178,59 L202,59 L206,158 L170,158 Z M226,59 L250,59 L254,158 L218,158 Z ",
        "M52,154 L40,126 L64,138 L60,112 L78,132 L86,108 L92,134 L112,122 L100,154 Z ",
        "M298,154 L300,116 Q286,112 280,102 L304,108 L326,102 Q320,112 306,116 L308,154 Z ",
        "M332,154 L334,126 Q324,122 320,115 L337,119 L352,115 Q348,122 338,126 L340,154 Z M0,150 H420 V180 H0 Z"
    ),
    detail_static: "M140,66 h2.5 v82 h-2.5 z M188,66 h2.5 v82 h-2.5 z M236,66 h2.5 v82 h-2.5 z ",
    accent: None,
    win_grids: &[
        (131.0, 72.0, 2, 10, 3.0, 2.0, 13.0, 5.5),
        (179.0, 72.0, 2, 10, 3.0, 2.0, 13.0, 5.5),
        (227.0, 72.0, 2, 10, 3.0, 2.0, 13.0, 5.5),
        (60.0, 80.0, 3, 6, 3.2, 2.0, 2.5, 3.5),
        (24.0, 100.0, 3, 5, 3.0, 2.0, 2.5, 3.2),
    ],
    arch_rows: &[],
};

static SCENE_TW: PanoramicScene = PanoramicScene {
    key: "TW",
    sun_x: 330.0,
    sun_y: 40.0,
    sun_r: 15.0,
    left_far_y: 108.0,
    right_far_y: 102.0,
    clouds: CLOUDS_A,
    far: "M0,180 L0,108 Q64,82 140,100 Q220,76 300,96 Q364,84 420,102 L420,180 Z",
    snow: None,
    mid: "M0,180 L0,130 L24,130 L24,110 L46,110 L46,124 L68,124 L68,96 L92,96 L92,118 L116,118 L116,104 L140,104 L140,126 L266,126 L266,94 L290,94 L290,116 L312,116 L312,102 L338,102 L338,122 L364,122 L364,108 L392,108 L392,126 L420,126 L420,180 Z",
    front: concat!(
        "M0,180 L0,140 L28,140 L28,120 L56,120 L56,134 L86,134 L86,114 L118,114 L118,136 L148,136 L148,180 Z ",
        "M208.5,14 L211.5,14 L212.5,32 L216,32 L217,38 L203,38 L204,32 L207.5,32 Z ",
        "M199,39 L221,39 L219,50 L201,50 Z M198,50 L222,50 L220,61 L200,61 Z ",
        "M197,61 L223,61 L221,72 L199,72 Z M196,72 L224,72 L222,83 L198,83 Z ",
        "M195,83 L225,83 L223,94 L197,94 Z M194,94 L226,94 L224,105 L196,105 Z ",
        "M193,105 L227,105 L225,116 L195,116 Z M192,116 L228,116 L226,127 L194,127 Z ",
        "M186,127 L234,127 L238,162 L182,162 Z ",
        "M258,180 L258,86 L278,66 L292,86 L292,180 Z ",
        "M306,180 L306,122 L336,122 L336,110 L366,110 L366,132 L396,132 L396,122 L420,122 L420,180 Z ",
        "M0,152 L420,152 L420,180 L0,180 Z"
    ),
    detail_static: concat!(
        "M201,49.5 h18 v1.5 h-18 z M200,60.5 h20 v1.5 h-20 z M199,71.5 h22 v1.5 h-22 z ",
        "M198,82.5 h24 v1.5 h-24 z M197,93.5 h26 v1.5 h-26 z M196,104.5 h28 v1.5 h-28 z M195,115.5 h30 v1.5 h-30 z ",
        "M206,120 a4,4 0 1,0 8,0 a4,4 0 1,0 -8,0 z ",
        "M266,86 h2 v60 h-2 z M274,76 h2 v70 h-2 z M282,86 h2 v60 h-2 z "
    ),
    accent: None,
    win_grids: &[
        (90.0, 120.0, 4, 5, 3.2, 2.0, 2.8, 3.2),
        (340.0, 116.0, 4, 6, 3.2, 2.0, 2.8, 3.2),
    ],
    arch_rows: &[],
};

static SCENE_GB: PanoramicScene = PanoramicScene {
    key: "GB",
    sun_x: 344.0,
    sun_y: 38.0,
    sun_r: 14.0,
    left_far_y: 128.0,
    right_far_y: 126.0,
    clouds: CLOUDS_A,
    far: "M0,180 L0,128 Q115,116 230,126 Q335,116 420,126 L420,180 Z",
    snow: None,
    mid: concat!(
        "M0,180 L0,124 L26,124 L26,104 L52,104 L52,122 L176,122 L192,36 L208,122 L236,122 L236,104 Q248,74 260,104 L260,122 L386,122 L386,106 L420,106 L420,180 Z ",
        "M324,52 A38,38 0 1,0 324,128 A38,38 0 1,0 324,52 Z M324,58 A32,32 0 1,1 324,122 A32,32 0 1,1 324,58 Z ",
        "M323,58 h2 v64 h-2 z M292,89 h64 v2 h-64 z M304,154 L324,90 L344,154 Z"
    ),
    front: concat!(
        "M0,180 L0,132 L20,132 L20,118 L74,118 L74,154 L0,154 Z ",
        "M100.5,20 L103.5,20 L105,36 L111,50 L118,56 L118,62 L120,62 L120,158 L84,158 L84,62 L86,62 L86,56 L93,50 L99,36 Z ",
        "M120,158 L120,114 L126,104 L132,114 L148,114 L154,96 L160,114 L176,114 L182,104 L188,114 L206,114 L206,158 Z ",
        "M214,136 H420 V143 H214 Z M234,154 L234,98 L242,84 L250,98 L250,154 Z M296,154 L296,98 L304,84 L312,98 L312,154 Z M248,100 H298 V106 H248 Z ",
        "M0,152 H420 V180 H0 Z"
    ),
    detail_static: "M102,68 A10,10 0 1,0 102,88 A10,10 0 1,0 102,68 Z ",
    accent: Some("M101,71 h2 v7 h5 v2 h-7 z"),
    win_grids: &[
        (90.0, 96.0, 4, 6, 3.0, 5.0, 3.0, 3.5),
        (126.0, 120.0, 9, 3, 4.0, 5.0, 4.5, 4.0),
        (26.0, 124.0, 5, 3, 4.0, 4.0, 4.5, 4.0),
    ],
    arch_rows: &[],
};

static SCENE_FR: PanoramicScene = PanoramicScene {
    key: "FR",
    sun_x: 344.0,
    sun_y: 40.0,
    sun_r: 15.0,
    left_far_y: 126.0,
    right_far_y: 124.0,
    clouds: CLOUDS_A,
    far: "M0,180 L0,126 Q90,114 195,124 Q310,110 420,124 L420,180 Z",
    snow: None,
    mid: "M0,180 L0,124 L18,124 L24,114 L46,114 L52,124 L84,124 L84,116 L114,116 L114,128 L272,128 L272,116 L282,116 Q296,94 310,116 L320,116 L320,124 L350,124 L356,114 L384,114 L390,124 L420,124 L420,180 Z",
    front: concat!(
        "M0,180 L0,136 L14,126 L38,126 L44,136 L54,136 L54,106 L52,106 L52,102 L110,102 L110,106 L108,106 L108,156 L92,156 L92,134 A11,13 0 0 0 70,134 L70,156 L54,156 L54,180 Z ",
        "M208.8,16 L211.2,16 L212,32 L215.5,32 L215.5,37 L213.2,37 C215,62 219,86 226,104 L231,104 L231,110 L228.5,110 C235,126 244,142 256,158 L256,180 L234,180 L234,156 C230,141 221,132 210,132 C199,132 190,141 186,156 L186,180 L164,180 L164,158 C176,142 185,126 191.5,110 L189,110 L189,104 L194,104 C201,86 205,62 206.8,37 L204.5,37 L204.5,32 L208,32 Z ",
        "M278,180 L278,132 L286,124 L312,124 L318,132 L334,132 L334,106 L346,106 L346,118 L358,118 L358,106 L370,106 L370,132 L384,132 L390,124 L414,124 L420,132 L420,180 Z ",
        "M0,152 L420,152 L420,180 L0,180 Z"
    ),
    detail_static: concat!(
        "M207,46 L213,46 L216,74 L204,74 Z M202,82 L218,82 L222,102 L198,102 Z M195,112 L225,112 L229,124 L191,124 Z ",
        "M56,112 H106 V114.5 H56 Z "
    ),
    accent: None,
    win_grids: &[
        (14.0, 134.0, 4, 3, 3.0, 3.5, 3.0, 3.0),
        (288.0, 132.0, 4, 3, 3.0, 3.5, 3.0, 3.0),
        (390.0, 132.0, 4, 3, 3.0, 3.5, 3.0, 3.0),
    ],
    arch_rows: &[],
};

static SCENE_DE: PanoramicScene = PanoramicScene {
    key: "DE",
    sun_x: 74.0,
    sun_y: 40.0,
    sun_r: 14.0,
    left_far_y: 126.0,
    right_far_y: 124.0,
    clouds: CLOUDS_B,
    far: "M0,180 L0,126 Q120,116 240,124 Q340,114 420,124 L420,180 Z",
    snow: None,
    mid: concat!(
        "M0,180 L0,124 L20,124 L20,106 L32,106 L32,100 Q54,72 76,100 L76,106 L88,106 L88,124 L134,124 L134,108 L168,108 L168,124 L288,124 L288,106 L316,106 L316,124 L374,124 L374,104 L402,104 L402,122 L420,122 L420,180 Z ",
        "M336.8,14 H339.2 V46 H336.8 Z M338,45 A13,13 0 1,0 338,71 A13,13 0 1,0 338,45 Z M334,70 L342,70 L346,158 L330,158 Z"
    ),
    front: concat!(
        "M0,180 L0,132 L28,132 L28,122 L66,122 L66,136 L112,136 L112,180 Z ",
        "M122,82 H276 V94 H122 Z M168,68 H230 V82 H168 Z ",
        "M184,68 L188,54 L194,60 L199,50 L204,60 L210,54 L214,68 Z ",
        "M128,94 H140 V156 H128 Z M152,94 H164 V156 H152 Z M176,94 H188 V156 H176 Z M210,94 H222 V156 H210 Z M234,94 H246 V156 H234 Z M258,94 H270 V156 H258 Z ",
        "M296,180 L296,130 L322,130 L322,118 L368,118 L368,132 L396,132 L396,120 L420,120 L420,180 Z M0,152 H420 V180 H0 Z"
    ),
    detail_static: concat!(
        "M126,86 H272 V88.5 H126 Z M172,73 H226 V75.5 H172 Z ",
        "M329,56 H347 V58.5 H329 Z M332,51 H344 V53 H332 Z M332,63 H344 V65 H332 Z "
    ),
    accent: None,
    win_grids: &[
        (32.0, 128.0, 5, 3, 3.5, 3.0, 3.0, 3.5),
        (374.0, 126.0, 4, 3, 3.5, 3.0, 3.0, 3.5),
    ],
    arch_rows: &[],
};

static SCENE_KR: PanoramicScene = PanoramicScene {
    key: "KR",
    sun_x: 340.0,
    sun_y: 38.0,
    sun_r: 14.0,
    left_far_y: 118.0,
    right_far_y: 102.0,
    clouds: CLOUDS_A,
    far: "M0,180 L0,118 Q62,92 128,74 Q188,58 242,88 Q314,108 420,102 L420,180 Z",
    snow: None,
    mid: concat!(
        "M158,18 L160,18 L161,42 L166,42 L168,48 L150,48 L152,42 L157,42 Z M155,48 H163 V90 H155 Z ",
        "M0,180 L0,128 L28,128 L28,112 L52,112 L52,126 L108,126 L108,110 L132,110 L132,126 L212,126 L212,108 L240,108 L240,124 L268,124 L268,96 L292,96 L292,120 L364,120 L364,106 L392,106 L392,124 L420,124 L420,180 Z"
    ),
    front: concat!(
        "M32,124 Q86,108 140,124 L132,130 H40 Z M46,108 Q86,94 126,108 L118,116 H54 Z M48,130 H124 V156 H48 Z ",
        "M168,180 L168,122 L198,122 L198,134 L224,134 L224,114 L254,114 L254,132 L286,132 L286,180 Z ",
        "M318,16 L328,16 L342,158 L304,158 Z ",
        "M358,180 L358,122 L386,122 L386,132 L420,132 L420,180 Z M0,152 H420 V180 H0 Z"
    ),
    detail_static: concat!(
        "M58,134 H66 V152 H58 Z M76,134 H96 V152 H76 Z M106,134 H114 V152 H106 Z ",
        "M322,22 h2 v130 h-2 z M314,66 H332 V68 H314 Z M312,92 H334 V94 H312 Z M310,118 H336 V120 H310 Z "
    ),
    accent: None,
    win_grids: &[
        (172.0, 128.0, 4, 4, 3.2, 2.2, 3.0, 3.2),
        (228.0, 120.0, 4, 5, 3.2, 2.2, 3.0, 3.2),
    ],
    arch_rows: &[],
};

static SCENE_CN: PanoramicScene = PanoramicScene {
    key: "CN",
    sun_x: 344.0,
    sun_y: 38.0,
    sun_r: 14.0,
    left_far_y: 134.0,
    right_far_y: 132.0,
    clouds: CLOUDS_A,
    far: "M0,180 L0,134 Q140,122 280,132 Q360,126 420,132 L420,180 Z",
    snow: None,
    mid: "M0,180 L0,124 L26,124 L26,104 L52,104 L52,122 L76,122 L76,92 L102,92 L102,118 L296,118 L296,94 L322,94 L322,116 L354,116 L354,100 L384,100 L384,120 L420,120 L420,180 Z",
    front: concat!(
        "M0,180 L0,134 L34,134 L34,118 L72,118 L72,136 L102,136 L102,180 Z ",
        "M134.8,16 H137.2 V48 H134.8 Z M136,48 A9.5,9.5 0 1,0 136,67 A9.5,9.5 0 1,0 136,48 Z ",
        "M132,66 H140 V92 H132 Z M136,89 A14.5,14.5 0 1,0 136,118 A14.5,14.5 0 1,0 136,89 Z ",
        "M126,114 L112,158 H120 L132,118 Z M146,114 L160,158 H152 L140,118 Z M133,116 H139 V158 H133 Z ",
        "M198.5,38 L201.5,38 L204,52 L209,52 L211,64 L214,64 L216,158 L184,158 L186,64 L189,64 L191,52 L196,52 Z ",
        "M234,158 C236,104 242,56 254,18 L266,28 C272,72 272,116 270,158 Z ",
        "M290,34 L318,34 L322,158 L286,158 Z ",
        "M342,180 L342,116 L374,116 L374,130 L402,130 L402,118 L420,118 L420,180 Z M0,152 H420 V180 H0 Z"
    ),
    detail_static: concat!(
        "M295,43 H313 L315,57 H293 Z ",
        "M246,152 C249,108 254,68 261,32 L263.5,34 C256.5,70 251.5,110 248.5,152 Z ",
        "M192,70 H208 V72 H192 Z M190,84 H210 V86 H190 Z M189,98 H211 V100 H189 Z M188,112 H212 V114 H188 Z "
    ),
    accent: None,
    win_grids: &[
        (38.0, 124.0, 5, 4, 3.2, 2.2, 3.0, 3.2),
        (346.0, 122.0, 4, 5, 3.2, 2.2, 3.0, 3.2),
    ],
    arch_rows: &[],
};

static SCENE_AU: PanoramicScene = PanoramicScene {
    key: "AU",
    sun_x: 74.0,
    sun_y: 40.0,
    sun_r: 15.0,
    left_far_y: 126.0,
    right_far_y: 124.0,
    clouds: CLOUDS_B,
    far: "M0,180 L0,126 Q110,114 235,122 Q340,112 420,124 L420,180 Z",
    snow: None,
    mid: concat!(
        "M0,180 L0,130 L42,130 L42,96 L56,96 L56,130 L216,130 L216,96 L230,96 L230,130 L294,130 L294,92 L318,92 L318,114 L338,114 L338,76 L362,76 L362,108 L382,108 L382,94 L406,94 L406,118 L420,118 L420,180 Z ",
        "M52,118 Q136,42 220,118 L214,124 Q136,56 58,124 Z M42,118 H230 V125 H42 Z ",
        "M74,102 h2 v18 h-2 z M94,88 h2 v32 h-2 z M114,78 h2 v42 h-2 z M135,74 h2 v46 h-2 z M156,78 h2 v42 h-2 z M176,88 h2 v32 h-2 z M196,102 h2 v18 h-2 z"
    ),
    front: concat!(
        "M138,148 Q144,104 176,88 Q166,116 174,148 Z ",
        "M168,148 Q174,80 220,56 Q204,102 218,148 Z ",
        "M208,148 Q214,90 256,68 Q242,108 254,148 Z ",
        "M248,148 Q258,108 286,94 Q276,122 284,148 Z ",
        "M290,148 Q302,110 330,96 Q316,124 328,148 Z ",
        "M324,148 Q336,122 356,114 Q346,132 354,148 Z ",
        "M118,144 H374 V156 H118 Z M0,152 H420 V180 H0 Z"
    ),
    detail_static: "M184,142 Q188,98 214,72 Q202,104 206,142 Z M222,142 Q226,104 250,82 Q240,110 244,142 Z M298,142 Q306,118 324,104 Q316,124 320,142 Z ",
    accent: None,
    win_grids: &[
        (342.0, 84.0, 3, 7, 3.2, 2.2, 2.8, 3.4),
        (298.0, 98.0, 3, 5, 3.0, 2.0, 2.8, 3.2),
    ],
    arch_rows: &[],
};

static SCENE_CA: PanoramicScene = PanoramicScene {
    key: "CA",
    sun_x: 344.0,
    sun_y: 38.0,
    sun_r: 14.0,
    left_far_y: 132.0,
    right_far_y: 132.0,
    clouds: CLOUDS_A,
    far: "M0,180 L0,132 Q140,122 280,132 Q360,126 420,132 L420,180 Z",
    snow: None,
    mid: "M0,180 L0,122 L28,122 L28,102 L54,102 L54,118 L82,118 L82,88 L110,88 L110,116 L248,116 L248,84 L276,84 L276,108 L302,108 L302,94 L330,94 L330,116 L362,116 L362,102 L392,102 L392,122 L420,122 L420,180 Z",
    front: concat!(
        "M0,180 L0,134 L34,134 L34,112 L68,112 L68,128 L104,128 L104,180 Z ",
        "M154.8,12 H157.2 V42 H154.8 Z M151,42 H161 V47 H151 Z M153.5,47 H158.5 V56 H153.5 Z ",
        "M141,56 L171,56 L168,66 L144,66 Z M148,66 L164,66 L162,72 L150,72 Z M151,72 L161,72 L166,158 L146,158 Z ",
        "M176,154 V134 Q216,100 256,134 V154 Z ",
        "M268,180 L268,94 L298,94 L298,74 L330,74 L330,108 L360,108 L360,96 L390,96 L390,122 L420,122 L420,180 Z M0,152 H420 V180 H0 Z"
    ),
    detail_static: "M145,59.5 H167 V62.5 H145 Z M190,136 H242 V139 H190 Z M196,126 H236 V128.5 H196 Z ",
    accent: None,
    win_grids: &[
        (38.0, 118.0, 4, 5, 3.5, 2.2, 3.0, 3.2),
        (302.0, 82.0, 4, 9, 3.5, 2.2, 3.0, 3.8),
        (272.0, 102.0, 4, 7, 3.2, 2.2, 2.8, 3.5),
    ],
    arch_rows: &[],
};

static SCENE_NL: PanoramicScene = PanoramicScene {
    key: "NL",
    sun_x: 74.0,
    sun_y: 38.0,
    sun_r: 14.0,
    left_far_y: 130.0,
    right_far_y: 130.0,
    clouds: CLOUDS_B,
    far: "M0,180 L0,130 Q140,122 280,130 Q360,124 420,130 L420,180 Z",
    snow: None,
    mid: "M0,180 L0,120 L24,120 L34,104 L44,120 L76,120 L76,106 L104,106 L104,122 L284,122 L284,106 L312,106 L312,122 L420,122 L420,180 Z",
    front: concat!(
        "M8,156 V108 H16 V100 H24 V92 H34 V100 H42 V108 H50 V156 Z ",
        "M52,156 V104 Q66,84 80,104 V156 Z ",
        "M82,156 V106 L100,86 L118,106 V156 Z ",
        "M120,156 V100 H128 V92 H144 V100 H152 V156 Z ",
        "M154,156 V108 Q162,92 172,88 Q182,92 190,108 V156 Z ",
        "M192,156 V102 L210,84 L228,102 V156 Z ",
        "M230,156 V110 H238 V102 H254 V110 H262 V156 Z ",
        "M314,158 L322,82 Q334,70 346,82 L354,158 Z ",
        "M334,82 L292,40 L297,35 L334,76 L371,35 L376,40 L338,82 L376,120 L371,125 L334,88 L297,125 L292,120 Z ",
        "M0,152 H420 V180 H0 Z"
    ),
    detail_static: "M329,134 A5,7 0 0 1 339,134 V152 H329 Z M330,104 H338 V114 H330 Z ",
    accent: None,
    win_grids: &[
        (16.0, 114.0, 3, 4, 5.0, 6.0, 4.5, 4.0),
        (58.0, 112.0, 2, 4, 6.0, 6.0, 5.0, 4.0),
        (89.0, 112.0, 3, 4, 5.0, 6.0, 4.0, 4.0),
        (126.0, 108.0, 3, 4, 5.0, 6.0, 4.0, 4.0),
        (161.0, 114.0, 3, 4, 5.0, 6.0, 4.0, 4.0),
        (199.0, 110.0, 3, 4, 5.0, 6.0, 4.0, 4.0),
    ],
    arch_rows: &[],
};

static SCENE_RU: PanoramicScene = PanoramicScene {
    key: "RU",
    sun_x: 344.0,
    sun_y: 38.0,
    sun_r: 14.0,
    left_far_y: 128.0,
    right_far_y: 126.0,
    clouds: CLOUDS_A,
    far: "M0,180 L0,128 Q130,118 260,126 Q350,118 420,126 L420,180 Z",
    snow: None,
    mid: "M0,180 L0,122 L34,122 L34,104 L62,104 L62,122 L322,122 L322,88 L342,88 L342,104 L358,104 L358,72 L380,72 L380,106 L404,106 L404,120 L420,120 L420,180 Z",
    front: concat!(
        "M0,154 V126 H12 V132 H24 V126 H36 V132 H48 V126 H60 V132 H72 V126 H80 V154 Z ",
        "M98,28 L100,28 L101,44 L108,68 L114,74 V156 H84 V74 L90,68 L97,44 Z ",
        "M224,20 L228,20 L229,34 L240,78 H212 L223,34 Z ",
        "M176,72 C164,84 164,96 176,102 C188,96 188,84 176,72 Z M168,100 H184 V156 H168 Z ",
        "M200,56 C187,70 187,84 200,90 C213,84 213,70 200,56 Z M190,88 H210 V156 H190 Z ",
        "M252,56 C239,70 239,84 252,90 C265,84 265,70 252,56 Z M242,88 H262 V156 H242 Z ",
        "M276,72 C264,84 264,96 276,102 C288,96 288,84 276,72 Z M268,100 H284 V156 H268 Z ",
        "M162,118 H290 V156 H162 Z ",
        "M306,154 V126 H318 V132 H330 V126 H342 V132 H354 V126 H366 V132 H378 V126 H420 V154 Z M0,152 H420 V180 H0 Z"
    ),
    detail_static: concat!(
        "M99,82 A7,7 0 1,0 99,96 A7,7 0 1,0 99,82 Z ",
        "M216,136 A10,12 0 0 1 236,136 V152 H216 Z M172,138 A5,6 0 0 1 182,138 V152 H172 Z M270,138 A5,6 0 0 1 280,138 V152 H270 Z ",
        "M195,98 H205 V108 H195 Z M247,98 H257 V108 H247 Z M221,84 H231 V98 H221 Z"
    ),
    accent: None,
    win_grids: &[],
    arch_rows: &[],
};

static SCENE_CH: PanoramicScene = PanoramicScene {
    key: "CH",
    sun_x: 342.0,
    sun_y: 36.0,
    sun_r: 14.0,
    left_far_y: 114.0,
    right_far_y: 108.0,
    clouds: CLOUDS_A,
    far: "M0,180 L0,114 L46,78 L88,106 L140,66 L192,102 L248,30 L276,42 L316,96 L364,74 L420,108 L420,180 Z",
    snow: Some(
        "M248,30 L276,42 L292,66 L274,60 L262,72 L248,58 L234,68 L224,58 Z M140,66 L158,80 L146,78 L138,85 L128,78 Z",
    ),
    mid: "M0,180 L0,126 Q72,106 154,124 Q246,104 340,122 L420,116 L420,180 Z",
    front: concat!(
        "M18,154 L26,124 L34,154 Z M36,154 L42,132 L48,154 Z ",
        "M68,156 V120 L92,106 L116,120 V156 Z ",
        "M150,156 V84 Q158,72 166,84 V156 Z M184,156 V84 Q192,72 200,84 V156 Z M164,116 H186 V156 H164 Z ",
        "M234,156 V128 L256,114 L278,128 V156 Z M294,156 V132 L314,120 L334,132 V156 Z ",
        "M356,154 L364,122 L372,154 Z M378,154 L388,116 L398,154 Z M0,150 H420 V180 H0 Z"
    ),
    detail_static: "M154,96 H162 V108 H154 Z M188,96 H196 V108 H188 Z M154,118 H162 V130 H154 Z M188,118 H196 V130 H188 Z ",
    accent: None,
    win_grids: &[
        (76.0, 126.0, 4, 2, 5.0, 5.0, 4.0, 4.0),
        (242.0, 132.0, 4, 2, 4.5, 4.5, 3.5, 3.5),
    ],
    arch_rows: &[],
};

static SCENE_IT: PanoramicScene = PanoramicScene {
    key: "IT",
    sun_x: 344.0,
    sun_y: 38.0,
    sun_r: 15.0,
    left_far_y: 124.0,
    right_far_y: 120.0,
    clouds: CLOUDS_A,
    far: "M0,180 L0,124 Q110,108 220,122 Q330,106 420,120 L420,180 Z",
    snow: None,
    mid: "M0,180 L0,126 L26,126 L26,112 H44 Q64,74 84,112 H102 V126 L420,126 L420,180 Z M62,74 H66 V86 H62 Z",
    front: concat!(
        "M22,154 Q28,104 34,154 Z M42,154 Q46,118 50,154 Z ",
        "M108,156 V66 Q162,56 232,62 L242,84 Q280,84 312,92 V156 Z ",
        "M340,154 Q346,108 352,154 Z M362,154 Q366,120 370,154 Z M382,154 Q388,112 394,154 Z M0,150 H420 V180 H0 Z"
    ),
    detail_static: "",
    accent: None,
    win_grids: &[],
    arch_rows: &[
        (IT_ARCH_XS_LONG, 134.0, 6.0, 7.0, 148.0),
        (IT_ARCH_XS_LONG, 108.0, 6.0, 7.0, 122.0),
        (IT_ARCH_XS_SHORT, 82.0, 6.0, 7.0, 96.0),
    ],
};

static SCENE_TR: PanoramicScene = PanoramicScene {
    key: "TR",
    sun_x: 344.0,
    sun_y: 38.0,
    sun_r: 15.0,
    left_far_y: 126.0,
    right_far_y: 124.0,
    clouds: CLOUDS_A,
    far: "M0,180 L0,126 Q115,112 240,122 Q340,110 420,124 L420,180 Z",
    snow: None,
    mid: concat!(
        "M0,180 L0,130 H248 V122 H420 V180 Z ",
        "M268,144 V78 H276 V144 Z M372,144 V78 H380 V144 Z ",
        "M234,122 Q256,112 272,82 Q324,126 376,82 Q398,112 420,122 L420,126 Q396,116 376,87 Q324,132 272,87 Q254,116 234,126 Z"
    ),
    front: concat!(
        "M26,156 V96 L36,78 L46,96 V156 Z ",
        "M138,108 Q178,54 218,108 Z M112,126 Q142,92 172,126 Z M184,126 Q214,92 244,126 Z M106,122 H250 V156 H106 Z ",
        "M90,156 V56 L94,38 L98,56 V156 Z M122,156 V48 L126,30 L130,48 V156 Z ",
        "M226,156 V48 L230,30 L234,48 V156 Z M258,156 V56 L262,38 L266,56 V156 Z M0,150 H420 V180 H0 Z"
    ),
    detail_static: "M166,138 A12,13 0 0 1 190,138 V152 H166 Z M136,138 A8,9 0 0 1 152,138 V152 H136 Z M204,138 A8,9 0 0 1 220,138 V152 H204 Z ",
    accent: None,
    win_grids: &[(146.0, 108.0, 6, 1, 6.0, 6.0, 4.5, 0.0)],
    arch_rows: &[],
};

static SCENE_IN: PanoramicScene = PanoramicScene {
    key: "IN",
    sun_x: 344.0,
    sun_y: 38.0,
    sun_r: 15.0,
    left_far_y: 130.0,
    right_far_y: 128.0,
    clouds: CLOUDS_A,
    far: "M0,180 L0,130 Q140,120 280,128 Q360,120 420,128 L420,180 Z",
    snow: None,
    mid: "M0,180 L0,132 L32,132 Q48,112 64,132 L356,132 Q372,112 388,132 L420,132 L420,180 Z",
    front: concat!(
        "M74,154 V66 L78,56 L82,66 V154 Z M112,154 V80 L115.5,72 L119,80 V154 Z ",
        "M301,154 V80 L304.5,72 L308,80 V154 Z M338,154 V66 L342,56 L346,66 V154 Z ",
        "M208.5,24 H211.5 V40 H208.5 Z M210,38 C184,56 184,78 190,88 H230 C236,78 236,56 210,38 Z ",
        "M164,74 C154,82 154,90 158,96 H170 C174,90 174,82 164,74 Z M256,74 C246,82 246,90 250,96 H262 C266,90 266,82 256,74 Z ",
        "M132,154 V96 H184 V86 H236 V96 H288 V154 Z M60,148 H360 V156 H60 Z M0,152 H420 V180 H0 Z"
    ),
    detail_static: concat!(
        "M194,150 V118 Q210,96 226,118 V150 Z M150,150 V132 Q160,120 170,132 V150 Z M250,150 V132 Q260,120 270,132 V150 Z ",
        "M150,122 V108 Q160,100 170,108 V122 Z M250,122 V108 Q260,100 270,108 V122 Z"
    ),
    accent: None,
    win_grids: &[],
    arch_rows: &[],
};

static SCENE_AE: PanoramicScene = PanoramicScene {
    key: "AE",
    sun_x: 74.0,
    sun_y: 38.0,
    sun_r: 15.0,
    left_far_y: 134.0,
    right_far_y: 132.0,
    clouds: CLOUDS_B,
    far: "M0,180 L0,134 Q140,124 280,132 Q360,126 420,132 L420,180 Z",
    snow: None,
    mid: "M0,180 L0,124 L24,124 L24,96 L48,96 L48,118 L72,118 L72,84 L96,84 L96,116 L278,116 L278,86 L304,86 L304,114 L330,114 L330,96 L358,96 L358,120 L420,120 L420,180 Z",
    front: concat!(
        "M84,156 V56 H90 V156 Z M90,62 C124,72 136,110 124,156 H90 Z M78,80 H108 V84 H78 Z ",
        "M212.8,8 H215.2 V34 H212.8 Z M210,34 H218 V52 H210 Z M206,52 H222 V72 H206 Z M201,72 H227 V96 H201 Z M195,96 H233 V122 H195 Z M188,122 H240 V158 H188 Z ",
        "M291,112 A20,22 0 1,0 291,156 A20,22 0 1,0 291,112 Z ",
        "M334,180 V94 L354,78 L368,94 V180 Z M380,180 V106 H408 V180 Z M0,152 H420 V180 H0 Z"
    ),
    detail_static: concat!(
        "M291,122 A10,12 0 1,0 291,146 A10,12 0 1,0 291,122 Z ",
        "M213,54 h2 v96 h-2 z M206,76 h2 v74 h-2 z M220,76 h2 v74 h-2 z ",
        "M92,98 H122 V101 H92 Z M92,116 H124 V119 H92 Z M92,134 H122 V137 H92 Z "
    ),
    accent: None,
    win_grids: &[(340.0, 102.0, 4, 7, 3.2, 2.2, 3.0, 3.8)],
    arch_rows: &[],
};

static SCENE_MY: PanoramicScene = PanoramicScene {
    key: "MY",
    sun_x: 344.0,
    sun_y: 38.0,
    sun_r: 14.0,
    left_far_y: 126.0,
    right_far_y: 124.0,
    clouds: CLOUDS_A,
    far: "M0,180 L0,126 Q120,114 240,124 Q340,114 420,124 L420,180 Z",
    snow: None,
    mid: concat!(
        "M0,180 L0,122 L28,122 L28,98 L56,98 L56,118 L86,118 L86,104 L112,104 L112,124 L298,124 L298,96 L326,96 L326,118 L384,118 L384,102 L420,102 L420,180 Z ",
        "M346,38 H348 V64 H346 Z M336,64 H358 L354,74 H340 Z M344,74 H350 V152 H344 Z"
    ),
    front: concat!(
        "M0,180 V134 H44 V118 H78 V136 H112 V180 Z ",
        "M172.8,14 H175.2 V34 H172.8 Z M169,34 H179 V46 H169 Z M164,46 H184 V62 H164 Z M159,62 H189 V84 H159 Z M155,84 H193 V158 H155 Z ",
        "M244.8,14 H247.2 V34 H244.8 Z M241,34 H251 V46 H241 Z M236,46 H256 V62 H236 Z M231,62 H261 V84 H231 Z M227,84 H265 V158 H227 Z ",
        "M192,98 H228 V105 H192 Z M193,124 L210,104 L227,124 L223,126 L210,110 L197,126 Z ",
        "M288,180 V120 H324 V134 H378 V122 H420 V180 Z M0,152 H420 V180 H0 Z"
    ),
    detail_static: "",
    accent: None,
    win_grids: &[
        (161.0, 68.0, 4, 10, 3.2, 2.2, 3.0, 5.2),
        (233.0, 68.0, 4, 10, 3.2, 2.2, 3.0, 5.2),
        (48.0, 124.0, 4, 4, 3.2, 2.2, 3.0, 3.2),
    ],
    arch_rows: &[],
};

static SCENE_BR: PanoramicScene = PanoramicScene {
    key: "BR",
    sun_x: 78.0,
    sun_y: 38.0,
    sun_r: 15.0,
    left_far_y: 126.0,
    right_far_y: 122.0,
    clouds: CLOUDS_B,
    far: "M0,180 L0,126 Q56,112 108,74 Q146,48 184,82 Q232,118 286,98 Q336,50 378,94 L420,122 L420,180 Z",
    snow: None,
    mid: "M0,180 L0,136 Q120,122 240,134 Q330,124 420,134 L420,180 Z",
    front: concat!(
        "M143,24 A3,3 0 1,0 149,24 A3,3 0 1,0 143,24 Z M122,30 H170 V35 H151 L153,66 H139 L141,35 H122 Z M134,64 H158 V74 H134 Z ",
        "M40,180 Q96,86 146,72 Q196,86 244,180 Z ",
        "M0,180 V132 H34 V120 H66 V136 H94 V180 Z ",
        "M242,180 V128 H274 V114 H306 V130 H340 V120 H376 V134 H420 V180 Z M0,152 H420 V180 H0 Z"
    ),
    detail_static: "",
    accent: None,
    win_grids: &[
        (278.0, 120.0, 4, 4, 3.2, 2.2, 3.0, 3.2),
        (344.0, 126.0, 4, 4, 3.2, 2.2, 3.0, 3.2),
        (38.0, 126.0, 4, 3, 3.2, 2.2, 3.0, 3.2),
    ],
    arch_rows: &[],
};

static SCENE_ES: PanoramicScene = PanoramicScene {
    key: "ES",
    sun_x: 344.0,
    sun_y: 38.0,
    sun_r: 15.0,
    left_far_y: 124.0,
    right_far_y: 120.0,
    clouds: CLOUDS_A,
    far: "M0,180 L0,124 Q108,104 220,118 Q330,104 420,120 L420,180 Z",
    snow: None,
    mid: "M0,180 L0,124 L42,124 L42,110 L86,110 L86,124 L298,124 L298,84 Q314,56 330,84 V124 L366,124 L366,110 L420,110 L420,180 Z",
    front: concat!(
        "M0,180 V132 H48 V122 H102 V134 H134 V180 Z ",
        "M168,156 L176,42 L184,156 Z M188,156 L196,30 L204,156 Z M202,156 L210,16 L218,156 Z M216,156 L224,30 L232,156 Z M236,156 L244,42 L252,156 Z ",
        "M158,108 H262 V156 H158 Z ",
        "M296,180 V128 H344 V118 H392 V130 H420 V180 Z M0,152 H420 V180 H0 Z"
    ),
    detail_static: concat!(
        "M194,148 V126 Q210,108 226,126 V148 Z M172,148 V132 Q180,122 188,132 V148 Z M232,148 V132 Q240,122 248,132 V148 Z ",
        "M206,102 A4,4 0 1,0 214,102 A4,4 0 1,0 206,102 Z "
    ),
    accent: None,
    win_grids: &[
        (52.0, 128.0, 6, 3, 3.5, 3.0, 3.5, 3.5),
        (348.0, 124.0, 5, 3, 3.5, 3.0, 3.5, 3.5),
    ],
    arch_rows: &[],
};

static SCENE_SE: PanoramicScene = PanoramicScene {
    key: "SE",
    sun_x: 344.0,
    sun_y: 38.0,
    sun_r: 14.0,
    left_far_y: 118.0,
    right_far_y: 110.0,
    clouds: CLOUDS_A,
    far: "M0,180 L0,118 Q64,88 142,108 Q226,82 314,106 Q374,92 420,110 L420,180 Z",
    snow: None,
    mid: "M0,180 L0,128 L34,128 L34,112 L72,112 L72,126 L268,126 L268,110 L316,110 L316,124 L420,124 L420,180 Z",
    front: concat!(
        "M16,154 L24,124 L32,154 Z M48,156 V112 L68,98 L88,112 V156 Z M90,156 V116 L108,104 L126,116 V156 Z ",
        "M156,156 V110 H214 V44 L222,22 L230,44 V156 Z ",
        "M254,154 L292,118 L352,118 L384,154 Z M386,154 L394,122 L402,154 Z M0,150 H420 V180 H0 Z"
    ),
    detail_static: "M219,52 H225 V62 H219 Z M219,70 H225 V80 H219 Z ",
    accent: None,
    win_grids: &[
        (56.0, 118.0, 3, 4, 4.0, 4.5, 4.5, 4.0),
        (96.0, 120.0, 3, 3, 4.0, 4.5, 4.0, 4.0),
    ],
    arch_rows: &[(SE_ARCH_XS, 134.0, 4.0, 5.0, 148.0)],
};

static SCENE_TH: PanoramicScene = PanoramicScene {
    key: "TH",
    sun_x: 344.0,
    sun_y: 38.0,
    sun_r: 15.0,
    left_far_y: 126.0,
    right_far_y: 122.0,
    clouds: CLOUDS_A,
    far: "M0,180 L0,126 Q110,108 220,122 Q330,108 420,122 L420,180 Z",
    snow: None,
    mid: "M0,180 L0,124 L34,124 L34,102 L68,102 L68,122 L292,122 L292,92 L326,92 L326,114 L358,114 L358,98 L392,98 L392,122 L420,122 L420,180 Z",
    front: concat!(
        "M0,180 V132 H48 V118 H88 V134 H116 V180 Z ",
        "M208,16 L212,16 L216,46 L224,62 L230,84 L238,110 L246,156 H174 L182,110 L190,84 L196,62 L204,46 Z ",
        "M142,156 L154,108 L164,86 L174,108 L184,156 Z M236,156 L246,108 L256,86 L266,108 L278,156 Z ",
        "M304,180 V120 H340 V106 H376 V128 H420 V180 Z M0,152 H420 V180 H0 Z"
    ),
    detail_static: "M200,148 V126 Q210,112 220,126 V148 Z M198,94 H222 V97 H198 Z M202,76 H218 V79 H202 Z ",
    accent: None,
    win_grids: &[
        (52.0, 124.0, 4, 4, 3.2, 2.2, 3.0, 3.2),
        (344.0, 112.0, 4, 6, 3.2, 2.2, 3.0, 3.5),
    ],
    arch_rows: &[],
};

static SCENE_WORLD: PanoramicScene = PanoramicScene {
    key: "WORLD",
    sun_x: 338.0,
    sun_y: 40.0,
    sun_r: 15.0,
    left_far_y: 122.0,
    right_far_y: 116.0,
    clouds: CLOUDS_A,
    far: "M0,180 L0,122 Q105,98 210,112 Q315,96 420,116 L420,180 Z",
    snow: None,
    mid: "M0,180 L0,126 L26,126 L26,106 L54,106 L54,122 L84,122 L84,96 L112,96 L112,118 L156,118 L156,104 L186,104 L186,120 L254,120 L254,94 L286,94 L286,116 L326,116 L326,102 L360,102 L360,120 L420,120 L420,180 Z",
    front: "M0,180 V134 H36 V116 H70 V132 H108 V104 H144 V126 H178 V86 L196,68 L214,86 V122 H248 V102 H286 V128 H328 V112 H368 V130 H420 V180 Z M0,152 H420 V180 H0 Z",
    detail_static: "",
    accent: None,
    win_grids: &[
        (114.0, 110.0, 4, 6, 3.2, 2.2, 3.0, 3.5),
        (184.0, 92.0, 4, 8, 3.2, 2.2, 3.0, 3.8),
        (254.0, 108.0, 4, 6, 3.2, 2.2, 3.0, 3.5),
        (334.0, 118.0, 4, 4, 3.2, 2.2, 3.0, 3.2),
    ],
    arch_rows: &[],
};

fn append_win_grids(out: &mut String, grids: &[WindowGridSpec]) {
    for &(x, y, cols, rows, ww, wh, gx, gy) in grids {
        for r in 0..rows {
            for c in 0..cols {
                let px = x + f32::from(c) * (ww + gx);
                let py = y + f32::from(r) * (wh + gy);
                let _ = write!(out, "M{px:.1},{py:.1}h{ww:.1}v{wh:.1}h-{ww:.1}z ");
            }
        }
    }
}

fn append_arch_rows(out: &mut String, rows: &[ArchRowSpec]) {
    for &(xs, y, rx, ry, bottom_y) in rows {
        let w = rx * 2.0;
        for &x in xs {
            let _ = write!(
                out,
                "M{x:.1},{y:.1}A{rx:.1},{ry:.1} 0 0 1 {:.1},{y:.1}V{bottom_y:.1}H{x:.1}Z ",
                x + w
            );
        }
    }
}

/// Builds the ultra-wide panoramic SVG (`viewBox="-840 -20 2100 200"`, aspect `10.5`) matching
/// `CountryLandmarkArt.tsx` 1:1 while guaranteeing zero vertical zoom or spire/sun cropping up to
/// fullscreen widescreen (`1600pt+` card width) and zero top-edge glow seam.
pub fn panoramic_landmark_svg(theme: &HacTheme, country_code: &str, connected: bool) -> String {
    let scene = panoramic_scene(country_code);
    let is_dark = theme.is_dark();
    let (pr, pg, pb) = color_to_srgb_u8(theme.tokens.primary);
    let primary_hex = color_to_hex(theme.tokens.primary);

    let scale = if connected { 1.0_f32 } else { 0.78_f32 };
    let glow_alpha = if is_dark { 0.22 } else { 0.13 } * scale;
    let far_alpha = if is_dark { 0.16 } else { 0.12 } * scale;
    let mid_alpha = if is_dark { 0.28 } else { 0.22 } * scale;
    let front_alpha = if is_dark { 0.60 } else { 0.50 } * scale;

    let sun_color = if is_dark {
        "rgba(187,217,255,0.24)"
    } else {
        "rgba(255,255,255,0.84)"
    };
    let cloud_color = if is_dark {
        "rgba(255,255,255,0.11)"
    } else {
        "rgba(255,255,255,0.72)"
    };
    let detail_color = if is_dark {
        "rgba(220,238,255,0.54)"
    } else {
        "rgba(255,255,255,0.80)"
    };

    let lfy = scene.left_far_y;
    let rfy = scene.right_far_y;
    let flank_far_left = format!(
        "M-840,180 L-840,140 Q-720,122 -595,132 Q-500,118 -420,136 Q-325,118 -230,128 Q-145,112 -64,{:.1} Q-28,{:.1} 1,{:.1} L1,180 Z",
        lfy + 5.0,
        lfy + 1.5,
        lfy
    );
    let flank_far_right = format!(
        "M419,180 L419,{:.1} Q454,{:.1} 494,{:.1} Q578,114 666,126 Q754,116 840,134 Q950,118 1060,130 Q1165,120 1260,138 L1260,180 Z",
        rfy,
        rfy + 1.5,
        rfy + 5.0
    );

    let mut flank_windows = String::with_capacity(768);
    append_win_grids(&mut flank_windows, FLANK_WIN_GRIDS);

    let mut detail = String::with_capacity(scene.detail_static.len() + 512);
    detail.push_str(scene.detail_static);
    append_win_grids(&mut detail, scene.win_grids);
    append_arch_rows(&mut detail, scene.arch_rows);

    let mut svg = String::with_capacity(10240);
    let _ = write!(
        svg,
        concat!(
            r#"<svg xmlns="http://www.w3.org/2000/svg" width="2100" height="200" viewBox="-840 -20 2100 200">"#,
            r#"<defs><radialGradient id="glow" cx="50%" cy="64%" r="34%">"#,
            r#"<stop offset="0%" stop-color="rgba({pr},{pg},{pb},{glow_alpha:.3})"/>"#,
            r#"<stop offset="100%" stop-color="rgba({pr},{pg},{pb},0)"/>"#,
            r#"</radialGradient></defs>"#,
            r#"<rect x="-840" y="-20" width="2100" height="200" fill="url(#glow)"/>"#,
        ),
        pr = pr,
        pg = pg,
        pb = pb,
        glow_alpha = glow_alpha
    );

    if is_dark {
        svg.push_str(concat!(
            r#"<g fill="rgba(255,255,255,0.28)">"#,
            r#"<circle cx="-742" cy="18" r="1.0"/><circle cx="-612" cy="10" r="1.1"/>"#,
            r#"<circle cx="-468" cy="22" r="0.9"/><circle cx="-310" cy="16" r="1.0"/>"#,
            r#"<circle cx="-186" cy="12" r="1.2"/><circle cx="-74" cy="22" r="0.9"/>"#,
            r#"<circle cx="52" cy="16" r="1.2"/><circle cx="112" cy="8" r="0.9"/>"#,
            r#"<circle cx="198" cy="16" r="1.1"/><circle cx="264" cy="10" r="0.9"/>"#,
            r#"<circle cx="382" cy="18" r="1.2"/><circle cx="496" cy="12" r="1.0"/>"#,
            r#"<circle cx="622" cy="20" r="1.1"/><circle cx="748" cy="14" r="0.9"/>"#,
            r#"<circle cx="886" cy="18" r="1.0"/><circle cx="1024" cy="10" r="1.1"/>"#,
            r#"<circle cx="1166" cy="20" r="0.9"/></g>"#
        ));
    }

    let _ = write!(
        svg,
        concat!(
            r#"<circle cx="{sx}" cy="{sy}" r="{sr_halo:.1}" fill="{sun}" opacity="0.30"/>"#,
            r#"<circle cx="{sx}" cy="{sy}" r="{sr}" fill="{sun}"/>"#,
            r#"<path d="{fc}" fill="{cloud}" opacity="0.72"/>"#,
            r#"<path d="{sc}" fill="{cloud}"/>"#,
            r#"<g fill="{prim}" opacity="{far_a:.3}">"#,
            r#"<path d="{ffl}"/><path d="{far}"/><path d="{ffr}"/></g>"#,
        ),
        sx = scene.sun_x,
        sy = scene.sun_y,
        sr_halo = scene.sun_r * 1.9,
        sr = scene.sun_r,
        sun = sun_color,
        fc = FLANK_CLOUDS,
        sc = scene.clouds,
        cloud = cloud_color,
        prim = primary_hex,
        far_a = far_alpha,
        ffl = flank_far_left,
        far = scene.far,
        ffr = flank_far_right,
    );

    if let Some(snow) = scene.snow {
        let _ = write!(
            svg,
            r#"<path d="{snow}" fill="{detail_color}" opacity="0.92"/>"#
        );
    }

    let _ = write!(
        svg,
        concat!(
            r#"<g fill="{prim}" opacity="{mid_a:.3}">"#,
            r#"<path d="{fml}"/><path d="{mid}" fill-rule="evenodd"/><path d="{fmr}"/></g>"#,
            r#"<g fill="{prim}" opacity="{front_a:.3}">"#,
            r#"<path d="{ff}"/><path d="{front}"/>"#,
        ),
        prim = primary_hex,
        mid_a = mid_alpha,
        fml = FLANK_MID_LEFT,
        mid = scene.mid,
        fmr = FLANK_MID_RIGHT,
        front_a = front_alpha,
        ff = FLANK_FRONT,
        front = scene.front,
    );

    if let Some(accent) = scene.accent {
        let _ = write!(svg, r#"<path d="{accent}"/>"#);
    }
    svg.push_str("</g>");

    let _ = write!(
        svg,
        r#"<path d="{flank_windows}" fill="{detail_color}" opacity="0.75"/>"#
    );
    if !detail.is_empty() {
        let _ = write!(svg, r#"<path d="{detail}" fill="{detail_color}"/>"#);
    }
    svg.push_str("</svg>");
    svg
}

#[derive(Clone, Copy, PartialEq, Eq, Hash)]
struct LandmarkCacheKey {
    scene: &'static str,
    appearance: ResolvedAppearance,
    palette: PaletteId,
    connected: bool,
}

const MAX_LANDMARK_CACHE: usize = 8;

static LANDMARK_CACHE: LazyLock<Mutex<HashMap<LandmarkCacheKey, Pixels>>> =
    LazyLock::new(|| Mutex::new(HashMap::new()));

#[cfg(not(test))]
static LANDMARK_PREWARM_INFLIGHT: LazyLock<Mutex<HashSet<LandmarkCacheKey>>> =
    LazyLock::new(|| Mutex::new(HashSet::new()));

fn insert_landmark_cache(
    cache: &mut HashMap<LandmarkCacheKey, Pixels>,
    key: LandmarkCacheKey,
    pixels: Pixels,
) {
    if !cache.contains_key(&key) && cache.len() >= MAX_LANDMARK_CACHE {
        // Evict one entry from a different scene first so we never discard the companion
        // connected/disconnected bitmap of the currently displayed skyline.
        let victim = cache
            .keys()
            .find(|k| k.scene != key.scene)
            .or_else(|| cache.keys().find(|k| **k != key))
            .copied();
        if let Some(v) = victim {
            cache.remove(&v);
        }
    }
    cache.insert(key, pixels);
}

#[cfg(not(test))]
fn prewarm_companion_landmark(
    theme: &HacTheme,
    scene_key: &'static str,
    companion_connected: bool,
) {
    let companion_key = LandmarkCacheKey {
        scene: scene_key,
        appearance: theme.appearance,
        palette: theme.palette,
        connected: companion_connected,
    };
    {
        let cache = LANDMARK_CACHE
            .lock()
            .unwrap_or_else(std::sync::PoisonError::into_inner);
        if cache.contains_key(&companion_key) {
            return;
        }
    }
    {
        let mut inflight = LANDMARK_PREWARM_INFLIGHT
            .lock()
            .unwrap_or_else(std::sync::PoisonError::into_inner);
        if !inflight.insert(companion_key) {
            return;
        }
    }
    let svg = panoramic_landmark_svg(theme, scene_key, companion_connected);
    let _ = thread::Builder::new()
        .name("hacbox-landmark-prewarm".into())
        .spawn(move || {
            let decoded = svg_rgba_with_options(svg.as_bytes(), &SvgRasterOptions::new(2100))
                .ok()
                .map(|(w, h, rgba)| Pixels::from_rgba(w, h, rgba));
            if let Some(px) = decoded {
                let mut cache = LANDMARK_CACHE
                    .lock()
                    .unwrap_or_else(std::sync::PoisonError::into_inner);
                insert_landmark_cache(&mut cache, companion_key, px);
            }
            let mut inflight = LANDMARK_PREWARM_INFLIGHT
                .lock()
                .unwrap_or_else(std::sync::PoisonError::into_inner);
            inflight.remove(&companion_key);
        });
}

/// Renders an authentic multi-layered panoramic SVG landmark skyline (1:1 port of
/// `CountryLandmarkArt.tsx`), anchored `xMidYMax slice` (`SurfaceFit::Fill` + `Align::Center, Align::End`).
///
/// Rasterized once per `(country, appearance, palette, connected)` into a bounded CPU `Pixels`
/// cache (max 8 entries) with zero GPU init under `CpuFirst::Only`. Automatically pre-warms the
/// opposite `connected` bitmap off the UI thread so connect/disconnect flips hit cache in 0 ms.
pub fn panoramic_landmark_art(
    theme: &HacTheme,
    country_code: &str,
    connected: bool,
    height: f32,
) -> El {
    let scene = panoramic_scene(country_code);
    let key = LandmarkCacheKey {
        scene: scene.key,
        appearance: theme.appearance,
        palette: theme.palette,
        connected,
    };

    let pixels = {
        let mut cache = LANDMARK_CACHE
            .lock()
            .unwrap_or_else(std::sync::PoisonError::into_inner);
        if let Some(existing) = cache.get(&key) {
            Some(existing.clone())
        } else {
            let svg = panoramic_landmark_svg(theme, scene.key, connected);
            let decoded = svg_rgba_with_options(svg.as_bytes(), &SvgRasterOptions::new(2100))
                .ok()
                .map(|(w, h, rgba)| Pixels::from_rgba(w, h, rgba));
            if let Some(ref p) = decoded {
                insert_landmark_cache(&mut cache, key, p.clone());
            }
            decoded
        }
    };

    #[cfg(not(test))]
    prewarm_companion_landmark(theme, scene.key, !connected);

    let h = height.max(48.0);
    if let Some(px) = pixels {
        el().key("dash-landmark-skyline-art")
            .w_full()
            .h(h)
            .pixels_fit(&px, SurfaceFit::Fill)
            .surface_anchor(Align::Center, Align::End)
            .a11y_hidden()
    } else {
        el().key("dash-landmark-skyline-art")
            .w_full()
            .h(h)
            .gradient(
                theme
                    .tokens
                    .primary
                    .alpha(if connected { 0.16 } else { 0.08 }),
                theme.tokens.primary.alpha(0.03),
            )
            .a11y_hidden()
    }
}

/// Renders the panoramic landmark skyline art (backward-compatible alias for [`panoramic_landmark_art`]).
pub fn landmark_skyline_art(
    theme: &HacTheme,
    country_code: &str,
    connected: bool,
    height: f32,
) -> El {
    panoramic_landmark_art(theme, country_code, connected, height)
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
/// real vector country flag, headline/city metadata, and trailing action controls.
pub fn region_header_card(theme: &HacTheme, spec: &RegionHeaderSpec<'_>, trailing: Vec<El>) -> El {
    let t = &theme.tokens;
    let meta = region_landmark_meta(spec.country_code);

    let sky_top = t.primary.alpha(if spec.connected {
        if theme.is_dark() { 0.20 } else { 0.14 }
    } else if theme.is_dark() {
        0.09
    } else {
        0.06
    });
    let sky_bottom = t.primary.alpha(if spec.connected {
        if theme.is_dark() { 0.08 } else { 0.05 }
    } else if theme.is_dark() {
        0.03
    } else {
        0.02
    });

    let banner = panoramic_landmark_art(theme, spec.country_code, spec.connected, 112.0);

    let meta_row = row()
        .w_full()
        .center_y()
        .gap(8.0)
        .child(country_flag_svg(theme, spec.country_code, 24.0, 16.0))
        .child(
            text(meta.city_label(spec.locale).to_owned())
                .font(theme.ty.caption_medium)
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
                .font(theme.ty.caption)
                .color(t.text_muted)
                .single_line(),
        );

    let mut content = row()
        .w_full()
        .px(20.0)
        .py(16.0)
        .gap(12.0)
        .center_y()
        .child(copy);
    if !trailing.is_empty() {
        content = content.child(row().center_y().gap(8.0).children(trailing));
    }

    col()
        .w_full()
        .radius(t.radii.card_hero)
        .continuous_corners()
        .clip_rounded(t.radii.card_hero)
        .fill(t.card)
        .border(1.0, t.card_border)
        .child(el().w_full().gradient(sky_top, sky_bottom).child(banner))
        .child(content)
}

// ============================================================================
// 4 Authentic Dashboard Style Wireframe Previews (200x116, 1:1 with DashboardStylesDesktop.tsx)
// ============================================================================

#[derive(Clone, Copy, PartialEq, Eq, Hash)]
struct StylePreviewCacheKey {
    style: DashboardStyleKind,
    appearance: ResolvedAppearance,
    palette: PaletteId,
}

const MAX_PREVIEW_CACHE: usize = 32;

static STYLE_PREVIEW_CACHE: LazyLock<Mutex<HashMap<StylePreviewCacheKey, Pixels>>> =
    LazyLock::new(|| Mutex::new(HashMap::new()));

/// Generates the exact 200×116 SVG wireframe preview for one [`DashboardStyleKind`]
/// (1:1 port of `DesktopStylePickerDialog` in `DashboardStylesDesktop.tsx`).
pub fn dashboard_style_preview_svg(theme: &HacTheme, style: DashboardStyleKind) -> String {
    let is_dark = theme.is_dark();
    let bg = if is_dark { "#141416" } else { "#EEF1F7" };
    let soft_canvas = if is_dark { "#121214" } else { "#F6F8FC" };
    let card = if is_dark { "#232326" } else { "#FFFFFF" };
    let line_soft = if is_dark {
        "rgba(255,255,255,0.14)"
    } else {
        "rgba(0,0,0,0.09)"
    };
    let sun_fill = if is_dark {
        "rgba(255,255,255,0.22)"
    } else {
        "rgba(255,255,255,0.85)"
    };
    let focus_glass = if is_dark {
        "rgba(44,44,48,0.92)"
    } else {
        "rgba(255,255,255,0.95)"
    };
    let primary = color_to_hex(theme.tokens.primary);
    let (pr, pg, pb) = color_to_srgb_u8(theme.tokens.primary);

    match style {
        DashboardStyleKind::Landmark => format!(
            concat!(
                r#"<svg xmlns="http://www.w3.org/2000/svg" width="200" height="116" viewBox="0 0 200 116">"#,
                r#"<defs><linearGradient id="sky" x1="0" y1="0" x2="0" y2="1">"#,
                r#"<stop offset="0%" stop-color="rgba({pr},{pg},{pb},0.18)"/>"#,
                r#"<stop offset="100%" stop-color="rgba({pr},{pg},{pb},0.05)"/>"#,
                r#"</linearGradient></defs>"#,
                r#"<rect width="200" height="116" fill="{bg}"/>"#,
                r#"<rect x="8" y="8" width="184" height="50" rx="9" fill="url(#sky)"/>"#,
                r#"<path d="M8,46 L8,34 L54,31 L114,18 L156,33 L192,30 L192,46 Z" fill="rgba({pr},{pg},{pb},0.22)"/>"#,
                r#"<path d="M40,44 L49,20 L58,44 Z" fill="rgba({pr},{pg},{pb},0.56)"/>"#,
                r#"<rect x="74" y="30" width="10" height="14" fill="rgba({pr},{pg},{pb},0.40)"/>"#,
                r#"<circle cx="144" cy="21" r="4.5" fill="{sun}"/>"#,
                r#"<rect x="15" y="14" width="48" height="4" rx="2" fill="{line}"/>"#,
                r#"<rect x="158" y="12" width="26" height="9" rx="4.5" fill="{card}"/>"#,
                r#"<rect x="8" y="42" width="184" height="16" rx="6" fill="{card}"/>"#,
                r#"<rect x="16" y="48.5" width="32" height="3.5" rx="1.7" fill="{line}"/>"#,
                r#"<rect x="60" y="48.5" width="34" height="3.5" rx="1.7" fill="{line}"/>"#,
                r#"<rect x="132" y="48.5" width="50" height="3.5" rx="1.7" fill="{line}"/>"#,
                r#"<rect x="8" y="64" width="108" height="44" rx="9" fill="{card}"/>"#,
                r#"<path d="M16,90 C40,76 68,94 108,80" fill="none" stroke="{primary}" stroke-width="1.8" stroke-linecap="round"/>"#,
                r#"<rect x="16" y="98" width="92" height="3" rx="1.5" fill="{line}"/>"#,
                r#"<rect x="122" y="64" width="70" height="44" rx="9" fill="{card}"/>"#,
                r#"<rect x="129" y="71" width="56" height="8" rx="4" fill="rgba({pr},{pg},{pb},0.14)"/>"#,
                r#"<rect x="129" y="84" width="56" height="6" rx="3" fill="{line}"/>"#,
                r#"<rect x="129" y="94" width="56" height="6" rx="3" fill="{line}"/>"#,
                r#"</svg>"#
            ),
            pr = pr,
            pg = pg,
            pb = pb,
            bg = bg,
            card = card,
            line = line_soft,
            sun = sun_fill,
            primary = primary
        ),
        DashboardStyleKind::Bento => format!(
            concat!(
                r#"<svg xmlns="http://www.w3.org/2000/svg" width="200" height="116" viewBox="0 0 200 116">"#,
                r#"<rect width="200" height="116" fill="{bg}"/>"#,
                r#"<rect x="8" y="8" width="108" height="48" rx="9" fill="{card}"/>"#,
                r#"<rect x="16" y="16" width="46" height="4.5" rx="2" fill="{line}"/>"#,
                r#"<rect x="88" y="14" width="20" height="10" rx="5" fill="{primary}"/>"#,
                r#"<rect x="16" y="34" width="84" height="12" rx="4" fill="{bg}"/>"#,
                r#"<rect x="122" y="8" width="70" height="48" rx="9" fill="{card}"/>"#,
                r#"<rect x="129" y="16" width="56" height="8" rx="4" fill="rgba({pr},{pg},{pb},0.14)"/>"#,
                r#"<rect x="129" y="30" width="56" height="18" rx="5" fill="{bg}"/>"#,
                r#"<rect x="8" y="62" width="184" height="22" rx="8" fill="{card}"/>"#,
                r#"<path d="M18,78 C64,65 118,81 182,70" fill="none" stroke="{primary}" stroke-width="1.8" stroke-linecap="round"/>"#,
                r#"<rect x="8" y="89" width="43" height="19" rx="6" fill="{card}"/>"#,
                r#"<rect x="55" y="89" width="43" height="19" rx="6" fill="{card}"/>"#,
                r#"<rect x="102" y="89" width="43" height="19" rx="6" fill="{card}"/>"#,
                r#"<rect x="149" y="89" width="43" height="19" rx="6" fill="{card}"/>"#,
                r#"</svg>"#
            ),
            pr = pr,
            pg = pg,
            pb = pb,
            bg = bg,
            card = card,
            line = line_soft,
            primary = primary
        ),
        DashboardStyleKind::Minimal => format!(
            concat!(
                r#"<svg xmlns="http://www.w3.org/2000/svg" width="200" height="116" viewBox="0 0 200 116">"#,
                r#"<rect width="200" height="116" fill="{bg}"/>"#,
                r#"<rect x="8" y="8" width="66" height="100" rx="10" fill="{card}"/>"#,
                r#"<circle cx="41" cy="54" r="21" fill="rgba({pr},{pg},{pb},0.14)"/>"#,
                r#"<rect x="37" y="42" width="16" height="16" rx="4.5" fill="{primary}"/>"#,
                r#"<rect x="28" y="48" width="16" height="16" rx="4.5" fill="{glass}" stroke="rgba({pr},{pg},{pb},0.55)" stroke-width="1.2"/>"#,
                r#"<rect x="21" y="18" width="40" height="5" rx="2.5" fill="{line}"/>"#,
                r#"<rect x="18" y="94" width="46" height="4" rx="2" fill="{line}"/>"#,
                r#"<rect x="80" y="8" width="112" height="42" rx="9" fill="{card}"/>"#,
                r#"<rect x="88" y="16" width="52" height="5" rx="2.5" fill="{line}"/>"#,
                r#"<rect x="148" y="15" width="36" height="7" rx="3.5" fill="rgba({pr},{pg},{pb},0.16)"/>"#,
                r#"<rect x="88" y="30" width="30" height="11" rx="4" fill="{bg}"/>"#,
                r#"<rect x="122" y="30" width="30" height="11" rx="4" fill="{bg}"/>"#,
                r#"<rect x="156" y="30" width="28" height="11" rx="4" fill="{bg}"/>"#,
                r#"<rect x="80" y="56" width="112" height="52" rx="9" fill="{card}"/>"#,
                r#"<path d="M88,88 C116,72 146,92 184,78" fill="none" stroke="{primary}" stroke-width="1.8" stroke-linecap="round"/>"#,
                r#"<rect x="88" y="96" width="96" height="3.5" rx="1.7" fill="{line}"/>"#,
                r#"</svg>"#
            ),
            pr = pr,
            pg = pg,
            pb = pb,
            bg = bg,
            card = card,
            glass = focus_glass,
            line = line_soft,
            primary = primary
        ),
        DashboardStyleKind::Compact => format!(
            concat!(
                r#"<svg xmlns="http://www.w3.org/2000/svg" width="200" height="116" viewBox="0 0 200 116">"#,
                r#"<rect width="200" height="116" fill="{soft}"/>"#,
                r#"<rect x="8" y="8" width="184" height="100" rx="10" fill="{card}"/>"#,
                r#"<rect x="16" y="16" width="54" height="6" rx="3" fill="{line}"/>"#,
                r#"<rect x="118" y="15" width="40" height="8" rx="4" fill="rgba({pr},{pg},{pb},0.14)"/>"#,
                r#"<circle cx="176" cy="19" r="5" fill="{primary}"/>"#,
                r#"<line x1="8" y1="31" x2="192" y2="31" stroke="{line}" stroke-width="1"/>"#,
                r#"<line x1="112" y1="31" x2="112" y2="108" stroke="{line}" stroke-width="1"/>"#,
                r#"<path d="M16,74 C40,56 68,80 104,64" fill="none" stroke="{primary}" stroke-width="1.8" stroke-linecap="round"/>"#,
                r#"<rect x="16" y="92" width="82" height="4" rx="2" fill="{line}"/>"#,
                r#"<rect x="120" y="42" width="30" height="3.5" rx="1.7" fill="{line}"/><rect x="164" y="42" width="20" height="3.5" rx="1.7" fill="{line}"/>"#,
                r#"<rect x="120" y="56" width="30" height="3.5" rx="1.7" fill="{line}"/><rect x="164" y="56" width="20" height="3.5" rx="1.7" fill="{line}"/>"#,
                r#"<rect x="120" y="70" width="30" height="3.5" rx="1.7" fill="{line}"/><rect x="164" y="70" width="20" height="3.5" rx="1.7" fill="{line}"/>"#,
                r#"<rect x="120" y="84" width="30" height="3.5" rx="1.7" fill="{line}"/><rect x="164" y="84" width="20" height="3.5" rx="1.7" fill="{line}"/>"#,
                r#"<rect x="120" y="96" width="30" height="3.5" rx="1.7" fill="{line}"/><rect x="164" y="96" width="20" height="3.5" rx="1.7" fill="{line}"/>"#,
                r#"</svg>"#
            ),
            pr = pr,
            pg = pg,
            pb = pb,
            soft = soft_canvas,
            card = card,
            line = line_soft,
            primary = primary
        ),
    }
}

/// Renders the cached 200×116 widescreen wireframe preview image for a [`DashboardStyleKind`].
pub fn dashboard_style_preview(theme: &HacTheme, style: DashboardStyleKind, height: f32) -> El {
    let key = StylePreviewCacheKey {
        style,
        appearance: theme.appearance,
        palette: theme.palette,
    };

    let pixels = {
        let mut cache = STYLE_PREVIEW_CACHE
            .lock()
            .unwrap_or_else(std::sync::PoisonError::into_inner);
        if let Some(existing) = cache.get(&key) {
            Some(existing.clone())
        } else {
            let svg = dashboard_style_preview_svg(theme, style);
            let decoded = svg_rgba_with_options(svg.as_bytes(), &SvgRasterOptions::new(400))
                .ok()
                .map(|(w, h, rgba)| Pixels::from_rgba(w, h, rgba));
            if let Some(ref p) = decoded {
                if cache.len() >= MAX_PREVIEW_CACHE {
                    cache.clear();
                }
                cache.insert(key, p.clone());
            }
            decoded
        }
    };

    let h = height.max(48.0);
    if let Some(px) = pixels {
        el().w_full()
            .h(h)
            .radius(12.0)
            .continuous_corners()
            .pixels_fit(&px, SurfaceFit::Fill)
            .a11y_hidden()
    } else {
        el().w_full()
            .h(h)
            .radius(12.0)
            .continuous_corners()
            .fill(theme.tokens.block)
            .a11y_hidden()
    }
}

/// Visual preview selector tile for choosing among HacBox's 4 Dashboard styles
/// (authentic 200×116 wireframe preview + selected circular `HacGlyph::Check` badge).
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

    let mut preview_box = el()
        .w_full()
        .h(112.0)
        .radius(15.0)
        .continuous_corners()
        .clip_rounded(15.0)
        .fill(t.block)
        .border(
            if selected { 2.0 } else { 1.0 },
            if selected { t.primary } else { t.card_border },
        )
        .child(dashboard_style_preview(theme, style, 112.0));

    if selected {
        preview_box = preview_box.child(
            el().pin(None, Some(8.0), Some(8.0), None)
                .size(18.0, 18.0)
                .radius(9.0)
                .fill(t.primary)
                .center()
                .child(hac_icon(HacGlyph::Check, 10.0, t.on_primary, false))
                .a11y_hidden(),
        );
    }

    col()
        .key(key.into())
        .role("radio")
        .label(label_str.clone())
        .a11y_selected(selected)
        .focusable(true)
        .cursor(Cursor::Pointer)
        .grow(1.0)
        .shrink()
        .min_w(140.0)
        .gap(8.0)
        .items_center()
        .on_press(on_press)
        .child(preview_box)
        .child(
            text(label_str)
                .font(if selected {
                    theme.ty.caption_medium
                } else {
                    theme.ty.caption
                })
                .color(if selected { t.primary } else { t.text_muted })
                .truncate(),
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
                .font(theme.ty.badge)
                .color(fg)
                .single_line(),
        )
}

// ============================================================================
// Updates Page Atmospheric Plush-Glass Backdrop, Emblem & Art Wordmark
// (1:1 Pure-CPU Port of UpdatePage.tsx — Zero NeedsGpu, Zero Idle CPU!)
// ============================================================================

fn rgb_to_hsl(rgb: (u8, u8, u8)) -> (f32, f32, f32) {
    let r = f32::from(rgb.0) / 255.0;
    let g = f32::from(rgb.1) / 255.0;
    let b = f32::from(rgb.2) / 255.0;
    let max = r.max(g).max(b);
    let min = r.min(g).min(b);
    let l = (max + min) * 0.5;
    let d = max - min;
    if d.abs() < 1e-6 {
        return (0.0, 0.0, l);
    }
    let s = if l > 0.5 {
        d / (2.0 - max - min)
    } else {
        d / (max + min)
    };
    let mut h = if (max - r).abs() < 1e-6 {
        ((g - b) / d + if g < b { 6.0 } else { 0.0 }) * 60.0
    } else if (max - g).abs() < 1e-6 {
        ((b - r) / d + 2.0) * 60.0
    } else {
        ((r - g) / d + 4.0) * 60.0
    };
    h = h.rem_euclid(360.0);
    (h, s, l)
}

fn hsl_to_rgb(h: f32, s: f32, l: f32) -> (u8, u8, u8) {
    let c = (1.0 - (2.0 * l - 1.0).abs()) * s;
    let x = c * (1.0 - ((h / 60.0) % 2.0 - 1.0).abs());
    let m = l - c * 0.5;
    let (r, g, b) = if h < 60.0 {
        (c, x, 0.0)
    } else if h < 120.0 {
        (x, c, 0.0)
    } else if h < 180.0 {
        (0.0, c, x)
    } else if h < 240.0 {
        (0.0, x, c)
    } else if h < 300.0 {
        (x, 0.0, c)
    } else {
        (c, 0.0, x)
    };
    (
        ((r + m) * 255.0).round().clamp(0.0, 255.0) as u8,
        ((g + m) * 255.0).round().clamp(0.0, 255.0) as u8,
        ((b + m) * 255.0).round().clamp(0.0, 255.0) as u8,
    )
}

fn derive_analogous_rgb(
    base: (u8, u8, u8),
    hue_shift_deg: f32,
    lightness_delta: f32,
    sat_scale: f32,
) -> (u8, u8, u8) {
    let (h, s, l) = rgb_to_hsl(base);
    if s < 0.08 {
        return hsl_to_rgb(h, s, (l + lightness_delta).clamp(0.08, 0.94));
    }
    let nh = (h + hue_shift_deg).rem_euclid(360.0);
    let ns = (s * sat_scale).clamp(0.18, 0.96);
    let nl = (l + lightness_delta).clamp(0.16, 0.88);
    hsl_to_rgb(nh, ns, nl)
}

fn lerp_rgb(a: (u8, u8, u8), b: (u8, u8, u8), t: f32) -> (u8, u8, u8) {
    let lerp = |u: u8, v: u8| {
        (f32::from(u) + (f32::from(v) - f32::from(u)) * t)
            .round()
            .clamp(0.0, 255.0) as u8
    };
    (lerp(a.0, b.0), lerp(a.1, b.1), lerp(a.2, b.2))
}

/// Builds the pure-SVG atmospheric wash + 3 rotated sculptural `PlushGlassVolumeBlock` squircles
/// for the Updates page (`viewBox="0 0 960 640"`, 1:1 port of `FullScreenPlushGlassBackdrop`).
pub fn updates_atmospheric_backdrop_svg(theme: &HacTheme) -> String {
    let is_dark = theme.is_dark();
    let p = color_to_srgb_u8(theme.tokens.primary);
    let ab = derive_analogous_rgb(p, 20.0, if is_dark { 0.11 } else { 0.07 }, 1.04);
    let ad = derive_analogous_rgb(p, -18.0, if is_dark { -0.06 } else { -0.08 }, 0.96);

    let (w0, w1, w2) = if is_dark {
        (0.18_f32, 0.08_f32, 0.045_f32)
    } else {
        (0.12_f32, 0.055_f32, 0.028_f32)
    };
    let (b1_tl, b1_br, b1_rim) = if is_dark {
        (0.30_f32, 0.10_f32, 0.24_f32)
    } else {
        (0.24_f32, 0.08_f32, 0.82_f32)
    };
    let (b2_tl, b2_br, b2_rim) = if is_dark {
        (0.34_f32, 0.12_f32, 0.22_f32)
    } else {
        (0.26_f32, 0.09_f32, 0.80_f32)
    };
    let (b3_tl, b3_br, b3_rim) = if is_dark {
        (0.26_f32, 0.09_f32, 0.20_f32)
    } else {
        (0.20_f32, 0.07_f32, 0.78_f32)
    };

    let mut svg = String::with_capacity(4096);
    let _ = write!(
        svg,
        concat!(
            r#"<svg xmlns="http://www.w3.org/2000/svg" width="960" height="640" viewBox="0 0 960 640" fill="none">"#,
            r#"<defs>"#,
            r#"<linearGradient id="wash" x1="0" y1="0" x2="0" y2="640" gradientUnits="userSpaceOnUse">"#,
            r#"<stop offset="0%" stop-color="rgb({pr},{pg},{pb})" stop-opacity="{w0:.3}"/>"#,
            r#"<stop offset="42%" stop-color="rgb({abr},{abg},{abb})" stop-opacity="{w1:.3}"/>"#,
            r#"<stop offset="78%" stop-color="rgb({adr},{adg},{adb})" stop-opacity="{w2:.3}"/>"#,
            r#"<stop offset="100%" stop-color="rgb({adr},{adg},{adb})" stop-opacity="0"/>"#,
            r#"</linearGradient>"#,
            // Block 1 (264x264, r=74, -14deg)
            r#"<linearGradient id="b1b" x1="0" y1="0" x2="264" y2="264" gradientUnits="userSpaceOnUse">"#,
            r#"<stop offset="0%" stop-color="rgb({abr},{abg},{abb})" stop-opacity="{b1_tl:.3}"/>"#,
            r#"<stop offset="100%" stop-color="rgb({pr},{pg},{pb})" stop-opacity="{b1_br:.3}"/>"#,
            r#"</linearGradient>"#,
            r#"<linearGradient id="b1g" x1="0" y1="0" x2="264" y2="264" gradientUnits="userSpaceOnUse">"#,
            r##"<stop offset="0%" stop-color="#FFFFFF" stop-opacity="{b1_gloss:.3}"/>"##,
            r##"<stop offset="42%" stop-color="#FFFFFF" stop-opacity="0"/>"##,
            r#"</linearGradient>"#,
            r#"<linearGradient id="b1r" x1="0" y1="0" x2="264" y2="264" gradientUnits="userSpaceOnUse">"#,
            r##"<stop offset="0%" stop-color="#FFFFFF" stop-opacity="{b1_rim:.3}"/>"##,
            r##"<stop offset="48%" stop-color="#FFFFFF" stop-opacity="{b1_rim_mid:.3}"/>"##,
            r##"<stop offset="100%" stop-color="#FFFFFF" stop-opacity="0"/>"##,
            r#"</linearGradient>"#,
            // Block 2 (296x296, r=88, +18deg)
            r#"<linearGradient id="b2b" x1="0" y1="0" x2="296" y2="296" gradientUnits="userSpaceOnUse">"#,
            r#"<stop offset="0%" stop-color="rgb({pr},{pg},{pb})" stop-opacity="{b2_tl:.3}"/>"#,
            r#"<stop offset="100%" stop-color="rgb({adr},{adg},{adb})" stop-opacity="{b2_br:.3}"/>"#,
            r#"</linearGradient>"#,
            r#"<linearGradient id="b2g" x1="0" y1="0" x2="296" y2="296" gradientUnits="userSpaceOnUse">"#,
            r##"<stop offset="0%" stop-color="#FFFFFF" stop-opacity="{b2_gloss:.3}"/>"##,
            r##"<stop offset="42%" stop-color="#FFFFFF" stop-opacity="0"/>"##,
            r#"</linearGradient>"#,
            r#"<linearGradient id="b2r" x1="0" y1="0" x2="296" y2="296" gradientUnits="userSpaceOnUse">"#,
            r##"<stop offset="0%" stop-color="#FFFFFF" stop-opacity="{b2_rim:.3}"/>"##,
            r##"<stop offset="48%" stop-color="#FFFFFF" stop-opacity="{b2_rim_mid:.3}"/>"##,
            r##"<stop offset="100%" stop-color="#FFFFFF" stop-opacity="0"/>"##,
            r#"</linearGradient>"#,
            // Block 3 (252x252, r=72, +24deg)
            r#"<linearGradient id="b3b" x1="0" y1="0" x2="252" y2="252" gradientUnits="userSpaceOnUse">"#,
            r#"<stop offset="0%" stop-color="rgb({abr},{abg},{abb})" stop-opacity="{b3_tl:.3}"/>"#,
            r#"<stop offset="100%" stop-color="rgb({pr},{pg},{pb})" stop-opacity="{b3_br:.3}"/>"#,
            r#"</linearGradient>"#,
            r#"<linearGradient id="b3g" x1="0" y1="0" x2="252" y2="252" gradientUnits="userSpaceOnUse">"#,
            r##"<stop offset="0%" stop-color="#FFFFFF" stop-opacity="{b3_gloss:.3}"/>"##,
            r##"<stop offset="42%" stop-color="#FFFFFF" stop-opacity="0"/>"##,
            r#"</linearGradient>"#,
            r#"<linearGradient id="b3r" x1="0" y1="0" x2="252" y2="252" gradientUnits="userSpaceOnUse">"#,
            r##"<stop offset="0%" stop-color="#FFFFFF" stop-opacity="{b3_rim:.3}"/>"##,
            r##"<stop offset="48%" stop-color="#FFFFFF" stop-opacity="{b3_rim_mid:.3}"/>"##,
            r##"<stop offset="100%" stop-color="#FFFFFF" stop-opacity="0"/>"##,
            r#"</linearGradient>"#,
            r#"</defs>"#,
            r#"<rect x="0" y="0" width="960" height="640" fill="url(#wash)"/>"#,
            // Block 1 top-left (-14deg)
            r#"<g transform="translate(-88, -18) rotate(-14 132 132)">"#,
            r#"<rect x="0.75" y="0.75" width="262.5" height="262.5" rx="74" fill="url(#b1b)"/>"#,
            r#"<rect x="0.75" y="0.75" width="262.5" height="262.5" rx="74" fill="url(#b1g)"/>"#,
            r#"<rect x="0.75" y="0.75" width="262.5" height="262.5" rx="74" stroke="url(#b1r)" stroke-width="1.25"/>"#,
            r#"</g>"#,
            // Block 2 right-mid (+18deg)
            r#"<g transform="translate(658, 126) rotate(18 148 148)">"#,
            r#"<rect x="0.75" y="0.75" width="294.5" height="294.5" rx="88" fill="url(#b2b)"/>"#,
            r#"<rect x="0.75" y="0.75" width="294.5" height="294.5" rx="88" fill="url(#b2g)"/>"#,
            r#"<rect x="0.75" y="0.75" width="294.5" height="294.5" rx="88" stroke="url(#b2r)" stroke-width="1.25"/>"#,
            r#"</g>"#,
            // Block 3 bottom-left (+24deg)
            r#"<g transform="translate(-28, 392) rotate(24 126 126)">"#,
            r#"<rect x="0.75" y="0.75" width="250.5" height="250.5" rx="72" fill="url(#b3b)"/>"#,
            r#"<rect x="0.75" y="0.75" width="250.5" height="250.5" rx="72" fill="url(#b3g)"/>"#,
            r#"<rect x="0.75" y="0.75" width="250.5" height="250.5" rx="72" stroke="url(#b3r)" stroke-width="1.25"/>"#,
            r#"</g>"#,
            r#"</svg>"#,
        ),
        pr = p.0,
        pg = p.1,
        pb = p.2,
        abr = ab.0,
        abg = ab.1,
        abb = ab.2,
        adr = ad.0,
        adg = ad.1,
        adb = ad.2,
        w0 = w0,
        w1 = w1,
        w2 = w2,
        b1_tl = b1_tl,
        b1_br = b1_br,
        b1_rim = b1_rim,
        b1_gloss = b1_rim * 0.42,
        b1_rim_mid = b1_rim * 0.16,
        b2_tl = b2_tl,
        b2_br = b2_br,
        b2_rim = b2_rim,
        b2_gloss = b2_rim * 0.42,
        b2_rim_mid = b2_rim * 0.16,
        b3_tl = b3_tl,
        b3_br = b3_br,
        b3_rim = b3_rim,
        b3_gloss = b3_rim * 0.42,
        b3_rim_mid = b3_rim * 0.16,
    );
    svg
}

const MAX_UPDATES_ART_CACHE: usize = 8;

#[derive(Clone)]
struct UpdatesBackdropAssets {
    wash: Pixels,
    block1: Pixels,
    block2: Pixels,
    block3: Pixels,
}

#[derive(Clone)]
struct UpdatesEmblemAssets {
    pedestal: Pixels,
    back_cube: Pixels,
    front_glass: Pixels,
}

static UPDATES_BACKDROP_ASSETS: LazyLock<
    Mutex<HashMap<(ResolvedAppearance, PaletteId), UpdatesBackdropAssets>>,
> = LazyLock::new(|| Mutex::new(HashMap::new()));

static UPDATES_EMBLEM_ASSETS: LazyLock<
    Mutex<HashMap<(ResolvedAppearance, PaletteId), UpdatesEmblemAssets>>,
> = LazyLock::new(|| Mutex::new(HashMap::new()));

const B1_FLOAT_BEATS: &[Beat] = &[
    Beat::new(0.0).translate(0.0, 0.0),
    Beat::new(3.2)
        .translate(10.0, 8.0)
        .easing(Easing::EASE_IN_OUT),
    Beat::new(6.4)
        .translate(-7.0, 6.0)
        .easing(Easing::EASE_IN_OUT),
    Beat::new(9.6)
        .translate(0.0, 0.0)
        .easing(Easing::EASE_IN_OUT),
];

const B2_FLOAT_BEATS: &[Beat] = &[
    Beat::new(0.0).translate(0.0, 0.0),
    Beat::new(3.8)
        .translate(-12.0, -8.0)
        .easing(Easing::EASE_IN_OUT),
    Beat::new(7.6)
        .translate(8.0, -5.0)
        .easing(Easing::EASE_IN_OUT),
    Beat::new(11.4)
        .translate(0.0, 0.0)
        .easing(Easing::EASE_IN_OUT),
];

const B3_FLOAT_BEATS: &[Beat] = &[
    Beat::new(0.0).translate(0.0, 0.0),
    Beat::new(4.4)
        .translate(11.0, -7.0)
        .easing(Easing::EASE_IN_OUT),
    Beat::new(8.8)
        .translate(-9.0, -3.0)
        .easing(Easing::EASE_IN_OUT),
    Beat::new(13.2)
        .translate(0.0, 0.0)
        .easing(Easing::EASE_IN_OUT),
];

const EMBLEM_IDLE_BEATS: &[Beat] = &[
    Beat::new(0.0).translate(0.0, 0.0),
    Beat::new(2.4)
        .translate(0.0, -3.0)
        .easing(Easing::EASE_IN_OUT),
    Beat::new(4.8)
        .translate(0.0, 0.0)
        .easing(Easing::EASE_IN_OUT),
];

const EMBLEM_HALO_PULSE_BEATS: &[Beat] = &[
    Beat::new(0.0).scale(1.0).opacity(1.0),
    Beat::new(0.16)
        .scale(1.10)
        .opacity(0.92)
        .easing(Easing::EASE_OUT),
    Beat::new(0.38)
        .scale(0.97)
        .opacity(1.0)
        .easing(Easing::EASE_IN_OUT),
    Beat::new(0.58)
        .scale(1.0)
        .opacity(1.0)
        .easing(Easing::EASE_OUT),
];

// Pure translate + scale spring beats (zero `.rotate(...)` so CPU mode stays strictly 0 NeedsGpu).
const EMBLEM_Q_BACK_BEATS: &[Beat] = &[
    Beat::new(0.0).translate(0.0, 0.0).scale(1.0),
    Beat::new(0.15)
        .translate(6.0, -6.0)
        .scale(1.055)
        .easing(Easing::EASE_OUT),
    Beat::new(0.32)
        .translate(-2.2, 2.2)
        .scale(0.98)
        .easing(Easing::EASE_IN_OUT),
    Beat::new(0.46)
        .translate(1.0, -1.0)
        .scale(1.01)
        .easing(Easing::EASE_IN_OUT),
    Beat::new(0.60)
        .translate(0.0, 0.0)
        .scale(1.0)
        .easing(Easing::EASE_OUT),
];

const EMBLEM_Q_FRONT_BEATS: &[Beat] = &[
    Beat::new(0.0).translate(0.0, 0.0).scale(1.0),
    Beat::new(0.15)
        .translate(-6.0, 6.0)
        .scale(0.955)
        .easing(Easing::EASE_OUT),
    Beat::new(0.32)
        .translate(2.4, -2.4)
        .scale(1.024)
        .easing(Easing::EASE_IN_OUT),
    Beat::new(0.46)
        .translate(-1.0, 1.0)
        .scale(0.992)
        .easing(Easing::EASE_IN_OUT),
    Beat::new(0.60)
        .translate(0.0, 0.0)
        .scale(1.0)
        .easing(Easing::EASE_OUT),
];

fn raster_svg_pixels(svg: &str, max_dim: u32) -> Option<Pixels> {
    svg_rgba_with_options(svg.as_bytes(), &SvgRasterOptions::new(max_dim))
        .ok()
        .map(|(w, h, rgba)| Pixels::from_rgba(w, h, rgba))
}

fn optical_aura_orb_svg(
    box_dim: u32,
    core_rgb: (u8, u8, u8),
    core_a: f32,
    mid_rgb: (u8, u8, u8),
    mid_a: f32,
) -> String {
    let cx = box_dim as f32 * 0.5;
    let r = cx * 0.96;
    format!(
        concat!(
            r#"<svg xmlns="http://www.w3.org/2000/svg" width="{box_dim}" height="{box_dim}" viewBox="0 0 {box_dim} {box_dim}" fill="none">"#,
            r#"<defs>"#,
            r#"<radialGradient id="orb" cx="50%" cy="50%" r="50%">"#,
            r#"<stop offset="0%" stop-color="rgb({cr},{cg},{cb})" stop-opacity="{ca:.3}"/>"#,
            r#"<stop offset="40%" stop-color="rgb({mr},{mg},{mb})" stop-opacity="{ma:.3}"/>"#,
            r#"<stop offset="74%" stop-color="rgb({mr},{mg},{mb})" stop-opacity="{tail:.3}"/>"#,
            r#"<stop offset="100%" stop-color="rgb({mr},{mg},{mb})" stop-opacity="0"/>"#,
            r#"</radialGradient>"#,
            r#"</defs>"#,
            r#"<circle cx="{cx:.1}" cy="{cx:.1}" r="{r:.1}" fill="url(#orb)"/>"#,
            r#"</svg>"#,
        ),
        box_dim = box_dim,
        cx = cx,
        r = r,
        cr = core_rgb.0,
        cg = core_rgb.1,
        cb = core_rgb.2,
        ca = core_a,
        mr = mid_rgb.0,
        mg = mid_rgb.1,
        mb = mid_rgb.2,
        ma = mid_a,
        tail = mid_a * 0.24,
    )
}

fn build_updates_backdrop_assets(theme: &HacTheme) -> Option<UpdatesBackdropAssets> {
    let is_dark = theme.is_dark();
    let p = color_to_srgb_u8(theme.tokens.primary);
    let ab = derive_analogous_rgb(p, 22.0, if is_dark { 0.12 } else { 0.07 }, 1.05);
    let ad = derive_analogous_rgb(p, -20.0, if is_dark { -0.05 } else { -0.07 }, 0.96);

    // v0.3 Prism Horizon: serene architectural radial light washes + subtle frosted prism facets
    // (zero wireframe orbit rings, zero El::blur overhead, 0 NeedsGpu on CPU, 1:1 Android Compose Canvas portable).
    let (w0, w1, w2, side_a, facet_a, facet_rim) = if is_dark {
        (
            0.22_f32, 0.10_f32, 0.030_f32, 0.095_f32, 0.085_f32, 0.14_f32,
        )
    } else {
        (
            0.14_f32, 0.065_f32, 0.020_f32, 0.070_f32, 0.070_f32, 0.42_f32,
        )
    };
    let wash_svg = format!(
        concat!(
            r#"<svg xmlns="http://www.w3.org/2000/svg" width="480" height="360" viewBox="0 0 480 360" fill="none">"#,
            r#"<defs>"#,
            r#"<radialGradient id="dome" cx="50%" cy="18%" r="64%" fx="50%" fy="15%">"#,
            r#"<stop offset="0%" stop-color="rgb({pr},{pg},{pb})" stop-opacity="{w0:.3}"/>"#,
            r#"<stop offset="44%" stop-color="rgb({abr},{abg},{abb})" stop-opacity="{w1:.3}"/>"#,
            r#"<stop offset="76%" stop-color="rgb({adr},{adg},{adb})" stop-opacity="{w2:.3}"/>"#,
            r#"<stop offset="100%" stop-color="rgb({adr},{adg},{adb})" stop-opacity="0"/>"#,
            r#"</radialGradient>"#,
            r#"<radialGradient id="sideL" cx="14%" cy="28%" r="44%">"#,
            r#"<stop offset="0%" stop-color="rgb({abr},{abg},{abb})" stop-opacity="{side_a:.3}"/>"#,
            r#"<stop offset="62%" stop-color="rgb({abr},{abg},{abb})" stop-opacity="{side_mid:.3}"/>"#,
            r#"<stop offset="100%" stop-color="rgb({abr},{abg},{abb})" stop-opacity="0"/>"#,
            r#"</radialGradient>"#,
            r#"<radialGradient id="sideR" cx="86%" cy="32%" r="48%">"#,
            r#"<stop offset="0%" stop-color="rgb({adr},{adg},{adb})" stop-opacity="{side_a:.3}"/>"#,
            r#"<stop offset="62%" stop-color="rgb({pr},{pg},{pb})" stop-opacity="{side_mid:.3}"/>"#,
            r#"<stop offset="100%" stop-color="rgb({pr},{pg},{pb})" stop-opacity="0"/>"#,
            r#"</radialGradient>"#,
            r#"<linearGradient id="facet1" x1="0" y1="0" x2="148" y2="148" gradientUnits="userSpaceOnUse">"#,
            r##"<stop offset="0%" stop-color="#FFFFFF" stop-opacity="{facet_rim:.3}"/>"##,
            r#"<stop offset="42%" stop-color="rgb({abr},{abg},{abb})" stop-opacity="{facet_a:.3}"/>"#,
            r#"<stop offset="100%" stop-color="rgb({pr},{pg},{pb})" stop-opacity="0"/>"#,
            r#"</linearGradient>"#,
            r#"<linearGradient id="facet2" x1="0" y1="0" x2="164" y2="164" gradientUnits="userSpaceOnUse">"#,
            r##"<stop offset="0%" stop-color="#FFFFFF" stop-opacity="{facet_rim2:.3}"/>"##,
            r#"<stop offset="46%" stop-color="rgb({pr},{pg},{pb})" stop-opacity="{facet_a:.3}"/>"#,
            r#"<stop offset="100%" stop-color="rgb({adr},{adg},{adb})" stop-opacity="0"/>"#,
            r#"</linearGradient>"#,
            r#"</defs>"#,
            r#"<rect x="0" y="0" width="480" height="360" fill="url(#dome)"/>"#,
            r#"<rect x="0" y="0" width="480" height="360" fill="url(#sideL)"/>"#,
            r#"<rect x="0" y="0" width="480" height="360" fill="url(#sideR)"/>"#,
            r#"<g transform="translate(-44, -22) rotate(-14 74 74)">"#,
            r#"<rect x="0" y="0" width="148" height="148" rx="42" fill="url(#facet1)"/>"#,
            r#"</g>"#,
            r#"<g transform="translate(366, 48) rotate(16 82 82)">"#,
            r#"<rect x="0" y="0" width="164" height="164" rx="48" fill="url(#facet2)"/>"#,
            r#"</g>"#,
            r#"</svg>"#,
        ),
        pr = p.0,
        pg = p.1,
        pb = p.2,
        abr = ab.0,
        abg = ab.1,
        abb = ab.2,
        adr = ad.0,
        adg = ad.1,
        adb = ad.2,
        w0 = w0,
        w1 = w1,
        w2 = w2,
        side_a = side_a,
        side_mid = side_a * 0.28,
        facet_a = facet_a,
        facet_rim = facet_rim,
        facet_rim2 = facet_rim * 0.82,
    );

    let (o1_c, o1_m) = if is_dark { (0.19, 0.08) } else { (0.13, 0.05) };
    let (o2_c, o2_m) = if is_dark { (0.17, 0.07) } else { (0.11, 0.045) };
    let (o3_c, o3_m) = if is_dark { (0.13, 0.05) } else { (0.09, 0.038) };

    let b1_svg = optical_aura_orb_svg(340, ab, o1_c, p, o1_m);
    let b2_svg = optical_aura_orb_svg(380, p, o2_c, ad, o2_m);
    let b3_svg = optical_aura_orb_svg(320, ad, o3_c, ab, o3_m);

    Some(UpdatesBackdropAssets {
        wash: raster_svg_pixels(&wash_svg, 480)?,
        block1: raster_svg_pixels(&b1_svg, 340)?,
        block2: raster_svg_pixels(&b2_svg, 380)?,
        block3: raster_svg_pixels(&b3_svg, 320)?,
    })
}

/// Renders the full-bleed pinned v0.3 Prism Horizon backdrop for the Updates page:
/// - Serene architectural radial light washes + subtle frosted prism facets + ringless optical aura clouds.
/// - Zero `El::blur` passes so BOTH pure CPU and hardware GPU render identically crisp & fast
///   (`0 NeedsGpu`, `0%` idle CPU at rest on CPU mode, gentle 60fps optical drift on GPU).
pub fn updates_atmospheric_backdrop_for(theme: &HacTheme, is_gpu: bool) -> El {
    let key = (theme.appearance, theme.palette);
    let assets = {
        let mut cache = UPDATES_BACKDROP_ASSETS
            .lock()
            .unwrap_or_else(std::sync::PoisonError::into_inner);
        if let Some(existing) = cache.get(&key) {
            Some(existing.clone())
        } else {
            let built = build_updates_backdrop_assets(theme);
            if let Some(ref a) = built {
                if cache.len() >= MAX_UPDATES_ART_CACHE {
                    cache.clear();
                }
                cache.insert(key, a.clone());
            }
            built
        }
    };

    let Some(a) = assets else {
        return el()
            .pin(Some(0.0), Some(0.0), Some(0.0), Some(0.0))
            .gradient(
                theme
                    .tokens
                    .primary
                    .alpha(if theme.is_dark() { 0.17 } else { 0.12 }),
                theme.tokens.page,
            )
            .a11y_hidden();
    };

    let mut b1 = el()
        .key("updates-backdrop-b1")
        .size(340.0, 340.0)
        .pin(Some(-72.0), None, None, Some(-96.0))
        .pixels_fit(&a.block1, SurfaceFit::Fit);
    let mut b2 = el()
        .key("updates-backdrop-b2")
        .size(380.0, 380.0)
        .pin(Some(32.0), Some(-110.0), None, None)
        .pixels_fit(&a.block2, SurfaceFit::Fit);
    let mut b3 = el()
        .key("updates-backdrop-b3")
        .size(320.0, 320.0)
        .pin(None, None, Some(-86.0), Some(-56.0))
        .pixels_fit(&a.block3, SurfaceFit::Fit);
    if is_gpu {
        let loop1 = LoopSpec::sequence(Sequence::new(B1_FLOAT_BEATS).repeating().fps(60.0));
        let loop2 = LoopSpec::sequence(Sequence::new(B2_FLOAT_BEATS).repeating().fps(60.0));
        let loop3 = LoopSpec::sequence(Sequence::new(B3_FLOAT_BEATS).repeating().fps(60.0));
        b1 = b1.looping(loop1);
        b2 = b2.looping(loop2);
        b3 = b3.looping(loop3);
    }

    el().key("updates-backdrop-root")
        .pin(Some(0.0), Some(0.0), Some(0.0), Some(0.0))
        .clip_rounded(0.0)
        .a11y_hidden()
        .child(
            el().key("updates-backdrop-wash")
                .pin(Some(0.0), Some(0.0), Some(0.0), Some(0.0))
                .pixels_fit(&a.wash, SurfaceFit::Fill),
        )
        .child(b1)
        .child(b2)
        .child(b3)
}

/// Pure-CPU (`0%` idle CPU, `0 NeedsGpu`) v0.3 Prism Horizon backdrop for the Updates page.
pub fn updates_atmospheric_backdrop(theme: &HacTheme) -> El {
    updates_atmospheric_backdrop_for(theme, false)
}

/// Builds the 124×124 v0.3 Prism Refraction hero emblem SVG (clean soft radial glow +
/// vibrant primary prism squircle + authentic frosted semi-transparent crystal front squircle
/// that naturally alpha-composites over the back plate; zero wireframe orbit rings, zero
/// static clipped overlap patches, zero hard-edged offset shadow rectangles).
pub fn hacbox_emblem_hero_svg(theme: &HacTheme) -> String {
    let is_dark = theme.is_dark();
    let p = color_to_srgb_u8(theme.tokens.primary);
    let ab = derive_analogous_rgb(p, 24.0, if is_dark { 0.14 } else { 0.08 }, 1.06);
    let ad = derive_analogous_rgb(p, -20.0, if is_dark { -0.06 } else { -0.08 }, 0.96);
    let cube_top = lerp_rgb(ab, (255, 255, 255), if is_dark { 0.28 } else { 0.34 });
    let cube_bot = lerp_rgb(ad, (0, 0, 0), if is_dark { 0.12 } else { 0.16 });

    let (ped0, ped1) = if is_dark {
        (0.28_f32, 0.10_f32)
    } else {
        (0.18_f32, 0.065_f32)
    };
    let (front_tl, front_br, sheen_a, rim_tl, rim_mid, rim_br) = if is_dark {
        (
            "rgba(255,255,255,0.26)",
            "rgba(255,255,255,0.10)",
            0.22_f32,
            "rgba(255,255,255,0.58)",
            "rgba(255,255,255,0.24)",
            "rgba(255,255,255,0.14)",
        )
    } else {
        (
            "rgba(255,255,255,0.78)",
            "rgba(255,255,255,0.56)",
            0.36_f32,
            "rgba(255,255,255,0.96)",
            "rgba(255,255,255,0.52)",
            "rgba(180,198,224,0.34)",
        )
    };

    let mut svg = String::with_capacity(2048);
    let _ = write!(
        svg,
        concat!(
            r#"<svg xmlns="http://www.w3.org/2000/svg" width="124" height="124" viewBox="0 0 124 124" fill="none">"#,
            r#"<defs>"#,
            r#"<radialGradient id="ped" cx="50%" cy="50%" r="50%">"#,
            r#"<stop offset="0%" stop-color="rgb({pr},{pg},{pb})" stop-opacity="{ped0:.3}"/>"#,
            r#"<stop offset="48%" stop-color="rgb({abr},{abg},{abb})" stop-opacity="{ped1:.3}"/>"#,
            r#"<stop offset="80%" stop-color="rgb({abr},{abg},{abb})" stop-opacity="0.022"/>"#,
            r#"<stop offset="100%" stop-color="rgb({abr},{abg},{abb})" stop-opacity="0"/>"#,
            r#"</radialGradient>"#,
            r#"<linearGradient id="cube" x1="41" y1="18" x2="105" y2="82" gradientUnits="userSpaceOnUse">"#,
            r#"<stop offset="0%" stop-color="rgb({ctr},{ctg},{ctb})"/>"#,
            r#"<stop offset="52%" stop-color="rgb({pr},{pg},{pb})"/>"#,
            r#"<stop offset="100%" stop-color="rgb({cbr},{cbg},{cbb})"/>"#,
            r#"</linearGradient>"#,
            r#"<linearGradient id="cubeRim" x1="41" y1="18" x2="105" y2="82" gradientUnits="userSpaceOnUse">"#,
            r##"<stop offset="0%" stop-color="#FFFFFF" stop-opacity="0.54"/>"##,
            r##"<stop offset="55%" stop-color="#FFFFFF" stop-opacity="0.14"/>"##,
            r##"<stop offset="100%" stop-color="#FFFFFF" stop-opacity="0.04"/>"##,
            r#"</linearGradient>"#,
            r#"<linearGradient id="glass" x1="20" y1="43" x2="78" y2="101" gradientUnits="userSpaceOnUse">"#,
            r#"<stop offset="0%" stop-color="{front_tl}"/>"#,
            r#"<stop offset="100%" stop-color="{front_br}"/>"#,
            r#"</linearGradient>"#,
            r#"<linearGradient id="sheen" x1="20" y1="43" x2="62" y2="85" gradientUnits="userSpaceOnUse">"#,
            r##"<stop offset="0%" stop-color="#FFFFFF" stop-opacity="{sheen_a:.3}"/>"##,
            r##"<stop offset="50%" stop-color="#FFFFFF" stop-opacity="0"/>"##,
            r#"</linearGradient>"#,
            r#"<linearGradient id="lensRim" x1="20" y1="43" x2="78" y2="101" gradientUnits="userSpaceOnUse">"#,
            r#"<stop offset="0%" stop-color="{rim_tl}"/>"#,
            r#"<stop offset="58%" stop-color="{rim_mid}"/>"#,
            r#"<stop offset="100%" stop-color="{rim_br}"/>"#,
            r#"</linearGradient>"#,
            r#"</defs>"#,
            r#"<circle cx="62" cy="62" r="59" fill="url(#ped)"/>"#,
            r#"<rect x="41" y="18" width="64" height="64" rx="18" fill="url(#cube)"/>"#,
            r#"<rect x="41.75" y="18.75" width="62.5" height="62.5" rx="17.25" stroke="url(#cubeRim)" stroke-width="1.25"/>"#,
            r#"<rect x="20" y="43" width="58" height="58" rx="17" fill="url(#glass)"/>"#,
            r#"<rect x="20" y="43" width="58" height="58" rx="17" fill="url(#sheen)"/>"#,
            r#"<rect x="20.7" y="43.7" width="56.6" height="56.6" rx="16.3" stroke="url(#lensRim)" stroke-width="1.3"/>"#,
            r#"</svg>"#,
        ),
        pr = p.0,
        pg = p.1,
        pb = p.2,
        abr = ab.0,
        abg = ab.1,
        abb = ab.2,
        ctr = cube_top.0,
        ctg = cube_top.1,
        ctb = cube_top.2,
        cbr = cube_bot.0,
        cbg = cube_bot.1,
        cbb = cube_bot.2,
        ped0 = ped0,
        ped1 = ped1,
        front_tl = front_tl,
        front_br = front_br,
        sheen_a = sheen_a,
        rim_tl = rim_tl,
        rim_mid = rim_mid,
        rim_br = rim_br,
    );
    svg
}

fn build_updates_emblem_assets(theme: &HacTheme) -> Option<UpdatesEmblemAssets> {
    let is_dark = theme.is_dark();
    let p = color_to_srgb_u8(theme.tokens.primary);
    let ab = derive_analogous_rgb(p, 24.0, if is_dark { 0.14 } else { 0.08 }, 1.06);
    let ad = derive_analogous_rgb(p, -20.0, if is_dark { -0.06 } else { -0.08 }, 0.96);
    let cube_top = lerp_rgb(ab, (255, 255, 255), if is_dark { 0.28 } else { 0.34 });
    let cube_bot = lerp_rgb(ad, (0, 0, 0), if is_dark { 0.12 } else { 0.16 });
    let (ped0, ped1) = if is_dark {
        (0.28_f32, 0.10_f32)
    } else {
        (0.18_f32, 0.065_f32)
    };
    let (front_tl, front_br, sheen_a, rim_tl, rim_mid, rim_br) = if is_dark {
        (
            "rgba(255,255,255,0.26)",
            "rgba(255,255,255,0.10)",
            0.22_f32,
            "rgba(255,255,255,0.58)",
            "rgba(255,255,255,0.24)",
            "rgba(255,255,255,0.14)",
        )
    } else {
        (
            "rgba(255,255,255,0.78)",
            "rgba(255,255,255,0.56)",
            0.36_f32,
            "rgba(255,255,255,0.96)",
            "rgba(255,255,255,0.52)",
            "rgba(180,198,224,0.34)",
        )
    };

    let ped_svg = format!(
        concat!(
            r#"<svg xmlns="http://www.w3.org/2000/svg" width="124" height="124" viewBox="0 0 124 124" fill="none">"#,
            r#"<defs>"#,
            r#"<radialGradient id="ped" cx="50%" cy="50%" r="50%">"#,
            r#"<stop offset="0%" stop-color="rgb({pr},{pg},{pb})" stop-opacity="{ped0:.3}"/>"#,
            r#"<stop offset="48%" stop-color="rgb({abr},{abg},{abb})" stop-opacity="{ped1:.3}"/>"#,
            r#"<stop offset="80%" stop-color="rgb({abr},{abg},{abb})" stop-opacity="0.022"/>"#,
            r#"<stop offset="100%" stop-color="rgb({abr},{abg},{abb})" stop-opacity="0"/>"#,
            r#"</radialGradient>"#,
            r#"</defs>"#,
            r#"<circle cx="62" cy="62" r="59" fill="url(#ped)"/>"#,
            r#"</svg>"#,
        ),
        pr = p.0,
        pg = p.1,
        pb = p.2,
        abr = ab.0,
        abg = ab.1,
        abb = ab.2,
        ped0 = ped0,
        ped1 = ped1,
    );

    let back_svg = format!(
        concat!(
            r#"<svg xmlns="http://www.w3.org/2000/svg" width="124" height="124" viewBox="0 0 124 124" fill="none">"#,
            r#"<defs>"#,
            r#"<linearGradient id="cube" x1="41" y1="18" x2="105" y2="82" gradientUnits="userSpaceOnUse">"#,
            r#"<stop offset="0%" stop-color="rgb({ctr},{ctg},{ctb})"/>"#,
            r#"<stop offset="52%" stop-color="rgb({pr},{pg},{pb})"/>"#,
            r#"<stop offset="100%" stop-color="rgb({cbr},{cbg},{cbb})"/>"#,
            r#"</linearGradient>"#,
            r#"<linearGradient id="cubeRim" x1="41" y1="18" x2="105" y2="82" gradientUnits="userSpaceOnUse">"#,
            r##"<stop offset="0%" stop-color="#FFFFFF" stop-opacity="0.54"/>"##,
            r##"<stop offset="55%" stop-color="#FFFFFF" stop-opacity="0.14"/>"##,
            r##"<stop offset="100%" stop-color="#FFFFFF" stop-opacity="0.04"/>"##,
            r#"</linearGradient>"#,
            r#"</defs>"#,
            r#"<rect x="41" y="18" width="64" height="64" rx="18" fill="url(#cube)"/>"#,
            r#"<rect x="41.75" y="18.75" width="62.5" height="62.5" rx="17.25" stroke="url(#cubeRim)" stroke-width="1.25"/>"#,
            r#"</svg>"#,
        ),
        pr = p.0,
        pg = p.1,
        pb = p.2,
        ctr = cube_top.0,
        ctg = cube_top.1,
        ctb = cube_top.2,
        cbr = cube_bot.0,
        cbg = cube_bot.1,
        cbb = cube_bot.2,
    );

    let front_svg = format!(
        concat!(
            r#"<svg xmlns="http://www.w3.org/2000/svg" width="124" height="124" viewBox="0 0 124 124" fill="none">"#,
            r#"<defs>"#,
            r#"<linearGradient id="glass" x1="20" y1="43" x2="78" y2="101" gradientUnits="userSpaceOnUse">"#,
            r#"<stop offset="0%" stop-color="{front_tl}"/>"#,
            r#"<stop offset="100%" stop-color="{front_br}"/>"#,
            r#"</linearGradient>"#,
            r#"<linearGradient id="sheen" x1="20" y1="43" x2="62" y2="85" gradientUnits="userSpaceOnUse">"#,
            r##"<stop offset="0%" stop-color="#FFFFFF" stop-opacity="{sheen_a:.3}"/>"##,
            r##"<stop offset="50%" stop-color="#FFFFFF" stop-opacity="0"/>"##,
            r#"</linearGradient>"#,
            r#"<linearGradient id="lensRim" x1="20" y1="43" x2="78" y2="101" gradientUnits="userSpaceOnUse">"#,
            r#"<stop offset="0%" stop-color="{rim_tl}"/>"#,
            r#"<stop offset="58%" stop-color="{rim_mid}"/>"#,
            r#"<stop offset="100%" stop-color="{rim_br}"/>"#,
            r#"</linearGradient>"#,
            r#"</defs>"#,
            r#"<rect x="20" y="43" width="58" height="58" rx="17" fill="url(#glass)"/>"#,
            r#"<rect x="20" y="43" width="58" height="58" rx="17" fill="url(#sheen)"/>"#,
            r#"<rect x="20.7" y="43.7" width="56.6" height="56.6" rx="16.3" stroke="url(#lensRim)" stroke-width="1.3"/>"#,
            r#"</svg>"#,
        ),
        front_tl = front_tl,
        front_br = front_br,
        sheen_a = sheen_a,
        rim_tl = rim_tl,
        rim_mid = rim_mid,
        rim_br = rim_br,
    );

    Some(UpdatesEmblemAssets {
        pedestal: raster_svg_pixels(&ped_svg, 248)?,
        back_cube: raster_svg_pixels(&back_svg, 248)?,
        front_glass: raster_svg_pixels(&front_svg, 248)?,
    })
}

fn build_emblem_layers(theme: &HacTheme, side: f32, bounce_gen: u64, is_gpu: bool) -> El {
    let key = (theme.appearance, theme.palette);
    let assets = {
        let mut cache = UPDATES_EMBLEM_ASSETS
            .lock()
            .unwrap_or_else(std::sync::PoisonError::into_inner);
        if let Some(existing) = cache.get(&key) {
            Some(existing.clone())
        } else {
            let built = build_updates_emblem_assets(theme);
            if let Some(ref a) = built {
                if cache.len() >= MAX_UPDATES_ART_CACHE {
                    cache.clear();
                }
                cache.insert(key, a.clone());
            }
            built
        }
    };

    let Some(a) = assets else {
        return crate::icons::hacbox_app_icon(theme, side);
    };

    let mut pedestal_layer = el()
        .key(format!("emblem-pedestal-{bounce_gen}"))
        .pin(Some(0.0), Some(0.0), Some(0.0), Some(0.0))
        .pixels_fit(&a.pedestal, SurfaceFit::Fill);
    let mut back_layer = el()
        .key(format!("emblem-back-{bounce_gen}"))
        .pin(Some(0.0), Some(0.0), Some(0.0), Some(0.0))
        .pixels_fit(&a.back_cube, SurfaceFit::Fill);
    let mut front_layer = el()
        .key(format!("emblem-front-{bounce_gen}"))
        .pin(Some(0.0), Some(0.0), Some(0.0), Some(0.0))
        .pixels_fit(&a.front_glass, SurfaceFit::Fill);

    if bounce_gen > 0 {
        pedestal_layer = pedestal_layer.looping(LoopSpec::sequence(
            Sequence::new(EMBLEM_HALO_PULSE_BEATS).release().fps(60.0),
        ));
        back_layer = back_layer.looping(LoopSpec::sequence(
            Sequence::new(EMBLEM_Q_BACK_BEATS).release().fps(60.0),
        ));
        front_layer = front_layer.looping(LoopSpec::sequence(
            Sequence::new(EMBLEM_Q_FRONT_BEATS).release().fps(60.0),
        ));
    }

    let mut stack = el()
        .key("hacbox-emblem-hero-stack")
        .size(side, side)
        .child(pedestal_layer)
        .child(back_layer)
        .child(front_layer);
    if is_gpu {
        let idle_float = LoopSpec::sequence(Sequence::new(EMBLEM_IDLE_BEATS).repeating().fps(24.0));
        stack = stack.looping(idle_float);
    }
    stack
}

/// Renders the floating 124×124 sculptural Plush-Glass HacBox hero emblem (`HacBoxBouncyAssemblyEmblem`
/// 1:1 port, static at rest on CPU, `0 NeedsGpu`).
pub fn hacbox_emblem_hero(theme: &HacTheme, size: f32) -> El {
    build_emblem_layers(theme, size.max(48.0), 0, false).a11y_hidden()
}

/// Clickable 2-layer `HacBoxBouncyAssemblyEmblem` with Q-elastic one-shot `Sequence::release()`
/// recoil whenever `bounce_gen` increments (`on_press` or check-for-updates click):
/// - When `is_gpu` is `true`, includes continuous gentle idle buoyancy (`24fps`).
/// - When `is_gpu` is `false` (CPU mode), stays calm at rest (`0%` idle CPU) while preserving
///   the interactive click/check Q-elastic recoil.
pub fn hacbox_emblem_hero_interactive_for<M>(
    theme: &HacTheme,
    size: f32,
    bounce_gen: u64,
    is_gpu: bool,
    on_press: impl IntoPressHandler<M>,
) -> El {
    let side = size.max(48.0);
    el().key("hacbox-emblem-hero-btn")
        .role("button")
        .label("HacBox")
        .focusable(true)
        .cursor(Cursor::Pointer)
        .size(side, side)
        .on_press(on_press)
        .child(build_emblem_layers(theme, side, bounce_gen, is_gpu))
}

/// Pure-CPU default wrapper around [`hacbox_emblem_hero_interactive_for`] (`is_gpu = false`).
pub fn hacbox_emblem_hero_interactive<M>(
    theme: &HacTheme,
    size: f32,
    bounce_gen: u64,
    on_press: impl IntoPressHandler<M>,
) -> El {
    hacbox_emblem_hero_interactive_for(theme, size, bounce_gen, false, on_press)
}

/// Renders the v0.3 sculptural `HacBox` Prism brand wordmark with a borderless minimal version
/// mark and optional borderless `NEW vX.Y.Z` accent pill (pure vector + glyph-gradient typography,
/// 0 `NeedsGpu` on CPU & GPU, 1:1 portable to Android Compose).
pub fn hacbox_art_wordmark(
    theme: &HacTheme,
    major_minor: &str,
    new_version_badge: Option<&str>,
) -> El {
    let t = &theme.tokens;
    let is_dark = theme.is_dark();

    let p = color_to_srgb_u8(t.primary);
    let ab = derive_analogous_rgb(p, 24.0, if is_dark { 0.14 } else { 0.08 }, 1.06);
    let ad = derive_analogous_rgb(p, -20.0, if is_dark { -0.06 } else { -0.08 }, 0.96);
    let hi_rgb = lerp_rgb(ab, (255, 255, 255), if is_dark { 0.28 } else { 0.22 });
    let lo_rgb = lerp_rgb(ad, (0, 0, 0), if is_dark { 0.08 } else { 0.14 });
    let box_grad = Gradient::linear_deg(
        135.0,
        [
            (0.0, Color::srgb_u8(hi_rgb.0, hi_rgb.1, hi_rgb.2)),
            (0.54, t.primary),
            (1.0, Color::srgb_u8(lo_rgb.0, lo_rgb.1, lo_rgb.2)),
        ],
    );

    let hac_font = TextStyle::new(36.0, 600.0).lh(42.0).tracking(-1.4);
    let box_font = TextStyle::new(36.0, 800.0).lh(42.0).tracking(-1.5);
    let ver_font = TextStyle::new(12.5, 600.0)
        .mono()
        .features("'tnum' 1")
        .lh(16.0)
        .tracking(0.2);

    let ver_bg = if is_dark {
        Color::WHITE.alpha(0.09)
    } else {
        Color::srgb(0x1C1C1E).alpha(0.06)
    };
    let trimmed_ver = major_minor.trim();
    let ver_label = if trimmed_ver.starts_with('v') || trimmed_ver.starts_with('V') {
        trimmed_ver.to_owned()
    } else {
        format!("v{trimmed_ver}")
    };

    let mut line = row()
        .center_y()
        .justify_center()
        .flex_wrap()
        .gap(10.0)
        .child(
            row()
                .center_y()
                .gap(0.0)
                .child(text("Hac").font(hac_font).color(t.text).single_line())
                .child(
                    text("Box")
                        .font(box_font)
                        .color(t.primary)
                        .text_gradient(box_grad)
                        .single_line(),
                ),
        )
        .child(
            el().h(24.0)
                .px(9.0)
                .center()
                .radius(t.radii.pill)
                .fill(ver_bg)
                .child(
                    text(ver_label)
                        .font(ver_font)
                        .color(t.text_muted)
                        .single_line(),
                ),
        );

    if let Some(new_ver) = new_version_badge.filter(|v| !v.trim().is_empty()) {
        line = line.child(
            el().h(24.0)
                .px(9.0)
                .center()
                .radius(t.radii.pill)
                .fill(t.green)
                .child(
                    text(format!("NEW {new_ver}"))
                        .font(theme.ty.badge)
                        .color(Color::WHITE)
                        .single_line(),
                ),
        );
    }

    line
}
