package io.github.xblocker

import android.app.Application
import io.github.xblocker.data.BridgeVisibility
import io.github.xblocker.data.CloudSync
import io.github.xblocker.data.RemoteConfigSync
import io.github.xblocker.data.XposedServiceClient

class XBlockerApp : Application() {
    override fun onCreate() {
        super.onCreate()
        if (BuildConfig.FPA_COMPAT) runCatching { io.github.xblocker.data.LauncherIcon.setHidden(this, false) }
        // Remove the obsolete monitor notification/channel left by older builds.
        runCatching {
            getSystemService(android.app.NotificationManager::class.java)
                ?.deleteNotificationChannel("fluid_status_foreground")
        }
        // Restores module-owned notification channels cleared with the app's data.
        runCatching { io.github.xblocker.data.Repository(this).createChannelsIfEnabled() }
        // Push config and saved-media IDs to LSPosed remote storage as soon as SendBinder connects.
        XposedServiceClient.addOnConnectedListener {
            RemoteConfigSync.syncConfigAsync(this, force = true)
            RemoteConfigSync.syncSavedMediaIdsAsync(this, force = true)
        }
        // Also re-issued by GrantReceiver after APK updates clear the persisted grant.
        BridgeVisibility.grant(this)
        CloudSync.schedule(this)
        io.github.xblocker.data.UpdateActivation.recoverQueued(this)
    }
}
