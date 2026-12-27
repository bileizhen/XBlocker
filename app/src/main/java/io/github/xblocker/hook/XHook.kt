package io.github.xblocker.hook

import android.app.Application
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Process
import dalvik.system.DexFile
import io.github.xblocker.BuildConfig
import io.github.xblocker.core.GraphQlResponseFilter
import io.github.xblocker.core.ReplayInput
import io.github.xblocker.core.RuleEngine
import io.github.xblocker.core.TimelineFilter
import io.github.xblocker.data.PullSyncProtocol
import io.github.xblocker.data.SyncMode
import org.json.JSONArray
import org.json.JSONObject
import java.io.InputStream
import java.lang.reflect.Executable
import java.lang.reflect.Modifier
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Legacy marker broadcast: ONLY sent when the user explicitly opts into `SyncMode.LIVE_REPORT`.
 * Zero-background modes (`ON_OPEN`, `SILENT`) and system-side hooks NEVER wake XBlocker via broadcasts.
 */
private const val MARKER_ACTION = "io.github.bileizhen.xblocker.MARKER"
private const val MODULE_PACKAGE = "io.github.bileizhen.xblocker"

private fun sendLiveReportMarker(context: Context, version: String, payload: JSONObject) {
    runCatching {
        context.sendBroadcast(
            Intent(MARKER_ACTION).setPackage(MODULE_PACKAGE).putExtra(
                "json",
                payload.put("pid", Process.myPid()).put("version", version).toString(),
            ),
        )
    }
}

internal object XHook {
    private val started = AtomicBoolean(false)
    private val pullReceiverRegistered = AtomicBoolean(false)

    fun handlePackage(bridge: HookBridge, packageName: String, classLoader: ClassLoader, processName: String) {
        if (packageName in OplusFluidCloudHook.TARGET_PACKAGES) {
            runCatching { OplusFluidCloudHook.install(bridge, packageName, classLoader) }
                .onFailure {
                    bridge.log("XBlocker.FluidCloud: initialization failed: ${it.javaClass.simpleName}")
                }
        }
        if (packageName == "com.android.systemui" && processName == packageName) {
            runCatching { XiaomiFocusHook.install(bridge, classLoader) }.onFailure {
                bridge.log("XBlocker.Focus: initialization failed: ${it.javaClass.simpleName}")
            }
            return
        }
        if (packageName != "com.twitter.android" || processName != packageName) return

        val runtimeRef = AtomicReference<Runtime?>()

        fun start(app: Application, context: Context) {
            if (!started.compareAndSet(false, true)) return
            runCatching {
                val rt = Runtime(bridge, context, app, classLoader)
                runtimeRef.set(rt)
                rt.start()
            }.onFailure {
                bridge.log("XBlocker: initialization failed: ${it.javaClass.simpleName}")
            }
        }

        fun registerPullReceiverOnce(app: Application) {
            val rt = runtimeRef.get() ?: return
            if (!pullReceiverRegistered.compareAndSet(false, true)) return
            runCatching { rt.registerPullReceiver(app) }.onFailure {
                pullReceiverRegistered.set(false)
                bridge.log("XBlocker.PullSync: receiver registration failed: ${it.javaClass.simpleName}")
            }
        }

        val attachMethod = Reflect.declaredMethod(Application::class.java, "attach", Context::class.java)
        bridge.hookAfter(attachMethod) { p ->
            val app = p.thisObject as? Application ?: return@hookAfter
            val ctx = p.arg(0) as? Context ?: return@hookAfter
            start(app, ctx)
        }

        // Register dynamic PullSyncReceiver strictly inside Application.onCreate()
        // (NEVER inside Application.attach() where applicationContext is still null).
        val onCreateMethod = Reflect.declaredMethod(Application::class.java, "onCreate")
        bridge.hookAfter(onCreateMethod) { p ->
            val app = p.thisObject as? Application ?: return@hookAfter
            registerPullReceiverOnce(app)
        }

        // Some embedded loaders deliver loadPackage after the host has already attached / created.
        if (BuildConfig.FPA_COMPAT) {
            Reflect.currentApplication()
                ?.takeIf { it.packageName == packageName && it.baseContext != null }
                ?.let { app ->
                    start(app, app.baseContext)
                    if (app.applicationContext != null) {
                        registerPullReceiverOnce(app)
                    }
                }
        }
    }

