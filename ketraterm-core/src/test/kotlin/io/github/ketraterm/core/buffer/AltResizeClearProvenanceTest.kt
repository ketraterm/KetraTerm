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
package io.github.ketraterm.core.buffer

import io.github.ketraterm.core.TerminalBuffers
import io.github.ketraterm.core.api.TerminalRenderBuffer
import io.github.ketraterm.core.engine.MutationEngine
import io.github.ketraterm.core.model.CellColor
import io.github.ketraterm.core.model.UnderlineStyle
import io.github.ketraterm.core.state.TerminalState
import io.github.ketraterm.protocol.DecRectangleAttribute
import io.github.ketraterm.protocol.TerminalGraphicsCommand
import io.github.ketraterm.protocol.TerminalGraphicsResult
import io.github.ketraterm.render.api.TerminalRenderBufferKind
import io.github.ketraterm.render.api.TerminalRenderCellFlags
import io.github.ketraterm.render.api.TerminalRenderColorKind
import io.github.ketraterm.render.api.TerminalRenderFrame
import io.github.ketraterm.render.api.TerminalRenderAttrs
import io.github.ketraterm.render.api.TerminalRenderImage
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * Verifies the alternate-screen resize-clear provenance and buffer phase
 * contract described by the C1 table, plus the visible content distinction.
 */
class AltResizeClearProvenanceTest {
    private data class Meta(
        val columns: Int,
        val rows: Int,
        val terminalColumns: Int,
        val terminalRows: Int,
        val activeBuffer: TerminalRenderBufferKind,
        val bufferPhase: Long,
        val resizeCleared: Boolean,
        val resizeSequence: Long,
    )

    private fun TerminalRenderBuffer.meta(
        scrollbackOffset: Int = 0,
        viewportRows: Int = 0,
    ): Meta {
        var result: Meta? = null
        val consumer = io.github.ketraterm.render.api.TerminalRenderFrameConsumer { frame ->
            result =
                Meta(
                    columns = frame.columns,
                    rows = frame.rows,
                    terminalColumns = frame.terminalColumns,
                    terminalRows = frame.terminalRows,
                    activeBuffer = frame.activeBuffer,
                    bufferPhase = frame.bufferPhase,
                    resizeCleared = frame.resizeCleared,
                    resizeSequence = frame.resizeSequence,
                )
        }
        if (viewportRows > 0) {
            readRenderFrame(scrollbackOffset, viewportRows, consumer)
        } else {
            readRenderFrame(scrollbackOffset, consumer)
        }
        return checkNotNull(result)
    }

    /** Test-local visible grid content predicate per C1: glyph/cluster/background/image. */
    private fun TerminalRenderFrame.hasVisibleGridContent(): Boolean {
        val gridTop = (rows - terminalRows).coerceAtLeast(0)
        val code = IntArray(columns)
        val attrs = LongArray(columns)
        val flags = IntArray(columns)
        for (row in gridTop until rows) {
            copyLine(row, code, 0, attrs, 0, flags, 0)
            for (column in 0 until columns) {
                val cellFlags = flags[column]
                if (cellFlags and TerminalRenderCellFlags.EMPTY != 0) continue
                val attr = attrs[column]
                val background = TerminalRenderAttrs.backgroundKind(attr) != TerminalRenderColorKind.DEFAULT ||
                    TerminalRenderAttrs.isInverse(attr)
                val cluster = cellFlags and TerminalRenderCellFlags.CLUSTER != 0
                val glyph = cluster ||
                    (cellFlags and TerminalRenderCellFlags.CODEPOINT != 0 && code[column] != ' '.code)
                if (glyph || background) return true
            }
        }
        var visibleImage = false
        copyImages { _, column, row, width, height, _, _, _, _, clipTop, clipBottom, _ ->
            val left = column
            val right = column + width
            val top = maxOf(row, clipTop, gridTop.toDouble())
            val bottom = minOf(row + height, clipBottom, rows.toDouble())
            if (left < columns && right > 0.0 && top < bottom) visibleImage = true
        }
        return visibleImage
    }

