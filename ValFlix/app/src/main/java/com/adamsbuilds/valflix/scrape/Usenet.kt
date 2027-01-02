package com.adamsbuilds.valflix.scrape

import com.adamsbuilds.valflix.core.AppLog
import com.adamsbuilds.valflix.core.Http
import com.adamsbuilds.valflix.core.Prefs
import com.adamsbuilds.valflix.core.objects
import com.adamsbuilds.valflix.core.str
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject

fun md5(s: String): String =
    java.security.MessageDigest.getInstance("MD5").digest(s.trim().toByteArray()).joinToString("") { "%02x".format(it) }

/**
 * Easynews: searches its Usenet archive and plays files straight from Easynews (no debrid needed).
 * Adapted from Red Light's easynews_api.py / scrapers/easynews.py.
 */
class Easynews(private val prefs: Prefs) {
    val user: String get() = prefs.str("easynews.user")
    private val pass: String get() = prefs.str("easynews.pass")
    val configured: Boolean get() = user.isNotBlank() && pass.isNotBlank()
    var enabled: Boolean
        get() = prefs.bool("scraper.easynews.on", true)
        set(v) = prefs.set("scraper.easynews.on", v)
    val active: Boolean get() = configured && enabled

    fun authHeader(u: String = user, p: String = pass): String =
        "Basic " + android.util.Base64.encodeToString("$u:$p".toByteArray(), android.util.Base64.NO_WRAP)

    fun signIn(u: String, p: String) { prefs.set("easynews.user", u.trim()); prefs.set("easynews.pass", p) }
    fun signOut() = prefs.remove("easynews.user", "easynews.pass")

    private val videoExt = "m4v,3gp,ts,mov,divx,xvid,vob,wmv,asf,m2v,avi,mpg,mpeg,mp4,mkv,mk3d,avc,m2ts,mts,webm,flv,ogv"

    /** Raw search; null when Easynews didn't answer (or refused the sign-in). */
    suspend fun search(query: String, timeout: Int, u: String = user, p: String = pass): List<Hit>? {
        val params = listOf(
            "st" to "adv", "sb" to "1", "fex" to videoExt, "fty[]" to "VIDEO", "spamf" to "1", "u" to "1", "gx" to "1",
            "pno" to "1", "sS" to "3", "s1" to "relevance", "s1d" to "-", "pby" to "250", "safeO" to "1", "gps" to query,
        ).joinToString("&") { (k, v) -> "${NameSearch.enc(k)}=${NameSearch.enc(v)}" }
        val res = Http.get("https://members.easynews.com/2.0/search/solr-search/advanced?$params", mapOf("Authorization" to authHeader(u, p)), timeout)
        if (!res.ok) return null
        val o = res.obj() ?: return null
        val farm = o.optString("dlFarm")
        val port = o.optString("dlPort")
        val data = o.optJSONArray("data") ?: return emptyList()
        return (0 until data.length()).mapNotNull { i ->
            val o = data.optJSONObject(i) ?: return@mapNotNull null
            if (o.has("type") && !o.optString("type").equals("VIDEO", true)) return@mapNotNull null
            if (o.optBoolean("virus", false)) return@mapNotNull null
            val hash = o.optString("0").ifBlank { return@mapNotNull null }
            val title = o.optString("10").ifBlank { return@mapNotNull null }
            val ext = o.optString("11")
            val duration = o.optString("14")
            if (Regex("^\\d+s").containsMatchIn(duration) || Regex("^[0-5]m").containsMatchIn(duration)) return@mapNotNull null
            val path = "/$farm/$port/$hash$ext/$title$ext".split('/').joinToString("/") { seg -> NameSearch.enc(seg).replace("+", "%20") }
            Hit(
                name = title + ext,
                url = "https://members.easynews.com/dl$path",
                sizeGb = o.optDouble("rawSize", 0.0).let { b -> if (b > 0) b / 1073741824.0 else 0.0 },
                width = o.optInt("width", 0),
            )
        }
    }

    data class Hit(val name: String, val url: String, val sizeGb: Double, val width: Int)

    /** Checks a username/password with a tiny search; returns an error message or null. */
    suspend fun test(u: String, p: String): String? =
        if (search("test", 15, u, p) == null) "Easynews didn't accept that username and password." else null

    /** Follows Easynews' redirect to the actual file, which plays without the password. */
    suspend fun resolve(url: String): String? = withContext(Dispatchers.IO) {
        runCatching {
            val req = Request.Builder().url(url).header("Authorization", authHeader()).header("User-Agent", Http.USER_AGENT)
                // Only where it leads: asked for the whole file and hung up on, the server can be busy with that when the player comes.
                .header("Range", "bytes=0-0").get().build()
            repeat(2) { go ->
                Http.client.newCall(req).execute().use { r ->
                    if (r.isSuccessful) return@runCatching r.request.url.toString()
                    AppLog.w("resolve", "Easynews: HTTP ${r.code} for that file on ${r.request.url.host}" + if (go == 0) ", asking once more" else "")
                }
                if (go == 0) Thread.sleep(700)
            }
            null
        }.onFailure { AppLog.w("resolve", "Easynews didn't answer for that file: ${it.javaClass.simpleName}") }.getOrNull()
    }

