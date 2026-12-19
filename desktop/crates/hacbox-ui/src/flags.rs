//! Authentic 36×24 vector SVG country flags (1:1 port of `CountryFlagSvg.tsx`).
//!
//! Eliminates Windows monochrome two-letter regional indicator emoji rendering across all
//! 31 supported countries/regions (`CN`, `HK`, `TW`, `JP`, `KR`, `SG`, `US`, `GB`/`UK`, `DE`,
//! `FR`, `NL`, `IT`, `RU`, `UA`, `CA`, `AU`, `CH`, `SE`, `FI`, `NO`, `TR`, `IN`, `PL`, `ID`,
//! `VN`, `TH`, `BR`, `ES`, `MY`, `AE`, `PH`, `IL`), rasterized once via pure-Rust `rune-svg`
//! into a bounded CPU `Pixels` cache (`CpuFirst::Only`, zero GPU init).

use std::collections::HashMap;
use std::sync::{LazyLock, Mutex};

use rune::{Color, El, Pixels, SurfaceFit, SvgRasterOptions, el, svg_rgba_with_options, text};

use crate::format::normalize_country_code;
use crate::theme::HacTheme;

/// Canonical ISO-2 country codes with dedicated vector SVG flag artwork (`UK` aliases `GB`).
pub const SUPPORTED_FLAG_CODES: &[&str] = &[
    "CN", "HK", "TW", "JP", "KR", "SG", "US", "GB", "DE", "FR", "NL", "IT", "RU", "UA", "CA", "AU",
    "CH", "SE", "FI", "NO", "TR", "IN", "PL", "ID", "VN", "TH", "BR", "ES", "MY", "AE", "PH", "IL",
];

const MAX_FLAG_CACHE: usize = 96;

static FLAG_CACHE: LazyLock<Mutex<HashMap<(&'static str, u32), Pixels>>> =
    LazyLock::new(|| Mutex::new(HashMap::new()));

/// Resolves a supported canonical ISO-2 code (`"UK"` normalized to `"GB"`).
fn canonical_flag_code(country_code: &str) -> Option<&'static str> {
    let chars = normalize_country_code(country_code)?;
    match chars {
        ['C', 'N'] => Some("CN"),
        ['H', 'K'] => Some("HK"),
        ['T', 'W'] => Some("TW"),
        ['J', 'P'] => Some("JP"),
        ['K', 'R'] => Some("KR"),
        ['S', 'G'] => Some("SG"),
        ['U', 'S'] => Some("US"),
        ['G', 'B'] => Some("GB"),
        ['D', 'E'] => Some("DE"),
        ['F', 'R'] => Some("FR"),
        ['N', 'L'] => Some("NL"),
        ['I', 'T'] => Some("IT"),
        ['R', 'U'] => Some("RU"),
        ['U', 'A'] => Some("UA"),
        ['C', 'A'] => Some("CA"),
        ['A', 'U'] => Some("AU"),
        ['C', 'H'] => Some("CH"),
        ['S', 'E'] => Some("SE"),
        ['F', 'I'] => Some("FI"),
        ['N', 'O'] => Some("NO"),
        ['T', 'R'] => Some("TR"),
        ['I', 'N'] => Some("IN"),
        ['P', 'L'] => Some("PL"),
        ['I', 'D'] => Some("ID"),
        ['V', 'N'] => Some("VN"),
        ['T', 'H'] => Some("TH"),
        ['B', 'R'] => Some("BR"),
        ['E', 'S'] => Some("ES"),
        ['M', 'Y'] => Some("MY"),
        ['A', 'E'] => Some("AE"),
        ['P', 'H'] => Some("PH"),
        ['I', 'L'] => Some("IL"),
        _ => None,
    }
}

/// Returns whether `country_code` has dedicated vector flag artwork.
pub fn is_supported_flag(country_code: &str) -> bool {
    canonical_flag_code(country_code).is_some()
}

