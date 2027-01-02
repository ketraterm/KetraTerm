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
package io.github.ketraterm.ui.swing

import io.github.ketraterm.render.api.TerminalRenderAttrs
import io.github.ketraterm.render.api.TerminalRenderCellFlags
import io.github.ketraterm.render.api.TerminalRenderColorKind
import io.github.ketraterm.render.api.TerminalRenderExtraAttrs
import io.github.ketraterm.render.api.TerminalRenderUnderline
import io.github.ketraterm.render.cache.TerminalRenderCache
import io.github.ketraterm.ui.swing.api.SwingHyperlinkPresentation
import io.github.ketraterm.ui.swing.api.SwingHyperlinkStyle
import io.github.ketraterm.ui.swing.api.TerminalHyperlinkHover
import io.github.ketraterm.ui.swing.render.hyperlinkIdForCell
import io.github.ketraterm.ui.swing.render.styleFor
import javax.swing.Timer

/** Monotonic millisecond clock used by the viewport resize scheduler. */
internal fun interface ViewportResizeClock {
    fun nowMillis(): Long
}

internal fun interface ViewportResizeScheduledHandle {
    fun cancel()
}

internal fun interface ViewportResizeScheduler {
    fun schedule(
        delayMillis: Long,
        action: Runnable,
    ): ViewportResizeScheduledHandle
}

internal object SystemViewportResizeClock : ViewportResizeClock {
    override fun nowMillis(): Long = System.nanoTime() / 1_000_000L
}

internal object SwingViewportResizeScheduler : ViewportResizeScheduler {
    override fun schedule(
        delayMillis: Long,
        action: Runnable,
    ): ViewportResizeScheduledHandle {
        val timer = Timer(delayMillis.coerceIn(1L, Int.MAX_VALUE.toLong()).toInt()) { action.run() }
        timer.isRepeats = false
        timer.start()
        return ViewportResizeScheduledHandle { timer.stop() }
    }
}

internal enum class ViewportResizeRequestKind { AUTOMATIC, INITIAL, EXPLICIT }

internal enum class ViewportResizeDeadlineKind { AUTOMATIC, RETRY }

/**
 * Target of one logical viewport resize request. Binding identity, settings
 * generation and grid/pixel geometry all participate so a stale completion or
 * an older settings generation never satisfies a newer target.
 */
internal data class ViewportResizeTarget(
    val binding: Any,
    val settingsRevision: Long,
    val columns: Int,
    val rows: Int,
    val pixelWidth: Int,
    val pixelHeight: Int,
)

internal class ViewportResizeToken(
    val sequence: Long,
    val kind: ViewportResizeRequestKind,
    val binding: Any,
    val settingsRevision: Long,
    initialTarget: ViewportResizeTarget,
    val onComplete: (Throwable?) -> Unit,
) {
    internal val automatic: Boolean get() = kind == ViewportResizeRequestKind.AUTOMATIC

    internal var settled: Boolean = false

    /** Identity of the attempt that currently owns final completion for this token. */
    internal var attemptChainOwner: Any? = null

    /** Target of the latest attempt in this token's chain (an anchor retry may refresh it). */
    internal var latestTarget: ViewportResizeTarget = initialTarget

    /** True only after a non-transferred install actually executed and succeeded. */
    internal var installSucceeded: Boolean = false
}

