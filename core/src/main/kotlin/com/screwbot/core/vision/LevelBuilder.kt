package com.screwbot.core.vision

import com.screwbot.core.solver.Level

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

    fun reset() { xs.clear(); ys.clear(); panel = null; candidates = emptyList() }

    private fun find(d: Disc, r: Float): Int {
        for (i in xs.indices) if (Level.hypot(xs[i] - d.x, ys[i] - d.y) < 0.6f * r) return i
        return -1
    }

    /** Which holes of [d] have a screw / are empty. New holes need two pictures: screws fly around. */
    fun read(d: DetectedBoard): Seen {
        val first = xs.isEmpty()
        if (panel == null) panel = d.panel
        val unknown = ArrayList<Disc>()
        var screws = 0L; var open = 0L
        for (disc in d.discs) {
            var i = find(disc, d.r)
            if (i < 0) {
                // a hole can't overlap another one: this is a screw on its way
                if (xs.size >= Level.MAX_HOLES || xs.indices.any { Level.hypot(xs[it] - disc.x, ys[it] - disc.y) < 1.5f * d.r }) continue
                if (!first && candidates.none { Level.hypot(it.x - disc.x, it.y - disc.y) < 0.2f * d.r }) { unknown.add(disc); continue }
                i = xs.size; xs.add(disc.x); ys.add(disc.y)
            }
            if (disc.screw) screws = screws or (1L shl i) else open = open or (1L shl i)
        }
        candidates = unknown
        return Seen(screws, open)
    }

    class Seen(val screws: Long, val open: Long)

    /** @param mistrusted holes that are not used unless they are visible */
    fun level(d: DetectedBoard, seen: Seen, mistrusted: Long = 0L): Level {
        val n = xs.size
        var closed = mistrusted and (seen.screws or seen.open).inv()
        for (h in 0 until n) {
            val b = 1L shl h
            if ((seen.screws or seen.open) and b != 0L) continue
            if (d.plates.none { touches(it, h, d.r) }) closed = closed or b
        }
        for (h in 0 until n) if (seen.open and (1L shl h) != 0L) for (p in d.plates) {
            if (touches(p, h, d.r) && p.holes.none { Level.hypot(it[0] - xs[h], it[1] - ys[h]) < 0.3f * d.r }) p.holes.add(floatArrayOf(xs[h], ys[h]))
        }
        return Level(xs.toFloatArray(), ys.toFloatArray(), d.r, seen.screws, d.plates, closed)
    }

    private fun touches(p: com.screwbot.core.solver.Plate, h: Int, r: Float): Boolean {
        if (p.mask.contains(xs[h], ys[h])) return true
        for (k in 0 until 8) {
            val a = k * Math.PI / 4
            if (p.mask.contains(xs[h] + 0.75f * r * Math.cos(a).toFloat(), ys[h] + 0.75f * r * Math.sin(a).toFloat())) return true
        }
        return false
    }
}
