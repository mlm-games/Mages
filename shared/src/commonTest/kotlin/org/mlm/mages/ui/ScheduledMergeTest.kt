package org.mlm.mages.ui

import org.mlm.mages.matrix.DelayedEventInfo
import kotlin.test.Test
import kotlin.test.assertEquals

class ScheduledMergeTest {

    private fun local(delayId: String, body: String, sendAtMs: Long) = ScheduledMessage(
        delayId = delayId,
        roomId = "!room:server",
        body = body,
        sendAtMs = sendAtMs,
    )

    private fun server(
        delayId: String,
        sendAtMs: Long,
        eventType: String = "m.room.message",
        contentJson: String,
        delayMs: Long = 60_000L,
    ) = DelayedEventInfo(
        delayId = delayId,
        roomId = "!room:server",
        sendAtMs = sendAtMs,
        eventType = eventType,
        contentJson = contentJson,
        delayMs = delayMs,
    )

    @Test
    fun localEntryWinsOverServerCopy() {
        val merged = mergeScheduledMessages(
            local = listOf(local("d1", "from local", 100L)),
            server = listOf(
                server("d1", 100L, contentJson = """{"msgtype":"m.text","body":"from server"}""")
            ),
        )

        assertEquals(1, merged.size)
        assertEquals("from local", merged.single().body)
    }

    @Test
    fun serverOnlyPlaintextBecomesEditableText() {
        val merged = mergeScheduledMessages(
            local = emptyList(),
            server = listOf(
                server(
                    "d2", 200L,
                    contentJson = """{"msgtype":"m.text","body":"hello","format":"org.matrix.custom.html","formatted_body":"<b>hello</b>"}""",
                )
            ),
        )

        val entry = merged.single()
        assertEquals("text", entry.kind)
        assertEquals("hello", entry.body)
        assertEquals(200L, entry.sendAtMs)
        assertEquals(0L, entry.createdAtMs)
    }

    @Test
    fun serverOnlyEncryptedStaysRawWithEmptyBody() {
        val content = """{"ciphertext":"AAAA","msgtype":"m.room.encrypted"}"""
        val merged = mergeScheduledMessages(
            local = emptyList(),
            server = listOf(
                server("d3", 300L, eventType = "m.room.encrypted", contentJson = content)
            ),
        )

        val entry = merged.single()
        assertEquals("raw", entry.kind)
        assertEquals("", entry.body)
        assertEquals("m.room.encrypted", entry.eventType)
        assertEquals(content, entry.contentJson)
    }

    @Test
    fun serverOnlyMediaMessageStaysRawButKeepsBodyForDisplay() {
        val merged = mergeScheduledMessages(
            local = emptyList(),
            server = listOf(
                server(
                    "d4", 400L,
                    contentJson = """{"msgtype":"m.image","body":"photo.png","url":"mxc://server/x"}""",
                )
            ),
        )

        val entry = merged.single()
        assertEquals("raw", entry.kind)
        assertEquals("photo.png", entry.body)
    }

    @Test
    fun mergedListIsSortedBySendTime() {
        val merged = mergeScheduledMessages(
            local = listOf(local("late", "later", 900L)),
            server = listOf(
                server("early", 100L, contentJson = """{"msgtype":"m.text","body":"soon"}""")
            ),
        )

        assertEquals(listOf("early", "late"), merged.map { it.delayId })
    }
}
