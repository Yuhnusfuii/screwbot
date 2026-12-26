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
    override fun status(text: String) { log.add("${game.now()} $text"); if (text.startsWith("🧩")) throw Over() }
    override fun trace(text: String) { log.add("${game.now()}    $text") }
    override fun board(board: DetectedBoard?, holes: LevelBuilder?, next: Move?) = Unit
    /** Pictures of the empty board that the engine gets to see. */
    var encore = 0
    private var empty = 0
    override suspend fun beforeCapture() {
        if (game.platesLeft > 0) empty = 0 else if (++empty > encore) throw Over()
        if (game.now() > limitMs) throw Over()
    }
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

    /** Plays the same level [attempts] times with one bot, every time a little different; true = won. */
    fun train(attempts: Int, level: (noise: Int) -> SimGame, untilWon: Boolean = false, bot: BotEngine = BotEngine(this, this) { game }): List<Boolean> = (1..attempts).map { n ->
        if (untilWon && n > 1 && game.platesLeft == 0) return@map false
        game = level(n)
        encore = 4; empty = 0
        log.add("--- attempt $n")
        runBlocking { try { bot.auto() } catch (_: Over) { } }
        times.add(game.now())
        game.platesLeft == 0
    }
    val times = ArrayList<Long>()

    override fun toString() = "plates left ${game.platesLeft}, ${game.moves} moves, ${game.rejected} rejected, ${game.shots} shots, ${game.now()} ms"
}
