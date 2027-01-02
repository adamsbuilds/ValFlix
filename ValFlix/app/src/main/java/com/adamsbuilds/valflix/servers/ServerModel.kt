package com.adamsbuilds.valflix.servers

import com.adamsbuilds.valflix.core.objects
import com.adamsbuilds.valflix.core.str
import com.adamsbuilds.valflix.scrape.AddonFailed
import com.adamsbuilds.valflix.scrape.NameSearch
import com.adamsbuilds.valflix.scrape.Release
import com.adamsbuilds.valflix.scrape.ScrapeQuery
import org.json.JSONArray
import org.json.JSONObject

enum class ServerKind(val id: String, val label: String) {
    PLEX("plex", "Plex"), JELLYFIN("jellyfin", "Jellyfin"), EMBY("emby", "Emby");

    companion object { fun of(id: String): ServerKind? = entries.firstOrNull { it.id == id } }
}

/** One way to reach a server. */
data class Address(val url: String, val local: Boolean = false, val relay: Boolean = false) {
    val secure: Boolean get() = url.startsWith("https://", true)
    /** "secure remote", "http local"… for the log and the test. */
    val label: String get() = (if (secure) "secure " else "http ") + if (relay) "relay" else if (local) "local" else "remote"
    /** Lower is tried first: secure ones, then plain http, and Plex's relay (slow) last. */
    val rank: Int get() = when { relay -> 4; secure -> if (local) 0 else 1; else -> if (local) 2 else 3 }
}

/** A Plex, Jellyfin or Emby server you added (its sign-in is kept apart, encrypted). */
data class Server(
    val id: String,
    val kind: ServerKind,
    val name: String,
    /** The server's own id, so a sign-in is only ever sent to the server it's for. */
    val machineId: String,
    val userId: String = "",
    val addresses: List<Address> = emptyList(),
    val on: Boolean = true,
    /** Plex: yours, or shared with you. */
    val owned: Boolean = true,
    val version: String = "",
    /** Libraries turned off, by id. */
    val skip: Set<String> = emptySet(),
    /** Your own name for it (Settings › My servers › Rename); blank = the server's. */
    val custom: String = "",
) {
    val tokenKey: String get() = "server.$id.token"

    fun json(): JSONObject = JSONObject().put("id", id).put("kind", kind.id).put("name", name).put("machine", machineId).put("user", userId)
        .put("on", on).put("owned", owned).put("version", version).put("skip", JSONArray(skip.toList())).put("custom", custom)
        .put("addresses", JSONArray(addresses.map { JSONObject().put("url", it.url).put("local", it.local).put("relay", it.relay) }))

    companion object {
        fun read(o: JSONObject): Server? {
            val kind = ServerKind.of(o.optString("kind")) ?: return null
            val id = o.str("id") ?: return null
            return Server(
                id, kind, o.str("name") ?: kind.label, o.optString("machine"), o.optString("user"),
                o.optJSONArray("addresses")?.objects().orEmpty().mapNotNull { a -> a.str("url")?.let { Address(it, a.optBoolean("local"), a.optBoolean("relay")) } },
                o.optBoolean("on", true), o.optBoolean("owned", true), o.optString("version"),
                o.optJSONArray("skip")?.let { a -> (0 until a.length()).map { a.optString(it) }.toSet() }.orEmpty(),
                o.optString("custom"),
            )
        }

        /** The same server always gets the same id. */
        fun idFor(kind: ServerKind, machineId: String): String =
            kind.id.take(1) + (machineId.hashCode().toLong() and 0xffffffffL).toString(16)
    }
}

/** Why a server couldn't help, in a few words for the source list and the log. */
class ServerProblem(why: String, val code: Int = 0) : AddonFailed(why)

data class Library(val id: String, val name: String, val shows: Boolean, val movies: Boolean)

/** One movie or show in a server's library, as kept on the device. */
data class Entry(val show: Boolean, val item: String, val tmdb: Int, val imdb: String, val title: String, val year: Int, val added: Long) {
    fun line(): String = listOf(if (show) "s" else "m", item, tmdb, imdb, year, added, title.replace('\t', ' ').replace('\n', ' ')).joinToString("\t")

    companion object {
        fun read(line: String): Entry? {
            val p = line.split('\t', limit = 7)
            if (p.size < 7) return null
            return Entry(p[0] == "s", p[1], p[2].toIntOrNull() ?: 0, p[3], p[6], p[4].toIntOrNull() ?: 0, p[5].toLongOrNull() ?: 0)
        }
    }
}

