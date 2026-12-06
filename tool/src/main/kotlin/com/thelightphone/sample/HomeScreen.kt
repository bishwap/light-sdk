package com.thelightphone.sample

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.clearText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.lifecycle.viewModelScope
import com.thelightphone.sdk.InitialScreen
import com.thelightphone.sdk.LightScreen
import com.thelightphone.sdk.LightViewModel
import com.thelightphone.sdk.SealedLightActivity
import com.thelightphone.sdk.SimpleLightScreen
import com.thelightphone.sdk.rememberKeyboardOptions
import com.thelightphone.sdk.ui.LightBarButton
import com.thelightphone.sdk.ui.LightBottomBar
import com.thelightphone.sdk.ui.LightIcons
import com.thelightphone.sdk.ui.LightScrollView
import com.thelightphone.sdk.ui.LightText
import com.thelightphone.sdk.ui.LightTextInputEditor
import com.thelightphone.sdk.ui.LightTextVariant
import com.thelightphone.sdk.ui.LightTheme
import com.thelightphone.sdk.ui.LightThemeController
import com.thelightphone.sdk.ui.LightThemeTokens
import com.thelightphone.sdk.ui.LightTopBar
import com.thelightphone.sdk.ui.LightTopBarCenter
import com.thelightphone.sdk.ui.gridUnitsAsDp
import com.thelightphone.sdk.ui.lightClickable
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.HttpRequestTimeoutException
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.IOException

private const val CLAUDE_MAX_TOKENS = 8192
private const val MAX_CONTEXT_TURNS = 4
private const val CLAUDE_MESSAGES_URL = "https://api.anthropic.com/v1/messages"
private const val ANTHROPIC_VERSION = "2023-06-01"
private const val CLAUDE_REQUEST_TIMEOUT_MILLIS = 60_000L

@Serializable
internal data class ClaudeMessage(
    val role: String,
    val content: String,
)

@Serializable
internal data class ClaudeRequest(
    val model: String,
    @SerialName("max_tokens") val maxTokens: Int,
    val messages: List<ClaudeMessage>,
)

@Serializable
internal data class ClaudeContentBlock(
    val type: String = "",
    val text: String = "",
)

@Serializable
internal data class ClaudeResponse(
    val content: List<ClaudeContentBlock> = emptyList(),
    @SerialName("stop_reason") val stopReason: String? = null,
)

internal fun formatClaudeResponse(question: String, parsed: ClaudeResponse): HomeScreenViewModel.State {
    val answer = parsed.content
        .filter { it.type == "text" }
        .joinToString("\n") { it.text }
    val truncated = parsed.stopReason == "max_tokens"
    return when {
        answer.isBlank() && truncated -> HomeScreenViewModel.State.Error(
            "Claude reached the response limit before replying. Try a shorter question or a faster model.",
        )
        answer.isBlank() -> HomeScreenViewModel.State.Error("Claude returned an empty response.")
        else -> HomeScreenViewModel.State.Answer(question, answer, truncated)
    }
}

@Serializable
internal data class ClaudeErrorDetail(
    val type: String = "",
    val message: String = "",
    val details: ClaudeErrorDetails? = null,
)

@Serializable
internal data class ClaudeErrorDetails(
    @SerialName("error_code") val errorCode: String? = null,
)

@Serializable
internal data class ClaudeErrorResponse(
    val error: ClaudeErrorDetail = ClaudeErrorDetail(),
)

internal fun formatClaudeError(
    question: String,
    status: Int,
    response: ClaudeErrorResponse?,
): HomeScreenViewModel.State.Error {
    val error = response?.error
    val message = error?.message?.takeIf { it.isNotEmpty() } ?: "Request failed ($status)."
    val temporaryStatus = status == 408 || status == 429 || status in 500..599
    val spendCapReached = error?.details?.errorCode == "enforced_spend_limit_reached"
    return HomeScreenViewModel.State.Error(message, question.takeIf { temporaryStatus && !spendCapReached })
}

