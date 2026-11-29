package ca.taibo.mediaplayer.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import ca.taibo.mediaplayer.app.ThemeMode
import ca.taibo.mediaplayer.ui.resources.Res
import ca.taibo.mediaplayer.ui.resources.inter
import ca.taibo.mediaplayer.ui.resources.space_grotesk
import org.jetbrains.compose.resources.Font

/** The design's colour tokens. Components read these, never raw hex values. */
@Immutable
data class AppColors(
    val isDark: Boolean,
    val bg: Color,
    val surface: Color,
    val surface2: Color,
    val line: Color,
    val text: Color,
    val muted: Color,
    val soft: Color,
    val navLine: Color,
    val miniTrack: Color,
    val hint: Color,
    val knob: Color,
    val off: Color,
    val warnBg: Color,
    val warnLine: Color,
    val warnText: Color,
    val field: Color,
    val onField: Color,
    val fieldHint: Color,
    val npBg: Color,
    val npCard: Color,
    val npLine: Color,
    val npMuted: Color,
    val npSoft: Color,
    val track: Color,
    val buffer: Color,
    /** Accent used as text: the accent on dark, 55% darker on light so it stays readable. */
    val accentInk: Color,
) {
    val accent get() = Accent
    val onAccent get() = OnAccent
}

val Accent = Color(0xFFF5A623)
val OnAccent = Color(0xFF1A1206)
val PhoneBadge = Color(0xFF5CC8B8)
val OnPhoneBadge = Color(0xFF0C1F1C)
val WebBadge = Color(0xFF7AA7FF)
val OnWebBadge = Color(0xFF0E1A33)

val DarkColors = AppColors(
    isDark = true,
    bg = Color(0xFF111317),
    surface = Color(0xFF1B1F25),
    surface2 = Color(0xFF252A32),
    line = Color(0xFF2E343D),
    text = Color(0xFFF3F0EA),
    muted = Color(0xFFA4ABB6),
    soft = Color(0xFFC9CED6),
    navLine = Color(0xFF23272E),
    miniTrack = Color(0xFF3A414B),
    hint = Color(0xFF8B929C),
    knob = Color(0xFFF3F0EA),
    off = Color(0xFF3A414B),
    warnBg = Color(0xFF2A2416),
    warnLine = Color(0xFF5A4A1E),
    warnText = Color(0xFFD6CFC0),
    field = Color(0xFFF3F0EA),
    onField = Color(0xFF111317),
    fieldHint = Color(0xFF5B616B),
    npBg = Color(0xFF16202B),
    npCard = Color(0xFF1E2A37),
    npLine = Color(0xFF3A4757),
    npMuted = Color(0xFFA4ABB6),
    npSoft = Color(0xFFC9CED6),
    track = Color(0xFF33404E),
    buffer = Color(0xFF56687C),
    accentInk = Accent,
)

val LightColors = AppColors(
    isDark = false,
    bg = Color(0xFFFAF8F4),
    surface = Color(0xFFF0ECE4),
    surface2 = Color(0xFFE7E2D8),
    line = Color(0xFFD3CCBF),
    text = Color(0xFF17191D),
    muted = Color(0xFF5B616B),
    soft = Color(0xFF3A3F47),
    navLine = Color(0xFFE2DCD1),
    miniTrack = Color(0xFFCFC8BB),
    hint = Color(0xFF6B717A),
    knob = Color(0xFFFFFFFF),
    off = Color(0xFFB9B2A5),
    warnBg = Color(0xFFFFF4DE),
    warnLine = Color(0xFFE5C27A),
    warnText = Color(0xFF4A3A14),
    field = Color(0xFFFFFFFF),
    onField = Color(0xFF17191D),
    fieldHint = Color(0xFF5B616B),
    npBg = Color(0xFFEAF0F5),
    npCard = Color(0xFFDCE4EC),
    npLine = Color(0xFFAEB9C5),
    npMuted = Color(0xFF4F5761),
    npSoft = Color(0xFF343A42),
    track = Color(0xFFC5CED8),
    buffer = Color(0xFF8E9BAA),
    accentInk = darken(Accent, 0.55f),
)

