package com.screwbot.core.solver

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin

/**
 * What happens to the plates when screws move. Rules seen in the game:
 *  - a plate held by two or more screws doesn't move, one screw = it swings down around it, none = it falls out
 *  - it is stopped by screws that don't go through it and by other plates of its color (= its layer)
 *  - plates of other colors pass over/under it
 */
class Physics(private val level: Level) {
    private val r = level.r
    private val all = if (level.holeCount >= 64) -1L else (1L shl level.holeCount) - 1
    private val rim = FloatArray(16) { k -> val a = (k / 2) * PI.toFloat() / 4; if (k % 2 == 0) cos(a) else sin(a) }

    private val swings = HashMap<Long, Pose>()
    private val places = HashMap<Long, Pose>()
    private val near = HashMap<Int, Long>()
    private var poseCount = 0

    class State(val occupied: Long, val poses: Array<Pose?>, val pins: LongArray, val resting: Long)

    /** Plates that nothing is known to hold (mostly hidden under others). They block holes but aren't a goal. */
    val unresolved: Long

    val start: State

    init {
        val n = level.plates.size
        val pins = LongArray(n)
        var resting = 0L
        var unknown = 0L
        val poses = Array<Pose?>(n) { known(it, Pose(0f, 0f, 0f)) }
        for (p in 0 until n) {
            for (h in bits(level.occupied)) if (touches(p, poses[p]!!, h, 0f)) pins[p] = pins[p] or bit(h)
            if (pins[p] == 0L) {
                // no screw through it: it lies on the screws below it, or only a corner of it is visible
                for (h in bits(level.occupied)) if (level.ys[h] > level.plates[p].comY && touches(p, poses[p]!!, h, 1.35f)) pins[p] = pins[p] or bit(h)
                if (pins[p] == 0L) unknown = unknown or bit(p) else resting = resting or bit(p)
            }
        }
        unresolved = unknown
        val s = State(level.occupied, poses, pins, resting)
        settle(s.poses, pins, resting, level.occupied)
        start = s
    }

    /** Is a disc of [k] screw radii at hole [h] over plate [p]? */
    private fun touches(p: Int, pose: Pose, h: Int, k: Float): Boolean {
        val m = level.plates[p].mask
        val x = pose.invX(level.xs[h], level.ys[h]); val y = pose.invY(level.xs[h], level.ys[h])
        if (x < m.x0 - 2 * r || y < m.y0 - 2 * r || x > m.x0 + m.w * m.cell + 2 * r || y > m.y0 + m.h * m.cell + 2 * r) return false
        if (m.contains(x, y)) return true
        if (k == 0f) return false
        for (i in 0 until 8) if (m.contains(x + rim[2 * i] * r * k, y + rim[2 * i + 1] * r * k)) return true
        return false
    }

    /** Can a screw go into hole [h] as far as plate [p] is concerned? */
    private fun lets(p: Int, pose: Pose, h: Int): Boolean {
        if (!touches(p, pose, h, 0.75f)) return true
        val x = pose.invX(level.xs[h], level.ys[h]); val y = pose.invY(level.xs[h], level.ys[h])
        return level.plates[p].holes.any { Level.hypot(it[0] - x, it[1] - y) < 0.3f * r }
    }

    /** Works out once which holes plate [p] covers in [pose]. */
    private fun known(p: Int, pose: Pose): Pose {
        if (pose.id >= 0) return pose
        pose.id = poseCount++
        for (h in 0 until level.holeCount) {
            if (touches(p, pose, h, 0f)) pose.over = pose.over or bit(h)
            if (!lets(p, pose, h)) pose.closes = pose.closes or bit(h)
        }
        return pose
    }

    /** Holes a screw can be put into right now. */
    fun open(s: State): Long {
        var shut = s.occupied or level.closed or all.inv()
        for (p in s.poses.indices) s.poses[p]?.let { shut = shut or known(p, it).closes }
        return shut.inv()
    }

