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

import io.github.ketraterm.core.TerminalBuffers
import io.github.ketraterm.host.HostPolicy
import io.github.ketraterm.input.api.TerminalInputEncoder
import io.github.ketraterm.input.event.TerminalFocusEvent
import io.github.ketraterm.input.event.TerminalKeyEvent
import io.github.ketraterm.input.event.TerminalMouseEvent
import io.github.ketraterm.input.event.TerminalPasteEvent
import io.github.ketraterm.parser.api.TerminalOutputParser
import io.github.ketraterm.render.api.*
import io.github.ketraterm.render.cache.TerminalRenderCache
import io.github.ketraterm.render.cache.TerminalRenderPublisher
import io.github.ketraterm.session.TerminalSession
import io.github.ketraterm.transport.TerminalConnector
import io.github.ketraterm.transport.TerminalConnectorListener
import io.github.ketraterm.ui.swing.input.hyperlinkNavigationModifierMask
import io.github.ketraterm.ui.swing.settings.TerminalHyperlinkHandler
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import java.awt.Cursor
import java.awt.event.InputEvent
import java.awt.event.MouseEvent
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.SwingUtilities

class TerminalHyperlinkControllerTest {
    @Test
    fun `shared action receives balanced callbacks when the detected occurrence changes`() {
        SwingUtilities.invokeAndWait {
            val cache = TerminalRenderCache(8, 2)
            cache.hyperlinkIds.fill(-1, 0, 2)
            cache.hyperlinkIds.fill(-1, 8, 10)
            cache.hyperlinkIds.fill(-2, 4, 6)
            val callbacks = ArrayList<String>()
            val action =
                object : SwingHyperlinkAction {
                    override fun open() = true

                    override fun mouseEntered(
                        component: JComponent,
                        x: Int,
                        y: Int,
                        width: Int,
                        height: Int,
                    ) {
                        callbacks.add("enter:$x,$y,$width,$height")
                    }

                    override fun mouseExited() {
                        callbacks.add("exit")
                    }
                }
            val component = JButton()
            val host =
                object : TerminalHyperlinkHost by FakeHyperlinkHost(
                    cache,
                    null,
                    SwingHostServices(),
                    mapOf(-1 to { true }, -2 to { true }),
                ) {
                    override fun hyperlinkAction(hyperlinkId: Int) = action

                    override fun enterHyperlink(
                        action: SwingHyperlinkAction,
                        row: Int,
                        startColumn: Int,
                        endColumn: Int,
                    ) = action.mouseEntered(component, startColumn, row, endColumn - startColumn, 1)
                }
            val controller = TerminalHyperlinkController(host)
            controller.updatePointerPosition(1, 1)
            controller.updatePointerPosition(1, CELL_HEIGHT + 1)
            controller.refreshHyperlinkHover()
            controller.updateHyperlinkActivationHover(true)
            assertEquals(listOf("enter:0,0,2,1"), callbacks, "Moving within one occurrence must not reenter its action")

            controller.updatePointerPosition(4 * CELL_WIDTH + 1, 1)
            assertEquals(listOf("enter:0,0,2,1", "exit", "enter:4,0,2,1"), callbacks)
            controller.clearHyperlinkHover()
            assertEquals(listOf("enter:0,0,2,1", "exit", "enter:4,0,2,1", "exit"), callbacks)
        }
    }

    @Test
    fun `stationary hover follows replaced spans and retains modifiers while detection is pending`() {
        val cache = TerminalRenderCache(8, 2)
        val host = FakeHyperlinkHost(cache, null, SwingHostServices(), mapOf(-1 to { true }, -2 to { true }))
        val controller = TerminalHyperlinkController(host)
        controller.handleMouseMoved(MouseEvent(JButton(), MouseEvent.MOUSE_MOVED, 0L, hyperlinkNavigationModifierMask, 15, 5, 0, false))
        assertEquals(0, controller.hoveredHyperlinkId)

        cache.hyperlinkIds.fill(-1, 1, 11)
        cache.lineWrapped[0] = true
        controller.refreshHyperlinkHover()
        assertEquals(-1, controller.hoveredHyperlinkId)
        assertEquals(0, controller.segmentRow(0))
        assertEquals(1, controller.segmentStartColumn(0))
        assertEquals(1, controller.segmentRow(controller.hoveredSegmentCount - 1))
        assertEquals(3, controller.segmentEndColumn(controller.hoveredSegmentCount - 1))
        assertTrue(controller.hyperlinkActivationHover)
        host.repaintSpans.clear()
        controller.refreshHyperlinkHover()
        assertTrue(host.repaintSpans.isEmpty(), "Unchanged hover must not schedule extra painting")

        cache.hyperlinkIds.fill(0)
        cache.hyperlinkIds.fill(-2, 0, 4)
        cache.lineWrapped[0] = false
        controller.refreshHyperlinkHover()
        assertEquals(-2, controller.hoveredHyperlinkId)
        assertEquals(0, controller.segmentStartColumn(0))
        assertEquals(0, controller.segmentRow(controller.hoveredSegmentCount - 1))
        assertEquals(4, controller.segmentEndColumn(controller.hoveredSegmentCount - 1))

        cache.hyperlinkIds.fill(0)
        cache.hyperlinkIds[cache.rowOffset(1)] = -2
        controller.refreshHyperlinkHover()
        assertEquals(0, controller.hoveredHyperlinkId, "A link moved away from the pointer must not stay hovered")
        assertEquals(Cursor.DEFAULT_CURSOR, host.cursor.type)
        controller.updateHyperlinkActivationHover(false)
        cache.hyperlinkIds[1] = -1
        controller.refreshHyperlinkHover()
        assertEquals(-1, controller.hoveredHyperlinkId)
        assertEquals(false, controller.hyperlinkActivationHover)

        controller.handleMouseExited()
        controller.refreshHyperlinkHover()
        assertEquals(0, controller.hoveredHyperlinkId, "Publication after mouse exit must not revive hover")
        controller.handleMouseMoved(MouseEvent(JButton(), MouseEvent.MOUSE_MOVED, 0L, 0, 15, 5, 0, false))
        controller.clearHyperlinkHover()
        controller.refreshHyperlinkHover()
        assertEquals(0, controller.hoveredHyperlinkId, "Lifecycle reset must forget the old pointer")
    }

    @Test
    fun `OSC8 hover survives progress rewrites and clears when its cells are erased`() {
        Osc8PipelineFixture(20, 2).use { fixture ->
            fixture.accept("\u001b]8;;https://example.com\u001b\\docs\u001b]8;;\u001b\\\r\n0%")
            fixture.refresh()
            fixture.hover(1, 0, activationHover = true)
            val id = fixture.controller.hoveredHyperlinkId
            assertTrue(id > 0)
            fixture.host.repaintSpans.clear()
            repeat(3) { progress ->
                fixture.accept("\r\u001b[2K$progress%")
                fixture.refresh()
                fixture.controller.refreshHyperlinkHover()
                fixture.assertHoverSpan(id, 0, 0, 0, 4)
                assertTrue(fixture.controller.hyperlinkActivationHover)
            }
            assertTrue(fixture.host.repaintSpans.isEmpty())
            fixture.accept("\u001b[1;1H\u001b[2K")
            fixture.refresh()
            fixture.controller.refreshHyperlinkHover()
            fixture.assertNoHover()
        }
    }

    @Test
    fun `wide-character wrap padding is excluded from the semantic hover group`() {
        Osc8PipelineFixture(3, 3).use { f ->
            f.accept(osc8("https://example.com/wide", "ab中Z"))
            f.refresh()
            f.hover(0, 1)
            assertEquals(listOf(RepaintSpan(0, 0, 0, 2), RepaintSpan(1, 0, 1, 3)), f.host.repaintSpans)
            f.hover(2, 0)
            f.assertNoHover()
        }
    }

    @Test
    fun `wide-character padding connects nonoverlapping fragments only through a soft wrap`() {
        Osc8PipelineFixture(8, 3).use { f ->
            f.accept("......" + osc8("https://example.com/wide", "a中"))
            f.refresh()
            f.hover(0, 1)
            assertEquals(2, f.controller.hoveredSegmentCount)
            assertEquals(listOf(RepaintSpan(0, 6, 0, 7), RepaintSpan(1, 0, 1, 2)), f.host.repaintSpans)
            f.hover(7, 0)
            f.assertNoHover()
        }
    }