/// Returns the exact 36×24 SVG document for a supported canonical flag code (`"CN"`, `"JP"`, etc.).
pub fn flag_svg_markup(country_code: &str) -> Option<&'static str> {
    let code = canonical_flag_code(country_code)?;
    Some(match code {
        "CN" => {
            r##"<svg xmlns="http://www.w3.org/2000/svg" width="36" height="24" viewBox="0 0 36 24"><rect width="36" height="24" fill="#DE2910"/><polygon points="6.5,3.2 7.5,6.2 10.6,6.2 8.1,8 9,11 6.5,9.2 4,11 4.9,8 2.4,6.2 5.5,6.2" fill="#FFDE00"/><circle cx="12.5" cy="3.8" r="1" fill="#FFDE00"/><circle cx="14.2" cy="5.8" r="1" fill="#FFDE00"/><circle cx="14.2" cy="8.4" r="1" fill="#FFDE00"/><circle cx="12.5" cy="10.4" r="1" fill="#FFDE00"/></svg>"##
        }
        "HK" => {
            r##"<svg xmlns="http://www.w3.org/2000/svg" width="36" height="24" viewBox="0 0 36 24"><rect width="36" height="24" fill="#DE2910"/><g transform="translate(18,12)" fill="#FFFFFF"><ellipse cx="0" cy="-4.2" rx="2.1" ry="4.1" transform="rotate(0)"/><ellipse cx="0" cy="-4.2" rx="2.1" ry="4.1" transform="rotate(72)"/><ellipse cx="0" cy="-4.2" rx="2.1" ry="4.1" transform="rotate(144)"/><ellipse cx="0" cy="-4.2" rx="2.1" ry="4.1" transform="rotate(216)"/><ellipse cx="0" cy="-4.2" rx="2.1" ry="4.1" transform="rotate(288)"/><circle cx="0" cy="0" r="1.4" fill="#DE2910"/></g></svg>"##
        }
        "TW" => {
            r##"<svg xmlns="http://www.w3.org/2000/svg" width="36" height="24" viewBox="0 0 36 24"><rect width="36" height="24" fill="#FE0000"/><rect width="18" height="12" fill="#000095"/><circle cx="9" cy="6" r="3.2" fill="#FFFFFF"/><circle cx="9" cy="6" r="2.2" fill="#000095"/><circle cx="9" cy="6" r="1.7" fill="#FFFFFF"/></svg>"##
        }
        "JP" => {
            r##"<svg xmlns="http://www.w3.org/2000/svg" width="36" height="24" viewBox="0 0 36 24"><rect width="36" height="24" fill="#FFFFFF"/><circle cx="18" cy="12" r="6.5" fill="#BC002D"/></svg>"##
        }
        "KR" => {
            r##"<svg xmlns="http://www.w3.org/2000/svg" width="36" height="24" viewBox="0 0 36 24"><rect width="36" height="24" fill="#FFFFFF"/><circle cx="18" cy="12" r="5.6" fill="#0047A0"/><path d="M12.4,12 A5.6,5.6 0 0,1 23.6,12 A2.8,2.8 0 0,1 18,12 A2.8,2.8 0 0,0 12.4,12 Z" fill="#CD2E3A"/><g stroke="#111111" stroke-width="1.2"><line x1="6.5" y1="6.5" x2="10.5" y2="3.5"/><line x1="7.8" y1="8.2" x2="11.8" y2="5.2"/><line x1="25.5" y1="3.5" x2="29.5" y2="6.5"/><line x1="24.2" y1="5.2" x2="28.2" y2="8.2"/><line x1="6.5" y1="17.5" x2="10.5" y2="20.5"/><line x1="25.5" y1="20.5" x2="29.5" y2="17.5"/></g></svg>"##
        }
        "SG" => {
            r##"<svg xmlns="http://www.w3.org/2000/svg" width="36" height="24" viewBox="0 0 36 24"><rect width="36" height="12" fill="#EF3340"/><rect y="12" width="36" height="12" fill="#FFFFFF"/><circle cx="8.5" cy="6" r="3.8" fill="#FFFFFF"/><circle cx="9.9" cy="6" r="3.4" fill="#EF3340"/><circle cx="11.5" cy="4.2" r="0.8" fill="#FFFFFF"/><circle cx="13.5" cy="5.5" r="0.8" fill="#FFFFFF"/><circle cx="12.8" cy="7.7" r="0.8" fill="#FFFFFF"/><circle cx="10.4" cy="7.7" r="0.8" fill="#FFFFFF"/><circle cx="9.8" cy="5.5" r="0.8" fill="#FFFFFF"/></svg>"##
        }
        "US" => {
            r##"<svg xmlns="http://www.w3.org/2000/svg" width="36" height="24" viewBox="0 0 36 24"><rect width="36" height="24" fill="#FFFFFF"/><rect y="0" width="36" height="1.85" fill="#B22234"/><rect y="3.69" width="36" height="1.85" fill="#B22234"/><rect y="7.38" width="36" height="1.85" fill="#B22234"/><rect y="11.08" width="36" height="1.85" fill="#B22234"/><rect y="14.77" width="36" height="1.85" fill="#B22234"/><rect y="18.46" width="36" height="1.85" fill="#B22234"/><rect y="22.15" width="36" height="1.85" fill="#B22234"/><rect width="15.5" height="12.92" fill="#3C3B6E"/><circle cx="2.6" cy="2.5" r="0.6" fill="#FFFFFF"/><circle cx="5.8" cy="2.5" r="0.6" fill="#FFFFFF"/><circle cx="9" cy="2.5" r="0.6" fill="#FFFFFF"/><circle cx="12.2" cy="2.5" r="0.6" fill="#FFFFFF"/><circle cx="2.6" cy="5.5" r="0.6" fill="#FFFFFF"/><circle cx="5.8" cy="5.5" r="0.6" fill="#FFFFFF"/><circle cx="9" cy="5.5" r="0.6" fill="#FFFFFF"/><circle cx="12.2" cy="5.5" r="0.6" fill="#FFFFFF"/><circle cx="2.6" cy="8.5" r="0.6" fill="#FFFFFF"/><circle cx="5.8" cy="8.5" r="0.6" fill="#FFFFFF"/><circle cx="9" cy="8.5" r="0.6" fill="#FFFFFF"/><circle cx="12.2" cy="8.5" r="0.6" fill="#FFFFFF"/><circle cx="2.6" cy="11.5" r="0.6" fill="#FFFFFF"/><circle cx="5.8" cy="11.5" r="0.6" fill="#FFFFFF"/><circle cx="9" cy="11.5" r="0.6" fill="#FFFFFF"/><circle cx="12.2" cy="11.5" r="0.6" fill="#FFFFFF"/></svg>"##
        }
        "GB" => {
            r##"<svg xmlns="http://www.w3.org/2000/svg" width="36" height="24" viewBox="0 0 36 24"><rect width="36" height="24" fill="#012169"/><path d="M0,0 L36,24 M36,0 L0,24" fill="none" stroke="#FFFFFF" stroke-width="4.6"/><path d="M0,0 L36,24 M36,0 L0,24" fill="none" stroke="#C8102E" stroke-width="2.2"/><path d="M18,0 V24 M0,12 H36" fill="none" stroke="#FFFFFF" stroke-width="6.8"/><path d="M18,0 V24 M0,12 H36" fill="none" stroke="#C8102E" stroke-width="3.8"/></svg>"##
        }
        "DE" => {
            r##"<svg xmlns="http://www.w3.org/2000/svg" width="36" height="24" viewBox="0 0 36 24"><rect width="36" height="8" fill="#111111"/><rect y="8" width="36" height="8" fill="#DD0000"/><rect y="16" width="36" height="8" fill="#FFCE00"/></svg>"##
        }
        "FR" => {
            r##"<svg xmlns="http://www.w3.org/2000/svg" width="36" height="24" viewBox="0 0 36 24"><rect width="12" height="24" fill="#002395"/><rect x="12" width="12" height="24" fill="#FFFFFF"/><rect x="24" width="12" height="24" fill="#ED2939"/></svg>"##
        }
        "NL" => {
            r##"<svg xmlns="http://www.w3.org/2000/svg" width="36" height="24" viewBox="0 0 36 24"><rect width="36" height="8" fill="#AE1C28"/><rect y="8" width="36" height="8" fill="#FFFFFF"/><rect y="16" width="36" height="8" fill="#21468B"/></svg>"##
        }
        "IT" => {
            r##"<svg xmlns="http://www.w3.org/2000/svg" width="36" height="24" viewBox="0 0 36 24"><rect width="12" height="24" fill="#009246"/><rect x="12" width="12" height="24" fill="#FFFFFF"/><rect x="24" width="12" height="24" fill="#CE2B37"/></svg>"##
        }
        "RU" => {
            r##"<svg xmlns="http://www.w3.org/2000/svg" width="36" height="24" viewBox="0 0 36 24"><rect width="36" height="8" fill="#FFFFFF"/><rect y="8" width="36" height="8" fill="#0039A6"/><rect y="16" width="36" height="8" fill="#D52B1E"/></svg>"##
        }
        "UA" => {
            r##"<svg xmlns="http://www.w3.org/2000/svg" width="36" height="24" viewBox="0 0 36 24"><rect width="36" height="12" fill="#005BBB"/><rect y="12" width="36" height="12" fill="#FFD500"/></svg>"##
        }
        "CA" => {
            r##"<svg xmlns="http://www.w3.org/2000/svg" width="36" height="24" viewBox="0 0 36 24"><rect width="9" height="24" fill="#FF0000"/><rect x="9" width="18" height="24" fill="#FFFFFF"/><rect x="27" width="9" height="24" fill="#FF0000"/><polygon points="18,5 19.6,9 23,8.5 20.5,11.5 22,14.5 18.8,14 18.8,18.5 17.2,18.5 17.2,14 14,14.5 15.5,11.5 13,8.5 16.4,9" fill="#FF0000"/></svg>"##
        }
        "AU" => {
            r##"<svg xmlns="http://www.w3.org/2000/svg" width="36" height="24" viewBox="0 0 36 24"><rect width="36" height="24" fill="#00008B"/><rect width="16" height="11" fill="#012169"/><path d="M0,0 L16,11 M16,0 L0,11" fill="none" stroke="#FFFFFF" stroke-width="2"/><path d="M8,0 V11 M0,5.5 H16" fill="none" stroke="#FFFFFF" stroke-width="3.2"/><path d="M8,0 V11 M0,5.5 H16" fill="none" stroke="#FF0000" stroke-width="1.8"/><circle cx="8" cy="17.5" r="2.2" fill="#FFFFFF"/><circle cx="26" cy="7" r="1.2" fill="#FFFFFF"/><circle cx="29" cy="12" r="1.2" fill="#FFFFFF"/><circle cx="24" cy="13" r="1.2" fill="#FFFFFF"/><circle cx="27" cy="18" r="1.4" fill="#FFFFFF"/></svg>"##
        }
        "CH" => {
            r##"<svg xmlns="http://www.w3.org/2000/svg" width="36" height="24" viewBox="0 0 36 24"><rect width="36" height="24" fill="#D52B1E"/><rect x="15.5" y="5" width="5" height="14" fill="#FFFFFF"/><rect x="11" y="9.5" width="14" height="5" fill="#FFFFFF"/></svg>"##
        }
        "SE" => {
            r##"<svg xmlns="http://www.w3.org/2000/svg" width="36" height="24" viewBox="0 0 36 24"><rect width="36" height="24" fill="#006AA7"/><rect x="11" width="4.2" height="24" fill="#FECC00"/><rect y="9.9" width="36" height="4.2" fill="#FECC00"/></svg>"##
        }
        "FI" => {
            r##"<svg xmlns="http://www.w3.org/2000/svg" width="36" height="24" viewBox="0 0 36 24"><rect width="36" height="24" fill="#FFFFFF"/><rect x="11" width="4.5" height="24" fill="#003580"/><rect y="9.75" width="36" height="4.5" fill="#003580"/></svg>"##
        }
        "NO" => {
            r##"<svg xmlns="http://www.w3.org/2000/svg" width="36" height="24" viewBox="0 0 36 24"><rect width="36" height="24" fill="#BA0C2F"/><rect x="10" width="6" height="24" fill="#FFFFFF"/><rect y="9" width="36" height="6" fill="#FFFFFF"/><rect x="11.5" width="3" height="24" fill="#00205B"/><rect y="10.5" width="36" height="3" fill="#00205B"/></svg>"##
        }
        "TR" => {
            r##"<svg xmlns="http://www.w3.org/2000/svg" width="36" height="24" viewBox="0 0 36 24"><rect width="36" height="24" fill="#E30A17"/><circle cx="14.5" cy="12" r="5.5" fill="#FFFFFF"/><circle cx="16" cy="12" r="4.4" fill="#E30A17"/><polygon points="21.5,9.5 22.3,11.6 24.5,11.6 22.7,12.9 23.4,15 21.5,13.7 19.6,15 20.3,12.9 18.5,11.6 20.7,11.6" fill="#FFFFFF"/></svg>"##
        }
        "IN" => {
            r##"<svg xmlns="http://www.w3.org/2000/svg" width="36" height="24" viewBox="0 0 36 24"><rect width="36" height="8" fill="#FF9933"/><rect y="8" width="36" height="8" fill="#FFFFFF"/><rect y="16" width="36" height="8" fill="#138808"/><circle cx="18" cy="12" r="2.7" fill="none" stroke="#000080" stroke-width="0.9"/></svg>"##
        }
        "PL" => {
            r##"<svg xmlns="http://www.w3.org/2000/svg" width="36" height="24" viewBox="0 0 36 24"><rect width="36" height="12" fill="#FFFFFF"/><rect y="12" width="36" height="12" fill="#DC143C"/></svg>"##
        }
        "ID" => {
            r##"<svg xmlns="http://www.w3.org/2000/svg" width="36" height="24" viewBox="0 0 36 24"><rect width="36" height="12" fill="#CE1126"/><rect y="12" width="36" height="12" fill="#FFFFFF"/></svg>"##
        }
        "VN" => {
            r##"<svg xmlns="http://www.w3.org/2000/svg" width="36" height="24" viewBox="0 0 36 24"><rect width="36" height="24" fill="#DA251D"/><polygon points="18,5.5 19.6,10.5 24.8,10.5 20.6,13.5 22.2,18.5 18,15.4 13.8,18.5 15.4,13.5 11.2,10.5 16.4,10.5" fill="#FFFF00"/></svg>"##
        }
        "TH" => {
            r##"<svg xmlns="http://www.w3.org/2000/svg" width="36" height="24" viewBox="0 0 36 24"><rect width="36" height="4" fill="#A51931"/><rect y="4" width="36" height="4" fill="#F4F5F8"/><rect y="8" width="36" height="8" fill="#2D2A4A"/><rect y="16" width="36" height="4" fill="#F4F5F8"/><rect y="20" width="36" height="4" fill="#A51931"/></svg>"##
        }
        "BR" => {
            r##"<svg xmlns="http://www.w3.org/2000/svg" width="36" height="24" viewBox="0 0 36 24"><rect width="36" height="24" fill="#009C3B"/><polygon points="18,3 32,12 18,21 4,12" fill="#FFDF00"/><circle cx="18" cy="12" r="4.8" fill="#002776"/></svg>"##
        }
        "ES" => {
            r##"<svg xmlns="http://www.w3.org/2000/svg" width="36" height="24" viewBox="0 0 36 24"><rect width="36" height="6" fill="#AA151B"/><rect y="6" width="36" height="12" fill="#F1BF00"/><rect y="18" width="36" height="6" fill="#AA151B"/></svg>"##
        }
        "MY" => {
            r##"<svg xmlns="http://www.w3.org/2000/svg" width="36" height="24" viewBox="0 0 36 24"><rect width="36" height="24" fill="#FFFFFF"/><rect y="0" width="36" height="1.72" fill="#CC0001"/><rect y="3.43" width="36" height="1.72" fill="#CC0001"/><rect y="6.86" width="36" height="1.72" fill="#CC0001"/><rect y="10.29" width="36" height="1.72" fill="#CC0001"/><rect y="13.71" width="36" height="1.72" fill="#CC0001"/><rect y="17.14" width="36" height="1.72" fill="#CC0001"/><rect y="20.57" width="36" height="1.72" fill="#CC0001"/><rect width="17" height="13.5" fill="#010066"/><circle cx="7.5" cy="6.8" r="3.6" fill="#FFCC00"/><circle cx="9" cy="6.8" r="3.1" fill="#010066"/></svg>"##
        }
        "AE" => {
            r##"<svg xmlns="http://www.w3.org/2000/svg" width="36" height="24" viewBox="0 0 36 24"><rect width="36" height="8" fill="#00732F"/><rect y="8" width="36" height="8" fill="#FFFFFF"/><rect y="16" width="36" height="8" fill="#000000"/><rect width="9" height="24" fill="#FF0000"/></svg>"##
        }
        "PH" => {
            r##"<svg xmlns="http://www.w3.org/2000/svg" width="36" height="24" viewBox="0 0 36 24"><rect width="36" height="12" fill="#0038A8"/><rect y="12" width="36" height="12" fill="#CE1126"/><polygon points="0,0 16,12 0,24" fill="#FFFFFF"/><circle cx="5.5" cy="12" r="2.6" fill="#FCD116"/></svg>"##
        }
        "IL" => {
            r##"<svg xmlns="http://www.w3.org/2000/svg" width="36" height="24" viewBox="0 0 36 24"><rect width="36" height="24" fill="#FFFFFF"/><rect y="2.5" width="36" height="3" fill="#0038B8"/><rect y="18.5" width="36" height="3" fill="#0038B8"/><polygon points="18,7 22,14.5 14,14.5" fill="none" stroke="#0038B8" stroke-width="1.2"/><polygon points="18,17 22,9.5 14,9.5" fill="none" stroke="#0038B8" stroke-width="1.2"/></svg>"##
        }
        _ => return None,
    })
}

