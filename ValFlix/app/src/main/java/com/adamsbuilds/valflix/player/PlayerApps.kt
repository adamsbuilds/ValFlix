package com.adamsbuilds.valflix.player

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import com.adamsbuilds.valflix.core.Prefs

/** A video app on this device. */
data class PlayerApp(val pkg: String, val activity: String, val name: String, val kodi: Boolean = false)

/** Which player plays: ValFlix's own, one of your apps, or a question each time (Settings › Playback › Player). */
sealed interface PlayWith {
    data object ValFlix : PlayWith
    data object Ask : PlayWith
    data class App(val app: PlayerApp) : PlayWith
}

object PlayerApps {
    /** The choices in Settings that aren't an app's package. */
    const val OWN = ""
    const val ASK = "ask"

    private fun video(scheme: String) = Intent(Intent.ACTION_VIEW).setDataAndType(Uri.parse("$scheme://example.com/video.mkv"), "video/x-matroska")

    /** The apps that say they play a video from a link, by name. */
    fun installed(context: Context): List<PlayerApp> {
        val pm = context.packageManager
        val own = context.packageName.substringBefore(".servers")
        return listOf("https", "http").flatMap { s -> runCatching { pm.queryIntentActivities(video(s), PackageManager.MATCH_DEFAULT_ONLY) }.getOrDefault(emptyList()) }
            .mapNotNull { it.activityInfo }.filter { it.exported && !it.packageName.startsWith(own) }
            .distinctBy { it.packageName }
            .map { PlayerApp(it.packageName, it.name, it.applicationInfo.loadLabel(pm).toString(), isKodi(pm, it.packageName)) }
            .sortedBy { it.name.lowercase() }
    }

    /**
     * Kodi, or a build of it under another name: they all keep Kodi's own two screens. Whatever comes before "Splash" and
     * "Main" isn't gone by: a build can have a name of its own and screens still called org.xbmc.kodi's (or the other way round).
     */
    private fun isKodi(pm: PackageManager, pkg: String): Boolean = pkg == "org.xbmc.kodi" || runCatching {
        looksLikeKodi(pm.getPackageInfo(pkg, PackageManager.GET_ACTIVITIES or PackageManager.GET_META_DATA).activities.orEmpty()
            .map { it.name to (it.metaData?.containsKey("android.app.lib_name") == true) })
    }.getOrDefault(false)

    /** An app's screens, each with whether it's one that runs a native library, as Kodi's Main does. */
    fun looksLikeKodi(screens: List<Pair<String, Boolean>>): Boolean =
        screens.any { (name, native) -> native && name.substringAfterLast('.') == "Main" } && screens.any { it.first.substringAfterLast('.') == "Splash" }

    /** What's set. An app that's been removed since goes back to ValFlix; "Another app" from before there was a list asks which. */
    fun chosen(context: Context, prefs: Prefs): PlayWith = when (prefs.playerMode) {
        0 -> PlayWith.ValFlix
        1 -> if (prefs.playerApp.isBlank()) PlayWith.Ask else installed(context).firstOrNull { it.pkg == prefs.playerApp }?.let { PlayWith.App(it) } ?: PlayWith.ValFlix
        else -> PlayWith.Ask
    }

    fun set(prefs: Prefs, choice: String) {
        prefs.playerMode = when (choice) { OWN -> 0; ASK -> 2; else -> 1 }
        if (choice != OWN && choice != ASK) prefs.playerApp = choice
    }

    /**
     * The screen of [app] to open. VLC and MX Player only say where you stopped when their own player screen is opened
     * by name (VLC's and MX Player's own pages on this say so).
     */
    fun screen(context: Context, app: PlayerApp): ComponentName {
        val wanted = when (app.pkg) {
            "org.videolan.vlc" -> "org.videolan.vlc.gui.video.VideoPlayerActivity"
            "com.mxtech.videoplayer.pro" -> "com.mxtech.videoplayer.ActivityScreen"
            "com.mxtech.videoplayer.ad" -> "com.mxtech.videoplayer.ad.ActivityScreen"
            else -> null
        }
        val there = wanted != null && runCatching { context.packageManager.getActivityInfo(ComponentName(app.pkg, wanted), 0).exported }.getOrDefault(false)
        return ComponentName(app.pkg, if (there) wanted!! else app.activity)
    }

    /**
     * [url] made different from the last time, for a server that gives the same link every time ([same]): VLC goes back to
     * its own place in a link it has just played, whatever it's asked. Servers pass over a word they don't know.
     */
    fun fresh(url: String, same: Boolean, now: Long): String = if (!same) url else url + (if ('?' in url) "&" else "?") + "vf=" + now.toString(36)

    /** What the players say when they close, whichever names they use for it. */
    class Said(val pos: Long, val dur: Long, val finished: Boolean)

    fun said(data: Intent?): Said {
        val x = data?.extras
        fun ms(vararg names: String): Long = names.firstNotNullOfOrNull { n -> @Suppress("DEPRECATION") (x?.get(n) as? Number)?.toLong()?.takeIf { it > 0 } } ?: 0L
        return Said(ms("extra_position", "position"), ms("extra_duration", "duration"), x?.getString("end_by") == "playback_completion")
    }
}
