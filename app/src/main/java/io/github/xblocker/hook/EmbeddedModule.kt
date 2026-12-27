package io.github.xblocker.hook

import android.content.Context
import io.github.xblocker.BuildConfig
import java.io.File
import java.util.zip.ZipFile

/**
 * Resolves the module APK (bypassing PackageManager / HMA whenever possible) to load
 * bundled fallback assets such as `assets/keywords.txt`.
 */
internal object EmbeddedModule {
    @Volatile var apkPath: String? = null

    fun paths(context: Context, moduleApkPath: String? = null): List<String> {
        val candidates = buildList {
            moduleApkPath?.takeIf { it.isNotBlank() }?.let(::add)
            apkPath?.takeIf { it.isNotBlank() }?.let(::add)
            addAll(DexKitLocator.classLoaderApkPaths())
            DexKitLocator.moduleApkPaths(context)
                .filterNot { it.endsWith(".so") }
                .forEach(::add)
            runCatching { context.packageManager.getApplicationInfo(BuildConfig.APPLICATION_ID, 0).sourceDir }
                .getOrNull()?.takeIf { it.isNotBlank() }?.let(::add)
        }
        return candidates.distinct().filter { File(it).isFile && File(it).canRead() }
    }

    fun keywordsOrNull(context: Context, moduleApkPath: String? = null): String? =
        readKeywordsFromPaths(paths(context, moduleApkPath))

    fun keywords(context: Context, moduleApkPath: String? = null): String =
        keywordsOrNull(context, moduleApkPath)
            ?: error("Embedded module keywords unavailable; install and open the matching XBlocker APK")

    internal fun readKeywordsFromPaths(paths: Iterable<String>): String? =
        paths.firstNotNullOfOrNull { path ->
            runCatching {
                val file = File(path)
                if (!file.isFile || !file.canRead()) return@runCatching null
                ZipFile(file).use { zip ->
                    zip.getEntry("assets/keywords.txt")?.let { entry ->
                        zip.getInputStream(entry).bufferedReader(Charsets.UTF_8).use { it.readText() }
                    }
                }
            }.getOrNull()
        }
}
