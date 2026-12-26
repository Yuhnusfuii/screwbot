package com.screwbot.app

import android.Manifest
import android.annotation.SuppressLint
import android.content.ComponentName
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.ImageDecoder
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.net.toUri
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.lifecycle.lifecycleScope
import com.screwbot.app.service.BotAccessibilityService
import com.screwbot.app.service.OverlayService
import com.screwbot.app.update.AppUpdater
import com.screwbot.app.update.ReleaseInfo
import com.screwbot.core.solver.Planner
import com.screwbot.core.vision.BoardDetector
import com.screwbot.core.vision.LevelBuilder
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.button.MaterialButton
import com.google.android.material.progressindicator.LinearProgressIndicator
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.slider.Slider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

class MainActivity : AppCompatActivity() {

    private lateinit var settings: BotSettings
    private lateinit var overlayStatus: TextView
    private lateinit var accessibilityStatus: TextView
    private lateinit var resultText: TextView
    private lateinit var previewImage: ImageView
    private lateinit var progress: LinearProgressIndicator
    private lateinit var updateStatus: TextView
    private lateinit var checkUpdateButton: MaterialButton

    private var updateCheckJob: Job? = null
    private var downloadJob: Job? = null
    private var updateDialog: AlertDialog? = null
    private var lastUpdateCheck = -60_001L
    /** APK downloaded while "Install unknown apps" was not yet allowed; installed on return in [onResume]. */
    private var pendingInstall: File? = null

