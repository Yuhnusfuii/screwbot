package com.screwbot.core.vision

import com.screwbot.core.solver.Mask
import com.screwbot.core.solver.Plate
import kotlin.math.abs
import kotlin.math.sqrt

/** A screw or an empty, completely visible hole of the board. */
class Disc(val x: Float, val y: Float, val r: Float, val screw: Boolean, /** Something seems to show at its edge: better not used. */ val doubtful: Boolean = false)

/** Inside of the board (cream area), in pixels of the working image. */
data class Panel(val left: Int, val top: Int, val right: Int, val bottom: Int) {
    val width get() = right - left
    val height get() = bottom - top
}

/** Coordinates are pixels of the working image; multiply by [scale] to get screen pixels. */
class DetectedBoard(val panel: Panel, val scale: Float, val r: Float, val discs: List<Disc>, val plates: List<Plate>,
    /** Pieces that are almost too small to be told from noise. They only confirm what other pictures show. */
    val crumbs: List<Plate> = emptyList()) {
    val screws get() = discs.filter { it.screw }
    val empty get() = discs.filter { !it.screw }
}

/**
 * Finds the board, the screws, the empty holes and the plates on a screenshot.
 *
 * Every plate color is one layer. Plates are often partly hidden: visible pieces of one color are joined when
 * everything between them is covered by other plates, and the covered part is counted as part of the plate.
 */
object BoardDetector {
    const val WORK_WIDTH = 540

    // pixel classes; plate colors start at FIRST_COLOR
    private const val NONE = 0
    private const val CREAM = 1
    private const val DISC = 2
    private const val FIRST_COLOR = 3
    private const val COLORS = 10
    val COLOR_NAMES = listOf("red", "orange", "yellow", "green", "cyan", "blue", "purple", "pink", "gray", "brown")
    fun colorName(c: Int) = COLOR_NAMES.getOrElse(c) { "?" }

    /** @param known panel found earlier in this level; plates that hang over the edge can hide a part of it */
    fun detect(screen: PixelImage, known: Panel? = null): DetectedBoard? = analyze(screen, known, true)

    /** Screws and empty holes only; much faster than [detect]. */
    fun follow(screen: PixelImage, known: Panel?): DetectedBoard? = analyze(screen, known, false)

    private fun analyze(screen: PixelImage, known: Panel?, withPlates: Boolean): DetectedBoard? {
        val img = screen.scaledToWidth(WORK_WIDTH)
        val scale = screen.screenWidth.toFloat() / WORK_WIDTH
        val found = findPanel(img) ?: return null
        val panel = known?.takeIf { overlapShare(it, found) > 0.5f } ?: found
        val w = panel.width; val h = panel.height
        val cls = ByteArray(w * h)
        for (y in 0 until h) for (x in 0 until w) cls[y * w + x] = classify(img.pixels[(y + panel.top) * img.width + x + panel.left]).toByte()
        val discs = findDiscs(img, panel, cls)
        if (discs.none { it.screw }) return null
        val r = discs.map { it.r }.sorted().let { it[it.size / 2] }
        // holes are a little smaller than screw heads; a hole that is partly covered can't be used
        val rs = discs.filter { it.screw }.map { it.r }.sorted().let { it[it.size / 2] }
        // the hole in a plate is smaller than the one in the board behind it, but it is round when they are in line
        val good = discs.mapNotNull { d ->
            if (d.screw) return@mapNotNull d.takeIf { it.r > 0.8f * rs }
            if (d.r < 0.55f * rs || d.r < 0.74f * rs && !isRound(img, d)) return@mapNotNull null
            val rim = rim(img, d, rs) ?: return@mapNotNull null
            when {
                rim.bite > MAX_BITE * rs -> null
                rim.sliver > MAX_SLIVER -> Disc(d.x, d.y, d.r, false, true)
                else -> d
            }
        }
        val (plates, crumbs) = if (withPlates) findPlates(img, panel, cls, good, discs, r) else emptyList<Plate>() to emptyList()
        return DetectedBoard(panel, scale, r, good, plates, crumbs)
    }

    // ------------------------------------------------------------------ pixels

    private fun classify(argb: Int): Int {
        val r = argb shr 16 and 0xFF; val g = argb shr 8 and 0xFF; val b = argb and 0xFF
        val max = maxOf(r, g, b); val min = minOf(r, g, b)
        if (max == 0) return NONE
        val d = max - min
        val s = d * 100 / max
        val hue = when {
            d == 0 -> 0
            max == r -> (60 * (g - b) / d + 360) % 360
            max == g -> 60 * (b - r) / d + 120
            else -> 60 * (r - g) / d + 240
        }
        if (hue in 214..262 && s in 13..52 && max in 135..246) return DISC
        if (max >= 228 && s < 36 && (hue in 28..66 || s < 6)) return CREAM
        if (s < 34) return if (max < 165) FIRST_COLOR + 8 else NONE
        if (max < 60) return FIRST_COLOR + 8
        return FIRST_COLOR + when {
            hue < 13 || hue >= 346 -> if (max < 150) 9 else 0
            hue < 38 -> if (max < 175) 9 else 1
            hue < 66 -> 2
            hue < 163 -> 3
            hue < 197 -> 4
            hue < 241 -> 5
            hue < 291 -> 6
            else -> 7
        }
    }

