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

/** One plate, at the place where it was when the plan started. [color] doubles as its layer. */
class Plate(val color: Int, val mask: Mask, holes: List<FloatArray> = emptyList()) {
    /** Holes in the plate (x, y), known because a screw went through them or the board's hole was visible. */
    val holes = holes.toMutableList()

    val comX: Float
    val comY: Float
    val cells: Int

    /** Outline points, half a cell inside the plate: x0, y0, x1, y1, … */
    val outline: FloatArray

    /** Distance from the center of gravity to the farthest point. */
    val radius: Float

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
    }
}

/** Rotation by [a] followed by a shift; maps a plate's original coordinates to its current place. */
class Pose(val a: Float, val tx: Float, val ty: Float) {
    private val c = cos(a)
    private val s = sin(a)

    /** Filled in by [Physics]: holes this plate closes / holes under it (bit masks). */
    internal var closes = 0L
    internal var over = 0L
    internal var id = -1
    fun x(px: Float, py: Float) = c * px - s * py + tx
    fun y(px: Float, py: Float) = s * px + c * py + ty
    fun invX(px: Float, py: Float) = c * (px - tx) + s * (py - ty)
    fun invY(px: Float, py: Float) = -s * (px - tx) + c * (py - ty)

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
 */
class Level(
    val xs: FloatArray,
    val ys: FloatArray,
    val r: Float,
    val occupied: Long,
    val plates: List<Plate>,
    val closed: Long = 0L,
) {
    val holeCount get() = xs.size

    fun dist(a: Int, b: Int) = hypot(xs[a] - xs[b], ys[a] - ys[b])

    companion object {
        const val MAX_HOLES = 64
        fun hypot(x: Float, y: Float) = sqrt(x * x + y * y)
    }
}
