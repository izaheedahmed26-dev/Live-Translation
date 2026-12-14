package com.livetranslation.app

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.util.Base64
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

class GeminiLiveClient(
    private val apiKey: String,
    private val targetLanguage: String,
    private val modelId: String = "models/gemini-4-live-translate",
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

    @Volatile
    private var isStreaming = false
    private var captureThread: Thread? = null

    fun start() {
        if (isStreaming) return
        onStatusChange("Connecting...")

        val wsUrl =
            "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent?key=$apiKey"

        val request = Request.Builder().url(wsUrl).build()
        webSocket = client.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                sendSetupMessage(webSocket)
                startAudioPlayback()
                startAudioCapture()
                onStatusChange("Listening ($targetLanguage)")
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                handleServerMessage(text)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                onError("Connection error: ${t.message ?: "Unknown"}")
                stop()
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                onStatusChange("Disconnected")
                stop()
            }
        })
    }

    private fun sendSetupMessage(ws: WebSocket) {
        val setupJson = JSONObject().apply {
            put("setup", JSONObject().apply {
                put("model", modelId)
                put("generationConfig", JSONObject().apply {
                    put("responseModalities", JSONArray().put("AUDIO"))
                    put("speechConfig", JSONObject().apply {
                        put("voiceConfig", JSONObject().apply {
                            put("prebuiltVoiceConfig", JSONObject().apply {
                                put("voiceName", "Aoede")
                            })
                        })
                    })
                })
                put("systemInstruction", JSONObject().apply {
                    put("parts", JSONArray().put(JSONObject().apply {
                        put(
                            "text",
                            "You are a real-time simultaneous voice interpreter. Listen to the incoming spoken English and translate it continuously and immediately into natural, clear spoken $targetLanguage. Speak ONLY the translated $targetLanguage audio without greetings, explanations, or commentary."
                        )
                    }))
                })
            })
        }
        ws.send(setupJson.toString())
    }

    private fun startAudioPlayback() {
        val sampleRate = 24000
        val minBuf = AudioTrack.getMinBufferSize(
            sampleRate,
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
                    .setSampleRate(sampleRate)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build()
            )
            .setBufferSizeInBytes(minBuf * 2)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
        audioTrack?.play()
    }

    private fun startAudioCapture() {
        val sampleRate = 16000
        val minBuf = AudioRecord.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        val bufferSize = maxOf(minBuf * 2, 4096)

        try {
            audioRecord = AudioRecord(
                MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                sampleRate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                bufferSize
            )

            val sessionId = audioRecord?.audioSessionId ?: 0
            if (sessionId != 0) {
                if (AcousticEchoCanceler.isAvailable()) {
                    AcousticEchoCanceler.create(sessionId)?.enabled = true
                }
                if (NoiseSuppressor.isAvailable()) {
                    NoiseSuppressor.create(sessionId)?.enabled = true
                }
            }

            audioRecord?.startRecording()
            isStreaming = true

            captureThread = Thread {
                val pcmBuffer = ByteArray(2048)
                while (isStreaming) {
                    val readBytes = audioRecord?.read(pcmBuffer, 0, pcmBuffer.size) ?: -1
                    if (readBytes > 0) {
                        val b64Audio = Base64.encodeToString(pcmBuffer, 0, readBytes, Base64.NO_WRAP)
                        sendAudioChunk(b64Audio)
                    }
                }
            }.apply { start() }
        } catch (e: SecurityException) {
            onError("Microphone permission denied")
            stop()
        }
    }

    private fun sendAudioChunk(base64Pcm: String) {
        val msg = JSONObject().apply {
            put("realtimeInput", JSONObject().apply {
                put("mediaChunks", JSONArray().put(JSONObject().apply {
                    put("mimeType", "audio/pcm;rate=16000")
                    put("data", base64Pcm)
                }))
            })
        }
        webSocket?.send(msg.toString())
    }

    private fun handleServerMessage(text: String) {
        try {
            val root = JSONObject(text)
            val serverContent = root.optJSONObject("serverContent") ?: return
            val modelTurn = serverContent.optJSONObject("modelTurn") ?: return
            val parts = modelTurn.optJSONArray("parts") ?: return

            for (i in 0 until parts.length()) {
                val part = parts.optJSONObject(i) ?: continue
                val inlineData = part.optJSONObject("inlineData") ?: continue
                val mime = inlineData.optString("mimeType")
                if (mime.startsWith("audio/pcm")) {
                    val data = inlineData.optString("data")
                    if (data.isNotEmpty()) {
                        val audioBytes = Base64.decode(data, Base64.DEFAULT)
                        audioTrack?.write(audioBytes, 0, audioBytes.size)
                    }
                }
            }
        } catch (_: Exception) {
        }
    }

    fun stop() {
        isStreaming = false
        try {
            captureThread?.interrupt()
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
        onStatusChange("Stopped")
    }
}
