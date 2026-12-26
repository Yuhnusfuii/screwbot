package com.screwbot.core.bot

import com.screwbot.core.solver.Move
import com.screwbot.core.solver.Physics.Companion.bit
import com.screwbot.core.solver.Planner
import com.screwbot.core.vision.BoardDetector
import com.screwbot.core.vision.DetectedBoard
import com.screwbot.core.vision.LevelBuilder
import com.screwbot.core.vision.PixelImage

/**
 * Plays levels: look → plan → move screws → look again.
 *
 * Levels are timed, so moves that can't disturb each other are tapped in one go, and a complete plan is kept as long
 * as the board looks as expected. Whatever turns out differently (hidden plates!) leads to a new plan.
 */
class BotEngine(private val tuning: Tuning, private val ui: Ui, private val device: () -> Device?) {

    interface Device {
        suspend fun screenshot(): PixelImage?
        /** Taps a screw, then its new hole [gapMs] later. Screen pixels. */
        suspend fun move(x1: Float, y1: Float, x2: Float, y2: Float, gapMs: Long): Boolean
        suspend fun tap(x: Float, y: Float): Boolean
        fun now(): Long
        suspend fun pause(ms: Long)
    }

    interface Tuning {
        /** Pause between tapping a screw and tapping its hole. */
        val tapGapMs: Long
    }

    interface Ui {
        fun status(text: String)
        fun board(board: DetectedBoard?, holes: LevelBuilder?, next: Move?)
        fun trace(text: String) = Unit
        suspend fun beforeCapture()
        suspend fun afterCapture()
        suspend fun beforeTaps()
        suspend fun afterTaps()
    }

    private val holes = LevelBuilder()
    private val visited = HashSet<Long>()
    /** Boards where an earlier attempt at this level got stuck. */
    private val dead = HashSet<Long>()
    private val trail = ArrayList<Long>()
    /** Moves the game refused, and after how many moves that was. They are left alone for a while. */
    private val banned = HashMap<Move, Int>()
    private var startScrews = 0L
    private var screwCount = 0

    private var plan: Planner.Plan? = null
    private var planner: Planner? = null
    private var step = 0
    private var last: Move? = null
    private var expected = 0L
    private var odd = 0
    private var failures = 0
    /** Holes that didn't become free as predicted, and after how many moves that was. */
    private val mistrusted = HashMap<Int, Int>()
    /** Grows when taps get lost, shrinks again when they work. */
    private var slow = 1f
    private var good = 0
    private var done = 0

    /** Plays until the user stops it or no board shows up for a long time. */
    suspend fun auto() = run(single = false)

    /** Makes one move. */
    suspend fun step() = run(single = true)

    private suspend fun run(single: Boolean) {
        val dev = device() ?: return ui.status("⚠ Chưa bật trợ năng / Accessibility is off")
        plan = null; last = null
        var lastBoard = dev.now()
        var stuckSince = -1L
        var blocked = 0
        while (true) {
            val full = plan == null
            val d = look(dev, full)
            if (d == null || full && d.plates.isEmpty()) {
                plan = null; last = null
                if (single || dev.now() - lastBoard > IDLE_LIMIT_MS) return ui.status(if (d == null) "❓ Không thấy bàn chơi / No board found" else "🎉 Xong / Done")
                ui.status(if (d == null) "🔎 Đang chờ bàn chơi… / Waiting for a board…" else "🎉 Xong, chờ level sau / Done, waiting for the next level")
                ui.board(null, null, null)
                dev.pause(WAIT_MS)
                continue
            }
            lastBoard = dev.now()
            if (!holes.sameLevel(d)) newLevel()
            if (holes.holeCount == 0) {
                // levels slide in: start when two pictures in a row show the same
                val again = look(dev, true)
                if (again == null || again.discs.size != d.discs.size || !same(d, again)) { plan = null; dev.pause(80); continue }
                holes.read(d)
                val seen = holes.read(again)
                startScrews = seen.screws; screwCount = bitCount(seen.screws)
                plan(again, seen)
                if (!act(dev, again, seen, single)) continue
                if (single) return
                continue
            }

            val seen = holes.read(d)
            if (last == null && seen.screws == startScrews && trail.size > 1) restarted()
            if (last != null && !worked(dev, d, seen)) continue
            if (plan == null || step >= plan!!.moves.size) {
                if (!full) { plan = null; continue } // planning needs a complete picture
                plan(d, seen)
            }
            val p = plan!!
            if (p.moves.isEmpty()) {
                plan = null
                if (stuckSince < 0) stuckSince = dev.now()
                if (single || dev.now() - stuckSince > STUCK_MS) {
                    dead.addAll(trail.takeLast(5))
                    return ui.status("🧩 Bí nước – chơi lại màn rồi bấm Auto, bot sẽ thử cách khác / Stuck – restart the level and press Auto, the bot tries another way")
                }
                mistrusted.clear(); banned.clear()
                ui.status("⏳ Chờ thanh ngừng đung đưa… / Waiting for plates to settle…")
                dev.pause(350)
                continue
            }
            if (act(dev, d, seen, single)) {
                stuckSince = -1L; blocked = 0
                if (single) return
            } else if (++blocked >= 3) {
                // it should have become free by now: do something else first
                mistrusted[p.moves[step].to] = done; plan = null; blocked = 0
            }
        }
    }

