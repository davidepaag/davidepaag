// Occhiali AI - l'assistente
//
// Un giro completo: ascolta la domanda (in italiano), scatta una foto dagli occhiali, manda
// domanda + foto al server sul PC di casa, legge la risposta ad alta voce.
//
// Niente servizi esterni: il riconoscimento vocale usa quello offline di Android quando c'è,
// la voce usa la sintesi vocale di Android, il "cervello" è il PC di Davide.

package com.meta.wearable.dat.externalsampleapps.cameraaccess.assistant

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Base64
import android.util.Log
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import java.util.UUID
import kotlin.coroutines.resume
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import org.json.JSONObject

enum class AssistantStatus(val label: String) {
  PRONTO("Pronto"),
  ASCOLTO("Ti ascolto…"),
  FOTO("Guardo…"),
  PENSO("Ci penso…"),
  PARLO("Rispondo…"),
  ERRORE("Errore"),
}

data class AssistantState(
    val status: AssistantStatus = AssistantStatus.PRONTO,
    val question: String = "",
    val answer: String = "",
    val error: String? = null,
    val server: String = "",
    val token: String = "",
    val brain: String = "locale",
) {
  val isBusy: Boolean
    get() = status != AssistantStatus.PRONTO && status != AssistantStatus.ERRORE

  val isConfigured: Boolean
    get() = server.isNotBlank() && token.isNotBlank()
}

class AssistantController(context: Context) {
  companion object {
    private const val TAG = "OcchialiAI"
    private const val PREFS = "occhiali_ai"
    private const val MAX_SIDE = 1024
    private const val JPEG_QUALITY = 80
    private const val TIMEOUT_MS = 120_000
  }

  private val appContext = context.applicationContext
  private val prefs = appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
  private val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager

  private val _state =
      MutableStateFlow(
          AssistantState(
              server = prefs.getString("server", "") ?: "",
              token = prefs.getString("token", "") ?: "",
              brain = prefs.getString("brain", "locale") ?: "locale",
          ),
      )
  val state: StateFlow<AssistantState> = _state.asStateFlow()

  private var ttsReady = false
  private lateinit var tts: TextToSpeech

  init {
    tts = TextToSpeech(appContext) { status -> onTtsInit(status) }
  }

  private fun onTtsInit(status: Int) {
    if (status == TextToSpeech.SUCCESS) {
      tts.language = Locale.ITALIAN
      tts.setAudioAttributes(
          AudioAttributes.Builder()
              .setUsage(AudioAttributes.USAGE_ASSISTANT)
              .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
              .build(),
      )
      ttsReady = true
    } else {
      Log.e(TAG, "TextToSpeech non disponibile")
    }
  }

  // MARK: - Impostazioni

  fun saveSettings(server: String, token: String) {
    val cleanServer = server.trim().removePrefix("http://").removeSuffix("/")
    val cleanToken = token.trim()
    prefs.edit().putString("server", cleanServer).putString("token", cleanToken).apply()
    _state.update { it.copy(server = cleanServer, token = cleanToken, error = null) }
  }

  fun setBrain(brain: String) {
    prefs.edit().putString("brain", brain).apply()
    _state.update { it.copy(brain = brain) }
  }

  fun clearError() {
    _state.update { it.copy(status = AssistantStatus.PRONTO, error = null) }
  }

  // MARK: - Un giro completo

  /**
   * Ascolta, guarda, chiede al PC e risponde. [captureBitmap] scatta la foto dagli occhiali (può
   * restituire null: in quel caso si manda solo la domanda).
   */
  suspend fun runTurn(captureBitmap: suspend () -> Bitmap?) {
    val current = _state.value
    if (current.isBusy) return
    if (!current.isConfigured) {
      fail("Prima inserisci indirizzo del PC e password (ingranaggio).")
      return
    }
    stopSpeaking()

    _state.update {
      it.copy(status = AssistantStatus.ASCOLTO, question = "", answer = "", error = null)
    }
    val question = listen()
    if (question.isNullOrBlank()) {
      fail("Non ho sentito niente. Riprova.")
      return
    }
    _state.update { it.copy(status = AssistantStatus.FOTO, question = question) }

    val bitmap = runCatching { captureBitmap() }.getOrNull()
    val imageB64 = bitmap?.let { withContext(Dispatchers.Default) { toJpegBase64(it) } }

    _state.update { it.copy(status = AssistantStatus.PENSO) }
    val answer =
        try {
          askServer(question, imageB64, current.brain, current.server, current.token)
        } catch (e: Exception) {
          Log.e(TAG, "Errore server", e)
          fail(e.message ?: "Il PC non risponde.")
          speak("Non riesco a parlare con il computer.")
          _state.update { it.copy(status = AssistantStatus.ERRORE) }
          return
        }

    _state.update { it.copy(status = AssistantStatus.PARLO, answer = answer) }
    speak(answer)
    _state.update { it.copy(status = AssistantStatus.PRONTO) }
  }

  private fun fail(message: String) {
    _state.update { it.copy(status = AssistantStatus.ERRORE, error = message) }
  }

  // MARK: - Ascolto (microfono degli occhiali quando c'è)

