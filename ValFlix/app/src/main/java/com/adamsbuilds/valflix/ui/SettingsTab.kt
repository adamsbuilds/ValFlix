package com.adamsbuilds.valflix.ui

import com.adamsbuilds.valflix.player.PlayWith
import com.adamsbuilds.valflix.player.PlayerApps
import com.adamsbuilds.valflix.scrape.AvoidWords
import androidx.compose.foundation.focusGroup

import androidx.compose.ui.focus.focusProperties

import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import kotlinx.coroutines.launch
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.adamsbuilds.valflix.AppGraph
import com.adamsbuilds.valflix.BuildConfig
import com.adamsbuilds.valflix.accounts.DeviceLinkable
import com.adamsbuilds.valflix.accounts.KeyLinkable
import com.adamsbuilds.valflix.accounts.Linkable
import com.adamsbuilds.valflix.graph
import com.adamsbuilds.valflix.scrape.Release
import com.adamsbuilds.valflix.player.Listening
import com.adamsbuilds.valflix.player.SoundMode
import com.adamsbuilds.valflix.player.SoundSystem
import com.adamsbuilds.valflix.scrape.SortPriority

private val SECTIONS = listOf("Accounts", "Debrid", "Add-ons", "My servers", "Sources", "Playback", "TV & Sound", "Appearance", "About")

/** One open dialog at a time, described as data so the list can stay simple. */
private sealed interface SettingsDialog {
    data class Link(val target: Linkable) : SettingsDialog
    data object SendSettings : SettingsDialog
    data object ReceiveSettings : SettingsDialog
    data object SaveBackup : SettingsDialog
    data object RestoreBackup : SettingsDialog
    data class Unlink(val target: Linkable) : SettingsDialog
    data class Input(val title: String, val help: String, val initial: String, val long: Boolean = false, val submit: suspend (String) -> String?) : SettingsDialog
    data class Confirm(val title: String, val message: String, val confirm: String, val action: () -> Unit) : SettingsDialog
    data object Update : SettingsDialog
    data object Changelog : SettingsDialog
    data object Licence : SettingsDialog
    data class RowsEditor(val section: Section) : SettingsDialog
    data object Priority : SettingsDialog
    /** An order to set (audio, video codec, HDR priority): [all] ids with names, saved as you go; empty = off. */
    data class Order(val title: String, val help: String, val all: List<Pair<String, String>>, val current: List<String>, val save: (List<String>) -> Unit) : SettingsDialog
    data object Hidden : SettingsDialog
    data class Choice(val title: String, val options: List<Pair<String, String>>, val current: String, val pick: (String) -> Unit) : SettingsDialog
    data object SyncProviders : SettingsDialog
    /** A code to enter somewhere else (Plex, Jellyfin's Quick Connect). */
    data class Code(val name: String, val start: suspend () -> com.adamsbuilds.valflix.accounts.DeviceCode?) : SettingsDialog
    data class ServerTest(val id: String) : SettingsDialog
    data class ServerLibraries(val id: String) : SettingsDialog
}

/** Lets one text-entry step open the next (username, then password…) once it's accepted. */
private object DialogChain {
    var next: SettingsDialog? = null
}

/**
 * After an account was linked: the only linked one becomes the watch provider by itself; with another
 * already linked, the question whether to switch (null = nothing to ask).
 */
private fun afterLinked(graph: AppGraph, t: Linkable): SettingsDialog? {
    val providers = graph.providers
    if (providers.services.none { it.id == t.id }) return null
    if (!providers.afterLink(t.id)) { Rows.invalidatePersonal(); return null }
    val now = providers.current.name
    return SettingsDialog.Confirm(
        "Make ${t.name} your watch provider?",
        "Your watch provider decides what ValFlix shows: watched marks, resume points, Next Episode and your personal rows. " +
            "It's $now now. Only the watch provider gets what you watch from ValFlix; to keep your accounts in step, " +
            "turn on syncing between them on the services' own websites. Each service keeps its own watchlist and history: " +
            "switching shows ${t.name}'s, and switching back brings $now's back. You can change this any time under Settings › Accounts › Watch provider.",
        "Use ${t.name}",
    ) { providers.select(t.id); UiCache.clear(); Rows.invalidatePersonal() }
}

@Composable
@OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
fun SettingsTab(start: Int = 0) {
    val graph = LocalContext.current.graph
    val l = LocalLayout.current
    var section by rememberSaveable { mutableIntStateOf(start) }
    var dialog by remember { mutableStateOf<SettingsDialog?>(null) }
    val version by graph.prefs.version.collectAsState()

    Box(Modifier.fillMaxSize().background(VF.Bg)) {
        Column(Modifier.fillMaxSize().padding(top = l.barBottom + 8.dp)) {
            if (l.isPhone) {
                LazyRow(contentPadding = PaddingValues(horizontal = l.edge), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    itemsIndexed(SECTIONS) { i, name -> SectionChip(name, i == section) { section = i } }
                }
                Spacer(Modifier.height(12.dp))
                SettingsList(graph, section, version) { dialog = it }
            } else {
                // Coming down from the top menu lands on the categories (on the current one), not the list.
                val catFocus = remember { List(SECTIONS.size) { androidx.compose.ui.focus.FocusRequester() } }
                val firstSetting = remember(section) { FirstSetting() }
                Row(
                    Modifier.fillMaxSize().padding(horizontal = l.edge)
                        .focusProperties { enter = { catFocus.getOrNull(section) ?: androidx.compose.ui.focus.FocusRequester.Default } }
                        .focusGroup()
                ) {
                    // Same for the categories: holding up stops on the first one instead of flying to the top menu.
                    Column(
                        Modifier.width(l.screenW * 0.24f)
                            .focusProperties {
                                // Left from the list comes back to the section you're in, not the nearest one.
                                enter = { catFocus.getOrNull(section) ?: androidx.compose.ui.focus.FocusRequester.Default }
                                exit = { dir ->
                                    if (dir == androidx.compose.ui.focus.FocusDirection.Up && SmoothScroll.repeating) androidx.compose.ui.focus.FocusRequester.Cancel
                                    else androidx.compose.ui.focus.FocusRequester.Default
                                }
                            }
                            .focusGroup(),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Text("Settings", color = VF.Text, fontSize = l.pageTitle, fontWeight = FontWeight.Bold, modifier = Modifier.padding(bottom = 10.dp, start = 6.dp))
                        SECTIONS.forEachIndexed { i, name ->
                            Focusable(
                                onClick = { section = i }, onFocus = { section = i },
                                shape = RoundedCornerShape(14.dp), scale = 1.03f, ring = false,
                                focusRequester = catFocus[i],
                                modifier = Modifier.fillMaxWidth(),
                            ) { focused ->
                                Text(
                                    name,
                                    color = if (focused) Color.Black else if (i == section) Color.White else VF.TextDim,
                                    fontSize = l.body, fontWeight = FontWeight.SemiBold, maxLines = 1,
                                    modifier = Modifier.fillMaxWidth()
                                        .background(if (focused) Color.White else if (i == section) VF.Glass else Color.Transparent)
                                        .padding(horizontal = 14.dp, vertical = 9.dp),
                                )
                            }
                        }
                    }
                    Spacer(Modifier.width(28.dp))
                    // The list keeps focus at its ends: down on the last setting stays there (it used to jump
                    // to another category), and up on the first stays put while the key is held, so a long press
                    // can't fly off the list. A single press up at the top still goes to the top menu; left goes
                    // to the categories; Back goes to the top menu as before.
                    Box(
                        Modifier.weight(1f)
                            .focusProperties {
                                // Right from the categories starts at the section's first setting, not the nearest one.
                                enter = { dir ->
                                    if (dir == androidx.compose.ui.focus.FocusDirection.Right && firstSetting.attached) firstSetting.requester
                                    else androidx.compose.ui.focus.FocusRequester.Default
                                }
                                exit = { dir ->
                                    when (dir) {
                                        androidx.compose.ui.focus.FocusDirection.Down -> androidx.compose.ui.focus.FocusRequester.Cancel
                                        androidx.compose.ui.focus.FocusDirection.Up ->
                                            if (SmoothScroll.repeating) androidx.compose.ui.focus.FocusRequester.Cancel
                                            else androidx.compose.ui.focus.FocusRequester.Default
                                        else -> androidx.compose.ui.focus.FocusRequester.Default
                                    }
                                }
                            }
                            .focusGroup()
                    ) { SettingsList(graph, section, version, firstSetting) { dialog = it } }
                }
            }
        }
    }

    // Each step is a window of its own: without this, one text box following another kept what was typed in the last
    // (a server's address stayed in the user name box, and the user name in the password box).
    val d = dialog
    androidx.compose.runtime.key(d) {
        when (d) {
            null -> Unit
            is SettingsDialog.Link -> {
                val t = d.target
                if (t is DeviceLinkable && t.codeLinking) {
                    LinkDialog(
                        serviceName = t.name,
                        start = { t.startDeviceLink() },
                        missingSetupHint = when (t.id) {
                            "simkl" -> if (graph.prefs.simklClientId.isBlank()) "Add your Simkl Client ID under Settings › Accounts first." else null
                            else -> null
                        },
                        onLinked = { UiCache.clear(); afterLinked(graph, t)?.let { DialogChain.next = it } },
                        onDismiss = { dialog = DialogChain.next; DialogChain.next = null },
                    )
                } else if (t is KeyLinkable) {
                    InputDialog(
                        title = "Link ${t.name}",
                        help = "Paste your ${t.name} API key. You'll find it at ${t.keyUrl.removePrefix("https://")}",
                        onDismiss = { dialog = DialogChain.next; DialogChain.next = null },
                        onSubmit = { key ->
                            if (key.isBlank()) "Enter a key first." else t.linkWithKey(key).also {
                                if (it == null) { UiCache.clear(); afterLinked(graph, t)?.let { ask -> DialogChain.next = ask } }
                            }
                        },
                    )
                }
            }
            is SettingsDialog.Unlink -> ConfirmDialog(
                "Unlink ${d.target.name}?", "ValFlix will forget this account on this device.", "Unlink",
                onConfirm = {
                    d.target.unlink()
                    // If it was the watch provider, another linked account (or ValFlix itself) takes over.
                    graph.providers.afterUnlink(d.target.id)
                    UiCache.clear(); Rows.invalidatePersonal()
                }, onDismiss = { dialog = null },
            )
            is SettingsDialog.Input -> InputDialog(d.title, d.help, d.initial, onDismiss = { dialog = DialogChain.next; DialogChain.next = null }, long = d.long, onSubmit = d.submit)
            is SettingsDialog.Confirm -> ConfirmDialog(d.title, d.message, d.confirm, onConfirm = d.action, onDismiss = { dialog = DialogChain.next; DialogChain.next = null })
            is SettingsDialog.Update -> UpdateDialog(onDismiss = { dialog = null })
            is SettingsDialog.SendSettings -> SendSettingsDialog(onDismiss = { dialog = null })
            is SettingsDialog.SaveBackup -> SaveBackupDialog(onDismiss = { dialog = null })
            is SettingsDialog.RestoreBackup -> RestoreBackupDialog(onDismiss = { dialog = null })
            is SettingsDialog.ReceiveSettings -> ReceiveSettingsDialog(onDismiss = { dialog = null })
            is SettingsDialog.Changelog -> ChangelogDialog(onDismiss = { dialog = null })
            is SettingsDialog.Licence -> LicenceDialog(onDismiss = { dialog = null })
            is SettingsDialog.RowsEditor -> RowsDialog(d.section, onDismiss = { dialog = null })
            is SettingsDialog.Priority -> PriorityDialog(onDismiss = { dialog = null })
            is SettingsDialog.Order -> OrderDialog(d.title, d.help, d.all, d.current, d.save, onDismiss = { dialog = null })
            is SettingsDialog.Hidden -> HiddenTitlesDialog(onDismiss = { dialog = null })
            is SettingsDialog.Choice -> ChoiceDialog(d.title, d.options, d.current, onPick = d.pick, onDismiss = { dialog = DialogChain.next; DialogChain.next = null })
            is SettingsDialog.SyncProviders -> SyncProvidersDialog(onDismiss = { dialog = null })
            is SettingsDialog.Code -> LinkDialog(serviceName = d.name, start = d.start, missingSetupHint = null, onLinked = {}, onDismiss = { dialog = null })
            is SettingsDialog.ServerTest -> ServerTestDialog(d.id, onDismiss = { dialog = null })
            is SettingsDialog.ServerLibraries -> ServerLibrariesDialog(d.id, onDismiss = { dialog = null })
        }
        Unit
    }
}

