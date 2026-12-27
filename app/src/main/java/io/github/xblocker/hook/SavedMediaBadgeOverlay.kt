package io.github.xblocker.hook

import android.app.Application
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.os.Handler
import android.os.SystemClock
import io.github.xblocker.BuildConfig
import io.github.xblocker.data.RemoteConfigContract
import org.luckypray.dexkit.wrap.DexField
import org.luckypray.dexkit.wrap.DexMethod
import java.lang.reflect.Field
import java.lang.reflect.InvocationHandler
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.lang.reflect.Proxy
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Pure-JVM testable saved-media ID index backing [SavedMediaBadgeOverlay].
 * Handles coalesced asynchronous refreshes, immediate in-process `markSaved`, grace-window
 * preservation against stale snapshots, and deterministic capping for local cache writes.
 */
internal class SavedMediaIndex(
    private val executor: Executor,
    private val localCacheWriter: (String) -> Unit,
    private val onChanged: (Int) -> Unit = {},
    private val onError: (Throwable) -> Unit = {},
    private val clockMs: () -> Long = ::safeElapsedRealtimeMs,
) {
    private data class RefreshRequest(val provider: () -> String?, val persistToLocal: Boolean)

    private val savedIds = ConcurrentHashMap.newKeySet<String>()
    private val recentLocalSaves = ConcurrentHashMap<String, Long>()
    private val refreshing = AtomicBoolean(false)
    private val pendingRefresh = AtomicReference<RefreshRequest?>(null)

    fun contains(mediaId: String): Boolean = savedIds.contains(mediaId)

    fun size(): Int = savedIds.size

    fun snapshot(): Set<String> = savedIds.toSet()

    fun markSaved(mediaId: String) {
        if (mediaId.isEmpty()) return
        recentLocalSaves[mediaId] = clockMs()
        if (savedIds.add(mediaId)) {
            onChanged(savedIds.size)
        }
        executor.execute {
            runCatching {
                val sorted = savedIds.asSequence()
                    .filter { it.isNotEmpty() }
                    .sortedWith(ID_ORDER)
                    .toList()
                val capped = if (sorted.size > RemoteConfigContract.MAX_SAVED_MEDIA_IDS) {
                    val tail = sorted.takeLast(RemoteConfigContract.MAX_SAVED_MEDIA_IDS).toMutableList()
                    if (mediaId !in tail) {
                        tail[0] = mediaId
                    }
                    tail
                } else {
                    sorted
                }
                localCacheWriter(capped.joinToString("\n"))
            }.onFailure(onError)
        }
    }

    fun applyRawIds(raw: String) {
        executor.execute {
            runCatching { applyParsedIds(raw) }.onFailure(onError)
        }
    }

    fun refresh(provider: () -> String?, persistToLocal: Boolean) {
        val next = RefreshRequest(provider, persistToLocal)
        pendingRefresh.updateAndGet { existing ->
            if (existing == null) next
            else RefreshRequest(next.provider, existing.persistToLocal || next.persistToLocal)
        }
        drainRefresh()
    }

    private fun drainRefresh() {
        if (!refreshing.compareAndSet(false, true)) return
        executor.execute {
            try {
                while (true) {
                    val req = pendingRefresh.getAndSet(null) ?: break
                    val raw = req.provider() ?: continue
                    applyParsedIds(raw)
                    if (req.persistToLocal) {
                        runCatching { localCacheWriter(raw) }.onFailure(onError)
                    }
                }
            } catch (e: Throwable) {
                onError(e)
            } finally {
                refreshing.set(false)
                if (pendingRefresh.get() != null) {
                    drainRefresh()
                }
            }
        }
    }

    internal fun applyParsedIds(raw: String) {
        val fresh = HashSet<String>()
        if (raw.isNotEmpty()) {
            var start = 0
            while (start < raw.length) {
                val end = raw.indexOf('\n', start).let { if (it < 0) raw.length else it }
                if (end > start) fresh += raw.substring(start, end).trim()
                start = end + 1
            }
            fresh.remove("")
        }
        // Preserve very recent in-process saves while disk/remote sync catches up.
        val cutoff = clockMs() - LOCAL_SAVE_GRACE_MS
        val iter = recentLocalSaves.entries.iterator()
        while (iter.hasNext()) {
            val entry = iter.next()
            if (entry.value < cutoff) iter.remove() else fresh += entry.key
        }
        val changed = savedIds.size != fresh.size || !savedIds.containsAll(fresh)
        if (changed) {
            savedIds.retainAll(fresh)
            savedIds.addAll(fresh)
            // Re-apply any markSaved() call that raced right before retainAll(fresh).
            for ((id, ts) in recentLocalSaves) {
                if (ts >= cutoff) savedIds.add(id)
            }
            onChanged(savedIds.size)
        }
    }

    private companion object {
        const val LOCAL_SAVE_GRACE_MS = 15_000L
        val ID_ORDER = compareBy<String>({ it.length }, { it })
    }
}

