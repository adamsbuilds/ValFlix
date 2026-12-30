package com.adamsbuilds.valflix.servers

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import com.adamsbuilds.valflix.accounts.CodeStyle
import com.adamsbuilds.valflix.accounts.DeviceCode
import com.adamsbuilds.valflix.accounts.PollResult
import com.adamsbuilds.valflix.accounts.completeUrl
import com.adamsbuilds.valflix.core.AppLog
import com.adamsbuilds.valflix.core.Http
import com.adamsbuilds.valflix.core.Prefs
import com.adamsbuilds.valflix.core.intOrNull
import com.adamsbuilds.valflix.core.objects
import com.adamsbuilds.valflix.core.str
import com.adamsbuilds.valflix.scrape.ScrapeQuery
import com.adamsbuilds.valflix.scrape.Source
import com.adamsbuilds.valflix.scrape.StreamSub
import com.adamsbuilds.valflix.tmdb.MediaItem
import com.adamsbuilds.valflix.tmdb.MediaType
import com.adamsbuilds.valflix.tmdb.Tmdb
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * Your own media servers (Settings › My servers): Plex, Jellyfin and Emby.
 * - Their libraries are read once and kept on the device, matched to TMDb by the ids the servers have, so
 *   what's there gets its mark on cards and episodes.
 * - Picking a movie or episode asks them alongside the add-ons, and their files play straight from them.
 * - A server with several addresses is reached on the best one that answers: secure ones first, plain http only
 *   if you allow it. An address has to say it's that server before the sign-in is sent to it.
 * Plex is told what's playing and where it's at, as it expects of every player: a play it hears nothing about counts
 *   as paused, and one that's paused too long is ended ([checkIn]). With that, Plex keeps your place there too.
 *   Nothing else is written to a server.
 */
