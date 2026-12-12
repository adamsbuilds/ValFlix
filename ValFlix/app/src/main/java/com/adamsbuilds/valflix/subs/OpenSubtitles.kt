package com.adamsbuilds.valflix.subs

import com.adamsbuilds.valflix.BuildConfig
import com.adamsbuilds.valflix.core.AppLog
import com.adamsbuilds.valflix.core.Http
import com.adamsbuilds.valflix.core.Prefs
import com.adamsbuilds.valflix.core.objects
import com.adamsbuilds.valflix.core.str
import com.adamsbuilds.valflix.core.urlEncode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.util.Locale
import java.util.concurrent.TimeUnit

/** One subtitle file OpenSubtitles has for what's playing. */
data class SubResult(
    val fileId: Long,
    val language: String,
    val release: String,
    val downloads: Int,
    val hashMatch: Boolean,
    val hearingImpaired: Boolean,
    val aiTranslated: Boolean,
    val machineTranslated: Boolean,
    /** Only the foreign-language parts (signs, other languages), not the full dialogue. */
    val forced: Boolean = false,
    /** The frame rate it was timed for (0 when not given). */
    val fps: Double = 0.0,
    /** Uploaded by someone OpenSubtitles trusts. */
    val trusted: Boolean = false,
) {
    /** Timed for a different frame rate than [videoFps], so it would drift out of sync. Unknown on either side counts as fine. */
    fun fpsMismatch(videoFps: Float?): Boolean =
        videoFps != null && videoFps > 0f && fps > 0.0 && kotlin.math.abs(fps - videoFps) > 0.05
}

/** What came back from a download: the saved file, or why there isn't one. */
data class SubDownload(val file: File?, val error: String? = null, val remaining: Int? = null)

/**
 * Subtitle search on OpenSubtitles.com with ValFlix's own API key. Anonymous downloads work
 * straight away (OpenSubtitles caps them per day); signing in to an OpenSubtitles account raises
 * the cap to that account's allowance.
 */
class OpenSubtitles(private val prefs: Prefs) {
    private val api = "https://api.opensubtitles.com/api/v1/"

    val username: String get() = prefs.str("opensubtitles.user")
    val signedIn: Boolean get() = username.isNotBlank() && prefs.str("opensubtitles.pass").isNotBlank()

    private fun userAgent() = "ValFlix v${BuildConfig.VERSION_NAME.substringBefore('-')}"

    private fun headers(withToken: Boolean): Map<String, String> = buildMap {
        put("Api-Key", BuildConfig.OPENSUBTITLES_API_KEY)
        put("User-Agent", userAgent())
        if (withToken) prefs.str("opensubtitles.token").takeIf { it.isNotBlank() }?.let { put("Authorization", "Bearer $it") }
    }

    /** Where signed-in calls go (OpenSubtitles may hand VIP accounts their own server). */
    private fun base(): String = prefs.str("opensubtitles.base").takeIf { it.isNotBlank() }?.let { "https://$it/api/v1/" } ?: api

    /** Signs in and keeps the token. Returns null when it worked, else what went wrong. */
    suspend fun signIn(user: String, pass: String): String? {
        val r = Http.postJson("${api}login", JSONObject().put("username", user).put("password", pass).toString(), headers(false), timeoutSec = 20)
        val o = r.obj()
        val token = o?.str("token")
        if (!r.ok || token == null) {
            AppLog.w("subs", "OpenSubtitles sign-in -> HTTP ${r.code} ${r.body.take(120)}")
            return o?.str("message") ?: if (r.code == 401) "Wrong username or password" else "Couldn't reach OpenSubtitles (${r.code})"
        }
        prefs.set("opensubtitles.user", user)
        prefs.set("opensubtitles.pass", pass)
        prefs.set("opensubtitles.token", token)
        prefs.set("opensubtitles.base", o.str("base_url")?.removePrefix("https://")?.removeSuffix("/").orEmpty())
        val allowed = o.optJSONObject("user")?.optInt("allowed_downloads", 0) ?: 0
        AppLog.i("subs", "OpenSubtitles: signed in${if (allowed > 0) ", $allowed downloads a day" else ""}")
        return null
    }

    fun signOut() {
        prefs.remove("opensubtitles.user", "opensubtitles.pass", "opensubtitles.token", "opensubtitles.base")
    }

