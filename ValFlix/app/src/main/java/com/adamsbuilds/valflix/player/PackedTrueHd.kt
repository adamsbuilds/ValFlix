package com.adamsbuilds.valflix.player

import java.nio.ByteBuffer
import java.nio.ByteOrder

/** TrueHD as the player hands it over, a few access units at a time, turned into timed blocks ([TrueHdPacker]) for the sound output. */
class PackedTrueHd {
    class Block(val data: ByteBuffer, val timeUs: Long)

    private val packer = TrueHdPacker()
    private val blocks = ArrayDeque<Block>()
    private var rate = 48_000
    private var startUs = NONE
    private var made = 0L
    /** The buffer being worked on is in the packer already: what's left is for its blocks to go out. */
    var taken = false
        private set

    fun start(sampleRate: Int) { rate = sampleRate; reset() }

    fun reset() { packer.reset(); blocks.clear(); startUs = NONE; made = 0; taken = false }

    fun first(): Block? = blocks.firstOrNull()
    fun sent() { blocks.removeFirst() }
    /** The buffer is done with; the next one is new. */
    fun done() { taken = false }

    /** Everything in [buffer], whose sound starts at [timeUs]. */
    fun take(buffer: ByteBuffer, timeUs: Long) {
        taken = true
        val d = ByteArray(buffer.remaining()).also { buffer.duplicate().get(it) }
        // An access unit is 1/1200 s (40 samples at 48 kHz, 80 at 96 kHz), a little longer in the 44.1 kHz family.
        val unitUs = if (TrueHdPacker.lineRate(rate) == 176_400) 40e6 / 44_100 else 40e6 / 48_000
        val blockUs = TrueHdPacker.BLOCK / 16 * 1e6 / TrueHdPacker.lineRate(rate)
        var at = 0
        var n = 0
        while (at + 4 <= d.size) {
            val size = TrueHdPacker.unitSize(d, at)
            if (size < 4 || at + size > d.size) break
            val now = timeUs + (n * unitUs).toLong()
            if (packer.add(d, at, size) && startUs == NONE) {
                startUs = now
                made = 0
                // The player fades the first moment of a new output in, which would break a block: an empty one takes it.
                blocks.addLast(Block(buffer(ByteArray(TrueHdPacker.BLOCK)), (now - blockUs.toLong()).coerceAtLeast(0)))
            }
            while (true) {
                val b = packer.next() ?: break
                var t = startUs + (made * blockUs).toLong()
                // The film's own times have moved away from the count (a gap in the file): they're what the picture goes by.
                if (kotlin.math.abs(now - blockUs.toLong() - t) > 250_000) { startUs = now - blockUs.toLong(); made = 0; t = startUs }
                made++
                blocks.addLast(Block(buffer(b), t))
            }
            at += size
            n++
        }
    }

    private fun buffer(b: ByteArray): ByteBuffer = ByteBuffer.allocateDirect(b.size).order(ByteOrder.nativeOrder()).put(b).also { it.flip() }

    private companion object { const val NONE = Long.MIN_VALUE }
}
