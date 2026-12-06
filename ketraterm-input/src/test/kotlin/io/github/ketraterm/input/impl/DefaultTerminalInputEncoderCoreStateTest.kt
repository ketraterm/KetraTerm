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
package io.github.ketraterm.input.impl

import io.github.ketraterm.core.TerminalBuffers
import io.github.ketraterm.input.event.*
import io.github.ketraterm.input.policy.BackspacePolicy
import io.github.ketraterm.input.policy.TerminalInputPolicy
import io.github.ketraterm.protocol.MouseEncodingMode
import io.github.ketraterm.protocol.MouseTrackingMode
import io.github.ketraterm.protocol.host.TerminalHostOutput
import io.github.ketraterm.protocol.keyboard.FormatOtherKeysMode
import io.github.ketraterm.protocol.keyboard.KittyKeyboardProgressiveFlag
import io.github.ketraterm.protocol.keyboard.ModifyOtherKeysMode
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Test

class DefaultTerminalInputEncoderCoreStateTest {
    @Test
    fun `Win32 input preserves Escape and Space across modifiers and key phases`() {
        val terminal = TerminalBuffers.create(4, 2)
        val output = RecordingHostOutput()
        val encoder = DefaultTerminalInputEncoder(terminal, output)
        val escape = TerminalKeyEvent.key(TerminalKey.ESCAPE)
        val space = TerminalKeyEvent.codepoint(' '.code)
        val shiftSpace = TerminalKeyEvent.codepoint(' '.code, TerminalModifiers.SHIFT)

        terminal.setWin32InputEnabled(true)
        encoder.encodeKey(escape)
        encoder.encodeKey(escape.copy(type = TerminalKeyEventType.RELEASE))
        encoder.encodeKey(TerminalKeyEvent.codepoint('x'.code))
        encoder.encodeKey(space)
        encoder.encodeKey(shiftSpace)
        encoder.encodeKey(shiftSpace.copy(type = TerminalKeyEventType.REPEAT))
        encoder.encodeKey(space.copy(type = TerminalKeyEventType.RELEASE))

        assertArrayEquals(
            esc("[27;1;27;1;0;1_") + esc("[27;1;27;0;0;1_") + esc("[231;0;120;1;0;1_") +
                esc("[32;57;32;1;0;1_") + esc("[32;57;32;1;16;1_") + esc("[32;57;32;1;16;1_") + esc("[32;57;32;0;0;1_"),
            output.bytes,
        )
    }

    @Test
    fun `Win32 reports navigation function keys modifier keys and Unicode text`() {
        val terminal = TerminalBuffers.create(4, 2)
        val output = RecordingHostOutput()
        val encoder = DefaultTerminalInputEncoder(terminal, output)

        terminal.setWin32InputEnabled(true)
        encoder.encodeKey(TerminalKeyEvent.key(TerminalKey.LEFT, TerminalModifiers.CTRL))
        encoder.encodeKey(TerminalKeyEvent.key(TerminalKey.NUMPAD_LEFT, TerminalModifiers.SHIFT))
        encoder.encodeKey(TerminalKeyEvent.key(TerminalKey.F24, TerminalModifiers.ALT))
        encoder.encodeKey(TerminalKeyEvent.key(TerminalKey.RIGHT_CONTROL, TerminalModifiers.CTRL))
        encoder.encodeKey(TerminalKeyEvent.key(TerminalKey.RIGHT_CONTROL, type = TerminalKeyEventType.RELEASE))
        encoder.encodeKey(TerminalKeyEvent.key(TerminalKey.RIGHT_CONTROL, TerminalModifiers.CTRL, TerminalKeyEventType.RELEASE))
        encoder.encodeKey(TerminalKeyEvent.codepoint('a'.code, TerminalModifiers.CTRL))
        encoder.encodeKey(TerminalKeyEvent.codepoint(' '.code, TerminalModifiers.CTRL))
        encoder.encodeKey(TerminalKeyEvent.codepoint('!'.code, TerminalModifiers.SHIFT))
        encoder.encodeKey(TerminalKeyEvent.codepoint(0x1f600, TerminalModifiers.ALT))
        encoder.encodeKey(TerminalKeyEvent.text("é"))

        assertArrayEquals(
            esc("[37;0;0;1;264;1_") + esc("[37;0;0;1;16;1_") + esc("[135;0;0;1;2;1_") +
                esc("[17;0;0;1;260;1_") + esc("[17;0;0;0;256;1_") + esc("[17;0;0;0;264;1_") + esc("[65;0;1;1;8;1_") +
                esc("[32;57;0;1;8;1_") + esc("[231;0;33;1;16;1_") +
                esc("[231;0;55357;1;2;1_") + esc("[231;0;56832;1;2;1_") + "é".encodeToByteArray(),
            output.bytes,
        )
    }

