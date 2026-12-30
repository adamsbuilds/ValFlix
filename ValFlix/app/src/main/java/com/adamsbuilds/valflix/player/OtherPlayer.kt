package com.adamsbuilds.valflix.player

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.adamsbuilds.valflix.accounts.WatchEvent
import com.adamsbuilds.valflix.core.AppLog
import com.adamsbuilds.valflix.graph
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Opens a video in another player app and waits behind it. When you come back it saves where you stopped: the players
 * that say so when they close (VLC, MX Player, Just Player, mpv) are asked, and Kodi, which doesn't, is followed while it
 * plays ([KodiFollower]).
 */
class OtherPlayerActivity : Activity() {
    private var kodi = false
    private var left = false
    private var startedAt = 0L
    private lateinit var req: PlayRequest
    private lateinit var name: String

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        req = Playback.read(intent)
        name = intent.getStringExtra("appName").orEmpty()
        kodi = intent.getBooleanExtra("kodi", false)
        startedAt = state?.getLong("startedAt") ?: System.currentTimeMillis()
        // Made again after ValFlix was cleared from memory meanwhile: the answer is on its way.
        if (state != null) { left = true; return }
        open()
    }

    override fun onSaveInstanceState(out: Bundle) { super.onSaveInstanceState(out); out.putLong("startedAt", startedAt) }

    private fun open() {
        val at = WatchReport.startAt(graph, req)
        val app = PlayerApp(intent.getStringExtra("app").orEmpty(), intent.getStringExtra("activity").orEmpty(), name, kodi)
        AppLog.i("player", "opening \"${req.title}\"${if (req.subtitle.isBlank()) "" else " ${req.subtitle}"} in $name (${app.pkg}${if (kodi) ", a Kodi" else ""})" + if (at > 0) " from ${at / 1000} s" else "")
        val view = Intent(Intent.ACTION_VIEW).apply {
            component = PlayerApps.screen(this@OtherPlayerActivity, app)
            setDataAndType(Uri.parse(if (kodi) req.url else PlayerApps.fresh(req.url, graph.servers.sameLinkEachTime(req.url), System.currentTimeMillis())), "video/*")
            putExtra("title", if (req.subtitle.isBlank()) req.title else "${req.title} - ${req.subtitle}")
            putExtra("filename", req.title)
            putExtra("return_result", true)
            // VLC's own example gives it as a long; MX Player and the ones that copy it read an int.
            // From the beginning is said too: left out, some go to a place of their own.
            if (at <= 0) putExtra("from_start", true)
            if (app.pkg == "org.videolan.vlc") { if (at > 0) putExtra("position", at) } else putExtra("position", at.coerceAtLeast(0).toInt())
        }
        try {
            if (kodi) {
                KodiFollower.start(this, req, at, name, kodi = true)
                startActivity(view.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            } else {
                // The others say nothing until they close, but Plex wants to hear from a play while it's on.
                if (graph.servers.checksIn(req.url)) KodiFollower.start(this, req, at, name, kodi = false)
                startActivityForResult(view, 1)
            }
        } catch (e: Exception) {
            AppLog.w("player", "$name couldn't be opened: ${e.javaClass.simpleName}")
            KodiFollower.stop(this)
            Toast.makeText(this, "$name couldn't be opened, so ValFlix is playing it.", Toast.LENGTH_LONG).show()
            Playback.builtIn(this, req)
            finish()
        }
    }

    override fun onStop() { super.onStop(); left = true }

    override fun onResume() {
        super.onResume()
        if (!kodi || !left) return
        KodiFollower.cameBack()
        if (KodiFollower.noAnswer) {
            KodiFollower.noAnswer = false
            Toast.makeText(this, "Kodi didn't answer, so your place wasn't saved. In Kodi, turn on Settings › Services › Control › Allow remote control from applications on this system.", Toast.LENGTH_LONG).show()
        }
        finish()
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION") super.onActivityResult(requestCode, resultCode, data)
        val away = System.currentTimeMillis() - startedAt
        val said = PlayerApps.said(data)
        val known = WatchReport.known(graph, req)
        val length = said.dur.takeIf { it > 0 } ?: WatchReport.length(graph, req)
        // Some give no place once it's played to the end: they say so, or it's been long enough.
        val ended = said.finished || resultCode == RESULT_OK && said.pos <= 0 && length > 0 && away >= (length - WatchReport.startAt(graph, req)) * 0.8
        AppLog.i("player", "$name closed after ${away / 1000} s (result $resultCode): " + if (ended) "played to the end" else if (said.pos > 0) "at ${said.pos / 1000} s of ${length / 1000} s" else "didn't say where it was")
        KodiFollower.cameBack()
        if (graph.servers.checksIn(req.url)) graph.servers.checkIn(req.url, "stopped", if (ended) length else said.pos.takeIf { it > 0 } ?: PlayClock.at(WatchReport.startAt(graph, req), away, length) ?: 0L, length)
        val ignored = !ended && said.pos > 0 && ResumeSpot.ignored(WatchReport.startAt(graph, req), said.pos, away)
        if (ignored) AppLog.i("player", "$name started from the beginning instead, so your place stays at ${known / 1000} s")
        if (length > 0 && (ended || said.pos > 0)) WatchReport.stopped(graph, req, if (ended) length else said.pos, length, known, if (ignored) 0L else away)
        finish()
    }
}