    /** Fresh alternate screen whose storage was replaced by a resize. */
    private fun resizedAlt(): TerminalRenderBuffer =
        TerminalBuffers.create(6, 3).apply {
            enterAltBufferWithoutCursorSave(clearBeforeEnter = false)
            resize(8, 4)
        }.also { assertTrue(it.meta().resizeCleared) }

    @Test
    fun `resize sets alternate provenance and exposes grid geometry separately from overscan`() {
        val buffer = TerminalBuffers.create(6, 3)
        buffer.enterAltBufferWithoutCursorSave(clearBeforeEnter = false)
        buffer.writeText("AB")
        val before = buffer.meta()
        assertEquals(TerminalRenderBufferKind.ALTERNATE, before.activeBuffer)
        assertFalse(before.resizeCleared)
        assertEquals(6, before.terminalColumns)
        assertEquals(3, before.terminalRows)
        assertEquals(0L, before.resizeSequence)

        buffer.resize(8, 4)
        val resized = buffer.meta()
        assertTrue(resized.resizeCleared)
        assertEquals(TerminalRenderBufferKind.ALTERNATE, resized.activeBuffer)
        assertEquals(8, resized.columns)
        assertEquals(4, resized.rows)
        assertEquals(8, resized.terminalColumns)
        assertEquals(4, resized.terminalRows)
        assertEquals(before.bufferPhase, resized.bufferPhase)
        assertEquals(0L, resized.resizeSequence)

        // Same-grid pixel update neither sets nor clears provenance.
        buffer.resize(8, 4, 0, 80, 64)
        assertTrue(buffer.meta().resizeCleared)

        // A resize while primary keeps primary frames unmarked, and any later
        // real switch into alternate terminates the old hold.
        for (enter in listOf<(TerminalRenderBuffer) -> Unit>(
            { it.enterAltBufferWithoutCursorSave(clearBeforeEnter = false) },
            { it.enterAltBufferWithoutCursorSave(clearBeforeEnter = true) },
            { it.enterAltBuffer() },
        )) {
            val other = TerminalBuffers.create(6, 3)
            other.resize(7, 2)
            assertFalse(other.meta().resizeCleared)
            enter(other)
            assertTrue(other.meta().activeBuffer == TerminalRenderBufferKind.ALTERNATE)
            assertFalse(other.meta().resizeCleared)
        }
    }

    @Test
    fun `buffer phase changes only on real switches and separates reentered alternate phases`() {
        val buffer = TerminalBuffers.create(6, 3)
        val initial = buffer.meta().bufferPhase
        assertTrue(initial > 0L)

        buffer.enterAltBuffer()
        val firstAlt = buffer.meta().bufferPhase
        assertTrue(firstAlt > initial)
        buffer.enterAltBuffer()
        buffer.enterAltBufferWithoutCursorSave(clearBeforeEnter = true)
        assertEquals(firstAlt, buffer.meta().bufferPhase, "idempotent alternate entries must not switch")
        buffer.resize(8, 4)
        buffer.writeText("X")
        assertEquals(firstAlt, buffer.meta().bufferPhase, "content changes must not advance the phase")

        buffer.exitAltBuffer()
        val primary = buffer.meta().bufferPhase
        assertTrue(primary > firstAlt)
        buffer.exitAltBuffer()
        buffer.exitAltBufferWithoutCursorRestore()
        assertEquals(primary, buffer.meta().bufferPhase, "idempotent exits must not switch")

        buffer.enterAltBufferWithoutCursorSave(clearBeforeEnter = false)
        val secondAlt = buffer.meta().bufferPhase
        assertTrue(secondAlt > primary && secondAlt != firstAlt)
        buffer.exitAltBufferWithoutCursorRestore()
        buffer.enterAltBufferWithoutCursorSave(clearBeforeEnter = false)
        val thirdAlt = buffer.meta().bufferPhase
        assertTrue(thirdAlt != secondAlt, "same-batch exit and re-entry must use a new phase")
        assertEquals(TerminalRenderBufferKind.ALTERNATE, buffer.meta().activeBuffer)
    }

