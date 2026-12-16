package com.adamsbuilds.valflix.accounts

import com.adamsbuilds.valflix.core.AppLog
import com.adamsbuilds.valflix.core.HttpResult
import com.adamsbuilds.valflix.core.Prefs
import com.adamsbuilds.valflix.core.str
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject

/**
 * Keeps one service's code sign-in renewed without losing it (PunchPlay, MDBList, Simkl, Real-Debrid;
 * Trakt has its own copy of the same rules).
 *
 * At most services a renewal code works once: the service swaps it for a new pair, and sending the old
 * one again later ends the whole sign-in. So a renewal is sent once (never quietly resent by the
 * network library), runs one at a time, and its new pair is on storage before anything else happens,
 * so an update or Android closing ValFlix a moment later can't lose it. Leaving the page that asked
 * for it doesn't stop it either: once sent, its answer is waited for and saved (an answer thrown away
 * leaves ValFlix holding a spent code, and sending that later ends the sign-in). A renewal that got no
 * answer is resent with the same code only inside the window the service allows ([resendWindowMs],
 * PunchPlay: 60 seconds from the first send, so ValFlix stops at 45); otherwise it waits a minute.
 *
 * When the service says the sign-in is gone, ValFlix unlinks it ([onGone]) and Home says so once.
 * Every link, renewal and refusal goes in a short history that survives restarts (shown in Send log).
 */
