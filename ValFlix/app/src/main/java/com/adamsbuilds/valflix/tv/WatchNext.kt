package com.adamsbuilds.valflix.tv

import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import androidx.tvprovider.media.tv.TvContractCompat
import androidx.tvprovider.media.tv.WatchNextProgram
import com.adamsbuilds.valflix.core.AppLog
import com.adamsbuilds.valflix.core.Prefs
import com.adamsbuilds.valflix.tmdb.MediaType
import com.adamsbuilds.valflix.tmdb.Tmdb
import java.util.concurrent.Executors

/**
 * Keeps ValFlix's titles in the Android TV home screen's "Continue watching" / Watch Next row:
 * things started in ValFlix (with their resume point) and the next episode of a show just
 * finished. Anything removed from that row on the TV stays removed.
 */
object WatchNext {
    private val worker = Executors.newSingleThreadExecutor()

    fun sync(context: Context, prefs: Prefs) {
        if (Build.VERSION.SDK_INT < 26) return
        if (!context.packageManager.hasSystemFeature(PackageManager.FEATURE_LEANBACK)) return
        val app = context.applicationContext
        worker.execute { runCatching { syncNow(app, prefs) }.onFailure { AppLog.w("watchnext", "sync failed: ${it.message}") } }
    }

    /** Remembers the next episode after one was finished, for the Watch Next row. */
    fun setNextUp(prefs: Prefs, showId: Int, season: Int, episode: Int, name: String, still: String?, meta: String) {
        prefs.set("wn.next.$showId", listOf(season, episode, name.replace("|", " "), still.orEmpty(), System.currentTimeMillis(), meta).joinToString("|"))
    }

    @SuppressLint("RestrictedApi")
    private fun syncNow(context: Context, prefs: Prefs) {
        val cr = context.contentResolver
        val removed = prefs.str("wn.removed").split(",").filter { it.isNotBlank() }.toMutableSet()

        // What's there now: note what was removed on the TV, then clear ValFlix's rows.
        cr.query(TvContractCompat.WatchNextPrograms.CONTENT_URI, WatchNextProgram.PROJECTION, null, null, null)?.use { c ->
            while (c.moveToNext()) {
                val p = WatchNextProgram.fromCursor(c)
                if (!p.isBrowsable) p.internalProviderId?.let { removed += it }
                cr.delete(TvContractCompat.buildWatchNextProgramUri(p.id), null, null)
            }
        }

        val programs = mutableListOf<Pair<Long, WatchNextProgram>>()
        // Started and not finished.
        prefs.allProgress().forEach { e ->
            if (e.durationMs <= 0) return@forEach
            val pct = e.positionMs.toDouble() / e.durationMs
            if (pct < 0.02 || pct > 0.92) return@forEach
            val id = "${e.key}@${e.updated / 60_000}"
            if (id in removed) return@forEach
            val meta = e.meta.split("|")
            val type = MediaType.of(meta.getOrNull(0)) ?: return@forEach
            val tmdbId = meta.getOrNull(1)?.toIntOrNull() ?: return@forEach
            val title = meta.getOrNull(2).orEmpty().ifBlank { return@forEach }
            val art = meta.getOrNull(3)?.takeIf { it.isNotBlank() } ?: meta.getOrNull(4)
            val parts = e.key.split(":")
            val b = WatchNextProgram.Builder()
                .setWatchNextType(TvContractCompat.WatchNextPrograms.WATCH_NEXT_TYPE_CONTINUE)
                .setLastEngagementTimeUtcMillis(e.updated)
                .setLastPlaybackPositionMillis(e.positionMs.toInt())
                .setDurationMillis(e.durationMs.toInt())
                .setTitle(title)
                .setIntentUri(Uri.parse(Launch.itemUri(type, tmdbId)))
                .setInternalProviderId(id)
                .setPosterArtAspectRatio(TvContractCompat.PreviewProgramColumns.ASPECT_RATIO_16_9)
            Tmdb.img(art, "w780")?.let { b.setPosterArtUri(Uri.parse(it)) }
            if (parts[0] == "e" && parts.size >= 4) {
                b.setType(TvContractCompat.PreviewProgramColumns.TYPE_TV_EPISODE)
                    .setSeasonNumber(parts[2].toIntOrNull() ?: 0)
                    .setEpisodeNumber(parts[3].toIntOrNull() ?: 0)
            } else b.setType(TvContractCompat.PreviewProgramColumns.TYPE_MOVIE)
            programs += e.updated to b.build()
        }

        // Next episode of a show that was just finished (until it's been started).
        val progressKeys = prefs.allProgress().map { it.key }.toSet()
        prefs.keysWithPrefix("wn.next.").forEach { key ->
            val showId = key.removePrefix("wn.next.").toIntOrNull() ?: return@forEach
            val v = prefs.str(key).split("|", limit = 6)
            if (v.size < 6) return@forEach
            val (s, ep, name, still, time) = v
            val updated = time.toLongOrNull() ?: 0L
            // Old suggestions drop off after a month.
            if (System.currentTimeMillis() - updated > 30L * 24 * 3600_000) { prefs.remove(key); return@forEach }
            if ("e:$showId:$s:$ep" in progressKeys) return@forEach
            val id = "next:$showId:$s:$ep"
            if (id in removed) return@forEach
            val meta = v[5].split("|")
            val b = WatchNextProgram.Builder()
                .setType(TvContractCompat.PreviewProgramColumns.TYPE_TV_EPISODE)
                .setWatchNextType(TvContractCompat.WatchNextPrograms.WATCH_NEXT_TYPE_NEXT)
                .setLastEngagementTimeUtcMillis(updated)
                .setTitle(meta.getOrNull(2).orEmpty().ifBlank { name })
                .setEpisodeTitle(name)
                .setSeasonNumber(s.toIntOrNull() ?: 0)
                .setEpisodeNumber(ep.toIntOrNull() ?: 0)
                .setIntentUri(Uri.parse(Launch.itemUri(MediaType.TV, showId)))
                .setInternalProviderId(id)
                .setPosterArtAspectRatio(TvContractCompat.PreviewProgramColumns.ASPECT_RATIO_16_9)
            Tmdb.img(still.ifBlank { meta.getOrNull(3) }, "w780")?.let { b.setPosterArtUri(Uri.parse(it)) }
            programs += updated to b.build()
        }

        programs.sortedByDescending { it.first }.take(12).forEach { (_, p) ->
            runCatching { cr.insert(TvContractCompat.WatchNextPrograms.CONTENT_URI, p.toContentValues()) }
        }
        prefs.set("wn.removed", removed.toList().takeLast(200).joinToString(","))
        AppLog.i("watchnext", "${programs.size.coerceAtMost(12)} titles on the TV home row")
    }
}
