package com.adamsbuilds.valflix.player

import android.content.Context
import android.media.AudioFormat
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.audio.AudioOutput
import androidx.media3.exoplayer.audio.AudioOutputProvider
import androidx.media3.exoplayer.audio.AudioTrackAudioOutputProvider
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.audio.ForwardingAudioOutput
import androidx.media3.exoplayer.audio.ForwardingAudioOutputProvider
import com.adamsbuilds.valflix.core.AppLog
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * What a skip does to Dolby and DTS going out untouched (a setting in test builds, to find out which a soundbar keeps up with):
 *  - NORMAL: the player's own way. The output is closed and a new one opened on every skip.
 *  - KEEP: emptied and used again.
 *  - SILENCE: that, and silent Dolby goes out until the sound of the new spot is there.
 */
@OptIn(UnstableApi::class)
object SkipSound {
    enum class Mode(val key: String, val label: String) {
        NORMAL("normal", "Normal"), KEEP("keep", "Keep open"), SILENCE("silence", "Keep open + silent Dolby");
        companion object { fun of(key: String?) = entries.firstOrNull { it.key == key } ?: NORMAL }
    }

    @Volatile var mode = Mode.NORMAL
    /** The output has to be really closed now (the screen is about to change its refresh rate). */
    @Volatile var letGo = false
    /** An output used again gave trouble: new ones for the rest of this video. */
    @Volatile var failed = false
    /** When something was last plugged in or out ([SystemClock.elapsedRealtime]). */
    @Volatile var changedAt = 0L

    /** How long a skip with the remote waits after the last one, so two outputs aren't opened on top of each other. */
    fun room(sinceLast: Long): Long = (1_500L - sinceLast).coerceAtLeast(0L)

    /** Null with NORMAL: the player makes its own then, as it always has. */
    fun provider(context: Context): AudioOutputProvider? {
        letGo = false
        failed = false
        if (mode == Mode.NORMAL) return null
        val b = AudioTrackAudioOutputProvider.Builder(context)
        // An output only starts once its buffer is full, so it's a small one when it's to be filled with silence first.
        if (mode == Mode.SILENCE) b.setAudioTrackBufferSizeProvider { min, encoding, outputMode, frame, rate, bitrate, speed ->
            val usual = DefaultAudioSink.AudioTrackBufferSizeProvider.DEFAULT.getBufferSizeInBytes(min, encoding, outputMode, frame, rate, bitrate, speed)
            when {
                outputMode != DefaultAudioSink.OUTPUT_MODE_PASSTHROUGH -> usual
                encoding == C.ENCODING_E_AC3 || encoding == C.ENCODING_E_AC3_JOC -> maxOf(min, 48 * 1024)
                encoding == C.ENCODING_AC3 -> maxOf(min, 30 * 1024)
                else -> usual
            }
        }
        val app = context.applicationContext
        return KeptOutputs(b.build()) { c -> if (mode == Mode.SILENCE) silence(app, c) else null }
    }

    /** One silent frame (32 ms) of [c]'s kind, or null when there's none for it. */
    private fun silence(context: Context, c: AudioOutputProvider.OutputConfig): ByteArray? {
        if (c.sampleRate != 48_000) return null
        val kind = when (c.encoding) { C.ENCODING_E_AC3, C.ENCODING_E_AC3_JOC -> "ddp"; C.ENCODING_AC3 -> "dd"; else -> return null }
        val layout = if (c.channelMask == AudioFormat.CHANNEL_OUT_STEREO) "20" else "51"
        return runCatching { context.assets.open("silence/$kind$layout.bin").use { it.readBytes() } }.getOrNull()
    }
}

/** Hands an output out again after a skip instead of opening a new one. Everything here runs on the player's own thread. */
@OptIn(UnstableApi::class)
class KeptOutputs(inner: AudioOutputProvider, private val silence: (AudioOutputProvider.OutputConfig) -> ByteArray?) : ForwardingAudioOutputProvider(inner) {
    internal var held: KeptOutput? = null

