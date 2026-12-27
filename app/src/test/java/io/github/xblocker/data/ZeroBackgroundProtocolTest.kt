package io.github.xblocker.data

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ZeroBackgroundProtocolTest {
    @Test fun syncModeWireRoundTripAndFallback() {
        assertEquals(SyncMode.ON_OPEN, SyncMode.fromWire("on_open"))
        assertEquals(SyncMode.SILENT, SyncMode.fromWire("silent"))
        assertEquals(SyncMode.LIVE_REPORT, SyncMode.fromWire("live_report"))
        assertEquals(SyncMode.ON_OPEN, SyncMode.fromWire(null))
        assertEquals(SyncMode.ON_OPEN, SyncMode.fromWire(""))
        assertEquals(SyncMode.ON_OPEN, SyncMode.fromWire("unknown_future_mode"))
        for (mode in SyncMode.entries) {
            assertEquals(mode, SyncMode.fromWire(mode.wireValue))
        }
    }

    @Test fun configAndSavedMediaFileNameParsingIsStrict() {
        assertEquals("config_0.json", RemoteConfigContract.configFileName(0L))
        assertEquals("config_42.json", RemoteConfigContract.configFileName(42L))
        assertEquals(0L, RemoteConfigContract.parseConfigRevision("config_0.json"))
        assertEquals(42L, RemoteConfigContract.parseConfigRevision("config_42.json"))
        for (bad in listOf("", "config_.json", "config_-1.json", "config_+1.json", "config_1a.json",
            "config_1.json.bak", "../config_1.json", "saved_media_ids_1.txt", "config_999999999999999999999.json")) {
            assertNull("Expected null for $bad", RemoteConfigContract.parseConfigRevision(bad))
        }

        assertEquals("saved_media_ids_7.txt", RemoteConfigContract.savedMediaFileName(7L))
        assertEquals(7L, RemoteConfigContract.parseSavedMediaRevision("saved_media_ids_7.txt"))
        for (bad in listOf("", "saved_media_ids_.txt", "saved_media_ids_-2.txt", "saved_media_ids_3.json", "config_7.json")) {
            assertNull("Expected null for $bad", RemoteConfigContract.parseSavedMediaRevision(bad))
        }
    }

    @Test fun configEnvelopeWrapsUnwrapsAndRejectsCorruptOrOversizedInput() {
        val payload = JSONObject().put("syncMode", "on_open").put("cloud", "foo\nbar").toString()
        val wrapped = RemoteConfigContract.wrapEnvelope(
            instanceId = "inst-1234",
            revision = 9L,
            updatedAt = 1_700_000_000_000L,
            payloadJson = payload,
            pullSecret = "deadbeef01234567",
        )
        val env = RemoteConfigContract.unwrapEnvelope(wrapped)
        assertNotNull(env)
        assertEquals(RemoteConfigContract.SCHEMA_VERSION, env!!.cacheSchema)
        assertEquals("inst-1234", env.instanceId)
        assertEquals(9L, env.revision)
        assertEquals(1_700_000_000_000L, env.updatedAt)
        assertEquals("on_open", env.payload.getString("syncMode"))
        assertEquals("foo\nbar", env.payload.getString("cloud"))
        assertEquals("deadbeef01234567", env.pullSecret)

        // Omitting pullSecret keeps envelope wire-compatible and defaults pullSecret to empty string.
        val wrappedNoSecret = RemoteConfigContract.wrapEnvelope(
            instanceId = "inst-1234",
            revision = 10L,
            updatedAt = 1_700_000_000_001L,
            payloadJson = payload,
        )
        assertFalse(JSONObject(wrappedNoSecret).has("pullSecret"))
        assertEquals("", RemoteConfigContract.unwrapEnvelope(wrappedNoSecret)!!.pullSecret)

        // Reject wrong schema, missing payload, non-object, negative rev, oversized input.
        assertNull(RemoteConfigContract.unwrapEnvelope(""))
        assertNull(RemoteConfigContract.unwrapEnvelope("[]"))
        assertNull(RemoteConfigContract.unwrapEnvelope("not-json"))
        assertNull(RemoteConfigContract.unwrapEnvelope(
            JSONObject(wrapped).put("cacheSchema", 2).toString()
        ))
        assertNull(RemoteConfigContract.unwrapEnvelope(
            JSONObject(wrapped).put("cacheSchema", "1").toString()
        ))
        assertNull(RemoteConfigContract.unwrapEnvelope(
            JSONObject(wrapped).put("revision", -1).toString()
        ))
        assertNull(RemoteConfigContract.unwrapEnvelope(
            JSONObject(wrapped).put("revision", "9").toString()
        ))
        assertNull(RemoteConfigContract.unwrapEnvelope(
            JSONObject(wrapped).put("instanceId", "   ").toString()
        ))
        assertNull(RemoteConfigContract.unwrapEnvelope(
            JSONObject(wrapped).put("payload", "not-an-object").toString()
        ))
        assertNull(RemoteConfigContract.unwrapEnvelope(
            "{\"cacheSchema\":1,\"instanceId\":\"a\",\"revision\":1,\"updatedAt\":1,\"payload\":{\"x\":\"" +
                "a".repeat(RemoteConfigContract.MAX_ENVELOPE_CHARS) + "\"}}"
        ))
    }

    @Test fun pullSyncHmacMatchesRfc4231AndConstantTimeVerification() {
        // RFC 4231 Test Case 2: key = "Jefe", data = "what do ya want for nothing?"
        val rfcExpected = "5bdcc146bf60754e6a042426089575c75a003f089d2739839dec58b964ec3843"
        assertEquals(rfcExpected, PullSyncProtocol.computeMac("Jefe", "what do ya want for nothing?"))
        assertTrue(PullSyncProtocol.verifyMac("Jefe", "what do ya want for nothing?", rfcExpected))
        assertTrue(PullSyncProtocol.verifyMac("Jefe", "what do ya want for nothing?", rfcExpected.uppercase()))
        assertFalse(PullSyncProtocol.verifyMac("Jefe", "what do ya want for nothing?", rfcExpected.dropLast(1) + "0"))
        assertFalse(PullSyncProtocol.verifyMac("wrong", "what do ya want for nothing?", rfcExpected))
        assertFalse(PullSyncProtocol.verifyMac("", "msg", rfcExpected))
        assertFalse(PullSyncProtocol.verifyMac("Jefe", "what do ya want for nothing?", ""))

        val reqMsg = PullSyncProtocol.requestMacMessage(123456L, "deadbeef")
        assertEquals("123456:deadbeef", reqMsg)
        assertEquals("reply:deadbeef", PullSyncProtocol.replyMacMessage("deadbeef"))

        assertTrue(PullSyncProtocol.isRequestFresh(10_000L, 10_000L))
        assertTrue(PullSyncProtocol.isRequestFresh(10_000L, 20_000L))
        assertFalse(PullSyncProtocol.isRequestFresh(10_000L, 20_001L))
        assertTrue(PullSyncProtocol.isRequestFresh(12_000L, 10_000L))
        assertFalse(PullSyncProtocol.isRequestFresh(12_001L, 10_000L))
        assertFalse(PullSyncProtocol.isRequestFresh(0L, 10_000L))
    }
}