    /**
     * Subtitles for a movie ([season] null) or an episode, in [languages] (most wanted first),
     * best first: your languages in order (full subtitles before forced-only), then files made for
     * this exact video ([hash]), then ones timed for the video's frame rate ([videoFps]), then
     * release names closest to [releaseName] (trusted uploaders first among close ones), then the
     * most downloaded.
     */
    suspend fun search(tmdbId: Int, season: Int?, episode: Int?, languages: List<String>, hash: String?, releaseName: String?, videoFps: Float? = null): List<SubResult>? {
        val langs = languages.map { it.lowercase(Locale.ROOT) }.filter { it.isNotBlank() }.distinct()
        // OpenSubtitles wants the parameters sorted and lower case (it redirects otherwise).
        val params = sortedMapOf<String, String>()
        if (season != null && episode != null) {
            params["parent_tmdb_id"] = tmdbId.toString()
            params["season_number"] = season.toString()
            params["episode_number"] = episode.toString()
        } else {
            params["tmdb_id"] = tmdbId.toString()
        }
        if (langs.isNotEmpty()) params["languages"] = langs.sorted().joinToString(",")
        hash?.let { params["moviehash"] = it }
        val url = api + "subtitles?" + params.entries.joinToString("&") { "${it.key}=${it.value.urlEncode().replace("%2C", ",")}" }
        val r = Http.get(url, headers(false), timeoutSec = 20)
        val data = r.obj()?.optJSONArray("data") ?: run {
            AppLog.w("subs", "OpenSubtitles search -> HTTP ${r.code} ${r.body.take(120)}")
            return null
        }
        val wantedRelease = releaseName?.let { words(it) }.orEmpty()
        val results = data.objects().flatMap { item ->
            val a = item.optJSONObject("attributes") ?: return@flatMap emptyList()
            val lang = a.str("language").orEmpty()
            a.optJSONArray("files")?.objects().orEmpty().mapNotNull { f ->
                val id = f.optLong("file_id", 0L).takeIf { it > 0 } ?: return@mapNotNull null
                SubResult(
                    fileId = id,
                    language = lang,
                    release = a.str("release") ?: f.str("file_name").orEmpty(),
                    downloads = a.optInt("download_count", 0),
                    hashMatch = a.optBoolean("moviehash_match", false),
                    hearingImpaired = a.optBoolean("hearing_impaired", false),
                    aiTranslated = a.optBoolean("ai_translated", false),
                    machineTranslated = a.optBoolean("machine_translated", false),
                    fps = a.optDouble("fps", 0.0).takeIf { !it.isNaN() } ?: 0.0,
                    trusted = a.optBoolean("from_trusted", false),
                    forced = a.optBoolean("foreign_parts_only", false) ||
                        listOf(a.str("release"), f.str("file_name")).any { it?.contains("forced", ignoreCase = true) == true },
                )
            }
        }
        fun langRank(l: String) = langs.indexOfFirst { it == l.lowercase(Locale.ROOT) || it.substringBefore('-') == l.lowercase(Locale.ROOT).substringBefore('-') }
            .let { if (it < 0) langs.size else it }
        return results.sortedWith(
            compareBy<SubResult> { langRank(it.language) }
                .thenBy { it.forced }
                .thenByDescending { it.hashMatch }
                .thenBy { it.fpsMismatch(videoFps) }
                .thenBy { it.aiTranslated || it.machineTranslated }
                // Near-equal release matches count as a tie, so a trusted uploader can come first.
                .thenByDescending { Math.round(similarity(wantedRelease, words(it.release)) * 10) }
                .thenByDescending { it.trusted }
                .thenByDescending { it.downloads }
        )
    }

