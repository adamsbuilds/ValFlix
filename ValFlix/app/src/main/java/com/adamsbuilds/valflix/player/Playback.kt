package com.adamsbuilds.valflix.player

import android.content.Context
import android.content.Intent
import android.net.Uri
import com.adamsbuilds.valflix.tmdb.MediaType

data class PlayRequest(
    val url: String,
    val title: String,
    val subtitle: String,
    val type: MediaType,
    val tmdbId: Int,
    val season: Int?,
    val episode: Int?,
    /** type|id|title|backdrop|poster, stored with the resume point for Continue Watching */
    val meta: String,
    /** Started by autoplay: the player hands failures back quietly so the next source is tried. */
    val autoplay: Boolean = false,
    /** Play from the start even if there's a resume point. */
    val startOver: Boolean = false,
    /** Resume point from a linked account (percent), used when ValFlix has no exact position. */
    val resumePercent: Float? = null,
    /** Where the last copy got to just now: goes before any other resume point. */
    val resumeMs: Long? = null,
)

/** What happened to the last link handed to the built-in player (read by the sources screen). */
object PlaybackEvents {
    @Volatile var lastStartedUrl: String? = null
    @Volatile var lastFailedUrl: String? = null
}

object Playback {
    fun builtIn(context: Context, req: PlayRequest) {
        val i = Intent(context, PlayerActivity::class.java).apply {
            putExtra("url", req.url)
            putExtra("title", req.title)
            putExtra("subtitle", req.subtitle)
            putExtra("type", req.type.path)
            putExtra("tmdb", req.tmdbId)
            putExtra("season", req.season ?: -1)
            putExtra("episode", req.episode ?: -1)
            putExtra("meta", req.meta)
            putExtra("autoplay", req.autoplay)
            putExtra("startOver", req.startOver)
            req.resumePercent?.let { putExtra("resumePct", it) }
            req.resumeMs?.let { putExtra("resumeMs", it) }
        }
        context.startActivity(i)
    }

    /** Hands the link to VLC, MX Player, Just Player, Kodi, etc. */
    fun external(context: Context, req: PlayRequest) {
        val view = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(Uri.parse(req.url), "video/*")
            putExtra("title", if (req.subtitle.isBlank()) req.title else "${req.title} - ${req.subtitle}")
            putExtra("filename", req.title)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(Intent.createChooser(view, "Play with").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }
}
