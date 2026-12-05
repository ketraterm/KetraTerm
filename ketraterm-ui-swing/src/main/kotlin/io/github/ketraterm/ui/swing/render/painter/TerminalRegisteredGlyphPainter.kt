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

import io.github.ketraterm.protocol.TerminalGlyphCommand
import io.github.ketraterm.render.api.TerminalRenderGlyph
import io.github.ketraterm.render.api.TerminalRenderGlyph.Align
import io.github.ketraterm.render.api.TerminalRenderGlyph.Size
import io.github.ketraterm.render.api.TerminalRenderGlyphs
import io.github.ketraterm.ui.swing.render.TerminalDeviceGeometry
import io.github.ketraterm.ui.swing.render.cache.AwtColorCache
import java.awt.Graphics2D
import java.awt.RenderingHints
import java.awt.geom.Path2D
import java.awt.image.BufferedImage

/** Renderer-local raster cache for the active session glossary. Warm lookup uses primitive keys. */
internal class TerminalRegisteredGlyphPainter(
    private val colors: AwtColorCache,
) {
    private var glyphs = TerminalRenderGlyphs.EMPTY
    private val rasters = LinkedHashMap<RasterKey, BufferedImage>(16, 0.75f, true)
    private val lookup = RasterKey()
    private var retainedPixels = 0

    fun update(next: TerminalRenderGlyphs): Boolean {
        if (glyphs === next) return false
        glyphs = next
        lookup.glyph = null
        val entries = rasters.entries.iterator()
        while (entries.hasNext()) {
            val (key, image) = entries.next()
            if (next[key.codePoint] !== key.glyph) {
                retainedPixels -= image.width * image.height
                entries.remove()
            }
        }
        return true
    }

    operator fun get(codePoint: Int): TerminalRenderGlyph? = if (inNamespace(codePoint)) glyphs[codePoint] else null

    fun paint(
        g: Graphics2D,
        pixels: TerminalDeviceGeometry,
        glyph: TerminalRenderGlyph,
        codePoint: Int,
        left: Int,
        top: Int,
        width: Int,
        height: Int,
        baseline: Int,
        foreground: Int,
    ) {
        if (glyph.pointCount == 0) return
        val aligned = pixels.axisAligned
        val pixelLeft = if (aligned) pixels.deviceX(left) else 0
        val pixelTop = if (aligned) pixels.deviceY(top) else 0
        val pixelWidth = if (aligned) pixels.deviceX(left + width) - pixelLeft else width
        val pixelHeight = if (aligned) pixels.deviceY(top + height) - pixelTop else height
        val area = pixelWidth.toLong() * pixelHeight
        if (pixelWidth <= 0 || pixelHeight <= 0 || area > MAX_GLYPH_PIXELS) return

        lookup.glyph = glyph
        lookup.codePoint = codePoint
        lookup.width = width
        lookup.height = height
        lookup.baseline = baseline
        lookup.foreground = foreground
        lookup.pixelWidth = pixelWidth
        lookup.pixelHeight = pixelHeight
        val image = rasters[lookup] ?: rasterize(glyph, area.toInt())
        if (aligned) {
            pixels.drawDeviceImage(g, image, pixelLeft, pixelTop)
        } else {
            g.drawImage(image, left, top, null)
        }
    }

    private fun rasterize(
        glyph: TerminalRenderGlyph,
        area: Int,
    ): BufferedImage {
        val key = lookup.copy()
        val image = BufferedImage(key.pixelWidth, key.pixelHeight, BufferedImage.TYPE_INT_ARGB_PRE)
        val graphics = image.createGraphics()
        try {
            graphics.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            graphics.color = colors.color(key.foreground)
            graphics.scale(key.pixelWidth.toDouble() / key.width, key.pixelHeight.toDouble() / key.height)
            fill(graphics, glyph, key.width, key.height, key.baseline)
        } finally {
            graphics.dispose()
        }
        evictFor(area)
        rasters[key] = image
        retainedPixels += area
        return image
    }

    private fun evictFor(area: Int) {
        if (retainedPixels + area <= MAX_CACHE_PIXELS && rasters.size < MAX_RASTERS) return
        val oldest = rasters.values.iterator()
        do {
            val image = oldest.next()
            retainedPixels -= image.width * image.height
            oldest.remove()
        } while (retainedPixels + area > MAX_CACHE_PIXELS || rasters.size >= MAX_RASTERS)
    }

    private fun fill(
        g: Graphics2D,
        glyph: TerminalRenderGlyph,
        width: Int,
        height: Int,
        baseline: Int,
    ) {
        val left = width * glyph.padLeft.toDouble()
        val top = height * glyph.padTop.toDouble()
        val innerWidth = width - left - width * glyph.padRight.toDouble()
        val innerHeight = height - top - height * glyph.padBottom.toDouble()
        val widthScale = innerWidth / glyph.extentWidth
        val heightScale = innerHeight / glyph.extentHeight
        val uniform =
            when (glyph.size) {
                Size.HEIGHT -> heightScale
                Size.ADVANCE -> widthScale
                Size.CONTAIN -> {
                    val contain = minOf(widthScale, heightScale)
                    if (glyph.declaredExtent) contain else minOf(contain, minOf(innerWidth, innerHeight) / glyph.unitsPerEm)
                }
                Size.COVER -> maxOf(widthScale, heightScale)
                Size.STRETCH -> 1.0
            }
        val sx = if (glyph.size == Size.STRETCH) widthScale else uniform
        val sy = if (glyph.size == Size.STRETCH) heightScale else uniform
        val x = left + horizontalOffset(glyph.horizontal, innerWidth - glyph.extentWidth * sx) - glyph.extentX * sx
        val y =
            if (glyph.vertical == Align.BASELINE) {
                baseline.toDouble()
            } else {
                val extra = innerHeight - glyph.extentHeight * sy
                val offset =
                    when (glyph.vertical) {
                        Align.START -> extra
                        Align.CENTER -> extra / 2
                        Align.END, Align.BASELINE -> 0.0
                    }
                top + offset + (glyph.extentY.toDouble() + glyph.extentHeight) * sy
            }
        g.translate(x, y)
        g.scale(sx, -sy)
        g.fill(path(glyph))
    }

    private fun horizontalOffset(
        align: Align,
        extra: Double,
    ): Double =
        when (align) {
            Align.START, Align.BASELINE -> 0.0
            Align.CENTER -> extra / 2
            Align.END -> extra
        }

    private fun path(glyph: TerminalRenderGlyph): Path2D.Double {
        val result = Path2D.Double(Path2D.WIND_NON_ZERO)
        var first = 0
        for (contour in 0 until glyph.contourCount) {
            val last = glyph.contourEnd(contour)
            var cursor = first
            var end = last
            val startX: Double
            val startY: Double
            if (glyph.onCurve(first)) {
                startX = glyph.x(first).toDouble()
                startY = glyph.y(first).toDouble()
                cursor++
            } else if (glyph.onCurve(last)) {
                startX = glyph.x(last).toDouble()
                startY = glyph.y(last).toDouble()
                end--
            } else {
                startX = (glyph.x(first) + glyph.x(last)) / 2.0
                startY = (glyph.y(first) + glyph.y(last)) / 2.0
            }
            result.moveTo(startX, startY)
            var control = -1
            while (cursor <= end) {
                val x = glyph.x(cursor).toDouble()
                val y = glyph.y(cursor).toDouble()
                if (glyph.onCurve(cursor)) {
                    if (control < 0) result.lineTo(x, y) else result.quadTo(glyph.x(control).toDouble(), glyph.y(control).toDouble(), x, y)
                    control = -1
                } else {
                    if (control >= 0) {
                        val cx = glyph.x(control).toDouble()
                        val cy = glyph.y(control).toDouble()
                        result.quadTo(cx, cy, (cx + x) / 2, (cy + y) / 2)
                    }
                    control = cursor
                }
                cursor++
            }
            if (control >= 0) result.quadTo(glyph.x(control).toDouble(), glyph.y(control).toDouble(), startX, startY)
            result.closePath()
            first = last + 1
        }
        return result
    }

    /** The mutable probe is reused on hits. Only its copies become map keys. */
    private data class RasterKey(
        var glyph: TerminalRenderGlyph? = null,
        var codePoint: Int = 0,
        var width: Int = 0,
        var height: Int = 0,
        var baseline: Int = 0,
        var foreground: Int = 0,
        var pixelWidth: Int = 0,
        var pixelHeight: Int = 0,
    ) {
        override fun equals(other: Any?): Boolean =
            other is RasterKey &&
                glyph === other.glyph &&
                codePoint == other.codePoint &&
                width == other.width &&
                height == other.height &&
                baseline == other.baseline &&
                foreground == other.foreground &&
                pixelWidth == other.pixelWidth &&
                pixelHeight == other.pixelHeight

        override fun hashCode(): Int {
            var hash = System.identityHashCode(glyph)
            hash = 31 * hash + codePoint
            hash = 31 * hash + width
            hash = 31 * hash + height
            hash = 31 * hash + baseline
            hash = 31 * hash + foreground
            hash = 31 * hash + pixelWidth
            return 31 * hash + pixelHeight
        }
    }

    companion object {
        private const val MAX_RASTERS = 4096
        private const val MAX_GLYPH_PIXELS = 256 * 1024
        private const val MAX_CACHE_PIXELS = 4 * 1024 * 1024

        fun inNamespace(codePoint: Int): Boolean =
            codePoint - TerminalGlyphCommand.FIRST_CODE_POINT in 0 until TerminalGlyphCommand.SLOT_COUNT
    }
}
