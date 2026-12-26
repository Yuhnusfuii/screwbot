package com.screwbot.core.vision

/** Platform-independent ARGB image, so that detection is unit-testable on the JVM. */
class PixelImage(
    val width: Int, val height: Int, val pixels: IntArray,
    /** Width of the screen this is a picture of, if it was already scaled down. */
    val screenWidth: Int = width,
) {
    init {
        require(pixels.size >= width * height) { "Pixel buffer too small" }
    }

    /** Copy that is [w] pixels wide, bilinear (good for factors up to ~2.7, which covers phone screens). */
    fun scaledToWidth(w: Int): PixelImage {
        if (w == width) return this
        val f = width.toFloat() / w
        val h = (height / f).toInt()
        val out = IntArray(w * h)
        val sx = IntArray(w); val fx = IntArray(w)
        for (x in 0 until w) {
            val s = ((x + 0.5f) * f - 0.5f).coerceIn(0f, width - 1.001f)
            sx[x] = s.toInt(); fx[x] = ((s - s.toInt()) * 256).toInt()
        }
        for (y in 0 until h) {
            val s = ((y + 0.5f) * f - 0.5f).coerceIn(0f, height - 1.001f)
            val y0 = s.toInt(); val fy = ((s - y0) * 256).toInt()
            val a = y0 * width; val b = minOf(y0 + 1, height - 1) * width
            for (x in 0 until w) {
                val x0 = sx[x]; val x1 = minOf(x0 + 1, width - 1); val u = fx[x]
                val p = pixels[a + x0]; val q = pixels[a + x1]; val r = pixels[b + x0]; val t = pixels[b + x1]
                var c = 0xFF
                for (sh in intArrayOf16) {
                    val top = (p shr sh and 0xFF) * (256 - u) + (q shr sh and 0xFF) * u
                    val bot = (r shr sh and 0xFF) * (256 - u) + (t shr sh and 0xFF) * u
                    c = (c shl 8) or ((top * (256 - fy) + bot * fy) shr 16)
                }
                out[y * w + x] = c
            }
        }
        return PixelImage(w, h, out, screenWidth)
    }

    private companion object {
        val intArrayOf16 = intArrayOf(16, 8, 0)
    }
}
