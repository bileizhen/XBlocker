package io.github.xblocker.data

import android.os.IBinder
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.FileOutputStream
import java.io.RandomAccessFile

class XposedServiceClientTest {
    @get:Rule val tempFolder = TemporaryFolder()

    private data class RecordedCall(
        val code: Int,
        val flags: Int,
        val tokens: List<Any?>,
    )

    private class FakeWireTransport(
        private val responder: (RecordedCall) -> List<Any?>?,
    ) : XposedWireTransport<Map<String, Any>, String> {
        val calls = mutableListOf<RecordedCall>()

        override fun <R> transact(
            code: Int,
            flags: Int,
            write: (XposedParcelWriter) -> Unit,
            read: (XposedParcelReader<Map<String, Any>, String>) -> R,
        ): R? {
            val out = mutableListOf<Any?>()
            write(object : XposedParcelWriter {
                override fun writeInterfaceToken(descriptor: String) { out += "token:$descriptor" }
                override fun writeString(value: String) { out += "str:$value" }
                override fun writeInt(value: Int) { out += "int:$value" }
                override fun writeStringList(values: List<String>) { out += "list:$values" }
                override fun writeRemotePrefsDiffBody(diff: RemotePrefsDiff) { out += diff }
            })
            val call = RecordedCall(code, flags, out)
            calls += call
            val replyTokens = responder(call) ?: return null
            var index = 0
            fun next(): Any? = replyTokens[index++]
            return read(object : XposedParcelReader<Map<String, Any>, String> {
                override fun readException() {
                    val item = next()
                    if (item is Exception) throw item
                }
                override fun readInt(): Int = next() as Int
                override fun readLong(): Long = next() as Long
                @Suppress("UNCHECKED_CAST")
                override fun createStringArray(): Array<String>? = next() as Array<String>?
                @Suppress("UNCHECKED_CAST")
                override fun createStringArrayList(): List<String>? = next() as List<String>?
                @Suppress("UNCHECKED_CAST")
                override fun readBundleBody(): Map<String, Any>? = next() as Map<String, Any>?
                override fun readFileDescriptorBody(): String? = next() as String?
            })
        }
    }

    @Test fun aidlTransactionCodesAndCapabilityBitsMatchLibxposedSpec() {
        assertEquals(IBinder.FIRST_CALL_TRANSACTION + 1, XposedServiceWire.TRANSACTION_GET_API_VERSION)
        assertEquals(IBinder.FIRST_CALL_TRANSACTION + 5, XposedServiceWire.TRANSACTION_GET_FRAMEWORK_PROPERTIES)
        assertEquals(IBinder.FIRST_CALL_TRANSACTION + 10, XposedServiceWire.TRANSACTION_GET_SCOPE)
        assertEquals(IBinder.FIRST_CALL_TRANSACTION + 11, XposedServiceWire.TRANSACTION_REQUEST_SCOPE)
        assertEquals(IBinder.FIRST_CALL_TRANSACTION + 20, XposedServiceWire.TRANSACTION_REQUEST_REMOTE_PREFERENCES)
        assertEquals(IBinder.FIRST_CALL_TRANSACTION + 21, XposedServiceWire.TRANSACTION_UPDATE_REMOTE_PREFERENCES)
        assertEquals(IBinder.FIRST_CALL_TRANSACTION + 22, XposedServiceWire.TRANSACTION_DELETE_REMOTE_PREFERENCES)
        assertEquals(IBinder.FIRST_CALL_TRANSACTION + 30, XposedServiceWire.TRANSACTION_LIST_REMOTE_FILES)
        assertEquals(IBinder.FIRST_CALL_TRANSACTION + 31, XposedServiceWire.TRANSACTION_OPEN_REMOTE_FILE)
        assertEquals(IBinder.FIRST_CALL_TRANSACTION + 32, XposedServiceWire.TRANSACTION_DELETE_REMOTE_FILE)
        assertEquals(1L, XposedServiceClient.PROP_CAP_SYSTEM)
        assertEquals(2L, XposedServiceClient.PROP_CAP_REMOTE)
        assertEquals(4L, XposedServiceClient.PROP_RT_API_PROTECTION)
    }

    @Test fun api100NeverCallsGetFrameworkPropertiesTransaction() {
        val transport = FakeWireTransport { call ->
            when (call.code) {
                XposedServiceWire.TRANSACTION_GET_API_VERSION -> listOf(null, 100)
                else -> throw AssertionError("Unexpected transaction code ${call.code} for API 100")
            }
        }
        val api = XposedServiceWire.getApiVersion(transport)
        assertEquals(100, api)
        assertEquals(0L, XposedServiceWire.getFrameworkProperties(transport, api))
        assertEquals(1, transport.calls.size)
        assertEquals(XposedServiceWire.TRANSACTION_GET_API_VERSION, transport.calls.single().code)
    }

