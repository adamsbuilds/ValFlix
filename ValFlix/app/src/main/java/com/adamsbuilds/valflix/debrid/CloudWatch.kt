package com.adamsbuilds.valflix.debrid

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.setValue
import com.adamsbuilds.valflix.core.AppLog
import com.adamsbuilds.valflix.core.Prefs
import com.adamsbuilds.valflix.scrape.ScrapeQuery
import com.adamsbuilds.valflix.scrape.Source
import org.json.JSONArray
import org.json.JSONObject

/**
 * Torrents sent to a debrid cloud before they were cached there, until they finish downloading.
 *
 * Checked while ValFlix is open (every 2 minutes, never while something is playing) and by Android's
 * background check every 15 minutes while it's closed. When one is ready: a window in ValFlix that
 * stays until Play or OK is pressed (held back until playback ends), or a notification when ValFlix
 * isn't open. After a day one that never finished is given up on, and the window says so.
 * Settings › Sources › "Tell me when cloud downloads finish" (on unless turned off).
 */
object CloudWatch {
    /** One torrent waiting on one debrid, and the title it's for. */
    data class Entry(
        val debrid: String, val debridName: String, val hash: String, val release: String,
        val title: String, val tmdbId: Int, val isMovie: Boolean, val season: Int?, val episode: Int?,
        val addedAt: Long, val failed: Boolean = false,
    ) {
        /** "Clayface (2026)", "Trinity S1 E3". */
        val label: String get() = if (season != null && episode != null) "$title S$season E$episode" else title

        fun toJson(): JSONObject = JSONObject().put("debrid", debrid).put("debridName", debridName).put("hash", hash)
            .put("release", release).put("title", title).put("tmdbId", tmdbId).put("isMovie", isMovie)
            .put("season", season ?: JSONObject.NULL).put("episode", episode ?: JSONObject.NULL)
            .put("addedAt", addedAt).put("failed", failed)

        companion object {
            fun of(o: JSONObject) = Entry(
                o.optString("debrid"), o.optString("debridName"), o.optString("hash"), o.optString("release"),
                o.optString("title"), o.optInt("tmdbId"), o.optBoolean("isMovie", true),
                if (o.isNull("season")) null else o.optInt("season"), if (o.isNull("episode")) null else o.optInt("episode"),
                o.optLong("addedAt"), o.optBoolean("failed"),
            )
        }
    }

    private const val WAITING = "cloud.watch.waiting"
    private const val DONE = "cloud.watch.done"
    const val SETTING = "cloud.notify"
    private const val GIVE_UP_MS = 24 * 3_600_000L

    /** Finished (or given up) and not shown yet: the window in ValFlix shows these. */
    val done = mutableStateListOf<Entry>()
    /** Ticks when something starts being waited on (ValFlix then asks once to send notifications). */
    var started by mutableIntStateOf(0)
        private set
    @Volatile private var loaded = false
    private val lock = Any()

    private fun read(prefs: Prefs, key: String): List<Entry> = runCatching {
        val a = JSONArray(prefs.str(key).ifBlank { "[]" })
        (0 until a.length()).mapNotNull { a.optJSONObject(it)?.let(Entry::of) }
    }.getOrDefault(emptyList())

    private fun write(prefs: Prefs, key: String, list: List<Entry>) =
        prefs.set(key, JSONArray().apply { list.forEach { put(it.toJson()) } }.toString())

    /** Loads what's waiting to be shown (on start). */
    fun load(prefs: Prefs) {
        synchronized(lock) {
            if (loaded) return
            loaded = true
            done.clear(); done.addAll(read(prefs, DONE))
        }
    }

    fun waiting(prefs: Prefs): List<Entry> = read(prefs, WAITING)

    /** A torrent was just sent to [d]'s cloud without being cached there: wait for it. */
    fun watch(context: Context, prefs: Prefs, d: DebridService, source: Source, q: ScrapeQuery?) {
        if (!prefs.bool(SETTING, true)) return
        val e = Entry(d.id, d.name, source.hash.lowercase(), source.name.take(140), q?.title?.ifBlank { null } ?: source.name.take(60),
            q?.tmdbId ?: 0, q?.isMovie ?: true, q?.season, q?.episode, System.currentTimeMillis())
        synchronized(lock) {
            val list = read(prefs, WAITING).filterNot { it.debrid == e.debrid && it.hash == e.hash } + e
            write(prefs, WAITING, list)
        }
        AppLog.i("cloud", "${d.name}: waiting for ${e.label} to finish downloading")
        started++
        CloudWatchWorker.schedule(context)
    }

    /**
     * Asks each debrid about the torrents waiting on it. Finished ones (and ones past a day) move to the
     * window's list; returns those, for a notification when ValFlix isn't open.
     */
    suspend fun check(prefs: Prefs, debrids: List<DebridService>, cloud: DebridCloud?): List<Entry> {
        val waiting = waiting(prefs)
        if (waiting.isEmpty()) return emptyList()
        val now = System.currentTimeMillis()
        val finished = mutableListOf<Entry>()
        waiting.groupBy { it.debrid }.forEach { (id, entries) ->
            val d = debrids.firstOrNull { it.id == id && it.linked } ?: run { finished += entries.map { it.copy(failed = true) }; return@forEach }
            val ready = runCatching { d.readyHashes(entries.map { it.hash }) }.getOrNull()
            entries.forEach { e ->
                when {
                    ready != null && e.hash in ready -> finished += e
                    now - e.addedAt > GIVE_UP_MS -> finished += e.copy(failed = true)
                }
            }
            if (ready != null && entries.any { it.hash in ready }) cloud?.changed(d)
        }
        if (finished.isEmpty()) return emptyList()
        synchronized(lock) {
            val keys = finished.map { it.debrid + it.hash }.toSet()
            write(prefs, WAITING, read(prefs, WAITING).filterNot { it.debrid + it.hash in keys })
            val shown = read(prefs, DONE) + finished
            write(prefs, DONE, shown)
            done.clear(); done.addAll(shown)
        }
        finished.forEach { AppLog.i("cloud", "${it.debridName}: ${it.label} " + if (it.failed) "didn't finish downloading, stopped waiting" else "finished downloading") }
        return finished
    }

    /** The window was closed (Play or OK): these have been shown. */
    fun shown(prefs: Prefs) {
        synchronized(lock) {
            done.clear()
            write(prefs, DONE, emptyList())
        }
    }

    /** Turned off in Settings: stop waiting on anything. */
    fun clear(context: Context, prefs: Prefs) {
        synchronized(lock) { write(prefs, WAITING, emptyList()) }
        CloudWatchWorker.cancel(context)
    }
}