    /** Downloads one subtitle file as SRT into [dir]. */
    suspend fun download(result: SubResult, dir: File): SubDownload {
        var r = requestLink(result.fileId)
        // A signed-in token runs out after a while: sign in again once and retry.
        if (r.code == 401 && signedIn) {
            signIn(username, prefs.str("opensubtitles.pass"))
            r = requestLink(result.fileId)
        }
        val o = r.obj()
        val link = o?.str("link")
        val remaining = o?.optInt("remaining", -1)?.takeIf { it >= 0 }
        if (!r.ok || link == null) {
            AppLog.w("subs", "OpenSubtitles download -> HTTP ${r.code} ${r.body.take(160)}")
            val msg = o?.str("message")
            return SubDownload(null, when {
                r.code == 406 || msg?.contains("allowed", ignoreCase = true) == true ->
                    if (signedIn) "Today's OpenSubtitles downloads are used up" else "Today's free OpenSubtitles downloads are used up. Sign in to OpenSubtitles in Settings for more"
                msg != null -> msg
                else -> "Couldn't download the subtitles (${r.code})"
            })
        }
        val file = withContext(Dispatchers.IO) {
            runCatching {
                dir.mkdirs()
                val out = File(dir, "os-${result.fileId}.srt")
                Http.client.newBuilder().callTimeout(30, TimeUnit.SECONDS).build()
                    .newCall(Request.Builder().url(link).header("User-Agent", userAgent()).build()).execute().use { resp ->
                        if (!resp.isSuccessful) return@runCatching null
                        out.writeBytes(resp.body?.bytes() ?: return@runCatching null)
                    }
                out.takeIf { it.length() > 0 }
            }.getOrNull()
        }
        AppLog.i("subs", "OpenSubtitles: ${if (file != null) "downloaded" else "couldn't save"} ${result.language} \"${result.release.take(80)}\"${remaining?.let { " ($it left today)" } ?: ""}")
        return if (file != null) SubDownload(file, remaining = remaining) else SubDownload(null, "Couldn't download the subtitles")
    }

    private suspend fun requestLink(fileId: Long) = Http.postJson(
        base() + "download",
        JSONObject().put("file_id", fileId).put("sub_format", "srt").toString(),
        headers(true),
        timeoutSec = 20,
    )

    companion object {
        private val split = Regex("[^a-z0-9]+")
        private val noise = setOf("mkv", "mp4", "avi", "srt", "www", "com", "org", "the", "and")

        fun words(name: String): Set<String> =
            name.lowercase(Locale.ROOT).split(split).filter { it.length > 1 && it !in noise }.toSet()

        /** How much two release names share (0..1), so the closest release comes first. */
        fun similarity(a: Set<String>, b: Set<String>): Double {
            if (a.isEmpty() || b.isEmpty()) return 0.0
            val common = a.intersect(b).size
            return common.toDouble() / (a.size + b.size - common)
        }

        /**
         * OpenSubtitles' file fingerprint: the file size plus the first and last 64 KB read as
         * little-endian 64-bit numbers, all added together. Two range requests, no full download.
         */
        suspend fun hashOf(url: String, userAgent: String, headers: Map<String, String> = emptyMap()): String? = withContext(Dispatchers.IO) {
            runCatching {
                val chunk = 65536L
                val client = Http.client.newBuilder().callTimeout(12, TimeUnit.SECONDS).build()
                fun range(from: Long, to: Long): Pair<ByteArray, Long?>? {
                    val req = Request.Builder().url(url).header("User-Agent", userAgent).header("Range", "bytes=$from-$to")
                    headers.forEach { (k, v) -> req.header(k, v) }
                    client.newCall(req.build()).execute().use { r ->
                        if (r.code != 206) return null
                        val total = r.header("Content-Range")?.substringAfter('/')?.toLongOrNull()
                        val bytes = r.body?.byteStream()?.use { s ->
                            val buf = ByteArray((to - from + 1).toInt())
                            var n = 0
                            while (n < buf.size) { val k = s.read(buf, n, buf.size - n); if (k < 0) break; n += k }
                            if (n < buf.size) return null
                            buf
                        } ?: return null
                        return bytes to total
                    }
                }
                val (head, size) = range(0, chunk - 1) ?: return@runCatching null
                if (size == null || size < chunk * 2) return@runCatching null
                val (tail, _) = range(size - chunk, size - 1) ?: return@runCatching null
                hashFrom(size, head, tail)
            }.getOrNull()
        }

        fun hashFrom(size: Long, head: ByteArray, tail: ByteArray): String {
            var h = size
            for (buf in listOf(head, tail)) {
                val bb = java.nio.ByteBuffer.wrap(buf).order(java.nio.ByteOrder.LITTLE_ENDIAN)
                while (bb.remaining() >= 8) h += bb.long
            }
            return "%016x".format(h)
        }
    }
}
