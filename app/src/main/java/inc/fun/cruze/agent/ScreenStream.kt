package inc.`fun`.cruze.agent

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.view.WindowManager

/**
 * Whole-screen recording through MediaProjection, the same permission the original
 * Joyride used to share the screen. The phone renders the screen straight into a
 * small 512 px wide buffer, so a frame is ready in a few milliseconds whenever the
 * agent needs one. Accessibility screenshots, by contrast, are rate limited and slow.
 *
 * Frames are pulled on demand; nothing is encoded or uploaded unless a step needs vision.
 */
class ScreenStream private constructor(
    private val projection: MediaProjection,
    private val reader: ImageReader,
    private val display: VirtualDisplay,
    private val thread: HandlerThread,
    val width: Int,
    val height: Int,
) : AutoCloseable {
    @Volatile var alive = true
        private set
    private var cached: Bitmap? = null

    /** The newest frame, or the last one if the screen hasn't changed since. Caller must not recycle it. */
    @Synchronized fun frame(): Bitmap? {
        if (!alive) return null
        val image = runCatching { reader.acquireLatestImage() }.getOrNull() ?: return cached
        try {
            val plane = image.planes[0]
            val rowPixels = plane.rowStride / plane.pixelStride
            val padded = Bitmap.createBitmap(rowPixels, image.height, Bitmap.Config.ARGB_8888)
            padded.copyPixelsFromBuffer(plane.buffer)
            val exact = if (rowPixels == image.width) padded
                else Bitmap.createBitmap(padded, 0, 0, image.width, image.height).also { padded.recycle() }
            cached?.recycle()
            cached = exact
            return exact
        } catch (e: Exception) {
            Log.w("Cruze", "Screen frame failed", e)
            return cached
        } finally {
            image.close()
        }
    }

    @Synchronized override fun close() {
        if (!alive) return
        alive = false
        runCatching { display.release() }
        runCatching { reader.close() }
        runCatching { projection.stop() }
        thread.quitSafely()
        cached?.recycle()
        cached = null
        if (current === this) current = null
    }

    companion object {
        const val WIDTH = 512

        /** The running session's stream, if the user allowed screen recording. */
        @Volatile var current: ScreenStream? = null
            private set

        /** Call from a foreground service that declared the mediaProjection type. */
        fun start(context: Context, permission: Intent): ScreenStream? = try {
            val manager = context.getSystemService(MediaProjectionManager::class.java)!!
            val projection = manager.getMediaProjection(Activity.RESULT_OK, permission)
                ?: throw IllegalStateException("no projection")
            val bounds = context.getSystemService(WindowManager::class.java)!!.maximumWindowMetrics.bounds
            val w = WIDTH.coerceAtMost(bounds.width())
            val h = (bounds.height().toLong() * w / bounds.width()).toInt() and 1.inv()
            val dpi = (context.resources.displayMetrics.densityDpi * w / bounds.width()).coerceAtLeast(80)
            val thread = HandlerThread("Cruze screen").apply { start() }
            val handler = Handler(thread.looper)
            val reader = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 3)
            val holder = arrayOfNulls<ScreenStream>(1)
            projection.registerCallback(object : MediaProjection.Callback() {
                override fun onStop() { Log.i("Cruze", "Screen recording stopped"); holder[0]?.close() }
            }, handler)
            val display = projection.createVirtualDisplay("Cruze", w, h, dpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, reader.surface, null, handler)
                ?: throw IllegalStateException("no virtual display")
            val stream = ScreenStream(projection, reader, display, thread, w, h)
            holder[0] = stream
            current?.close()
            current = stream
            Log.i("Cruze", "Screen recording on at ${w}x$h")
            stream
        } catch (e: Exception) {
            Log.w("Cruze", "Screen recording unavailable: ${e.javaClass.simpleName}: ${e.message}")
            null
        }
    }
}
