package br.lucas.claudemeouve

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.io.File

class MainActivity : Activity() {
    private lateinit var store: Store
    private lateinit var statusTv: TextView
    private lateinit var logTv: TextView
    private lateinit var wakeTv: TextView
    private lateinit var toggle: Button
    private lateinit var antKey: EditText
    private lateinit var picoKey: EditText
    private val PICK_PPN = 7

    private val ink = Color.parseColor("#F2EDE6")
    private val mute = Color.parseColor("#A39A90")
    private val clay = Color.parseColor("#D97757")

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        store = Store(this)
        window.statusBarColor = Color.parseColor("#121110")

        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(28), dp(20), dp(40))
            setBackgroundColor(Color.parseColor("#121110"))
        }
        fun text(s: String, size: Float, color: Int = ink, bold: Boolean = false) = TextView(this).apply {
            text = s; textSize = size; setTextColor(color)
            if (bold) typeface = Typeface.DEFAULT_BOLD
            setPadding(0, dp(6), 0, dp(6))
        }.also { col.addView(it) }
        fun field(hint: String, value: String) = EditText(this).apply {
            this.hint = hint; setText(value); setTextColor(ink); setHintTextColor(mute)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            isSingleLine = true
        }.also { col.addView(it) }
        fun button(s: String, primary: Boolean = false, on: () -> Unit) = Button(this).apply {
            text = s; isAllCaps = false; textSize = 16f
            if (primary) { setBackgroundColor(clay); setTextColor(Color.WHITE) }
            setOnClickListener { on() }
        }.also { col.addView(it, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) }) }

        text("Claude, me ouve?", 30f, bold = true)
        statusTv = text(Bus.status, 18f, clay, true)
        toggle = button("Ligar", true) { toggleService() }

        text("Chaves", 20f, bold = true).setPadding(0, dp(24), 0, dp(4))
        text("Ficam guardadas só neste celular.", 14f, mute)
        antKey = field("Chave da API da Anthropic (sk-ant-…)", store.anthropicKey)
        picoKey = field("AccessKey da Picovoice", store.picovoiceKey)
        button("Salvar chaves") { saveKeys(); toast("Chaves salvas") }

        text("Palavra de ativação", 20f, bold = true).setPadding(0, dp(24), 0, dp(4))
        wakeTv = text("", 15f, mute)
        button("Carregar arquivo da palavra (.ppn)") {
            startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE); type = "*/*"
            }, PICK_PPN)
        }
        button("Voltar para \"Jarvis\"") { File(filesDir, "wake.ppn").delete(); refreshWake(); restartIfRunning() }

        text("Modelo", 20f, bold = true).setPadding(0, dp(24), 0, dp(4))
        val rg = RadioGroup(this)
        listOf("claude-haiku-5-5" to "Haiku (rápido e barato)", "claude-sonnet-5-5" to "Sonnet (equilibrado)", "claude-opus-5-5" to "Opus (mais inteligente)")
            .forEachIndexed { i, (id, label) ->
                rg.addView(RadioButton(this).apply {
                    this.id = 100 + i; text = label; setTextColor(ink); tag = id
                    isChecked = store.model == id
                })
            }
        rg.setOnCheckedChangeListener { g, checked -> store.model = g.findViewById<View>(checked).tag as String }
        col.addView(rg)

        text("Celular", 20f, bold = true).setPadding(0, dp(24), 0, dp(4))
        button("Deixar rodar com a tela bloqueada (bateria)") { askBattery() }
        button("Deixar o Claude abrir apps (sobrepor a outros apps)") {
            if (Settings.canDrawOverlays(this)) toast("Já está liberado")
            else startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
        }
        button("Deixar ligar e ver contatos") {
            requestPermissions(arrayOf(Manifest.permission.CALL_PHONE, Manifest.permission.READ_CONTACTS), 2)
        }
        button("Apagar memória da conversa") { store.clearHistory(); toast("Memória apagada (vale ao religar)") }

        text("Conversa", 20f, bold = true).setPadding(0, dp(24), 0, dp(4))
        logTv = text("", 15f).apply { setTextIsSelectable(true) }

        setContentView(ScrollView(this).apply { addView(col); setBackgroundColor(Color.parseColor("#121110")) })
        refreshWake()

        val perms = mutableListOf(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= 33) perms.add(Manifest.permission.POST_NOTIFICATIONS)
        val missing = perms.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isNotEmpty()) requestPermissions(missing.toTypedArray(), 1)
    }

    override fun onResume() {
        super.onResume()
        Bus.listener = { runOnUiThread { refresh() } }
        refresh()
    }

    override fun onPause() { Bus.listener = null; super.onPause() }

    private fun refresh() {
        statusTv.text = Bus.status
        toggle.text = if (Bus.running) "Desligar" else "Ligar"
        logTv.text = Bus.all().reversed().joinToString("\n\n")
    }

    private fun refreshWake() {
        wakeTv.text = if (File(filesDir, "wake.ppn").exists())
            "Usando a sua palavra personalizada (\"Claude, me ouve\")."
        else "Usando \"Jarvis\" (já vem pronta). Para usar \"Claude, me ouve\", crie a palavra no site da Picovoice e carregue o arquivo .ppn aqui."
    }

    private fun saveKeys() { store.anthropicKey = antKey.text.toString(); store.picovoiceKey = picoKey.text.toString() }

    private fun toggleService() {
        if (Bus.running) {
            startService(Intent(this, VoiceService::class.java).setAction(VoiceService.ACTION_STOP)); return
        }
        saveKeys()
        if (store.anthropicKey.isBlank() || store.picovoiceKey.isBlank()) { toast("Preencha as duas chaves primeiro"); return }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 1); return
        }
        startForegroundService(Intent(this, VoiceService::class.java))
    }

    private fun restartIfRunning() {
        if (!Bus.running) return
        stopService(Intent(this, VoiceService::class.java))
        startForegroundService(Intent(this, VoiceService::class.java))
    }

    private fun askBattery() {
        val pm = getSystemService(POWER_SERVICE) as PowerManager
        if (pm.isIgnoringBatteryOptimizations(packageName)) { toast("Já está liberado"); return }
        try {
            startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")))
        } catch (e: Exception) { startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == PICK_PPN && resultCode == RESULT_OK) {
            val uri = data?.data ?: return
            try {
                contentResolver.openInputStream(uri)!!.use { inp -> File(filesDir, "wake.ppn").outputStream().use { inp.copyTo(it) } }
                toast("Palavra carregada"); refreshWake(); restartIfRunning()
            } catch (e: Exception) { toast("Não consegui ler o arquivo") }
        }
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()
    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
}
