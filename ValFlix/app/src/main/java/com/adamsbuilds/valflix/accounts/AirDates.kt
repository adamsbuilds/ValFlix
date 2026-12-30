package com.adamsbuilds.valflix.accounts

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * When episodes came out, and their pictures, for Continue Watching and Next Episode. Both rows need them for every
 * show you're watching (which episodes are out, and in what order), often hundreds of lookups each time ValFlix
 * started. What has aired is kept on the device and looked at again after three to five weeks; what hasn't aired
 * is never kept, so a changed date is noticed. The two rows load side by side: a season both want is asked for once.
 */
class AirDates(
    private val file: File,
    private val fetch: suspend (show: Int, season: Int) -> List<Ep>,
    /** Dates of episodes that are out before their official one, by season and episode. */
    private val sooner: (show: Int) -> Map<Pair<Int, Int>, Ep> = { emptyMap() },
    private val now: () -> Long = System::currentTimeMillis,
    private val today: () -> String = { java.time.LocalDate.now().toString() },
) {
    /** [date] is "2026-12-30", or blank when it isn't known. */
    data class Ep(val number: Int, val date: String, val still: String? = null)

    /** [whole]: every episode, as just read; else only aired ones, from the device. */
    private class Season(val at: Long, val whole: Boolean, val eps: Map<Int, Ep>)

    private val seasons = ConcurrentHashMap<String, Season>()
    private val asking = ConcurrentHashMap<String, Deferred<List<Ep>>>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    /** The first episode asked for of each season: it and the ones after it are what's worth keeping. */
    private val wanted = ConcurrentHashMap<String, Int>()
    @Volatile private var loaded = false
    @Volatile private var changed = false

    /** How many seasons were looked up, for the log. */
    val asked = java.util.concurrent.atomic.AtomicInteger()

    @Synchronized private fun load() {
        if (loaded) return
        runCatching { if (file.exists()) read(file.readText()).forEach { (k, s) -> seasons.putIfAbsent(k, s) } }
        loaded = true
    }

    private fun read(text: String): Map<String, Season> = text.lineSequence().mapNotNull { line ->
        val p = line.split('|')
        if (p.size < 3) return@mapNotNull null
        val at = p[1].toLongOrNull() ?: return@mapNotNull null
        val eps = p.drop(2).mapNotNull { e ->
            val f = e.split('=')
            val n = f.getOrNull(0)?.toIntOrNull()
            val date = f.getOrNull(1).orEmpty()
            if (n == null || date.length != 10) null else n to Ep(n, date, f.getOrNull(2)?.ifBlank { null })
        }.toMap()
        if (eps.isEmpty()) null else p[0] to Season(at, false, eps)
    }.toMap()

    /** The episode, from the device when it has aired, else asked for. Null when TMDb doesn't have it or didn't answer. */
    suspend fun of(show: Int, season: Int, episode: Int): Ep? {
        if (!loaded) withContext(Dispatchers.IO) { load() }
        val key = "$show:$season"
        wanted.merge(key, episode) { a, b -> minOf(a, b) }
        val kept = seasons[key]
        val ep = if (kept != null && good(key, kept, episode)) kept.eps[episode] else ask(key, show, season, episode)
        val out = sooner(show)[season to episode]
        return if (ep != null && out != null && (ep.date.isBlank() || out.date < ep.date)) ep.copy(date = out.date, still = ep.still ?: out.still) else ep
    }

    private fun good(key: String, s: Season, episode: Int): Boolean {
        val age = now() - s.at
        if (age < 0) return false
        if (s.whole && age < HOUR) return true
        val ep = s.eps[episode] ?: return false
        if (ep.date.isBlank() || ep.date > today()) return false
        // No picture yet (usual for one just out): looked at again the next day.
        if (ep.still == null && age >= DAY) return false
        // Not all in the same week, or one start would ask for everything again.
        return age < (21 + Math.floorMod(key.hashCode(), 14)) * DAY
    }

    private suspend fun ask(key: String, show: Int, season: Int, episode: Int): Ep? {
        val job = asking.computeIfAbsent(key) {
            scope.async {
                asked.incrementAndGet()
                val eps = runCatching { fetch(show, season) }.getOrDefault(emptyList())
                if (eps.isNotEmpty()) { seasons[key] = Season(now(), true, eps.associateBy { it.number }); changed = true }
                eps
            }
        }
        job.invokeOnCompletion { asking.remove(key, job) }
        val eps = job.await()
        // No answer: what's kept, however old, is better than leaving the show out.
        return (if (eps.isEmpty()) seasons[key]?.eps?.get(episode)?.takeIf { it.date.isNotBlank() && it.date <= today() } else eps.firstOrNull { it.number == episode })
    }

    /** Writes what's new to the device, without the caller waiting for it. */
    fun save() { if (changed) scope.launch { saveNow() } }

    @Synchronized internal fun saveNow() {
        if (!changed) return
        changed = false
        val day = today()
        val lines = seasons.entries.sortedByDescending { it.value.at }.take(MOST).mapNotNull { (key, s) ->
            val from = wanted[key] ?: 0
            val eps = s.eps.values.filter { it.date.length == 10 && it.date <= day && it.number >= from }.sortedBy { it.number }.take(20)
            if (eps.isEmpty()) null else "$key|${s.at}|" + eps.joinToString("|") { "${it.number}=${it.date}=${it.still.orEmpty()}" }
        }
        runCatching {
            val part = File(file.path + ".part")
            part.writeText(lines.joinToString("\n"))
            if (!part.renameTo(file)) { file.delete(); part.renameTo(file) }
        }
    }

    private companion object {
        const val HOUR = 3_600_000L
        const val DAY = 24 * HOUR
        const val MOST = 1_000
    }
}
