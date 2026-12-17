package org.mlm.mages.platform

import androidx.compose.material3.ColorScheme
import androidx.compose.runtime.Composable
import io.github.vinceglb.filekit.PlatformFile
import kotlinx.coroutines.CoroutineDispatcher
import org.mlm.mages.content.TransferItem

expect fun getDeviceDisplayName(): String

fun genericDeviceDisplayName(label: String): String {
    val alphabet = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"
    val code = buildString(4) { repeat(4) { append(alphabet.random()) } }
    return "$label - $code)"
}


expect fun deleteDirectory(path: String): Boolean

expect fun platformSystemBarColorScheme(): ColorScheme?

@Composable
expect fun getDynamicColorScheme(darkTheme: Boolean, useDynamicColors: Boolean): ColorScheme?

expect fun platformEmbeddedElementCallUrlOrNull(): String?

expect fun platformEmbeddedElementCallParentUrlOrNull(): String?

expect fun platformNeedsControlledAudioDevices(): Boolean

@Composable
expect fun SystemBarsEffect(hide: Boolean)

/** Hides only the bottom navigation (gesture) bar while [hide] is true. */
@Composable
expect fun NavigationBarEffect(hide: Boolean)

expect class CameraPickerLauncher {
    fun launch()
}

@Composable
expect fun rememberCameraPickerLauncher(
    onResult: (PlatformFile?) -> Unit
): CameraPickerLauncher?


expect suspend fun PlatformFile.toTransferItem(): TransferItem

expect suspend fun decodeQrImage(bytes: ByteArray): ByteArray?

expect val audioPlayerDispatcher: CoroutineDispatcher

internal expect fun platformPreparePlaybackUrl(input: String): String

internal expect fun platformReleasePlaybackUrl(url: String)