internal class ViewportResizeCoalescer(
    private val clock: ViewportResizeClock = SystemViewportResizeClock,
    private val scheduler: ViewportResizeScheduler = SwingViewportResizeScheduler,
    internal val quietMillis: Long = DEFAULT_QUIET_MILLIS,
    internal val maxMillis: Long = DEFAULT_MAX_MILLIS,
    internal val retryMillis: Long = DEFAULT_RETRY_MILLIS,
    private val onDeadline: (ViewportResizeDeadlineKind, ViewportResizeTarget?, Long) -> Unit = { _, _, _ -> },
) {
    internal data class PendingObservation(
        val target: ViewportResizeTarget,
        val firstChangeAt: Long,
        val lastChangeAt: Long,
        val dueDispatched: Boolean,
    ) {
        fun dueAt(
            quietMillis: Long,
            maxMillis: Long,
        ): Long = minOf(lastChangeAt + quietMillis, firstChangeAt + maxMillis)
    }

    private class Pending(
        var target: ViewportResizeTarget,
        val firstChangeAt: Long,
        var lastChangeAt: Long,
    ) {
        var dueDispatched: Boolean = false
    }

    private var binding: Any? = null
    private var active: Boolean = false
    private var disposed: Boolean = false
    private var generation: Long = 0L

    private var tokenSequence: Long = 0L
    private var desired: ViewportResizeTarget? = null
    private var pending: Pending? = null
    private val outstanding = ArrayList<ViewportResizeToken>()
    private var lastInstalled: ViewportResizeTarget? = null
    private var lastInstalledTokenSequence: Long = 0L
    private var retryTarget: ViewportResizeTarget? = null
    private var retryDueAt: Long? = null
    private var retryAllowedUsed: ViewportResizeTarget? = null

    private var handle: ViewportResizeScheduledHandle? = null
    private var scheduledAt: Long? = null
    private var scheduledGeneration: Long = 0L

    internal val isDisposed: Boolean get() = disposed
    internal val isActive: Boolean get() = active
    internal val currentBinding: Any? get() = binding
    internal val outstandingCount: Int get() = outstanding.size
    internal val pendingObservation: PendingObservation?
        get() =
            pending?.let {
                PendingObservation(it.target, it.firstChangeAt, it.lastChangeAt, it.dueDispatched)
            }
    internal val retryScheduledAt: Long? get() = retryDueAt
    internal val retryScheduledTarget: ViewportResizeTarget? get() = retryTarget

    internal fun desiredTarget(): ViewportResizeTarget? = desired
    internal fun lastInstalledTarget(): ViewportResizeTarget? = lastInstalled

    internal fun bind(newBinding: Any) {
        generation++
        cancelTimer()
        binding = newBinding
        active = true
        disposed = false
        desired = null
        pending = null
        retryTarget = null
        retryDueAt = null
        retryAllowedUsed = null
        lastInstalled = null
        lastInstalledTokenSequence = tokenSequence
    }

    internal fun unbind() {
        generation++
        cancelTimer()
        binding = null
        active = false
        desired = null
        pending = null
        retryTarget = null
        retryDueAt = null
        retryAllowedUsed = null
        lastInstalled = null
        lastInstalledTokenSequence = tokenSequence
    }

    /** Removes timers/state while detached, keeping the binding identity until reattach. */
    internal fun detach() {
        if (disposed) return
        generation++
        cancelTimer()
        active = false
        desired = null
        pending = null
        retryTarget = null
        retryDueAt = null
        retryAllowedUsed = null
        lastInstalled = null
        lastInstalledTokenSequence = tokenSequence
    }

    internal fun attach(
        nextBinding: Any,
        target: ViewportResizeTarget?,
        acknowledgeActualGrid: Boolean,
    ) {
        if (binding !== nextBinding) {
            bind(nextBinding)
        } else {
            generation++
            cancelTimer()
            active = true
            pending = null
            retryTarget = null
            retryDueAt = null
            retryAllowedUsed = null
            lastInstalled = null
            lastInstalledTokenSequence = tokenSequence
        }
        desired = target
        if (acknowledgeActualGrid && target != null && target.binding === binding) {
            acknowledgeInstalled(target)
        }
    }

    internal fun dispose() {
        disposed = true
        active = false
        binding = null
        generation++
        cancelTimer()
        desired = null
        pending = null
        retryTarget = null
        retryDueAt = null
        retryAllowedUsed = null
        lastInstalled = null
        lastInstalledTokenSequence = tokenSequence
    }

    /**
     * Normal component geometry observation. Coalesces updates to the latest
     * target and never refreshes a quiet deadline for an identical target.
     */
    internal fun observeAutomatic(target: ViewportResizeTarget?) {
        if (disposed) return
        if (!active || target == null || target.binding !== binding) {
            if (target == null) clearUnavailable()
            return
        }
        if (desired != target) retryAllowedUsed = null
        desired = target
        val now = clock.nowMillis()
        val existing = pending
        if (existing == null || existing.dueDispatched) {
            pending = Pending(target, now, now)
        } else if (existing.target != target) {
            existing.target = target
            existing.lastChangeAt = now
            existing.dueDispatched = false
        }
        scheduleTimer()
    }

    /** During initial binding there is no quiet window; only the latest target is retained. */
    internal fun observeInitial(target: ViewportResizeTarget?) {
        if (disposed) return
        if (!active || target == null) {
            clearUnavailable()
            return
        }
        if (target.binding !== binding) return
        if (desired != target) retryAllowedUsed = null
        desired = target
        if (retryTarget != null && retryTarget != target) {
            retryTarget = null
            retryDueAt = null
        }
        scheduleTimer()
    }

    internal fun setDesired(target: ViewportResizeTarget?) {
        if (disposed || !active) return
        if (target != null && target.binding !== binding) return
        if (desired != target) retryAllowedUsed = null
        desired = target
    }

    internal fun clearUnavailable() {
        pending = null
        desired = null
        retryTarget = null
        retryDueAt = null
        scheduleTimer()
    }

    internal fun cancelPending() {
        pending = null
        scheduleTimer()
    }

    internal fun consumePending(): ViewportResizeTarget? {
        val target = pending?.target
        pending = null
        scheduleTimer()
        return target
    }

    /** Marks a pending deadline as dispatched without discarding the retained latest target. */
    internal fun markPendingDeadlineDispatched() {
        pending?.dueDispatched = true
        scheduleTimer()
    }

    internal fun pendingUpdateTarget(
        target: ViewportResizeTarget,
        now: Long,
    ) {
        val existing = pending
        if (existing == null || existing.dueDispatched) {
            pending = Pending(target, now, now)
        } else if (existing.target != target) {
            existing.target = target
            existing.lastChangeAt = now
            existing.dueDispatched = false
        }
    }

    internal fun beginExplicit(target: ViewportResizeTarget?) {
        if (disposed) return
        pending = null
        retryTarget = null
        retryDueAt = null
        retryAllowedUsed = null
        if (active && target != null && target.binding === binding) desired = target
        scheduleTimer()
    }

    internal fun clearForExplicitUnavailable() {
        pending = null
        desired = null
        retryTarget = null
        retryDueAt = null
        retryAllowedUsed = null
        scheduleTimer()
    }

    internal fun scheduleRetry(
        target: ViewportResizeTarget,
        delayMillis: Long = retryMillis,
    ): Boolean {
        if (disposed || !active || target.binding !== binding) return false
        retryTarget = target
        retryDueAt = clock.nowMillis() + delayMillis.coerceAtLeast(0L)
        scheduleTimer()
        return true
    }

    internal fun cancelRetry() {
        retryTarget = null
        retryDueAt = null
        scheduleTimer()
    }

    internal fun allowAutomaticRetry(target: ViewportResizeTarget): Boolean {
        if (retryAllowedUsed == target) return false
        retryAllowedUsed = target
        return true
    }

    internal fun retryAlreadyUsed(target: ViewportResizeTarget): Boolean = retryAllowedUsed == target

    internal fun resetRetryAllowance() {
        retryAllowedUsed = null
    }

    internal fun createToken(
        kind: ViewportResizeRequestKind,
        binding: Any,
        settingsRevision: Long,
        target: ViewportResizeTarget,
        onComplete: (Throwable?) -> Unit,
    ): ViewportResizeToken {
        val sequence = ++tokenSequence
        return ViewportResizeToken(sequence, kind, binding, settingsRevision, target, onComplete)
    }

    internal fun registerAccepted(token: ViewportResizeToken) {
        if (outstanding.none { it === token }) outstanding.add(token)
    }

    internal fun settleToken(token: ViewportResizeToken) {
        token.settled = true
        token.attemptChainOwner = null
        outstanding.removeAll { it === token }
    }

    internal fun outstandingTokens(): List<ViewportResizeToken> = outstanding.toList()

    internal fun hasOutstandingForCurrentBinding(): Boolean =
        outstanding.any { !it.settled && binding != null && it.binding === binding }

    internal fun hasAutomaticOutstandingForCurrentBinding(): Boolean =
        outstanding.any { !it.settled && it.automatic && binding != null && it.binding === binding }

    internal fun hasInitialOutstandingForCurrentBinding(): Boolean =
        outstanding.any {
            !it.settled && it.kind == ViewportResizeRequestKind.INITIAL && binding != null && it.binding === binding
        }

    internal fun lastOutstandingForCurrentBinding(): ViewportResizeToken? =
        outstanding.lastOrNull { !it.settled && binding != null && it.binding === binding }

    internal fun acknowledgeInstalled(target: ViewportResizeTarget) {
        if (disposed || !active) return
        if (binding == null || target.binding !== binding) return
        lastInstalled = target
        lastInstalledTokenSequence = tokenSequence
    }

    internal fun advanceLastInstalled(
        token: ViewportResizeToken,
        installedTarget: ViewportResizeTarget,
        currentBindingIdentity: Any?,
        bindingActive: Boolean,
        currentSettingsRevision: Long,
    ) {
        if (disposed || !active || binding == null) return
        if (!bindingActive || currentBindingIdentity !== binding) return
        if (token.binding !== binding || installedTarget.binding !== binding) return
        if (token.settingsRevision != currentSettingsRevision) return
        if (installedTarget.settingsRevision != currentSettingsRevision) return
        if (token.sequence <= lastInstalledTokenSequence) return
        lastInstalled = installedTarget
        lastInstalledTokenSequence = token.sequence
    }

    private fun automaticDueAt(pending: Pending): Long? {
        if (pending.dueDispatched) return null
        return minOf(pending.lastChangeAt + quietMillis, pending.firstChangeAt + maxMillis)
    }

    private fun cancelTimer() {
        handle?.cancel()
        handle = null
        scheduledAt = null
        scheduledGeneration = 0L
    }

    private fun scheduleTimer() {
        if (!active || disposed) {
            cancelTimer()
            return
        }
        val autoAt = pending?.let(::automaticDueAt)
        val retryAt = retryDueAt
        val next = listOfNotNull(autoAt, retryAt).minOrNull()
        if (next == null) {
            cancelTimer()
            return
        }
        if (handle != null && scheduledAt == next && scheduledGeneration == generation) return
        cancelTimer()
        val now = clock.nowMillis()
        val delay = (next - now).coerceAtLeast(0L)
        scheduledAt = next
        scheduledGeneration = generation
        val expected = generation
        handle = scheduler.schedule(delay, Runnable { fireTimer(expected) })
    }

    private fun fireTimer(expectedGeneration: Long) {
        if (expectedGeneration != generation || !active || disposed) return
        handle = null
        scheduledAt = null
        scheduledGeneration = 0L
        val pendingNow = pending
        if (pendingNow != null) {
            val dueAt = automaticDueAt(pendingNow)
            val due = pendingNow.dueDispatched || (dueAt != null && clock.nowMillis() >= dueAt)
            if (due) {
                pendingNow.dueDispatched = true
                onDeadline(ViewportResizeDeadlineKind.AUTOMATIC, pendingNow.target, generation)
            }
        }
        if (disposed || !active || expectedGeneration != generation) return
        val retryDue = retryDueAt
        if (retryDue != null && clock.nowMillis() >= retryDue) {
            val target = retryTarget
            retryTarget = null
            retryDueAt = null
            onDeadline(ViewportResizeDeadlineKind.RETRY, target, generation)
        }
        if (!disposed && active && expectedGeneration == generation) scheduleTimer()
    }

    private companion object {
        const val DEFAULT_QUIET_MILLIS = 180L
        const val DEFAULT_MAX_MILLIS = 500L
        const val DEFAULT_RETRY_MILLIS = 500L
    }
}

