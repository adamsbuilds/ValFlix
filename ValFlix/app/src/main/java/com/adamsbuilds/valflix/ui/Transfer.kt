package com.adamsbuilds.valflix.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.adamsbuilds.valflix.graph
import com.adamsbuilds.valflix.accounts.DeviceLinkable
import com.adamsbuilds.valflix.accounts.KeyLinkable
import com.adamsbuilds.valflix.accounts.Linkable
import com.adamsbuilds.valflix.core.AppLog
import com.adamsbuilds.valflix.core.Relay
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

/**
 * "Paste from phone": a QR code opens a page on the phone; what's pasted there arrives here,
 * encrypted on the phone with a key only this QR code carries.
 */
@Composable
fun PhonePasteDialog(onText: (String) -> Unit, onDismiss: () -> Unit) {
    var paste by remember { mutableStateOf<Relay.Paste?>(null) }
    var message by remember { mutableStateOf<String?>(null) }
    var attempt by remember { mutableIntStateOf(0) }
    val cancel = remember { FocusRequester() }
    LaunchedEffect(attempt) {
        paste = null
        message = null
        val started = Relay.startPaste()
        val p = started.getOrElse { message = it.message; return@LaunchedEffect }
        paste = p
        when (val w = Relay.waitFor(p.session)) {
            is Relay.Wait.Got -> {
                val text = p.open(w.payload)
                if (text.isNullOrBlank()) message = "That couldn't be read. Scan the code again."
                else { AppLog.i("relay", "pasted from phone (${text.length} characters)"); onText(text); onDismiss() }
            }
            is Relay.Wait.Expired -> { paste = null; message = "The code ran out. Press Try again for a new one." }
            is Relay.Wait.Failed -> { paste = null; message = w.message }
        }
    }
    VfDialog(onDismiss) {
        Text("Paste from phone", color = VF.Text, fontSize = 24.sp, fontWeight = FontWeight.Bold)
        Spacer(Modifier.height(10.dp))
        val p = paste
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (p != null) {
                QrImage(p.url, 190.dp)
                Spacer(Modifier.width(22.dp))
            }
            Column(Modifier.weight(1f)) {
                Text(
                    when {
                        p != null -> "Scan this with your phone's camera. On the page that opens, paste or type it and press Send. It appears here in a moment."
                        message != null -> message!!
                        else -> "Getting a code…"
                    },
                    color = if (p == null && message != null) VF.Warn else VF.TextDim, fontSize = 16.sp,
                )
                if (p != null) {
                    Spacer(Modifier.height(10.dp))
                    Text("Encrypted on your phone before it's sent. The code works once, for 10 minutes.", color = VF.TextFaint, fontSize = 13.sp)
                }
            }
        }
        Spacer(Modifier.height(20.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            if (p == null && message != null) PillButton("Try again", onClick = { attempt++ }, primary = true)
            PillButton("Cancel", onClick = onDismiss, focusRequester = cancel)
        }
        RequestFocusOnce(cancel)
    }
}

/** Sign-ins a new device has to make itself: they renew themselves, so only one device can hold each. */
private fun mustRelink(graph: com.adamsbuilds.valflix.AppGraph, t: Linkable): Boolean =
    t.linked && when (t.id) {
        "trakt", "simkl", "punchplay", "wetrakr", "rd" -> true
        // MDBList linked with a personal API key comes across; a code sign-in doesn't.
        "mdblist" -> graph.prefs.str("mdblist.key").isBlank()
        else -> false
    }

