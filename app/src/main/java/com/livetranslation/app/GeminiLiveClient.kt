package com.livetranslation.app

import android.content.Context
import android.media.*
import android.os.Build
import android.util.Base64
import okhttp3.*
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
    private val client = OkHttpClient.Builder().readTimeout(0, TimeUnit.MILLISECONDS).build()
    private var webSocket: WebSocket? = null
    private var audioRecord: AudioRecord? = null
    private var audioTrack: AudioTrack? = null

    @Volatile private var isStreaming = false
    @Volatile private var isSetupDone = false
    private var captureThread: Thread? = null

    fun start() {
        if (isStreaming) return
        isSetupDone = false
        onStatusChange("Connecting...")
        val cleanModel = if (modelId.startsWith("models/")) modelId else "models/$modelId"
        val url = "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent?key=$apiKey"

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
                        .put("silenceDurationMs", 200)
                )
                val setup = JSONObject().put("setup", JSONObject()
                    .put("model", cleanModel)
                    .put("generationConfig", JSONObject()
                        .put("responseModalities", JSONArray().put("AUDIO"))
                        .put("temperature", 0.2)
                    )
                    .put("realtimeInputConfig", vadConfig)
                    .put("systemInstruction", JSONObject().put("parts", JSONArray().put(
                        JSONObject().put("text", "You are a real-time simultaneous voice dubber. Translate every incoming English phrase immediately into fast, short spoken $targetLanguage without waiting for full paragraphs. Match the speaker's live pace and never repeat yourself.")
                    )))
                )
                ws.send(setup.toString())
            }

            override fun onMessage(ws: WebSocket, text: String) = handleMessage(text)
            override fun onMessage(ws: WebSocket, bytes: ByteString) = handleMessage(bytes.utf8())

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
                onStatusChange("Ready ($targetLanguage)")
            }
            val parts = serverContent.optJSONObject("modelTurn")?.optJSONArray("parts") ?: return
            for (i in 0 until parts.length()) {
                val data = parts.optJSONObject(i)?.optJSONObject("inlineData")?.optString("data") ?: continue
                if (data.isNotEmpty()) {
                    onStatusChange("Speaking $targetLanguage...")
                    val bytes = Base64.decode(data, 0)
                    audioTrack?.write(bytes, 0, bytes.size)
                }
            }
        } catch (_: Exception) {}
    }

    private fun startAudio() {
        val outBuf = AudioTrack.getMinBufferSize(24000, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
        audioTrack = AudioTrack.Builder()
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).build())
            .setAudioFormat(AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT).setSampleRate(24000).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
            .setBufferSizeInBytes(outBuf * 2)
            .build().apply { play() }

        val inBuf = maxOf(AudioRecord.getMinBufferSize(16000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT) * 2, 3200)
        try {
            audioRecord = AudioRecord(MediaRecorder.AudioSource.UNPROCESSED, 16000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, inBuf)
            if (audioRecord?.state != AudioRecord.STATE_INITIALIZED) {
                audioRecord?.release()
                audioRecord = AudioRecord(MediaRecorder.AudioSource.MIC, 16000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, inBuf)
            }
            audioRecord?.startRecording()
            isStreaming = true
            onStatusChange("Ready ($targetLanguage)")

            captureThread = Thread {
                val buf = ByteArray(1280) // 40ms ultra-low latency packets
                while (isStreaming) {
                    val n = audioRecord?.read(buf, 0, buf.size) ?: -1
                    if (n > 0 && isSetupDone) {
                        // Boost mic gain 2.5x so distant/low speaker voice triggers VAD immediately
                        var i = 0
                        while (i + 1 < n) {
                            val low = buf[i].toInt() and 0xFF
                            val high = buf[i + 1].toInt()
                            val sample = (high shl 8) or low
                            val boosted = (sample * 2.5f).toInt().coerceIn(-32768, 32767)
                            buf[i] = (boosted and 0xFF).toByte()
                            buf[i + 1] = ((boosted shr 8) and 0xFF).toByte()
                            i += 2
                        }

                        val b64 = Base64.encodeToString(buf, 0, n, Base64.NO_WRAP)
                        val msg = JSONObject().put("realtimeInput", JSONObject().put("mediaChunks", JSONArray().put(
                            JSONObject().put("mimeType", "audio/pcm;rate=16000").put("data", b64)
                        )))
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
            audioRecord?.stop(); audioRecord?.release()
            audioTrack?.stop(); audioTrack?.release()
            webSocket?.close(1000, "Stop")
        } catch (_: Exception) {}
        audioRecord = null; audioTrack = null; webSocket = null
    }
}
