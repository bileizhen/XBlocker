package io.github.xblocker.hook

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import android.os.Parcel
import android.os.SystemClock
import io.github.xblocker.BuildConfig
import io.github.xblocker.data.PullSyncProtocol
import io.github.xblocker.data.SyncMode
import org.json.JSONObject
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

internal enum class PullSyncDecision {
    USE_BINDER_SINK,
    FALLBACK_PROVIDER_REPORT,
    REJECT,
}

/**
 * Pure authentication & freshness evaluator for Option B reverse-pull requests.
 *
 * Rules:
 * 1. Reject immediately in [SyncMode.SILENT].
 * 2. Reject stale or future-skewed broadcasts via [PullSyncProtocol.isRequestFresh].
 * 3. Require non-blank nonce and a live IBinder sink.
 * 4. On API 34+, MUST verify `sentFromPackage == BuildConfig.APPLICATION_ID`.
 * 5. Whenever `pullSecret` is non-blank, MUST verify HMAC over `requestMacMessage(sentElapsedMs, nonce)`.
 * 6. On API < 34 with empty `pullSecret`, NEVER send telemetry over an unauthenticated IBinder sink;
 *    fall back to a one-shot `ModuleProvider.call("report")` (AMS UID-verified, XBlocker is foreground).
 */
internal object PullSyncAuth {
    fun evaluate(
        syncMode: SyncMode,
        sdkInt: Int,
        sentFromPackage: String?,
        expectedPackage: String = BuildConfig.APPLICATION_ID,
        sentElapsedMs: Long,
        nowElapsedMs: Long,
        nonce: String,
        mac: String,
        pullSecret: String,
        hasSink: Boolean,
        sinkAlive: Boolean,
    ): PullSyncDecision {
        if (syncMode == SyncMode.SILENT) return PullSyncDecision.REJECT
        if (!PullSyncProtocol.isRequestFresh(sentElapsedMs, nowElapsedMs)) return PullSyncDecision.REJECT
        if (nonce.isBlank()) return PullSyncDecision.REJECT
        if (!hasSink || !sinkAlive) return PullSyncDecision.REJECT
        if (sdkInt >= 34 && sentFromPackage != expectedPackage) return PullSyncDecision.REJECT

        if (pullSecret.isNotBlank()) {
            val message = PullSyncProtocol.requestMacMessage(sentElapsedMs, nonce)
            return if (PullSyncProtocol.verifyMac(pullSecret, message, mac)) {
                PullSyncDecision.USE_BINDER_SINK
            } else {
                PullSyncDecision.REJECT
            }
        }
        return if (sdkInt >= 34) {
            PullSyncDecision.USE_BINDER_SINK
        } else {
            PullSyncDecision.FALLBACK_PROVIDER_REPORT
        }
    }
}

/**
 * Dynamically registered inside `Application.onCreate()` (never `Application.attach()`).
 * Receives `ACTION_PULL_SYNC` from foreground XBlocker and drains [LocalSpool] directly into
 * the ephemeral authenticated `IBinder` sink (or falls back to UID-verified `ModuleProvider` on
 * API < 34 without a shared secret).
 */
