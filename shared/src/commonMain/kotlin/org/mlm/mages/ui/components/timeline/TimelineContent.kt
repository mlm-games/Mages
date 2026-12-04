package org.mlm.mages.ui.components.timeline

import androidx.compose.runtime.Composable
import org.mlm.mages.MessageEvent
import org.mlm.mages.matrix.EventType
import org.mlm.mages.matrix.SendState
import org.mlm.mages.ui.components.message.SystemMessageItem

internal fun firstUnreadMessageIndex(
    events: List<MessageEvent>,
    allEvents: List<MessageEvent>,
    readBoundary: Int,
    readTimestamp: Long?,
    myUserId: String?,
): Int? {
    if (readBoundary < 0 && readTimestamp == null) return null
    val unreadIds = if (readBoundary >= 0) {
        allEvents.subList(readBoundary + 1, allEvents.size).mapTo(hashSetOf()) { it.eventId }
    } else null
    return events.indexOfFirst { event ->
        (unreadIds?.contains(event.eventId) ?: (readTimestamp != null && event.timestampMs > readTimestamp)) &&
            event.isIncomingReadEvent(myUserId)
    }.takeIf { it >= 0 }
}

internal fun MessageEvent.isIncomingReadEvent(myUserId: String?): Boolean =
    sender != myUserId && eventId.isNotBlank() &&
        (sendState == null || sendState == SendState.Sent) &&
        when (toTimelineContent()) {
            is TimelineContent.Bubble, is TimelineContent.Location -> true
            else -> false
        }

internal sealed interface TimelineContent {
    val event: MessageEvent

    data class Bubble(
        override val event: MessageEvent,
    ) : TimelineContent

    sealed interface Location : TimelineContent

    data class StaticLocation(
        override val event: MessageEvent,
    ) : Location

    data class LiveLocation(
        override val event: MessageEvent,
    ) : Location

    data class System(
        override val event: MessageEvent,
    ) : TimelineContent

    data class Hidden(
        override val event: MessageEvent,
    ) : TimelineContent
}

internal fun MessageEvent.toTimelineContent(): TimelineContent =
    when (eventType) {
        EventType.Message,
        EventType.Emote,
        EventType.Poll,
        EventType.Sticker ->
            TimelineContent.Bubble(this)

        EventType.Location ->
            TimelineContent.StaticLocation(this)

        EventType.LiveLocation ->
            TimelineContent.LiveLocation(this)

        EventType.MembershipChange,
        EventType.ProfileChange,
        EventType.RoomName,
        EventType.RoomTopic,
        EventType.RoomAvatar,
        EventType.RoomEncryption,
        EventType.RoomPinnedEvents,
        EventType.RoomPowerLevels,
        EventType.RoomCanonicalAlias,
        EventType.OtherState,
        EventType.CallInvite,
        EventType.CallNotification,
        EventType.Unsupported ->
            if (body.isBlank()) {
                TimelineContent.Hidden(this)
            } else {
                TimelineContent.System(this)
            }

        EventType.Unknown -> TimelineContent.Hidden(this)
    }

@Composable
internal fun TimelineEventItem(
    item: TimelineContent,
    bubble: @Composable (TimelineContent.Bubble) -> Unit,
    staticLocation: @Composable (TimelineContent.StaticLocation) -> Unit,
    liveLocation: @Composable (TimelineContent.LiveLocation) -> Unit,
) {
    when (item) {
        is TimelineContent.Bubble -> bubble(item)

        is TimelineContent.StaticLocation ->
            staticLocation(item)

        is TimelineContent.LiveLocation ->
            liveLocation(item)

        is TimelineContent.System ->
            SystemMessageItem(item)

        is TimelineContent.Hidden -> Unit
    }
}
