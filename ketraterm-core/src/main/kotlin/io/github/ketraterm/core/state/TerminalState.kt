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
package io.github.ketraterm.core.state

import io.github.ketraterm.core.graphics.GraphicsStore
import io.github.ketraterm.core.model.*
import io.github.ketraterm.render.api.TerminalColorPalette
import io.github.ketraterm.render.api.TerminalRenderCursorShape

/**
 * The global hardware context of the terminal.
 *
 * Owns the global mode flags, pen, dimensions, and tab stops, and routes all
 * read/write operations to the correct [ScreenBuffer] via [activeBuffer].
 *
 * [primaryBuffer] and [altBuffer] each own independent rings of self-contained rows so a resize of one buffer
 * can never corrupt the other.
 */
internal class TerminalState(
    initialWidth: Int,
    initialHeight: Int,
    maxHistory: Int,
) {
    private var nextLineId: Long = 1L

    // Global hardware state.

    val dimensions = GridDimensions(initialWidth, initialHeight)
    val modes = TerminalModes()
    val tabStops = TabStops(initialWidth)
    val pen = Pen()
    val hostResponses = HostResponseQueue()
    val graphics =
        GraphicsStore()

    /** `false` for DECSACE stream extent (the terminal default), `true` for exact rectangle. */
    var isAttributeChangeExtentRectangle: Boolean = false
    var themePalette = TerminalColorPalette()
    var palette = themePalette
    private val colorStack = arrayOfNulls<TerminalColorPalette>(10)
    private var colorStackDepth = 0
    var windowPixelWidth: Int = 0
    var windowPixelHeight: Int = 0

    @Volatile
    var areChangeNotificationsAllowed: Boolean = true
    var isMinimized: Boolean = false
    var windowTitle: String = ""
        set(value) {
            if (field != value) {
                field = value
                markVisualChanged()
            }
        }
    var iconTitle: String = ""
        set(value) {
            if (field != value) {
                field = value
                markVisualChanged()
            }
        }

    var defaultCursorShape: TerminalRenderCursorShape = TerminalRenderCursorShape.BLOCK

    // Valid only while alternate is active; separate from the application's DECSC save slot.
    private var primaryCursorShape: TerminalRenderCursorShape = TerminalRenderCursorShape.BLOCK
    private var primaryCursorBlinking: Boolean = true

    var cursorShape: TerminalRenderCursorShape = TerminalRenderCursorShape.BLOCK
        set(value) {
            if (field != value) {
                field = value
                markCursorChanged()
            }
        }

    var frameGeneration: Long = 0L
        private set

    var contentGeneration: Long = 0L
        private set

    /** Global interpretation of stored attributes, including both buffers and retained history. */
    var globalAttributeGeneration: Long = 0L
        private set

    var structureGeneration: Long = 0L
        private set

    var cursorGeneration: Long = 0L
        private set

    /**
     * Identity of the continuous active-buffer display phase.
     *
     * Advances on every real primary/alternate switch, so leaving and re-entering
     * the alternate screen yields a new phase even though the active buffer kind
     * is again alternate. Idempotent mode requests and other screen mutations do
     * not advance it. Positive; zero is reserved for providers without phase data.
     */
    var bufferPhase: Long = 1L
        private set

    /**
     * Whether a viewport resize rebuilt and cleared alternate storage and no
     * committed application screen operation has followed.
     *
     * Only reported while the alternate screen is active. Cursor, mode, title,
     * focus, read-only frame and scrollback-view operations leave it intact;
     * committed alt-screen writes, erases, scrolls, graphics placement changes,
     * buffer switches, clears and RIS terminate it.
     */
    var isAltResizeCleared: Boolean = false
        private set

    var lastPrintableRow: Int = NO_PRINTABLE_CELL
        private set

    var lastPrintableCol: Int = NO_PRINTABLE_CELL
        private set

    // Physical screens.

    val primaryBuffer =
        ScreenBuffer(initialWidth, initialHeight, maxHistory, ::allocateLineId)
            .apply { clearGrid(pen.currentAttr, pen.currentExtendedAttr, initialHeight) }

    /** Alternate buffer always has zero scrollback. */
    val altBuffer =
        ScreenBuffer(initialWidth, initialHeight, maxHistory = 0, ::allocateLineId)
            .apply { clearGrid(pen.currentAttr, pen.currentExtendedAttr, initialHeight) }

    // Hot-swap pointer.

    var activeBuffer: ScreenBuffer = primaryBuffer
        private set

    val isAltScreenActive: Boolean
        get() = activeBuffer === altBuffer

    /**
     * Switches to the alternate screen.
     *
     * When [clearBeforeEnter] is true, the alternate grid, margins, cursor, and
     * saved-cursor slot are reset before activation. This is used by `1047` and
     * `1049`. Non-clearing `47` entries reuse the alternate buffer's existing
     * content and cursor state.
     *
     * Saves primary cursor presentation independently of the DECSC slot.
     * No-op when already in the alternate screen.
     */
    fun enterAltScreen(clearBeforeEnter: Boolean) {
        if (isAltScreenActive) return
        graphics.invalidateTransfer()
        primaryCursorShape = cursorShape
        primaryCursorBlinking = modes.isCursorBlinking
        if (clearBeforeEnter) {
            graphics.clear(true, data = true)
            altBuffer.clearGrid(pen.blankAttr, pen.blankExtendedAttr, dimensions.height)
            altBuffer.resetScrollRegion(dimensions.height)
            altBuffer.resetLeftRightMargins(dimensions.width)
            altBuffer.cursor.col = 0
            altBuffer.cursor.row = 0
            altBuffer.cursor.pendingWrap = false
            altBuffer.savedCursor.clear()
            altBuffer.clearKittyKeyboardStack()
        }
        activeBuffer = altBuffer
        advanceBufferPhase()
        // A real switch (with or without its companion clear) terminates an old hold.
        isAltResizeCleared = false
        modes.kittyKeyboardFlags = activeBuffer.kittyKeyboardFlags
    }

    /**
     * Returns to the primary screen and restores its cursor shape and blink flag.
     *
     * The `1049` caller also restores its DECSC slot after switching; `47` and
     * `1047` leave cursor position alone. Alternate content remains available to
     * non-clearing entries until a clearing entry or resize discards it.
     */
    fun exitAltScreen() {
        if (!isAltScreenActive) return
        graphics.invalidateTransfer()
        activeBuffer = primaryBuffer
        advanceBufferPhase()
        isAltResizeCleared = false
        primaryBuffer.savedCursor.followsPrimaryResize = false
        modes.kittyKeyboardFlags = activeBuffer.kittyKeyboardFlags
        cursorShape = primaryCursorShape
        modes.isCursorBlinking = primaryCursorBlinking
    }

    // Transparent engine accessors.

    val ring
        get() = activeBuffer.ring
    val cursor: Cursor
        get() = activeBuffer.cursor
    val savedCursor
        get() = activeBuffer.savedCursor
    val scrollTop
        get() = activeBuffer.scrollTop
    val scrollBottom
        get() = activeBuffer.scrollBottom
    val effectiveLeftMargin: Int
        get() = if (modes.isLeftRightMarginMode) activeBuffer.leftMargin else 0
    val effectiveRightMargin: Int
        get() = if (modes.isLeftRightMarginMode) activeBuffer.rightMargin else dimensions.width - 1

    /** A margin limits movement toward it, but never pulls an outside cursor back inside. */
    fun cursorLeftBoundary(column: Int): Int = if (column < effectiveLeftMargin) 0 else effectiveLeftMargin

    fun cursorRightBoundary(column: Int): Int = if (column > effectiveRightMargin) dimensions.width - 1 else effectiveRightMargin

    val isFullViewportScroll: Boolean
        get() = activeBuffer.isFullViewportScroll(dimensions.height)
    val historySize: Int
        get() = (activeBuffer.ring.size - dimensions.height).coerceAtLeast(0)

    fun resolveRingIndex(viewportRow: Int): Int = liveViewportTopIndex() + viewportRow

    fun clampScrollbackOffset(scrollbackOffset: Int): Int = scrollbackOffset.coerceIn(0, historySize)

    fun resolveScrollbackRingIndex(
        viewportRow: Int,
        scrollbackOffset: Int,
    ): Int = liveViewportTopIndex() - clampScrollbackOffset(scrollbackOffset) + viewportRow

    private fun liveViewportTopIndex(): Int = (activeBuffer.ring.size - dimensions.height).coerceAtLeast(0)

    // Convenience helpers.

    /**
     * Records that a viewport resize rebuilt and cleared alternate storage.
     * Called from the single alt-storage replacement point in buffer resize.
     */
    fun markAltStorageReplacedByResize() {
        isAltResizeCleared = true
    }

    /**
     * Central internal hook for application screen operations that actually
     * changed visible terminal content. Must be called from primitive commit
     * points (writes, erases, row edits, scrolling, graphics placement changes),
     * never from generic generation/invalidation helpers.
     *
     * Clears the alternate resize provenance because the application has now
     * asserted screen content; operations committed on the primary screen do
     * not affect the alternate screen's own provenance.
     */
    fun recordScreenMutation() {
        if (activeBuffer === altBuffer) isAltResizeCleared = false
    }

    /** Records that a full terminal reset (RIS) cleared all resize provenance. */
    fun recordTerminalReset() {
        isAltResizeCleared = false
    }

    private fun advanceBufferPhase() {
        bufferPhase = if (bufferPhase == Long.MAX_VALUE) 1L else bufferPhase + 1L
    }

    fun markVisualChanged() {
        frameGeneration++
    }

    fun markLineChanged(line: Line) {
        markVisualChanged()
        contentGeneration++
        line.renderGeneration = frameGeneration
    }

    fun markVisibleLinesChanged() {
        for (row in 0 until dimensions.height) {
            markLineChanged(ring[resolveRingIndex(row)])
        }
    }

    /** Invalidates rendered attributes without mutating stored cells or walking retained history. */
    fun markGlobalAttributesChanged() {
        markVisualChanged()
        globalAttributeGeneration++
    }

    fun markStructureChanged() {
        markVisualChanged()
        contentGeneration++
        structureGeneration++
    }

    fun markCursorChanged() {
        markVisualChanged()
        cursorGeneration++
    }

    fun allocateLineId(): Long {
        val id = nextLineId
        nextLineId++
        if (nextLineId <= 0L) {
            nextLineId = 1L
        }
        return id
    }

    fun clearLineAsNew(
        line: Line,
        attr: Long,
        extendedAttr: Long,
    ) {
        line.assignLineId(allocateLineId())
        line.clear(attr, extendedAttr)
    }

    fun rememberPrintableCell(
        row: Int,
        col: Int,
    ) {
        lastPrintableRow = row
        lastPrintableCol = col
    }

    fun clearLastPrintableCell() {
        lastPrintableRow = NO_PRINTABLE_CELL
        lastPrintableCol = NO_PRINTABLE_CELL
    }

    /**
     * Clears the phantom-column pending-wrap flag and any pending printable
     * continuation target on the active cursor.
     */
    fun cancelPendingWrap() {
        activeBuffer.cursor.pendingWrap = false
        clearLastPrintableCell()
    }

    fun pushColors() {
        if (colorStackDepth == colorStack.size) {
            System.arraycopy(colorStack, 1, colorStack, 0, colorStack.size - 1)
            colorStackDepth--
        }
        colorStack[colorStackDepth++] = palette
    }

    fun popColors(): TerminalColorPalette? {
        if (colorStackDepth == 0) return null
        val index = --colorStackDepth
        val saved = colorStack[index]
        colorStack[index] = null
        return saved
    }

    fun clearColorStack() {
        colorStack.fill(null, 0, colorStackDepth)
        colorStackDepth = 0
    }

    private companion object {
        private const val NO_PRINTABLE_CELL: Int = -1
    }
}
