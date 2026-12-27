package io.github.xblocker.download

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import io.github.xblocker.data.Repository
import java.io.File
import java.io.FileInputStream
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.io.IOException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Stages media bytes streamed by X's foreground process into an app-private cache file via
 * ModuleProvider.openFile, then validates and atomically publishes them into DCIM/X/.
 *
 * Performing the HTTPS transfer in X's foreground process avoids OEM background tombstone
 * freezers (such as ColorOS HANS / OAppNetControlService) killing XBlocker's sockets mid-transfer,
 * and inherits X's per-app VPN/proxy routing without needing extra background exemptions.
 */
internal object MediaStagingStore {
    private const val STAGING_DIR = "media_staging"
    private const val STALE_MILLIS = 30L * 60L * 1000L
    private const val MAX_ACTIVE = 32
    private val UUID_PATTERN = Regex("^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$")

    data class Entry(
        val token: String,
        val folder: String,
        val destination: String,
        val tweetId: String,
        val mediaId: String,
        val kind: MediaDownloadPolicy.Kind,
        val batchId: String?,
        val file: File,
        val createdAt: Long,
    )

    data class CommitResult(
        val uri: Uri,
        val filename: String,
        val destination: String,
        val bytes: Long,
    )

    private val entries = ConcurrentHashMap<String, Entry>()

    fun prepare(
        context: Context,
        url: String,
        tweetId: String,
        mediaId: String,
        type: String,
        folder: String?,
        batchId: String?,
    ): Entry {
        require(Build.VERSION.SDK_INT >= 29) { "Android 10 or later is required to save to DCIM/X" }
        val kind = MediaDownloadPolicy.kind(type)
        MediaDownloadPolicy.validateUrl(url, kind)
        val safeTweetId = MediaDownloadPolicy.validateId(tweetId)
        val safeMediaId = MediaDownloadPolicy.validateId(mediaId)
        val safeFolder = MediaDownloadPolicy.folder(folder)
        val destination = MediaDownloadPolicy.relativePath(safeFolder)

        val dir = stagingDir(context)
        pruneStale(dir)
        val token = UUID.randomUUID().toString()
        val file = File(dir, "$token.tmp")
        val entry = Entry(
            token = token,
            folder = safeFolder,
            destination = destination,
            tweetId = safeTweetId,
            mediaId = safeMediaId,
            kind = kind,
            batchId = batchId,
            file = file,
            createdAt = System.currentTimeMillis(),
        )
        entries[token] = entry
        return entry
    }

    fun openWrite(token: String): ParcelFileDescriptor {
        if (!UUID_PATTERN.matches(token)) throw FileNotFoundException("Invalid staging token")
        val entry = entries[token] ?: throw FileNotFoundException("Unknown staging token")
        entry.file.parentFile?.mkdirs()
        return ParcelFileDescriptor.open(
            entry.file,
            ParcelFileDescriptor.MODE_CREATE or ParcelFileDescriptor.MODE_WRITE_ONLY or ParcelFileDescriptor.MODE_TRUNCATE,
        )
    }

