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

    /** Runs a request; on "too many requests" waits as asked (up to 10 s) and tries once more. */
    suspend fun call(block: suspend () -> HttpResult): HttpResult {
        val first = run(block)
        if (first.code != 429) return first
        val after = first.header("retry-after")?.toLongOrNull()?.coerceIn(1, 10) ?: 3
        delay(after * 1000)
        return run(block)
    }
}

/** A small time-limited cache for one value (a service's library), dropped after writes. */
class Cached<T>(private val maxAgeMs: Long) {
    @Volatile private var value: Pair<Long, T>? = null
    private val lock = Mutex()

    suspend fun get(load: suspend () -> T?): T? = lock.withLock {
        value?.takeIf { System.currentTimeMillis() - it.first < maxAgeMs }?.let { return@withLock it.second }
        val fresh = load() ?: return@withLock value?.second
        value = System.currentTimeMillis() to fresh
        fresh
    }

    fun drop() { value = null }
}
