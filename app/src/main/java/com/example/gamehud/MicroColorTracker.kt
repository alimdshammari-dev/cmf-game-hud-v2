package com.example.gamehud

import android.graphics.Color
import java.nio.ByteBuffer
import kotlin.math.abs

class MicroColorTracker {

    fun detectTargetColor(
        buffer: ByteBuffer,
        width: Int,
        height: Int,
        pixelStride: Int,
        rowStride: Int,
        centerX: Int,
        centerY: Int,
        radius: Int,
        targetColor: Int,
        tolerance: Int
    ): Boolean {
        val targetR = Color.red(targetColor)
        val targetG = Color.green(targetColor)
        val targetB = Color.blue(targetColor)

        val minX = (centerX - radius).coerceIn(0, width - 1)
        val maxX = (centerX + radius).coerceIn(0, width - 1)
        val minY = (centerY - radius).coerceIn(0, height - 1)
        val maxY = (centerY + radius).coerceIn(0, height - 1)

        var matchedPixels = 0
        val step = 3

        for (y in minY..maxY step step) {
            val rowOffset = y * rowStride
            for (x in minX..maxX step step) {
                val offset = rowOffset + x * pixelStride
                if (offset + 2 >= buffer.limit()) continue

                val r = buffer.get(offset).toInt() and 0xFF
                val g = buffer.get(offset + 1).toInt() and 0xFF
                val b = buffer.get(offset + 2).toInt() and 0xFF

                if (abs(r - targetR) <= tolerance &&
                    abs(g - targetG) <= tolerance &&
                    abs(b - targetB) <= tolerance
                ) {
                    matchedPixels++
                    if (matchedPixels >= 4) return true
                }
            }
        }
        return false
    }
}
