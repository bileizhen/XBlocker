package io.github.xblocker.hook

import android.content.Context
import android.util.AtomicFile
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/** Minimal atomic file store abstraction so hook persistence uses android.util.AtomicFile on Android and stays pure-JVM testable. */
internal interface AtomicFileStorage {
    val baseFile: File
    fun exists(): Boolean
    fun readUtf8(maxBytes: Int): String?
    fun writeUtf8(content: String)
    fun delete()
}

internal class AndroidAtomicFileStorage(override val baseFile: File) : AtomicFileStorage {
    private val atomicFile = AtomicFile(baseFile)

    override fun exists(): Boolean = baseFile.exists() || backupFile().exists()

    override fun readUtf8(maxBytes: Int): String? {
        if (!exists()) return null
        return try {
            atomicFile.openRead().use { input ->
                readBoundedUtf8(input, maxBytes)
            }
        } catch (_: FileNotFoundException) {
            null
        }
    }

    override fun writeUtf8(content: String) {
        baseFile.parentFile?.mkdirs()
        val bytes = content.toByteArray(Charsets.UTF_8)
        var stream: FileOutputStream? = null
        try {
            stream = atomicFile.startWrite()
            stream.write(bytes)
            atomicFile.finishWrite(stream)
            stream = null
        } finally {
            if (stream != null) {
                runCatching { atomicFile.failWrite(stream) }
            }
        }
    }

    override fun delete() {
        runCatching { atomicFile.delete() }
        runCatching { backupFile().delete() }
    }

    private fun backupFile(): File = File("${baseFile.path}.bak")
}

/** Pure-JVM atomic file store used by host unit tests where android.util.AtomicFile is stubbed. */
internal class JvmAtomicFileStorage(override val baseFile: File) : AtomicFileStorage {
    override fun exists(): Boolean = baseFile.exists()

    override fun readUtf8(maxBytes: Int): String? {
        if (!baseFile.isFile) return null
        return baseFile.inputStream().use { readBoundedUtf8(it, maxBytes) }
    }

    override fun writeUtf8(content: String) {
        baseFile.parentFile?.mkdirs()
        val tmp = File(baseFile.parentFile, "${baseFile.name}.tmp")
        FileOutputStream(tmp).use { out ->
            out.write(content.toByteArray(Charsets.UTF_8))
            out.fd.sync()
        }
        try {
            Files.move(tmp.toPath(), baseFile.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } catch (_: Exception) {
            Files.move(tmp.toPath(), baseFile.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }

    override fun delete() {
        runCatching { baseFile.delete() }
        runCatching { File(baseFile.parentFile, "${baseFile.name}.tmp").delete() }
        runCatching { File("${baseFile.path}.bak").delete() }
    }
}

internal fun readBoundedUtf8(input: InputStream, maxBytes: Int): String? {
    val out = ByteArrayOutputStream()
    val buffer = ByteArray(8 * 1024)
    var total = 0
    while (true) {
        val read = input.read(buffer)
        if (read < 0) break
        total += read
        if (total > maxBytes) return null
        out.write(buffer, 0, read)
    }
    return String(out.toByteArray(), Charsets.UTF_8)
}

internal fun xblockerPrivateDir(context: Context): File {
    val base = runCatching { context.noBackupFilesDir }.getOrNull()
        ?: runCatching { context.filesDir }.getOrNull()
        ?: File(context.dataDir, "no_backup")
    return File(base, "xblocker")
}
