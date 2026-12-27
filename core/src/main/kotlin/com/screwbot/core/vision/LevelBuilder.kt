package com.screwbot.core.vision

import com.screwbot.core.solver.Level
import com.screwbot.core.solver.Mask
import com.screwbot.core.solver.Physics
import com.screwbot.core.solver.Plate

/**
 * Remembers where the holes of a level are, also while plates cover them, and turns screenshots into [Level]s.
 * Holes keep their index for the whole level.
 */
class LevelBuilder {
    private val xs = ArrayList<Float>()
    private val ys = ArrayList<Float>()

    /** Discs at unknown places in the last picture; they become holes when they are still there in the next one. */
    private var candidates = emptyList<Disc>()

    var panel: Panel? = null
        private set
    val holeCount get() = xs.size
    fun x(h: Int) = xs[h]
    fun y(h: Int) = ys[h]

    /** Is [d] a later picture of the level seen so far? */
    fun sameLevel(d: DetectedBoard): Boolean {
        if (xs.isEmpty()) return true
        val known = d.discs.count { find(it, d.r) >= 0 }
        return known >= 0.7f * d.discs.size
    }

    fun reset() { xs.clear(); ys.clear(); panel = null; candidates = emptyList(); hidden.clear() }

    /** Starts with the holes of a level played before, so that they keep their numbers. */
    fun preset(x: List<Float>, y: List<Float>, p: Panel) { reset(); xs.addAll(x); ys.addAll(y); panel = p }

    private fun find(d: Disc, r: Float): Int {
        for (i in xs.indices) if (Level.hypot(xs[i] - d.x, ys[i] - d.y) < 0.6f * r) return i
        return -1
    }

    /** Which holes of [d] have a screw / are empty. New holes need two pictures: screws fly around. */
    fun read(d: DetectedBoard): Seen {
        val first = xs.isEmpty()
        if (panel == null) panel = d.panel
        val unknown = ArrayList<Disc>()
        var screws = 0L; var open = 0L; var maybe = 0L
        for (disc in d.discs) {
            var i = find(disc, d.r)
            if (i < 0) {
                // a hole can't overlap another one: this is a screw on its way, or one that was lifted
                if (xs.size >= Level.MAX_HOLES || xs.indices.any { Level.hypot(xs[it] - disc.x, ys[it] - disc.y) < 2.1f * d.r }) continue
                if (!first && candidates.none { Level.hypot(it.x - disc.x, it.y - disc.y) < 0.2f * d.r }) { unknown.add(disc); continue }
                i = xs.size; xs.add(disc.x); ys.add(disc.y)
            }
            if (disc.screw) screws = screws or (1L shl i) else if (disc.doubtful) maybe = maybe or (1L shl i) else open = open or (1L shl i)
        }
        candidates = unknown
        return Seen(screws, open, maybe)
    }

    /** [maybe]: holes that are probably covered a little. */
    class Seen(val screws: Long, val open: Long, val maybe: Long = 0L)

    /** A hole of a plate below other plates, found by [hiddenPins]. The other values tell the plate. */
    private class Hidden(val color: Int, val x: Float, val y: Float, val cells: Int, val hole: Int)
    private val hidden = ArrayList<Hidden>()

