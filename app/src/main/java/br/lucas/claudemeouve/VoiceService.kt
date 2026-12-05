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
import org.vosk.Model
import java.io.File
import java.text.Normalizer
import java.util.Locale

/**
 * Roda em primeiro plano (notificação fixa).
 * Ciclo: espera "me ouve" -> cumprimenta -> ouve -> Claude age e responde -> fala -> ouve de novo.
 * Enquanto fala ou trabalha, continua ouvindo: se o Lucas falar, para na hora e escuta.
 */
class VoiceService : Service() {
    companion object {
        const val ACTION_STOP = "stop"
        const val ACTION_HUSH = "hush"
        const val ACTION_TEXT = "texto"
        private const val CH = "voz"
        private const val NOTIF = 1
    }

    private enum class St { WAKE, LISTEN, THINK, SPEAK, OFF }

    private val main = Handler(Looper.getMainLooper())
    private lateinit var store: Store
    private lateinit var actions: Actions
    private var model: Model? = null
    private var wakeMic: MicLoop? = null
    private var bargeMic: MicLoop? = null
    private var recognizer: SpeechRecognizer? = null
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var wakeLock: PowerManager.WakeLock? = null
    private val beep by lazy { ToneGenerator(AudioManager.STREAM_MUSIC, 70) }
    private var history = mutableListOf<Pair<String, String>>()
    private var st = St.OFF
    private var gen = 0                       // muda a cada interrupção; descarta respostas antigas
    private var misses = 0
    private var authLeft = 0
    private var loading = false
    private val spoken = mutableSetOf<String>() // palavras que o próprio app está falando (para ignorar o eco)

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        Bus.interrupt = { main.post { if (st == St.SPEAK || st == St.THINK) { Bus.log("✋ (botão)"); interrupt() } } }
        store = Store(this)
        actions = Actions(this, store)
        history = store.history()
        getSystemService(NotificationManager::class.java)
            .createNotificationChannel(NotificationChannel(CH, "Assistente de voz", NotificationManager.IMPORTANCE_LOW))
        tts = TextToSpeech(this) { s ->
            if (s == TextToSpeech.SUCCESS) { tts?.language = Locale("pt", "BR"); tts?.setSpeechRate(1.1f); ttsReady = true }
        }
        startPonte()
    }

    /** Respostas do Jarvis do PC: aparecem na tela e, se o app estiver só esperando, são faladas. */
    @Volatile private var ponteOn = true
    private fun startPonte() = Thread {
        while (ponteOn) {
            val code = store.ponte
            if (code.isNotBlank()) try {
                val since = store.ponteDesde.ifBlank { (System.currentTimeMillis() / 1000).toString() }
                val (last, msgs) = Ponte.poll(code, "cel", since)
                store.ponteDesde = last
                for (m in msgs) main.post {
                    Bus.log("💻 PC: $m")
                    if (st == St.WAKE && ttsReady) tts?.speak("O computador disse: $m", TextToSpeech.QUEUE_ADD, null, "pc" + System.nanoTime())
                }
            } catch (_: Exception) {}
            Thread.sleep(15000)
        }
    }.start()

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) { stopSelf(); return START_NOT_STICKY }
        if (intent?.action == ACTION_HUSH) { Bus.interrupt?.invoke(); return START_STICKY }
        if (intent?.action == ACTION_TEXT) {
            val t = intent.getStringExtra("texto").orEmpty().trim()
            if (t.isNotEmpty()) main.post {
                if (st == St.SPEAK || st == St.THINK) { gen++; ClaudeClient.cancel = true; tts?.stop() }
                stopAllMics(); recognizer?.cancel()
                Bus.log("⌨ $t")
                handle(t)
            }
            return START_STICKY
        }
        val type = if (Build.VERSION.SDK_INT >= 30) ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE else 0
        ServiceCompat.startForeground(this, NOTIF, notification("Ligando…"), type)
        if (wakeLock == null) wakeLock = (getSystemService(POWER_SERVICE) as PowerManager)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "claudemeouve:escuta").apply { acquire() }
        Bus.running = true
        if (model == null) loadModel() else if (st == St.OFF) startWake()
        return START_STICKY
    }

    // ---------- modelo offline ----------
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
        to.mkdirs(); for (f in list) copyAssets("$path/$f", File(to, f))
    }

    // ---------- palavra de ativação ----------
    private val wakeRx = Regex("\\b(me|mi|ma) (ouve|ouvi|houve|ouvem|escuta)\\b")

    private fun startWake() {
        stopAllMics()
        st = St.WAKE; misses = 0
        val m = model ?: return
        var fired = false
        wakeMic = MicLoop(m, false) { text, _ ->
            if (!fired && wakeRx.containsMatchIn(norm(text))) { fired = true; main.post { onWake() } }
        }.also { it.start() }
        status("Esperando: \"Claude, me ouve?\"")
    }

    private fun onWake() {
        if (st != St.WAKE) return
        stopAllMics()
        Bus.log("🔔 Chamado")
        speak("Tô te ouvindo, Lucas.") { listen() }
    }

    // ---------- interrupção (barge-in) ----------
    /**
     * Interrupção: para quando ouvir "Claude", uma palavra de parada, qualquer palavra nova
     * que não seja eco da própria fala, ou a voz dele bem mais alta que o eco do alto-falante.
     */
    private fun startBarge() {
        val m = model ?: return
        if (bargeMic != null) return
        val myGen = gen
        var baseline = -1.0
        var loud = 0
        var samples = 0
        val fire = { why: String -> main.post { if (gen == myGen && (st == St.SPEAK || st == St.THINK)) { Bus.log("✋ ($why)"); interrupt() } } }
        bargeMic = MicLoop(m, true, onLevel = { rms ->
            samples++
            if (samples <= 12) {                       // 1,2 s aprendendo o nível do eco/ambiente
                baseline = if (baseline < 0) rms else maxOf(baseline * 0.85 + rms * 0.15, baseline * 0.95)
                return@MicLoop
            }
            val limit = maxOf(baseline * (if (st == St.SPEAK) 2.4 else 3.0), 900.0)
            if (rms > limit) loud++ else { loud = 0; baseline = baseline * 0.95 + rms * 0.05 }
            if (loud >= 4) { loud = 0; fire("voz") }          // ~0,4 s de voz acima do eco
        }) { text, _ ->
            val words = norm(text).split(" ").filter { it.length >= 3 }
            val fresh = words.filter { it !in spoken }      // ignora o eco da própria fala
            val called = fresh.any { it.startsWith("claud") || it.startsWith("clod") || it.startsWith("clau") }
            val stopWord = fresh.any { it in setOf("para", "pare", "espera", "chega", "calma", "cancela", "perai") }
            if (called || stopWord || fresh.size >= 2) fire(text)
        }.also { it.start() }
    }

    private fun interrupt() {
        if (st != St.SPEAK && st != St.THINK) return
        gen++
        ClaudeClient.cancel = true
        tts?.stop()
        Bus.log("✋ Interrompido")
        listen()
    }

    private fun stopAllMics() {
        wakeMic?.stop(); wakeMic = null
        bargeMic?.stop(); bargeMic = null
    }

    // ---------- ouvir o pedido (Google, melhor para frases completas) ----------
    private fun listen() {
        stopAllMics()
        recognizer?.destroy()
        st = St.LISTEN
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            Bus.log("⚠ Reconhecimento de voz indisponível. Instale/atualize o app Google."); startWake(); return
        }
        status("Ouvindo…")
        try { beep.startTone(ToneGenerator.TONE_PROP_BEEP, 100) } catch (_: Exception) {}
        val r = SpeechRecognizer.createSpeechRecognizer(this)
        recognizer = r
        val myGen = gen
        r.setRecognitionListener(object : RecognitionListener {
            override fun onResults(results: Bundle?) {
                if (gen != myGen || st != St.LISTEN) return
                val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty().trim()
                if (text.isEmpty()) retryOrSleep() else { misses = 0; handle(text) }
            }
            override fun onError(error: Int) {
                if (gen != myGen || st != St.LISTEN) return
                if (error == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS) { Bus.log("⚠ Sem permissão de microfone."); stopSelf(); return }
                retryOrSleep()
            }
            override fun onPartialResults(partial: Bundle?) {
                partial?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.let { if (it.isNotBlank()) Bus.setStatus("Ouvindo: $it") }
            }
            override fun onReadyForSpeech(params: Bundle?) {}
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(rmsdB: Float) {}
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() {}
            override fun onEvent(eventType: Int, params: Bundle?) {}
        })
        r.startListening(Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "pt-BR")
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            // espera mais antes de achar que ele terminou de falar
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 2200L)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 2200L)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS, 3000L)
        })
    }

    private fun retryOrSleep() {
        misses++
        if (misses < 3) main.postDelayed({ if (st == St.LISTEN) listen() }, 250)
        else { recognizer?.destroy(); recognizer = null; Bus.log("💤 Voltei a esperar você me chamar"); startWake() }
    }

    private fun norm(s: String) = Normalizer.normalize(s.lowercase(), Normalizer.Form.NFD)
        .replace(Regex("\\p{M}"), "").replace(Regex("[^a-z0-9 ]"), " ").replace(Regex("\\s+"), " ").trim()
    private val bye = Regex("\\b(tchau|ate mais|ate logo|e so isso|era so isso|pode descansar|valeu claude|obrigado claude)\\b")

    // ---------- pedido -> Claude ----------
    private fun handle(raw: String) {
        recognizer?.destroy(); recognizer = null
        var text = raw
        val secret = store.secret
        if (secret.isNotBlank() && norm(raw).contains(norm(secret))) {
            authLeft = 2; actions.authorized = true
            text = Regex(Regex.escape(secret), RegexOption.IGNORE_CASE).replace(raw, "").trim() + " (o Lucas disse a palavra secreta certa: ações sensíveis liberadas)"
            Bus.log("🔓 Palavra secreta confirmada")
        }
        Bus.log("🗣 ${if (text === raw) raw else "(com palavra secreta) " + text.substringBefore(" (o Lucas")}")
        if (bye.containsMatchIn(norm(raw)) && raw.split(" ").size <= 6) {
            speak("Beleza. É só chamar.") { startWake() }; return
        }
        history.add("user" to text); store.saveHistory(history)
        st = St.THINK; status("Fazendo…")
        spoken.clear()
        val myGen = ++gen
        startBarge()
        val key = store.anthropicKey; val mdl = store.model
        actions.endRequested = false
        Thread {
            val reply = try {
                ClaudeClient.ask(key, mdl, history, actions, store.secret.isNotBlank()) { interim ->
                    main.post { if (gen == myGen) sayInterim(interim) }
                }
            } catch (e: Exception) { e.message ?: "Deu um erro aqui." }
            main.post {
                if (gen != myGen) return@post        // foi interrompido
                if (--authLeft <= 0) { authLeft = 0; actions.authorized = false }
                val r = reply.ifBlank { "Feito." }
                history.add("assistant" to r); store.saveHistory(history)
                Bus.log("🤖 $r")
                speak(r) { if (actions.endRequested) startWake() else listen() }
            }
        }.start()
    }

    // ---------- falar ----------
    private fun addSpoken(t: String) { spoken.addAll(norm(t).split(" ")) }

    private fun sayInterim(t: String) {
        if (!ttsReady) return
        addSpoken(t); Bus.log("🤖 $t")
        tts?.speak(t, TextToSpeech.QUEUE_ADD, null, "i" + System.nanoTime())
    }

    private fun speak(text: String, then: () -> Unit) {
        val t = tts
        if (t == null || !ttsReady) { main.postDelayed({ if (ttsReady) speak(text, then) else then() }, 800); return }
        st = St.SPEAK; status("Falando… (fale para interromper)")
        addSpoken(text)
        startBarge()
        val myGen = gen
        val id = "f" + System.nanoTime()
        t.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) {}
            override fun onDone(utteranceId: String?) {
                if (utteranceId == id) main.post { if (gen == myGen && st == St.SPEAK) { bargeMic?.stop(); bargeMic = null; spoken.clear(); then() } }
            }
            @Deprecated("") override fun onError(utteranceId: String?) {
                if (utteranceId == id) main.post { if (gen == myGen && st == St.SPEAK) { bargeMic?.stop(); bargeMic = null; then() } }
            }
        })
        t.speak(text, TextToSpeech.QUEUE_ADD, null, id)
    }

    private fun status(s: String) {
        Bus.busy = st == St.SPEAK || st == St.THINK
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
            .addAction(0, "Parar e ouvir", PendingIntent.getService(this, 2, Intent(this, VoiceService::class.java).setAction(ACTION_HUSH), PendingIntent.FLAG_IMMUTABLE))
            .addAction(0, "Desligar", stop)
            .build()
    }

    override fun onDestroy() {
        st = St.OFF; gen++
        ponteOn = false
        Bus.interrupt = null
        ClaudeClient.cancel = true
        Bus.running = false
        stopAllMics()
        model?.close(); model = null
        recognizer?.destroy(); recognizer = null
        tts?.shutdown(); tts = null
        try { beep.release() } catch (_: Exception) {}
        wakeLock?.let { if (it.isHeld) it.release() }; wakeLock = null
        Bus.setStatus("Desligado")
        super.onDestroy()
    }
}
