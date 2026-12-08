package com.adamsbuilds.valflix.scrape

import com.adamsbuilds.valflix.core.AppLog

import com.adamsbuilds.valflix.core.Http
import com.adamsbuilds.valflix.core.Prefs
import com.adamsbuilds.valflix.core.objects
import com.adamsbuilds.valflix.core.str
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.sync.withPermit
import org.json.JSONObject

data class ScrapeQuery(
    val imdbId: String,
    val isMovie: Boolean,
    val season: Int? = null,
    val episode: Int? = null,
    /** For the scrapers that search by name (Nyaa, The Pirate Bay, Easynews, Usenet…). */
    val title: String = "",
    val year: Int = 0,
    /** Other names it's released under (e.g. the original Japanese title in romaji). */
    val aliases: List<String> = emptyList(),
    /** Episode number counted from the start of the show, as anime releases often use. */
    val absoluteEpisode: Int? = null,
    val isAnime: Boolean = false,
)

/** Raw hit before filtering, mirroring Red Light's parsed stream dict. */
data class RawHit(
    val hash: String,
    val name: String,
    val sizeGb: Double,
    val seeders: Int,
    val fileIndex: Int?,
    val directUrl: String? = null,
    /** Direct links: the resolution the add-on states for this stream ("Transcode 720p"), over the file name's. */
    val qualityHint: String? = null,
    /** Direct links: what kind of stream this is ("Direct Play", "Transcode 720p"), shown as a tag. */
    val variant: String? = null,
    val subtitles: List<StreamSub> = emptyList(),
)

/** [byName]: results get Red Light's title check. [direct]: the job builds its own sources (Easynews, Usenet). */
private class Job(
    val name: String,
    val byName: Boolean = false,
    val direct: (suspend () -> List<Source>?)? = null,
    val run: suspend () -> List<RawHit> = { emptyList() },
    /** Look up the size of direct links the add-on didn't give one for. */
    val directSizes: Boolean = false,
)

enum class ScraperKind { STREMIO, ZILEAN, TORZ, NYAA, ANIMETOSHO, PIRATEBAY, TORRENTDOWNLOADS }

data class ScraperDef(
    val id: String,
    val name: String,
    val kind: ScraperKind,
    val instances: List<String>,
    val defaultOn: Boolean = true,
)

/** Same built-in scrapers and public instances Red Light uses. */
val BUILT_IN_SCRAPERS = listOf(
    ScraperDef("torrentio", "Torrentio", ScraperKind.STREMIO, listOf("https://torrentio.strem.fun")),
    ScraperDef("comet", "Comet", ScraperKind.STREMIO, listOf(
        "https://comet.feels.legal", "https://comet.stremio.ru", "https://cometfortheweebs.midnightignite.me")),
    ScraperDef("mediafusion", "MediaFusion", ScraperKind.STREMIO, listOf(
        "https://mediafusionfortheweebs.midnightignite.me", "https://mediafusion.elfhosted.com"), defaultOn = false),
    ScraperDef("zilean", "Zilean", ScraperKind.ZILEAN, listOf(
        "https://zilean.stremio.ru", "https://zileanfortheweebs.midnightignite.me"), defaultOn = false),
    ScraperDef("torz", "Torz", ScraperKind.TORZ, listOf(
        "https://stremthru.stremio.ru", "https://stremthru.13377001.xyz", "https://stremthrufortheweebs.midnightignite.me"), defaultOn = false),
    // Search by name, like Red Light's native indexers.
    ScraperDef("nyaa", "Nyaa", ScraperKind.NYAA, listOf("https://nyaa.si")),
    ScraperDef("animetosho", "AnimeTosho", ScraperKind.ANIMETOSHO, listOf("https://feed.animetosho.net")),
    ScraperDef("piratebay", "The Pirate Bay", ScraperKind.PIRATEBAY, listOf("https://apibay.org"), defaultOn = false),
    ScraperDef("torrentdownloads", "TorrentDownloads", ScraperKind.TORRENTDOWNLOADS, listOf("https://www.torrentdownloads.pro"), defaultOn = false),
)

