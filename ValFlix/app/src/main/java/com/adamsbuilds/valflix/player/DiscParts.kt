package com.adamsbuilds.valflix.player

import com.adamsbuilds.valflix.core.AppLog
import com.adamsbuilds.valflix.core.Http
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Request
import java.util.concurrent.TimeUnit

/**
 * Blu-ray discs with the movie split over several files. The disc's playlists (BDMV/PLAYLIST/00800.mpls) say
 * which files make up the movie and in what order; the links to all of them are gathered when the movie's
 * link is made ([find]), and the player joins them up.
 */
object DiscParts {
    /** A piece of the movie: its link and how long it is. */
    data class Part(val url: String, val ms: Long)
    /** A line of a playlist: the file's number ("00042") and how long it plays. */
    data class Item(val clip: String, val ms: Long)

    /** The pieces of the disc last picked, in order; empty when the movie is one file, or they couldn't be found. */
    @Volatile var parts: List<Part> = emptyList()
        private set

    private const val MOST = 40

    fun reset() { parts = emptyList() }

    /** Looks for the other pieces when the disc's biggest file, [picked], isn't clearly the whole movie. */
    suspend fun <T> find(files: List<T>, name: (T) -> String, size: (T) -> Long, picked: T, linkOf: suspend (T) -> String?) {
        val folder = name(picked).substringBeforeLast('/', "")
        if (!folder.endsWith("STREAM", true)) return
        val streams = files.filter { BluRay.isDiscFile(name(it)) && name(it).substringBeforeLast('/', "") == folder }
        // Extras are small next to a movie in one file: nothing to look for, and no waiting.
        val second = streams.filter { it != picked }.maxOfOrNull(size) ?: return
        if (second < size(picked) / 10) return
        val lists = files.filter { name(it).substringBeforeLast('/', "").equals(folder.dropLast("STREAM".length) + "PLAYLIST", true) && name(it).endsWith(".mpls", true) }
            .sortedByDescending(size).take(6)
        val gate = Semaphore(4)
        val found = withTimeoutOrNull(20_000L) {
            coroutineScope {
                val read = lists.map { f -> async { gate.withPermit { runCatching { linkOf(f)?.let { fetch(it) } }.getOrNull()?.let(::parse) } } }.awaitAll().filterNotNull()
                val items = movie(read, clip(name(picked)))
                if (items == null || items.size < 2) return@coroutineScope emptyList()
                if (items.size > MOST) { AppLog.i("resolve", "disc: the movie is in ${items.size} pieces, too many to join"); return@coroutineScope emptyList() }
                val byClip = streams.associateBy { clip(name(it)) }
                val links = items.map { i -> async { gate.withPermit { byClip[i.clip]?.let { runCatching { linkOf(it) }.getOrNull() }?.takeIf { it.startsWith("http") } } } }.awaitAll()
                if (links.any { it == null }) { AppLog.i("resolve", "disc: the movie is in ${items.size} pieces, and ${links.count { it == null }} have no link"); return@coroutineScope emptyList() }
                items.mapIndexed { i, item -> Part(links[i]!!, item.ms) }
            }
        }
        parts = found.orEmpty()
        AppLog.i("resolve", if (parts.isEmpty()) "disc: playing its biggest file (${lists.size} playlists looked at)" else "disc: the movie is in ${parts.size} pieces, joined (${parts.sumOf { it.ms } / 60_000} min)")
    }

    private fun clip(path: String) = path.substringAfterLast('/').substringBeforeLast('.')

    private suspend fun fetch(url: String): ByteArray? = withContext(Dispatchers.IO) {
        val client = Http.client.newBuilder().callTimeout(8, TimeUnit.SECONDS).build()
        client.newCall(Request.Builder().url(url).header("User-Agent", Http.USER_AGENT).build()).execute().use { r ->
            if (!r.isSuccessful) null else r.body?.byteStream()?.let { s ->
                val out = java.io.ByteArrayOutputStream(); val b = ByteArray(8192)
                while (out.size() < 1_000_000) { val n = s.read(b); if (n < 0) break; out.write(b, 0, n) }
                out.toByteArray()
            }
        }
    }

    /** The movie's playlist: the longest with [clip] in it that plays nothing twice (menus loop; decoys repeat). */
    fun movie(lists: List<List<Item>>, clip: String): List<Item>? =
        lists.filter { l -> l.any { it.clip == clip } && l.distinctBy { it.clip }.size == l.size }.maxByOrNull { l -> l.sumOf { it.ms } }

    /** Reads a playlist (.mpls). */
    fun parse(b: ByteArray): List<Item> {
        fun u16(i: Int) = (b[i].toInt() and 0xFF) shl 8 or (b[i + 1].toInt() and 0xFF)
        fun u32(i: Int) = (u16(i).toLong() shl 16) or u16(i + 2).toLong()
        return runCatching {
            if (String(b, 0, 4, Charsets.US_ASCII) != "MPLS") return emptyList()
            // Length (4), reserved (2), how many (2), sub paths (2); then each: length (2), file (5), kind (4), flags (2), clock (1), in (4), out (4).
            var i = u32(8).toInt()
            val count = u16(i + 6)
            i += 10
            List(count) {
                val item = Item(String(b, i + 2, 5, Charsets.US_ASCII), (u32(i + 18) - u32(i + 14)).coerceAtLeast(0) / 45)
                i += 2 + u16(i)
                item
            }
        }.getOrDefault(emptyList())
    }

    /** The pieces as one link for the backup player (mpv's edit list; each link's length goes before it). */
    fun joined(parts: List<Part>): String = "edl://" + parts.joinToString(";") { "%${it.url.toByteArray().size}%${it.url}" }
}