    /** Holes under any plate. */
    fun under(s: State): Long {
        var u = 0L
        for (p in s.poses.indices) s.poses[p]?.let { u = u or known(p, it).over }
        return u
    }

    fun isLoose(s: State, p: Int) = s.poses[p] != null && s.resting and bit(p) == 0L && java.lang.Long.bitCount(s.pins[p]) == 1

    /** Could loose plate [p] pass over hole [h] while it swings? */
    fun sweeps(s: State, p: Int, h: Int): Boolean {
        val pivot = java.lang.Long.numberOfTrailingZeros(s.pins[p])
        val pose = s.poses[p] ?: return false
        return level.dist(pivot, h) < reach(p, pose, pivot) + r
    }

    /** Is hole [h] in the way of plate [p] when it falls down? */
    fun below(p: Int, h: Int): Boolean {
        val m = level.plates[p].mask
        val margin = 3 * r
        return level.xs[h] > m.x0 - margin && level.xs[h] < m.x0 + m.w * m.cell + margin && level.ys[h] > m.y0 - margin
    }

    private fun reach(p: Int, pose: Pose, pivot: Int): Float {
        val x = pose.invX(level.xs[pivot], level.ys[pivot]); val y = pose.invY(level.xs[pivot], level.ys[pivot])
        val o = level.plates[p].outline
        var best = 0f
        for (i in o.indices step 2) best = maxOf(best, Level.hypot(o[i] - x, o[i + 1] - y))
        return best
    }

    /** Result of [m], or null if it can't work (or only by luck). [m].to must be in [open]. */
    fun apply(s: State, m: Move): State? {
        val f = bit(m.from); val t = bit(m.to)
        val occ = (s.occupied and f.inv()) or t
        val poses = s.poses.copyOf()
        val pins = s.pins.copyOf()
        var resting = s.resting
        for (p in poses.indices) {
            val pose = poses[p] ?: continue
            if (unresolved and bit(p) != 0L) continue
            val had = pins[p] and f != 0L
            pins[p] = pins[p] and f.inv()
            val left = java.lang.Long.bitCount(pins[p])
            if (resting and bit(p) != 0L) {
                if (had && left <= 1) { poses[p] = null; resting = resting and bit(p).inv() }
                continue
            }
            val into = known(p, pose).over and t != 0L
            // the plate starts moving before the screw arrives
            if (had && left < 2 && into) return null
            if (into) pins[p] = pins[p] or t
            if (pins[p] == 0L) poses[p] = null
        }
        settle(poses, pins, resting, occ)
        return State(occ, poses, pins, resting)
    }

    private fun settle(poses: Array<Pose?>, pins: LongArray, resting: Long, occ: Long) {
        // a plate can lie on another one that moves too, hence several rounds
        for (round in 0 until 3) {
            var moved = false
            for (p in poses.indices) {
                val pose = poses[p] ?: continue
                if (resting and bit(p) != 0L || java.lang.Long.bitCount(pins[p]) != 1) continue
                val next = swing(p, pose, java.lang.Long.numberOfTrailingZeros(pins[p]), occ, poses)
                if (next !== pose) { poses[p] = next; moved = true }
            }
            if (!moved) break
        }
    }

    /** [turn], remembered: the same situations come up in many branches of a search. */
    private fun swing(p: Int, from: Pose, pivot: Int, occ: Long, poses: Array<Pose?>): Pose {
        fun mix(k: Long, v: Long) = ((k xor v) * -7046029254386353131L).let { it xor (it ushr 32) }
        var key = mix(mix(p * 64L + pivot, known(p, from).id.toLong()), occ and nearby(p, pivot))
        for (q in poses.indices) if (q != p && level.plates[q].color == level.plates[p].color) key = mix(key, poses[q]?.let { known(q, it).id.toLong() } ?: -7L)
        return swings.getOrPut(key) {
            val to = turn(p, from, pivot, occ, poses)
            // the same place reached in another way is the same pose: makes these caches much more useful
            if (to.id >= 0) to else places.getOrPut(((p * 1000L + Math.round(to.a * 60) + 500) * 10_000L + Math.round(to.tx / 2) + 5000) * 10_000L + Math.round(to.ty / 2) + 5000) { known(p, to) }
        }
    }