/** The old device: send this device's settings to a new one, by the code it shows. */
@Composable
fun SendSettingsDialog(onDismiss: () -> Unit) {
    val graph = LocalContext.current.graph
    var sender by remember { mutableStateOf<Relay.Sender?>(null) }
    var state by remember { mutableStateOf("code") }
    var message by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    when (state) {
        "code" -> InputDialog(
            title = "Send settings to another device",
            help = "On the new device, open Settings › Transfer › Receive settings, and enter the 6-digit code it shows.",
            submitLabel = "Next",
            busyLabel = "Finding it…",
            placeholder = "6-digit code",
            numeric = true,
            onDismiss = { if (state == "code") onDismiss() },
            onSubmit = { code ->
                Relay.findReceiver(code).fold(
                    onSuccess = { sender = it; state = "confirm"; null },
                    onFailure = { it.message ?: "That code didn't work." },
                )
            },
        )
        else -> {
            val s = sender ?: return
            val focus = remember { FocusRequester() }
            VfDialog(onDismiss) {
                // The new device can only work out the words once the settings reach it (they're sealed with
                // this device's key), so the words stay up here after sending, to compare with it there.
                Text(if (state == "sent") "Sent ✓ Now check the words" else "Ready to send", color = VF.Text, fontSize = 24.sp, fontWeight = FontWeight.Bold)
                Spacer(Modifier.height(12.dp))
                Text(
                    if (state == "sent") "The new device now shows three words. If they're these same three, press \"They match: apply\" there:"
                    else "Press Send. The new device will then show three words: they should be these same three. You'll confirm them there before anything changes.",
                    color = VF.TextDim, fontSize = 16.sp,
                )
                Spacer(Modifier.height(14.dp))
                Text(s.words, color = VF.Text, fontSize = 30.sp, fontWeight = FontWeight.Bold)
                Spacer(Modifier.height(14.dp))
                if (state != "sent") {
                    val relink = (graph.metaAccounts + graph.debrids).filter { mustRelink(graph, it) }.map { it.name }
                    Text(
                        "Sends your settings, add-ons, indexers, rows, keys and resume points. " +
                            (if (relink.isEmpty()) "" else "${relink.joinToString(", ")} can't be copied (each device needs its own sign-in): the new device will ask you to link them."),
                        color = VF.TextFaint, fontSize = 14.sp,
                    )
                } else {
                    Text("Different words? Press Cancel on the new device: nothing is applied there without your OK.", color = VF.TextFaint, fontSize = 14.sp)
                }
                message?.let { Spacer(Modifier.height(8.dp)); Text(it, color = VF.Warn, fontSize = 14.sp) }
                Spacer(Modifier.height(20.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                    if (state == "confirm") PillButton("Send", onClick = {
                        state = "sending"
                        scope.launch {
                            val relink = JSONArray((graph.metaAccounts + graph.debrids).filter { mustRelink(graph, it) }.map { it.id })
                            val payload = JSONObject().put("v", 1).put("settings", graph.prefs.exportForTransfer()).put("relink", relink)
                            val err = s.send(payload)
                            if (err == null) { AppLog.i("relay", "settings sent"); state = "sent" } else { message = err; state = "confirm" }
                        }
                    }, primary = true, focusRequester = focus)
                    if (state == "sending") PillButton("Sending…", onClick = {})
                    PillButton(if (state == "sent") "Done" else "Cancel", onClick = onDismiss, focusRequester = if (state == "sent") focus else null)
                }
                RequestFocusOnce(focus, state)
            }
        }
    }
}

/** The new device: shows a code, waits for settings, and applies them once the words match. */
@Composable
fun ReceiveSettingsDialog(onDismiss: () -> Unit) {
    val context = LocalContext.current
    val graph = context.graph
    var receiver by remember { mutableStateOf<Relay.Receiver?>(null) }
    var got by remember { mutableStateOf<Pair<JSONObject, String>?>(null) }
    var message by remember { mutableStateOf<String?>(null) }
    var attempt by remember { mutableIntStateOf(0) }
    val focus = remember { FocusRequester() }
    LaunchedEffect(attempt) {
        receiver = null; got = null; message = null
        val r = Relay.startReceiving().getOrElse { message = it.message; return@LaunchedEffect }
        receiver = r
        when (val w = Relay.waitFor(r.session)) {
            is Relay.Wait.Got -> got = r.open(w.payload) ?: run { message = "Those settings couldn't be opened. Try again."; null }
            is Relay.Wait.Expired -> { receiver = null; message = "The code ran out. Press Try again for a new one." }
            is Relay.Wait.Failed -> { receiver = null; message = w.message }
        }
    }
    VfDialog(onDismiss) {
        val r = receiver
        val g = got
        Text(if (g != null) "Check the words match" else "Receive settings", color = VF.Text, fontSize = 24.sp, fontWeight = FontWeight.Bold)
        Spacer(Modifier.height(12.dp))
        when {
            g != null -> {
                Text("The other device is showing three words. Apply these settings only if they're the same:", color = VF.TextDim, fontSize = 16.sp)
                Spacer(Modifier.height(14.dp))
                Text(g.second, color = VF.Text, fontSize = 30.sp, fontWeight = FontWeight.Bold)
                Spacer(Modifier.height(14.dp))
                Text("This device's settings are replaced by the other device's. ValFlix restarts to finish.", color = VF.TextFaint, fontSize = 14.sp)
            }
            r != null -> {
                Text("On your other device, open Settings › Transfer › Send settings, and enter:", color = VF.TextDim, fontSize = 16.sp)
                Spacer(Modifier.height(14.dp))
                Text(r.code.chunked(3).joinToString(" "), color = VF.Text, fontSize = 44.sp, fontWeight = FontWeight.Bold)
                Spacer(Modifier.height(10.dp))
                Text("Waiting… The code works for 10 minutes. Everything is encrypted so only this device can open it.", color = VF.TextFaint, fontSize = 13.sp)
            }
            message != null -> Text(message!!, color = VF.Warn, fontSize = 16.sp)
            else -> Text("Getting a code…", color = VF.TextDim, fontSize = 16.sp)
        }
        Spacer(Modifier.height(20.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            if (g != null) PillButton("They match: apply", onClick = {
                val settings = g.first.optJSONObject("settings") ?: JSONObject()
                graph.prefs.importFromTransfer(settings)
                val relink = g.first.optJSONArray("relink")?.let { a -> (0 until a.length()).map { a.optString(it) } }.orEmpty()
                    .filter { id -> (graph.metaAccounts + graph.debrids).any { it.id == id && !it.linked } }
                graph.prefs.setNow(mapOf("transfer.relink" to relink.joinToString(",")))
                AppLog.i("relay", "settings received and applied; to link again: ${relink.ifEmpty { listOf("none") }.joinToString()}")
                restartApp(context)
            }, primary = true, focusRequester = focus)
            if (g == null && r == null && message != null) PillButton("Try again", onClick = { attempt++ }, primary = true, focusRequester = focus)
            PillButton("Cancel", onClick = onDismiss, focusRequester = if (g == null && message == null) focus else null)
        }
        RequestFocusOnce(focus, Triple(g != null, r != null, message))
    }
}

/** Starts ValFlix over, so every part reads the settings that just arrived. */
private fun restartApp(context: android.content.Context) {
    val launch = context.packageManager.getLaunchIntentForPackage(context.packageName) ?: return
    context.startActivity(android.content.Intent.makeRestartActivityTask(launch.component))
    Runtime.getRuntime().exit(0)
}

/**
 * After settings arrived from another device: the sign-ins that couldn't come across, each linked
 * here with its QR code. Shown on Home until they're all linked or the user is done.
 */
@Composable
fun RelinkAfterTransfer() {
    val graph = LocalContext.current.graph
    val prefs = graph.prefs
    val pending = prefs.str("transfer.relink").split(",").filter { it.isNotBlank() }
    if (pending.isEmpty()) return
    val all = graph.metaAccounts + graph.debrids
    val services = pending.mapNotNull { id -> all.firstOrNull { it.id == id } }
    var linking by remember { mutableStateOf<Linkable?>(null) }
    val done = { prefs.setNow(mapOf("transfer.relink" to null)) }
    val left = services.filter { !it.linked }
    if (left.isEmpty()) { LaunchedEffect(Unit) { done() }; return }
    val focus = remember { FocusRequester() }

    linking?.let { t ->
        if (t is DeviceLinkable && t.codeLinking) {
            LinkDialog(serviceName = t.name, start = { t.startDeviceLink() }, missingSetupHint = null,
                onLinked = { UiCache.clear() }, onDismiss = { linking = null })
        } else if (t is KeyLinkable) {
            InputDialog(
                title = "Link ${t.name}",
                help = "Paste your ${t.name} API key. You'll find it at ${t.keyUrl.removePrefix("https://")}",
                onDismiss = { linking = null },
                onSubmit = { key -> if (key.isBlank()) "Enter a key first." else t.linkWithKey(key).also { if (it == null) UiCache.clear() } },
            )
        }
        return
    }

    VfDialog(onDismiss = done) {
        Text("Link your accounts", color = VF.Text, fontSize = 24.sp, fontWeight = FontWeight.Bold)
        Spacer(Modifier.height(10.dp))
        Text(
            "Your settings arrived. These sign-ins can't be copied between devices (each device needs its own), so link them here: select one and scan its QR code.",
            color = VF.TextDim, fontSize = 16.sp,
        )
        Spacer(Modifier.height(18.dp))
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            left.forEachIndexed { i, t ->
                PillButton("Link ${t.name}", onClick = { linking = t }, primary = true, focusRequester = if (i == 0) focus else null)
            }
            PillButton("Later (Settings › Accounts)", onClick = done)
        }
        RequestFocusOnce(focus, left.size)
    }
}
