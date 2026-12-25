package org.mlm.mages.platform

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContract
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.FileProvider
import co.touchlab.kermit.Logger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.mlm.mages.ui.util.guessMimeType
import java.io.File
import java.util.concurrent.atomic.AtomicReference

private object SaveDocument : ActivityResultContract<Pair<String, String>, Uri?>() {
    override fun createIntent(context: Context, input: Pair<String, String>): Intent =
        Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            type = input.second
            putExtra(Intent.EXTRA_TITLE, input.first)
            addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        }

    override fun parseResult(resultCode: Int, intent: Intent?): Uri? =
        intent?.takeIf { resultCode == android.app.Activity.RESULT_OK }?.data
}

@Composable
actual fun rememberFileOpener(): (String, String?) -> Boolean {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val pendingSave = remember { AtomicReference<File?>(null) }
    val saveLauncher = rememberLauncherForActivityResult(SaveDocument) { uri: Uri? ->
        val file = pendingSave.getAndSet(null)
        if (uri != null && file != null) {
            scope.launch {
                withContext(Dispatchers.IO) {
                    context.contentResolver.openOutputStream(uri)?.use { out ->
                        file.inputStream().use { input -> input.copyTo(out) }
                    }
                }
            }
        }
    }
    return { path, mime ->
        val file = File(path)
        val type = mime?.takeUnless {
            it.isBlank() || it == "*/*" || it == "application/octet-stream"
        } ?: guessMimeType(file.name)
        val uri: Uri = try {
            FileProvider.getUriForFile(
                context,
                context.packageName + ".provider",
                file
            )
        } catch (e: Throwable) {
            Logger.d { "OpenExternal: FileProvider failed, file:// fallback: ${e.message}" }
            Uri.fromFile(file)
        }
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, type)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        val opened = intent.resolveActivity(context.packageManager) != null &&
            runCatching { context.startActivity(intent) }.isSuccess
        if (!opened) {
            pendingSave.set(file)
            runCatching { saveLauncher.launch(file.name to type) }.isSuccess
        } else {
            true
        }
    }
}
