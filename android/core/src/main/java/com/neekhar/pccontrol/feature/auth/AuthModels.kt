package com.neekhar.pccontrol.feature.auth

import androidx.compose.runtime.Immutable
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.net.URI
import java.net.URLDecoder
import java.util.Base64

@Immutable
@Serializable
data class AuthCapabilities(
    val admin: Boolean = false,
    val jobs: Boolean = true,
    val jobsAllProfiles: Boolean = false,
    val watch: Boolean = true,
    val seerr: Boolean = true,
    val downloadsRead: Boolean = true,
    val downloadsWrite: Boolean = false,
    val tvRemote: Boolean = true,
    val chat: Boolean = false,
    val system: Boolean = false,
    val root: Boolean = false,
    val space: Boolean = false,
    val cams: Boolean = false,
    val agent: Boolean = false,
    val vpn: Boolean = false,
    val keyring: Boolean = false,
    val echo: Boolean = false,
    val scenes: Boolean = false,
    val notifications: Boolean = false,
    val usersManage: Boolean = false,
) {
    companion object {
        val ADMIN_ALL = AuthCapabilities(
            admin = true,
            jobs = true,
            jobsAllProfiles = true,
            watch = true,
            seerr = true,
            downloadsRead = true,
            downloadsWrite = true,
            tvRemote = true,
            chat = true,
            system = true,
            root = true,
            space = true,
            cams = true,
            agent = true,
            vpn = true,
            keyring = true,
            echo = true,
            scenes = true,
            notifications = true,
            usersManage = true,
        )

        val MEMBER_DEFAULT = AuthCapabilities(
            admin = false,
            jobs = true,
            jobsAllProfiles = false,
            watch = true,
            seerr = true,
            downloadsRead = true,
            downloadsWrite = false,
            tvRemote = true,
            chat = false,
            system = false,
            root = false,
            space = false,
            cams = false,
            agent = false,
            vpn = false,
            keyring = false,
            echo = false,
            scenes = false,
            notifications = false,
            usersManage = false,
        )

        fun defaultForRole(role: String): AuthCapabilities =
            if (role.equals("admin", ignoreCase = true)) ADMIN_ALL else MEMBER_DEFAULT
    }
}

@Serializable
data class AuthUserSummary(
    @SerialName("user_id") val userId: String = "",
    val username: String = "",
    @SerialName("display_name") val displayName: String = "",
    val role: String = "member",
    @SerialName("job_profile") val jobProfile: String = "",
    @SerialName("jellyfin_user") val jellyfinUser: String = "",
)

@Serializable
data class AuthWhoAmIResponse(
    val login: String? = null,
    val name: String? = null,
    val auth: String? = null,
    val proxied: Boolean = false,
    @SerialName("user_id") val userId: String? = null,
    val username: String? = null,
    @SerialName("display_name") val displayName: String? = null,
    val role: String? = null,
    @SerialName("job_profile") val jobProfile: String? = null,
    @SerialName("jellyfin_user") val jellyfinUser: String? = null,
    val capabilities: AuthCapabilities? = null,
)

@Serializable
data class AuthLoginRequest(
    val username: String,
    val password: String,
    @SerialName("device_label") val deviceLabel: String = "",
)

@Serializable
data class AuthLoginResponse(
    val ok: Boolean = false,
    val token: String = "",
    @SerialName("session_id") val sessionId: String? = null,
    @SerialName("expires_at") val expiresAt: Long? = null,
    val user: AuthUserSummary? = null,
    val capabilities: AuthCapabilities? = null,
    val error: String? = null,
)

@Serializable
data class InviteInfoResponse(
    val valid: Boolean = false,
    val username: String? = null,
    @SerialName("display_name") val displayName: String? = null,
    @SerialName("expires_at") val expiresAt: Long? = null,
    val reason: String? = null,
    val error: String? = null,
)

@Serializable
data class InviteRedeemRequest(
    val code: String,
    val password: String,
    @SerialName("device_label") val deviceLabel: String = "",
)

@Serializable
data class ChangePasswordRequest(
    @SerialName("current_password") val currentPassword: String? = null,
    @SerialName("new_password") val newPassword: String,
    @SerialName("revoke_other_sessions") val revokeOtherSessions: Boolean = false,
)

@Serializable
data class AuthOkResponse(
    val ok: Boolean = false,
    val revoked: Boolean? = null,
    val error: String? = null,
)

@Serializable
data class AndroidInviteBundle(
    val v: Int = 1,
    @SerialName("api_url") val apiUrl: String = "",
    @SerialName("cf_access_client_id") val cfAccessClientId: String = "",
    @SerialName("cf_access_client_secret") val cfAccessClientSecret: String = "",
    val code: String = "",
    val username: String = "",
)

