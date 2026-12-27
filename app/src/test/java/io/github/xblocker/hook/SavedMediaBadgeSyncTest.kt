package io.github.xblocker.hook

import android.content.SharedPreferences
import io.github.xblocker.core.ConfigCodec
import io.github.xblocker.core.FilterSettings
import io.github.xblocker.data.RemoteConfigContract
import io.github.xblocker.data.SyncMode
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.Executor

class SavedMediaBadgeSyncTest {
    @get:Rule val tempFolder = TemporaryFolder()

    private val directExecutor = Executor { it.run() }

    private class FakeSharedPreferences : SharedPreferences {
        private val map = linkedMapOf<String, Any?>()
        private val listeners = mutableListOf<SharedPreferences.OnSharedPreferenceChangeListener>()

        fun putSilently(entries: Map<String, Any?>) {
            map.putAll(entries)
        }

        fun putAllAndNotify(entries: Map<String, Any?>) {
            map.putAll(entries)
            val snapshot = listeners.toList()
            for (key in entries.keys) {
                for (listener in snapshot) {
                    listener.onSharedPreferenceChanged(this, key)
                }
            }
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

        override fun getPreferences(group: String): SharedPreferences? =
            if (supported && group == RemoteConfigContract.REMOTE_PREFS_GROUP) prefs else null

        override fun listFiles(): Array<String> =
            if (supported) files.keys.toTypedArray() else emptyArray()

        override fun readFileText(name: String, maxBytes: Int): String? =
            if (supported) files[name] else null
    }

    private class FailingWriteStorage(override val baseFile: File) : AtomicFileStorage {
        override fun exists(): Boolean = false
        override fun readUtf8(maxBytes: Int): String? = null
        override fun writeUtf8(content: String) = throw java.io.IOException("Simulated local disk failure")
        override fun delete() {}
    }

    private fun configEnvelope(rev: Long = 1L): String {
        val payload = JSONObject()
            .put("settings", ConfigCodec.encode(FilterSettings()))
            .put("cloud", "kw")
            .put("syncMode", SyncMode.ON_OPEN.wireValue)
            .put("instanceId", "inst-1")
            .put("revision", rev)
            .toString()
        return RemoteConfigContract.wrapEnvelope("inst-1", rev, 1000L + rev, payload)
    }

    @Test fun foregroundHealBeforeBadgeOverlayInstallStillDeliversIdsEvenIfLocalCacheWriteFails() {
        val remote = FakeRemoteConfigSource(supported = true)
        remote.files["config_1.json"] = configEnvelope(1L)
        remote.files["saved_media_ids_1.txt"] = "2125118892393779200\n2123704339051290625"
        remote.prefs.putSilently(
            mapOf(
                RemoteConfigContract.KEY_CONFIG_FILE to "config_1.json",
                RemoteConfigContract.KEY_REVISION to 1L,
                RemoteConfigContract.KEY_INSTANCE_ID to "inst-1",
                RemoteConfigContract.KEY_SAVED_MEDIA_REV to 1L,
                RemoteConfigContract.KEY_SAVED_MEDIA_FILE to "saved_media_ids_1.txt",
            ),
        )

        var overlayInstalled = false
        var badgeIndex: SavedMediaIndex? = null
        val loader = RemoteConfigLoader(
            remoteSource = remote,
            hostConfig = HostConfigCache(JvmAtomicFileStorage(File(tempFolder.root, "config_cache.json")), directExecutor),
            savedMediaStorage = FailingWriteStorage(File(tempFolder.root, "saved_media_ids.txt")),
            builtInKeywordsProvider = { "builtin" },
            isFpaCompat = false,
            ioExecutor = directExecutor,
            onConfigApplied = {},
            onSavedMediaUpdated = { raw ->
                // Simulate MediaDownloadHook still scanning (savedBadge == null).
                if (overlayInstalled) badgeIndex?.applyRawIds(raw)
            },
        )

        loader.initialize()
        // X Activity resumes BEFORE XBlocker-media-scan finishes installing SavedMediaBadgeOverlay.
        loader.onForegroundResume()
        assertEquals("2125118892393779200\n2123704339051290625", loader.cachedSavedMediaIds())

        // Later, SavedMediaBadgeOverlay installs and calls loadSavedMediaIds(forceRemote = false).
        var revisions = 0
        val index = SavedMediaIndex(
            executor = directExecutor,
            localCacheWriter = {},
            onChanged = { revisions++ },
        )
        badgeIndex = index
        overlayInstalled = true
        index.refresh(provider = { loader.loadSavedMediaIds(forceRemote = false) }, persistToLocal = false)

        assertTrue(index.contains("2125118892393779200"))
        assertTrue(index.contains("2123704339051290625"))
        assertEquals(2, index.size())
        assertEquals(1, revisions)
    }

