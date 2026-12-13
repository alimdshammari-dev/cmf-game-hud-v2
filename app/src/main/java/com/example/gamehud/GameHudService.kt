package com.example.gamehud

import android.annotation.SuppressLint
import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.BatteryManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.util.DisplayMetrics
import android.view.Choreographer
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import kotlin.math.abs

class GameHudService : Service() {

    companion object {
        const val ACTION_UPDATE_SETTINGS = "com.example.gamehud.UPDATE_SETTINGS"
        const val ACTION_SET_PROJECTION = "com.example.gamehud.SET_PROJECTION"
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_RESULT_DATA = "result_data"
        private const val CHANNEL_ID = "cmf_game_hud_channel"
        private const val NOTIFICATION_ID = 1090
    }

    private lateinit var windowManager: WindowManager
    private lateinit var hudView: View
    private lateinit var hudParams: WindowManager.LayoutParams

    private var reticleView: View? = null
    private var reticleParams: WindowManager.LayoutParams? = null

    private var calibrationView: View? = null
    private var calibrationParams: WindowManager.LayoutParams? = null

    private var eyedropperOverlay: View? = null

    private lateinit var hudNormalGroup: LinearLayout
    private lateinit var hudGhostContainer: FrameLayout
    private lateinit var hudGhostDot: View

    private lateinit var tvFps: TextView
    private lateinit var tvTemp: TextView
    private lateinit var tvCurrentMa: TextView
    private lateinit var slotViews: List<View>
    private lateinit var btnEyedropper: TextView
    private lateinit var btnReticleShape: TextView
    private lateinit var btnCalibrate: TextView
    private lateinit var btnHaptic: TextView
    private lateinit var btnCloseHud: TextView

    private val mainHandler = Handler(Looper.getMainLooper())
    private var isRunning = false
    private var isGhostMode = false

