package io.github.xblocker.hook

import io.github.xblocker.data.PullSyncProtocol
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.AbstractExecutorService
import java.util.concurrent.Callable
import java.util.concurrent.Delayed
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

class LocalSpoolTest {
    @get:Rule val tempFolder = TemporaryFolder()

    private class ImmediateScheduledExecutor : AbstractExecutorService(), ScheduledExecutorService {
        override fun execute(command: Runnable) = command.run()
        override fun shutdown() = Unit
        override fun shutdownNow(): MutableList<Runnable> = mutableListOf()
        override fun isShutdown(): Boolean = false
        override fun isTerminated(): Boolean = false
        override fun awaitTermination(timeout: Long, unit: TimeUnit): Boolean = true
        override fun schedule(command: Runnable, delay: Long, unit: TimeUnit): ScheduledFuture<*> = completedFuture<Unit>()
        override fun <V : Any?> schedule(callable: Callable<V>, delay: Long, unit: TimeUnit): ScheduledFuture<V> = completedFuture()
        override fun scheduleAtFixedRate(command: Runnable, initialDelay: Long, period: Long, unit: TimeUnit): ScheduledFuture<*> = completedFuture<Unit>()
        override fun scheduleWithFixedDelay(command: Runnable, initialDelay: Long, delay: Long, unit: TimeUnit): ScheduledFuture<*> = completedFuture<Unit>()

        private fun <V> completedFuture(): ScheduledFuture<V> = object : ScheduledFuture<V> {
            override fun compareTo(other: Delayed?): Int = 0
            override fun getDelay(unit: TimeUnit): Long = 0L
            override fun cancel(mayInterruptIfRunning: Boolean): Boolean = false
            override fun isCancelled(): Boolean = false
            override fun isDone(): Boolean = true
            override fun get(): V = throw UnsupportedOperationException()
            override fun get(timeout: Long, unit: TimeUnit): V = throw UnsupportedOperationException()
        }
    }

    private fun baseDiagnostics(): JSONObject = JSONObject()
        .put("pid", 1234)
        .put("moduleCode", 26)
        .put("hooks", 1)
        .put("adapter", "okhttp3/GraphQL")
        .put("version", "12.60.0")
        .put("configRevision", 4L)
        .put("configSource", "remote")

    @Test fun ringBufferCapsAtOneThousandAndDropsOldest() {
        val file = File(tempFolder.root, "spool.json")
        val spool = LocalSpool(JvmAtomicFileStorage(file), ImmediateScheduledExecutor())

        for (i in 1..1_250) {
            val seq = spool.record("tweet-$i", "user$i", "spam", "rule-$i", "垃圾信息")
            assertEquals(i.toLong(), seq)
        }
        assertEquals(LocalSpool.MAX_EVENTS, spool.size())

        val chunks = spool.buildChunks(baseDiagnostics())
        val ids = chunks.flatMap { chunk ->
            val arr = JSONObject(chunk.json).getJSONArray("events")
            (0 until arr.length()).map { arr.getJSONObject(it).getString("id") }
        }
        assertEquals(1_000, ids.size)
        assertEquals("tweet-251", ids.first())
        assertEquals("tweet-1250", ids.last())
    }

    @Test fun chunksRespectHistoryStoreBatchLimitAndMaxChunkBytes() {
        val file = File(tempFolder.root, "spool.json")
        val spool = LocalSpool(JvmAtomicFileStorage(file), ImmediateScheduledExecutor())

        // 250 normal events -> split into 100 + 100 + 50 matching HistoryStore.MAX_BATCH.
        for (i in 1..250) {
            spool.record("t-$i", "h$i", "reason", "rule", "cat")
        }
        val chunks = spool.buildChunks(baseDiagnostics())
        assertEquals(3, chunks.size)
        assertEquals(listOf(100, 100, 50), chunks.map { it.eventCount })
        assertEquals(listOf(true, true, false), chunks.map { it.hasMore })
        assertEquals(listOf(100L, 200L, 250L), chunks.map { it.maxSeq })
        for (chunk in chunks) {
            assertTrue(chunk.json.toByteArray(Charsets.UTF_8).size <= PullSyncProtocol.MAX_CHUNK_BYTES)
            val parsed = JSONObject(chunk.json)
            assertEquals(chunk.maxSeq, parsed.getLong("seq"))
            assertEquals(chunk.hasMore, parsed.getBoolean("more"))
            assertEquals(1234, parsed.getInt("pid"))
            assertEquals(26, parsed.getInt("moduleCode"))
            assertEquals(1, parsed.getInt("hooks"))
        }

        // Large multi-byte UTF-8 payloads -> must split strictly within 150 KB byte budget.
        val largeSpool = LocalSpool(JvmAtomicFileStorage(File(tempFolder.root, "large_spool.json")), ImmediateScheduledExecutor())
        val longChinese = "测".repeat(900) // ~2.7 KB UTF-8 per field (~8.1 KB per event)
        for (i in 1..60) {
            largeSpool.record("big-$i", "h$i", longChinese, longChinese, longChinese)
        }
        val largeChunks = largeSpool.buildChunks(baseDiagnostics())
        assertTrue("Expected byte-budget split into multiple chunks", largeChunks.size >= 3)
        for (chunk in largeChunks) {
            val bytes = chunk.json.toByteArray(Charsets.UTF_8).size
            assertTrue("Chunk exceeded 150 KB: $bytes", bytes <= PullSyncProtocol.MAX_CHUNK_BYTES)
            assertTrue("Chunk length exceeded 150k chars", chunk.json.length <= PullSyncProtocol.MAX_CHUNK_BYTES)
            assertTrue(chunk.eventCount in 1..LocalSpool.MAX_EVENTS_PER_CHUNK)
        }
        assertFalse(largeChunks.last().hasMore)
        assertEquals(60, largeChunks.sumOf { it.eventCount })
    }

