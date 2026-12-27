package com.screwbot.core.solver

import com.screwbot.core.solver.Physics.Companion.bit
import com.screwbot.core.solver.Physics.Companion.bits
import java.util.PriorityQueue

/** Finds which screw to move where, by best-first search over [Physics]. */
class Planner(
    private val level: Level,
    /** Boards (places of all screws) better not reached again. */
    private val visited: Set<Long> = emptySet(),
    /** Moves the game didn't accept. */
    private val banned: Set<Move> = emptySet(),
    /** Holes that are free right now; for others the bot has to wait until a plate has swung away. */
    private val visible: Long = -1L,
    /** Experience from earlier games. */
    private val advice: Advice? = null,
    /** Greed: how much a screw that still holds something counts, compared with a move. */
    private val weight: Float = WEIGHT,
    /** Mixes up equally good moves in different ways. */
    private val rnd: kotlin.random.Random? = null,
    /** Remembers what plates do: can be used again for the same level. */
    val physics: Physics = Physics(level),
) {
    interface Advice {
        /** Extra cost of [m] when the screws are in the holes [board]; negative if it has worked. */
        fun cost(board: Long, m: Move): Float
        /** Holes that turned out to be covered on this board. */
        fun shut(board: Long): Long
    }

    class Plan(
        val moves: List<Move>,
        /** States after each move; `states[0]` is the start. */
        val states: List<Physics.State>,
        /** Every plate that is known to be held is gone at the end. */
        val complete: Boolean,
        /** Brings the board closer to being solved; otherwise the moves are just a try. */
        val progress: Boolean,
        val explored: Int,
        val timeMs: Long,
        /** The first move needs a hole that is only free while a plate swings. */
        val snap: Boolean = false,
    )

    private class Node(val s: Physics.State, val g: Float, val f: Float, val held: Int, val plates: Int, val parent: Node?, val move: Move?, val order: Int, val trap: Float = 0f)

    private val goalPlates = level.plates.indices.filter { physics.unresolved and bit(it) == 0L }

    /** Screws that still hold a plate. Each one needs at least one more move. */
    private fun held(s: Physics.State): Long {
        var u = 0L
        for (p in goalPlates) if (s.poses[p] != null) u = u or s.pins[p]
        return u
    }

    /** Screws to move at least: a plate that lies on something needs one more. */
    private fun todo(s: Physics.State) = java.lang.Long.bitCount(held(s)) + goalPlates.count { physics.isCaught(s, it) }

    fun solve(budgetMs: Long = 600, now: () -> Long = { System.nanoTime() / 1_000_000 }): Plan {
        val p = search(budgetMs, false, now)
        // holes that are only free for a moment are for when nothing else helps
        return if (p.progress || snapHoles == 0L) p else search(budgetMs, true, now).takeIf { it.progress } ?: p
    }

    private fun search(budgetMs: Long, swing: Boolean, now: () -> Long): Plan {
        val t0 = now()
        var count = 0
        var polled = 0
        val queue = PriorityQueue<Node>(compareBy<Node> { it.f }.thenByDescending { it.order })
        val seen = HashSet<Long>()
        val root = Node(physics.start, 0f, 0f, todo(physics.start), goalPlates.size, null, null, 0)
        var best = root
        var other: Node? = null // to try something new when no progress is possible
        var otherRoom = -1
        queue.add(root); seen.add(key(root.s))
        while (queue.isNotEmpty()) {
            val n = queue.poll()!!
            if (n.held == 0 && n.plates == 0) { best = n; break }
            if (better(n, best)) best = n
            if (n.move != null && n.s.occupied !in visited) {
                val room = java.lang.Long.bitCount(physics.open(n.s))
                if (room > otherRoom) { otherRoom = room; other = n }
            }
            if (++polled and 15 == 0 && now() - t0 > budgetMs) break
            val snaps = if (swing && n.parent == null) snaps() else emptyList()
            for (m in moves(n.s) + snaps) {
                val x = expand(n, m, seen, swing, count + 1) ?: continue
                count++
                queue.add(x)
            }
        }
        return plan(if (best === root) other ?: root else best, best.held == 0 && best.plates == 0, best !== root, count, now() - t0, swing)
    }

    /** The board after [m], or null if it is impossible or known already. */
    private fun expand(n: Node, m: Move, seen: HashSet<Long>, swing: Boolean, order: Int): Node? {
        if (m in banned) return null
        val snap = swing && n.parent == null && snapHoles and bit(m.to) != 0L
        val s = (if (snap) physics.snap(m) else physics.apply(n.s, m)) ?: return null
        if (!seen.add(key(s))) return null
        val plates = goalPlates.count { s.poses[it] != null }
        val held = todo(s)
        var g = n.g + 1f + cost(n.s, m) + (advice?.cost(n.s.occupied, m) ?: 0f)
        if (s.occupied in visited) g += 4f
        if (physics.risky(n.s, s)) g += CATCH
        if (snap) g += SNAP
        if (n.parent == null && visible and bit(m.to) == 0L) g += 1.5f
        // hidden plates may get in the way of holes, so don't use up all of them
        var trap = 0f
        if (plates > 0) {
            val open = free(s)
            when (java.lang.Long.bitCount(open)) { 0 -> g += 2f * ROOM; 1 -> g += 0.7f * ROOM; 2 -> g += 0.2f * ROOM }
            // and don't rely on guesses about loose plates alone
            when (java.lang.Long.bitCount(physics.certain(s, open))) { 0 -> { g += RISK; trap = if (open == 0L) NO_WAY_OUT else 0.3f * NO_WAY_OUT }; 1 -> g += 0.3f * RISK }
        }
        val loose = goalPlates.count { physics.isLoose(s, it) }
        return Node(s, g, g + (rnd?.nextFloat() ?: 0f) * 0.6f + weight * held + PER_PLATE * plates + LOOSE * loose, held, plates, n, m, order, trap)
    }

    /**
     * Looks at all boards after one move, then at those after two, … and keeps the [width] best ones each time. Finds ways
     * through levels where [solve] gets lost in the many orders of the first moves. Null if there is none.
     */
    fun dive(width: Int, stop: () -> Boolean): Plan? {
        val t0 = System.nanoTime() / 1_000_000
        val seen = HashSet<Long>()
        var layer = listOf(Node(physics.start, 0f, 0f, todo(physics.start), goalPlates.size, null, null, 0))
        var count = 0
        while (layer.isNotEmpty()) {
            val next = ArrayList<Node>()
            for (n in layer) for (m in moves(n.s)) {
                if (stop()) return null
                val x = expand(n, m, seen, false, ++count) ?: continue
                if (x.held == 0 && x.plates == 0) return plan(x, true, true, count, System.nanoTime() / 1_000_000 - t0, false)
                next.add(x)
            }
            next.sortBy { it.f }
            layer = next.take(width)
        }
        return null
    }

    private fun plan(end: Node, complete: Boolean, progress: Boolean, count: Int, ms: Long, swing: Boolean): Plan {
        val moves = ArrayList<Move>(); val states = ArrayList<Physics.State>()
        var n: Node? = end
        while (n != null) { states.add(0, n.s); n.move?.let { moves.add(0, it) }; n = n.parent }
        return Plan(moves, states, complete, progress, count, ms, moves.firstOrNull()?.let { swing && snapHoles and bit(it.to) != 0L } ?: false)
    }

    private fun better(a: Node, b: Node): Boolean {
        if (a === b || a.move == null) return false
        // getting rid of a plate isn't worth it if that uses up the last hole
        val x = a.plates + a.held + a.trap; val y = b.plates + b.held + b.trap
        if (x != y) return x < y
        return a.g < b.g
    }

    /** Extra cost for targets that a swinging plate passes over: the hole is blocked now and then. */
    private fun cost(s: Physics.State, m: Move): Float {
        var c = 0f
        for (p in goalPlates) if (physics.isLoose(s, p) && physics.sweeps(s, p, m.to)) c += 0.3f
        return minOf(c, 0.6f) + 0.0005f * level.dist(m.from, m.to) / level.r
    }

    private fun free(s: Physics.State) = physics.open(s) and (if (s === physics.start) 0L else advice?.shut(s.occupied) ?: 0L).inv()

    private fun moves(s: Physics.State): List<Move> {
        val open = free(s)
        if (open == 0L) return emptyList()
        // holes that no plate is or can get in front of are all the same: only the nearest one is tried
        val under = physics.under(s)
        var holding = open and under
        for (h in bits(open and under.inv())) for (p in s.poses.indices) {
            val pose = s.poses[p] ?: continue
            val c = level.plates[p]
            if (Level.hypot(pose.x(c.comX, c.comY) - level.xs[h], pose.y(c.comX, c.comY) - level.ys[h]) < 7 * level.r) { holding = holding or bit(h); break }
        }
        val free = open and holding.inv()
        val held = held(s)
        val out = ArrayList<Move>()
        for (from in bits(s.occupied)) {
            val holds = held and bit(from) != 0L
            if (!holds && !supports(s, from)) continue
            bits(free).minByOrNull { level.dist(from, it) }?.let { out.add(Move(from, it)) }
            for (to in bits(holding)) out.add(Move(from, to))
        }
        return out
    }

    /** Holes that are free at this moment, but won't be when the plates have come to rest. */
    private val snapHoles = if (visible == -1L) 0L else visible and (physics.open(physics.start) or level.occupied or level.closed).inv()

    private fun snaps(): List<Move> {
        val held = held(physics.start)
        return bits(snapHoles).flatMap { to -> bits(level.occupied).filter { held and bit(it) != 0L || supports(physics.start, it) }.map { Move(it, to) } }
    }

    /** A screw that holds nothing is only worth moving if a loose plate may lie on it. */
    private fun supports(s: Physics.State, h: Int) = goalPlates.any { physics.isLoose(s, it) && physics.sweeps(s, it, h) }

    private fun key(s: Physics.State): Long {
        var k = s.occupied * -7046029254386353131L
        for (p in s.poses.indices) {
            val pose = s.poses[p]
            k = (k xor (if (pose == null) 97L else 1000L + Math.round(pose.a * 14) + (if (s.pins[p] == 0L) Math.round(pose.ty / 8) * 1000L else 0L))) * 1099511628211L
            k = k xor (k ushr 29)
        }
        return k
    }

    companion object {
        // Measured on level 13: greedy settings need ~50x fewer steps than 1.6 / 0 / 1 for plans of the same length.
        private const val WEIGHT = 3f
        private const val PER_PLATE = 0.7f
        private const val ROOM = 0.5f
        // Measured on levels 13 and 15 at several resolutions with lost taps, and on 40 random levels.
        /** No hole is left that is free for sure. */
        private const val RISK = 4f
        /** The same, when choosing between incomplete plans. */
        private const val NO_WAY_OUT = 12f
        /** A falling plate may get caught. */
        private const val CATCH = 0.4f
        private const val LOOSE = 0.15f
        /** The hole may be covered again when the screw arrives. */
        private const val SNAP = 1.5f
    }
}
