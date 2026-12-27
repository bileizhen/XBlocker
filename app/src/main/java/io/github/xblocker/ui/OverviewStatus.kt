// Adapted from SukiSU-Ultra v4.1.3 HomeMiuix.kt StatusCard (GPL-3.0).
// XBlocker: real hook/enabled state and filtering statistics, accessible sizing.
package io.github.xblocker.ui

import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CheckCircleOutline
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.xblocker.R
import io.github.xblocker.data.SyncMode
import org.json.JSONObject
import top.yukonga.miuix.kmp.basic.*
import top.yukonga.miuix.kmp.theme.MiuixTheme
import java.text.DateFormat
import java.util.Date

internal enum class OverviewStatusTone {
    Ready,
    Neutral,
    Warning,
}

internal enum class OverviewStatusKind {
    IncompatibleApi100,
    Paused,
    Active,
    ZeroBackgroundReady,
    BridgeBlocked,
    BridgeBlockedStale,
    ModuleLoaded,
    WaitingForX,
}

internal enum class OverviewSubtitleKind {
    IncompatibleApi100,
    SilentMode,
    LastSynced,
    SyncOnOpen,
    HostVersion,
    BridgeFailed,
    MarkerWithoutReport,
    EnableInstructions,
}

internal data class OverviewStatusModel(
    val kind: OverviewStatusKind,
    val tone: OverviewStatusTone,
    val subtitle: OverviewSubtitleKind,
    val lastSyncedAt: Long = 0L,
    val hostVersion: String = "",
    val showScopeHint: Boolean = false,
)

