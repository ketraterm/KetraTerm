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
package io.github.ketraterm.ui.swing.input

import io.github.ketraterm.core.api.TerminalModeBits
import io.github.ketraterm.input.api.TerminalInputEncoder
import io.github.ketraterm.input.event.*
import io.github.ketraterm.protocol.MouseTrackingMode
import io.github.ketraterm.render.api.*
import io.github.ketraterm.render.cache.TerminalRenderCache
import io.github.ketraterm.ui.swing.settings.SwingMetrics
import io.github.ketraterm.ui.swing.settings.SwingPadding
import io.github.ketraterm.ui.swing.settings.SwingSettings
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.awt.Canvas
import java.awt.event.InputEvent
import java.awt.event.MouseEvent
import java.awt.event.MouseWheelEvent

class SwingTerminalMouseControllerTest {
    private val source = Canvas()

    @Test
    fun `press routing reads modes after the focus callback`() {
        val host = RecordingMouseHost(mouseTrackingMode = MouseTrackingMode.NORMAL, session = RecordingInputEncoder())
        val focusHost =
            object : SwingTerminalMouseHost by host {
                override fun requestFocusInWindow(): Boolean {
                    host.shiftMouseCapture = true
                    return true
                }
            }
        val controller = SwingTerminalMouseController(focusHost)
        controller.mouseListener.mousePressed(
            mousePressed(MouseEvent.BUTTON1, InputEvent.BUTTON1_DOWN_MASK or InputEvent.SHIFT_DOWN_MASK),
        )
        assertEquals(TerminalMouseEventType.PRESS, host.mouseReports.single().type)
        assertEquals(0, host.selectionPressCount)
        assertEquals(1, host.modeSnapshotReads)
    }

    @Test
    fun `application Shift capture routes mouse modifiers and preserves host reporting denial`() {
        val host = RecordingMouseHost(mouseTrackingMode = MouseTrackingMode.NORMAL, session = RecordingInputEncoder())
        host.shiftMouseCapture = true
        val controller = SwingTerminalMouseController(host)
        val modifiers = InputEvent.BUTTON2_DOWN_MASK or InputEvent.SHIFT_DOWN_MASK
        controller.mouseListener.mousePressed(mousePressed(MouseEvent.BUTTON2, modifiers))
        assertEquals(1, host.modeSnapshotReads)
        assertEquals(TerminalModifiers.SHIFT, host.mouseReports.single().modifiers)
        assertEquals(0, host.pasteCount)
        controller.resetInput()
        host.settings =
            host.settings.copy {
                it.mouseReportingEnabled = false
                it.middleClickPaste = true
            }
        controller.mouseListener.mousePressed(mousePressed(MouseEvent.BUTTON2, modifiers))
        assertEquals(1, host.mouseReports.size)
        assertEquals(1, host.pasteCount)
    }

    @Test
    fun `Shift capture changes take effect at the next gesture`() {
        val host = RecordingMouseHost(mouseTrackingMode = MouseTrackingMode.NORMAL)
        val controller = SwingTerminalMouseController(host)
        val modifiers = InputEvent.BUTTON1_DOWN_MASK or InputEvent.SHIFT_DOWN_MASK
        controller.mouseListener.mousePressed(mousePressed(MouseEvent.BUTTON1, modifiers))
        host.shiftMouseCapture = true
        controller.mouseMotionListener.mouseDragged(mouseDragged())
        controller.mouseListener.mouseReleased(mouseReleased())
        assertEquals(0, host.mouseReports.size)
        assertEquals(1, host.selectionPressCount)
        assertEquals(1, host.selectionDragCount)
        assertEquals(1, host.selectionReleaseCount)
        controller.mouseListener.mousePressed(mousePressed(MouseEvent.BUTTON1, modifiers))
        host.shiftMouseCapture = false
        controller.mouseListener.mouseReleased(mouseReleased())
        assertEquals(listOf(TerminalMouseEventType.PRESS, TerminalMouseEventType.RELEASE), host.mouseReports.map { it.type })
    }

    @Test
    fun `application alternate scroll changes discard fractions and respect host policy`() {
        val encoder = RecordingInputEncoder()
        val host = RecordingMouseHost(session = encoder)
        host.renderCache.updateFrom(
            FakeFrameReader(FakeFrame(historySize = 0, rows = 24, activeBuffer = TerminalRenderBufferKind.ALTERNATE)),
        )
        val controller = SwingTerminalMouseController(host)
        val quarterRow = -1.0 / 12.0 // The event fixture scrolls three rows per wheel rotation.
        controller.wheelListener.mouseWheelMoved(mouseWheel(quarterRow))
        host.alternateScrollEnabled = false
        controller.wheelListener.mouseWheelMoved(mouseWheel(quarterRow))
        assertEquals(1, host.scrollCount)
        host.alternateScrollEnabled = true
        controller.wheelListener.mouseWheelMoved(mouseWheel(quarterRow))
        assertTrue(encoder.encodedKeys.isEmpty())
        repeat(3) { controller.wheelListener.mouseWheelMoved(mouseWheel(quarterRow)) }
        assertEquals(1, encoder.encodedKeys.size)
        host.settings = host.settings.copy { it.alternateScreenWheelToArrowEnabled = false }
        controller.wheelListener.mouseWheelMoved(mouseWheel(-1.0))
        assertEquals(1, encoder.encodedKeys.size)
        assertEquals(2, host.scrollCount)
    }

