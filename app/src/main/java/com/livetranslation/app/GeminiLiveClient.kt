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
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

class GeminiLiveClient(
    private val apiKey: String,
    private val targetLanguage: String,
    private val modelId: String = "models/gemini-2.5-flash-native-audio-preview-09-2025",
    private val onStatusChange: (String) -> Unit,
    private val onError: (String) -> Unit
) {
    private val client = OkHttpClient.Builder()
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .pingInterval(15, TimeUnit.SECONDS)
        .build()

    private var webSocket: WebSocket? = null
    private var audioRecord: AudioRecord? = null
    private var audioTrack: AudioTrack? = null

    @Volatile private var isStreaming = false
    @Volatile private var isSetupDone = false
    @Volatile private var muteMicUntilMs = 0L

    private val audioOutQueue = LinkedBlockingQueue<ByteArray>()
    private var captureThread: Thread? = null
    private var playbackThread: Thread? = null

    fun start() {
        if (isStreaming) return
        isSetupDone = false
        muteMicUntilMs = 0L
        audioOutQueue.clear()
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
                            JSONObject()
                                .put("responseModalities", JSONArray().put("AUDIO"))
                                .put("temperature", 0.2)
                        )
                        .put(
                            "systemInstruction",
                            JSONObject().put(
                                "parts",
                                JSONArray().put(
                                    JSONObject().put(
                                        "text",
                                        "You are a live simultaneous voice dubber. Translate each incoming English phrase into ultra-concise, fast spoken $targetLanguage immediately as you hear it, matching the speaker's pace. Keep phrases short so you never fall behind. Never repeat previous lines."
                                    )
                                )
                            )
                        )
                )
                ws.send(setup.toString())
            }

            override fun onMessage(ws: WebSocket, text: String) = handleServerPayload(text)
            override fun onMessage(ws: WebSocket, bytes: ByteString) = handleServerPayload(bytes.utf8())

            override fun onFailure(ws: WebSocket, t: Throwable, res: Response?) {
                onError("Net: ${t.message?.take(25) ?: "Failed"}")
                stop()
            }

            override fun onClosed(ws: WebSocket, code: Int, reason: String) {
                onError("Closed($code): ${reason.take(22)}")
                stop()
            }
        })
    }

    private fun handleServerPayload(text: String) {
        try {
            val root = JSONObject(text)
            if (root.has("setupComplete")) {
                isSetupDone = true
                startAudioPipeline()
                return
            }

            val err = root.optJSONObject("error")
            if (err != null) {
                onError("API: ${err.optString("message").take(28)}")
                return
            }

            val serverContent = root.optJSONObject("serverContent") ?: return
            if (serverContent.optBoolean("turnComplete", false)) {
                muteMicUntilMs = maxOf(muteMicUntilMs, System.currentTimeMillis() + 120L)
                onStatusChange("Ready ($targetLanguage)")
            }

            val parts = serverContent.optJSONObject("modelTurn")?.optJSONArray("parts") ?: return
            for (i in 0 until parts.length()) {
                val data = parts.optJSONObject(i)
                    ?.optJSONObject("inlineData")
                    ?.optString("data") ?: continue
                if (data.isNotEmpty()) {
                    val pcmBytes = Base64.decode(data, Base64.DEFAULT)
                    val durationMs = pcmBytes.size / 48L
                    muteMicUntilMs = maxOf(muteMicUntilMs, System.currentTimeMillis()) + durationMs + 100L
                    onStatusChange("Speaking $targetLanguage...")
                    audioOutQueue.offer(pcmBytes)
                }
            }
        } catch (_: Exception) {
        }
    }

    private fun startAudioPipeline() {
        if (isStreaming) return
        isStreaming = true

        val outMin = AudioTrack.getMinBufferSize(
            24000,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        val outBuf = maxOf(outMin * 3, 6144)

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
            .setBufferSizeInBytes(outBuf)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()

        audioTrack?.play()

        playbackThread = Thread {
            while (isStreaming) {
                try {
                    val chunk = audioOutQueue.poll(50, TimeUnit.MILLISECONDS) ?: continue
                    if (audioTrack?.playState != AudioTrack.PLAYSTATE_PLAYING) {
                        audioTrack?.play()
                    }
                    audioTrack?.write(chunk, 0, chunk.size)
                } catch (_: InterruptedException) {
                    break
                } catch (_: Exception) {
                }
            }
        }.apply { start() }

        val inMin = AudioRecord.getMinBufferSize(
            16000,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        val inBuf = maxOf(inMin * 2, 3200)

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
            onStatusChange("Ready ($targetLanguage)")

            captureThread = Thread {
                // 960 bytes = 30ms at 16kHz 16-bit mono for ultra-low latency
                val readBuf = ByteArray(960)
                var continuousSpeechMs = 0L
                while (isStreaming) {
                    val count = audioRecord?.read(readBuf, 0, readBuf.size) ?: -1
                    val micOpen = System.currentTimeMillis() >= muteMicUntilMs && audioOutQueue.isEmpty()
                    if (count > 0 && isSetupDone && micOpen) {
                        val b64 = Base64.encodeToString(readBuf, 0, count, Base64.NO_WRAP)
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

                        continuousSpeechMs += 30L
                        // Flush phrase every ~1.8s so continuous speech translates immediately without waiting
                        if (continuousSpeechMs >= 1800L) {
                            continuousSpeechMs = 0L
                            val flush = JSONObject().put(
                                "clientContent",
                                JSONObject().put("turnComplete", true)
                            )
                            webSocket?.send(flush.toString())
                        }
                    } else {
                        continuousSpeechMs = 0L
                    }
                }
            }.apply { start() }
        } catch (_: SecurityException) {
            onError("Mic permission denied")
            stop()
        }
    }

    fun stop() {
        isStreaming = false
        isSetupDone = false
        audioOutQueue.clear()
        try {
            captureThread?.interrupt()
            playbackThread?.interrupt()
            audioRecord?.stop()
            audioRecord?.release()
            audioTrack?.stop()
            audioTrack?.release()
            webSocket?.close(1000, "Stopped")
        } catch (_: Exception) {
        }
        audioRecord = null
        audioTrack = null
        webSocket = null
    }
}
