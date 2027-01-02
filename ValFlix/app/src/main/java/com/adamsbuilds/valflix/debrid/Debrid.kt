package com.adamsbuilds.valflix.debrid

import com.adamsbuilds.valflix.accounts.Linkable
import com.adamsbuilds.valflix.scrape.Release
import com.adamsbuilds.valflix.scrape.ScrapeQuery
import com.adamsbuilds.valflix.scrape.Source

abstract class DebridService : Linkable {
    /** Two-letter tag shown on cached sources: RD, PM, AD, TB, OC. */
    abstract val short: String

    /** Returns the subset of [hashes] that this service can play instantly. */
    abstract suspend fun checkCached(hashes: List<String>, q: ScrapeQuery): Set<String>

    /** This account's key, for a server that looks up what's cached here ([com.adamsbuilds.valflix.scrape.CacheChecker]). */
    open suspend fun checkerKey(): String? = null

    /** A cached torrent's files with their sizes, without adding anything to the account (null: this service can't). */
    open suspend fun look(source: Source): List<CloudFile>? = null

    /** Turns a cached torrent into a direct, playable https link (null when it can't). */
    abstract suspend fun resolve(source: Source, q: ScrapeQuery): String?

    // ---- Your debrid cloud (Scrape debrid cloud, the cloud rows in Library) ----

    /** This service can list what's in your account. */
    open val hasCloud: Boolean get() = false

    /** Everything finished in your account (null when it couldn't be read). Files may come later ([cloudFiles]). */
    open suspend fun cloudList(): List<CloudItem>? = null

    /** An item's files, for services that don't list them with the item. */
    open suspend fun cloudFiles(item: CloudItem): List<CloudFile> = item.files.orEmpty()

    /** A playable link to one file in your cloud. */
    open suspend fun cloudLink(ref: CloudRef): String? = null

    /** Adds a torrent to your account to keep (Add packs to cloud, Add to debrid cloud). */
    open suspend fun keepInCloud(source: Source): Boolean = false

    /** Why the last [keepInCloud] was refused, in a few words from the service's own answer (null: no reason given). */
    @Volatile var lastCloudError: String? = null

    /** Notes the service's reason for refusing an add ([lastCloudError]) and returns false. */
    protected fun refused(reason: String?): Boolean {
        lastCloudError = CloudErrors.brief(reason)
        return false
    }

    /**
     * Notes an item just added to make a link as ValFlix's own ([TempItems]), unless it was in your account
     * [before] (null: that couldn't be read, so it's left alone in case it's yours).
     */
    protected fun noteTemp(prefs: com.adamsbuilds.valflix.core.Prefs, before: Set<String>?, itemId: String, name: String, hash: String) {
        if (TempItems.isOurs(prefs, id, itemId)) return
        when {
            before == null -> com.adamsbuilds.valflix.core.AppLog.w("temp", "${this.name}: your list couldn't be read first, so this one stays in case it's yours: ${name.take(100)}")
            itemId in before -> com.adamsbuilds.valflix.core.AppLog.i("temp", "${this.name}: already in your account, so it stays: ${name.take(100)}")
            else -> TempItems.added(prefs, this, itemId, name, hash)
        }
    }
    protected fun noteTemp(prefs: com.adamsbuilds.valflix.core.Prefs, before: Set<String>?, itemId: String, source: Source) =
        noteTemp(prefs, before, itemId, source.name, source.hash)

    /** Deletes one item from your account (Remove from cloud in Library). True when it's gone, or was already. */
    open suspend fun removeFromCloud(item: CloudItem): Boolean = false

    /**
     * Which of [hashes] have finished downloading into your account (null when it couldn't be asked).
     * The cloud list holds only finished torrents on most services; Premiumize asks its transfers.
     */
    open suspend fun readyHashes(hashes: List<String>): Set<String>? {
        val items = cloudList() ?: return null
        val have = items.mapNotNull { it.hash?.lowercase() }.toSet()
        return hashes.map { it.lowercase() }.filter { it in have }.toSet()
    }
}

object FilePick {
    private val VIDEO = listOf(".mkv", ".mp4", ".avi", ".m4v", ".mov", ".ts", ".m2ts", ".wmv", ".webm", ".mpg", ".mpeg")

    /** A video file (not a sample). Trailers and teasers are told apart in [choose], where the title is known. */
    fun isVideo(name: String): Boolean {
        val n = name.lowercase()
        return VIDEO.any { n.endsWith(it) } && !sample.containsMatchIn(n.substringAfterLast('/'))
    }

    // Made once: a season's packs have thousands of files, and making these for each one took a search several seconds.
    private val sample = Regex("""(?<![a-z])sample(?![a-z])""")
    private val dots = Regex("[._]+")
    private val notPlain = Regex("[^a-z0-9]+")
    private val extraWords = listOf("trailer", "teaser", "tsr", "tlr", "featurette", "promo")

