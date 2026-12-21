//! HacBox Desktop Prism theme system mapped onto `rune-kit`'s `Kit::from_palette_focus`.
//!
//! All 8 accent palettes match HacBox Android (`Theme.kt` `HacBoxPalettes`) and legacy
//! desktop `palettes.ts` 1:1, combined with Light, Carbon Dark, and OLED Pure Black surface
//! ladders, radii, typography scale, and soft CPU shadows from `tokens.css`.

use rune::{Color, Shadow, TextStyle};
use rune_kit::{Kit, PaletteFocus, PaletteSeed, StateColors};

/// The 8 official HacBox accent seed palettes (1:1 parity with Android `HacBoxPalettes`).
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq, Hash)]
#[repr(usize)]
pub enum PaletteId {
    #[default]
    Blue = 0,
    Purple = 1,
    Pink = 2,
    Red = 3,
    Orange = 4,
    Yellow = 5,
    Green = 6,
    Graphite = 7,
}

/// Static specification of one HacBox seed palette.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct PaletteSpec {
    pub id: PaletteId,
    pub name: &'static str,
    pub primary_light_rgb: u32,
    pub primary_dark_rgb: u32,
    pub tertiary_light_rgb: u32,
    pub tertiary_dark_rgb: u32,
    pub primary_light_hex: &'static str,
    pub primary_dark_hex: &'static str,
}

impl PaletteSpec {
    pub fn primary(&self, dark: bool) -> Color {
        Color::srgb(if dark {
            self.primary_dark_rgb
        } else {
            self.primary_light_rgb
        })
    }

    pub fn tertiary(&self, dark: bool) -> Color {
        Color::srgb(if dark {
            self.tertiary_dark_rgb
        } else {
            self.tertiary_light_rgb
        })
    }

    /// Primary accent hex string (`"#RRGGBB"`) for the requested brightness.
    pub fn primary_hex(&self, dark: bool) -> &'static str {
        if dark {
            self.primary_dark_hex
        } else {
            self.primary_light_hex
        }
    }

    /// Relative sRGB luminance check matching `palettes.ts` (`luminance > 0.56` -> dark ink).
    pub fn on_primary(&self, dark: bool) -> Color {
        let rgb = if dark {
            self.primary_dark_rgb
        } else {
            self.primary_light_rgb
        };
        let [_, r, g, b] = rgb.to_be_bytes();
        let lum = (0.2126 * f32::from(r) + 0.7152 * f32::from(g) + 0.0722 * f32::from(b)) / 255.0;
        if lum > 0.56 {
            Color::srgb(0x141416)
        } else {
            Color::WHITE
        }
    }
}

