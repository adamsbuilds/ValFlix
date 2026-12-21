package com.adamsbuilds.valflix.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.adamsbuilds.valflix.accounts.ProviderSync
import com.adamsbuilds.valflix.accounts.WatchTracker
import com.adamsbuilds.valflix.graph

/**
 * Settings › Accounts › Sync watch providers: pick the accounts, Check (reads them and shows what each
 * would get), then Sync (after a Yes/No). While it runs, Back doesn't close the window (it carries on even
 * if closed some other way), so it isn't stopped halfway.
 */
@Composable
fun SyncProvidersDialog(onDismiss: () -> Unit) {
    val graph = LocalContext.current.graph
    val l = LocalLayout.current
    val context = LocalContext.current
    val accounts = remember { graph.providers.linkedServices().filter { it.canSync } }
    val picked = remember { mutableStateListOf<WatchTracker>().apply { addAll(accounts) } }
    val state by ProviderSync.state.collectAsState()
    var confirming by remember { mutableStateOf(false) }
    val firstFocus = remember { FocusRequester() }

    // Opened fresh: no leftover preview or summary from last time (unless one is still running).
    LaunchedEffect(Unit) { ProviderSync.reset() }
    // Finished: your rows and check marks are read again.
    LaunchedEffect(state) {
        if (state is ProviderSync.State.Done) { graph.watch.invalidate(null); Rows.invalidatePersonal(); UiCache.clear() }
    }

    val running = state is ProviderSync.State.Running
    fun close() {
        if (running) {
            android.widget.Toast.makeText(context, "Syncing… it finishes on its own, please wait.", android.widget.Toast.LENGTH_SHORT).show()
            return
        }
        ProviderSync.reset(); onDismiss()
    }

    if (confirming) {
        val plan = (state as? ProviderSync.State.Ready)?.plan
        ConfirmDialog(
            "Sync now?",
            "This adds the watch history and resume points shown to the accounts listed. It can't be undone from ValFlix " +
                "(anything added would have to be removed on each service). Keep ValFlix open until it says it's done.",
            "Yes, sync",
            onConfirm = {
                if (plan == null) return@ConfirmDialog
                // Checked more than 10 minutes ago: read again first (something may have changed since).
                if (System.currentTimeMillis() - plan.at > 10 * 60_000L) ProviderSync.check(plan.targets.map { it.tracker })
                else ProviderSync.run(plan)
            },
            onDismiss = { confirming = false },
        )
        return
    }

    VfDialog(onDismiss = { close() }) {
        Text("Sync watch providers", color = VF.Text, fontSize = l.pageTitle * 0.85f, fontWeight = FontWeight.Bold)
        Spacer(Modifier.height(8.dp))
        Column(Modifier.heightIn(max = l.screenH * 0.62f).verticalScroll(rememberScrollState())) {
            when (val s = state) {
                is ProviderSync.State.Idle, is ProviderSync.State.Failed -> {
                    Text(
                        "Makes the accounts you pick agree on what you've watched and where you stopped. Watch history and progress only: " +
                            "watchlists and lists are left alone. It only ever adds: something watched on any of them is marked watched on all " +
                            "(keeping when it was watched where the service says), and each title's newest resume point goes to the others. " +
                            "Nothing is removed, so something you un-watched on one account but is still watched on another comes back.\n\n" +
                            "Check reads each account and shows what each would get. Nothing is changed until you sync.",
                        color = VF.TextDim, fontSize = l.body,
                    )
                    if (s is ProviderSync.State.Failed) { Spacer(Modifier.height(8.dp)); Text(s.reason, color = VF.Warn, fontSize = l.body) }
                    Spacer(Modifier.height(14.dp))
                    if (accounts.size < 2) Text("Link at least two of Trakt, Simkl, MDBList, PunchPlay or WeTrakr to sync them.", color = VF.TextFaint, fontSize = l.body)
                    accounts.forEachIndexed { i, t ->
                        val on = t in picked
                        Focusable(
                            onClick = { if (on) picked.remove(t) else picked.add(t) },
                            focusRequester = if (i == 0) firstFocus else null,
                            shape = RoundedCornerShape(10.dp), scale = 1.02f, ring = false,
                            modifier = Modifier.fillMaxWidth(),
                        ) { focused ->
                            Row(
                                Modifier.fillMaxWidth().background(if (focused) Color.White else Color.Transparent).padding(horizontal = 14.dp, vertical = 9.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(if (on) "☑" else "☐", color = if (focused) Color.Black else VF.Text, fontSize = l.body)
                                Spacer(Modifier.padding(start = 10.dp))
                                Text(t.name + if (t.id == graph.providers.current.id) "  (watch provider)" else "",
                                    color = if (focused) Color.Black else VF.Text, fontSize = l.body, modifier = Modifier.weight(1f))
                            }
                        }
                    }
                }
                is ProviderSync.State.Checking -> Text(s.step, color = VF.TextDim, fontSize = l.body)
                is ProviderSync.State.Ready -> {
                    val anything = s.plan.targets.any { it.problem == null && !it.nothing }
                    Text(
                        if (anything) "Here's what syncing would add to each account. Press Sync to do it." else "These accounts already agree: nothing to add.",
                        color = VF.TextDim, fontSize = l.body,
                    )
                    Spacer(Modifier.height(10.dp))
                    s.plan.targets.forEach { tg ->
                        val what = when {
                            tg.problem != null -> "left out: ${tg.problem}"
                            tg.nothing -> "already in sync"
                            else -> listOfNotNull(
                                tg.movies.size.takeIf { it > 0 }?.let { "$it movie${if (it == 1) "" else "s"}" },
                                tg.episodeCount.takeIf { it > 0 }?.let { "$it episode${if (it == 1) "" else "s"}" },
                                tg.resume.size.takeIf { it > 0 }?.let { "$it resume point${if (it == 1) "" else "s"}" },
                            ).joinToString(", ") + " to add" + if (tg.requests > 100) " (about ${tg.requests} requests)" else ""
                        } + if (tg.skippedShows > 0) " · ${tg.skippedShows} show${if (tg.skippedShows == 1) "" else "s"} skipped (numbered differently)" else ""
                        Text("${tg.tracker.name}: $what", color = if (tg.problem != null) VF.Warn else VF.Text, fontSize = l.body,
                            modifier = Modifier.padding(vertical = 3.dp))
                        // PunchPlay takes one movie or one season a request, and doesn't say how many it allows a day.
                        if (tg.problem == null && !tg.nothing && tg.tracker.id == "punchplay" && tg.requests > 100) Text(
                            "PunchPlay takes one movie or one season at a time, so this part takes a while.",
                            color = VF.TextFaint, fontSize = l.small, modifier = Modifier.padding(start = 12.dp, bottom = 3.dp),
                        )
                    }
                }
                is ProviderSync.State.Running -> {
                    Text(s.step, color = VF.Text, fontSize = l.body)
                    Spacer(Modifier.height(8.dp))
                    Text("Please keep ValFlix open until it's done. It carries on by itself.", color = VF.TextFaint, fontSize = l.small)
                }
                is ProviderSync.State.Done -> {
                    Text("Done.", color = VF.Text, fontSize = l.body, fontWeight = FontWeight.SemiBold)
                    Spacer(Modifier.height(8.dp))
                    s.lines.forEach { Text(it, color = VF.TextDim, fontSize = l.body, modifier = Modifier.padding(vertical = 3.dp)) }
                }
            }
        }
        Spacer(Modifier.height(20.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            when (val s = state) {
                is ProviderSync.State.Idle, is ProviderSync.State.Failed -> {
                    PillButton("Close", onClick = { close() }, focusRequester = if (accounts.isEmpty()) firstFocus else null)
                    if (picked.size >= 2) PillButton("Check", onClick = { ProviderSync.check(accounts.filter { it in picked }) }, primary = true)
                }
                is ProviderSync.State.Ready -> {
                    PillButton("Back", onClick = { ProviderSync.reset() }, focusRequester = firstFocus)
                    if (s.plan.targets.any { it.problem == null && !it.nothing }) PillButton("Sync", onClick = { confirming = true }, primary = true)
                }
                is ProviderSync.State.Done -> PillButton("Close", onClick = { close() }, focusRequester = firstFocus)
                else -> Unit
            }
        }
        RequestFocusOnce(firstFocus, state::class)
    }
}
