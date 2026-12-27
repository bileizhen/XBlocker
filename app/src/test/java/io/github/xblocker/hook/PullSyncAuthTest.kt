package io.github.xblocker.hook

import io.github.xblocker.BuildConfig
import io.github.xblocker.data.PullSyncProtocol
import io.github.xblocker.data.SyncMode
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.util.PriorityQueue
import java.util.concurrent.AbstractExecutorService
import java.util.concurrent.Callable
import java.util.concurrent.Delayed
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

class PullSyncAuthTest {
    private val secret = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"
    private val nonce = "a1b2c3d4e5f60718293a4b5c6d7e8f90"
    private val pkg = BuildConfig.APPLICATION_ID

    private fun validMac(sentElapsedMs: Long, nonceValue: String = nonce, secretValue: String = secret): String =
        PullSyncProtocol.computeMac(secretValue, PullSyncProtocol.requestMacMessage(sentElapsedMs, nonceValue))

    @Test fun acceptsFreshAuthenticatedRequestOnApi34AndBelow() {
        val sent = 50_000L
        val mac = validMac(sent)

        // API 34+ with matching sentFromPackage + valid HMAC -> USE_BINDER_SINK
        assertEquals(
            PullSyncDecision.USE_BINDER_SINK,
            PullSyncAuth.evaluate(
                syncMode = SyncMode.ON_OPEN,
                sdkInt = 34,
                sentFromPackage = pkg,
                sentElapsedMs = sent,
                nowElapsedMs = sent + 5_000L,
                nonce = nonce,
                mac = mac,
                pullSecret = secret,
                hasSink = true,
                sinkAlive = true,
            ),
        )

        // API 33 with valid HMAC -> USE_BINDER_SINK
        assertEquals(
            PullSyncDecision.USE_BINDER_SINK,
            PullSyncAuth.evaluate(
                syncMode = SyncMode.ON_OPEN,
                sdkInt = 33,
                sentFromPackage = null,
                sentElapsedMs = sent,
                nowElapsedMs = sent + PullSyncProtocol.MAX_TTL_MS,
                nonce = nonce,
                mac = mac,
                pullSecret = secret,
                hasSink = true,
                sinkAlive = true,
            ),
        )

        // Reply MAC verifies cleanly with PullSyncProtocol
        val replyMac = PullSyncProtocol.computeMac(secret, PullSyncProtocol.replyMacMessage(nonce))
        assertTrue(PullSyncProtocol.verifyMac(secret, PullSyncProtocol.replyMacMessage(nonce), replyMac))
        assertFalse(PullSyncProtocol.verifyMac(secret, PullSyncProtocol.replyMacMessage("other-nonce"), replyMac))
    }

    @Test fun rejectsExpiredFutureSkewedSilentDeadSinkOrInvalidMacRequests() {
        val sent = 50_000L
        val mac = validMac(sent)

        // Expired (> 10s TTL) -> REJECT
        assertEquals(
            PullSyncDecision.REJECT,
            PullSyncAuth.evaluate(
                syncMode = SyncMode.ON_OPEN,
                sdkInt = 35,
                sentFromPackage = pkg,
                sentElapsedMs = sent,
                nowElapsedMs = sent + PullSyncProtocol.MAX_TTL_MS + 1L,
                nonce = nonce,
                mac = mac,
                pullSecret = secret,
                hasSink = true,
                sinkAlive = true,
            ),
        )

        // Future skew beyond 2s -> REJECT
        assertEquals(
            PullSyncDecision.REJECT,
            PullSyncAuth.evaluate(
                syncMode = SyncMode.ON_OPEN,
                sdkInt = 35,
                sentFromPackage = pkg,
                sentElapsedMs = sent + PullSyncProtocol.MAX_FUTURE_SKEW_MS + 1L,
                nowElapsedMs = sent,
                nonce = nonce,
                mac = validMac(sent + PullSyncProtocol.MAX_FUTURE_SKEW_MS + 1L),
                pullSecret = secret,
                hasSink = true,
                sinkAlive = true,
            ),
        )

        // Silent mode -> REJECT
        assertEquals(
            PullSyncDecision.REJECT,
            PullSyncAuth.evaluate(
                syncMode = SyncMode.SILENT,
                sdkInt = 35,
                sentFromPackage = pkg,
                sentElapsedMs = sent,
                nowElapsedMs = sent + 100L,
                nonce = nonce,
                mac = mac,
                pullSecret = secret,
                hasSink = true,
                sinkAlive = true,
            ),
        )

        // Missing or dead sink -> REJECT
        assertEquals(
            PullSyncDecision.REJECT,
            PullSyncAuth.evaluate(
                syncMode = SyncMode.ON_OPEN,
                sdkInt = 35,
                sentFromPackage = pkg,
                sentElapsedMs = sent,
                nowElapsedMs = sent + 100L,
                nonce = nonce,
                mac = mac,
                pullSecret = secret,
                hasSink = false,
                sinkAlive = false,
            ),
        )
        assertEquals(
            PullSyncDecision.REJECT,
            PullSyncAuth.evaluate(
                syncMode = SyncMode.ON_OPEN,
                sdkInt = 35,
                sentFromPackage = pkg,
                sentElapsedMs = sent,
                nowElapsedMs = sent + 100L,
                nonce = nonce,
                mac = mac,
                pullSecret = secret,
                hasSink = true,
                sinkAlive = false,
            ),
        )

        // Wrong HMAC or empty HMAC when secret is available -> REJECT
        assertEquals(
            PullSyncDecision.REJECT,
            PullSyncAuth.evaluate(
                syncMode = SyncMode.ON_OPEN,
                sdkInt = 35,
                sentFromPackage = pkg,
                sentElapsedMs = sent,
                nowElapsedMs = sent + 100L,
                nonce = nonce,
                mac = "deadbeef",
                pullSecret = secret,
                hasSink = true,
                sinkAlive = true,
            ),
        )
        assertEquals(
            PullSyncDecision.REJECT,
            PullSyncAuth.evaluate(
                syncMode = SyncMode.ON_OPEN,
                sdkInt = 35,
                sentFromPackage = pkg,
                sentElapsedMs = sent,
                nowElapsedMs = sent + 100L,
                nonce = nonce,
                mac = "",
                pullSecret = secret,
                hasSink = true,
                sinkAlive = true,
            ),
        )
    }

