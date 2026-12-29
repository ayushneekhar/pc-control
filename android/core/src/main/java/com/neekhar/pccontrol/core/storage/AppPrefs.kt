package com.neekhar.pccontrol.core.storage

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.neekhar.pccontrol.core.theme.ThemeMode
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import java.io.IOException

private val Context.pcControlDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "pc_control_prefs",
)

enum class ChatBusySendMode(
    val storageValue: String,
    val label: String,
) {
    QUEUE("queue", "Queue"),
    STEER("steer", "Steer");

    val opposite: ChatBusySendMode
        get() = if (this == QUEUE) STEER else QUEUE

    companion object {
        fun fromStorage(raw: String?): ChatBusySendMode =
            when (raw?.trim()?.lowercase()) {
                STEER.storageValue -> STEER
                else -> QUEUE
            }
    }
}

data class AppPrefsSnapshot(
    val serverUrl: String = AppPrefs.DEFAULT_SERVER_URL,
    val apiUrl: String = AppPrefs.DEFAULT_API_URL,
    val apiToken: String = "",
    val cfAccessClientId: String = "",
    val cfAccessClientSecret: String = "",
    val chatUrl: String = "",
    val chatToken: String = "",
    val themeMode: ThemeMode = ThemeMode.System,
    val notificationsEnabled: Boolean = true,
    val rootNotificationsEnabled: Boolean = true,
    val chatNotificationsEnabled: Boolean = true,
    val downloadNotificationsEnabled: Boolean = true,
    val usageAlertsNotificationsEnabled: Boolean = true,
    val lastSelectedCam: String = AppPrefs.DEFAULT_CAM,
    val lastTvDeviceName: String? = null,
    val syncPlayDeviceId: String? = null,
    val deviceFingerprint: String? = null,
    val pushToken: String? = null,
    val pushError: String? = null,
    val liveDismissedIds: Set<String> = emptySet(),
    val keyringCiphertext: String? = null,
    val keyringIv: String? = null,
    val subtitleFontSize: String = "medium",
    val subtitleBgOpacity: Int = 170,
    val watchDownloadProfile: String = "1080p",
    val smartDownloadsEnabled: Boolean = false,
    val smartDownloadsKeepCount: Int = 2,
    val smartDownloadsAutoDeleteDays: Int = 3,
    val chatStashedDraftsJson: String = "",
    val chatBusySendMode: ChatBusySendMode = ChatBusySendMode.QUEUE,
    val watchSearchHistoryJson: String = "",
    val userToken: String = "",
    val userRole: String = "",
    val username: String = "",
    val displayName: String = "",
    val jobProfile: String = "",
    val jellyfinUser: String = "",
    val capabilitiesJson: String = "",
    val smsSyncEnabled: Boolean = false,
    val smsTempOtpUntilMs: Long = 0L,
    val smsLastSyncMs: Long = 0L,
    val smsLastSyncedCount: Int = 0,
) {
    /**
     * Effective Bearer credential for Cloudflare Public API:
     * - Member user session (`pcc_u_...`) always takes precedence when active so RBAC isolation holds.
     * - Admin legacy `apiToken` preserves 100% seamless backward compatibility.
     */
    val activeBearerToken: String
        get() = when {
            userToken.isNotBlank() && userRole.equals("member", ignoreCase = true) -> userToken
            apiToken.isNotBlank() -> apiToken
            else -> userToken
        }

    /** True when the unified off-Tailscale Cloudflare Public API has both URL and Bearer token set. */
    val isPublicApiConfigured: Boolean
        get() = apiUrl.isNotBlank() && activeBearerToken.isNotBlank()

    /** True when authenticated as a restricted `member` user. */
    val isMemberSession: Boolean
        get() = userToken.isNotBlank() && userRole.equals("member", ignoreCase = true)
}

/**
 * Persistent application preferences backed by Jetpack DataStore Preferences.
 * Exposes both reactive [Flow]s for Compose and a live [current] snapshot for network/service layers.
 */
