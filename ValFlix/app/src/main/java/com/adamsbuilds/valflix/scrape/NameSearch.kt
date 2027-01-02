package com.adamsbuilds.valflix.scrape

import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeoutOrNull
import java.net.URLEncoder

/**
 * Searching by name (torrent indexers, Easynews, Usenet) instead of by IMDb id. Adapted from Red
 * Light's native_torrents.py: the same search queries, then a title check so only releases of the
 * right movie/show are kept.
 */
object NameSearch {
    fun enc(s: String): String = URLEncoder.encode(s, "UTF-8")

    /** Lower-case words only: "Frieren: Beyond Journey's End" -> "frieren beyond journeys end". */
    fun clean(s: String): String = s.lowercase()
        .replace("&", " and ")
        .replace(quotes, "")
        .replace(notPlain, " ")
        .trim()
    // Made once: a search cleans tens of thousands of names.
    private val quotes = Regex("['’`]")
    private val notPlain = Regex("[^a-z0-9]+")

    /** A title's names, cleaned once for a search instead of again for every result and every file in every pack. */
    private class Names(val of: ScrapeQuery) {
        val own = (listOf(of.title) + of.aliases).map(::clean).filter { it.isNotBlank() }
        val all = (listOf(of.title) + of.aliases + of.names).map(::clean).filter { it.isNotBlank() }.distinct()
        val starts = all.flatMap { t -> listOf(t, t.removePrefix("the ")) }.distinct().map { it to "$it " }
    }
    @Volatile private var lastNames: Names? = null
    private fun names(q: ScrapeQuery): Names = lastNames?.takeIf { it.of === q } ?: Names(q).also { lastNames = it }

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
        return names(q).starts.any { (t, more) -> r == t || r.startsWith(more) }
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
        val titles = names(q).own
        val named = titles.firstNotNullOfOrNull { t -> if (cleaned.startsWith("$t ")) cleaned.removePrefix("$t ") else null } ?: cleaned
        // Numbers that name a season, part, cour or movie ("The Final Season Part 3 - 02",
        // "3rd Season - 05") aren't the episode: they're taken out before looking for it.
        val rest = named.replace(notEpisode, " ")
        // A release that names another season ("Final Season - 03", "2nd Season - 03", "S2 - 03")
        // numbers its episodes within that season: its "03" isn't this show's episode 3.
        val saidSeason = seasonSaid.find(named)?.let { m -> (m.groups[1] ?: m.groups[2])?.value?.toIntOrNull() }
        val otherSeason = (saidSeason != null && saidSeason != q.season) ||
            (saidSeason == null && q.season == 1 && finalSeason.containsMatchIn(named))
        // "Show OAD (01-08)", "Show OVA - 03", "Show Specials": extras numbered on their own, not the
        // show's episodes (packs like "Show 01-87 + OVA" start with the numbers, so they still count).
        val specials = q.season != 0 && ownNumbers.containsMatchIn(named)
        if (otherSeason || specials) return null
        val numbers = listOfNotNull(abs, q.episode.takeIf { q.season == 1 }).distinct()
        for (n in numbers) {
            if (numbered(n).containsMatchIn(rest.take(40))) return ""
        }
        range.findAll(release.replace(leadingTags, "").replace(notEpisode, " ")).forEach { m ->
            val a = m.groupValues[1].toInt()
            val b = m.groupValues[2].toInt()
            if (b > a && b - a < 500 && abs in a..b) return "season"
        }
        return null
    }

    private val finalSeason = Regex("""(?:^| )final season(?: |$)""")
    private val ownNumbers = Regex("""^(?:oads?|ovas?|onas?|specials?|sp|movies?|films?)(?: |$)""")
    private val range = Regex("""(?<![\dx])0*(\d{1,4})\s*[-~]\s*0*(\d{1,4})(?![\dp])""", RegexOption.IGNORE_CASE)
    private val numbers = java.util.concurrent.ConcurrentHashMap<Int, Regex>()
    private fun numbered(n: Int): Regex = numbers.getOrPut(n) { Regex("""(?:^| )(?:e|ep|episode )?0*$n(?:v\d+)?(?: |$)""") }

    /** A file that could be episode [q] by its number: one without that number in its name can't ([absoluteMatch] says "" for none of those). */
    fun mayBeNumbered(file: String, q: ScrapeQuery): Boolean {
        val abs = q.absoluteEpisode ?: return false
        return abs.toString() in file || q.season == 1 && q.episode != null && q.episode.toString() in file
    }

    /** Runs [search] for each query at once and merges the hits by hash (first one wins). */
    suspend fun merged(queries: List<String>, timeoutSec: Int, search: suspend (String) -> List<RawHit>): List<RawHit> = coroutineScope {
        val lists = queries.map { query ->
            async { withTimeoutOrNull(timeoutSec * 1000L) { runCatching { search(query) }.getOrNull() }.orEmpty() }
        }.map { it.await() }
        val seen = HashSet<String>()
        lists.flatten().filter { seen.add(it.hash) }
    }
}
