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

private val defaultFramePalette = TerminalColorPalette()

/**
 * Short-lived primitive view of the terminal's render state for one viewport.
 *
 * A frame exposes stable public render encodings, not core internal storage.
 * Consumers should copy rows into caller-owned primitive arrays during the
 * enclosing [TerminalRenderFrameReader.readRenderFrame] callback.
 */
public interface TerminalRenderFrame {
    /**
     * Image-resource, placement or image-geometry invalidation token, local to this
     * source. Compare for inequality and include source, viewport, active buffer and
     * structure in cache keys. Providers implementing [copyImages] must advance this
     * token and [frameGeneration] when their image presentation changes; text-row
     * generations need not change. The default describes a provider without images.
     */
    public val graphicsGeneration: Long get() = 0L

    /**
     * Delivers visible image placements synchronously in back-to-front stacking order.
     * Placement metadata must be copied during this frame's callback; immutable
     * [TerminalRenderImage] resources may be retained. The default supplies no images.
     *
     * @param sink synchronous receiver of placements intersecting this viewport.
     */
    public fun copyImages(sink: TerminalRenderImageSink) {}

    /**
     * Positive number of visible columns in each render row.
     */
    public val columns: Int

    /**
     * Positive number of visible render rows.
     */
    public val rows: Int

    /**
     * Nonnegative number of retained off-screen history lines available in this frame.
     */
    public val historySize: Int
        get() = 0

    /**
     * Clamped scrollback offset used by this frame, in lines from the live
     * bottom viewport. Zero means the frame is pinned to the newest output.
     */
    public val scrollbackOffset: Int
        get() = 0

    /**
     * Number of history lines discarded due to ring buffer capacity wrapping.
     */
    public val discardedCount: Long
        get() = 0L

    /**
     * Monotonic generation that changes on any visually relevant mutation.
     *
     * Consumers can use this as a cheap "anything changed?" check. Callers must
     * compare for equality or inequality rather than assuming the value remains
     * positive forever.
     */
    public val frameGeneration: Long

    /**
     * Generation for retained cell content and terminal-owned row mapping, including
     * off-screen history. Cell, cluster, stored attribute, wrap, resize, scroll, reset, and
     * buffer changes advance this value; cursor and caller-requested viewport changes
     * do not need to. Compare for equality, since generations can wrap.
     *
     * The default conservatively includes all visual changes. Implementations with
     * separate content tracking should override this to let consumers reuse work
     * across cursor-only frames. Generations are local to one content source.
     * Global presentation changes such as reverse video may preserve this value,
     * but must change [lineGeneration] for every row whose rendered attributes change.
     */
    public val contentGeneration: Long
        get() = frameGeneration

    /**
     * Generation of retained-history identity and layout in [activeBuffer].
     *
     * Replacement, clearing and resize/reflow advance this generation. Ordinary
     * live-row edits, history admission and oldest-row eviction preserve it;
     * use row identities/generations and [discardedCount] for those changes.
     * A non-clearing buffer switch preserves each buffer's own generation.
     * Compare for equality, and include source identity and buffer kind in keys.
     *
     * Readers without separate history tracking conservatively invalidate on
     * every [contentGeneration] change.
     */
    public val historyContentGeneration: Long
        get() = contentGeneration

    /**
     * Exclusive absolute row boundary of retained output in the active buffer,
     * independent of the requested viewport. Rows before this boundary include
     * admitted history, written text and explicitly authored blank lines; an
     * untouched live tail is excluded. Cursor movement alone does not advance it.
     * Changes advance [contentGeneration] and [frameGeneration], including an
     * explicit line feed that authors a previously untouched blank row.
     *
     * The boundary may retreat after row replacement and is scoped to
     * [historyContentGeneration]. It does not indicate that the final logical
     * line is immutable or terminated. [Long.MAX_VALUE] means the reader does not
     * expose this information; consumers conservatively use available source rows.
     */
    public val outputEndAbsoluteRow: Long
        get() = Long.MAX_VALUE

    /**
     * Generation that changes when terminal-owned row mapping or shape changes.
     *
     * Resize, full reset, scrolling, buffer switches, and reflow should advance
     * this value. Caller-requested scrollback offset changes are reported via
     * [scrollbackOffset]; render caches should include that value in their own
     * row-copy invalidation key.
     */
    public val structureGeneration: Long

