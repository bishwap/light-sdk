package com.thelightphone.sample

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.lifecycle.viewModelScope
import com.thelightphone.sdk.LightViewModel
import com.thelightphone.sdk.SimpleLightScreen
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class ConversationsUiState(
    val conversations: List<Conversation> = emptyList(),
    val status: String? = LOADING_MESSAGE,
    val query: String = "",
    val searching: Boolean = false,
    val refreshError: String? = null,
) {
    val title: String get() = if (query.isBlank()) "OpenBubbles" else "\"$query\""
}

internal const val LOADING_MESSAGE = "Loading conversations…"
internal const val NOT_CONFIGURED_MESSAGE =
    "Add your BlueBubbles server URL and password in settings."
internal const val REFRESH_FAILED_MESSAGE = "Couldn’t refresh. Try again."

class ConversationsViewModel internal constructor(
    dataStore: DataStore<Preferences>,
    private val fetchChats: (suspend (ServerCredentials) -> Result<List<Conversation>>)?,
) : LightViewModel<Unit>() {

    constructor(dataStore: DataStore<Preferences>) : this(dataStore, null)

    private val session = ServerSession(dataStore, viewModelScope)

    private val _uiState = MutableStateFlow(ConversationsUiState())
    val uiState: StateFlow<ConversationsUiState> = _uiState.asStateFlow()

    private val refreshRequests = MutableStateFlow(0)
    private var serverUrl: String? = null
    private var allConversations: List<Conversation>? = null

    init {
        viewModelScope.launch {
            var lastRefreshRequest = 0
            combine(session.settings.credentials.distinctUntilChanged(), refreshRequests, ::Pair)
                .collectLatest { (credentials, request) ->
                    if (serverUrl != credentials.serverUrl || !credentials.isConfigured) {
                        serverUrl = credentials.serverUrl
                        allConversations = null
                        _uiState.update {
                            it.copy(
                                conversations = emptyList(),
                                status = if (credentials.isConfigured) LOADING_MESSAGE else NOT_CONFIGURED_MESSAGE,
                                refreshError = null,
                            )
                        }
                    }
                    if (request == lastRefreshRequest) return@collectLatest
                    lastRefreshRequest = request
                    if (!credentials.isConfigured) return@collectLatest
                    if (allConversations == null) {
                        _uiState.update { it.copy(status = LOADING_MESSAGE) }
                    }
                    val result = fetchChats?.invoke(credentials) ?: session.client.fetchChats(credentials)
                    currentCoroutineContext().ensureActive()
                    result.onSuccess { chats ->
                        allConversations = chats
                        publish(clearRefreshError = true)
                    }.onFailure { error ->
                        _uiState.update {
                            if (allConversations == null) it.copy(status = error.userMessage())
                            else it.copy(refreshError = REFRESH_FAILED_MESSAGE)
                        }
                    }
                }
        }
        viewModelScope.launch {
            PushBus.incoming.collect { refresh() }
        }
    }

    override fun onScreenShow(screen: SimpleLightScreen<Unit>) {
        super.onScreenShow(screen)
        refresh()
    }

    override fun onBackPressed(): Boolean {
        if (_uiState.value.searching) {
            cancelSearch()
            return true
        }
        if (_uiState.value.query.isNotBlank()) {
            applySearch("")
            return true
        }
        return false
    }

    fun refresh() {
        refreshRequests.update { it + 1 }
    }

    fun startSearch() {
        _uiState.update { it.copy(searching = true) }
    }

    fun cancelSearch() {
        _uiState.update { it.copy(searching = false) }
    }

    fun clearSearch() {
        applySearch("")
    }

    fun applySearch(query: String) {
        _uiState.update { it.copy(query = query.trim(), searching = false) }
        publish()
    }

    private fun publish(clearRefreshError: Boolean = false) {
        val chats = allConversations ?: return
        val query = _uiState.value.query
        val filtered = if (query.isBlank()) {
            chats
        } else {
            chats.filter {
                it.title.contains(query, ignoreCase = true) ||
                    it.preview.contains(query, ignoreCase = true)
            }
        }
        _uiState.update {
            it.copy(
                conversations = filtered,
                refreshError = if (clearRefreshError) null else it.refreshError,
                status = when {
                    filtered.isNotEmpty() -> null
                    query.isNotBlank() -> "No conversations match \"$query\"."
                    else -> "No conversations yet."
                },
            )
        }
    }

    override fun onCleared() {
        super.onCleared()
        session.close()
    }
}
