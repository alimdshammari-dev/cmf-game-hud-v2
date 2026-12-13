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
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import kotlin.math.abs

class GameHudService : Service() {

    companion object {
        const val ACTION_START = "com.example.gamehud.ACTION_START"
        const val ACTION_STOP = "com.example.gamehud.ACTION_STOP"
        const val ACTION_UPDATE_SETTINGS = "com.example.gamehud.UPDATE_SETTINGS"
        const val ACTION_SET_PROJECTION = "com.example.gamehud.SET_PROJECTION"
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_RESULT_DATA = "result_data"
        const val EXTRA_DATA_INTENT = "result_data"
        private const val CHANNEL_ID = "cmf_game_hud_channel"
        private const val NOTIFICATION_ID = 1090

        @Volatile
        var isServiceRunning: Boolean = false
            private set
    }

    private lateinit var windowManager: WindowManager
    private lateinit var hudView: View
    private lateinit var hudParams: WindowManager.LayoutParams

    private var reticleView: View? = null
    private var reticleParams: WindowManager.LayoutParams? = null
    private var calibrationView: View? = null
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
    private var isGhostMode = false

    private var frameCount = 0
    private var lastFpsTimeNs = 0L
    private var currentFps = 90
    private val frameCallback = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            if (!isServiceRunning) return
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

    private val telemetryRunnable = object : Runnable {
        override fun run() {
            if (!isServiceRunning) return
            updateTelemetryUi()
            mainHandler.postDelayed(this, 2000L)
        }
    }

