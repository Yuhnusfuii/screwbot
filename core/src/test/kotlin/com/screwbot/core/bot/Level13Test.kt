package com.screwbot.core.bot

import com.screwbot.core.solver.Planner
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import javax.imageio.ImageIO

/** Level 13 of the reference video, played from drawn screenshots. */
class Level13Test {
    @Test fun `knows the whole level - can be solved`() {
        val p = Planner(SimGame.level13().level).solve(5000)
        println("true level: complete=${p.complete} moves=${p.moves.size} ${p.explored} ${p.timeMs}ms")
        assertTrue(p.complete)
    }

    @Test fun `plays it from screenshots`() {
        val g = SimGame.level13()
        File("build/shots").mkdirs(); ImageIO.write(g.draw(), "png", File("build/shots/sim13.png"))
        val p = Player(g).play()
        println("level 13: $p\n" + p.log.joinToString("\n"))
        ImageIO.write(g.draw(), "png", File("build/shots/sim13end.png"))
        assertEquals(0, g.platesLeft)
    }
}