/** Scrapers made for anime: by default they only run for anime. */
val ANIME_SCRAPERS = setOf("nyaa", "animetosho")

/** Nyaa's category choices (Red Light's nyaa.category setting). */
val NYAA_CATEGORIES = listOf("0_0" to "All categories", "1_2" to "Anime · English-translated", "1_0" to "Anime · all")

data class ScrapeStatus(val provider: String, val count: Int, val done: Boolean, val failed: Boolean = false)

class Scrapers(private val prefs: Prefs, val easynews: Easynews, val usenet: Usenet) {

    fun enabled(def: ScraperDef) = prefs.bool("scraper.${def.id}.on", def.defaultOn)

    /** Nyaa/AnimeTosho only run for anime unless this is turned off. */
    fun animeOnly(def: ScraperDef) = prefs.bool("scraper.${def.id}.anime_only", true)
    fun setAnimeOnly(def: ScraperDef, on: Boolean) = prefs.set("scraper.${def.id}.anime_only", on)
    var nyaaCategory: String
        get() = prefs.str("scraper.nyaa.category").ifBlank { "0_0" }
        set(v) = prefs.set("scraper.nyaa.category", v)
    fun setEnabled(def: ScraperDef, on: Boolean) = prefs.set("scraper.${def.id}.on", on)

    /** Index into def.instances, or instances.size for the custom URL. */
    fun instanceIndex(def: ScraperDef) = prefs.int("scraper.${def.id}.instance", 0)
    fun setInstanceIndex(def: ScraperDef, i: Int) = prefs.set("scraper.${def.id}.instance", i)
    fun customUrl(def: ScraperDef) = prefs.str("scraper.${def.id}.custom")
    fun setCustomUrl(def: ScraperDef, url: String) = prefs.set("scraper.${def.id}.custom", normalizeBase(url))

    fun baseUrl(def: ScraperDef): String {
        val i = instanceIndex(def)
        return if (i >= def.instances.size) customUrl(def).ifBlank { def.instances.first() }
        else def.instances.getOrElse(i) { def.instances.first() }
    }

    /** The name an add-on gives itself in its manifest ("Plexio"), looked up once and kept. */
    suspend fun addonName(base: String): String? {
        val key = "scraper.addon_name." + base.hashCode().toUInt().toString(16)
        prefs.str(key).takeIf { it.isNotBlank() }?.let { return it }
        val name = runCatching { Http.get("$base/manifest.json", timeoutSec = 6).obj()?.str("name") }.getOrNull()
            ?.trim()?.take(24)?.takeIf { it.isNotBlank() } ?: return null
        prefs.set(key, name)
        return name
    }

    private fun hostLabel(base: String): String? = runCatching {
        val host = java.net.URI(base).host ?: return null
        // A bare address (a server at home) says nothing; a domain's first part usually does.
        if (host.all { it.isDigit() || it == '.' || it == ':' }) null else host.substringBefore('.').uppercase()
    }.getOrNull()

    /**
     * Sizes for direct links that came without one (Plexio never gives one): a one-byte request
     * gets the server to say how big the file is. Streams made on the fly (HLS) have no size.
     */
    private suspend fun withDirectSizes(list: List<Source>): List<Source> = coroutineScope {
        val gate = kotlinx.coroutines.sync.Semaphore(6)
        list.map { s ->
            async {
                val url = s.directUrl
                if (url == null || s.sizeGb >= 0.05 || ".m3u8" in url) return@async s
                val bytes = gate.withPermit { withTimeoutOrNull(5000L) { remoteSize(url) } }
                if (bytes != null && bytes > 1_000_000) s.copy(sizeGb = bytes / 1073741824.0) else s.copy(sizeGb = 0.0)
            }
        }.map { it.await() }
    }

