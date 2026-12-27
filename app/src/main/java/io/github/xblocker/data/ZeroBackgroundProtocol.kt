package io.github.xblocker.data

import android.os.IBinder
import org.json.JSONObject
import java.security.MessageDigest
import java.util.Locale
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

enum class SyncMode(val wireValue: String) {
    ON_OPEN("on_open"),
    SILENT("silent"),
    LIVE_REPORT("live_report");

    companion object {
        fun fromWire(v: String?): SyncMode = entries.firstOrNull { it.wireValue == v } ?: ON_OPEN
    }
}

data class ConfigEnvelope(
    val cacheSchema: Int,
    val instanceId: String,
    val revision: Long,
    val updatedAt: Long,
    val payload: JSONObject,
    val source: String? = null,
    val pullSecret: String = "",
) {
    val payloadJson: String get() = payload.toString()
}

object RemoteConfigContract {
    const val REMOTE_PREFS_GROUP = "xblocker_config"
    const val KEY_SCHEMA_VERSION = "schema_version"
    const val SCHEMA_VERSION = 1
    const val KEY_INSTANCE_ID = "instance_id"
    const val KEY_REVISION = "revision"
    const val KEY_CONFIG_FILE = "config_file"
    const val KEY_SAVED_MEDIA_REV = "saved_media_rev"
    const val KEY_SAVED_MEDIA_FILE = "saved_media_file"
    const val KEY_PULL_SECRET = "pull_secret"
    const val CONFIG_FILE_PREFIX = "config_"
    const val CONFIG_FILE_SUFFIX = ".json"
    const val SAVED_MEDIA_FILE_PREFIX = "saved_media_ids_"
    const val SAVED_MEDIA_FILE_SUFFIX = ".txt"
    const val MAX_ENVELOPE_CHARS = 1_000_000
    const val MAX_SAVED_MEDIA_IDS = 15_000

    fun configFileName(rev: Long): String {
        require(rev >= 0L) { "Revision must be non-negative: $rev" }
        return "$CONFIG_FILE_PREFIX$rev$CONFIG_FILE_SUFFIX"
    }

    fun parseConfigRevision(name: String): Long? =
        parseRevision(name, CONFIG_FILE_PREFIX, CONFIG_FILE_SUFFIX)

    fun savedMediaFileName(rev: Long): String {
        require(rev >= 0L) { "Revision must be non-negative: $rev" }
        return "$SAVED_MEDIA_FILE_PREFIX$rev$SAVED_MEDIA_FILE_SUFFIX"
    }

    fun parseSavedMediaRevision(name: String): Long? =
        parseRevision(name, SAVED_MEDIA_FILE_PREFIX, SAVED_MEDIA_FILE_SUFFIX)

    fun wrapEnvelope(
        instanceId: String,
        revision: Long,
        updatedAt: Long,
        payloadJson: String,
        source: String? = null,
        pullSecret: String? = null,
    ): String {
        require(instanceId.isNotBlank()) { "instanceId must not be blank" }
        require(revision >= 0L) { "revision must be non-negative" }
        require(updatedAt >= 0L) { "updatedAt must be non-negative" }
        val payload = JSONObject(payloadJson)
        val envelope = JSONObject()
            .put("cacheSchema", SCHEMA_VERSION)
            .put("instanceId", instanceId)
            .put("revision", revision)
            .put("updatedAt", updatedAt)
            .put("payload", payload)
        if (!source.isNullOrBlank()) {
            envelope.put("source", source)
        }
        if (!pullSecret.isNullOrBlank()) {
            envelope.put("pullSecret", pullSecret)
        }
        val serialized = envelope.toString()
        require(serialized.length <= MAX_ENVELOPE_CHARS) {
            "Config envelope exceeds max length (${serialized.length} > $MAX_ENVELOPE_CHARS)"
        }
        return serialized
    }

