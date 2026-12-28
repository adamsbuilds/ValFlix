package com.adamsbuilds.valflix.ui

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.adamsbuilds.valflix.debrid.CloudWatch
import com.adamsbuilds.valflix.graph
import com.adamsbuilds.valflix.tmdb.MediaType
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Cloud downloads in ValFlix (see [CloudWatch]): while ValFlix is on screen it checks every 2 minutes
 * (the player is a screen of its own, so nothing is checked during playback), and when one is ready a
 * window says so and stays until Play or OK is pressed. Also asks once for permission to send
 * notifications (Android 13 and later), the first time something starts downloading.
 */
@Composable
fun CloudDownloadsHost() {
    val context = LocalContext.current
    val graph = context.graph
    val prefs = graph.prefs
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(Unit) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            while (true) {
                if (CloudWatch.waiting(prefs).isNotEmpty()) runCatching { CloudWatch.check(prefs, graph.debrids, graph.sources.cloud) }
                delay(2 * 60_000L)
            }
        }
    }

    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { }
    LaunchedEffect(CloudWatch.started) {
        if (CloudWatch.started == 0 || Build.VERSION.SDK_INT < 33 || prefs.bool("cloud.notify.asked")) return@LaunchedEffect
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) return@LaunchedEffect
        prefs.set("cloud.notify.asked", true)
        runCatching { ask.launch(Manifest.permission.POST_NOTIFICATIONS) }
    }

    // Before the window's early return: Play closes the window and then opens the title, which must not
    // be stopped by the window going away (Play did nothing at first).
    val nav = LocalNav.current
    val scope = rememberCoroutineScope()
    // A cloud's cards changed (a download finished, something was added or removed): the cloud rows reload.
    val cloudRows = graph.sources.cloud.rows
    LaunchedEffect(cloudRows) { if (cloudRows > 0) Rows.reload() }
    // The same for your own servers' libraries.
    val serverRows = graph.servers.rows
    LaunchedEffect(serverRows) { if (serverRows > 0) Rows.reload() }
    val done = CloudWatch.done.toList()
    // The window takes over: a long-press menu that was open closes.
    LaunchedEffect(done.isNotEmpty()) { if (done.isNotEmpty()) CardMenu.close() }
    if (done.isEmpty()) return
    val okFocus = remember { FocusRequester() }
    fun close() = CloudWatch.shown(prefs)

    /** Play: the title's sources (the cloud file comes first), for a movie or its episode. */
    fun play(e: CloudWatch.Entry) {
        close()
        if (e.tmdbId <= 0) return
        com.adamsbuilds.valflix.core.AppLog.i("cloud", "ready window: Play ${e.label}")
        scope.launch {
            val type = if (e.isMovie) MediaType.MOVIE else MediaType.TV
            val d = runCatching { graph.tmdb.details(type, e.tmdbId) }.getOrNull() ?: return@launch
            val ep = if (!e.isMovie && e.season != null && e.episode != null)
                runCatching { graph.tmdb.season(e.tmdbId, e.season).firstOrNull { it.number == e.episode } }.getOrNull() else null
            if (!e.isMovie && ep == null) { nav.push(Screen.Detail(type, e.tmdbId)); return@launch }
            // Straight to the player with the cloud copy. A fresh Sources page even when this title's is open
            // underneath (pushing the same page did nothing, so Play seemed dead), swapped in for it.
            val s = Screen.Sources(d, ep, autoStart = true, playCloud = e.debrid)
            val open = nav.top as? Screen.Sources
            if (open != null && open.details.item.id == e.tmdbId) nav.replace(s) else nav.push(s)
        }
    }

    val ready = done.filter { !it.failed }
    VfDialog(onDismiss = { close() }, maxWidth = 560.dp) {
        Text(
            if (ready.isNotEmpty()) "Ready to play" else "Cloud download",
            color = VF.Text, fontSize = 22.sp, fontWeight = FontWeight.Bold,
        )
        Spacer(Modifier.height(10.dp))
        val shownNow = done.take(6)
        // Focus starts on the first Play (or on OK when nothing can be played).
        val firstPlay = shownNow.indexOfFirst { !it.failed && it.tmdbId > 0 }
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            shownNow.forEachIndexed { i, e ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(e.label, color = VF.Text, fontSize = 17.sp, fontWeight = FontWeight.SemiBold, maxLines = 2)
                        Text(
                            if (e.failed) "Didn't finish downloading in your ${e.debridName} cloud within a day" else "Finished downloading in your ${e.debridName} cloud",
                            color = VF.TextDim, fontSize = 14.sp,
                        )
                    }
                    if (!e.failed && e.tmdbId > 0) {
                        Spacer(Modifier.width(12.dp))
                        PillButton("Play", onClick = { play(e) }, focusRequester = if (i == firstPlay) okFocus else null, primary = true)
                    }
                }
            }
            if (done.size > 6) Text("and ${done.size - 6} more", color = VF.TextDim, fontSize = 14.sp)
        }
        Spacer(Modifier.height(16.dp))
        PillButton("OK", onClick = { close() }, focusRequester = if (firstPlay >= 0) null else okFocus)
        RequestFocusOnce(okFocus)
    }
}