/// All 8 HacBox palettes in canonical index order (`0..=7`).
pub const HACBOX_PALETTES: [PaletteSpec; 8] = [
    PaletteSpec {
        id: PaletteId::Blue,
        name: "Blue",
        primary_light_rgb: 0x007AFF,
        primary_dark_rgb: 0x2B90FF,
        tertiary_light_rgb: 0x28B84E,
        tertiary_dark_rgb: 0x30C754,
        primary_light_hex: "#007AFF",
        primary_dark_hex: "#2B90FF",
    },
    PaletteSpec {
        id: PaletteId::Purple,
        name: "Purple",
        primary_light_rgb: 0xCB30E0,
        primary_dark_rgb: 0xD65EEB,
        tertiary_light_rgb: 0x007AFF,
        tertiary_dark_rgb: 0x2B90FF,
        primary_light_hex: "#CB30E0",
        primary_dark_hex: "#D65EEB",
    },
    PaletteSpec {
        id: PaletteId::Pink,
        name: "Pink",
        primary_light_rgb: 0xFF2D55,
        primary_dark_rgb: 0xFF4F72,
        tertiary_light_rgb: 0x007AFF,
        tertiary_dark_rgb: 0x2B90FF,
        primary_light_hex: "#FF2D55",
        primary_dark_hex: "#FF4F72",
    },
    PaletteSpec {
        id: PaletteId::Red,
        name: "Red",
        primary_light_rgb: 0xFF383C,
        primary_dark_rgb: 0xFF5458,
        tertiary_light_rgb: 0x007AFF,
        tertiary_dark_rgb: 0x2B90FF,
        primary_light_hex: "#FF383C",
        primary_dark_hex: "#FF5458",
    },
    PaletteSpec {
        id: PaletteId::Orange,
        name: "Orange",
        primary_light_rgb: 0xEB7C16,
        primary_dark_rgb: 0xFF9B3D,
        tertiary_light_rgb: 0x007AFF,
        tertiary_dark_rgb: 0x2B90FF,
        primary_light_hex: "#EB7C16",
        primary_dark_hex: "#FF9B3D",
    },
    PaletteSpec {
        id: PaletteId::Yellow,
        name: "Yellow",
        primary_light_rgb: 0xD9A300,
        primary_dark_rgb: 0xE5B31A,
        tertiary_light_rgb: 0x007AFF,
        tertiary_dark_rgb: 0x2B90FF,
        primary_light_hex: "#D9A300",
        primary_dark_hex: "#E5B31A",
    },
    PaletteSpec {
        id: PaletteId::Green,
        name: "Green",
        primary_light_rgb: 0x28B84E,
        primary_dark_rgb: 0x30C754,
        tertiary_light_rgb: 0x007AFF,
        tertiary_dark_rgb: 0x2B90FF,
        primary_light_hex: "#28B84E",
        primary_dark_hex: "#30C754",
    },
    PaletteSpec {
        id: PaletteId::Graphite,
        name: "Graphite",
        primary_light_rgb: 0x636366,
        primary_dark_rgb: 0xB4B4BA,
        tertiary_light_rgb: 0x007AFF,
        tertiary_dark_rgb: 0x2B90FF,
        primary_light_hex: "#636366",
        primary_dark_hex: "#B4B4BA",
    },
];

impl PaletteId {
    pub const ALL: [PaletteId; 8] = [
        PaletteId::Blue,
        PaletteId::Purple,
        PaletteId::Pink,
        PaletteId::Red,
        PaletteId::Orange,
        PaletteId::Yellow,
        PaletteId::Green,
        PaletteId::Graphite,
    ];

    /// Safely resolves a numeric `seedColorIndex` (`0..=7`), clamping out-of-range values.
    pub fn from_index(index: usize) -> Self {
        Self::ALL[index.min(Self::ALL.len() - 1)]
    }

    pub fn index(self) -> usize {
        self as usize
    }

    pub fn spec(self) -> &'static PaletteSpec {
        &HACBOX_PALETTES[self.index()]
    }

    pub fn from_name(name: &str) -> Option<Self> {
        let lower = name.trim().to_ascii_lowercase();
        Self::ALL
            .into_iter()
            .find(|id| id.spec().name.eq_ignore_ascii_case(&lower))
    }
}

/// User-selected appearance preference.
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq, Hash)]
pub enum ThemeAppearance {
    #[default]
    System,
    Light,
    Dark,
    Oled,
}

/// Concrete resolved appearance after applying OS dark-mode state.
#[derive(Clone, Copy, Debug, PartialEq, Eq, Hash)]
pub enum ResolvedAppearance {
    Light,
    Dark,
    Oled,
}

impl ThemeAppearance {
    /// Maps legacy `AppSettings` (`themeMode`: `"SYSTEM" | "LIGHT" | "DARK"` + `pureBlackDark`)
    /// into [`ThemeAppearance`]. Note that `System` + `pure_black_dark` resolves to `Oled` when
    /// `system_dark` is `true` via [`Self::resolve_with_oled`].
    pub fn from_settings(theme_mode: &str, pure_black_dark: bool) -> Self {
        match theme_mode.trim().to_ascii_uppercase().as_str() {
            "LIGHT" => Self::Light,
            "DARK" => {
                if pure_black_dark {
                    Self::Oled
                } else {
                    Self::Dark
                }
            }
            "OLED" => Self::Oled,
            _ => Self::System,
        }
    }

