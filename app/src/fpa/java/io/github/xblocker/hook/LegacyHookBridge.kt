package io.github.xblocker.hook

import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import java.lang.reflect.Executable
import java.util.concurrent.atomic.AtomicLong

/** Legacy Xposed API 82 HookBridge implementation for FPA embedded builds. */
internal class LegacyHookBridge(
    override val moduleApkPath: String? = EmbeddedModule.apkPath,
) : HookBridge {
    override val isModernApi: Boolean = false
    override val apiVersion: Int = 82
    override val supportsRemoteConfig: Boolean = false

    override fun hookBefore(target: Executable, onBefore: (BeforeCall) -> Unit) {
        XposedBridge.hookMethod(target, object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                onBefore(LegacyBeforeCall(param))
            }
        })
    }

    override fun hookAfter(
        target: Executable,
        includeThrowable: Boolean,
        onAfter: (AfterCall) -> Unit,
    ) {
        XposedBridge.hookMethod(target, object : XC_MethodHook() {
            override fun afterHookedMethod(param: MethodHookParam) {
                if (!includeThrowable && param.hasThrowable()) return
                onAfter(LegacyAfterCall(param))
            }
        })
    }

    override fun hookBeforeAfter(
        target: Executable,
        onBefore: (BeforeCall) -> Any?,
        onAfter: (AfterCall, state: Any?) -> Unit,
    ) {
        val stateKey = "xblocker_state_${stateKeySeq.incrementAndGet()}"
        XposedBridge.hookMethod(target, object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                val state = onBefore(LegacyBeforeCall(param))
                if (state != null) param.setObjectExtra(stateKey, state)
            }

            override fun afterHookedMethod(param: MethodHookParam) {
                onAfter(LegacyAfterCall(param), param.getObjectExtra(stateKey))
            }
        })
    }

    override fun log(priority: Int, tag: String, message: String) {
        val line = if (tag.isEmpty() || message.startsWith(tag)) message else "$tag: $message"
        XposedBridge.log(line)
    }

    private class LegacyBeforeCall(private val param: XC_MethodHook.MethodHookParam) : BeforeCall {
        override val thisObject: Any? get() = param.thisObject
        override val argCount: Int get() = param.args?.size ?: 0
        override fun arg(index: Int): Any? = param.args[index]
        override fun setArg(index: Int, value: Any?) { param.args[index] = value }
        override fun returnEarly(value: Any?) { param.result = value }
    }

    private class LegacyAfterCall(private val param: XC_MethodHook.MethodHookParam) : AfterCall {
        override val thisObject: Any? get() = param.thisObject
        override val argCount: Int get() = param.args?.size ?: 0
        override fun arg(index: Int): Any? = param.args[index]
        override fun copyArgs(): Array<Any?> = param.args?.clone() ?: emptyArray()
        override val result: Any? get() = param.result
        override val throwable: Throwable? get() = param.throwable
        override fun setResult(value: Any?) { param.result = value }
    }

    private companion object {
        private val stateKeySeq = AtomicLong()
    }
}
