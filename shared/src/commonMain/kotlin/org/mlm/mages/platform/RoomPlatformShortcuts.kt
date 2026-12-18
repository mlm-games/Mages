package org.mlm.mages.platform

data class RoomPlatformShortcutSupport(
    val homeScreenShortcut: Boolean = false,
    val bubbleShortcut: Boolean = false,
)

expect object RoomPlatformShortcuts {
    fun support(): RoomPlatformShortcutSupport

    suspend fun addHomeScreenShortcut(
        roomId: String,
        roomName: String?,
    ): Result<Unit>

    fun openInBubble(
        roomId: String,
        roomName: String?,
    ): Result<Unit>
}
