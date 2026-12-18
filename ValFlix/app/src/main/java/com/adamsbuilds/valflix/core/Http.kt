package com.adamsbuilds.valflix.core

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.FormBody
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

class HttpResult(val code: Int, val body: String, val headers: Map<String, String> = emptyMap()) {
    fun header(name: String): String? = headers[name.lowercase()]
    val ok: Boolean get() = code in 200..299
    fun obj(): JSONObject? = try { JSONObject(body) } catch (e: Exception) { null }
    fun arr(): JSONArray? = try { JSONArray(body) } catch (e: Exception) { null }
}

/**
 * Every request goes through [RateGuard], which keeps each service inside its limits and pauses one
 * that says "too many requests".
 */
object Http {
    /** What ValFlix calls itself to the services it signs in to or uses ("ValFlix/0.1.124 (Android 11)"). */
    val APP_AGENT: String by lazy {
        val version = com.adamsbuilds.valflix.BuildConfig.VERSION_NAME.substringBefore('-')
        val android = runCatching { android.os.Build.VERSION.RELEASE }.getOrNull()
        if (android.isNullOrBlank()) "ValFlix/$version" else "ValFlix/$version (Android $android)"
    }
    const val USER_AGENT = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"
    private val JSON = "application/json; charset=utf-8".toMediaType()

    val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    /** Sends a request once only: no quiet resend after a dropped connection (a sign-in renewal). */
    private val onceClient: OkHttpClient by lazy { client.newBuilder().retryOnConnectionFailure(false).build() }

    /** A JSON POST that's sent exactly once, for requests that mustn't reach the server twice. */
    suspend fun postJsonOnce(url: String, json: String, headers: Map<String, String> = emptyMap()): HttpResult =
        RateGuard.run(url, write = true) { withContext(Dispatchers.IO) {
            try {
                onceClient.newCall(builder(url, headers).post(json.toRequestBody(JSON)).build()).execute().use { r ->
                    HttpResult(r.code, r.body?.string() ?: "", r.headers.toMultimap().mapKeys { it.key.lowercase() }.mapValues { it.value.firstOrNull().orEmpty() })
                }
            } catch (e: Exception) {
                HttpResult(-1, e.message ?: "")
            }
        } }

    /** A form POST that's sent exactly once (a sign-in renewal): no quiet resend after a dropped connection. */
    suspend fun postFormOnce(url: String, form: List<Pair<String, String>>, headers: Map<String, String> = emptyMap()): HttpResult =
        RateGuard.run(url, write = true) { withContext(Dispatchers.IO) {
            try {
                val body = FormBody.Builder().apply { form.forEach { add(it.first, it.second) } }.build()
                onceClient.newCall(builder(url, headers).post(body).build()).execute().use { r ->
                    HttpResult(r.code, r.body?.string() ?: "", r.headers.toMultimap().mapKeys { it.key.lowercase() }.mapValues { it.value.firstOrNull().orEmpty() })
                }
            } catch (e: Exception) {
                HttpResult(-1, e.message ?: "")
            }
        } }

    private fun clientFor(timeoutSec: Int?): OkHttpClient =
        if (timeoutSec == null) client
        else client.newBuilder()
            .callTimeout(timeoutSec.toLong(), TimeUnit.SECONDS)
            .readTimeout(timeoutSec.toLong(), TimeUnit.SECONDS)
            .build()

    private fun execute(request: Request, timeoutSec: Int?): HttpResult =
        try {
            clientFor(timeoutSec).newCall(request).execute().use { r ->
                HttpResult(r.code, r.body?.string() ?: "", r.headers.toMultimap().mapKeys { it.key.lowercase() }.mapValues { it.value.firstOrNull().orEmpty() })
            }
        } catch (e: Exception) {
            HttpResult(-1, e.message ?: "")
        }

    private fun builder(url: String, headers: Map<String, String>): Request.Builder {
        // Known services (Trakt, Simkl, TMDb, the debrids…) are told it's ValFlix, as their docs ask; a browser
        // name on a request that plainly isn't from a browser can look like a bot to their firewalls. Add-ons and
        // sites keep the browser name.
        val ua = if (RateGuard.isService(url)) APP_AGENT else USER_AGENT
        val b = Request.Builder().url(url).header("User-Agent", ua).header("Accept", "application/json")
        headers.forEach { (k, v) -> b.header(k, v) }
        return b
    }

    suspend fun get(url: String, headers: Map<String, String> = emptyMap(), timeoutSec: Int? = null): HttpResult =
        RateGuard.run(url, write = false) { withContext(Dispatchers.IO) { execute(builder(url, headers).get().build(), timeoutSec) } }

    /** A GET that doesn't follow a redirect, for reading where it points (Simkl's id lookups). */
    suspend fun getNoRedirect(url: String, headers: Map<String, String> = emptyMap()): HttpResult =
        RateGuard.run(url, write = false) {
            withContext(Dispatchers.IO) {
                try {
                    noRedirectClient.newCall(builder(url, headers).get().build()).execute().use { r ->
                        HttpResult(r.code, r.body?.string() ?: "", r.headers.toMultimap().mapKeys { it.key.lowercase() }.mapValues { it.value.firstOrNull().orEmpty() })
                    }
                } catch (e: Exception) {
                    HttpResult(-1, e.message ?: "")
                }
            }
        }

    private val noRedirectClient: OkHttpClient by lazy { client.newBuilder().followRedirects(false).followSslRedirects(false).build() }

    suspend fun postForm(
        url: String,
        form: List<Pair<String, String>>,
        headers: Map<String, String> = emptyMap(),
        timeoutSec: Int? = null,
    ): HttpResult = RateGuard.run(url, write = true) {
        withContext(Dispatchers.IO) {
            val body = FormBody.Builder().apply { form.forEach { add(it.first, it.second) } }.build()
            execute(builder(url, headers).post(body).build(), timeoutSec)
        }
    }

    suspend fun postJson(
        url: String,
        json: String,
        headers: Map<String, String> = emptyMap(),
        method: String = "POST",
        timeoutSec: Int? = null,
    ): HttpResult = RateGuard.run(url, write = true) {
        withContext(Dispatchers.IO) { execute(builder(url, headers).method(method, json.toRequestBody(JSON)).build(), timeoutSec) }
    }

    /** A POST with a body of any type (casting: SOAP XML for DLNA TVs, an empty body for a Roku). */
    suspend fun postText(
        url: String,
        body: String,
        contentType: String,
        headers: Map<String, String> = emptyMap(),
        timeoutSec: Int? = 8,
    ): HttpResult = RateGuard.run(url, write = true) {
        withContext(Dispatchers.IO) { execute(builder(url, headers).post(body.toRequestBody(contentType.toMediaType())).build(), timeoutSec) }
    }

    suspend fun delete(url: String, headers: Map<String, String> = emptyMap()): HttpResult =
        RateGuard.run(url, write = true) { withContext(Dispatchers.IO) { execute(builder(url, headers).delete().build(), null) } }
}

fun JSONObject.str(key: String): String? =
    if (has(key) && !isNull(key)) optString(key).takeIf { it.isNotBlank() && it != "null" } else null

fun JSONObject.intOrNull(key: String): Int? =
    if (has(key) && !isNull(key)) try { getInt(key) } catch (e: Exception) { null } else null

fun JSONArray.objects(): List<JSONObject> = (0 until length()).mapNotNull { optJSONObject(it) }

fun String.urlEncode(): String = java.net.URLEncoder.encode(this, "UTF-8")
