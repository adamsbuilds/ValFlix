package com.adamsbuilds.valflix.player

import android.content.Context
import android.content.IntentFilter
import android.media.AudioDeviceInfo
import android.media.AudioManager
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.common.util.TimestampAdjuster
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.audio.AudioCapabilities
import androidx.media3.extractor.DtsUtil
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.TrackOutput
import androidx.media3.extractor.ts.ElementaryStreamReader
import androidx.media3.extractor.ts.PesReader
import androidx.media3.extractor.ts.TsPayloadReader
import com.adamsbuilds.valflix.core.AppLog

/**
 * What the TV, soundbar or receiver takes, and so which sound of a Blu-ray disc's file is worth playing:
 * TrueHD (with Atmos) and DTS-HD (with DTS:X) where they can be sent on untouched or played as 5.1/7.1,
 * otherwise the Dolby Digital or plain DTS that comes with them, which nearly everything takes.
 */
@OptIn(UnstableApi::class)
object SoundSystem {
    @Volatile var trueHd = true
    @Volatile var dtsHd = true
    /** What it takes as it is: "dd", "ddp", "truehd", "dts", "dtshd". */
    @Volatile var takes: Set<String> = emptySet()
        private set

    private val kinds = listOf(
        C.ENCODING_AC3 to "Dolby Digital", C.ENCODING_E_AC3 to "Dolby Digital+", C.ENCODING_E_AC3_JOC to "Dolby Digital+ Atmos",
        C.ENCODING_DOLBY_TRUEHD to "TrueHD", C.ENCODING_DTS to "DTS", C.ENCODING_DTS_HD to "DTS-HD", C.ENCODING_DTS_UHD_P2 to "DTS:X",
    )

    /** Asks Android what's connected, notes it in the log, and says it in a line for Settings. */
    fun check(context: Context, log: Boolean = true): String {
        return runCatching {
            val takes = AudioCapabilities.getCapabilities(context, AudioAttributes.DEFAULT, null)
            val devices = (context.getSystemService(Context.AUDIO_SERVICE) as AudioManager).getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            @Suppress("UnspecifiedRegisterReceiverFlag")
            val plug = context.registerReceiver(null, IntentFilter(AudioManager.ACTION_HDMI_AUDIO_PLUG))
                ?.takeIf { it.getIntExtra(AudioManager.EXTRA_AUDIO_PLUG_STATE, 0) == 1 }
            val channels = channels(devices.map { it.channelCounts.toList() }, plug?.getIntExtra(AudioManager.EXTRA_MAX_CHANNEL_COUNT, 0) ?: 0)
            // On TV speakers the lighter copy is the one to play.
            val tv = Listening.on == Listening.TV
            trueHd = !tv && (takes.supportsEncoding(C.ENCODING_DOLBY_TRUEHD) || channels >= 6)
            dtsHd = !tv && (takes.supportsEncoding(C.ENCODING_DTS_HD) || channels >= 6)
            this.takes = listOf(
                C.ENCODING_AC3 to "dd", C.ENCODING_E_AC3 to "ddp", C.ENCODING_DOLBY_TRUEHD to "truehd", C.ENCODING_DTS to "dts", C.ENCODING_DTS_HD to "dtshd",
            ).filter { takes.supportsEncoding(it.first) }.map { it.second }.toSet()
            val names = kinds.filter { takes.supportsEncoding(it.first) }.joinToString(", ") { it.second }
            if (log) AppLog.i(
                "player",
                "sound system: " + devices.map { deviceName(it.type) }.distinct().joinToString(", ") +
                    " · takes " + names.ifEmpty { "plain sound only" } +
                    " · plain sound up to $channels channels · listening on: ${Listening.on.label}",
            )
            if (log) AppLog.i("player", "sound system, HDMI says: " + hdmiWords(context, devices, plug))
            "${names.ifEmpty { "Ordinary sound only" }} · up to $channels channels"
        }.onFailure { AppLog.w("player", "sound system: couldn't be asked (${it.message})") }.getOrDefault("Couldn't be asked")
    }