    pub fn resolve(self, system_dark: bool) -> ResolvedAppearance {
        self.resolve_with_oled(system_dark, false)
    }

    /// Resolves appearance while honoring `pure_black_dark` even under `ThemeAppearance::System`.
    pub fn resolve_with_oled(self, system_dark: bool, pure_black_dark: bool) -> ResolvedAppearance {
        match self {
            Self::Light => ResolvedAppearance::Light,
            Self::Dark => {
                if pure_black_dark {
                    ResolvedAppearance::Oled
                } else {
                    ResolvedAppearance::Dark
                }
            }
            Self::Oled => ResolvedAppearance::Oled,
            Self::System => {
                if system_dark {
                    if pure_black_dark {
                        ResolvedAppearance::Oled
                    } else {
                        ResolvedAppearance::Dark
                    }
                } else {
                    ResolvedAppearance::Light
                }
            }
        }
    }

    pub fn is_dark(self, system_dark: bool) -> bool {
        self.resolve(system_dark).is_dark()
    }
}

impl ResolvedAppearance {
    pub fn is_dark(self) -> bool {
        !matches!(self, Self::Light)
    }

    pub fn is_oled(self) -> bool {
        matches!(self, Self::Oled)
    }
}

/// Corner radii aligned 1:1 with HacBox Electron Prism (`tokens.css` + `PrismKit.tsx`).
///
/// Pair cards, grouped containers, and controls with `.continuous_corners()` for Apple-style
/// continuous squircle curvature (100% pure CPU under `CpuFirst::Only`).
#[derive(Clone, Copy, Debug, PartialEq)]
pub struct HacRadii {
    /// Standard Prism card corner radius (`20pt`, matches Electron 20–24px cards).
    pub card: f32,
    /// Large grouped / dashboard panel radius (`24pt`, matches `.hb-card` / `PrismGroupedCard`).
    pub card_lg: f32,
    /// Hero / landmark / dialog sheet corner radius (`26pt`).
    pub card_hero: f32,
    /// Proxy node card / popover menu radius (`18pt`).
    pub node: f32,
    /// Inner surface block / text field / segmented control radius (`14pt`).
    pub block: f32,
    /// Panel / nested container radius (`14pt`).
    pub panel: f32,
    /// Interactive control / button / nav item radius (`10pt`).
    pub control: f32,
    /// Compact tag / protocol / latency badge radius (`7pt`).
    pub badge: f32,
    /// Full capsule / pill radius (`999pt`).
    pub pill: f32,
}

impl Default for HacRadii {
    fn default() -> Self {
        Self {
            card: 20.0,
            card_lg: 24.0,
            card_hero: 26.0,
            node: 18.0,
            block: 14.0,
            panel: 14.0,
            control: 10.0,
            badge: 7.0,
            pill: 999.0,
        }
    }
}

/// Pure-CPU box shadow elevation tokens (`Kind::Shadow`, zero `NeedsGpu` triggers).
#[derive(Clone, Copy, Debug)]
pub struct HacShadows {
    /// Primary popover / modal / toast elevation shadow (`--hb-popover-shadow`).
    pub popover: Shadow,
    /// Subtle secondary ambient layer for light-mode popovers.
    pub popover_ambient: Shadow,
    /// Segmented control active pill lift shadow.
    pub segment_thumb: Shadow,
    /// Switch circular thumb shadow.
    pub switch_thumb: Shadow,
}