data class ServerSeason(val number: Int, val id: String)
data class ServerSub(val path: String, val label: String)

/** One playable file. [path] is its address on the server, without the server or the sign-in. */
data class ServerFile(
    val item: String,
    val media: String,
    val name: String,
    val path: String,
    val bytes: Long,
    val quality: String,
    val tags: List<String>,
    val subs: List<ServerSub> = emptyList(),
    /** A video split over several files: only the first can be played. */
    val parts: Int = 1,
)

data class ServerEpisode(val season: Int, val number: Int, val item: String, val files: List<ServerFile>)

/** Where a source plays from. */
data class ServerRef(val server: String, val kind: ServerKind, val file: ServerFile)

/** Finding a title in a server's library. Pure, so it can be tested. */
object ServerMatch {
    /** What matched, and how ("TMDb id", "IMDb id", "name and year"). */
    fun find(all: Collection<Entry>, q: ScrapeQuery): Pair<List<Entry>, String> {
        val kind = all.filter { it.show != q.isMovie }
        if (q.tmdbId > 0) kind.filter { it.tmdb == q.tmdbId }.takeIf { it.isNotEmpty() }?.let { return it to "TMDb id" }
        if (q.imdbId.isNotBlank()) kind.filter { it.imdb.equals(q.imdbId, true) }.takeIf { it.isNotEmpty() }?.let { return it to "IMDb id" }
        // Only ones the server has no ids for: one with another id is another title.
        val names = named(q)
        val byName = kind.filter { it.tmdb == 0 && it.imdb.isBlank() && NameSearch.clean(it.title) in names && it.year > 0 && q.year > 0 && kotlin.math.abs(it.year - q.year) <= 1 }
        return byName to if (byName.isEmpty()) "nothing" else "name and year"
    }

    /** Titles there by this name with other ids (for the log: a wrong match on the server looks like this). */
    fun sameName(all: Collection<Entry>, q: ScrapeQuery): List<Entry> = named(q).let { names -> all.filter { it.show != q.isMovie && NameSearch.clean(it.title) in names } }

    private fun named(q: ScrapeQuery) = (listOf(q.title) + q.aliases).map { NameSearch.clean(it) }.filter { it.isNotBlank() }.toSet()

    /** The episode asked for; for anime kept as one long season, by its number from the start of the show. */
    fun episode(all: List<ServerEpisode>, q: ScrapeQuery): List<ServerEpisode> {
        val exact = all.filter { it.season == q.season && it.number == q.episode }
        if (exact.isNotEmpty() || !q.isAnime || q.absoluteEpisode == null) return exact
        return if (all.map { it.season }.filter { it > 0 }.distinct() == listOf(1)) all.filter { it.season == 1 && it.number == q.absoluteEpisode } else emptyList()
    }
}

/** What a file is, from what the server says about it and, for what it doesn't, its name. Pure. */
object FileFacts {
    fun quality(width: Int, height: Int, name: String): String = when {
        width >= 3200 || height >= 1700 -> "4K"
        width >= 1700 || height >= 900 -> "1080p"
        width >= 1100 || height >= 650 -> "720p"
        width > 0 || height > 0 -> "SD"
        else -> Release.quality(name)
    }

    private val videoTags = setOf("AVC", "HEVC", "AV1")
    private val hdrTags = setOf("DV", "HDR", "HDR10+", "SDR")
    private val audioTags = setOf("ATMOS", "TRUEHD", "DD+", "DD", "AAC", "FLAC", "OPUS", "DTS-X", "DTS-HD MA", "DTS-HD", "DTS")
    private val channelTags = setOf("7.1", "5.1", "2.0")

