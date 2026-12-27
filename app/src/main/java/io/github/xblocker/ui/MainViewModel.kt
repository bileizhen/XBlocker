package io.github.xblocker.ui

import io.github.xblocker.R

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import io.github.xblocker.core.FilterSettings
import io.github.xblocker.core.RuleEngine
import io.github.xblocker.core.RuleParser
import io.github.xblocker.data.CloudSync
import io.github.xblocker.data.AppUpdates
import io.github.xblocker.data.PullSyncClient
import io.github.xblocker.data.RemoteConfigSync
import io.github.xblocker.data.Repository
import io.github.xblocker.data.LauncherIcon
import io.github.xblocker.data.InstallResult
import io.github.xblocker.data.SyncMode
import io.github.xblocker.data.UpdateDownloadState
import io.github.xblocker.data.UpdateSource
import io.github.xblocker.data.XposedServiceClient
import io.github.xblocker.data.UpdateActivation
import io.github.xblocker.data.UpdateActivationState
import io.github.xblocker.data.UpdateActivationStore
import io.github.xblocker.download.LegacyMediaSummary
import io.github.xblocker.download.MediaStorage
import io.github.xblocker.download.MigrationProgress
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

data class UiState(
    val ready: Boolean = false,
    val settings: FilterSettings = FilterSettings(),
    val cloud: String = "",
    val engine: RuleEngine = RuleEngine(FilterSettings(), ""),
    val lastSync: Long = 0,
    val syncError: String = "",
    val syncing: Boolean = false,
    val blocked: Long = 0,
    val diagnostics: JSONObject = JSONObject(),
    val marker: JSONObject = JSONObject(),
    val history: List<JSONObject> = emptyList(),
    val fluidCloud: Boolean = false,
    val focusNotification: Boolean = false,
    val colorMode: Int = 0,
    val appearance: AppearanceSettings = AppearanceSettings(),
    val autoUpdate: Boolean = true,
    val launcherIconHidden: Boolean = false,
    val updateChannel: Int = 0,
    val activation: UpdateActivationState? = null,
    val hideMediaFromGallery: Boolean = true,
    val profileDownloadIncludeReposts: Boolean = false,
    val hasAllFilesAccess: Boolean = false,
    val legacyMedia: LegacyMediaSummary? = null,
    val migrationProgress: MigrationProgress? = null,
    val showMigrationDialog: Boolean = false,
    val mediaRefreshToken: Int = 0,
    val message: String = "",
    val syncMode: SyncMode = SyncMode.ON_OPEN,
    val xposedApiVersion: Int = 0,
    val frameworkProperties: Long = 0L,
    val supportsRemoteConfig: Boolean = false,
    val isIncompatibleApi100: Boolean = false,
    val grantedScopes: List<String> = emptyList(),
    val configRevision: Long = 0L,
    val lastPullSyncTime: Long = 0L,
)

/** Fluid cloud is on but system-side scopes are missing; serviceConnected selects the CTA. */
data class ScopePrompt(val missing: List<String>, val serviceConnected: Boolean)

class MainViewModel(app: Application) : AndroidViewModel(app) {
    private val context get() = io.github.xblocker.i18n.AppLanguage.context(getApplication<Application>())
    private val repo = Repository(app)
    private val activationStore = UpdateActivationStore(app)
    private val mutable = MutableStateFlow(UiState())
    val state = mutable.asStateFlow()
    private val update = MutableStateFlow<io.github.xblocker.core.AppRelease?>(null)
    val availableUpdate = update.asStateFlow()
    private val download = MutableStateFlow<UpdateDownloadState>(UpdateDownloadState.Idle)
    val updateDownload = download.asStateFlow()
    private val checking = MutableStateFlow(false)
    val checkingUpdate = checking.asStateFlow()
    private val scopePromptState = MutableStateFlow<ScopePrompt?>(null)
    val scopePrompt = scopePromptState.asStateFlow()
    @Volatile private var scopeChecked = false
    @Volatile private var storageChecked = false
    @Volatile private var pendingStorageAction: String? = null
    @Volatile private var migrationRunning = false
    private val serviceConnectedListener: () -> Unit = {
        viewModelScope.launch {
            refresh()
            runCatching { evaluateScopePrompt() }
        }
    }
    private val pullSyncListener: () -> Unit = {
        viewModelScope.launch { refresh() }
    }
    init {
        viewModelScope.launch { while (true) {
            refresh()
            delay(if (mutable.value.activation?.running == true) 750L else 5000L)
        } }
        if (repo.autoUpdate()) checkForUpdates(automatic = true)
        // Re-evaluate status and scopes immediately when LSPosed binds or a reverse pull arrives.
        XposedServiceClient.addOnConnectedListener(serviceConnectedListener)
        PullSyncClient.addOnSyncListener(pullSyncListener)
    }

