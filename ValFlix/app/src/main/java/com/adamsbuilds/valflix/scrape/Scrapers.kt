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
    /** For the searches by name (torrent indexers, Easynews, Usenet). */
    val title: String = "",
    val year: Int = 0,
    /** Other names it's released under (e.g. the original Japanese title in romaji). */
    val aliases: List<String> = emptyList(),
    /** Every other name TMDb has for it: for recognizing results, not for searching. */
    val names: List<String> = emptyList(),
    /** The episode's own title, when it has one. */
    val episodeName: String = "",
    /** Episode number counted from the start of the show, as anime releases often use. */
    val absoluteEpisode: Int? = null,
    val isAnime: Boolean = false,
    /** The TMDb title it's for (0 when not known), so cloud files found for it are known for sure. */
    val tmdbId: Int = 0,
    /** The title's own language (ISO 639-1, "en"): releases in it aren't foreign to you. */
    val originalLanguage: String = "",
)

/** Raw hit before filtering, like Red Light's parsed stream dict. */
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
    /** Debrids the add-on itself says this torrent is cached on ("[RD+]"), when set up with the user's own key. */
    val cachedHint: Set<String> = emptySet(),
    /** Add-on links that play a torrent through a debrid ("[RD+]" links): the torrent and which debrid. */
    val urlHash: String? = null,
    val urlDebrid: String? = null,
    /** The torrent's own name, when [name] is one file's in it. */
    val torrent: String = "",
    /** The add-on's own words for this stream: its name and the lines under it. */
    val label: String = "",
)

/** [byName]: results get Red Light's title check. [direct]: the job builds its own sources (Easynews, Usenet). */
private class Job(
    val name: String,
    val byName: Boolean = false,
    val direct: (suspend () -> List<Source>?)? = null,
    val run: suspend () -> List<RawHit>? = { emptyList() },
    /** Look up the size of direct links the add-on didn't give one for. */
    val directSizes: Boolean = false,
)

/** One add-on or search in the source list. [problem] says why it failed ("error 502", "no answer"); null when it didn't. */
data class ScrapeStatus(val provider: String, val count: Int, val done: Boolean, val problem: String? = null,
    /** [problem] is the add-on's own message ("daily limit reached"), so it's worth showing in full. */
    val said: Boolean = false)

/** An add-on or server that couldn't be asked, with the reason in a few words for the source list and the log. */
open class AddonFailed(val why: String) : Exception(why)

/** An add-on that answered with an error of its own ([AddonErrors]). */
class AddonSaid(message: String) : AddonFailed(message)

class Scrapers(private val prefs: Prefs, val easynews: Easynews, val usenet: Usenet, val torrents: TorrentIndexers) {

    init { clearUnusedSettings() }

    /** Settings nothing reads any more. */
    private fun clearUnusedSettings() {
        // Kept: the add-ons, their names, which are turned off, and Easynews. (Leaving out "scraper.addons_off"
        // turned every add-on back on each time ValFlix started.)
        val keep = listOf("scraper.custom_addons", "scraper.addon_name.", "scraper.addons_off", "scraper.easynews.")
        val stale = prefs.keysWithPrefix("scraper.").filter { k -> keep.none { k.startsWith(it) } }
        if (stale.isNotEmpty()) prefs.remove(*stale.toTypedArray())
    }

    /** The name an add-on gives itself in its manifest ("Plexio"), looked up once and kept. */
    /** An add-on's name if it's been looked up before (no network), for the log. */
    fun knownAddonName(base: String): String? =
        prefs.str("scraper.addon_name." + base.hashCode().toUInt().toString(16)).takeIf { it.isNotBlank() }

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

    /** Add-ons the user added (Stremio-compatible manifest links). One URL per line. */
    fun customAddons(): List<String> = prefs.str("scraper.custom_addons").lines().map { it.trim() }.filter { it.isNotBlank() }
    fun setCustomAddons(list: List<String>) {
        val kept = list.map { normalizeBase(it) }.filter { it.isNotBlank() }.distinct()
        prefs.set("scraper.custom_addons", kept.joinToString("\n"))
        // A removed add-on doesn't stay on the turned-off list (re-adding it turns it on).
        val off = offAddons()
        if (off.any { it !in kept }) prefs.set("scraper.addons_off", off.filter { it in kept }.joinToString("\n"))
    }