    @Test
    fun `Win32 Ctrl digits retain their key without emitting legacy control aliases`() {
        val terminal = TerminalBuffers.create(4, 2)
        terminal.setWin32InputEnabled(true)

        for (digit in '0'..'9') {
            val output = RecordingHostOutput()
            val encoder = DefaultTerminalInputEncoder(terminal, output)
            encoder.encodeKey(TerminalKeyEvent.codepoint(digit.code, TerminalModifiers.CTRL))
            assertArrayEquals(esc("[${digit.code};0;0;1;8;1_"), output.bytes, "Ctrl+$digit")
        }
    }

    @Test
    fun `logical Ctrl punctuation falls back to its control byte while physical keys keep their report`() {
        val terminal = TerminalBuffers.create(4, 2)
        terminal.setWin32InputEnabled(true)
        val output = RecordingHostOutput()
        val encoder = DefaultTerminalInputEncoder(terminal, output)

        for (punctuation in charArrayOf('[', '_', '?')) {
            val logical = TerminalKeyEvent.codepoint(punctuation.code, TerminalModifiers.CTRL)
            encoder.encodeKey(logical)
            encoder.encodeKey(logical.copy(unshiftedCodepoint = punctuation.code))
        }

        assertArrayEquals(
            "\u001b\u001b[231;0;91;1;8;1_\u001f\u001b[231;0;95;1;8;1_\u007f\u001b[231;0;63;1;8;1_".encodeToByteArray(),
            output.bytes,
        )
    }

    @Test
    fun `Escape and Space retain legacy and Kitty encodings outside Win32 routing`() {
        val terminal = TerminalBuffers.create(4, 2)
        val output = RecordingHostOutput()
        val encoder = DefaultTerminalInputEncoder(terminal, output)
        val escape = TerminalKeyEvent.key(TerminalKey.ESCAPE)
        val shiftSpace = TerminalKeyEvent.codepoint(' '.code, TerminalModifiers.SHIFT)

        encoder.encodeKey(escape)
        encoder.encodeKey(shiftSpace)
        terminal.setWin32InputEnabled(true)
        encoder.encodeKey(TerminalKeyEvent.key(TerminalKey.F25))
        terminal.setKittyKeyboardFlags(KittyKeyboardProgressiveFlag.REPORT_ALL_KEYS_AS_ESCAPE_CODES)
        encoder.encodeKey(escape)
        encoder.encodeKey(shiftSpace)

        assertArrayEquals(esc(" ") + esc("[1;5P") + esc("[27u") + esc("[32;2u"), output.bytes)
    }

    @Test
    fun `alternate key metadata alone preserves the negotiated Enter encoding`() {
        val terminal = TerminalBuffers.create(4, 2)
        val output = RecordingHostOutput()
        val encoder = DefaultTerminalInputEncoder(terminal, output)
        val alternate = KittyKeyboardProgressiveFlag.REPORT_ALTERNATE_KEYS
        val shiftEnter = TerminalKeyEvent.key(TerminalKey.ENTER, TerminalModifiers.SHIFT)

        terminal.setKittyKeyboardFlags(alternate)
        encoder.encodeKey(shiftEnter)
        terminal.setModifyOtherKeysMode(ModifyOtherKeysMode.MODE_2)
        encoder.encodeKey(shiftEnter)
        terminal.setWin32InputEnabled(true)
        encoder.encodeKey(shiftEnter)
        terminal.setKittyKeyboardFlags(alternate or KittyKeyboardProgressiveFlag.DISAMBIGUATE_ESCAPE_CODES)
        encoder.encodeKey(shiftEnter)

        assertArrayEquals(byteArrayOf(13) + esc("[27;2;13~") + esc("[13;28;13;1;16;1_") + esc("[13;2u"), output.bytes)
    }