    @Test
    fun `Shift capture keeps wheel reports ahead of alternate scrolling`() {
        val encoder = RecordingInputEncoder()
        val host = RecordingMouseHost(mouseTrackingMode = MouseTrackingMode.NORMAL, session = encoder)
        host.shiftMouseCapture = true
        host.renderCache.updateFrom(
            FakeFrameReader(FakeFrame(historySize = 0, rows = 24, activeBuffer = TerminalRenderBufferKind.ALTERNATE)),
        )
        val controller = SwingTerminalMouseController(host)
        controller.wheelListener.mouseWheelMoved(mouseWheel(-1.0, InputEvent.SHIFT_DOWN_MASK))
        assertEquals(TerminalMouseEventType.WHEEL, host.mouseReports.single().type)
        assertEquals(TerminalModifiers.SHIFT, host.mouseReports.single().modifiers)
        assertTrue(encoder.encodedKeys.isEmpty())
        assertEquals(1, host.modeSnapshotReads)
    }

    @Test
    fun `reporting changes take effect after a complete gesture`() {
        val host = RecordingMouseHost(mouseTrackingMode = MouseTrackingMode.NORMAL)
        val controller = SwingTerminalMouseController(host)
        controller.mouseListener.mousePressed(mousePressed(MouseEvent.BUTTON1, InputEvent.BUTTON1_DOWN_MASK))
        host.settings = host.settings.copy { it.mouseReportingEnabled = false }
        controller.mouseListener.mouseReleased(mouseReleased())
        assertEquals(listOf(TerminalMouseEventType.PRESS, TerminalMouseEventType.RELEASE), host.mouseReports.map { it.type })
        controller.mouseListener.mousePressed(mousePressed(MouseEvent.BUTTON1, InputEvent.BUTTON1_DOWN_MASK))
        host.settings = host.settings.copy { it.mouseReportingEnabled = true }
        controller.mouseMotionListener.mouseDragged(mouseDragged())
        controller.mouseListener.mouseReleased(mouseReleased())
        assertEquals(2, host.mouseReports.size)
        assertEquals(1, host.selectionPressCount)
        assertEquals(1, host.selectionDragCount)
        assertEquals(1, host.selectionReleaseCount)
    }

    @Test
    fun `middle paste uses local routing and occurs once per press`() {
        val host = RecordingMouseHost(session = RecordingInputEncoder())
        host.settings = host.settings.copy { it.middleClickPaste = true }
        val controller = SwingTerminalMouseController(host)
        val press = mousePressed(MouseEvent.BUTTON2, InputEvent.BUTTON2_DOWN_MASK)
        controller.mouseListener.mousePressed(press)
        controller.mouseListener.mouseReleased(MouseEvent(source, MouseEvent.MOUSE_RELEASED, 0, 0, 20, 30, 1, false, MouseEvent.BUTTON2))
        assertTrue(press.isConsumed)
        assertEquals(1, host.pasteCount)
        assertEquals(0, host.selectionPressCount)
        host.mouseTrackingMode = MouseTrackingMode.NORMAL
        controller.mouseListener.mousePressed(mousePressed(MouseEvent.BUTTON2, InputEvent.BUTTON2_DOWN_MASK))
        assertEquals(1, host.pasteCount)
        assertEquals(TerminalMouseButton.MIDDLE, host.mouseReports.single().button)
        controller.resetInput()
        controller.mouseListener.mousePressed(mousePressed(MouseEvent.BUTTON2, InputEvent.BUTTON2_DOWN_MASK or InputEvent.SHIFT_DOWN_MASK))
        assertEquals(2, host.pasteCount)
        controller.resetInput()
        host.session = null
        host.mouseTrackingMode = MouseTrackingMode.OFF
        controller.mouseListener.mousePressed(mousePressed(MouseEvent.BUTTON2, InputEvent.BUTTON2_DOWN_MASK))
        assertEquals(2, host.pasteCount)
    }

