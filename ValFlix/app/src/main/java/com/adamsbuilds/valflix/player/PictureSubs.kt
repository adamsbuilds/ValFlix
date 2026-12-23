package com.adamsbuilds.valflix.player

import android.graphics.Bitmap
import androidx.annotation.OptIn
import androidx.media3.common.text.Cue
import androidx.media3.common.util.UnstableApi

/**
 * The subtitle text size for subtitles that are pictures (Blu-ray, DVD, broadcast): there's no text to
 * resize, so the picture itself is drawn bigger or smaller. Only the ones in the lower part of the screen:
 * a translated sign higher up belongs over its spot.
 */
@OptIn(UnstableApi::class)
object PictureSubs {
    /** Part of the screen (or of a picture), as fractions of its width and height. */
    data class Box(val left: Float, val top: Float, val width: Float, val height: Float) {
        val bottom get() = top + height
        val centerX get() = left + width / 2
        val centerY get() = top + height / 2
    }

    /** Furthest a line may reach: this much of the screen wide and tall, and this far from the sides. */
    private const val MAX_WIDTH = 0.96f
    private const val MAX_HEIGHT = 0.5f
    private const val SIDE = 0.02f
    /** Lines centred above this (from the top) are signs or notes, left as they are. */
    private const val LOWER_PART = 0.6f

    /**
     * Where the picture goes at [scale]: [picture] is the whole of it on the screen, [ink] the part of it
     * that isn't see-through (fractions of the picture). The line keeps its middle and its bottom edge, so it
     * grows upwards; a wide one stops at the sides of the screen (a picture can't wrap). Null: leave it.
     */
    fun place(picture: Box, ink: Box, scale: Float): Box? {
        val line = Box(picture.left + ink.left * picture.width, picture.top + ink.top * picture.height, ink.width * picture.width, ink.height * picture.height)
        if (scale == 1f || line.width <= 0f || line.height <= 0f || line.centerY < LOWER_PART) return null
        val s = if (scale < 1f) scale else minOf(scale, MAX_WIDTH / line.width, MAX_HEIGHT / line.height).coerceAtLeast(1f)
        if (s == 1f) return null
        val width = line.width * s
        val half = width / 2
        val middle = if (width >= 1f - 2 * SIDE) 0.5f else line.centerX.coerceIn(SIDE + half, 1f - SIDE - half)
        val left = middle - half
        val top = line.bottom - line.height * s
        return Box(left - ink.left * picture.width * s, top - ink.top * picture.height * s, picture.width * s, picture.height * s)
    }

    /** [cues] with the picture ones at [scale]. [aspect]: the subtitle area's width over its height. */
    fun scaled(cues: List<Cue>, scale: Float, aspect: Float): List<Cue> = if (scale == 1f) cues else cues.map { cue ->
        val bitmap = cue.bitmap ?: return@map cue
        if (cue.position == Cue.DIMEN_UNSET || cue.line == Cue.DIMEN_UNSET || cue.size == Cue.DIMEN_UNSET || bitmap.width <= 0) return@map cue
        val height = if (cue.bitmapHeight != Cue.DIMEN_UNSET) cue.bitmapHeight else cue.size * aspect * bitmap.height / bitmap.width
        val left = when (cue.positionAnchor) { Cue.ANCHOR_TYPE_END -> cue.position - cue.size; Cue.ANCHOR_TYPE_MIDDLE -> cue.position - cue.size / 2; else -> cue.position }
        val top = when (cue.lineAnchor) { Cue.ANCHOR_TYPE_END -> cue.line - height; Cue.ANCHOR_TYPE_MIDDLE -> cue.line - height / 2; else -> cue.line }
        val to = place(Box(left, top, cue.size, height), inkOf(bitmap), scale) ?: return@map cue
        cue.buildUpon()
            .setPosition(to.left).setPositionAnchor(Cue.ANCHOR_TYPE_START)
            .setLine(to.top, Cue.LINE_TYPE_FRACTION).setLineAnchor(Cue.ANCHOR_TYPE_START)
            .setSize(to.width).setBitmapHeight(to.height)
            .build()
    }

    /** The last picture measured (the same one comes again when the size changes). */
    private var measured: Pair<java.lang.ref.WeakReference<Bitmap>, Box>? = null

    /** The part of the picture with something drawn on it: many have wide see-through margins. */
    private fun inkOf(b: Bitmap): Box {
        measured?.let { (ref, box) -> if (ref.get() === b) return box }
        val box = runCatching {
            val px = IntArray(b.width * b.height)
            b.getPixels(px, 0, b.width, 0, 0, b.width, b.height)
            ink(px, b.width, b.height)
        }.getOrDefault(Box(0f, 0f, 1f, 1f))
        measured = java.lang.ref.WeakReference(b) to box
        return box
    }

    /** As [inkOf], from the pixels. The whole picture when nothing is drawn. */
    fun ink(px: IntArray, w: Int, h: Int): Box {
        fun drawn(x: Int, y: Int) = (px[y * w + x] ushr 24) > 16
        val top = (0 until h).firstOrNull { y -> (0 until w).any { x -> drawn(x, y) } } ?: return Box(0f, 0f, 1f, 1f)
        val bottom = (h - 1 downTo top).first { y -> (0 until w).any { x -> drawn(x, y) } }
        val left = (0 until w).first { x -> (top..bottom).any { y -> drawn(x, y) } }
        val right = (w - 1 downTo left).first { x -> (top..bottom).any { y -> drawn(x, y) } }
        return Box(left.toFloat() / w, top.toFloat() / h, (right - left + 1).toFloat() / w, (bottom - top + 1).toFloat() / h)
    }
}