    /** Add-ons turned off: kept in the list and its order, but not searched. One URL per line. */
    fun offAddons(): Set<String> = prefs.str("scraper.addons_off").lines().map { it.trim() }.filter { it.isNotBlank() }.toSet()
    fun isAddonOn(base: String): Boolean = base !in offAddons()
    fun setAddonOn(base: String, on: Boolean) {
        val off = offAddons().let { if (on) it - base else it + base }
        prefs.set("scraper.addons_off", off.filter { it in customAddons() }.joinToString("\n"))
    }

    /** The add-ons that are searched: those added and not turned off. */
    fun activeAddons(): List<String> = offAddons().let { off -> customAddons().filter { it !in off } }

    companion object {
        /**
         * Until when a server is waited for: four seconds after everything else is in, and eight from the start at least (one
         * may have to wake its disks). One that didn't answer a moment ago ([away]) is asked too, but nothing waits for it.
         */
        internal fun serverWait(started: Long, restIn: Long, away: Boolean): Long =
            if (away) restIn else maxOf(started + 8_000L, restIn + 4_000L)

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
        /** Cache marks add-ons put on a stream when set up with a debrid key: "[RD+]", "AD+", "TB⚡"… */
        private val CACHE_MARK = Regex("""(?<![A-Za-z])(RD|AD|TB|PM|OC)(?:\+|⚡)""")
        private val MARK_IDS = mapOf("RD" to "rd", "AD" to "ad", "TB" to "tb", "PM" to "pm", "OC" to "oc")

        fun cacheMarks(text: String): Set<String> = CACHE_MARK.findAll(text).mapNotNull { MARK_IDS[it.groupValues[1]] }.toSet()

        /** Any debrid mark, cached or not: "[RD+]", "[RD download]", "RD⏳", "[AD]"… */
        private val DEBRID_MARK = Regex("""(?<![A-Za-z])(RD|AD|TB|PM|OC)(?:\+|⚡|⏳|\s*download|])""")
        fun debridMark(text: String): String? = DEBRID_MARK.find(text)?.let { MARK_IDS[it.groupValues[1]] }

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
            // The video's own size, where the add-on gives it: the line's may be the whole pack's.
            if (videoSize > 1048576 && (size == 0.0 || videoSize / 1073741824.0 < size)) size = videoSize / 1073741824.0
            val fileIdx = if (raw.has("fileIdx") && !raw.isNull("fileIdx")) raw.optInt("fileIdx")
            else if (hints.has("fileIdx")) hints.optInt("fileIdx") else null

            if (hash == null) {
                // Add-ons configured with the user's own debrid hand back playable links.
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
                // A link that plays a torrent through a debrid set up in the add-on ("[RD+]"): the torrent is
                // in the address, so ValFlix can play it through the same debrid itself when it's linked here.
                val label = (raw.str("name") ?: "") + "\n" + (raw.str("title") ?: "") + "\n" + (raw.str("description") ?: "")
                val viaDebrid = debridMark(label)
                val inUrl = if (viaDebrid != null) HASH_IN_URL.find(url)?.groupValues?.get(1)?.lowercase() else null
                return RawHit(
                    hash = "url:" + url.hashCode().toString(16),
                    name = name, sizeGb = size, seeders = parseSeeders(infoLine),
                    fileIndex = null, directUrl = url,
                    qualityHint = hint, variant = variant?.replace(Regex("\\s+"), " "), subtitles = subs,
                    cachedHint = if (inUrl != null) cacheMarks(label) else emptySet(),
                    urlHash = inUrl, urlDebrid = viaDebrid.takeIf { inUrl != null }, torrent = torrentName,
                )
            }
            val name = filename.ifBlank { torrentName.ifBlank { raw.str("name") ?: hash } }
            val marks = cacheMarks((raw.str("name") ?: "") + "\n" + (raw.str("title") ?: ""))
            // The add-on's name for the stream ("Name\n1080p"), and its lines but the names themselves.
            val label = ((raw.str("name")?.split("\n").orEmpty().drop(1)) + lines.filter { it != torrentName && it != filename })
                .joinToString("\n") { it.replace(SIZE, " ").replace(SEEDERS, " ") }.take(400)
            return RawHit(hash, name, size, parseSeeders(infoLine), fileIdx, cachedHint = marks, torrent = torrentName, label = label)
        }

