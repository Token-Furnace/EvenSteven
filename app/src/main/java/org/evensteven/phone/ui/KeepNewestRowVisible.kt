package org.evensteven.phone.ui

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshots.Snapshot

/**
 * For newest-first keyed lazy lists (Recents #837, Messages threads): Compose
 * keeps the first visible key anchored, so a row inserted at or moved to index 0
 * would sit above the visible area. A user at the very top stays there; a
 * scrolled-down user is never moved.
 *
 * The caller must keep [previousNewestKey] as long as [listState]: the list
 * leaves composition on a tab switch while the state still anchors the old row.
 */
@Composable
internal fun KeepNewestRowVisible(
    newestKey: String?,
    listState: LazyListState,
    previousNewestKey: MutableState<String?>
) {
    // Decided during composition, before the list measures again, so the
    // position is still the one from before the change.
    val scrollToTop = remember(newestKey) {
        Snapshot.withoutReadObservation {
            shouldScrollToNewestRow(
                previousNewestKey = previousNewestKey.value,
                newestKey = newestKey,
                firstVisibleItemIndex = listState.firstVisibleItemIndex,
                firstVisibleItemScrollOffset = listState.firstVisibleItemScrollOffset
            )
        }
    }
    // Requested before that measure, not animated afterwards: a second change
    // right after the first (threads loading in stages) still finds the top.
    SideEffect {
        val previous = Snapshot.withoutReadObservation { previousNewestKey.value }
        if (newestKey != null && newestKey != previous) {
            previousNewestKey.value = newestKey
            if (scrollToTop) listState.requestScrollToItem(0)
        }
    }
}

/**
 * True iff another row became the first one and the viewport is exactly at the top.
 *
 * @param previousNewestKey Key of the previously first row, or null if the list was empty.
 * @param newestKey Key of the current first row, or null if the list is empty.
 */
fun shouldScrollToNewestRow(
    previousNewestKey: String?,
    newestKey: String?,
    firstVisibleItemIndex: Int,
    firstVisibleItemScrollOffset: Int
): Boolean =
    previousNewestKey != null &&
        newestKey != null &&
        newestKey != previousNewestKey &&
        firstVisibleItemIndex == 0 &&
        firstVisibleItemScrollOffset == 0
