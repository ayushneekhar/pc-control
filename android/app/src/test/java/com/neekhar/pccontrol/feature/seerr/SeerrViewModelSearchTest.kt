package com.neekhar.pccontrol.feature.seerr

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.preferencesOf
import androidx.datastore.preferences.core.stringPreferencesKey
import com.neekhar.pccontrol.core.network.PcApiClient
import com.neekhar.pccontrol.core.storage.AppPrefs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SeerrViewModelSearchTest {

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

    private fun jsonResponse(chain: Interceptor.Chain, body: String, code: Int = 200): Response =
        Response.Builder()
            .request(chain.request())
            .protocol(Protocol.HTTP_1_1)
            .code(code)
            .message("OK")
            .body(body.toResponseBody("application/json".toMediaType()))
            .build()

    @Before
    fun setUp() {
        Dispatchers.setMain(Dispatchers.Unconfined)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun exitSearchIfActive_clearsSearchAndReturnsTrueOnlyWhileInSearch() = runBlocking {
        val prefsScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val prefs = AppPrefs(
                dataStore = FakePreferencesDataStore(
                    initial = preferencesOf(stringPreferencesKey("server_url") to "https://host.ts.net"),
                ),
                scope = prefsScope,
            )
            val okHttp = OkHttpClient.Builder()
                .addInterceptor { chain ->
                    val path = chain.request().url.encodedPath
                    when {
                        path.startsWith("/pc/api/seerr/search") -> {
                            jsonResponse(
                                chain,
                                """{"results":[{"id":438631,"mediaType":"movie","title":"Dune"}]}""",
                            )
                        }
                        else -> jsonResponse(chain, "{}")
                    }
                }
                .build()
            val api = PcApiClient(prefs = prefs, okHttpClient = okHttp, getRetryBackoffMs = 0L)
            val vm = SeerrViewModel(
                repository = SeerrRepository(api = api, cache = null),
                autoLoad = false,
            )

            // On Watch Home initially -> Back should not be consumed by search
            assertFalse(vm.uiState.value.isSearchMode)
            assertFalse(vm.exitSearchIfActive())

            // Expand search, enter query, filter, and load results
            vm.toggleSearchExpanded()
            assertTrue(vm.uiState.value.isSearchMode)

            vm.onQueryChange("Dune")
            vm.selectSearchMediaFilter(SeerrSearchMediaFilter.MOVIE)
            vm.submitSearch()

            val withResults = withTimeout(5_000L) {
                vm.uiState.first { it.searchResults != null && !it.searching }
            }
            assertEquals(1, withResults.searchResults?.size)
            assertTrue(withResults.isSearchMode)

            // First Back press exits search cleanly back to Watch Home
            assertTrue(vm.exitSearchIfActive())
            val afterExit = vm.uiState.value
            assertFalse(afterExit.isSearchMode)
            assertFalse(afterExit.searchExpanded)
            assertEquals("", afterExit.query)
            assertNull(afterExit.searchResults)
            assertEquals(SeerrSearchMediaFilter.ALL, afterExit.searchMediaFilter)
            assertFalse(afterExit.searching)

            // Second Back press is not consumed so navigation can pop to App Home
            assertFalse(vm.exitSearchIfActive())
        } finally {
            prefsScope.cancel()
        }
    }

    @Test
    fun uiStateIsSearchMode_reflectsExpandedQueryOrResults() {
        assertFalse(SeerrUiState().isSearchMode)
        assertTrue(SeerrUiState(searchExpanded = true).isSearchMode)
        assertTrue(SeerrUiState(query = "matrix").isSearchMode)
        assertTrue(SeerrUiState(searchResults = emptyList()).isSearchMode)
    }
}
