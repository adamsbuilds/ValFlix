package com.adamsbuilds.valflix.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.adamsbuilds.valflix.accounts.RowEntry
import com.adamsbuilds.valflix.tmdb.MediaItem
import com.adamsbuilds.valflix.tmdb.MediaType
import com.adamsbuilds.valflix.tmdb.Tmdb
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * A row that keeps loading as you scroll: the cards so far, and how to get the next batch.
 * An empty batch means the list has run out. The cards stay with the row while it's cached,
 * so coming back to a page shows what had already loaded.
 */
class RowFeed(initial: List<MediaItem>, private val next: suspend () -> List<MediaItem>) {
    val items = mutableStateListOf<MediaItem>().apply { addAll(initial.distinctBy { it.key() }) }
    var loading by mutableStateOf(false)
        private set
    var ended by mutableStateOf(false)
        private set
    private val seen = HashSet(items.map { it.key() })
    private val lock = Mutex()

    suspend fun loadMore() {
        if (ended || loading) return
        lock.withLock {
            if (ended) return
            loading = true
            try {
                // A batch of only cards the row already has adds nothing, and the row wouldn't ask again
                // (it asks when its length changes), so a few more batches are tried.
                repeat(4) {
                    val more = try { next() } catch (e: CancellationException) { throw e } catch (e: Exception) { emptyList() }
                    if (more.isEmpty()) { ended = true; return@withLock }
                    val fresh = more.filter { seen.add(it.key()) }
                    if (fresh.isNotEmpty()) { items.addAll(fresh); return@withLock }
                }
            } finally {
                loading = false
            }
        }
    }
}

/**
 * Pages through one or more TMDb lists together (a row built from several queries, such as the
 * anime tag plus Japanese animation, for shows and movies), mixed in turn. Each batch asks TMDb for
 * the next page of at most [listsPerStep] of them, taking turns, so a four-list row costs two
 * requests a batch instead of four (its lists overlap a lot anyway). [keep] narrows each batch
 * (anime only, or no anime); when a batch keeps nothing, up to [maxPagesPerStep] more are looked
 * through before the row counts as finished.
 */
class TmdbPager(
    private val tmdb: Tmdb,
    private val paths: List<String>,
    private val keep: (suspend (List<MediaItem>) -> List<MediaItem>)? = null,
    private val maxPagesPerStep: Int = 4,
    private val listsPerStep: Int = 2,
    /** Pages of each list fetched together per round (rows that keep only a small share of each page). */
    private val pagesAtOnce: Int = 1,
) {
    private val nextPage = IntArray(paths.size) { 1 }
    private val lastPage = IntArray(paths.size) { Int.MAX_VALUE }
    // Turn order spreads the lists out (0, 2, 1, 3): with [tag shows, ja shows, tag movies, ja movies],
    // each batch has shows and movies.
    private val order = paths.indices.sortedWith(compareBy({ it % 2 }, { it }))
    private var turn = 0

    suspend fun next(): List<MediaItem> {
        repeat(maxPagesPerStep) {
            val picks = ArrayList<Int>()
            var looked = 0
            while (picks.size < listsPerStep && looked < order.size) {
                val i = order[(turn + looked) % order.size]
                looked++
                if (nextPage[i] <= lastPage[i]) picks += i
            }
            if (picks.isEmpty()) return emptyList()
            turn = (turn + looked) % order.size
            val results = coroutineScope {
                picks.flatMap { i ->
                    val first = nextPage[i]
                    (first until first + pagesAtOnce).filter { it <= lastPage[i] }.map { pg -> async { Triple(i, pg, tmdb.listPage(paths[i], pg)) } }
                }.map { it.await() }
            }
            for (i in picks) nextPage[i] += pagesAtOnce
            for ((i, _, r) in results) {
                // A failed page (0 pages) ends that list rather than retrying it forever.
                lastPage[i] = minOf(lastPage[i], r.second)
            }
            // Each list's pages in order, then the lists interleaved.
            val merged = interleave(picks.map { i -> results.filter { it.first == i }.sortedBy { it.second }.flatMap { it.third.first } })
            val kept = keep?.invoke(merged) ?: merged
            if (kept.isNotEmpty()) return kept
        }
        return emptyList()
    }

    companion object {
        fun interleave(lists: List<List<MediaItem>>): List<MediaItem> {
            val out = ArrayList<MediaItem>()
            val seen = HashSet<String>()
            val longest = lists.maxOfOrNull { it.size } ?: 0
            for (i in 0 until longest) for (l in lists) l.getOrNull(i)?.let { if (seen.add(it.key())) out += it }
            return out
        }
    }
}

