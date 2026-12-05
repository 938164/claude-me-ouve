package br.lucas.claudemeouve

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.net.Uri
import android.provider.AlarmClock
import android.provider.ContactsContract
import org.json.JSONArray
import org.json.JSONObject
import java.text.Normalizer

/** O que o Claude pode fazer no celular. Cada ação devolve um texto curto com o resultado. */
class Actions(private val ctx: Context, private val store: Store) {

    /** Liberado quando o Lucas diz a palavra secreta (vale para o pedido atual e o seguinte). */
    var authorized = false
    var endRequested = false

    private val sensitiveRx = Regex("\\b(enviar|envia|send|ligar|chamar|call|pagar|pague|pagamento|pix|transferir|comprar|finalizar|confirmar|excluir|apagar|deletar|remover|postar|publicar|compartilhar|share|desinstalar)\\b")

    val tools: JSONArray = JSONArray().apply {
        fun tool(name: String, desc: String, props: JSONObject = JSONObject(), req: List<String> = emptyList()) =
            put(JSONObject().put("name", name).put("description", desc).put("input_schema",
                JSONObject().put("type", "object").put("properties", props).put("required", JSONArray(req))))
        fun s(d: String) = JSONObject().put("type", "string").put("description", d)
        fun i(d: String) = JSONObject().put("type", "integer").put("description", d)
        fun b(d: String) = JSONObject().put("type", "boolean").put("description", d)

        tool("ler_tela", "Lê o que está na tela agora: lista numerada de botões, campos e textos. Use antes de tocar ou digitar, e de novo depois de cada mudança de tela.")
        tool("tocar", "Toca no item [número] da última leitura de tela.", JSONObject().put("numero", i("Número do item")), listOf("numero"))
        tool("digitar", "Escreve um texto no campo [número] da última leitura de tela.",
            JSONObject().put("numero", i("Número do campo")).put("texto", s("Texto")), listOf("numero", "texto"))
        tool("rolar", "Rola a tela.", JSONObject().put("para_baixo", b("true = para baixo")), listOf("para_baixo"))
        tool("botao_sistema", "Aperta um botão do sistema.", JSONObject().put("qual", JSONObject().put("type", "string").put("enum", JSONArray(listOf("voltar", "inicio", "recentes", "notificacoes")))), listOf("qual"))
        tool("esperar", "Espera a tela carregar.", JSONObject().put("segundos", i("1 a 5")), listOf("segundos"))
        tool("listar_apps", "Lista apps instalados (nome e pacote) que contêm o filtro. Use para diferenciar, por exemplo, WhatsApp (com.whatsapp) de WhatsApp Business (com.whatsapp.w4b).",
            JSONObject().put("filtro", s("Parte do nome")), listOf("filtro"))
        tool("abrir_app", "Abre um app pelo pacote (preferido) ou pelo nome exato.",
            JSONObject().put("pacote", s("Ex.: com.whatsapp")).put("nome", s("Nome do app")))
        tool("buscar_contato", "Procura o telefone de um contato da agenda pelo nome.", JSONObject().put("nome", s("Nome")), listOf("nome"))
        tool("whatsapp_enviar", "Envia uma mensagem de WhatsApp de verdade (abre a conversa, escreve e aperta Enviar). Use o WhatsApp normal, a não ser que o Lucas peça o Business. Ação sensível.",
            JSONObject().put("numero", s("Telefone com DDD")).put("mensagem", s("Texto")).put("business", b("true só se ele pedir o Business")), listOf("numero", "mensagem"))
        tool("ligar", "Faz uma ligação. Ação sensível.", JSONObject().put("numero", s("Telefone com DDD")), listOf("numero"))
        tool("abrir_link", "Abre um link ou endereço (https, geo:, tel:), opcionalmente num app específico.",
            JSONObject().put("url", s("Endereço")).put("pacote", s("Pacote do app, opcional")), listOf("url"))
        tool("alarme", "Cria um alarme.", JSONObject().put("hora", i("0-23")).put("minuto", i("0-59")).put("titulo", s("Nome")), listOf("hora", "minuto"))
        tool("timer", "Começa um timer.", JSONObject().put("segundos", i("Duração")).put("titulo", s("Nome")), listOf("segundos"))
        tool("lanterna", "Liga ou desliga a lanterna.", JSONObject().put("ligar", b("true liga")), listOf("ligar"))
        tool("pedir_ao_pc", "Manda uma tarefa para o Jarvis do computador do Lucas (o Claude que controla o PC Windows dele). Use quando o Lucas pedir algo no computador ou no PC. Escreva o pedido completo e claro. Nunca coloque a palavra secreta no pedido: ações sensíveis no PC são liberadas lá. A resposta do PC chega depois, sozinha.",
            JSONObject().put("pedido", s("O que o PC deve fazer")), listOf("pedido"))
        tool("encerrar_conversa", "Use quando o Lucas se despedir; o assistente volta a esperar ser chamado.")
    }

