package com.tinker.app.core.di

import android.content.Context
import com.tinker.app.data.prefs.PrefsStore

/**
 * Manual constructor DI — rev A tidak memakai Hilt (jaga build tetap ringan).
 * Satu instance per proses; semua dependency dirakit di sini.
 */
object AppModule {

    @Volatile
    private var prefsStore: PrefsStore? = null

    fun prefsStore(context: Context): PrefsStore =
        prefsStore ?: synchronized(this) {
            prefsStore ?: PrefsStore(context.applicationContext).also { prefsStore = it }
        }
}