    @Test fun enforcesApi34SentFromPackageAndFallsBackToProviderOnApiBelow34WithoutSecret() {
        val sent = 10_000L
        val mac = validMac(sent)

        // API 34+ with wrong or null sentFromPackage is ALWAYS rejected, even with valid HMAC!
        for (badSender in listOf(null, "", "com.evil.spoof")) {
            assertEquals(
                PullSyncDecision.REJECT,
                PullSyncAuth.evaluate(
                    syncMode = SyncMode.ON_OPEN,
                    sdkInt = 34,
                    sentFromPackage = badSender,
                    sentElapsedMs = sent,
                    nowElapsedMs = sent + 50L,
                    nonce = nonce,
                    mac = mac,
                    pullSecret = secret,
                    hasSink = true,
                    sinkAlive = true,
                ),
            )
        }

        // API 34+ with verified sentFromPackage and empty pullSecret (FPA / pre-first-sync) -> USE_BINDER_SINK
        assertEquals(
            PullSyncDecision.USE_BINDER_SINK,
            PullSyncAuth.evaluate(
                syncMode = SyncMode.ON_OPEN,
                sdkInt = 34,
                sentFromPackage = pkg,
                sentElapsedMs = sent,
                nowElapsedMs = sent + 50L,
                nonce = nonce,
                mac = "",
                pullSecret = "",
                hasSink = true,
                sinkAlive = true,
            ),
        )

        // API < 34 with empty pullSecret MUST NEVER use unauthenticated IBinder sink -> FALLBACK_PROVIDER_REPORT
        assertEquals(
            PullSyncDecision.FALLBACK_PROVIDER_REPORT,
            PullSyncAuth.evaluate(
                syncMode = SyncMode.ON_OPEN,
                sdkInt = 33,
                sentFromPackage = null,
                sentElapsedMs = sent,
                nowElapsedMs = sent + 50L,
                nonce = nonce,
                mac = "",
                pullSecret = "",
                hasSink = true,
                sinkAlive = true,
            ),
        )
    }

    /** Deterministic manual-clock scheduler to verify CapsuleScheduler debounce, throttle & 8s keepalive. */
    private class FakeScheduledExecutor : AbstractExecutorService(), ScheduledExecutorService {
        var nowMs: Long = 1_000L
        private var seq: Long = 0L

        private inner class Task(
            val id: Long,
            var runAtMs: Long,
            val periodMs: Long,
            val runnable: Runnable,
        ) : ScheduledFuture<Unit> {
            var cancelled = false
            var done = false
            override fun compareTo(other: Delayed): Int =
                getDelay(TimeUnit.MILLISECONDS).compareTo(other.getDelay(TimeUnit.MILLISECONDS))
            override fun getDelay(unit: TimeUnit): Long =
                unit.convert((runAtMs - nowMs).coerceAtLeast(0L), TimeUnit.MILLISECONDS)
            override fun cancel(mayInterruptIfRunning: Boolean): Boolean {
                cancelled = true
                done = true
                return true
            }
            override fun isCancelled(): Boolean = cancelled
            override fun isDone(): Boolean = done
            override fun get(): Unit = Unit
            override fun get(timeout: Long, unit: TimeUnit): Unit = Unit
        }

