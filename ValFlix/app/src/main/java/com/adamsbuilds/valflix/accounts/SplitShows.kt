package com.adamsbuilds.valflix.accounts

import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap

/**
 * Shows Simkl keeps as one with several seasons while TMDb (so ValFlix) has each season as a show of its own:
 * Monster's season 3 is TMDb's "Monster: The Ed Gein Story", season 1. This turns one's numbers into the other's,
 * both ways. Only [Simkl] uses it; every other show goes through untouched.
 *
 * Known from Simkl's own list of them (a title's ext_ids, learned the first time a show is marked or played), and
 * [builtIn] for the ones Simkl hasn't listed. Where Simkl's list covers a season, it wins.
 */
class SplitShows {
    /**
     * One TMDb season and the Simkl season it is. [episodes]: Simkl's episode numbers to TMDb's, when they aren't
     * the same or only some of the season is meant. [count]: how many episodes it has, 0 when not known.
     */
    data class Part(val tmdb: Int, val simklSeason: Int, val tmdbSeason: Int, val episodes: Map<Int, Int>? = null, val count: Int = 0)

    /**
     * A Simkl show made of [parts]. [main]: the TMDb show the rest of its seasons belong to, with the same numbers
     * (null: a season not in [parts] isn't known on TMDb, so it's left out).
     */
    data class Show(val simkl: Int, val main: Int?, val parts: List<Part>) {
        val tmdbIds: List<Int> get() = (listOfNotNull(main) + parts.map { it.tmdb }).distinct()

        /** Simkl's season and episode as TMDb show, season and episode. */
        fun toTmdb(season: Int, episode: Int): Triple<Int, Int, Int>? {
            val here = parts.filter { it.simklSeason == season }
            here.forEach { p ->
                if (p.episodes == null) return Triple(p.tmdb, p.tmdbSeason, episode)
                p.episodes[episode]?.let { return Triple(p.tmdb, p.tmdbSeason, it) }
            }
            return main?.let { Triple(it, season, episode) }
        }

        /** A TMDb show's season and episode as Simkl's. */
        fun toSimkl(tmdb: Int, season: Int, episode: Int): Pair<Int, Int>? {
            parts.filter { it.tmdb == tmdb && it.tmdbSeason == season }.forEach { p ->
                if (p.episodes == null) return p.simklSeason to episode
                p.episodes.entries.firstOrNull { it.value == episode }?.let { return p.simklSeason to it.key }
            }
            return if (tmdb == main) season to episode else null
        }

        /** How many episodes a TMDb show's season has here (0: not known). */
        fun count(tmdb: Int, season: Int): Int = parts.firstOrNull { it.tmdb == tmdb && it.tmdbSeason == season }?.count ?: 0
    }

    private val learned = ConcurrentHashMap<Int, Show>()

    /**
     * TMDb shows put on the watchlist here. Simkl can only have the whole show on Plan to Watch, so this is what
     * says which of its stories was meant. None of a show's: all of them (it was added on Simkl itself).
     */
    @Volatile var picks: Set<Int> = emptySet()

    fun of(simkl: Int): Show? = learned[simkl] ?: builtIn[simkl]
    fun byTmdb(tmdb: Int): Show? = learned.values.firstOrNull { tmdb in it.tmdbIds } ?: builtInByTmdb[tmdb]

    /**
     * Simkl's own list for a title ("ext_ids" on its record). Returns true when it says something new.
     * Built-in seasons it doesn't cover are kept.
     */
    fun learn(simkl: Int, main: Int?, ext: JSONObject?): Boolean {
        val parts = parse(ext)
        if (parts.isEmpty()) return false
        val own = builtIn[simkl]
        val rest = own?.parts.orEmpty().filter { b -> parts.none { it.simklSeason == b.simklSeason } }
        val show = Show(simkl, if (own != null) null else main, parts + rest)
        return learned.put(simkl, show) != show
    }

    /** What was learned, to keep between runs. */
    fun save(): String = JSONArray().apply {
        learned.values.sortedBy { it.simkl }.forEach { s ->
            put(JSONObject().put("s", s.simkl).put("m", s.main ?: 0).put("p", JSONArray().apply {
                s.parts.forEach { p ->
                    put(JSONObject().put("t", p.tmdb).put("a", p.simklSeason).put("b", p.tmdbSeason).put("n", p.count).also { o ->
                        p.episodes?.let { e -> o.put("e", JSONObject().apply { e.forEach { (k, v) -> put(k.toString(), v) } }) }
                    })
                }
            }))
        }
    }.toString()