    private val pickImage = registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) analyzeScreenshot(uri)
    }

    private val notifPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        settings = BotSettings(this)

        val root = findViewById<View>(R.id.root)
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.updatePadding(top = bars.top, bottom = bars.bottom, left = bars.left, right = bars.right)
            insets
        }

        overlayStatus = findViewById(R.id.overlayStatus)
        accessibilityStatus = findViewById(R.id.accessibilityStatus)
        resultText = findViewById(R.id.resultText)
        previewImage = findViewById(R.id.previewImage)
        progress = findViewById(R.id.progress)

        findViewById<MaterialButton>(R.id.overlayButton).setOnClickListener {
            startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, "package:$packageName".toUri()))
        }
        findViewById<MaterialButton>(R.id.accessibilityButton).setOnClickListener {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }
        findViewById<MaterialButton>(R.id.pickButton).setOnClickListener { pickImage.launch("image/*") }
        findViewById<MaterialButton>(R.id.startButton).setOnClickListener { startBot() }
        findViewById<MaterialButton>(R.id.stopButton).setOnClickListener { OverlayService.stop(this) }

        setupSettings()
        setupUpdates()
        findViewById<MaterialButton>(R.id.clearMemoryButton).setOnClickListener {
            MaterialAlertDialogBuilder(this).setTitle(R.string.memory_clear).setMessage(R.string.memory_clear_ask)
                .setNegativeButton(R.string.cancel, null)
                .setPositiveButton(R.string.memory_clear) { _, _ -> Experience.get(this).clear(); showExperience() }.show()
        }

        if (Build.VERSION.SDK_INT >= 33) notifPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
    }

    override fun onResume() {
        super.onResume()
        refreshPermissionStatus()
        showExperience()
        pendingInstall?.let { apk ->
            if (AppUpdater.canInstall(this) && apk.exists()) {
                pendingInstall = null
                AppUpdater.installApk(this, apk)
            }
        }
        // Silent check whenever the app comes to the front (at most once a minute; GitHub allows 60 per hour).
        val now = android.os.SystemClock.elapsedRealtime()
        if (pendingInstall == null && downloadJob?.isActive != true && updateDialog?.isShowing != true && now - lastUpdateCheck > 60_000) {
            lastUpdateCheck = now
            checkForUpdates(userInitiated = false)
        }
    }

    private fun showExperience() {
        val m = Experience.get(this)
        findViewById<TextView>(R.id.memoryStats).text = getString(R.string.memory_stats, m.size, m.games, m.wins)
    }

    // ------------------------------------------------------------------ permissions

    @SuppressLint("SetTextI18n")
    private fun refreshPermissionStatus() {
        val overlayOk = Settings.canDrawOverlays(this)
        val a11yOk = isAccessibilityEnabled()
        overlayStatus.text = (if (overlayOk) "✅ " else "❌ ") + getString(R.string.overlay_permission)
        accessibilityStatus.text = (if (a11yOk) "✅ " else "❌ ") + getString(R.string.accessibility_permission)
        findViewById<MaterialButton>(R.id.overlayButton).isEnabled = !overlayOk
    }

    private fun isAccessibilityEnabled(): Boolean {
        if (BotAccessibilityService.isRunning) return true
        val enabled = Settings.Secure.getString(contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES) ?: return false
        val me = ComponentName(this, BotAccessibilityService::class.java)
        return enabled.split(':').any { ComponentName.unflattenFromString(it) == me }
    }

    private fun startBot() {
        if (!Settings.canDrawOverlays(this)) {
            toast("Cần quyền hiển thị trên ứng dụng khác / Overlay permission required")
            startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, "package:$packageName".toUri()))
            return
        }
        if (!isAccessibilityEnabled()) {
            toast("Hãy bật dịch vụ trợ năng Screw Bot / Enable the Screw Bot accessibility service")
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            return
        }
        OverlayService.start(this)
        toast("Bot đã bật – mở game rồi bấm ▶ Auto / Bot started – open the game, press ▶ Auto")
        moveTaskToBack(true)
    }

    // ------------------------------------------------------------------ settings

    @SuppressLint("SetTextI18n")
    private fun setupSettings() {
        val label = findViewById<TextView>(R.id.gapLabel)
        val slider = findViewById<Slider>(R.id.gapSlider)
        slider.value = (settings.tapGapMs.coerceIn(40, 400) / 10) * 10f
        label.text = "${getString(R.string.tap_gap)}: ${slider.value.toInt()} ms"
        slider.addOnChangeListener { _, v, _ ->
            settings.tapGapMs = v.toLong()
            label.text = "${getString(R.string.tap_gap)}: ${v.toInt()} ms"
        }
    }

    // ------------------------------------------------------------------ test on screenshot

    private fun analyzeScreenshot(uri: Uri) {
        progress.visibility = View.VISIBLE
        resultText.text = "…"
        lifecycleScope.launch {
            val out = withContext(Dispatchers.Default) {
                runCatching {
                    val src = ImageDecoder.createSource(contentResolver, uri)
                    val bmp = ImageDecoder.decodeBitmap(src) { d, _, _ ->
                        d.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                        d.isMutableRequired = true
                    }
                    val board = BoardDetector.detect(Images.toPixels(bmp))
                    if (board == null) {
                        bmp to "❌ Không tìm thấy bàn chơi / Board not found"
                    } else {
                        val holes = LevelBuilder()
                        val level = holes.level(board, holes.read(board))
                        val plan = Planner(level).solve(3000)
                        Images.draw(Canvas(bmp), board, holes, plan.moves.firstOrNull())
                        bmp to buildString {
                            appendLine("${board.screws.size} vít / screws · ${board.empty.size} lỗ trống / empty holes · ${board.plates.size} thanh / plates")
                            appendLine(
                                if (plan.complete) "✅ ${plan.moves.size} bước / moves · ${plan.timeMs} ms"
                                else "⚠ Mới tính được ${plan.moves.size} bước (còn thanh bị che) / Partial plan, ${plan.moves.size} moves (hidden plates)",
                            )
                        }
                    }
                }
            }
            progress.visibility = View.GONE
            out.onSuccess { (bmp, text) ->
                showPreview(bmp)
                resultText.text = text
            }.onFailure { resultText.text = "❌ ${it.message}" }
        }
    }

    private fun showPreview(bmp: Bitmap) {
        previewImage.setImageBitmap(bmp)
        previewImage.visibility = View.VISIBLE
    }

    // ------------------------------------------------------------------ auto-update (GitHub Releases)

    private fun setupUpdates() {
        val version = BuildConfig.VERSION_NAME
        findViewById<MaterialToolbar>(R.id.toolbar).subtitle = "v$version"
        findViewById<TextView>(R.id.versionText).text = getString(R.string.current_version, version)
        updateStatus = findViewById(R.id.updateStatus)
        checkUpdateButton = findViewById(R.id.checkUpdateButton)
        checkUpdateButton.setOnClickListener { checkForUpdates(userInitiated = true) }
    }

    private fun checkForUpdates(userInitiated: Boolean) {
        if (updateCheckJob?.isActive == true) return
        if (userInitiated) {
            checkUpdateButton.isEnabled = false
            setUpdateStatus(getString(R.string.checking_update))
        }
        updateCheckJob = lifecycleScope.launch {
            val release = withContext(Dispatchers.IO) { runCatching { AppUpdater.checkLatest() }.getOrNull() }
            checkUpdateButton.isEnabled = true
            val current = BuildConfig.VERSION_NAME
            when {
                release != null && AppUpdater.isNewerVersion(release.tagName, current) -> {
                    setUpdateStatus(getString(R.string.update_available, release.tagName))
                    showUpdateDialog(release)
                }
                !userInitiated -> Unit // stay quiet on the automatic launch check
                release == null -> setUpdateStatus(getString(R.string.update_check_failed))
                else -> setUpdateStatus(getString(R.string.up_to_date, current))
            }
        }
    }

    private fun setUpdateStatus(text: String) {
        updateStatus.text = text
        updateStatus.visibility = View.VISIBLE
    }

    private fun showUpdateDialog(release: ReleaseInfo) {
        if (isFinishing || isDestroyed) return
        val notes = buildString {
            if (release.name != release.tagName) appendLine(release.name).appendLine()
            append(release.body.ifBlank { getString(R.string.update_no_notes) })
        }
        val builder = MaterialAlertDialogBuilder(this)
            .setTitle(getString(R.string.update_dialog_title, release.tagName))
            .setMessage(notes)
            .setNegativeButton(R.string.later, null)
        val apkUrl = release.apkUrl
        if (apkUrl != null) {
            builder.setPositiveButton(R.string.download_install) { _, _ -> downloadAndInstall(apkUrl) }
        } else {
            builder.setPositiveButton(R.string.open_release_page) { _, _ ->
                startActivity(Intent(Intent.ACTION_VIEW, release.htmlUrl.toUri()))
            }
        }
        updateDialog = builder.show()
    }

    private fun downloadAndInstall(url: String) {
        if (downloadJob?.isActive == true) return
        val bar = LinearProgressIndicator(this).apply { isIndeterminate = true; max = 100 }
        val label = TextView(this).apply { text = getString(R.string.downloading, 0) }
        val pad = (20 * resources.displayMetrics.density).toInt()
        val content = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(pad, pad, pad, 0)
            addView(label)
            addView(bar)
        }
        var dialog: AlertDialog? = null
        val job = lifecycleScope.launch {
            val dest = AppUpdater.updateFile(this@MainActivity)
            val ok = withContext(Dispatchers.IO) {
                val io = coroutineContext
                AppUpdater.downloadApk(url, dest) { pct ->
                    io.ensureActive() // aborts the download when the user cancels
                    lifecycleScope.launch {
                        if (bar.isIndeterminate) bar.isIndeterminate = false
                        bar.setProgressCompat(pct, true)
                        label.text = getString(R.string.downloading, pct)
                    }
                }
            }
            dialog?.dismiss()
            if (!ok) {
                setUpdateStatus(getString(R.string.download_failed))
                toast(getString(R.string.download_failed))
                return@launch
            }
            if (!AppUpdater.installApk(this@MainActivity, dest)) {
                pendingInstall = dest // finish in onResume once the permission is granted
                toast(getString(R.string.allow_unknown_apps))
            }
        }
        downloadJob = job
        dialog = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.download_install)
            .setView(content)
            .setCancelable(false)
            .setNegativeButton(R.string.cancel) { _, _ -> job.cancel() }
            .show()
        if (job.isCompleted) dialog.dismiss()
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_LONG).show()
}