    /** Holes that plate [p] can reach when it turns around [pivot]: only screws there can stop it. */
    private fun nearby(p: Int, pivot: Int): Long = near.getOrPut(p * 64 + pivot) {
        // the plate is as long as its bounding box at most, wherever the pivot is
        val m = level.plates[p].mask
        val size = Level.hypot(m.w * m.cell, m.h * m.cell) + r
        var out = 0L
        for (h in 0 until level.holeCount) if (h != pivot && level.dist(h, pivot) < size) out = out or bit(h)
        out
    }

    private fun turn(p: Int, from: Pose, pivot: Int, occ: Long, poses: Array<Pose?>): Pose {
        val plate = level.plates[p]
        val px = level.xs[pivot]; val py = level.ys[pivot]
        val dx = from.x(plate.comX, plate.comY) - px; val dy = from.y(plate.comX, plate.comY) - py
        if (Level.hypot(dx, dy) < 0.25f * r) return from
        val toGo = atan2(dx, dy) // board y points down, so turning by +atan2(dx, dy) brings the weight below the pivot
        if (abs(toGo) < STEP) return from
        val reach = Level.hypot(dx, dy) + plate.radius
        // whatever it already touches doesn't count (inaccurate detection), except what holds it from below
        val screws = bits(occ and nearby(p, pivot)).filter { level.dist(it, pivot) < reach + r && !touches(p, from, it, 0.3f) }.toIntArray()
        val others = poses.indices.filter { q ->
            val b = poses[q]
            val o = level.plates[q]
            q != p && b != null && o.color == plate.color &&
                Level.hypot(b.x(o.comX, o.comY) - px, b.y(o.comX, o.comY) - py) < reach + o.radius && !overlap(p, from, q, b)
        }.toIntArray()
        val sign = if (toGo > 0) 1f else -1f
        fun blocked(pose: Pose) = screws.any { touches(p, pose, it, 0.7f) } || others.any { overlap(p, pose, it, poses[it]!!) }
        // coarse steps first (nothing is thin enough to be jumped over), then the exact place
        var free = 0
        val steps = (abs(toGo) / STEP).toInt()
        while (free < steps) {
            val next = minOf(free + 3, steps)
            if (blocked(from.turned(sign * next * STEP, px, py))) {
                while (free + 1 < next && !blocked(from.turned(sign * (free + 1) * STEP, px, py))) free++
                break
            }
            free = next
        }
        return if (free == 0) from else from.turned(sign * free * STEP, px, py)
    }

    private fun overlap(p: Int, a: Pose, q: Int, b: Pose): Boolean {
        val m = level.plates[p]; val o = level.plates[q]
        if (Level.hypot(a.x(m.comX, m.comY) - b.x(o.comX, o.comY), a.y(m.comX, m.comY) - b.y(o.comX, o.comY)) > m.radius + o.radius) return false
        return pokes(p, a, q, b) || pokes(q, b, p, a)
    }

    private fun pokes(p: Int, a: Pose, q: Int, b: Pose): Boolean {
        val o = level.plates[p].outline; val m = level.plates[q].mask
        for (i in o.indices step 6) {
            val x = a.x(o[i], o[i + 1]); val y = a.y(o[i], o[i + 1])
            if (m.contains(b.invX(x, y), b.invY(x, y))) return true
        }
        return false
    }

    companion object {
        private const val STEP = 0.035f // 2 degrees
        fun bit(i: Int) = 1L shl i
        fun bits(mask: Long): List<Int> {
            val out = ArrayList<Int>(java.lang.Long.bitCount(mask))
            var m = mask
            while (m != 0L) { out.add(java.lang.Long.numberOfTrailingZeros(m)); m = m and (m - 1) }
            return out
        }
    }
}
