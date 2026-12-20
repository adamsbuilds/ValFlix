package com.adamsbuilds.valflix.accounts

import com.adamsbuilds.valflix.core.HttpResult
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Spaces calls to a service at least [gapMs] apart, so ValFlix stays inside its rate limits
 * (Simkl: 1 write a second; MDBList: about 3 reads and 1 write a second).
 */
class Pacer(private val gapMs: Long) {
    private val lock = Mutex()
    private var next = 0L

    suspend fun <T> run(block: suspend () -> T): T {
        val wait = lock.withLock {
            val now = System.currentTimeMillis()
            val slot = maxOf(now, next)
            next = slot + gapMs
            slot - now
        }
        if (wait > 0) delay(wait)
        return block()
    }

    /**
     * Runs a request; on "too many requests" waits as asked (up to 10 s) and tries once more. Not when
     * the service is paused ([com.adamsbuilds.valflix.core.RateGuard] answered for it): that's a longer
     * wait, and screens keep what they have meanwhile.
     */
    suspend fun call(block: suspend () -> HttpResult): HttpResult {
        val first = run(block)
        if (first.code != 429 || first.body.contains("\"error\":\"paused\"")) return first
        val after = first.header("retry-after")?.toLongOrNull()?.coerceIn(1, 10) ?: 3
        delay(after * 1000)
        return run(block)
    }
}

/**
 * A small time-limited cache for one value (a service's library), dropped after writes. With a
 * [stamp] (the service's "anything changed?" answer), an old value is kept for as long as the service
 * says nothing changed, so a big library isn't read again just because time passed. A failed load
 * keeps the old value.
 */
class Cached<T>(private val maxAgeMs: Long, private val stamp: ChangeStamp? = null) {
    @Volatile private var value: Pair<Long, T>? = null
    @Volatile private var valueStamp: String? = null
    private val lock = Mutex()

    suspend fun get(load: suspend () -> T?): T? = lock.withLock {
        val held = value
        if (held != null && System.currentTimeMillis() - held.first < maxAgeMs) return@withLock held.second
        val now = stamp?.current()
        if (held != null && now != null && now == valueStamp) {
            value = System.currentTimeMillis() to held.second
            return@withLock held.second
        }
        val fresh = load() ?: return@withLock held?.second
        value = System.currentTimeMillis() to fresh
        valueStamp = now
        fresh
    }

    /**
     * A value kept from an earlier run (with the stamp it was read at), used while the service says nothing
     * changed since. Only when nothing is held yet.
     */
    fun seed(v: T, s: String?) { if (value == null) { value = 0L to v; valueStamp = s } }

    /** Read it again next time (after a change ValFlix made itself). */
    fun drop() { value = null; valueStamp = null; stamp?.drop() }

    /**
     * Ask the stamp next time instead of trusting the value's age: something may have changed, so the
     * value is read again only if the stamp says it did.
     */
    fun recheck() { value = value?.let { 0L to it.second } }
}

/**
 * A service's "anything changed?" answer (Trakt's last activities, Simkl's activities, MDBList's last
 * activities, PunchPlay's change feed), asked at most once a [gapMs] and shared by everything that
 * reads that service, so one cheap call decides whether a big list is read again.
 */
class ChangeStamp(private val gapMs: Long = 60_000L, private val fetch: suspend () -> String?) {
    private val lock = Mutex()
    @Volatile private var at = 0L
    @Volatile private var value: String? = null

    /**
     * The current stamp, or null when the service didn't answer (then nothing counts as unchanged). No
     * answer is kept for 30 seconds too, so a page of rows doesn't ask a busy or paused service once per row.
     */
    suspend fun current(): String? = lock.withLock {
        val age = System.currentTimeMillis() - at
        if (value != null && age < gapMs) return@withLock value
        if (value == null && at != 0L && age < minOf(gapMs, 30_000L)) return@withLock null
        val fresh = runCatching { fetch() }.getOrNull()
        at = System.currentTimeMillis()
        value = fresh
        fresh
    }

    /** Ask again next time (ValFlix just changed something there). */
    fun drop() { at = 0L }
}