    @Test
    fun `committed alternate screen operations clear resize provenance`() {
        val operations: List<Pair<String, TerminalRenderBuffer.() -> Unit>> =
            listOf(
                "print codepoint" to { writeCodepoint('x'.code) },
                "print default-background space" to { writeCodepoint(' '.code) },
                "write text" to { writeText("hi") },
                "write ascii span" to { writeAscii(byteArrayOf('a'.code.toByte(), 'b'.code.toByte()), 0, 2) },
                "write repeated cluster" to { writeRepeatedCluster(intArrayOf('a'.code), 1, 2) },
                "write cluster" to { writeCluster(intArrayOf('A'.code, 0x0301), 2) },
                "legal ECH on already blank grid" to { eraseCharacters(2) },
                "legal ECH default count" to { eraseCharacters(0) },
                "EL 0" to { eraseLineToEnd() },
                "EL 1" to { eraseLineToCursor() },
                "EL 2" to { eraseCurrentLine() },
                "ED 0" to { eraseScreenToEnd() },
                "ED 1" to { eraseScreenToCursor() },
                "ED 2" to { eraseEntireScreen() },
                "DECSEL 0" to { selectiveEraseLineToEnd() },
                "DECSEL 1" to { selectiveEraseLineToCursor() },
                "DECSEL 2" to { selectiveEraseCurrentLine() },
                "DECSED 0" to { selectiveEraseScreenToEnd() },
                "DECSED 1" to { selectiveEraseScreenToCursor() },
                "DECSED 2" to { selectiveEraseEntireScreen() },
                "DECERA rectangle" to { eraseRectangle(1, 1, 2, 2, selective = false) },
                "DECSERA rectangle" to { eraseRectangle(1, 1, 2, 2, selective = true) },
                "DECFRA fill" to { fillRectangle('F'.code, 1, 1, 2, 2) },
                "DECCRA copy" to { copyRectangle(1, 1, 2, 2, 0, 1, 1, 0) },
                "DECCARA attribute change" to {
                    changeRectangleAttributes(1, 1, 2, 2, setMask = DecRectangleAttribute.INVERSE, clearMask = 0)
                },
                "DECRARA attribute reverse" to {
                    reverseRectangleAttributes(1, 1, 2, 2, reverseMask = DecRectangleAttribute.INVERSE)
                },
                "SU scroll up" to { scrollUp() },
                "SD scroll down" to { scrollDown() },
                "index at bottom scrolls" to {
                    positionCursor(0, 3)
                    newLine()
                },
                "reverse index at top scrolls" to {
                    positionCursor(0, 0)
                    reverseLineFeed()
                },
                "IL insert lines" to { insertLines(1) },
                "DL delete lines" to { deleteLines(1) },
                "ICH insert blank characters" to { insertBlankCharacters(1) },
                "DCH delete characters" to { deleteCharacters(1) },
                "DECIC insert columns" to { insertColumns(1) },
                "DECDC delete columns" to { deleteColumns(1) },
                "DECALN" to { decaln() },
                "ED 22 move screen to history" to { moveScreenToHistory() },
                "clear screen" to { clearScreen() },
                "erase buffer" to { eraseBuffer() },
            )
        for ((name, operation) in operations) {
            val buffer = resizedAlt()
            operation(buffer)
            assertFalse(buffer.meta().resizeCleared, "operation did not clear provenance: $name")
        }
        // ED 3 clears only scrollback history and must preserve provenance.
        val ed3 = resizedAlt()
        ed3.eraseScreenAndHistory()
        assertTrue(ed3.meta().resizeCleared, "ED 3 must not clear resize provenance")
    }

