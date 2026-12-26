package com.screwbot.core.bot

import com.screwbot.core.solver.Planner
import org.junit.Assert.assertTrue
import org.junit.Test

/** Level 13 of the reference video, played from drawn screenshots. */
class Level13Test {
    @Test fun `knows the whole level - can be solved`() {
        val p = Planner(SimGame.level13().level).solve(5000)
        println("true level: complete=${p.complete} moves=${p.moves.size} ${p.explored} ${p.timeMs}ms")
        assertTrue(p.complete)
    }

    @Test fun `plays it from screenshots - a stuck level is won after a restart`() {
        // plates of one color lie so close together here that they jam: it doesn't always work the first time
        val p = Player(SimGame.level13())
        val won = p.playAgain(5) { SimGame.level13() }
        println("level 13 won in attempt $won: $p\n" + p.log.joinToString("\n"))
        assertTrue(won > 0)
    }
}