internal fun resolveOverviewStatus(
    enabled: Boolean,
    syncMode: SyncMode,
    isIncompatibleApi100: Boolean,
    supportsRemoteConfig: Boolean,
    grantedScopes: Collection<String>,
    diagnostics: JSONObject,
    marker: JSONObject,
    lastPullSyncTime: Long = 0L,
    nowMs: Long = System.currentTimeMillis(),
): OverviewStatusModel {
    // Official LSPosed 1.9.x (API 100) still sends SendBinder even though ModernXHook fails
    // with NoSuchMethodException — always surface an explicit warning and never false green.
    if (isIncompatibleApi100) {
        return OverviewStatusModel(
            kind = OverviewStatusKind.IncompatibleApi100,
            tone = OverviewStatusTone.Warning,
            subtitle = OverviewSubtitleKind.IncompatibleApi100,
        )
    }

    val hooked = diagnostics.optInt("hooks") > 0
    val hostVersion = diagnostics.optString("version")
    val diagLastSeen = diagnostics.optLong("lastSeen")
    val latestSyncAt = maxOf(diagLastSeen, lastPullSyncTime)
    val xInScope = "com.twitter.android" in grantedScopes
    val remoteReady = supportsRemoteConfig && xInScope

    val markerLastSeen = marker.optLong("lastSeen")
    val markerFresh = markerLastSeen > 0L && nowMs - markerLastSeen < 600_000L
    val bridgeFailed = marker.optString("phase") == "bridge-failed" && markerLastSeen > diagLastSeen
    val liveReport = syncMode == SyncMode.LIVE_REPORT
    // Never show scary "Reporting blocked" in zero-background modes (ON_OPEN / SILENT).
    val bridgeBlocked = liveReport && markerFresh && bridgeFailed
    val bridgeBlockedStale = liveReport && !markerFresh && bridgeFailed
    val liveActive = !bridgeBlocked && hooked && diagLastSeen > 0L && nowMs - diagLastSeen < 20_000L

    if (!enabled) {
        val pausedSubtitle = when {
            bridgeBlocked || bridgeBlockedStale -> OverviewSubtitleKind.BridgeFailed
            remoteReady && syncMode == SyncMode.SILENT -> OverviewSubtitleKind.SilentMode
            remoteReady && latestSyncAt > 0L -> OverviewSubtitleKind.LastSynced
            remoteReady -> OverviewSubtitleKind.SyncOnOpen
            hooked -> OverviewSubtitleKind.HostVersion
            liveReport && markerFresh -> OverviewSubtitleKind.MarkerWithoutReport
            else -> OverviewSubtitleKind.EnableInstructions
        }
        return OverviewStatusModel(
            kind = OverviewStatusKind.Paused,
            tone = OverviewStatusTone.Neutral,
            subtitle = pausedSubtitle,
            lastSyncedAt = latestSyncAt,
            hostVersion = hostVersion,
            showScopeHint = pausedSubtitle == OverviewSubtitleKind.EnableInstructions,
        )
    }

    if (bridgeBlocked) {
        return OverviewStatusModel(
            kind = OverviewStatusKind.BridgeBlocked,
            tone = OverviewStatusTone.Warning,
            subtitle = OverviewSubtitleKind.BridgeFailed,
        )
    }

    if (liveReport && liveActive) {
        return OverviewStatusModel(
            kind = OverviewStatusKind.Active,
            tone = OverviewStatusTone.Ready,
            subtitle = OverviewSubtitleKind.HostVersion,
            lastSyncedAt = latestSyncAt,
            hostVersion = hostVersion,
        )
    }

    if (remoteReady) {
        if (bridgeBlockedStale) {
            return OverviewStatusModel(
                kind = OverviewStatusKind.BridgeBlockedStale,
                tone = OverviewStatusTone.Warning,
                subtitle = OverviewSubtitleKind.BridgeFailed,
            )
        }
        val subtitle = when {
            syncMode == SyncMode.SILENT -> OverviewSubtitleKind.SilentMode
            latestSyncAt > 0L -> OverviewSubtitleKind.LastSynced
            else -> OverviewSubtitleKind.SyncOnOpen
        }
        return OverviewStatusModel(
            kind = OverviewStatusKind.ZeroBackgroundReady,
            tone = OverviewStatusTone.Ready,
            subtitle = subtitle,
            lastSyncedAt = latestSyncAt,
            hostVersion = hostVersion,
        )
    }

    if (liveActive) {
        return OverviewStatusModel(
            kind = OverviewStatusKind.Active,
            tone = OverviewStatusTone.Ready,
            subtitle = OverviewSubtitleKind.HostVersion,
            lastSyncedAt = latestSyncAt,
            hostVersion = hostVersion,
        )
    }

    if (bridgeBlockedStale) {
        return OverviewStatusModel(
            kind = OverviewStatusKind.BridgeBlockedStale,
            tone = OverviewStatusTone.Warning,
            subtitle = OverviewSubtitleKind.BridgeFailed,
        )
    }

    if (hooked) {
        val subtitle = when {
            syncMode == SyncMode.SILENT -> OverviewSubtitleKind.SilentMode
            !liveReport && latestSyncAt > 0L -> OverviewSubtitleKind.LastSynced
            else -> OverviewSubtitleKind.HostVersion
        }
        return OverviewStatusModel(
            kind = OverviewStatusKind.ModuleLoaded,
            tone = OverviewStatusTone.Neutral,
            subtitle = subtitle,
            lastSyncedAt = latestSyncAt,
            hostVersion = hostVersion,
        )
    }

    val waitingSubtitle = if (liveReport && markerFresh) {
        OverviewSubtitleKind.MarkerWithoutReport
    } else {
        OverviewSubtitleKind.EnableInstructions
    }
    return OverviewStatusModel(
        kind = OverviewStatusKind.WaitingForX,
        tone = OverviewStatusTone.Neutral,
        subtitle = waitingSubtitle,
        showScopeHint = waitingSubtitle == OverviewSubtitleKind.EnableInstructions,
    )
}