    // ------------------------------------------------------------------ panel

    private fun overlapShare(a: Panel, b: Panel): Float {
        val w = minOf(a.right, b.right) - maxOf(a.left, b.left)
        val h = minOf(a.bottom, b.bottom) - maxOf(a.top, b.top)
        return if (w <= 0 || h <= 0) 0f else w.toFloat() * h / (a.width.toFloat() * a.height)
    }

    /** Largest cream area on the screen. */
    private fun findPanel(img: PixelImage): Panel? {
        val w = img.width / 2; val h = img.height / 2
        val cream = BooleanArray(w * h) { i -> classify(img.pixels[(i / w) * 2 * img.width + (i % w) * 2]) == CREAM }
        val stack = IntArray(w * h)
        var best: Panel? = null
        var bestArea = 0
        for (start in cream.indices) {
            if (!cream[start]) continue
            var n = 0; var area = 0
            var l = w; var t = h; var r = 0; var b = 0
            stack[n++] = start; cream[start] = false
            while (n > 0) {
                val i = stack[--n]; val x = i % w; val y = i / w
                area++
                if (x < l) l = x; if (x > r) r = x; if (y < t) t = y; if (y > b) b = y
                if (x > 0 && cream[i - 1]) { cream[i - 1] = false; stack[n++] = i - 1 }
                if (x < w - 1 && cream[i + 1]) { cream[i + 1] = false; stack[n++] = i + 1 }
                if (y > 0 && cream[i - w]) { cream[i - w] = false; stack[n++] = i - w }
                if (y < h - 1 && cream[i + w]) { cream[i + w] = false; stack[n++] = i + w }
            }
            if (area > bestArea) { bestArea = area; best = Panel(l * 2, t * 2, r * 2 + 1, b * 2 + 1) }
        }
        var p = best ?: return null
        // the board is centered, so a side that is hidden by a hanging plate follows from the other one
        val margin = minOf(p.left, img.width - p.right)
        p = p.copy(left = margin, right = img.width - margin)
        return p.takeIf { it.width >= img.width * 0.55 && it.height >= it.width * 0.6 && bestArea * 4 >= it.width * it.height * 0.12 }
    }

    // ------------------------------------------------------------------ screws and holes

    private fun findDiscs(img: PixelImage, panel: Panel, cls: ByteArray): List<Disc> {
        val w = panel.width; val h = panel.height
        // close pinholes (highlights, noise), then distance to the nearest pixel that isn't disc-colored
        val on = BooleanArray(w * h)
        for (y in 1 until h - 1) for (x in 1 until w - 1) {
            val i = y * w + x
            var n = 0
            for (dy in -w..w step w) for (dx in -1..1) if (cls[i + dy + dx].toInt() == DISC) n++
            on[i] = n >= if (cls[i].toInt() == DISC) 4 else 6
        }
        val dt = distance(on, w, h)
        val rMin = 0.0165f * w; val rMax = 0.055f * w
        val order = ArrayList<Int>()
        for (y in 1 until h - 1) for (x in 1 until w - 1) {
            val i = y * w + x
            if (dt[i] >= rMin && dt[i] >= dt[i - 1] && dt[i] >= dt[i + 1] && dt[i] >= dt[i - w] && dt[i] >= dt[i + w]) order.add(i)
        }
        order.sortByDescending { dt[it] }
        val out = ArrayList<Disc>()
        for (i in order) {
            val r0 = dt[i]
            var cx = (i % w).toFloat(); var cy = (i / w).toFloat()
            if (r0 > rMax || out.any { near(it.x - panel.left - cx, it.y - panel.top - cy) < 1.7f * it.r }) continue
            if (ringShare(on, w, h, cx, cy, r0 * 1.5f) > 0.45f) continue
            // center of gravity is steadier than the peak
            var sx = 0f; var sy = 0f; var n = 0
            val q = (r0 * 1.25f).toInt()
            for (dy in -q..q) for (dx in -q..q) {
                val x = cx.toInt() + dx; val y = cy.toInt() + dy
                if (dx * dx + dy * dy <= q * q && x in 0 until w && y in 0 until h && on[y * w + x]) { sx += x; sy += y; n++ }
            }
            cx = (cx + sx / n) / 2; cy = (cy + sy / n) / 2
            out.add(Disc(cx + panel.left, cy + panel.top, r0, isScrew(img, cx + panel.left, cy + panel.top, r0)))
        }
        return out
    }

    private fun near(x: Float, y: Float) = sqrt(x * x + y * y)

