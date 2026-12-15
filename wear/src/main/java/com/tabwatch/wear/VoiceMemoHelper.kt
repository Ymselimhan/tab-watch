package com.tabwatch.wear

import android.content.Context
import android.media.MediaRecorder
import android.os.Build
import android.util.Base64
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.File

object VoiceMemoHelper {

    private const val TAG = "VoiceMemoHelper"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var recorder: MediaRecorder? = null
    private var outputFile: File? = null
    private var recordJob: Job? = null
    @Volatile
    var isRecording: Boolean = false
        private set

    fun toggleRecordAndSend(context: Context, maxSeconds: Int = 6) {
        if (isRecording) {
            stopAndSend(context)
            return
        }
        startRecording(context, maxSeconds)
    }

    private fun startRecording(context: Context, maxSeconds: Int) {
        var mr: MediaRecorder? = null
        try {
            val file = File(context.cacheDir, "watch_voice_memo_${System.currentTimeMillis()}.m4a")
            if (file.exists()) file.delete()
            outputFile = file

            mr = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                MediaRecorder(context)
            } else {
                @Suppress("DEPRECATION")
                MediaRecorder()
            }
            mr.setAudioSource(MediaRecorder.AudioSource.MIC)
            mr.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            mr.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            mr.setAudioSamplingRate(16000)
            mr.setAudioEncodingBitRate(24000)
            mr.setOutputFile(file.absolutePath)
            mr.prepare()
            mr.start()

            recorder = mr
            isRecording = true
            vibrateWatchTick(context, strong = true)

            recordJob?.cancel()
            recordJob = scope.launch {
                for (rem in maxSeconds downTo 1) {
                    if (!isRecording) break
                    WatchRepository.setVoiceStatus("KAYIT: ${rem}s (Bitirmek için dokun)")
                    delay(1000L)
                }
                if (isRecording) {
                    stopAndSend(context)
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed starting voice memo recorder", e)
            runCatching { mr?.release() }
            recorder = null
            isRecording = false
            WatchRepository.setVoiceStatus("Mikrofon hatası: ${e.message}")
        }
    }

    @Synchronized
    fun stopAndSend(context: Context) {
        if (!isRecording) return
        isRecording = false
        recordJob?.cancel()
        try {
            recorder?.stop()
        } catch (_: Exception) {
        } finally {
            runCatching { recorder?.release() }
            recorder = null
        }

        val file = outputFile
        outputFile = null
        if (file == null || !file.exists() || file.length() < 128L) {
            runCatching { file?.delete() }
            WatchRepository.setVoiceStatus("Kayıt çok kısa")
            return
        }

        scope.launch {
            try {
                val bytes = file.readBytes()
                val kb = (bytes.size / 1024).coerceAtLeast(1)
                if (!WatchRepository.connected.value) {
                    WatchRepository.setVoiceStatus("Tablet bağlı değil (${kb} KB)")
                    return@launch
                }
                WatchRepository.setVoiceStatus("BLE ile gönderiliyor (${kb} KB)...")
                val b64 = Base64.encodeToString(bytes, Base64.NO_WRAP)
                WatchBleClientService.sendCommand(
                    context = context,
                    action = "send_voice",
                    arg = "Watch 7 Ses Kaydı",
                    extra = b64
                )
                if (WatchRepository.connected.value) {
                    vibrateWatchTick(context, strong = true)
                    WatchRepository.setVoiceStatus("Tablete gönderildi ✓ (${kb} KB)")
                } else {
                    WatchRepository.setVoiceStatus("Bağlantı koptu, gönderilemedi")
                }
            } catch (e: Exception) {
                Log.e(TAG, "Failed sending voice memo", e)
                WatchRepository.setVoiceStatus("Gönderim hatası")
            } finally {
                runCatching { file.delete() }
            }
        }
    }
}
