package io.github.xblocker.data

import android.content.ContentUris
import android.content.Context
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import io.github.xblocker.download.MediaDownloadPolicy
import io.github.xblocker.download.MediaStorage
import java.io.File

internal data class SavedMediaItem(
    val uri: Uri,
    val name: String,
    val mime: String,
    val size: Long,
    val added: Long,
    val file: File? = null,
) {
    val video get() = mime.startsWith("video/")
}

internal data class SavedMediaGroup(val folder: String, val items: List<SavedMediaItem>) {
    val count get() = items.size
    val bytes get() = items.sumOf { it.size }
    val latest get() = items.maxOfOrNull { it.added } ?: 0L
    val userId: String? get() = USER_FOLDER.matchEntire(folder)?.groupValues?.getOrNull(1)
    val handle: String? get() = USER_FOLDER.matchEntire(folder)?.groupValues?.getOrNull(2)

    private companion object { val USER_FOLDER = Regex("^(\\d+)\\(@([A-Za-z0-9_]+)\\)$") }
}

/**
 * View over saved media under DCIM/X/ (and any unmigrated legacy files under Download/X/).
 * Reads directly from disk when All Files Access is granted so .nomedia hidden albums remain
 * fully browsable here, and falls back to MediaStore queries otherwise.
 */
internal object SavedMediaLibrary {
    private const val DCIM_PREFIX = MediaDownloadPolicy.ROOT_RELATIVE_PATH
    private const val LEGACY_PREFIX = MediaDownloadPolicy.LEGACY_RELATIVE_PATH

    fun savedMediaIds(context: Context): Set<String> {
        if (Build.VERSION.SDK_INT < 29) return emptySet()
        val ids = LinkedHashSet<String>()
        val hasAllFiles = runCatching { MediaStorage.hasAllFilesAccess(context) }.getOrDefault(false)
        if (hasAllFiles) {
            val readable = collectMediaIdsFromDirectories(
                listOf(MediaStorage.rootDir(), MediaStorage.legacyDir()),
                ids,
            )
            if (readable) return ids
        }
        collectMediaIdsFromMediaStore(context, MediaStore.Images.Media.EXTERNAL_CONTENT_URI, DCIM_PREFIX, ids)
        collectMediaIdsFromMediaStore(context, MediaStore.Video.Media.EXTERNAL_CONTENT_URI, DCIM_PREFIX, ids)
        collectMediaIdsFromMediaStore(context, MediaStore.Downloads.EXTERNAL_CONTENT_URI, LEGACY_PREFIX, ids)
        runCatching { ids += io.github.xblocker.download.MediaDownloadLedger(context).allMediaIds() }
        return ids
    }

    internal fun collectMediaIdsFromDirectories(roots: Iterable<File>, out: MutableSet<String>): Boolean {
        var allReadable = true
        for (root in roots) {
            if (!collectMediaIdsFromDirectory(root, out)) {
                allReadable = false
            }
        }
        return allReadable
    }

    internal fun collectMediaIdsFromDirectory(root: File, out: MutableSet<String>): Boolean {
        val exists = runCatching { root.exists() }.getOrDefault(false)
        if (!exists) return true
        val isDir = runCatching { root.isDirectory }.getOrDefault(false)
        if (!isDir) return false
        val entries = runCatching { root.listFiles() }.getOrNull() ?: return false
        for (entry in entries) {
            val name = runCatching { entry.name }.getOrNull() ?: continue
            if (name.startsWith(".")) continue
            if (runCatching { entry.isFile }.getOrDefault(false)) {
                MediaDownloadPolicy.extractMediaIdFromFilename(name)?.let(out::add)
            } else if (runCatching { entry.isDirectory }.getOrDefault(false)) {
                runCatching { entry.list() }.getOrNull()?.forEach { childName ->
                    MediaDownloadPolicy.extractMediaIdFromFilename(childName)?.let(out::add)
                }
            }
        }
        return true
    }

    private fun collectMediaIdsFromMediaStore(
        context: Context,
        collection: Uri,
        prefix: String,
        out: MutableSet<String>,
    ) {
        val projection = arrayOf(MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.MediaColumns.RELATIVE_PATH)
        val resolved = runCatching {
            context.contentResolver.query(
                collection, projection,
                "${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ? AND ${MediaStore.MediaColumns.IS_PENDING} = 0",
                arrayOf("$prefix%"), null,
            )
        }.getOrNull() ?: runCatching {
            context.contentResolver.query(collection, projection, null, null, null)
        }.getOrNull() ?: return
        runCatching {
            resolved.use { cursor ->
                val nameCol = cursor.getColumnIndex(MediaStore.MediaColumns.DISPLAY_NAME)
                val pathCol = cursor.getColumnIndex(MediaStore.MediaColumns.RELATIVE_PATH)
                if (nameCol < 0 || pathCol < 0) return@use
                while (cursor.moveToNext()) {
                    val path = cursor.getString(pathCol).orEmpty()
                    if (!path.startsWith(prefix)) continue
                    MediaDownloadPolicy.extractMediaIdFromFilename(cursor.getString(nameCol).orEmpty())?.let(out::add)
                }
            }
        }
    }

