package com.adamsbuilds.valflix.player

import com.adamsbuilds.valflix.core.AppLog
import com.adamsbuilds.valflix.core.Http
import com.adamsbuilds.valflix.core.HttpResult
import java.util.concurrent.ConcurrentHashMap

/** What's shown as playback starts: the age rating (TMDb) and IMDb's Parents Guide lines, most severe first. */
data class ContentGuide(val rating: String, val lines: List<Pair<String, String>>)

/**
 * IMDb's Parents Guide (Sex & nudity, Violence, Language, Alcohol & drugs, Frightening scenes, each None /
 * Mild / Moderate / Severe, the level most IMDb users voted for), asked from IMDb straight from this device.
 * It's unofficial (IMDb's API proper is a paid business licence) and IMDb's firewall may turn requests away,
 * so for now three ways in are each tried and logged, to find the one that gets through. When none do, only
 * these lines go missing (the TMDb age rating still shows).
 */
object ParentsGuide {
    private val cache = ConcurrentHashMap<String, List<Pair<String, String>>>()
    private val labels = linkedMapOf(
        "VIOLENCE" to "Violence",
        "NUDITY" to "Sex & nudity",
        "PROFANITY" to "Language",
        "ALCOHOL" to "Alcohol & drugs",
        "FRIGHTENING" to "Frightening scenes",
    )
    private val order = mapOf("severe" to 0, "moderate" to 1, "mild" to 2)
    private const val CHROME = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

    private class Route(val name: String, val ask: suspend (String) -> HttpResult)

    private fun gqlBody(id: String) = org.json.JSONObject()
        .put("query", "query { title(id: \"$id\") { parentsGuide { categories { category { id } severity { id } } } } }").toString()

    private val routes = listOf(
        // 1. The cached data service the imdb.com website itself calls.
        Route("imdb.com's data cache") { id ->
            Http.postJson("https://caching.graphql.imdb.com/", gqlBody(id), timeoutSec = 6, headers = mapOf(
                "User-Agent" to CHROME, "Referer" to "https://www.imdb.com/", "Origin" to "https://www.imdb.com",
                "Accept" to "application/graphql+json, application/json", "Accept-Language" to "en-US,en;q=0.9",
                "x-imdb-client-name" to "imdb-web-next-localized", "x-imdb-user-country" to "US", "x-imdb-user-language" to "en-US",
            ))
        },
        // 2. The data service as IMDb's Android app asks it.
        Route("IMDb app") { id ->
            Http.postJson("https://api.graphql.imdb.com/", gqlBody(id), timeoutSec = 6, headers = mapOf(
                "User-Agent" to "IMDb/9.1.5.109150100 (${android.os.Build.MANUFACTURER}|${android.os.Build.MODEL}; Android ${android.os.Build.VERSION.RELEASE}; ${android.os.Build.BRAND})",
                "Accept" to "application/json", "Accept-Language" to "en-US",
                "x-imdb-client-name" to "imdb-android", "x-imdb-user-country" to "US", "x-imdb-user-language" to "en-US",
            ))
        },
        // 3. The Parents Guide web page, whose data is built into the page.
        Route("Parents Guide page") { id ->
            Http.get("https://www.imdb.com/title/$id/parentalguide/", timeoutSec = 8, headers = mapOf(
                "User-Agent" to CHROME, "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
                "Accept-Language" to "en-US,en;q=0.9",
            ))
        },
    )

    /** Category → severity ("Violence" to "Severe"), most severe first; empty when IMDb has nothing to say. */
    suspend fun fetch(imdbId: String): List<Pair<String, String>> {
        if (!imdbId.startsWith("tt") || !imdbId.drop(2).all { it.isDigit() }) return emptyList()
        cache[imdbId]?.let { return it }
        var found: List<Pair<String, String>>? = null
        for (route in routes) {
            val r = runCatching { route.ask(imdbId) }.getOrNull()
            val verdict = when {
                r == null -> "failed to send"
                r.code == -1 -> "no connection (${r.body.take(100)})"
                !r.ok -> "HTTP ${r.code}${if (r.code == 403) " (blocked)" else ""} ${r.body.take(100).replace(Regex("\\s+"), " ")}"
                else -> {
                    val got = read(r.body)
                    if (got == null) "HTTP 200 but nothing read (${r.body.length} chars: ${peek(r.body)})"
                    else {
                        if (found == null) found = got.first
                        "worked: ${got.second.ifBlank { "no categories" }}"
                    }
                }
            }
            AppLog.i("player", "parents guide via ${route.name} for $imdbId: $verdict")
        }
        val result = found.orEmpty()
        if (found != null) cache[imdbId] = result
        return result
    }

    /** Finds the guide in a data-service answer or in the page's built-in data: (lines, what was seen) or null. */
    private fun read(body: String): Pair<List<Pair<String, String>>, String>? {
        val json = runCatching { org.json.JSONObject(body) }.getOrNull()
            ?: Regex("<script id=\"__NEXT_DATA__\"[^>]*>(.*?)</script>", RegexOption.DOT_MATCHES_ALL).find(body)
                ?.groupValues?.get(1)?.let { runCatching { org.json.JSONObject(it) }.getOrNull() }
            ?: return null
        val cats = mutableListOf<org.json.JSONObject>()
        collect(json, cats, 0)
        if (cats.isEmpty()) return null
        val seen = mutableListOf<String>()
        val out = mutableListOf<Pair<String, String>>()
        for (c in cats) {
            val cat = c.optJSONObject("category")?.optString("id").orEmpty().uppercase()
            if (seen.any { it.startsWith("$cat ") }) continue
            // "severeVotes", "moderateVotes", "mildVotes" or "noneVotes": the level most voters picked.
            val sev = c.optJSONObject("severity") ?: c.optJSONObject("severitySummary")
            val level = sev?.optString("id").orEmpty().removeSuffix("Votes").lowercase()
            seen += "$cat ${level.ifBlank { "?" }}"
            val label = labels[cat] ?: continue
            if (level in order) out += label to level.replaceFirstChar { it.uppercase() }
        }
        return out.sortedBy { order[it.second.lowercase()] ?: 3 } to seen.joinToString(", ")
    }

    /** Every object holding a Parents Guide category ({category: {id: "NUDITY"...}, severity...}). */
    private fun collect(node: Any?, into: MutableList<org.json.JSONObject>, depth: Int) {
        if (depth > 40) return
        when (node) {
            is org.json.JSONObject -> {
                val id = node.optJSONObject("category")?.optString("id").orEmpty().uppercase()
                if (id in labels && (node.has("severity") || node.has("severitySummary"))) into += node
                else node.keys().forEach { collect(node.opt(it), into, depth + 1) }
            }
            is org.json.JSONArray -> for (i in 0 until node.length()) collect(node.opt(i), into, depth + 1)
        }
    }

    /** A short look at what came back, around the first mention of a guide category if there is one. */
    private fun peek(body: String): String {
        val at = listOf("NUDITY", "nudity", "parentsGuide").map { body.indexOf(it) }.filter { it >= 0 }.minOrNull()
        val from = ((at ?: 0) - 40).coerceAtLeast(0)
        return body.substring(from, minOf(body.length, from + 220)).replace(Regex("\\s+"), " ")
    }
}
