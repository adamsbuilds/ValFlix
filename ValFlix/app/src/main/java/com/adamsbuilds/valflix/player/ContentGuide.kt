package com.adamsbuilds.valflix.player

import com.adamsbuilds.valflix.core.AppLog
import com.adamsbuilds.valflix.core.Http
import java.util.concurrent.ConcurrentHashMap

/** What's shown as playback starts: the age rating (TMDb) and IMDb's Parents Guide lines, most severe first. */
data class ContentGuide(val rating: String, val lines: List<Pair<String, String>>)

/**
 * IMDb's Parents Guide (Sex & nudity, Violence, Language, Alcohol & drugs, Frightening scenes, each None /
 * Mild / Moderate / Severe by IMDb users' votes), through the free imdbapi.dev service, the way Nuvio does it.
 * IMDb's own API is a paid business licence, so this is unofficial: if it stops answering, only these lines
 * go missing (the TMDb age rating still shows).
 */
object ParentsGuide {
    private val cache = ConcurrentHashMap<String, List<Pair<String, String>>>()
    private val labels = linkedMapOf(
        "VIOLENCE" to "Violence",
        "SEXUAL_CONTENT" to "Sex & nudity",
        "PROFANITY" to "Language",
        "ALCOHOL_DRUGS" to "Alcohol & drugs",
        "FRIGHTENING_INTENSE_SCENES" to "Frightening scenes",
    )
    private val order = mapOf("severe" to 0, "moderate" to 1, "mild" to 2)

    /** Category → severity ("Violence" to "Severe"), most severe first; empty when IMDb has nothing to say. */
    suspend fun fetch(imdbId: String): List<Pair<String, String>> {
        if (!imdbId.startsWith("tt")) return emptyList()
        cache[imdbId]?.let { return it }
        val r = runCatching { Http.get("https://api.imdbapi.dev/titles/$imdbId/parentsGuide") }.getOrNull()
        if (r == null || !r.ok) {
            AppLog.i("player", "parents guide: no answer for $imdbId (${r?.code ?: "no connection"})")
            return emptyList()
        }
        val o = r.obj()
        val cats = o?.optJSONArray("parentsGuide") ?: o?.optJSONArray("categories") ?: r.arr()
        if (cats == null || cats.length() == 0) {
            // What actually came back, to tell "nothing on IMDb" from an answer in a shape we don't read.
            val peek = r.body.take(160).replace(Regex("\\s+"), " ")
            AppLog.i("player", "parents guide: nothing read for $imdbId (HTTP ${r.code}, ${r.body.length} chars: $peek)")
            return emptyList<Pair<String, String>>().also { cache[imdbId] = it }
        }
        val seen = mutableListOf<String>()
        val out = mutableListOf<Pair<String, String>>()
        for (i in 0 until cats.length()) {
            val c = cats.optJSONObject(i) ?: continue
            val cat = c.optString("category").uppercase()
            val votes = c.optJSONArray("severityBreakdowns")
            seen += "$cat ${votes?.let { v -> (0 until v.length()).joinToString("/") { j -> v.optJSONObject(j)?.let { "${it.optString("severityLevel")}:${it.optInt("voteCount")}" }.orEmpty() } } ?: "no votes"}"
            val label = labels[cat] ?: continue
            if (votes == null) continue
            var none = 0
            var top: Pair<String, Int>? = null
            for (j in 0 until votes.length()) {
                val v = votes.optJSONObject(j) ?: continue
                val level = v.optString("severityLevel").lowercase()
                val n = v.optInt("voteCount")
                if (level == "none") none = n
                else if (level in order && (top == null || n > top.second)) top = level to n
            }
            // The level most voted for, unless more people said "none".
            top?.takeIf { it.second > none }?.let { out += label to it.first.replaceFirstChar { ch -> ch.uppercase() } }
        }
        val sorted = out.sortedBy { order[it.second.lowercase()] ?: 3 }
        if (sorted.isEmpty()) AppLog.i("player", "parents guide for $imdbId: nothing most voters flagged (${seen.joinToString("; ").take(300)})")
        cache[imdbId] = sorted
        return sorted
    }
}
