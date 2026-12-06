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

import io.github.ketraterm.core.TerminalBuffers
import io.github.ketraterm.session.TerminalSession
import io.github.ketraterm.testkit.MockConnector
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.awt.Canvas
import java.awt.event.FocusEvent
import java.awt.event.InputEvent
import java.awt.event.KeyEvent
import javax.swing.SwingUtilities

@OptIn(ExperimentalCoroutinesApi::class)
class SwingTerminalInputControllerTest {
    private val source = Canvas()

    @Test
    fun `a popup cannot take over a key already reported to the terminal`() =
        runTest {
            val output =
                keyboardOutput("\u001b[?9001h") { host, controller ->
                    val listener = controller.keyListener
                    listener.keyPressed(keyPressed(KeyEvent.VK_DOWN, 0))
                    host.shellSuggestionKeyHandled = true
                    listener.keyPressed(keyPressed(KeyEvent.VK_DOWN, 0))
                    listener.keyReleased(keyReleased(KeyEvent.VK_DOWN, 0))
                    assertEquals(1, host.shellSuggestionKeyPressCount)
                }
            assertEquals("\u001b[40;0;0;1;256;1_\u001b[40;0;0;1;256;1_\u001b[40;0;0;0;256;1_", output)
        }

    @Test
    fun `focus loss closes reported keys before sending the focus report`() =
        runTest {
            val output =
                keyboardOutput("\u001b[?9001h\u001b[?1004h") { _, controller ->
                    val listener = controller.keyListener
                    listener.keyPressed(keyPressed(KeyEvent.VK_F5, 0))
                    // This decimal never produced a terminal press.
                    listener.keyPressed(keyPressed(KeyEvent.VK_DECIMAL, 0))
                    controller.focusListener.focusLost(FocusEvent(source, FocusEvent.FOCUS_LOST))
                    listener.keyReleased(keyReleased(KeyEvent.VK_F5, 0))
                    listener.keyReleased(keyReleased(KeyEvent.VK_DECIMAL, 0))
                }
            assertEquals("\u001b[116;0;0;1;0;1_\u001b[116;0;0;0;0;1_\u001b[O", output)
        }

    @Test
    fun `Caps Lock survives Swing mapping and reaches Kitty reports`() =
        runTest {
            var capsLock = false
            val output =
                keyboardOutput("\u001b[=8u", capsLockState = { capsLock }) { _, controller ->
                    val listener = controller.keyListener
                    listener.keyPressed(keyPressed(KeyEvent.VK_A, 0))
                    listener.keyTyped(keyTyped('a'))
                    listener.keyReleased(keyReleased(KeyEvent.VK_A, 0))

                    capsLock = true
                    listener.keyPressed(keyPressed(KeyEvent.VK_A, 0))
                    listener.keyTyped(keyTyped('A'))
                    listener.keyReleased(keyReleased(KeyEvent.VK_A, 0))
                }
            assertEquals("\u001b[97u\u001b[97;65u", output)
        }

    @Test
    fun `decimal waits for typed input or flushes before release`() {
        val host = RecordingInputHost()
        val controller = SwingTerminalInputController(host)
        val press = keyPressed(KeyEvent.VK_DECIMAL, 0)
        controller.keyListener.keyPressed(press)
        assertTrue(press.isConsumed)
        assertEquals(0, host.invalidationCount)

        val typed = keyTyped(',')
        controller.keyListener.keyTyped(typed)
        assertTrue(typed.isConsumed)
        assertEquals(1, host.invalidationCount)
        controller.keyListener.keyReleased(keyReleased(KeyEvent.VK_DECIMAL, 0))
        assertEquals(1, host.invalidationCount)

        controller.keyListener.keyPressed(keyPressed(KeyEvent.VK_DECIMAL, 0))
        assertEquals(1, host.invalidationCount)
        controller.keyListener.keyReleased(keyReleased(KeyEvent.VK_DECIMAL, 0))
        assertEquals(2, host.invalidationCount)
    }

