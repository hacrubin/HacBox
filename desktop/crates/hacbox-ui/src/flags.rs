//! Authentic 36×24 vector SVG country flags (1:1 port of `CountryFlagSvg.tsx`).
//!
//! Eliminates Windows monochrome two-letter regional indicator emoji rendering across
//! 62 supported countries/regions, rasterized once via pure-Rust `rune-svg` into a bounded
//! CPU `Pixels` cache (`CpuFirst::Only`, zero GPU init).

use std::borrow::Cow;
use std::collections::HashMap;
use std::sync::{LazyLock, Mutex};

use rune::{
    Color, El, Pixels, SurfaceFit, SvgRasterOptions, TextStyle, el, row, svg_rgba_with_options,
    text,
};

use crate::format::normalize_country_code;
use crate::theme::HacTheme;

const TW_FLAG_EMOJI: &str = "\u{1F1F9}\u{1F1FC}";

/// Canonical ISO-2 country codes with dedicated vector SVG flag artwork (`UK` aliases `GB`).
/// `"TW"` intentionally renders as a neutral rounded `"TW"` region badge instead of a flag SVG.
pub const SUPPORTED_FLAG_CODES: &[&str] = &[
    "CN", "HK", "JP", "KR", "SG", "US", "GB", "DE", "FR", "NL", "IT", "RU", "UA", "CA", "AU", "CH",
    "SE", "FI", "NO", "TR", "IN", "PL", "ID", "VN", "TH", "BR", "ES", "MY", "AE", "PH", "IL", "AR",
    "IE", "AT", "BE", "DK", "LU", "PT", "GR", "CZ", "HU", "RO", "BG", "MX", "CL", "CO", "NZ", "ZA",
    "NG", "EG", "MO", "IS", "EE", "LV", "LT", "PE", "SA", "BD", "PK", "KZ", "QA",
];

const MAX_FLAG_CACHE: usize = 192;

static FLAG_CACHE: LazyLock<Mutex<HashMap<(&'static str, u32), Pixels>>> =
    LazyLock::new(|| Mutex::new(HashMap::new()));

/// Resolves a supported canonical ISO-2 code (`"UK"` normalized to `"GB"`).
fn canonical_flag_code(country_code: &str) -> Option<&'static str> {
    supported_flag_pair(normalize_country_code(country_code)?)
}

fn supported_flag_pair([a, b]: [char; 2]) -> Option<&'static str> {
    let pair = match [a, b] {
        ['U', 'K'] => *b"GB",
        _ => [a as u8, b as u8],
    };
    SUPPORTED_FLAG_CODES
        .iter()
        .copied()
        .find(|code| code.as_bytes() == pair)
}

fn recognized_region_flag_pair(pair: [char; 2]) -> Option<&'static str> {
    if pair == ['T', 'W'] {
        return Some("TW");
    }
    supported_flag_pair(pair)
}

pub(crate) fn first_supported_flag(name: &str) -> Option<&'static str> {
    if !name
        .chars()
        .any(|ch| regional_indicator_letter(ch).is_some())
    {
        return None;
    }
    parse_flag_text_segments(name)
        .into_iter()
        .find_map(|part| match part {
            FlagTextSegment::Flag(pair) => recognized_region_flag_pair(pair),
            FlagTextSegment::Text(_) => None,
        })
}