    @Nested
    inner class PressRouting {
        @ParameterizedTest
        @ValueSource(ints = [MouseEvent.MOUSE_PRESSED, MouseEvent.MOUSE_RELEASED])
        fun `context menu remains available without a published frame`(eventId: Int) {
            val host = RecordingMouseHost()
            host.renderCache.reset()
            val controller = SwingTerminalMouseController(host)
            val event = MouseEvent(source, eventId, 0L, 0, 20, 30, 1, true, MouseEvent.BUTTON3)

            if (eventId == MouseEvent.MOUSE_PRESSED) {
                controller.mouseListener.mousePressed(event)
            } else {
                controller.mouseListener.mouseReleased(event)
            }

            assertEquals(1, host.contextMenuCount)
            assertEquals(0, host.selectionPressCount)
            assertEquals(0, host.selectionReleaseCount)
            assertTrue(host.mouseReports.isEmpty())
            assertTrue(event.isConsumed)
        }

        @Test
        fun `middle mouse press falls through to selection routing`() {
            val host = RecordingMouseHost()
            val controller = SwingTerminalMouseController(host)
            val event = mousePressed(button = MouseEvent.BUTTON2, modifiers = InputEvent.BUTTON2_DOWN_MASK)

            controller.mouseListener.mousePressed(event)

            assertEquals(1, host.selectionPressCount)
            assertFalse(event.isConsumed)
        }

        @Test
        fun `hyperlink mouse press wins over selection`() {
            val host = RecordingMouseHost(hyperlinkPressHandled = true)
            val controller = SwingTerminalMouseController(host)
            val event = mousePressed(button = MouseEvent.BUTTON1, modifiers = InputEvent.BUTTON1_DOWN_MASK)

            controller.mouseListener.mousePressed(event)

            assertEquals(1, host.hyperlinkPressCount)
            assertEquals(0, host.selectionPressCount)
        }

        @Test
        fun `direct click opens once and is consumed without terminal mouse reports under tracking`() {
            val host = RecordingMouseHost(mouseTrackingMode = MouseTrackingMode.ANY_EVENT, hyperlinkPressHandled = true)
            val controller = SwingTerminalMouseController(host)
            val press = mousePressed(button = MouseEvent.BUTTON1, modifiers = 0)
            controller.mouseListener.mousePressed(press)
            assertEquals(1, host.hyperlinkPressCount)
            assertTrue(host.mouseReports.isEmpty(), "hyperlink press must not reach terminal mouse tracking")

            host.hyperlinkReleaseHandled = true
            val release = mouseReleased()
            controller.mouseListener.mouseReleased(release)
            assertEquals(1, host.hyperlinkReleaseCount)
            assertTrue(host.mouseReports.isEmpty(), "hyperlink release must not reach terminal mouse tracking")
            assertEquals(1, host.selectionReleaseCount)
            assertFalse(controller.hasPressedButtons)
        }

        @Test
        fun `tracking non-link press motion and release still report to terminal`() {
            val host = RecordingMouseHost(mouseTrackingMode = MouseTrackingMode.ANY_EVENT)
            val controller = SwingTerminalMouseController(host)
            controller.mouseListener.mousePressed(mousePressed(MouseEvent.BUTTON1, 0))
            controller.mouseMotionListener.mouseDragged(mouseDragged())
            controller.mouseListener.mouseReleased(mouseReleased())
            assertEquals(
                listOf(TerminalMouseEventType.PRESS, TerminalMouseEventType.MOTION, TerminalMouseEventType.RELEASE),
                host.mouseReports.map { it.type },
            )
            assertTrue(host.mouseReports.isNotEmpty())
        }

        @Test
        fun `navigation modifier hyperlink click bypasses terminal mouse reporting`() {
            val host = RecordingMouseHost(mouseTrackingMode = MouseTrackingMode.NORMAL, hyperlinkPressHandled = true)
            val controller = SwingTerminalMouseController(host)
            val press = mousePressed(
                button = MouseEvent.BUTTON1,
                modifiers = InputEvent.BUTTON1_DOWN_MASK or hyperlinkNavigationModifierMask,
            )

            controller.mouseListener.mousePressed(press)

            assertEquals(1, host.hyperlinkPressCount)
            assertEquals(0, host.selectionPressCount)
            assertTrue(host.mouseReports.isEmpty())

            host.hyperlinkReleaseHandled = true
            val release =
                MouseEvent(
                    source,
                    MouseEvent.MOUSE_RELEASED,
                    System.currentTimeMillis(),
                    hyperlinkNavigationModifierMask,
                    20,
                    30,
                    1,
                    false,
                    MouseEvent.BUTTON1,
                )
            controller.mouseListener.mouseReleased(release)

            assertEquals(1, host.hyperlinkReleaseCount)
            assertTrue(host.mouseReports.isEmpty())
            assertFalse(controller.hasPressedButtons)
        }

        @Test
        fun `mouse press requests focus in window even when mouse tracking is active`() {
            val host = RecordingMouseHost(mouseTrackingMode = MouseTrackingMode.NORMAL)
            val controller = SwingTerminalMouseController(host)
            val event = mousePressed(button = MouseEvent.BUTTON1, modifiers = InputEvent.BUTTON1_DOWN_MASK)

            controller.mouseListener.mousePressed(event)

            assertEquals(1, host.requestFocusInWindowCount)
            assertEquals(1, host.mouseReports.size)
            assertTrue(event.isConsumed)
        }

        @Test
        fun `popup trigger opens context menu when mouse tracking is off`() {
            val host = RecordingMouseHost()
            val controller = SwingTerminalMouseController(host)
            val event = popupPressed()

            controller.mouseListener.mousePressed(event)

            assertEquals(1, host.contextMenuCount)
            assertFalse(host.lastContextMenuForcedByShift)
            assertEquals(0, host.mouseReports.size)
            assertTrue(event.isConsumed)
        }

        @Test
        fun `plain popup trigger is sent to PTY when mouse tracking is active`() {
            val host = RecordingMouseHost(mouseTrackingMode = MouseTrackingMode.NORMAL)
            val controller = SwingTerminalMouseController(host)
            val event = popupPressed()

            controller.mouseListener.mousePressed(event)

            assertEquals(0, host.contextMenuCount)
            assertEquals(1, host.mouseReports.size)
            assertEquals(TerminalMouseButton.RIGHT, host.mouseReports.single().button)
            assertTrue(event.isConsumed)
        }

        @Test
        fun `shift popup trigger forces context menu when mouse tracking is active`() {
            val host = RecordingMouseHost(mouseTrackingMode = MouseTrackingMode.NORMAL)
            val controller = SwingTerminalMouseController(host)
            val event = popupPressed(InputEvent.SHIFT_DOWN_MASK)

            controller.mouseListener.mousePressed(event)

            assertEquals(1, host.contextMenuCount)
            assertTrue(host.lastContextMenuForcedByShift)
            assertEquals(0, host.mouseReports.size)
            assertTrue(event.isConsumed)
        }
    }

    @Nested
    inner class SelectionRouting {
        @Test
        fun `mouse release and drag route to selection when mouse tracking is off`() {
            val host = RecordingMouseHost()
            val controller = SwingTerminalMouseController(host)

            controller.mouseListener.mouseReleased(mouseReleased())
            controller.mouseMotionListener.mouseDragged(mouseDragged())

            assertEquals(1, host.selectionReleaseCount)
            assertEquals(1, host.selectionDragCount)
        }
    }

