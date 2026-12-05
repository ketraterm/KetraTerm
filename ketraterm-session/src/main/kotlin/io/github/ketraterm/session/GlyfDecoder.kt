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
package io.github.ketraterm.session

import io.github.ketraterm.protocol.TerminalGlyphCommand
import io.github.ketraterm.protocol.TerminalGlyphCommand.Placement
import io.github.ketraterm.render.api.TerminalRenderGlyph
import java.nio.BufferUnderflowException
import java.nio.ByteBuffer
import java.util.*

/** Decodes declarative TrueType simple contours without invoking a font engine. */
internal object GlyfDecoder {
    fun decode(
        encoded: String,
        placement: Placement,
        overflowed: Boolean,
    ): Result {
        val maximum = TerminalGlyphCommand.MAX_PAYLOAD_BYTES
        val maxEncoded = (maximum + 2) / 3 * 4
        if (overflowed ||
            encoded.length > maxEncoded ||
            encoded.length == maxEncoded &&
            !encoded.endsWith('=')
        ) {
            return Result(error = "payload_too_large")
        }
        val bytes =
            try {
                Base64.getDecoder().decode(encoded)
            } catch (_: IllegalArgumentException) {
                return Result(error = "malformed_payload")
            }
        if (bytes.size > maximum) return Result(error = "payload_too_large")
        return try {
            decodeSimple(ByteBuffer.wrap(bytes), placement)
        } catch (_: BufferUnderflowException) {
            Result(error = "malformed_payload")
        }
    }

    private fun decodeSimple(
        data: ByteBuffer,
        placement: Placement,
    ): Result {
        val contourCount = data.short.toInt()
        if (contourCount < 0) return Result(error = "composite_unsupported")
        if (contourCount > MAX_POINTS) return Result(error = "outline_too_large")
        repeat(4) { data.short } // Compute the extent from the decoded points.
        val contourOffset = data.position()
        var lastEnd = -1
        repeat(contourCount) {
            val end = data.unsignedShort()
            if (end <= lastEnd) return Result(error = "malformed_payload")
            lastEnd = end
        }
        val pointCount = lastEnd + 1
        if (pointCount > MAX_POINTS) return Result(error = "outline_too_large")
        if (data.hasRemaining() || contourCount != 0) {
            if (data.unsignedShort() != 0) return Result(error = "hinting_unsupported")
        }

        val flags = ByteArray(pointCount)
        var point = 0
        while (point < pointCount) {
            val flag = data.get().toInt() and 0xff
            if (flag and 0x80 != 0) return Result(error = "malformed_payload")
            val copies = if (flag and 8 != 0) 1 + data.unsignedByte() else 1
            if (copies > pointCount - point) return Result(error = "malformed_payload")
            flags.fill(flag.toByte(), point, point + copies)
            point += copies
        }
        val x = coordinates(data, flags, shortFlag = 2, sameFlag = 16)
        val y = coordinates(data, flags, shortFlag = 4, sameFlag = 32)
        // OpenType may pad the simple-glyph record with up to three zero bytes.
        if (data.remaining() > 3) return Result(error = "malformed_payload")
        while (data.hasRemaining()) if (data.get().toInt() != 0) return Result(error = "malformed_payload")
        val ends = IntArray(contourCount) { data.getShort(contourOffset + it * 2).toInt() and 0xffff }
        return Result(glyph = Outline(x, y, flags, ends, placement))
    }

    private fun coordinates(
        data: ByteBuffer,
        flags: ByteArray,
        shortFlag: Int,
        sameFlag: Int,
    ): IntArray {
        var current = 0
        return IntArray(flags.size) { index ->
            val flag = flags[index].toInt()
            val same = flag and sameFlag != 0
            current +=
                if (flag and shortFlag != 0) {
                    val value = data.unsignedByte()
                    if (same) value else -value
                } else if (same) {
                    0
                } else {
                    data.short.toInt()
                }
            current
        }
    }

    private fun ByteBuffer.unsignedByte(): Int = get().toInt() and 0xff

    private fun ByteBuffer.unsignedShort(): Int = short.toInt() and 0xffff

    internal data class Result(
        val glyph: TerminalRenderGlyph? = null,
        val error: String? = null,
    )

    private class Outline(
        private val xs: IntArray,
        private val ys: IntArray,
        private val flags: ByteArray,
        private val ends: IntArray,
        placement: Placement,
    ) : TerminalRenderGlyph {
        override val pointCount: Int get() = xs.size
        override val contourCount: Int get() = ends.size
        override val width = placement.width
        override val unitsPerEm = placement.unitsPerEm
        override val declaredExtent = placement.advance > 0
        override val extentX = if (declaredExtent) 0 else xs.minOrNull() ?: 0
        override val extentY = if (declaredExtent) placement.yMin else ys.minOrNull() ?: 0
        override val extentWidth = if (declaredExtent) placement.advance else ((xs.maxOrNull() ?: 0) - extentX).coerceAtLeast(1)
        override val extentHeight = if (declaredExtent) placement.lineHeight else ((ys.maxOrNull() ?: 0) - extentY).coerceAtLeast(1)
        override val size = TerminalRenderGlyph.Size.valueOf(placement.size.name)
        override val horizontal = TerminalRenderGlyph.Align.valueOf(placement.horizontal.name)
        override val vertical = TerminalRenderGlyph.Align.valueOf(placement.vertical.name)
        override val padTop = placement.padTop
        override val padRight = placement.padRight
        override val padBottom = placement.padBottom
        override val padLeft = placement.padLeft

        override fun x(index: Int): Int = xs[index]

        override fun y(index: Int): Int = ys[index]

        override fun onCurve(index: Int): Boolean = flags[index].toInt() and 1 != 0

        override fun contourEnd(index: Int): Int = ends[index]
    }

    private const val MAX_POINTS = 64 * 1024 / 12
}