class HomeScreenViewModel internal constructor(
    private val dataStore: DataStore<Preferences>,
    private val sendRequest: (suspend (apiKey: String, request: ClaudeRequest) -> State)? = null,
) : LightViewModel<Unit>() {

    constructor(dataStore: DataStore<Preferences>) : this(dataStore, null)

    sealed class State {
        data object Idle : State()
        data class Loading(val question: String) : State()
        data class Answer(val question: String, val rawText: String, val truncated: Boolean = false) : State() {
            val displayText: String
                get() = if (truncated) {
                    "${rawText.trim()}\n\n[Response reached the token limit.]"
                } else {
                    rawText.trim()
                }
        }
        data class Error(val message: String, val retryQuestion: String? = null) : State()
    }

    private val client = HttpClient(OkHttp) {
        install(ContentNegotiation) {
            json(Json { ignoreUnknownKeys = true })
        }
        install(HttpTimeout) {
            requestTimeoutMillis = CLAUDE_REQUEST_TIMEOUT_MILLIS
        }
    }

    private val _state = MutableStateFlow<State>(State.Idle)
    val state: StateFlow<State> = _state
    private var requestJob: Job? = null
    var conversation = emptyList<State.Answer>()
        private set
    val hasConversationContext: Boolean
        get() = conversation.isNotEmpty()

    // Hoisted into the ViewModel so the instance survives navigation and reset.
    // The embedded keyboard binds to this state once; recreating it (e.g. via
    // rememberTextFieldState) would leave the cached keyboard bound to a stale one.
    val questionState = TextFieldState()

    fun newQuestion() {
        conversation = emptyList()
        questionState.clearText()
        editQuestion()
    }

    fun followUp() {
        if (_state.value !is State.Answer) return
        questionState.clearText()
        editQuestion()
    }

    override fun onBackPressed(): Boolean {
        val answer = conversation.lastOrNull() ?: return false
        if (_state.value != State.Idle) return false
        questionState.clearText()
        _state.value = answer
        return true
    }

    fun editQuestion() {
        requestJob?.cancel()
        requestJob = null
        _state.value = State.Idle
    }

    fun ask() {
        val trimmed = questionState.text.toString().trim()
        if (_state.value != State.Idle || trimmed.isEmpty()) return
        submitQuestion(trimmed)
    }

    fun retry() {
        val error = _state.value as? State.Error ?: return
        val question = error.retryQuestion ?: return
        submitQuestion(question)
    }

    private fun submitQuestion(question: String) {
        val messages = conversation.flatMap { turn ->
            listOf(
                ClaudeMessage(role = "user", content = turn.question),
                ClaudeMessage(role = "assistant", content = turn.rawText),
            )
        } + ClaudeMessage(role = "user", content = question)
        _state.value = State.Loading(question)
        requestJob = viewModelScope.launch {
            val result = try {
                requestAnswer(question, messages)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                State.Error(e.message ?: "Unknown error")
            }
            ensureActive()
            if (result is State.Answer) {
                conversation = (conversation + result).takeLast(MAX_CONTEXT_TURNS)
            }
            _state.value = result
        }
    }

    private suspend fun requestAnswer(question: String, messages: List<ClaudeMessage>): State {
        val prefs = dataStore.data.first()
        val apiKey = prefs[AskClaudePreferences.ANTHROPIC_API_KEY]?.trim()
        if (apiKey.isNullOrEmpty()) {
            return State.Error("No API key set. Open Settings to add your Anthropic API key.")
        }

        val model = ClaudeModel.fromId(prefs[AskClaudePreferences.CLAUDE_MODEL])
        val request = ClaudeRequest(
            model = model.id,
            maxTokens = CLAUDE_MAX_TOKENS,
            messages = messages,
        )
        val response: HttpResponse = try {
            sendRequest?.let { return it(apiKey, request) }
            client.post(CLAUDE_MESSAGES_URL) {
                header("x-api-key", apiKey)
                header("anthropic-version", ANTHROPIC_VERSION)
                contentType(ContentType.Application.Json)
                setBody(request)
            }
        } catch (_: HttpRequestTimeoutException) {
            return State.Error("The request timed out. Check your connection and try again.", question)
        } catch (_: IOException) {
            return State.Error("Couldn't reach Claude. Check your connection and try again.", question)
        }

        if (!response.status.isSuccess()) {
            val error = runCatching { response.body<ClaudeErrorResponse>() }
                .getOrElse { if (it is CancellationException) throw it else null }
            return formatClaudeError(question, response.status.value, error)
        }

        val parsed: ClaudeResponse = response.body()
        return formatClaudeResponse(question = question, parsed = parsed)
    }

    override fun onCleared() {
        super.onCleared()
        client.close()
    }
}

