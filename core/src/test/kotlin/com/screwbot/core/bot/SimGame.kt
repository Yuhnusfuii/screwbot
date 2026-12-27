package com.screwbot.core.bot

import com.screwbot.core.solver.Level
import com.screwbot.core.solver.Mask
import com.screwbot.core.solver.Physics.Companion.bit
import com.screwbot.core.solver.Plate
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
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot

/** A plate as designed: a bar or block with round corners, turned by [angle], with holes at board holes [through]. */
class Bar(val color: Int, val cx: Float, val cy: Float, val w: Float, val h: Float, val angle: Float, val through: List<Int>,
    /** Other shapes than bars, around (0, 0). */
    val outline: Area? = null)

/**
 * The game as seen in the reference video, drawn like it, with a virtual clock. Coordinates are those of the
 * video (576 px wide); [out] is the width of the screenshots.
 *
 * Only as good as what is known about the game: it can't replace a test on a phone.
 */
class SimGame(
    private val holes: List<FloatArray>, private val screws: List<Int>, private val bars: List<Bar>,
    private val out: Int = 576,
    /** Every n-th tap gets lost. */
    private val loseTap: Int = 0,
    /** Colors from the uppermost layer to the lowest one. */
    private val layers: List<Int> = COLORS.indices.toList(),
    /** Makes every game a little different: pushes, delays and lost taps (3 %). 0 = always the same. */
    noise: Int = 0,
) : BotEngine.Device {
    private val r = 14.5f
    private val rnd = if (noise == 0) null else kotlin.random.Random(noise)
    val level: Level
    private val world: World
    private val shapes: List<Area>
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
            val a = b.outline?.let { Area(it) } ?: Area(RoundRectangle2D.Float(-b.w / 2, -b.h / 2, b.w, b.h, 20f, 20f))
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
        world = World(level.xs, level.ys, r, plates, bars.map { it.through }, screws, rnd)
        world.advance(3000)
    }

    val platesLeft get() = world.bodies.count { it.alive }

    override fun now() = clock
    override suspend fun pause(ms: Long) = pass(ms)

    private fun pass(ms: Long) { clock += ms; world.advance(ms) }

    override suspend fun move(x1: Float, y1: Float, x2: Float, y2: Float, gapMs: Long): Boolean {
        tap(x1, y1); pass(gapMs); tap(x2, y2); return true
    }

    override suspend fun tap(x: Float, y: Float): Boolean {
        pass(45)
        if (loseTap > 0 && ++taps % loseTap == 0) return true
        rnd?.let { pass(it.nextLong(0, 25)); if (it.nextInt(100) < 3) return true }
        val f = 576f / out
        val h = holes.indices.minByOrNull { hypot(holes[it][0] - x * f, holes[it][1] - y * f) }!!
        if (hypot(holes[h][0] - x * f, holes[h][1] - y * f) > 1.3f * r) return true
        if (h in world.occupied) { selected = if (selected == h) -1 else h; return true }
        if (selected < 0) return true
        if (!visible(h)) {
            rejected++
            if (System.getenv("SIM_DEBUG") != null) println("SIM $clock rejected $selected>$h by " + bars.indices.filter { p -> world.pose(p) != null && level.plates[p].field.at(world.pose(p)!!.invX(holes[h][0], holes[h][1]), world.pose(p)!!.invY(holes[h][0], holes[h][1])) > -9 }.map { p -> "$p " + bars[p].through.minOf { q -> world.pose(p)!!.let { hypot(it.x(holes[q][0], holes[q][1]) - holes[h][0], it.y(holes[q][0], holes[q][1]) - holes[h][1]) } } })
            return true
        }
        world.move(selected, h); movedAt = clock; flying = h; selected = -1; moves++
        return true
    }

    /** Almost the same level: holes a few pixels off and, for odd [seed]s, left and right swapped. */
    fun variant(seed: Int, noise: Int): SimGame {
        val rnd = kotlin.random.Random(seed); val swap = seed % 2 != 0
        val h = holes.map { floatArrayOf((if (swap) 576f - it[0] else it[0]) + rnd.nextInt(-3, 4), it[1] + rnd.nextInt(-3, 4)) }
        val b = if (!swap) bars else bars.map { b -> Bar(b.color, 576f - b.cx, b.cy, b.w, b.h, -b.angle, b.through, b.outline?.createTransformedArea(AffineTransform.getScaleInstance(-1.0, 1.0))) }
        return SimGame(h, screws, b, out, loseTap, layers, noise)
    }

    private fun visible(h: Int): Boolean = shapes.indices.none { p ->
        val pose = pose(p) ?: return@none false
        val x = pose.invX(level.xs[h], level.ys[h]); val y = pose.invY(level.xs[h], level.ys[h])
        level.plates[p].field.at(x, y) > -0.85f * r && !world.inLine(p, h, 0.2f)
    }

    private fun pose(p: Int) = world.pose(p)

    override suspend fun screenshot(): PixelImage {
        // Android allows one every 333 ms
        pass(maxOf(60, lastShot + 333 - clock)); lastShot = clock; shots++
        return Screens.of(draw()).also { pass(60) }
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
        for (p in bars.indices.sortedBy { -layers.indexOf(bars[it].color) }) {
            val pose = pose(p) ?: continue
            val a = Area(shapes[p])
            for (h in bars[p].through) a.subtract(Area(Ellipse2D.Float(holes[h][0] - 11.5f, holes[h][1] - 11.5f, 23f, 23f)))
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
        for (h in world.occupied) {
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
        private class Design(val holes: List<FloatArray>, val screws: List<Int>, val bars: List<Bar>)
        private val designs = java.util.concurrent.ConcurrentHashMap<Pair<Int, Boolean>, Design>()

        /** [hard]: more plates and only two spare holes. */
        fun random(seed: Int, hard: Boolean = false, noise: Int = 0): SimGame =
            designs.getOrPut(seed to hard) { design(seed, hard) }.let { SimGame(it.holes, it.screws, it.bars, noise = noise) }

        private fun design(seed: Int, hard: Boolean): Design {
            val rnd = kotlin.random.Random(seed)
            while (true) {
                val cols = rnd.nextInt(3, 6); val rows = rnd.nextInt(3, 6)
                val dx = 340f / (cols - 1); val dy = 340f / (rows - 1)
                val h = ArrayList<FloatArray>()
                val spare = if (hard) 2 else 3
                for (k in 0 until spare) h.add(floatArrayOf(241f + 47 * k, 381f))
                for (j in 0 until rows) for (i in 0 until cols) h.add(floatArrayOf(118f + i * dx, 480f + j * dy))
                fun id(i: Int, j: Int) = spare + j * cols + i
                val bars = ArrayList<Bar>()
                val areas = ArrayList<Pair<Int, Area>>()
                for (attempt in 0 until 60) {
                    if (bars.size >= (if (hard) 8 + seed % 4 else 5 + seed % 5)) break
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
                if (bars.size < (if (hard) 7 else 4)) continue
                val used = bars.flatMap { it.through }.toSortedSet()
                val keep = (0 until spare) + used
                val g = Design(keep.map { h[it] }, (spare until keep.size).toList(), bars.map { Bar(it.color, it.cx, it.cy, it.w, it.h, it.angle, it.through.map(keep::indexOf)) })
                if (com.screwbot.core.solver.Planner(SimGame(g.holes, g.screws, g.bars).level).solve(400).complete) return g
            }
        }

        /** Level 13 of the video, hidden parts as they came to light in it. */
        fun level13(out: Int = 576, loseTap: Int = 0, noise: Int = 0): SimGame {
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
            ), out, loseTap, noise = noise)
        }

        /** A tree of three discs with four bars each, from a video of version 1.2.0 getting stuck. */
        fun tree(out: Int = 576, loseTap: Int = 0, noise: Int = 0): SimGame {
            val h = listOf(146 to 772, 288 to 670, 146 to 841, 146 to 702, 146 to 632, 430 to 632, 430 to 702, 430 to 493, 288 to 600, 288 to 472, 146 to 493, 288 to 810, 430 to 841, 288 to 741, 430 to 772, 288 to 531, 241 to 391, 288 to 391, 335 to 391)
                .map { floatArrayOf(it.first.toFloat(), it.second.toFloat()) }
            fun bar(c: Int, a: Int, b: Int) = (h[b][0] - h[a][0]).let { dx -> (h[b][1] - h[a][1]).let { dy -> Bar(c, (h[a][0] + h[b][0]) / 2, (h[a][1] + h[b][1]) / 2, hypot(dx, dy) + 52, 46f, atan2(dy, dx), listOf(a, b)) } }
            fun disc(a: Int, b: Int) = Bar(0, (h[a][0] + h[b][0]) / 2, (h[a][1] + h[b][1]) / 2, 0f, 0f, 0f, listOf(a, b), Area(Ellipse2D.Float(-62f, -62f, 124f, 124f)))
            return SimGame(h, (0..15).toList(), listOf(disc(9, 15), disc(1, 8), disc(11, 13),
                bar(1, 10, 15), bar(5, 15, 7), bar(1, 4, 1), bar(5, 1, 5), bar(6, 3, 8), bar(3, 8, 6), bar(6, 0, 1), bar(3, 1, 14), bar(6, 2, 13), bar(3, 13, 12), bar(1, 0, 11), bar(5, 11, 14),
            ), out, loseTap, layers = listOf(0, 6, 3, 1, 5, 2, 4, 7), noise = noise)
        }

        /** Like level 32, which version 1.3 lost 20 times: many screws, plates with up to five of them, the lowest ones partly guessed. */
        fun level32(out: Int = 576, loseTap: Int = 0, noise: Int = 0): SimGame {
            val h = listOf(228 to 450, 386 to 450, 153 to 521, 386 to 521, 153 to 665, 312 to 735, 386 to 593, 153 to 450, 312 to 521, 228 to 521, 228 to 735, 153 to 735, 386 to 735, 153 to 593,
                228 to 665, 312 to 450, 312 to 665, 386 to 665, 197 to 330, 295 to 330, 342 to 330, 244 to 330).map { floatArrayOf(it.first * 576f / 540, it.second * 576f / 540) }
            fun bar(c: Int, a: Int, b: Int, vararg mid: Int) = (h[b][0] - h[a][0]).let { dx -> (h[b][1] - h[a][1]).let { dy ->
                Bar(c, (h[a][0] + h[b][0]) / 2, (h[a][1] + h[b][1]) / 2, hypot(dx, dy) + (if (c == 3) 130 else 84), 46f, atan2(dy, dx), listOf(a, b) + mid.toList()) } }
            val arch = Area(Ellipse2D.Float(-81f, -81f, 162f, 162f)).also { it.subtract(Area(Ellipse2D.Float(-35f, -35f, 70f, 70f))); it.subtract(Area(java.awt.geom.Rectangle2D.Float(-90f, 5f, 180f, 90f)))
                it.add(Area(RoundRectangle2D.Float(-81f, -10f, 46f, 72f, 20f, 20f))); it.add(Area(RoundRectangle2D.Float(35f, -10f, 46f, 72f, 20f, 20f))) }
            return SimGame(h, (0..17).toList(), listOf(
                bar(2, 13, 15, 9), bar(2, 10, 6, 16), bar(0, 2, 3, 9, 8), bar(0, 4, 17, 14, 16), bar(6, 7, 1, 0, 15), bar(3, 7, 11, 2, 13, 4), bar(3, 1, 12, 3, 6, 17),
                Bar(3, (h[14][0] + h[16][0]) / 2, h[14][1] - 36, 0f, 0f, 0f, listOf(14, 16), arch),
                bar(5, 5, 17), bar(5, 4, 11), bar(5, 0, 9), bar(5, 8, 6), bar(5, 3, 15), bar(5, 10, 14), bar(1, 13, 6), bar(1, 11, 12, 5, 10),
            ), out, loseTap, layers = listOf(2, 0, 6, 3, 5, 1, 4, 7), noise = noise)
        }

        /** Level 15, from a video of the bot playing it. */
        fun level15(out: Int = 576, loseTap: Int = 0, noise: Int = 0): SimGame {
            val h = listOf(185 to 462, 161 to 734, 379 to 735, 355 to 463, 270 to 463, 313 to 549, 226 to 549, 401 to 594, 139 to 594, 226 to 637, 313 to 637, 237 to 353, 303 to 353)
                .map { floatArrayOf(it.first * 576f / 540, it.second * 576f / 540) }
            fun bar(c: Int, a: Int, b: Int, extra: Float = 56f, th: List<Int> = listOf(a, b)) = (h[b][0] - h[a][0]).let { dx -> (h[b][1] - h[a][1]).let { dy ->
                Bar(c, (h[a][0] + h[b][0]) / 2, (h[a][1] + h[b][1]) / 2, hypot(dx, dy) + extra, 46f, atan2(dy, dx), th) } }
            /** Two crossing bars: from [top] to [foot], and from [inner] outwards. */
            fun cross(top: Int, foot: Int, inner: Int, ox: Float, oy: Float): Bar {
                val a = Area()
                for (e in listOf(h[top] to h[foot], h[inner] to floatArrayOf(ox, oy))) {
                    val dx = e.second[0] - e.first[0]; val dy = e.second[1] - e.first[1]
                    val one = Area(RoundRectangle2D.Float(-hypot(dx, dy) / 2 - 26, -23f, hypot(dx, dy) + 52, 46f, 20f, 20f))
                    one.transform(AffineTransform.getRotateInstance(atan2(dy, dx).toDouble()))
                    one.transform(AffineTransform.getTranslateInstance((e.first[0] + e.second[0]) / 2.0, (e.first[1] + e.second[1]) / 2.0))
                    a.add(one)
                }
                return Bar(3, 0f, 0f, 0f, 0f, 0f, listOf(top, foot, inner), a)
            }
            val star = java.awt.geom.GeneralPath()
            for (k in 0 until 10) {
                val q = if (k % 2 == 0) 78.0 else 46.0; val a = -PI / 2 + k * PI / 5
                if (k == 0) star.moveTo(q * cos(a), q * kotlin.math.sin(a)) else star.lineTo(q * cos(a), q * kotlin.math.sin(a))
            }
            star.closePath()
            val body = Area(star).also { it.add(Area(BasicStroke(16f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND).createStrokedShape(star))) }
            return SimGame(h, (0..10).toList(), listOf(
                bar(2, 6, 10), bar(0, 5, 9), bar(6, 0, 6), bar(6, 3, 5), bar(6, 9, 10, 100f), bar(6, 1, 2, 100f),
                cross(0, 8, 6, 97f, 507f), cross(3, 7, 5, 479f, 507f),
                bar(5, 6, 5), bar(5, 9, 1), bar(5, 10, 2), bar(1, 0, 3, 90f, listOf(0, 4, 3)),
                Bar(1, 288f, 703f, 0f, 0f, 0f, listOf(9, 10), body),
            ), out, loseTap, layers = listOf(2, 0, 6, 3, 5, 1, 4, 7), noise = noise)
        }
    }
}