    @Test
    fun `plain Kitty Backspace follows DECBKM while modified Backspace keeps its key identity`() {
        val terminal = TerminalBuffers.create(4, 2)
        val output = RecordingHostOutput()
        val encoder = DefaultTerminalInputEncoder(terminal, output)
        val backspace = TerminalKeyEvent.key(TerminalKey.BACKSPACE)
        terminal.setBackarrowKeyMode(true)
        terminal.setKittyKeyboardFlags(KittyKeyboardProgressiveFlag.DISAMBIGUATE_ESCAPE_CODES)
        encoder.encodeKey(backspace)
        encoder.encodeKey(TerminalKeyEvent.key(TerminalKey.BACKSPACE, TerminalModifiers.CTRL))
        terminal.setBackarrowKeyMode(false)
        encoder.setInputPolicy(TerminalInputPolicy(backspacePolicy = BackspacePolicy.BACKSPACE))
        encoder.encodeKey(TerminalKeyEvent.key(TerminalKey.BACKSPACE, type = TerminalKeyEventType.REPEAT))

        assertArrayEquals(byteArrayOf(8) + esc("[127;5u") + byteArrayOf(127), output.bytes)
    }

    @Test
    fun `real Kitty flag transitions keep control keys usable and report locks when requested`() {
        val terminal = TerminalBuffers.create(4, 2)
        val output = RecordingHostOutput()
        val encoder = DefaultTerminalInputEncoder(terminal, output)
        terminal.setKittyKeyboardFlags(2)
        encoder.encodeKey(TerminalKeyEvent.key(TerminalKey.ENTER, TerminalModifiers.CAPS_LOCK))
        encoder.encodeKey(TerminalKeyEvent.key(TerminalKey.TAB, TerminalModifiers.NUM_LOCK))
        terminal.setKittyKeyboardFlags(8)
        encoder.encodeKey(TerminalKeyEvent.key(TerminalKey.ENTER, TerminalModifiers.CAPS_LOCK))
        assertArrayEquals(byteArrayOf(13, 9) + esc("[13;65u"), output.bytes)
    }

    @Test
    fun `uses real core application cursor mode for keyboard encoding`() {
        val terminal = TerminalBuffers.create(width = 4, height = 2)
        val output = RecordingHostOutput()
        val encoder = DefaultTerminalInputEncoder(terminal, output)

        encoder.encodeKey(TerminalKeyEvent.key(TerminalKey.UP))
        terminal.setApplicationCursorKeys(true)
        encoder.encodeKey(TerminalKeyEvent.key(TerminalKey.UP))

        assertArrayEquals(esc("[A") + esc("OA"), output.bytes)
    }

    @Test
    fun `uses real core new line mode for enter encoding`() {
        val terminal = TerminalBuffers.create(width = 4, height = 2)
        val output = RecordingHostOutput()
        val encoder = DefaultTerminalInputEncoder(terminal, output)

        encoder.encodeKey(TerminalKeyEvent.key(TerminalKey.ENTER))
        terminal.setNewLineMode(true)
        encoder.encodeKey(TerminalKeyEvent.key(TerminalKey.ENTER))

        assertArrayEquals(byteArrayOf(0x0d, 0x0d, 0x0a), output.bytes)
    }

    @Test
    fun `uses real core application keypad mode for keypad encoding`() {
        val terminal = TerminalBuffers.create(width = 4, height = 2)
        val output = RecordingHostOutput()
        val encoder = DefaultTerminalInputEncoder(terminal, output)

        encoder.encodeKey(TerminalKeyEvent.key(TerminalKey.NUMPAD_1))
        terminal.setApplicationKeypad(true)
        encoder.encodeKey(TerminalKeyEvent.key(TerminalKey.NUMPAD_1))

        assertArrayEquals("1".encodeToByteArray() + esc("Oq"), output.bytes)
    }

    @Test
    fun `uses real core modifyOtherKeys mode for keyboard encoding`() {
        val terminal = TerminalBuffers.create(width = 4, height = 2)
        val output = RecordingHostOutput()
        val encoder = DefaultTerminalInputEncoder(terminal, output)

        encoder.encodeKey(TerminalKeyEvent.codepoint(0x00e9, TerminalModifiers.CTRL))
        terminal.setModifyOtherKeysMode(ModifyOtherKeysMode.MODE_2)
        encoder.encodeKey(TerminalKeyEvent.codepoint(0x00e9, TerminalModifiers.CTRL))
        encoder.encodeKey(TerminalKeyEvent.key(TerminalKey.ENTER, TerminalModifiers.SHIFT))

        assertArrayEquals(
            esc("[27;5;233~") + esc("[27;2;13~"),
            output.bytes,
        )
    }