    fun load(text: String) {
        val all = runCatching { JSONArray(text) }.getOrNull() ?: return
        for (i in 0 until all.length()) runCatching {
            val o = all.getJSONObject(i)
            val ps = o.getJSONArray("p")
            val parts = (0 until ps.length()).map { n ->
                val p = ps.getJSONObject(n)
                Part(p.getInt("t"), p.getInt("a"), p.getInt("b"), p.optJSONObject("e")?.let { e -> e.keys().asSequence().associate { it.toInt() to e.getInt(it) } }, p.optInt("n"))
            }
            learned[o.getInt("s")] = Show(o.getInt("s"), o.getInt("m").takeIf { it > 0 }, parts)
        }
    }

    /**
     * A library item of one of these shows as TMDb has it: an item for each TMDb show, its episodes under its own
     * numbers. One you haven't started isn't there (finishing Dahmer doesn't put Menendez in Next Episode), unless
     * the whole show is on Plan to Watch (then the ones in [picks]), dropped, or finished with no episodes listed,
     * or you picked it for your watchlist with another one already started. Any other show: itself.
     */
    fun split(item: JSONObject): List<JSONObject> {
        val block = item.optJSONObject("show") ?: return listOf(item)
        val ids = block.optJSONObject("ids") ?: return listOf(item)
        val show = of(simklId(ids) ?: return listOf(item)) ?: return listOf(item)
        val status = item.optString("status")
        // Per TMDb show and season: what's watched (when), and every episode listed.
        val watched = LinkedHashMap<Int, java.util.TreeMap<Int, java.util.TreeMap<Int, String>>>()
        val listed = HashMap<Pair<Int, Int>, java.util.TreeSet<Int>>()
        each(item.optJSONArray("seasons")) { season ->
            val sn = season.optInt("number")
            if (sn > 0) each(season.optJSONArray("episodes")) { ep ->
                val (t, s, e) = show.toTmdb(sn, ep.optInt("number")) ?: return@each
                listed.getOrPut(t to s) { java.util.TreeSet() }.add(e)
                if (ep.has("watched_at") && !ep.isNull("watched_at")) {
                    watched.getOrPut(t) { java.util.TreeMap() }.getOrPut(s) { java.util.TreeMap() }[e] = ep.optString("watched_at")
                }
            }
        }
        val next = parseSxE(item.optString("next_to_watch"))?.let { (s, e) -> show.toTmdb(s, e) }
        val picked = show.tmdbIds.filter { it in picks }
        fun unseen(tmdb: Int): String? = when {
            status == "plantowatch" -> status.takeIf { picked.isEmpty() || tmdb in picked }
            status == "dropped" || (status == "completed" && watched.isEmpty()) -> status
            tmdb in picked -> "plantowatch"
            else -> null
        }
        return show.tmdbIds.mapNotNull { tmdb ->
            val seen = watched[tmdb]
            val waiting = if (seen == null) unseen(tmdb) ?: return@mapNotNull null else ""
            val out = JSONObject()
            item.keys().forEach { k -> if (k !in OWN) out.put(k, item.get(k)) }
            val name = JSONObject()
            block.keys().forEach { k -> if (k != "ids") name.put(k, block.get(k)) }
            // Only these two: the other ids (IMDb, TVDB) are the whole show's.
            out.put("show", name.put("ids", JSONObject().put("simkl", show.simkl).put("tmdb", tmdb)))
            if (seen == null) return@mapNotNull out.put("status", waiting)
            out.put("seasons", JSONArray().apply {
                seen.forEach { (s, eps) ->
                    put(JSONObject().put("number", s).put("episodes", JSONArray().apply {
                        eps.forEach { (e, at) -> put(JSONObject().put("number", e).put("watched_at", at)) }
                    }))
                }
            })
            val (ls, le) = seen.lastKey().let { it to seen.getValue(it).lastKey() }
            out.put("last_watched", sxe(ls, le))
            seen.values.flatMap { it.values }.maxOrNull()?.let { out.put("last_watched_at", it) }
            // The next one: Simkl's when it's in this part, else the one after the last watched here, if there is one.
            val after = next?.takeIf { it.first == tmdb }?.let { it.second to it.third }
                ?: (le + 1).takeIf { it <= show.count(tmdb, ls) || (next != null && listed[tmdb to ls]?.contains(it) == true) }?.let { ls to it }
                // Its next season (Simkl's next is in another part, so there is more that aired).
                ?: listed.keys.filter { next != null && it.first == tmdb && it.second > ls }.minOfOrNull { it.second }?.let { it to listed.getValue(tmdb to it).first() }
            out.put("next_to_watch", after?.let { sxe(it.first, it.second) } ?: JSONObject.NULL)
            out.put("status", when {
                status == "dropped" || status == "hold" -> status
                after != null -> "watching"
                else -> "completed"
            })
        }
    }

