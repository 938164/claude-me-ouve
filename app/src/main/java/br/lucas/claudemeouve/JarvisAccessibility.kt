package br.lucas.claudemeouve

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.graphics.Rect
import android.os.Bundle
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

/** Os "olhos e dedos" do assistente: lê a tela e toca, digita e rola. */
class JarvisAccessibility : AccessibilityService() {
    companion object {
        @Volatile var instance: JarvisAccessibility? = null
        val ready get() = instance != null
    }

    private var nodes = listOf<AccessibilityNodeInfo>()

    override fun onServiceConnected() { instance = this; Bus.log("✅ Controle da tela ativado") }
    override fun onUnbind(intent: android.content.Intent?): Boolean { instance = null; return super.onUnbind(intent) }
    override fun onDestroy() { instance = null; super.onDestroy() }
    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}

    /** Volume para baixo enquanto ele fala ou trabalha = parar e ouvir. */
    override fun onKeyEvent(event: android.view.KeyEvent): Boolean {
        if (event.keyCode == android.view.KeyEvent.KEYCODE_VOLUME_DOWN && Bus.busy) {
            if (event.action == android.view.KeyEvent.ACTION_DOWN) Bus.interrupt?.invoke()
            return true
        }
        return false
    }
    override fun onInterrupt() {}

    /** Lista numerada do que está na tela. */
    fun readScreen(): String {
        val root = rootInActiveWindow ?: return "Não consegui ler a tela agora (tente de novo em 1 segundo)."
        val out = StringBuilder("App aberto: ${root.packageName}\n")
        val list = mutableListOf<AccessibilityNodeInfo>()
        fun walk(n: AccessibilityNodeInfo?, depth: Int) {
            if (n == null || depth > 40 || list.size >= 150) return
            if (!n.isVisibleToUser) return
            val txt = (n.text?.toString() ?: "").replace("\n", " ").take(90)
            val desc = (n.contentDescription?.toString() ?: "").replace("\n", " ").take(90)
            val hint = if (android.os.Build.VERSION.SDK_INT >= 26) (n.hintText?.toString() ?: "").take(60) else ""
            val useful = txt.isNotBlank() || desc.isNotBlank() || n.isClickable || n.isEditable || n.isScrollable
            if (useful && (txt.isNotBlank() || desc.isNotBlank() || hint.isNotBlank() || n.isEditable || n.isScrollable)) {
                val idx = list.size; list.add(n)
                val kind = when {
                    n.isEditable -> "campo"
                    n.isClickable -> "botão"
                    n.isScrollable -> "lista rolável"
                    else -> "texto"
                }
                val id = n.viewIdResourceName?.substringAfter(":id/")?.let { " #$it" } ?: ""
                out.append("[$idx] $kind")
                if (txt.isNotBlank()) out.append(" \"$txt\"")
                if (desc.isNotBlank() && desc != txt) out.append(" (desc: $desc)")
                if (hint.isNotBlank() && txt.isBlank()) out.append(" (dica: $hint)")
                out.append(id).append('\n')
            }
            for (i in 0 until n.childCount) walk(n.getChild(i), depth + 1)
        }
        walk(root, 0)
        nodes = list
        if (list.isEmpty()) out.append("(tela sem elementos legíveis)")
        return out.toString()
    }

    fun nodeLabel(i: Int): String {
        val n = nodes.getOrNull(i) ?: return ""
        return "${n.text ?: ""} ${n.contentDescription ?: ""} ${n.viewIdResourceName ?: ""}"
    }

    fun tap(i: Int): String {
        val n = nodes.getOrNull(i) ?: return "Número $i não existe. Leia a tela de novo."
        var c: AccessibilityNodeInfo? = n
        while (c != null && !c.isClickable) c = c.parent
        if (c != null && c.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return "Toquei em [$i]."
        val r = Rect(); n.getBoundsInScreen(r)
        return if (gestureTap(r.exactCenterX(), r.exactCenterY())) "Toquei em [$i] (pela posição)." else "Não consegui tocar em [$i]."
    }

    fun type(i: Int, text: String): String {
        val n = nodes.getOrNull(i) ?: return "Número $i não existe. Leia a tela de novo."
        n.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        val args = Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text) }
        return if (n.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) "Digitei em [$i]." else "Esse item não aceita texto."
    }

    fun scroll(down: Boolean): String {
        val root = rootInActiveWindow ?: return "Sem tela."
        fun find(n: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
            if (n == null) return null
            if (n.isScrollable && n.isVisibleToUser) return n
            for (k in 0 until n.childCount) find(n.getChild(k))?.let { return it }
            return null
        }
        val s = find(root)
        val ok = s?.performAction(if (down) AccessibilityNodeInfo.ACTION_SCROLL_FORWARD else AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD) ?: false
        if (ok) return "Rolei."
        val m = resources.displayMetrics
        val x = m.widthPixels / 2f
        val (y1, y2) = if (down) m.heightPixels * 0.75f to m.heightPixels * 0.3f else m.heightPixels * 0.3f to m.heightPixels * 0.75f
        return if (swipe(x, y1, x, y2)) "Rolei (deslizando)." else "Não consegui rolar."
    }

    fun global(action: Int): String = if (performGlobalAction(action)) "Feito." else "Não deu."

    private fun gestureTap(x: Float, y: Float): Boolean {
        val p = Path().apply { moveTo(x, y) }
        return dispatchGesture(GestureDescription.Builder().addStroke(GestureDescription.StrokeDescription(p, 0, 60)).build(), null, null)
    }

    private fun swipe(x1: Float, y1: Float, x2: Float, y2: Float): Boolean {
        val p = Path().apply { moveTo(x1, y1); lineTo(x2, y2) }
        return dispatchGesture(GestureDescription.Builder().addStroke(GestureDescription.StrokeDescription(p, 0, 350)).build(), null, null)
    }

    /** Acha um botão pelo id ou descrição e toca (usado para o Enviar do WhatsApp). */
    fun tapByIdOrDesc(ids: List<String>, descs: List<String>): Boolean {
        val root = rootInActiveWindow ?: return false
        for (id in ids) root.findAccessibilityNodeInfosByViewId(id)?.firstOrNull { it.isVisibleToUser }?.let {
            if (it.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
        }
        for (d in descs) root.findAccessibilityNodeInfosByText(d)?.firstOrNull { it.isVisibleToUser && it.isClickable }?.let {
            if (it.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
        }
        return false
    }
}
