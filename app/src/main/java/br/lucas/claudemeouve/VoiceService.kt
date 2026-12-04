package br.lucas.claudemeouve

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import java.io.File
import java.text.Normalizer
import java.util.Locale
import org.json.JSONObject
import org.vosk.Model
import org.vosk.Recognizer
import org.vosk.android.SpeechService

/**
 * Fica rodando em primeiro plano (com notificação fixa) ouvindo a palavra de ativação.
 * Ciclo: espera palavra -> cumprimenta -> ouve pedido -> Claude responde -> fala -> ouve de novo.
 */
class VoiceService : Service() {
    companion object {
        const val ACTION_STOP = "stop"
        private const val CH = "voz"
        private const val NOTIF = 1
    }

    private val main = Handler(Looper.getMainLooper())
    private lateinit var store: Store
    private var model: Model? = null
    private var wakeSvc: SpeechService? = null
    private var loading = false
    private var recognizer: SpeechRecognizer? = null
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var wakeLock: PowerManager.WakeLock? = null
    private val beep by lazy { ToneGenerator(AudioManager.STREAM_MUSIC, 70) }
    private var misses = 0
    private var history = mutableListOf<Pair<String, String>>()
    private val wakeName = "Claude, me ouve?"
    private val actions by lazy { Actions(this) }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        store = Store(this)
        history = store.history()
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CH, "Assistente de voz", NotificationManager.IMPORTANCE_LOW))
        tts = TextToSpeech(this) { st ->
            if (st == TextToSpeech.SUCCESS) {
                tts?.language = Locale("pt", "BR")
                ttsReady = true
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) { stopSelf(); return START_NOT_STICKY }
        val type = if (Build.VERSION.SDK_INT >= 30) ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE else 0
        ServiceCompat.startForeground(this, NOTIF, notification("Ligando…"), type)
        if (wakeLock == null) {
            wakeLock = (getSystemService(POWER_SERVICE) as PowerManager)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "claudemeouve:escuta").apply { acquire() }
        }
        Bus.running = true
        if (model == null) loadModel() else startWake()
        return START_STICKY
    }

    /** Copia o modelo de voz em português dos assets (só na primeira vez) e carrega. */
    private fun loadModel() {
        if (loading) return
        loading = true
        status("Preparando o ouvido (só demora na primeira vez)…")
        Thread {
            try {
                val dir = File(filesDir, "model-pt")
                if (!File(dir, ".ok").exists()) { dir.deleteRecursively(); copyAssets("model-pt", dir); File(dir, ".ok").writeText("1") }
                val m = Model(dir.absolutePath)
                main.post { model = m; loading = false; startWake() }
            } catch (e: Exception) {
                main.post { loading = false; Bus.log("⚠ Não consegui carregar o reconhecimento de voz: ${e.message}"); stopSelf() }
            }
        }.start()
    }

    private fun copyAssets(path: String, to: File) {
        val list = assets.list(path) ?: emptyArray()
        if (list.isEmpty()) { to.parentFile?.mkdirs(); assets.open(path).use { i -> to.outputStream().use { i.copyTo(it) } }; return }
        to.mkdirs()
        for (f in list) copyAssets("$path/$f", File(to, f))
    }

    private val wakeRx = Regex("\\b(me|mi|ma) (ouve|ouvi|houve|ouvem|escuta)\\b")

    private fun startWake() {
        misses = 0
        val m = model ?: return
        stopWake()
        try {
            val svc = SpeechService(Recognizer(m, 16000f), 16000f)
            wakeSvc = svc
            svc.startListening(object : org.vosk.android.RecognitionListener {
                private var fired = false
                private fun check(json: String, key: String) {
                    if (fired) return
                    val t = norm(JSONObject(json).optString(key))
                    if (t.isNotBlank() && wakeRx.containsMatchIn(t)) { fired = true; main.post { onWake() } }
                }
                override fun onPartialResult(hypothesis: String) = check(hypothesis, "partial")
                override fun onResult(hypothesis: String) = check(hypothesis, "text")
                override fun onFinalResult(hypothesis: String) {}
                override fun onError(exception: Exception) { Bus.log("⚠ ${exception.message}") }
                override fun onTimeout() {}
            })
        } catch (e: Exception) { Bus.log("⚠ ${e.message}") }
        status("Esperando: \"$wakeName\"")
    }

    private fun stopWake() { try { wakeSvc?.stop(); wakeSvc?.shutdown() } catch (_: Exception) {}; wakeSvc = null }

    private fun onWake() {
        stopWake()
        Bus.log("🔔 Chamado")
        speak("Estou te ouvindo, Lucas. O que você precisa?") { listen() }
    }

    // ---------- ouvir o pedido ----------
    private fun listen() {
        recognizer?.destroy()
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            Bus.log("⚠ Reconhecimento de voz indisponível. Instale/atualize o app Google.")
            startWake(); return
        }
        status("Ouvindo…")
        try { beep.startTone(ToneGenerator.TONE_PROP_BEEP, 120) } catch (_: Exception) {}
        val r = SpeechRecognizer.createSpeechRecognizer(this)
        recognizer = r
        r.setRecognitionListener(object : RecognitionListener {
            override fun onResults(results: Bundle?) {
                val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty().trim()
                if (text.isEmpty()) retryOrSleep() else { misses = 0; handle(text) }
            }
            override fun onError(error: Int) {
                if (error == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS) {
                    Bus.log("⚠ Sem permissão de microfone."); stopSelf(); return
                }
                retryOrSleep()
            }
            override fun onReadyForSpeech(params: Bundle?) {}
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(rmsdB: Float) {}
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() {}
            override fun onPartialResults(partialResults: Bundle?) {}
            override fun onEvent(eventType: Int, params: Bundle?) {}
        })
        val i = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "pt-BR")
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 1500L)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
        }
        r.startListening(i)
    }

    /** Se ele não falar nada duas vezes seguidas, volta a esperar a palavra de ativação. */
    private fun retryOrSleep() {
        misses++
        if (misses < 2) main.postDelayed({ listen() }, 300)
        else { recognizer?.destroy(); recognizer = null; Bus.log("💤 Voltei a esperar você me chamar"); startWake() }
    }

    private fun norm(s: String) = Normalizer.normalize(s.lowercase(), Normalizer.Form.NFD).replace(Regex("\\p{M}"), "")
    private val bye = Regex("\\b(tchau|ate mais|ate logo|e so isso|era so isso|pode descansar|pode parar|obrigado claude|valeu claude)\\b")

    private fun handle(text: String) {
        Bus.log("🗣 $text")
        if (bye.containsMatchIn(norm(text))) {
            speak("Beleza, Lucas. É só me chamar.") { startWake() }
            return
        }
        history.add("user" to text); store.saveHistory(history)
        status("Pensando…")
        val key = store.anthropicKey; val model = store.model
        Thread {
            actions.endRequested = false
            val reply = try { ClaudeClient.ask(key, model, history, actions) } catch (e: Exception) { e.message ?: "Deu um erro aqui." }
            main.post {
                history.add("assistant" to reply); store.saveHistory(history)
                Bus.log("🤖 $reply")
                speak(reply) { if (actions.endRequested) startWake() else listen() }
            }
        }.start()
    }

    // ---------- falar ----------
    private fun speak(text: String, then: () -> Unit) {
        status("Falando…")
        val t = tts
        if (t == null || !ttsReady) { main.postDelayed({ if (ttsReady) speak(text, then) else then() }, 800); return }
        val id = System.nanoTime().toString()
        t.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) {}
            override fun onDone(utteranceId: String?) { if (utteranceId == id) main.post(then) }
            @Deprecated("") override fun onError(utteranceId: String?) { if (utteranceId == id) main.post(then) }
        })
        t.speak(text, TextToSpeech.QUEUE_FLUSH, null, id)
    }

    private fun status(s: String) {
        Bus.setStatus(s)
        getSystemService(NotificationManager::class.java).notify(NOTIF, notification(s))
    }

    private fun notification(text: String): Notification {
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(this, 1, Intent(this, VoiceService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE)
        return NotificationCompat.Builder(this, CH)
            .setSmallIcon(R.drawable.ic_stat)
            .setContentTitle("Claude, me ouve?")
            .setContentText(text)
            .setOngoing(true)
            .setContentIntent(open)
            .addAction(0, "Desligar", stop)
            .build()
    }

    override fun onDestroy() {
        Bus.running = false
        stopWake(); model?.close(); model = null
        recognizer?.destroy(); recognizer = null
        tts?.shutdown(); tts = null
        try { beep.release() } catch (_: Exception) {}
        wakeLock?.let { if (it.isHeld) it.release() }; wakeLock = null
        Bus.setStatus("Desligado")
        super.onDestroy()
    }
}