    /** Is the hole [d] a full circle? If a plate covers a part of it, some side is shorter. */
    private fun isRound(img: PixelImage, d: Disc): Boolean {
        var lo = 1e9f; var hi = 0f; var area = 0f
        for (k in 0 until 24) {
            var t = 0f
            while (t < 2 * d.r + 4) {
                val x = Math.round(d.x + (t + 0.5f) * COS[k]); val y = Math.round(d.y + (t + 0.5f) * SIN[k])
                if (x !in 0 until img.width || y !in 0 until img.height || classify(img.pixels[y * img.width + x]) != DISC) break
                t += 0.5f
            }
            if (t < lo) lo = t; if (t > hi) hi = t
            area += t * t / 24
        }
        return lo > 0.68f * hi && lo > 0.5f * d.r && area > 0.74f * hi * hi
    }

    /**
     * What is around a hole. [cream]: share of its edge that borders on the board; the rest borders on plates.
     * [bite]: how far a plate reaches into the hole of the board, [sliver]: share of the edge where something else than
     * the plate around the hole shows.
     */
    class Rim(val cream: Float, val bite: Float, val sliver: Float)

    // The game doesn't take a screw if the hole is covered the slightest bit. In three videos, holes it took had
    // bites up to 0.09 and slivers up to 0.04; holes it refused had bites from 0.16, or probably slivers from 0.1.
    private const val MAX_BITE = 0.12f
    private const val SHADE_OFF = 25f
    private const val MAX_SLIVER = 0.07f

    /** Darker and lighter (more than 1: mixed with white) versions of a color. */
    private val SHADES = floatArrayOf(0.7f, 0.85f, 1f, 1.2f, 1.4f, 1.6f)
    private const val RAYS = 48
    private val RAY_X = FloatArray(RAYS) { Math.cos(it * 2 * Math.PI / RAYS).toFloat() }
    private val RAY_Y = FloatArray(RAYS) { Math.sin(it * 2 * Math.PI / RAYS).toFloat() }

    /** @param rs radius of the screws */
    fun rim(img: PixelImage, d: Disc, rs: Float): Rim? {
        var lr = 0f; var lg = 0f; var lb = 0f; var n = 0
        val q = (0.4f * d.r).toInt()
        for (dy in -q..q) for (dx in -q..q) {
            val x = Math.round(d.x) + dx; val y = Math.round(d.y) + dy
            if (x !in 0 until img.width || y !in 0 until img.height) return null
            val c = img.pixels[y * img.width + x]; lr += c shr 16 and 0xFF; lg += c shr 8 and 0xFF; lb += c and 0xFF; n++
        }
        lr /= n; lg /= n; lb /= n
        val ll = lr * lr + lg * lg + lb * lb
        fun pixel(k: Int, t: Float): Int {
            val x = Math.round(d.x + t * RAY_X[k]).coerceIn(0, img.width - 1); val y = Math.round(d.y + t * RAY_Y[k]).coerceIn(0, img.height - 1)
            return img.pixels[y * img.width + x]
        }
        // the hole goes from light to dark, but it is always the same tint
        fun hole(c: Int): Boolean {
            val r = (c shr 16 and 0xFF).toFloat(); val g = (c shr 8 and 0xFF).toFloat(); val b = (c and 0xFF).toFloat()
            val k = (r * lr + g * lg + b * lb) / ll
            return k in 0.5f..1.13f && abs(r - k * lr) + abs(g - k * lg) + abs(b - k * lb) < 50f
        }
        val edge = FloatArray(RAYS); val side = IntArray(RAYS)
        val votes = IntArray(FIRST_COLOR + COLORS)
        for (k in 0 until RAYS) {
            var t = 0.4f * d.r
            while (t < 1.7f * d.r && hole(pixel(k, t))) t += 0.25f
            edge[k] = t
            votes.fill(0)
            for (u in 0..2) votes[classify(pixel(k, t + 0.16f * rs + u))]++
            val c = votes.indices.maxByOrNull { votes[it] }!!
            side[k] = if (c >= FIRST_COLOR && c != FIRST_COLOR + 8) c else CREAM
        }
        val creams = side.count { it == CREAM }
        // where the edge borders on the board it is the real one: that tells where the middle is
        var bite = 0f
        val big = 0.87f * rs
        if (creams in 4 until RAYS) {
            var cx = 0f; var cy = 0f
            for (round in 0 until 30) {
                var sx = 0f; var sy = 0f; var m = 0
                for (k in 0 until RAYS) if (side[k] == CREAM) {
                    val x = edge[k] * RAY_X[k] - cx; val y = edge[k] * RAY_Y[k] - cy; val l = maxOf(near(x, y), 0.1f)
                    sx += x / l * (l - big); sy += y / l * (l - big); m++
                }
                cx += 1.5f * sx / m; cy += 1.5f * sy / m
            }
            for (k in 0 until RAYS) if (side[k] != CREAM) bite = maxOf(bite, big - near(edge[k] * RAY_X[k] - cx, edge[k] * RAY_Y[k] - cy))
        }
        // colors at the edge have to be a mixture of the hole's and the plate's, which may be shaded there
        var sliver = 0
        val plain = side.distinct().filter { it != CREAM }.associateWith { s ->
            val seen = (0 until RAYS).filter { side[it] == s }.flatMap { k -> listOf(0.2f, 0.32f, 0.45f).map { pixel(k, edge[k] + it * rs + 1) } }.filter { classify(it) == s }
            fun middle(shift: Int) = if (seen.isEmpty()) 0 else seen.map { it shr shift and 0xFF }.sorted()[seen.size / 2]
            (middle(16) shl 16) or (middle(8) shl 8) or middle(0)
        }
        for (k in 0 until RAYS) if (side[k] != CREAM) {
            val c = plain[side[k]]!!
            var worst = 0f
            for (u in 0..2) {
                val e = pixel(k, edge[k] + u)
                val r = (e shr 16 and 0xFF) - lr; val g = (e shr 8 and 0xFF) - lg; val b = (e and 0xFF) - lb
                var off = 1e9f
                for (shade in SHADES) {
                    val white = if (shade > 1f) 255 * (shade - 1f) else 0f; val part = if (shade > 1f) 2f - shade else shade
                    val pr = (c shr 16 and 0xFF) * part + white - lr; val pg = (c shr 8 and 0xFF) * part + white - lg; val pb = (c and 0xFF) * part + white - lb
                    val f = ((r * pr + g * pg + b * pb) / maxOf(pr * pr + pg * pg + pb * pb, 1f)).coerceIn(0f, 1f)
                    off = minOf(off, near(near(r - f * pr, g - f * pg), b - f * pb))
                }
                worst = maxOf(worst, off)
            }
            if (worst > SHADE_OFF) sliver++
        }
        return Rim(creams / RAYS.toFloat(), bite, sliver / RAYS.toFloat())
    }

