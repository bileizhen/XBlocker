package io.github.xblocker.hook

import android.util.Log
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface.ModuleLoadedParam
import io.github.libxposed.api.XposedModuleInterface.PackageReadyParam
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Pure libxposed API 101/102 module entrypoint for Standard builds.
 * Contains zero references to legacy de.robv.android.xposed.* classes.
 */
class ModernXHook : XposedModule() {
    @Volatile private var processName: String = ""
    private val bridge by lazy { ModernHookBridge(this) }

    override fun onModuleLoaded(param: ModuleLoadedParam) {
        processName = param.processName
        if (param.isSystemServer || !isTargetProcess(processName)) {
            if (apiVersion >= XposedInterface.API_102) detach()
            return
        }
        log(Log.INFO, TAG, "API $apiVersion entry loaded in $processName")
    }

    override fun onPackageReady(param: PackageReadyParam) {
        val currentProcess = processName
        if (currentProcess.isEmpty() || !isTargetProcess(currentProcess)) {
            if (apiVersion >= XposedInterface.API_102) detach()
            return
        }
        val pkg = param.packageName
        if (pkg == X_PACKAGE) {
            if (currentProcess != X_PACKAGE) return
            if (!twitterHandled.compareAndSet(false, true)) return
        } else if (pkg in OplusFluidCloudHook.TARGET_PACKAGES) {
            if (!handledSystemPackages.add(pkg)) return
        } else {
            return
        }
        XHook.handlePackage(bridge, pkg, param.classLoader, currentProcess)
    }

    private companion object {
        private const val TAG = "XBlocker"
        private const val X_PACKAGE = "com.twitter.android"
        private val twitterHandled = AtomicBoolean(false)
        private val handledSystemPackages = ConcurrentHashMap.newKeySet<String>()

        private fun isTargetProcess(processName: String): Boolean {
            if (processName == X_PACKAGE) return true
            val basePackage = processName.substringBefore(':')
            return basePackage in OplusFluidCloudHook.TARGET_PACKAGES
        }
    }
}