    private class Runtime(
        private val hookBridge: HookBridge,
        private val context: Context,
        private val app: Application,
        private val loader: ClassLoader,
    ) {
        private val providerUri = Uri.parse("content://io.github.bileizhen.xblocker.bridge")
        private val responses = AtomicLong()
        private val seen = AtomicLong()
        private val filtered = AtomicLong()
        private val depth = ThreadLocal.withInitial { 0 }
        private val stats = io.github.xblocker.core.FilterStats()
        @Volatile private var filter: TimelineFilter? = null
        @Volatile private var enabled = false
        @Volatile private var blockPromoted = false
        @Volatile private var nativeStatus = false
        @Volatile private var focusStatus = false
        @Volatile private var profileDownloadIncludeReposts = false
        @Volatile private var syncMode: SyncMode = SyncMode.ON_OPEN
        @Volatile private var runtimeReady = false
        @Volatile private var mediaDownload: MediaDownloadHook? = null
        @Volatile private var sspAds: SspAdHook? = null
        @Volatile private var error = ""
        private var hooks = 0
        private var adapter = ""
        private var scanReport: DexKitScanReport? = null
        private val sspSlotLedger = SspSlotLedger()
        private val sspBlocked = AtomicLong()
        private val resumed = AtomicInteger()
        private val hostVersionName: String by lazy {
            runCatching { context.packageManager.getPackageInfo(context.packageName, 0).versionName.orEmpty() }
                .getOrDefault("")
        }

        private val hostConfig = HostConfigCache(context) { hookBridge.log(it) }
        private val savedMediaStorage = AndroidAtomicFileStorage(RemoteConfigLoader.savedMediaCacheFile(context))
        private val localSpool = LocalSpool(context) { hookBridge.log(it) }

        // Dedicated X-local Live Capsule scheduler (ZERO IPC to XBlocker).
        private val capsuleScheduler = CapsuleScheduler(
            isForeground = { resumed.get() > 0 },
            isFluidEnabled = { nativeStatus },
            isFocusEnabled = { focusStatus },
            buildReport = { fg, nowWallMs -> buildCapsuleReport(fg, nowWallMs) },
            publisher = { fluid, focus, report -> publishStatus(fluid, focus, report) },
        )

        private val remoteConfigLoader = RemoteConfigLoader(
            remoteSource = HookBridgeRemoteConfigSource(hookBridge),
            hostConfig = hostConfig,
            savedMediaStorage = savedMediaStorage,
            builtInKeywordsProvider = { EmbeddedModule.keywordsOrNull(context, hookBridge.moduleApkPath) },
            isFpaCompat = BuildConfig.FPA_COMPAT,
            onConfigApplied = ::onConfigApplied,
            onSavedMediaUpdated = { raw -> mediaDownload?.onSavedMediaIdsUpdated(raw) },
            onLog = { hookBridge.log(it) },
        )

        // Optional LIVE_REPORT executor (used ONLY when SyncMode.LIVE_REPORT is explicitly selected).
        private val liveReportLock = Any()
        private var liveReportFuture: ScheduledFuture<*>? = null
        private val liveReportFgTicket = AtomicLong()
        private var lastLiveBridgeLog = 0L
        private val liveReportExecutor by lazy {
            Executors.newSingleThreadScheduledExecutor { r ->
                Thread(r, "XBlocker-live-report").apply { isDaemon = true }
            }
        }

        fun start() {
            // 1. Zero-wakeup 3-tier config load (L0 -> L2 -> L3; FPA first-boot provider fetch runs asynchronously if L2 is absent).
            val fpaFirstBoot: (() -> String?)? = if (BuildConfig.FPA_COMPAT) {
                {
                    runCatching {
                        context.contentResolver.call(providerUri, "snapshot", null, null)?.getString("json")
                    }.getOrNull()
                }
            } else {
                null
            }
            val initialConfig = runCatching { remoteConfigLoader.initialize(fpaFirstBoot) }
                .onFailure { hookBridge.log("XBlocker: configuration load error: ${it.javaClass.simpleName}") }
                .getOrNull()
            if (initialConfig?.isSyntheticL3 == true) {
                hookBridge.log("XBlocker: L3 built-in fallback active (rules=${filter?.ruleCount ?: 0})")
            }

            // 2. Install SSP hook before Application.attach returns so first-page requests cannot race.
            runCatching {
                SspAdHook(hookBridge, context, loader, { SspSlotPolicy.enabled(enabled, blockPromoted) }) { id ->
                    if (sspSlotLedger.record(id)) {
                        sspBlocked.incrementAndGet()
                        filtered.incrementAndGet()
                        stats.promoted.incrementAndGet()
                        stats.blocked.incrementAndGet()
                        localSpool.record(
                            id = "ssp:$id",
                            handle = "",
                            reason = "视频广告",
                            rule = "SSP:immersive-slot",
                            category = "视频广告",
                        )
                        capsuleScheduler.onBlockedCountChanged()
                    }
                }.also { sspAds = it }.install()
            }.onFailure { hookBridge.log("XBlocker.SSP: initialization skipped: ${it.javaClass.simpleName}") }

            // 3. Install media download & zero-wakeup saved badge hooks on a daemon thread.
            Thread({
                runCatching {
                    val hook = MediaDownloadHook(
                        bridge = hookBridge,
                        context = context,
                        app = app,
                        loader = loader,
                        profileIncludeReposts = { profileDownloadIncludeReposts },
                        savedMediaIdsProvider = { remoteConfigLoader.loadSavedMediaIds(forceRemote = false) },
                        postDownloadIdsProvider = ::fetchSavedMediaIdsAfterUserDownload,
                        localSavedMediaWriter = { content -> remoteConfigLoader.saveLocalSavedMediaIdsAsync(content) },
                    ).also { mediaDownload = it }
                    hook.install()
                    // Replay any saved-media update received from L0/RemotePreferences while DexKit
                    // media scan was running (before MediaDownloadHook finished assigning savedBadge).
                    remoteConfigLoader.cachedSavedMediaIds()?.let { hook.onSavedMediaIdsUpdated(it) }
                }.onFailure { hookBridge.log("XBlocker.Media: initialization skipped: ${it.javaClass.simpleName}") }
            }, "XBlocker-media-scan").apply { isDaemon = true }.start()

            // 4. Activity lifecycle: drives X-local capsules, L0 self-heal on resume, and spool flush on background.
            app.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
                override fun onActivityResumed(activity: android.app.Activity) {
                    if (resumed.incrementAndGet() == 1) {
                        capsuleScheduler.onForegroundEntered()
                        remoteConfigLoader.onForegroundResume()
                        if (syncMode == SyncMode.LIVE_REPORT) scheduleLiveReportSoon()
                    }
                }

                override fun onActivityPaused(activity: android.app.Activity) {
                    if (resumed.decrementAndGet() == 0) {
                        capsuleScheduler.onForegroundExited()
                        localSpool.flushAsync()
                        if (syncMode == SyncMode.LIVE_REPORT) scheduleLiveReportSoon()
                    }
                }

                override fun onActivityStarted(activity: android.app.Activity) {}
                override fun onActivityStopped(activity: android.app.Activity) {}
                override fun onActivityCreated(activity: android.app.Activity, savedInstanceState: Bundle?) {}
                override fun onActivitySaveInstanceState(activity: android.app.Activity, outState: Bundle) {}
                override fun onActivityDestroyed(activity: android.app.Activity) {}
            })