    override fun getAudioOutput(config: AudioOutputProvider.OutputConfig): AudioOutput {
        held?.let { h ->
            held = null
            val why = h.whyNot(config)
            if (why == null) { h.takeUp(); return h }
            AppLog.i("player", "sound: new output opened ($why)")
            h.close()
        }
        val out = super.getAudioOutput(config)
        val plain = config.encoding in setOf(C.ENCODING_PCM_16BIT, C.ENCODING_PCM_FLOAT, C.ENCODING_PCM_24BIT, C.ENCODING_PCM_32BIT, C.ENCODING_PCM_8BIT)
        if (plain || config.isOffload || config.isTunneling || SkipSound.failed) return out
        val silent = silence(config)?.takeIf { config.bufferSize <= 80 * 1024 }
        AppLog.i("player", "sound: this output stays open through skips (${config.bufferSize / 1024} KB, silent Dolby ${if (silent != null) "ready" else "no"})")
        return KeptOutput(out, config, this, silent)
    }

    override fun release() {
        held?.close()
        held = null
        super.release()
    }
}

@OptIn(UnstableApi::class)
class KeptOutput(
    private val out: AudioOutput, private val config: AudioOutputProvider.OutputConfig, private val owner: KeptOutputs, silent: ByteArray?,
) : ForwardingAudioOutput(out) {
    private val handler = Handler(Looper.myLooper() ?: Looper.getMainLooper())
    private val openedAt = now()
    private var listeners = listOf<AudioOutput.Listener>()
    private var closed = false
    private var ended = false
    private var playing = false
    private var pausedAt = -10_000L

    /** Used again at least once: since then its place is counted from [emptiedAt]. */
    private var again = false
    private var emptiedAt = 0L
    private var heldAt = 0L
    private var broken = false
    /** Since when its place makes no sense, and the last one that did. */
    private var offSince = 0L
    private var lastPlace = 0L

    private val frame: ByteBuffer? = silent?.let { ByteBuffer.allocateDirect(it.size).order(ByteOrder.LITTLE_ENDIAN).apply { put(it); flip() } }
    private var silencing = false
    private var filling = false
    private var silentUs = 0L
    private val feeder = Runnable { feed() }
    private val expire = Runnable {
        if (owner.held === this) {
            owner.held = null
            AppLog.i("player", "sound: output closed, nothing came for it in ${now() - heldAt} ms")
            close()
        }
    }

    init {
        out.addListener(object : AudioOutput.Listener {
            override fun onPositionAdvancing(playoutStartSystemTimeMs: Long) { if (!silencing) listeners.forEach { it.onPositionAdvancing(playoutStartSystemTimeMs) } }
            override fun onOffloadDataRequest() = listeners.forEach { it.onOffloadDataRequest() }
            override fun onOffloadPresentationEnded() = listeners.forEach { it.onOffloadPresentationEnded() }
            override fun onUnderrun() { if (!silencing) listeners.forEach { it.onUnderrun() } }
            override fun onReleased() { val all = listeners; listeners = emptyList(); all.forEach { it.onReleased() } }
        })
    }

    private fun now() = SystemClock.elapsedRealtime()

    override fun addListener(listener: AudioOutput.Listener) { listeners = listeners + listener }
    override fun removeListener(listener: AudioOutput.Listener) { listeners = listeners - listener }

    /** Why it can't be used again for [c], or null when it can. */
    fun whyNot(c: AudioOutputProvider.OutputConfig): String? = when {
        SkipSound.letGo -> "the screen changes"
        SkipSound.failed || broken || closed -> "the last one gave trouble"
        SkipSound.changedAt >= openedAt -> "something was plugged in or out"
        c.buildUpon().setAudioSessionId(0).build() != config.buildUpon().setAudioSessionId(0).build() -> "another kind of sound"
        else -> null
    }

    fun takeUp() {
        handler.removeCallbacks(expire)
        AppLog.i("player", "sound: same output kept through the skip (${now() - heldAt} ms" + (if (silencing) ", silent Dolby going out" else "") + ")")
    }

    /** The player is done with it: after a skip that's only for a moment, so it's emptied and kept for what comes next. */
    override fun release() {
        // (The player pauses just before it lets go: only a pause of some time ago is really one.)
        val wasPlaying = playing || now() - pausedAt < 400
        if (closed) return
        if (SkipSound.letGo || SkipSound.failed || broken || ended || SkipSound.changedAt >= openedAt) { close(); return }
        val done = listeners
        listeners = emptyList()
        done.forEach { it.onReleased() }
        stopFeeding()
        playing = false
        runCatching { out.pause(); out.flush() }.onFailure { SkipSound.failed = true; close(); return }
        again = true
        heldAt = now()
        emptiedAt = heldAt
        offSince = 0L
        lastPlace = 0L
        silentUs = 0L
        owner.held = this
        if (frame != null && wasPlaying) {
            frame.rewind()
            silencing = true
            filling = true
            feed()
            if (silencing) out.play()
        }
        handler.postDelayed(expire, if (silencing) SILENT_MS else 3_000L)
    }

    fun close() {
        if (closed) return
        closed = true
        stopFeeding()
        handler.removeCallbacks(expire)
        out.release()
    }

    private fun stopFeeding() { silencing = false; handler.removeCallbacks(feeder) }

    /** Silent frames: enough to fill the buffer (it doesn't start before), then a quarter of a second ahead. */
    private fun feed() {
        val f = frame ?: return
        if (!silencing) return
        if (SkipSound.letGo && owner.held === this) { owner.held = null; close(); return }
        if (now() - heldAt >= SILENT_MS) {
            // Paused before the new spot was there: no use going on.
            AppLog.i("player", "sound: silent Dolby stopped after ${silentUs / 1000} ms, still nothing to play")
            stopFeeding()
            runCatching { out.pause(); out.flush() }
            emptiedAt = now(); silentUs = 0L; lastPlace = 0L
            if (playing) out.play()
            return
        }
        var n = 0
        while (n++ < 32 && (filling || silentUs - place() < 250_000)) if (!sendSilent(f)) { filling = false; break }
        if (silencing) handler.postDelayed(feeder, 40)
    }

    /** One silent frame, or the rest of one: false when there's no more room. */
    private fun sendSilent(f: ByteBuffer): Boolean = try {
        if (out.write(f, 1, 0L)) { f.rewind(); silentUs += 32_000; true } else false
    } catch (e: AudioOutput.WriteException) {
        AppLog.w("player", "sound: silent Dolby failed (${e.errorCode}), new outputs from here on")
        SkipSound.failed = true
        broken = true
        stopFeeding()
        false
    }

    override fun play() {
        playing = true
        if (!silencing) out.play()
    }

    override fun pause() {
        playing = false
        pausedAt = now()
        if (!silencing) out.pause()
    }

    override fun stop() {
        ended = true
        out.stop()
    }

    override fun write(buffer: ByteBuffer, encodedAccessUnitCount: Int, presentationTimeUs: Long): Boolean {
        if (broken) {
            SkipSound.failed = true
            throw AudioOutput.WriteException(-1, true)
        }
        if (silencing) {
            val f = frame ?: return false
            // The real sound waits for the picture; silence goes out until then. A silent frame that's half sent goes first.
            if (!playing) return false
            if (f.position() > 0 && !sendSilent(f)) return false
            stopFeeding()
            AppLog.i("player", "sound: silent Dolby for ${silentUs / 1000} ms, then the new spot after ${now() - heldAt} ms")
        }
        return try {
            out.write(buffer, encodedAccessUnitCount, presentationTimeUs)
        } catch (e: AudioOutput.WriteException) {
            broken = true
            if (again) { SkipSound.failed = true; AppLog.w("player", "sound: the output kept through a skip failed (${e.errorCode}), new ones from here on") }
            throw e
        }
    }

    /** Where the player's own sound is: the silence before it isn't counted, so the picture waits for it. */
    override fun getPositionUs(): Long = if (!again) out.positionUs else (place() - silentUs).coerceAtLeast(0L)

    /**
     * How much has played since it was emptied. Some devices go on counting from before for a moment and then start at 0,
     * which the player's own reckoning takes for a counter that went all the way round. It can't be more than the time
     * that has passed; when it stays wrong, a new output is opened.
     */
    private fun place(): Long {
        val round = (1L shl 32) * 1_000_000L / config.sampleRate
        val p = out.positionUs.coerceAtLeast(0L) % round
        if (p <= (now() - emptiedAt) * 1000 + 300_000) { offSince = 0L; lastPlace = p; return p }
        if (offSince == 0L) offSince = now()
        if (now() - offSince > 1_500 && !broken) {
            broken = true
            AppLog.w("player", "sound: the kept output's place makes no sense (${p / 1000} ms), a new one is opened")
        }
        return lastPlace
    }

    companion object { private const val SILENT_MS = 6_000L }
}
