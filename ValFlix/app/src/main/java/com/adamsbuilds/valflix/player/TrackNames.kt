package com.adamsbuilds.valflix.player

/**
 * What an audio or subtitle track is, read from the name the release gave it (often not in
 * English: "Inglés Forzados", "Castellano Completos", "VFQ", "Audiodescripción") plus the file's
 * own flags. Shown in plain English under the language, and used so automatic picks skip forced,
 * commentary and audio-description tracks when they aren't wanted.
 */
data class TrackKind(
    val forced: Boolean = false,
    val full: Boolean = false,
    val sdh: Boolean = false,
    val commentary: Boolean = false,
    val description: Boolean = false,
    /** Plain-English notes for the second line ("Spain", "Full", "Signs & Songs"…), without "Forced". */
    val notes: List<String> = emptyList(),
) {
    /** Not something to pick for "full subtitles in my language". */
    val special: Boolean get() = forced || commentary || description

    /**
     * Not the main audio. "Forced" doesn't count here: it's a subtitle idea, and anime releases often set that
     * flag on their English dub so players start with it.
     */
    val sideAudio: Boolean get() = commentary || description
}

object TrackNames {
    private fun words(vararg w: String) = Regex(
        "(?<![\\p{L}\\p{N}])(?:" + w.joinToString("|") + ")(?![\\p{L}\\p{N}])",
        setOf(RegexOption.IGNORE_CASE),
    )

    /** Chinese has no spaces between words, so these match anywhere in the name. */
    private fun anywhere(vararg w: String) = Regex(w.joinToString("|"))

    private val SIGNS = words("signs\\s*(?:&|and|/|\\+)\\s*songs", "songs\\s*(?:&|and|/|\\+)\\s*signs", "signs(?:\\s+only)?")
    private val FORCED = words(
        "forced", "foreign(?:\\s+parts?)?", "non[- ]english(?:\\s+parts?)?", "partial",
        "forzad[oa]s?", "forçad[oa]s?", "forc[ée]e?s?", "forzat[oi]", "forzate", "erzwungen", "geforceerd",
        "wymuszone", "фор[сc]ированн\\p{L}*", "tvungen", "tvungne", "tvunget", "zorunlu", "kényszerített",
    )
    private val FULL = words(
        "full", "complete", "completos?", "completas?", "complets?", "compl[èe]tes?", "completi", "vollst[äa]ndig",
        "volledig", "pełne", "полные", "fullst[äa]ndig", "fuld", "dialogue", "dialog", "diálogos?",
    )
    private val SDH = words(
        "sdh", "cc", "hi", "hoh", "hearing[- ]impaired", "deaf", "(?:para\\s+)?sordos", "sme", "sourds", "malentendants",
        "h[öo]rgesch[äa]digte?", "non\\s+udenti", "surdos", "doven", "slechthorenden", "niesłyszących", "для\\s+слабослышащих",
    )
    private val COMMENTARY = words(
        "commentary", "commentaries", "comment[aá]ri[oa]s?", "commentaire", "commentaires", "kommentar", "commento",
        "coment[aá]rios?", "director'?s?\\s+comment\\p{L}*", "комментари\\p{L}*",
    )
    private val DESCRIPTION = words(
        "audio[- ]?description", "descriptive(?:\\s+audio|\\s+video)?", "described\\s+video", "ad", "dvs",
        "audiodescripci[oó]n", "audiodescription", "audiodeskription", "audiodescrizione", "audiodescri[çc][ãa]o",
        "visually[- ]impaired", "blind",
    )
    private val HONORIFICS = words("honorifics?")
    private val DUBTITLES = words("dubtitles?", "dub[- ]?subs?", "for\\s+dub", "dub\\s+matching")
    private val REGIONS: List<Pair<Regex, String>> = listOf(
        words("castellano", "españa", "espa[ñn]ol\\s+de\\s+españa", "spain", "es-es", "european\\s+spanish") to "Spain",
        words("latino", "latinoamericano", "latinoam[ée]rica", "latam", "es-419", "es-mx", "m[ée]xico", "latin\\s+american?") to "Latin America",
        words("brasil", "brasileiro", "brazil", "brazilian", "pt-br") to "Brazil",
        words("portugal", "europeu", "pt-pt", "european\\s+portuguese") to "Portugal",
        words("vff", "vfi", "france", "fr-fr") to "France",
        words("vfq", "qu[ée]b[ée]cois", "qu[ée]bec", "canadi[ae]n", "canada", "fr-ca") to "Canada",
        words("simplified", "chs", "zh-hans") to "Simplified",
        anywhere("简体", "简中", "簡體") to "Simplified",
        words("traditional", "cht", "zh-hant", "big5") to "Traditional",
        anywhere("繁體", "繁体", "繁中") to "Traditional",
        words("cantonese", "yue") to "Cantonese",
        anywhere("粵語", "粤语") to "Cantonese",
        words("mandarin") to "Mandarin",
        anywhere("國語", "国语") to "Mandarin",
    )

