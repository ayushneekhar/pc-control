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
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class WatchSearchHistoryTest {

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
    fun record_maintainsMruOrderAndCaseInsensitiveDedupPreservingLatestCasing() {
        var list = emptyList<String>()
        list = WatchSearchHistory.record(list, "Dune")
        list = WatchSearchHistory.record(list, "Interstellar")
        list = WatchSearchHistory.record(list, "  dune  ")
        assertEquals(listOf("dune", "Interstellar"), list)

        list = WatchSearchHistory.record(list, "INTERSTELLAR")
        assertEquals(listOf("INTERSTELLAR", "dune"), list)
    }

    @Test
    fun record_ignoresBlankAndSingleCharQueries() {
        val initial = listOf("Arrival")
        assertEquals(initial, WatchSearchHistory.record(initial, ""))
        assertEquals(initial, WatchSearchHistory.record(initial, "   "))
        assertEquals(initial, WatchSearchHistory.record(initial, "a"))
        assertEquals(initial, WatchSearchHistory.record(initial, " x "))
        assertEquals(listOf("Up", "Arrival"), WatchSearchHistory.record(initial, " Up "))
    }

    @Test
    fun record_enforcesMax15CapEvictingOldest() {
        var list = emptyList<String>()
        for (i in 1..20) {
            list = WatchSearchHistory.record(list, "Movie $i")
        }
        assertEquals(WatchSearchHistory.MAX_ENTRIES, list.size)
        assertEquals("Movie 20", list.first())
        assertEquals("Movie 6", list.last())
    }

    @Test
    fun remove_deletesSingleEntryAndClearEmptiesList() {
        val initial = listOf("Dune", "Arrival", "Blade Runner")
        assertEquals(listOf("Dune", "Blade Runner"), WatchSearchHistory.remove(initial, "arrival"))
        assertEquals(initial, WatchSearchHistory.remove(initial, "Unknown"))
        assertTrue(WatchSearchHistory.clear().isEmpty())
    }

    @Test
    fun encodeAndDecode_roundTripsAndSanitizes() {
        val entries = listOf("Dune: Part Two", "The Matrix", "Spider-Man")
        val encoded = WatchSearchHistory.encode(entries)
        assertEquals(entries, WatchSearchHistory.decode(encoded))
        assertEquals(emptyList<String>(), WatchSearchHistory.decode(""))
        assertEquals(emptyList<String>(), WatchSearchHistory.decode("not valid json"))
        assertEquals(
            listOf("Dune", "Matrix"),
            WatchSearchHistory.decode("""["Dune", "a", "dune", "  Matrix  "]"""),
        )
    }

    @Test
    fun viewModel_persistsRecentSearchesAcrossRestarts() = runBlocking {
        val dataStore = FakePreferencesDataStore(
            initial = preferencesOf(stringPreferencesKey("server_url") to "https://host.ts.net"),
        )
        val prefsScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val prefs = AppPrefs(dataStore = dataStore, scope = prefsScope)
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
            val repo = SeerrRepository(api = api, cache = null)

            val vm1 = SeerrViewModel(repository = repo, autoLoad = false, prefs = prefs)
            vm1.onQueryChange("Dune")
            vm1.submitSearch()
            withTimeout(5_000L) {
                vm1.uiState.first { it.searchResults != null && !it.searching }
            }
            vm1.onQueryChange("Arrival")
            vm1.recordSearchQuery() // simulates tapping a search result
            assertEquals(listOf("Arrival", "Dune"), vm1.uiState.value.recentSearches)

            // Wait for DataStore write to settle
            withTimeout(5_000L) {
                prefs.watchSearchHistoryJson.first { it.contains("Arrival") && it.contains("Dune") }
            }

            // Simulate app restart with a fresh ViewModel sharing the persisted DataStore
            val vm2 = SeerrViewModel(repository = repo, autoLoad = false, prefs = prefs)
            val restored = withTimeout(5_000L) {
                vm2.uiState.first { it.recentSearches == listOf("Arrival", "Dune") }
            }
            assertEquals(listOf("Arrival", "Dune"), restored.recentSearches)

            // Selecting a recent search populates query, moves it to top, and executes search
            vm2.selectRecentSearch("Dune")
            val afterSelect = withTimeout(5_000L) {
                vm2.uiState.first { it.query == "Dune" && it.searchResults != null && !it.searching }
            }
            assertEquals(listOf("Dune", "Arrival"), afterSelect.recentSearches)

            // Removing one entry and clearing all
            vm2.removeRecentSearch("Arrival")
            assertEquals(listOf("Dune"), vm2.uiState.value.recentSearches)
            vm2.clearRecentSearches()
            assertTrue(vm2.uiState.value.recentSearches.isEmpty())
        } finally {
            prefsScope.cancel()
        }
    }
}
