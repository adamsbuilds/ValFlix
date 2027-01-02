package com.adamsbuilds.valflix.scrape

/**
 * Release-name parsing ported from Red Light's source_utils (release_info_format,
 * get_release_quality, get_info) so ValFlix labels sources the same way.
 */
object Release {
    val QUALITY_ORDER = listOf("4K", "1080p", "720p", "SD", "SCR", "TELE", "CAM")

    fun format(name: String): String {
        val t = name.lowercase().replace("'", "").trim('.')
        return "." + t.replace(Regex("[^a-z0-9-~]+"), ".")
            .replace(".-.", ".").replace("-.", ".").replace(".-", ".").replace("--", ".") + "."
    }

    private fun String.hasAny(vararg s: String) = s.any { this.contains(it) }

    fun quality(name: String): String {
        val r = format(name)
        return when {
            r.hasAny(".scr.", "screener", "dvdscr", "dvd.scr", ".r5", ".r6") -> "SCR"
            r.hasAny(".cam.", "camrip", "hdcam", ".hd.cam", "hqcam", ".hq.cam", "cam.rip", "dvdcam") -> "CAM"
            r.hasAny(".tc.", ".ts.", "tsrip", "hdts", "hdtc", ".hd.tc", "dvdts", "telesync", "tele.sync", "telecine", "tele.cine") -> "TELE"
            r.hasAny("720", "720p", "720i", "hd720", "720hd", "hd720p", "72o", "72op") -> "720p"
            r.hasAny("1080", "1080p", "1080i", "hd1080", "1080hd", "hd1080p", "m1080p", "fullhd", "full.hd", "1o8o", "1o8op", "108o", "108op", "1o80", "1o80p") -> "1080p"
            r.hasAny(".4k", "hd4k", "4khd", ".uhd", "ultrahd", "ultra.hd", "hd2160", "2160hd", "2160", "2160p", "216o", "216op") -> "4K"
            else -> "SD"
        }
    }

    private val says = Regex("""(?i)(?<![a-z0-9])(2160|1080|720|576|540|480|360)[pi]?(?![0-9])|4k|uhd|dvd|xvid|divx|vhs|(?<![a-z])sd(?![a-z])""")
    private val bluRemux = Regex("""(?i)(?<![a-z])(bd[ ._-]?remux|blu[ ._-]?ray[ ._-]*remux)(?![a-z])""")

    /**
     * The quality of a file in a torrent. Files inside packs often leave it out ("S01E01 - Title.mkv"), so then it's
     * the torrent's name that says, or the add-on ([label]). A Blu-ray remux that gives none is 1080p.
     */
    fun quality(file: String, torrent: String, label: String): String {
        val own = quality(file)
        if (own != "SD" || says.containsMatchIn(file)) return own
        val pack = quality(torrent)
        if (pack != "SD" || says.containsMatchIn(torrent)) return pack
        val told = quality(label)
        if (told != "SD" || says.containsMatchIn(label)) return told
        return if (listOf(file, torrent, label).any { bluRemux.containsMatchIn(it) }) "1080p" else "SD"
    }

