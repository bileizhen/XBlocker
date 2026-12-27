package io.github.xblocker.hook

import android.os.SystemClock
import org.json.JSONObject
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * Dedicated X-local scheduler for Fluid Cloud & Focus Status live capsules.
 *
 * Completely decoupled from `ModuleProvider` / telemetry reporting: performs ZERO IPC to
 * XBlocker so capsules stay live even when XBlocker is dead, swiped, or frozen.
 *
 * Timing contract:
 * - Foreground enter (`resumed: 0 -> 1`): 200ms debounce before publishing + 8s keepalive loop
 *   (comfortably inside `FluidStatus.REPORT_TIMEOUT_MS = 12_000L`).
 * - Foreground exit (`resumed: 1 -> 0`): 400ms debounce before cancelling + stop keepalive.
 * - Blocked count increments while foreground: throttled (~1s) refresh.
 */
internal class CapsuleScheduler(
    private val isForeground: () -> Boolean,
    private val isFluidEnabled: () -> Boolean,
    private val isFocusEnabled: () -> Boolean,
    private val buildReport: (foreground: Boolean, nowWallMs: Long) -> JSONObject,
    private val publisher: (fluidEnabled: Boolean, focusEnabled: Boolean, report: JSONObject) -> Boolean,
    private val elapsedClockMs: () -> Long = { SystemClock.elapsedRealtime() },
    private val wallClockMs: () -> Long = { System.currentTimeMillis() },
    private val executor: ScheduledExecutorService = defaultExecutor(),
) {
    private val lock = Any()
    private var pendingTransition: ScheduledFuture<*>? = null
    private var keepaliveTask: ScheduledFuture<*>? = null
    private var counterTask: ScheduledFuture<*>? = null
    private var lastPublishElapsedMs: Long = Long.MIN_VALUE / 4
    private var wasPublished: Boolean = false
    @Volatile var lastPublishSucceeded: Boolean = true
        private set

    fun onForegroundEntered() {
        synchronized(lock) {
            pendingTransition?.cancel(false)
            pendingTransition = runCatching {
                executor.schedule({
                    if (!isForeground()) return@schedule
                    if (isFluidEnabled() || isFocusEnabled()) {
                        publishNow(foreground = true)
                        ensureKeepaliveLocked()
                    } else if (wasPublished) {
                        publishNow(foreground = false)
                    }
                }, FG_DEBOUNCE_MS, TimeUnit.MILLISECONDS)
            }.getOrNull()
        }
    }

    fun onForegroundExited() {
        synchronized(lock) {
            pendingTransition?.cancel(false)
            counterTask?.cancel(false)
            counterTask = null
            stopKeepaliveLocked()
            pendingTransition = runCatching {
                executor.schedule({
                    if (isForeground()) return@schedule
                    publishNow(foreground = false)
                }, BG_DEBOUNCE_MS, TimeUnit.MILLISECONDS)
            }.getOrNull()
        }
    }

    fun onBlockedCountChanged() {
        if (!isForeground()) return
        if (!isFluidEnabled() && !isFocusEnabled()) return
        synchronized(lock) {
            if (counterTask != null) return
            val elapsed = elapsedClockMs() - lastPublishElapsedMs
            val delayMs = (COUNTER_THROTTLE_MS - elapsed).coerceAtLeast(0L)
            counterTask = runCatching {
                executor.schedule({
                    synchronized(lock) { counterTask = null }
                    if (isForeground() && (isFluidEnabled() || isFocusEnabled())) {
                        publishNow(foreground = true)
                    }
                }, delayMs, TimeUnit.MILLISECONDS)
            }.getOrNull()
        }
    }

    fun onConfigChanged() {
        runCatching {
            executor.execute {
                val active = isFluidEnabled() || isFocusEnabled()
                if (!active) {
                    synchronized(lock) {
                        counterTask?.cancel(false)
                        counterTask = null
                        stopKeepaliveLocked()
                    }
                    if (wasPublished) {
                        publishNow(foreground = false)
                    }
                } else if (isForeground()) {
                    publishNow(foreground = true)
                    synchronized(lock) { ensureKeepaliveLocked() }
                } else {
                    synchronized(lock) { stopKeepaliveLocked() }
                    if (wasPublished) {
                        publishNow(foreground = false)
                    }
                }
            }
        }
    }

    private fun ensureKeepaliveLocked() {
        synchronized(lock) {
            if (keepaliveTask != null && !keepaliveTask!!.isDone) return
            keepaliveTask = runCatching {
                executor.scheduleWithFixedDelay({
                    if (!isForeground() || (!isFluidEnabled() && !isFocusEnabled())) {
                        synchronized(lock) { stopKeepaliveLocked() }
                        if (wasPublished) publishNow(foreground = false)
                        return@scheduleWithFixedDelay
                    }
                    publishNow(foreground = true)
                }, KEEPALIVE_INTERVAL_MS, KEEPALIVE_INTERVAL_MS, TimeUnit.MILLISECONDS)
            }.getOrNull()
        }
    }

    private fun stopKeepaliveLocked() {
        keepaliveTask?.cancel(false)
        keepaliveTask = null
    }

    private fun publishNow(foreground: Boolean) {
        val fluid = isFluidEnabled()
        val focus = isFocusEnabled()
        val report = buildReport(foreground, wallClockMs())
        val ok = runCatching { publisher(fluid, focus, report) }.getOrDefault(false)
        lastPublishSucceeded = ok
        synchronized(lock) {
            lastPublishElapsedMs = elapsedClockMs()
            wasPublished = foreground && (fluid || focus)
        }
    }

    companion object {
        const val FG_DEBOUNCE_MS = 200L
        const val BG_DEBOUNCE_MS = 400L
        const val COUNTER_THROTTLE_MS = 1_000L
        const val KEEPALIVE_INTERVAL_MS = 8_000L

        private fun defaultExecutor(): ScheduledExecutorService =
            Executors.newSingleThreadScheduledExecutor { runnable ->
                Thread(runnable, "XBlocker-capsule").apply { isDaemon = true }
            }
    }
}
