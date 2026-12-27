package io.github.xblocker.data

import android.content.Context
import android.util.Log
import io.github.xblocker.BuildConfig
import java.util.concurrent.Executors
import java.util.concurrent.Future

/**
 * Publishes configuration snapshots and saved-media ID lists into LSPosed's daemon-backed
 * remote storage (`openRemoteFile` + tiny pointer metadata in `RemotePreferences`), so X can
 * read up-to-date rules and saved-media badges with zero background wakeups of XBlocker.
 */
object RemoteConfigSync {
    private const val TAG = "XBlockerRemoteSync"

    private val executor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "xblocker-remote-sync").apply { isDaemon = true }
    }

    @Volatile private var lastConfigOk: Boolean = false
    @Volatile private var lastConfigOkAt: Long = 0L
    @Volatile private var lastConfigRev: Long = 0L
    @Volatile private var lastConfigInstanceId: String = ""
    @Volatile private var lastSyncedMediaPayload: String? = null

    fun lastSyncOk(): Boolean = lastConfigOk
    fun lastSyncOkAt(): Long = lastConfigOkAt
    fun lastSyncRev(): Long = lastConfigRev

    fun syncConfigAsync(context: Context, force: Boolean = false): Future<Boolean> {
        val appContext = context.applicationContext
        return executor.submit<Boolean> { syncConfigNow(appContext, force) }
    }

    fun syncSavedMediaIdsAsync(context: Context, force: Boolean = false): Future<Boolean> {
        val appContext = context.applicationContext
        return executor.submit<Boolean> { syncSavedMediaIdsNow(appContext, force) }
    }

    internal fun syncConfigNow(context: Context, force: Boolean = false): Boolean {
        if (BuildConfig.FPA_COMPAT) return false
        if (!XposedServiceClient.supportsRemoteConfig()) return false
        return runCatching {
            val repo = Repository(context)
            val snap = repo.configEnvelopeSnapshot()
            if (!force && lastConfigOk && snap.instanceId == lastConfigInstanceId && snap.revision == lastConfigRev) {
                return@runCatching true
            }
            val envelope = RemoteConfigContract.wrapEnvelope(
                instanceId = snap.instanceId,
                revision = snap.revision,
                updatedAt = snap.updatedAt,
                payloadJson = snap.payloadJson,
                pullSecret = snap.pullSecret,
            )
            val fileName = RemoteConfigContract.configFileName(snap.revision)
            // 1. Write full immutable config_<rev>.json first (truncated & synced).
            if (!XposedServiceClient.writeRemoteFile(fileName, envelope.toByteArray(Charsets.UTF_8))) {
                Log.w(TAG, "writeRemoteFile($fileName) failed")
                lastConfigOk = false
                return@runCatching false
            }
            // 2. Synchronously commit tiny pointer metadata into RemotePreferences.
            val pointerDiff = mapOf<String, Any>(
                RemoteConfigContract.KEY_SCHEMA_VERSION to RemoteConfigContract.SCHEMA_VERSION,
                RemoteConfigContract.KEY_INSTANCE_ID to snap.instanceId,
                RemoteConfigContract.KEY_REVISION to snap.revision,
                RemoteConfigContract.KEY_CONFIG_FILE to fileName,
                RemoteConfigContract.KEY_PULL_SECRET to snap.pullSecret,
            )
            if (!XposedServiceClient.updateRemotePreferences(RemoteConfigContract.REMOTE_PREFS_GROUP, put = pointerDiff)) {
                Log.w(TAG, "updateRemotePreferences(config rev=${snap.revision}) failed")
                lastConfigOk = false
                return@runCatching false
            }
            // 3. Clean up superseded config_*.json files, keeping the active revision.
            XposedServiceClient.listRemoteFilesOrNull()?.forEach { existing ->
                val rev = RemoteConfigContract.parseConfigRevision(existing)
                if (rev != null && rev != snap.revision) {
                    XposedServiceClient.deleteRemoteFile(existing)
                }
            }
            val now = System.currentTimeMillis()
            lastConfigOk = true
            lastConfigOkAt = now
            lastConfigRev = snap.revision
            lastConfigInstanceId = snap.instanceId
            repo.recordRemoteSyncOk(now)
            true
        }.onFailure { error ->
            lastConfigOk = false
            Log.w(TAG, "syncConfigNow failed: ${error.javaClass.simpleName}: ${error.message?.take(120)}")
        }.getOrDefault(false)
    }

    internal fun syncSavedMediaIdsNow(context: Context, force: Boolean = false): Boolean {
        if (BuildConfig.FPA_COMPAT) return false
        if (!XposedServiceClient.supportsRemoteConfig()) return false
        return runCatching {
            val ids = SavedMediaLibrary.savedMediaIds(context)
            val capped = if (ids.size > RemoteConfigContract.MAX_SAVED_MEDIA_IDS) {
                ids.toList().takeLast(RemoteConfigContract.MAX_SAVED_MEDIA_IDS)
            } else {
                ids.toList()
            }
            val content = capped.joinToString("\n")
            if (!force && content == lastSyncedMediaPayload) {
                return@runCatching true
            }
            val repo = Repository(context)
            val rev = repo.nextSavedMediaRev()
            val fileName = RemoteConfigContract.savedMediaFileName(rev)
            if (!XposedServiceClient.writeRemoteFile(fileName, content.toByteArray(Charsets.UTF_8))) {
                Log.w(TAG, "writeRemoteFile($fileName) failed")
                return@runCatching false
            }
            val pointerDiff = mapOf<String, Any>(
                RemoteConfigContract.KEY_SAVED_MEDIA_REV to rev,
                RemoteConfigContract.KEY_SAVED_MEDIA_FILE to fileName,
            )
            if (!XposedServiceClient.updateRemotePreferences(RemoteConfigContract.REMOTE_PREFS_GROUP, put = pointerDiff)) {
                Log.w(TAG, "updateRemotePreferences(savedMedia rev=$rev) failed")
                return@runCatching false
            }
            XposedServiceClient.listRemoteFilesOrNull()?.forEach { existing ->
                val existingRev = RemoteConfigContract.parseSavedMediaRevision(existing)
                if (existingRev != null && existingRev != rev) {
                    XposedServiceClient.deleteRemoteFile(existing)
                }
            }
            lastSyncedMediaPayload = content
            true
        }.onFailure { error ->
            Log.w(TAG, "syncSavedMediaIdsNow failed: ${error.javaClass.simpleName}: ${error.message?.take(120)}")
        }.getOrDefault(false)
    }
}
