package com.adamsbuilds.valflix.debrid

import com.adamsbuilds.valflix.core.AppLog
import com.adamsbuilds.valflix.core.Prefs
import org.json.JSONArray
import org.json.JSONObject

/**
 * Remove finished packs (Settings › Sources): a pack that Add packs to cloud put in a debrid's cloud goes again a day
 * after everything in it has been watched. Packs are noted here as they're added, whether
 * or not it's switched on; anything that isn't noted (yours, or there already) is never touched.
 */
object PackCleaner {
    const val WAIT_MS = 24 * 3_600_000L
    private const val KEY = "cloud.packs_added"
    private val lock = Any()

    /**
     * [before]: the show's episodes already watched when it was added (null: not known). [doneAt]: when it was first
     * found all watched (0: it isn't).
     */
    data class Pack(
        val debrid: String, val hash: String, val itemId: String?, val show: Int, val title: String,
        val addedAt: Long, val before: Set<String>?, val doneAt: Long = 0L,
    )

    fun all(prefs: Prefs): List<Pack> = runCatching {
        val a = JSONArray(prefs.str(KEY).ifBlank { "[]" })
        (0 until a.length()).mapNotNull { a.optJSONObject(it) }.map { o ->
            Pack(
                o.optString("debrid"), o.optString("hash"), o.optString("item").ifBlank { null }, o.optInt("show"), o.optString("title"), o.optLong("added"),
                if (o.has("before")) o.optString("before").split(',').filter { it.isNotBlank() }.toSet() else null, o.optLong("done"),
            )
        }
    }.getOrDefault(emptyList())

    private fun write(prefs: Prefs, list: List<Pack>) = prefs.set(KEY, JSONArray().apply {
        list.takeLast(200).forEach { p ->
            put(JSONObject().put("debrid", p.debrid).put("hash", p.hash).put("item", p.itemId.orEmpty()).put("show", p.show).put("title", p.title)
                .put("added", p.addedAt).put("done", p.doneAt).apply { p.before?.let { put("before", it.joinToString(",")) } })
        }
    }.toString())

    private fun change(prefs: Prefs, f: (List<Pack>) -> List<Pack>) = synchronized(lock) {
        val old = all(prefs)
        val new = f(old)
        if (new != old) write(prefs, new)
    }

    fun added(prefs: Prefs, p: Pack) = change(prefs) { l -> l.filterNot { it.debrid == p.debrid && it.hash == p.hash } + p }

    /** Its id in the cloud, for services that don't list hashes. */
    fun found(prefs: Prefs, debrid: String, hash: String, itemId: String) =
        change(prefs) { l -> l.map { if (it.debrid == debrid && it.hash.equals(hash, true)) it.copy(itemId = itemId) else it } }

    /** It's yours from here on (you added it yourself), or it's gone. */
    fun forget(prefs: Prefs, debrid: String, hash: String?, itemId: String? = null) =
        change(prefs) { l -> l.filterNot { it.debrid == debrid && (it.hash.equals(hash, true) || itemId != null && it.itemId == itemId) } }

    private fun done(prefs: Prefs, p: Pack, at: Long) =
        change(prefs) { l -> l.map { if (it.debrid == p.debrid && it.hash == p.hash) it.copy(doneAt = at) else it } }

    /** An episode as TMDb has it: [out] once its air date has passed. */
    data class Ep(val season: Int, val number: Int, val out: Boolean) { val key get() = "$season:$number" }

