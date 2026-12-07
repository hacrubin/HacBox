package com.hacrubin.hacbox.ui.theme

import android.os.Build
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import com.hacrubin.hacbox.data.model.ThemeMode

/**
 * Exact FlClash v0.9.5 / prism_ui accent colors (defaultPrimaryColors in lib/common/constant.dart).
 */
@Immutable
data class SeedPalette(
    val name: String,
    val primaryLight: Color,
    val primaryDark: Color,
    val tertiaryLight: Color,
    val tertiaryDark: Color,
)

val HacBoxPalettes = listOf(
    // Vibrant dark-mode accents; Graphite lifted cleanly above onSurfaceVariant (#8E8E93)
    SeedPalette("Blue", Color(0xFF007AFF), Color(0xFF2B90FF), Color(0xFF28B84E), Color(0xFF30C754)),
    SeedPalette("Purple", Color(0xFFCB30E0), Color(0xFFD65EEB), Color(0xFF007AFF), Color(0xFF2B90FF)),
    SeedPalette("Pink", Color(0xFFFF2D55), Color(0xFFFF4F72), Color(0xFF007AFF), Color(0xFF2B90FF)),
    SeedPalette("Red", Color(0xFFFF383C), Color(0xFFFF5458), Color(0xFF007AFF), Color(0xFF2B90FF)),
    SeedPalette("Orange", Color(0xFFEB7C16), Color(0xFFFF9B3D), Color(0xFF007AFF), Color(0xFF2B90FF)),
    SeedPalette("Yellow", Color(0xFFD9A300), Color(0xFFE5B31A), Color(0xFF007AFF), Color(0xFF2B90FF)),
    SeedPalette("Green", Color(0xFF28B84E), Color(0xFF30C754), Color(0xFF007AFF), Color(0xFF2B90FF)),
    SeedPalette("Graphite", Color(0xFF636366), Color(0xFFB4B4BA), Color(0xFF007AFF), Color(0xFF2B90FF)),
)

private fun contrastOnPrimary(primary: Color): Color =
    if (primary.luminance() > 0.42f) Color(0xFF141416) else Color.White

/**
 * Mirrors FlClash prism_ui SurfaceLevel (page, card, block, inset) for crisp white light mode
 * and stepped dark mode surfaces.
 */
@Immutable
data class PrismSurfaces(
    val isDark: Boolean,
    val page: Color,
    val card: Color,
    val block: Color,
    val inset: Color,
    val glassFill: Color,
)

val LocalPrismSurfaces = staticCompositionLocalOf {
    PrismSurfaces(
        isDark = false,
        page = Color(0xFFF3F4F8),
        card = Color(0xFFFFFFFF),
        block = Color(0xFFF2F3F7),
        inset = Color(0xFFE9EBF0),
        glassFill = Color(0xD6FFFFFF),
    )
}

val HacBoxTypography = Typography(
    headlineMedium = TextStyle(
        fontWeight = FontWeight.Bold,
        fontSize = 27.sp,
        lineHeight = 33.sp,
        letterSpacing = (-0.4).sp,
    ),
    titleLarge = TextStyle(
        fontWeight = FontWeight.SemiBold,
        fontSize = 20.sp,
        lineHeight = 26.sp,
        letterSpacing = (-0.2).sp,
    ),
    titleMedium = TextStyle(
        fontWeight = FontWeight.SemiBold,
        fontSize = 15.sp,
        lineHeight = 21.sp,
    ),
    titleSmall = TextStyle(
        fontWeight = FontWeight.SemiBold,
        fontSize = 14.sp,
        lineHeight = 19.sp,
    ),
    bodyMedium = TextStyle(
        fontWeight = FontWeight.Normal,
        fontSize = 14.sp,
        lineHeight = 20.sp,
    ),
    labelMedium = TextStyle(
        fontWeight = FontWeight.Medium,
        fontSize = 12.sp,
        lineHeight = 16.sp,
    ),
    labelSmall = TextStyle(
        fontWeight = FontWeight.Medium,
        fontSize = 11.sp,
        lineHeight = 14.sp,
    ),
)

val MonoMetricStyle = TextStyle(
    fontFamily = FontFamily.Monospace,
    fontFeatureSettings = "tnum",
    fontWeight = FontWeight.SemiBold,
)