    @Nested
    inner class WheelRouting {
        @Test
        fun `mouse wheel delegates even when no scrollback history exists`() {
            val host = RecordingMouseHost()
            val controller = SwingTerminalMouseController(host)
            val event = mouseWheel(rotation = 1.0)

            controller.wheelListener.mouseWheelMoved(event)

            assertEquals(1, host.scrollCount)
            assertTrue(event.isConsumed)
        }

        @Test
        fun `mouse wheel is not consumed when viewport reports no movement`() {
            val host = RecordingMouseHost(scrollResult = false)
            val controller = SwingTerminalMouseController(host)
            val event = mouseWheel(rotation = 1.0)

            controller.wheelListener.mouseWheelMoved(event)

            assertEquals(1, host.scrollCount)
            assertFalse(event.isConsumed)
        }

        @Test
        fun `unit mouse wheel scrolls by configured scroll amount when history exists`() {
            val host = RecordingMouseHost()
            host.renderCache.updateFrom(FakeFrameReader(FakeFrame(historySize = 7, rows = 24)))
            val controller = SwingTerminalMouseController(host)
            val event = mouseWheel(rotation = 1.0)

            controller.wheelListener.mouseWheelMoved(event)

            assertEquals(1, host.scrollCount)
            assertEquals(-3.0, host.lastScrollDelta)
            assertTrue(event.isConsumed)
        }

        @Test
        fun `partial trackpad rotation enters shared smooth scroll path`() {
            val host = RecordingMouseHost()
            val controller = SwingTerminalMouseController(host)
            val event = mouseWheel(rotation = -0.1)

            controller.wheelListener.mouseWheelMoved(event)

            assertEquals(1, host.scrollCount)
            assertEquals(0.3, host.lastScrollDelta, 1.0e-12)
            assertTrue(event.isConsumed)
        }

        @Test
        fun `partial precision rotation is consumed without a false TUI wheel report`() {
            val host = RecordingMouseHost(mouseTrackingMode = MouseTrackingMode.NORMAL)
            val controller = SwingTerminalMouseController(host)
            val event = mouseWheel(rotation = 0.25)

            controller.wheelListener.mouseWheelMoved(event)

            assertEquals(0, host.mouseReports.size)
            assertEquals(0, host.scrollCount)
            assertEquals(1, host.finishWheelAnimationCount)
            assertTrue(event.isConsumed)
        }

        @Test
        fun `integer wheel rotation emits one TUI report per click`() {
            val host = RecordingMouseHost(mouseTrackingMode = MouseTrackingMode.NORMAL)
            val controller = SwingTerminalMouseController(host)
            val event = mouseWheel(rotation = -3.0)

            controller.wheelListener.mouseWheelMoved(event)

            assertEquals(3, host.mouseReports.size)
            assertTrue(host.mouseReports.all { it.button == TerminalMouseButton.WHEEL_UP })
            assertEquals(0, host.scrollCount)
            assertTrue(event.isConsumed)
        }

        @Test
        fun `scroll up in alternate screen buffer with mouse tracking off translates to UP keys`() {
            val session = RecordingInputEncoder()
            val host = RecordingMouseHost(session = session)
            host.renderCache.updateFrom(
                FakeFrameReader(FakeFrame(historySize = 0, rows = 24, activeBuffer = TerminalRenderBufferKind.ALTERNATE)),
            )
            val controller = SwingTerminalMouseController(host)

            // rotation = -1.0 means scrolling UP (clicks = 1.0, delta = 3.0)
            val event = mouseWheel(rotation = -1.0)
            controller.wheelListener.mouseWheelMoved(event)

            assertEquals(3, session.encodedKeys.size)
            assertTrue(session.encodedKeys.all { it.key == TerminalKey.UP })
            assertEquals(0, host.scrollCount)
            assertTrue(event.isConsumed)
        }

        @Test
        fun `scroll down in alternate screen buffer with mouse tracking off translates to DOWN keys`() {
            val session = RecordingInputEncoder()
            val host = RecordingMouseHost(session = session)
            host.renderCache.updateFrom(
                FakeFrameReader(FakeFrame(historySize = 0, rows = 24, activeBuffer = TerminalRenderBufferKind.ALTERNATE)),
            )
            val controller = SwingTerminalMouseController(host)

            // rotation = 1.0 means scrolling DOWN (clicks = -1.0, delta = -3.0)
            val event = mouseWheel(rotation = 1.0)
            controller.wheelListener.mouseWheelMoved(event)

            assertEquals(3, session.encodedKeys.size)
            assertTrue(session.encodedKeys.all { it.key == TerminalKey.DOWN })
            assertEquals(0, host.scrollCount)
            assertTrue(event.isConsumed)
        }

        @ParameterizedTest
        @ValueSource(booleans = [false, true])
        fun `disabled alternate-screen arrows use local viewport consumption`(scrollResult: Boolean) {
            val session = RecordingInputEncoder()
            val host = RecordingMouseHost(scrollResult = scrollResult, session = session)
            host.settings = host.settings.copy { it.alternateScreenWheelToArrowEnabled = false }
            host.renderCache.updateFrom(
                FakeFrameReader(FakeFrame(historySize = 0, rows = 24, activeBuffer = TerminalRenderBufferKind.ALTERNATE)),
            )
            val controller = SwingTerminalMouseController(host)
            val event = mouseWheel(rotation = -1.0)

            controller.wheelListener.mouseWheelMoved(event)

            assertTrue(session.encodedKeys.isEmpty())
            assertTrue(host.mouseReports.isEmpty())
            assertEquals(1, host.scrollCount)
            assertEquals(3.0, host.lastScrollDelta)
            assertEquals(scrollResult, event.isConsumed)
        }

        @ParameterizedTest
        @ValueSource(booleans = [false, true])
        fun `alternate-screen mouse reports take priority over arrow fallback`(arrowsEnabled: Boolean) {
            val session = RecordingInputEncoder()
            val host = RecordingMouseHost(mouseTrackingMode = MouseTrackingMode.NORMAL, session = session)
            host.settings = host.settings.copy { it.alternateScreenWheelToArrowEnabled = arrowsEnabled }
            host.renderCache.updateFrom(
                FakeFrameReader(FakeFrame(historySize = 0, rows = 24, activeBuffer = TerminalRenderBufferKind.ALTERNATE)),
            )
            val controller = SwingTerminalMouseController(host)
            val event = mouseWheel(rotation = -1.0)

            controller.wheelListener.mouseWheelMoved(event)

            assertTrue(session.encodedKeys.isEmpty())
            assertEquals(listOf(TerminalMouseButton.WHEEL_UP), host.mouseReports.map { it.button })
            assertEquals(listOf(TerminalMouseEventType.WHEEL), host.mouseReports.map { it.type })
            assertEquals(0, host.scrollCount)
            assertTrue(event.isConsumed)
        }

        @Test
        fun `disabling mouse reports preserves enabled alternate-screen arrows`() {
            val session = RecordingInputEncoder()
            val host = RecordingMouseHost(mouseTrackingMode = MouseTrackingMode.NORMAL, session = session)
            host.settings = host.settings.copy { it.mouseReportingEnabled = false }
            host.renderCache.updateFrom(
                FakeFrameReader(FakeFrame(historySize = 0, rows = 24, activeBuffer = TerminalRenderBufferKind.ALTERNATE)),
            )
            val controller = SwingTerminalMouseController(host)
            val event = mouseWheel(rotation = -1.0)

            controller.wheelListener.mouseWheelMoved(event)

            assertEquals(listOf(TerminalKey.UP, TerminalKey.UP, TerminalKey.UP), session.encodedKeys.map { it.key })
            assertTrue(host.mouseReports.isEmpty())
            assertEquals(0, host.scrollCount)
            assertTrue(event.isConsumed)
        }

        @ParameterizedTest
        @ValueSource(booleans = [false, true])
        fun `shift bypasses alternate-screen mouse reports and respects arrow policy`(arrowsEnabled: Boolean) {
            val session = RecordingInputEncoder()
            val host = RecordingMouseHost(mouseTrackingMode = MouseTrackingMode.NORMAL, session = session)
            host.settings = host.settings.copy { it.alternateScreenWheelToArrowEnabled = arrowsEnabled }
            host.renderCache.updateFrom(
                FakeFrameReader(FakeFrame(historySize = 0, rows = 24, activeBuffer = TerminalRenderBufferKind.ALTERNATE)),
            )
            val controller = SwingTerminalMouseController(host)
            val event = mouseWheel(rotation = -1.0, modifiers = InputEvent.SHIFT_DOWN_MASK)

            controller.wheelListener.mouseWheelMoved(event)

            assertTrue(host.mouseReports.isEmpty())
            if (arrowsEnabled) {
                assertEquals(listOf(TerminalKey.UP, TerminalKey.UP, TerminalKey.UP), session.encodedKeys.map { it.key })
                assertEquals(0, host.scrollCount)
            } else {
                assertTrue(session.encodedKeys.isEmpty())
                assertEquals(1, host.scrollCount)
                assertEquals(3.0, host.lastScrollDelta)
            }
            assertTrue(event.isConsumed)
        }

        @Test
        fun `disabled alternate-screen arrows preserve primary history scrolling`() {
            val session = RecordingInputEncoder()
            val host = RecordingMouseHost(session = session)
            host.settings = host.settings.copy { it.alternateScreenWheelToArrowEnabled = false }
            host.renderCache.updateFrom(FakeFrameReader(FakeFrame(historySize = 7, rows = 24)))
            val controller = SwingTerminalMouseController(host)
            val event = mouseWheel(rotation = 1.0)

            controller.wheelListener.mouseWheelMoved(event)

            assertTrue(session.encodedKeys.isEmpty())
            assertTrue(host.mouseReports.isEmpty())
            assertEquals(1, host.scrollCount)
            assertEquals(-3.0, host.lastScrollDelta)
            assertTrue(event.isConsumed)
        }

        @Test
        fun `scroll in alternate screen buffer does not crash and consumes event when session is null`() {
            val host = RecordingMouseHost(session = null)
            host.renderCache.updateFrom(
                FakeFrameReader(FakeFrame(historySize = 0, rows = 24, activeBuffer = TerminalRenderBufferKind.ALTERNATE)),
            )
            val controller = SwingTerminalMouseController(host)

            val event = mouseWheel(rotation = -1.0)
            controller.wheelListener.mouseWheelMoved(event)

            assertEquals(0, host.scrollCount)
            assertTrue(event.isConsumed)
        }

        @Test
        fun `slow alternate-screen wheel input accumulates into arrow keys`() {
            val session = RecordingInputEncoder()
            val host = RecordingMouseHost(session = session)
            host.renderCache.updateFrom(
                FakeFrameReader(FakeFrame(historySize = 0, rows = 24, activeBuffer = TerminalRenderBufferKind.ALTERNATE)),
            )
            val controller = SwingTerminalMouseController(host)

            repeat(3) {
                val event = mouseWheel(rotation = -0.1)
                controller.wheelListener.mouseWheelMoved(event)
                assertTrue(event.isConsumed)
                assertTrue(session.encodedKeys.isEmpty())
            }
            controller.wheelListener.mouseWheelMoved(mouseWheel(rotation = -0.1))

            assertEquals(listOf(TerminalKey.UP), session.encodedKeys.map { it.key })
            assertEquals(0, host.scrollCount)
        }

        @Test
        fun `opposite precise wheel movements cancel before an arrow key is due`() {
            val session = RecordingInputEncoder()
            val host = RecordingMouseHost(session = session)
            host.renderCache.updateFrom(
                FakeFrameReader(FakeFrame(historySize = 0, rows = 24, activeBuffer = TerminalRenderBufferKind.ALTERNATE)),
            )
            val controller = SwingTerminalMouseController(host)

            controller.wheelListener.mouseWheelMoved(mouseWheel(rotation = -0.2))
            controller.wheelListener.mouseWheelMoved(mouseWheel(rotation = 0.2))

            assertTrue(session.encodedKeys.isEmpty())
            controller.wheelListener.mouseWheelMoved(mouseWheel(rotation = -0.4))
            assertEquals(listOf(TerminalKey.UP), session.encodedKeys.map { it.key })
        }

        @Test
        fun `alternate-screen fallback bounds key output for one wheel event`() {
            val session = RecordingInputEncoder()
            val host = RecordingMouseHost(session = session)
            host.renderCache.updateFrom(
                FakeFrameReader(FakeFrame(historySize = 0, rows = 24, activeBuffer = TerminalRenderBufferKind.ALTERNATE)),
            )
            val controller = SwingTerminalMouseController(host)

            controller.wheelListener.mouseWheelMoved(mouseWheel(rotation = -100.0))

            assertEquals(64, session.encodedKeys.size)
            assertTrue(session.encodedKeys.all { it.key == TerminalKey.UP })
        }

        @Test
        fun `wheel remainder is cleared when switching TUI routing`() {
            val session = RecordingInputEncoder()
            val host = RecordingMouseHost(session = session)
            host.renderCache.updateFrom(
                FakeFrameReader(FakeFrame(historySize = 0, rows = 24, activeBuffer = TerminalRenderBufferKind.ALTERNATE)),
            )
            val controller = SwingTerminalMouseController(host)

            controller.wheelListener.mouseWheelMoved(mouseWheel(rotation = -0.1))
            host.mouseTrackingMode = MouseTrackingMode.NORMAL
            controller.wheelListener.mouseWheelMoved(mouseWheel(rotation = -0.8))

            assertTrue(host.mouseReports.isEmpty())
            assertTrue(session.encodedKeys.isEmpty())

            host.mouseTrackingMode = MouseTrackingMode.OFF
            controller.wheelListener.mouseWheelMoved(mouseWheel(rotation = -0.1))
            assertTrue(session.encodedKeys.isEmpty())
        }

        @Test
        fun `wheel remainder is cleared for a replacement session`() {
            val firstSession = RecordingInputEncoder()
            val host = RecordingMouseHost(session = firstSession)
            host.renderCache.updateFrom(
                FakeFrameReader(FakeFrame(historySize = 0, rows = 24, activeBuffer = TerminalRenderBufferKind.ALTERNATE)),
            )
            val controller = SwingTerminalMouseController(host)

            controller.wheelListener.mouseWheelMoved(mouseWheel(rotation = -0.1))
            val secondSession = RecordingInputEncoder()
            host.session = secondSession
            repeat(3) { controller.wheelListener.mouseWheelMoved(mouseWheel(rotation = -0.1)) }

            assertTrue(firstSession.encodedKeys.isEmpty())
            assertTrue(secondSession.encodedKeys.isEmpty())
            controller.wheelListener.mouseWheelMoved(mouseWheel(rotation = -0.1))
            assertEquals(listOf(TerminalKey.UP), secondSession.encodedKeys.map { it.key })
        }

        @Test
        fun `disabled wheel routing discards accumulated alternate-screen arrows`() {
            val session = RecordingInputEncoder()
            val host = RecordingMouseHost(session = session)
            host.renderCache.updateFrom(
                FakeFrameReader(FakeFrame(historySize = 0, rows = 24, activeBuffer = TerminalRenderBufferKind.ALTERNATE)),
            )
            val controller = SwingTerminalMouseController(host)
            repeat(3) { controller.wheelListener.mouseWheelMoved(mouseWheel(rotation = -0.1)) }

            host.settings = host.settings.copy { it.alternateScreenWheelToArrowEnabled = false }
            controller.wheelListener.mouseWheelMoved(mouseWheel(rotation = -0.1))

            assertTrue(session.encodedKeys.isEmpty())
            assertEquals(1, host.scrollCount)
            assertEquals(0.3, host.lastScrollDelta, 1.0e-12)

            host.settings = host.settings.copy { it.alternateScreenWheelToArrowEnabled = true }
            repeat(3) { controller.wheelListener.mouseWheelMoved(mouseWheel(rotation = -0.1)) }

            assertTrue(session.encodedKeys.isEmpty())
            controller.wheelListener.mouseWheelMoved(mouseWheel(rotation = -0.1))
            assertEquals(listOf(TerminalKey.UP), session.encodedKeys.map { it.key })
            assertEquals(1, host.scrollCount)
        }
    }

