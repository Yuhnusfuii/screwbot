package com.screwbot.app.service

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Bitmap
import android.graphics.Path
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import com.screwbot.app.Images
import com.screwbot.core.bot.BotEngine
import com.screwbot.core.vision.PixelImage
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.resume

/** The bot's eyes ([screenshot]) and hands ([move], [tap]). */
class BotAccessibilityService : AccessibilityService(), BotEngine.Device {

    private val mainHandler = Handler(Looper.getMainLooper())
    private var lastShot = 0L

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit
    override fun onInterrupt() = Unit

    override fun onDestroy() {
        if (instance === this) instance = null
        super.onDestroy()
    }

    override suspend fun screenshot(): PixelImage? {
        val bmp = capture() ?: return null
        return try { withContext(Dispatchers.Default) { Images.toPixels(bmp) } } finally { bmp.recycle() }
    }

    override fun now(): Long = SystemClock.uptimeMillis()
    override suspend fun pause(ms: Long) = delay(ms)

    /** Screenshot of the default display as a software bitmap, or null on failure. */
    suspend fun capture(): Bitmap? {
        // Android refuses screenshots that follow each other faster than this
        val wait = lastShot + SHOT_INTERVAL_MS - now()
        if (wait > 0) delay(wait)
        repeat(12) { attempt ->
            val (bmp, error) = captureOnce()
            if (bmp != null) return bmp
            Log.w(TAG, "takeScreenshot failed (code $error), attempt $attempt")
            delay(90)
        }
        return null
    }

    private suspend fun captureOnce(): Pair<Bitmap?, Int> = suspendCancellableCoroutine { waiting ->
        val asked = now()
        // The system keeps the callback alive for long, and through it everything the coroutine holds (whole
        // screenshots: the bot ran out of memory after ~40 of them). So let go of the coroutine once it's done.
        val holder = AtomicReference<CancellableContinuation<Pair<Bitmap?, Int>>?>(waiting)
        waiting.invokeOnCancellation { holder.set(null) }
        fun done(bmp: Bitmap?, error: Int) { holder.getAndSet(null)?.let { if (it.isActive) it.resume(bmp to error) } }
        takeScreenshot(Display.DEFAULT_DISPLAY, mainExecutor, object : TakeScreenshotCallback {
            override fun onSuccess(screenshot: ScreenshotResult) {
                lastShot = asked
                val bmp = try {
                    val hw = Bitmap.wrapHardwareBuffer(screenshot.hardwareBuffer, screenshot.colorSpace)
                    hw?.copy(Bitmap.Config.ARGB_8888, false).also { hw?.recycle() }
                } catch (t: Throwable) {
                    Log.e(TAG, "screenshot conversion failed", t); null
                } finally {
                    screenshot.hardwareBuffer.close()
                }
                done(bmp, 0)
            }

            override fun onFailure(errorCode: Int) {
                done(null, errorCode)
            }
        })
    }

    /** Both taps are one gesture, so the time between them doesn't depend on how busy the phone is. */
    override suspend fun move(x1: Float, y1: Float, x2: Float, y2: Float, gapMs: Long): Boolean =
        dispatch(GestureDescription.Builder().addStroke(press(x1, y1, 0)).addStroke(press(x2, y2, TAP_MS + gapMs)).build())

    override suspend fun tap(x: Float, y: Float): Boolean =
        dispatch(GestureDescription.Builder().addStroke(press(x, y, 0)).build())

    private fun press(x: Float, y: Float, at: Long): GestureDescription.StrokeDescription {
        val m = resources.displayMetrics
        val px = x.coerceIn(0f, m.widthPixels - 1f); val py = y.coerceAtLeast(0f)
        return GestureDescription.StrokeDescription(Path().apply { moveTo(px, py); lineTo(px + 0.5f, py) }, at, TAP_MS)
    }

    private suspend fun dispatch(gesture: GestureDescription): Boolean = suspendCancellableCoroutine { cont ->
        val ok = dispatchGesture(gesture, object : GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) { if (cont.isActive) cont.resume(true) }
            override fun onCancelled(gestureDescription: GestureDescription?) { if (cont.isActive) cont.resume(false) }
        }, mainHandler)
        if (!ok && cont.isActive) cont.resume(false)
    }

    companion object {
        private const val TAG = "ScrewBot"
        private const val TAP_MS = 35L
        private const val SHOT_INTERVAL_MS = 336L

        @Volatile
        var instance: BotAccessibilityService? = null
            private set

        val isRunning: Boolean get() = instance != null
    }
}
