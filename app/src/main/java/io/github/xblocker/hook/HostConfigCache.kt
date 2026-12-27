package io.github.xblocker.hook

import android.content.Context
import io.github.xblocker.core.ConfigCodec
import io.github.xblocker.data.ConfigEnvelope
import io.github.xblocker.data.RemoteConfigContract
import org.json.JSONObject
import java.io.File
import java.util.concurrent.Executor
import java.util.concurrent.Executors

internal data class ConfigVersion(
    val instanceId: String,
    val revision: Long,
    val isLegacy: Boolean = instanceId == HostConfigCache.LEGACY_INSTANCE_ID && revision == 0L,
)

internal object ConfigFreshness {
    /**
     * Enforces monotonic `(instanceId, revision)` ordering while allowing:
     * - initial load (`current == null`)
     * - XBlocker data wipe / reinstall (`candidate.instanceId != current.instanceId`)
     * - higher revision within the same `instanceId` (`candidate.revision > current.revision`)
     * - upgrading from a legacy unversioned FPA cache (`current.isLegacy`)
     */
    fun shouldAccept(current: ConfigVersion?, candidate: ConfigVersion): Boolean {
        if (current == null) return true
        if (current.isLegacy) return true
        if (candidate.isLegacy) return false
        if (candidate.instanceId != current.instanceId) return true
        return candidate.revision > current.revision
    }

    fun versionOf(envelope: ConfigEnvelope): ConfigVersion = ConfigVersion(
        instanceId = envelope.instanceId,
        revision = envelope.revision,
        isLegacy = envelope.instanceId == HostConfigCache.LEGACY_INSTANCE_ID && envelope.revision == 0L,
    )
}

/**
 * L2 host-local configuration cache stored in X's private `noBackupFilesDir/xblocker/config_cache.json`
 * via `android.util.AtomicFile`. Enabled in BOTH Standard and FPA builds.
 *
 * - Read once at startup; writes are dispatched asynchronously on a dedicated background thread
 *   (no main-thread `fsync()`, no permanent `SharedPreferencesImpl` heap retention).
 * - Wraps payloads in [RemoteConfigContract] envelopes with `(instanceId, revision)` monotony.
 * - Migrates legacy FPA `SharedPreferences("xblocker_fpa_config")` once if `config_cache.json`
 *   does not exist yet.
 * - Never persists synthetic L3 fallback (enforced by callers passing `persistToCache = false`
 *   and rejected if `source == SOURCE_SYNTHETIC_L3`).
 */
