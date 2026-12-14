package com.livetranslation.app

import android.media.*
import android.util.Base64
import okhttp3.*
import okio.ByteString
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class GeminiLiveClient(
    private val apiKey: String,
    private val targetLanguage: String,
    private val modelId: String = "models/gemini-2.5-flash-native-audio-preview-09-2025",
    private val onStatusChange: (String) -> Unit,
    private val onError: (String) -> Unit
) {
    private val client = OkHttpClient.Builder()
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .pingInterval(20, TimeUnit.SECONDS)
        .build()

    private var webSocket: WebSocket? = null
    private var audioRecord: AudioRecord? = null
    private var audioTrack: AudioTrack? = null

    private val isStreaming = AtomicBoolean(false)
    private val isSetupDone = AtomicBoolean(false)
    private val isModelSpeaking = AtomicBoolean(false)

    private var captureThread: Thread? = null

    fun start() {
        if (isStreaming.get()) return

        isSetupDone.set(false)
        isModelSpeaking.set(false)
        onStatusChange("Connecting...")

        val cleanModel = if (modelId.startsWith("models/")) modelId else "models/$modelId"
        val url = "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent?key=$apiKey"

        webSocket = client.newWebSocket(Request.Builder().url(url).build(), object : WebSocketListener() {

            override fun onOpen(ws: WebSocket, res: Response) {
                onStatusChange("Setting up...")

                val setup = JSONObject().put(
                    "setup", JSONObject()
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
                                        "You are a real-time translator. Translate all English speech immediately into spoken $targetLanguage only. Do not add any extra words, explanations or greetings. Only speak the pure translation."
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
                onError("Net: ${t.message?.take(40) ?: "Fail"}")
                stop()
            }

            override fun onClosed(ws: WebSocket, code: Int, reason: String) {
                onError("Closed($code): ${reason.take(30)}")
                stop()
            }
        })
    }

    private fun handleMessage(text: String) {
        try {
            val root = JSONObject(text)

            // Setup complete
            if (root.has("setupComplete")) {
                isSetupDone.set(true)
                startAudio()
                return
            }

            // API error
            root.optJSONObject("error")?.let {
                onError("API: ${it.optString("message").take(40)}")
                return
            }

            val serverContent = root.optJSONObject("serverContent") ?: return

            // Interrupted → clear playback immediately
            if (serverContent.optBoolean("interrupted", false)) {
                isModelSpeaking.set(false)
                audioTrack?.let {
                    it.pause()
                    it.flush()
                    it.play()
                }
                onStatusChange("Interrupted")
                return
            }

            // Model finished speaking
            if (serverContent.optBoolean("turnComplete", false)) {
                isModelSpeaking.set(false)
                onStatusChange("Ready ($targetLanguage)")
            }

            // Play audio chunks
            val parts = serverContent.optJSONObject("modelTurn")?.optJSONArray("parts") ?: return

            for (i in 0 until parts.length()) {
                val inlineData = parts.optJSONObject(i)?.optJSONObject("inlineData") ?: continue
                val data = inlineData.optString("data")
                if (data.isNotEmpty()) {
                    isModelSpeaking.set(true)
                    onStatusChange("Speaking $targetLanguage...")

                    val bytes = Base64.decode(data, Base64.DEFAULT)
                    audioTrack?.write(bytes, 0, bytes.size, AudioTrack.WRITE_BLOCKING)
                }
            }

        } catch (e: Exception) {
            // ignore parse errors
        }
    }

    private fun startAudio() {
        // ===== Playback (24 kHz) =====
        val outBuf = AudioTrack.getMinBufferSize(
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
            .setBufferSizeInBytes(outBuf * 4)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
            .apply { play() }

        // ===== Recording (16 kHz) =====
        val inBuf = maxOf(
            AudioRecord.getMinBufferSize(
                16000,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            ) * 2,
            4096
        )

        try {
            // VOICE_COMMUNICATION → better Acoustic Echo Cancellation
            audioRecord = AudioRecord(
                MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                16000,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                inBuf
            )

            if (audioRecord?.state != AudioRecord.STATE_INITIALIZED) {
                audioRecord?.release()
                // fallback
                audioRecord = AudioRecord(
                    MediaRecorder.AudioSource.MIC,
                    16000,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    inBuf
                )
            }

            audioRecord?.startRecording()
            isStreaming.set(true)
            onStatusChange("Ready ($targetLanguage)")

            // Capture thread
            captureThread = Thread {
                val buf = ByteArray(3200) // \~100ms

                while (isStreaming.get()) {
                    val n = audioRecord?.read(buf, 0, buf.size) ?: -1

                    // ★★★ Main Fix: Model bolte time mic data mat bhejo ★★★
                    if (n > 0 && isSetupDone.get() && !isModelSpeaking.get()) {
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

                    // thoda delay taaki CPU 100% na le
                    try {
                        Thread.sleep(10)
                    } catch (_: InterruptedException) {
                        break
                    }
                }
            }.apply {
                priority = Thread.MAX_PRIORITY
                start()
            }

        } catch (e: SecurityException) {
            onError("Mic permission denied")
            stop()
        } catch (e: Exception) {
            onError("Audio start failed: ${e.message?.take(30)}")
            stop()
        }
    }

    fun stop() {
        isStreaming.set(false)
        isSetupDone.set(false)
        isModelSpeaking.set(false)

        try {
            captureThread?.interrupt()
            captureThread = null

            audioRecord?.stop()
            audioRecord?.release()
            audioRecord = null

            audioTrack?.stop()
            audioTrack?.flush()
            audioTrack?.release()
            audioTrack = null

            webSocket?.close(1000, "Stop")
            webSocket = null
        } catch (_: Exception) {
        }

        onStatusChange("Stopped")
    }
}
