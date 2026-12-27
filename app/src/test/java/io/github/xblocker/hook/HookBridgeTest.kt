package io.github.xblocker.hook

import android.util.Log
import org.junit.Assert.*
import org.junit.Test
import java.lang.reflect.Executable

class HookBridgeTest {
    private open class BaseFixture {
        @Suppress("unused")
        private fun secret(input: String): String = "base:$input"

        @Suppress("unused")
        protected open fun compute(a: Int, b: Int): Int = a + b
    }

    private class SubFixture(val label: String, val items: List<String>) : BaseFixture() {
        override fun compute(a: Int, b: Int): Int = a * b
    }

    private class UninitializedFixture {
        companion object {
            init {
                uninitializedFixtureClinitRan = true
            }
        }
    }

    private class FakeHookBridge : HookBridge {
        override val isModernApi: Boolean = true
        override val apiVersion: Int = 102
        override val supportsRemoteConfig: Boolean = false
        override val moduleApkPath: String? = "/data/app/xblocker.apk"

        val logs = mutableListOf<Triple<Int, String, String>>()
        private val beforeHooks = mutableMapOf<Executable, (BeforeCall) -> Unit>()
        private val afterHooks = mutableMapOf<Executable, Pair<Boolean, (AfterCall) -> Unit>>()
        private val pairedHooks = mutableMapOf<Executable, Pair<(BeforeCall) -> Any?, (AfterCall, Any?) -> Unit>>()

        override fun hookBefore(target: Executable, onBefore: (BeforeCall) -> Unit) {
            beforeHooks[target] = onBefore
        }

        override fun hookAfter(target: Executable, includeThrowable: Boolean, onAfter: (AfterCall) -> Unit) {
            afterHooks[target] = includeThrowable to onAfter
        }

        override fun hookBeforeAfter(
            target: Executable,
            onBefore: (BeforeCall) -> Any?,
            onAfter: (AfterCall, state: Any?) -> Unit,
        ) {
            pairedHooks[target] = onBefore to onAfter
        }

        override fun log(priority: Int, tag: String, message: String) {
            logs += Triple(priority, tag, message)
        }

        fun invoke(
            target: Executable,
            receiver: Any?,
            args: Array<Any?>,
            proceed: (Array<Any?>) -> Any?,
        ): Any? {
            var currentArgs = args
            var mutated = false
            var earlyReturned = false
            var earlyResult: Any? = null

            val beforeCall = object : BeforeCall {
                override val thisObject: Any? get() = receiver
                override val argCount: Int get() = currentArgs.size
                override fun arg(index: Int): Any? = currentArgs[index]
                override fun setArg(index: Int, value: Any?) {
                    if (!mutated) {
                        currentArgs = currentArgs.clone()
                        mutated = true
                    }
                    currentArgs[index] = value
                }
                override fun returnEarly(value: Any?) {
                    earlyReturned = true
                    earlyResult = value
                }
            }

            beforeHooks[target]?.invoke(beforeCall)
            val paired = pairedHooks[target]
            val state = paired?.first?.invoke(beforeCall)

            var result: Any? = null
            var thrown: Throwable? = null
            try {
                result = if (earlyReturned) earlyResult else proceed(currentArgs)
            } catch (t: Throwable) {
                thrown = t
            } finally {
                if (paired != null) {
                    var resultModified = false
                    val afterCall = object : AfterCall {
                        override val thisObject: Any? get() = receiver
                        override val argCount: Int get() = currentArgs.size
                        override fun arg(index: Int): Any? = currentArgs[index]
                        override fun copyArgs(): Array<Any?> = currentArgs.clone()
                        override var result: Any? = result
                            private set
                        override val throwable: Throwable? get() = thrown
                        override fun setResult(value: Any?) {
                            this.result = value
                            resultModified = true
                        }
                    }
                    paired.second(afterCall, state)
                    if (resultModified) {
                        result = afterCall.result
                        thrown = null
                    }
                }
            }

            afterHooks[target]?.let { (includeThrowable, onAfter) ->
                if (thrown == null || includeThrowable) {
                    var resultModified = false
                    val afterCall = object : AfterCall {
                        override val thisObject: Any? get() = receiver
                        override val argCount: Int get() = currentArgs.size
                        override fun arg(index: Int): Any? = currentArgs[index]
                        override fun copyArgs(): Array<Any?> = currentArgs.clone()
                        override var result: Any? = result
                            private set
                        override val throwable: Throwable? get() = thrown
                        override fun setResult(value: Any?) {
                            this.result = value
                            resultModified = true
                        }
                    }
                    onAfter(afterCall)
                    if (resultModified) {
                        result = afterCall.result
                        thrown = null
                    }
                }
            }

            if (thrown != null) throw thrown
            return result
        }
    }

    @Test fun reflectFindClassIfExistsDoesNotInitializeClassAndHandlesMissing() {
        val targetName = "${HookBridgeTest::class.java.name}\$UninitializedFixture"
        val loaded = Reflect.findClassIfExists(targetName, javaClass.classLoader)
        assertNotNull(loaded)
        assertEquals(targetName, loaded!!.name)
        assertFalse("findClassIfExists must use initialize=false", uninitializedFixtureClinitRan)
        assertNull(Reflect.findClassIfExists("io.github.xblocker.hook.DoesNotExist", javaClass.classLoader))
    }

    @Test fun reflectFindClassThrowsWhenMissing() {
        assertEquals(BaseFixture::class.java, Reflect.findClass(BaseFixture::class.java.name, javaClass.classLoader))
        assertThrows(ClassNotFoundException::class.java) {
            Reflect.findClass("io.github.xblocker.hook.MissingClass", javaClass.classLoader)
        }
    }

