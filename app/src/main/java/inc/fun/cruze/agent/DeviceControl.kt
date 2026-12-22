package inc.`fun`.cruze.agent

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
import inc.`fun`.cruze.skydive.SkydiveEditor
import inc.`fun`.cruze.skydive.SkydiveWindows
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.suspendCancellableCoroutine
import java.io.ByteArrayOutputStream
import java.util.Locale
import kotlin.coroutines.resume
import kotlin.math.roundToInt

/** Reads the screen and performs actions through the Cruze accessibility service. */
class DeviceControl(private val ax: SkydiveWindows, private val hideOverlay: suspend (Boolean) -> Unit,
                    private val pointer: (suspend (Float, Float, Boolean, Long) -> Unit)? = null) {
    private val main = Handler(Looper.getMainLooper())
    private val screen: Rect = ax.getSystemService(WindowManager::class.java)!!.maximumWindowMetrics.bounds
    /** The screenshot is this fraction of real pixels. Node and action coordinates are always real pixels. */
    private val shotScale = (SHOT_WIDTH.toFloat() / screen.width()).coerceAtMost(1f)
    private var nodes: Map<Int, AccessibilityNodeInfo> = emptyMap()
    var lastObservation: Observation? = null
        private set

    class Blocked(message: String) : Exception(message)

    private fun toScreen(v: Int) = v
    private fun toShot(v: Int) = (v * shotScale).roundToInt()

    fun checkAllowed() {
        if (ax.getSystemService(KeyguardManager::class.java)!!.isKeyguardLocked) throw Blocked("The phone is locked. Unlock it and try again.")
    }

    enum class Vision { NEVER, AUTO, ALWAYS }

    /** Gemini Live wants JPEG frames; the fast loop sends smaller WebP. */
    suspend fun observe(withScreenshot: Vision, jpeg: Boolean = false): Observation {
        checkAllowed()
        val windows = ax.windows.filter { it.displayId == Display.DEFAULT_DISPLAY }
        val focused = windows.firstOrNull { it.isActive && it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
            ?: windows.firstOrNull { it.isFocused }
        val root = focused?.root
        val pkg = root?.packageName?.toString() ?: ax.rootInActiveWindow?.packageName?.toString() ?: "unknown"
        if (pkg in blockedPackages) throw Blocked("Cruze doesn't operate permission or install screens. Please finish this step yourself.")
        val keyboard = windows.any { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD }
        val walk = UiTreeParser.Walk(screen)
        // Top-most windows first so dialogs and the keyboard are described before what they cover.
        for (window in windows.sortedByDescending { it.layer }) {
            if (window.type == AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY) continue
            if (window.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD) continue
            val r = window.root ?: continue
            if (r.packageName?.toString() == ax.packageName) continue
            UiTreeParser.walk(r, walk)
            if (walk.full) break
        }
        val elements = walk.nodes
        nodes = walk.map
        val label = runCatching {
            val pm = ax.packageManager
            pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
        }.getOrDefault(pkg)
        val vision = when (withScreenshot) {
            Vision.NEVER -> false
            Vision.ALWAYS -> true
            // Text-first: only pay for an image when the tree can't describe the screen.
            Vision.AUTO -> UiTreeParser.actionable(elements) == 0
        }
        val image = if (vision) screenshot(elements, jpeg) else null
        return Observation(pkg, label, screen.width(), screen.height(), elements, image, keyboard,
            imageMime = if (jpeg) "image/jpeg" else "image/webp",
            imageWidth = if (image != null) toShot(screen.width()) else 0, imageHeight = if (image != null) toShot(screen.height()) else 0)
            .also { lastObservation = it }
    }

    private suspend fun screenshot(elements: List<UiElement>, jpeg: Boolean): String? {
        hideOverlay(true)
        val streamed = recorded()
        val bitmap = streamed ?: accessibilityShot()
        hideOverlay(false)
        bitmap ?: return null
        val w = toShot(screen.width()).coerceAtLeast(1)
        val h = toShot(screen.height()).coerceAtLeast(1)
        // Always draw marks on a private copy: the recording keeps its own cached frame.
        val sized = Bitmap.createScaledBitmap(bitmap, w, h, true)
        val scaled = if (sized !== bitmap && sized.isMutable) sized else sized.copy(Bitmap.Config.ARGB_8888, true)
        if (sized !== scaled && sized !== bitmap) sized.recycle()
        if (streamed == null) bitmap.recycle()
        mark(scaled, elements)
        val out = ByteArrayOutputStream()
        // 512 px WebP at quality 50 is usually 15-30 KB: uploads in well under 100 ms.
        if (jpeg) scaled.compress(Bitmap.CompressFormat.JPEG, SHOT_QUALITY, out)
        else scaled.compress(Bitmap.CompressFormat.WEBP_LOSSY, WEBP_QUALITY, out)
        scaled.recycle()
        return Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
    }

    /** A frame from the screen recording, after one frame for Cruze's cursor to disappear. */
    private suspend fun recorded(): Bitmap? {
        val stream = ScreenStream.current?.takeIf { it.alive } ?: return null
        delay(FRAME_MS)
        return withContext(Dispatchers.Default) { stream.frame() }
    }

    private suspend fun accessibilityShot(): Bitmap? {
        delay(60)
        return suspendCancellableCoroutine<Bitmap?> { cont ->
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
                        Log.i("Cruze", "Screenshot unavailable: $errorCode")
                        if (cont.isActive) cont.resume(null)
                    }
                })
            } catch (e: Exception) {
                Log.w("Cruze", "Screenshot failed", e)
                if (cont.isActive) cont.resume(null)
            }
        }
    }

    /** Set-of-marks: number each actionable element so vision models can answer with an id. */
    private fun mark(bitmap: Bitmap, elements: List<UiElement>) {
        val canvas = Canvas(bitmap)
        canvas.scale(shotScale, shotScale)
        val box = Paint().apply { style = Paint.Style.STROKE; strokeWidth = 2f / shotScale; isAntiAlias = true }
        val tag = Paint().apply { style = Paint.Style.FILL }
        val text = Paint().apply { color = Color.WHITE; textSize = 15f / shotScale; isAntiAlias = true; isFakeBoldText = true }
        for (e in elements) {
            if (!e.clickable && !e.editable && !e.scrollable) continue
            val color = colors[e.id % colors.size]
            box.color = color; tag.color = color
            canvas.drawRect(e.left.toFloat(), e.top.toFloat(), e.right.toFloat(), e.bottom.toFloat(), box)
            val label = e.id.toString()
            val u = 1f / shotScale
            val tw = text.measureText(label) + 6 * u
            canvas.drawRect(e.left.toFloat(), e.top.toFloat(), e.left + tw, e.top + 18f * u, tag)
            canvas.drawText(label, e.left + 3f * u, e.top + 15f * u, text)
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
        // Joy's overlay never takes touches, so it stays visible and flies to the spot first.
        val joy = pointer
        if (joy != null) {
            val start = FloatArray(2)
            val measure = android.graphics.PathMeasure(path, false)
            if (measure.length <= 0f || !measure.getPosTan(0f, start, null)) {
                val b = android.graphics.RectF().also { path.computeBounds(it, true) }
                start[0] = b.left; start[1] = b.top
            }
            joy(start[0], start[1], true, POINTER_TRAVEL_MS)
            delay(POINTER_TRAVEL_MS + 60)
        } else hideOverlay(true)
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
        if (joy == null) hideOverlay(false)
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
        private const val POINTER_TRAVEL_MS = 140L
        private const val FRAME_MS = 34L
        private const val WEBP_QUALITY = 50
        /** Max screenshot width and JPEG quality: small enough for fast uploads, sharp enough to read. */
        const val SHOT_WIDTH = 512
        const val SHOT_QUALITY = 60
        val blockedPackages = setOf("com.android.permissioncontroller", "com.google.android.permissioncontroller",
            "com.android.packageinstaller", "com.google.android.packageinstaller")
        private val colors = intArrayOf(0xffe53935.toInt(), 0xff1e88e5.toInt(), 0xff43a047.toInt(), 0xfffb8c00.toInt(),
            0xff8e24aa.toInt(), 0xff00897b.toInt(), 0xff6d4c41.toInt(), 0xffd81b60.toInt())
    }
}
