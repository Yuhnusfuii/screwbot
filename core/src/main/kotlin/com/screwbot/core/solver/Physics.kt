package com.screwbot.core.solver

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin

/**
 * What happens to the plates when screws move. Rules seen in the game:
 *  - a plate held by two or more screws doesn't move, one screw = it swings down around it, none = it falls down,
 *    and may get caught by whatever is in its way
 *  - it is stopped by screws that don't go through it and by other plates of its color (= its layer)
 *  - plates of other colors pass over/under it
 */
class Physics(private val level: Level,
    /** Says where a plate comes to rest that nothing holds, or null if it falls out of the board; otherwise it is estimated. */
    private val faller: ((p: Int, from: Pose, occupied: Long, poses: Array<Pose?>) -> Pose?)? = null) {
    private val r = level.r
    private val all = if (level.holeCount >= 64) -1L else (1L shl level.holeCount) - 1
    private val rim = FloatArray(16) { k -> val a = (k / 2) * PI.toFloat() / 4; if (k % 2 == 0) cos(a) else sin(a) }

    /** Number of remembered movements. */
    val memorySize get() = swings.size + places.size + falls.size
    private val swings = HashMap<Long, Pose>()
    private val places = HashMap<Long, Pose>()
    private val falls = HashMap<Long, Pose?>()
    private val near = HashMap<Int, Long>()
    private var poseCount = 0
    private var ready = false

    /** No pins but a pose: the plate lies on something. */
    class State(val occupied: Long, val poses: Array<Pose?>, val pins: LongArray)

    /** Plates that nothing is known to hold (mostly hidden under others). They block holes but aren't a goal. */
    val unresolved: Long

    val start: State

    /** The plates where they were seen, maybe in the middle of a swing. */
    private val asSeen: State

    init {
        val n = level.plates.size
        val pins = LongArray(n)
        var unknown = 0L
        val poses = Array<Pose?>(n) { known(it, Pose(0f, 0f, 0f)) }
        for (p in 0 until n) {
            for (h in bits(level.occupied)) if (touches(p, poses[p]!!, h, 0f)) pins[p] = pins[p] or bit(h)
            if (pins[p] == 0L) {
                // no screw through it: something below it holds it, or only a corner of it is visible
                val to = if (level.plates[p].cells * level.plates[p].mask.cell * level.plates[p].mask.cell > 8 * r * r) drop(p, poses[p]!!, level.occupied, poses) else null
                val big = level.plates[p].cells * level.plates[p].mask.cell * level.plates[p].mask.cell > 8 * r * r
                if (to == null || far(p, poses[p]!!, to)) { if (!big || !supported(p, poses[p]!!, poses)) unknown = unknown or bit(p) }
            }
        }
        unresolved = unknown
        asSeen = State(level.occupied, poses.copyOf(), pins)
        val s = State(level.occupied, poses, pins)
        settle(s.poses, pins, level.occupied)
        start = s
        ready = true
    }

    /** Screws and plates of its color that a motionless plate touches: it stays as long as they do. */
    private val propScrews by lazy { LongArray(level.plates.size) { p -> bits(level.occupied).filter { h -> start.poses[p]?.let { touches(p, it, h, 1.7f) } ?: false }.fold(0L) { m, h -> m or bit(h) } } }
    private val propPlates by lazy { LongArray(level.plates.size) { p -> level.plates.indices.filter { it != p && level.plates[it].color == level.plates[p].color && start.poses[p] != null && start.poses[it] != null && touching(p, start.poses[p]!!, it, start.poses[it]!!) }.fold(0L) { m, q -> m or bit(q) } } }

    private fun supported(p: Int, a: Pose, poses: Array<Pose?>) = level.still and bit(p) != 0L &&
        (bits(level.occupied).any { touches(p, a, it, 1.4f) } || level.plates.indices.any { it != p && level.plates[it].color == level.plates[p].color && touching(p, a, it, poses[it]!!) })

    private fun touching(p: Int, a: Pose, q: Int, b: Pose): Boolean {
        val o = level.plates[p].outline; val f = level.plates[q].field
        for (i in o.indices step 6) if (f.at(b.invX(a.x(o[i], o[i + 1]), a.y(o[i], o[i + 1])), b.invY(a.x(o[i], o[i + 1]), a.y(o[i], o[i + 1]))) > -0.5f * r) return true
        return false
    }

    /** What was seen is worth more than what is calculated: a plate lies still until something around it changes. */
    private fun stays(p: Int, pins: LongArray, occ: Long, poses: Array<Pose?>): Boolean {
        if (level.still and bit(p) == 0L || !ready) return level.still and bit(p) != 0L
        return poses[p] === start.poses[p] && pins[p] == start.pins[p] && propScrews[p] and occ.inv() == 0L && bits(propPlates[p]).all { poses[it] === start.poses[it] }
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
        val x = pose.invX(level.xs[h], level.ys[h]); val y = pose.invY(level.xs[h], level.ys[h])
        if (level.plates[p].field.at(x, y) <= -HOLE * r) return true
        return level.plates[p].holes.any { Level.hypot(it[0] - x, it[1] - y) < 0.2f * r }
    }

    /** Works out once which holes plate [p] covers in [pose]. */
    private fun known(p: Int, pose: Pose): Pose {
        if (pose.id >= 0) return pose
        pose.id = poseCount++
        for (h in 0 until level.holeCount) {
            if (touches(p, pose, h, 0f)) pose.over = pose.over or bit(h)
            if (!lets(p, pose, h)) pose.closes = pose.closes or bit(h)
            if (touches(p, pose, h, 1f)) pose.close = pose.close or bit(h)
        }
        return pose
    }

    /** Holes a screw can be put into right now. */
    fun open(s: State): Long {
        var shut = s.occupied or level.closed or all.inv()
        for (p in s.poses.indices) s.poses[p]?.let {
            val k = known(p, it)
            // the slightest turn closes a hole, and where exactly a loose plate comes to rest is a guess
            shut = shut or if (isLoose(s, p) && !(k === start0(p) && isLoose(start, p))) k.close else k.closes
        }
        return shut.inv()
    }

    private fun start0(p: Int) = start.poses[p]

    /** Holes of [open] that no loose plate can get in front of. */
    fun certain(s: State, open: Long): Long {
        var sure = open
        for (p in s.poses.indices) if (isLoose(s, p)) for (h in bits(sure)) if (sweeps(s, p, h)) sure = sure and bit(h).inv()
        return sure
    }

    /** Holes under any plate. */
    fun under(s: State): Long {
        var u = 0L
        for (p in s.poses.indices) s.poses[p]?.let { u = u or known(p, it).over }
        return u
    }

    fun isLoose(s: State, p: Int) = s.poses[p] != null && unresolved and bit(p) == 0L && java.lang.Long.bitCount(s.pins[p]) <= 1

    /** Plates that [m] lets fall although screws below might catch them. */
    fun risky(s: State, next: State): Boolean = s.poses.indices.any { p ->
        s.poses[p] != null && next.poses[p] == null && bits(next.occupied).any { below(p, it) && level.ys[it] > level.plates[p].comY && abs(level.xs[it] - level.plates[p].comX) < 0.5f * level.plates[p].mask.w * level.plates[p].mask.cell + r }
    }

    fun covers(s: State, p: Int, holes: Long) = s.poses[p]?.let { known(p, it).over and holes != 0L } ?: false

    fun color(p: Int) = level.plates[p].color

    fun isCaught(s: State, p: Int) = isLoose(s, p) && s.pins[p] == 0L

    /** Is the screw in [h] what a caught plate [p] lies on? */
    fun carries(s: State, p: Int, h: Int) = touches(p, s.poses[p]!!, h, 1.3f)

    private fun far(p: Int, a: Pose, b: Pose): Boolean {
        val c = level.plates[p]
        return abs(a.a - b.a) > 0.25f || Level.hypot(a.x(c.comX, c.comY) - b.x(c.comX, c.comY), a.y(c.comX, c.comY) - b.y(c.comX, c.comY)) > 1.2f * r
    }

    /** Could loose plate [p] pass over hole [h] while it swings? */
    fun sweeps(s: State, p: Int, h: Int): Boolean {
        val pose = s.poses[p] ?: return false
        if (s.pins[p] == 0L) {
            val c = level.plates[p]
            return Level.hypot(pose.x(c.comX, c.comY) - level.xs[h], pose.y(c.comX, c.comY) - level.ys[h]) < c.radius + 2 * r
        }
        val pivot = java.lang.Long.numberOfTrailingZeros(s.pins[p])
        return level.dist(pivot, h) < reach(p, pose, pivot) + r
    }

    /** Is hole [h] in the way of plate [p] when it falls down? */
    fun below(p: Int, h: Int): Boolean {
        val m = level.plates[p].mask
        val margin = 3 * r
        return level.xs[h] > m.x0 - margin && level.xs[h] < m.x0 + m.w * m.cell + margin && level.ys[h] > m.y0 - margin
    }

    private val reaches = HashMap<Int, Float>()

    private fun reach(p: Int, pose: Pose, pivot: Int): Float = reaches.getOrPut(known(p, pose).id * 64 + pivot) { farthest(p, pose, pivot) }

    private fun farthest(p: Int, pose: Pose, pivot: Int): Float {
        val x = pose.invX(level.xs[pivot], level.ys[pivot]); val y = pose.invY(level.xs[pivot], level.ys[pivot])
        val o = level.plates[p].outline
        var best = 0f
        for (i in o.indices step 2) best = maxOf(best, Level.hypot(o[i] - x, o[i + 1] - y))
        return best
    }

    /** Result of [m] if it is made right now, while a swinging plate leaves the hole free: the screw stops the plate. */
    fun snap(m: Move): State? = apply(asSeen, m)

    /** Result of [m], or null if it can't work (or only by luck). [m].to must be in [open]. */
    fun apply(s: State, m: Move): State? {
        val f = bit(m.from); val t = bit(m.to)
        val occ = (s.occupied and f.inv()) or t
        val poses = s.poses.copyOf()
        val pins = s.pins.copyOf()
        for (p in poses.indices) {
            val pose = poses[p] ?: continue
            if (unresolved and bit(p) != 0L) continue
            val had = pins[p] and f != 0L
            pins[p] = pins[p] and f.inv()
            val left = java.lang.Long.bitCount(pins[p])
            val into = known(p, pose).over and t != 0L
            // the plate starts moving before the screw arrives
            if (had && left < 2 && into) return null
            if (into) pins[p] = pins[p] or t
        }
        settle(poses, pins, occ)
        return State(occ, poses, pins)
    }

    private fun settle(poses: Array<Pose?>, pins: LongArray, occ: Long) {
        // a plate can lie on another one that moves too, hence several rounds
        for (round in 0 until 4) {
            var moved = false
            for (p in poses.indices) {
                val pose = poses[p] ?: continue
                if (unresolved and bit(p) != 0L || java.lang.Long.bitCount(pins[p]) > 1 || stays(p, pins, occ, poses)) continue
                val next = if (pins[p] == 0L) fall(p, pose, occ, poses) else swing(p, pose, java.lang.Long.numberOfTrailingZeros(pins[p]), occ, poses)
                if (next !== pose) { poses[p] = next; moved = true }
            }
            if (!moved) break
        }
    }

    /** [turn], remembered: the same situations come up in many branches of a search. */
    private fun swing(p: Int, from: Pose, pivot: Int, occ: Long, poses: Array<Pose?>): Pose {
        return swings.getOrPut(situation(p * 64L + pivot, p, from, occ and nearby(p, pivot), poses)) { shared(p, turn(p, from, pivot, occ, poses)) }
    }

    private fun mix(k: Long, v: Long) = ((k xor v) * -7046029254386353131L).let { it xor (it ushr 32) }

    private fun situation(seed: Long, p: Int, from: Pose, occ: Long, poses: Array<Pose?>): Long {
        var key = mix(mix(seed, known(p, from).id.toLong()), occ)
        for (q in poses.indices) if (q != p && level.plates[q].color == level.plates[p].color) key = mix(key, poses[q]?.let { known(q, it).id.toLong() } ?: -7L)
        return key
    }

    /** The same place reached in another way is the same pose: makes the caches much more useful. */
    private fun shared(p: Int, to: Pose): Pose =
        if (to.id >= 0) to else places.getOrPut(((p * 1000L + Math.round(to.a * 60) + 500) * 10_000L + Math.round(to.tx / 2) + 5000) * 10_000L + Math.round(to.ty / 2) + 5000) { known(p, to) }

    /** [drop], remembered. */
    private fun fall(p: Int, from: Pose, occ: Long, poses: Array<Pose?>): Pose? {
        val key = situation(p * 64L + 77_777L, p, from, occ, poses)
        if (falls.containsKey(key)) return falls[key]
        val to = if (faller != null) faller.invoke(p, from, occ, poses) else drop(p, from, occ, poses)
        return (if (to == null) null else if (!far(p, from, to) && abs(from.a - to.a) < 0.05f) from else shared(p, to)).also { falls[key] = it }
    }

    /**
     * Where plate [p] ends up when nothing holds it, or null if it falls out of the board. It sinks slowly and slides
     * and tips over whatever it meets; the momentum of the real one is unknown, so this is a guess that the next
     * screenshot has to confirm.
     */
    private fun drop(p: Int, from: Pose, occ: Long, poses: Array<Pose?>): Pose? {
        val plate = level.plates[p]
        val screws = bits(occ).toIntArray()
        val others = poses.indices.filter { it != p && poses[it] != null && level.plates[it].color == plate.color }.toIntArray()
        var bottom = -1e9f
        for (h in screws) bottom = maxOf(bottom, level.ys[h] + r)
        for (q in others) bottom = maxOf(bottom, poses[q]!!.y(level.plates[q].comX, level.plates[q].comY) + level.plates[q].radius)
        var x = from.x(plate.comX, plate.comY); var y = from.y(plate.comX, plate.comY); var a = from.a
        fun pose() = Pose(a, x - (cos(a) * plate.comX - sin(a) * plate.comY), y - (sin(a) * plate.comX + cos(a) * plate.comY))
        val push = Push()
        // what it overlaps from the beginning is an inaccuracy of the detection
        val slackS = FloatArray(screws.size) { screwDepth(p, from, screws[it], push) }.also { for (i in it.indices) it[i] = maxOf(it[i], 0f) }
        val slackP = FloatArray(others.size) { plateDepth(p, from, others[it], poses[others[it]]!!, push) }.also { for (i in it.indices) it[i] = maxOf(it[i], 0f) }
        var touched = false
        fun solve() {
            touched = false
            for (round in 0 until 4) {
                var worst = 0.05f
                fun apply(depth: Float) {
                    if (depth <= 0.05f) return
                    touched = true
                    worst = maxOf(worst, depth)
                    val arm = (push.x - x) * push.ny - (push.y - y) * push.nx
                    val l = minOf(depth, 6f) / (1f + arm * arm / plate.gyration)
                    x += push.nx * l; y += push.ny * l; a += arm * l / plate.gyration
                }
                for (i in screws.indices) if (Level.hypot(level.xs[screws[i]] - x, level.ys[screws[i]] - y) < plate.radius + r) apply(screwDepth(p, pose(), screws[i], push) - slackS[i])
                for (i in others.indices) apply(plateDepth(p, pose(), others[i], poses[others[i]]!!, push) - slackP[i])
                if (worst <= 0.05f) return
            }
        }
        /** Sinks until it lies still (true) or is out of reach (false). */
        fun sink(): Boolean {
            var px = x; var py = y; var pa = a
            for (k in 1..MAX_STEPS) {
                if (y - plate.radius > bottom) return false
                y += if (touched) 2.5f else 5f
                solve()
                if (k % 12 == 0) {
                    if (Level.hypot(x - px, y - py) < 1.2f && abs(a - pa) * plate.radius < 1.5f) return true
                    px = x; py = y; pa = a
                }
            }
            return true
        }
        // nothing in its way at all
        if (others.isEmpty() && screws.none { Level.hypot(level.xs[it] - x, 0f) < plate.radius + r && level.ys[it] > y - plate.radius }) return null
        if (!sink()) return null
        // standing on its tip? The slightest push decides
        for (nudge in floatArrayOf(0.06f, -0.12f)) { a += nudge; if (!sink()) return null }
        return pose()
    }

    /** A contact: point on the board and the direction in which the plate has to go. */
    private class Push { var x = 0f; var y = 0f; var nx = 0f; var ny = 0f }

    private fun screwDepth(p: Int, a: Pose, h: Int, out: Push): Float {
        val f = level.plates[p].field
        val x = a.invX(level.xs[h], level.ys[h]); val y = a.invY(level.xs[h], level.ys[h])
        val depth = f.at(x, y) + CONTACT * r
        if (depth > 0f) {
            // away from the screw = towards smaller values of the field, seen from the plate
            val gx = f.at(x + 1.5f, y) - f.at(x - 1.5f, y); val gy = f.at(x, y + 1.5f) - f.at(x, y - 1.5f)
            val n = maxOf(Level.hypot(gx, gy), 1e-4f)
            out.nx = a.dirX(gx / n, gy / n); out.ny = a.dirY(gx / n, gy / n)
            out.x = level.xs[h]; out.y = level.ys[h]
        }
        return depth
    }

    private fun plateDepth(p: Int, a: Pose, q: Int, b: Pose, out: Push): Float {
        val m = level.plates[p]; val o = level.plates[q]
        if (Level.hypot(a.x(m.comX, m.comY) - b.x(o.comX, o.comY), a.y(m.comX, m.comY) - b.y(o.comX, o.comY)) > m.radius + o.radius) return 0f
        var best = 0f
        fun probe(t: Plate, tp: Pose, s: Plate, sp: Pose, sign: Float) {
            // corners of t inside s
            // only points that are near the other plate at all
            val cx = sp.x(s.comX, s.comY); val cy = sp.y(s.comX, s.comY)
            for (i in t.outline.indices step 8) {
                val x = tp.x(t.outline[i], t.outline[i + 1]); val y = tp.y(t.outline[i], t.outline[i + 1])
                if (abs(x - cx) > s.radius || abs(y - cy) > s.radius) continue
                val u = sp.invX(x, y); val v = sp.invY(x, y)
                val d = s.field.at(u, v)
                if (d <= best) continue
                best = d
                val gx = s.field.at(u + 1.5f, v) - s.field.at(u - 1.5f, v); val gy = s.field.at(u, v + 1.5f) - s.field.at(u, v - 1.5f)
                val n = maxOf(Level.hypot(gx, gy), 1e-4f)
                out.nx = -sign * sp.dirX(gx / n, gy / n); out.ny = -sign * sp.dirY(gx / n, gy / n)
                out.x = x; out.y = y
            }
        }
        probe(m, a, o, b, 1f); probe(o, b, m, a, -1f)
        return best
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
        fun depth(pose: Pose, h: Int) = plate.field.at(pose.invX(level.xs[h], level.ys[h]), pose.invY(level.xs[h], level.ys[h]))
        // a screw that is closer from the beginning only stops it when it gets even closer
        val limits = FloatArray(screws.size) { maxOf((0.1f - CONTACT) * r, depth(from, screws[it]) + 0.15f * r) }
        fun blocked(pose: Pose) = screws.indices.any { depth(pose, screws[it]) > limits[it] } || others.any { overlap(p, pose, it, poses[it]!!) }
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
        /** Radius of a hole of the board, in screw radii: a plate that reaches into it closes it. */
        const val HOLE = 0.87f
        /** Distance from the edge of a plate (as detected) at which a screw stops it, in screw radii. */
        private const val CONTACT = 0.8f
        private const val STEP = 0.035f // 2 degrees
        private const val MAX_STEPS = 600
        fun bit(i: Int) = 1L shl i
        fun bits(mask: Long): List<Int> {
            val out = ArrayList<Int>(java.lang.Long.bitCount(mask))
            var m = mask
            while (m != 0L) { out.add(java.lang.Long.numberOfTrailingZeros(m)); m = m and (m - 1) }
            return out
        }
    }
}