        private val queue = PriorityQueue<Task>(compareBy<Task> { it.runAtMs }.thenBy { it.id })

        fun advanceBy(deltaMs: Long) {
            val target = nowMs + deltaMs
            while (queue.isNotEmpty() && queue.peek()!!.runAtMs <= target) {
                val task = queue.poll()!!
                if (task.cancelled) continue
                nowMs = task.runAtMs
                task.runnable.run()
                if (task.periodMs > 0L && !task.cancelled) {
                    task.runAtMs = nowMs + task.periodMs
                    queue.add(task)
                } else {
                    task.done = true
                }
            }
            nowMs = target
        }

        override fun execute(command: Runnable) {
            queue.add(Task(seq++, nowMs, 0L, command))
        }

        override fun schedule(command: Runnable, delay: Long, unit: TimeUnit): ScheduledFuture<*> =
            Task(seq++, nowMs + unit.toMillis(delay), 0L, command).also { queue.add(it) }

        override fun scheduleWithFixedDelay(command: Runnable, initialDelay: Long, delay: Long, unit: TimeUnit): ScheduledFuture<*> =
            Task(seq++, nowMs + unit.toMillis(initialDelay), unit.toMillis(delay), command).also { queue.add(it) }

        override fun scheduleAtFixedRate(command: Runnable, initialDelay: Long, period: Long, unit: TimeUnit): ScheduledFuture<*> =
            scheduleWithFixedDelay(command, initialDelay, period, unit)

        override fun <V : Any?> schedule(callable: Callable<V>, delay: Long, unit: TimeUnit): ScheduledFuture<V> =
            throw UnsupportedOperationException()

        override fun shutdown() = Unit
        override fun shutdownNow(): MutableList<Runnable> = mutableListOf()
        override fun isShutdown(): Boolean = false
        override fun isTerminated(): Boolean = false
        override fun awaitTermination(timeout: Long, unit: TimeUnit): Boolean = true
    }

    @Test fun capsuleSchedulerDebouncesThrottlesAndRenewsKeepaliveLocally() {
        val fakeExec = FakeScheduledExecutor()
        var foreground = false
        var fluidEnabled = true
        var blocked = 0L
        val published = mutableListOf<Triple<Long, Boolean, Long>>() // (elapsedMs, fg, blocked)

        val scheduler = CapsuleScheduler(
            isForeground = { foreground },
            isFluidEnabled = { fluidEnabled },
            isFocusEnabled = { false },
            buildReport = { fg, wall -> JSONObject().put("fg", fg).put("lastSeen", wall).put("blocked", blocked) },
            publisher = { _, _, report ->
                published += Triple(fakeExec.nowMs, report.getBoolean("fg"), report.getLong("blocked"))
                true
            },
            elapsedClockMs = { fakeExec.nowMs },
            wallClockMs = { fakeExec.nowMs },
            executor = fakeExec,
        )

        // Foreground enter: 200ms debounce
        foreground = true
        scheduler.onForegroundEntered()
        fakeExec.advanceBy(199L)
        assertTrue(published.isEmpty())
        fakeExec.advanceBy(1L)
        assertEquals(1, published.size)
        assertEquals(true, published.last().second)

        // Burst of blocked events within 1s is throttled to 1 refresh at +1000ms
        blocked = 1L
        scheduler.onBlockedCountChanged()
        fakeExec.advanceBy(200L)
        blocked = 5L
        scheduler.onBlockedCountChanged()
        fakeExec.advanceBy(799L)
        assertEquals(1, published.size)
        fakeExec.advanceBy(1L)
        assertEquals(2, published.size)
        assertEquals(5L, published.last().third)

        // Keepalive renews at 8s after initial publish (1200 + 8000 = 9200ms)
        fakeExec.advanceBy(7_000L)
        assertEquals(3, published.size)
        assertEquals(true, published.last().second)

        // Foreground exit: 400ms debounce cancels capsule and stops keepalive
        foreground = false
        scheduler.onForegroundExited()
        fakeExec.advanceBy(399L)
        assertEquals(3, published.size)
        fakeExec.advanceBy(1L)
        assertEquals(4, published.size)
        assertEquals(false, published.last().second)

        // No keepalive fires while backgrounded
        fakeExec.advanceBy(20_000L)
        assertEquals(4, published.size)

        // Re-enter foreground then disable fluidCloud via config -> cancels immediately
        foreground = true
        scheduler.onForegroundEntered()
        fakeExec.advanceBy(200L)
        assertEquals(5, published.size)
        assertEquals(true, published.last().second)

        fluidEnabled = false
        scheduler.onConfigChanged()
        fakeExec.advanceBy(1L)
        assertEquals(6, published.size)
        assertEquals(false, published.last().second)
    }
}
