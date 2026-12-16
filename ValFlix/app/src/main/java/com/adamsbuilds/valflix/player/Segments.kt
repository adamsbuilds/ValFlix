package com.adamsbuilds.valflix.player

import com.adamsbuilds.valflix.core.Http
import com.adamsbuilds.valflix.core.urlEncode
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject

/** A stretch of the video in milliseconds. */
data class Segment(val start: Long, val end: Long)

/** Where the intro/recap are and when the credits start, from the community segment databases. */
data class Segments(val intro: Segment? = null, val recap: Segment? = null, val creditsStart: Long? = null) {
    val empty get() = intro == null && recap == null && creditsStart == null
}

/**
 * Looks the episode/movie up in TheIntroDB, SkipDB and IntroDB (and AniSkip for anime) at the
 * same time and keeps the first sensible answer for each part. Anything missing just means
 * no Skip button / the end-of-video fallback for Next episode.
 */
object SegmentDb {
    private const val TIMEOUT = 8_000L

    suspend fun fetch(
        tmdbId: Int, imdbId: String?, isMovie: Boolean, season: Int?, episode: Int?,
        durationMs: Long, animeTitle: String?,
    ): Segments = coroutineScope {
        val tidb = async { safe { theIntroDb(tmdbId, isMovie, season, episode, durationMs) } }
        val skipdb = async { imdbId?.let { id -> safe { skipDb(id, isMovie, season, episode, durationMs) } } }
        val introdb = async { if (isMovie || imdbId == null) null else safe { introDb(imdbId, season, episode) } }
        val ani = async { if (animeTitle == null || episode == null) null else safe { aniSkip(tmdbId, animeTitle, season ?: 1, episode) } }
        // Anime: AniSkip is the most complete, so it goes first there.
        val all = listOfNotNull(if (animeTitle != null) ani.await() else null, tidb.await(), skipdb.await(), introdb.await(), ani.await())
        Segments(
            intro = all.firstNotNullOfOrNull { s -> s.intro?.takeIf { validStretch(it, durationMs) } },
            recap = all.firstNotNullOfOrNull { s -> s.recap?.takeIf { validStretch(it, durationMs) } },
            creditsStart = all.firstNotNullOfOrNull { s ->
                s.creditsStart?.takeIf { durationMs <= 0 || (it >= durationMs / 2 && it < durationMs - 5_000) }
            },
        )
    }

    private suspend fun safe(block: suspend () -> Segments?): Segments? =
        withTimeoutOrNull(TIMEOUT) { runCatching { block() }.getOrNull() }

    private fun validStretch(s: Segment, durationMs: Long): Boolean {
        val len = s.end - s.start
        if (len < 5_000 || len > 6 * 60_000) return false
        return durationMs <= 0 || s.end < durationMs * 0.6
    }

    /** A segment value may be one object or a list of them; times are in ms (null = start/end). */
    private fun stretches(parent: JSONObject, vararg keys: String, startKey: String = "start_ms", endKey: String = "end_ms", scale: Double = 1.0): List<Pair<Long?, Long?>> {
        for (k in keys) {
            val v = parent.opt(k) ?: continue
            val objs = when (v) {
                is JSONArray -> (0 until v.length()).mapNotNull { v.optJSONObject(it) }
                is JSONObject -> listOf(v)
                else -> emptyList()
            }
            val list = objs.map { o ->
                fun t(key: String) = if (o.isNull(key) || !o.has(key)) null else (o.optDouble(key) * scale).toLong()
                t(startKey) to t(endKey)
            }
            if (list.isNotEmpty()) return list
        }
        return emptyList()
    }

    private fun parseMs(root: JSONObject, durationMs: Long): Segments {
        fun stretch(vararg keys: String) = stretches(root, *keys).firstOrNull { it.second != null }?.let { (s, e) -> Segment(s ?: 0L, e!!) }
        val credits = stretches(root, "credits", "outro", "ending").firstNotNullOfOrNull { it.first }
        return Segments(stretch("intro", "opening"), stretch("recap"), credits?.takeIf { durationMs <= 0 || it < durationMs })
    }

    /** TheIntroDB v4: intro/recap/credits/preview lists by TMDB id. */
    private suspend fun theIntroDb(tmdbId: Int, isMovie: Boolean, season: Int?, episode: Int?, durationMs: Long): Segments? {
        if (tmdbId <= 0) return null
        val q = buildString {
            append("tmdb_id=$tmdbId")
            if (!isMovie) append("&season=${season ?: return null}&episode=${episode ?: return null}")
            if (durationMs > 0) append("&duration_ms=$durationMs")
        }
        // A plain app User-Agent: the browser one gets Cloudflare's bot check here.
        val r = Http.get("https://api.theintrodb.org/v4/media?$q", mapOf("Accept" to "application/json", "User-Agent" to "ValFlix/1.0"))
        if (!r.ok) return null
        return r.obj()?.let { parseMs(it, durationMs) }
    }

