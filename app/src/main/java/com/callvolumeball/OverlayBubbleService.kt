package com.callvolumeball

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.graphics.PixelFormat
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.animation.OvershootInterpolator
import android.widget.ImageView
import android.widget.SeekBar
import android.widget.TextView
import androidx.core.app.NotificationCompat
import kotlin.math.abs

class OverlayBubbleService : Service() {

    companion object {
        const val ACTION_SHOW = "com.callvolumeball.ACTION_SHOW"
        const val ACTION_HIDE = "com.callvolumeball.ACTION_HIDE"
        private const val CLICK_THRESHOLD = 15
        private const val BUBBLE_ALPHA_IDLE = 0.75f
        private const val BUBBLE_ALPHA_ACTIVE = 1.0f
        private const val AUTO_COLLAPSE_DELAY_MS = 4000L
        private const val OVERLAY_CHANNEL_ID = "overlay_bubble_channel"
        private const val OVERLAY_NOTIFICATION_ID = 1002
    }

    private var windowManager: WindowManager? = null
    private var bubbleView: View? = null
    private var expandedView: View? = null
    private var audioManager: AudioManager? = null
    private var isExpanded = false
    private var isBubbleShown = false

    private var layoutParams: WindowManager.LayoutParams? = null
    private var expandedParams: WindowManager.LayoutParams? = null

    // Handler to auto-collapse controls panel
    private val handler = Handler(Looper.getMainLooper())
    private val autoCollapseRunnable = Runnable { if (isExpanded) collapseControls() }