    /** For the log: what the HDMI end says it takes (sound rates and formats), and the device's own surround setting, which can turn formats off. */
    private fun hdmiWords(context: Context, devices: Array<AudioDeviceInfo>, plug: android.content.Intent?): String = runCatching {
        val hdmi = devices.filter { it.type == AudioDeviceInfo.TYPE_HDMI || it.type == AudioDeviceInfo.TYPE_HDMI_ARC || it.type == 29 }
        val rates = hdmi.flatMap { it.sampleRates.toList() }.distinct().sorted().joinToString(", ") { "${it / 1000.0}" }
        val formats = (hdmi.flatMap { it.encodings.toList() } + (plug?.getIntArrayExtra(AudioManager.EXTRA_ENCODINGS)?.toList().orEmpty()))
            .distinct().sorted().joinToString(", ") { format(it) }
        fun setting(name: String) = runCatching { android.provider.Settings.Global.getString(context.contentResolver, name) }.getOrNull()
        val surround = when (val v = setting("encoded_surround_output")) { null, "0" -> "automatic"; "1" -> "never"; "2" -> "always"; "3" -> "chosen by hand"; else -> v }
        val chosen = setting("encoded_surround_output_enabled_formats")?.takeIf { it.isNotBlank() }
            ?.split(",")?.joinToString(", ") { f -> f.trim().toIntOrNull()?.let { format(it) } ?: f }
        "rates ${rates.ifEmpty { "not said" }} kHz · formats ${formats.ifEmpty { "not said" }} · this device's surround setting: $surround" + (chosen?.let { " ($it)" } ?: "")
    }.getOrElse { "couldn't be asked (${it.message})" }

    /** Android's number for a sound format, in words where it's one that matters here. */
    private fun format(n: Int): String = when (n) {
        2, 3, 4, 21, 22 -> "PCM $n"; 5 -> "Dolby Digital"; 6 -> "Dolby Digital+"; 7 -> "DTS"; 8 -> "DTS-HD"; 13 -> "IEC 61937"; 14 -> "TrueHD"
        17 -> "AC-4"; 18 -> "Dolby Digital+ Atmos"; 19 -> "Dolby MAT"; else -> "format $n"
    }

    /** The HDR kinds the screen says it shows, in a line for Settings. */
    fun screen(context: Context): String = runCatching {
        val d = (context.getSystemService(Context.DISPLAY_SERVICE) as android.hardware.display.DisplayManager).getDisplay(android.view.Display.DEFAULT_DISPLAY)
        @Suppress("DEPRECATION")
        val types = d.hdrCapabilities?.supportedHdrTypes?.toSet().orEmpty()
        val names = listOf(1 to "Dolby Vision", 4 to "HDR10+", 2 to "HDR10", 3 to "HLG").filter { it.first in types }.joinToString(", ") { it.second }
        val best = d.supportedModes.maxByOrNull { it.physicalWidth }
        (best?.let { "${it.physicalWidth}×${it.physicalHeight} · " } ?: "") + names.ifEmpty { "no HDR" }
    }.getOrDefault("Couldn't be asked")

    /** Whether the screen shows Dolby Vision; null when it says nothing about HDR at all. Asked again after half a minute (another TV, a receiver turned on). */
    fun dolbyVision(context: Context): Boolean? {
        val now = android.os.SystemClock.elapsedRealtime()
        dolby?.let { (at, v) -> if (now - at < 30_000L) return v }
        return runCatching {
            val d = (context.getSystemService(Context.DISPLAY_SERVICE) as android.hardware.display.DisplayManager).getDisplay(android.view.Display.DEFAULT_DISPLAY)
            @Suppress("DEPRECATION")
            val types = d.hdrCapabilities?.supportedHdrTypes?.toSet().orEmpty()
            if (types.isEmpty()) null else android.view.Display.HdrCapabilities.HDR_TYPE_DOLBY_VISION in types
        }.getOrNull().also { dolby = now to it }
    }
    @Volatile private var dolby: Pair<Long, Boolean?>? = null