impl HacShadows {
    pub fn build(appearance: ResolvedAppearance) -> Self {
        match appearance {
            ResolvedAppearance::Light => Self {
                popover: Shadow {
                    x: 0.0,
                    y: 10.0,
                    blur: 28.0,
                    spread: 0.0,
                    color: Color::srgb(0x0F172A).alpha(0.11),
                    inset: false,
                },
                popover_ambient: Shadow {
                    x: 0.0,
                    y: 2.0,
                    blur: 6.0,
                    spread: 0.0,
                    color: Color::srgb(0x0F172A).alpha(0.05),
                    inset: false,
                },
                segment_thumb: Shadow {
                    x: 0.0,
                    y: 1.0,
                    blur: 3.0,
                    spread: 0.0,
                    color: Color::srgb(0x0F172A).alpha(0.07),
                    inset: false,
                },
                switch_thumb: Shadow {
                    x: 0.0,
                    y: 1.0,
                    blur: 2.0,
                    spread: 0.0,
                    color: Color::BLACK.alpha(0.14),
                    inset: false,
                },
            },
            ResolvedAppearance::Dark => Self {
                popover: Shadow {
                    x: 0.0,
                    y: 14.0,
                    blur: 36.0,
                    spread: 0.0,
                    color: Color::BLACK.alpha(0.48),
                    inset: false,
                },
                popover_ambient: Shadow {
                    x: 0.0,
                    y: 2.0,
                    blur: 8.0,
                    spread: 0.0,
                    color: Color::BLACK.alpha(0.28),
                    inset: false,
                },
                segment_thumb: Shadow {
                    x: 0.0,
                    y: 1.0,
                    blur: 3.0,
                    spread: 0.0,
                    color: Color::BLACK.alpha(0.30),
                    inset: false,
                },
                switch_thumb: Shadow {
                    x: 0.0,
                    y: 1.0,
                    blur: 2.0,
                    spread: 0.0,
                    color: Color::BLACK.alpha(0.24),
                    inset: false,
                },
            },
            ResolvedAppearance::Oled => Self {
                popover: Shadow {
                    x: 0.0,
                    y: 16.0,
                    blur: 42.0,
                    spread: 0.0,
                    color: Color::BLACK.alpha(0.62),
                    inset: false,
                },
                popover_ambient: Shadow {
                    x: 0.0,
                    y: 2.0,
                    blur: 8.0,
                    spread: 0.0,
                    color: Color::BLACK.alpha(0.36),
                    inset: false,
                },
                segment_thumb: Shadow {
                    x: 0.0,
                    y: 1.0,
                    blur: 3.0,
                    spread: 0.0,
                    color: Color::BLACK.alpha(0.36),
                    inset: false,
                },
                switch_thumb: Shadow {
                    x: 0.0,
                    y: 1.0,
                    blur: 2.0,
                    spread: 0.0,
                    color: Color::BLACK.alpha(0.28),
                    inset: false,
                },
            },
        }
    }

    /// Subtle luminous outer glow for the active Hero Connect Orb/Capsule (pure CPU `Kind::Shadow`).
    pub fn accent_glow(primary: Color, dark: bool) -> Shadow {
        Shadow {
            x: 0.0,
            y: 4.0,
            blur: 18.0,
            spread: 0.0,
            color: primary.alpha(if dark { 0.34 } else { 0.26 }),
            inset: false,
        }
    }
}

