package com.cabautomation.mobile

import android.animation.ObjectAnimator
import android.animation.PropertyValuesHolder
import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.PixelFormat
import android.os.Build
import android.os.IBinder
import android.provider.Settings
import android.util.DisplayMetrics
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import androidx.core.app.NotificationCompat
import kotlin.math.abs

class OverlayService : Service() {

    companion object {
        const val ACTION_START_OVERLAY = "com.cabautomation.mobile.START_OVERLAY"
        const val ACTION_STOP_BUZZER = "com.cabautomation.mobile.OVERLAY_STOP_BUZZER"
        const val ACTION_CLOSE_OVERLAY = "com.cabautomation.mobile.OVERLAY_CLOSE"
        private const val CHANNEL_ID = "cab_overlay_channel"
        private const val NOTIFICATION_ID = 1001
    }

    private lateinit var windowManager: WindowManager
    private var bubbleView: View? = null
    private var bubbleParams: WindowManager.LayoutParams? = null
    private var backdropView: View? = null
    private var menuView: View? = null

    private var flBubbleCircle: FrameLayout? = null
    private var ivBubbleIcon: ImageView? = null
    private var tvBubbleBadge: TextView? = null

    private var ivMenuPauseResume: ImageView? = null
    private var tvMenuPauseResume: TextView? = null
    private var ivMenuStopBuzzer: ImageView? = null
    private var tvMenuStopBuzzer: TextView? = null

    private var pulseAnimator: ObjectAnimator? = null
    private var snapAnimator: ValueAnimator? = null
    private var isMenuExpanded = false

    private val stateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            updateOverlayUi()
            updateNotification()
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        createNotificationChannel()
        startForeground(NOTIFICATION_ID, buildNotification())

        if (!Settings.canDrawOverlays(this)) {
            stopSelf()
            return
        }

        AutomationState.ensureInitialized(this)
        AutomationState.setOverlayRunning(this, true)
        createBubbleView()

        val filter = IntentFilter(Prefs.ACTION_STATE_UPDATED)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(stateReceiver, filter, RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(stateReceiver, filter)
        }
        updateOverlayUi()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP_BUZZER -> {
                BuzzerController.stop(this)
                updateOverlayUi()
                updateNotification()
            }
            ACTION_CLOSE_OVERLAY -> {
                closeOverlay()
            }
            else -> {
                updateOverlayUi()
                updateNotification()
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        try {
            unregisterReceiver(stateReceiver)
        } catch (_: IllegalArgumentException) {
        }
        stopPulseAnimation()
        snapAnimator?.cancel()
        collapseMenu()
        removeBubbleView()
        BuzzerController.stop(this)
        AutomationState.setOverlayRunning(this, false)
        super.onDestroy()
    }