        /** What went wrong with an add-on's answer, in a few words. Never the address: it can hold the user's own keys. */
        fun problem(code: Int): String = if (code <= 0) "no answer" else "error $code"

        /** The Stremio add-on stream path, as in Red Light's stremio_stream_url. */
        fun stremioUrl(base: String, q: ScrapeQuery): String =
            if (q.isMovie) "$base/stream/movie/${q.imdbId}.json"
            else "$base/stream/series/${q.imdbId}:${q.season}:${q.episode}.json"
    }

    /**
     * One add-on's streams. Throws [AddonFailed] when it couldn't be asked (shown and logged as the error, not
     * "0 results"); a 404 is how some add-ons say they have nothing, so it counts as none but is logged. A request
     * that never connected (the address couldn't be looked up, the network dropped for a moment) is tried
     * once more after a second and a half: those blips are brief, and otherwise the whole search comes up empty.
     */
    private suspend fun searchStremio(label: String, base: String, q: ScrapeQuery, timeout: Int): List<RawHit> {
        var res = Http.get(stremioUrl(base, q), timeoutSec = timeout)
        if (res.code == -1) {
            kotlinx.coroutines.delay(1_500)
            res = Http.get(stremioUrl(base, q), timeoutSec = timeout)
        }
        if (res.code == 404) {
            AppLog.i("scraper", "$label: answered with error 404, counted as no results")
            return emptyList()
        }
        if (!res.ok) throw AddonFailed(problem(res.code))
        val (errors, streams) = res.obj()?.optJSONArray("streams")?.objects().orEmpty().map { it to AddonErrors.of(it) }.partition { it.second != null }
        if (errors.isNotEmpty()) {
            if (streams.isEmpty()) throw AddonSaid(errors.first().second!!)
            AppLog.w("scraper", "$label: also said \"${errors.first().second}\"")
        }
        return streams.mapNotNull { parseStremioStream(it.first) }
    }

    /** Red Light's filter_and_build_sources, trimmed to the parts that matter outside Kodi. */
    private fun build(provider: String, hits: List<RawHit>, q: ScrapeQuery): List<Source> {
        val seen = HashSet<String>()
        return hits.mapNotNull { h ->
            if (!seen.add(h.hash)) return@mapNotNull null
            var pack = ""
            if (q.isMovie) {
                if (Release.hasEpisodeTag(h.name)) return@mapNotNull null
                if (Collections.isCollection(h.torrent, q) || Collections.isCollection(h.name, q)) pack = Collections.PACK
            } else if (h.directUrl == null) {
                pack = Release.episodeMatch(h.name, q.season ?: 1, q.episode ?: 1) ?: return@mapNotNull null
            }
            Source(
                hash = h.hash,
                name = h.name,
                provider = provider,
                sizeGb = h.sizeGb,
                seeders = h.seeders,
                quality = h.qualityHint ?: Release.quality(h.name, h.torrent, h.label),
                about = (h.torrent.takeIf { it != h.name }.orEmpty() + "\n" + h.label).trim(),
                tags = Release.tags(h.name) + listOfNotNull(h.variant),
                pack = pack,
                fileIndex = h.fileIndex,
                directUrl = h.directUrl,
                subtitles = h.subtitles,
                cachedOn = h.cachedHint,
                urlHash = h.urlHash,
                urlDebrid = h.urlDebrid,
                // A direct link's name is its server's own; one through a debrid is a release name like any other.
                fit = if (h.directUrl == null || h.urlHash != null) ShowTitle.look(h.name, h.torrent, q) else ShowTitle.Fit(ShowTitle.OK),
            )
        }
    }

    /** Name searches keep only releases of this title and episode ([NameSearch.releaseMatch]). */
    private fun nameMatch(name: String, q: ScrapeQuery): String? = NameSearch.releaseMatch(name, q)

    private fun buildByName(provider: String, hits: List<RawHit>, q: ScrapeQuery): List<Source> {
        val seen = HashSet<String>()
        return hits.mapNotNull { h ->
            if (!seen.add(h.hash)) return@mapNotNull null
            val pack = nameMatch(h.name, q)?.let { if (Collections.isCollection(h.name, q)) Collections.PACK else it } ?: return@mapNotNull null
            Source(
                hash = h.hash, name = h.name, provider = provider, sizeGb = h.sizeGb, seeders = h.seeders,
                quality = Release.quality(h.name), tags = Release.tags(h.name), pack = pack, fit = ShowTitle.look(h.name, "", q),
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

    /** Your media servers (Plex, Jellyfin, Emby), each with its search for a title. */
    var servers: (ScrapeQuery) -> List<Pair<String, suspend () -> List<Source>?>> = { emptyList() }
    var hasServers: () -> Boolean = { false }
    /** A server (by its name here) that didn't answer a moment ago. */
    var serverAway: (String) -> Boolean = { false }
    /** Servers are asked apart from the rest: one that's stuck can't be cut short, and would hold everything up. */
    private val apart = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.IO)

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

    /** What's set up to search (for the log report); add-ons aren't named, only counted. */
    fun enabledNames(): List<String> =
        listOfNotNull(
            if (customAddons().isNotEmpty()) "${activeAddons().size} add-on(s)" +
                (offAddons().size.takeIf { it > 0 }?.let { " ($it off)" } ?: "") else null,
            if (torrents.active().isNotEmpty()) "${torrents.active().size} torrent indexer(s)" else null,
            if (easynews.active) "Easynews" else null,
            if (usenet.active().isNotEmpty()) "${usenet.active().size} Usenet indexer(s)" else null,
        )

    /** True when nothing at all is set up to find sources. */
    fun nothingAdded(): Boolean = activeAddons().isEmpty() && torrents.active().isEmpty() && !easynews.active && usenet.active().isEmpty() && !hasServers()

    private fun update(provider: String, count: Int, done: Boolean, problem: String? = null, said: Boolean = false) {
        if (done) AppLog.add(if (problem != null) "W" else "I", "scraper", "$provider: ${if (problem != null) "failed ($problem)" else "$count results"}")
        _status.value = _status.value.map { if (it.provider == provider) ScrapeStatus(provider, count, done, problem, said) else it }
    }

    /** Runs every add-on and search the user set up, in parallel and returns the merged, de-duplicated list. */
    /** [onServers]: your own servers' files as each one answers, with whether that's all of them: they don't wait for the add-ons. */
    suspend fun scrape(q: ScrapeQuery, onServers: ((List<Source>, Boolean) -> Unit)? = null): List<Source> = coroutineScope {
        val timeout = prefs.scrapeTimeout.coerceIn(5, 60)
        val jobs = mutableListOf<Job>()
        val queries = NameSearch.queries(q)
        // Add-ons look titles up by IMDb id; without one, only the searches by name can help.
        val noId = q.imdbId.isBlank()
        val ixs = torrents.active()
        if (ixs.isNotEmpty() && queries.isNotEmpty()) {
            // Season packs too for episodes, like Red Light's name searches.
            val extra = if (!q.isMovie) listOf("${NameSearch.clean(q.title)} S%02d".format(q.season ?: 1)) else emptyList()
            val all = (queries.take(3) + extra).distinct()
            val ixLabels = mutableListOf<String>()
            ixs.forEach { ix ->
                var label = ix.name
                if (label in ixLabels) label = "$label ${ix.slot}"
                ixLabels += label
                jobs += Job(label, byName = true, run = { NameSearch.merged(all, timeout) { torrents.search(ix, it, timeout) } })
            }
        }
        if (easynews.active && queries.isNotEmpty()) {
            jobs += Job("Easynews", byName = true, direct = { searchEasynews(queries, q, timeout) })
        }
        val indexers = usenet.active()
        if (indexers.isNotEmpty() && queries.isNotEmpty() && nzbPlayable()) {
            jobs += Job("Usenet", byName = true, direct = { searchUsenet(indexers, queries, q, timeout) })
        }
        val labels = mutableListOf<String>()
        activeAddons().filter { !noId }.forEachIndexed { i, base ->
            // The add-on's own name ("Plexio"), not a piece of its address ("192" for a home server).
            var name = addonName(base) ?: hostLabel(base) ?: "Add-on ${i + 1}"
            if (name in labels) name = "$name ${labels.count { it == name || it.startsWith("$name ") } + 1}"
            val label = name
            labels += label
            jobs += Job(label, run = { searchStremio(label, base, q, timeout) }, directSizes = true)
        }
        // Your own servers (Settings › My servers) head the list: they know what they have, so they're quick.
        val own = servers(q).map { (name, find) -> Job(name, direct = find) }
        jobs.addAll(0, own)
        val ahead = arrayOfNulls<List<Source>>(own.size)
        if (own.isEmpty()) onServers?.invoke(emptyList(), true)
        val started = System.currentTimeMillis()
        val away = own.map { serverAway(it.name) }
        // Closed once the search is over: a server that answers later has nothing to say to the next one's list.
        val open = java.util.concurrent.atomic.AtomicBoolean(true)
        _status.value = jobs.map { ScrapeStatus(it.name, 0, false) }
        val running = jobs.mapIndexed { n, job ->
            (if (n < own.size) apart else this@coroutineScope).async {
                val direct = job.direct
                if (direct != null) {
                    var why = "error"
                    val built = withTimeoutOrNull(timeout * 1000L + 4000L) {
                        runCatching { direct() }.onFailure {
                            why = when (it) { is AddonFailed -> it.why; is kotlinx.coroutines.CancellationException -> "no answer"; else -> "error" }
                        }.getOrNull()
                    }
                    if (n < own.size && !open.get()) return@async built.orEmpty()
                    update(job.name, built?.size ?: 0, true, if (built == null) why else null)
                    if (n < own.size) synchronized(ahead) {
                        ahead[n] = built.orEmpty()
                        onServers?.invoke(ahead.filterNotNull().flatten(), ahead.none { it == null })
                    }
                    return@async built.orEmpty()
                }
                var problem = "error"
                var said = false
                val hits = withTimeoutOrNull(timeout * 1000L + 2000L) {
                    runCatching { job.run() }.onFailure {
                        said = it is AddonSaid
                        problem = when (it) {
                            is AddonFailed -> it.why
                            is kotlinx.coroutines.CancellationException -> "no answer"
                            else -> "error"
                        }
                    }.getOrNull()
                }
                var built = if (job.byName) buildByName(job.name, hits.orEmpty(), q) else build(job.name, hits.orEmpty(), q)
                if (job.directSizes) built = withDirectSizes(built)
                update(job.name, built.size, true, if (hits == null) problem else null, said && hits == null)
                built
            }
        }
        val results = try {
            val rest = running.drop(own.size).map { it.await() }
            val now = System.currentTimeMillis()
            val until = away.map { if (rest.isEmpty()) Long.MAX_VALUE else serverWait(started, now, it) }
            while (running.take(own.size).withIndex().any { (n, r) -> !r.isCompleted && System.currentTimeMillis() < until[n] }) kotlinx.coroutines.delay(50)
            open.set(false)
            running.take(own.size).mapIndexed { n, r ->
                if (r.isCompleted) r.await() else { update(own[n].name, 0, true, "no answer yet, not waited for"); emptyList() }
            } + rest
        } finally { open.set(false) }
        // One entry per torrent, remembering every source that found it.
        val merged = LinkedHashMap<String, Source>()
        results.flatten().forEach { s ->
            val existing = merged[s.hash]
            merged[s.hash] = when {
                existing == null -> s
                else -> existing.copy(
                    alsoFrom = (existing.alsoFrom + s.provider).distinct() - existing.provider,
                    sizeGb = if (existing.sizeGb > 0) existing.sizeGb else s.sizeGb,
                    seeders = maxOf(existing.seeders, s.seeders),
                    cachedOn = existing.cachedOn + s.cachedOn,
                )
            }
        }
        merged.values.toList()
    }
}