    // FPS measurement
    private var frameCount = 0
    private var lastFpsTimeNs = 0L
    private var currentFps = 90
    private val frameCallback = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            if (!isRunning) return
            if (lastFpsTimeNs == 0L) lastFpsTimeNs = frameTimeNanos
            frameCount++
            val elapsedNs = frameTimeNanos - lastFpsTimeNs
            if (elapsedNs >= 1_000_000_000L) {
                currentFps = ((frameCount * 1_000_000_000L) / elapsedNs).toInt().coerceIn(1, 120)
                frameCount = 0
                lastFpsTimeNs = frameTimeNanos
                updateTelemetryUi()
            }
            Choreographer.getInstance().postFrameCallback(this)
        }
    }

    // Battery & Temperature monitor
    private val telemetryRunnable = object : Runnable {
        override fun run() {
            if (!isRunning) return
            updateTelemetryUi()
            mainHandler.postDelayed(this, 2000L)
        }
    }

    // Reticle & Tracker state
    private var reticleShape = 0 // 0=Square, 1=Dot, 2=Cross, 3=Off
    private var reticleOffsetX = 0
    private var reticleOffsetY = 0
    private var hapticEnabled = true
    private var trackerEnabled = false
    private var trackerSensitivity = 35
    private var trackerRadiusPx = 45
    private var selectedSlot = 0
    private val savedColors = intArrayOf(
        Color.parseColor("#FF2E55"),
        Color.parseColor("#00E5FF"),
        Color.parseColor("#FFD600")
    )

    // MediaProjection for live screen color tracking & eyedropper
    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private val colorTracker = MicroColorTracker()
    private var lastTrackedMatch = false
    private var lastHapticTimeMs = 0L

    private val settingsReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                ACTION_UPDATE_SETTINGS -> {
                    loadPreferences()
                    applyReticleStyle()
                    refreshColorSlotsUI()
                }
                ACTION_SET_PROJECTION -> {
                    val code = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
                    val data: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
                    } else {
                        @Suppress("DEPRECATION")
                        intent.getParcelableExtra(EXTRA_RESULT_DATA)
                    }
                    if (code == Activity.RESULT_OK && data != null) {
                        setupMediaProjection(code, data)
                    }
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        isRunning = true
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager

        createNotificationChannel()
        val notification = buildNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }

        loadPreferences()
        initHudOverlay()
        initReticleOverlay()

        val filter = IntentFilter().apply {
            addAction(ACTION_UPDATE_SETTINGS)
            addAction(ACTION_SET_PROJECTION)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(settingsReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(settingsReceiver, filter)
        }

        startFpsCounter()
        mainHandler.post(telemetryRunnable)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_SET_PROJECTION) {
            val code = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
            val data: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableExtra(EXTRA_RESULT_DATA)
            }
            if (code == Activity.RESULT_OK && data != null) {
                setupMediaProjection(code, data)
            }
        }
        return START_STICKY
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        mainHandler.postDelayed({
            clampHudPosition()
            updateReticlePosition()
            if (virtualDisplay != null && mediaProjection != null) {
                recreateVirtualDisplay()
            }
        }, 120L)
    }

    override fun onDestroy() {
        isRunning = false
        stopFpsCounter()
        mainHandler.removeCallbacks(telemetryRunnable)
        try {
            unregisterReceiver(settingsReceiver)
        } catch (_: Exception) {
        }
        releaseProjection()
        removeViewSafe(hudView)
        removeViewSafe(reticleView)
        removeViewSafe(calibrationView)
        removeViewSafe(eyedropperOverlay)
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun loadPreferences() {
        val prefs = getSharedPreferences("cmf_hud_prefs", Context.MODE_PRIVATE)
        reticleShape = prefs.getInt("reticle_shape", 0)
        reticleOffsetX = prefs.getInt("reticle_offset_x", 0)
        reticleOffsetY = prefs.getInt("reticle_offset_y", 0)
        hapticEnabled = prefs.getBoolean("haptic_enabled", true)
        trackerEnabled = prefs.getBoolean("tracker_enabled", false)
        trackerSensitivity = prefs.getInt("tracker_sensitivity", 35)
        trackerRadiusPx = prefs.getInt("tracker_radius", 45)
        selectedSlot = prefs.getInt("selected_slot", 0)
        savedColors[0] = prefs.getInt("slot_color_0", Color.parseColor("#FF2E55"))
        savedColors[1] = prefs.getInt("slot_color_1", Color.parseColor("#00E5FF"))
        savedColors[2] = prefs.getInt("slot_color_2", Color.parseColor("#FFD600"))
    }

    private fun savePreferences() {
        getSharedPreferences("cmf_hud_prefs", Context.MODE_PRIVATE).edit()
            .putInt("reticle_shape", reticleShape)
            .putInt("reticle_offset_x", reticleOffsetX)
            .putInt("reticle_offset_y", reticleOffsetY)
            .putBoolean("haptic_enabled", hapticEnabled)
            .putBoolean("tracker_enabled", trackerEnabled)
            .putInt("selected_slot", selectedSlot)
            .putInt("slot_color_0", savedColors[0])
            .putInt("slot_color_1", savedColors[1])
            .putInt("slot_color_2", savedColors[2])
            .apply()
    }

    @SuppressLint("InflateParams", "ClickableViewAccessibility")
    private fun initHudOverlay() {
        hudView = LayoutInflater.from(this).inflate(R.layout.overlay_hud, null)

        hudNormalGroup = hudView.findViewById(R.id.hudNormalGroup)
        hudGhostContainer = hudView.findViewById(R.id.hudGhostContainer)
        hudGhostDot = hudView.findViewById(R.id.hudGhostDot)

        tvFps = hudView.findViewById(R.id.tvFps)
        tvTemp = hudView.findViewById(R.id.tvTemp)
        tvCurrentMa = hudView.findViewById(R.id.tvCurrentMa)

        slotViews = listOf(
            hudView.findViewById(R.id.slotColor0),
            hudView.findViewById(R.id.slotColor1),
            hudView.findViewById(R.id.slotColor2)
        )

        btnEyedropper = hudView.findViewById(R.id.btnEyedropper)
        btnReticleShape = hudView.findViewById(R.id.btnReticleShape)
        btnCalibrate = hudView.findViewById(R.id.btnCalibrate)
        btnHaptic = hudView.findViewById(R.id.btnHaptic)
        btnCloseHud = hudView.findViewById(R.id.btnCloseHud)

        refreshColorSlotsUI()
        updateReticleButtonIcon()
        btnHaptic.alpha = if (hapticEnabled) 1.0f else 0.4f

        slotViews.forEachIndexed { index, view ->
            view.setOnClickListener {
                selectedSlot = index
                savePreferences()
                refreshColorSlotsUI()
                triggerLightHaptic()
            }
        }

        btnEyedropper.setOnClickListener {
            triggerLightHaptic()
            activateEyedropper()
        }

        btnReticleShape.setOnClickListener {
            reticleShape = (reticleShape + 1) % 4
            savePreferences()
            updateReticleButtonIcon()
            applyReticleStyle()
            triggerLightHaptic()
        }

        btnCalibrate.setOnClickListener {
            triggerLightHaptic()
            toggleCalibrationPad()
        }

        btnHaptic.setOnClickListener {
            hapticEnabled = !hapticEnabled
            savePreferences()
            btnHaptic.alpha = if (hapticEnabled) 1.0f else 0.4f
            if (hapticEnabled) triggerLightHaptic()
        }

        btnCloseHud.setOnClickListener {
            stopSelf()
        }

        hudParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = dpToPx(24)
            y = dpToPx(12)
        }

        // Drag & Double-Tap Ghost Mode handler
        var initialX = 0
        var initialY = 0
        var initialTouchX = 0f
        var initialTouchY = 0f
        var lastTapTime = 0L

        val touchListener = View.OnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    initialX = hudParams.x
                    initialY = hudParams.y
                    initialTouchX = event.rawX
                    initialTouchY = event.rawY
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    hudParams.x = initialX + (event.rawX - initialTouchX).toInt()
                    hudParams.y = initialY + (event.rawY - initialTouchY).toInt()
                    windowManager.updateViewLayout(hudView, hudParams)
                    true
                }
                MotionEvent.ACTION_UP -> {
                    val dx = abs(event.rawX - initialTouchX)
                    val dy = abs(event.rawY - initialTouchY)
                    if (dx < 10 && dy < 10) {
                        val now = System.currentTimeMillis()
                        if (now - lastTapTime < 280L) {
                            setGhostMode(!isGhostMode)
                        }
                        lastTapTime = now
                    } else {
                        clampHudPosition()
                    }
                    true
                }
                else -> false
            }
        }

        hudNormalGroup.setOnTouchListener(touchListener)
        hudGhostContainer.setOnTouchListener(touchListener)

        windowManager.addView(hudView, hudParams)
    }

    private fun initReticleOverlay() {
        val container = FrameLayout(this)
        reticleView = container

        reticleParams = WindowManager.LayoutParams(
            dpToPx(24),
            dpToPx(24),
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.CENTER
            x = reticleOffsetX
            y = reticleOffsetY
        }

        windowManager.addView(container, reticleParams)
        applyReticleStyle()
    }

    private fun applyReticleStyle() {
        val container = reticleView as? FrameLayout ?: return
        container.removeAllViews()

        if (reticleShape == 3) {
            container.visibility = View.GONE
            return
        }
        container.visibility = View.VISIBLE
        val activeColor = savedColors[selectedSlot]

        when (reticleShape) {
            0 -> { // Hollow Square
                val box = View(this).apply {
                    background = GradientDrawable().apply {
                        shape = GradientDrawable.RECTANGLE
                        setColor(Color.TRANSPARENT)
                        setStroke(dpToPx(2), activeColor)
                    }
                }
                container.addView(box, FrameLayout.LayoutParams(dpToPx(14), dpToPx(14), Gravity.CENTER))
            }
            1 -> { // Center Dot
                val dot = View(this).apply {
                    background = GradientDrawable().apply {
                        shape = GradientDrawable.OVAL
                        setColor(activeColor)
                        setStroke(dpToPx(1), Color.BLACK)
                    }
                }
                container.addView(dot, FrameLayout.LayoutParams(dpToPx(6), dpToPx(6), Gravity.CENTER))
            }
            2 -> { // Crosshair
                val hBar = View(this).apply { setBackgroundColor(activeColor) }
                val vBar = View(this).apply { setBackgroundColor(activeColor) }
                container.addView(hBar, FrameLayout.LayoutParams(dpToPx(16), dpToPx(2), Gravity.CENTER))
                container.addView(vBar, FrameLayout.LayoutParams(dpToPx(2), dpToPx(16), Gravity.CENTER))
            }
        }
        updateReticlePosition()
    }

    private fun updateReticlePosition() {
        val view = reticleView ?: return
        val params = reticleParams ?: return
        params.x = reticleOffsetX
        params.y = reticleOffsetY
        try {
            windowManager.updateViewLayout(view, params)
        } catch (_: Exception) {
        }
    }

    private fun toggleCalibrationPad() {
        if (calibrationView != null) {
            removeViewSafe(calibrationView)
            calibrationView = null
            return
        }

        val pad = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundResource(R.drawable.hud_bg)
            setPadding(dpToPx(10), dpToPx(6), dpToPx(10), dpToPx(6))
        }

        fun makeArrow(label: String, dx: Int, dy: Int): TextView {
            return TextView(this).apply {
                text = label
                setTextColor(Color.WHITE)
                textSize = 15f
                setPadding(dpToPx(8), dpToPx(4), dpToPx(8), dpToPx(4))
                setOnClickListener {
                    reticleOffsetX += dx
                    reticleOffsetY += dy
                    savePreferences()
                    updateReticlePosition()
                    triggerLightHaptic()
                }
            }
        }

        val resetBtn = TextView(this).apply {
            text = "0,0"
            setTextColor(Color.parseColor("#00E5FF"))
            textSize = 12f
            setPadding(dpToPx(8), dpToPx(4), dpToPx(8), dpToPx(4))
            setOnClickListener {
                reticleOffsetX = 0
                reticleOffsetY = 0
                savePreferences()
                updateReticlePosition()
                triggerLightHaptic()
            }
        }

        val doneBtn = TextView(this).apply {
            text = "✓"
            setTextColor(Color.parseColor("#00FF66"))
            textSize = 15f
            setPadding(dpToPx(8), dpToPx(4), dpToPx(4), dpToPx(4))
            setOnClickListener {
                removeViewSafe(calibrationView)
                calibrationView = null
            }
        }

        pad.addView(makeArrow("◀", -2, 0))
        pad.addView(makeArrow("▲", 0, -2))
        pad.addView(makeArrow("▼", 0, 2))
        pad.addView(makeArrow("▶", 2, 0))
        pad.addView(resetBtn)
        pad.addView(doneBtn)

        calibrationParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            y = dpToPx(40)
        }

        calibrationView = pad
        windowManager.