    override fun onCleared() {
        XposedServiceClient.removeOnConnectedListener(serviceConnectedListener)
        PullSyncClient.removeOnSyncListener(pullSyncListener)
        super.onCleared()
    }

    /** Prompts once per app version when the fluid cloud route is on but scopes are missing. */
    private fun evaluateScopePrompt() {
        if (io.github.xblocker.BuildConfig.FPA_COMPAT) return
        if (XposedServiceClient.isIncompatibleApi100()) return
        if (scopeChecked) return
        val version = io.github.xblocker.BuildConfig.VERSION_CODE
        if (repo.scopePromptVersion() >= version) return
        if (!mutable.value.fluidCloud) return
        val required = ScopeNotice.requiredScopes()
        if (XposedServiceClient.connected()) {
            val missing = required.filter { it !in XposedServiceClient.scope().orEmpty() }
            if (missing.isEmpty()) repo.setScopePromptShown(version)
            else { scopeChecked = true; scopePromptState.value = ScopePrompt(missing, true) }
        } else if (repo.hookMarker("hook@com.android.systemui") == null) {
            // No libxposed binder (legacy module / fork without delivery): a SystemUI hook
            // marker is the only proof the scope chain is live, so prompt when it is absent.
            scopeChecked = true
            scopePromptState.value = ScopePrompt(required, false)
        } else repo.setScopePromptShown(version)
    }

    fun requestScopes() {
        val prompt = scopePromptState.value ?: return
        dismissScopePrompt()
        if (prompt.serviceConnected) {
            message(context.getString(R.string.handle_the_lsposed_scope_request_in_your))
            XposedServiceClient.requestScope(prompt.missing) { approved, error ->
                message(if (approved != null) context.getString(R.string.scopes_authorized_restart_system_ui_as_instructed, approved.size)
                else context.getString(R.string.authorization_incomplete_you_can_select_scopes_manually, error?.let { io.github.xblocker.i18n.LocalizedText.resolve(context, it) }?.take(80)))
            }
        } else message(context.getString(R.string.open_lsposed_modules_xblocker_select_the_required))
    }

    /** OShin-style manual entry: request the complete scope list in one LSPosed confirmation. */
    fun requestAllScopes() {
        if (io.github.xblocker.BuildConfig.FPA_COMPAT) return
        if (XposedServiceClient.isIncompatibleApi100()) {
            message(context.getString(R.string.lsposed_api100_incompatible_toast))
            return
        }
        if (!XposedServiceClient.connected()) {
            message(context.getString(R.string.lsposed_service_is_unavailable_select_scopes_manually))
            return
        }
        val packages = listOf("com.twitter.android") + ScopeNotice.requiredScopes()
        message(context.getString(R.string.requesting_scopes_handle_the_lsposed_request_in, packages.size))
        XposedServiceClient.requestScope(packages) { approved, error ->
            message(if (approved != null) context.getString(R.string.scopes_authorized_restart_related_processes_as_instructed, approved.size)
            else context.getString(R.string.authorization_incomplete, error?.let { io.github.xblocker.i18n.LocalizedText.resolve(context, it) }?.take(80)))
        }
    }