    /**
     * Whether a pack is finished with: every episode in it watched. It never gets more, so a season that's still going, or
     * goes on past the pack, doesn't keep it. [holds]: what's in it ("2:5", or "2:*" for a whole season by its name, when
     * its files aren't known: then all of [seasons], TMDb's episodes of it, have to be out and watched); [watched]: the
     * show's watched episodes; [playedAt]: when an episode was last finished on this device. No whenever something isn't
     * sure, like a file with no number. Its last episode has to have been watched since the pack was added, so starting a
     * show over doesn't count as being done with it.
     */
    fun finished(holds: Set<String>, seasons: Map<Int, List<Ep>>, watched: Set<String>, before: Set<String>?, addedAt: Long, playedAt: (String) -> Long): Boolean {
        val inIt = holds.filterNot { it.startsWith("0:") }
        if (inIt.isEmpty()) return false
        val all = HashSet<Pair<Int, Int>>()
        for (h in inIt) {
            val n = h.substringBefore(':').toIntOrNull() ?: return false
            if (h.endsWith(":*")) {
                val eps = seasons[n]?.takeIf { it.isNotEmpty() } ?: return false
                if (eps.any { !it.out }) return false
                eps.forEach { all += n to it.number }
            } else all += n to (h.substringAfter(':', "").toIntOrNull() ?: return false)
        }
        if (all.any { (n, e) -> "$n:$e" !in watched }) return false
        val last = all.maxWith(compareBy({ it.first }, { it.second })).let { (n, e) -> "$n:$e" }
        return playedAt(last) > addedAt || before != null && last !in before
    }

    @Volatile private var checkedAt = 0L

    /**
     * Looks at the packs noted here, at most every 10 minutes while ValFlix is open. [watched]: a show's watched
     * episodes, null while they aren't known. [season]: TMDb's episodes of a season, null when it can't be asked.
     */
    suspend fun check(
        prefs: Prefs, cloud: DebridCloud, watched: suspend (Int) -> Set<String>?, season: suspend (Int, Int) -> List<Ep>?, tell: (String) -> Unit,
    ) {
        val now = System.currentTimeMillis()
        if (!prefs.cloudRemovePacks || !prefs.cloudAddPacks || now - checkedAt < 10 * 60_000L) return
        checkedAt = now
        val packs = all(prefs)
        for ((debrid, list) in packs.groupBy { it.debrid }) {
            val d = cloud.active().firstOrNull { it.id == debrid } ?: continue
            val items = cloud.items(d)
            if (items.isEmpty()) continue
            for (p in list) {
                val item = items.firstOrNull { it.hash != null && it.hash.equals(p.hash, true) } ?: items.firstOrNull { p.itemId != null && it.id == p.itemId }
                if (item == null) {
                    // Removed on the service's own site, say. (A new one can take a while to be listed.)
                    if (now - p.addedAt > WAIT_MS) forget(prefs, debrid, p.hash)
                    continue
                }
                val seen = watched(p.show) ?: continue
                val holds = cloud.episodesIn(item)
                val numbers = holds.mapNotNull { it.substringBefore(':').toIntOrNull() }.filter { it > 0 }.toSet()
                val played = prefs.allProgress().filter { it.key.startsWith("e:${p.show}:") }.associateBy { it.key.removePrefix("e:${p.show}:") }
                val over = finished(
                    holds, numbers.filter { "$it:*" in holds }.associateWith { n -> season(p.show, n).orEmpty() }, seen, p.before, p.addedAt,
                    playedAt = { k -> played[k]?.takeIf { it.durationMs > 0 && it.positionMs >= it.durationMs * 0.9 }?.updated ?: 0L },
                )
                if (!over) { if (p.doneAt > 0) done(prefs, p, 0L); continue }
                if (p.doneAt == 0L) {
                    done(prefs, p, now)
                    AppLog.i("cloud", "${d.name}: finished, goes in a day: ${item.name.take(100)}")
                    continue
                }
                // Something from it was played since (back to a favorite scene): a day from then.
                val since = maxOf(p.doneAt, numbers.flatMap { n -> played.filterKeys { it.startsWith("$n:") }.values }.maxOfOrNull { it.updated } ?: 0L)
                if (now - since < WAIT_MS) continue
                if (cloud.remove(d, listOf(item))) {
                    AppLog.i("cloud", "${d.name}: that pack was finished, so it's been removed")
                    tell("Removed ${p.title}${numbers.singleOrNull()?.let { " season $it" } ?: ""} from your ${d.name} cloud (finished)")
                }
            }
        }
    }
}