    /** Did the last moves work? If not, starts to repair that and returns false. */
    private suspend fun worked(dev: Device, d: DetectedBoard, seen: LevelBuilder.Seen): Boolean {
        val m = last!!
        if (seen.screws == expected) {
            if (++good > 1) slow = maxOf(1f, slow * 0.8f)
            last = null; odd = 0
            return true
        }
        odd++
        ui.trace("unexpected ($odd) after $m: seen ${seen.screws.toString(2)} expected ${expected.toString(2)}")
        if (odd == 1) { dev.pause(100); return false } // still in the air?
        good = 0
        slow = minOf(slow * 1.25f, 2f)
        if (bitCount(seen.screws) < screwCount && seen.screws and bit(m.from) == 0L && seen.screws and bit(m.to) == 0L && odd <= 4) {
            // the screw is lifted but was not put down: once more, then put it back
            val target = if (seen.open and bit(m.to) != 0L && odd == 2) m.to else m.from
            if (target == m.from) banned[m] = done
            taps(dev) { dev.tap(holes.x(target) * d.scale, holes.y(target) * d.scale) }
            dev.pause((SETTLE_MS * slow).toLong())
            return false
        }
        if (seen.screws and bit(m.from) != 0L && ++failures > 2) { banned[m] = done; failures = 0 }
        plan = null; last = null; odd = 0
        return false
    }

    /** Makes the next moves of the plan; false if the next hole is covered right now. */
    private suspend fun act(dev: Device, d: DetectedBoard, seen: LevelBuilder.Seen, single: Boolean): Boolean {
        val p = plan!!
        if (p.moves.isEmpty()) return false
        if (seen.open and bit(p.moves[step].to) == 0L) { ui.trace("hole ${p.moves[step].to} is covered"); return false }
        val n = if (single) 1 else batch(p, seen.open)
        ui.trace("move ${p.moves.subList(step, step + n).map { "${it.from}>${it.to}" }} of ${p.moves.size - step} complete=${p.complete}")
        ui.board(d, holes, p.moves[step])
        taps(dev) {
            for (k in 0 until n) {
                val m = p.moves[step + k]
                dev.move(holes.x(m.from) * d.scale, holes.y(m.from) * d.scale, holes.x(m.to) * d.scale, holes.y(m.to) * d.scale, (tuning.tapGapMs * slow).toLong())
                if (k < n - 1) dev.pause((MOVE_GAP_MS * slow).toLong())
            }
        }
        last = p.moves[step + n - 1]
        step += n; done += n
        expected = p.states[step].occupied
        visited.add(expected); trail.add(expected)
        ui.status("🔩 $done vít / screws · còn ${p.moves.size - step} bước / moves left${if (p.complete) "" else "+"}")
        // hidden plates come to light when one falls: an incomplete plan is only good until then
        if (!p.complete && plates(p, step) < plates(p, step - n)) step = p.moves.size
        dev.pause((SETTLE_MS * slow).toLong())
        return true
    }