    @Nested
    inner class HyperlinkHover {
        @Test
        fun `mouse moved routes to hyperlink hover when mouse tracking is off`() {
            val host = RecordingMouseHost()
            val controller = SwingTerminalMouseController(host)

            controller.mouseMotionListener.mouseMoved(mouseMoved())

            assertEquals(1, host.hyperlinkMoveCount)
            assertEquals(0, host.clearHoverCount)
        }

        @Test
        fun `mouse exit clears hyperlink hover`() {
            val host = RecordingMouseHost()
            val controller = SwingTerminalMouseController(host)

            controller.mouseListener.mouseExited(mouseExited())

            assertEquals(1, host.hyperlinkExitCount)
        }
    }

    private fun mousePressed(
        button: Int,
        modifiers: Int,
    ): MouseEvent =
        MouseEvent(
            source,
            MouseEvent.MOUSE_PRESSED,
            System.currentTimeMillis(),
            modifiers,
            20,
            30,
            1,
            false,
            button,
        )

    private fun popupPressed(modifiers: Int = 0): MouseEvent =
        MouseEvent(
            source,
            MouseEvent.MOUSE_PRESSED,
            System.currentTimeMillis(),
            modifiers or InputEvent.BUTTON3_DOWN_MASK,
            20,
            30,
            1,
            true,
            MouseEvent.BUTTON3,
        )

