package com.adamsbuilds.valflix.player

import androidx.media3.common.util.UnstableApi
import androidx.media3.extractor.mkv.MatroskaExtractor
import androidx.media3.extractor.text.SubtitleParser

/**
 * The frame rate an MKV says its video has. The player reads past it, so without this it's only known once the first
 * frames have been shown, and the TV changes its refresh rate with the film already playing.
 */
@UnstableApi
object FileRate {
    /** What the file that's opening says (0: it doesn't, or nothing the TV could be set to). */
    @Volatile var fps = 0f

    private val usual = floatArrayOf(24_000 / 1_001f, 24f, 25f, 30_000 / 1_001f, 30f, 50f, 60_000 / 1_001f, 60f)

    /** Frames a second from the time each is shown, in nanoseconds. Close isn't enough: 24 and 23.976 are 0.1% apart, and a rounded time would pick the wrong one. */
    fun of(frameNs: Long): Float {
        if (frameNs <= 0) return 0f
        val rate = 1e9 / frameNs
        return usual.minByOrNull { kotlin.math.abs(it - rate) }!!.takeIf { kotlin.math.abs(it - rate) / it < 0.0004 } ?: 0f
    }

    /** The player's own MKV reader, noting the first video track's frame rate as it goes by. */
    class Mkv(subtitles: SubtitleParser.Factory, flags: Int) : MatroskaExtractor(subtitles, flags) {
        private var video = false
        private var frameNs = 0L

        override fun startMasterElement(id: Int, contentPosition: Long, contentSize: Long) {
            if (id == TRACK) { video = false; frameNs = 0L }
            super.startMasterElement(id, contentPosition, contentSize)
        }

        override fun integerElement(id: Int, value: Long) {
            if (id == TRACK_TYPE) video = value == 1L
            if (id == FRAME_TIME) frameNs = value
            super.integerElement(id, value)
        }

        override fun endMasterElement(id: Int) {
            if (id == TRACK && video && fps == 0f) fps = of(frameNs)
            super.endMasterElement(id)
        }
    }

    private const val TRACK = 0xAE
    private const val TRACK_TYPE = 0x83
    private const val FRAME_TIME = 0x23E383
}