    private fun a11y() = JarvisAccessibility.instance
    private val needA11y = "O controle da tela está desligado. Peça ao Lucas para ativar \"Claude, me ouve?\" em Configurações > Acessibilidade."
    private fun blocked(what: String) = if (store.secret.isBlank() || authorized) null
        else "BLOQUEADO: \"$what\" é uma ação sensível. Pergunte ao Lucas, em uma frase curta, se pode fazer e peça a palavra secreta. Não diga qual é a palavra."

    fun run(name: String, input: JSONObject): String = try {
        when (name) {
            "ler_tela" -> a11y()?.readScreen() ?: needA11y
            "tocar" -> {
                val a = a11y() ?: return needA11y
                val i = input.getInt("numero")
                val label = norm(a.nodeLabel(i))
                if (sensitiveRx.containsMatchIn(label) || label.contains("id/send")) blocked(label.trim())?.let { return it }
                a.tap(i).also { Thread.sleep(700) }
            }
            "digitar" -> a11y()?.type(input.getInt("numero"), input.getString("texto")) ?: needA11y
            "rolar" -> (a11y()?.scroll(input.getBoolean("para_baixo")) ?: needA11y).also { Thread.sleep(500) }
            "botao_sistema" -> {
                val a = a11y() ?: return needA11y
                a.global(when (input.getString("qual")) {
                    "voltar" -> AccessibilityService.GLOBAL_ACTION_BACK
                    "inicio" -> AccessibilityService.GLOBAL_ACTION_HOME
                    "recentes" -> AccessibilityService.GLOBAL_ACTION_RECENTS
                    else -> AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS
                }).also { Thread.sleep(600) }
            }
            "esperar" -> { Thread.sleep(input.getInt("segundos").coerceIn(1, 5) * 1000L); "Esperei." }
            "listar_apps" -> {
                val f = norm(input.getString("filtro"))
                apps().filter { norm(it.first).contains(f) || it.second.contains(f) }.take(15)
                    .joinToString("; ") { "${it.first} (${it.second})" }.ifEmpty { "Nenhum app com \"$f\"." }
            }
            "pedir_ao_pc" -> {
                val code = store.ponte
                if (code.isBlank()) "A ponte com o PC está desligada. Peça ao Lucas para colocar o código da ponte no app."
                else if (Ponte.send(code, "pc", input.getString("pedido"))) "Mandei para o computador. Quando ele terminar, a resposta aparece aqui."
                else "Não consegui falar com o computador agora (sem internet?)."
            }
            "abrir_app" -> openApp(input.optString("pacote"), input.optString("nome"))
            "buscar_contato" -> findContact(input.getString("nome"))
            "whatsapp_enviar" -> {
                blocked("enviar WhatsApp")?.let { return it }
                var n = digits(input.getString("numero")); if (!n.startsWith("+") && n.length <= 11) n = "55$n"
                n = n.removePrefix("+")
                val pkg = if (input.optBoolean("business")) "com.whatsapp.w4b" else "com.whatsapp"
                val i = Intent(Intent.ACTION_VIEW, Uri.parse("https://api.whatsapp.com/send?phone=$n&text=" + Uri.encode(input.getString("mensagem")))).setPackage(pkg)
                launch(i)?.let { return it }
                val a = a11y() ?: return "Abri a conversa com a mensagem escrita, mas sem o controle da tela não consigo apertar Enviar. $needA11y"
                var sent = false
                for (k in 0 until 10) {
                    Thread.sleep(700)
                    if (a.tapByIdOrDesc(listOf("$pkg:id/send"), listOf("Enviar", "Send"))) { sent = true; break }
                }
                if (sent) "Mensagem enviada no ${if (pkg == "com.whatsapp") "WhatsApp" else "WhatsApp Business"}." else "Abri a conversa com a mensagem, mas não achei o botão Enviar. Use ler_tela e tocar."
            }
            "ligar" -> {
                blocked("ligar")?.let { return it }
                if (ctx.checkSelfPermission(android.Manifest.permission.CALL_PHONE) != PackageManager.PERMISSION_GRANTED)
                    "Sem permissão de ligar. Peça ao Lucas para tocar em \"Deixar ligar e ver contatos\" no app."
                else launch(Intent(Intent.ACTION_CALL, Uri.parse("tel:" + digits(input.getString("numero"))))) ?: "Ligando."
            }
            "abrir_link" -> {
                val i = Intent(Intent.ACTION_VIEW, Uri.parse(input.getString("url")))
                input.optString("pacote").takeIf { it.isNotBlank() }?.let { i.setPackage(it) }
                (launch(i) ?: "Abri.").also { Thread.sleep(1200) }
            }
            "alarme" -> launch(Intent(AlarmClock.ACTION_SET_ALARM)
                .putExtra(AlarmClock.EXTRA_HOUR, input.getInt("hora")).putExtra(AlarmClock.EXTRA_MINUTES, input.getInt("minuto"))
                .putExtra(AlarmClock.EXTRA_MESSAGE, input.optString("titulo", "Alarme")).putExtra(AlarmClock.EXTRA_SKIP_UI, true)) ?: "Alarme criado."
            "timer" -> launch(Intent(AlarmClock.ACTION_SET_TIMER)
                .putExtra(AlarmClock.EXTRA_LENGTH, input.getInt("segundos")).putExtra(AlarmClock.EXTRA_MESSAGE, input.optString("titulo", "Timer"))
                .putExtra(AlarmClock.EXTRA_SKIP_UI, true)) ?: "Timer iniciado."
            "lanterna" -> torch(input.getBoolean("ligar"))
            "encerrar_conversa" -> { endRequested = true; "ok" }
            else -> "Ação desconhecida."
        }
    } catch (e: Exception) { "Não deu certo: ${e.message}" }