@Composable
internal fun OverviewStatus(state: UiState, onHistory: () -> Unit, onRules: () -> Unit) {
    val resources = androidx.compose.ui.platform.LocalResources.current
    val colors = MiuixTheme.colorScheme
    val status = resolveOverviewStatus(
        enabled = state.settings.enabled,
        syncMode = state.syncMode,
        isIncompatibleApi100 = state.isIncompatibleApi100,
        supportsRemoteConfig = state.supportsRemoteConfig,
        grantedScopes = state.grantedScopes,
        diagnostics = state.diagnostics,
        marker = state.marker,
        lastPullSyncTime = state.lastPullSyncTime,
    )
    val monet = state.colorMode >= 3
    val dark = LocalDarkTheme.current
    val cardColor = when (status.tone) {
        OverviewStatusTone.Ready -> when {
            monet -> colors.secondaryContainer
            dark -> Color(0xFF1A3825)
            else -> Color(0xFFDFFAE4)
        }
        OverviewStatusTone.Warning -> if (dark) Color(0xFF3E1D1D) else Color(0xFFFFE5E5)
        OverviewStatusTone.Neutral -> colors.surfaceContainer
    }
    val iconTint = when (status.tone) {
        OverviewStatusTone.Ready -> if (monet) colors.primary.copy(alpha = 0.8f) else Color(0xFF36D167)
        OverviewStatusTone.Warning -> Color(0xFFE53935).copy(alpha = 0.72f)
        OverviewStatusTone.Neutral -> colors.onSurfaceVariantActions.copy(alpha = 0.22f)
    }
    val titleText = when (status.kind) {
        OverviewStatusKind.IncompatibleApi100 -> resources.getString(R.string.overview_api100_incompatible_title)
        OverviewStatusKind.Paused -> resources.getString(R.string.filtering_paused)
        OverviewStatusKind.BridgeBlocked -> resources.getString(R.string.reporting_blocked)
        OverviewStatusKind.Active -> resources.getString(R.string.filtering_active)
        OverviewStatusKind.ZeroBackgroundReady -> resources.getString(R.string.overview_ready_zero_bg)
        OverviewStatusKind.BridgeBlockedStale -> resources.getString(R.string.reporting_blocked_last_session)
        OverviewStatusKind.ModuleLoaded -> resources.getString(R.string.module_loaded)
        OverviewStatusKind.WaitingForX -> resources.getString(R.string.waiting_for_x)
    }
    val subtitleText = when (status.subtitle) {
        OverviewSubtitleKind.IncompatibleApi100 -> resources.getString(R.string.overview_api100_incompatible_summary)
        OverviewSubtitleKind.SilentMode -> resources.getString(R.string.overview_silent_subtitle)
        OverviewSubtitleKind.SyncOnOpen -> resources.getString(R.string.overview_sync_on_open_subtitle)
        OverviewSubtitleKind.LastSynced -> {
            val formatted = DateFormat.getDateTimeInstance(
                DateFormat.SHORT,
                DateFormat.SHORT,
                resources.configuration.locales[0],
            ).format(Date(status.lastSyncedAt))
            if (status.hostVersion.isNotBlank()) {
                resources.getString(R.string.overview_host_last_synced_subtitle, status.hostVersion, formatted)
            } else {
                resources.getString(R.string.overview_last_synced_subtitle, formatted)
            }
        }
        OverviewSubtitleKind.HostVersion -> "X ${status.hostVersion}".trim()
        OverviewSubtitleKind.BridgeFailed -> resources.getString(R.string.check_hma_oss_hiding_rules_nsee_settings)
        OverviewSubtitleKind.MarkerWithoutReport -> resources.getString(R.string.module_is_running_in_x_but_reporting)
        OverviewSubtitleKind.EnableInstructions -> resources.getString(R.string.instructions_1_enable_the_module_and_select_x)
    }

    Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Card(
            modifier = Modifier.weight(1f).fillMaxHeight(),
            colors = CardDefaults.defaultColors(color = cardColor),
        ) {
            Box(Modifier.fillMaxSize().heightIn(min = 174.dp)) {
                Box(Modifier.matchParentSize().offset(38.dp, 45.dp), contentAlignment = Alignment.BottomEnd) {
                    Icon(
                        if (status.tone == OverviewStatusTone.Ready) Icons.Rounded.CheckCircleOutline else Icons.Rounded.ErrorOutline,
                        contentDescription = null, modifier = Modifier.size(170.dp),
                        tint = iconTint,
                    )
                }
                Column(Modifier.fillMaxWidth().padding(16.dp)) {
                    Text(
                        titleText,
                        fontSize = 20.sp, fontWeight = FontWeight.SemiBold,
                        color = colors.onSurface,
                    )
                    Spacer(Modifier.height(2.dp))
                    Text(
                        subtitleText,
                        fontSize = 14.sp, fontWeight = FontWeight.Medium,
                        color = colors.onSurface,
                    )
                    if (status.showScopeHint) {
                        Text(
                            resources.getString(R.string.scope_changes_apply_only_to_newly_started),
                            fontSize = 12.sp,
                            color = colors.onSurfaceVariantSummary,
                        )
                    }
                }
            }
        }
        Column(Modifier.weight(1f).fillMaxHeight(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            MetricCard(resources.getString(R.string.blocked), state.blocked.toString(), Modifier.weight(1f), onHistory)
            MetricCard(resources.getString(R.string.active_rules), state.engine.count.toString(), Modifier.weight(1f), onRules)
        }
    }
}

@Composable
private fun MetricCard(title: String, value: String, modifier: Modifier, onClick: () -> Unit) {
    Card(modifier.fillMaxWidth(), insideMargin = PaddingValues(16.dp), onClick = onClick) {
        Text(title, fontSize = 15.sp, fontWeight = FontWeight.Medium, color = MiuixTheme.colorScheme.onSurfaceVariantSummary)
        Text(value, fontSize = 26.sp, fontWeight = FontWeight.SemiBold, color = MiuixTheme.colorScheme.onSurface)
    }
}