    @Test fun liveUpdateDuringMediaScanIsPreservedForPostInstallReplayAndMirroredToLocalCache() {
        val mediaCacheFile = File(tempFolder.root, "saved_media_ids.txt")
        val remote = FakeRemoteConfigSource(supported = true)
        remote.files["config_1.json"] = configEnvelope(1L)
        remote.files["saved_media_ids_1.txt"] = "100"
        remote.prefs.putSilently(
            mapOf(
                RemoteConfigContract.KEY_CONFIG_FILE to "config_1.json",
                RemoteConfigContract.KEY_REVISION to 1L,
                RemoteConfigContract.KEY_INSTANCE_ID to "inst-1",
                RemoteConfigContract.KEY_SAVED_MEDIA_REV to 1L,
                RemoteConfigContract.KEY_SAVED_MEDIA_FILE to "saved_media_ids_1.txt",
            ),
        )

        var attachedBadge: SavedMediaIndex? = null
        val loader = RemoteConfigLoader(
            remoteSource = remote,
            hostConfig = HostConfigCache(JvmAtomicFileStorage(File(tempFolder.root, "config_cache.json")), directExecutor),
            savedMediaStorage = JvmAtomicFileStorage(mediaCacheFile),
            builtInKeywordsProvider = { "builtin" },
            isFpaCompat = false,
            ioExecutor = directExecutor,
            onConfigApplied = {},
            onSavedMediaUpdated = { raw -> attachedBadge?.applyRawIds(raw) },
        )
        loader.initialize()

        // Badge overlay loads rev 1 during install(), before MediaDownloadHook assigns savedBadge.
        val index = SavedMediaIndex(executor = directExecutor, localCacheWriter = { loader.saveLocalSavedMediaIdsAsync(it) })
        index.refresh(provider = { loader.loadSavedMediaIds(forceRemote = false) }, persistToLocal = false)
        assertEquals(setOf("100"), index.snapshot())
        assertEquals("100", mediaCacheFile.readText())

        // Rev 2 arrives via RemotePreferences while attachedBadge is still null (dropped callback).
        remote.files.remove("saved_media_ids_1.txt")
        remote.files["saved_media_ids_2.txt"] = "100\n200"
        remote.prefs.putAllAndNotify(
            mapOf(
                RemoteConfigContract.KEY_SAVED_MEDIA_REV to 2L,
                RemoteConfigContract.KEY_SAVED_MEDIA_FILE to "saved_media_ids_2.txt",
            ),
        )
        assertEquals("100\n200", mediaCacheFile.readText())

        // MediaDownloadHook finishes install() and XHook replays cachedSavedMediaIds().
        attachedBadge = index
        loader.cachedSavedMediaIds()?.let { attachedBadge.applyRawIds(it) }
        assertEquals(setOf("100", "200"), index.snapshot())
    }

    @Test fun initialLoadHealsStaleRemotePreferencesPointerAfterWipe() {
        val mediaCacheFile = File(tempFolder.root, "saved_media_ids.txt")
        val remote = FakeRemoteConfigSource(supported = true)
        remote.files["config_1.json"] = configEnvelope(1L)
        // Stale pointer says rev=10, but only rev=1 exists after XBlocker wipe/reinstall.
        remote.files["saved_media_ids_1.txt"] = "7001\n7002"
        remote.prefs.putSilently(
            mapOf(
                RemoteConfigContract.KEY_CONFIG_FILE to "config_1.json",
                RemoteConfigContract.KEY_SAVED_MEDIA_REV to 10L,
                RemoteConfigContract.KEY_SAVED_MEDIA_FILE to "saved_media_ids_10.txt",
            ),
        )

        val loader = RemoteConfigLoader(
            remoteSource = remote,
            hostConfig = HostConfigCache(JvmAtomicFileStorage(File(tempFolder.root, "config_cache.json")), directExecutor),
            savedMediaStorage = JvmAtomicFileStorage(mediaCacheFile),
            builtInKeywordsProvider = { "builtin" },
            isFpaCompat = false,
            ioExecutor = directExecutor,
            onConfigApplied = {},
        )
        loader.initialize()

        val loaded = loader.loadSavedMediaIds(forceRemote = false)
        assertEquals("7001\n7002", loaded)
        assertEquals("7001\n7002", mediaCacheFile.readText())
    }

    @Test fun concurrentRefreshCoalescesInsteadOfDroppingPostDownloadRefresh() {
        val queue = ArrayDeque<Runnable>()
        val manualExecutor = Executor { queue.addLast(it) }
        val persisted = mutableListOf<String>()

        val index = SavedMediaIndex(
            executor = manualExecutor,
            localCacheWriter = { persisted += it },
        )

        // Queue initial startup refresh (not yet executed).
        index.refresh(provider = { "100" }, persistToLocal = false)
        // Before startup refresh finishes, user download triggers post-download refresh.
        index.refresh(provider = { "100\n200" }, persistToLocal = true)

        while (queue.isNotEmpty()) queue.removeFirst().run()

        assertEquals(setOf("100", "200"), index.snapshot())
        assertEquals(listOf("100\n200"), persisted)
    }

    @Test fun markSavedPersistsImmediatelyAndSurvivesStaleSyncWithinGraceWindow() {
        var nowMs = 10_000L
        val persisted = mutableListOf<String>()
        var revisions = 0
        val index = SavedMediaIndex(
            executor = directExecutor,
            localCacheWriter = { persisted += it },
            onChanged = { revisions++ },
            clockMs = { nowMs },
        )

        index.applyRawIds("100\n200")
        assertEquals(1, revisions)

        index.markSaved("300")
        assertTrue(index.contains("300"))
        assertEquals(2, revisions)
        assertEquals("100\n200\n300", persisted.last())

        // Stale remote sync within 15s grace window must keep locally saved 300.
        nowMs += 5_000L
        index.applyRawIds("100\n200")
        assertEquals(setOf("100", "200", "300"), index.snapshot())

        // After 15s grace window expires, deletion from remote sync clears 300.
        nowMs += 20_000L
        index.applyRawIds("100\n200")
        assertEquals(setOf("100", "200"), index.snapshot())
        assertEquals(3, revisions)
    }
}