    private suspend fun remoteSize(url: String): Long? = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        runCatching {
            val req = okhttp3.Request.Builder().url(url).header("Range", "bytes=0-0").header("User-Agent", Http.USER_AGENT).build()
            Http.client.newBuilder().callTimeout(5, java.util.concurrent.TimeUnit.SECONDS).build().newCall(req).execute().use { r ->
                when (r.code) {
                    206 -> r.header("Content-Range")?.substringAfter('/')?.toLongOrNull()
                    200 -> r.header("Content-Length")?.toLongOrNull()
                    else -> null
                }
            }
        }.getOrNull()
    }

    /** User-added Stremio add-ons (AIOStreams, a configured Torrentio, etc). One URL per line. */
    fun customAddons(): List<String> = prefs.str("scraper.custom_addons").lines().map { it.trim() }.filter { it.isNotBlank() }
    fun setCustomAddons(list: List<String>) = prefs.set("scraper.custom_addons", list.map { normalizeBase(it) }.filter { it.isNotBlank() }.distinct().joinToString("\n"))

    companion object {
        fun normalizeBase(raw: String): String {
            var u = raw.trim()
            if (u.startsWith("stremio://")) u = "https://" + u.removePrefix("stremio://")
            u = u.removeSuffix("/").removeSuffix("/manifest.json").removeSuffix("/")
            return u
        }

        private val HASH_HEX = Regex("^[a-f0-9]{40}$")
        private val BTIH = Regex("btih:([a-zA-Z0-9]+)", RegexOption.IGNORE_CASE)
        private val HASH_IN_URL = Regex("""(?<![a-fA-F0-9])([a-fA-F0-9]{40})(?![a-fA-F0-9])""")
        private val SIZE = Regex("""((?:\d+,\d+\.\d+|\d+\.\d+|\d+,\d+|\d+)\s*(?:GB|GiB|Gb|MB|MiB|Mb))""", RegexOption.IGNORE_CASE)
        private val SEEDERS = Regex("""(?:👤|seeders?)\s*[:\s]*(\d+)""", RegexOption.IGNORE_CASE)
        private val INFO_LINE = Regex("(💾|👤|⚙️)")
        private val VARIANT = Regex("(?i)direct play|direct stream|transcode|original")
        private val RES = Regex("(?i)(?<![a-z0-9])(2160p?|4k|uhd|1080[pi]?|720p?|576p?|480p?|sd)(?![a-z0-9])")

        /** "4K" / "1080p" / "720p" / "SD" from a line like "Direct Play 4k" or "Transcode 720p". */
        fun resolution(text: String): String? {
            val m = RES.find(text)?.value?.lowercase() ?: return null
            return when {
                m.startsWith("2160") || m == "4k" || m == "uhd" -> "4K"
                m.startsWith("1080") -> "1080p"
                m.startsWith("720") -> "720p"
                else -> "SD"
            }
        }

        fun normalizeHash(value: String?): String? {
            if (value.isNullOrBlank()) return null
            var t = value.trim()
            BTIH.find(t)?.let { t = it.groupValues[1] }
            t = t.lowercase()
            if (HASH_HEX.matches(t)) return t
            if (t.length == 32) {
                return try { base32ToHex(t.uppercase()) } catch (e: Exception) { null }
            }
            return null
        }

        private fun base32ToHex(s: String): String? {
            val alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567"
            var bits = 0
            var value = 0
            val out = StringBuilder()
            for (c in s) {
                val idx = alphabet.indexOf(c)
                if (idx < 0) return null
                value = (value shl 5) or idx
                bits += 5
                if (bits >= 8) {
                    out.append("%02x".format((value shr (bits - 8)) and 0xFF))
                    bits -= 8
                }
            }
            return if (out.length == 40) out.toString() else null
        }

        fun parseSizeGb(text: String?): Double {
            val m = SIZE.find((text ?: "").replace(' ', ' ')) ?: return 0.0
            val token = m.groupValues[1]
            val num = Regex("[\\d.,]+").find(token)?.value ?: return 0.0
            val unit = token.substring(token.indexOf(num) + num.length).trim()
            val v = num.replace(",", "").toDoubleOrNull() ?: return 0.0
            return if (unit.lowercase().startsWith("m")) v / 1024.0 else v
        }

        fun parseSeeders(text: String?): Int = SEEDERS.find(text ?: "")?.groupValues?.get(1)?.toIntOrNull() ?: 0

        /** Port of Red Light's parse_stremio_stream, plus direct http links for pre-resolved add-ons. */
        fun parseStremioStream(raw: JSONObject): RawHit? {
            val url = raw.str("url")
            val hash = normalizeHash(raw.str("infoHash")) ?: normalizeHash(url)
            val description = (raw.str("description") ?: raw.str("title") ?: "").replace("┈➤", "\n")
            val lines = description.split("\n").map { it.trim() }.filter { it.isNotBlank() }
            val hints = raw.optJSONObject("behaviorHints") ?: JSONObject()
            val filename = hints.str("filename") ?: ""
            val torrentName = lines.firstOrNull { !INFO_LINE.containsMatchIn(it) } ?: ""
            val infoLine = lines.firstOrNull { INFO_LINE.containsMatchIn(it) } ?: description
            var size = parseSizeGb(infoLine)
            val videoSize = hints.optDouble("videoSize", 0.0)
            if (size == 0.0 && videoSize > 1048576) size = videoSize / 1073741824.0
            val fileIdx = if (raw.has("fileIdx") && !raw.isNull("fileIdx")) raw.optInt("fileIdx")
            else if (hints.has("fileIdx")) hints.optInt("fileIdx") else null

            if (hash == null) {
                // Add-ons configured with the user's own debrid (AIOStreams etc.) hand back playable links.
                if (url == null || !url.startsWith("http")) return null
                val name = filename.ifBlank { torrentName.ifBlank { raw.str("name") ?: "Stream" } }
                // Other short lines (and the stream's name) often say what this link is: "Direct Play 4k",
                // "Transcode 720p", "1080p". The same file can be offered several ways, so it's shown.
                val others = (lines + (raw.str("name")?.split("\n")?.map { it.trim() }.orEmpty()))
                    .filter { it.isNotBlank() && it != name && it != torrentName && !INFO_LINE.containsMatchIn(it) && it.length <= 40 }
                val variant = others.firstOrNull { VARIANT.containsMatchIn(it) } ?: others.firstOrNull { RES.containsMatchIn(it) }
                val hint = (listOfNotNull(variant) + others).firstNotNullOfOrNull { resolution(it) }
                val subs = raw.optJSONArray("subtitles")?.objects()?.mapNotNull { o ->
                    val u = o.str("url")?.takeIf { it.startsWith("http") } ?: return@mapNotNull null
                    StreamSub(u, o.str("lang") ?: o.str("id") ?: "Subtitles")
                }.orEmpty()
                return RawHit(
                    hash = "url:" + url.hashCode().toString(16),
                    name = name, sizeGb = size, seeders = parseSeeders(infoLine),
                    fileIndex = null, directUrl = url,
                    qualityHint = hint, variant = variant?.replace(Regex("\\s+"), " "), subtitles = subs,
                )
            }
            val name = filename.ifBlank { torrentName.ifBlank { raw.str("name") ?: hash } }
            return RawHit(hash, name, size, parseSeeders(infoLine), fileIdx)
        }

        /** Torrentio-compatible stream path, as in Red Light's stremio_stream_url. */
        fun stremioUrl(base: String, q: ScrapeQuery): String =
            if (q.isMovie) "$base/stream/movie/${q.imdbId}.json"
            else "$base/stream/series/${q.imdbId}:${q.season}:${q.episode}.json"
    }

    private suspend fun searchStremio(base: String, q: ScrapeQuery, timeout: Int): List<RawHit> {
        val res = Http.get(stremioUrl(base, q), timeoutSec = timeout)
        if (!res.ok) return emptyList()
        return res.obj()?.optJSONArray("streams")?.objects()?.mapNotNull { parseStremioStream(it) }.orEmpty()
    }

    private suspend fun searchZilean(base: String, q: ScrapeQuery, timeout: Int): List<RawHit> {
        val url = if (q.isMovie) "$base/dmm/filtered?ImdbId=${q.imdbId}"
        else "$base/dmm/filtered?ImdbId=${q.imdbId}&Season=${q.season}&Episode=${q.episode}"
        val res = Http.get(url, timeoutSec = timeout)
        if (!res.ok) return emptyList()
        val items = res.arr()?.objects() ?: res.obj()?.let { o ->
            (o.optJSONArray("files") ?: o.optJSONArray("results"))?.objects()
        } ?: return emptyList()
        return items.mapNotNull { raw ->
            val hash = normalizeHash(raw.str("info_hash") ?: raw.str("infoHash")) ?: return@mapNotNull null
            if (hash.all { it == '0' }) return@mapNotNull null
            val name = raw.str("raw_title") ?: raw.str("filename") ?: raw.str("name") ?: return@mapNotNull null
            val bytes = raw.optDouble("size", raw.optDouble("filesize", 0.0))
            RawHit(hash, name, if (bytes > 0) bytes / 1073741824.0 else 0.0, 0, null)
        }
    }

    private suspend fun searchTorz(base: String, q: ScrapeQuery, timeout: Int): List<RawHit> {
        val url = if (q.isMovie) "$base/v0/torrents?sid=${q.imdbId}"
        else "$base/v0/torrents?sid=${q.imdbId}:${q.season}:${q.episode}"
        val res = Http.get(url, timeoutSec = timeout)
        if (!res.ok) return emptyList()
        val items = res.obj()?.optJSONObject("data")?.optJSONArray("items")?.objects() ?: return emptyList()
        return items.mapNotNull { raw ->
            val hash = normalizeHash(raw.str("hash")) ?: return@mapNotNull null
            val name = raw.str("name") ?: return@mapNotNull null
            val bytes = raw.optDouble("size", 0.0)
            RawHit(hash, name, if (bytes > 0) bytes / 1073741824.0 else 0.0, raw.optInt("seeders", 0), null)
        }
    }

    /** Red Light's filter_and_build_sources, trimmed to the parts that matter outside Kodi. */
    private fun build(provider: String, hits: List<RawHit>, q: ScrapeQuery): List<Source> {
        val seen = HashSet<String>()
        return hits.mapNotNull { h ->
            if (!seen.add(h.hash)) return@mapNotNull null
            var pack = ""
            if (q.isMovie) {
                if (Release.hasEpisodeTag(h.name)) return@mapNotNull null
            } else if (h.directUrl == null) {
                pack = Release.episodeMatch(h.name, q.season ?: 1, q.episode ?: 1) ?: return@mapNotNull null
            }
            Source(
                hash = h.hash,
                name = h.name,
                provider = provider,
                sizeGb = h.sizeGb,
                seeders = h.seeders,
                quality = h.qualityHint ?: Release.quality(h.name),
                tags = Release.tags(h.name) + listOfNotNull(h.variant),
                pack = pack,
                fileIndex = h.fileIndex,
                directUrl = h.directUrl,
                subtitles = h.subtitles,
            )
        }
    }

    /**
     * Red Light's filter_and_build_sources for name searches: keep only releases that start with
     * the title, then match the year (movies) or the episode / season pack / anime numbering.
     */
    private fun nameMatch(name: String, q: ScrapeQuery): String? {
        if (!NameSearch.titleMatches(name, q)) return null
        if (q.isMovie) {
            if (Release.hasEpisodeTag(name) || !NameSearch.yearMatches(name, q.year)) return null
            return ""
        }
        val s = q.season ?: 1
        val e = q.episode ?: 1
        Release.episodeMatch(name, s, e)?.let { return it }
        if (Release.hasEpisodeTag(name)) return null
        if (q.isAnime || q.absoluteEpisode != null) NameSearch.absoluteMatch(name, q)?.let { return it }
        return null
    }

    private fun buildByName(provider: String, hits: List<RawHit>, q: ScrapeQuery): List<Source> {
        val seen = HashSet<String>()
        return hits.mapNotNull { h ->
            if (!seen.add(h.hash)) return@mapNotNull null
            val pack = nameMatch(h.name, q) ?: return@mapNotNull null
            Source(
                hash = h.hash, name = h.name, provider = provider, sizeGb = h.sizeGb, seeders = h.seeders,
                quality = Release.quality(h.name), tags = Release.tags(h.name), pack = pack,
            )
        }
    }

    private suspend fun searchEasynews(queries: List<String>, q: ScrapeQuery, timeout: Int): List<Source>? = coroutineScope {
        val lists = queries.take(3).map { query -> async { easynews.search(query, timeout) } }.map { it.await() }
        if (lists.all { it == null }) return@coroutineScope null
        val seen = HashSet<String>()
        lists.filterNotNull().flatten().filter { seen.add(it.url) }.mapNotNull { h ->
            val pack = nameMatch(h.name, q) ?: return@mapNotNull null
            if (pack.isNotEmpty()) return@mapNotNull null // single files only
            val q1 = Release.quality(h.name).let { if (it == "SD" && h.width > 0) easynews.qualityFromWidth(h.width) else it }
            Source(
                hash = md5(h.url), name = h.name, provider = "Easynews", sizeGb = h.sizeGb, seeders = 0,
                quality = q1, tags = Release.tags(h.name), kind = SourceKind.EASYNEWS, link = h.url,
            )
        }
    }

    /** Usenet only plays through TorBox, so it only searches when TorBox is linked. */
    var nzbPlayable: () -> Boolean = { false }

    private suspend fun searchUsenet(indexers: List<NzbIndexer>, queries: List<String>, q: ScrapeQuery, timeout: Int): List<Source>? = coroutineScope {
        val hits = indexers.flatMap { ix -> queries.take(3).map { query -> async { runCatching { usenet.search(ix, query, timeout) }.getOrNull() } } }
            .map { it.await() }
        if (hits.all { it == null }) return@coroutineScope null
        val seen = HashSet<String>()
        hits.filterNotNull().flatten().filter { seen.add(it.name) }.mapNotNull { h ->
            val pack = nameMatch(h.name, q) ?: return@mapNotNull null
            Source(
                hash = md5(h.link), name = h.name, provider = "Usenet · ${h.indexer}", sizeGb = h.sizeGb, seeders = 0,
                quality = Release.quality(h.name), tags = Release.tags(h.name), pack = pack, kind = SourceKind.NZB, link = h.link,
            )
        }
    }

    private val _status = MutableStateFlow<List<ScrapeStatus>>(emptyList())
    val status: StateFlow<List<ScrapeStatus>> = _status

    /** Names of the scrapers that are switched on (for the log report). */
    fun enabledNames(): List<String> = BUILT_IN_SCRAPERS.filter { enabled(it) }.map { it.name } +
        listOfNotNull(if (easynews.configured) "Easynews" else null) + customAddons().map { "add-on" }

    private fun update(provider: String, count: Int, done: Boolean, failed: Boolean = false) {
        if (done) AppLog.add(if (failed) "W" else "I", "scraper", "$provider: ${if (failed) "failed" else "$count results"}")
        _status.value = _status.value.map { if (it.provider == provider) ScrapeStatus(provider, count, done, failed) else it }
    }

    /** Runs every enabled scraper in parallel and returns the merged, de-duplicated list. */
    suspend fun scrape(q: ScrapeQuery): List<Source> = coroutineScope {
        val timeout = prefs.scrapeTimeout.coerceIn(5, 60)
        val jobs = mutableListOf<Job>()
        val queries = NameSearch.queries(q)
        // No IMDb id: the scrapers that look titles up by id can't help, so the ones that search by
        // name are used instead, even those switched off for everyday searches.
        val noId = q.imdbId.isBlank()
        val byNameKinds = setOf(ScraperKind.NYAA, ScraperKind.ANIMETOSHO, ScraperKind.PIRATEBAY, ScraperKind.TORRENTDOWNLOADS)
        BUILT_IN_SCRAPERS.filter { enabled(it) || (noId && it.kind in byNameKinds && it.id !in ANIME_SCRAPERS) }.forEach { def ->
            if (def.id in ANIME_SCRAPERS && animeOnly(def) && !q.isAnime) return@forEach
            val byName = def.kind in byNameKinds
            if (noId && !byName) return@forEach
            if (byName && queries.isEmpty()) return@forEach
            val base = baseUrl(def)
            jobs += Job(def.name, byName, run = {
                when (def.kind) {
                    ScraperKind.STREMIO -> searchStremio(base, q, timeout)
                    ScraperKind.ZILEAN -> searchZilean(base, q, timeout)
                    ScraperKind.TORZ -> searchTorz(base, q, timeout)
                    ScraperKind.NYAA -> NameSearch.merged(queries, timeout) { NameSearch.nyaa(base, it, nyaaCategory, timeout) }
                    ScraperKind.ANIMETOSHO -> NameSearch.merged(queries, timeout) { NameSearch.animeTosho(base, it, timeout) }
                    ScraperKind.PIRATEBAY -> NameSearch.merged(queries, timeout) { NameSearch.pirateBay(base, it, timeout) }
                    ScraperKind.TORRENTDOWNLOADS -> {
                        // Like Red Light: season-pack searches too, and the extra results page for the main query.
                        val extra = if (!q.isMovie) listOf("${NameSearch.clean(q.title)} S%02d".format(q.season ?: 1)) else emptyList()
                        val all = (queries.take(2) + extra).distinct()
                        NameSearch.merged(all, timeout) { NameSearch.torrentDownloads(base, it, q.isMovie, it == all.first() || it in extra, timeout) }
                    }
                }
            })
        }
        if (easynews.active && queries.isNotEmpty()) {
            jobs += Job("Easynews", byName = true, direct = { searchEasynews(queries, q, timeout) })
        }
        val indexers = usenet.active()
        if (indexers.isNotEmpty() && queries.isNotEmpty() && nzbPlayable()) {
            jobs += Job("Usenet", byName = true, direct = { searchUsenet(indexers, queries, q, timeout) })
        }
        val labels = mutableListOf<String>()
        customAddons().filter { !noId }.forEachIndexed { i, base ->
            // The add-on's own name ("Plexio"), not a piece of its address ("192" for a home server).
            var label = addonName(base) ?: hostLabel(base) ?: "Add-on ${i + 1}"
            if (label in labels) label = "$label ${labels.count { it == label || it.startsWith("$label ") } + 1}"
            labels += label
            jobs += Job(label, run = { searchStremio(base, q, timeout) }, directSizes = true)
        }
        _status.value = jobs.map { ScrapeStatus(it.name, 0, false) }
        val results = jobs.map { job ->
            async {
                val direct = job.direct
                if (direct != null) {
                    val built = withTimeoutOrNull(timeout * 1000L + 4000L) { runCatching { direct() }.getOrNull() }
                    update(job.name, built?.size ?: 0, true, built == null)
                    return@async built.orEmpty()
                }
                val hits = withTimeoutOrNull(timeout * 1000L + 2000L) { runCatching { job.run() }.getOrNull() }
                var built = if (job.byName) buildByName(job.name, hits.orEmpty(), q) else build(job.name, hits.orEmpty(), q)
                if (job.directSizes) built = withDirectSizes(built)
                update(job.name, built.size, true, hits == null)
                built
            }
        }.map { it.await() }
        // One entry per torrent, remembering every scraper that found it. For anime, a copy from
        // Nyaa/AnimeTosho is the one kept (their names carry the sub/dub details).
        val animeNames = BUILT_IN_SCRAPERS.filter { it.id in ANIME_SCRAPERS }.map { it.name }.toSet()
        val merged = LinkedHashMap<String, Source>()
        results.flatten().forEach { s ->
            val existing = merged[s.hash]
            merged[s.hash] = when {
                existing == null -> s
                q.isAnime && s.provider in animeNames && existing.provider !in animeNames ->
                    s.copy(alsoFrom = (existing.providers + s.alsoFrom).distinct() - s.provider, sizeGb = if (s.sizeGb > 0) s.sizeGb else existing.sizeGb)
                else -> existing.copy(
                    alsoFrom = (existing.alsoFrom + s.provider).distinct() - existing.provider,
                    sizeGb = if (existing.sizeGb > 0) existing.sizeGb else s.sizeGb,
                    seeders = maxOf(existing.seeders, s.seeders),
                )
            }
        }
        merged.values.toList()
    }
}
