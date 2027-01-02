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

    /** Harry Potter on TVmaze: HBO Max without times, and HBO's own list with them. */
    @Test fun aTvChannelsTimesFillIn() {
        val own = JSONArray("""[{"season":1,"number":1,"type":"regular","airdate":"2026-12-25","airtime":"","airstamp":"2026-12-25T12:00:00+00:00"},
            {"season":1,"number":3,"type":"regular","airdate":"2027-01-03","airtime":"","airstamp":"2027-01-03T12:00:00+00:00"}]""")
        val day = java.time.LocalDate.of(2027, 1, 2)
        assertTrue(AirTimes.missesTime(own, day))
        assertFalse(AirTimes.missesTime(own, day.plusDays(30)))
        val hbo = JSONArray("""[{"name":"The Boy Who Lived","season":1,"number":1,"airdate":"2026-12-27","airtime":"20:00","airstamp":"2026-12-28T01:00:00+00:00",
              "_embedded":{"episodes":[{"season":1,"number":1,"airdate":"2026-12-25"}]}},
            {"name":"The Midnight Duel","season":1,"number":3,"airdate":"2027-01-03","airtime":"20:01","airstamp":"2027-01-04T01:01:00+00:00",
              "_embedded":{"episodes":[{"season":1,"number":3,"airdate":"2027-01-03"}]}}]""")
        // Not the first: HBO had it two days after it was out.
        assertEquals(mapOf((1 to 3) to java.time.Instant.parse("2027-01-04T01:01:00Z").toEpochMilli()), AirTimes.onTvTimes(hbo))
        val lists = JSONArray("""[{"id":7,"dvd_release":true},{"id":8,"streaming_premiere":true},{"id":5691,"broadcast_premiere":true,"dvd_release":false},{"id":9}]""")
        assertEquals(listOf(5691, 8), com.adamsbuilds.valflix.accounts.TvMaze.premieres(lists))
    }

    /** Midnight in New York is what the services put when they don't know: Harry Potter is on at 8 PM. */
    @Test fun midnightInAmericaIsNoTime() {
        val ny = java.time.ZoneId.of("America/New_York")
        fun at(s: String) = java.time.Instant.parse(s)
        assertTrue(AirTimes.noTimeKnown(at("2027-01-03T05:00:00Z"), ny))
        assertTrue(AirTimes.noTimeKnown(at("2026-07-05T04:00:00Z"), ny))
        assertFalse(AirTimes.noTimeKnown(at("2027-01-04T01:00:00Z"), ny))
        // The same midnight, sent as UTC (Simkl) or for a show marked as European (Trakt).
        assertTrue(AirTimes.noTimeKnown(at("2027-01-03T05:00:00Z"), java.time.ZoneOffset.UTC))
        assertTrue(AirTimes.noTimeKnown(at("2027-01-03T05:00:00Z"), java.time.ZoneId.of("Europe/London")))
        assertTrue(AirTimes.noTimeKnown(at("2027-01-03T05:00:00Z"), java.time.ZoneId.of("America/Los_Angeles")))
        // 2 PM in Tokyo.
        assertFalse(AirTimes.noTimeKnown(at("2027-01-03T05:00:00Z"), java.time.ZoneId.of("Asia/Tokyo")))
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
