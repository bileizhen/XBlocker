package io.github.xblocker.data

import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class RemoteConfigSyncTest {
    @get:Rule val tempFolder = TemporaryFolder()

    private class FakeSavedMediaGateway(
        var supported: Boolean = true,
        var ids: Set<String> = linkedSetOf(),
        var currentRev: Long = 0L,
        var failWrite: Boolean = false,
        var failPrefs: Boolean = false,
        var listReturnsNull: Boolean = false,
    ) : SavedMediaSyncGateway {
        val remoteFiles = linkedMapOf<String, String>()
        val remotePrefs = linkedMapOf<String, Any>()
        var writeCalls = 0
        var prefsCalls = 0
        val deletedFiles = mutableListOf<String>()

        override fun supportsRemoteConfig(): Boolean = supported
        override fun readSavedMediaIds(): Set<String> = ids
        override fun currentSavedMediaRev(): Long = currentRev
        override fun nextSavedMediaRev(): Long = ++currentRev
        override fun listRemoteFilesOrNull(): List<String>? = if (listReturnsNull) null else remoteFiles.keys.toList()
        override fun writeRemoteFile(name: String, bytes: ByteArray): Boolean {
            writeCalls++
            if (failWrite) return false
            remoteFiles[name] = bytes.toString(Charsets.UTF_8)
            return true
        }
        override fun updateRemotePreferences(group: String, put: Map<String, Any>): Boolean {
            prefsCalls++
            if (failPrefs) return false
            assertEquals(RemoteConfigContract.REMOTE_PREFS_GROUP, group)
            remotePrefs.putAll(put)
            return true
        }
        override fun deleteRemoteFile(name: String): Boolean {
            deletedFiles += name
            return remoteFiles.remove(name) != null
        }
    }

    @Before fun resetSyncState() {
        RemoteConfigSync.resetForTest()
    }

    @Test fun firstNonForcedSyncNeverSkipsWhenSavedMediaRevIsZero() {
        val gateway = FakeSavedMediaGateway(
            ids = linkedSetOf("2125118892393779200", "2112550384053170176"),
            currentRev = 0L,
        )

        assertTrue(RemoteConfigSync.syncSavedMediaIds(gateway, force = false))
        assertEquals(1L, gateway.currentRev)
        assertEquals(1, gateway.writeCalls)
        assertEquals(1, gateway.prefsCalls)
        assertEquals(
            "2112550384053170176\n2125118892393779200",
            gateway.remoteFiles["saved_media_ids_1.txt"],
        )
        assertEquals(1L, gateway.remotePrefs[RemoteConfigContract.KEY_SAVED_MEDIA_REV])
        assertEquals("saved_media_ids_1.txt", gateway.remotePrefs[RemoteConfigContract.KEY_SAVED_MEDIA_FILE])
    }

    @Test fun unchangedIdsInDifferentOrderDeduplicateWhenRemoteFilePresent() {
        val gateway = FakeSavedMediaGateway(
            ids = linkedSetOf("200", "100", "300"),
            currentRev = 0L,
        )
        assertTrue(RemoteConfigSync.syncSavedMediaIds(gateway, force = false))
        assertEquals(1L, gateway.currentRev)
        assertEquals(1, gateway.writeCalls)

        // Same set in reversed order (simulating non-deterministic File.listFiles() order) must skip.
        gateway.ids = linkedSetOf("300", "200", "100")
        assertTrue(RemoteConfigSync.syncSavedMediaIds(gateway, force = false))
        assertEquals(1L, gateway.currentRev)
        assertEquals(1, gateway.writeCalls)

        // Forced sync still republishes and prunes superseded file.
        assertTrue(RemoteConfigSync.syncSavedMediaIds(gateway, force = true))
        assertEquals(2L, gateway.currentRev)
        assertEquals(2, gateway.writeCalls)
        assertFalse("Superseded rev 1 must be deleted", gateway.remoteFiles.containsKey("saved_media_ids_1.txt"))
        assertTrue(gateway.remoteFiles.containsKey("saved_media_ids_2.txt"))
    }

    @Test fun missingRemoteFileForcesResyncEvenWhenContentHashMatches() {
        val gateway = FakeSavedMediaGateway(
            ids = linkedSetOf("1001", "1002"),
            currentRev = 0L,
        )
        assertTrue(RemoteConfigSync.syncSavedMediaIds(gateway, force = false))
        assertEquals(1L, gateway.currentRev)

        // Simulate LSPosed remote files wiped while XBlocker stayed alive.
        gateway.remoteFiles.clear()
        assertTrue(RemoteConfigSync.syncSavedMediaIds(gateway, force = false))
        assertEquals(2L, gateway.currentRev)
        assertEquals(2, gateway.writeCalls)
        assertEquals("1001\n1002", gateway.remoteFiles["saved_media_ids_2.txt"])
        assertEquals(2L, gateway.remotePrefs[RemoteConfigContract.KEY_SAVED_MEDIA_REV])
    }

    @Test fun modifiedLibraryPublishesNewRevisionAndDeletesOldFile() {
        val gateway = FakeSavedMediaGateway(
            ids = linkedSetOf("1001", "1002"),
            currentRev = 0L,
        )
        assertTrue(RemoteConfigSync.syncSavedMediaIds(gateway, force = false))
        assertEquals(1L, gateway.currentRev)

        // External deletion removes 1002 and adds 1003.
        gateway.ids = linkedSetOf("1001", "1003")
        assertTrue(RemoteConfigSync.syncSavedMediaIds(gateway, force = false))
        assertEquals(2L, gateway.currentRev)
        assertEquals("1001\n1003", gateway.remoteFiles["saved_media_ids_2.txt"])
        assertFalse(gateway.remoteFiles.containsKey("saved_media_ids_1.txt"))
        assertEquals(listOf("saved_media_ids_1.txt"), gateway.deletedFiles)
    }

    @Test fun writeOrPrefsFailureDoesNotPoisonDedupState() {
        val gateway = FakeSavedMediaGateway(
            ids = linkedSetOf("5001"),
            currentRev = 0L,
            failWrite = true,
        )
        assertFalse(RemoteConfigSync.syncSavedMediaIds(gateway, force = false))
        assertEquals(1L, gateway.currentRev)

        // Next non-forced sync retries and succeeds.
        gateway.failWrite = false
        gateway.failPrefs = true
        assertFalse(RemoteConfigSync.syncSavedMediaIds(gateway, force = false))
        assertEquals(2L, gateway.currentRev)

        gateway.failPrefs = false
        assertTrue(RemoteConfigSync.syncSavedMediaIds(gateway, force = false))
        assertEquals(3L, gateway.currentRev)
        assertEquals("5001", gateway.remoteFiles["saved_media_ids_3.txt"])
        assertFalse("Stale rev 2 from failed prefs update should be cleaned up", gateway.remoteFiles.containsKey("saved_media_ids_2.txt"))
    }

    @Test fun formatSavedMediaIdsSortsSnowflakesNumericallyAndCapsKeepingNewest() {
        val mixed = listOf("1000", "99", "  ", "99", "200", "10000")
        assertEquals("99\n200\n1000\n10000", RemoteConfigSync.formatSavedMediaIds(mixed))

        val huge = (1..(RemoteConfigContract.MAX_SAVED_MEDIA_IDS + 25)).map { it.toString() }.shuffled()
        val lines = RemoteConfigSync.formatSavedMediaIds(huge).lines()
        assertEquals(RemoteConfigContract.MAX_SAVED_MEDIA_IDS, lines.size)
        assertEquals("26", lines.first())
        assertEquals((RemoteConfigContract.MAX_SAVED_MEDIA_IDS + 25).toString(), lines.last())
    }

    @Test fun directoryCollectorExtractsUserSubfoldersAndFlagsUnreadableRoot() {
        val dcim = File(tempFolder.root, "DCIM/X").apply { mkdirs() }
        val userDir = File(dcim, "1534960200116908032(@kotomi0km)").apply { mkdirs() }
        File(userDir, "X_2125118892393779200_2125118892393779201_8c5da498-3b10-4ea2-8bad-f90e745a0352.jpg").writeText("img")
        File(userDir, "Video_1795928654708_345.mp4").writeText("other")
        File(userDir, ".X_1_2_8c5da498-3b10-4ea2-8bad-f90e745a0352.jpg.xblocker.tmp").writeText("tmp")
        File(dcim, "X_100_200_8c5da498-3b10-4ea2-8bad-f90e745a0352.mp4").writeText("root-video")
        File(dcim, ".nomedia").writeText("")

        val missingLegacy = File(tempFolder.root, "Download/X")
        val ids = LinkedHashSet<String>()
        assertTrue(SavedMediaLibrary.collectMediaIdsFromDirectories(listOf(dcim, missingLegacy), ids))
        assertEquals(setOf("2125118892393779201", "200"), ids)

        // An existing non-directory path returns false so callers can fall back to MediaStore/ledger.
        val brokenRoot = File(tempFolder.root, "not-a-dir").apply { writeText("x") }
        val fallbackIds = LinkedHashSet<String>()
        assertFalse(SavedMediaLibrary.collectMediaIdsFromDirectories(listOf(brokenRoot), fallbackIds))
    }
}
