package io.github.xblocker.data

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Parcel
import android.os.ParcelFileDescriptor
import java.io.FileOutputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Receives the libxposed service binder that LSPosed pushes into the module app through the
 * `<package>.XposedService` provider (`SendBinder`). Whether a framework delivers the binder
 * to legacy-API modules depends on the fork; when nothing arrives, the UI falls back to
 * marker-based detection and manual guidance.
 *
 * The service is called through hand-written binder parcels instead of generated AIDL
 * stubs: the Chinese project path breaks AGP's AIDL dependency-file parsing on Windows,
 * and libxposed pins AIDL method IDs, so the wire format is small and stable.
 */
class XposedServiceProvider : ContentProvider() {
    override fun onCreate(): Boolean = true
    override fun query(uri: Uri, projection: Array<String>?, selection: String?, args: Array<String>?, sort: String?): Cursor? = null
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, args: Array<String>?): Int = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<String>?): Int = 0

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        // Only the framework's daemon (root/system) may inject the service binder.
        if (method == XposedServiceClient.SEND_BINDER && Binder.getCallingUid() in SYSTEM_UIDS) {
            @Suppress("DEPRECATION") val binder = extras?.getBinder("binder")
            if (binder != null) XposedServiceClient.onBinder(binder)
            return Bundle.EMPTY
        }
        return null
    }

    private companion object {
        val SYSTEM_UIDS = setOf(0, 1000)
    }
}

/**
 * Pure wire-level abstraction over Binder Parcel I/O so hand-coded AIDL transaction codes
 * and TypedObject (`1`/`0` presence flag) framing can be verified in JVM unit tests without
 * Android runtime stubs.
 */
internal data class RemotePrefsDiff(
    val clear: Boolean,
    val delete: HashSet<String>,
    val put: HashMap<String, Any>,
)

internal interface XposedParcelWriter {
    fun writeInterfaceToken(descriptor: String)
    fun writeString(value: String)
    fun writeInt(value: Int)
    fun writeStringList(values: List<String>)
    fun writeRemotePrefsDiffBody(diff: RemotePrefsDiff)
}

internal interface XposedParcelReader<B, F> {
    fun readException()
    fun readInt(): Int
    fun readLong(): Long
    fun createStringArray(): Array<String>?
    fun createStringArrayList(): List<String>?
    fun readBundleBody(): B?
    fun readFileDescriptorBody(): F?
}

internal interface XposedWireTransport<B, F> {
    fun <R> transact(
        code: Int,
        flags: Int = 0,
        write: (XposedParcelWriter) -> Unit,
        read: (XposedParcelReader<B, F>) -> R,
    ): R?
}

internal object XposedServiceWire {
    const val DESCRIPTOR = "io.github.libxposed.service.IXposedService"
    const val CALLBACK_DESCRIPTOR = "io.github.libxposed.service.IXposedScopeCallback"

    const val TRANSACTION_GET_API_VERSION = IBinder.FIRST_CALL_TRANSACTION + 1
    const val TRANSACTION_GET_FRAMEWORK_PROPERTIES = IBinder.FIRST_CALL_TRANSACTION + 5
    const val TRANSACTION_GET_SCOPE = IBinder.FIRST_CALL_TRANSACTION + 10
    const val TRANSACTION_REQUEST_SCOPE = IBinder.FIRST_CALL_TRANSACTION + 11
    const val TRANSACTION_REQUEST_REMOTE_PREFERENCES = IBinder.FIRST_CALL_TRANSACTION + 20
    const val TRANSACTION_UPDATE_REMOTE_PREFERENCES = IBinder.FIRST_CALL_TRANSACTION + 21
    const val TRANSACTION_DELETE_REMOTE_PREFERENCES = IBinder.FIRST_CALL_TRANSACTION + 22
    const val TRANSACTION_LIST_REMOTE_FILES = IBinder.FIRST_CALL_TRANSACTION + 30
    const val TRANSACTION_OPEN_REMOTE_FILE = IBinder.FIRST_CALL_TRANSACTION + 31
    const val TRANSACTION_DELETE_REMOTE_FILE = IBinder.FIRST_CALL_TRANSACTION + 32

    const val MIN_MODERN_API = 101