    fun tags(name: String): List<String> {
        val t = format(name)
        val info = mutableListOf<String>()
        if (t.hasAny(".3d.", ".sbs.", ".hsbs", "sidebyside", "side.by.side", "stereoscopic", ".tab.", ".htab.", "topandbottom", "top.and.bottom")) info += "3D"
        if (t.contains(".sdr")) info += "SDR"
        else if (t.hasAny("dolby.vision", "dolbyvision", ".dovi.", ".dv.")) info += "DV"
        else if (t.hasAny("2160p.bluray.hevc.truehd", "2160p.bluray.hevc.dts", "2160p.bluray.hevc.lpcm", "2160p.blu.ray.hevc.truehd",
                "2160p.blu.ray.hevc.dts", "2160p.uhd.bluray", "2160p.uhd.blu.ray", ".hdr.", ".uhdr.", "hdr10", "hdr.10", "uhd.bluray.2160p", "uhd.blu.ray.2160p")) info += "HDR"
        else if (t.contains("2160p") && t.contains("remux")) info += "HDR"
        if ("DV" in info && (t.hasAny(".hdr.", ".uhdr.", ".hdr10.", "hdr.10") || t.contains("hybrid"))) info += "HDR"
        // HDR10+ (the "+" is lost in the dotted form, so the plain name is checked).
        if (Regex("""(?i)hdr10(\+|plus|p(?![a-z]))""").containsMatchIn(name)) { info.remove("SDR"); info += "HDR10+" }
        if (t.hasAny("avc", "h264", "h.264", "x264", "x.264")) info += "AVC"
        else if (t.contains(".av1.")) info += "AV1"
        else if (t.hasAny("h265", "h.265", "hevc", "x265", "x.265")) info += "HEVC"
        else if ("HDR" in info || "DV" in info) info += "HEVC"
        if (Regex("""(?<![a-z0-9])imax(?![a-z0-9])""").containsMatchIn(t)) info += "IMAX"
        else if (t.hasAny(".enhanced.", ".upscaled.", ".enhance.", ".upscale.", ".ai.")) info += "UPSCALED"
        if (t.hasAny("remux", "bdremux")) info += "REMUX"
        if (t.hasAny("bluray", "blu.ray", "bdrip", "bd.rip")) info += "BLURAY"
        else if (t.hasAny("dvdrip", "dvd.rip")) info += "DVD"
        else if (t.hasAny(".web.", "webdl", "web.dl", "web-dl", "webrip", "web.rip")) info += "WEB"
        else if (t.contains("hdtv")) info += "HDTV"
        if (t.contains("atmos")) info += "ATMOS"
        if (t.hasAny("true.hd", "truehd")) info += "TRUEHD"
        if (t.hasAny("dolby.digital.plus", "dolbydigital.plus", "dolbydigitalplus", "dd.plus.", "ddplus", ".ddp.", "ddp2", "ddp5", "ddp7", "eac3", ".e.ac3")) info += "DD+"
        else if (t.hasAny("dd2.", "dd5", "dd7", "dolby.digital", "dolbydigital", ".ac3", ".ac.3.", ".dd.")) info += "DD"
        if (t.contains("aac")) info += "AAC"
        else if (t.contains(".flac.")) info += "FLAC"
        else if (t.contains("opus") && !t.endsWith("opus.")) info += "OPUS"
        if (t.hasAny(".dts.x.", "dtsx")) info += "DTS-X"
        else if (t.hasAny("hd.ma", "hdma")) info += "DTS-HD MA"
        else if (t.hasAny("dts.hd.", "dtshd")) info += "DTS-HD"
        else if (t.contains(".dts")) info += "DTS"
        if (t.hasAny("ch8.", "8ch.", "7.1ch", "7.1.")) info += "7.1"
        else if (t.hasAny("ch6.", "6ch.", "5.1ch", "5.1.")) info += "5.1"
        else if (t.hasAny("ch2", "2ch", "2.0ch", "2.0.", "stereo")) info += "2.0"
        return info.distinct()
    }

    // ---- Episode / pack matching (simplified from Red Light's filter_and_build_sources) ----
    private val sxe = Regex("""s(\d{1,2})[.\-_ ]?e(\d{1,3})(?:[.\-_ ]?(?:e|-)(\d{1,3}))?(?!\d)""", RegexOption.IGNORE_CASE)
    private val nxn = Regex("""(?<!\d)(\d{1,2})x(\d{2,3})(?!\d)""", RegexOption.IGNORE_CASE)
    private val seasonTag = Regex("""(?:^|[^a-z0-9])(?:s|season)[.\s_-]*0?(\d{1,2})(?![\de])""", RegexOption.IGNORE_CASE)
    private val seasonRange = Regex("""(?:s|season)[.\s_-]*0?(\d{1,2})[.\s_-]*(?:-|to)[.\s_-]*(?:s|season)?[.\s_-]*0?(\d{1,2})""", RegexOption.IGNORE_CASE)
    private val completeTag = Regex("""complete|collection|all.seasons|integrale""", RegexOption.IGNORE_CASE)

    fun hasEpisodeTag(name: String): Boolean = sxe.containsMatchIn(name) || nxn.containsMatchIn(name)

    /** null = reject, "" = exact episode, "season" / "show" = pack that should contain it. */
    fun episodeMatch(name: String, season: Int, episode: Int): String? {
        val tags = sxe.findAll(name).toList()
        if (tags.isNotEmpty()) {
            for (m in tags) {
                val s = m.groupValues[1].toInt()
                val e1 = m.groupValues[2].toInt()
                val e2 = m.groupValues[3].toIntOrNull() ?: e1
                if (s == season && episode in e1..maxOf(e1, e2)) return if (e2 > e1) "season" else ""
            }
            return null
        }
        nxn.findAll(name).toList().takeIf { it.isNotEmpty() }?.let { list ->
            return if (list.any { it.groupValues[1].toInt() == season && it.groupValues[2].toInt() == episode }) "" else null
        }
        seasonRange.find(name)?.let { m ->
            val a = m.groupValues[1].toInt()
            val b = m.groupValues[2].toInt()
            if (season in minOf(a, b)..maxOf(a, b)) return "show"
        }
        val seasons = seasonTag.findAll(name).map { it.groupValues[1].toInt() }.toList()
        if (seasons.isNotEmpty()) return if (season in seasons) "season" else null
        if (completeTag.containsMatchIn(name)) return "show"
        return null
    }
}

