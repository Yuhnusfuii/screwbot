package com.screwbot.core.bot

import com.screwbot.core.solver.Level
import com.screwbot.core.solver.Mask
import com.screwbot.core.solver.Move
import com.screwbot.core.solver.Physics
import com.screwbot.core.solver.Physics.Companion.bit
import com.screwbot.core.solver.Physics.Companion.bits
import com.screwbot.core.solver.Plate
import com.screwbot.core.solver.Pose
import com.screwbot.core.vision.PixelImage
import com.screwbot.core.vision.Screens
import java.awt.BasicStroke
import java.awt.Color
import java.awt.GradientPaint
import java.awt.Graphics2D
import java.awt.RenderingHints
import java.awt.geom.AffineTransform
import java.awt.geom.Area
import java.awt.geom.Ellipse2D
import java.awt.geom.RoundRectangle2D
import java.awt.image.BufferedImage
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.hypot

/** A plate as designed: a bar or block with round corners, turned by [angle], with holes at board holes [through]. */
class Bar(val color: Int, val cx: Float, val cy: Float, val w: Float, val h: Float, val angle: Float, val through: List<Int>)

/**
 * The game as seen in the reference video, drawn like it, with a virtual clock. Coordinates are those of the
 * video (576 px wide); [out] is the width of the screenshots.
 *
 * Only as good as what is known about the game: it can't replace a test on a phone.
 */
