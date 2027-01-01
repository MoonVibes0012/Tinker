package com.tinker.app.feature.modmenu

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.PixelFormat
import android.graphics.Point
import android.os.Build
import android.os.IBinder
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.widget.ImageView
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.tinker.app.MainActivity
import com.tinker.app.R
import com.tinker.app.core.log.TinkerLog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlin.math.abs

/**
 * Foreground service overlay Mod Menu (Rev G).
 *
 * - Floating button 56dp oval coral + ikon Sparkle (ic_mod_sparkle) di window
 *   TYPE_APPLICATION_OVERLAY, FLAG_NOT_FOCUSABLE, gravity TOP|START.
 * - Draggable: delta gerakan menggeser params.x/y (di-clamp ke layar); posisi
 *   disimpan ke DataStore (`modmenu_overlay_x`, `modmenu_overlay_y`) saat drag
 *   selesai dan dipulihkan saat service start.
 * - Tap (delta < touchSlop) → toggle panel expand (state machine murni
 *   [OverlayStateMachine]).
 * - Foreground: channel `mod_overlay`, judul "Mod Menu · <target>", teks
 *   "Overlay aktif · tap untuk kembali".
 */
class ModOverlayService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var windowManager: WindowManager
    private lateinit var positionStore: ModOverlayPositionStore
    private val stateHolder = OverlayStateHolder(OverlayPanelState.Floating)

    private var config: ModOverlayConfig? = null
    private var fabView: ImageView? = null
    private var fabParams: WindowManager.LayoutParams? = null

    override fun onCreate() {
        super.onCreate()
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        positionStore = ModOverlayPositionStore(applicationContext)
        createChannel()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ModOverlayContract.ACTION_STOP -> {
                stopSelf()
                return START_NOT_STICKY
            }

            ModOverlayContract.ACTION_RESTORE -> {
                if (fabView == null) {
                    stopSelf()
                    return START_NOT_STICKY
                }
                val next = stateHolder.dispatch(OverlayEvent.Restore)
                applyState(if (next == OverlayPanelState.Floating) "restore" else null)
                return START_NOT_STICKY
            }

            ModOverlayContract.ACTION_START -> {
                val parsed = runCatching {
                    intent.getStringExtra(ModOverlayContract.EXTRA_CONFIG)?.let { ModOverlayConfig.parse(it) }
                }.getOrNull()
                if (parsed == null) {
                    TinkerLog.e("ModOverlay", "config tidak valid → stop")
                    stopSelf()
                    return START_NOT_STICKY
                }
                val firstStart = fabView == null
                config = parsed
                startForegroundCompat(parsed)
                if (firstStart) {
                    addFloatingButton()
                    stateHolder.dispatch(OverlayEvent.Restore) // Floating
                    applyState(null)
                    ModOverlayRuntime.set(
                        ModOverlayRun(parsed.targetPackage, parsed.targetLabel, parsed.edgeFallback),
                    )
                    TinkerLog.i(
                        "ModOverlay",
                        "start · ${parsed.targetPackage} · edgeFallback=${parsed.edgeFallback}",
                    )
                } else {
                    TinkerLog.i("ModOverlay", "config diperbarui · ${parsed.targetPackage}")
                }
                return START_NOT_STICKY
            }

            else -> {
                stopSelf()
                return START_NOT_STICKY
            }
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        val fab = fabView ?: return
        val params = fabParams ?: return
        val screen = currentScreenSize()
        params.x = params.x.coerceIn(0, (screen.x - params.width).coerceAtLeast(0))
        params.y = params.y.coerceIn(0, (screen.y - params.height).coerceAtLeast(0))
        runCatching { windowManager.updateViewLayout(fab, params) }
        repositionPanel()
    }

    override fun onDestroy() {
        fabView?.let { removeView(it) }
        fabView = null
        fabParams = null
        ModOverlayRuntime.set(null)
        serviceScope.cancel()
        TinkerLog.i("ModOverlay", "stop · overlay dihapus")
        super.onDestroy()
    }

    // ── Foreground notification ────────────────────────────────────────────

    private fun createChannel() {
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        val channel = NotificationChannel(
            ModOverlayContract.CHANNEL_ID,
            "Mod Menu overlay",
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = "Overlay debug Mod Menu (app sendiri)"
            setShowBadge(false)
        }
        nm.createNotificationChannel(channel)
    }

    private fun startForegroundCompat(cfg: ModOverlayConfig) {
        val notification = buildNotification(cfg)
        val type = if (Build.VERSION.SDK_INT >= 34) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        } else {
            0
        }
        ServiceCompat.startForeground(this, ModOverlayContract.NOTIFICATION_ID, notification, type)
    }

    private fun buildNotification(cfg: ModOverlayConfig): android.app.Notification {
        val launch = (packageManager.getLaunchIntentForPackage(packageName)
            ?: Intent(this, MainActivity::class.java)).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }
        val contentIntent = PendingIntent.getActivity(
            this,
            0,
            launch,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, ModOverlayContract.CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_mod_sparkle)
            .setContentTitle("Mod Menu · ${cfg.targetLabel}")
            .setContentText("Overlay aktif · tap untuk kembali")
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(contentIntent)
            .build()
    }

    // ── Floating button ────────────────────────────────────────────────────

    private fun addFloatingButton() {
        val size = dp(56)
        val fab = ImageView(this).apply {
            setBackgroundResource(R.drawable.bg_mod_fab)
            setImageResource(R.drawable.ic_mod_sparkle)
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            val pad = dp(15)
            setPadding(pad, pad, pad, pad)
            contentDescription = "Mod Menu"
            elevation = dp(4).toFloat()
        }
        val screen = currentScreenSize()
        val params = WindowManager.LayoutParams(
            size,
            size,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = (screen.x - size - dp(12)).coerceAtLeast(0)
            y = dp(96)
        }
        fabView = fab
        fabParams = params
        fab.setOnTouchListener(FabTouchListener(fab, params))
        try {
            windowManager.addView(fab, params)
        } catch (e: Exception) {
            TinkerLog.e("ModOverlay", "gagal menambah floating button: ${e.message}")
            fabView = null
            fabParams = null
            stopSelf()
            return
        }
        // Pulihkan posisi terakhir dari DataStore (bila ada).
        serviceScope.launch {
            val saved = runCatching { positionStore.load() }.getOrNull() ?: return@launch
            if (fabView !== fab) return@launch
            val cur = currentScreenSize()
            params.x = saved.first.coerceIn(0, (cur.x - size).coerceAtLeast(0))
            params.y = saved.second.coerceIn(0, (cur.y - size).coerceAtLeast(0))
            runCatching { windowManager.updateViewLayout(fab, params) }
            repositionPanel()
            TinkerLog.v("ModOverlay", "posisi dipulihkan · x=${params.x} y=${params.y}")
        }
    }

    private inner class FabTouchListener(
        private val view: View,
        private val params: WindowManager.LayoutParams,
    ) : View.OnTouchListener {
        private val slop = ViewConfiguration.get(this@ModOverlayService).scaledTouchSlop
        private var downX = 0f
        private var downY = 0f
        private var startX = 0
        private var startY = 0
        private var dragging = false

        override fun onTouch(v: View, e: MotionEvent): Boolean {
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = e.rawX
                    downY = e.rawY
                    startX = params.x
                    startY = params.y
                    dragging = false
                }

                MotionEvent.ACTION_MOVE -> {
                    val dx = e.rawX - downX
                    val dy = e.rawY - downY
                    if (!dragging && (abs(dx) > slop || abs(dy) > slop)) {
                        dragging = true
                        stateHolder.dispatch(OverlayEvent.Drag)
                        TinkerLog.v("ModOverlay", "drag mulai")
                    }
                    if (dragging) {
                        val screen = currentScreenSize()
                        val maxX = (screen.x - params.width).coerceAtLeast(0)
                        val maxY = (screen.y - params.height).coerceAtLeast(0)
                        params.x = (startX + dx).toInt().coerceIn(0, maxX)
                        params.y = (startY + dy).toInt().coerceIn(0, maxY)
                        runCatching { windowManager.updateViewLayout(view, params) }
                        repositionPanel()
                    }
                }

                MotionEvent.ACTION_UP -> {
                    if (dragging) {
                        savePosition(params.x, params.y)
                        TinkerLog.i("ModOverlay", "drag selesai · x=${params.x} y=${params.y}")
                    } else {
                        onFabTap()
                    }
                }

                MotionEvent.ACTION_CANCEL -> {
                    if (dragging) savePosition(params.x, params.y)
                }
            }
            return true
        }
    }

    private fun onFabTap() {
        val next = stateHolder.dispatch(OverlayEvent.Tap)
        applyState(if (next == OverlayPanelState.Expanded) "expand" else "close")
    }

    /** Terapkan state ke view (FAB; panel ditambahkan di [applyPanelState]). */
    private fun applyState(transition: String?) {
        val state = stateHolder.state
        fabView?.visibility = if (OverlayStateMachine.isFabVisible(state)) View.VISIBLE else View.INVISIBLE
        applyPanelState(state)
        if (transition != null) TinkerLog.i("ModOverlay", "$transition · state=$state")
    }

    /** Hook panel (diisi oleh ModOverlayPanel pada commit berikut). */
    private fun applyPanelState(state: OverlayPanelState) {
        // Panel UI + edge handle dipasang di sini.
    }

    private fun repositionPanel() {
        // Posisi panel mengikuti FAB (diisi saat panel tersedia).
    }

    private fun savePosition(x: Int, y: Int) {
        serviceScope.launch { runCatching { positionStore.save(x, y) } }
    }

    // ── Util ───────────────────────────────────────────────────────────────

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun currentScreenSize(): Point =
        if (Build.VERSION.SDK_INT >= 30) {
            val bounds = windowManager.currentWindowMetrics.bounds
            Point(bounds.width(), bounds.height())
        } else {
            val dm = resources.displayMetrics
            Point(dm.widthPixels, dm.heightPixels)
        }

    private fun removeView(view: View) {
        runCatching { windowManager.removeViewImmediate(view) }
    }
}