    private fun ringShare(on: BooleanArray, w: Int, h: Int, cx: Float, cy: Float, r: Float): Float {
        var n = 0
        for (k in 0 until 24) {
            val x = (cx + r * COS[k]).toInt(); val y = (cy + r * SIN[k]).toInt()
            if (x in 0 until w && y in 0 until h && on[y * w + x]) n++
        }
        return n / 24f
    }

    /** Screws have a dark cross in the middle, empty holes are plain. */
    private fun isScrew(img: PixelImage, cx: Float, cy: Float, r: Float): Boolean {
        fun mean(from: Float, to: Float): Float {
            var sum = 0; var n = 0
            val q = to.toInt() + 1
            for (dy in -q..q) for (dx in -q..q) {
                val d = near(dx.toFloat(), dy.toFloat())
                if (d < from || d > to) continue
                val c = img.pixels[((cy + dy).toInt().coerceIn(0, img.height - 1)) * img.width + (cx + dx).toInt().coerceIn(0, img.width - 1)]
                sum += (c shr 16 and 0xFF) + (c shr 8 and 0xFF); n++
            }
            return sum / (2f * maxOf(n, 1))
        }
        return mean(0f, 0.3f * r) < mean(0.62f * r, 0.88f * r) - 14f
    }

    private fun distance(on: BooleanArray, w: Int, h: Int): FloatArray {
        val d = FloatArray(w * h) { if (on[it]) 1e6f else 0f }
        for (y in 1 until h) for (x in 1 until w - 1) {
            val i = y * w + x
            if (d[i] > 0) d[i] = minOf(d[i], minOf(d[i - 1], d[i - w]) + 1f, minOf(d[i - w - 1], d[i - w + 1]) + 1.4142f)
        }
        for (y in h - 2 downTo 0) for (x in w - 2 downTo 1) {
            val i = y * w + x
            if (d[i] > 0) d[i] = minOf(d[i], minOf(d[i + 1], d[i + w]) + 1f, minOf(d[i + w + 1], d[i + w - 1]) + 1.4142f)
        }
        return d
    }

    // ------------------------------------------------------------------ plates

    /** Visible piece of a plate: [cells] on the coarse grid. */
    private class Piece(val color: Int, val cells: IntArray)

    private const val CELL = 2