    /** A resume point of one of these shows, with TMDb's show and numbers. Null when TMDb doesn't have that episode. */
    fun resume(o: JSONObject): JSONObject? {
        val block = o.optJSONObject("show") ?: return o
        val show = of(simklId(block.optJSONObject("ids") ?: return o) ?: return o) ?: return o
        val ep = o.optJSONObject("episode") ?: return o
        val (t, s, e) = show.toTmdb(ep.optInt("season"), ep.optInt("number")) ?: return null
        val out = JSONObject()
        o.keys().forEach { k -> out.put(k, o.get(k)) }
        val name = JSONObject()
        block.keys().forEach { k -> if (k != "ids") name.put(k, block.get(k)) }
        val episode = JSONObject()
        ep.keys().forEach { k -> episode.put(k, ep.get(k)) }
        return out.put("show", name.put("ids", JSONObject().put("simkl", show.simkl).put("tmdb", t)))
            .put("episode", episode.put("season", s).put("number", e))
    }

    /** A show to send Simkl, named by Simkl's own id alone, with Simkl's numbers. Null when none of [episodes] are in it. */
    fun body(show: Show, tmdb: Int, episodes: Map<Pair<Int, Int>, String?>): JSONObject? {
        val mapped = java.util.TreeMap<Int, java.util.TreeMap<Int, String>>()
        episodes.forEach { (k, at) ->
            show.toSimkl(tmdb, k.first, k.second)?.let { (s, e) -> mapped.getOrPut(s) { java.util.TreeMap() }[e] = at.orEmpty() }
        }
        if (mapped.isEmpty()) return null
        return JSONObject().put("ids", JSONObject().put("simkl", show.simkl)).put("seasons", JSONArray().apply {
            mapped.forEach { (s, eps) ->
                put(JSONObject().put("number", s).put("episodes", JSONArray().apply {
                    eps.forEach { (e, at) -> put(JSONObject().put("number", e).also { if (at.isNotEmpty()) it.put("watched_at", at) }) }
                }))
            }
        })
    }

    companion object {
        private val OWN = setOf("show", "seasons", "last_watched", "last_watched_at", "next_to_watch", "next_to_watch_info", "status")

        /** The ones Simkl's own list doesn't have (checked December 27, 2026: ext_ids null on both). */
        val builtIn: Map<Int, Show> = listOf(
            // Monster: Dahmer, Menendez, Ed Gein, Lizzie Borden
            Show(1446614, null, listOf(Part(113988, 1, 1, count = 10), Part(225634, 2, 1, count = 9), Part(286801, 3, 1, count = 8), Part(299939, 4, 1, count = 8))),
            // The Haunting: Hill House, Bly Manor
            Show(832722, null, listOf(Part(72844, 1, 1, count = 10), Part(109958, 2, 1, count = 9))),
        ).associateBy { it.simkl }

        private val builtInByTmdb: Map<Int, Show> = builtIn.values.flatMap { s -> s.tmdbIds.map { it to s } }.toMap()

        fun simklId(ids: JSONObject): Int? = (ids.optInt("simkl").takeIf { it > 0 } ?: ids.optInt("simkl_id").takeIf { it > 0 })

        private fun sxe(s: Int, e: Int) = "S%02dE%02d".format(java.util.Locale.US, s, e)

        private inline fun each(a: JSONArray?, f: (JSONObject) -> Unit) { if (a != null) for (i in 0 until a.length()) a.optJSONObject(i)?.let(f) }

        /** "seasons": [[9, 11]] or [0] as numbers. */
        private fun numbers(a: JSONArray?): List<Int> = if (a == null) emptyList() else (0 until a.length()).flatMap { i ->
            when (val v = a.opt(i)) {
                is JSONArray -> (v.optInt(0)..v.optInt(1)).toList().takeIf { v.length() == 2 && it.size <= 5000 }.orEmpty()
                is Number -> listOf(v.toInt())
                else -> emptyList()
            }
        }

        /** Simkl's ext_ids.tmdb: which of its seasons (and episodes) are which of another TMDb show's, paired in order. */
        fun parse(ext: JSONObject?): List<Part> {
            val out = mutableListOf<Part>()
            each(ext?.optJSONArray("tmdb")) { o ->
                val tmdb = o.optString("ext_id").toIntOrNull() ?: return@each
                val ours = numbers(o.optJSONArray("seasons"))
                val theirs = numbers(o.optJSONArray("ext_seasons"))
                // Not paired one to one: nothing sure to go by.
                if (ours.isEmpty() || ours.size != theirs.size) return@each
                val eps = if (o.isNull("episodes")) null else {
                    val a = numbers(o.optJSONArray("episodes")); val b = numbers(o.optJSONArray("ext_episodes"))
                    if (a.isEmpty() || a.size != b.size || ours.size != 1) return@each
                    a.zip(b).toMap()
                }
                ours.zip(theirs).forEach { (s, t) -> out += Part(tmdb, s, t, eps) }
            }
            return out
        }
    }
}
