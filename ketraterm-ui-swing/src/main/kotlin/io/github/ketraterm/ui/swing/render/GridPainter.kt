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
package io.github.ketraterm.ui.swing.render

import io.github.ketraterm.render.api.TerminalColorPalette
import io.github.ketraterm.render.api.TerminalRenderBufferKind
import io.github.ketraterm.render.api.TerminalRenderGlyphs
import io.github.ketraterm.render.cache.TerminalRenderCache
import io.github.ketraterm.ui.swing.api.CellSelection
import io.github.ketraterm.ui.swing.api.SwingHyperlinkPresentation
import io.github.ketraterm.ui.swing.api.TerminalFontResolver
import io.github.ketraterm.ui.swing.api.TerminalHyperlinkHover
import io.github.ketraterm.ui.swing.render.cache.AwtColorCache
import io.github.ketraterm.ui.swing.render.painter.*
import io.github.ketraterm.ui.swing.search.TerminalSearchViewportHighlights
import io.github.ketraterm.ui.swing.settings.SwingMetrics
import io.github.ketraterm.ui.swing.settings.SwingSettings
import io.github.ketraterm.ui.swing.settings.SwingTerminalChrome
import java.awt.Color
import java.awt.Font
import java.awt.Graphics2D
import java.awt.Rectangle
import java.awt.RenderingHints
import java.awt.geom.Rectangle2D
import kotlin.math.ceil
import kotlin.math.floor

/**
 * Java2D renderer facade for cached primitive terminal frames.
 *
 * The facade owns renderer-local caches and delegates row backgrounds, text,
 * decorations, and cursor presentation to smaller collaborators. Callers keep a
 * single component-owned painter instance so those caches are reused across
 * paint calls.
 */
