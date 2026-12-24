package com.adamsbuilds.valflix.player

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor.AudioFormat
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import java.nio.ByteBuffer
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.log10
import kotlin.math.pow

/**
 * The player's Sound choice (Audio & Subtitles › Sound), remembered per device:
 *  - ORIGINAL: the audio as it is (passthrough to a soundbar/receiver as before).
 *  - DIALOGUE: surround folded to stereo with the centre (dialogue) channel raised and the surrounds
 *    and bass lowered, plus gentle levelling. For TV speakers.
 *  - NIGHT: the same fold-down with strong levelling: loud scenes come down, quiet talking comes up.
 * Both change the sound, so ValFlix decodes it itself while they're on (no Dolby/DTS passthrough).
 */
enum class SoundMode(val key: String, val label: String, val detail: String) {
    ORIGINAL("original", "Original sound", "As the file has it"),
    DIALOGUE("dialogue", "Dialogue boost", "Clearer voices on TV speakers"),
    NIGHT("night", "Night mode", "Loud scenes down, quiet talking up");

    companion object {
        fun of(key: String?) = entries.firstOrNull { it.key == key } ?: ORIGINAL
    }
}

object Sound {
    @Volatile var mode: SoundMode = SoundMode.ORIGINAL
    /** The sound is changed in ValFlix (a Sound mode, or surround mixed down for TV speakers), so it has to be decoded here. */
    val changesSound: Boolean get() = mode != SoundMode.ORIGINAL || Listening.on == Listening.TV
}

/**
 * Does the work for [SoundMode.DIALOGUE] and [SoundMode.NIGHT] on decoded 16-bit audio: fold-down to
 * stereo (centre raised), a compressor that evens out loud and quiet, make-up gain, and a limiter so
 * nothing clips. With [Listening.TV], [SoundMode.ORIGINAL] folds surround down too, without evening anything
 * out; otherwise it's inactive for that. The mode is read when the output is set up (the
 * player sets it up again when the choice changes).
 */
@UnstableApi
class SoundProcessor : BaseAudioProcessor() {
    private class Settings(
        val centre: Float, val surround: Float, val lfe: Float,
        /** Stereo sources: how much the middle (where voices sit) and the sides are scaled. */
        val mid: Float, val side: Float,
        val thresholdDb: Float, val ratio: Float, val attackMs: Float, val releaseMs: Float, val makeupDb: Float,
    )

    private val dialogue = Settings(1.0f, 0.5f, 0.15f, 1.15f, 0.75f, -26f, 2.5f, 15f, 300f, 7f)
    private val night = Settings(1.0f, 0.6f, 0.1f, 1.1f, 0.8f, -32f, 5f, 5f, 400f, 12f)

    /** TV speakers with the original sound: only the fold-down, loud and quiet as they are. */
    private val plain = Settings(1.0f, 0.5f, 0.1f, 1f, 1f, 0f, 1f, 15f, 300f, 3f)

    private var s: Settings = dialogue
    private var inCh = 2
    private var outCh = 2
    private var attack = 0f
    private var release = 0f
    private var limRelease = 0f
    private var env = 0.0
    private var limGain = 1f
    private val ceiling = 0.89f // -1 dB

    // Where each channel of the input sits (Android's channel order), -1 when there isn't one.
    private var fl = 0; private var fr = 1; private var fc = -1; private var lf = -1
    private var leftSurrounds = IntArray(0); private var rightSurrounds = IntArray(0)

