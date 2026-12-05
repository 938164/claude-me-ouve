package br.lucas.claudemeouve

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/** Guarda chaves, ajustes e a memória da conversa no próprio celular. */
class Store(ctx: Context) {
    private val p = ctx.getSharedPreferences("claude_me_ouve", Context.MODE_PRIVATE)

    var anthropicKey: String
        get() = p.getString("anthropic_key", "") ?: ""
        set(v) = p.edit().putString("anthropic_key", v.trim()).apply()
    var model: String
        get() = p.getString("model2", "claude-sonnet-5-5") ?: "claude-sonnet-5-5"
        set(v) = p.edit().putString("model2", v).apply()
    /** Código da ponte celular <-> PC (o mesmo do config.json do PC, campo "ponte"). */
    var ponte: String
        get() = p.getString("ponte", "") ?: ""
        set(v) = p.edit().putString("ponte", v.trim()).apply()
    var ponteDesde: String
        get() = p.getString("ponte_desde", "") ?: ""
        set(v) = p.edit().putString("ponte_desde", v).apply()
    var secret: String
        get() = p.getString("secret", "") ?: ""
        set(v) = p.edit().putString("secret", v.trim()).apply()

    /** Histórico: lista de pares (role, texto), no máximo 40 mensagens. */
    fun history(): MutableList<Pair<String, String>> {
        val out = mutableListOf<Pair<String, String>>()
        val arr = JSONArray(p.getString("history", "[]"))
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            out.add(o.getString("role") to o.getString("text"))
        }
        return out
    }

    fun saveHistory(h: List<Pair<String, String>>) {
        val arr = JSONArray()
        h.takeLast(40).forEach { arr.put(JSONObject().put("role", it.first).put("text", it.second)) }
        p.edit().putString("history", arr.toString()).apply()
    }

    fun clearHistory() = p.edit().remove("history").apply()
}

/** Ponte com o Jarvis do PC: mensagens curtas pelo ntfy.sh, num canal com nome secreto. */
object Ponte {
    fun send(code: String, side: String, text: String): Boolean = try {
        val c = java.net.URL("https://ntfy.sh/$code-$side").openConnection() as java.net.HttpURLConnection
        c.requestMethod = "POST"; c.doOutput = true; c.connectTimeout = 10000; c.readTimeout = 10000
        c.outputStream.use { it.write(text.toByteArray()) }
        val ok = c.responseCode in 200..299; c.disconnect(); ok
    } catch (e: Exception) { false }

    /** Mensagens novas desde [since] (id ou "10m"). Devolve (último id, textos). */
    fun poll(code: String, side: String, since: String): Pair<String, List<String>> {
        val c = java.net.URL("https://ntfy.sh/$code-$side/json?poll=1&since=$since").openConnection() as java.net.HttpURLConnection
        c.connectTimeout = 10000; c.readTimeout = 20000
        var last = since; val out = mutableListOf<String>()
        c.inputStream.bufferedReader().useLines { lines -> lines.forEach { l ->
            val o = JSONObject(l)
            if (o.optString("event") == "message") { last = o.getString("id"); out.add(o.optString("message")) }
        } }
        c.disconnect(); return last to out
    }
}

/** Canal simples entre o serviço de voz e a tela. */
object Bus {
    var listener: ((String) -> Unit)? = null
    var status: String = "Desligado"
        private set
    var running = false
    @Volatile var busy = false
    var interrupt: (() -> Unit)? = null
    private val lines = ArrayDeque<String>()

    fun log(line: String) {
        lines.addLast(line); while (lines.size > 60) lines.removeFirst()
        listener?.invoke(line)
    }
    fun setStatus(s: String) { status = s; listener?.invoke("") }
    fun all(): List<String> = lines.toList()
}
