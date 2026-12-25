package com.quarkmedia.player.ui.theme

import android.provider.Settings
import androidx.annotation.DrawableRes
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.union
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.quarkmedia.player.R

/**
 * Semantic color tokens ported from quark-media-source/src/App.vue (.screen / .screen.dark).
 */
@Immutable
data class QuarkPalette(
    val paper: Color,
    val card: Color,
    val ink: Color,
    val sub: Color,
    val brand: Color,
    val onBrand: Color,
    val alert: Color,
    val onAlert: Color,
    val well: Color,
    val tint: Color,
    val rule: Color,
    val rose: Color,
    val gold: Color,
    val isDark: Boolean
) {
    /** Subtle 0.5dp hairline separating posters from both light and dark surfaces. */
    val posterBorder: Color
        get() = if (isDark) Color.White.copy(alpha = 0.10f) else ink.copy(alpha = 0.08f)
}

/** Tabular numerals (`tnum`) prevent horizontal jitter on live timers, ratings, and counts. */
val TextStyle.tabular: TextStyle
    get() = copy(fontFeatureSettings = "tnum")

/** Honors system "Remove animations" (animator duration scale == 0). */
@Composable
fun rememberReducedMotion(): Boolean {
    val context = LocalContext.current
    return remember(context) {
        try {
            Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f
        } catch (_: Exception) {
            false
        }
    }
}

val LightQuarkPalette = QuarkPalette(
    paper = Color(0xFFF6F7FC),
    card = Color(0xFFFFFFFF),
    ink = Color(0xFF182342),
    sub = Color(0xFF56627B),
    brand = Color(0xFF294CBC),
    onBrand = Color(0xFFFFFFFF),
    alert = Color(0xFFB12748),
    onAlert = Color(0xFFFFFFFF),
    well = Color(0xFFEDF0F8),
    tint = Color(0xFFE5EBFF),
    rule = Color(0xFFDFE4EF),
    rose = Color(0xFFFF91AC),
    gold = Color(0xFF98500C),
    isDark = false
)

val DarkQuarkPalette = QuarkPalette(
    paper = Color(0xFF101525),
    card = Color(0xFF1A2238),
    ink = Color(0xFFF2F5FF),
    sub = Color(0xFFB3BFD9),
    brand = Color(0xFFABC3FF),
    onBrand = Color(0xFF101525),
    alert = Color(0xFFFF99AB),
    onAlert = Color(0xFF101525),
    well = Color(0xFF232E46),
    tint = Color(0xFF26385B),
    rule = Color(0xFF32405C),
    rose = Color(0xFFFF91AC),
    gold = Color(0xFFFFCE78),
    isDark = true
)

private val LightColorScheme = lightColorScheme(
    primary = LightQuarkPalette.brand,
    onPrimary = LightQuarkPalette.onBrand,
    primaryContainer = LightQuarkPalette.tint,
    onPrimaryContainer = LightQuarkPalette.ink,
    secondary = LightQuarkPalette.sub,
    onSecondary = LightQuarkPalette.onBrand,
    secondaryContainer = LightQuarkPalette.well,
    onSecondaryContainer = LightQuarkPalette.ink,
    tertiary = LightQuarkPalette.gold,
    onTertiary = Color.White,
    background = LightQuarkPalette.paper,
    onBackground = LightQuarkPalette.ink,
    surface = LightQuarkPalette.card,
    onSurface = LightQuarkPalette.ink,
    surfaceVariant = LightQuarkPalette.well,
    onSurfaceVariant = LightQuarkPalette.sub,
    surfaceContainerLowest = LightQuarkPalette.card,
    surfaceContainerLow = LightQuarkPalette.paper,
    surfaceContainer = LightQuarkPalette.well,
    surfaceContainerHigh = LightQuarkPalette.tint,
    outline = LightQuarkPalette.sub,
    outlineVariant = LightQuarkPalette.rule,
    error = LightQuarkPalette.alert,
    onError = LightQuarkPalette.onAlert,
    errorContainer = Color(0xFFFFE5EC),
    onErrorContainer = LightQuarkPalette.alert
)

private val DarkColorScheme = darkColorScheme(
    primary = DarkQuarkPalette.brand,
    onPrimary = DarkQuarkPalette.onBrand,
    primaryContainer = DarkQuarkPalette.tint,
    onPrimaryContainer = DarkQuarkPalette.ink,
    secondary = DarkQuarkPalette.sub,
    onSecondary = DarkQuarkPalette.onBrand,
    secondaryContainer = DarkQuarkPalette.well,
    onSecondaryContainer = DarkQuarkPalette.ink,
    tertiary = DarkQuarkPalette.gold,
    onTertiary = DarkQuarkPalette.paper,
    background = DarkQuarkPalette.paper,
    onBackground = DarkQuarkPalette.ink,
    surface = DarkQuarkPalette.card,
    onSurface = DarkQuarkPalette.ink,
    surfaceVariant = DarkQuarkPalette.well,
    onSurfaceVariant = DarkQuarkPalette.sub,
    surfaceContainerLowest = DarkQuarkPalette.paper,
    surfaceContainerLow = DarkQuarkPalette.card,
    surfaceContainer = DarkQuarkPalette.well,
    surfaceContainerHigh = DarkQuarkPalette.tint,
    outline = DarkQuarkPalette.sub,
    outlineVariant = DarkQuarkPalette.rule,
    error = DarkQuarkPalette.alert,
    onError = DarkQuarkPalette.onAlert,
    errorContainer = Color(0xFF4A1826),
    onErrorContainer = DarkQuarkPalette.alert
)

