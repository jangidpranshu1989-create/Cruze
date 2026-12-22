package inc.`fun`.joyride.agent

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.app.KeyguardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.util.Log
import android.view.Display
import android.view.KeyEvent
import android.view.WindowManager
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction
import android.view.accessibility.AccessibilityWindowInfo
import android.view.inputmethod.EditorInfo
import inc.`fun`.joyride.skydive.SkydiveEditor
import inc.`fun`.joyride.skydive.SkydiveWindows
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import java.io.ByteArrayOutputStream
import java.util.Locale
import kotlin.coroutines.resume
import kotlin.math.roundToInt

/** Reads the screen and performs actions through the Joyride accessibility service. */
class DeviceControl(private val ax: SkydiveWindows, private val hideOverlay: suspend (Boolean) -> Unit) {
    private val main = Handler(Looper.getMainLooper())
    private val screen: Rect = ax.getSystemService(WindowManager::class.java)!!.maximumWindowMetrics.bounds
    /** Screenshot coordinates are this fraction of real pixels. */
    private val scale = (TARGET_WIDTH.toFloat() / screen.width()).coerceAtMost(1f)
    private var nodes: Map<Int, AccessibilityNodeInfo> = emptyMap()
    var lastObservation: Observation? = null
        private set

    class Blocked(message: String) : Exception(message)

    private fun toScreen(v: Int) = (v / scale).roundToInt()
    private fun toShot(v: Int) = (v * scale).roundToInt()

    fun checkAllowed() {
        if (ax.getSystemService(KeyguardManager::class.java)!!.isKeyguardLocked) throw Blocked("The phone is locked. Unlock it and try again.")
    }

