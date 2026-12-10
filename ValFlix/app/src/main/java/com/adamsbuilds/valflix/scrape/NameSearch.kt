package com.adamsbuilds.valflix.scrape

import com.adamsbuilds.valflix.core.Http
import com.adamsbuilds.valflix.core.objects
import com.adamsbuilds.valflix.core.str
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeoutOrNull
import java.net.URLEncoder

/**
 * Scrapers that search by name (Nyaa, AnimeTosho, The Pirate Bay, TorrentDownloads, Easynews,
 * Usenet) instead of by IMDb id. Ported from Red Light's native_torrents.py: the same search
 * queries, then a title check so only releases of the right movie/show are kept.
 */
object NameSearch {
    const val BROWSER_UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"

    fun enc(s: String): String = URLEncoder.encode(s, "UTF-8")

    /** Lower-case words only: "Frieren: Beyond Journey's End" -> "frieren beyond journeys end". */
    fun clean(s: String): String = s.lowercase()
        .replace("&", " and ")
        .replace(Regex("['’`]"), "")
        .replace(Regex("[^a-z0-9]+"), " ")
        .trim()

    private val leadingTags = Regex("""^(\s*[\[(【][^\])】]*[\])】][\s._-]*)+""")
    /** A website in front of the name ("www.1TamilMV.ceo - Street Fighter (2026)…"). */
    private val sitePrefix = Regex(
        """(?i)^\s*(?:www\.)?[a-z0-9-]+(?:\.[a-z0-9-]+)?\.(?:com|net|org|io|ceo|to|me|tv|cc|ws|ru|pl|in|co|xyz|se|nl|info|biz|club|site|one|""" +
            """li|pw|ag|lol|vip|pro|top|app|link|live|mx|uk|eu|ch|it|fr|de|es|pt|br|cz|sk|hu|ro|bz|is|re|si|lt|lv|fi|dk|no|at|be|cx|nu|ms|gg|sx|st)\s*[-–:|]+\s*""",
    )
    private val yearRe = Regex("""(?<!\d)(19\d{2}|20\d{2})(?!\d)""")
    /** "season 2", "part 3", "cour 2", "vol 1", "movie 2", "S2", "3rd season": numbers that aren't episodes. */
    /** The season a cleaned name says it is: "season 2", "s2", "2nd season". */
    private val seasonSaid = Regex("""(?<![a-z0-9])(?:season|s)\s*0?(\d{1,2})(?![a-z0-9])|(?<![a-z0-9])(\d{1,2})(?:st|nd|rd|th)\s+season(?![a-z0-9])""")
    private val notEpisode = Regex(
        """(?<![a-z0-9])(?:(?:season|part|cour|vol|volume|movie|film|chapter|arc|s)\s*\d{1,2}|\d{1,2}(?:st|nd|rd|th)\s+(?:season|part|cour))(?![a-z0-9])""",
        RegexOption.IGNORE_CASE,
    )

    /** Search queries for a title, like Red Light's name_search_queries. */
    fun queries(q: ScrapeQuery, max: Int = 4): List<String> {
        val title = clean(q.title)
        if (title.isBlank()) return emptyList()
        val out = LinkedHashSet<String>()
        val aliases = q.aliases.map(::clean).filter { it.isNotBlank() && it != title }
        if (q.isMovie) {
            out += if (q.year > 0) "$title ${q.year}" else title
            aliases.forEach { out += if (q.year > 0) "$it ${q.year}" else it }
        } else {
            val s = q.season ?: 1
            val e = q.episode ?: 1
            out += "$title S%02dE%02d".format(s, e)
            q.absoluteEpisode?.takeIf { q.isAnime && it > 0 }?.let { abs ->
                out += "$title - %02d".format(abs)
                out += "$title $abs"
            }
            aliases.take(2).forEach { out += "$it S%02dE%02d".format(s, e) }
            if (q.isAnime) aliases.take(1).forEach { a -> q.absoluteEpisode?.let { out += "$a - %02d".format(it) } }
        }
        return out.take(max)
    }

    /** The release starts with the title (or an alias), after any [Group] tags. */
    fun titleMatches(release: String, q: ScrapeQuery): Boolean {
        val r = clean(release.replace(leadingTags, "").replace(sitePrefix, "").replace(leadingTags, ""))
        val titles = (listOf(q.title) + q.aliases).map(::clean).filter { it.isNotBlank() }.distinct()
        return titles.any { t ->
            val noThe = t.removePrefix("the ")
            r == t || r.startsWith("$t ") || r == noThe || r.startsWith("$noThe ")
        }
    }

    /**
     * Red Light's filter_and_build_sources for name searches: keep only releases that start with
     * the title, then match the year (movies) or the episode / season pack / anime numbering.
     * null = no match, "" = this movie or episode, "season" / "show" = a pack that should hold it.
     */
    fun releaseMatch(name: String, q: ScrapeQuery): String? {
        if (!titleMatches(name, q)) return null
        if (q.isMovie) {
            if (Release.hasEpisodeTag(name) || !yearMatches(name, q.year)) return null
            return ""
        }
        val s = q.season ?: 1
        val e = q.episode ?: 1
        Release.episodeMatch(name, s, e)?.let { return it }
        if (Release.hasEpisodeTag(name)) return null
        if (q.isAnime || q.absoluteEpisode != null) absoluteMatch(name, q)?.let { return it }
        return null
    }

