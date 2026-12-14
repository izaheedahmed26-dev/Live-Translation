package com.livetranslation.app

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.URL

class MainActivity : ComponentActivity() {
    private val micPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val perms = mutableListOf(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            perms.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        micPermissionLauncher.launch(perms.toTypedArray())

        setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                Surface(modifier = Modifier.fillMaxSize()) {
                    LiveTranslationScreen()
                }
            }
        }
    }
}

@Composable
fun LiveTranslationScreen() {
    val context = LocalContext.current
    val prefs = remember { context.getSharedPreferences("lt_prefs", Context.MODE_PRIVATE) }
    val scope = rememberCoroutineScope()

    var apiKey by remember { mutableStateOf(prefs.getString("api_key", "") ?: "") }
    var modelId by remember {
        mutableStateOf(prefs.getString("model_id", "models/gemini-4-live-translate") ?: "models/gemini-4-live-translate")
    }
    var targetLang by remember { mutableStateOf(prefs.getString("target_lang", "Hindi") ?: "Hindi") }
    var keyStatus by remember { mutableStateOf("Not verified") }
    var isVerifying by remember { mutableStateOf(false) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        Text(
            text = "Live Translation",
            style = MaterialTheme.typography.headlineMedium,
            fontWeight = FontWeight.Bold
        )
        Text(
            text = "English → Hindi / Tamil Floating Voice Interpreter",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )

        OutlinedTextField(
            value = apiKey,
            onValueChange = {
                apiKey = it.trim()
                prefs.edit().putString("api_key", apiKey).apply()
            },
            label = { Text("Gemini API Key") },
            visualTransformation = PasswordVisualTransformation(),
            singleLine = true,
            modifier = Modifier.fillMaxWidth()
        )

        OutlinedTextField(
            value = modelId,
            onValueChange = {
                modelId = it.trim()
                prefs.edit().putString("model_id", modelId).apply()
            },
            label = { Text("Live Model ID") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth()
        )

        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Button(
                onClick = {
                    if (apiKey.isBlank()) {
                        keyStatus = "Enter API Key first"
                        return@Button
                    }
                    isVerifying = true
                    scope.launch {
                        keyStatus = verifyGeminiKey(apiKey)
                        isVerifying = false
                    }
                },
                enabled = !isVerifying
            ) {
                Text(if (isVerifying) "Checking..." else "Verify Key")
            }
            Text(
                text = keyStatus,
                modifier = Modifier.padding(top = 12.dp),
                style = MaterialTheme.typography.bodyMedium
            )
        }

        Text("Output Spoken Language:", fontWeight = FontWeight.SemiBold)
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            FilterChip(
                selected = targetLang == "Hindi",
                onClick = {
                    targetLang = "Hindi"
                    prefs.edit().putString("target_lang", "Hindi").apply()
                },
                label = { Text("Hindi (हिन्दी)") }
            )
            FilterChip(
                selected = targetLang == "Tamil",
                onClick = {
                    targetLang = "Tamil"
                    prefs.edit().putString("target_lang", "Tamil").apply()
                },
                label = { Text("Tamil (தமிழ்)") }
            )
        }

        Spacer(modifier = Modifier.height(8.dp))

        Button(
            onClick = {
                if (apiKey.isBlank()) {
                    Toast.makeText(context, "Please enter Gemini API Key", Toast.LENGTH_SHORT).show()
                    return@Button
                }
                if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO)
                    != PackageManager.PERMISSION_GRANTED
                ) {
                    Toast.makeText(context, "Grant Microphone permission first", Toast.LENGTH_SHORT).show()
                    return@Button
                }
                if (!Settings.canDrawOverlays(context)) {
                    val intent = Intent(
                        Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        Uri.parse("package:${context.packageName}")
                    )
                    context.startActivity(intent)
                    Toast.makeText(context, "Allow 'Display over other apps' then tap Start again", Toast.LENGTH_LONG).show()
                    return@Button
                }
                val serviceIntent = Intent(context, OverlayTranslationService::class.java).apply {
                    putExtra("api_key", apiKey)
                    putExtra("target_lang", targetLang)
                    putExtra("model_id", modelId)
                }
                ContextCompat.startForegroundService(context, serviceIntent)
            },
            modifier = Modifier
                .fillMaxWidth()
                .height(52.dp)
        ) {
            Text("Start Floating Translator")
        }

        OutlinedButton(
            onClick = {
                context.stopService(Intent(context, OverlayTranslationService::class.java))
            },
            modifier = Modifier.fillMaxWidth()
        ) {
            Text("Stop Floating Translator")
        }
    }
}

suspend fun verifyGeminiKey(apiKey: String): String = withContext(Dispatchers.IO) {
    try {
        val url = URL("https://generativelanguage.googleapis.com/v1beta/models?key=$apiKey")
        val conn = (url.openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 8000
            readTimeout = 8000
        }
        if (conn.responseCode == 200) "Valid Key ✓" else "Invalid Key (${conn.responseCode})"
    } catch (e: Exception) {
        "Network Error"
    }
}

class OverlayTranslationService : Service() {
    private var windowManager: WindowManager? = null
    private var overlayView: View? = null
    private var liveClient: GeminiLiveClient? = null
    private var currentLang = "Hindi"
    private var apiKey = ""
    private var modelId = "models/gemini-4-live-translate"
    private var isRunning = false
    private var statusText: TextView? = null
    private var toggleBtn: TextView? = null
    private var langBtn: TextView? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        apiKey = intent?.getStringExtra("api_key") ?: ""
        currentLang = intent?.getStringExtra("target_lang") ?: "Hindi"
        modelId = intent?.getStringExtra("model_id") ?: "models/gemini-4-live-translate"

        createNotificationChannel()
        val notification = NotificationCompat.Builder(this, "lt_channel")
            .setContentTitle("Live Translation Active")
            .setContentText("Translating English → $currentLang")
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .build()
        startForeground(101, notification)

        if (overlayView == null) {
            showFloatingOverlay()
        }
        startSession()
        return START_STICKY
    }

    private fun startSession() {
        liveClient?.stop()
        liveClient = GeminiLiveClient(
            apiKey = apiKey,
            targetLanguage = currentLang,
            modelId = modelId,
            onStatusChange = { status ->
                statusText?.post { statusText?.text = status }
            },
            onError = { err ->
                statusText?.post { statusText?.text = err }
            }
        )
        liveClient?.start()
        isRunning = true
        toggleBtn?.post { toggleBtn?.text = "PAUSE" }
    }

    private fun stopSession() {
        liveClient?.stop
      
