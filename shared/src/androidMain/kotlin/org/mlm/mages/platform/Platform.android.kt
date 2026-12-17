package org.mlm.mages.platform

import android.app.Activity
import android.app.PictureInPictureParams
import android.content.Context
import android.content.ContextWrapper
import android.os.Build
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import io.github.vinceglb.filekit.FileKit
import io.github.vinceglb.filekit.PlatformFile
import io.github.vinceglb.filekit.cacheDir
import io.github.vinceglb.filekit.dialogs.compose.PhotoResultLauncher
import io.github.vinceglb.filekit.dialogs.compose.rememberCameraPickerLauncher
import io.github.vinceglb.filekit.mimeType
import io.github.vinceglb.filekit.name
import io.github.vinceglb.filekit.readBytes
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okio.buffer
import okio.sink
import org.koin.mp.KoinPlatform
import org.mlm.mages.content.TransferItem
import java.io.File

actual fun getDeviceDisplayName(): String = genericDeviceDisplayName("Mages (Android")

actual fun platformSystemBarColorScheme(): ColorScheme? = null

actual fun deleteDirectory(path: String): Boolean {
    return File(path).deleteRecursively()
}

@Composable
actual fun getDynamicColorScheme(darkTheme: Boolean, useDynamicColors: Boolean): ColorScheme? {
    return if (useDynamicColors && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        val context = LocalContext.current
        if (darkTheme) {
            dynamicDarkColorScheme(context)
        } else {
            dynamicLightColorScheme(context)
        }
    } else {
        null
    }
}

fun Activity.enterPip() {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
        enterPictureInPictureMode(
            PictureInPictureParams.Builder().build()
        )
    }
}

actual fun platformEmbeddedElementCallUrlOrNull(): String? {
    return "https://appassets.androidplatform.net/element-call/index.html"
}

actual fun platformEmbeddedElementCallParentUrlOrNull(): String? = "https://appassets.androidplatform.net/element-call/index.html"

actual fun platformNeedsControlledAudioDevices(): Boolean = true

@Composable
actual fun SystemBarsEffect(hide: Boolean) {
    val context = LocalContext.current
    val view = LocalView.current

    DisposableEffect(hide) {
        val activity = context.findActivity() ?: return@DisposableEffect onDispose {}
        val controller = WindowInsetsControllerCompat(activity.window, view)
        if (hide) {
            controller.hide(WindowInsetsCompat.Type.systemBars())
        } else {
            controller.show(WindowInsetsCompat.Type.systemBars())
        }
        onDispose {
            controller.show(WindowInsetsCompat.Type.systemBars())
        }
    }
}

@Composable
actual fun NavigationBarEffect(hide: Boolean) {
    if (!hide) return
    val context = LocalContext.current
    val view = LocalView.current

    DisposableEffect(Unit) {
        val activity = context.findActivity() ?: return@DisposableEffect onDispose {}
        val controller = WindowInsetsControllerCompat(activity.window, view)
        controller.hide(WindowInsetsCompat.Type.navigationBars())
        onDispose {
            controller.show(WindowInsetsCompat.Type.navigationBars())
        }
    }
}

actual class CameraPickerLauncher(
    private val fileKitLauncher: PhotoResultLauncher
) {
    actual fun launch() {
        fileKitLauncher.launch()
    }
}

@Composable
actual fun rememberCameraPickerLauncher(
    onResult: (PlatformFile?) -> Unit
): CameraPickerLauncher? {
    val launcher = rememberCameraPickerLauncher(onResult = onResult)
    return remember(launcher) { CameraPickerLauncher(launcher) }
}

actual suspend fun PlatformFile.toTransferItem(): TransferItem =
    withContext(Dispatchers.IO) {
        val ctx = KoinPlatform.getKoin().get<Context>()

        val name = this@toTransferItem.name

        val cacheDir = File(FileKit.cacheDir.toString(), "mages_uploads").apply { mkdirs() }
        val outFile = File(cacheDir, "${System.currentTimeMillis()}_$name")

        val bytes = this@toTransferItem.readBytes()
        outFile.sink().buffer().use { it.write(bytes) }


        TransferItem(
            fileName = name,
            path = outFile.absolutePath,
            mimeType = this@toTransferItem.mimeType().toString(),
            sizeBytes = outFile.length(),
        )
    }

actual val audioPlayerDispatcher: CoroutineDispatcher = Dispatchers.Main

internal actual fun platformPreparePlaybackUrl(input: String): String = input

internal actual fun platformReleasePlaybackUrl(url: String) = Unit

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}