  private fun routeMicToGlasses(): Boolean =
      runCatching {
            val sco =
                audioManager.availableCommunicationDevices.firstOrNull {
                  it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO
                } ?: return@runCatching false
            audioManager.setCommunicationDevice(sco)
          }
          .getOrDefault(false)

  private fun releaseMic() {
    runCatching { audioManager.clearCommunicationDevice() }
  }

  private suspend fun listen(): String? =
      withContext(Dispatchers.Main) {
        val usedGlasses = routeMicToGlasses()
        Log.d(TAG, "Microfono occhiali: $usedGlasses")
        try {
          suspendCancellableCoroutine { cont ->
            val recognizer =
                if (
                    Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                        SpeechRecognizer.isOnDeviceRecognitionAvailable(appContext)
                ) {
                  SpeechRecognizer.createOnDeviceSpeechRecognizer(appContext)
                } else {
                  SpeechRecognizer.createSpeechRecognizer(appContext)
                }
            var finished = false
            fun finish(text: String?) {
              if (finished) return
              finished = true
              recognizer.destroy()
              if (cont.isActive) cont.resume(text)
            }
            recognizer.setRecognitionListener(
                object : RecognitionListener {
                  override fun onResults(results: Bundle?) {
                    val list = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    finish(list?.firstOrNull())
                  }

                  override fun onError(error: Int) {
                    Log.w(TAG, "Riconoscimento vocale: errore $error")
                    finish(null)
                  }

                  override fun onReadyForSpeech(params: Bundle?) {}

                  override fun onBeginningOfSpeech() {}

                  override fun onRmsChanged(rmsdB: Float) {}

                  override fun onBufferReceived(buffer: ByteArray?) {}

                  override fun onEndOfSpeech() {}

                  override fun onPartialResults(partialResults: Bundle?) {}

                  override fun onEvent(eventType: Int, params: Bundle?) {}
                },
            )
            val intent =
                Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                  putExtra(
                      RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                      RecognizerIntent.LANGUAGE_MODEL_FREE_FORM,
                  )
                  putExtra(RecognizerIntent.EXTRA_LANGUAGE, "it-IT")
                  putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
                  putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
                }
            cont.invokeOnCancellation {
              finished = true
              recognizer.destroy()
            }
            recognizer.startListening(intent)
          }
        } finally {
          releaseMic()
        }
      }

  // MARK: - Foto

  private fun toJpegBase64(bitmap: Bitmap): String {
    val longest = maxOf(bitmap.width, bitmap.height)
    val scaled =
        if (longest > MAX_SIDE) {
          val ratio = MAX_SIDE.toFloat() / longest
          Bitmap.createScaledBitmap(
              bitmap,
              (bitmap.width * ratio).toInt(),
              (bitmap.height * ratio).toInt(),
              true,
          )
        } else {
          bitmap
        }
    val out = ByteArrayOutputStream()
    scaled.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, out)
    return Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
  }

  // MARK: - Server sul PC

  private suspend fun askServer(
      question: String,
      imageB64: String?,
      brain: String,
      server: String,
      token: String,
  ): String =
      withContext(Dispatchers.IO) {
        val body =
            JSONObject()
                .put("testo", question)
                .put("cervello", brain)
                .apply { if (imageB64 != null) put("immagine", imageB64) }
                .toString()
                .toByteArray(Charsets.UTF_8)
        val conn = URL("http://$server/chiedi").openConnection() as HttpURLConnection
        try {
          conn.requestMethod = "POST"
          conn.connectTimeout = 8_000
          conn.readTimeout = TIMEOUT_MS
          conn.doOutput = true
          conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
          conn.setRequestProperty("Authorization", "Bearer $token")
          conn.outputStream.use { it.write(body) }
          val code = conn.responseCode
          val text =
              (if (code in 200..299) conn.inputStream else conn.errorStream)
                  ?.bufferedReader(Charsets.UTF_8)
                  ?.use { it.readText() } ?: ""
          val json = runCatching { JSONObject(text) }.getOrNull()
          when {
            code == 401 -> throw IllegalStateException("Password sbagliata.")
            code !in 200..299 ->
                throw IllegalStateException(json?.optString("errore") ?: "Errore del PC ($code).")
            else -> json?.optString("risposta").orEmpty().ifBlank { "Non ho una risposta." }
          }
        } finally {
          conn.disconnect()
        }
      }

  // MARK: - Voce

  private suspend fun speak(text: String) {
    if (!ttsReady || text.isBlank()) return
    suspendCancellableCoroutine { cont ->
      val id = UUID.randomUUID().toString()
      tts.setOnUtteranceProgressListener(
          object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) {}

            override fun onDone(utteranceId: String?) {
              if (utteranceId == id && cont.isActive) cont.resume(Unit)
            }

            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String?) {
              if (utteranceId == id && cont.isActive) cont.resume(Unit)
            }

            override fun onStop(utteranceId: String?, interrupted: Boolean) {
              if (utteranceId == id && cont.isActive) cont.resume(Unit)
            }
          },
      )
      cont.invokeOnCancellation { tts.stop() }
      tts.speak(text, TextToSpeech.QUEUE_FLUSH, null, id)
    }
  }

  fun stopSpeaking() {
    if (ttsReady) tts.stop()
  }

  fun shutdown() {
    releaseMic()
    tts.stop()
    tts.shutdown()
  }
}
