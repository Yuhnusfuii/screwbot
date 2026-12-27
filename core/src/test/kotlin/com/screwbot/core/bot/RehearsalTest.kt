package com.screwbot.core.bot

import com.screwbot.core.solver.Move
import com.screwbot.core.vision.BoardDetector
import com.screwbot.core.vision.LevelBuilder
import com.screwbot.core.vision.Screens
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Level 32, which version 1.3 lost 20 times in a row (frames u*.jpg of that video, named by time in 1/100 s). */
class RehearsalTest {
    @Test fun `finds a way through the real level 32 in the simulation`() {
        val b = LevelBuilder(); val plan = Blueprint()
        val first = BoardDetector.detect(Screens.real("u0200"))!!
        b.read(first); val start = b.read(first).screws
        val second = BoardDetector.detect(Screens.real("u0300"), b.panel)!!
        val p = b.panel!!
        plan.add(b.level(second, b.read(second), 0L, first), p.left, p.top, 0L)
        // after the lost game: plates below others have come to light
        val before = BoardDetector.detect(Screens.real("u1780"), b.panel)!!
        val last = BoardDetector.detect(Screens.real("u2230"), b.panel)!!
        val seen = b.read(last)
        plan.add(b.level(last, seen, 0L, before), p.left, p.top, start and seen.screws.inv())
        assertEquals(18, java.lang.Long.bitCount(start))
        assertTrue("${plan.size} plates", plan.size in 15..17)
        val r = Rehearsal(FloatArray(b.holeCount) { b.x(it) - p.left }, FloatArray(b.holeCount) { b.y(it) - p.top }, plan.r, start, plan.plates(), null)
        val way = runBlocking { r.run(120_000) }
        println("rehearsal: ${r.plans} plans, ${r.games} games, ${way?.steps?.size} moves, won ${way?.share}")
        assertNotNull(way)
        assertTrue("${way!!.share}", way.share >= 0.5f)
    }

    @Test fun `practises after a lost game and tries the way it has found`() {
        var tried = 0
        for (k in 1..6) {
            val p = Player(SimGame.level13(noise = k)).also { it.rehearseMs = 20_000 }
            p.train(3, { n -> SimGame.level13(noise = 100 * k + n) })
            val games = p.log.joinToString("\n").split("--- attempt ").drop(1)
            for ((a, c) in games.zipWithNext()) if (a.contains(Regex("rehearsal: .* won \\d"))) { tried++; assertTrue(c, c.contains("known [")) }
            if (tried > 1) break
        }
        assertTrue(tried > 0)
    }

    @Test fun `a way from the simulation makes room for a better one`() {
        val l = Memory.Level(500, 600, 0b0111L, setOf(1))
        fun way(m: Move) = listOf(Memory.Step(0b0111, m, false, 0, 3))
        l.rehearsed(way(Move(0, 3)))
        assertEquals(Move(0, 3), l.known(0b0111, 3, emptyMap())!!.first)
        l.rehearsed(way(Move(1, 3)))
        assertEquals(Move(1, 3), l.known(0b0111, 3, emptyMap())!!.first)
        // it fails in the game: blamed and not repeated
        l.learn(way(Move(1, 3)), false)
        assertNull(l.known(0b0111, 3, emptyMap())); assertTrue(l.disappointed); assertTrue(l.cost(0b0111, Move(1, 3)) > 0f)
        l.rehearsed(way(Move(1, 3)))
        // but what has really won stays
        repeat(3) { l.learn(way(Move(1, 3)), true) }
        l.rehearsed(way(Move(2, 3)))
        assertEquals(Move(1, 3), l.known(0b0111, 3, emptyMap())!!.first)
    }
}
