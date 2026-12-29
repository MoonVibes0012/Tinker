package com.tinker.app.feature.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.tinker.app.data.prefs.PrefsStore
import com.tinker.app.data.prefs.TinkerPrefs
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import java.util.Locale

data class SettingsItem(val label: String, val value: String)

data class SettingsGroup(val title: String, val items: List<SettingsItem>)

data class SettingsUiState(val groups: List<SettingsGroup> = emptyList())

private fun TinkerPrefs.toUiState(): SettingsUiState = SettingsUiState(
    groups = listOf(
        SettingsGroup(
            title = "Appearance",
            items = listOf(
                SettingsItem("Theme", "Paper · Light"),
                SettingsItem("Mono font size", "$monoFontSizeSp dp"),
            ),
        ),
        SettingsGroup(
            title = "FastLog",
            items = listOf(
                SettingsItem("Buffer size", String.format(Locale.US, "%,d lines", bufferSizeLines)),
                SettingsItem("Last app", lastApp),
            ),
        ),
        SettingsGroup(
            title = "Rustify",
            items = listOf(
                SettingsItem("Blueprint template", blueprintTemplate),
            ),
        ),
        SettingsGroup(
            title = "About",
            items = listOf(
                SettingsItem("Version", "0.1.0-alpha"),
                SettingsItem("Made with", "Rust + Kotlin"),
            ),
        ),
    ),
)

/** rev A: nilai dibaca dari DataStore (read-only — belum ada aksi ubah). */
class SettingsViewModel(prefsStore: PrefsStore) : ViewModel() {

    val uiState: StateFlow<SettingsUiState> = prefsStore.prefs
        .map { it.toUiState() }
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5_000),
            initialValue = TinkerPrefs().toUiState(),
        )

    companion object {
        fun factory(prefsStore: PrefsStore): ViewModelProvider.Factory = viewModelFactory {
            initializer { SettingsViewModel(prefsStore) }
        }
    }
}
