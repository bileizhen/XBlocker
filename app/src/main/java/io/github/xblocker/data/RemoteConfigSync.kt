package io.github.xblocker.data

import android.content.Context
import android.util.Log
import io.github.xblocker.BuildConfig
import java.security.MessageDigest
import java.util.concurrent.Executors
import java.util.concurrent.Future

/** Pure-JVM seam over LSPosed remote storage and local repositories for saved-media sync tests. */
internal interface SavedMediaSyncGateway {
    fun supportsRemoteConfig(): Boolean
    fun readSavedMediaIds(): Set<String>
    fun currentSavedMediaRev(): Long
    fun nextSavedMediaRev(): Long
    fun listRemoteFilesOrNull(): List<String>?
    fun writeRemoteFile(name: String, bytes: ByteArray): Boolean
    fun updateRemotePreferences(group: String, put: Map<String, Any>): Boolean
    fun deleteRemoteFile(name: String): Boolean
}

/**
 * Publishes configuration snapshots and saved-media ID lists into LSPosed's daemon-backed
 * remote storage (`openRemoteFile` + tiny pointer metadata in `RemotePreferences`), so X can
 * read up-to-date rules and saved-media badges with zero background wakeups of XBlocker.
 */
object RemoteConfigSync {
    private const val TAG = "XBlockerRemoteSync"
    private val HEX_CHARS = "0123456789abcdef".toCharArray()
    private val SAVED_MEDIA_ID_ORDER = compareBy<String>({ it.length }, { it })

