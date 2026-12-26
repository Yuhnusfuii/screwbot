package com.screwbot.app.service

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.os.IBinder
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.screwbot.app.BotSettings
import com.screwbot.app.Experience
import com.screwbot.app.MainActivity
import com.screwbot.app.R
import com.screwbot.app.BuildConfig
import com.screwbot.app.Images
import com.screwbot.core.bot.BotEngine
import com.screwbot.core.solver.Move
import com.screwbot.core.vision.DetectedBoard
import com.screwbot.core.vision.LevelBuilder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.abs

/**
 * Foreground service that shows a draggable floating control panel (Auto / Step / Stop / Debug / Report)
 * over the game, plus an optional full-screen, non-touchable debug overlay.
 */
class OverlayService : Service(), BotEngine.Ui {

    private lateinit var wm: WindowManager
    private lateinit var settings: BotSettings
    private lateinit var engine: BotEngine
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var job: Job? = null

    /** The board on the screen, once it is known. */
    private var area: Rect? = null
    private val lines = ArrayDeque<String>()

    private var panel: View? = null
    private var panelParams: WindowManager.LayoutParams? = null
    private var debugView: DebugView? = null
    private lateinit var statusText: TextView
    private lateinit var debugButton: Button

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        wm = getSystemService(WINDOW_SERVICE) as WindowManager
        settings = BotSettings(this)
        engine = BotEngine(settings, this, Experience.get(this)) { BotAccessibilityService.instance }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) { stopSelf(); return START_NOT_STICKY }
        startInForeground()
        if (!Settings.canDrawOverlays(this)) { stopSelf(); return START_NOT_STICKY }
        if (panel == null) {
            addDebugView()
            addPanel()
        }
        running = true
        return START_STICKY
    }

    override fun onDestroy() {
        running = false
        scope.cancel()
        panel?.let { runCatching { wm.removeView(it) } }
        debugView?.let { runCatching { wm.removeView(it) } }
        panel = null; debugView = null
        super.onDestroy()
    }

    // ------------------------------------------------------------------ foreground notification

    private fun startInForeground() {
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "Screw Bot", NotificationManager.IMPORTANCE_LOW))
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(this, 1, Intent(this, OverlayService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE)
        val n: Notification = NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_bot)
            .setContentTitle("Screw Bot")
            .setContentText("Floating controls are active / Bảng điều khiển nổi đang bật")
            .setContentIntent(open)
            .addAction(0, "Stop / Dừng", stop)
            .setOngoing(true)
            .build()
        ServiceCompat.startForeground(this, NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
    }

    // ------------------------------------------------------------------ views

    private fun dp(v: Float) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, resources.displayMetrics)

    @SuppressLint("ClickableViewAccessibility", "SetTextI18n")
    private fun addPanel() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(8f).toInt(), dp(6f).toInt(), dp(8f).toInt(), dp(8f).toInt())
            background = GradientDrawable().apply {
                cornerRadius = dp(18f); setColor(0xE6212121.toInt()); setStroke(dp(1f).toInt(), 0x66FFFFFF)
            }
        }
        val handle = TextView(this).apply {
            text = "⠿ Screw Bot"
            setTextColor(Color.WHITE); textSize = 13f; gravity = Gravity.CENTER
            setPadding(0, 0, 0, dp(4f).toInt())
        }
        statusText = TextView(this).apply {
            text = "Sẵn sàng / Ready"
            setTextColor(0xFFB2FF59.toInt()); textSize = 11f; maxLines = 2; maxWidth = dp(270f).toInt()
            setPadding(0, 0, 0, dp(4f).toInt())
        }
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        fun btn(label: String, color: Int, onClick: () -> Unit) = Button(this).apply {
            text = label; textSize = 11f; isAllCaps = false; setTextColor(Color.WHITE)
            minWidth = 0; minimumWidth = 0; minHeight = 0; minimumHeight = 0
            setPadding(dp(10f).toInt(), dp(6f).toInt(), dp(10f).toInt(), dp(6f).toInt())
            background = GradientDrawable().apply { cornerRadius = dp(12f); setColor(color) }
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT)
                .apply { marginEnd = dp(4f).toInt() }
            setOnClickListener { onClick() }
        }
        row.addView(btn("▶ Auto", 0xFF2E7D32.toInt()) { launch { engine.auto() } })
        row.addView(btn("⏭ 1", 0xFF1565C0.toInt()) { launch { engine.step() } })
        row.addView(btn("⏹", 0xFFC62828.toInt()) { stopJob() })
        debugButton = btn(debugLabel(), 0xFF6A1B9A.toInt()) { toggleDebug() }
        row.addView(debugButton)
        row.addView(btn("📷", 0xFF00838F.toInt()) { report() })
        val close = btn("✕", 0xFF424242.toInt()) { stopSelf() }
        row.addView(close)

        root.addView(handle); root.addView(statusText); root.addView(row)

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            // above the board and the game's buttons
            x = dp(8f).toInt(); y = dp(4f).toInt()
        }

        // drag the pill by its handle
        var downX = 0f; var downY = 0f; var startX = 0; var startY = 0
        handle.setOnTouchListener { _, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> { downX = e.rawX; downY = e.rawY; startX = params.x; startY = params.y; true }
                MotionEvent.ACTION_MOVE -> {
                    params.x = startX + (e.rawX - downX).toInt()
                    params.y = startY + (e.rawY - downY).toInt()
                    wm.updateViewLayout(root, params); true
                }
                MotionEvent.ACTION_UP -> abs(e.rawX - downX) > 5 || abs(e.rawY - downY) > 5
                else -> false
            }
        }
        wm.addView(root, params)
        panel = root
        panelParams = params
    }

    private fun addDebugView() {
        val v = DebugView(this)
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            // Android 12+ blocks touches that pass through another app's non-touchable window whose
            // opacity exceeds 0.8 ("untrusted touch"), so keep this full-screen layer at or below it.
            alpha = MAX_PASS_THROUGH_ALPHA
        }
        v.visibility = if (settings.debugOverlay) View.VISIBLE else View.GONE
        wm.addView(v, params)
        debugView = v
    }

    private fun debugLabel() = if (settings.debugOverlay) "🐞✓" else "🐞"

    private fun toggleDebug() {
        settings.debugOverlay = !settings.debugOverlay
        debugButton.text = debugLabel()
        debugView?.visibility = if (settings.debugOverlay) View.VISIBLE else View.GONE
    }

    // ------------------------------------------------------------------ jobs

    private fun launch(block: suspend () -> Unit) {
        if (job?.isActive == true) { status("⏳ Busy – press Stop first"); return }
        if (!BotAccessibilityService.isRunning) { status("⚠ Enable the Accessibility service"); return }
        job = scope.launch(Dispatchers.Default) {
            try {
                block()
            } catch (e: CancellationException) {
                status("⏹ Stopped"); throw e
            } catch (t: Throwable) {
                log(t.stackTraceToString()); status("❌ ${t.message}")
            }
        }
    }

    private fun stopJob() {
        job?.cancel()
        job = null
        status("⏹ Stopped / Đã dừng")
    }

    // ------------------------------------------------------------------ BotEngine.Ui

    override fun status(text: String) {
        log(text)
        scope.launch { if (::statusText.isInitialized) statusText.text = text }
    }

    override fun trace(text: String) = log(text)

    override fun board(board: DetectedBoard?, holes: LevelBuilder?, next: Move?) {
        // without a board: keep the last place, the next level will be there too
        if (board != null) area = board.let {
            Rect((it.panel.left * it.scale).toInt(), (it.panel.top * it.scale).toInt(), (it.panel.right * it.scale).toInt(), (it.panel.bottom * it.scale).toInt())
        }
        scope.launch { debugView?.update(board, holes, next) }
    }

    /** The controls only have to get out of the way if they are (or may be) in front of the board. */
    private fun panelInTheWay(): Boolean {
        val a = area ?: return true
        val v = panel ?: return false
        val at = IntArray(2).also(v::getLocationOnScreen)
        return a.intersects(at[0], at[1], at[0] + v.width, at[1] + v.height)
    }

    override suspend fun beforeCapture() = withContext(Dispatchers.Main) {
        if (!settings.debugOverlay && !panelInTheWay()) return@withContext
        debugView?.alpha = 0f
        if (panelInTheWay()) panel?.alpha = 0f
        delay(60) // let the compositor drop our windows from the next frame
    }

    override suspend fun afterCapture() = withContext(NonCancellable + Dispatchers.Main) {
        debugView?.alpha = 1f
        panel?.alpha = 1f
    }

    /** Taps would hit the controls instead of the game if they are in front of the board. */
    override suspend fun beforeTaps() = withContext(Dispatchers.Main) {
        if (!panelInTheWay()) return@withContext
        setPanelTouchable(false)
        delay(GESTURE_WINDOW_SETTLE_MS) // let WindowManager apply the new input regions
    }

    override suspend fun afterTaps() = withContext(NonCancellable + Dispatchers.Main) {
        if (panelParams?.let { it.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE != 0 } == true) setPanelTouchable(true)
    }

    private fun setPanelTouchable(touchable: Boolean) {
        val v = panel ?: return
        val p = panelParams ?: return
        p.flags = if (touchable) p.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
        else p.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        // together with the debug layer this has to stay below Android's limit for touches that pass through
        p.alpha = if (touchable) 1f else if (settings.debugOverlay) 0f else MAX_PASS_THROUGH_ALPHA
        runCatching { wm.updateViewLayout(v, p) }
    }

    // ------------------------------------------------------------------ bug reports

    private fun log(text: String) = synchronized(lines) {
        android.util.Log.d("ScrewBot", text)
        if (lines.size > 600) lines.removeFirst()
        lines.addLast("${System.currentTimeMillis() % 10_000_000} $text")
        Unit
    }

    private fun report() {
        val service = BotAccessibilityService.instance
        if (job?.isActive == true) stopJob()
        scope.launch {
            panel?.alpha = 0f; debugView?.alpha = 0f
            delay(80)
            val bmp = try { service?.capture() } finally { panel?.alpha = 1f; debugView?.alpha = 1f }
            val text = "Screw Bot ${BuildConfig.VERSION_NAME}, Android ${android.os.Build.VERSION.RELEASE}, ${android.os.Build.MODEL}, ${bmp?.width}x${bmp?.height}\n" +
                synchronized(lines) { lines.joinToString("\n") }
            val ok = withContext(Dispatchers.IO) { runCatching { Images.saveReport(this@OverlayService, bmp, text) }.getOrDefault(false) }
            status(if (ok) "📷 Đã lưu ảnh (Pictures/ScrewBot) + nhật ký (Download/ScrewBot)" else "❌ Không lưu được / Could not save")
        }
    }

    /** Full-screen transparent view drawing the detection result in absolute screen coordinates. */
    private class DebugView(context: Context) : View(context) {
        private var board: DetectedBoard? = null
        private var holes: LevelBuilder? = null
        private var next: Move? = null

        fun update(b: DetectedBoard?, h: LevelBuilder?, n: Move?) { board = b; holes = h; next = n; invalidate() }

        override fun onDraw(canvas: Canvas) {
            val b = board ?: return
            val at = IntArray(2)
            getLocationOnScreen(at)
            Images.draw(canvas, b, holes, next, at[0].toFloat(), at[1].toFloat())
        }
    }

    companion object {
        private const val CHANNEL = "bot_overlay"
        private const val NOTIF_ID = 42
        private const val MAX_PASS_THROUGH_ALPHA = 0.8f
        private const val GESTURE_WINDOW_SETTLE_MS = 50L
        const val ACTION_STOP = "com.screwbot.app.STOP"

        @Volatile
        var running = false
            private set

        fun start(context: Context) {
            context.startForegroundService(Intent(context, OverlayService::class.java))
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, OverlayService::class.java))
        }
    }
}