/**
 * Effective hyperlink presentation inputs matching the normal terminal painter.
 *
 * [defaultPresentation] and [osc8Presentation] come from the current settings;
 * [presentations] and [hyperlinkIds] come from the hyperlink overlay for the frame;
 * [hover] and [followedHyperlinkId] carry the transient style selector. When
 * [hyperlinkIds] is null the cache's own IDs are used.
 */
internal data class RetainableHyperlinkPresentationContext(
    val defaultPresentation: SwingHyperlinkPresentation = SwingHyperlinkPresentation.DEFAULT,
    val osc8Presentation: SwingHyperlinkPresentation = SwingHyperlinkPresentation.DEFAULT,
    val presentations: Array<SwingHyperlinkPresentation?>? = null,
    val hyperlinkIds: IntArray? = null,
    val followedHyperlinkId: Int = 0,
    val hover: TerminalHyperlinkHover? = null,
)

private const val ALPHA_MASK = 0xFF000000.toInt()
private const val RGB_MASK = 0x00FFFFFF

/**
 * Whether drawing a hyperlink background/underline in [color] changes any pixel
 * over [background]. Opaque and partial-alpha colors are composited with SrcOver:
 * zero alpha leaves pixels untouched, and a color matching the cell background
 * (for any alpha) also leaves it unchanged.
 */