    /** The most channels any output says it plays; stereo when none says. */
    fun channels(said: List<List<Int>>, plug: Int): Int = maxOf(2, plug, said.flatten().maxOrNull() ?: 0)

    private fun deviceName(type: Int) = when (type) {
        AudioDeviceInfo.TYPE_HDMI -> "HDMI"
        AudioDeviceInfo.TYPE_HDMI_ARC -> "HDMI ARC"
        29 -> "HDMI eARC"
        AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> "speaker"
        AudioDeviceInfo.TYPE_LINE_DIGITAL -> "optical"
        AudioDeviceInfo.TYPE_BLUETOOTH_A2DP -> "Bluetooth"
        else -> "output $type"
    }
}

/** Readers for the sound on Blu-ray discs that the player's own transport stream reader leaves out or takes apart. */
@OptIn(UnstableApi::class)
object DiscSound {
    /**
     * Gathers a stream's bytes and hands them on a whole unit at a time, each at the right time: the time a
     * packet gives belongs to the first unit starting in it, and the ones after follow on.
     */
    abstract class Units(protected val language: String?) : ElementaryStreamReader {
        protected lateinit var output: TrackOutput
        protected var id: String = ""
        protected var buf = ByteArray(1 shl 16)
        protected var start = 0
        protected var end = 0
        /** Bytes thrown away or handed on before [buf]'s first. */
        private var before = 0L
        private val times = ArrayDeque<Pair<Long, Long>>()
        private var next = C.TIME_UNSET

        override fun createTracks(extractorOutput: ExtractorOutput, idGenerator: TsPayloadReader.TrackIdGenerator) {
            idGenerator.generateNewId()
            id = idGenerator.formatId
            output = extractorOutput.track(idGenerator.trackId, C.TRACK_TYPE_AUDIO)
        }
        override fun seek() { before += end; start = 0; end = 0; times.clear(); next = C.TIME_UNSET }
        override fun packetStarted(pesTimeUs: Long, flags: Int) { if (pesTimeUs != C.TIME_UNSET) times.addLast(before + end to pesTimeUs) }
        override fun consume(data: ParsableByteArray) {
            val n = data.bytesLeft()
            if (start > 0) { System.arraycopy(buf, start, buf, 0, end - start); before += start; end -= start; start = 0 }
            if (end + n > buf.size) buf = buf.copyOf(maxOf(buf.size * 2, end + n))
            data.readBytes(buf, end, n)
            end += n
            read()
        }
        override fun packetFinished(isEndOfInput: Boolean) {}

        /** Takes the whole units out of [buf] between [start] and [end]. */
        protected abstract fun read()

        /** The time of the unit starting at [at]. */
        protected fun timeAt(at: Int): Long {
            while (times.isNotEmpty() && times.first().first <= before + at) next = times.removeFirst().second
            return next
        }
        protected fun moveOn(us: Long) { if (next != C.TIME_UNSET) next += us }
        protected fun send(from: Int, size: Int, timeUs: Long) {
            if (timeUs == C.TIME_UNSET) return
            output.sampleData(ParsableByteArray(buf.copyOfRange(from, from + size)), size)
            output.sampleMetadata(timeUs, C.BUFFER_FLAG_KEY_FRAME, size, 0, null)
        }
        protected fun u8(i: Int) = buf[i].toInt() and 0xFF
        protected fun u32(i: Int) = u8(i) shl 24 or (u8(i + 1) shl 16) or (u8(i + 2) shl 8) or u8(i + 3)
        protected fun format(mime: String, channels: Int, rate: Int): Format.Builder =
            Format.Builder().setId(id).setContainerMimeType(MimeTypes.VIDEO_MP2T).setSampleMimeType(mime).setLanguage(language)
                .setChannelCount(channels).setSampleRate(rate)
    }

