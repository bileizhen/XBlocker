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

    @Test fun profileVideoRowHookWrapsThumbnailModifierClearsChangedBitsAndSurvivesIndependentRecomposition() {
        val drawCalls = mutableListOf<Any>()
        val hookedBefore = linkedMapOf<java.lang.reflect.Executable, (BeforeCall) -> Unit>()
        val hookedBeforeAfter = linkedMapOf<java.lang.reflect.Executable, Pair<(BeforeCall) -> Any?, (AfterCall, Any?) -> Unit>>()

        val fakeBridge = object : HookBridge {
            override val isModernApi = true
            override val apiVersion = 102
            override val supportsRemoteConfig = true
            override val moduleApkPath: String? = null
            override fun hookBefore(target: java.lang.reflect.Executable, onBefore: (BeforeCall) -> Unit) {
                hookedBefore[target] = onBefore
            }
            override fun hookAfter(target: java.lang.reflect.Executable, includeThrowable: Boolean, onAfter: (AfterCall) -> Unit) {}
            override fun hookBeforeAfter(
                target: java.lang.reflect.Executable,
                onBefore: (BeforeCall) -> Any?,
                onAfter: (AfterCall, Any?) -> Unit,
            ) {
                hookedBeforeAfter[target] = onBefore to onAfter
            }
            override fun log(priority: Int, tag: String, message: String) {}
        }

        val fakeSchema = MediaModelSchema(
            models = listOf(
                MediaModelClass(
                    FakeVideoModel::class.java.name,
                    "video",
                    "MediaContentVideo(",
                    FakeVideoModel::class.java.declaredFields
                        .filterNot { java.lang.reflect.Modifier.isStatic(it.modifiers) }
                        .map { MediaModelField(FakeVideoModel::class.java.name, it.name, it.type.name) },
                ),
            ),
            variants = emptyList(),
        )
        val rowMethod = FakeProfileVideoComposables::class.java.getDeclaredMethod(
            "renderRow",
            Any::class.java,
            Any::class.java,
            Function0::class.java,
            androidx.compose.ui.Modifier::class.java,
            androidx.compose.runtime.Composer::class.java,
            Int::class.javaPrimitiveType,
        )
        val thumbMethod = FakeProfileVideoComposables::class.java.getDeclaredMethod(
            "renderThumb",
            String::class.java,
            String::class.java,
            Any::class.java,
            androidx.compose.ui.Modifier::class.java,
            androidx.compose.runtime.Composer::class.java,
            Int::class.javaPrimitiveType,
        )
        val drawWithContentMethod = FakeComposeDrawHooks::class.java.getDeclaredMethod(
            "drawWithContent",
            androidx.compose.ui.Modifier::class.java,
            Function1::class.java,
        )
        val drawContentMethod = FakeDrawScope::class.java.getDeclaredMethod("drawContent")

        fun descOf(m: java.lang.reflect.Method): String {
            fun jvm(c: Class<*>): String = when (c) {
                Void.TYPE -> "V"
                Int::class.javaPrimitiveType -> "I"
                else -> "L${c.name.replace('.', '/')};"
            }
            return "${jvm(m.declaringClass)}->${m.name}(${m.parameterTypes.joinToString("") { jvm(it) }})${jvm(m.returnType)}"
        }

        val targets = MediaMenuTargets(
            models = fakeSchema,
            videoMenus = emptyList(),
            photoSheet = null,
            photoPopup = null,
            sheetRender = null,
            itemConstructor = null,
            itemIdField = null,
            toImmutable = null,
            iconConstructor = null,
            popupRow = null,
            photoDownloadEnum = null,
            profileVideoRowRenderer = descOf(rowMethod),
            profileVideoThumbnailRenderer = descOf(thumbMethod),
            drawWithContent = descOf(drawWithContentMethod),
            drawContent = descOf(drawContentMethod),
        )

        FakeComposeDrawHooks.capturedProxies.clear()
        val overlay = SavedMediaBadgeOverlay(
            bridge = fakeBridge,
            context = FakeContextStub.newContext(),
            app = FakeContextStub.newApp(),
            loader = SavedMediaBadgeSyncTest::class.java.classLoader!!,
            targets = targets,
            main = FakeContextStub.newHandler(),
            function1 = Function1::class.java,
            unit = Unit,
            chinese = { true },
            savedMediaIdsProvider = { "2135276735294062592" },
        )

        assertTrue("Expected overlay.install() to hook profile video row composables", overlay.install())
        val (rowBefore, rowAfter) = hookedBeforeAfter[rowMethod]!!
        val thumbBefore = hookedBefore[thumbMethod]!!

        val author = com.x.media.FakeUser("1534960200116908032", "kotomi0km", "空明kotomi")
        val videoModel = FakeVideoModel("2135276735294062592")
        val presenter = com.x.media.FakeProfileVideoRowPresenter(
            depA = Any(),
            contextualPost = com.x.media.FakeContextualPost(
                com.x.media.FakeCanonicalPost("2135276735294062592", listOf(videoModel), author),
            ),
            depB = Any(),
        )
        val thumbUrl = "https://pbs.twimg.com/media/CustomPosterNoId.jpg"
        val rowData = com.x.media.FakeVideoRowData(
            postId = com.x.media.FakePostIdentifier("2135276735294062592"),
            text = "video",
            mediaEntities = emptyList(),
            thumbnailUrl = thumbUrl,
        )
        val onClick = com.x.media.FakeOnClickCapture(presenter)
        val baseModifier = FakeModifier("width(168dp)")

        // 1. Simulate row composition -> thumbnail composition with Compose static changed bits 0x0C00 for modifier (param 3).
        val rowArgs = arrayOf<Any?>(rowData, null, onClick, baseModifier, null, 0)
        val state = rowBefore(ArrayBeforeCall(rowArgs))
        val thumbArgs = arrayOf<Any?>(thumbUrl, "0:14", null, baseModifier, null, 0x0C00)
        thumbBefore(ArrayBeforeCall(thumbArgs))
        rowAfter(ArrayAfterCall(rowArgs), state)

        assertNotSame("Thumbnail modifier must be wrapped with drawWithContent", baseModifier, thumbArgs[3])
        assertEquals("Compose changed bits for modifier (param 3, shift 10) must be cleared", 0x0000, thumbArgs[5])
        assertEquals(1, FakeComposeDrawHooks.capturedProxies.size)
        val firstProxy = FakeComposeDrawHooks.capturedProxies.last()
        assertEquals("XBlocker saved badge (2135276735294062592)", firstProxy.toString())

        // 2. Simulate independent thumbnail recomposition WITHOUT rowBefore running — must reuse cached thumbnailUrl -> mediaId!
        val recomposeThumbArgs = arrayOf<Any?>(thumbUrl, "0:14", null, baseModifier, null, 0x0C00)
        thumbBefore(ArrayBeforeCall(recomposeThumbArgs))
        assertNotSame(baseModifier, recomposeThumbArgs[3])
        assertEquals(0x0000, recomposeThumbArgs[5])
        assertSame("Independent recomposition must reuse exact cached draw proxy", firstProxy, FakeComposeDrawHooks.capturedProxies.last())

        // 3. Simulate exception inside row — rowAfter must clear ThreadLocal so a subsequent unmapped thumb does not inherit stale ID.
        val failState = rowBefore(ArrayBeforeCall(rowArgs))
        rowAfter(ArrayAfterCall(rowArgs, RuntimeException("boom")), failState)
        val unmappedArgs = arrayOf<Any?>("https://pbs.twimg.com/tweet_video_thumb/Unknown.jpg", "0:05", null, baseModifier, null, 0x0C00)
        thumbBefore(ArrayBeforeCall(unmappedArgs))
        assertSame("Unmapped thumbnail after cleaned ThreadLocal must not inherit previous video ID", baseModifier, unmappedArgs[3])
        assertTrue(drawCalls.isEmpty())
    }

    private class FakeVideoModel(private val id: String) {
        override fun toString() = "MediaContentVideo(mediaId=$id)"
    }

    private class FakeModifier(val label: String) : androidx.compose.ui.Modifier {
        override fun <R> foldIn(initial: R, operation: (R, androidx.compose.ui.Modifier.Element) -> R): R = initial
        override fun <R> foldOut(initial: R, operation: (androidx.compose.ui.Modifier.Element, R) -> R): R = initial
        override fun any(predicate: (androidx.compose.ui.Modifier.Element) -> Boolean): Boolean = false
        override fun all(predicate: (androidx.compose.ui.Modifier.Element) -> Boolean): Boolean = true
    }

    private object FakeProfileVideoComposables {
        @JvmStatic
        fun renderRow(
            data: Any?,
            sensitiveLabel: Any?,
            onClick: () -> Unit,
            modifier: androidx.compose.ui.Modifier,
            composer: androidx.compose.runtime.Composer?,
            changed: Int,
        ) {}

        @JvmStatic
        fun renderThumb(
            thumbnailUrl: String?,
            durationString: String?,
            sensitiveLabel: Any?,
            modifier: androidx.compose.ui.Modifier,
            composer: androidx.compose.runtime.Composer?,
            changed: Int,
        ) {}
    }

    private object FakeComposeDrawHooks {
        val capturedProxies = mutableListOf<Any>()

        @JvmStatic
        fun drawWithContent(
            modifier: androidx.compose.ui.Modifier,
            onDraw: (Any?) -> Unit,
        ): androidx.compose.ui.Modifier {
            capturedProxies += onDraw
            return FakeModifier("wrapped:${onDraw}")
        }
    }

    private class FakeDrawScope {
        fun drawContent() {}
    }

    private class ArrayBeforeCall(private val values: Array<Any?>) : BeforeCall {
        override val thisObject: Any? = null
        override val argCount: Int get() = values.size
        override fun arg(index: Int): Any? = values[index]
        override fun setArg(index: Int, value: Any?) { values[index] = value }
        override fun returnEarly(value: Any?) {}
    }

    private class ArrayAfterCall(
        private val values: Array<Any?>,
        override val throwable: Throwable? = null,
    ) : AfterCall {
        override val thisObject: Any? = null
        override val argCount: Int get() = values.size
        override fun arg(index: Int): Any? = values[index]
        override fun copyArgs(): Array<Any?> = values.copyOf()
        override val result: Any? = null
        override fun setResult(value: Any?) {}
    }

    private object FakeContextStub {
        private val unsafeClass = Class.forName("sun.misc.Unsafe")
        private val unsafe = unsafeClass.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null)
        private val allocate = unsafeClass.getMethod("allocateInstance", Class::class.java)
        fun newContext(): android.content.Context = newApp()
        fun newApp(): android.app.Application = allocate.invoke(unsafe, android.app.Application::class.java) as android.app.Application
        fun newHandler(): android.os.Handler = allocate.invoke(unsafe, android.os.Handler::class.java) as android.os.Handler
    }
}