/// Replaces any raw `TW` regional-indicator flag emoji with neutral `"TW"` text for plain-text
/// surfaces (native tray menus, tooltips, etc.) without mutating stored node/group names.
pub fn neutralize_region_flag_text(input: &str) -> Cow<'_, str> {
    if !input.contains(TW_FLAG_EMOJI) {
        return Cow::Borrowed(input);
    }
    let mut out = String::with_capacity(input.len());
    let mut rest = input;
    while let Some(pos) = rest.find(TW_FLAG_EMOJI) {
        out.push_str(&rest[..pos]);
        if let Some(prev) = out.chars().next_back()
            && prev.is_alphanumeric()
        {
            out.push(' ');
        }
        out.push_str("TW");
        rest = &rest[pos + TW_FLAG_EMOJI.len()..];
        if let Some(next) = rest.chars().next()
            && next.is_alphanumeric()
        {
            out.push(' ');
        }
    }
    out.push_str(rest);
    Cow::Owned(out)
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
        "AR" => {
            r##"<svg xmlns="http://www.w3.org/2000/svg" width="36" height="24" viewBox="0 0 36 24"><rect width="36" height="8" fill="#74ACDF"/><rect y="8" width="36" height="8" fill="#FFFFFF"/><rect y="16" width="36" height="8" fill="#74ACDF"/><circle cx="18" cy="12" r="2.5" fill="#F6B40E"/></svg>"##
        }
        "IE" => {
            r##"<svg xmlns="http://www.w3.org/2000/svg" width="36" height="24" viewBox="0 0 36 24"><rect width="12" height="24" fill="#169B62"/><rect x="12" width="12" height="24" fill="#FFFFFF"/><rect x="24" width="12" height="24" fill="#FF883E"/></svg>"##
        }
        "AT" => {
            r##"<svg xmlns="http://www.w3.org/2000/svg" width="36" height="24" viewBox="0 0 36 24"><rect width="36" height="8" fill="#ED2939"/><rect y="8" width="36" height="8" fill="#FFFFFF"/><rect y="16" width="36" height="8" fill="#ED2939"/></svg>"##
        }
        "BE" => {
            r##"<svg xmlns="http://www.w3.org/2000/svg" width="36" height="24" viewBox="0 0 36 24"><rect width="12" height="24" fill="#111111"/><rect x="12" width="12" height="24" fill="#FDDA24"/><rect x="24" width="12" height="24" fill="#EF3340"/></svg>"##
        }
        "DK" => {
            r##"<svg xmlns="http://www.w3.org/2000/svg" width="36" height="24" viewBox="0 0 36 24"><rect width="36" height="24" fill="#C8102E"/><rect x="11" width="4" height="24" fill="#FFFFFF"/><rect y="10" width="36" height="4" fill="#FFFFFF"/></svg>"##
        }
        "LU" => {
            r##"<svg xmlns="http://www.w3.org/2000/svg" width="36" height="24" viewBox="0 0 36 24"><rect width="36" height="8" fill="#ED2939"/><rect y="8" width="36" height="8" fill="#FFFFFF"/><rect y="16" width="36" height="8" fill="#00A1DE"/></svg>"##
        }
        "PT" => {
            r##"<svg xmlns="http://www.w3.org/2000/svg" width="36" height="24" viewBox="0 0 36 24"><rect width="14.4" height="24" fill="#006600"/><rect x="14.4" width="21.6" height="24" fill="#FF0000"/><circle cx="14.4" cy="12" r="4.2" fill="#FFCC00"/><circle cx="14.4" cy="12" r="2.4" fill="#FFFFFF"/></svg>"##
        }
        "GR" => {
            r##"<svg xmlns="http://www.w3.org/2000/svg" width="36" height="24" viewBox="0 0 36 24"><rect width="36" height="24" fill="#0D5EAF"/><rect y="2.67" width="36" height="2.67" fill="#FFFFFF"/><rect y="8" width="36" height="2.67" fill="#FFFFFF"/><rect y="13.33" width="36" height="2.67" fill="#FFFFFF"/><rect y="18.67" width="36" height="2.67" fill="#FFFFFF"/><rect width="13.33" height="13.33" fill="#0D5EAF"/><rect x="5.33" width="2.67" height="13.33" fill="#FFFFFF"/><rect y="5.33" width="13.33" height="2.67" fill="#FFFFFF"/></svg>"##
        }
        "CZ" => {
            r##"<svg xmlns="http://www.w3.org/2000/svg" width="36" height="24" viewBox="0 0 36 24"><rect width="36" height="12" fill="#FFFFFF"/><rect y="12" width="36" height="12" fill="#D7141A"/><polygon points="0,0 18,12 0,24" fill="#11457E"/></svg>"##
        }
        "HU" => {
            r##"<svg xmlns="http://www.w3.org/2000/svg" width="36" height="24" viewBox="0 0 36 24"><rect width="36" height="8" fill="#CE2939"/><rect y="8" width="36" height="8" fill="#FFFFFF"/><rect y="16" width="36" height="8" fill="#477050"/></svg>"##
        }
        "RO" => {
            r##"<svg xmlns="http://www.w3.org/2000/svg" width="36" height="24" viewBox="0 0 36 24"><rect width="12" height="24" fill="#002B7F"/><rect x="12" width="12" height="24" fill="#FCD116"/><rect x="24" width="12" height="24" fill="#CE1126"/></svg>"##
        }
        "BG" => {
            r##"<svg xmlns="http://www.w3.org/2000/svg" width="36" height="24" viewBox="0 0 36 24"><rect width="36" height="8" fill="#FFFFFF"/><rect y="8" width="36" height="8" fill="#00966E"/><rect y="16" width="36" height="8" fill="#D62612"/></svg>"##
        }
        "MX" => {
            r##"<svg xmlns="http://www.w3.org/2000/svg" width="36" height="24" viewBox="0 0 36 24"><rect width="12" height="24" fill="#006847"/><rect x="12" width="12" height="24" fill="#FFFFFF"/><rect x="24" width="12" height="24" fill="#CE1126"/><circle cx="18" cy="12" r="2.3" fill="#8B5A2B"/></svg>"##
        }
        "CL" => {
            r##"<svg xmlns="http://www.w3.org/2000/svg" width="36" height="24" viewBox="0 0 36 24"><rect width="36" height="12" fill="#FFFFFF"/><rect y="12" width="36" height="12" fill="#D52B1E"/><rect width="12" height="12" fill="#0039A6"/><polygon points="6,3 6.8,5.3 9.2,5.3 7.2,6.7 8,9 6,7.6 4,9 4.8,6.7 2.8,5.3 5.2,5.3" fill="#FFFFFF"/></svg>"##
        }
        "CO" => {
            r##"<svg xmlns="http://www.w3.org/2000/svg" width="36" height="24" viewBox="0 0 36 24"><rect width="36" height="12" fill="#FCD116"/><rect y="12" width="36" height="6" fill="#003893"/><rect y="18" width="36" height="6" fill="#CE1126"/></svg>"##
        }
        "NZ" => {
            r##"<svg xmlns="http://www.w3.org/2000/svg" width="36" height="24" viewBox="0 0 36 24"><rect width="36" height="24" fill="#012169"/><rect width="16" height="11" fill="#012169"/><path d="M0,0 L16,11 M16,0 L0,11" fill="none" stroke="#FFFFFF" stroke-width="2"/><path d="M8,0 V11 M0,5.5 H16" fill="none" stroke="#FFFFFF" stroke-width="3.2"/><path d="M8,0 V11 M0,5.5 H16" fill="none" stroke="#C8102E" stroke-width="1.8"/><circle cx="26.5" cy="6.5" r="1.4" fill="#C8102E" stroke="#FFFFFF" stroke-width="0.6"/><circle cx="23.5" cy="11.5" r="1.4" fill="#C8102E" stroke="#FFFFFF" stroke-width="0.6"/><circle cx="30" cy="10.5" r="1.3" fill="#C8102E" stroke="#FFFFFF" stroke-width="0.6"/><circle cx="26.5" cy="18" r="1.6" fill="#C8102E" stroke="#FFFFFF" stroke-width="0.6"/></svg>"##
        }
        "ZA" => {
            r##"<svg xmlns="http://www.w3.org/2000/svg" width="36" height="24" viewBox="0 0 36 24"><rect width="36" height="12" fill="#E03C31"/><rect y="12" width="36" height="12" fill="#001489"/><polygon points="0,0 16,12 0,24" fill="#FFFFFF"/><rect y="8.5" width="36" height="7" fill="#FFFFFF"/><polygon points="0,2 14,12 0,22" fill="#007749"/><rect y="9.8" width="36" height="4.4" fill="#007749"/><polygon points="0,4.2 10.5,12 0,19.8" fill="#FFB81C"/><polygon points="0,6 8.2,12 0,18" fill="#111111"/></svg>"##
        }
        "NG" => {
            r##"<svg xmlns="http://www.w3.org/2000/svg" width="36" height="24" viewBox="0 0 36 24"><rect width="12" height="24" fill="#008751"/><rect x="12" width="12" height="24" fill="#FFFFFF"/><rect x="24" width="12" height="24" fill="#008751"/></svg>"##
        }
        "EG" => {
            r##"<svg xmlns="http://www.w3.org/2000/svg" width="36" height="24" viewBox="0 0 36 24"><rect width="36" height="8" fill="#CE1126"/><rect y="8" width="36" height="8" fill="#FFFFFF"/><rect y="16" width="36" height="8" fill="#111111"/><circle cx="18" cy="12" r="2.1" fill="#C09300"/></svg>"##
        }
        "MO" => {
            r##"<svg xmlns="http://www.w3.org/2000/svg" width="36" height="24" viewBox="0 0 36 24"><rect width="36" height="24" fill="#00785E"/><circle cx="18" cy="13.5" r="4.2" fill="#FFFFFF"/><circle cx="14.5" cy="14" r="2.5" fill="#FFFFFF"/><circle cx="21.5" cy="14" r="2.5" fill="#FFFFFF"/><rect x="11" y="17.5" width="14" height="1.4" fill="#FFFFFF"/><circle cx="18" cy="6.5" r="1.2" fill="#FFDE00"/><circle cx="14" cy="8" r="0.8" fill="#FFDE00"/><circle cx="22" cy="8" r="0.8" fill="#FFDE00"/></svg>"##
        }
        "IS" => {
            r##"<svg xmlns="http://www.w3.org/2000/svg" width="36" height="24" viewBox="0 0 36 24"><rect width="36" height="24" fill="#02529C"/><rect x="10" width="6" height="24" fill="#FFFFFF"/><rect y="9" width="36" height="6" fill="#FFFFFF"/><rect x="11.5" width="3" height="24" fill="#DC1E35"/><rect y="10.5" width="36" height="3" fill="#DC1E35"/></svg>"##
        }
        "EE" => {
            r##"<svg xmlns="http://www.w3.org/2000/svg" width="36" height="24" viewBox="0 0 36 24"><rect width="36" height="8" fill="#0072CE"/><rect y="8" width="36" height="8" fill="#111111"/><rect y="16" width="36" height="8" fill="#FFFFFF"/></svg>"##
        }
        "LV" => {
            r##"<svg xmlns="http://www.w3.org/2000/svg" width="36" height="24" viewBox="0 0 36 24"><rect width="36" height="24" fill="#9E3039"/><rect y="9.6" width="36" height="4.8" fill="#FFFFFF"/></svg>"##
        }
        "LT" => {
            r##"<svg xmlns="http://www.w3.org/2000/svg" width="36" height="24" viewBox="0 0 36 24"><rect width="36" height="8" fill="#FDB913"/><rect y="8" width="36" height="8" fill="#006A44"/><rect y="16" width="36" height="8" fill="#C1272D"/></svg>"##
        }
        "PE" => {
            r##"<svg xmlns="http://www.w3.org/2000/svg" width="36" height="24" viewBox="0 0 36 24"><rect width="12" height="24" fill="#D91023"/><rect x="12" width="12" height="24" fill="#FFFFFF"/><rect x="24" width="12" height="24" fill="#D91023"/></svg>"##
        }
        "SA" => {
            r##"<svg xmlns="http://www.w3.org/2000/svg" width="36" height="24" viewBox="0 0 36 24"><rect width="36" height="24" fill="#006C35"/><rect x="8" y="8" width="20" height="3" rx="1" fill="#FFFFFF"/><rect x="10" y="14.5" width="16" height="1.6" rx="0.8" fill="#FFFFFF"/></svg>"##
        }
        "BD" => {
            r##"<svg xmlns="http://www.w3.org/2000/svg" width="36" height="24" viewBox="0 0 36 24"><rect width="36" height="24" fill="#006A4E"/><circle cx="16" cy="12" r="5.5" fill="#F42A41"/></svg>"##
        }
        "PK" => {
            r##"<svg xmlns="http://www.w3.org/2000/svg" width="36" height="24" viewBox="0 0 36 24"><rect width="36" height="24" fill="#01411C"/><rect width="9" height="24" fill="#FFFFFF"/><circle cx="22" cy="12" r="5" fill="#FFFFFF"/><circle cx="23.8" cy="10.8" r="4.2" fill="#01411C"/><circle cx="25.5" cy="9.5" r="1.2" fill="#FFFFFF"/></svg>"##
        }
        "KZ" => {
            r##"<svg xmlns="http://www.w3.org/2000/svg" width="36" height="24" viewBox="0 0 36 24"><rect width="36" height="24" fill="#00AFCA"/><rect x="2.5" y="2" width="2.4" height="20" fill="#FEC50C"/><circle cx="19" cy="11.5" r="4" fill="#FEC50C"/><path d="M12,16.5 Q19,19.5 26,16.5" fill="none" stroke="#FEC50C" stroke-width="1.6"/></svg>"##
        }
        "QA" => {
            r##"<svg xmlns="http://www.w3.org/2000/svg" width="36" height="24" viewBox="0 0 36 24"><rect width="36" height="24" fill="#8A1538"/><polygon points="0,0 10,0 13,2 10,4 13,6 10,8 13,10 10,12 13,14 10,16 13,18 10,20 13,22 10,24 0,24" fill="#FFFFFF"/></svg>"##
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
                .font(rune::TextStyle::new((h * 0.48).clamp(6.5, 11.0), 700.0).mono())
                .color(t.text_muted)
                .single_line(),
        )
        .a11y_hidden()
}

