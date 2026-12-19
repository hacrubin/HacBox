//! HacBox Desktop Prism theme system mapped onto `rune-kit`'s `Kit::from_palette_focus`.
//!
//! All 8 accent palettes match HacBox Android (`Theme.kt` `HacBoxPalettes`) and legacy
//! desktop `palettes.ts` 1:1, combined with Light, Carbon Dark, and OLED Pure Black surface
//! ladders from `tokens.css`.

use rune::Color;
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

/// Corner radii aligned with HacBox's clean OpenCode-grade minimalist Prism hierarchy.
#[derive(Clone, Copy, Debug, PartialEq)]
pub struct HacRadii {
    pub card: f32,
    pub panel: f32,
    pub control: f32,
    pub badge: f32,
    pub pill: f32,
}

impl Default for HacRadii {
    fn default() -> Self {
        Self {
            card: 18.0,
            panel: 14.0,
            control: 10.0,
            badge: 7.0,
            pill: 999.0,
        }
    }
}

/// Semantic color and surface tokens for HacBox Desktop UI.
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
}

impl HacTokens {
    pub fn build(appearance: ResolvedAppearance, palette: PaletteId) -> Self {
        let spec = palette.spec();
        let dark = appearance.is_dark();
        let primary = spec.primary(dark);
        let on_primary = spec.on_primary(dark);
        let tertiary = spec.tertiary(dark);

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
                    scrim: Color::BLACK.alpha(0.32),
                    card_border: Color::srgb(0x1C1C1E).alpha(0.065),
                    divider: Color::srgb(0x1C1C1E).alpha(0.075),
                    popover_border: Color::srgb(0x1C1C1E).alpha(0.10),
                    hover: Color::srgb(0x1C1C1E).alpha(0.045),
                    pressed: Color::srgb(0x1C1C1E).alpha(0.08),
                    text: Color::srgb(0x1C1C1E),
                    text_muted: Color::srgb(0x6E6E73),
                    text_faint: Color::srgb(0x8E8E95),
                    primary,
                    on_primary,
                    primary_soft: primary.alpha(0.12),
                    primary_border: primary.alpha(0.26),
                    tertiary,
                    chart_direct: primary.mix(Color::WHITE, 0.50),
                    green,
                    green_soft: green.alpha(0.13),
                    red,
                    red_soft: red.alpha(0.13),
                    amber,
                    amber_soft: amber.alpha(0.14),
                    blue,
                    blue_soft: blue.alpha(0.13),
                    radii: HacRadii::default(),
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
                    sidebar_well: Color::WHITE.alpha(0.05),
                    card: Color::srgb(0x1C1C1E),
                    block,
                    inset: Color::srgb(0x333336),
                    popover: Color::srgb(0x222226).alpha(0.97),
                    scrim: Color::BLACK.alpha(0.46),
                    card_border: Color::WHITE.alpha(0.065),
                    divider: Color::WHITE.alpha(0.075),
                    popover_border: Color::WHITE.alpha(0.11),
                    hover: Color::WHITE.alpha(0.06),
                    pressed: Color::WHITE.alpha(0.10),
                    text: Color::srgb(0xEBEBEB),
                    text_muted: Color::srgb(0x8E8E93),
                    text_faint: Color::srgb(0x636366),
                    primary,
                    on_primary,
                    primary_soft: primary.alpha(0.16),
                    primary_border: primary.alpha(0.32),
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
                    card: Color::srgb(0x161618),
                    block,
                    inset: Color::srgb(0x303032),
                    popover: Color::srgb(0x18181A).alpha(0.98),
                    scrim: Color::BLACK.alpha(0.58),
                    card_border: Color::WHITE.alpha(0.085),
                    divider: Color::WHITE.alpha(0.085),
                    popover_border: Color::WHITE.alpha(0.12),
                    hover: Color::WHITE.alpha(0.07),
                    pressed: Color::WHITE.alpha(0.12),
                    text: Color::srgb(0xF0F0F2),
                    text_muted: Color::srgb(0x8E8E93),
                    text_faint: Color::srgb(0x636366),
                    primary,
                    on_primary,
                    primary_soft: primary.alpha(0.17),
                    primary_border: primary.alpha(0.34),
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
                }
            }
        }
    }
}

/// Complete resolved HacBox theme pairing a calibrated `rune_kit::Kit` with [`HacTokens`].
#[derive(Clone, Debug)]
pub struct HacTheme {
    pub appearance: ResolvedAppearance,
    pub palette: PaletteId,
    pub kit: Kit,
    pub tokens: HacTokens,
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
        let mut kit = Kit::from_palette_focus(
            PaletteSeed {
                bg: tokens.page,
                fg: tokens.text,
                accent: tokens.primary,
            },
            PaletteFocus::Accent,
        );

        // Calibrate `rune-kit` surfaces & status tokens to match HacBox's exact surface ladder.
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
        }
    }

    pub fn is_dark(&self) -> bool {
        self.appearance.is_dark()
    }

    pub fn is_oled(&self) -> bool {
        self.appearance.is_oled()
    }
}
