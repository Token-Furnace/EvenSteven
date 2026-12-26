package org.evensteven.phone.service.nemotron

import java.util.concurrent.ConcurrentHashMap
import org.evensteven.phone.service.moonshine.MoonshineBackendCore
import org.evensteven.phone.sip.PcmTapDirection

/**
 * Serves both call sides from one thread, in turn (#834).
 *
 * They share one recognizer. On two threads the sides would wait for each
 * other inside a pass, and that wait would count as processing time: the load
 * per side would read too high. This is also how the bench measured it.
 */
class TwoSideLoop(
    private val core: MoonshineBackendCore,
    private val idle: () -> Unit,
    private val onRound: () -> Unit = {},
) {
    private val finished: MutableSet<PcmTapDirection> = ConcurrentHashMap.newKeySet()

    /** Sides whose last words are not flushed; readable from any thread. */
    fun unfinished(): List<PcmTapDirection> = PcmTapDirection.entries.filter { it !in finished }

    /** Returns when both sides have stopped and flushed. */
    fun run() {
        try {
            while (unfinished().isNotEmpty()) {
                var worked = false
                for (side in unfinished()) {
                    if (!core.shouldContinue(side)) finish(side)
                    else if (core.step(side)) worked = true
                }
                onRound()
                if (!worked && unfinished().isNotEmpty()) idle()
            }
        } finally {
            unfinished().forEach(::finish)
        }
    }

    private fun finish(side: PcmTapDirection) {
        runCatching { core.finish(side) }
        finished.add(side)
    }
}
