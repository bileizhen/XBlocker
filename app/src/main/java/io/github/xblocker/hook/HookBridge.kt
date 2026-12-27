package io.github.xblocker.hook

import android.content.SharedPreferences
import android.os.ParcelFileDescriptor
import android.util.Log
import java.lang.reflect.Executable

/** Pre-invocation call view passed to [HookBridge.hookBefore] and [HookBridge.hookBeforeAfter]. */
internal interface BeforeCall {
    val thisObject: Any?
    val argCount: Int
    fun arg(index: Int): Any?
    fun argOrNull(index: Int): Any? = if (index in 0 until argCount) arg(index) else null
    fun setArg(index: Int, value: Any?)
    fun returnEarly(value: Any?)
}

/** Post-invocation call view passed to [HookBridge.hookAfter] and [HookBridge.hookBeforeAfter]. */
internal interface AfterCall {
    val thisObject: Any?
    val argCount: Int
    fun arg(index: Int): Any?
    fun argOrNull(index: Int): Any? = if (index in 0 until argCount) arg(index) else null
    fun copyArgs(): Array<Any?>
    val result: Any?
    val throwable: Throwable?
    fun setResult(value: Any?)
}

/**
 * Framework-agnostic hooking abstraction shared by Standard (libxposed API 101/102)
 * and FPA (legacy Xposed API 82) builds.
 */
internal interface HookBridge {
    val isModernApi: Boolean
    val apiVersion: Int
    val supportsRemoteConfig: Boolean
    val moduleApkPath: String?

    fun hookBefore(target: Executable, onBefore: (BeforeCall) -> Unit)

    fun hookAfter(
        target: Executable,
        includeThrowable: Boolean = false,
        onAfter: (AfterCall) -> Unit,
    )

    /**
     * Installs a paired before+after hook where [onAfter] is guaranteed to execute even if the
     * target executable throws an exception (or if [onBefore] triggers an early return).
     */
    fun hookBeforeAfter(
        target: Executable,
        onBefore: (BeforeCall) -> Any?,
        onAfter: (AfterCall, state: Any?) -> Unit,
    )

    fun log(priority: Int, tag: String, message: String)

    fun log(message: String) = log(Log.INFO, "XBlocker", message)

    fun getRemotePreferences(group: String): SharedPreferences? = null

    fun listRemoteFiles(): Array<String> = emptyArray()

    fun openRemoteFile(name: String): ParcelFileDescriptor? = null
}