/**
 * Where a video probably is by now, for a Plex server that has to hear from a play while nothing says where it is: by the
 * clock from where it started, so a pause isn't seen. Pure, so it can be tested.
 */
object PlayClock {
    /** Null once it can't still be playing: half an hour (for pauses) past its end, or four hours when its length isn't known. */
    fun at(start: Long, elapsed: Long, length: Long): Long? {
        if (length <= 0) return if (elapsed > 4 * 3_600_000L) null else start + elapsed
        if (start + elapsed > length + 30 * 60_000L) return null
        // Never far enough for the server to count it as watched on a guess.
        return minOf(start + elapsed, maxOf(start, length * 85 / 100))
    }
}

/** Follows a video in Kodi while ValFlix is out of sight, or keeps a Plex server told while another app plays its file. A service, or Android could put ValFlix to sleep meanwhile. */
class KodiFollower : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        try {
            ServiceCompat.startForeground(this, 41, notification(intent?.getStringExtra("appName").orEmpty().ifBlank { "Kodi" }, intent?.getBooleanExtra("kodi", true) != false), if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK else 0)
        } catch (e: Exception) { AppLog.w("player", "following Kodi: ${e.javaClass.simpleName}") }
        if (intent == null) { stopSelf(); return START_NOT_STICKY }
        val req = Playback.read(intent)
        val at = intent.getLongExtra("at", 0L)
        val graph = graph
        if (!intent.getBooleanExtra("kodi", true)) {
            val c = Clock().also { clock = it }
            scope.launch { try { tell(req, at, c) } finally { over(c) } }
            return START_NOT_STICKY
        }
        val known = WatchReport.known(graph, req)
        var last = 0L; var savedAt = 0L; var played = 0L; var told: Boolean? = null
        var checked: Boolean? = null; var checkedAt = 0L
        val follow = KodiWatch(req.url, at) { pos, dur, playing ->
            val now = System.currentTimeMillis()
            if (playing && last > 0) played += (now - last).coerceIn(0, 5_000)
            last = now
            // Your own Plex server hears from ValFlix how it's going, as Kodi was only given a link.
            if (playing != checked || now - checkedAt >= 10_000) { checked = playing; checkedAt = now; graph.servers.checkIn(req.url, if (playing) "playing" else "paused", pos, dur) }
            // Kept as it goes, in case the device is switched off.
            if (now - savedAt >= 10_000) { savedAt = now; WatchReport.save(graph, req, pos, dur, known, played) }
            if (told != playing && (playing || told != null) && req.tmdbId >= 0) {
                told = playing
                scope.launch { runCatching { graph.providers.playing(WatchEvent(req.type, req.tmdbId, req.season, req.episode, pos * 100.0 / dur, pos, dur), playing) } }
            }
        }
        watch = follow
        noAnswer = false
        val since = System.currentTimeMillis()
        scope.launch {
            try {
                follow.run { end ->
                    AppLog.i("player", "Kodi: ${end.name.lowercase().replace('_', ' ')} at ${follow.pos / 1000} s of ${follow.dur / 1000} s, played ${played / 1000} s")
                    noAnswer = end == KodiWatch.End.NO_ANSWER
                    if (follow.dur > 0) graph.servers.checkIn(req.url, "stopped", follow.pos, follow.dur)
                    if (follow.dur > 0) WatchReport.stopped(graph, req, follow.pos, follow.dur, known, played)
                }
                // Kodi can't be heard, but it may well be playing: Plex is told by the clock instead.
                if (noAnswer && !follow.cameBack && graph.servers.checksIn(req.url)) {
                    val c = Clock().also { clock = it }
                    try { tell(req, at, c, since)?.let { (pos, dur) -> graph.servers.checkIn(req.url, "stopped", pos, dur) } } finally { if (clock === c) clock = null }
                }
            } catch (e: Exception) {
                AppLog.w("player", "following Kodi stopped: ${e.javaClass.simpleName}")
            } finally {
                if (watch === follow) { watch = null; if (clock == null) stopSelf() }
            }
        }
        return START_NOT_STICKY
    }

    private class Clock { @Volatile var back = false }
    private fun over(c: Clock) { if (clock === c) { clock = null; if (watch == null) stopSelf() } }

    /** A check-in every ten seconds until you're back, or it can't still be playing. The last place told, and the length. */
    private suspend fun tell(req: PlayRequest, at: Long, c: Clock, since: Long = System.currentTimeMillis()): Pair<Long, Long>? {
        val length = WatchReport.length(graph, req)
        AppLog.i("player", "Plex is told by the clock how this goes, from ${at / 1000} s of ${length / 1000} s")
        var last: Pair<Long, Long>? = null
        var next = 0L
        while (!c.back) {
            val now = System.currentTimeMillis()
            if (now >= next) {
                next = now + 10_000
                val pos = PlayClock.at(at, now - since, length)
                if (pos == null) { AppLog.i("player", "it should be over by now, so Plex isn't told any more"); break }
                graph.servers.checkIn(req.url, "playing", pos, length)
                last = pos to length
            }
            kotlinx.coroutines.delay(500)
        }
        return last
    }

    private fun notification(name: String, followed: Boolean): Notification {
        if (Build.VERSION.SDK_INT >= 26) getSystemService(NotificationManager::class.java)
            .createNotificationChannel(NotificationChannel(CHANNEL, "Playing in another app", NotificationManager.IMPORTANCE_LOW))
        return NotificationCompat.Builder(this, CHANNEL).setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle("Playing in $name").setContentText(if (followed) "ValFlix is keeping your place" else "ValFlix is keeping your server up to date").setOngoing(true).build()
    }

    override fun onDestroy() { super.onDestroy(); if (watch == null && clock == null) scope.cancel() }

    companion object {
        private const val CHANNEL = "other_player"
        @Volatile private var watch: KodiWatch? = null
        @Volatile private var clock: Clock? = null
        /** Kodi's remote control didn't answer last time. */
        @Volatile var noAnswer = false

        fun start(context: Context, req: PlayRequest, at: Long, name: String, kodi: Boolean) {
            cameBack()
            val i = Playback.write(Intent(context, KodiFollower::class.java), req).putExtra("at", at).putExtra("kodi", kodi).putExtra("appName", name)
            if (Build.VERSION.SDK_INT >= 26) context.startForegroundService(i) else context.startService(i)
        }

        fun cameBack() { watch?.cameBack = true; clock?.back = true }
        fun stop(context: Context) { cameBack(); context.stopService(Intent(context, KodiFollower::class.java)) }
    }
}
