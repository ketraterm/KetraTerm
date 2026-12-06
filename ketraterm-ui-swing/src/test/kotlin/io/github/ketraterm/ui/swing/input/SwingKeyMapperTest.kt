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

import io.github.ketraterm.input.event.TerminalKey
import io.github.ketraterm.input.event.TerminalKeyEvent
import io.github.ketraterm.input.event.TerminalKeyEventType
import io.github.ketraterm.input.event.TerminalModifiers
import java.awt.Canvas
import java.awt.HeadlessException
import java.awt.event.KeyEvent
import javax.swing.SwingUtilities
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class SwingKeyMapperTest {
    @Test
    fun `mapped symbolic keys preserve physical lifecycle at every supported location`() {
        val codes =
            buildList {
                addAll(KeyEvent.VK_F1..KeyEvent.VK_F12)
                addAll(KeyEvent.VK_F13..KeyEvent.VK_F24)
                addAll(KeyEvent.VK_NUMPAD0..KeyEvent.VK_NUMPAD9)
                addAll(
                    listOf(
                        KeyEvent.VK_UP,
                        KeyEvent.VK_DOWN,
                        KeyEvent.VK_LEFT,
                        KeyEvent.VK_RIGHT,
                        KeyEvent.VK_HOME,
                        KeyEvent.VK_END,
                        KeyEvent.VK_PAGE_UP,
                        KeyEvent.VK_PAGE_DOWN,
                        KeyEvent.VK_INSERT,
                        KeyEvent.VK_DELETE,
                        KeyEvent.VK_BACK_SPACE,
                        KeyEvent.VK_ENTER,
                        KeyEvent.VK_TAB,
                        KeyEvent.VK_ESCAPE,
                        KeyEvent.VK_CAPS_LOCK,
                        KeyEvent.VK_SCROLL_LOCK,
                        KeyEvent.VK_NUM_LOCK,
                        KeyEvent.VK_PRINTSCREEN,
                        KeyEvent.VK_PAUSE,
                        KeyEvent.VK_CONTEXT_MENU,
                        KeyEvent.VK_SHIFT,
                        KeyEvent.VK_CONTROL,
                        KeyEvent.VK_ALT,
                        KeyEvent.VK_META,
                        KeyEvent.VK_WINDOWS,
                        KeyEvent.VK_DECIMAL,
                        KeyEvent.VK_DIVIDE,
                        KeyEvent.VK_MULTIPLY,
                        KeyEvent.VK_SUBTRACT,
                        KeyEvent.VK_ADD,
                    ),
                )
            }
        for (code in codes) {
            for (location in KeyEvent.KEY_LOCATION_UNKNOWN..KeyEvent.KEY_LOCATION_NUMPAD) {
                val label = "key=$code location=$location"
                val press = mapper.keyPressed(pressed(code, keyLocation = location)) ?: mapper.takeDeferredPress()
                assertEquals(TerminalKeyEventType.PRESS, press?.type, label)
                val repeat = mapper.keyPressed(pressed(code, keyLocation = location)) ?: mapper.takeDeferredPress()
                assertEquals(TerminalKeyEventType.REPEAT, repeat?.type, label)
                val release = mapper.keyReleased(released(code, keyLocation = location))
                assertEquals(TerminalKeyEventType.RELEASE, release?.type, label)
                assertEquals(press?.key, release?.key, label)
                assertNull(mapper.keyReleased(released(code, keyLocation = location)), label)
            }
        }
        assertEquals(
            TerminalKeyEventType.PRESS,
            mapper.keyPressed(pressed(KeyEvent.VK_SHIFT, keyLocation = KeyEvent.KEY_LOCATION_LEFT))?.type,
        )
        assertEquals(
            TerminalKeyEventType.PRESS,
            mapper.keyPressed(pressed(KeyEvent.VK_SHIFT, keyLocation = KeyEvent.KEY_LOCATION_RIGHT))?.type,
        )
    }

    @Test
    fun `decimal uses typed text and a missing typed event falls back once`() {
        val press = pressed(KeyEvent.VK_DECIMAL, keyLocation = KeyEvent.KEY_LOCATION_NUMPAD)
        val release = released(KeyEvent.VK_DECIMAL, keyLocation = KeyEvent.KEY_LOCATION_NUMPAD)

        assertNull(mapper.keyPressed(press))
        val comma = mapper.keyTyped(typed(','))
        assertEquals(TerminalKey.NUMPAD_DECIMAL, comma?.key)
        assertEquals(TerminalKeyEventType.PRESS, comma?.type)
        assertEquals(",", comma?.associatedText)
        assertNull(mapper.takeDeferredPress())

        assertNull(mapper.keyPressed(press))
        val fallback = mapper.takeDeferredPress()
        assertEquals(TerminalKey.NUMPAD_DECIMAL, fallback?.key)
        assertEquals(TerminalKeyEventType.REPEAT, fallback?.type)
        assertNull(fallback?.associatedText)
        assertNull(mapper.keyTyped(typed(',')))
        assertEquals(TerminalKeyEventType.RELEASE, mapper.keyReleased(release)?.type)
    }

    @Test
    fun `reset discards held keys surrogate halves and keypad suppression`() {
        mapper.keyPressed(pressed(KeyEvent.VK_UP))
        mapper.keyTyped(typed('\uD83D'))
        mapper.resetInput()
        assertNull(mapper.keyReleased(released(KeyEvent.VK_UP)))
        assertNull(mapper.keyTyped(typed('\uDE00')))
        assertEquals(TerminalKeyEventType.PRESS, mapper.keyPressed(pressed(KeyEvent.VK_UP))?.type)
        mapper.keyPressed(pressed(KeyEvent.VK_NUMPAD7))
        mapper.resetInput()
        assertEquals('7'.code, mapper.keyTyped(typed('7'))?.codepoint)
    }

    private val source = Canvas()
    private val mapper = SwingKeyMapper(numLockState = { false }, capsLockState = { false })

    @Test
    fun `samples Num Lock for keypad lifecycle events without querying ordinary text`() =
        SwingUtilities.invokeAndWait {
            var enabled = false
            var reads = 0
            val mapper =
                SwingKeyMapper(numLockState = {
                    reads++
                    enabled
                })
            mapper.keyPressed(pressed(KeyEvent.VK_UP))
            mapper.keyTyped(typed('a'))
            assertEquals(0, reads)

            val press = mapper.keyPressed(pressed(KeyEvent.VK_NUMPAD7))
            enabled = true
            val repeat = mapper.keyPressed(pressed(KeyEvent.VK_NUMPAD7, modifiers = KeyEvent.ALT_DOWN_MASK))
            val release = mapper.keyReleased(released(KeyEvent.VK_NUMPAD7))
            assertEquals(TerminalModifiers.NONE, press?.modifiers)
            assertEquals(TerminalModifiers.NUM_LOCK or TerminalModifiers.ALT, repeat?.modifiers)
            assertEquals(TerminalModifiers.NUM_LOCK, release?.modifiers)
            assertEquals(TerminalKeyEventType.REPEAT, repeat?.type)
            assertEquals(TerminalKeyEventType.RELEASE, release?.type)
            assertEquals(3, reads)
        }

    @Test
    fun `unsupported and headless Num Lock queries disable sampling without inventing state`() =
        SwingUtilities.invokeAndWait {
            for (failure in listOf(UnsupportedOperationException(), HeadlessException())) {
                var reads = 0
                val mapper =
                    SwingKeyMapper(numLockState = {
                        reads++
                        throw failure
                    })
                val press = mapper.keyPressed(pressed(KeyEvent.VK_NUMPAD7, modifiers = KeyEvent.SHIFT_DOWN_MASK))
                val repeat = mapper.keyPressed(pressed(KeyEvent.VK_NUMPAD7))
                val release = mapper.keyReleased(released(KeyEvent.VK_NUMPAD7))
                assertEquals(TerminalModifiers.SHIFT, press?.modifiers)
                assertEquals(TerminalModifiers.NONE, repeat?.modifiers)
                assertEquals(TerminalModifiers.NONE, release?.modifiers)
                assertEquals(1, reads)
            }
        }

    @Test
    fun mapsPrintableTypedCharacter() {
        val mapped = mapper.keyTyped(typed('a'))

        assertEquals('a'.code, mapped?.codepoint)
        assertEquals(TerminalModifiers.NONE, mapped?.modifiers)
    }

    @Test
    fun ignoresTypedControlCharacter() {
        assertNull(mapper.keyTyped(typed('\u0003')))
    }

    @Test
    fun mapsTypedSupplementaryCharacterFromSurrogatePair() {
        val chars = Character.toChars(0x1F680)

        assertNull(mapper.keyTyped(typed(chars[0], modifiers = KeyEvent.SHIFT_DOWN_MASK)))
        val mapped = mapper.keyTyped(typed(chars[1]))

        assertEquals(0x1F680, mapped?.codepoint)
        assertEquals(TerminalModifiers.SHIFT, mapped?.modifiers)
    }

    @Test
    fun ignoresTypedLowSurrogateWithoutHighSurrogate() {
        val low = Character.toChars(0x1F680)[1]

        assertNull(mapper.keyTyped(typed(low)))
    }

    @Test
    fun dropsPendingHighSurrogateWhenNextTypedCharacterIsNotLowSurrogate() {
        val high = Character.toChars(0x1F680)[0]

        assertNull(mapper.keyTyped(typed(high)))
        val mapped = mapper.keyTyped(typed('x'))

        assertEquals('x'.code, mapped?.codepoint)
    }

    @Test
    fun mapsArrowPressedKey() {
        val mapped = mapper.keyPressed(pressed(KeyEvent.VK_UP))

        assertEquals(TerminalKey.UP, mapped?.key)
        assertEquals(TerminalModifiers.NONE, mapped?.modifiers)
    }

    @Test
    fun mapsPhysicalKeyLifecycleWithoutInferringUnobservedReleases() {
        val press = mapper.keyPressed(pressed(KeyEvent.VK_UP))
        val repeat = mapper.keyPressed(pressed(KeyEvent.VK_UP))
        val release = mapper.keyReleased(released(KeyEvent.VK_UP))

        assertEquals(TerminalKeyEventType.PRESS, press?.type)
        assertEquals(TerminalKeyEventType.REPEAT, repeat?.type)
        assertEquals(TerminalKeyEventType.RELEASE, release?.type)
        assertNull(mapper.keyReleased(released(KeyEvent.VK_UP)))
    }

    @Test
    fun mapsHeldBackspaceAndDeletePressesAsRepeats() {
        val backspacePress = mapper.keyPressed(pressed(KeyEvent.VK_BACK_SPACE))
        val backspaceRepeat = mapper.keyPressed(pressed(KeyEvent.VK_BACK_SPACE))
        val deletePress = mapper.keyPressed(pressed(KeyEvent.VK_DELETE))
        val deleteRepeat = mapper.keyPressed(pressed(KeyEvent.VK_DELETE))

        assertEquals(TerminalKey.BACKSPACE, backspacePress?.key)
        assertEquals(TerminalKeyEventType.PRESS, backspacePress?.type)
        assertEquals(TerminalKey.BACKSPACE, backspaceRepeat?.key)
        assertEquals(TerminalKeyEventType.REPEAT, backspaceRepeat?.type)
        assertEquals(TerminalKey.DELETE, deletePress?.key)
        assertEquals(TerminalKeyEventType.PRESS, deletePress?.type)
        assertEquals(TerminalKey.DELETE, deleteRepeat?.key)
        assertEquals(TerminalKeyEventType.REPEAT, deleteRepeat?.type)
    }

    @Test
    fun tracksLeftAndRightPhysicalModifierLifecycleIndependently() {
        mapper.keyPressed(pressed(KeyEvent.VK_SHIFT, keyLocation = KeyEvent.KEY_LOCATION_LEFT))
        mapper.keyPressed(pressed(KeyEvent.VK_SHIFT, keyLocation = KeyEvent.KEY_LOCATION_RIGHT))

        val leftRelease = mapper.keyReleased(released(KeyEvent.VK_SHIFT, keyLocation = KeyEvent.KEY_LOCATION_LEFT))
        val rightRelease = mapper.keyReleased(released(KeyEvent.VK_SHIFT, keyLocation = KeyEvent.KEY_LOCATION_RIGHT))

        assertEquals(TerminalKey.LEFT_SHIFT, leftRelease?.key)
        assertEquals(TerminalKey.RIGHT_SHIFT, rightRelease?.key)
        assertEquals(TerminalKeyEventType.RELEASE, leftRelease?.type)
        assertEquals(TerminalKeyEventType.RELEASE, rightRelease?.type)
    }

    @Test
    fun mapsExtendedFunctionPressedKey() {
        val mapped = mapper.keyPressed(pressed(KeyEvent.VK_F24))

        assertEquals(TerminalKey.F24, mapped?.key)
    }

    @Test
    fun mapsLockAndPhysicalModifierPressedKeys() {
        assertEquals(TerminalKey.CAPS_LOCK, mapper.keyPressed(pressed(KeyEvent.VK_CAPS_LOCK))?.key)
        assertEquals(
            TerminalKey.RIGHT_SHIFT,
            mapper.keyPressed(pressed(KeyEvent.VK_SHIFT, keyLocation = KeyEvent.KEY_LOCATION_RIGHT))?.key,
        )
        assertEquals(
            TerminalKey.LEFT_SUPER,
            mapper.keyPressed(pressed(KeyEvent.VK_WINDOWS, keyLocation = KeyEvent.KEY_LOCATION_LEFT))?.key,
        )
    }

    @Test
    fun mapsKeypadEnterAndBothArrowFormsOnPressAndRelease() {
        val numpad = KeyEvent.KEY_LOCATION_NUMPAD
        val standard = KeyEvent.KEY_LOCATION_STANDARD
        for ((code, location, expected) in listOf(
            Triple(KeyEvent.VK_ENTER, standard, TerminalKey.ENTER),
            Triple(KeyEvent.VK_ENTER, numpad, TerminalKey.NUMPAD_ENTER),
            Triple(KeyEvent.VK_UP, numpad, TerminalKey.NUMPAD_UP),
            Triple(KeyEvent.VK_DOWN, numpad, TerminalKey.NUMPAD_DOWN),
            Triple(KeyEvent.VK_LEFT, numpad, TerminalKey.NUMPAD_LEFT),
            Triple(KeyEvent.VK_RIGHT, numpad, TerminalKey.NUMPAD_RIGHT),
            Triple(KeyEvent.VK_KP_UP, KeyEvent.KEY_LOCATION_UNKNOWN, TerminalKey.NUMPAD_UP),
            Triple(KeyEvent.VK_KP_DOWN, KeyEvent.KEY_LOCATION_UNKNOWN, TerminalKey.NUMPAD_DOWN),
            Triple(KeyEvent.VK_KP_LEFT, KeyEvent.KEY_LOCATION_UNKNOWN, TerminalKey.NUMPAD_LEFT),
            Triple(KeyEvent.VK_KP_RIGHT, KeyEvent.KEY_LOCATION_UNKNOWN, TerminalKey.NUMPAD_RIGHT),
        )) {
            assertEquals(expected, mapper.keyPressed(pressed(code, keyLocation = location))?.key)
            assertEquals(expected, mapper.keyReleased(released(code, keyLocation = location))?.key)
        }
    }

    @Test
    fun mapsNumpadNavigationFromKeyLocation() {
        val mapped = mapper.keyPressed(pressed(KeyEvent.VK_END, keyLocation = KeyEvent.KEY_LOCATION_NUMPAD))

        assertEquals(TerminalKey.NUMPAD_END, mapped?.key)
    }

    @Test
    fun mapsNumpadPressedKeyAndSuppressesFollowingTypedCharacter() {
        val mapped = mapper.keyPressed(pressed(KeyEvent.VK_NUMPAD1))

        assertEquals(TerminalKey.NUMPAD_1, mapped?.key)
        assertEquals(TerminalModifiers.NONE, mapped?.modifiers)
        assertNull(mapper.keyTyped(typed('1')))
    }

    @Test
    fun clearsPendingNumpadTypedSuppressionWhenAnotherKeyIsPressedFirst() {
        assertEquals(TerminalKey.NUMPAD_1, mapper.keyPressed(pressed(KeyEvent.VK_NUMPAD1))?.key)
        assertNull(mapper.keyPressed(pressed(KeyEvent.VK_A)))

        val mapped = mapper.keyTyped(typed('a'))

        assertEquals('a'.code, mapped?.codepoint)
    }

    @Test
    fun mapsCtrlLetterAsPrintableShortcut() {
        val mapped =
            mapper.keyPressed(
                pressed(KeyEvent.VK_C, modifiers = KeyEvent.CTRL_DOWN_MASK),
            )

        assertEquals('c'.code, mapped?.codepoint)
        assertEquals(TerminalModifiers.CTRL, mapped?.modifiers)
    }

    @Test
    fun `reports a shortcut release even when its modifier was released first`() {
        val press = pressed(KeyEvent.VK_A, modifiers = KeyEvent.CTRL_DOWN_MASK)
        assertEquals(TerminalKeyEventType.PRESS, mapper.keyPressed(press)?.type)
        assertEquals(TerminalKeyEventType.REPEAT, mapper.keyPressed(press)?.type)

        val release = mapper.keyReleased(released(KeyEvent.VK_A))
        assertEquals(TerminalKeyEventType.RELEASE, release?.type)
        assertEquals('a'.code, release?.unshiftedCodepoint)
        assertEquals(TerminalModifiers.NONE, release?.modifiers)
        assertNull(mapper.keyReleased(released(KeyEvent.VK_A)))
    }

    @Test
    fun `a pending shortcut does not swallow AltGr text or a later ordinary keystroke`() {
        val ctrl = KeyEvent.CTRL_DOWN_MASK
        val altGr = ctrl or KeyEvent.ALT_DOWN_MASK or KeyEvent.ALT_GRAPH_DOWN_MASK
        mapper.keyPressed(pressed(KeyEvent.VK_SLASH, modifiers = ctrl))
        assertEquals('@'.code, mapper.keyTyped(typed('@', modifiers = altGr))?.codepoint)

        mapper.keyPressed(pressed(KeyEvent.VK_PERIOD, modifiers = ctrl))
        mapper.keyPressed(pressed(KeyEvent.VK_A))
        assertEquals('a'.code, mapper.keyTyped(typed('a'))?.codepoint)
    }

    @Test
    fun mapsCtrlNumberShortcutsWithoutLosingTheirPhysicalDigitIdentity() {
        for (keyCode in KeyEvent.VK_0..KeyEvent.VK_9) {
            val mapped = mapper.keyPressed(pressed(keyCode, modifiers = KeyEvent.CTRL_DOWN_MASK))

            assertEquals('0'.code + keyCode - KeyEvent.VK_0, mapped?.codepoint)
            assertEquals(TerminalModifiers.CTRL, mapped?.modifiers)
        }
    }

    @Test
    fun `paired printable events preserve observed press repeat and release`() {
        val shift = KeyEvent.SHIFT_DOWN_MASK
        assertNull(mapper.keyPressed(pressed(KeyEvent.VK_A, modifiers = shift)))
        val first = mapper.keyTyped(typed('A', modifiers = shift))
        assertEquals('a'.code, first?.unshiftedCodepoint)
        assertEquals(TerminalKeyEventType.PRESS, first?.type)
        assertEquals(TerminalKeyEvent.NO_CODEPOINT, mapper.keyTyped(typed('A', modifiers = shift))?.unshiftedCodepoint)

        assertNull(mapper.keyPressed(pressed(KeyEvent.VK_A, modifiers = shift)))
        val repeated = mapper.keyTyped(typed('A', modifiers = shift))
        assertEquals('a'.code, repeated?.unshiftedCodepoint)
        assertEquals(TerminalKeyEventType.REPEAT, repeated?.type)

        val released = mapper.keyReleased(released(KeyEvent.VK_A))
        assertEquals('a'.code, released?.unshiftedCodepoint)
        assertEquals('A'.code, released?.codepoint)
        assertEquals(TerminalModifiers.NONE, released?.modifiers)
        assertEquals(TerminalKeyEventType.RELEASE, released?.type)
        assertNull(mapper.keyReleased(released(KeyEvent.VK_A)))
    }

    @Test
    fun `ignores stale key identity after another press release or focus reset`() {
        val shift = KeyEvent.SHIFT_DOWN_MASK

        mapper.keyPressed(pressed(KeyEvent.VK_2, modifiers = shift))
        mapper.keyPressed(pressed(KeyEvent.VK_F5, modifiers = shift))
        assertEquals(TerminalKeyEvent.NO_CODEPOINT, mapper.keyTyped(typed('@', modifiers = shift))?.unshiftedCodepoint)

        mapper.keyPressed(pressed(KeyEvent.VK_2, modifiers = shift))
        assertNull(mapper.keyReleased(released(KeyEvent.VK_2, modifiers = shift)))
        assertEquals(TerminalKeyEvent.NO_CODEPOINT, mapper.keyTyped(typed('@', modifiers = shift))?.unshiftedCodepoint)

        mapper.keyPressed(pressed(KeyEvent.VK_2, modifiers = shift))
        mapper.resetInput()
        assertEquals(TerminalKeyEvent.NO_CODEPOINT, mapper.keyTyped(typed('@', modifiers = shift))?.unshiftedCodepoint)
    }

    @Test
    fun `composed text and changed modifiers do not inherit an unrelated key identity`() {
        val shift = KeyEvent.SHIFT_DOWN_MASK
        mapper.keyPressed(pressed(KeyEvent.VK_E, modifiers = shift))
        val composed = mapper.keyTyped(typed('É', modifiers = shift))
        assertEquals('É'.code, composed?.codepoint)
        assertEquals(TerminalKeyEvent.NO_CODEPOINT, composed?.unshiftedCodepoint)

        mapper.keyPressed(pressed(KeyEvent.VK_2, modifiers = shift))
        assertEquals(TerminalKeyEvent.NO_CODEPOINT, mapper.keyTyped(typed('@'))?.unshiftedCodepoint)

        mapper.keyPressed(pressed(KeyEvent.VK_2, modifiers = shift))
        assertEquals(TerminalKeyEvent.NO_CODEPOINT, mapper.keyTyped(typed(' ', modifiers = shift))?.unshiftedCodepoint)
    }

    @Test
    fun `prefers the layout-aware key code for typed text`() {
        val shift = KeyEvent.SHIFT_DOWN_MASK
        val press =
            object : KeyEvent(source, KEY_PRESSED, 0L, shift, VK_1, '1', KEY_LOCATION_STANDARD) {
                override fun getExtendedKeyCode(): Int = VK_AMPERSAND
            }

        assertNull(mapper.keyPressed(press))
        val typed = mapper.keyTyped(typed('1', modifiers = shift))
        assertEquals('1'.code, typed?.codepoint)
        assertEquals('&'.code, typed?.unshiftedCodepoint)
        assertEquals('&'.code, mapper.keyReleased(released(KeyEvent.VK_1))?.unshiftedCodepoint)
    }

    @Test
    fun ignoresAltGrKeyPressedForPrintableCharacters() {
        val modifiers = KeyEvent.CTRL_DOWN_MASK or KeyEvent.ALT_DOWN_MASK or KeyEvent.ALT_GRAPH_DOWN_MASK
        val mapped = mapper.keyPressed(pressed(KeyEvent.VK_0, modifiers = modifiers))
        assertNull(mapped)
    }

    @Test
    fun mapsAltGrKeyTypedCharacterWithoutCtrlAltModifiers() {
        val modifiers = KeyEvent.CTRL_DOWN_MASK or KeyEvent.ALT_DOWN_MASK or KeyEvent.ALT_GRAPH_DOWN_MASK
        val mapped = mapper.keyTyped(typed('@', modifiers = modifiers))

        assertEquals('@'.code, mapped?.codepoint)
        assertEquals(TerminalModifiers.NONE, mapped?.modifiers)
    }

    @Test
    fun mapsShiftAltGrKeyTypedCharacterWithShiftModifier() {
        val modifiers = KeyEvent.CTRL_DOWN_MASK or KeyEvent.ALT_DOWN_MASK or KeyEvent.ALT_GRAPH_DOWN_MASK or KeyEvent.SHIFT_DOWN_MASK
        mapper.keyPressed(pressed(KeyEvent.VK_2, modifiers = modifiers))
        val mapped = mapper.keyTyped(typed('Ω', modifiers = modifiers))

        assertEquals('Ω'.code, mapped?.codepoint)
        assertEquals(TerminalModifiers.SHIFT, mapped?.modifiers)
        assertEquals(TerminalKeyEvent.NO_CODEPOINT, mapped?.unshiftedCodepoint)
    }

    private fun typed(
        char: Char,
        modifiers: Int = 0,
    ): KeyEvent =
        KeyEvent(
            source,
            KeyEvent.KEY_TYPED,
            0L,
            modifiers,
            KeyEvent.VK_UNDEFINED,
            char,
        )

    private fun pressed(
        keyCode: Int,
        modifiers: Int = 0,
        keyLocation: Int = KeyEvent.KEY_LOCATION_STANDARD,
    ): KeyEvent =
        KeyEvent(
            source,
            KeyEvent.KEY_PRESSED,
            0L,
            modifiers,
            keyCode,
            KeyEvent.CHAR_UNDEFINED,
            keyLocation,
        )

    private fun released(
        keyCode: Int,
        modifiers: Int = 0,
        keyLocation: Int = KeyEvent.KEY_LOCATION_STANDARD,
    ): KeyEvent =
        KeyEvent(
            source,
            KeyEvent.KEY_RELEASED,
            0L,
            modifiers,
            keyCode,
            KeyEvent.CHAR_UNDEFINED,
            keyLocation,
        )
}
