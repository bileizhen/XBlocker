package io.github.xblocker.ui

import io.github.xblocker.data.SyncMode
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class OverviewStatusTest {
    private val now = 1_700_000_000_000L

    @Test fun api100AlwaysShowsExplicitWarningAndNeverFalseGreen() {
        val status = resolveOverviewStatus(
            enabled = true,
            syncMode = SyncMode.ON_OPEN,
            isIncompatibleApi100 = true,
            supportsRemoteConfig = true,
            grantedScopes = listOf("com.twitter.android"),
            diagnostics = JSONObject().put("hooks", 3).put("lastSeen", now - 1_000L).put("version", "11.0"),
            marker = JSONObject(),
            lastPullSyncTime = now - 1_000L,
            nowMs = now,
        )
        assertEquals(OverviewStatusKind.IncompatibleApi100, status.kind)
        assertEquals(OverviewStatusTone.Warning, status.tone)
        assertEquals(OverviewSubtitleKind.IncompatibleApi100, status.subtitle)
    }

    @Test fun zeroBackgroundReadyShowsGreenEvenWithNoOrStaleLastSeenAndNeverReportingBlocked() {
        // Fresh install / X never reported yet
        val neverSeen = resolveOverviewStatus(
            enabled = true,
            syncMode = SyncMode.ON_OPEN,
            isIncompatibleApi100 = false,
            supportsRemoteConfig = true,
            grantedScopes = listOf("com.twitter.android"),
            diagnostics = JSONObject(),
            marker = JSONObject(),
            nowMs = now,
        )
        assertEquals(OverviewStatusKind.ZeroBackgroundReady, neverSeen.kind)
        assertEquals(OverviewStatusTone.Ready, neverSeen.tone)
        assertEquals(OverviewSubtitleKind.SyncOnOpen, neverSeen.subtitle)

        // Old lastSeen + bridge-failed marker must still stay green in ON_OPEN zero-background mode
        val staleWithMarker = resolveOverviewStatus(
            enabled = true,
            syncMode = SyncMode.ON_OPEN,
            isIncompatibleApi100 = false,
            supportsRemoteConfig = true,
            grantedScopes = listOf("com.twitter.android"),
            diagnostics = JSONObject().put("hooks", 2).put("version", "11.5").put("lastSeen", now - 3_600_000L),
            marker = JSONObject().put("phase", "bridge-failed").put("lastSeen", now - 10_000L),
            lastPullSyncTime = now - 1_800_000L,
            nowMs = now,
        )
        assertEquals(OverviewStatusKind.ZeroBackgroundReady, staleWithMarker.kind)
        assertEquals(OverviewStatusTone.Ready, staleWithMarker.tone)
        assertEquals(OverviewSubtitleKind.LastSynced, staleWithMarker.subtitle)
        assertEquals(now - 1_800_000L, staleWithMarker.lastSyncedAt)
        assertEquals("11.5", staleWithMarker.hostVersion)
    }

    @Test fun silentModeShowsGreenReadyWithSilentSubtitle() {
        val status = resolveOverviewStatus(
            enabled = true,
            syncMode = SyncMode.SILENT,
            isIncompatibleApi100 = false,
            supportsRemoteConfig = true,
            grantedScopes = listOf("com.twitter.android"),
            diagnostics = JSONObject().put("hooks", 1).put("lastSeen", now - 1_000L),
            marker = JSONObject().put("phase", "bridge-failed").put("lastSeen", now - 500L),
            nowMs = now,
        )
        assertEquals(OverviewStatusKind.ZeroBackgroundReady, status.kind)
        assertEquals(OverviewStatusTone.Ready, status.tone)
        assertEquals(OverviewSubtitleKind.SilentMode, status.subtitle)
    }

    @Test fun remoteConfigWithoutXInScopeStaysWaitingForX() {
        val status = resolveOverviewStatus(
            enabled = true,
            syncMode = SyncMode.ON_OPEN,
            isIncompatibleApi100 = false,
            supportsRemoteConfig = true,
            grantedScopes = listOf("com.android.systemui"),
            diagnostics = JSONObject(),
            marker = JSONObject(),
            nowMs = now,
        )
        assertEquals(OverviewStatusKind.WaitingForX, status.kind)
        assertEquals(OverviewStatusTone.Neutral, status.tone)
        assertEquals(OverviewSubtitleKind.EnableInstructions, status.subtitle)
        assertTrue(status.showScopeHint)
    }

    @Test fun liveReportModePreservesActiveAndBridgeBlockedDiagnostics() {
        val active = resolveOverviewStatus(
            enabled = true,
            syncMode = SyncMode.LIVE_REPORT,
            isIncompatibleApi100 = false,
            supportsRemoteConfig = true,
            grantedScopes = listOf("com.twitter.android"),
            diagnostics = JSONObject().put("hooks", 2).put("version", "11.5").put("lastSeen", now - 4_000L),
            marker = JSONObject(),
            nowMs = now,
        )
        assertEquals(OverviewStatusKind.Active, active.kind)
        assertEquals(OverviewStatusTone.Ready, active.tone)
        assertEquals(OverviewSubtitleKind.HostVersion, active.subtitle)

        val blocked = resolveOverviewStatus(
            enabled = true,
            syncMode = SyncMode.LIVE_REPORT,
            isIncompatibleApi100 = false,
            supportsRemoteConfig = true,
            grantedScopes = listOf("com.twitter.android"),
            diagnostics = JSONObject().put("hooks", 2).put("lastSeen", now - 60_000L),
            marker = JSONObject().put("phase", "bridge-failed").put("lastSeen", now - 5_000L),
            nowMs = now,
        )
        assertEquals(OverviewStatusKind.BridgeBlocked, blocked.kind)
        assertEquals(OverviewStatusTone.Warning, blocked.tone)
        assertEquals(OverviewSubtitleKind.BridgeFailed, blocked.subtitle)

        val paused = resolveOverviewStatus(
            enabled = false,
            syncMode = SyncMode.ON_OPEN,
            isIncompatibleApi100 = false,
            supportsRemoteConfig = true,
            grantedScopes = listOf("com.twitter.android"),
            diagnostics = JSONObject(),
            marker = JSONObject(),
            nowMs = now,
        )
        assertEquals(OverviewStatusKind.Paused, paused.kind)
        assertEquals(OverviewStatusTone.Neutral, paused.tone)
    }
}
