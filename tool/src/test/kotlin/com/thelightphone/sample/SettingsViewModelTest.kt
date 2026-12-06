package com.thelightphone.sample

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.preferencesOf
import androidx.lifecycle.ViewModelStore
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain

@OptIn(ExperimentalCoroutinesApi::class)
class SettingsViewModelTest {
    @Test
    fun modelFromIdFallsBackToDefaultForUnknownOrBlankValues() {
        assertEquals(ClaudeModel.DEFAULT, ClaudeModel.fromId(null))
        assertEquals(ClaudeModel.DEFAULT, ClaudeModel.fromId(""))
        assertEquals(ClaudeModel.DEFAULT, ClaudeModel.fromId("unknown-model"))
        assertEquals(ClaudeModel.SONNET, ClaudeModel.fromId(" ${ClaudeModel.SONNET.id} "))
        assertEquals(ClaudeModel.OPUS, ClaudeModel.fromId(ClaudeModel.OPUS.id))
    }

    @Test
    fun loadsSavedPreferencesAndUpdatesWhenModelOrKeyChanges() = runTest {
        val dataStore = InMemoryPreferencesDataStore(
            preferencesOf(
                AskClaudePreferences.ANTHROPIC_API_KEY to "  sk-ant-123  ",
                AskClaudePreferences.CLAUDE_MODEL to ClaudeModel.SONNET.id,
            ),
        )
        withViewModel(dataStore) { viewModel ->
            runCurrent()
            assertTrue(viewModel.uiState.value.loaded)
            assertTrue(viewModel.uiState.value.hasApiKey)
            assertEquals("sk-ant-123", viewModel.uiState.value.apiKey)
            assertEquals(ClaudeModel.SONNET, viewModel.uiState.value.selectedModel)

            viewModel.selectModel(ClaudeModel.OPUS)
            runCurrent()
            assertEquals(ClaudeModel.OPUS, viewModel.uiState.value.selectedModel)
            assertEquals(ClaudeModel.OPUS.id, dataStore.current[AskClaudePreferences.CLAUDE_MODEL])

            viewModel.saveApiKey("   ")
            runCurrent()
            assertFalse(viewModel.uiState.value.hasApiKey)
            assertNull(dataStore.current[AskClaudePreferences.ANTHROPIC_API_KEY])

            viewModel.saveApiKey(" sk-ant-new ")
            runCurrent()
            assertTrue(viewModel.uiState.value.hasApiKey)
            assertEquals("sk-ant-new", dataStore.current[AskClaudePreferences.ANTHROPIC_API_KEY])
        }
    }

    @Test
    fun failedModelWriteRevertsSelection() = runTest {
        val dataStore = InMemoryPreferencesDataStore(
            initial = emptyPreferences(),
            failWrites = true,
        )
        withViewModel(dataStore) { viewModel ->
            runCurrent()
            assertEquals(ClaudeModel.DEFAULT, viewModel.uiState.value.selectedModel)

            viewModel.selectModel(ClaudeModel.OPUS)
            runCurrent()
            assertEquals(ClaudeModel.DEFAULT, viewModel.uiState.value.selectedModel)
        }
    }

    private suspend fun TestScope.withViewModel(
        dataStore: DataStore<Preferences>,
        block: suspend (SettingsViewModel) -> Unit,
    ) {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        try {
            val viewModel = SettingsViewModel(dataStore)
            store.put("askClaudeSettings", viewModel)
            block(viewModel)
        } finally {
            store.clear()
            Dispatchers.resetMain()
        }
    }

    private class InMemoryPreferencesDataStore(
        initial: Preferences,
        private val failWrites: Boolean = false,
    ) : DataStore<Preferences> {
        private val state = MutableStateFlow(initial)
        override val data: Flow<Preferences> = state
        val current: Preferences get() = state.value

        override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences {
            if (failWrites) throw IOException("Disk full")
            val updated = transform(state.value)
            state.value = updated
            return updated
        }
    }
}
