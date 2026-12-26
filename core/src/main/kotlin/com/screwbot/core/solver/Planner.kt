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
) {
    val physics = Physics(level)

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
    )

    private class Node(val s: Physics.State, val g: Float, val f: Float, val held: Int, val plates: Int, val parent: Node?, val move: Move?, val order: Int)

    private val goalPlates = level.plates.indices.filter { physics.unresolved and bit(it) == 0L }

    /** Screws that still hold a plate. Each one needs at least one more move. */
    private fun held(s: Physics.State): Long {
        var u = 0L
        for (p in goalPlates) if (s.poses[p] != null) u = u or s.pins[p]
        return u
    }

    fun solve(budgetMs: Long = 600, now: () -> Long = { System.nanoTime() / 1_000_000 }): Plan {
        val t0 = now()
        var count = 0
        var polled = 0
        val queue = PriorityQueue<Node>(compareBy<Node> { it.f }.thenByDescending { it.order })
        val seen = HashSet<Long>()
        val root = Node(physics.start, 0f, 0f, java.lang.Long.bitCount(held(physics.start)), goalPlates.size, null, null, 0)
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
            for (m in moves(n.s)) {
                if (m in banned) continue
                val s = physics.apply(n.s, m) ?: continue
                if (!seen.add(key(s))) continue
                count++
                val plates = goalPlates.count { s.poses[it] != null }
                val held = java.lang.Long.bitCount(held(s))
                var g = n.g + 1f + cost(n.s, m)
                if (s.occupied in visited) g += 4f
                if (n.parent == null && visible and bit(m.to) == 0L) g += 1.5f
                // hidden plates may get in the way of holes, so don't use up all of them
                if (plates > 0) when (java.lang.Long.bitCount(physics.open(s))) { 0 -> g += 2f * ROOM; 1 -> g += 0.7f * ROOM; 2 -> g += 0.2f * ROOM }
                val loose = goalPlates.count { physics.isLoose(s, it) }
                queue.add(Node(s, g, g + WEIGHT * held + PER_PLATE * plates + 0.15f * loose, held, plates, n, m, count))
            }
        }
        val moves = ArrayList<Move>(); val states = ArrayList<Physics.State>()
        var n: Node? = if (best === root) other ?: root else best
        while (n != null) { states.add(0, n.s); n.move?.let { moves.add(0, it) }; n = n.parent }
        return Plan(moves, states, best.held == 0 && best.plates == 0, best !== root, count, now() - t0)
    }

    private fun better(a: Node, b: Node): Boolean {
        if (a === b || a.move == null) return false
        if (a.plates != b.plates) return a.plates < b.plates
        if (a.held != b.held) return a.held < b.held
        return a.g < b.g
    }

    /** Extra cost for targets that a swinging plate passes over: the hole is blocked now and then. */
    private fun cost(s: Physics.State, m: Move): Float {
        var c = 0f
        for (p in goalPlates) if (physics.isLoose(s, p) && physics.sweeps(s, p, m.to)) c += 0.3f
        return minOf(c, 0.6f) + 0.0005f * level.dist(m.from, m.to) / level.r
    }

    private fun moves(s: Physics.State): List<Move> {
        val open = physics.open(s)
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

    /** A screw that holds nothing is only worth moving if a loose plate may lie on it. */
    private fun supports(s: Physics.State, h: Int) = goalPlates.any { physics.isLoose(s, it) && physics.sweeps(s, it, h) }

    private fun key(s: Physics.State): Long {
        var k = s.occupied * -7046029254386353131L
        for (p in s.poses.indices) {
            val pose = s.poses[p]
            k = (k xor (if (pose == null) 97L else 1000L + Math.round(pose.a * 14))) * 1099511628211L
            k = k xor (k ushr 29)
        }
        return k
    }

    companion object {
        // Measured on level 13: greedy settings need ~50x fewer steps than 1.6 / 0 / 1 for plans of the same length.
        private const val WEIGHT = 3f
        private const val PER_PLATE = 0.7f
        private const val ROOM = 0.5f
    }
}
