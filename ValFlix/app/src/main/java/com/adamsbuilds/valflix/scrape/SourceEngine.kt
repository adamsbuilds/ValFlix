package com.adamsbuilds.valflix.scrape

import com.adamsbuilds.valflix.player.Codecs
import com.adamsbuilds.valflix.core.AppLog

import com.adamsbuilds.valflix.core.Prefs
import com.adamsbuilds.valflix.debrid.DebridService
import com.adamsbuilds.valflix.debrid.TorBox
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withTimeoutOrNull

data class ScrapeResult(
    val sources: List<Source>,
    /** Everything found before filters, so the screen can say "120 found, 30 shown". */
    val totalFound: Int,
    val linkedDebrids: List<String>,
    /** debrid id -> display name, for the provider label on each source */
    val debridNames: Map<String, String> = emptyMap(),
    /** No debrid linked, so only ready-to-play add-on links could be shown. */
    val noDebrid: Boolean = false,
    /** Sources hidden by the size limits in Settings › Sources. */
    val hiddenBySize: Int = 0,
    /** Playable sources your settings hid (uncached, over the size limit, quality turned off). */
    val hidden: List<Source> = emptyList(),
    /** Only your debrid cloud and your own servers so far: the add-ons are still searching. */
    val partial: Boolean = false,
    /** A movie only in theaters: its CAM, telesync and screener copies are in the list (never autoplayed). */
    val theaterOnly: Boolean = false,
    /** The debrids something was really looked up on: none when every result plays directly (Plex, Easynews…). */
    val checkedOn: List<String> = linkedDebrids,
) {
    /**
     * Where the results come from, under the counts in the source list; null when there's nothing to say.
     * [shown] is what's in the list now. Direct links are never looked up on a debrid, so they don't claim one.
     */
    fun checkedLine(shown: List<Source>): String? {
        val direct = shown.count { it.isDirect }
        return listOfNotNull(
            when {
                checkedOn.isNotEmpty() -> "Checked on " + checkedOn.joinToString(", ")
                // Something was found that only a debrid could play.
                linkedDebrids.isEmpty() && totalFound > direct -> "No debrid linked"
                else -> null
            },
            when {
                direct == 0 -> null
                direct == shown.size -> if (direct == 1) "Plays directly" else "All play directly"
                else -> "$direct " + (if (direct == 1) "plays" else "play") + " directly"
            },
        ).joinToString("\n").ifBlank { null }
    }
}

