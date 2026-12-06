package com.thelightphone.sample

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.style.TextAlign
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.lifecycle.viewModelScope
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
import com.thelightphone.sdk.ui.LocalExternalTextEntry
import com.thelightphone.sdk.ui.gridUnitsAsDp
import java.io.IOException
import java.time.Clock
import java.time.ZoneId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

sealed interface ReplySendState {
    data object Ready : ReplySendState
    data class Draft(val text: String) : ReplySendState
    data class Sending(val draft: String) : ReplySendState
    data class Failed(val draft: String) : ReplySendState
}

data class OlderPageCursor(val beforeMillis: Long, val limit: Int = MESSAGE_PAGE_SIZE)

data class ConversationUiState(
    val messages: List<Message> = emptyList(),
    val status: String? = "Loading messages…",
    val composing: Boolean = false,
    val reply: ReplySendState = ReplySendState.Ready,
    val nextOlderPage: OlderPageCursor? = null,
    val loadingOlder: Boolean = false,
    val olderLoadFailed: Boolean = false,
    val historyAnchorGuid: String? = null,
    val refreshError: String? = null,
) {
    val replyDraft: String
        get() = when (val reply = reply) {
            is ReplySendState.Draft -> reply.text
            is ReplySendState.Failed -> reply.draft
            else -> ""
        }

    internal fun applyLatestPage(page: List<Message>): ConversationUiState {
        val latestGuids = page.mapTo(mutableSetOf()) { it.guid }
        val overlapsHistory = historyAnchorGuid != null && messages.any { it.guid in latestGuids }
        val updated = if (overlapsHistory) {
            (page + messages).distinctBy { it.guid }.sortedBy { it.timestampMillis }
        } else {
            page.distinctBy { it.guid }
        }
        return copy(
            messages = updated,
            status = if (updated.isEmpty()) "No messages in this thread." else null,
            nextOlderPage = if (overlapsHistory) nextOlderPage else page.olderCursor(),
            olderLoadFailed = if (overlapsHistory) olderLoadFailed else false,
            historyAnchorGuid = if (overlapsHistory) historyAnchorGuid else null,
            refreshError = null,
        )
    }

    internal fun failRefresh(message: String): ConversationUiState =
        if (messages.isEmpty()) copy(status = message, refreshError = null)
        else copy(refreshError = REFRESH_FAILED_MESSAGE)

    internal fun startOlderLoad(): ConversationUiState =
        if (nextOlderPage == null || loadingOlder) this
        else copy(loadingOlder = true, olderLoadFailed = false)

    internal fun finishOlderLoad(result: Result<List<Message>>): ConversationUiState {
        if (!loadingOlder) return this
        val cursor = nextOlderPage ?: return copy(loadingOlder = false)
        return result.fold(
            onSuccess = { page ->
                val existingGuids = messages.mapTo(mutableSetOf()) { it.guid }
                val older = page.filter { existingGuids.add(it.guid) }
                copy(
                    messages = (older + messages).sortedBy { it.timestampMillis },
                    nextOlderPage = page.olderCursor(cursor),
                    loadingOlder = false,
                    historyAnchorGuid = historyAnchorGuid ?: messages.firstOrNull()?.guid,
                )
            },
            onFailure = { copy(loadingOlder = false, olderLoadFailed = true) },
        )
    }

    internal fun openComposer(): ConversationUiState =
        if (reply is ReplySendState.Sending || composing) this
        else copy(composing = true)

    internal fun closeComposer(draft: String): ConversationUiState {
        if (!composing) return this
        val savedReply = when {
            reply is ReplySendState.Failed -> ReplySendState.Failed(draft)
            draft.isNotEmpty() -> ReplySendState.Draft(draft)
            else -> ReplySendState.Ready
        }
        return copy(composing = false, reply = savedReply)
    }

    internal fun startSend(draft: String): ConversationUiState = when {
        !composing || reply is ReplySendState.Sending -> this
        draft.isBlank() -> this
        else -> copy(composing = false, reply = ReplySendState.Sending(draft))
    }

    internal fun finishSend(result: Result<Message>): ConversationUiState {
        val pendingReply = reply as? ReplySendState.Sending ?: return this
        return result.fold(
            onSuccess = { copy(messages = messages + it, status = null, reply = ReplySendState.Ready) },
            onFailure = { copy(reply = ReplySendState.Failed(pendingReply.draft)) },
        )
    }
}

