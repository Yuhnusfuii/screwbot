package com.screwbot.core.solver

import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/** Area covered by a plate, as a coarse bitmap ([cell] pixels per cell) in board coordinates. */
class Mask(val x0: Float, val y0: Float, val cell: Float, val w: Int, val h: Int, val bits: BooleanArray) {
    fun contains(x: Float, y: Float): Boolean {
        val i = ((x - x0) / cell).let { if (it < 0f) return false else it.toInt() }
        val j = ((y - y0) / cell).let { if (it < 0f) return false else it.toInt() }
        return i < w && j < h && bits[j * w + i]
    }

    fun at(i: Int, j: Int) = i in 0 until w && j in 0 until h && bits[j * w + i]
}

/** Distance to the edge of a [Mask]: positive inside, negative outside (exact up to [PAD] pixels away). */
class Field(m: Mask) {
    private val pad = (PAD / m.cell).toInt() + 1
    private val w = m.w + 2 * pad
    private val h = m.h + 2 * pad
    private val cell = m.cell
    private val x0 = m.x0 - pad * cell
    private val y0 = m.y0 - pad * cell
    private val d: FloatArray

    init {
        val on = BooleanArray(w * h) { m.at(it % w - pad, it / w - pad) }
        val inside = distance(on, true); val outside = distance(on, false)
        d = FloatArray(w * h) { (if (on[it]) inside[it] - 0.5f else 0.5f - outside[it]) * cell }
    }

    private fun distance(on: BooleanArray, value: Boolean): FloatArray {
        val o = FloatArray(w * h) { if (on[it] == value) 1e6f else 0f }
        for (y in 1 until h) for (x in 1 until w - 1) { val i = y * w + x; o[i] = minOf(o[i], minOf(o[i - 1], o[i - w]) + 1f, minOf(o[i - w - 1], o[i - w + 1]) + 1.4142f) }
        for (y in h - 2 downTo 0) for (x in w - 2 downTo 1) { val i = y * w + x; o[i] = minOf(o[i], minOf(o[i + 1], o[i + w]) + 1f, minOf(o[i + w + 1], o[i + w - 1]) + 1.4142f) }
        return o
    }

    fun at(x: Float, y: Float): Float {
        val u = (x - x0) / cell - 0.5f; val v = (y - y0) / cell - 0.5f
        if (u < 1f || v < 1f || u >= w - 2f || v >= h - 2f) return -PAD
        val i = u.toInt(); val j = v.toInt(); val a = u - i; val b = v - j; val k = j * w + i
        return (d[k] * (1 - a) + d[k + 1] * a) * (1 - b) + (d[k + w] * (1 - a) + d[k + w + 1] * a) * b
    }

    companion object { const val PAD = 32f }
}

/** One plate, at the place where it was when the plan started. [color] doubles as its layer. */
class Plate(val color: Int, val mask: Mask, holes: List<FloatArray> = emptyList()) {
    /** Holes in the plate (x, y), known because a screw went through them or the board's hole was visible. */
    val holes = holes.toMutableList()
    /** Cells that were really visible, not guessed. */
    var visible = 0

    val comX: Float
    val comY: Float
    val cells: Int

    /** Outline points, half a cell inside the plate: x0, y0, x1, y1, … */
    val outline: FloatArray

    /** Distance from the center of gravity to the farthest point. */
    val radius: Float

    /** Moment of inertia divided by the mass. */
    val gyration: Float

    val field by lazy { Field(mask) }

    init {
        var sx = 0f; var sy = 0f; var n = 0
        val edge = ArrayList<Float>()
        for (j in 0 until mask.h) for (i in 0 until mask.w) if (mask.bits[j * mask.w + i]) {
            val x = mask.x0 + (i + .5f) * mask.cell
            val y = mask.y0 + (j + .5f) * mask.cell
            sx += x; sy += y; n++
            if (!mask.at(i - 1, j) || !mask.at(i + 1, j) || !mask.at(i, j - 1) || !mask.at(i, j + 1)) { edge.add(x); edge.add(y) }
        }
        cells = n
        comX = sx / maxOf(n, 1); comY = sy / maxOf(n, 1)
        outline = edge.toFloatArray()
        var far = 0f
        for (i in outline.indices step 2) far = maxOf(far, Level.hypot(outline[i] - comX, outline[i + 1] - comY))
        radius = far + mask.cell
        var turn = 0f
        for (j in 0 until mask.h) for (i in 0 until mask.w) if (mask.bits[j * mask.w + i]) {
            val x = mask.x0 + (i + .5f) * mask.cell - comX; val y = mask.y0 + (j + .5f) * mask.cell - comY
            turn += x * x + y * y
        }
        gyration = turn / maxOf(n, 1) + 1f
    }
}

/** Rotation by [a] followed by a shift; maps a plate's original coordinates to its current place. */
class Pose(val a: Float, val tx: Float, val ty: Float) {
    private val c = cos(a)
    private val s = sin(a)

    /** Filled in by [Physics]: holes this plate closes / holes under it (bit masks). */
    internal var closes = 0L
    internal var over = 0L
    /** Holes this plate is on or close to, even if one of its own holes is there. */
    internal var close = 0L
    internal var id = -1
    fun x(px: Float, py: Float) = c * px - s * py + tx
    fun y(px: Float, py: Float) = s * px + c * py + ty
    fun invX(px: Float, py: Float) = c * (px - tx) + s * (py - ty)
    fun invY(px: Float, py: Float) = -s * (px - tx) + c * (py - ty)

    /** Direction ([vx], [vy]) of the plate, on the board. */
    fun dirX(vx: Float, vy: Float) = c * vx - s * vy
    fun dirY(vx: Float, vy: Float) = s * vx + c * vy

    /** This pose turned by another [da] around the board point ([px], [py]). */
    fun turned(da: Float, px: Float, py: Float): Pose {
        val cd = cos(da); val sd = sin(da)
        val x = tx - px; val y = ty - py
        return Pose(a + da, cd * x - sd * y + px, sd * x + cd * y + py)
    }
}

/** Move the screw in hole [from] to hole [to] (indices into [Level.xs]). */
data class Move(val from: Int, val to: Int)

/**
 * A board to solve.
 *
 * @param r radius of a screw
 * @param occupied bit i = there is a screw in hole i
 * @param closed bit i = hole i can't be seen although no known plate covers it: never use it
 * @param still bit p = plate p was seen lying still, whatever [Physics] would expect
 */
class Level(
    val xs: FloatArray,
    val ys: FloatArray,
    val r: Float,
    val occupied: Long,
    val plates: List<Plate>,
    val closed: Long = 0L,
    val still: Long = 0L,
) {
    val holeCount get() = xs.size

    fun dist(a: Int, b: Int) = hypot(xs[a] - xs[b], ys[a] - ys[b])

    companion object {
        const val MAX_HOLES = 64
        fun hypot(x: Float, y: Float) = sqrt(x * x + y * y)
    }
}
