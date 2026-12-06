package com.thelightphone.sample

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.preferencesOf
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.lifecycle.ViewModelStore
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain

@OptIn(ExperimentalCoroutinesApi::class)
class ConversationsViewModelTest {
    private val first = Conversation("first", "Ada", "Hello", 1L)
    private val second = Conversation("second", "Grace", "Hi", 2L)
    private val unavailable = Result.failure<List<Conversation>>(BlueBubblesException("Server unavailable"))

    @Test
    fun failedRefreshKeepsInboxAndSearchWorkingUntilSuccessClearsTheWarning() = runTest {
        var result = Result.success(listOf(first, second))
        withInbox(fetchChats = { result }) { inbox, _ ->
            inbox.applySearch("Ada")
            result = unavailable
            inbox.refresh()
            runCurrent()

            assertEquals(listOf(first), inbox.uiState.value.conversations)
            assertEquals(REFRESH_FAILED_MESSAGE, inbox.uiState.value.refreshError)
            assertNull(inbox.uiState.value.status)
            inbox.clearSearch()
            assertEquals(listOf(first, second), inbox.uiState.value.conversations)
            assertEquals(REFRESH_FAILED_MESSAGE, inbox.uiState.value.refreshError)

            result = Result.success(listOf(second))
            inbox.refresh()
            runCurrent()
            assertEquals(listOf(second), inbox.uiState.value.conversations)
            assertNull(inbox.uiState.value.refreshError)
        }
    }

    @Test
    fun initialFailureShowsItsErrorEvenWhenSearching() = runTest {
        withInbox(fetchChats = { unavailable }) { inbox, _ ->
            inbox.applySearch("Ada")
            assertEquals(emptyList(), inbox.uiState.value.conversations)
            assertEquals("Server unavailable", inbox.uiState.value.status)
            assertNull(inbox.uiState.value.refreshError)
        }
    }

    @Test
    fun changingServerClearsInboxAndDoesNotPublishAnObsoleteRefresh() = runTest {
        var refreshing = false
        withInbox(fetchChats = { credentials ->
            when {
                credentials.serverUrl == NEW_URL -> unavailable
                !refreshing -> Result.success(listOf(first))
                else -> try {
                    awaitCancellation()
                } catch (_: CancellationException) {
                    Result.success(listOf(second))
                }
            }
        }) { inbox, preferences ->
            assertEquals(listOf(first), inbox.uiState.value.conversations)
            refreshing = true
            inbox.refresh()
            runCurrent()

            preferences.value = preferences(NEW_URL)
            runCurrent()
            inbox.applySearch("Grace")
            assertEquals(emptyList(), inbox.uiState.value.conversations)
            inbox.refresh()
            runCurrent()
            assertEquals("Server unavailable", inbox.uiState.value.status)
            assertNull(inbox.uiState.value.refreshError)
        }
    }

    @Test
    fun editingEitherCredentialFirstDoesNotFetchUntilTheInboxRefreshes() = runTest {
        for (urlFirst in listOf(true, false)) {
            val requests = mutableListOf<ServerCredentials>()
            val newCredentials = ServerCredentials(NEW_URL, "new-mock-password")
            withInbox(fetchChats = { credentials ->
                requests += credentials
                Result.success(listOf(first))
            }) { inbox, preferences ->
                val original = ServerCredentials(OLD_URL, OLD_PASSWORD)
                preferences.value = if (urlFirst) preferences(NEW_URL) else preferences(OLD_URL, newCredentials.password)
                runCurrent()
                assertEquals(listOf(original), requests)

                preferences.value = preferences(newCredentials.serverUrl, newCredentials.password)
                runCurrent()
                assertEquals(listOf(original), requests)
                assertEquals(emptyList(), inbox.uiState.value.conversations)

                inbox.refresh()
                runCurrent()
                assertEquals(listOf(original, newCredentials), requests)
                assertEquals(listOf(first), inbox.uiState.value.conversations)
            }
        }
    }

    private fun TestScope.withInbox(
        fetchChats: suspend (ServerCredentials) -> Result<List<Conversation>>,
        check: (ConversationsViewModel, MutableStateFlow<Preferences>) -> Unit,
    ) {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        try {
            val preferences = MutableStateFlow(preferences(OLD_URL))
            val inbox = ConversationsViewModel(object : DataStore<Preferences> {
                override val data = preferences
                override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences =
                    error("Unexpected preferences write")
            }, fetchChats)
            store.put("inbox", inbox)
            inbox.refresh()
            runCurrent()
            check(inbox, preferences)
        } finally {
            store.clear()
            Dispatchers.resetMain()
        }
    }

    private fun preferences(url: String, password: String = OLD_PASSWORD): Preferences = preferencesOf(
        stringPreferencesKey("server_url") to url,
        stringPreferencesKey("server_password") to password,
    )

    private companion object {
        const val OLD_URL = "https://old.example.test"
        const val OLD_PASSWORD = "mock-password"
        const val NEW_URL = "https://new.example.test"
    }
}
