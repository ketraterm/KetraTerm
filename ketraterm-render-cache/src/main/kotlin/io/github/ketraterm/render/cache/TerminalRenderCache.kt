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

import io.github.ketraterm.render.api.*

// Bound payloads from external frames; normal parser clusters are much smaller.
internal const val MAX_COPIED_CLUSTER_CODEPOINTS = 256

/**
 * Caller-owned primitive cache for render frames.
 *
 * This cache consumes [TerminalRenderFrameReader] and stores copied primitive
 * row data after the frame callback returns. It deliberately contains no
 * backend-specific glyph runs, font state, paint objects, selection model, or UI
 * timer logic. Swing, Compose, and other renderers can build their local layout
 * and paint caches from this primitive data.
 *
 * Cell and row planes may have spare capacity when [rowCapacityReserve] is
 * non-zero. Only the prefix addressed by [columns] and [rows] is part of the
 * current frame. The reserve lets renderers change a viewport's logical row
 * count, for example while smooth-scroll overscan is active, without replacing
 * the primitive arrays in the frame-update hot path.
 *
 * This cache is mutable and requires caller confinement or external serialization.
 * Array properties expose cache-owned storage for allocation-free reading. Do not mutate
 * their contents or retain them across updates/reset, which may reuse or replace storage.
 * Caches borrowed from a publisher are read-only for the duration of its reader lease.
 *
 * @param columns initial cache width in cells.
 * @param rows initial cache height in rows.
 * @param rowCapacityReserve spare rows retained whenever primitive storage is
 * allocated; must be non-negative.
 */