    private fun closeOverlay() {
        BuzzerController.stop(this)
        Prefs.appendLog(this, "Floating overlay closed")
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun createBubbleView() {
        if (bubbleView != null) return

        val view = LayoutInflater.from(this).inflate(R.layout.overlay_bubble, null)
        flBubbleCircle = view.findViewById(R.id.flBubbleCircle)
        ivBubbleIcon = view.findViewById(R.id.ivBubbleIcon)
        tvBubbleBadge = view.findViewById(R.id.tvBubbleBadge)

        val (screenW, screenH) = getScreenSize()
        val marginPx = dpToPx(8)

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = screenW - dpToPx(72) - marginPx
            y = (screenH * 0.35f).toInt()
        }

        val touchSlop = ViewConfiguration.get(this).scaledTouchSlop
        var initialX = 0
        var initialY = 0
        var initialTouchX = 0f
        var initialTouchY = 0f
        var isDragging = false

        view.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    snapAnimator?.cancel()
                    initialX = params.x
                    initialY = params.y
                    initialTouchX = event.rawX
                    initialTouchY = event.rawY
                    isDragging = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - initialTouchX).toInt()
                    val dy = (event.rawY - initialTouchY).toInt()
                    if (!isDragging && (abs(dx) > touchSlop || abs(dy) > touchSlop)) {
                        isDragging = true
                        if (isMenuExpanded) {
                            collapseMenu()
                        }
                    }
                    if (isDragging) {
                        val (sw, sh) = getScreenSize()
                        val maxX = (sw - view.width).coerceAtLeast(0)
                        val maxY = (sh - view.height).coerceAtLeast(0)
                        params.x = (initialX + dx).coerceIn(0, maxX)
                        params.y = (initialY + dy).coerceIn(dpToPx(24), maxY)
                        windowManager.updateViewLayout(view, params)
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!isDragging) {
                        toggleMenu()
                    } else {
                        snapBubbleToEdge(view, params)
                    }
                    true
                }
                else -> false
            }
        }

        bubbleView = view
        bubbleParams = params
        windowManager.addView(view, params)
    }

    private fun snapBubbleToEdge(view: View, params: WindowManager.LayoutParams) {
        val (screenW, _) = getScreenSize()
        val marginPx = dpToPx(6)
        val center = params.x + view.width / 2
        val targetX = if (center < screenW / 2) {
            marginPx
        } else {
            (screenW - view.width - marginPx).coerceAtLeast(marginPx)
        }

        snapAnimator?.cancel()
        snapAnimator = ValueAnimator.ofInt(params.x, targetX).apply {
            duration = 180L
            interpolator = DecelerateInterpolator()
            addUpdateListener { anim ->
                if (bubbleView != null) {
                    params.x = anim.animatedValue as Int
                    windowManager.updateViewLayout(view, params)
                }
            }
            start()
        }
    }

    private fun toggleMenu() {
        if (isMenuExpanded) {
            collapseMenu()
        } else {
            expandMenu()
        }
    }

    private fun expandMenu() {
        val bView = bubbleView ?: return
        val bParams = bubbleParams ?: return
        if (isMenuExpanded) return

        val backdrop = View(this).apply {
            setOnClickListener { collapseMenu() }
        }
        val backdropParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        )

        val menu = LayoutInflater.from(this).inflate(R.layout.overlay_menu, null)
        ivMenuPauseResume = menu.findViewById(R.id.ivMenuPauseResume)
        tvMenuPauseResume = menu.findViewById(R.id.tvMenuPauseResume)
        ivMenuStopBuzzer = menu.findViewById(R.id.ivMenuStopBuzzer)
        tvMenuStopBuzzer = menu.findViewById(R.id.tvMenuStopBuzzer)

        menu.findViewById<View>(R.id.btnMenuPauseResume).setOnClickListener {
            val next = !Prefs.isEnabled(this)
            Prefs.setEnabled(this, next)
            Prefs.appendLog(this, if (next) "Automation resumed from overlay" else "Automation paused from overlay")
            updateOverlayUi()
            updateNotification()
            collapseMenu()
        }

        menu.findViewById<View>(R.id.btnMenuStopBuzzer).setOnClickListener {
            val wasActive = AutomationState.snapshot().buzzerActive
            BuzzerController.toggleMuteOrStop(this)
            updateOverlayUi()
            updateNotification()
            if (wasActive) {
                collapseMenu()
            }
        }

        menu.findViewById<View>(R.id.btnMenuReset).setOnClickListener {
            AutomationState.resetCounters(this)
            updateOverlayUi()
            updateNotification()
            collapseMenu()
        }

        menu.findViewById<View>(R.id.btnMenuSettings).setOnClickListener {
            collapseMenu()
            val i = Intent(this, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            }
            startActivity(i)
        }

        menu.findViewById<View>(R.id.btnMenuClose).setOnClickListener {
            collapseMenu()
            closeOverlay()
        }

        menu.measure(
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        )
        val menuW = menu.measuredWidth
        val menuH = menu.measuredHeight
        val (screenW, screenH) = getScreenSize()
        val gap = dpToPx(8)
        val margin = dpToPx(8)

        val bubbleCenterX = bParams.x + bView.width / 2
        val menuX = if (bubbleCenterX < screenW / 2) {
            (bParams.x + bView.width + gap).coerceAtMost((screenW - menuW - margin).coerceAtLeast(margin))
        } else {
            (bParams.x - menuW - gap).coerceAtLeast(margin)
        }
        val menuY = (bParams.y + bView.height / 2 - menuH / 2)
            .coerceIn(dpToPx(28), (screenH - menuH - dpToPx(24)).coerceAtLeast(dpToPx(28)))

        val menuParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = menuX
            y = menuY
        }

        backdropView = backdrop
        menuView = menu
        windowManager.addView(backdrop, backdropParams)
        windowManager.addView(menu, menuParams)
        isMenuExpanded = true

        updateOverlayUi()
        menu.scaleX = 0.85f
        menu.scaleY = 0.85f
        menu.alpha = 0f
        menu.animate().scaleX(1f).scaleY(1f).alpha(1f).setDuration(140L).start()
    }

    private fun collapseMenu() {
        menuView?.let {
            try {
                windowManager.removeView(it)
            } catch (_: IllegalArgumentException) {
            }
        }
        backdropView?.let {
            try {
                windowManager.removeView(it)
            } catch (_: IllegalArgumentException) {
            }
        }
        menuView = null
        backdropView = null
        ivMenuPauseResume = null
        tvMenuPauseResume = null
        ivMenuStopBuzzer = null
        tvMenuStopBuzzer = null
        isMenuExpanded = false
    }

    private fun removeBubbleView() {
        bubbleView?.let {
            try {
                windowManager.removeView(it)
            } catch (_: IllegalArgumentException) {
            }
        }
        bubbleView = null
        bubbleParams = null
        flBubbleCircle = null
        ivBubbleIcon = null
        tvBubbleBadge = null
    }

    private fun updateOverlayUi() {
        val snap = AutomationState.snapshot()
        val enabled = Prefs.isEnabled(this)
        val muted = Prefs.isBuzzerMuted(this)
        val armed = snap.isArmed()

        flBubbleCircle?.let { circle ->
            when {
                snap.buzzerActive -> {
                    circle.setBackgroundResource(R.drawable.bg_bubble_buzzer)
                    startPulseAnimation(circle)
                }
                !enabled -> {
                    circle.setBackgroundResource(R.drawable.bg_bubble_paused)
                    stopPulseAnimation()
                }
                armed -> {
                    circle.setBackgroundResource(R.drawable.bg_bubble_armed)
                    stopPulseAnimation()
                }
                else -> {
                    circle.setBackgroundResource(R.drawable.bg_bubble_watching)
                    stopPulseAnimation()
                }
            }
        }

        tvBubbleBadge?.text = when {
            snap.buzzerActive -> "BUZZ L${snap.buzzerLevel}"
            !enabled -> "PAUSED"
            muted -> "${snap.remainingTexts}T·${snap.remainingImages}I 🔇"
            else -> "${snap.remainingTexts}T · ${snap.remainingImages}I"
        }

        ivMenuPauseResume?.setImageResource(if (enabled) R.drawable.ic_pause else R.drawable.ic_play)
        tvMenuPauseResume?.text = if (enabled) "Pause" else "Resume"

        when {
            snap.buzzerActive -> {
                ivMenuStopBuzzer?.setImageResource(R.drawable.ic_buzzer_off)
                ivMenuStopBuzzer?.setBackgroundResource(R.drawable.bg_menu_btn_danger)
                tvMenuStopBuzzer?.setTextColor(0xFFFCA5A5.toInt())
                tvMenuStopBuzzer?.text = "Stop L${snap.buzzerLevel}"
            }
            muted -> {
                ivMenuStopBuzzer?.setImageResource(R.drawable.ic_buzzer_off)
                ivMenuStopBuzzer?.setBackgroundResource(R.drawable.bg_menu_btn_muted)
                tvMenuStopBuzzer?.setTextColor(0xFFFCD34D.toInt())
                tvMenuStopBuzzer?.text = "Muted"
            }
            else -> {
                ivMenuStopBuzzer?.setImageResource(R.drawable.ic_volume_on)
                ivMenuStopBuzzer?.setBackgroundResource(R.drawable.bg_menu_btn_active)
                tvMenuStopBuzzer?.setTextColor(0xFF7DD3FC.toInt())
                tvMenuStopBuzzer?.text = "Sound On"
            }
        }
    }

    private fun startPulseAnimation(target: View) {
        if (pulseAnimator?.isRunning == true) return
        pulseAnimator = ObjectAnimator.ofPropertyValuesHolder(
            target,
            PropertyValuesHolder.ofFloat(View.SCALE_X, 1f, 1.12f),
            PropertyValuesHolder.ofFloat(View.SCALE_Y, 1f, 1.12f)
        ).apply {
            duration = 320L
            repeatCount = ValueAnimator.INFINITE
            repeatMode = ValueAnimator.REVERSE
            start()
        }
    }

    private fun stopPulseAnimation() {
        pulseAnimator?.cancel()
        pulseAnimator = null
        flBubbleCircle?.apply {
            scaleX = 1f
            scaleY = 1f
        }
    }

    private fun createNotificationChannel() {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Cab Automation Overlay",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Keeps the floating overlay and alarm buzzer active"
        }
        nm.createNotificationChannel(channel)
    }

    private fun buildNotification(): Notification {
        val snap = AutomationState.snapshot()
        val enabled = Prefs.isEnabled(this)

        val openAppIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopBuzzerIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, OverlayService::class.java).setAction(ACTION_STOP_BUZZER),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val closeIntent = PendingIntent.getService(
            this,
            2,
            Intent(this, OverlayService::class.java).setAction(ACTION_CLOSE_OVERLAY),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val statusText = when {
            snap.buzzerActive -> "BUZZER RINGING (Level ${snap.buzzerLevel}) — Tap Stop Buzzer"
            !enabled -> "Paused · ${snap.remainingTexts}T / ${snap.remainingImages}I left"
            snap.isArmed() -> "Armed for images · ${snap.remainingTexts}T / ${snap.remainingImages}I left"
            else -> "Watching WhatsApp · ${snap.remainingTexts}T / ${snap.remainingImages}I left"
        }

        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_cab)
            .setContentTitle("Cab Automation Active")
            .setContentText(statusText)
            .setContentIntent(openAppIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)

        if (snap.buzzerActive) {
            builder.addAction(R.drawable.ic_buzzer_off, "Stop Buzzer", stopBuzzerIntent)
        }
        builder.addAction(R.drawable.ic_close, "Exit Overlay", closeIntent)

        return builder.build()
    }

    private fun updateNotification() {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        nm.notify(NOTIFICATION_ID, buildNotification())
    }

    private fun getScreenSize(): Pair<Int, Int> {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = windowManager.currentWindowMetrics.bounds
            bounds.width() to bounds.height()
        } else {
            val dm = DisplayMetrics()
            @Suppress("DEPRECATION")
            windowManager.defaultDisplay.getMetrics(dm)
            dm.widthPixels to dm.heightPixels
        }
    }

    private fun dpToPx(dp: Int): Int = (dp * resources.displayMetrics.density).toInt()
}