    @Test
    fun `uses real core formatOtherKeys mode for CSI-u keyboard encoding`() {
        val terminal = TerminalBuffers.create(width = 4, height = 2)
        val output = RecordingHostOutput()
        val encoder = DefaultTerminalInputEncoder(terminal, output)

        terminal.setModifyOtherKeysMode(ModifyOtherKeysMode.MODE_3)
        encoder.encodeKey(TerminalKeyEvent.codepoint(' '.code))
        terminal.setFormatOtherKeysMode(FormatOtherKeysMode.CSI_U)
        encoder.encodeKey(TerminalKeyEvent.codepoint(' '.code))

        assertArrayEquals(
            esc("[27;1;32~") + esc("[32;1u"),
            output.bytes,
        )
    }

    @Test
    fun `uses real core bracketed paste mode for paste encoding`() {
        val terminal = TerminalBuffers.create(width = 4, height = 2)
        val output = RecordingHostOutput()
        val encoder = DefaultTerminalInputEncoder(terminal, output)

        encoder.encodePaste(TerminalPasteEvent("a"))
        terminal.setBracketedPasteEnabled(true)
        encoder.encodePaste(TerminalPasteEvent("b"))

        assertArrayEquals("a".encodeToByteArray() + esc("[200~") + "b".encodeToByteArray() + esc("[201~"), output.bytes)
    }

    @Test
    fun `replacement collapses active paste region only while real core bracketed mode is enabled`() {
        val terminal = TerminalBuffers.create(width = 4, height = 2)
        val output = RecordingHostOutput()
        val encoder = DefaultTerminalInputEncoder(terminal, output)

        encoder.encodeTextReplacement(TerminalTextReplacementEvent(0, 0, "a"))
        terminal.setBracketedPasteEnabled(true)
        encoder.encodeTextReplacement(TerminalTextReplacementEvent(0, 0, "b"))
        terminal.setBracketedPasteEnabled(false)
        encoder.encodeTextReplacement(TerminalTextReplacementEvent(0, 0, "c"))

        assertArrayEquals(
            "a".encodeToByteArray() + esc("[200~") + "b".encodeToByteArray() + esc("[201~") +
                esc("[200~") + esc("[201~") + "c".encodeToByteArray(),
            output.bytes,
        )
    }

    @Test
    fun `uses real core focus reporting mode for focus encoding`() {
        val terminal = TerminalBuffers.create(width = 4, height = 2)
        val output = RecordingHostOutput()
        val encoder = DefaultTerminalInputEncoder(terminal, output)

        encoder.encodeFocus(TerminalFocusEvent(focused = true))
        terminal.setFocusReportingEnabled(true)
        encoder.encodeFocus(TerminalFocusEvent(focused = true))
        encoder.encodeFocus(TerminalFocusEvent(focused = false))

        assertArrayEquals(esc("[I") + esc("[O"), output.bytes)
    }

    @Test
    fun `uses real core mouse tracking and encoding modes for mouse encoding`() {
        val terminal = TerminalBuffers.create(width = 4, height = 2)
        val output = RecordingHostOutput()
        val encoder = DefaultTerminalInputEncoder(terminal, output)

        encoder.encodeMouse(mousePress())
        terminal.setMouseTrackingMode(MouseTrackingMode.NORMAL)
        terminal.setMouseEncodingMode(MouseEncodingMode.SGR)
        encoder.encodeMouse(mousePress())

        assertArrayEquals(esc("[<0;1;1M"), output.bytes)
    }

    @Test
    fun `uses real core mouse encoding selectors`() {
        val terminal = TerminalBuffers.create(width = 4, height = 2)
        val output = RecordingHostOutput()
        val encoder = DefaultTerminalInputEncoder(terminal, output)

        terminal.setMouseTrackingMode(MouseTrackingMode.NORMAL)

        terminal.setMouseEncodingMode(MouseEncodingMode.DEFAULT)
        encoder.encodeMouse(mousePress())

        terminal.setMouseEncodingMode(MouseEncodingMode.UTF8)
        encoder.encodeMouse(mousePress())

        terminal.setMouseEncodingMode(MouseEncodingMode.SGR)
        encoder.encodeMouse(mousePress())

        terminal.setMouseEncodingMode(MouseEncodingMode.URXVT)
        encoder.encodeMouse(mousePress())

        assertArrayEquals(
            esc("[M") + byteArrayOf(32, 33, 33) +
                esc("[M") + byteArrayOf(32, 33, 33) +
                esc("[<0;1;1M") +
                esc("[32;1;1M"),
            output.bytes,
        )
    }