private fun isVisibleHyperlinkDecorationColor(
    color: Int,
    background: Int,
): Boolean {
    if ((color and ALPHA_MASK) == 0) return false
    return (color and RGB_MASK) != (background and RGB_MASK)
}

private fun resolveHyperlinkStyle(
    cache: TerminalRenderCache,
    index: Int,
    row: Int,
    column: Int,
    flags: Int,
    context: RetainableHyperlinkPresentationContext,
): SwingHyperlinkStyle? {
    val rawId =
        context.hyperlinkIds?.getOrNull(index)
            ?: cache.hyperlinkIds.getOrNull(index)
            ?: 0
    val hyperlinkId = hyperlinkIdForCell(rawId, flags)
    if (hyperlinkId == 0) return null
    val hovered = context.hover?.isHovered(hyperlinkId, row, column) == true
    val activationHover = context.hover?.activation == true
    val followed = hyperlinkId == context.followedHyperlinkId
    val presentation =
        if (hyperlinkId > 0) {
            context.osc8Presentation
        } else {
            context.presentations?.getOrNull(index)
        }
    return when {
        hyperlinkId > 0 -> presentation?.styleFor(hovered, activationHover, followed)
        // Match TerminalTextRunStyle: detected links fall back to the default presentation
        // without a followed style, while OSC 8 links always use the resolved presentation.
        else ->
            presentation?.styleFor(hovered, activationHover, followed)
                ?: context.defaultPresentation.styleFor(hovered, activationHover, false)
    }
}

