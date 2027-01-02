package com.adamsbuilds.valflix.scrape

import com.adamsbuilds.valflix.core.Http
import com.adamsbuilds.valflix.core.Prefs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Request

/** One torrent indexer the user runs or subscribes to, spoken to in Torznab (Jackett, Prowlarr…). */
data class TorrentIndexer(val slot: Int, val name: String, val url: String, val key: String, val on: Boolean) {
    val configured: Boolean get() = url.isNotBlank()
}

/**
 * Torrent indexers the user adds themselves. ValFlix only speaks the Torznab format: which sites
 * are searched is up to the user's own Jackett or Prowlarr.
 */
class TorrentIndexers(private val prefs: Prefs) {
    companion object {
        const val SLOTS = 3

        /** "https://host/api/v2.0/indexers/all/results/torznab/api?..." -> the part before "/api". */
        fun normalize(url: String): String {
            var u = url.trim().substringBefore('?').removeSuffix("/")
            if (u.endsWith("/api")) u = u.removeSuffix("/api")
            return u.removeSuffix("/")
        }

        data class Item(val title: String, val hash: String?, val torrentUrl: String?, val sizeGb: Double, val seeders: Int)

        private val ITEM = Regex("<item\\b[^>]*>(.*?)</item>", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
        private val ATTR = Regex("<(?:torznab:)?attr\\b([^>]*)/?>", RegexOption.IGNORE_CASE)
        private val ENCLOSURE = Regex("<enclosure\\b([^>]*)/?>", RegexOption.IGNORE_CASE)

        private fun xml(s: String) = s.replace("&amp;", "&").replace("&quot;", "\"").replace("&lt;", "<")
            .replace("&gt;", ">").replace("&#39;", "'").replace("&apos;", "'")

        private fun tag(block: String, name: String): String? {
            val m = Regex("<$name\\b[^>]*>(.*?)</$name>", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)).find(block) ?: return null
            var v = m.groupValues[1].trim()
            Regex("""<!\[CDATA\[(.*?)]]>""", RegexOption.DOT_MATCHES_ALL).find(v)?.let { v = it.groupValues[1].trim() }
            return xml(v).ifBlank { null }
        }

        private fun attr(attrs: String, name: String): String? =
            Regex("\\b$name\\s*=\\s*\"([^\"]*)\"", RegexOption.IGNORE_CASE).find(attrs)?.groupValues?.get(1)?.let(::xml)
                ?: Regex("\\b$name\\s*=\\s*'([^']*)'", RegexOption.IGNORE_CASE).find(attrs)?.groupValues?.get(1)?.let(::xml)

        /** Reads a Torznab answer (an RSS feed with torznab:attr extras). */
        fun parse(body: String): List<Item> = ITEM.findAll(body).mapNotNull { m ->
            val block = m.groupValues[1]
            val title = tag(block, "title") ?: return@mapNotNull null
            val attrs = HashMap<String, String>()
            ATTR.findAll(block).forEach { a ->
                val n = attr(a.groupValues[1], "name") ?: return@forEach
                attrs[n.lowercase()] = attr(a.groupValues[1], "value") ?: ""
            }
            val enclosure = ENCLOSURE.find(block)?.groupValues?.get(1)
            val encUrl = enclosure?.let { attr(it, "url") }
            val link = tag(block, "link")
            val magnet = listOfNotNull(attrs["magneturl"], link, encUrl, tag(block, "guid")).firstOrNull { it.startsWith("magnet:") }
            val hash = Scrapers.normalizeHash(attrs["infohash"]) ?: magnet?.let { Scrapers.normalizeHash(it) }
            val torrent = listOfNotNull(encUrl, link).firstOrNull { it.startsWith("http") }
            val bytes = (attrs["size"] ?: tag(block, "size") ?: enclosure?.let { attr(it, "length") })?.toDoubleOrNull() ?: 0.0
            Item(title, hash, torrent, if (bytes > 0) bytes / 1073741824.0 else 0.0, attrs["seeders"]?.toIntOrNull() ?: 0)
        }.toList()

        /** The info hash of a .torrent file: SHA-1 of its bencoded "info" dictionary. */
        fun infoHash(torrent: ByteArray): String? {
            var i = 0
            fun skip(): Boolean {
                if (i >= torrent.size) return false
                when (torrent[i].toInt().toChar()) {
                    'i' -> { while (i < torrent.size && torrent[i].toInt().toChar() != 'e') i++; i++ }
                    'l', 'd' -> { i++; while (i < torrent.size && torrent[i].toInt().toChar() != 'e') if (!skip()) return false; i++ }
                    in '0'..'9' -> {
                        var len = 0
                        while (i < torrent.size && torrent[i].toInt().toChar() != ':') { len = len * 10 + (torrent[i] - '0'.code.toByte()); i++ }
                        i += 1 + len
                    }
                    else -> return false
                }
                return i <= torrent.size
            }
            if (torrent.isEmpty() || torrent[0].toInt().toChar() != 'd') return null
            i = 1
            while (i < torrent.size && torrent[i].toInt().toChar() != 'e') {
                val keyStart = i
                if (!skip()) return null
                val key = String(torrent, keyStart, i - keyStart, Charsets.ISO_8859_1).substringAfter(':')
                val valueStart = i
                if (!skip()) return null
                if (key == "info") {
                    val sha = java.security.MessageDigest.getInstance("SHA-1").digest(torrent.copyOfRange(valueStart, i))
                    return sha.joinToString("") { "%02x".format(it) }
                }
            }
            return null
        }
    }

