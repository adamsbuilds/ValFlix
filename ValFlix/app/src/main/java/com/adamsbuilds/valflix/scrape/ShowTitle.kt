package com.adamsbuilds.valflix.scrape

/**
 * Is a show result really this show? Add-ons are asked by id, but some hand back other shows with the same
 * episode number ("24 S01E01" for Berserk S1 E1). Release names vary a lot (short forms, translations, an anime's
 * Japanese name, no title at all), so a name that isn't recognized is never called another show on that alone:
 * TMDb is asked what it is ([decide]), and only one it knows as a different show is.
 */
object ShowTitle {
    /** Named as this show. */
    const val OK = 0
    /** One half of the title ("Kimetsu no Yaiba" for "Demon Slayer: Kimetsu no Yaiba"): this show, unless TMDb says that's another one. */
    const val HALF = 1
    /** The name doesn't say which show ("S01E01.mkv"), or not in Latin letters. */
    const val UNSAID = 2
    /** Might be a different one: more words than the title ("Berserk of Gluttony"), another version's year, only some of its words. */
    const val DOUBTFUL = 3
    /** A name that shares nothing with the ones known for the show. */
    const val UNKNOWN = 4
    /** Another show: TMDb knows that name as a different one. */
    const val OTHER = 5

    /** How well a name fits, with the [title] (and [year] after it) it gives, for asking TMDb about. */
    data class Fit(val level: Int, val title: String = "", val year: Int = 0)

    /** Lower-case words, accents dropped ("Pokémon" → "pokemon"). */
    fun clean(s: String): String =
        NameSearch.clean(java.text.Normalizer.normalize(s, java.text.Normalizer.Form.NFD).replace(Regex("\\p{Mn}+"), ""))

    /**
     * What TMDb's search for a name says ([found]: the shows' ids and titles, best first). It searches shows' other names
     * too, so this show ([id]) coming up for a name that isn't recognized means that's one of its names.
     */
    fun decide(fit: Fit, id: Int, found: List<Pair<Int, String>>): Int {
        val same = fit.title.replace(" ", "")
        val mine = found.indexOfFirst { it.first == id }
        val exact = found.indexOfFirst { it.first != id && clean(it.second).replace(" ", "") == same }
        return when {
            mine >= 0 && (fit.level == UNKNOWN || exact < 0 || mine < exact) -> OK
            exact >= 0 -> OTHER
            else -> fit.level
        }
    }

    private val tags = Regex("""^(\s*[\[(【][^\])】]*[\])】][\s._-]*)+""")
    private val site = Regex("""(?i)^\s*(?:www\.[a-z0-9.-]+|[a-z0-9-]+\.(?:org|com|net|to|me|io|cc|xyz|se|tv|ws|info|site|lol|nz|lt|ru|mx|pw|ag))\s*[-–—:|~]+\s*""")
    private val fileType = Regex("""(?i)\.(mkv|mp4|avi|m4v|mov|ts|m2ts|wmv|webm|mpe?g)$""")
    /** Where a name stops being the title: the episode, season, year, quality or source. */
    private val stop = Regex(
        """(?<![a-z0-9])(?:s\d{1,2} ?e\d{1,4}\w*|s\d{1,2}|\d{1,2}x\d{2,3}|seasons? \d{1,2}|(?:19|20)\d{2}|\d{3,4}[pi]|4k|uhd|complete|bluray|blu ray|bdrip|bdremux|remux|web|webrip|webdl|hdtv|dvd|dvdrip|x26[45]|h ?26[45]|hevc|dual audio|multi)(?![a-z0-9])""",
    )
    private val episodeOnly = Regex("""^(?:episode|ep|e)? ?\d{1,4}(?= |$)""")
    private val hasEpisode = Regex("""(?<![a-z0-9])s\d{1,2} ?e\d{1,4}""")
    private val year = Regex("""^((?:19|20)\d{2})(?!\d)""")
    /** Words after (or before) a title that don't make it another show. */
    private val harmless = setOf(
        "the", "a", "tv", "series", "show", "anime", "us", "uk", "usa", "au", "nz", "ca", "complete", "collection", "season", "seasons", "final", "part", "cour",
        "uncut", "uncensored", "remastered", "extended", "original", "dub", "dubbed", "sub", "subbed", "eng", "english", "and", "marvels", "dcs", "episode", "ep", "vol", "volume",
        "ova", "oad", "ona", "specials", "batch", "bd", "hd", "hq", "sd", "proper", "repack", "v2",
    )
    private val small = setOf("the", "and", "of", "a", "an", "in", "on", "to", "no", "wa", "ga", "ni", "de", "la", "le", "el", "der", "die", "das")

    fun look(file: String, torrent: String, q: ScrapeQuery): Fit {
        if (q.isMovie || q.title.isBlank()) return Fit(OK)
        // The file gives this very episode's title and no show's: it's this one, whatever its torrent is called.
        val title = clean(q.episodeName)
        if (title.length >= 8 && ' ' in title && !Regex("""(episode|ep|part|chapter) \d+""").matches(title) &&
            " ${clean(file.replace(fileType, ""))} ".contains(" $title ") && one(file, q) == null) return Fit(OK)
        // The better of the file's name and its torrent's; null: that one doesn't say which show it is.
        return listOf(file, torrent).mapNotNull { one(it, q) }.minByOrNull { it.level } ?: Fit(UNSAID)
    }

