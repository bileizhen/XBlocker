package io.github.xblocker

import android.content.Context
import android.content.pm.PackageManager
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.xblocker.core.ConfigCodec
import io.github.xblocker.core.FilterSettings
import io.github.xblocker.core.RuleEngine
import io.github.xblocker.core.Tweet
import io.github.xblocker.data.AppUpdates
import io.github.xblocker.data.Repository
import io.github.xblocker.hook.HostConfigCache
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class FpaCompatibilityTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Test fun fpaManifestRequiresOnlyLegacyApiAndXScope() {
        assumeTrue(BuildConfig.FPA_COMPAT)
        val app = context.packageManager.getApplicationInfo(context.packageName, PackageManager.GET_META_DATA)
        assertEquals(82, app.metaData.getInt("xposedminversion"))
        assertFalse(app.metaData.containsKey("xposedsharedprefs"))
        assertEquals(listOf("com.twitter.android"), context.resources.getStringArray(app.metaData.getInt("xposedscope")).toList())
        val providers = context.packageManager.getPackageInfo(context.packageName, PackageManager.GET_PROVIDERS).providers.orEmpty()
        assertFalse(providers.any { it.name.endsWith("XposedServiceProvider") })
        assertTrue(providers.any { it.name.endsWith("ModuleProvider") })
    }

    @Test fun savedHostConfigSurvivesNewCacheInstanceAndKeepsDisabledState() {
        withEmptyCache {
            val settings = FilterSettings(enabled = false, cloudEnabled = false, customRules = "fpa-test",
                whitelist = setOf("allowed"), blockReposts = true)
            val snapshot = JSONObject().put("settings", ConfigCodec.encode(settings)).put("cloud", "offline-rule").toString()
            HostConfigCache(context).save(snapshot)
            val recovered = HostConfigCache(context).read()
            assertEquals(snapshot, recovered)
            assertEquals(settings, ConfigCodec.decode(JSONObject(recovered!!).getJSONObject("settings")))
        }
    }

    @Test fun customRulesStillMatchFromCachedSnapshot() {
        withEmptyCache {
            val settings = FilterSettings(cloudEnabled = false, customRules = "fpa-test", whitelist = setOf("allowed"))
            HostConfigCache(context).save(JSONObject().put("settings", ConfigCodec.encode(settings)).put("cloud", "").toString())
            val saved = JSONObject(HostConfigCache(context).read()!!)
            val engine = RuleEngine(ConfigCodec.decode(saved.getJSONObject("settings")), saved.getString("cloud"))
            assertNotNull(engine.match(Tweet("1", "fpa-test", handle = "other", isReply = true)))
            assertNull(engine.match(Tweet("2", "fpa-test", handle = "allowed", isReply = true)))
        }
    }

    @Test fun invalidSnapshotCannotReplaceLastUsableConfiguration() {
        withEmptyCache {
            val cache = HostConfigCache(context)
            val valid = JSONObject().put("settings", ConfigCodec.encode(FilterSettings())).put("cloud", "safe").toString()
            cache.save(valid)
            for (bad in listOf("{", "{}", "{\"settings\":{},\"cloud\":null}", "x".repeat(1_000_001))) {
                assertTrue(runCatching { cache.save(bad) }.isFailure)
                assertEquals(valid, cache.read())
            }
        }
    }

    @Test fun legacyFpaSharedPreferencesMigratesToAtomicCacheFile() {
        withEmptyCache {
            val settings = FilterSettings(enabled = true, customRules = "legacy-migrate", whitelist = setOf("vip"))
            val legacySnapshot = JSONObject()
                .put("settings", ConfigCodec.encode(settings))
                .put("cloud", "legacy-cloud")
                .toString()
            val prefs = context.getSharedPreferences(HostConfigCache.LEGACY_PREFS_NAME, Context.MODE_PRIVATE)
            assertTrue(prefs.edit().putString("snapshot", legacySnapshot).commit())

            val recovered = HostConfigCache(context).read()
            assertEquals(legacySnapshot, recovered)
            assertEquals(settings, ConfigCodec.decode(JSONObject(recovered!!).getJSONObject("settings")))
        }
    }

    @Test fun fpaDoesNotOfferStandardEditionUpdatesOrSystemFocusHooks() {
        assumeTrue(BuildConfig.FPA_COMPAT)
        assertNull(AppUpdates.check())
        assertFalse(Repository(context).autoUpdate())
        assertFalse(Repository(context).focusNotification())
    }

    private fun withEmptyCache(block: () -> Unit) {
        // This is the module test UID, never X's actual private configuration.
        val cacheFile = HostConfigCache.cacheFile(context)
        val backupFile = java.io.File("${cacheFile.path}.bak")
        val previousCache = cacheFile.takeIf { it.isFile }?.readBytes()
        val previousBak = backupFile.takeIf { it.isFile }?.readBytes()
        cacheFile.delete()
        backupFile.delete()

        val prefs = context.getSharedPreferences(HostConfigCache.LEGACY_PREFS_NAME, Context.MODE_PRIVATE)
        val previousPrefs = prefs.getString("snapshot", null)
        context.deleteSharedPreferences(HostConfigCache.LEGACY_PREFS_NAME)
        try {
            block()
        } finally {
            cacheFile.delete()
            backupFile.delete()
            if (previousCache != null) {
                cacheFile.parentFile?.mkdirs()
                cacheFile.writeBytes(previousCache)
            }
            if (previousBak != null) {
                backupFile.parentFile?.mkdirs()
                backupFile.writeBytes(previousBak)
            }
            context.deleteSharedPreferences(HostConfigCache.LEGACY_PREFS_NAME)
            if (previousPrefs != null) {
                context.getSharedPreferences(HostConfigCache.LEGACY_PREFS_NAME, Context.MODE_PRIVATE)
                    .edit().putString("snapshot", previousPrefs).commit()
            }
        }
    }
}