            // 5. Hook network / parser entrypoints.
            if (runCatching { installNetwork() }.isFailure) {
                runCatching { installJackson() }.onFailure {
                    error = "数据入口初始化失败：${it.javaClass.simpleName}"
                }
            }
            if (hooks == 0 && error.isEmpty()) error = "未找到兼容的数据入口，需要适配此 X 版本"
            runtimeReady = true
            localSpool.updateDiagnostics(buildDiagnosticsJson())

            hookBridge.log(
                "XBlocker: adapter=$adapter hooks=$hooks source=${remoteConfigLoader.currentConfigSource()} " +
                    "rev=${remoteConfigLoader.currentConfigRevision()} mode=${syncMode.wireValue}",
            )

            // 6. Start optional relaxed 30s LIVE_REPORT loop ONLY if SyncMode.LIVE_REPORT is active.
            if (syncMode == SyncMode.LIVE_REPORT) {
                updateLiveReportSchedule(SyncMode.LIVE_REPORT)
                liveReportExecutor.execute {
                    sendLiveReportMarker(
                        context,
                        hostVersionName,
                        JSONObject()
                            .put("phase", "started")
                            .put("hooks", hooks)
                            .put("adapter", adapter)
                            .put("error", error)
                            .put("moduleVersion", BuildConfig.VERSION_NAME)
                            .put("moduleCode", BuildConfig.VERSION_CODE)
                            .put("scanReport", scanReport?.toJson()),
                    )
                }
            }
        }

        fun registerPullReceiver(application: Application) {
            val targetContext = application.applicationContext ?: application
            val receiver = PullSyncReceiver(
                syncModeProvider = { syncMode },
                pullSecretProvider = { remoteConfigLoader.pullSecret() },
                spool = localSpool,
                diagnosticsProvider = ::buildDiagnosticsJson,
                onFreshSnapshot = { snapshotJson ->
                    remoteConfigLoader.applyExternalSnapshot(
                        rawSnapshot = snapshotJson,
                        source = HostConfigCache.SOURCE_PULL_SYNC,
                        persistToCache = true,
                    )
                },
                onFallbackProviderReport = {
                    syncOnceViaProvider(fetchSnapshot = !hookBridge.supportsRemoteConfig, emitMarkerOnFailure = false)
                },
                onLog = { hookBridge.log(it) },
            )
            val filter = IntentFilter(PullSyncProtocol.ACTION_PULL_SYNC)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                targetContext.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
            } else {
                @Suppress("UnspecifiedRegisterReceiverFlag")
                targetContext.registerReceiver(receiver, filter)
            }
        }

        private fun onConfigApplied(config: ResolvedConfig) {
            filter = TimelineFilter(RuleEngine(config.settings, config.effectiveCloud), stats)
            enabled = config.settings.enabled
            blockPromoted = config.settings.blockPromoted
            nativeStatus = config.fluidCloud
            focusStatus = config.focusNotification
            profileDownloadIncludeReposts = config.profileDownloadIncludeReposts
            val previousMode = syncMode
            syncMode = config.syncMode
            localSpool.setSilentMode(config.syncMode == SyncMode.SILENT)
            if (runtimeReady && previousMode != config.syncMode) {
                updateLiveReportSchedule(config.syncMode)
            }
            capsuleScheduler.onConfigChanged()
        }

        private fun updateLiveReportSchedule(mode: SyncMode) {
            synchronized(liveReportLock) {
                if (mode == SyncMode.LIVE_REPORT) {
                    if (liveReportFuture == null || liveReportFuture!!.isCancelled || liveReportFuture!!.isDone) {
                        liveReportFuture = liveReportExecutor.scheduleWithFixedDelay(
                            { liveReportTick() },
                            LIVE_REPORT_INITIAL_DELAY_SEC,
                            LIVE_REPORT_INTERVAL_SEC,
                            TimeUnit.SECONDS,
                        )
                    }
                } else {
                    liveReportFuture?.cancel(false)
                    liveReportFuture = null
                }
            }
        }

        private fun scheduleLiveReportSoon() {
            val ticket = liveReportFgTicket.incrementAndGet()
            runCatching {
                liveReportExecutor.schedule(
                    {
                        if (syncMode == SyncMode.LIVE_REPORT && liveReportFgTicket.get() == ticket) {
                            liveReportTick()
                        }
                    },
                    400L,
                    TimeUnit.MILLISECONDS,
                )
            }
        }

        private fun liveReportTick() {
            if (syncMode != SyncMode.LIVE_REPORT) {
                updateLiveReportSchedule(syncMode)
                return
            }
            val ok = syncOnceViaProvider(fetchSnapshot = true, emitMarkerOnFailure = true)
            if (ok && !hookBridge.supportsRemoteConfig) {
                mediaDownload?.refreshSavedMediaAfterDownload()
            }
        }

        /**
         * Drains spool chunks (and optionally fetches a fresh config snapshot) via `ModuleProvider`.
         * Used ONLY in `SyncMode.LIVE_REPORT` OR as the API < 34 PullSync fallback while XBlocker
         * is already foreground.
         */
        private fun syncOnceViaProvider(fetchSnapshot: Boolean, emitMarkerOnFailure: Boolean): Boolean {
            return try {
                if (fetchSnapshot) {
                    val snapshot = context.contentResolver.call(providerUri, "snapshot", null, null)?.getString("json")
                    if (!snapshot.isNullOrBlank()) {
                        remoteConfigLoader.applyExternalSnapshot(
                            rawSnapshot = snapshot,
                            source = HostConfigCache.SOURCE_PROVIDER,
                            persistToCache = true,
                        )
                    }
                }
                val chunks = localSpool.buildChunks(buildDiagnosticsJson())
                for (chunk in chunks) {
                    checkNotNull(
                        context.contentResolver.call(
                            providerUri,
                            "report",
                            null,
                            Bundle().apply { putString("json", chunk.json) },
                        ),
                    ) { "ModuleProvider unreachable" }
                    if (chunk.maxSeq > 0L) {
                        localSpool.ackUpTo(chunk.maxSeq)
                    }
                }
                true
            } catch (e: Exception) {
                if (emitMarkerOnFailure && syncMode == SyncMode.LIVE_REPORT) {
                    val now = System.currentTimeMillis()
                    if (now - lastLiveBridgeLog > 60_000L) {
                        lastLiveBridgeLog = now
                        hookBridge.log("XBlocker: live-report bridge unavailable: ${e.javaClass.simpleName}")
                        sendLiveReportMarker(
                            context,
                            hostVersionName,
                            JSONObject()
                                .put("phase", "bridge-failed")
                                .put("fallback", remoteConfigLoader.hasUserConfig())
                                .put("error", "${e.javaClass.simpleName}: ${e.message?.take(160)}"),
                        )
                    }
                }
                false
            }
        }

        /**
         * Called ONLY after an explicit user-initiated media download (or in LIVE_REPORT without L0).
         * Uses L0 remote file when available (zero wakeup), falling back to `ModuleProvider` only
         * when `!hookBridge.supportsRemoteConfig`.
         */
        private fun fetchSavedMediaIdsAfterUserDownload(): String? {
            if (hookBridge.supportsRemoteConfig) {
                return remoteConfigLoader.loadSavedMediaIds(forceRemote = true)
            }
            return runCatching {
                context.contentResolver.call(providerUri, "savedMediaIds", null, null)?.getString("ids")
            }.getOrNull() ?: remoteConfigLoader.readLocalSavedMediaIds()
        }

        private fun installNetwork() {
            val responseFilter = GraphQlResponseFilter(loader) { input, operation -> transform(input, operation) }
            val resolution = DexKitLocator.resolve(context, loader)
            scanReport = resolution.report
            val method = checkNotNull(resolution.method) { resolution.report.details }
            hookBridge.hookAfter(method) { p ->
                if (!enabled || ProfileMediaFetchGuard.isActive()) return@hookAfter
                val original = p.result ?: return@hookAfter
                try {
                    p.setResult(responseFilter.filter(original))
                } catch (e: Exception) {
                    error = "过滤已跳过：${e.javaClass.simpleName}"
                }
            }
            hooks++
            adapter = "okhttp3/GraphQL"
        }

        private fun installJackson() {
            val names = linkedSetOf("com.fasterxml.jackson.core.JsonFactory", "com.fasterxml.jackson.core.e")
            // Only inspect the small Jackson core namespace; do not load every application class.
            runCatching {
                @Suppress("DEPRECATION")
                val dex = DexFile(context.applicationInfo.sourceDir)
                try {
                    dex.entries().asSequence()
                        .filter { it.startsWith("com.fasterxml.jackson.core.") && !it.substringAfter("com.fasterxml.jackson.core.").contains('.') }
                        .forEach(names::add)
                } finally {
                    dex.close()
                }
            }
            for (name in names) {
                val cls = Reflect.findClassIfExists(name, loader) ?: continue
                // All parser-construction overloads are candidates: the class itself is
                // identified by having both the 1-arg InputStream and byte[] factories.
                val factories = cls.declaredMethods.filter { m ->
                    !Modifier.isAbstract(m.modifiers) &&
                        m.parameterTypes.size == 1 && m.parameterTypes[0] in setOf(InputStream::class.java, ByteArray::class.java) &&
                        m.returnType.name.startsWith("com.fasterxml.jackson.core.")
                }
                if (factories.none { it.parameterTypes[0] == InputStream::class.java } ||
                    factories.none { it.parameterTypes[0] == ByteArray::class.java }
                ) continue
                val textParams = setOf(InputStream::class.java, ByteArray::class.java, String::class.java, CharArray::class.java, java.io.Reader::class.java)
                val methods = cls.declaredMethods.filter { m ->
                    val ps = m.parameterTypes
                    !Modifier.isAbstract(m.modifiers) &&
                        (ps.size == 1 && ps[0] in textParams || ps.size == 3 && ps[0] == ByteArray::class.java &&
                            ps[1] == Int::class.javaPrimitiveType && ps[2] == Int::class.javaPrimitiveType) &&
                        m.returnType.name.startsWith("com.fasterxml.jackson.core.")
                }
                for (method in methods) {
                    hookTextEntry(method)
                    hooks++
                }
                adapter = name
                break
            }
            // Retained as a parser fallback for clients using generated LoganSquare mappers.
            runCatching {
                val mapper = Reflect.findClassIfExists("com.bluelinelabs.logansquare.JsonMapper", loader) ?: return@runCatching
                val overloads = mapper.declaredMethods.filter { m ->
                    !Modifier.isAbstract(m.modifiers) &&
                        m.name in setOf("parse", "parseList") && m.parameterTypes.size == 1 &&
                        m.parameterTypes[0] in setOf(InputStream::class.java, ByteArray::class.java, String::class.java, CharArray::class.java)
                }
                for (method in overloads) {
                    hookTextEntry(method)
                    hooks++
                }
                if (overloads.isNotEmpty() && adapter.isEmpty()) adapter = "com.bluelinelabs.logansquare.JsonMapper"
            }
        }

        /** Rewrites the text payload of a hooked parse entry before the host consumes it. */
        private fun hookTextEntry(method: Executable) {
            hookBridge.hookBeforeAfter(
                method,
                onBefore = { p ->
                    if (!enabled || (depth.get() ?: 0) > 0) return@hookBeforeAfter false
                    depth.set(1)
                    try {
                        when (val input = p.arg(0)) {
                            is InputStream -> p.setArg(0, ReplayInput.transform(input, ::transform))
                            is ByteArray -> {
                                val offset = (p.argOrNull(1) as? Int) ?: 0
                                val length = (p.argOrNull(2) as? Int) ?: input.size
                                if (length in 1..TimelineFilter.MAX_CHARS && offset >= 0 && offset + length <= input.size) {
                                    val text = String(input, offset, length, Charsets.UTF_8)
                                    if (text.toByteArray(Charsets.UTF_8).contentEquals(input.copyOfRange(offset, offset + length))) {
                                        val transformed = transform(text).toByteArray(Charsets.UTF_8)
                                        p.setArg(0, transformed)
                                        if (p.argCount >= 3) {
                                            p.setArg(1, 0)
                                            p.setArg(2, transformed.size)
                                        }
                                    }
                                }
                            }
                            is String -> p.setArg(0, transform(input))
                            is CharArray -> if (input.size <= TimelineFilter.MAX_CHARS) {
                                p.setArg(0, transform(String(input)).toCharArray())
                            }
                            else -> Unit
                        }
                    } catch (e: Exception) {
                        error = "过滤已跳过：${e.javaClass.simpleName}"
                    }
                    true
                },
                onAfter = { _, owned ->
                    if (owned == true) depth.set(0)
                },
            )
        }

        private fun transform(input: String): String = transform(input, null)

        private fun transform(input: String, operation: String?): String {
            responses.incrementAndGet()
            val result = filter?.filter(input, operation) ?: return input
            if (result.recognized) seen.incrementAndGet()
            filtered.addAndGet(result.events.size.toLong())
            if (result.events.isNotEmpty()) {
                result.events.forEach { event ->
                    val ssp = event.category == "视频广告"
                    if (ssp && !sspSlotLedger.record(event.id)) return@forEach
                    if (ssp) sspBlocked.incrementAndGet()
                    localSpool.record(
                        id = if (ssp) "ssp:${event.id}" else event.id,
                        handle = event.handle,
                        reason = event.reason,
                        rule = event.rule,
                        category = event.category,
                    )
                }
                capsuleScheduler.onBlockedCountChanged()
            }
            return result.json
        }

        private fun buildDiagnosticsJson(): JSONObject {
            val report = JSONObject()
                .put("hooks", hooks)
                .put("adapter", adapter)
                .put("pid", Process.myPid())
                .put("moduleVersion", BuildConfig.VERSION_NAME)
                .put("moduleCode", BuildConfig.VERSION_CODE)
                .put("loadingMode", if (BuildConfig.FPA_COMPAT) "fpa-embedded" else "lsposed")
                .put("scanReport", scanReport?.toJson())
                .put("mediaDownload", mediaDownload?.status ?: "unavailable")
                .put("mediaScan", mediaDownload?.scanReport)
                .put("sspAds", sspAds?.status ?: "scanning")
                .put("sspScan", sspAds?.scanReport)
                .put("sspPolicyCalls", sspAds?.policyCalls?.get() ?: 0)
                .put("sspSlots", sspAds?.slots?.get() ?: 0)
                .put("sspBlocked", sspBlocked.get())
                .put("version", hostVersionName)
                .put("fg", resumed.get() > 0)
                .put("lastSeen", System.currentTimeMillis())
                .put("seen", seen.get())
                .put("responses", responses.get())
                .put("filtered", filtered.get())
                .put("error", error)
                .put("rules", filter?.ruleCount ?: 0)
                .put("rejected", filter?.rejectedCount ?: 0)
                .put("configRevision", remoteConfigLoader.currentConfigRevision())
                .put("configSource", remoteConfigLoader.currentConfigSource())
                .put("probe", JSONArray())
                .put("fp", JSONArray(stats.fingerprint.toList().sorted()))
                .put("xOwned", capsuleScheduler.lastPublishSucceeded)
            stats.toMap().forEach { (key, value) -> report.put(key, value) }
            return report
        }

        private fun buildCapsuleReport(foreground: Boolean, nowWallMs: Long): JSONObject {
            val report = JSONObject()
                .put("fg", foreground)
                .put("lastSeen", nowWallMs)
            stats.toMap().forEach { (key, value) -> report.put(key, value) }
            return report
        }

        /** Publish from X's process so clearing the XBlocker task cannot remove the live capsule. */
        private fun publishStatus(fluidEnabled: Boolean, focusEnabled: Boolean, report: JSONObject): Boolean =
            runCatching {
                if (fluidEnabled) {
                    io.github.xblocker.fluid.FluidStatus.ensureChannels(context)
                    check(io.github.xblocker.fluid.FluidStatus.onDiagnostics(context, report))
                } else {
                    context.getSystemService(android.app.NotificationManager::class.java)
                        ?.cancel(io.github.xblocker.fluid.FluidStatus.CAPSULE_ID)
                }
                if (focusEnabled) {
                    io.github.xblocker.fluid.FocusStatus.ensureChannels(context)
                    check(io.github.xblocker.fluid.FocusStatus.onDiagnostics(context, report))
                } else {
                    context.getSystemService(android.app.NotificationManager::class.java)
                        ?.cancel(io.github.xblocker.fluid.FocusStatus.NOTIFICATION_ID)
                }
                true
            }.getOrElse {
                hookBridge.log("XBlocker.Fluid: X process notification failed: ${it.javaClass.simpleName}")
                false
            }

        private companion object {
            const val LIVE_REPORT_INITIAL_DELAY_SEC = 2L
            const val LIVE_REPORT_INTERVAL_SEC = 30L
        }
    }
}
