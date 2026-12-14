package com.livetranslation.app

import android.media.AudioFormat
import android.media.AudioRecord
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
    private val onCaptionUpdate: (String) -> Unit,
    private val onError: (String) -> Unit
) {
    private val client = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .build()

    private var webSocket: WebSocket? = null
    private var audioRecord: AudioRecord? = null

    @Volatile private var isStreaming = false
    @Volatile private var isSetupDone = false
    private var captureThread: Thread? = null
    private val captionBuffer = StringBuilder()

    fun start() {
        if (isStreaming) return
        isSetupDone = false
        captionBuffer.clear()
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
                val vadConfig = JSONObject().put(
                    "automaticActivityDetection",
                    JSONObject()
                        .put("disabled", false)
                        .put("startOfSpeechSensitivity", "START_SENSITIVITY_HIGH")
                        .put("endOfSpeechSensitivity", "END_SENSITIVITY_HIGH")
                        .put("prefixPaddingMs", 80)
                        .put("silenceDurationMs", 250)
                )
                val setup = JSONObject().put(
                    "setup",
                    JSONObject()
                        .put("model", cleanModel)
                        .put(
                            "generationConfig",
                            JSONObject()
                                .put("responseModalities", JSONArray().put("TEXT"))
                                .put("temperature", 0.2)
                        )
                        .put("realtimeInputConfig", vadConfig)
                        .put(
                            "systemInstruction",
                            JSONObject().put(
                                "parts",
                                JSONArray().put(
                                    JSONObject().put(
                                        "text",
                                        "You are a live subtitle translator. Translate incoming English speech immediately into natural, easy-to-read $targetLanguage text captions only. Output ONLY the $targetLanguage translation—no English, no notes, no formatting."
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
            val parts = serverContent.optJSONObject("modelTurn")?.optJSONArray("parts")
            if (parts != null) {
                for (i in 0 until parts.length()) {
                    val chunk = parts.optJSONObject(i)?.optString("text") ?: continue
                    if (chunk.isNotEmpty()) {
                        if (captionBuffer.length > 260) {
                            captionBuffer.delete(0, captionBuffer.length - 180)
                        }
                        captionBuffer.append(chunk)
                        onCaptionUpdate(captionBuffer.toString().trim())
                    }
                }
            }

            if (serverContent.optBoolean("turnComplete", false)) {
                captionBuffer.append(" ")
                onStatusChange("Live ($targetLanguage)")
            }
        } catch (_: Exception) {
        }
    }

    private fun startAudio() {
        val inBuf = maxOf(
            AudioRecord.getMinBufferSize(16000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT) * 2,
            3200
        )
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
            onStatusChange("Live ($targetLanguage)")

            captureThread = Thread {
                val buf = ByteArray(1600)
                while (isStreaming) {
                    val n = audioRecord?.read(buf, 0, buf.size) ?: -1
                    if (n > 0 && isSetupDone) {
                        var i = 0
                        while (i + 1 < n) {
                            val low = buf[i].toInt() and 0xFF
                            val high = buf[i + 1].toInt()
                            val sample = (high shl 8) or low
                            val boosted = (sample * 2.0f).toInt().coerceIn(-32768, 32767)
                            buf[i] = (boosted and 0xFF).toByte()
                            buf[i + 1] = ((boosted shr 8) and 0xFF).toByte()
                            i += 2
                        }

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
            webSocket?.close(1000, "Stop")
        } catch (_: Exception) {
        }
        audioRecord = null
        webSocket = null
    }
}
