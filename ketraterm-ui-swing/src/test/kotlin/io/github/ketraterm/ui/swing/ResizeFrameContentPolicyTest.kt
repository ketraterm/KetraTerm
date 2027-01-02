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

import io.github.ketraterm.compat.KetraTermRemainderBackground
import io.github.ketraterm.render.api.*
import io.github.ketraterm.render.cache.TerminalRenderCache
import io.github.ketraterm.ui.swing.api.SwingHyperlinkPresentation
import io.github.ketraterm.ui.swing.api.SwingHyperlinkStyle
import io.github.ketraterm.ui.swing.api.TerminalHyperlinkHover
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.awt.image.BufferedImage

class ResizeFrameContentPolicyTest {
    private class SyntheticFrame(
        override val columns: Int,
        override val rows: Int,
        override val terminalColumns: Int = columns,
        override val terminalRows: Int = rows,
        override val activeBuffer: TerminalRenderBufferKind = TerminalRenderBufferKind.PRIMARY,
        override val bufferPhase: Long = 1L,
        override val resizeSequence: Long = 0L,
        override val resizeCleared: Boolean = false,
        private val placements: List<Placement> = emptyList(),
        private val cells: (row: Int, column: Int) -> Cell = { _, _ -> Cell() },
    ) : TerminalRenderFrame {
        data class Cell(
            val code: Int = 0,
            val flag: Int = TerminalRenderCellFlags.EMPTY,
            val attr: Long = TerminalRenderAttrs.DEFAULT,
            val extraAttr: Long = TerminalRenderExtraAttrs.DEFAULT,
            val hyperlinkId: Int = 0,
        )

        data class Placement(
            val column: Double,
            val row: Double,
            val width: Double,
            val height: Double,
            val clipTop: Double = 0.0,
            val clipBottom: Double = 1_000_000.0,
        )

        override val frameGeneration: Long = 1L
        override val structureGeneration: Long = 1L
        override val cursor: TerminalRenderCursor =
            TerminalRenderCursor(
                column = 0,
                row = 0,
                visible = true,
                blinking = false,
                shape = TerminalRenderCursorShape.BLOCK,
                generation = 1L,
            )

        override fun lineGeneration(row: Int): Long = 1L

        override fun lineWrapped(row: Int): Boolean = false

        override fun copyImages(sink: TerminalRenderImageSink) {
            for (placement in placements) {
                sink.accept(
                    image = TestImage,
                    column = placement.column,
                    row = placement.row,
                    width = placement.width,
                    height = placement.height,
                    sourceX = 0,
                    sourceY = 0,
                    sourceWidth = TestImage.width,
                    sourceHeight = TestImage.height,
                    clipTop = placement.clipTop,
                    clipBottom = placement.clipBottom,
                    zIndex = 0,
                )
            }
        }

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
            var column = 0
            while (column < columns) {
                val cell = cells(row, column)
                codeWords[codeOffset + column] = cell.code
                attrWords[attrOffset + column] = cell.attr
                flags[flagOffset + column] = cell.flag
                extraAttrWords?.set(extraAttrOffset + column, cell.extraAttr)
                hyperlinkIds?.set(hyperlinkOffset + column, cell.hyperlinkId)
                column++
            }
        }
    }

    private object TestImage : TerminalRenderImage {
        override val width: Int = 1
        override val height: Int = 1

        override fun copyArgb(
            destination: IntArray,
            offset: Int,
        ) {
            destination[offset] = 0xffffffff.toInt()
        }
    }

    private fun cache(frame: SyntheticFrame): TerminalRenderCache =
        TerminalRenderCache(frame.columns, minOf(frame.rows, 4)).also { it.accept(frame) }

    @Test
    fun `default spaces cursor and overscan rows are not retainable content`() {
        assertFalse(cache(SyntheticFrame(4, 2)).hasRetainableVisibleContent())
        // A plain space codepoint with default attributes is visually empty.
        val spaces =
            cache(
                SyntheticFrame(4, 2) { _, _ ->
                    SyntheticFrame.Cell(
                        code = ' '.code,
                        flag = TerminalRenderCellFlags.CODEPOINT,
                        attr = TerminalRenderAttrs.DEFAULT,
                    )
                },
            )
        assertFalse(spaces.hasRetainableVisibleContent())

        // Content only in overscan rows (render rows beyond terminalRows) is ignored.
        val overscan =
            SyntheticFrame(
                columns = 4,
                rows = 4,
                terminalColumns = 4,
                terminalRows = 2,
            ) { row, column ->
                if (row == 3 && column == 0) {
                    SyntheticFrame.Cell(code = 'X'.code, flag = TerminalRenderCellFlags.CODEPOINT)
                } else {
                    SyntheticFrame.Cell()
                }
            }
        assertFalse(cache(overscan).hasRetainableVisibleContent())
        val visible =
            SyntheticFrame(
                columns = 4,
                rows = 4,
                terminalColumns = 4,
                terminalRows = 2,
            ) { row, column ->
                if (row == 1 && column == 0) {
                    SyntheticFrame.Cell(code = 'X'.code, flag = TerminalRenderCellFlags.CODEPOINT)
                } else {
                    SyntheticFrame.Cell()
                }
            }
        assertTrue(cache(visible).hasRetainableVisibleContent())
    }

    @Test
    fun `glyphs clusters non-default or inverse backgrounds are retainable content`() {
        val glyph =
            cache(
                SyntheticFrame(4, 2) { row, column ->
                    if (row == 0 && column == 1) {
                        SyntheticFrame.Cell(code = 'A'.code, flag = TerminalRenderCellFlags.CODEPOINT)
                    } else {
                        SyntheticFrame.Cell()
                    }
                },
            )
        assertTrue(glyph.hasRetainableVisibleContent())
        val cluster =
            cache(
                SyntheticFrame(4, 2) { row, column ->
                    if (row == 1 && column == 2) {
                        SyntheticFrame.Cell(
                            flag = TerminalRenderCellFlags.CLUSTER,
                        )
                    } else {
                        SyntheticFrame.Cell()
                    }
                },
            )
        assertTrue(cluster.hasRetainableVisibleContent())
        val coloredBackground =
            cache(
                SyntheticFrame(4, 2) { row, column ->
                    if (row == 0 && column == 0) {
                        SyntheticFrame.Cell(
                            attr = TerminalRenderAttrs.pack(backgroundKind = TerminalRenderColorKind.INDEXED, backgroundValue = 4),
                        )
                    } else {
                        SyntheticFrame.Cell()
                    }
                },
            )
        assertTrue(coloredBackground.hasRetainableVisibleContent())
        val inverseBackground =
            cache(
                SyntheticFrame(4, 2) { row, column ->
                    if (row == 0 && column == 0) {
                        SyntheticFrame.Cell(attr = TerminalRenderAttrs.pack(inverse = true))
                    } else {
                        SyntheticFrame.Cell()
                    }
                },
            )
        assertTrue(inverseBackground.hasRetainableVisibleContent())
        assertFalse(coloredBackground.also { it.reset() }.hasRetainableVisibleContent())
    }

    @Test
    fun `image coverage only counts inside the visible terminal grid and disappears when deleted`() {
        // Placements inside overscan rows or clipped out are not visible content.
        val overscanImage =
            SyntheticFrame(
                columns = 4,
                rows = 4,
                terminalRows = 2,
                placements = listOf(SyntheticFrame.Placement(column = 0.0, row = 3.0, width = 2.0, height = 1.0)),
            )
        assertFalse(cache(overscanImage).hasRetainableVisibleContent())
        val clippedImage =
            SyntheticFrame(
                columns = 4,
                rows = 4,
                terminalRows = 2,
                placements =
                    listOf(
                        SyntheticFrame.Placement(
                            column = 0.0,
                            row = 0.0,
                            width = 2.0,
                            height = 2.0,
                            clipTop = 2.0,
                            clipBottom = 3.0,
                        ),
                    ),
            )
        assertFalse(cache(clippedImage).hasRetainableVisibleContent())
        val visibleImage =
            SyntheticFrame(
                columns = 4,
                rows = 4,
                terminalRows = 2,
                placements = listOf(SyntheticFrame.Placement(column = 1.0, row = 1.0, width = 2.0, height = 1.0)),
            )
        assertTrue(cache(visibleImage).hasRetainableVisibleContent())
        // Deleting all placements leaves an empty frame that is legally installable.
        assertFalse(cache(SyntheticFrame(4, 2)).hasRetainableVisibleContent())
    }

    @Test
    fun `decorated ASCII space is retainable content while invisible or empty cells stay blank`() {
        fun spaceCell(attr: Long, extraAttr: Long = TerminalRenderExtraAttrs.DEFAULT, flag: Int = TerminalRenderCellFlags.CODEPOINT) =
            SyntheticFrame(4, 2) { row, column ->
                if (row == 0 && column == 1) {
                    SyntheticFrame.Cell(code = ' '.code, flag = flag, attr = attr, extraAttr = extraAttr)
                } else {
                    SyntheticFrame.Cell()
                }
            }

        val underline = TerminalRenderUnderline.SINGLE
        assertTrue(
            cache(spaceCell(TerminalRenderAttrs.pack(underlineStyle = underline))).hasRetainableVisibleContent(),
            "underlined ASCII space paints a visible line",
        )
        assertTrue(
            cache(spaceCell(TerminalRenderAttrs.pack(strikethrough = true))).hasRetainableVisibleContent(),
            "strikethrough ASCII space paints a visible line",
        )
        assertTrue(
            cache(spaceCell(TerminalRenderAttrs.DEFAULT, TerminalRenderExtraAttrs.pack(overline = true)))
                .hasRetainableVisibleContent(),
            "overline ASCII space paints a visible line",
        )
        assertTrue(
            cache(spaceCell(TerminalRenderAttrs.pack(underlineStyle = TerminalRenderUnderline.DOUBLE)))
                .hasRetainableVisibleContent(),
        )
        // Painter suppresses glyphs and text decorations for invisible cells.
        assertFalse(
            cache(
                spaceCell(
                    TerminalRenderAttrs.pack(invisible = true, underlineStyle = underline, strikethrough = true),
                ),
            ).hasRetainableVisibleContent(),
        )
        // Painters skip text decorations for cells without drawable text.
        assertFalse(
            cache(
                spaceCell(
                    TerminalRenderAttrs.pack(underlineStyle = underline),
                    flag = TerminalRenderCellFlags.EMPTY,
                ),
            ).hasRetainableVisibleContent(),
        )
        // Font styles and foreground color alone do not give a blank space visible ink.
        assertFalse(
            cache(
                spaceCell(
                    TerminalRenderAttrs.pack(
                        foregroundKind = TerminalRenderColorKind.RGB,
                        foregroundValue = 0xff0000,
                        bold = true,
                        faint = true,
                        italic = true,
                        blink = true,
                    ),
                ),
            ).hasRetainableVisibleContent(),
        )
    }

    @Test
    fun `non ASCII whitespace is blank unless decorated or colored`() {
        fun wideSpaceFrame(
            codePoint: Int,
            flag: Int,
            attr: Long = TerminalRenderAttrs.DEFAULT,
            extraAttr: Long = TerminalRenderExtraAttrs.DEFAULT,
        ) = SyntheticFrame(4, 2) { row, column ->
            when {
                row != 0 -> SyntheticFrame.Cell()
                column == 0 ->
                    SyntheticFrame.Cell(code = codePoint, flag = flag, attr = attr, extraAttr = extraAttr)
                column == 1 && flag and TerminalRenderCellFlags.WIDE_LEADING != 0 ->
                    SyntheticFrame.Cell(flag = TerminalRenderCellFlags.WIDE_TRAILING)
                else -> SyntheticFrame.Cell()
            }
        }

        val ideographicSpace = 0x3000
        assertFalse(
            cache(wideSpaceFrame(ideographicSpace, TerminalRenderCellFlags.CODEPOINT or TerminalRenderCellFlags.WIDE_LEADING))
                .hasRetainableVisibleContent(),
        )
        val noBreakSpace = 0x00A0
        assertFalse(
            cache(wideSpaceFrame(noBreakSpace, TerminalRenderCellFlags.CODEPOINT)).hasRetainableVisibleContent(),
        )
        val emSpace = 0x2003
        assertFalse(
            cache(wideSpaceFrame(emSpace, TerminalRenderCellFlags.CODEPOINT)).hasRetainableVisibleContent(),
        )
        val zeroWidthSpace = 0x200B
        assertFalse(
            cache(wideSpaceFrame(zeroWidthSpace, TerminalRenderCellFlags.CODEPOINT)).hasRetainableVisibleContent(),
        )
        assertTrue(
            cache(
                wideSpaceFrame(
                    ideographicSpace,
                    TerminalRenderCellFlags.CODEPOINT or TerminalRenderCellFlags.WIDE_LEADING,
                    attr = TerminalRenderAttrs.pack(underlineStyle = TerminalRenderUnderline.SINGLE),
                ),
            ).hasRetainableVisibleContent(),
        )
        assertTrue(
            cache(
                wideSpaceFrame(
                    ideographicSpace,
                    TerminalRenderCellFlags.CODEPOINT or TerminalRenderCellFlags.WIDE_LEADING,
                    attr = TerminalRenderAttrs.pack(strikethrough = true),
                ),
            ).hasRetainableVisibleContent(),
        )
        assertTrue(
            cache(
                wideSpaceFrame(
                    ideographicSpace,
                    TerminalRenderCellFlags.CODEPOINT or TerminalRenderCellFlags.WIDE_LEADING,
                    attr = TerminalRenderAttrs.pack(backgroundKind = TerminalRenderColorKind.INDEXED, backgroundValue = 2),
                ),
            ).hasRetainableVisibleContent(),
        )
        assertTrue(
            cache(
                wideSpaceFrame(
                    noBreakSpace,
                    TerminalRenderCellFlags.CODEPOINT,
                    attr = TerminalRenderAttrs.pack(inverse = true),
                ),
            ).hasRetainableVisibleContent(),
        )
        // A non-whitespace glyph in a wide cell remains visible content.
        assertTrue(
            cache(wideSpaceFrame('A'.code, TerminalRenderCellFlags.CODEPOINT or TerminalRenderCellFlags.WIDE_LEADING))
                .hasRetainableVisibleContent(),
        )
    }

    @Test
    fun `hyperlink presentation can make blank linked cells retainable and invisible styles do not`() {
        fun linkedSpaceFrame(
            hyperlinkId: Int,
            flag: Int = TerminalRenderCellFlags.CODEPOINT,
        ) = SyntheticFrame(4, 2) { row, column ->
            if (row == 0 && column == 1) {
                SyntheticFrame.Cell(
                    code = if (flag and TerminalRenderCellFlags.CODEPOINT != 0) ' '.code else 0,
                    flag = flag,
                    hyperlinkId = hyperlinkId,
                )
            } else {
                SyntheticFrame.Cell()
            }
        }

        val red = 0xffff0000.toInt()
        val visibleUnderline =
            SwingHyperlinkPresentation(
                normal = SwingHyperlinkStyle(underlineStyle = TerminalRenderUnderline.SINGLE, underlineArgb = red, underlineThickness = 2),
                isVisible = true,
            )
        val cache = cache(linkedSpaceFrame(1))
        val defaultBackground = cache.palette.defaultBackground
        // A blank default-background OSC 8 space becomes content when the effective presentation draws pixels.
        assertTrue(
            cache.hasRetainableVisibleContent(
                RetainableHyperlinkPresentationContext(osc8Presentation = visibleUnderline),
            ),
        )
        // Painter uses the resolved OSC 8 presentation whenever an ID > 0 cell is drawable.
        assertTrue(
            cache.hasRetainableVisibleContent(
                RetainableHyperlinkPresentationContext(
                    osc8Presentation = SwingHyperlinkPresentation(
                        normal = SwingHyperlinkStyle(underlineStyle = TerminalRenderUnderline.DOTTED),
                        isVisible = true,
                    ),
                ),
            ),
        )
        // Non-drawing/empty presentation configurations do not turn blank linked cells into content.
        assertFalse(
            cache.hasRetainableVisibleContent(
                RetainableHyperlinkPresentationContext(
                    osc8Presentation =
                        SwingHyperlinkPresentation(
                            normal = SwingHyperlinkStyle(underlineStyle = TerminalRenderUnderline.NONE),
                            isVisible = false,
                        ),
                ),
            ),
        )
        assertFalse(cache.hasRetainableVisibleContent(RetainableHyperlinkPresentationContext()))
        // Painter does not consult isVisible when choosing styles; visible drawing still counts.
        assertTrue(
            cache.hasRetainableVisibleContent(
                RetainableHyperlinkPresentationContext(
                    osc8Presentation = visibleUnderline.copy(isVisible = false),
                ),
            ),
        )
        // Transparent or background-colored underline changes no pixels.
        assertFalse(
            cache.hasRetainableVisibleContent(
                RetainableHyperlinkPresentationContext(
                    osc8Presentation =
                        SwingHyperlinkPresentation(
                            normal = SwingHyperlinkStyle(underlineStyle = TerminalRenderUnderline.SINGLE, underlineArgb = 0x00ff0000),
                        ),
                ),
            ),
        )
        assertFalse(
            cache.hasRetainableVisibleContent(
                RetainableHyperlinkPresentationContext(
                    osc8Presentation =
                        SwingHyperlinkPresentation(
                            normal =
                                SwingHyperlinkStyle(
                                    underlineStyle = TerminalRenderUnderline.SINGLE,
                                    underlineArgb = defaultBackground,
                                ),
                        ),
                ),
            ),
        )
        // Hyperlink backgrounds paint even on non-drawable cells; transparent backgrounds do not.
        val emptyLinked = cache(linkedSpaceFrame(1, flag = TerminalRenderCellFlags.EMPTY))
        assertTrue(
            emptyLinked.hasRetainableVisibleContent(
                RetainableHyperlinkPresentationContext(
                    osc8Presentation = SwingHyperlinkPresentation(normal = SwingHyperlinkStyle(backgroundArgb = red)),
                ),
            ),
        )
        assertFalse(
            emptyLinked.hasRetainableVisibleContent(
                RetainableHyperlinkPresentationContext(
                    osc8Presentation =
                        SwingHyperlinkPresentation(
                            normal = SwingHyperlinkStyle(backgroundArgb = 0x00ff0000),
                        ),
                ),
            ),
        )
        // Unlinked blank cells stay empty even when a visible presentation is configured.
        val unlinked =
            cache(
                SyntheticFrame(4, 2) { row, column ->
                    if (row == 0 && column == 1) {
                        SyntheticFrame.Cell(code = ' '.code, flag = TerminalRenderCellFlags.CODEPOINT)
                    } else {
                        SyntheticFrame.Cell()
                    }
                },
            )
        assertFalse(
            unlinked.hasRetainableVisibleContent(
                RetainableHyperlinkPresentationContext(osc8Presentation = visibleUnderline),
            ),
        )
        // Thickness is validated by the public style type (1..2); zero thickness cannot be constructed.
        assertThrows(IllegalArgumentException::class.java) {
            SwingHyperlinkStyle(underlineStyle = TerminalRenderUnderline.SINGLE, underlineThickness = 0)
        }
    }

    @Test
    fun `detected link presentations and hovered styles follow painter style resolution`() {
        fun negativeLinked(
            hyperlinkId: Int = -1,
            column: Int = 1,
        ) = cache(
            SyntheticFrame(4, 2) { row, columnIndex ->
                if (row == 0 && columnIndex == column) {
                    SyntheticFrame.Cell(
                        code = ' '.code,
                        flag = TerminalRenderCellFlags.CODEPOINT,
                        hyperlinkId = hyperlinkId,
                    )
                } else {
                    SyntheticFrame.Cell()
                }
            },
        )

        val underlineOnly = SwingHyperlinkStyle(underlineStyle = TerminalRenderUnderline.SINGLE, underlineArgb = 0xffff0000.toInt())
        val presentations = arrayOfNulls<SwingHyperlinkPresentation>(8)
        presentations[1] = SwingHyperlinkPresentation(normal = underlineOnly, isVisible = true)
        assertTrue(
            negativeLinked().hasRetainableVisibleContent(
                RetainableHyperlinkPresentationContext(presentations = presentations),
            ),
        )
        assertFalse(negativeLinked().hasRetainableVisibleContent(RetainableHyperlinkPresentationContext()))
        assertTrue(
            negativeLinked().hasRetainableVisibleContent(
                RetainableHyperlinkPresentationContext(
                    defaultPresentation = SwingHyperlinkPresentation(normal = underlineOnly),
                ),
            ),
        )
        // Hover-only styles apply only to the hovered occurrence, matching TerminalTextRunStyle.
        val hoverPresentation =
            SwingHyperlinkPresentation(
                hovered = SwingHyperlinkStyle(underlineStyle = TerminalRenderUnderline.SINGLE, underlineArgb = 0xffff0000.toInt()),
                isVisible = true,
            )
        assertFalse(
            negativeLinked().hasRetainableVisibleContent(
                RetainableHyperlinkPresentationContext(
                    presentations = presentations.also { it[1] = hoverPresentation },
                ),
            ),
        )
        val hover = TerminalHyperlinkHover().also {
            it.setIdentity(-1, false)
            it.add(0, 1, 2)
        }
        assertTrue(
            negativeLinked().hasRetainableVisibleContent(
                RetainableHyperlinkPresentationContext(
                    presentations = presentations,
                    hover = hover,
                ),
            ),
        )
    }

    @Test
    fun `visible content cell counts and sparse limits preserve visual definitions`() {
        val context = RetainableHyperlinkPresentationContext()
        val sparseFrame =
            SyntheticFrame(160, 52) { row, column ->
                if (row == 0 && column == 0) {
                    SyntheticFrame.Cell(
                        code = 'X'.code,
                        flag = TerminalRenderCellFlags.CODEPOINT,
                        attr =
                            TerminalRenderAttrs.pack(
                                backgroundKind = TerminalRenderColorKind.RGB,
                                backgroundValue = 0,
                            ),
                    )
                } else {
                    SyntheticFrame.Cell()
                }
            }
        val sparseCache = TerminalRenderCache(160, 52).also { it.accept(sparseFrame) }
        assertTrue(sparseCache.hasRetainableVisibleContent(context))
        assertEquals(1, sparseCache.visibleContentCellCount(context, stopAfter = 80))
        assertEquals(80, sparseCache.altResizeSparseCellLimit())
        assertFalse(sparseCache.hasVisibleImageContent())

        val contentFrame =
            SyntheticFrame(160, 52) { row, column ->
                if (row == 0 && column < 9) {
                    SyntheticFrame.Cell(code = 'A'.code, flag = TerminalRenderCellFlags.CODEPOINT)
                } else {
                    SyntheticFrame.Cell()
                }
            }
        val contentCache = TerminalRenderCache(160, 52).also { it.accept(contentFrame) }
        assertEquals(9, contentCache.visibleContentCellCount(context, stopAfter = 80))
        assertEquals(80, contentCache.altResizeSparseCellLimit())

        val explicitBackgroundAttr =
            TerminalRenderAttrs.pack(
                backgroundKind = TerminalRenderColorKind.RGB,
                backgroundValue = 0,
            )
        val twentyCellFrame =
            SyntheticFrame(200, 52) { row, column ->
                if (row == 0 && column < 20) {
                    SyntheticFrame.Cell(
                        code = 'R'.code,
                        flag = TerminalRenderCellFlags.CODEPOINT,
                        attr = explicitBackgroundAttr,
                    )
                } else {
                    SyntheticFrame.Cell()
                }
            }
        val twentyCellCache = TerminalRenderCache(200, 52).also { it.accept(twentyCellFrame) }
        assertEquals(100, twentyCellCache.altResizeSparseCellLimit())
        assertEquals(20, twentyCellCache.visibleContentCellCount(context, stopAfter = 100))

        val content101Frame =
            SyntheticFrame(200, 52) { row, column ->
                if (row == 0 && column < 101) {
                    SyntheticFrame.Cell(code = 'B'.code, flag = TerminalRenderCellFlags.CODEPOINT)
                } else {
                    SyntheticFrame.Cell()
                }
            }
        val content101Cache = TerminalRenderCache(200, 52).also { it.accept(content101Frame) }
        assertEquals(100, content101Cache.altResizeSparseCellLimit())
        assertEquals(101, content101Cache.visibleContentCellCount(context, stopAfter = 100))

        assertEquals(72, TerminalRenderCache(144, 52).also { it.accept(SyntheticFrame(144, 52)) }.altResizeSparseCellLimit())

        val smallFrame =
            SyntheticFrame(10, 3) { row, column ->
                if (row == 0 && column == 0) {
                    SyntheticFrame.Cell(code = 'C'.code, flag = TerminalRenderCellFlags.CODEPOINT)
                } else {
                    SyntheticFrame.Cell()
                }
            }
        val smallCache = TerminalRenderCache(10, 3).also { it.accept(smallFrame) }
        assertEquals(1, smallCache.altResizeSparseCellLimit())
        assertEquals(1, smallCache.visibleContentCellCount(context, stopAfter = 1))

        assertEquals(1, TerminalRenderCache(14, 3).also { it.accept(SyntheticFrame(14, 3)) }.altResizeSparseCellLimit())
        assertEquals(1, cache(SyntheticFrame(4, 2)).altResizeSparseCellLimit())
        assertEquals(
            500,
            TerminalRenderCache(1000, 500).also { it.accept(SyntheticFrame(1000, 500)) }.altResizeSparseCellLimit(),
        )

        val decorated =
            cache(
                SyntheticFrame(4, 2) { row, column ->
                    if (row == 0 && column == 0) {
                        SyntheticFrame.Cell(
                            code = ' '.code,
                            flag = TerminalRenderCellFlags.CODEPOINT,
                            attr = TerminalRenderAttrs.pack(underlineStyle = TerminalRenderUnderline.SINGLE),
                        )
                    } else {
                        SyntheticFrame.Cell()
                    }
                },
            )
        assertEquals(1, decorated.visibleContentCellCount(context, stopAfter = 1))

        val imageFrame =
            SyntheticFrame(
                columns = 4,
                rows = 2,
                placements = listOf(SyntheticFrame.Placement(column = 0.0, row = 0.0, width = 2.0, height = 1.0)),
            )
        assertTrue(cache(imageFrame).hasVisibleImageContent())
        assertFalse(cache(SyntheticFrame(4, 2)).hasVisibleImageContent())
    }

    @Test
    fun `remainder helper resets per paint so sessions never share previous runs`() {
        val black = 0xff000000.toInt()
        val red = 0xffff0000.toInt()
        val blue = 0xff0000ff.toInt()
        val green = 0xff00ff00.toInt()
        KetraTermRemainderBackground.begin(10, 2, black)
        KetraTermRemainderBackground.addRun(0, 10, red)
        assertEquals(1, KetraTermRemainderBackground.getRunCount())

        // Next session's paint begins with its own base and no inherited runs.
        KetraTermRemainderBackground.begin(0, 1, blue)
        assertEquals(0, KetraTermRemainderBackground.getRunCount())
        assertEquals(blue, KetraTermRemainderBackground.getBaseColor(black))
        val image = BufferedImage(32, 16, BufferedImage.TYPE_INT_ARGB)
        val graphics = image.createGraphics()
        try {
            KetraTermRemainderBackground.fillBackground(graphics, 32, 16, black)
        } finally {
            graphics.dispose()
        }
        assertEquals(blue, image.getRGB(0, 0))
        assertEquals(blue, image.getRGB(31, 15))

        KetraTermRemainderBackground.begin(4, 4, black)
        KetraTermRemainderBackground.addRun(0, 16, green)
        assertEquals(1, KetraTermRemainderBackground.getRunCount())
        assertEquals(green, KetraTermRemainderBackground.getRunColor(0))
        assertEquals(16, KetraTermRemainderBackground.getRunWidth(0))
    }
}
