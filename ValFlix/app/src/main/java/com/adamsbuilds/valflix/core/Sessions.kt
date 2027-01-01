package com.adamsbuilds.valflix.core

import java.io.File

/**
 * The saved logs of earlier sessions. Android starts ValFlix in the background too (the TV home row, a cloud check),
 * and such a start used to take the place of the evening before it: only sessions where ValFlix was open count, and
 * the last [KEEP] of those are kept.
 */
object Sessions {
    const val KEEP = 4
    /** In the log once ValFlix is on screen. */
    const val OPENED = "I/app: on screen"

    /** Was ValFlix open in this session? (Logs from before the mark was there: a longer one was.) Trouble is always kept. */
    fun counts(log: String): Boolean = OPENED in log || Regex("(?m)^\\S+ E/").containsMatchIn(log) ||
        ("session started · " in log && "· log 2" !in log && log.count { it == '\n' } > 25)

    fun file(dir: File, name: String, back: Int): File = File(dir, if (back == 1) "$name-previous.log" else "$name-previous$back.log")

    /** A new session starts: the one that was running becomes the last one, if it counts. */
    fun rotate(dir: File) {
        val app = File(dir, "app.log")
        val system = File(dir, "system.log")
        if (app.exists() && counts(app.readText())) {
            file(dir, "app", KEEP).delete()
            for (i in KEEP - 1 downTo 1) file(dir, "app", i).let { if (it.exists()) it.renameTo(file(dir, "app", i + 1)) }
            app.renameTo(file(dir, "app", 1))
            file(dir, "system", 1).delete()
            if (system.exists()) system.renameTo(file(dir, "system", 1))
        }
        app.delete()
        system.delete()
    }
}
