package com.adamsbuilds.valflix.player

import android.content.Context
import android.content.Intent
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
    /** The link Autoplay passed over ([com.adamsbuilds.valflix.scrape.PassOver]): it works, but another copy comes first. */
    @Volatile var passedUrl: String? = null
}

object Playback {
    /** [req] as extras of [i], and back ([read]). */
    fun write(i: Intent, req: PlayRequest): Intent = i.apply {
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

    fun read(i: Intent): PlayRequest = PlayRequest(
        i.getStringExtra("url").orEmpty(), i.getStringExtra("title").orEmpty(), i.getStringExtra("subtitle").orEmpty(),
        MediaType.of(i.getStringExtra("type")) ?: MediaType.MOVIE, i.getIntExtra("tmdb", 0),
        i.getIntExtra("season", -1).takeIf { it >= 0 }, i.getIntExtra("episode", -1).takeIf { it >= 0 }, i.getStringExtra("meta").orEmpty(),
        i.getBooleanExtra("autoplay", false), i.getBooleanExtra("startOver", false),
        i.getFloatExtra("resumePct", -1f).takeIf { it >= 0 }, i.getLongExtra("resumeMs", -1L).takeIf { it >= 0 },
    )

    fun builtIn(context: Context, req: PlayRequest) = context.startActivity(write(Intent(context, PlayerActivity::class.java), req))

    /** Hands the link to another player app, and saves where it got to ([OtherPlayerActivity]). */
    fun other(context: Context, req: PlayRequest, app: PlayerApp) = context.startActivity(
        write(Intent(context, OtherPlayerActivity::class.java), req)
            .putExtra("app", app.pkg).putExtra("activity", app.activity).putExtra("appName", app.name).putExtra("kodi", app.kodi)
    )
}
