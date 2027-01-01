package com.tinker.app.feature.modmenu

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.CompoundButton
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.core.content.res.ResourcesCompat
import com.tinker.app.R
import com.tinker.app.modbridge.ModToggle
import com.tinker.app.modbridge.ModToggleType
import com.tinker.app.modbridge.ModValue
import com.tinker.app.modbridge.ModbridgeSchema
import java.util.Locale
import kotlin.math.roundToInt

/** Palet panel overlay (view-based, mirror token Tinker: paper/ink/accent/line/muted). */
private object ModOverlayColors {
    val Paper = 0xFFFBF8F3.toInt()
    val Paper2 = 0xFFF4EEE4.toInt()
    val Ink = 0xFF1F2933.toInt()
    val Accent = 0xFFE76F51.toInt()
    val Muted = 0xFF8C99A6.toInt()
    val Line = 0xFFE7E1D8.toInt()
    val Error = 0xFFB3261E.toInt()
}

/**
 * Panel overlay Mod Menu (view-based, dibangun programatik di dalam service):
 * card paper radius 20dp + border 1dp line, header Fraunces
 * "Mod Menu · <target>", daftar toggle sesuai schema (bool Switch, int/float
 * slider + label, enum chip), tombol "Sembunyikan" + "Tutup menu", dan baris
 * error inline untuk revert.
 *
 * Panel TIDAK menulis provider sendiri: setiap perubahan memanggil [onSet];
 * service yang melakukan `ContentResolver.update` di coroutine IO dan
 * memanggil [setValue] untuk revert bila gagal.
 */
