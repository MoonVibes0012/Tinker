package com.tinker.app

import android.app.Application
import com.tinker.app.core.di.AppModule
import com.tinker.app.core.log.TinkerLog
import com.tinker.app.modbridge.ModbridgeSelf

class TinkerApp : Application() {
    override fun onCreate() {
        super.onCreate()
        // Panaskan dependency manual (DataStore) di awal proses.
        AppModule.prefsStore(this)
        // Rev G: muat self-provider Modbridge (verbose_log + fastlog_mono_dp).
        ModbridgeSelf.attach(this)
        TinkerLog.i("App", "TinkerApp onCreate")
    }
}
