package io.github.xblocker.data

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.Process
import org.json.JSONObject
import java.io.FileNotFoundException

/** Configuration, diagnostics and user-initiated media downloads. Restricted to X's UID and our own UID. */
class ModuleProvider : ContentProvider() {
    override fun onCreate(): Boolean = true

    private fun requireAuthorizedCaller(ctx: android.content.Context) {
        val uid = Binder.getCallingUid()
        val packages = ctx.packageManager.getPackagesForUid(uid).orEmpty()
        if (uid != Process.myUid() && "com.twitter.android" !in packages) throw SecurityException("Caller not in module scope")
    }

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
        val ctx = requireNotNull(context)
        requireAuthorizedCaller(ctx)
        val repository = Repository(ctx)
        fun registerUser(request: Bundle, folder: String) {
            if (folder.isEmpty()) return
            MediaUserStore(ctx).save(folder, request.getString("userId").orEmpty(),
                request.getString("userHandle").orEmpty(), request.getString("userName"),
                request.getString("userAvatar"))
        }
        return when (method) {
            "prepareMediaDownload" -> {
                val identity = Binder.clearCallingIdentity()
                try {
                    val request = requireNotNull(extras)
                    val folder = request.getString("folder")?.take(64)
                    if (!folder.isNullOrEmpty() && !request.getString("userHandle").isNullOrEmpty()) {
                        registerUser(request, folder)
                    }
                    val history = io.github.xblocker.download.MediaDownloadHistory(ctx)
                    val batchId = folder?.takeIf { it.isNotEmpty() }?.let {
                        history.start(it, request.getString("userName"), request.getString("userHandle"),
                            request.getString("userAvatar"))
                    }
                    val entry = try {
                        io.github.xblocker.download.MediaStagingStore.prepare(
                            ctx,
                            request.getString("url").orEmpty(),
                            request.getString("tweetId").orEmpty(),
                            request.getString("mediaId").orEmpty(),
                            request.getString("type").orEmpty(),
                            folder,
                            batchId,
                        )
                    } catch (e: Exception) {
                        if (batchId != null) history.remove(batchId)
                        return Bundle().apply {
                            putBoolean("ready", false)
                            putString("message", e.message ?: "Invalid media request")
                        }
                    }
                    if (batchId != null) history.setTotal(batchId, 1)
                    Bundle().apply {
                        putBoolean("ready", true)
                        putString("token", entry.token)
                        putString("destination", entry.destination)
                        putString("stagingUri", "content://io.github.bileizhen.xblocker.bridge/staging/${entry.token}")
                    }
                } finally { Binder.restoreCallingIdentity(identity) }
            }
            "commitMediaDownload" -> {
                val identity = Binder.clearCallingIdentity()
                try {
                    val request = requireNotNull(extras)
                    val token = request.getString("token").orEmpty()
                    val mime = request.getString("mime").orEmpty()
                    val quiet = request.getBoolean("quiet", false)
                    val summaryCount = request.getInt("summaryCount", 1)
                    val saved = io.github.xblocker.download.MediaStagingStore.commit(ctx, token, mime, quiet, summaryCount)
                    Bundle().apply {
                        putBoolean("saved", true)
                        putString("uri", saved.uri.toString())
                        putString("filename", saved.filename)
                        putString("destination", saved.destination)
                        putLong("bytes", saved.bytes)
                    }
                } catch (e: Exception) {
                    Bundle().apply {
                        putBoolean("saved", false)
                        putString("message", e.message ?: "Could not save media")
                    }
                } finally { Binder.restoreCallingIdentity(identity) }
            }
            "abortMediaDownload" -> {
                val identity = Binder.clearCallingIdentity()
                try {
                    val request = requireNotNull(extras)
                    io.github.xblocker.download.MediaStagingStore.abort(
                        ctx,
                        request.getString("token").orEmpty(),
                        rateLimited = request.getBoolean("rateLimited", false),
                        recordFailure = request.getBoolean("recordFailure", true),
                    )
                    Bundle.EMPTY
                } finally { Binder.restoreCallingIdentity(identity) }
            }
            "downloadMedia" -> {
                val identity = Binder.clearCallingIdentity()
                try {
                    val request = requireNotNull(extras)
                    val folder = request.getString("folder")?.take(64)
                    if (!folder.isNullOrEmpty() && !request.getString("userHandle").isNullOrEmpty()) {
                        registerUser(request, folder)
                    }
                    val history = io.github.xblocker.download.MediaDownloadHistory(ctx)
                    val batchId = folder?.takeIf { it.isNotEmpty() }?.let {
                        history.start(it, request.getString("userName"), request.getString("userHandle"),
                            request.getString("userAvatar"))
                    }
                    val result = io.github.xblocker.download.MediaDownload.enqueue(ctx,
                        request.getString("url").orEmpty(), request.getString("tweetId").orEmpty(),
                        request.getString("mediaId").orEmpty(), request.getString("type").orEmpty(),
                        folder, batchId)
                    if (batchId != null) {
                        // A deduped "already queued" item is finished by the older batch record.
                        if (result.queued && !result.alreadyQueued) history.setTotal(batchId, 1) else history.remove(batchId)
                    }
                    Bundle().apply { putBoolean("queued", result.queued); putString("requestId", result.requestId); putString("message", result.message) }
                } finally { Binder.restoreCallingIdentity(identity) }
            }
            "registerMediaUser" -> {
                // Metadata for the per-user folder shown in the Media tab. Every field is re-validated by the store.
                val request = requireNotNull(extras)
                registerUser(request, io.github.xblocker.download.MediaDownloadPolicy.folder(request.getString("folder")))
                Bundle.EMPTY
            }
            "downloadMediaBatch" -> {
                val request = requireNotNull(extras)
                val folder = io.github.xblocker.download.MediaDownloadPolicy.folder(request.getString("folder"))
                val items = request.getString("items").orEmpty()
                require(items.length <= 1_000_000) { "Media batch too large" }
                registerUser(request, folder)
                val history = io.github.xblocker.download.MediaDownloadHistory(ctx)
                val batchId = history.start(folder, request.getString("userName"),
                    request.getString("userHandle"), request.getString("userAvatar"))
                // The provider runs under X's identity; WorkManager and the MediaStore dedupe scan
                // must execute with this app's identity.
                val identity = Binder.clearCallingIdentity()
                val result = try {
                    io.github.xblocker.download.MediaDownload.enqueueBatch(ctx, folder, items, batchId)
                } finally { Binder.restoreCallingIdentity(identity) }
                history.setTotal(batchId, result.queued)
                if (result.queued == 0) history.remove(batchId)
                Bundle().apply {
                    putInt("queued", result.queued); putInt("rejected", result.rejected)
                    putInt("skipped", result.skipped); putString("folder", result.folder)
                }
            }
            "savedMediaIds" -> {
                val identity = Binder.clearCallingIdentity()
                try {
                    val ids = SavedMediaLibrary.savedMediaIds(ctx)
                    val capped = if (ids.size > 15_000) ids.toList().takeLast(15_000) else ids
                    Bundle().apply {
                        putString("ids", capped.joinToString("\n"))
                        putInt("count", capped.size)
                    }
                } finally { Binder.restoreCallingIdentity(identity) }
            }
            "snapshot" -> Bundle().apply { putString("json", repository.snapshot()) }
            "report" -> {
                val payload = extras?.getString("json").orEmpty()
                require(payload.length <= 150_000)
                val report = JSONObject(payload)
                repository.report(report)
                UpdateActivationStore(ctx).observeHost(report)
                // X normally owns the live notification. Keep a module-owned fallback for
                // older clients that do not mark the report as X-owned.
                val identity = Binder.clearCallingIdentity()
                try {
                    if (!report.optBoolean("xOwned", false)) {
                        runCatching {
                            val diagnostics = repository.diagnostics()
                            if (repository.fluidCloud()) io.github.xblocker.fluid.FluidStatus.ensureChannels(ctx)
                                .let { io.github.xblocker.fluid.FluidStatus.onDiagnostics(ctx, diagnostics) }
                            else ctx.getSystemService(android.app.NotificationManager::class.java)?.cancel(io.github.xblocker.fluid.FluidStatus.CAPSULE_ID)
                            if (repository.focusNotification()) io.github.xblocker.fluid.FocusStatus.ensureChannels(ctx)
                                .let { io.github.xblocker.fluid.FocusStatus.onDiagnostics(ctx, diagnostics) }
                            else ctx.getSystemService(android.app.NotificationManager::class.java)?.cancel(io.github.xblocker.fluid.FocusStatus.NOTIFICATION_ID)
                        }.onFailure { android.util.Log.w("XBlocker.Fluid", "Report notification failed", it) }
                    }
                } finally {
                    Binder.restoreCallingIdentity(identity)
                }
                Bundle.EMPTY
            }
            else -> throw IllegalArgumentException("Unknown bridge operation")
        }
    }
    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        val ctx = requireNotNull(context)
        requireAuthorizedCaller(ctx)
        if (mode != "w" && mode != "wt") throw FileNotFoundException("Unsupported mode")
        val segments = uri.pathSegments
        if (segments.size != 2 || segments[0] != "staging") throw FileNotFoundException("Unknown path")
        val identity = Binder.clearCallingIdentity()
        return try {
            io.github.xblocker.download.MediaStagingStore.openWrite(segments[1])
        } finally {
            Binder.restoreCallingIdentity(identity)
        }
    }
    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor? = null
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = throw UnsupportedOperationException()
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = throw UnsupportedOperationException()
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = throw UnsupportedOperationException()
}