    fun groups(context: Context): List<SavedMediaGroup> {
        if (Build.VERSION.SDK_INT < 29) return emptyList()
        val seen = linkedMapOf<Pair<String, String>, SavedMediaItem>()
        if (MediaStorage.hasAllFilesAccess(context)) {
            collectFromDirectory(context, MediaStorage.rootDir(), seen)
            collectFromDirectory(context, MediaStorage.legacyDir(), seen)
        } else {
            collectFromMediaStore(context, MediaStore.Images.Media.EXTERNAL_CONTENT_URI, DCIM_PREFIX, seen)
            collectFromMediaStore(context, MediaStore.Video.Media.EXTERNAL_CONTENT_URI, DCIM_PREFIX, seen)
            collectFromMediaStore(context, MediaStore.Downloads.EXTERNAL_CONTENT_URI, LEGACY_PREFIX, seen)
        }
        return seen.entries.groupBy({ it.key.first }, { it.value })
            .map { (folder, list) -> SavedMediaGroup(folder, list.sortedByDescending { it.added }) }
            .sortedByDescending { it.latest }
    }

    private fun collectFromDirectory(context: Context, root: File, out: MutableMap<Pair<String, String>, SavedMediaItem>) {
        if (!root.exists() || !root.isDirectory) return
        val entries = root.listFiles() ?: return
        for (entry in entries) {
            if (entry.name.startsWith(".")) continue
            if (entry.isFile) {
                addFileItem(context, "", entry, out)
            } else if (entry.isDirectory) {
                val folder = entry.name
                entry.listFiles()?.forEach { child ->
                    if (child.isFile && !child.name.startsWith(".")) addFileItem(context, folder, child, out)
                }
            }
        }
    }

    private fun addFileItem(context: Context, folder: String, file: File, out: MutableMap<Pair<String, String>, SavedMediaItem>) {
        if (file.name.endsWith(".xblocker.tmp")) return
        val mime = MediaDownloadPolicy.mimeFromFilename(file.name) ?: return
        val key = folder to file.name
        if (key in out) return
        val uri = runCatching { MediaStorage.contentUriForFile(context, file) }.getOrNull() ?: return
        out[key] = SavedMediaItem(
            uri = uri,
            name = file.name,
            mime = mime,
            size = file.length().coerceAtLeast(0L),
            added = (file.lastModified() / 1000L).coerceAtLeast(0L),
            file = file,
        )
    }

    private fun collectFromMediaStore(
        context: Context,
        collection: Uri,
        prefix: String,
        out: MutableMap<Pair<String, String>, SavedMediaItem>,
    ) {
        val projection = arrayOf(
            MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.MediaColumns.MIME_TYPE,
            MediaStore.MediaColumns.RELATIVE_PATH, MediaStore.MediaColumns.SIZE, MediaStore.MediaColumns.DATE_ADDED,
        )
        val resolved = runCatching {
            context.contentResolver.query(
                collection, projection,
                "${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ? AND ${MediaStore.MediaColumns.IS_PENDING} = 0",
                arrayOf("$prefix%"), null,
            )
        }.getOrNull() ?: runCatching {
            context.contentResolver.query(collection, projection, null, null, null)
        }.getOrNull() ?: return
        resolved.use { cursor ->
            val idColumn = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns._ID)
            val nameColumn = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DISPLAY_NAME)
            val mimeColumn = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.MIME_TYPE)
            val pathColumn = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.RELATIVE_PATH)
            val sizeColumn = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.SIZE)
            val addedColumn = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DATE_ADDED)
            while (cursor.moveToNext()) {
                val mime = cursor.getString(mimeColumn).orEmpty()
                if (!mime.startsWith("image/") && !mime.startsWith("video/")) continue
                val path = cursor.getString(pathColumn).orEmpty()
                if (!path.startsWith(prefix)) continue
                val folder = path.removePrefix(prefix).trim('/')
                val name = cursor.getString(nameColumn).orEmpty()
                val key = folder to name
                if (key in out) continue
                out[key] = SavedMediaItem(
                    uri = ContentUris.withAppendedId(collection, cursor.getLong(idColumn)),
                    name = name,
                    mime = mime,
                    size = cursor.getLong(sizeColumn),
                    added = cursor.getLong(addedColumn),
                )
            }
        }
    }

    fun deleteItem(context: Context, item: SavedMediaItem): Boolean {
        val local = item.file
        if (local != null) {
            val deleted = runCatching { !local.exists() || local.delete() }.getOrDefault(false)
            if (deleted) {
                val parent = local.parentFile
                if (parent != null && parent != MediaStorage.rootDir() && parent != MediaStorage.legacyDir()) {
                    val remaining = parent.listFiles().orEmpty()
                    if (remaining.isEmpty()) runCatching { parent.delete() }
                }
                MediaStorage.scanPaths(context, listOf(local.absolutePath), listOf(null))
            }
            return deleted
        }
        return runCatching { context.contentResolver.delete(item.uri, null, null) > 0 }.getOrDefault(false)
    }

    /** Deletes every saved media item of one folder; returns removed and failed counts. */
    fun deleteFolder(context: Context, folder: String): Pair<Int, Int> {
        if (Build.VERSION.SDK_INT < 29) return 0 to 0
        val group = groups(context).firstOrNull { it.folder == folder } ?: return 0 to 0
        var removed = 0
        var failed = 0
        for (item in group.items) {
            if (deleteItem(context, item)) removed++ else failed++
        }
        return removed to failed
    }
}
