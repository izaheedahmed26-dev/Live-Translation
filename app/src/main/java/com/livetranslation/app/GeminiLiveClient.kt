package com.livetranslation.app

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.IBinder
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.app.NotificationCompat

class OverlayTranslationService : Service() {
    private var windowManager: WindowManager? = null
    private var overlayView: View? = null
    private var liveClient: GeminiLiveClient? = null
    private var currentLang = "Hindi"
    private var apiKey = ""
    private var modelId = "models/gemini-2.5-flash-native-audio-preview-09-2025"
    private var isRunning = false
    private var statusText: TextView? = null
    private var subtitleText: TextView? = null
    private var toggleBtn: TextView? = null
    private var langBtn: TextView? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        apiKey = intent?.getStringExtra("api_key") ?: ""
        currentLang = intent?.getStringExtra("target_lang") ?: "Hindi"
        val incomingModel = intent?.getStringExtra("model_id")?.trim() ?: ""
        modelId = if (incomingModel.isEmpty() || incomingModel.contains("gemini-4")) {
            "models/gemini-2.5-flash-native-audio-preview-09-2025"
        } else {
            incomingModel
        }

        createNotificationChannel()
        val notification = NotificationCompat.Builder(this, "lt_channel")
            .setContentTitle("Live Subtitle Active")
            .setContentText("Translating English → $currentLang")
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            startForeground(101, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        } else {
            startForeground(101, notification)
        }

        if (overlayView == null) showFloatingOverlay()
        startSession()
        return START_STICKY
    }

    private fun startSession() {
        liveClient?.stop()
        subtitleText?.post {
            subtitleText?.text = "Listening for English speech..."
        }
        liveClient = GeminiLiveClient(
            apiKey = apiKey,
            targetLanguage = currentLang,
            modelId = modelId,
            onStatusChange = { status -> statusText?.post { statusText?.text = status } },
            onCaptionUpdate = { caption -> subtitleText?.post { subtitleText?.text = caption } },
            onError = { err -> statusText?.post { statusText?.text = err } }
        )
        liveClient?.start()
        isRunning = true
        toggleBtn?.post { toggleBtn?.text = "PAUSE" }
    }

    private fun stopSession() {
        liveClient?.stop()
        isRunning = false
        toggleBtn?.post { toggleBtn?.text = "START" }
        statusText?.post { statusText?.text = "Paused" }
    }

    private fun showFloatingOverlay() {
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        val screenWidth = resources.displayMetrics.widthPixels
        val boxWidth = (screenWidth * 0.88).toInt()

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(28, 20, 28, 22)
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#F0121622"))
                cornerRadius = 32f
                setStroke(2, Color.parseColor("#4F8EF7"))
            }
        }

        statusText = TextView(this).apply {
            text = "Connecting..."
            setTextColor(Color.parseColor("#90CAF9"))
            textSize = 11f
        }

        subtitleText = TextView(this).apply {
            text = "Listening for English speech..."
            setTextColor(Color.WHITE)
            textSize = 15f
            maxLines = 4
            setPadding(0, 10, 0, 12)
        }

        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }

        toggleBtn = TextView(this).apply {
            text = "PAUSE"
            setTextColor(Color.BLACK)
            textSize = 12f
            setPadding(24, 10, 24, 10)
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#64B5F6"))
                cornerRadius = 20f
            }
            setOnClickListener { if (isRunning) stopSession() else startSession() }
        }

        langBtn = TextView(this).apply {
            text = currentLang.uppercase()
            setTextColor(Color.WHITE)
            textSize = 12f
            setPadding(24, 10, 24, 10)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { leftMargin = 16 }
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#2E374D"))
                cornerRadius = 20f
            }
            setOnClickListener {
                currentLang = if (currentLang == "Hindi") "Tamil" else "Hindi"
                text = currentLang.uppercase()
                if (isRunning) startSession()
            }
        }

        val closeBtn = TextView(this).apply {
            text = "✕"
            setTextColor(Color.parseColor("#FF8A80"))
            textSize = 14f
            setPadding(24, 10, 16, 10)
            setOnClickListener { stopSelf() }
        }

        btnRow.addView(toggleBtn)
        btnRow.addView(langBtn)
        btnRow.addView(closeBtn)

        container.addView(statusText)
        container.addView(subtitleText)
        container.addView(btnRow)

        val layoutType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        else WindowManager.LayoutParams.TYPE_PHONE

        val params = WindowManager.LayoutParams(
            boxWidth,
            WindowManager.LayoutParams.WRAP_CONTENT,
            layoutType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = 180
        }

        container.setOnTouchListener(object : View.OnTouchListener {
            private var initialX = 0
            private var initialY = 0
            private var initialTouchX = 0f
            private var initialTouchY = 0f
            override fun onTouch(v: View?, event: MotionEvent): Boolean {
                when (event.action) {
                    MotionEvent.ACTION_DOWN -> {
                        initialX = params.x; initialY = params.y
                        initialTouchX = event.rawX; initialTouchY = event.rawY
                        return true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        params.x = initialX + (event.rawX - initialTouchX).toInt()
                        params.y = initialY + (event.rawY - initialTouchY).toInt()
                        windowManager?.updateViewLayout(container, params)
                        return true
                    }
                }
                return false
            }
        })

        overlayView = container
        windowManager?.addView(container, params)
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                "lt_channel",
                "Live Translation Service",
                NotificationManager.IMPORTANCE_LOW
            )
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }

    override fun onDestroy() {
        liveClient?.stop()
        overlayView?.let { windowManager?.removeView(it) }
        overlayView = null
        super.onDestroy()
    }
}