private fun List<Message>.olderCursor(previous: OlderPageCursor? = null): OlderPageCursor? {
    if (size < (previous?.limit ?: MESSAGE_PAGE_SIZE)) return null

    // BlueBubbles serializes milliseconds but compares the underlying nanoseconds.
    val beforeMillis = minOf { it.timestampMillis } + 1
    if (previous == null || beforeMillis < previous.beforeMillis) return OlderPageCursor(beforeMillis)

    // Keep the boundary inclusive when a full page shares the same timestamp.
    val maxServerLimit = 1000
    return when {
        previous.limit < maxServerLimit -> previous.copy(limit = (previous.limit * 2).coerceAtMost(maxServerLimit))
        previous.beforeMillis > 1 -> OlderPageCursor(previous.beforeMillis - 1)
        else -> null
    }
}

internal class ReplyDrafts {
    private val drafts = mutableMapOf<String, ReplySendState>()
    private val pendingSends = mutableMapOf<String, Deferred<Result<Message>>>()

    @Synchronized
    fun clearIfServerChanged(previousUrl: String, newUrl: String) {
        if (previousUrl == newUrl) return
        drafts.clear()
        pendingSends.values.forEach { it.cancel() }
        pendingSends.clear()
    }

    @Synchronized
    fun restore(chatGuid: String): ConversationUiState =
        ConversationUiState(reply = drafts[chatGuid] ?: ReplySendState.Ready)

    @Synchronized
    fun pendingSend(chatGuid: String): Deferred<Result<Message>>? = pendingSends[chatGuid]

    @Synchronized
    fun closeComposer(chatGuid: String, state: ConversationUiState, draft: String): ConversationUiState =
        save(chatGuid, state, state.closeComposer(draft))

    @Synchronized
    fun startSend(
        scope: CoroutineScope,
        chatGuid: String,
        state: ConversationUiState,
        draft: String,
        send: suspend (String) -> Result<Message>,
    ): Pair<ConversationUiState, Deferred<Result<Message>>>? {
        if (chatGuid in pendingSends) return null
        val next = state.startSend(draft)
        if (next === state) return null
        val sending = next.reply as ReplySendState.Sending
        val request = scope.async(start = CoroutineStart.LAZY) {
            val result = send(sending.draft.trim())
            completePendingSend(chatGuid, next, result)
            result
        }
        save(chatGuid, state, next)
        pendingSends[chatGuid] = request
        return next to request
    }

    @Synchronized
    fun finishSend(
        chatGuid: String,
        state: ConversationUiState,
        result: Result<Message>,
    ): ConversationUiState = save(chatGuid, state, state.finishSend(result))

    @Synchronized
    private fun completePendingSend(chatGuid: String, state: ConversationUiState, result: Result<Message>) {
        if (drafts[chatGuid] !== state.reply) return
        pendingSends.remove(chatGuid)
        finishSend(chatGuid, state, result)
    }

    private fun save(
        chatGuid: String,
        state: ConversationUiState,
        updated: ConversationUiState,
    ): ConversationUiState {
        if (updated === state) return state
        when (val reply = updated.reply) {
            is ReplySendState.Draft, is ReplySendState.Failed, is ReplySendState.Sending -> drafts[chatGuid] = reply
            ReplySendState.Ready -> drafts.remove(chatGuid)
        }
        return updated
    }
}

internal val replyDrafts = ReplyDrafts()
private val replySendScope by lazy { CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate) }

