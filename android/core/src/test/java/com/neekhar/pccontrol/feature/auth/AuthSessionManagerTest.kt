package com.neekhar.pccontrol.feature.auth

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.preferencesOf
import androidx.datastore.preferences.core.stringPreferencesKey
import com.neekhar.pccontrol.core.network.ApiResult
import com.neekhar.pccontrol.core.network.ApiTransportManager
import com.neekhar.pccontrol.core.network.PcApiClient
import com.neekhar.pccontrol.core.storage.AppPrefs
import com.neekhar.pccontrol.core.storage.LocalCache
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger

class AuthSessionManagerTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private class FakePreferencesDataStore(
        initial: Preferences = emptyPreferences(),
    ) : DataStore<Preferences> {
        private val state = MutableStateFlow(initial)
        override val data: Flow<Preferences> = state

        override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences {
            val updated = transform(state.value)
            state.value = updated
            return updated
        }
    }

    private fun memberPrefs(scope: CoroutineScope): AppPrefs = AppPrefs(
        dataStore = FakePreferencesDataStore(
            initial = preferencesOf(
                stringPreferencesKey("server_url") to "https://host.ts.net",
                stringPreferencesKey("api_url") to "https://api.neekhar.dev",
                stringPreferencesKey("cf_access_client_id") to "cf-id",
                stringPreferencesKey("cf_access_client_secret") to "cf-sec",
                stringPreferencesKey("auth_user_token") to "pcc_u_amrita_secret_token",
                stringPreferencesKey("auth_user_role") to "member",
                stringPreferencesKey("auth_username") to "amrita",
                stringPreferencesKey("auth_display_name") to "Amrita",
                stringPreferencesKey("auth_job_profile") to "amrita",
                stringPreferencesKey("auth_jellyfin_user") to "amrita",
            ),
        ),
        scope = scope,
    )

    private fun httpResponse(
        chain: Interceptor.Chain,
        code: Int,
        body: String,
        contentType: String = "application/json",
    ): Response = Response.Builder()
        .request(chain.request())
        .protocol(Protocol.HTTP_1_1)
        .code(code)
        .message(if (code in 200..299) "OK" else "Error")
        .body(body.toResponseBody(contentType.toMediaType()))
        .build()

    private fun createManager(
        prefs: AppPrefs,
        cache: LocalCache,
        scope: CoroutineScope,
        interceptor: Interceptor,
    ): AuthSessionManager {
        val okHttp = OkHttpClient.Builder()
            .addInterceptor(interceptor)
            .build()
        val transport = ApiTransportManager(
            prefs = prefs,
            probeClient = okHttp,
            scope = scope,
            vpnDetector = { false },
        )
        val api = PcApiClient(
            prefs = prefs,
            okHttpClient = okHttp,
            getRetryBackoffMs = 0L,
            transportManager = transport,
        )
        return AuthSessionManager(
            api = api,
            prefs = prefs,
            cache = cache,
            appScope = scope,
            unauthorizedConfirmDelayMs = 0L,
        )
    }

    @Test
    fun isGenuineSessionInvalidation_matchesOnlyPcApi401JsonPayloads() {
        assertTrue(
            AuthSessionManager.isGenuineSessionInvalidation(
                ApiResult.Error(
                    statusCode = 401,
                    message = "Invalid or expired session token",
                    rawBody = """{"error":"Invalid or expired session token"}""",
                ),
            ),
        )
        assertTrue(
            AuthSessionManager.isGenuineSessionInvalidation(
                ApiResult.Error(
                    statusCode = 401,
                    message = "Session expired or invalid",
                    rawBody = """{"error":"Session expired or invalid"}""",
                ),
            ),
        )
        assertTrue(
            AuthSessionManager.isGenuineSessionInvalidation(
                ApiResult.Error(
                    statusCode = 401,
                    message = "unauthorized",
                    rawBody = """{"error":"unauthorized"}""",
                ),
            ),
        )
        // 403 is never a session invalidation
        assertFalse(
            AuthSessionManager.isGenuineSessionInvalidation(
                ApiResult.Error(
                    statusCode = 403,
                    message = "Invalid or expired session token",
                    rawBody = """{"error":"Invalid or expired session token"}""",
                ),
            ),
        )
        // HTML / proxy / empty / unrelated JSON 401s are rejected
        assertFalse(
            AuthSessionManager.isGenuineSessionInvalidation(
                ApiResult.Error(
                    statusCode = 401,
                    message = "HTTP 401",
                    rawBody = "<html><title>401 Authorization Required</title></html>",
                ),
            ),
        )
        assertFalse(
            AuthSessionManager.isGenuineSessionInvalidation(
                ApiResult.Error(
                    statusCode = 401,
                    message = "HTTP 401",
                    rawBody = "",
                ),
            ),
        )
        assertFalse(
            AuthSessionManager.isGenuineSessionInvalidation(
                ApiResult.Error(
                    statusCode = 401,
                    message = "Cloudflare Access denied",
                    rawBody = """{"error":"Cloudflare Access policy rejected request"}""",
                ),
            ),
        )
    }

    @Test
    fun refreshSession_preservesMemberSessionOn403() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val prefs = memberPrefs(scope)
            prefs.awaitLoaded()
            val cache = LocalCache(directory = tempFolder.newFolder("cache-403"))
            cache.putString("keep", "value")

            val calls = AtomicInteger(0)
            val manager = createManager(prefs, cache, scope) { chain ->
                calls.incrementAndGet()
                httpResponse(chain, 403, """{"error":"not allowed for this tailnet identity"}""")
            }

            val state = withTimeout(5_000L) { manager.refreshSession() }
            assertEquals(AuthStatus.AUTHENTICATED, state.status)
            assertEquals("amrita", state.username)
            assertEquals("pcc_u_amrita_secret_token", prefs.current.value.userToken)
            assertEquals("value", cache.getString("keep"))
            assertEquals(1, calls.get())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun refreshSession_preservesMemberSessionOnHtmlOrProxy401() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val prefs = memberPrefs(scope)
            prefs.awaitLoaded()
            val cache = LocalCache(directory = tempFolder.newFolder("cache-html-401"))
            cache.putString("keep", "value")

            val calls = AtomicInteger(0)
            val manager = createManager(prefs, cache, scope) { chain ->
                calls.incrementAndGet()
                httpResponse(
                    chain = chain,
                    code = 401,
                    body = "<!doctype html><html><body>Cloudflare Access Sign In</body></html>",
                    contentType = "text/html",
                )
            }

            val state = withTimeout(5_000L) { manager.refreshSession() }
            assertEquals(AuthStatus.AUTHENTICATED, state.status)
            assertEquals("pcc_u_amrita_secret_token", prefs.current.value.userToken)
            assertEquals("value", cache.getString("keep"))
            assertEquals(1, calls.get())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun refreshSession_retriesOnceOnTransient401AndKeepsSessionWhenRetrySucceeds() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val prefs = memberPrefs(scope)
            prefs.awaitLoaded()
            val cache = LocalCache(directory = tempFolder.newFolder("cache-transient-401"))
            cache.putString("keep", "value")

            val calls = AtomicInteger(0)
            val manager = createManager(prefs, cache, scope) { chain ->
                if (calls.incrementAndGet() == 1) {
                    httpResponse(chain, 401, """{"error":"Invalid or expired session token"}""")
                } else {
                    httpResponse(
                        chain,
                        200,
                        """{"auth":"user_session","user_id":"amrita","username":"amrita","display_name":"Amrita","role":"member","job_profile":"amrita","jellyfin_user":"amrita"}""",
                    )
                }
            }

            val state = withTimeout(5_000L) { manager.refreshSession() }
            assertEquals(AuthStatus.AUTHENTICATED, state.status)
            assertEquals("amrita", state.username)
            assertEquals("pcc_u_amrita_secret_token", prefs.current.value.userToken)
            assertEquals("value", cache.getString("keep"))
            assertEquals(2, calls.get())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun refreshSession_keepsSessionWhenConfirmationRetryFailsWithNetworkError() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val prefs = memberPrefs(scope)
            prefs.awaitLoaded()
            val cache = LocalCache(directory = tempFolder.newFolder("cache-confirm-io"))
            cache.putString("keep", "value")

            val calls = AtomicInteger(0)
            val manager = createManager(prefs, cache, scope) { chain ->
                if (calls.incrementAndGet() == 1) {
                    httpResponse(chain, 401, """{"error":"Invalid or expired session token"}""")
                } else {
                    throw IOException("network dropped during confirmation retry")
                }
            }

            val state = withTimeout(5_000L) { manager.refreshSession() }
            assertEquals(AuthStatus.AUTHENTICATED, state.status)
            assertEquals("pcc_u_amrita_secret_token", prefs.current.value.userToken)
            assertEquals("value", cache.getString("keep"))
            assertTrue(calls.get() >= 2)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun refreshSession_logsOutOnlyOnConfirmedPcApi401() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val prefs = memberPrefs(scope)
            prefs.awaitLoaded()
            val cache = LocalCache(directory = tempFolder.newFolder("cache-confirmed-401"))
            cache.putString("stale", "secret")

            val calls = AtomicInteger(0)
            val manager = createManager(prefs, cache, scope) { chain ->
                calls.incrementAndGet()
                httpResponse(chain, 401, """{"error":"Invalid or expired session token"}""")
            }

            val state = withTimeout(5_000L) { manager.refreshSession() }
            assertEquals(AuthStatus.UNAUTHENTICATED, state.status)
            assertEquals("", prefs.current.value.userToken)
            assertEquals(null, cache.getString("stale"))
            assertEquals(2, calls.get())
        } finally {
            scope.cancel()
        }
    }
}
