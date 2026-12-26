package com.screwbot.core.bot

import com.screwbot.core.solver.Physics
import com.screwbot.core.solver.Planner
import com.screwbot.core.vision.BoardDetector
import com.screwbot.core.vision.LevelBuilder
import com.screwbot.core.vision.Screens
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Level 15, where version 1.0.1 got stuck on a phone (frames g*.jpg of that video, named by time in 1/100 s). */
class Level15Test {
    private val holes = LevelBuilder()

    private fun look(n: Int): Pair<Planner, LevelBuilder.Seen> {
        val img = Screens.real("g%04d".format(n))
        val d = BoardDetector.detect(img, holes.panel)!!
        Screens.dump("g$n", img, d)
        holes.read(d); val seen = holes.read(d)
        return Planner(holes.level(d, seen, 0L, d), visible = seen.open) to seen
    }

    private fun hole(x: Int, y: Int) = (0 until holes.holeCount).single { Math.abs(holes.x(it) - x) < 6 && Math.abs(holes.y(it) - y) < 6 }

    @Test fun `holes seen through a plate are free`() {
        look(50)
        val left = hole(139, 594); val right = hole(401, 594)
        // both green plates lie still with their lower holes in line with those of the board: that's where it gave up
        assertEquals(setOf(left, right), Physics.bits(look(300).second.open).toSet())
        assertEquals(setOf(hole(185, 462)), Physics.bits(look(2750).second.open).toSet())
    }

    @Test fun `there is always something to do`() {
        for (n in listOf(50, 300, 1360, 1510, 1860, 2750)) {
            val p = look(n).first.solve(20_000)
            assertTrue("frame $n", p.progress && p.moves.isNotEmpty())
            if (n < 1000) assertTrue("frame $n", p.complete)
        }
    }

    @Test fun `plates that lie still are held by hidden screws`() {
        val ph = look(50).first.physics
        // green, blue and orange plates have their screws below the upper ones
        for (p in ph.start.pins.indices) if (ph.unresolved and Physics.bit(p) == 0L) assertTrue("plate $p", java.lang.Long.bitCount(ph.start.pins[p]) >= 2)
    }

    @Test fun `plays it from screenshots`() {
        val won = Variants.firstWins(8, 3) { SimGame.level15(noise = it) }
        println("level 15 won in attempt $won")
        assertTrue("$won", won.count { it > 0 } >= 6)
    }
}
