package br.lucas.claudemeouve

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.net.Uri
import android.provider.AlarmClock
import android.provider.ContactsContract
import android.provider.Settings
import org.json.JSONArray
import org.json.JSONObject
import java.text.Normalizer

/** O que o Claude pode fazer no celular. Cada ação devolve um texto curto com o resultado. */
class Actions(private val ctx: Context) {

    val tools: JSONArray = JSONArray().apply {
        fun tool(name: String, desc: String, props: JSONObject = JSONObject(), req: List<String> = emptyList()) =
            put(JSONObject().put("name", name).put("description", desc).put("input_schema",
                JSONObject().put("type", "object").put("properties", props).put("required", JSONArray(req))))
        fun s(d: String) = JSONObject().put("type", "string").put("description", d)
        fun i(d: String) = JSONObject().put("type", "integer").put("description", d)

        tool("abrir_app", "Abre um aplicativo instalado pelo nome (ex.: WhatsApp, YouTube, Spotify).",
            JSONObject().put("nome", s("Nome do app")), listOf("nome"))
        tool("buscar_contato", "Procura o telefone de um contato da agenda pelo nome.",
            JSONObject().put("nome", s("Nome do contato")), listOf("nome"))
        tool("ligar", "Faz uma ligação. Só use depois que o Lucas confirmou em voz alta.",
            JSONObject().put("numero", s("Telefone com DDD")), listOf("numero"))
        tool("whatsapp", "Abre o WhatsApp com a mensagem pronta para o número; o Lucas toca em enviar. Só use depois que ele confirmou.",
            JSONObject().put("numero", s("Telefone com DDD, ex.: 11999998888")).put("mensagem", s("Texto")), listOf("numero", "mensagem"))
        tool("alarme", "Cria um alarme no relógio do celular.",
            JSONObject().put("hora", i("0-23")).put("minuto", i("0-59")).put("titulo", s("Nome do alarme")), listOf("hora", "minuto"))
        tool("timer", "Começa um timer.", JSONObject().put("segundos", i("Duração em segundos")).put("titulo", s("Nome")), listOf("segundos"))
        tool("mapa", "Abre o mapa buscando um lugar ou endereço, ou a rota até ele.",
            JSONObject().put("lugar", s("Lugar ou endereço")).put("rota", JSONObject().put("type", "boolean")), listOf("lugar"))
        tool("pesquisar", "Abre uma pesquisa no Google.", JSONObject().put("busca", s("O que pesquisar")), listOf("busca"))
        tool("lanterna", "Liga ou desliga a lanterna.", JSONObject().put("ligar", JSONObject().put("type", "boolean")), listOf("ligar"))
        tool("encerrar_conversa", "Use quando o Lucas se despedir; o assistente volta a esperar ser chamado.")
    }

    var endRequested = false

    fun run(name: String, input: JSONObject): String = try {
        when (name) {
            "abrir_app" -> openApp(input.getString("nome"))
            "buscar_contato" -> findContact(input.getString("nome"))
            "ligar" -> {
                if (ctx.checkSelfPermission(android.Manifest.permission.CALL_PHONE) != PackageManager.PERMISSION_GRANTED)
                    "Sem permissão de ligar. Peça ao Lucas para liberar no app."
                else launch(Intent(Intent.ACTION_CALL, Uri.parse("tel:" + digits(input.getString("numero"))))) ?: "Ligando."
            }
            "whatsapp" -> {
                var n = digits(input.getString("numero")); if (n.length <= 11) n = "55$n"
                launch(Intent(Intent.ACTION_VIEW, Uri.parse("https://wa.me/$n?text=" + Uri.encode(input.getString("mensagem")))))
                    ?: "WhatsApp aberto com a mensagem pronta. Falta o Lucas tocar em enviar."
            }
            "alarme" -> launch(Intent(AlarmClock.ACTION_SET_ALARM)
                .putExtra(AlarmClock.EXTRA_HOUR, input.getInt("hora")).putExtra(AlarmClock.EXTRA_MINUTES, input.getInt("minuto"))
                .putExtra(AlarmClock.EXTRA_MESSAGE, input.optString("titulo", "Alarme")).putExtra(AlarmClock.EXTRA_SKIP_UI, true)) ?: "Alarme criado."
            "timer" -> launch(Intent(AlarmClock.ACTION_SET_TIMER)
                .putExtra(AlarmClock.EXTRA_LENGTH, input.getInt("segundos")).putExtra(AlarmClock.EXTRA_MESSAGE, input.optString("titulo", "Timer"))
                .putExtra(AlarmClock.EXTRA_SKIP_UI, true)) ?: "Timer iniciado."
            "mapa" -> {
                val q = Uri.encode(input.getString("lugar"))
                val uri = if (input.optBoolean("rota")) "google.navigation:q=$q" else "geo:0,0?q=$q"
                launch(Intent(Intent.ACTION_VIEW, Uri.parse(uri))) ?: "Mapa aberto."
            }
            "pesquisar" -> launch(Intent(Intent.ACTION_VIEW, Uri.parse("https://www.google.com/search?q=" + Uri.encode(input.getString("busca"))))) ?: "Pesquisa aberta."
            "lanterna" -> torch(input.getBoolean("ligar"))
            "encerrar_conversa" -> { endRequested = true; "ok" }
            else -> "Ação desconhecida."
        }
    } catch (e: Exception) { "Não deu certo: ${e.message}" }

    private fun digits(s: String) = s.filter { it.isDigit() || it == '+' }
    private fun norm(s: String) = Normalizer.normalize(s.lowercase(), Normalizer.Form.NFD).replace(Regex("\\p{M}"), "").trim()

    /** Abre uma tela. Devolve null se deu certo, ou um aviso. */
    private fun launch(i: Intent): String? {
        if (!Settings.canDrawOverlays(ctx))
            return "O Android bloqueou: falta liberar \"Sobrepor a outros apps\" para o Claude, me ouve. Avise o Lucas."
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        ctx.startActivity(i)
        return null
    }

    private fun openApp(name: String): String {
        val pm = ctx.packageManager
        val want = norm(name)
        val apps = pm.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0)
            .map { it.loadLabel(pm).toString() to it.activityInfo.packageName }
        val hit = apps.firstOrNull { norm(it.first) == want } ?: apps.firstOrNull { norm(it.first).contains(want) || want.contains(norm(it.first)) }
            ?: return "Não achei um app chamado $name."
        val i = pm.getLaunchIntentForPackage(hit.second) ?: return "Não consegui abrir ${hit.first}."
        return launch(i) ?: "Abri o ${hit.first}."
    }

    private fun findContact(name: String): String {
        if (ctx.checkSelfPermission(android.Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED)
            return "Sem permissão para ler os contatos. Peça ao Lucas para liberar no app."
        val out = mutableListOf<String>()
        ctx.contentResolver.query(
            ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
            arrayOf(ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME, ContactsContract.CommonDataKinds.Phone.NUMBER),
            "${ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME} LIKE ?", arrayOf("%$name%"), null
        )?.use { c -> while (c.moveToNext() && out.size < 6) out.add("${c.getString(0)}: ${c.getString(1)}") }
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
