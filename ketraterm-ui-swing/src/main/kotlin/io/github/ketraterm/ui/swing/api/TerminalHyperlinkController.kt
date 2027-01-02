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
package io.github.ketraterm.ui.swing.api

import io.github.ketraterm.render.api.TerminalRenderAttrs
import io.github.ketraterm.render.api.TerminalRenderBufferKind
import io.github.ketraterm.render.cache.TerminalRenderCache
import io.github.ketraterm.ui.swing.input.hyperlinkNavigationModifierDown
import io.github.ketraterm.ui.swing.render.hyperlinkIdForCell
import java.awt.Cursor
import java.awt.event.MouseEvent
import javax.swing.SwingUtilities

internal data class TerminalHyperlinkOccurrence(
    val uri: String?,
    val action: SwingHyperlinkAction? = null,
    val sourceRange: SwingHyperlinkTextRange? = null,
)

internal interface TerminalHyperlinkHost {
    val renderCache: TerminalRenderCache
    var cursor: Cursor

    fun cellAt(
        x: Int,
        y: Int,
    ): Long

    fun repaintHyperlinkSpan(
        startRow: Int,
        startColumn: Int,
        endRow: Int,
        endColumn: Int,
    )

    fun hyperlinkIdAt(
        row: Int,
        column: Int,
    ): Int

    fun isHyperlinkResolvable(hyperlinkId: Int): Boolean

    fun openHyperlink(hyperlinkId: Int): Boolean

    fun openHyperlink(
        hyperlinkId: Int,
        event: MouseEvent,
    ): Boolean = openHyperlink(hyperlinkId)

    fun hyperlinkActivation(hyperlinkId: Int): SwingHyperlinkActivation = SwingHyperlinkActivation.MODIFIER

    fun hyperlinkAction(hyperlinkId: Int): SwingHyperlinkAction? = null

    fun enterHyperlink(
        action: SwingHyperlinkAction,
        row: Int,
        startColumn: Int,
        endColumn: Int,
    ) = Unit

    /** Resolved target/range identity of the occurrence currently addressed by [hyperlinkId]. */
    fun hyperlinkOccurrence(hyperlinkId: Int): TerminalHyperlinkOccurrence? = null

    /** Current session binding identity, used to reject presses that survive a rebind. */
    fun bindingIdentity(): Any? = null
}