    /** Dolby TrueHD, sixteen units to a sample as the player and receivers want it. Atmos is inside, untouched. */
    class TrueHd(language: String?) : Units(language) {
        /** The disc's main sound: preferred over its Dolby Digital copy when both have as many channels. */
        private var main = false
        private var known: Pair<Int, Int>? = null
        private var synced = false
        private var sinceSync = 0
        private var unitSamples = 40
        private var rate = 48_000
        private var time = C.TIME_UNSET
        /** Units gathered for the next sample: whole ones from [start] on. */
        private var units = 0
        private var gathered = 0

        override fun createTracks(extractorOutput: ExtractorOutput, idGenerator: TsPayloadReader.TrackIdGenerator) {
            super.createTracks(extractorOutput, idGenerator)
            main = idGenerator.trackId == 0x1100
        }
        override fun seek() { super.seek(); synced = false; units = 0; gathered = 0 }

        private fun isSync(i: Int) = u32(i + 4) == SYNC

        override fun read() {
            while (true) {
                if (!synced) {
                    while (start + 20 <= end && !isSync(start)) start++
                    if (start + 20 > end) return
                    synced = true; units = 0; gathered = 0; sinceSync = 0
                }
                val at = start + gathered
                if (at + 20 > end) return
                val size = (u8(at) shl 8 or u8(at + 1) and 0xFFF) * 2
                val sync = isSync(at)
                if (sync) sinceSync = 0 else sinceSync++
                // Off the track (a damaged stream): find the next sync.
                if (size < 20 && sync || size < 4 || sinceSync > 256) { start = at + 1; synced = false; continue }
                if (at + size > end) { if (!sync) sinceSync--; return }
                if (sync) {
                    val info = u32(at + 8)
                    val code = info ushr 28
                    val found = (if (code and 8 != 0) 44_100 else 48_000) shl (code and 7)
                    unitSamples = 40 shl (code and 7)
                    rate = found
                    val now = channels(info) to found
                    if (code and 7 <= 2 && now.first > 0 && now != known) {
                        known = now
                        output.format(format(MimeTypes.AUDIO_TRUEHD, now.first, now.second).setSelectionFlags(if (main) C.SELECTION_FLAG_DEFAULT else 0).build())
                    }
                }
                val now = timeAt(at)
                if (units == 0) time = now
                moveOn(unitSamples * 1_000_000L / rate)
                gathered += size
                if (++units == PER_SAMPLE) {
                    if (known != null) send(start, gathered, time)
                    start += gathered
                    units = 0; gathered = 0
                }
            }
        }

        companion object {
            const val PER_SAMPLE = 16
            private const val SYNC = 0xF8726FBA.toInt()
            /** Speakers each bit of the layout stands for. */
            private val speakers = intArrayOf(2, 1, 1, 2, 2, 2, 2, 1, 1, 2, 2, 1, 1)
            /** Channels, from the 32 bits after the sync word: the 7.1 layout when there is one, else the 5.1. */
            fun channels(info: Int): Int {
                fun count(bits: Int) = speakers.indices.sumOf { if (bits shr it and 1 == 1) speakers[it] else 0 }
                return count(info and 0x1FFF).takeIf { it > 0 } ?: count(info shr 15 and 0x1F)
            }
        }
    }

    /**
     * DTS and DTS-HD. A DTS-HD unit is an ordinary DTS frame with the rest (lossless, 7.1, DTS:X) straight
     * after it: kept together with [hd], or just the ordinary frame without.
     */
    class Dts(language: String?, private val hd: Boolean) : Units(language) {
        private var known: Triple<String, Int, Int>? = null
        private var hasCore = false

        private fun need(from: Int, n: Int) = from + n <= end