/** Scrape -> debrid cache check -> filter -> sort, the same order Red Light's sources.py uses. */
class SourceEngine(
    private val prefs: Prefs,
    val scrapers: Scrapers,
    private val debrids: List<DebridService>,
    private val torbox: TorBox,
    private val servers: com.adamsbuilds.valflix.servers.MediaServers? = null,
    /** Shows TMDb finds for a name (from a year when it's not 0), by any name they have; null when it couldn't be asked. */
    private val showsNamed: suspend (String, Int) -> List<Pair<Int, String>>? = { _, _ -> null },
    /** A show's episode titles in a season (TMDb id, season number). */
    private val episodeTitles: suspend (Int, Int) -> List<String> = { _, _ -> emptyList() },
    /** Whether a movie (TMDb id) is out at home yet; null when not known ([com.adamsbuilds.valflix.ui.Watchable]). */
    private val outAtHome: suspend (Int) -> Boolean? = { null },
) {
    /** Your debrid accounts' own files (Scrape debrid cloud, the cloud rows in Library). */
    val cloud = com.adamsbuilds.valflix.debrid.DebridCloud(prefs, debrids)

    /** Whether Dolby Vision-only copies come out wrong here: no Dolby Vision on this TV, or it's set to play as HDR10. */
    var noDolby: () -> Boolean = { false }

    /** A copy this TV can't show right ([SortPriority.dolbyOnly]): Autoplay leaves it to you. */
    fun wrongColours(s: Source): Boolean = SortPriority.dolbyOnly(s) && noDolby()

    init { scrapers.nzbPlayable = { torbox.linked } }

    fun linkedDebrids(): List<DebridService> = debrids.filter { it.linked }

    /**
     * Everything you can play from (id to name): linked debrids, Easynews, and Usenet through TorBox,
     * in your priority order (Settings › Sources › Service priority), new ones at the end.
     */
    fun services(): List<Pair<String, String>> {
        val all = linkedDebrids().map { it.id to it.name } +
            listOfNotNull(
                if (scrapers.easynews.active) "easynews" to "Easynews" else null,
                if (torbox.linked && scrapers.usenet.enabled) "usenet" to "Usenet (TorBox)" else null,
            )
        val order = prefs.servicePriority
        if (order.isEmpty()) return all
        return all.sortedBy { (id, _) -> order.indexOf(id).let { if (it < 0) Int.MAX_VALUE else it } }
    }

    /** Position in your priority list (lower first); everything ranks the same until you set one. */
    private fun priorityOf(id: String, order: List<String>): Int = order.indexOf(id).let { if (it < 0) 900 else it }

    /**
     * Group sources off: a torrent becomes one row per debrid, each playing through that debrid only
     * (an uncached one, one row per linked debrid, so you choose which one downloads it).
     */
    private fun split(list: List<Source>, linked: List<DebridService>): List<Source> {
        if (prefs.groupSources) return list
        return list.flatMap { s ->
            when {
                s.isDirect || s.kind != SourceKind.TORRENT || s.pinned != null -> listOf(s)
                s.cachedOn.isNotEmpty() -> s.cachedOn.map { id -> s.copy(cachedOn = setOf(id), pinned = id) }
                else -> linked.map { d -> s.copy(pinned = d.id) }.ifEmpty { listOf(s) }
            }
        }
    }

    private fun serviceRank(s: Source, order: List<String>): Int = when {
        s.pinned != null -> priorityOf(s.pinned, order)
        s.kind == SourceKind.EASYNEWS -> priorityOf("easynews", order)
        s.kind == SourceKind.NZB -> priorityOf("usenet", order)
        // Add-on links that play as they are.
        s.directUrl != null -> 950
        else -> s.cachedOn.minOfOrNull { priorityOf(it, order) } ?: 990
    }

    /** What a search is waiting for right now, by name ("TorBox"): your clouds, and the debrids' cached checks. */
    val waitingFor = kotlinx.coroutines.flow.MutableStateFlow<Map<String, Set<String>>>(emptyMap())
    private fun waiting(what: String, names: Set<String>) = waitingFor.update { if (names.isEmpty()) it - what else it + (what to names) }

    /**
     * Your own debrid clouds (Scrape debrid cloud): files there for this title, best first. One that takes longer than
     * [Waits.CLOUD_MS] isn't waited for (autoplay can't start before this): its files are the second part, when they come.
     */
    suspend fun findCloud(q: ScrapeQuery): Pair<List<Source>, kotlinx.coroutines.Deferred<List<Source>>?> {
        if (!prefs.cloudScrape) return emptyList<Source>() to null
        val jobs = cloud.find(q)
        val found = try { Waits.enough(jobs, Waits.CLOUD_MS, fromStart = true, waiting = { waiting("cloud", it) }) { true } } finally { waiting("cloud", emptySet()) }
        val slow = jobs - found.keys
        if (slow.isNotEmpty()) AppLog.w("cloud", "not waiting for ${slow.keys.joinToString()} any longer (${Waits.CLOUD_MS / 1000} s)")
        return bestFirst(found.values.flatten(), q) to if (slow.isEmpty()) null else background.async { bestFirst(slow.values.flatMap { j -> runCatching { j.await() }.getOrDefault(emptyList()) }, q) }
    }

    private fun bestFirst(found: List<Source>, q: ScrapeQuery): List<Source> {
        // Several copies: ones only in other languages (or with a word you avoid) after the rest, whatever their quality.
        val wanted = wantedLanguages(q.originalLanguage)
        val avoid = AvoidWords.parse(prefs.avoidWords)
        return found.sortedWith(compareBy<Source> { unwantedRank(it.copy(cloud = null), wanted, avoid) }.thenBy { it.qualityRank }.thenByDescending { it.sizeGb })
    }

    private val background = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.IO)

    /**
     * Results whose name isn't plainly this show's: TMDb is asked what those names are. Same show ("Shingeki no Kyojin"),
     * another one ("24"), or it can't say (left as they are). Answers are kept; new ones get about a second, and
     * whatever comes later is there for the next search.
     */
    private suspend fun whichShows(found: List<Source>, q: ScrapeQuery): Map<ShowTitle.Fit, Int> {
        if (q.isMovie || q.tmdbId <= 0) return emptyMap()
        val ask = found.map { it.fit }.filter { it.title.isNotBlank() && (it.level == ShowTitle.HALF || it.level >= ShowTitle.DOUBTFUL) }
            .groupingBy { it }.eachCount().entries.sortedByDescending { it.value }.map { it.key }.take(16)
        if (ask.isEmpty()) return emptyMap()
        fun key(f: ShowTitle.Fit) = "${q.tmdbId}|${f.title}|${f.year}|${f.level}"
        val kept = synchronized(showLock) { runCatching { org.json.JSONObject(prefs.str("show.names")) }.getOrDefault(org.json.JSONObject()) }
        val out = java.util.concurrent.ConcurrentHashMap<ShowTitle.Fit, Int>()
        ask.forEach { f -> kept.optInt(key(f), -1).takeIf { it >= 0 }?.let { out[f] = it } }
        val left = ask.filter { !out.containsKey(it) }
        if (left.isNotEmpty()) {
            val asking = background.launch {
                left.map { f ->
                    launch {
                        runCatching {
                            var shows = showsNamed(f.title, f.year)
                            if (shows != null && shows.isEmpty() && f.year > 0) shows = showsNamed(f.title, 0)
                            if (shows != null) out[f] = ShowTitle.decide(f, q.tmdbId, shows)
                        }
                    }
                }.forEach { it.join() }
                // Only clear answers are kept; the rest are asked again another day.
                val clear = left.filter { out[it] == ShowTitle.OK || out[it] == ShowTitle.OTHER }
                if (clear.isNotEmpty()) synchronized(showLock) {
                    val o = runCatching { org.json.JSONObject(prefs.str("show.names")) }.getOrDefault(org.json.JSONObject())
                    clear.forEach { o.put(key(it), out[it]) }
                    while (o.length() > 400) o.remove(o.keys().next())
                    prefs.set("show.names", o.toString())
                }
            }
            withTimeoutOrNull(1_200L) { asking.join() }
        }
        val answers = HashMap(out)
        fun list(level: Int) = answers.filterValues { it == level }.keys.joinToString { "\"${it.title}\"" + if (it.year > 0) " ${it.year}" else "" }.take(200).ifBlank { "none" }
        val open = ask.filter { (answers[it] ?: it.level).let { l -> l != ShowTitle.OK && l != ShowTitle.OTHER } }
        AppLog.i("search", "names checked on TMDb: this show: ${list(ShowTitle.OK)} · another show: ${list(ShowTitle.OTHER)} · not sure: " +
            open.joinToString { "\"${it.title}\"" }.take(200).ifBlank { "none" })
        return answers
    }
    private val showLock = Any()
    private val USENET = "usenet"

    /**
     * Files of another show with exactly the same name ("Crash" 2008 for the later "Crash"), told by the episode title
     * they give ([ShowTitle.namesakes]). TMDb is asked only when there's something to compare, and gets 2.5 seconds.
     */
    private suspend fun namesakes(found: List<Source>, q: ScrapeQuery): Set<String> {
        val season = q.season ?: return emptySet()
        if (q.isMovie || q.tmdbId <= 0) return emptySet()
        val look = found.filter { (it.directUrl == null || it.urlHash != null) && it.cloud == null && it.sureTitle && ShowTitle.episodeWords(it.name) != null }
        if (look.isEmpty()) return emptySet()
        // Its own job, so an answer that comes too late is still there for the next search.
        val asking = background.async {
            runCatching {
                val name = ShowTitle.clean(q.title)
                val others = showsNamed(q.title, 0).orEmpty().filter { (id, title) -> id != q.tmdbId && ShowTitle.clean(title) == name }.map { it.first }.distinct().take(4)
                if (others.isEmpty()) return@runCatching null
                val mine = async { episodeTitles(q.tmdbId, season) }
                val theirs = others.map { id -> async { episodeTitles(id, season) } }.flatMap { it.await() }
                (mine.await() + q.episodeName) to theirs
            }.getOrNull()
        }
        val (mine, theirs) = withTimeoutOrNull(2_500L) { asking.await() } ?: return emptySet()
        val out = look.filter { ShowTitle.namesakes(it.name, mine, theirs) }
        AppLog.i("search", "another show is also called ${q.title}: ${out.size} of ${look.size} with an episode title are that one's" +
            if (out.isEmpty()) "" else " (e.g. ${out.first().name.take(70)})")
        return out.mapTo(HashSet()) { it.hash }
    }

    private val collectionName = Regex("""(?i)(?<![a-z])(collection|trilogy|duology|quadrilogy|pentalogy|saga|anthology|complete|boxset|box set|\d+\s?(movies|films))(?![a-z])""")

    /** A movie release whose name starts with a different title, or has a year more than one off (collections aside). */
    // Direct links are left alone (a Plex server's file names are its own), except an add-on's debrid link to
    // a torrent: that's a release name like any other (a mislabeled one got into Clayface's list that way).
    private fun otherTitle(s: Source, q: ScrapeQuery): Boolean =
        q.isMovie && q.title.isNotBlank() && (s.directUrl == null || s.urlHash != null) && s.cloud == null &&
            !collectionName.containsMatchIn(s.name) && NameSearch.releaseMatch(s.name, q) == null

    /**
     * Can Autoplay pick this source (Settings › Autoplay limits)? Never a quality you've switched off
     * (the CAM, telesync and screener copies a movie only in theaters gets): those you pick yourself.
     */
    fun fitsAutoplay(s: Source, q: ScrapeQuery): Boolean =
        prefs.qualityEnabled(s.quality) && !wrongColours(s) &&
        // A pack whose size may be the whole pack's isn't left out for it: the episode's is checked before it plays ([sizeToCheck]).
        SortPriority.fitsAutoplay(if (s.sizeUnsure) s.copy(sizeGb = 0.0) else s, prefs.autoplayMaxQuality, prefs.autoplaySizeGb(q.isMovie)) &&
            !(s.exactSize && prefs.sizeLimitGb(q.isMovie).let { it > 0 && s.sizeGb > it }) &&
            unwantedRank(s, wantedLanguages(q.originalLanguage), AvoidWords.parse(prefs.avoidWords)) == 0

    /**
     * The biggest file Autoplay may play from this source, when that has to be checked against the debrid's own file
     * list first: a pack that's over the limit by its stated size, which may be the whole pack's. 0: nothing to check.
     */
    fun sizeToCheck(s: Source, q: ScrapeQuery): Double {
        if (!s.sizeUnsure) return 0.0
        val max = listOf(prefs.autoplaySizeGb(q.isMovie), prefs.sizeLimitGb(q.isMovie)).filter { it > 0 }.minOrNull() ?: return 0.0
        return if (s.sizeGb > max) max else 0.0
    }

    /** [s] with its episode's exact size and its pack's, when a debrid has said what's in it. Otherwise as it was. */
    fun withSizes(s: Source, q: ScrapeQuery): Source {
        if (q.isMovie || s.kind != SourceKind.TORRENT || s.directUrl != null || s.cloud != null || s.exactSize) return s
        val files = com.adamsbuilds.valflix.debrid.TorrentFiles.get(s.hash) ?: return s
        val (file, pack, episodes) = com.adamsbuilds.valflix.debrid.FilePick.packSizes(files, q, s.name) ?: return s
        return s.copy(sizeGb = file / 1_073_741_824.0, packGb = pack / 1_073_741_824.0, packVideos = episodes, exactSize = true)
    }

    /**
     * Exact sizes for sources no service has told about yet, from ones that can list a cached torrent without adding it
     * (Premiumize, Offcloud): the first 15, three at a time. Real-Debrid and AllDebrid took their lookup by hash away
     * (instantAvailability, magnet/instant), so theirs come once a source is tried.
     */
    suspend fun learnSizes(sources: List<Source>, q: ScrapeQuery): List<Source> {
        if (q.isMovie) return sources
        val linked = linkedDebrids()
        val ask = sources.filter { s -> s.kind == SourceKind.TORRENT && s.directUrl == null && s.cloud == null && !s.exactSize && com.adamsbuilds.valflix.debrid.TorrentFiles.get(s.hash) == null }
            .distinctBy { it.hash }
            .mapNotNull { s -> linked.firstOrNull { it.id in s.cachedOn && it.id in setOf("pm", "oc") }?.let { it to s } }.take(15)
        if (ask.isNotEmpty()) {
            val started = System.currentTimeMillis()
            val gate = kotlinx.coroutines.sync.Semaphore(3)
            val got = coroutineScope {
                ask.map { (d, s) -> async {
                    gate.acquire()
                    try {
                        val files = try { d.look(s) } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) { null }
                        files?.let { com.adamsbuilds.valflix.debrid.TorrentFiles.put(s.hash, it) }
                        files != null
                    } finally { gate.release() }
                } }.map { it.await() }.count { it }
            }
            AppLog.i("search", "exact sizes asked for ${ask.size} on ${ask.map { it.first.name }.distinct().joinToString()}: $got answered (${System.currentTimeMillis() - started} ms)")
        }
        return sources.map { withSizes(it, q) }
    }

    /** What Autoplay may try, in order: within its own limits, and nothing that might be another show while there are sure ones. */
    fun autoplayOrder(playable: List<Source>, q: ScrapeQuery, searching: Boolean = false): List<Source> {
        val sure = playable.any { !it.isDirect && it.sureTitle }
        // Copies for the backup player, or not in your language, are for when there's nothing else: not while the
        // search is on, and after all the others once it's done.
        val last = leftForLast(q)
        val fits = playable.filter { fitsAutoplay(it, q) && (!sure || it.sureTitle) && (!searching || last(it) == 0) }
        return inOrder(fits, q, searching).sortedBy(last)
    }

    /** How far back Autoplay puts a copy ([PassOver.rank]), for a title. */
    fun leftForLast(q: ScrapeQuery): (Source) -> Int {
        val known = PassOver.all(prefs)
        val cantPlay = Codecs.CantPlay.all(prefs)
        val wanted = wantedLanguages(q.originalLanguage)
        val backupIsFine = prefs.playerEngine == "mpv"
        return { s ->
            val r = PassOver.rank(s.name, s.hash, known, wanted, backupIsFine)
            if (r == 0 && !backupIsFine && (Codecs.unsupportedReason(s.name) != null || s.hash.lowercase() in cantPlay)) 1 else r
        }
    }

    private fun inOrder(fits: List<Source>, q: ScrapeQuery, searching: Boolean): List<Source> {
        if (!prefs.autoplayWaitBetter) return fullerPacksFirst(fits, q)
        // Wait for a better match: while the search is on, only your own copies that are just right.
        if (searching) return fits.filter { justRight(it, q) }
        return fullerPacksFirst(onMerit(fits, q), q)
    }

    /** A copy with everything you prefer ([SortPriority.justRight]). Prefer IMAX only counts for movies: a show's copies don't come in IMAX, so none would ever do. */
    fun justRight(s: Source, q: ScrapeQuery): Boolean = SortPriority.justRight(
        s, SortPriority.bestAllowed(prefs.autoplayMaxQuality) { prefs.qualityEnabled(it) },
        prefs.audioPriority, prefs.codecPriority, prefs.hdrOrder, prefs.preferImax && q.isMovie,
    )

    /** The best first wherever it's from; of copies that are as good, your cloud's, then your servers', then the rest. */
    private fun onMerit(list: List<Source>, q: ScrapeQuery): List<Source> =
        sortKeys(list, q.isAnime, q.originalLanguage).sortedWith(
            compareByDescending<SortKey> { it.playable }.thenBy { it.doubt }.thenBy { maxOf(it.unwanted, it.cloudCopy) }.thenBy { it.unsupported }
                .thenBy { it.s.qualityRank }.thenBy { it.collection }.thenBy { it.dub }.thenBy { it.imax }
                .thenBy { it.audio }.thenBy { it.codec }.thenBy { it.hdr }
                .thenBy { it.cloud }.thenBy { it.service }.thenByDescending { it.s.sizeGb },
        ).map { it.s }

    /** Left out of Autoplay for its size or quality limit, and nothing else. */
    fun overAutoplayLimit(s: Source, q: ScrapeQuery): Boolean =
        prefs.qualityEnabled(s.quality) && !s.sizeUnsure && !SortPriority.fitsAutoplay(s, prefs.autoplayMaxQuality, prefs.autoplaySizeGb(q.isMovie))

    /** Your servers' files as they'll be listed once the search is done: the same settings hide them, in the same order. */
    private fun serversAhead(list: List<Source>, q: ScrapeQuery, everything: Boolean): List<Source> {
        val limit = if (everything) 0.0 else prefs.sizeLimitGb(q.isMovie)
        val shown = list.distinctBy { it.hash }.filter { s ->
            everything || (limit <= 0.0 || s.sizeGb <= 0.0 || s.sizeGb <= limit || s.sizeUnsure) && prefs.qualityEnabled(s.quality) &&
                (prefs.show3d || "3D" !in s.tags)
        }
        return SortPriority.bestPerQuality(sort(shown, q.isAnime, q.originalLanguage), if (everything) 0 else prefs.perQuality).first
    }

    /**
     * [everything]: "Choose source (show everything)" from a card's menu, for this one search: no
     * size limits, quality switches, best-of-each-quality cut, or hidden 3D/trailers.
     */
    // Off the main thread: sorting and filtering a big search (965 results) froze the screen for about
    // 5 seconds right as the sources came in (Android logged 300 skipped frames), which held up autoplay too.
    /** [onServers]: your own servers' files ahead of the rest, as each server answers, and whether that's all of them. */
    suspend fun find(q: ScrapeQuery, everything: Boolean = false, onServers: ((List<Source>, Boolean) -> Unit)? = null): ScrapeResult = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) { coroutineScope {
        AppLog.i("search", "${q.title} (${q.year}) ${q.imdbId}" + (if (q.isMovie) "" else " S${q.season}E${q.episode}") + (if (q.isAnime) " [anime]" else ""))
        val linked = linkedDebrids()
        // A movie only in theaters (or not out at all): asked alongside the scrape, answered from the
        // device's saved answers when the rows already looked it up.
        val atHome = if (q.isMovie && !everything && q.tmdbId > 0) async { runCatching { outAtHome(q.tmdbId) }.getOrNull() } else null
        // Add-on links through a debrid that's linked here ("[RD+]"): played as the torrent through
        // ValFlix's own debrid handling (file picking, packs, cloud), with the add-on's cached mark.
        val found = scrapers.scrape(q, onServers?.let { tell -> { list, all -> tell(serversAhead(list, q, everything), all) } }).map { s ->
            val viaHash = s.urlHash
            if (viaHash != null && linked.any { it.id == s.urlDebrid }) s.copy(hash = viaHash, directUrl = null) else s
        }.groupBy { it.hash }.map { (_, same) ->
            if (same.size == 1) same[0]
            else same[0].copy(
                cachedOn = same.flatMap { it.cachedOn }.toSet(),
                alsoFrom = (same[0].alsoFrom + same.drop(1).flatMap { it.providers }).distinct() - same[0].provider,
                sizeGb = same.firstOrNull { it.sizeGb > 0 }?.sizeGb ?: 0.0,
                about = same.map { it.about }.filter { it.isNotBlank() }.distinct().joinToString("\n"),
                fit = same.minByOrNull { it.fit.level }!!.fit,
                pack = if (q.isMovie && same.any { it.pack == Collections.PACK }) Collections.PACK else same[0].pack,
            )
        }
        // Alongside the cache checks, so it holds nothing up.
        val named = async { whichShows(found, q) }
        val sameName = async { namesakes(found, q) }
        val hashes = found.filter { !it.isDirect && it.kind == SourceKind.TORRENT }.map { it.hash }
        val nzbs = found.filter { it.kind == SourceKind.NZB }.map { it.hash }
        val checking = System.currentTimeMillis()
        // All at once; when one has found something the others get [Waits.CHECK_MS] more, so one that's having a slow
        // evening doesn't hold up the list.
        val checks: Map<String, kotlinx.coroutines.Deferred<Set<String>>> = buildMap {
            val checkers = scrapers.torrents.checkers()
            if (hashes.isNotEmpty()) linked.forEach { d ->
                put(d.id, background.async { withTimeoutOrNull(20_000L) { runCatching {
                    if (d.id !in CacheChecker.SERVICES || checkers.isEmpty()) d.checkCached(hashes, q)
                    // These don't say what they have: the user's cache checker does.
                    else d.checkerKey()?.let { key -> checkers.flatMap { CacheChecker.check(it, d.id, key, hashes) }.toSet() }
                }.getOrNull() } ?: emptySet() })
            }
            if (nzbs.isNotEmpty() && torbox.linked) put(USENET, background.async { withTimeoutOrNull(20_000L) { runCatching { torbox.usenetCached(nzbs) }.getOrNull() } ?: emptySet() })
        }
        fun nameOf(id: String) = if (id == USENET) torbox.name else linked.firstOrNull { it.id == id }?.name ?: id
        val answers = try { Waits.enough(checks, Waits.CHECK_MS, waiting = { ids -> waiting("check", ids.map(::nameOf).toSet()) }) { it.isNotEmpty() } } finally { waiting("check", emptySet()) }
        (checks.keys - answers.keys).let { slow ->
            if (slow.isNotEmpty()) AppLog.w("search", "not waiting for ${slow.map(::nameOf).distinct().joinToString()} any longer (${System.currentTimeMillis() - checking} ms): what's cached there isn't marked")
            slow.forEach { checks.getValue(it).cancel() }
        }
        val cacheMaps = answers - USENET
        val usenetReady = answers[USENET].orEmpty()
        val checked = System.currentTimeMillis()

        val shows = named.await()
        val others = sameName.await()
        val withCache = found.map { shows[it.fit]?.let { level -> it.copy(fit = it.fit.copy(level = level)) } ?: it }
            .map { if (it.hash in others) it.copy(fit = it.fit.copy(level = ShowTitle.OTHER)) else it }.map { s ->
            val on = if (s.kind == SourceKind.NZB) (if (s.hash in usenetReady) setOf(torbox.id) else emptySet())
            // The debrids' own checks, plus what the user's add-ons marked as cached on a linked debrid.
            else cacheMaps.filterValues { s.hash in it }.keys + s.cachedOn.filter { id -> linked.any { it.id == id } }
            withSizes(s.copy(cachedOn = on), q)
        }.let { all ->
            // Season packs that don't have this episode (still being filled when they were made): they can't play it.
            if (everything) all else all.partition { com.adamsbuilds.valflix.debrid.FilePick.lacks(it, q) }.let { (without, rest) ->
                if (without.isNotEmpty()) AppLog.i("search", "left out ${without.size} without this episode (e.g. ${without.first().name.take(60)})")
                rest
            }
        }
        withCache.filter { it.exactSize }.takeIf { it.isNotEmpty() }?.let { known ->
            val packs = known.filter { it.packGb > 0 }
            AppLog.i("search", "exact sizes for ${known.size}: ${packs.size} in packs, ${known.size - packs.size} single" +
                packs.take(20).joinToString("") { "\n    " + it.name.take(60) + ": %.2f of %.2f GB, %d episodes".format(it.sizeGb, it.packGb, it.packVideos) })
        }

        // Torrents only play through a linked debrid, so without one only add-on links are usable.
        val playable = withCache.filter { s ->
            when {
                s.isDirect -> true
                // Usenet plays through TorBox only.
                s.kind == SourceKind.NZB -> torbox.linked && (!prefs.hideUncached || s.cachedOn.isNotEmpty())
                linked.isEmpty() -> false
                prefs.hideUncached -> s.cachedOn.isNotEmpty()
                else -> true
            }
        }
        val limit = if (everything) 0.0 else prefs.sizeLimitGb(q.isMovie)
        val withinSize = playable.filter { s -> limit <= 0.0 || s.sizeGb <= 0.0 || s.sizeGb <= limit || s.sizeUnsure }
        // Trailers and 3D releases (unless switched on) go under "Hidden by settings" with the rest.
        val titles = listOf(q.title) + q.aliases
        val extras = withinSize.mapNotNull { s ->
            val why = when {
                everything -> null
                // A movie result that's plainly another title or year (scrapers mix some in).
                otherTitle(s, q) -> "another title or year"
                s.fit.level == ShowTitle.OTHER -> "another show"
                !prefs.show3d && "3D" in s.tags -> "3D"
                !prefs.showTrailers && s.server == null -> Extras.trailerReason(s.name, titles, s.sizeGb, q.isMovie)?.let { "trailer ($it)" }
                else -> null
            } ?: return@mapNotNull null
            s.hash to why
        }.toMap()
        if (extras.isNotEmpty()) AppLog.i("search", "hidden as extras: " + extras.entries.take(8).joinToString(" · ") { (h, why) ->
            "${withinSize.first { it.hash == h }.name.take(60)} [$why]"
        } + if (extras.size > 8) " +${extras.size - 8} more" else "")
        // Only in theaters: the CAM, telesync and screener copies switched off in Settings come in too
        // (sorted last, as always); for everything else they stay off.
        val theaterOnly = atHome?.await() == false
        val lowQualities = setOf("CAM", "TELE", "SCR")
        if (theaterOnly) AppLog.i("search", "only in theaters: CAM, telesync and screener copies included " +
            "(${withinSize.count { it.quality in lowQualities && !prefs.qualityEnabled(it.quality) }} found), not autoplayed")
        withinSize.filter { it.pack == Collections.PACK }.takeIf { it.isNotEmpty() }?.let { c ->
            AppLog.i("search", "movie collections, below single files: ${c.size} (e.g. ${c.first().name.take(70)})")
        }
        withinSize.filter { !it.sureTitle && it.fit.level != ShowTitle.OTHER }.takeIf { it.isNotEmpty() }?.let { c ->
            AppLog.i("search", "might be another show, at the bottom: ${c.size} (e.g. ${c.first().name.take(70)})")
        }
        val filtered = withinSize.filter {
            (everything || prefs.qualityEnabled(it.quality) || (theaterOnly && it.quality in lowQualities)) && it.hash !in extras
        }
        val shownHashes = filtered.map { it.hash }.toSet()
        val couldPlay = withCache.filter { s ->
            s.hash !in shownHashes && when {
                s.isDirect -> true
                s.kind == SourceKind.NZB -> torbox.linked
                else -> linked.isNotEmpty()
            }
        }
        if (everything) AppLog.i("search", "show everything: no size, quality or best-of limits this time")
        AppLog.i(
            "search", "found ${found.size}, cached ${withCache.count { it.cachedOn.isNotEmpty() }}, shown ${filtered.size}, hidden ${couldPlay.size} · " +
                cacheMaps.entries.joinToString { "${it.key} ${it.value.size}" } +
                " · debrid check ${checked - checking} ms, sorting out ${System.currentTimeMillis() - checked} ms",
        )
        // Best of each quality (when set): the rest go under "Hidden by settings" with everything else.
        val (shown, cut) = SortPriority.bestPerQuality(sort(split(filtered, linked), q.isAnime, q.originalLanguage), if (everything) 0 else prefs.perQuality)
        if (cut.isNotEmpty()) AppLog.i("search", "best ${prefs.perQuality} of each quality: ${cut.size} more under Hidden")
        shown.filter { wrongColours(it) }.let { dv ->
            if (dv.isNotEmpty()) AppLog.i("search", "Dolby Vision only, not for this TV: ${dv.size} kept from Autoplay (e.g. ${dv.first().name.take(70)})")
        }
        // What went to the bottom for its language or an avoided word (with an example), so a log shows it.
        run {
            val wanted = wantedLanguages(q.originalLanguage)
            val avoid = AvoidWords.parse(prefs.avoidWords)
            val ranked = filtered.groupBy { unwantedRank(it, wanted, avoid) }
            val other = ranked[1].orEmpty(); val avoided = ranked[2].orEmpty()
            if (other.isNotEmpty() || avoided.isNotEmpty()) AppLog.i(
                "search", "to the bottom: ${other.size} only in other languages" +
                    (other.firstOrNull()?.let { " (e.g. ${it.name.take(70)})" } ?: "") +
                    ", ${avoided.size} with words to avoid" + " · wanted: ${wanted.ifEmpty { setOf("any (file's default)") }.joinToString()}",
            )
        }
        ScrapeResult(
            hidden = sort(split(couldPlay, linked) + cut, q.isAnime, q.originalLanguage),
            sources = shown,
            totalFound = found.size,
            linkedDebrids = linked.map { it.short },
            // Torrents are looked up on every linked debrid, Usenet on TorBox only, direct links nowhere.
            checkedOn = when {
                hashes.isNotEmpty() -> linked.map { it.short }
                nzbs.isNotEmpty() && torbox.linked -> listOf(torbox.short)
                else -> emptyList()
            },
            debridNames = debrids.associate { it.id to it.name },
            noDebrid = linked.isEmpty(),
            hiddenBySize = playable.size - withinSize.size,
            theaterOnly = theaterOnly,
        )
    } }

    /**
     * The audio languages you'd be happy with for a title in [originalLanguage]: yours, your second
     * choice, then its own. Empty when Audio language is set to the file's default: no language preference.
     */
    fun wantedLanguages(originalLanguage: String): Set<String> =
        if (prefs.audioLanguage.isBlank()) emptySet()
        else setOfNotNull(prefs.audioLanguage, prefs.audioLanguage2.ifBlank { null }, originalLanguage.ifBlank { null })

    /**
     * How far down a release goes for its language or your avoid list: 0 fine, 1 audio only in other
     * languages ("Rus.RuDub" on an English show), 2 has a word you said to avoid.
     */
    fun unwantedRank(s: Source, wanted: Set<String>, avoid: List<String>): Int = when {
        s.cloud != null || s.directUrl != null -> 0
        AvoidWords.matches(s.name, avoid) -> 2
        wanted.isNotEmpty() && ReleaseLanguage.foreignOnly(s.name, wanted) -> 1
        else -> 0
    }

    /** A source's place in the order, worked out once (see [sort]). */
    private class SortKey(
        val s: Source, val cloud: Int, val cloudCopy: Int, val playable: Boolean, val unwanted: Int, val unsupported: Int,
        val dub: Int, val imax: Int, val audio: Int, val codec: Int, val hdr: Int, val service: Int, val collection: Int, val doubt: Int,
    )

    /**
     * The order sources are listed (and autoplayed) in. Each source's place is worked out once, then
     * compared: the comparisons used to run the name checks (language, avoided words, codec, dub) every
     * time two sources were compared, about 25 times per source, which took seconds on a big search
     * (1,262 results) and held up autoplay by that much.
     */
    fun sort(list: List<Source>, anime: Boolean = false, originalLanguage: String = ""): List<Source> {
        val preference = if (anime) prefs.animeAudio else ""
        val keys = sortKeys(list, anime, originalLanguage)
        val playable = compareBy<SortKey> { it.cloud }
            .thenBy { it.cloudCopy }
            .thenByDescending { it.playable }
            .thenBy { it.doubt }
            .thenBy { it.unwanted }
            .thenBy { it.unsupported }
        val cachedFirst = if (preference.isBlank()) playable else playable.thenBy { it.dub }
        val priorities = compareBy<SortKey> { it.audio }.thenBy { it.codec }.thenBy { it.hdr }
        val byMode = when (prefs.sortMode) {
            1 -> cachedFirst.thenBy { it.collection }.thenByDescending { it.s.sizeGb }.thenBy { it.service }
            2 -> cachedFirst.thenBy { it.collection }.thenByDescending { it.s.seeders }.thenBy { it.service }
            else -> playable.thenBy { it.s.qualityRank }.thenBy { it.collection }.thenBy { it.dub }.thenBy { it.imax }.then(priorities).thenBy { it.service }.thenByDescending { it.s.sizeGb }
        }
        // Files from your own debrid cloud always come first, then your own servers' (the first key).
        return keys.sortedWith(byMode).map { it.s }
    }

    /**
     * Autoplay's order with Add packs to cloud on: of season packs that are otherwise as good, the one with the most
     * episodes first, since it's the one that's kept (one made mid-season stops there). Everything your settings sort
     * by still comes first, and the quality and HDR have to be the same.
     */
    fun fullerPacksFirst(list: List<Source>, q: ScrapeQuery): List<Source> {
        if (q.isMovie || !prefs.cloudAddPacks || list.none { it.packVideos > 1 }) return list
        val linked = linkedDebrids()
        fun kept(s: Source) = s.directUrl == null && linked.any { it.id in s.cachedOn && it.hasCloud && com.adamsbuilds.valflix.debrid.DebridCloud.keeps(prefs, it.id, s, q) }
        val keys = java.util.IdentityHashMap<Source, SortKey>()
        sortKeys(list, q.isAnime, q.originalLanguage).forEach { keys[it.s] = it }
        val hdrs = SortPriority.HDR.map { it.first }
        val out = SortPriority.fullerPacks(list) { a, b ->
            val x = keys.getValue(a); val y = keys.getValue(b)
            a.quality == b.quality && SortPriority.hdr(a, hdrs) == SortPriority.hdr(b, hdrs) &&
                x.cloud == y.cloud && x.cloudCopy == y.cloudCopy && x.playable == y.playable && x.doubt == y.doubt && x.unwanted == y.unwanted &&
                x.unsupported == y.unsupported && x.dub == y.dub && x.imax == y.imax && x.audio == y.audio && x.codec == y.codec && x.hdr == y.hdr &&
                x.service == y.service && x.collection == y.collection && kept(a) && kept(b)
        }
        if (out.first() !== list.first()) AppLog.i("search", "autoplay: a fuller pack first: ${out.first().name.take(60)} (${out.first().packVideos} episodes, not ${list.first().packVideos})")
        return out
    }

    private fun sortKeys(list: List<Source>, anime: Boolean, originalLanguage: String): List<SortKey> {
        val wanted = wantedLanguages(originalLanguage)
        val avoid = AvoidWords.parse(prefs.avoidWords)
        // Anime with a dub/sub preference: those releases move up (nothing is hidden). Sorting by
        // quality, only within their quality: a 480p "DUAL Audio" no longer goes above every 1080p.
        val preference = if (anime) prefs.animeAudio else ""
        val audio = prefs.audioPriority
        val codec = prefs.codecPriority
        val hdr = prefs.hdrOrder
        val order = prefs.servicePriority
        val cantPlay = Codecs.CantPlay.all(prefs)
        return list.map { s ->
            SortKey(
                s,
                cloud = if (s.cloud != null) 0 else if (s.server != null && prefs.serversFirst) 1 else 2,
                // Several copies in your cloud: ones only in other languages (or with a word you avoid) after the rest.
                cloudCopy = if (s.cloud != null) unwantedRank(s.copy(cloud = null), wanted, avoid) else 0,
                playable = s.isDirect || s.cachedOn.isNotEmpty(),
                // Releases in a language you don't want, or with a word you said to avoid, go below all the
                // others (whatever their quality): a Russian-only 1080p is no use to an English speaker.
                unwanted = unwantedRank(s, wanted, avoid),
                // Video this device can't decode smoothly (AV1 beyond its decoders, 10-bit H.264 on most TVs)
                // goes below everything else that plays. So does Dolby Vision only, on a TV without it.
                unsupported = if (Codecs.unsupportedReason(s.name) != null || s.hash.lowercase() in cantPlay || wrongColours(s)) 1 else 0,
                dub = if (preference.isBlank()) 0 else AnimeAudio.rank(s.name, preference, s.about, prefs.audioLanguage.ifBlank { "en" } == "en"),
                // Prefer IMAX: within a quality, before the priorities.
                imax = SortPriority.imax(s, prefs.preferImax),
                // Your audio, then video codec, then HDR order (each only once set), within a quality.
                audio = SortPriority.audio(s, audio), codec = SortPriority.codec(s, codec), hdr = SortPriority.hdr(s, hdr),
                // Service priority (only once you've set one): ranks sources of the same quality.
                service = if (order.isEmpty()) 0 else serviceRank(s, order),
                // Several movies in one torrent: below the single files (of the same quality, sorting by quality).
                collection = if (s.pack == Collections.PACK) 1 else 0,
                // A name that might be another show's: below the sure ones, whatever their quality.
                doubt = if (s.sureTitle) 0 else 1,
            )
        }
    }

    /**
     * Gets a playable link. Pre-resolved add-on links play as they are; torrents only go to the
     * linked debrids that said they're cached (others too only when uncached sources are shown,
     * since sending an uncached torrent starts a download in that account).
     */
    /** [allowUncached]: you picked it from "Hidden", so uncached torrents may be sent to the debrid. */
    /**
     * [avoid]: a service whose server couldn't be reached just now. It's tried last, after any other
     * linked service the file is cached on.
     */
    suspend fun resolve(source: Source, q: ScrapeQuery, allowUncached: Boolean = false, avoid: String? = null): Pair<String, String>? {
        com.adamsbuilds.valflix.debrid.FilePick.forget()
        AppLog.i("resolve", "${source.provider} · " + (if (source.server != null) "${source.server.kind.label.uppercase()} SERVER · ${source.name.take(120)}" else if (source.directUrl != null) "DIRECT LINK · ${source.name.take(120)}" else "${source.kind} · ${source.name.take(120)} · cached on ${source.cachedOn}") +
            (source.pinned?.let { " · pinned to $it" } ?: "") + (avoid?.let { " · $it last" } ?: ""))
        val r = runCatching { resolveInner(source, q, allowUncached, avoid) }.onFailure {
            // You left the page: not an error, and the caller (autoplay) mustn't count it as a failed source.
            if (it is kotlinx.coroutines.CancellationException) throw it
            AppLog.e("resolve", "error", it)
        }.getOrNull()
        if (r == null) AppLog.w("resolve", "no link") else AppLog.i("resolve", "ok via ${r.second} → ${runCatching { java.net.URI(r.first).host }.getOrNull()}")
        if (r != null) {
            lastVia = r.second
            // Add packs to cloud: a pack that's playing is kept in the debrid that played it.
            if (source.cloud == null && com.adamsbuilds.valflix.debrid.DebridCloud.isPack(source, q)) debrids.firstOrNull { it.name == r.second }?.let { cloud.keepPack(it, source, q) }
        }
        return r
    }

    /** Can the source kept for a title be asked for before searching? */
    fun canResume(saved: SavedSource): Boolean = saved.source?.let { wrongColours(it) } != true && saved.askable(linkedDebrids().map { it.id }).isNotEmpty()

    /**
     * "Resume with the same source": a link to the source played last time, without a search. Only once its
     * debrid says it's still cached, so nothing starts downloading. Returns the link (null: none), and whether
     * it was cached and still gave no link (so it isn't tried again).
     */
    suspend fun resume(saved: SavedSource, q: ScrapeQuery): Pair<String?, Boolean> = kotlinx.coroutines.coroutineScope {
        val s = saved.source ?: return@coroutineScope null to false
        val order = prefs.servicePriority
        val ids = saved.askable(linkedDebrids().map { it.id })
        val ask = linkedDebrids().filter { it.id in ids }.let { l -> if (order.isEmpty()) l else l.sortedBy { priorityOf(it.id, order) } }
        val started = System.currentTimeMillis()
        val answers = ask.map { d ->
            d to async {
                kotlinx.coroutines.withTimeoutOrNull(5_000L) {
                    try { d.checkCached(listOf(s.hash), q).any { it.equals(s.hash, true) } }
                    catch (e: kotlinx.coroutines.CancellationException) { throw e }
                    catch (e: Exception) { false }
                } ?: false
            }
        }
        var cached = false
        for ((d, answer) in answers) {
            if (!answer.await()) continue
            cached = true
            // Through this debrid and no other: one that doesn't have it would start downloading it.
            val link = resolve(s.copy(cachedOn = setOf(d.id), pinned = d.id), q) ?: continue
            AppLog.i("resolve", "resume: same source as last time, ready in ${System.currentTimeMillis() - started} ms without waiting for the search")
            return@coroutineScope link.first to false
        }
        AppLog.i("resolve", if (cached) "resume: last time's source gave no link, so the search decides" else "resume: last time's source isn't cached now, so the search decides")
        null to cached
    }

    /** The service the last link came from (the player starts with the link made just before it). */
    @Volatile var lastVia: String? = null

    private suspend fun resolveInner(source: Source, q: ScrapeQuery, allowUncached: Boolean, avoid: String?): Pair<String, String>? {
        // On your own server: its best address now, and only once it says it'll send the file.
        source.server?.let { ref -> return servers?.play(ref)?.let { it to source.provider } }
        source.directUrl?.let { return it to source.provider }
        // Already in your debrid cloud: a link straight to that file.
        source.cloud?.let { ref ->
            val d = debrids.firstOrNull { it.id == ref.service } ?: return null
            val started = System.currentTimeMillis()
            val link = cloud.link(d, ref)
            if (link == null) AppLog.w("resolve", "why: ${d.name} cloud: " + (com.adamsbuilds.valflix.core.RateGuard.problemSince(d.name, started) ?: "no link for that file"))
            return link?.let { it to d.name }
        }
        when (source.kind) {
            SourceKind.EASYNEWS -> return source.link?.let { scrapers.easynews.resolve(it) }?.let { it to "Easynews" }
            SourceKind.NZB -> return source.link?.let { runCatching { torbox.resolveNzb(it, source.name, q) }.getOrNull() }?.let { it to torbox.name }
            SourceKind.TORRENT -> {}
        }
        // Cached on more than one: your priority order decides which plays it.
        val order = prefs.servicePriority
        // A pinned row (a debrid filter, or Group sources off) plays through that debrid and no other.
        val linked = linkedDebrids().let { l -> if (order.isEmpty()) l else l.sortedBy { priorityOf(it.id, order) } }
            .let { l -> source.pinned?.let { p -> l.filter { it.id == p } } ?: l }
        val cached = linked.filter { it.id in source.cachedOn }
            // With no order of yours: the ones that say so themselves before one only the cache checker marked.
            .let { l -> if (order.isEmpty()) l.sortedBy { CacheChecker.isMarked(it.id, source.hash) } else l }
        // Several movies in one torrent: never downloaded unless you said yes to it, so not on another debrid either
        // when the one that has it can't play it.
        val whole = source.pack == Collections.PACK
        val all = if (((prefs.hideUncached || whole) && !allowUncached) || (whole && cached.isNotEmpty())) cached else cached + linked.filter { it.id !in source.cachedOn }
        val ordered = if (avoid == null) all else all.filter { it.name != avoid } + all.filter { it.name == avoid }
        if (ordered.isEmpty()) {
            AppLog.w("resolve", "why: no linked debrid has it cached" + if (source.pinned != null) " (pinned to ${source.pinned})" else "")
            return null
        }
        for (d in ordered) {
            val started = System.currentTimeMillis()
            val tried = runCatching { d.resolve(source, q) }
            // You left the page: stop here, rather than asking the next debrids and logging it as their error.
            if (tried.exceptionOrNull() is kotlinx.coroutines.CancellationException) throw tried.exceptionOrNull()!!
            // Found the episode, and it's over the limit: the same file on any other debrid.
            if (com.adamsbuilds.valflix.debrid.FilePick.overLimit) return null
            val url = tried.getOrNull()
            CacheChecker.turnedOut(d.id, d.name, source.hash, played = !url.isNullOrBlank())
            if (!url.isNullOrBlank()) return url to d.name
            // Why this debrid gave no link: what it refused with, or that it answered without a playable file.
            val why = tried.exceptionOrNull()?.let { "error ${it.javaClass.simpleName} ${it.message.orEmpty().take(120)}" }
                ?: com.adamsbuilds.valflix.core.RateGuard.problemSince(d.name, started)
                ?: "answered, but gave no playable link (no matching video file, or not ready)"
            AppLog.w("resolve", "why: ${d.name}: $why")
        }
        return null
    }
}
