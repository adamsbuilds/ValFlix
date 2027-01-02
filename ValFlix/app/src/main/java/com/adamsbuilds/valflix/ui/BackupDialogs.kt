package com.adamsbuilds.valflix.ui

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.adamsbuilds.valflix.BuildConfig
import com.adamsbuilds.valflix.core.AppLog
import com.adamsbuilds.valflix.core.Backup
import com.adamsbuilds.valflix.graph
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/** Settings › About › Save a backup: asks for a password, then writes the file ([Backup]). */
@Composable
fun SaveBackupDialog(onDismiss: () -> Unit) {
    val context = LocalContext.current
    val graph = context.graph
    var saved by remember { mutableStateOf<String?>(null) }
    var allowed by remember { mutableStateOf(!Backup.needsPermission || context.checkSelfPermission(WRITE) == GRANTED) }
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        allowed = ok
        if (!ok) { Toast.makeText(context, "ValFlix needs storage access to save a backup.", Toast.LENGTH_LONG).show(); onDismiss() }
    }
    if (!allowed) { LaunchedEffect(Unit) { ask.launch(WRITE) }; return }
    val name = saved
    if (name == null) InputDialog(
        title = "Save a backup",
        help = "Choose a password for it. The file has your sign-ins and keys in it, so it's locked, and it can't be opened without the password. Write it down.",
        submitLabel = "Save backup",
        busyLabel = "Saving…",
        placeholder = "Password (${Backup.SHORTEST} characters or more)",
        onDismiss = { if (saved == null) onDismiss() },
        onSubmit = { password ->
            if (password.length < Backup.SHORTEST) "Use at least ${Backup.SHORTEST} characters."
            else withContext(Dispatchers.IO) {
                runCatching {
                    val relink = JSONArray((graph.metaAccounts + graph.debrids).filter { mustRelink(graph, it) }.map { it.id })
                    val content = JSONObject().put("v", 1).put("app", BuildConfig.VERSION_NAME).put("device", Backup.device(context))
                        .put("settings", graph.prefs.exportForBackup()).put("relink", relink)
                    Backup.write(Backup.lock(content, password))
                }.fold(
                    onSuccess = { f -> AppLog.i("backup", "saved (${f.length() / 1024} KB)"); saved = f.name; null },
                    onFailure = { AppLog.w("backup", "couldn't be saved: ${it.javaClass.simpleName} ${it.message.orEmpty().take(120)}"); "The backup couldn't be saved on this device." },
                )
            }
        },
    )
    else VfDialog(onDismiss) {
        val focus = remember { FocusRequester() }
        Text("Backup saved", color = VF.Text, fontSize = 24.sp, fontWeight = FontWeight.Bold)
        Spacer(Modifier.height(10.dp))
        Text(name, color = VF.Text, fontSize = 16.sp)
        Spacer(Modifier.height(6.dp))
        Text("It's in ${Backup.WHERE} on this device, and stays there if ValFlix is uninstalled. A factory reset erases it, so copy it somewhere else before one.", color = VF.TextDim, fontSize = 16.sp)
        Spacer(Modifier.height(20.dp))
        PillButton("Done", onClick = onDismiss, primary = true, focusRequester = focus)
        RequestFocusOnce(focus)
    }
}

private const val WRITE = android.Manifest.permission.WRITE_EXTERNAL_STORAGE
private const val GRANTED = android.content.pm.PackageManager.PERMISSION_GRANTED

/** An app that really opens it: Android TV has stand-ins that only say "no app can do this". */
private fun opens(context: android.content.Context, i: Intent): Boolean =
    i.resolveActivity(context.packageManager)?.packageName?.let { !it.contains("stub", true) } == true