@Composable
fun HacBoxTheme(
    themeMode: ThemeMode,
    dynamicColor: Boolean,
    pureBlackDark: Boolean,
    seedColorIndex: Int,
    content: @Composable () -> Unit,
) {
    val darkTheme = when (themeMode) {
        ThemeMode.SYSTEM -> isSystemInDarkTheme()
        ThemeMode.LIGHT -> false
        ThemeMode.DARK -> true
    }

    val context = LocalContext.current
    val safeSeedIndex = seedColorIndex.coerceIn(0, HacBoxPalettes.lastIndex)

    val colorScheme: ColorScheme = remember(darkTheme, dynamicColor, pureBlackDark, safeSeedIndex) {
        val palette = HacBoxPalettes[safeSeedIndex]
        var scheme: ColorScheme = when {
            dynamicColor && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> {
                if (darkTheme) {
                    dynamicDarkColorScheme(context).copy(
                        background = Color(0xFF0A0A0B),
                        onBackground = Color(0xFFEBEBEB),
                        surface = Color(0xFF0A0A0B),
                        onSurface = Color(0xFFEBEBEB),
                        onSurfaceVariant = Color(0xFF8E8E93),
                        surfaceContainerLowest = Color(0xFF000000),
                        surfaceContainerLow = Color(0xFF1C1C1E),
                        surfaceContainer = Color(0xFF1C1C1E),
                        surfaceContainerHigh = Color(0xFF262628),
                        surfaceContainerHighest = Color(0xFF333336),
                        outline = Color(0xFF48484A),
                        outlineVariant = Color(0xFF2C2C2E),
                        inverseSurface = Color(0xFF262628),
                        inverseOnSurface = Color(0xFFEBEBEB),
                    )
                } else {
                    dynamicLightColorScheme(context)
                }
            }
            darkTheme -> darkColorScheme(
                primary = palette.primaryDark,
                onPrimary = contrastOnPrimary(palette.primaryDark),
                primaryContainer = palette.primaryDark.copy(alpha = 0.20f),
                onPrimaryContainer = palette.primaryDark,
                secondary = Color(0xFF8E8E93),
                onSecondary = Color(0xFF141415),
                secondaryContainer = Color(0xFF262628),
                onSecondaryContainer = Color(0xFFEBEBEB),
                tertiary = palette.tertiaryDark,
                // Pure neutral carbon surface ladder (zero blue-slate tint, borderless cards)
                background = Color(0xFF0A0A0B),
                onBackground = Color(0xFFEBEBEB),
                surface = Color(0xFF0A0A0B),
                onSurface = Color(0xFFEBEBEB),
                onSurfaceVariant = Color(0xFF8E8E93),
                surfaceContainerLowest = Color(0xFF000000),
                surfaceContainerLow = Color(0xFF1C1C1E),
                surfaceContainer = Color(0xFF1C1C1E),
                surfaceContainerHigh = Color(0xFF262628),
                surfaceContainerHighest = Color(0xFF333336),
                outline = Color(0xFF48484A),
                outlineVariant = Color(0xFF2C2C2E),
                inverseSurface = Color(0xFF262628),
                inverseOnSurface = Color(0xFFEBEBEB),
            )
            else -> lightColorScheme(
                primary = palette.primaryLight,
                onPrimary = contrastOnPrimary(palette.primaryLight),
                primaryContainer = palette.primaryLight.copy(alpha = 0.12f),
                onPrimaryContainer = palette.primaryLight,
                secondary = Color(0xFF6E6E73),
                onSecondary = Color.White,
                secondaryContainer = Color(0xFFF0F1F5),
                onSecondaryContainer = Color(0xFF1C1C1E),
                tertiary = palette.tertiaryLight,
                background = Color(0xFFF3F4F8),
                onBackground = Color(0xFF1C1C1E),
                surface = Color(0xFFF3F4F8),
                onSurface = Color(0xFF1C1C1E),
                onSurfaceVariant = Color(0xFF6E6E73),
                surfaceContainerLowest = Color(0xFFFFFFFF),
                surfaceContainerLow = Color(0xFFFFFFFF),
                surfaceContainer = Color(0xFFF2F3F7),
                surfaceContainerHigh = Color(0xFFEBECF2),
                surfaceContainerHighest = Color(0xFFE3E5EC),
                outline = Color(0xFFC7C7CC),
                outlineVariant = Color(0xFFE5E5EA),
                inverseSurface = Color(0xFFFFFFFF),
                inverseOnSurface = Color(0xFF1C1C1E),
            )
        }

        if (darkTheme && pureBlackDark) {
            scheme = scheme.copy(
                // OLED pure-black surface tokens: #000000 backdrop + #1A1A1A card + #262626 block + #333333 top
                background = Color.Black,
                surface = Color.Black,
                surfaceContainerLowest = Color.Black,
                surfaceContainerLow = Color(0xFF1A1A1A),
                surfaceContainer = Color(0xFF1A1A1A),
                surfaceContainerHigh = Color(0xFF262626),
                surfaceContainerHighest = Color(0xFF333333),
                inverseSurface = Color(0xFF222222),
                inverseOnSurface = Color(0xFFEBEBEB),
            )
        }
        scheme
    }

    val surfaces = remember(darkTheme, pureBlackDark) {
        if (darkTheme) {
            PrismSurfaces(
                isDark = true,
                page = if (pureBlackDark) Color.Black else Color(0xFF0A0A0B),
                card = if (pureBlackDark) Color(0xFF1A1A1A) else Color(0xFF1C1C1E),
                block = if (pureBlackDark) Color(0xFF262626) else Color(0xFF262628),
                inset = if (pureBlackDark) Color(0xFF333333) else Color(0xFF333336),
                glassFill = if (pureBlackDark) Color(0xE6222224) else Color(0xE6262628),
            )
        } else {
            PrismSurfaces(
                isDark = false,
                page = Color(0xFFF3F4F8),
                card = Color(0xFFFFFFFF),
                block = Color(0xFFF2F3F7),
                inset = Color(0xFFE9EBF0),
                glassFill = Color(0xB8FFFFFF),
            )
        }
    }

    CompositionLocalProvider(LocalPrismSurfaces provides surfaces) {
        MaterialTheme(
            colorScheme = colorScheme,
            typography = HacBoxTypography,
        ) {
            // Ensure Text/Icon outside Material Surface always inherits onSurface (prevents black text in dark mode)
            CompositionLocalProvider(LocalContentColor provides colorScheme.onSurface) {
                content()
            }
        }
    }
}
