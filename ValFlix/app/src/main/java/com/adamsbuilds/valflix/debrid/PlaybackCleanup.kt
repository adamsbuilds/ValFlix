package com.adamsbuilds.valflix.debrid

import com.adamsbuilds.valflix.core.AppLog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Items a debrid service had to add to your account just to make a link that only works while it
 * exists (Offcloud's cloud downloads). They're removed once the player closes, like Red Light does.
 */
object PlaybackCleanup {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val pending = mutableListOf<Pair<String, suspend () -> Unit>>()

    @Synchronized fun add(label: String, task: suspend () -> Unit) { pending += label to task }

    /** Takes what's waiting (to run later with [run], or put back with [restore]). */
    @Synchronized fun take(): List<Pair<String, suspend () -> Unit>> = pending.toList().also { pending.clear() }

    @Synchronized fun restore(tasks: List<Pair<String, suspend () -> Unit>>) { pending.addAll(0, tasks) }

    /** Called when the player closes. */
    fun runAll() = run(take())

    fun run(tasks: List<Pair<String, suspend () -> Unit>>) {
        if (tasks.isEmpty()) return
        scope.launch {
            tasks.forEach { (label, task) ->
                runCatching { task() }
                    .onSuccess { AppLog.i("debrid", "removed $label after playing") }
                    .onFailure { AppLog.w("debrid", "couldn't remove $label: ${it.javaClass.simpleName}") }
            }
        }
    }
}