fn flag_px_bucket(width: f32) -> u32 {
    let target = (width.max(16.0) * 2.5).round() as u32;
    match target {
        0..=72 => 72,
        73..=108 => 108,
        _ => 144,
    }
}

/// Renders a crisp rounded-rectangle vector country flag (`width × height`, standard ratio `3:2`,
/// e.g. `36×24`, `28×19`, or `18×12`) with subtle hairline border and unknown-code text fallback.
///
/// 100% pure CPU under `CpuFirst::Only`.
pub fn country_flag_svg(theme: &HacTheme, country_code: &str, width: f32, height: f32) -> El {
    let t = &theme.tokens;
    let w = width.max(12.0);
    let h = height.max(8.0);
    let radius = (h * 0.25).clamp(2.5, 6.0);

    if let Some(code) = canonical_flag_code(country_code) {
        let px_bucket = flag_px_bucket(w);
        let cache_key = (code, px_bucket);
        let pixels = {
            let mut cache = FLAG_CACHE
                .lock()
                .unwrap_or_else(std::sync::PoisonError::into_inner);
            if let Some(existing) = cache.get(&cache_key) {
                Some(existing.clone())
            } else {
                let decoded = flag_svg_markup(code)
                    .and_then(|svg| {
                        svg_rgba_with_options(svg.as_bytes(), &SvgRasterOptions::new(px_bucket))
                            .ok()
                    })
                    .map(|(rw, rh, rgba)| Pixels::from_rgba(rw, rh, rgba));
                if let Some(ref p) = decoded {
                    if cache.len() >= MAX_FLAG_CACHE {
                        cache.clear();
                    }
                    cache.insert(cache_key, p.clone());
                }
                decoded
            }
        };

        let flag_border = if theme.is_dark() {
            t.divider
        } else {
            Color::srgb(0x1C1C1E).alpha(0.14)
        };
        if let Some(px) = pixels {
            return el()
                .size(w, h)
                .radius(radius)
                .continuous_corners()
                .pixels_fit(&px, SurfaceFit::Fill)
                .border(1.0, flag_border)
                .a11y_hidden();
        }
    }

    // Fallback rounded tile displaying uppercase ISO-2 or "IP" cleanly using Rune text.
    let fallback_label = normalize_country_code(country_code)
        .map(|[a, b]| {
            let mut s = String::with_capacity(2);
            s.push(a);
            s.push(b);
            s
        })
        .unwrap_or_else(|| "IP".to_owned());

    el().size(w, h)
        .radius(radius)
        .continuous_corners()
        .fill(t.block)
        .border(1.0, t.divider)
        .center()
        .child(
            text(fallback_label)
                .font(rune::TextStyle::new((h * 0.42).clamp(8.0, 11.0), 700.0).mono())
                .color(t.text_muted)
                .single_line(),
        )
        .a11y_hidden()
}
