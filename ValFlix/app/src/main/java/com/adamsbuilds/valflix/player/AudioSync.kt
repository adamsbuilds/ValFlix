package com.adamsbuilds.valflix.player

import android.content.Context
import android.os.Handler
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.audio.AudioRendererEventListener
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.ForwardingAudioSink
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import java.util.concurrent.ConcurrentHashMap

/**
 * Audio sync: the video follows the audio clock, so reporting that clock a little ahead or
 * behind moves the picture against the sound. Positive = sound later (picture earlier).
 * Works with passthrough to a receiver too, since it doesn't touch the audio itself.
 */
object AudioSync {
    @Volatile var offsetMs: Int = 0
}

/**
 * Which audio decoders play the current video. Settings › Audio decoders picks the start:
 *  - "device" (default): the TV's own decoders and passthrough to a receiver first, ValFlix's
 *    FFmpeg decoder for what the TV can't play (DTS, TrueHD, ...). FLAC always goes to FFmpeg:
 *    some TVs' FLAC decoders choke on large frames and stop playback.
 *  - "app": FFmpeg first for everything it decodes (no passthrough).
 *  - "device_only": the TV's decoders only, no FFmpeg.
 * When audio fails mid-play, the player moves a format to FFmpeg, then turns passthrough off
 * ([avoidDevice], [pcmOnly]) and carries on from the same point.
 */
@UnstableApi
object AudioDecoders {
    /** Audio formats the TV's own decoders are skipped for, so FFmpeg takes them. */
    val avoidDevice: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /** Send plain PCM only: no passthrough of Dolby/DTS to a receiver. */
    @Volatile var pcmOnly = false

    /**
     * Dolby Atmos in Dolby Digital Plus ("E-AC3 JOC") is passed through as ordinary Dolby Digital Plus.
     * The Atmos part travels inside the same stream, so a soundbar or receiver still gets Atmos; but some
     * TVs (Sony's on Android 9) say they take the separate Atmos format and then play silence.
     * MP4 files are labelled this way; MKVs already came through as plain Dolby Digital Plus.
     */
    fun plainEac3(format: Format): Format =
        if (format.sampleMimeType == MimeTypes.AUDIO_E_AC3_JOC) format.buildUpon().setSampleMimeType(MimeTypes.AUDIO_E_AC3).build() else format

    /**
     * TrueHD and DTS-HD passed through with a small buffer: set when the usual one was turned down, which can be for
     * the memory it takes. Kept until ValFlix is closed, since the next film would be turned down the same way.
     */
    @Volatile var smallBuffer = false

    /**
     * TrueHD goes out packed by ValFlix ([TrueHdPacker]), for a device that turns it down as it is. Found out the first
     * time it's turned down ([TrueHdCheck]), and remembered for as long as the same things are connected.
     */
    @Volatile var packTrueHd = false
    /** It's what's going out right now: the player itself takes it for PCM. */
    @Volatile var packedNow = false

    /** The formats the player asks a big buffer for, without trying a smaller one itself. */
    fun bigBuffer(mime: String): Boolean = mime == MimeTypes.AUDIO_TRUEHD || mime == MimeTypes.AUDIO_DTS_HD

    /** What Kodi asks for, for TrueHD: two of the 61,440-byte blocks it goes over HDMI in. */
    const val SMALL_BYTES = 122_880

    /** [usual] bytes, or the small size for TrueHD and DTS-HD once it's [small]; never under what Android needs ([least]). */
    fun bufferBytes(encoding: Int, usual: Int, least: Int, small: Boolean = smallBuffer): Int =
        if (small && (encoding == C.ENCODING_DOLBY_TRUEHD || encoding == C.ENCODING_DTS_HD)) minOf(usual, SMALL_BYTES).coerceAtLeast(least) else usual