        override fun read() {
            while (need(start, 16)) {
                val word = u32(start)
                if (word != CORE && (word != REST || hasCore)) { start++; continue }
                var size = 0
                if (word == CORE) {
                    size = DtsUtil.getDtsFrameSize(buf.copyOfRange(start, start + 16))
                    if (size < 96) { start++; continue }
                    hasCore = true
                }
                val core = size
                // What belongs to it, up to the next frame.
                while (true) {
                    if (!need(start + size, 16)) return
                    if (u32(start + size) != REST || core == 0 && size > 0) break
                    size += restSize(buf, start + size)
                }
                val time = timeAt(start)
                val us = describe(core, size)
                if (us > 0) { send(start, if (hd || core == 0) size else core, time); moveOn(us) }
                start += size
            }
        }

        /** Notes the format when it's new, and returns how long the unit at [start] lasts. */
        private fun describe(core: Int, size: Int): Long {
            val whole = size > core && (hd || core == 0)
            val rest = if (whole) runCatching { DtsUtil.parseDtsHdHeader(buf.copyOfRange(start + core, start + size)) }.getOrNull() else null
            val head = if (core > 0) buf.copyOfRange(start, start + 18.coerceAtMost(core)) else null
            val plain = head?.let { DtsUtil.parseDtsFormat(it, id, language, 0, MimeTypes.VIDEO_MP2T, null) }
            val mime = if (!whole) MimeTypes.AUDIO_DTS else if (core == 0 && rest != null) rest.mimeType else MimeTypes.AUDIO_DTS_HD
            val channels = rest?.channelCount?.takeIf { it > 0 } ?: plain?.channelCount ?: return 0
            val rate = rest?.sampleRate?.takeIf { it > 0 } ?: plain?.sampleRate ?: return 0
            val now = Triple(mime, channels, rate)
            // Once it's DTS-HD it stays that: a unit here and there may come without the rest.
            if (now != known && !(known != null && !whole && hd)) {
                known = now
                output.format(format(mime, channels, rate).apply { if (!whole) plain?.averageBitrate?.let { setAverageBitrate(it) } }.build())
            }
            return if (plain != null) DtsUtil.parseDtsAudioSampleCount(head!!) * 1_000_000L / plain.sampleRate
            else rest?.frameDurationUs?.takeIf { it != C.TIME_UNSET && it > 0 } ?: 0
        }

        companion object {
            private const val CORE = 0x7FFE8001
            private const val REST = 0x64582025
            /** The size of the DTS-HD part starting at [at]. */
            fun restSize(b: ByteArray, at: Int): Int {
                var v = 0L
                for (i in 5 until 10) v = v shl 8 or (b[at + i].toLong() and 0xFF)
                // 2 bits number, 1 bit long or short, then the header's size and the whole's, each less one.
                return if (v shr 37 and 1L == 0L) (v shr 13 and 0xFFFF).toInt() + 1 else (v shr 5 and 0xFFFFF).toInt() + 1
            }
        }
    }

    /** Uncompressed sound (LPCM): a 4-byte header on each packet, then samples high byte first, in the disc's own speaker order. */
    class Lpcm(private val language: String?) : ElementaryStreamReader {
        private lateinit var output: TrackOutput
        private var id = ""
        private var packet = java.io.ByteArrayOutputStream()
        private var at = C.TIME_UNSET
        private var known: Pair<Int, Int>? = null