    fun dismissScopePrompt() {
        repo.setScopePromptShown(io.github.xblocker.BuildConfig.VERSION_CODE)
        scopePromptState.value = null
    }

    fun dismissUpdate() {
        update.value = null
        download.value = UpdateDownloadState.Idle
    }

    fun setAutoUpdate(enabled: Boolean) {
        repo.setAutoUpdate(enabled)
        mutable.value = mutable.value.copy(autoUpdate = enabled)
    }

    fun setProfileDownloadIncludeReposts(enabled: Boolean) {
        repo.setProfileDownloadIncludeReposts(enabled)
        mutable.value = mutable.value.copy(profileDownloadIncludeReposts = enabled)
    }

    fun setSyncMode(mode: SyncMode) {
        if (mode == mutable.value.syncMode) return
        repo.setSyncMode(mode)
        mutable.value = mutable.value.copy(syncMode = mode, configRevision = repo.configRevision())
        if (mode != SyncMode.SILENT) {
            PullSyncClient.pullAsync(getApplication())
        }
    }

    fun pullSyncNow() {
        val app = getApplication<Application>()
        if (mutable.value.syncMode == SyncMode.SILENT) {
            viewModelScope.launch { refresh() }
            return
        }
        PullSyncClient.pullAsync(app) {
            viewModelScope.launch { refresh() }
        }
    }

    /** Toggles DCIM/X/.nomedia hiding. Returns false when All Files Access must be granted first. */
    fun setHideMediaFromGallery(enabled: Boolean): Boolean {
        val app = getApplication<Application>()
        if (!MediaStorage.hasAllFilesAccess(app)) {
            pendingStorageAction = if (enabled) "hide" else "show"
            return false
        }
        repo.setHideMediaFromGallery(enabled)
        mutable.value = mutable.value.copy(hideMediaFromGallery = enabled, hasAllFilesAccess = true)
        viewModelScope.launch {
            val ok = withContext(Dispatchers.IO) { MediaStorage.syncGalleryVisibility(app, enabled) }
            if (ok) {
                RemoteConfigSync.syncSavedMediaIdsAsync(app)
                message(context.getString(if (enabled) R.string.media_gallery_hidden_applied else R.string.media_gallery_visible_applied))
                mutable.value = mutable.value.copy(mediaRefreshToken = mutable.value.mediaRefreshToken + 1)
            } else {
                message(context.getString(R.string.media_storage_permission_required))
            }
        }
        return true
    }

    fun preparePermissionForMigration() {
        pendingStorageAction = "migrate"
    }

    fun preparePermissionForHideSync() {
        pendingStorageAction = if (mutable.value.hideMediaFromGallery) "hide" else "show"
    }

    fun openMigrationDialog() {
        val app = getApplication<Application>()
        viewModelScope.launch {
            val granted = MediaStorage.hasAllFilesAccess(app)
            val legacy = withContext(Dispatchers.IO) { MediaStorage.inspectLegacy(app) }
            mutable.value = mutable.value.copy(hasAllFilesAccess = granted, legacyMedia = legacy, showMigrationDialog = true)
        }
    }

    fun dismissMigrationDialog() {
        if (migrationRunning) return
        repo.setMediaMigrationPromptHandled(MEDIA_MIGRATION_VERSION)
        mutable.value = mutable.value.copy(showMigrationDialog = false)
    }