    /** Language names in the languages releases tend to use, so they aren't repeated under the language. */
    private val LANGUAGE_WORDS = words(
        "english", "ingl[ée]s", "anglais", "englisch", "inglese", "ingl[êe]s", "engels", "angielski", "английский", "eng", "en",
        "spanish", "espa[ñn]ol", "espagnol", "spanisch", "spagnolo", "spaans", "hiszpański", "испанский", "spa", "es",
        "french", "fran[çc]ais", "franc[ée]s", "franz[öo]sisch", "francese", "fran[çc]ês", "frans", "fre", "fra", "fr",
        "german", "deutsch", "alem[áa]n", "allemand", "tedesco", "alem[ãa]o", "duits", "ger", "deu", "de",
        "italian", "italiano", "italien", "italienisch", "ita", "it",
        "portuguese", "portugu[êe]s", "portugais", "portugiesisch", "portoghese", "por", "pt",
        "japanese", "japon[ée]s", "japonais", "japanisch", "giapponese", "japon[êe]s", "jpn", "ja",
        "chinese", "chino", "chinois", "chinesisch", "cinese", "chin[êe]s", "chi", "zho", "zh",
        "korean", "coreano", "cor[ée]en", "koreanisch", "kor", "ko",
        "russian", "ruso", "russe", "russisch", "russo", "русский", "rus", "ru",
        "subtitles?", "subs?", "subt[íi]tulos?", "sous[- ]titres?", "untertitel", "sottotitoli", "legendas?",
        "audio", "track", "pista", "piste", "spur", "traccia", "doblaje", "dublado", "dub", "default",
        "stereo", "mono", "srt", "ass", "ssa", "pgs", "sup", "vobsub", "dts", "ac3", "eac3", "aac", "truehd", "atmos", "flac", "opus",
    )

    private val CHINESE = anywhere("中文", "字幕")

    /**
     * A word every track in the file starts with that says nothing about the track: the group's tag
     * ("BTM DD 5.1", "BTM TrueHD Atmos", "BTM"). Null when there's none.
     */
    fun sharedTag(labels: List<String?>): String? {
        val named = labels.mapNotNull { it?.trim()?.ifBlank { null } }
        if (named.size < 3) return null
        val tag = named.first().substringBefore(' ')
        if (named.any { it != tag && !it.startsWith("$tag ") }) return null
        return tag.takeIf { describe(it) == TrackKind(notes = listOf(it)) }
    }

    /** [label] without the [tag] every track starts with. */
    fun withoutTag(label: String?, tag: String?): String? = if (tag == null) label else label?.trim()?.removePrefix(tag)?.trim()?.ifBlank { null }

    /** Names shown more than once get a number: "English 1", "English 2". [same]: what makes two look the same. */
    fun <T> numbered(items: List<T>, same: (T) -> String, rename: (T, Int) -> T): List<T> {
        val total = items.groupingBy(same).eachCount()
        val seen = mutableMapOf<String, Int>()
        return items.map { val k = same(it); if (total.getValue(k) < 2) it else rename(it, (seen[k] ?: 0).plus(1).also { n -> seen[k] = n }) }
    }

    /** A subtitle track with far fewer lines than another in its language: only the foreign-language parts. */
    fun likelyForced(lines: Int, mostInLanguage: Int): Boolean = mostInLanguage >= 200 && lines <= mostInLanguage * 0.3

    /** Reads a track's name (and the file's forced flag and role flags). */
    fun describe(label: String?, forcedFlag: Boolean = false, roleFlags: Int = 0): TrackKind {
        val name = label.orEmpty()
        val notes = mutableListOf<String>()
        val signs = SIGNS.containsMatchIn(name)
        val forced = forcedFlag || signs || FORCED.containsMatchIn(name)
        val commentary = COMMENTARY.containsMatchIn(name) || (roleFlags and androidx.media3.common.C.ROLE_FLAG_COMMENTARY) != 0
        val description = DESCRIPTION.containsMatchIn(name) || (roleFlags and androidx.media3.common.C.ROLE_FLAG_DESCRIBES_VIDEO) != 0
        val sdh = SDH.containsMatchIn(name) ||
            (roleFlags and (androidx.media3.common.C.ROLE_FLAG_DESCRIBES_MUSIC_AND_SOUND or androidx.media3.common.C.ROLE_FLAG_CAPTION)) != 0
        val full = !forced && FULL.containsMatchIn(name)
        REGIONS.forEach { (re, region) -> if (re.containsMatchIn(name) && region !in notes) notes += region }
        if (signs) notes += "Signs & Songs"
        if (full) notes += "Full"
        if (sdh) notes += "SDH"
        if (HONORIFICS.containsMatchIn(name)) notes += "Honorifics"
        if (DUBTITLES.containsMatchIn(name)) notes += "Dubtitles (match the dub)"
        if (commentary) notes += "Commentary"
        if (description) notes += "Audio description"
        // Anything else in the name ("Netflix", a group's note) is kept as it was written.
        var rest = name
        listOf(SIGNS, FORCED, FULL, SDH, COMMENTARY, DESCRIPTION, HONORIFICS, DUBTITLES, LANGUAGE_WORDS, CHINESE).forEach { rest = it.replace(rest, " ") }
        REGIONS.forEach { (re, _) -> rest = re.replace(rest, " ") }
        rest = rest.replace(Regex("[\\[\\](){}|/\\\\·•,;:_+&-]+"), " ").replace(Regex("\\s+"), " ").trim()
        if (rest.count { it.isLetter() } >= 3) notes += rest
        return TrackKind(forced, full, sdh, commentary, description, notes)
    }
}
