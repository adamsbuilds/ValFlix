package com.adamsbuilds.valflix.debrid

import com.adamsbuilds.valflix.core.AppLog
import com.adamsbuilds.valflix.core.Prefs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

/**
 * What ValFlix puts in a debrid account only to make a link: added, asked for its link, taken off again.
 * Each one is written down when it's added and crossed off once the debrid says it's gone, so one whose
 * removal failed (or was cut short) is still known to be ValFlix's: it's tried again, now and on later starts,
 * and never shown as something in your cloud. Anything not written down here is yours and is never removed.
 */
object TempItems {
    private const val KEY = "temp.items"
    /** One left this long is forgotten: it's either gone or the debrid won't take it off. */
    private const val KEEP_MS = 30L * 24 * 3_600_000
    private const val RETRY_EVERY_MS = 30L * 60_000

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Any()
    /** Items a link is being made from right now, by how many: not removed under one another. */
    private val inUse = HashMap<String, Int>()
    private val lastTry = HashMap<String, Long>()

    private fun key(debrid: String, itemId: String) = "$debrid|$itemId"
    private fun read(prefs: Prefs): JSONObject = runCatching { JSONObject(prefs.str(KEY).ifBlank { "{}" }) }.getOrDefault(JSONObject())

    /** ValFlix just added [itemId] (as [CloudItem.id] names it) to make a link; [finish] must follow. */
    fun added(prefs: Prefs, d: DebridService, itemId: String, name: String, hash: String) {
        synchronized(lock) {
            val o = read(prefs)
            o.put(key(d.id, itemId), JSONObject().put("name", name.take(120)).put("hash", hash.lowercase()).put("at", System.currentTimeMillis()))
            prefs.set(KEY, o.toString())
        }
        AppLog.i("temp", "${d.name}: added to make a link: ${name.take(100)}")
    }

    /** Is this item one ValFlix added for a link and hasn't got off yet? */
    fun isOurs(prefs: Prefs, debrid: String, itemId: String): Boolean = synchronized(lock) { read(prefs).has(key(debrid, itemId)) }

    /** Ids of every item in [debrid] that's ValFlix's own. */
    fun ours(prefs: Prefs, debrid: String): Set<String> = synchronized(lock) {
        read(prefs).keys().asSequence().filter { it.startsWith("$debrid|") }.map { it.substringAfter('|') }.toSet()
    }

    /** You (or Add packs to cloud) are keeping this torrent: it's yours from now on. */
    fun keep(prefs: Prefs, debrid: String, hash: String) = synchronized(lock) {
        val o = read(prefs)
        val mine = o.keys().asSequence().filter { it.startsWith("$debrid|") && o.optJSONObject(it)?.optString("hash").equals(hash, true) }.toList()
        if (mine.isNotEmpty()) { mine.forEach { o.remove(it) }; prefs.set(KEY, o.toString()) }
    }

    private fun forget(prefs: Prefs, k: String) = synchronized(lock) {
        val o = read(prefs)
        if (o.remove(k) != null) prefs.set(KEY, o.toString())
    }

    fun using(d: DebridService, itemId: String) = synchronized(lock) { inUse.merge(key(d.id, itemId), 1, Int::plus); Unit }

    /**
     * The link is made (or couldn't be, or you left): takes the item off again if ValFlix added it. Carries on
     * even when the page asking has closed. A removal that doesn't work is tried again after 5 seconds, 30
     * seconds and 2 minutes, then on later starts.
     */
    suspend fun finish(prefs: Prefs, d: DebridService, itemId: String) = withContext(NonCancellable) {
        val k = key(d.id, itemId)
        synchronized(lock) { inUse.merge(k, -1, Int::plus); if ((inUse[k] ?: 0) <= 0) inUse.remove(k) }
        if (remove(prefs, d, itemId)) return@withContext
        scope.launch {
            for (wait in listOf(5_000L, 30_000L, 120_000L)) {
                delay(wait)
                if (remove(prefs, d, itemId)) return@launch
            }
        }
        Unit
    }

    /** True when there's nothing left to do: gone, not ValFlix's, or in use again (whoever uses it finishes it). */
    private suspend fun remove(prefs: Prefs, d: DebridService, itemId: String): Boolean {
        val k = key(d.id, itemId)
        val name = synchronized(lock) {
            if (inUse.containsKey(k)) return true
            lastTry[k] = System.currentTimeMillis()
            read(prefs).optJSONObject(k)?.optString("name")
        } ?: return true
        val gone = runCatching { d.removeFromCloud(CloudItem(d.id, itemId, name, 0L)) }.getOrDefault(false)
        if (gone) { forget(prefs, k); AppLog.i("temp", "${d.name}: taken off again: ${name.take(100)}") }
        else AppLog.w("temp", "${d.name}: couldn't take it off, will try again: ${name.take(100)}")
        return gone
    }

    /** Leftovers from before (a removal that failed, the app closed in the middle): tried again, each at most every half hour. */
    suspend fun sweep(prefs: Prefs, debrids: List<DebridService>) {
        val now = System.currentTimeMillis()
        val due = synchronized(lock) {
            val o = read(prefs)
            o.keys().asSequence().toList().filter { k ->
                val at = o.optJSONObject(k)?.optLong("at") ?: 0L
                if (now - at > KEEP_MS) { forget(prefs, k); return@filter false }
                now - at > 3 * 60_000L && now - (lastTry[k] ?: 0L) > RETRY_EVERY_MS
            }
        }
        for (k in due) {
            val d = debrids.firstOrNull { it.id == k.substringBefore('|') && it.linked } ?: continue
            remove(prefs, d, k.substringAfter('|'))
        }
    }
}
