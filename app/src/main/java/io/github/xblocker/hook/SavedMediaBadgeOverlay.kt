package io.github.xblocker.hook

import android.app.Activity
import android.app.Application
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.SystemClock
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import io.github.xblocker.BuildConfig
import org.luckypray.dexkit.wrap.DexField
import org.luckypray.dexkit.wrap.DexMethod
import java.lang.reflect.Field
import java.lang.reflect.InvocationHandler
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.lang.reflect.Proxy
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Draws a native-looking bottom-right "Saved" indicator on feed/profile/quote media cards for
 * media already stored in DCIM/X/ (or legacy Download/X/).
 *
 * Uses Compose's Modifier.drawWithContent (draw-phase only, zero slot-table mutations) plus a
 * host SnapshotMutableIntState revision counter so badges appear/disappear immediately after
 * downloads or deletions without forcing recomposition or scrolling.
 */
internal class SavedMediaBadgeOverlay(
    private val context: Context,
    private val loader: ClassLoader,
    private val targets: MediaMenuTargets,
    private val main: Handler,
    private val function1: Class<*>,
    private val unit: Any,
    private val chinese: () -> Boolean,
) {
    private val syncExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "XBlocker-saved-index").apply { isDaemon = true }
    }
    private val savedIds = ConcurrentHashMap.newKeySet<String>()
    private val recentLocalSaves = ConcurrentHashMap<String, Long>()
    private val drawProxies = ConcurrentHashMap<String, Any>()
    private val refreshing = AtomicBoolean(false)
    private val revisionCounter = AtomicInteger(0)
    @Volatile private var lastRefreshElapsed = 0L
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
        val rendererDesc = targets.mediaCardRenderer ?: return false
        val drawWithContentDesc = targets.drawWithContent ?: return false
        val drawContentDesc = targets.drawContent ?: return false

        val renderer = runCatching { DexMethod(rendererDesc).getMethodInstance(loader) }.getOrNull() ?: return false
        drawWithContentMethod = runCatching { DexMethod(drawWithContentDesc).getMethodInstance(loader) }.getOrNull() ?: return false
        drawContentMethod = runCatching { DexMethod(drawContentDesc).getMethodInstance(loader) }.getOrNull() ?: return false

        val modifierIndex = renderer.parameterTypes.indexOfFirst { it.name == "androidx.compose.ui.Modifier" }
        val composerIndex = renderer.parameterTypes.indexOfFirst { it.name == "androidx.compose.runtime.Composer" }
        if (modifierIndex < 0 || composerIndex < 0) return false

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

        XposedBridge.hookMethod(renderer, object : XC_MethodHook() {
            override fun beforeHookedMethod(p: MethodHookParam) {
                runCatching {
                    val mediaObj = p.args.getOrNull(0) ?: return
                    val mediaId = HostMediaSelection.mediaIdOf(mediaObj, targets.models) ?: return
                    val isVideo = HostMediaSelection.isVideoModel(mediaObj, targets.models)
                    val rawModifier = p.args.getOrNull(modifierIndex)
                    val baseModifier = rawModifier ?: emptyModifier ?: return
                    val proxy = drawProxyFor(mediaId, isVideo)
                    p.args[modifierIndex] = drawWithContentMethod.invoke(null, baseModifier, proxy)
                    // Clear Compose changed flags for modifierIndex so composer.changed(modifier) runs dynamically.
                    val changedArgIndex = composerIndex + 1 + (modifierIndex / 10)
                    val shift = (modifierIndex % 10) * 3 + 1
                    if (changedArgIndex < p.args.size) {
                        (p.args[changedArgIndex] as? Int)?.let { flags ->
                            p.args[changedArgIndex] = flags and (0x7 shl shift).inv()
                        }
                    }
                    // If modifier was omitted via defaultMask, clear its default bit so our modifier isn't overwritten.
                    if (rawModifier == null && modifierIndex < 31 && p.args.size > composerIndex + 2) {
                        val defaultIndex = p.args.lastIndex
                        (p.args[defaultIndex] as? Int)?.let { mask ->
                            p.args[defaultIndex] = mask and (1 shl modifierIndex).inv()
                        }
                    }
                    maybeRefresh(STALE_SCROLL_MS)
                }.onFailure(::logOnce)
            }
        })

        // Refresh saved IDs whenever X returns to foreground (e.g., after deleting files in XBlocker).
        (context.applicationContext as? Application)?.registerActivityLifecycleCallbacks(
            object : Application.ActivityLifecycleCallbacks {
                override fun onActivityResumed(activity: Activity) { maybeRefresh(STALE_RESUME_MS) }
                override fun onActivityCreated(a: Activity, s: Bundle?) = Unit
                override fun onActivityStarted(a: Activity) = Unit
                override fun onActivityPaused(a: Activity) = Unit
                override fun onActivityStopped(a: Activity) = Unit
                override fun onActivitySaveInstanceState(a: Activity, out: Bundle) = Unit
                override fun onActivityDestroyed(a: Activity) = Unit
            },
        )
        refresh(force = true)
        if (BuildConfig.DEBUG) {
            XposedBridge.log("XBlocker.Media: saved badge overlay hooked $rendererDesc")
        }
        return true
    }

    fun markSaved(mediaId: String) {
        if (mediaId.isEmpty()) return
        recentLocalSaves[mediaId] = SystemClock.elapsedRealtime()
        if (savedIds.add(mediaId)) {
            bumpRevision()
        }
    }

    fun scheduleRefresh(delayMs: Long) {
        main.postDelayed({ refresh(force = true) }, delayMs)
    }

    private fun maybeRefresh(staleMs: Long) {
        if (SystemClock.elapsedRealtime() - lastRefreshElapsed >= staleMs) {
            refresh(force = false)
        }
    }

    fun refresh(force: Boolean = false) {
        val now = SystemClock.elapsedRealtime()
        if (!force && now - lastRefreshElapsed < MIN_REFRESH_INTERVAL_MS) return
        if (!refreshing.compareAndSet(false, true)) return
        syncExecutor.execute {
            try {
                val response = runCatching {
                    context.contentResolver.call(Uri.parse(BRIDGE_URI), "savedMediaIds", null, null)
                }.getOrNull() ?: return@execute
                val raw = response.getString("ids").orEmpty()
                val fresh = HashSet<String>()
                if (raw.isNotEmpty()) {
                    var start = 0
                    while (start < raw.length) {
                        val end = raw.indexOf('\n', start).let { if (it < 0) raw.length else it }
                        if (end > start) fresh += raw.substring(start, end)
                        start = end + 1
                    }
                }
                // Preserve very recent in-process saves while disk/provider catches up.
                val cutoff = SystemClock.elapsedRealtime() - LOCAL_SAVE_GRACE_MS
                val iter = recentLocalSaves.entries.iterator()
                while (iter.hasNext()) {
                    val entry = iter.next()
                    if (entry.value < cutoff) iter.remove() else fresh += entry.key
                }
                val changed = savedIds.size != fresh.size || !savedIds.containsAll(fresh)
                if (changed) {
                    savedIds.retainAll(fresh)
                    savedIds.addAll(fresh)
                    bumpRevision()
                }
                lastRefreshElapsed = SystemClock.elapsedRealtime()
                if (BuildConfig.DEBUG && changed) {
                    XposedBridge.log("XBlocker.Media: saved badge index synced count=${savedIds.size}")
                }
            } catch (e: Throwable) {
                logOnce(e)
            } finally {
                refreshing.set(false)
            }
        }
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

    private fun drawProxyFor(mediaId: String, isVideo: Boolean): Any {
        val key = if (isVideo) "$mediaId:v" else mediaId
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
                        if (savedIds.contains(mediaId)) {
                            runCatching { drawBadge(scope, isVideo) }.onFailure(::logOnce)
                        }
                    }
                    unit
                }
                else -> null
            }
        })
        return drawProxies.putIfAbsent(key, proxy) ?: proxy
    }

    private fun drawBadge(scope: Any, isVideo: Boolean) {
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
                drawPillBadge(androidCanvas, width, height, d, isVideo)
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

    private fun drawPillBadge(canvas: Canvas, width: Float, height: Float, d: Float, isVideo: Boolean) {
        val label = if (chinese()) "已保存" else "Saved"
        val marginBottom = 8f * d
        // Leave space for X's bottom-right mute button on wider feed video cards.
        val marginRight = if (isVideo && width >= 170f * d) 44f * d else 8f * d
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
            XposedBridge.log("XBlocker.Media: saved badge skipped: ${error.javaClass.simpleName}: ${error.message}")
        }
    }

    private companion object {
        const val BRIDGE_URI = "content://io.github.bileizhen.xblocker.bridge"
        const val MIN_REFRESH_INTERVAL_MS = 2_000L
        const val STALE_RESUME_MS = 2_500L
        const val STALE_SCROLL_MS = 15_000L
        const val LOCAL_SAVE_GRACE_MS = 15_000L
    }
}
