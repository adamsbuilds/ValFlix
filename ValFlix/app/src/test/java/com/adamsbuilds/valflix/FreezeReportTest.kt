package com.adamsbuilds.valflix

import com.adamsbuilds.valflix.core.AppLog
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** What's kept of Android's report when ValFlix froze. */
@RunWith(RobolectricTestRunner::class)
class FreezeReportTest {
    @Test fun theMainThreadOnly() {
        val report = """
            |----- pid 30469 at 2027-01-02 14:02:10 -----
            |"Signal Catcher" daemon prio=10 tid=5 Runnable
            |  at other.Thing.run(Thing.java:1)
            |
            |"main" prio=5 tid=1 Native
            |  | group="main" sCount=1 dsCount=0
            |  native: #00 pc 0009  /apex/com.android.runtime/lib64/bionic/libc.so (__ioctl+8)
            |  at android.media.AudioSystem.getDevices(Native method)
            |  at com.adamsbuilds.valflix.player.PlayerActivity.onDestroy(PlayerActivity.kt:3830)
            |
            |"OkHttp" prio=5 tid=9 Waiting
            |  at java.lang.Object.wait(Native method)
        """.trimMargin()
        assertEquals(
            listOf("libc.so (__ioctl+8)", "android.media.AudioSystem.getDevices", "com.adamsbuilds.valflix.player.PlayerActivity.onDestroy"),
            AppLog.mainThread(report.lineSequence()),
        )
    }
}
