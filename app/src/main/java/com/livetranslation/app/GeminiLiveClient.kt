package com.livetranslation.app

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.util.Base64
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

class GeminiLiveClient(
    private val apiKey: String,
    private val targetLanguage: String,
    private val modelId: String = "models/gemini-2.5-flash-native-audio-preview-09-2025",
    private val onStatusChange: (String) -> Unit,
    private val onError: (String) -> Unit
) {
    private val client = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .build()

    private var webSocket: WebSocket? = null
    private var audioRecord: AudioRecord? = null
    private var audioTrack: AudioTrack? = null

    @Volatile private var isStreaming = false
    @Volatile private var isSetupDone = false
    @Volatile private var muteMicUntilMs = 0L
    private var captureThread: Thread? = null

    fun start() {
        if (isStreaming) return
        isSetupDone = false
        muteMicUntilMs = 0L
        onStatusChange("Connecting...")

        val rawModel = modelId.trim()
        val cleanModel = when {
            rawModel.isEmpty() || rawModel.contains("gemini-4") ->
                "models/gemini-2.5-flash-native-audio-preview-09-2025"
            rawModel.startsWith("models/") -> rawModel
            else -> "models/$rawModel"
        }

        val url =
            "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent?key=$apiKey"

        webSocket = client.newWebSocket(Request.Builder().url(url).build(), object : WebSocketListener() {
            override fun onOpen(ws: WebSocket, res: Response) {
                onStatusChange("Setting up...")
                val setup = JSONObject().put(
                    "setup",
                    JSONObject()
                        .put("model", cleanModel)
                        .put(
                            "generationConfig",
                            JSONObject().put("responseModalities", JSONArray().put("AUDIO"))
                        )
                        .put(
                            "systemInstruction",
                            JSONObject().put(
                                "parts",
                                JSONArray().put(
                                    JSONObject().put(
                                        "text",
                                        "You are a fast simultaneous voice interpreter. Translate ONLY incoming English speech into short, natural spoken $targetLanguage immediately. Never repeat any previous sentence. Ignore $targetLanguage audio."
                                    )
                                )
                            )
                        )
                )
                ws.send(setup.toString())
            }

            override fun onMessage(ws: WebSocket, text: String) {
                handleMessage(text)
            }

            override fun onMessage(ws: WebSocket, bytes: ByteString) {
                handleMessage(bytes.utf8())
            }

            override fun onFailure(ws: WebSocket, t: Throwable, res: Response?) {
                onError("Net: ${t.message?.take(25) ?: "Fail"}")
                stop()
            }

            override fun onClosed(ws: WebSocket, code: Int, reason: String) {
                onError("Closed($code): ${reason.take(22)}")
                stop()
            }
        })
    }

    private fun handleMessage(text: String) {
        try {
            val root = JSONObject(text)
            if (root.has("setupComplete")) {
                isSetupDone = true
                startAudio()
                return
            }

            root.optJSONObject("error")?.let {
                onError("API: ${it.optString("message").take(26)}")
                return
            }

            val serverContent = root.optJSONObject("serverContent") ?: return
            if (serverContent.optBoolean("turnComplete", false)) {
                muteMicUntilMs = maxOf(muteMicUntilMs, System.currentTimeMillis() + 350L)
                onStatusChange("Ready ($targetLanguage)")
            }

            val parts = serverContent.optJSONObject("modelTurn")?.optJSONArray("parts") ?: return
            for (i in 0 until parts.length()) {
                val data = parts.optJSONObject(i)
                    ?.optJSONObject("inlineData")
                    ?.optString("data") ?: continue
                if (data.isNotEmpty()) {
                    val bytes = Base64.decode(data, 0)
                    val audioDurationMs = bytes.size / 48L
                    muteMicUntilMs = maxOf(muteMicUntilMs, System.currentTimeMillis()) + audioDurationMs + 350L
                    onStatusChange("Speaking $targetLanguage...")
                    audioTrack?.write(bytes, 0, bytes.size)
                }
            }
        } catch (_: Exception) {
        }
    }

    private fun startAudio() {
        if (isStreaming) return

        val outMin = AudioTrack.getMinBufferSize(
            24000,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        audioTrack = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(24000)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build()
            )
            .setBufferSizeInBytes(maxOf(outMin * 2, 4096))
            .build().apply { play() }

        val inMin = AudioRecord.getMinBufferSize(
            16000,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        val inBuf = maxOf(inMin * 2, 4096)

        try {
            audioRecord = AudioRecord(
                MediaRecorder.AudioSource.UNPROCESSED,
                16000,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                inBuf
            )
            if (audioRecord?.state != AudioRecord.STATE_INITIALIZED) {
                audioRecord?.release()
                audioRecord = AudioRecord(
                    MediaRecorder.AudioSource.MIC,
                    16000,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    inBuf
                )
            }

            audioRecord?.startRecording()
            isStreaming = true
            onStatusChange("Ready ($targetLanguage)")

            captureThread = Thread {
                val buf = ByteArray(1600)
                while (isStreaming) {
                    val n = audioRecord?.read(buf, 0, buf.size) ?: -1
                    val micOpen = System.currentTimeMillis() >= muteMicUntilMs
                    if (n > 0 && isSetupDone && micOpen) {
                        val b64 = Base64.encodeToString(buf, 0, n, Base64.NO_WRAP)
                        val msg = JSONObject().put(
                            "realtimeInput",
                            JSONObject().put(
                                "mediaChunks",
                                JSONArray().put(
                                    JSONObject()
                                        .put("mimeType", "audio/pcm;rate=16000")
                                        .put("data", b64)
                                )
                            )
                        )
                        webSocket?.send(msg.toString())
                    }
                }
            }.apply { start() }
        } catch (_: SecurityException) {
            onError("Mic denied")
            stop()
        }
    }

    fun stop() {
        isStreaming = false
        isSetupDone = false
        try {
            captureThread?.interrupt()
            audioRecord?.stop()
            audioRecord?.release()
            audioTrack?.stop()
            audioTrack?.release()
            webSocket?.close(1000, "Stop")
        } catch (_: Exception) {
        }
        audioRecord = null
        audioTrack = null
        webSocket = null
    }
}