    private val executor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "xblocker-remote-sync").apply { isDaemon = true }
    }

    @Volatile private var lastConfigOk: Boolean = false
    @Volatile private var lastConfigOkAt: Long = 0L
    @Volatile private var lastConfigRev: Long = 0L
    @Volatile private var lastConfigInstanceId: String = ""
    @Volatile private var lastSavedMediaOk: Boolean = false
    @Volatile private var lastSyncedMediaHash: String? = null
    @Volatile private var lastSyncedMediaRev: Long = 0L

    fun lastSyncOk(): Boolean = lastConfigOk
    fun lastSyncOkAt(): Long = lastConfigOkAt
    fun lastSyncRev(): Long = lastConfigRev

    internal fun resetForTest() {
        lastConfigOk = false
        lastConfigOkAt = 0L
        lastConfigRev = 0L
        lastConfigInstanceId = ""
        lastSavedMediaOk = false
        lastSyncedMediaHash = null
        lastSyncedMediaRev = 0L
    }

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
            val fileName = RemoteConfigContract.configFileName(snap.revision)
            if (!force && lastConfigOk && snap.instanceId == lastConfigInstanceId && snap.revision == lastConfigRev) {
                val remoteFiles = XposedServiceClient.listRemoteFilesOrNull()
                if (remoteFiles != null && fileName in remoteFiles) {
                    return@runCatching true
                }
            }
            val envelope = RemoteConfigContract.wrapEnvelope(
                instanceId = snap.instanceId,
                revision = snap.revision,
                updatedAt = snap.updatedAt,
                payloadJson = snap.payloadJson,
                pullSecret = snap.pullSecret,
            )
            // 1. Write full immutable config_<rev>.json first (truncated & synced).
            if (!XposedServiceClient.writeRemoteFile(fileName, envelope.toByteArray(Charsets.UTF_8))) {
                logWarn("writeRemoteFile($fileName) failed")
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
                logWarn("updateRemotePreferences(config rev=${snap.revision}) failed")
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
            logWarn("syncConfigNow failed: ${error.javaClass.simpleName}: ${error.message?.take(120)}")
        }.getOrDefault(false)
    }

    internal fun syncSavedMediaIdsNow(context: Context, force: Boolean = false): Boolean {
        if (BuildConfig.FPA_COMPAT) return false
        val appContext = context.applicationContext
        val repo = runCatching { Repository(appContext) }.getOrNull() ?: return false
        val gateway = object : SavedMediaSyncGateway {
            override fun supportsRemoteConfig(): Boolean = XposedServiceClient.supportsRemoteConfig()
            override fun readSavedMediaIds(): Set<String> = SavedMediaLibrary.savedMediaIds(appContext)
            override fun currentSavedMediaRev(): Long = repo.savedMediaRev()
            override fun nextSavedMediaRev(): Long = repo.nextSavedMediaRev()
            override fun listRemoteFilesOrNull(): List<String>? = XposedServiceClient.listRemoteFilesOrNull()
            override fun writeRemoteFile(name: String, bytes: ByteArray): Boolean =
                XposedServiceClient.writeRemoteFile(name, bytes)
            override fun updateRemotePreferences(group: String, put: Map<String, Any>): Boolean =
                XposedServiceClient.updateRemotePreferences(group, put = put)
            override fun deleteRemoteFile(name: String): Boolean = XposedServiceClient.deleteRemoteFile(name)
        }
        return syncSavedMediaIds(gateway, force)
    }

    internal fun syncSavedMediaIds(gateway: SavedMediaSyncGateway, force: Boolean = false): Boolean {
        if (!gateway.supportsRemoteConfig()) return false
        return runCatching {
            val ids = gateway.readSavedMediaIds()
            val formatted = formatSavedMediaIds(ids)
            val contentHash = sha256Hex(formatted)
            val currentRev = gateway.currentSavedMediaRev()
            val existingRemoteFiles = gateway.listRemoteFilesOrNull()
            val expectedFile = if (currentRev > 0L) RemoteConfigContract.savedMediaFileName(currentRev) else null
            val remoteFilePresent = expectedFile != null && existingRemoteFiles != null && expectedFile in existingRemoteFiles

            // Skip only when a valid revision has already been synced in this process, the content
            // hash matches, AND the remote file is confirmed present in LSPosed storage.
            if (!force &&
                currentRev > 0L &&
                lastSavedMediaOk &&
                lastSyncedMediaRev == currentRev &&
                contentHash == lastSyncedMediaHash &&
                remoteFilePresent
            ) {
                return@runCatching true
            }

            val rev = gateway.nextSavedMediaRev()
            val fileName = RemoteConfigContract.savedMediaFileName(rev)
            if (!gateway.writeRemoteFile(fileName, formatted.toByteArray(Charsets.UTF_8))) {
                logWarn("writeRemoteFile($fileName) failed")
                lastSavedMediaOk = false
                return@runCatching false
            }
            val pointerDiff = mapOf<String, Any>(
                RemoteConfigContract.KEY_SAVED_MEDIA_REV to rev,
                RemoteConfigContract.KEY_SAVED_MEDIA_FILE to fileName,
            )
            if (!gateway.updateRemotePreferences(RemoteConfigContract.REMOTE_PREFS_GROUP, put = pointerDiff)) {
                logWarn("updateRemotePreferences(savedMedia rev=$rev) failed")
                lastSavedMediaOk = false
                return@runCatching false
            }
            gateway.listRemoteFilesOrNull()?.forEach { existing ->
                val existingRev = RemoteConfigContract.parseSavedMediaRevision(existing)
                if (existingRev != null && existingRev != rev) {
                    gateway.deleteRemoteFile(existing)
                }
            }
            lastSavedMediaOk = true
            lastSyncedMediaHash = contentHash
            lastSyncedMediaRev = rev
            logDebug("synced saved media rev=$rev count=${if (formatted.isEmpty()) 0 else formatted.count { it == '\n' } + 1}")
            true
        }.onFailure { error ->
            lastSavedMediaOk = false
            logWarn("syncSavedMediaIdsNow failed: ${error.javaClass.simpleName}: ${error.message?.take(120)}")
        }.getOrDefault(false)
    }

    internal fun formatSavedMediaIds(ids: Collection<String>): String {
        if (ids.isEmpty()) return ""
        val normalized = ids.asSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
            .sortedWith(SAVED_MEDIA_ID_ORDER)
            .toList()
        val capped = if (normalized.size > RemoteConfigContract.MAX_SAVED_MEDIA_IDS) {
            normalized.takeLast(RemoteConfigContract.MAX_SAVED_MEDIA_IDS)
        } else {
            normalized
        }
        return capped.joinToString("\n")
    }

    internal fun sha256Hex(text: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
        val out = CharArray(digest.size * 2)
        for (i in digest.indices) {
            val v = digest[i].toInt() and 0xFF
            out[i * 2] = HEX_CHARS[v ushr 4]
            out[i * 2 + 1] = HEX_CHARS[v and 0x0F]
        }
        return String(out)
    }

    private fun logDebug(message: String) {
        runCatching { Log.d(TAG, message) }
    }

    private fun logWarn(message: String) {
        runCatching { Log.w(TAG, message) }
    }
}
