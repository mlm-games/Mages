package org.mlm.mages.ui.util

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import org.mlm.mages.MessageEvent

private const val NEAR_BOTTOM_ROWS = 3

internal fun LazyListState.showJumpButton(start: Int = 0): Boolean {
    val first = layoutInfo.visibleItemsInfo.firstOrNull() ?: return false
    return first.index > start + NEAR_BOTTOM_ROWS
}

internal fun LazyListState.nearBottom(start: Int, offset: Int): Boolean {
    val first = layoutInfo.visibleItemsInfo.firstOrNull() ?: return true
    return if (first.index == start) first.offset >= -offset else first.index <= start + NEAR_BOTTOM_ROWS
}

@Composable
fun rememberTopVisibleRoomEventTimestamp(
    listState: LazyListState,
    events: List<MessageEvent>,
    timelineStartIndex: Int,
): Long? {
    val timestamp by remember(listState, events, timelineStartIndex) {
        derivedStateOf {
            for (item in listState.layoutInfo.visibleItemsInfo.asReversed()) {
                val index = events.lastIndex - (item.index - timelineStartIndex)
                val event = events.getOrNull(index) ?: continue
                if (event.itemId == item.key) return@derivedStateOf event.timestampMs
            }
            null
        }
    }
    return timestamp
}