/// Complete Electron Prism typography scale (`TitleBar`, `Sidebar`, `PrismKit`, `Dashboard`).
#[derive(Clone, Copy, Debug)]
pub struct HacTypography {
    /// Focus sanctuary elapsed timer (`32pt`, bold 700, monospace tabular numerals).
    pub hero_timer: TextStyle,
    /// Landmark hero active node title (`22pt`, bold 700, tight tracking `-0.3`).
    pub hero_title: TextStyle,
    /// Page header title (`20pt`, bold 700, tight tracking `-0.3`).
    pub page_title: TextStyle,
    /// Dialog & modal title (`16.5pt`, semibold 600, tracking `-0.2`).
    pub dialog_title: TextStyle,
    /// Card headline / sidebar brand (`16pt`, bold 700, tracking `-0.2`).
    pub card_title: TextStyle,
    /// Section heading (`13.5pt`, semibold 600).
    pub section_title: TextStyle,
    /// Setting row title (`14pt`, regular 400).
    pub row_title: TextStyle,
    /// Selected / emphasized setting row title (`14pt`, semibold 600).
    pub row_title_medium: TextStyle,
    /// Standard body / button / field text (`13pt`, regular 400).
    pub body: TextStyle,
    /// Emphasized body / button text (`13pt`, semibold 600).
    pub body_medium: TextStyle,
    /// Sidebar destination label idle (`13.5pt`, medium 500).
    pub nav: TextStyle,
    /// Sidebar destination label active (`13.5pt`, semibold 600).
    pub nav_active: TextStyle,
    /// Secondary caption / row subtitle (`12pt`, regular 400).
    pub caption: TextStyle,
    /// Group header / field label (`12pt`, medium 500).
    pub caption_medium: TextStyle,
    /// Micro status / sublabel (`11pt`, medium 500).
    pub micro: TextStyle,
    /// Compact pill / protocol tag (`10.5pt`, semibold 600).
    pub badge: TextStyle,
    /// Hero KPI metric readout (`24pt`, bold 700, monospace tabular).
    pub kpi_hero: TextStyle,
    /// Standard KPI metric readout (`18pt`, semibold 600, monospace tabular).
    pub kpi: TextStyle,
    /// Standard monospace readout (`12.5pt`, medium 500, tabular numerals).
    pub mono: TextStyle,
    /// Emphasized dashboard KPI footer readout (`15.5pt`, semibold 600, monospace tabular).
    pub mono_metric: TextStyle,
    /// Compact monospace readout (`11pt`, semibold 600 — latency pills, sidebar speeds).
    pub mono_sm: TextStyle,
}

impl Default for HacTypography {
    fn default() -> Self {
        Self {
            hero_timer: TextStyle::new(32.0, 700.0)
                .mono()
                .features("'tnum' 1")
                .lh(38.0)
                .tracking(-0.5),
            hero_title: TextStyle::new(22.0, 700.0).lh(28.0).tracking(-0.3),
            page_title: TextStyle::new(20.0, 700.0).lh(26.0).tracking(-0.3),
            dialog_title: TextStyle::new(16.5, 600.0).lh(22.0).tracking(-0.2),
            card_title: TextStyle::new(16.0, 700.0).lh(22.0).tracking(-0.2),
            section_title: TextStyle::new(13.5, 600.0).lh(18.0),
            row_title: TextStyle::new(14.0, 400.0).lh(20.0),
            row_title_medium: TextStyle::new(14.0, 600.0).lh(20.0),
            body: TextStyle::new(13.0, 400.0).lh(19.0),
            body_medium: TextStyle::new(13.0, 600.0).lh(19.0),
            nav: TextStyle::new(13.5, 500.0).lh(18.0),
            nav_active: TextStyle::new(13.5, 600.0).lh(18.0),
            caption: TextStyle::new(12.0, 400.0).lh(17.0),
            caption_medium: TextStyle::new(12.0, 500.0).lh(17.0),
            micro: TextStyle::new(11.0, 500.0).lh(15.0),
            badge: TextStyle::new(10.5, 600.0).lh(14.0),
            kpi_hero: TextStyle::new(24.0, 700.0)
                .mono()
                .features("'tnum' 1")
                .lh(30.0)
                .tracking(-0.4),
            kpi: TextStyle::new(18.0, 600.0)
                .mono()
                .features("'tnum' 1")
                .lh(24.0)
                .tracking(-0.2),
            mono: TextStyle::new(12.5, 500.0)
                .mono()
                .features("'tnum' 1")
                .lh(18.0),
            mono_metric: TextStyle::new(16.0, 700.0)
                .mono()
                .features("'tnum' 1")
                .lh(22.0)
                .tracking(-0.15),
            mono_sm: TextStyle::new(11.0, 600.0)
                .mono()
                .features("'tnum' 1")
                .lh(15.0),
        }
    }
}