    fun isValidRemoteFileName(name: String): Boolean =
        name.isNotEmpty() && name != "." && name != ".." &&
            !name.contains('/') && !name.contains('\\') && !name.contains('\u0000')

    fun <B, F> getApiVersion(transport: XposedWireTransport<B, F>): Int =
        transport.transact(
            code = TRANSACTION_GET_API_VERSION,
            write = { it.writeInterfaceToken(DESCRIPTOR) },
            read = {
                it.readException()
                it.readInt()
            },
        ) ?: 0

    /**
     * MUST check `apiVersion >= 101` before calling `+5`: API 100 binds `+5` to
     * `int getFrameworkPrivilege()` (4 bytes) whereas API 101+ binds `+5` to
     * `long getFrameworkProperties()` (8 bytes).
     */
    fun <B, F> getFrameworkProperties(transport: XposedWireTransport<B, F>, apiVersion: Int): Long {
        if (apiVersion < MIN_MODERN_API) return 0L
        return transport.transact(
            code = TRANSACTION_GET_FRAMEWORK_PROPERTIES,
            write = { it.writeInterfaceToken(DESCRIPTOR) },
            read = {
                it.readException()
                it.readLong()
            },
        ) ?: 0L
    }

    fun <B, F> getScope(transport: XposedWireTransport<B, F>): List<String>? =
        transport.transact(
            code = TRANSACTION_GET_SCOPE,
            write = { it.writeInterfaceToken(DESCRIPTOR) },
            read = {
                it.readException()
                it.createStringArrayList().orEmpty()
            },
        )

    fun <B, F> requestRemotePreferences(transport: XposedWireTransport<B, F>, group: String): B? =
        transport.transact(
            code = TRANSACTION_REQUEST_REMOTE_PREFERENCES,
            write = {
                it.writeInterfaceToken(DESCRIPTOR)
                it.writeString(group)
            },
            read = {
                it.readException()
                if (it.readInt() != 0) it.readBundleBody() else null
            },
        )

    fun <B, F> updateRemotePreferences(
        transport: XposedWireTransport<B, F>,
        group: String,
        put: Map<String, Any>,
        delete: Set<String>,
    ): Boolean {
        if (put.isEmpty() && delete.isEmpty()) return true
        val diff = RemotePrefsDiff(
            clear = false,
            delete = HashSet(delete),
            put = HashMap(put),
        )
        return transport.transact(
            code = TRANSACTION_UPDATE_REMOTE_PREFERENCES,
            flags = 0,
            write = {
                it.writeInterfaceToken(DESCRIPTOR)
                it.writeString(group)
                // AIDL _Parcel.writeTypedObject: 1 = non-null Bundle, followed by writeToParcel(data, 0).
                it.writeInt(1)
                it.writeRemotePrefsDiffBody(diff)
            },
            read = {
                it.readException()
                true
            },
        ) ?: false
    }

    fun <B, F> deleteRemotePreferences(transport: XposedWireTransport<B, F>, group: String): Boolean =
        transport.transact(
            code = TRANSACTION_DELETE_REMOTE_PREFERENCES,
            write = {
                it.writeInterfaceToken(DESCRIPTOR)
                it.writeString(group)
            },
            read = {
                it.readException()
                true
            },
        ) ?: false

    fun <B, F> listRemoteFiles(transport: XposedWireTransport<B, F>): List<String>? =
        transport.transact(
            code = TRANSACTION_LIST_REMOTE_FILES,
            write = { it.writeInterfaceToken(DESCRIPTOR) },
            read = {
                it.readException()
                it.createStringArray()?.toList().orEmpty()
            },
        )

    fun <B, F> openRemoteFile(transport: XposedWireTransport<B, F>, name: String): F? {
        if (!isValidRemoteFileName(name)) return null
        return transport.transact(
            code = TRANSACTION_OPEN_REMOTE_FILE,
            write = {
                it.writeInterfaceToken(DESCRIPTOR)
                it.writeString(name)
            },
            read = {
                it.readException()
                if (it.readInt() != 0) it.readFileDescriptorBody() else null
            },
        )
    }

