package com.screwbot.core.bot

import org.junit.Assert.assertTrue
import java.io.File
import javax.imageio.ImageIO

/** Plays generated levels; split over several test classes so that they run at the same time. */
object RandomLevels {
    fun play(seeds: IntRange) {
        var solved = 0
        for (seed in seeds) {
            val g = SimGame.random(seed)
            val first = g.draw()
            val plates = g.platesLeft
            val p = Player(g).play()
            if (g.platesLeft == 0) solved++
            println("random $seed: $plates plates, $p")
            if (g.platesLeft > 0) {
                File("build/shots").mkdirs()
                ImageIO.write(first, "png", File("build/shots/r${seed}a.png")); ImageIO.write(g.draw(), "png", File("build/shots/r${seed}b.png"))
                File("build/shots/r$seed.txt").writeText(p.log.joinToString("\n"))
            }
        }
        println("random: solved $solved of ${seeds.count()}")
        assertTrue("solved $solved of ${seeds.count()}", solved >= seeds.count() * 0.8)
    }
}
