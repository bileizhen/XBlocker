package io.github.xblocker.hook

import android.content.Context
import android.content.SharedPreferences
import io.github.xblocker.BuildConfig
import io.github.xblocker.core.ConfigCodec
import io.github.xblocker.core.FilterSettings
import io.github.xblocker.data.ConfigEnvelope
import io.github.xblocker.data.RemoteConfigContract
import io.github.xblocker.data.SyncMode
import java.io.File
import java.io.FileInputStream
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/** Abstraction over LSPosed remote preferences/files so L0 config loading is pure-JVM testable. */
internal interface RemoteConfigSource {
    val supported: Boolean
    fun getPreferences(group: String): SharedPreferences?
    fun listFiles(): Array<String>
    fun readFileText(name: String, maxBytes: Int): String?
}

internal class HookBridgeRemoteConfigSource(private val bridge: HookBridge) : RemoteConfigSource {
    override val supported: Boolean get() = bridge.supportsRemoteConfig

    override fun getPreferences(group: String): SharedPreferences? =
        if (!supported) null else bridge.getRemotePreferences(group)

    override fun listFiles(): Array<String> =
        if (!supported) emptyArray() else bridge.listRemoteFiles()

    override fun readFileText(name: String, maxBytes: Int): String? {
        if (!supported || name.isBlank()) return null
        return runCatching {
            bridge.openRemoteFile(name)?.use { pfd ->
                FileInputStream(pfd.fileDescriptor).use { input ->
                    readBoundedUtf8(input, maxBytes)
                }
            }
        }.getOrNull()
    }
}

internal data class ResolvedConfig(
    val settings: FilterSettings,
    val effectiveCloud: String,
    val fluidCloud: Boolean,
    val focusNotification: Boolean,
    val profileDownloadIncludeReposts: Boolean,
    val syncMode: SyncMode,
    val version: ConfigVersion?,
    val source: String,
    val isSyntheticL3: Boolean,
)

/**
 * Coordinates the zero-wakeup 3-tier configuration chain (L0 -> L2 -> L3) plus saved-media ID
 * remote mirroring and dropped-callback self-healing on foreground resume.
 *
 * - L0: LSPosed daemon `RemotePreferences` + `openRemoteFile(config_<rev>.json)` (API 101/102)
 * - L2: X-local `HostConfigCache` (`noBackupFilesDir/xblocker/config_cache.json`)
 * - L3: Built-in fallback (`FilterSettings()` + `EmbeddedModule.keywords(...)`), NEVER persisted to L2!
 */