    /** No year in the name, or a year within one of the movie's. */
    fun yearMatches(release: String, year: Int): Boolean {
        if (year <= 0) return true
        val years = yearRe.findAll(release).map { it.value.toInt() }.toList()
        return years.isEmpty() || years.any { kotlin.math.abs(it - year) <= 1 }
    }

    /**
     * Anime numbering ("Show - 27", "[Batch] Show 01-28"): null = no match, "" = this episode,
     * "season" = a batch that includes it.
     */
    fun absoluteMatch(release: String, q: ScrapeQuery): String? {
        val abs = q.absoluteEpisode ?: return null
        val cleaned = clean(release.replace(leadingTags, ""))
        val titles = (listOf(q.title) + q.aliases).map(::clean).filter { it.isNotBlank() }
        // Numbers that name a season, part, cour or movie ("The Final Season Part 3 - 02",
        // "3rd Season - 05") aren't the episode: they're taken out before looking for it.
        val rest = (titles.firstNotNullOfOrNull { t -> if (cleaned.startsWith("$t ")) cleaned.removePrefix("$t ") else null } ?: cleaned)
            .replace(notEpisode, " ")
        // A release that names another season ("Final Season - 03", "2nd Season - 03", "S2 - 03")
        // numbers its episodes within that season: its "03" isn't this show's episode 3.
        val named = (titles.firstNotNullOfOrNull { t -> if (cleaned.startsWith("$t ")) cleaned.removePrefix("$t ") else null } ?: cleaned)
        val saidSeason = seasonSaid.find(named)?.let { m -> (m.groups[1] ?: m.groups[2])?.value?.toIntOrNull() }
        val otherSeason = (saidSeason != null && saidSeason != q.season) ||
            (saidSeason == null && q.season == 1 && Regex("""(?:^| )final season(?: |$)""").containsMatchIn(named))
        // "Show OAD (01-08)", "Show OVA - 03", "Show Specials": extras numbered on their own, not the
        // show's episodes (packs like "Show 01-87 + OVA" start with the numbers, so they still count).
        val specials = q.season != 0 && Regex("""^(?:oads?|ovas?|onas?|specials?|sp|movies?|films?)(?: |$)""").containsMatchIn(named)
        if (otherSeason || specials) return null
        val numbers = listOfNotNull(abs, q.episode.takeIf { q.season == 1 }).distinct()
        for (n in numbers) {
            if (Regex("""(?:^| )(?:e|ep|episode )?0*$n(?:v\d+)?(?: |$)""").containsMatchIn(rest.take(40))) return ""
        }
        val range = Regex("""(?<![\dx])0*(\d{1,4})\s*[-~]\s*0*(\d{1,4})(?![\dp])""", RegexOption.IGNORE_CASE)
        range.findAll(release.replace(leadingTags, "").replace(notEpisode, " ")).forEach { m ->
            val a = m.groupValues[1].toInt()
            val b = m.groupValues[2].toInt()
            if (b > a && b - a < 500 && abs in a..b) return "season"
        }
        return null
    }

    /** Runs [search] for each query at once and merges the hits by hash (first one wins). */
    suspend fun merged(queries: List<String>, timeoutSec: Int, search: suspend (String) -> List<RawHit>): List<RawHit> = coroutineScope {
        val lists = queries.map { query ->
            async { withTimeoutOrNull(timeoutSec * 1000L) { runCatching { search(query) }.getOrNull() }.orEmpty() }
        }.map { it.await() }
        val seen = HashSet<String>()
        lists.flatten().filter { seen.add(it.hash) }
    }

    // ---------------------------------------------------------------- sites

    private val item = Regex("<item>(.*?)</item>", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
    private fun tag(block: String, name: String): String {
        val m = Regex("<$name>(.*?)</$name>", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)).find(block) ?: return ""
        var v = m.groupValues[1].trim()
        Regex("""<!\[CDATA\[(.*?)]]>""", RegexOption.DOT_MATCHES_ALL).find(v)?.let { v = it.groupValues[1].trim() }
        return v.replace("&amp;", "&").replace("&quot;", "\"").replace("&lt;", "<").replace("&gt;", ">").replace("&#39;", "'")
    }

    private fun gbFromBytes(v: Any?): Double = (v?.toString()?.toDoubleOrNull() ?: 0.0).let { if (it > 0) it / 1073741824.0 else 0.0 }

