package com.adamsbuilds.valflix.scrape

/**
 * Sort priorities (Settings › Sources): within a quality, sources are ordered by your audio
 * order, then your video codec order, then your HDR order. Each list is off (empty) until you set it.
 */
object SortPriority {
    /** Audio formats, as tagged on sources by [Release.tags], with their names in Settings. */
    val AUDIO = listOf(
        "ATMOS" to "Dolby Atmos", "TRUEHD" to "Dolby TrueHD", "DTS-X" to "DTS:X", "DTS-HD MA" to "DTS-HD MA",
        "DTS-HD" to "DTS-HD", "DTS" to "DTS", "DD+" to "Dolby Digital Plus", "DD" to "Dolby Digital",
        "AAC" to "AAC", "FLAC" to "FLAC", "OPUS" to "Opus",
    )
    val CODEC = listOf("HEVC" to "HEVC (H.265)", "AV1" to "AV1", "AVC" to "H.264 (AVC)")
    val HDR = listOf("DV" to "Dolby Vision", "HDR10+" to "HDR10+", "HDR" to "HDR10", "SDR" to "SDR")

    fun names(order: List<String>, all: List<Pair<String, String>>): List<String> =
        order.mapNotNull { id -> all.firstOrNull { it.first == id }?.second }

    /** The best (lowest) place in [order] of any of [tags]; after everything listed when none match. */
    private fun rank(tags: Collection<String>, order: List<String>): Int =
        order.indexOfFirst { it in tags }.let { if (it < 0) order.size else it }

    fun audio(s: Source, order: List<String>): Int = if (order.isEmpty()) 0 else rank(s.tags, order)
    fun codec(s: Source, order: List<String>): Int = if (order.isEmpty()) 0 else rank(s.tags, order)

    /** Prefer IMAX ([on]): copies with IMAX in their name before the rest. */
    fun imax(s: Source, on: Boolean): Int = if (on && "IMAX" !in s.tags) 1 else 0

    /** No HDR tag counts as SDR. */
    fun hdr(s: Source, order: List<String>): Int {
        if (order.isEmpty()) return 0
        val tags = s.tags.toMutableSet()
        if (tags.none { it == "DV" || it == "HDR" || it == "HDR10+" }) tags += "SDR"
        return rank(tags, order)
    }

    /**
     * [list] with a fuller season pack moved ahead of a pack it's as good as: [same] says two are equal in everything
     * that matters more, and their episodes are about the same size (within 15%). Single files stay where they are.
     */
    fun fullerPacks(list: List<Source>, same: (Source, Source) -> Boolean): List<Source> {
        val left = list.toMutableList()
        val out = ArrayList<Source>(list.size)
        while (left.isNotEmpty()) {
            val head = left.first()
            val best = if (head.packVideos < 2) head else left.filter {
                it === head || it.packVideos > head.packVideos && it.sizeGb >= head.sizeGb * 0.85 && it.sizeGb <= head.sizeGb * 1.15 && same(head, it)
            }.maxByOrNull { it.packVideos } ?: head
            left.removeAt(left.indexOfFirst { it === best })
            out += best
        }
        return out
    }

    /**
     * The best [n] releases of each quality (counted by torrent, so one shown as a row per debrid
     * counts once), in list order; the rest are returned second. Cloud files aren't counted or cut.
     */
    fun bestPerQuality(sorted: List<Source>, n: Int): Pair<List<Source>, List<Source>> {
        if (n <= 0) return sorted to emptyList()
        val seen = HashMap<String, MutableSet<String>>()
        val keep = ArrayList<Source>()
        val cut = ArrayList<Source>()
        for (s in sorted) {
            if (s.cloud != null) { keep += s; continue }
            val hashes = seen.getOrPut(s.quality) { LinkedHashSet() }
            if (s.hash in hashes || hashes.size < n) { hashes += s.hash; keep += s } else cut += s
        }
        return keep to cut
    }

    /**
     * Dolby Vision with no HDR10 picture under it (streaming services' own, profile 5), by its name or what a server
     * says: pink and green on a screen without Dolby Vision. Blu-ray copies always have the HDR10 one, said or not.
     */
    fun dolbyOnly(s: Source): Boolean =
        "DV" in s.tags && s.tags.none { it == "HDR" || it == "HDR10+" || it == "SDR" || it == "REMUX" || it == "BLURAY" }

    /**
     * Just what you prefer: quality [best], your first choice of audio, codec and HDR (empty lists: none set), and
     * IMAX when you prefer it. Nothing better could turn up.
     */
    fun justRight(s: Source, best: String, audio: List<String>, codec: List<String>, hdr: List<String>, imax: Boolean): Boolean =
        s.quality == best && audio(s, audio) == 0 && codec(s, codec) == 0 && hdr(s, hdr) == 0 && imax(s, imax) == 0

    private val QUALITY = Release.QUALITY_ORDER

    /** The best quality Autoplay may play: the highest one shown that's within [maxQuality] ("" = any). */
    fun bestAllowed(maxQuality: String, shown: (String) -> Boolean): String {
        val cap = QUALITY.indexOf(maxQuality).coerceAtLeast(0)
        return QUALITY.drop(cap).firstOrNull(shown) ?: QUALITY[cap]
    }

    /** Fits Autoplay's own limits: no higher than [maxQuality] ("" = any) and within [maxGb] (0 = any). */
    fun fitsAutoplay(s: Source, maxQuality: String, maxGb: Double): Boolean {
        if (maxQuality.isNotBlank()) {
            val cap = QUALITY.indexOf(maxQuality)
            val q = QUALITY.indexOf(s.quality)
            if (cap >= 0 && q in 0 until cap) return false
        }
        return maxGb <= 0.0 || s.sizeGb <= 0.0 || s.sizeGb <= maxGb
    }
}