    @Test fun emptySpoolEmitsSingleDiagnosticsChunkWithZeroSeq() {
        val file = File(tempFolder.root, "spool.json")
        val spool = LocalSpool(JvmAtomicFileStorage(file), ImmediateScheduledExecutor())

        val chunks = spool.buildChunks(baseDiagnostics())
        assertEquals(1, chunks.size)
        val chunk = chunks.single()
        assertEquals(0L, chunk.maxSeq)
        assertEquals(0, chunk.eventCount)
        assertFalse(chunk.hasMore)

        val json = JSONObject(chunk.json)
        assertEquals(0, json.getJSONArray("events").length())
        assertEquals(0L, json.getLong("seq"))
        assertFalse(json.getBoolean("more"))
        assertEquals("12.60.0", json.getString("version"))
        assertEquals(4L, json.getLong("configRevision"))
    }

    @Test fun ackUpToPerformsPartialAndFullDrainAndPersistsAcrossReload() {
        val file = File(tempFolder.root, "spool.json")
        val spool = LocalSpool(JvmAtomicFileStorage(file), ImmediateScheduledExecutor())

        for (i in 1..25) {
            spool.record("evt-$i", "u$i", "r", "k", "c")
        }
        // Recording 20 events already triggered an auto-flush; flush all 25 explicitly too.
        spool.flushNow()
        assertTrue(file.isFile)

        // Partial ACK up to seq 10 removes only 1..10.
        assertEquals(10, spool.ackUpTo(10L))
        assertEquals(15, spool.size())

        // Reload from disk and verify remaining events 11..25 & monotonic nextSeq=26.
        val reloaded = LocalSpool(JvmAtomicFileStorage(file), ImmediateScheduledExecutor())
        assertEquals(15, reloaded.size())
        val seq26 = reloaded.record("evt-26", "u26", "r", "k", "c")
        assertEquals(26L, seq26)

        // Full drain up to 26.
        assertEquals(16, reloaded.ackUpTo(26L))
        assertEquals(0, reloaded.size())

        val afterDrain = LocalSpool(JvmAtomicFileStorage(file), ImmediateScheduledExecutor())
        assertEquals(0, afterDrain.size())
        assertEquals(27L, afterDrain.record("evt-27", "u27", "r", "k", "c"))
    }

    @Test fun silentModePurgesMemoryAndDiskAndStopsRecording() {
        val file = File(tempFolder.root, "spool.json")
        val spool = LocalSpool(JvmAtomicFileStorage(file), ImmediateScheduledExecutor())

        for (i in 1..25) spool.record("e-$i", "u", "r", "k", "c")
        spool.flushNow()
        assertTrue(file.isFile)
        assertEquals(25, spool.size())

        spool.setSilentMode(true)
        assertTrue(spool.isSilent())
        assertEquals(0, spool.size())
        assertFalse("Silent mode must delete spool.json on disk", file.exists())

        // Subsequent records are ignored and do not recreate file.
        assertEquals(0L, spool.record("ignored", "u", "r", "k", "c"))
        spool.flushNow()
        assertEquals(0, spool.size())
        assertFalse(file.exists())

        // Leaving silent mode resumes recording cleanly.
        spool.setSilentMode(false)
        assertTrue(spool.record("after-silent", "u", "r", "k", "c") > 0L)
        assertEquals(1, spool.size())
    }

    @Test fun corruptSpoolFileIsDeletedCleanlyOnStartup() {
        val file = File(tempFolder.root, "spool.json")
        file.writeText("{corrupt-spool")

        val spool = LocalSpool(JvmAtomicFileStorage(file), ImmediateScheduledExecutor())
        assertEquals(0, spool.size())
        assertFalse(file.exists())
        assertEquals(1L, spool.record("fresh", "u", "r", "k", "c"))
    }
}