    private var reticleShape = 0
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
                ACTION_SET_PROJECTION -> handleProjectionIntent(intent)
                ACTION_STOP -> stopSelf()
            }
        }
    }

        override fun onCreate() {
        super.onCreate()
        isServiceRunning = true
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager

        createNotificationChannel()
        val notification = buildNotification()
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MANIFEST
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
        } catch (_: Exception) {
            try {
                startForeground(NOTIFICATION_ID, notification)
            } catch (_: Exception) {
            }
        }

        loadPreferences()
        initHudOverlay()
        initReticleOverlay()

        val filter = IntentFilter().apply {
            addAction(ACTION_UPDATE_SETTINGS)
            addAction(ACTION_SET_PROJECTION)
            addAction(ACTION_STOP)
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
        when (intent?.action) {
            ACTION_STOP -> {
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_START, ACTION_SET_PROJECTION -> handleProjectionIntent(intent)
        }
        return START_STICKY
    }

    private fun handleProjectionIntent(intent: Intent) {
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
        isServiceRunning = false
        stopFpsCounter()
        mainHandler.removeCallbacks(telemetryRunnable)
        try { unregisterReceiver(settingsReceiver) } catch (_: Exception) {}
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
        btnEyedropper.setOnClickListener { triggerLightHaptic(); activateEyedropper() }
        btnReticleShape.setOnClickListener {
            reticleShape = (reticleShape + 1) % 4
            savePreferences()
            updateReticleButtonIcon()
            applyReticleStyle()
            triggerLightHaptic()
        }
        btnCalibrate.setOnClickListener { triggerLightHaptic(); toggleCalibrationPad() }
        btnHaptic.setOnClickListener {
            hapticEnabled = !hapticEnabled
            savePreferences()
            btnHaptic.alpha = if (hapticEnabled) 1.0f else 0.4f
            if (hapticEnabled) triggerLightHaptic()
        }
        btnCloseHud.setOnClickListener { stopSelf() }

        hudParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = dpToPx(24)
            y = dpToPx(12)
        }

        var initialX = 0; var initialY = 0; var initialTouchX = 0f; var initialTouchY = 0f; var lastTapTime = 0L
        val touchListener = View.OnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    initialX = hudParams.x; initialY = hudParams.y
                    initialTouchX = event.rawX; initialTouchY = event.rawY
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    hudParams.x = initialX + (event.rawX - initialTouchX).toInt()
                    hudParams.y = initialY + (event.rawY - initialTouchY).toInt()
                    windowManager.updateViewLayout(hudView, hudParams)
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (abs(event.rawX - initialTouchX) < 10 && abs(event.rawY - initialTouchY) < 10) {
                        val now = System.currentTimeMillis()
                        if (now - lastTapTime < 280L) setGhostMode(!isGhostMode)
                        lastTapTime = now
                    } else clampHudPosition()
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
            dpToPx(24), dpToPx(24),
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply { gravity = Gravity.CENTER; x = reticleOffsetX; y = reticleOffsetY }
        windowManager.addView(container, reticleParams)
        applyReticleStyle()
    }

    private fun applyReticleStyle() {
        val container = reticleView as? FrameLayout ?: return
        container.removeAllViews()
        if (reticleShape == 3) { container.visibility = View.GONE; return }
        container.visibility = View.VISIBLE
        val activeColor = savedColors[selectedSlot]
        when (reticleShape) {
            0 -> container.addView(View(this).apply {
                background = GradientDrawable().apply { shape = GradientDrawable.RECTANGLE; setColor(Color.TRANSPARENT); setStroke(dpToPx(2), activeColor) }
            }, FrameLayout.LayoutParams(dpToPx(14), dpToPx(14), Gravity.CENTER))
            1 -> container.addView(View(this).apply {
                background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(activeColor); setStroke(dpToPx(1), Color.BLACK) }
            }, FrameLayout.LayoutParams(dpToPx(6), dpToPx(6), Gravity.CENTER))
            2 -> {
                container.addView(View(this).apply { setBackgroundColor(activeColor) }, FrameLayout.LayoutParams(dpToPx(16), dpToPx(2), Gravity.CENTER))
                container.addView(View(this).apply { setBackgroundColor(activeColor) }, FrameLayout.LayoutParams(dpToPx(2), dpToPx(16), Gravity.CENTER))
            }
        }
        updateReticlePosition()
    }

    private fun updateReticlePosition() {
        val view = reticleView ?: return
        val params = reticleParams ?: return
        params.x = reticleOffsetX; params.y = reticleOffsetY
        try { windowManager.updateViewLayout(view, params) } catch (_: Exception) {}
    }

    private fun toggleCalibrationPad() {
        if (calibrationView != null) { removeViewSafe(calibrationView); calibrationView = null; return }
        val pad = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setBackgroundResource(R.drawable.hud_bg); setPadding(dpToPx(10), dpToPx(6), dpToPx(10), dpToPx(6))
        }
        fun arrow(label: String, dx: Int, dy: Int) = TextView(this).apply {
            text = label; setTextColor(Color.WHITE); textSize = 15f; setPadding(dpToPx(8), dpToPx(4), dpToPx(8), dpToPx(4))
            setOnClickListener { reticleOffsetX += dx; reticleOffsetY += dy; savePreferences(); updateReticlePosition(); triggerLightHaptic() }
        }
        pad.addView(arrow("◀", -2, 0)); pad.addView(arrow("▲", 0, -2)); pad.addView(arrow("▼", 0, 2)); pad.addView(arrow("▶", 2, 0))
        pad.addView(TextView(this).apply {
            text = "0,0"; setTextColor(Color.parseColor("#00E5FF")); textSize = 12f; setPadding(dpToPx(8), dpToPx(4), dpToPx(8), dpToPx(4))
            setOnClickListener { reticleOffsetX = 0; reticleOffsetY = 0; savePreferences(); updateReticlePosition(); triggerLightHaptic() }
        })
        pad.addView(TextView(this).apply {
            text = "✓"; setTextColor(Color.parseColor("#00FF66")); textSize = 15f; setPadding(dpToPx(8), dpToPx(4), dpToPx(4), dpToPx(4))
            setOnClickListener { removeViewSafe(calibrationView); calibrationView = null }
        })
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE, PixelFormat.TRANSLUCENT
        ).apply { gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL; y = dpToPx(40) }
        calibrationView = pad
        windowManager.addView(pad, params)
    }
        @SuppressLint("ClickableViewAccessibility")
    private fun activateEyedropper() {
        if (mediaProjection == null) {
            Toast.makeText(this, "فعّل إذن التقاط الشاشة من التطبيق أولاً", Toast.LENGTH_SHORT).show()
            return
        }
        if (eyedropperOverlay != null) return
        val pickerLayer = FrameLayout(this).apply { setBackgroundColor(Color.parseColor("#22000000")) }
        val hint = TextView(this).apply {
            text = "المس أي نقطة على الشاشة لالتقاط اللون"; setTextColor(Color.WHITE)
            setBackgroundResource(R.drawable.hud_bg); setPadding(dpToPx(14), dpToPx(8), dpToPx(14), dpToPx(8)); textSize = 13f
        }
        pickerLayer.addView(hint, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.CENTER_HORIZONTAL
        ).apply { topMargin = dpToPx(55) })
        pickerLayer.setOnTouchListener { _, event ->
            if (event.action == MotionEvent.ACTION_DOWN) {
                sampleScreenPixel(event.rawX.toInt(), event.rawY.toInt())?.let { sampled ->
                    savedColors[selectedSlot] = sampled; savePreferences(); refreshColorSlotsUI(); applyReticleStyle(); triggerLightHaptic()
                }
                removeViewSafe(eyedropperOverlay); eyedropperOverlay = null; true
            } else false
        }
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN, PixelFormat.TRANSLUCENT
        )
        eyedropperOverlay = pickerLayer
        windowManager.addView(pickerLayer, params)
    }

        private fun setupMediaProjection(resultCode: Int, data: Intent) {
        releaseProjection()
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(
                    NOTIFICATION_ID,
                    buildNotification(),
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
                )
            }
            val mgr = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            mediaProjection = mgr.getMediaProjection(resultCode, data)?.apply {
                registerCallback(object : MediaProjection.Callback() {
                    override fun onStop() {
                        mainHandler.post { releaseProjection() }
                    }
                }, mainHandler)
            }
            recreateVirtualDisplay()
        } catch (e: Exception) {
            Toast.makeText(this, "تعذر تشغيل التقاط الشاشة: ${e.message}", Toast.LENGTH_SHORT).show()
            releaseProjection()
        }
    }

    @SuppressLint("WrongConstant")
    private fun recreateVirtualDisplay() {
        val projection = mediaProjection ?: return
        try {
            virtualDisplay?.release()
            imageReader?.close()
            val (width, height) = getScreenBounds()
            if (width <= 0 || height <= 0) return

            imageReader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2).apply {
                setOnImageAvailableListener({ reader ->
                    val image = try { reader.acquireLatestImage() } catch (_: Exception) { null } ?: return@setOnImageAvailableListener
                    try {
                        if (trackerEnabled && isServiceRunning) {
                            val plane = image.planes[0]
                            val matched = colorTracker.detectTargetColor(
                                plane.buffer, width, height, plane.pixelStride, plane.rowStride,
                                (width / 2) + reticleOffsetX, (height / 2) + reticleOffsetY,
                                trackerRadiusPx, savedColors[selectedSlot], trackerSensitivity
                            )
                            if (matched && !lastTrackedMatch && hapticEnabled) {
                                val now = System.currentTimeMillis()
                                if (now - lastHapticTimeMs > 180L) {
                                    lastHapticTimeMs = now
                                    mainHandler.post { triggerLightHaptic() }
                                }
                            }
                            lastTrackedMatch = matched
                        }
                    } catch (_: Exception) {
                    } finally {
                        image.close()
                    }
                }, mainHandler)
            }
            virtualDisplay = projection.createVirtualDisplay(
                "CMF_HUD_Capture", width, height, resources.displayMetrics.densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, imageReader?.surface, null, mainHandler
            )
        } catch (_: Exception) {
        }
    }


    @SuppressLint("WrongConstant")
    private fun recreateVirtualDisplay() {
        virtualDisplay?.release(); imageReader?.close()
        val (width, height) = getScreenBounds()
        imageReader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2).apply {
            setOnImageAvailableListener({ reader ->
                val image = reader.acquireLatestImage() ?: return@setOnImageAvailableListener
                try {
                    if (trackerEnabled && isServiceRunning) {
                        val plane = image.planes[0]
                        val matched = colorTracker.detectTargetColor(
                            plane.buffer, width, height, plane.pixelStride, plane.rowStride,
                            (width / 2) + reticleOffsetX, (height / 2) + reticleOffsetY,
                            trackerRadiusPx, savedColors[selectedSlot], trackerSensitivity
                        )
                        if (matched && !lastTrackedMatch && hapticEnabled) {
                            val now = System.currentTimeMillis()
                            if (now - lastHapticTimeMs > 180L) { lastHapticTimeMs = now; mainHandler.post { triggerLightHaptic() } }
                        }
                        lastTrackedMatch = matched
                    }
                } catch (_: Exception) {} finally { image.close() }
            }, mainHandler)
        }
        virtualDisplay = mediaProjection?.createVirtualDisplay(
            "CMF_HUD_Capture", width, height, resources.displayMetrics.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, imageReader?.surface, null, mainHandler
        )
    }

    private fun sampleScreenPixel(x: Int, y: Int): Int? {
        val image = imageReader?.acquireLatestImage() ?: return null
        return try {
            val plane = image.planes[0]
            val offset = y.coerceIn(0, image.height - 1) * plane.rowStride + x.coerceIn(0, image.width - 1) * plane.pixelStride
            Color.rgb(plane.buffer.get(offset).toInt() and 0xFF, plane.buffer.get(offset + 1).toInt() and 0xFF, plane.buffer.get(offset + 2).toInt() and 0xFF)
        } catch (_: Exception) { null } finally { image.close() }
    }

    private fun releaseProjection() {
        try { virtualDisplay?.release(); imageReader?.close(); mediaProjection?.stop() } catch (_: Exception) {}
        virtualDisplay = null; imageReader = null; mediaProjection = null
    }

    private fun updateTelemetryUi() {
        tvFps.text = "${currentFps}Hz"
        tvFps.setTextColor(Color.parseColor(when { currentFps >= 80 -> "#00FF66"; currentFps >= 55 -> "#FFD600"; else -> "#FF5252" }))
        val tempC = (registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 360) ?: 360) / 10.0f
        tvTemp.text = String.format("%.1f°C", tempC)
        tvTemp.setTextColor(Color.parseColor(when { tempC < 39.5f -> "#00FF66"; tempC < 42.5f -> "#FFD600"; else -> "#FF5252" }))
        val currentUa = (getSystemService(Context.BATTERY_SERVICE) as BatteryManager).getIntProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW)
        tvCurrentMa.text = "${if (abs(currentUa) > 10_000) currentUa / 1000 else currentUa}mA"
    }

    private fun refreshColorSlotsUI() {
        slotViews.forEachIndexed { index, view ->
            view.background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL; setColor(savedColors[index])
                setStroke(dpToPx(if (index == selectedSlot) 2 else 1), if (index == selectedSlot) Color.WHITE else Color.parseColor("#66FFFFFF"))
            }
        }
        hudGhostDot.background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(savedColors[selectedSlot]); setStroke(dpToPx(2), Color.WHITE) }
    }

    private fun updateReticleButtonIcon() {
        btnReticleShape.text = when (reticleShape) { 0 -> "⬜"; 1 -> "⏺"; 2 -> "✚"; else -> "🚫" }
    }

    private fun setGhostMode(ghost: Boolean) {
        isGhostMode = ghost
        hudNormalGroup.visibility = if (ghost) View.GONE else View.VISIBLE
        hudGhostContainer.visibility = if (ghost) View.VISIBLE else View.GONE
        clampHudPosition()
    }

    private fun clampHudPosition() {
        if (!::hudView.isInitialized) return
        val (screenW, screenH) = getScreenBounds()
        hudParams.x = hudParams.x.coerceIn(0, (screenW - hudView.width.coerceAtLeast(dpToPx(40))).coerceAtLeast(0))
        hudParams.y = hudParams.y.coerceIn(0, (screenH - hudView.height.coerceAtLeast(dpToPx(28))).coerceAtLeast(0))
        try { windowManager.updateViewLayout(hudView, hudParams) } catch (_: Exception) {}
    }

    private fun getScreenBounds(): Pair<Int, Int> = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        windowManager.currentWindowMetrics.bounds.let { Pair(it.width(), it.height()) }
    } else {
        DisplayMetrics().also { @Suppress("DEPRECATION") windowManager.defaultDisplay.getRealMetrics(it) }.let { Pair(it.widthPixels, it.heightPixels) }
    }

    private fun startFpsCounter() { lastFpsTimeNs = 0L; frameCount = 0; Choreographer.getInstance().postFrameCallback(frameCallback) }
    private fun stopFpsCounter() { Choreographer.getInstance().removeFrameCallback(frameCallback) }

    private fun triggerLightHaptic() {
        if (!hapticEnabled) return
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                (getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager).defaultVibrator.vibrate(VibrationEffect.createOneShot(18L, VibrationEffect.DEFAULT_AMPLITUDE))
            } else {
                @Suppress("DEPRECATION") val v = getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) v.vibrate(VibrationEffect.createOneShot(18L, VibrationEffect.DEFAULT_AMPLITUDE)) else @Suppress("DEPRECATION") v.vibrate(18L)
            }
        } catch (_: Exception) {}
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            getSystemService(NotificationManager::class.java).createNotificationChannel(NotificationChannel(CHANNEL_ID, "CMF Game HUD Service", NotificationManager.IMPORTANCE_LOW))
        }
    }

    private fun buildNotification(): Notification {
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) Notification.Builder(this, CHANNEL_ID) else @Suppress("DEPRECATION") Notification.Builder(this)
        return builder.setContentTitle("CMF Game HUD نشط").setContentText("مراقب الفريمات والحرارة والتصويب يعمل في الخلفية").setSmallIcon(android.R.drawable.ic_menu_compass).build()
    }

    private fun removeViewSafe(view: View?) {
        if (view != null) try { windowManager.removeView(view) } catch (_: Exception) {}
    }

    private fun dpToPx(dp: Int): Int = (dp * resources.displayMetrics.density).toInt()
}
