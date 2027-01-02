package com.tinker.app.feature.modmenu

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.first

private val Context.modOverlayDataStore: DataStore<Preferences> by preferencesDataStore(name = "modmenu_overlay")

/**
 * Posisi floating button overlay (x, y) — disimpan di DataStore
 * `modmenu_overlay` dengan key `modmenu_overlay_x` / `modmenu_overlay_y`,
 * dipulihkan saat service start.
 */
class ModOverlayPositionStore(context: Context) {
    private val appContext = context.applicationContext

    suspend fun load(): Pair<Int, Int>? {
        val prefs = appContext.modOverlayDataStore.data.first()
        val x = prefs[X_KEY] ?: return null
        val y = prefs[Y_KEY] ?: return null
        return x to y
    }

    suspend fun save(x: Int, y: Int) {
        appContext.modOverlayDataStore.edit { prefs ->
            prefs[X_KEY] = x
            prefs[Y_KEY] = y
        }
    }

    companion object {
        val X_KEY = intPreferencesKey("modmenu_overlay_x")
        val Y_KEY = intPreferencesKey("modmenu_overlay_y")
    }
}
