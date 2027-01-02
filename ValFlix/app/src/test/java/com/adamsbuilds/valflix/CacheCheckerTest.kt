package com.adamsbuilds.valflix

import com.adamsbuilds.valflix.scrape.CacheChecker
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class CacheCheckerTest {
    @Test
    fun onlyAStremThruIndexerCanSay() {
        assertEquals("https://st.example.com", CacheChecker.server("https://st.example.com/v0/torznab"))
        assertEquals("https://st.example.com", CacheChecker.server("https://st.example.com/v0/torznab/api?t=caps"))
        assertEquals("http://192.168.1.10:8080", CacheChecker.server("http://192.168.1.10:8080/v0/torznab/"))
        assertNull(CacheChecker.server("http://192.168.1.10:9117/api/v2.0/indexers/all/results/torznab"))
        assertNull(CacheChecker.server("https://comet.example.com/torznab"))
        assertNull(CacheChecker.server(""))
    }

    @Test
    fun aKeyOnlyGoesSomewhereSafe() {
        assertTrue(CacheChecker.safe("https://st.example.com"))
        assertTrue(CacheChecker.safe("http://192.168.1.10:8080"))
        assertFalse(CacheChecker.safe("http://st.example.com"))
    }

    @Test
    fun onlyCachedCounts() {
        val a = JSONObject("""{"data":{"items":[{"hash":"AAA1","status":"cached","files":[]},{"hash":"bbb2","status":"unknown"},{"hash":"","status":"cached"}]}}""")
        assertEquals(setOf("aaa1"), CacheChecker.cached(a))
        assertEquals(emptySet<String>(), CacheChecker.cached(JSONObject("""{"error":{"code":"FORBIDDEN"}}""")))
        assertEquals(emptySet<String>(), CacheChecker.cached(null))
    }
}
