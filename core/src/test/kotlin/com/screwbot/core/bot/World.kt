package com.screwbot.core.bot

import com.screwbot.core.solver.Level
import com.screwbot.core.solver.Plate
import com.screwbot.core.solver.Pose
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

/**
 * Plates as rigid bodies with momentum (position based dynamics): they swing past their resting place, bump into
 * screws and plates of their color, slide off or get stuck. On purpose not the same as what the bot assumes.
 */
class World(private val xs: FloatArray, private val ys: FloatArray, private val r: Float, private val plates: List<Plate>, private val through: List<List<Int>>, private val screws: Collection<Int>, private val rnd: kotlin.random.Random? = null) {
    inner class Body(val k: Int) {
        val plate = plates[k]
        var x = plate.comX; var y = plate.comY; var a = 0f
        var vx = 0f; var vy = 0f; var w = 0f
        var px = 0f; var py = 0f; var pa = 0f
        var alive = true
        val pins = through[k].filter { it in screws }.toMutableSet()
        val fixed get() = pins.size > 1
        val pose get() = Pose(a, x - (cos(a) * plate.comX - sin(a) * plate.comY), y - (sin(a) * plate.comX + cos(a) * plate.comY))
        fun mobility(rx: Float, ry: Float, nx: Float, ny: Float): Float { if (fixed) return 0f; val arm = rx * ny - ry * nx; return (1f + arm * arm / plate.gyration) / plate.cells }
        fun push(rx: Float, ry: Float, nx: Float, ny: Float, l: Float) { if (fixed) return; val i = l / plate.cells; x += nx * i; y += ny * i; a += (rx * ny - ry * nx) * i / plate.gyration }
    }

    val occupied = screws.toMutableSet()
    val bodies = plates.indices.map { Body(it) }
    private var rest = 0
    private var left = 0f

    fun pose(k: Int): Pose? = bodies[k].let { if (it.alive) it.pose else null }

    /** Is a hole of plate [k] in line with hole [h] of the board? */
    fun inLine(k: Int, h: Int, off: Float = 0.35f) = bodies[k].pose.let { p -> through[k].any { hypot(p.x(xs[it], ys[it]) - xs[h], p.y(xs[it], ys[it]) - ys[h]) < off * r } }

    fun move(from: Int, to: Int) {
        occupied.remove(from); occupied.add(to); rest = 0
        for (b in bodies) if (b.alive) { b.pins.remove(from); if (inLine(b.k, to)) b.pins.add(to) }
        // nothing in a game is balanced perfectly
        for (b in bodies) if (b.alive && !b.fixed) b.w += rnd?.let { it.nextFloat() * 0.3f - 0.15f } ?: if ((from + to + b.k) % 2 == 0) 0.05f else -0.05f
    }

    fun advance(ms: Long) {
        left += ms / 1000f
        while (left >= DT) { left -= DT; if (rest < 90) step() }
    }

    private fun step() {
        var fastest = 0f
        val live = bodies.filter { it.alive }
        for (b in live) {
            b.px = b.x; b.py = b.y; b.pa = b.a
            if (b.fixed) { b.vx = 0f; b.vy = 0f; b.w = 0f; continue }
            b.vy += GRAVITY * DT
            val damp = 1f - DAMPING * DT
            b.vx *= damp; b.vy *= damp; b.w *= damp
            b.x += b.vx * DT; b.y += b.vy * DT; b.a += b.w * DT
        }
        for (round in 0 until 5) for (i in live.indices) {
            val b = live[i]
            for (j in i + 1 until live.size) if (live[j].plate.color == b.plate.color && !(b.fixed && live[j].fixed)) touch(b, live[j])
            if (b.fixed) continue
            for (h in occupied) if (h !in b.pins && Level.hypot(xs[h] - b.x, ys[h] - b.y) < b.plate.radius + r) screw(b, h)
            for (h in b.pins) {
                val hole = through[b.k].minByOrNull { val p = b.pose; hypot(p.x(xs[it], ys[it]) - xs[h], p.y(xs[it], ys[it]) - ys[h]) }!!
                val p = b.pose; val hx = p.x(xs[hole], ys[hole]); val hy = p.y(xs[hole], ys[hole])
                val d = hypot(xs[h] - hx, ys[h] - hy)
                if (d > 0.01f) { val nx = (xs[h] - hx) / d; val ny = (ys[h] - hy) / d; b.push(hx - b.x, hy - b.y, nx, ny, d / b.mobility(hx - b.x, hy - b.y, nx, ny)) }
            }
        }
        for (b in live) if (!b.fixed) {
            b.vx = (b.x - b.px) / DT; b.vy = (b.y - b.py) / DT; b.w = (b.a - b.pa) / DT
            fastest = maxOf(fastest, abs(b.vx) + abs(b.vy) + abs(b.w) * b.plate.radius)
            if (b.y > 1500f) b.alive = false
        }
        if (fastest < 4f) rest++ else rest = 0
    }