    @Test
    fun `release over a separate occurrence with the same OSC8 identity does not activate`() {
        val opened = ArrayList<String>()
        Osc8PipelineFixture(10, 2, hyperlinkHandler = TerminalHyperlinkHandler { opened.add(it) }).use { f ->
            val uri = "https://example.com/shared"
            f.accept(osc8(uri, "AA", "shared") + "  " + osc8(uri, "BB", "shared"))
            f.refresh()
            assertTrue(f.press())
            assertFalse(f.release(column = 4))
            assertTrue(opened.isEmpty())
        }
    }

    @Test
    fun `output scrolling a separate same-id occurrence under a held pointer cancels activation`() {
        SwingUtilities.invokeAndWait {
            val opened = ArrayList<String>()
            Osc8PipelineFixture(10, 3, hyperlinkHandler = TerminalHyperlinkHandler { opened.add(it) }).use { f ->
                val uri = "https://example.com/shared"
                f.accept(osc8(uri, "AA", "shared") + "\r\n\r\n" + osc8(uri, "BB", "shared"))
                f.refresh()
                assertTrue(f.press())
                val pressedId = f.controller.hoveredHyperlinkId

                f.accept("\r\n\r\n")
                f.refresh()
                f.controller.refreshHyperlinkHover()
                assertEquals(pressedId, f.controller.hoveredHyperlinkId)
                assertFalse(f.release())
                assertTrue(opened.isEmpty())
            }
        }
    }

    @Test
    fun `replacing a pressed source row with another same-id occurrence cancels activation`() {
        SwingUtilities.invokeAndWait {
            val opened = ArrayList<String>()
            Osc8PipelineFixture(10, 3, hyperlinkHandler = TerminalHyperlinkHandler { opened.add(it) }).use { f ->
                val uri = "https://example.com/shared"
                f.accept(osc8(uri, "AA", "shared") + "\r\n\r\n" + osc8(uri, "BB", "shared"))
                f.refresh()
                val originalLineId = f.cache.lineIds[0]
                assertTrue(f.press())

                f.accept("\u001b[1;1H\u001b[2M")
                f.refresh()
                assertEquals(0, f.cache.historySize)
                assertNotEquals(originalLineId, f.cache.lineIds[0])
                assertFalse(f.release(), "Release must reconcile even without an intermediate hover refresh")
                assertTrue(opened.isEmpty())
            }
        }
    }

    @Test
    fun `unrelated output on the pressed line preserves OSC8 activation`() {
        SwingUtilities.invokeAndWait {
            val opened = ArrayList<String>()
            Osc8PipelineFixture(16, 2, hyperlinkHandler = TerminalHyperlinkHandler { opened.add(it) }).use { f ->
                val uri = "https://example.com/stable"
                f.accept(osc8(uri, "AA"))
                f.refresh()
                assertTrue(f.press())

                f.accept("\u001b[1;5Hprogress")
                f.refresh()
                f.controller.refreshHyperlinkHover()
                assertTrue(f.release())
                assertEquals(listOf(uri), opened)
            }
        }
    }

    @Test
    fun `scrolling the same multiline occurrence preserves its pressed source cell`() {
        SwingUtilities.invokeAndWait {
            val opened = ArrayList<String>()
            Osc8PipelineFixture(10, 3, hyperlinkHandler = TerminalHyperlinkHandler { opened.add(it) }).use { f ->
                val uri = "https://example.com/multiline"
                f.accept("plain\r\n" + osc8(uri, "AA\r\nBB"))
                f.refresh()
                assertTrue(f.press(row = 1))

                f.accept("\r\n")
                f.refresh()
                f.controller.refreshHyperlinkHover()
                assertEquals(2, f.controller.hoveredSegmentCount)
                assertTrue(f.release(row = 1))
                assertEquals(listOf(uri), opened)
            }
        }
    }

    @Test
    fun `reflow cancels an OSC8 press even when the same destination remains under the pointer`() {
        SwingUtilities.invokeAndWait {
            val opened = ArrayList<String>()
            Osc8PipelineFixture(6, 2, hyperlinkHandler = TerminalHyperlinkHandler { opened.add(it) }).use { f ->
                f.accept(osc8("https://example.com/reflow", "abcdefg"))
                f.refresh()
                assertTrue(f.press())
                val pressedId = f.controller.hoveredHyperlinkId

                f.session.resize(columns = 3, rows = 3)
                f.refresh()
                f.controller.refreshHyperlinkHover()
                assertEquals(pressedId, f.controller.hoveredHyperlinkId)
                assertFalse(f.release())
                assertTrue(opened.isEmpty())
            }
        }
    }

    @Test
    fun `buffer switch cancels an OSC8 press with the same registered destination`() {
        SwingUtilities.invokeAndWait {
            val opened = ArrayList<String>()
            Osc8PipelineFixture(10, 2, hyperlinkHandler = TerminalHyperlinkHandler { opened.add(it) }).use { f ->
                val uri = "https://example.com/shared"
                f.accept(osc8(uri, "AA", "shared"))
                f.refresh()
                assertTrue(f.press())
                val pressedId = f.controller.hoveredHyperlinkId

                f.accept("\u001b[?1049h" + osc8(uri, "BB", "shared"))
                f.refresh()
                f.controller.refreshHyperlinkHover()
                assertEquals(pressedId, f.controller.hoveredHyperlinkId)
                assertFalse(f.release())
                assertTrue(opened.isEmpty())
            }
        }
    }

    @Test
    fun `hard breaks do not connect nonoverlapping same-id occurrences at opposite row edges`() {
        Osc8PipelineFixture(8, 3).use { f ->
            val uri = "https://example.com/shared"
            f.accept("......" + osc8(uri, "AA", "shared") + "\r\n" + osc8(uri, "BB", "shared"))
            f.refresh()
            f.hover(0, 1)
            assertEquals(1, f.controller.hoveredSegmentCount)
            assertEquals(listOf(RepaintSpan(1, 0, 1, 2)), f.host.repaintSpans)
        }
    }

    @Test
    fun `explicit destination identity does not join occurrences across intervening rows`() {
        Osc8PipelineFixture(12, 4).use { f ->
            val uri = "https://example.com/group"
            f.accept(
                osc8(uri, "AA", "group") + " " + osc8(uri, "BB", "other") + "\r\n" +
                    osc8("https://example.com/other", "CC", "group") + "\r\n" + osc8(uri, "DD", "group"),
            )
            f.refresh()
            f.hover(0, 2)
            assertEquals(1, f.controller.hoveredSegmentCount)
            assertEquals(listOf(RepaintSpan(2, 0, 2, 2)), f.host.repaintSpans)
            f.hover(3, 0)
            assertEquals(1, f.controller.hoveredSegmentCount)
            assertNotEquals(1, f.controller.hoveredHyperlinkId)
        }
    }

    @Test
    fun `anonymous run survives hard breaks and partial overwrite without joining another run`() {
        Osc8PipelineFixture(8, 3).use { f ->
            val uri = "https://example.com/run"
            f.accept(osc8(uri, "ABCD\r\nEF") + " " + osc8(uri, "GH"))
            f.refresh()
            f.hover(0, 1)
            assertEquals(listOf(RepaintSpan(0, 0, 0, 4), RepaintSpan(1, 0, 1, 2)), f.host.repaintSpans)
            f.host.repaintSpans.clear()
            f.accept("\u001b[1;2Hx")
            f.refresh()
            f.controller.refreshHyperlinkHover()
            assertEquals(2, f.controller.hoveredSegmentCount)
            assertEquals(
                listOf(
                    RepaintSpan(0, 0, 0, 4),
                    RepaintSpan(1, 0, 1, 2),
                    RepaintSpan(0, 0, 0, 1),
                    RepaintSpan(1, 0, 1, 2),
                ),
                f.host.repaintSpans,
            )
            f.hover(3, 1)
            assertEquals(2, f.controller.hoveredHyperlinkId)
            assertEquals(1, f.controller.hoveredSegmentCount)
        }
    }

    private data class RepaintSpan(
        val startRow: Int,
        val startColumn: Int,
        val endRow: Int,
        val endColumn: Int,
    )