class SimGame(
    private val holes: List<FloatArray>, screws: List<Int>, private val bars: List<Bar>,
    private val out: Int = 576,
    /** Every n-th tap gets lost. */
    private val loseTap: Int = 0,
) : BotEngine.Device {
    private val r = 14.5f
    val level: Level
    private val physics: Physics
    private val shapes: List<Area>
    var state: Physics.State; private set
    private var before: Physics.State
    private var movedAt = -10_000L
    private var flying = -1
    private var selected = -1
    private var clock = 0L
    private var taps = 0
    private var lastShot = -1000L
    var moves = 0; private set
    var rejected = 0; private set
    var shots = 0; private set

    init {
        shapes = bars.map { b ->
            val a = Area(RoundRectangle2D.Float(-b.w / 2, -b.h / 2, b.w, b.h, 20f, 20f))
            a.transform(AffineTransform.getRotateInstance(b.angle.toDouble()))
            a.transform(AffineTransform.getTranslateInstance(b.cx.toDouble(), b.cy.toDouble()))
            a
        }
        val plates = shapes.mapIndexed { k, a ->
            val bb = a.bounds2D
            val w = (bb.width / 2).toInt() + 1; val h = (bb.height / 2).toInt() + 1
            val bits = BooleanArray(w * h) { a.contains(bb.x + (it % w) * 2 + 1.0, bb.y + (it / w) * 2 + 1.0) }
            Plate(bars[k].color, Mask(bb.x.toFloat(), bb.y.toFloat(), 2f, w, h, bits), bars[k].through.map { holes[it] })
        }
        level = Level(FloatArray(holes.size) { holes[it][0] }, FloatArray(holes.size) { holes[it][1] }, r, screws.fold(0L) { m, i -> m or bit(i) }, plates)
        physics = Physics(level)
        state = physics.start; before = state
    }

    val platesLeft get() = state.poses.count { it != null }

    override fun now() = clock
    override suspend fun pause(ms: Long) { clock += ms }

    override suspend fun move(x1: Float, y1: Float, x2: Float, y2: Float, gapMs: Long): Boolean {
        tap(x1, y1); clock += gapMs; tap(x2, y2); return true
    }

    override suspend fun tap(x: Float, y: Float): Boolean {
        clock += 45
        if (loseTap > 0 && ++taps % loseTap == 0) return true
        val f = 576f / out
        val h = holes.indices.minByOrNull { hypot(holes[it][0] - x * f, holes[it][1] - y * f) }!!
        if (hypot(holes[h][0] - x * f, holes[h][1] - y * f) > 1.3f * r) return true
        if (state.occupied and bit(h) != 0L) { selected = if (selected == h) -1 else h; return true }
        if (selected < 0) return true
        val m = Move(selected, h)
        // plates go on from where they are right now, also in the middle of a swing
        val now = Physics.State(state.occupied, Array(bars.size) { p -> if (state.poses[p] == null) null else pose(p) }, state.pins, state.resting)
        val s = if (visible(h)) physics.apply(now, m) else null
        if (s == null) {
            rejected++
            if (System.getenv("SIM_DEBUG") != null) println("SIM $clock rejected $m visible=${visible(h)} blockers=" + bars.indices.filter { p -> pose(p)?.let { q -> shapes[p].intersects(q.invX(level.xs[h], level.ys[h]) - 9.0, q.invY(level.xs[h], level.ys[h]) - 9.0, 18.0, 18.0) } == true }.map { "$it pins ${bits(state.pins[it])} a ${pose(it)!!.a} -> ${state.poses[it]?.a}" })
            return true
        }
        before = now; state = s; movedAt = clock; flying = h; selected = -1; moves++
        return true
    }

    private fun visible(h: Int): Boolean = shapes.indices.none { p ->
        val pose = pose(p) ?: return@none false
        val x = pose.invX(level.xs[h], level.ys[h]); val y = pose.invY(level.xs[h], level.ys[h])
        shapes[p].intersects(x - r * .6, y - r * .6, r * 1.2, r * 1.2) && bars[p].through.none { hypot(holes[it][0] - x, holes[it][1] - y) < r * .35 }
    }

    /** Where plate [p] is now: plates swing for some seconds and fall for half a second. */
    private fun pose(p: Int): Pose? {
        val t = (clock - movedAt) / 1000f
        val a = before.poses[p] ?: return null
        val b = state.poses[p] ?: return if (t < 0.7f) Pose(a.a, a.tx, a.ty + 2600 * t * t) else null
        if (abs(b.a - a.a) < 0.001f || t > 4) return b
        val pivot = java.lang.Long.numberOfTrailingZeros(state.pins[p])
        var d = (a.a - b.a) * exp(-t / 0.9f) * cos(2 * PI.toFloat() * t / 1.3f)
        // resting on something: it can't go further
        val com = level.plates[p]
        val free = abs(atan2(b.x(com.comX, com.comY) - level.xs[pivot], b.y(com.comX, com.comY) - level.ys[pivot])) < 0.06f
        if (!free) d = if (a.a > b.a) maxOf(d, 0f) else minOf(d, 0f)
        return b.turned(d, level.xs[pivot], level.ys[pivot])
    }

    override suspend fun screenshot(): PixelImage {
        // Android allows one every 333 ms
        clock = maxOf(clock + 60, lastShot + 333); lastShot = clock; shots++
        return Screens.of(draw()).also { clock += 60 }
    }

    fun draw(): BufferedImage {
        val img = BufferedImage(out, out * 1280 / 576, BufferedImage.TYPE_INT_RGB)
        val g = img.createGraphics()
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
        g.scale(out / 576.0, out / 576.0)
        g.paint = GradientPaint(0f, 0f, Color(72, 128, 255), 0f, 1280f, Color(90, 205, 255)); g.fillRect(0, 0, 576, 1280)
        g.color = Color(150, 85, 235); g.fill(RoundRectangle2D.Float(10f, 300f, 556f, 673f, 140f, 140f))
        g.paint = GradientPaint(0f, 320f, Color(255, 251, 232), 0f, 940f, Color(248, 235, 178)); g.fill(RoundRectangle2D.Float(29f, 320f, 518f, 620f, 120f, 120f))
        for (h in holes.indices) disc(g, holes[h], false)
        for (p in bars.indices.sortedBy { -bars[it].color }) {
            val pose = pose(p) ?: continue
            val a = Area(shapes[p])
            for (h in bars[p].through) a.subtract(Area(Ellipse2D.Float(holes[h][0] - 12.5f, holes[h][1] - 12.5f, 25f, 25f)))
            a.transform(AffineTransform(cos(pose.a).toDouble(), kotlin.math.sin(pose.a).toDouble(), -kotlin.math.sin(pose.a).toDouble(), cos(pose.a).toDouble(), pose.tx.toDouble(), pose.ty.toDouble()))
            val c = COLORS[bars[p].color]
            g.color = Color(0, 0, 0, 40); g.translate(0, 3); g.fill(a); g.translate(0, -3)
            g.color = c; g.fill(a)
            g.stroke = BasicStroke(2.5f)
            val clip = g.clip
            g.clip(a); g.color = c.darker(); g.draw(a)
            g.translate(0.0, 3.0); g.color = Color((c.red + 255) / 2, (c.green + 255) / 2, (c.blue + 255) / 2, 150); g.draw(a); g.translate(0.0, -3.0)
            g.clip = clip
        }
        for (h in bits(state.occupied)) {
            if (h == flying && clock - movedAt < 170) continue
            if (h == selected) disc(g, floatArrayOf(holes[h][0], holes[h][1] - 14f), true) else disc(g, holes[h], true)
        }
        g.dispose()
        return img
    }

    private fun disc(g: Graphics2D, at: FloatArray, screw: Boolean) {
        val q = if (screw) r + 1 else 13f
        g.color = if (screw) Color(168, 168, 224) else Color(162, 171, 222)
        g.fill(Ellipse2D.Float(at[0] - q, at[1] - q, 2 * q, 2 * q))
        if (!screw) return
        g.color = Color(108, 109, 170); g.stroke = BasicStroke(5f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND)
        g.drawLine((at[0] - 6).toInt(), at[1].toInt(), (at[0] + 6).toInt(), at[1].toInt()); g.drawLine(at[0].toInt(), (at[1] - 6).toInt(), at[0].toInt(), (at[1] + 6).toInt())
    }

    companion object {
        // same order as BoardDetector.COLOR_NAMES; a smaller number is drawn further up, like red in the video
        private val COLORS = listOf(Color(236, 72, 73), Color(255, 138, 56), Color(250, 210, 40), Color(92, 200, 78), Color(40, 205, 215), Color(56, 134, 240), Color(154, 88, 228), Color(245, 100, 185))

        /**
         * Random level: bars and blocks through holes on a grid, no two plates of one color overlap, three spare holes.
         * Only levels that can be solved within a short search are returned.
         */
        fun random(seed: Int): SimGame {
            val rnd = kotlin.random.Random(seed)
            while (true) {
                val cols = rnd.nextInt(3, 6); val rows = rnd.nextInt(3, 6)
                val dx = 340f / (cols - 1); val dy = 340f / (rows - 1)
                val h = ArrayList<FloatArray>()
                for (k in 0 until 3) h.add(floatArrayOf(241f + 47 * k, 381f))
                for (j in 0 until rows) for (i in 0 until cols) h.add(floatArrayOf(118f + i * dx, 480f + j * dy))
                fun id(i: Int, j: Int) = 3 + j * cols + i
                val bars = ArrayList<Bar>()
                val areas = ArrayList<Pair<Int, Area>>()
                for (attempt in 0 until 60) {
                    if (bars.size >= 5 + seed % 5) break
                    val i = rnd.nextInt(cols); val j = rnd.nextInt(rows)
                    val di = rnd.nextInt(-1, 2); val dj = rnd.nextInt(0, 2); val len = rnd.nextInt(1, 4)
                    if (di == 0 && dj == 0) continue
                    val i1 = i + di * len; val j1 = j + dj * len
                    if (i1 !in 0 until cols || j1 !in 0 until rows) continue
                    val through = (0..len).map { id(i + di * it, j + dj * it) }
                    val a = h[through.first()]; val b = h[through.last()]
                    val color = rnd.nextInt(0, 6)
                    val thick = if (rnd.nextInt(3) == 0) 66f else 46f
                    val bar = Bar(color, (a[0] + b[0]) / 2, (a[1] + b[1]) / 2, hypot(b[0] - a[0], b[1] - a[1]) + 58, thick, atan2(b[1] - a[1], b[0] - a[0]), through)
                    val area = Area(RoundRectangle2D.Float(-bar.w / 2 - 3, -bar.h / 2 - 3, bar.w + 6, bar.h + 6, 20f, 20f))
                    area.transform(AffineTransform.getRotateInstance(bar.angle.toDouble())); area.transform(AffineTransform.getTranslateInstance(bar.cx.toDouble(), bar.cy.toDouble()))
                    if (areas.any { (c, o) -> c == color && Area(o).also { it.intersect(area) }.let { !it.isEmpty } }) continue
                    // a screw next to a bar would have to go through its edge
                    if (h.indices.any { it !in through && area.intersects(h[it][0] - 15.0, h[it][1] - 15.0, 30.0, 30.0) }) continue
                    bars.add(bar); areas.add(color to area)
                }
                if (bars.size < 4) continue
                val used = bars.flatMap { it.through }.toSortedSet()
                val keep = (0..2) + used
                val g = SimGame(keep.map { h[it] }, (3 until keep.size).toList(), bars.map { Bar(it.color, it.cx, it.cy, it.w, it.h, it.angle, it.through.map(keep::indexOf)) })
                if (com.screwbot.core.solver.Planner(g.level).solve(400).complete) return g
            }
        }

        /** Level 13 of the video, hidden parts as they came to light in it. */
        fun level13(out: Int = 576, loseTap: Int = 0): SimGame {
            val h = listOf(241 to 381, 288 to 381, 334 to 381, 166 to 496, 288 to 545, 364 to 545, 409 to 496, 166 to 632, 217 to 632, 288 to 632, 409 to 632,
                166 to 767, 288 to 718, 364 to 718, 409 to 768).map { floatArrayOf(it.first.toFloat(), it.second.toFloat()) }
            fun bar(c: Int, a: Int, b: Int, vararg mid: Int): Bar {
                val dx = h[b][0] - h[a][0]; val dy = h[b][1] - h[a][1]
                return Bar(c, (h[a][0] + h[b][0]) / 2, (h[a][1] + h[b][1]) / 2, hypot(dx, dy) + (if (c == 3) 92 else 62), 46f, atan2(dy, dx), listOf(a, b) + mid.toList())
            }
            fun block(l: Int, t: Int, rr: Int, b: Int, vararg th: Int) = Bar(0, (l + rr) / 2f, (t + b) / 2f, (rr - l).toFloat(), (b - t).toFloat(), 0f, th.toList())
            // drawing order in the video: red, purple, blue, green, orange; colors stand for layers, so names differ here
            return SimGame(h, (3..14).toList(), listOf(
                block(143, 471, 332, 576, 3, 4), block(340, 473, 436, 571, 5, 6), block(145, 585, 241, 684, 7, 8), block(252, 582, 441, 686, 9, 10),
                block(143, 690, 332, 796, 11, 12), block(340, 696, 436, 796, 13, 14),
                bar(1, 9, 13), bar(2, 3, 11, 7), bar(2, 4, 12, 9), bar(2, 6, 14, 10),
                bar(3, 3, 6), bar(3, 11, 14), bar(5, 11, 6, 9),
            ), out, loseTap)
        }
    }
}
