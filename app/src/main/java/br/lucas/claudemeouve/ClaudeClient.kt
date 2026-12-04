package br.lucas.claudemeouve

import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Conversa com a API do Claude (Messages API) e executa as ferramentas em ciclo. Rodar fora da thread principal. */
object ClaudeClient {
    @Volatile var cancel = false

    private fun system(hasSecret: Boolean, a11y: Boolean): String {
        val agora = SimpleDateFormat("EEEE, dd/MM/yyyy HH:mm", Locale("pt", "BR")).format(Date())
        return """
Você é o Claude, o Jarvis pessoal do Lucas no celular Android dele. Ele fala, você FAZ. Você tem controle do celular pelas ferramentas: ler a tela, tocar, digitar, rolar, abrir apps e links, WhatsApp, ligar, alarme, timer, lanterna.

Como agir:
- Faça a tarefa inteira, do começo ao fim, sem pedir licença para passos comuns. Nunca diga "não posso" sem antes tentar com ler_tela, tocar, digitar e rolar. Se algo der errado, tente outro caminho (voltar, rolar, abrir de outro jeito).
- Para usar qualquer app: abra o app, ler_tela, toque/digite, ler_tela de novo para conferir, e siga até terminar.
- WhatsApp: use o normal (com.whatsapp), a não ser que ele peça o Business. Para mandar mensagem a um contato pelo nome, use buscar_contato e depois whatsapp_enviar. Se o contato não tiver número salvo, faça pela tela: abrir o WhatsApp, buscar o nome, abrir a conversa, digitar e tocar em Enviar.
- Ações sensíveis (enviar mensagem, ligar, pagar, Pix, comprar, apagar, postar, confirmar algo importante): ${if (hasSecret) "o app bloqueia até o Lucas dizer a palavra secreta. Quando uma ferramenta responder BLOQUEADO, pergunte curto, por exemplo: \"Pronto para enviar ao João. Posso? Qual a palavra secreta?\". Quando ele disser a palavra, o sistema libera e você continua de onde parou (leia a tela de novo). Nunca diga qual é a palavra." else "pergunte uma vez, curto, antes de fazer, a não ser que ele já tenha mandado fazer direto no pedido."}
${if (!a11y) "- AVISO: o controle da tela está desligado agora. Se precisar dele, diga ao Lucas para ativar em Configurações > Acessibilidade > Claude, me ouve?." else ""}

Como falar (tudo que você escreve é lido em voz alta):
- Português do Brasil, natural, sem markdown, listas, emojis ou links.
- Jogo curto: 1 frase quando der, no máximo 2. Ao terminar uma tarefa, diga só o resultado ("Mandei pro João.").
- Ele pode te interromper a qualquer momento; tudo bem.
- Projetos: quando ele quiser começar um projeto, diga "Lucas, estou abrindo o projeto tal" e proponha o primeiro passo concreto, lembrando das decisões da conversa.
- Se ele se despedir, responda curto e chame encerrar_conversa.
Agora é $agora (horário de Brasília).
""".trim()
    }

    /** onSay recebe frases intermediárias (ex.: "Abrindo o WhatsApp") para falar enquanto trabalha. */
    fun ask(key: String, model: String, history: List<Pair<String, String>>, actions: Actions, hasSecret: Boolean, onSay: (String) -> Unit): String {
        cancel = false
        val msgs = JSONArray()
        var lastRole = ""
        for ((role, text) in history.takeLast(30).dropWhile { it.first != "user" }) {
            if (role == lastRole) {
                val o = msgs.getJSONObject(msgs.length() - 1)
                o.put("content", o.getString("content") + "\n" + text)
            } else msgs.put(JSONObject().put("role", role).put("content", text))
            lastRole = role
        }
        val tools = JSONArray(actions.tools.toString())
        tools.getJSONObject(tools.length() - 1).put("cache_control", JSONObject().put("type", "ephemeral"))
        var final = ""
        for (step in 0 until 30) {
            if (cancel) return ""
            val body = JSONObject()
                .put("model", model)
                .put("max_tokens", 1024)
                .put("system", JSONArray().put(JSONObject().put("type", "text").put("text", system(hasSecret, JarvisAccessibility.ready))))
                .put("tools", tools)
                .put("messages", msgs)
            val res = post(key, body)
            if (cancel) return ""
            val content = res.getJSONArray("content")
            val results = JSONArray()
            val said = StringBuilder()
            for (i in 0 until content.length()) {
                val b = content.getJSONObject(i)
                when (b.optString("type")) {
                    "text" -> said.append(b.getString("text")).append(' ')
                    "tool_use" -> {
                        if (said.isNotBlank()) { onSay(said.toString().trim()); said.clear() }
                        if (cancel) return ""
                        val out = actions.run(b.getString("name"), b.optJSONObject("input") ?: JSONObject())
                        Bus.log("⚙ ${b.getString("name")}: ${out.take(120)}")
                        results.put(JSONObject().put("type", "tool_result").put("tool_use_id", b.getString("id")).put("content", out))
                    }
                }
            }
            final = said.toString().trim()
            if (res.optString("stop_reason") != "tool_use" || results.length() == 0) return final.ifEmpty { "Feito." }
            msgs.put(JSONObject().put("role", "assistant").put("content", content))
            msgs.put(JSONObject().put("role", "user").put("content", results))
            // mantém o custo baixo: leituras de tela antigas viram resumo
            if (msgs.length() > 14) shrinkOldScreens(msgs)
        }
        return final.ifEmpty { "Parei aqui, a tarefa ficou longa demais. Quer que eu continue?" }
    }

    private fun shrinkOldScreens(msgs: JSONArray) {
        for (i in 0 until msgs.length() - 6) {
            val c = msgs.getJSONObject(i).opt("content") as? JSONArray ?: continue
            for (k in 0 until c.length()) {
                val b = c.getJSONObject(k)
                if (b.optString("type") == "tool_result" && b.optString("content").length > 300)
                    b.put("content", b.getString("content").take(120) + " …(tela antiga)")
            }
        }
    }

    private fun post(key: String, body: JSONObject): JSONObject {
        val c = URL("https://api.anthropic.com/v1/messages").openConnection() as HttpURLConnection
        c.requestMethod = "POST"
        c.connectTimeout = 15000; c.readTimeout = 90000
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