    @Nested
    inner class FocusRouting {
        @Test
        fun `focus events update focus and cursor repaint state`() {
            val host = RecordingInputHost()
            val controller = SwingTerminalInputController(host)

            controller.focusListener.focusGained(FocusEvent(source, FocusEvent.FOCUS_GAINED))
            controller.focusListener.focusLost(FocusEvent(source, FocusEvent.FOCUS_LOST))

            assertFalse(host.focused)
            assertEquals(1, host.cursorBlinkResetCount)
            assertEquals(2, host.cursorRepaints)
            assertEquals(1, host.hideShellSuggestionsCount)
        }
    }

    @Nested
    inner class HostShortcuts {
        @Test
        fun `host handled key press is consumed before terminal input handling`() {
            val host = RecordingInputHost(hostKeyHandled = true)
            val controller = SwingTerminalInputController(host)
            val event =
                keyPressed(
                    keyCode = KeyEvent.VK_F,
                    modifiers = InputEvent.CTRL_DOWN_MASK or InputEvent.SHIFT_DOWN_MASK,
                )

            controller.keyListener.keyPressed(event)

            assertEquals(1, host.hostKeyPressCount)
            assertEquals(1, host.shellSuggestionKeyPressCount)
            assertEquals(listOf(hyperlinkNavigationModifierDown(event)), host.hyperlinkHoverUpdates)
            assertEquals(0, host.cursorBlinkResetCount)
            assertTrue(event.isConsumed)
        }

        @Test
        fun `host-owned repeat cannot become a suggestion action before release`() {
            val host = RecordingInputHost(hostKeyHandled = true)
            val controller = SwingTerminalInputController(host)
            val press = keyPressed(KeyEvent.VK_DOWN, 0)
            val repeat = keyPressed(KeyEvent.VK_DOWN, 0)
            val release = keyReleased(KeyEvent.VK_DOWN, 0)

            controller.keyListener.keyPressed(press)
            host.shellSuggestionKeyHandled = true
            controller.keyListener.keyPressed(repeat)
            controller.keyListener.keyReleased(release)

            assertEquals(1, host.shellSuggestionKeyPressCount)
            assertEquals(1, host.hostKeyPressCount)
            assertTrue(press.isConsumed)
            assertTrue(repeat.isConsumed)
            assertTrue(release.isConsumed)
        }
    }

