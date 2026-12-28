package com.raythurnvoid.onlywhispers

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.os.Build
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognitionService
import android.speech.RecognitionSupport
import android.speech.RecognitionSupportCallback
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import androidx.annotation.RequiresApi
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Locale

internal class SpeechProblem(val messageId: Int) : Exception()

/** One keyboard take. The Google service owns the microphone from start to finish. */
internal class GoogleSpeech(private val context: Context) {
    private var active: SpeechRecognizer? = null

    fun stop() = active?.stopListening()

    suspend fun recognize(
        allowOnline: suspend () -> Unit,
        starting: (local: Boolean) -> Unit,
        ready: () -> Unit,
        level: (Float) -> Unit,
        ended: () -> Unit,
    ): String {
        val language = Locale.getDefault().stripExtensions().toLanguageTag()
        val services = context.packageManager.queryIntentServices(Intent(RecognitionService.SERVICE_INTERFACE), 0)
        var problem = R.string.google_missing
        for (component in listOf(DEVICE, REGULAR)) {
            val local = component == DEVICE
            if (local && (Build.VERSION.SDK_INT < 31 || !SpeechRecognizer.isOnDeviceRecognitionAvailable(context))) continue
            if (services.none {
                    val service = it.serviceInfo
                    service.packageName == component.packageName && service.name == component.className &&
                        service.exported && service.applicationInfo.flags and ApplicationInfo.FLAG_SYSTEM != 0
                }) continue
            val request = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                .putExtra(RecognizerIntent.EXTRA_LANGUAGE, language)
                .putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, local)
            val recognizer = try {
                SpeechRecognizer.createSpeechRecognizer(context, component)
            } catch (_: UnsupportedOperationException) {
                continue
            }
            val result = CompletableDeferred<String>()
            var listening = false
            try {
                recognizer.setRecognitionListener(object : RecognitionListener {
                    override fun onReadyForSpeech(params: Bundle?) {
                        if (listening && !result.isCompleted) ready()
                    }

                    override fun onRmsChanged(rmsdB: Float) {
                        if (listening && !result.isCompleted) level((rmsdB / 10f).coerceIn(0f, 1f))
                    }

                    override fun onEndOfSpeech() {
                        if (listening && !result.isCompleted) ended()
                    }

                    override fun onEndOfSegmentedSession() = onError(SpeechRecognizer.ERROR_NO_MATCH)

                    override fun onResults(results: Bundle?) {
                        if (!listening) return
                        val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
                        if (text.isNullOrBlank()) onError(SpeechRecognizer.ERROR_NO_MATCH) else result.complete(text)
                    }

                    override fun onError(error: Int) {
                        val message = when (error) {
                            SpeechRecognizer.ERROR_AUDIO, SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> R.string.microphone_failed
                            SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> R.string.google_no_words
                            SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED, SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE -> R.string.google_language
                            else -> R.string.google_failed
                        }
                        result.completeExceptionally(SpeechProblem(message))
                    }

                    override fun onBeginningOfSpeech() {}
                    override fun onBufferReceived(buffer: ByteArray?) {}
                    override fun onPartialResults(partialResults: Bundle?) {}
                    override fun onEvent(eventType: Int, params: Bundle?) {}
                })
                if (Build.VERSION.SDK_INT >= 33 && !supports(recognizer, request, language, local)) {
                    problem = R.string.google_language
                    continue
                }
                if (result.isCompleted) return result.await()
                if (!local) allowOnline()
                currentCoroutineContext().ensureActive()
                starting(local)
                active = recognizer
                listening = true
                recognizer.startListening(request)
                return result.await()
            } finally {
                result.cancel()
                active = null
                try {
                    if (listening) recognizer.cancel()
                } finally {
                    recognizer.destroy()
                }
            }
        }
        throw SpeechProblem(problem)
    }

    @RequiresApi(33)
    private suspend fun supports(recognizer: SpeechRecognizer, request: Intent, language: String, local: Boolean): Boolean {
        val answer = CompletableDeferred<Boolean>()
        recognizer.checkRecognitionSupport(request, context.mainExecutor, object : RecognitionSupportCallback {
            override fun onSupportResult(support: RecognitionSupport) {
                fun matches(tag: String) = language.equals(tag, ignoreCase = true)
                val installed = support.installedOnDeviceLanguages.any(::matches)
                val online = support.onlineLanguages
                // The offline hint alone can be ignored. Require Google's device service and an installed model.
                answer.complete(if (local) installed && online.isEmpty() else installed || online.any(::matches))
            }

            override fun onError(error: Int) {
                when (error) {
                    SpeechRecognizer.ERROR_CANNOT_CHECK_SUPPORT -> answer.complete(!local)
                    SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED, SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE -> answer.complete(false)
                    else -> if (local) answer.complete(false) else answer.completeExceptionally(SpeechProblem(R.string.google_failed))
                }
            }
        })
        return withTimeoutOrNull(5_000) { answer.await() } ?: if (local) false else throw SpeechProblem(R.string.google_failed)
    }

    companion object {
        const val ONLINE = "google_online"
        private val DEVICE = ComponentName("com.google.android.as", "com.google.android.apps.miphone.aiai.app.AiAiSpeechRecognitionService")
        private val REGULAR = ComponentName("com.google.android.tts", "com.google.android.apps.speech.tts.googletts.service.GoogleTTSRecognitionService")
    }
}