    private val extraFile = Regex("""(?i)(?<![a-z])(trailer|teaser|tsr|tlr|featurette|promo)(?![a-z])""")

    /** A trailer or teaser in a pack ("AvengersDoomsday_TSR1.2"), the title's own words left out ("Trailer Park Boys"). */
    private fun isExtra(path: String, q: ScrapeQuery): Boolean {
        val file = path.substringAfterLast('/').lowercase()
        // Nearly every file has none of the words at all: nothing to work out.
        if (extraWords.none { it in file }) return false
        var base = file.replace(dots, " ")
        (listOf(q.title) + q.aliases).map { it.lowercase().replace(notPlain, " ").trim() }.filter { it.isNotBlank() }
            .forEach { t -> base = base.replace(t, " ") }
        return extraFile.containsMatchIn(base)
    }

    /** The file last picked out of a torrent: its name tells the player an old format (WMV) it can't open itself. */
    @Volatile var lastPicked: String? = null
        private set

    /** The last [pick] found the file, but it's over the source's [Source.maxGb] (or its size isn't given). */
    @Volatile var overLimit: Boolean = false
        private set

    /** Before a new link is made: nothing picked yet, so nothing is carried over from the last thing played. */
    fun forget() {
        lastPicked = null
        overLimit = false
        com.adamsbuilds.valflix.player.DiscLanguages.reset()
    }

    /**
     * The movie's own file ([com.adamsbuilds.valflix.scrape.Collections.pick]: the one [source] names, then by title and year);
     * the file matching SxxEyy for episodes (Red Light's resolve_magnet rules).
     */
    fun <T> pick(files: List<T>, name: (T) -> String, size: (T) -> Long, q: ScrapeQuery, source: Source? = null): T? {
        val f = choose(files, name, size, q, source?.name, source?.pack == com.adamsbuilds.valflix.scrape.Collections.PACK)
        lastPicked = f?.let(name)
        com.adamsbuilds.valflix.player.DiscLanguages.reset()
        // Which file of the torrent plays (and its size): a 0-byte or wrong file shows here.
        com.adamsbuilds.valflix.core.AppLog.i(
            "resolve",
            if (f == null) "no matching file among ${files.size}" + (if (q.isMovie) " (e.g. ${files.take(3).joinToString(" · ") { name(it).substringAfterLast('/').take(60) }})" else "")
            else "file: ${name(f).takeLast(140)} · ${"%.2f".format(size(f) / 1_073_741_824.0)} GB (of ${files.size} files)",
        )
        // Exact sizes for the source list from now on, whichever service it was.
        if (source != null && source.kind == com.adamsbuilds.valflix.scrape.SourceKind.TORRENT) TorrentFiles.put(source.hash, files.map { CloudFile("", name(it), size(it)) })
        val max = source?.maxGb ?: 0.0
        if (f != null && max > 0 && (size(f) <= 0 || size(f) / 1_073_741_824.0 > max)) {
            overLimit = true
            com.adamsbuilds.valflix.core.AppLog.i("resolve", "that's over the %.1f GB limit, not played".format(max))
            return null
        }
        return f
    }

    /**
     * Exact sizes in bytes: the file that would play, and the whole torrent when it's a pack (0 when it isn't), with
     * how many episodes are in it. Null when no file fits.
     */
    fun packSizes(files: List<CloudFile>, q: ScrapeQuery, named: String? = null): Triple<Long, Long, Int>? {
        val f = chosen(files, q, named)?.takeIf { it.bytes > 0 } ?: return null
        val n = episodesBeside(files, f)
        return Triple(f.bytes, if (n > 1) files.sumOf { it.bytes } else 0L, if (n > 1) n else 0)
    }

    /** The torrent's files are known, and this episode isn't one of them (a season pack that stops before it). */
    fun lacks(source: Source, q: ScrapeQuery): Boolean {
        if (q.isMovie || source.kind != com.adamsbuilds.valflix.scrape.SourceKind.TORRENT || source.directUrl != null || source.cloud != null) return false
        val files = TorrentFiles.get(source.hash) ?: return false
        return chosen(files, q, source.name) == null
    }