    /** Of the [tracks] in a file, the Dolby Digital+ Atmos one in the language of [playing]: what keeps Atmos when TrueHD won't pass. */
    fun atmosInstead(playing: Format, tracks: List<Format>): Int? = tracks.indexOfFirst {
        (it.language ?: "und") == (playing.language ?: "und") &&
            (it.sampleMimeType == MimeTypes.AUDIO_E_AC3_JOC ||
                it.sampleMimeType == MimeTypes.AUDIO_E_AC3 && it.label.orEmpty().contains("atmos", ignoreCase = true))
    }.takeIf { it >= 0 }

    /** The same, when what's connected ([takes]) takes Dolby Digital+ untouched and not TrueHD; null to stay. */
    fun atmosInstead(playing: Format, tracks: List<Format>, takes: Set<String>): Int? =
        if ("truehd" in takes || "ddp" !in takes) null else atmosInstead(playing, tracks)

    /** What's kept when TrueHD couldn't be sent out with [takes] connected: the day, then that. */
    fun noTrueHdNote(takes: String, now: Long): String = "${now / DAY_MS}|$takes"

    /** TrueHD is known not to get through: [saved] is for what's connected now, and no more than two weeks old. */
    fun noTrueHd(saved: String, takes: String, now: Long): Boolean {
        val day = saved.substringBefore('|').toLongOrNull() ?: return false
        return takes.isNotBlank() && saved.substringAfter('|') == takes && now / DAY_MS - day in 0..14
    }
    private const val DAY_MS = 86_400_000L

    fun reset(mode: String) {
        avoidDevice.clear()
        pcmOnly = false
        if (mode != "device_only" && ffmpegDecodes(MimeTypes.AUDIO_FLAC)) avoidDevice += MimeTypes.AUDIO_FLAC
    }

    fun extensionMode(mode: String): Int = when (mode) {
        "app" -> DefaultRenderersFactory.EXTENSION_RENDERER_MODE_PREFER
        "device_only" -> DefaultRenderersFactory.EXTENSION_RENDERER_MODE_OFF
        else -> DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON
    }

    /** True when ValFlix's FFmpeg decoder handles this audio format. */
    fun ffmpegDecodes(mime: String): Boolean = runCatching {
        androidx.media3.decoder.ffmpeg.FfmpegLibrary.isAvailable() &&
            androidx.media3.decoder.ffmpeg.FfmpegLibrary.supportsFormat(mime)
    }.getOrDefault(false)

    /**
     * The format of the audio that failed, when [error] came from the audio decoder or output ("" when
     * it's audio but the format isn't known), else null. [playing] is the audio format playing now.
     * Errors thrown outside a renderer (a FLAC frame too big for the TV's decoder, say) name no
     * format, but their stack shows the audio code.
     */
    fun failedAudio(error: androidx.media3.common.PlaybackException, playing: String?): String? {
        if (error.errorCode in 2000..2999) return null // network/file errors are handled elsewhere
        val ex = error as? androidx.media3.exoplayer.ExoPlaybackException
        if (ex?.type == androidx.media3.exoplayer.ExoPlaybackException.TYPE_RENDERER) {
            ex.rendererFormat?.sampleMimeType?.let { return it.takeIf { m -> MimeTypes.isAudio(m) } }
        }
        if (error.errorCode == androidx.media3.common.PlaybackException.ERROR_CODE_AUDIO_TRACK_INIT_FAILED ||
            error.errorCode == androidx.media3.common.PlaybackException.ERROR_CODE_AUDIO_TRACK_WRITE_FAILED
        ) return playing.orEmpty()
        var t: Throwable? = error.cause
        var depth = 0
        while (t != null && depth++ < 8) {
            if (t.stackTrace.take(12).any { it.className.startsWith("androidx.media3.exoplayer.audio.") }) return playing.orEmpty()
            t = t.cause
        }
        return null
    }

    val selector = MediaCodecSelector { mime, secure, tunneling ->
        if (mime in avoidDevice) emptyList() else MediaCodecSelector.DEFAULT.getDecoderInfos(mime, secure, tunneling)
    }
}