    fun startMediaMigration() {
        if (migrationRunning) return
        val app = getApplication<Application>()
        if (!MediaStorage.hasAllFilesAccess(app)) {
            pendingStorageAction = "migrate"
            return
        }
        migrationRunning = true
        val hide = repo.hideMediaFromGallery()
        mutable.value = mutable.value.copy(
            showMigrationDialog = true,
            migrationProgress = MigrationProgress(0, mutable.value.legacyMedia?.fileCount ?: 0, 0, 0, 0),
        )
        viewModelScope.launch {
            val result = try {
                withContext(Dispatchers.IO) {
                    MediaStorage.migrateLegacyToDcim(app, hide) { progress ->
                        mutable.value = mutable.value.copy(migrationProgress = progress)
                    }
                }
            } finally {
                migrationRunning = false
            }
            val remaining = withContext(Dispatchers.IO) { MediaStorage.inspectLegacy(app) }
            if (result.failed == 0) repo.setMediaMigrationPromptHandled(MEDIA_MIGRATION_VERSION)
            RemoteConfigSync.syncSavedMediaIdsAsync(app)
            mutable.value = mutable.value.copy(
                hasAllFilesAccess = MediaStorage.hasAllFilesAccess(app),
                legacyMedia = remaining,
                migrationProgress = null,
                showMigrationDialog = false,
                mediaRefreshToken = mutable.value.mediaRefreshToken + 1,
            )
            val msg = when {
                result.total == 0 -> context.getString(R.string.media_migration_none)
                result.failed > 0 -> context.getString(R.string.media_migration_partial, result.moved, result.skipped, result.failed)
                else -> context.getString(R.string.media_migration_done, result.moved + result.skipped)
            }
            message(msg)
        }
    }

    fun onStoragePermissionReturned() {
        val app = getApplication<Application>()
        val granted = MediaStorage.hasAllFilesAccess(app)
        val pending = pendingStorageAction
        pendingStorageAction = null
        viewModelScope.launch {
            val legacy = withContext(Dispatchers.IO) { MediaStorage.inspectLegacy(app) }
            mutable.value = mutable.value.copy(
                hasAllFilesAccess = granted,
                legacyMedia = legacy,
                mediaRefreshToken = mutable.value.mediaRefreshToken + 1,
            )
            if (!granted) {
                if (pending != null) message(context.getString(R.string.media_storage_permission_required))
                return@launch
            }
            when (pending) {
                "hide" -> setHideMediaFromGallery(true)
                "show" -> setHideMediaFromGallery(false)
                "migrate" -> startMediaMigration()
                else -> {
                    val hide = repo.hideMediaFromGallery()
                    withContext(Dispatchers.IO) {
                        if (MediaStorage.rootDir().exists()) MediaStorage.syncGalleryVisibility(app, hide)
                    }
                }
            }
            RemoteConfigSync.syncSavedMediaIdsAsync(app)
        }
    }

    private fun evaluateMediaStorage() {
        if (storageChecked) return
        storageChecked = true
        val app = getApplication<Application>()
        viewModelScope.launch {
            val granted = MediaStorage.hasAllFilesAccess(app)
            val hide = repo.hideMediaFromGallery()
            val legacy = withContext(Dispatchers.IO) {
                if (granted && MediaStorage.rootDir().exists()) {
                    MediaStorage.ensureNoMediaMarker(app, hide)
                }
                MediaStorage.inspectLegacy(app)
            }
            val shouldPrompt = repo.mediaMigrationPromptVersion() < MEDIA_MIGRATION_VERSION && legacy.hasLegacy
            mutable.value = mutable.value.copy(
                hideMediaFromGallery = hide,
                hasAllFilesAccess = granted,
                legacyMedia = legacy,
                showMigrationDialog = mutable.value.showMigrationDialog || shouldPrompt,
            )
        }
    }

    fun setLauncherIconHidden(hidden: Boolean) {
        if (io.github.xblocker.BuildConfig.FPA_COMPAT && hidden) return
        runCatching { LauncherIcon.setHidden(context, hidden) }
            .onSuccess {
                mutable.value = mutable.value.copy(launcherIconHidden = LauncherIcon.isHidden(context))
            }
            .onFailure { message(context.getString(R.string.unable_to_change_launcher_icon)) }
    }

    fun setUpdateChannel(channel: Int) {
        if (channel == mutable.value.updateChannel) return
        repo.setUpdateChannel(channel)
        mutable.value = mutable.value.copy(updateChannel = channel)
        // Reflect the new channel immediately so switching to pre-release offers the RC.
        checkForUpdates()
    }

