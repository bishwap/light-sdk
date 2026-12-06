package com.thelightphone.sample

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.preferencesOf
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.lifecycle.ViewModelStore
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain

@OptIn(ExperimentalCoroutinesApi::class)
class NewConversationViewModelTest {
    @Test
    fun manualRecipientDoesNotNeedContactsAndStillOpensTheComposer() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        try {
            val viewModel = NewConversationViewModel(object : DataStore<Preferences> {
                override val data = flowOf(preferencesOf())
                override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences =
                    error("Unexpected preferences write")
            }) { _, _ -> error("Opening the composer must not send a message") }
            store.put("newConversation", viewModel)

            viewModel.submitAddress(" ")
            assertEquals(NewConversationStep.Address, viewModel.uiState.value.step)

            viewModel.submitAddress("  manual@example.test  ")
            assertEquals(NewConversationStep.Body("manual@example.test"), viewModel.uiState.value.step)
            assertEquals("", viewModel.messageDraft.text.toString())
        } finally {
            store.clear()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun rejectedNewChatReturnsToTheSameDraftAndCanBeEditedAndSent() = runTest {
        val requests = mutableListOf<Pair<String, String>>()
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        try {
            val preferences = preferencesOf(
                stringPreferencesKey("server_url") to "https://server.example.test",
                stringPreferencesKey("server_password") to "mock-password",
            )
            val viewModel = NewConversationViewModel(object : DataStore<Preferences> {
                override val data = flowOf(preferences)
                override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences =
                    error("Unexpected preferences write")
            }) { address, text ->
                requests += address to text
                if (requests.size == 1) {
                    Result.failure(BlueBubblesException("Mock rejected the first message"))
                } else {
                    Result.success("new-chat")
                }
            }
            store.put("newConversation", viewModel)
            val recipient = "recipient@example.test"
            val draft = "  First message\n"
            viewModel.submitAddress(recipient)
            val editorSession = viewModel.uiState.value.editorSession
            viewModel.messageDraft.edit { append(draft) }
            viewModel.submitBody()
            viewModel.submitBody()
            runCurrent()

            assertIs<NewConversationStep.Failed>(viewModel.uiState.value.step)
            assertEquals(listOf(recipient to draft.trim()), requests)
            viewModel.editMessage()
            assertEquals(NewConversationStep.Body(recipient), viewModel.uiState.value.step)
            assertEquals(editorSession, viewModel.uiState.value.editorSession)
            assertEquals(draft, viewModel.messageDraft.text.toString())

            viewModel.messageDraft.edit { replace(0, length, "Edited message") }
            viewModel.submitBody()
            runCurrent()
            assertEquals(NewConversationStep.Sent(recipient), viewModel.uiState.value.step)
            assertEquals(listOf(recipient to draft.trim(), recipient to "Edited message"), requests)
        } finally {
            store.clear()
            Dispatchers.resetMain()
        }
    }
}
