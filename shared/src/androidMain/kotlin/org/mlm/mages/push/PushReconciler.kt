package org.mlm.mages.push

import android.content.Context
import android.os.Build
import android.util.Log
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject
import org.mlm.mages.MatrixService
import org.mlm.mages.platform.SettingsProvider
import org.mlm.mages.push.PushManager.getEndpoint
import org.mlm.mages.settings.appLanguageTagOrDefault
import java.util.Locale

object PusherReconciler : KoinComponent {

    private const val TAG = "PusherReconciler"

    private val service: MatrixService by inject()

    suspend fun ensureServerPusherRegistered(context: Context, instance: String = PREF_INSTANCE) {
        val endpoint = getEndpoint(context, instance) ?: run {
            Log.i(TAG, "No saved UnifiedPush endpoint; nothing to reconcile")
            return
        }

        val gatewayUrl = GatewayResolver.resolveGateway(endpoint)

        runCatching { service.initFromDisk() }

        val active = service.activeAccount.value
        val activePort = service.portOrNull
        if (active == null || activePort == null) {
            Log.w(TAG, "Not logged in / no active account; will reconcile later")
            return
        }

        val settingsRepo = SettingsProvider.get(context)
        val languageTag = appLanguageTagOrDefault(
            language = settingsRepo.get("language"),
            defaultTag = Locale.getDefault().toLanguageTag()
        )

        suspend fun register(port: org.mlm.mages.matrix.MatrixPort, profileTag: String): Boolean {
            val ok = runCatching {
                port.registerUnifiedPush(
                    appId = context.packageName,
                    pushKey = endpoint,
                    gatewayUrl = gatewayUrl,
                    deviceName = Build.MODEL ?: "Android",
                    lang = languageTag,
                    profileTag = profileTag
                )
            }.getOrDefault(false)
            Log.i(TAG, "registerUnifiedPush(pushKey=$endpoint, gateway=$gatewayUrl, profileTag=$profileTag, ok=$ok)")
            return ok
        }

        register(activePort, active.id)
        for (candidate in service.accounts.value) {
            if (!candidate.isTokenValid || candidate.id == active.id) continue
            val restored = service.restoreTemporaryPort(candidate.id) ?: continue
            try {
                register(restored.second, candidate.id)
            } finally {
                runCatching { restored.second.release() }
            }
        }
    }
}
