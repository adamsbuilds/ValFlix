package com.adamsbuilds.valflix.debrid

import com.adamsbuilds.valflix.core.AppLog
import com.adamsbuilds.valflix.core.Prefs
import com.adamsbuilds.valflix.scrape.NameSearch
import com.adamsbuilds.valflix.scrape.Release
import com.adamsbuilds.valflix.scrape.ScrapeQuery
import com.adamsbuilds.valflix.scrape.Source
import com.adamsbuilds.valflix.tmdb.MediaItem
import com.adamsbuilds.valflix.tmdb.MediaType
import com.adamsbuilds.valflix.tmdb.Tmdb
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import java.util.concurrent.ConcurrentHashMap

/** One file in your debrid cloud ([link] when the service hands it out with the list). */
data class CloudFile(val id: String, val path: String, val bytes: Long, val link: String? = null)

/** A torrent, transfer or download in your debrid cloud, with its files when the service lists them. */
data class CloudItem(
    val service: String,
    val id: String,
    val name: String,
    val bytes: Long,
    val files: List<CloudFile>? = null,
    val hash: String? = null,
)

/** Where a cloud source plays from: one file of one item in one debrid. */
data class CloudRef(val service: String, val itemId: String, val fileId: String, val path: String, val link: String? = null)

/**
 * Your debrid accounts' own files (Settings › Sources & Playback › Scrape debrid cloud):
 * - looked through before any scraper, so a match tops the source list (and Autoplay plays it at once);
 * - shown as a row per debrid in Library ("TorBox Cloud"), matched to TMDb titles where it can.
 * Lists are kept for a few minutes, so scraping stays quick with big libraries.
 */