/**
 * Visible grid content rule shared by frame installation and stale-frame paint.
 * Uses terminal grid geometry, never render-only overscan rows.
 */
internal fun TerminalRenderCache.hasRetainableVisibleContent(
    hyperlinkContext: RetainableHyperlinkPresentationContext = RetainableHyperlinkPresentationContext(),
): Boolean {
    if (!hasFrame) return false
    if (columns <= 0 || rows <= 0) return false
    val gridColumns = if (terminalColumns > 0) minOf(terminalColumns, columns) else columns
    val gridRows = if (terminalRows > 0) minOf(terminalRows, rows) else rows
    if (gridColumns <= 0 || gridRows <= 0) return false
    val flagCount = flags.size
    val attrCount = attrWords.size
    val extraAttrCount = extraAttrWords.size
    val codeCount = codeWords.size
    val clusterRefCount = clusterRefs.size
    val clusterCodePointCount = clusterCodepoints.size
    for (row in 0 until gridRows) {
        val offset = rowOffset(row)
        val end = offset + gridColumns
        if (offset < 0 || end > flagCount || end > attrCount) continue
        var index = offset
        var column = 0
        while (index < end) {
            if (cellHasRetainableVisibleContent(
                    index = index,
                    row = row,
                    column = column,
                    attr = attrWords[index],
                    cellBackground = palette.background(attrWords[index]),
                    flag = flags[index],
                    extraAttrCount = extraAttrCount,
                    codeCount = codeCount,
                    clusterRefCount = clusterRefCount,
                    clusterCodePointCount = clusterCodePointCount,
                    hyperlinkContext = hyperlinkContext,
                )
            ) {
                return true
            }
            index++
            column++
        }
    }
    return hasVisibleImageContent(gridColumns, gridRows)
}

/**
 * Counts visible content cells using the same visual definition as
 * [hasRetainableVisibleContent]. Scans stop as soon as [stopAfter] is exceeded,
 * returning at most `stopAfter + 1`, so normal content frames stay cheap.
 */
