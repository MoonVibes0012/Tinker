package com.tinker.app.data.prefs

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

private val Context.tinkerDataStore: DataStore<Preferences> by preferencesDataStore(name = "tinker_prefs")

/** Preferensi lokal (offline-first, tanpa backend). */
data class TinkerPrefs(
    val monoFontSizeSp: Int = DEFAULT_MONO_FONT_SIZE_SP,
    val bufferSizeLines: Int = DEFAULT_BUFFER_SIZE_LINES,
    val blueprintTemplate: String = DEFAULT_BLUEPRINT_TEMPLATE,
    val lastApp: String = DEFAULT_LAST_APP,
) {
    companion object {
        const val DEFAULT_MONO_FONT_SIZE_SP = 13
        const val DEFAULT_BUFFER_SIZE_LINES = 100_000
        const val DEFAULT_BLUEPRINT_TEMPLATE = "cargo-apk"
        const val DEFAULT_LAST_APP = "—"
    }
}

/** Wrapper DataStore untuk preferensi Tinker. */
class PrefsStore(private val context: Context) {

    val prefs: Flow<TinkerPrefs> = context.tinkerDataStore.data.map { p ->
        TinkerPrefs(
            monoFontSizeSp = p[Keys.MONO_FONT_SIZE] ?: TinkerPrefs.DEFAULT_MONO_FONT_SIZE_SP,
            bufferSizeLines = p[Keys.BUFFER_SIZE] ?: TinkerPrefs.DEFAULT_BUFFER_SIZE_LINES,
            blueprintTemplate = p[Keys.BLUEPRINT_TEMPLATE] ?: TinkerPrefs.DEFAULT_BLUEPRINT_TEMPLATE,
            lastApp = p[Keys.LAST_APP] ?: TinkerPrefs.DEFAULT_LAST_APP,
        )
    }

    suspend fun setMonoFontSize(sp: Int) {
        context.tinkerDataStore.edit { it[Keys.MONO_FONT_SIZE] = sp }
    }

    suspend fun setBufferSize(lines: Int) {
        context.tinkerDataStore.edit { it[Keys.BUFFER_SIZE] = lines }
    }

    suspend fun setBlueprintTemplate(template: String) {
        context.tinkerDataStore.edit { it[Keys.BLUEPRINT_TEMPLATE] = template }
    }

    suspend fun setLastApp(app: String) {
        context.tinkerDataStore.edit { it[Keys.LAST_APP] = app }
    }

    private object Keys {
        val MONO_FONT_SIZE = intPreferencesKey("mono_font_size_sp")
        val BUFFER_SIZE = intPreferencesKey("buffer_size_lines")
        val BLUEPRINT_TEMPLATE = stringPreferencesKey("blueprint_template")
        val LAST_APP = stringPreferencesKey("last_app")
    }
}