class ModOverlayPanel(
    private val context: Context,
    targetLabel: String,
    private val schema: ModbridgeSchema,
    initialValues: Map<String, ModValue>,
    private val onSet: (String, ModValue) -> Unit,
    onHide: () -> Unit,
    onClose: () -> Unit,
    maxContentHeightPx: Int,
) {
    private val density = context.resources.displayMetrics.density
    private val values = HashMap<String, ModValue>(initialValues)
    private val setters = HashMap<String, (ModValue) -> Unit>()
    private val errorView: TextView
    val view: View

    init {
        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = ContextCompat.getDrawable(context, R.drawable.bg_mod_panel)
            setPadding(dp(16), dp(14), dp(16), dp(12))
            elevation = 0f
        }

        val title = TextView(context).apply {
            text = "Mod Menu · $targetLabel"
            setTextColor(ModOverlayColors.Ink)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
            font(R.font.fraunces)?.let { typeface = it }
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        root.addView(title)

        val subtitle = TextView(context).apply {
            text = "Perubahan dikirim langsung ke app target"
            setTextColor(ModOverlayColors.Muted)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            font(R.font.inter)?.let { typeface = it }
        }
        root.addView(subtitle, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(2)
        })

        val list = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        schema.toggles.forEach { toggle -> list.addView(buildToggle(toggle)) }
        val scroll = MaxHeightScrollView(context, maxContentHeightPx).apply {
            isFillViewport = false
            isVerticalScrollBarEnabled = true
            addView(list)
        }
        root.addView(
            scroll,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(10)
            },
        )

        errorView = TextView(context).apply {
            setTextColor(ModOverlayColors.Error)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            font(R.font.inter)?.let { typeface = it }
            visibility = View.GONE
            setPadding(0, dp(8), 0, 0)
        }
        root.addView(errorView)

        val buttons = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val hideButton = actionButton("Sembunyikan", R.drawable.ic_mod_eye_off) { onHide() }
        val closeButton = actionButton("Tutup menu", R.drawable.ic_mod_chevron_down) { onClose() }
        buttons.addView(
            hideButton,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(8) },
        )
        buttons.addView(closeButton, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        root.addView(
            buttons,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(10)
            },
        )

        view = root
    }

    /** Tampilkan pesan error di panel (mis. "Gagal set fps_cap: ..."). */
    fun showError(message: String) {
        errorView.text = message
        errorView.visibility = View.VISIBLE
    }

    fun clearError() {
        errorView.text = ""
        errorView.visibility = View.GONE
    }

    /** Kembalikan tampilan kontrol ke [value] tanpa memicu [onSet] (dipakai saat revert). */
    fun setValue(id: String, value: ModValue) {
        values[id] = value
        setters[id]?.invoke(value)
    }

    private fun update(id: String, value: ModValue) {
        values[id] = value
        onSet(id, value)
    }

    // ── Builder per tipe toggle ─────────────────────────────────────────────

    private fun buildToggle(toggle: ModToggle): View {
        val block = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(4), 0, dp(8))
        }
        when (toggle.type) {
            ModToggleType.BOOL -> buildBool(toggle, block)
            ModToggleType.INT -> buildInt(toggle, block)
            ModToggleType.FLOAT -> buildFloat(toggle, block)
            ModToggleType.ENUM -> buildEnum(toggle, block)
        }
        return block
    }

    private fun buildBool(toggle: ModToggle, block: LinearLayout) {
        val def = (toggle.defaultValue as? ModValue.BoolValue)?.value ?: false
        val current = (values[toggle.id] as? ModValue.BoolValue)?.value ?: def
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val label = labelView(toggle.label).apply {
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val switch = Switch(context).apply {
            isChecked = current
            thumbTintList = ColorStateList(
                arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
                intArrayOf(ModOverlayColors.Paper, ModOverlayColors.Muted),
            )
            trackTintList = ColorStateList(
                arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
                intArrayOf(ModOverlayColors.Accent, ModOverlayColors.Line),
            )
        }
        val listener = CompoundButton.OnCheckedChangeListener { _, checked ->
            update(toggle.id, ModValue.BoolValue(checked))
        }
        switch.setOnCheckedChangeListener(listener)
        setters[toggle.id] = { value ->
            val checked = (value as? ModValue.BoolValue)?.value ?: def
            switch.setOnCheckedChangeListener(null)
            switch.isChecked = checked
            switch.setOnCheckedChangeListener(listener)
        }
        row.addView(label)
        row.addView(switch)
        block.addView(row)
    }

    private fun buildInt(toggle: ModToggle, block: LinearLayout) {
        val def = (toggle.defaultValue as? ModValue.IntValue)?.value ?: 0
        val min = (toggle.min ?: 0.0).toInt()
        val max = (toggle.max ?: 100.0).toInt().coerceAtLeast(min + 1)
        val current = ((values[toggle.id] as? ModValue.IntValue)?.value ?: def).coerceIn(min, max)

        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val label = labelView(toggle.label).apply {
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val valueText = valueLabel(current.toString())
        header.addView(label)
        header.addView(valueText)

        val seek = SeekBar(context).apply {
            this.max = max - min
            progress = current - min
            progressTintList = ColorStateList.valueOf(ModOverlayColors.Accent)
            thumbTintList = ColorStateList.valueOf(ModOverlayColors.Accent)
            progressBackgroundTintList = ColorStateList.valueOf(ModOverlayColors.Line)
        }
        var dragging = false
        var suppress = false
        seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (!fromUser || suppress) return
                val v = min + progress
                valueText.text = v.toString()
                if (!dragging) update(toggle.id, ModValue.IntValue(v))
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {
                dragging = true
            }

            override fun onStopTrackingTouch(seekBar: SeekBar?) {
                dragging = false
                val v = min + (seekBar?.progress ?: 0)
                valueText.text = v.toString()
                update(toggle.id, ModValue.IntValue(v))
            }
        })
        setters[toggle.id] = { value ->
            val n = ((value as? ModValue.IntValue)?.value ?: def).coerceIn(min, max)
            suppress = true
            seek.progress = n - min
            suppress = false
            valueText.text = n.toString()
        }
        block.addView(header)
        block.addView(seek)
    }

    private fun buildFloat(toggle: ModToggle, block: LinearLayout) {
        val def = (toggle.defaultValue as? ModValue.FloatValue)?.value ?: 0.0
        val min = toggle.min ?: 0.0
        val max = (toggle.max ?: (min + 1.0)).coerceAtLeast(min + 0.1)
        val steps = ((max - min) * 10.0).roundToInt().coerceAtLeast(1)
        val current = ((values[toggle.id] as? ModValue.FloatValue)?.value ?: def).coerceIn(min, max)

        fun toProgress(v: Double): Int = ((v - min) * 10.0).roundToInt().coerceIn(0, steps)
        fun fromProgress(p: Int): Double {
            val raw = min + p / 10.0
            return ((raw * 10.0).roundToInt() / 10.0).coerceIn(min, max)
        }

        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val label = labelView(toggle.label).apply {
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val valueText = valueLabel(String.format(Locale.US, "%.1f", current))
        header.addView(label)
        header.addView(valueText)

        val seek = SeekBar(context).apply {
            this.max = steps
            progress = toProgress(current)
            progressTintList = ColorStateList.valueOf(ModOverlayColors.Accent)
            thumbTintList = ColorStateList.valueOf(ModOverlayColors.Accent)
            progressBackgroundTintList = ColorStateList.valueOf(ModOverlayColors.Line)
        }
        var dragging = false
        var suppress = false
        seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (!fromUser || suppress) return
                val v = fromProgress(progress)
                valueText.text = String.format(Locale.US, "%.1f", v)
                if (!dragging) update(toggle.id, ModValue.FloatValue(v))
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {
                dragging = true
            }

            override fun onStopTrackingTouch(seekBar: SeekBar?) {
                dragging = false
                val v = fromProgress(seekBar?.progress ?: 0)
                valueText.text = String.format(Locale.US, "%.1f", v)
                update(toggle.id, ModValue.FloatValue(v))
            }
        })
        setters[toggle.id] = { value ->
            val n = ((value as? ModValue.FloatValue)?.value ?: def).coerceIn(min, max)
            suppress = true
            seek.progress = toProgress(n)
            suppress = false
            valueText.text = String.format(Locale.US, "%.1f", n)
        }
        block.addView(header)
        block.addView(seek)
    }

    private fun buildEnum(toggle: ModToggle, block: LinearLayout) {
        val def = (toggle.defaultValue as? ModValue.EnumValue)?.value ?: toggle.values.firstOrNull().orEmpty()
        val current = (values[toggle.id] as? ModValue.EnumValue)?.value ?: def
        block.addView(labelView(toggle.label))

        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val chips = LinkedHashMap<String, TextView>()
        fun render(selected: String) {
            chips.forEach { (option, chip) ->
                val on = option == selected
                chip.background = ContextCompat.getDrawable(
                    context,
                    if (on) R.drawable.bg_mod_chip_on else R.drawable.bg_mod_chip_off,
                )
                chip.setTextColor(if (on) ModOverlayColors.Paper else ModOverlayColors.Ink)
            }
        }
        toggle.values.forEach { option ->
            val chip = TextView(context).apply {
                text = option
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                font(R.font.inter)?.let { typeface = it }
                setPadding(dp(12), dp(6), dp(12), dp(6))
                isClickable = true
                setOnClickListener {
                    render(option)
                    update(toggle.id, ModValue.EnumValue(option))
                }
            }
            chips[option] = chip
            row.addView(
                chip,
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                    marginEnd = dp(6)
                },
            )
        }
        render(current)
        setters[toggle.id] = { value ->
            render((value as? ModValue.EnumValue)?.value ?: def)
        }
        val hs = HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            addView(row)
        }
        block.addView(
            hs,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(6)
            },
        )
    }

    // ── Util ────────────────────────────────────────────────────────────────

    private fun labelView(text: String): TextView = TextView(context).apply {
        this.text = text
        setTextColor(ModOverlayColors.Ink)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
        font(R.font.inter)?.let { typeface = it }
    }

    private fun valueLabel(text: String): TextView = TextView(context).apply {
        this.text = text
        setTextColor(ModOverlayColors.Accent)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
        typeface = Typeface.DEFAULT_BOLD
    }

    private fun actionButton(text: String, iconRes: Int, onClick: () -> Unit): TextView = TextView(context).apply {
        this.text = text
        setTextColor(ModOverlayColors.Ink)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
        font(R.font.inter)?.let { typeface = it }
        gravity = Gravity.CENTER
        setCompoundDrawablesWithIntrinsicBounds(iconRes, 0, 0, 0)
        compoundDrawablePadding = dp(6)
        setPadding(dp(8), dp(10), dp(8), dp(10))
        background = ContextCompat.getDrawable(context, R.drawable.bg_mod_button_ghost)
        isClickable = true
        isFocusable = true
        setOnClickListener { onClick() }
    }

    private fun font(resId: Int): Typeface? = runCatching { ResourcesCompat.getFont(context, resId) }.getOrNull()

    private fun dp(value: Int): Int = (value * density).toInt()

    /** ScrollView dengan tinggi maksimum supaya panel tidak melewati layar. */
    private class MaxHeightScrollView(context: Context, private val maxHeight: Int) : ScrollView(context) {
        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val capped = MeasureSpec.makeMeasureSpec(maxHeight.coerceAtLeast(0), MeasureSpec.AT_MOST)
            super.onMeasure(widthMeasureSpec, capped)
        }
    }
}