internal class PullSyncReceiver(
    private val syncModeProvider: () -> SyncMode,
    private val pullSecretProvider: () -> String,
    private val spool: LocalSpool,
    private val diagnosticsProvider: () -> JSONObject,
    private val onFreshSnapshot: (String) -> Unit,
    private val onFallbackProviderReport: () -> Unit,
    private val onLog: (String) -> Unit = {},
    private val executor: Executor = defaultExecutor,
) : BroadcastReceiver() {
    private val lastFallbackElapsedMs = AtomicLong(0L)

    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != PullSyncProtocol.ACTION_PULL_SYNC) return
        val bundle = intent.getBundleExtra(PullSyncProtocol.EXTRA_BUNDLE) ?: return
        val sentElapsedMs = bundle.getLong(PullSyncProtocol.EXTRA_SENT_ELAPSED_MS, 0L)
        val nonce = bundle.getString(PullSyncProtocol.EXTRA_NONCE).orEmpty()
        val mac = bundle.getString(PullSyncProtocol.EXTRA_MAC).orEmpty()
        val sink = bundle.getBinder(PullSyncProtocol.EXTRA_SINK)
        val sentFrom = if (Build.VERSION.SDK_INT >= 34) sentFromPackage else null
        val secret = pullSecretProvider()
        val nowElapsed = SystemClock.elapsedRealtime()

        val decision = PullSyncAuth.evaluate(
            syncMode = syncModeProvider(),
            sdkInt = Build.VERSION.SDK_INT,
            sentFromPackage = sentFrom,
            expectedPackage = BuildConfig.APPLICATION_ID,
            sentElapsedMs = sentElapsedMs,
            nowElapsedMs = nowElapsed,
            nonce = nonce,
            mac = mac,
            pullSecret = secret,
            hasSink = sink != null,
            sinkAlive = sink?.isBinderAlive == true,
        )
        if (decision == PullSyncDecision.REJECT) return

        val pendingResult = goAsync()
        try {
            executor.execute {
                try {
                    when (decision) {
                        PullSyncDecision.USE_BINDER_SINK -> {
                            if (sink != null) drainToBinderSink(sink, nonce, secret)
                        }
                        PullSyncDecision.FALLBACK_PROVIDER_REPORT -> {
                            val now = SystemClock.elapsedRealtime()
                            val prev = lastFallbackElapsedMs.get()
                            if (now - prev >= FALLBACK_MIN_INTERVAL_MS && lastFallbackElapsedMs.compareAndSet(prev, now)) {
                                runCatching { onFallbackProviderReport() }
                            }
                        }
                        PullSyncDecision.REJECT -> Unit
                    }
                } catch (t: Throwable) {
                    onLog("XBlocker.PullSync: drain failed: ${t.javaClass.simpleName}")
                } finally {
                    runCatching { pendingResult.finish() }
                }
            }
        } catch (_: Throwable) {
            runCatching { pendingResult.finish() }
        }
    }

    private fun drainToBinderSink(sink: IBinder, nonce: String, secret: String) {
        val chunks = spool.buildChunks(diagnosticsProvider())
        val authTag = if (secret.isNotBlank()) {
            PullSyncProtocol.computeMac(secret, PullSyncProtocol.replyMacMessage(nonce))
        } else {
            ""
        }
        var latestSnapshot: String? = null
        for (chunk in chunks) {
            if (!sink.isBinderAlive) break
            val data = Parcel.obtain()
            val reply = Parcel.obtain()
            try {
                data.writeInterfaceToken(PullSyncProtocol.SINK_DESCRIPTOR)
                data.writeString(authTag)
                data.writeString(chunk.json)
                val okTransact = sink.transact(PullSyncProtocol.TRANSACTION_REPORT_CHUNK, data, reply, 0)
                if (!okTransact) break
                reply.readException()
                val ok = reply.readInt() != 0
                val ackSeq = reply.readLong()
                val freshSnapshotJson = reply.readString()
                if (!ok) break
                if (ackSeq > 0L) {
                    spool.ackUpTo(ackSeq)
                }
                if (!freshSnapshotJson.isNullOrBlank()) {
                    latestSnapshot = freshSnapshotJson
                }
            } catch (e: Throwable) {
                onLog("XBlocker.PullSync: sink transact failed: ${e.javaClass.simpleName}")
                break
            } finally {
                data.recycle()
                reply.recycle()
            }
        }
        latestSnapshot?.let { snapshot ->
            runCatching { onFreshSnapshot(snapshot) }
        }
    }

    companion object {
        private const val FALLBACK_MIN_INTERVAL_MS = 2_000L

        private val defaultExecutor: Executor = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "XBlocker-pull-sync").apply { isDaemon = true }
        }
    }
}
