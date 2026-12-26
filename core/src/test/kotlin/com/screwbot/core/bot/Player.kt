package com.screwbot.core.bot

import com.screwbot.core.solver.Move
import com.screwbot.core.vision.DetectedBoard
import com.screwbot.core.vision.LevelBuilder
import kotlinx.coroutines.runBlocking

/** Stops the engine when the game is over (nothing left) or takes too long. */
class Player(var game: SimGame, private val limitMs: Long = 60_000) : BotEngine.Ui, BotEngine.Tuning {
    class Over : RuntimeException()
    override val tapGapMs = BotEngine.DEFAULT_TAP_GAP_MS
    val log = ArrayList<String>()
    override fun status(text: String) { log.add("${game.now()} $text") }
    override fun trace(text: String) { log.add("${game.now()}    $text") }
    override fun board(board: DetectedBoard?, holes: LevelBuilder?, next: Move?) = Unit
    override suspend fun beforeCapture() { if (game.platesLeft == 0 || game.now() > limitMs) throw Over() }
    override suspend fun afterCapture() = Unit
    override suspend fun beforeTaps() = Unit
    override suspend fun afterTaps() = Unit

    fun play(): Player { runBlocking { try { BotEngine(this@Player, this@Player) { game }.auto() } catch (_: Over) { } }; return this }
    /** Like a user who restarts the level when the bot is stuck; returns the number of the attempt that won, or 0. */
    fun playAgain(attempts: Int, level: () -> SimGame): Int {
        val bot = BotEngine(this, this) { game }
        for (n in 1..attempts) {
            game = level()
            log.add("--- attempt $n")
            runBlocking { try { bot.auto() } catch (_: Over) { } }
            if (game.platesLeft == 0) return n
        }
        return 0
    }

    override fun toString() = "plates left ${game.platesLeft}, ${game.moves} moves, ${game.rejected} rejected, ${game.shots} shots, ${game.now()} ms"
}
