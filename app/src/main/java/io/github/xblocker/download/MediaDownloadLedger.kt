package io.github.xblocker.download

import android.content.Context
import org.json.JSONArray

/**
 * Remembers media already saved under each Download/X folder so repeat "download all" runs skip
 * them. Keys are tweetId_mediaId, matching the file names the worker writes.
 */
internal class MediaDownloadLedger(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("media_downloads", Context.MODE_PRIVATE)

    fun key(tweetId: String, mediaId: String) = "${tweetId}_$mediaId"

    fun keys(folder: String): MutableSet<String> = synchronized(LOCK) { read(folder).toMutableSet() }

    fun record(folder: String, keys: Collection<String>) = synchronized(LOCK) {
        if (folder.isEmpty() || keys.isEmpty()) return@synchronized
        val all = read(folder).toMutableSet()
        all += keys
        val trimmed = if (all.size > 4000) all.toList().takeLast(4000) else all.toList()
        prefs.edit().putString(folder, JSONArray(trimmed).toString()).apply()
    }

    /** A deleted folder must be downloadable again from scratch. */
    fun clear(folder: String) = synchronized(LOCK) {
        if (folder.isNotEmpty()) prefs.edit().remove(folder).apply()
    }

    /** A failed download should stay retryable on the next run. */
    fun forget(folder: String, key: String) = synchronized(LOCK) {
        if (folder.isEmpty()) return@synchronized
        val all = read(folder).toMutableSet()
        if (all.remove(key)) prefs.edit().putString(folder, JSONArray(all.toList()).toString()).apply()
    }

    /** Returns every mediaId currently recorded across all folders (used when direct disk scan is unavailable). */
    fun allMediaIds(): Set<String> = synchronized(LOCK) {
        val ids = LinkedHashSet<String>()
        for ((_, raw) in prefs.all) {
            val text = raw as? String ?: continue
            runCatching {
                val array = JSONArray(text)
                for (i in 0 until array.length()) {
                    val entry = array.optString(i)
                    if (entry.isEmpty()) continue
                    val mid = entry.length / 2
                    val id = if (entry.length >= 3 && entry.length % 2 == 1 && entry[mid] == '_' &&
                        entry.regionMatches(0, entry, mid + 1, mid)) {
                        entry.substring(0, mid)
                    } else {
                        val sep = entry.indexOf('_')
                        if (sep in 1 until entry.lastIndex) entry.substring(sep + 1) else entry
                    }
                    if (id.isNotEmpty()) ids += id
                }
            }
        }
        ids
    }

    private companion object { val LOCK = Any() }

    private fun read(folder: String): Set<String> = runCatching {
        val array = JSONArray(prefs.getString(folder, "[]") ?: "[]")
        (0 until array.length()).mapNotNull { index ->
            array.optString(index).takeIf { it.isNotEmpty() }
        }.toSet()
    }.getOrDefault(emptySet())
}