internal class GridPainter(
    fontResolver: TerminalFontResolver? = null,
    private val cellGeometry: TerminalBidiLayout = TerminalBidiLayout(),
    private val chrome: SwingTerminalChrome = SwingTerminalChrome(),
) {
    private val colorCache = AwtColorCache()
    private val backgroundPainter = TerminalBackgroundPainter(colorCache)
    private val selectionPainter = TerminalSelectionPainter(colorCache)
    private val searchPainter = TerminalSearchPainter(colorCache)
    private val shellIntegrationDecorationPainter = TerminalShellIntegrationDecorationPainter(colorCache)
    private val decorationPainter = TerminalDecorationPainter(colorCache)
    private val textPainter = TerminalTextPainter(colorCache, decorationPainter, fontResolver = fontResolver, cellGeometry = cellGeometry)
    private val cursorPainter = TerminalCursorPainter(colorCache, textPainter)
    private val clipScratch = Rectangle()
    private val graphicsPainter = GraphicsPainter()
    private val pixels = TerminalDeviceGeometry()
    private val inlineCellGeometry = TerminalBidiLayout()

    fun prepareFrame(cache: TerminalRenderCache) {
        graphicsPainter.prepare(cache.images)
        textPainter.prepareColumns(cache.columns)
    }

    fun clearImages() = graphicsPainter.clear()

    fun updateRegisteredGlyphs(glyphs: TerminalRenderGlyphs): Boolean = textPainter.updateRegisteredGlyphs(glyphs)

    /**
     * Clears [width] x [height] with a solid dark background.
     */
    fun clear(
        g: Graphics2D,
        @Suppress("UNUSED_PARAMETER") palette: TerminalColorPalette,
        width: Int,
        height: Int,
    ) {
        g.color = Color(16, 16, 16)
        g.fillRect(0, 0, width, height)
    }

    /**
     * Paints [cache] into the supplied graphics context.
     */
    fun paint(
        g: Graphics2D,
        cache: TerminalRenderCache,
        settings: SwingSettings,
        metrics: SwingMetrics,
        width: Int,
        height: Int,
        cursorBlinkVisible: Boolean,
        textBlinkVisible: Boolean = true,
        terminalFocused: Boolean = true,
        visualGeometry: TerminalVisualViewportGeometry? = null,
        selection: CellSelection? = null,
        searchHighlights: TerminalSearchViewportHighlights? = null,
        shellIntegrationDecorations: TerminalShellIntegrationViewportDecorations? = null,
        hoveredPromptMarkerRow: Int = -1,
        hyperlinkIds: IntArray = cache.hyperlinkIds,
        hyperlinkHover: TerminalHyperlinkHover? = null,
        hyperlinkPresentations: Array<SwingHyperlinkPresentation?>? = null,
        followedHyperlinkId: Int = 0,
        inlineSuggestion: TerminalRenderCache? = null,
        inlineForeground: Int? = null,
    ) {
        val palette = cache.palette
        val selectionStyle = if (terminalFocused) settings.selectionStyle else settings.inactiveSelectionStyle ?: settings.selectionStyle
        val selectionBackground =
            if (selection != null && !settings.selectionStyleConfigured && (terminalFocused || settings.inactiveSelectionStyle == null)) {
                SelectionColors.defaultBackground(palette)
            } else {
                selectionStyle.background
            }
        chrome.updateLayout(settings, metrics, width, height, cache.columns, cache.rows)
        textPainter.updateSettings(settings)
        g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, settings.textAntialiasing)
        g.setRenderingHint(RenderingHints.KEY_TEXT_LCD_CONTRAST, TEXT_LCD_CONTRAST)
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_OFF)
        g.setRenderingHint(RenderingHints.KEY_STROKE_CONTROL, RenderingHints.VALUE_STROKE_NORMALIZE)
        g.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY)
        g.setRenderingHint(RenderingHints.KEY_COLOR_RENDERING, RenderingHints.VALUE_COLOR_RENDER_QUALITY)
        g.setRenderingHint(RenderingHints.KEY_FRACTIONALMETRICS, settings.fractionalMetrics)
        g.font = textPainter.font(Font.PLAIN)
        val fontRenderContext = g.fontRenderContext

        // Java2D can leave the supplied rectangle unchanged when there is no user clip.
        clipScratch.setBounds(0, 0, -1, -1)
        val clip = g.getClipBounds(clipScratch)?.takeIf { it.width >= 0 && it.height >= 0 }
        val paddingLeft = chrome.left(settings, cache.activeBuffer)
        val paddingTop = chrome.top(settings, cache.activeBuffer)
        val paddingBottom = chrome.bottom(settings, cache.activeBuffer)
        val gridPaintHeight = height - paddingTop - paddingBottom
        val contentWidth = width - paddingLeft - chrome.right(settings, cache.activeBuffer)
        if (gridPaintHeight <= 0) {
            backgroundPainter.clear(g, palette, width, height)
            return
        }

        val promptGutterWidth = chrome.promptDecorationGutterWidth(settings, cache.activeBuffer)
        val geometry = visualGeometry?.takeIf { it.rowCount == cache.rows }
        val shellDecorations =
            if (cache.activeBuffer == TerminalRenderBufferKind.ALTERNATE) {
                null
            } else {
                shellIntegrationDecorations
            }
        val contentOriginY = geometry?.contentOriginY ?: 0.0
        val firstRow = firstPaintRow(clip, metrics, contentOriginY, paddingTop, geometry)
        val rows = lastPaintRowExclusive(clip, cache, metrics, height, contentOriginY, paddingTop, paddingBottom, geometry)
        val originalClip = g.clip
        pixels.update(g)
        // Java2D's transformed user clip can include a fringe pixel that Swing's
        // device damage copy excludes. Constrain rectangular damage before clears
        // and overlays so every layer owns the same half-open pixel range.
        if (originalClip is Rectangle2D) {
            pixels.alignClip(g, originalClip)
        }
        backgroundPainter.clear(g, palette, width, height)
        pixels.clipRect(g, 0, paddingTop, width, gridPaintHeight)
        g.translate(paddingLeft.toDouble(), paddingTop.toDouble() + contentOriginY)
        try {
            if (cache.images.size != 0) {
                graphicsPainter.paint(g, cache.images, metrics, geometry, 0, cache.columns, cache.rows)
                for (backgroundRow in firstRow until rows) {
                    val shift =
                        (
                            geometry?.rowTop(backgroundRow)
                                ?: (backgroundRow * metrics.cellHeight)
                        ) - backgroundRow * metrics.cellHeight
                    if (shift != 0) g.translate(0, shift)
                    try {
                        backgroundPainter.paintRow(
                            g,
                            cache,
                            palette,
                            metrics,
                            backgroundRow,
                            cellGeometry.row(cache, backgroundRow),
                            skipDefault = true,
                        )
                    } finally {
                        if (shift != 0) g.translate(0, -shift)
                    }
                }
                graphicsPainter.paint(g, cache.images, metrics, geometry, 1, cache.columns, cache.rows)
            }
            var row = firstRow
            while (row < rows) {
                val rowOffset = (geometry?.rowTop(row) ?: (row * metrics.cellHeight)) - row * metrics.cellHeight
                if (rowOffset != 0) g.translate(0, rowOffset)
                try {
                    if (geometry?.hasDividerBefore(row) == true) {
                        shellIntegrationDecorationPainter.paintDivider(
                            g,
                            settings,
                            metrics,
                            row,
                            contentWidth + paddingLeft,
                            row == hoveredPromptMarkerRow,
                            palette,
                            interactive = shellDecorations?.isPromptMarkerInteractiveAt(row) == true,
                            left = -paddingLeft,
                        )
                    }
                    val bidi = cellGeometry.row(cache, row)
                    if (cache.images.size == 0) backgroundPainter.paintRow(g, cache, palette, metrics, row, bidi)
                    if (hyperlinkPresentations != null || settings.osc8HyperlinkPresentation != null) {
                        paintHyperlinkBackgrounds(
                            g,
                            cache,
                            metrics,
                            row,
                            hyperlinkIds,
                            hyperlinkPresentations,
                            settings.resolvedOsc8HyperlinkPresentation,
                            followedHyperlinkId,
                            hyperlinkHover,
                            textBlinkVisible,
                        )
                    }
                    shellIntegrationDecorationPainter.paint(
                        g = g,
                        settings = settings,
                        metrics = metrics,
                        decorations = shellDecorations,
                        gutterWidth = promptGutterWidth,
                        row = row,
                        hovered = row == hoveredPromptMarkerRow,
                        palette = palette,
                    )
                    searchPainter.paint(
                        g = g,
                        metrics = metrics,
                        row = row,
                        highlights = searchHighlights,
                        matchStyle = settings.searchMatchStyle,
                        activeMatchStyle = settings.searchActiveMatchStyle,
                        bidi = bidi,
                    )
                    selectionPainter.paint(g, cache, metrics, row, selection, selectionStyle, palette, bidi, selectionBackground)
                    textPainter.paintRow(
                        g = g,
                        cache = cache,
                        palette = palette,
                        metrics = metrics,
                        row = row,
                        fontRenderContext = fontRenderContext,
                        textBlinkVisible = textBlinkVisible,
                        hyperlinkIds = hyperlinkIds,
                        hyperlinkHover = hyperlinkHover,
                        hyperlinkPresentations = hyperlinkPresentations,
                        followedHyperlinkId = followedHyperlinkId,
                        selection = selection,
                        selectionStyle = selectionStyle,
                        selectionBackground = selectionBackground,
                        searchHighlights = searchHighlights,
                    )
                } finally {
                    if (rowOffset != 0) g.translate(0, -rowOffset)
                }
                row++
            }

            graphicsPainter.paint(g, cache.images, metrics, geometry, 2, cache.columns, cache.rows)

            if (inlineSuggestion != null) {
                val previousComposite = g.composite
                g.composite = java.awt.AlphaComposite.getInstance(java.awt.AlphaComposite.SRC_OVER, 0.55f)
                val inlinePalette = if (inlineForeground == null) palette else palette.copy(defaultForeground = inlineForeground)
                try {
                    for (inlineRow in firstRow until minOf(rows, inlineSuggestion.rows)) {
                        val shift =
                            (
                                geometry?.rowTop(inlineRow)
                                    ?: (inlineRow * metrics.cellHeight)
                            ) - inlineRow * metrics.cellHeight
                        if (shift != 0) g.translate(0, shift)
                        try {
                            textPainter.paintRow(
                                g,
                                inlineSuggestion,
                                inlinePalette,
                                metrics,
                                inlineRow,
                                fontRenderContext,
                                bidi = inlineCellGeometry.row(inlineSuggestion, inlineRow),
                            )
                        } finally {
                            if (shift != 0) g.translate(0, -shift)
                        }
                    }
                } finally {
                    g.composite = previousComposite
                }
            } else {
                inlineCellGeometry.reset()
            }

            val cursorOffset =
                (geometry?.rowTop(cache.cursorRow) ?: (cache.cursorRow * metrics.cellHeight)) - cache.cursorRow * metrics.cellHeight
            if (cursorOffset != 0) g.translate(0, cursorOffset)
            try {
                cursorPainter.paint(
                    g,
                    cache,
                    palette,
                    metrics,
                    cursorBlinkVisible,
                    textBlinkVisible,
                    fontRenderContext,
                    terminalFocused = terminalFocused,
                    bidi = cellGeometry.row(cache, cache.cursorRow),
                    foregroundCache = inlineSuggestion,
                    foregroundBidi = inlineSuggestion?.let { inlineCellGeometry.row(it, cache.cursorRow) },
                )
            } finally {
                if (cursorOffset != 0) g.translate(0, -cursorOffset)
            }
        } finally {
            g.translate(-paddingLeft.toDouble(), -(paddingTop.toDouble() + contentOriginY))
            g.clip = originalClip
        }
    }

    private fun paintHyperlinkBackgrounds(
        g: Graphics2D,
        cache: TerminalRenderCache,
        metrics: SwingMetrics,
        row: Int,
        ids: IntArray,
        presentations: Array<SwingHyperlinkPresentation?>?,
        osc8Presentation: SwingHyperlinkPresentation,
        followedHyperlinkId: Int,
        hover: TerminalHyperlinkHover?,
        blinkVisible: Boolean,
    ) {
        pixels.update(g)
        val offset = cache.rowOffset(row)
        val bidi = cellGeometry.row(cache, row)
        var column = 0
        while (column < cache.columns) {
            val id = hyperlinkIdForCell(ids[offset + column], cache.flags[offset + column])
            val hovered = hover?.isHovered(id, row, column) == true
            val presentation =
                if (id > 0) {
                    osc8Presentation
                } else if (id < 0) {
                    presentations?.get(offset + column)
                } else {
                    null
                }
            val background = presentation?.styleFor(hovered, hover?.activation == true, id == followedHyperlinkId)?.backgroundArgb
            if (background == null || isTextHidden(cache.attrWords[offset + column], blinkVisible)) {
                column++
                continue
            }
            val start = column++
            while (column < cache.columns &&
                hyperlinkIdForCell(ids[offset + column], cache.flags[offset + column]) == id &&
                (hover?.isHovered(id, row, column) == true) == hovered &&
                !isTextHidden(cache.attrWords[offset + column], blinkVisible)
            ) {
                column++
            }
            g.color = colorCache.color(background)
            forEachVisualCellSpan(bidi, start, column) { first, end ->
                pixels.fillRect(
                    g,
                    first * metrics.cellWidth,
                    row * metrics.cellHeight,
                    (end - first) * metrics.cellWidth,
                    metrics.cellHeight,
                )
            }
        }
    }

    private fun firstPaintRow(
        clip: Rectangle?,
        metrics: SwingMetrics,
        contentOriginY: Double,
        paddingTop: Int,
        geometry: TerminalVisualViewportGeometry?,
    ): Int {
        if (clip == null) return 0
        if (geometry != null) {
            return geometry.firstPaintRow(clip, paddingTop)
        }
        return maxOf(0, floor((clip.y - paddingTop - contentOriginY) / metrics.cellHeight).toInt())
    }

    private fun lastPaintRowExclusive(
        clip: Rectangle?,
        cache: TerminalRenderCache,
        metrics: SwingMetrics,
        componentHeight: Int,
        contentOriginY: Double,
        paddingTop: Int,
        paddingBottom: Int,
        geometry: TerminalVisualViewportGeometry?,
    ): Int {
        val availableHeight = componentHeight - paddingTop - paddingBottom
        val visibleRows =
            if (geometry != null) {
                geometry.visibleRowsExclusive(componentHeight, paddingTop, paddingBottom)
            } else {
                minOf(cache.rows, maxOf(1, availableHeight / metrics.cellHeight) + 2)
            }
        if (clip == null || clip.height <= 0) return visibleRows

        val clipBottom = clip.y + clip.height
        if (clipBottom <= 0) return 0
        val clippedRows =
            if (geometry != null) {
                geometry.lastPaintRowExclusive(clip, componentHeight, paddingTop, paddingBottom)
            } else {
                ceil((clipBottom - paddingTop - contentOriginY) / metrics.cellHeight).toInt()
            }
        return clippedRows.coerceIn(0, visibleRows)
    }

    private companion object {
        private const val TEXT_LCD_CONTRAST = 140
    }
}