public class TerminalRenderCache(
    columns: Int,
    rows: Int,
    private val rowCapacityReserve: Int,
) : TerminalRenderFrameConsumer {
    private val emptyPalette = TerminalColorPalette()
    private var sourceReader: TerminalRenderFrameReader? = null

    /** Whether this cache contains a successfully copied frame from its current source. */
    public var hasFrame: Boolean = false
        private set

    /**
     * Creates a cache whose primitive planes exactly fit its initial shape.
     *
     * @param columns initial cache width in cells.
     * @param rows initial cache height in rows.
     */
    public constructor(columns: Int, rows: Int) : this(columns, rows, rowCapacityReserve = 0)

    /**
     * Cached visible width in cells.
     */
    public var columns: Int = columns
        private set

    /**
     * Cached visible height in rows.
     */
    public var rows: Int = rows
        private set

    /**
     * Retained history lines reported by the most recent frame.
     */
    public var historySize: Int = 0
        private set

    /**
     * Resolved scrollback offset copied by the most recent frame.
     */
    public var scrollbackOffset: Int = 0
        private set

    /**
     * History lines discarded due to capacity wrapping since initialization.
     */
    public var discardedCount: Long = 0L
        private set

    /**
     * Copied code words in row-major order. See [TerminalRenderFrame.copyLine].
     */
    public var codeWords: IntArray = IntArray(0)
        private set

    /**
     * Copied primary public render attribute words in row-major order.
     */
    public var attrWords: LongArray = LongArray(0)
        private set

    /**
     * Copied public render cell flags in row-major order.
     */
    public var flags: IntArray = IntArray(0)
        private set

    /**
     * Copied optional public extra-attribute words in row-major order.
     */
    public var extraAttrWords: LongArray = LongArray(0)
        private set

    /**
     * Copied optional hyperlink identifiers in row-major order. Zero means no
     * hyperlink.
     */
    public var hyperlinkIds: IntArray = IntArray(0)
        private set

    /**
     * Copied cluster references in row-major order. Zero means no cluster;
     * other values pack a codepoint offset in the high 32 bits and a codepoint
     * length in the low 32 bits.
     */
    public var clusterRefs: LongArray = LongArray(0)
        private set

    /**
     * Packed codepoint storage referenced by [clusterRefs].
     */
    public var clusterCodepoints: IntArray = IntArray(0)
        private set

    /**
     * Cached per-row render generations.
     */
    public var lineGenerations: LongArray = LongArray(0)
        private set

    /**
     * Cached per-row stable logical line identities.
     *
     * These ids are copied every frame and move with terminal content through
     * scroll and resize reflow. `0` means the source frame did not expose an id.
     */
    public var lineIds: LongArray = LongArray(0)
        private set

    /**
     * Cached per-row soft-wrap flags.
     */
    public var lineWrapped: BooleanArray = BooleanArray(0)
        private set

    /**
     * Cached per-row marker for visible cells carrying the SGR blink attribute.
     *
     * Renderers use this metadata to schedule blink-phase repaints without
     * scanning attribute words on timer ticks.
     */
    public var lineHasBlinkingText: BooleanArray = BooleanArray(0)
        private set

    /**
     * Whether any copied visible row contains SGR blinking text.
     */
    public var hasBlinkingText: Boolean = false
        private set

    /**
     * Last copied frame generation.
     */
    public var frameGeneration: Long = UNINITIALIZED_GENERATION
        private set

    /**
     * Last copied structure generation.
     */
    public var structureGeneration: Long = UNINITIALIZED_GENERATION
        private set

    /** Last copied [TerminalRenderFrame.contentGeneration], including a reader's conservative fallback. */
    public var contentGeneration: Long = UNINITIALIZED_GENERATION
        private set

    /** Last copied retained-history replacement/reflow generation. */
    public var historyContentGeneration: Long = UNINITIALIZED_GENERATION
        private set

    /** Last copied viewport-independent output boundary; [Long.MAX_VALUE] means unknown. */
    public var outputEndAbsoluteRow: Long = Long.MAX_VALUE
        private set

    /**
     * Last copied active buffer kind.
     */
    public var activeBuffer: TerminalRenderBufferKind = TerminalRenderBufferKind.PRIMARY
        private set

    /**
     * Last copied color palette.
     */
    public var palette: TerminalColorPalette = emptyPalette
        private set

    /**
     * Last copied cursor column.
     */
    public var cursorColumn: Int = 0
        private set

    /**
     * Last copied cursor row.
     */
    public var cursorRow: Int = 0
        private set

    /**
     * Last copied cursor visibility.
     */
    public var cursorVisible: Boolean = false
        private set

    /**
     * Last copied cursor blinking mode.
     */
    public var cursorBlinking: Boolean = false
        private set

    /**
     * Last copied cursor shape.
     */
    public var cursorShape: TerminalRenderCursorShape = TerminalRenderCursorShape.BLOCK
        private set

    /**
     * Last copied cursor generation.
     */
    public var cursorGeneration: Long = UNINITIALIZED_GENERATION
        private set

    /** Last copied delayed-wrap state, independent of the visible cursor coordinates. */
    public var cursorPendingWrap: Boolean = false
        private set

    /** Last copied proof that printable wrapping uses unrestricted full-screen margins. */
    public var hasFullScreenMargins: Boolean = false
        private set

    /**
     * Last copied session-local viewport resize sequence, or zero when the source
     * does not expose one. See [TerminalRenderFrame.resizeSequence].
     */
    public var resizeSequence: Long = 0L
        private set

    /**
     * Last copied active-buffer display phase identity, or zero when the source
     * does not expose one. See [TerminalRenderFrame.bufferPhase].
     */
    public var bufferPhase: Long = 0L
        private set

    /**
     * Last copied alternate resize-clear provenance, false for frame-less caches
     * and sources without provenance. See [TerminalRenderFrame.resizeCleared].
     */
    public var resizeCleared: Boolean = false
        private set

    /**
     * Last copied terminal grid width in columns, zero before a frame is copied or
     * after reset. See [TerminalRenderFrame.terminalColumns].
     */
    public var terminalColumns: Int = 0
        private set

    /**
     * Last copied terminal grid height in rows, excluding render-only overscan
     * rows and zero before a frame is copied or after reset.
     * See [TerminalRenderFrame.terminalRows].
     */
    public var terminalRows: Int = 0
        private set

    /**
     * Convenience cursor snapshot for tests and compatibility callers.
     *
     * Hot render paths should consume primitive cursor fields directly to avoid
     * allocating a value object on every frame.
     */
    public val cursor: TerminalRenderCursor?
        get() {
            if (!hasCursor) return null
            return TerminalRenderCursor(
                column = cursorColumn,
                row = cursorRow,
                visible = cursorVisible,
                blinking = cursorBlinking,
                shape = cursorShape,
                generation = cursorGeneration,
            )
        }

    /**
     * Whether the most recent [updateFrom] call changed the logical frame shape.
     *
     * Reserved row capacity can satisfy a row-only shape change without
     * replacing primitive storage. Consumers should still treat this as a
     * structural repaint signal because [columns] or [rows] changed.
     */
    public var shapeChangedOnLastUpdate: Boolean = false
        private set

    /**
     * Whether the most recent [updateFrom] call changed the cursor state.
     */
    public var cursorChangedOnLastUpdate: Boolean = false
        private set

    /**
     * Copied placements borrowed with this cache and replaced on update or reset.
     * Individual [TerminalRenderImage] resources are immutable and may be retained.
     */
    public val images: TerminalRenderImages = TerminalRenderImages()

    /** Immutable glyph glossary associated with these copied cells. It may outlive the cache lease. */
    public var registeredGlyphs: TerminalRenderGlyphs = TerminalRenderGlyphs.EMPTY
        internal set

    /**
     * Last copied image/placement generation, meaningful only while [hasFrame] is true.
     * Compare for equality and qualify it by source identity and viewport mapping.
     */
    public var graphicsGeneration: Long = UNINITIALIZED_GENERATION
        private set

    private var clusterCodepointCount: Int = 0
    private var nextClusterCodepoints: IntArray = IntArray(INITIAL_CLUSTER_CODEPOINT_CAPACITY)
    private var nextClusterCodepointCount: Int = 0
    private var clusterSinkRow: Int = NO_CLUSTER_SINK_ROW
    private var clusterSinkRefs: LongArray = LongArray(0)
    private var storageRows: Int = 0
    private var hasCursor: Boolean = false
    private var nextCursorColumn: Int = 0
    private var nextCursorRow: Int = 0
    private var nextCursorVisible: Boolean = false
    private var nextCursorBlinking: Boolean = false
    private var nextCursorShape: TerminalRenderCursorShape = TerminalRenderCursorShape.BLOCK
    private var nextCursorGeneration: Long = UNINITIALIZED_GENERATION

    /**
     * Reused sink to avoid allocating one capturing lambda per copied row.
     *
     * [clusterSinkRow] is set immediately before [TerminalRenderFrame.copyLine]
     * and reset immediately after it. This object must not escape this cache.
     */
    private val reusableClusterDataSink =
        TerminalRenderClusterDataSink { column, codepoints, offset, length ->
            val row = clusterSinkRow
            val copiedRefs = clusterSinkRefs
            check(row != NO_CLUSTER_SINK_ROW) {
                "TerminalRenderClusterDataSink invoked outside copyLine"
            }
            check(row in 0 until this@TerminalRenderCache.rows) {
                "Cluster sink row out of bounds: row=$row, rows=${this@TerminalRenderCache.rows}"
            }
            check(column in 0 until this@TerminalRenderCache.columns) {
                "Cluster sink column out of bounds: column=$column, columns=${this@TerminalRenderCache.columns}"
            }

            copiedRefs[rowOffset(row) + column] = appendNextCluster(codepoints, offset, length)
        }

    /**
     * Reused sink to copy cursor primitives without allocating a cursor object.
     */
    private val reusableCursorSink =
        TerminalRenderCursorSink { column, row, visible, blinking, shape, generation ->
            nextCursorColumn = column
            nextCursorRow = row
            nextCursorVisible = visible
            nextCursorBlinking = blinking
            nextCursorShape = shape
            nextCursorGeneration = generation
        }

    init {
        require(columns > 0) { "columns must be > 0, was $columns" }
        require(rows > 0) { "rows must be > 0, was $rows" }
        require(rowCapacityReserve >= 0) {
            "rowCapacityReserve must be >= 0, was $rowCapacityReserve"
        }
        resizeStorage(columns, rows)
    }

    /**
     * Ends the current source lifetime and clears its copied cells and metadata.
     *
     * Dimensions and all primitive storage are retained for reuse. [hasFrame] remains
     * false until another frame is copied. Owners must reset when unbinding a source,
     * including owners that deliver frames directly through [accept].
     */
    public fun reset() {
        images.clear()
        sourceReader = null
        codeWords.fill(0)
        attrWords.fill(TerminalRenderAttrs.DEFAULT)
        flags.fill(TerminalRenderCellFlags.EMPTY)
        extraAttrWords.fill(TerminalRenderExtraAttrs.DEFAULT)
        hyperlinkIds.fill(0)
        clusterRefs.fill(NO_CLUSTER_REF)
        clusterCodepoints.fill(0)
        nextClusterCodepoints.fill(0)
        lineGenerations.fill(UNINITIALIZED_GENERATION)
        lineIds.fill(0L)
        lineWrapped.fill(false)
        lineHasBlinkingText.fill(false)
        shapeChangedOnLastUpdate = false
        resetMetadata()
    }

    private fun prepareForRead(reader: TerminalRenderFrameReader) {
        if (sourceReader === reader) return
        reset()
        sourceReader = reader
    }

    /**
     * Copies changed rows and cursor state from [reader].
     *
     * The read callback is used only to copy primitive frame data into this
     * cache. After this method returns, renderers should build glyph or text
     * runs from the copied rows and paint from their own backend-specific state.
     *
     * @param reader source of the short-lived render frame.
     */
    public fun updateFrom(reader: TerminalRenderFrameReader) {
        updateFrom(reader, scrollbackOffset = 0)
    }

    /**
     * Copies changed rows and cursor state for a caller-owned scrollback
     * viewport.
     *
     * [scrollbackOffset] is requested in lines from the live bottom viewport.
     * The reader clamps it to available history; this cache stores the resolved
     * value reported by the frame and treats changes to it as row-mapping
     * changes even when line generations happen to match.
     *
     * @param reader source of the short-lived render frame.
     * @param scrollbackOffset requested lines above the live bottom viewport.
     */
    public fun updateFrom(
        reader: TerminalRenderFrameReader,
        scrollbackOffset: Int,
    ) {
        updateFrom(reader, scrollbackOffset, viewportRows = 0)
    }

    /**
     * Copies changed rows and cursor state for a caller-owned scrollback
     * viewport with optional render-only overscan rows.
     *
     * A [viewportRows] value greater than zero asks the reader for that many
     * rows without resizing terminal state. Readers clamp the resolved count
     * before exposing [TerminalRenderFrame.rows], and this cache resizes only to
     * the resolved frame shape.
     *
     * Reader identity owns the generation namespace; replacement readers force a full copy.
     *
     * @param reader source of the short-lived render frame.
     * @param scrollbackOffset requested lines above the live bottom viewport.
     * @param viewportRows requested render rows, or zero for the reader default.
     */
    public fun updateFrom(
        reader: TerminalRenderFrameReader,
        scrollbackOffset: Int,
        viewportRows: Int,
    ) {
        updateFrom(reader, scrollbackOffset, viewportRows, TerminalRenderGlyphs.EMPTY)
    }

    /** Copies a viewport with the immutable glyph glossary supplied by its source. */
    public fun updateFrom(
        reader: TerminalRenderFrameReader,
        scrollbackOffset: Int,
        viewportRows: Int,
        registeredGlyphs: TerminalRenderGlyphs,
    ) {
        prepareForRead(reader)
        readFrame {
            if (viewportRows > 0) {
                reader.readRenderFrame(scrollbackOffset, viewportRows, this)
            } else {
                reader.readRenderFrame(scrollbackOffset, this)
            }
        }
        if (hasFrame) this.registeredGlyphs = registeredGlyphs
    }

    /**
     * Copies retained rows in an inclusive absolute range from [reader].
     *
     * Uses the same source lifetime as viewport reads, so equal generations from a
     * replacement reader cannot reuse old cells. Bounds are resolved by the reader
     * inside its frame callback, using this cache as the consumer.
     */
    public fun updateFromAbsoluteRange(
        reader: TerminalRenderFrameReader,
        startAbsoluteRow: Long,
        endAbsoluteRow: Long,
    ) {
        prepareForRead(reader)
        readFrame { reader.readRenderFrameForAbsoluteRange(startAbsoluteRow, endAbsoluteRow, this) }
    }

    private inline fun readFrame(read: () -> Unit) {
        var completed = false
        try {
            read()
            completed = true
        } finally {
            if (!completed) {
                hasFrame = false
                images.clear()
                registeredGlyphs = TerminalRenderGlyphs.EMPTY
            }
        }
    }

    /**
     * Bulk-copies a stable published cache into this caller-owned cache.
     *
     * The caller must keep [source] leased from its publisher for the duration
     * of this call. Primitive storage is reused whenever the destination has
     * sufficient capacity, and no per-cell objects are allocated.
     *
     * @param source stable published cache to copy.
     */
    public fun updateFrom(source: TerminalRenderCache) {
        require(source !== this) { "source cache must differ from destination cache" }
        images.clear()
        registeredGlyphs = TerminalRenderGlyphs.EMPTY
        hasFrame = false

        val previousColumns = columns
        val previousRows = rows
        val previousCellCount = previousColumns * previousRows
        val oldHasCursor = hasCursor
        val oldCursorColumn = cursorColumn
        val oldCursorRow = cursorRow
        val oldCursorVisible = cursorVisible
        val oldCursorBlinking = cursorBlinking
        val oldCursorShape = cursorShape
        val oldCursorGeneration = cursorGeneration
        val oldCursorPendingWrap = cursorPendingWrap
        shapeChangedOnLastUpdate = columns != source.columns || rows != source.rows
        if (columns != source.columns || source.rows > storageRows) {
            resizeStorage(source.columns, source.rows)
        } else {
            rows = source.rows
        }

        if (!source.hasFrame) {
            reset()
            return
        }

        val cellCount = source.columns * source.rows
        System.arraycopy(source.codeWords, 0, codeWords, 0, cellCount)
        System.arraycopy(source.attrWords, 0, attrWords, 0, cellCount)
        System.arraycopy(source.flags, 0, flags, 0, cellCount)
        System.arraycopy(source.extraAttrWords, 0, extraAttrWords, 0, cellCount)
        System.arraycopy(source.hyperlinkIds, 0, hyperlinkIds, 0, cellCount)
        System.arraycopy(source.clusterRefs, 0, clusterRefs, 0, cellCount)
        System.arraycopy(source.lineGenerations, 0, lineGenerations, 0, source.rows)
        System.arraycopy(source.lineIds, 0, lineIds, 0, source.rows)
        System.arraycopy(source.lineWrapped, 0, lineWrapped, 0, source.rows)
        System.arraycopy(source.lineHasBlinkingText, 0, lineHasBlinkingText, 0, source.rows)

        if (previousColumns == source.columns && source.rows < previousRows) {
            codeWords.fill(0, cellCount, previousCellCount)
            attrWords.fill(TerminalRenderAttrs.DEFAULT, cellCount, previousCellCount)
            flags.fill(TerminalRenderCellFlags.EMPTY, cellCount, previousCellCount)
            extraAttrWords.fill(TerminalRenderExtraAttrs.DEFAULT, cellCount, previousCellCount)
            hyperlinkIds.fill(0, cellCount, previousCellCount)
            clusterRefs.fill(0L, cellCount, previousCellCount)
            lineGenerations.fill(UNINITIALIZED_GENERATION, source.rows, previousRows)
            lineIds.fill(0L, source.rows, previousRows)
            lineWrapped.fill(false, source.rows, previousRows)
            lineHasBlinkingText.fill(false, source.rows, previousRows)
        }

        val previousClusterCodepointCount = clusterCodepointCount
        if (clusterCodepoints.size < source.clusterCodepointCount) {
            clusterCodepoints = IntArray(source.clusterCodepointCount)
        }
        System.arraycopy(
            source.clusterCodepoints,
            0,
            clusterCodepoints,
            0,
            source.clusterCodepointCount,
        )
        if (source.clusterCodepointCount < previousClusterCodepointCount) {
            clusterCodepoints.fill(0, source.clusterCodepointCount, previousClusterCodepointCount)
        }
        clusterCodepointCount = source.clusterCodepointCount

        images.copyFrom(source.images)
        registeredGlyphs = source.registeredGlyphs
        graphicsGeneration = source.graphicsGeneration
        historySize = source.historySize
        scrollbackOffset = source.scrollbackOffset
        discardedCount = source.discardedCount
        hasBlinkingText = source.hasBlinkingText
        frameGeneration = source.frameGeneration
        contentGeneration = source.contentGeneration
        historyContentGeneration = source.historyContentGeneration
        outputEndAbsoluteRow = source.outputEndAbsoluteRow
        structureGeneration = source.structureGeneration
        activeBuffer = source.activeBuffer
        palette = source.palette
        resizeSequence = source.resizeSequence
        bufferPhase = source.bufferPhase
        resizeCleared = source.resizeCleared
        terminalColumns = source.terminalColumns
        terminalRows = source.terminalRows
        hasCursor = source.hasCursor
        cursorColumn = source.cursorColumn
        cursorRow = source.cursorRow
        cursorVisible = source.cursorVisible
        cursorBlinking = source.cursorBlinking
        cursorShape = source.cursorShape
        cursorGeneration = source.cursorGeneration
        cursorPendingWrap = source.cursorPendingWrap
        hasFullScreenMargins = source.hasFullScreenMargins
        cursorChangedOnLastUpdate =
            oldHasCursor != hasCursor ||
            oldCursorColumn != cursorColumn ||
            oldCursorRow != cursorRow ||
            oldCursorVisible != cursorVisible ||
            oldCursorBlinking != cursorBlinking ||
            oldCursorShape != cursorShape ||
            oldCursorGeneration != cursorGeneration ||
            oldCursorPendingWrap != cursorPendingWrap
        sourceReader = source.sourceReader
        hasFrame = true
    }

    /**
     * Copies row data, cursor state, active buffer kind, and color palette
     * from the given [frame] into this cache's primitive storage.
     *
     * Direct consumers own the source lifetime: call [reset] before delivering frames
     * from another source. Prefer [updateFrom] or [updateFromAbsoluteRange] when a reader
     * is available; they qualify row generations by reader identity automatically.
     *
     * @param frame the short-lived render frame snapshot to copy from.
     * @throws IllegalArgumentException if the frame geometry or required storage capacity is invalid.
     */
    override fun accept(frame: TerminalRenderFrame) {
        images.clear()
        registeredGlyphs = TerminalRenderGlyphs.EMPTY
        val previouslyHadFrame = hasFrame
        hasFrame = false
        shapeChangedOnLastUpdate = false
        frame.requireValidGeometry()

        if (columns != frame.columns || rows != frame.rows) {
            if (columns != frame.columns || frame.rows > storageRows) {
                resizeStorage(frame.columns, frame.rows)
            } else {
                rows = frame.rows
            }
            shapeChangedOnLastUpdate = true
            structureGeneration = UNINITIALIZED_GENERATION
        }

        cursorChangedOnLastUpdate = false

        val viewportChanged = this.scrollbackOffset != frame.scrollbackOffset
        val structureChanged =
            !previouslyHadFrame || shapeChangedOnLastUpdate || structureGeneration != frame.structureGeneration || viewportChanged
        if (structureChanged) {
            clearAllClusters()
        }
        beginClusterCopy()

        var row = 0
        var nextHasBlinkingText = false
        while (row < frame.rows) {
            val lineGeneration = frame.lineGeneration(row)
            val lineId = frame.lineId(row)
            val wrapped = frame.lineWrapped(row)

            if (
                structureChanged ||
                lineGenerations[row] != lineGeneration ||
                lineIds[row] != lineId ||
                lineWrapped[row] != wrapped
            ) {
                clearClusterRow(row)

                val offset = rowOffset(row)
                clusterSinkRow = row
                clusterSinkRefs = clusterRefs
                try {
                    frame.copyLine(
                        row = row,
                        codeWords = codeWords,
                        codeOffset = offset,
                        attrWords = attrWords,
                        attrOffset = offset,
                        flags = flags,
                        flagOffset = offset,
                        extraAttrWords = extraAttrWords,
                        extraAttrOffset = offset,
                        hyperlinkIds = hyperlinkIds,
                        hyperlinkOffset = offset,
                        clusterDataSink = reusableClusterDataSink,
                    )
                } finally {
                    clusterSinkRow = NO_CLUSTER_SINK_ROW
                    clusterSinkRefs = EMPTY_LONG_REFS
                }

                lineGenerations[row] = lineGeneration
                lineIds[row] = lineId
                lineWrapped[row] = wrapped
                lineHasBlinkingText[row] = rowHasBlinkingText(offset)
            } else {
                preserveClusterRow(row)
            }

            if (lineHasBlinkingText[row]) nextHasBlinkingText = true
            row++
        }
        finishClusterCopy()
        hasBlinkingText = nextHasBlinkingText

        activeBuffer = frame.activeBuffer
        palette = frame.palette
        resizeSequence = frame.resizeSequence
        bufferPhase = frame.bufferPhase
        resizeCleared = frame.resizeCleared
        terminalColumns = frame.terminalColumns
        terminalRows = frame.terminalRows

        copyCursorFrom(frame)

        historySize = frame.historySize
        this.scrollbackOffset = frame.scrollbackOffset
        frameGeneration = frame.frameGeneration
        contentGeneration = frame.contentGeneration
        historyContentGeneration = frame.historyContentGeneration
        outputEndAbsoluteRow = frame.outputEndAbsoluteRow
        structureGeneration = frame.structureGeneration
        discardedCount = frame.discardedCount
        try {
            images.copyFrom(frame)
            graphicsGeneration = frame.graphicsGeneration
            hasFrame = true
        } finally {
            if (!hasFrame) images.clear()
        }
    }

    private fun resizeStorage(
        newColumns: Int,
        newRows: Int,
    ) {
        require(newColumns > 0) { "columns must be > 0, was $newColumns" }
        require(newRows > 0) { "rows must be > 0, was $newRows" }

        require(newRows <= Int.MAX_VALUE - rowCapacityReserve) {
            "row capacity overflows Int: rows=$newRows, reserve=$rowCapacityReserve"
        }
        val newStorageRows = newRows + rowCapacityReserve
        require(newColumns <= Int.MAX_VALUE / newStorageRows) {
            "cell capacity overflows Int: columns=$newColumns, rows=$newRows, reserve=$rowCapacityReserve"
        }

        columns = newColumns
        rows = newRows
        storageRows = newStorageRows

        val cellCount = newColumns * newStorageRows
        codeWords = IntArray(cellCount)
        attrWords = LongArray(cellCount)
        flags = IntArray(cellCount)
        extraAttrWords = LongArray(cellCount)
        hyperlinkIds = IntArray(cellCount)
        clusterRefs = LongArray(cellCount)
        clusterCodepoints = IntArray(0)
        clusterCodepointCount = 0
        nextClusterCodepointCount = 0

        lineGenerations = LongArray(newStorageRows) { UNINITIALIZED_GENERATION }
        lineIds = LongArray(newStorageRows)
        lineWrapped = BooleanArray(newStorageRows)
        lineHasBlinkingText = BooleanArray(newStorageRows)
        resetMetadata()
    }

    private fun resetMetadata() {
        images.clear()
        registeredGlyphs = TerminalRenderGlyphs.EMPTY
        graphicsGeneration = UNINITIALIZED_GENERATION
        hasFrame = false
        hasBlinkingText = false
        clusterCodepointCount = 0
        nextClusterCodepointCount = 0
        hasCursor = false
        cursorColumn = 0
        cursorRow = 0
        cursorVisible = false
        cursorBlinking = false
        cursorShape = TerminalRenderCursorShape.BLOCK
        cursorGeneration = UNINITIALIZED_GENERATION
        cursorPendingWrap = false
        hasFullScreenMargins = false
        resizeSequence = 0L
        bufferPhase = 0L
        resizeCleared = false
        terminalColumns = 0
        terminalRows = 0
        historySize = 0
        scrollbackOffset = 0
        discardedCount = 0L
        frameGeneration = UNINITIALIZED_GENERATION
        contentGeneration = UNINITIALIZED_GENERATION
        historyContentGeneration = UNINITIALIZED_GENERATION
        outputEndAbsoluteRow = Long.MAX_VALUE
        structureGeneration = UNINITIALIZED_GENERATION
        activeBuffer = TerminalRenderBufferKind.PRIMARY
        palette = emptyPalette
        cursorChangedOnLastUpdate = false
        clusterSinkRow = NO_CLUSTER_SINK_ROW
        clusterSinkRefs = EMPTY_LONG_REFS
    }

    private fun rowHasBlinkingText(offset: Int): Boolean {
        val end = offset + columns
        var index = offset
        while (index < end) {
            if (
                flags[index] and TerminalRenderCellFlags.EMPTY == 0 &&
                TerminalRenderAttrs.isBlink(attrWords[index])
            ) {
                return true
            }
            index++
        }
        return false
    }

    private fun copyCursorFrom(frame: TerminalRenderFrame) {
        val oldHasCursor = hasCursor
        val oldCursorColumn = cursorColumn
        val oldCursorRow = cursorRow
        val oldCursorVisible = cursorVisible
        val oldCursorBlinking = cursorBlinking
        val oldCursorShape = cursorShape
        val oldCursorGeneration = cursorGeneration
        val nextCursorPendingWrap = frame.cursorPendingWrap

        frame.copyCursor(reusableCursorSink)

        cursorChangedOnLastUpdate = !oldHasCursor ||
            oldCursorColumn != nextCursorColumn ||
            oldCursorRow != nextCursorRow ||
            oldCursorVisible != nextCursorVisible ||
            oldCursorBlinking != nextCursorBlinking ||
            oldCursorShape != nextCursorShape ||
            oldCursorGeneration != nextCursorGeneration ||
            cursorPendingWrap != nextCursorPendingWrap

        hasCursor = true
        cursorColumn = nextCursorColumn
        cursorRow = nextCursorRow
        cursorVisible = nextCursorVisible
        cursorBlinking = nextCursorBlinking
        cursorShape = nextCursorShape
        cursorGeneration = nextCursorGeneration
        cursorPendingWrap = nextCursorPendingWrap
        hasFullScreenMargins = frame.hasFullScreenMargins
    }

    private fun clearAllClusters() {
        var row = 0
        while (row < rows) {
            clearClusterRow(row)
            row++
        }
    }

    private fun clearClusterRow(row: Int) {
        val start = rowOffset(row)
        clusterRefs.fill(NO_CLUSTER_REF, start, start + columns)
    }

    private fun beginClusterCopy() {
        nextClusterCodepointCount = 0
    }

    private fun finishClusterCopy() {
        val previous = clusterCodepoints
        clusterCodepoints = nextClusterCodepoints
        clusterCodepointCount = nextClusterCodepointCount
        nextClusterCodepoints = previous
        nextClusterCodepointCount = 0
    }

    private fun preserveClusterRow(row: Int) {
        val start = rowOffset(row)
        val end = start + columns
        var index = start
        while (index < end) {
            val ref = clusterRefs[index]
            if (ref != NO_CLUSTER_REF) {
                val offset = clusterOffset(ref)
                val length = clusterLength(ref)
                clusterRefs[index] = appendNextCluster(clusterCodepoints, offset, length)
            }
            index++
        }
    }

    private fun appendNextCluster(
        codepoints: IntArray,
        offset: Int,
        length: Int,
    ): Long {
        require(length > 0) { "cluster length must be > 0, was $length" }
        require(offset >= 0) { "cluster offset must be >= 0, was $offset" }

        val copiedLength = minOf(length, MAX_COPIED_CLUSTER_CODEPOINTS)
        require(codepoints.size - offset >= copiedLength) {
            "cluster source has insufficient capacity: size=${codepoints.size}, offset=$offset, length=$copiedLength"
        }
        require(nextClusterCodepointCount <= Int.MAX_VALUE - copiedLength) {
            "cluster codepoint count overflows Int: current=$nextClusterCodepointCount, length=$copiedLength"
        }

        ensureNextClusterCapacity(nextClusterCodepointCount + copiedLength)
        val nextOffset = nextClusterCodepointCount
        System.arraycopy(codepoints, offset, nextClusterCodepoints, nextOffset, copiedLength)
        nextClusterCodepointCount += copiedLength
        return packClusterRef(nextOffset, copiedLength)
    }

    private fun ensureNextClusterCapacity(required: Int) {
        if (required <= nextClusterCodepoints.size) return

        require(nextClusterCodepoints.size <= Int.MAX_VALUE / 2) {
            "cluster codepoint capacity overflows Int: required=$required"
        }
        var newCapacity = maxOf(INITIAL_CLUSTER_CODEPOINT_CAPACITY, nextClusterCodepoints.size * 2)
        while (newCapacity < required) {
            require(newCapacity <= Int.MAX_VALUE / 2) {
                "cluster codepoint capacity overflows Int: required=$required"
            }
            newCapacity *= 2
        }
        nextClusterCodepoints = nextClusterCodepoints.copyOf(newCapacity)
    }

    /**
     * Returns cluster text for diagnostics or compatibility callers.
     *
     * Rendering should consume [clusterRefs] and [clusterCodepoints] directly so
     * repeated paint passes do not allocate strings for cache hits.
     *
     * @param row zero-based row index.
     * @param column zero-based column index.
     * @return the string representing the grapheme cluster, or null if no cluster exists.
     * @throws IllegalArgumentException if [row] or [column] is outside the logical frame dimensions.
     */
    public fun clusterText(
        row: Int,
        column: Int,
    ): String? {
        require(column in 0 until columns) { "column must be within cache columns, was $column" }
        val ref = clusterRefs[rowOffset(row) + column]
        if (ref == NO_CLUSTER_REF) return null
        return String(clusterCodepoints, clusterOffset(ref), clusterLength(ref))
    }

    /**
     * Returns the row-major base offset for [row] in flattened cell planes.
     *
     * @param row zero-based row index.
     * @return the flat index pointing to the start of the row.
     * @throws IllegalArgumentException if [row] is outside the logical frame dimensions.
     */
    public fun rowOffset(row: Int): Int {
        require(row in 0 until rows) { "row must be within cache rows, was $row" }
        return row * columns
    }

    /**
     * Returns the codepoint offset encoded in [ref].
     *
     * @param ref packed cluster reference.
     * @return the starting index of the cluster in [clusterCodepoints].
     */
    public fun clusterOffset(ref: Long): Int = (ref ushr 32).toInt()

    /**
     * Returns the codepoint length encoded in [ref].
     *
     * @param ref packed cluster reference.
     * @return the number of codepoints in the cluster.
     */
    public fun clusterLength(ref: Long): Int = (ref and 0xFFFF_FFFFL).toInt()

    private companion object {
        private const val UNINITIALIZED_GENERATION = -1L
        private const val NO_CLUSTER_SINK_ROW = -1
        private const val NO_CLUSTER_REF = 0L
        private const val INITIAL_CLUSTER_CODEPOINT_CAPACITY = 256

        private val EMPTY_LONG_REFS = LongArray(0)

        private fun packClusterRef(
            offset: Int,
            length: Int,
        ): Long = (offset.toLong() shl 32) or (length.toLong() and 0xFFFF_FFFFL)
    }
}