    override fun onCreate() {
        super.onCreate()
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_SHOW -> {
                createOverlayChannel()
                startForeground(OVERLAY_NOTIFICATION_ID, buildOverlayNotification())
                showBubble()
            }
            ACTION_HIDE -> hideBubble()  // stopForeground+stopSelf happen inside animation callback
        }
        // START_NOT_STICKY: CallMonitorService is responsible for re-launching us
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        super.onDestroy()
        handler.removeCallbacks(autoCollapseRunnable)
        removeBubble()
        removeExpanded()
    }

    // ─────────────────────────────────────────────────────────────
    // Show / Hide bubble
    // ─────────────────────────────────────────────────────────────

    private fun showBubble() {
        if (isBubbleShown) return   // already visible — do nothing
        isBubbleShown = true

        val inflater = LayoutInflater.from(this)
        bubbleView = inflater.inflate(R.layout.overlay_bubble, null)

        layoutParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 50
            y = 300
        }

        bubbleView?.alpha = BUBBLE_ALPHA_IDLE
        setupBubbleDrag()

        try {
            windowManager?.addView(bubbleView, layoutParams)
            animateBubbleIn()
        } catch (e: Exception) {
            e.printStackTrace()
            isBubbleShown = false
        }
    }

    private fun hideBubble() {
        if (!isBubbleShown) {
            // Nothing to hide; just clean up foreground state
            stopForegroundAndSelf()
            return
        }

        removeExpanded()
        isExpanded = false

        animateBubbleOut {
            removeBubble()
            isBubbleShown = false
            // Remove foreground status and stop — CallMonitorService will restart us next call
            stopForegroundAndSelf()
        }
    }

    private fun stopForegroundAndSelf() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } else {
            @Suppress("DEPRECATION")
            stopForeground(true)
        }
        stopSelf()
    }

    // ─────────────────────────────────────────────────────────────
    // Drag & tap setup
    // ─────────────────────────────────────────────────────────────

    @Suppress("ClickableViewAccessibility")
    private fun setupBubbleDrag() {
        val bubble = bubbleView ?: return
        val params = layoutParams ?: return

        var initialX = 0
        var initialY = 0
        var initialTouchX = 0f
        var initialTouchY = 0f
        var hasMoved = false

        bubble.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    initialX = params.x
                    initialY = params.y
                    initialTouchX = event.rawX
                    initialTouchY = event.rawY
                    hasMoved = false
                    bubble.alpha = BUBBLE_ALPHA_ACTIVE
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - initialTouchX).toInt()
                    val dy = (event.rawY - initialTouchY).toInt()
                    if (abs(dx) > CLICK_THRESHOLD || abs(dy) > CLICK_THRESHOLD) {
                        hasMoved = true
                        params.x = initialX + dx
                        params.y = initialY + dy
                        try {
                            windowManager?.updateViewLayout(bubble, params)
                        } catch (_: Exception) { }
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!hasMoved) {
                        // Pure tap → toggle expanded controls
                        toggleExpanded()
                    } else {
                        // After drag, dim back to idle if not expanded
                        if (!isExpanded) bubble.alpha = BUBBLE_ALPHA_IDLE
                    }
                    true
                }
                else -> false
            }
        }
    }

    // ─────────────────────────────────────────────────────────────
    // Expanded controls panel
    // ─────────────────────────────────────────────────────────────

    private fun toggleExpanded() {
        if (isExpanded) collapseControls() else expandControls()
    }

    private fun expandControls() {
        if (isExpanded) return
        isExpanded = true
        bubbleView?.alpha = BUBBLE_ALPHA_ACTIVE

        // Cancel any pending auto-collapse
        handler.removeCallbacks(autoCollapseRunnable)

        val inflater = LayoutInflater.from(this)

        // Remove any stale expanded view first
        removeExpanded()

        expandedView = inflater.inflate(R.layout.overlay_expanded, null)

        val bubbleParams = layoutParams ?: return
        expandedParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            // Position below the bubble
            x = maxOf(0, bubbleParams.x - 60)
            y = bubbleParams.y + 80
        }

        setupExpandedButtons()

        try {
            windowManager?.addView(expandedView, expandedParams)
            expandedView?.alpha = 0f
            expandedView?.scaleX = 0.5f
            expandedView?.scaleY = 0.5f
            expandedView?.animate()
                ?.alpha(1f)
                ?.scaleX(1f)
                ?.scaleY(1f)
                ?.setDuration(220)
                ?.setInterpolator(OvershootInterpolator())
                ?.start()
        } catch (e: Exception) {
            e.printStackTrace()
            isExpanded = false
        }

        // Auto-collapse after delay
        handler.postDelayed(autoCollapseRunnable, AUTO_COLLAPSE_DELAY_MS)
    }

    private fun setupExpandedButtons() {
        val ev = expandedView ?: return
        val am = audioManager ?: return

        val btnUp   = ev.findViewById<ImageView>(R.id.btn_volume_up)
        val btnDown = ev.findViewById<ImageView>(R.id.btn_volume_down)
        val btnClose = ev.findViewById<ImageView>(R.id.btn_close)
        val seekBar = ev.findViewById<SeekBar>(R.id.seekbar_volume)
        val tvLevel = ev.findViewById<TextView>(R.id.tv_volume_level)

        val maxVol = am.getStreamMaxVolume(AudioManager.STREAM_VOICE_CALL)
        val curVol = am.getStreamVolume(AudioManager.STREAM_VOICE_CALL)

        // Initialise seek bar
        seekBar?.max = maxVol
        seekBar?.progress = curVol
        tvLevel?.text = "$curVol"

        // Helper to refresh UI after a volume change
        fun refreshVolume() {
            val v = am.getStreamVolume(AudioManager.STREAM_VOICE_CALL)
            seekBar?.progress = v
            tvLevel?.text = "$v"
            resetAutoCollapse()
        }

        btnUp?.setOnClickListener {
            am.adjustStreamVolume(
                AudioManager.STREAM_VOICE_CALL,
                AudioManager.ADJUST_RAISE,
                AudioManager.FLAG_SHOW_UI   // shows system volume slider
            )
            vibrateClick()
            refreshVolume()
        }

        btnDown?.setOnClickListener {
            am.adjustStreamVolume(
                AudioManager.STREAM_VOICE_CALL,
                AudioManager.ADJUST_LOWER,
                AudioManager.FLAG_SHOW_UI   // shows system volume slider
            )
            vibrateClick()
            refreshVolume()
        }

        seekBar?.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) {
                    am.setStreamVolume(
                        AudioManager.STREAM_VOICE_CALL,
                        progress,
                        AudioManager.FLAG_SHOW_UI
                    )
                    tvLevel?.text = "$progress"
                }
            }
            override fun onStartTrackingTouch(sb: SeekBar?) { resetAutoCollapse() }
            override fun onStopTrackingTouch(sb: SeekBar?) { resetAutoCollapse() }
        })

        btnClose?.setOnClickListener { collapseControls() }
    }

    private fun resetAutoCollapse() {
        handler.removeCallbacks(autoCollapseRunnable)
        handler.postDelayed(autoCollapseRunnable, AUTO_COLLAPSE_DELAY_MS)
    }

    private fun collapseControls() {
        if (!isExpanded) return
        isExpanded = false
        handler.removeCallbacks(autoCollapseRunnable)
        bubbleView?.alpha = BUBBLE_ALPHA_IDLE

        val ev = expandedView ?: run { removeExpanded(); return }
        ev.animate()
            ?.alpha(0f)
            ?.scaleX(0.5f)
            ?.scaleY(0.5f)
            ?.setDuration(180)
            ?.withEndAction { removeExpanded() }
            ?.start()
    }

    // ─────────────────────────────────────────────────────────────
    // Helpers
    // ─────────────────────────────────────────────────────────────

    private fun removeBubble() {
        try { bubbleView?.let { windowManager?.removeView(it) } } catch (_: Exception) { }
        bubbleView = null
    }

    private fun removeExpanded() {
        try { expandedView?.let { windowManager?.removeView(it) } } catch (_: Exception) { }
        expandedView = null
    }

    private fun animateBubbleIn() {
        bubbleView?.scaleX = 0f
        bubbleView?.scaleY = 0f
        bubbleView?.animate()
            ?.scaleX(1f)
            ?.scaleY(1f)
            ?.setDuration(320)
            ?.setInterpolator(OvershootInterpolator(1.5f))
            ?.start()
    }

    private fun animateBubbleOut(onEnd: () -> Unit) {
        val bv = bubbleView
        if (bv == null) { onEnd(); return }
        bv.animate()
            ?.scaleX(0f)
            ?.scaleY(0f)
            ?.alpha(0f)
            ?.setDuration(220)
            ?.withEndAction { onEnd() }
            ?.start()
    }

    private fun vibrateClick() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val vm = getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager
                vm.defaultVibrator.vibrate(
                    VibrationEffect.createOneShot(25, VibrationEffect.DEFAULT_AMPLITUDE)
                )
            } else {
                @Suppress("DEPRECATION")
                val v = getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
                v.vibrate(VibrationEffect.createOneShot(25, VibrationEffect.DEFAULT_AMPLITUDE))
            }
        } catch (_: Exception) { }
    }
    // ─────────────────────────────────────────────────────────────
    // Foreground notification
    // ─────────────────────────────────────────────────────────────

    private fun createOverlayChannel() {
        val channel = NotificationChannel(
            OVERLAY_CHANNEL_ID,
            "Volume Bubble",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Active while volume bubble is on screen"
            setShowBadge(false)
        }
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    }

    private fun buildOverlayNotification(): Notification {
        val pi = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return NotificationCompat.Builder(this, OVERLAY_CHANNEL_ID)
            .setContentTitle("Call Volume Ball")
            .setContentText("Volume bubble is active")
            .setSmallIcon(R.drawable.ic_notification)
            .setContentIntent(pi)
            .setOngoing(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }
}
