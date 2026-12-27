package io.github.xblocker.hook

import android.app.Application
import android.content.Context
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import io.github.xblocker.download.MediaDownloadPolicy
import org.json.JSONObject
import org.luckypray.dexkit.wrap.DexField
import org.luckypray.dexkit.wrap.DexMethod
import java.io.BufferedInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.lang.reflect.InvocationHandler
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.lang.reflect.Proxy
import java.net.URI
import java.util.Collections
import java.util.HashSet
import java.util.IdentityHashMap
import java.util.WeakHashMap
import java.util.concurrent.Executors
import javax.net.ssl.HttpsURLConnection

/** Native adapters discovered from behavior and signatures, without a version allowlist. */
internal class MediaDownloadHook(
    private val bridge: HookBridge,
    private val context: Context,
    private val app: Application,
    private val loader: ClassLoader,
    private val profileIncludeReposts: () -> Boolean = { false },
    private val savedMediaIdsProvider: () -> String? = { null },
    private val postDownloadIdsProvider: () -> String? = savedMediaIdsProvider,
    private val localSavedMediaWriter: (String) -> Unit = {},
) {
    private val function1 = loader.loadClass("kotlin.jvm.functions.Function1")
    private val function0 = loader.loadClass("kotlin.jvm.functions.Function0")
    private val invoke1 = function1.getMethod("invoke", Any::class.java)
    private val invoke0 = function0.getMethod("invoke")
    private val unit: Any by lazy {
        requireNotNull(loader.loadClass("kotlin.Unit").declaredFields.first {
            Modifier.isStatic(it.modifiers) && it.type.name == "kotlin.Unit"
        }.apply { isAccessible = true }.get(null))
    }
    private val worker = Executors.newFixedThreadPool(2) { r -> Thread(r, "XBlocker-download").apply { isDaemon = true } }
    private val main = Handler(Looper.getMainLooper())
    private val inFlight = Collections.synchronizedSet(HashSet<String>())
    @Volatile private var activeToast: Toast? = null
    @Volatile var status: String = "scanning"
        private set
    @Volatile var scanReport: JSONObject? = null
        private set
    private var loggedError = false
    private lateinit var targets: MediaMenuTargets
    private var savedBadge: SavedMediaBadgeOverlay? = null
    private class Binding(
        val model: () -> Any?,
        @Volatile var dismiss: (() -> Unit)?,
        val video: Boolean,
        @Volatile var host: () -> List<Any?>,
        @Volatile var menuDismiss: (() -> Unit)? = dismiss,
    ) {
        @Volatile var cachedMediaKey: String? = null
        @Volatile var cachedFromViewer: Boolean = false
        @Volatile var cachedPostContext: HostMediaSelection.PostContext? = null
        @Volatile var saveAllProxy: Any? = null
    }
    @Volatile private var trayDownload: Any? = null
    private val emittingPopupAllRow = ThreadLocal<Boolean>()
    private val trayBindings = Collections.synchronizedMap(WeakHashMap<Any, Binding>())
    private val trayProxies = Collections.synchronizedMap(WeakHashMap<Any, MutableMap<Any, Any>>())
    private val mediaProxies = Collections.synchronizedMap(WeakHashMap<Any, Any>())
    private inner class ActionHandler(
        val original: Any,
        val binding: Binding,
        val intercept: (Any?) -> Boolean,
        val fallbackOnFailure: Boolean,
        val onAction: () -> Boolean = { download(binding) },
    ) : InvocationHandler {
        private fun delegate(method: Method, args: Array<out Any?>?): Any? =
            if (method.parameterCount == 0) invoke0.invoke(original) else invoke1.invoke(original, args?.firstOrNull())
        override fun invoke(proxy: Any, method: Method, args: Array<out Any?>?): Any? = when (method.name) {
            "hashCode" -> System.identityHashCode(proxy)
            "equals" -> proxy === args?.firstOrNull()
            "toString" -> "XBlocker media action"
            "invoke" -> {
                val value = args?.firstOrNull()
                if (intercept(value)) {
                    if (onAction()) { runCatching { binding.dismiss?.invoke() }; unit }
                    else if (fallbackOnFailure) delegate(method, args)
                    else { toastNoMedia(); unit }
                } else delegate(method, args)
            }
            else -> method.invoke(original, *(args ?: emptyArray()))
        }
    }

    fun install() {
        val resolution = MediaMenuLocator.resolve(context, loader)
        scanReport = resolution.report
        targets = resolution.targets ?: run {
            status = "scan_failed"
            bridge.log("XBlocker.Media: scan_failed ${resolution.report}")
            return
        }
        var installed = 0
        fun model(value: Any) = HostMediaSelection.findInCallback(value, targets.models)
        fun installOne(descriptor: String?, action: (BeforeCall) -> Unit): Boolean {
            descriptor ?: return false
            return runCatching { hook(DexMethod(descriptor).getMethodInstance(loader), action); installed++; true }
                .getOrElse { logOnce(it); false }
        }
        fun installOneAfter(descriptor: String?, action: (AfterCall) -> Unit): Boolean {
            descriptor ?: return false
            return runCatching { hookAfter(DexMethod(descriptor).getMethodInstance(loader), action); installed++; true }
                .getOrElse { logOnce(it); false }
        }
        targets.videoMenus.forEach { descriptor -> installOne(descriptor) { p ->
            val state = p.arg(0) ?: return@installOne
            val dismiss = p.arg(1) ?: return@installOne
            val callback = p.arg(2) ?: return@installOne
            p.setArg(2, wrap(unwrap(callback), Binding({ model(state) }, { invoke0.invoke(dismiss) }, true, { listOf(state, dismiss) })))
        } }
        // Immersive player (X 12.45+): rows come from a state-derived enum list, and each plain
        // action row dispatches its enum through one of the sheet's Function1 parameters.
        var trayHooked = false
        targets.videoTrays.forEach { descriptor ->
            val method = runCatching { DexMethod(descriptor).getMethodInstance(loader) }.getOrNull() ?: return@forEach
            val stateIndex = method.parameterTypes.indexOfFirst {
                it != function0 && it != function1 && !it.isPrimitive && !it.name.startsWith("androidx.compose.")
            }.takeIf { it >= 0 } ?: 0
            trayHooked = installOne(descriptor) { p ->
                val state = p.arg(stateIndex) ?: return@installOne
                val hostArgs = ArrayList<Any?>(p.argCount)
                hostArgs.add(state)
                val proxies = trayProxies.getOrPut(state) { IdentityHashMap() }
                if (trayProxies.size > 32) { trayProxies.clear(); trayBindings.clear() }
                val f1Indices = mutableListOf<Int>()
                val f1Originals = mutableListOf<Any>()
                method.parameterTypes.forEachIndexed { index, type ->
                    if (index == stateIndex) return@forEachIndexed
                    if (type == function1) {
                        val original = unwrap(p.arg(index) ?: return@forEachIndexed)
                        f1Indices += index
                        f1Originals += original
                        hostArgs.add(original)
                    } else if (type == function0) {
                        p.arg(index)?.let { hostArgs.add(unwrap(it)) }
                    }
                }
                val binding = trayBindings.getOrPut(state) { Binding({ model(state) }, null, true, { hostArgs }) }
                for (i in f1Indices.indices) {
                    val index = f1Indices[i]
                    val original = f1Originals[i]
                    p.setArg(index, proxies.getOrPut(original) {
                        wrap(original, binding, fallbackOnFailure = true) { value -> value != null && value === trayDownload }
                    })
                }
            } || trayHooked
        }
        if (trayHooked) targets.videoRows.forEach { descriptor -> installOneAfter(descriptor) { p ->
            @Suppress("UNCHECKED_CAST")
            val items = p.result as? MutableList<Any> ?: return@installOneAfter
            val sample = items.firstOrNull { it is Enum<*> } ?: return@installOneAfter
            val enumClass = if (sample.javaClass.isEnum) sample.javaClass else sample.javaClass.superclass
            val download = enumClass?.enumConstants
                ?.firstOrNull { (it as? Enum<*>)?.name == "DownloadVideo" } ?: return@installOneAfter
            trayDownload = download
            if (items.any { it === download }) return@installOneAfter
            // Require an MP4, but keep the row even when the author disabled downloads.
            val selected = model(p.arg(0) ?: return@installOneAfter)
            val media = runCatching { HostMediaSelection.fromModel(selected, targets.models) }.getOrNull()
            val downloadable = HostMediaSelection.isDownloadable(selected, targets.models)
            if (io.github.xblocker.BuildConfig.DEBUG) bridge.log(
                "XBlocker.Media: rows size=${items.size} added=${media?.type == "video"} " +
                    "type=${media?.type} nativeDownloadable=$downloadable")
            if (media?.type != "video") return@installOneAfter
            items.add(download)
        } }
        val toImmutableMethod = targets.toImmutable?.let { runCatching { DexMethod(it).getMethodInstance(loader) }.getOrNull() }
        // Unified fullscreen media viewer menu (X 12.53+): LoadIn4k/Quality/Save/Speed enum with
        // an option builder, a dropdown popup for photos/GIFs, and a bottom tray for videos.
        val saveOption = targets.mediaMenuEnum?.let { name ->
            runCatching {
                loader.loadClass(name).enumConstants?.singleOrNull { value -> (value as? Enum<*>)?.name == "Save" }
            }.getOrNull()
        }
        var mediaMenuHooked = false
        if (saveOption != null) {
            fun wrapMediaSave(p: BeforeCall, saveIndex: Int, dismissIndex: Int, optionsIndex: Int, invokeDismiss: Boolean) {
                val original = unwrap(p.arg(saveIndex) ?: return)
                val selected = model(original) ?: return
                val media = runCatching { HostMediaSelection.fromModel(selected, targets.models) }.getOrNull() ?: return
                val dismiss = p.arg(dismissIndex)
                val rawDismiss: (() -> Unit)? = dismiss?.let { ({ invoke0.invoke(it) }) }
                val dismissAction: (() -> Unit)? = if (invokeDismiss) rawDismiss else null
                val proxy = mediaProxies.getOrPut(original) {
                    val binding = Binding({ model(original) }, dismissAction, media.type == "video", { listOf(original, dismiss) }, rawDismiss)
                    wrap(original, binding, zeroArgs = true, fallbackOnFailure = true) { true }
                }
                bindingOf(proxy, 0)?.let { binding ->
                    binding.dismiss = dismissAction
                    binding.menuDismiss = rawDismiss
                    binding.host = { listOf(original, dismiss) }
                }
                p.setArg(saveIndex, proxy)
                val options = p.arg(optionsIndex) as? List<*>
                if (toImmutableMethod != null && options != null && options.none { it === saveOption }) {
                    p.setArg(optionsIndex, toImmutableMethod.invoke(null, options + saveOption))
                }
            }
            // In 12.53+, options is always at (argCount - 3), immediately before (Composer, int);
            // X 12.54+ appended extra Function0 callbacks (ShowOriginalText/TranslateText) after
            // onSave, so saveIndex/dismissIndex remain (3, 1) for popup and (2, 0) for tray while
            // optionsIndex shifts dynamically from 4 to 6. If X ever inserts a callback before
            // onSave, fall back to scanning Function0 slots for the one capturing the media model.
            fun resolveSaveIndex(p: BeforeCall, preferred: Int, firstCallback: Int, lastExclusive: Int): Int {
                p.argOrNull(preferred)?.let { if (model(unwrap(it)) != null) return preferred }
                val matches = (firstCallback until lastExclusive).filter { idx ->
                    idx != preferred && p.argOrNull(idx)?.let {
                        function0.isInstance(it) && model(unwrap(it)) != null
                    } == true
                }
                return matches.singleOrNull() ?: preferred
            }
            mediaMenuHooked = installOne(targets.mediaPopup) { p ->
                val optionsIndex = p.argCount - 3
                if (optionsIndex > 3) {
                    val saveIndex = resolveSaveIndex(p, 3, 2, optionsIndex)
                    wrapMediaSave(p, saveIndex, 1, optionsIndex, false)
                }
            } || mediaMenuHooked
            mediaMenuHooked = installOne(targets.mediaTray) { p ->
                val optionsIndex = p.argCount - 3
                if (optionsIndex > 2) {
                    val saveIndex = resolveSaveIndex(p, 2, 1, optionsIndex - 1)
                    wrapMediaSave(p, saveIndex, 0, optionsIndex, true)
                }
            } || mediaMenuHooked
            if (mediaMenuHooked && toImmutableMethod != null) {
                installOneAfter(targets.mediaOptions) { p ->
                    val list = p.result as? List<*> ?: return@installOneAfter
                    if (list.any { it === saveOption }) return@installOneAfter
                    val media = runCatching { HostMediaSelection.fromModel(p.arg(1), targets.models) }.getOrNull() ?: return@installOneAfter
                    if (io.github.xblocker.BuildConfig.DEBUG) bridge.log(
                        "XBlocker.Media: viewer options size=${list.size} added=true type=${media.type}")
                    p.setResult(toImmutableMethod.invoke(null, list + saveOption))
                }
            }
            // Top-right glass dropdown menu: append "Save all (N)" directly below "Save" on multi-media posts.
            val popupRowMethod = targets.mediaPopupRow?.let { runCatching { DexMethod(it).getMethodInstance(loader) }.getOrNull() }
            if (mediaMenuHooked && popupRowMethod != null) {
                installOneAfter(targets.mediaPopupRow) { p ->
                    if (p.throwable != null || emittingPopupAllRow.get() == true) return@installOneAfter
                    val changed = p.argOrNull(13) as? Int ?: return@installOneAfter
                    if ((changed and 1) != 0) return@installOneAfter
                    val onClick = p.argOrNull(1) ?: return@installOneAfter
                    val binding = bindingOf(onClick, 0) ?: return@installOneAfter
                    val post = postContextOf(binding) ?: return@installOneAfter
                    if (post.items.size < 2) return@installOneAfter
                    val saveAll = saveAllCallback(binding)
                    val args = p.copyArgs()
                    args[0] = labelSaveAll(post.items.size)
                    args[1] = saveAll
                    // Clear Compose changed flags for param 0 (text) & param 1 (onClick) while keeping force bit 0 clear.
                    args[13] = changed and 0x7E.inv()
                    if (io.github.xblocker.BuildConfig.DEBUG) bridge.log(
                        "XBlocker.Media: popup saveAll emitted count=${post.items.size} author=@${post.user?.handle}")
                    emittingPopupAllRow.set(true)
                    try {
                        popupRowMethod.invoke(null, *args)
                    } finally {
                        emittingPopupAllRow.remove()
                    }
                }
            }
            // Bottom media tray (videos in multi-media posts): append a native Action("Save all (N)") after "Save".
            val trayActionCtor = targets.mediaTrayActionCtor?.let { runCatching { DexMethod(it).getConstructorInstance(loader) }.getOrNull() }
            if (mediaMenuHooked && targets.mediaTrayRender != null && trayActionCtor != null) {
                val actionClass = trayActionCtor.declaringClass
                val iconType = trayActionCtor.parameterTypes[0]
                val actionIconField = actionClass.declaredFields.firstOrNull { !Modifier.isStatic(it.modifiers) && it.type == iconType }?.apply { isAccessible = true }
                val actionClickField = actionClass.declaredFields.firstOrNull { !Modifier.isStatic(it.modifiers) && it.type == function0 }?.apply { isAccessible = true }
                if (actionIconField != null && actionClickField != null) {
                    installOne(targets.mediaTrayRender) { p ->
                        val items = p.argOrNull(1) as? List<*> ?: return@installOne
                        var saveIndex = -1
                        var saveBinding: Binding? = null
                        var saveIcon: Any? = null
                        for ((index, item) in items.withIndex()) {
                            if (item == null || !actionClass.isInstance(item)) continue
                            val click = runCatching { actionClickField.get(item) }.getOrNull() ?: continue
                            val binding = bindingOf(click, 0) ?: continue
                            saveIndex = index
                            saveBinding = binding
                            saveIcon = runCatching { actionIconField.get(item) }.getOrNull()
                            break
                        }
                        val binding = saveBinding ?: return@installOne
                        val post = postContextOf(binding) ?: return@installOne
                        if (post.items.size < 2) return@installOne
                        val saveAll = saveAllCallback(binding)
                        if (items.any { item -> item != null && actionClass.isInstance(item) && runCatching { actionClickField.get(item) }.getOrNull() === saveAll }) {
                            return@installOne
                        }
                        val extra = trayActionCtor.newInstance(saveIcon, labelSaveAll(post.items.size), saveAll)
                        val updated = ArrayList<Any?>(items.size + 1)
                        updated.addAll(items)
                        updated.add(saveIndex + 1, extra)
                        p.setArg(1, updated)
                    }
                }
            }
        }
        installOne(targets.photoSheet) { p ->
            val original = unwrap(p.arg(1) ?: return@installOne)
            if (model(original) == null) return@installOne
            val dismiss = p.arg(2) ?: return@installOne
            p.setArg(1, wrap(original, Binding({ model(original) }, { invoke0.invoke(dismiss) }, false, { listOf(original, p.argOrNull(0), dismiss) })))
        }
        installOne(targets.photoPopup) { p ->
            val original = unwrap(p.arg(2) ?: return@installOne)
            if (model(original) == null) return@installOne
            val dismiss = p.arg(1) ?: return@installOne
            val download = targets.photoDownloadEnum?.let { loader.loadClass(it).enumConstants?.singleOrNull { value -> (value as? Enum<*>)?.name == "Download" } }
                ?: return@installOne
            val callback = wrap(original, Binding({ model(original) }, { invoke0.invoke(dismiss) }, false,
                { listOf(original, p.argOrNull(3), dismiss) })) { it === download }
            val options = p.arg(3) as List<*>
            p.setArg(2, callback)
            if (download !in options) p.setArg(3, options + download)
        }
        val nativeIcon = targets.downloadIconField?.let { descriptor -> runCatching {
            DexField(descriptor).getFieldInstance(loader).apply { isAccessible = true }.get(null)
        }.getOrNull() } ?: targets.iconConstructor?.let { descriptor -> runCatching {
            val resource = context.resources.getIdentifier("ic_vector_incoming_fill", "drawable", context.packageName)
            if (resource != 0) DexMethod(descriptor).getConstructorInstance(loader).newInstance(resource, false) else null
        }.getOrNull() }
        if (targets.sheetReady) {
            val constructor = DexMethod(requireNotNull(targets.itemConstructor)).getConstructorInstance(loader)
            val idField = DexField(requireNotNull(targets.itemIdField)).getFieldInstance(loader).apply { isAccessible = true }
            val toImmutable = requireNotNull(toImmutableMethod)
            installOne(targets.sheetRender) { p ->
                val original = p.arg(1) ?: return@installOne
                val binding = bindingOf(original, 0) ?: return@installOne
                val items = (p.arg(0) as List<*>).filterNot {
                    binding.video && runCatching { (idField.get(it) as? Enum<*>)?.name == "DownloadVideo" }.getOrDefault(false)
                }
                if (items.any { runCatching { idField.get(it) == ACTION }.getOrDefault(false) }) return@installOne
                fun buildSheetItem(actionId: String, title: String): Any = if (constructor.parameterCount == 4) {
                    constructor.newInstance(actionId, nativeIcon, title, 0)
                } else {
                    constructor.newInstance(actionId, nativeIcon, title, "DCIM/X/", null, 0x70)
                }
                val injected = mutableListOf(buildSheetItem(ACTION, label(binding.video)))
                val post = postContextOf(binding)
                if (post != null && post.items.size >= 2) {
                    injected += buildSheetItem(ACTION_ALL, labelSaveAll(post.items.size))
                }
                val updated = toImmutable.invoke(null, injected + items)
                val singleCallback = wrap(original, binding) { value -> idField.declaringClass.isInstance(value) && idField.get(value) == ACTION }
                val callback = if (injected.size > 1) {
                    wrap(singleCallback, binding, onAction = { downloadAll(binding) }) { value ->
                        idField.declaringClass.isInstance(value) && idField.get(value) == ACTION_ALL
                    }
                } else singleCallback
                p.setArg(0, updated)
                p.setArg(1, callback)
            }
        }
        val badgeOverlay = SavedMediaBadgeOverlay(
            bridge = bridge,
            context = context,
            app = app,
            loader = loader,
            targets = targets,
            main = main,
            function1 = function1,
            unit = unit,
            chinese = ::chinese,
            savedMediaIdsProvider = savedMediaIdsProvider,
            postDownloadIdsProvider = postDownloadIdsProvider,
            localCacheWriter = localSavedMediaWriter,
        )
        if (runCatching { badgeOverlay.install() }.getOrDefault(false)) {
            savedBadge = badgeOverlay
            installed++
        }
        targets.profile?.let { profile ->
            runCatching {
                ProfileMediaHook(bridge, context, loader, profile, nativeIcon, profileIncludeReposts) {
                    savedBadge?.scheduleRefresh(4_000L)
                    savedBadge?.scheduleRefresh(12_000L)
                    savedBadge?.scheduleRefresh(25_000L)
                }.install()
                installed++
            }
                .onFailure {
                    logOnce(it)
                    bridge.log("XBlocker.Profile: install skipped: ${it.javaClass.simpleName}")
                }
        }
        installOne(targets.popupRow) { p ->
            val callback = p.arg(1) ?: return@installOne
            if (bindingOf(callback, 0) != null && hasDownloadAction(callback)) p.setArg(0, label(false))
        }
        // In older builds the photo menu is inlined. Preserve its localized Save label and
        // intercept only the joint Download action and selected-image evidence.
        targets.legacyRows.forEach { descriptor -> installOne(descriptor) { p ->
            val callback = p.arg(1) ?: return@installOne
            if (isOwnProxy(callback) || !hasDownloadAction(callback)) return@installOne
            val selected = model(callback) ?: return@installOne
            if (HostMediaSelection.fromModel(selected, targets.models)?.type != "image") return@installOne
            val binding = Binding({ model(callback) }, { dismissCapturedPopup(callback) }, false, { listOf(callback) })
            p.setArg(1, wrap(callback, binding, zeroArgs = true) { true })
        } }
        status = if (installed > 0) "native_menus:$installed/${resolution.report.optString("mode")}" else "no_compatible_menu"
        bridge.log("XBlocker.Media: $status")
    }

    fun onSavedMediaIdsUpdated(raw: String) {
        savedBadge?.applyRawIds(raw)
    }

    fun refreshSavedMediaAfterDownload() {
        savedBadge?.refreshAfterUserDownload()
    }

    private fun unwrap(value: Any): Any = if (isOwnProxy(value)) (Proxy.getInvocationHandler(value) as ActionHandler).original else value
    private fun isOwnProxy(value: Any) = Proxy.isProxyClass(value.javaClass) && Proxy.getInvocationHandler(value) is MediaDownloadHook.ActionHandler
    private fun wrap(original: Any, binding: Binding, zeroArgs: Boolean = false,
                     fallbackOnFailure: Boolean = false, onAction: () -> Boolean = { download(binding) },
                     intercept: (Any?) -> Boolean = { false }): Any =
        Proxy.newProxyInstance(loader, arrayOf(if (zeroArgs) function0 else function1),
            ActionHandler(original, binding, intercept, fallbackOnFailure, onAction))
    private fun saveAllCallback(binding: Binding): Any = binding.saveAllProxy ?: Proxy.newProxyInstance(
        loader, arrayOf(function0), object : InvocationHandler {
            override fun invoke(proxy: Any, method: Method, args: Array<out Any?>?): Any? = when (method.name) {
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> proxy === args?.firstOrNull()
                "toString" -> "XBlocker save all post media"
                "invoke" -> {
                    runCatching { binding.menuDismiss?.invoke() }
                    if (!downloadAll(binding)) toastNoMedia()
                    unit
                }
                else -> null
            }
        }
    ).also { binding.saveAllProxy = it }

    private fun postContextOf(binding: Binding): HostMediaSelection.PostContext? {
        val selected = binding.model()
        val media = runCatching { HostMediaSelection.fromModel(selected, targets.models) }.getOrNull() ?: return null
        val mediaKey = "${media.tweetId}:${media.mediaId}"
        val cached = binding.cachedPostContext
        if (cached != null && binding.cachedMediaKey == mediaKey) return cached
        val fromViewer = runCatching {
            binding.host().asSequence()
                .map { root -> HostMediaSelection.findPostContext(root, selected, media, targets.models) }
                .firstOrNull { it.user != null || it.items.size > 1 }
        }.getOrNull()
        val user = fromViewer?.user ?: if (ProfileFocus.fresh()) {
            ProfileFocus.id?.let { id ->
                ProfileFocus.handle?.let { handle ->
                    HostMediaSelection.User(id, handle, ProfileFocus.name, ProfileFocus.avatar)
                }
            }
        } else null
        val items = fromViewer?.items?.takeIf { it.isNotEmpty() } ?: listOf(media)
        return HostMediaSelection.PostContext(user, items).also {
            binding.cachedFromViewer = fromViewer?.user != null
            binding.cachedPostContext = it
            binding.cachedMediaKey = mediaKey
        }
    }
    private fun bindingOf(callback: Any, depth: Int): Binding? {
        if (isOwnProxy(callback)) return (Proxy.getInvocationHandler(callback) as ActionHandler).binding
        if (depth >= 3) return null
        return captures(callback).filter { function1.isInstance(it) || function0.isInstance(it) }
            .firstNotNullOfOrNull { bindingOf(it, depth + 1) }
    }
    private fun captures(value: Any) = value.javaClass.declaredFields.asSequence().filter { !Modifier.isStatic(it.modifiers) }
        .mapNotNull { runCatching { it.isAccessible = true; it.get(value) }.getOrNull() }
    private fun hasDownloadAction(value: Any) = captures(value).any { (it as? Enum<*>)?.name == "Download" }
    private fun dismissCapturedPopup(callback: Any) {
        val states = captures(callback).mapNotNull { value -> runCatching {
            val get = value.javaClass.getMethod("getValue").apply { isAccessible = true }
            val set = value.javaClass.getMethod("setValue", Any::class.java).apply { isAccessible = true }
            if (get.invoke(value) == true) Pair(value, set) else null
        }.getOrNull() }.toList()
        states.singleOrNull()?.let { (state, set) -> set.invoke(state, false) }
    }
    private fun download(binding: Binding): Boolean {
        val selected = binding.model()
        val media = runCatching { HostMediaSelection.fromModel(selected, targets.models) }.getOrNull()
        if (media == null) return false
        // Save under the tweet author's folder when the viewer state exposes it, like "download all".
        val post = postContextOf(binding)
        val user = post?.user
        if (io.github.xblocker.BuildConfig.DEBUG) bridge.log("XBlocker.Media: viewer author=@${
            user?.handle ?: "null"} source=${if (binding.cachedFromViewer) "viewer" else if (user != null) "profile" else "none"} mediaId=${media.mediaId} type=${media.type}")
        val folder = user?.let { "${it.id}(@${it.handle})" }
        val dedupeKey = "${media.tweetId}_${media.mediaId}_${folder.orEmpty()}"
        if (!inFlight.add(dedupeKey)) {
            toast(if (chinese()) "该媒体正在下载中" else "Already downloading this media", Toast.LENGTH_SHORT)
            return true
        }
        val requestBundle = buildRequestBundle(media, user, folder)
        val destination = folder?.let { "DCIM/X/$it/" } ?: "DCIM/X/"
        worker.execute {
            try {
                when (downloadStagedInHost(media, requestBundle, destination)) {
                    StageOutcome.SAVED -> savedBadge?.markSaved(media.mediaId)
                    StageOutcome.HANDLED -> Unit
                    StageOutcome.BRIDGE_UNAVAILABLE -> toast(
                        if (chinese()) "无法开始下载，请打开 XBlocker 后重试"
                        else "Could not start download; open XBlocker and retry",
                    )
                    StageOutcome.FALLBACK_TO_WORKER -> {
                        if (enqueueInModuleWorker(requestBundle, destination)) {
                            savedBadge?.scheduleRefresh(4_000L)
                            savedBadge?.scheduleRefresh(12_000L)
                        }
                    }
                }
            } finally {
                inFlight.remove(dedupeKey)
            }
        }
        return true
    }

    private fun downloadAll(binding: Binding): Boolean {
        val post = postContextOf(binding) ?: return false
        val items = post.items
        if (items.isEmpty()) return false
        if (items.size == 1) return download(binding)
        val user = post.user
        val folder = user?.let { "${it.id}(@${it.handle})" }
        val destination = folder?.let { "DCIM/X/$it/" } ?: "DCIM/X/"
        val batchKey = "all_${items.first().tweetId}_${items.first().mediaId}_${items.size}_${folder.orEmpty()}"
        if (!inFlight.add(batchKey)) {
            toast(if (chinese()) "该帖子媒体正在保存中" else "Already saving this post's media", Toast.LENGTH_SHORT)
            return true
        }
        if (io.github.xblocker.BuildConfig.DEBUG) bridge.log(
            "XBlocker.Media: downloadAll count=${items.size} author=@${user?.handle ?: "null"}")
        worker.execute {
            val pendingToast = Runnable {
                showToast(
                    if (chinese()) "正在保存 ${items.size} 个媒体到 $destination"
                    else "Saving ${items.size} media to $destination",
                    Toast.LENGTH_SHORT,
                )
            }
            main.postDelayed(pendingToast, 500L)
            var saved = 0
            var queued = 0
            var failed = 0
            var bridgeUnavailable = false
            try {
                for ((index, item) in items.withIndex()) {
                    val bundle = buildRequestBundle(item, user, folder)
                    val isLast = index == items.lastIndex
                    val outcome = downloadStagedInHost(
                        media = item,
                        requestBundle = bundle,
                        fallbackDestination = destination,
                        silent = true,
                        quietNotification = !isLast,
                        summaryCount = if (isLast) saved + 1 else 1,
                    )
                    when (outcome) {
                        StageOutcome.SAVED -> {
                            saved++
                            savedBadge?.markSaved(item.mediaId)
                        }
                        StageOutcome.HANDLED -> failed++
                        StageOutcome.BRIDGE_UNAVAILABLE -> {
                            bridgeUnavailable = true
                            break
                        }
                        StageOutcome.FALLBACK_TO_WORKER -> {
                            val ok = enqueueInModuleWorker(bundle, destination, silent = true)
                            if (ok) queued++ else failed++
                        }
                    }
                }
                if (queued > 0) {
                    savedBadge?.scheduleRefresh(5_000L)
                    savedBadge?.scheduleRefresh(15_000L)
                }
            } finally {
                main.removeCallbacks(pendingToast)
                inFlight.remove(batchKey)
            }
            val message = when {
                bridgeUnavailable -> if (chinese()) "无法开始下载，请打开 XBlocker 后重试" else "Could not start download; open XBlocker and retry"
                saved == items.size -> if (chinese()) "已保存全部 $saved 个媒体到 $destination" else "Saved all $saved media to $destination"
                saved > 0 -> if (chinese()) buildString {
                    append("已保存 $saved/${items.size} 个媒体到 $destination")
                    if (queued > 0) append("，$queued 个已转后台")
                    if (failed > 0) append("，$failed 个失败")
                } else buildString {
                    append("Saved $saved/${items.size} media to $destination")
                    if (queued > 0) append(", $queued queued")
                    if (failed > 0) append(", $failed failed")
                }
                queued > 0 -> if (chinese()) "已加入 $queued 个下载，保存到 $destination" else "Queued $queued downloads for $destination"
                else -> if (chinese()) "保存全部失败（$failed 个媒体）" else "Failed to save $failed media"
            }
            toast(message)
        }
        return true
    }

    private fun buildRequestBundle(media: HostMediaSelection.Media, user: HostMediaSelection.User?, folder: String?): Bundle =
        Bundle().apply {
            putString("url", media.url); putString("mediaId", media.mediaId)
            putString("tweetId", media.tweetId); putString("type", media.type)
            if (user != null && folder != null) {
                putString("folder", folder)
                putString("userId", user.id)
                putString("userHandle", user.handle)
                putString("userName", user.name)
                putString("userAvatar", user.avatar)
            }
        }

    private enum class StageOutcome { SAVED, HANDLED, BRIDGE_UNAVAILABLE, FALLBACK_TO_WORKER }

    /**
     * Downloads public CDN bytes inside X's foreground process and streams them into XBlocker's
     * staging file via ModuleProvider.openFile, then commits locally into DCIM/X/. This avoids
     * OEM background freezers (e.g. ColorOS HANS) killing XBlocker's sockets mid-download and
     * automatically shares X's per-app VPN/proxy routing.
     */
    private fun downloadStagedInHost(
        media: HostMediaSelection.Media,
        requestBundle: Bundle,
        fallbackDestination: String,
        silent: Boolean = false,
        quietNotification: Boolean = false,
        summaryCount: Int = 1,
    ): StageOutcome {
        val providerUri = Uri.parse(BRIDGE_URI)
        val prepare = try {
            context.contentResolver.call(providerUri, "prepareMediaDownload", null, requestBundle)
        } catch (e: IllegalArgumentException) {
            if (e.message?.contains("Unknown bridge operation") == true) return StageOutcome.FALLBACK_TO_WORKER
            return StageOutcome.BRIDGE_UNAVAILABLE
        } catch (_: Throwable) {
            return StageOutcome.BRIDGE_UNAVAILABLE
        } ?: return StageOutcome.BRIDGE_UNAVAILABLE
        if (!prepare.getBoolean("ready", false)) {
            val detail = prepare.getString("message").orEmpty()
            if (!silent) toast(if (chinese()) "无法下载媒体：$detail" else "Cannot download media: $detail")
            return StageOutcome.HANDLED
        }
        val token = prepare.getString("token").orEmpty()
        val stagingUri = prepare.getString("stagingUri")?.let(Uri::parse) ?: return StageOutcome.FALLBACK_TO_WORKER
        val destination = prepare.getString("destination")?.takeIf { it.isNotEmpty() } ?: fallbackDestination
        val pendingToast = if (!silent) Runnable {
            showToast(if (chinese()) "正在下载，保存到 $destination" else "Downloading to $destination", Toast.LENGTH_SHORT)
        } else null
        if (pendingToast != null) main.postDelayed(pendingToast, 700L)
        var downloadedMime: String? = null
        var lastError: Throwable? = null
        var rateLimited = false
        var httpFailureCode = 0
        try {
            val kind = MediaDownloadPolicy.kind(media.type)
            for (attempt in 0..2) {
                var connection: HttpsURLConnection? = null
                try {
                    var target = MediaDownloadPolicy.validateUrl(media.url, kind)
                    var redirects = 0
                    while (true) {
                        val conn = target.toURL().openConnection() as HttpsURLConnection
                        connection = conn
                        conn.instanceFollowRedirects = false
                        conn.connectTimeout = 15_000
                        conn.readTimeout = 30_000
                        conn.setRequestProperty("Accept-Encoding", "identity")
                        conn.setRequestProperty("User-Agent", "XBlocker-MediaDownload")
                        val code = conn.responseCode
                        if (code in setOf(301, 302, 303, 307, 308)) {
                            require(redirects++ < 5) { "Too many media redirects" }
                            val location = conn.getHeaderField("Location") ?: throw IOException("Missing redirect target")
                            val next: URI = target.resolve(location)
                            target = MediaDownloadPolicy.validateUrl(next.toASCIIString(), kind)
                            conn.disconnect()
                            connection = null
                            continue
                        }
                        if (code != HttpsURLConnection.HTTP_OK) {
                            httpFailureCode = code
                            if (code == 429) rateLimited = true
                            throw IOException("HTTP $code")
                        }
                        break
                    }
                    val conn = requireNotNull(connection)
                    val mime = MediaDownloadPolicy.contentType(conn.contentType, kind)
                    val length = conn.contentLengthLong
                    require(length <= kind.maxBytes) { "Media exceeds download size limit" }
                    BufferedInputStream(conn.inputStream).use { input ->
                        val header = ByteArray(12)
                        var count = 0
                        while (count < header.size) {
                            val read = input.read(header, count, header.size - count)
                            if (read < 0) break
                            count += read
                        }
                        MediaDownloadPolicy.verifyHeader(header, count, mime)
                        val pfd = context.contentResolver.openFileDescriptor(stagingUri, "w")
                            ?: throw IOException("Could not open staging file")
                        var total = count.toLong()
                        pfd.use { descriptor ->
                            FileOutputStream(descriptor.fileDescriptor).use { output ->
                                output.write(header, 0, count)
                                val buffer = ByteArray(64 * 1024)
                                while (true) {
                                    val read = input.read(buffer)
                                    if (read < 0) break
                                    total += read
                                    require(total <= kind.maxBytes) { "Media exceeds download size limit" }
                                    output.write(buffer, 0, read)
                                }
                                output.flush()
                            }
                        }
                        require(length < 0 || total == length) { "Incomplete media download" }
                    }
                    downloadedMime = mime
                    lastError = null
                    break
                } catch (e: IOException) {
                    lastError = e
                    val retryable = httpFailureCode == 0 || httpFailureCode == 429 || httpFailureCode >= 500
                    if (retryable && attempt < 2) {
                        httpFailureCode = 0
                        runCatching { Thread.sleep((attempt + 1) * 800L) }
                        continue
                    }
                    break
                } catch (e: Throwable) {
                    lastError = e
                    break
                } finally {
                    connection?.disconnect()
                }
            }
        } finally {
            if (pendingToast != null) main.removeCallbacks(pendingToast)
        }
        if (downloadedMime != null) {
            val commit = runCatching {
                context.contentResolver.call(providerUri, "commitMediaDownload", null, Bundle().apply {
                    putString("token", token)
                    putString("mime", downloadedMime)
                    putBoolean("quiet", quietNotification)
                    putInt("summaryCount", summaryCount)
                })
            }.getOrNull()
            if (commit?.getBoolean("saved", false) == true) {
                val savedDest = commit.getString("destination")?.takeIf { it.isNotEmpty() } ?: destination
                if (!silent) toast(if (chinese()) "已保存到 $savedDest" else "Saved to $savedDest")
                return StageOutcome.SAVED
            }
            abortStaging(providerUri, token, rateLimited = false, recordFailure = false)
            val reason = commit?.getString("message")?.takeIf { it.isNotEmpty() }
            if (!silent) toast(if (chinese()) "保存失败${reason?.let { "：$it" }.orEmpty()}" else "Save failed${reason?.let { ": $it" }.orEmpty()}")
            return StageOutcome.HANDLED
        }
        val shouldFallback = (lastError is IOException && httpFailureCode !in 400..499) || lastError is SecurityException
        if (io.github.xblocker.BuildConfig.DEBUG) bridge.log(
            "XBlocker.Media: staged download failed fallback=$shouldFallback error=${lastError?.javaClass?.simpleName}: ${lastError?.message?.take(120)}")
        if (shouldFallback) {
            abortStaging(providerUri, token, rateLimited = false, recordFailure = false)
            return StageOutcome.FALLBACK_TO_WORKER
        }
        abortStaging(providerUri, token, rateLimited = rateLimited, recordFailure = true)
        val message = lastError?.message?.take(120) ?: lastError?.javaClass?.simpleName ?: "unknown"
        if (!silent) toast(if (chinese()) "媒体下载失败：$message" else "Media download failed: $message")
        return StageOutcome.HANDLED
    }

    private fun abortStaging(bridge: Uri, token: String, rateLimited: Boolean, recordFailure: Boolean) {
        runCatching {
            context.contentResolver.call(bridge, "abortMediaDownload", null, Bundle().apply {
                putString("token", token)
                putBoolean("rateLimited", rateLimited)
                putBoolean("recordFailure", recordFailure)
            })
        }
    }

    private fun enqueueInModuleWorker(requestBundle: Bundle, destination: String, silent: Boolean = false): Boolean {
        val result = runCatching {
            context.contentResolver.call(Uri.parse(BRIDGE_URI), "downloadMedia", null, requestBundle)
        }.getOrNull()
        val queued = result?.getBoolean("queued") == true
        if (!silent) {
            toast(if (queued) {
                if (chinese()) "已加入下载，保存到 $destination" else "Download queued for $destination"
            } else if (chinese()) "无法开始下载，请打开 XBlocker 后重试" else "Could not start download; open XBlocker and retry")
        }
        return queued
    }

    private fun toastNoMedia() {
        toast(if (chinese()) "当前媒体没有可下载的图片或 MP4" else "No downloadable image or MP4 for this media")
    }
    private fun label(video: Boolean) = if (chinese()) { if (video) "下载视频" else "下载图片" } else { if (video) "Download video" else "Download image" }
    private fun labelSaveAll(count: Int) = if (chinese()) "保存全部 ($count)" else "Save all ($count)"
    private fun toast(text: String, duration: Int = Toast.LENGTH_LONG) { main.post { showToast(text, duration) } }
    private fun showToast(text: String, duration: Int) {
        activeToast?.cancel()
        activeToast = Toast.makeText(context, text, duration).also { it.show() }
    }
    private fun chinese() = context.resources.configuration.locales[0].language == "zh"
    private fun logOnce(error: Throwable) { if (!loggedError) { loggedError = true; bridge.log("XBlocker.Media: menu skipped: ${error.javaClass.simpleName}") } }
    private fun hook(method: Method, action: (BeforeCall) -> Unit) {
        bridge.hookBefore(method) { p -> runCatching { action(p) }.onFailure(::logOnce) }
    }
    private fun hookAfter(method: Method, action: (AfterCall) -> Unit) {
        bridge.hookAfter(method) { p -> runCatching { action(p) }.onFailure(::logOnce) }
    }
    private companion object {
        const val ACTION = "io.github.bileizhen.xblocker.DOWNLOAD_MEDIA"
        const val ACTION_ALL = "io.github.bileizhen.xblocker.DOWNLOAD_ALL_MEDIA"
        const val BRIDGE_URI = "content://io.github.bileizhen.xblocker.bridge"
    }
}