/// Converts a linear [`rune::Color`] to 8-bit sRGB `(r, g, b)`.
pub fn color_to_srgb_u8(color: Color) -> (u8, u8, u8) {
    let r = (rune::color::srgb_encode(color.r).clamp(0.0, 1.0) * 255.0).round() as u8;
    let g = (rune::color::srgb_encode(color.g).clamp(0.0, 1.0) * 255.0).round() as u8;
    let b = (rune::color::srgb_encode(color.b).clamp(0.0, 1.0) * 255.0).round() as u8;
    (r, g, b)
}

/// Formats a [`rune::Color`] as `#RRGGBB` sRGB hex (for dynamic SVG assets).
pub fn color_to_hex(color: Color) -> String {
    let (r, g, b) = color_to_srgb_u8(color);
    format!("#{r:02X}{g:02X}{b:02X}")
}

/// Semantic color and surface tokens for HacBox Desktop UI (1:1 match with `tokens.css`).
#[derive(Clone, Copy, Debug)]
pub struct HacTokens {
    // Surface ladder
    pub page: Color,
    pub sidebar: Color,
    pub sidebar_well: Color,
    pub card: Color,
    pub block: Color,
    pub inset: Color,
    pub popover: Color,
    pub scrim: Color,

    // Borders & hairlines
    pub card_border: Color,
    pub divider: Color,
    pub popover_border: Color,
    pub hover: Color,
    pub pressed: Color,

    // Text hierarchy
    pub text: Color,
    pub text_muted: Color,
    pub text_faint: Color,

    // Accent tokens
    pub primary: Color,
    pub on_primary: Color,
    pub primary_soft: Color,
    pub primary_border: Color,
    pub tertiary: Color,
    pub chart_direct: Color,

    // Semantic status colors
    pub green: Color,
    pub green_soft: Color,
    pub red: Color,
    pub red_soft: Color,
    pub amber: Color,
    pub amber_soft: Color,
    pub blue: Color,
    pub blue_soft: Color,

    pub radii: HacRadii,
    pub shadows: HacShadows,
}