@InitialScreen
class HomeScreen(sealedActivity: SealedLightActivity) :
    LightScreen<Unit, HomeScreenViewModel>(sealedActivity) {

    override val viewModelClass: Class<HomeScreenViewModel>
        get() = HomeScreenViewModel::class.java

    override fun createViewModel() = HomeScreenViewModel(lightContext.dataStore)

    @Composable
    override fun Content() {
        val themeColors by LightThemeController.colors.collectAsState()
        val state by viewModel.state.collectAsState()

        LightTheme(colors = themeColors) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(LightThemeTokens.colors.background),
            ) {
                when (val s = state) {
                    is HomeScreenViewModel.State.Idle -> QuestionInput()
                    is HomeScreenViewModel.State.Loading -> LoadingContent(s.question)

                    is HomeScreenViewModel.State.Answer -> AnswerContent(
                        question = s.question,
                        answer = s.displayText,
                    )

                    is HomeScreenViewModel.State.Error -> ErrorContent(s)
                }
            }
        }
    }

    @Composable
    private fun QuestionInput() {
        QuestionEditor(
            title = "Ask Claude",
            viewModel = viewModel,
            onSubmit = { viewModel.ask() },
            onBack = { goBack() },
            onSettings = { navigateTo(::SettingsScreen) },
        )
    }

    private fun openFollowUp() {
        viewModel.followUp()
        navigateTo({ FollowUpScreen(it, viewModel) })
    }

    private fun editCurrentQuestion() {
        viewModel.editQuestion()
        if (viewModel.hasConversationContext) {
            navigateTo({ FollowUpScreen(it, viewModel) })
        }
    }

    @Composable
    private fun LoadingContent(question: String) {
        Column(modifier = Modifier.fillMaxSize()) {
            LightTopBar(
                center = LightTopBarCenter.Text("Ask Claude"),
                modifier = Modifier.padding(bottom = 0.5f.gridUnitsAsDp()),
            )
            LightScrollView(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .padding(horizontal = 1f.gridUnitsAsDp()),
            ) {
                LightText(text = "Thinking…", variant = LightTextVariant.Copy)
                LightText(
                    text = question,
                    variant = LightTextVariant.Detail,
                    lighten = true,
                    modifier = Modifier.padding(top = 0.5f.gridUnitsAsDp()),
                )
            }
            LightBottomBar(
                items = listOf(LightBarButton.Text(text = "CANCEL", onClick = ::editCurrentQuestion)),
            )
        }
    }

    @Composable
    private fun AnswerContent(question: String, answer: String) {
        Column(modifier = Modifier.fillMaxSize()) {
            LightTopBar(
                center = LightTopBarCenter.Text("Ask Claude"),
                rightButton = LightBarButton.LightIcon(
                    icon = LightIcons.SETTINGS,
                    onClick = { navigateTo(::SettingsScreen) },
                    contentDescription = "Settings",
                ),
                modifier = Modifier.padding(bottom = 0.5f.gridUnitsAsDp()),
            )
            LightScrollView(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .padding(horizontal = 1f.gridUnitsAsDp()),
            ) {
                LightText(text = question, variant = LightTextVariant.Heading)
                LightText(
                    text = answer,
                    variant = LightTextVariant.Copy,
                    modifier = Modifier.padding(top = 1f.gridUnitsAsDp()),
                )
            }
            LightBottomBar(
                items = listOf(
                    LightBarButton.Text(
                        text = "VIEW CONVERSATION",
                        onClick = { navigateTo({ ConversationScreen(it, viewModel.conversation) }) },
                    ),
                ),
            )
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(4f.gridUnitsAsDp())
                    .padding(horizontal = 1f.gridUnitsAsDp()),
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                LightText(
                    text = "NEW QUESTION",
                    variant = LightTextVariant.Button,
                    modifier = Modifier.fillMaxHeight()
                        .lightClickable(role = Role.Button, onClick = viewModel::newQuestion)
                        .wrapContentHeight(),
                )
                LightText(
                    text = "FOLLOW UP",
                    variant = LightTextVariant.Button,
                    modifier = Modifier.fillMaxHeight()
                        .lightClickable(role = Role.Button, onClick = ::openFollowUp)
                        .wrapContentHeight(),
                )
            }
        }
    }

    @Composable
    private fun ErrorContent(error: HomeScreenViewModel.State.Error) {
        Column(modifier = Modifier.fillMaxSize()) {
            LightTopBar(
                center = LightTopBarCenter.Text("Ask Claude"),
                rightButton = LightBarButton.LightIcon(
                    icon = LightIcons.SETTINGS,
                    onClick = { navigateTo(::SettingsScreen) },
                    contentDescription = "Settings",
                ),
                modifier = Modifier.padding(bottom = 0.5f.gridUnitsAsDp()),
            )
            LightScrollView(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .padding(horizontal = 1f.gridUnitsAsDp()),
            ) {
                LightText(
                    text = error.message,
                    variant = LightTextVariant.Copy,
                    lighten = true,
                )
            }
            if (error.retryQuestion != null) {
                LightBottomBar(items = listOf(LightBarButton.Text(text = "RETRY", onClick = viewModel::retry)))
            }
            LightBottomBar(
                items = listOf(LightBarButton.Text(text = "EDIT QUESTION", onClick = ::editCurrentQuestion)),
            )
        }
    }
}

