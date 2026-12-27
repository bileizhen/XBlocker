package io.github.xblocker.hook

import android.content.SharedPreferences
import io.github.xblocker.core.ConfigCodec
import io.github.xblocker.core.FilterSettings
import io.github.xblocker.data.ConfigEnvelope
import io.github.xblocker.data.RemoteConfigContract
import io.github.xblocker.data.SyncMode
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.Executor
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class HostConfigCacheTest {
    @get:Rule val tempFolder = TemporaryFolder()

    private val directExecutor = Executor { it.run() }

    private fun payloadJson(
        settings: FilterSettings = FilterSettings(),
        cloud: String = "spam-word",
        instanceId: String? = "inst-A",
        revision: Long? = 1L,
        syncMode: SyncMode = SyncMode.ON_OPEN,
        fluidCloud: Boolean = false,
        focusNotification: Boolean = false,
    ): String {
        val obj = JSONObject()
            .put("settings", ConfigCodec.encode(settings))
            .put("cloud", cloud)
            .put("fluidCloud", fluidCloud)
            .put("focusNotification", focusNotification)
            .put("syncMode", syncMode.wireValue)
        if (instanceId != null) obj.put("instanceId", instanceId)
        if (revision != null) obj.put("revision", revision)
        return obj.toString()
    }

    private fun makeEnvelope(
        instanceId: String,
        revision: Long,
        settings: FilterSettings = FilterSettings(),
        cloud: String = "spam-word",
        syncMode: SyncMode = SyncMode.ON_OPEN,
        source: String? = HostConfigCache.SOURCE_REMOTE,
    ): ConfigEnvelope = ConfigEnvelope(
        cacheSchema = RemoteConfigContract.SCHEMA_VERSION,
        instanceId = instanceId,
        revision = revision,
        updatedAt = 1_700_000_000_000L + revision,
        payload = JSONObject(payloadJson(settings, cloud, instanceId, revision, syncMode)),
        source = source,
    )

    private class FakeSharedPreferences : SharedPreferences {
        private val map = linkedMapOf<String, Any?>()
        private val listeners = mutableListOf<SharedPreferences.OnSharedPreferenceChangeListener>()

        fun putAllAndNotify(entries: Map<String, Any?>) {
            map.putAll(entries)
            val snapshot = listeners.toList()
            for (key in entries.keys) {
                for (listener in snapshot) {
                    listener.onSharedPreferenceChanged(this, key)
                }
            }
        }

        fun putSilently(entries: Map<String, Any?>) {
            map.putAll(entries)
        }

        override fun getAll(): MutableMap<String, *> = map.toMutableMap()
        override fun getString(key: String?, defValue: String?): String? = map[key] as? String ?: defValue
        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
            map[key] as? MutableSet<String> ?: defValues
        override fun getInt(key: String?, defValue: Int): Int = map[key] as? Int ?: defValue
        override fun getLong(key: String?, defValue: Long): Long = map[key] as? Long ?: defValue
        override fun getFloat(key: String?, defValue: Float): Float = map[key] as? Float ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = map[key] as? Boolean ?: defValue
        override fun contains(key: String?): Boolean = map.containsKey(key)
        override fun edit(): SharedPreferences.Editor = throw UnsupportedOperationException()
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener) {
            listeners += listener
        }
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener) {
            listeners -= listener
        }
    }

    private class FakeRemoteConfigSource(
        override val supported: Boolean = true,
        val prefs: FakeSharedPreferences = FakeSharedPreferences(),
    ) : RemoteConfigSource {
        val files = linkedMapOf<String, String>()
        var readFileCalls = 0

        override fun getPreferences(group: String): SharedPreferences? =
            if (supported && group == RemoteConfigContract.REMOTE_PREFS_GROUP) prefs else null

        override fun listFiles(): Array<String> =
            if (supported) files.keys.toTypedArray() else emptyArray()

        override fun readFileText(name: String, maxBytes: Int): String? {
            readFileCalls++
            return if (supported) files[name] else null
        }
    }

    @Test fun atomicReadWriteRoundTripPersistsEnvelope() {
        val file = File(tempFolder.root, "xblocker/config_cache.json")
        val storage = JvmAtomicFileStorage(file)
        val cache = HostConfigCache(storage, directExecutor)

        val settings = FilterSettings(enabled = false, cloudEnabled = false, customRules = "foo", whitelist = setOf("alice"))
        val env = makeEnvelope("inst-1", 3L, settings = settings, cloud = "bar", syncMode = SyncMode.SILENT)
        assertTrue(cache.saveEnvelopeSync(env))
        assertTrue(file.isFile)

        // Fresh cache instance reads envelope cleanly from disk.
        val recovered = HostConfigCache(JvmAtomicFileStorage(file), directExecutor).readEnvelope()
        assertNotNull(recovered)
        assertEquals("inst-1", recovered!!.instanceId)
        assertEquals(3L, recovered.revision)
        assertEquals(settings, ConfigCodec.decode(recovered.payload.getJSONObject("settings")))
        assertEquals("bar", recovered.payload.getString("cloud"))
        assertEquals(SyncMode.SILENT, SyncMode.fromWire(recovered.payload.opt("syncMode") as? String))
    }

    @Test fun monotonicRevisionProtectionRejectsStaleAndAcceptsNewer() {
        val file = File(tempFolder.root, "config_cache.json")
        val cache = HostConfigCache(JvmAtomicFileStorage(file), directExecutor)

        assertTrue(cache.saveEnvelopeSync(makeEnvelope("inst-A", 5L, cloud = "rev5")))
        // Same revision rejected
        assertFalse(cache.saveEnvelopeSync(makeEnvelope("inst-A", 5L, cloud = "rev5-dup")))
        // Older revision rejected
        assertFalse(cache.saveEnvelopeSync(makeEnvelope("inst-A", 4L, cloud = "rev4-stale")))
        assertEquals("rev5", cache.readEnvelope()!!.payload.getString("cloud"))

        // Newer revision accepted
        assertTrue(cache.saveEnvelopeSync(makeEnvelope("inst-A", 6L, cloud = "rev6")))
        assertEquals(6L, cache.readEnvelope()!!.revision)
        assertEquals("rev6", cache.readEnvelope()!!.payload.getString("cloud"))

        // Fresh instance enforces monotony against disk state too.
        val secondInstance = HostConfigCache(JvmAtomicFileStorage(file), directExecutor)
        assertFalse(secondInstance.saveEnvelopeSync(makeEnvelope("inst-A", 2L, cloud = "rev2-stale")))
        assertEquals(6L, secondInstance.readEnvelope()!!.revision)
    }

    @Test fun instanceIdChangeResetsRevisionAfterAppWipe() {
        val file = File(tempFolder.root, "config_cache.json")
        val cache = HostConfigCache(JvmAtomicFileStorage(file), directExecutor)

        assertTrue(cache.saveEnvelopeSync(makeEnvelope("inst-old", 42L, cloud = "old")))
        // XBlocker data wiped/reinstalled -> new instanceId, revision resets to 1.
        assertTrue(cache.saveEnvelopeSync(makeEnvelope("inst-new", 1L, cloud = "fresh")))

        val recovered = cache.readEnvelope()!!
        assertEquals("inst-new", recovered.instanceId)
        assertEquals(1L, recovered.revision)
        assertEquals("fresh", recovered.payload.getString("cloud"))
    }

    @Test fun legacyFpaMigrationAndUpgradeMonotony() {
        val file = File(tempFolder.root, "config_cache.json")
        val legacySettings = FilterSettings(enabled = true, customRules = "legacy-rule")
        val legacySnapshot = payloadJson(settings = legacySettings, cloud = "legacy-cloud", instanceId = null, revision = null)
        var cleaned = false

        val cache = HostConfigCache(
            storage = JvmAtomicFileStorage(file),
            writeExecutor = directExecutor,
            legacyReader = { legacySnapshot },
            legacyCleaner = { cleaned = true },
        )

        val migrated = cache.readEnvelope()
        assertNotNull(migrated)
        assertTrue(file.isFile)
        assertTrue("Legacy prefs should be cleaned after migration", cleaned)
        assertEquals(HostConfigCache.LEGACY_INSTANCE_ID, migrated!!.instanceId)
        assertEquals(0L, migrated.revision)
        assertEquals(legacySettings, ConfigCodec.decode(migrated.payload.getJSONObject("settings")))

        // Upgrading from legacy to versioned (inst-1, rev=1) is accepted.
        assertTrue(cache.saveEnvelopeSync(makeEnvelope("inst-1", 1L, cloud = "v1")))
        assertEquals("inst-1", cache.readEnvelope()!!.instanceId)

        // Legacy unversioned snapshot can NEVER downgrade a versioned cache.
        val legacyEnv = HostConfigCache.extractEnvelopeFromSnapshot(legacySnapshot)!!
        assertFalse(cache.saveEnvelopeSync(legacyEnv))
        assertEquals("inst-1", cache.readEnvelope()!!.instanceId)
    }

    @Test fun syntheticL3IsNeverPersistedToHostConfigCache() {
        val file = File(tempFolder.root, "config_cache.json")
        val cache = HostConfigCache(JvmAtomicFileStorage(file), directExecutor)
        val synthetic = makeEnvelope("inst-x", 1L, source = HostConfigCache.SOURCE_SYNTHETIC_L3)
        assertFalse(cache.saveEnvelopeSync(synthetic))
        assertFalse(file.exists())

        // Also verify full RemoteConfigLoader L3 fallback never writes cache file.
        val savedMediaFile = File(tempFolder.root, "saved_media_ids.txt")
        var applied: ResolvedConfig? = null
        val loader = RemoteConfigLoader(
            remoteSource = FakeRemoteConfigSource(supported = false),
            hostConfig = cache,
            savedMediaStorage = JvmAtomicFileStorage(savedMediaFile),
            builtInKeywordsProvider = { "builtin-kw-1\nbuiltin-kw-2" },
            isFpaCompat = false,
            ioExecutor = directExecutor,
            onConfigApplied = { applied = it },
        )
        val initial = loader.initialize()
        assertTrue(initial.isSyntheticL3)
        assertNull(initial.version)
        assertEquals("builtin-kw-1\nbuiltin-kw-2", initial.effectiveCloud)
        assertFalse("Synthetic L3 must never write config_cache.json", file.exists())
        assertFalse(loader.hasUserConfig())
        assertEquals(initial, applied)

        // When a real user config rev=1 arrives later, it immediately replaces L3 and persists.
        val userPayload = payloadJson(FilterSettings(enabled = false, customRules = "user"), cloud = "user-cloud", instanceId = "inst-u", revision = 1L)
        assertTrue(loader.applyExternalSnapshot(userPayload, HostConfigCache.SOURCE_PULL_SYNC, persistToCache = true))
        assertTrue(file.isFile)
        val afterUser = applied!!
        assertFalse(afterUser.isSyntheticL3)
        assertFalse(afterUser.settings.enabled)
        assertEquals("user-cloud", afterUser.effectiveCloud)
    }

    @Test fun partialCloudFallbackPreservesAllUserTogglesWithoutPoisoningCache() {
        val file = File(tempFolder.root, "config_cache.json")
        val cache = HostConfigCache(JvmAtomicFileStorage(file), directExecutor)
        val userSettings = FilterSettings(
            enabled = false,
            cloudEnabled = true,
            onlyReplies = false,
            blockPromoted = false,
            blockReposts = true,
            customRules = "my-custom",
            disabledCategories = setOf("赌博", "广告"),
            whitelist = setOf("trusted_user"),
        )
        cache.saveEnvelopeSync(makeEnvelope("inst-p", 2L, settings = userSettings, cloud = "   ", syncMode = SyncMode.SILENT))

        var applied: ResolvedConfig? = null
        val loader = RemoteConfigLoader(
            remoteSource = FakeRemoteConfigSource(supported = false),
            hostConfig = cache,
            savedMediaStorage = JvmAtomicFileStorage(File(tempFolder.root, "saved_media_ids.txt")),
            builtInKeywordsProvider = { "embedded-fallback-kw" },
            isFpaCompat = false,
            ioExecutor = directExecutor,
            onConfigApplied = { applied = it },
        )
        val resolved = loader.initialize()
        assertFalse(resolved.isSyntheticL3)
        assertEquals(userSettings, resolved.settings)
        assertEquals(SyncMode.SILENT, resolved.syncMode)
        assertEquals("embedded-fallback-kw", resolved.effectiveCloud)
        assertEquals(resolved, applied)

        // Cached file keeps original blank user cloud rather than freezing built-in keywords.
        assertEquals("   ", cache.readEnvelope()!!.payload.getString("cloud"))

        // If cloudEnabled == false and cloud == "", built-in fallback must NOT be injected.
        val disabledCloudPayload = payloadJson(
            settings = userSettings.copy(cloudEnabled = false),
            cloud = "",
            instanceId = "inst-p",
            revision = 3L,
        )
        assertTrue(loader.applyExternalSnapshot(disabledCloudPayload, HostConfigCache.SOURCE_PULL_SYNC, persistToCache = true))
        assertEquals("", applied!!.effectiveCloud)
    }

    @Test fun corruptAndTruncatedCacheFilesRecoverCleanly() {
        val file = File(tempFolder.root, "config_cache.json")
        val badContents = listOf(
            "{truncated",
            "not-json-at-all",
            """{"cacheSchema":99,"instanceId":"a","revision":1,"updatedAt":1,"payload":{"settings":{},"cloud":""}}""",
            """{"cacheSchema":1,"instanceId":"a","revision":1,"updatedAt":1,"payload":{"settings":{},"cloud":null}}""",
            """{"cacheSchema":1,"instanceId":"a","revision":1,"updatedAt":1,"source":"synthetic_l3","payload":{"settings":{},"cloud":"x"}}""",
        )
        for (bad in badContents) {
            file.writeText(bad)
            val cache = HostConfigCache(JvmAtomicFileStorage(file), directExecutor)
            assertNull("Expected null for corrupt content: $bad", cache.readEnvelope())
            assertFalse("Corrupt file should be removed: $bad", file.exists())
        }

        // Invalid raw save throws and preserves existing valid cache.
        val cache = HostConfigCache(JvmAtomicFileStorage(file), directExecutor)
        val valid = payloadJson(cloud = "good")
        cache.save(valid)
        for (bad in listOf("{", "{}", """{"settings":{},"cloud":null}""", "x".repeat(1_000_001))) {
            assertTrue(runCatching { cache.save(bad) }.isFailure)
            assertEquals("good", cache.readEnvelope()!!.payload.getString("cloud"))
        }
    }

    @Test fun remoteLoaderSelfHealsDroppedCallbacksAndWipeResetsViaListRemoteFiles() {
        val cacheFile = File(tempFolder.root, "config_cache.json")
        val mediaFile = File(tempFolder.root, "saved_media_ids.txt")
        val remote = FakeRemoteConfigSource(supported = true)

        val env1 = RemoteConfigContract.wrapEnvelope("inst-1", 1L, 1000L, payloadJson(cloud = "r1", instanceId = "inst-1", revision = 1L))
        remote.files["config_1.json"] = env1
        remote.files["saved_media_ids_1.txt"] = "m1\nm2"
        remote.prefs.putSilently(
            mapOf(
                RemoteConfigContract.KEY_INSTANCE_ID to "inst-1",
                RemoteConfigContract.KEY_REVISION to 1L,
                RemoteConfigContract.KEY_CONFIG_FILE to "config_1.json",
                RemoteConfigContract.KEY_PULL_SECRET to "secret-1",
                RemoteConfigContract.KEY_SAVED_MEDIA_REV to 1L,
                RemoteConfigContract.KEY_SAVED_MEDIA_FILE to "saved_media_ids_1.txt",
            ),
        )

        val appliedConfigs = mutableListOf<ResolvedConfig>()
        val mediaUpdates = mutableListOf<String>()
        val deferredTasks = mutableListOf<Runnable>()
        val manualExecutor = Executor { deferredTasks += it }

        val loader = RemoteConfigLoader(
            remoteSource = remote,
            hostConfig = HostConfigCache(JvmAtomicFileStorage(cacheFile), directExecutor),
            savedMediaStorage = JvmAtomicFileStorage(mediaFile),
            builtInKeywordsProvider = { "builtin" },
            isFpaCompat = false,
            ioExecutor = manualExecutor,
            onConfigApplied = { appliedConfigs += it },
            onSavedMediaUpdated = { mediaUpdates += it },
        )

        val initial = loader.initialize()
        assertEquals("r1", initial.effectiveCloud)
        assertEquals(1L, loader.currentConfigRevision())
        assertEquals("secret-1", loader.pullSecret())
        assertEquals("m1\nm2", loader.loadSavedMediaIds())

        // Live RemotePreferences change must NOT execute file I/O synchronously on callback thread!
        val readsBeforeCallback = remote.readFileCalls
        val env2 = RemoteConfigContract.wrapEnvelope("inst-1", 2L, 2000L, payloadJson(cloud = "r2", instanceId = "inst-1", revision = 2L))
        remote.files.remove("config_1.json")
        remote.files["config_2.json"] = env2
        remote.prefs.putAllAndNotify(
            mapOf(
                RemoteConfigContract.KEY_REVISION to 2L,
                RemoteConfigContract.KEY_CONFIG_FILE to "config_2.json",
            ),
        )
        assertEquals("No file I/O on Binder callback thread", readsBeforeCallback, remote.readFileCalls)
        assertTrue(deferredTasks.isNotEmpty())
        while (deferredTasks.isNotEmpty()) deferredTasks.removeAt(0).run()
        assertEquals("r2", appliedConfigs.last().effectiveCloud)
        assertEquals(2L, loader.currentConfigRevision())

        // Simulate dropped oneway callback: remote files updated WITHOUT notifying prefs listener!
        val env3 = RemoteConfigContract.wrapEnvelope("inst-1", 3L, 3000L, payloadJson(cloud = "r3-healed", instanceId = "inst-1", revision = 3L))
        remote.files.remove("config_2.json")
        remote.files["config_3.json"] = env3
        remote.files.remove("saved_media_ids_1.txt")
        remote.files["saved_media_ids_2.txt"] = "m1\nm2\nm3"

        loader.onForegroundResume()
        while (deferredTasks.isNotEmpty()) deferredTasks.removeAt(0).run()
        assertEquals("r3-healed", appliedConfigs.last().effectiveCloud)
        assertEquals(3L, loader.currentConfigRevision())
        assertEquals("m1\nm2\nm3", mediaUpdates.last())
        assertEquals("m1\nm2\nm3", mediaFile.readText())

        // Simulate XBlocker wipe/reinstall with dropped callback: config_3.json replaced by config_1.json with new instanceId AND new pullSecret!
        val envWipe = RemoteConfigContract.wrapEnvelope(
            instanceId = "inst-2",
            revision = 1L,
            updatedAt = 4000L,
            payloadJson = payloadJson(cloud = "after-wipe", instanceId = "inst-2", revision = 1L),
            pullSecret = "secret-2-after-wipe",
        )
        remote.files.remove("config_3.json")
        remote.files["config_1.json"] = envWipe

        loader.onForegroundResume()
        while (deferredTasks.isNotEmpty()) deferredTasks.removeAt(0).run()
        assertEquals("after-wipe", appliedConfigs.last().effectiveCloud)
        assertEquals("inst-2", appliedConfigs.last().version!!.instanceId)
        assertEquals(1L, loader.currentConfigRevision())
        assertEquals("pullSecret must self-heal from config_<rev>.json after wipe/dropped callback", "secret-2-after-wipe", loader.pullSecret())
        // L2 disk cache must NEVER persist pullSecret!
        val diskJson = JSONObject(cacheFile.readText())
        assertFalse("L2 config_cache.json must strip pullSecret", diskJson.has("pullSecret"))

        // Second foreground resume while RemotePreferences is STILL frozen at old inst-1/secret-1
        // must NOT revert cachedPullSecret back to the stale secret!
        val readsBeforeSecondResume = remote.readFileCalls
        loader.onForegroundResume()
        while (deferredTasks.isNotEmpty()) deferredTasks.removeAt(0).run()
        assertEquals("2nd resume must not re-read unchanged config_1.json", readsBeforeSecondResume, remote.readFileCalls)
        assertEquals("2nd resume must keep healed pullSecret instead of reverting to frozen RemotePreferences", "secret-2-after-wipe", loader.pullSecret())
    }

    @Test fun firstRemoteSyncAfterXLaunchSelfHealsEmptyPullSecretAndStripsFromL2Cache() {
        val cacheFile = File(tempFolder.root, "config_cache.json")
        val mediaFile = File(tempFolder.root, "saved_media_ids.txt")
        val remote = FakeRemoteConfigSource(supported = true)
        val deferredTasks = mutableListOf<Runnable>()

        // X launches BEFORE XBlocker ever wrote L0 config -> starts on synthetic L3 with empty pullSecret.
        val loader = RemoteConfigLoader(
            remoteSource = remote,
            hostConfig = HostConfigCache(JvmAtomicFileStorage(cacheFile), directExecutor),
            savedMediaStorage = JvmAtomicFileStorage(mediaFile),
            builtInKeywordsProvider = { "builtin" },
            isFpaCompat = false,
            ioExecutor = Executor { deferredTasks += it },
            onConfigApplied = {},
        )
        assertTrue(loader.initialize().isSyntheticL3)
        assertEquals("", loader.pullSecret())

        // User opens XBlocker -> publishes config_1.json with pullSecret, but oneway prefs callback is dropped.
        remote.files["config_1.json"] = RemoteConfigContract.wrapEnvelope(
            instanceId = "inst-first",
            revision = 1L,
            updatedAt = 5000L,
            payloadJson = payloadJson(cloud = "first-sync", instanceId = "inst-first", revision = 1L),
            pullSecret = "first-sync-secret",
        )

        loader.onForegroundResume()
        while (deferredTasks.isNotEmpty()) deferredTasks.removeAt(0).run()
        assertEquals("first-sync-secret", loader.pullSecret())
        assertTrue(cacheFile.isFile)
        assertFalse(JSONObject(cacheFile.readText()).has("pullSecret"))

        // Explicit HostConfigCache saveEnvelopeSync also strips pullSecret from disk.
        val cache = HostConfigCache(JvmAtomicFileStorage(cacheFile), directExecutor)
        assertTrue(
            cache.saveEnvelopeSync(
                makeEnvelope("inst-first", 2L, cloud = "rev2").copy(pullSecret = "never-write-me"),
            ),
        )
        assertFalse(JSONObject(cacheFile.readText()).has("pullSecret"))
        assertEquals("", cache.readEnvelope()!!.pullSecret)
    }

    @Test fun fpaFirstBootFetchesSnapshotAsynchronouslyWithoutBlockingAttach() {
        val cacheFile = File(tempFolder.root, "config_cache.json")
        val mediaFile = File(tempFolder.root, "saved_media_ids.txt")
        val deferredTasks = mutableListOf<Runnable>()
        val applied = mutableListOf<ResolvedConfig>()
        var providerCalls = 0

        val loader = RemoteConfigLoader(
            remoteSource = FakeRemoteConfigSource(supported = false),
            hostConfig = HostConfigCache(JvmAtomicFileStorage(cacheFile), directExecutor),
            savedMediaStorage = JvmAtomicFileStorage(mediaFile),
            builtInKeywordsProvider = { "builtin-fpa" },
            isFpaCompat = true,
            ioExecutor = Executor { deferredTasks += it },
            onConfigApplied = { applied += it },
        )

        val initial = loader.initialize(fpaFirstBootProvider = {
            providerCalls++
            payloadJson(FilterSettings(enabled = true, customRules = "fpa-remote"), cloud = "fpa-cloud", instanceId = "fpa-1", revision = 1L)
        })

        // Synchronously returns L3 immediately with ZERO synchronous provider IPC!
        assertTrue(initial.isSyntheticL3)
        assertEquals(0, providerCalls)
        assertEquals(1, deferredTasks.size)
        assertFalse("L3 must not be written before async provider returns", cacheFile.exists())

        // Background task fetches snapshot, applies it, and persists to L2.
        deferredTasks.removeAt(0).run()
        assertEquals(1, providerCalls)
        assertFalse(applied.last().isSyntheticL3)
        assertEquals("fpa-cloud", applied.last().effectiveCloud)
        assertTrue(cacheFile.isFile)

        // Subsequent FPA cold boot with L2 cache present must NOT schedule provider IPC at all!
        val secondDeferred = mutableListOf<Runnable>()
        var secondProviderCalls = 0
        val secondLoader = RemoteConfigLoader(
            remoteSource = FakeRemoteConfigSource(supported = false),
            hostConfig = HostConfigCache(JvmAtomicFileStorage(cacheFile), directExecutor),
            savedMediaStorage = JvmAtomicFileStorage(mediaFile),
            builtInKeywordsProvider = { "builtin-fpa" },
            isFpaCompat = true,
            ioExecutor = Executor { secondDeferred += it },
            onConfigApplied = {},
        )
        val recovered = secondLoader.initialize(fpaFirstBootProvider = {
            secondProviderCalls++
            error("Must not wake provider when L2 cache exists")
        })
        assertFalse(recovered.isSyntheticL3)
        assertEquals("fpa-cloud", recovered.effectiveCloud)
        assertEquals(0, secondProviderCalls)
        assertTrue(secondDeferred.isEmpty())
    }

    @Test fun embeddedModuleReadsKeywordsByPriorityAndSkipsCorruptZips() {
        val missing = File(tempFolder.root, "missing.apk").absolutePath
        val corrupt = File(tempFolder.root, "corrupt.apk").apply { writeText("not-a-zip") }.absolutePath
        val primary = File(tempFolder.root, "primary.apk").also { file ->
            ZipOutputStream(file.outputStream()).use { zip ->
                zip.putNextEntry(ZipEntry("assets/keywords.txt"))
                zip.write("primary-kw\n中文规则".toByteArray(Charsets.UTF_8))
                zip.closeEntry()
            }
        }.absolutePath
        val secondary = File(tempFolder.root, "secondary.apk").also { file ->
            ZipOutputStream(file.outputStream()).use { zip ->
                zip.putNextEntry(ZipEntry("assets/keywords.txt"))
                zip.write("secondary-kw".toByteArray(Charsets.UTF_8))
                zip.closeEntry()
            }
        }.absolutePath

        assertEquals(
            "primary-kw\n中文规则",
            EmbeddedModule.readKeywordsFromPaths(listOf(missing, corrupt, primary, secondary)),
        )
        assertNull(EmbeddedModule.readKeywordsFromPaths(listOf(missing, corrupt)))
    }
}
