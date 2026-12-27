package io.github.xblocker.hook

import android.content.Context
import io.github.xblocker.data.PullSyncProtocol
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.ArrayDeque
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

internal data class SpooledEvent(
    val seq: Long,
    val id: String,
    val handle: String,
    val reason: String,
    val rule: String,
    val category: String,
) {
    fun toWireJson(): JSONObject = JSONObject()
        .put("id", id)
        .put("handle", handle)
        .put("reason", reason)
        .put("rule", rule)
        .put("category", category)

    fun toDiskJson(): JSONObject = toWireJson().put("seq", seq)

    companion object {
        private const val MAX_FIELD_LEN = 1_000

        fun from(seq: Long, id: String, handle: String, reason: String, rule: String, category: String): SpooledEvent =
            SpooledEvent(
                seq = seq,
                id = id.take(MAX_FIELD_LEN),
                handle = handle.take(MAX_FIELD_LEN),
                reason = reason.take(MAX_FIELD_LEN),
                rule = rule.take(MAX_FIELD_LEN),
                category = category.take(MAX_FIELD_LEN),
            )

        fun fromDiskJson(obj: JSONObject): SpooledEvent? {
            val seq = obj.optLong("seq", -1L)
            val id = obj.optString("id")
            if (seq <= 0L || id.isBlank()) return null
            return from(
                seq = seq,
                id = id,
                handle = obj.optString("handle"),
                reason = obj.optString("reason"),
                rule = obj.optString("rule"),
                category = obj.optString("category"),
            )
        }
    }
}

internal data class SpoolChunk(
    val json: String,
    val maxSeq: Long,
    val eventCount: Int,
    val hasMore: Boolean,
)

/**
 * X-local telemetry spool persisted atomically at `noBackupFilesDir/xblocker/spool.json`.
 *
 * - Ring buffer capped at [MAX_EVENTS] (1,000) events (drops oldest when full).
 * - Monotonic `seq` persisted across restarts for safe incremental `ackUpTo(ackSeq)`.
 * - Chunks payloads to `<= maxChunkBytes` (default 150 KB) AND `<= MAX_EVENTS_PER_CHUNK` (100,
 *   matching `HistoryStore.MAX_BATCH`) so no events are ever dropped by `Repository.report()`.
 * - Silent mode (`setSilentMode(true)`) halts recording and deletes any persisted spool file.
 */
