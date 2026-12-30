package com.adamsbuilds.valflix.player

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.Socket

/**
 * Kodi's remote control for apps on the same device (JSON-RPC over TCP, port 9090; on in Kodi unless it's been turned
 * off under Settings › Services › Control). Kodi writes its answers and its own announcements one after the other
 * with nothing between them.
 */
class KodiRemote(private val port: Int = PORT) : Closeable {
    private var socket: Socket? = null
    private var id = 0

    fun connect(): Boolean {
        close()
        // It listens on whichever of the two "localhost" is on the device.
        for (host in listOf("127.0.0.1", "::1")) {
            val s = Socket()
            try {
                s.connect(InetSocketAddress(host, port), 1_500)
                s.soTimeout = 5_000
                socket = s
                return true
            } catch (e: Exception) { runCatching { s.close() } }
        }
        return false
    }

    /** The answer's "result"; null when Kodi refused or is gone ([alive] tells which). */
    fun call(method: String, params: JSONObject? = null): Any? {
        val s = socket ?: return null
        val me = ++id
        return try {
            val ask = JSONObject().put("jsonrpc", "2.0").put("id", me).put("method", method)
            if (params != null) ask.put("params", params)
            s.getOutputStream().apply { write(ask.toString().toByteArray()); flush() }
            val input = s.getInputStream()
            while (true) {
                val o = JSONObject(next(input) ?: throw java.io.EOFException())
                if (o.optInt("id", -1) == me) return o.opt("result")
            }
            null
        } catch (e: Exception) { close(); null }
    }

    val alive: Boolean get() = socket != null

    override fun close() { runCatching { socket?.close() }; socket = null }

    companion object {
        const val PORT = 9090

        /** The next whole {…} in the stream; null at its end. */
        fun next(input: InputStream): String? {
            val out = ByteArrayOutputStream()
            var depth = 0; var quoted = false; var escaped = false
            while (true) {
                val b = input.read()
                if (b < 0) return null
                val c = b.toChar()
                if (depth == 0 && c != '{') continue
                out.write(b)
                when {
                    escaped -> escaped = false
                    quoted -> if (c == '\\') escaped = true else if (c == '"') quoted = false
                    c == '"' -> quoted = true
                    c == '{' -> depth++
                    c == '}' -> if (--depth == 0) return out.toString("UTF-8")
                }
            }
        }
    }
}

/**
 * Follows one video in Kodi: jumps to where you were, keeps hearing where it is, and once it's over closes Kodi, so the
 * app that opened it is on screen again. Kodi is only closed after the video it was given.
 */