@Composable
private fun SectionChip(name: String, selected: Boolean, onClick: () -> Unit) {
    val l = LocalLayout.current
    Focusable(onClick = onClick, shape = RoundedCornerShape(50), scale = 1.04f, ring = false) { focused ->
        Text(
            name, color = if (focused) Color.Black else Color.White, fontSize = l.meta, fontWeight = FontWeight.SemiBold,
            modifier = Modifier.background(if (focused) Color.White else if (selected) VF.GlassStrong else VF.Glass).padding(horizontal = 14.dp, vertical = 8.dp),
        )
    }
}

/** [mark]: a server's badge in front, the one its titles get. [below]: the value goes on lines of its own under the title, in full (account details, which were cut off at the right). */
@Composable
private fun SettingRow(title: String, value: String = "", detail: String? = null, dimmed: Boolean = false, below: Boolean = false, mark: com.adamsbuilds.valflix.servers.ServerKind? = null, onClick: () -> Unit) {
    val l = LocalLayout.current
    // The section's first setting (the first row built: the list starts at the top of each section) is
    // where Right from the categories lands.
    val first = LocalFirstSetting.current
    val me = remember { Any() }
    val isFirst = first != null && (first.owner == null || first.owner === me)
    if (isFirst && first!!.owner == null) first.owner = me
    if (isFirst) androidx.compose.runtime.DisposableEffect(Unit) {
        first!!.attached = true
        onDispose { first.attached = false; if (first.owner === me) first.owner = null }
    }
    Focusable(onClick = onClick, shape = RoundedCornerShape(12.dp), scale = 1.02f, ring = false, modifier = Modifier.fillMaxWidth(),
        focusRequester = if (isFirst) first!!.requester else null) { focused ->
        Row(
            Modifier.fillMaxWidth().background(if (focused) Color.White else VF.Glass).padding(horizontal = 18.dp, vertical = 11.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (mark != null) {
                ServerDot(listOf(mark), Modifier.alpha(if (dimmed && !focused) 0.5f else 1f))
                Spacer(Modifier.width(14.dp))
            }
            // Dimmed: something turned off (an add-on that isn't searched).
            Column(Modifier.weight(1f).alpha(if (dimmed && !focused) 0.5f else 1f)) {
                // Title and description in full, however many lines they take (descriptions were cut at two).
                Text(title, color = if (focused) Color.Black else VF.Text, fontSize = l.body, fontWeight = FontWeight.Medium)
                if (below) Text(value, color = if (focused) Color.Black.copy(alpha = 0.8f) else VF.TextDim, fontSize = l.meta)
                if (detail != null) Text(detail, color = if (focused) Color.Black.copy(alpha = 0.6f) else VF.TextFaint, fontSize = l.small)
            }
            if (!below) Spacer(Modifier.width(16.dp))
            if (!below) Text(value, color = if (focused) Color.Black.copy(alpha = 0.7f) else VF.TextDim, fontSize = l.meta, maxLines = 1, overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(0.8f, fill = false))
        }
    }
}

/** A short note under a section's name, in the description style (not a setting: focus passes it by). */
private fun LazyListScope.note(key: String, text: String) {
    item(key = "n:$key") {
        Text(text, color = VF.TextFaint, fontSize = LocalLayout.current.small, modifier = Modifier.padding(start = 8.dp, end = 8.dp, bottom = 4.dp))
    }
}

private fun LazyListScope.header(text: String) {
    item(key = "h:$text") {
        Text(text.uppercase(), color = VF.TextFaint, fontSize = LocalLayout.current.small, fontWeight = FontWeight.Bold, modifier = Modifier.padding(start = 8.dp, top = 12.dp, bottom = 2.dp))
    }
}

/** Account names shown on the Accounts page, with when they were asked (cleared when unlinked). */
private val accountStatuses = java.util.concurrent.ConcurrentHashMap<String, Pair<Long, String>>()

private fun mask(s: String) = if (s.isBlank()) "Not set" else if (s.length <= 8) "••••" else s.take(4) + "••••" + s.takeLast(4)

/** My servers: Plex, Jellyfin and Emby. */
private fun serversSection(list: LazyListScope, graph: AppGraph, context: android.content.Context, open: (SettingsDialog) -> Unit) = with(list) {
    val servers = graph.servers
    header("My servers")
    note("servers", "Play from your own Plex, Jellyfin or Emby server, or one shared with you. What's on it gets that server's colored badge on its artwork, and its files show up with your other sources. Nothing is changed on the server.")
    servers.all().forEach { s ->
        item(key = "srv:${s.id}") {
            // (Read here, so the row changes as its library is read.)
            val status = if (servers.version >= 0) servers.status(s) else ""
            val insecure = servers.problem(s.id)?.contains("isn't secure") == true
            SettingRow(
                servers.label(s), status, below = true, dimmed = !s.on, mark = s.kind,
                // The server's own name, when the title doesn't have it.
                detail = (if (servers.shortName(s) != s.name) "${s.name} · " else "") + s.kind.label + (if (s.kind == com.adamsbuilds.valflix.servers.ServerKind.PLEX && !s.owned) " · shared with you" else "") +
                    if (insecure) " · turn on \"Allow addresses that aren't secure\" below to use it" else "",
            ) {
                open(SettingsDialog.Choice(
                    servers.label(s),
                    listOf("test" to "Test this server", "read" to "Read its library again", "libs" to "Choose libraries", "name" to "Rename", if (s.on) "off" to "Turn off" else "on" to "Turn on") +
                        // A Plex server comes with its account: it can be turned off, and goes when you sign out.
                        (if (s.kind == com.adamsbuilds.valflix.servers.ServerKind.PLEX) emptyList() else listOf("remove" to "Remove")), "",
                ) { pick ->
                    when (pick) {
                        "test" -> DialogChain.next = SettingsDialog.ServerTest(s.id)
                        "read" -> servers.refresh(force = true)
                        "libs" -> DialogChain.next = SettingsDialog.ServerLibraries(s.id)
                        "name" -> DialogChain.next = SettingsDialog.Input("Rename", "Only changes what ValFlix calls it. Leave it empty to go back to the server's own name, ${s.name}.", s.custom) { servers.rename(s.id, it); null }
                        "on", "off" -> servers.setOn(s.id, pick == "on")
                        "remove" -> DialogChain.next = SettingsDialog.Confirm("Remove ${servers.label(s)}?", "ValFlix will sign out of it and forget its library. Nothing on the server changes.", "Remove") { servers.remove(s.id) }
                    }
                })
            }
        }
    }
    header("Plex account")
    item(key = "srv:plex") {
        val linked = servers.version >= 0 && servers.plexLinked
        if (!linked) SettingRow("Link Plex", "", detail = "Scan the QR code or enter the code shown at plex.tv/link. Your servers, and ones shared with you, are added by themselves", mark = com.adamsbuilds.valflix.servers.ServerKind.PLEX) {
            open(SettingsDialog.Code("Plex") { servers.startPlex() })
        } else SettingRow("Plex", if (servers.plexRefused) "Sign-in expired" else "Linked", detail = "Look for new servers, or sign out", mark = com.adamsbuilds.valflix.servers.ServerKind.PLEX) {
            open(SettingsDialog.Choice("Plex", listOf("find" to "Find my Plex servers again", "out" to "Sign out of Plex"), "") { pick ->
                if (pick == "find") servers.findPlex { found ->
                    android.widget.Toast.makeText(context, if (found < 0) "Plex couldn't be asked just now." else if (found == 1) "1 Plex server" else "$found Plex servers", android.widget.Toast.LENGTH_SHORT).show()
                } else DialogChain.next = SettingsDialog.Confirm("Sign out of Plex?", "ValFlix will forget the account and its servers on this device.", "Sign out") { servers.signOutPlex() }
            })
        }
    }
    header("Jellyfin and Emby")
    listOf(com.adamsbuilds.valflix.servers.ServerKind.JELLYFIN, com.adamsbuilds.valflix.servers.ServerKind.EMBY).forEach { kind ->
        item(key = "srv:add:${kind.id}") {
            SettingRow("Add ${if (kind == com.adamsbuilds.valflix.servers.ServerKind.EMBY) "an" else "a"} ${kind.label} server", "", detail = "Enter its address, then sign in" + if (kind == com.adamsbuilds.valflix.servers.ServerKind.JELLYFIN) " with a code or your name and password" else "", mark = kind) {
                open(SettingsDialog.Input("${kind.label} server address", "The address you open ${kind.label} at, e.g. http://192.168.1.10:8096", "") { typed ->
                    val (found, why) = servers.look(kind, typed)
                    if (found == null) why else {
                        val login = SettingsDialog.Input("${found.name}: name", "Your user name on ${found.name}.", "") { user ->
                            if (user.isBlank()) "Enter your user name." else {
                                DialogChain.next = SettingsDialog.Input("${found.name}: password", "The password for $user (leave it empty if there isn't one). It's sent to your server and not kept.", "") { pass -> servers.signIn(found, user, pass) }
                                null
                            }
                        }
                        DialogChain.next = if (!found.quickConnect) login else SettingsDialog.Choice("Sign in to ${found.name}", listOf("code" to "With a code (Quick Connect)", "login" to "With my name and password"), "") { pick ->
                            DialogChain.next = if (pick == "code") SettingsDialog.Code(found.name) { servers.startQuickConnect(found) } else login
                        }
                        null
                    }
                })
            }
        }
    }
    header("Options")
    item(key = "srv:first") {
        SettingRow("Server copies first", if (graph.prefs.serversFirst) "On" else "Off", detail = "Lists your servers' files above other sources (your debrid cloud stays on top). Autoplay goes by the same order") { graph.prefs.serversFirst = !graph.prefs.serversFirst }
    }
    item(key = "srv:http") {
        SettingRow("Allow addresses that aren't secure", if (servers.allowHttp) "On" else "Off", detail = "Your own servers on your home network work without this. Some others can only be reached over plain http. Others on the way could then see your sign-in for that server. Secure addresses are always tried first") {
            if (servers.allowHttp) servers.allowHttp = false
            else open(SettingsDialog.Confirm("Allow addresses that aren't secure?", "On a network you don't trust, someone could read what's sent to that server, your sign-in for it included. Only turn this on if your server can't be reached any other way.", "Allow") { servers.allowHttp = true })
        }
    }
}

@Composable
private fun SettingsList(graph: AppGraph, section: Int, version: Int, firstSetting: FirstSetting? = null, open: (SettingsDialog) -> Unit) {
    val l = LocalLayout.current
    val context = LocalContext.current
    val prefs = graph.prefs
    val statuses = remember { mutableStateMapOf<String, String>() }
    val scope = rememberCoroutineScope()

    // Fetch account status lines (username, plan, expiry) for linked services.
    LaunchedEffect(section, version) {
        val targets: List<Linkable> = when (section) {
            0 -> graph.metaAccounts
            1 -> graph.debrids
            else -> emptyList()
        }
        targets.forEach { t ->
            val st = if (!t.linked) { accountStatuses.remove(t.id); "Not linked" } else {
                // Asked again only after 10 minutes: any setting changed (even by ValFlix itself) refreshes
                // this page, and each ask is a request from the service's daily allowance (Simkl: 500).
                val held = accountStatuses[t.id]?.takeIf { System.currentTimeMillis() - it.first < 10 * 60_000L }?.second
                held ?: (runCatching { t.status() }.getOrNull()?.also { accountStatuses[t.id] = System.currentTimeMillis() to it } ?: "Linked")
            }
            statuses[t.id] = if (t.needsRelink) "Sign-in expired" else st
        }
    }

    fun accountRow(scope: LazyListScope, t: Linkable) {
        scope.item(key = "acct:${t.id}") {
            SettingRow(
                t.name,
                value = statuses[t.id] ?: if (t.linked) "Linked" else "Not linked",
                below = t.linked,
                detail = if (t.needsRelink) "${t.name} no longer accepts this device's sign-in. Select to unlink, then link it again" else if (t.linked) "Select to unlink" else if (t is DeviceLinkable && t.codeLinking) "Select to link: scan the QR code or enter the code shown" else "Select to enter your API key",
            ) { open(if (t.linked) SettingsDialog.Unlink(t) else SettingsDialog.Link(t)) }
        }
    }

    // Each section starts at its top.
    val listState = androidx.compose.foundation.lazy.rememberLazyListState()
    LaunchedEffect(section) { listState.scrollToItem(0) }
    androidx.compose.runtime.CompositionLocalProvider(LocalFirstSetting provides firstSetting) {
    SmoothVertical { LazyColumn(
        state = listState,
        contentPadding = PaddingValues(start = if (l.isPhone) l.edge else 6.dp, end = l.edge, bottom = l.safeV + 20.dp, top = 6.dp),
        verticalArrangement = Arrangement.spacedBy(7.dp),
    ) {
        when (section) {
            0 -> {
                val providers = graph.providers
                header("Watch provider")
                item(key = "acct:provider") {
                    SettingRow(
                        "Watch provider", providers.current.name,
                        detail = "Gets what you watch, and decides watched marks, resume points, Next Episode and your rows",
                    ) {
                        open(SettingsDialog.Choice(
                            "Watch provider",
                            providers.choices().map { it.id to it.name },
                            providers.current.id,
                        ) { picked ->
                            val before = providers.current.name
                            providers.select(picked)
                            UiCache.clear(); Rows.invalidatePersonal()
                            val after = providers.current.name
                            if (after != before) android.widget.Toast.makeText(
                                context,
                                "Now showing $after's watchlist and history. Each service keeps its own; switch back to $before any time to see $before's again.",
                                android.widget.Toast.LENGTH_LONG,
                            ).show()
                        })
                    }
                }
                header("Watch history & lists")
                graph.metaAccounts.forEach { accountRow(this, it) }
                item(key = "acct:sync") {
                    SettingRow(
                        "Sync watch providers", "",
                        detail = "Copies watch history and progress between your linked accounts (only adds; watchlists and lists aren't touched). Shows what each would get first",
                    ) { open(SettingsDialog.SyncProviders) }
                }
                item(key = "a:progress") {
                    // Resume points and the watched marks kept on this device live in the same store (a watched
                    // title is one played to the end), so this clears both. Watch providers' own are never touched.
                    SettingRow("Clear watch history on this device", "", detail = "Resume points and watched marks saved here") {
                        open(SettingsDialog.Confirm("Clear watch history on this device?",
                            "Resume points and watched marks saved on this device will be cleared. Nothing is removed from your watch providers.", "Clear") {
                            prefs.allProgress().forEach { prefs.clearProgress(it.key) }
                            UiCache.clear()
                        })
                    }
                }
                item(key = "acct:note") {
                    Text(
                        "Link Trakt, Simkl, MDBList, PunchPlay or WeTrakr to bring in Continue Watching, Next Episode, Recently Watched and your watchlists. " +
                            "What you watch goes to your watch provider only; to bring several accounts in step, use Sync watch providers above. " +
                            "With nothing linked, ValFlix keeps track on this device. Lists from Trakt, MDBList, PunchPlay and WeTrakr show up under Add to list…, " +
                            "in Library and in Search. Pick which rows each screen shows under Appearance › Rows.\n\n" +
                            "ValFlix uses Trakt but is not endorsed or certified by Trakt.",
                        color = VF.TextFaint, fontSize = l.small, modifier = Modifier.padding(8.dp),
                    )
                }
                header("Subtitles")
                item(key = "p:opensubs") {
                    val os = graph.subtitles
                    SettingRow(
                        "OpenSubtitles account", if (os.signedIn) os.username else "Not signed in",
                        detail = "Optional. Subtitle search works without it; signing in raises your daily download limit",
                    ) {
                        if (!os.signedIn) {
                            open(SettingsDialog.Input("OpenSubtitles username", "Your OpenSubtitles.com username.", "") { user ->
                                if (user.isBlank()) "Enter your username." else {
                                    DialogChain.next = SettingsDialog.Input("OpenSubtitles password", "The password for $user.", "") { pass ->
                                        if (pass.isBlank()) "Enter your password." else os.signIn(user.trim(), pass)
                                    }
                                    null
                                }
                            })
                        } else open(SettingsDialog.Confirm("Sign out of OpenSubtitles?", "ValFlix will forget ${os.username}'s sign-in.", "Sign out") { os.signOut() })
                    }
                }
                header("API keys")
                item(key = "k:tmdb") {
                    SettingRow(
                        "TMDb API key",
                        if (prefs.tmdbKeyIsOwn) mask(prefs.str("api.tmdb")) else "Built-in",
                        detail = "ValFlix has one built in. Only set this to use your own (leave it empty to go back).",
                    ) {
                        open(SettingsDialog.Input("TMDb API key", "Paste your own TMDb v3 key or read access token, or leave it empty to use the built-in one.", prefs.str("api.tmdb")) { k ->
                            prefs.set("api.tmdb", k); UiCache.clear(); null
                        })
                    }
                }
                item(key = "k:simkl") {
                    SettingRow("Simkl Client ID", if (prefs.str("api.simkl_id").isNotBlank()) mask(prefs.str("api.simkl_id")) else "Built-in", detail = "ValFlix's own Simkl app is built in; only enter your own if asked to") {
                        open(SettingsDialog.Input("Simkl Client ID", "From your Simkl developer app.", prefs.str("api.simkl_id")) { k -> prefs.set("api.simkl_id", k); null })
                    }
                }
            }
            1 -> {
                header("Debrid services")
                graph.debrids.forEach { accountRow(this, it) }
                item(key = "debrid:note") {
                    Text(
                        "Sources are checked against every linked service and marked RD+, PM+, AD+, TB+ or OC+ when they're cached and will play instantly.",
                        color = VF.TextFaint, fontSize = l.small, modifier = Modifier.padding(8.dp),
                    )
                }
            }
            2 -> {
                val s = graph.scrapers
                header("Add-ons")
                item(key = "addon:note") {
                    Text(
                        "ValFlix doesn't come with any sources. Add the ones you use: a Stremio-compatible add-on link, your own torrent indexer, Easynews or Usenet.",
                        color = VF.TextFaint, fontSize = l.small, modifier = Modifier.padding(8.dp),
                    )
                }
                item(key = "addon:which") {
                    Text(
                        "Which link to use: with TorBox, Premiumize or Offcloud, an add-on's plain link works best (no debrid set up on its page; if it asks what to list, pick torrents). ValFlix checks what's cached itself. " +
                            "Real-Debrid and AllDebrid don't tell apps what's cached, so with only those, set yours up on the add-on's page and use that link. Either way, link your debrid in ValFlix too.",
                        color = VF.TextFaint, fontSize = l.small, modifier = Modifier.padding(8.dp),
                    )
                }
                val addons = s.customAddons()
                addons.forEachIndexed { index, url ->
                    item(key = "addon:$url") {
                        val named by androidx.compose.runtime.produceState<String?>(null, url) { value = s.addonName(url) }
                        val title = named ?: url.removePrefix("https://").removePrefix("http://").substringBefore("/")
                        // On or Off, not "Edit": OK opens the add-on's menu (edit, move, turn off, remove).
                        val on = s.isAddonOn(url)
                        SettingRow(title, if (on) "On" else "Off", detail = url.take(70), dimmed = !on) {
                            val edit = SettingsDialog.Input("Edit add-on", "Change the add-on's link (ending in manifest.json; stremio:// links work too).", "$url/manifest.json", long = true) { changed ->
                                if (!changed.startsWith("http") && !changed.startsWith("stremio://")) "That doesn't look like an add-on link."
                                else {
                                    val base = com.adamsbuilds.valflix.scrape.Scrapers.normalizeBase(changed)
                                    // Same place in the list; the old name is looked up again from the new link.
                                    s.setCustomAddons(s.customAddons().map { if (it == url) base else it })
                                    s.addonName(base)
                                    null
                                }
                            }
                            // The add-on's order is the order its sources are searched and listed in.
                            val moves = buildList {
                                if (index > 0) add("up" to "Move up")
                                if (index < addons.lastIndex) add("down" to "Move down")
                            }
                            val toggle = if (on) "off" to "Turn off" else "on" to "Turn on"
                            open(SettingsDialog.Choice(title, listOf("edit" to "Edit link", toggle) + moves + listOf("remove" to "Remove"), "") { pick ->
                                when (pick) {
                                    "edit" -> DialogChain.next = edit
                                    "on", "off" -> s.setAddonOn(url, pick == "on")
                                    "up", "down" -> {
                                        val list = s.customAddons().toMutableList()
                                        val at = list.indexOf(url)
                                        val to = if (pick == "up") at - 1 else at + 1
                                        if (at >= 0 && to in list.indices) { list[at] = list[to]; list[to] = url; s.setCustomAddons(list) }
                                    }
                                    // Its name and the start of its link: long links (with the add-on's settings in them) would push the button off screen.
                                    "remove" -> DialogChain.next = SettingsDialog.Confirm(
                                        "Remove add-on?",
                                        "$title\n" + url.removePrefix("https://").removePrefix("http://").let { if (it.length > 60) it.take(60) + "…" else it },
                                        "Remove",
                                    ) { s.setCustomAddons(s.customAddons() - url) }
                                }
                            })
                        }
                    }
                }
                item(key = "addon:add") {
                    SettingRow("Add an add-on", "", detail = "Paste a Stremio-compatible add-on link. Direct links from add-ons play without a debrid") {
                        open(SettingsDialog.Input("Add an add-on", "Paste the add-on's manifest link (ending in manifest.json; stremio:// links work too).", "") { url ->
                            if (!url.startsWith("http") && !url.startsWith("stremio://")) "That doesn't look like an add-on link."
                            else { s.setCustomAddons(s.customAddons() + url); s.addonName(com.adamsbuilds.valflix.scrape.Scrapers.normalizeBase(url)); null }
                        })
                    }
                }
                header("Torrent indexers")
                val tz = s.torrents
                item(key = "tzn:on") {
                    SettingRow(
                        "Search torrent indexers", if (tz.enabled) "On" else "Off",
                        detail = "Your own Jackett or Prowlarr (Torznab); torrents play through your debrid",
                    ) { tz.enabled = !tz.enabled }
                }
                // (With searching off, one that checks what's cached still shows: that goes on working.)
                tz.indexers().filter { tz.enabled || tz.checks(it.slot) }.forEach { ix ->
                    item(key = "tzn:${ix.slot}") {
                        SettingRow(
                            if (ix.configured) ix.name else "Torrent indexer ${ix.slot}",
                            when { !ix.configured -> "Add"; ix.on && tz.enabled -> "On"; else -> "Off" },
                            detail = if (ix.configured) ix.url.removePrefix("https://").removePrefix("http://").take(70) else "Jackett or Prowlarr: its Torznab feed address",
                        ) {
                            val add = SettingsDialog.Input(
                                "Torrent indexer ${ix.slot} address",
                                "The Torznab feed address from Jackett or Prowlarr, e.g. http://192.168.1.10:9117/api/v2.0/indexers/all/results/torznab",
                                ix.url,
                            ) { url ->
                                if (!url.trim().startsWith("http")) "Enter the address, starting with http:// or https://" else {
                                    DialogChain.next = SettingsDialog.Input("Torrent indexer ${ix.slot} API key", "Shown in Jackett or Prowlarr's settings (leave empty if it has none).", ix.key) { key ->
                                        tz.test(url, key) ?: run {
                                            tz.save(ix.slot, tz.nameFor(url, ix.slot), url, key)
                                            null
                                        }
                                    }
                                    null
                                }
                            }
                            if (!ix.configured) open(add)
                            else open(SettingsDialog.Choice(ix.name, listOf("toggle" to if (ix.on) "Turn off" else "Turn on", "edit" to "Change address or key", "remove" to "Remove"), "") { pick ->
                                when (pick) {
                                    "toggle" -> tz.setOn(ix.slot, !ix.on)
                                    "edit" -> DialogChain.next = add
                                    "remove" -> tz.remove(ix.slot)
                                }
                            })
                        }
                    }
                    if (ix.configured && tz.checker(ix.slot) != null) item(key = "tzn:${ix.slot}:check") {
                        val on = tz.checks(ix.slot)
                        SettingRow(
                            "${ix.name}: check what's cached", if (on) "On" else "Off",
                            detail = "Marks what's cached on Real-Debrid and AllDebrid, whichever source it's from. Works even with this indexer off",
                        ) {
                            if (on) tz.setChecks(ix.slot, false)
                            else open(SettingsDialog.Confirm(
                                "Check what's cached with ${ix.name}?",
                                "Real-Debrid and AllDebrid don't say what they have cached, so ValFlix will ask this server after each search. " +
                                    "It needs to see your subscription, so your Real-Debrid sign-in and AllDebrid key are sent to ${com.adamsbuilds.valflix.servers.ServerAddress.host(ix.url)}, for the ones you've linked. Only turn this on for a server you trust.",
                                "Turn on",
                            ) { tz.setChecks(ix.slot, true) })
                        }
                    }
                }
                header("Easynews")
                val en = s.easynews
                item(key = "en:account") {
                    SettingRow(
                        "Easynews account", if (en.configured) en.user else "Not set",
                        detail = "Plays straight from Easynews, no debrid needed",
                    ) {
                        if (!en.configured) {
                            open(SettingsDialog.Input("Easynews username", "Your Easynews username.", "") { user ->
                                if (user.isBlank()) "Enter your username." else {
                                    DialogChain.next = SettingsDialog.Input("Easynews password", "The password for $user.", "") { pass ->
                                        en.test(user, pass) ?: run { en.signIn(user, pass); null }
                                    }
                                    null
                                }
                            })
                        } else open(SettingsDialog.Confirm("Sign out of Easynews?", "ValFlix will forget ${en.user}'s sign-in.", "Sign out") { en.signOut() })
                    }
                }
                if (en.configured) item(key = "en:on") {
                    SettingRow("Search Easynews", if (en.enabled) "On" else "Off") { en.enabled = !en.enabled }
                }
                header("Usenet")
                val un = s.usenet
                item(key = "nzb:on") {
                    SettingRow(
                        "Search Usenet", if (un.enabled) "On" else "Off",
                        detail = "Through your Newznab indexers; plays through TorBox (TorBox Pro)",
                    ) { un.enabled = !un.enabled }
                }
                if (un.enabled) un.indexers().forEach { ix ->
                    item(key = "nzb:${ix.slot}") {
                        SettingRow(
                            if (ix.configured) ix.name else "Indexer ${ix.slot}",
                            when { !ix.configured -> "Add"; ix.on -> "On"; else -> "Off" },
                            detail = if (ix.configured) ix.url.removePrefix("https://") else "Any Newznab indexer (or NZBHydra2, Prowlarr)",
                        ) {
                            val add = SettingsDialog.Input("Indexer ${ix.slot} address", "The indexer's address, e.g. https://indexer.example.com", ix.url) { url ->
                                if (!url.startsWith("http")) "Enter the address, starting with https://" else {
                                    DialogChain.next = SettingsDialog.Input("Indexer ${ix.slot} API key", "Find it in your account on the indexer's site.", ix.key) { key ->
                                        un.test(url, key) ?: run {
                                            val guess = runCatching { java.net.URI(url).host.removePrefix("api.").removePrefix("www.").substringBefore('.') }
                                                .getOrNull()?.replaceFirstChar { it.uppercase() } ?: "Indexer ${ix.slot}"
                                            un.save(ix.slot, ix.name.takeIf { ix.configured } ?: guess, url, key)
                                            null
                                        }
                                    }
                                    null
                                }
                            }
                            if (!ix.configured) open(add)
                            else open(SettingsDialog.Choice(ix.name, listOf("toggle" to if (ix.on) "Turn off" else "Turn on", "edit" to "Change address or key", "remove" to "Remove"), "") { pick ->
                                when (pick) {
                                    "toggle" -> un.setOn(ix.slot, !ix.on)
                                    "edit" -> DialogChain.next = add
                                    "remove" -> un.remove(ix.slot)
                                }
                            })
                        }
                    }
                }
                item(key = "sc:timeout") {
                    val opts = listOf(10, 15, 20, 30, 45)
                    SettingRow("Search timeout", "${prefs.scrapeTimeout} seconds") {
                        prefs.scrapeTimeout = opts[(opts.indexOf(prefs.scrapeTimeout) + 1).mod(opts.size)]
                    }
                }
            }
            3 -> serversSection(this, graph, context, open)
            4 -> {
                header("Order")
                item(key = "p:sort") {
                    val names = listOf("Quality, then size", "Size", "Seeders")
                    SettingRow("Sort by", names[prefs.sortMode.coerceIn(0, 2)]) { prefs.sortMode = (prefs.sortMode + 1) % 3 }
                }
                item(key = "p:priority") {
                    val order = prefs.servicePriority
                    val names = graph.sources.services().map { it.second }
                    SettingRow(
                        "Service priority",
                        if (order.isEmpty()) "Not set" else names.take(3).joinToString(" › ") + if (names.size > 3) " …" else "",
                        detail = "Order your debrids, Easynews and Usenet. Ranks sources of the same quality, and picks which debrid plays a source cached on several",
                    ) { open(SettingsDialog.Priority) }
                }
                item(key = "p:prio_audio") {
                    val order = prefs.audioPriority
                    SettingRow(
                        "Audio priority", if (order.isEmpty()) "Off" else SortPriority.names(order, SortPriority.AUDIO).take(3).joinToString(" › "),
                        detail = "Within a quality, sources with the audio you put first come first",
                    ) {
                        open(SettingsDialog.Order("Audio priority", "Top first: within each quality, sources with this audio come first. Reset turns it off.", SortPriority.AUDIO, prefs.audioPriority) { prefs.audioPriority = it })
                    }
                }
                item(key = "p:prio_codec") {
                    val order = prefs.codecPriority
                    SettingRow(
                        "Video codec priority", if (order.isEmpty()) "Off" else SortPriority.names(order, SortPriority.CODEC).joinToString(" › "),
                        detail = "After audio: sources in the video codec you put first come first",
                    ) {
                        open(SettingsDialog.Order("Video codec priority", "Top first: after audio, sources in this codec come first. Put AV1 last if your device struggles with it. Reset turns it off.", SortPriority.CODEC, prefs.codecPriority) { prefs.codecPriority = it })
                    }
                }
                item(key = "p:prio_hdr") {
                    val order = prefs.hdrPriority
                    SettingRow(
                        "HDR priority", if (order.isEmpty()) "Off" else SortPriority.names(order, SortPriority.HDR).joinToString(" › "),
                        detail = "After audio and codec: Dolby Vision, HDR10+, HDR10 or SDR first",
                    ) {
                        open(SettingsDialog.Order("HDR priority", "Top first: after audio and codec, sources with this picture come first. Reset turns it off.", SortPriority.HDR, prefs.hdrPriority) { prefs.hdrPriority = it })
                    }
                }
                item(key = "p:imax") {
                    SettingRow(
                        "Prefer IMAX", if (prefs.preferImax) "On" else "Off",
                        detail = "Within a quality, copies with IMAX in their name come first, before audio, codec and HDR. Only when sorting by quality",
                    ) { prefs.preferImax = !prefs.preferImax }
                }
                item(key = "p:group") {
                    SettingRow(
                        "Group sources", if (prefs.groupSources) "On" else "Off",
                        detail = if (prefs.groupSources) "One row per release, listing every debrid that has it"
                        else "One row per debrid, so you choose which one plays it",
                    ) { prefs.groupSources = !prefs.groupSources }
                }
                header("What's shown")
                note(
                    "addon_filters",
                    "Add-ons set up with their own filters (quality, size, a few results each) filter first, then these " +
                        "settings filter what's left, so the stricter of the two wins. Filter in one place: set the add-ons " +
                        "up loosely and use these, or the other way round.",
                )
                item(key = "p:size_movie") {
                    val opts = listOf("" to "No limit") + listOf("2", "4", "6", "8", "10", "15", "20", "30", "40", "60", "80").map { it to "$it GB" }
                    val cur = prefs.str("size.movie_max")
                    SettingRow("Max size for movies", opts.firstOrNull { it.first == cur }?.second ?: "No limit", detail = "Bigger sources are hidden") {
                        open(SettingsDialog.Choice("Max size for movies", opts, cur) { prefs.set("size.movie_max", it) })
                    }
                }
                item(key = "p:size_ep") {
                    val opts = listOf("" to "No limit") + listOf("0.5", "1", "1.5", "2", "3", "4", "5", "8", "10", "15").map { it to "$it GB" }
                    val cur = prefs.str("size.episode_max")
                    SettingRow("Max size for episodes", opts.firstOrNull { it.first == cur }?.second ?: "No limit", detail = "Bigger sources are hidden") {
                        open(SettingsDialog.Choice("Max size for episodes", opts, cur) { prefs.set("size.episode_max", it) })
                    }
                }
                item(key = "p:avoid") {
                    val cur = prefs.avoidWords
                    SettingRow(
                        "Avoid releases with these words", cur.ifBlank { "None" },
                        detail = "Releases whose names contain any of these go to the bottom of the list and Autoplay never picks them. " +
                            "Separate words with commas, e.g. RuDub, HDCAM. Releases whose audio is only in other languages (Rus, VF, iTA…) already go to the bottom",
                    ) {
                        open(SettingsDialog.Input("Avoid releases with these words", "Words or release names, separated by commas. Leave empty for none.", cur, long = true) { v ->
                            prefs.set("sources.avoid_words", AvoidWords.parse(v).joinToString(", ")); null
                        })
                    }
                }
                item(key = "p:uncached") {
                    SettingRow("Hide uncached sources", if (prefs.hideUncached) "On" else "Off", detail = "On: only sources your linked debrids can play right away") { prefs.hideUncached = !prefs.hideUncached }
                }
                item(key = "p:best") {
                    val opts = listOf(0, 3, 5, 10)
                    val cur = prefs.perQuality
                    SettingRow(
                        "Best of each quality", if (cur == 0) "Off" else "Best $cur",
                        detail = "Shows only the best few of each quality (4K, 1080p…); the rest go under \"Hidden by settings\"",
                    ) { prefs.perQuality = opts[(opts.indexOf(cur) + 1).mod(opts.size)] }
                }
                item(key = "p:3d") {
                    SettingRow("Show 3D releases", if (prefs.show3d) "On" else "Off", detail = "Off: 3D (SBS, Top-and-Bottom) files go under \"Hidden by settings\"") { prefs.show3d = !prefs.show3d }
                }
                item(key = "p:trailers") {
                    SettingRow("Show trailers", if (prefs.showTrailers) "On" else "Off", detail = "Off: trailers, teasers, featurettes and samples go under \"Hidden by settings\"") { prefs.showTrailers = !prefs.showTrailers }
                }
                header("Show these qualities")
                Release.QUALITY_ORDER.forEach { q ->
                    item(key = "q:$q") {
                        SettingRow(q, if (prefs.qualityEnabled(q)) "Shown" else "Hidden") { prefs.setQualityEnabled(q, !prefs.qualityEnabled(q)) }
                    }
                }
                header("Debrid cloud")
                item(key = "p:cloud") {
                    SettingRow(
                        "Scrape debrid cloud", if (prefs.cloudScrape) "On" else "Off",
                        detail = "Looks in your own debrid accounts first: a match goes to the top (Autoplay plays it at once), each gets a row in Library, and what's in them gets a cloud on its card",
                    ) {
                        prefs.cloudScrape = !prefs.cloudScrape
                        UiCache.clear()
                        if (prefs.cloudScrape) graph.sources.cloud.refreshMarks(graph.tmdb)
                    }
                }
                if (prefs.cloudScrape) {
                    graph.debrids.filter { it.linked && it.hasCloud }.forEach { d ->
                        item(key = "p:cloud:${d.id}") {
                            SettingRow("   ${d.name} cloud", if (prefs.cloudOn(d.id)) "On" else "Off", detail = "Search it, and show its row in Library") {
                                prefs.setCloudOn(d.id, !prefs.cloudOn(d.id))
                                UiCache.clear()
                            }
                        }
                    }
                    item(key = "p:cloud_packs") {
                        SettingRow(
                            "   Add packs to cloud", if (prefs.cloudAddPacks) "On" else "Off",
                            detail = "A season or show pack you play is kept in that debrid's cloud, so the next episodes come from there. Autoplay picks the fullest one when packs are otherwise alike",
                        ) { prefs.cloudAddPacks = !prefs.cloudAddPacks }
                    }
                    if (prefs.cloudAddPacks) item(key = "p:cloud_packs_remove") {
                        SettingRow(
                            "   Remove finished packs", if (prefs.cloudRemovePacks) "On" else "Off",
                            detail = "A pack ValFlix added is removed from the cloud a day after you've watched all of it, once the season is over. Packs you added yourself stay",
                        ) { prefs.cloudRemovePacks = !prefs.cloudRemovePacks }
                    }
                }
                item(key = "p:cloud_notify") {
                    val on = prefs.bool(com.adamsbuilds.valflix.debrid.CloudWatch.SETTING, true)
                    SettingRow(
                        "Tell me when cloud downloads finish", if (on) "On" else "Off",
                        detail = "Something sent to a debrid cloud before it was cached: a window in ValFlix when it's ready to play " +
                            "(after playback, never during it), or a notification when ValFlix is closed",
                    ) {
                        prefs.set(com.adamsbuilds.valflix.debrid.CloudWatch.SETTING, !on)
                        if (on) com.adamsbuilds.valflix.debrid.CloudWatch.clear(context, prefs)
                    }
                }
            }
            5 -> {
                header("Player")
                item(key = "p:player") {
                    val with = PlayerApps.chosen(context, prefs)
                    SettingRow(
                        "Player", when (with) { is PlayWith.App -> with.app.name; PlayWith.Ask -> "Ask each time"; PlayWith.ValFlix -> "ValFlix" },
                        detail = "Plays everything in the app you pick, and keeps your place if that app says where you stopped. Kodi closes when the video ends, to bring you back here",
                    ) {
                        val apps = PlayerApps.installed(context)
                        open(SettingsDialog.Choice(
                            "Player", listOf(PlayerApps.OWN to "ValFlix") + apps.map { it.pkg to it.name } + (PlayerApps.ASK to "Ask each time"),
                            when (with) { is PlayWith.App -> with.app.pkg; PlayWith.Ask -> PlayerApps.ASK; PlayWith.ValFlix -> PlayerApps.OWN },
                        ) { PlayerApps.set(prefs, it) })
                    }
                }
                header("Autoplay")
                item(key = "p:auto") {
                    SettingRow("Autoplay", if (prefs.autoplay) "On" else "Off", detail = "Plays the best source; if one fails it quietly moves on to the next") { prefs.autoplay = !prefs.autoplay }
                }
                // Autoplay's own limits: it plays within these, while the list (and Choose source) can still show more.
                if (prefs.autoplay) {
                    item(key = "p:auto_q") {
                        val opts = listOf("" to "Any quality", "4K" to "4K", "1080p" to "1080p", "720p" to "720p", "SD" to "SD")
                        val cur = prefs.autoplayMaxQuality
                        SettingRow("   Autoplay: highest quality", opts.firstOrNull { it.first == cur }?.second ?: "Any quality", detail = "Autoplay picks nothing above this; you can still choose a higher one from the list") {
                            open(SettingsDialog.Choice("Autoplay: highest quality", opts, cur) { prefs.autoplayMaxQuality = it })
                        }
                    }
                    item(key = "p:auto_movie") {
                        val opts = listOf("" to "No limit") + listOf("2", "4", "6", "8", "10", "15", "20", "30", "40", "60").map { it to "$it GB" }
                        val cur = prefs.str("autoplay.size_movie")
                        SettingRow("   Autoplay: max size for movies", opts.firstOrNull { it.first == cur }?.second ?: "No limit", detail = "Bigger movies aren't autoplayed, but still show in the list") {
                            open(SettingsDialog.Choice("Autoplay: max size for movies", opts, cur) { prefs.set("autoplay.size_movie", it) })
                        }
                    }
                    item(key = "p:auto_ep") {
                        val opts = listOf("" to "No limit") + listOf("0.5", "1", "1.5", "2", "3", "4", "5", "8", "10").map { it to "$it GB" }
                        val cur = prefs.str("autoplay.size_episode")
                        SettingRow("   Autoplay: max size for episodes", opts.firstOrNull { it.first == cur }?.second ?: "No limit", detail = "Bigger episodes aren't autoplayed, but still show in the list") {
                            open(SettingsDialog.Choice("Autoplay: max size for episodes", opts, cur) { prefs.set("autoplay.size_episode", it) })
                        }
                    }
                }
                if (prefs.autoplay) item(key = "p:auto_better") {
                    SettingRow(
                        "   Wait for a better match", if (prefs.autoplayWaitBetter) "On" else "Off",
                        detail = if (prefs.autoplayWaitBetter) "Your cloud and server copies play right away only when they match your top quality, priorities and Prefer IMAX. Otherwise Autoplay checks every source first, which takes longer"
                        else "Your cloud and server copies play right away, without checking whether another source has a better one",
                    ) { prefs.autoplayWaitBetter = !prefs.autoplayWaitBetter }
                }
                item(key = "p:remember") {
                    SettingRow("Resume with the same source", if (prefs.rememberSource) "On" else "Off", detail = "When you come back to something you started, plays the same file as last time, without waiting for the search") { prefs.rememberSource = !prefs.rememberSource }
                }
                header("While watching")
                item(key = "p:skip") {
                    SettingRow("Skip intro button", if (prefs.skipIntroButton) "On" else "Off", detail = "Offers Skip Intro / Skip Recap when the intro databases know where they are") { prefs.skipIntroButton = !prefs.skipIntroButton }
                }
                item(key = "p:next") {
                    SettingRow("Next episode", if (prefs.nextEpisodeCountdown) "On" else "Off", detail = "Counts down to the next episode when the credits start (or near the end) and gets its sources ready early") { prefs.nextEpisodeCountdown = !prefs.nextEpisodeCountdown }
                }
                if (prefs.nextEpisodeCountdown) item(key = "p:still") {
                    val n = prefs.stillWatchingAfter
                    SettingRow(
                        "Are you still watching?", if (n <= 0) "Never ask" else "After $n episodes",
                        detail = "Asks before playing on after this many episodes in a row with no button pressed",
                    ) {
                        // Cycles 2, 3, 4, 5, Never.
                        prefs.stillWatchingAfter = when (n) { 2 -> 3; 3 -> 4; 4 -> 5; 5 -> 0; else -> 2 }
                    }
                }
                item(key = "p:content_warnings") {
                    SettingRow(
                        "Content warnings at the start", if (prefs.contentWarnings) "On" else "Off",
                        detail = "For a few seconds as something starts, its age rating and what's in it (violence, language, sex & nudity…, from IMDb's Parents Guide) show in the top left",
                    ) { prefs.contentWarnings = !prefs.contentWarnings }
                }
                if (prefs.contentWarnings) item(key = "p:content_warnings_time") {
                    val opts = (5..10).map { "${it}000" to "$it seconds" }
                    val cur = prefs.contentWarningsMs.toString()
                    SettingRow("   How long they stay up", opts.firstOrNull { it.first == cur }?.second ?: "7 seconds", detail = "Bringing up the controls still hides them straight away") {
                        open(SettingsDialog.Choice("How long they stay up", opts, cur) { prefs.set("play.content_warnings_ms", it) })
                    }
                }
                item(key = "p:trailer_q") {
                    val opts = listOf("auto" to "Auto", "1080" to "1080p", "720" to "720p", "480" to "480p", "360" to "360p")
                    val cur = prefs.trailerQuality
                    SettingRow("Trailer quality", opts.firstOrNull { it.first == cur }?.second ?: "Auto", detail = "The highest quality trailers play at. Auto goes by your connection speed") {
                        open(SettingsDialog.Choice("Trailer quality", opts, cur) { prefs.set("play.trailer_q", it) })
                    }
                }
                header("Advanced")
                item(key = "p:engine") {
                    val opts = listOf("backup" to "When needed", "exo_only" to "Never", "mpv" to "Always")
                    val cur = prefs.playerEngine
                    SettingRow("Backup player", opts.firstOrNull { it.first == cur }?.second ?: opts[0].second, detail = "The backup player (mpv) takes over when the TV can't decode a video (10-bit H.264 anime, VC-1, ...), decoding it in software. Needs Android 8 or later") {
                        open(SettingsDialog.Choice("Backup player", opts, cur) { prefs.set("play.engine", it) })
                    }
                }
                item(key = "p:buffer") {
                    val opts = listOf("standard" to "Standard", "large" to "Large", "xl" to "Extra large")
                    val cur = prefs.bufferSize
                    SettingRow("Buffer size", opts.firstOrNull { it.first == cur }?.second ?: "Standard", detail = "How far ahead the player loads. Larger rides out Wi-Fi dips on big 4K files but uses more memory (kept within what this device allows)") {
                        open(SettingsDialog.Choice("Buffer size", opts, cur) { prefs.set("play.buffer", it) })
                    }
                }
            }
            6 -> {
                header("Your sound")
                item(key = "s:listening") {
                    val cur = Listening.of(prefs.listeningOn)
                    SettingRow("Listening on", cur.label, detail = cur.detail) {
                        open(SettingsDialog.Choice("What do you listen on?", Listening.entries.map { it.key to it.label }, cur.key) { prefs.set("play.listening", it) })
                    }
                }
                item(key = "s:mode") {
                    val cur = SoundMode.of(prefs.soundMode)
                    SettingRow("Sound", cur.label, detail = "${cur.detail}. You can also change it while watching, in the player's Audio panel") {
                        open(SettingsDialog.Choice("Sound", SoundMode.entries.map { it.key to it.label }, cur.key) { prefs.soundMode = it })
                    }
                }
                header("Audio language")
                item(key = "p:audio") {
                    val opts = listOf("" to "File's default track") + LANGUAGES
                    val cur = prefs.audioLanguage
                    SettingRow("Audio language", opts.firstOrNull { it.first == cur }?.second ?: cur, detail = "Picked automatically when a file has more than one") {
                        open(SettingsDialog.Choice("Audio language", opts, cur) { prefs.set("play.audio_lang", it) })
                    }
                }
                item(key = "p:audio2") {
                    val opts = listOf("" to "File's default track") + LANGUAGES
                    val cur = prefs.audioLanguage2
                    SettingRow("Second audio language", opts.firstOrNull { it.first == cur }?.second ?: cur, detail = "Used when a file doesn't have your first choice") {
                        open(SettingsDialog.Choice("Second audio language", opts, cur) { prefs.set("play.audio_lang2", it) })
                    }
                }
                item(key = "p:anime_audio") {
                    val opts = listOf("" to "No preference", "dub" to "Prefer dub", "sub" to "Prefer sub")
                    val cur = prefs.animeAudio
                    SettingRow("Anime audio", opts.firstOrNull { it.first == cur }?.second ?: "No preference", detail = "Dub: your audio language, with DUB / DUAL sources first within each quality. Sub: original audio with subtitles. Nothing is hidden") {
                        open(SettingsDialog.Choice("Anime audio", opts, cur) { prefs.set("play.anime_audio", it) })
                    }
                }
                header("Subtitles")
                item(key = "p:subs") {
                    val opts = listOf("off" to "Off", "forced" to "Forced only (foreign-language parts)") + LANGUAGES
                    val cur = prefs.subtitleMode
                    SettingRow("Subtitles", opts.firstOrNull { it.first == cur }?.second ?: cur, detail = "You can still switch them on or off from the player") {
                        open(SettingsDialog.Choice("Subtitles", opts, cur) { prefs.set("play.sub_mode", it) })
                    }
                }
                item(key = "p:sub_size") {
                    val sizes = com.adamsbuilds.valflix.player.SubtitleSize.entries
                    val cur = com.adamsbuilds.valflix.player.SubtitleSize.of(prefs.subtitleSize)
                    SettingRow("Subtitle text size", cur.label, detail = "You can also change it while watching, in the player's Subtitles panel") {
                        open(SettingsDialog.Choice("Subtitle text size", sizes.map { it.key to it.label }, cur.key) { prefs.subtitleSize = it })
                    }
                }
                item(key = "p:foreign_subs") {
                    val opts = listOf("" to "Off") + LANGUAGES
                    val cur = prefs.foreignSubs
                    SettingRow("Subtitles for foreign audio", opts.firstOrNull { it.first == cur }?.second ?: cur, detail = "When the audio playing isn't your language, full subtitles in this language come on. Otherwise the Subtitles setting above applies") {
                        open(SettingsDialog.Choice("Subtitles for foreign audio", opts, cur) { prefs.set("play.foreign_subs", it) })
                    }
                }
                item(key = "p:subs_auto") {
                    SettingRow(
                        "Auto-fetch subtitles", if (prefs.subsAuto) "On" else "Off",
                        detail = "When the subtitles you want (either setting above) aren't in the file, the best match downloads from OpenSubtitles. You can always search under Audio & Subtitles while playing",
                    ) { prefs.subsAuto = !prefs.subsAuto }
                }
                header("Your picture")
                item(key = "s:hdr") {
                    SettingRow(
                        "HDR", if (prefs.noHdr) "My TV doesn't do HDR" else "Automatic",
                        detail = "On a TV without HDR, HDR movies can look dark or washed out. This puts ordinary (SDR) sources first within each quality",
                    ) { prefs.set("play.hdr", if (prefs.noHdr) "auto" else "none") }
                }
                item(key = "p:dv") {
                    SettingRow(
                        "Dolby Vision", if (prefs.dolbyVision == "hdr10") "Play as HDR10" else "Automatic",
                        detail = "Automatic: Dolby Vision this TV can't do (profile 7 remuxes on many TVs) plays its HDR10 picture so colours stay right. Play as HDR10: always, for TVs that show Dolby Vision wrong (not possible for profile 5)",
                    ) { prefs.dolbyVision = if (prefs.dolbyVision == "hdr10") "auto" else "hdr10" }
                }
                item(key = "p:fps") {
                    SettingRow("Match frame rate", if (prefs.matchFrameRate) "On" else "Off", detail = "Switches the TV to the video's frame rate (24p, 25p, …) for smoother motion; the screen may go black for a moment") { prefs.matchFrameRate = !prefs.matchFrameRate }
                }
                header("What ValFlix sees")
                item(key = "s:sees_sound") {
                    val said = remember(version) { Listening.on = Listening.of(prefs.listeningOn); SoundSystem.check(context, log = false) }
                    SettingRow("Sound this device takes", said, below = true, detail = "What the device reports for whatever it's plugged into. Some boxes always say 8 channels") {}
                }
                item(key = "s:sees_screen") {
                    val said = remember(version) { SoundSystem.screen(context) }
                    SettingRow("Screen", said, below = true, detail = "The largest picture and the HDR kinds this device says the TV shows") {}
                }
                header("Advanced")
                item(key = "p:audiodec") {
                    val opts = listOf("device" to "Prefer the TV's", "app" to "Prefer ValFlix's (FFmpeg)", "device_only" to "TV's only")
                    val cur = prefs.audioDecoders
                    SettingRow("Audio decoders", opts.firstOrNull { it.first == cur }?.second ?: opts[0].second, detail = "Which decoders play the sound. The TV's keep Dolby/DTS passthrough to a receiver; ValFlix's play formats the TV can't. If the sound fails, ValFlix tries the other one by itself") {
                        open(SettingsDialog.Choice("Audio decoders", opts, cur) { prefs.set("play.audio_decoders", it) })
                    }
                }
            }
            7 -> {
                header("Layout")
                item(key = "ui:style") {
                    val style = prefs.visualStyle
                    val name = VISUAL_STYLES.firstOrNull { it.first == style }?.second ?: "Auto"
                    SettingRow(
                        "Visual Style", name,
                        detail = "Auto picks from the device. Android TV is the remote layout; Touch Device is the phone and tablet layout. For boxes that run plain Android",
                    ) {
                        open(SettingsDialog.Choice("Visual Style", VISUAL_STYLES, style) {
                            if (it != prefs.visualStyle) {
                                prefs.visualStyle = it
                                com.adamsbuilds.valflix.core.AppLog.i("ui", "visual style: $it")
                            }
                        })
                    }
                }
                if (l.isTv) item(key = "ui:clock") {
                    val on = prefs.clock
                    SettingRow("Clock", if (on) "On" else "Off", detail = "The time in the top right, on the main screens and with the player's controls") { prefs.set("ui.clock", !on) }
                }
                header("Rows on each screen")
                item(key = "anime_tab") {
                    SettingRow(
                        "Anime tab", if (prefs.animeTab) "Shown" else "Hidden",
                        detail = "Anime gets its own tab after TV Shows and is kept out of Movies and TV Shows. Hidden, anime goes back to Movies and TV Shows",
                    ) {
                        prefs.animeTab = !prefs.animeTab
                        UiCache.clear()
                    }
                }
                Section.entries.forEach { sec ->
                    item(key = "rows:${sec.key}") {
                        val shown = remember(sec, version) { Rows.layout(graph, sec).count { it.second } }
                        SettingRow("${sec.label} rows", "$shown shown", detail = "Choose which rows ${sec.label} shows and their order") {
                            open(SettingsDialog.RowsEditor(sec))
                        }
                    }
                }
                item(key = "rows:restore") {
                    SettingRow("Restore all rows", "", detail = "Every screen's rows back to ValFlix's defaults: which are shown and their order") {
                        open(SettingsDialog.Confirm(
                            "Restore all rows?",
                            "Home, Movies, TV Shows, Anime and Library go back to ValFlix's default rows and order. Your favorites, lists and watch history aren't touched.",
                            "Restore",
                        ) { Rows.resetAll(prefs) })
                    }
                }
                item(key = "a:cache") {
                    SettingRow("Refresh home rows", "", detail = "Reloads TMDb and account rows") {
                        UiCache.clear()
                        // The watch provider's lists too, not the ones kept from a while ago.
                        Rows.invalidatePersonal()
                        Toast.makeText(context, "Rows will reload", Toast.LENGTH_SHORT).show()
                    }
                }
                item(key = "u:hidden") {
                    val n = prefs.hiddenTitles.size
                    SettingRow("Hidden titles", if (n == 0) "None" else "$n hidden", detail = "Titles you hid from your rows (hold OK on a card › Hide from Home). Pick one to show it again") {
                        open(SettingsDialog.Hidden)
                    }
                }
                header("Search")
                item(key = "search:clear") {
                    val n = prefs.recentSearches().size
                    SettingRow("Clear search history", if (n == 0) "Empty" else "$n saved", detail = "Recent searches shown under the search box") {
                        if (n > 0) open(SettingsDialog.Confirm("Clear search history?", "Your $n recent searches will be removed.", "Clear") { prefs.clearRecentSearches() })
                    }
                }
                header("Not out yet")
                item(key = "ui:hide_unaired") {
                    val hide = prefs.hideUnairedEpisodes
                    SettingRow(
                        "Unaired episodes", if (hide) "Hidden" else "Shown",
                        detail = "Episodes still to come, in a show's episode list",
                    ) { prefs.set("ui.hide_unaired_episodes", !hide) }
                }
                header("Cards")
                item(key = "ui:size") {
                    val big = prefs.cardBig
                    SettingRow("Card size", if (big) "Large" else "Small (more per row)", detail = "How many titles fit across the screen") { prefs.set("ui.card_big", !big) }
                }
                item(key = "ui:posters") {
                    val posters = prefs.bool("ui.posters", false)
                    SettingRow("Card style", if (posters) "Posters" else "Landscape", detail = "Posters fit even more titles per row") { prefs.set("ui.posters", !posters) }
                }
                if (prefs.bool("ui.posters", false)) item(key = "ui:poster_titles") {
                    val hidden = prefs.posterTitlesHidden
                    SettingRow("Titles under posters", if (hidden) "Hidden" else "Shown", detail = "Hide the name under each poster for a cleaner look") {
                        prefs.set("ui.poster_titles_hidden", !hidden)
                    }
                }
                if (prefs.bool("ui.posters", false)) item(key = "ui:progress_cards") {
                    val wide = prefs.progressRowsLandscape
                    SettingRow(
                        "Continue Watching cards", if (wide) "Landscape" else "Posters, like other rows",
                        detail = "Continue Watching, Next Episode and Movies in Progress. Landscape shows the episode's picture",
                    ) { prefs.set("ui.progress_landscape", !wide) }
                }
                if (graph.mdblist.linked) {
                    header("Ratings")
                    item(key = "ui:ratings") {
                        val on = prefs.bool("ratings.mdblist", true)
                        SettingRow("Ratings from MDBList", if (on) "On" else "Off", detail = "IMDb, Rotten Tomatoes, Metacritic, Letterboxd and more on movie and show pages") {
                            prefs.set("ratings.mdblist", !on)
                        }
                    }
                    // One switch per source, shown while ratings are on (all start on, except Roger Ebert and MyAnimeList on new installs).
                    if (prefs.bool("ratings.mdblist", true)) {
                        com.adamsbuilds.valflix.accounts.RatingSources.ALL.forEach { (source, name) ->
                            item(key = "ui:rating:$source") {
                                val key = com.adamsbuilds.valflix.accounts.RatingSources.key(source)
                                val shown = prefs.bool(key, true)
                                SettingRow(
                                    "    $name", if (shown) "On" else "Off",
                                    detail = if (source == "tmdb") "Shown as an icon here instead of the ★ in the info line" else null,
                                ) { prefs.set(key, !shown) }
                            }
                        }
                    }
                }
            }
            else -> {
                header("ValFlix")
                item(key = "a:ver") { SettingRow("Version", com.adamsbuilds.valflix.update.Updater.versionLabel) {} }
                item(key = "a:changelog") {
                    SettingRow("Changelog", "Open") { open(SettingsDialog.Changelog) }
                }
                item(key = "a:gpl") {
                    SettingRow("Licence & credits", "Open", detail = "This product uses the TMDB API but is not endorsed or certified by TMDB") { open(SettingsDialog.Licence) }
                }
                item(key = "a:licences") {
                    SettingRow("Open-source licences", "Open") {
                        open(SettingsDialog.Confirm(
                            "Open-source licences",
                            "ValFlix's players use open-source software: Media3/ExoPlayer (Apache 2.0); the backup player mpv (LGPL 2.1+) " +
                                "with FFmpeg (LGPL 3+), libass (ISC), libplacebo and FriBidi (LGPL 2.1+), HarfBuzz, FreeType, fontconfig, " +
                                "libxml2, Lua, curl and mbedTLS; and dav1d (BSD). Audio formats the TV can't decode use Jellyfin's FFmpeg " +
                                "decoder for Media3 (Apache 2.0, FFmpeg LGPL). Trailers use NewPipe Extractor (GPL-3); QR codes ZXing " +
                                "(Apache 2.0); networking OkHttp (Apache 2.0). mpv and FFmpeg are built without their GPL parts and " +
                                "ship as separate libraries you may replace. Their source code and how ValFlix builds them: " +
                                "github.com/adamsbuilds/repo/blob/master/valflix/THIRD_PARTY.md",
                            "OK",
                        ) {})
                    }
                }
                item(key = "a:beta") {
                    val updater = graph.updater
                    var beta by remember { mutableStateOf(updater.betaEnabled) }
                    SettingRow(
                        "Receive Beta Versions", if (beta) "On" else "Off",
                        detail = "Get new versions of ValFlix early, for testing. Betas may have bugs",
                    ) {
                        if (!beta) {
                            beta = true
                            updater.betaEnabled = true
                            scope.launch {
                                val found = runCatching { updater.check(force = true) }.getOrNull()
                                if (found != null) open(SettingsDialog.Update)
                                else Toast.makeText(context, "Beta versions on. You'll get the next one when it's out.", Toast.LENGTH_LONG).show()
                            }
                        } else {
                            beta = false
                            updater.betaEnabled = false
                            if (com.adamsbuilds.valflix.update.Updater.isBetaBuild) scope.launch {
                                val official = runCatching { updater.latestOfficial() }.getOrNull()
                                if (official != null && official.versionCode > BuildConfig.VERSION_CODE) {
                                    open(SettingsDialog.Confirm(
                                        "Install the official version?",
                                        "You're on beta ${BuildConfig.VERSION_NAME}. Official ${official.versionName} is newer and can be installed now.",
                                        "Install",
                                    ) { updater.available = official; DialogChain.next = SettingsDialog.Update })
                                } else {
                                    open(SettingsDialog.Confirm(
                                        "Beta versions off",
                                        "You're on beta ${BuildConfig.VERSION_NAME}, which is newer than the official version" +
                                            (official?.let { " (${it.versionName})" } ?: "") +
                                            ". You'll stay on it until the next official version, which will install over it automatically.",
                                        "OK",
                                    ) {})
                                }
                            }
                        }
                    }
                }
                item(key = "a:update") {
                    var checking by remember { mutableStateOf(false) }
                    SettingRow("Check for updates", if (checking) "Checking…" else "", detail = "ValFlix also checks by itself each time it starts") {
                        if (!checking) scope.launch {
                            checking = true
                            val found = runCatching { graph.updater.check(force = true) }.getOrNull()
                            checking = false
                            if (found != null) open(SettingsDialog.Update)
                            else Toast.makeText(context, "You're on the latest version (${com.adamsbuilds.valflix.update.Updater.versionLabel}).", Toast.LENGTH_SHORT).show()
                        }
                    }
                }
                item(key = "a:log") {
                    var show by remember { mutableStateOf(false) }
                    SettingRow("Send log", "", detail = "Describe a problem and send it with ValFlix's log to the developer") { show = true }
                    if (show) SendLogDialog { show = false }
                }
                header("Backup")
                item(key = "b:save") {
                    SettingRow("Save a backup", "", detail = "Everything you've set up, sign-ins included, in a file on this device, locked with a password") { open(SettingsDialog.SaveBackup) }
                }
                item(key = "b:restore") {
                    SettingRow("Restore a backup", "", detail = "Puts a saved backup back. Replaces this device's settings") { open(SettingsDialog.RestoreBackup) }
                }
                header("Move to another device")
                item(key = "t:note") {
                    Text(
                        "Copy your settings, add-ons, indexers, rows, keys and resume points from one device to another. " +
                            "Start Receive on the new device, then Send on this one. It's encrypted so only the new device can open it.",
                        color = VF.TextFaint, fontSize = l.small, modifier = Modifier.padding(8.dp),
                    )
                }
                item(key = "t:send") {
                    SettingRow("Send settings", "", detail = "From this device to a new one: enter the code the new device shows") { open(SettingsDialog.SendSettings) }
                }
                item(key = "t:receive") {
                    SettingRow("Receive settings", "", detail = "On the new device: shows a code. Replaces this device's settings") { open(SettingsDialog.ReceiveSettings) }
                }
            }
        }
    } }
    }
}

private val VISUAL_STYLES = listOf(
    "auto" to "Auto",
    "tv" to "Android TV",
    "touch" to "Touch Device",
)

/** The first setting of the section on screen: where Right from the categories goes. */
class FirstSetting {
    val requester = androidx.compose.ui.focus.FocusRequester()
    var owner: Any? = null
    var attached = false
}
private val LocalFirstSetting = androidx.compose.runtime.staticCompositionLocalOf<FirstSetting?> { null }
