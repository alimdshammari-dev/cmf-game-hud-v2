package com.example.gamehud

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat

class MainActivity : AppCompatActivity() {

    private lateinit var btnToggleHud: Button
    private lateinit var tvStatus: TextView

    private val overlayPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
            if (Settings.canDrawOverlays(this)) {
                checkNotificationAndStartProjection()
            } else {
                Toast.makeText(this, "صلاحية الظهور فوق التطبيقات مطلوبة", Toast.LENGTH_SHORT).show()
            }
        }

    private val notificationPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) {
            requestScreenCapture()
        }

    private val mediaProjectionLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            if (result.resultCode == Activity.RESULT_OK && result.data != null) {
                val serviceIntent = Intent(this, GameHudService::class.java).apply {
                    action = GameHudService.ACTION_START
                    putExtra(GameHudService.EXTRA_RESULT_CODE, result.resultCode)
                    putExtra(GameHudService.EXTRA_DATA_INTENT, result.data)
                }
                ContextCompat.startForegroundService(this, serviceIntent)
                updateUiState(true)
            } else {
                Toast.makeText(this, "تم إلغاء تصريح التقاط الشاشة", Toast.LENGTH_SHORT).show()
                updateUiState(false)
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        btnToggleHud = findViewById(R.id.btnToggleHud)
        tvStatus = findViewById(R.id.tvStatus)

        btnToggleHud.setOnClickListener {
            if (GameHudService.isServiceRunning) {
                stopHudService()
            } else {
                startHudFlow()
            }
        }
    }

    override fun onResume() {
        super.onResume()
        updateUiState(GameHudService.isServiceRunning)
    }

    private fun startHudFlow() {
        if (!Settings.canDrawOverlays(this)) {
            val intent = Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:$packageName")
            )
            overlayPermissionLauncher.launch(intent)
            return
        }
        checkNotificationAndStartProjection()
    }

    private fun checkNotificationAndStartProjection() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED

            if (!granted) {
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                return
            }
        }
        requestScreenCapture()
    }

    private fun requestScreenCapture() {
        val projectionManager =
            getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        mediaProjectionLauncher.launch(projectionManager.createScreenCaptureIntent())
    }

    private fun stopHudService() {
        val stopIntent = Intent(this, GameHudService::class.java).apply {
            action = GameHudService.ACTION_STOP
        }
        startService(stopIntent)
        updateUiState(false)
    }

    private fun updateUiState(running: Boolean) {
        if (running) {
            tvStatus.text = "المساعد العائم نشط حالياً"
            btnToggleHud.text = "إيقاف المساعد العائم"
        } else {
            tvStatus.text = "جاهز للتشغيل"
            btnToggleHud.text = "تشغيل المساعد العائم"
        }
    }
}
