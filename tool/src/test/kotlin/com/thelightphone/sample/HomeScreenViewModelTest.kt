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
import kotlinx.serialization.json.Json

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

            val error = viewModel.state.value
            viewModel.retry()
            assertEquals(error, viewModel.state.value)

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
    fun followUpSendsPriorExchangeAndNewQuestionStartsFresh() = runTest {
        val captured = mutableListOf<List<ClaudeMessage>>()
        val prefs = preferencesOf(AskClaudePreferences.ANTHROPIC_API_KEY to "sk-test-key")
        withViewModel(
            keys = flowOf(prefs),
            sendRequest = { _, request ->
                captured += request.messages
                val question = request.messages.last().content
                HomeScreenViewModel.State.Answer(question, "Reply to $question")
            },
        ) { viewModel ->
            viewModel.questionState.edit { append("First question") }
            viewModel.ask()
            runCurrent()

            viewModel.followUp()
            assertEquals("", viewModel.questionState.text.toString())
            viewModel.questionState.edit { append("Follow-up question") }
            viewModel.ask()
            runCurrent()

            viewModel.newQuestion()
            assertEquals("", viewModel.questionState.text.toString())
            viewModel.questionState.edit { append("Unrelated question") }
            viewModel.ask()
            runCurrent()

            assertEquals(
                listOf(
                    listOf(ClaudeMessage("user", "First question")),
                    listOf(
                        ClaudeMessage("user", "First question"),
                        ClaudeMessage("assistant", "Reply to First question"),
                        ClaudeMessage("user", "Follow-up question"),
                    ),
                    listOf(ClaudeMessage("user", "Unrelated question")),
                ),
                captured,
            )
        }
    }

    @Test
    fun backFromFollowUpRestoresTheAnswerWithoutLosingContext() = runTest {
        val captured = mutableListOf<List<ClaudeMessage>>()
        val prefs = preferencesOf(AskClaudePreferences.ANTHROPIC_API_KEY to "sk-test-key")
        withViewModel(
            keys = flowOf(prefs),
            sendRequest = { _, request ->
                captured += request.messages
                HomeScreenViewModel.State.Answer(request.messages.last().content, "Reply")
            },
        ) { viewModel ->
            assertEquals(false, viewModel.onBackPressed())
            viewModel.questionState.edit { append("First") }
            viewModel.ask()
            runCurrent()
            viewModel.followUp()
            viewModel.questionState.edit { append("Discard this draft") }

            assertTrue(viewModel.onBackPressed())
            assertEquals(HomeScreenViewModel.State.Answer("First", "Reply"), viewModel.state.value)
            assertEquals(1, captured.size)

            viewModel.followUp()
            assertEquals("", viewModel.questionState.text.toString())
            viewModel.questionState.edit { append("Follow up") }
            viewModel.ask()
            assertEquals(false, viewModel.onBackPressed())
            runCurrent()
            assertEquals(
                listOf(
                    ClaudeMessage("user", "First"),
                    ClaudeMessage("assistant", "Reply"),
                    ClaudeMessage("user", "Follow up"),
                ),
                captured.last(),
            )
            viewModel.newQuestion()
            assertEquals(false, viewModel.onBackPressed())
        }
    }

    @Test
    fun followUpKeepsOnlyTheLastFourCompletedTurns() = runTest {
        val captured = mutableListOf<List<ClaudeMessage>>()
        val prefs = preferencesOf(AskClaudePreferences.ANTHROPIC_API_KEY to "sk-test-key")
        withViewModel(
            keys = flowOf(prefs),
            sendRequest = { _, request ->
                captured += request.messages
                val question = request.messages.last().content
                HomeScreenViewModel.State.Answer(question, "Reply to $question")
            },
        ) { viewModel ->
            for (turn in 1..6) {
                if (turn > 1) viewModel.followUp()
                viewModel.questionState.edit { append("Question $turn") }
                viewModel.ask()
                runCurrent()
            }

            val expected = (2..5).flatMap {
                listOf(ClaudeMessage("user", "Question $it"), ClaudeMessage("assistant", "Reply to Question $it"))
            } + ClaudeMessage("user", "Question 6")
            assertEquals(6, captured.size)
            assertEquals(expected, captured.last())
            assertEquals(
                (3..6).map { HomeScreenViewModel.State.Answer("Question $it", "Reply to Question $it") },
                viewModel.conversation,
            )

            viewModel.newQuestion()
            assertTrue(viewModel.conversation.isEmpty())
        }
    }

    @Test
    fun failedAndCanceledFollowUpsPreserveDraftWithoutAddingTurns() = runTest {
        val captured = mutableListOf<List<ClaudeMessage>>()
        val prefs = preferencesOf(AskClaudePreferences.ANTHROPIC_API_KEY to "sk-test-key")
        withViewModel(
            keys = flowOf(prefs),
            sendRequest = { _, request ->
                captured += request.messages
                when (captured.size) {
                    2 -> HomeScreenViewModel.State.Error("Mock failure")
                    3 -> awaitCancellation()
                    else -> HomeScreenViewModel.State.Answer(request.messages.last().content, "Reply")
                }
            },
        ) { viewModel ->
            viewModel.questionState.edit { append("First") }
            viewModel.ask()
            runCurrent()
            viewModel.followUp()
            val draft = "  Follow-up draft  "
            viewModel.questionState.edit { append(draft) }

            viewModel.ask()
            runCurrent()
            assertIs<HomeScreenViewModel.State.Error>(viewModel.state.value)
            viewModel.editQuestion()
            assertEquals(draft, viewModel.questionState.text.toString())

            viewModel.ask()
            runCurrent()
            assertIs<HomeScreenViewModel.State.Loading>(viewModel.state.value)
            viewModel.editQuestion()
            runCurrent()
            assertEquals(draft, viewModel.questionState.text.toString())

            viewModel.ask()
            runCurrent()
            assertIs<HomeScreenViewModel.State.Answer>(viewModel.state.value)
            val expected = listOf(
                ClaudeMessage("user", "First"),
                ClaudeMessage("assistant", "Reply"),
                ClaudeMessage("user", draft.trim()),
            )
            assertEquals(listOf(expected, expected, expected), captured.drop(1))
            assertEquals(
                listOf(
                    HomeScreenViewModel.State.Answer("First", "Reply"),
                    HomeScreenViewModel.State.Answer(draft.trim(), "Reply"),
                ),
                viewModel.conversation,
            )
        }
    }

    @Test
    fun retryResendsTheFailedFollowUpOnceWithoutDuplicatingTurns() = runTest {
        val captured = mutableListOf<ClaudeRequest>()
        val prefs = preferencesOf(AskClaudePreferences.ANTHROPIC_API_KEY to "sk-test-key")
        withViewModel(
            keys = flowOf(prefs),
            sendRequest = { _, request ->
                captured += request
                if (captured.size == 2) throw IOException("Mock connection failure")
                HomeScreenViewModel.State.Answer(request.messages.last().content, "Reply")
            },
        ) { viewModel ->
            viewModel.questionState.edit { append("First") }
            viewModel.ask()
            runCurrent()
            viewModel.followUp()
            val draft = "  Follow-up draft  "
            viewModel.questionState.edit { append(draft) }
            viewModel.ask()
            runCurrent()

            val error = assertIs<HomeScreenViewModel.State.Error>(viewModel.state.value)
            assertEquals(draft.trim(), error.retryQuestion)
            assertEquals(draft, viewModel.questionState.text.toString())
            assertEquals(2, captured.size)

            viewModel.retry()
            assertEquals(HomeScreenViewModel.State.Loading(draft.trim()), viewModel.state.value)
            viewModel.retry()
            runCurrent()
            assertEquals(3, captured.size)
            assertEquals(captured[1], captured[2])
            assertEquals(HomeScreenViewModel.State.Answer(draft.trim(), "Reply"), viewModel.state.value)

            viewModel.followUp()
            viewModel.questionState.edit { append("Next") }
            viewModel.ask()
            runCurrent()
            assertEquals(
                listOf(
                    ClaudeMessage("user", "First"),
                    ClaudeMessage("assistant", "Reply"),
                    ClaudeMessage("user", draft.trim()),
                    ClaudeMessage("assistant", "Reply"),
                    ClaudeMessage("user", "Next"),
                ),
                captured.last().messages,
            )
        }
    }

    @Test
    fun followUpSendsRawReplyWithoutTheTokenLimitNotice() = runTest {
        val captured = mutableListOf<List<ClaudeMessage>>()
        val prefs = preferencesOf(AskClaudePreferences.ANTHROPIC_API_KEY to "sk-test-key")
        val rawReply = " Partial reply "
        withViewModel(
            keys = flowOf(prefs),
            sendRequest = { _, request ->
                captured += request.messages
                formatClaudeResponse(
                    question = request.messages.last().content,
                    parsed = ClaudeResponse(
                        content = listOf(ClaudeContentBlock(type = "text", text = rawReply)),
                        stopReason = "max_tokens",
                    ),
                )
            },
        ) { viewModel ->
            viewModel.questionState.edit { append("First") }
            viewModel.ask()
            runCurrent()
            viewModel.followUp()
            viewModel.questionState.edit { append("Follow up") }
            viewModel.ask()
            runCurrent()

            assertEquals(ClaudeMessage("assistant", rawReply), captured.last()[1])
            assertEquals(
                List(2) { "Partial reply\n\n[Response reached the token limit.]" },
                viewModel.conversation.map { it.displayText },
            )
        }
    }

    @Test
    fun spendCapDoesNotOfferRetryButOrdinaryRateLimitDoes() {
        val json = Json { ignoreUnknownKeys = true }
        val limitMessage = "You have reached your API usage limits: monthly spend cap reached."
        val spendCap = json.decodeFromString<ClaudeErrorResponse>(
            """{"type":"error","error":{"type":"rate_limit_error","message":"$limitMessage",
                "details":{"error_code":"enforced_spend_limit_reached"}}}""",
        )
        val rateLimit = json.decodeFromString<ClaudeErrorResponse>(
            """{"type":"error","error":{"type":"rate_limit_error","message":"Too many requests."}}""",
        )
        assertEquals(HomeScreenViewModel.State.Error(limitMessage), formatClaudeError("Question", 429, spendCap))
        assertEquals(
            HomeScreenViewModel.State.Error("Too many requests.", "Question"),
            formatClaudeError("Question", 429, rateLimit),
        )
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
        assertIs<HomeScreenViewModel.State.Answer>(truncatedAnswer)
        assertEquals("Hard question", truncatedAnswer.question)
        assertEquals("Partial reply\n\n[Response reached the token limit.]", truncatedAnswer.displayText)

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