class MediaServers(private val prefs: Prefs) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val plex = PlexApi(::plexHeaders)
    private val jellyfin = JellyApi(ServerKind.JELLYFIN) { jellyHeaders(ServerKind.JELLYFIN, it) }
    private val emby = JellyApi(ServerKind.EMBY) { jellyHeaders(ServerKind.EMBY, it) }
    private fun api(s: Server): ServerApi = when (s.kind) { ServerKind.PLEX -> plex; ServerKind.JELLYFIN -> jellyfin; ServerKind.EMBY -> emby }

    // ---------------------------------------------------------------- What's set up

    /** Bumps when a server, its library or its state changes, so cards and Settings redraw. */
    var version by mutableIntStateOf(0)
        private set
    /** Bumps when a library changed, so the servers' rows load again. */
    var rows by mutableIntStateOf(0)
        private set

    @Volatile private var servers: List<Server> = load()

    init { servers.forEach { hide(it) } }

    private fun load(): List<Server> = runCatching { JSONArray(prefs.str("servers.list").ifBlank { "[]" }).objects().mapNotNull { Server.read(it) } }.getOrDefault(emptyList())

    /** The servers' addresses are shortened wherever a log would have them. */
    private fun hide(s: Server) = s.addresses.forEach { a -> ServerAddress.host(a.url).let { h -> AppLog.shorten(h, ServerAddress.mask(h)) } }

    private fun save(list: List<Server>) {
        servers = list
        list.forEach { hide(it) }
        prefs.set("servers.list", JSONArray(list.map { it.json() }).toString())
        version++
    }

    private fun put(s: Server) = synchronized(this) { save(servers.filter { it.id != s.id }.let { l -> val at = servers.indexOfFirst { it.id == s.id }; if (at < 0) l + s else l.toMutableList().apply { add(at, s) } }) }

    fun all(): List<Server> = servers
    fun get(id: String): Server? = servers.firstOrNull { it.id == id }
    fun active(): List<Server> = servers.filter { it.on && prefs.str(it.tokenKey).isNotBlank() }
    val any: Boolean get() = servers.any { it.on }
    val plexLinked: Boolean get() = prefs.str("plex.token").isNotBlank()

    /**
     * A server's own name, where its kind is shown beside it: yours if you gave it one. A Plex server always has it (an
     * account often has several); a Jellyfin or Emby one only when there are two of its kind, as it's mostly a PC's name.
     */
    fun shortName(s: Server): String = when {
        s.custom.isNotBlank() -> s.custom
        s.kind == ServerKind.PLEX || servers.count { it.kind == s.kind } > 1 -> s.name
        else -> ""
    }
    fun shortName(ref: ServerRef): String = get(ref.server)?.let { shortName(it) }.orEmpty()

    /** "Plex · Living Room", "Jellyfin". */
    fun label(s: Server): String = listOf(s.kind.label, shortName(s)).filter { it.isNotBlank() }.joinToString(" · ")

    /** What to call it in a sentence: "Living Room", "Jellyfin". */
    private fun called(s: Server): String = shortName(s).ifBlank { s.kind.label }

    /** Blank gives it its own name back. */
    fun rename(id: String, name: String) { get(id)?.let { put(it.copy(custom = name.trim().take(40))); rows++ } }

    /** Plain http addresses may be used (Settings › My servers). Off until you allow it. */
    var allowHttp: Boolean
        get() = prefs.bool("servers.http", false)
        set(v) { prefs.set("servers.http", v); best.clear(); problems.clear(); AppLog.i("servers", "addresses that aren't secure: ${if (v) "allowed" else "not used"}"); refresh(force = true) }

    fun setOn(id: String, on: Boolean) { get(id)?.let { put(it.copy(on = on)) }; rows++; if (on) refresh() }

    /** Which libraries are used. Changing them reads the library again. */
    fun setSkipped(id: String, skip: Set<String>) { get(id)?.let { put(it.copy(skip = skip)); scope.launch { read(it.copy(skip = skip), full = true, why = "libraries changed") } } }

    fun remove(id: String) {
        val s = get(id) ?: return
        val token = prefs.str(s.tokenKey)
        // Jellyfin and Emby end the sign-in; a Plex server's belongs to the account.
        if (s.kind != ServerKind.PLEX && token.isNotBlank()) s.addresses.firstOrNull()?.let { a ->
            scope.launch { Http.postJson(JellyApi.root(s.kind, a.url) + "/Sessions/Logout", "{}", jellyHeaders(s.kind, token), timeoutSec = 10) }
        }
        forget(s)
        synchronized(this) { save(servers.filter { it.id != id }) }
        prefs.remove(s.tokenKey)
        rows++
        AppLog.i("servers", "${s.name} (${s.kind.label}) removed")
    }

    private fun forget(s: Server) {
        libraries.remove(s.id); best.remove(s.id); problems.remove(s.id); found.remove(s.id)
        seasonsKept.keys.filter { it.startsWith("${s.id}:") }.forEach { seasonsKept.remove(it) }
        episodesKept.keys.filter { it.startsWith("${s.id}:") }.forEach { episodesKept.remove(it) }
        file(s).delete()
    }

    // ---------------------------------------------------------------- Who ValFlix is

    private val appVersion = com.adamsbuilds.valflix.BuildConfig.VERSION_NAME.substringBefore('-')
    /** Headers take plain ASCII only, and quotes would end a value early. */
    private fun plain(s: String) = s.filter { it.code in 0x20..0x7e && it != '"' && it != ',' }.trim().ifBlank { "Android" }
    private val device = plain(android.os.Build.MODEL ?: "Android")

    /** This install's id: servers list it as a device, so it stays the same. */
    private val clientId: String get() = prefs.str("servers.device").ifBlank { java.util.UUID.randomUUID().toString().also { prefs.set("servers.device", it) } }

    private fun plexHeaders(token: String): Map<String, String> = buildMap {
        put("User-Agent", Http.APP_AGENT)
        put("X-Plex-Client-Identifier", clientId)
        put("X-Plex-Product", "ValFlix")
        put("X-Plex-Version", appVersion)
        put("X-Plex-Platform", "Android")
        put("X-Plex-Platform-Version", plain(android.os.Build.VERSION.RELEASE ?: ""))
        put("X-Plex-Device", device)
        put("X-Plex-Device-Name", device)
        if (token.isNotBlank()) put("X-Plex-Token", token)
    }

    private fun jellyHeaders(kind: ServerKind, token: String): Map<String, String> = buildMap {
        put("User-Agent", Http.APP_AGENT)
        val who = "Client=\"ValFlix\", Device=\"$device\", DeviceId=\"$clientId\", Version=\"$appVersion\""
        if (kind == ServerKind.EMBY) {
            put("Authorization", "Emby $who")
            if (token.isNotBlank()) put("X-Emby-Token", token)
        } else put("Authorization", "MediaBrowser $who" + if (token.isNotBlank()) ", Token=\"$token\"" else "")
    }

    // ---------------------------------------------------------------- Signing in

    /** Plex: a short code to enter at plex.tv/link. The servers of that account are added once it's in. */
    suspend fun startPlex(): DeviceCode? {
        val r = Http.postForm("https://plex.tv/api/v2/pins", emptyList(), plexHeaders(""), timeoutSec = 20)
        val o = r.obj()
        val id = o?.optLong("id") ?: 0L
        val code = o?.str("code")
        if (!r.ok || id == 0L || code == null) { AppLog.w("servers", "Plex: couldn't get a code: ${ServerApi.why(r)} · ${ServerApi.words(r.body)}"); return null }
        AppLog.i("servers", "Plex: showing a code (${code.length} characters)")
        var why: String? = null
        return DeviceCode(
            code, "https://plex.tv/link", 3, o.intOrNull("expiresIn")?.coerceIn(60, 1800) ?: 900,
            qrUrl = completeUrl(null, code, "https://plex.tv/link", CodeStyle.PIN), failureReason = { why },
        ) {
            val p = Http.get("https://plex.tv/api/v2/pins/$id", plexHeaders(""), timeoutSec = 15)
            val token = p.obj()?.str("authToken")
            when {
                token != null -> {
                    prefs.set("plex.token", token)
                    AppLog.i("servers", "Plex: signed in")
                    val n = runCatching { plexServers() }.getOrElse { if (it is CancellationException) throw it; -1 }
                    if (n > 0) { refresh(force = true); PollResult.DONE }
                    else {
                        why = if (n == 0) "You're signed in to Plex, but no servers were found for that account." else "You're signed in to Plex, but its list of servers couldn't be read. Try Find my Plex servers again."
                        PollResult.FAILED
                    }
                }
                p.code == 404 -> { why = "The code ran out. Close this and try again."; PollResult.FAILED }
                p.code == 429 -> PollResult.SLOW_DOWN
                else -> PollResult.PENDING
            }
        }
    }

    private val plexLock = Mutex()
    @Volatile private var plexAt = 0L

    /** The account's servers, its own and those shared with it, with their addresses. Returns how many (-1: Plex couldn't be asked). */
    suspend fun plexServers(): Int = plexLock.withLock {
        val token = prefs.str("plex.token")
        if (token.isBlank()) return@withLock 0
        val r = Http.get("https://clients.plex.tv/api/v2/resources?includeHttps=1&includeRelay=1&includeIPv6=1", plexHeaders(token), timeoutSec = 20)
        val list = r.arr()
        if (!r.ok || list == null) {
            AppLog.w("servers", "Plex: couldn't list your servers: ${ServerApi.why(r)} · ${ServerApi.words(r.body)}")
            if (r.code == 401) plexRefused = true
            return@withLock -1
        }
        plexRefused = false
        plexAt = System.currentTimeMillis()
        val now = list.objects().filter { "server" in it.optString("provides").split(',') }.mapNotNull { plexServer(it) }
        val tokens = now.associate { it.first.tokenKey to it.second }
        prefs.setNow(tokens)
        synchronized(this) {
            val old = servers
            val updated = now.map { (s, _) -> old.firstOrNull { it.id == s.id }?.let { o -> s.copy(on = o.on, skip = o.skip, custom = o.custom) } ?: s }
            // One that's gone from the account goes from here too.
            val gone = old.filter { o -> o.kind == ServerKind.PLEX && updated.none { it.id == o.id } }
            gone.forEach { forget(it); prefs.remove(it.tokenKey) }
            val list2 = old.mapNotNull { o -> if (o.kind == ServerKind.PLEX) updated.firstOrNull { it.id == o.id } else o } + updated.filter { u -> old.none { it.id == u.id } }
            if (list2 != old) { updated.forEach { best.remove(it.id) }; save(list2) }
            AppLog.i("servers", "Plex: ${updated.size} server(s)" + (if (gone.isNotEmpty()) ", ${gone.size} no longer there" else "") + updated.joinToString("") { s ->
                "\n    ${s.name} · ${if (s.owned) "yours" else "shared with you"} · version ${s.version.substringBefore('-').ifBlank { "?" }} · " + s.addresses.joinToString { "${it.label} ${ServerAddress.forLog(it.url)}" }.ifBlank { "no addresses" }
            })
        }
        now.size
    }

    /** Find my Plex servers again: says how many there are (-1: Plex couldn't be asked). */
    fun findPlex(done: (Int) -> Unit) {
        scope.launch {
            val n = runCatching { plexServers() }.getOrDefault(-1)
            withContext(Dispatchers.Main) { done(n) }
            if (n > 0) refresh()
        }
    }

    /** Plex no longer accepts the account's sign-in. */
    @Volatile var plexRefused = false
        private set

    private fun plexServer(o: JSONObject): Pair<Server, String>? {
        val machine = o.str("clientIdentifier") ?: return null
        val token = o.str("accessToken") ?: return null
        val out = LinkedHashMap<String, Address>()
        o.optJSONArray("connections")?.objects().orEmpty().forEach { c ->
            val local = c.optBoolean("local"); val relay = c.optBoolean("relay")
            c.str("uri")?.trimEnd('/')?.let { out.putIfAbsent(it, Address(it, local, relay)) }
            // The same place over plain http, for networks whose router blocks Plex's secure names.
            val host = c.str("address"); val port = c.intOrNull("port")
            if (!relay && host != null && port != null && !o.optBoolean("httpsRequired")) "http://${if (':' in host) "[$host]" else host}:$port".let { out.putIfAbsent(it, Address(it, local, false)) }
        }
        return Server(Server.idFor(ServerKind.PLEX, machine), ServerKind.PLEX, o.str("name") ?: "Plex", machine, addresses = out.values.toList(), owned = o.optBoolean("owned"), version = o.optString("productVersion")) to token
    }

    fun signOutPlex() {
        prefs.remove("plex.token")
        plexRefused = false
        servers.filter { it.kind == ServerKind.PLEX }.forEach { remove(it.id) }
        AppLog.i("servers", "Plex: signed out")
    }

    /** A Jellyfin or Emby server found at an address, before signing in. */
    class Found(val kind: ServerKind, val url: String, val name: String, val machineId: String, val version: String, val quickConnect: Boolean)

    /** Looks for a server at what was typed. The second is what to tell the user when there's none. */
    suspend fun look(kind: ServerKind, typed: String): Pair<Found?, String?> {
        val urls = ServerAddress.candidates(typed)
        if (urls.isEmpty()) return null to "That doesn't look like an address. It's usually like http://192.168.1.10:8096 or https://jellyfin.example.com."
        var why = "Couldn't reach a server there. Check the address, and that this device is on the right network."
        for (url in urls) {
            AppLog.shorten(ServerAddress.host(url), ServerAddress.mask(ServerAddress.host(url)))
            if (!url.startsWith("https://", true) && !ServerAddress.isPrivate(ServerAddress.host(url)) && !allowHttp) {
                why = "That address isn't secure (http), so your sign-in could be read on the way. Use its https address, or turn on \"Allow addresses that aren't secure\" first."
                continue
            }
            val r = Http.get(JellyApi.root(kind, url) + "/System/Info/Public", jellyHeaders(kind, ""), timeoutSec = 10)
            val o = r.obj()
            AppLog.i("servers", "${kind.label}: looked at ${ServerAddress.forLog(url)}: ${if (r.ok && o != null) "answered, version ${o.optString("Version")}" else ServerApi.why(r)}")
            if (!r.ok) { if (r.code > 0 || "certificate" in ServerApi.why(r)) why = "Something answered there, but not as ${kind.label} does (${ServerApi.why(r)})."; continue }
            val machine = o?.str("Id")
            if (machine == null) { why = "Something answered there, but it isn't ${kind.label}."; continue }
            val product = o.str("ProductName").orEmpty()
            if (kind == ServerKind.EMBY && "jellyfin" in product.lowercase()) return null to "That's a Jellyfin server. Add it with Add a Jellyfin server."
            if (kind == ServerKind.JELLYFIN && product.isNotBlank() && "jellyfin" !in product.lowercase()) return null to "That doesn't look like a Jellyfin server."
            val quick = kind == ServerKind.JELLYFIN && Http.get("$url/QuickConnect/Enabled", jellyHeaders(kind, ""), timeoutSec = 8).let { it.ok && it.body.trim() == "true" }
            return Found(kind, url, o.str("ServerName") ?: kind.label, machine, o.optString("Version"), quick) to null
        }
        return null to why
    }

    /** Jellyfin's Quick Connect: the code is entered in Jellyfin, where you're signed in already. */
    suspend fun startQuickConnect(f: Found): DeviceCode? {
        val r = Http.postJson("${f.url}/QuickConnect/Initiate", "{}", jellyHeaders(f.kind, ""), timeoutSec = 15)
        val secret = r.obj()?.str("Secret"); val code = r.obj()?.str("Code")
        if (secret == null || code == null) { AppLog.w("servers", "${f.name}: Quick Connect didn't start: ${ServerApi.why(r)} · ${ServerApi.words(r.body)}"); return null }
        var why: String? = null
        return DeviceCode(code, "Jellyfin › your profile › Quick Connect", 3, 600, qrUrl = "${f.url}/web/#/quickconnect", failureReason = { why }) {
            val p = Http.get("${f.url}/QuickConnect/Connect?secret=${enc(secret)}", jellyHeaders(f.kind, ""), timeoutSec = 10)
            when {
                p.obj()?.optBoolean("Authenticated") == true -> {
                    val done = Http.postJson("${f.url}/Users/AuthenticateWithQuickConnect", JSONObject().put("Secret", secret).toString(), jellyHeaders(f.kind, ""), timeoutSec = 15)
                    why = signedIn(f, done.obj().takeIf { done.ok }, ServerApi.why(done))
                    if (why == null) PollResult.DONE else PollResult.FAILED
                }
                p.code == 404 -> { why = "The code ran out. Close this and try again."; PollResult.FAILED }
                else -> PollResult.PENDING
            }
        }
    }

    /** Null once signed in, else what to tell the user. The password goes to the server and isn't kept. */
    suspend fun signIn(f: Found, user: String, password: String): String? {
        val body = JSONObject().put("Username", user.trim()).put("Pw", password).toString()
        val r = Http.postJson(JellyApi.root(f.kind, f.url) + "/Users/AuthenticateByName", body, jellyHeaders(f.kind, ""), timeoutSec = 20)
        if (r.code == 401 || r.code == 403 || r.code == 500 && f.kind == ServerKind.EMBY) {
            AppLog.w("servers", "${f.name}: sign-in ${ServerApi.why(r)}")
            return "${f.name} didn't accept that name and password."
        }
        return signedIn(f, r.obj().takeIf { r.ok }, ServerApi.why(r))
    }

    private fun signedIn(f: Found, o: JSONObject?, problem: String): String? {
        val token = o?.str("AccessToken"); val user = o?.optJSONObject("User")?.str("Id")
        if (token == null || user == null) { AppLog.w("servers", "${f.name}: sign-in failed: $problem"); return "${f.name} couldn't sign you in ($problem)." }
        val id = Server.idFor(f.kind, f.machineId)
        val local = ServerAddress.isPrivate(ServerAddress.host(f.url))
        prefs.setNow(mapOf("server.$id.token" to token))
        put(Server(id, f.kind, f.name, f.machineId, user, listOf(Address(f.url, local)), version = f.version, skip = get(id)?.skip.orEmpty(), custom = get(id)?.custom.orEmpty()))
        best.remove(id); problems.remove(id); refused.remove(id)
        AppLog.i("servers", "${f.name} (${f.kind.label} ${f.version}): signed in over ${Address(f.url, local).label} ${ServerAddress.forLog(f.url)}")
        refresh(force = true)
        return null
    }

    // ---------------------------------------------------------------- Reaching a server

    private class Reached(val address: Address, val at: Long)
    private val best = ConcurrentHashMap<String, Reached>()
    private val locks = ConcurrentHashMap<String, Mutex>()
    /** Why a server couldn't be used last time, in a few words (gone once it works). */
    private val problems = ConcurrentHashMap<String, String>()
    private val refused: MutableSet<String> = java.util.Collections.newSetFromMap(ConcurrentHashMap())
    private val problemLogged = ConcurrentHashMap<String, String>()

    fun problem(id: String): String? = problems[id]

    /** When a server last didn't answer at all (gone once it does). */
    private val silent = ConcurrentHashMap<String, Long>()
    /** The server called [label] didn't answer in the last two minutes. */
    fun awayNow(label: String): Boolean = servers.any { s -> label(s) == label && silent[s.id]?.let { System.currentTimeMillis() - it < 2 * 60_000L } == true }

    /**
     * Plain http on your home network is fine, as it is for Jellyfin and Emby: for Plex, only for servers of your own (one
     * shared with you gives home addresses of someone else's network). Any other plain http is used only if you allow it.
     */
    private fun usable(s: Server, a: Address) = a.secure || allowHttp ||
        a.local && !a.relay && (s.kind != ServerKind.PLEX || s.owned && ServerAddress.isPrivate(ServerAddress.host(a.url)))

    class Probe(val address: Address, val ok: Boolean, val ms: Long, val why: String)

    /** Asks an address which server it is, without the sign-in: a different one is never used. */
    private suspend fun probe(s: Server, a: Address): Probe {
        val started = System.currentTimeMillis()
        val r = if (s.kind == ServerKind.PLEX) Http.get("${a.url}/identity", plexHeaders(""), timeoutSec = 6)
            else Http.get(JellyApi.root(s.kind, a.url) + "/System/Info/Public", jellyHeaders(s.kind, ""), timeoutSec = 8)
        val ms = System.currentTimeMillis() - started
        if (!r.ok) return Probe(a, false, ms, ServerApi.why(r))
        val id = if (s.kind == ServerKind.PLEX) r.obj()?.optJSONObject("MediaContainer")?.str("machineIdentifier") else r.obj()?.str("Id")
        return if (id == s.machineId) Probe(a, true, ms, "answered") else Probe(a, false, ms, if (id == null) "answered, but not as ${s.kind.label}" else "a different server")
    }

    /** The best address that answers, kept for half an hour. [not]: one that just failed. */
    private suspend fun connect(s: Server, not: Address? = null): Conn {
        val token = prefs.str(s.tokenKey)
        if (token.isBlank()) throw fail(s, "not signed in")
        best[s.id]?.takeIf { it.address != not && System.currentTimeMillis() - it.at < 30 * 60_000L }?.let { return Conn(s, it.address, token) }
        return locks.getOrPut(s.id) { Mutex() }.withLock {
            best[s.id]?.takeIf { it.address != not && System.currentTimeMillis() - it.at < 30 * 60_000L }?.let { return@withLock Conn(s, it.address, token) }
            val tried = probeAll(s, hurry = true)
            val working = tried.filter { it.ok }
            val pick = working.filter { usable(s, it.address) }.let { l -> l.filter { it.address != not }.ifEmpty { l } }.minWithOrNull(compareBy({ it.address.rank }, { it.ms }))
            if (pick == null) throw fail(s, if (working.isNotEmpty()) "only answers on an address that isn't secure" else tried.map { it.why }.distinct().singleOrNull() ?: "can't be reached")
            best[s.id] = Reached(pick.address, System.currentTimeMillis())
            problems.remove(s.id)
            AppLog.i("servers", "${s.name}: using ${pick.address.label} ${ServerAddress.forLog(pick.address.url)}")
            Conn(s, pick.address, token)
        }
    }

    /**
     * Every address at once. [hurry]: once a good one has answered, the rest get a moment more and aren't waited for
     * (a shared server's home addresses never answer from outside, and took 6 seconds to say so each time).
     */
    private suspend fun probeAll(s: Server, hurry: Boolean = false): List<Probe> {
        // Not children of the caller: a request that's waiting can't be cut short, and would hold it up.
        val asked = s.addresses.sortedBy { it.rank }.map { a -> a to scope.async { probe(s, a) } }
        var goodAt = 0L
        while (asked.any { !it.second.isCompleted }) {
            // A plain http one leaves the secure ones a bit longer.
            val good = if (!hurry) emptyList() else asked.filter { (a, p) -> usable(s, a) && !a.relay && p.isCompleted && runCatching { p.await() }.getOrNull()?.ok == true }
            if (good.isNotEmpty() && goodAt == 0L) goodAt = System.currentTimeMillis()
            if (good.isNotEmpty() && System.currentTimeMillis() - goodAt > if (good.any { it.first.secure }) 700 else 2_000) break
            delay(40)
        }
        val tried = asked.map { (a, p) ->
            if (p.isCompleted) runCatching { p.await() }.getOrElse { Probe(a, false, 0, "couldn't be asked") } else Probe(a, false, System.currentTimeMillis() - goodAt, "not waited for")
        }
        AppLog.i("servers", "${s.name} addresses: " + tried.joinToString(" · ") { p ->
            "${p.address.label} ${ServerAddress.forLog(p.address.url)} ${p.why} in ${p.ms} ms" + if (p.ok && !usable(s, p.address)) " (not used: not secure)" else ""
        }.ifBlank { "none" })
        return tried
    }

    private fun fail(s: Server, why: String, code: Int = 0): ServerProblem {
        problems[s.id] = why
        if (code <= 0) silent[s.id] = System.currentTimeMillis()
        if (problemLogged.put(s.id, why) != why) AppLog.w("servers", "${s.name} (${s.kind.label}): $why")
        return ServerProblem(why, code)
    }

    /**
     * Runs [work] on a server. An address that stopped answering is swapped for another one that does, once; a Plex
     * sign-in that's refused is asked for again, once (Plex changes a server's when it's shared anew).
     */
    private suspend fun <T> on(s: Server, work: suspend (Conn) -> T): T {
        val c = connect(s)
        try {
            return work(c).also { problems.remove(s.id); problemLogged.remove(s.id); silent.remove(s.id) }
        } catch (e: ServerProblem) {
            val again = when {
                e.code <= 0 -> { best.remove(s.id); connect(s, not = c.address) }
                e.code == 401 && s.kind == ServerKind.PLEX && refused.add(s.id) -> {
                    AppLog.i("servers", "${s.name}: asking Plex for its sign-in again")
                    if (plexServers() <= 0) throw fail(s, e.why, e.code)
                    connect(get(s.id) ?: throw fail(s, "no longer shared with you"))
                }
                else -> throw fail(s, e.why, e.code)
            }
            if (e.code <= 0 && again.address == c.address) throw fail(s, e.why, e.code)
            try { return work(again).also { problems.remove(s.id); refused.remove(s.id); silent.remove(s.id) } } catch (e2: ServerProblem) { throw fail(s, e2.why, e2.code) }
        }
    }

    // ---------------------------------------------------------------- Libraries

    private class Kept(val entries: List<Entry>, val fullAt: Long, val recentAt: Long) {
        val movies = entries.filter { !it.show && it.tmdb > 0 }.mapTo(HashSet()) { it.tmdb }
        val shows = entries.filter { it.show && it.tmdb > 0 }.mapTo(HashSet()) { it.tmdb }
    }
    private val libraries = ConcurrentHashMap<String, Kept>()
    /** The libraries a server has (for choosing), as last listed. */
    private val found = ConcurrentHashMap<String, List<Library>>()
    private val reading: MutableSet<String> = java.util.Collections.newSetFromMap(ConcurrentHashMap())
    private val retries = ConcurrentHashMap<String, Int>()
    private val again: MutableSet<String> = java.util.Collections.newSetFromMap(ConcurrentHashMap())

    private fun file(s: Server) = File(File(prefs.filesDir, "servers").apply { mkdirs() }, "${s.id}.txt")

    /** What's kept on the device from the last time (first line: when). */
    private fun kept(s: Server): Kept? = libraries[s.id] ?: runCatching {
        val lines = file(s).takeIf { it.exists() }?.readLines() ?: return@runCatching null
        val (full, recent) = lines.first().split(' ').map { it.toLong() }
        Kept(lines.drop(1).mapNotNull { Entry.read(it) }, full, recent).also { libraries[s.id] = it }
    }.getOrNull()

    private fun keep(s: Server, k: Kept) {
        val before = libraries.put(s.id, k)
        runCatching {
            val f = file(s); val tmp = File(f.path + ".new")
            tmp.bufferedWriter().use { w -> w.write("${k.fullAt} ${k.recentAt}\n"); k.entries.forEach { w.write(it.line()); w.write("\n") } }
            tmp.renameTo(f)
        }.onFailure { AppLog.w("servers", "${s.name}: its library couldn't be saved: ${it.message}") }
        if (before == null || before.movies != k.movies || before.shows != k.shows) rows++
    }

    /**
     * Reads what's due: a whole library every 12 hours, what's new every 15 minutes, and Plex's list of servers
     * every 6 hours. On start, now and then while ValFlix is open, and when something's added.
     */
    fun refresh(force: Boolean = false) {
        if (servers.isEmpty()) return
        scope.launch {
            if (plexLinked && System.currentTimeMillis() - plexAt > 6 * 3_600_000L) runCatching { plexServers() }
            active().forEach { s ->
                launch {
                    val k = kept(s)
                    version++
                    val now = System.currentTimeMillis()
                    when {
                        force || k == null || now - k.fullAt > 12 * 3_600_000L -> read(s, full = true, why = if (k == null) "first time" else if (force) "asked for" else "12 hours old")
                        now - k.recentAt > 15 * 60_000L -> read(s, full = false, why = "what's new")
                    }
                }
            }
        }
    }

    fun isReading(id: String): Boolean = id in reading

    /** The libraries to choose from, from the server. */
    suspend fun librariesOf(id: String): List<Library>? {
        val s = get(id) ?: return null
        return try { on(s) { api(s).libraries(it) }.also { found[id] = it } } catch (e: ServerProblem) { null }
    }

    private suspend fun read(s: Server, full: Boolean, why: String) {
        if (!reading.add(s.id)) { if (full) again += s.id; return }
        version++
        val started = System.currentTimeMillis()
        try {
            val api = api(s)
            val libs = on(s) { api.libraries(it) }
            found[s.id] = libs
            val used = libs.filter { it.id !in s.skip }
            val out = ArrayList<Entry>()
            // What each library gave, and how many the server says it has.
            val counts = ArrayList<String>()
            for (lib in used) for (shows in listOf(false, true)) {
                if (shows && !lib.shows || !shows && !lib.movies) continue
                if (!full) { out += on(s) { api.page(it, lib, shows, 0, 60, newest = true) }.entries; continue }
                var at = 0
                val before = out.size
                var total = 0
                while (at < 100_000) {
                    val p = on(s) { api.page(it, lib, shows, at, PAGE) }
                    out += p.entries
                    total = p.total
                    at += PAGE
                    if (at >= p.total || p.entries.isEmpty()) break
                    // Someone else's server, maybe: a breath between pages.
                    delay(150)
                }
                counts += "${lib.name}: ${out.size - before} of $total ${if (shows) "shows" else "movies"}" + if (out.size - before == total) "" else " (NOT ALL)"
            }
            if (get(s.id) == null) return
            val now = System.currentTimeMillis()
            val old = kept(s)
            if (full) {
                val entries = out.distinctBy { it.item }
                keep(s, Kept(entries, now, now))
                val none = entries.count { it.tmdb == 0 }
                AppLog.i("servers", "${s.name}: read its library ($why) in ${now - started} ms: ${entries.count { !it.show }} movies, ${entries.count { it.show }} shows in " +
                    used.joinToString { it.name }.ifBlank { "no libraries" } + (if (s.skip.isNotEmpty()) " (${libs.size - used.size} turned off)" else "") +
                    " · $none without a TMDb id" + (if (none > 0) " (${entries.count { it.tmdb == 0 && it.imdb.isNotBlank() }} have an IMDb id)" else "") +
                    "\n    " + counts.joinToString(" · ") + (if (out.size > entries.size) " · ${out.size - entries.size} listed twice" else ""))
            } else if (old != null) {
                val known = old.entries.mapTo(HashSet()) { it.item }
                val new = out.distinctBy { it.item }.filter { it.item !in known }
                keep(s, Kept(new + old.entries, old.fullAt, now))
                if (new.isNotEmpty()) AppLog.i("servers", "${s.name}: ${new.size} new: " + new.take(5).joinToString { "${it.title} (${it.year})" })
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: ServerProblem) {
            val before = kept(s) != null
            AppLog.w("servers", "${s.name}: its library couldn't be read ($why): ${e.why}" + if (before) ", so the one from before is used" else "")
            // The first time, there's nothing to show without it: again in a minute, a few times (the network may just have dropped).
            if (!before && e.code <= 0 && (retries.merge(s.id, 1, Int::plus) ?: 0) <= 5) scope.launch {
                delay(60_000L)
                get(s.id)?.takeIf { it.on && kept(it) == null }?.let { read(it, full = true, why = "trying again") }
            }
        } catch (e: Exception) {
            AppLog.e("servers", "${s.name}: reading its library", e)
        } finally {
            reading.remove(s.id)
            version++
            // Libraries were changed while it was being read.
            if (again.remove(s.id)) get(s.id)?.let { now -> scope.launch { read(now, full = true, why = "changed meanwhile") } }
        }
    }

    /** "1,240 movies · 310 shows", or what's wrong, for Settings. */
    fun status(s: Server): String {
        val k = libraries[s.id]
        val counts = k?.let { "%,d movies · %,d shows".format(it.entries.count { e -> !e.show }, it.entries.count { e -> e.show }) }
        return when {
            !s.on -> "Off"
            isReading(s.id) -> "Reading its library…"
            problem(s.id) != null -> problem(s.id)!!.replaceFirstChar { it.uppercase() }
            else -> counts ?: "On"
        }
    }

    // ---------------------------------------------------------------- Marks and rows

    fun hasMovie(id: Int): Boolean = active().any { libraries[it.id]?.movies?.contains(id) == true }
    fun hasShow(id: Int): Boolean = active().any { libraries[it.id]?.shows?.contains(id) == true }
    fun has(item: MediaItem): Boolean = item.id > 0 && if (item.type == MediaType.MOVIE) hasMovie(item.id) else hasShow(item.id)
    /** Known once that season's page was opened ([loadSeason]). */
    fun hasEpisode(id: Int, season: Int, episode: Int): Boolean = episodeOn(id, season, episode).isNotEmpty()

    /** The kinds of server that have it, for its mark (two Plex servers are one kind). */
    fun kindsOn(item: MediaItem): List<ServerKind> = if (item.id <= 0) emptyList() else
        active().filter { s -> libraries[s.id]?.let { item.id in if (item.type == MediaType.MOVIE) it.movies else it.shows } == true }.map { it.kind }.distinct().sorted()
    fun episodeOn(id: Int, season: Int, episode: Int): List<ServerKind> =
        active().filter { s -> marks["${s.id}:$id:$season"]?.contains(episode) == true }.map { it.kind }.distinct().sorted()
    /** The servers that have it, by name (for the Info screen). */
    fun where(item: MediaItem): List<String> = active().filter { s -> libraries[s.id]?.let { item.id in if (item.type == MediaType.MOVIE) it.movies else it.shows } == true }.map { label(it) }

    /** "<server>:<TMDb id>:<season>" -> the episodes there. */
    private val marks = ConcurrentHashMap<String, Set<Int>>()

    /** Which episodes of a season your servers have, for their marks. */
    suspend fun loadSeason(tmdb: Int, season: Int) = withContext(Dispatchers.IO) {
        active().forEach { s ->
            val shows = kept(s)?.entries.orEmpty().filter { it.show && it.tmdb == tmdb }.take(4)
            if (shows.isNotEmpty()) launch {
                val eps = shows.flatMap { e -> try { episodes(s, e.item, season, quiet = true) } catch (x: ServerProblem) { emptyList() } }
                val had = marks.put("${s.id}:$tmdb:$season", eps.filter { it.season == season }.mapTo(HashSet()) { it.number })
                if (had?.size != eps.size) version++
            }
        }
    }

    /** The latest added to a server, as cards. */
    suspend fun latest(tmdb: Tmdb, id: String): List<MediaItem> {
        val s = active().firstOrNull { it.id == id } ?: return emptyList()
        val refs = withContext(Dispatchers.Default) { kept(s)?.entries.orEmpty().filter { it.tmdb > 0 }.sortedByDescending { it.added }.take(60).map { (if (it.show) MediaType.TV else MediaType.MOVIE) to it.tmdb } }
        return tmdb.basics(refs)
    }

    // ---------------------------------------------------------------- Finding a title

    private val seasonsKept = ConcurrentHashMap<String, Pair<Long, List<ServerSeason>>>()
    private val episodesKept = ConcurrentHashMap<String, Pair<Long, List<ServerEpisode>>>()
    private fun <T> fresh(p: Pair<Long, T>?): T? = p?.takeIf { System.currentTimeMillis() - it.first < 10 * 60_000L }?.second

    /** A season's episodes, as the server lists them: the show's seasons, then that season. All at once only if that fails. */
    private suspend fun episodes(s: Server, show: String, season: Int, quiet: Boolean = false): List<ServerEpisode> {
        val key = "${s.id}:$show"
        fresh(episodesKept["$key:$season"])?.let { return it }
        val api = api(s)
        val started = System.currentTimeMillis()
        val got = try {
            val seasons = fresh(seasonsKept[key]) ?: on(s) { api.seasons(it, show) }.also { seasonsKept[key] = System.currentTimeMillis() to it }
            val here = seasons.filter { it.number == season }
            if (!quiet) AppLog.i("servers", "${s.name}: seasons there: ${seasons.map { it.number }.sorted().joinToString().ifBlank { "none" }}" + if (here.isEmpty()) " · no season $season" else "")
            here.flatMap { on(s) { c -> api.episodes(c, show, it) } }.also {
                if (!quiet && here.isNotEmpty()) AppLog.i("servers", "${s.name}: season $season has episodes ${ranges(it.map { e -> e.number })} (${System.currentTimeMillis() - started} ms, season by season)")
            }
        } catch (e: ServerProblem) {
            if (e.code <= 0 || e.code == 401) throw e
            AppLog.w("servers", "${s.name}: season by season didn't work (${e.why}), asking for every episode at once")
            on(s) { api.allEpisodes(it, show) }.filter { it.season == season }.also { AppLog.i("servers", "${s.name}: all at once worked: season $season has episodes ${ranges(it.map { e -> e.number })}") }
        }
        episodesKept["$key:$season"] = System.currentTimeMillis() to got
        return got
    }

    /** "1-8, 10" */
    private fun ranges(n: List<Int>): String {
        val s = n.distinct().sorted()
        if (s.isEmpty()) return "none"
        val out = ArrayList<IntRange>()
        s.forEach { if (out.isNotEmpty() && out.last().last == it - 1) out[out.size - 1] = out.last().first..it else out += it..it }
        return out.joinToString { if (it.first == it.last) "${it.first}" else "${it.first}-${it.last}" }
    }

    /** Each server's search, for the source list. */
    fun searches(q: ScrapeQuery): List<Pair<String, suspend () -> List<Source>?>> = active().map { s -> label(s) to suspend { find(s, q) } }

    private suspend fun find(s: Server, q: ScrapeQuery): List<Source> {
        val started = System.currentTimeMillis()
        val what = q.title.take(60) + if (q.isMovie) "" else " S${q.season}E${q.episode}"
        val api = api(s)
        val all = kept(s)?.entries.orEmpty()
        var (entries, how) = ServerMatch.find(all, q)
        if (entries.isEmpty()) {
            // Not in the kept library: asked by name, in case it's new (or the library hasn't been read yet).
            val libs = (found[s.id] ?: on(s) { api.libraries(it) }.also { found[s.id] = it }).filter { it.id !in s.skip }
            val live = on(s) { api.named(it, libs, q.title, !q.isMovie) }
            val m = ServerMatch.find(live, q)
            entries = m.first; how = m.second + ", asked by name"
            if (entries.isEmpty()) {
                val same = (ServerMatch.sameName(all, q) + ServerMatch.sameName(live, q)).distinctBy { it.item }
                AppLog.i("servers", "${s.name}: doesn't have $what (TMDb ${q.tmdbId}, ${q.imdbId.ifBlank { "no IMDb id" }}); ${all.size} titles kept, ${live.size} found by name" +
                    if (same.isEmpty()) "" else " · same name, other ids: " + same.take(4).joinToString { "${it.title} (${it.year}) tmdb ${it.tmdb} ${it.imdb}" })
                return emptyList()
            }
            if (all.isNotEmpty()) kept(s)?.let { k -> keep(s, Kept(entries + k.entries, k.fullAt, k.recentAt)) }
        }
        AppLog.i("servers", "${s.name}: $what matched by $how: " + entries.take(4).joinToString { "${it.title} (${it.year})" })
        val listed: List<ServerFile> = if (q.isMovie) entries.take(4).flatMap { e -> on(s) { api.files(it, e.item) } }
        else entries.take(4).flatMap { e ->
            var eps = ServerMatch.episode(episodes(s, e.item, q.season ?: 1), q)
            if (eps.isEmpty() && q.isAnime && (q.season ?: 1) > 1) eps = ServerMatch.episode(episodes(s, e.item, 1), q)
            // The list has the files; the episode's own page has their subtitles and picture details too.
            eps.flatMap { ep -> try { on(s) { api.files(it, ep.item) }.ifEmpty { ep.files } } catch (x: ServerProblem) { if (ep.files.isEmpty()) throw x; ep.files } }
        }
        val c = connect(s)
        val out = listed.distinctBy { it.item + it.media }.map { f ->
            Source(
                hash = "server:${s.id}:${f.item}:${f.media}".lowercase(), name = f.name, provider = label(s),
                sizeGb = f.bytes / 1_073_741_824.0, seeders = 0, quality = f.quality,
                tags = f.tags + if (f.parts > 1) listOf("PART 1 OF ${f.parts}") else emptyList(),
                directUrl = api.link(c, f.path), exactSize = f.bytes > 0,
                subtitles = f.subs.map { StreamSub(api.link(c, it.path), it.label) },
                server = ServerRef(s.id, s.kind, f),
            )
        }
        AppLog.i("servers", "${s.name}: ${out.size} file(s) for $what in ${System.currentTimeMillis() - started} ms over ${c.address.label}" +
            out.take(6).joinToString("") { "\n    ${it.name.take(90)} · ${it.quality} · ${"%.2f".format(java.util.Locale.US, it.sizeGb)} GB · ${it.tags.joinToString(" ")} · ${it.subtitles.size} subtitle file(s)" })
        return out
    }

    // ---------------------------------------------------------------- Playing

    /** Why the last file couldn't be played, for the user. */
    @Volatile var lastRefusal: String? = null
        private set
    /** The last one may well work in a moment: the server was busy or couldn't be reached, rather than saying no. */
    @Volatile var maybeLater = false
        private set

    /** One play of a Plex file: what Plex knows it by, from the link and the check-ins alike. */
    private class Watching(val server: String, val base: String, val item: String, val session: String) {
        /** One check-in at a time, in order. */
        val lock = Mutex()
        @Volatile var newest = 0L
        var told = ""
        var failed = 0
        @Volatile var ended: String? = null
    }
    /** By link: the last few. */
    private val watching = object : LinkedHashMap<String, Watching>() {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Watching>?) = size > 12
    }
    private fun watchingOf(url: String): Watching? = synchronized(watching) { watching[url] }

    /** A Plex link that says who's playing, and which play it is, so Plex counts the file and the check-ins as one. */
    private fun plexLink(s: Server, base: String, item: String, link: String): String {
        val w = Watching(s.id, base, item, java.util.UUID.randomUUID().toString())
        val who = plexHeaders("").filterKeys { it.startsWith("X-Plex-") } + ("X-Plex-Session-Identifier" to w.session)
        return (link + who.entries.joinToString("") { "&${it.key}=${enc(it.value)}" }).also { synchronized(watching) { watching[it] = w } }
    }

    /** Does the player have to check in while [url] plays? */
    fun checksIn(url: String): Boolean = watchingOf(url) != null
    /** The server's own words when it ended this play itself ("Playback has been paused for too long"), else null. */
    fun ended(url: String): String? = watchingOf(url)?.ended
    /** The name of the server a source is on. */
    fun nameOf(ref: ServerRef): String = get(ref.server)?.let { called(it) } ?: ref.kind.label

    /**
     * Tells Plex how this play is doing ([state]: playing, paused, buffering or stopped), on every change and about
     * every 10 seconds, as its docs ask. Never holds the player up.
     */
    fun checkIn(url: String, state: String, pos: Long, dur: Long) {
        val w = watchingOf(url) ?: return
        val s = get(w.server) ?: return
        val turn = synchronized(w) { ++w.newest }
        scope.launch {
            w.lock.withLock {
                // A later one is waiting: that's the one that counts.
                if (turn < w.newest) return@withLock
                val token = prefs.str(s.tokenKey)
                val base = best[s.id]?.address?.url ?: w.base
                if (token.isBlank()) return@withLock
                val started = System.currentTimeMillis()
                val r = Http.get(
                    "$base/:/timeline?ratingKey=${enc(w.item)}&key=${enc("/library/metadata/" + w.item)}&state=$state&time=${pos.coerceAtLeast(0)}" + if (dur > 0) "&duration=$dur" else "",
                    plexHeaders(token) + ("X-Plex-Session-Identifier" to w.session), timeoutSec = 8,
                )
                val ms = System.currentTimeMillis() - started
                if (!r.ok) {
                    // The first few, then now and then: a server that's away would fill the log.
                    if (w.failed++ < 3 || w.failed % 30 == 0) AppLog.w("servers", "${s.name}: check-in ($state) not taken: ${ServerApi.why(r)} after $ms ms · ${ServerApi.words(r.body)}")
                    return@withLock
                }
                if (w.failed > 0) { AppLog.i("servers", "${s.name}: check-ins work again after ${w.failed} that didn't"); w.failed = 0 }
                val o = r.obj()?.optJSONObject("MediaContainer")
                val over = o?.str("terminationText") ?: o?.str("terminationCode")?.let { "code $it" }
                if (over != null && w.ended == null) { w.ended = over; AppLog.w("servers", "${s.name}: ended this play: $over") }
                if (state != w.told) { w.told = state; AppLog.i("servers", "${s.name}: told $state at ${pos / 1000} s ($ms ms)") }
            }
        }
    }

    /** A Jellyfin or Emby link: the same one every time a file is played (Plex's has the play's own number in it). */
    fun sameLinkEachTime(url: String): Boolean = all().any { s -> s.kind != ServerKind.PLEX && s.addresses.any { url.startsWith(it.url) } }

    /** A link to a source's file, checked: the server is asked for its first byte, so a refusal is known before the player opens. */
    suspend fun play(ref: ServerRef): String? {
        lastRefusal = null
        maybeLater = false
        val s = get(ref.server)
        if (s == null) { lastRefusal = "That server isn't set up any more."; return null }
        return try {
            on(s) { c ->
                fun link(to: Conn) = api(s).link(to, ref.file.path).let { if (s.kind == ServerKind.PLEX) plexLink(s, to.base, ref.file.item, it) else it }
                val url = link(c)
                val (code, said, bytes) = firstByte(url)
                if (code == SLOW) {
                    // Nothing yet, but no refusal: big shared servers can keep files elsewhere and take a while to
                    // open one. If the server itself answers, the player does the waiting.
                    val alive = probe(s, c.address)
                    if (!alive.ok) { AppLog.w("servers", "${s.name}: neither the file nor the server answers over ${c.address.label}"); throw ServerProblem("no answer in time") }
                    AppLog.w("servers", "${s.name}: the server answers (${alive.ms} ms) but the file hasn't started after ${fileWaitMs / 1000.0} s, so the player waits for it")
                    return@on url
                }
                val where = "over ${c.address.label} ${ServerAddress.forLog(c.address.url)}"
                if (code in 200..299) { AppLog.i("servers", "${s.name}: file ready ($code, ${"%.2f".format(java.util.Locale.US, bytes / 1_073_741_824.0)} GB) $where"); url }
                else {
                    AppLog.w("servers", "${s.name}: file refused ($code) $where" + if (said.isBlank()) "" else " · said: $said")
                    // Busy: the way there may be what's in trouble, so another address gets a try (not Plex's slow relay).
                    if (code in 500..599) {
                        val other = try { connect(s, not = c.address) } catch (e: ServerProblem) { null }
                        if (other != null && other.address != c.address && !other.address.relay) {
                            val second = link(other)
                            val again = firstByte(second).first
                            AppLog.i("servers", "${s.name}: over ${other.address.label} ${ServerAddress.forLog(other.address.url)} instead: $again")
                            if (again in 200..299) return@on second
                        }
                        best[s.id] = Reached(c.address, System.currentTimeMillis())
                    }
                    throw ServerProblem(refusal(s, code, said), code)
                }
            }
        } catch (e: ServerProblem) {
            // The server's own words (one file it won't send) are whole sentences; the rest say it couldn't be reached.
            maybeLater = e.code <= 0 || e.code == 429 || e.code in 500..599
            lastRefusal = if (e.code > 0) e.why else "${s.name}: ${e.why}."
            if (e.code > 0) problems.remove(s.id)
            null
        }
    }

    private fun refusal(s: Server, code: Int, said: String): String {
        val t = said.lowercase()
        return when {
            code <= 0 -> "couldn't connect"
            s.kind == ServerKind.PLEX && (code == 402 || "watch pass" in t || "plex pass" in t || "subscription" in t) ->
                "Plex says watching away from home needs Plex Pass (yours or the server owner's) or a Remote Watch Pass."
            code == 404 -> "${called(s)} lists that file, but it isn't there any more. Try another one."
            code == 401 || code == 403 -> "${called(s)} won't let this account play that file ($code)."
            code == 503 || code == 429 -> "${called(s)} is too busy to send that file right now. Try again in a minute."
            else -> "${called(s)} couldn't send that file (error $code)."
        }
    }

    /** How long a file gets to start before the player is left to wait for it. */
    internal var fileWaitMs = 8_000L

    private suspend fun firstByte(url: String): Triple<Int, String, Long> = withContext(Dispatchers.IO) {
        try {
            val req = okhttp3.Request.Builder().url(url).header("Range", "bytes=0-0").header("User-Agent", Http.USER_AGENT).build()
            Http.client.newBuilder().callTimeout(fileWaitMs, java.util.concurrent.TimeUnit.MILLISECONDS).build().newCall(req).execute().use { r ->
                val size = r.header("Content-Range")?.substringAfter('/')?.toLongOrNull() ?: r.header("Content-Length")?.toLongOrNull() ?: 0L
                Triple(r.code, if (r.isSuccessful) "" else ServerApi.words(r.peekBody(2_000).string()), size)
            }
        } catch (e: java.io.InterruptedIOException) { Triple(SLOW, "", 0L)
        } catch (e: java.io.IOException) { Triple(-1, e.javaClass.simpleName, 0L) }
    }

    // ---------------------------------------------------------------- Test this server

    /**
     * Settings › My servers › Test this server: every step ValFlix takes with it, one line each as it goes, and the
     * same in the log. Nothing's played: only the first byte of a file is asked for.
     */
    suspend fun test(id: String, say: (String) -> Unit) {
        val s = get(id) ?: return
        val api = api(s)
        fun line(ok: Boolean?, text: String) { say((when (ok) { true -> "✓ "; false -> "✗ "; null -> "– " }) + text); AppLog.add(if (ok == false) "W" else "I", "servers", "test ${s.name}: ${if (ok == false) "FAILED " else ""}$text") }
        suspend fun <T> step(name: String, detail: (T) -> String, work: suspend (Conn) -> T): T? {
            val started = System.currentTimeMillis()
            return try { on(s, work).also { line(true, "$name: ${detail(it)} (${System.currentTimeMillis() - started} ms)") } }
            catch (e: ServerProblem) { line(false, "$name: ${e.why}"); null }
        }
        AppLog.i("servers", "test ${s.name}: ${s.kind.label} ${s.version.substringBefore('-')} · ${if (s.owned) "yours" else "shared with you"}")
        best.remove(s.id)
        probeAll(s).forEach { p ->
            val ok = p.ok && usable(s, p.address)
            line(if (ok) true else if (p.ok) null else false, "Address ${p.address.label}: ${p.why}, ${p.ms} ms" + if (p.ok && !ok) " (not used: not secure)" else "")
        }
        if (s.kind == ServerKind.PLEX) {
            val pass = Http.get("https://plex.tv/api/v2/user", plexHeaders(prefs.str("plex.token")), timeoutSec = 12).obj()?.optJSONObject("subscription")?.optBoolean("active")
            step("Server", { it }) { c ->
                val o = ask(c, "/", plexHeaders(c.token)).optJSONObject("MediaContainer")
                "answers · owner has Plex Pass: ${o?.let { if (it.has("myPlexSubscription")) yesNo(it.optBoolean("myPlexSubscription") || it.optString("myPlexSubscription") == "1") else null } ?: "not said"} · you: ${pass?.let { yesNo(it) } ?: "not said"}"
            }
        }
        val libs = step("Libraries", { l: List<Library> -> l.joinToString { it.name }.ifBlank { "none" } }) { api.libraries(it) } ?: return
        val movie = libs.firstOrNull { it.movies && it.id !in s.skip }?.let { lib -> step("Newest movie", { p: Page -> p.entries.firstOrNull()?.let { "${it.title} (${it.year}), of ${p.total}" } ?: "none" }) { api.page(it, lib, false, 0, 1, newest = true) }?.entries?.firstOrNull() }
        if (movie != null) step("Movie file", { l: List<ServerFile> -> "${l.size} found" }) { api.files(it, movie.item) }?.firstOrNull()?.let { testFile(s, it, ::line) }
        val show = libs.firstOrNull { it.shows && it.id !in s.skip }?.let { lib -> step("Newest show", { p: Page -> p.entries.firstOrNull()?.let { "${it.title} (${it.year}), of ${p.total}" } ?: "none" }) { api.page(it, lib, true, 0, 1, newest = true) }?.entries?.firstOrNull() }
        if (show != null) {
            val seasons = step("Its seasons", { l: List<ServerSeason> -> l.joinToString { "${it.number}" }.ifBlank { "none" } }) { api.seasons(it, show.item) }
            val season = seasons?.firstOrNull { it.number > 0 } ?: seasons?.firstOrNull()
            val eps = season?.let { step("Season ${it.number} on its own", { l: List<ServerEpisode> -> "${l.size} episodes" }) { c -> api.episodes(c, show.item, it) } }
            val every = step("Every episode at once", { l: List<ServerEpisode> -> "${l.size} episodes" }) { api.allEpisodes(it, show.item) }
            (eps.orEmpty() + every.orEmpty()).firstOrNull()?.let { ep -> step("Episode file", { l: List<ServerFile> -> "${l.size} found" }) { api.files(it, ep.item) }?.firstOrNull()?.let { testFile(s, it, ::line) } }
        }
        line(null, "Done")
        problems.remove(s.id)
        version++
    }

    private suspend fun testFile(s: Server, f: ServerFile, line: (Boolean?, String) -> Unit) {
        val url = play(ServerRef(s.id, s.kind, f))
        line(url != null, if (url != null) "Would play: ${f.quality}, ${"%.2f".format(java.util.Locale.US, f.bytes / 1_073_741_824.0)} GB" else "Won't play: ${lastRefusal ?: "no link"}")
    }

    private fun yesNo(b: Boolean) = if (b) "yes" else "no"

    // ---------------------------------------------------------------- Send log

    /** What's set up, for the top of a log: no addresses in full, no names of people, no sign-ins. */
    fun forLog(): List<String> {
        if (servers.isEmpty() && !plexLinked) return emptyList()
        val head = "Servers: " + (if (plexLinked) "Plex signed in" + (if (plexRefused) " (refused, needs signing in again)" else "") + " · " else "") + "copies first ${prefs.serversFirst} · http ${if (allowHttp) "allowed" else "not allowed"}"
        return listOf(head) + servers.mapIndexed { i, s ->
            val k = kept(s)
            "  ${i + 1}. ${s.name} · ${s.kind.label} ${s.version.substringBefore('-')}" + (if (s.on) "" else " (turned off)") + (if (s.kind == ServerKind.PLEX) if (s.owned) " · yours" else " · shared" else "") +
                " · on ${best[s.id]?.address?.let { "${it.label} ${ServerAddress.forLog(it.url)}" } ?: "no address yet"} of ${s.addresses.size}" +
                " · " + (k?.let { "${it.entries.count { e -> !e.show }} movies, ${it.entries.count { e -> e.show }} shows, read ${(System.currentTimeMillis() - it.fullAt) / 60_000} min ago" } ?: "library not read") +
                (if (s.skip.isEmpty()) "" else " · ${s.skip.size} libraries off") + (problems[s.id]?.let { " · problem: $it" } ?: "") + (if (prefs.str(s.tokenKey).isBlank()) " · no sign-in" else "")
        }
    }

    private companion object {
        /** Titles asked for at a time. */
        const val PAGE = 200
        const val SLOW = -2
    }
}
