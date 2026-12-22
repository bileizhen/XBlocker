package io.github.xblocker.download

import java.net.URI
import java.security.MessageDigest
import java.util.Locale

/** This endpoint accepts public X CDN media, never arbitrary web downloads or authenticated requests. */
internal object MediaDownloadPolicy {
    enum class Kind(val mime: String, val extension: String, val maxBytes: Long) {
        IMAGE("image/jpeg", "jpg", 32L * 1024 * 1024),
        VIDEO("video/mp4", "mp4", 512L * 1024 * 1024),
    }

    fun kind(type: String): Kind = when (type.lowercase(Locale.ROOT)) {
        "image", "photo" -> Kind.IMAGE
        "video", "animated_gif" -> Kind.VIDEO
        else -> throw IllegalArgumentException("Unsupported media type")
    }

    fun validateUrl(raw: String, kind: Kind): URI {
        require(raw.length in 1..4096 && raw.none { it.isWhitespace() || it.isISOControl() }) { "Invalid media URL" }
        val uri = URI(raw)
        require(uri.scheme.equals("https", true) && uri.rawUserInfo == null && uri.fragment == null &&
            (uri.port == -1 || uri.port == 443)) { "Only HTTPS CDN URLs are supported" }
        val path = uri.path.orEmpty()
        when (kind) {
            Kind.IMAGE -> require(uri.host.equals("pbs.twimg.com", true) && path.startsWith("/media/") &&
                path.length > "/media/".length) { "Invalid photo CDN URL" }
            Kind.VIDEO -> require(uri.host.equals("video.twimg.com", true) &&
                path.endsWith(".mp4", true) && path.length > 5) { "Only direct X MP4 URLs are supported" }
        }
        return uri
    }

    fun validateId(value: String): String {
        require(value.length in 1..80 && value.all { it.isLetterOrDigit() && it.code < 128 || it == '_' || it == '-' }) {
            "Invalid media identifier"
        }
        return value
    }

    /**
     * Optional per-user subfolder under DCIM/X, e.g. "123456(@handle)". Kept to a strict
     * character set so neither the host nor WorkManager input can escape the media root.
     */
    fun folder(raw: String?): String {
        val value = raw.orEmpty().trim()
        if (value.isEmpty()) return ""
        require(value.length <= 64 && value.none { it.isISOControl() || it in "/\\:" } &&
            !value.contains("..") && value.all { it.isLetterOrDigit() || it in "_@()-" }) { "Invalid media folder" }
        return value
    }

    const val ROOT_RELATIVE_PATH = "DCIM/X/"
    const val LEGACY_RELATIVE_PATH = "Download/X/"

    /** MediaStore RELATIVE_PATH always ends with a slash. */
    fun relativePath(folder: String): String = if (folder.isEmpty()) ROOT_RELATIVE_PATH else "$ROOT_RELATIVE_PATH$folder/"

    fun legacyRelativePath(folder: String): String = if (folder.isEmpty()) LEGACY_RELATIVE_PATH else "$LEGACY_RELATIVE_PATH$folder/"

    fun mimeFromFilename(name: String): String? = when (name.substringAfterLast('.', "").lowercase(Locale.ROOT)) {
        "jpg", "jpeg" -> "image/jpeg"
        "png" -> "image/png"
        "webp" -> "image/webp"
        "gif" -> "image/gif"
        "mp4", "m4v" -> "video/mp4"
        "webm" -> "video/webm"
        "mov" -> "video/quicktime"
        else -> null
    }

    private const val UUID_SUFFIX =
        "[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}(?: \\(\\d+\\))?\\.[A-Za-z0-9]+$"
    private val NUMERIC_SAVED_FILENAME = Regex("^X_(\\d{1,32})_(\\d{1,32})_$UUID_SUFFIX", RegexOption.IGNORE_CASE)
    private val GENERIC_SAVED_FILENAME = Regex("^X_(.+)_$UUID_SUFFIX", RegexOption.IGNORE_CASE)

    /** Extracts the Twitter mediaId from an XBlocker saved filename X_<tweetId>_<mediaId>_<uuid>.<ext>. */
    fun extractMediaIdFromFilename(name: String): String? {
        if (name.startsWith(".") || name.endsWith(".xblocker.tmp")) return null
        if (mimeFromFilename(name) == null) return null
        NUMERIC_SAVED_FILENAME.find(name)?.let { return it.groupValues[2] }
        val body = GENERIC_SAVED_FILENAME.matchEntire(name)?.groupValues?.getOrNull(1) ?: return null
        val mid = body.length / 2
        if (body.length >= 3 && body.length % 2 == 1 && body[mid] == '_' &&
            body.regionMatches(0, body, mid + 1, mid)) {
            return body.substring(0, mid)
        }
        val sep = body.indexOf('_')
        return if (sep in 1 until body.lastIndex) body.substring(sep + 1) else null
    }

    /** Generates a collision-free filename in the same directory when migrating files with identical names. */
    fun uniqueTargetName(name: String, exists: (String) -> Boolean): String {
        if (!exists(name)) return name
        val dot = name.lastIndexOf('.')
        val stem = if (dot > 0) name.substring(0, dot) else name
        val suffix = if (dot > 0) name.substring(dot) else ""
        var index = 1
        while (index < 10_000) {
            val candidate = "$stem ($index)$suffix"
            if (!exists(candidate)) return candidate
            index++
        }
        return "${stem}_${System.currentTimeMillis()}$suffix"
    }

    fun key(url: String, tweetId: String, mediaId: String): String = MessageDigest.getInstance("SHA-256")
        .digest("$tweetId\n$mediaId\n$url".toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }

    fun contentType(header: String?, kind: Kind): String {
        val value = header.orEmpty().substringBefore(';').trim().lowercase(Locale.ROOT)
        require(when (kind) {
            Kind.IMAGE -> value in setOf("image/jpeg", "image/png", "image/webp", "image/gif")
            Kind.VIDEO -> value == "video/mp4"
        }) { "Unexpected media content type" }
        return value
    }

    fun extension(mime: String): String = when (mime) {
        "image/jpeg" -> "jpg"
        "image/png" -> "png"
        "image/webp" -> "webp"
        "image/gif" -> "gif"
        "video/mp4" -> "mp4"
        else -> throw IllegalArgumentException("Unsupported media content type")
    }

    fun verifyHeader(bytes: ByteArray, count: Int, mime: String) {
        fun ascii(offset: Int, text: String): Boolean = count >= offset + text.length &&
            text.indices.all { bytes[offset + it].toInt().and(255) == text[it].code }
        val valid = when (mime) {
            "image/jpeg" -> count >= 3 && bytes[0] == 0xff.toByte() && bytes[1] == 0xd8.toByte() && bytes[2] == 0xff.toByte()
            "image/png" -> count >= 8 && bytes.take(8).toByteArray().contentEquals(byteArrayOf(137.toByte(), 80, 78, 71, 13, 10, 26, 10))
            "image/webp" -> ascii(0, "RIFF") && ascii(8, "WEBP")
            "image/gif" -> ascii(0, "GIF87a") || ascii(0, "GIF89a")
            "video/mp4" -> ascii(4, "ftyp")
            else -> false
        }
        require(valid) { "Media bytes do not match their content type" }
    }
}