    @Test
    fun `uses real core mouse tracking selectors`() {
        val terminal = TerminalBuffers.create(width = 4, height = 2)
        val output = RecordingHostOutput()
        val encoder = DefaultTerminalInputEncoder(terminal, output)

        terminal.setMouseEncodingMode(MouseEncodingMode.SGR)

        terminal.setMouseTrackingMode(MouseTrackingMode.X10)
        encoder.encodeMouse(mousePress())
        encoder.encodeMouse(mouseRelease())

        terminal.setMouseTrackingMode(MouseTrackingMode.NORMAL)
        encoder.encodeMouse(mouseRelease())
        encoder.encodeMouse(mouseMotion(TerminalMouseButton.LEFT))

        terminal.setMouseTrackingMode(MouseTrackingMode.BUTTON_EVENT)
        encoder.encodeMouse(mouseMotion(TerminalMouseButton.LEFT))
        encoder.encodeMouse(mouseMotion(TerminalMouseButton.NONE))

        terminal.setMouseTrackingMode(MouseTrackingMode.ANY_EVENT)
        encoder.encodeMouse(mouseMotion(TerminalMouseButton.NONE))

        assertArrayEquals(
            esc("[<0;1;1M") +
                esc("[<0;1;1m") +
                esc("[<32;1;1M") +
                esc("[<35;1;1M"),
            output.bytes,
        )
    }

    @Test
    fun `real core disabled mouse tracking suppresses mouse encoding`() {
        val terminal = TerminalBuffers.create(width = 4, height = 2)
        val output = RecordingHostOutput()
        val encoder = DefaultTerminalInputEncoder(terminal, output)

        terminal.setMouseEncodingMode(MouseEncodingMode.SGR)
        encoder.encodeMouse(mousePress())

        assertArrayEquals(byteArrayOf(), output.bytes)
    }

    @Test
    fun `uses fresh core mode bits across consecutive mixed events`() {
        val terminal = TerminalBuffers.create(width = 4, height = 2)
        val output = RecordingHostOutput()
        val encoder = DefaultTerminalInputEncoder(terminal, output)

        encoder.encodeKey(TerminalKeyEvent.key(TerminalKey.UP))
        terminal.setApplicationCursorKeys(true)
        encoder.encodeKey(TerminalKeyEvent.key(TerminalKey.UP))
        encoder.encodePaste(TerminalPasteEvent("a"))
        terminal.setBracketedPasteEnabled(true)
        encoder.encodePaste(TerminalPasteEvent("b"))
        encoder.encodeFocus(TerminalFocusEvent(focused = true))
        terminal.setFocusReportingEnabled(true)
        encoder.encodeFocus(TerminalFocusEvent(focused = true))
        terminal.setApplicationKeypad(true)
        encoder.encodeKey(TerminalKeyEvent.key(TerminalKey.NUMPAD_1))
        terminal.setNewLineMode(true)
        encoder.encodeKey(TerminalKeyEvent.key(TerminalKey.ENTER))

        assertArrayEquals(
            esc("[A") +
                esc("OA") +
                "a".encodeToByteArray() +
                esc("[200~") +
                "b".encodeToByteArray() +
                esc("[201~") +
                esc("[I") +
                esc("Oq") +
                byteArrayOf(0x0d, 0x0a),
            output.bytes,
        )
    }

    private fun esc(textAfterEsc: String): ByteArray = byteArrayOf(0x1b) + textAfterEsc.encodeToByteArray()

    private fun mousePress(): TerminalMouseEvent =
        TerminalMouseEvent(
            column = 0,
            row = 0,
            button = TerminalMouseButton.LEFT,
            type = TerminalMouseEventType.PRESS,
        )

    private fun mouseRelease(): TerminalMouseEvent =
        TerminalMouseEvent(
            column = 0,
            row = 0,
            button = TerminalMouseButton.LEFT,
            type = TerminalMouseEventType.RELEASE,
        )

    private fun mouseMotion(button: TerminalMouseButton): TerminalMouseEvent =
        TerminalMouseEvent(
            column = 0,
            row = 0,
            button = button,
            type = TerminalMouseEventType.MOTION,
        )

    private class RecordingHostOutput : TerminalHostOutput {
        var bytes: ByteArray = ByteArray(0)
            private set

        override fun writeByte(byte: Int) {
            bytes += byte.toByte()
        }

        override fun writeBytes(
            bytes: ByteArray,
            offset: Int,
            length: Int,
        ) {
            this.bytes += bytes.copyOfRange(offset, offset + length)
        }

        override fun writeAscii(text: String) {
            bytes += text.encodeToByteArray()
        }

        override fun writeUtf8(text: String) {
            bytes += text.encodeToByteArray()
        }
    }
}
