package com.screwbot.core.vision

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Real frames of the reference video. Pictures of the result: core/build/shots. */
class BoardDetectorTest {
    private fun detect(n: Int): DetectedBoard {
        val img = Screens.frame(n)
        val d = BoardDetector.detect(img)
        assertNotNull("frame $n", d)
        Screens.dump("f$n", img, d!!)
        return d
    }

    private fun DetectedBoard.count(color: String) = plates.count { BoardDetector.colorName(it.color) == color }

    @Test fun `screws and free holes`() {
        // frame -> free holes that are completely visible
        for ((n, free) in mapOf(0 to 3, 60 to 2, 120 to 3, 180 to 2, 340 to 2)) {
            val d = detect(n)
            assertEquals("screws in frame $n", 12, d.screws.size)
            assertEquals("holes in frame $n", free, d.empty.size)
        }
    }

    @Test fun `plates of level 13`() {
        val d = detect(0)
        assertEquals(6, d.count("red"))
        assertEquals("both ends of a hidden bar are one plate", 2, d.count("green"))
        assertEquals(1, d.count("orange"))
    }

    @Test fun `bars go on below other plates`() {
        val d = detect(340)
        assertEquals(5 - 1, d.count("red"))
        assertEquals(3, d.count("blue"))
        val b = LevelBuilder(); val level = b.level(d, b.read(d))
        val pins = com.screwbot.core.solver.Physics(level).start.pins
        // left bar: 3 screws, middle one: 2 (nothing in its middle hole), right one: 2 (its lowest hole is empty)
        assertEquals(listOf(2, 2, 3), d.plates.indices.filter { BoardDetector.colorName(d.plates[it].color) == "blue" }.map { java.lang.Long.bitCount(pins[it]) }.sorted())
    }

    @Test fun `follow sees the same screws as detect`() {
        for (n in listOf(0, 120, 445)) {
            val a = detect(n); val b = BoardDetector.follow(Screens.frame(n), a.panel)!!
            assertEquals(a.screws.size, b.screws.size); assertEquals(a.empty.size, b.empty.size)
        }
    }

    @Test fun `resolution does not matter`() {
        val a = detect(0)
        val img = Screens.frame(0)
        for (w in listOf(720, 1080, 1440)) {
            val d = BoardDetector.detect(Screens.resized(img, w))!!
            assertEquals(12, d.screws.size); assertEquals(3, d.empty.size); assertEquals(a.count("red"), d.count("red"))
            assertTrue(Math.abs(d.scale - w / 540f) < 0.01f)
        }
    }

    @Test fun `hidden bars are found at any resolution`() {
        for (w in listOf(720, 810, 940, 1000, 1040, 1080)) {
            val d = BoardDetector.detect(Screens.resized(Screens.web(), w))!!
            val b = LevelBuilder(); val level = b.level(d, b.read(d))
            val planner = com.screwbot.core.solver.Planner(level)
            assertTrue("complete plan at $w", planner.solve(5000).complete)
            // only slits of them are visible, but the left and the right bar have three screws each
            val blue = d.plates.indices.filter { BoardDetector.colorName(d.plates[it].color) == "blue" }.map { java.lang.Long.bitCount(planner.physics.start.pins[it]) }
            assertTrue("$w: $blue", blue.count { it == 3 } >= 2 && blue.none { it > 3 })
            for (n in listOf(0, 120)) {
                val v = BoardDetector.detect(Screens.resized(Screens.frame(n), w))!!
                val vb = LevelBuilder()
                assertTrue("video frame $n at $w", com.screwbot.core.solver.Planner(vb.level(v, vb.read(v))).solve(5000).complete)
            }
        }
    }

    @Test fun `no board, no taps`() {
        assertNull(BoardDetector.detect(PixelImage(576, 1280, IntArray(576 * 1280) { 0xFF4A90FF.toInt() })))
        // popups darken the board
        val f = Screens.frame(0)
        val dark = IntArray(f.pixels.size) { val p = f.pixels[it]; 0xFF000000.toInt() or ((p shr 1) and 0x7F7F7F) }
        assertNull(BoardDetector.detect(PixelImage(f.width, f.height, dark)))
    }
}
