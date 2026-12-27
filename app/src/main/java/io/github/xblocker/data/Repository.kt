package io.github.xblocker.data

import android.content.Context
import android.util.AtomicFile
import io.github.xblocker.BuildConfig
import io.github.xblocker.core.ConfigCodec
import io.github.xblocker.core.FilterSettings
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.SecureRandom
import java.util.UUID

internal data class ConfigSnapshotData(
    val instanceId: String,
    val revision: Long,
    val updatedAt: Long,
    val pullSecret: String,
    val payloadJson: String,
)

class Repository(context: Context) {
    private val appContext = context.applicationContext
    // MODE_PRIVATE local prefs remain the authoritative store; LSPosed API 101+ remote config
    // is mirrored asynchronously via RemoteConfigSync (openRemoteFile + RemotePreferences).
    private val prefs = context.getSharedPreferences("xblocker", Context.MODE_PRIVATE)
    private val debugStatus = File(context.filesDir, "bridge-status.json")

    init {
        synchronized(lock) {
            val edit = prefs.edit()
            var dirty = false
            if (!prefs.contains("cloud")) {
                edit.putString("cloud", context.assets.open("keywords.txt").bufferedReader().use { it.readText() })
                dirty = true
            }
            if (prefs.getString("instanceId", null).isNullOrBlank()) {
                edit.putString("instanceId", UUID.randomUUID().toString())
                dirty = true
            }
            if (prefs.getString("pullSecret", null).isNullOrBlank()) {
                edit.putString("pullSecret", generatePullSecretHex())
                dirty = true
            }
            if (!prefs.contains("configRevision") || prefs.getLong("configRevision", 0L) <= 0L) {
                edit.putLong("configRevision", 1L)
                dirty = true
            }
            if (dirty) edit.commit()
        }
    }

    fun instanceId(): String = synchronized(lock) {
        prefs.getString("instanceId", null)?.takeIf { it.isNotBlank() } ?: run {
            val generated = UUID.randomUUID().toString()
            prefs.edit().putString("instanceId", generated).commit()
            generated
        }
    }

    fun configRevision(): Long = prefs.getLong("configRevision", 1L).coerceAtLeast(1L)

    fun savedMediaRev(): Long = prefs.getLong("savedMediaRev", 0L).coerceAtLeast(0L)

    fun nextSavedMediaRev(): Long = synchronized(lock) {
        val next = prefs.getLong("savedMediaRev", 0L).coerceAtLeast(0L) + 1L
        check(prefs.edit().putLong("savedMediaRev", next).commit())
        next
    }

    fun pullSecret(): String = synchronized(lock) {
        prefs.getString("pullSecret", null)?.takeIf { it.isNotBlank() } ?: run {
            val generated = generatePullSecretHex()
            prefs.edit().putString("pullSecret", generated).commit()
            generated
        }
    }

    fun syncMode(): SyncMode = SyncMode.fromWire(prefs.getString("syncMode", null))

    fun setSyncMode(mode: SyncMode) {
        synchronized(lock) {
            val nextRev = nextConfigRevisionLocked()
            check(prefs.edit().putString("syncMode", mode.wireValue).putLong("configRevision", nextRev).commit())
        }
        RemoteConfigSync.syncConfigAsync(appContext)
    }

    fun remoteSyncLastOk(): Long = prefs.getLong("remoteSyncLastOk", 0L)

    fun recordRemoteSyncOk(time: Long = System.currentTimeMillis()) {
        synchronized(lock) {
            prefs.edit().putLong("remoteSyncLastOk", time).commit()
        }
    }

    fun lastPullSyncTime(): Long = prefs.getLong("lastPullSyncTime", 0L)

    fun recordPullSync(time: Long = System.currentTimeMillis()) {
        synchronized(lock) {
            prefs.edit().putLong("lastPullSyncTime", time).commit()
        }
    }

    fun settings(): FilterSettings = ConfigCodec.decode(JSONObject(prefs.getString("settings", "{}")!!))

    fun save(settings: FilterSettings) {
        synchronized(lock) {
            val nextRev = nextConfigRevisionLocked()
            check(prefs.edit()
                .putString("settings", ConfigCodec.encode(settings).toString())
                .putLong("configRevision", nextRev)
                .commit())
        }
        RemoteConfigSync.syncConfigAsync(appContext)
    }

    fun cloud(): String = prefs.getString("cloud", "")!!

    fun snapshot(): String = synchronized(lock) { buildSnapshotLocked() }

    internal fun configEnvelopeSnapshot(): ConfigSnapshotData = synchronized(lock) {
        val id = instanceId()
        val rev = configRevision()
        val secret = pullSecret()
        ConfigSnapshotData(
            instanceId = id,
            revision = rev,
            updatedAt = System.currentTimeMillis(),
            pullSecret = secret,
            payloadJson = buildSnapshotLocked(id, rev),
        )
    }