enum class SourceKind {
    /** A torrent, played through a debrid service. */
    TORRENT,
    /** An Easynews file, played straight from Easynews. */
    EASYNEWS,
    /** A Usenet NZB, fetched and played by TorBox. */
    NZB,
}

data class Source(
    val hash: String,
    val name: String,
    val provider: String,
    val sizeGb: Double,
    val seeders: Int,
    val quality: String,
    val tags: List<String>,
    val pack: String = "",
    val fileIndex: Int? = null,
    /** debrid ids (rd, pm, ad, tb, oc) that report this hash as cached */
    val cachedOn: Set<String> = emptySet(),
    /** Ready-to-play link from an add-on that already resolved it (one set up with your own debrid). */
    val directUrl: String? = null,
    val kind: SourceKind = SourceKind.TORRENT,
    /** Easynews file URL or NZB download link. */
    val link: String? = null,
    /** A file already in your debrid cloud (Scrape debrid cloud): plays from there, nothing is added. */
    val cloud: com.adamsbuilds.valflix.debrid.CloudRef? = null,
    /** Other scrapers that found the same torrent. */
    val alsoFrom: List<String> = emptyList(),
    /** Subtitle files an add-on hands over with its link (Plexio's from Plex, say). */
    val subtitles: List<StreamSub> = emptyList(),
    /** An add-on's link that plays torrent [urlHash] through debrid [urlDebrid] ("[RD+]" links). */
    val urlHash: String? = null,
    val urlDebrid: String? = null,
    /**
     * Plays through this debrid only (its id), never another: set on the rows of a debrid filter,
     * and on every torrent row when Group sources is off (one row per debrid).
     */
    val pinned: String? = null,
    /** Shows: whether the name is really this show's ([ShowTitle]). */
    val fit: ShowTitle.Fit = ShowTitle.Fit(ShowTitle.OK),
    /** What the torrent's name and the add-on say besides [name] ("Dual Audio"), for telling dubs apart. */
    val about: String = "",
    /** The whole torrent's size when it holds more than the one video that plays ([sizeGb] is that one's); 0 when it isn't known. */
    val packGb: Double = 0.0,
    /** How many episodes that torrent holds, by its files (0: not a pack, or not known). [name] may name just one of them. */
    val packVideos: Int = 0,
    /** [sizeGb] is the exact size of the file that plays, from a debrid's file list. */
    val exactSize: Boolean = false,
    /** A file on your own Plex, Jellyfin or Emby server ([directUrl] is its link there). */
    val server: com.adamsbuilds.valflix.servers.ServerRef? = null,
    /** Set for one try at playing it: a bigger file than this isn't played (its size wasn't sure beforehand). */
    val maxGb: Double = 0.0,
) {
    /** A season or show pack whose stated size may be the whole pack's, not the episode's. */
    val sizeUnsure: Boolean get() = !exactSize && kind == SourceKind.TORRENT && directUrl == null && cloud == null && (pack == "season" || pack == "show")

    /** "DUAL", "DUB" or null, from the file's name, else its torrent's or the add-on's words. */
    val audioKind: String? get() = AnimeAudio.kind(name) ?: AnimeAudio.kind(about)
    /** Identifies the row: the same torrent can be one row per debrid when it's pinned. */
    val key: String get() = if (pinned != null) "$hash@$pinned" else hash

    /** Every scraper that found it, the one it's listed under first. */
    val providers: List<String> get() = listOf(provider) + alsoFrom
    /** Shows: named as this show, or at least not as if it were another. */
    val sureTitle: Boolean get() = fit.level < ShowTitle.DOUBTFUL
    /** Plays without a debrid service. */
    val isDirect: Boolean get() = directUrl != null || kind == SourceKind.EASYNEWS
    val magnet: String get() = "magnet:?xt=urn:btih:$hash&dn=" + java.net.URLEncoder.encode(name, "UTF-8")
    val qualityRank: Int get() = Release.QUALITY_ORDER.indexOf(quality).let { if (it < 0) 99 else it }
}


/**
 * The audio languages a release names ("…WEBRip.Rus.RuDub" → Russian), read only after the title part
 * (from the year, episode number or quality on), so a title like "The French Dispatch" isn't taken for French.
 */