val QuarkTypography = Typography(
    headlineMedium = TextStyle(
        fontSize = 26.sp,
        lineHeight = 34.sp,
        fontWeight = FontWeight.Bold
    ),
    headlineSmall = TextStyle(
        fontSize = 22.sp,
        lineHeight = 30.sp,
        fontWeight = FontWeight.Bold
    ),
    titleLarge = TextStyle(
        fontSize = 20.sp,
        lineHeight = 28.sp,
        fontWeight = FontWeight.Bold
    ),
    titleMedium = TextStyle(
        fontSize = 16.sp,
        lineHeight = 22.sp,
        fontWeight = FontWeight.SemiBold
    ),
    titleSmall = TextStyle(
        fontSize = 14.sp,
        lineHeight = 20.sp,
        fontWeight = FontWeight.SemiBold
    ),
    bodyLarge = TextStyle(
        fontSize = 16.sp,
        lineHeight = 24.sp,
        fontWeight = FontWeight.Normal
    ),
    bodyMedium = TextStyle(
        fontSize = 14.sp,
        lineHeight = 21.sp,
        fontWeight = FontWeight.Normal
    ),
    bodySmall = TextStyle(
        fontSize = 12.sp,
        lineHeight = 18.sp,
        fontWeight = FontWeight.Normal
    ),
    labelLarge = TextStyle(
        fontSize = 15.sp,
        lineHeight = 20.sp,
        fontWeight = FontWeight.SemiBold
    ),
    labelMedium = TextStyle(
        fontSize = 13.sp,
        lineHeight = 18.sp,
        fontWeight = FontWeight.Medium
    ),
    labelSmall = TextStyle(
        fontSize = 11.sp,
        lineHeight = 16.sp,
        fontWeight = FontWeight.Medium
    )
)

object QuarkSpacing {
    val MinTouchTarget: Dp = 48.dp
    val PrimaryButtonHeight: Dp = 52.dp
    val ScreenHorizontalCompact: Dp = 16.dp
    val ScreenHorizontalMedium: Dp = 24.dp
    val ScreenHorizontalExpanded: Dp = 32.dp
    val CardRadius: Dp = 16.dp
    val SheetRadius: Dp = 26.dp

    /** Mirrors App.vue `--pad: clamp(16px, 5vw, 32px)`. */
    fun horizontalPadding(screenWidth: Dp): Dp =
        (screenWidth * 0.05f).coerceIn(ScreenHorizontalCompact, ScreenHorizontalExpanded)
}

/**
 * Shared edge-to-edge WindowInsets contract so Scaffold and screen content never consume
 * the same system bar insets twice and never hardcode status/navigation bar heights.
 */
object QuarkInsets {
    val Zero: WindowInsets = WindowInsets(0, 0, 0, 0)

    val TopBar: WindowInsets
        @Composable get() = WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal)

    val BottomBar: WindowInsets
        @Composable get() = WindowInsets.safeDrawing.only(WindowInsetsSides.Bottom + WindowInsetsSides.Horizontal)

    val HorizontalSafe: WindowInsets
        @Composable get() = WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal)

    val SafeDrawing: WindowInsets
        @Composable get() = WindowInsets.safeDrawing

    /** Left NavigationRail consumes Top + Bottom + Start system bars & cutouts, unaffected by IME. */
    val Rail: WindowInsets
        @Composable get() = WindowInsets.systemBars.union(WindowInsets.displayCutout)
            .only(WindowInsetsSides.Top + WindowInsetsSides.Bottom + WindowInsetsSides.Start)

    /** Main content beside NavigationRail consumes Top + Bottom + End; screens add imePadding where needed. */
    val RailContent: WindowInsets
        @Composable get() = WindowInsets.systemBars.union(WindowInsets.displayCutout)
            .only(WindowInsetsSides.Top + WindowInsetsSides.Bottom + WindowInsetsSides.End)
}

/** Kino double-slash ticket accent shared by the tablet NavigationRail and library headers. */
@Composable
fun KinoBrandMark(modifier: Modifier = Modifier) {
    val palette = QuarkTheme.palette
    Canvas(modifier) {
        val stroke = (size.minDimension * 0.24f).coerceAtLeast(3.dp.toPx())
        drawLine(
            color = palette.rose,
            start = Offset(size.width * 0.14f, size.height),
            end = Offset(size.width * 0.45f, 0f),
            strokeWidth = stroke,
            cap = StrokeCap.Round
        )
        drawLine(
            color = palette.brand,
            start = Offset(size.width * 0.55f, size.height),
            end = Offset(size.width * 0.86f, 0f),
            strokeWidth = stroke,
            cap = StrokeCap.Round
        )
    }
}

/**
 * Six local fallback posters used solely when TMDB artwork is absent or fails to load.
 * Never represents a TMDB match hit.
 */
object FallbackPosters {
    @DrawableRes
    val all: List<Int> = listOf(
        R.drawable.poster_0,
        R.drawable.poster_1,
        R.drawable.poster_2,
        R.drawable.poster_3,
        R.drawable.poster_4,
        R.drawable.poster_5
    )

    @DrawableRes
    fun forFid(fid: String): Int = all[Math.floorMod(fid.hashCode(), all.size)]
}

val LocalQuarkPalette = staticCompositionLocalOf { LightQuarkPalette }

object QuarkTheme {
    val palette: QuarkPalette
        @Composable
        @ReadOnlyComposable
        get() = LocalQuarkPalette.current
}

@Composable
fun QuarkTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    content: @Composable () -> Unit
) {
    val palette = if (darkTheme) DarkQuarkPalette else LightQuarkPalette
    val colorScheme = if (darkTheme) DarkColorScheme else LightColorScheme
    CompositionLocalProvider(LocalQuarkPalette provides palette) {
        MaterialTheme(
            colorScheme = colorScheme,
            typography = QuarkTypography,
            content = content
        )
    }
}
