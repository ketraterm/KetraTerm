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
package io.github.ketraterm.render.api

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test

class TerminalRenderFrameResizeMetadataTest {
    @Test
    fun `legacy frame implementations report unavailable resize metadata and are never resize-cleared`() {
        val frame = LegacyFrame(columns = 12, rows = 3)
        assertEquals(0L, frame.resizeSequence)
        assertEquals(0L, frame.bufferPhase)
        assertFalse(frame.resizeCleared)
        assertEquals(12, frame.terminalColumns)
        assertEquals(3, frame.terminalRows)
        frame.requireValidGeometry()
    }

    @Test
    fun `new getters carry terminal geometry independently of render-only overscan rows`() {
        val frame =
            LegacyFrame(columns = 12, rows = 5).let { legacy ->
                object : TerminalRenderFrame by legacy {
                    override val terminalRows: Int get() = 3
                    override val resizeSequence: Long get() = 7L
                    override val bufferPhase: Long get() = 4L
                    override val resizeCleared: Boolean get() = true
                }
            }
        assertEquals(12, frame.columns)
        assertEquals(5, frame.rows)
        assertEquals(12, frame.terminalColumns)
        assertEquals(3, frame.terminalRows)
        assertEquals(7L, frame.resizeSequence)
        assertEquals(4L, frame.bufferPhase)
        assertEquals(true, frame.resizeCleared)
        frame.requireValidGeometry()
    }

    private class LegacyFrame(
        override val columns: Int,
        override val rows: Int,
    ) : TerminalRenderFrame {
        override val frameGeneration: Long = 1L
        override val structureGeneration: Long = 1L
        override val activeBuffer: TerminalRenderBufferKind = TerminalRenderBufferKind.PRIMARY
        override val cursor: TerminalRenderCursor =
            TerminalRenderCursor(
                column = 0,
                row = 0,
                visible = true,
                blinking = false,
                shape = TerminalRenderCursorShape.BLOCK,
                generation = 0L,
            )

        override fun lineGeneration(row: Int): Long = 0L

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
            flags.fill(TerminalRenderCellFlags.EMPTY, flagOffset, flagOffset + columns)
        }
    }
}