    private fun findPlates(img: PixelImage, panel: Panel, cls: ByteArray, discs: List<Disc>, all: List<Disc>, r: Float): Pair<List<Plate>, List<Plate>> {
        val pw = panel.width; val ph = panel.height
        val w = pw / CELL; val h = ph / CELL
        val rc = r / CELL
        // coarse grid: the most frequent class of each 3x3 cell
        val label = IntArray(w * h)
        val rgb = IntArray(w * h)
        val votes = IntArray(FIRST_COLOR + COLORS)
        for (j in 0 until h) for (i in 0 until w) {
            votes.fill(0)
            for (dy in 0 until CELL) for (dx in 0 until CELL) votes[cls[(j * CELL + dy) * pw + i * CELL + dx].toInt()]++
            var best = 0
            for (c in votes.indices) if (votes[c] > votes[best]) best = c
            label[j * w + i] = if (votes[best] * 2 >= CELL * CELL) best else NONE
            rgb[j * w + i] = img.pixels[(j * CELL + panel.top) * img.width + i * CELL + panel.left]
        }
        val covered = BooleanArray(w * h)
        // screws and holes take over the class around them: that's the uppermost plate they are in
        for (d in all) {
            val cx = (d.x - panel.left) / CELL; val cy = (d.y - panel.top) / CELL
            votes.fill(0)
            for (k in 0 until 24) for (f in RINGS) {
                val x = (cx + f * rc * COS[k]).toInt(); val y = (cy + f * rc * SIN[k]).toInt()
                if (x in 0 until w && y in 0 until h) votes[label[y * w + x]]++
            }
            votes[NONE] = 0; votes[DISC] = 0
            var best = CREAM
            for (c in votes.indices) if (votes[c] > votes[best]) best = c
            val q = (rc * 1.3f).toInt() + 1
            for (dy in -q..q) for (dx in -q..q) {
                val x = (cx + dx).toInt(); val y = (cy + dy).toInt()
                if (x !in 0 until w || y !in 0 until h || near(dx.toFloat(), dy.toFloat()) > rc * 1.3f) continue
                val i = y * w + x
                label[i] = best; covered[i] = true
            }
        }
        var pieces = pieces(label, rgb, covered, w, h, rc)
        // see-through holes: a small spot enclosed by a plate belongs to it
        val owner = IntArray(w * h) { -1 }
        pieces.forEachIndexed { k, p -> for (i in p.cells) owner[i] = k }
        val filled = pieces.mapIndexed { k, p -> fillHoles(p, owner, k, w, h, (4.6f * rc * rc).toInt()) }
        val taken = BooleanArray(w * h)
        filled.forEachIndexed { k, p -> for (i in p.cells) if (owner[i] != k) { taken[i] = true; label[i] = FIRST_COLOR + p.color } }
        pieces = filled.mapIndexed { k, p ->
            Piece(p.color, p.cells.filter { !taken[it] || owner[it] != k }.toIntArray())
        }.filter { it.cells.size > 0.9f * rc * rc }

        // the frame of the board shows in the corners of the panel's bounding box
        pieces = pieces.filterNot { p ->
            val left = p.cells.any { it % w < 2 }; val right = p.cells.any { it % w >= w - 2 }
            val top = p.cells.any { it / w < 2 }; val bottom = p.cells.any { it / w >= h - 2 }
            (left || right) && (top || bottom) && p.cells.size < 0.02f * w * h
        }

        // join pieces of one plate, the best fitting ones first
        val groups = pieces.toMutableList()
        val ids = groups.indices.toMutableList()
        val fits = HashMap<Long, Float>()
        var nextId = groups.size
        while (true) {
            var best = Float.MAX_VALUE; var bestA = -1; var bestB = -1
            for (a in groups.indices) for (b in a + 1 until groups.size) {
                if (groups[a].color != groups[b].color) continue
                val f = fits.getOrPut(ids[a] * 100_000L + ids[b]) { misfit(groups[a], groups[b], label, w, h, rc) }
                if (f < best) { best = f; bestA = a; bestB = b }
            }
            if (bestA < 0) break
            groups[bestB] = Piece(groups[bestA].color, groups[bestA].cells + groups[bestB].cells)
            ids[bestB] = nextId++
            groups.removeAt(bestA); ids.removeAt(bestA)
        }

        // which color lies over which: the upper one is seen inside the outline of the lower one
        val hulls = groups.map { hullCells(it.cells, w, h) }
        val over = Array(COLORS) { IntArray(COLORS) }
        groups.forEachIndexed { k, g -> for (i in hulls[k]) { val c = label[i] - FIRST_COLOR; if (c >= 0 && c != g.color) over[c][g.color]++ } }

        val plates = groups.mapIndexed { k, g ->
            val color = g.color
            val cells = g.cells + hulls[k].filter { val c = label[it] - FIRST_COLOR; c >= 0 && c != color && over[c][color] > over[color][c] } +
                hiddenEnds(g, hulls[k], label, over, discs.filter { it.screw }.map { floatArrayOf((it.x - panel.left) / CELL, (it.y - panel.top) / CELL) }, w, h, rc)
            val i0 = cells.minOf { it % w }; val i1 = cells.maxOf { it % w }
            val j0 = cells.minOf { it / w }; val j1 = cells.maxOf { it / w }
            val mw = i1 - i0 + 1; val mh = j1 - j0 + 1
            val bits = BooleanArray(mw * mh)
            for (i in cells) bits[(i / w - j0) * mw + i % w - i0] = true
            val mask = Mask((panel.left + i0 * CELL).toFloat(), (panel.top + j0 * CELL).toFloat(), CELL.toFloat(), mw, mh, bits)
            Plate(color, mask, discs.filter { !it.doubtful && mask.contains(it.x, it.y) }.map { floatArrayOf(it.x, it.y) }).also { it.visible = g.cells.size }
        }
        val (whole, crumbs) = plates.indices.partition { groups[it].cells.size > 1.2f * rc * rc }
        return whole.map { plates[it] } to crumbs.map { plates[it] }
    }

