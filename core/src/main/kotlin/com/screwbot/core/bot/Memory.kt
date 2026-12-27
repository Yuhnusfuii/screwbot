package com.screwbot.core.bot

import com.screwbot.core.solver.Move
import com.screwbot.core.solver.Physics.Companion.bit
import com.screwbot.core.solver.Planner
import java.util.TreeSet

/**
 * What the bot has learned from playing: for every level, which moves led to a win and which into a dead end, and where
 * the game behaved differently than calculated. Boards are told apart by the places of their screws (bit masks).
 */
class Memory(private val store: Store? = null) {

    interface Store {
        fun load(): String?
        fun save(text: String)
    }

    /** One level. Holes are relative to the board, in pixels of the working image. */
    class Level(val width: Int, val height: Int, val start: Long, val colors: Set<Int>) : Planner.Advice {
        val xs = ArrayList<Float>()
        val ys = ArrayList<Float>()
        var games = 0
        var wins = 0
        internal val edges = HashMap<Long, HashMap<Move, Edge>>()
        /** Holes seen covered although they should have been free (positive) or seen free (negative), per board. */
        internal val shut = HashMap<Long, IntArray>()

        /** A move on a certain board. */
        class Edge(var won: Float = 0f, var lost: Float = 0f, /** The next move was tapped without looking in between. */ var joined: Boolean = false,
            /** Time since the move before when it was won, in ms: plates that swing need the same rhythm. */ var gap: Int = 0,
            /** Plates that were left when it was won. */ val left: MutableSet<Int> = TreeSet(),
            /** Only won in the simulation so far. */ var dream: Boolean = false) {
            val score get() = (won + 0.5f) / (won + lost + 1f)
        }

        private fun edge(board: Long, m: Move) = edges.getOrPut(board) { HashMap() }.getOrPut(m) { Edge() }

        override fun cost(board: Long, m: Move): Float {
            val e = edges[board]?.get(m) ?: return 0f
            return if (e.won > 0f && e.score >= 0.6f) -0.6f else BLAME * e.lost / (e.lost + 2 * e.won + 0.7f)
        }

        override fun shut(board: Long): Long {
            val c = shut[board] ?: return 0L
            var m = 0L
            for (h in c.indices) if (c[h] > 0) m = m or bit(h)
            return m
        }

        fun covered(board: Long, h: Int) { count(board).let { it[h] = minOf(it[h] + 2, 4) } }

        fun free(board: Long, holes: Long) {
            val c = shut[board] ?: return
            for (h in c.indices) if (holes and bit(h) != 0L && c[h] > -4) c[h]--
        }

        private fun count(board: Long) = shut.getOrPut(board) { IntArray(64) }

        /** The game didn't accept [m]. */
        fun refused(board: Long, m: Move) { edge(board, m).lost += 0.5f }

        /**
         * The move that has proved itself on this board, if there is one. Screws never leave the board, so they can be at
         * the same places again when fewer plates are left: what counts is the move made with about [left] plates.
         * It must not lead back to a board [seen] in this game (with the plates left then) unless a plate has gone since.
         */
        fun known(board: Long, left: Int, seen: Map<Long, Int>): Pair<Move, Edge>? =
            edges[board]?.entries?.filter { it.value.won > 0f && (it.value.dream || it.value.score >= TRUST) && (seen[Step(board, it.key, false).after] ?: Int.MAX_VALUE) > left }
                ?.minWithOrNull(compareBy({ e -> e.value.left.minOfOrNull { Math.abs(it - left) } ?: UNKNOWN }, { it.value.dream }, { -it.value.score }))?.let { it.key to it.value }

        /** Everything seen of the beginning of this level since the app was started. */
        val blueprint = Blueprint()

        /** The last way from the simulation has failed in the game: next time without one. */
        var disappointed = false

        private fun forgetDream() { for (e in edges.values.flatMap { it.values }) if (e.dream) { e.won = 0f; e.dream = false; e.left.clear() } }

        /** A way that wins in the simulation: worth trying next, instead of the one that was found there before. */
        fun rehearsed(steps: List<Step>) {
            forgetDream()
            for (s in steps) edge(s.board, s.move).let { e ->
                if (e.won == 0f) { e.won = 1f; e.dream = true; e.gap = s.gap; e.joined = false }
                e.left.add(s.left)
            }
        }

        /** The end of a game. Moves made shortly before a dead end are the most likely reason for it. */
        fun learn(steps: List<Step>, win: Boolean) {
            games++
            if (win) wins++ else if (steps.any { edges[it.board]?.get(it.move)?.dream == true }) { forgetDream(); disappointed = true }
            val way = withoutDetours(steps)
            for ((k, s) in way.withIndex()) {
                val e = edge(s.board, s.move)
                if (win) { e.dream = false; e.won += 1f; e.left.add(s.left); e.joined = s.joined && k + 1 < way.size && way[k + 1].board == s.after; e.gap = if (e.won > 1f) minOf(e.gap, s.gap) else s.gap } else e.lost += Math.pow(DECAY, (way.size - 1 - k).toDouble()).toFloat()
            }
        }