private fun safeElapsedRealtimeMs(): Long =
    runCatching { SystemClock.elapsedRealtime() }.getOrElse { System.nanoTime() / 1_000_000L }

/**
 * Draws a native-looking bottom-right "Saved" indicator on feed/profile/quote media cards for
 * media already stored in DCIM/X/ (or legacy Download/X/).
 *
 * Uses Compose's Modifier.drawWithContent (draw-phase only, zero slot-table mutations) plus a
 * host SnapshotMutableIntState revision counter so badges appear/disappear immediately after
 * downloads or deletions without forcing recomposition or scrolling.
 *
 * Zero-background design:
 * - Startup & foreground updates read ONLY from L0 remote file (`saved_media_ids_<rev>.txt`)
 *   and X-local atomic cache (`noBackupFilesDir/xblocker/saved_media_ids.txt`) — ZERO periodic,
 *   resume, or scroll `ModuleProvider` polling!
 * - `markSaved(mediaId)` updates both in-memory set and X-local cache immediately.
 * - `scheduleRefresh(delayMs)` runs ONLY after explicit user-initiated media downloads.
 */
internal class SavedMediaBadgeOverlay(
    private val bridge: HookBridge,
    private val context: Context,
    @Suppress("unused") private val app: Application,
    private val loader: ClassLoader,
    private val targets: MediaMenuTargets,
    private val main: Handler,
    private val function1: Class<*>,
    private val unit: Any,
    private val chinese: () -> Boolean,
    private val savedMediaIdsProvider: () -> String? = { null },
    private val postDownloadIdsProvider: () -> String? = savedMediaIdsProvider,
    private val localCacheWriter: (String) -> Unit = {},
) {
    private val syncExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "XBlocker-saved-index").apply { isDaemon = true }
    }
    private val index = SavedMediaIndex(
        executor = syncExecutor,
        localCacheWriter = localCacheWriter,
        onChanged = { count ->
            bumpRevision()
            if (BuildConfig.DEBUG) {
                bridge.log("XBlocker.Media: saved badge index synced count=$count")
            }
        },
        onError = ::logOnce,
    )
    private val drawProxies = ConcurrentHashMap<String, Any>()
    private val videoRowMediaIdCache = Collections.synchronizedMap(WeakHashMap<Any, String>())
    private val videoRowThumbMediaIds = ConcurrentHashMap<String, String>()
    private val activeVideoRowMediaIds = ThreadLocal<ArrayDeque<String?>>()
    private val revisionCounter = AtomicInteger(0)
    @Volatile private var loggedError = false

    // Compose snapshot state read inside drawWithContent so draw phase auto-invalidates on update.
    private var revisionState: Any? = null
    private var revisionGet: Method? = null
    private var revisionSet: Method? = null

    // Cached reflection fields for extracting android.graphics.Canvas & Size from LayoutNodeDrawScope.
    @Volatile private var scopeFieldsResolved = false
    private var canvasDrawScopeField: Field? = null
    private var drawParamsField: Field? = null
    private var sizeField: Field? = null
    private var composeCanvasField: Field? = null
    private val androidCanvasFields = ConcurrentHashMap<Class<*>, Field>()

    // Reusable UI-thread drawing primitives (Compose draw phase always runs on UI thread).
    private val density by lazy { context.resources.displayMetrics.density.coerceIn(1f, 6f) }
    private val pillRect = RectF()
    private val checkPath = Path()
    private val pillFillPaint by lazy {
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.argb(192, 16, 20, 24)
        }
    }
    private val pillStrokePaint by lazy {
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            color = Color.argb(76, 255, 255, 255)
            strokeWidth = 0.8f * density
        }
    }
    private val checkBgPaint by lazy {
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.rgb(34, 197, 94)
        }
    }
    private val checkStrokePaint by lazy {
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            color = Color.WHITE
            strokeWidth = 1.75f * density
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
    }
    private val textPaint by lazy {
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = 10.5f * density
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        }
    }

    private lateinit var drawWithContentMethod: Method
    private lateinit var drawContentMethod: Method

    fun install(): Boolean {
        val drawWithContentDesc = targets.drawWithContent ?: return false
        val drawContentDesc = targets.drawContent ?: return false

        drawWithContentMethod = runCatching { DexMethod(drawWithContentDesc).getMethodInstance(loader) }.getOrNull() ?: return false
        drawContentMethod = runCatching { DexMethod(drawContentDesc).getMethodInstance(loader) }.getOrNull() ?: return false

        val emptyModifier = targets.profile?.emptyModifier?.let { desc ->
            runCatching { DexField(desc).getFieldInstance(loader).apply { isAccessible = true }.get(null) }.getOrNull()
        }

        targets.mutableIntStateCtor?.let { ctorDesc ->
            runCatching {
                val state = DexMethod(ctorDesc).getConstructorInstance(loader).newInstance(0)
                val getter = state.javaClass.getMethod("getValue")
                val setter = state.javaClass.getMethod("setValue", Any::class.java)
                revisionState = state
                revisionGet = getter
                revisionSet = setter
            }
        }

        var installedAny = false

        val rendererDesc = targets.mediaCardRenderer
        val renderer = rendererDesc?.let { runCatching { DexMethod(it).getMethodInstance(loader) }.getOrNull() }
        if (renderer != null) {
            val modifierIndex = renderer.parameterTypes.indexOfFirst { it.name == "androidx.compose.ui.Modifier" }
            val composerIndex = renderer.parameterTypes.indexOfFirst { it.name == "androidx.compose.runtime.Composer" }
            if (modifierIndex >= 0 && composerIndex >= 0) {
                bridge.hookBefore(renderer) { p ->
                    runCatching {
                        val mediaObj = p.argOrNull(0) ?: return@runCatching
                        val mediaId = HostMediaSelection.mediaIdOf(mediaObj, targets.models) ?: return@runCatching
                        val isVideo = HostMediaSelection.isVideoModel(mediaObj, targets.models)
                        wrapModifierArg(p, modifierIndex, composerIndex, emptyModifier, mediaId, reserveMuteSpace = isVideo)
                    }.onFailure(::logOnce)
                }
                installedAny = true
                if (BuildConfig.DEBUG) {
                    bridge.log("XBlocker.Media: saved badge overlay hooked $rendererDesc")
                }
            }
        }

        val videoRowDesc = targets.profileVideoRowRenderer
        val videoThumbDesc = targets.profileVideoThumbnailRenderer
        val videoRowMethod = videoRowDesc?.let { runCatching { DexMethod(it).getMethodInstance(loader) }.getOrNull() }
        val videoThumbMethod = videoThumbDesc?.let { runCatching { DexMethod(it).getMethodInstance(loader) }.getOrNull() }
        if (videoRowMethod != null && videoThumbMethod != null) {
            val thumbModifierIndex = videoThumbMethod.parameterTypes.indexOfFirst { it.name == "androidx.compose.ui.Modifier" }
            val thumbComposerIndex = videoThumbMethod.parameterTypes.indexOfFirst { it.name == "androidx.compose.runtime.Composer" }
            if (thumbModifierIndex >= 0 && thumbComposerIndex >= 0) {
                val rowDataIndex = videoRowMethod.parameterTypes.indexOfFirst {
                    !it.isPrimitive &&
                        it.name != "kotlin.jvm.functions.Function0" &&
                        !it.name.startsWith("androidx.compose.") &&
                        !it.name.startsWith("com.x.models.text.")
                }.takeIf { it >= 0 } ?: 0
                val onClickIndex = videoRowMethod.parameterTypes.indexOfFirst { it.name == "kotlin.jvm.functions.Function0" }
                bridge.hookBeforeAfter(
                    videoRowMethod,
                    onBefore = { p ->
                        val mediaId = runCatching {
                            val rowData = p.argOrNull(rowDataIndex)
                            val onClick = if (onClickIndex >= 0) p.argOrNull(onClickIndex) else null
                            resolveVideoRowMediaId(rowData, onClick)
                        }.onFailure(::logOnce).getOrNull()
                        val stack = activeVideoRowMediaIds.get()
                            ?: ArrayDeque<String?>().also(activeVideoRowMediaIds::set)
                        stack.addLast(mediaId)
                        true
                    },
                    onAfter = { _, state ->
                        if (state == true) {
                            val stack = activeVideoRowMediaIds.get()
                            if (stack != null) {
                                if (stack.isNotEmpty()) stack.removeLast()
                                if (stack.isEmpty()) activeVideoRowMediaIds.remove()
                            }
                        }
                    },
                )
                bridge.hookBefore(videoThumbMethod) { p ->
                    runCatching {
                        val thumbnailUrl = p.argOrNull(0) as? String
                        val activeId = activeVideoRowMediaIds.get()?.lastOrNull()
                        val mediaId = if (activeId != null) {
                            if (!thumbnailUrl.isNullOrEmpty()) {
                                if (videoRowThumbMediaIds.size > 512) videoRowThumbMediaIds.clear()
                                videoRowThumbMediaIds[thumbnailUrl] = activeId
                            }
                            activeId
                        } else {
                            thumbnailUrl?.let { videoRowThumbMediaIds[it] }
                                ?: HostMediaSelection.extractVideoMediaIdFromThumbnailUrl(thumbnailUrl)
                        } ?: return@runCatching
                        wrapModifierArg(
                            p = p,
                            modifierIndex = thumbModifierIndex,
                            composerIndex = thumbComposerIndex,
                            emptyModifier = emptyModifier,
                            mediaId = mediaId,
                            reserveMuteSpace = false,
                        )
                    }.onFailure(::logOnce)
                }
                installedAny = true
                if (BuildConfig.DEBUG) {
                    bridge.log("XBlocker.Media: saved badge overlay hooked profile video row $videoThumbDesc")
                }
            }
        }

        if (!installedAny) return false

        // Initial zero-wakeup load from L0 remote file / X-local atomic cache.
        index.refresh(provider = savedMediaIdsProvider, persistToLocal = false)
        return true
    }

    private fun resolveVideoRowMediaId(rowData: Any?, onClick: Any?): String? {
        if (rowData != null) {
            runCatching { videoRowMediaIdCache[rowData] }.getOrNull()?.let { return it }
        }
        val mediaId = HostMediaSelection.findVideoRowMediaId(rowData, onClick, targets.models)
        if (mediaId != null && rowData != null) {
            runCatching {
                synchronized(videoRowMediaIdCache) {
                    if (videoRowMediaIdCache.size > 512) videoRowMediaIdCache.clear()
                    videoRowMediaIdCache[rowData] = mediaId
                }
            }
        }
        return mediaId
    }

    private fun wrapModifierArg(
        p: BeforeCall,
        modifierIndex: Int,
        composerIndex: Int,
        emptyModifier: Any?,
        mediaId: String,
        reserveMuteSpace: Boolean,
    ) {
        val rawModifier = p.argOrNull(modifierIndex)
        val baseModifier = rawModifier ?: emptyModifier ?: return
        val proxy = drawProxyFor(mediaId, reserveMuteSpace)
        p.setArg(modifierIndex, drawWithContentMethod.invoke(null, baseModifier, proxy))
        // Clear Compose changed flags for modifierIndex so composer.changed(modifier) runs dynamically.
        val changedArgIndex = composerIndex + 1 + (modifierIndex / 10)
        val shift = (modifierIndex % 10) * 3 + 1
        if (changedArgIndex < p.argCount) {
            (p.arg(changedArgIndex) as? Int)?.let { flags ->
                p.setArg(changedArgIndex, flags and (0x7 shl shift).inv())
            }
        }
        // If modifier was omitted via defaultMask, clear its default bit so our modifier isn't overwritten.
        if (rawModifier == null && modifierIndex < 31 && p.argCount > composerIndex + 2) {
            val defaultIndex = p.argCount - 1
            (p.arg(defaultIndex) as? Int)?.let { mask ->
                p.setArg(defaultIndex, mask and (1 shl modifierIndex).inv())
            }
        }
    }

    /** Immediately marks a user-downloaded media ID in memory and persists it to X-local cache. */
    fun markSaved(mediaId: String) {
        index.markSaved(mediaId)
    }

    /** Applies fresh saved-media IDs pushed from L0 RemotePreferences / listRemoteFiles() self-heal. */
    fun applyRawIds(raw: String) {
        index.applyRawIds(raw)
    }

    /** Scheduled ONLY after an explicit user-initiated media download completes/enqueues. */
    fun scheduleRefresh(delayMs: Long) {
        main.postDelayed({ refreshAfterUserDownload() }, delayMs)
    }

    fun refreshAfterUserDownload() {
        index.refresh(provider = postDownloadIdsProvider, persistToLocal = true)
    }

    private fun bumpRevision() {
        val state = revisionState ?: return
        val setter = revisionSet ?: return
        val next = revisionCounter.incrementAndGet()
        main.post { runCatching { setter.invoke(state, next) } }
    }

    private fun observeRevision() {
        val state = revisionState ?: return
        val getter = revisionGet ?: return
        runCatching { getter.invoke(state) }
    }

    private fun drawProxyFor(mediaId: String, reserveMuteSpace: Boolean): Any {
        val key = if (reserveMuteSpace) "$mediaId:m" else mediaId
        drawProxies[key]?.let { return it }
        if (drawProxies.size > 512) drawProxies.clear()
        val proxy = Proxy.newProxyInstance(loader, arrayOf(function1), object : InvocationHandler {
            override fun invoke(p: Any, method: Method, args: Array<out Any?>?): Any? = when (method.name) {
                "hashCode" -> System.identityHashCode(p)
                "equals" -> p === args?.firstOrNull()
                "toString" -> "XBlocker saved badge ($key)"
                "invoke" -> {
                    val scope = args?.firstOrNull()
                    if (scope != null) {
                        drawContentMethod.invoke(scope)
                        observeRevision()
                        if (index.contains(mediaId)) {
                            runCatching { drawBadge(scope, reserveMuteSpace) }.onFailure(::logOnce)
                        }
                    }
                    unit
                }
                else -> null
            }
        })
        return drawProxies.putIfAbsent(key, proxy) ?: proxy
    }

    private fun drawBadge(scope: Any, reserveMuteSpace: Boolean) {
        if (!scopeFieldsResolved) resolveScopeFields(scope)
        val canvasDrawScope = canvasDrawScopeField?.get(scope) ?: return
        val drawParams = drawParamsField?.get(canvasDrawScope) ?: return
        val sizeBits = sizeField?.getLong(drawParams) ?: return
        val width = Float.fromBits((sizeBits ushr 32).toInt())
        val height = Float.fromBits((sizeBits and 0xFFFFFFFFL).toInt())
        if (!width.isFinite() || !height.isFinite()) return

        val d = density
        if (width < 48f * d || height < 48f * d) return

        val composeCanvas = composeCanvasField?.get(drawParams) ?: return
        val androidCanvas = extractAndroidCanvas(composeCanvas) ?: return

        androidCanvas.save()
        try {
            if (width < 136f * d) {
                drawCompactBadge(androidCanvas, width, height, d)
            } else {
                drawPillBadge(androidCanvas, width, height, d, reserveMuteSpace)
            }
        } finally {
            androidCanvas.restore()
        }
    }

    private fun drawCompactBadge(canvas: Canvas, width: Float, height: Float, d: Float) {
        val margin = 6f * d
        val radius = 11f * d
        val cx = width - margin - radius
        val cy = height - margin - radius
        canvas.drawCircle(cx, cy, radius, pillFillPaint)
        canvas.drawCircle(cx, cy, radius, pillStrokePaint)
        val innerR = 7.2f * d
        canvas.drawCircle(cx, cy, innerR, checkBgPaint)
        drawCheckmark(canvas, cx, cy, innerR)
    }

    private fun drawPillBadge(canvas: Canvas, width: Float, height: Float, d: Float, reserveMuteSpace: Boolean) {
        val label = if (chinese()) "已保存" else "Saved"
        val marginBottom = 8f * d
        // Leave space for X's bottom-right mute button on wider feed video cards.
        val marginRight = if (reserveMuteSpace && width >= 170f * d) 44f * d else 8f * d
        val pillH = 22f * d
        val iconD = 13.5f * d
        val padL = 4.5f * d
        val gap = 4.5f * d
        val padR = 7.5f * d
        val textW = textPaint.measureText(label)
        val pillW = padL + iconD + gap + textW + padR
        if (pillW + marginRight + 8f * d > width) {
            drawCompactBadge(canvas, width, height, d)
            return
        }

        val right = width - marginRight
        val bottom = height - marginBottom
        val left = right - pillW
        val top = bottom - pillH
        val cornerR = pillH / 2f

        pillRect.set(left, top, right, bottom)
        canvas.drawRoundRect(pillRect, cornerR, cornerR, pillFillPaint)
        canvas.drawRoundRect(pillRect, cornerR, cornerR, pillStrokePaint)

        val iconR = iconD / 2f
        val iconCx = left + padL + iconR
        val iconCy = top + pillH / 2f
        canvas.drawCircle(iconCx, iconCy, iconR, checkBgPaint)
        drawCheckmark(canvas, iconCx, iconCy, iconR)

        val fm = textPaint.fontMetrics
        val textX = left + padL + iconD + gap
        val textY = top + pillH / 2f - (fm.ascent + fm.descent) / 2f
        canvas.drawText(label, textX, textY, textPaint)
    }

    private fun drawCheckmark(canvas: Canvas, cx: Float, cy: Float, r: Float) {
        checkPath.reset()
        checkPath.moveTo(cx - 0.34f * r, cy + 0.03f * r)
        checkPath.lineTo(cx - 0.07f * r, cy + 0.30f * r)
        checkPath.lineTo(cx + 0.37f * r, cy - 0.25f * r)
        canvas.drawPath(checkPath, checkStrokePaint)
    }

    private fun resolveScopeFields(scope: Any) {
        try {
            val cdsField = scope.javaClass.declaredFields.singleOrNull {
                !Modifier.isStatic(it.modifiers) && it.type.name.startsWith("androidx.compose.ui.graphics.drawscope.")
            }?.apply { isAccessible = true } ?: return
            val cds = cdsField.get(scope) ?: return
            val dpField = cds.javaClass.declaredFields.singleOrNull {
                !Modifier.isStatic(it.modifiers) && it.type.name.startsWith("androidx.compose.ui.graphics.drawscope.")
            }?.apply { isAccessible = true } ?: return
            val dp = dpField.get(cds) ?: return
            val sField = dp.javaClass.declaredFields.singleOrNull {
                !Modifier.isStatic(it.modifiers) && it.type == java.lang.Long.TYPE
            }?.apply { isAccessible = true } ?: return
            val ccField = dp.javaClass.declaredFields.singleOrNull {
                !Modifier.isStatic(it.modifiers) && it.type.name.startsWith("androidx.compose.ui.graphics.")
            }?.apply { isAccessible = true } ?: return
            canvasDrawScopeField = cdsField
            drawParamsField = dpField
            sizeField = sField
            composeCanvasField = ccField
            scopeFieldsResolved = true
        } finally {
            if (canvasDrawScopeField != null) scopeFieldsResolved = true
        }
    }

    private fun extractAndroidCanvas(composeCanvas: Any): Canvas? {
        val cls = composeCanvas.javaClass
        val cached = androidCanvasFields[cls]
        if (cached != null) return cached.get(composeCanvas) as? Canvas
        val field = cls.declaredFields.singleOrNull {
            !Modifier.isStatic(it.modifiers) && Canvas::class.java.isAssignableFrom(it.type)
        }?.apply { isAccessible = true } ?: return null
        if (androidCanvasFields.size < 16) androidCanvasFields[cls] = field
        return field.get(composeCanvas) as? Canvas
    }

    private fun logOnce(error: Throwable) {
        if (!loggedError) {
            loggedError = true
            bridge.log("XBlocker.Media: saved badge skipped: ${error.javaClass.simpleName}: ${error.message}")
        }
    }
}