    private fun buildSnapshotLocked(
        id: String = instanceId(),
        rev: Long = configRevision(),
    ): String = JSONObject()
        .put("settings", ConfigCodec.encode(settings()))
        .put("cloud", cloud())
        .put("fluidCloud", fluidCloud())
        .put("focusNotification", focusNotification())
        .put("profileDownloadIncludeReposts", profileDownloadIncludeReposts())
        .put("syncMode", syncMode().wireValue)
        .put("instanceId", id)
        .put("revision", rev)
        .toString()

    fun lastSync(): Long = prefs.getLong("lastSync", 0)
    fun syncError(): String = prefs.getString("syncError", "")!!
    fun etag(): String = prefs.getString("etag", "")!!

    fun synced(text: String?, etag: String) {
        synchronized(lock) {
            val nextRev = nextConfigRevisionLocked()
            val edit = prefs.edit()
                .putLong("lastSync", System.currentTimeMillis())
                .putString("syncError", "")
                .putString("etag", etag)
                .putLong("configRevision", nextRev)
            if (text != null) edit.putString("cloud", text)
            check(edit.commit())
        }
        RemoteConfigSync.syncConfigAsync(appContext)
    }

    fun syncFailed(message: String) { commit(prefs.edit().putString("syncError", message)) }

    /** One-shot post-install guide for the OEM autostart / live-activity switches. */
    fun needsOemGuide(): Boolean = !prefs.getBoolean("oemGuideShown", false)
    fun markOemGuideShown() { commit(prefs.edit().putBoolean("oemGuideShown", true)) }
    fun diagnostics(): JSONObject = JSONObject(prefs.getString("diagnostics", "{}")!!)

    fun report(json: JSONObject) {
        synchronized(lock) {
            val previous = diagnostics()
            for (key in json.keys()) if (key in setOf("version", "moduleVersion", "moduleCode", "loadingMode", "hooks", "adapter", "pid", "fg", "seen", "filtered", "error", "responses", "rules", "rejected", "probe", "mediaDownload", "mediaScan",
                    "sspAds", "sspScan", "sspPolicyCalls", "sspSlots", "sspBlocked",
                    "configRevision", "configSource",
                    "envelopes", "jsonParsed", "entriesArrays", "entriesInspected", "tweets", "texts", "replies", "promoted", "reposts", "blocked")) previous.put(key, json.opt(key))
            previous.put("lastSeen", System.currentTimeMillis())
            val history = HistoryStore.append(history(), json.optJSONArray("events"), System.currentTimeMillis())
            commit(prefs.edit().putString("diagnostics", previous.toString()).putString("history", history.records.toString())
                .putLong("blocked", blocked() + history.added))
            if (BuildConfig.DEBUG) {
                val file = AtomicFile(debugStatus)
                var stream: java.io.FileOutputStream? = null
                try {
                    stream = file.startWrite()
                    // The structural fingerprint is schema-only and kept out of persisted prefs.
                    previous.put("fp", json.optJSONArray("fp") ?: JSONArray())
                    stream.write(previous.toString().toByteArray(Charsets.UTF_8))
                    file.finishWrite(stream)
                } catch (_: Exception) { file.failWrite(stream) }
            }
        }
    }

    fun blocked(): Long = prefs.getLong("blocked", 0)
    fun history(): JSONArray = JSONArray(prefs.getString("history", "[]")!!)
    fun marker(): JSONObject = JSONObject(prefs.getString("marker", "{}")!!)

    fun reportMarker(payload: JSONObject) {
        synchronized(lock) {
            val marker = marker()
            if (!marker.has("firstSeen")) marker.put("firstSeen", System.currentTimeMillis())
            marker.put("lastSeen", System.currentTimeMillis())
            for (key in listOf("pid", "version", "phase", "fallback", "hooks", "adapter", "error")) if (payload.has(key)) marker.put(key, payload.opt(key))
            commit(prefs.edit().putString("marker", marker.toString()))
        }
    }

    /** System-side hook presence markers, keyed "hookMarker.<phase>" — proof a scope is active. */
    fun reportHookMarker(payload: JSONObject) {
        synchronized(lock) {
            val phase = payload.optString("phase")
            if (phase.isBlank()) return
            payload.put("lastSeen", System.currentTimeMillis())
            commit(prefs.edit().putString("hookMarker.$phase", payload.toString()))
        }
    }

    fun hookMarker(phase: String): JSONObject? =
        prefs.getString("hookMarker.$phase", null)?.let { runCatching { JSONObject(it) }.getOrNull() }

    /** Version code the fluid-cloud scope prompt was last shown for; 0 = never. */
    fun scopePromptVersion(): Int = prefs.getInt("scopePromptVersion", 0)
    fun setScopePromptShown(version: Int) { commit(prefs.edit().putInt("scopePromptVersion", version)) }
    fun clearHistory() { synchronized(lock) { commit(prefs.edit().remove("history").remove("blocked")) } }

    fun fluidCloud(): Boolean = prefs.getBoolean("fluidCloud", false)
    fun setFluidCloud(enabled: Boolean) {
        synchronized(lock) {
            val nextRev = nextConfigRevisionLocked()
            check(prefs.edit().putBoolean("fluidCloud", enabled).putLong("configRevision", nextRev).commit())
        }
        createChannelsIfEnabled()
        RemoteConfigSync.syncConfigAsync(appContext)
    }

