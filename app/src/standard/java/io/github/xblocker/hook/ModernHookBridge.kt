package io.github.xblocker.hook

import android.content.SharedPreferences
import android.os.ParcelFileDescriptor
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedModule
import java.lang.reflect.Executable

/** libxposed API 101/102 HookBridge implementation for Standard builds. */
internal class ModernHookBridge(private val module: XposedModule) : HookBridge {
    override val isModernApi: Boolean = true
    override val apiVersion: Int get() = module.apiVersion
    override val supportsRemoteConfig: Boolean
        get() = (module.frameworkProperties and XposedInterface.PROP_CAP_REMOTE) != 0L
    override val moduleApkPath: String?
        get() = runCatching { module.moduleApplicationInfo.sourceDir }.getOrNull()

    override fun hookBefore(target: Executable, onBefore: (BeforeCall) -> Unit) {
        val paramCount = target.parameterCount
        module.hook(target).intercept { chain ->
            val call = ModernBeforeCall(chain, paramCount)
            onBefore(call)
            when {
                call.earlyReturned -> call.earlyResult
                call.mutatedArgs != null -> chain.proceed(call.mutatedArgs!!)
                else -> chain.proceed()
            }
        }
    }

    override fun hookAfter(
        target: Executable,
        includeThrowable: Boolean,
        onAfter: (AfterCall) -> Unit,
    ) {
        val paramCount = target.parameterCount
        module.hook(target).intercept { chain ->
            if (!includeThrowable) {
                val result = chain.proceed()
                val call = ModernAfterCall(chain, paramCount, null, result, null)
                onAfter(call)
                return@intercept if (call.resultModified) call.result else result
            }
            var result: Any? = null
            var thrown: Throwable? = null
            try {
                result = chain.proceed()
            } catch (t: Throwable) {
                thrown = t
            }
            val call = ModernAfterCall(chain, paramCount, null, result, thrown)
            onAfter(call)
            when {
                call.resultModified -> call.result
                thrown != null -> throw thrown
                else -> result
            }
        }
    }

    override fun hookBeforeAfter(
        target: Executable,
        onBefore: (BeforeCall) -> Any?,
        onAfter: (AfterCall, state: Any?) -> Unit,
    ) {
        val paramCount = target.parameterCount
        module.hook(target).intercept { chain ->
            val before = ModernBeforeCall(chain, paramCount)
            val state = onBefore(before)
            var result: Any? = null
            var thrown: Throwable? = null
            try {
                result = when {
                    before.earlyReturned -> before.earlyResult
                    before.mutatedArgs != null -> chain.proceed(before.mutatedArgs!!)
                    else -> chain.proceed()
                }
            } catch (t: Throwable) {
                thrown = t
            } finally {
                val after = ModernAfterCall(chain, paramCount, before.mutatedArgs, result, thrown)
                onAfter(after, state)
                if (after.resultModified) {
                    result = after.result
                    thrown = null
                }
            }
            if (thrown != null) throw thrown
            result
        }
    }

    override fun log(priority: Int, tag: String, message: String) {
        module.log(priority, tag, message)
    }

    override fun getRemotePreferences(group: String): SharedPreferences? =
        if (!supportsRemoteConfig) null else runCatching { module.getRemotePreferences(group) }.getOrNull()

    override fun listRemoteFiles(): Array<String> =
        if (!supportsRemoteConfig) emptyArray() else runCatching { module.listRemoteFiles() }.getOrDefault(emptyArray())

    override fun openRemoteFile(name: String): ParcelFileDescriptor? =
        if (!supportsRemoteConfig) null else runCatching { module.openRemoteFile(name) }.getOrNull()

    private class ModernBeforeCall(
        private val chain: XposedInterface.Chain,
        override val argCount: Int,
    ) : BeforeCall {
        var mutatedArgs: Array<Any?>? = null
            private set
        var earlyReturned: Boolean = false
            private set
        var earlyResult: Any? = null
            private set

        override val thisObject: Any? get() = chain.thisObject

        override fun arg(index: Int): Any? =
            mutatedArgs?.let { it[index] } ?: chain.getArg(index)

        override fun setArg(index: Int, value: Any?) {
            val args = mutatedArgs ?: Array(argCount) { i -> chain.getArg(i) }.also { mutatedArgs = it }
            args[index] = value
        }

        override fun returnEarly(value: Any?) {
            earlyReturned = true
            earlyResult = value
        }
    }

    private class ModernAfterCall(
        private val chain: XposedInterface.Chain,
        override val argCount: Int,
        private val mutatedArgs: Array<Any?>?,
        initialResult: Any?,
        override val throwable: Throwable?,
    ) : AfterCall {
        var resultModified: Boolean = false
            private set
        override var result: Any? = initialResult
            private set

        override val thisObject: Any? get() = chain.thisObject

        override fun arg(index: Int): Any? =
            mutatedArgs?.let { it[index] } ?: chain.getArg(index)

        override fun copyArgs(): Array<Any?> =
            mutatedArgs?.clone() ?: Array(argCount) { i -> chain.getArg(i) }

        override fun setResult(value: Any?) {
            result = value
            resultModified = true
        }
    }
}
