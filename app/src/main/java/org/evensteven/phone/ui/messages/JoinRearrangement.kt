package org.evensteven.phone.ui.messages

import android.animation.ValueAnimator
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.remember
import kotlinx.coroutines.delay
import org.evensteven.phone.model.VoipMessage

/** The last piece is readable before anything moves. */
private const val AS_RECEIVED_MS = 350L

/** Time for the pieces to slide into order. */
private const val ORDERED_MS = 550L

/** Time for the first bubble to grow into the whole text. */
private const val JOINED_MS = 450L

/**
 * Finds the texts that become complete while the user looks at the thread.
 * A text that was complete when the thread opened just shows joined: at least
 * one of its pieces must have been on screen before.
 */
internal class JoinWatcher {
    private var shownRows: Set<String> = emptySet()
    private var shownJoins: Set<String> = emptySet()

    /** Bubble ids of the texts that [rows] completed since the last call. */
    fun newlyJoined(rows: List<VoipMessage>): List<String> {
        val joins = rows.toJoinPresentedItems().map { it.id }.filter { it.startsWith(JOIN_BUBBLE_ID_PREFIX) }
        val fresh = joins.filter { id -> id !in shownJoins && resolveDeleteMessageIds(id).any { it in shownRows } }
        shownRows = rows.mapTo(HashSet()) { it.id }
        shownJoins = joins.toSet()
        return fresh
    }
}

/**
 * #747: when the last missing piece of a long text arrives in an open thread,
 * the pieces slide into order and merge into one text. Returns the texts that
 * are changing now; empty (joined at once) when animations are off in Android.
 */
@Composable
internal fun rememberJoinStages(threadKey: String, rows: List<VoipMessage>, joins: Boolean): Map<String, JoinStage> {
    val watcher = remember(threadKey) { JoinWatcher() }
    val stages = remember(threadKey) { mutableStateMapOf<String, JoinStage>() }
    // In composition, not in an effect: the joined text must not flash up first.
    remember(watcher, rows, joins) {
        val fresh = if (joins) watcher.newlyJoined(rows) else emptyList()
        if (ValueAnimator.areAnimatorsEnabled()) fresh.forEach { stages[it] = JoinStage.AS_RECEIVED }
        fresh
    }
    for (id in stages.keys.toList()) {
        key(id) {
            LaunchedEffect(id) {
                delay(AS_RECEIVED_MS)
                stages[id] = JoinStage.ORDERED
                delay(ORDERED_MS)
                stages[id] = JoinStage.JOINED
                delay(JOINED_MS)
                stages.remove(id)
            }
        }
    }
    return stages.toMap()
}