    /**
     * Currently active terminal screen buffer.
     */
    public val activeBuffer: TerminalRenderBufferKind

    /**
     * Session-local viewport resize sequence for the source that produced this frame.
     *
     * Advances only when a terminal viewport resize request actually applied a
     * grid change; pixel-only updates, same-grid requests, and every non-resize
     * mutation preserve it. Compare for equality together with [columns],
     * [terminalRows], [bufferPhase], [resizeCleared] and the source identity. A
     * core mutation that applied before its connector failed still advances the
     * sequence; it does not claim the transport resize succeeded.
     *
     * The default `0` means the provider does not expose resize provenance; it is
     * not a valid applied sequence and must be treated as unknown, never as proof
     * that no resize occurred.
     */
    public val resizeSequence: Long
        get() = 0L

    /**
     * Identity of the continuous active-buffer display phase for this frame.
     *
     * Changes when the terminal really switches between primary and alternate
     * screens, including a clear-entering switch. Exiting and re-entering the
     * alternate screen yields a new phase even when [activeBuffer] is again
     * [TerminalRenderBufferKind.ALTERNATE]. Content mutations, scrolling, cursor or
     * mode changes and viewport reads preserve it.
     *
     * The default `0` means the provider does not expose a phase identity; it is
     * not a valid phase and must be treated as unknown.
     */
    public val bufferPhase: Long
        get() = 0L

    /**
     * Whether this frame shows an alternate screen whose storage was cleared by a
     * viewport resize and has had no later committed application screen operation.
     *
     * The marker describes screen origin, not frame emptiness: committed writes
     * (including default-background spaces), legal erases, scrolls, graphics
     * placement changes, buffer switches, clears and RIS clear it, while cursor,
     * mode, title, focus and read-only operations preserve it. It is reported as
     * `false` while the primary buffer is active. The default `false` means the
     * provider does not report resize provenance; legacy implementations are
     * never classified as a resize-temporary cleared frame.
     */
    public val resizeCleared: Boolean
        get() = false

    /**
     * Terminal grid width in columns, independent of any render-only viewport
     * mapping such as scrollback rows.
     *
     * Providers without separate grid metadata fall back to [columns], which is
     * already the terminal column count.
     */
    public val terminalColumns: Int
        get() = columns

    /**
     * Terminal grid height in rows, excluding render-only overscan rows.
     *
     * [rows] may exceed the live grid when a caller requests overscan. Consumers
     * that classify visible grid content or compare terminal geometry must use
     * this value rather than [rows]. Providers without separate grid metadata fall
     * back to [rows].
     */
    public val terminalRows: Int
        get() = rows

    /**
     * Currently active resolved color palette. The default is shared and immutable.
     */
    public val palette: TerminalColorPalette
        get() = defaultFramePalette

    /**
     * Current render cursor overlay state.
     *
     * Prefer [copyCursor] in frame-copy hot paths so implementations can expose
     * cursor state without allocating this value object.
     */
    public val cursor: TerminalRenderCursor

    /**
     * Whether the cursor is awaiting an automatic wrap after filling the active right margin.
     * The visible [cursor] remains on the last occupied cell while its logical text
     * position is immediately after that cell. This flag does not move the cursor
     * overlay. Providers without delayed-wrap information return false.
     */
    public val cursorPendingWrap: Boolean get() = false

    /**
     * Whether printable wrapping uses the full grid with unrestricted margins.
     * Readers without this optional geometry proof return false; text previews must fail closed.
     */
    public val hasFullScreenMargins: Boolean get() = false

    /**
     * Returns the generation for visible [row].
     *
     * The generation changes when visual cell content, attributes, hyperlink
     * identifiers, cluster text, or the row wrap flag changes.
     *
     * @param row zero-based visible row index.
     * @return row visual generation.
     */
    public fun lineGeneration(row: Int): Long

    /**
     * Returns the stable logical line identity for visible [row].
     *
     * The identity is owned by core and moves with content through scrolling
     * and resize reflow. It is intended for renderer-side metadata projection
     * such as shell integration decorations; renderers must treat `0` as
     * "identity unavailable".
     *
     * @param row zero-based visible row index.
     * @return stable logical line id, or `0` when the frame implementation does
     * not expose one.
     */
    public fun lineId(row: Int): Long = 0L

