package com.adamsbuilds.valflix

import com.adamsbuilds.valflix.scrape.Waits
import com.adamsbuilds.valflix.ui.waitingLine
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class WaitsTest {
    private val none = emptySet<String>()

    @Test fun oneThatsSlowDoesntHoldUpTheOthers() = runBlocking(Dispatchers.Default) {
        val told = ArrayList<Set<String>>()
        val jobs = mapOf("rd" to async { none }, "pm" to async { delay(100); setOf("a") }, "tb" to async { delay(20_000); setOf("a") })
        val at = System.currentTimeMillis()
        val got = Waits.enough(jobs, 300, waiting = { told += it }) { it.isNotEmpty() }
        val took = System.currentTimeMillis() - at
        assertTrue("$took", took in 350..3_000)
        assertEquals(mapOf("rd" to none, "pm" to setOf("a")), got)
        assertTrue(setOf("tb") in told); assertEquals(none, told.last())
        coroutineContext.cancelChildren()
    }

    /** Real-Debrid always says "nothing" straight away: that doesn't start the clock on the ones that can tell. */
    @Test fun anEmptyAnswerDoesntCutTheRestShort() = runBlocking(Dispatchers.Default) {
        val got = Waits.enough(mapOf("rd" to async { none }, "tb" to async { delay(700); setOf("a") }), 200) { it.isNotEmpty() }
        assertEquals(setOf("a"), got["tb"])
    }

    @Test fun cloudsHaveAFixedTime() = runBlocking(Dispatchers.Default) {
        val late = CompletableDeferred<Int>()
        val at = System.currentTimeMillis()
        val got = Waits.enough(mapOf("tb" to late, "pm" to async { 1 }), 300, fromStart = true) { true }
        assertEquals(mapOf("pm" to 1), got); assertTrue(System.currentTimeMillis() - at in 250..3_000)
    }

    @Test fun allInIsAllIn() = runBlocking(Dispatchers.Default) {
        val at = System.currentTimeMillis()
        assertEquals(2, Waits.enough(mapOf("a" to async { 1 }, "b" to async { 2 }), 5_000, fromStart = true) { true }.size)
        assertTrue(Waits.enough(emptyMap<String, kotlinx.coroutines.Deferred<Int>>(), 5_000) { true }.isEmpty())
        // One that failed has no answer, and isn't waited for.
        val bad = CompletableDeferred<Int>().also { it.completeExceptionally(IllegalStateException()) }
        assertEquals(setOf("a"), Waits.enough(mapOf("a" to async { 1 }, "b" to bad), 5_000) { true }.keys)
        assertTrue(System.currentTimeMillis() - at < 3_000)
    }

    @Test fun itSaysWhatItsWaitingFor() {
        assertEquals("Waiting for TorBox…", waitingLine("TorBox", listOf("Premiumize"), listOf("Comet")))
        assertEquals("Waiting for Comet and Torrentio…", waitingLine(null, listOf("TorBox"), listOf("Comet", "Torrentio")))
        assertEquals("Waiting for TorBox…", waitingLine(null, listOf("TorBox"), emptyList()))
        assertEquals("Waiting for A, B and 2 more…", waitingLine(null, emptyList(), listOf("A", "B", "C", "D")))
        assertNull(waitingLine(null, emptyList(), emptyList()))
    }
}