    var enabled: Boolean
        get() = prefs.bool("tzn.on", false)
        set(v) = prefs.set("tzn.on", v)

    /**
     * The name shown for an indexer, from its address: the site ("https://www.torrentsite.org/api" → "Torrentsite"),
     * or for Jackett the indexer in the path ("…/indexers/1337x/results/torznab" → "1337x"). Addresses that are only
     * an IP or a home server name fall back to Jackett, Prowlarr or "Torrent indexer 2".
     */
    fun nameFor(url: String, slot: Int): String {
        val u = url.trim()
        Regex("/indexers/([^/?#]+)", RegexOption.IGNORE_CASE).find(u)?.groupValues?.get(1)
            ?.takeIf { !it.equals("all", true) }?.let { return it.replaceFirstChar { c -> c.uppercase() } }
        val host = runCatching { java.net.URI(u).host }.getOrNull().orEmpty().lowercase()
        val isAddress = host.isBlank() || host == "localhost" || !host.contains('.') ||
            host.matches(Regex("[0-9.]+")) || host.contains(':') || host.endsWith(".local") || host.endsWith(".lan")
        if (!isAddress) {
            val site = host.split('.').dropWhile { it in setOf("www", "api", "torznab") }.firstOrNull()
            if (!site.isNullOrBlank()) return site.replaceFirstChar { it.uppercase() }
        }
        return when {
            u.contains("/indexers/", true) -> "Jackett"
            u.contains(":9696") -> "Prowlarr"
            else -> "Torrent indexer $slot"
        }
    }

    fun indexer(slot: Int) = TorrentIndexer(
        slot,
        prefs.str("tzn$slot.url").takeIf { it.isNotBlank() }?.let { nameFor(it, slot) } ?: "Torrent indexer $slot",
        prefs.str("tzn$slot.url"),
        prefs.str("tzn$slot.key"),
        prefs.bool("tzn$slot.on", true),
    )
    fun indexers(): List<TorrentIndexer> = (1..SLOTS).map(::indexer)
    fun active(): List<TorrentIndexer> = if (!enabled) emptyList() else indexers().filter { it.configured && it.on }
    fun save(slot: Int, label: String, url: String, key: String) {
        // Agreed to for the server it was: another one starts with it off.
        if (CacheChecker.server(normalize(url)) != CacheChecker.server(prefs.str("tzn$slot.url"))) prefs.remove("tzn$slot.check")
        prefs.set("tzn$slot.label", label.trim())
        prefs.set("tzn$slot.url", normalize(url))
        prefs.set("tzn$slot.key", key.trim())
        prefs.set("tzn$slot.on", true)
    }
    /** The server to ask what's cached ([CacheChecker]), for an indexer that can say. */
    fun checker(slot: Int): String? = CacheChecker.server(prefs.str("tzn$slot.url"))?.takeIf(CacheChecker::safe)
    /** Switched on for this indexer, whether or not it's also searched. */
    fun checks(slot: Int): Boolean = prefs.bool("tzn$slot.check", false) && checker(slot) != null
    fun setChecks(slot: Int, on: Boolean) = prefs.set("tzn$slot.check", on)
    /** The servers to ask, each once. */
    fun checkers(): List<String> = (1..SLOTS).filter(::checks).mapNotNull(::checker).distinct()

