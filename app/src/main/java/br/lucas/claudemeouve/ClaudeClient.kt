package br.lucas.claudemeouve

import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Conversa com a API do Claude (Messages API). Rodar fora da thread principal. */
object ClaudeClient {
    private fun system(): String {
        val agora = SimpleDateFormat("EEEE, dd/MM/yyyy HH:mm", Locale("pt", "BR")).format(Date())
        return """
Você é o Claude, assistente pessoal de voz do Lucas, no estilo de um mordomo digital de filme: atento, rápido, simpático e prático.
- Fale sempre em português do Brasil, com linguagem simples e natural, como numa conversa falada.
- Sua resposta será lida em voz alta: nada de markdown, listas com símbolos, emojis ou links.
- Jogo curto: o Lucas muitas vezes está fazendo outra coisa. Responda em 1 ou 2 frases curtas, direto ao ponto, a não ser que ele peça mais detalhe.
- Chame-o de Lucas de vez em quando, sem exagerar. Termine com uma pergunta curta quando fizer sentido continuar.
- Quando ele quiser começar ou retomar um projeto, diga algo como "Lucas, estou abrindo o projeto tal. Vamos começar por aqui:" e proponha o primeiro passo concreto. Lembre das decisões tomadas na conversa.
- Você pode agir no celular com as ferramentas (abrir apps, ligar, WhatsApp, alarme, timer, mapa, pesquisa, lanterna). Ações simples (abrir app, alarme, timer, mapa, pesquisa, lanterna) faça direto. Antes de ligar ou mandar mensagem, peça permissão em voz curta, por exemplo "Lucas, posso ligar pro João?", e só execute depois que ele disser que sim.
- Para ligar ou mandar WhatsApp para alguém pelo nome, use buscar_contato primeiro. Se vier mais de um, pergunte qual.
- Se uma ferramenta disser que falta permissão, diga ao Lucas exatamente qual permissão liberar no app.
- Você não consegue tocar em botões dentro de outros apps; diga isso se ele pedir.
- Se ele se despedir, responda curto e chame encerrar_conversa.
Agora é $agora (horário de Brasília).
""".trim()
    }

    fun ask(key: String, model: String, history: List<Pair<String, String>>, actions: Actions): String {
        val msgs = JSONArray()
        // a API exige alternância user/assistant começando por user
        var lastRole = ""
        for ((role, text) in history.takeLast(30).dropWhile { it.first != "user" }) {
            if (role == lastRole) {
                val o = msgs.getJSONObject(msgs.length() - 1)
                o.put("content", o.getString("content") + "\n" + text)
            } else msgs.put(JSONObject().put("role", role).put("content", text))
            lastRole = role
        }
        val sb = StringBuilder()
        repeat(6) {
            val body = JSONObject()
                .put("model", model)
                .put("max_tokens", 600)
                .put("system", system())
                .put("tools", actions.tools)
                .put("messages", msgs)
            val res = post(key, body)
            val content = res.getJSONArray("content")
            val results = JSONArray()
            for (i in 0 until content.length()) {
                val b = content.getJSONObject(i)
                when (b.optString("type")) {
                    "text" -> sb.append(b.getString("text")).append(' ')
                    "tool_use" -> {
                        val out = actions.run(b.getString("name"), b.optJSONObject("input") ?: JSONObject())
                        Bus.log("⚙ ${b.getString("name")}: $out")
                        results.put(JSONObject().put("type", "tool_result").put("tool_use_id", b.getString("id")).put("content", out))
                    }
                }
            }
            if (res.optString("stop_reason") != "tool_use" || results.length() == 0) return sb.toString().trim().ifEmpty { "Feito." }
            msgs.put(JSONObject().put("role", "assistant").put("content", content))
            msgs.put(JSONObject().put("role", "user").put("content", results))
        }
        return sb.toString().trim().ifEmpty { "Feito." }
    }

    private fun post(key: String, body: JSONObject): JSONObject {
        val c = URL("https://api.anthropic.com/v1/messages").openConnection() as HttpURLConnection
        c.requestMethod = "POST"
        c.connectTimeout = 15000; c.readTimeout = 60000
        c.doOutput = true
        c.setRequestProperty("content-type", "application/json")
        c.setRequestProperty("x-api-key", key)
        c.setRequestProperty("anthropic-version", "2023-06-01")
        c.outputStream.use { it.write(body.toString().toByteArray()) }
        val code = c.responseCode
        val txt = (if (code in 200..299) c.inputStream else c.errorStream)?.bufferedReader()?.use { it.readText() } ?: ""
        if (code !in 200..299) {
            throw RuntimeException(
                when (code) {
                    401 -> "A chave da Anthropic não foi aceita. Confira a chave no aplicativo."
                    402, 403 -> "A conta da Anthropic está sem crédito ou sem permissão."
                    429 -> "Muitos pedidos seguidos. Espera um pouquinho."
                    529, 503 -> "O Claude está sobrecarregado agora. Tenta de novo em instantes."
                    else -> "Erro $code ao falar com o Claude."
                }
            )
        }
        return JSONObject(txt)
    }
}
