package com.adamsbuilds.valflix.debrid

import com.adamsbuilds.valflix.accounts.Linkable
import com.adamsbuilds.valflix.core.Http
import com.adamsbuilds.valflix.core.objects
import com.adamsbuilds.valflix.scrape.Release
import com.adamsbuilds.valflix.scrape.ScrapeQuery
import com.adamsbuilds.valflix.scrape.Scrapers
import com.adamsbuilds.valflix.scrape.Source

abstract class DebridService : Linkable {
    /** Two-letter tag shown on cached sources: RD, PM, AD, TB, OC. */
    abstract val short: String

    /** Returns the subset of [hashes] that this service can play instantly. */
    abstract suspend fun checkCached(hashes: List<String>, q: ScrapeQuery): Set<String>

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

    /** Deletes one item from your account (Remove from cloud in Library). */
    open suspend fun removeFromCloud(item: CloudItem): Boolean = false
}

object FilePick {
    private val VIDEO = listOf(".mkv", ".mp4", ".avi", ".m4v", ".mov", ".ts", ".m2ts", ".wmv", ".webm", ".mpg", ".mpeg")

    /** A video file (not a sample). Trailers and teasers are told apart in [choose], where the title is known. */
    fun isVideo(name: String): Boolean {
        val n = name.lowercase()
        return VIDEO.any { n.endsWith(it) } && !Regex("""(?<![a-z])sample(?![a-z])""").containsMatchIn(n.substringAfterLast('/'))
    }

    private val extraFile = Regex("""(?i)(?<![a-z])(trailer|teaser|tsr|tlr|featurette|promo)(?![a-z])""")

    /** A trailer or teaser in a pack ("AvengersDoomsday_TSR1.2"), the title's own words left out ("Trailer Park Boys"). */
    private fun isExtra(path: String, q: ScrapeQuery): Boolean {
        var base = path.substringAfterLast('/').lowercase().replace(Regex("[._]+"), " ")
        (listOf(q.title) + q.aliases).map { it.lowercase().replace(Regex("[^a-z0-9]+"), " ").trim() }.filter { it.isNotBlank() }
            .forEach { t -> base = base.replace(t, " ") }
        return extraFile.containsMatchIn(base)
    }

    /** Largest video for movies; the file matching SxxEyy for episodes (Red Light's resolve_magnet rules). */
    fun <T> pick(files: List<T>, name: (T) -> String, size: (T) -> Long, q: ScrapeQuery): T? =
        choose(files, name, size, q).also { f ->
            // Which file of the torrent plays (and its size): a 0-byte or wrong file shows here.
            com.adamsbuilds.valflix.core.AppLog.i(
                "resolve",
                if (f == null) "no matching file among ${files.size}"
                else "file: ${name(f).takeLast(140)} · ${"%.2f".format(size(f) / 1_073_741_824.0)} GB (of ${files.size} files)",
            )
        }

    /** [pick] without the log line (the cloud search tries many). */
    fun <T> choose(files: List<T>, name: (T) -> String, size: (T) -> Long, q: ScrapeQuery): T? {
        val videos = files.filter { isVideo(name(it)) && !isExtra(name(it), q) }
        if (videos.isEmpty()) return null
        if (q.isMovie) return videos.maxByOrNull(size)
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
                val folder = com.adamsbuilds.valflix.scrape.NameSearch.clean(path.substringBeforeLast('/', "").substringAfterLast('/'))
                val folderSeason = seasonFolder.matchEntire(folder)?.groupValues?.get(1)?.toIntOrNull()
                (folderSeason == null || folderSeason == s) &&
                    com.adamsbuilds.valflix.scrape.NameSearch.absoluteMatch(path.substringAfterLast('/'), q) == ""
            }.maxByOrNull(size)?.let { return it }
        }
        return if (videos.size == 1) videos.first() else null
    }

    /** A folder that's just a season ("Season 2", "S02"). */
    private val seasonFolder = Regex("""(?:season|s)\s*0*(\d{1,2})""")
}

/**
 * Red Light's trick for services whose own instant-availability endpoint is gone (Real-Debrid,
 * AllDebrid): ask Torrentio configured with the user's key which hashes come back cached.
 */
object TorrentioCacheCheck {
    private val HASH = Regex("""(?<![a-fA-F0-9])([a-fA-F0-9]{40})(?![a-fA-F0-9])""")

    suspend fun cached(config: String, marker: String, q: ScrapeQuery): Set<String> {
        val base = "https://torrentio.strem.fun/$config"
        val res = Http.get(Scrapers.stremioUrl(base, q), timeoutSec = 12)
        if (!res.ok) return emptySet()
        val streams = res.obj()?.optJSONArray("streams")?.objects() ?: return emptySet()
        return streams.filter { (it.optString("name") + it.optString("title")).contains(marker) }
            .mapNotNull { s ->
                Scrapers.normalizeHash(s.optString("infoHash"))
                    ?: HASH.find(s.optString("url"))?.groupValues?.get(1)?.lowercase()
            }.toSet()
    }
}
