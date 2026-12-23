package com.adamsbuilds.valflix.ui

import android.app.UiModeManager
import android.content.Context
import android.content.res.Configuration
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.statusBars
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import com.adamsbuilds.valflix.ValFlixApp

object VF {
    val Bg = Color(0xFF0B0B0F)
    val Text = Color(0xFFF5F5F7)
    val TextDim = Color(0xC7F5F5F7)
    val TextFaint = Color(0x80F5F5F7)
    val Glass = Color(0x1FFFFFFF)
    val GlassStrong = Color(0x38FFFFFF)
    val GlassBorder = Color(0x26FFFFFF)
    val Accent = Color(0xFF64D2FF)
    val Cached = Color(0xFF30D158)
    val Warn = Color(0xFFFF9F0A)
    val Card = Color(0xFF1E1E26)
}

/**
 * Every size on screen comes from here, worked out from the real screen size so the UI
 * fits inside the TV-safe area (Android TV's 48dp side / 27dp top-bottom overscan margins).
 */
data class Layout(
    val isTv: Boolean,
    val isPhone: Boolean,
    val screenW: Dp,
    val screenH: Dp,
    /** side margin */
    val edge: Dp,
    /** top/bottom margin */
    val safeV: Dp,
    val gap: Dp,
    val cardWidth: Dp,
    val posterWidth: Dp,
    val episodeWidth: Dp,
    val castSize: Dp,
    val posters: Boolean,
    // type scale
    val heroTitle: TextUnit,
    val body: TextUnit,
    val meta: TextUnit,
    val rowTitle: TextUnit,
    val cardTitle: TextUnit,
    val small: TextUnit,
    val button: TextUnit,
    val tab: TextUnit,
    val pageTitle: TextUnit,
    /** Height of the phone's status bar (0 on TVs); page tops sit below it. */
    val topInset: Dp = 0.dp,
    /** Titles under poster cards (Settings › Appearance; on unless hidden there). */
    val posterTitles: Boolean = true,
)

val LocalLayout = staticCompositionLocalOf { computeLayout(960, 540, tv = true, cardSize = 0, posters = false) }

fun computeLayout(widthDp: Int, heightDp: Int, tv: Boolean, cardSize: Int, posters: Boolean): Layout {
    // Rows that stay landscape among posters (Continue Watching): the size landscape cards have for the same
    // Small/Large setting. Large posters are size 1 and large landscape is size 2, so they came out a size too small.
    val wideSize = if (posters) cardSize + 1 else cardSize
    val w = widthDp.toFloat()
    val h = heightDp.toFloat()
    val phone = !tv && w < 600f
    if (phone) {
        val edge = 16f
        val gap = 10f
        val cards = when (cardSize) { 0 -> 2.6f; 1 -> 2.2f; else -> 1.6f }
        val wideCards = when (wideSize) { 0 -> 2.6f; 1 -> 2.2f; else -> 1.6f }
        val posterCount = cards + 0.9f
        return Layout(
            isTv = false, isPhone = true, screenW = w.dp, screenH = h.dp,
            edge = edge.dp, safeV = 12.dp, gap = gap.dp,
            cardWidth = ((w - edge - gap * wideCards.toInt()) / wideCards).dp,
            posterWidth = ((w - edge - gap * posterCount.toInt()) / posterCount).dp,
            episodeWidth = ((w - edge - gap) / 1.6f).dp,
            castSize = 64.dp, posters = posters,
            heroTitle = 24.sp, body = 13.sp, meta = 12.sp, rowTitle = 15.sp, cardTitle = 12.sp,
            small = 11.sp, button = 14.sp, tab = 13.sp, pageTitle = 22.sp,
        )
    }
    // Large screens: everything is designed at 960dp wide and scaled from there.
    val s = (w / 960f).coerceIn(0.85f, 1.6f)
    val edge = 48f * s
    val gap = 16f * s
    val cards = when (cardSize) { 0 -> 6.3f; 1 -> 5.3f; else -> 4.3f }
    val wideCards = when (wideSize) { 0 -> 6.3f; 1 -> 5.3f; else -> 4.3f }
    val posterCount = cards + 1.6f
    return Layout(
        isTv = tv, isPhone = false, screenW = w.dp, screenH = h.dp,
        edge = edge.dp, safeV = (27f * s).dp, gap = gap.dp,
        cardWidth = ((w - edge - gap * wideCards.toInt()) / wideCards).dp,
        posterWidth = ((w - edge - gap * posterCount.toInt()) / posterCount).dp,
        episodeWidth = ((w - edge - gap * 4) / 4.4f).dp,
        castSize = (64f * s).dp, posters = posters,
        heroTitle = (30f * s).sp, body = (13.5f * s).sp, meta = (12.5f * s).sp, rowTitle = (15f * s).sp,
        cardTitle = (12f * s).sp, small = (11f * s).sp, button = (14f * s).sp, tab = (13.5f * s).sp,
        pageTitle = (26f * s).sp,
    )
}

/** Whether the device itself says it's a TV (Android TV OS, or TV mode). */
fun isTelevision(context: Context): Boolean {
    val ui = context.getSystemService(Context.UI_MODE_SERVICE) as? UiModeManager
    return ui?.currentModeType == Configuration.UI_MODE_TYPE_TELEVISION ||
        context.packageManager.hasSystemFeature("android.software.leanback")
}

/** The TV (remote) layout or not, after Settings › Visual Style (Auto goes by [isTelevision]). */
fun usesTvLayout(context: Context, style: String?): Boolean = when (style) {
    "tv" -> true
    "touch" -> false
    else -> isTelevision(context)
}

/** [forceTv] lets screenshot tests render the TV layout off-device. */
@Composable
fun ValFlixTheme(forceTv: Boolean? = null, content: @Composable () -> Unit) {
    val context = LocalContext.current
    val config = LocalConfiguration.current
    val prefs = (context.applicationContext as? ValFlixApp)?.graph?.prefs
    val deviceTv = remember { isTelevision(context) }
    val tv = forceTv ?: when (prefs?.visualStyle) { "tv" -> true; "touch" -> false; else -> deviceTv }
    val posters = prefs?.bool("ui.posters", false) ?: false
    // Two sizes per style: posters Small/Large = the old Small/Medium, landscape = the old Medium/Large.
    val big = prefs?.cardBig ?: false
    val cardSize = if (posters) (if (big) 1 else 0) else (if (big) 2 else 1)
    val statusBar = WindowInsets.statusBars.asPaddingValues().calculateTopPadding()
    val layout = computeLayout(config.screenWidthDp, config.screenHeightDp, tv, cardSize, posters)
        .copy(topInset = statusBar, posterTitles = !(prefs?.posterTitlesHidden ?: false))
    MaterialTheme(
        colorScheme = darkColorScheme(
            primary = Color.White,
            onPrimary = Color.Black,
            secondary = VF.Accent,
            background = VF.Bg,
            surface = Color(0xFF1C1C22),
            onSurface = VF.Text,
            onBackground = VF.Text,
        )
    ) {
        // Line height follows the font size (Material's default 24sp made small text look double-spaced).
        CompositionLocalProvider(
            LocalLayout provides layout,
            androidx.compose.material3.LocalTextStyle provides androidx.compose.ui.text.TextStyle(lineHeight = 1.3.em),
            content = content,
        )
    }
}