    fun checkForUpdates(automatic: Boolean = false) {
        if (io.github.xblocker.BuildConfig.FPA_COMPAT) return
        if (checking.value) return
        checking.value = true
        viewModelScope.launch {
            try {
                val channel = io.github.xblocker.data.UpdateChannel.entries[repo.updateChannel()]
                val previous = update.value
                val next = withContext(Dispatchers.IO) { AppUpdates.check(channel) }
                update.value = next
                if (next?.version != previous?.version) download.value = UpdateDownloadState.Idle
                if (!automatic && next == null) message(context.getString(R.string.you_are_up_to_date_for_this))
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                if (!automatic) message(context.getString(R.string.unable_to_check_for_updates_try_again))
            } finally { checking.value = false }
        }
    }

    fun downloadUpdate(source: UpdateSource) {
        val release = update.value ?: return
        if (download.value is UpdateDownloadState.Downloading) return
        val app = getApplication<Application>()
        download.value = UpdateDownloadState.Downloading(source, 0L, -1L)
        viewModelScope.launch {
            try {
                val file = withContext(Dispatchers.IO) {
                    AppUpdates.download(app, release, source) { received, total ->
                        download.value = UpdateDownloadState.Downloading(source, received, total)
                    }
                }
                download.value = UpdateDownloadState.Ready(source, file)
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                download.value = UpdateDownloadState.Failed(source, error.message ?: context.getString(R.string.download_failed_title))
            }
        }
    }

