package com.example.gamehud

import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import kotlinx.coroutines.*
import java.nio.ByteBuffer
import kotlin.math.roundToInt

class MicroColorTracker(
    context: Context,
    private val mediaProjection: MediaProjection,
    initialWidth: Int,
    initialHeight: Int,
    private val onColorDetected: (Boolean) -> Unit,
    private val onProjectionStopped: () -> Unit
) {
    private val prefs = context.getSharedPreferences("cmf_game_hud_prefs", Context.MODE_PRIVATE)
    private val mainHandler = Handler(Looper.getMainLooper())

    private var scaledWidth = (initialWidth / 4).coerceAtLeast(16)
    private var scaledHeight = (initialHeight / 4).coerceAtLeast(16)
    private val boxSize = 8

    @Volatile var offsetXReal: Int = prefs.getInt("offset_x", 0)
        set(value) {
            field = value
            forceRescan = true
        }

    @Volatile var offsetYReal: Int = prefs.getInt("offset_y", 0)
        set(value) {
            field = value
            forceRescan = true
        }

    private var imageReader: ImageReader? = null
    private var virtualDisplay: VirtualDisplay? = null
    private val trackerScope = CoroutineScope(Dispatchers.Default + SupervisorJob())

    @Volatile private var isRunning = false
    @Volatile private var isCallbackRegistered = false
    @Volatile private var isProjectionStopped = false
    @Volatile private var lastDetectedState = false
    @Volatile private var forceRescan = true

    private val frameLock = Any()
    private var cachedPixels: ByteArray? = null
    private var cachedRowStride = 0
    private var cachedPixelStride = 4

    var activeSlot: Int = prefs.getInt("active_slot", 0).coerceIn(0, 2)
        private set

    private var isAchromatic = false
    private var targetHueMin = 345f
    private var targetHueMax = 15f
    private var minSaturation = 0.55f
    private var maxSaturation = 1.0f
    private var minBrightness = 0.40f
    private var maxBrightness = 1.0f

    init {
        initDefaultSlotsIfNeeded()
        loadSlot(activeSlot)
    }

    private fun initDefaultSlotsIfNeeded() {
        if (prefs.contains("slot_0_color")) return
        prefs.edit()
            .putBoolean("slot_0_achrom", false)
            .putFloat("slot_0_hmin", 345f).putFloat("slot_0_hmax", 15f)
            .putFloat("slot_0_smin", 0.55f).putFloat("slot_0_smax", 1.0f)
            .putFloat("slot_0_vmin", 0.40f).putFloat("slot_0_vmax", 1.0f)
            .putInt("slot_0_color", Color.parseColor("#FF1744"))

            .putBoolean("slot_1_achrom", false)
            .putFloat("slot_1_hmin", 40f).putFloat("slot_1_hmax", 64f)
            .putFloat("slot_1_smin", 0.50f).putFloat("slot_1_smax", 1.0f)
            .putFloat("slot_1_vmin", 0.45f).putFloat("slot_1_vmax", 1.0f)
            .putInt("slot_1_color", Color.parseColor("#FFD600"))

            .putBoolean("slot_2_achrom", false)
            .putFloat("slot_2_hmin", 110f).putFloat("slot_2_hmax", 195f)
            .putFloat("slot_2_smin", 0.45f).putFloat("slot_2_smax", 1.0f)
            .putFloat("slot_2_vmin", 0.40f).putFloat("slot_2_vmax", 1.0f)
            .putInt("slot_2_color", Color.parseColor("#00E5FF"))
            .apply()
    }

    fun getSlotColor(slot: Int): Int {
        return prefs.getInt("slot_${slot}_color", Color.parseColor("#FF1744"))
    }

    fun selectSlot(slot: Int) {
        activeSlot = slot.coerceIn(0, 2)
        prefs.edit().putInt("active_slot", activeSlot).apply()
        loadSlot(activeSlot)
        forceRescan = true
    }

    private fun loadSlot(slot: Int) {
        synchronized(frameLock) {
            isAchromatic = prefs.getBoolean("slot_${slot}_achrom", false)
            targetHueMin = prefs.getFloat("slot_${slot}_hmin", 345f)
            targetHueMax = prefs.getFloat("slot_${slot}_hmax", 15f)
            minSaturation = prefs.getFloat("slot_${slot}_smin", 0.55f)
            maxSaturation = prefs.getFloat("slot_${slot}_smax", 1.0f)
            minBrightness = prefs.getFloat("slot_${slot}_vmin", 0.40f)
            maxBrightness = prefs.getFloat("slot_${slot}_vmax", 1.0f)
        }
    }

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            isProjectionStopped = true
            isCallbackRegistered = false
            stopTracking()
            mainHandler.post {
                onProjectionStopped()
            }
        }
    }

    fun startTracking() {
        if (isRunning) return
        isRunning = true

        mediaProjection.registerCallback(projectionCallback, mainHandler)
        isCallbackRegistered = true
        setupVirtualDisplay(scaledWidth, scaledHeight)

        trackerScope.launch {
            val hsv = FloatArray(3)
            while (isActive && isRunning) {
                val loopStart = SystemClock.elapsedRealtime()
                val hasNewFrame = updateFrameCache()
                if (hasNewFrame || forceRescan) {
                    forceRescan = false
                    val detected = scanCenterMicroBox(hsv)
                    if (detected != lastDetectedState) {
                        lastDetectedState = detected
                        withContext(Dispatchers.Main) {
                            if (isRunning) onColorDetected(detected)
                        }
                    }
                }
                val elapsed = SystemClock.elapsedRealtime() - loopStart
                delay((33L - elapsed).coerceAtLeast(5L))
            }
        }
    }

    fun updateDimensions(newRealWidth: Int, newRealHeight: Int) {
        val newScaledW = (newRealWidth / 4).coerceAtLeast(16)
        val newScaledH = (newRealHeight / 4).coerceAtLeast(16)
        if (newScaledW == scaledWidth && newScaledH == scaledHeight) return

        synchronized(frameLock) {
            scaledWidth = newScaledW
            scaledHeight = newScaledH
            cachedPixels = null
            forceRescan = true
            if (lastDetectedState) {
                lastDetectedState = false
                mainHandler.post { if (isRunning) onColorDetected(false) }
            }

            val oldReader = imageReader
            val newReader = ImageReader.newInstance(
                scaledWidth, scaledHeight, PixelFormat.RGBA_8888, 3
            )
            imageReader = newReader

            virtualDisplay?.surface = newReader.surface
            virtualDisplay?.resize(scaledWidth, scaledHeight, 160)

            if (oldReader != null) {
                mainHandler.postDelayed({
                    try {
                        oldReader.close()
                    } catch (_: Exception) {}
                }, 100L)
            }
        }
    }

    private fun setupVirtualDisplay(width: Int, height: Int) {
        imageReader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 3)
        virtualDisplay = mediaProjection.createVirtualDisplay(
            "MicroTrackerDisplay",
            width,
            height,
            160,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            imageReader?.surface,
            null,
            null
        )
    }

    private fun updateFrameCache(): Boolean {
        synchronized(frameLock) {
            val image = try {
                imageReader?.acquireLatestImage()
            } catch (_: Exception) {
                null
            } ?: return false

            try {
                val plane = image.planes[0]
                val buffer: ByteBuffer = plane.buffer
                buffer.rewind()
                val totalBytes = buffer.remaining()

                if (cachedPixels == null || cachedPixels?.size != totalBytes) {
                    cachedPixels = ByteArray(totalBytes)
                }
                buffer.get(cachedPixels!!)
                cachedRowStride = plane.rowStride
                cachedPixelStride = plane.pixelStride
                return true
            } finally {
                try {
                    image.close()
                } catch (_: Exception) {}
            }
        }
    }

    private fun scanCenterMicroBox(hsv: FloatArray): Boolean {
        synchronized(frameLock) {
            val data = cachedPixels ?: return lastDetectedState
            val maxStartX = (scaledWidth - boxSize).coerceAtLeast(0)
            val maxStartY = (scaledHeight - boxSize).coerceAtLeast(0)

            val offsetXScaled = (offsetXReal / 4f).roundToInt()
            val offsetYScaled = (offsetYReal / 4f).roundToInt()

            val startX = ((scaledWidth / 2) + offsetXScaled - (boxSize / 2)).coerceIn(0, maxStartX)
            val startY = ((scaledHeight / 2) + offsetYScaled - (boxSize / 2)).coerceIn(0, maxStartY)
            var matchedPixels = 0

            for (y in startY until (startY + boxSize).coerceAtMost(scaledHeight)) {
                val rowOffset = y * cachedRowStride
                for (x in startX until (startX + boxSize).coerceAtMost(scaledWidth)) {
                    val offset = rowOffset + (x * cachedPixelStride)
                    if (offset < 0 || offset + 2 >= data.size) continue

                    val r = data[offset].toInt() and 0xFF
                    val g = data[offset + 1].toInt() and 0xFF
                    val b = data[offset + 2].toInt() and 0xFF

                    Color.RGBToHSV(r, g, b, hsv)
                    if (isTargetColor(hsv)) {
                        matchedPixels++
                        if (matchedPixels >= 2) return true
                    }
                }
            }
            return false
        }
    }

    fun pickColorNormalized(normX: Float, normY: Float): Int? {
        synchronized(frameLock) {
            updateFrameCache()
            val data = cachedPixels ?: return null
            val centerX = (normX.coerceIn(0f, 1f) * (scaledWidth - 1)).roundToInt().coerceIn(1, scaledWidth - 2)
            val centerY = (normY.coerceIn(0f, 1f) * (scaledHeight - 1)).roundToInt().coerceIn(1, scaledHeight - 2)

            var rSum = 0
            var gSum = 0
            var bSum = 0
            var count = 0

            for (y in (centerY - 1)..(centerY + 1)) {
                val rowOffset = y * cachedRowStride
                for (x in (centerX - 1)..(centerX + 1)) {
                    val offset = rowOffset + (x * cachedPixelStride)
                    if (offset < 0 || offset + 2 >= data.size) continue

                    rSum += data[offset].toInt() and 0xFF
                    gSum += data[offset + 1].toInt() and 0xFF
                    bSum += data[offset + 2].toInt() and 0xFF
                    count++
                }
            }

            if (count == 0) return null
            val avgR = rSum / count
            val avgG = gSum / count
            val avgB = bSum / count

            val hsv = FloatArray(3)
            Color.RGBToHSV(avgR, avgG, avgB, hsv)

            if (hsv[2] < 0.10f) {
                isAchromatic = true
                targetHueMin = 0f
                targetHueMax = 360f
                minSaturation = 0.0f
                maxSaturation = 1.0f
                minBrightness = 0.0f
                maxBrightness = (hsv[2] + 0.08f).coerceAtMost(0.16f)
            } else if (hsv[1] < 0.22f) {
                isAchromatic = true
                targetHueMin = 0f
                targetHueMax = 360f
                minSaturation = 0.0f
                maxSaturation = (hsv[1] + 0.10f).coerceAtMost(0.32f)
                minBrightness = (hsv[2] - 0.18f).coerceAtLeast(0.12f)
                maxBrightness = (hsv[2] + 0.18f).coerceAtMost(1.0f)
            } else {
                isAchromatic = false
                targetHueMin = (hsv[0] - 12f + 360f) % 360f
                targetHueMax = (hsv[0] + 12f) % 360f
                minSaturation = (hsv[1] - 0.14f).coerceAtLeast(0.14f)
                maxSaturation = 1.0f
                minBrightness = (hsv[2] - 0.18f).coerceAtLeast(0.05f)
                maxBrightness = 1.0f
            }

            forceRescan = true
            val newColorInt = Color.rgb(avgR, avgG, avgB)

            prefs.edit()
                .putBoolean("slot_${activeSlot}_achrom", isAchromatic)
                .putFloat("slot_${activeSlot}_hmin", targetHueMin)
                .putFloat("slot_${activeSlot}_hmax", targetHueMax)
                .putFloat("slot_${activeSlot}_smin", minSaturation)
                .putFloat("slot_${activeSlot}_smax", maxSaturation)
                .putFloat("slot_${activeSlot}_vmin", minBrightness)
                .putFloat("slot_${activeSlot}_vmax", maxBrightness)
                .putInt("slot_${activeSlot}_color", newColorInt)
                .apply()

            return newColorInt
        }
    }

    private fun isTargetColor(hsv: FloatArray): Boolean {
        val hue = hsv[0]
        val sat = hsv[1]
        val valB = hsv[2]

        if (sat < minSaturation || sat > maxSaturation) return false
        if (valB < minBrightness || valB > maxBrightness) return false
        if (isAchromatic) return true

        return if (targetHueMin > targetHueMax) {
            hue >= targetHueMin || hue <= targetHueMax
        } else {
            hue in targetHueMin..targetHueMax
        }
    }

    fun stopTracking() {
        isRunning = false
        trackerScope.cancel()
        if (isCallbackRegistered) {
            isCallbackRegistered = false
            try {
                mediaProjection.unregisterCallback(projectionCallback)
            } catch (_: Exception) {}
        }
        synchronized(frameLock) {
            try {
                virtualDisplay?.release()
                imageReader?.close()
            } catch (_: Exception) {}
            virtualDisplay = null
            imageReader = null
            cachedPixels = null
        }
        if (!isProjectionStopped) {
            isProjectionStopped = true
            try {
                mediaProjection.stop()
            } catch (_: Exception) {}
        }
    }
}
