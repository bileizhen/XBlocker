package io.github.xblocker.hook

import android.content.Context
import android.content.pm.PackageManager
import android.os.Binder
import android.os.Process
import android.util.Log
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Small, package-scoped compatibility hooks for ColorOS Fluid Cloud.
 *
 * ColorOS has changed its registration implementation between releases. We
 * therefore only hook the stable permission and whitelist seams that are
 * present in public implementations. The normal promoted notification path
 * remains the source of the actual capsule data.
 */
internal object OplusFluidCloudHook {
    private const val TAG = "XBlocker.FluidCloud"
    private const val MODULE_PACKAGE = "io.github.bileizhen.xblocker"
    private const val ASSISTANT_PERMISSION = "com.oplus.permission.safe.ASSISTANT"
    /** Holds frontBlackList and sibling RUS lists; obfuscated single-letter name per build. */
    private const val SEEDLING_STATE_CLASS = "com.oplus.systemui.plugins.seedling.state.g"
    /** frontBlackList on current ColorOS builds: entries are exempt from the front-app filter. */
    private const val SEEDLING_FRONT_LIST_FIELD = "b"
    private const val FRONT_EXEMPT_PACKAGE = "com.twitter.android"

    val TARGET_PACKAGES: Set<String> = setOf(
        "com.android.systemui",
        "com.oplus.systemui.plugins",
        "com.oplus.pantanal.ums",
        "com.coloros.assistantscreen",
    )

    private val hookedMethods = Collections.newSetFromMap(ConcurrentHashMap<Method, Boolean>())
    private val frontExemptionInstalled = AtomicBoolean(false)

    fun install(bridge: HookBridge, packageName: String, classLoader: ClassLoader) {
        when (packageName) {
            "com.android.systemui", "com.oplus.systemui.plugins" -> {
                hookMediaWhitelist(bridge, classLoader)
                hookPresentation(bridge, classLoader)
            }
            "com.oplus.pantanal.ums", "com.coloros.assistantscreen" -> hookAssistantPermission(bridge, classLoader)
        }
    }

    private fun hookAssistantPermission(bridge: HookBridge, classLoader: ClassLoader) {
        // ContextImpl is used by provider and service processes. ContextWrapper
        // is included for ColorOS wrappers that override the check themselves.
        listOf("android.app.ContextImpl", "android.content.ContextWrapper").forEach { className ->
            val clazz = Reflect.findClassIfExists(className, classLoader) ?: return@forEach
            clazz.declaredMethods
                .filter { method ->
                    !Modifier.isAbstract(method.modifiers) &&
                        method.name == "checkCallingPermission" &&
                        method.parameterTypes.contentEquals(arrayOf(String::class.java))
                }
                .forEach { method ->
                    if (!hookedMethods.add(method)) return@forEach
                    bridge.hookBefore(method) { param ->
                        if (param.argOrNull(0) != ASSISTANT_PERMISSION) return@hookBefore
                        val context = param.thisObject as? Context ?: return@hookBefore
                        val callingUid = Binder.getCallingUid()
                        if (callingUid == Process.myUid()) return@hookBefore
                        val packages = runCatching {
                            context.packageManager.getPackagesForUid(callingUid).orEmpty()
                        }.getOrDefault(emptyArray())
                        if (MODULE_PACKAGE !in packages) return@hookBefore
                        param.returnEarly(PackageManager.PERMISSION_GRANTED)
                        bridge.log("$TAG: allowed $ASSISTANT_PERMISSION for $MODULE_PACKAGE")
                    }
                }
        }
    }

    private fun hookMediaWhitelist(bridge: HookBridge, classLoader: ClassLoader) {
        val clazz = Reflect.findClassIfExists(
            "com.oplus.systemui.media.seedling.rus.OplusMediaRusUpdateManager",
            classLoader,
        ) ?: return
        clazz.declaredMethods
            .filter { !Modifier.isAbstract(it.modifiers) && it.name == "getRusWhiteList" && it.parameterTypes.isEmpty() }
            .forEach { method ->
                if (!hookedMethods.add(method)) return@forEach
                bridge.hookAfter(method) { param ->
                    val list = param.result as? MutableList<Any?> ?: return@hookAfter
                    if (list.any { it == MODULE_PACKAGE }) return@hookAfter
                    runCatching { list.add(MODULE_PACKAGE) }
                        .onSuccess { bridge.log("$TAG: added XBlocker to Oplus media whitelist") }
                        .onFailure { Log.d(TAG, "media whitelist is immutable", it) }
                }
            }
    }

