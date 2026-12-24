package com.adamsbuilds.valflix.player

import com.adamsbuilds.valflix.core.AppLog
import com.adamsbuilds.valflix.core.Http
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Request
import java.util.concurrent.TimeUnit

/**
 * The languages of a Blu-ray disc's tracks. The movie file doesn't have them (its tracks are only numbered);
 * the disc keeps them next to it, in a small file with the same number (BDMV/CLIPINF/00042.clpi for
 * BDMV/STREAM/00042.m2ts). The debrid's link to that file is noted when the movie's link is made ([find]).
 */
object DiscLanguages {
    /** Link to the language file of the disc file last picked, when there is one. */
    @Volatile var link: String? = null
        private set
    private var read: Pair<String, List<Stream>>? = null

    /** A track: its number in the movie file, the type of stream, and the language ("eng"). */
    data class Stream(val pid: Int, val type: Int, val language: String)

    fun reset() { link = null; DiscParts.reset() }

    /**
     * Notes the language file that goes with [picked], out of the torrent's [files] (never holds playback up for
     * long), and the movie's other pieces when the disc has it split over several files ([DiscParts], given [size]).
     */
    suspend fun <T> find(files: List<T>, name: (T) -> String, picked: T, size: ((T) -> Long)? = null, linkOf: suspend (T) -> String?) {
        val video = name(picked)
        if (!BluRay.isDiscFile(video)) return
        if (size != null) DiscParts.find(files, name, size, picked, linkOf)
        val number = video.substringAfterLast('/').substringBeforeLast('.')
        val file = files.filter { name(it).substringAfterLast('/').equals("$number.clpi", true) }.let { l ->
            l.firstOrNull { !name(it).contains("/backup/", true) } ?: l.firstOrNull()
        }
        link = if (file == null) null else withTimeoutOrNull(6_000L) { runCatching { linkOf(file) }.getOrNull() }?.takeIf { it.startsWith("http") }
        if (link == null) AppLog.i("resolve", "disc: ${if (file == null) "no language file" else "no link to its language file"}, so its tracks have no names")
    }

    /** The disc's sound and subtitle tracks, in order; empty when not known. Asks the network once: not on the main thread. */
    @Synchronized fun streams(): List<Stream> {
        val url = link ?: return emptyList()
        read?.let { (u, s) -> if (u == url) return s }
        val found = runCatching {
            val client = Http.client.newBuilder().callTimeout(6, TimeUnit.SECONDS).build()
            val req = Request.Builder().url(url).header("User-Agent", Http.USER_AGENT).header("Range", "bytes=0-65535").build()
            client.newCall(req).execute().use { r ->
                if (!r.isSuccessful) return@use emptyList()
                val buf = ByteArray(65536)
                var n = 0
                r.body?.byteStream()?.let { s -> while (n < buf.size) { val k = s.read(buf, n, buf.size - n); if (k < 0) break; n += k } }
                parse(buf.copyOf(n))
            }
        }.getOrDefault(emptyList())
        AppLog.i("player", "disc languages: " + found.joinToString { "${if (isSound(it)) "sound" else "subtitles"} ${it.language}" }.ifEmpty { "couldn't be read" })
        read = url to found
        return found
    }

    fun isSound(s: Stream) = s.type != 0x90

    /** The language of track [pid] of the movie file. */
    fun of(pid: Int?): String? = if (pid == null || link == null) null else streams().firstOrNull { it.pid == pid }?.language

    /** Reads a language file (.clpi). */
    fun parse(b: ByteArray): List<Stream> {
        fun u8(i: Int) = b[i].toInt() and 0xFF
        fun u16(i: Int) = u8(i) shl 8 or u8(i + 1)
        fun u32(i: Int) = u16(i) shl 16 or u16(i + 2)
        val out = mutableListOf<Stream>()
        runCatching {
            if (String(b, 0, 4, Charsets.US_ASCII) != "HDMV") return emptyList()
            // The programs: length (4), reserved (1), how many (1); each: start (4), id (2), streams (1), groups (1).
            var i = u32(12) + 5
            val programs = u8(i++)
            repeat(programs) {
                val count = u8(i + 6)
                i += 8
                repeat(count) {
                    val pid = u16(i)
                    val length = u8(i + 2)
                    val type = u8(i + 3)
                    // Sound: format and rate (1), language (3). Picture subtitles: language (3).
                    val at = when (type) { 0x03, 0x04, in 0x80..0x86, 0xA1, 0xA2 -> i + 5; 0x90 -> i + 4; else -> -1 }
                    if (at > 0) {
                        val lang = String(b, at, 3, Charsets.US_ASCII).lowercase()
                        if (lang.all { it in 'a'..'z' }) out += Stream(pid, type, lang)
                    }
                    i += 3 + length
                }
            }
        }
        return out
    }
}
