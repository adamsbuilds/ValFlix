package com.adamsbuilds.valflix

import com.adamsbuilds.valflix.accounts.AirTimes
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** Episode air times from TVmaze, and the check against TMDb's date. */
@RunWith(RobolectricTestRunner::class)
class AirTimesTest {
    @Test fun readsTvmazeEpisodes() {
        val eps = JSONArray(
            """[
            {"season":2,"number":4,"type":"regular","airdate":"2026-12-14","airtime":"22:00","airstamp":"2026-12-14T13:00:00+00:00"},
            {"season":2,"number":9,"type":"regular","airdate":"2026-12-29","airtime":"","airstamp":"2026-12-29T12:00:00+00:00"},
            {"season":0,"number":1,"type":"significant_special","airdate":"2026-12-30","airtime":"20:00","airstamp":"2026-12-30T11:00:00+00:00"},
            {"season":2,"number":5,"type":"insignificant_special","airdate":"2026-12-15","airtime":"20:00","airstamp":"2026-12-15T11:00:00+00:00"}
            ]""",
        )
        val times = AirTimes.parseTvmaze(eps)
        assertEquals(java.time.Instant.parse("2026-12-14T13:00:00Z").toEpochMilli(), times[2 to 4])
        // No set time: TVmaze's noon placeholder isn't used.
        assertNull(times[2 to 9])
        assertEquals(1, times.size)
    }

    /** Midnight in New York is what the services put when they don't know: Harry Potter is on at 8 PM. */
    @Test fun midnightInAmericaIsNoTime() {
        val ny = java.time.ZoneId.of("America/New_York")
        fun at(s: String) = java.time.Instant.parse(s)
        assertTrue(AirTimes.noTimeKnown(at("2027-01-03T05:00:00Z"), ny))
        assertTrue(AirTimes.noTimeKnown(at("2026-07-05T04:00:00Z"), ny))
        assertFalse(AirTimes.noTimeKnown(at("2027-01-04T01:00:00Z"), ny))
        // 3 AM Eastern: Netflix.
        assertFalse(AirTimes.noTimeKnown(at("2027-01-03T08:00:00Z"), ny))
        assertFalse(AirTimes.noTimeKnown(at("2027-01-02T15:00:00Z"), java.time.ZoneId.of("Asia/Tokyo")))
    }

    @Test fun timeMustBeNearTmdbsDate() {
        val kst10pm = java.time.Instant.parse("2026-12-14T13:00:00Z").toEpochMilli()
        assertTrue(AirTimes.sameDay(kst10pm, "2026-12-14"))
        // A US 9 PM Eastern show is already the next day in UTC.
        val et9pm = java.time.Instant.parse("2026-12-15T02:00:00Z").toEpochMilli()
        assertTrue(AirTimes.sameDay(et9pm, "2026-12-14"))
        // A week out: the services number this episode differently.
        assertFalse(AirTimes.sameDay(kst10pm, "2026-12-21"))
        assertTrue(AirTimes.sameDay(kst10pm, ""))
    }
}