    @Nested
    inner class ShellSuggestionShortcuts {
        @Test
        fun `visible suggestion popup handles navigation before terminal input`() {
            val host = RecordingInputHost(shellSuggestionKeyHandled = true)
            val controller = SwingTerminalInputController(host)
            val event = keyPressed(keyCode = KeyEvent.VK_DOWN, modifiers = 0)

            controller.keyListener.keyPressed(event)

            assertEquals(1, host.shellSuggestionKeyPressCount)
            assertTrue(event.isConsumed)
            assertEquals(0, host.invalidationCount)
        }

        @Test
        fun `suggestion action takes precedence over a matching host shortcut`() {
            val host = RecordingInputHost(hostKeyHandled = true, shellSuggestionKeyHandled = true)
            val controller = SwingTerminalInputController(host)

            controller.keyListener.keyPressed(keyPressed(KeyEvent.VK_ENTER, 0))

            assertEquals(1, host.shellSuggestionKeyPressCount)
            assertEquals(0, host.hostKeyPressCount)
            assertEquals(0, host.invalidationCount)
        }

        @Test
        fun `claimed navigation key redispatches repeated presses to suggestions`() {
            val host = RecordingInputHost(shellSuggestionKeyHandled = true)
            val controller = SwingTerminalInputController(host)
            val press = keyPressed(KeyEvent.VK_DOWN, 0)
            val repeat = keyPressed(KeyEvent.VK_DOWN, 0)
            val release = keyReleased(KeyEvent.VK_DOWN, 0)

            controller.keyListener.keyPressed(press)
            controller.keyListener.keyPressed(repeat)
            controller.keyListener.keyReleased(release)

            assertEquals(2, host.shellSuggestionKeyPressCount)
            assertTrue(press.isConsumed)
            assertTrue(repeat.isConsumed)
            assertTrue(release.isConsumed)
            assertEquals(0, host.hostKeyPressCount)
            assertEquals(0, host.invalidationCount)
        }

        @Test
        fun `claimed acceptance key owns repeat typed and release events after popup closes`() {
            val host = RecordingInputHost(shellSuggestionKeyHandled = true)
            val controller = SwingTerminalInputController(host)
            val press = keyPressed(KeyEvent.VK_ENTER, 0)
            val firstRepeat = keyPressed(KeyEvent.VK_ENTER, 0)
            val firstTyped = keyTyped('\n')
            val secondRepeat = keyPressed(KeyEvent.VK_ENTER, 0)
            val secondTyped = keyTyped('\n')
            val release = keyReleased(KeyEvent.VK_ENTER, 0)

            controller.keyListener.keyPressed(press)
            host.shellSuggestionKeyHandled = false
            controller.keyListener.keyPressed(firstRepeat)
            controller.keyListener.keyTyped(firstTyped)
            controller.keyListener.keyPressed(secondRepeat)
            controller.keyListener.keyTyped(secondTyped)
            controller.keyListener.keyReleased(release)

            assertEquals(3, host.shellSuggestionKeyPressCount)
            assertTrue(press.isConsumed)
            assertTrue(firstRepeat.isConsumed)
            assertTrue(firstTyped.isConsumed)
            assertTrue(secondRepeat.isConsumed)
            assertTrue(secondTyped.isConsumed)
            assertTrue(release.isConsumed)
            assertEquals(0, host.hostKeyPressCount)
            assertEquals(0, host.invalidationCount)
        }
    }