private class ConversationScreen(
    sealedActivity: SealedLightActivity,
    private val turns: List<HomeScreenViewModel.State.Answer>,
) : SimpleLightScreen<Unit>(sealedActivity) {
    @Composable
    override fun Content() {
        val themeColors by LightThemeController.colors.collectAsState()
        LightTheme(colors = themeColors) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .background(LightThemeTokens.colors.background),
            ) {
                LightTopBar(
                    leftButton = LightBarButton.LightIcon(
                        icon = LightIcons.BACK,
                        onClick = { goBack() },
                        contentDescription = "Back",
                    ),
                    center = LightTopBarCenter.Text("Conversation"),
                    modifier = Modifier.padding(bottom = 0.5f.gridUnitsAsDp()),
                )
                LightScrollView(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .padding(horizontal = 1f.gridUnitsAsDp()),
                ) {
                    turns.forEach { turn ->
                        LightText(text = turn.question, variant = LightTextVariant.Heading)
                        LightText(
                            text = turn.displayText,
                            variant = LightTextVariant.Copy,
                            modifier = Modifier.padding(
                                top = 1f.gridUnitsAsDp(),
                                bottom = 1.5f.gridUnitsAsDp(),
                            ),
                        )
                    }
                }
            }
        }
    }
}

private class FollowUpScreen(
    sealedActivity: SealedLightActivity,
    private val viewModel: HomeScreenViewModel,
) : SimpleLightScreen<Unit>(sealedActivity) {
    @Composable
    override fun Content() {
        val themeColors by LightThemeController.colors.collectAsState()
        LightTheme(colors = themeColors) {
            QuestionEditor(
                title = "Follow up",
                viewModel = viewModel,
                onSubmit = {
                    viewModel.ask()
                    if (viewModel.state.value != HomeScreenViewModel.State.Idle) goBack()
                },
                onBack = { goBack() },
                onSettings = { navigateTo(::SettingsScreen) },
            )
        }
    }

    override fun onScreenDestroy() {
        viewModel.onBackPressed()
    }
}

@Composable
private fun QuestionEditor(
    title: String,
    viewModel: HomeScreenViewModel,
    onSubmit: () -> Unit,
    onBack: () -> Unit,
    onSettings: () -> Unit,
) {
    LightTextInputEditor(
        title = title,
        state = viewModel.questionState,
        keyboardOptionsFlow = rememberKeyboardOptions(),
        submitLabel = "ASK",
        submitIcon = LightIcons.SEARCH,
        onSubmit = { onSubmit() },
        onBack = onBack,
        leftBottomBarItem = LightBarButton.LightIcon(
            icon = LightIcons.SETTINGS,
            onClick = onSettings,
            contentDescription = "Settings",
        ),
        modifier = Modifier.fillMaxSize(),
    )
}