impl HacTokens {
    pub fn build(appearance: ResolvedAppearance, palette: PaletteId) -> Self {
        let spec = palette.spec();
        let dark = appearance.is_dark();
        let primary = spec.primary(dark);
        let on_primary = spec.on_primary(dark);
        let tertiary = spec.tertiary(dark);
        let shadows = HacShadows::build(appearance);

        match appearance {
            ResolvedAppearance::Light => {
                let page = Color::srgb(0xF3F4F8);
                let green = Color::srgb(0x28A745);
                let red = Color::srgb(0xFF3B30);
                let amber = Color::srgb(0xEB7C16);
                let blue = Color::srgb(0x007AFF);
                Self {
                    page,
                    sidebar: Color::srgb(0xEBEDF3),
                    sidebar_well: Color::srgb(0x1C1C1E).alpha(0.045),
                    card: Color::WHITE,
                    block: Color::srgb(0xF2F3F7),
                    inset: Color::srgb(0xE7E9F0),
                    popover: Color::WHITE.alpha(0.97),
                    scrim: Color::BLACK.alpha(0.38),
                    card_border: Color::srgb(0x1C1C1E).alpha(0.055),
                    divider: Color::srgb(0x1C1C1E).alpha(0.065),
                    popover_border: Color::srgb(0x1C1C1E).alpha(0.09),
                    hover: Color::srgb(0x1C1C1E).alpha(0.055),
                    pressed: Color::srgb(0x1C1C1E).alpha(0.09),
                    text: Color::srgb(0x1C1C1E),
                    text_muted: Color::srgb(0x6E6E73),
                    text_faint: Color::srgb(0x98989F),
                    primary,
                    on_primary,
                    primary_soft: primary.alpha(0.11),
                    primary_border: primary.alpha(0.24),
                    tertiary,
                    chart_direct: primary.mix(Color::WHITE, 0.54),
                    green,
                    green_soft: green.alpha(0.13),
                    red,
                    red_soft: red.alpha(0.13),
                    amber,
                    amber_soft: amber.alpha(0.14),
                    blue,
                    blue_soft: blue.alpha(0.13),
                    radii: HacRadii::default(),
                    shadows,
                }
            }
            ResolvedAppearance::Dark => {
                let page = Color::srgb(0x0A0A0B);
                let block = Color::srgb(0x262628);
                let green = Color::srgb(0x4CD964);
                let red = Color::srgb(0xFF6961);
                let amber = Color::srgb(0xFF9B3D);
                let blue = Color::srgb(0x2B90FF);
                Self {
                    page,
                    sidebar: Color::srgb(0x111113),
                    sidebar_well: Color::WHITE.alpha(0.048),
                    card: Color::srgb(0x1C1C1E),
                    block,
                    inset: Color::srgb(0x333336),
                    popover: Color::srgb(0x222226).alpha(0.97),
                    scrim: Color::BLACK.alpha(0.48),
                    card_border: Color::WHITE.alpha(0.055),
                    divider: Color::WHITE.alpha(0.065),
                    popover_border: Color::WHITE.alpha(0.10),
                    hover: Color::WHITE.alpha(0.065),
                    pressed: Color::WHITE.alpha(0.10),
                    text: Color::srgb(0xEBEBEB),
                    text_muted: Color::srgb(0x8E8E93),
                    text_faint: Color::srgb(0x636366),
                    primary,
                    on_primary,
                    primary_soft: primary.alpha(0.13),
                    primary_border: primary.alpha(0.28),
                    tertiary,
                    chart_direct: primary.mix(block, 0.46),
                    green,
                    green_soft: green.alpha(0.16),
                    red,
                    red_soft: red.alpha(0.16),
                    amber,
                    amber_soft: amber.alpha(0.16),
                    blue,
                    blue_soft: blue.alpha(0.16),
                    radii: HacRadii::default(),
                    shadows,
                }
            }
            ResolvedAppearance::Oled => {
                let page = Color::BLACK;
                let block = Color::srgb(0x262626);
                let green = Color::srgb(0x4CD964);
                let red = Color::srgb(0xFF6961);
                let amber = Color::srgb(0xFF9B3D);
                let blue = Color::srgb(0x2B90FF);
                Self {
                    page,
                    sidebar: Color::srgb(0x080809),
                    sidebar_well: Color::WHITE.alpha(0.055),
                    card: Color::srgb(0x1A1A1A),
                    block,
                    inset: Color::srgb(0x333333),
                    popover: Color::srgb(0x18181A).alpha(0.98),
                    scrim: Color::BLACK.alpha(0.58),
                    card_border: Color::WHITE.alpha(0.08),
                    divider: Color::WHITE.alpha(0.075),
                    popover_border: Color::WHITE.alpha(0.11),
                    hover: Color::WHITE.alpha(0.08),
                    pressed: Color::WHITE.alpha(0.12),
                    text: Color::srgb(0xEBEBEB),
                    text_muted: Color::srgb(0x8E8E93),
                    text_faint: Color::srgb(0x636366),
                    primary,
                    on_primary,
                    primary_soft: primary.alpha(0.14),
                    primary_border: primary.alpha(0.30),
                    tertiary,
                    chart_direct: primary.mix(block, 0.46),
                    green,
                    green_soft: green.alpha(0.16),
                    red,
                    red_soft: red.alpha(0.16),
                    amber,
                    amber_soft: amber.alpha(0.16),
                    blue,
                    blue_soft: blue.alpha(0.16),
                    radii: HacRadii::default(),
                    shadows,
                }
            }
        }
    }
}