    @Nested
    inner class SuggestionInvalidation {
        @Test
        fun `unavailable input closes any retained presentation instead of waiting for shell echo`() {
            val host = RecordingInputHost()
            val controller = SwingTerminalInputController(host)

            controller.keyListener.keyTyped(keyTyped('a'))

            assertEquals(1, host.invalidationCount)
            assertEquals(1, host.hideShellSuggestionsCount)
        }

        @ParameterizedTest
        @ValueSource(ints = [KeyEvent.VK_BACK_SPACE, KeyEvent.VK_DELETE])
        fun `ordinary edits retain presentation while shortcuts and navigation hide before invalidation`(keyCode: Int) {
            val host = RecordingInputHost()
            val controller = SwingTerminalInputController(host)
            val events =
                listOf(
                    keyTyped('a'),
                    keyPressed(keyCode, 0),
                    keyPressed(keyCode, InputEvent.CTRL_DOWN_MASK),
                    keyPressed(KeyEvent.VK_LEFT, 0),
                    keyPressed(KeyEvent.VK_ENTER, 0),
                )
            for (event in events) {
                host.suggestionsVisible = true
                if (event.id == KeyEvent.KEY_TYPED) controller.keyListener.keyTyped(event) else controller.keyListener.keyPressed(event)
            }

            assertEquals(listOf(true, true, false, false, false), host.visibilityAtInvalidation)
        }

        @Test
        fun `printable typing invalidates suggestions`() {
            val host = RecordingInputHost()
            val controller = SwingTerminalInputController(host)

            controller.keyListener.keyTyped(keyTyped('x'))

            assertEquals(1, host.invalidationCount)
        }

        @Test
        fun `edit and cursor keys invalidate suggestions`() {
            val host = RecordingInputHost()
            val controller = SwingTerminalInputController(host)

            controller.keyListener.keyPressed(keyPressed(KeyEvent.VK_BACK_SPACE, 0))
            controller.keyListener.keyPressed(keyPressed(KeyEvent.VK_DELETE, 0))
            controller.keyListener.keyPressed(keyPressed(KeyEvent.VK_LEFT, 0))
            controller.keyListener.keyPressed(keyPressed(KeyEvent.VK_RIGHT, 0))

            assertEquals(4, host.invalidationCount)
        }

        @Test
        fun `key release never invalidates suggestions`() {
            val host = RecordingInputHost()
            val controller = SwingTerminalInputController(host)

            controller.keyListener.keyReleased(keyReleased(KeyEvent.VK_LEFT, 0))

            assertEquals(0, host.invalidationCount)
        }

        @ParameterizedTest
        @ValueSource(
            ints = [
                KeyEvent.VK_SHIFT, KeyEvent.VK_CONTROL, KeyEvent.VK_ALT, KeyEvent.VK_META,
                KeyEvent.VK_WINDOWS, KeyEvent.VK_ALT_GRAPH, KeyEvent.VK_CAPS_LOCK,
                KeyEvent.VK_NUM_LOCK, KeyEvent.VK_SCROLL_LOCK, KeyEvent.VK_PRINTSCREEN,
                KeyEvent.VK_PAUSE, KeyEvent.VK_CONTEXT_MENU,
            ],
        )
        fun `modifier and system key presses and releases preserve suggestions`(keyCode: Int) {
            val host = RecordingInputHost()
            val controller = SwingTerminalInputController(host)

            controller.keyListener.keyPressed(keyPressed(keyCode, 0))
            controller.keyListener.keyReleased(keyReleased(keyCode, 0))

            assertEquals(0, host.invalidationCount)
            assertEquals(0, host.hideShellSuggestionsCount)
            assertEquals(2, host.hyperlinkHoverUpdates.size)
        }

        @ParameterizedTest
        @ValueSource(ints = [KeyEvent.VK_BACK_SPACE, KeyEvent.VK_DELETE, KeyEvent.VK_LEFT, KeyEvent.VK_RIGHT])
        fun `shift modified editing and navigation still invalidate suggestions`(keyCode: Int) {
            val host = RecordingInputHost()
            val controller = SwingTerminalInputController(host)

            controller.keyListener.keyPressed(keyPressed(keyCode, InputEvent.SHIFT_DOWN_MASK))

            assertEquals(1, host.invalidationCount)
        }

        @Test
        fun `typing after pressing shift invalidates suggestions once`() {
            val host = RecordingInputHost()
            val controller = SwingTerminalInputController(host)

            controller.keyListener.keyPressed(keyPressed(KeyEvent.VK_SHIFT, InputEvent.SHIFT_DOWN_MASK))
            controller.keyListener.keyTyped(keyTyped('A'))

            assertEquals(1, host.invalidationCount)
        }
    }

    @Nested
    inner class HyperlinkHover {
        @ParameterizedTest
        @ValueSource(ints = [KeyEvent.VK_CONTROL, KeyEvent.VK_META])
        fun `key press and release activate hyperlinks only for the platform navigation modifier`(keyCode: Int) {
            val host = RecordingInputHost()
            val controller = SwingTerminalInputController(host)
            val releaseEvent = keyReleased(keyCode = keyCode, modifiers = 0)
            val modifiers = if (keyCode == KeyEvent.VK_META) InputEvent.META_DOWN_MASK else InputEvent.CTRL_DOWN_MASK
            val navigationKey =
                if (System
                        .getProperty(
                            "os.name",
                        ).startsWith("Mac", ignoreCase = true)
                ) {
                    KeyEvent.VK_META
                } else {
                    KeyEvent.VK_CONTROL
                }

            controller.keyListener.keyPressed(keyPressed(keyCode = keyCode, modifiers = modifiers))
            controller.keyListener.keyReleased(releaseEvent)

            assertEquals(listOf(keyCode == navigationKey, false), host.hyperlinkHoverUpdates)
            assertTrue(releaseEvent.isConsumed)
        }
    }

