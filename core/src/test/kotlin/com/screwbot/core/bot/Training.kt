package com.screwbot.core.bot

import java.util.concurrent.Callable
import java.util.concurrent.Executors

/**
 * Not a test: does the bot get better when it plays a level again and again? Levels where the first attempt fails now
 * and then: 13, 15 and random ones with only two spare holes. Arguments: first and last seed, attempts, name.
 */
object Training {
    @JvmStatic fun main(a: Array<String>) {
        val n = a[2].toInt()
        val levels = ArrayList<Pair<String, (Int) -> SimGame>>()
        for (k in 1..(if (a.size > 6) 0 else 4)) {
            levels.add("13.$k" to { noise -> SimGame.level13(if (k % 2 == 0) 540 else 576, noise = noise + 1000 * k) })
            levels.add("15.$k" to { noise -> SimGame.level15(if (k % 2 == 0) 540 else 576, noise = noise + 1000 * k) })
        }
        for (k in 1..(if (a.size > 6) 0 else 2)) levels.add("tree.$k" to { noise -> SimGame.tree(if (k == 1) 540 else 720, noise = noise + 1000 * k) })
        // a seventh argument: only these seeds, each with several noises
        if (a.size > 6) for (s in a[6].split(',')) for (k in 1..3) levels.add("h$s.$k" to { noise -> SimGame.random(s.toInt(), true, noise + 1000 * s.toInt() + 100_000 * k) })
        else for (s in a[0].toInt()..a[1].toInt()) levels.add("h$s" to { noise -> SimGame.random(s, true, noise + 1000 * s) })
        val ex = Executors.newFixedThreadPool(10)
        val r = levels.map { (name, g) -> ex.submit(Callable { val p = Player(g(1)); val won = p.train(n, g, a.size > 5)
            java.io.File("build/shots").mkdirs(); System.err.println("$name ${won.count { it }}"); java.io.File("build/shots/train_${name}.log").writeText(p.log.joinToString("\n")); Triple(name, won, p.times) }) }.map { it.get() }
        ex.shutdown()
        println(a.getOrElse(3) { "" })
        for ((name, won, _) in r) if (a.size > 4) println("  $name ${won.joinToString("") { if (it) "W" else "." }}")
        if (a.size > 5) {
            val first = r.map { it.second.indexOf(true).let { i -> if (i < 0) n + 1 else i + 1 } }
            if (n == 1) println("  first win failed: ${r.filter { !it.second[0] }.joinToString(",") { it.first.drop(1) }}")
            println("  first win: ${(1..n + 1).joinToString(" ") { k -> "$k:${first.count { it == k }}" }} mean ${first.average()} of those not won at once ${r.indices.filter { !r[it].second[0] }.map { first[it] }.average()}"); return
        }
        for (part in listOf(0 until 1, 1 until n / 3, n / 3 until 2 * n / 3, 2 * n / 3 until n)) {
            if (part.isEmpty()) continue
            val w = r.sumOf { x -> part.count { x.second[it] } }
            val t = r.flatMap { x -> part.filter { x.second[it] }.map { x.third[it] } }.average()
            println("  attempts ${part.first + 1}..${part.last + 1}: won ${100 * w / (r.size * (part.last - part.first + 1))} %, ${t.toInt()} ms")
        }
        println("  never won: ${r.filter { true !in it.second }.map { it.first }}; mean attempts to the first win ${r.map { it.second.indexOf(true).let { i -> if (i < 0) n else i + 1 } }.average()}")
    }
}