    fun focusNotification(): Boolean = !BuildConfig.FPA_COMPAT && prefs.getBoolean("focusNotification", false)
    fun setFocusNotification(enabled: Boolean) {
        synchronized(lock) {
            val nextRev = nextConfigRevisionLocked()
            check(prefs.edit().putBoolean("focusNotification", enabled).putLong("configRevision", nextRev).commit())
        }
        createChannelsIfEnabled()
        RemoteConfigSync.syncConfigAsync(appContext)
    }

    /**
     * The live notifications are normally posted by X's process, which never creates
     * channels under this package; without this the system's per-app notification page
     * shows "no channels" and OEM focus-permission UI has nothing to attach to.
     */
    fun createChannelsIfEnabled() {
        runCatching {
            if (fluidCloud()) io.github.xblocker.fluid.FluidStatus.ensureChannels(appContext)
            if (focusNotification()) io.github.xblocker.fluid.FocusStatus.ensureChannels(appContext)
        }
    }

    fun autoUpdate(): Boolean = !BuildConfig.FPA_COMPAT && prefs.getBoolean("autoUpdate", true)
    fun setAutoUpdate(enabled: Boolean) { check(prefs.edit().putBoolean("autoUpdate", enabled).commit()) }

    /** Default true: write DCIM/X/.nomedia so system galleries do not scan saved media. */
    fun hideMediaFromGallery(): Boolean = prefs.getBoolean("hideMediaFromGallery", true)
    fun setHideMediaFromGallery(enabled: Boolean) { check(prefs.edit().putBoolean("hideMediaFromGallery", enabled).commit()) }

    /** Default false: profile "Download all" collects only the profile owner's own posts unless enabled. */
    fun profileDownloadIncludeReposts(): Boolean = prefs.getBoolean("profileDownloadIncludeReposts", false)
    fun setProfileDownloadIncludeReposts(enabled: Boolean) {
        synchronized(lock) {
            val nextRev = nextConfigRevisionLocked()
            check(prefs.edit().putBoolean("profileDownloadIncludeReposts", enabled).putLong("configRevision", nextRev).commit())
        }
        RemoteConfigSync.syncConfigAsync(appContext)
    }

    /** Migration schema version already completed or dismissed by the user. */
    fun mediaMigrationPromptVersion(): Int = prefs.getInt("mediaMigrationPromptVersion", 0)
    fun setMediaMigrationPromptHandled(version: Int) { commit(prefs.edit().putInt("mediaMigrationPromptVersion", version)) }

    /** Update channel: 0 = stable only, 1 = include pre-releases. */
    fun updateChannel(): Int = prefs.getInt("updateChannel", 0).coerceIn(0, 1)
    fun setUpdateChannel(channel: Int) { check(prefs.edit().putInt("updateChannel", channel.coerceIn(0, 1)).commit()) }

    /** SuKIsu-style color mode: 0 system, 1 light, 2 dark, 3-5 the Monet variants. */
    fun colorMode(): Int = prefs.getInt("colorMode", 0)
    fun setColorMode(mode: Int) { check(prefs.edit().putInt("colorMode", mode).commit()) }

    fun appearance() = io.github.xblocker.ui.AppearanceSettings(
        blur = prefs.getBoolean("ui.blur", true),
        floatingBar = prefs.getBoolean("ui.floatingBar", true),
        liquidGlass = prefs.getBoolean("ui.liquidGlass", true),
        predictiveBack = prefs.getBoolean("ui.predictiveBack", true),
        scale = prefs.getFloat("ui.scale", 1f).coerceIn(0.8f, 1.1f),
    )

    fun setAppearance(value: io.github.xblocker.ui.AppearanceSettings) {
        check(prefs.edit().putBoolean("ui.blur", value.blur)
            .putBoolean("ui.floatingBar", value.floatingBar)
            .putBoolean("ui.liquidGlass", value.liquidGlass)
            .putBoolean("ui.predictiveBack", value.predictiveBack)
            .putFloat("ui.scale", value.scale.coerceIn(0.8f, 1.1f)).commit())
    }

    private fun nextConfigRevisionLocked(): Long = prefs.getLong("configRevision", 0L).coerceAtLeast(0L) + 1L

    private fun commit(edit: android.content.SharedPreferences.Editor) {
        edit.commit()
    }

    companion object {
        private val lock = Any()
        private val random = SecureRandom()
        private val HEX_CHARS = "0123456789abcdef".toCharArray()

        fun report(context: Context, payloadJson: String): JSONObject {
            val report = JSONObject(payloadJson)
            Repository(context.applicationContext).report(report)
            return report
        }

        private fun generatePullSecretHex(): String {
            val bytes = ByteArray(32)
            random.nextBytes(bytes)
            val out = CharArray(bytes.size * 2)
            for (i in bytes.indices) {
                val v = bytes[i].toInt() and 0xFF
                out[i * 2] = HEX_CHARS[v ushr 4]
                out[i * 2 + 1] = HEX_CHARS[v and 0x0F]
            }
            return String(out)
        }
    }
}