    private fun keyPressed(
        keyCode: Int,
        modifiers: Int,
    ): KeyEvent =
        KeyEvent(
            source,
            KeyEvent.KEY_PRESSED,
            System.currentTimeMillis(),
            modifiers,
            keyCode,
            KeyEvent.CHAR_UNDEFINED,
        )

    private fun keyReleased(
        keyCode: Int,
        modifiers: Int,
    ): KeyEvent =
        KeyEvent(
            source,
            KeyEvent.KEY_RELEASED,
            System.currentTimeMillis(),
            modifiers,
            keyCode,
            KeyEvent.CHAR_UNDEFINED,
        )

    private fun keyTyped(character: Char): KeyEvent =
        KeyEvent(
            source,
            KeyEvent.KEY_TYPED,
            System.currentTimeMillis(),
            0,
            KeyEvent.VK_UNDEFINED,
            character,
        )

    private fun TestScope.keyboardOutput(
        modes: String,
        capsLockState: () -> Boolean = { false },
        action: (RecordingInputHost, SwingTerminalInputController) -> Unit,
    ): String {
        val connector = MockConnector()
        val dispatcher = StandardTestDispatcher(testScheduler)
        val output =
            TerminalSession
                .create(
                    TerminalBuffers.create(10, 3),
                    connector,
                    workerDispatcher = dispatcher,
                    ioDispatcher = dispatcher,
                    cleanupDispatcher = dispatcher,
                ).use { session ->
                    session.start(10, 3)
                    connector.feedFromHost(modes.encodeToByteArray())
                    val host = RecordingInputHost(session = session)
                    SwingUtilities.invokeAndWait {
                        action(host, SwingTerminalInputController(host, SwingKeyMapper({ false }, capsLockState)))
                    }
                    runCurrent()
                    connector.writtenBytes.decodeToString()
                }
        runCurrent()
        return output
    }

    private class RecordingInputHost(
        private val hostKeyHandled: Boolean = false,
        var shellSuggestionKeyHandled: Boolean = false,
        override val session: TerminalSession? = null,
    ) : SwingTerminalInputHost {
        val hyperlinkHoverUpdates = ArrayList<Boolean>()
        var cursorBlinkResetCount = 0
        var focused = false
        var cursorRepaints = 0
        var hostKeyPressCount = 0
        var shellSuggestionKeyPressCount = 0
        var invalidationCount = 0
        var suggestionsVisible = true
        val visibilityAtInvalidation = ArrayList<Boolean>()

        override fun updatePointerModifiers(modifiers: Int) {
            hyperlinkHoverUpdates += modifiers and hyperlinkNavigationModifierMask != 0
        }

        override fun resetCursorBlink() {
            cursorBlinkResetCount++
        }

        override fun scrollToLiveViewport() {
            if (session == null) fail<Unit>("Input without a running session must not scroll")
        }

        override fun setTerminalFocused(focused: Boolean) {
            this.focused = focused
        }

        override fun repaintCursorState() {
            cursorRepaints++
        }

        override fun handleHostKeyPressed(event: KeyEvent): Boolean {
            hostKeyPressCount++
            return hostKeyHandled
        }

        override fun handleShellSuggestionKeyPressed(event: KeyEvent): Boolean {
            shellSuggestionKeyPressCount++
            if (shellSuggestionKeyHandled) event.consume()
            return shellSuggestionKeyHandled
        }

        override fun invalidateShellSuggestions(textEdit: Boolean) {
            if (!textEdit) hideShellSuggestions()
            invalidationCount++
            visibilityAtInvalidation += suggestionsVisible
        }

        var hideShellSuggestionsCount = 0

        override fun hideShellSuggestions() {
            hideShellSuggestionsCount++
            suggestionsVisible = false
        }
    }
}