    @Test fun reflectDeclaredMethodWalksSuperclassesAndMakesAccessible() {
        val secret = Reflect.declaredMethod(SubFixture::class.java, "secret", String::class.java)
        val instance = SubFixture("demo", listOf("a"))
        assertEquals("base:ok", secret.invoke(instance, "ok"))

        val overridden = Reflect.declaredMethod(
            SubFixture::class.java,
            "compute",
            Int::class.javaPrimitiveType!!,
            Int::class.javaPrimitiveType!!,
        )
        assertEquals(SubFixture::class.java, overridden.declaringClass)
        assertEquals(12, overridden.invoke(instance, 3, 4))

        assertThrows(NoSuchMethodException::class.java) {
            Reflect.declaredMethod(SubFixture::class.java, "noSuchMethod")
        }
    }

    @Test fun reflectCurrentApplicationReturnsNullOutsideAndroidRuntime() {
        assertNull(Reflect.currentApplication())
    }

    @Test fun hookBeforeMutatesArgsAndSupportsEarlyReturnAndConstructors() {
        val bridge = FakeHookBridge()
        val compute = Reflect.declaredMethod(
            SubFixture::class.java,
            "compute",
            Int::class.javaPrimitiveType!!,
            Int::class.javaPrimitiveType!!,
        )
        var proceeded = false
        bridge.hookBefore(compute) { call ->
            assertEquals(2, call.argCount)
            assertEquals(3, call.arg(0))
            assertNull(call.argOrNull(99))
            call.setArg(0, 10)
            assertEquals(10, call.arg(0))
            if (call.arg(1) == 0) call.returnEarly(false)
        }

        val normal = bridge.invoke(compute, SubFixture("x", emptyList()), arrayOf(3, 4)) { args ->
            proceeded = true
            (args[0] as Int) * (args[1] as Int)
        }
        assertTrue(proceeded)
        assertEquals(40, normal)

        proceeded = false
        val shortCircuited = bridge.invoke(compute, SubFixture("x", emptyList()), arrayOf(3, 0)) {
            proceeded = true
            999
        }
        assertFalse(proceeded)
        assertEquals(false, shortCircuited)

        val ctor = SubFixture::class.java.getDeclaredConstructor(String::class.java, List::class.java)
        bridge.hookBefore(ctor) { call ->
            val list = call.arg(1) as List<*>
            call.setArg(1, list.filterNot { it == "ad" })
        }
        val created = bridge.invoke(ctor, null, arrayOf("feed", listOf("post", "ad", "video"))) { args ->
            ctor.newInstance(args[0], args[1])
        } as SubFixture
        assertEquals(listOf("post", "video"), created.items)
    }

    @Test fun hookAfterSkipsThrowablesByDefaultAndProvidesIsolatedCopyArgs() {
        val bridge = FakeHookBridge()
        val method = Reflect.declaredMethod(
            SubFixture::class.java,
            "compute",
            Int::class.javaPrimitiveType!!,
            Int::class.javaPrimitiveType!!,
        )
        var afterInvoked = false
        bridge.hookAfter(method) { call ->
            afterInvoked = true
            val copied = call.copyArgs()
            copied[0] = 999
            assertEquals(2, call.arg(0))
            call.setResult((call.result as Int) + 1)
        }

        val inputArgs = arrayOf<Any?>(2, 5)
        assertEquals(11, bridge.invoke(method, null, inputArgs) { 10 })
        assertTrue(afterInvoked)
        assertEquals(2, inputArgs[0])

        afterInvoked = false
        assertThrows(IllegalStateException::class.java) {
            bridge.invoke(method, null, inputArgs) { throw IllegalStateException("boom") }
        }
        assertFalse(afterInvoked)

        var seenThrowable: Throwable? = null
        bridge.hookAfter(method, includeThrowable = true) { call ->
            seenThrowable = call.throwable
        }
        assertThrows(IllegalStateException::class.java) {
            bridge.invoke(method, null, inputArgs) { throw IllegalStateException("boom2") }
        }
        assertEquals("boom2", seenThrowable?.message)
    }

    @Test fun hookBeforeAfterRunsCleanupEvenWhenTargetThrows() {
        val bridge = FakeHookBridge()
        val depth = ThreadLocal.withInitial { 0 }
        val method = Reflect.declaredMethod(SubFixture::class.java, "secret", String::class.java)

        bridge.hookBeforeAfter(
            method,
            onBefore = { call ->
                if (depth.get() != 0) return@hookBeforeAfter false
                depth.set(1)
                call.setArg(0, "${call.arg(0)}:filtered")
                true
            },
            onAfter = { call, owned ->
                if (owned == true) depth.set(0)
                assertEquals("payload:filtered", call.arg(0))
            },
        )

        assertThrows(RuntimeException::class.java) {
            bridge.invoke(method, null, arrayOf("payload")) {
                assertEquals(1, depth.get())
                throw RuntimeException("target failed")
            }
        }
        assertEquals("ThreadLocal must be reset in finally after throw", 0, depth.get())
    }

    @Test fun defaultBridgeMethodsAndLoggingContract() {
        val bridge = FakeHookBridge()
        bridge.log("XBlocker: test message")
        assertEquals(listOf(Triple(Log.INFO, "XBlocker", "XBlocker: test message")), bridge.logs)
        assertNull(bridge.getRemotePreferences("xblocker"))
        assertEquals(0, bridge.listRemoteFiles().size)
        assertNull(bridge.openRemoteFile("config.json"))
    }

    private companion object {
        @JvmStatic var uninitializedFixtureClinitRan = false
    }
}
