package com.thelightphone.sample

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.preferencesOf
import androidx.lifecycle.ViewModelStore
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain

@OptIn(ExperimentalCoroutinesApi::class)
class HomeScreenViewModelTest {
    @Test
    fun editQuestionAfterMissingKeyPreservesTheExactDraft() = runTest {
        withViewModel(flowOf(emptyPreferences())) { viewModel ->
            val draft = "  A question with whitespace\n"
            viewModel.questionState.edit { append(draft) }
            viewModel.ask()
            assertEquals(HomeScreenViewModel.State.Loading(draft.trim()), viewModel.state.value)
            runCurrent()
            assertIs<HomeScreenViewModel.State.Error>(viewModel.state.value)

            viewModel.editQuestion()
            assertEquals(HomeScreenViewModel.State.Idle, viewModel.state.value)
            assertEquals(draft, viewModel.questionState.text.toString())
        }
    }

    @Test
    fun cancelStopsTheInFlightRequestAndAllowsResubmission() = runTest {
        var attempts = 0
        var requestCanceled = false
        val keys = flow {
            if (++attempts == 1) {
                try {
                    awaitCancellation()
                } finally {
                    requestCanceled = true
                }
            }
            emit(emptyPreferences())
        }
        withViewModel(keys) { viewModel ->
            val draft = "Keep this question"
            viewModel.questionState.edit { append(draft) }
            viewModel.ask()
            runCurrent()
            viewModel.ask()
            runCurrent()
            assertEquals(1, attempts)
            assertIs<HomeScreenViewModel.State.Loading>(viewModel.state.value)

            viewModel.editQuestion()
            runCurrent()
            assertTrue(requestCanceled)
            assertEquals(HomeScreenViewModel.State.Idle, viewModel.state.value)
            assertEquals(draft, viewModel.questionState.text.toString())

            viewModel.ask()
            runCurrent()
            assertEquals(2, attempts)
            assertIs<HomeScreenViewModel.State.Error>(viewModel.state.value)
        }
    }

    @Test
    fun preferencesReadFailureDoesNotLeaveTheScreenLoading() = runTest {
        withViewModel(flow { throw IOException("Cannot read preferences") }) { viewModel ->
            viewModel.questionState.edit { append("A question") }
            viewModel.ask()
            runCurrent()
            assertEquals(HomeScreenViewModel.State.Error("Cannot read preferences"), viewModel.state.value)
        }
    }

    @Test
    fun askUsesDefaultModelWhenNoneIsSaved() = runTest {
        val captured = mutableListOf<ClaudeRequest>()
        val prefs = preferencesOf(AskClaudePreferences.ANTHROPIC_API_KEY to "sk-test-key")
        withViewModel(
            keys = flowOf(prefs),
            sendRequest = { _, request ->
                captured += request
                HomeScreenViewModel.State.Answer(request.messages.single().content, "ok")
            },
        ) { viewModel ->
            viewModel.questionState.edit { append("Hello") }
            viewModel.ask()
            runCurrent()
            assertEquals(1, captured.size)
            assertEquals(ClaudeModel.DEFAULT.id, captured.single().model)
            assertEquals(HomeScreenViewModel.State.Answer("Hello", "ok"), viewModel.state.value)
        }
    }

    @Test
    fun askUsesSelectedModelFromPreferences() = runTest {
        val captured = mutableListOf<ClaudeRequest>()
        val prefs = preferencesOf(
            AskClaudePreferences.ANTHROPIC_API_KEY to "sk-test-key",
            AskClaudePreferences.CLAUDE_MODEL to ClaudeModel.SONNET.id,
        )
        withViewModel(
            keys = flowOf(prefs),
            sendRequest = { _, request ->
                captured += request
                HomeScreenViewModel.State.Answer(request.messages.single().content, "sonnet reply")
            },
        ) { viewModel ->
            viewModel.questionState.edit { append("Explain tides") }
            viewModel.ask()
            runCurrent()
            assertEquals(1, captured.size)
            assertEquals(ClaudeModel.SONNET.id, captured.single().model)
            assertTrue(captured.single().maxTokens >= 8192)
            assertEquals(HomeScreenViewModel.State.Answer("Explain tides", "sonnet reply"), viewModel.state.value)
        }
    }

    @Test
    fun formatClaudeResponseMarksTruncatedAnswersAndEmptyMaxTokens() {
        val truncatedAnswer = formatClaudeResponse(
            question = "Hard question",
            parsed = ClaudeResponse(
                content = listOf(
                    ClaudeContentBlock(type = "thinking", text = "reasoning"),
                    ClaudeContentBlock(type = "text", text = "Partial reply"),
                ),
                stopReason = "max_tokens",
            ),
        )
        assertEquals(
            HomeScreenViewModel.State.Answer(
                question = "Hard question",
                text = "Partial reply\n\n[Response reached the token limit.]",
            ),
            truncatedAnswer,
        )

        val emptyMaxTokens = formatClaudeResponse(
            question = "Hard question",
            parsed = ClaudeResponse(
                content = listOf(ClaudeContentBlock(type = "thinking", text = "reasoning only")),
                stopReason = "max_tokens",
            ),
        )
        assertIs<HomeScreenViewModel.State.Error>(emptyMaxTokens)
        assertTrue(emptyMaxTokens.message.contains("response limit"))
    }

    private fun TestScope.withViewModel(
        keys: Flow<Preferences>,
        sendRequest: (suspend (apiKey: String, request: ClaudeRequest) -> HomeScreenViewModel.State)? = null,
        block: (HomeScreenViewModel) -> Unit,
    ) {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        try {
            val viewModel = HomeScreenViewModel(
                dataStore = object : DataStore<Preferences> {
                    override val data = keys
                    override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences =
                        error("Unexpected preferences write")
                },
                sendRequest = sendRequest,
            )
            store.put("askClaude", viewModel)
            block(viewModel)
        } finally {
            store.clear()
            Dispatchers.resetMain()
        }
    }
}