    suspend fun observe(withScreenshot: Boolean): Observation {
        checkAllowed()
        val windows = ax.windows.filter { it.displayId == Display.DEFAULT_DISPLAY }
        val focused = windows.firstOrNull { it.isActive && it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
            ?: windows.firstOrNull { it.isFocused }
        val root = focused?.root
        val pkg = root?.packageName?.toString() ?: ax.rootInActiveWindow?.packageName?.toString() ?: "unknown"
        if (pkg in blockedPackages) throw Blocked("Joyride doesn't operate permission or install screens. Please finish this step yourself.")
        val keyboard = windows.any { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD }
        val elements = mutableListOf<UiElement>()
        val map = mutableMapOf<Int, AccessibilityNodeInfo>()
        // Top-most windows first so dialogs and the keyboard are described before what they cover.
        for (window in windows.sortedByDescending { it.layer }) {
            if (window.type == AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY) continue
            if (window.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD) continue
            val r = window.root ?: continue
            if (r.packageName?.toString() == ax.packageName) continue
            collect(r, elements, map, 0)
            if (elements.size >= MAX_ELEMENTS) break
        }
        nodes = map
        val label = runCatching {
            val pm = ax.packageManager
            pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
        }.getOrDefault(pkg)
        val image = if (withScreenshot) screenshot(elements) else null
        return Observation(pkg, label, toShot(screen.width()), toShot(screen.height()), elements, image, keyboard)
            .also { lastObservation = it }
    }

    private fun collect(node: AccessibilityNodeInfo, out: MutableList<UiElement>, map: MutableMap<Int, AccessibilityNodeInfo>, depth: Int) {
        if (out.size >= MAX_ELEMENTS || depth > 40 || !node.isVisibleToUser) return
        val bounds = Rect().also(node::getBoundsInScreen)
        if (!bounds.intersect(screen) || bounds.width() < 2 || bounds.height() < 2) return
        val text = listOfNotNull(node.text?.toString(), node.contentDescription?.toString(), node.hintText?.toString()
            .takeIf { node.text.isNullOrEmpty() }, node.stateDescription?.toString())
            .map { it.trim() }.filter { it.isNotEmpty() }.distinct().joinToString(" · ")
        val password = node.isPassword || SkydiveEditor.sensitive(node.inputType)
        val interesting = node.isClickable || node.isLongClickable || node.isEditable || node.isScrollable ||
            node.isCheckable || text.isNotEmpty()
        if (interesting) {
            val id = out.size + 1
            val role = node.className?.toString()?.substringAfterLast('.')?.ifBlank { "View" } ?: "View"
            out.add(UiElement(id, role, if (password) "(password field)" else text,
                toShot(bounds.left), toShot(bounds.top), toShot(bounds.right), toShot(bounds.bottom),
                clickable = node.isClickable || node.isLongClickable, editable = node.isEditable && !password,
                scrollable = node.isScrollable, checked = if (node.isCheckable) node.isChecked else null,
                selected = node.isSelected, focused = node.isFocused, enabled = node.isEnabled))
            map[id] = node
        }
        for (i in 0 until node.childCount) node.getChild(i)?.let { collect(it, out, map, depth + 1) }
    }

    private suspend fun screenshot(elements: List<UiElement>): String? {
        hideOverlay(true)
        delay(60)
        val bitmap = suspendCancellableCoroutine<Bitmap?> { cont ->
            try {
                ax.takeScreenshot(Display.DEFAULT_DISPLAY, ax.mainExecutor, object : AccessibilityService.TakeScreenshotCallback {
                    override fun onSuccess(result: AccessibilityService.ScreenshotResult) {
                        val buffer = result.hardwareBuffer
                        val wrapped = Bitmap.wrapHardwareBuffer(buffer, result.colorSpace)
                        val copy = wrapped?.copy(Bitmap.Config.ARGB_8888, true)
                        wrapped?.recycle(); buffer.close()
                        if (cont.isActive) cont.resume(copy)
                    }
                    override fun onFailure(errorCode: Int) {
                        // FLAG_SECURE windows and rate limiting land here. The element list still works.
                        Log.i("Joyride", "Screenshot unavailable: $errorCode")
                        if (cont.isActive) cont.resume(null)
                    }
                })
            } catch (e: Exception) {
                Log.w("Joyride", "Screenshot failed", e)
                if (cont.isActive) cont.resume(null)
            }
        }
        hideOverlay(false)
        bitmap ?: return null
        val w = toShot(bitmap.width).coerceAtLeast(1)
        val h = toShot(bitmap.height).coerceAtLeast(1)
        val scaled = Bitmap.createScaledBitmap(bitmap, w, h, true).let { if (it.isMutable) it else it.copy(Bitmap.Config.ARGB_8888, true) }
        if (scaled !== bitmap) bitmap.recycle()
        mark(scaled, elements)
        val out = ByteArrayOutputStream()
        scaled.compress(Bitmap.CompressFormat.JPEG, 70, out)
        scaled.recycle()
        return Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
    }

    /** Set-of-marks: number each actionable element so vision models can answer with an id. */
    private fun mark(bitmap: Bitmap, elements: List<UiElement>) {
        val canvas = Canvas(bitmap)
        val box = Paint().apply { style = Paint.Style.STROKE; strokeWidth = 2f; isAntiAlias = true }
        val tag = Paint().apply { style = Paint.Style.FILL }
        val text = Paint().apply { color = Color.WHITE; textSize = 15f; isAntiAlias = true; isFakeBoldText = true }
        for (e in elements) {
            if (!e.clickable && !e.editable && !e.scrollable) continue
            val color = colors[e.id % colors.size]
            box.color = color; tag.color = color
            canvas.drawRect(e.left.toFloat(), e.top.toFloat(), e.right.toFloat(), e.bottom.toFloat(), box)
            val label = e.id.toString()
            val tw = text.measureText(label) + 6
            canvas.drawRect(e.left.toFloat(), e.top.toFloat(), e.left + tw, e.top + 18f, tag)
            canvas.drawText(label, e.left + 3f, e.top + 15f, text)
        }
    }

    /** Runs one action and returns a short result for the history. */
    suspend fun perform(action: AgentAction): String {
        checkAllowed()
        return when (action) {
            is AgentAction.Tap -> {
                val node = action.element?.let { nodes[it] }
                val ok = gesture(path(action.x, action.y), if (action.long) 650 else 60)
                if (!ok && node != null) {
                    val done = node.performAction(if (action.long) AccessibilityNodeInfo.ACTION_LONG_CLICK else AccessibilityNodeInfo.ACTION_CLICK)
                    if (done) "ok" else "tap failed"
                } else if (ok) "ok" else "tap failed"
            }
            is AgentAction.Type -> type(action)
            is AgentAction.Scroll -> scroll(action)
            is AgentAction.Swipe -> {
                val p = Path().apply { moveTo(toScreen(action.x1).toFloat(), toScreen(action.y1).toFloat())
                    lineTo(toScreen(action.x2).toFloat(), toScreen(action.y2).toFloat()) }
                if (gesture(p, action.durationMs)) "ok" else "swipe failed"
            }
            is AgentAction.Press -> press(action.key)
            is AgentAction.OpenApp -> openApp(action.name)
            is AgentAction.Wait -> { delay((action.seconds * 1000).toLong()); "waited" }
            is AgentAction.Finish -> "finished"
        }
    }

    private fun path(x: Int, y: Int) = Path().apply { moveTo(toScreen(x).toFloat(), toScreen(y).toFloat()) }

    private suspend fun gesture(path: Path, durationMs: Long): Boolean {
        hideOverlay(true)
        val ok = suspendCancellableCoroutine { cont ->
            val g = GestureDescription.Builder().addStroke(GestureDescription.StrokeDescription(path, 0, durationMs)).build()
            val accepted = try {
                ax.dispatchGesture(g, object : AccessibilityService.GestureResultCallback() {
                    override fun onCompleted(d: GestureDescription) { if (cont.isActive) cont.resume(true) }
                    override fun onCancelled(d: GestureDescription) { if (cont.isActive) cont.resume(false) }
                }, main)
            } catch (e: RuntimeException) { false }
            if (!accepted && cont.isActive) cont.resume(false)
        }
        hideOverlay(false)
        return ok
    }

    private suspend fun type(action: AgentAction.Type): String {
        var node = action.element?.let { nodes[it] }
        if (node != null && !node.isFocused) {
            node.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
            node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            delay(250)
        }
        if (node == null || !node.isEditable) node = ax.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        if (node == null) {
            // Some editors only expose an input connection.
            val connection = ax.inputMethod?.currentInputConnection ?: return "no text field is focused; tap the field first"
            connection.commitText(action.text, 1, null)
            if (action.submit) submit(null)
            return "typed via keyboard"
        }
        node.refresh()
        if (node.isPassword || SkydiveEditor.sensitive(node.inputType)) return "refused: password field. Ask the user to type it."
        if (!node.isEditable) return "focused element is not editable"
        val existing = if (node.isShowingHintText) "" else node.text?.toString().orEmpty()
        val value = if (action.clear) action.text else existing + action.text
        val ok = node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, value)
        })
        if (!ok) {
            val connection = ax.inputMethod?.currentInputConnection ?: return "could not type"
            connection.commitText(action.text, 1, null)
        }
        if (action.submit) { delay(150); return "typed; " + submit(node) }
        return "typed"
    }

    private fun submit(node: AccessibilityNodeInfo?): String {
        val target = node ?: ax.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        if (target != null && target.actionList.any { it.id == AccessibilityAction.ACTION_IME_ENTER.id } &&
            target.performAction(AccessibilityAction.ACTION_IME_ENTER.id)) return "submitted"
        val ime = ax.inputMethod
        val connection = ime?.currentInputConnection ?: return "enter unavailable"
        val info = ime.currentInputEditorInfo
        val action = (info?.imeOptions ?: 0) and EditorInfo.IME_MASK_ACTION
        if (action in EditorInfo.IME_ACTION_GO..EditorInfo.IME_ACTION_DONE) {
            connection.performEditorAction(action)
            return "submitted"
        }
        connection.sendKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER))
        connection.sendKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ENTER))
        return "enter pressed"
    }

    private suspend fun scroll(action: AgentAction.Scroll): String {
        val node = action.element?.let { nodes[it] }
            ?: nodes.values.filter { it.isScrollable }.maxByOrNull { Rect().also(it::getBoundsInScreen).let { r -> r.width() * r.height() } }
        if (node != null) {
            val directional = when (action.direction) {
                "down" -> AccessibilityAction.ACTION_SCROLL_DOWN
                "up" -> AccessibilityAction.ACTION_SCROLL_UP
                "left" -> AccessibilityAction.ACTION_SCROLL_LEFT
                else -> AccessibilityAction.ACTION_SCROLL_RIGHT
            }
            if (node.actionList.any { it.id == directional.id } && node.performAction(directional.id)) return "scrolled"
            val fallback = if (action.direction == "down" || action.direction == "right")
                AccessibilityNodeInfo.ACTION_SCROLL_FORWARD else AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
            if (node.performAction(fallback)) return "scrolled"
        }
        val area = node?.let { Rect().also(it::getBoundsInScreen) } ?: screen
        val cx = area.exactCenterX(); val cy = area.exactCenterY()
        val dx = area.width() * .3f; val dy = area.height() * .3f
        val p = Path()
        when (action.direction) {
            "down" -> { p.moveTo(cx, cy + dy); p.lineTo(cx, cy - dy) }
            "up" -> { p.moveTo(cx, cy - dy); p.lineTo(cx, cy + dy) }
            "left" -> { p.moveTo(cx - dx, cy); p.lineTo(cx + dx, cy) }
            else -> { p.moveTo(cx + dx, cy); p.lineTo(cx - dx, cy) }
        }
        return if (gesture(p, 350)) "swiped" else "scroll failed"
    }

    private fun press(key: String): String {
        val global = when (key) {
            "back" -> AccessibilityService.GLOBAL_ACTION_BACK
            "home" -> AccessibilityService.GLOBAL_ACTION_HOME
            "recents" -> AccessibilityService.GLOBAL_ACTION_RECENTS
            "notifications" -> AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS
            "quick_settings" -> AccessibilityService.GLOBAL_ACTION_QUICK_SETTINGS
            "enter" -> return submit(null)
            else -> return "unknown key"
        }
        return if (ax.performGlobalAction(global)) "ok" else "failed"
    }

    fun openApp(name: String): String {
        val pm = ax.packageManager
        val launchers = pm.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), PackageManager.MATCH_ALL)
        val wanted = name.lowercase(Locale.ROOT).trim()
        val scored = launchers.mapNotNull { info ->
            val label = info.loadLabel(pm).toString().lowercase(Locale.ROOT)
            val pkg = info.activityInfo.packageName.lowercase(Locale.ROOT)
            if (info.activityInfo.packageName == ax.packageName) return@mapNotNull null
            val score = when {
                label == wanted || pkg == wanted -> 100
                label.startsWith(wanted) -> 80
                label.contains(wanted) -> 60
                wanted.contains(label) && label.length > 2 -> 50
                pkg.contains(wanted.replace(" ", "")) -> 40
                else -> 0
            }
            if (score > 0) score to info else null
        }
        val best = scored.maxByOrNull { it.first }?.second
            ?: return "no installed app named \"$name\". Installed: " + launchers.take(40).joinToString(", ") { it.loadLabel(pm) }
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            .setClassName(best.activityInfo.packageName, best.activityInfo.name)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
        return try { ax.startActivity(intent); "opened " + best.loadLabel(pm) } catch (e: Exception) { "could not open: " + e.javaClass.simpleName }
    }

    companion object {
        const val TARGET_WIDTH = 720
        const val MAX_ELEMENTS = 150
        val blockedPackages = setOf("com.android.permissioncontroller", "com.google.android.permissioncontroller",
            "com.android.packageinstaller", "com.google.android.packageinstaller")
        private val colors = intArrayOf(0xffe53935.toInt(), 0xff1e88e5.toInt(), 0xff43a047.toInt(), 0xfffb8c00.toInt(),
            0xff8e24aa.toInt(), 0xff00897b.toInt(), 0xff6d4c41.toInt(), 0xffd81b60.toInt())
    }
}
