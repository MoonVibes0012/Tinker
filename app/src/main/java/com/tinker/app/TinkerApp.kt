package com.tinker.app

import android.app.Application
import com.tinker.app.core.di.AppModule
import com.tinker.app.core.log.TinkerLog

class TinkerApp : Application() {
    override fun onCreate() {
        super.onCreate()
        // Panaskan dependency manual (DataStore) di awal proses.
        AppModule.prefsStore(this)
        TinkerLog.i("App", "TinkerApp onCreate")
    }
}
