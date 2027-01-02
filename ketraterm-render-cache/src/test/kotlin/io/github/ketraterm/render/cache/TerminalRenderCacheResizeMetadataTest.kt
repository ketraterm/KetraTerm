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
package io.github.ketraterm.render.cache

import io.github.ketraterm.render.api.TerminalColorPalette
import io.github.ketraterm.render.api.TerminalRenderAttrs
import io.github.ketraterm.render.api.TerminalRenderBufferKind
import io.github.ketraterm.render.api.TerminalRenderCellFlags
import io.github.ketraterm.render.api.TerminalRenderClusterDataSink
import io.github.ketraterm.render.api.TerminalRenderClusterSink
import io.github.ketraterm.render.api.TerminalRenderColorKind
import io.github.ketraterm.render.api.TerminalRenderCursor
import io.github.ketraterm.render.api.TerminalRenderCursorShape
import io.github.ketraterm.render.api.TerminalRenderFrame
import io.github.ketraterm.render.api.TerminalRenderFrameConsumer
import io.github.ketraterm.render.api.TerminalRenderFrameReader
import io.github.ketraterm.render.api.TerminalRenderGlyphs
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class TerminalRenderCacheResizeMetadataTest {
    private data class Cell(
        val code: Int,
        val attrs: Long,
        val flags: Int,
    )

    private class MetadataFrame(
        columns: Int,
        rows: Int,
        terminalColumns: Int = columns,
        terminalRows: Int = rows,
        resizeSequence: Long = 0L,
        bufferPhase: Long = 0L,
        resizeCleared: Boolean = false,
        private val cells: List<Cell>? = null,
        private val generation: Long = NEXT_GENERATION.getAndIncrement(),
    ) : TerminalRenderFrame {
        override val columns: Int = columns
        override val rows: Int = rows
        override val terminalColumns: Int = terminalColumns
        override val terminalRows: Int = terminalRows
        override val resizeSequence: Long = resizeSequence
        override val bufferPhase: Long = bufferPhase
        override val resizeCleared: Boolean = resizeCleared
        override val frameGeneration: Long = generation
        override val structureGeneration: Long = generation
        override val activeBuffer: TerminalRenderBufferKind = TerminalRenderBufferKind.ALTERNATE
        override val palette: TerminalColorPalette = TerminalColorPalette()
        override val cursor: TerminalRenderCursor =
            TerminalRenderCursor(
                column = 0,
                row = 0,
                visible = true,
                blinking = true,
                shape = TerminalRenderCursorShape.BLOCK,
                generation = 0L,
            )

        override fun lineGeneration(row: Int): Long = generation

        override fun lineWrapped(row: Int): Boolean = false

        override fun copyLine(
            row: Int,
            codeWords: IntArray,
            codeOffset: Int,
            attrWords: LongArray,
            attrOffset: Int,
            flags: IntArray,
            flagOffset: Int,
            extraAttrWords: LongArray?,
            extraAttrOffset: Int,
            hyperlinkIds: IntArray?,
            hyperlinkOffset: Int,
            clusterSink: TerminalRenderClusterSink?,
            clusterDataSink: TerminalRenderClusterDataSink?,
        ) {
            val source = cells ?: return
            for (column in 0 until columns) {
                val cell = source.getOrElse(row * columns + column) { Cell(0, TerminalRenderAttrs.DEFAULT, TerminalRenderCellFlags.EMPTY) }
                codeWords[codeOffset + column] = cell.code
                attrWords[attrOffset + column] = cell.attrs
                flags[flagOffset + column] = cell.flags
            }
        }

        private companion object {
            val NEXT_GENERATION = java.util.concurrent.atomic.AtomicLong(1L)
        }
    }

    private class MutableReader(
        var frame: TerminalRenderFrame,
    ) : TerminalRenderFrameReader {
        override fun readRenderFrame(consumer: TerminalRenderFrameConsumer) {
            consumer.accept(frame)
        }

        override fun readRenderFrame(
            scrollbackOffset: Int,
            consumer: TerminalRenderFrameConsumer,
        ) {
            consumer.accept(frame)
        }

        override fun readRenderFrame(
            scrollbackOffset: Int,
            viewportRows: Int,
            consumer: TerminalRenderFrameConsumer,
        ) {
            consumer.accept(frame)
        }

        override fun readRenderFrameForAbsoluteRange(
            startAbsoluteRow: Long,
            endAbsoluteRow: Long,
            consumer: TerminalRenderFrameConsumer,
        ) {
            consumer.accept(frame)
        }
    }

    /** Test-local visible grid content predicate per C1, using terminalRows not overscan rows. */
    private fun TerminalRenderCache.hasVisibleGridContent(): Boolean {
        if (!hasFrame || terminalRows <= 0 || columns <= 0) return false
        val gridTop = (rows - terminalRows).coerceAtLeast(0)
        for (row in gridTop until rows) {
            val offset = rowOffset(row)
            for (column in 0 until columns) {
                val index = offset + column
                val cellFlags = flags[index]
                if (cellFlags and TerminalRenderCellFlags.EMPTY != 0) continue
                val attr = attrWords[index]
                val background = TerminalRenderAttrs.backgroundKind(attr) != TerminalRenderColorKind.DEFAULT ||
                    TerminalRenderAttrs.isInverse(attr)
                val cluster = cellFlags and TerminalRenderCellFlags.CLUSTER != 0
                val glyph = cluster ||
                    (cellFlags and TerminalRenderCellFlags.CODEPOINT != 0 && codeWords[index] != ' '.code)
                if (glyph || background) return true
            }
        }
        return false
    }

    @Test
    fun `accept copies resize metadata and keeps terminal rows distinct from overscan rows`() {
        val cache = TerminalRenderCache(4, 2)
        cache.accept(
            MetadataFrame(
                columns = 10,
                rows = 4,
                terminalColumns = 10,
                terminalRows = 3,
                resizeSequence = 9L,
                bufferPhase = 5L,
                resizeCleared = true,
            ),
        )
        assertTrue(cache.hasFrame)
        assertEquals(10, cache.columns)
        assertEquals(4, cache.rows)
        assertEquals(10, cache.terminalColumns)
        assertEquals(3, cache.terminalRows)
        assertEquals(9L, cache.resizeSequence)
        assertEquals(5L, cache.bufferPhase)
        assertTrue(cache.resizeCleared)
    }

    @Test
    fun `accept copies legacy defaults without classifying the frame as resize-cleared`() {
        val cache = TerminalRenderCache(4, 2)
        cache.accept(MetadataFrame(columns = 6, rows = 2))
        assertEquals(6, cache.columns)
        assertEquals(2, cache.rows)
        assertEquals(6, cache.terminalColumns)
        assertEquals(2, cache.terminalRows)
        assertEquals(0L, cache.resizeSequence)
        assertEquals(0L, cache.bufferPhase)
        assertFalse(cache.resizeCleared)
    }

    @Test
    fun `all reader update entry points copy resize metadata`() {
        val cache = TerminalRenderCache(4, 2)
        val first =
            MetadataFrame(
                columns = 6,
                rows = 3,
                terminalRows = 2,
                resizeSequence = 3L,
                bufferPhase = 8L,
                resizeCleared = true,
            )
        val reader = MutableReader(first)
        cache.updateFrom(reader)
        assertEquals(3L, cache.resizeSequence)
        assertEquals(8L, cache.bufferPhase)
        assertTrue(cache.resizeCleared)
        assertEquals(6, cache.terminalColumns)
        assertEquals(2, cache.terminalRows)
        assertEquals(3, cache.rows)

        reader.frame =
            MetadataFrame(
                columns = 6,
                rows = 2,
                terminalColumns = 6,
                terminalRows = 2,
                resizeSequence = 4L,
                bufferPhase = 9L,
                resizeCleared = false,
            )
        cache.updateFrom(reader, scrollbackOffset = 1)
        assertEquals(4L, cache.resizeSequence)
        assertEquals(9L, cache.bufferPhase)
        assertFalse(cache.resizeCleared)

        reader.frame =
            MetadataFrame(
                columns = 6,
                rows = 2,
                terminalRows = 2,
                resizeSequence = 5L,
                bufferPhase = 10L,
                resizeCleared = true,
            )
        cache.updateFrom(reader, scrollbackOffset = 2, viewportRows = 4)
        assertEquals(5L, cache.resizeSequence)
        assertEquals(10L, cache.bufferPhase)
        assertTrue(cache.resizeCleared)

        reader.frame =
            MetadataFrame(
                columns = 6,
                rows = 2,
                terminalRows = 2,
                resizeSequence = 6L,
                bufferPhase = 11L,
                resizeCleared = false,
            )
        cache.updateFrom(reader, scrollbackOffset = 0, viewportRows = 0, registeredGlyphs = TerminalRenderGlyphs.EMPTY)
        assertEquals(6L, cache.resizeSequence)
        assertEquals(11L, cache.bufferPhase)
        assertFalse(cache.resizeCleared)

        reader.frame =
            MetadataFrame(
                columns = 6,
                rows = 2,
                terminalRows = 2,
                resizeSequence = 7L,
                bufferPhase = 12L,
                resizeCleared = true,
            )
        cache.updateFromAbsoluteRange(reader, 0L, 0L)
        assertEquals(7L, cache.resizeSequence)
        assertEquals(12L, cache.bufferPhase)
        assertTrue(cache.resizeCleared)
    }

    @Test
    fun `bulk cache copy carries resize metadata and frameless source resets destination metadata`() {
        val source = TerminalRenderCache(4, 2)
        source.accept(
            MetadataFrame(
                columns = 9,
                rows = 5,
                terminalColumns = 9,
                terminalRows = 4,
                resizeSequence = 13L,
                bufferPhase = 21L,
                resizeCleared = true,
            ),
        )
        val destination = TerminalRenderCache(4, 2)
        destination.updateFrom(source)
        assertTrue(destination.hasFrame)
        assertEquals(9, destination.columns)
        assertEquals(5, destination.rows)
        assertEquals(9, destination.terminalColumns)
        assertEquals(4, destination.terminalRows)
        assertEquals(13L, destination.resizeSequence)
        assertEquals(21L, destination.bufferPhase)
        assertTrue(destination.resizeCleared)

        val frameless = TerminalRenderCache(4, 2)
        destination.updateFrom(frameless)
        assertFalse(destination.hasFrame)
        assertEquals(0, destination.terminalColumns)
        assertEquals(0, destination.terminalRows)
        assertEquals(0L, destination.resizeSequence)
        assertEquals(0L, destination.bufferPhase)
        assertFalse(destination.resizeCleared)
    }

    @Test
    fun `reset and storage reallocation zero resize metadata before the next frame`() {
        val cache = TerminalRenderCache(4, 2)
        cache.accept(
            MetadataFrame(
                columns = 8,
                rows = 3,
                terminalColumns = 8,
                terminalRows = 3,
                resizeSequence = 2L,
                bufferPhase = 4L,
                resizeCleared = true,
            ),
        )
        cache.reset()
        assertFalse(cache.hasFrame)
        assertEquals(0, cache.terminalColumns)
        assertEquals(0, cache.terminalRows)
        assertEquals(0L, cache.resizeSequence)
        assertEquals(0L, cache.bufferPhase)
        assertFalse(cache.resizeCleared)

        // Shape changes through resizeStorage; the new frame's metadata must win.
        cache.accept(
            MetadataFrame(
                columns = 12,
                rows = 4,
                terminalRows = 3,
                resizeSequence = 6L,
                bufferPhase = 8L,
                resizeCleared = true,
            ),
        )
        assertEquals(12, cache.columns)
        assertEquals(4, cache.rows)
        assertEquals(12, cache.terminalColumns)
        assertEquals(3, cache.terminalRows)
        assertEquals(6L, cache.resizeSequence)
        assertEquals(8L, cache.bufferPhase)
        assertTrue(cache.resizeCleared)
    }

    @Test
    fun `row snapshot copy preserves resize metadata and terminal rows`() {
        val source =
            MetadataFrame(
                columns = 8,
                rows = 3,
                terminalColumns = 8,
                terminalRows = 3,
                resizeSequence = 11L,
                bufferPhase = 17L,
                resizeCleared = true,
            )
        val snapshot = TerminalRenderRowSnapshot.copyOf(source, 1)
        assertEquals(8, snapshot.columns)
        assertEquals(1, snapshot.rows)
        assertEquals(8, snapshot.terminalColumns)
        assertEquals(3, snapshot.terminalRows)
        assertEquals(11L, snapshot.resizeSequence)
        assertEquals(17L, snapshot.bufferPhase)
        assertTrue(snapshot.resizeCleared)
        val cache = TerminalRenderCache(4, 1)
        cache.accept(snapshot)
        assertEquals(8, cache.terminalColumns)
        assertEquals(3, cache.terminalRows)
        assertEquals(11L, cache.resizeSequence)
        assertEquals(17L, cache.bufferPhase)
        assertTrue(cache.resizeCleared)
    }

    @Test
    fun `copied cache supports visible grid content classification and excludes overscan`() {
        val emptyCells = List(4 * 4) { Cell(0, TerminalRenderAttrs.DEFAULT, TerminalRenderCellFlags.EMPTY) }
        val cache = TerminalRenderCache(4, 4)
        // Content only in overscan row 0 while the terminal grid is the bottom 2 rows.
        val overscanCells =
            emptyCells.toMutableList().apply {
                this[0] = Cell('X'.code, TerminalRenderAttrs.DEFAULT, TerminalRenderCellFlags.CODEPOINT)
            }
        cache.accept(
            MetadataFrame(
                columns = 4,
                rows = 4,
                terminalColumns = 4,
                terminalRows = 2,
                resizeSequence = 1L,
                bufferPhase = 2L,
                resizeCleared = true,
                cells = overscanCells,
            ),
        )
        assertFalse(cache.hasVisibleGridContent(), "overscan content must not count as visible grid content")

        // Default-background space in the terminal grid is not content.
        val spaceCells =
            emptyCells.toMutableList().apply {
                this[3 * 4] = Cell(' '.code, TerminalRenderAttrs.DEFAULT, TerminalRenderCellFlags.CODEPOINT)
            }
        cache.accept(
            MetadataFrame(
                columns = 4,
                rows = 4,
                terminalRows = 2,
                resizeSequence = 2L,
                bufferPhase = 2L,
                resizeCleared = false,
                cells = spaceCells,
            ),
        )
        assertFalse(cache.hasVisibleGridContent())

        // Non-default or inverse background on a space is content.
        val background = TerminalRenderAttrs.pack(backgroundKind = TerminalRenderColorKind.INDEXED, backgroundValue = 1)
        val backgroundCells =
            emptyCells.toMutableList().apply {
                this[3 * 4] = Cell(' '.code, background, TerminalRenderCellFlags.CODEPOINT)
            }
        cache.accept(MetadataFrame(columns = 4, rows = 4, terminalRows = 2, cells = backgroundCells))
        assertTrue(cache.hasVisibleGridContent())
        val inverse = TerminalRenderAttrs.pack(inverse = true)
        val inverseCells =
            emptyCells.toMutableList().apply {
                this[3 * 4] = Cell(' '.code, inverse, TerminalRenderCellFlags.CODEPOINT)
            }
        cache.accept(MetadataFrame(columns = 4, rows = 4, terminalRows = 2, cells = inverseCells))
        assertTrue(cache.hasVisibleGridContent())

        // Glyph and cluster are content.
        val glyphCells =
            emptyCells.toMutableList().apply {
                this[3 * 4] = Cell('A'.code, TerminalRenderAttrs.DEFAULT, TerminalRenderCellFlags.CODEPOINT)
            }
        cache.accept(MetadataFrame(columns = 4, rows = 4, terminalRows = 2, cells = glyphCells))
        assertTrue(cache.hasVisibleGridContent())
        val clusterCells =
            emptyCells.toMutableList().apply {
                this[3 * 4] = Cell('e'.code, TerminalRenderAttrs.DEFAULT, TerminalRenderCellFlags.CLUSTER)
            }
        cache.accept(MetadataFrame(columns = 4, rows = 4, terminalRows = 2, cells = clusterCells))
        assertTrue(cache.hasVisibleGridContent())
    }
}
