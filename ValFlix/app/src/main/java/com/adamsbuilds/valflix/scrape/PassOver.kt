package com.adamsbuilds.valflix.scrape

import com.adamsbuilds.valflix.core.Prefs

/**
 * Copies Autoplay leaves for last, since another is nicer to be given: ones only the backup player can play (Xvid,
 * AVI, video this device can't decode), and ones whose sound is only in languages you don't watch in. It goes by the
 * name, and by what was found on opening the copy before. They stay in the list as they were: picking one plays it.
 */
object PassOver {
    /** How many copies one Autoplay run may pass over before it plays whatever comes next. */
    const val MOST = 4
    /** What's kept for a copy that turned out to need the backup player. */
    const val BACKUP = "backup"
    private const val KEY = "autoplay.passed_over"

    /** A name that says it's an old kind of video. */
    private val oldVideo = Regex("""(?i)(?<![a-z0-9])(xvid|divx)(?![a-z])|\.(avi|divx|wmv|asf|flv|rm|rmvb|ogm|mpg|mpeg|vob)$""")
    fun isOldVideo(name: String): Boolean = oldVideo.containsMatchIn(name.substringBefore('?').trim())

    /** Sound only as DTS-UHD (DTS:X on IMAX Enhanced copies), which nothing here decodes; not when another kind is named too. */
    private val newDtsName = Regex("""(?i)(?<![a-z0-9])dts[ ._-]?(uhd|x[ ._-]?p2)(?![a-z])""")
    private val otherSound = Regex("""(?i)(?<![a-z0-9])(ddp?a?|ddpa|dd\+|e-?ac-?3|ac-?3|truehd|aac|flac|opus|atmos|dts[ ._-]?hd)""")
    fun newDts(name: String): Boolean = newDtsName.containsMatchIn(name) && !otherSound.containsMatchIn(name)

    /** The same language under one name: "es-419" and "spa" are "spa"; "cn" (TMDb's Cantonese) and "zh" are Chinese. */
    fun code(language: String): String {
        val l = language.lowercase().replace('_', '-').substringBefore('-')
        return when (l) {
            "cn", "zh", "zho", "chi", "yue", "cmn" -> "zho"
            "no", "nb", "nn", "nor", "nob", "nno" -> "nor"
            "tl", "fil", "tgl" -> "tgl"
            "sh", "sr", "hr", "bs", "srp", "hrv", "bos", "hbs", "scr", "scc" -> "hbs"
            "fre" -> "fra"; "ger" -> "deu"; "dut" -> "nld"; "cze" -> "ces"; "slo" -> "slk"; "rum" -> "ron"; "gre" -> "ell"; "per" -> "fas"; "ice" -> "isl"
            else -> runCatching { java.util.Locale.forLanguageTag(l).isO3Language }.getOrNull()?.ifBlank { null } ?: l
        }
    }

    /**
     * Whether a file's sound, in [tracks], is all in languages you didn't ask for: none of them [yours], and none the
     * title's own ([original]: a Spanish film in Spanish is how it's meant to be seen). No when any track doesn't say
     * its language, the title's own isn't known, or you have no language set.
     */
    fun wrongLanguage(tracks: List<String?>, yours: List<String>, original: String?): Boolean {
        if (tracks.isEmpty() || yours.isEmpty() || original.isNullOrBlank() || original == "xx") return false
        if (tracks.any { it.isNullOrBlank() || it in listOf("und", "mul", "mis", "zxx") }) return false
        val fine = (yours + original).map(::code).toSet()
        return tracks.none { code(it!!) in fine }
    }

    /** This run's, which also holds copies that aren't torrents. */
    private val now = java.util.concurrent.ConcurrentHashMap<String, String>()

    /** Remembers why the copy [key] was passed over: [BACKUP], or its languages ("pl,cs"). */
    fun add(prefs: Prefs, key: String, why: String) {
        val hash = key.substringBefore('@').lowercase()
        if (hash.isBlank()) return
        now[hash] = why
        if (':' in hash) return
        val kept = read(prefs) - hash
        prefs.set(KEY, (kept.toList() + (hash to why)).takeLast(300).joinToString("\n") { "${it.first}\t${it.second}" })
    }

    private fun read(prefs: Prefs): Map<String, String> =
        prefs.str(KEY).split('\n').mapNotNull { l -> l.split('\t').takeIf { it.size == 2 }?.let { it[0] to it[1] } }.toMap()

    fun all(prefs: Prefs): Map<String, String> = read(prefs) + now

    /** 0 = fine, 1 = for the backup player, 2 = not in a language you want. [known]: [all]; [wanted]: empty for any language. */
    fun rank(name: String, hash: String, known: Map<String, String>, wanted: Set<String>, backupIsFine: Boolean): Int {
        val why = known[hash.lowercase()]
        val fine = wanted.map(::code).toSet()
        return when {
            wanted.isNotEmpty() && (ReleaseLanguage.foreignOnly(name, wanted) ||
                why != null && why != BACKUP && why.split(',').none { code(it) in fine }) -> 2
            !backupIsFine && (why == BACKUP || isOldVideo(name) || newDts(name)) -> 1
            else -> 0
        }
    }
}
