package io.github.xblocker.data

import android.app.BroadcastOptions
import android.content.Context
import android.content.Intent
import android.os.Binder
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.Parcel
import android.os.Process
import android.os.SystemClock
import android.util.Log
import io.github.xblocker.BuildConfig
import org.json.JSONObject
import java.security.SecureRandom
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Option B Secure Foreground Reverse Pull: when XBlocker is foreground (or exporting diagnostics),
 * it sends an explicit `PULL_SYNC` broadcast carrying an ephemeral `IBinder` sink and HMAC-signed
 * `(sent_elapsed_ms, nonce)` challenge to `com.twitter.android`. X drains its local telemetry spool
 * directly into the sink without ever waking XBlocker in the background.
 */
object PullSyncClient {
    private const val TAG = "XBlockerPullSync"
    private const val X_PACKAGE = "com.twitter.android"
    private const val SINK_LIFETIME_MS = 8_000L
    private val HEX_CHARS = "0123456789abcdef".toCharArray()

    private val random = SecureRandom()
    private val scheduler = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "xblocker-pull-sync").apply { isDaemon = true }
    }
    private val listeners = CopyOnWriteArrayList<() -> Unit>()
    private val sessionLock = Any()
    @Volatile private var activeSession: Session? = null

    fun addOnSyncListener(listener: () -> Unit) {
        if (listener !in listeners) listeners.add(listener)
    }

    fun removeOnSyncListener(listener: () -> Unit) {
        listeners.remove(listener)
    }

    fun pullAsync(context: Context, onReceived: (() -> Unit)? = null) {
        val appContext = context.applicationContext
        val repo = runCatching { Repository(appContext) }.getOrNull() ?: return
        if (repo.syncMode() == SyncMode.SILENT) return
        startSession(appContext, repo, onReceived)
    }

    fun pullBlocking(context: Context, timeoutMs: Long = 800L): Boolean {
        val appContext = context.applicationContext
        val repo = runCatching { Repository(appContext) }.getOrNull() ?: return false
        if (repo.syncMode() == SyncMode.SILENT) return false
        val session = startSession(appContext, repo, onReceived = null) ?: return false
        return try {
            session.await(timeoutMs.coerceAtLeast(0L))
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            session.receivedAny.get()
        }
    }

    fun cancel() {
        val previous = synchronized(sessionLock) {
            val current = activeSession
            activeSession = null
            current
        }
        previous?.invalidate()
    }

    private fun startSession(
        appContext: Context,
        repo: Repository,
        onReceived: (() -> Unit)?,
    ): Session? {
        val pullSecret = repo.pullSecret()
        val expectMac = !BuildConfig.FPA_COMPAT &&
            XposedServiceClient.supportsRemoteConfig() &&
            repo.remoteSyncLastOk() > 0L
        val nonce = generateNonceHex()
        val sentElapsedMs = SystemClock.elapsedRealtime()
        val mac = PullSyncProtocol.computeMac(
            pullSecret,
            PullSyncProtocol.requestMacMessage(sentElapsedMs, nonce),
        )
        val session = Session(
            appContext = appContext,
            nonce = nonce,
            pullSecret = pullSecret,
            expectMac = expectMac,
            expiresAtElapsedMs = sentElapsedMs + SINK_LIFETIME_MS,
            onReceived = onReceived,
        )
        val previous = synchronized(sessionLock) {
            val old = activeSession
            activeSession = session
            old
        }
        previous?.invalidate()
        session.scheduleExpiry()

        val bundle = Bundle().apply {
            putLong(PullSyncProtocol.EXTRA_SENT_ELAPSED_MS, sentElapsedMs)
            putString(PullSyncProtocol.EXTRA_NONCE, nonce)
            putString(PullSyncProtocol.EXTRA_MAC, mac)
            putBinder(PullSyncProtocol.EXTRA_SINK, session.sink)
        }
        val intent = Intent(PullSyncProtocol.ACTION_PULL_SYNC)
            .setPackage(X_PACKAGE)
            .putExtra(PullSyncProtocol.EXTRA_BUNDLE, bundle)
        return runCatching {
            if (Build.VERSION.SDK_INT >= 34) {
                val options = BroadcastOptions.makeBasic().setShareIdentityEnabled(true).toBundle()
                appContext.sendBroadcast(intent, null, options)
            } else {
                appContext.sendBroadcast(intent)
            }
            session
        }.onFailure { error ->
            Log.d(TAG, "pull broadcast failed: ${error.javaClass.simpleName}: ${error.message?.take(120)}")
            session.invalidate()
        }.getOrNull()
    }

    private fun generateNonceHex(): String {
        val bytes = ByteArray(16)
        random.nextBytes(bytes)
        val out = CharArray(bytes.size * 2)
        for (i in bytes.indices) {
            val v = bytes[i].toInt() and 0xFF
            out[i * 2] = HEX_CHARS[v ushr 4]
            out[i * 2 + 1] = HEX_CHARS[v and 0x0F]
        }
        return String(out)
    }

    private class Session(
        private val appContext: Context,
        private val nonce: String,
        private val pullSecret: String,
        private val expectMac: Boolean,
        private val expiresAtElapsedMs: Long,
        private val onReceived: (() -> Unit)?,
    ) {
        private val active = AtomicBoolean(true)
        private val doneLatch = CountDownLatch(1)
        val receivedAny = AtomicBoolean(false)
        @Volatile private var expiryTask: ScheduledFuture<*>? = null

        val sink: Binder = object : Binder() {
            override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean = when (code) {
                IBinder.INTERFACE_TRANSACTION -> {
                    reply?.writeString(PullSyncProtocol.SINK_DESCRIPTOR)
                    true
                }
                PullSyncProtocol.TRANSACTION_REPORT_CHUNK -> {
                    data.enforceInterface(PullSyncProtocol.SINK_DESCRIPTOR)
                    handleReportChunk(data, reply)
                    true
                }
                else -> super.onTransact(code, data, reply, flags)
            }
        }

        fun scheduleExpiry() {
            expiryTask = scheduler.schedule({ invalidate() }, SINK_LIFETIME_MS, TimeUnit.MILLISECONDS)
        }

        fun invalidate() {
            active.set(false)
            expiryTask?.cancel(false)
            expiryTask = null
            doneLatch.countDown()
        }

        fun await(timeoutMs: Long): Boolean {
            if (timeoutMs > 0L) {
                doneLatch.await(timeoutMs, TimeUnit.MILLISECONDS)
            }
            return receivedAny.get()
        }

        private fun handleReportChunk(data: Parcel, reply: Parcel?) {
            val uid = Binder.getCallingUid()
            val packages = appContext.packageManager.getPackagesForUid(uid).orEmpty()
            if (uid != Process.myUid() && X_PACKAGE !in packages) {
                throw SecurityException("Caller not in module scope")
            }
            val authTag = data.readString().orEmpty()
            val payloadJson = data.readString().orEmpty()

            if (!active.get() || SystemClock.elapsedRealtime() > expiresAtElapsedMs) {
                writeReply(reply, ok = false, ackSeq = 0L, freshSnapshotJson = null)
                return
            }
            if (payloadJson.isEmpty() || payloadJson.length > PullSyncProtocol.MAX_CHUNK_BYTES) {
                writeReply(reply, ok = false, ackSeq = 0L, freshSnapshotJson = null)
                return
            }
            val macValid = if (authTag.isNotEmpty()) {
                PullSyncProtocol.verifyMac(pullSecret, PullSyncProtocol.replyMacMessage(nonce), authTag)
            } else {
                !expectMac
            }
            if (!macValid) {
                Log.w(TAG, "rejected pull chunk: invalid authTag")
                writeReply(reply, ok = false, ackSeq = 0L, freshSnapshotJson = null)
                return
            }
            val report = runCatching { JSONObject(payloadJson) }.getOrNull()
            if (report == null) {
                writeReply(reply, ok = false, ackSeq = 0L, freshSnapshotJson = null)
                return
            }
            val ackSeq = report.optLong("seq", report.optLong("ackSeq", 0L)).coerceAtLeast(0L)
            val hasMore = report.optBoolean("more", false)

            val identity = Binder.clearCallingIdentity()
            val freshSnapshot = try {
                val repo = Repository(appContext)
                Repository.report(appContext, payloadJson)
                UpdateActivationStore(appContext).observeHost(report)
                repo.recordPullSync()
                if (BuildConfig.FPA_COMPAT || !XposedServiceClient.supportsRemoteConfig()) {
                    repo.snapshot()
                } else {
                    null
                }
            } finally {
                Binder.restoreCallingIdentity(identity)
            }

            receivedAny.set(true)
            writeReply(reply, ok = true, ackSeq = ackSeq, freshSnapshotJson = freshSnapshot)
            if (!hasMore) {
                doneLatch.countDown()
            }
            runCatching { onReceived?.invoke() }
            for (listener in listeners) {
                runCatching { listener() }
            }
        }

        private fun writeReply(reply: Parcel?, ok: Boolean, ackSeq: Long, freshSnapshotJson: String?) {
            if (reply == null) return
            reply.writeNoException()
            reply.writeInt(if (ok) 1 else 0)
            reply.writeLong(ackSeq)
            reply.writeString(freshSnapshotJson)
        }
    }
}
