package com.thelightphone.sample

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.lifecycle.viewModelScope
import com.thelightphone.sdk.LightScreen
import com.thelightphone.sdk.LightViewModel
import com.thelightphone.sdk.SealedLightActivity
import com.thelightphone.sdk.SimpleLightScreen
import com.thelightphone.sdk.rememberKeyboardOptions
import com.thelightphone.sdk.ui.LightBarButton
import com.thelightphone.sdk.ui.LightIcon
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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class SettingsUiState(
    val loaded: Boolean = false,
    val apiKey: String = "",
    val selectedModel: ClaudeModel = ClaudeModel.DEFAULT,
) {
    val hasApiKey: Boolean get() = apiKey.isNotBlank()
}

class SettingsViewModel(
    private val dataStore: DataStore<Preferences>,
) : LightViewModel<Unit>() {

    private val _uiState = MutableStateFlow(SettingsUiState())
    val uiState: StateFlow<SettingsUiState> = _uiState.asStateFlow()

    init {
        viewModelScope.launch {
            dataStore.data
                .catch { e ->
                    if (e is CancellationException) throw e
                    _uiState.update { it.copy(loaded = true) }
                }
                .collect { prefs ->
                    _uiState.value = SettingsUiState(
                        loaded = true,
                        apiKey = prefs[AskClaudePreferences.ANTHROPIC_API_KEY]?.trim().orEmpty(),
                        selectedModel = ClaudeModel.fromId(prefs[AskClaudePreferences.CLAUDE_MODEL]),
                    )
                }
        }
    }

    // Suspends until the write completes. The caller must await this before
    // navigating back, otherwise popping this screen cancels the caller's scope
    // and the DataStore write never lands.
    suspend fun saveApiKey(key: String) {
        val trimmed = key.trim()
        dataStore.edit { prefs ->
            if (trimmed.isEmpty()) {
                prefs.remove(AskClaudePreferences.ANTHROPIC_API_KEY)
            } else {
                prefs[AskClaudePreferences.ANTHROPIC_API_KEY] = trimmed
            }
        }
    }

    fun selectModel(model: ClaudeModel) {
        val previous = _uiState.value.selectedModel
        _uiState.update { it.copy(selectedModel = model) }
        viewModelScope.launch {
            runCatching {
                withContext(NonCancellable) {
                    dataStore.edit { prefs ->
                        prefs[AskClaudePreferences.CLAUDE_MODEL] = model.id
                    }
                }
            }.onFailure { e ->
                if (e is CancellationException) throw e
                _uiState.update { it.copy(selectedModel = previous) }
            }
        }
    }
}

class SettingsScreen(sealedActivity: SealedLightActivity) :
    LightScreen<Unit, SettingsViewModel>(sealedActivity) {

    override val viewModelClass: Class<SettingsViewModel>
        get() = SettingsViewModel::class.java

    override fun createViewModel() = SettingsViewModel(lightContext.dataStore)

    @Composable
    override fun Content() {
        val themeColors by LightThemeController.colors.collectAsState()
        val state by viewModel.uiState.collectAsState()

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
                    center = LightTopBarCenter.Text("Settings"),
                    modifier = Modifier.padding(bottom = 0.5f.gridUnitsAsDp()),
                )
                if (state.loaded) {
                    LightScrollView(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth()
                            .padding(horizontal = 1f.gridUnitsAsDp()),
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .lightClickable {
                                    navigateTo({ ApiKeyScreen(it, viewModel, state.apiKey) })
                                }
                                .padding(vertical = 0.5f.gridUnitsAsDp()),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Column(modifier = Modifier.weight(1f).padding(end = 1f.gridUnitsAsDp())) {
                                LightText(text = "API Key", variant = LightTextVariant.Heading)
                                LightText(
                                    text = if (state.hasApiKey) "Saved" else "Not set",
                                    variant = LightTextVariant.Detail,
                                    lighten = true,
                                )
                            }
                            LightIcon(
                                icon = LightIcons.ARROW_RIGHT,
                                contentDescription = "Edit API key",
                            )
                        }

                        LightText(
                            text = "Model",
                            variant = LightTextVariant.Heading,
                            modifier = Modifier.padding(
                                top = 1f.gridUnitsAsDp(),
                                bottom = 0.5f.gridUnitsAsDp(),
                            ),
                        )

                        ClaudeModel.entries.forEach { model ->
                            val selected = state.selectedModel == model
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .lightClickable { viewModel.selectModel(model) }
                                    .padding(vertical = 0.5f.gridUnitsAsDp()),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Column(modifier = Modifier.weight(1f).padding(end = 1f.gridUnitsAsDp())) {
                                    LightText(text = model.label, variant = LightTextVariant.Copy)
                                    LightText(
                                        text = model.description,
                                        variant = LightTextVariant.Detail,
                                        lighten = true,
                                    )
                                }
                                LightIcon(
                                    icon = if (selected) LightIcons.SELECT_ON else LightIcons.SELECT_OFF,
                                    contentDescription = if (selected) "Selected" else "Not selected",
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

private class ApiKeyScreen(
    sealedActivity: SealedLightActivity,
    private val viewModel: SettingsViewModel,
    private val initialKey: String,
) : SimpleLightScreen<Unit>(sealedActivity) {

    @Composable
    override fun Content() {
        val themeColors by LightThemeController.colors.collectAsState()
        val scope = rememberCoroutineScope()
        val textState = rememberTextFieldState(initialKey)
        val keyboardOptionsFlow = rememberKeyboardOptions()

        LightTheme(colors = themeColors) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(LightThemeTokens.colors.background),
            ) {
                LightTextInputEditor(
                    title = "Anthropic API Key",
                    state = textState,
                    keyboardOptionsFlow = keyboardOptionsFlow,
                    singleLine = true,
                    autoCapitalize = false,
                    password = true,
                    submitLabel = "SAVE",
                    submitIcon = LightIcons.TOGGLE_STATE_ON,
                    onSubmit = { result ->
                        scope.launch {
                            viewModel.saveApiKey(result.toString())
                            goBack()
                        }
                    },
                    onBack = { goBack() },
                    modifier = Modifier.fillMaxSize(),
                )
            }
        }
    }
}