    private fun screw(b: Body, h: Int) {
        val p = b.pose; val f = b.plate.field
        val u = p.invX(xs[h], ys[h]); val v = p.invY(xs[h], ys[h])
        val depth = f.at(u, v) + 0.8f * r
        if (depth <= 0f) return
        val gx = f.at(u + 1.5f, v) - f.at(u - 1.5f, v); val gy = f.at(u, v + 1.5f) - f.at(u, v - 1.5f)
        val n = maxOf(hypot(gx, gy), 1e-4f)
        val nx = p.dirX(gx / n, gy / n); val ny = p.dirY(gx / n, gy / n)
        b.push(xs[h] - b.x, ys[h] - b.y, nx, ny, minOf(depth, 3f) / b.mobility(xs[h] - b.x, ys[h] - b.y, nx, ny))
    }

    /** Do the boxes around both plates lie apart? */
    private fun apart(a: Body, b: Body): Boolean {
        val p = a.pose; val q = b.pose
        fun box(t: Pose, m: com.screwbot.core.solver.Mask): FloatArray {
            val o = floatArrayOf(1e9f, 1e9f, -1e9f, -1e9f)
            for (k in 0 until 4) {
                val x = m.x0 + (if (k and 1 == 0) 0f else m.w * m.cell); val y = m.y0 + (if (k and 2 == 0) 0f else m.h * m.cell)
                val u = t.x(x, y); val v = t.y(x, y)
                o[0] = minOf(o[0], u); o[1] = minOf(o[1], v); o[2] = maxOf(o[2], u); o[3] = maxOf(o[3], v)
            }
            return o
        }
        val u = box(p, a.plate.mask); val v = box(q, b.plate.mask)
        return u[0] > v[2] || v[0] > u[2] || u[1] > v[3] || v[1] > u[3]
    }

    private fun touch(a: Body, b: Body) {
        if (hypot(a.x - b.x, a.y - b.y) > a.plate.radius + b.plate.radius || apart(a, b)) return
        corners(a, b); corners(b, a)
    }

    /** Deepest outline point of [t] inside [s]. */
    private fun corners(t: Body, s: Body) {
        val tp = t.pose; val sp = s.pose; val f = s.plate.field; val o = t.plate.outline
        var best = 0.2f; var bx = 0f; var by = 0f; var bu = 0f; var bv = 0f
        for (i in o.indices step 4) {
            val x = tp.x(o[i], o[i + 1]); val y = tp.y(o[i], o[i + 1])
            if (abs(x - s.x) > s.plate.radius || abs(y - s.y) > s.plate.radius) continue
            val u = sp.invX(x, y); val v = sp.invY(x, y); val d = f.at(u, v)
            if (d > best) { best = d; bx = x; by = y; bu = u; bv = v }
        }
        if (best <= 0.2f) return
        val gx = f.at(bu + 1.5f, bv) - f.at(bu - 1.5f, bv); val gy = f.at(bu, bv + 1.5f) - f.at(bu, bv - 1.5f)
        val n = maxOf(hypot(gx, gy), 1e-4f)
        val nx = -sp.dirX(gx / n, gy / n); val ny = -sp.dirY(gx / n, gy / n)
        val m = t.mobility(bx - t.x, by - t.y, nx, ny) + s.mobility(bx - s.x, by - s.y, nx, ny)
        val l = minOf(best, 3f) / m
        t.push(bx - t.x, by - t.y, nx, ny, l); s.push(bx - s.x, by - s.y, nx, ny, -l)
    }

    companion object {
        private const val DT = 1 / 240f
        private const val GRAVITY = 1800f
        private const val DAMPING = 1.1f
    }
}