    fun <B, F> deleteRemoteFile(transport: XposedWireTransport<B, F>, name: String): Boolean {
        if (!isValidRemoteFileName(name)) return false
        return transport.transact(
            code = TRANSACTION_DELETE_REMOTE_FILE,
            write = {
                it.writeInterfaceToken(DESCRIPTOR)
                it.writeString(name)
            },
            read = {
                it.readException()
                it.readInt() != 0
            },
        ) ?: false
    }

    fun writeAllTruncated(output: FileOutputStream, bytes: ByteArray) {
        output.use { stream ->
            stream.channel.truncate(0L)
            stream.channel.position(0L)
            stream.write(bytes)
            stream.flush()
            runCatching { stream.fd.sync() }
        }
    }
}

object XposedServiceClient {
    private const val TAG = "XBlockerScope"

    /** AIDL method IDs are offsets from FIRST_CALL_TRANSACTION, not absolute wire codes.
     * https://github.com/libxposed/service/tree/master/interface/src/main/aidl/io/github/libxposed/service
     */
    private const val DESCRIPTOR = XposedServiceWire.DESCRIPTOR
    private const val CALLBACK_DESCRIPTOR = XposedServiceWire.CALLBACK_DESCRIPTOR
    private const val TRANSACTION_REQUEST_SCOPE = XposedServiceWire.TRANSACTION_REQUEST_SCOPE
    private const val CALLBACK_APPROVED = IBinder.FIRST_CALL_TRANSACTION + 1
    private const val CALLBACK_FAILED = IBinder.FIRST_CALL_TRANSACTION + 2

    const val SEND_BINDER = "SendBinder"
    const val PROP_CAP_SYSTEM = 1L
    const val PROP_CAP_REMOTE = 2L
    const val PROP_RT_API_PROTECTION = 4L

    private val main by lazy { Handler(Looper.getMainLooper()) }
    private val metaLock = Any()

    @Volatile private var binder: IBinder? = null
    @Volatile private var cachedMetaBinder: IBinder? = null
    @Volatile private var cachedApiVersion: Int = 0
    @Volatile private var cachedFrameworkProperties: Long = 0L

    private val waiting = CopyOnWriteArrayList<(IBinder) -> Unit>()
    private val connectedListeners = CopyOnWriteArrayList<() -> Unit>()
    // Match libxposed's callback lifetime: retain until completion, release on send failure.
    private val scopeCallbacks = ConcurrentHashMap.newKeySet<IBinder>()

    private fun logDebug(message: String) {
        runCatching { android.util.Log.d(TAG, message) }
    }

    private fun postMain(action: () -> Unit) {
        runCatching { main.post(action) }.onFailure { runCatching(action) }
    }

    private class AndroidBinderTransport(
        private val target: IBinder,
        private val opName: String,
    ) : XposedWireTransport<Bundle, ParcelFileDescriptor> {
        override fun <R> transact(
            code: Int,
            flags: Int,
            write: (XposedParcelWriter) -> Unit,
            read: (XposedParcelReader<Bundle, ParcelFileDescriptor>) -> R,
        ): R? {
            val data = Parcel.obtain()
            val reply = Parcel.obtain()
            return try {
                write(object : XposedParcelWriter {
                    override fun writeInterfaceToken(descriptor: String) = data.writeInterfaceToken(descriptor)
                    override fun writeString(value: String) = data.writeString(value)
                    override fun writeInt(value: Int) = data.writeInt(value)
                    override fun writeStringList(values: List<String>) = data.writeStringList(values)
                    override fun writeRemotePrefsDiffBody(diff: RemotePrefsDiff) {
                        val bundle = Bundle().apply {
                            putBoolean("clear", diff.clear)
                            putSerializable("delete", diff.delete)
                            putSerializable("put", diff.put)
                        }
                        bundle.writeToParcel(data, 0)
                    }
                })
                if (!target.transact(code, data, reply, flags)) {
                    logDebug("$opName: transact returned false")
                    return null
                }
                read(object : XposedParcelReader<Bundle, ParcelFileDescriptor> {
                    override fun readException() = reply.readException()
                    override fun readInt(): Int = reply.readInt()
                    override fun readLong(): Long = reply.readLong()
                    override fun createStringArray(): Array<String>? = reply.createStringArray()
                    override fun createStringArrayList(): List<String>? = reply.createStringArrayList()
                    override fun readBundleBody(): Bundle? = Bundle.CREATOR.createFromParcel(reply)
                    override fun readFileDescriptorBody(): ParcelFileDescriptor? =
                        ParcelFileDescriptor.CREATOR.createFromParcel(reply)
                })
            } catch (error: Exception) {
                logDebug("$opName: ${error.javaClass.simpleName}: ${error.message?.take(120)}")
                null
            } finally {
                reply.recycle()
                data.recycle()
            }
        }
    }

