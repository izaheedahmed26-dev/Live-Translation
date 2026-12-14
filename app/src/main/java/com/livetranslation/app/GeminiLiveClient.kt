package com.livetranslation.app

import android.media.*
import android.util.Base64
import okhttp3.*
import okio.ByteString
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.LinkedBlockingQueue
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
    @Volatile private var muteMicUntilMs = 0L

    private val playQueue = LinkedBlockingQueue<ByteArray>()
    private var captureThread: Thread? = null
    private var playThread: Thread? = null

    fun start() {
        if (isStreaming) return
        isSetupDone = false
        muteMicUntilMs = 0L
        playQueue.clear()
        onStatusChange("Connecting...")

        val cleanModel = if (modelId.startsWith("models/")) modelId else "models/$modelId"
        val url = "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent?key=$apiKey"

        webSocket = client.newWebSocket(Request.Builder().url(url).build(), object : WebSocketListener() {
            override fun onOpen(ws: WebSocket, res: Response) {
                onStatusChange("Setting up...")
                val vadConfig = JSONObject().put("automaticActivityDetection", JSONObject()
                    .put("disabled", false)
                    .put("startOfSpeechSensitivity", "START_SENSITIVITY_HIGH")
                    .put("endOfSpeechSensitivity", "END_SENSITIVITY_HIGH")
                    .put("prefixPaddingMs", 100)
                    .put("silenceDurationMs", 250)
                )
                val setup = JSONObject().put("setup", JSONObject()
                    .put("model", cleanModel)
                    .put("generationConfig", JSONObject()
                        .put("responseModalities", JSONArray().put("AUDIO"))
                        .put("temperature", 0.2)
                    )
                    .put("realtimeInputConfig", vadConfig)
                    .put("systemInstruction", JSONObject().put("parts", JSONArray().put(
                        JSONObject().put("text", "You are a simultaneous voice interpreter. Translate ONLY new English speech into short, natural spoken $targetLanguage immediately. Never repeat a previous sentence. Ignore $targetLanguage audio.")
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
                muteMicUntilMs = maxOf(muteMicUntilMs, System.currentTimeMillis() + 600L)
                onStatusChange("Ready ($targetLanguage)")
            }
            val parts = serverContent.optJSONObject("modelTurn")?.optJSONArray("parts") ?: return
            for (i in 0 until parts.length()) {
                val data = parts.optJSONObject(i)?.optJSONObject("inlineData")?.optString("data") ?: continue
                if (data.isNotEmpty()) {
                    val bytes = Base64.decode(data, 0)
                    val audioMs = bytes.size / 48L
                    muteMicUntilMs = maxOf(muteMicUntilMs, System.currentTimeMillis()) + audioMs + 350L
                    onStatusChange("Speaking $targetLanguage...")
                    playQueue.offer(bytes)
                }
            }
        } catch (_: Exception) {}
    }

    private fun startAudio() {
        val sampleRate = 24000
        val minOut = AudioTrack.getMinBufferSize(sampleRate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val outBuf = maxOf(minOut * 4, 8192)

        audioTrack = AudioTrack(
            AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build(),
            AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(sampleRate)
                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                .build(),
            outBuf,
            AudioTrack.MODE_STREAM,
            AudioManager.AUDIO_SESSION_ID_GENERATE
        )

        if (audioTrack?.state != AudioTrack.STATE_INITIALIZED) {
            onError("AudioTrack init fail")
            return
        }
        audioTrack?.setVolume(1.0f)
        audioTrack?.play()

        isStreaming = true

        playThread = Thread {
            while (isStreaming) {
                try {
                    val chunk = playQueue.poll(100, TimeUnit.MILLISECONDS) ?: continue
                    if (audioTrack?.playState != AudioTrack.PLAYSTATE_PLAYING) {
                        audioTrack?.play()
                    }
                    val written = audioTrack?.write(chunk, 0, chunk.size, AudioTrack.WRITE_BLOCKING) ?: -1
                    if (written < 0) {
                        onError("Play err: $written")
                    }
                } catch (_: InterruptedException) {
                    break
                } catch (_: Exception) {}
            }
        }.apply { start() }

        val inBuf = maxOf(AudioRecord.getMinBufferSize(16000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT) * 2, 4096)
        try {
            audioRecord = AudioRecord(MediaRecorder.AudioSource.UNPROCESSED, 16000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, inBuf)
            if (audioRecord?.state != AudioRecord.STATE_INITIALIZED) {
                audioRecord?.release()
                audioRecord = AudioRecord(MediaRecorder.AudioSource.MIC, 16000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, inBuf)
            }
            audioRecord?.startRecording()
            onStatusChange("Ready ($targetLanguage)")

            captureThread = Thread {
                val buf = ByteArray(1600)
                while (isStreaming) {
                    val n = audioRecord?.read(buf, 0, buf.size) ?: -1
                    val canSend = System.currentTimeMillis() >= muteMicUntilMs && playQueue.isEmpty()
                    if (n > 0 && isSetupDone && canSend) {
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
        playQueue.clear()
        try {
            captureThread?.interrupt()
            playThread?.interrupt()
            audioRecord?.stop(); audioRecord?.release()
            audioTrack?.stop(); audioTrack?.release()
            webSocket?.close(1000, "Stop")
        } catch (_: Exception) {}
        audioRecord = null; audioTrack = null; webSocket = null
    }
}
