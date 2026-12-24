package com.adamsbuilds.valflix.scrape

import org.json.JSONArray
import org.json.JSONObject

/**
 * The source last played for a movie or episode ("Resume with the same source"), kept as its row's key, its
 * name and, for a debrid's torrent, what's needed to play it again without searching first. Links aren't kept:
 * they run out, and an add-on's can have your keys in them.
 */
class SavedSource(val key: String, val name: String, val source: Source?) {
    companion object {
        /** The services that can say a torrent is still cached before it's asked for (the others might start a download). */
        val CHECKABLE = setOf("tb", "pm", "oc")

        fun write(s: Source): String {
            val base = s.key + "\n" + s.name.replace('\n', ' ')
            if (s.kind != SourceKind.TORRENT || s.cloud != null || s.directUrl != null || s.hash.isBlank()) return base
            val o = JSONObject().put("hash", s.hash).put("provider", s.provider).put("gb", s.sizeGb).put("quality", s.quality)
                .put("tags", JSONArray(s.tags)).put("pack", s.pack).put("on", JSONArray(s.cachedOn.toList()))
            s.fileIndex?.let { o.put("file", it) }
            s.pinned?.let { o.put("pinned", it) }
            return "$base\n$o"
        }

        /** Null when nothing was kept; [source] is null for entries kept before this, and for links and cloud files. */
        fun read(text: String): SavedSource? {
            val l = text.split("\n", limit = 3)
            if (l.size < 2) return null
            val source = l.getOrNull(2)?.let { j ->
                runCatching {
                    val o = JSONObject(j)
                    fun list(k: String) = o.optJSONArray(k)?.let { a -> (0 until a.length()).map { a.getString(it) } }.orEmpty()
                    Source(
                        hash = o.getString("hash"), name = l[1], provider = o.optString("provider"), sizeGb = o.optDouble("gb", 0.0), seeders = 0,
                        quality = o.optString("quality"), tags = list("tags"), pack = o.optString("pack"),
                        fileIndex = if (o.has("file")) o.getInt("file") else null, cachedOn = list("on").toSet(),
                        pinned = if (o.has("pinned")) o.getString("pinned") else null,
                    )
                }.getOrNull()
            }
            return SavedSource(l[0], l[1], source)
        }

        /** Partway through: not just opened, and not finished (a finished one is searched for afresh). */
        fun partway(positionMs: Long, durationMs: Long): Boolean = durationMs > 0 && positionMs.toDouble() / durationMs in 0.005..0.92
    }

    /** The debrids it can be asked for straight away: where it was cached (or the one it's pinned to), if they can check. */
    fun askable(linked: List<String>): List<String> {
        val s = source ?: return emptyList()
        return linked.filter { it in CHECKABLE && if (s.pinned != null) it == s.pinned else it in s.cachedOn }
    }
}