internal class HostConfigCache internal constructor(
    private val storage: AtomicFileStorage,
    private val writeExecutor: Executor,
    private val legacyReader: (() -> String?)? = null,
    private val legacyCleaner: (() -> Unit)? = null,
    private val nowMs: () -> Long = { System.currentTimeMillis() },
    private val onLog: (String) -> Unit = {},
) {
    private val stateLock = Any()
    @Volatile private var cachedVersion: ConfigVersion? = null
    @Volatile private var diskChecked = false

    constructor(
        context: Context,
        onLog: (String) -> Unit = {},
    ) : this(
        storage = AndroidAtomicFileStorage(cacheFile(context)),
        writeExecutor = defaultWriteExecutor,
        legacyReader = { readLegacyFpaPrefsIfFileExists(context) },
        legacyCleaner = { kotlin.runCatching { context.deleteSharedPreferences(LEGACY_PREFS_NAME) } },
        nowMs = { System.currentTimeMillis() },
        onLog = onLog,
    )

    fun readEnvelope(): ConfigEnvelope? {
        if (storage.exists()) {
            val raw = runCatching { storage.readUtf8(MAX_CACHE_BYTES) }.getOrNull()
            if (raw != null) {
                val envelope = parseAndValidateEnvelope(raw)
                if (envelope != null) {
                    synchronized(stateLock) {
                        cachedVersion = ConfigFreshness.versionOf(envelope)
                        diskChecked = true
                    }
                    return envelope
                }
            }
            // Corrupt or truncated file: delete cleanly so X never crashes or loops on bad state.
            storage.delete()
            synchronized(stateLock) {
                cachedVersion = null
                diskChecked = true
            }
            onLog("XBlocker.Cache: corrupt config cache removed")
            return null
        }

        // Upgrade migration for existing FPA users when config_cache.json does not exist yet.
        val legacyRaw = runCatching { legacyReader?.invoke() }.getOrNull()
        synchronized(stateLock) { diskChecked = true }
        if (legacyRaw == null) return null
        val migrated = extractEnvelopeFromSnapshot(legacyRaw, source = SOURCE_LEGACY, nowMs = nowMs())
        if (migrated == null) {
            runCatching { legacyCleaner?.invoke() }
            onLog("XBlocker.Cache: corrupt legacy FPA config cleared")
            return null
        }
        saveEnvelopeAsync(migrated) { written ->
            if (written) runCatching { legacyCleaner?.invoke() }
        }
        return migrated
    }

    /** Convenience accessor returning the unwrapped payload JSON (used by FPA tests & legacy callers). */
    fun read(): String? = readEnvelope()?.payloadJson

    /**
     * Synchronous validated save of a raw snapshot JSON string.
     * Throws [IllegalArgumentException] if the payload is malformed or oversized, leaving any
     * existing valid cache untouched.
     */
    fun save(snapshot: String) {
        val envelope = extractEnvelopeFromSnapshot(snapshot, source = SOURCE_LOCAL, nowMs = nowMs())
            ?: throw IllegalArgumentException("Invalid XBlocker configuration")
        saveEnvelopeSync(envelope)
    }

    /**
     * Synchronously persists [envelope] if it is valid, non-synthetic, and satisfies monotonic
     * freshness against the currently cached `(instanceId, revision)`.
     * Returns `true` if written, `false` if rejected as stale or synthetic.
     */
    fun saveEnvelopeSync(envelope: ConfigEnvelope): Boolean {
        if (envelope.source == SOURCE_SYNTHETIC_L3) return false
        require(isValidPayload(envelope.payload)) { "Invalid XBlocker configuration" }
        ensureDiskVersionLoaded()
        val candidateVersion = ConfigFreshness.versionOf(envelope)
        val serialized = wrapForStorage(envelope)
        synchronized(stateLock) {
            if (!ConfigFreshness.shouldAccept(cachedVersion, candidateVersion)) {
                return false
            }
            storage.writeUtf8(serialized)
            cachedVersion = candidateVersion
            diskChecked = true
            return true
        }
    }

    /**
     * Asynchronously persists [envelope] on the dedicated background executor (zero main-thread `fsync()`).
     * Never writes synthetic L3 fallbacks or older `(instanceId, revision)` payloads.
     */
    fun saveEnvelopeAsync(envelope: ConfigEnvelope, onComplete: ((Boolean) -> Unit)? = null) {
        if (envelope.source == SOURCE_SYNTHETIC_L3 || !isValidPayload(envelope.payload)) {
            onComplete?.invoke(false)
            return
        }
        val candidateVersion = ConfigFreshness.versionOf(envelope)
        val serialized = runCatching { wrapForStorage(envelope) }.getOrNull() ?: run {
            onComplete?.invoke(false)
            return
        }
        writeExecutor.execute {
            val written = runCatching {
                ensureDiskVersionLoaded()
                synchronized(stateLock) {
                    if (!ConfigFreshness.shouldAccept(cachedVersion, candidateVersion)) {
                        return@synchronized false
                    }
                    storage.writeUtf8(serialized)
                    cachedVersion = candidateVersion
                    diskChecked = true
                    true
                }
            }.onFailure { error ->
                onLog("XBlocker.Cache: async config write failed: ${error.javaClass.simpleName}")
            }.getOrDefault(false)
            onComplete?.invoke(written)
        }
    }

    private fun ensureDiskVersionLoaded() {
        if (diskChecked) return
        val existingVersion = if (storage.exists()) {
            runCatching { storage.readUtf8(MAX_CACHE_BYTES) }
                .getOrNull()
                ?.let(::parseAndValidateEnvelope)
                ?.let(ConfigFreshness::versionOf)
        } else {
            null
        }
        synchronized(stateLock) {
            if (!diskChecked) {
                if (cachedVersion == null) cachedVersion = existingVersion
                diskChecked = true
            }
        }
    }

    private fun wrapForStorage(envelope: ConfigEnvelope): String = RemoteConfigContract.wrapEnvelope(
        instanceId = envelope.instanceId,
        revision = envelope.revision,
        updatedAt = envelope.updatedAt.coerceAtLeast(0L),
        payloadJson = envelope.payloadJson,
        source = envelope.source,
        // Never persist pullSecret into X's L2 disk cache.
        pullSecret = null,
    )

    companion object {
        const val CACHE_FILE_NAME = "config_cache.json"
        const val LEGACY_PREFS_NAME = "xblocker_fpa_config"
        const val LEGACY_INSTANCE_ID = "legacy"
        const val SOURCE_REMOTE = "remote"
        const val SOURCE_PULL_SYNC = "pull_sync"
        const val SOURCE_PROVIDER = "provider"
        const val SOURCE_LOCAL = "local"
        const val SOURCE_LEGACY = "legacy"
        const val SOURCE_SYNTHETIC_L3 = "synthetic_l3"
        private const val MAX_CACHE_BYTES = RemoteConfigContract.MAX_ENVELOPE_CHARS * 4

        private val defaultWriteExecutor: Executor = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "XBlocker-config-io").apply { isDaemon = true }
        }

        fun cacheFile(context: Context): File = File(xblockerPrivateDir(context), CACHE_FILE_NAME)

        fun isValidPayload(payload: JSONObject): Boolean = runCatching {
            val serializedLength = payload.toString().length
            if (serializedLength > RemoteConfigContract.MAX_ENVELOPE_CHARS) return@runCatching false
            val settings = payload.optJSONObject("settings") ?: return@runCatching false
            ConfigCodec.decode(settings)
            payload.opt("cloud") is String
        }.getOrDefault(false)

        fun parseAndValidateEnvelope(raw: String): ConfigEnvelope? {
            val envelope = RemoteConfigContract.unwrapEnvelope(raw) ?: return null
            if (envelope.source == SOURCE_SYNTHETIC_L3) return null
            return envelope.takeIf { isValidPayload(it.payload) }
        }

        fun extractEnvelopeFromSnapshot(
            rawSnapshot: String,
            source: String? = null,
            nowMs: Long = System.currentTimeMillis(),
        ): ConfigEnvelope? {
            if (rawSnapshot.isEmpty() || rawSnapshot.length > RemoteConfigContract.MAX_ENVELOPE_CHARS) return null
            // Accept already-wrapped envelopes transparently if passed.
            RemoteConfigContract.unwrapEnvelope(rawSnapshot)?.let { env ->
                if (!isValidPayload(env.payload)) return null
                return if (source != null && env.source == null) env.copy(source = source) else env
            }
            if (!rawSnapshot.trimStart().startsWith("{")) return null
            val payload = runCatching { JSONObject(rawSnapshot) }.getOrNull() ?: return null
            if (!isValidPayload(payload)) return null
            val rawInstanceId = (payload.opt("instanceId") as? String)?.takeIf { it.isNotBlank() }
            val rawRevision = when (val rev = payload.opt("revision")) {
                is Int -> rev.toLong()
                is Long -> rev
                else -> null
            }?.takeIf { it >= 0L }
            val isLegacy = rawInstanceId == null
            val instanceId = rawInstanceId ?: LEGACY_INSTANCE_ID
            val revision = if (isLegacy) 0L else (rawRevision ?: 0L)
            val resolvedSource = if (isLegacy && source == null) SOURCE_LEGACY else source
            return ConfigEnvelope(
                cacheSchema = RemoteConfigContract.SCHEMA_VERSION,
                instanceId = instanceId,
                revision = revision,
                updatedAt = nowMs.coerceAtLeast(0L),
                payload = payload,
                source = resolvedSource,
            )
        }
    }
}

/**
 * Avoid opening SharedPreferences (which caches SharedPreferencesImpl in ContextImpl permanently)
 * unless the legacy FPA XML file actually exists on disk.
 */
private fun readLegacyFpaPrefsIfFileExists(context: Context): String? {
    val prefsFile = runCatching { File(context.dataDir, "shared_prefs/${HostConfigCache.LEGACY_PREFS_NAME}.xml") }.getOrNull()
    if (prefsFile == null || !prefsFile.isFile) return null
    return runCatching {
        context.getSharedPreferences(HostConfigCache.LEGACY_PREFS_NAME, Context.MODE_PRIVATE).getString("snapshot", null)
    }.getOrNull()
}