private fun darken(c: Color, f: Float) = Color(c.red * f, c.green * f, c.blue * f, c.alpha)

/** The design's type scale: Space Grotesk headings, Inter for everything else. */
@Immutable
data class AppType(
    val display: TextStyle,
    val playerTitle: TextStyle,
    val section: TextStyle,
    val heading: TextStyle,
    val body: TextStyle,
    val label: TextStyle,
    val small: TextStyle,
    val caption: TextStyle,
    val overline: TextStyle,
    val badge: TextStyle,
)

private val LocalColors = staticCompositionLocalOf { DarkColors }
private val LocalType = staticCompositionLocalOf<AppType> { error("No AppTheme") }

object AppTheme {
    val colors: AppColors @Composable get() = LocalColors.current
    val type: AppType @Composable get() = LocalType.current
}

@Composable
fun isDark(mode: ThemeMode) = when (mode) {
    ThemeMode.System -> isSystemInDarkTheme()
    ThemeMode.Light -> false
    ThemeMode.Dark -> true
}

@Composable
fun AppTheme(dark: Boolean, content: @Composable () -> Unit) {
    val colors = if (dark) DarkColors else LightColors
    val inter = FontFamily(
        Font(Res.font.inter, FontWeight.Normal),
        Font(Res.font.inter, FontWeight.Medium),
        Font(Res.font.inter, FontWeight.SemiBold),
    )
    val grotesk = FontFamily(
        Font(Res.font.space_grotesk, FontWeight.Medium),
        Font(Res.font.space_grotesk, FontWeight.SemiBold),
        Font(Res.font.space_grotesk, FontWeight.Bold),
    )
    fun i(size: Int, weight: FontWeight, color: Color = Color.Unspecified) =
        TextStyle(fontFamily = inter, fontSize = size.sp, fontWeight = weight, color = color)
    fun g(size: Int, weight: FontWeight) = TextStyle(fontFamily = grotesk, fontSize = size.sp, fontWeight = weight)
    val type = AppType(
        display = g(28, FontWeight.Bold).copy(letterSpacing = (-0.5).sp),
        playerTitle = g(26, FontWeight.Bold).copy(letterSpacing = (-0.3).sp),
        section = g(20, FontWeight.SemiBold),
        heading = g(18, FontWeight.SemiBold),
        body = i(15, FontWeight.Medium),
        label = i(14, FontWeight.SemiBold),
        small = i(13, FontWeight.Normal),
        caption = i(12, FontWeight.Normal),
        overline = i(12, FontWeight.SemiBold).copy(letterSpacing = 0.8.sp),
        badge = i(10, FontWeight.SemiBold).copy(letterSpacing = 0.4.sp),
    )
    val material = if (dark) darkColorScheme() else lightColorScheme()
    val scheme = material.copy(
        primary = colors.accent,
        onPrimary = colors.onAccent,
        primaryContainer = colors.accent,
        onPrimaryContainer = colors.onAccent,
        secondary = colors.accentInk,
        secondaryContainer = colors.surface2,
        onSecondaryContainer = colors.text,
        background = colors.bg,
        onBackground = colors.text,
        surface = colors.bg,
        onSurface = colors.text,
        surfaceVariant = colors.surface2,
        onSurfaceVariant = colors.muted,
        surfaceContainerLowest = colors.bg,
        surfaceContainerLow = colors.surface,
        surfaceContainer = colors.surface,
        surfaceContainerHigh = colors.surface2,
        surfaceContainerHighest = colors.surface2,
        outline = colors.line,
        outlineVariant = colors.line,
        inverseSurface = colors.text,
        inverseOnSurface = colors.bg,
    )
    val typography = Typography(
        headlineSmall = type.display,
        titleLarge = type.section,
        titleMedium = type.body,
        titleSmall = type.label,
        bodyLarge = i(15, FontWeight.Normal),
        bodyMedium = type.small,
        bodySmall = type.caption,
        labelLarge = type.label,
        labelMedium = i(12, FontWeight.Medium),
        labelSmall = i(11, FontWeight.Medium),
    )
    CompositionLocalProvider(LocalColors provides colors, LocalType provides type) {
        MaterialTheme(colorScheme = scheme, typography = typography, content = content)
    }
}
