package com.example.myapp

import android.content.Context
import com.tinker.modbridge.sdk.TinkerModBridge
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

/**
 * Contoh observer di app target: reaksi real-time terhadap toggle Modbridge.
 * Salin polanya ke ViewModel / Service Anda (butuh lifecycleScope / CoroutineScope).
 */
class ExampleModbridgeConsumer(private val context: Context) {

    data class EffectiveConfig(
        val verboseLog: Boolean = false,
        val fpsCap: Int = 60,
        val speed: Float = 1.0f,
        val mode: String = "normal",
    )

    /** Flow nilai efektif — berubah setiap overlay menulis toggle baru. */
    val config: Flow<EffectiveConfig> =
        TinkerModBridge.observe(context.contentResolver, context.packageName)
            .map { values ->
                EffectiveConfig(
                    verboseLog = values["debug_log"] as? Boolean ?: false,
                    fpsCap = (values["fps_cap"] as? Number)?.toInt() ?: 60,
                    speed = (values["speed"] as? Number)?.toFloat() ?: 1.0f,
                    mode = values["mode"] as? String ?: "normal",
                )
            }

    /*
     * Di Activity/ViewModel:
     *
     *   lifecycleScope.launch {
     *       consumer.config.collect { cfg ->
     *           logger.verbose = cfg.verboseLog
     *           renderer.fpsCap = cfg.fpsCap
     *           engine.timeScale = cfg.speed
     *           engine.mode = cfg.mode
     *       }
     *   }
     *
     * Tanpa collect/observe, nilai tersimpan tetapi app tidak bereaksi.
     */
}
