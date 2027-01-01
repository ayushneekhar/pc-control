package com.neekhar.pccontrol.feature.auth

import com.neekhar.pccontrol.core.network.ApiResult
import com.neekhar.pccontrol.core.network.PcApiClient
import com.neekhar.pccontrol.core.platform.PlatformPrefs
import com.neekhar.pccontrol.core.storage.AppPrefs
import com.neekhar.pccontrol.core.storage.AppPrefsSnapshot
import com.neekhar.pccontrol.core.storage.LocalCache
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import java.net.URLEncoder

/**
 * Application-scoped authentication & RBAC session controller.
 *
 * Keeps [session] hydrated immediately from [AppPrefs] (preventing any admin UI flash for
 * restricted `member` users and preserving offline access for Watch downloads), then verifies
 * live identity and capabilities against `/pc/api/whoami`.
 */
class AuthSessionManager(
    private val api: PcApiClient,
    private val prefs: AppPrefs,
    private val cache: LocalCache,
    private val appScope: CoroutineScope,
    private val unauthorizedConfirmDelayMs: Long = UNAUTHORIZED_CONFIRM_DELAY_MS,
) {
    private val _session = MutableStateFlow(hydrateFromSnapshot(prefs.current.value))
    val session: StateFlow<AuthSessionState> = _session.asStateFlow()

    fun start() {
        appScope.launch(Dispatchers.IO) {
            val snap = prefs.awaitLoaded()
            val hydrated = hydrateFromSnapshot(snap)
            if (_session.value.status == AuthStatus.CHECKING) {
                _session.value = hydrated
            }
            refreshSession()
        }
    }

    /**
     * Verifies the active session against `GET /pc/api/whoami` and updates persisted identity
     * and capabilities. Safe to call on startup, foreground resume, or after transport changes.
     */
    suspend fun refreshSession(): AuthSessionState {
        val snap = prefs.awaitLoaded()
        val hydrated = hydrateFromSnapshot(snap)
        if (_session.value.status == AuthStatus.CHECKING && hydrated.status == AuthStatus.AUTHENTICATED) {
            _session.value = hydrated
        }

        val res = fetchWhoAmI()
        return when (res) {
            is ApiResult.Success -> applyWhoAmISuccess(snap, res.data)
            is ApiResult.Error -> handleWhoAmIError(snap, hydrated, res)
        }
    }

    private suspend fun fetchWhoAmI(): ApiResult<AuthWhoAmIResponse> =
        api.getJson(
            pathOrUrl = "/pc/api/whoami",
            timeoutMs = 8_000L,
            firstTailscaleTimeoutMs = 2_000L,
        )

    private suspend fun applyWhoAmISuccess(
        snap: AppPrefsSnapshot,
        whoAmI: AuthWhoAmIResponse,
    ): AuthSessionState {
        val state = stateFromWhoAmI(whoAmI)
        if (snap.userToken.isNotBlank() || state.isMember) {
            val capsJson = runCatching {
                api.json.encodeToString(state.capabilities)
            }.getOrDefault("")
            prefs.updateUserIdentity(
                role = state.role,
                username = state.username,
                displayName = state.displayName,
                jobProfile = state.jobProfile,
                jellyfinUser = state.jellyfinUser,
                capabilitiesJson = capsJson,
            )
        }
        _session.value = state
        return state
    }

    private suspend fun handleWhoAmIError(
        snap: AppPrefsSnapshot,
        hydrated: AuthSessionState,
        res: ApiResult.Error,
    ): AuthSessionState {
        if (snap.userToken.isNotBlank()) {
            // Never clear a saved user session on 403, network/proxy errors, or non-pc-api 401s.
            if (!isGenuineSessionInvalidation(res, api.json)) {
                _session.value = hydrated
                return hydrated
            }
            // Genuine pc-api 401: confirm with a one-time retry so a single transient blip
            // can never destructively wipe the user's saved session token.
            if (unauthorizedConfirmDelayMs > 0L) {
                delay(unauthorizedConfirmDelayMs)
            }
            val latestSnap = prefs.current.value
            if (latestSnap.userToken != snap.userToken) {
                return _session.value
            }
            return when (val confirmRes = fetchWhoAmI()) {
                is ApiResult.Success -> applyWhoAmISuccess(latestSnap, confirmRes.data)
                is ApiResult.Error -> {
                    if (isGenuineSessionInvalidation(confirmRes, api.json) &&
                        prefs.current.value.userToken == snap.userToken
                    ) {
                        prefs.clearUserSession()
                        withContext(Dispatchers.IO) { cache.clear() }
                        val unauth = AuthSessionState(
                            status = AuthStatus.UNAUTHENTICATED,
                            notice = "Your session expired or was signed out. Please sign in again.",
                        )
                        _session.value = unauth
                        unauth
                    } else {
                        _session.value = hydrated
                        hydrated
                    }
                }
            }
        }

        return when {
            res.statusCode == 401 || res.statusCode == 403 -> {
                if (snap.apiToken.isBlank()) {
                    val unauth = AuthSessionState(status = AuthStatus.UNAUTHENTICATED)
                    _session.value = unauth
                    unauth
                } else {
                    // Legacy admin token rejected (or CF Access rejected): let user re-auth or open Connection Settings
                    val unauth = AuthSessionState(
                        status = AuthStatus.UNAUTHENTICATED,
                        notice = res.message.ifBlank { "Authentication required" },
                    )
                    _session.value = unauth
                    unauth
                }
            }
            // Network / offline error: keep hydrated authenticated state if we have stored credentials
            hydrated.status == AuthStatus.AUTHENTICATED -> {
                _session.value = hydrated
                hydrated
            }
            else -> {
                // Fresh install with no saved credentials and Tailscale unreachable -> show Sign In / Invite
                val unauth = AuthSessionState(status = AuthStatus.UNAUTHENTICATED)
                _session.value = unauth
                unauth
            }
        }
    }

    /**
     * Validates an invite bundle or code via `GET /pc/api/auth/invite/info`.
     * If the bundle includes Cloudflare Access transport settings (`api_url`, `cf_access_client_id`,
     * `cf_access_client_secret`), saves them (without touching any admin `apiToken`).
     */
    suspend fun inspectInvite(parsed: ParsedInviteInput): ApiResult<InviteInfoResponse> {
        val snap = prefs.awaitLoaded()
        val effectiveApiUrl = parsed.apiUrl?.let { AppPrefs.normalizeApiUrl(it) }
            ?: snap.apiUrl.takeIf { it.isNotBlank() }
            ?: AppPrefs.DEFAULT_API_URL
        val effectiveCfId = parsed.cfAccessClientId ?: snap.cfAccessClientId
        val effectiveCfSecret = parsed.cfAccessClientSecret ?: snap.cfAccessClientSecret

        if (!parsed.apiUrl.isNullOrBlank() ||
            !parsed.cfAccessClientId.isNullOrBlank() ||
            !parsed.cfAccessClientSecret.isNullOrBlank()
        ) {
            prefs.setCloudflareTransportConfig(
                rawUrl = effectiveApiUrl,
                rawCfClientId = effectiveCfId,
                rawCfClientSecret = effectiveCfSecret,
            )
        }

        val encodedCode = URLEncoder.encode(parsed.code, "UTF-8")
        val path = "/pc/api/auth/invite/info?code=$encodedCode"
        return executePreAuthGet(
            path = path,
            apiUrl = effectiveApiUrl,
            cfId = effectiveCfId,
            cfSecret = effectiveCfSecret,
            tailscaleUrl = snap.serverUrl,
        )
    }

    /**
     * Redeems a single-use invite code, sets the user's password, saves the minted `pcc_u_...`
     * session token and capabilities, clears any stale cache, and switches the app into that user's scope.
     */
    suspend fun redeemInvite(
        parsed: ParsedInviteInput,
        password: String,
    ): ApiResult<AuthSessionState> {
        val snap = prefs.awaitLoaded()
        val effectiveApiUrl = parsed.apiUrl?.let { AppPrefs.normalizeApiUrl(it) }
            ?: snap.apiUrl.takeIf { it.isNotBlank() }
            ?: AppPrefs.DEFAULT_API_URL
        val effectiveCfId = parsed.cfAccessClientId ?: snap.cfAccessClientId
        val effectiveCfSecret = parsed.cfAccessClientSecret ?: snap.cfAccessClientSecret

        if (!parsed.apiUrl.isNullOrBlank() ||
            !parsed.cfAccessClientId.isNullOrBlank() ||
            !parsed.cfAccessClientSecret.isNullOrBlank()
        ) {
            prefs.setCloudflareTransportConfig(
                rawUrl = effectiveApiUrl,
                rawCfClientId = effectiveCfId,
                rawCfClientSecret = effectiveCfSecret,
            )
        }

        val req = InviteRedeemRequest(
            code = parsed.code,
            password = password,
            deviceLabel = PlatformPrefs.deviceName().ifBlank { "Android" },
        )
        val res: ApiResult<AuthLoginResponse> = executePreAuthPost(
            path = "/pc/api/auth/invite/redeem",
            body = req,
            apiUrl = effectiveApiUrl,
            cfId = effectiveCfId,
            cfSecret = effectiveCfSecret,
            tailscaleUrl = snap.serverUrl,
        )
        return handleLoginResponse(res)
    }

    /**
     * Authenticates with username + password via `POST /pc/api/auth/login`.
     */
    suspend fun login(
        username: String,
        password: String,
    ): ApiResult<AuthSessionState> {
        val snap = prefs.awaitLoaded()
        val effectiveApiUrl = snap.apiUrl.takeIf { it.isNotBlank() } ?: AppPrefs.DEFAULT_API_URL
        val req = AuthLoginRequest(
            username = username.trim(),
            password = password,
            deviceLabel = PlatformPrefs.deviceName().ifBlank { "Android" },
        )
        val res: ApiResult<AuthLoginResponse> = executePreAuthPost(
            path = "/pc/api/auth/login",
            body = req,
            apiUrl = effectiveApiUrl,
            cfId = snap.cfAccessClientId,
            cfSecret = snap.cfAccessClientSecret,
            tailscaleUrl = snap.serverUrl,
        )
        return handleLoginResponse(res)
    }

    /**
     * Revokes the current user session on the server (best-effort), clears local session token
     * and cached data, and transitions to [AuthStatus.UNAUTHENTICATED].
     */
    suspend fun logout() {
        runCatching {
            api.postJson<AuthOkResponse>(
                pathOrUrl = "/pc/api/auth/logout",
                bodyJson = "{}",
                timeoutMs = 5_000L,
            )
        }
        prefs.clearUserSession()
        withContext(Dispatchers.IO) { cache.clear() }
        api.evictIdleConnections()
        api.reprobeTransport()
        _session.value = AuthSessionState(status = AuthStatus.UNAUTHENTICATED)
    }

    suspend fun changePassword(
        currentPassword: String?,
        newPassword: String,
        revokeOtherSessions: Boolean = false,
    ): ApiResult<Unit> {
        return when (
            val res = api.postJson<ChangePasswordRequest, AuthOkResponse>(
                pathOrUrl = "/pc/api/auth/change-password",
                body = ChangePasswordRequest(
                    currentPassword = currentPassword?.takeIf { it.isNotEmpty() },
                    newPassword = newPassword,
                    revokeOtherSessions = revokeOtherSessions,
                ),
            )
        ) {
            is ApiResult.Success -> ApiResult.Success(Unit, res.statusCode)
            is ApiResult.Error -> res
        }
    }

    // ---- Admin user & invite management ----

    suspend fun listManagedUsers(): ApiResult<List<ManagedUserInfo>> =
        when (val res = api.getJson<ManagedUsersResponse>("/pc/api/auth/users")) {
            is ApiResult.Success -> ApiResult.Success(res.data.users, res.statusCode)
            is ApiResult.Error -> res
        }

    suspend fun createInvite(
        username: String,
        ttlHours: Int = 48,
    ): ApiResult<CreateInviteResponse> =
        api.postJson(
            pathOrUrl = "/pc/api/auth/invites",
            body = CreateInviteRequest(username = username, ttlHours = ttlHours),
        )

    suspend fun revokeUserSessions(username: String): ApiResult<RevokeSessionsResponse> {
        val encoded = URLEncoder.encode(username.trim().lowercase(), "UTF-8")
        return api.postJson(
            pathOrUrl = "/pc/api/auth/users/$encoded/revoke-sessions",
            bodyJson = "{}",
        )
    }

    suspend fun setUserEnabled(username: String, enabled: Boolean): ApiResult<SetUserEnabledResponse> {
        val encoded = URLEncoder.encode(username.trim().lowercase(), "UTF-8")
        return api.postJson(
            pathOrUrl = "/pc/api/auth/users/$encoded/enabled",
            body = SetUserEnabledRequest(enabled = enabled),
        )
    }

    suspend fun revokeInvite(inviteId: String): ApiResult<Unit> {
        val encoded = URLEncoder.encode(inviteId.trim(), "UTF-8")
        return when (val res = api.deleteJson<AuthOkResponse>("/pc/api/auth/invites/$encoded")) {
            is ApiResult.Success -> ApiResult.Success(Unit, res.statusCode)
            is ApiResult.Error -> res
        }
    }

    fun clearNotice() {
        _session.value = _session.value.copy(notice = null)
    }

    // ---- Internals ----

    private suspend fun handleLoginResponse(res: ApiResult<AuthLoginResponse>): ApiResult<AuthSessionState> {
        return when (res) {
            is ApiResult.Error -> res
            is ApiResult.Success -> {
                val data = res.data
                val token = data.token.trim()
                val user = data.user
                if (!data.ok || token.isEmpty() || user == null) {
                    return ApiResult.Error(
                        statusCode = res.statusCode,
                        message = data.error?.ifBlank { null } ?: "Authentication failed",
                    )
                }
                val role = user.role.trim().lowercase().ifEmpty { "member" }
                val caps = data.capabilities ?: AuthCapabilities.defaultForRole(role)
                val capsJson = runCatching { api.json.encodeToString(caps) }.getOrDefault("")
                prefs.setUserSession(
                    token = token,
                    role = role,
                    username = user.username,
                    displayName = user.displayName.ifBlank { user.username },
                    jobProfile = user.jobProfile.ifBlank { user.username },
                    jellyfinUser = user.jellyfinUser.ifBlank { user.username },
                    capabilitiesJson = capsJson,
                )
                withContext(Dispatchers.IO) { cache.clear() }
                api.evictIdleConnections()
                api.reprobeTransport()
                val next = AuthSessionState(
                    status = AuthStatus.AUTHENTICATED,
                    userId = user.userId.ifBlank { user.username },
                    username = user.username,
                    displayName = user.displayName.ifBlank { user.username },
                    role = role,
                    jobProfile = user.jobProfile.ifBlank { user.username },
                    jellyfinUser = user.jellyfinUser.ifBlank { user.username },
                    authMode = "user_session",
                    capabilities = caps,
                    notice = null,
                )
                _session.value = next
                ApiResult.Success(next, res.statusCode)
            }
        }
    }

    private suspend inline fun <reified T> executePreAuthGet(
        path: String,
        apiUrl: String,
        cfId: String,
        cfSecret: String,
        tailscaleUrl: String,
    ): ApiResult<T> {
        val cfHeaders = buildCfHeaders(cfId, cfSecret)
        val cleanApi = apiUrl.trim().trimEnd('/')
        if (cleanApi.isNotEmpty()) {
            val primary = api.getJson<T>(
                pathOrUrl = "$cleanApi$path",
                headers = cfHeaders,
                timeoutMs = 12_000L,
            )
            if (primary is ApiResult.Success) return primary
            val err = primary as ApiResult.Error
            val canFallback = tailscaleUrl.isNotBlank() &&
                !PcApiClient.isSameOrigin("$cleanApi$path", tailscaleUrl) &&
                (err.statusCode == 0 || (cfHeaders.isEmpty() && (err.statusCode == 403 || err.statusCode == 302)))
            if (!canFallback) return primary
        }
        val cleanTs = tailscaleUrl.trim().trimEnd('/')
        if (cleanTs.isNotEmpty()) {
            return api.getJson(
                pathOrUrl = "$cleanTs$path",
                timeoutMs = 10_000L,
            )
        }
        return ApiResult.Error(statusCode = 0, message = "No server URL configured")
    }

    private suspend inline fun <reified Req, reified Res> executePreAuthPost(
        path: String,
        body: Req,
        apiUrl: String,
        cfId: String,
        cfSecret: String,
        tailscaleUrl: String,
    ): ApiResult<Res> {
        val cfHeaders = buildCfHeaders(cfId, cfSecret)
        val cleanApi = apiUrl.trim().trimEnd('/')
        if (cleanApi.isNotEmpty()) {
            val primary = api.postJson<Req, Res>(
                pathOrUrl = "$cleanApi$path",
                body = body,
                headers = cfHeaders,
                timeoutMs = 15_000L,
            )
            if (primary is ApiResult.Success) return primary
            val err = primary as ApiResult.Error
            val canFallback = tailscaleUrl.isNotBlank() &&
                !PcApiClient.isSameOrigin("$cleanApi$path", tailscaleUrl) &&
                (err.statusCode == 0 || (cfHeaders.isEmpty() && (err.statusCode == 403 || err.statusCode == 302)))
            if (!canFallback) return primary
        }
        val cleanTs = tailscaleUrl.trim().trimEnd('/')
        if (cleanTs.isNotEmpty()) {
            return api.postJson(
                pathOrUrl = "$cleanTs$path",
                body = body,
                timeoutMs = 12_000L,
            )
        }
        return ApiResult.Error(statusCode = 0, message = "No server URL configured")
    }

    private fun buildCfHeaders(cfId: String, cfSecret: String): Map<String, String> = buildMap {
        if (cfId.isNotBlank()) put("CF-Access-Client-Id", cfId.trim())
        if (cfSecret.isNotBlank()) put("CF-Access-Client-Secret", cfSecret.trim())
    }

    private fun hydrateFromSnapshot(snap: AppPrefsSnapshot): AuthSessionState {
        if (snap.userToken.isNotBlank()) {
            val role = snap.userRole.trim().lowercase().ifEmpty { "member" }
            val caps = decodeCapabilities(snap.capabilitiesJson, role)
            val uname = snap.username.ifBlank { if (role == "admin") "ayush" else "amrita" }
            val display = snap.displayName.ifBlank { uname.replaceFirstChar { it.uppercase() } }
            val profile = snap.jobProfile.ifBlank { uname }
            val jfUser = snap.jellyfinUser.ifBlank { uname }
            return AuthSessionState(
                status = AuthStatus.AUTHENTICATED,
                userId = uname,
                username = uname,
                displayName = display,
                role = role,
                jobProfile = profile,
                jellyfinUser = jfUser,
                authMode = "user_session",
                capabilities = caps,
            )
        }
        if (snap.apiToken.isNotBlank()) {
            return AuthSessionState(
                status = AuthStatus.AUTHENTICATED,
                userId = "ayush",
                username = "ayush",
                displayName = "Ayush",
                role = "admin",
                jobProfile = "ayush",
                jellyfinUser = "ayush",
                authMode = "api_token",
                capabilities = AuthCapabilities.ADMIN_ALL,
            )
        }
        return AuthSessionState(status = AuthStatus.CHECKING)
    }

    private fun stateFromWhoAmI(who: AuthWhoAmIResponse): AuthSessionState {
        val role = who.role?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: "admin"
        val isAdmin = role == "admin"
        val username = who.username?.trim()?.takeIf { it.isNotEmpty() }
            ?: if (isAdmin) "ayush" else "member"
        val displayName = who.displayName?.trim()?.takeIf { it.isNotEmpty() }
            ?: who.name?.trim()?.takeIf { it.isNotEmpty() }
            ?: username.replaceFirstChar { it.uppercase() }
        val userId = who.userId?.trim()?.takeIf { it.isNotEmpty() } ?: username
        val jobProfile = who.jobProfile?.trim()?.takeIf { it.isNotEmpty() } ?: username
        val jellyfinUser = who.jellyfinUser?.trim()?.takeIf { it.isNotEmpty() } ?: username
        val caps = who.capabilities ?: AuthCapabilities.defaultForRole(role)
        return AuthSessionState(
            status = AuthStatus.AUTHENTICATED,
            userId = userId,
            username = username,
            displayName = displayName,
            role = role,
            jobProfile = jobProfile,
            jellyfinUser = jellyfinUser,
            authMode = who.auth?.trim().orEmpty(),
            capabilities = caps,
            notice = null,
        )
    }

    private fun decodeCapabilities(rawJson: String, role: String): AuthCapabilities {
        val trimmed = rawJson.trim()
        if (trimmed.isNotEmpty()) {
            runCatching {
                api.json.decodeFromString(AuthCapabilities.serializer(), trimmed)
            }.getOrNull()?.let { return it }
        }
        return AuthCapabilities.defaultForRole(role)
    }

    companion object {
        const val UNAUTHORIZED_CONFIRM_DELAY_MS = 600L

        private val SESSION_INVALIDATION_PHRASES = listOf(
            "invalid or expired session token",
            "session expired or invalid",
            "unauthorized",
        )

        /**
         * Returns true ONLY when [error] is a genuine `pc-api` HTTP 401 JSON response indicating
         * that the saved `pcc_u_...` session token is invalid, expired, or revoked.
         *
         * Rejects `403` (Cloudflare Access / WAF / Tailscale / proxy), non-JSON / HTML / empty
         * `401` bodies (captive portals, reverse proxies), and unrelated JSON errors.
         */
        internal fun isGenuineSessionInvalidation(
            error: ApiResult.Error,
            json: Json = PcApiClient.DefaultJson,
        ): Boolean {
            if (error.statusCode != 401) return false
            val raw = error.rawBody?.trim().orEmpty()
            if (raw.isEmpty() || !raw.startsWith("{")) return false
            val candidate = runCatching {
                val obj = json.parseToJsonElement(raw) as? JsonObject ?: return false
                val jsonError = runCatching { obj["error"]?.jsonPrimitive?.contentOrNull?.trim() }.getOrNull().orEmpty()
                val jsonMessage = runCatching { obj["message"]?.jsonPrimitive?.contentOrNull?.trim() }.getOrNull().orEmpty()
                jsonError.ifEmpty { jsonMessage }.lowercase()
            }.getOrDefault("")
            if (candidate.isEmpty()) return false
            return SESSION_INVALIDATION_PHRASES.any { phrase -> candidate.contains(phrase) }
        }
    }
}
