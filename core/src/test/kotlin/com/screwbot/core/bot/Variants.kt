package com.screwbot.core.bot

import java.util.concurrent.Callable
import java.util.concurrent.Executors

/** One game says little: a pixel more or less decides about it. So levels are played in several variants. */
object Variants {
    /** Plays [n] variants of a level (up to [attempts] times, like a user who restarts it): the attempt that was won, or 0. */
    fun firstWins(n: Int, attempts: Int, level: (noise: Int) -> SimGame): List<Int> {
        val ex = Executors.newFixedThreadPool(3) // the test classes run in parallel already
        try {
            return (1..n).map { k -> ex.submit(Callable {
                val game = { a: Int -> level(1000 * k + a).variant(k, 1000 * k + a) }
                Player(game(1)).train(attempts, game).indexOf(true) + 1
            }) }.map { it.get() }
        } finally { ex.shutdown() }
    }
}