        override fun createTracks(extractorOutput: ExtractorOutput, idGenerator: TsPayloadReader.TrackIdGenerator) {
            idGenerator.generateNewId()
            id = idGenerator.formatId
            output = extractorOutput.track(idGenerator.trackId, C.TRACK_TYPE_AUDIO)
        }
        override fun seek() { packet.reset(); at = C.TIME_UNSET }
        override fun packetStarted(pesTimeUs: Long, flags: Int) { packet.reset(); at = pesTimeUs }
        override fun consume(data: ParsableByteArray) {
            val n = data.bytesLeft()
            packet.write(data.data, data.position, n)
            data.skipBytes(n)
        }
        override fun packetFinished(isEndOfInput: Boolean) {
            val b = packet.toByteArray()
            packet.reset()
            val p = plain(b) ?: return
            if (at == C.TIME_UNSET) return
            if (known != p.channels to p.rate) {
                known = p.channels to p.rate
                output.format(
                    Format.Builder().setId(id).setContainerMimeType(MimeTypes.VIDEO_MP2T).setSampleMimeType(MimeTypes.AUDIO_RAW).setLanguage(language)
                        .setChannelCount(p.channels).setSampleRate(p.rate).setPcmEncoding(C.ENCODING_PCM_16BIT).build(),
                )
            }
            output.sampleData(ParsableByteArray(p.data), p.data.size)
            output.sampleMetadata(at, C.BUFFER_FLAG_KEY_FRAME, p.data.size, 0, null)
        }

        class Plain(val channels: Int, val rate: Int, val data: ByteArray)

        companion object {
            /** For each speaker as Android orders them, which of the disc's it is. */
            private val layouts = mapOf(
                1 to intArrayOf(0), 3 to intArrayOf(0, 1), 4 to intArrayOf(0, 1, 2), 5 to intArrayOf(0, 1, 2), 6 to intArrayOf(0, 1, 2, 3),
                7 to intArrayOf(0, 1, 2, 3), 8 to intArrayOf(0, 1, 2, 3, 4), 9 to intArrayOf(0, 1, 2, 5, 3, 4),
                10 to intArrayOf(0, 1, 2, 4, 5, 3, 6), 11 to intArrayOf(0, 1, 2, 7, 4, 5, 3, 6),
            )

            /** A packet as ordinary 16-bit sound (what the player's output uses in any case). */
            fun plain(b: ByteArray): Plain? {
                if (b.size < 4) return null
                val order = layouts[b[2].toInt() and 0xFF shr 4] ?: return null
                val rate = when (b[2].toInt() and 0x0F) { 1 -> 48_000; 4 -> 96_000; 5 -> 192_000; else -> return null }
                val wide = when (b[3].toInt() and 0xFF shr 6) { 1 -> 2; 2, 3 -> 3; else -> return null }
                // An odd number of channels is made even with an empty one.
                val step = (order.size + 1) / 2 * 2 * wide
                val frames = (b.size - 4) / step
                if (frames == 0) return null
                val out = ByteArray(frames * order.size * 2)
                var o = 0
                for (f in 0 until frames) for (c in order) {
                    val i = 4 + f * step + c * wide
                    out[o++] = b[i + 1]; out[o++] = b[i]
                }
                return Plain(order.size, rate, out)
            }
        }
    }

    /**
     * A disc's TrueHD stream: TrueHD, and the same sound as Dolby Digital in packets of its own. Both become
     * tracks where the sound system can use TrueHD; otherwise just the Dolby Digital.
     */
    class TrueHdAndDolbyDigital(trueHd: TrueHd?, private val dolbyDigital: TsPayloadReader) : TsPayloadReader {
        private val trueHd = trueHd?.let { PesReader(it) }
        private var to: TsPayloadReader? = null
        override fun init(timestampAdjuster: TimestampAdjuster, extractorOutput: ExtractorOutput, idGenerator: TsPayloadReader.TrackIdGenerator) {
            trueHd?.init(timestampAdjuster, extractorOutput, idGenerator)
            dolbyDigital.init(timestampAdjuster, extractorOutput, idGenerator)
        }
        override fun seek() { to = null; trueHd?.seek(); dolbyDigital.seek() }
        override fun consume(data: ParsableByteArray, flags: Int) {
            if (flags and TsPayloadReader.FLAG_PAYLOAD_UNIT_START_INDICATOR != 0)
                to = if (BluRay.startsDolbyDigital(data.data, data.position, data.limit())) dolbyDigital else trueHd
            to?.consume(data, flags)
        }
    }
}