    @Test
    fun `OSC8 buffer phase change with the same destination cancels activation`() {
        SwingUtilities.invokeAndWait {
            val opened = ArrayList<String>()
            Osc8PipelineFixture(10, 2, hyperlinkHandler = TerminalHyperlinkHandler { opened.add(it) }).use { f ->
                val uri = "https://example.com/shared"
                f.accept("\u001b[?1049h" + osc8(uri, "AA", "shared"))
                f.refresh()
                assertTrue(f.press())
                f.accept("\u001b[?1049l\u001b[?1049h" + osc8(uri, "AA", "shared"))
                f.refresh()
                f.controller.refreshHyperlinkHover()
                assertFalse(f.release(), "buffer phase change between press and release must cancel")
                assertTrue(opened.isEmpty())
            }
        }
    }

    @Test
    fun `discovered click opens once across reallocated ids with same occurrence target and range`() {
        val f = DiscoveredOccurrenceFixture()
        f.addLink(-1, row = 0, start = 0, end = 4)
        f.press(column = 1)
        f.clearLink(-1, row = 0, start = 0, end = 4)
        f.addLink(-2, row = 0, start = 0, end = 4, uri = f.uri, sourceRange = f.sourceRange)
        f.release(column = 1)
        assertEquals(listOf(-2), f.opened, "open must target the current (reallocated) occurrence")
        f.release(column = 3)
        assertEquals(listOf(-2), f.opened, "no release callback opens twice")
    }

    @Test
    fun `discovered release within the same occurrence or across streaming rows opens`() {
        val f = DiscoveredOccurrenceFixture()
        f.addLink(-1, row = 0, start = 0, end = 4)
        f.press(column = 0)
        f.cache.codeWords[10] = 'Z'.code
        f.cache.hyperlinkIds[10] = 0
        f.release(column = 3)
        assertEquals(listOf(-1), f.opened)
    }

    @Test
    fun `discovered same URL at another position range or target cancels activation`() {
        // Same URL elsewhere on the same row while the pointer moves there.
        val position = DiscoveredOccurrenceFixture()
        position.addLink(-1, row = 0, start = 0, end = 4)
        position.press(column = 1)
        position.addLink(-2, row = 0, start = 5, end = 9, uri = position.uri, sourceRange = position.sourceRange)
        position.release(column = 6)
        assertTrue(position.opened.isEmpty(), "another same-URL occurrence must not inherit the press")

        // Same URL in another row.
        val row = DiscoveredOccurrenceFixture()
        row.addLink(-1, row = 0, start = 0, end = 4)
        row.press(column = 1)
        row.clearLink(-1, row = 0, start = 0, end = 4)
        row.addLink(-2, row = 1, start = 0, end = 4, uri = row.uri, sourceRange = row.sourceRange)
        row.release(column = 1, row = 1)
        assertTrue(row.opened.isEmpty())
        row.release(column = 1, row = 0)
        assertTrue(row.opened.isEmpty())

        // Range changed at the same position.
        val range = DiscoveredOccurrenceFixture()
        range.addLink(-1, row = 0, start = 0, end = 4)
        range.press(column = 1)
        range.clearLink(-1, row = 0, start = 0, end = 4)
        range.addLink(-2, row = 0, start = 0, end = 5, uri = range.uri, sourceRange = range.sourceRange)
        range.release(column = 1)
        assertTrue(range.opened.isEmpty())

        // Same cells and URL but a changed logical source range.
        val source = DiscoveredOccurrenceFixture()
        source.addLink(-1, row = 0, start = 0, end = 4)
        source.press(column = 1)
        source.updateOccurrence(
            -1,
            TerminalHyperlinkOccurrence(
                uri = source.uri,
                sourceRange =
                    SwingHyperlinkTextRange(
                        SwingHyperlinkTextPosition(1, 0),
                        SwingHyperlinkTextPosition(1, 4),
                    ),
            ),
        )
        source.release(column = 1)
        assertTrue(source.opened.isEmpty())

        // Target URI changed.
        val uri = DiscoveredOccurrenceFixture()
        uri.addLink(-1, row = 0, start = 0, end = 4)
        uri.press(column = 1)
        uri.updateOccurrence(
            -1,
            TerminalHyperlinkOccurrence(uri = "https://example.com/other", sourceRange = uri.sourceRange),
        )
        uri.release(column = 1)
        assertTrue(uri.opened.isEmpty())

        // URI-less actions only match the same action identity.
        val actionA = object : SwingHyperlinkAction {
            override fun open(): Boolean = true
        }
        val actionB = object : SwingHyperlinkAction {
            override fun open(): Boolean = true
        }
        val actionFixture = DiscoveredOccurrenceFixture(uri = null)
        actionFixture.addLink(-1, row = 0, start = 0, end = 4, occurrenceAction = actionA)
        actionFixture.press(column = 1)
        actionFixture.updateOccurrence(
            -1,
            TerminalHyperlinkOccurrence(uri = null, action = actionB, sourceRange = actionFixture.sourceRange),
        )
        actionFixture.release(column = 1)
        assertTrue(actionFixture.opened.isEmpty())

        val sameAction = DiscoveredOccurrenceFixture(uri = null)
        sameAction.addLink(-1, row = 0, start = 0, end = 4, occurrenceAction = actionA)
        sameAction.press(column = 1)
        sameAction.updateOccurrence(
            -1,
            TerminalHyperlinkOccurrence(uri = null, action = actionA, sourceRange = sameAction.sourceRange),
        )
        sameAction.release(column = 1)
        assertEquals(listOf(-1), sameAction.opened)
    }

    @Test
    fun `discovered line replacement link cell edit binding switch and rebind cancel activation`() {
        val lineReplaced = DiscoveredOccurrenceFixture()
        lineReplaced.addLink(-1, row = 0, start = 0, end = 4)
        lineReplaced.press(column = 1)
        lineReplaced.cache.lineIds[0] = 999L
        lineReplaced.release(column = 1)
        assertTrue(lineReplaced.opened.isEmpty())

        val edited = DiscoveredOccurrenceFixture()
        edited.addLink(-1, row = 0, start = 0, end = 4)
        edited.press(column = 1)
        edited.cache.codeWords[1] = 'X'.code
        edited.release(column = 1)
        assertTrue(edited.opened.isEmpty(), "content change inside the pressed occurrence cancels")

        val outsideEdit = DiscoveredOccurrenceFixture()
        outsideEdit.addLink(-1, row = 0, start = 0, end = 4)
        outsideEdit.press(column = 1)
        outsideEdit.cache.codeWords[6] = 'Y'.code
        outsideEdit.release(column = 1)
        assertEquals(listOf(-1), outsideEdit.opened, "edits outside the occurrence remain allowed")

        val rebound = DiscoveredOccurrenceFixture()
        rebound.addLink(-1, row = 0, start = 0, end = 4)
        rebound.press(column = 1)
        rebound.binding = Any()
        rebound.release(column = 1)
        assertTrue(rebound.opened.isEmpty(), "binding identity change cancels activation")
    }

    @Test
    fun `discovered scroll follows the same absolute occurrence and rejects a different position`() {
        val f = DiscoveredScrollFixture()
        f.addOccurrence(
            -1,
            uri = "https://example.com/scroll",
            sourceRange =
                SwingHyperlinkTextRange(
                    SwingHyperlinkTextPosition(2, 0),
                    SwingHyperlinkTextPosition(2, 4),
                ),
        )
        f.addOccurrence(
            -2,
            uri = "https://example.com/scroll",
            sourceRange =
                SwingHyperlinkTextRange(
                    SwingHyperlinkTextPosition(2, 0),
                    SwingHyperlinkTextPosition(2, 4),
                ),
        )
        // top(abs) = historySize - scrollbackOffset; link lives at absolute row 2.
        f.load(historySize = 2, scrollbackOffset = 0, lineIds = longArrayOf(102L, 103L), links = arrayOf(LinkSpec(0, 0, 4, -1)))
        f.press(column = 1, row = 0)
        // Scroll back one line so the same absolute row 2 appears at viewport row 1 with a new ID.
        f.load(historySize = 2, scrollbackOffset = 1, lineIds = longArrayOf(101L, 102L), links = arrayOf(LinkSpec(1, 0, 4, -2)))
        f.release(column = 1, row = 1)
        assertEquals(listOf(-2), f.opened, "scrolling to the same occurrence location still opens")

        val different = DiscoveredScrollFixture()
        different.addOccurrence(-1, uri = "https://example.com/scroll", sourceRange = null)
        different.addOccurrence(-2, uri = "https://example.com/scroll", sourceRange = null)
        different.load(historySize = 2, scrollbackOffset = 0, lineIds = longArrayOf(102L, 103L), links = arrayOf(LinkSpec(0, 0, 4, -1)))
        different.press(column = 1, row = 0)
        // Move an equal-URL occurrence to absolute row 3; the pointer no longer hits the pressed location.
        different.load(historySize = 2, scrollbackOffset = 0, lineIds = longArrayOf(102L, 103L), links = arrayOf(LinkSpec(1, 0, 4, -2)))
        different.release(column = 1, row = 1)
        assertTrue(different.opened.isEmpty(), "another equal-URL location after scrolling must not open")
    }