    private fun mouseReleased(): MouseEvent =
        MouseEvent(
            source,
            MouseEvent.MOUSE_RELEASED,
            System.currentTimeMillis(),
            InputEvent.BUTTON1_DOWN_MASK,
            20,
            30,
            1,
            false,
            MouseEvent.BUTTON1,
        )

    private fun mouseDragged(): MouseEvent =
        MouseEvent(
            source,
            MouseEvent.MOUSE_DRAGGED,
            System.currentTimeMillis(),
            InputEvent.BUTTON1_DOWN_MASK,
            25,
            35,
            0,
            false,
            MouseEvent.BUTTON1,
        )

    private fun mouseMoved(modifiers: Int = 0): MouseEvent =
        MouseEvent(
            source,
            MouseEvent.MOUSE_MOVED,
            System.currentTimeMillis(),
            modifiers,
            25,
            35,
            0,
            false,
            MouseEvent.NOBUTTON,
        )

    private fun mouseExited(): MouseEvent =
        MouseEvent(
            source,
            MouseEvent.MOUSE_EXITED,
            System.currentTimeMillis(),
            0,
            25,
            35,
            0,
            false,
            MouseEvent.NOBUTTON,
        )

    private fun mouseWheel(
        rotation: Double,
        modifiers: Int = 0,
    ): MouseWheelEvent =
        MouseWheelEvent(
            source,
            MouseEvent.MOUSE_WHEEL,
            System.currentTimeMillis(),
            modifiers,
            25,
            35,
            25,
            35,
            0,
            false,
            MouseWheelEvent.WHEEL_UNIT_SCROLL,
            3,
            rotation.toInt(),
            rotation,
        )

