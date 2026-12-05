/*
 * Copyright 2026 Gagik Sargsyan
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.github.ketraterm.ui.swing.render.painter

import io.github.ketraterm.render.api.TerminalRenderGlyph
import io.github.ketraterm.render.api.TerminalRenderGlyph.Align
import io.github.ketraterm.render.api.TerminalRenderGlyph.Size
import io.github.ketraterm.ui.swing.render.TerminalDeviceGeometry
import io.github.ketraterm.ui.swing.render.cache.AwtColorCache
import org.junit.jupiter.api.Test
import java.awt.Color
import java.awt.geom.AffineTransform
import java.awt.image.BufferedImage
import javax.swing.SwingUtilities
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class TerminalRegisteredGlyphPainterTest {
    @Test
    fun `full-cell raster shares the clip's device edges at fractional origins`() =
        SwingUtilities.invokeAndWait {
            val transforms =
                listOf(
                    AffineTransform(2.0, 0.0, 0.0, 2.0, 0.0, -1.5),
                    AffineTransform(1.25, 0.0, 0.0, 1.25, 0.25, 0.5),
                )
            val glyph = SquareOutline()
            val painter = TerminalRegisteredGlyphPainter(AwtColorCache())
            val geometry = TerminalDeviceGeometry()
            for (transform in transforms) {
                repeat(2) {
                    val image = BufferedImage(32, 24, BufferedImage.TYPE_INT_ARGB)
                    val g = image.createGraphics()
                    try {
                        g.transform = transform
                        geometry.update(g)
                        val xBounds = geometry.deviceX(2) until geometry.deviceX(11)
                        val yBounds = geometry.deviceY(2) until geometry.deviceY(9)
                        geometry.clipRect(g, 2, 2, 9, 7)
                        painter.paint(g, geometry, glyph, CODE_POINT, 2, 2, 9, 7, 5, Color.RED.rgb)
                        assertEquals(transform, g.transform)
                        for (y in 0 until image.height) {
                            for (x in 0 until image.width) {
                                assertEquals(
                                    if (x in xBounds &&
                                        y in yBounds
                                    ) {
                                        Color.RED.rgb
                                    } else {
                                        0
                                    },
                                    image.getRGB(x, y),
                                    "$transform at $x,$y",
                                )
                            }
                        }
                    } finally {
                        g.dispose()
                    }
                }
            }
        }

    @Test
    fun `stable foreground variants reuse all rasters within the shared budget`() =
        SwingUtilities.invokeAndWait {
            val glyph = SquareOutline()
            val painter = TerminalRegisteredGlyphPainter(AwtColorCache())
            val geometry = TerminalDeviceGeometry()
            val colors = listOf(Color.RED, Color.GREEN, Color.BLUE, Color.ORANGE, Color.WHITE, Color.MAGENTA)
            val image = BufferedImage(9 * colors.size, 7, BufferedImage.TYPE_INT_ARGB)
            val g = image.createGraphics()
            try {
                geometry.update(g)

                fun paintRow() {
                    colors.forEachIndexed { index, color ->
                        painter.paint(g, geometry, glyph, CODE_POINT, 9 * index, 0, 9, 7, 5, color.rgb)
                        assertEquals(color.rgb, image.getRGB(9 * index + 4, 3))
                    }
                }
                paintRow()
                val warmReads = glyph.coordinateReads
                assertTrue(warmReads > 0)
                repeat(3) { paintRow() }
                assertEquals(warmReads, glyph.coordinateReads, "Warm hits should never rebuild the same outline")
            } finally {
                g.dispose()
            }
        }

    private class SquareOutline : TerminalRenderGlyph {
        var coordinateReads = 0
            private set
        override val pointCount = 4
        override val contourCount = 1
        override val width = 1
        override val unitsPerEm = 1000
        override val declaredExtent = true
        override val extentX = 0
        override val extentY = 0
        override val extentWidth = 1000
        override val extentHeight = 1000
        override val size = Size.STRETCH
        override val horizontal = Align.CENTER
        override val vertical = Align.CENTER
        override val padTop = 0f
        override val padRight = 0f
        override val padBottom = 0f
        override val padLeft = 0f

        override fun x(index: Int): Int {
            coordinateReads++
            return if (index == 1 || index == 2) 1000 else 0
        }

        override fun y(index: Int): Int {
            coordinateReads++
            return if (index >= 2) 1000 else 0
        }

        override fun onCurve(index: Int): Boolean = true

        override fun contourEnd(index: Int): Int = 3
    }

    private companion object {
        const val CODE_POINT = 0x100000
    }
}
