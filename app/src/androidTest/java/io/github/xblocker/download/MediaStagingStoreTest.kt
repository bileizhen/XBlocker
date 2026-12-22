package io.github.xblocker.download

import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.xblocker.data.SavedMediaLibrary
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.io.FileOutputStream

/** Proves ModuleProvider's staged FD handoff validates and publishes media into DCIM/X/<folder>/. */
@RunWith(AndroidJUnit4::class)
class MediaStagingStoreTest {
    private val bridge = Uri.parse("content://io.github.bileizhen.xblocker.bridge")

    @Test fun prepareStreamAndCommitPublishesImageToUserFolder() {
        assumeTrue(Build.VERSION.SDK_INT >= 29)
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val resolver = context.contentResolver
        val suffix = System.currentTimeMillis() % 100000
        val folder = "777000111(@xbstage_$suffix)"
        val jpegBytes = ByteArrayOutputStream().apply {
            val bitmap = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888)
            try { bitmap.compress(Bitmap.CompressFormat.JPEG, 90, this) } finally { bitmap.recycle() }
        }.toByteArray()

        val prepare = resolver.call(bridge, "prepareMediaDownload", null, Bundle().apply {
            putString("url", "https://pbs.twimg.com/media/StageTest?format=jpg&name=orig")
            putString("tweetId", "100200300")
            putString("mediaId", "400500600")
            putString("type", "image")
            putString("folder", folder)
            putString("userId", "777000111")
            putString("userHandle", "xbstage_$suffix")
            putString("userName", "Stage Test")
        })
        assertNotNull(prepare)
        assertTrue(prepare!!.getString("message").orEmpty(), prepare.getBoolean("ready"))
        val token = prepare.getString("token")!!
        val stagingUri = Uri.parse(prepare.getString("stagingUri")!!)
        assertEquals("DCIM/X/$folder/", prepare.getString("destination"))

        resolver.openFileDescriptor(stagingUri, "w")!!.use { pfd ->
            FileOutputStream(pfd.fileDescriptor).use { it.write(jpegBytes) }
        }

        val commit = resolver.call(bridge, "commitMediaDownload", null, Bundle().apply {
            putString("token", token)
            putString("mime", "image/jpeg")
        })
        assertNotNull(commit)
        assertTrue(commit!!.getString("message").orEmpty(), commit.getBoolean("saved"))
        val filename = commit.getString("filename")!!
        assertEquals(jpegBytes.size.toLong(), commit.getLong("bytes"))

        try {
            val group = SavedMediaLibrary.groups(context).firstOrNull { it.folder == folder }
            assertNotNull("Expected published image in SavedMediaLibrary group $folder", group)
            assertEquals(1, group!!.count)
            assertEquals(filename, group.items.single().name)
            val savedIds = resolver.call(bridge, "savedMediaIds", null, null)?.getString("ids").orEmpty().lines().toSet()
            assertTrue("Expected mediaId 400500600 in savedMediaIds", "400500600" in savedIds)
        } finally {
            SavedMediaLibrary.deleteFolder(context, folder)
            MediaDownloadLedger(context).clear(folder)
        }
        val afterDelete = resolver.call(bridge, "savedMediaIds", null, null)?.getString("ids").orEmpty().lines().toSet()
        assertFalse("Expected deleted mediaId 400500600 removed from savedMediaIds", "400500600" in afterDelete)
    }

    @Test fun commitRejectsMismatchedMagicBytesAndCleansUp() {
        assumeTrue(Build.VERSION.SDK_INT >= 29)
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val resolver = context.contentResolver
        val suffix = System.currentTimeMillis() % 100000
        val folder = "777000222(@xbbad_$suffix)"

        val prepare = resolver.call(bridge, "prepareMediaDownload", null, Bundle().apply {
            putString("url", "https://pbs.twimg.com/media/BadTest?format=jpg&name=orig")
            putString("tweetId", "100200301")
            putString("mediaId", "400500601")
            putString("type", "image")
            putString("folder", folder)
        })!!
        assertTrue(prepare.getBoolean("ready"))
        val token = prepare.getString("token")!!
        val stagingUri = Uri.parse(prepare.getString("stagingUri")!!)

        resolver.openFileDescriptor(stagingUri, "w")!!.use { pfd ->
            FileOutputStream(pfd.fileDescriptor).use { it.write("<html>not a jpeg</html>".toByteArray()) }
        }

        val commit = resolver.call(bridge, "commitMediaDownload", null, Bundle().apply {
            putString("token", token)
            putString("mime", "image/jpeg")
        })!!
        assertFalse(commit.getBoolean("saved"))
        assertFalse(MediaStorage.folderDir(folder).exists())
    }
}