        /** Moving screws to and fro until a board is reached again contributed nothing, unless a plate has gone meanwhile. */
        private fun withoutDetours(steps: List<Step>): List<Step> {
            val out = ArrayList<Step>()
            for (s in steps) {
                val again = out.indexOfFirst { it.board == s.board && it.left <= s.left }
                while (again >= 0 && out.size > again) out.removeAt(out.size - 1)
                out.add(s)
            }
            return out
        }
    }

    /** [left]: number of plates before the move. */
    class Step(val board: Long, val move: Move, val joined: Boolean, val gap: Int = 0, val left: Int = 0) { val after get() = (board and bit(move.from).inv()) or bit(move.to) }

    private val levels = ArrayList<Level>()
    val size @Synchronized get() = levels.count { it.games > 0 }
    val games @Synchronized get() = levels.sumOf { it.games }
    val wins @Synchronized get() = levels.sumOf { it.wins }

    init { store?.load()?.let { runCatching { read(it) }.onFailure { levels.clear() } } }

    @Synchronized
    fun add(l: Level) { levels.removeAll { it.games == 0 }; levels.add(l); while (levels.size > MAX_LEVELS) levels.removeAt(0) }

    /** The level that fits, moved to the end of the list: levels not played for a long time are forgotten first. */
    @Synchronized
    fun find(fits: (Level) -> Boolean): Level? = levels.lastOrNull(fits)?.also { levels.remove(it); levels.add(it) }

    @Synchronized
    fun clear() { levels.clear(); save() }

    @Synchronized
    fun save() { store?.save(text()) }

    private fun text() = buildString {
        append("screwbot-memory 1\n")
        for (l in levels) {
            if (l.games == 0) continue
            append("level ${l.width} ${l.height} ${l.start} ${l.games} ${l.wins} ${l.colors.joinToString(",").ifEmpty { "-" }}\n")
            append("holes ${l.xs.indices.joinToString(" ") { "${l.xs[it]},${l.ys[it]}" }}\n")
            for ((b, m) in l.edges) for ((k, e) in m) append("move $b ${k.from} ${k.to} ${e.won} ${e.lost} ${if (e.joined) 1 else 0} ${e.gap} ${e.left.joinToString(",").ifEmpty { "-" }}${if (e.dream) " dream" else ""}\n")
            for ((b, c) in l.shut) if (c.any { it > 0 }) append("shut $b ${c.indices.filter { c[it] > 0 }.joinToString(" ") { "$it:${c[it]}" }}\n")
        }
    }

    private fun read(text: String) {
        val lines = text.lineSequence().iterator()
        if (!lines.hasNext() || lines.next() != "screwbot-memory 1") return
        for (line in lines) {
            val f = line.split(' ')
            val l = levels.lastOrNull()
            when (f[0]) {
                "level" -> levels.add(Level(f[1].toInt(), f[2].toInt(), f[3].toLong(), if (f[6] == "-") emptySet() else f[6].split(',').map { it.toInt() }.toSet()).also { it.games = f[4].toInt(); it.wins = f[5].toInt() })
                "holes" -> for (h in f.drop(1)) { val (x, y) = h.split(','); l!!.xs.add(x.toFloat()); l.ys.add(y.toFloat()) }
                "move" -> l!!.edges.getOrPut(f[1].toLong()) { HashMap() }[Move(f[2].toInt(), f[3].toInt())] = Level.Edge(f[4].toFloat(), f[5].toFloat(), f[6] == "1", f[7].toInt(),
                    f.getOrNull(8)?.takeIf { it != "-" }?.split(',')?.mapTo(TreeSet()) { it.toInt() } ?: TreeSet(), f.getOrNull(9) == "dream")
                "shut" -> { val c = IntArray(64); for (h in f.drop(2)) { val (i, n) = h.split(':'); c[i.toInt()] = n.toInt() }; l!!.shut[f[1].toLong()] = c }
            }
        }
    }

    companion object {
        private const val MAX_LEVELS = 150
        // Measured with `Training` on levels that are lost now and then.
        /** Extra cost of a move that was followed by a dead end. */
        private const val BLAME = 6f
        /** Share of wins from which on a move is simply repeated. */
        private const val TRUST = 0.7f
        /** Share of the blame that the move before gets. */
        private const val DECAY = 0.8
        /** Ways learned before version 1.3 don't tell how many plates were left: anything else is better. */
        private const val UNKNOWN = 1000
    }
}
