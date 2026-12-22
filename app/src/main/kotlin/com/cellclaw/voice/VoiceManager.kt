
package com.cellclaw.voice

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Log
import com.cellclaw.agent.SessionManager
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class VoiceManager @Inject constructor(
    @ApplicationContext private val context: Context,
    private val sessionManager: SessionManager
) {
    private val mainHandler = Handler(Looper.getMainLooper())

    private var speechRecognizer: SpeechRecognizer? = null
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var recognizerStarting = false

    private val _isListening = MutableStateFlow(false)
    val isListening: StateFlow<Boolean> = _isListening.asStateFlow()

    private val _recognizedText = MutableSharedFlow<String>(extraBufferCapacity = 8)
    val recognizedText: SharedFlow<String> = _recognizedText.asSharedFlow()

    private val _isSpeaking = MutableStateFlow(false)
    val isSpeaking: StateFlow<Boolean> = _isSpeaking.asStateFlow()

    private fun onMainThread(action: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            action()
        } else {
            mainHandler.post(action)
        }
    }

    fun initialize() {
        onMainThread {
            if (!SpeechRecognizer.isRecognitionAvailable(context)) {
                Log.w(TAG, "Speech recognition not available on this device")
                return@onMainThread
            }

            if (tts != null) return@onMainThread

            tts = TextToSpeech(context) { status ->
                onMainThread {
                    ttsReady = status == TextToSpeech.SUCCESS

                    if (ttsReady) {
                        tts?.language = Locale.getDefault()
                        tts?.setOnUtteranceProgressListener(
                            object : UtteranceProgressListener() {
                                override fun onStart(utteranceId: String?) {
                                    if (sessionManager.isSessionActive()) {
                                        _isSpeaking.value = true
                                    } else {
                                        stopSpeakingOnMainThread()
                                    }
                                }

                                override fun onDone(utteranceId: String?) {
                                    _isSpeaking.value = false
                                }

                                @Deprecated("Deprecated in API")
                                override fun onError(utteranceId: String?) {
                                    _isSpeaking.value = false
                                }
                            }
                        )

                        Log.d(TAG, "TTS initialized successfully")
                    } else {
                        Log.e(TAG, "TTS initialization failed")
                    }
                }
            }
        }
    }

    fun startListening() {
        onMainThread {
            startListeningOnMainThread()
        }
    }

    private fun startListeningOnMainThread() {
        if (!sessionManager.isSessionActive()) {
            Log.i(TAG, "Voice input blocked: Soli session is OFF")
            stopListeningOnMainThread()
            return
        }

        if (_isListening.value || recognizerStarting) return

        try {
            speechRecognizer?.destroy()
            speechRecognizer = null

            val recognizer = SpeechRecognizer.createSpeechRecognizer(context)
            speechRecognizer = recognizer
            recognizerStarting = true

            recognizer.setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) {
                    recognizerStarting = false

                    if (sessionManager.isSessionActive()) {
                        _isListening.value = true
                        Log.d(TAG, "Ready for speech")
                    } else {
                        stopListeningOnMainThread()
                    }
                }

                override fun onBeginningOfSpeech() {}

                override fun onRmsChanged(rmsdB: Float) {}

                override fun onBufferReceived(buffer: ByteArray?) {}

                override fun onEndOfSpeech() {
                    _isListening.value = false
                }

                override fun onError(error: Int) {
                    recognizerStarting = false
                    _isListening.value = false
                    Log.w(TAG, "Recognition error: $error")
                }

                override fun onResults(results: Bundle?) {
                    recognizerStarting = false
                    _isListening.value = false

                    if (!sessionManager.isSessionActive()) {
                        Log.i(
                            TAG,
                            "Recognition result discarded: Soli session is OFF"
                        )
                        return
                    }

                    val matches =
                        results?.getStringArrayList(
                            SpeechRecognizer.RESULTS_RECOGNITION
                        )
                    val text = matches?.firstOrNull()

                    if (!text.isNullOrBlank() &&
                        sessionManager.isSessionActive()
                    ) {
                        _recognizedText.tryEmit(text)
                        Log.d(TAG, "Voice command recognized")
                    }
                }

                override fun onPartialResults(partialResults: Bundle?) {}

                override fun onEvent(eventType: Int, params: Bundle?) {}
            })

            if (!sessionManager.isSessionActive()) {
                stopListeningOnMainThread()
                return
            }

            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(
                    RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                    RecognizerIntent.LANGUAGE_MODEL_FREE_FORM
                )
                putExtra(
                    RecognizerIntent.EXTRA_LANGUAGE,
                    Locale.getDefault()
                )
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            }

            recognizer.startListening(intent)
        } catch (e: Exception) {
            recognizerStarting = false
            _isListening.value = false
            Log.e(TAG, "Failed to start listening: ${e.message}")
            stopListeningOnMainThread()
        }
    }

    fun stopListening() {
        onMainThread {
            stopListeningOnMainThread()
        }
    }

    private fun stopListeningOnMainThread() {
        try {
            recognizerStarting = false
            speechRecognizer?.cancel()
            speechRecognizer?.destroy()
            speechRecognizer = null
            _isListening.value = false
        } catch (e: Exception) {
            Log.e(TAG, "Failed to stop listening: ${e.message}")
        }
    }

    fun speak(text: String) {
        onMainThread {
            if (!sessionManager.isSessionActive()) {
                Log.i(TAG, "Speech output blocked: Soli session is OFF")
                stopSpeakingOnMainThread()
                return@onMainThread
            }

            if (!ttsReady) {
                Log.w(TAG, "TTS not ready")
                return@onMainThread
            }

            val utteranceId = "cellclaw_${System.currentTimeMillis()}"

            if (sessionManager.isSessionActive()) {
                tts?.speak(text, TextToSpeech.QUEUE_ADD, null, utteranceId)
            }
        }
    }

    fun stopSpeaking() {
        onMainThread {
            stopSpeakingOnMainThread()
        }
    }

    private fun stopSpeakingOnMainThread() {
        try {
            tts?.stop()
            _isSpeaking.value = false
        } catch (e: Exception) {
            Log.e(TAG, "Failed to stop speaking: ${e.message}")
        }
    }

    fun destroy() {
        onMainThread {
            stopListeningOnMainThread()
            stopSpeakingOnMainThread()

            tts?.shutdown()
            tts = null
            ttsReady = false

            _isListening.value = false
            _isSpeaking.value = false
        }
    }

    companion object {
        private const val TAG = "SoliVoiceManager"
    }
}