    /**
     * ColorOS's AppFrontInterceptor marks a live alert as "front" when the posting package is
     * the foreground app and is absent from the seedling state's frontBlackList; the card
     * repository then drops it "due to front app" as soon as the expanded card collapses.
     * Our capsule is posted by X itself, so without an exemption it is invisible exactly
     * while the user is inside X. The seedling classes live in a plugin classloader inside
     * the SystemUI process, so wait for the state class to load, then keep X present in the
     * exemption list, re-applying after every config reload.
     */
    private fun hookPresentation(bridge: HookBridge, classLoader: ClassLoader) {
        if (!frontExemptionInstalled.compareAndSet(false, true)) return
        runCatching {
            val loadClassMethod = Reflect.declaredMethod(
                ClassLoader::class.java, "loadClass",
                String::class.java, Boolean::class.javaPrimitiveType!!,
            )
            bridge.hookAfter(loadClassMethod) { param ->
                when (param.arg(0)) {
                    SEEDLING_STATE_CLASS -> (param.result as? Class<*>)?.let { onSeedlingStateLoaded(bridge, it) }
                    OplusCapsuleAutoExpandHook.MODEL_CLASS ->
                        (param.result as? Class<*>)?.let { OplusCapsuleAutoExpandHook.install(bridge, it) }
                }
            }
            // Also cover classes already visible when this process installs its hooks.
            Reflect.findClassIfExists(SEEDLING_STATE_CLASS, classLoader)?.let { onSeedlingStateLoaded(bridge, it) }
            Reflect.findClassIfExists(OplusCapsuleAutoExpandHook.MODEL_CLASS, classLoader)
                ?.let { OplusCapsuleAutoExpandHook.install(bridge, it) }
        }.onFailure { bridge.log("$TAG: front exemption hook failed: ${it.javaClass.simpleName}") }
    }

    /**
     * The seedling state class is the one plugin entry still crossing the reflective
     * loadClass seam. Internal model classes such as the capsule decision class resolve
     * through native DEX linking and never appear there, so 0.2.8-rc.1's wait never ended
     * and the automatic-expansion hook never installed on the device. Resolve the model
     * straight from the plugin loader as soon as that loader becomes reachable.
     */
    private fun onSeedlingStateLoaded(bridge: HookBridge, clazz: Class<*>) {
        hookStateReload(bridge, clazz)
        val loader = clazz.classLoader ?: return
        runCatching { loader.loadClass(OplusCapsuleAutoExpandHook.MODEL_CLASS) }
            .onFailure {
                bridge.log("$TAG: capsule model not in seedling loader: ${it.javaClass.simpleName}")
            }
            .getOrNull()
            ?.let { OplusCapsuleAutoExpandHook.install(bridge, it) }
    }

    private fun hookStateReload(bridge: HookBridge, clazz: Class<*>) {
        val initializers = clazz.declaredMethods.filter {
            !Modifier.isAbstract(it.modifiers) &&
                it.parameterTypes.contentEquals(arrayOf(Context::class.java)) &&
                it.returnType == Void.TYPE
        }
        for (method in initializers) {
            if (!hookedMethods.add(method)) continue
            bridge.hookAfter(method) { param ->
                param.thisObject?.let { exemptFrontPackage(bridge, clazz, it) }
            }
        }
        bridge.log("$TAG: watching seedling front exemption list (${initializers.size} reload methods)")
    }

    private fun exemptFrontPackage(bridge: HookBridge, clazz: Class<*>, instance: Any) {
        runCatching {
            val field = clazz.getDeclaredField(SEEDLING_FRONT_LIST_FIELD)
            field.isAccessible = true
            val current = field.get(instance) as? Array<String?>
            if (current != null && FRONT_EXEMPT_PACKAGE in current) return
            field.set(instance, (current?.toList() ?: emptyList()).plus(FRONT_EXEMPT_PACKAGE).toTypedArray())
            bridge.log("$TAG: exempted $FRONT_EXEMPT_PACKAGE from the front-app capsule filter")
        }.onFailure { bridge.log("$TAG: front exemption update failed: ${it.javaClass.simpleName}: ${it.message?.take(120)}") }
    }
}
