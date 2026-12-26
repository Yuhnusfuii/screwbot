package com.screwbot.app

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.Environment
import android.provider.MediaStore
import com.screwbot.core.solver.Move
import com.screwbot.core.vision.BoardDetector
import com.screwbot.core.vision.DetectedBoard
import com.screwbot.core.vision.LevelBuilder
import com.screwbot.core.vision.PixelImage

object Images {
    /** Scaled to the size the detector works with: full screenshots are 10 MB each. */
    fun toPixels(bmp: Bitmap): PixelImage {
        val w = BoardDetector.WORK_WIDTH
        val h = (bmp.height.toLong() * w / bmp.width).toInt()
        val small = Bitmap.createScaledBitmap(bmp, w, h, true)
        val px = IntArray(w * h)
        small.getPixels(px, 0, w, 0, 0, w, h)
        if (small !== bmp) small.recycle()
        return PixelImage(w, h, px, bmp.width)
    }

    /** Draws plates, screws, holes and the [next] move in screen coordinates, shifted by ([dx], [dy]). */
    fun draw(canvas: Canvas, d: DetectedBoard, holes: LevelBuilder?, next: Move?, dx: Float = 0f, dy: Float = 0f) {
        val s = d.scale
        val dot = Paint()
        val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 2.5f * s }
        val text = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.BLACK; textSize = 11f * s; textAlign = Paint.Align.CENTER }
        d.plates.forEachIndexed { k, p ->
            dot.color = Color.HSVToColor(floatArrayOf(k * 137f % 360, 1f, 0.45f))
            for (i in p.outline.indices step 2) canvas.drawCircle(p.outline[i] * s - dx, p.outline[i + 1] * s - dy, 1.1f * s, dot)
            canvas.drawText("$k ${BoardDetector.colorName(p.color)}", p.comX * s - dx, p.comY * s - dy, text)
        }
        for (c in d.discs) {
            line.color = if (c.screw) Color.BLACK else Color.GREEN
            canvas.drawCircle(c.x * s - dx, c.y * s - dy, c.r * s, line)
        }
        if (holes != null && next != null) {
            line.color = Color.MAGENTA; line.strokeWidth = 4f * s
            canvas.drawLine(holes.x(next.from) * s - dx, holes.y(next.from) * s - dy, holes.x(next.to) * s - dx, holes.y(next.to) * s - dy, line)
            canvas.drawCircle(holes.x(next.to) * s - dx, holes.y(next.to) * s - dy, d.r * 1.4f * s, line)
        }
    }

    /** Saves a screenshot to Pictures/ScrewBot and the bot's log to Download/ScrewBot (for bug reports). */
    fun saveReport(context: Context, bmp: Bitmap?, log: String): Boolean {
        val name = "screwbot_" + android.text.format.DateFormat.format("yyyyMMdd_HHmmss", System.currentTimeMillis())
        val resolver = context.contentResolver
        if (bmp != null) {
            val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, "$name.png")
                put(MediaStore.MediaColumns.MIME_TYPE, "image/png")
                put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/ScrewBot")
            }) ?: return false
            resolver.openOutputStream(uri)?.use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) } ?: return false
        }
        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, "$name.txt")
            put(MediaStore.MediaColumns.MIME_TYPE, "text/plain")
            put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/ScrewBot")
        }) ?: return false
        resolver.openOutputStream(uri)?.use { it.write(log.toByteArray()) } ?: return false
        return true
    }
}
