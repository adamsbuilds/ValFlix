package com.adamsbuilds.valflix.player

/**
 * When to start again after the TV changes its refresh rate. The HDMI link goes down for a moment meanwhile, and a player
 * that sets its sound up just then finds nothing that takes Dolby or DTS, decodes it instead, and stays with that.
 * So: not before [minMs], and only once what was playing is taken again and has been for [steadyMs] with nothing
 * plugged in or out. After [maxMs] it starts anyway. Pure, so it can be tested.
 */
class SoundBack(
    private val minMs: Long = 2_000, private val steadyMs: Long = 800, private val maxMs: Long = 7_000,
) {
    enum class Now { WAIT, READY, GAVE_UP }
    private var takenSince = -1L

    /** [elapsed] since the switch; [taken]: the sound can go out untouched; [changedAt]: when an output last came or went (-1: not since). */
    fun look(elapsed: Long, taken: Boolean, changedAt: Long): Now {
        if (!taken) takenSince = -1L else if (takenSince < 0) takenSince = elapsed
        val steady = taken && elapsed - maxOf(takenSince, changedAt) >= steadyMs
        return when {
            elapsed >= minMs && steady -> Now.READY
            elapsed >= maxMs -> Now.GAVE_UP
            else -> Now.WAIT
        }
    }
}
