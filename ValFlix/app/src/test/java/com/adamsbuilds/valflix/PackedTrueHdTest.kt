package com.adamsbuilds.valflix

import com.adamsbuilds.valflix.player.PackedTrueHd
import com.adamsbuilds.valflix.player.TrueHdPacker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer

/** The packer itself was checked byte for byte against Kodi's and ffmpeg's; this keeps the shape and the timing. */
class PackedTrueHdTest {
    /** Access units of [size] bytes, 40 samples apart; the first of each 16 with a full heading. */
    private fun units(n: Int, from: Int = 0, size: Int = 400): ByteArray = ByteArray(n * size) { 0x55 }.also { d ->
        repeat(n) { i ->
            val at = i * size
            val t = ((from + i) * 40) and 0xffff
            d[at] = (size / 2 shr 8).toByte(); d[at + 1] = (size / 2).toByte()
            d[at + 2] = (t shr 8).toByte(); d[at + 3] = t.toByte()
            if ((from + i) % 16 == 0) intArrayOf(0xf8, 0x72, 0x6f, 0xba, 0).forEachIndexed { k, v -> d[at + 4 + k] = v.toByte() }
            // No restart header's timing.
            if ((from + i) % 16 == 0) for (k in 9 until 60) d[at + k] = 0
        }
    }

    @Test
    fun aBlockIsTwentyMilliseconds() {
        val p = TrueHdPacker()
        val d = units(240)
        var blocks = 0
        repeat(240) { i ->
            assertTrue(p.add(d, i * 400, 400))
            while (true) {
                val b = p.next() ?: break
                blocks++
                assertEquals(61_440, b.size)
                assertEquals(listOf(0x72, 0xF8, 0x1F, 0x4E, 0x16, 0x00, 0xF0, 0xEF), b.take(8).map { it.toInt() and 0xff })
                // The start code, swapped in pairs.
                assertEquals(listOf(0x9E, 0x07, 0x03, 0x00), b.slice(8..11).map { it.toInt() and 0xff })
            }
        }
        assertTrue("$blocks", blocks in 9..10)
    }

    @Test
    fun waitsForAFullHeading() {
        val p = TrueHdPacker()
        val d = units(4, from = 3)
        repeat(4) { assertFalse(p.add(d, it * 400, 400)) }
        assertNull(p.next())
    }

    @Test
    fun timesFollowTheFilm() {
        val p = PackedTrueHd().apply { start(48_000) }
        val times = ArrayList<Long>()
        // 1 second, 16 units (13.3 ms) at a time, from 10 minutes in.
        repeat(75) { k ->
            p.take(ByteBuffer.wrap(units(16, from = k * 16)), 600_000_000L + k * 13_333L)
            assertTrue(p.taken)
            while (true) { val b = p.first() ?: break; assertTrue(b.data.isDirect); assertEquals(61_440, b.data.remaining()); times += b.timeUs; p.sent() }
            p.done()
        }
        // An empty one first, then every 20 ms.
        assertEquals(599_980_000L, times[0])
        times.drop(1).forEachIndexed { i, t -> assertEquals(600_000_000L + i * 20_000L, t) }
        assertTrue("${times.size}", times.size in 49..51)
    }

    @Test
    fun aSkipStartsOver() {
        val p = PackedTrueHd().apply { start(48_000) }
        p.take(ByteBuffer.wrap(units(48)), 0L)
        assertNotNull(p.first())
        p.reset()
        assertNull(p.first())
        p.take(ByteBuffer.wrap(units(48, from = 1600)), 50_000_000L)
        assertEquals(49_980_000L, p.first()!!.timeUs)
    }

    @Test
    fun theLineRate() {
        assertEquals(192_000, TrueHdPacker.lineRate(48_000))
        assertEquals(192_000, TrueHdPacker.lineRate(192_000))
        assertEquals(176_400, TrueHdPacker.lineRate(44_100))
    }
}
