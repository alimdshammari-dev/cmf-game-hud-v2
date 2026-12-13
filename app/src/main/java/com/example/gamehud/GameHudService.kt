package com.example.gamehud

import android.annotation.SuppressLint
import android.app.*
import android.content.*
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.media.AudioAttributes
import android.media.projection.MediaProjectionManager
import android.os.*
import android.provider.Settings
import android.util.TypedValue
import android.view.*
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import kotlin.math.abs
import kotlin.math.roundToInt

class GameHudService : Service() {

    companion object {
        const val ACTION_START = "ACTION_START"
        const val ACTION_STOP = "ACTION_STOP"
        const val EXTRA_RESULT_CODE = "EXTRA_RESULT_CODE"
        const val EXTRA_DATA_INTENT = "EXTRA_DATA_INTENT"
        private const val CHANNEL_ID = "game_hud_channel"
        private const val NOTIFICATION_ID = 101

        @Volatile
        var isServiceRunning = false
            private set
    }

    private lateinit var windowManager: WindowManager
    private lateinit var prefs: SharedPreferences
    private lateinit var batteryManager: BatteryManager
    private var vibrator: Vibrator? = null
    private val mainHandler = Handler(Looper.getMainLooper())

    private var hudView: View? = null
    private var hudParams: WindowManager.LayoutParams? = null
    private var crosshairView: View? = null
    private var crosshairParams: WindowManager.LayoutParams? = null
    private var calibrationView: View? = null
    private var calibrationParams: WindowManager.LayoutParams? = null
    private var calibrationCoordText: TextView? = null
    private var calibrationRepeatRunnable: Runnable? = null
    private var orientationSyncRunnable: Runnable? = null
    private var eyedropperView: View? = null
    private var colorTracker: MicroColorTracker? = null

    private var lastBatteryIntent: Intent? = null
    private var reticleMode = 0
    private var isTargetDetected = false
    private var isGhostMode = false
    private var isHapticEnabled = false
    private var lastVibrateTime = 0L

    private var isFpsRunning = false
    private var frameCount = 0
    private var lastFpsTime = 0L
    private var fpsFrameCallback: Choreographer.FrameCallback? = null

    private val systemEventsReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_BATTERY_CHANGED -> {
                    lastBatteryIntent = intent
                    if (!isGhostMode) updateBatteryStatsUI(intent)
                }
                Intent.ACTION_SCREEN_OFF -> shutdownService()
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        isServiceRunning = true
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        batteryManager = getSystemService(Context.BATTERY_SERVICE) as BatteryManager
        prefs = getSharedPreferences("cmf_game_hud_prefs", Context.MODE_PRIVATE)

        reticleMode = prefs.getInt("reticle_mode", 0)
        isHapticEnabled = prefs.getBoolean("haptic_enabled", false)

        vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val vm = getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager
            vm.defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
        }

        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_BATTERY_CHANGED)
            addAction(Intent.ACTION_SCREEN_OFF)
        }
        lastBatteryIntent = ContextCompat.registerReceiver(
            this,
            systemEventsReceiver,
            filter,
            ContextCompat.RECEIVER_EXPORTED
        )
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        shutdownService()
    }

    private fun shutdownService() {
        isServiceRunning = false
        stopFpsCounter()
        colorTracker?.stopTracking()
        colorTracker = null
        removeAllOverlays()
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                stopForeground(STOP_FOREGROUND_REMOVE)
            } else {
                @Suppress("DEPRECATION")
                stopForeground(true)
            }
        } catch (_: Exception) {}
        stopSelf()
    }

    private fun removeAllOverlays() {
        orientationSyncRunnable?.let { mainHandler.removeCallbacks(it) }
        orientationSyncRunnable = null
        closeEyedropperOverlay(restoreHud = false)
        removeCalibrationPad()
        try {
            crosshairView?.let { if (it.isAttachedToWindow) windowManager.removeView(it) }
            hudView?.let { if (it.isAttachedToWindow) windowManager.removeView(it) }
        } catch (_: Exception) {}
        crosshairView = null
        hudView = null
    }

    private fun updateBatteryStatsUI(intent: Intent?) {
        val tempTenths = intent?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) ?: 0
        if (tempTenths > 0) {
            val tempC = tempTenths / 10
            val tvTemp = hudView?.findViewById<TextView>(R.id.tvTemp)
            tvTemp?.text = "${tempC}°C"
            tvTemp?.setTextColor(
                when {
                    tempC >= 43 -> Color.parseColor("#FF5252")
                    tempC >= 40 -> Color.parseColor("#FFD600")
                    else -> Color.parseColor("#00FF66")
                }
            )
        }
        updateBatteryCurrentMa()
    }

    private fun updateBatteryCurrentMa() {
        val tvMa = hudView?.findViewById<TextView>(R.id.tvCurrentMa) ?: return
        val raw = batteryManager.getIntProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW)
        if (raw != Int.MIN_VALUE) {
            val absMa = abs(raw) / 1000
            val isNetCharging = batteryManager.isCharging && raw > 0
            val sign = when {
                absMa == 0 -> ""
                isNetCharging -> "+"
                else -> "-"
            }
            tvMa.text = "${sign}${absMa}mA"
            tvMa.setTextColor(
                when {
                    isNetCharging -> Color.parseColor("#00E5FF")
                    absMa > 900 -> Color.parseColor("#FF5252")
                    else -> Color.parseColor("#CCCCCC")
                }
            )
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForegroundNotification()

        if (intent?.action == ACTION_STOP) {
            shutdownService()
            return START_NOT_STICKY
        }

        val resultCode = intent?.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
            ?: Activity.RESULT_CANCELED
        val dataIntent: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent?.getParcelableExtra(EXTRA_DATA_INTENT, Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent?.getParcelableExtra(EXTRA_DATA_INTENT)
        }

        if (resultCode != Activity.RESULT_OK || dataIntent == null) {
            if (colorTracker == null) shutdownService()
            return START_NOT_STICKY
        }

        if (colorTracker != null) {
            stopFpsCounter()
            colorTracker?.stopTracking()
            colorTracker = null
            removeAllOverlays()
        }

        val projectionManager =
            getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val mediaProjection = try {
            projectionManager.getMediaProjection(resultCode, dataIntent)
        } catch (_: Exception) {
            null
        }

        if (mediaProjection != null) {
            val bounds = getScreenBounds()
            colorTracker = MicroColorTracker(
                context = this,
                mediaProjection = mediaProjection,
                initialWidth = bounds.first,
                initialHeight = bounds.second,
                onColorDetected = { detected ->
                    if (detected && !isTargetDetected && isHapticEnabled) {
                        triggerMicroHaptic()
                    }
                    isTargetDetected = detected
                    applyReticleStyle()
                },
                onProjectionStopped = {
                    shutdownService()
                }
            )
            if (setupOverlays()) {
                colorTracker?.startTracking()
                if (!isGhostMode) startFpsCounter()
                updateBatteryStatsUI(lastBatteryIntent)
            } else {
                shutdownService()
            }
        } else {
            shutdownService()
        }

        return START_NOT_STICKY
    }

    private fun triggerMicroHaptic() {
        val now = SystemClock.elapsedRealtime()
        if (now - lastVibrateTime < 150L) return
        lastVibrateTime = now

        try {
            val gameAudioAttrs = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_GAME)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                .build()

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val effect = VibrationEffect.createOneShot(12L, VibrationEffect.DEFAULT_AMPLITUDE)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    vibrator?.vibrate(
                        effect,
                        VibrationAttributes.Builder()
                            .setUsage(VibrationAttributes.USAGE_TOUCH)
                            .build()
                    )
                } else {
                    @Suppress("DEPRECATION")
                    vibrator?.vibrate(effect, gameAudioAttrs)
                }
            } else {
                @Suppress("DEPRECATION")
                vibrator?.vibrate(12L, gameAudioAttrs)
            }
        } catch (_: Exception) {}
    }

    private fun startForegroundNotification() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Game HUD Service",
                NotificationManager.IMPORTANCE_LOW
            )
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }

        val openAppIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val contentPendingIntent = PendingIntent.getActivity(
            this,
            0,
            openAppIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("CMF Game HUD نشط")
            .setContentText("متتبع الألوان ومراقب الأداء يعملان — اضغط للتحكم")
            .setSmallIcon(android.R.drawable.ic_menu_compass)
            .setContentIntent(contentPendingIntent)
            .setOngoing(true)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun isLandscape(): Boolean {
        val bounds = getScreenBounds()
        return bounds.first > bounds.second
    }

    private fun saveCurrentHudPosition(x: Int, y: Int) {
        val suffix = if (isLandscape()) "land" else "port"
        prefs.edit()
            .putInt("hud_x_$suffix", x)
            .putInt("hud_y_$suffix", y)
            .apply()
    }

    private fun loadSavedHudPosition(): Pair<Int, Int> {
        val suffix = if (isLandscape()) "land" else "port"
        val defaultX = if (isLandscape()) dpToPx(80f) else dpToPx(24f)
        val defaultY = if (isLandscape()) dpToPx(12f) else dpToPx(44f)
        return Pair(
            prefs.getInt("hud_x_$suffix", defaultX),
            prefs.getInt("hud_y_$suffix", defaultY)
        )
    }

    @SuppressLint("InflateParams", "ClickableViewAccessibility", "RtlHardcoded")
    private fun setupOverlays(): Boolean {
        if (!Settings.canDrawOverlays(this)) {
            return false
        }

        val maxOffset = dpToPx(90f)
        val savedOffsetX = prefs.getInt("offset_x", 0).coerceIn(-maxOffset, maxOffset)
        val savedOffsetY = prefs.getInt("offset_y", 0).coerceIn(-maxOffset, maxOffset)

        crosshairView = View(this)
        crosshairParams = WindowManager.LayoutParams(
            dpToPx(18f),
            dpToPx(18f),
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.CENTER
            x = savedOffsetX
            y = savedOffsetY
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        windowManager.addView(crosshairView, crosshairParams)

        val savedPos = loadSavedHudPosition()
        hudView = LayoutInflater.from(this).inflate(R.layout.overlay_hud, null)
        hudParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.LEFT
            x = savedPos.first
            y = savedPos.second
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }

        val slotViews = listOf(
            hudView!!.findViewById<View>(R.id.slotColor0),
            hudView!!.findViewById<View>(R.id.slotColor1),
            hudView!!.findViewById<View>(R.id.slotColor2)
        )
        val btnEyedropper = hudView!!.findViewById<TextView>(R.id.btnEyedropper)
        val btnReticleShape = hudView!!.findViewById<TextView>(R.id.btnReticleShape)
        val btnCalibrate = hudView!!.findViewById<TextView>(R.id.btnCalibrate)
        val btnHaptic = hudView!!.findViewById<TextView>(R.id.btnHaptic)
        val btnCloseHud = hudView!!.findViewById<TextView>(R.id.btnCloseHud)

        refreshColorSlotsUI(slotViews)
        updateReticleButtonIcon(btnReticleShape)
        btnHaptic.alpha = if (isHapticEnabled) 1.0f else 0.4f

        val touchSlop = ViewConfiguration.get(this).scaledTouchSlop
        var initialX = 0
        var initialY = 0
        var initialTouchX = 0f
        var initialTouchY = 0f
        var isDragging = false

        val ghostGestureDetector = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDoubleTap(e: MotionEvent): Boolean {
                if (!isGhostMode && !isDragging) setGhostMode(true)
                return true
            }

            override fun onSingleTapUp(e: MotionEvent): Boolean {
                if (isGhostMode && !isDragging) {
                    setGhostMode(false)
                    return true
                }
                return false
            }
        })

        fun bindTouch(target: View, allowDoubleTapGhost: Boolean, onSingleClick: (() -> Unit)? = null) {
            target.setOnTouchListener { _, event ->
                val params = hudParams ?: return@setOnTouchListener false

                when (event.action) {
                    MotionEvent.ACTION_DOWN -> {
                        initialX = params.x
                        initialY = params.y
                        initialTouchX = event.rawX
                        initialTouchY = event.rawY
                        isDragging = false
                        if (allowDoubleTapGhost) ghostGestureDetector.onTouchEvent(event)
                        true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val dx = (event.rawX - initialTouchX).toInt()
                        val dy = (event.rawY - initialTouchY).toInt()
                        if (abs(dx) > touchSlop || abs(dy) > touchSlop) {
                            isDragging = true
                            params.x = initialX + dx
                            params.y = initialY + dy
                            clampHudPosition()
                        } else if (allowDoubleTapGhost && !isDragging) {
                            ghostGestureDetector.onTouchEvent(event)
                        }
                        true
                    }
                    MotionEvent.ACTION_UP -> {
                        if (allowDoubleTapGhost && !isDragging) {
                            ghostGestureDetector.onTouchEvent(event)
                        }
                        if (isDragging) {
                            saveCurrentHudPosition(params.x, params.y)
                        } else if (!isGhostMode) {
                            onSingleClick?.invoke()
                        }
                        isDragging = false
                        true
                    }
                    MotionEvent.ACTION_CANCEL -> {
                        isDragging = false
                        true
                    }
                    else -> false
                }
            }
        }

        bindTouch(hudView!!, allowDoubleTapGhost = false)
        bindTouch(hudView!!.findViewById(R.id.hudNormalGroup), allowDoubleTapGhost = false)
        bindTouch(hudView!!.findViewById(R.id.hudGhostContainer), allowDoubleTapGhost = true)
        bindTouch(hudView!!.findViewById(R.id.tvFps), allowDoubleTapGhost = true)
        bindTouch(hudView!!.findViewById(R.id.tvTemp), allowDoubleTapGhost = true)
        bindTouch(hudView!!.findViewById(R.id.tvCurrentMa), allowDoubleTapGhost = true)

        slotViews.forEachIndexed { index, view ->
            bindTouch(view, allowDoubleTapGhost = false) {
                colorTracker?.selectSlot(index)
                refreshColorSlotsUI(slotViews)
            }
        }

        bindTouch(btnEyedropper, allowDoubleTapGhost = false) {
            activateEyedropper(slotViews)
        }

        bindTouch(btnReticleShape, allowDoubleTapGhost = false) {
            reticleMode = (reticleMode + 1) % 4
            prefs.edit().putInt("reticle_mode", reticleMode).apply()
            updateReticleButtonIcon(btnReticleShape)
            applyReticleStyle()
        }

        bindTouch(btnCalibrate, allowDoubleTapGhost = false) {
            toggleCalibrationPad()
        }

        bindTouch(btnHaptic, allowDoubleTapGhost = false) {
            isHapticEnabled = !isHapticEnabled
            prefs.edit().putBoolean("haptic_enabled", isHapticEnabled).apply()
            btnHaptic.alpha = if (isHapticEnabled) 1.0f else 0.4f
            if (isHapticEnabled) triggerMicroHaptic()
        }

        bindTouch(btnCloseHud, a