@Immutable
@Serializable
data class ManagedUserSessionInfo(
    @SerialName("session_id") val sessionId: String = "",
    @SerialName("device_label") val deviceLabel: String = "",
    @SerialName("created_at") val createdAt: Long? = null,
    @SerialName("last_seen_at") val lastSeenAt: Long? = null,
    @SerialName("expires_at") val expiresAt: Long? = null,
)

@Immutable
@Serializable
data class ManagedPendingInviteInfo(
    @SerialName("invite_id") val inviteId: String = "",
    @SerialName("created_at") val createdAt: Long? = null,
    @SerialName("expires_at") val expiresAt: Long? = null,
)

@Immutable
@Serializable
data class ManagedUserInfo(
    @SerialName("user_id") val userId: String = "",
    val username: String = "",
    @SerialName("display_name") val displayName: String = "",
    val role: String = "member",
    @SerialName("job_profile") val jobProfile: String = "",
    @SerialName("jellyfin_user") val jellyfinUser: String = "",
    val enabled: Boolean = true,
    @SerialName("has_password") val hasPassword: Boolean = false,
    @SerialName("active_sessions") val activeSessions: Int = 0,
    @SerialName("active_invites") val activeInvites: Int = 0,
    @SerialName("last_seen_at") val lastSeenAt: Long? = null,
    val sessions: List<ManagedUserSessionInfo> = emptyList(),
    @SerialName("pending_invites") val pendingInvites: List<ManagedPendingInviteInfo> = emptyList(),
)

@Serializable
data class ManagedUsersResponse(
    val users: List<ManagedUserInfo> = emptyList(),
)

@Serializable
data class CreateInviteRequest(
    val username: String,
    @SerialName("ttl_hours") val ttlHours: Int = 48,
)

@Immutable
@Serializable
data class CreateInviteResponse(
    val ok: Boolean = false,
    @SerialName("invite_id") val inviteId: String = "",
    val username: String = "",
    @SerialName("display_name") val displayName: String = "",
    val code: String = "",
    @SerialName("created_at") val createdAt: Long? = null,
    @SerialName("expires_at") val expiresAt: Long? = null,
    @SerialName("web_url") val webUrl: String = "",
    @SerialName("tailnet_path") val tailnetPath: String = "",
    @SerialName("android_invite_bundle") val androidInviteBundle: String = "",
    @SerialName("android_deep_link") val androidDeepLink: String = "",
)

@Serializable
data class RevokeSessionsResponse(
    val ok: Boolean = false,
    val username: String = "",
    @SerialName("revoked_count") val revokedCount: Int = 0,
)

@Serializable
data class SetUserEnabledRequest(
    val enabled: Boolean,
)

@Serializable
data class SetUserEnabledResponse(
    val ok: Boolean = false,
    val username: String = "",
    val enabled: Boolean = true,
)

enum class AuthStatus {
    CHECKING,
    AUTHENTICATED,
    UNAUTHENTICATED,
}

@Immutable
data class AuthSessionState(
    val status: AuthStatus = AuthStatus.CHECKING,
    val userId: String = "",
    val username: String = "",
    val displayName: String = "",
    val role: String = "",
    val jobProfile: String = "",
    val jellyfinUser: String = "",
    val authMode: String = "",
    val capabilities: AuthCapabilities = AuthCapabilities.MEMBER_DEFAULT,
    val notice: String? = null,
) {
    val isAuthenticated: Boolean
        get() = status == AuthStatus.AUTHENTICATED

    val isAdmin: Boolean
        get() = isAuthenticated && (role.equals("admin", ignoreCase = true) || capabilities.admin)

    val isMember: Boolean
        get() = isAuthenticated && !isAdmin

    val isUserSession: Boolean
        get() = authMode.equals("user_session", ignoreCase = true)

    val effectiveJobProfile: String
        get() = jobProfile.trim().lowercase().ifEmpty { if (isMember) "amrita" else "ayush" }
}

/**
 * Normalized invite payload parsed from:
 * - `pccontrol://invite?bundle=<base64url>`
 * - raw base64url JSON bundle
 * - `https://api.neekhar.dev/invite/<code>` or `/pc/invite/<code>`
 * - raw invite code string
 */
@Immutable
data class ParsedInviteInput(
    val code: String,
    val apiUrl: String? = null,
    val cfAccessClientId: String? = null,
    val cfAccessClientSecret: String? = null,
    val username: String? = null,
)

