package io.github.xblocker.download

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.provider.Settings
import androidx.core.content.FileProvider
import io.github.xblocker.BuildConfig
import io.github.xblocker.data.MediaUserStore
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream

data class LegacyMediaSummary(
    val fileCount: Int,
    val totalBytes: Long,
    val requiresPermissionToScan: Boolean,
) {
    val hasLegacy: Boolean get() = fileCount > 0 || requiresPermissionToScan
}

data class MigrationProgress(
    val done: Int,
    val total: Int,
    val moved: Int,
    val skipped: Int,
    val failed: Int,
)

/**
 * Manages the /storage/emulated/0/DCIM/X/ media root, optional .nomedia gallery hiding,
 * and one-shot migration from legacy /storage/emulated/0/Download/X/.
 */
internal object MediaStorage {
    private const val NOMEDIA = ".nomedia"

    fun rootDir(): File = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DCIM), "X")

    fun legacyDir(): File = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "X")

    fun folderDir(folder: String): File {
        val safe = MediaDownloadPolicy.folder(folder)
        return if (safe.isEmpty()) rootDir() else File(rootDir(), safe)
    }

    fun legacyFolderDir(folder: String): File {
        val safe = MediaDownloadPolicy.folder(folder)
        return if (safe.isEmpty()) legacyDir() else File(legacyDir(), safe)
    }

    fun hasAllFilesAccess(context: Context): Boolean = when {
        Build.VERSION.SDK_INT >= 30 -> Environment.isExternalStorageManager()
        Build.VERSION.SDK_INT == 29 ->
            context.checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED
        else -> true
    }

    fun allFilesAccessIntent(context: Context): Intent = if (Build.VERSION.SDK_INT >= 30) {
        Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:${context.packageName}"))
            .takeIf { it.resolveActivity(context.packageManager) != null }
            ?: Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)
    } else {
        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}"))
    }

    fun contentUriForFile(context: Context, file: File): Uri =
        FileProvider.getUriForFile(context, "${BuildConfig.APPLICATION_ID}.fileprovider", file)

    /** Ensures DCIM/X/.nomedia matches [hide] without triggering a full MediaStore rescan. */
    fun ensureNoMediaMarker(context: Context, hide: Boolean): Boolean {
        if (!hasAllFilesAccess(context)) return false
        return runCatching {
            val root = rootDir()
            val marker = File(root, NOMEDIA)
            if (hide) {
                if (!root.exists()) root.mkdirs()
                if (!marker.exists()) marker.createNewFile()
            } else {
                if (marker.exists()) marker.delete()
                root.listFiles()?.filter { it.isDirectory }?.forEach { sub ->
                    File(sub, NOMEDIA).takeIf { it.exists() }?.delete()
                }
            }
            true
        }.getOrDefault(false)
    }

    /**
     * Applies gallery visibility (.nomedia) to /storage/emulated/0/DCIM/X/ and asks
     * Android's MediaScanner to immediately hide or index media under that directory.
     */
    fun syncGalleryVisibility(context: Context, hide: Boolean): Boolean {
        if (!hasAllFilesAccess(context)) return false
        val root = rootDir()
        if (!ensureNoMediaMarker(context, hide)) return false
        val paths = mutableListOf<String>()
        val mimes = mutableListOf<String?>()
        if (hide) {
            val marker = File(root, NOMEDIA)
            paths += marker.absolutePath
            mimes += null
        }
        if (root.exists()) {
            paths += root.absolutePath
            mimes += null
            walkMediaFiles(root) { file ->
                paths += file.absolutePath
                mimes += if (hide) null else MediaDownloadPolicy.mimeFromFilename(file.name)
            }
            root.listFiles()?.filter { it.isDirectory }?.forEach { sub ->
                paths += sub.absolutePath
                mimes += null
            }
        }
        scanPaths(context, paths, mimes)
        return true
    }

    fun inspectLegacy(context: Context): LegacyMediaSummary {
        if (hasAllFilesAccess(context)) {
            val legacy = legacyDir()
            if (!legacy.exists() || !legacy.isDirectory) return LegacyMediaSummary(0, 0L, false)
            var count = 0
            var bytes = 0L
            walkAllRegularFiles(legacy) { file ->
                count++
                bytes += file.length().coerceAtLeast(0L)
            }
            return LegacyMediaSummary(count, bytes, false)
        }
        var count = 0
        var bytes = 0L
        if (Build.VERSION.SDK_INT >= 29) {
            runCatching {
                context.contentResolver.query(
                    MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                    arrayOf(MediaStore.Downloads.SIZE),
                    "${MediaStore.Downloads.RELATIVE_PATH} LIKE ? AND ${MediaStore.Downloads.IS_PENDING} = 0",
                    arrayOf("${MediaDownloadPolicy.LEGACY_RELATIVE_PATH}%"),
                    null,
                )?.use { cursor ->
                    while (cursor.moveToNext()) {
                        count++
                        bytes += cursor.getLong(0).coerceAtLeast(0L)
                    }
                }
            }
        }
        val hasPriorRecords = count > 0 ||
            MediaUserStore(context).all().isNotEmpty() ||
            MediaDownloadHistory(context).recent().isNotEmpty() ||
            context.applicationContext.getSharedPreferences("media_downloads", Context.MODE_PRIVATE).all.isNotEmpty()
        return LegacyMediaSummary(count, bytes, requiresPermissionToScan = hasPriorRecords)
    }

    fun migrateLegacyToDcim(
        context: Context,
        hideFromGallery: Boolean,
        onProgress: (MigrationProgress) -> Unit = {},
    ): MigrationProgress {
        if (!hasAllFilesAccess(context)) return MigrationProgress(0, 0, 0, 0, 0)
        val legacy = legacyDir()
        val destRoot = rootDir()
        if (!destRoot.exists()) destRoot.mkdirs()
        ensureNoMediaMarker(context, hideFromGallery)
        if (!legacy.exists() || !legacy.isDirectory) {
            syncGalleryVisibility(context, hideFromGallery)
            return MigrationProgress(0, 0, 0, 0, 0)
        }
        val sources = mutableListOf<File>()
        walkAllRegularFiles(legacy) { sources += it }
        val total = sources.size
        if (total == 0) {
            pruneEmptyDirs(legacy)
            syncGalleryVisibility(context, hideFromGallery)
            return MigrationProgress(0, 0, 0, 0, 0)
        }
        var done = 0
        var moved = 0
        var skipped = 0
        var failed = 0
        val removedOldPaths = mutableListOf<String>()
        onProgress(MigrationProgress(0, total, 0, 0, 0))
        val legacyCanonical = legacy.canonicalFile
        for (source in sources) {
            val outcome = runCatching {
                val rel = source.canonicalFile.relativeTo(legacyCanonical).path
                val initialTarget = File(destRoot, rel)
                val targetDir = initialTarget.parentFile ?: destRoot
                if (!targetDir.exists()) targetDir.mkdirs()
                val finalTarget = if (initialTarget.exists() && initialTarget.isFile) {
                    if (sameContent(source, initialTarget)) {
                        if (source.delete()) removedOldPaths += source.absolutePath
                        return@runCatching MoveOutcome.SKIPPED
                    }
                    val unique = MediaDownloadPolicy.uniqueTargetName(initialTarget.name) { File(targetDir, it).exists() }
                    File(targetDir, unique)
                } else initialTarget
                val mtime = source.lastModified()
                if (moveFile(source, finalTarget)) {
                    if (mtime > 0L) finalTarget.setLastModified(mtime)
                    removedOldPaths += source.absolutePath
                    MoveOutcome.MOVED
                } else MoveOutcome.FAILED
            }.getOrDefault(MoveOutcome.FAILED)
            when (outcome) {
                MoveOutcome.MOVED -> moved++
                MoveOutcome.SKIPPED -> skipped++
                MoveOutcome.FAILED -> failed++
            }
            done++
            onProgress(MigrationProgress(done, total, moved, skipped, failed))
        }
        pruneEmptyDirs(legacy)
        // Notify MediaScanner about deleted legacy paths so stale Download/X entries disappear.
        if (removedOldPaths.isNotEmpty()) {
            scanPaths(context, removedOldPaths + legacy.absolutePath, List(removedOldPaths.size + 1) { null })
        }
        syncGalleryVisibility(context, hideFromGallery)
        return MigrationProgress(done, total, moved, skipped, failed)
    }

    private enum class MoveOutcome { MOVED, SKIPPED, FAILED }

    private fun moveFile(source: File, target: File): Boolean {
        if (source.renameTo(target)) return true
        val tmp = File(target.parentFile, ".${target.name}.xblocker.tmp")
        return try {
            FileInputStream(source).use { input ->
                FileOutputStream(tmp).use { output ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        output.write(buffer, 0, read)
                    }
                    output.flush()
                    runCatching { output.fd.sync() }
                }
            }
            if (tmp.length() != source.length()) {
                tmp.delete()
                return false
            }
            if (!tmp.renameTo(target)) {
                tmp.delete()
                return false
            }
            source.delete()
            true
        } catch (_: Exception) {
            tmp.delete()
            false
        }
    }

    private fun sameContent(a: File, b: File): Boolean {
        if (a.length() != b.length()) return false
        val bufA = ByteArray(16 * 1024)
        val bufB = ByteArray(16 * 1024)
        return runCatching {
            FileInputStream(a).use { inA ->
                FileInputStream(b).use { inB ->
                    while (true) {
                        val rA = inA.read(bufA)
                        val rB = inB.read(bufB)
                        if (rA != rB) return@runCatching false
                        if (rA < 0) return@runCatching true
                        for (i in 0 until rA) if (bufA[i] != bufB[i]) return@runCatching false
                    }
                }
            }
            false
        }.getOrDefault(false)
    }

    private fun walkAllRegularFiles(dir: File, visitor: (File) -> Unit) {
        val entries = dir.listFiles() ?: return
        for (entry in entries) {
            if (entry.isDirectory) {
                if (!entry.name.startsWith(".")) walkAllRegularFiles(entry, visitor)
            } else if (entry.isFile) {
                if (entry.name == NOMEDIA || entry.name.startsWith(".") || entry.name.endsWith(".xblocker.tmp")) continue
                visitor(entry)
            }
        }
    }

    private fun walkMediaFiles(dir: File, visitor: (File) -> Unit) {
        walkAllRegularFiles(dir) { file ->
            if (MediaDownloadPolicy.mimeFromFilename(file.name) != null) visitor(file)
        }
    }

    private fun pruneEmptyDirs(dir: File) {
        val entries = dir.listFiles() ?: return
        for (entry in entries) {
            if (entry.isDirectory) pruneEmptyDirs(entry)
        }
        val remaining = dir.listFiles().orEmpty()
        if (remaining.isEmpty() || (remaining.size == 1 && remaining[0].name == NOMEDIA)) {
            remaining.forEach { it.delete() }
            dir.delete()
        }
    }

    internal fun scanPaths(context: Context, paths: List<String>, mimes: List<String?>) {
        if (paths.isEmpty()) return
        // Batch calls to avoid Binder transaction limits on large media libraries.
        val chunkSize = 200
        var index = 0
        while (index < paths.size) {
            val end = minOf(index + chunkSize, paths.size)
            val slicePaths = paths.subList(index, end).toTypedArray()
            val sliceMimes = mimes.subList(index, end).toTypedArray()
            runCatching { MediaScannerConnection.scanFile(context.applicationContext, slicePaths, sliceMimes, null) }
            index = end
        }
    }
}
