package ca.taibo.mediaplayer.ui.design

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.LocalIndication
import androidx.compose.material3.LocalRippleConfiguration
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import ca.taibo.mediaplayer.ui.design.resources.Res
import ca.taibo.mediaplayer.ui.design.resources.inter
import ca.taibo.mediaplayer.ui.design.resources.space_grotesk
import org.jetbrains.compose.resources.Font

enum class ThemeMode { System, Light, Dark }

/** Colour tokens. Components read these, never raw hex values. */
@Immutable
data class AppColors(
    val isDark: Boolean,
    val bg: Color,
    val surface: Color,
    val surface2: Color,
    val line: Color,
    val text: Color,
    val muted: Color,
    val skeleton: Color,
    /** The accent as text: full strength on dark, darkened on light so it stays readable. */
    val accentInk: Color,
) {
    val accent get() = Accent
    val onAccent get() = OnAccent
}

val Accent = Color(0xFFF5A623)
val OnAccent = Color(0xFF1A1206)

val DarkColors = AppColors(
    isDark = true,
    bg = Color(0xFF111317),
    surface = Color(0xFF1B1F25),
    surface2 = Color(0xFF252A32),
    line = Color(0xFF2E343D),
    text = Color(0xFFF3F0EA),
    muted = Color(0xFFA4ABB6),
    skeleton = Color(0xFF21262D),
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
    skeleton = Color(0xFFE9E4DA),
    accentInk = Color(0xFF875B13),
)

/** Type scale: Space Grotesk for headings, Inter for everything else. */
@Immutable
data class AppType(
    val display: TextStyle,
    val section: TextStyle,
    val title: TextStyle,
    val body: TextStyle,
    val label: TextStyle,
    val caption: TextStyle,
)

/** Spacing steps, so screens line up on one 4 dp grid. */
object Space {
    val xs = 4.dp
    val s = 8.dp
    val m = 12.dp
    val l = 16.dp
    val xl = 24.dp
    val xxl = 32.dp

    /** Horizontal padding of screen content and shelves: wider on tablets and desktop windows. */
    val screen: Dp
        @Composable @ReadOnlyComposable get() = LocalWindowClass.current.gutter
}

private val LocalColors = staticCompositionLocalOf { DarkColors }
private val LocalType = staticCompositionLocalOf<AppType> { error("Wrap content in AppTheme") }

object AppTheme {
    val colors: AppColors @Composable get() = LocalColors.current
    val type: AppType @Composable get() = LocalType.current
    val window: WindowClass @Composable get() = LocalWindowClass.current
}

@Composable
fun isDark(mode: ThemeMode) = when (mode) {
    ThemeMode.System -> isSystemInDarkTheme()
    ThemeMode.Light -> false
    ThemeMode.Dark -> true
}

@Composable
fun AppTheme(mode: ThemeMode = ThemeMode.System, content: @Composable () -> Unit) {
    val dark = isDark(mode)
    val colors = if (dark) DarkColors else LightColors
    val inter = FontFamily(
        Font(Res.font.inter, FontWeight.Normal),
        Font(Res.font.inter, FontWeight.Medium),
        Font(Res.font.inter, FontWeight.SemiBold),
    )
    val grotesk = FontFamily(
        Font(Res.font.space_grotesk, FontWeight.SemiBold),
        Font(Res.font.space_grotesk, FontWeight.Bold),
    )
    fun i(size: Int, weight: FontWeight) = TextStyle(fontFamily = inter, fontSize = size.sp, fontWeight = weight)
    fun g(size: Int, weight: FontWeight) = TextStyle(fontFamily = grotesk, fontSize = size.sp, fontWeight = weight)
    val type = AppType(
        display = g(28, FontWeight.Bold).copy(letterSpacing = (-0.5).sp),
        section = g(20, FontWeight.SemiBold),
        title = i(15, FontWeight.SemiBold),
        body = i(15, FontWeight.Normal),
        label = i(13, FontWeight.Medium),
        caption = i(12, FontWeight.Normal),
    )
    val base = if (dark) darkColorScheme() else lightColorScheme()
    val scheme = base.copy(
        primary = colors.accent,
        onPrimary = colors.onAccent,
        secondary = colors.accentInk,
        secondaryContainer = colors.surface2,
        onSecondaryContainer = colors.text,
        background = colors.bg,
        onBackground = colors.text,
        surface = colors.bg,
        onSurface = colors.text,
        surfaceVariant = colors.surface2,
        onSurfaceVariant = colors.muted,
        surfaceContainerLow = colors.surface,
        surfaceContainer = colors.surface,
        surfaceContainerHigh = colors.surface2,
        outline = colors.line,
        outlineVariant = colors.line,
    )
    val typography = Typography(
        headlineSmall = type.display,
        titleLarge = type.section,
        titleMedium = type.title,
        bodyLarge = type.body,
        bodyMedium = type.label,
        bodySmall = type.caption,
        labelLarge = type.label,
        labelMedium = type.caption,
    )
    CompositionLocalProvider(LocalColors provides colors, LocalType provides type) {
        MaterialTheme(colorScheme = scheme, typography = typography) {
            // After MaterialTheme, which sets its own plain ripple.
            CompositionLocalProvider(
                LocalIndication provides FocusRingIndication(colors.accent),
                LocalRippleConfiguration provides StrongFocusRipple,
                content = content,
            )
        }
    }
}
