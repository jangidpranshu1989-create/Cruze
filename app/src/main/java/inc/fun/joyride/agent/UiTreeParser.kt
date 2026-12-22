package inc.`fun`.joyride.agent

import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import inc.`fun`.joyride.skydive.SkydiveEditor

/**
 * Turns the accessibility tree into a compact, numbered node list that a text-only
 * model can act on, e.g.
 *
 *     [1] Button "Send" at (940, 2100) {tap}
 *     [2] Input "Message" at (480, 2100) {tap,edit,focused}
 *
 * Coordinates are real screen pixels (the node's center), so a reply with a
 * node_id maps to an exact tap target.
 */
object UiTreeParser {
    const val MAX_NODES = 150
    private const val MAX_DEPTH = 40
    private const val MAX_LABEL = 80

    /** Mutable walk state for one window. */
    class Walk(val screen: Rect) {
        val nodes = mutableListOf<UiElement>()
        val map = mutableMapOf<Int, AccessibilityNodeInfo>()
        val full get() = nodes.size >= MAX_NODES
    }

    /** Collects visible clickable, editable, scrollable, checkable and text-bearing nodes. */
    fun walk(root: AccessibilityNodeInfo, walk: Walk) = visit(root, walk, 0, absorbed = false)

    private fun visit(node: AccessibilityNodeInfo, w: Walk, depth: Int, absorbed: Boolean) {
        if (w.full || depth > MAX_DEPTH || !node.isVisibleToUser) return
        val bounds = Rect().also(node::getBoundsInScreen)
        if (!bounds.intersect(w.screen) || bounds.width() < 2 || bounds.height() < 2) return
        val password = node.isPassword || SkydiveEditor.sensitive(node.inputType)
        val own = label(node)
        val tappable = node.isClickable || node.isLongClickable
        val interactive = tappable || node.isEditable || node.isScrollable || node.isCheckable
        // A clickable row without its own label is named after its children; those
        // plain text children are then folded into it instead of listed separately.
        val text = if (own.isEmpty() && tappable && !node.isScrollable) childText(node) else own
        val absorbChildren = tappable && !node.isScrollable && own.isEmpty() && text.isNotEmpty()
        val listed = interactive || (own.isNotEmpty() && !absorbed)
        if (listed) {
            val id = w.nodes.size + 1
            w.nodes.add(UiElement(id, role(node), if (password) "(password field)" else text,
                bounds.left, bounds.top, bounds.right, bounds.bottom,
                clickable = tappable, editable = node.isEditable && !password,
                scrollable = node.isScrollable, checked = if (node.isCheckable) node.isChecked else null,
                selected = node.isSelected, focused = node.isFocused, enabled = node.isEnabled))
            w.map[id] = node
        }
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            visit(child, w, depth + 1, absorbed || absorbChildren)
        }
    }

    private fun label(node: AccessibilityNodeInfo): String = listOfNotNull(
        node.text?.toString(), node.contentDescription?.toString(),
        node.hintText?.toString().takeIf { node.text.isNullOrEmpty() }, node.stateDescription?.toString())
        .map { it.trim() }.filter { it.isNotEmpty() }.distinct().joinToString(" · ")

    private fun childText(node: AccessibilityNodeInfo, depth: Int = 0, out: StringBuilder = StringBuilder()): String {
        if (depth > 4 || out.length > MAX_LABEL) return out.toString()
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            if (!child.isVisibleToUser || child.isClickable) continue
            val t = label(child)
            if (t.isNotEmpty()) { if (out.isNotEmpty()) out.append(" · "); out.append(t) }
            childText(child, depth + 1, out)
        }
        return out.toString().take(MAX_LABEL)
    }

    /** Short, model-friendly class name. */
    fun role(node: AccessibilityNodeInfo): String = role(node.className?.toString(), node.isEditable)

    fun role(className: String?, editable: Boolean): String {
        val simple = className?.substringAfterLast('.')?.ifBlank { null } ?: return if (editable) "Input" else "View"
        return when {
            editable || simple.contains("EditText") -> "Input"
            simple.contains("Switch") -> "Switch"
            simple.contains("CheckBox") -> "CheckBox"
            simple.contains("RadioButton") -> "Radio"
            simple.contains("ImageButton") || simple.contains("Button") -> "Button"
            simple.contains("ImageView") -> "Image"
            simple.contains("TextView") -> "Text"
            simple.contains("RecyclerView") || simple.contains("ListView") || simple.contains("ScrollView") -> "List"
            simple.contains("WebView") -> "WebView"
            else -> simple
        }
    }

    /** `[id] Role "text" at (x, y) {flags}` lines, one per node. */
    fun format(nodes: List<UiElement>): String =
        if (nodes.isEmpty()) "(no readable nodes)" else nodes.joinToString("\n") { line(it) }

    fun line(e: UiElement): String {
        val flags = buildList {
            if (e.clickable) add("tap")
            if (e.editable) add("edit")
            if (e.scrollable) add("scroll")
            if (e.checked == true) add("on")
            if (e.checked == false) add("off")
            if (e.selected) add("selected")
            if (e.focused) add("focused")
            if (!e.enabled) add("disabled")
        }
        val label = e.text.replace('\n', ' ').replace('"', '\'').take(MAX_LABEL)
        return "[${e.id}] ${e.role}" + (if (label.isNotBlank()) " \"$label\"" else "") +
            " at (${e.cx}, ${e.cy})" + (if (flags.isNotEmpty()) " {" + flags.joinToString(",") + "}" else "")
    }

    /** Nodes worth acting on. When there are none the screen is a WebView, game or image and needs vision. */
    fun actionable(nodes: List<UiElement>) = nodes.count { it.clickable || it.editable || it.scrollable }

    /** Cheap fingerprint of what's on screen, used to tell the model when an action changed nothing. */
    fun signature(nodes: List<UiElement>): Int = nodes.fold(17) { h, e -> 31 * h + (e.role + e.text + e.cx / 8 + "," + e.cy / 8).hashCode() }
}
