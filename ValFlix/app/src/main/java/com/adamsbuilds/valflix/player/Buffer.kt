package com.adamsbuilds.valflix.player

import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.LoadControl
import com.adamsbuilds.valflix.core.AppLog

/**
 * Settings › Buffer size. Standard keeps the player's own buffer (about 50 seconds, capped near
 * 130 MB, which a 4K remux fills in only 10–15 seconds). Large and Extra large load further ahead,
 * but never past a share of this device's memory, so low-memory TVs can't run out.
 */
@OptIn(UnstableApi::class)
object PlayerBuffer {
    /** The player's own byte cap: video plus audio (what Standard uses). */
    private const val STANDARD_BYTES = (2000 + 200) * 64 * 1024L

    /** null = Standard (leave the player's default alone). */
    fun loadControl(choice: String): LoadControl? {
        val (minMs, maxMs, wantMb) = when (choice) {
            "large" -> Triple(30_000, 120_000, 250L)
            "xl" -> Triple(60_000, 300_000, 450L)
            else -> return null
        }
        // The buffer lives in the app's memory: keep it under 40% of what Android lets ValFlix use.
        val cap = (Runtime.getRuntime().maxMemory() * 0.4).toLong()
        val bytes = minOf(wantMb * 1024 * 1024, cap)
        val b = DefaultLoadControl.Builder()
            .setBufferDurationsMs(
                minMs, maxMs,
                DefaultLoadControl.DEFAULT_BUFFER_FOR_PLAYBACK_MS,
                DefaultLoadControl.DEFAULT_BUFFER_FOR_PLAYBACK_AFTER_REBUFFER_MS,
            )
            .setPrioritizeTimeOverSizeThresholds(false)
        // On a device too small for more than the standard amount, only the time limits grow.
        if (bytes > STANDARD_BYTES) b.setTargetBufferBytes(bytes.toInt())
        AppLog.i("player", "buffer $choice: ${maxMs / 1000}s, ${maxOf(bytes, STANDARD_BYTES) / (1024 * 1024)} MB (memory limit ${Runtime.getRuntime().maxMemory() / (1024 * 1024)} MB)")
        return b.build()
    }
}