    /**
     * @param mistrusted holes that are not used unless they are visible
     * @param refused holes the game doesn't accept, whatever they look like
     * @param before a picture taken before [d] with no move in between: plates that are at the same place in both lie still
     */
    fun level(d: DetectedBoard, seen: Seen, mistrusted: Long = 0L, before: DetectedBoard? = null, refused: Long = 0L): Level {
        val n = xs.size
        var closed = mistrusted and (seen.screws or seen.open).inv() or refused
        for (h in 0 until n) {
            val b = 1L shl h
            if ((seen.screws or seen.open) and b != 0L) continue
            if (d.plates.none { touches(it, h, d.r) }) closed = closed or b
        }
        for (h in 0 until n) if (seen.open and (1L shl h) != 0L) for (p in d.plates) {
            if (touches(p, h, d.r) && p.holes.none { Level.hypot(it[0] - xs[h], it[1] - ys[h]) < 0.3f * d.r }) p.holes.add(floatArrayOf(xs[h], ys[h]))
        }
        val plates = d.plates.toMutableList()
        var still = 0L
        if (before != null) d.plates.forEachIndexed { k, p -> if (isStill(p, before, d)) still = still or (1L shl k) }
        fun result(still: Long) = Level(xs.toFloatArray(), ys.toFloatArray(), d.r, seen.screws, plates, closed, still)
        for ((k, p) in d.plates.withIndex()) for (e in hidden) if (e.isPart(p, d.r)) extend(plates, k, e.hole, d)
        if (before != null) hiddenPins(d, seen, still, plates) { result(0L) }
        return result(still)
    }

    private fun Hidden.isPart(p: Plate, r: Float) = color == p.color && Level.hypot(x - p.comX, y - p.comY) < 0.25f * r && Math.abs(cells - p.cells) < 0.08f * cells + 6

    /**
     * A plate that would have to swing or fall with the screws seen in it but lies still is held by more screws:
     * those next to it that are below other plates.
     */
    private fun hiddenPins(d: DetectedBoard, seen: Seen, still: Long, plates: MutableList<Plate>, level: () -> Level) {
        for (round in 0 until 3) {
            val l = level()
            val ph = Physics(l)
            var changed = false
            for (k in plates.indices) {
                val moves = ph.unresolved and Physics.bit(k) != 0L || ph.start.poses[k].let { it == null || Math.abs(it.a) > 0.15f }
                if (still and Physics.bit(k) == 0L || !moves) continue
                val near = Physics.bits(seen.screws).filter { ph.start.pins[k] and Physics.bit(it) == 0L }.map { it to gap(plates, k, it, d) }.filter { it.second < HIDDEN * d.r }.sortedBy { it.second }
                for ((n, c) in near.withIndex()) {
                    // all that are right at its edge, otherwise the nearest one
                    if (n > 0 && c.second > 1.5f * d.r) break
                    val o = d.plates[k]
                    if (extend(plates, k, c.first, d)) { hidden.add(Hidden(o.color, o.comX, o.comY, o.cells, c.first)); changed = true }
                }
            }
            if (!changed) break
        }
    }

    private fun isStill(p: Plate, before: DetectedBoard, d: DetectedBoard) = (before.plates + before.crumbs).any {
        it.color == p.color && (Level.hypot(it.comX - p.comX, it.comY - p.comY) < 0.12f * d.r && Math.abs(it.cells - p.cells) < 0.05f * p.cells + 6 ||
            // how far it goes on below other plates is a guess that differs from picture to picture
            more(p, it, before) + more(it, p, d) < tolerance(p.cells, it.cells, d.r) && more(p, it, null) < 0.7f * p.cells)
    }

    /** Cells that may differ although a plate lies still. Of a strip seen between two others, only the middle is always found. */
    private fun tolerance(a: Int, b: Int, r: Float) = if (maxOf(a, b) < 0.6f * r * r) 0.25f * (a + b) else 0.04f * minOf(a, b) + 6

    /** Cells of [p] that aren't in [q], although nothing covers them in the picture [d] of [q]. */
    private fun more(p: Plate, q: Plate, d: DetectedBoard?): Int {
        val m = p.mask
        var n = 0
        for (j in 0 until m.h) for (i in 0 until m.w) if (m.at(i, j)) {
            val x = m.x0 + (i + .5f) * m.cell; val y = m.y0 + (j + .5f) * m.cell
            if (!q.mask.contains(x, y) && (d == null || d.plates.none { it !== q && it.color != q.color && it.mask.contains(x, y) })) n++
        }
        return n
    }

