package com.thelightphone.sample

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.clearText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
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
import com.thelightphone.sdk.ui.LightFullscreenModal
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
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

sealed interface NewConversationStep {
    data object Address : NewConversationStep
    data class Body(val address: String) : NewConversationStep
    data object Sending : NewConversationStep
    data class Failed(val address: String, val message: String) : NewConversationStep
    data class Sent(val address: String) : NewConversationStep
}

data class NewConversationUiState(
    val step: NewConversationStep = NewConversationStep.Address,
    val editorSession: Int = 0,
)

class NewConversationViewModel internal constructor(
    dataStore: DataStore<Preferences>,
    startChat: (suspend (address: String, text: String) -> Result<String>)?,
) : LightViewModel<Unit>() {

    constructor(dataStore: DataStore<Preferences>) : this(dataStore, null)

    private val session = ServerSession(dataStore, viewModelScope)
    private val sendNewChat = startChat ?: session.client::startChat

    private val _uiState = MutableStateFlow(NewConversationUiState())
    val uiState: StateFlow<NewConversationUiState> = _uiState.asStateFlow()
    val messageDraft = TextFieldState()

    fun submitAddress(address: String) {
        val trimmed = address.trim()
        if (trimmed.isEmpty()) return
        messageDraft.clearText()
        _uiState.update {
            it.copy(step = NewConversationStep.Body(trimmed), editorSession = it.editorSession + 1)
        }
    }

    fun submitBody() {
        val step = _uiState.value.step
        if (step !is NewConversationStep.Body) return
        val text = messageDraft.text.toString().trim()
        if (text.isEmpty()) return
        _uiState.update { it.copy(step = NewConversationStep.Sending) }
        viewModelScope.launch {
            if (!session.awaitCredentials().isConfigured) {
                _uiState.update { state ->
                    state.copy(step = NewConversationStep.Failed(step.address, NOT_CONFIGURED_MESSAGE))
                }
                return@launch
            }
            sendNewChat(step.address, text)
                .onSuccess {
                    _uiState.update { state ->
                        state.copy(step = NewConversationStep.Sent(step.address))
                    }
                }
                .onFailure { error ->
                    _uiState.update { state ->
                        state.copy(step = NewConversationStep.Failed(step.address, error.userMessage()))
                    }
                }
        }
    }

    fun editMessage() {
        _uiState.update { state ->
            val failed = state.step as? NewConversationStep.Failed ?: return@update state
            state.copy(step = NewConversationStep.Body(failed.address))
        }
    }

    fun backToAddress() {
        _uiState.update {
            it.copy(step = NewConversationStep.Address, editorSession = it.editorSession + 1)
        }
    }

    override fun onCleared() {
        super.onCleared()
        session.close()
    }
}

class NewConversationScreen(sealedActivity: SealedLightActivity) :
    LightScreen<Unit, NewConversationViewModel>(sealedActivity) {

    override val viewModelClass: Class<NewConversationViewModel>
        get() = NewConversationViewModel::class.java

    override fun createViewModel() = NewConversationViewModel(lightContext.dataStore)

    @Composable
    override fun Content() {
        val themeColors by LightThemeController.colors.collectAsState()
        val state by viewModel.uiState.collectAsState()
        val keyboardOptions = rememberKeyboardOptions()

        LightTheme(colors = themeColors) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(LightThemeTokens.colors.background),
                contentAlignment = Alignment.Center,
            ) {
                when (val step = state.step) {
                    is NewConversationStep.Address -> RecipientOptions()

                    is NewConversationStep.Body -> LightTextInputEditor(
                        title = step.address,
                        state = viewModel.messageDraft,
                        editorKey = "body-${state.editorSession}",
                        keyboardOptionsFlow = keyboardOptions,
                        submitIcon = LightIcons.SEND,
                        onSubmit = { viewModel.submitBody() },
                        onBack = viewModel::backToAddress,
                        modifier = Modifier.fillMaxSize(),
                    )

                    is NewConversationStep.Sending -> LightText(
                        text = "Sending…",
                        variant = LightTextVariant.Copy,
                        align = TextAlign.Center,
                    )

                    is NewConversationStep.Sent -> LightFullscreenModal(
                        message = "Message sent to ${step.address}.",
                        onClose = { goBack() },
                    )

                    is NewConversationStep.Failed -> Column(modifier = Modifier.fillMaxSize()) {
                        LightScrollView(
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxWidth()
                                .padding(1f.gridUnitsAsDp()),
                        ) {
                            LightText(
                                text = "Couldn’t confirm your message was sent.",
                                variant = LightTextVariant.Heading,
                                modifier = Modifier.padding(bottom = 1f.gridUnitsAsDp()),
                            )
                            LightText(text = step.message, variant = LightTextVariant.Copy)
                        }
                        LightBottomBar(
                            items = listOf(LightBarButton.Text(text = "EDIT MESSAGE", onClick = viewModel::editMessage)),
                        )
                    }
                }
            }
        }
    }
    @Composable
    private fun RecipientOptions() {
        Column(modifier = Modifier.fillMaxSize()) {
            LightTopBar(
                leftButton = LightBarButton.LightIcon(icon = LightIcons.BACK, onClick = { goBack() }),
                center = LightTopBarCenter.Text("To"),
                modifier = Modifier.padding(bottom = 1f.gridUnitsAsDp()),
            )
            LightScrollView(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 1f.gridUnitsAsDp()),
            ) {
                RecipientRow("Enter phone or email", onClick = ::enterManually)
                RecipientRow("Choose contact", onClick = ::chooseContact)
            }
        }
    }

    private fun enterManually() {
        navigateTo(::ManualRecipientScreen, viewModel::submitAddress)
    }

    private fun chooseContact() {
        navigateTo(::ContactPickerScreen) { choice ->
            when (choice) {
                ContactPickerResult.Manual -> enterManually()
                is ContactPickerResult.Address -> viewModel.submitAddress(choice.value)
            }
        }
    }
}

private class ManualRecipientScreen(sealedActivity: SealedLightActivity) :
    SimpleLightScreen<String>(sealedActivity) {

    @Composable
    override fun Content() {
        val themeColors by LightThemeController.colors.collectAsState()
        val keyboardOptions = rememberKeyboardOptions()
        val addressDraft = remember { TextFieldState() }
        LightTheme(colors = themeColors) {
            LightTextInputEditor(
                title = "To",
                state = addressDraft,
                keyboardOptionsFlow = keyboardOptions,
                singleLine = true,
                autoCapitalize = false,
                submitLabel = "NEXT",
                onSubmit = { if (it.isNotBlank()) goBack(it.toString()) },
                onBack = { goBack() },
                modifier = Modifier.fillMaxSize(),
            )
        }
    }
}
