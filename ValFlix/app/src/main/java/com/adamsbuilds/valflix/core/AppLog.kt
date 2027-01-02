package com.adamsbuilds.valflix.core

import android.content.Context
import android.util.Log
import com.adamsbuilds.valflix.AppGraph
import com.adamsbuilds.valflix.BuildConfig
import com.adamsbuilds.valflix.CrashLog
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * What ValFlix has been doing (searches, scrapers, links, player errors), kept for Settings ›
 * Send log. Lines also go to the system log, which is included in the report.
 */
object AppLog {
    private const val MAX = 800
    private val lines = ArrayDeque<String>()
    private val time = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)

    // Kept on disk too, so a log sent after a restart (or a crash) still has the previous session.
    private var dir: java.io.File? = null
    private var out: java.io.Writer? = null
    private var written = 0L
    private const val MAX_FILE = 600_000L

    /** At app start: the last session's files are kept ([Sessions]), and a new session starts. */
    fun init(context: Context) = runCatching {
        val d = java.io.File(context.filesDir, "applog").apply { mkdirs() }
        dir = d
        Sessions.rotate(d)
        out = java.io.FileWriter(java.io.File(d, "app.log"), true).buffered()
        written = 0
        i("app", "session started · ${com.adamsbuilds.valflix.update.Updater.versionLabel} · ${SimpleDateFormat("EEE MMM d", Locale.US).format(Date())} · log 2")
        lastExit(context)
    }

    @Volatile private var seen = false
    /** ValFlix is on screen: this session is one to keep. */
    fun opened() {
        if (seen) return
        seen = true
        i("app", Sessions.OPENED.substringAfter(": "))
    }

    /**
     * How the last session ended, as Android tells it (Android 11 and up): a crash that ValFlix's own
     * crash report can't catch (one inside the video or audio decoder), Android closing it for memory,
     * or it freezing. Ordinary closes aren't logged.
     */
    private fun lastExit(context: Context) {
        if (android.os.Build.VERSION.SDK_INT < 30) return
        runCatching {
            val am = context.getSystemService(android.app.ActivityManager::class.java) ?: return
            val e = am.getHistoricalProcessExitReasons(context.packageName, 0, 1).firstOrNull() ?: return
            val why = when (e.reason) {
                android.app.ApplicationExitInfo.REASON_CRASH -> "crashed"
                android.app.ApplicationExitInfo.REASON_CRASH_NATIVE -> "crashed inside native code (a decoder or the system)"
                android.app.ApplicationExitInfo.REASON_ANR -> "froze and Android closed it"
                android.app.ApplicationExitInfo.REASON_LOW_MEMORY -> "closed by Android for memory"
                android.app.ApplicationExitInfo.REASON_SIGNALED -> "stopped by a signal (${e.status})"
                android.app.ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> "closed for using too much"
                android.app.ApplicationExitInfo.REASON_INITIALIZATION_FAILURE -> "failed to start"
                else -> return
            }
            val at = java.text.SimpleDateFormat("MM-dd HH:mm:ss", java.util.Locale.US).format(java.util.Date(e.timestamp))
            w("app", "last session $why at $at" + (e.description?.takeIf { it.isNotBlank() }?.let { " · ${it.take(200)}" } ?: "") +
                " · memory ${e.pss / 1024} MB")
            if (e.reason == android.app.ApplicationExitInfo.REASON_ANR) {
                val held = e.traceInputStream?.bufferedReader()?.useLines { mainThread(it) }.orEmpty()
                if (held.isNotEmpty()) w("app", "what it was doing when it froze: " + held.joinToString(" < "))
            }
        }
    }

    /** From Android's report on a freeze: what the main thread was in the middle of, innermost first. */
    fun mainThread(report: Sequence<String>): List<String> =
        report.dropWhile { !it.startsWith("\"main\"") }.drop(1).takeWhile { it.isNotBlank() }
            .map { it.trim() }.filter { it.startsWith("at ") || it.startsWith("native:") }
            .map { l -> if (l.startsWith("at ")) l.removePrefix("at ").substringBefore("(") else l.substringAfterLast("/").take(90) }
            .take(28).toList()

    /** Snapshot of the system log for this session (when ValFlix goes to the background, or crashes). */
    fun saveSystemLog() {
        val d = dir ?: return
        runCatching { java.io.File(d, "system.log").writeText(systemLog()) }
    }

    private fun systemLog(): String = runCatching {
        val proc = Runtime.getRuntime().exec(arrayOf("logcat", "-d", "-v", "time", "-t", "1500", "--pid=${android.os.Process.myPid()}"))
        proc.inputStream.bufferedReader().useLines { seq -> seq.joinToString("\n") { redact(it) } }
    }.getOrElse { "(not available: ${it.message})" }

    private fun previous(name: String, back: Int = 1): String? =
        dir?.let { Sessions.file(it, name, back) }?.takeIf { it.exists() }?.readText()?.ifBlank { null }

    fun i(tag: String, msg: String) = add("I", tag, msg)
    fun w(tag: String, msg: String) = add("W", tag, msg)
    fun e(tag: String, msg: String, t: Throwable? = null) =
        add("E", tag, msg + (t?.let { " — ${it.javaClass.simpleName}: ${it.message}" } ?: ""))

    fun add(level: String, tag: String, msg: String) {
        val line = "${time.format(Date())} $level/$tag: ${redact(msg)}"
        synchronized(lines) {
            lines.addLast(line)
            while (lines.size > MAX) lines.removeFirst()
            out?.let { w ->
                if (written < MAX_FILE) runCatching { w.write(line); w.write("\n"); w.flush(); written += line.length + 1 }
            }
        }
        runCatching {
            when (level) {
                "E" -> Log.e("ValFlix/$tag", msg)
                "W" -> Log.w("ValFlix/$tag", msg)
                else -> Log.i("ValFlix/$tag", msg)
            }
        }
    }

    private val secretParams = Regex("""(?i)\b([a-z_]*(?:key|token|secret|password|pass|auth|code))=([^&\s"']+)""")
    private val bearer = Regex("""(?i)(bearer|basic)\s+[A-Za-z0-9._\-+/=]+""")
    private val userInfo = Regex("""//[^/\s:@]+:[^/\s@]+@""")
    private val jsonSecrets = Regex("""(?i)"([a-z_]*(?:token|apikey|api_key|secret|password))"\s*:\s*"[^"]*"""")

    private val headerToken = Regex("""(?i)token="[^"]*"""")
    private val plexDirect = Regex("""(?i)\b(\d+)-(\d+)-\d+-\d+\.[0-9a-z]+\.plex\.direct""")
    /** Addresses of your own servers, and what a log shows instead ([shorten]). */
    private val shortened = java.util.concurrent.ConcurrentHashMap<String, String>()

    /** From now on [address] is logged as [short]. */
    fun shorten(address: String, short: String) { if (address.length > 3 && address != short) shortened[address] = short }

    /** Strips sign-in tokens, passwords and keys from anything that goes in a log. */
    fun redact(s: String): String = s
        .replace(secretParams) { "${it.groupValues[1]}=***" }
        .replace(bearer) { "${it.groupValues[1]} ***" }
        .replace(userInfo, "//***:***@")
        .replace(jsonSecrets) { "\"${it.groupValues[1]}\":\"***\"" }
        .replace(headerToken, "token=\"***\"")
        .replace(plexDirect) { "${it.groupValues[1]}-${it.groupValues[2]}-x-x.plex.direct" }
        .let { line -> shortened.entries.fold(line) { l, (address, short) -> if (address in l) l.replace(address, short) else l } }

    /** The full report: device, settings summary, ValFlix's own log, last crash and system log. */
    fun report(context: Context, graph: AppGraph): String {
        val sb = StringBuilder()
        sb.appendLine("ValFlix ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})")
        sb.appendLine("Android ${android.os.Build.VERSION.RELEASE} (API ${android.os.Build.VERSION.SDK_INT}) · ${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL}")
        sb.appendLine("Report made ${SimpleDateFormat("yyyy-MM-dd HH:mm:ss Z", Locale.US).format(Date())}")
        sb.appendLine()
        sb.appendLine("== Setup")
        runCatching {
            sb.appendLine("Accounts: " + graph.metaAccounts.joinToString { "${it.name} ${if (it.needsRelink) "linked (sign-in refused, needs relinking)" else if (it.linked) "linked" else "-"}" })
            // The id this install gives PunchPlay when linking (shortened): two devices showing the same one would
            // share one PunchPlay sign-in and end each other's.
            graph.prefs.str("punchplay.device_id").takeIf { it.length > 8 }?.let { sb.appendLine("PunchPlay device id: ${it.take(4)}…${it.takeLast(4)}") }
            sb.appendLine("Watch provider: ${graph.providers.current.name}")
            sb.appendLine("Debrid: " + graph.debrids.joinToString { "${it.name} ${if (it.needsRelink) "linked (sign-in refused, needs relinking)" else if (it.linked) "linked" else "-"}" })
            RateGuard.allowances().takeIf { it.isNotEmpty() }?.let { sb.appendLine("Daily allowances: " + it.joinToString(" · ")) }
            RateGuard.requestSummary().forEach { sb.appendLine("Requests · $it") }
            sb.appendLine("Scrapers on: " + graph.scrapers.enabledNames().joinToString().ifBlank { "none" } +
                graph.scrapers.torrents.checkers().let { c -> if (c.isEmpty()) "" else " · cache checker: " + c.joinToString { com.adamsbuilds.valflix.servers.ServerAddress.host(it) } })
            // Each add-on in its order: its name and the site it is on, nothing else of its address (no settings or keys).
            graph.scrapers.customAddons().forEachIndexed { i, base ->
                val off = if (graph.scrapers.isAddonOn(base)) "" else " (turned off)"
                sb.appendLine("  ${i + 1}. ${graph.scrapers.knownAddonName(base) ?: "Add-on"}$off · ${com.adamsbuilds.valflix.scrape.AddonLinks.forLog(base)}")
            }
            graph.servers.forLog().forEach { sb.appendLine(it) }
            val p = graph.prefs
            sb.appendLine("Player mode ${p.playerMode}${if (p.playerMode == 1) " (${p.playerApp.ifBlank { "not chosen" }})" else ""} · autoplay ${p.autoplay} · remember source ${p.rememberSource} · match frame rate ${p.matchFrameRate}")
            sb.appendLine(
                "Sources: max size movies ${p.sizeLimitGb(true).takeIf { it > 0 } ?: "none"} / episodes ${p.sizeLimitGb(false).takeIf { it > 0 } ?: "none"} GB · " +
                    "autoplay max ${p.autoplayMaxQuality.ifBlank { "any" }}, movies ${p.autoplaySizeGb(true).takeIf { it > 0 } ?: "any"} / episodes ${p.autoplaySizeGb(false).takeIf { it > 0 } ?: "any"} GB · " +
                    "qualities shown ${com.adamsbuilds.valflix.scrape.Release.QUALITY_ORDER.filter { p.qualityEnabled(it) }.joinToString(",")} · " +
                    "best of each ${if (p.perQuality == 0) "off" else p.perQuality} · sort ${p.sortMode} · priorities audio ${p.audioPriority.ifEmpty { listOf("off") }.joinToString(">")}, " +
                    "codec ${p.codecPriority.ifEmpty { listOf("off") }.joinToString(">")}, hdr ${p.hdrPriority.ifEmpty { listOf("off") }.joinToString(">")}, prefer IMAX ${p.preferImax} · wait for a better match ${p.autoplayWaitBetter} · " +
                    "hide uncached ${p.hideUncached} · cloud ${if (p.cloudScrape) "on" else "off"}${if (p.cloudAddPacks) " + packs" else ""} · " +
                    "anime audio ${p.animeAudio.ifBlank { "no preference" }}",
            )
            sb.appendLine("Subtitles ${p.subtitleMode} · size ${p.subtitleSize} · foreign ${p.foreignSubs.ifBlank { "off" }} · auto-fetch ${p.subsAuto} · sound ${p.soundMode} · listening on ${p.listeningOn} · HDR ${if (p.noHdr) "not on this TV" else "auto"} · DV ${p.dolbyVision} · OpenSubtitles ${if (graph.subtitles.signedIn) "signed in" else "anonymous"}")
        }
        // Every link, renewal and refusal of a sign-in, across restarts (the newest last).
        runCatching {
            val history = com.adamsbuilds.valflix.accounts.SignIn.historyLines(graph.prefs)
            if (history.isNotEmpty()) {
                sb.appendLine()
                sb.appendLine("== Sign-in history")
                history.forEach { sb.appendLine(it) }
            }
        }
        sb.appendLine()
        sb.appendLine("== ValFlix log (this session)")
        synchronized(lines) { lines.forEach { sb.appendLine(it) } }
        CrashLog.forLog(context)?.let {
            sb.appendLine()
            sb.appendLine("== Last crash")
            sb.appendLine(it)
        }
        sb.appendLine()
        sb.appendLine("== System log (this session)")
        sb.appendLine(systemLog())
        previous("app")?.let {
            sb.appendLine()
            sb.appendLine("== ValFlix log (previous session)")
            sb.appendLine(it.lines().takeLast(MAX).joinToString("\n"))
        }
        for (back in 2..Sessions.KEEP) previous("app", back)?.let {
            sb.appendLine()
            sb.appendLine("== ValFlix log ($back sessions ago)")
            sb.appendLine(it.lines().takeLast(500).joinToString("\n"))
        }
        previous("system")?.let {
            sb.appendLine()
            sb.appendLine("== System log (previous session)")
            sb.appendLine(it)
        }
        return sb.toString()
    }

    /** ValFlix's own log drop (a Cloudflare Worker); only the developer can read what's sent. */
    private const val DROP_URL = "https://valflix-logs.logs-valflix.workers.dev/upload"
    // Upload-only key for the log drop, from a build secret (it can't read anything).
    private val DROP_KEY get() = com.adamsbuilds.valflix.BuildConfig.LOG_UPLOAD_KEY

    /**
     * Sends [issue] (what the tester typed) with the report to the log drop. Returns the log's
     * short code, or null if it couldn't be sent.
     */
    suspend fun send(issue: String, report: String): String? {
        val note = issue.trim().take(2_000)
        val text = "Issue: $note\n\n$report"
        // The drop takes up to 1 MB. The newest is first, the oldest (the last session's system log) at the end.
        val body = if (text.length > 880_000) text.take(880_000) + "\n…" else text
        val headers = mapOf(
            "Content-Type" to "text/plain; charset=utf-8",
            "X-ValFlix-Key" to DROP_KEY,
            "X-ValFlix-Version" to com.adamsbuilds.valflix.update.Updater.versionLabel,
            "X-ValFlix-Device" to "${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL} - Android ${android.os.Build.VERSION.RELEASE}",
            "X-ValFlix-Note" to java.net.URLEncoder.encode(note.take(200), "UTF-8").replace("+", "%20"),
        ).mapValues { (_, v) -> v.map { if (it.code in 0x20..0x7e) it else '?' }.joinToString("") } // headers must be plain ASCII
        val r = Http.postJson(DROP_URL, body, headers, timeoutSec = 30)
        if (!r.ok) { w("log", "send failed: ${r.code}"); return null }
        val code = runCatching { JSONObject(r.body).optString("code") }.getOrNull()?.takeIf { it.isNotBlank() }
        // In the next log: which ones were said to have arrived, in case one can't be found.
        if (code != null) i("log", "sent as $code (${body.length / 1024} KB, ${note.length} letters typed)") else w("log", "sent, but no code came back (${r.code})")
        return code
    }
}
