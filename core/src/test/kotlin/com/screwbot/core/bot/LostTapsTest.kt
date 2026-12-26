package com.screwbot.core.bot

import org.junit.Assert.assertTrue
import org.junit.Test

class LostTapsTest {
    @Test fun `phone resolution and lost taps`() {
        val won = Variants.firstWins(8, 3) { SimGame.level15(1080, loseTap = 9, noise = it) }
        println("lost taps, won in attempt $won")
        assertTrue("$won", won.count { it > 0 } >= 6)
    }
}