    /** [hdr]: null when the server doesn't say. [audioText]: its words about the audio ("TrueHD Atmos 7.1"). */
    fun tags(name: String, video: String, hdr: List<String>?, audio: String, audioText: String, channels: Int): List<String> {
        val named = Release.tags(name)
        val v = when (video.lowercase()) { "hevc", "h265" -> "HEVC"; "h264", "avc" -> "AVC"; "av1" -> "AV1"; else -> null }
        val text = audioText.lowercase()
        val a = when (audio.lowercase()) {
            "truehd", "mlp" -> "TRUEHD"
            "eac3" -> "DD+"
            "ac3" -> "DD"
            "aac" -> "AAC"
            "flac" -> "FLAC"
            "opus" -> "OPUS"
            "dca", "dts", "dca-ma", "dts-hd", "dtshd" -> when {
                "dts:x" in text || "dts-x" in text -> "DTS-X"
                audio.equals("dca-ma", true) || "ma" in text.split(Regex("[^a-z]")) -> "DTS-HD MA"
                "hd" in text.split(Regex("[^a-z]")) -> "DTS-HD"
                else -> "DTS"
            }
            else -> null
        }
        val ch = when { channels >= 8 -> "7.1"; channels == 6 -> "5.1"; channels == 2 -> "2.0"; else -> null }
        val out = named.filter { t ->
            !(v != null && t in videoTags) && !(hdr != null && t in hdrTags) && !(a != null && t in audioTags) && !(ch != null && t in channelTags)
        }.toMutableList()
        hdr?.let { out += it }
        // Plex calls HDR10+ plain HDR: the file's name knows better.
        if (hdr != null && "HDR" in hdr && "HDR10+" in named) out += "HDR10+"
        v?.let { out += it }
        if (a != null && ("atmos" in text || "ATMOS" in named)) out += "ATMOS"
        a?.let { out += it }
        ch?.let { out += it }
        return out.distinct()
    }

    /** A file's own name out of a full path, Windows or not. */
    fun base(path: String): String = path.substringAfterLast('/').substringAfterLast('\\')
}

/** Server addresses: what was typed, what's private, and how they're shown in a log. Pure. */
object ServerAddress {
    /** On a home network (or a private one like Tailscale), where plain http is normal. */
    fun isPrivate(host: String): Boolean {
        val h = host.lowercase().trim('[', ']')
        if (h == "localhost" || '.' !in h && ':' !in h || h.endsWith(".local") || h.endsWith(".lan") || h.endsWith(".home") || h.endsWith(".internal")) return true
        if (h.startsWith("fd") && ':' in h || h.startsWith("fe80:")) return true
        val p = h.split('.').map { it.toIntOrNull() ?: return false }
        if (p.size != 4) return false
        return p[0] == 10 || p[0] == 127 || p[0] == 192 && p[1] == 168 || p[0] == 172 && p[1] in 16..31 || p[0] == 169 && p[1] == 254 || p[0] == 100 && p[1] in 64..127
    }

    fun host(url: String): String = url.substringAfter("://").substringBefore('/').substringBefore('?').substringAfterLast('@').let {
        if (it.startsWith("[")) it.substringBefore(']') + "]" else it.substringBefore(':')
    }
    private fun port(url: String): String = url.substringAfter("://").substringBefore('/').substringAfterLast('@').substringAfterLast(']').substringAfter(':', "")

    /** The addresses to try for what someone typed: as it is, or with what they left out filled in. */
    fun candidates(typed: String): List<String> {
        var t = typed.trim().trimEnd('/')
        if (t.isBlank() || ' ' in t) return emptyList()
        // Copied from the browser: only the part before the web page.
        t = t.substringBefore("/web/").substringBefore("/#").removeSuffix("/web").trimEnd('/')
        if (t.endsWith("/emby", true)) t = t.dropLast(5)
        if (t.startsWith("http://", true) || t.startsWith("https://", true)) return listOf(t)
        if ("://" in t) return emptyList()
        val rest = "http://$t"
        val noPort = port(rest).isBlank()
        return if (isPrivate(host(rest))) listOfNotNull(if (noPort && '/' !in t) "http://$t:8096" else null, "http://$t", "https://$t")
        else listOf("https://$t", "http://$t")
    }

    /** "207.58.x.x", "pl….org": enough to tell addresses apart in a log, not enough to find the server. */
    fun mask(host: String): String {
        val h = host.lowercase()
        if (isPrivate(h)) return h
        Regex("""^(\d+)-(\d+)-\d+-\d+\.[0-9a-z]+\.plex\.direct$""").find(h)?.let { return "${it.groupValues[1]}-${it.groupValues[2]}-x-x.plex.direct" }
        if (h.endsWith(".plex.direct")) return "ipv6.plex.direct"
        val p = h.split('.')
        if (p.size == 4 && p.all { it.toIntOrNull() != null }) return "${p[0]}.${p[1]}.x.x"
        if (':' in h) return "ipv6"
        return h.take(2) + "…." + p.last()
    }

    fun forLog(url: String): String = mask(host(url)) + port(url).let { if (it.isBlank()) "" else ":$it" }
}