internal class LocalSpool internal constructor(
    private val storage: AtomicFileStorage,
    private val ioExecutor: ScheduledExecutorService,
    private val maxEvents: Int = MAX_EVENTS,
    private val maxChunkBytes: Int = PullSyncProtocol.MAX_CHUNK_BYTES,
    private val schedulePeriodicFlush: Boolean = false,
    private val onLog: (String) -> Unit = {},
) {
    private val lock = Any()
    private val events = ArrayDeque<SpooledEvent>()
    private var nextSeq: Long = 1L
    private var persistedDiagnostics = JSONObject()
    private var dirty: Boolean = false
    private var eventsSinceFlush: Int = 0
    @Volatile private var silent: Boolean = false

    constructor(
        context: Context,
        onLog: (String) -> Unit = {},
    ) : this(
        storage = AndroidAtomicFileStorage(spoolFile(context)),
        ioExecutor = defaultExecutor(),
        maxEvents = MAX_EVENTS,
        maxChunkBytes = PullSyncProtocol.MAX_CHUNK_BYTES,
        schedulePeriodicFlush = true,
        onLog = onLog,
    )

    init {
        loadFromDisk()
        if (schedulePeriodicFlush) {
            runCatching {
                ioExecutor.scheduleWithFixedDelay(
                    { flushIfDirty() },
                    FLUSH_INTERVAL_MS,
                    FLUSH_INTERVAL_MS,
                    TimeUnit.MILLISECONDS,
                )
            }
        }
    }

    fun isSilent(): Boolean = silent

    fun size(): Int = synchronized(lock) { events.size }

    fun setSilentMode(enabled: Boolean) {
        val shouldDelete: Boolean
        synchronized(lock) {
            silent = enabled
            if (enabled) {
                events.clear()
                persistedDiagnostics = JSONObject()
                dirty = false
                eventsSinceFlush = 0
                shouldDelete = true
            } else {
                shouldDelete = false
            }
        }
        if (shouldDelete) {
            ioExecutor.execute {
                runCatching { storage.delete() }
            }
        }
    }

    fun record(id: String, handle: String, reason: String, rule: String, category: String): Long {
        if (silent || id.isBlank()) return 0L
        var triggerFlush = false
        val assignedSeq: Long
        synchronized(lock) {
            if (silent) return 0L
            assignedSeq = nextSeq++
            events.addLast(SpooledEvent.from(assignedSeq, id, handle, reason, rule, category))
            while (events.size > maxEvents) {
                events.removeFirst()
            }
            dirty = true
            eventsSinceFlush++
            if (eventsSinceFlush >= FLUSH_EVENT_THRESHOLD) {
                eventsSinceFlush = 0
                triggerFlush = true
            }
        }
        if (triggerFlush) flushAsync()
        return assignedSeq
    }

    fun updateDiagnostics(diagnostics: JSONObject) {
        if (silent) return
        synchronized(lock) {
            if (silent) return
            val merged = JSONObject(persistedDiagnostics.toString())
            for (key in diagnostics.keys()) {
                if (key !in EXCLUDED_DIAGNOSTIC_KEYS) {
                    merged.put(key, diagnostics.opt(key))
                }
            }
            persistedDiagnostics = merged
            dirty = true
        }
    }

    fun buildChunks(liveDiagnostics: JSONObject): List<SpoolChunk> {
        val snapshotEvents: List<SpooledEvent>
        val mergedDiag: JSONObject
        synchronized(lock) {
            snapshotEvents = events.toList()
            mergedDiag = JSONObject(persistedDiagnostics.toString())
            for (key in liveDiagnostics.keys()) {
                if (key !in EXCLUDED_DIAGNOSTIC_KEYS) {
                    mergedDiag.put(key, liveDiagnostics.opt(key))
                }
            }
            if (!silent) {
                persistedDiagnostics = JSONObject(mergedDiag.toString())
            }
        }

        val safeBase = trimBaseDiagnosticsIfNeeded(mergedDiag)
        if (snapshotEvents.isEmpty()) {
            val payload = JSONObject(safeBase.toString())
                .put("events", JSONArray())
                .put("seq", 0L)
                .put("more", false)
            return listOf(SpoolChunk(payload.toString(), maxSeq = 0L, eventCount = 0, hasMore = false))
        }

        val eventBatches = mutableListOf<List<SpooledEvent>>()
        val baseProbe = JSONObject(safeBase.toString())
            .put("events", JSONArray())
            .put("seq", Long.MAX_VALUE)
            .put("more", true)
            .toString()
        val baseBytes = utf8Size(baseProbe)

        var currentBatch = mutableListOf<SpooledEvent>()
        var currentBytes = baseBytes
        for (event in snapshotEvents) {
            val eventJson = event.toWireJson().toString()
            val eventBytes = utf8Size(eventJson) + 1 // comma separator
            val wouldOverflowCount = currentBatch.size >= MAX_EVENTS_PER_CHUNK
            val wouldOverflowBytes = currentBatch.isNotEmpty() && currentBytes + eventBytes > maxChunkBytes
            if (wouldOverflowCount || wouldOverflowBytes) {
                eventBatches += currentBatch
                currentBatch = mutableListOf()
                currentBytes = baseBytes
            }
            currentBatch += event
            currentBytes += eventBytes
        }
        if (currentBatch.isNotEmpty()) {
            eventBatches += currentBatch
        }

        return eventBatches.mapIndexed { index, batch ->
            val hasMore = index < eventBatches.lastIndex
            val maxSeq = batch.last().seq
            val chunkObj = buildChunkObject(safeBase, batch, maxSeq, hasMore)
            var serialized = chunkObj.toString()
            if (!fitsBudget(serialized)) {
                // Defensive trim if metadata + event exceeded byte limit.
                chunkObj.remove("fp")
                chunkObj.remove("scanReport")
                chunkObj.remove("mediaScan")
                chunkObj.remove("sspScan")
                serialized = chunkObj.toString()
            }
            SpoolChunk(
                json = serialized,
                maxSeq = maxSeq,
                eventCount = batch.size,
                hasMore = hasMore,
            )
        }
    }

    fun ackUpTo(ackSeq: Long): Int {
        if (ackSeq <= 0L) return 0
        var removed = 0
        synchronized(lock) {
            val iter = events.iterator()
            while (iter.hasNext()) {
                if (iter.next().seq <= ackSeq) {
                    iter.remove()
                    removed++
                }
            }
            if (removed > 0) {
                dirty = true
            }
        }
        if (removed > 0) flushAsync()
        return removed
    }

    fun flushAsync() {
        if (silent) return
        runCatching {
            ioExecutor.execute { flushNow() }
        }
    }

    fun flushNow() {
        val serialized = synchronized(lock) {
            if (silent) return
            dirty = false
            eventsSinceFlush = 0
            serializeLocked()
        }
        runCatching { storage.writeUtf8(serialized) }
            .onFailure { error ->
                synchronized(lock) { dirty = true }
                onLog("XBlocker.Spool: flush failed: ${error.javaClass.simpleName}")
            }
    }

    private fun flushIfDirty() {
        val shouldFlush = synchronized(lock) { !silent && dirty }
        if (shouldFlush) flushNow()
    }

    private fun loadFromDisk() {
        if (!storage.exists()) return
        val raw = runCatching { storage.readUtf8(MAX_SPOOL_FILE_BYTES) }.getOrNull()
        if (raw == null) {
            storage.delete()
            return
        }
        val parsed = runCatching { JSONObject(raw) }.getOrNull()
        if (parsed == null) {
            storage.delete()
            onLog("XBlocker.Spool: corrupt spool file removed")
            return
        }
        synchronized(lock) {
            var highestSeq = parsed.optLong("nextSeq", 1L).coerceAtLeast(1L) - 1L
            val arr = parsed.optJSONArray("events")
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val event = SpooledEvent.fromDiskJson(obj) ?: continue
                    events.addLast(event)
                    if (event.seq > highestSeq) highestSeq = event.seq
                }
                while (events.size > maxEvents) {
                    events.removeFirst()
                }
            }
            nextSeq = highestSeq + 1L
            parsed.optJSONObject("diagnostics")?.let { diag ->
                persistedDiagnostics = diag
            }
        }
    }

    private fun serializeLocked(): String {
        val arr = JSONArray()
        for (event in events) arr.put(event.toDiskJson())
        return JSONObject()
            .put("schema", SCHEMA_VERSION)
            .put("nextSeq", nextSeq)
            .put("diagnostics", persistedDiagnostics)
            .put("events", arr)
            .toString()
    }

    private fun buildChunkObject(
        base: JSONObject,
        batch: List<SpooledEvent>,
        maxSeq: Long,
        hasMore: Boolean,
    ): JSONObject {
        val arr = JSONArray()
        for (event in batch) arr.put(event.toWireJson())
        return JSONObject(base.toString())
            .put("events", arr)
            .put("seq", maxSeq)
            .put("more", hasMore)
    }

    private fun trimBaseDiagnosticsIfNeeded(base: JSONObject): JSONObject {
        val copy = JSONObject(base.toString())
        val probe = JSONObject(copy.toString()).put("events", JSONArray()).put("seq", 0L).put("more", false).toString()
        if (utf8Size(probe) <= maxChunkBytes / 2) return copy
        copy.remove("fp")
        copy.remove("scanReport")
        copy.remove("mediaScan")
        copy.remove("sspScan")
        return copy
    }

    private fun fitsBudget(text: String): Boolean =
        text.length <= maxChunkBytes && utf8Size(text) <= maxChunkBytes

    private fun utf8Size(text: String): Int = text.toByteArray(Charsets.UTF_8).size

    companion object {
        const val SPOOL_FILE_NAME = "spool.json"
        const val SCHEMA_VERSION = 1
        const val MAX_EVENTS = 1_000
        // Matches HistoryStore.MAX_BATCH (100) so Repository.report() never drops events from a chunk.
        const val MAX_EVENTS_PER_CHUNK = 100
        const val FLUSH_EVENT_THRESHOLD = 20
        const val FLUSH_INTERVAL_MS = 60_000L
        private const val MAX_SPOOL_FILE_BYTES = 4_000_000
        private val EXCLUDED_DIAGNOSTIC_KEYS = setOf("events", "seq", "ackSeq", "more")

        fun spoolFile(context: Context): File = File(xblockerPrivateDir(context), SPOOL_FILE_NAME)

        private fun defaultExecutor(): ScheduledExecutorService =
            Executors.newSingleThreadScheduledExecutor { runnable ->
                Thread(runnable, "XBlocker-spool").apply { isDaemon = true }
            }
    }
}