/// Segment produced by splitting a node/group title around Unicode Regional Indicator flag pairs.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum FlagTextSegment<'a> {
    Flag([char; 2]),
    Text(&'a str),
}

fn regional_indicator_letter(ch: char) -> Option<char> {
    let cp = ch as u32;
    (0x1F1E6..=0x1F1FF)
        .contains(&cp)
        .then(|| (b'A' + (cp - 0x1F1E6) as u8) as char)
}

/// Splits `input` into text runs and Unicode Regional Indicator flag pairs (`🇭🇰`, `🇺🇸`, …).
///
/// Separator whitespace directly touching a flag pair is trimmed so flex `gap` renders crisp,
/// uniform spacing between SVG flag icons and neighboring text. When `input` contains no valid
/// regional indicator pairs, returns `[FlagTextSegment::Text(input)]`.
pub fn parse_flag_text_segments(input: &str) -> Vec<FlagTextSegment<'_>> {
    let mut out = Vec::new();
    let mut iter = input.char_indices().peekable();
    let mut text_start = 0usize;
    let mut after_flag = false;

    while let Some((idx, ch)) = iter.next() {
        if let Some(a) = regional_indicator_letter(ch)
            && let Some(&(next_idx, next_ch)) = iter.peek()
            && let Some(b) = regional_indicator_letter(next_ch)
        {
            if idx > text_start {
                let raw_seg = &input[text_start..idx];
                let trimmed = if after_flag {
                    raw_seg.trim()
                } else {
                    raw_seg.trim_end()
                };
                if !trimmed.is_empty() {
                    out.push(FlagTextSegment::Text(trimmed));
                }
            }
            iter.next();
            out.push(FlagTextSegment::Flag([a, b]));
            text_start = next_idx + next_ch.len_utf8();
            after_flag = true;
        }
    }

    if out.is_empty() {
        out.push(FlagTextSegment::Text(input));
    } else if text_start < input.len() {
        let tail = input[text_start..].trim_start();
        if !tail.is_empty() {
            out.push(FlagTextSegment::Text(tail));
        }
    }
    out
}