    @Test fun api101And102Read64BitFrameworkProperties() {
        val expectedProps = XposedServiceClient.PROP_CAP_SYSTEM or XposedServiceClient.PROP_CAP_REMOTE
        val transport = FakeWireTransport { call ->
            when (call.code) {
                XposedServiceWire.TRANSACTION_GET_API_VERSION -> listOf(null, 102)
                XposedServiceWire.TRANSACTION_GET_FRAMEWORK_PROPERTIES -> listOf(null, expectedProps)
                else -> null
            }
        }
        val api = XposedServiceWire.getApiVersion(transport)
        assertEquals(102, api)
        assertEquals(expectedProps, XposedServiceWire.getFrameworkProperties(transport, api))
        assertEquals(2, transport.calls.size)
        assertEquals(XposedServiceWire.TRANSACTION_GET_FRAMEWORK_PROPERTIES, transport.calls[1].code)
    }

    @Test fun remotePreferencesUseTypedObjectPresenceFlagsAndSyncCommit() {
        val transport = FakeWireTransport { call ->
            when (call.code) {
                XposedServiceWire.TRANSACTION_REQUEST_REMOTE_PREFERENCES -> {
                    if (call.tokens[1] == "str:xblocker_config") {
                        listOf(null, 1, mapOf("revision" to 5L))
                    } else {
                        listOf(null, 0)
                    }
                }
                XposedServiceWire.TRANSACTION_UPDATE_REMOTE_PREFERENCES -> listOf(null)
                XposedServiceWire.TRANSACTION_DELETE_REMOTE_PREFERENCES -> listOf(null)
                else -> null
            }
        }

        // Request present TypedObject (leading int 1) vs absent TypedObject (leading int 0)
        val present = XposedServiceWire.requestRemotePreferences(transport, "xblocker_config")
        assertEquals(mapOf("revision" to 5L), present)
        assertNull(XposedServiceWire.requestRemotePreferences(transport, "empty_group"))

        // Update writes interface token, group, leading TypedObject flag 1, then diff bundle with flags=0
        val updated = XposedServiceWire.updateRemotePreferences(
            transport = transport,
            group = "xblocker_config",
            put = mapOf("revision" to 6L, "config_file" to "config_6.json"),
            delete = setOf("obsolete"),
        )
        assertTrue(updated)
        val updateCall = transport.calls[2]
        assertEquals(XposedServiceWire.TRANSACTION_UPDATE_REMOTE_PREFERENCES, updateCall.code)
        assertEquals(0, updateCall.flags)
        assertEquals("token:${XposedServiceWire.DESCRIPTOR}", updateCall.tokens[0])
        assertEquals("str:xblocker_config", updateCall.tokens[1])
        assertEquals("int:1", updateCall.tokens[2])
        val diff = updateCall.tokens[3] as RemotePrefsDiff
        assertFalse(diff.clear)
        assertEquals(hashSetOf("obsolete"), diff.delete)
        assertEquals(hashMapOf<String, Any>("revision" to 6L, "config_file" to "config_6.json"), diff.put)

        // Delete remote preferences
        assertTrue(XposedServiceWire.deleteRemotePreferences(transport, "xblocker_config"))
        assertEquals(XposedServiceWire.TRANSACTION_DELETE_REMOTE_PREFERENCES, transport.calls[3].code)
    }

    @Test fun remoteFileTransactionsValidateNamesAndTypedObjectFdFraming() {
        val transport = FakeWireTransport { call ->
            when (call.code) {
                XposedServiceWire.TRANSACTION_LIST_REMOTE_FILES -> listOf(null, arrayOf("config_1.json", "config_2.json"))
                XposedServiceWire.TRANSACTION_OPEN_REMOTE_FILE -> {
                    if (call.tokens[1] == "str:config_2.json") listOf(null, 1, "fd:config_2.json")
                    else listOf(null, 0)
                }
                XposedServiceWire.TRANSACTION_DELETE_REMOTE_FILE -> listOf(null, 1)
                else -> null
            }
        }

        assertEquals(listOf("config_1.json", "config_2.json"), XposedServiceWire.listRemoteFiles(transport))
        assertEquals("fd:config_2.json", XposedServiceWire.openRemoteFile(transport, "config_2.json"))
        assertNull(XposedServiceWire.openRemoteFile(transport, "missing.json"))
        assertTrue(XposedServiceWire.deleteRemoteFile(transport, "config_1.json"))

        val callCountBeforeInvalid = transport.calls.size
        for (bad in listOf("", ".", "..", "a/b", "a\\b", "bad\u0000name")) {
            assertNull(XposedServiceWire.openRemoteFile(transport, bad))
            assertFalse(XposedServiceWire.deleteRemoteFile(transport, bad))
        }
        assertEquals("Invalid filenames must be rejected before Binder transact", callCountBeforeInvalid, transport.calls.size)
    }

    @Test fun writeAllTruncatedEliminatesTrailingBytesFromPreviouslyLongerFile() {
        val file = tempFolder.newFile("config_1.json")
        file.writeText("{\"old\":\"this is much longer trailing garbage that must be truncated\"}")
        val shorter = "{\"new\":1}".toByteArray(Charsets.UTF_8)

        RandomAccessFile(file, "rw").use { raf ->
            XposedServiceWire.writeAllTruncated(FileOutputStream(raf.fd), shorter)
        }
        assertEquals("{\"new\":1}", file.readText(Charsets.UTF_8))
    }
}