    fun commit(
        context: Context,
        token: String,
        mime: String,
        quiet: Boolean = false,
        summaryCount: Int = 1,
    ): CommitResult {
        require(Build.VERSION.SDK_INT >= 29) { "Android 10 or later is required to save to DCIM/X" }
        require(UUID_PATTERN.matches(token)) { "Invalid staging token" }
        val entry = entries.remove(token) ?: throw IllegalArgumentException("Unknown staging token")
        val appContext = context.applicationContext
        var pendingMediaStore: Uri? = null
        var pendingTempFile: File? = null
        var targetDir: File? = null
        try {
            val safeMime = MediaDownloadPolicy.contentType(mime, entry.kind)
            val staged = entry.file
            require(staged.isFile) { "Staged media file missing" }
            val size = staged.length()
            require(size in 1..entry.kind.maxBytes) { "Staged media size out of range" }
            val header = ByteArray(12)
            val count = FileInputStream(staged).use { it.read(header) }
            MediaDownloadPolicy.verifyHeader(header, count.coerceAtLeast(0), safeMime)

            val filename = "X_${entry.tweetId}_${entry.mediaId}_${entry.token}.${MediaDownloadPolicy.extension(safeMime)}"
            val uri: Uri = if (MediaStorage.hasAllFilesAccess(appContext)) {
                val hide = runCatching { Repository(appContext).hideMediaFromGallery() }.getOrDefault(true)
                MediaStorage.ensureNoMediaMarker(appContext, hide)
                val dir = MediaStorage.folderDir(entry.folder)
                targetDir = dir
                if (!dir.exists() && !dir.mkdirs()) throw IOException("Could not create ${entry.destination} directory")
                val finalFile = File(dir, filename)
                val tempFile = File(dir, ".$filename.xblocker.tmp")
                pendingTempFile = tempFile
                var copied = 0L
                FileInputStream(staged).use { input ->
                    FileOutputStream(tempFile).use { output ->
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            val read = input.read(buffer)
                            if (read < 0) break
                            copied += read
                            require(copied <= entry.kind.maxBytes) { "Media exceeds download size limit" }
                            output.write(buffer, 0, read)
                        }
                        output.flush()
                    }
                }
                require(copied == size) { "Incomplete staged media copy" }
                if (finalFile.exists()) finalFile.delete()
                if (!tempFile.renameTo(finalFile)) throw IOException("Could not publish ${entry.destination} file")
                pendingTempFile = null
                if (!hide) {
                    runCatching {
                        MediaScannerConnection.scanFile(appContext, arrayOf(finalFile.absolutePath), arrayOf(safeMime), null)
                    }
                }
                MediaStorage.contentUriForFile(appContext, finalFile)
            } else {
                val resolver = appContext.contentResolver
                val collection = when (entry.kind) {
                    MediaDownloadPolicy.Kind.IMAGE -> MediaStore.Images.Media.EXTERNAL_CONTENT_URI
                    MediaDownloadPolicy.Kind.VIDEO -> MediaStore.Video.Media.EXTERNAL_CONTENT_URI
                }
                val values = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, filename)
                    put(MediaStore.MediaColumns.MIME_TYPE, safeMime)
                    put(MediaStore.MediaColumns.RELATIVE_PATH, entry.destination)
                    put(MediaStore.MediaColumns.IS_PENDING, 1)
                    put(MediaStore.MediaColumns.DATE_EXPIRES, System.currentTimeMillis() / 1000 + 24 * 60 * 60)
                }
                val inserted = resolver.insert(collection, values)
                    ?: throw IOException("Could not create ${entry.destination} file")
                pendingMediaStore = inserted
                var copied = 0L
                resolver.openOutputStream(inserted, "w")?.use { output ->
                    FileInputStream(staged).use { input ->
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            val read = input.read(buffer)
                            if (read < 0) break
                            copied += read
                            require(copied <= entry.kind.maxBytes) { "Media exceeds download size limit" }
                            output.write(buffer, 0, read)
                        }
                        output.flush()
                    }
                } ?: throw IOException("Could not open ${entry.destination} file")
                require(copied == size) { "Incomplete staged media copy" }
                val published = resolver.update(inserted, ContentValues().apply {
                    put(MediaStore.MediaColumns.IS_PENDING, 0)
                    putNull(MediaStore.MediaColumns.DATE_EXPIRES)
                }, null, null)
                require(published == 1) { "Could not publish media download" }
                pendingMediaStore = null
                inserted
            }

            val ledger = MediaDownloadLedger(appContext)
            ledger.record(entry.folder, listOf(ledger.key(entry.tweetId, entry.mediaId)))
            MediaDownloadHistory(appContext).finish(entry.batchId, success = true)
            io.github.xblocker.data.RemoteConfigSync.syncSavedMediaIdsAsync(appContext)
            if (!quiet) {
                notifySaved(appContext, entry.token, filename, entry.destination, uri, safeMime, summaryCount.coerceAtLeast(1))
            }
            return CommitResult(uri, filename, entry.destination, size)
        } catch (e: Exception) {
            MediaDownloadHistory(appContext).finish(entry.batchId, success = false)
            throw e
        } finally {
            runCatching { entry.file.delete() }
            pendingTempFile?.let { tmp ->
                runCatching { tmp.delete() }
                targetDir?.let(::pruneEmptySubfolder)
            }
            pendingMediaStore?.let { uri ->
                runCatching { appContext.contentResolver.delete(uri, null, null) }
            }
        }
    }

    fun abort(context: Context, token: String, rateLimited: Boolean = false, recordFailure: Boolean = true) {
        if (!UUID_PATTERN.matches(token)) return
        val entry = entries.remove(token) ?: return
        runCatching { entry.file.delete() }
        if (recordFailure) {
            MediaDownloadHistory(context.applicationContext).finish(entry.batchId, success = false, rateLimited = rateLimited)
        } else if (!entry.batchId.isNullOrEmpty()) {
            MediaDownloadHistory(context.applicationContext).remove(entry.batchId)
        }
    }

    private fun stagingDir(context: Context): File = File(context.applicationContext.cacheDir, STAGING_DIR).apply {
        if (!exists()) mkdirs()
    }

    private fun pruneStale(dir: File) {
        val cutoff = System.currentTimeMillis() - STALE_MILLIS
        val iterator = entries.entries.iterator()
        while (iterator.hasNext()) {
            val item = iterator.next().value
            if (item.createdAt < cutoff) {
                iterator.remove()
                runCatching { item.file.delete() }
            }
        }
        if (entries.size >= MAX_ACTIVE) {
            entries.values.sortedBy { it.createdAt }.take(entries.size - MAX_ACTIVE + 1).forEach { old ->
                entries.remove(old.token)
                runCatching { old.file.delete() }
            }
        }
        dir.listFiles()?.forEach { file ->
            val token = file.name.removeSuffix(".tmp")
            if (!entries.containsKey(token) && file.lastModified() < cutoff) {
                runCatching { file.delete() }
            }
        }
    }

    internal fun pruneEmptySubfolder(dir: File) {
        if (dir == MediaStorage.rootDir() || dir == MediaStorage.legacyDir()) return
        val remaining = dir.listFiles().orEmpty()
        if (remaining.isEmpty()) runCatching { dir.delete() }
    }

    private fun notifySaved(
        context: Context,
        tag: String,
        filename: String,
        destination: String,
        uri: Uri,
        mime: String,
        summaryCount: Int = 1,
    ) {
        if (Build.VERSION.SDK_INT >= 33 && context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
        runCatching {
            val chinese = context.resources.configuration.locales[0].language == "zh"
            val manager = context.getSystemService(NotificationManager::class.java) ?: return
            manager.createNotificationChannel(
                NotificationChannel("media_downloads", if (chinese) "媒体下载" else "Media downloads", NotificationManager.IMPORTANCE_LOW),
            )
            val view = Intent(Intent.ACTION_VIEW).setDataAndType(uri, mime).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            val pending = PendingIntent.getActivity(context, tag.hashCode(), view, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            val title = if (summaryCount > 1) {
                if (chinese) "已保存 $summaryCount 个媒体到 $destination" else "Saved $summaryCount media to $destination"
            } else {
                if (chinese) "已保存到 $destination" else "Saved to $destination"
            }
            val notification = Notification.Builder(context, "media_downloads")
                .setSmallIcon(android.R.drawable.stat_sys_download_done)
                .setContentTitle(title)
                .setContentText(filename)
                .setOnlyAlertOnce(true)
                .setAutoCancel(true)
                .setContentIntent(pending)
                .build()
            manager.notify(tag, 1, notification)
        }
    }
}