    private fun coveredBy(plates: List<Plate>, k: Int, x: Float, y: Float): Boolean {
        var other = false
        for (q in plates.indices) if (q != k && plates[q].mask.contains(x, y)) { if (plates[q].color == plates[k].color) return false; other = true }
        return other
    }

    /** Distance from the visible part of plate [k] to hole [h], or a huge value if the plate can't reach it unseen. */
    private fun gap(plates: List<Plate>, k: Int, h: Int, d: DetectedBoard): Float {
        val no = 1e9f
        val p = plates[k]
        if (p.mask.contains(xs[h], ys[h])) return no
        for (i in 0 until 8) {
            val a = i * Math.PI / 4
            val x = xs[h] + 0.9f * d.r * Math.cos(a).toFloat(); val y = ys[h] + 0.9f * d.r * Math.sin(a).toFloat()
            if (!coveredBy(plates, k, x, y) && !p.mask.contains(x, y)) return no
        }
        val (ex, ey) = nearest(p, h)
        val dist = Level.hypot(ex - xs[h], ey - ys[h])
        var bad = 0
        val n = (dist / 2).toInt()
        for (i in 1 until n) {
            val x = ex + (xs[h] - ex) * i / n; val y = ey + (ys[h] - ey) * i / n
            if (!p.mask.contains(x, y) && !coveredBy(plates, k, x, y)) bad++
        }
        return if (bad > 3) no else dist
    }

    private fun nearest(p: Plate, h: Int): Pair<Float, Float> {
        var best = 1e9f; var bx = 0f; var by = 0f
        val o = p.outline
        for (i in o.indices step 2) { val q = Level.hypot(o[i] - xs[h], o[i + 1] - ys[h]); if (q < best) { best = q; bx = o[i]; by = o[i + 1] } }
        return bx to by
    }

    /** Lets plate [k] go on below other plates up to hole [h]. */
    private fun extend(plates: MutableList<Plate>, k: Int, h: Int, d: DetectedBoard): Boolean {
        val p = plates[k]; val m = p.mask
        if (m.contains(xs[h], ys[h])) return false
        val (ex, ey) = nearest(p, h)
        val dx = xs[h] - ex; val dy = ys[h] - ey; val len = maxOf(dx * dx + dy * dy, 1f)
        val wide = 1.5f * d.r
        val i0 = minOf(0, ((xs[h] - wide - m.x0) / m.cell).toInt() - 1); val j0 = minOf(0, ((ys[h] - wide - m.y0) / m.cell).toInt() - 1)
        val i1 = maxOf(m.w, ((xs[h] + wide - m.x0) / m.cell).toInt() + 2); val j1 = maxOf(m.h, ((ys[h] + wide - m.y0) / m.cell).toInt() + 2)
        val w = i1 - i0; val n = j1 - j0
        val bits = BooleanArray(w * n) { c ->
            val i = c % w + i0; val j = c / w + j0
            if (m.at(i, j)) return@BooleanArray true
            val x = m.x0 + (i + .5f) * m.cell; val y = m.y0 + (j + .5f) * m.cell
            val t = (((x - ex) * dx + (y - ey) * dy) / len).coerceIn(0f, 1f)
            Level.hypot(x - ex - t * dx, y - ey - t * dy) < wide && (coveredBy(plates, k, x, y) || Level.hypot(x - xs[h], y - ys[h]) < d.r)
        }
        plates[k] = Plate(p.color, Mask(m.x0 + i0 * m.cell, m.y0 + j0 * m.cell, m.cell, w, n, bits), p.holes + floatArrayOf(xs[h], ys[h])).also { it.visible = p.visible }
        return true
    }

    private fun touches(p: Plate, h: Int, r: Float) = p.field.at(xs[h], ys[h]) > -Physics.HOLE * r

    private companion object {
        /** How far a hidden screw can be from the visible part of its plate, in screw radii (6.6 seen below a big disc). */
        const val HIDDEN = 8
    }
}
