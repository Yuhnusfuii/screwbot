package com.screwbot.core.bot
import java.util.concurrent.*
/** Not a test: plays levels 13 and 15 at several resolutions and random levels `a[0]..a[1]`, to compare settings. */
object Sweep { @JvmStatic fun main(a: Array<String>) {
    val games = ArrayList<Pair<String, () -> SimGame>>()
    for (w in listOf(540, 576, 720, 1080)) for (l in listOf(0, 9, 13)) { games.add("13/$w/$l" to { SimGame.level13(w, l) }); games.add("15/$w/$l" to { SimGame.level15(w, l) }) }
    for (s in a[0].toInt()..a[1].toInt()) games.add("r$s" to { SimGame.random(s) })
    val ex = Executors.newFixedThreadPool(5)
    val r = games.map { (n, g) -> n to ex.submit(Callable { val p = Player(g()).play(); Triple(p.game.platesLeft, p.game.now(), p) }) }.map { it.first to it.second.get() }
    ex.shutdown()
    val lv = { k: String -> r.filter { it.first.startsWith(k) }.let { x -> "$k won ${x.count { it.second.first == 0 }}/${x.size} mean ${x.filter { it.second.first == 0 }.map { it.second.second }.average().toInt()}" } }
    println("${a.getOrElse(2){""}} ${lv("13")} | ${lv("15")} | ${lv("r")} lost ${r.filter { it.second.first > 0 }.map { it.first }}")
    if (a.size > 3) for (x in r) if (x.second.first > 0) java.io.File("build/shots/${x.first.replace('/', '_')}.log").writeText(x.second.third.log.joinToString("\n"))
} }
