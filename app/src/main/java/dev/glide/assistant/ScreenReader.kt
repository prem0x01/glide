package dev.glide.assistant

import android.accessibilityservice.AccessibilityService
import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo

/** One thing on screen the model can refer to by number. */
data class UiItem(
    val id: Int,
    val node: AccessibilityNodeInfo,
    val bounds: Rect,
    val label: String,
    val kind: String,
)

/**
 * Turns the accessibility tree into a short numbered list. Short = fast:
 * every character here is prefill time on the phone's GPU.
 */
class ScreenReader(private val service: AccessibilityService) {

    var items: List<UiItem> = emptyList()
        private set

    fun read(maxItems: Int = 45): String {
        val out = ArrayList<UiItem>()
        val screen = Rect()
        service.resources.displayMetrics.let { screen.set(0, 0, it.widthPixels, it.heightPixels) }

        val roots = service.windows
            .filter { it.type != AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY && it.type != AccessibilityWindowInfo.TYPE_INPUT_METHOD }
            .sortedByDescending { it.isActive }
            .mapNotNull { it.root }
            .ifEmpty { listOfNotNull(service.rootInActiveWindow) }

        val pkg = service.rootInActiveWindow?.packageName?.toString() ?: "?"
        for (root in roots) {
            val rp = root.packageName?.toString()
            if (rp == service.packageName) continue
            // The status bar is noise (phone status is given separately) unless the shade is what's open.
            if (rp == "com.android.systemui" && pkg != "com.android.systemui") continue
            walk(root, out, screen, maxItems, 0)
            if (out.size >= maxItems) break
        }
        items = out

        val sb = StringBuilder()
        sb.append(phoneStatus()).append('\n')
        sb.append("App: ").append(appLabel(pkg)).append('\n')
        for (it in out) {
            sb.append('[').append(it.id).append("] ").append(it.kind)
            if (it.label.isNotEmpty()) sb.append(" \"").append(it.label).append('"')
            sb.append('\n')
        }
        if (out.isEmpty()) sb.append("(nothing readable on screen)\n")
        return sb.toString()
    }

    private fun walk(n: AccessibilityNodeInfo?, out: MutableList<UiItem>, screen: Rect, max: Int, depth: Int) {
        if (n == null || out.size >= max || depth > 40) return
        if (!n.isVisibleToUser) return

        val r = Rect()
        n.getBoundsInScreen(r)
        val onScreen = r.width() > 2 && r.height() > 2 && Rect.intersects(r, screen)

        val text = clean(n.text) .ifEmpty { clean(n.contentDescription) }
            .ifEmpty { clean(n.hintText) }
        val kind = when {
            n.isEditable -> "input"
            n.isCheckable -> if (n.checked == AccessibilityNodeInfo.CHECKED_STATE_TRUE) "switch(on)" else "switch(off)"
            n.isClickable || n.isLongClickable -> "button"
            n.isScrollable -> "list"
            text.isNotEmpty() -> "text"
            else -> ""
        }

        // Clickable containers with no own label take the text of their children.
        // Text boxes show their hint and what's already in them, so the model knows when it has typed.
        val label = when {
            n.isEditable -> {
                val hint = clean(n.hintText).ifEmpty { clean(n.contentDescription) }
                val value = if (n.isShowingHintText) "" else clean(n.text)
                when {
                    value.isNotEmpty() && hint.isNotEmpty() && value != hint -> "$hint, contains: $value"
                    value.isNotEmpty() -> "contains: $value"
                    else -> hint.ifEmpty { "empty" }
                }
            }
            text.isEmpty() && n.isClickable -> childText(n)
            else -> text
        }

        val worth = onScreen && kind.isNotEmpty() && (label.isNotEmpty() || n.isEditable || n.isScrollable)
        val dupOfParent = kind == "text" && out.isNotEmpty() && out.last().label.contains(label) &&
            Rect(out.last().bounds).contains(r)
        if (worth && !dupOfParent) {
            out.add(UiItem(out.size + 1, n, r, label, kind))
        }
        for (i in 0 until n.childCount) walk(n.getChild(i), out, screen, max, depth + 1)
    }

    private fun childText(n: AccessibilityNodeInfo, depth: Int = 0): String {
        if (depth > 3) return ""
        for (i in 0 until n.childCount) {
            val c = n.getChild(i) ?: continue
            val t = clean(c.text).ifEmpty { clean(c.contentDescription) }
            if (t.isNotEmpty()) return t
            val deeper = childText(c, depth + 1)
            if (deeper.isNotEmpty()) return deeper
        }
        return ""
    }

    private fun clean(s: CharSequence?): String {
        if (s == null) return ""
        val t = s.toString().replace('\n', ' ').replace('"', '\'').trim()
        return if (t.length > 50) t.take(48) + "…" else t
    }

    private fun phoneStatus(): String {
        val bm = service.getSystemService(android.content.Context.BATTERY_SERVICE) as android.os.BatteryManager
        val pct = bm.getIntProperty(android.os.BatteryManager.BATTERY_PROPERTY_CAPACITY)
        val time = java.text.SimpleDateFormat("EEE d MMM, HH:mm", java.util.Locale.getDefault()).format(java.util.Date())
        return "Phone: battery $pct%${if (bm.isCharging) " charging" else ""}, $time"
    }

    private fun appLabel(pkg: String): String = try {
        val pm = service.packageManager
        pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
    } catch (_: Exception) { pkg }
}
