package br.lucas.claudemeouve

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import org.json.JSONObject
import org.vosk.Model
import org.vosk.Recognizer

/**
 * Microfone contínuo com reconhecimento offline (Vosk).
 * echoCancel = true usa a fonte de "chamada" com cancelamento de eco, para ouvir o Lucas enquanto o app fala.
 */
class MicLoop(private val model: Model, private val echoCancel: Boolean, private val onText: (String, Boolean) -> Unit) {
    @Volatile private var running = false
    private var thread: Thread? = null

    @SuppressLint("MissingPermission")
    fun start() {
        if (running) return
        running = true
        thread = Thread {
            val rate = 16000
            val min = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            val src = if (echoCancel) MediaRecorder.AudioSource.VOICE_COMMUNICATION else MediaRecorder.AudioSource.VOICE_RECOGNITION
            val rec = try { AudioRecord(src, rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(min, 8192)) }
                      catch (e: Exception) { running = false; return@Thread }
            var aec: AcousticEchoCanceler? = null; var ns: NoiseSuppressor? = null
            if (echoCancel) {
                if (AcousticEchoCanceler.isAvailable()) aec = AcousticEchoCanceler.create(rec.audioSessionId)?.apply { enabled = true }
                if (NoiseSuppressor.isAvailable()) ns = NoiseSuppressor.create(rec.audioSessionId)?.apply { enabled = true }
            }
            val r = Recognizer(model, rate.toFloat())
            val buf = ShortArray(2048)
            try {
                rec.startRecording()
                while (running) {
                    val n = rec.read(buf, 0, buf.size)
                    if (n <= 0) continue
                    if (r.acceptWaveForm(buf, n)) {
                        val t = JSONObject(r.result).optString("text")
                        if (t.isNotBlank()) onText(t, true)
                    } else {
                        val t = JSONObject(r.partialResult).optString("partial")
                        if (t.isNotBlank()) onText(t, false)
                    }
                }
            } catch (_: Exception) {
            } finally {
                try { rec.stop() } catch (_: Exception) {}
                rec.release(); aec?.release(); ns?.release(); r.close()
            }
        }.apply { start() }
    }

    fun stop() {
        running = false
        thread?.join(800)
        thread = null
    }
}