    /**
     * Connected areas of one color. Plates of one color that touch each other are separated by their
     * shaded rims: areas grow from cells that have the plate's plain color and aren't at an edge.
     */
    private fun pieces(label: IntArray, rgb: IntArray, covered: BooleanArray, w: Int, h: Int, rc: Float): List<Piece> {
        val plain = IntArray(COLORS) { c ->
            val count = HashMap<Int, IntArray>()
            for (i in label.indices) if (label[i] == FIRST_COLOR + c && !covered[i]) {
                val p = rgb[i]
                val a = count.getOrPut((p shr 19 and 31 shl 10) or (p shr 11 and 31 shl 5) or (p shr 3 and 31)) { IntArray(4) }
                a[0]++; a[1] += p shr 16 and 0xFF; a[2] += p shr 8 and 0xFF; a[3] += p and 0xFF
            }
            val a = count.values.maxByOrNull { it[0] }
            if (a == null) 0 else (a[1] / a[0] shl 16) or (a[2] / a[0] shl 8) or (a[3] / a[0])
        }
        val comp = IntArray(w * h) { -1 }
        val seed = BooleanArray(w * h)
        for (j in 1 until h - 1) for (i in 1 until w - 1) {
            val k = j * w + i
            val c = label[k]
            if (c < FIRST_COLOR || label[k - 1] != c || label[k + 1] != c || label[k - w] != c || label[k + w] != c) continue
            seed[k] = true
        }
        // pixels of screws say nothing about the plate below them
        val body = BooleanArray(w * h) { seed[it] && (covered[it] || difference(rgb[it], plain[label[it] - FIRST_COLOR]) < 42) }
        val out = ArrayList<MutableList<Int>>()
        val stack = ArrayDeque<Int>()
        fun flood(ok: BooleanArray, minSize: Int) {
            for (s in ok.indices) {
                if (!ok[s] || comp[s] >= 0) continue
                val id = out.size
                val cells = ArrayList<Int>()
                comp[s] = id; stack.add(s)
                while (stack.isNotEmpty()) {
                    val k = stack.removeLast()
                    cells.add(k)
                    for (n in intArrayOf(k - 1, k + 1, k - w, k + w)) if (n in ok.indices && ok[n] && comp[n] < 0 && label[n] == label[k]) { comp[n] = id; stack.add(n) }
                }
                out.add(if (cells.size >= minSize) cells else ArrayList<Int>().also { for (k in cells) comp[k] = -1 })
            }
        }
        fun grow() {
            var front = out.flatten()
            while (front.isNotEmpty()) {
                val next = ArrayList<Int>()
                for (k in front) for (n in intArrayOf(k - 1, k + 1, k - w, k + w)) {
                    if (n in label.indices && comp[n] < 0 && label[n] == label[k]) { comp[n] = comp[k]; out[comp[k]].add(n); next.add(n) }
                }
                front = next
            }
        }
        flood(body, (0.8f * rc * rc).toInt())
        grow()
        flood(seed, 2) // small visible corners and other shades
        grow()
        // thin strips between two plates
        flood(BooleanArray(w * h) { label[it] >= FIRST_COLOR && !covered[it] && difference(rgb[it], plain[label[it] - FIRST_COLOR]) < 75 }, (0.9f * rc * rc).toInt())
        return out.filter { it.isNotEmpty() }.map { Piece(label[it[0]] - FIRST_COLOR, it.toIntArray()) }
    }

    private fun difference(a: Int, b: Int) =
        abs((a shr 16 and 0xFF) - (b shr 16 and 0xFF)) + abs((a shr 8 and 0xFF) - (b shr 8 and 0xFF)) + abs((a and 0xFF) - (b and 0xFF))

    private fun fillHoles(p: Piece, owner: IntArray, k: Int, w: Int, h: Int, maxHole: Int): Piece {
        val i0 = p.cells.minOf { it % w }; val i1 = p.cells.maxOf { it % w }
        val j0 = p.cells.minOf { it / w }; val j1 = p.cells.maxOf { it / w }
        val seen = HashSet<Int>()
        val out = p.cells.toMutableList()
        val stack = ArrayDeque<Int>()
        for (j in j0..j1) for (i in i0..i1) {
            val s = j * w + i
            if (owner[s] == k || !seen.add(s)) continue
            val spot = ArrayList<Int>()
            var open = false
            stack.add(s)
            while (stack.isNotEmpty()) {
                val c = stack.removeLast()
                spot.add(c)
                val x = c % w; val y = c / w
                if (x <= i0 || x >= i1 || y <= j0 || y >= j1) { open = true; continue }
                for (n in intArrayOf(c - 1, c + 1, c - w, c + w)) if (owner[n] != k && seen.add(n)) stack.add(n)
            }
            if (!open && spot.size <= maxHole) out.addAll(spot)
        }
        return if (out.size == p.cells.size) p else Piece(p.color, out.toIntArray())
    }