object ReleaseLanguage {
    private val tokens: Map<String, String> = buildMap {
        fun lang(code: String, vararg words: String) { for (w in words) this[w] = code }
        lang("ru", "rus", "russian", "rudub", "rusdub", "rusub")
        lang("uk", "ukr", "ukrainian")
        lang("fr", "french", "truefrench", "vf", "vff", "vf2", "vfq", "vfi", "fre", "fra")
        lang("de", "german", "ger", "deu", "deutsch")
        lang("es", "spanish", "spa", "esp", "castellano", "latino", "lat")
        lang("it", "ita", "italian")
        lang("pt", "portuguese", "por", "dublado")
        lang("hi", "hindi", "hin")
        lang("ta", "tamil", "tam")
        lang("te", "telugu", "tel")
        lang("hu", "hun", "hungarian")
        lang("pl", "pol", "polish", "pldub", "lektor")
        lang("tr", "tur", "turkish")
        lang("cs", "cze", "czech")
        lang("ko", "kor", "korean")
        lang("ja", "jpn", "japanese")
        lang("zh", "chi", "chinese", "mandarin", "cantonese")
        lang("ar", "ara", "arabic")
        lang("en", "eng", "english")
        lang("*", "multi", "dual", "dualaudio", "multiaudio")
    }
    private val start = Regex("""^(19|20)\d\d$|^s\d{1,2}(e\d{1,3})?$|^\d{3,4}p$|^(web|webrip|webdl|bluray|bdrip|brrip|hdtv|hdrip|dvdrip|remux|uhd)$""")

    /** Two-letter codes ("2026.PL.1080p"), only in capitals: in small letters they're too often ordinary words. */
    private val short = mapOf("PL" to "pl", "CZ" to "cs", "SK" to "sk", "HU" to "hu", "RU" to "ru", "UA" to "uk", "FR" to "fr", "DE" to "de", "ES" to "es", "EN" to "en")
    /** With one of these in the name, a two-letter code may only be the subtitles' language ("sub PL"). */
    private val subtitles = Regex("""^(multi)?(sub|subs|subbed|subtitles|napisy|titulky|vost[a-z]*)$""")

    /** Languages named in [name] ("*" for multi/dual audio); empty when it names none. */
    fun named(name: String): Set<String> {
        val cased = name.split(Regex("[^A-Za-z0-9]+")).filter { it.isNotBlank() }
        val words = cased.map { it.lowercase() }
        val from = words.indexOfFirst { start.matches(it) }.takeIf { it >= 0 } ?: return emptySet()
        val codes = if (words.any { subtitles.matches(it) }) emptyList() else cased.drop(from).mapNotNull { short[it] }
        return (words.drop(from).mapNotNull { tokens[it] } + codes).toSet()
    }

    /**
     * A release whose audio is only in other languages: it names languages, none of them one you
     * want (your audio languages or the title's own), and isn't multi/dual audio.
     */
    fun foreignOnly(name: String, wanted: Set<String>): Boolean {
        val langs = named(name)
        // By one name each: a Cantonese film's own language is "cn" on TMDb, and "CHINESE" in its releases.
        val fine = wanted.map(PassOver::code)
        return langs.isNotEmpty() && "*" !in langs && langs.none { PassOver.code(it) in fine }
    }
}

/** Words you never want in a release (Settings › Sources › Avoid releases with these words). */
object AvoidWords {
    fun parse(setting: String): List<String> = setting.split(',', ';', '\n').map { it.trim().lowercase() }.filter { it.length >= 2 }
    fun matches(name: String, words: List<String>): Boolean {
        if (words.isEmpty()) return false
        val n = name.lowercase()
        return words.any { n.contains(it) }
    }
}

/** Dubbed / dual-audio anime releases, from their names. */
object AnimeAudio {
    private val dual = Regex("""(?i)(?<![a-z])(dual[ ._-]?audio|multi[ ._-]?audio|dual)(?![a-z])""")
    private val dub = Regex("""(?i)(?<![a-z])(dub(bed)?|eng(lish)?[ ._-]?dub(bed)?)(?![a-z])""")

    /** "DUAL" (Japanese and English), "DUB" (English only), or null (assume the original audio). */
    fun kind(name: String): String? = when {
        dual.containsMatchIn(name) -> "DUAL"
        dub.containsMatchIn(name) -> "DUB"
        else -> null
    }

    /** Made for viewers of another language: Japanese audio with, say, Polish or French subtitles only. */
    private val foreignSubs = Regex("""(?i)(?<![a-z])(napisy|vostfr|vosta|legendado|subtitulado|sub[ ._-]?(ita|esp|fr|pl|ger|rus)|(ita|esp|fr|pl|ger|rus)[ ._-]?sub(bed|s)?)(?![a-z])""")

    /** Sort key for a preference: 0 = what you asked for, 1 = everything else, 2 = only subtitles in another language. */
    fun rank(name: String, preference: String, about: String = "", english: Boolean = true): Int {
        val kind = kind(name) ?: kind(about)
        val foreign = english && kind == null && foreignSubs.containsMatchIn(name)
        return when (preference) {
            "dub" -> if (kind != null) 0 else if (foreign) 2 else 1
            "sub" -> if (kind == "DUB") 1 else if (foreign) 2 else 0
            else -> 0
        }
    }
}

/** A subtitle file that comes with an add-on's stream. */
data class StreamSub(val url: String, val label: String)
