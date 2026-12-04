package org.mlm.mages.ui.components.timeline

import org.mlm.mages.MessageEvent
import org.mlm.mages.matrix.EventType
import org.mlm.mages.matrix.SendState
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class UnreadBoundaryTest {
    @Test
    fun receiptMovesTheBoundaryAcrossFilteredAndOutgoingEvents() {
        val me = "@me:example.org"
        val events = listOf(
            message("read", 100),
            message("first", 100),
            message("outgoing", 101, me),
            message("hidden", 102).copy(eventType = EventType.Unknown),
            message("second", 103),
        )
        val visible = events.filter { it.eventId != "hidden" }

        assertEquals(1, firstUnreadMessageIndex(visible, events, 0, 200, me))
        assertEquals(3, firstUnreadMessageIndex(visible, events, 3, 200, me))
        assertNull(firstUnreadMessageIndex(visible, events, 4, 200, me))
    }

    @Test
    fun syncedRemoteEventsAreUnread() {
        val me = "@me:example.org"
        val events = listOf(
            message("read", 100),
            message("unread", 200).copy(sendState = SendState.Sent),
            message("sending", 300).copy(sendState = SendState.Sending),
        )
        assertEquals(1, firstUnreadMessageIndex(events, events, 0, 100, me))
    }

    private fun message(id: String, timestamp: Long, sender: String = "@other:example.org") =
        MessageEvent(
            itemId = id,
            eventId = id,
            roomId = "!room:example.org",
            sender = sender,
            body = id,
            timestampMs = timestamp,
            eventType = EventType.Message,
        )
}
