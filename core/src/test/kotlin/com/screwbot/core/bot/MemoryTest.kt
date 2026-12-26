package com.screwbot.core.bot

import com.screwbot.core.solver.Move
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MemoryTest {
    private class Text(var text: String? = null) : Memory.Store {
        override fun load() = text
        override fun save(text: String) { this.text = text }
    }

    private fun steps(start: Long, vararg moves: Move): List<Memory.Step> {
        var b = start
        return moves.map { m -> Memory.Step(b, m, false).also { b = it.after } }
    }

    private fun level() = Memory.Level(500, 600, 0b0111L, setOf(1, 6)).also { it.xs.addAll(listOf(1f, 2.5f, 3f, 4f, 5f)); it.ys.addAll(listOf(9f, 8f, 7f, 6f, 5f)) }

    @Test fun `a way that has won is known, a lost one is avoided`() {
        val l = level()
        l.learn(steps(0b0111, Move(0, 3), Move(1, 4)), false)
        assertNull(l.known(0b0111, 0, emptyMap()))
        // the last move before the dead end is the most likely reason
        val first = l.cost(0b0111, Move(0, 3)); val last = l.cost(0b1110, Move(1, 4))
        assertTrue("$first $last", first > 0f && last > first)
        l.learn(steps(0b0111, Move(2, 3), Move(0, 2)), true)
        assertEquals(Move(2, 3), l.known(0b0111, 0, emptyMap())!!.first)
        assertTrue(l.cost(0b0111, Move(2, 3)) < 0f)
        // but not in circles
        assertNull(l.known(0b0111, 0, mapOf(0b1011L to 0)))
    }

    @Test fun `a way that stops working is given up`() {
        val l = level()
        val way = steps(0b0111, Move(2, 3))
        l.learn(way, true)
        repeat(2) { l.learn(way, false) }
        assertNull(l.known(0b0111, 0, emptyMap()))
    }

    @Test fun `detours are not learned`() {
        val l = level()
        l.learn(steps(0b0111, Move(0, 3), Move(3, 0), Move(1, 4)), true)
        assertEquals(Move(1, 4), l.known(0b0111, 0, emptyMap())!!.first)
        assertNull(l.known(0b1110, 0, emptyMap()))
    }

    @Test fun `the same screws with fewer plates are another board`() {
        val l = level(); val a = Move(0, 3); val back = Move(3, 0)
        val before = steps(0b0111, a, back).mapIndexed { k, s -> Memory.Step(s.board, s.move, false, 0, 5 - k) }
        // back at the first board, but a plate has gone: the way there was no detour
        l.learn(before + Memory.Step(0b0111, Move(1, 4), false, 0, 3), true)
        assertEquals(a, l.known(0b0111, 5, emptyMap())!!.first)
        assertEquals(back, l.known(0b1110, 4, mapOf(0b0111L to 5))!!.first)
        assertEquals(Move(1, 4), l.known(0b0111, 3, mapOf(0b0111L to 5, 0b1110L to 4))!!.first)
    }

    @Test fun `survives a restart of the app`() {
        val store = Text()
        val l = level()
        Memory(store).apply { add(l); l.covered(0b0111, 4); l.learn(steps(0b0111, Move(0, 3), Move(1, 4)), true); save() }
        val m = Memory(store)
        assertEquals(listOf(1, 1, 1), listOf(m.size, m.games, m.wins))
        val k = m.find { true }!!
        assertEquals(l.xs, k.xs); assertEquals(l.ys, k.ys); assertEquals(l.colors, k.colors); assertEquals(l.start, k.start)
        assertEquals(Move(1, 4), k.known(0b1110, 0, emptyMap())!!.first)
        assertEquals(0b10000L, k.shut(0b0111))
    }

    @Test fun `reads what version 1_2 has saved`() {
        val m = Memory(Text("screwbot-memory 1\nlevel 500 600 7 2 1 1,6\nholes 1.0,9.0 2.0,8.0 3.0,7.0 4.0,6.0 5.0,5.0\nmove 7 2 3 1.0 0.0 0 900\n"))
        val l = m.find { true }!!
        assertEquals(Move(2, 3), l.known(0b0111, 5, emptyMap())!!.first)
        // what is learned now counts more
        l.learn(listOf(Memory.Step(0b0111, Move(1, 4), false, 0, 9)), true)
        assertEquals(Move(1, 4), l.known(0b0111, 5, emptyMap())!!.first)
    }

    @Test fun `a broken file is no problem`() {
        for (t in listOf("", "x", "screwbot-memory 1\nlevel 1 2", "screwbot-memory 1\nmove 1 2 3 4 5 6")) assertEquals(0, Memory(Text(t)).size)
    }

    @Test fun `learns a level and still knows it the next day`() {
        val store = Text()
        fun day(attempts: IntRange): Pair<List<Boolean>, String> {
            val p = Player(SimGame.level15())
            // every game is a little different: pushes, delays, lost taps
            val won = p.train(attempts.count(), { n -> SimGame.level15(noise = attempts.first + n) }, bot = BotEngine(p, p, Memory(store)) { p.game })
            return won to p.log.joinToString("\n")
        }
        val (first, _) = day(0..5)
        assertTrue("$first", true in first)
        val (second, log) = day(10..13)
        println("level 15, first day $first, second day $second")
        assertTrue(log, log.contains("known ["))
        assertTrue("$second", second.count { it } >= 3)
    }
}
