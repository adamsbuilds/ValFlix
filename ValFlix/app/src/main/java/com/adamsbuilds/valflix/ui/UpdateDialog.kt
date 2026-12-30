package com.adamsbuilds.valflix.ui

import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import com.adamsbuilds.valflix.BuildConfig
import com.adamsbuilds.valflix.graph
import kotlinx.coroutines.launch

/**
 * Release notes that scroll with the remote too: Up from the buttons moves into them (a light
 * outline shows it), Up/Down scroll, and Down at the end goes back to the buttons. "More below"
 * shows while there's more to read.
 */
@Composable
fun ScrollingNotes(notes: String, maxHeight: androidx.compose.ui.unit.Dp) =
    ScrollingNotes(androidx.compose.ui.text.AnnotatedString(notes), maxHeight)

@Composable
fun ScrollingNotes(notes: androidx.compose.ui.text.AnnotatedString, maxHeight: androidx.compose.ui.unit.Dp) {
    val l = LocalLayout.current
    val scroll = rememberScrollState()
    val scope = rememberCoroutineScope()
    var focused by remember { mutableStateOf(false) }
    Box(
        Modifier.fillMaxWidth().heightIn(max = maxHeight)
            .border(2.dp, if (focused) Color.White.copy(alpha = 0.6f) else Color.Transparent, androidx.compose.foundation.shape.RoundedCornerShape(10.dp))
            .onFocusChanged { focused = it.isFocused }
            .onPreviewKeyEvent { e ->
                if (e.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                when (e.key) {
                    Key.DirectionDown -> if (scroll.value < scroll.maxValue) { scope.launch { scroll.animateScrollBy(l.screenH.value * 0.6f) }; true } else false
                    Key.DirectionUp -> if (scroll.value > 0) { scope.launch { scroll.animateScrollBy(-l.screenH.value * 0.6f) }; true } else false
                    else -> false
                }
            }
            .focusable(scroll.maxValue > 0)
            .verticalScroll(scroll)
            .padding(horizontal = 8.dp, vertical = 6.dp),
    ) {
        Text(notes, color = VF.TextDim, fontSize = l.body)
    }
    // The line keeps its space when hidden, so the buttons below don't jump once the end is reached.
    Text(
        "More below ▾", color = if (scroll.value < scroll.maxValue) VF.TextFaint else Color.Transparent,
        fontSize = l.small, modifier = Modifier.padding(start = 8.dp, top = 4.dp),
    )
}

/** Shown once after ValFlix updated itself: what the new version brought. */
@Composable
private fun WhatsNew() {
    val context = LocalContext.current
    val prefs = context.graph.prefs
    val code = prefs.int("update.whatsnew.code", -1)
    var show by remember { mutableStateOf(code == BuildConfig.VERSION_CODE) }
    // Notes for a version that never got installed: drop them once a newer one is running.
    LaunchedEffect(code) { if (code != -1 && BuildConfig.VERSION_CODE > code) prefs.remove("update.whatsnew.code", "update.whatsnew.name", "update.whatsnew.notes") }
    if (!show) return
    val l = LocalLayout.current
    val ok = remember { FocusRequester() }
    fun done() { show = false; prefs.remove("update.whatsnew.code", "update.whatsnew.name", "update.whatsnew.notes") }
    VfDialog({ done() }) {
        Text("Updated to ValFlix ${prefs.str("update.whatsnew.name")}", color = VF.Text, fontSize = l.pageTitle * 0.9f, fontWeight = FontWeight.Bold)
        val notes = prefs.str("update.whatsnew.notes")
        if (notes.isNotBlank()) {
            Spacer(Modifier.height(14.dp))
            ScrollingNotes(notes, if (l.isTv) l.screenH * 0.5f else l.screenH * 0.35f)
        }
        Spacer(Modifier.height(20.dp))
        PillButton("OK", onClick = { done() }, focusRequester = ok, primary = true)
        RequestFocusOnce(ok)
    }
}

/** Checks for a published update once per launch and offers it. */
@Composable
fun UpdatePrompt() {
    val context = LocalContext.current
    val updater = context.graph.updater
    WhatsNew()
    var dismissedCode by remember { mutableStateOf(-1) }
    LaunchedEffect(Unit) { runCatching { updater.check() } }
    // A TV keeps ValFlix running in the background, so look again whenever it comes back to the front.
    val lifecycleOwner = androidx.lifecycle.compose.LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()
    androidx.compose.runtime.DisposableEffect(lifecycleOwner) {
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            if (event == androidx.lifecycle.Lifecycle.Event.ON_RESUME) scope.launch { runCatching { updater.checkIfStale() } }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    val info = updater.available ?: return
    if (info.versionCode == dismissedCode) return
    UpdateDialog(onDismiss = { dismissedCode = info.versionCode })
}

/** Seconds the "ValFlix will close to install" note stays up before installing by itself. */
private const val CLOSE_SECONDS = 8

@Composable
fun UpdateDialog(onDismiss: () -> Unit) {
    val context = LocalContext.current
    val l = LocalLayout.current
    val updater = context.graph.updater
    val info = updater.available ?: return
    val scope = rememberCoroutineScope()
    val updateFocus = remember { FocusRequester() }
    var needsPermission by remember { mutableStateOf(false) }
    var permissionScreenOpened by remember { mutableStateOf(true) }
    // Downloaded, on a device where ValFlix can't reopen itself: say so before Android closes it.
    var closing by remember { mutableStateOf<java.io.File?>(null) }
    var countdown by remember { mutableStateOf(CLOSE_SECONDS) }
    val installFocus = remember { FocusRequester() }

    suspend fun installNow(apk: java.io.File) {
        // Android closes ValFlix to update it: a Trakt renewal under way finishes and is saved first.
        kotlinx.coroutines.withTimeoutOrNull(15_000) {
            context.graph.trakt.awaitRenewal()
            com.adamsbuilds.valflix.accounts.SignIn.awaitAll()
        }
        // Out of the way once Android has the update, so it can't be pressed again meanwhile.
        onDismiss()
        if (android.os.Build.VERSION.SDK_INT >= 31 && updater.reopensByItself(context))
            Toast.makeText(context, "Installing the update. ValFlix will reopen by itself.", Toast.LENGTH_LONG).show()
        updater.install(context, apk, info)
    }

    fun start() {
        if (updater.progress != null) return
        if (!updater.canInstall(context)) {
            needsPermission = true
            permissionScreenOpened = updater.openInstallPermission(context)
            return
        }
        needsPermission = false
        scope.launch {
            val apk = updater.download(context, info)
            when {
                apk == null -> Toast.makeText(context, "Couldn't download the update. Check your connection and try again.", Toast.LENGTH_LONG).show()
                updater.reopensByItself(context) -> installNow(apk)
                else -> { countdown = CLOSE_SECONDS; closing = apk }
            }
        }
    }

    closing?.let { apk ->
        // Counts down, then installs by itself; Install now skips the wait.
        LaunchedEffect(apk) {
            while (countdown > 0) { kotlinx.coroutines.delay(1000); countdown-- }
            installNow(apk)
        }
        VfDialog({}) {
            Text("Update ready", color = VF.Text, fontSize = l.pageTitle * 0.9f, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(12.dp))
            Text(
                "ValFlix will close to install ValFlix ${info.versionName}. Open it again from your home screen once it's done.",
                color = VF.TextDim, fontSize = l.body,
            )
            Spacer(Modifier.height(20.dp))
            PillButton("Install now ($countdown)", onClick = { scope.launch { countdown = 0 } }, focusRequester = installFocus, primary = true)
            RequestFocusOnce(installFocus)
        }
        return
    }

    VfDialog(onDismiss) {
        Text("Update available", color = VF.Text, fontSize = l.pageTitle * 0.9f, fontWeight = FontWeight.Bold)
        Text("ValFlix ${info.versionName}${if (info.beta) " (beta)" else ""}  ·  you have ${com.adamsbuilds.valflix.update.Updater.versionLabel}", color = VF.TextDim, fontSize = l.meta)
        if (info.notes.isNotBlank()) {
            Spacer(Modifier.height(14.dp))
            ScrollingNotes(info.notes, if (l.isTv) l.screenH * 0.5f else l.screenH * 0.35f)
        }
        val p = updater.progress
        if (p != null) {
            Spacer(Modifier.height(16.dp))
            Text("Downloading… ${(p * 100).toInt()}%", color = VF.Text, fontSize = l.meta)
            Spacer(Modifier.height(6.dp))
            Box(Modifier.width(360.dp).height(5.dp).clip(CircleShape).background(Color.White.copy(alpha = 0.25f))) {
                Box(Modifier.fillMaxWidth(p).height(5.dp).background(Color.White))
            }
        }
        if (needsPermission) {
            Spacer(Modifier.height(12.dp))
            Text(
                when {
                    updater.isFireTv(context) ->
                        "Fire TV: go to Settings › My Fire TV › Developer Options › Install unknown apps, turn on ValFlix, " +
                            "then come back and press Update again. It only needs doing once."
                    !permissionScreenOpened ->
                        "This device wouldn't open the setting for ValFlix. In Settings, find \"Install unknown apps\" " +
                            "(under Apps, Security or Developer options), turn it on for ValFlix, then press Update again."
                    else -> "Turn on \"Allow from this source\" for ValFlix, then come back and press Update again. Android only asks once."
                },
                color = VF.Warn, fontSize = l.meta,
            )
        }
        // While it downloads there's only the progress: nothing to press twice.
        if (p == null) {
            Spacer(Modifier.height(20.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                PillButton("Update", onClick = { start() }, focusRequester = updateFocus, primary = true)
                PillButton("Later", onClick = onDismiss)
            }
            RequestFocusOnce(updateFocus)
        }
    }
}

/** Settings › About › Changelog: every official release's notes, newest first. */
@Composable
fun ChangelogDialog(onDismiss: () -> Unit) {
    val context = LocalContext.current
    val l = LocalLayout.current
    val ok = remember { FocusRequester() }
    // The published list, waited for (the copy in the app is only for when it can't be reached), so an
    // older copy never shows first.
    var releases by remember { mutableStateOf<List<com.adamsbuilds.valflix.update.Changelog.Release>?>(null) }
    LaunchedEffect(Unit) { releases = com.adamsbuilds.valflix.update.Changelog.load(context) }
    val installed = com.adamsbuilds.valflix.update.Changelog.installed
    VfDialog(onDismiss) {
        Text("Changelog", color = VF.Text, fontSize = l.pageTitle * 0.9f, fontWeight = FontWeight.Bold)
        Text("What changed in each release  ·  you have ${com.adamsbuilds.valflix.update.Updater.versionLabel}", color = VF.TextDim, fontSize = l.meta)
        Spacer(Modifier.height(14.dp))
        val shown = releases
        if (shown == null) Loading(label = "Loading the changelog…")
        else {
        val text = androidx.compose.ui.text.buildAnnotatedString {
            shown.forEachIndexed { i, r ->
                if (i > 0) append("\n\n")
                withStyle(androidx.compose.ui.text.SpanStyle(color = VF.Text, fontWeight = FontWeight.Bold)) {
                    append("ValFlix ${r.version}")
                }
                val date = com.adamsbuilds.valflix.update.Changelog.prettyDate(r.date)
                if (date.isNotBlank()) append("  ·  $date")
                if (r.version == installed) withStyle(androidx.compose.ui.text.SpanStyle(color = VF.Text)) { append("  ·  your version") }
                r.notes.forEach { append("\n•  $it") }
            }
        }
        // Sized so the title, the notes and Close all fit on screen together.
        ScrollingNotes(text, if (l.isTv) l.screenH * 0.46f else l.screenH * 0.5f)
        }
        Spacer(Modifier.height(14.dp))
        PillButton("Close", onClick = onDismiss, focusRequester = ok, primary = true)
        RequestFocusOnce(ok)
    }
}

/** What ValFlix's free-software licence and credits say, shown in About. */
const val LICENCE_NOTICE =
    "ValFlix © 2026 adamsbuilds. ValFlix is free software: you can share and change it under the " +
        "GNU General Public License, version 3. It comes with no warranty."

/** TMDb's API terms ask for this in the app's About/credits. */
const val TMDB_NOTICE =
    "Film and TV information and images come from TMDb (themoviedb.org). " +
        "This product uses the TMDB API but is not endorsed or certified by TMDB."

/** TVmaze's API licence (CC BY-SA) asks for credit with a link back. */
const val TVMAZE_NOTICE = "Episode air times and some episode pictures come from TVmaze (tvmaze.com), licensed CC BY-SA."

/** Your own servers: whose names they are. */
const val SERVERS_NOTICE = "Works with your own Plex, Jellyfin and Emby servers. Those names belong to their owners. " +
    "ValFlix isn't made, endorsed or certified by any of them."

const val CREDITS =
    "Parts of ValFlix's release-name parsing and debrid handling are adapted from Red Light by The Red Wizard (GPL-3), which builds " +
        "on Fen Light by Tikipeter (GPL-3); its release-name parsing traces back to work by 123Venom. " +
        "Changed for ValFlix, 2026. Thank you to all of them."

/** Settings › About › Licence & credits: the notice, the credits and the full licence text. */
@Composable
fun LicenceDialog(onDismiss: () -> Unit) {
    val context = LocalContext.current
    val l = LocalLayout.current
    val ok = remember { FocusRequester() }
    val licence = remember {
        runCatching { context.assets.open("LICENSE.txt").bufferedReader().use { it.readText() } }.getOrDefault("")
    }
    VfDialog(onDismiss) {
        Text("Licence & credits", color = VF.Text, fontSize = l.pageTitle * 0.9f, fontWeight = FontWeight.Bold)
        Spacer(Modifier.height(10.dp))
        Text(LICENCE_NOTICE, color = VF.TextDim, fontSize = l.meta)
        Spacer(Modifier.height(14.dp))
        val text = androidx.compose.ui.text.buildAnnotatedString {
            withStyle(androidx.compose.ui.text.SpanStyle(color = VF.Text, fontWeight = FontWeight.Bold)) { append("Credits") }
            append("\n$CREDITS")
            append("\n\n")
            withStyle(androidx.compose.ui.text.SpanStyle(color = VF.Text, fontWeight = FontWeight.Bold)) { append("TMDb") }
            append("\n$TMDB_NOTICE")
            append("\n\n")
            withStyle(androidx.compose.ui.text.SpanStyle(color = VF.Text, fontWeight = FontWeight.Bold)) { append("TVmaze") }
            append("\n$TVMAZE_NOTICE")
            append("\n\n")
            withStyle(androidx.compose.ui.text.SpanStyle(color = VF.Text, fontWeight = FontWeight.Bold)) { append("Plex, Jellyfin and Emby") }
            append("\n$SERVERS_NOTICE")
            append("\n\n")
            withStyle(androidx.compose.ui.text.SpanStyle(color = VF.Text, fontWeight = FontWeight.Bold)) { append("GNU General Public License v3") }
            append("\n$licence")
        }
        ScrollingNotes(text, if (l.isTv) l.screenH * 0.42f else l.screenH * 0.45f)
        Spacer(Modifier.height(14.dp))
        PillButton("Close", onClick = onDismiss, focusRequester = ok, primary = true)
        RequestFocusOnce(ok)
    }
}
