package com.screwbot.core.bot

import com.screwbot.core.solver.Level
import com.screwbot.core.solver.Mask
import com.screwbot.core.solver.Move
import com.screwbot.core.solver.Physics
import com.screwbot.core.solver.Physics.Companion.bit
import com.screwbot.core.solver.Plate
import com.screwbot.core.solver.Planner
import com.screwbot.core.solver.Pose
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.random.Random

/**
 * The start of a level, put together from everything seen of it: plates that are below others in the first picture come
 * to light later, and as long as none of its screws has been moved, a plate is where it was in the beginning.
 */
class Blueprint {
    /** [pins]: screws known to hold it. Coordinates are relative to the panel. */
    class Part(val plate: Plate, val pins: Long, val visible: Int)

    private var parts = ArrayList<Part>()
    val size get() = parts.size
    /** Radius of the screws. */
    var r = 0f; private set
    fun plates() = parts.map { it.plate }

    /** @param moved screws that are not where they were in the beginning (their old holes) */
    fun add(level: Level, left: Int, top: Int, moved: Long) {
        r = level.r
        val ph = Physics(level)
        for ((k, p) in level.plates.withIndex()) {
            val pins = ph.start.pins[k]
            if (pins and moved != 0L || pins == 0L || moved != 0L && java.lang.Long.bitCount(pins) < 2) continue
            // a plate that has lost a screw may have swung
            if (moved != 0L && level.still and bit(k) == 0L) continue
            val m = p.mask
            val q = Plate(p.color, Mask(m.x0 - left, m.y0 - top, m.cell, m.w, m.h, m.bits), p.holes.map { floatArrayOf(it[0] - left, it[1] - top) })
            put(Part(q, pins, p.visible), moved)
        }
    }

    /** Plates of one color never overlap: of two that do, the one that was seen better is right. */
    private fun put(p: Part, moved: Long) {
        val same = parts.filter { it.plate.color == p.plate.color && overlap(it.plate, p.plate) }
        // this one has lost its screws: it is not where it was
        if (same.any { it.pins and moved != 0L && java.lang.Long.bitCount(it.pins and moved.inv()) < 2 }) return
        if (same.any { it.visible > p.visible || it.visible == p.visible && it.plate.cells >= p.plate.cells }) return
        // nothing new to be seen, only joined differently
        if (same.size > 1 && same.sumOf { it.visible } > 0.85f * p.visible) return
        parts.removeAll(same.toSet()); parts.add(p)
    }

    private fun overlap(a: Plate, b: Plate): Boolean {
        val m = a.mask; var n = 0
        for (j in 0 until m.h) for (i in 0 until m.w) if (m.at(i, j) && b.mask.contains(m.x0 + (i + .5f) * m.cell, m.y0 + (j + .5f) * m.cell)) n++
        return n > 0.08f * minOf(a.cells, b.cells)
    }
}

/**
 * Plays a level again and again in a simulation until it finds a way that works most of the time, although no two games
 * are quite the same: it plans, tries the plan, notes where it failed and plans again. No restarts of the real game needed.
 *
 * @param real what was learned in real games
 */
class Rehearsal(private val xs: FloatArray, private val ys: FloatArray, private val r: Float, private val start: Long, private val plates: List<Plate>, private val real: Planner.Advice?) {
    /** @param share how many of the last simulated games were won with it */
    class Way(val steps: List<Memory.Step>, val share: Float)

    private val through = plates.map { p -> xs.indices.filter { p.field.at(xs[it], ys[it]) > 0f } }
    private val level: Level
    /** Games played and plans made so far. */
    val games = AtomicInteger()
    val plans = AtomicInteger()

    init {
        for ((p, t) in plates.zip(through)) for (h in t) if (p.holes.none { Level.hypot(it[0] - xs[h], it[1] - ys[h]) < 0.3f * r }) p.holes.add(floatArrayOf(xs[h], ys[h]))
        level = Level(xs, ys, r, start, plates)
    }

    /** The planner asks the simulation what becomes of a falling plate: it may get caught on something. */
    private fun fall(p: Int, from: Pose, occupied: Long, poses: Array<Pose?>): Pose? {
        val near = poses.indices.filter { it == p || poses[it] != null && plates[it].color == plates[p].color }
        val w = World(xs, ys, r, near.map { plates[it] }, near.map { emptyList() }, Physics.bits(occupied), quick = true, damping = 2f)
        for ((k, q) in near.withIndex()) w.put(k, if (q == p) from else poses[q]!!, q != p)
        w.settle(4000)
        return w.pose(near.indexOf(p))
    }

