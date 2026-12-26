package com.screwbot.core.bot

import org.junit.Assert.assertEquals
import org.junit.Test

class LostTapsTest {
    @Test fun `phone resolution and lost taps`() {
        val p = Player(SimGame.level13(1080, loseTap = 9)).play()
        println("lost taps: $p\n" + p.log.joinToString("\n"))
        assertEquals(0, p.game.platesLeft)
    }
}