/**
 * A row built from TMDb title searches, a year at a time from this year back to [firstYear]: each
 * batch is one year's matches (titles fitting [match]), newest first, leaving out anything dated
 * after today. Years with nothing that fits are skipped (up to [maxYearsPerStep] a batch).
 */
class YearSearchPager(
    private val tmdb: Tmdb,
    private val query: String,
    private val match: Regex?,
    private val firstYear: Int,
    private val label: String,
    private val maxYearsPerStep: Int = 3,
) {
    private var year = java.time.LocalDate.now().year

    suspend fun next(): List<MediaItem> {
        val today = java.time.LocalDate.now().toString()
        repeat(maxYearsPerStep) {
            if (year < firstYear) return emptyList()
            val y = year--
            val found = tmdb.searchMoviesInYear(query, y)
            val kept = found
                .filter { match == null || match.containsMatchIn(it.title) }
                .filter { it.releaseDate.isEmpty() || it.releaseDate <= today }
                .sortedByDescending { it.releaseDate }
            com.adamsbuilds.valflix.core.AppLog.i("rows", "$label: $y · ${found.size} found for \"$query\", ${kept.size} kept")
            if (kept.isNotEmpty()) return kept
        }
        return emptyList()
    }
}

/**
 * Pages through personal-row entries (watchlist, history, a list's titles…), turning them into cards
 * a batch at a time. Starts from what the row loaded; once that runs out, [loadAll] (when given)
 * fetches the whole list from the service, once (for the first batch only if it found nothing, so a
 * row never waits on your whole history just to fill up). [keep] narrows the cards (anime only, or no
 * anime), looking through at most [scanLimit] entries per batch.
 */
class EntryPager(
    initial: List<RowEntry>,
    private val loadAll: (suspend () -> List<RowEntry>)?,
    private val toCards: suspend (List<RowEntry>) -> List<MediaItem>,
    private val keep: (suspend (List<MediaItem>) -> List<MediaItem>)? = null,
) {
    private var source: List<RowEntry> = initial
    private var cursor = 0
    private var full = loadAll == null
    private val seen = HashSet<Pair<MediaType, Int>>()

    /** Where the last batch's time went, for the log. */
    var stats = ""
        private set

    suspend fun next(want: Int = 20, scanLimit: Int = 120, firstBatch: Boolean = false): List<MediaItem> {
        val out = ArrayList<MediaItem>()
        var scanned = 0
        var fullMs = 0L
        var cardsMs = 0L
        var keepMs = 0L
        while (out.size < want && scanned < scanLimit) {
            if (cursor >= source.size) {
                if (full) break
                // The first batch shows what the row loaded; the rest of the list comes as you scroll.
                if (firstBatch && out.isNotEmpty()) break
                full = true
                val t = System.currentTimeMillis()
                val all = try { loadAll?.invoke() } catch (e: CancellationException) { throw e } catch (e: Exception) { null }
                fullMs += System.currentTimeMillis() - t
                if (all == null) break
                source = source.take(cursor) + all.filter { (it.type to it.tmdbId) !in seen }
                if (cursor >= source.size) break
            }
            val end = minOf(cursor + want, source.size)
            val batch = source.subList(cursor, end).filter { seen.add(it.type to it.tmdbId) }
            scanned += end - cursor
            cursor = end
            if (batch.isEmpty()) continue
            val t1 = System.currentTimeMillis()
            val cards = toCards(batch)
            val t2 = System.currentTimeMillis()
            out += keep?.invoke(cards) ?: cards
            cardsMs += t2 - t1
            keepMs += System.currentTimeMillis() - t2
        }
        fun sec(ms: Long) = "%.1f s".format(java.util.Locale.US, ms / 1000.0)
        stats = "titles ${sec(cardsMs)}" + (if (keep != null) " · anime check ${sec(keepMs)}" else "") +
            (if (fullMs > 0) " · whole list ${sec(fullMs)}" else "") + " · ${out.size} cards from $scanned"
        return out
    }
}
