package com.adamsbuilds.valflix.scrape

/**
 * Torrents that hold several movies ("The Avengers Collection 2012-2019", "Trilogy"): telling them apart from
 * single releases, and finding the movie you asked for among their files.
 */
object Collections {
    /** What [Source.pack] says for one. */
    const val PACK = "collection"

    // "Criterion Collection" and the like are labels on a single movie; "complete" is a whole disc.
    private val words = Regex(
        """(?<!criterion |archive |masterpiece |signature |masters )(?<![a-z])(collection|trilogy|duology|tetralogy|quadrilogy|pentalogy|hexalogy|heptalogy|octalogy|anthology|saga|filmography|box ?set|movie pack|movies pack|film pack|\d{1,2} (?:movies|films))(?![a-z])""",
    )
    private val range = Regex("""(?<!\d)((?:19|20)\d{2})\s?[-–~]\s?((?:19|20)\d{2})(?!\d)""")
    private val yearRe = Regex("""(?<![\dx])((?:19|20)\d{2})(?![\dxp])""")

    private fun titles(q: ScrapeQuery) = (listOf(q.title) + q.aliases).map(NameSearch::clean).filter { it.isNotBlank() }.distinct()

    /** Does this torrent's name say it holds several movies? Words of the movie's own title don't count. */
    fun isCollection(name: String, q: ScrapeQuery): Boolean {
        if (!q.isMovie || name.isBlank()) return false
        range.findAll(name).forEach { if (it.groupValues[1].toInt() < it.groupValues[2].toInt()) return true }
        var n = " " + NameSearch.clean(name) + " "
        titles(q).sortedByDescending { it.length }.forEach { n = n.replace(" $it ", " ") }
        // "The Twilight Saga New Moon" for "The Twilight Saga: New Moon" is handled above; also when only part of it is there.
        val own = titles(q).flatMap { it.split(' ') }.toSet()
        return words.findAll(n).any { it.groupValues[1] !in own }
    }

    private val technicalFolder = Regex("""(?i)^(bdmv|stream|certificate|video_ts|video|movie|movies|film|films|cd ?\d|dis[ck] ?\d|dvd ?\d)$""")
    private val leadingNumber = Regex("""^\d{1,2} (?=\S)""")
    /** What can follow a title when it's the whole title: a cut, a quality, a format. */
    private val plain = Regex(
        """^(\d{3,4}[pi]|4k|8k|uhd|hd|bluray|blu|bd|bdrip|brrip|bdremux|remux|web|webrip|webdl|hdtv|hdrip|dvd|dvdrip|x26[45]|h26[45]|h|hevc|avc|av1|10bit|8bit|hdr|hdr10|dv|sdr|imax|""" +
            """extended|unrated|uncut|remastered|theatrical|directors|final|ultimate|special|edition|proper|repack|open|multi|dual|eng|english|the|1|i|part 1|part one)(?= |$)""",
    )
    private val sequel = Regex("""^(?:part |chapter |vol |volume |episode )?(?:[2-9]|1\d|ii|iii|iv|v|vi|vii|viii|ix|x|two|three|four|five|six|seven|eight)(?= |$)""")

    private const val NO = Int.MAX_VALUE

    /** How well one name (a file's, or its folder's) fits the movie: 0 best, [NO] when it doesn't. */
    private fun fit(raw: String, q: ScrapeQuery): Int {
        val label = NameSearch.clean(raw)
        if (label.isBlank()) return NO
        var best = NO
        for (l in listOf(label, label.replace(leadingNumber, ""), label.replace(leadingNumber, "").replace(leadingNumber, "")).distinct()) {
            for (t in titles(q)) for (title in listOf(t, t.removePrefix("the ")).distinct()) {
                val at = " $l ".indexOf(" $title ")
                if (at < 0) continue
                val rest = " $l ".substring(at + title.length + 1).trim()
                val years = yearRe.findAll(rest).map { it.value.toInt() }.toList()
                val exact = q.year > 0 && q.year in years
                val near = q.year > 0 && years.any { kotlin.math.abs(it - q.year) <= 1 }
                val starts = at == 0
                val rank = when {
                    exact -> if (starts) 0 else 1
                    sequel.containsMatchIn(rest) -> NO
                    near && starts -> 2
                    years.isNotEmpty() && q.year > 0 -> NO
                    starts && (rest.isEmpty() || plain.containsMatchIn(rest)) -> 3
                    starts -> 5
                    else -> NO
                }
                best = minOf(best, rank)
            }
        }
        // Another name altogether, but the movie's own year (a translated title).
        if (best == NO && q.year > 0 && yearRe.findAll(label).any { it.value.toInt() == q.year }) best = 4
        return best
    }

    private fun years(raw: String): List<Int> = yearRe.findAll(NameSearch.clean(raw)).map { it.value.toInt() }.toList()

    /**
     * The movie [q] among a torrent's [videos]. First the file the add-on [named], then the one whose name fits the
     * title and year, then its folder's. Null when the torrent plainly holds other movies and not this one, so
     * another movie never plays in its place. Files that say nothing about themselves: the largest, as ever.
     */
    fun <T> pick(videos: List<T>, name: (T) -> String, size: (T) -> Long, q: ScrapeQuery, named: String? = null, collection: Boolean = false): T? {
        if (videos.size <= 1) return videos.firstOrNull()
        fun base(v: T) = name(v).substringAfterLast('/')
        fun plainName(s: String) = NameSearch.clean(s.replace(Regex("""(?i)\.(mkv|mp4|avi|m4v|mov|ts|m2ts|wmv|webm|mpe?g)$"""), ""))
        if (!named.isNullOrBlank()) plainName(named).let { n -> videos.filter { plainName(base(it)) == n }.maxByOrNull(size)?.let { return it } }
        if (q.title.isBlank()) return videos.maxByOrNull(size)

        // Extras and samples are small beside the movies; only full-size files are looked at.
        val top = videos.maxOf(size)
        val big = videos.filter { size(it) >= top * 0.15 }
        fun folders(v: T) = name(v).trim('/').split('/').dropLast(1)
        fun rank(v: T): Int {
            val own = fit(plainName(base(v)), q)
            if (own != NO) return own
            // A file that names a year is some other movie, whatever folder it's in.
            if (years(base(v)).isNotEmpty()) return NO
            val f = folders(v).filterNot { technicalFolder.matches(it.trim()) }.asReversed()
            f.forEachIndexed { i, folder ->
                if (isCollection(folder, q)) return NO
                val r = fit(folder, q)
                // The torrent's own folder counts only by title.
                if (r != NO && !(r == 4 && i == f.lastIndex)) return r + 10
            }
            return NO
        }
        val several = collection || big.any { v -> folders(v).any { isCollection(it, q) } }
        fun best(list: List<T>): T? {
            val ranked = list.map { it to rank(it) }.filter { it.second != NO && !(several && it.second % 10 == 5) }
            val r = ranked.minOfOrNull { it.second } ?: return null
            return ranked.filter { it.second == r }.map { it.first }.maxByOrNull(size)
        }
        best(big)?.let { return it }
        if (big.size > 1) {
            best(videos.filter { size(it) >= 500L * 1024 * 1024 })?.let { return it }
            val largest = big.maxByOrNull(size)!!
            val y = years(base(largest))
            val otherYear = q.year > 0 && y.isNotEmpty() && y.none { kotlin.math.abs(it - q.year) <= 1 }
            if (several || otherYear) return null
        }
        return videos.maxByOrNull(size)
    }
}