    @Test
    fun `cursor mode title read and history-view operations preserve provenance`() {
        val operations: List<Pair<String, TerminalRenderBuffer.() -> Unit>> =
            listOf(
                "window title" to { setWindowTitle("title") },
                "icon title" to { setIconTitle("icon") },
                "cursor position" to { positionCursor(3, 2) },
                "cursor column" to { positionCursorColumn(3) },
                "cursor row" to { positionCursorRow(2) },
                "cursor up" to { cursorUp() },
                "cursor down" to { cursorDown() },
                "cursor left" to { cursorLeft() },
                "cursor right" to { cursorRight() },
                "carriage return" to { carriageReturn() },
                "line feed without scroll" to { newLine() },
                "reverse index without scroll" to {
                    positionCursor(0, 3)
                    reverseLineFeed()
                },
                "DECSC/DECRC cursor save restore" to {
                    saveCursor()
                    positionCursor(3, 3)
                    restoreCursor()
                },
                "insert mode" to { setInsertMode(true) },
                "auto wrap" to { setAutoWrap(false) },
                "origin mode" to { setOriginMode(true) },
                "reverse video" to { setReverseVideo(true) },
                "cursor visible" to { setCursorVisible(false) },
                "cursor blinking" to { setCursorBlinking(false) },
                "cursor shape" to { setCursorShape(io.github.ketraterm.render.api.TerminalRenderCursorShape.BAR) },
                "reset cursor style" to { resetCursorStyle() },
                "bracketed paste" to { setBracketedPasteEnabled(true) },
                "focus reporting" to { setFocusReportingEnabled(true) },
                "synchronized output flag on" to { setSynchronizedOutput(true) },
                "synchronized output flag off" to {
                    setSynchronizedOutput(true)
                    setSynchronizedOutput(false)
                },
                "kitty keyboard flags" to {
                    setKittyKeyboardFlags(1)
                    pushKittyKeyboardFlags(2)
                    popKittyKeyboardFlags(1)
                },
                "palette stack" to { pushColors(); popColors() },
                "left-right margin mode" to { setLeftRightMarginMode(true) },
                "scroll region only" to { setScrollRegion(1, 3) },
                "horizontal margins only" to {
                    setLeftRightMarginMode(true)
                    setLeftRightMargins(1, 4)
                },
                "window pixel metadata" to { setWindowSizePixels(80, 64) },
                "read frame" to { readRenderFrame { } },
                "read frame at offset" to { readRenderFrame(0) { } },
                "read frame with viewport rows" to { readRenderFrame(0, 4) { } },
                "read absolute range" to { readRenderFrameForAbsoluteRange(0L, 0L) { } },
                "DECSACE extent only" to { setAttributeChangeExtent(2) },
                "DECSCA protection only" to { setSelectiveEraseProtection(true) },
                "SGR pen only" to { updatePenColors(background = CellColor.indexed(1), inverse = true) },
                "idempotent clear-enter while alternate" to { enterAltBufferWithoutCursorSave(clearBeforeEnter = true) },
                "idempotent 1049 enter while alternate" to { enterAltBuffer() },
            )
        for ((name, operation) in operations) {
            val buffer = resizedAlt()
            operation(buffer)
            assertTrue(buffer.meta().resizeCleared, "operation unexpectedly cleared provenance: $name")
        }
    }

    @Test
    fun `soft reset preserves provenance while full reset and real switches end it`() {
        val alt = resizedAlt()
        alt.softReset()
        assertTrue(alt.meta().resizeCleared, "DECSTR must not clear resize provenance")
        assertEquals(8, alt.meta().terminalColumns)
        assertEquals(4, alt.meta().terminalRows)

        alt.reset()
        assertFalse(alt.meta().resizeCleared, "RIS must end provenance")
        assertEquals(TerminalRenderBufferKind.PRIMARY, alt.meta().activeBuffer)

        val exiting = resizedAlt()
        exiting.exitAltBuffer()
        assertFalse(exiting.meta().resizeCleared)
        exiting.enterAltBufferWithoutCursorSave(clearBeforeEnter = false)
        assertFalse(exiting.meta().resizeCleared, "a new alternate phase is not resize-cleared")
    }