    /**
     * Reports whether visible [row] soft-wraps into the next row.
     *
     * @param row zero-based visible row index.
     * @return `true` when the row wraps into the following row.
     */
    public fun lineWrapped(row: Int): Boolean

    /**
     * Copies one visible row into caller-owned primitive arrays in logical terminal-column order.
     *
     * All destination arrays must have enough space for [columns] entries from
     * their respective offsets. [extraAttrWords] and [hyperlinkIds] are optional
     * because not every renderer needs those channels.
     *
     * [clusterDataSink] is the preferred primitive handoff for cells marked
     * [TerminalRenderCellFlags.CLUSTER]. [clusterSink] is retained for callers
     * that need text directly; implementations may avoid constructing cluster
     * strings when only [clusterDataSink] is supplied.
     *
     * @param row zero-based visible row index.
     * @param codeWords destination for Unicode scalar values or zero for empty,
     * cluster, and wide trailing cells.
     * @param codeOffset first destination index in [codeWords].
     * @param attrWords destination for stable public render attribute words.
     * @param attrOffset first destination index in [attrWords].
     * @param flags destination for [TerminalRenderCellFlags] bit sets.
     * @param flagOffset first destination index in [flags].
     * @param extraAttrWords optional destination for less common attribute data.
     * @param extraAttrOffset first destination index in [extraAttrWords].
     * @param hyperlinkIds optional destination for public hyperlink identifiers,
     * where zero means no hyperlink.
     * @param hyperlinkOffset first destination index in [hyperlinkIds].
     * @param clusterSink optional receiver for cluster text on cluster cells.
     * @param clusterDataSink optional receiver for primitive cluster code points
     * on cluster cells.
     */
    public fun copyLine(
        row: Int,
        codeWords: IntArray,
        codeOffset: Int = 0,
        attrWords: LongArray,
        attrOffset: Int = 0,
        flags: IntArray,
        flagOffset: Int = 0,
        extraAttrWords: LongArray? = null,
        extraAttrOffset: Int = 0,
        hyperlinkIds: IntArray? = null,
        hyperlinkOffset: Int = 0,
        clusterSink: TerminalRenderClusterSink? = null,
        clusterDataSink: TerminalRenderClusterDataSink? = null,
    )

    /**
     * Copies only text and cell geometry for one visible [row], in logical column order.
     *
     * Overwrites [columns] entries in [codeWords] and [flags] starting at their respective
     * offsets. Encodings and cluster callback lifetimes are identical to [copyLine].
     * No attributes, hyperlinks, palette or cursor data are requested.
     *
     * The compatibility implementation delegates to [copyLine] with temporary attribute
     * storage. Allocation-sensitive frame implementations should override this method
     * to skip attribute translation and copying entirely.
     *
     * @throws IllegalArgumentException if the frame geometry, [row], or a destination
     * slice is invalid; the default implementation validates before allocating or copying.
     */
    public fun copyTextLine(
        row: Int,
        codeWords: IntArray,
        codeOffset: Int = 0,
        flags: IntArray,
        flagOffset: Int = 0,
        clusterDataSink: TerminalRenderClusterDataSink? = null,
    ) {
        requireValidGeometry()
        require(row in 0 until rows) { "row must be within frame rows, was $row" }
        require(codeOffset >= 0 && codeOffset <= codeWords.size && columns <= codeWords.size - codeOffset) {
            "codeWords slice must contain columns entries"
        }
        require(flagOffset >= 0 && flagOffset <= flags.size && columns <= flags.size - flagOffset) {
            "flags slice must contain columns entries"
        }
        copyLine(
            row = row,
            codeWords = codeWords,
            codeOffset = codeOffset,
            attrWords = LongArray(columns),
            flags = flags,
            flagOffset = flagOffset,
            clusterDataSink = clusterDataSink,
        )
    }

    /**
     * Copies the current cursor overlay state into [sink].
     *
     * The default implementation adapts [cursor] for simple frame
     * implementations. Allocation-sensitive implementations should override
     * this method and send primitive cursor fields directly.
     *
     * @param sink primitive cursor receiver.
     */
    public fun copyCursor(sink: TerminalRenderCursorSink) {
        val cursor = cursor
        sink.onCursor(
            column = cursor.column,
            row = cursor.row,
            visible = cursor.visible,
            blinking = cursor.blinking,
            shape = cursor.shape,
            generation = cursor.generation,
        )
    }
}