/**
 * The player's renderers: audio sync on the audio clock, [AudioDecoders] for which audio decoders
 * are used. Video keeps the TV's decoders first, with ValFlix's own (AV1) after them.
 */
@UnstableApi
class SyncedRenderersFactory(context: Context, private val audioMode: String = "device") : DefaultRenderersFactory(context) {

    init {
        setExtensionRendererMode(EXTENSION_RENDERER_MODE_ON)
        setEnableDecoderFallback(true)
        // After a skip, wait for the picture: by default the clock may start up to 5 seconds before it's
        // there, and subtitles run on over a frozen picture (a 4K disc on a slower TV).
        setAllowedVideoJoiningTimeMs(0)
        setMediaCodecSelector(AudioDecoders.selector)
    }

    override fun buildAudioRenderers(
        context: Context,
        extensionRendererMode: Int,
        mediaCodecSelector: MediaCodecSelector,
        enableDecoderFallback: Boolean,
        audioSink: AudioSink,
        eventHandler: Handler,
        eventListener: AudioRendererEventListener,
        out: ArrayList<Renderer>,
    ) = super.buildAudioRenderers(
        context, AudioDecoders.extensionMode(audioMode), mediaCodecSelector, enableDecoderFallback,
        audioSink, eventHandler, eventListener, out,
    )