internal fun TerminalRenderCache.visibleContentCellCount(
    hyperlinkContext: RetainableHyperlinkPresentationContext,
    stopAfter: Int,
): Int {
    if (!hasFrame) return 0
    if (columns <= 0 || rows <= 0) return 0
    val gridColumns = if (terminalColumns > 0) minOf(terminalColumns, columns) else columns
    val gridRows = if (terminalRows > 0) minOf(terminalRows, rows) else rows
    if (gridColumns <= 0 || gridRows <= 0) return 0
    val limit = stopAfter.coerceAtLeast(0)
    val flagCount = flags.size
    val attrCount = attrWords.size
    val extraAttrCount = extraAttrWords.size
    val codeCount = codeWords.size
    val clusterRefCount = clusterRefs.size
    val clusterCodePointCount = clusterCodepoints.size
    var count = 0
    for (row in 0 until gridRows) {
        val offset = rowOffset(row)
        val end = offset + gridColumns
        if (offset < 0 || end > flagCount || end > attrCount) continue
        var index = offset
        var column = 0
        while (index < end) {
            if (cellHasRetainableVisibleContent(
                    index = index,
                    row = row,
                    column = column,
                    attr = attrWords[index],
                    cellBackground = palette.background(attrWords[index]),
                    flag = flags[index],
                    extraAttrCount = extraAttrCount,
                    codeCount = codeCount,
                    clusterRefCount = clusterRefCount,
                    clusterCodePointCount = clusterCodePointCount,
                    hyperlinkContext = hyperlinkContext,
                )
            ) {
                count++
                if (count > limit) return count
            }
            index++
            column++
        }
    }
    return count
}

/** Whether any image placement covers the visible terminal grid. */
internal fun TerminalRenderCache.hasVisibleImageContent(): Boolean {
    if (!hasFrame || columns <= 0 || rows <= 0) return false
    val gridColumns = if (terminalColumns > 0) minOf(terminalColumns, columns) else columns
    val gridRows = if (terminalRows > 0) minOf(terminalRows, rows) else rows
    if (gridColumns <= 0 || gridRows <= 0) return false
    return hasVisibleImageContent(gridColumns, gridRows)
}

internal fun TerminalRenderCache.hasVisibleImageContent(
    gridColumns: Int,
    gridRows: Int,
): Boolean {
    val placementCount = images.size
    for (index in 0 until placementCount) {
        val width = images.width(index)
        val height = images.height(index)
        if (width <= 0.0 || height <= 0.0) continue
        val column = images.column(index)
        val row = images.row(index)
        val left = maxOf(column, 0.0)
        val right = minOf(column + width, gridColumns.toDouble())
        if (right <= left) continue
        val top = maxOf(row, images.clipTop(index), 0.0)
        val bottom = minOf(row + height, images.clipBottom(index), gridRows.toDouble())
        if (bottom > top) return true
    }
    return false
}

/**
 * Per-frame sparse-cell threshold for an alt resize transition.
 * Allows up to 1% of the grid area, bounded by half the columns with a floor
 * of 8 cells, and never drops below one cell on very small grids.
 */
internal fun TerminalRenderCache.altResizeSparseCellLimit(): Int {
    if (!hasFrame || columns <= 0 || rows <= 0) return 0
    val gridColumns = if (terminalColumns > 0) minOf(terminalColumns, columns) else columns
    val gridRows = if (terminalRows > 0) minOf(terminalRows, rows) else rows
    if (gridColumns <= 0 || gridRows <= 0) return 0
    val byArea = gridColumns.toLong() * gridRows.toLong() / 100L
    val byHalfWidth = maxOf(8L, gridColumns.toLong() / 2L)
    return maxOf(1L, minOf(byArea, byHalfWidth)).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
}