    /**
     * [choose] on a torrent's known files, worked out once per search: its size, whether it has the episode and whether
     * it's a pack each ask, and for a long anime's packs that was the same few thousand files over and over.
     */
    private fun chosen(files: List<CloudFile>, q: ScrapeQuery, named: String?): CloudFile? {
        val memo = picks.takeIf { it.of === q } ?: Picks(q).also { picks = it }
        // (A movie's goes by the release's name too; an episode's doesn't.)
        val key = System.identityHashCode(files).toString() + if (q.isMovie) "|$named" else ""
        memo.known[key]?.takeIf { it.files === files }?.let { return it.file }
        return choose(files, { it.path }, { it.bytes }, q, named).also { if (memo.known.size < 2_000) memo.known[key] = Pick(files, it) }
    }
    private class Pick(val files: List<CloudFile>, val file: CloudFile?)
    private class Picks(val of: ScrapeQuery?) { val known = java.util.concurrent.ConcurrentHashMap<String, Pick>() }
    @Volatile private var picks = Picks(null)

    /** Videos of about an episode's size, [f] included: an episode with a short clip or opening beside it isn't a pack. */
    fun episodesBeside(files: List<CloudFile>, f: CloudFile): Int = files.count { it == f || isVideo(it.path) && it.bytes >= f.bytes / 4 }

    /** [pick] without the log line (the cloud search tries many). */
    fun <T> choose(files: List<T>, name: (T) -> String, size: (T) -> Long, q: ScrapeQuery, named: String? = null, collection: Boolean = false): T? {
        val videos = files.filter { isVideo(name(it)) && !isExtra(name(it), q) }
        if (videos.isEmpty()) return null
        if (q.isMovie) return com.adamsbuilds.valflix.scrape.Collections.pick(videos, name, size, q, named, collection)
        val s = q.season ?: return videos.maxByOrNull(size)
        val e = q.episode ?: return videos.maxByOrNull(size)
        val matches = videos.filter {
            val base = name(it).substringAfterLast('/')
            Release.hasEpisodeTag(base) && Release.episodeMatch(base, s, e) != null
        }
        matches.maxByOrNull(size)?.let { return it }
        // Anime batches name files by episode number ("[Group] Show - 03.mkv", "Show S1 - 03"),
        // not SxxEyy: match those the same way as anime search results, skipping other seasons' folders.
        if (q.isAnime || q.absoluteEpisode != null) {
            videos.filter { f ->
                val path = name(f)
                if (!com.adamsbuilds.valflix.scrape.NameSearch.mayBeNumbered(path.substringAfterLast('/'), q)) return@filter false
                val folder = com.adamsbuilds.valflix.scrape.NameSearch.clean(path.substringBeforeLast('/', "").substringAfterLast('/'))
                val folderSeason = seasonFolder.matchEntire(folder)?.groupValues?.get(1)?.toIntOrNull()
                (folderSeason == null || folderSeason == s) &&
                    com.adamsbuilds.valflix.scrape.NameSearch.absoluteMatch(path.substringAfterLast('/'), q) == ""
            }.maxByOrNull(size)?.let { return it }
        }
        // The only video, when its name doesn't say which episode it is. One that says another episode isn't played for
        // this one (a "season" torrent holding just episode 1 so far). Anime keeps it: it's often numbered another way.
        val only = videos.singleOrNull() ?: return null
        val says = Release.hasEpisodeTag(name(only).substringAfterLast('/'))
        return only.takeIf { !says || q.isAnime || q.absoluteEpisode != null }
    }

    /** A folder that's just a season ("Season 2", "S02"). */
    private val seasonFolder = Regex("""(?:season|s)\s*0*(\d{1,2})""")
}

/** A debrid's reason for refusing an add, put briefly for people ("infringing_file" → "it's flagged as an infringing file"). */
object CloudErrors {
    private val known = mapOf(
        "infringing_file" to "it's flagged as an infringing file",
        "infringing file" to "it's flagged as an infringing file",
        "too_many_active_downloads" to "too many downloads are already running",
        "too_many_requests" to "too many requests right now, try again in a minute",
        "unavailable_file" to "the file isn't available",
        "magnet_invalid" to "the torrent link isn't valid",
        "magnet_conversion" to "it couldn't read the torrent",
        "torrent_too_big" to "it's too big for your account",
        "too_big" to "it's too big for your account",
        "not_premium" to "your account isn't premium",
        "permission_denied" to "your account isn't allowed to do that",
        "bad_token" to "the sign-in has expired, link it again",
        "account_locked" to "your account is locked",
        "disk_quota" to "your cloud is full",
        "no_files" to "it couldn't get the torrent's file list (likely no one is sharing it)",
        "parameter_missing" to "it couldn't get the torrent's file list yet, try again",
    )

    fun brief(raw: String?): String? {
        val r = raw?.trim()?.takeIf { it.isNotBlank() && it != "null" } ?: return null
        known[r.lowercase()]?.let { return it }
        known.entries.firstOrNull { r.lowercase().contains(it.key) }?.let { return it.value }
        return r.replace('_', ' ').removeSuffix(".").take(90).replaceFirstChar { it.lowercase() }
    }
}
