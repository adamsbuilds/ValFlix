package com.adamsbuilds.valflix.scrape

import com.adamsbuilds.valflix.core.AppLog
import com.adamsbuilds.valflix.core.Http
import com.adamsbuilds.valflix.servers.ServerAddress
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import org.json.JSONObject

/**
 * What's cached on Real-Debrid and AllDebrid, which no longer say so themselves, from a StremThru server the user added
 * as a torrent indexer and switched this on for. It keeps a record of what its users found cached; "unknown" there
 * only means nobody has said so lately. It wants the account's key, to see that the subscription is running.
 */
object CacheChecker {
    /** ValFlix's ids for the services it's asked about, and StremThru's names for them. */
    val SERVICES = mapOf("rd" to "realdebrid", "ad" to "alldebrid")

    /** Up to 500 are allowed, but they go in the address, which some servers want under 8 KB. */
    const val BATCH = 150

    private val path = Regex("""^(https?://[^?#]+?)/v0/torznab(/api)?/?$""", RegexOption.IGNORE_CASE)

    /** The server behind a StremThru indexer's address; null for any other kind of indexer. */
    fun server(indexerUrl: String): String? = path.find(indexerUrl.trim().substringBefore('?'))?.groupValues?.get(1)

    /** Whether a key may be sent to [server]: over https, or to a machine at home. */
    fun safe(server: String): Boolean = server.startsWith("https://", true) || ServerAddress.isPrivate(ServerAddress.host(server))

    /** The hashes an answer says are cached. */
    fun cached(answer: JSONObject?): Set<String> {
        val items = answer?.optJSONObject("data")?.optJSONArray("items") ?: return emptySet()
        return (0 until items.length()).mapNotNull { items.optJSONObject(it) }
            .filter { it.optString("status") == "cached" }.map { it.optString("hash").lowercase() }.filter { it.isNotBlank() }.toSet()
    }

    // What it marked this run, and what the service then wouldn't play: that isn't marked again.
    private val marked = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private val refused = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private val worked = java.util.concurrent.atomic.AtomicInteger()
    private fun key(service: String, hash: String) = "$service:${hash.lowercase()}"

    /** Marked as cached on [service] by the checker, not by the service itself or an add-on. */
    fun isMarked(service: String, hash: String): Boolean = key(service, hash) in marked

    /** How a copy it marked turned out. */
    fun turnedOut(service: String, name: String, hash: String, played: Boolean) {
        if (!isMarked(service, hash)) return
        if (played) worked.incrementAndGet() else refused += key(service, hash)
        AppLog.i("resolve", "cache checker: marked as cached on $name, and it " + (if (played) "was" else "wasn't") + " (this run: ${worked.get()} right, ${refused.size} wrong)")
    }

    /** Which of [hashes] [server] has as cached on [service], using that account's [token]. */
    suspend fun check(server: String, service: String, token: String, hashes: List<String>): Set<String> = coroutineScope {
        val store = SERVICES[service] ?: return@coroutineScope emptySet()
        if (token.isBlank() || !safe(server)) return@coroutineScope emptySet()
        val started = System.currentTimeMillis()
        // (The plain Authorization header: it's dropped if the server sends the request on to another one.)
        val headers = mapOf("X-StremThru-Store-Name" to store, "Authorization" to "Bearer $token")
        val gate = Semaphore(4)
        val ask = hashes.map { it.lowercase() }.filter { key(service, it) !in refused }.distinct()
        val answers = ask.chunked(BATCH).map { part ->
            async { gate.withPermit { Http.get("$server/v0/store/torz/check?hash=${part.joinToString(",")}", headers, timeoutSec = 15) } }
        }.awaitAll()
        val on = answers.filter { it.ok }.flatMap { cached(it.obj()) }.toSet()
        on.forEach { marked += key(service, it) }
        val bad = answers.filter { !it.ok }
        AppLog.i("search", "cache checker: ${on.size} of ${ask.size} cached on $store (${System.currentTimeMillis() - started} ms)" +
            if (bad.isEmpty()) "" else " · ${bad.size} of ${answers.size} requests failed (HTTP ${bad.map { it.code }.distinct().joinToString()}${errorCode(bad.first().obj())})")
        on
    }

    /** The server's own code for what went wrong ("FORBIDDEN"), nothing else from its answer. */
    private fun errorCode(answer: JSONObject?): String =
        answer?.optJSONObject("error")?.optString("code")?.takeIf { it.matches(Regex("[A-Za-z_]{3,40}")) }?.let { ", $it" } ?: ""
}