    /** Nyaa's RSS search. [category]: "0_0" all, "1_2" anime English-translated, "1_0" all anime. */
    suspend fun nyaa(base: String, query: String, category: String, timeout: Int): List<RawHit> {
        val res = Http.get(
            "$base/?page=rss&c=$category&f=0&q=${enc(query)}",
            mapOf("User-Agent" to BROWSER_UA, "Accept" to "application/rss+xml, application/xml, text/xml, */*"),
            timeoutSec = timeout,
        )
        if (!res.ok) return emptyList()
        return item.findAll(res.body).mapNotNull { m ->
            val b = m.groupValues[1]
            val hash = Scrapers.normalizeHash(tag(b, "nyaa:infoHash")) ?: return@mapNotNull null
            val name = tag(b, "title").ifBlank { return@mapNotNull null }
            RawHit(hash, name, Scrapers.parseSizeGb(tag(b, "nyaa:size")), tag(b, "nyaa:seeders").toIntOrNull() ?: 0, null)
        }.toList()
    }

    /** AnimeTosho's JSON feed search. */
    suspend fun animeTosho(base: String, query: String, timeout: Int): List<RawHit> {
        val res = Http.get("$base/json?q=${enc(query)}", timeoutSec = timeout)
        if (!res.ok) return emptyList()
        return res.arr()?.objects().orEmpty().mapNotNull { raw ->
            val hash = Scrapers.normalizeHash(raw.str("info_hash")) ?: return@mapNotNull null
            val name = raw.str("torrent_name") ?: raw.str("title") ?: return@mapNotNull null
            RawHit(hash, name, gbFromBytes(raw.opt("total_size")), raw.optInt("seeders", 0), null)
        }
    }

    /** The Pirate Bay through apibay's JSON search. */
    suspend fun pirateBay(base: String, query: String, timeout: Int): List<RawHit> {
        val res = Http.get("$base/q.php?q=${enc(query)}&cat=0", timeoutSec = timeout)
        if (!res.ok) return emptyList()
        return res.arr()?.objects().orEmpty().mapNotNull { raw ->
            val name = raw.optString("name").trim()
            if (name.isBlank() || name.equals("No results returned", true)) return@mapNotNull null
            val hash = Scrapers.normalizeHash(raw.str("info_hash") ?: raw.str("infoHash")) ?: return@mapNotNull null
            if (hash.all { it == '0' }) return@mapNotNull null
            RawHit(hash, name, gbFromBytes(raw.opt("size")), raw.optString("seeders").toIntOrNull() ?: 0, null)
        }
    }

    /** TorrentDownloads: its RSS search, plus torrentdownload.info's results page for the main query. */
    suspend fun torrentDownloads(base: String, query: String, movie: Boolean, withInfo: Boolean, timeout: Int): List<RawHit> = coroutineScope {
        val headers = mapOf("User-Agent" to BROWSER_UA, "Accept" to "application/rss+xml, application/xml, text/xml, text/html, */*")
        val rss = async {
            val res = Http.get("$base/rss.xml?new=1&type=search&cid=${if (movie) 4 else 8}&search=${enc(query).replace("+", "%20")}", headers, timeout)
            if (!res.ok) emptyList() else item.findAll(res.body).mapNotNull { m ->
                val b = m.groupValues[1]
                val hash = Scrapers.normalizeHash(tag(b, "info_hash")) ?: return@mapNotNull null
                val name = tag(b, "title").ifBlank { return@mapNotNull null }
                val sizeText = tag(b, "size")
                val size = if (sizeText.all { it.isDigit() } && sizeText.isNotBlank()) gbFromBytes(sizeText) else Scrapers.parseSizeGb(sizeText)
                RawHit(hash, name, size, tag(b, "seeders").toIntOrNull() ?: 0, null)
            }.toList()
        }
        val info = async {
            if (!withInfo) return@async emptyList<RawHit>()
            val res = Http.get("https://www.torrentdownload.info/search?q=${enc(query)}", headers, timeout)
            if (!res.ok) return@async emptyList<RawHit>()
            val rows = Regex("<tr.*?>(.*?)</tr>", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)).findAll(res.body)
            rows.mapNotNull { r ->
                val row = r.groupValues[1]
                if (row.contains("<th", true) || row.contains("nofollow", true)) return@mapNotNull null
                val cols = Regex("<td.*?>(.+?)</td>", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)).findAll(row).map { it.groupValues[1] }.toList()
                if (cols.size < 3) return@mapNotNull null
                val href = Regex("""href\s*=\s*["']/([^"']+)["']""", RegexOption.IGNORE_CASE).find(cols[0])?.groupValues?.get(1) ?: return@mapNotNull null
                val parts = href.split('/')
                if (parts.size < 2) return@mapNotNull null
                val hash = Scrapers.normalizeHash(parts[0]) ?: return@mapNotNull null
                val name = java.net.URLDecoder.decode(parts[1], "UTF-8").replace("&amp;", "&").replace('-', ' ').replace('_', ' ').trim()
                val strip = { s: String -> s.replace(Regex("<[^>]+>"), "") }
                val seeders = strip(cols.getOrElse(3) { "" }).filter { it.isDigit() }.toIntOrNull() ?: 0
                RawHit(hash, name, Scrapers.parseSizeGb(strip(cols[2])), seeders, null)
            }.toList()
        }
        val byHash = LinkedHashMap<String, RawHit>()
        (rss.await() + info.await()).forEach { h -> if ((byHash[h.hash]?.sizeGb ?: -1.0) < h.sizeGb) byHash[h.hash] = h }
        byHash.values.toList()
    }
}