    @Test
    fun `header wheel input scrolls history even when terminal mouse tracking is enabled`() {
        val host = RecordingMouseHost(mouseTrackingMode = MouseTrackingMode.ANY_EVENT)
        host.overHeader = true
        val controller = SwingTerminalMouseController(host)
        val wheel = mouseWheel(-1.0)
        controller.wheelListener.mouseWheelMoved(wheel)
        assertEquals(1, host.scrollCount)
        assertTrue(host.mouseReports.isEmpty())
        assertTrue(wheel.isConsumed)
    }

    @Test
    fun `tracked release over header uses last terminal position without motion reports`() {
        val host = RecordingMouseHost(mouseTrackingMode = MouseTrackingMode.ANY_EVENT)
        val controller = SwingTerminalMouseController(host)
        controller.mouseListener.mousePressed(mousePressed(MouseEvent.BUTTON1, 0))
        host.overHeader = true
        controller.mouseMotionListener.mouseDragged(mouseDragged())
        controller.mouseListener.mouseReleased(mouseReleased())
        assertEquals(listOf(TerminalMouseEventType.PRESS, TerminalMouseEventType.RELEASE), host.mouseReports.map { it.type })
        assertEquals(host.mouseReports[0].column, host.mouseReports[1].column)
        assertEquals(host.mouseReports[0].row, host.mouseReports[1].row)
        assertFalse(controller.hasPressedButtons)
    }

    private class RecordingInputEncoder : TerminalInputEncoder {
        override fun setInputPolicy(policy: io.github.ketraterm.input.policy.TerminalInputPolicy) = Unit

        val encodedKeys = ArrayList<TerminalKeyEvent>()

        override fun encodeKey(event: TerminalKeyEvent) {
            encodedKeys += event
        }

        override fun encodePaste(event: TerminalPasteEvent) {}

        override fun encodeFocus(event: TerminalFocusEvent) {}

        override fun encodeMouse(event: TerminalMouseEvent) {}
    }