    override fun onConfigure(inputAudioFormat: AudioFormat): AudioFormat {
        val mode = Sound.mode
        val fold = Listening.on == Listening.TV && inputAudioFormat.channelCount > 2
        if (mode == SoundMode.ORIGINAL && !fold || inputAudioFormat.encoding != C.ENCODING_PCM_16BIT || inputAudioFormat.channelCount < 1) return AudioFormat.NOT_SET
        s = when (mode) { SoundMode.NIGHT -> night; SoundMode.DIALOGUE -> dialogue; SoundMode.ORIGINAL -> plain }
        inCh = inputAudioFormat.channelCount
        outCh = if (inCh == 1) 1 else 2
        val sr = inputAudioFormat.sampleRate.toFloat()
        attack = exp(-1f / (s.attackMs / 1000f * sr))
        release = exp(-1f / (s.releaseMs / 1000f * sr))
        limRelease = exp(-1f / (0.1f * sr))
        when (inCh) {
            6 -> { fc = 2; lf = 3; leftSurrounds = intArrayOf(4); rightSurrounds = intArrayOf(5) }
            8 -> { fc = 2; lf = 3; leftSurrounds = intArrayOf(4, 6); rightSurrounds = intArrayOf(5, 7) }
            else -> if (inCh > 2) {
                fc = 2; lf = -1
                val rest = (3 until inCh).toList()
                leftSurrounds = rest.filterIndexed { i, _ -> i % 2 == 0 }.toIntArray()
                rightSurrounds = rest.filterIndexed { i, _ -> i % 2 == 1 }.toIntArray()
            }
        }
        return AudioFormat(inputAudioFormat.sampleRate, outCh, C.ENCODING_PCM_16BIT)
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val pos = inputBuffer.position()
        val frames = (inputBuffer.limit() - pos) / (2 * inCh)
        if (frames <= 0) return
        val out = replaceOutputBuffer(frames * outCh * 2)
        val inv = 1f / 32768f
        val makeup = 10f.pow(s.makeupDb / 20f)
        val slope = 1f - 1f / s.ratio
        // Folding several channels into two adds them up: start lower so the sum has room.
        val pre = if (inCh > 2) 0.55f else 1f
        val sCount = leftSurrounds.size.coerceAtLeast(1).toFloat()
        for (f in 0 until frames) {
            val base = pos + f * inCh * 2
            fun ch(i: Int) = inputBuffer.getShort(base + i * 2) * inv
            var l: Float
            var r: Float
            when {
                inCh == 1 -> { l = ch(0); r = l }
                inCh == 2 -> {
                    val m = (ch(0) + ch(1)) * 0.5f * s.mid
                    val sd = (ch(0) - ch(1)) * 0.5f * s.side
                    l = m + sd; r = m - sd
                }
                else -> {
                    val c = if (fc >= 0) ch(fc) * s.centre else 0f
                    val b = if (lf >= 0) ch(lf) * s.lfe else 0f
                    var ls = 0f; for (i in leftSurrounds) ls += ch(i)
                    var rs = 0f; for (i in rightSurrounds) rs += ch(i)
                    l = (ch(fl) + c + b + ls / sCount * s.surround) * pre
                    r = (ch(fr) + c + b + rs / sCount * s.surround) * pre
                }
            }
            // Compressor: follow the loudness, turn down what goes over the threshold.
            val x2 = (l * l + r * r) * 0.5
            val k = if (x2 > env) attack else release
            env = x2 + k * (env - x2)
            val levelDb = 10f * log10((env + 1e-12).toFloat())
            val over = levelDb - s.thresholdDb
            val gain = (if (over > 0f) 10f.pow(-over * slope / 20f) else 1f) * makeup
            l *= gain; r *= gain
            // Limiter: never past the ceiling; eases back afterwards.
            val peak = maxOf(abs(l), abs(r)) * limGain
            limGain = if (peak > ceiling) limGain * ceiling / peak else 1f - limRelease * (1f - limGain)
            l = (l * limGain).coerceIn(-1f, 1f)
            r = (r * limGain).coerceIn(-1f, 1f)
            out.putShort((l * 32767f).toInt().toShort())
            if (outCh == 2) out.putShort((r * 32767f).toInt().toShort())
        }
        inputBuffer.position(pos + frames * inCh * 2)
        out.flip()
    }

    override fun onFlush() {
        env = 0.0
        limGain = 1f
    }

    override fun onReset() {
        onFlush()
        fc = -1; lf = -1
        leftSurrounds = IntArray(0); rightSurrounds = IntArray(0)
    }
}
