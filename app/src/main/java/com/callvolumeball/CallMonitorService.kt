package com.callvolumeball

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.app.AlarmManager
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.telephony.PhoneStateListener
import android.telephony.TelephonyCallback
import android.telephony.TelephonyManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat

class CallMonitorService : Service() {

    companion object {
        const val CHANNEL_ID = "call_monitor_channel"
        const val NOTIFICATION_ID = 1001
        private const val AUDIO_CHECK_INTERVAL_MS = 1500L
    }

    private var telephonyManager: TelephonyManager? = null
    private var audioManager: AudioManager? = null
    private var isCallActive = false
    private var isVoipActive = false

    // For API < 31
    @Suppress("DEPRECATION")
    private var phoneStateListener: PhoneStateListener? = null

    // For API >= 31
    private var telephonyCallback: TelephonyCallback? = null

    // Handler for polling AudioManager mode (VoIP detection)
    private val handler = Handler(Looper.getMainLooper())
    private val audioModeChecker = object : Runnable {
        override fun run() {
            checkAudioMode()
            handler.postDelayed(this, AUDIO_CHECK_INTERVAL_MS)
        }
    }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        telephonyManager = getSystemService(Context.TELEPHONY_SERVICE) as TelephonyManager
        audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        try {
            startForeground(NOTIFICATION_ID, buildNotification())
        } catch (e: Exception) {
            // ForegroundServiceStartNotAllowedException (API 31+) or SecurityException (API 34+)
            e.printStackTrace()
        }
        registerCallStateListener()
        handler.post(audioModeChecker)
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        super.onDestroy()
        unregisterCallStateListener()
        handler.removeCallbacks(audioModeChecker)
        hideOverlay()
    }

    /**
     * When the user swipes the app from Recents, reschedule the service to restart
     * after 1 second via AlarmManager so background monitoring continues.
     */
    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        val restart = Intent(applicationContext, CallMonitorService::class.java)
        val pi = PendingIntent.getService(
            applicationContext, 1, restart,
            PendingIntent.FLAG_ONE_SHOT or PendingIntent.FLAG_IMMUTABLE
        )
        val am = getSystemService(ALARM_SERVICE) as AlarmManager
        am.set(
            AlarmManager.ELAPSED_REALTIME_WAKEUP,
            SystemClock.elapsedRealtime() + 1_000L,
            pi
        )
    }

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Call Volume Monitor",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Monitors active calls to show volume control bubble"
            setShowBadge(false)
        }
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(channel)
    }

    private fun buildNotification(): Notification {
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Call Volume Ball")
            .setContentText("Monitoring for active calls…")
            .setSmallIcon(R.drawable.ic_notification)
            .setContentIntent(pendingIntent)
            .setOngoing(true)
            .setSilent(true)
            .build()
    }

    @Suppress("DEPRECATION")
    private fun registerCallStateListener() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            // API 31+: Use TelephonyCallback
            telephonyCallback = object : TelephonyCallback(), TelephonyCallback.CallStateListener {
                override fun onCallStateChanged(state: Int) {
                    handleCallState(state)
                }
            }
            try {
                telephonyManager?.registerTelephonyCallback(
                    mainExecutor,
                    telephonyCallback!!
                )
            } catch (e: SecurityException) {
                e.printStackTrace()
            }
        } else {
            // API < 31: Use PhoneStateListener
            phoneStateListener = object : PhoneStateListener() {
                @Deprecated("Deprecated in Java")
                override fun onCallStateChanged(state: Int, phoneNumber: String?) {
                    handleCallState(state)
                }
            }
            try {
                telephonyManager?.listen(
                    phoneStateListener!!,
                    PhoneStateListener.LISTEN_CALL_STATE
                )
            } catch (e: SecurityException) {
                e.printStackTrace()
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun unregisterCallStateListener() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            telephonyCallback?.let {
                telephonyManager?.unregisterTelephonyCallback(it)
            }
        } else {
            phoneStateListener?.let {
                telephonyManager?.listen(it, PhoneStateListener.LISTEN_NONE)
            }
        }
    }

    private fun handleCallState(state: Int) {
        when (state) {
            TelephonyManager.CALL_STATE_OFFHOOK -> {
                isCallActive = true
                showOverlay()
            }
            TelephonyManager.CALL_STATE_IDLE -> {
                isCallActive = false
                if (!isVoipActive) {
                    hideOverlay()
                }
            }
            TelephonyManager.CALL_STATE_RINGING -> {
                // Don't show bubble while ringing, wait for OFFHOOK
            }
        }
    }

    /**
     * Polls AudioManager mode every 1.5 s to detect VoIP calls.
     * Also acts as a recovery mechanism: if OverlayBubbleService was killed
     * while a call was active, calling showOverlay() again recreates the bubble
     * (OverlayBubbleService guards against duplicate bubbles internally).
     */
    private fun checkAudioMode() {
        val mode = audioManager?.mode ?: AudioManager.MODE_NORMAL
        isVoipActive = (mode == AudioManager.MODE_IN_COMMUNICATION ||
                mode == AudioManager.MODE_IN_CALL)

        when {
            // Call is active — always try to show so we recover if bubble was killed
            isCallActive || isVoipActive -> showOverlay()
            // No call — hide overlay
            else -> hideOverlay()
        }
    }

    private fun showOverlay() {
        val prefs = getSharedPreferences(MainActivity.PREFS_NAME, MODE_PRIVATE)
        if (!prefs.getBoolean(MainActivity.KEY_ENABLED, false)) return

        val intent = Intent(this, OverlayBubbleService::class.java).apply {
            action = OverlayBubbleService.ACTION_SHOW
        }
        // Must use startForegroundService so Android doesn't block it in battery saver
        ContextCompat.startForegroundService(this, intent)
    }

    private fun hideOverlay() {
        val intent = Intent(this, OverlayBubbleService::class.java).apply {
            action = OverlayBubbleService.ACTION_HIDE
        }
        startService(intent)
    }
}