internal class RemoteConfigLoader(
    private val remoteSource: RemoteConfigSource,
    private val hostConfig: HostConfigCache,
    private val savedMediaStorage: AtomicFileStorage,
    private val builtInKeywordsProvider: () -> String?,
    private val isFpaCompat: Boolean = BuildConfig.FPA_COMPAT,
    private val ioExecutor: Executor = defaultIoExecutor,
    private val onConfigApplied: (ResolvedConfig) -> Unit,
    private val onSavedMediaUpdated: (String) -> Unit = {},
    private val onLog: (String) -> Unit = {},
) {
    private val configLock = Any()
    private val savedMediaLock = Any()
    private val configReloadDirty = AtomicBoolean(false)
    private val configReloadRunning = AtomicBoolean(false)
    private val mediaReloadDirty = AtomicBoolean(false)
    private val mediaReloadRunning = AtomicBoolean(false)
    private val resumeHealDirty = AtomicBoolean(false)
    private val resumeHealRunning = AtomicBoolean(false)

    // Keep strong references to RemotePreferences and listener to prevent WeakHashMap eviction.
    private var remotePrefs: SharedPreferences? = null
    private var prefListener: SharedPreferences.OnSharedPreferenceChangeListener? = null

    @Volatile private var appliedVersion: ConfigVersion? = null
    @Volatile private var appliedConfigSource: String = HostConfigCache.SOURCE_SYNTHETIC_L3
    @Volatile private var lastCheckedRemoteConfigFile: String? = null
    @Volatile private var lastCheckedSavedMediaFile: String? = null
    @Volatile private var appliedSavedMediaRev: Long = -1L
    @Volatile private var cachedSavedMediaIds: String? = null
    @Volatile private var cachedPullSecret: String = ""

    fun currentConfigRevision(): Long = appliedVersion?.revision ?: 0L
    fun currentConfigSource(): String = appliedConfigSource
    fun hasUserConfig(): Boolean = appliedVersion != null
    fun cachedSavedMediaIds(): String? = cachedSavedMediaIds

    /** Returns the latest pull_secret from memory (or quick RemotePreferences lookup), never logged. */
    fun pullSecret(): String {
        val current = cachedPullSecret
        if (current.isNotEmpty()) return current
        val refreshed = remotePrefs?.safeGetString(RemoteConfigContract.KEY_PULL_SECRET).orEmpty()
        if (refreshed.isNotEmpty()) cachedPullSecret = refreshed
        return refreshed
    }

    /**
     * Performs startup resolution synchronously across L0 -> L2 -> L3 (NEVER performs cross-process
     * `ModuleProvider` IPC on X's main thread during `Application.attach()`), attaches the L0
     * `OnSharedPreferenceChangeListener` when supported, and schedules the one-shot FPA first-boot
     * snapshot fetch asynchronously on [ioExecutor] ONLY when neither L0 nor L2 exists.
     */
    fun initialize(fpaFirstBootProvider: (() -> String?)? = null): ResolvedConfig {
        val l2 = runCatching { hostConfig.readEnvelope() }.getOrNull()
        val l0 = if (remoteSource.supported) {
            val prefs = runCatching { remoteSource.getPreferences(RemoteConfigContract.REMOTE_PREFS_GROUP) }.getOrNull()
            remotePrefs = prefs
            refreshPullSecretLocked(prefs)
            readRemoteConfigEnvelope(prefs)
        } else {
            null
        }

        val chosen: Pair<ConfigEnvelope?, Boolean> = when {
            l0 != null && (l2 == null || ConfigFreshness.shouldAccept(
                ConfigFreshness.versionOf(l2),
                ConfigFreshness.versionOf(l0),
            )) -> l0.copy(source = HostConfigCache.SOURCE_REMOTE) to true
            l2 != null -> l2 to false
            else -> null to false
        }

        val resolved = if (chosen.first != null) {
            applyEnvelopeLocked(chosen.first!!, persistToCache = chosen.second)
                ?: buildSyntheticL3()
        } else {
            buildSyntheticL3()
        }

        // If L2 won with the same (instanceId, revision) as L0, still capture L0's in-memory pullSecret
        // (L2 disk cache intentionally strips pullSecret).
        if (l0 != null) {
            maybeUpdatePullSecretFromEnvelope(l0)
        }

        if (resolved.isSyntheticL3) {
            synchronized(configLock) {
                appliedVersion = null
                appliedConfigSource = HostConfigCache.SOURCE_SYNTHETIC_L3
            }
            onConfigApplied(resolved)
            // FPA first-boot only: fetch snapshot asynchronously so Application.attach() never blocks.
            if (l0 == null && l2 == null && fpaFirstBootProvider != null) {
                ioExecutor.execute {
                    val fetched = runCatching { fpaFirstBootProvider() }.getOrNull()
                    if (!fetched.isNullOrBlank()) {
                        applyExternalSnapshot(
                            rawSnapshot = fetched,
                            source = HostConfigCache.SOURCE_PROVIDER,
                            persistToCache = true,
                        )
                    }
                }
            }
        }

        registerRemoteListener()
        return resolved
    }

    /** Applies an external snapshot (e.g. from PullSync piggyback or LIVE_REPORT ModuleProvider). */
    fun applyExternalSnapshot(rawSnapshot: String, source: String, persistToCache: Boolean): Boolean {
        val envelope = HostConfigCache.extractEnvelopeFromSnapshot(rawSnapshot, source = source) ?: return false
        return applyEnvelopeLocked(envelope, persistToCache = persistToCache) != null
    }

    /**
     * Zero-wakeup self-healing backstop called on every X foreground resume (`resumed: 0 -> 1`).
     * Uses daemon-only `listRemoteFiles()` to recover from dropped `oneway` preference callbacks
     * (and XBlocker wipe/reinstall resets) for both config and saved-media files.
     */
    fun onForegroundResume() {
        if (!remoteSource.supported) return
        resumeHealDirty.set(true)
        if (!resumeHealRunning.compareAndSet(false, true)) return
        ioExecutor.execute {
            try {
                while (resumeHealDirty.getAndSet(false)) {
                    checkRemoteFilesNow()
                }
            } finally {
                resumeHealRunning.set(false)
                if (resumeHealDirty.get()) onForegroundResume()
            }
        }
    }

    /** Synchronously checks L0 `listRemoteFiles()` for newer config & saved-media files. */
    internal fun checkRemoteFilesNow() {
        if (!remoteSource.supported) return
        val prefs = ensureRemotePrefs()
        refreshPullSecretLocked(prefs)
        val files = runCatching { remoteSource.listFiles() }.getOrDefault(emptyArray())
        if (files.isEmpty()) return

        // 1. Config self-heal (handles monotonic rev increases, wipe-resets, and pullSecret recovery).
        val pointerConfigFile = prefs?.safeGetString(RemoteConfigContract.KEY_CONFIG_FILE)
            ?.takeIf { it.isNotBlank() && it in files }
        var bestConfigFile: String? = null
        var bestConfigRev = -1L
        for (name in files) {
            val rev = RemoteConfigContract.parseConfigRevision(name) ?: continue
            if (rev > bestConfigRev) {
                bestConfigRev = rev
                bestConfigFile = name
            }
        }
        val currentVer = appliedVersion
        val shouldReadConfig = bestConfigFile != null && (
            currentVer == null ||
                currentVer.isLegacy ||
                bestConfigRev > currentVer.revision ||
                bestConfigFile != lastCheckedRemoteConfigFile
            )
        if (shouldReadConfig) {
            val fileToRead = bestConfigFile
            val envelope = readAndParseRemoteConfigFile(fileToRead)
            lastCheckedRemoteConfigFile = fileToRead
            if (envelope != null) {
                maybeUpdatePullSecretFromEnvelope(envelope)
                applyEnvelopeLocked(envelope.copy(source = HostConfigCache.SOURCE_REMOTE), persistToCache = true)
            }
        }
        if (pointerConfigFile != null && pointerConfigFile != bestConfigFile && pointerConfigFile != lastCheckedRemoteConfigFile) {
            val pointerEnv = readAndParseRemoteConfigFile(pointerConfigFile)
            if (pointerEnv != null) {
                maybeUpdatePullSecretFromEnvelope(pointerEnv)
                if (applyEnvelopeLocked(pointerEnv.copy(source = HostConfigCache.SOURCE_REMOTE), persistToCache = true) != null) {
                    lastCheckedRemoteConfigFile = pointerConfigFile
                }
            }
        }

        // 2. Saved-media IDs self-heal.
        var bestMediaFile: String? = null
        var bestMediaRev = -1L
        for (name in files) {
            val rev = RemoteConfigContract.parseSavedMediaRevision(name) ?: continue
            if (rev > bestMediaRev) {
                bestMediaRev = rev
                bestMediaFile = name
            }
        }
        val healedMediaContent: String? = if (bestMediaFile != null) {
            synchronized(savedMediaLock) {
                val shouldReadMedia = bestMediaRev > appliedSavedMediaRev ||
                    bestMediaFile != lastCheckedSavedMediaFile ||
                    cachedSavedMediaIds == null
                if (!shouldReadMedia) {
                    null
                } else {
                    val content = runCatching {
                        remoteSource.readFileText(bestMediaFile, MAX_SAVED_MEDIA_BYTES)
                    }.getOrNull()
                    if (content != null) {
                        mirrorSavedMediaLocallyLocked(content)
                        cachedSavedMediaIds = content
                        appliedSavedMediaRev = bestMediaRev
                        lastCheckedSavedMediaFile = bestMediaFile
                    }
                    content
                }
            }
        } else {
            null
        }
        if (healedMediaContent != null) {
            onSavedMediaUpdated(healedMediaContent)
        }
    }

    /** Reads saved-media IDs from L0 (mirroring locally) with fallback to X-local atomic cache. */
    fun loadSavedMediaIds(forceRemote: Boolean = false): String? {
        if (remoteSource.supported) {
            val remote = readRemoteSavedMediaIds(forceRemote)
            if (remote != null) return remote
            return cachedSavedMediaIds ?: readLocalSavedMediaIds()
        }
        return readLocalSavedMediaIds() ?: cachedSavedMediaIds
    }

    fun readLocalSavedMediaIds(): String? = synchronized(savedMediaLock) {
        readLocalSavedMediaIdsLocked()
    }

    fun saveLocalSavedMediaIdsAsync(content: String) {
        synchronized(savedMediaLock) {
            cachedSavedMediaIds = content
        }
        ioExecutor.execute {
            synchronized(savedMediaLock) {
                mirrorSavedMediaLocallyLocked(content)
            }
        }
    }

    private fun registerRemoteListener() {
        val prefs = remotePrefs ?: return
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { changedPrefs, key ->
            // NEVER perform file I/O or JSON parsing on the Binder callback thread.
            if (key == null || key in CONFIG_PREF_KEYS) {
                scheduleConfigReload(changedPrefs)
            }
            if (key == null || key in SAVED_MEDIA_PREF_KEYS) {
                scheduleMediaReload()
            }
        }
        prefListener = listener
        runCatching { prefs.registerOnSharedPreferenceChangeListener(listener) }
    }

    private fun scheduleConfigReload(changedPrefs: SharedPreferences) {
        configReloadDirty.set(true)
        if (!configReloadRunning.compareAndSet(false, true)) return
        ioExecutor.execute {
            try {
                while (configReloadDirty.getAndSet(false)) {
                    val envelope = readRemoteConfigEnvelope(changedPrefs)
                    if (envelope != null) {
                        maybeUpdatePullSecretFromEnvelope(envelope)
                        applyEnvelopeLocked(
                            envelope.copy(source = HostConfigCache.SOURCE_REMOTE),
                            persistToCache = true,
                        )
                    }
                    refreshPullSecretLocked(changedPrefs)
                }
            } finally {
                configReloadRunning.set(false)
                if (configReloadDirty.get()) scheduleConfigReload(changedPrefs)
            }
        }
    }

    private fun scheduleMediaReload() {
        mediaReloadDirty.set(true)
        if (!mediaReloadRunning.compareAndSet(false, true)) return
        ioExecutor.execute {
            try {
                while (mediaReloadDirty.getAndSet(false)) {
                    val content = readRemoteSavedMediaIds(force = true)
                    if (content != null) onSavedMediaUpdated(content)
                }
            } finally {
                mediaReloadRunning.set(false)
                if (mediaReloadDirty.get()) scheduleMediaReload()
            }
        }
    }

    private fun ensureRemotePrefs(): SharedPreferences? {
        val existing = remotePrefs
        if (existing != null) return existing
        if (!remoteSource.supported) return null
        val loaded = runCatching { remoteSource.getPreferences(RemoteConfigContract.REMOTE_PREFS_GROUP) }.getOrNull()
        if (loaded != null) {
            remotePrefs = loaded
            if (prefListener == null) registerRemoteListener()
        }
        return loaded
    }

    private fun refreshPullSecretLocked(prefs: SharedPreferences?) {
        val secret = prefs?.safeGetString(RemoteConfigContract.KEY_PULL_SECRET).orEmpty()
        if (secret.isEmpty()) return
        val prefInstance = prefs?.safeGetString(RemoteConfigContract.KEY_INSTANCE_ID)?.takeIf { it.isNotBlank() }
        val prefRev = prefs?.safeGetLong(RemoteConfigContract.KEY_REVISION, -1L) ?: -1L
        synchronized(configLock) {
            val current = appliedVersion
            if (cachedPullSecret.isEmpty() || current == null || current.isLegacy) {
                cachedPullSecret = secret
                return
            }
            // Never let a frozen/stale RemotePreferences snapshot (from a dropped oneway callback)
            // overwrite a pullSecret already healed from a newer config_<rev>.json.
            if (prefInstance != null && prefRev >= 0L && prefInstance == current.instanceId && prefRev >= current.revision) {
                cachedPullSecret = secret
            }
        }
    }

    private fun readRemoteConfigEnvelope(prefs: SharedPreferences?): ConfigEnvelope? {
        val pointerFile = prefs?.safeGetString(RemoteConfigContract.KEY_CONFIG_FILE)?.takeIf { it.isNotBlank() }
        if (pointerFile != null) {
            val env = readAndParseRemoteConfigFile(pointerFile)
            if (env != null) {
                lastCheckedRemoteConfigFile = pointerFile
                return env
            }
        }
        val files = runCatching { remoteSource.listFiles() }.getOrDefault(emptyArray())
        var bestFile: String? = null
        var bestRev = -1L
        for (name in files) {
            val rev = RemoteConfigContract.parseConfigRevision(name) ?: continue
            if (rev > bestRev) {
                bestRev = rev
                bestFile = name
            }
        }
        if (bestFile == null) return null
        lastCheckedRemoteConfigFile = bestFile
        return readAndParseRemoteConfigFile(bestFile)
    }

    private fun readAndParseRemoteConfigFile(name: String): ConfigEnvelope? {
        val raw = runCatching { remoteSource.readFileText(name, MAX_CONFIG_BYTES) }.getOrNull() ?: return null
        return HostConfigCache.parseAndValidateEnvelope(raw)
    }

    private fun readRemoteSavedMediaIds(force: Boolean): String? = synchronized(savedMediaLock) {
        val prefs = ensureRemotePrefs()
        val pointerRev = prefs?.safeGetLong(RemoteConfigContract.KEY_SAVED_MEDIA_REV, -1L) ?: -1L
        val pointerFile = prefs?.safeGetString(RemoteConfigContract.KEY_SAVED_MEDIA_FILE)?.takeIf { it.isNotBlank() }

        var targetFile: String? = pointerFile
        var targetRev: Long = pointerRev
        if (force || targetFile == null || appliedSavedMediaRev < 0L) {
            val files = runCatching { remoteSource.listFiles() }.getOrDefault(emptyArray())
            var bestFile: String? = null
            var bestRev = -1L
            for (name in files) {
                val rev = RemoteConfigContract.parseSavedMediaRevision(name) ?: continue
                if (rev > bestRev) {
                    bestRev = rev
                    bestFile = name
                }
            }
            if (bestFile != null) {
                val pointerStillExists = pointerFile != null && pointerFile in files
                if (!pointerStillExists || bestRev > pointerRev) {
                    targetFile = bestFile
                    targetRev = bestRev
                }
            }
        }
        val file = targetFile ?: return@synchronized null
        if (!force && file == lastCheckedSavedMediaFile && targetRev <= appliedSavedMediaRev) {
            val existing = cachedSavedMediaIds ?: readLocalSavedMediaIdsLocked()
            if (existing != null) return@synchronized existing
        }
        var content = runCatching { remoteSource.readFileText(file, MAX_SAVED_MEDIA_BYTES) }.getOrNull()
        if (content == null && file == pointerFile) {
            // Pointer file may have been superseded if a oneway callback was dropped; scan listFiles().
            val files = runCatching { remoteSource.listFiles() }.getOrDefault(emptyArray())
            var bestFile: String? = null
            var bestRev = -1L
            for (name in files) {
                val rev = RemoteConfigContract.parseSavedMediaRevision(name) ?: continue
                if (rev > bestRev) {
                    bestRev = rev
                    bestFile = name
                }
            }
            if (bestFile != null && bestFile != file) {
                content = runCatching { remoteSource.readFileText(bestFile, MAX_SAVED_MEDIA_BYTES) }.getOrNull()
                if (content != null) {
                    mirrorSavedMediaLocallyLocked(content)
                    cachedSavedMediaIds = content
                    lastCheckedSavedMediaFile = bestFile
                    appliedSavedMediaRev = bestRev
                    return@synchronized content
                }
            }
        }
        if (content == null) return@synchronized null
        mirrorSavedMediaLocallyLocked(content)
        cachedSavedMediaIds = content
        lastCheckedSavedMediaFile = file
        if (targetRev >= 0L) appliedSavedMediaRev = targetRev
        content
    }

    private fun readLocalSavedMediaIdsLocked(): String? {
        val local = runCatching { savedMediaStorage.readUtf8(MAX_SAVED_MEDIA_BYTES) }.getOrNull()
        if (local != null && cachedSavedMediaIds == null) {
            cachedSavedMediaIds = local
        }
        return local
    }

    private fun mirrorSavedMediaLocallyLocked(content: String) {
        runCatching { savedMediaStorage.writeUtf8(content) }
            .onFailure { onLog("XBlocker.Media: local saved-media cache write failed: ${it.javaClass.simpleName}") }
    }

    private fun maybeUpdatePullSecretFromEnvelope(envelope: ConfigEnvelope) {
        val secret = envelope.pullSecret
        if (secret.isBlank()) return
        val candidateVersion = ConfigFreshness.versionOf(envelope)
        synchronized(configLock) {
            val current = appliedVersion
            if (current == null || candidateVersion == current || ConfigFreshness.shouldAccept(current, candidateVersion)) {
                cachedPullSecret = secret
            }
        }
    }

    private fun applyEnvelopeLocked(envelope: ConfigEnvelope, persistToCache: Boolean): ResolvedConfig? {
        if (envelope.source == HostConfigCache.SOURCE_SYNTHETIC_L3) return null
        if (!HostConfigCache.isValidPayload(envelope.payload)) return null
        val candidateVersion = ConfigFreshness.versionOf(envelope)
        val resolved: ResolvedConfig
        synchronized(configLock) {
            if (!ConfigFreshness.shouldAccept(appliedVersion, candidateVersion)) {
                return null
            }
            resolved = resolveUserEnvelope(envelope, candidateVersion)
            appliedVersion = candidateVersion
            appliedConfigSource = resolved.source
            if (envelope.pullSecret.isNotBlank()) {
                cachedPullSecret = envelope.pullSecret
            }
        }
        onConfigApplied(resolved)
        if (persistToCache && !resolved.isSyntheticL3) {
            hostConfig.saveEnvelopeAsync(envelope.copy(pullSecret = ""))
        }
        return resolved
    }

    private fun resolveUserEnvelope(envelope: ConfigEnvelope, version: ConfigVersion): ResolvedConfig {
        val payload = envelope.payload
        val settings = ConfigCodec.decode(payload.getJSONObject("settings"))
        val rawCloud = payload.getString("cloud")
        // Partial-fallback rule: if user enabled cloud filtering but cloud rules are empty/blank,
        // fill ONLY cloud keywords from built-in assets while preserving every user toggle.
        val effectiveCloud = if (settings.cloudEnabled && rawCloud.isBlank()) {
            runCatching { builtInKeywordsProvider() }.getOrNull().orEmpty()
        } else {
            rawCloud
        }
        return ResolvedConfig(
            settings = settings,
            effectiveCloud = effectiveCloud,
            fluidCloud = payload.optBoolean("fluidCloud", false),
            focusNotification = !isFpaCompat && payload.optBoolean("focusNotification", false),
            profileDownloadIncludeReposts = payload.optBoolean("profileDownloadIncludeReposts", false),
            syncMode = SyncMode.fromWire(payload.opt("syncMode") as? String),
            version = version,
            source = envelope.source ?: HostConfigCache.SOURCE_LOCAL,
            isSyntheticL3 = false,
        )
    }

    private fun buildSyntheticL3(): ResolvedConfig {
        val cloud = runCatching { builtInKeywordsProvider() }.getOrNull().orEmpty()
        return ResolvedConfig(
            settings = FilterSettings(),
            effectiveCloud = cloud,
            fluidCloud = false,
            focusNotification = false,
            profileDownloadIncludeReposts = false,
            syncMode = SyncMode.ON_OPEN,
            version = null,
            source = HostConfigCache.SOURCE_SYNTHETIC_L3,
            isSyntheticL3 = true,
        )
    }

    private fun SharedPreferences.safeGetString(key: String): String? =
        runCatching { getString(key, null) }.getOrNull()

    private fun SharedPreferences.safeGetLong(key: String, defaultValue: Long): Long =
        runCatching { getLong(key, defaultValue) }.getOrElse {
            runCatching { getInt(key, defaultValue.toInt()).toLong() }.getOrDefault(defaultValue)
        }

    companion object {
        const val SAVED_MEDIA_CACHE_FILE = "saved_media_ids.txt"
        private const val MAX_CONFIG_BYTES = RemoteConfigContract.MAX_ENVELOPE_CHARS * 4
        private const val MAX_SAVED_MEDIA_BYTES = 1_500_000

        private val CONFIG_PREF_KEYS = setOf(
            RemoteConfigContract.KEY_CONFIG_FILE,
            RemoteConfigContract.KEY_REVISION,
            RemoteConfigContract.KEY_INSTANCE_ID,
            RemoteConfigContract.KEY_PULL_SECRET,
        )
        private val SAVED_MEDIA_PREF_KEYS = setOf(
            RemoteConfigContract.KEY_SAVED_MEDIA_FILE,
            RemoteConfigContract.KEY_SAVED_MEDIA_REV,
        )

        private val defaultIoExecutor: Executor = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "XBlocker-config-sync").apply { isDaemon = true }
        }

        fun savedMediaCacheFile(context: Context): File =
            File(xblockerPrivateDir(context), SAVED_MEDIA_CACHE_FILE)
    }
}
