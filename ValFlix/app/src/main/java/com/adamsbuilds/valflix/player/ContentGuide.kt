package com.adamsbuilds.valflix.player

import com.adamsbuilds.valflix.core.AppLog
import com.adamsbuilds.valflix.core.Http
import java.util.concurrent.ConcurrentHashMap

/** What's shown as playback starts: the age rating (TMDb) and IMDb's Parents Guide lines, most severe first. */
data class ContentGuide(val rating: String, val lines: List<Pair<String, String>>)

/**
 * IMDb's Parents Guide (Sex & nudity, Violence, Language, Alcohol & drugs, Frightening scenes, each None /
 * Mild / Moderate / Severe, the level most IMDb users voted for), asked from IMDb's own data service (the one
 * its website uses) straight from this device. It's unofficial (IMDb's API proper is a paid business licence)
 * and IMDb's firewall may turn it away: then only these lines go missing (the TMDb age rating still shows).
 */
object ParentsGuide {
    private const val URL = "https://api.graphql.imdb.com/"
    private val cache = ConcurrentHashMap<String, List<Pair<String, String>>>()
    private val labels = linkedMapOf(
        "VIOLENCE" to "Violence",
        "NUDITY" to "Sex & nudity",
        "PROFANITY" to "Language",
        "ALCOHOL" to "Alcohol & drugs",
        "FRIGHTENING" to "Frightening scenes",
    )
    private val order = mapOf("severe" to 0, "moderate" to 1, "mild" to 2)
    private val headers = mapOf(
        "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/127.0.0.0 Safari/537.36",
        "Referer" to "https://www.imdb.com/",
        "Origin" to "https://www.imdb.com",
        "Accept" to "*/*",
        "Accept-Language" to "en-US,en;q=0.9",
    )

    /** Category → severity ("Violence" to "Severe"), most severe first; empty when IMDb has nothing to say. */
    suspend fun fetch(imdbId: String): List<Pair<String, String>> {
        if (!imdbId.startsWith("tt") || !imdbId.drop(2).all { it.isDigit() }) return emptyList()
        cache[imdbId]?.let { return it }
        val query = "query { title(id: \"$imdbId\") { parentsGuide { categories { category { id } severity { id } } } } }"
        val body = org.json.JSONObject().put("query", query).toString()
        val r = runCatching { Http.postJson(URL, body, headers = headers, timeoutSec = 5) }.getOrNull()
        if (r == null || !r.ok) {
            // A 403 here is IMDb's firewall turning the request away; -1 is no connection at all.
            AppLog.i("player", "parents guide: no answer for $imdbId (${r?.code ?: "no connection"} ${r?.body?.take(140)?.replace('\n', ' ').orEmpty()})")
            return emptyList()
        }
        val cats = r.obj()?.optJSONObject("data")?.optJSONObject("title")?.optJSONObject("parentsGuide")?.optJSONArray("categories")
        if (cats == null || cats.length() == 0) {
            // What actually came back, to tell "nothing on IMDb" from an answer in a shape we don't read.
            val peek = r.body.take(200).replace(Regex("\\s+"), " ")
            AppLog.i("player", "parents guide: nothing read for $imdbId (${r.body.length} chars: $peek)")
            return emptyList<Pair<String, String>>().also { cache[imdbId] = it }
        }
        val seen = mutableListOf<String>()
        val out = mutableListOf<Pair<String, String>>()
        for (i in 0 until cats.length()) {
            val c = cats.optJSONObject(i) ?: continue
            val cat = c.optJSONObject("category")?.optString("id").orEmpty().uppercase()
            // "severeVotes", "moderateVotes", "mildVotes" or "noneVotes": the level most voters picked.
            val level = c.optJSONObject("severity")?.optString("id").orEmpty().removeSuffix("Votes").lowercase()
            seen += "$cat ${level.ifBlank { "?" }}"
            val label = labels[cat] ?: continue
            if (level in order) out += label to level.replaceFirstChar { it.uppercase() }
        }
        val sorted = out.sortedBy { order[it.second.lowercase()] ?: 3 }
        AppLog.i("player", "parents guide for $imdbId: ${seen.joinToString(", ").ifBlank { "no categories" }}")
        cache[imdbId] = sorted
        return sorted
    }
}
