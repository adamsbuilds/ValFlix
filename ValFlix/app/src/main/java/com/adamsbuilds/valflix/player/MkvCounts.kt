package com.adamsbuilds.valflix.player

import com.adamsbuilds.valflix.core.Http
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Request
import java.util.concurrent.TimeUnit

/**
 * How many lines each track of an MKV has, from the statistics most MKVs carry in their tags: tells a forced
 * subtitle track (a few lines) from a full one when neither is named. Reads the start of the file and its
 * tags (two small requests), not the video.
 */
object MkvCounts {
    private const val PIECE = 512 * 1024

    /** Track number -> count; empty when the file doesn't say, or isn't an MKV. */
    suspend fun of(url: String, userAgent: String, headers: Map<String, String> = emptyMap()): Map<Int, Int> = withContext(Dispatchers.IO) {
        runCatching {
            val client = Http.client.newBuilder().callTimeout(12, TimeUnit.SECONDS).build()
            fun piece(from: Long): ByteArray? {
                val req = Request.Builder().url(url).header("User-Agent", userAgent).header("Range", "bytes=$from-${from + PIECE - 1}")
                headers.forEach { (k, v) -> req.header(k, v) }
                return client.newCall(req.build()).execute().use { r ->
                    if (r.code != 206) return null
                    val buf = ByteArray(PIECE)
                    var n = 0
                    r.body?.byteStream()?.use { s -> while (n < buf.size) { val k = s.read(buf, n, buf.size - n); if (k < 0) break; n += k } }
                    buf.copyOf(n)
                }
            }
            val head = head(piece(0) ?: return@runCatching emptyMap()) ?: return@runCatching emptyMap()
            head.counts.ifEmpty { head.tagsAt?.let { at -> piece(at)?.let { tags(it, head.numbers) } }.orEmpty() }
        }.getOrDefault(emptyMap())
    }

    /** [numbers]: track id -> track number. [tagsAt]: where the tags are. [counts]: when they were in the start already. */
    class Head(val numbers: Map<Long, Int>, val tagsAt: Long?, val counts: Map<Int, Int>)

    private class El(val id: Long, val from: Int, val to: Int, val whole: Boolean)

    /** The elements between [from] and [to]; the last may be cut off by the end of what was read. */
    private fun children(b: ByteArray, from: Int, to: Int): List<El> {
        val out = mutableListOf<El>()
        var i = from
        while (i < to) {
            val idLen = Integer.numberOfLeadingZeros(b[i].toInt() and 0xFF) - 23
            if (idLen !in 1..4 || i + idLen >= to) break
            var id = 0L
            repeat(idLen) { id = id shl 8 or (b[i + it].toLong() and 0xFF) }
            i += idLen
            val sizeLen = Integer.numberOfLeadingZeros(b[i].toInt() and 0xFF) - 23
            if (sizeLen !in 1..8 || i + sizeLen > to) break
            var size = (b[i].toLong() and 0xFF) and ((1L shl (8 - sizeLen)) - 1)
            for (k in 1 until sizeLen) size = size shl 8 or (b[i + k].toLong() and 0xFF)
            i += sizeLen
            val unknown = size == (1L shl (7 * sizeLen)) - 1
            val end = if (unknown) to.toLong() else i + size
            out += El(id, i, minOf(end, to.toLong()).toInt(), !unknown && end <= to)
            if (end >= to) break
            i = end.toInt()
        }
        return out
    }

    private fun num(b: ByteArray, e: El): Long { var v = 0L; for (i in e.from until e.to) v = v shl 8 or (b[i].toLong() and 0xFF); return v }
    private fun text(b: ByteArray, e: El) = String(b, e.from, e.to - e.from, Charsets.UTF_8).trimEnd('\u0000')

    /** Reads the start of a file. Null when it isn't an MKV. */
    fun head(b: ByteArray): Head? {
        val top = children(b, 0, b.size)
        if (top.firstOrNull()?.id != 0x1A45DFA3L) return null
        val segment = top.firstOrNull { it.id == 0x18538067L } ?: return null
        val parts = children(b, segment.from, segment.to)
        val numbers = parts.firstOrNull { it.id == 0x1654AE6BL }?.let { t ->
            children(b, t.from, t.to).filter { it.id == 0xAEL }.mapNotNull { e ->
                val f = children(b, e.from, e.to)
                val uid = f.firstOrNull { it.id == 0x73C5L }?.let { num(b, it) } ?: return@mapNotNull null
                val n = f.firstOrNull { it.id == 0xD7L }?.let { num(b, it) } ?: return@mapNotNull null
                uid to n.toInt()
            }.toMap()
        }.orEmpty()
        val at = parts.filter { it.id == 0x114D9B74L }.flatMap { children(b, it.from, it.to) }.filter { it.id == 0x4DBBL }.firstNotNullOfOrNull { s ->
            val f = children(b, s.from, s.to)
            if (f.firstOrNull { it.id == 0x53ABL }?.let { num(b, it) } != 0x1254C367L) null
            else f.firstOrNull { it.id == 0x53ACL }?.let { segment.from + num(b, it) }
        }
        val here = parts.firstOrNull { it.id == 0x1254C367L && it.whole }
        return Head(numbers, at, here?.let { counts(b, it, numbers) }.orEmpty())
    }

    /** Reads the tags, from a piece of the file starting with them. */
    fun tags(b: ByteArray, numbers: Map<Long, Int>): Map<Int, Int> =
        children(b, 0, b.size).firstOrNull()?.takeIf { it.id == 0x1254C367L }?.let { counts(b, it, numbers) }.orEmpty()

    private fun counts(b: ByteArray, tags: El, numbers: Map<Long, Int>): Map<Int, Int> {
        val out = mutableMapOf<Int, Int>()
        for (tag in children(b, tags.from, tags.to).filter { it.id == 0x7373L }) {
            val f = children(b, tag.from, tag.to)
            val uid = f.firstOrNull { it.id == 0x63C0L }?.let { t -> children(b, t.from, t.to).firstOrNull { it.id == 0x63C5L }?.let { num(b, it) } } ?: continue
            val number = numbers[uid] ?: continue
            for (s in f.filter { it.id == 0x67C8L }) {
                val v = children(b, s.from, s.to)
                if (v.firstOrNull { it.id == 0x45A3L }?.let { text(b, it) }?.startsWith("NUMBER_OF_FRAMES") != true) continue
                v.firstOrNull { it.id == 0x4487L }?.let { text(b, it).toIntOrNull() }?.let { out[number] = it }
            }
        }
        return out
    }
}
