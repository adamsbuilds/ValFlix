package com.adamsbuilds.valflix

import com.adamsbuilds.valflix.core.Sessions
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.file.Files

class SessionsTest {
    private val dir: File = Files.createTempDirectory("log").toFile()
    private val start = "22:19:08.253 I/app: session started · 0.1.147 (beta) · Thu Dec 31 · log 2\n"
    private fun run(log: String, system: String? = null) { File(dir, "app.log").writeText(log); system?.let { File(dir, "system.log").writeText(it) }; Sessions.rotate(dir) }
    private fun back(i: Int, name: String = "app") = Sessions.file(dir, name, i).takeIf { it.exists() }?.readText()

    @Test fun aStartInTheBackgroundDoesntPushOutTheEvening() {
        val evening = start + "22:19:09.000 ${Sessions.OPENED}\n22:20:00.000 I/search: evening\n"
        run(evening, "system evening")
        repeat(6) { run(start) }
        assertEquals(evening, back(1)); assertEquals("system evening", back(1, "system"))
        assertNull(back(2)); assertFalse(File(dir, "app.log").exists())
    }

    @Test fun theLastFourAreKept() {
        for (i in 1..6) run(start + "22:19:09.000 ${Sessions.OPENED}\nsession $i\n", "system $i")
        assertEquals(listOf(6, 5, 4, 3), (1..4).map { back(it)!!.trim().last().digitToInt() })
        assertNull(back(5)); assertEquals("system 6", back(1, "system"))
    }

    @Test fun troubleInTheBackgroundIsKept() {
        run(start + "22:19:10.000 E/cloud: it broke\n")
        assertNotNull(back(1))
    }

    /** Written by the version before this one, which had no mark: a longer one was a real one. */
    @Test fun logsFromBeforeTheMark() {
        val old = "22:19:08.253 I/app: session started · 0.1.146 (beta)\n"
        assertFalse(Sessions.counts(old)); assertTrue(Sessions.counts(old + "line\n".repeat(40)))
        assertFalse(Sessions.counts(start + "line\n".repeat(40)))
    }
}