    private class DiscoveredOccurrenceFixture(
        val uri: String? = "https://example.com/x",
    ) {
        val cache = TerminalRenderCache(10, 2)
        val opened = ArrayList<Int>()
        val actions = HashMap<Int, () -> Boolean>()
        val occurrences = HashMap<Int, TerminalHyperlinkOccurrence>()
        var binding: Any? = Any()
        val sourceRange =
            SwingHyperlinkTextRange(
                SwingHyperlinkTextPosition(0, 0),
                SwingHyperlinkTextPosition(0, 4),
            )
        private val host =
            FakeHyperlinkHost(
                cache,
                null,
                SwingHostServices(),
                actions,
                SwingHyperlinkActivation.DIRECT,
                occurrenceProvider = { id -> occurrences[id] },
                bindingProvider = { binding },
            )
        val controller = TerminalHyperlinkController(host)
        private val component = JButton()

        init {
            cache.lineIds[0] = 101L
            cache.lineIds[1] = 202L
            cache.lineGenerations.fill(5L)
        }

        fun addLink(
            id: Int,
            row: Int,
            start: Int,
            end: Int,
            uri: String? = this.uri,
            sourceRange: SwingHyperlinkTextRange? = this.sourceRange,
            occurrenceAction: SwingHyperlinkAction? = null,
        ) {
            val offset = cache.rowOffset(row)
            for (column in start until end) cache.hyperlinkIds[offset + column] = id
            occurrences[id] = TerminalHyperlinkOccurrence(uri = uri, action = occurrenceAction, sourceRange = sourceRange)
            actions[id] = {
                opened += id
                true
            }
        }

        fun clearLink(
            id: Int,
            row: Int,
            start: Int,
            end: Int,
        ) {
            val offset = cache.rowOffset(row)
            for (column in start until end) {
                if (cache.hyperlinkIds[offset + column] == id) cache.hyperlinkIds[offset + column] = 0
            }
            occurrences.remove(id)
            actions.remove(id)
        }

        fun updateOccurrence(
            id: Int,
            occurrence: TerminalHyperlinkOccurrence,
        ) {
            occurrences[id] = occurrence
        }

        private fun event(
            kind: Int,
            column: Int,
            row: Int,
        ) = MouseEvent(component, kind, 0L, 0, column * 10 + 1, row * 20 + 1, 1, false, MouseEvent.BUTTON1)

        fun press(
            column: Int,
            row: Int = 0,
        ): Boolean = controller.handleMousePressed(event(MouseEvent.MOUSE_PRESSED, column, row))

        fun release(
            column: Int,
            row: Int = 0,
        ): Boolean = controller.handleMouseReleased(event(MouseEvent.MOUSE_RELEASED, column, row))
    }

    private data class LinkSpec(
        val row: Int,
        val start: Int,
        val end: Int,
        val id: Int,
    )

    private class DiscoveredScrollFixture {
        val cache = TerminalRenderCache(8, 2)
        val opened = ArrayList<Int>()
        val actions = HashMap<Int, () -> Boolean>()
        val occurrences = HashMap<Int, TerminalHyperlinkOccurrence>()
        var binding: Any? = Any()
        private var generation = 0L
        private val host =
            FakeHyperlinkHost(
                cache,
                null,
                SwingHostServices(),
                actions,
                SwingHyperlinkActivation.DIRECT,
                occurrenceProvider = { id -> occurrences[id] },
                bindingProvider = { binding },
            )
        val controller = TerminalHyperlinkController(host)
        private val component = JButton()

        fun addOccurrence(
            id: Int,
            uri: String?,
            sourceRange: SwingHyperlinkTextRange?,
        ) {
            occurrences[id] = TerminalHyperlinkOccurrence(uri = uri, sourceRange = sourceRange)
            actions[id] = {
                opened += id
                true
            }
        }

        fun load(
            historySize: Int,
            scrollbackOffset: Int,
            lineIds: LongArray,
            links: Array<LinkSpec>,
        ) {
            val columns = cache.columns
            val rows = cache.rows
            val hyperlinkIds = IntArray(columns * rows)
            for (link in links) {
                val offset = link.row * columns
                for (column in link.start until link.end) hyperlinkIds[offset + column] = link.id
            }
            val frame =
                ScrollFrame(
                    columns = columns,
                    rows = rows,
                    historySize = historySize,
                    scrollbackOffset = scrollbackOffset,
                    lineIds = lineIds.copyOf(),
                    hyperlinkIds = hyperlinkIds,
                    generation = ++generation,
                )
            cache.updateFrom(
                object : TerminalRenderFrameReader {
                    override fun readRenderFrame(consumer: TerminalRenderFrameConsumer) = consumer.accept(frame)

                    override fun readRenderFrame(
                        scrollbackOffset: Int,
                        consumer: TerminalRenderFrameConsumer,
                    ) = consumer.accept(frame)

                    override fun readRenderFrame(
                        scrollbackOffset: Int,
                        viewportRows: Int,
                        consumer: TerminalRenderFrameConsumer,
                    ) = consumer.accept(frame)
                },
            )
            controller.refreshHyperlinkHover()
        }

        private fun event(
            kind: Int,
            column: Int,
            row: Int,
        ) = MouseEvent(component, kind, 0L, 0, column * 10 + 1, row * 20 + 1, 1, false, MouseEvent.BUTTON1)

        fun press(
            column: Int,
            row: Int,
        ): Boolean = controller.handleMousePressed(event(MouseEvent.MOUSE_PRESSED, column, row))

        fun release(
            column: Int,
            row: Int,
        ): Boolean = controller.handleMouseReleased(event(MouseEvent.MOUSE_RELEASED, column, row))
    }

