package com.adamsbuilds.valflix.player

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import com.adamsbuilds.valflix.core.AppLog

/**
 * When TrueHD was turned down: which ways of opening it this device and what's connected do take. Each is
 * opened for a moment and let go of, with nothing played. Once per run of the app.
 */
object TrueHdCheck {
    private class Way(val name: String, val encoding: Int, val rate: Int, val bytes: Int)

    @Volatile private var done = false
    /** What the check found: packed by ValFlix opens, and one of the small ones does (null: not checked). */
    @Volatile var packedOpens: Boolean? = null
        private set
    @Volatile var smallOpens: Boolean? = null
        private set
    val due: Boolean get() = !done && android.os.Build.VERSION.SDK_INT >= 29

    /** Takes around a second: not on the main thread. */
    fun run() {
        if (!due) return
        done = true
        if (android.os.Build.VERSION.SDK_INT < 29) return
        val ways = listOf(
            Way("as asked (48 kHz, 765 KB)", AudioFormat.ENCODING_DOLBY_TRUEHD, 48_000, 765_625),
            Way("48 kHz, small", AudioFormat.ENCODING_DOLBY_TRUEHD, 48_000, AudioDecoders.SMALL_BYTES),
            Way("192 kHz, small", AudioFormat.ENCODING_DOLBY_TRUEHD, 192_000, AudioDecoders.SMALL_BYTES),
            Way("packed by the app (IEC 61937, 192 kHz)", AudioFormat.ENCODING_IEC61937, 192_000, AudioDecoders.SMALL_BYTES),
        )
        val attributes = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MOVIE).build()
        packedOpens = false; smallOpens = false
        ways.forEach { w ->
            val said = runCatching {
                val format = AudioFormat.Builder().setEncoding(w.encoding).setSampleRate(w.rate).setChannelMask(AudioFormat.CHANNEL_OUT_7POINT1_SURROUND).build()
                val claims = if (AudioTrack.isDirectPlaybackSupported(format, attributes)) "says yes" else "says no"
                val least = AudioTrack.getMinBufferSize(w.rate, AudioFormat.CHANNEL_OUT_7POINT1_SURROUND, w.encoding)
                val opens = runCatching {
                    val track = AudioTrack.Builder().setAudioAttributes(attributes).setAudioFormat(format)
                        .setTransferMode(AudioTrack.MODE_STREAM).setBufferSizeInBytes(maxOf(w.bytes, least)).build()
                    val ok = track.state == AudioTrack.STATE_INITIALIZED
                    track.release()
                    if (ok) "opens" else "doesn't open"
                }.getOrElse { "refused (${it.message?.take(60)})" }
                // The output takes a moment to close, and only one of these fits at a time.
                Thread.sleep(150)
                if (opens == "opens") { if (w.encoding == AudioFormat.ENCODING_IEC61937) packedOpens = true else if (w.bytes == AudioDecoders.SMALL_BYTES) smallOpens = true }
                "$opens · Android $claims · needs at least $least bytes"
            }.getOrElse { "can't be asked (${it.message?.take(60)})" }
            AppLog.i("player", "TrueHD check, ${w.name}: $said")
        }
    }
}
