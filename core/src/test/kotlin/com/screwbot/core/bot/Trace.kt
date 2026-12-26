package com.screwbot.core.bot
import com.screwbot.core.solver.*
import com.screwbot.core.vision.*
import java.awt.*
import java.awt.image.BufferedImage
/** Contact sheet of a game: one picture per plan step, plus which holes were predicted and seen open. */
object Trace { @JvmStatic fun main(a: Array<String>) {
    val g = when (a[0]) { "13" -> SimGame.level13(576, a.getOrElse(1){"0"}.toInt()); "15" -> SimGame.level15(576, a.getOrElse(1){"0"}.toInt()); else -> SimGame.random(a[0].toInt()) }
    val shots = ArrayList<BufferedImage>(); var m = -1
    val base = Player(g)
    val ui = object : BotEngine.Ui by base { override suspend fun beforeCapture() { base.beforeCapture(); if (g.moves != m) { m = g.moves }
        val i = g.draw(); val c = BufferedImage(260, 290, 1); val q = c.createGraphics(); q.drawImage(i.getSubimage(40, 330, 500, 520), 0, 0, 260, 270, null); q.color = Color.WHITE; q.drawString("${g.now()} m${g.moves}", 4, 284); shots.add(c) } }
    kotlinx.coroutines.runBlocking { try { BotEngine(base, ui) { g }.auto() } catch (_: Player.Over) {} }
    val n = shots.size.coerceAtMost(35); val o = BufferedImage(260 * 7, 290 * ((n + 6) / 7), 1)
    for (k in 0 until n) o.createGraphics().drawImage(shots[k], 260 * (k % 7), 290 * (k / 7), null)
    javax.imageio.ImageIO.write(o, "png", java.io.File("build/shots/trace.png")); println(base); println(base.log.filter { "🔩" !in it && "⏳" !in it }.take(45).joinToString("\n") { it.take(190) })
} }