    private class ScrollFrame(
        override val columns: Int,
        override val rows: Int,
        override val historySize: Int,
        override val scrollbackOffset: Int,
        val lineIds: LongArray,
        val hyperlinkIds: IntArray,
        private val generation: Long,
    ) : TerminalRenderFrame {
        override val frameGeneration: Long = generation
        override val structureGeneration: Long = generation
        override val historyContentGeneration: Long = 1L
        override val activeBuffer: TerminalRenderBufferKind = TerminalRenderBufferKind.PRIMARY
        override val bufferPhase: Long = 1L
        override val cursor: TerminalRenderCursor =
            TerminalRenderCursor(
                column = 0,
                row = 0,
                visible = false,
                blinking = false,
                shape = TerminalRenderCursorShape.BLOCK,
                generation = 1L,
            )

        override fun lineGeneration(row: Int): Long = 5L

        override fun lineId(row: Int): Long = lineIds[row]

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
            val sourceOffset = row * columns
            for (column in 0 until columns) {
                val destination = sourceOffset + column
                codeWords[codeOffset + column] = 'A'.code
                attrWords[attrOffset + column] = TerminalRenderAttrs.DEFAULT
                flags[flagOffset + column] = TerminalRenderCellFlags.CODEPOINT
                extraAttrWords?.set(extraAttrOffset + column, TerminalRenderExtraAttrs.DEFAULT)
                hyperlinkIds?.set(hyperlinkOffset + column, this.hyperlinkIds[sourceOffset + column])
            }
        }
    }

    private class FakeHyperlinkHost(
        override val renderCache: TerminalRenderCache,
        private val session: TerminalSession?,
        private val hostServices: SwingHostServices,
        private val discoveredActions: Map<Int, () -> Boolean> = emptyMap(),
        private val activation: SwingHyperlinkActivation = SwingHyperlinkActivation.MODIFIER,
        private val occurrenceProvider: ((Int) -> TerminalHyperlinkOccurrence?)? = null,
        private val bindingProvider: (() -> Any?)? = null,
    ) : TerminalHyperlinkHost {
        override var cursor: Cursor = Cursor.getDefaultCursor()

        override fun hyperlinkActivation(hyperlinkId: Int) = activation

        override fun hyperlinkOccurrence(hyperlinkId: Int): TerminalHyperlinkOccurrence? {
            occurrenceProvider?.let { return it(hyperlinkId) }
            if (hyperlinkId > 0) {
                return session?.hyperlinkUri(hyperlinkId)?.let { TerminalHyperlinkOccurrence(uri = it) }
            }
            return null
        }

        override fun bindingIdentity(): Any? = bindingProvider?.invoke()

        var repaints = 0
        val repaintSpans = mutableListOf<RepaintSpan>()

        override fun cellAt(
            x: Int,
            y: Int,
        ): Long {
            val col = x / 10
            val row = y / 20
            return (col.toLong() shl 32) or (row.toLong() and 0xffff_ffffL)
        }

        override fun repaintHyperlinkSpan(
            startRow: Int,
            startColumn: Int,
            endRow: Int,
            endColumn: Int,
        ) {
            repaintSpans += RepaintSpan(startRow, startColumn, endRow, endColumn)
        }

        override fun hyperlinkIdAt(
            row: Int,
            column: Int,
        ): Int = renderCache.hyperlinkIds[renderCache.rowOffset(row) + column]

        override fun isHyperlinkResolvable(hyperlinkId: Int): Boolean =
            if (hyperlinkId > 0) {
                session?.hyperlinkUri(hyperlinkId) != null
            } else {
                discoveredActions.containsKey(hyperlinkId)
            }

        override fun openHyperlink(hyperlinkId: Int): Boolean {
            if (hyperlinkId < 0) return discoveredActions[hyperlinkId]?.invoke() == true
            val uri = session?.hyperlinkUri(hyperlinkId) ?: return false
            return hostServices.hyperlinkHandler.openHyperlink(uri)
        }
    }

    private class FakeFrameReader : TerminalRenderFrameReader {
        override fun readRenderFrame(consumer: TerminalRenderFrameConsumer) = Unit

        override fun readRenderFrame(
            scrollbackOffset: Int,
            consumer: TerminalRenderFrameConsumer,
        ) = Unit

        override fun readRenderFrame(
            scrollbackOffset: Int,
            viewportRows: Int,
            consumer: TerminalRenderFrameConsumer,
        ) = Unit
    }

    private object NoOpConnector : TerminalConnector {
        override fun start(listener: TerminalConnectorListener) = Unit

        override fun write(
            bytes: ByteArray,
            offset: Int,
            length: Int,
        ) = Unit

        override fun resize(
            columns: Int,
            rows: Int,
        ) = Unit

        override fun close() = Unit
    }

    private object NoOpParser : TerminalOutputParser {
        override fun accept(
            bytes: ByteArray,
            offset: Int,
            length: Int,
        ) = Unit

        override fun acceptByte(byteValue: Int) = Unit

        override fun endOfInput() = Unit

        override fun reset() = Unit
    }

    private object NoOpInputEncoder : TerminalInputEncoder {
        override fun setInputPolicy(policy: io.github.ketraterm.input.policy.TerminalInputPolicy) = Unit

        override fun encodeKey(event: TerminalKeyEvent) = Unit

        override fun encodePaste(event: TerminalPasteEvent) = Unit

        override fun encodeFocus(event: TerminalFocusEvent) = Unit

        override fun encodeMouse(event: TerminalMouseEvent) = Unit
    }

    private class Osc8PipelineFixture(
        width: Int,
        height: Int,
        maxHistory: Int = 16,
        hostPolicy: HostPolicy = HostPolicy(),
        hyperlinkHandler: TerminalHyperlinkHandler = TerminalHyperlinkHandler.NONE,
    ) : AutoCloseable {
        val terminal = TerminalBuffers.create(width = width, height = height, maxHistory = maxHistory)
        val session = TerminalSession.create(terminal = terminal, connector = NoOpConnector, hostPolicy = hostPolicy)
        val cache = TerminalRenderCache(width, height)
        val host =
            FakeHyperlinkHost(
                cache,
                session,
                SwingHostServices.create { draft ->
                    draft.hyperlinkHandler = hyperlinkHandler
                },
            )
        val controller = TerminalHyperlinkController(host)
        private val component = JButton()

        fun accept(text: String) = accept(text.encodeToByteArray())

        fun accept(
            bytes: ByteArray,
            chunkSize: Int = Int.MAX_VALUE,
        ) {
            var offset = 0
            while (offset < bytes.size) {
                val length = minOf(chunkSize, bytes.size - offset)
                session.onBytes(bytes, offset, length)
                offset += length
            }
        }

        fun refresh(
            scrollbackOffset: Int = 0,
            viewportRows: Int = 0,
        ) {
            cache.updateFrom(session, scrollbackOffset, viewportRows)
        }

        fun press(
            column: Int = 0,
            row: Int = 0,
        ): Boolean = controller.handleMousePressed(primaryButtonEvent(MouseEvent.MOUSE_PRESSED, column, row))

        fun release(
            column: Int = 0,
            row: Int = 0,
        ): Boolean = controller.handleMouseReleased(primaryButtonEvent(MouseEvent.MOUSE_RELEASED, column, row))

        private fun primaryButtonEvent(
            kind: Int,
            column: Int,
            row: Int,
        ) = MouseEvent(
            component,
            kind,
            0L,
            hyperlinkNavigationModifierMask,
            column * CELL_WIDTH + CELL_WIDTH / 2,
            row * CELL_HEIGHT + CELL_HEIGHT / 2,
            1,
            false,
            MouseEvent.BUTTON1,
        )

        fun hover(
            column: Int,
            row: Int,
            activationHover: Boolean = false,
        ) {
            val modifiers = if (activationHover) hyperlinkNavigationModifierMask else 0
            controller.handleMouseMoved(
                MouseEvent(
                    component,
                    MouseEvent.MOUSE_MOVED,
                    System.currentTimeMillis(),
                    modifiers,
                    column * CELL_WIDTH + CELL_WIDTH / 2,
                    row * CELL_HEIGHT + CELL_HEIGHT / 2,
                    0,
                    false,
                ),
            )
        }

        fun assertHoverSpan(
            hyperlinkId: Int,
            startRow: Int,
            startColumn: Int,
            endRow: Int,
            endColumn: Int,
        ) {
            assertEquals(hyperlinkId, controller.hoveredHyperlinkId)
            assertEquals(startRow, controller.segmentRow(0))
            assertEquals(startColumn, controller.segmentStartColumn(0))
            assertEquals(endRow, controller.segmentRow(controller.hoveredSegmentCount - 1))
            assertEquals(endColumn, controller.segmentEndColumn(controller.hoveredSegmentCount - 1))
            assertEquals(endRow - startRow + 1, controller.hoveredSegmentCount)
            for (index in 0 until controller.hoveredSegmentCount) {
                assertEquals(startRow + index, controller.segmentRow(index))
                assertEquals(if (index == 0) startColumn else 0, controller.segmentStartColumn(index))
                assertEquals(
                    if (index ==
                        controller.hoveredSegmentCount - 1
                    ) {
                        endColumn
                    } else {
                        cache.columns
                    },
                    controller.segmentEndColumn(index),
                )
            }
        }

        fun assertNoHover() {
            assertEquals(0, controller.hoveredHyperlinkId)
            assertEquals(Cursor.getDefaultCursor(), host.cursor)
        }

        override fun close() {
            session.close()
        }
    }

    @Test
    fun `hover over cell without hyperlink keeps default cursor`() {
        val cache = TerminalRenderCache(10, 10)
        val host = FakeHyperlinkHost(cache, null, SwingHostServices())
        val controller = TerminalHyperlinkController(host)

        val button = JButton()
        val event = MouseEvent(button, MouseEvent.MOUSE_MOVED, System.currentTimeMillis(), 0, 15, 25, 0, false)
        controller.handleMouseMoved(event)

        assertEquals(0, controller.hoveredHyperlinkId)
        assertEquals(Cursor.getDefaultCursor(), host.cursor)
    }

    @Test
    fun `resolved OSC8 hover uses hand cursor only with activation modifier`() {
        val cache =
            TerminalRenderCache(10, 10).apply {
                hyperlinkIds[rowOffset(1) + 1] = 5
            }
        val terminal = TerminalBuffers.create(width = 10, height = 10, maxHistory = 5)
        val session =
            TerminalSession(
                terminal = terminal,
                renderPublisher = TerminalRenderPublisher(10, 10),
                renderReader = FakeFrameReader(),
                responseReader = terminal,
                connector = NoOpConnector,
                parser = NoOpParser,
                inputEncoderFactory = { _, _, _ -> object : TerminalInputEncoder by NoOpInputEncoder {} },
                hyperlinkResolver = { id -> if (id == 5) "https://example.com" else null },
            )
        val host = FakeHyperlinkHost(cache, session, SwingHostServices())
        val controller = TerminalHyperlinkController(host)

        val button = JButton()
        val event = MouseEvent(button, MouseEvent.MOUSE_MOVED, System.currentTimeMillis(), 0, 15, 25, 0, false)
        controller.handleMouseMoved(event)

        assertEquals(5, controller.hoveredHyperlinkId)
        assertEquals(1, controller.segmentRow(0))
        assertEquals(1, controller.segmentStartColumn(0))
        assertEquals(1, controller.segmentRow(controller.hoveredSegmentCount - 1))
        assertEquals(2, controller.segmentEndColumn(controller.hoveredSegmentCount - 1))
        assertEquals(Cursor.getDefaultCursor(), host.cursor)
        controller.updateHyperlinkActivationHover(true)
        assertEquals(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR), host.cursor)
        controller.updateHyperlinkActivationHover(false)
        assertEquals(Cursor.getDefaultCursor(), host.cursor)
    }

    @Test
    fun `mouseExited clears hover state and resets cursor`() {
        val cache =
            TerminalRenderCache(10, 10).apply {
                hyperlinkIds[rowOffset(1) + 1] = 5
            }
        val terminal = TerminalBuffers.create(width = 10, height = 10, maxHistory = 5)
        val session =
            TerminalSession(
                terminal = terminal,
                renderPublisher = TerminalRenderPublisher(10, 10),
                renderReader = FakeFrameReader(),
                responseReader = terminal,
                connector = NoOpConnector,
                parser = NoOpParser,
                inputEncoderFactory = { _, _, _ -> object : TerminalInputEncoder by NoOpInputEncoder {} },
                hyperlinkResolver = { id -> if (id == 5) "https://example.com" else null },
            )
        val host = FakeHyperlinkHost(cache, session, SwingHostServices())
        val controller = TerminalHyperlinkController(host)

        val button = JButton()
        val moveEvent = MouseEvent(button, MouseEvent.MOUSE_MOVED, System.currentTimeMillis(), 0, 15, 25, 0, false)
        controller.handleMouseMoved(moveEvent)
        assertEquals(5, controller.hoveredHyperlinkId)

        controller.handleMouseExited()
        assertEquals(0, controller.hoveredHyperlinkId)
        assertEquals(Cursor.getDefaultCursor(), host.cursor)
    }

    @Test
    fun `hover over repeated same id isolates separated occurrences on one row`() {
        val cache =
            TerminalRenderCache(6, 2).apply {
                hyperlinkIds[rowOffset(1) + 1] = 5
                hyperlinkIds[rowOffset(1) + 2] = 5
                hyperlinkIds[rowOffset(1) + 4] = 5
            }
        val terminal = TerminalBuffers.create(width = 6, height = 2, maxHistory = 5)
        val session =
            TerminalSession(
                terminal = terminal,
                renderPublisher = TerminalRenderPublisher(6, 2),
                renderReader = FakeFrameReader(),
                responseReader = terminal,
                connector = NoOpConnector,
                parser = NoOpParser,
                inputEncoderFactory = { _, _, _ -> object : TerminalInputEncoder by NoOpInputEncoder {} },
                hyperlinkResolver = { id -> if (id == 5) "https://example.com" else null },
            )
        val host = FakeHyperlinkHost(cache, session, SwingHostServices())
        val controller = TerminalHyperlinkController(host)

        val button = JButton()
        val event = MouseEvent(button, MouseEvent.MOUSE_MOVED, System.currentTimeMillis(), 0, 15, 25, 0, false)
        controller.handleMouseMoved(event)

        assertEquals(5, controller.hoveredHyperlinkId)
        assertEquals(1, controller.segmentRow(0))
        assertEquals(1, controller.segmentStartColumn(0))
        assertEquals(1, controller.segmentRow(controller.hoveredSegmentCount - 1))
        assertEquals(3, controller.segmentEndColumn(controller.hoveredSegmentCount - 1))
        assertEquals(1, controller.hoveredSegmentCount)
        controller.handleMouseMoved(MouseEvent(button, MouseEvent.MOUSE_MOVED, 0L, 0, 45, 25, 0, false))
        assertEquals(1, controller.hoveredSegmentCount)
        assertEquals(4, controller.segmentStartColumn(0))
        assertEquals(5, controller.segmentEndColumn(0))
    }

    @Test
    fun `hover over soft-wrapped link tracks the full wrapped contiguous span`() {
        val cache =
            TerminalRenderCache(3, 2).apply {
                hyperlinkIds[rowOffset(0) + 1] = 5
                hyperlinkIds[rowOffset(0) + 2] = 5
                hyperlinkIds[rowOffset(1)] = 5
                hyperlinkIds[rowOffset(1) + 1] = 5
                lineWrapped[0] = true
            }
        val terminal = TerminalBuffers.create(width = 3, height = 2, maxHistory = 5)
        val session =
            TerminalSession(
                terminal = terminal,
                renderPublisher = TerminalRenderPublisher(3, 2),
                renderReader = FakeFrameReader(),
                responseReader = terminal,
                connector = NoOpConnector,
                parser = NoOpParser,
                inputEncoderFactory = { _, _, _ -> object : TerminalInputEncoder by NoOpInputEncoder {} },
                hyperlinkResolver = { id -> if (id == 5) "https://example.com" else null },
            )
        val host = FakeHyperlinkHost(cache, session, SwingHostServices())
        val controller = TerminalHyperlinkController(host)

        val button = JButton()
        val event = MouseEvent(button, MouseEvent.MOUSE_MOVED, System.currentTimeMillis(), 0, 5, 25, 0, false)
        controller.handleMouseMoved(event)

        assertEquals(5, controller.hoveredHyperlinkId)
        assertEquals(0, controller.segmentRow(0))
        assertEquals(1, controller.segmentStartColumn(0))
        assertEquals(1, controller.segmentRow(controller.hoveredSegmentCount - 1))
        assertEquals(2, controller.segmentEndColumn(controller.hoveredSegmentCount - 1))
    }

    @Test
    fun `hover state repaints only old and new hyperlink spans`() {
        val cache =
            TerminalRenderCache(6, 2).apply {
                hyperlinkIds[rowOffset(1) + 1] = 5
                hyperlinkIds[rowOffset(1) + 2] = 5
                hyperlinkIds[rowOffset(1) + 4] = 5
            }
        val terminal = TerminalBuffers.create(width = 6, height = 2, maxHistory = 5)
        val session =
            TerminalSession(
                terminal = terminal,
                renderPublisher = TerminalRenderPublisher(6, 2),
                renderReader = FakeFrameReader(),
                responseReader = terminal,
                connector = NoOpConnector,
                parser = NoOpParser,
                inputEncoderFactory = { _, _, _ -> object : TerminalInputEncoder by NoOpInputEncoder {} },
                hyperlinkResolver = { id -> if (id == 5) "https://example.com" else null },
            )
        val host = FakeHyperlinkHost(cache, session, SwingHostServices())
        val controller = TerminalHyperlinkController(host)
        val button = JButton()

        controller.handleMouseMoved(MouseEvent(button, MouseEvent.MOUSE_MOVED, System.currentTimeMillis(), 0, 15, 25, 0, false))
        assertEquals(listOf(RepaintSpan(1, 1, 1, 3)), host.repaintSpans)
        assertEquals(0, host.repaints)

        controller.updateHyperlinkActivationHover(true)
        assertEquals(List(2) { RepaintSpan(1, 1, 1, 3) }, host.repaintSpans)
        assertEquals(0, host.repaints)

        controller.handleMouseMoved(MouseEvent(button, MouseEvent.MOUSE_MOVED, System.currentTimeMillis(), 0, 45, 25, 0, false))
        assertEquals(
            List(3) { RepaintSpan(1, 1, 1, 3) } + RepaintSpan(1, 4, 1, 5),
            host.repaintSpans,
        )
        assertEquals(0, host.repaints)
    }

    @Test
    fun `real OSC8 repeated anonymous links produce independent UI hover spans`() {
        Osc8PipelineFixture(width = 8, height = 2).use { f ->
            f.accept(osc8("https://example.com/a", "AA") + " " + osc8("https://example.com/a", "BB"))
            f.refresh()

            f.hover(column = 0, row = 0)
            f.assertHoverSpan(hyperlinkId = 1, startRow = 0, startColumn = 0, endRow = 0, endColumn = 2)

            f.hover(column = 3, row = 0)
            f.assertHoverSpan(hyperlinkId = 2, startRow = 0, startColumn = 3, endRow = 0, endColumn = 5)
        }
    }

    @Test
    fun `real OSC8 span includes wide cells and grapheme clusters`() {
        Osc8PipelineFixture(width = 8, height = 2).use { f ->
            f.accept(osc8("https://example.com/unicode", "\u4E2De\u0301Z"))
            f.refresh()

            assertEquals("e\u0301", f.cache.clusterText(row = 0, column = 2))
            f.hover(column = 1, row = 0)
            f.assertHoverSpan(hyperlinkId = 1, startRow = 0, startColumn = 0, endRow = 0, endColumn = 4)
        }
    }

    @Test
    fun `real OSC8 span excludes erased and partially overwritten cells`() {
        Osc8PipelineFixture(width = 6, height = 2).use { f ->
            f.accept(osc8("https://example.com/edit", "ABCD") + "\u001B[1;3H\u001B[K\u001B[1;2Hx")
            f.refresh()

            f.hover(column = 0, row = 0)
            f.assertHoverSpan(hyperlinkId = 1, startRow = 0, startColumn = 0, endRow = 0, endColumn = 1)

            f.hover(column = 1, row = 0)
            f.assertNoHover()
        }
    }

    @Test
    fun `real OSC8 links in scrollback resolve through render cache viewport`() {
        Osc8PipelineFixture(width = 8, height = 2, maxHistory = 8).use { f ->
            f.accept(osc8("https://example.com/history", "SC") + "\r\nplain\r\nbottom")
            f.refresh(scrollbackOffset = 1)

            assertEquals(1, f.cache.historySize)
            f.hover(column = 0, row = 0)
            f.assertHoverSpan(hyperlinkId = 1, startRow = 0, startColumn = 0, endRow = 0, endColumn = 2)
        }
    }

    @Test
    fun `real OSC8 alternate buffer links are resolved from active alternate frame`() {
        Osc8PipelineFixture(width = 6, height = 2).use { f ->
            f.accept(osc8("https://example.com/primary", "P") + "\u001B[?1049h" + osc8("https://example.com/alt", "A"))
            f.refresh()

            f.hover(column = 0, row = 0)
            f.assertHoverSpan(hyperlinkId = 2, startRow = 0, startColumn = 0, endRow = 0, endColumn = 1)
        }
    }

    @Test
    fun `real OSC8 wrapped link remains one span after resize reflow`() {
        Osc8PipelineFixture(width = 6, height = 2, maxHistory = 8).use { f ->
            f.accept(osc8("https://example.com/reflow", "abcdefg"))
            f.session.resize(columns = 3, rows = 3)
            f.refresh()

            f.hover(column = 1, row = 1)
            f.assertHoverSpan(hyperlinkId = 1, startRow = 0, startColumn = 0, endRow = 2, endColumn = 1)
        }
    }

    @Test
    fun `real OSC8 bidi row keeps logical hover span bounds`() {
        Osc8PipelineFixture(width = 6, height = 2).use { f ->
            f.accept(osc8("https://example.com/bidi", "\u05D0\u05D1"))
            f.refresh()

            f.hover(column = 0, row = 0)
            f.assertHoverSpan(hyperlinkId = 1, startRow = 0, startColumn = 0, endRow = 0, endColumn = 2)
        }
    }

    @Test
    fun `real OSC8 evicted hyperlink id is not hoverable even when cells still carry the id`() {
        Osc8PipelineFixture(width = 4, height = 2, hostPolicy = HostPolicy(maxHyperlinkEntries = 1)).use { f ->
            f.accept(osc8("https://example.com/old", "A") + osc8("https://example.com/new", "B"))
            f.refresh()

            f.hover(column = 0, row = 0)
            f.assertNoHover()

            f.hover(column = 1, row = 0)
            f.assertHoverSpan(hyperlinkId = 2, startRow = 0, startColumn = 1, endRow = 0, endColumn = 2)
        }
    }

    @Test
    fun `real OSC8 link crossing viewport boundary is clamped to visible cache rows`() {
        Osc8PipelineFixture(width = 3, height = 2, maxHistory = 4).use { f ->
            f.accept(osc8("https://example.com/boundary", "abcdef"))
            f.refresh(scrollbackOffset = 0, viewportRows = 1)

            f.hover(column = 0, row = 0)
            f.assertHoverSpan(hyperlinkId = 1, startRow = 0, startColumn = 0, endRow = 0, endColumn = 3)
        }
    }

    @Test
    fun `ctrl click on resolved hyperlink invokes hyperlink handler`() {
        val cache =
            TerminalRenderCache(10, 10).apply {
                hyperlinkIds[rowOffset(1) + 1] = 5
            }
        val terminal = TerminalBuffers.create(width = 10, height = 10, maxHistory = 5)
        val session =
            TerminalSession(
                terminal = terminal,
                renderPublisher = TerminalRenderPublisher(10, 10),
                renderReader = FakeFrameReader(),
                responseReader = terminal,
                connector = NoOpConnector,
                parser = NoOpParser,
                inputEncoderFactory = { _, _, _ -> object : TerminalInputEncoder by NoOpInputEncoder {} },
                hyperlinkResolver = { id -> if (id == 5) "https://example.com" else null },
            )
        val openedUri = AtomicReference<String?>()
        val handler =
            TerminalHyperlinkHandler { uri ->
                openedUri.set(uri)
                true
            }
        val host =
            FakeHyperlinkHost(
                cache,
                session,
                SwingHostServices.create { draft ->
                    draft.hyperlinkHandler = handler
                },
            )
        val controller = TerminalHyperlinkController(host)

        val button = JButton()
        val clickEvent =
            MouseEvent(
                button,
                MouseEvent.MOUSE_PRESSED,
                System.currentTimeMillis(),
                InputEvent.BUTTON1_DOWN_MASK or hyperlinkNavigationModifierMask,
                15,
                25,
                1,
                false,
                MouseEvent.BUTTON1,
            )
        assertTrue(controller.handleMousePressed(clickEvent))
        val release =
            MouseEvent(
                button,
                MouseEvent.MOUSE_RELEASED,
                0L,
                hyperlinkNavigationModifierMask,
                clickEvent.x,
                clickEvent.y,
                1,
                false,
                MouseEvent.BUTTON1,
            )
        val consumed = controller.handleMouseReleased(release)

        assertTrue(consumed)
        assertEquals("https://example.com", openedUri.get())
    }

    @Test
    fun `ctrl click on discovered hyperlink invokes discovered action`() {
        val cache =
            TerminalRenderCache(10, 10).apply {
                hyperlinkIds[rowOffset(1) + 1] = -1
            }
        val opened = AtomicBoolean(false)
        val host =
            FakeHyperlinkHost(
                renderCache = cache,
                session = null,
                hostServices = SwingHostServices(),
                discoveredActions =
                    mapOf(
                        -1 to {
                            opened.set(true)
                            true
                        },
                    ),
            )
        val controller = TerminalHyperlinkController(host)

        val button = JButton()
        val clickEvent =
            MouseEvent(
                button,
                MouseEvent.MOUSE_PRESSED,
                System.currentTimeMillis(),
                InputEvent.BUTTON1_DOWN_MASK or hyperlinkNavigationModifierMask,
                15,
                25,
                1,
                false,
                MouseEvent.BUTTON1,
            )
        assertTrue(controller.handleMousePressed(clickEvent))
        val release =
            MouseEvent(
                button,
                MouseEvent.MOUSE_RELEASED,
                0L,
                hyperlinkNavigationModifierMask,
                clickEvent.x,
                clickEvent.y,
                1,
                false,
                MouseEvent.BUTTON1,
            )
        val consumed = controller.handleMouseReleased(release)

        assertTrue(consumed)
        assertTrue(opened.get())
    }

    @Test
    fun `direct link opens only on unchanged release and drag cancels activation`() {
        val cache = TerminalRenderCache(4, 1)
        cache.hyperlinkIds[0] = -1
        cache.hyperlinkIds[1] = -2
        val opened = ArrayList<Int>()
        val host =
            FakeHyperlinkHost(
                cache,
                null,
                SwingHostServices(),
                mapOf(-1 to { opened.add(-1) }, -2 to { opened.add(-2) }),
                SwingHyperlinkActivation.DIRECT,
            )
        val controller = TerminalHyperlinkController(host)
        val component = JButton()

        fun mouse(
            kind: Int,
            column: Int = 0,
        ) = MouseEvent(component, kind, 0L, 0, column * 10 + 1, 1, 1, false, MouseEvent.BUTTON1)
        assertTrue(controller.handleMousePressed(mouse(MouseEvent.MOUSE_PRESSED)), "DIRECT unmodified press takes over")
        assertTrue(opened.isEmpty(), "Press must not navigate")
        assertTrue(controller.handleMouseReleased(mouse(MouseEvent.MOUSE_RELEASED)))
        assertEquals(listOf(-1), opened)
        controller.handleMousePressed(mouse(MouseEvent.MOUSE_PRESSED))
        controller.handleMouseDragged()
        assertFalse(controller.handleMouseReleased(mouse(MouseEvent.MOUSE_RELEASED)))
        controller.handleMousePressed(mouse(MouseEvent.MOUSE_PRESSED))
        assertFalse(controller.handleMouseReleased(mouse(MouseEvent.MOUSE_RELEASED, 1)))
        controller.handleMousePressed(mouse(MouseEvent.MOUSE_PRESSED))
        cache.hyperlinkIds[0] = -2
        assertFalse(controller.handleMouseReleased(mouse(MouseEvent.MOUSE_RELEASED)))
        assertEquals(listOf(-1), opened)
    }

    @Test
    fun `button event modifiers reconcile implicit hover without prior key or move events`() {
        SwingUtilities.invokeAndWait {
            val cache = TerminalRenderCache(4, 1)
            cache.hyperlinkIds[0] = -1
            val host =
                FakeHyperlinkHost(
                    cache,
                    null,
                    SwingHostServices(),
                    mapOf(-1 to { error("Released modifier must cancel navigation") }),
                )
            val controller = TerminalHyperlinkController(host)
            val component = JButton()
            val press =
                MouseEvent(component, MouseEvent.MOUSE_PRESSED, 0L, hyperlinkNavigationModifierMask, 1, 1, 1, false, MouseEvent.BUTTON1)
            val release = MouseEvent(component, MouseEvent.MOUSE_RELEASED, 0L, 0, 1, 1, 1, false, MouseEvent.BUTTON1)

            assertTrue(controller.handleMousePressed(press))
            assertTrue(controller.hyperlinkActivationHover)
            assertEquals(Cursor.HAND_CURSOR, host.cursor.type)
            assertFalse(controller.handleMouseReleased(release))
            assertFalse(controller.hyperlinkActivationHover)
            assertEquals(Cursor.DEFAULT_CURSOR, host.cursor.type)

            controller.updateHyperlinkActivationHover(true)
            assertEquals(Cursor.HAND_CURSOR, host.cursor.type)
            val unmodifiedPress = MouseEvent(component, MouseEvent.MOUSE_PRESSED, 0L, 0, 1, 1, 1, false, MouseEvent.BUTTON1)
            assertFalse(controller.handleMousePressed(unmodifiedPress))
            assertFalse(controller.hyperlinkActivationHover, "A rejected press must still replace stale modifier state")
            assertEquals(Cursor.DEFAULT_CURSOR, host.cursor.type)
        }
    }

    @Test
    fun `implicit link requires navigation modifier for cursor and release`() {
        val cache = TerminalRenderCache(4, 1)
        cache.hyperlinkIds[0] = -1
        var opened = 0
        val host =
            FakeHyperlinkHost(
                cache,
                null,
                SwingHostServices(),
                mapOf(
                    -1 to {
                        opened++
                        true
                    },
                ),
            )
        val controller = TerminalHyperlinkController(host)
        val component = JButton()
        controller.handleMouseMoved(MouseEvent(component, MouseEvent.MOUSE_MOVED, 0L, 0, 1, 1, 0, false))
        assertEquals(Cursor.DEFAULT_CURSOR, host.cursor.type)
        controller.updateHyperlinkActivationHover(true)
        assertEquals(Cursor.HAND_CURSOR, host.cursor.type)
        controller.updateHyperlinkActivationHover(false)
        assertEquals(Cursor.DEFAULT_CURSOR, host.cursor.type)

        fun mouse(
            kind: Int,
            modifiers: Int,
        ) = MouseEvent(component, kind, 0L, modifiers, 1, 1, 1, false, MouseEvent.BUTTON1)
        assertFalse(controller.handleMousePressed(mouse(MouseEvent.MOUSE_PRESSED, 0)))
        assertFalse(controller.handleMouseReleased(mouse(MouseEvent.MOUSE_RELEASED, hyperlinkNavigationModifierMask)))
        assertTrue(controller.handleMousePressed(mouse(MouseEvent.MOUSE_PRESSED, hyperlinkNavigationModifierMask)))
        assertFalse(controller.handleMouseReleased(mouse(MouseEvent.MOUSE_RELEASED, 0)))
        assertTrue(controller.handleMousePressed(mouse(MouseEvent.MOUSE_PRESSED, hyperlinkNavigationModifierMask)))
        assertTrue(controller.handleMouseReleased(mouse(MouseEvent.MOUSE_RELEASED, hyperlinkNavigationModifierMask)))
        assertEquals(1, opened)
    }

    @Test
    fun `concealed cells cannot hover activate or expose a context target`() {
        val cache = TerminalRenderCache(4, 1)
        cache.hyperlinkIds.fill(-1)
        cache.attrWords[0] =
            io.github.ketraterm.render.api.TerminalRenderAttrs
                .pack(invisible = true)
        val host = FakeHyperlinkHost(cache, null, SwingHostServices(), mapOf(-1 to { error("Concealed link opened") }))
        val controller = TerminalHyperlinkController(host)
        val component = JButton()
        val event = MouseEvent(component, MouseEvent.MOUSE_PRESSED, 0L, hyperlinkNavigationModifierMask, 1, 1, 1, false, MouseEvent.BUTTON1)
        assertEquals(0, controller.hyperlinkIdAt(event))
        assertFalse(controller.handleMousePressed(event))
        controller.updatePointerPosition(1, 1)
        assertEquals(0, controller.hoveredHyperlinkId)
        controller.updatePointerPosition(11, 1)
        assertEquals(-1, controller.hoveredHyperlinkId)
        assertEquals(1, controller.segmentStartColumn(0), "Concealed cells must not enter the visible hover group")
    }

    companion object {
        private const val CELL_WIDTH = 10
        private const val CELL_HEIGHT = 20

        private fun osc8(
            uri: String,
            text: String,
            id: String? = null,
        ): String = osc8Open(uri, id) + text + OSC8_CLOSE

        private fun osc8Open(
            uri: String,
            id: String?,
        ): String {
            val params = if (id == null) "" else "id=$id"
            return "\u001B]8;$params;$uri\u0007"
        }

        private const val OSC8_CLOSE = "\u001B]8;;\u0007"
    }
}