    @Test
    fun `internal state hook clears only on committed alternate mutations and reset`() {
        val state = TerminalState(initialWidth = 4, initialHeight = 2, maxHistory = 0)
        val engine = MutationEngine(state)

        state.markAltStorageReplacedByResize()
        assertTrue(state.isAltResizeCleared)
        engine.printCodepoint('P'.code, 1)
        assertTrue(state.isAltResizeCleared, "primary writes must not clear alternate provenance")

        state.enterAltScreen(false)
        assertFalse(state.isAltResizeCleared, "a real switch clears provenance")
        state.markAltStorageReplacedByResize()
        engine.printCodepoint('A'.code, 1)
        assertFalse(state.isAltResizeCleared)

        // Grapheme continuation commits onto the remembered cell and must clear.
        state.markAltStorageReplacedByResize()
        assertTrue(state.isAltResizeCleared)
        engine.updatePreviousCluster(intArrayOf('A'.code, 0x0301), 2, 1)
        assertFalse(state.isAltResizeCleared, "committed cluster continuation must clear")

        state.markAltStorageReplacedByResize()
        state.recordTerminalReset()
        assertFalse(state.isAltResizeCleared, "RIS clears every screen's provenance")
    }

    @Test
    fun `graphics placement display replace delete and clear clear provenance while transfer alone does not`() {
        // Decoded kitty/sixel submissions share this exact commit path.
        val displayed = TerminalBuffers.create(10, 4).apply {
            enterAltBufferWithoutCursorSave(clearBeforeEnter = false)
            resize(11, 4, 0, 110, 80)
        }
        assertTrue(displayed.meta().resizeCleared)
        displayed.applyDecodedGraphicsCommand(
            graphicsCommand('a' to 'T'.code.toLong(), 'i' to 7, 'p' to 1, 'C' to 1, 'c' to 1, 'r' to 1),
            fakeImage(2, 2),
            TerminalGraphicsResult.OK,
            true,
        )
        assertFalse(displayed.meta().resizeCleared, "displaying a visible placement must clear")

        // Pure resource transmission leaves provenance intact.
        val transferred = resizedAlt().apply {
            resize(8, 4, 0, 80, 80)
        }
        assertTrue(transferred.meta().resizeCleared)
        transferred.applyDecodedGraphicsCommand(
            graphicsCommand('a' to 't'.code.toLong(), 'i' to 3, 's' to 2, 'v' to 2),
            fakeImage(2, 2),
            TerminalGraphicsResult.OK,
            true,
        )
        assertTrue(transferred.meta().resizeCleared, "resource transfer alone must not clear")

        // Placing an already transferred resource commits and clears.
        transferred.applyGraphicsCommand(
            graphicsCommand('a' to 'p'.code.toLong(), 'i' to 3, 'p' to 1, 'f' to 32, 'C' to 1, 'c' to 1, 'r' to 1),
            ByteArray(0),
            0,
            TerminalGraphicsResult.OK,
            true,
        )
        assertFalse(transferred.meta().resizeCleared, "committed placement must clear")

        // Direct engine-level check for deleting a visible placement while provenance is true.
        val state = TerminalState(initialWidth = 8, initialHeight = 4, maxHistory = 0)
        state.windowPixelWidth = 80
        state.windowPixelHeight = 80
        val graphicsEngine = io.github.ketraterm.core.graphics.GraphicsEngine(state, MutationEngine(state))
        state.enterAltScreen(false)
        graphicsEngine.applyDecodedGraphicsCommand(
            graphicsCommand('a' to 'T'.code.toLong(), 'i' to 9, 'p' to 1, 'C' to 1, 'c' to 1, 'r' to 1),
            fakeImage(2, 2),
            TerminalGraphicsResult.OK,
            true,
        )
        state.markAltStorageReplacedByResize()
        assertTrue(state.isAltResizeCleared)
        graphicsEngine.applyGraphicsCommand(
            graphicsCommand('a' to 'd'.code.toLong(), 'd' to 'a'.code.toLong(), 'i' to 9, 'p' to 1, 'f' to 32),
            ByteArray(0),
            0,
            TerminalGraphicsResult.OK,
            true,
        )
        assertFalse(state.isAltResizeCleared, "deleting a placement must clear provenance")
    }