class DebridCloud(private val prefs: Prefs, private val debrids: List<DebridService>) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lists = ConcurrentHashMap<String, Pair<Long, List<CloudItem>>>()
    private val locks = ConcurrentHashMap<String, Mutex>()

    /** Debrids whose cloud is in use: linked, with Scrape debrid cloud on and their own switch on. */
    fun active(): List<DebridService> =
        if (!prefs.cloudScrape) emptyList() else debrids.filter { it.linked && it.hasCloud && prefs.cloudOn(it.id) }

    fun service(id: String): DebridService? = debrids.firstOrNull { it.id == id }

    /** What's in one debrid's cloud, kept [maxAgeMs]. */
    suspend fun items(d: DebridService, maxAgeMs: Long = 5 * 60_000L): List<CloudItem> {
        fun fresh() = lists[d.id]?.takeIf { System.currentTimeMillis() - it.first < maxAgeMs }?.second
        fresh()?.let { return it }
        return locks.getOrPut(d.id) { Mutex() }.withLock {
            fresh() ?: run {
                val got = runCatching { d.cloudList() }.onFailure { AppLog.w("cloud", "${d.name}: ${it.message}") }.getOrNull()
                if (got == null) {
                    AppLog.w("cloud", "${d.name}: couldn't read your cloud")
                    lists[d.id]?.second.orEmpty()
                } else {
                    AppLog.i("cloud", "${d.name}: ${got.size} items in your cloud")
                    lists[d.id] = System.currentTimeMillis() to got
                    got
                }
            }
        }
    }

    /** Something was added or removed: read that cloud again next time. */
    fun invalidate(id: String) {
        lists.remove(id)
        catalogs.remove(id)
    }

    // ---------------------------------------------------------------- Scraping

    /** Files in your clouds for this movie or episode. */
    suspend fun find(q: ScrapeQuery): List<Source> = coroutineScope {
        active().map { d -> async { runCatching { findIn(d, q) }.getOrDefault(emptyList()) } }.awaitAll().flatten()
            .also { if (it.isNotEmpty()) AppLog.i("cloud", "found in your cloud: " + it.take(5).joinToString(" · ") { s -> "${s.name.take(60)} (${s.cachedOn.first()})" }) }
    }

    private suspend fun findIn(d: DebridService, q: ScrapeQuery): List<Source> {
        val out = ArrayList<Source>()
        // Services that don't list files with each item are asked for a few of the likeliest only.
        var lookups = 0
        for (item in items(d)) {
            val itemMatch = NameSearch.releaseMatch(item.name, q)
            val known = item.files
            if (itemMatch == null && known == null) continue
            val files = when {
                known != null -> known
                lookups < 6 -> { lookups++; runCatching { d.cloudFiles(item) }.getOrDefault(emptyList()) }
                else -> emptyList()
            }
            val videos = files.filter { FilePick.isVideo(it.path) }
            if (videos.isEmpty()) continue
            val file = if (itemMatch != null) FilePick.choose(videos, { it.path }, { it.bytes }, q)
            else videos.filter { NameSearch.releaseMatch(it.path.substringAfterLast('/'), q) == "" }.maxByOrNull { it.bytes }
            file ?: continue
            val base = file.path.substringAfterLast('/')
            // The quality is in the file's name or its pack's.
            val quality = Release.quality(base).let { if (it == "SD") Release.quality(item.name) else it }
            out += Source(
                hash = "cloud:${d.id}:${item.id}:${file.id}".lowercase(),
                name = base,
                provider = "Your cloud",
                sizeGb = file.bytes / 1_073_741_824.0,
                seeders = 0,
                quality = quality,
                tags = (Release.tags(base) + Release.tags(item.name)).distinct(),
                cachedOn = setOf(d.id),
                pinned = d.id,
                cloud = CloudRef(d.id, item.id, file.id, file.path, file.link),
            )
        }
        return out.distinctBy { it.hash }
    }

    /** A playable link to a cloud file. */
    suspend fun link(d: DebridService, ref: CloudRef): String? =
        runCatching { d.cloudLink(ref) }.onFailure { AppLog.w("cloud", "${d.name}: ${it.message}") }.getOrNull()
            .also { AppLog.i("cloud", "${d.name}: ${if (it == null) "no link for" else "playing"} ${ref.path.takeLast(120)}") }

    /** Add packs to cloud: keep a pack that's playing in the debrid that played it (in the background). */
    fun keepPack(d: DebridService, source: Source) {
        if (!keeps(prefs, d.id, source) || !d.hasCloud) return
        scope.launch { keep(d, source, "pack") }
    }

    /** Adds a torrent to one debrid's cloud unless it's there already. */
    suspend fun keep(d: DebridService, source: Source, why: String = "added"): Boolean {
        if (items(d).any { it.hash != null && it.hash.equals(source.hash, true) }) {
            AppLog.i("cloud", "${d.name}: already in your cloud: ${source.name.take(100)}")
            return true
        }
        val ok = runCatching { d.keepInCloud(source) }.getOrDefault(false)
        AppLog.i("cloud", "${d.name}: $why ${if (ok) "kept in your cloud" else "couldn't be added"}: ${source.name.take(100)}")
        if (ok) invalidate(d.id)
        return ok
    }

    // ---------------------------------------------------------------- Library rows

    /** A file that couldn't be matched to a title: played from its card as it is. */
    data class RawFile(val service: String, val item: CloudItem, val file: CloudFile?, val title: String)

    private val raw = ConcurrentHashMap<Int, RawFile>()
    private val catalogs = ConcurrentHashMap<String, Pair<Long, List<MediaItem>>>()
    /** Per debrid: which of its items each title card stands for (for Remove from cloud). */
    private val titleItems = ConcurrentHashMap<String, Map<String, List<CloudItem>>>()

    fun rawFile(id: Int): RawFile? = raw[id]

    /** One debrid's cloud as cards: matched titles first-found first, videos it couldn't match as they are. */
    suspend fun catalog(tmdb: Tmdb, d: DebridService): List<MediaItem> {
        catalogs[d.id]?.takeIf { System.currentTimeMillis() - it.first < 5 * 60_000L }?.let { return it.second }
        val gate = Semaphore(6)
        val entries = coroutineScope {
            items(d).map { item ->
                async {
                    gate.withPermit {
                        val videos = item.files?.filter { FilePick.isVideo(it.path) }
                        // Only videos: an item whose files are listed needs a video among them; one whose
                        // files aren't (Real-Debrid, an Offcloud folder) needs a video's name or release tags.
                        val isVideo = if (videos != null) videos.isNotEmpty() else CloudNames.looksLikeVideo(item.name)
                        if (!isVideo) return@withPermit null
                        // Matched by the item's own name, else by its first video's.
                        val title = CloudNames.guess(item.name)?.let { match(tmdb, it) }
                            ?: videos?.firstOrNull()?.let { f -> CloudNames.guess(f.path)?.let { match(tmdb, it) } }
                        Triple(item, videos, title)
                    }
                }
            }.awaitAll().filterNotNull()
        }
        val cards = ArrayList<MediaItem>()
        val byTitle = LinkedHashMap<String, MutableList<CloudItem>>()
        val unmatched = ArrayList<String>()
        for ((item, videos, title) in entries) {
            if (title != null) {
                val key = "${title.type.path}:${title.id}"
                if (key !in byTitle) cards += title
                byTitle.getOrPut(key) { ArrayList() } += item
            } else {
                unmatched += item.name
                // No title found: one card per video file (or for the item, when its files aren't listed).
                if (videos.isNullOrEmpty()) cards += rawCard(d, item, null, item.name)
                else videos.take(40).forEach { f -> cards += rawCard(d, item, f, f.path.substringAfterLast('/')) }
            }
        }
        titleItems[d.id] = byTitle
        val skipped = items(d).size - entries.size
        AppLog.i("cloud", "${d.name}: ${byTitle.size} titles and ${cards.count { it.id < 0 }} other videos in your cloud" +
            if (skipped > 0) " ($skipped non-video items left out)" else "")
        if (unmatched.isNotEmpty()) AppLog.i("cloud", "${d.name}: no TMDb title found for " + unmatched.take(15).joinToString(" · ") { it.take(70) } +
            if (unmatched.size > 15) " +${unmatched.size - 15} more" else "")
        catalogs[d.id] = System.currentTimeMillis() to cards
        return cards
    }

    private fun rawCard(d: DebridService, item: CloudItem, file: CloudFile?, title: String): MediaItem {
        val id = -(("${d.id}:${item.id}:${file?.id}".hashCode() and 0x3fffffff) + 1)
        raw[id] = RawFile(d.id, item, file, title)
        return MediaItem(MediaType.MOVIE, id, title, subtitle = "${d.name} Cloud")
    }

    /** A name's TMDb title, remembered so each name is only looked up once (a failed lookup is tried again later). */
    private suspend fun match(tmdb: Tmdb, g: CloudNames.Guess): MediaItem? {
        val type = if (g.tv) MediaType.TV else MediaType.MOVIE
        val key = "cloudmatch.${type.path}.${NameSearch.clean(g.title).replace(' ', '_')}.${g.year}"
        val saved = prefs.str(key)
        if (saved == "0") return null
        saved.toIntOrNull()?.let { id -> return tmdb.basics(listOf(type to id)).firstOrNull() }
        var results = tmdb.searchTyped(g.title, type, g.year) ?: return null
        if (results.isEmpty() && g.year > 0) results = tmdb.searchTyped(g.title, type) ?: return null
        val found = results.firstOrNull()
        prefs.set(key, found?.id?.toString() ?: "0")
        return found
    }

    /**
     * Remove from cloud (a card's menu in a cloud row): a title card takes every item of that title in
     * this debrid's cloud; a file card takes its item.
     */
    suspend fun remove(d: DebridService, card: MediaItem): Boolean {
        val items = if (card.id < 0) listOfNotNull(raw[card.id]?.item)
        else titleItems[d.id]?.get("${card.type.path}:${card.id}").orEmpty()
        if (items.isEmpty()) return false
        val ok = items.all { item -> runCatching { d.removeFromCloud(item) }.getOrDefault(false) }
        AppLog.i("cloud", "${d.name}: ${if (ok) "removed" else "couldn't remove"} " + items.joinToString(" · ") { it.name.take(80) })
        invalidate(d.id)
        return ok
    }

    companion object {
        /** Add packs to cloud applies to this pack on this debrid. */
        fun keeps(prefs: Prefs, debrid: String, source: Source): Boolean =
            prefs.cloudScrape && prefs.cloudAddPacks && prefs.cloudOn(debrid) && source.pack.isNotEmpty() && source.cloud == null
    }
}

/** A title, year and episode guessed from a file or torrent name, for matching cloud files to TMDb. */
object CloudNames {
    data class Guess(val title: String, val year: Int, val tv: Boolean, val season: Int?, val episode: Int?, val complete: Boolean)

    private val ext = Regex("""(?i)\.(mkv|mp4|avi|m4v|mov|ts|m2ts|wmv|webm|mpg|mpeg)$""")
    private val leading = Regex("""^(\s*[\[(【][^\])】]*[\])】][\s._-]*)+""")
    private val sxe = Regex("""(?i)(?<![a-z0-9])s(\d{1,2})[ ._-]?e(\d{1,3})""")
    private val nxn = Regex("""(?i)(?<!\d)(\d{1,2})x(\d{2,3})(?!\d)""")
    private val season = Regex("""(?i)(?<![a-z0-9])(?:s|season)[ ._-]?(\d{1,2})(?![0-9])""")
    private val complete = Regex("""(?i)(?<![a-z])(complete|collection|all seasons|integrale)(?![a-z])""")
    private val year = Regex("""(?<![0-9])(19[2-9]\d|20[0-4]\d)(?![0-9])""")
    private val animeEp = Regex("""\s-\s(\d{1,4})(?:v\d)?(?![0-9])""")
    private val stop = Regex(
        """(?i)(?<![a-z0-9])(2160p|1080p|1080i|720p|576p|480p|4k|uhd|bluray|blu ray|bdrip|brrip|bdremux|remux|web ?dl|webrip|web|hdtv|""" +
            """x264|x265|h ?264|h ?265|hevc|avc|av1|dvdrip|proper|repack|extended|unrated|imax|multi|dual audio|hdr|hdr10|dv|10bit)(?![a-z0-9])""",
    )

    private val videoExt = Regex("""(?i)\.(mkv|mp4|avi|m4v|mov|ts|m2ts|wmv|webm|mpg|mpeg)$""")
    private val notVideo = Regex("""(?i)\.(rar|zip|7z|iso|exe|msi|apk|dmg|pkg|bin)$|fitgirl|dodi|elamigos|crack|keygen|\(x64\)|\(x86\)|portable""")
    private val releaseTags = Regex(
        """(?i)(?<![a-z0-9])(2160p|1080p|1080i|720p|576p|480p|bluray|blu-ray|bdrip|brrip|remux|web-?dl|webrip|hdtv|dvdrip|x264|x265|h\.?264|h\.?265|hevc|xvid|s\d{1,2}e\d{1,3}|s\d{1,2}(?![0-9]))(?![a-z0-9])""",
    )

    /** A torrent whose files aren't listed: a video file, or named like a video release (not a game or program). */
    fun looksLikeVideo(name: String): Boolean =
        !notVideo.containsMatchIn(name) && (videoExt.containsMatchIn(name) || releaseTags.containsMatchIn(name))

    fun guess(raw: String): Guess? {
        var n = raw.substringAfterLast('/').replace(ext, "").replace(leading, "")
        n = n.replace(Regex("[._]+"), " ").trim()
        val ep = sxe.find(n) ?: nxn.find(n)
        val s = season.find(n)
        val c = complete.find(n)
        val y = year.find(n)
        val a = animeEp.find(n)
        val st = stop.find(n)
        // The title is what comes before the first year, episode, season, quality or release tag.
        val cut = listOfNotNull(ep?.range?.first, s?.range?.first, c?.range?.first, y?.range?.first, a?.range?.first, st?.range?.first)
            .filter { it > 0 }.minOrNull() ?: n.length
        val title = n.substring(0, cut).replace(Regex("""[\s\-–(\[]+$"""), "").trim()
        if (title.length < 2) return null
        val tv = ep != null || s != null || c != null || a != null
        return Guess(
            title = title,
            year = y?.value?.toIntOrNull()?.takeIf { y.range.first >= cut } ?: 0,
            tv = tv,
            season = ep?.groupValues?.get(1)?.toIntOrNull() ?: s?.groupValues?.get(1)?.toIntOrNull(),
            episode = ep?.groupValues?.get(2)?.toIntOrNull(),
            complete = c != null,
        )
    }
}