    /** How badly [a] and [b] fit together as visible parts of one plate; [Float.MAX_VALUE] = they can't be. */
    private fun misfit(a: Piece, b: Piece, label: IntArray, w: Int, h: Int, rc: Float): Float {
        val no = Float.MAX_VALUE
        // what hides the part between them is a plate, and no plate is narrower than a screw
        if (gap(a.cells, b.cells, w, h) < 1.5f * rc) return no
        // between the pieces there must be nothing but plates of other colors
        val both = a.cells + b.cells
        val own = BooleanArray(w * h)
        for (i in both) own[i] = true
        val hull = hullCells(both, w, h)
        var hidden = 0; var bad = 0
        for (i in hull) if (!own[i]) { if (label[i] >= FIRST_COLOR && label[i] != FIRST_COLOR + a.color) hidden++ else bad++ }
        if (hidden < 9 || bad > 4 + 0.05f * hull.size) return no
        // where the board is visible next to a piece, there is the edge of the plate
        val inside = BooleanArray(w * h)
        for (i in hull) inside[i] = true
        for (piece in listOf(a, b)) {
            var edges = 0; var deep = 0
            for (i in piece.cells) for (dir in intArrayOf(-1, 1, -w, w)) {
                if (i + 3 * dir !in own.indices || own[i + dir]) continue
                if ((1..3).none { label[i + it * dir] == CREAM }) continue
                edges++
                if (inside[i + 3 * dir]) deep++
            }
            if (deep > 1 && deep > 0.2f * edges) return no
        }
        // and the joined plate must not be wider than its pieces, seen along the line between them
        fun mean(c: IntArray, f: (Int) -> Int): Float { var s = 0L; for (i in c) s += f(i); return s / c.size.toFloat() }
        val dx = mean(b.cells) { it % w } - mean(a.cells) { it % w }
        val dy = mean(b.cells) { it / w } - mean(a.cells) { it / w }
        val d = near(dx, dy)
        if (d < 1f) return 1f
        val ux = dx / d; val uy = dy / d
        fun extent(c: IntArray, x: Float, y: Float): Float {
            var lo = 1e9f; var hi = -1e9f
            for (i in c) { val v = (i % w) * x + (i / w) * y; if (v < lo) lo = v; if (v > hi) hi = v }
            return hi - lo
        }
        val wa = extent(a.cells, -uy, ux); val wb = extent(b.cells, -uy, ux)
        val all = extent(both, -uy, ux)
        if (all > 1.25f * maxOf(wa, wb) + 4f) return no
        // two bars seen through the same narrow gap between upper plates look like one very thin plate
        if (all < 1.8f * rc) return no
        // what already looks like a bar can only get longer
        for (piece in listOf(a, b)) {
            val mx = mean(piece.cells) { it % w }; val my = mean(piece.cells) { it / w }
            var xx = 0f; var yy = 0f; var xy = 0f
            for (i in piece.cells) { val x = i % w - mx; val y = i / w - my; xx += x * x; yy += y * y; xy += x * y }
            val angle = 0.5f * kotlin.math.atan2(2 * xy, xx - yy)
            val vx = kotlin.math.cos(angle); val vy = kotlin.math.sin(angle)
            val width = extent(piece.cells, -vy, vx) + 1
            if (width > 1.7f * rc && extent(piece.cells, vx, vy) > 3 * width && extent(both, -vy, vx) > 1.3f * width + 3f) return no
        }
        // two bars side by side
        val la = extent(a.cells, ux, uy); val lb = extent(b.cells, ux, uy)
        if (wa > 2.2f * la && wb > 2.2f * lb && minOf(la, lb) > 2.6f * rc) return no
        return all / maxOf(minOf(wa, wb), 1f) + 0.001f * d
    }