class SignIn(
    private val prefs: Prefs,
    /** Settings prefix and log tag, e.g. "punchplay". */
    private val tag: String,
    val service: String,
    private val tokenKey: String,
    private val refreshKey: String,
    private val expiresKey: String,
    /** How long before the access token runs out it's renewed. */
    private val earlySec: Long,
    /** Resends of a renewal that got no answer, a few seconds apart, with the same code. */
    private val quickRetries: Int = 0,
    /** Resends only while this long has passed since the first send (0: no limit beyond [quickRetries]). */
    private val resendWindowMs: Long = 0,
    /** Sends the renewal once (Http.postJsonOnce / postFormOnce). */
    private val send: suspend (code: String) -> HttpResult,
    /** What to store from a new sign-in (linked or renewed). */
    private val values: (JSONObject) -> Map<String, Any?>,
    /** The service ended this sign-in: unlink it. */
    private val onGone: () -> Unit = {},
) {
    enum class Renewal { RENEWED, NOT_DUE, GONE, NO_ANSWER }

    private val lock = Mutex()
    @Volatile private var pausedUntil = 0L
    @Volatile private var forcedAt = 0L
    @Volatile private var lastForced = Renewal.NOT_DUE
    private val rejectedKey = "$tag.rejected"

    init { all += this }

    /** The service no longer accepts this sign-in: it has to be linked again. */
    val rejected: Boolean get() = prefs.bool(rejectedKey, false)

    /** A newly linked sign-in, on storage at once. */
    fun save(o: JSONObject) {
        prefs.setNow(values(o) + (rejectedKey to null))
        pausedUntil = 0L
        history(prefs, service, "linked · code ${fingerprint(o.optString("refresh_token"))}")
    }

    /** Unlinked: forget that it was refused. */
    fun forget() {
        prefs.remove(rejectedKey)
    }

    /** Gone for good: unlinked, with one note on Home. */
    private fun reject(why: String) {
        AppLog.w(tag, "$why: $service unlinked, link it again in Settings")
        history(prefs, service, "ended by $service ($why) · unlinked")
        runCatching { onGone() }
        prefs.remove(rejectedKey)
        alerts.value = alerts.value + service
    }

    /** Renews when it's due (or [force], at most once a minute). */
    suspend fun ensureFresh(force: Boolean = false): Renewal = lock.withLock {
        if (rejected) return@withLock Renewal.GONE
        val code = prefs.str(refreshKey)
        if (code.isBlank() || prefs.str(tokenKey).isBlank()) return@withLock Renewal.NOT_DUE
        val now = System.currentTimeMillis()
        if (now < pausedUntil) return@withLock Renewal.NO_ANSWER
        if (force) {
            // Several calls refused at once: one renewal is enough.
            if (now - forcedAt < 60_000) return@withLock lastForced
            forcedAt = now
        } else {
            val expires = prefs.long(expiresKey)
            if (expires == 0L || now / 1000 < expires - earlySec) return@withLock Renewal.NOT_DUE
        }
        renew(code).also { if (force) lastForced = it }
    }

    /** When renewals were sent this run: PunchPlay allows 20 an hour on one sign-in, so many in a row get logged. */
    private val sentAt = java.util.ArrayDeque<Long>()

    private fun countRenewal() {
        val now = System.currentTimeMillis()
        synchronized(sentAt) {
            sentAt.addLast(now)
            while (sentAt.isNotEmpty() && now - sentAt.first() > 3_600_000L) sentAt.removeFirst()
            if (sentAt.size >= 8) AppLog.w(tag, "${sentAt.size} sign-in renewals in the last hour (some services refuse more than 20)")
        }
    }

    private suspend fun renew(code: String): Renewal = withContext(NonCancellable) { renewOnce(code) }

    private suspend fun renewOnce(code: String): Renewal {
        countRenewal()
        var last = ""
        val firstSent = System.currentTimeMillis()
        for (attempt in 0..quickRetries) {
            if (attempt > 0) {
                val wait = 5_000L * attempt
                // Past the service's window a resend of a code it did take ends the sign-in: stop and wait instead.
                if (resendWindowMs > 0 && System.currentTimeMillis() + wait - firstSent > resendWindowMs) break
                delay(wait)
            }
            val r = send(code)
            val o = r.obj()?.takeIf { it.str("access_token") != null }
            if (o != null) {
                prefs.setNow(values(o) + (rejectedKey to null))
                pausedUntil = 0L
                history(prefs, service, "renewed" + (if (attempt > 0) " on try ${attempt + 1}" else "") + " · sent ${fingerprint(code)} · got ${fingerprint(o.optString("refresh_token"))}")
                val until = prefs.long(expiresKey).takeIf { it > 0 }?.let {
                    " (good until " + java.text.SimpleDateFormat("MMM d HH:mm", java.util.Locale.US).format(java.util.Date(it * 1000)) + ")"
                }.orEmpty()
                AppLog.i(tag, "sign-in renewed" + (if (attempt > 0) " on try ${attempt + 1}" else "") + until)
                return Renewal.RENEWED
            }
            last = "HTTP ${r.code} ${r.body.take(160)}"
            // A clear refusal: the code is spent or the sign-in was ended on the service.
            if (r.code in listOf(400, 401, 403)) {
                reject("sent ${fingerprint(code)}, answer $last")
                return Renewal.GONE
            }
            // Too many requests: the code wasn't used, so wait rather than resend.
            if (r.code == 429) break
            // No answer or a server error: the service may have taken the code, so resend it while that's allowed.
        }
        pausedUntil = System.currentTimeMillis() + 60_000
        AppLog.w(tag, "couldn't renew the sign-in: $last (trying again in a minute)")
        history(prefs, service, "no answer · sent ${fingerprint(code)} · $last".take(200))
        return Renewal.NO_ANSWER
    }

    /** A signed-in request: renewed first when due; a 401 renews once and tries again. */
    suspend fun call(request: suspend () -> HttpResult): HttpResult {
        // Refused before this version (when it stayed linked as "Sign-in expired"): unlink it now.
        if (rejected) { reject("refused earlier"); return expired() }
        if (ensureFresh() == Renewal.GONE) return expired()
        var r = request()
        if (r.code == 401) {
            when (ensureFresh(force = true)) {
                Renewal.RENEWED -> {
                    r = request()
                    if (r.code == 401) AppLog.w(tag, "still refused after renewing the sign-in: ${r.body.take(160)}")
                }
                Renewal.NOT_DUE, Renewal.NO_ANSWER -> Unit
                Renewal.GONE -> return expired()
            }
        }
        return r
    }

    private fun expired() =
        HttpResult(401, """{"error":"signin_expired","message":"$service sign-in expired. Link $service again in Settings › Accounts"}""")

    /** Waits for a renewal that's under way to finish and be saved (before an update closes ValFlix). */
    suspend fun await() { lock.withLock { } }

    companion object {
        private val all = java.util.concurrent.CopyOnWriteArrayList<SignIn>()

        /** Services just unlinked because their sign-in ended: Home tells you once, then clears it. */
        val alerts = MutableStateFlow<Set<String>>(emptySet())

        /** A few characters of a code (never the whole thing), to tell codes apart in the history. */
        fun fingerprint(code: String): String = if (code.length < 12) "(none)" else code.take(4) + "…" + code.takeLast(4)

        private const val HISTORY = "signin.history"

        /** One line in the sign-in history (the last 40 kept, across restarts). */
        fun history(prefs: Prefs, service: String, event: String) {
            val stamp = java.text.SimpleDateFormat("MM-dd HH:mm:ss", java.util.Locale.US).format(java.util.Date())
            val lines = prefs.str(HISTORY).split('\n').filter { it.isNotBlank() } + "$stamp $service: $event"
            prefs.setNow(mapOf(HISTORY to lines.takeLast(40).joinToString("\n")))
        }

        fun historyLines(prefs: Prefs): List<String> = prefs.str(HISTORY).split('\n').filter { it.isNotBlank() }

        suspend fun awaitAll() { all.forEach { it.await() } }
    }
}