private fun TerminalRenderCache.cellHasRetainableVisibleContent(
    index: Int,
    row: Int,
    column: Int,
    attr: Long,
    cellBackground: Int,
    flag: Int,
    extraAttrCount: Int,
    codeCount: Int,
    clusterRefCount: Int,
    clusterCodePointCount: Int,
    hyperlinkContext: RetainableHyperlinkPresentationContext,
): Boolean {
    // The background painter fills every column from cell attributes,
    // regardless of whether a glyph is drawable for that cell.
    if (TerminalRenderAttrs.backgroundKind(attr) != TerminalRenderColorKind.DEFAULT ||
        TerminalRenderAttrs.isInverse(attr)
    ) {
        return true
    }
    if (TerminalRenderAttrs.isInvisible(attr)) {
        // Painters suppress glyphs, text decorations and hyperlink text/background
        // for invisible cells; only their cell background (checked above) remains.
        return false
    }
    val hyperlinkStyle = resolveHyperlinkStyle(this, index, row, column, flag, hyperlinkContext)
    val hyperlinkBackground = hyperlinkStyle?.backgroundArgb
    if (hyperlinkBackground != null &&
        isVisibleHyperlinkDecorationColor(hyperlinkBackground, cellBackground)
    ) {
        // Hyperlink backgrounds paint for every cell with a link ID, including
        // non-drawable cells, when not text-hidden.
        return true
    }
    val drawableText =
        flag and TerminalRenderCellFlags.CODEPOINT != 0 ||
            flag and TerminalRenderCellFlags.CLUSTER != 0
    if (!drawableText) return false
    val extraAttr = if (index < extraAttrCount) extraAttrWords[index] else TerminalRenderExtraAttrs.DEFAULT
    if (TerminalRenderAttrs.underlineStyle(attr) != TerminalRenderUnderline.NONE ||
        TerminalRenderAttrs.isStrikethrough(attr) ||
        TerminalRenderExtraAttrs.isOverline(extraAttr)
    ) {
        // Visible text-run decorations paint even on an otherwise blank glyph cell.
        return true
    }
    val blankGlyph =
        if (flag and TerminalRenderCellFlags.CODEPOINT != 0) {
            val codePoint = if (index < codeCount) codeWords[index] else 0
            isBlankTerminalGlyphCodePoint(codePoint)
        } else {
            val ref = if (index < clusterRefCount) clusterRefs[index] else 0L
            if (ref == 0L) {
                // Unknown cluster data cannot prove the cluster is blank.
                false
            } else {
                val clusterOffset = clusterOffset(ref)
                val clusterLength = clusterLength(ref)
                if (clusterLength <= 0 ||
                    clusterOffset < 0 ||
                    clusterOffset > clusterCodePointCount - clusterLength
                ) {
                    false
                } else {
                    var blank = true
                    var cpIndex = clusterOffset
                    val cpEnd = clusterOffset + clusterLength
                    while (cpIndex < cpEnd) {
                        if (!isBlankTerminalGlyphCodePoint(clusterCodepoints[cpIndex])) {
                            blank = false
                            break
                        }
                        cpIndex++
                    }
                    blank
                }
            }
        }
    if (!blankGlyph) return true
    // A visible hyperlink underline paints on blank glyph cells too, but only
    // when the cell has no terminal underline style (handled above) and the
    // resolved style/thickness/color produce pixels over the cell background.
    if (hyperlinkStyle != null) {
        val underlineStyle = hyperlinkStyle.underlineStyle ?: TerminalRenderUnderline.NONE
        if (underlineStyle != TerminalRenderUnderline.NONE && hyperlinkStyle.underlineThickness > 0) {
            val underlineColor =
                hyperlinkStyle.underlineArgb
                    ?: hyperlinkStyle.foregroundArgb
                    ?: palette.foreground(attr)
            if (isVisibleHyperlinkDecorationColor(underlineColor, cellBackground)) {
                return true
            }
        }
    }
    return false
}

/**
 * Whether painting [codePoint] alone produces no ink, independent of cell attributes.
 * Matches the blank glyph space family used by cell dispatch: ASCII spaces, the
 * Unicode whitespace/space-separator set (including wide/ideographic spaces),
 * format controls with no glyph ink, plus the non-scalar zero placeholder.
 */
internal fun isBlankTerminalGlyphCodePoint(codePoint: Int): Boolean =
    codePoint == 0 ||
        Character.isWhitespace(codePoint) ||
        Character.isSpaceChar(codePoint) ||
        Character.getType(codePoint) == Character.FORMAT.toInt()