    fun installDownloaded() {
        val ready = download.value as? UpdateDownloadState.Ready ?: return
        val app = getApplication<Application>()
        runCatching { AppUpdates.install(app, ready.file) }
            .onSuccess { result ->
                when (result) {
                    InstallResult.Started -> {
                        message(context.getString(R.string.system_installation_requested))
                        dismissUpdate()
                    }
                    InstallResult.PermissionRequired -> message(context.getString(R.string.allow_this_app_to_install_unknown_apps))
                }
            }
            .onFailure { message(context.getString(R.string.unable_to_start_installation,
                it.message?.let { error -> io.github.xblocker.i18n.LocalizedText.resolve(context, error) }
                    ?: context.getString(R.string.please_try_again))) }
    }
    private suspend fun refresh() {
        val next = withContext(Dispatchers.IO) {
            val settings = repo.settings(); val cloud = repo.cloud()
            val history = repo.history()
            val current = mutable.value
            current.copy(ready = true, settings = settings, cloud = cloud,
                engine = if (current.settings == settings && current.cloud == cloud) current.engine else RuleEngine(settings, cloud),
                lastSync = repo.lastSync(), syncError = repo.syncError(), blocked = repo.blocked(), diagnostics = repo.diagnostics(),
                marker = repo.marker(),
                fluidCloud = repo.fluidCloud(),
                focusNotification = repo.focusNotification(),
                colorMode = repo.colorMode(),
                appearance = repo.appearance(),
                autoUpdate = repo.autoUpdate(),
                activation = activationStore.read(),
                updateChannel = repo.updateChannel(),
                hideMediaFromGallery = repo.hideMediaFromGallery(),
                profileDownloadIncludeReposts = repo.profileDownloadIncludeReposts(),
                hasAllFilesAccess = MediaStorage.hasAllFilesAccess(getApplication()),
                syncMode = repo.syncMode(),
                xposedApiVersion = XposedServiceClient.apiVersion(),
                frameworkProperties = XposedServiceClient.frameworkProperties(),
                supportsRemoteConfig = XposedServiceClient.supportsRemoteConfig(),
                isIncompatibleApi100 = XposedServiceClient.isIncompatibleApi100(),
                grantedScopes = if (XposedServiceClient.connected() && !XposedServiceClient.isIncompatibleApi100()) {
                    XposedServiceClient.scope().orEmpty()
                } else {
                    emptyList()
                },
                configRevision = repo.configRevision(),
                lastPullSyncTime = repo.lastPullSyncTime(),
                history = (history.length() - 1 downTo 0).map { history.getJSONObject(it) })
        }
        mutable.value = next.copy(syncing = mutable.value.syncing, message = mutable.value.message,
            appearance = repo.appearance(), colorMode = repo.colorMode(),
            launcherIconHidden = LauncherIcon.isHidden(context))
        if (next.ready) {
            runCatching { evaluateScopePrompt() }
            runCatching { evaluateMediaStorage() }
        }
    }
    fun update(change: (FilterSettings) -> FilterSettings) { viewModelScope.launch {
        withContext(Dispatchers.IO) { repo.save(change(repo.settings())) }; refresh()
    } }
    fun sync() {
        if (mutable.value.syncing) return
        mutable.value = mutable.value.copy(syncing = true)
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) { CloudSync.sync(repo) }
            refresh()
            mutable.value = mutable.value.copy(syncing = false, message = if (result.isSuccess) context.getString(R.string.cloud_rules_updated) else io.github.xblocker.i18n.LocalizedText.resolve(context, repo.syncError()))
        }
    }
    fun message(text: String) { mutable.value = mutable.value.copy(message = text) }
    fun dismissActivation() {
        val current = activationStore.read() ?: return
        activationStore.update(current.token) { it.copy(dismissed = true) }
        mutable.value = mutable.value.copy(activation = activationStore.read())
    }
    fun retryActivation() {
        UpdateActivation.retry(getApplication())
        mutable.value = mutable.value.copy(activation = activationStore.read())
    }
    fun setColorMode(mode: Int) { viewModelScope.launch {
        withContext(Dispatchers.IO) { repo.setColorMode(mode) }; refresh()
    } }
    fun setAppearance(value: AppearanceSettings) {
        // UI preferences are tiny; persist and publish together on the main thread so
        // rapid toggles cannot overwrite one another while a refresh is suspended.
        repo.setAppearance(value)
        mutable.value = mutable.value.copy(appearance = value)
    }
    fun setFluidCloud(enabled: Boolean) { viewModelScope.launch {
        withContext(Dispatchers.IO) { repo.setFluidCloud(enabled) }
        val app = getApplication<Application>()
        runCatching {
            if (!enabled) app.getSystemService(android.app.NotificationManager::class.java)
                ?.cancel(io.github.xblocker.fluid.FluidStatus.CAPSULE_ID)
        }.onFailure { message(context.getString(R.string.unable_to_update_live_status_notification, it.message?.take(80))) }
        refresh()
        if (enabled) runCatching { evaluateScopePrompt() }
    } }
    fun setFocusNotification(enabled: Boolean) { viewModelScope.launch {
        withContext(Dispatchers.IO) { repo.setFocusNotification(enabled) }
        val app = getApplication<Application>()
        runCatching {
            if (!enabled) app.getSystemService(android.app.NotificationManager::class.java)
                ?.cancel(io.github.xblocker.fluid.FocusStatus.NOTIFICATION_ID)
        }.onFailure { message(context.getString(R.string.unable_to_update_focus_notification, it.message?.take(80))) }
        refresh()
    } }
    fun clearHistory() { viewModelScope.launch { withContext(Dispatchers.IO) { repo.clearHistory() }; refresh() } }
    fun saveText(kind: String, text: String): Boolean {
        if (text.length > 64_000) { message(context.getString(R.string.content_cannot_exceed_64_000_characters)); return false }
        if (kind == "whitelist") {
            val handles = text.lineSequence().map(RuleParser::handle).filter { it.isNotEmpty() }.toSet()
            if (handles.any { !it.matches(Regex("[a-z0-9_]{1,15}")) }) { message(context.getString(R.string.enter_one_valid_username_per_line)); return false }
            update { it.copy(whitelist = handles) }
        } else {
            val check = RuleEngine(FilterSettings(cloudEnabled = false, customRules = text), "")
            if (check.rejected.isNotEmpty()) { message(context.getString(R.string.not_saved, io.github.xblocker.i18n.LocalizedText.resolve(context, check.rejected.first().reason))); return false }
            update { it.copy(customRules = text) }
        }
        message(context.getString(R.string.saved_changes_take_effect_in_x_in))
        return true
    }

    private companion object {
        const val MEDIA_MIGRATION_VERSION = 1
    }
}