    /** What a file calls its episode: the words after "S02E12", up to the quality or source. Null when it doesn't say. */
    fun episodeWords(file: String): String? {
        val after = afterEpisode(file) ?: return null
        return after.substring(0, stop.find(after)?.range?.first ?: after.length).trim().ifBlank { null }
    }

    private fun afterEpisode(file: String): String? {
        val name = clean(file.replace(fileType, ""))
        return name.substring((hasEpisode.find(name) ?: return null).range.last + 1).trim()
    }

    /** Titles any show could have, which tell nothing. */
    private val anyShows = Regex("""(?:(?:the|series|season) )?(?:pilot|finale|premiere)|(?:episode|ep|part|chapter|day|week)(?: \w+)?|[\d ]+""")

    /**
     * Two shows with exactly the same name: a file that gives an episode title is the other one's when that's one of
     * [theirs] (its episode titles, that season) and none of [mine]. One without an episode title can't be told apart.
     */
    fun namesakes(file: String, mine: List<String>, theirs: List<String>): Boolean {
        val said = episodeWords(file) ?: return false
        if (anyShows.matches(said)) return false
        // Everything after it too: a title can have a word in it that looks like a source ("The Web of Lies").
        val all = afterEpisode(file).orEmpty()
        fun fits(title: String): Boolean {
            val t = clean(title)
            if (t.isBlank() || anyShows.matches(t)) return false
            // Release names often cut a title short, or put more words after it.
            return said == t || ((' ' in t || t.length >= 6) && "$all ".startsWith("$t ")) || (' ' in said && t.startsWith("$said "))
        }
        return mine.none(::fits) && theirs.any(::fits)
    }

    private fun names(q: ScrapeQuery) = (listOf(q.title) + q.aliases + q.names).filter { it.isNotBlank() }.distinct()

    private fun one(raw: String, q: ScrapeQuery): Fit? {
        val name = clean(raw.replace(fileType, "").replace(tags, "").replace(site, "").replace(tags, ""))
        // Nothing in Latin letters (a Cyrillic or Chinese name): can't tell.
        if (name.isBlank()) return null
        val titles = names(q).map(::clean).filter { it.isNotBlank() }.distinct()
        if (titles.isEmpty()) return null
        val own = titles.flatMap { it.split(' ') }.toSet()
        val cut = stop.find(name)?.range?.first ?: name.length
        // The title a name gives, an episode number after it aside ("Dandadan 01").
        val stated = name.substring(0, cut).trim()
        val asked = stated.replace(Regex(" \\d{1,4}$"), "")
        val saidYear = year.find(name.substring(cut))?.groupValues?.get(1)?.toInt() ?: 0
        var doubtful = false
        for (t in titles) for (title in listOf(t, t.removePrefix("the ")).distinct()) {
            val at = " $name ".indexOf(" $title ")
            if (at < 0) continue
            val before = " $name ".substring(0, at + 1).trim()
            val after = " $name ".substring(at + title.length + 1).trim()
            // Only as a word in an episode's name, after the show's own ("24 S01E01 Lost"): not the title.
            if (stop.containsMatchIn(before)) continue
            if (words(before, own) && words(after.substring(0, stop.find(after)?.range?.first ?: after.length), own) && !otherYear(after, q)) return Fit(OK)
            doubtful = true
        }
        // "S01E01.mkv", "Episode 1 - Name", "01 - Name": no title in it.
        val noTitle = stated.isBlank() || (!hasEpisode.containsMatchIn(name) && episodeOnly.containsMatchIn(stated))
        if (doubtful) return Fit(DOUBTFUL, asked, saidYear)
        if (noTitle) return null
        // Written together or apart ("Dandadan" for "Dan Da Dan").
        val compact = asked.replace(" ", "")
        if (titles.any { it.replace(" ", "") == compact || it.removePrefix("the ").replace(" ", "") == compact }) return Fit(OK)
        val halves = names(q).flatMap { full -> full.split(": ", " - ", " – ", " | ").takeIf { it.size > 1 }.orEmpty() }.map(::clean)
        if (halves.any { it.isNotBlank() && it.replace(" ", "") == compact }) return Fit(HALF, asked)
        fun main(x: String) = x.split(' ').filter { it !in small && it !in harmless }.toSet()
        val mine = main(stated)
        val shares = titles.any { t -> main(t).let { w -> w.isNotEmpty() && mine.isNotEmpty() && w.intersect(mine).size * 2 >= minOf(w.size, mine.size) } }
        // "AoT", "HOTD": the title's initials.
        val initials = titles.any { t -> t.split(' ').let { w -> w.size >= 3 && w.joinToString("") { it.take(1) } in stated.split(' ') } }
        return Fit(if (shares || initials) DOUBTFUL else UNKNOWN, asked, saidYear)
    }

    /** Nothing here that would make it another show: numbers, single letters, [harmless] words and the show's [own]. */
    private fun words(s: String, own: Set<String>): Boolean =
        s.split(' ').all { it.isBlank() || it.length == 1 || it in harmless || it in own || it.all(Char::isDigit) }

    /** The year straight after the title is another version's: "Berserk 2016" for the 1997 show. Later seasons often give their own year. */
    private fun otherYear(after: String, q: ScrapeQuery): Boolean {
        val y = year.find(after)?.groupValues?.get(1)?.toInt() ?: return false
        if (q.year <= 0) return false
        return y < q.year - 1 || (y > q.year + 1 && (q.season ?: 1) <= 1)
    }
}