    private fun aliveBinder(): IBinder? = binder?.takeIf { it.isBinderAlive }

    private fun ensureMetadata(target: IBinder) {
        if (cachedMetaBinder === target && cachedApiVersion > 0) return
        synchronized(metaLock) {
            if (cachedMetaBinder === target && cachedApiVersion > 0) return
            val api = XposedServiceWire.getApiVersion(AndroidBinderTransport(target, "getApiVersion"))
            val props = if (api >= XposedServiceWire.MIN_MODERN_API) {
                XposedServiceWire.getFrameworkProperties(AndroidBinderTransport(target, "getFrameworkProperties"), api)
            } else {
                0L
            }
            if (api > 0) {
                cachedApiVersion = api
                cachedFrameworkProperties = props
                cachedMetaBinder = target
                logDebug("service metadata: api=$api props=$props")
            }
        }
    }

    fun onBinder(raw: IBinder) {
        logDebug("binder offered: $raw alive=${raw.isBinderAlive}")
        if (!raw.pingBinder()) return
        synchronized(metaLock) {
            cachedMetaBinder = null
            cachedApiVersion = 0
            cachedFrameworkProperties = 0L
        }
        binder = raw
        val callbacks = waiting.toList()
        waiting.clear()
        for (callback in callbacks) runCatching { postMain { callback(raw) } }
        for (listener in connectedListeners) runCatching { postMain { listener() } }
    }

    fun connected(): Boolean = aliveBinder() != null

    /** Runs on the main thread as soon as the service is available (one-shot). */
    fun onConnected(callback: (IBinder) -> Unit) {
        val current = aliveBinder()
        if (current != null) postMain { callback(current) }
        else waiting.add(callback)
    }

    /** Persistent listener invoked whenever SendBinder binds a service (and immediately if already bound). */
    fun addOnConnectedListener(listener: () -> Unit) {
        if (listener !in connectedListeners) connectedListeners.add(listener)
        if (connected()) postMain { runCatching(listener) }
    }

    fun removeOnConnectedListener(listener: () -> Unit) {
        connectedListeners.remove(listener)
    }

    fun apiVersion(): Int {
        val target = aliveBinder() ?: return 0
        ensureMetadata(target)
        return if (cachedMetaBinder === target) cachedApiVersion else 0
    }

    fun frameworkProperties(): Long {
        val target = aliveBinder() ?: return 0L
        ensureMetadata(target)
        return if (cachedMetaBinder === target && cachedApiVersion >= XposedServiceWire.MIN_MODERN_API) {
            cachedFrameworkProperties
        } else {
            0L
        }
    }

    fun supportsRemoteConfig(): Boolean =
        connected() && apiVersion() >= XposedServiceWire.MIN_MODERN_API &&
            (frameworkProperties() and PROP_CAP_REMOTE) != 0L

    fun isIncompatibleApi100(): Boolean =
        connected() && apiVersion() in 1..100

    /** Currently granted scope packages, or null when the call fails or is unsupported. */
    fun scope(): List<String>? {
        val target = aliveBinder() ?: run { logDebug("scope: no binder"); return null }
        return XposedServiceWire.getScope(AndroidBinderTransport(target, "scope"))?.also {
            logDebug("scope: $it")
        }
    }

