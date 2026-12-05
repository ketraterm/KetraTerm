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
package io.github.ketraterm.input.event

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class TerminalKeyEventTest {
    @Test
    fun `creates non-printable key event`() {
        val event =
            TerminalKeyEvent.key(
                key = TerminalKey.UP,
                modifiers = TerminalModifiers.SHIFT,
            )

        assertAll(
            { assertEquals(TerminalKey.UP, event.key) },
            { assertEquals(TerminalKeyEvent.NO_CODEPOINT, event.codepoint) },
            { assertEquals(TerminalModifiers.SHIFT, event.modifiers) },
            { assertEquals(TerminalKeyEventType.PRESS, event.type) },
        )
    }

    @Test
    fun `creates printable codepoint event`() {
        val event =
            TerminalKeyEvent.codepoint(
                codepoint = 'a'.code,
                modifiers = TerminalModifiers.ALT,
            )

        assertAll(
            { assertNull(event.key) },
            { assertEquals('a'.code, event.codepoint) },
            { assertEquals(TerminalKeyEvent.NO_CODEPOINT, event.unshiftedCodepoint) },
            { assertEquals(TerminalModifiers.ALT, event.modifiers) },
        )
    }

    @Test
    fun `creates printable event with a distinct unshifted key codepoint`() {
        val event =
            TerminalKeyEvent.codepoint(
                codepoint = 'A'.code,
                modifiers = TerminalModifiers.SHIFT,
                unshiftedCodepoint = 'a'.code,
            )

        assertAll(
            { assertEquals('A'.code, event.codepoint) },
            { assertEquals('a'.code, event.unshiftedCodepoint) },
            { assertEquals(TerminalModifiers.SHIFT, event.modifiers) },
        )
    }

    @Test
    fun `creates printable event with Kitty alternate key scalars`() {
        val event =
            TerminalKeyEvent.codepoint(
                codepoint = '+'.code,
                modifiers = TerminalModifiers.SHIFT or TerminalModifiers.CTRL,
                unshiftedCodepoint = '='.code,
                shiftedCodepoint = '+'.code,
                baseLayoutCodepoint = '='.code,
            )

        assertAll(
            { assertEquals('+'.code, event.shiftedCodepoint) },
            { assertEquals('='.code, event.baseLayoutCodepoint) },
        )
    }

    @Test
    fun `rejects shifted alternate key without Shift`() {
        assertThrows(IllegalArgumentException::class.java) {
            TerminalKeyEvent.codepoint('a'.code, shiftedCodepoint = 'A'.code)
        }
    }

    @Test
    fun `rejects control codepoints in associated text`() {
        assertThrows(IllegalArgumentException::class.java) {
            TerminalKeyEvent.codepoint('a'.code, associatedText = "a\u001b")
        }
    }

    @Test
    fun `creates text-only input without physical key identity`() {
        val event = TerminalKeyEvent.text("å")

        assertAll(
            { assertEquals(TerminalKeyEvent.TEXT_ONLY_CODEPOINT, event.codepoint) },
            { assertEquals("å", event.associatedText) },
        )
    }

    @Test
    fun `text-only input rejects empty text controls and malformed UTF16`() {
        for (text in listOf("", "a\u0000", "a\u001b", "a\u007f", "a\u0085", "a\u009b", "a\uD800", "a\uDC00")) {
            assertThrows(IllegalArgumentException::class.java) { TerminalKeyEvent.text(text) }
        }
    }

    @Test
    fun `preserves an explicit physical lifecycle phase`() {
        val event = TerminalKeyEvent.key(TerminalKey.UP, type = TerminalKeyEventType.RELEASE)

        assertEquals(TerminalKeyEventType.RELEASE, event.type)
    }

    @Test
    fun `rejects invalid modifier bits`() {
        assertThrows(IllegalArgumentException::class.java) {
            TerminalKeyEvent.key(
                key = TerminalKey.ENTER,
                modifiers = 1 shl 12,
            )
        }
    }

    @Test
    fun `rejects neither key nor codepoint`() {
        assertThrows(IllegalArgumentException::class.java) {
            TerminalKeyEvent()
        }
    }

    @Test
    fun `rejects both key and codepoint`() {
        assertThrows(IllegalArgumentException::class.java) {
            TerminalKeyEvent(
                key = TerminalKey.ENTER,
                codepoint = 'x'.code,
            )
        }
    }

    @Test
    fun `rejects unshifted codepoint on a non-printable key event`() {
        assertThrows(IllegalArgumentException::class.java) {
            TerminalKeyEvent(
                key = TerminalKey.ENTER,
                unshiftedCodepoint = 'a'.code,
            )
        }
    }

    @Test
    fun `only decimal presses and repeats can associate one printable BMP character with a named key`() {
        assertEquals(",", TerminalKeyEvent(key = TerminalKey.NUMPAD_DECIMAL, associatedText = ",").associatedText)
        assertEquals(
            "\u066b",
            TerminalKeyEvent(
                key = TerminalKey.NUMPAD_DECIMAL,
                associatedText = "\u066b",
                type = TerminalKeyEventType.REPEAT,
            ).associatedText,
        )
        for (text in listOf("", ".,", "\u0001", "\u0085", "\ud83d\ude00")) {
            assertThrows(IllegalArgumentException::class.java) {
                TerminalKeyEvent(key = TerminalKey.NUMPAD_DECIMAL, associatedText = text)
            }
        }
        assertThrows(IllegalArgumentException::class.java) {
            TerminalKeyEvent(key = TerminalKey.NUMPAD_DECIMAL, associatedText = ",", type = TerminalKeyEventType.RELEASE)
        }
        assertThrows(IllegalArgumentException::class.java) {
            TerminalKeyEvent(key = TerminalKey.F1, associatedText = ",")
        }
    }

    @Test
    fun `rejects surrogate codepoint`() {
        assertThrows(IllegalArgumentException::class.java) {
            TerminalKeyEvent.codepoint(0xd800)
        }
    }

    @Test
    fun `rejects codepoint above Unicode scalar range`() {
        assertThrows(IllegalArgumentException::class.java) {
            TerminalKeyEvent.codepoint(0x110000)
        }
    }

    @Test
    fun `rejects C0 control codepoint`() {
        assertThrows(IllegalArgumentException::class.java) {
            TerminalKeyEvent.codepoint(0x001b)
        }
    }

    @Test
    fun `rejects DEL codepoint`() {
        assertThrows(IllegalArgumentException::class.java) {
            TerminalKeyEvent.codepoint(0x007f)
        }
    }

    @Test
    fun `rejects invalid unshifted codepoint`() {
        assertThrows(IllegalArgumentException::class.java) {
            TerminalKeyEvent.codepoint(
                codepoint = 'a'.code,
                unshiftedCodepoint = 0xd800,
            )
        }
    }

    @Test
    fun `accepts ASCII printable codepoint`() {
        val event = TerminalKeyEvent.codepoint('~'.code)

        assertEquals('~'.code, event.codepoint)
    }

    @Test
    fun `accepts emoji scalar codepoint`() {
        val event = TerminalKeyEvent.codepoint(0x1f600)

        assertEquals(0x1f600, event.codepoint)
    }
}
