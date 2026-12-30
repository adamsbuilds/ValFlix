package com.adamsbuilds.valflix.scrape

import com.adamsbuilds.valflix.core.str
import org.json.JSONObject

/**
 * Add-ons can only answer with streams, so some send an error (a wrong key, the day's limit used up) as a stream
 * that plays a short "error" clip. Told apart here, so it's shown as what the add-on said and not as a source.
 *
 * Strict on purpose: it has to be marked as an error and also have nothing a source has (a torrent, a size, a
 * resolution or a release's name). Anything else stays a source.
 */
object AddonErrors {
    private val CLIP = Regex("(?i)/(?:[a-z0-9_-]*[_-])?errors?(?:[_-][a-z0-9_-]*)?\\.(?:mp4|m3u8|mkv)(?:[?#]|$)|/exceptions?/")
    private val SAYS = Regex("(?i)^[^\\p{L}\\p{N}]*errors?\\b\\s*(?:[!:]|$)")
    private val SIGN = Regex("[❌⛔🚫⚠]")
    private val SIZE = Regex("(?i)\\d\\s*[GM]i?B\\b")
    private val PICTURE = Regex("(?i)(?<![a-z0-9])(2160p?|4k|uhd|1080[pi]?|720p?|576p?|480p?)(?![a-z0-9])")
    private val RELEASE = Regex("(?i)\\bS\\d{1,3}\\s?E\\d{1,4}\\b|\\b(web-?dl|web-?rip|blu-?ray|bdrip|hdtv|remux|x26[45]|h\\.?26[45]|hevc)\\b")

    /** What the add-on said went wrong, or null when [raw] is a source. */
    fun of(raw: JSONObject): String? {
        if (!raw.str("infoHash").isNullOrBlank()) return null
        val url = raw.str("url").orEmpty()
        if (url.startsWith("magnet:") || Regex("(?<![a-fA-F0-9])[a-fA-F0-9]{40}(?![a-fA-F0-9])").containsMatchIn(url)) return null
        val hints = raw.optJSONObject("behaviorHints")
        if (hints != null && (hints.optDouble("videoSize", 0.0) > 0 || !hints.str("filename").isNullOrBlank())) return null
        val name = raw.str("name").orEmpty()
        val lines = (raw.str("title") ?: raw.str("description")).orEmpty().split('\n').map { it.trim() }.filter { it.isNotBlank() }
        val all = name + "\n" + lines.joinToString("\n")
        if (SIZE.containsMatchIn(all) || PICTURE.containsMatchIn(all) || RELEASE.containsMatchIn(all)) return null
        val says = lines.any { SAYS.containsMatchIn(it) } || SAYS.containsMatchIn(name)
        val clip = CLIP.containsMatchIn(url)
        val sign = SIGN.containsMatchIn(all)
        // Two of the three: a server's own file could be named anything.
        if (listOf(says, clip, sign).count { it } < 2) return null
        val said = lines.map { it.replace(SAYS, "").replace(SIGN, "").replace("\uFE0F", "").trim() }.filter { it.any(Char::isLetter) }.distinct()
        return clean(said.joinToString(" ")).ifBlank { "the add-on said there was an error" }
    }

    /** Short, and without anything that could be a key or an address (it's shown, and goes in the log). */
    private fun clean(s: String): String {
        val t = s.replace(Regex("(?i)\\b[a-z]+://\\S+"), "").replace(Regex("[A-Za-z0-9_\\-]{20,}"), "…").replace(Regex("\\s+"), " ").trim()
        return if (t.length > 110) t.take(109).trimEnd() + "…" else t
    }
}
