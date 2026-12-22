package com.cellclaw.wakeword

import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.IBinder
import android.os.PowerManager
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.util.Log
import androidx.core.app.NotificationCompat
import com.cellclaw.CellClawApp
import com.cellclaw.R
import com.cellclaw.agent.AgentLoop
import com.cellclaw.agent.SessionManager
import com.cellclaw.ui.MainActivity
import com.cellclaw.voice.VoiceManager
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.selects.select

/**
 * Wake-word detection is permitted only during an active Soli session.
 * The service fails closed whenever session state cannot be confirmed.
 */
@AndroidEntryPoint
class WakeWordService : Service() {

    @Inject lateinit var wakeWordDetector: WakeWordDetector
    @Inject lateinit var voiceManager: VoiceManager
    @Inject lateinit var agentLoop: AgentLoop
    @Inject lateinit var sessionManager: SessionManager

    private var wakeLock: PowerManager.WakeLock? = null
    private var serviceScope: CoroutineScope? = null
    private var audioRecord: AudioRecord? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        // Do not acquire a wake lock until an active session is confirmed.
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                if (!sessionManager.isSessionActive()) {
                    Log.i(TAG, "Start rejected: Soli session is OFF")
                    stopSelf(startId)
                    return START_NOT_STICKY
                }

                try {
                    startForeground(
                        NOTIFICATION_ID,
                        buildNotification("Listening for wake word...")
                    )
                    acquireWakeLock()
                    startDetection()
                } catch (e: Exception) {
                    Log.e(TAG, "Could not start wake-word service: ${e.message}")
                    stopDetection()
                    releaseWakeLock()
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf(startId)
                }
            }

            ACTION_STOP -> {
                stopDetection()
                releaseWakeLock()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf(startId)
            }

            else -> {
                stopSelf(startId)
                return START_NOT_STICKY
            }
        }

        return START_NOT_STICKY
    }

    override fun onDestroy() {
        stopDetection()
        releaseWakeLock()
        super.onDestroy()
    }

    private fun startDetection() {
        if (!sessionManager.isSessionActive()) {
            stopSelf()
            return
        }

        if (serviceScope != null) return

        try {
            wakeWordDetector.initialize()

            if (!sessionManager.isSessionActive()) {
                wakeWordDetector.release()
                stopSelf()
                return
            }

            if (!wakeWordDetector.isInitialized) {
                Log.e(TAG, "WakeWordDetector failed to initialize")
                stopSelf()
                return
            }

            voiceManager.initialize()

            if (!sessionManager.isSessionActive()) {
                voiceManager.stopListening()
                wakeWordDetector.release()
                stopSelf()
                return
            }

            serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

            serviceScope?.launch {
                runDetectionLoop()
            }
        } catch (e: Exception) {
            Log.e(TAG, "Wake-word initialization failed: ${e.message}")
            stopSelf()
        }
    }

    private fun stopDetection() {
        serviceScope?.cancel()
        serviceScope = null

        try {
            audioRecord?.let { recorder ->
                if (recorder.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                    recorder.stop()
                }
                recorder.release()
            }
        } catch (e: Exception) {
            Log.w(TAG, "Audio recorder shutdown: ${e.message}")
        }

        audioRecord = null

        try {
            voiceManager.stopListening()
        } catch (e: Exception) {
            Log.w(TAG, "Voice shutdown: ${e.message}")
        }

        try {
            wakeWordDetector.release()
        } catch (e: Exception) {
            Log.w(TAG, "Detector shutdown: ${e.message}")
        }
    }

    private suspend fun runDetectionLoop() {
        val sampleRate = 16000
        val windowSamples = sampleRate * 3 / 2
        val hopSamples = windowSamples / 2

        try {
            if (!sessionManager.isSessionActive()) return

            val bufferSize = maxOf(
                AudioRecord.getMinBufferSize(
                    sampleRate,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT
                ),
                windowSamples * 2
            )

            if (!sessionManager.isSessionActive()) return

            audioRecord = AudioRecord(
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                sampleRate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                bufferSize
            )

            if (audioRecord?.state != AudioRecord.STATE_INITIALIZED) {
                Log.e(TAG, "AudioRecord failed to initialize")
                return
            }

            if (!sessionManager.isSessionActive()) return

            audioRecord?.startRecording()
            Log.d(TAG, "Wake-word detection started")

            val ringBuffer = ShortArray(windowSamples)
            var ringPos = 0
            var samplesRead = 0
            val readChunk = ShortArray(hopSamples)

            while (
                coroutineContext.isActive &&
                sessionManager.isSessionActive()
            ) {
                val read = audioRecord?.read(readChunk, 0, hopSamples) ?: -1

                if (!sessionManager.isSessionActive()) break

                if (read < 0) {
                    Log.w(TAG, "Audio read failed: $read")
                    break
                }

                if (read == 0) {
                    delay(10)
                    continue
                }

                for (i in 0 until read) {
                    ringBuffer[ringPos] = readChunk[i]
                    ringPos = (ringPos + 1) % windowSamples
                }

                samplesRead += read

                if (samplesRead < windowSamples) continue
                if (!sessionManager.isSessionActive()) break

                val window = ShortArray(windowSamples)

                for (i in 0 until windowSamples) {
                    window[i] = ringBuffer[(ringPos + i) % windowSamples]
                }

                if (!sessionManager.isSessionActive()) break

                val confidence = wakeWordDetector.detect(window)

                if (!sessionManager.isSessionActive()) break

                if (confidence >= DETECTION_THRESHOLD) {
                    Log.d(TAG, "Wake word detected")
                    handleWakeWordDetected()
                }
            }
        } catch (e: SecurityException) {
            Log.e(TAG, "Microphone permission unavailable: ${e.message}")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Wake-word detection failed: ${e.message}")
        } finally {
            withContext(Dispatchers.Main) {
                if (!sessionManager.isSessionActive()) {
                    Log.i(TAG, "Session OFF: stopping wake-word service")
                    stopDetection()
                    releaseWakeLock()
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                } else {
                    stopSelf()
                }
            }
        }
    }

    private suspend fun handleWakeWordDetected() {
        if (!sessionManager.isSessionActive()) return

        withContext(Dispatchers.Main) {
            if (!sessionManager.isSessionActive()) return@withContext

            vibrate()
            wakeScreen()

            val manager =
                getSystemService(NOTIFICATION_SERVICE) as android.app.NotificationManager

            manager.notify(
                NOTIFICATION_ID,
                buildNotification("Wake word detected! Listening...")
            )

            if (sessionManager.isSessionActive()) {
                voiceManager.startListening()
            }
        }

        if (!sessionManager.isSessionActive()) {
            withContext(Dispatchers.Main) {
                voiceManager.stopListening()
            }
            return
        }

        val text = withTimeoutOrNull(COMMAND_TIMEOUT_MS) {
            coroutineScope {
                val recognized = async {
                    voiceManager.recognizedText.first()
                }

                val sessionEnded = async {
                    sessionManager.isActive.first { active -> !active }
                }

                select<String?> {
                    recognized.onAwait { it }
                    sessionEnded.onAwait { null }
                }
            }
        }

        if (!sessionManager.isSessionActive()) {
            withContext(Dispatchers.Main) {
                voiceManager.stopListening()
            }
            return
        }

        if (!text.isNullOrBlank()) {
            Log.d(TAG, "Voice command received")

            if (sessionManager.isSessionActive()) {
                agentLoop.submitMessage(text)
            }
        } else {
            Log.d(TAG, "No voice command received")
        }

        if (!sessionManager.isSessionActive()) return

        withContext(Dispatchers.Main) {
            if (sessionManager.isSessionActive()) {
                val manager =
                    getSystemService(NOTIFICATION_SERVICE) as android.app.NotificationManager

                manager.notify(
                    NOTIFICATION_ID,
                    buildNotification("Listening for wake word...")
                )
            }
        }
    }

    private fun vibrate() {
        try {
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S) {
                val vibratorManager =
                    getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager

                vibratorManager.defaultVibrator.vibrate(
                    VibrationEffect.createOneShot(
                        200,
                        VibrationEffect.DEFAULT_AMPLITUDE
                    )
                )
            } else {
                @Suppress("DEPRECATION")
                val vibrator =
                    getSystemService(Context.VIBRATOR_SERVICE) as Vibrator

                vibrator.vibrate(
                    VibrationEffect.createOneShot(
                        200,
                        VibrationEffect.DEFAULT_AMPLITUDE
                    )
                )
            }
        } catch (e: Exception) {
            Log.w(TAG, "Vibration failed: ${e.message}")
        }
    }

    private fun wakeScreen() {
        try {
            val powerManager = getSystemService(POWER_SERVICE) as PowerManager

            @Suppress("DEPRECATION")
            val screenLock = powerManager.newWakeLock(
                PowerManager.FULL_WAKE_LOCK or
                    PowerManager.ACQUIRE_CAUSES_WAKEUP or
                    PowerManager.ON_AFTER_RELEASE,
                "Soli::WakeScreenLock"
            )

            screenLock.acquire(5000L)
            screenLock.release()
        } catch (e: Exception) {
            Log.w(TAG, "Wake screen failed: ${e.message}")
        }
    }

    private fun buildNotification(text: String): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, WakeWordService::class.java).apply {
                action = ACTION_STOP
            },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        return NotificationCompat.Builder(this, CellClawApp.CHANNEL_WAKE_WORD)
            .setContentTitle("Soli Wake Word")
            .setContentText(text)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentIntent(openIntent)
            .setOngoing(true)
            .setSilent(true)
            .addAction(0, "Stop", stopIntent)
            .build()
    }

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return

        val powerManager = getSystemService(POWER_SERVICE) as PowerManager

        wakeLock = powerManager.newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK,
            "Soli::WakeWordWakeLock"
        ).apply {
            acquire()
        }
    }

    private fun releaseWakeLock() {
        wakeLock?.let { lock ->
            if (lock.isHeld) {
                lock.release()
            }
        }
        wakeLock = null
    }

    companion object {
        const val ACTION_START = "com.cellclaw.wakeword.START"
        const val ACTION_STOP = "com.cellclaw.wakeword.STOP"
        const val NOTIFICATION_ID = 2

        private const val DETECTION_THRESHOLD = 0.85f
        private const val COMMAND_TIMEOUT_MS = 30_000L
        private const val TAG = "SoliWakeWordService"
    }
}