object InviteParser {
    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    fun parse(rawInput: String): ParsedInviteInput? {
        val trimmed = rawInput.trim()
        if (trimmed.isEmpty()) return null

        // 1. Deep link: pccontrol://invite?bundle=... or pccontrol://invite?code=... or pccontrol://invite/<code>
        if (trimmed.startsWith("pccontrol://", ignoreCase = true)) {
            val uri = runCatching { URI(trimmed) }.getOrNull()
            if (uri != null) {
                val query = parseQuery(uri.rawQuery)
                val bundleParam = query["bundle"]?.takeIf { it.isNotBlank() }
                if (bundleParam != null) {
                    decodeBundle(bundleParam)?.let { return it }
                }
                val codeParam = query["code"]?.takeIf { it.isNotBlank() }
                if (codeParam != null) {
                    return ParsedInviteInput(code = codeParam)
                }
                val segments = uri.rawPath.orEmpty().split("/").filter { it.isNotBlank() }
                val last = segments.lastOrNull()?.let { urlDecode(it) }?.takeIf { it.isNotBlank() }
                if (last != null && !last.equals("invite", ignoreCase = true)) {
                    decodeBundle(last)?.let { return it }
                    return ParsedInviteInput(code = last)
                }
            }
            return null
        }

        // 2. Web invite URL: https://api.neekhar.dev/invite/<code> or .../pc/invite/<code>
        if (trimmed.startsWith("https://", ignoreCase = true) || trimmed.startsWith("http://", ignoreCase = true)) {
            val uri = runCatching { URI(trimmed) }.getOrNull()
            if (uri != null && !uri.host.isNullOrBlank()) {
                val origin = buildString {
                    append(uri.scheme.lowercase())
                    append("://")
                    append(uri.host)
                    if (uri.port > 0 && uri.port != 80 && uri.port != 443) {
                        append(":").append(uri.port)
                    }
                }
                val query = parseQuery(uri.rawQuery)
                query["bundle"]?.takeIf { it.isNotBlank() }?.let { b ->
                    decodeBundle(b)?.let { return it }
                }
                val segments = uri.rawPath.orEmpty().split("/").filter { it.isNotBlank() }
                val inviteIdx = segments.indexOfFirst { it.equals("invite", ignoreCase = true) }
                val code = when {
                    inviteIdx >= 0 && inviteIdx + 1 < segments.size -> urlDecode(segments[inviteIdx + 1])
                    !query["code"].isNullOrBlank() -> query["code"]!!
                    else -> null
                }?.trim()?.takeIf { it.isNotEmpty() }
                if (code != null) {
                    return ParsedInviteInput(code = code, apiUrl = origin)
                }
            }
            return null
        }

        // 3. Raw base64url JSON bundle
        decodeBundle(trimmed)?.let { return it }

        // 4. Plain invite code (no whitespace)
        if (!trimmed.any { it.isWhitespace() } && trimmed.length >= 8) {
            return ParsedInviteInput(code = trimmed)
        }
        return null
    }

    private fun decodeBundle(raw: String): ParsedInviteInput? {
        val clean = raw.trim()
        if (clean.length < 16) return null
        val bytes = runCatching {
            val padded = when (clean.length % 4) {
                2 -> "$clean=="
                3 -> "$clean="
                else -> clean
            }
            Base64.getUrlDecoder().decode(padded)
        }.getOrNull() ?: return null
        val text = runCatching { bytes.toString(Charsets.UTF_8) }.getOrNull()?.trim() ?: return null
        if (!text.startsWith("{")) return null
        val parsed = runCatching { json.decodeFromString(AndroidInviteBundle.serializer(), text) }.getOrNull()
            ?: return null
        val code = parsed.code.trim()
        if (code.isEmpty()) return null
        return ParsedInviteInput(
            code = code,
            apiUrl = parsed.apiUrl.trim().takeIf { it.isNotEmpty() },
            cfAccessClientId = parsed.cfAccessClientId.trim().takeIf { it.isNotEmpty() },
            cfAccessClientSecret = parsed.cfAccessClientSecret.trim().takeIf { it.isNotEmpty() },
            username = parsed.username.trim().takeIf { it.isNotEmpty() },
        )
    }

    private fun parseQuery(rawQuery: String?): Map<String, String> {
        if (rawQuery.isNullOrBlank()) return emptyMap()
        val out = mutableMapOf<String, String>()
        rawQuery.split("&").forEach { part ->
            val eq = part.indexOf('=')
            if (eq > 0) {
                val k = urlDecode(part.substring(0, eq))
                val v = urlDecode(part.substring(eq + 1))
                out[k] = v
            }
        }
        return out
    }

    private fun urlDecode(s: String): String =
        runCatching { URLDecoder.decode(s, "UTF-8") }.getOrDefault(s)
}
