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
class BotEngine(private val tuning: Tuning, private val ui: Ui, private val memory: Memory = Memory(), private val device: () -> Device?) {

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
        /** How long to look for a way in a simulation after a lost game. */
        val rehearseMs: Long get() = 0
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
    /** Boards of this game and how many plates were left. */
    private val visited = HashMap<Long, Int>()
    /** Plates left, and how many of them were there when the plan was made. */
    private var left = 0
    private var planLeft = 0
    /** What is known about this level from earlier games. */
    private var known: Memory.Level? = null
    /** The moves of this game that worked, and how many of them belong to the last taps. */
    private val steps = ArrayList<Memory.Step>()
    private var fresh = 0
    /** Boards where the known way didn't work this time. */
    private val lostWay = HashSet<Long>()
    /** Nothing should be left after the last move. */
    private var finishing = false
    /** How often there was nothing left to do since a move last worked. */
    private var dry = 0
    /** Fewest plates seen so far, and the number of moves when that was. */
    private var fewest = Int.MAX_VALUE
    private var fewestAt = 0
    /** Moves the game refused, and after how many moves that was. They are left alone for a while. */
    private val banned = HashMap<Move, Int>()
    private var startScrews = 0L
    private var screwCount = 0

    private var plan: Planner.Plan? = null
    private var planner: Planner? = null
    private var step = 0
    private var last: Move? = null
    /** The last complete picture since the last tap. */
    private var before: DetectedBoard? = null
    private var expected = 0L
    /** The next picture has to show whether a plate has left the next hole. */
    private var away = false
    private var odd = 0
    private var waits = 0
    private var failures = 0
    /** Holes that didn't become free as predicted, and after how many moves that was. */
    private val mistrusted = HashMap<Int, Int>()
    /** Holes that look free but were not accepted. */
    private val refused = HashMap<Int, Int>()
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
        plan = null; last = null; before = null; away = false
        var lastBoard = dev.now()
        var stuckSince = -1L
        dry = 0
        var blocked = 0
        while (true) {
            val full = plan == null || away
            val d = look(dev, full)
            if (d == null || full && d.plates.isEmpty()) {
                // a dialog over the board (time is up) hides plates too, but also screws
                if (d != null && steps.isNotEmpty() && (finishing || d.screws.size == screwCount)) over(true)
                plan = null; last = null
                if (single || dev.now() - lastBoard > IDLE_LIMIT_MS) return ui.status(if (blind) BLIND else if (d == null) "❓ Không thấy bàn chơi / No board found" else "🎉 Xong / Done")
                ui.status(if (blind) BLIND else if (d == null) "🔎 Đang chờ bàn chơi… / Waiting for a board…" else "🎉 Xong, chờ level sau / Done, waiting for the next level")
                ui.board(null, null, null)
                dev.pause(WAIT_MS)
                continue
            }
            lastBoard = dev.now()
            if (!holes.sameLevel(d)) { if (finishing) over(true); newLevel() }
            if (holes.holeCount == 0) {
                // levels slide in: start when two pictures in a row show the same
                val again = look(dev, true)
                if (again == null || again.discs.size != d.discs.size || !same(d, again)) { plan = null; dev.pause(80); continue }
                recognize(again)
                holes.read(d)
                val seen = holes.read(again)
                screwCount = bitCount(seen.screws)
                startScrews = known?.start ?: seen.screws
                if (known == null) known = Memory.Level(again.panel.width, again.panel.height, seen.screws, again.plates.map { it.color }.toSet()).also { memory.add(it) }
                ui.trace("level: ${known!!.games} games, ${known!!.wins} won")
                before = d; left = count(again)
                if (!single && follow(dev, again, seen)) continue
                plan(again, seen)
                if (!act(dev, again, seen, single)) continue
                if (single) return
                continue
            }

            val seen = trust(holes.read(d))
            if (steps.isNotEmpty() && (last == null && seen.screws == startScrews || bitCount(seen.screws and board.inv()) > 2 && bitCount(seen.screws and expected.inv()) > 2)) {
                val lost = !finishing
                restarted()
                // the clock only starts with the first move
                if (lost && !single) { rehearse(dev); plan = null; continue }
                if (!full) continue
            }
            if (last != null && !worked(dev, d, seen)) continue
            if (d.plates.isNotEmpty()) left = count(d)
            board = seen.screws; visit(board)
            known?.free(board, seen.open)
            if (missing.isNotEmpty()) {
                val m = missing; missing = emptyList()
                if (!single && m.all { seen.open and bit(it.to) != 0L }) {
                    ui.trace("again ${m.map { "${it.from}>${it.to}" }}")
                    plan = null; make(dev, d, m, seen.screws); dev.pause((SETTLE_MS * slow).toLong())
                    continue
                }
            }
            if (!single && !away) {
                val n = blocked
                if (follow(dev, d, seen)) { blocked = 0; stuckSince = -1L; continue }
                if (waitsForKnown) { blocked = n; dev.pause(60); continue }
            }
            if (plan == null || step >= plan!!.moves.size) {
                away = false
                if (!full) { plan = null; continue } // planning needs a complete picture
                finishing = false // there still are plates
                val n = count(d)
                if (n < fewest) { fewest = n; fewestAt = done }
                if (done - fewestAt > MAX_IDLE && !single) {
                    ui.trace("$n plates since ${done - fewestAt} moves")
                    if (!stuck(dev)) return
                    continue
                }
                // unclear what is going on: look twice to see what moves
                val first = before
                plan(d, seen)
                before = d
                swinging = first != null && moved(first, d)
                // a hole that a swinging plate leaves free: now or never
                val now = plan!!.snap && plan!!.timeMs <= 100
                if (!now && !plan!!.complete && (first == null || !plan!!.progress && moved(first, d) && waits++ < MAX_WAITS)) { plan = null; continue }
                waits = 0
            }
            val p = plan!!
            if (p.moves.isEmpty()) {
                plan = null
                if (stuckSince < 0) stuckSince = dev.now()
                ui.trace("no move: ${seen.open.toString(2)} open")
                if (single) return ui.status("🧩 Bí nước / Stuck")
                if (dev.now() - stuckSince > (if (swinging) SWING_MS else STUCK_MS) || dry > MAX_DRY) {
                    if (!stuck(dev)) return
                    stuckSince = -1L; blocked = 0; dry = 0
                    continue
                }
                if (!swinging) dry++
                mistrusted.clear(); banned.clear(); refused.clear()
                ui.status("⏳ Chờ thanh ngừng đung đưa… / Waiting for plates to settle…")
                dev.pause(if (swinging) 30 else 350)
                continue
            }
            if (!single && !full && leaves(p, step)) { away = true; continue }
            if (full && away && stillThere(p, d)) {
                // the plate that should have swung away takes its time
                away = false
                val first = before
                before = d
                // it hasn't moved between two pictures: something else holds it
                if (++blocked < 9 && (first == null || moved(first, d))) { ui.trace("waiting for hole ${p.moves[step].to}"); dev.pause(60); continue }
                blocked = 0; plan = null; continue
            }
            away = false
            // the plate has swung on while the plan was made
            if (p.snap && step == 0 && planned && p.timeMs > 100) { planned = false; continue }
            planned = false
            if (act(dev, d, seen, single)) {
                stuckSince = -1L; blocked = 0
                if (single) return
            } else if (++blocked >= if (p.snap && step == 0) 6 else 3) {
                // it should have become free by now: do something else first
                mistrusted[p.moves[step].to] = done; plan = null; blocked = 0
                known?.covered(seen.screws, p.moves[step].to)
            }
        }
    }

    /** Did the last moves work? If not, starts to repair that and returns false. */
    private suspend fun worked(dev: Device, d: DetectedBoard, seen: LevelBuilder.Seen): Boolean {
        val m = last!!
        if (seen.screws == expected) {
            if (++good > 1) slow = maxOf(1f, slow * 0.8f)
            last = null; odd = 0; dry = 0; fresh = 0; repairs = 0
            return true
        }
        odd++
        ui.trace("unexpected ($odd) after $m: seen ${seen.screws.toString(2)} expected ${expected.toString(2)}")
        if (odd == 1) { dev.pause(100); return false } // still in the air?
        good = 0
        slow = minOf(slow * 1.25f, 2f)
        if (bitCount(seen.screws) < screwCount && seen.screws and bit(m.from) == 0L && seen.screws and bit(m.to) == 0L && odd <= 5) {
            // the screw is lifted but was not put down: once more, then put it back
            val target = if (seen.open and bit(m.to) != 0L && odd == 2) m.to else m.from
            if (target == m.from) { banned[m] = done; refused[m.to] = done }
            taps(dev) { dev.tap(holes.x(target) * d.scale, holes.y(target) * d.scale) }
            dev.pause((SETTLE_MS * slow).toLong())
            return false
        }
        if (seen.screws and bit(m.from) != 0L && ++failures > 2) { banned[m] = done; failures = 0 }
        // only the moves that were really made count
        val tried = steps.takeLast(fresh)
        repeat(minOf(fresh, steps.size)) { steps.removeAt(steps.size - 1) }
        var from = tried.firstOrNull()?.board ?: 0L
        for (s in tried) if (seen.screws and bit(s.move.from) == 0L && seen.screws and bit(s.move.to) != 0L) steps.add(Memory.Step(from, s.move, false, s.gap, s.left).also { from = it.after })
        // a tap got lost: do what is missing before anything else
        if (repairs++ < 2) missing = tried.map { it.move }.filter { seen.screws and bit(it.from) != 0L && seen.screws and bit(it.to) == 0L && refused[it.to] != done }
        if (refused[m.to] == done) known?.refused(from, m)
        fresh = 0; finishing = false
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
        make(dev, d, p.moves.subList(step, step + n), seen.screws) { plates(p, step + it) + planLeft - plates(p, 0) }
        step += n
        left = plates(p, step) + planLeft - plates(p, 0)
        finishing = p.complete && step == p.moves.size
        ui.status("🔩 $done vít / screws · còn ${p.moves.size - step} bước / moves left${if (p.complete) "" else "+"}")
        // hidden plates come to light when one falls: an incomplete plan is only good until then
        if (!p.complete && plates(p, step) < plates(p, step - n)) step = p.moves.size
        dev.pause((SETTLE_MS * slow).toLong())
        return true
    }

    /** Taps [moves] one after the other. */
    private suspend fun make(dev: Device, d: DetectedBoard, moves: List<Move>, from: Long, plates: (Int) -> Int = { left }) {
        val n = moves.size
        val gap = if (steps.isEmpty()) 0 else (dev.now() - lastMake).toInt()
        lastMake = dev.now()
        taps(dev) {
            for (k in 0 until n) {
                val m = moves[k]
                dev.move(holes.x(m.from) * d.scale, holes.y(m.from) * d.scale, holes.x(m.to) * d.scale, holes.y(m.to) * d.scale, (tuning.tapGapMs * slow).toLong())
                if (k < n - 1) dev.pause((MOVE_GAP_MS * slow).toLong())
            }
        }
        last = moves.last(); done += n; fresh = n
        expected = from
        moves.forEachIndexed { k, m -> steps.add(Memory.Step(expected, m, k < n - 1, if (k == 0) gap else 0, plates(k)).also { expected = it.after }) }
    }

    /** When the last taps began. */
    private var lastMake = 0L
    /** Moves of the last batch that didn't happen. */
    private var missing: List<Move> = emptyList()
    private var repairs = 0

    /** Plates were moving when the bot looked last. */
    private var swinging = false
    /** The plan is new. */
    private var planned = false
    private var waitsForKnown = false
    private var knownBlocked = 0

    /** Goes on like in an earlier game that was won. Returns false if there is none or its next hole is covered. */
    private suspend fun follow(dev: Device, d: DetectedBoard, seen: LevelBuilder.Seen): Boolean {
        waitsForKnown = false
        val l = known ?: return false
        if (seen.screws in lostWay) return false
        val moves = ArrayList<Move>()
        var whole = true
        var b = seen.screws
        while (moves.size < MAX_BATCH) {
            val (m, e) = l.known(b, left, visited) ?: break
            if (seen.open and bit(m.to) == 0L) { whole = false; break }
            moves.add(m)
            b = (b and bit(m.from).inv()) or bit(m.to)
            if (!e.joined) break
        }
        if (moves.isEmpty()) {
            if (l.known(b, left, visited) == null) return false
            // plates swing a little differently every time: give them a moment
            if (++knownBlocked < 8) { waitsForKnown = true; return false }
            l.known(b, left, visited)?.let { l.covered(b, it.first.to) }
            ui.trace("the known way is blocked"); lostWay.add(seen.screws); knownBlocked = 0
            return false
        }
        // half of what was done in one go is something else: rather wait a little
        if (!whole && ++knownBlocked < WHOLE) { waitsForKnown = true; return false }
        // the same rhythm as then: swinging plates are where they were
        val rest = l.known(seen.screws, left, visited)!!.second.gap.coerceAtMost(MAX_GAP_MS) - (dev.now() - lastMake)
        if (steps.isNotEmpty() && rest > 80) { dev.pause(rest - 60); waitsForKnown = true; return false }
        knownBlocked = 0; fewestAt = done
        plan = null; away = false
        ui.trace("known ${moves.map { "${it.from}>${it.to}" }}")
        ui.board(d, holes, moves[0])
        make(dev, d, moves, seen.screws)
        finishing = l.known(b, left, visited) == null
        ui.status("🧠 $done vít / screws · đi theo cách đã thắng / a way that has worked")
        dev.pause((SETTLE_MS * slow).toLong())
        return true
    }

    private fun visit(board: Long) { visited[board] = minOf(left, visited[board] ?: left) }

    /** Plates of [d], without fragments. */
    private fun count(d: DetectedBoard) = d.plates.count { it.cells * it.mask.cell * it.mask.cell > 8 * d.r * d.r }

    /** Holes that look as if a plate covers them a little are tried, too, unless the game has just refused them. */
    private fun trust(s: LevelBuilder.Seen): LevelBuilder.Seen {
        val no = if (dry > 0) 0L else refused.filterValues { done - it < REFUSED_MOVES }.keys.fold(0L) { m, h -> m or bit(h) }
        return if (s.maybe == 0L) s else LevelBuilder.Seen(s.screws, s.open or (s.maybe and no.inv()))
    }

    private fun bitCount(m: Long) = java.lang.Long.bitCount(m)

    /** Plates left after [k] moves, without those of which only a corner is known. */
    private fun plates(p: Planner.Plan, k: Int) = p.states[k].poses.indices.count { p.states[k].poses[it] != null && planner!!.physics.unresolved and bit(it) == 0L }

    /** Android didn't give a picture at all. */
    private var blind = false

    private suspend fun look(dev: Device, full: Boolean): DetectedBoard? {
        ui.beforeCapture()
        val img = try { dev.screenshot() } finally { ui.afterCapture() }
        blind = img == null
        if (img == null) return null
        return if (full) BoardDetector.detect(img, holes.panel) else BoardDetector.follow(img, holes.panel)
    }

    private suspend fun taps(dev: Device, block: suspend () -> Unit) {
        before = null
        ui.beforeTaps()
        try { block() } finally { ui.afterTaps() }
    }

    private fun same(a: DetectedBoard, b: DetectedBoard) = a.discs.all { p ->
        b.discs.any { it.screw == p.screw && Math.abs(it.x - p.x) < 0.2f * a.r && Math.abs(it.y - p.y) < 0.2f * a.r }
    }

    /**
     * Is the next hole one that a plate should have swung away from in the meantime? If one of the plate's own holes is
     * in line with it, it looks free all the time.
     */
    private fun leaves(p: Planner.Plan, k: Int): Boolean {
        if (k == 0) return false
        val u = bit(p.moves[k].to); val ph = planner!!.physics
        return p.states[0].poses.indices.any { i -> ph.covers(p.states[k - 1], i, u) && !ph.covers(p.states[k], i, u) && p.states[k].poses[i] != null }
    }

    private fun stillThere(p: Planner.Plan, d: DetectedBoard): Boolean {
        val h = p.moves[step].to; val ph = planner!!.physics
        val colors = p.states[0].poses.indices.filter { ph.covers(p.states[step - 1], it, bit(h)) && !ph.covers(p.states[step], it, bit(h)) }.map { ph.color(it) }
        return d.plates.any { it.color in colors && it.mask.contains(holes.x(h), holes.y(h)) }
    }

    /** Is a plate still on its way? */
    private fun moved(a: DetectedBoard, b: DetectedBoard) = b.plates.any { p ->
        p.cells * p.mask.cell * p.mask.cell > 8 * b.r * b.r && a.plates.none { it.color == p.color && Math.abs(it.comX - p.comX) + Math.abs(it.comY - p.comY) < 0.25f * b.r }
    }

    /** Is this a level that was played before, maybe on another day? */
    private fun recognize(d: DetectedBoard) {
        val colors = d.plates.map { it.color }.toSet()
        val l = memory.find { l ->
            Math.abs(l.width - d.panel.width) < 8 && Math.abs(l.height - d.panel.height) < 8 && bitCount(l.start) == d.screws.size &&
                l.colors.containsAll(colors) && l.colors.size - colors.size <= 1 + l.colors.size / 3 &&
                d.discs.all { c -> l.xs.indices.any { Math.abs(l.xs[it] + d.panel.left - c.x) < 0.4f * d.r && Math.abs(l.ys[it] + d.panel.top - c.y) < 0.4f * d.r } }
        } ?: return
        holes.preset(l.xs.map { it + d.panel.left }, l.ys.map { it + d.panel.top }, d.panel)
        known = l
    }

    /** The game is won or lost: learn from it. */
    private fun over(win: Boolean) {
        val l = known
        if (l != null && steps.isNotEmpty()) {
            val p = holes.panel!!
            l.xs.clear(); l.ys.clear()
            for (h in 0 until holes.holeCount) { l.xs.add(holes.x(h) - p.left); l.ys.add(holes.y(h) - p.top) }
            l.learn(steps, win)
            ui.trace("learned from ${steps.size} moves: ${if (win) "won" else "lost"} (${l.wins} of ${l.games})")
            memory.save()
        }
        forget()
    }

    /** Everything that is only about the current game. */
    private fun forget() {
        moved = 0L; steps.clear(); missing = emptyList(); repairs = 0; fresh = 0; finishing = false; lostWay.clear(); knownBlocked = 0; waitsForKnown = false
        last = null; odd = 0; dry = 0; before = null; away = false; plan = null; done = 0; fewest = Int.MAX_VALUE; fewestAt = 0
        visited.clear(); banned.clear(); mistrusted.clear(); refused.clear()
    }

    /** Nothing works any more: waits until the user starts the level again (true) or gives up. */
    private suspend fun stuck(dev: Device): Boolean {
        over(false)
        val way = rehearse(dev)
        ui.status(if (way != null) "🎓 Tập xong, có cách thắng ${(way.share * 100).toInt()}% ván thử – bấm chơi lại màn / Found a way – restart the level"
            else "🧩 Bí nước (ván ${known?.games ?: 1}) – bấm chơi lại màn, bot tự chạy tiếp cách khác / Stuck – restart the level, the bot goes on by itself")
        val since = dev.now()
        while (dev.now() - since < IDLE_LIMIT_MS) {
            dev.pause(WAIT_MS)
            val d = look(dev, false)
            if (d == null) continue // a menu, an ad, …
            if (!holes.sameLevel(d)) return true
            val s = holes.read(d).screws
            if (s == startScrews && s != board || bitCount(s and board.inv()) > 0 && bitCount(s) == screwCount) { restarted(); return true }
        }
        return false
    }

    /** Plays the level in a simulation until a way is found that wins there, to be tried in the next game. */
    private suspend fun rehearse(dev: Device): Rehearsal.Way? {
        val l = known ?: return null; val p = holes.panel ?: return null
        if (tuning.rehearseMs <= 0 || l.blueprint.size == 0) return null
        // a way that has really won is better than any simulation
        if (l.known(l.start, Int.MAX_VALUE, emptyMap())?.second?.dream == false) return null
        // the simulation isn't the game: after a way from there has failed, play one game without it
        if (l.disappointed) { l.disappointed = false; return null }
        val r = Rehearsal(FloatArray(holes.holeCount) { holes.x(it) - p.left }, FloatArray(holes.holeCount) { holes.y(it) - p.top }, l.blueprint.r, l.start, l.blueprint.plates(), l)
        val t0 = System.nanoTime() / 1_000_000; var shown = -1L
        val way = r.run(tuning.rehearseMs, (Runtime.getRuntime().availableProcessors() / 2).coerceIn(1, 4)) {
            val s = (System.nanoTime() / 1_000_000 - t0) / 1000
            if (s != shown) { shown = s; ui.status("🎓 Đang tập thử trong mô phỏng: ${r.games} ván, ${s}s / Practising in a simulation: ${r.games} games") }
            dev.pause(50)
        }
        ui.trace("rehearsal: ${l.blueprint.size} plates, ${r.plans} plans, ${r.games} games, ${System.nanoTime() / 1_000_000 - t0} ms, ${way?.steps?.size} moves, won ${way?.share}")
        if (way == null) return null
        l.rehearsed(way.steps); memory.save()
        return way
    }

    /** Holes of the beginning whose screws have been moved in this game. */
    private var moved = 0L

    /** Where the screws were when the bot looked last. */
    private var board = 0L

    private fun newLevel() {
        forget()
        known = null; holes.reset()
    }

    /** Same level from the beginning: stay away from where it went wrong. */
    private fun restarted() {
        over(finishing)
    }

    private fun plan(d: DetectedBoard, seen: LevelBuilder.Seen) {
        val level = holes.level(d, seen, mistrusted.filterValues { done - it < MISTRUST_MOVES }.keys.fold(0L) { m, h -> m or bit(h) }, before,
            refused.filterValues { done - it < REFUSED_MOVES }.keys.fold(0L) { m, h -> m or bit(h) })
        moved = steps.fold(moved or (startScrews and seen.screws.inv())) { m, s -> m or bit(s.move.from) }
        holes.panel?.let { known?.blueprint?.add(level, it.left, it.top, moved) }
        val pl = Planner(level, visited.keys, banned.filterValues { done - it < BAN_MOVES }.keys, seen.open and level.closed.inv(), known)
        planner = pl
        // the clock of a level starts with the first move, so there is time to think before it
        val first = seen.screws == startScrews && steps.isEmpty()
        val p = pl.solve(if (first) FIRST_BUDGET_MS else PLAN_BUDGET_MS)
        val end = System.nanoTime() / 1_000_000 + if (first) FIRST_DIVE_MS else DIVE_MS
        plan = if (p.complete || p.snap) p else pl.dive(DIVE_WIDTH) { System.nanoTime() / 1_000_000 > end } ?: p
        step = 0; planned = true
        ui.trace("plan${if (plan!!.snap) " in the swing" else ""} ${plan!!.moves.size} complete=${plan!!.complete} progress=${plan!!.progress} ${plan!!.explored} nodes ${plan!!.timeMs}ms plates ${d.plates.map { BoardDetector.colorName(it.color) }}")
        visit(seen.screws); planLeft = left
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
        private const val PLAN_BUDGET_MS = 600L
        private const val FIRST_BUDGET_MS = 1_500L
        /** The same for [Planner.dive], when that has found nothing complete. */
        private const val DIVE_MS = 1_200L
        private const val FIRST_DIVE_MS = 8_000L
        private const val DIVE_WIDTH = 40
        private const val MAX_BATCH = 4
        private const val BAN_MOVES = 8
        private const val MISTRUST_MOVES = 4
        private const val REFUSED_MOVES = 8
        private const val WAIT_MS = 500L
        private const val IDLE_LIMIT_MS = 120_000L
        /** Longest pause of an earlier game that is repeated. */
        private const val MAX_GAP_MS = 2_500
        /** How often to look again for the rest of a known batch. */
        private const val WHOLE = 4
        private const val BLIND = "⚠ Android không cho chụp màn hình – tắt rồi bật lại trợ năng Screw Bot / No screenshots – switch the Screw Bot accessibility service off and on"
        private const val STUCK_MS = 1_500L
        /** The same while plates still swing: they may leave a hole free for a moment. */
        private const val SWING_MS = 6_000L
        private const val MAX_WAITS = 6
        private const val MAX_IDLE = 14
        private const val MAX_DRY = 3
    }
}
