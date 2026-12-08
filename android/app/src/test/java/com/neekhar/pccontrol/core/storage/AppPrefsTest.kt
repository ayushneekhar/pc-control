package com.neekhar.pccontrol.core.storage

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.preferencesOf
import androidx.datastore.preferences.core.stringPreferencesKey
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class AppPrefsTest {

    private class FakePreferencesDataStore(
        private val initialGate: CompletableDeferred<Preferences>? = null,
        initial: Preferences = emptyPreferences(),
    ) : DataStore<Preferences> {
        private val state = MutableStateFlow(initial)

        override val data: Flow<Preferences> = flow {
            if (initialGate != null) {
                state.value = initialGate.await()
            }
            state.collect { emit(it) }
        }

        override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences {
            val updated = transform(state.value)
            state.value = updated
            return updated
        }
    }

    @Test
    fun awaitLoaded_suspendsUntilFirstEmissionAndReturnsPersistedSnapshot() = runTest {
        val gate = CompletableDeferred<Preferences>()
        val scope = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher(testScheduler))
        try {
            val prefs = AppPrefs(
                dataStore = FakePreferencesDataStore(initialGate = gate),
                scope = scope,
            )

            val pending = async(UnconfinedTestDispatcher(testScheduler)) { prefs.awaitLoaded() }
            assertFalse("awaitLoaded must wait for initial DataStore emission", pending.isCompleted)

            gate.complete(
                preferencesOf(
                    stringPreferencesKey("server_url") to "https://custom-host.ts.net/",
                    stringPreferencesKey("chat_token") to "secret-token",
                    stringPreferencesKey("push_token") to "fcm-persisted",
                ),
            )

            val snap = pending.await()
            assertEquals("https://custom-host.ts.net", snap.serverUrl)
            assertEquals("secret-token", snap.chatToken)
            assertEquals("fcm-persisted", snap.pushToken)
            assertTrue(pending.isCompleted)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun awaitLoaded_returnsUpdatedSnapshotAfterMutations() = runTest {
        val scope = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher(testScheduler))
        try {
            val prefs = AppPrefs(
                dataStore = FakePreferencesDataStore(
                    initial = preferencesOf(
                        stringPreferencesKey("server_url") to "https://initial.ts.net",
                    ),
                ),
                scope = scope,
            )

            val initial = prefs.awaitLoaded()
            assertEquals("https://initial.ts.net", initial.serverUrl)

            prefs.setServerUrl("https://updated.ts.net///")
            prefs.setPublicApiConfig(
                rawUrl = "https://api.neekhar.dev/pc/api/info",
                rawApiToken = "tok-1",
                rawCfClientId = "cf-id-1",
                rawCfClientSecret = "cf-sec-1",
            )
            prefs.setPushStatus(token = "fcm-updated", error = null)

            val afterUpdate = prefs.awaitLoaded()
            assertEquals("https://updated.ts.net", afterUpdate.serverUrl)
            assertEquals("https://api.neekhar.dev", afterUpdate.apiUrl)
            assertEquals("tok-1", afterUpdate.apiToken)
            assertEquals("cf-id-1", afterUpdate.cfAccessClientId)
            assertEquals("cf-sec-1", afterUpdate.cfAccessClientSecret)
            assertTrue(afterUpdate.isPublicApiConfigured)
            assertEquals("fcm-updated", afterUpdate.pushToken)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun chatBusySendMode_defaultsToQueueAndPersistsSteerToggle() = runTest {
        val scope = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher(testScheduler))
        try {
            val prefs = AppPrefs(
                dataStore = FakePreferencesDataStore(),
                scope = scope,
            )

            val initial = prefs.awaitLoaded()
            assertEquals(ChatBusySendMode.QUEUE, initial.chatBusySendMode)
            assertEquals(ChatBusySendMode.STEER, ChatBusySendMode.QUEUE.opposite)
            assertEquals(ChatBusySendMode.QUEUE, ChatBusySendMode.STEER.opposite)

            prefs.setChatBusySendMode(ChatBusySendMode.STEER)
            assertEquals(ChatBusySendMode.STEER, prefs.current.value.chatBusySendMode)
            assertEquals(ChatBusySendMode.STEER, prefs.snapshot().chatBusySendMode)

            prefs.setChatBusySendMode(ChatBusySendMode.QUEUE)
            assertEquals(ChatBusySendMode.QUEUE, prefs.current.value.chatBusySendMode)
            assertEquals(ChatBusySendMode.QUEUE, prefs.snapshot().chatBusySendMode)
        } finally {
            scope.cancel()
        }
    }
}