    private fun bitCount(m: Long) = java.lang.Long.bitCount(m)

    /** Plates left after [k] moves, without those of which only a corner is known. */
    private fun plates(p: Planner.Plan, k: Int) = p.states[k].poses.indices.count { p.states[k].poses[it] != null && p.states[0].resting and bit(it) == 0L }

    private suspend fun look(dev: Device, full: Boolean): DetectedBoard? {
        ui.beforeCapture()
        val img = try { dev.screenshot() } finally { ui.afterCapture() } ?: return null
        return if (full) BoardDetector.detect(img, holes.panel) else BoardDetector.follow(img, holes.panel)
    }

    private suspend fun taps(dev: Device, block: suspend () -> Unit) {
        ui.beforeTaps()
        try { block() } finally { ui.afterTaps() }
    }

    private fun same(a: DetectedBoard, b: DetectedBoard) = a.discs.all { p ->
        b.discs.any { it.screw == p.screw && Math.abs(it.x - p.x) < 0.2f * a.r && Math.abs(it.y - p.y) < 0.2f * a.r }
    }

    private fun newLevel() {
        last = null; odd = 0; mistrusted.clear()
        holes.reset(); visited.clear(); dead.clear(); trail.clear(); banned.clear(); mistrusted.clear(); plan = null; done = 0
    }

    /** Same level from the beginning: stay away from where it went wrong. */
    private fun restarted() {
        visited.clear(); trail.clear(); banned.clear(); mistrusted.clear(); plan = null; done = 0
    }

    private fun plan(d: DetectedBoard, seen: LevelBuilder.Seen) {
        val level = holes.level(d, seen, mistrusted.filterValues { done - it < MISTRUST_MOVES }.keys.fold(0L) { m, h -> m or bit(h) })
        val pl = Planner(level, visited + dead, banned.filterValues { done - it < BAN_MOVES }.keys, seen.open)
        planner = pl
        plan = pl.solve(PLAN_BUDGET_MS)
        step = 0
        ui.trace("plan ${plan!!.moves.size} complete=${plan!!.complete} progress=${plan!!.progress} ${plan!!.explored} nodes ${plan!!.timeMs}ms plates ${d.plates.map { BoardDetector.colorName(it.color) }}")
        if (trail.isEmpty()) trail.add(seen.screws)
        visited.add(seen.screws)
        ui.board(d, holes, plan!!.moves.firstOrNull())
    }

    /** How many of the next moves can be made without looking in between. */
    private fun batch(p: Planner.Plan, open: Long): Int {
        val ph = planner!!.physics
        var n = 1
        while (n < MAX_BATCH && step + n < p.moves.size) {
            val m = p.moves[step + n]
            if (open and bit(m.to) == 0L) break
            var ok = true
            for (k in step..step + n) {
                val s = p.states[k]
                for (i in s.poses.indices) {
                    if (s.poses[i] == null) continue
                    if (ph.isLoose(s, i) && ph.sweeps(s, i, m.to)) ok = false
                    // a plate that fell out passes the holes below it
                    if (k > step && p.states[k].poses[i] != null && k < step + n && p.states[k + 1].poses[i] == null && ph.below(i, m.to)) ok = false
                }
            }
            if (p.states[step + 1].poses.indices.any { p.states[step].poses[it] != null && p.states[step + 1].poses[it] == null && ph.below(it, m.to) }) ok = false
            if (!ok) break
            if (!p.complete && plates(p, step + n) < plates(p, step)) break
            n++
        }
        return n
    }

    companion object {
        const val DEFAULT_TAP_GAP_MS = 90L
        private const val MOVE_GAP_MS = 130L
        /** A screw flies for ~170 ms. */
        private const val SETTLE_MS = 260L
        private const val PLAN_BUDGET_MS = 500L
        private const val MAX_BATCH = 4
        private const val BAN_MOVES = 8
        private const val MISTRUST_MOVES = 4
        private const val WAIT_MS = 500L
        private const val IDLE_LIMIT_MS = 120_000L
        private const val STUCK_MS = 6_000L
    }
}
