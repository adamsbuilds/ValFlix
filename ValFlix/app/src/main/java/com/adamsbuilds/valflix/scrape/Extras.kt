package com.adamsbuilds.valflix.scrape

/**
 * Trailers, teasers, featurettes and samples found among the sources. The title is taken out of the
 * release name first, so a show called "Trailer Park Boys" isn't mistaken for one; the words then
 * only count as whole words, and only on files under 1.5 GB (a series pack "with extras" is not a
 * trailer). A tiny file is a backstop for ones whose name says nothing.
 */
object Extras {
    private val WORDS = Regex(
        """(?:^| )(trailers?|teasers?|promos?|featurettes?|sneak peeks?|behind the scenes|samples?)(?: |$)""",
    )

    /** Lower case, every run of punctuation/separators one space ("Trailer.Park-Boys" -> "trailer park boys"). */
    fun normalize(text: String): String = text.lowercase().replace(notWord, " ").trim()
    private val notWord = Regex("[^\\p{L}\\p{N}]+")

    /** The last titles asked about, ready to take out of names (one search asks for every result). */
    @Volatile private var ready: Pair<List<String>, List<String>>? = null
    private fun ready(titles: List<String>): List<String> = ready?.takeIf { it.first === titles }?.second
        ?: titles.map { normalize(it) }.filter { it.isNotBlank() }.sortedByDescending { it.length }.also { ready = titles to it }

    /** What made it a trailer ("word: teaser", "size: 0.05 GB"), or null when it isn't one. */
    fun trailerReason(name: String, titles: List<String>, sizeGb: Double, isMovie: Boolean): String? {
        var rest = " ${normalize(name)} "
        ready(titles).forEach { t ->
            rest = rest.replace(" $t ", " ")
        }
        // A trailer is never gigabytes: a big file saying "sample" or "teaser" is a pack or a real copy.
        if (sizeGb <= 0 || sizeGb < 1.5) WORDS.find(rest.trim())?.let { return "word: ${it.groupValues[1]}" }
        // A whole movie is never this small; for episodes only a near-empty file counts.
        val tiny = if (isMovie) 0.1 else 0.03
        if (sizeGb > 0 && sizeGb < tiny) return "size: %.2f GB".format(sizeGb)
        return null
    }
}