internal class TerminalHyperlinkController(
    private val host: TerminalHyperlinkHost,
) {
    companion object {
        private const val NO_HYPERLINK_ID = 0
        private val HAND_CURSOR: Cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
        private val DEFAULT_CURSOR: Cursor = Cursor.getDefaultCursor()

        private fun unpackCellColumn(packed: Long): Int = (packed ushr 32).toInt()

        private fun unpackCellRow(packed: Long): Int = packed.toInt()
    }

    var hover = TerminalHyperlinkHover()
        private set
    private var pendingHover = TerminalHyperlinkHover()
    val hoveredHyperlinkId: Int get() = hover.hyperlinkId
    val hyperlinkActivationHover: Boolean get() = hover.activation
    val hoveredSegmentCount: Int get() = hover.segmentCount
    private var pointerKnown = false
    private var pointerX = 0
    private var pointerY = 0
    private var controlDown = false
    private var pressedHyperlinkId = 0
    private var pressedBinding: Any? = null
    private var pressedAbsoluteRow = 0L
    private var pressedColumn = 0
    private var pressedLineId = 0L
    private var pressedLineGeneration = 0L
    private var pressedHistoryGeneration = 0L
    private var pressedBuffer = TerminalRenderBufferKind.PRIMARY
    private var pressedBufferPhase = 0L
    private var pressedColumns = 0
    private var pressedRows = 0
    private var pressedOccurrence: TerminalHyperlinkOccurrence? = null
    private var pressedOccurrenceCaptured = false
    private var pressedSegments: List<PressedOccurrenceSegment> = emptyList()
    private var pressedCells: List<PressedOccurrenceCell> = emptyList()
    private var hoverAction: SwingHyperlinkAction? = null
    private var pressedStartsSelectionDrag = false

    /** True when the last accepted press is a DIRECT unmodified graph link that should also arm a selection drag. */
    val pressedHyperlinkStartsSelectionDrag: Boolean get() = pressedStartsSelectionDrag

    private data class PressedOccurrenceSegment(
        val absoluteRow: Long,
        val startColumn: Int,
        val endColumn: Int,
        val lineId: Long,
        val lineGeneration: Long,
    )

    private data class PressedOccurrenceCell(
        val absoluteRow: Long,
        val column: Int,
        val codeWord: Int,
        val flags: Int,
        val attr: Long,
        val extraAttr: Long,
    )

    fun segmentRow(index: Int): Int = hover.row(index)

    fun segmentStartColumn(index: Int): Int = hover.start(index)

    fun segmentEndColumn(index: Int): Int = hover.end(index)

    fun handleMouseMoved(
        event: MouseEvent,
        enabled: Boolean = true,
    ) {
        controlDown = hyperlinkNavigationModifierDown(event)
        pointerKnown = true
        pointerX = event.x
        pointerY = event.y
        if (!enabled) {
            clearHyperlinkHover(forgetPointer = false)
            return
        }
        val id = hyperlinkIdAt(event)
        val cell = host.cellAt(event.x, event.y)
        if (id == hoveredHyperlinkId && hover.contains(unpackCellRow(cell), unpackCellColumn(cell))) {
            updateHyperlinkActivationHover(controlDown)
        } else {
            refreshHyperlinkHover()
        }
    }

    /** Restores stationary-pointer state after showing or returning to the application. */
    fun updatePointerPosition(
        x: Int,
        y: Int,
        enabled: Boolean = true,
    ) {
        pointerKnown = true
        pointerX = x
        pointerY = y
        if (enabled) refreshHyperlinkHover() else clearHyperlinkHover(forgetPointer = false)
    }

    fun handleMouseExited() = clearHyperlinkHover()

    fun handleMousePressed(event: MouseEvent): Boolean {
        resetPressedLink()
        if (!SwingUtilities.isLeftMouseButton(event) ||
            event.clickCount != 1 ||
            (event.isShiftDown && !hyperlinkNavigationModifierDown(event))
        ) {
            return false
        }
        controlDown = hyperlinkNavigationModifierDown(event)
        updatePointerPosition(event.x, event.y)
        val hyperlinkId = hoveredHyperlinkId
        if (hyperlinkId != NO_HYPERLINK_ID &&
            canActivate(hyperlinkId, controlDown)
        ) {
            pressedHyperlinkId = hyperlinkId
            capturePressState(hyperlinkId, event)
            val modified =
                event.modifiersEx and
                    (
                        java.awt.event.InputEvent.SHIFT_DOWN_MASK or
                            java.awt.event.InputEvent.CTRL_DOWN_MASK or
                            java.awt.event.InputEvent.META_DOWN_MASK or
                            java.awt.event.InputEvent.ALT_DOWN_MASK
                    ) != 0
            val directUnmodified = !modified && host.hyperlinkActivation(hyperlinkId) == SwingHyperlinkActivation.DIRECT
            pressedStartsSelectionDrag = directUnmodified
            // Direct unmodified links take over the press/release gesture even under mouse tracking;
            // modifier clicks preserve the existing navigation-modifier policy.
            return controlDown || directUnmodified
        }
        // Direct links still allow a selection drag. Modifier clicks preserve an existing selection.
        return false
    }

    private fun capturePressState(
        hyperlinkId: Int,
        event: MouseEvent,
    ) {
        val cache = host.renderCache
        val cell = host.cellAt(event.x, event.y)
        val row = unpackCellRow(cell)
        val column = unpackCellColumn(cell)
        val top = cache.discardedCount + cache.historySize - cache.scrollbackOffset
        pressedBinding = host.bindingIdentity()
        pressedAbsoluteRow = top + row
        pressedColumn = column
        pressedLineId = cache.lineIds.getOrElse(row) { 0L }
        pressedLineGeneration = cache.lineGenerations.getOrElse(row) { 0L }
        pressedHistoryGeneration = cache.historyContentGeneration
        pressedBuffer = cache.activeBuffer
        pressedBufferPhase = cache.bufferPhase
        pressedColumns = cache.columns
        pressedRows = cache.rows
        val occurrence = host.hyperlinkOccurrence(hyperlinkId)
        pressedOccurrence = occurrence
        pressedOccurrenceCaptured = occurrence != null
        if (occurrence != null) {
            val segments = normalizedHoverSegments(cache, top)
            if (segments.isNotEmpty()) {
                pressedSegments = segments
                pressedCells = captureOccurrenceCells(cache, segments)
            } else {
                // An occurrence without hover segments can still be validated by its pressed cell.
                pressedSegments = emptyList()
                pressedCells = emptyList()
            }
        } else {
            pressedSegments = emptyList()
            pressedCells = emptyList()
        }
    }

    private fun normalizedHoverSegments(
        cache: TerminalRenderCache,
        top: Long,
    ): List<PressedOccurrenceSegment> {
        if (hover.hyperlinkId == NO_HYPERLINK_ID || hover.segmentCount <= 0) return emptyList()
        val result = ArrayList<PressedOccurrenceSegment>(hover.segmentCount)
        for (index in 0 until hover.segmentCount) {
            val row = hover.row(index)
            if (row !in 0 until cache.rows) return emptyList()
            result +=
                PressedOccurrenceSegment(
                    absoluteRow = top + row,
                    startColumn = hover.start(index),
                    endColumn = hover.end(index),
                    lineId = cache.lineIds.getOrElse(row) { 0L },
                    lineGeneration = cache.lineGenerations.getOrElse(row) { 0L },
                )
        }
        return result
    }

    private fun captureOccurrenceCells(
        cache: TerminalRenderCache,
        segments: List<PressedOccurrenceSegment>,
    ): List<PressedOccurrenceCell> {
        val result = ArrayList<PressedOccurrenceCell>()
        val top = cache.discardedCount + cache.historySize - cache.scrollbackOffset
        for (segment in segments) {
            val row = (segment.absoluteRow - top).toInt()
            if (row !in 0 until cache.rows) continue
            val rowOffset = cache.rowOffset(row)
            var column = segment.startColumn.coerceAtLeast(0)
            val end = segment.endColumn.coerceAtMost(cache.columns)
            while (column < end) {
                val index = rowOffset + column
                result +=
                    PressedOccurrenceCell(
                        absoluteRow = segment.absoluteRow,
                        column = column,
                        codeWord = cache.codeWords.getOrElse(index) { 0 },
                        flags = cache.flags.getOrElse(index) { 0 },
                        attr = cache.attrWords.getOrElse(index) { 0L },
                        extraAttr = cache.extraAttrWords.getOrElse(index) { 0L },
                    )
                column++
            }
        }
        return result
    }

    fun handleMouseDragged() {
        resetPressedLink()
    }

    fun handleMouseReleased(event: MouseEvent): Boolean {
        val pressed = pressedHyperlinkId
        if (!SwingUtilities.isLeftMouseButton(event) || pressed == 0) {
            resetPressedLink()
            return false
        }
        try {
            controlDown = hyperlinkNavigationModifierDown(event)
            updatePointerPosition(event.x, event.y)
            val currentId = hoveredHyperlinkId
            val modifier = controlDown
            if (currentId == NO_HYPERLINK_ID) return false
            if (pressedOccurrenceCaptured && pressedOccurrence != null) {
                if (!matchesPressedOccurrence(currentId, pressedOccurrence!!)) {
                    return false
                }
            } else {
                if (currentId != pressed ||
                    (pressed > 0 && !pressedOsc8OccurrenceIsHovered()) ||
                    (pressed < 0 && currentId != pressed)
                ) {
                    return false
                }
            }
            if (!canActivate(currentId, modifier)) return false
            val opened =
                if (pressedOccurrenceCaptured) {
                    host.openHyperlink(currentId, event)
                } else {
                    host.openHyperlink(pressed, event)
                }
            if (!opened) {
                return false
            }
            event.consume()
            return true
        } finally {
            resetPressedLink()
        }
    }

    /** Validates that the occurrence under the pointer is the same verified position, range and target. */
    private fun matchesPressedOccurrence(
        currentId: Int,
        pressedOccurrence: TerminalHyperlinkOccurrence,
    ): Boolean {
        val currentOccurrence = host.hyperlinkOccurrence(currentId) ?: return false
        if (!sameHyperlinkTarget(pressedOccurrence, currentOccurrence)) {
            return false
        }
        if (pressedOccurrence.sourceRange != currentOccurrence.sourceRange) {
            return false
        }
        if (pressedBinding != host.bindingIdentity()) {
            return false
        }
        val cache = host.renderCache
        if (cache.activeBuffer != pressedBuffer ||
            cache.bufferPhase != pressedBufferPhase ||
            cache.historyContentGeneration != pressedHistoryGeneration ||
            cache.columns != pressedColumns ||
            cache.rows != pressedRows
        ) {
            return false
        }
        val top = cache.discardedCount + cache.historySize - cache.scrollbackOffset
        val pressedRowLong = pressedAbsoluteRow - top
        if (pressedRowLong !in 0 until cache.rows.toLong()) {
            return false
        }
        val pressedRow = pressedRowLong.toInt()
        if (pressedColumn !in 0 until cache.columns) return false
        if (!sameLineIdentity(cache, pressedRow, pressedLineId, pressedLineGeneration)) {
            return false
        }
        val currentSegments = normalizedHoverSegments(cache, top)
        if (!segmentsMatch(pressedSegments, currentSegments)) {
            return false
        }
        if (pressedSegments.isNotEmpty() &&
            pressedSegments.none {
                it.absoluteRow == pressedAbsoluteRow &&
                    pressedColumn >= it.startColumn &&
                    pressedColumn < it.endColumn
            }
        ) {
            return false
        }
        for (cell in pressedCells) {
            val rowLong = cell.absoluteRow - top
            if (rowLong !in 0 until cache.rows.toLong()) {
                return false
            }
            if (cell.column !in 0 until cache.columns) return false
            val index = cache.rowOffset(rowLong.toInt()) + cell.column
            if (cache.codeWords.getOrElse(index) { 0 } != cell.codeWord ||
                cache.flags.getOrElse(index) { 0 } != cell.flags ||
                cache.attrWords.getOrElse(index) { 0L } != cell.attr ||
                cache.extraAttrWords.getOrElse(index) { 0L } != cell.extraAttr
            ) {
                return false
            }
        }
        return true
    }


    private fun sameHyperlinkTarget(
        pressedOccurrence: TerminalHyperlinkOccurrence,
        currentOccurrence: TerminalHyperlinkOccurrence,
    ): Boolean {
        return if (pressedOccurrence.uri != null || currentOccurrence.uri != null) {
            pressedOccurrence.uri == currentOccurrence.uri
        } else {
            pressedOccurrence.action === currentOccurrence.action
        }
    }

    private fun sameLineIdentity(
        cache: TerminalRenderCache,
        row: Int,
        lineId: Long,
        lineGeneration: Long,
    ): Boolean {
        val currentLineId = cache.lineIds.getOrElse(row) { 0L }
        return if (lineId != 0L || currentLineId != 0L) {
            lineId == currentLineId
        } else {
            cache.lineGenerations.getOrElse(row) { 0L } == lineGeneration
        }
    }

    private fun segmentsMatch(
        pressed: List<PressedOccurrenceSegment>,
        current: List<PressedOccurrenceSegment>,
    ): Boolean {
        if (pressed.size != current.size) return false
        for (index in pressed.indices) {
            val a = pressed[index]
            val b = current[index]
            if (a.absoluteRow != b.absoluteRow ||
                a.startColumn != b.startColumn ||
                a.endColumn != b.endColumn
            ) {
                return false
            }
            val sameLine =
                if (a.lineId != 0L || b.lineId != 0L) {
                    a.lineId == b.lineId
                } else {
                    a.lineGeneration == b.lineGeneration
                }
            if (!sameLine) return false
        }
        return true
    }

    private fun resetPressedLink() {
        pressedHyperlinkId = 0
        pressedBinding = null
        pressedAbsoluteRow = 0L
        pressedColumn = 0
        pressedLineId = 0L
        pressedLineGeneration = 0L
        pressedHistoryGeneration = 0L
        pressedBuffer = TerminalRenderBufferKind.PRIMARY
        pressedBufferPhase = 0L
        pressedColumns = 0
        pressedRows = 0
        pressedOccurrence = null
        pressedOccurrenceCaptured = false
        pressedSegments = emptyList()
        pressedCells = emptyList()
        pressedStartsSelectionDrag = false
    }

    /** A shared OSC 8 ID cannot identify which displayed occurrence received the press. */
    private fun pressedOsc8OccurrenceIsHovered(): Boolean {
        val cache = host.renderCache
        if (cache.activeBuffer != pressedBuffer || cache.historyContentGeneration != pressedHistoryGeneration) return false
        val row = pressedAbsoluteRow - (cache.discardedCount + cache.historySize - cache.scrollbackOffset)
        return !(row !in 0 until cache.rows.toLong() || !hover.contains(row.toInt(), pressedColumn)) &&
            if (pressedLineId != 0L) {
                cache.lineIds[row.toInt()] == pressedLineId
            } else {
                cache.lineGenerations[row.toInt()] == pressedLineGeneration
            }
    }

    private fun canActivate(
        id: Int,
        modifier: Boolean,
    ): Boolean = host.hyperlinkActivation(id) == SwingHyperlinkActivation.DIRECT || modifier

    fun hyperlinkIdAt(event: MouseEvent): Int {
        val cache = host.renderCache
        if (cache.columns <= 0 || cache.rows <= 0) return NO_HYPERLINK_ID
        return resolvableHyperlinkIdAt(host.cellAt(event.x, event.y))
    }

    fun updateHyperlinkActivationHover(active: Boolean) {
        controlDown = active
        val activation = hoveredHyperlinkId != NO_HYPERLINK_ID && canActivate(hoveredHyperlinkId, active)
        if (hoveredHyperlinkId == NO_HYPERLINK_ID || hyperlinkActivationHover == activation) return
        hover.activation = activation
        updateCursor(activation)
        repaintSegments()
    }

    fun clearHyperlinkHover(forgetPointer: Boolean = true) {
        if (forgetPointer) {
            pointerKnown = false
            controlDown = false
        }
        // Frame/mode refresh while tracking keeps the pressed link gesture validation state.
        if (forgetPointer) resetPressedLink()
        pendingHover.reset()
        applyHyperlinkHover(NO_HYPERLINK_ID)
    }

    /** Reprojects the semantic occurrence after frame, geometry, or detected-link changes. */
    fun refreshHyperlinkHover() {
        if (!pointerKnown) return
        val cache = host.renderCache
        val cell = if (cache.columns > 0 && cache.rows > 0) host.cellAt(pointerX, pointerY) else -1L
        val id = resolvableHyperlinkIdAt(cell)
        pendingHover.reset()
        if (id != NO_HYPERLINK_ID) {
            // Detector IDs identify occurrences; OSC 8 IDs can be shared by separate displayed links.
            for (row in 0 until cache.rows) {
                var column = 0
                while (column < cache.columns) {
                    if (hyperlinkIdAt(row, column) != id) {
                        column++
                        continue
                    }
                    val start = column++
                    while (column < cache.columns && hyperlinkIdAt(row, column) == id) column++
                    pendingHover.add(row, start, column)
                }
            }
        }
        if (id > 0) pendingHover.retainConnected(unpackCellRow(cell), unpackCellColumn(cell), cache)
        applyHyperlinkHover(id)
    }

    private fun applyHyperlinkHover(id: Int) {
        val occurrenceChanged = id != hoveredHyperlinkId
        val activation = id != NO_HYPERLINK_ID && canActivate(id, controlDown)
        pendingHover.setIdentity(id, activation)
        if (!hover.sameAs(pendingHover)) {
            repaintSegments()
            val previous = hover
            hover = pendingHover
            pendingHover = previous
            repaintSegments()
        }
        val action = if (id == 0) null else host.hyperlinkAction(id)
        if (occurrenceChanged || hoverAction !== action) {
            hoverAction?.mouseExited()
            hoverAction = action
            if (action != null && hoveredSegmentCount > 0) {
                val cell = host.cellAt(pointerX, pointerY)
                val row = unpackCellRow(cell)
                val column = unpackCellColumn(cell)
                for (segment in 0 until hoveredSegmentCount) {
                    if (segmentRow(segment) == row && column in segmentStartColumn(segment) until segmentEndColumn(segment)) {
                        host.enterHyperlink(action, row, segmentStartColumn(segment), segmentEndColumn(segment))
                        break
                    }
                }
            }
        }
        updateCursor(activation)
    }

    private fun updateCursor(activation: Boolean) {
        val cursor = if (activation) HAND_CURSOR else DEFAULT_CURSOR
        if (host.cursor !== cursor) host.cursor = cursor
    }

    private fun repaintSegments() {
        for (index in 0 until hoveredSegmentCount) {
            val row = segmentRow(index)
            host.repaintHyperlinkSpan(row, segmentStartColumn(index), row, segmentEndColumn(index))
        }
    }

    private fun resolvableHyperlinkIdAt(cell: Long): Int {
        val cache = host.renderCache
        val column = unpackCellColumn(cell)
        val row = unpackCellRow(cell)
        if (row !in 0 until cache.rows || column !in 0 until cache.columns) return NO_HYPERLINK_ID
        if (TerminalRenderAttrs.isInvisible(cache.attrWords[cache.rowOffset(row) + column])) return NO_HYPERLINK_ID
        val id = hyperlinkIdAt(row, column)
        return if (id != NO_HYPERLINK_ID && host.isHyperlinkResolvable(id)) id else NO_HYPERLINK_ID
    }

    private fun hyperlinkIdAt(
        row: Int,
        column: Int,
    ): Int {
        val cell = host.renderCache.rowOffset(row) + column
        if (TerminalRenderAttrs.isInvisible(host.renderCache.attrWords[cell])) return NO_HYPERLINK_ID
        return hyperlinkIdForCell(host.hyperlinkIdAt(row, column), host.renderCache.flags[cell])
    }
}