    fun unwrapEnvelope(raw: String): ConfigEnvelope? {
        if (raw.isEmpty() || raw.length > MAX_ENVELOPE_CHARS) return null
        if (!raw.trimStart().startsWith("{")) return null
        val json = runCatching { JSONObject(raw) }.getOrNull() ?: return null
        val schema = json.optExactInt("cacheSchema") ?: return null
        if (schema != SCHEMA_VERSION) return null
        val instanceId = (json.opt("instanceId") as? String)?.takeIf { it.isNotBlank() } ?: return null
        val revision = json.optExactLong("revision")?.takeIf { it >= 0L } ?: return null
        val updatedAt = json.optExactLong("updatedAt")?.takeIf { it >= 0L } ?: return null
        val payload = json.optJSONObject("payload") ?: return null
        val source = (json.opt("source") as? String)?.takeIf { it.isNotBlank() }
        val pullSecret = (json.opt("pullSecret") as? String)?.takeIf { it.isNotBlank() }.orEmpty()
        return ConfigEnvelope(
            cacheSchema = schema,
            instanceId = instanceId,
            revision = revision,
            updatedAt = updatedAt,
            payload = payload,
            source = source,
            pullSecret = pullSecret,
        )
    }

    private fun parseRevision(name: String, prefix: String, suffix: String): Long? {
        if (name.length <= prefix.length + suffix.length) return null
        if (!name.startsWith(prefix) || !name.endsWith(suffix)) return null
        val digits = name.substring(prefix.length, name.length - suffix.length)
        if (digits.isEmpty() || !digits.all { it in '0'..'9' }) return null
        return digits.toLongOrNull()?.takeIf { it >= 0L }
    }

    private fun JSONObject.optExactInt(key: String): Int? = when (val value = opt(key)) {
        is Int -> value
        is Long -> value.takeIf { it in Int.MIN_VALUE..Int.MAX_VALUE }?.toInt()
        else -> null
    }

    private fun JSONObject.optExactLong(key: String): Long? = when (val value = opt(key)) {
        is Int -> value.toLong()
        is Long -> value
        else -> null
    }
}

object PullSyncProtocol {
    const val ACTION_PULL_SYNC = "io.github.xblocker.PULL_SYNC"
    const val EXTRA_BUNDLE = "pull"
    const val EXTRA_SENT_ELAPSED_MS = "sent_elapsed_ms"
    const val EXTRA_NONCE = "nonce"
    const val EXTRA_MAC = "mac"
    const val EXTRA_SINK = "sink"
    const val SINK_DESCRIPTOR = "io.github.xblocker.IPullSyncSink"
    const val TRANSACTION_REPORT_CHUNK = IBinder.FIRST_CALL_TRANSACTION + 1
    const val MAX_TTL_MS = 10_000L
    const val MAX_FUTURE_SKEW_MS = 2_000L
    const val MAX_CHUNK_BYTES = 150_000

    private const val HMAC_ALGORITHM = "HmacSHA256"
    private val HEX_CHARS = "0123456789abcdef".toCharArray()

    fun computeMac(secret: String, message: String): String {
        if (secret.isEmpty()) return ""
        val mac = Mac.getInstance(HMAC_ALGORITHM)
        mac.init(SecretKeySpec(secret.toByteArray(Charsets.UTF_8), HMAC_ALGORITHM))
        return toHex(mac.doFinal(message.toByteArray(Charsets.UTF_8)))
    }

    fun verifyMac(secret: String, message: String, candidate: String): Boolean {
        if (secret.isEmpty() || candidate.isEmpty()) return false
        val expected = computeMac(secret, message)
        if (expected.isEmpty()) return false
        val expectedBytes = expected.toByteArray(Charsets.US_ASCII)
        val candidateBytes = candidate.lowercase(Locale.ROOT).toByteArray(Charsets.US_ASCII)
        return MessageDigest.isEqual(expectedBytes, candidateBytes)
    }

    fun requestMacMessage(sentElapsedMs: Long, nonce: String): String = "$sentElapsedMs:$nonce"

    fun replyMacMessage(nonce: String): String = "reply:$nonce"

    fun isRequestFresh(sentElapsedMs: Long, nowElapsedMs: Long): Boolean {
        if (sentElapsedMs <= 0L) return false
        val age = nowElapsedMs - sentElapsedMs
        return age in -MAX_FUTURE_SKEW_MS..MAX_TTL_MS
    }

    private fun toHex(bytes: ByteArray): String {
        val out = CharArray(bytes.size * 2)
        for (i in bytes.indices) {
            val v = bytes[i].toInt() and 0xFF
            out[i * 2] = HEX_CHARS[v ushr 4]
            out[i * 2 + 1] = HEX_CHARS[v and 0x0F]
        }
        return String(out)
    }
}
