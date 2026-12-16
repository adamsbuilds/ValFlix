package com.adamsbuilds.valflix

import com.adamsbuilds.valflix.core.Prefs
import com.adamsbuilds.valflix.scrape.TorrentIndexers
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

/** Torrent indexers are named after their site, not "Torrent indexer 2". */
@RunWith(RobolectricTestRunner::class)
class IndexerNameTest {
    private val tz = TorrentIndexers(Prefs(RuntimeEnvironment.getApplication()))

    @Test
    fun indexersTakeTheirSiteName() {
        assertEquals("Torrentsite", tz.nameFor("https://www.torrentsite.org/api", 1))
        assertEquals("Knaben", tz.nameFor("https://api.knaben.org/torznab", 2))
        assertEquals("1337x", tz.nameFor("http://192.168.1.10:9117/api/v2.0/indexers/1337x/results/torznab", 3))
        assertEquals("Jackett", tz.nameFor("http://192.168.1.10:9117/api/v2.0/indexers/all/results/torznab", 4))
        assertEquals("Prowlarr", tz.nameFor("http://192.168.1.10:9696/5", 5))
        assertEquals("Torrent indexer 6", tz.nameFor("http://nas:8080/torznab", 6))
    }
}