/// Complete resolved HacBox theme pairing a calibrated `rune_kit::Kit`, [`HacTokens`],
/// and [`HacTypography`].
#[derive(Clone, Debug)]
pub struct HacTheme {
    pub appearance: ResolvedAppearance,
    pub palette: PaletteId,
    pub kit: Kit,
    pub tokens: HacTokens,
    pub ty: HacTypography,
}

impl HacTheme {
    /// Builds a theme from user preferences (`appearance`, `palette`) and live `cx.system_dark()`.
    pub fn new(appearance: ThemeAppearance, palette: PaletteId, system_dark: bool) -> Self {
        Self::from_resolved(appearance.resolve(system_dark), palette)
    }

    /// Builds a theme directly from `AppSettings` values (`theme_mode`, `pure_black_dark`, `seed_color_index`).
    pub fn from_settings(
        theme_mode: &str,
        pure_black_dark: bool,
        seed_color_index: usize,
        system_dark: bool,
    ) -> Self {
        let appearance = ThemeAppearance::from_settings(theme_mode, pure_black_dark)
            .resolve_with_oled(system_dark, pure_black_dark);
        Self::from_resolved(appearance, PaletteId::from_index(seed_color_index))
    }

    /// Builds a calibrated `Kit` + `HacTokens` for a concrete [`ResolvedAppearance`] and [`PaletteId`].
    pub fn from_resolved(appearance: ResolvedAppearance, palette: PaletteId) -> Self {
        let tokens = HacTokens::build(appearance, palette);
        let ty = HacTypography::default();
        let mut kit = Kit::from_palette_focus(
            PaletteSeed {
                bg: tokens.page,
                fg: tokens.text,
                accent: tokens.primary,
            },
            PaletteFocus::Accent,
        );

        // Calibrate `rune-kit` surfaces, radii & status tokens to match HacBox's exact surface ladder.
        kit.c.page = tokens.page;
        kit.c.bg_base = tokens.card;
        kit.c.bg_deep = tokens.sidebar;
        kit.c.layer_01 = tokens.card;
        kit.c.layer_02 = tokens.block;
        kit.c.layer_03 = tokens.inset;
        kit.c.bg_accent = tokens.primary;
        kit.c.text_accent = tokens.primary;
        kit.c.icon_accent = tokens.primary;
        kit.c.submit_fg = tokens.on_primary;
        kit.c.submit_icon = tokens.on_primary;
        kit.c.text_base = tokens.text;
        kit.c.text_muted = tokens.text_muted;
        kit.c.text_faint = tokens.text_faint;
        kit.c.border_muted = tokens.divider;
        kit.c.border_base = tokens.card_border;
        kit.c.border_focus = tokens.primary;
        kit.c.hover = tokens.hover;
        kit.c.pressed = tokens.pressed;
        kit.c.scrim = tokens.scrim;
        kit.c.success = StateColors {
            bg: tokens.green_soft,
            fg: tokens.green,
            border: tokens.green.alpha(0.32),
            icon: tokens.green,
        };
        kit.c.warning = StateColors {
            bg: tokens.amber_soft,
            fg: tokens.amber,
            border: tokens.amber.alpha(0.32),
            icon: tokens.amber,
        };
        kit.c.danger = StateColors {
            bg: tokens.red_soft,
            fg: tokens.red,
            border: tokens.red.alpha(0.32),
            icon: tokens.red,
        };
        kit.c.info = StateColors {
            bg: tokens.blue_soft,
            fg: tokens.blue,
            border: tokens.blue.alpha(0.32),
            icon: tokens.blue,
        };

        Self {
            appearance,
            palette,
            kit,
            tokens,
            ty,
        }
    }

    pub fn is_dark(&self) -> bool {
        self.appearance.is_dark()
    }

    pub fn is_oled(&self) -> bool {
        self.appearance.is_oled()
    }
}