/// Strips a leading Regional Indicator flag emoji when it matches `country_code` (for layouts
/// like Focus Dashboard that already place a larger [`country_flag_svg`] beside the title).
pub fn strip_matching_leading_flag<'a>(input: &'a str, country_code: &str) -> &'a str {
    let Some(target) = normalize_country_code(country_code) else {
        return input;
    };
    let trimmed = input.trim_start();
    let mut chars = trimmed.char_indices();
    let Some((_, c1)) = chars.next() else {
        return input;
    };
    let Some((i2, c2)) = chars.next() else {
        return input;
    };
    let (Some(a), Some(b)) = (regional_indicator_letter(c1), regional_indicator_letter(c2)) else {
        return input;
    };
    let normalized = if [a, b] == ['U', 'K'] {
        ['G', 'B']
    } else {
        [a, b]
    };
    if normalized != target {
        return input;
    }
    trimmed[i2 + c2.len_utf8()..].trim_start()
}

/// Renders an inline single-line title replacing any Unicode Regional Indicator flag emoji pairs
/// (`🇨🇦`, `🇭🇰`, `🇯🇵`, `🇸🇬`, `🇺🇸`, …) with crisp multi-color [`country_flag_svg`] icons.
///
/// Plain titles use one truncated text element without an extra layout container.
pub fn flag_text_inline(
    theme: &HacTheme,
    raw: &str,
    font: TextStyle,
    color: Color,
    flag_w: f32,
    flag_h: f32,
) -> El {
    if !raw
        .chars()
        .any(|ch| regional_indicator_letter(ch).is_some())
    {
        return text(raw.to_owned()).font(font).color(color).truncate();
    }
    let gap = if flag_w <= 16.0 { 5.0 } else { 6.0 };
    let mut line = row()
        .center_y()
        .gap(gap)
        .max_w_full()
        .min_w(0.0)
        .shrink()
        .clip_rounded(0.0);
    for seg in parse_flag_text_segments(raw) {
        match seg {
            FlagTextSegment::Flag([a, b]) => {
                let mut code = [0u8; 2];
                code[0] = a as u8;
                code[1] = b as u8;
                let code_str = std::str::from_utf8(&code).unwrap_or("IP");
                line = line.child(country_flag_svg(theme, code_str, flag_w, flag_h));
            }
            FlagTextSegment::Text(slice) => {
                // A flag may occur anywhere, so every text run must share the available width.
                line = line.child(text(slice.to_owned()).font(font).color(color).truncate());
            }
        }
    }
    line
}
