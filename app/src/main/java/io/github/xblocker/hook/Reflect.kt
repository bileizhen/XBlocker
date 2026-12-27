package io.github.xblocker.hook

import android.app.Application
import java.lang.reflect.Method

/** Pure-Kotlin/JDK reflection helpers replacing legacy XposedHelpers calls. */
internal object Reflect {
    fun findClassIfExists(name: String, loader: ClassLoader?): Class<*>? =
        runCatching { Class.forName(name, false, loader) }.getOrNull()

    fun findClass(name: String, loader: ClassLoader?): Class<*> =
        Class.forName(name, false, loader)

    fun declaredMethod(clazz: Class<*>, name: String, vararg paramTypes: Class<*>): Method {
        var current: Class<*>? = clazz
        while (current != null) {
            try {
                return current.getDeclaredMethod(name, *paramTypes).apply { isAccessible = true }
            } catch (_: NoSuchMethodException) {
                current = current.superclass
            }
        }
        throw NoSuchMethodException("${clazz.name}.$name(${paramTypes.joinToString { it.name }})")
    }

    fun currentApplication(): Application? = runCatching {
        val activityThread = Class.forName("android.app.ActivityThread", false, null)
        val method = activityThread.getDeclaredMethod("currentApplication").apply { isAccessible = true }
        method.invoke(null) as? Application
    }.getOrNull()
}