    fun setOn(slot: Int, on: Boolean) = prefs.set("tzn$slot.on", on)
    fun remove(slot: Int) = prefs.remove("tzn$slot.label", "tzn$slot.url", "tzn$slot.key", "tzn$slot.on", "tzn$slot.check")

    private fun apiUrl(base: String, key: String, params: String) =
        "${normalize(base)}/api?$params" + if (key.isNotBlank()) "&apikey=${NameSearch.enc(key.trim())}" else ""

    /** Checks the indexer answers; returns an error message or null. */
    suspend fun test(url: String, key: String): String? {
        if (!url.trim().startsWith("http")) return "Enter the address, starting with http:// or https://"
        val res = Http.get(apiUrl(url, key, "t=caps"), timeoutSec = 15)
        return when {
            res.code == 401 || res.code == 403 -> "The indexer didn't accept that API key."
            !res.ok -> "The indexer didn't answer (error ${res.code})."
            Regex("<error\\b", RegexOption.IGNORE_CASE).containsMatchIn(res.body) ->
                Regex("description=\"([^\"]+)\"").find(res.body)?.groupValues?.get(1) ?: "The indexer refused the request."
            !res.body.contains("<caps", true) -> "That address doesn't answer like a Torznab indexer."
            else -> null
        }
    }

    /** One search on one indexer: hits with an info hash (looked up from the .torrent file when it isn't given). */
    suspend fun search(ix: TorrentIndexer, query: String, timeout: Int): List<RawHit> = coroutineScope {
        val res = Http.get(apiUrl(ix.url, ix.key, "t=search&q=${NameSearch.enc(query)}&cat=2000,5000&limit=100"), timeoutSec = timeout)
        if (!res.ok) return@coroutineScope emptyList()
        val items = parse(res.body)
        val gate = Semaphore(6)
        items.mapIndexed { n, it ->
            async {
                val hash = it.hash ?: if (n < 40 && it.torrentUrl != null) {
                    gate.withPermit { withTimeoutOrNull(6000L) { hashFromLink(it.torrentUrl) } }
                } else null
                hash?.let { h -> RawHit(h, it.title, it.sizeGb, it.seeders, null) }
            }
        }.mapNotNull { it.await() }
    }

    /** Download links either redirect to a magnet or hand back the .torrent file. */
    private suspend fun hashFromLink(url: String): String? = withContext(Dispatchers.IO) {
        runCatching {
            val client = Http.client.newBuilder().followRedirects(false).followSslRedirects(false).build()
            var next = url
            repeat(4) {
                val req = Request.Builder().url(next).header("User-Agent", Http.USER_AGENT).build()
                client.newCall(req).execute().use { r ->
                    if (r.isRedirect) {
                        val loc = r.header("Location") ?: return@runCatching null
                        if (loc.startsWith("magnet:")) return@runCatching Scrapers.normalizeHash(loc)
                        next = r.request.url.resolve(loc)?.toString() ?: return@runCatching null
                    } else {
                        if (!r.isSuccessful) return@runCatching null
                        val body = r.body ?: return@runCatching null
                        if ((body.contentLength()) > 8_000_000) return@runCatching null
                        return@runCatching infoHash(body.bytes())
                    }
                }
            }
            null
        }.getOrNull()
    }
}