/** Settings › About › Restore a backup: the ones in the folder, or a file you find yourself. */
@Composable
fun RestoreBackupDialog(onDismiss: () -> Unit) {
    val context = LocalContext.current
    val graph = context.graph
    val scope = rememberCoroutineScope()
    var allowed by remember { mutableStateOf(!Backup.needsPermission || context.checkSelfPermission(WRITE) == GRANTED) }
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        allowed = ok
        if (!ok) { Toast.makeText(context, "ValFlix needs storage access to find your backups.", Toast.LENGTH_LONG).show(); onDismiss() }
    }
    if (!allowed) { LaunchedEffect(Unit) { ask.launch(WRITE) }; return }

    var picked by remember { mutableStateOf<ByteArray?>(null) }
    var opened by remember { mutableStateOf<JSONObject?>(null) }
    // Looked through again on coming back from Android's settings.
    var look by remember { mutableIntStateOf(0) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(Unit) { lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) { look++ } }
    fun take(read: () -> ByteArray?) {
        scope.launch {
            val bytes = withContext(Dispatchers.IO) { runCatching(read).getOrNull() }
            if (bytes != null && Backup.isOne(bytes)) picked = bytes
            else Toast.makeText(context, "That isn't a ValFlix backup, or it couldn't be read.", Toast.LENGTH_LONG).show()
        }
    }
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        // (Nothing near this big is a backup.)
        if (uri != null) take { context.contentResolver.openInputStream(uri)?.use { s -> s.readBytes().takeIf { it.size < 64_000_000 } } }
    }

    val content = opened
    val bytes = picked
    when {
        content != null -> VfDialog(onDismiss) {
            val focus = remember { FocusRequester() }
            val same = content.optString("device").let { it.isNotBlank() && it == Backup.device(context) }
            Text("Restore this backup?", color = VF.Text, fontSize = 24.sp, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(10.dp))
            Text("Your settings here are replaced by the ones in the backup (ValFlix ${content.optString("app")}). Accounts already linked here stay as they are. ValFlix restarts to finish.", color = VF.TextDim, fontSize = 16.sp)
            if (!same && (content.optJSONArray("relink")?.length() ?: 0) > 0) {
                Spacer(Modifier.height(8.dp))
                Text("It's from another device, or from before a factory reset, so some accounts will need linking again. ValFlix will show you which.", color = VF.TextFaint, fontSize = 14.sp)
            }
            Spacer(Modifier.height(20.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                PillButton("Restore", onClick = {
                    graph.prefs.restoreBackup(content.optJSONObject("settings") ?: JSONObject(), same)
                    val relink = content.optJSONArray("relink")?.let { a -> (0 until a.length()).map { a.optString(it) } }.orEmpty()
                        .filter { id -> (graph.metaAccounts + graph.debrids).any { it.id == id && !it.linked } }
                    graph.prefs.setNow(mapOf("transfer.relink" to relink.joinToString(",")))
                    AppLog.i("backup", "restored (from ${content.optString("app")}, ${if (same) "this" else "another"} device); to link again: ${relink.ifEmpty { listOf("none") }.joinToString()}")
                    restartApp(context)
                }, primary = true)
                PillButton("Cancel", onClick = onDismiss, focusRequester = focus)
            }
            RequestFocusOnce(focus)
        }
        bytes != null -> InputDialog(
            title = "Restore a backup",
            help = "Enter the password you gave this backup.",
            submitLabel = "Open",
            busyLabel = "Opening…",
            placeholder = "Password",
            onDismiss = { if (opened == null) onDismiss() },
            onSubmit = { password ->
                when (val r = withContext(Dispatchers.Default) { Backup.open(bytes, password) }) {
                    is Backup.Opened.Ok -> if (r.content.optInt("v") > 1) "This backup is from a newer ValFlix. Update this one first." else { opened = r.content; null }
                    Backup.Opened.WrongPassword -> "That's not its password (or the file is damaged)."
                    is Backup.Opened.NotOne -> r.why
                }
            },
        )
        else -> VfDialog(onDismiss) {
            val files = remember(look) { runCatching { Backup.files() }.getOrDefault(emptyList()) }
            val seesAll = remember(look) { Backup.seesAll() }
            val picker = remember { opens(context, Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*")) }
            val focus = remember { FocusRequester() }
            Text("Restore a backup", color = VF.Text, fontSize = 24.sp, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(10.dp))
            Text(
                (if (files.isEmpty()) "No backups found in ${Backup.WHERE}." else "Pick one from ${Backup.WHERE}.") +
                    if (seesAll) "" else " One saved before ValFlix was reinstalled, or copied here, only shows once ValFlix has \"All files access\" in Android's settings.",
                color = VF.TextDim, fontSize = 16.sp,
            )
            Spacer(Modifier.height(18.dp))
            Column(Modifier.heightIn(max = 300.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                files.take(10).forEachIndexed { i, f ->
                    PillButton(f.nameWithoutExtension, onClick = { take { f.readBytes() } }, primary = i == 0, focusRequester = if (i == 0) focus else null)
                }
                if (!seesAll) PillButton("Show older backups", onClick = { if (!askForAllFiles(context)) Toast.makeText(context, "Open Android's Settings › Apps › Special app access › All files access, and turn on ValFlix.", Toast.LENGTH_LONG).show() })
                if (picker) PillButton("Choose a file", onClick = { runCatching { pick.launch(arrayOf("*/*")) } })
                PillButton("Cancel", onClick = onDismiss, focusRequester = if (files.isEmpty()) focus else null)
            }
            RequestFocusOnce(focus, files.size)
        }
    }
}

private fun askForAllFiles(context: android.content.Context): Boolean {
    if (Build.VERSION.SDK_INT < 30) return false
    return listOf(
        Intent(android.provider.Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:${context.packageName}")),
        Intent(android.provider.Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION),
    ).filter { opens(context, it) }.any { runCatching { context.startActivity(it) }.isSuccess }
}
