package com.adamsbuilds.valflix.debrid

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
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
) {
    /** "25 videos · 48.1 GB", to tell copies apart (what isn't known is left out). */
    val summary: String get() {
        val videos = files?.count { FilePick.isVideo(it.path) } ?: 0
        return listOfNotNull(
            if (videos > 0) "$videos video" + (if (videos == 1) "" else "s") else null,
            if (bytes > 0) "%.1f GB".format(bytes / 1_073_741_824.0) else null,
        ).joinToString(" · ")
    }
}

/** Where a cloud source plays from: one file of one item ([item] is its name) in one debrid. */
data class CloudRef(val service: String, val itemId: String, val fileId: String, val path: String, val link: String? = null, val item: String = "")

/**
 * Your debrid accounts' own files (Settings › Sources › Scrape debrid cloud):
 * - looked through before any scraper, so a match tops the source list (and Autoplay plays it at once);
 * - shown as a row per debrid in Library ("TorBox Cloud"), matched to TMDb titles where it can;
 * - marked with a cloud on the cards and episodes that are in there.
 * What ValFlix adds to a cloud, or finds there for a title you picked, is remembered against that item
 * (the ledger), so those are known for sure; anything else is matched by its name.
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
        fun fresh() = lists[d.id]?.takeIf { System.currentTimeMillis() - it.first < maxAgeMs }?.second?.let { left(d, it) }
        fresh()?.let { return it }
        return locks.getOrPut(d.id) { Mutex() }.withLock {
            fresh() ?: run {
                val gen = generation[d.id] ?: 0
                // Leaving the page mid-read cancels it: that's not a failure, so it isn't logged as one.
                val got = try { d.cloudList()?.let { l -> TempItems.ours(prefs, d.id).let { mine -> l.filterNot { it.id in mine } } } } catch (e: kotlinx.coroutines.CancellationException) { throw e }
                    catch (e: Exception) { AppLog.w("cloud", "${d.name}: ${e.message}"); null }
                if (got == null) {
                    AppLog.w("cloud", "${d.name}: couldn't read your cloud")
                    left(d, lists[d.id]?.second.orEmpty())
                } else {
                    val late = got.size - left(d, got).size
                    AppLog.i("cloud", "${d.name}: ${got.size - late} items in your cloud" + if (late > 0) " ($late removed but still on its list)" else "")
                    // Not kept when the cloud changed during the read: the next read gets the new list.
                    if ((generation[d.id] ?: 0) == gen) lists[d.id] = System.currentTimeMillis() to got
                    left(d, got)
                }
            }
        }
    }

    /** Something was added or removed: read that cloud again next time. */
    fun invalidate(id: String) {
        lists.remove(id)
        catalogs.remove(id)
        // A read already under way began before the change: its answer mustn't replace the new one.
        generation.merge(id, 1, Int::plus)
    }
    private val generation = ConcurrentHashMap<String, Int>()

    /**
     * "<debrid>:<item id>" -> when ValFlix removed it. TorBox's list can still have an item for a while after
     * it's deleted, which looked as if nothing had been removed: it's left out from here on whatever the list says.
     */
    private val gone = ConcurrentHashMap<String, Long>()
    private fun left(d: DebridService, items: List<CloudItem>): List<CloudItem> {
        val since = System.currentTimeMillis() - 15 * 60_000L
        return items.filterNot { (gone["${d.id}:${it.id}"] ?: 0L) > since }
    }

    // ---------------------------------------------------------------- Scraping

    /** Files in your clouds for this movie or episode, each cloud by its debrid's name, as it answers. */
    fun find(q: ScrapeQuery): Map<String, kotlinx.coroutines.Deferred<List<Source>>> = active().associate { d ->
        // (Not cut short when the search stops waiting for it: what it finds is still added to the list.)
        d.name to scope.async {
            val found = kotlinx.coroutines.withTimeoutOrNull(15_000L) { runCatching { findIn(d, q) }.getOrDefault(emptyList()) }.orEmpty()
            if (found.isNotEmpty()) AppLog.i("cloud", "found in your cloud: " + found.take(5).joinToString(" · ") { s -> "${s.name.take(60)} (${s.cachedOn.first()})" })
            found
        }
    }

    private suspend fun findIn(d: DebridService, q: ScrapeQuery): List<Source> {
        val out = ArrayList<Source>()
        // Services that don't list files with each item are asked for a few of the likeliest only.
        var lookups = 0
        for (item in items(d)) {
            // Its name says which title it is, or ValFlix put it there for this title (names in another
            // script, like a Chinese release, or not naming the title at all, would otherwise never match).
            val itemMatch = NameSearch.releaseMatch(item.name, q) ?: if (addedFor(d.id, item, q)) "" else null
            val known = item.files
            if (itemMatch == null && known == null) continue
            val files = when {
                known != null -> known
                lookups < 6 -> { lookups++; runCatching { d.cloudFiles(item) }.getOrDefault(emptyList()) }
                else -> emptyList()
            }
            val videos = files.filter { FilePick.isVideo(it.path) }
            if (videos.isEmpty()) continue
            val file = if (itemMatch != null) FilePick.choose(videos, { it.path }, { it.bytes }, q, collection = com.adamsbuilds.valflix.scrape.Collections.isCollection(item.name, q))
            else videos.filter { NameSearch.releaseMatch(it.path.substringAfterLast('/'), q) == "" }.maxByOrNull { it.bytes }
            file ?: continue
            val base = file.path.substringAfterLast('/')
            val episodes = FilePick.episodesBeside(videos, file)
            learn(d.id, item.id, item.hash, q, listOfNotNull(q.season?.let { s -> q.episode?.let { "$s:$it" } }))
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
                cloud = CloudRef(d.id, item.id, file.id, file.path, file.link, item.name),
                packGb = if (episodes > 1 && item.bytes >= file.bytes) item.bytes / 1_073_741_824.0 else 0.0,
                packVideos = if (episodes > 1 && !q.isMovie) episodes else 0,
            )
        }
        return out.distinctBy { it.hash }
    }

    /** A playable link to a cloud file. */
    suspend fun link(d: DebridService, ref: CloudRef): String? =
        runCatching { d.cloudLink(ref) }.onFailure { AppLog.w("cloud", "${d.name}: ${it.message}") }.getOrNull()
            .also { AppLog.i("cloud", "${d.name}: ${if (it == null) "no link for" else "playing"} ${ref.path.takeLast(120)}") }

    /** Add packs to cloud: keep a pack that's playing in the debrid that played it (in the background). */
    fun keepPack(d: DebridService, source: Source, q: ScrapeQuery) {
        if (!keeps(prefs, d.id, source, q) || !d.hasCloud) return
        scope.launch { keep(d, source, "pack", q) }
    }

    /** Adds a torrent to one debrid's cloud unless it's there already. */
    suspend fun keep(d: DebridService, source: Source, why: String = "added", q: ScrapeQuery? = null): Boolean {
        // Known for sure from now on: what it's of, whatever it's named.
        q?.let { learn(d.id, null, source.hash, it, listOfNotNull(it.season?.let { s -> it.episode?.let { e -> "$s:$e" } })) }
        val before = items(d)
        if (before.any { it.hash != null && it.hash.equals(source.hash, true) }) {
            AppLog.i("cloud", "${d.name}: already in your cloud: ${source.name.take(100)}")
            if (why != "pack") PackCleaner.forget(prefs, d.id, source.hash)
            return true
        }
        // One left over from making a link becomes yours (Real-Debrid adds a new one each time instead).
        if (d.id != "rd") TempItems.keep(prefs, d.id, source.hash)
        d.lastCloudError = null
        val ok = runCatching { d.keepInCloud(source) }.getOrDefault(false)
        AppLog.i("cloud", "${d.name}: ${if (why == "added") "" else "$why "}${if (ok) "kept in your cloud" else "couldn't be added" + (d.lastCloudError?.let { " ($it)" } ?: "")}: ${source.name.take(100)}")
        if (ok) {
            // Noted for Remove finished packs; one you add yourself is yours.
            if (why == "pack" && q != null && q.tmdbId > 0) PackCleaner.added(prefs, PackCleaner.Pack(d.id, source.hash.lowercase(), null, q.tmdbId, q.title, System.currentTimeMillis(), watchedNow(q.tmdbId)))
            else PackCleaner.forget(prefs, d.id, source.hash)
            // One that was removed and is added again could come back under the same id (some ids are a folder's name):
            // what was removed here is shown again a minute from now if it's still listed (straight away outside TorBox).
            val soon = if (d.id == "tb") System.currentTimeMillis() - 14 * 60_000L else 0L
            gone.keys.filter { it.startsWith("${d.id}:") }.forEach { k -> gone.computeIfPresent(k) { _, at -> minOf(at, soon) } }
            if (d.id in source.cachedOn) addedNow(d, source.hash, before.map { it.id }.toSet()) else changedNow(d)
        }
        // Not cached there: it downloads first, and you're told when it's ready (Tell me when cloud downloads finish).
        if (ok && d.id !in source.cachedOn) CloudWatch.watch(prefs.appContext, prefs, d, source, q)
        return ok
    }

    // ---------------------------------------------------------------- Ledger and cloud marks

    /**
     * What cloud items are of, learned when ValFlix adds them or finds them for a title you picked:
     * "<debrid>:<item id>" and "<debrid>:#<hash>" -> "movie:123" or "tv:456|3:2,3:3".
     */
    private val ledgerLock = Any()

    private fun ledger(): org.json.JSONObject =
        runCatching { org.json.JSONObject(prefs.str("cloud.ledger").ifBlank { "{}" }) }.getOrDefault(org.json.JSONObject())

    private fun learn(debrid: String, itemId: String?, hash: String?, q: ScrapeQuery, episodes: List<String>) {
        if (q.tmdbId <= 0) return
        val type = if (q.isMovie) "movie" else "tv"
        synchronized(ledgerLock) {
            val l = ledger()
            listOfNotNull(itemId?.let { "$debrid:$it" }, hash?.takeIf { it.length == 40 }?.let { "$debrid:#${it.lowercase()}" }).forEach { key ->
                val old = l.optString(key)
                val eps = (old.substringAfter('|', "").split(',') + episodes).filter { it.isNotBlank() }.distinct()
                l.put(key, "$type:${q.tmdbId}" + if (eps.isEmpty()) "" else "|" + eps.joinToString(","))
            }
            // Kept to the newest 500.
            while (l.length() > 500) l.remove(l.keys().next())
            prefs.set("cloud.ledger", l.toString())
        }
    }

    /** Whether ValFlix added (or found) this item for [q]'s title, and for a show, for this episode or its season. */
    private fun addedFor(debrid: String, item: CloudItem, q: ScrapeQuery): Boolean {
        val (ref, eps) = known(debrid, item) ?: return false
        if (ref.second != q.tmdbId || ref.first != (if (q.isMovie) MediaType.MOVIE else MediaType.TV)) return false
        if (q.isMovie || eps.isEmpty()) return true
        // Its files too, so an episode with a cloud mark is always found.
        return episodeMarks(item.files, CloudNames.guess(item.name), eps).any { it == "${q.season}:${q.episode}" || it == "${q.season}:*" || it == "*" || it == "?" }
    }

    /** The ledger's title and episodes for an item, when ValFlix knows it. */
    private fun known(debrid: String, item: CloudItem): Pair<Pair<MediaType, Int>, Set<String>>? {
        val l = ledger()
        val v = l.optString("$debrid:${item.id}").ifBlank { item.hash?.let { l.optString("$debrid:#${it.lowercase()}") }.orEmpty() }
        if (v.isBlank()) return null
        val (ref, eps) = v.split('|', limit = 2).let { it[0] to it.getOrElse(1) { "" } }
        val type = if (ref.startsWith("tv:")) MediaType.TV else MediaType.MOVIE
        val id = ref.substringAfter(':').toIntOrNull() ?: return null
        return (type to id) to eps.split(',').filter { it.isNotBlank() }.toSet()
    }

    /** Per debrid: the movies in its cloud, and per show "s:e" (an episode), "s:*" (a season), "*" (all of it) or "?" (some of it). */
    private class Marks(val movies: Set<Int>, val shows: Map<Int, Set<String>>)
    private val marks = ConcurrentHashMap<String, Marks>()

    /** Bumps when the cloud marks change, so cards redraw. */
    var version by mutableIntStateOf(0)
        private set

    /** Bumps when a cloud's cards changed (something added, finished or removed), so the cloud rows reload. */
    var rows by mutableIntStateOf(0)
        private set

    private fun shown(): Collection<Marks> =
        if (prefs.cloudScrape) marks.filterKeys { prefs.cloudOn(it) && service(it)?.linked == true }.values else emptyList()
    fun hasMovie(id: Int): Boolean = shown().any { id in it.movies }
    fun hasShow(id: Int): Boolean = shown().any { it.shows[id]?.isNotEmpty() == true }
    fun hasEpisode(id: Int, season: Int, episode: Int): Boolean =
        shown().any { m -> m.shows[id]?.let { "*" in it || "$season:*" in it || "$season:$episode" in it } == true }
    fun has(item: MediaItem): Boolean = if (item.type == MediaType.MOVIE) hasMovie(item.id) else hasShow(item.id)
    /** What a card in [debrid]'s cloud row stands for there: every copy of that title, or a file card's own item. */
    fun copies(debrid: String, card: MediaItem): List<CloudItem> =
        if (card.id < 0) listOfNotNull(raw[card.id]?.item) else titleItems[debrid]?.get("${card.type.path}:${card.id}").orEmpty()

    /** For reading a cloud again on its own after something ValFlix added or removed (set on start). */
    @Volatile private var marksTmdb: Tmdb? = null

    /**
     * Something was just added to or removed from [d]'s cloud from a menu: forget its lists and read it
     * again now, so the cloud marks on cards, pages and episodes change straight away.
     */
    /**
     * [d]'s cloud changed outside a menu (a download finished): read it again now, and again 1 and 3
     * minutes later, since a debrid can list a finished torrent a little before it lists its files.
     */
    fun changed(d: DebridService) {
        changedNow(d)
        scope.launch {
            for (wait in listOf(60_000L, 120_000L)) {
                kotlinx.coroutines.delay(wait)
                changedNow(d)
            }
        }
    }

    /**
     * Something cached was just added to [d]: read it until the new item is on its list. TorBox takes a few seconds
     * to list it, and reading once straight away missed it (the old list then stayed for 5 minutes).
     */
    private fun addedNow(d: DebridService, hash: String, before: Set<String>) {
        scope.launch {
            for (wait in ADD_CHECKS) {
                kotlinx.coroutines.delay(wait)
                invalidate(d.id)
                val now = runCatching { items(d) }.getOrDefault(emptyList())
                // Lists without hashes: anything new.
                val item = now.firstOrNull { it.hash != null && it.hash.equals(hash, true) }
                    ?: now.takeIf { l -> l.none { it.hash != null } }?.firstOrNull { it.id !in before }
                if (item != null) PackCleaner.found(prefs, d.id, hash, item.id)
                if (item != null) marksTmdb?.takeIf { prefs.cloudScrape }?.let { t -> runCatching { catalog(t, d) } }
                // Listed a little before its files are: once more for those.
                if (item != null && item.files?.isEmpty() != true) return@launch
            }
            AppLog.w("cloud", "${d.name}: the new item isn't on its list yet")
        }
    }

    private fun changedNow(d: DebridService) {
        invalidate(d.id)
        val tmdb = marksTmdb ?: return
        if (prefs.cloudScrape) scope.launch { runCatching { catalog(tmdb, d) } }
    }

    /**
     * Reads every active cloud for the cloud marks: on start, when the setting's turned on, on opening a
     * show, and with the 5-minute change check. Each cloud is read at most every 5 minutes.
     */
    fun refreshMarks(tmdb: Tmdb) {
        marksTmdb = tmdb
        scope.launch { TempItems.sweep(prefs, debrids) }
        if (!prefs.cloudScrape) return
        scope.launch {
            active().forEach { d -> runCatching { catalog(tmdb, d) } }
            runCatching {
                PackCleaner.check(
                    prefs, this@DebridCloud, { watchedOf(it) },
                    season = { show, n ->
                        val today = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US).format(java.util.Date())
                        tmdb.seasonAsDated(show, n).map { PackCleaner.Ep(it.season, it.number, it.airDate.isNotBlank() && it.airDate <= today) }.ifEmpty { null }
                    },
                    tell = { words -> scope.launch(Dispatchers.Main) { android.widget.Toast.makeText(prefs.appContext, words, android.widget.Toast.LENGTH_LONG).show() } },
                )
            }.onFailure { AppLog.w("cloud", "finished packs: ${it.message}") }
        }
    }

    /** A show's watched episodes, null while they aren't known (set on start). */
    @Volatile var watchedOf: suspend (Int) -> Set<String>? = { null }
    private suspend fun watchedNow(show: Int): Set<String>? = runCatching { watchedOf(show) }.getOrNull()

    private val packExtra = Regex("""(?i)(?<![a-z])(sample|trailer|featurettes?)(?![a-z])|(?<![a-z])extras?/""")

    /**
     * The episodes in an item by its files' names, or by its own name when the files aren't listed. "?" when a video
     * in it has no episode number.
     */
    suspend fun episodesIn(item: CloudItem): Set<String> {
        val d = service(item.service)
        val files = item.files?.takeIf { it.isNotEmpty() } ?: d?.let { runCatching { it.cloudFiles(item) }.getOrNull() }
        val guess = CloudNames.guess(item.name)
        val videos = files.orEmpty().filter { FilePick.isVideo(it.path) && !packExtra.containsMatchIn(it.path) }
        if (videos.isEmpty()) return episodeMarks(null, guess, emptySet())
        return videos.flatMap { episodeMarks(listOf(it), guess?.copy(episode = null), emptySet()) }
            .map { if (it.endsWith(":*")) "?" else it }.toSet()
    }

    /** Which episodes of a show an item holds: its files' names, the ledger, else its own name. */
    private fun episodeMarks(files: List<CloudFile>?, guess: CloudNames.Guess?, ledgerEps: Set<String>): Set<String> {
        val out = HashSet<String>(ledgerEps)
        files.orEmpty().forEach { f ->
            CloudNames.guess(f.path)?.let { g -> if (g.season != null && g.episode != null) out += "${g.season}:${g.episode}" }
        }
        // "Berserk ep 02.mkv": the season is its folder's, else the pack's, when that's just one.
        val packSeason = ledgerEps.mapNotNull { it.substringBefore(':').toIntOrNull() }.distinct().singleOrNull() ?: guess?.season
        files.orEmpty().filter { FilePick.isVideo(it.path) }.forEach { f ->
            CloudNames.looseEpisode(f.path)?.let { (s, e) -> (s ?: packSeason)?.let { out += "$it:$e" } }
        }
        if (out.isNotEmpty()) return out
        return when {
            guess?.season != null && guess.episode != null -> setOf("${guess.season}:${guess.episode}")
            guess?.season != null -> setOf("${guess.season}:*")
            guess?.complete == true -> setOf("*")
            else -> setOf("?")
        }
    }

    // ---------------------------------------------------------------- Library rows

    /** A file that couldn't be matched to a title: played from its card as it is. */
    data class RawFile(val service: String, val item: CloudItem, val file: CloudFile?, val title: String)

    private val raw = ConcurrentHashMap<Int, RawFile>()
    private val catalogs = ConcurrentHashMap<String, Pair<Long, List<MediaItem>>>()
    /** The cards each cloud row last had (kept through [invalidate]), to tell when they changed. */
    private val shownCards = ConcurrentHashMap<String, List<MediaItem>>()
    /** Per debrid: which of its items each title card stands for (for Remove from cloud). */
    private val titleItems = ConcurrentHashMap<String, Map<String, List<CloudItem>>>()

    fun rawFile(id: Int): RawFile? = raw[id]

    /** One debrid's cloud as cards: matched titles first-found first, videos it couldn't match as they are. */
    suspend fun catalog(tmdb: Tmdb, d: DebridService): List<MediaItem> {
        catalogs[d.id]?.takeIf { System.currentTimeMillis() - it.first < 5 * 60_000L }?.let { return it.second }
        val gen = generation[d.id] ?: 0
        val gate = Semaphore(6)
        val entries = coroutineScope {
            items(d).map { item ->
                async {
                    gate.withPermit {
                        // No files listed yet (just finished on TorBox) counts as not known, not as "no videos".
                        val videos = item.files?.takeIf { it.isNotEmpty() }?.filter { FilePick.isVideo(it.path) }
                        // Only videos: an item whose files are listed needs a video among them; one whose
                        // files aren't (Real-Debrid, an Offcloud folder) needs a video's name or release tags.
                        val isVideo = if (videos != null) videos.isNotEmpty() else CloudNames.looksLikeVideo(item.name)
                        if (!isVideo) return@withPermit null
                        // Known from the ledger, else matched by the item's own name, else by its first video's.
                        val ledger = known(d.id, item)
                        val title = ledger?.let { (ref, _) -> tmdb.basics(listOf(ref)).firstOrNull() }
                            ?: CloudNames.guess(item.name)?.let { match(tmdb, it) }
                            ?: videos?.firstOrNull()?.let { f -> CloudNames.guess(f.path)?.let { match(tmdb, it) } }
                        Triple(item, videos, title to ledger?.second.orEmpty())
                    }
                }
            }.awaitAll().filterNotNull()
        }
        val cards = ArrayList<MediaItem>()
        val byTitle = LinkedHashMap<String, MutableList<CloudItem>>()
        val unmatched = ArrayList<String>()
        val movies = HashSet<Int>()
        val shows = HashMap<Int, MutableSet<String>>()
        for ((item, videos, found) in entries) {
            val (title, ledgerEps) = found
            if (title != null) {
                val key = "${title.type.path}:${title.id}"
                if (key !in byTitle) cards += title
                byTitle.getOrPut(key) { ArrayList() } += item
                if (title.type == MediaType.MOVIE) movies += title.id
                else shows.getOrPut(title.id) { HashSet() } += episodeMarks(videos, CloudNames.guess(item.name), ledgerEps)
            } else {
                unmatched += item.name
                // No title found: one card per video file (or for the item, when its files aren't listed).
                if (videos.isNullOrEmpty()) cards += rawCard(d, item, null, item.name)
                else videos.take(40).forEach { f -> cards += rawCard(d, item, f, f.path.substringAfterLast('/')) }
            }
        }
        // Cloud changed while this was being read: the newer read's answer counts, not this one.
        if ((generation[d.id] ?: 0) != gen) return cards
        val copiesBefore = titleItems.put(d.id, byTitle)?.mapValues { it.value.size }
        val before = marks.put(d.id, Marks(movies, shows))
        // Cards redraw only when a mark actually changed.
        if (before == null || before.movies != movies || before.shows != shows || copiesBefore != byTitle.mapValues { it.value.size }) version++
        val skipped = items(d).size - entries.size
        AppLog.i("cloud", "${d.name}: ${byTitle.size} titles and ${cards.count { it.id < 0 }} other videos in your cloud" +
            if (skipped > 0) " ($skipped non-video items left out" + CloudNames.whyNot(items(d).filter { it.files.isNullOrEmpty() }.map { it.name }) + ")" else "")
        if (unmatched.isNotEmpty()) AppLog.i("cloud", "${d.name}: no TMDb title found for " + unmatched.take(15).joinToString(" · ") { it.take(70) } +
            if (unmatched.size > 15) " +${unmatched.size - 15} more" else "")
        val previous = catalogs[d.id]?.second ?: shownCards[d.id]
        catalogs[d.id] = System.currentTimeMillis() to cards
        if (previous != null && previous.map { "${it.type.path}:${it.id}" } != cards.map { "${it.type.path}:${it.id}" }) rows++
        shownCards[d.id] = cards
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
     * Remove from cloud (a card's menu in a cloud row): the copies picked there. One the debrid won't remove
     * because it's already gone counts as removed.
     */
    suspend fun remove(d: DebridService, items: List<CloudItem>): Boolean {
        if (items.isEmpty()) return false
        val (done, refused) = items.partition { item -> runCatching { d.removeFromCloud(item) }.getOrDefault(false) }
        // A list that couldn't be read says nothing. (TorBox's Usenet list failing looks like an empty one.)
        val listed = if (refused.isEmpty()) null else runCatching { d.cloudList() }.getOrNull()?.map { it.id }?.toSet()
        val (already, failed) = refused.partition { listed != null && it.id !in listed && !it.id.startsWith("u:") }
        fun names(l: List<CloudItem>) = l.joinToString(" · ") { it.name.take(80) }
        if (done.isNotEmpty()) AppLog.i("cloud", "${d.name}: removed ${names(done)}")
        if (already.isNotEmpty()) AppLog.i("cloud", "${d.name}: already gone: ${names(already)}")
        if (failed.isNotEmpty()) AppLog.w("cloud", "${d.name}: couldn't remove ${names(failed)}")
        (done + already).forEach { gone["${d.id}:${it.id}"] = System.currentTimeMillis(); PackCleaner.forget(prefs, d.id, it.hash, it.id) }
        changedNow(d)
        return failed.isEmpty()
    }

    companion object {
        /** Waits between looks for something just added. */
        private val ADD_CHECKS = listOf(0L, 1_500L, 3_000L, 6_000L, 15_000L, 30_000L)

        /** Add packs to cloud applies to this source on this debrid. */
        fun keeps(prefs: Prefs, debrid: String, source: Source, q: ScrapeQuery): Boolean =
            prefs.cloudScrape && prefs.cloudAddPacks && prefs.cloudOn(debrid) && isPack(source, q) && source.cloud == null

        /**
         * A season or show pack: by its name, or by its files (add-ons often name a pack's row after the one
         * episode asked for). Never a movie's: a collection isn't added on its own.
         */
        fun isPack(source: Source, q: ScrapeQuery): Boolean = !q.isMovie && (
            source.packVideos > 1 ||
                // Its files settle it when they're known: a "season" with one episode in it isn't a pack.
                TorrentFiles.get(source.hash)?.let { (FilePick.packSizes(it, q, source.name)?.third ?: 0) > 1 }
                ?: (source.pack == "season" || source.pack == "show")
            )
    }
}

/** A title, year and episode guessed from a file or torrent name, for matching cloud files to TMDb. */
object CloudNames {
    data class Guess(val title: String, val year: Int, val tv: Boolean, val season: Int?, val episode: Int?, val complete: Boolean)

    private val ext = Regex("""(?i)\.(mkv|mp4|avi|m4v|mov|ts|m2ts|wmv|webm|mpg|mpeg)$""")
    private val leading = Regex("""^(\s*[\[(【][^\])】]*[\])】][\s._-]*)+""")
    /**
     * A site's name stuck on the front ("www.UIndex.org    -    Sheriff Country S02E08 …", "TGx.to - …"):
     * only a www. address or a name with a site ending, followed by a dash or colon, so a title with a dot
     * in it ("Mr.Robot - …") is left alone.
     */
    private val sitePrefix = Regex(
        """(?i)^\s*(?:www\.[a-z0-9.-]+|[a-z0-9-]+\.(?:org|com|net|to|me|io|cc|xyz|club|cx|se|tv|ws|info|site|lol|is|nz|lt|ru|mx|pw|ag|am))\s*[-–—:|~]+\s*""",
    )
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

    /** For the log: of items only known by their names, how many are games, programs or archives, and how many just don't say. */
    fun whyNot(names: List<String>): String {
        val out = names.filterNot(::looksLikeVideo)
        if (out.isEmpty()) return ""
        val other = out.count { notVideo.containsMatchIn(it) }
        return ": $other games, programs or archives by name, ${out.size - other} with nothing in the name that says video"
    }

    private val epWord = Regex("""(?i)(?<![a-z0-9])(?:episode|ep|e)[ ._-]?(\d{1,3})(?![0-9])""")

    /** A file with only an episode number in its name ("Berserk ep 02.mkv", "Berserk - 02.mkv"): its folder's season if that says one, and the episode. */
    fun looseEpisode(path: String): Pair<Int?, Int>? {
        val name = path.substringAfterLast('/').replace(ext, "").replace('_', ' ')
        if (sxe.containsMatchIn(name) || nxn.containsMatchIn(name)) return null
        val e = (epWord.find(name) ?: animeEp.find(name))?.groupValues?.get(1)?.toIntOrNull()?.takeIf { it > 0 } ?: return null
        val s = season.find(name) ?: path.substringBeforeLast('/', "").split('/').asReversed().firstNotNullOfOrNull { season.find(it) }
        return s?.groupValues?.get(1)?.toIntOrNull() to e
    }

    fun guess(raw: String): Guess? {
        var n = raw.substringAfterLast('/').replace(ext, "").replace(leading, "").replace(sitePrefix, "").replace(leading, "")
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