    fun qualityFromWidth(width: Int): String = when {
        width > 1920 -> "4K"
        width > 1280 -> "1080p"
        width > 720 -> "720p"
        else -> "SD"
    }
}

/** One Newznab indexer the user adds (any indexer, NZBHydra2, Prowlarr…). */
data class NzbIndexer(val slot: Int, val name: String, val url: String, val key: String, val on: Boolean) {
    val configured: Boolean get() = url.isNotBlank() && key.isNotBlank()
}

data class NzbHit(val name: String, val link: String, val sizeGb: Double, val indexer: String)

/** Usenet search through your Newznab indexers; files are fetched and played by TorBox. */
class Usenet(private val prefs: Prefs) {
    companion object { const val SLOTS = 3 }

    var enabled: Boolean
        get() = prefs.bool("nzb.on", false)
        set(v) = prefs.set("nzb.on", v)

    fun indexer(slot: Int) = NzbIndexer(
        slot,
        prefs.str("nzb$slot.label").ifBlank { "Indexer $slot" },
        prefs.str("nzb$slot.url"),
        prefs.str("nzb$slot.key"),
        prefs.bool("nzb$slot.on", true),
    )

    fun indexers(): List<NzbIndexer> = (1..SLOTS).map(::indexer)
    fun active(): List<NzbIndexer> = if (!enabled) emptyList() else indexers().filter { it.configured && it.on }

    fun save(slot: Int, label: String, url: String, key: String) {
        prefs.set("nzb$slot.label", label.trim())
        prefs.set("nzb$slot.url", url.trim().removeSuffix("/").removeSuffix("/api"))
        prefs.set("nzb$slot.key", key.trim())
        prefs.set("nzb$slot.on", true)
    }
    fun setOn(slot: Int, on: Boolean) = prefs.set("nzb$slot.on", on)
    fun remove(slot: Int) = prefs.remove("nzb$slot.label", "nzb$slot.url", "nzb$slot.key", "nzb$slot.on")

    /** Checks an indexer answers with that key; returns an error message or null. */
    suspend fun test(url: String, key: String): String? {
        val base = url.trim().removeSuffix("/").removeSuffix("/api")
        val res = Http.get("$base/api?t=caps&apikey=${NameSearch.enc(key.trim())}&o=json", timeoutSec = 15)
        return when {
            !base.startsWith("http") -> "Enter the indexer's address, starting with https://"
            !res.ok -> "The indexer didn't answer (error ${res.code})."
            res.body.contains("error", true) && res.body.contains("api", true) && res.obj()?.has("error") == true ->
                "The indexer didn't accept that API key."
            else -> null
        }
    }

    suspend fun search(ix: NzbIndexer, query: String, timeout: Int): List<NzbHit> {
        val res = Http.get(
            "${ix.url}/api?t=search&apikey=${NameSearch.enc(ix.key)}&q=${NameSearch.enc(query)}&o=json&limit=100&cat=2000,5000",
            timeoutSec = timeout,
        )
        if (!res.ok) return emptyList()
        val channel = res.obj()?.let { it.optJSONObject("channel") ?: it.optJSONObject("rss")?.optJSONObject("channel") } ?: return emptyList()
        val items: List<JSONObject> = when (val i = channel.opt("item")) {
            is JSONArray -> i.objects()
            is JSONObject -> listOf(i)
            else -> emptyList()
        }
        return items.mapNotNull { item ->
            val attrs = HashMap<String, String>()
            val rawAttrs = item.opt("newznab:attr") ?: item.opt("attr")
            val list = when (rawAttrs) { is JSONArray -> rawAttrs.objects(); is JSONObject -> listOf(rawAttrs); else -> emptyList() }
            list.forEach { a ->
                val inner = a.optJSONObject("@attributes") ?: a
                val n = inner.str("@name") ?: inner.str("name") ?: return@forEach
                attrs[n] = inner.str("@value") ?: inner.str("value") ?: ""
            }
            val enclosure = when (val e = item.opt("enclosure")) { is JSONArray -> e.optJSONObject(0); is JSONObject -> e; else -> null }
            val encAttrs = enclosure?.optJSONObject("@attributes") ?: enclosure
            val link = item.str("link") ?: encAttrs?.str("@url") ?: encAttrs?.str("url") ?: return@mapNotNull null
            val name = item.str("title") ?: return@mapNotNull null
            val bytes = (attrs["size"] ?: encAttrs?.str("@length") ?: encAttrs?.str("length"))?.toDoubleOrNull() ?: 0.0
            NzbHit(name, link, if (bytes > 0) bytes / 1073741824.0 else 0.0, ix.name)
        }
    }
}
