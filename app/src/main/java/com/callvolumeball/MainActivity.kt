package com.callvolumeball

import android.Manifest
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.callvolumeball.databinding.ActivityMainBinding

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var prefs: SharedPreferences

    companion object {
        const val PREFS_NAME = "call_volume_ball_prefs"
        const val KEY_ENABLED = "bubble_enabled"
    }

    private val requestPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { permissions ->
        val allGranted = permissions.all { it.value }
        if (allGranted) {
            checkOverlayPermission()
        } else {
            Toast.makeText(this, "Permissions required for Call Volume Ball to work", Toast.LENGTH_LONG).show()
            binding.switchEnable.isChecked = false
            saveToggleState(false)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)

        // Restore toggle state
        val isEnabled = prefs.getBoolean(KEY_ENABLED, false)
        binding.switchEnable.isChecked = isEnabled

        // Update status text
        updateStatusUI(isEnabled)

        binding.switchEnable.setOnCheckedChangeListener { _, isChecked ->
            if (isChecked) {
                requestAllPermissions()
            } else {
                saveToggleState(false)
                stopCallMonitorService()
                updateStatusUI(false)
            }
        }

        binding.btnBatteryOptimization.setOnClickListener {
            requestBatteryOptimizationExemption()
        }

        binding.btnOverlayPermission.setOnClickListener {
            openOverlaySettings()
        }
    }

    override fun onResume() {
        super.onResume()
        updatePermissionStatus()

        // If toggle is on and we now have overlay permission, start the service
        if (binding.switchEnable.isChecked && Settings.canDrawOverlays(this)) {
            saveToggleState(true)
            startCallMonitorService()
            updateStatusUI(true)
        }
    }

    private fun requestAllPermissions() {
        val permissionsNeeded = mutableListOf<String>()

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.READ_PHONE_STATE)
            != PackageManager.PERMISSION_GRANTED
        ) {
            permissionsNeeded.add(Manifest.permission.READ_PHONE_STATE)
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
            ) {
                permissionsNeeded.add(Manifest.permission.POST_NOTIFICATIONS)
            }
        }

        if (permissionsNeeded.isNotEmpty()) {
            requestPermissionLauncher.launch(permissionsNeeded.toTypedArray())
        } else {
            checkOverlayPermission()
        }
    }

    private fun checkOverlayPermission() {
        if (!Settings.canDrawOverlays(this)) {
            Toast.makeText(this, "Please grant 'Draw over other apps' permission", Toast.LENGTH_LONG).show()
            openOverlaySettings()
        } else {
            // All permissions granted — start service
            saveToggleState(true)
            startCallMonitorService()
            updateStatusUI(true)
        }
    }

    private fun openOverlaySettings() {
        val intent = Intent(
            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
            Uri.parse("package:$packageName")
        )
        startActivity(intent)
    }

    private fun requestBatteryOptimizationExemption() {
        val pm = getSystemService(POWER_SERVICE) as PowerManager
        if (!pm.isIgnoringBatteryOptimizations(packageName)) {
            @Suppress("BatteryLife")
            val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                data = Uri.parse("package:$packageName")
            }
            startActivity(intent)
        } else {
            Toast.makeText(this, "Battery optimization already disabled", Toast.LENGTH_SHORT).show()
        }
    }

    private fun startCallMonitorService() {
        val intent = Intent(this, CallMonitorService::class.java)
        ContextCompat.startForegroundService(this, intent)
    }

    private fun stopCallMonitorService() {
        val intent = Intent(this, CallMonitorService::class.java)
        stopService(intent)

        // Also stop overlay if running
        val overlayIntent = Intent(this, OverlayBubbleService::class.java)
        stopService(overlayIntent)
    }

    private fun saveToggleState(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_ENABLED, enabled).apply()
    }

    private fun updateStatusUI(isEnabled: Boolean) {
        if (isEnabled) {
            binding.tvStatus.text = "Status: Active — Monitoring calls"
            binding.tvStatus.setTextColor(ContextCompat.getColor(this, R.color.status_active))
            binding.ivStatusIcon.setImageResource(R.drawable.ic_status_active)
        } else {
            binding.tvStatus.text = "Status: Disabled"
            binding.tvStatus.setTextColor(ContextCompat.getColor(this, R.color.status_inactive))
            binding.ivStatusIcon.setImageResource(R.drawable.ic_status_inactive)
        }
    }

    private fun updatePermissionStatus() {
        val phoneState = ContextCompat.checkSelfPermission(
            this, Manifest.permission.READ_PHONE_STATE
        ) == PackageManager.PERMISSION_GRANTED

        val overlay = Settings.canDrawOverlays(this)

        val pm = getSystemService(POWER_SERVICE) as PowerManager
        val battery = pm.isIgnoringBatteryOptimizations(packageName)

        binding.tvPermPhone.text = if (phoneState) "✅ Phone State" else "❌ Phone State"
        binding.tvPermOverlay.text = if (overlay) "✅ Draw Over Apps" else "❌ Draw Over Apps"
        binding.tvPermBattery.text = if (battery) "✅ Battery Optimized" else "❌ Battery Optimized"
    }
}
