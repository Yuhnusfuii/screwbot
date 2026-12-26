package com.screwbot.core.bot

import com.screwbot.core.solver.Level
import com.screwbot.core.solver.Mask
import com.screwbot.core.solver.Move
import com.screwbot.core.solver.Physics
import com.screwbot.core.solver.Planner
import com.screwbot.core.solver.Plate
import com.screwbot.core.vision.BoardDetector
import com.screwbot.core.vision.LevelBuilder
import com.screwbot.core.vision.Screens
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The level where version 1.2.0 ran out of holes (frames t*.jpg of that video, named by time in 1/100 s). */
class TreeTest {
    private val holes = LevelBuilder()
    private fun detect(n: Int) = BoardDetector.detect(Screens.real("t%04d".format(n)), holes.panel)!!.also { Screens.dump("t$n", Screens.real("t%04d".format(n)), it) }
    private fun hole(x: Int, y: Int) = (0 until holes.holeCount).single { Math.abs(holes.x(it) - x) < 6 && Math.abs(holes.y(it) - y) < 6 }

    private fun start(): Physics {
        val a = detect(0); val b = detect(33)
        holes.read(a); val seen = holes.read(b)
        return Physics(holes.level(b, seen, 0L, a))
    }

    @Test fun `a hole that is covered a little is not free`() {
        start()
        // a blue bar covers a sixth of it: the game refused it again and again
        for (n in listOf(700, 1310)) assertEquals("frame $n", 0L, holes.read(detect(n)).open and Physics.bit(hole(404, 725)))
    }

    @Test fun `screws below the discs are found`() {
        val ph = start()
        assertTrue("only a corner of one plate is seen", java.lang.Long.bitCount(ph.unresolved) <= 1)
        for (p in ph.start.pins.indices) if (ph.unresolved and Physics.bit(p) == 0L) assertEquals("plate $p", 2, java.lang.Long.bitCount(ph.start.pins[p]))
    }

    @Test fun `foresees that the last hole gets covered`() {
        val ph = start()
        var s = ph.start
        val spare = listOf(hole(315, 367), hole(226, 367), hole(403, 463), hole(270, 367))
        listOf(hole(403, 463), hole(137, 724), hole(271, 628), hole(404, 725)).forEachIndexed { k, h -> s = ph.apply(s, Move(h, spare[k]))!! }
        assertEquals(0L, ph.open(s))
    }

    @Test fun `plays it from screenshots`() {
        val won = (1..6).count { Player(SimGame.tree(if (it % 2 == 0) 540 else 720, noise = it)).play().game.platesLeft == 0 }
        assertTrue("won $won of 6", won >= 5)
    }

    @Test fun `uses a hole while a plate swings past it`() {
        fun box(x0: Int, y0: Int, x1: Int, y1: Int) = Mask(x0.toFloat(), y0.toFloat(), 2f, (x1 - x0) / 2, (y1 - y0) / 2, BooleanArray((x1 - x0) / 2 * ((y1 - y0) / 2)) { true })
        // a bar seen in the middle of its swing around screw 0: it will hang over hole 1, the only free one
        val level = Level(floatArrayOf(200f, 200f, 420f), floatArrayOf(200f, 300f, 200f), 13f, 0b101L,
            listOf(Plate(0, box(180, 180, 340, 220), listOf(floatArrayOf(200f, 200f))), Plate(1, box(400, 180, 440, 220), listOf(floatArrayOf(420f, 200f)))))
        assertTrue(Planner(level, visible = 0L).solve().moves.isEmpty())
        val p = Planner(level, visible = 0b10L).solve()
        assertTrue(p.snap && p.progress)
        assertEquals(1, p.moves[0].to)
    }
}