    override fun buildAudioSink(context: Context, enableFloatOutput: Boolean, enableAudioTrackPlaybackParams: Boolean): AudioSink? {
        // Same as the default sink, plus Sound's processor (inactive unless Dialogue boost or Night mode is on).
        val outputs = androidx.media3.exoplayer.audio.AudioTrackAudioOutputProvider.Builder(context)
            .setAudioTrackBufferSizeProvider { least, encoding, mode, frame, rate, bitrate, speed ->
                val usual = androidx.media3.exoplayer.audio.DefaultAudioSink.AudioTrackBufferSizeProvider.DEFAULT
                    .getBufferSizeInBytes(least, encoding, mode, frame, rate, bitrate, speed)
                AudioDecoders.bufferBytes(encoding, usual, least)
            }
            .apply {
                // The player counts packed TrueHD as PCM, which its clock is right for; Android has to be told what it is.
                if (android.os.Build.VERSION.SDK_INT >= 24) setAudioTrackBuilderModifier { track, config ->
                    if (AudioDecoders.packedNow) track.setAudioFormat(
                        android.media.AudioFormat.Builder().setEncoding(android.media.AudioFormat.ENCODING_IEC61937)
                            .setSampleRate(config.sampleRate).setChannelMask(config.channelMask).build(),
                    )
                }
            }
            .build()
        val sink = androidx.media3.exoplayer.audio.DefaultAudioSink.Builder(context)
            .setEnableFloatOutput(enableFloatOutput)
            .setEnableAudioOutputPlaybackParameters(enableAudioTrackPlaybackParams)
            .setAudioProcessors(arrayOf(SoundProcessor()))
            .setAudioOutputProvider(object : androidx.media3.exoplayer.audio.ForwardingAudioOutputProvider(outputs) {
                override fun getAudioOutput(config: androidx.media3.exoplayer.audio.AudioOutputProvider.OutputConfig): androidx.media3.exoplayer.audio.AudioOutput {
                    if (!AudioDecoders.packedNow) return super.getAudioOutput(config)
                    val least = android.media.AudioTrack.getMinBufferSize(config.sampleRate, config.channelMask, android.media.AudioFormat.ENCODING_IEC61937)
                        .coerceAtLeast(2 * TrueHdPacker.BLOCK)
                    // Twice what Android needs, for a busy moment; just that when it's too much.
                    return try { super.getAudioOutput(config.buildUpon().setBufferSize(least * 2).build()) }
                    catch (e: androidx.media3.exoplayer.audio.AudioOutputProvider.InitializationException) { super.getAudioOutput(config.buildUpon().setBufferSize(least).build()) }
                }
            })
            .build()
        return object : ForwardingAudioSink(sink) {
            private val packed = PackedTrueHd()
            private var packing = false
            private var speed = androidx.media3.common.PlaybackParameters.DEFAULT
            private var skipSilence = false

            override fun handleBuffer(buffer: java.nio.ByteBuffer, presentationTimeUs: Long, encodedAccessUnitCount: Int): Boolean {
                if (SoundGate.waits()) return false
                if (!packing) return super.handleBuffer(buffer, presentationTimeUs, encodedAccessUnitCount)
                if (!packed.taken) packed.take(buffer, presentationTimeUs)
                while (true) {
                    val b = packed.first() ?: break
                    if (!super.handleBuffer(b.data, b.timeUs, 1)) return false
                    packed.sent()
                }
                packed.done()
                buffer.position(buffer.limit())
                return true
            }

            override fun flush() { packed.reset(); super.flush() }
            override fun reset() { packed.reset(); super.reset() }

            // Packed sound can't be sped up or have its silences cut: changing one bit of it leaves only noise.
            override fun setPlaybackParameters(playbackParameters: androidx.media3.common.PlaybackParameters) {
                speed = playbackParameters
                super.setPlaybackParameters(if (packing) androidx.media3.common.PlaybackParameters.DEFAULT else playbackParameters)
            }
            override fun setSkipSilenceEnabled(skipSilenceEnabled: Boolean) {
                skipSilence = skipSilenceEnabled
                super.setSkipSilenceEnabled(skipSilenceEnabled && !packing)
            }

            override fun getCurrentPositionUs(sourceEnded: Boolean): Long {
                val p = super.getCurrentPositionUs(sourceEnded)
                if (p == AudioSink.CURRENT_POSITION_NOT_SET) return p
                return (p + AudioSync.offsetMs * 1000L).coerceAtLeast(0L)
            }

            // With passthrough turned off (or Sound changing the audio), only decoded (PCM) audio is accepted.
            private fun passthroughBlocked(format: Format) =
                (AudioDecoders.pcmOnly || Sound.changesSound) && format.sampleMimeType != MimeTypes.AUDIO_RAW

            override fun supportsFormat(format: Format): Boolean =
                !passthroughBlocked(format) && super.supportsFormat(AudioDecoders.plainEac3(format))

            override fun getFormatSupport(format: Format): Int =
                if (passthroughBlocked(format)) AudioSink.SINK_FORMAT_UNSUPPORTED else super.getFormatSupport(AudioDecoders.plainEac3(format))

            private fun withFormat(from: AudioSink.AudioSinkConfig, format: Format) =
                AudioSink.AudioSinkConfig.Builder(format).setTimeline(from.timeline).setMediaPeriodId(from.mediaPeriodId)

            override fun configure(audioSinkConfig: AudioSink.AudioSinkConfig) {
                val inputFormat = audioSinkConfig.format
                val pack = AudioDecoders.packTrueHd && inputFormat.sampleMimeType == MimeTypes.AUDIO_TRUEHD
                if (pack != packing) {
                    packing = pack
                    setPlaybackParameters(speed)
                    setSkipSilenceEnabled(skipSilence)
                }
                AudioDecoders.packedNow = pack
                if (pack) {
                    packed.start(inputFormat.sampleRate)
                    val carrier = Format.Builder().setSampleMimeType(MimeTypes.AUDIO_RAW).setPcmEncoding(C.ENCODING_PCM_16BIT)
                        .setChannelCount(8).setSampleRate(TrueHdPacker.lineRate(inputFormat.sampleRate)).build()
                    super.configure(withFormat(audioSinkConfig, carrier).build())
                    return
                }
                super.configure(withFormat(audioSinkConfig, AudioDecoders.plainEac3(inputFormat))
                    .setPreferredBufferSizeOverride(audioSinkConfig.preferredBufferSizeOverride).setOutputChannelMapping(audioSinkConfig.outputChannelMapping).build())
            }
        }
    }
}
