package com.adamsbuilds.valflix.player

/**
 * Packs TrueHD (Atmos included) the way it travels over HDMI, for devices that turn it down as it is but take it
 * packed: the sound itself isn't touched. Access units go into 61,440-byte blocks, each 20 ms long, with the padding
 * their own timing asks for, and each block gets the IEC 61937 heading that tells a receiver what's in it.
 *
 * A port of Kodi's PackerMAT and AEPackIEC61937 (GPL-2.0-or-later, Team Kodi), from Hendrik Leppkes' packer in LAV Filters.
 */
class TrueHdPacker {
    private var started = false
    private var rateBits = 0
    private var outputTiming = 0
    private var outputTimingValid = false
    private var prevFrameTime = 0
    private var prevFrameTimeValid = false
    private var matFrameSize = 0
    private var prevMatFrameSize = 0
    private var padding = 0
    private var outputTimeOffset = 0

    private var block = ByteArray(BLOCK)
    private var count = 0
    private val ready = ArrayDeque<ByteArray>()

    fun reset() {
        started = false; rateBits = 0; outputTiming = 0; outputTimingValid = false; prevFrameTime = 0; prevFrameTimeValid = false
        matFrameSize = 0; prevMatFrameSize = 0; padding = 0; outputTimeOffset = 0
        count = 0
        ready.clear()
    }

    /** The next finished block, heading included; null when there's none. */
    fun next(): ByteArray? = ready.removeFirstOrNull()

    /** Adds one access unit: [size] bytes of [d] from [at]. False when it's left out: nothing starts before a unit with a full heading. */
    fun add(d: ByteArray, at: Int, size: Int): Boolean {
        if (size < 10) return false
        val major = u32(d, at + 4) == MAJOR_SYNC
        var timing = -1
        if (major) {
            rateBits = (d[at + 8].toInt() and 0xff) shr 4
            timing = restartTiming(d, at, size)
        } else if (!prevFrameTimeValid) return false

        val frameTime = u16(d, at + 2)
        val samples = 40 shl (rateBits and 7)
        val perSample = 64 shr (rateBits and 7)
        var space = 0

        outputTiming = (outputTiming + samples) and 0xffff
        if (timing >= 0) {
            // Two versions of a film joined in one file: the timing jumps, and the room kept for it is carried over.
            if (outputTimingValid && timing != outputTiming) {
                prevFrameTimeValid = false
                space = samples * perSample
                val offset = ahead(timing, samples, frameTime)
                if (outputTimeOffset >= offset) padding += (outputTimeOffset - offset) * perSample
            }
            outputTiming = timing
            outputTimingValid = true
        }

        if (prevFrameTimeValid) space = ((frameTime - prevFrameTime) and 0xffff) * perSample
        if (space < prevMatFrameSize) space = (prevMatFrameSize + perSample - 1) / perSample * perSample
        padding += space - prevMatFrameSize
        // A jump this big is a skip or a damaged file, not a pause: start over at the next full heading.
        if (padding > BLOCK * 5) {
            val done = ready.toList()
            reset()
            started = true
            ready.addAll(done)
            return false
        }
        if (outputTimingValid) outputTimeOffset = ahead(outputTiming, samples, frameTime)
        prevFrameTime = frameTime
        prevFrameTimeValid = true

        if (count == 0) {
            heading()
            if (!started) { started = true; matFrameSize = START.size }
        }
        while (padding > 0) {
            pad()
            if (count == BLOCK) { finish(); heading() }
        }
        var left = fill(d, at, size)
        if (left > 0 || count == BLOCK) {
            finish()
            if (left > 0) { heading(); left = fill(d, at + size - left, left) }
        }
        prevMatFrameSize = matFrameSize
        matFrameSize = 0
        return true
    }

    /** How far a unit's output is ahead of its own time. */
    private fun ahead(output: Int, samples: Int, frameTime: Int): Int {
        var prev = (output - samples) and 0xffff
        if (prev < frameTime) prev += 0x10000
        return prev - frameTime
    }