    @Test
    fun `visible content distinguishes glyphs clusters backgrounds images and overscan`() {
        val buffer = TerminalBuffers.create(6, 2, maxHistory = 8)
        buffer.enterAltBufferWithoutCursorSave(clearBeforeEnter = false)
        buffer.resize(7, 2)
        buffer.readRenderFrame { frame ->
            assertTrue(frame.resizeCleared)
            assertFalse(frame.hasVisibleGridContent(), "fresh resize-cleared grid has no visible content")
        }

        buffer.writeCodepoint(' '.code)
        buffer.readRenderFrame { frame ->
            assertFalse(frame.resizeCleared, "committed default-background space still clears provenance")
            assertFalse(frame.hasVisibleGridContent(), "default-background space is not visible content")
        }

        // Non-default and inverse backgrounds on spaces are content.
        val background = TerminalBuffers.create(6, 2).apply {
            enterAltBufferWithoutCursorSave(clearBeforeEnter = false)
            updatePenColors(background = CellColor.indexed(1))
            writeCodepoint(' '.code)
        }
        background.readRenderFrame { assertTrue(it.hasVisibleGridContent()) }
        val inverse = TerminalBuffers.create(6, 2).apply {
            enterAltBufferWithoutCursorSave(clearBeforeEnter = false)
            updatePenColors(inverse = true)
            writeCodepoint(' '.code)
        }
        inverse.readRenderFrame { assertTrue(it.hasVisibleGridContent()) }

        // A real glyph and a grapheme cluster are content.
        val glyph = TerminalBuffers.create(6, 2).apply {
            enterAltBufferWithoutCursorSave(clearBeforeEnter = false)
            writeCodepoint('A'.code)
        }
        glyph.readRenderFrame { assertTrue(it.hasVisibleGridContent()) }
        val cluster = TerminalBuffers.create(6, 2).apply {
            enterAltBufferWithoutCursorSave(clearBeforeEnter = false)
            writeCluster(intArrayOf('e'.code, 0x0301), 2)
        }
        cluster.readRenderFrame { assertTrue(it.hasVisibleGridContent()) }

        // A visible image placement counts; content only in overscan rows does not.
        val image = TerminalBuffers.create(6, 2).apply {
            enterAltBufferWithoutCursorSave(clearBeforeEnter = false)
            resize(7, 2, 0, 70, 40)
            positionCursor(0, 0)
            applyDecodedGraphicsCommand(
                graphicsCommand('a' to 'T'.code.toLong(), 'i' to 5, 'p' to 1, 'C' to 1, 'c' to 1, 'r' to 1),
                fakeImage(1, 1),
                TerminalGraphicsResult.OK,
                true,
            )
        }
        image.readRenderFrame { assertTrue(it.hasVisibleGridContent()) }

        val overscan = TerminalBuffers.create(4, 2, maxHistory = 8)
        repeat(4) {
            overscan.writeCodepoint('H'.code)
            overscan.newLine()
        }
        overscan.positionCursor(0, 0)
        overscan.eraseScreenToEnd()
        overscan.readRenderFrame(scrollbackOffset = 2, viewportRows = 4) { frame ->
            assertEquals(4, frame.rows)
            assertEquals(2, frame.terminalRows)
            assertEquals(4, frame.terminalColumns)
            assertFalse(frame.hasVisibleGridContent(), "content confined to overscan rows is not visible grid content")
        }
    }

    private fun graphicsCommand(vararg entries: Pair<Char, Long>): TerminalGraphicsCommand =
        object : TerminalGraphicsCommand {
            override fun value(key: Char): Long =
                entries.firstOrNull { it.first == key }?.second ?: if (key == 'f') 100 else TerminalGraphicsCommand.OMITTED
        }

    private fun fakeImage(
        width: Int,
        height: Int,
    ): TerminalRenderImage =
        object : TerminalRenderImage {
            override val width = width
            override val height = height

            override fun copyArgb(
                destination: IntArray,
                offset: Int,
            ): Unit = error("Core commit paths retain the immutable resource without copying pixels")
        }
}
