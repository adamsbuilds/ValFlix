package com.adamsbuilds.valflix

import com.adamsbuilds.valflix.accounts.AirDates
import com.adamsbuilds.valflix.accounts.AirDates.Ep
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

class AirDatesTest {
    private val file = File.createTempFile("air", ".txt").also { it.delete() }
    private var time = 1_000_000_000_000L
    private var day = "2026-12-30"
    private val asked = AtomicInteger()
    private var answer: List<Ep> = listOf(Ep(1, "2026-12-01", "/a.jpg"), Ep(2, "2026-12-08", "/b.jpg"), Ep(3, "2027-01-05"), Ep(4, ""))
    private var early: Map<Pair<Int, Int>, Ep> = emptyMap()
    private fun dates() = AirDates(file, fetch = { _, _ -> asked.incrementAndGet(); delay(30); answer }, sooner = { early }, now = { time }, today = { day })
    private val DAY = 24 * 3_600_000L

    @Test fun bothRowsAskOnce() = runBlocking {
        val d = dates()
        val got = (1..2).flatMap { (1..50).map { show -> async { d.of(show, 1, 2) } } }.awaitAll()
        assertTrue(got.all { it == Ep(2, "2026-12-08", "/b.jpg") })
        assertEquals(50, asked.get())
    }

    @Test fun whatHasAiredIsKeptForTheNextStart() = runBlocking {
        dates().let { it.of(7, 1, 1); it.saveNow() }
        time += 3 * DAY
        val d = dates()
        assertEquals(Ep(1, "2026-12-01", "/a.jpg"), d.of(7, 1, 1))
        // The one after it as well, so watching one doesn't mean asking again.
        assertEquals("2026-12-08", d.of(7, 1, 2)?.date)
        assertEquals(1, asked.get())
        time += 40 * DAY
        d.of(7, 1, 1)
        assertEquals("looked at again after some weeks", 2, asked.get())
    }

    @Test fun whatHasntAiredIsAskedAgain() = runBlocking {
        dates().let { assertEquals("2027-01-05", it.of(7, 1, 3)?.date); it.saveNow() }
        time += DAY
        answer = answer.map { if (it.number == 3) Ep(3, "2027-02-01") else it }
        assertEquals("the new date", "2027-02-01", dates().of(7, 1, 3)?.date)
        assertEquals(2, asked.get())
    }

    @Test fun noAnswerKeepsWhatWasKnown() = runBlocking {
        dates().let { it.of(7, 1, 1); it.saveNow() }
        time += 60 * DAY
        answer = emptyList()
        assertEquals("2026-12-01", dates().of(7, 1, 1)?.date)
        assertNull(dates().of(8, 1, 1))
    }

    @Test fun anEpisodeOutEarlyHasTheEarlierDate() = runBlocking {
        early = mapOf((1 to 3) to Ep(3, "2026-12-29", "/c.jpg"))
        assertEquals(Ep(3, "2026-12-29", "/c.jpg"), dates().of(7, 1, 3))
        assertEquals("2026-12-08", dates().of(7, 1, 2)?.date)
    }

    @Test fun aMissingPictureIsLookedForTheNextDay() = runBlocking {
        answer = listOf(Ep(1, "2026-12-30"))
        dates().let { it.of(7, 1, 1); it.saveNow() }
        time += 2 * 3_600_000L; assertNull(dates().of(7, 1, 1)?.still); assertEquals(1, asked.get())
        time += DAY; answer = listOf(Ep(1, "2026-12-30", "/new.jpg"))
        assertEquals("/new.jpg", dates().of(7, 1, 1)?.still)
    }

    @Test fun aBrokenFileIsIgnored() = runBlocking {
        file.writeText("nonsense\n7:1|x|1=2026\n7:1\n|||\n")
        assertEquals("2026-12-01", dates().of(7, 1, 1)?.date)
    }
}
