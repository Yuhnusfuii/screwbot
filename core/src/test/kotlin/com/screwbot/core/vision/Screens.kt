package com.screwbot.core.vision

import java.awt.Color
import java.awt.image.BufferedImage
import java.io.File
import javax.imageio.ImageIO

/** Frames of the reference video (level 13) and drawings of what was detected. */
object Screens {
    fun frame(n: Int): PixelImage = of(ImageIO.read(javaClass.getResource("/frames/f%04d.jpg".format(n))))

    /** Frame of a video of the bot at work. */
    fun real(name: String): PixelImage = of(ImageIO.read(javaClass.getResource("/frames/$name.jpg")))

    /** `tools/fake-game.html` on an emulator. */
    fun web(): PixelImage = of(ImageIO.read(javaClass.getResource("/frames/web_level13.png")))

    /** What a phone with a [w] pixels wide screen would show. */
    fun resized(img: PixelImage, w: Int) = img.scaledToWidth(w).let { PixelImage(it.width, it.height, it.pixels) }

    fun of(b: BufferedImage) = PixelImage(b.width, b.height, b.getRGB(0, 0, b.width, b.height, null, 0, b.width))

    fun dump(name: String, img: PixelImage, d: DetectedBoard) {
        val out = BufferedImage(img.width, img.height, BufferedImage.TYPE_INT_RGB)
        out.setRGB(0, 0, img.width, img.height, img.pixels, 0, img.width)
        val g = out.createGraphics()
        d.plates.forEachIndexed { k, p ->
            g.color = Color.getHSBColor(k * 0.381f, 1f, 0.45f)
            for (i in p.outline.indices step 2) g.fillRect((p.outline[i] * d.scale).toInt() - 1, (p.outline[i + 1] * d.scale).toInt() - 1, 3, 3)
            g.drawString("$k ${BoardDetector.colorName(p.color)}", (p.comX * d.scale).toInt() - 20, (p.comY * d.scale).toInt())
        }
        for (c in d.discs) { g.color = if (c.screw) Color.BLACK else Color.WHITE; val r = (c.r * d.scale).toInt(); g.drawOval((c.x * d.scale).toInt() - r, (c.y * d.scale).toInt() - r, 2 * r, 2 * r) }
        File("build/shots").mkdirs()
        ImageIO.write(out, "png", File("build/shots/$name.png"))
    }
}