    /** The output time in a full heading's restart header; -1 without one. */
    private fun restartTiming(d: ByteArray, at: Int, size: Int): Int {
        if (size < 32) return -1
        var heading = 28
        if (d[at + 29].toInt() and 1 != 0) heading += 2 + ((d[at + 30].toInt() and 0xff) shr 4) * 2
        if (heading > size) return -1
        // From the format sync (4 bytes in): 32 + 4 (rate) + 92 bits of channel details and flags, then the number of streams.
        var bit = (at + 4) * 8 + 128
        val end = (at + size) * 8
        fun read(n: Int): Int { var r = 0; repeat(n) { r = (r shl 1) or (if (bit < end) (d[bit shr 3].toInt() shr (7 - (bit and 7))) and 1 else 0); bit++ }; return r }
        val streams = read(4)
        bit += 4 + (heading - 17) * 8
        repeat(streams) { val extra = read(1); bit += 15; if (extra == 1) bit += 16 }
        if (streams == 0 || read(1) == 0 || read(1) == 0) return -1
        bit += 14
        return read(16)
    }

    private fun heading() {
        block = ByteArray(BLOCK)
        START.copyInto(block, HEADING)
        val size = HEADING + START.size
        count = size
        matFrameSize += size
        if (padding > 0) {
            if (padding > size) { padding -= size; matFrameSize = 0 }
            else { matFrameSize = size - padding; padding = 0 }
        }
    }

    private fun pad() {
        val left = fill(null, 0, padding)
        if (left >= 0) { padding = left; matFrameSize = 0 } else { padding = 0; matFrameSize = -left }
    }

    private fun append(d: ByteArray?, at: Int, size: Int) {
        d?.copyInto(block, count, at, at + size)
        matFrameSize += size
        count += size
    }

    /** What didn't fit; less than 0 when the block's own markers took more than the padding asked for. [d] null: padding. */
    private fun fill(d: ByteArray?, at: Int, size: Int): Int {
        if (count >= LIMIT) return size
        if (count <= MIDDLE_AT && count + size > MIDDLE_AT) {
            val before = MIDDLE_AT - count
            append(d, at, before)
            var left = size - before
            append(MIDDLE, 0, MIDDLE.size)
            if (d == null) left -= MIDDLE.size
            return if (left > 0) fill(d, at + before, left) else left
        }
        if (count + size >= LIMIT) {
            val before = LIMIT - count
            append(d, at, before)
            append(END, 0, END.size)
            return size - before - if (d == null) END.size else 0
        }
        append(d, at, size)
        return 0
    }

    /** The heading goes on, and the bytes swap places in pairs: receivers read this as 16-bit numbers. */
    private fun finish() {
        val b = block
        var i = HEADING
        while (i < BLOCK) { val x = b[i]; b[i] = b[i + 1]; b[i + 1] = x; i += 2 }
        IEC.copyInto(b)
        ready.addLast(b)
        count = 0
    }

    companion object {
        /** A block: 20 ms at 48 kHz and its multiples. */
        const val BLOCK = 61_440
        private const val HEADING = 8
        private const val LIMIT = BLOCK - 24
        private const val MIDDLE_AT = 30_708 + HEADING
        private const val MAJOR_SYNC = 0xf8726fba.toInt()

        private fun bytes(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }
        private val START = bytes(0x07, 0x9E, 0x00, 0x03, 0x84, 0x01, 0x01, 0x01, 0x80, 0x00, 0x56, 0xA5, 0x3B, 0xF4, 0x81, 0x83, 0x49, 0x80, 0x77, 0xE0)
        private val MIDDLE = bytes(0xC3, 0xC1, 0x42, 0x49, 0x3B, 0xFA, 0x82, 0x83, 0x49, 0x80, 0x77, 0xE0)
        private val END = bytes(0xC3, 0xC2, 0xC0, 0xC4, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0x97, 0x11, 0, 0, 0, 0, 0, 0, 0, 0)
        /** 0xF872, 0x4E1F, kind 0x16 (TrueHD), 61,424 bytes; each low byte first. */
        private val IEC = bytes(0x72, 0xF8, 0x1F, 0x4E, 0x16, 0x00, 0xF0, 0xEF)

        private fun u16(d: ByteArray, at: Int) = ((d[at].toInt() and 0xff) shl 8) or (d[at + 1].toInt() and 0xff)
        private fun u32(d: ByteArray, at: Int) = (u16(d, at) shl 16) or u16(d, at + 2)

        /** An access unit's length, from its first two bytes. */
        fun unitSize(d: ByteArray, at: Int): Int = (u16(d, at) and 0x0fff) * 2
        /** How fast the blocks go out, for the film's own [rate]. */
        fun lineRate(rate: Int): Int = if (rate > 0 && rate % 44_100 == 0) 176_400 else 192_000
    }
}