    /**
     * Asks the framework to prompt the user for the given packages; the oneway result
     * arrives on [onResult] from the binder thread (posted to the main thread).
     */
    fun requestScope(packages: List<String>, onResult: (approved: List<String>?, error: String?) -> Unit) {
        val target = aliveBinder()
        logDebug("requestScope: $packages binder=${target != null}")
        if (target == null) {
            postMain { onResult(null, "LSPosed 服务未连接") }
            return
        }
        val callback = object : Binder() {
            override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean = when (code) {
                IBinder.INTERFACE_TRANSACTION -> {
                    reply?.writeString(CALLBACK_DESCRIPTOR)
                    true
                }
                CALLBACK_APPROVED -> {
                    data.enforceInterface(CALLBACK_DESCRIPTOR)
                    val approved = data.createStringArrayList().orEmpty()
                    logDebug("scope approved: $approved")
                    if (scopeCallbacks.remove(this)) postMain { onResult(approved, null) }
                    true
                }
                CALLBACK_FAILED -> {
                    data.enforceInterface(CALLBACK_DESCRIPTOR)
                    val message = data.readString() ?: "授权未完成"
                    logDebug("scope failed: ${message.take(120)}")
                    if (scopeCallbacks.remove(this)) postMain { onResult(null, message) }
                    true
                }
                else -> super.onTransact(code, data, reply, flags)
            }
        }
        scopeCallbacks.add(callback)
        val data = Parcel.obtain()
        val sent = try {
            data.writeInterfaceToken(DESCRIPTOR)
            data.writeStringList(packages)
            data.writeStrongBinder(callback)
            target.transact(TRANSACTION_REQUEST_SCOPE, data, null, IBinder.FLAG_ONEWAY)
        } catch (error: Exception) {
            logDebug("requestScope send: ${error.javaClass.simpleName}: ${error.message?.take(120)}")
            false
        } finally {
            data.recycle()
        }
        logDebug("requestScope sent=$sent")
        if (!sent && scopeCallbacks.remove(callback)) postMain { onResult(null, "请求发送失败") }
    }

    fun requestRemotePreferences(group: String): Bundle? {
        if (!supportsRemoteConfig()) return null
        val target = aliveBinder() ?: return null
        return XposedServiceWire.requestRemotePreferences(
            AndroidBinderTransport(target, "requestRemotePreferences($group)"),
            group,
        )
    }

    fun updateRemotePreferences(
        group: String,
        put: Map<String, Any> = emptyMap(),
        delete: Set<String> = emptySet(),
    ): Boolean {
        if (!supportsRemoteConfig()) return false
        val target = aliveBinder() ?: return false
        return XposedServiceWire.updateRemotePreferences(
            AndroidBinderTransport(target, "updateRemotePreferences($group)"),
            group,
            put,
            delete,
        )
    }

    fun deleteRemotePreferences(group: String): Boolean {
        if (!supportsRemoteConfig()) return false
        val target = aliveBinder() ?: return false
        return XposedServiceWire.deleteRemotePreferences(
            AndroidBinderTransport(target, "deleteRemotePreferences($group)"),
            group,
        )
    }

    fun listRemoteFiles(): List<String> = listRemoteFilesOrNull().orEmpty()

    internal fun listRemoteFilesOrNull(): List<String>? {
        if (!supportsRemoteConfig()) return null
        val target = aliveBinder() ?: return null
        return XposedServiceWire.listRemoteFiles(AndroidBinderTransport(target, "listRemoteFiles"))
    }

    fun openRemoteFile(name: String): ParcelFileDescriptor? {
        if (!supportsRemoteConfig()) return null
        val target = aliveBinder() ?: return null
        return XposedServiceWire.openRemoteFile(AndroidBinderTransport(target, "openRemoteFile($name)"), name)
    }

    fun writeRemoteFile(name: String, bytes: ByteArray): Boolean {
        val pfd = openRemoteFile(name) ?: return false
        return try {
            pfd.use { descriptor ->
                XposedServiceWire.writeAllTruncated(FileOutputStream(descriptor.fileDescriptor), bytes)
            }
            true
        } catch (error: Exception) {
            logDebug("writeRemoteFile($name): ${error.javaClass.simpleName}: ${error.message?.take(120)}")
            false
        }
    }

    fun deleteRemoteFile(name: String): Boolean {
        if (!supportsRemoteConfig()) return false
        val target = aliveBinder() ?: return false
        return XposedServiceWire.deleteRemoteFile(AndroidBinderTransport(target, "deleteRemoteFile($name)"), name)
    }
}