class ConversationViewModel(
    dataStore: DataStore<Preferences>,
    private val conversation: Conversation,
) : LightViewModel<Unit>() {

    private val session = ServerSession(dataStore, viewModelScope)

    private val _uiState = MutableStateFlow(replyDrafts.restore(conversation.guid))
    val uiState: StateFlow<ConversationUiState> = _uiState.asStateFlow()
    private val historyRequests = Mutex()

    val title: String get() = conversation.title

    init {
        replyDrafts.pendingSend(conversation.guid)?.let(::watchSend)
        viewModelScope.launch {
            PushBus.incoming.collect { refresh() }
        }
    }

    override fun onScreenShow(screen: SimpleLightScreen<Unit>) {
        super.onScreenShow(screen)
        refresh()
    }

    fun refresh() {
        viewModelScope.launch {
            historyRequests.withLock {
                if (!session.awaitCredentials().isConfigured) {
                    _uiState.update { it.failRefresh(NOT_CONFIGURED_MESSAGE) }
                    return@withLock
                }
                session.client.fetchMessages(conversation.guid)
                    .onSuccess { page -> _uiState.update { it.applyLatestPage(page) } }
                    .onFailure { error -> _uiState.update { it.failRefresh(error.userMessage()) } }
            }
        }
    }

    fun loadOlder() {
        val current = _uiState.value
        val loading = current.startOlderLoad()
        if (current === loading) return
        _uiState.value = loading
        viewModelScope.launch {
            historyRequests.withLock {
                val cursor = _uiState.value.nextOlderPage
                val result = try {
                    when {
                        cursor == null -> Result.success(emptyList())
                        !session.awaitCredentials().isConfigured ->
                            Result.failure(BlueBubblesException(NOT_CONFIGURED_MESSAGE))
                        else -> session.client.fetchMessages(conversation.guid, cursor.beforeMillis, cursor.limit)
                    }
                } catch (error: IOException) {
                    Result.failure(error)
                }
                _uiState.update { it.finishOlderLoad(result) }
            }
        }
    }

    fun openComposer(): Boolean {
        val current = _uiState.value
        val next = current.openComposer()
        if (next === current) return false
        _uiState.value = next
        return true
    }

    fun closeComposer(draft: String) {
        _uiState.value = replyDrafts.closeComposer(conversation.guid, _uiState.value, draft)
    }

    fun send(text: String) {
        val (next, request) = replyDrafts.startSend(
            replySendScope, conversation.guid, _uiState.value, text, ::sendReply,
        ) ?: return
        _uiState.value = next
        request.start()
        watchSend(request)
    }

    private fun watchSend(request: Deferred<Result<Message>>) {
        viewModelScope.launch {
            val result = request.await()
            _uiState.update { it.finishSend(result) }
            if (result.isSuccess) refresh()
        }
    }

    private suspend fun sendReply(text: String): Result<Message> = try {
        val credentials = session.awaitCredentials()
        if (!credentials.isConfigured) {
            Result.failure(BlueBubblesException(NOT_CONFIGURED_MESSAGE))
        } else {
            val client = BlueBubblesClient { credentials }
            try {
                client.sendMessage(conversation.guid, text)
            } finally {
                client.close()
            }
        }
    } catch (error: CancellationException) {
        throw error
    } catch (error: Exception) {
        Result.failure(error)
    }

    override fun onCleared() {
        super.onCleared()
        session.close()
    }
}

