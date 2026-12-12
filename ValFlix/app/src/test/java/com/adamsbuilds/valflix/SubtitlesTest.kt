package com.adamsbuilds.valflix

import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.adamsbuilds.valflix.core.Prefs
import com.adamsbuilds.valflix.subs.OpenSubtitles
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.io.File

/** OpenSubtitles: the file fingerprint, release matching, and a real search + download. */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class SubtitlesTest {
    @Test fun fingerprintAddsSizeAndBothEnds() {
        val head = ByteArray(65536) { ((it * 7) % 256).toByte() }
        val tail = ByteArray(65536) { ((it * 13 + 5) % 256).toByte() }
        assertEquals("c03fc040c042ad40", OpenSubtitles.hashFrom(200000, head, tail))
    }

    @Test fun closestReleaseScoresHighest() {
        val playing = OpenSubtitles.words("The.Lord.Of.The.Rings.The.Rings.Of.Power.S03E08.2160p.WEB-DL.DV.HDR10+[Ben The Men].mp4")
        val same = OpenSubtitles.similarity(playing, OpenSubtitles.words("The.Lord.of.the.Rings.The.Rings.of.Power.S03E08.2160p.WEB-DL"))
        val other = OpenSubtitles.similarity(playing, OpenSubtitles.words("Rings.of.Power.S03E08.720p.HDTV.x264-KILLERS"))
        assertTrue("$same > $other", same > other)
    }

    @Test fun frameRateMismatchOnlyWhenBothKnown() {
        fun sub(fps: Double) = com.adamsbuilds.valflix.subs.SubResult(1, "en", "x", 0, false, false, false, false, fps = fps)
        assertTrue(sub(25.0).fpsMismatch(23.976f))
        assertTrue(!sub(23.976).fpsMismatch(23.976f))
        assertTrue(!sub(23.98).fpsMismatch(23.976f))
        assertTrue(!sub(0.0).fpsMismatch(23.976f))
        assertTrue(!sub(25.0).fpsMismatch(null))
    }

    /** Real OpenSubtitles calls with ValFlix's key: a movie, an episode, then one download. */
    @Test fun liveSearchAndDownload() {
        val os = OpenSubtitles(Prefs(ApplicationProvider.getApplicationContext()))
        val out = StringBuilder()
        runBlocking {
            val movie = os.search(27205, null, null, listOf("en", "es"), null, "Inception.2010.1080p.BluRay.x264", 23.976f)
            out.appendLine("Inception: ${movie?.size} results")
            movie?.take(5)?.forEach { out.appendLine("  ${it.language} ${it.downloads} hash=${it.hashMatch} fps=${it.fps} trusted=${it.trusted} ${it.release}") }
            val ep = os.search(84773, 2, 3, listOf("en"), null, null)
            out.appendLine("Rings of Power S2E3: ${ep?.size} results")
            ep?.take(3)?.forEach { out.appendLine("  ${it.language} ${it.downloads} forced=${it.forced} ${it.release}") }
            val first = movie?.firstOrNull()
            if (first != null) {
                val d = os.download(first, File("build/screens/subs"))
                out.appendLine("download: file=${d.file?.length()} bytes, error=${d.error}, remaining=${d.remaining}")
                d.file?.readLines()?.take(8)?.forEach { out.appendLine("  | $it") }
            }
        }
        File("build/screens").apply { mkdirs() }.resolve("subtitles_live.txt").writeText(out.toString())
    }
}
