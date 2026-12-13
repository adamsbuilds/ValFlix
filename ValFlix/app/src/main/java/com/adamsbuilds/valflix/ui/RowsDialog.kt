package com.adamsbuilds.valflix.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.rememberCoroutineScope
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.adamsbuilds.valflix.core.AppLog
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.adamsbuilds.valflix.graph

/**
 * Pick which rows a screen shows and in what order. Select a row to show/hide it; ▲ ▼ move it.
 * Saved as you go.
 */
@Composable
fun RowsDialog(section: Section, onDismiss: () -> Unit) {
    val graph = LocalContext.current.graph
    val l = LocalLayout.current
    val rows = remember { mutableStateListOf<Pair<String, Boolean>>().apply { addAll(Rows.layout(graph, section)) } }
    // Home and Library: fetch your Trakt lists now, so a list made since last time can be picked straight away.
    androidx.compose.runtime.LaunchedEffect(Unit) {
        if ((section != Section.HOME && section != Section.LIBRARY) || !graph.trakt.linked) return@LaunchedEffect
        runCatching { graph.trakt.myLists() }
        Rows.layout(graph, section).forEach { r -> if (rows.none { it.first == r.first }) rows.add(r) }
    }
    val firstFocus = remember { FocusRequester() }
    val listState = rememberLazyListState()
    val scope = rememberCoroutineScope()
    // Changes are kept here and saved once, when the editor closes: saving on every press redrew all of
    // Settings each time, and holding ▲/▼ on a remote queued up seconds of that work.
    val before = remember { rows.toList() }
    var dirty by remember { mutableStateOf(false) }
    fun save() { dirty = true }
    DisposableEffect(Unit) {
        onDispose {
            if (!dirty) return@onDispose
            val now = rows.toList()
            if (now == before) return@onDispose
            Rows.save(graph.prefs, section, now)
            val moved = now.count { r -> before.indexOfFirst { it.first == r.first } != now.indexOf(r) }
            val switched = now.count { r -> before.firstOrNull { it.first == r.first }?.second != r.second }
            AppLog.i("rows", "${section.label}: rows saved, ${now.count { it.second }} of ${now.size} shown ($switched switched, $moved moved)")
            // The rows switched on, top to bottom (the page's next load logs which of them came up empty).
            AppLog.i("rows", "${section.label} saved order: " + now.filter { it.second }.withIndex()
                .joinToString(" · ") { (i, r) -> "${i + 1}. ${Rows.title(graph, r.first, section)}" })
        }
    }
    fun move(from: Int, to: Int) {
        if (to !in rows.indices) return
        val r = rows.removeAt(from)
        rows.add(to, r)
        save()
        keepInView(listState, scope, to)
    }

    VfDialog(onDismiss) {
        Text("${section.label} rows", color = VF.Text, fontSize = l.pageTitle * 0.85f, fontWeight = FontWeight.Bold)
        Spacer(Modifier.height(4.dp))
        Text("Select a row to show or hide it. Use ▲ ▼ to move it up or down.", color = VF.TextDim, fontSize = l.small)
        Spacer(Modifier.height(12.dp))
        LazyColumn(
            state = listState,
            modifier = Modifier.heightIn(max = l.screenH * 0.58f).widthIn(min = 420.dp, max = 640.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
            contentPadding = PaddingValues(4.dp),
        ) {
            itemsIndexed(rows, key = { _, r -> r.first }) { i, (id, shown) ->
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Focusable(
                        onClick = { rows[i] = id to !shown; save() },
                        focusRequester = if (i == 0) firstFocus else null,
                        shape = RoundedCornerShape(12.dp), scale = 1.02f, ring = false,
                        modifier = Modifier.weight(1f),
                    ) { focused ->
                        Row(
                            Modifier.fillMaxWidth().background(if (focused) Color.White else VF.Glass).padding(horizontal = 14.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text(
                                    Rows.title(graph, id, section),
                                    color = if (focused) Color.Black else if (shown) VF.Text else VF.TextFaint,
                                    fontSize = l.body, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis,
                                )
                                Rows.note(id)?.let {
                                    Text(it, color = if (focused) Color.Black.copy(alpha = 0.6f) else VF.TextFaint, fontSize = l.small, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                            }
                            Spacer(Modifier.width(12.dp))
                            Text(
                                if (shown) "Shown" else "Hidden",
                                color = if (focused) Color.Black else if (shown) VF.Cached else VF.TextFaint,
                                fontSize = l.meta, fontWeight = FontWeight.SemiBold,
                            )
                        }
                    }
                    ArrowButton("▲", enabled = i > 0) { move(i, i - 1) }
                    ArrowButton("▼", enabled = i < rows.lastIndex) { move(i, i + 1) }
                }
            }
        }
        Spacer(Modifier.height(14.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            PillButton("Done", onClick = onDismiss, primary = true)
            PillButton("Reset to default", onClick = {
                Rows.reset(graph.prefs, section)
                rows.clear()
                rows.addAll(Rows.layout(graph, section))
                dirty = false
                AppLog.i("rows", "${section.label}: rows reset to ValFlix's defaults, ${rows.count { it.second }} of ${rows.size} shown")
            })
        }
        RequestFocusOnce(firstFocus)
    }
}

/**
 * After ▲ ▼ moves an entry, the list scrolls with it, so it never slides out of sight: it's kept a
 * row in from the edge it's heading towards, so what it's passing stays visible too.
 */
private fun keepInView(state: LazyListState, scope: CoroutineScope, index: Int) {
    scope.launch {
        val visible = state.layoutInfo.visibleItemsInfo
        if (visible.isEmpty()) return@launch
        val first = visible.first().index
        val last = visible.last().index
        val fullyShown = visible.count { it.offset >= 0 && it.offset + it.size <= state.layoutInfo.viewportEndOffset }
        when {
            index <= first -> state.animateScrollToItem((index - 1).coerceAtLeast(0))
            index >= last - 1 -> state.animateScrollToItem((index - fullyShown + 2).coerceAtLeast(0))
        }
    }
}

@Composable
private fun ArrowButton(symbol: String, enabled: Boolean, onClick: () -> Unit) {
    val l = LocalLayout.current
    Focusable(onClick = { if (enabled) onClick() }, shape = RoundedCornerShape(10.dp), scale = 1.06f, ring = false) { focused ->
        Text(
            symbol,
            color = when {
                focused -> Color.Black
                enabled -> VF.Text
                else -> VF.TextFaint.copy(alpha = 0.4f)
            },
            fontSize = l.body,
            modifier = Modifier.background(if (focused) Color.White else VF.Glass).padding(horizontal = 14.dp, vertical = 10.dp),
        )
    }
}

/**
 * Service priority: linked debrids, Easynews and Usenet in the order you want them. Sources of the
 * same quality are listed in this order, and a torrent cached on several debrids plays from the
 * highest one. Saved as you go; until it's set, nothing changes.
 */
@Composable
fun PriorityDialog(onDismiss: () -> Unit) {
    val graph = LocalContext.current.graph
    val l = LocalLayout.current
    val items = remember { mutableStateListOf<Pair<String, String>>().apply { addAll(graph.sources.services()) } }
    val firstFocus = remember { FocusRequester() }
    val listState = rememberLazyListState()
    val scope = rememberCoroutineScope()
    fun save() { graph.prefs.servicePriority = items.map { it.first } }
    fun move(from: Int, to: Int) {
        if (to !in items.indices) return
        val r = items.removeAt(from)
        items.add(to, r)
        save()
        keepInView(listState, scope, to)
    }

    VfDialog(onDismiss) {
        Text("Service priority", color = VF.Text, fontSize = l.pageTitle * 0.85f, fontWeight = FontWeight.Bold)
        Spacer(Modifier.height(4.dp))
        Text(
            "Top first. Sources of the same quality are listed in this order, and one cached on several debrids plays from the highest. Use ▲ ▼ to move a service.",
            color = VF.TextDim, fontSize = l.small,
        )
        Spacer(Modifier.height(12.dp))
        if (items.isEmpty()) {
            Text("Link a debrid service, Easynews or Usenet first.", color = VF.TextDim, fontSize = l.body)
        } else LazyColumn(
            state = listState,
            modifier = Modifier.heightIn(max = l.screenH * 0.58f).widthIn(min = 420.dp, max = 640.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
            contentPadding = PaddingValues(4.dp),
        ) {
            itemsIndexed(items, key = { _, r -> r.first }) { i, (_, name) ->
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Focusable(
                        onClick = {},
                        focusRequester = if (i == 0) firstFocus else null,
                        shape = RoundedCornerShape(12.dp), scale = 1.02f, ring = false,
                        modifier = Modifier.weight(1f),
                    ) { focused ->
                        Row(
                            Modifier.fillMaxWidth().background(if (focused) Color.White else VF.Glass).padding(horizontal = 14.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text("${i + 1}", color = if (focused) Color.Black.copy(alpha = 0.6f) else VF.TextFaint, fontSize = l.body, fontWeight = FontWeight.Bold)
                            Spacer(Modifier.width(14.dp))
                            Text(name, color = if (focused) Color.Black else VF.Text, fontSize = l.body, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                    ArrowButton("▲", enabled = i > 0) { move(i, i - 1) }
                    ArrowButton("▼", enabled = i < items.lastIndex) { move(i, i + 1) }
                }
            }
        }
        Spacer(Modifier.height(14.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            PillButton("Done", onClick = onDismiss, primary = items.isEmpty(), focusRequester = if (items.isEmpty()) firstFocus else null)
            PillButton("Reset (no priority)", onClick = {
                graph.prefs.servicePriority = emptyList()
                items.clear()
                items.addAll(graph.sources.services())
            })
        }
        RequestFocusOnce(firstFocus)
    }
}

/**
 * An order to set (audio, video codec or HDR priority): every option, the ones you've ordered first.
 * Saved as you go; Reset turns it off again (the normal order).
 */
@Composable
fun OrderDialog(
    title: String,
    help: String,
    all: List<Pair<String, String>>,
    current: List<String>,
    save: (List<String>) -> Unit,
    onDismiss: () -> Unit,
) {
    val l = LocalLayout.current
    val items = remember {
        mutableStateListOf<Pair<String, String>>().apply {
            addAll(current.mapNotNull { id -> all.firstOrNull { it.first == id } } + all.filter { it.first !in current })
        }
    }
    val firstFocus = remember { FocusRequester() }
    val listState = rememberLazyListState()
    val scope = rememberCoroutineScope()
    fun move(from: Int, to: Int) {
        if (to !in items.indices) return
        val r = items.removeAt(from)
        items.add(to, r)
        save(items.map { it.first })
        keepInView(listState, scope, to)
    }

    VfDialog(onDismiss) {
        Text(title, color = VF.Text, fontSize = l.pageTitle * 0.85f, fontWeight = FontWeight.Bold)
        Spacer(Modifier.height(4.dp))
        Text(help + " Use ▲ ▼ to move one.", color = VF.TextDim, fontSize = l.small)
        Spacer(Modifier.height(12.dp))
        LazyColumn(
            state = listState,
            modifier = Modifier.heightIn(max = l.screenH * 0.58f).widthIn(min = 420.dp, max = 640.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
            contentPadding = PaddingValues(4.dp),
        ) {
            itemsIndexed(items, key = { _, r -> r.first }) { i, (_, name) ->
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Focusable(
                        onClick = {},
                        focusRequester = if (i == 0) firstFocus else null,
                        shape = RoundedCornerShape(12.dp), scale = 1.02f, ring = false,
                        modifier = Modifier.weight(1f),
                    ) { focused ->
                        Row(
                            Modifier.fillMaxWidth().background(if (focused) Color.White else VF.Glass).padding(horizontal = 14.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text("${i + 1}", color = if (focused) Color.Black.copy(alpha = 0.6f) else VF.TextFaint, fontSize = l.body, fontWeight = FontWeight.Bold)
                            Spacer(Modifier.width(14.dp))
                            Text(name, color = if (focused) Color.Black else VF.Text, fontSize = l.body, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                    ArrowButton("▲", enabled = i > 0) { move(i, i - 1) }
                    ArrowButton("▼", enabled = i < items.lastIndex) { move(i, i + 1) }
                }
            }
        }
        Spacer(Modifier.height(14.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            PillButton("Done", onClick = { save(items.map { it.first }); onDismiss() })
            PillButton("Reset (off)", onClick = { save(emptyList()); onDismiss() })
        }
        RequestFocusOnce(firstFocus)
    }
}

/** Titles hidden from your rows (Hide from Home): pick one to show it again. */
@Composable
fun HiddenTitlesDialog(onDismiss: () -> Unit) {
    val graph = LocalContext.current.graph
    val l = LocalLayout.current
    val keys = remember { mutableStateListOf<String>().apply { addAll(graph.prefs.hiddenTitles.reversed()) } }
    var names by remember { mutableStateOf<Map<String, String>>(emptyMap()) }
    androidx.compose.runtime.LaunchedEffect(Unit) {
        val refs = keys.mapNotNull { k ->
            val (t, id) = k.split(":").let { it.getOrNull(0) to it.getOrNull(1)?.toIntOrNull() }
            id?.let { (if (t == "tv") com.adamsbuilds.valflix.tmdb.MediaType.TV else com.adamsbuilds.valflix.tmdb.MediaType.MOVIE) to it }
        }
        names = runCatching { graph.tmdb.basics(refs) }.getOrDefault(emptyList()).associate { "${it.type.path}:${it.id}" to (it.title + if (it.year.isNotBlank()) " (${it.year.take(4)})" else "") }
    }
    val firstFocus = remember { FocusRequester() }
    VfDialog(onDismiss) {
        Text("Hidden titles", color = VF.Text, fontSize = l.pageTitle * 0.85f, fontWeight = FontWeight.Bold)
        Spacer(Modifier.height(4.dp))
        Text("Pick one to show it in your rows again.", color = VF.TextDim, fontSize = l.small)
        Spacer(Modifier.height(12.dp))
        if (keys.isEmpty()) Text("Nothing's hidden.", color = VF.TextDim, fontSize = l.body)
        else LazyColumn(
            modifier = Modifier.heightIn(max = l.screenH * 0.58f).widthIn(min = 420.dp, max = 640.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
            contentPadding = PaddingValues(4.dp),
        ) {
            itemsIndexed(keys, key = { _, k -> k }) { i, k ->
                PillButton(names[k] ?: k, focusRequester = if (i == 0) firstFocus else null, onClick = {
                    keys.remove(k)
                    graph.prefs.hiddenTitles = graph.prefs.hiddenTitles - k
                    UiCache.clear()
                })
            }
        }
        Spacer(Modifier.height(14.dp))
        PillButton("Done", onClick = onDismiss, focusRequester = if (keys.isEmpty()) firstFocus else null)
        RequestFocusOnce(firstFocus)
    }
}