    /**
     * Where a bar probably goes on below other plates. Its direction follows from the visible part; it is taken to
     * reach the last screw on its axis before the first place where it would have to be visible.
     */
    private fun hiddenEnds(g: Piece, hull: IntArray, label: IntArray, over: Array<IntArray>, screws: List<FloatArray>, w: Int, h: Int, rc: Float): IntArray {
        fun covers(i: Int): Boolean {
            val c = label[i] - FIRST_COLOR
            return c >= 0 && (c == g.color || over[c][g.color] >= over[g.color][c])
        }
        var best: IntArray? = null
        var bestFill = 0.8f
        for (step in 0 until 36) {
            val a = step * Math.PI.toFloat() / 36
            val ux = kotlin.math.cos(a); val uy = kotlin.math.sin(a)
            var lo = 1e9f; var hi = -1e9f; var pl = 1e9f; var ph = -1e9f
            for (i in hull) {
                val x = i % w; val y = i / w
                val u = x * ux + y * uy; val v = -x * uy + y * ux
                if (u < lo) lo = u; if (u > hi) hi = u; if (v < pl) pl = v; if (v > ph) ph = v
            }
            val width = ph - pl + 1
            if (width < 2.5f * rc || width > 4.6f * rc) continue
            val fill = hull.size / (width * (hi - lo + 1))
            if (fill <= bestFill) continue
            val mid = (pl + ph) / 2
            var from = lo; var to = hi
            for (dir in intArrayOf(-1, 1)) {
                val end = if (dir > 0) hi else lo
                var reach = end
                var t = 0; var bad = 0
                while (true) {
                    t++
                    val u = end + dir * t
                    var hidden = 0; var cream = 0
                    for (q in -3..3) {
                        val v = mid + q * width * 0.12f
                        val x = Math.round(u * ux - v * uy); val y = Math.round(u * uy + v * ux)
                        if (x !in 0 until w || y !in 0 until h) continue
                        if (covers(y * w + x)) hidden++ else if (label[y * w + x] == CREAM) cream++
                    }
                    // the blurred rims of plates belong to no color, but the board itself is never seen through a bar
                    if (cream > 2) break
                    if (hidden < 6) { if (++bad > 4) break } else bad = 0
                    // a screw that isn't on the axis would go through the bar's edge: it can't get this far
                    var wrong = false
                    for (s in screws) {
                        val su = s[0] * ux + s[1] * uy; val sv = -s[0] * uy + s[1] * ux - mid
                        if (abs(su - u) > 0.6f) continue
                        if (abs(sv) < 0.2f * width) reach = u + dir * width * 0.5f
                        else if (abs(sv) < width / 2) wrong = true
                    }
                    if (wrong) break
                }
                if (dir > 0) to = maxOf(to, reach) else from = minOf(from, reach)
            }
            bestFill = fill
            if (from == lo && to == hi) { best = null; continue }
            val out = ArrayList<Int>()
            for (y in 0 until h) for (x in 0 until w) {
                val u = x * ux + y * uy; val v = -x * uy + y * ux
                if (u in from..to && v in pl..ph && !(u in lo..hi)) out.add(y * w + x)
            }
            best = out.toIntArray()
        }
        return best ?: IntArray(0)
    }

    /** Smallest distance between two sets of cells (sampled, so up to ~2 cells too big). */
    private fun gap(a: IntArray, b: IntArray, w: Int, h: Int): Float {
        fun rim(c: IntArray): IntArray {
            val on = BooleanArray(w * h)
            for (i in c) on[i] = true
            return c.filter { i -> i < w || i >= w * (h - 1) || !on[i - 1] || !on[i + 1] || !on[i - w] || !on[i + w] }.toIntArray()
        }
        val ra = rim(a); val rb = rim(b)
        var best = Int.MAX_VALUE
        for (i in ra.indices step 2) {
            val x = ra[i] % w; val y = ra[i] / w
            for (k in rb.indices step 2) {
                val dx = x - rb[k] % w; val dy = y - rb[k] / w
                val d = dx * dx + dy * dy
                if (d < best) best = d
            }
        }
        return sqrt(best.toFloat())
    }

    /** All grid cells inside the convex hull of [cells]. */
    private fun hullCells(cells: IntArray, w: Int, h: Int): IntArray {
        val lo = IntArray(h) { Int.MAX_VALUE }; val hi = IntArray(h) { -1 }
        for (i in cells) { val x = i % w; val y = i / w; if (x < lo[y]) lo[y] = x; if (x > hi[y]) hi[y] = x }
        val y0 = lo.indexOfFirst { it != Int.MAX_VALUE }; val y1 = lo.indexOfLast { it != Int.MAX_VALUE }
        /** Border of the hull per row; [sign] 1 = right side, -1 = left side. */
        fun side(edge: IntArray, sign: Int): FloatArray {
            val c = IntArray(y1 - y0 + 1); var n = 0 // rows of the corners
            for (y in y0..y1) {
                if (hi[y] < 0) continue
                while (n >= 2) {
                    val a = c[n - 2]; val b = c[n - 1]
                    if (sign * ((edge[b] - edge[a]) * (y - a) - (edge[y] - edge[a]) * (b - a)) <= 0) n-- else break
                }
                c[n++] = y
            }
            val out = FloatArray(y1 - y0 + 1)
            out[0] = edge[y0].toFloat()
            for (k in 1 until n) for (y in c[k - 1]..c[k]) out[y - y0] = edge[c[k - 1]] + (edge[c[k]] - edge[c[k - 1]]) * (y - c[k - 1]) / (c[k] - c[k - 1]).toFloat()
            return out
        }
        val l = side(lo, -1); val r = side(hi, 1)
        var n = 0
        for (k in l.indices) n += Math.round(r[k]) - Math.round(l[k]) + 1
        val out = IntArray(n)
        n = 0
        for (k in l.indices) for (x in Math.round(l[k])..Math.round(r[k])) out[n++] = (y0 + k) * w + x
        return out
    }

    private val RINGS = floatArrayOf(1.35f, 1.6f)
    private val COS = FloatArray(24) { kotlin.math.cos(it * Math.PI / 12).toFloat() }
    private val SIN = FloatArray(24) { kotlin.math.sin(it * Math.PI / 12).toFloat() }
}