class ConversationScreen(
    sealedActivity: SealedLightActivity,
    private val conversation: Conversation,
) : LightScreen<Unit, ConversationViewModel>(sealedActivity) {

    override val viewModelClass: Class<ConversationViewModel>
        get() = ConversationViewModel::class.java

    override fun createViewModel() = ConversationViewModel(lightContext.dataStore, conversation)

    @Composable
    override fun Content() {
        val themeColors by LightThemeController.colors.collectAsState()
        val state by viewModel.uiState.collectAsState()

        LightTheme(colors = themeColors) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(LightThemeTokens.colors.background),
            ) {
                ThreadContent(state)
            }
        }
    }

    private fun openComposer() {
        if (viewModel.openComposer()) navigateTo({ ReplyComposerScreen(it, viewModel) })
    }

    @Composable
    private fun ThreadContent(state: ConversationUiState) {
        val locale = LocalConfiguration.current.locales[0]
        val zone = ZoneId.systemDefault()
        val timestampFormatter = remember(locale, zone) { MessageTimestampFormatter(locale, Clock.system(zone)) }
        val scrollState = rememberScrollState()
        val anchorIndex = state.messages.indexOfFirst { it.guid == state.historyAnchorGuid }
            .coerceAtLeast(0)
        var measuredOlderHeight by remember { mutableIntStateOf(0) }
        var appliedOlderHeight by remember { mutableIntStateOf(0) }
        LaunchedEffect(state.messages.lastOrNull()?.guid) {
            scrollState.scrollTo(Int.MAX_VALUE)
        }
        LaunchedEffect(measuredOlderHeight, state.historyAnchorGuid) {
            val heightDelta = measuredOlderHeight - appliedOlderHeight
            if (state.historyAnchorGuid != null && heightDelta != 0) {
                scrollState.dispatchRawDelta(heightDelta.toFloat())
            }
            appliedOlderHeight = measuredOlderHeight
        }

        Column(modifier = Modifier.fillMaxSize()) {
            LightTopBar(
                leftButton = LightBarButton.LightIcon(
                    icon = LightIcons.BACK,
                    onClick = { goBack() },
                ),
                center = LightTopBarCenter.Text(viewModel.title),
                modifier = Modifier.padding(bottom = 1f.gridUnitsAsDp()),
            )

            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .padding(horizontal = 1f.gridUnitsAsDp()),
            ) {
                if (state.messages.isEmpty() && state.status != null) {
                    Box(
                        modifier = Modifier.fillMaxSize(),
                        contentAlignment = Alignment.Center,
                    ) {
                        LightText(
                            text = state.status,
                            variant = LightTextVariant.Copy,
                            lighten = true,
                            align = TextAlign.Center,
                        )
                    }
                } else {
                    LightScrollView(
                        modifier = Modifier.fillMaxSize(),
                        scrollState = scrollState,
                    ) {
                        Column(
                            modifier = Modifier.layout { measurable, constraints ->
                                val messages = measurable.measure(constraints)
                                layout(messages.width, messages.height) {
                                    val pendingOffset = if (state.historyAnchorGuid == null) 0
                                    else measuredOlderHeight - appliedOlderHeight
                                    messages.placeRelative(0, -pendingOffset)
                                }
                            },
                        ) {
                            Column(modifier = Modifier.onSizeChanged { measuredOlderHeight = it.height }) {
                                state.messages.take(anchorIndex).forEach {
                                    MessageBubble(it, timestampFormatter.format(it.timestampMillis))
                                }
                            }
                            state.messages.drop(anchorIndex).forEach {
                                MessageBubble(it, timestampFormatter.format(it.timestampMillis))
                            }
                        }
                    }
                }
            }

            state.refreshError?.let { RefreshError(it) }

            val replyStatus = when (state.reply) {
                ReplySendState.Ready -> null
                is ReplySendState.Draft -> "Unsent reply"
                is ReplySendState.Sending -> "Sending…"
                is ReplySendState.Failed -> "Couldn’t confirm your reply was sent."
            }
            if (replyStatus != null) {
                LightText(
                    text = replyStatus,
                    variant = LightTextVariant.Detail,
                    modifier = Modifier.padding(horizontal = 1f.gridUnitsAsDp()),
                    maxLines = 3,
                )
            }

            val composerButton = if (state.reply is ReplySendState.Failed || state.reply is ReplySendState.Draft) {
                LightBarButton.Text(text = "EDIT REPLY", onClick = ::openComposer)
            } else {
                LightBarButton.LightIcon(
                    icon = LightIcons.COMPOSE_MESSAGE,
                    onClick = ::openComposer,
                    enabled = state.reply !is ReplySendState.Sending,
                )
            }
            val historyButtonLabel = when {
                state.loadingOlder -> "LOADING…"
                state.olderLoadFailed && state.nextOlderPage != null -> "RETRY OLDER"
                state.nextOlderPage != null -> "LOAD OLDER"
                state.historyAnchorGuid != null -> "START OF THREAD"
                else -> null
            }
            LightBottomBar(
                items = buildList {
                    add(
                        LightBarButton.LightIcon(
                            icon = LightIcons.REFRESH,
                            onClick = viewModel::refresh,
                        ),
                    )
                    historyButtonLabel?.let { label ->
                        add(
                            LightBarButton.Text(
                                text = label,
                                enabled = !state.loadingOlder && state.nextOlderPage != null,
                                onClick = viewModel::loadOlder,
                            ),
                        )
                    }
                    add(composerButton)
                },
            )
        }
    }
}

private class ReplyComposerScreen(
    sealedActivity: SealedLightActivity,
    private val thread: ConversationViewModel,
) : SimpleLightScreen<Unit>(sealedActivity) {
    private val draft = thread.uiState.value.replyDraft
    private val composerState = TextFieldState(draft, TextRange(draft.length))

    override fun onScreenDestroy() {
        thread.closeComposer(composerState.text.toString())
    }

    @Composable
    override fun Content() {
        val themeColors by LightThemeController.colors.collectAsState()
        val keyboardOptions = rememberKeyboardOptions()

        LightTheme(colors = themeColors) {
            // The external keyboard doesn't return unsaved text when backed out of.
            CompositionLocalProvider(LocalExternalTextEntry provides null) {
                LightTextInputEditor(
                    title = thread.title,
                    state = composerState,
                    keyboardOptionsFlow = keyboardOptions,
                    submitIcon = LightIcons.SEND,
                    onSubmit = {
                        thread.send(it.toString())
                        goBack()
                    },
                    onBack = { goBack() },
                    modifier = Modifier.fillMaxSize(),
                )
            }
        }
    }
}

@Composable
private fun MessageBubble(message: Message, timestamp: String?) {
    val alignment = if (message.isFromMe) TextAlign.End else TextAlign.Start
    val sender = message.sender.ifBlank { "Unknown" }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 0.5f.gridUnitsAsDp()),
    ) {
        LightText(
            text = if (timestamp == null) sender else "$sender · $timestamp",
            variant = LightTextVariant.Detail,
            lighten = true,
            align = alignment,
            modifier = Modifier.fillMaxWidth(),
        )
        LightText(
            text = message.body.ifBlank { "(empty message)" },
            variant = LightTextVariant.Copy,
            align = alignment,
            modifier = Modifier.fillMaxWidth(),
        )
    }
}