class KodiWatch(
    private val url: String,
    private val startMs: Long,
    private val remote: KodiRemote = KodiRemote(),
    private val stepMs: Long = 1_000,
    private val connectMs: Long = 60_000,
    private val openMs: Long = 90_000,
    /** How long Kodi may not answer before it counts as closed: it can hang for a while and go on. */
    private val lostMs: Long = 30_000,
    /** Where it is, how long it is, and whether it's playing (not paused). */
    private val onSpot: (Long, Long, Boolean) -> Unit = { _, _, _ -> },
) {
    enum class End { NO_ANSWER, NEVER_PLAYED, STOPPED, SOMETHING_ELSE, KODI_CLOSED, CAME_BACK }

    /** You're back in ValFlix without the video having stopped. */
    @Volatile var cameBack = false
    @Volatile var pos = 0L; private set
    @Volatile var dur = 0L; private set

    /** [closing] runs once it's over, before Kodi is told to close. */
    suspend fun run(closing: (End) -> Unit): End = withContext(Dispatchers.IO) {
        try {
            val end = follow()
            closing(end)
            if (end == End.STOPPED || end == End.CAME_BACK && dur > 0 && ours() != null) remote.call("Application.Quit")
            end
        } finally { remote.close() }
    }

    private suspend fun follow(): End {
        // Kodi may still be starting.
        var until = System.currentTimeMillis() + connectMs
        while (!remote.connect()) {
            if (cameBack) return End.CAME_BACK
            if (System.currentTimeMillis() > until) return End.NO_ANSWER
            delay(stepMs)
        }
        until = System.currentTimeMillis() + openMs
        var player: Int? = null
        while (player == null) {
            if (cameBack) return End.CAME_BACK
            if (System.currentTimeMillis() > until) return End.NEVER_PLAYED
            if (!remote.alive && !remote.connect()) { delay(stepMs); continue }
            player = ours()?.takeIf { spot(it) && dur > 0 }
            if (player == null) delay(stepMs)
        }
        if (startMs > 0 && startMs < dur - 60_000) {
            remote.call("Player.Seek", JSONObject().put("playerid", player).put("value", JSONObject().put("time", time(startMs))))
            pos = startMs
        }
        var gone = 0
        var lostAt = 0L
        while (true) {
            delay(stepMs)
            if (cameBack) return End.CAME_BACK
            if (!remote.alive && !remote.connect()) {
                if (lostAt == 0L) lostAt = System.currentTimeMillis()
                if (System.currentTimeMillis() - lostAt >= lostMs) return End.KODI_CLOSED
                continue
            }
            lostAt = 0L
            val active = remote.call("Player.GetActivePlayers") as? JSONArray ?: if (remote.alive) JSONArray() else continue
            if (video(active) == null) {
                // Twice in a row: there's a moment without a player while one opens.
                if (++gone >= 2) return End.STOPPED
                continue
            }
            gone = 0
            val now = ours()
            if (now == null) { if (remote.alive) return End.SOMETHING_ELSE else continue }
            spot(now)
        }
    }

    private fun video(players: JSONArray): Int? =
        (0 until players.length()).mapNotNull { players.optJSONObject(it) }.firstOrNull { it.optString("type") == "video" }?.optInt("playerid")

    /** The player showing the video Kodi was given, if that's what is on. */
    private fun ours(): Int? {
        val p = video(remote.call("Player.GetActivePlayers") as? JSONArray ?: return null) ?: return null
        val item = (remote.call("Player.GetItem", JSONObject().put("playerid", p).put("properties", JSONArray(listOf("file")))) as? JSONObject)?.optJSONObject("item")
        return p.takeIf { same(item?.optString("file").orEmpty(), url) }
    }

    private fun spot(player: Int): Boolean {
        val o = remote.call("Player.GetProperties", JSONObject().put("playerid", player).put("properties", JSONArray(listOf("time", "totaltime", "speed")))) as? JSONObject ?: return false
        val length = ms(o.optJSONObject("totaltime"))
        val at = ms(o.optJSONObject("time"))
        if (length > 0) dur = length
        // 0:00 is Kodi between states (opening, jumping), not a place.
        if (at > 0) pos = at
        if (dur > 0) onSpot(pos, dur, o.optDouble("speed", 1.0) != 0.0)
        return true
    }

    companion object {
        /** The same link, whatever has been done to what follows the "?" (sign-ins may be left out of what Kodi says). */
        fun same(said: String, given: String): Boolean {
            fun plain(s: String) = s.substringBefore('|').substringBefore('?').substringBefore('#').let { u -> runCatching { java.net.URLDecoder.decode(u.replace("+", "%2B"), "UTF-8") }.getOrDefault(u) }
                .replace(Regex("^(https?://)[^/@]*@"), "$1").trimEnd('/')
            return said.isNotBlank() && plain(said) == plain(given)
        }

        fun ms(t: JSONObject?): Long = if (t == null) 0L else t.optLong("hours") * 3_600_000 + t.optLong("minutes") * 60_000 + t.optLong("seconds") * 1_000 + t.optLong("milliseconds")

        fun time(ms: Long): JSONObject = JSONObject().put("hours", ms / 3_600_000).put("minutes", ms / 60_000 % 60).put("seconds", ms / 1_000 % 60).put("milliseconds", ms % 1_000)
    }
}