    private class RecordingMouseHost(
        override var settings: SwingSettings =
            SwingSettings.create { draft ->
                draft.padding = SwingPadding(0, 0, 0, 0)
            },
        private val hyperlinkPressHandled: Boolean = false,
        private val scrollResult: Boolean = true,
        var mouseTrackingMode: MouseTrackingMode = MouseTrackingMode.OFF,
        override var session: TerminalInputEncoder? = null,
    ) : SwingTerminalMouseHost {
        override val metrics =
            SwingMetrics(
                cellWidth = 10,
                cellHeight = 20,
                baseline = 15,
                underlineY = 16,
                strikethroughY = 10,
                overlineY = 0,
                cursorStrokeWidth = 2,
            )
        override val renderCache =
            TerminalRenderCache(80, 24).also {
                it.updateFrom(FakeFrameReader(FakeFrame(historySize = 0, rows = 24)))
            }

        var pasteCount = 0

        override fun handleMiddleClickPaste(event: MouseEvent) {
            pasteCount++
        }

        var scrollCount = 0
        var requestFocusInWindowCount = 0
        var hyperlinkPressCount = 0
        var hyperlinkReleaseCount = 0
        var hyperlinkMoveCount = 0
        var hyperlinkExitCount = 0
        var hyperlinkReleaseHandled = false
        var clearHoverCount = 0
        var selectionPressCount = 0
        var selectionReleaseCount = 0
        var selectionDragCount = 0
        var contextMenuCount = 0
        var lastContextMenuForcedByShift = false
        var lastScrollDelta = 0.0
        var finishWheelAnimationCount = 0
        val mouseReports = ArrayList<TerminalMouseEvent>()

        var shiftMouseCapture = false
        var alternateScrollEnabled = true
        var modeSnapshotReads = 0

        var overHeader = false

        override fun isStickyCommandHeaderAt(
            x: Int,
            y: Int,
        ): Boolean = overHeader

        override fun isTerminalMouseExcludedAt(
            x: Int,
            y: Int,
        ): Boolean = overHeader

        override fun getInputModeBits(): Long {
            modeSnapshotReads++
            return (mouseTrackingMode.ordinal.toLong() shl TerminalModeBits.MOUSE_TRACKING_SHIFT) or
                (if (shiftMouseCapture) TerminalModeBits.SHIFT_MOUSE_CAPTURE else 0L) or
                (if (alternateScrollEnabled) 0L else TerminalModeBits.ALTERNATE_SCROLL_DISABLED)
        }

        override fun encodeMouse(event: TerminalMouseEvent) {
            mouseReports += event
        }

        override fun cellAt(
            x: Int,
            y: Int,
            cache: TerminalRenderCache,
        ): Long = 0L

        override fun terminalPixelYAt(
            y: Int,
            cache: TerminalRenderCache,
        ): Int = y

        override fun visibleGridRows(): Int = 24

        override fun scrollViewportByPreciseRows(deltaRows: Double): Boolean {
            scrollCount++
            lastScrollDelta = deltaRows
            return scrollResult
        }

        override fun finishViewportScroll() {
            finishWheelAnimationCount++
        }

        override fun requestFocusInWindow(): Boolean {
            requestFocusInWindowCount++
            return true
        }

        override fun handleContextMenuMouseEvent(
            event: MouseEvent,
            forcedByShift: Boolean,
        ): Boolean {
            contextMenuCount++
            lastContextMenuForcedByShift = forcedByShift
            return true
        }

        override fun handleHyperlinkMousePressed(event: MouseEvent): Boolean {
            hyperlinkPressCount++
            return hyperlinkPressHandled
        }

        override fun handleHyperlinkMouseMoved(
            event: MouseEvent,
            enabled: Boolean,
        ) {
            if (enabled) hyperlinkMoveCount++
        }

        override fun handleHyperlinkMouseReleased(event: MouseEvent): Boolean {
            hyperlinkReleaseCount++
            return hyperlinkReleaseHandled
        }

        override fun handleHyperlinkMouseDragged() = Unit

        override fun handleHyperlinkMouseExited() {
            hyperlinkExitCount++
        }

        override fun clearHyperlinkHover() {
            clearHoverCount++
        }

        override fun handleSelectionMousePressed(event: MouseEvent) {
            selectionPressCount++
        }

        override fun handleSelectionMouseReleased(event: MouseEvent) {
            selectionReleaseCount++
        }

        override fun handleSelectionMouseDragged(event: MouseEvent) {
            selectionDragCount++
        }
    }

    private class FakeFrameReader(
        private val frame: TerminalRenderFrame,
    ) : TerminalRenderFrameReader {
        override fun readRenderFrame(consumer: TerminalRenderFrameConsumer) {
            consumer.accept(frame)
        }

        override fun readRenderFrame(
            scrollbackOffset: Int,
            consumer: TerminalRenderFrameConsumer,
        ) {
            consumer.accept(frame)
        }

        override fun readRenderFrame(
            scrollbackOffset: Int,
            viewportRows: Int,
            consumer: TerminalRenderFrameConsumer,
        ) {
            consumer.accept(frame)
        }
    }

    private class FakeFrame(
        override val historySize: Int,
        override val rows: Int,
        override val activeBuffer: TerminalRenderBufferKind = TerminalRenderBufferKind.PRIMARY,
    ) : TerminalRenderFrame {
        override val columns: Int = 80
        override val scrollbackOffset: Int = 0
        override val frameGeneration: Long = 1L
        override val structureGeneration: Long = 1L
        override val cursor = TerminalRenderCursor(0, 0, false, false, TerminalRenderCursorShape.BLOCK, 1L)
        override val discardedCount: Long = 0L

        override fun lineGeneration(row: Int): Long = 1L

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
            var column = 0
            while (column < columns) {
                codeWords[codeOffset + column] = 0
                attrWords[attrOffset + column] = TerminalRenderAttrs.DEFAULT
                flags[flagOffset + column] = TerminalRenderCellFlags.EMPTY
                extraAttrWords?.set(extraAttrOffset + column, TerminalRenderExtraAttrs.DEFAULT)
                hyperlinkIds?.set(hyperlinkOffset + column, 0)
                column++
            }
        }
    }
}
