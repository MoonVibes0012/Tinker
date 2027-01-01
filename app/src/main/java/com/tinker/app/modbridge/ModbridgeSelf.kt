package com.tinker.app.modbridge

import android.content.Context
import android.content.SharedPreferences
import com.tinker.app.core.log.TinkerLog
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Self-provider Tinker (demo Modbridge): 2 toggle yang BENAR-BENAR memengaruhi
 * Tinker sendiri.
 *
 * - `verbose_log` (bool, default false) → [TinkerLog.v] ikut mencatat event detail.
 * - `fastlog_mono_dp` (int 10..18, default 13) → ukuran font mono daftar log FastLog.
 *
 * Nilai disimpan di SharedPreferences (`tinker_modbridge`) lewat [ModbridgeEngine]
 * yang thread-safe. [overrides] adalah StateFlow override tersimpan (tanpa default):
 * `fastlog_mono_dp` null berarti belum pernah di-set lewat provider → konsumen
 * memakai fallback DataStore/Settings (`monoFontSizeSp`).
 */
object ModbridgeSelf {
    const val NAME = "Tinker"
    const val TOGGLE_VERBOSE_LOG = "verbose_log"
    const val TOGGLE_FASTLOG_MONO_DP = "fastlog_mono_dp"
    const val MIN_MONO_DP = 10
    const val MAX_MONO_DP = 18
    const val DEFAULT_MONO_DP = 13
    const val PREFS_NAME = "tinker_modbridge"

    /**
     * Ukuran font mono efektif untuk daftar log FastLog: override `fastlog_mono_dp`
     * dari provider bila ada (di-clamp 10..18), kalau belum pernah di-set pakai
     * fallback Settings/DataStore (`monoFontSizeSp`).
     */
    fun resolveFastLogMonoDp(overrides: Map<String, ModValue>, fallbackSp: Int): Int {
        val value = (overrides[TOGGLE_FASTLOG_MONO_DP] as? ModValue.IntValue)?.value ?: return fallbackSp
        return value.coerceIn(MIN_MONO_DP, MAX_MONO_DP)
    }

    /** Schema self-provider — harus identik dengan meta-data manifest. */
    val schema: ModbridgeSchema = ModbridgeSchema(
        version = ModbridgeSchema.VERSION,
        name = NAME,
        toggles = listOf(
            ModToggle(
                id = TOGGLE_VERBOSE_LOG,
                type = ModToggleType.BOOL,
                label = "Verbose log",
                defaultValue = ModValue.BoolValue(false),
            ),
            ModToggle(
                id = TOGGLE_FASTLOG_MONO_DP,
                type = ModToggleType.INT,
                label = "FastLog mono font (dp)",
                defaultValue = ModValue.IntValue(DEFAULT_MONO_DP),
                min = MIN_MONO_DP.toDouble(),
                max = MAX_MONO_DP.toDouble(),
            ),
        ),
    )

    /** JSON schema yang juga ditulis di `<meta-data com.tinker.modbridge.schema>`. */
    val schemaJson: String = ModbridgeJson.schemaToJson(schema)

    private val _overrides = MutableStateFlow<Map<String, ModValue>>(emptyMap())

    /** Override tersimpan (hanya yang valid). Kosong = belum ada yang di-set. */
    val overrides: StateFlow<Map<String, ModValue>> = _overrides.asStateFlow()

    @Volatile
    private var engine: ModbridgeEngine? = null

    /** Engine proses-tunggal; membuat store SharedPreferences + memuat nilai tersimpan. */
    fun engine(context: Context): ModbridgeEngine {
        engine?.let { return it }
        return synchronized(this) {
            engine ?: buildEngine(context.applicationContext).also { engine = it }
        }
    }

    /** Dipanggil TinkerApp.onCreate: muat override tersimpan + aktifkan verbose bila perlu. */
    fun attach(context: Context) {
        engine(context)
    }

    private fun buildEngine(app: Context): ModbridgeEngine {
        val prefs: SharedPreferences = app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return createEngine(SharedPrefsModbridgeStore(prefs))
    }

    /** Rakit engine self-provider dengan store apa pun (SharedPreferences / in-memory tes). */
    internal fun createEngine(store: ModbridgeValueStore): ModbridgeEngine {
        val built = ModbridgeEngine(
            schema = schema,
            store = store,
            onChanged = { id, value ->
                _overrides.value = _overrides.value + (id to value)
                if (id == TOGGLE_VERBOSE_LOG && value is ModValue.BoolValue) {
                    TinkerLog.setVerbose(value.value)
                }
                TinkerLog.v("Modbridge", "set $id=${value.toJsonAny()}")
            },
        )
        applyStored(built.storedOverrides())
        return built
    }

    private fun applyStored(stored: Map<String, ModValue>) {
        _overrides.value = stored
        (stored[TOGGLE_VERBOSE_LOG] as? ModValue.BoolValue)?.let { TinkerLog.setVerbose(it.value) }
    }

    /** Verbose aktif? Default false. */
    fun isVerbose(): Boolean =
        (_overrides.value[TOGGLE_VERBOSE_LOG] as? ModValue.BoolValue)?.value ?: false

    /** Ukuran font mono FastLog dari provider, atau null bila belum di-set (pakai fallback). */
    fun monoDp(): Int? = (_overrides.value[TOGGLE_FASTLOG_MONO_DP] as? ModValue.IntValue)?.value

    /** Nilai efektif self-provider (default + override). */
    fun effectiveValues(): Map<String, ModValue> = schema.merge(_overrides.value)

    /** Reset state proses (khusus unit test JVM). */
    internal fun resetForTest() {
        synchronized(this) { engine = null }
        _overrides.value = emptyMap()
        TinkerLog.setVerbose(false)
    }

    /** Set engine khusus test (mis. dengan store in-memory). */
    internal fun installEngineForTest(testEngine: ModbridgeEngine) {
        synchronized(this) { engine = testEngine }
        applyStored(testEngine.storedOverrides())
    }
}

/** Store SharedPreferences sinkron: `commit()` supaya nilai sudah tersimpan saat update kembali. */
class SharedPrefsModbridgeStore(private val prefs: SharedPreferences) : ModbridgeValueStore {
    override fun get(key: String): String? = prefs.getString(key, null)

    override fun put(key: String, value: String) {
        prefs.edit().putString(key, value).commit()
    }
}
