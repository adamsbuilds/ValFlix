package com.adamsbuilds.valflix.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.adamsbuilds.valflix.graph
import com.adamsbuilds.valflix.servers.Library

/** Test this server: each step as it's done, and the same lines in the log. */
@Composable
fun ServerTestDialog(id: String, onDismiss: () -> Unit) {
    val graph = LocalContext.current.graph
    val lines = remember { mutableStateListOf<String>() }
    var running by remember { mutableStateOf(true) }
    var run by remember { mutableIntStateOf(0) }
    val focus = remember { FocusRequester() }
    val state = androidx.compose.foundation.lazy.rememberLazyListState()
    LaunchedEffect(run) {
        running = true
        lines.clear()
        graph.servers.test(id) { lines += it }
        running = false
    }
    LaunchedEffect(lines.size) { if (lines.isNotEmpty()) state.animateScrollToItem(lines.lastIndex) }
    VfDialog(onDismiss) {
        Text("Testing ${graph.servers.get(id)?.name ?: "server"}", color = VF.Text, fontSize = 24.sp, fontWeight = FontWeight.Bold)
        Spacer(Modifier.height(6.dp))
        Text(if (running) "This takes a few seconds…" else "Finished. It's in the log too: Settings › About › Send log.", color = VF.TextDim, fontSize = 15.sp)
        Spacer(Modifier.height(14.dp))
        LazyColumn(Modifier.fillMaxWidth().heightIn(max = 300.dp), state = state, verticalArrangement = Arrangement.spacedBy(5.dp)) {
            items(lines) { Text(it, color = if (it.startsWith("✗")) VF.Warn else if (it.startsWith("–")) VF.TextFaint else VF.Text, fontSize = 15.sp) }
        }
        Spacer(Modifier.height(20.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            PillButton("Close", onClick = onDismiss, focusRequester = focus)
            if (!running) PillButton("Test again", onClick = { run++ })
        }
        RequestFocusOnce(focus)
    }
}

/** Choose libraries: which of a server's movie and show libraries ValFlix uses. */
@Composable
fun ServerLibrariesDialog(id: String, onDismiss: () -> Unit) {
    val graph = LocalContext.current.graph
    var libraries by remember { mutableStateOf<List<Library>?>(null) }
    var failed by remember { mutableStateOf(false) }
    val before = remember { graph.servers.get(id)?.skip.orEmpty() }
    var skip by remember { mutableStateOf(before) }
    val focus = remember { FocusRequester() }
    fun close() {
        if (skip != before) graph.servers.setSkipped(id, skip)
        onDismiss()
    }
    LaunchedEffect(Unit) { graph.servers.librariesOf(id).let { libraries = it; failed = it == null } }
    VfDialog(::close) {
        Text("Libraries on ${graph.servers.get(id)?.name ?: "your server"}", color = VF.Text, fontSize = 24.sp, fontWeight = FontWeight.Bold)
        Spacer(Modifier.height(14.dp))
        val list = libraries
        when {
            failed -> Text("They couldn't be listed: ${graph.servers.problem(id) ?: "the server didn't answer"}.", color = VF.TextDim, fontSize = 16.sp)
            list == null -> Loading(Modifier.fillMaxWidth(), "Asking the server…")
            list.isEmpty() -> Text("This server has no movie or TV libraries you can see.", color = VF.TextDim, fontSize = 16.sp)
            else -> LazyColumn(Modifier.fillMaxWidth().heightIn(max = 300.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                items(list, key = { it.id }) { lib ->
                    val on = lib.id !in skip
                    PillButton((if (on) "✓  " else "     ") + lib.name, onClick = { skip = if (on) skip + lib.id else skip - lib.id })
                }
            }
        }
        Spacer(Modifier.height(20.dp))
        PillButton("Done", onClick = ::close, focusRequester = focus)
        RequestFocusOnce(focus)
    }
}
