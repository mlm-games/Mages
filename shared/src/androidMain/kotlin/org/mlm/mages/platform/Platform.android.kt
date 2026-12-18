package org.mlm.mages.platform

import android.app.Activity
import android.app.PictureInPictureParams
import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.PackageManager
import android.os.Build
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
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
import org.mlm.mages.settings.AppIcon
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

/**
 * Enables the launcher alias for [icon] and disables the other icon aliases.
 * Safe to call repeatedly; a no-op when the right alias is already active.
 */
fun applyAppIcon(context: Context, icon: AppIcon) {
    val manager = context.packageManager
    val pkg = context.packageName
    val target = ComponentName(pkg, "$pkg.${APP_ICON_ALIASES.getValue(icon)}")
    val components = AppIcon.entries.map {
        ComponentName(pkg, "$pkg.${APP_ICON_ALIASES.getValue(it)}")
    }

    // Enable the chosen entry before disabling the others, so the launcher
    // never loses the app while the switch is in progress.
    if (!manager.isEnabled(target)) {
        manager.setComponentEnabledSetting(
            target,
            PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
            PackageManager.DONT_KILL_APP,
        )
    }
    components
        .filter { it != target && manager.isEnabled(it) }
        .forEach { component ->
            manager.setComponentEnabledSetting(
                component,
                PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
                PackageManager.DONT_KILL_APP,
            )
        }
}

private val APP_ICON_ALIASES = mapOf(
    AppIcon.Default to "IconDefault",
    AppIcon.Blue to "IconBlue",
    AppIcon.Green to "IconGreen",
    AppIcon.Amber to "IconAmber",
)

private fun PackageManager.isEnabled(component: ComponentName): Boolean =
    when (getComponentEnabledSetting(component)) {
        PackageManager.COMPONENT_ENABLED_STATE_ENABLED -> true
        PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
        PackageManager.COMPONENT_ENABLED_STATE_DISABLED_USER,
        PackageManager.COMPONENT_ENABLED_STATE_DISABLED_UNTIL_USED -> false
        else -> component.className.endsWith(".${APP_ICON_ALIASES.getValue(AppIcon.Default)}")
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