    /** SkipDB: segments.intro / segments.credits with start_ms/end_ms, by IMDb id. */
    private suspend fun skipDb(imdbId: String, isMovie: Boolean, season: Int?, episode: Int?, durationMs: Long): Segments? {
        val q = buildString {
            append("imdb_id=$imdbId")
            if (!isMovie) append("&season=${season ?: return null}&episode=${episode ?: return null}")
            if (durationMs > 0) append("&duration=${durationMs / 1000}")
        }
        val r = Http.get("https://api.skipdb.tv/api/segments?$q", mapOf("Accept" to "application/json"))
        if (!r.ok) return null
        val o = r.obj() ?: return null
        return parseMs(o.optJSONObject("segments") ?: o, durationMs)
    }

    /** IntroDB: the intro, TV only. Now start_ms/end_ms (and start_sec/end_sec); once start/end in seconds. */
    private suspend fun introDb(imdbId: String, season: Int?, episode: Int?): Segments? {
        val r = Http.get("https://api.introdb.app/intro?imdb_id=$imdbId&season=${season ?: return null}&episode=${episode ?: return null}")
        if (!r.ok) return null
        val o = r.obj() ?: return null
        fun ms(msKey: String, secKey: String, oldKey: String): Long? = when {
            o.has(msKey) && !o.isNull(msKey) -> o.optLong(msKey)
            o.has(secKey) && !o.isNull(secKey) -> (o.optDouble(secKey) * 1000).toLong()
            o.has(oldKey) && !o.isNull(oldKey) -> (o.optDouble(oldKey) * 1000).toLong()
            else -> null
        }
        val s = ms("start_ms", "start_sec", "start") ?: return null
        val e = ms("end_ms", "end_sec", "end") ?: return null
        return if (e > s) Segments(intro = Segment(s, e)) else null
    }

    private val malIds = HashMap<String, Int?>()

    /**
     * MyAnimeList id for an anime season (AniSkip is keyed by MAL id): the anime id mapping
     * list by TMDB id + season first, then Jikan's title search.
     */
    private suspend fun malId(tmdbId: Int, title: String, season: Int): Int? {
        val query = if (season > 1) "$title season $season" else title
        synchronized(malIds) { if (malIds.containsKey(query)) return malIds[query] }
        if (tmdbId > 0) {
            val arm = Http.get("https://arm.haglund.dev/api/v2/themoviedb?id=$tmdbId").arr()
            val entries = (0 until (arm?.length() ?: 0)).mapNotNull { arm?.optJSONObject(it) }
                .filter { it.optInt("myanimelist") > 0 }
            val pick = entries.firstOrNull { it.optInt("themoviedb-season", -1) == season }
                ?: entries.singleOrNull()
            pick?.optInt("myanimelist")?.let { id ->
                synchronized(malIds) { malIds[query] = id }
                return id
            }
        }
        val r = Http.get("https://api.jikan.moe/v4/anime?q=${query.urlEncode()}&limit=5&sfw=true")
        val data = r.obj()?.optJSONArray("data") ?: return null
        val first = (0 until data.length()).mapNotNull { data.optJSONObject(it) }
            .firstOrNull { it.optString("type").equals("TV", true) } ?: data.optJSONObject(0)
        val id = first?.optInt("mal_id")?.takeIf { it > 0 }
        synchronized(malIds) { malIds[query] = id }
        return id
    }

    /** AniSkip v2: opening/ending/recap times in seconds. */
    private suspend fun aniSkip(tmdbId: Int, title: String, season: Int, episode: Int): Segments? {
        val mal = malId(tmdbId, title, season) ?: return null
        val r = Http.get("https://api.aniskip.com/v2/skip-times/$mal/$episode?types=op&types=ed&types=recap&episodeLength=0")
        val results = r.obj()?.optJSONArray("results") ?: return null
        var intro: Segment? = null
        var recap: Segment? = null
        var credits: Long? = null
        for (i in 0 until results.length()) {
            val o = results.optJSONObject(i) ?: continue
            val iv = o.optJSONObject("interval") ?: continue
            val s = (iv.optDouble("startTime") * 1000).toLong()
            val e = (iv.optDouble("endTime") * 1000).toLong()
            when (o.optString("skipType")) {
                "op" -> if (intro == null && e > s) intro = Segment(s, e)
                "recap" -> if (recap == null && e > s) recap = Segment(s, e)
                "ed" -> if (credits == null) credits = s
            }
        }
        return Segments(intro, recap, credits)
    }
}