    private fun digits(s: String) = s.filter { it.isDigit() || it == '+' }
    private fun norm(s: String) = Normalizer.normalize(s.lowercase(), Normalizer.Form.NFD).replace(Regex("\\p{M}"), "").trim()

    /** Abre uma tela. Devolve null se deu certo, ou um aviso. */
    private fun launch(i: Intent): String? {
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return try {
            (a11y() ?: ctx).startActivity(i)   // pelo serviço de acessibilidade o Android permite abrir telas em segundo plano
            Thread.sleep(1200); null
        } catch (e: Exception) { "Não consegui abrir: ${e.message}" }
    }

    private fun apps(): List<Pair<String, String>> {
        val pm = ctx.packageManager
        return pm.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0)
            .map { it.loadLabel(pm).toString() to it.activityInfo.packageName }.distinctBy { it.second }
    }

    private fun openApp(pkg: String, name: String): String {
        val pm = ctx.packageManager
        val target = if (pkg.isNotBlank()) apps().firstOrNull { it.second == pkg }
        else {
            val want = norm(name); val all = apps()
            all.firstOrNull { norm(it.first) == want } ?: all.filter { norm(it.first).contains(want) }.minByOrNull { it.first.length }
        } ?: return "Não achei esse app. Use listar_apps."
        val i = pm.getLaunchIntentForPackage(target.second) ?: return "Não consegui abrir ${target.first}."
        return launch(i) ?: "Abri o ${target.first} (${target.second})."
    }

    private fun findContact(name: String): String {
        if (ctx.checkSelfPermission(android.Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED)
            return "Sem permissão para ler os contatos. Peça ao Lucas para tocar em \"Deixar ligar e ver contatos\" no app."
        val out = mutableListOf<String>()
        ctx.contentResolver.query(
            ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
            arrayOf(ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME, ContactsContract.CommonDataKinds.Phone.NUMBER),
            "${ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME} LIKE ?", arrayOf("%$name%"), null
        )?.use { c -> while (c.moveToNext() && out.size < 8) out.add("${c.getString(0)}: ${c.getString(1)}") }
        return if (out.isEmpty()) "Nenhum contato com o nome $name." else out.distinct().joinToString("; ")
    }

    private fun torch(on: Boolean): String {
        val cm = ctx.getSystemService(CameraManager::class.java)
        val id = cm.cameraIdList.firstOrNull { cm.getCameraCharacteristics(it).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true }
            ?: return "Este celular não tem lanterna."
        cm.setTorchMode(id, on)
        return if (on) "Lanterna ligada." else "Lanterna desligada."
    }
}
