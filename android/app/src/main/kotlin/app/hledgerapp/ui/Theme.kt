package app.hledgerapp.ui

import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp

/** The mockup's tokens: --bg, --s1..s3, --fg, --fg2, --ol, --p, --pc, turmeric --t for pending, --ok, --e. */
@Immutable
data class LedgerColors(
    val bg: Color, val s1: Color, val s2: Color, val s3: Color,
    val fg: Color, val fg2: Color, val outline: Color,
    val primary: Color, val onPrimary: Color, val primaryContainer: Color, val onPrimaryContainer: Color,
    val pending: Color, val pendingContainer: Color,
    val error: Color, val errorContainer: Color, val onErrorContainer: Color,
    val ok: Color, val okContainer: Color,
)

val LightLedger = LedgerColors(
    bg = Color(0xFFF6F7FB), s1 = Color(0xFFFFFFFF), s2 = Color(0xFFECEFF7), s3 = Color(0xFFDFE3EF),
    fg = Color(0xFF171B26), fg2 = Color(0xFF4A5061), outline = Color(0xFFC5CAD8),
    primary = Color(0xFF2F4EA0), onPrimary = Color(0xFFFFFFFF), primaryContainer = Color(0xFFDCE2FF), onPrimaryContainer = Color(0xFF0F2058),
    pending = Color(0xFF8A4F00), pendingContainer = Color(0xFFFFE0B8),
    error = Color(0xFFB3261E), errorContainer = Color(0xFFF9DEDC), onErrorContainer = Color(0xFF410E0B),
    ok = Color(0xFF1F6B4F), okContainer = Color(0xFFCDEFDF),
)

val DarkLedger = LedgerColors(
    bg = Color(0xFF101219), s1 = Color(0xFF181B24), s2 = Color(0xFF1F2330), s3 = Color(0xFF2A2F3D),
    fg = Color(0xFFE4E6EF), fg2 = Color(0xFFB5BACA), outline = Color(0xFF41475A),
    primary = Color(0xFFB4C3FF), onPrimary = Color(0xFF10286B), primaryContainer = Color(0xFF2B3F86), onPrimaryContainer = Color(0xFFDCE2FF),
    pending = Color(0xFFF3BC6E), pendingContainer = Color(0xFF5A3A0B),
    error = Color(0xFFF2B8B5), errorContainer = Color(0xFF8C1D18), onErrorContainer = Color(0xFFF9DEDC),
    ok = Color(0xFF8BD5B5), okContainer = Color(0xFF0F4A35),
)

/** Plus Jakarta Sans for text, JetBrains Mono for journal text and queries. The phone side loads the font files. */
@Immutable
data class AppFonts(val sans: FontFamily = FontFamily.SansSerif, val mono: FontFamily = FontFamily.Monospace)

val LocalLedgerColors = staticCompositionLocalOf { LightLedger }
val LocalFonts = staticCompositionLocalOf { AppFonts() }

/** The Material 3 colours for a palette; the home screen widgets use them too. */
fun scheme(c: LedgerColors, dark: Boolean): ColorScheme {
    val base = if (dark) darkColorScheme() else lightColorScheme()
    return base.copy(
        primary = c.primary, onPrimary = c.onPrimary,
        primaryContainer = c.primaryContainer, onPrimaryContainer = c.onPrimaryContainer,
        secondaryContainer = c.primaryContainer, onSecondaryContainer = c.onPrimaryContainer,
        background = c.bg, onBackground = c.fg,
        surface = c.bg, onSurface = c.fg, onSurfaceVariant = c.fg2,
        surfaceVariant = c.s2, surfaceContainerLowest = c.s1, surfaceContainerLow = c.s1,
        surfaceContainer = c.s2, surfaceContainerHigh = c.s2, surfaceContainerHighest = c.s3,
        outline = c.outline, outlineVariant = c.outline,
        error = c.error, errorContainer = c.errorContainer, onErrorContainer = c.onErrorContainer,
    )
}

private fun typography(f: AppFonts): Typography {
    val t = Typography()
    fun TextStyle.sans(w: FontWeight? = null) = copy(fontFamily = f.sans, fontWeight = w ?: fontWeight)
    return t.copy(
        displaySmall = t.displaySmall.sans(FontWeight.ExtraBold),
        headlineLarge = t.headlineLarge.sans(FontWeight.ExtraBold),
        headlineMedium = t.headlineMedium.sans(FontWeight.ExtraBold),
        headlineSmall = t.headlineSmall.sans(FontWeight.Bold),
        titleLarge = t.titleLarge.sans(FontWeight.Bold),
        titleMedium = t.titleMedium.sans(FontWeight.SemiBold),
        titleSmall = t.titleSmall.sans(FontWeight.SemiBold),
        bodyLarge = t.bodyLarge.sans(),
        bodyMedium = t.bodyMedium.sans(),
        bodySmall = t.bodySmall.sans(),
        labelLarge = t.labelLarge.sans(FontWeight.SemiBold),
        labelMedium = t.labelMedium.sans(FontWeight.SemiBold),
        labelSmall = t.labelSmall.sans(FontWeight.SemiBold),
    )
}

@Composable
fun LedgerTheme(dark: Boolean, fonts: AppFonts, strings: Strings, content: @Composable () -> Unit) {
    val c = if (dark) DarkLedger else LightLedger
    CompositionLocalProvider(LocalLedgerColors provides c, LocalFonts provides fonts, LocalStrings provides strings) {
        MaterialTheme(colorScheme = scheme(c, dark), typography = typography(fonts), content = content)
    }
}

object Ledger {
    val colors: LedgerColors @Composable get() = LocalLedgerColors.current
    val fonts: AppFonts @Composable get() = LocalFonts.current
    val strings: Strings @Composable get() = LocalStrings.current

    /** Numbers line up in columns: tabular figures. */
    val numberStyle: TextStyle
        @Composable get() { val f = fonts; return remember(f) { TextStyle(fontFamily = f.sans, fontFeatureSettings = "tnum", fontWeight = FontWeight.SemiBold) } }

    val monoStyle: TextStyle @Composable get() = TextStyle(fontFamily = fonts.mono, fontSize = 13.sp)
}