    /** What went wrong in the simulation, on top of what is known from real games. */
    private inner class Notes : Planner.Advice {
        val sim = Memory.Level(0, 0, start, emptySet())
        override fun cost(board: Long, m: Move) = sim.cost(board, m) + (real?.cost(board, m) ?: 0f)
        override fun shut(board: Long) = sim.shut(board) or (real?.shut(board) ?: 0L)
    }

    /** Looks for a way for at most [budgetMs] with [threads] threads. [progress] is called several times a second and may throw to cancel. */
    suspend fun run(budgetMs: Long, threads: Int = 3, progress: suspend () -> Unit = {}): Way? {
        val end = System.nanoTime() / 1_000_000 + budgetMs
        val found = AtomicBoolean()
        var best: Way? = null
        val over = { found.get() || System.nanoTime() / 1_000_000 > end }
        val all = (0 until threads).map { t -> thread(isDaemon = true, priority = Thread.NORM_PRIORITY - 1) {
            val rnd = Random(t + 1); val notes = Notes(); var physics = Physics(level, ::fall)
            var width = WIDTHS[t % WIDTHS.size]; var tries = 0
            while (!over()) {
                if (physics.memorySize > MAX_CACHE) physics = Physics(level, ::fall) // phones have little memory
                val plan = Planner(level, advice = notes, rnd = Random(rnd.nextInt()), physics = physics).dive(width, over)
                plans.incrementAndGet()
                if (plan == null) { width = minOf(2 * width, WIDEST); if (++tries > 6) break; continue }
                tries = 0
                val way = test(plan, notes, rnd, over) ?: continue
                synchronized(this) { if (way.share > (best?.share ?: 0f)) best = way }
                if (way.share >= GOOD) found.set(true)
            }
        } }
        try { while (all.any { it.isAlive }) { progress(); Thread.sleep(100) } } finally { found.set(true) }
        return best
    }

    /** Plays the plan several times, always a little different. */
    private fun test(plan: Planner.Plan, notes: Notes, rnd: Random, over: () -> Boolean): Way? {
        var won = 0; var way: List<Memory.Step>? = null
        for (k in 1..TESTS) {
            if (over()) return null
            val steps = game(plan.moves, notes, Random(rnd.nextInt()), k == 1)
            if (steps != null) { won++; if (way == null) way = steps }
            if (won + TESTS - k < TESTS / 3) break
        }
        return way?.let { Way(it, won / TESTS.toFloat()) }
    }

    /** One simulated game; null if it was lost. The [first] one of a plan is a rough one that takes less time. */
    private fun game(moves: List<Move>, notes: Notes, rnd: Random, first: Boolean): List<Memory.Step>? {
        games.incrementAndGet()
        val w = World(xs, ys, r, plates, through, Physics.bits(start), rnd, 0.72f + 0.2f * rnd.nextFloat(), if (first) 3f else World.DAMPING * (0.7f + 0.6f * rnd.nextFloat()), first,
            // the real game accepts holes covered by 0.09 and refuses 0.16 radii, see BoardDetector.rim
            Physics.HOLE - 0.09f - 0.07f * rnd.nextFloat())
        for (b in w.bodies) if (b.pins.size < 2) b.asleep = true
        val steps = ArrayList<Memory.Step>()
        var board = start; var gap = 0
        for (m in moves) {
            var t = 0
            // the bot looks a few times when the hole is covered
            while (!w.free(m.to) && t++ < 8) { w.advance(330); gap += 330 }
            if (!w.free(m.to)) { notes.sim.covered(board, m.to); notes.sim.learn(steps, false); return null }
            steps.add(Memory.Step(board, m, false, gap, w.bodies.count { it.alive }))
            board = steps.last().after
            w.move(m.from, m.to)
            w.advance(FLIGHT + rnd.nextLong(0, 100))
            gap = FLIGHT.toInt() + w.settle(2000).toInt()
        }
        w.settle(4000)
        if (w.bodies.none { it.alive }) return steps
        notes.sim.learn(steps, false)
        return null
    }

    companion object {
        private const val TESTS = 8
        /** Share of won tests that is good enough to stop looking for something better. */
        private const val GOOD = 0.8f
        private val WIDTHS = intArrayOf(20, 60, 40, 120)
        private const val MAX_CACHE = 60_000
        private const val WIDEST = 300
        /** From tapping a screw to the next picture. */
        private const val FLIGHT = 350L
    }
}