class AppPrefs(
    private val dataStore: DataStore<Preferences>,
    scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
) {
    constructor(context: Context) : this(context.applicationContext.pcControlDataStore)

    private object Keys {
        val SERVER_URL = stringPreferencesKey("server_url")
        val API_URL = stringPreferencesKey("api_url")
        val API_TOKEN = stringPreferencesKey("api_token")
        val CF_ACCESS_CLIENT_ID = stringPreferencesKey("cf_access_client_id")
        val CF_ACCESS_CLIENT_SECRET = stringPreferencesKey("cf_access_client_secret")
        val CHAT_URL = stringPreferencesKey("chat_url")
        val CHAT_TOKEN = stringPreferencesKey("chat_token")
        val THEME_MODE = stringPreferencesKey("theme_mode")
        val NOTIFICATIONS_ENABLED = booleanPreferencesKey("notifications_enabled")
        val ROOT_NOTIFICATIONS = booleanPreferencesKey("root_notifications_enabled")
        val CHAT_NOTIFICATIONS = booleanPreferencesKey("chat_notifications_enabled")
        val DOWNLOAD_NOTIFICATIONS = booleanPreferencesKey("download_notifications_enabled")
        val USAGE_ALERTS_NOTIFICATIONS = booleanPreferencesKey("usage_alerts_notifications_enabled")
        val LAST_SELECTED_CAM = stringPreferencesKey("last_selected_cam")
        val LAST_TV_DEVICE_NAME = stringPreferencesKey("last_tv_device_name")
        val SYNCPLAY_DEVICE_ID = stringPreferencesKey("syncplay_device_id")
        val DEVICE_FINGERPRINT = stringPreferencesKey("device_fingerprint")
        val PUSH_TOKEN = stringPreferencesKey("push_token")
        val PUSH_ERROR = stringPreferencesKey("push_error")
        val LIVE_DISMISSED_IDS = stringSetPreferencesKey("live_dismissed_ids")
        val KEYRING_CIPHERTEXT = stringPreferencesKey("keyring_ciphertext")
        val KEYRING_IV = stringPreferencesKey("keyring_iv")
        val SUBTITLE_FONT_SIZE = stringPreferencesKey("subtitle_font_size")
        val SUBTITLE_BG_OPACITY = intPreferencesKey("subtitle_bg_opacity")
        val WATCH_DOWNLOAD_PROFILE = stringPreferencesKey("watch_download_profile")
        val SMART_DOWNLOADS_ENABLED = booleanPreferencesKey("smart_downloads_enabled")
        val SMART_DOWNLOADS_KEEP_COUNT = intPreferencesKey("smart_downloads_keep_count")
        val SMART_DOWNLOADS_AUTO_DELETE_DAYS = intPreferencesKey("smart_downloads_auto_delete_days")
        val CHAT_STASHED_DRAFTS = stringPreferencesKey("chat_stashed_drafts")
        val CHAT_BUSY_SEND_MODE = stringPreferencesKey("chat_busy_send_mode")
        val WATCH_SEARCH_HISTORY = stringPreferencesKey("watch_search_history")
        val USER_TOKEN = stringPreferencesKey("auth_user_token")
        val USER_ROLE = stringPreferencesKey("auth_user_role")
        val USERNAME = stringPreferencesKey("auth_username")
        val DISPLAY_NAME = stringPreferencesKey("auth_display_name")
        val JOB_PROFILE = stringPreferencesKey("auth_job_profile")
        val JELLYFIN_USER = stringPreferencesKey("auth_jellyfin_user")
        val CAPABILITIES_JSON = stringPreferencesKey("auth_capabilities_json")
        val SMS_SYNC_ENABLED = booleanPreferencesKey("sms_sync_enabled")
        val SMS_TEMP_OTP_UNTIL_MS = longPreferencesKey("sms_temp_otp_until_ms")
        val SMS_LAST_SYNC_MS = longPreferencesKey("sms_last_sync_ms")
        val SMS_LAST_SYNCED_COUNT = intPreferencesKey("sms_last_synced_count")
    }

    private val _current = MutableStateFlow(AppPrefsSnapshot())
    private val loaded = CompletableDeferred<AppPrefsSnapshot>()

    /** In-memory state synced with DataStore for fast synchronous reads. */
    val current: StateFlow<AppPrefsSnapshot> = _current.asStateFlow()

    val snapshots: Flow<AppPrefsSnapshot> = dataStore.data
        .catch { err ->
            if (err is IOException) emit(emptyPreferences()) else throw err
        }
        .map { prefs -> prefs.toSnapshot() }
        .distinctUntilChanged()

    val serverUrl: Flow<String> = snapshots.map { it.serverUrl }.distinctUntilChanged()
    val apiUrl: Flow<String> = snapshots.map { it.apiUrl }.distinctUntilChanged()
    val apiToken: Flow<String> = snapshots.map { it.apiToken }.distinctUntilChanged()
    val cfAccessClientId: Flow<String> = snapshots.map { it.cfAccessClientId }.distinctUntilChanged()
    val cfAccessClientSecret: Flow<String> = snapshots.map { it.cfAccessClientSecret }.distinctUntilChanged()
    val chatUrl: Flow<String> = snapshots.map { it.chatUrl }.distinctUntilChanged()
    val chatToken: Flow<String> = snapshots.map { it.chatToken }.distinctUntilChanged()
    val themeMode: Flow<ThemeMode> = snapshots.map { it.themeMode }.distinctUntilChanged()
    val notificationsEnabled: Flow<Boolean> = snapshots.map { it.notificationsEnabled }.distinctUntilChanged()
    val rootNotificationsEnabled: Flow<Boolean> = snapshots.map { it.rootNotificationsEnabled }.distinctUntilChanged()
    val chatNotificationsEnabled: Flow<Boolean> = snapshots.map { it.chatNotificationsEnabled }.distinctUntilChanged()
    val downloadNotificationsEnabled: Flow<Boolean> = snapshots.map { it.downloadNotificationsEnabled }.distinctUntilChanged()
    val usageAlertsNotificationsEnabled: Flow<Boolean> = snapshots.map { it.usageAlertsNotificationsEnabled }.distinctUntilChanged()
    val lastSelectedCam: Flow<String> = snapshots.map { it.lastSelectedCam }.distinctUntilChanged()
    val deviceFingerprint: Flow<String?> = snapshots.map { it.deviceFingerprint }.distinctUntilChanged()
    val pushToken: Flow<String?> = snapshots.map { it.pushToken }.distinctUntilChanged()
    val pushError: Flow<String?> = snapshots.map { it.pushError }.distinctUntilChanged()
    val liveDismissedIds: Flow<Set<String>> = snapshots.map { it.liveDismissedIds }.distinctUntilChanged()
    val chatStashedDraftsJson: Flow<String> = snapshots.map { it.chatStashedDraftsJson }.distinctUntilChanged()
    val chatBusySendMode: Flow<ChatBusySendMode> = snapshots.map { it.chatBusySendMode }.distinctUntilChanged()
    val watchSearchHistoryJson: Flow<String> = snapshots.map { it.watchSearchHistoryJson }.distinctUntilChanged()

    init {
        scope.launch {
            snapshots.collect { snap ->
                _current.value = snap
                if (!loaded.isCompleted) {
                    loaded.complete(snap)
                }
            }
        }
    }

    /**
     * Suspends until the first DataStore emission has loaded persisted preferences from disk,
     * then returns the latest in-memory snapshot.
     */
    suspend fun awaitLoaded(): AppPrefsSnapshot {
        loaded.await()
        return _current.value
    }

    /** Suspends until DataStore has read persisted preferences from disk. */
    suspend fun snapshot(): AppPrefsSnapshot {
        val snap = snapshots.first()
        _current.value = snap
        if (!loaded.isCompleted) {
            loaded.complete(snap)
        }
        return snap
    }

    suspend fun setServerUrl(rawUrl: String) {
        val normalized = normalizeServerUrl(rawUrl)
        _current.value = _current.value.copy(serverUrl = normalized)
        dataStore.edit { prefs ->
            prefs[Keys.SERVER_URL] = normalized
        }
    }

    suspend fun setPublicApiConfig(
        rawUrl: String,
        rawApiToken: String,
        rawCfClientId: String,
        rawCfClientSecret: String,
    ) {
        val cleanUrl = normalizeApiUrl(rawUrl)
        val cleanToken = rawApiToken.trim()
        val cleanCfId = rawCfClientId.trim()
        val cleanCfSecret = rawCfClientSecret.trim()
        _current.value = _current.value.copy(
            apiUrl = cleanUrl,
            apiToken = cleanToken,
            cfAccessClientId = cleanCfId,
            cfAccessClientSecret = cleanCfSecret,
        )
        dataStore.edit { prefs ->
            prefs[Keys.API_URL] = cleanUrl
            if (cleanToken.isEmpty()) prefs.remove(Keys.API_TOKEN) else prefs[Keys.API_TOKEN] = cleanToken
            if (cleanCfId.isEmpty()) prefs.remove(Keys.CF_ACCESS_CLIENT_ID) else prefs[Keys.CF_ACCESS_CLIENT_ID] = cleanCfId
            if (cleanCfSecret.isEmpty()) prefs.remove(Keys.CF_ACCESS_CLIENT_SECRET) else prefs[Keys.CF_ACCESS_CLIENT_SECRET] = cleanCfSecret
        }
    }

    @Deprecated("Replaced by unified setPublicApiConfig")
    suspend fun setChatConfig(rawUrl: String, rawToken: String) {
        val cleanUrl = normalizeChatUrl(rawUrl)
        val cleanToken = rawToken.trim()
        _current.value = _current.value.copy(chatUrl = cleanUrl, chatToken = cleanToken)
        dataStore.edit { prefs ->
            if (cleanUrl.isEmpty()) prefs.remove(Keys.CHAT_URL) else prefs[Keys.CHAT_URL] = cleanUrl
            if (cleanToken.isEmpty()) prefs.remove(Keys.CHAT_TOKEN) else prefs[Keys.CHAT_TOKEN] = cleanToken
        }
    }

    suspend fun setThemeMode(mode: ThemeMode) {
        _current.value = _current.value.copy(themeMode = mode)
        dataStore.edit { prefs ->
            prefs[Keys.THEME_MODE] = mode.storageValue
        }
    }

    suspend fun setNotificationsEnabled(enabled: Boolean) {
        _current.value = _current.value.copy(notificationsEnabled = enabled)
        dataStore.edit { prefs ->
            prefs[Keys.NOTIFICATIONS_ENABLED] = enabled
        }
    }

    suspend fun setNotificationChannels(
        root: Boolean? = null,
        chat: Boolean? = null,
        downloads: Boolean? = null,
        usageAlerts: Boolean? = null,
    ) {
        _current.value = _current.value.copy(
            rootNotificationsEnabled = root ?: _current.value.rootNotificationsEnabled,
            chatNotificationsEnabled = chat ?: _current.value.chatNotificationsEnabled,
            downloadNotificationsEnabled = downloads ?: _current.value.downloadNotificationsEnabled,
            usageAlertsNotificationsEnabled = usageAlerts ?: _current.value.usageAlertsNotificationsEnabled,
        )
        dataStore.edit { prefs ->
            if (root != null) prefs[Keys.ROOT_NOTIFICATIONS] = root
            if (chat != null) prefs[Keys.CHAT_NOTIFICATIONS] = chat
            if (downloads != null) prefs[Keys.DOWNLOAD_NOTIFICATIONS] = downloads
            if (usageAlerts != null) prefs[Keys.USAGE_ALERTS_NOTIFICATIONS] = usageAlerts
        }
    }

    suspend fun setLastSelectedCam(cam: String) {
        val clean = cam.trim().ifEmpty { DEFAULT_CAM }
        _current.value = _current.value.copy(lastSelectedCam = clean)
        dataStore.edit { prefs ->
            prefs[Keys.LAST_SELECTED_CAM] = clean
        }
    }

    suspend fun setLastTvDeviceName(deviceName: String?) {
        val clean = deviceName?.trim()?.takeIf { it.isNotEmpty() }
        _current.value = _current.value.copy(lastTvDeviceName = clean)
        dataStore.edit { prefs ->
            if (clean == null) prefs.remove(Keys.LAST_TV_DEVICE_NAME) else prefs[Keys.LAST_TV_DEVICE_NAME] = clean
        }
    }

    suspend fun getOrCreateSyncPlayDeviceId(): String {
        val snap = awaitLoaded()
        val existing = snap.syncPlayDeviceId?.trim()?.takeIf { it.isNotEmpty() }
        if (existing != null) return existing
        val generated = "pcc-sp-${java.util.UUID.randomUUID().toString().replace("-", "").take(16)}"
        _current.value = _current.value.copy(syncPlayDeviceId = generated)
        dataStore.edit { prefs ->
            prefs[Keys.SYNCPLAY_DEVICE_ID] = generated
        }
        return generated
    }

    suspend fun setDeviceFingerprint(fingerprint: String?) {
        val clean = fingerprint?.trim()?.takeIf { it.isNotEmpty() }
        _current.value = _current.value.copy(deviceFingerprint = clean)
        dataStore.edit { prefs ->
            if (clean == null) prefs.remove(Keys.DEVICE_FINGERPRINT) else prefs[Keys.DEVICE_FINGERPRINT] = clean
        }
    }

    suspend fun setPushStatus(token: String?, error: String?) {
        _current.value = _current.value.copy(pushToken = token, pushError = error)
        dataStore.edit { prefs ->
            if (token == null) prefs.remove(Keys.PUSH_TOKEN) else prefs[Keys.PUSH_TOKEN] = token
            if (error == null) prefs.remove(Keys.PUSH_ERROR) else prefs[Keys.PUSH_ERROR] = error
        }
    }

    suspend fun setLiveDismissedIds(ids: Set<String>) {
        _current.value = _current.value.copy(liveDismissedIds = ids)
        dataStore.edit { prefs ->
            prefs[Keys.LIVE_DISMISSED_IDS] = ids
        }
    }

    suspend fun setKeyringBlob(ciphertext: String, iv: String) {
        _current.value = _current.value.copy(keyringCiphertext = ciphertext, keyringIv = iv)
        dataStore.edit { prefs ->
            prefs[Keys.KEYRING_CIPHERTEXT] = ciphertext
            prefs[Keys.KEYRING_IV] = iv
        }
    }

    suspend fun clearKeyringBlob() {
        _current.value = _current.value.copy(keyringCiphertext = null, keyringIv = null)
        dataStore.edit { prefs ->
            prefs.remove(Keys.KEYRING_CIPHERTEXT)
            prefs.remove(Keys.KEYRING_IV)
        }
    }

    suspend fun setSubtitleStyle(fontSize: String? = null, bgOpacity: Int? = null) {
        val cleanSize = fontSize?.trim()?.lowercase()?.takeIf { it in setOf("small", "medium", "large", "xl") }
        val cleanAlpha = bgOpacity?.coerceIn(0, 255)
        _current.value = _current.value.copy(
            subtitleFontSize = cleanSize ?: _current.value.subtitleFontSize,
            subtitleBgOpacity = cleanAlpha ?: _current.value.subtitleBgOpacity,
        )
        dataStore.edit { prefs ->
            if (cleanSize != null) prefs[Keys.SUBTITLE_FONT_SIZE] = cleanSize
            if (cleanAlpha != null) prefs[Keys.SUBTITLE_BG_OPACITY] = cleanAlpha
        }
    }

    suspend fun setWatchDownloadProfile(profile: String) {
        val clean = profile.trim().lowercase().takeIf { it in setOf("original", "1080p", "720p") } ?: "1080p"
        _current.value = _current.value.copy(watchDownloadProfile = clean)
        dataStore.edit { prefs ->
            prefs[Keys.WATCH_DOWNLOAD_PROFILE] = clean
        }
    }

    suspend fun setSmartDownloadsConfig(
        enabled: Boolean? = null,
        keepCount: Int? = null,
        autoDeleteDays: Int? = null,
        profile: String? = null,
    ) {
        val cleanKeep = keepCount?.coerceIn(1, 5)
        val cleanDays = autoDeleteDays?.coerceIn(0, 30)
        val cleanProfile = profile?.trim()?.lowercase()?.takeIf { it in setOf("original", "1080p", "720p") }
        _current.value = _current.value.copy(
            smartDownloadsEnabled = enabled ?: _current.value.smartDownloadsEnabled,
            smartDownloadsKeepCount = cleanKeep ?: _current.value.smartDownloadsKeepCount,
            smartDownloadsAutoDeleteDays = cleanDays ?: _current.value.smartDownloadsAutoDeleteDays,
            watchDownloadProfile = cleanProfile ?: _current.value.watchDownloadProfile,
        )
        dataStore.edit { prefs ->
            if (enabled != null) prefs[Keys.SMART_DOWNLOADS_ENABLED] = enabled
            if (cleanKeep != null) prefs[Keys.SMART_DOWNLOADS_KEEP_COUNT] = cleanKeep
            if (cleanDays != null) prefs[Keys.SMART_DOWNLOADS_AUTO_DELETE_DAYS] = cleanDays
            if (cleanProfile != null) prefs[Keys.WATCH_DOWNLOAD_PROFILE] = cleanProfile
        }
    }

    suspend fun setChatStashedDraftsJson(rawJson: String) {
        val clean = rawJson.trim()
        _current.value = _current.value.copy(chatStashedDraftsJson = clean)
        dataStore.edit { prefs ->
            if (clean.isEmpty()) prefs.remove(Keys.CHAT_STASHED_DRAFTS) else prefs[Keys.CHAT_STASHED_DRAFTS] = clean
        }
    }

    suspend fun setChatBusySendMode(mode: ChatBusySendMode) {
        _current.value = _current.value.copy(chatBusySendMode = mode)
        dataStore.edit { prefs ->
            prefs[Keys.CHAT_BUSY_SEND_MODE] = mode.storageValue
        }
    }

    suspend fun setWatchSearchHistoryJson(rawJson: String) {
        val clean = rawJson.trim()
        _current.value = _current.value.copy(watchSearchHistoryJson = clean)
        dataStore.edit { prefs ->
            if (clean.isEmpty()) prefs.remove(Keys.WATCH_SEARCH_HISTORY) else prefs[Keys.WATCH_SEARCH_HISTORY] = clean
        }
    }

    suspend fun setCloudflareTransportConfig(
        rawUrl: String,
        rawCfClientId: String,
        rawCfClientSecret: String,
    ) {
        val cleanUrl = normalizeApiUrl(rawUrl)
        val cleanCfId = rawCfClientId.trim()
        val cleanCfSecret = rawCfClientSecret.trim()
        _current.value = _current.value.copy(
            apiUrl = cleanUrl,
            cfAccessClientId = cleanCfId,
            cfAccessClientSecret = cleanCfSecret,
        )
        dataStore.edit { prefs ->
            prefs[Keys.API_URL] = cleanUrl
            if (cleanCfId.isEmpty()) prefs.remove(Keys.CF_ACCESS_CLIENT_ID) else prefs[Keys.CF_ACCESS_CLIENT_ID] = cleanCfId
            if (cleanCfSecret.isEmpty()) prefs.remove(Keys.CF_ACCESS_CLIENT_SECRET) else prefs[Keys.CF_ACCESS_CLIENT_SECRET] = cleanCfSecret
        }
    }

    suspend fun setUserSession(
        token: String,
        role: String,
        username: String,
        displayName: String,
        jobProfile: String,
        jellyfinUser: String,
        capabilitiesJson: String,
    ) {
        val cleanToken = token.trim()
        val cleanRole = role.trim()
        val cleanUsername = username.trim()
        val cleanDisplayName = displayName.trim()
        val cleanJobProfile = jobProfile.trim()
        val cleanJfUser = jellyfinUser.trim()
        val cleanCaps = capabilitiesJson.trim()
        _current.value = _current.value.copy(
            userToken = cleanToken,
            userRole = cleanRole,
            username = cleanUsername,
            displayName = cleanDisplayName,
            jobProfile = cleanJobProfile,
            jellyfinUser = cleanJfUser,
            capabilitiesJson = cleanCaps,
            chatStashedDraftsJson = "",
        )
        dataStore.edit { prefs ->
            // Stashed chat drafts belong to whoever was signed in before.
            prefs.remove(Keys.CHAT_STASHED_DRAFTS)
            if (cleanToken.isEmpty()) prefs.remove(Keys.USER_TOKEN) else prefs[Keys.USER_TOKEN] = cleanToken
            if (cleanRole.isEmpty()) prefs.remove(Keys.USER_ROLE) else prefs[Keys.USER_ROLE] = cleanRole
            if (cleanUsername.isEmpty()) prefs.remove(Keys.USERNAME) else prefs[Keys.USERNAME] = cleanUsername
            if (cleanDisplayName.isEmpty()) prefs.remove(Keys.DISPLAY_NAME) else prefs[Keys.DISPLAY_NAME] = cleanDisplayName
            if (cleanJobProfile.isEmpty()) prefs.remove(Keys.JOB_PROFILE) else prefs[Keys.JOB_PROFILE] = cleanJobProfile
            if (cleanJfUser.isEmpty()) prefs.remove(Keys.JELLYFIN_USER) else prefs[Keys.JELLYFIN_USER] = cleanJfUser
            if (cleanCaps.isEmpty()) prefs.remove(Keys.CAPABILITIES_JSON) else prefs[Keys.CAPABILITIES_JSON] = cleanCaps
        }
    }

    suspend fun updateUserIdentity(
        role: String,
        username: String,
        displayName: String,
        jobProfile: String,
        jellyfinUser: String,
        capabilitiesJson: String,
    ) {
        val cleanRole = role.trim()
        val cleanUsername = username.trim()
        val cleanDisplayName = displayName.trim()
        val cleanJobProfile = jobProfile.trim()
        val cleanJfUser = jellyfinUser.trim()
        val cleanCaps = capabilitiesJson.trim()
        _current.value = _current.value.copy(
            userRole = cleanRole,
            username = cleanUsername,
            displayName = cleanDisplayName,
            jobProfile = cleanJobProfile,
            jellyfinUser = cleanJfUser,
            capabilitiesJson = cleanCaps,
        )
        dataStore.edit { prefs ->
            if (cleanRole.isEmpty()) prefs.remove(Keys.USER_ROLE) else prefs[Keys.USER_ROLE] = cleanRole
            if (cleanUsername.isEmpty()) prefs.remove(Keys.USERNAME) else prefs[Keys.USERNAME] = cleanUsername
            if (cleanDisplayName.isEmpty()) prefs.remove(Keys.DISPLAY_NAME) else prefs[Keys.DISPLAY_NAME] = cleanDisplayName
            if (cleanJobProfile.isEmpty()) prefs.remove(Keys.JOB_PROFILE) else prefs[Keys.JOB_PROFILE] = cleanJobProfile
            if (cleanJfUser.isEmpty()) prefs.remove(Keys.JELLYFIN_USER) else prefs[Keys.JELLYFIN_USER] = cleanJfUser
            if (cleanCaps.isEmpty()) prefs.remove(Keys.CAPABILITIES_JSON) else prefs[Keys.CAPABILITIES_JSON] = cleanCaps
        }
    }

    suspend fun clearUserSession() {
        _current.value = _current.value.copy(
            userToken = "",
            userRole = "",
            username = "",
            displayName = "",
            jobProfile = "",
            jellyfinUser = "",
            capabilitiesJson = "",
            chatStashedDraftsJson = "",
        )
        dataStore.edit { prefs ->
            prefs.remove(Keys.CHAT_STASHED_DRAFTS)
            prefs.remove(Keys.USER_TOKEN)
            prefs.remove(Keys.USER_ROLE)
            prefs.remove(Keys.USERNAME)
            prefs.remove(Keys.DISPLAY_NAME)
            prefs.remove(Keys.JOB_PROFILE)
            prefs.remove(Keys.JELLYFIN_USER)
            prefs.remove(Keys.CAPABILITIES_JSON)
        }
    }

    suspend fun setSmsSyncEnabled(enabled: Boolean) {
        val nextOtpUntil = if (enabled) _current.value.smsTempOtpUntilMs else 0L
        _current.value = _current.value.copy(
            smsSyncEnabled = enabled,
            smsTempOtpUntilMs = nextOtpUntil,
        )
        dataStore.edit { prefs ->
            prefs[Keys.SMS_SYNC_ENABLED] = enabled
            if (!enabled) {
                prefs[Keys.SMS_TEMP_OTP_UNTIL_MS] = 0L
            }
        }
    }

    suspend fun setSmsTempOtpUntilMs(untilMs: Long) {
        val clean = untilMs.coerceAtLeast(0L)
        _current.value = _current.value.copy(smsTempOtpUntilMs = clean)
        dataStore.edit { prefs ->
            prefs[Keys.SMS_TEMP_OTP_UNTIL_MS] = clean
        }
    }

    suspend fun recordSmsSyncResult(syncedAtMs: Long, count: Int) {
        val cleanTs = syncedAtMs.coerceAtLeast(0L)
        val cleanCount = count.coerceAtLeast(0)
        _current.value = _current.value.copy(
            smsLastSyncMs = cleanTs,
            smsLastSyncedCount = cleanCount,
        )
        dataStore.edit { prefs ->
            prefs[Keys.SMS_LAST_SYNC_MS] = cleanTs
            prefs[Keys.SMS_LAST_SYNCED_COUNT] = cleanCount
        }
    }

    private fun Preferences.toSnapshot(): AppPrefsSnapshot = AppPrefsSnapshot(
        serverUrl = normalizeServerUrl(this[Keys.SERVER_URL] ?: DEFAULT_SERVER_URL),
        apiUrl = normalizeApiUrl(this[Keys.API_URL] ?: DEFAULT_API_URL),
        apiToken = (this[Keys.API_TOKEN] ?: "").trim(),
        cfAccessClientId = (this[Keys.CF_ACCESS_CLIENT_ID] ?: "").trim(),
        cfAccessClientSecret = (this[Keys.CF_ACCESS_CLIENT_SECRET] ?: "").trim(),
        chatUrl = normalizeChatUrl(this[Keys.CHAT_URL] ?: ""),
        chatToken = (this[Keys.CHAT_TOKEN] ?: "").trim(),
        themeMode = ThemeMode.fromStorage(this[Keys.THEME_MODE]),
        notificationsEnabled = this[Keys.NOTIFICATIONS_ENABLED] ?: true,
        rootNotificationsEnabled = this[Keys.ROOT_NOTIFICATIONS] ?: true,
        chatNotificationsEnabled = this[Keys.CHAT_NOTIFICATIONS] ?: true,
        downloadNotificationsEnabled = this[Keys.DOWNLOAD_NOTIFICATIONS] ?: true,
        usageAlertsNotificationsEnabled = this[Keys.USAGE_ALERTS_NOTIFICATIONS] ?: true,
        lastSelectedCam = this[Keys.LAST_SELECTED_CAM]?.takeIf { it.isNotBlank() } ?: DEFAULT_CAM,
        lastTvDeviceName = this[Keys.LAST_TV_DEVICE_NAME]?.takeIf { it.isNotBlank() },
        syncPlayDeviceId = this[Keys.SYNCPLAY_DEVICE_ID]?.takeIf { it.isNotBlank() },
        deviceFingerprint = this[Keys.DEVICE_FINGERPRINT],
        pushToken = this[Keys.PUSH_TOKEN],
        pushError = this[Keys.PUSH_ERROR],
        liveDismissedIds = this[Keys.LIVE_DISMISSED_IDS] ?: emptySet(),
        keyringCiphertext = this[Keys.KEYRING_CIPHERTEXT],
        keyringIv = this[Keys.KEYRING_IV],
        subtitleFontSize = this[Keys.SUBTITLE_FONT_SIZE]?.takeIf { it in setOf("small", "medium", "large", "xl") } ?: "medium",
        subtitleBgOpacity = (this[Keys.SUBTITLE_BG_OPACITY] ?: 170).coerceIn(0, 255),
        watchDownloadProfile = this[Keys.WATCH_DOWNLOAD_PROFILE]?.takeIf { it in setOf("original", "1080p", "720p") } ?: "1080p",
        smartDownloadsEnabled = this[Keys.SMART_DOWNLOADS_ENABLED] ?: false,
        smartDownloadsKeepCount = (this[Keys.SMART_DOWNLOADS_KEEP_COUNT] ?: 2).coerceIn(1, 5),
        smartDownloadsAutoDeleteDays = (this[Keys.SMART_DOWNLOADS_AUTO_DELETE_DAYS] ?: 3).coerceIn(0, 30),
        chatStashedDraftsJson = this[Keys.CHAT_STASHED_DRAFTS] ?: "",
        chatBusySendMode = ChatBusySendMode.fromStorage(this[Keys.CHAT_BUSY_SEND_MODE]),
        watchSearchHistoryJson = this[Keys.WATCH_SEARCH_HISTORY] ?: "",
        userToken = (this[Keys.USER_TOKEN] ?: "").trim(),
        userRole = (this[Keys.USER_ROLE] ?: "").trim(),
        username = (this[Keys.USERNAME] ?: "").trim(),
        displayName = (this[Keys.DISPLAY_NAME] ?: "").trim(),
        jobProfile = (this[Keys.JOB_PROFILE] ?: "").trim(),
        jellyfinUser = (this[Keys.JELLYFIN_USER] ?: "").trim(),
        capabilitiesJson = (this[Keys.CAPABILITIES_JSON] ?: "").trim(),
        smsSyncEnabled = this[Keys.SMS_SYNC_ENABLED] ?: false,
        smsTempOtpUntilMs = (this[Keys.SMS_TEMP_OTP_UNTIL_MS] ?: 0L).coerceAtLeast(0L),
        smsLastSyncMs = (this[Keys.SMS_LAST_SYNC_MS] ?: 0L).coerceAtLeast(0L),
        smsLastSyncedCount = (this[Keys.SMS_LAST_SYNCED_COUNT] ?: 0).coerceAtLeast(0),
    )

    companion object {
        const val DEFAULT_SERVER_URL = "https://ayushlive-hp-pavilion.tail65e4a4.ts.net"
        const val DEFAULT_API_URL = "https://api.neekhar.dev"
        const val DEFAULT_CAM = "cat"

        private val PC_API_SUFFIX_REGEX = Regex("/pc/api(?:/.*)?$", RegexOption.IGNORE_CASE)
        private val CHAT_SUFFIX_REGEX = Regex("/pc/api/chat.*$", RegexOption.IGNORE_CASE)

        fun normalizeServerUrl(raw: String): String {
            val cleaned = raw.trim().trimEnd('/')
            return cleaned.ifEmpty { DEFAULT_SERVER_URL }
        }

        /**
         * Strips trailing slashes and any pasted `/pc/api...` suffix so the stored public API URL is
         * always the bare origin (defaulting to [DEFAULT_API_URL]).
         */
        fun normalizeApiUrl(raw: String): String {
            val trimmed = raw.trim().trimEnd('/')
            if (trimmed.isEmpty()) return DEFAULT_API_URL
            return PC_API_SUFFIX_REGEX.replace(trimmed, "").trimEnd('/').ifEmpty { DEFAULT_API_URL }
        }

        /**
         * Strips trailing slashes and any pasted `/pc/api/chat...` suffix so legacy stored values
         * remain bare origins.
         */
        fun normalizeChatUrl(raw: String): String {
            val trimmed = raw.trim().trimEnd('/')
            if (trimmed.isEmpty()) return ""
            return CHAT_SUFFIX_REGEX.replace(trimmed, "").trimEnd('/')
        }
    }
}
