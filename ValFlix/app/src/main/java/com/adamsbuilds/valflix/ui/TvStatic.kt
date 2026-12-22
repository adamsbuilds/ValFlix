package com.adamsbuilds.valflix.ui

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import kotlinx.coroutines.delay

/**
 * Old-TV static, shown while autoplay finds and starts a file (Settings › Playback › Static while
 * loading): grey snow, scanlines, a bright band rolling down and dark CRT corners. The snow is a few
 * small frames made once and stretched without smoothing, so it costs one picture per frame to draw.
 * With animations turned off on the device it stays still.
 */
@Composable
fun TvStatic(modifier: Modifier = Modifier) {
    val frames = remember { StaticFrames.get() }
    val context = LocalContext.current
    val still = remember {
        runCatching {
            android.provider.Settings.Global.getFloat(context.contentResolver, android.provider.Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f
        }.getOrDefault(false)
    }
    var tick by remember { mutableIntStateOf(0) }
    LaunchedEffect(still) {
        if (still) return@LaunchedEffect
        while (true) { delay(45); tick++ }
    }
    val roll by rememberInfiniteTransition(label = "static roll").animateFloat(
        initialValue = -0.2f, targetValue = 1.1f,
        animationSpec = infiniteRepeatable(tween(3200, easing = LinearEasing)), label = "static roll",
    )
    Canvas(modifier.fillMaxSize()) {
        val w = size.width
        val h = size.height
        drawRect(Color(0xFF161618))
        val img = frames[tick % frames.size]
        drawImage(
            img, srcOffset = IntOffset.Zero, srcSize = IntSize(img.width, img.height),
            dstOffset = IntOffset.Zero, dstSize = IntSize(w.toInt() + 1, h.toInt() + 1),
            alpha = if (!still && tick % 5 == 2) 0.86f else 1f, filterQuality = FilterQuality.None,
        )
        // Scanlines: a dark line every few pixels.
        val step = (h / 180f).coerceAtLeast(3f)
        var y = step * 0.6f
        while (y < h) {
            drawRect(Color.Black.copy(alpha = 0.28f), topLeft = Offset(0f, y), size = Size(w, step * 0.4f))
            y += step
        }
        // The bright band rolling down.
        val band = h / 6f
        val top = (if (still) 0.4f else roll) * h
        drawRect(
            Brush.verticalGradient(
                0f to Color.Transparent, 0.5f to Color.White.copy(alpha = 0.14f), 1f to Color.Transparent,
                startY = top, endY = top + band,
            ),
            topLeft = Offset(0f, top), size = Size(w, band),
        )
        // Dark corners, like the curve of an old tube.
        drawRect(
            Brush.radialGradient(
                0.55f to Color.Transparent, 1f to Color.Black.copy(alpha = 0.85f),
                center = Offset(w / 2f, h / 2f), radius = maxOf(w, h) * 0.62f,
            ),
        )
    }
}

private object StaticFrames {
    @Volatile private var frames: List<ImageBitmap>? = null

    fun get(): List<ImageBitmap> = frames ?: make().also { frames = it }

    /** Eight frames of random grey dots, contrast raised so it reads as snow rather than a grey haze. */
    private fun make(): List<ImageBitmap> {
        val w = 384
        val h = 216
        val rnd = java.util.Random()
        return List(8) {
            val px = IntArray(w * h) {
                val v = ((rnd.nextFloat() * 2.4f - 0.55f).coerceIn(0f, 1f) * 235f).toInt()
                (0xFF shl 24) or (v shl 16) or (v shl 8) or v
            }
            android.graphics.Bitmap.createBitmap(px, w, h, android.graphics.Bitmap.Config.ARGB_8888).asImageBitmap()
        }
    }
}
