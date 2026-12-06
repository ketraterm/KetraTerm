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
import io.github.ketraterm.core.api.TerminalInputState
import io.github.ketraterm.host.HostCommandAdapter
import io.github.ketraterm.input.TerminalInputEncoders
import io.github.ketraterm.parser.api.TerminalParsers
import io.github.ketraterm.protocol.host.TerminalHostOutput
import io.github.ketraterm.protocol.keyboard.KittyKeyboardProgressiveFlag
import org.junit.jupiter.api.Test
import java.awt.Canvas
import java.awt.event.KeyEvent
import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets
import javax.swing.SwingUtilities
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SwingKeyboardEncodingTest {
    @Test
    fun `shifted printable keys keep their identity and typed character across modes`() =
        onEdt {
            val fixture = Fixture(KittyKeyboardProgressiveFlag.ENCODER_SUPPORTED_MASK) { false }
            val shift = KeyEvent.SHIFT_DOWN_MASK
            val altShift = KeyEvent.ALT_DOWN_MASK or shift

            assertEquals("A", fixture.printableStroke(KeyEvent.VK_A, 'A', shift))
            assertEquals("@", fixture.printableStroke(KeyEvent.VK_2, '@', shift))
            assertEquals("\u001bA", fixture.printableStroke(KeyEvent.VK_A, 'A', altShift))

            fixture.receive("\u001b[=1u")
            assertEquals("A", fixture.printableStroke(KeyEvent.VK_A, 'A', shift))
            assertEquals("@", fixture.printableStroke(KeyEvent.VK_2, '@', shift))
            assertEquals("\u001b[97;4u", fixture.printableStroke(KeyEvent.VK_A, 'A', altShift))

            fixture.receive("\u001b[=8u")
            assertEquals("\u001b[97;2u", fixture.printableStroke(KeyEvent.VK_A, 'A', shift))
            assertEquals("\u001b[50;2u", fixture.printableStroke(KeyEvent.VK_2, '@', shift))
            assertEquals("\u001b[32;2u", fixture.printableStroke(KeyEvent.VK_SPACE, ' ', shift))
            assertEquals("\u001b[59;2u", fixture.printableStroke(KeyEvent.VK_SEMICOLON, ':', shift))

            fixture.receive("\u001b[=10u")
            assertEquals("\u001b[97;2:1u\u001b[97;2:3u", fixture.printableStroke(KeyEvent.VK_A, 'A', shift))

            fixture.receive("\u001b[=0u\u001b[?9001h")
            assertEquals("\u001b[65;0;65;1;16;1_\u001b[65;0;65;0;16;1_", fixture.printableStroke(KeyEvent.VK_A, 'A', shift))
            assertEquals("\u001b[50;0;64;1;16;1_\u001b[50;0;64;0;16;1_", fixture.printableStroke(KeyEvent.VK_2, '@', shift))
            assertEquals("\u001b[32;57;32;1;16;1_\u001b[32;57;32;0;16;1_", fixture.printableStroke(KeyEvent.VK_SPACE, ' ', shift))
            assertEquals("\u001b[65;0;65;1;18;1_\u001b[65;0;65;0;18;1_", fixture.printableStroke(KeyEvent.VK_A, 'A', altShift))
        }

    @Test
    fun `decimal retains its keypad identity and uses the typed separator when the protocol carries text`() =
        onEdt {
            var numLock = true
            val fixture = Fixture(KittyKeyboardProgressiveFlag.ENCODER_SUPPORTED_MASK) { numLock }
            assertEquals(",", fixture.stroke(KeyEvent.VK_DECIMAL, ','))
            fixture.receive("\u001b=")
            numLock = false
            assertEquals("\u001bOn", fixture.stroke(KeyEvent.VK_DECIMAL, ','))

            fixture.receive("\u001b[?9001h")
            numLock = true
            assertEquals("\u001b[110;0;44;1;32;1_\u001b[110;0;0;0;32;1_", fixture.stroke(KeyEvent.VK_DECIMAL, ','))

            fixture.receive("\u001b[=1u")
            assertEquals("\u001b[57409;129u", fixture.stroke(KeyEvent.VK_DECIMAL, ','))
            fixture.receive("\u001b[=24u")
            assertEquals("\u001b[57409;129;44u", fixture.stroke(KeyEvent.VK_DECIMAL, ','))
        }

    @Test
    fun `Ctrl punctuation keeps its identity until the negotiated encoder writes it`() =
        onEdt {
            val fixture = Fixture { false }

            assertEquals("\u001b", fixture.ctrlStroke(KeyEvent.VK_OPEN_BRACKET, '\u001b'))
            assertEquals("\u007f", fixture.ctrlStroke(KeyEvent.VK_SLASH, '/'))
            assertEquals("\u001f", fixture.ctrlStroke(KeyEvent.VK_MINUS, '-'))
            assertEquals("", fixture.ctrlStroke(KeyEvent.VK_PERIOD, '.'))

            fixture.receive("\u001b[?9001h")
            assertEquals("\u001b[231;0;91;1;8;1_\u001b[231;0;91;0;8;1_", fixture.ctrlStroke(KeyEvent.VK_OPEN_BRACKET, '\u001b'))
            assertEquals("\u001b[231;0;47;1;8;1_\u001b[231;0;47;0;8;1_", fixture.ctrlStroke(KeyEvent.VK_SLASH, '/'))
            assertEquals("\u001b[231;0;45;1;8;1_\u001b[231;0;45;0;8;1_", fixture.ctrlStroke(KeyEvent.VK_MINUS, '-'))
            assertEquals("\u001b[231;0;46;1;8;1_\u001b[231;0;46;0;8;1_", fixture.ctrlStroke(KeyEvent.VK_PERIOD, '.'))
            assertEquals("\u001b[231;0;44;1;8;1_\u001b[231;0;44;0;8;1_", fixture.ctrlStroke(KeyEvent.VK_COMMA, ','))
            assertEquals("\u001b[231;0;59;1;8;1_\u001b[231;0;59;0;8;1_", fixture.ctrlStroke(KeyEvent.VK_SEMICOLON, ';'))

            fixture.receive("\u001b[=1u")
            assertEquals("\u001b[91;5u", fixture.ctrlStroke(KeyEvent.VK_OPEN_BRACKET, '\u001b'))
            assertEquals("\u001b[47;5u", fixture.ctrlStroke(KeyEvent.VK_SLASH, '/'))
            assertEquals("\u001b[45;5u", fixture.ctrlStroke(KeyEvent.VK_MINUS, '-'))
            assertEquals("\u001b[46;5u", fixture.ctrlStroke(KeyEvent.VK_PERIOD, '.'))
        }

    @Test
    fun `ConPTY negotiation preserves Swing keypad press and release records without duplicate text`() =
        onEdt {
            val fixture = Fixture { true }
            fixture.receive("\u001b[?9001h")
            assertEquals("\u001b[97;0;49;1;32;1_\u001b[97;0;49;0;32;1_", fixture.stroke(KeyEvent.VK_NUMPAD1, '1'))
            fixture.receive("\u001b[?9001l")
            assertEquals("1", fixture.stroke(KeyEvent.VK_NUMPAD1, '1'))
        }

    @Test
    fun `AWT keypad strokes honor current Num Lock without changing application mode`() =
        onEdt {
            val corners =
                listOf(
                    Triple(KeyEvent.VK_NUMPAD7, '7', "\u001bOw"),
                    Triple(KeyEvent.VK_NUMPAD9, '9', "\u001bOy"),
                    Triple(KeyEvent.VK_NUMPAD1, '1', "\u001bOq"),
                    Triple(KeyEvent.VK_NUMPAD3, '3', "\u001bOs"),
                )
            for ((enable, disable) in listOf("\u001b=" to "\u001b>", "\u001b[?66h" to "\u001b[?66l")) {
                var numLock = false
                val fixture = Fixture { numLock }
                for ((keyCode, digit, _) in corners) {
                    assertEquals(digit.toString(), fixture.stroke(keyCode, digit))
                }
                fixture.receive(enable)
                for (locked in listOf(false, true, false)) {
                    numLock = locked
                    for ((keyCode, digit, application) in corners) {
                        assertEquals(if (locked) digit.toString() else application, fixture.stroke(keyCode, digit))
                    }
                    assertTrue(TerminalInputState.isApplicationKeypad(fixture.terminal.getInputModeBits()))
                }
                fixture.receive(disable)
                for ((keyCode, digit, _) in corners) {
                    assertEquals(digit.toString(), fixture.stroke(keyCode, digit))
                }
            }
        }

    @Test
    fun `AWT Num Lock metadata preserves Kitty and xterm keypad reporting`() =
        onEdt {
            val fixture = Fixture { true }
            fixture.receive("\u001b=\u001b[=1u")
            assertEquals("\u001b[57406;129u", fixture.stroke(KeyEvent.VK_NUMPAD7, '7'))
            fixture.receive("\u001b[=0u\u001b[>3;4m")
            assertEquals("\u001b[27;1;58039~", fixture.stroke(KeyEvent.VK_NUMPAD7, '7'))
            fixture.receive("\u001b[>3;1f")
            assertEquals("\u001b[58039;1u", fixture.stroke(KeyEvent.VK_NUMPAD7, '7'))
            fixture.receive("\u001b[>3m")
            assertEquals("7", fixture.stroke(KeyEvent.VK_NUMPAD7, '7'))
            assertTrue(TerminalInputState.isApplicationKeypad(fixture.terminal.getInputModeBits()))
        }

    @Test
    fun `unavailable platform Num Lock state preserves legacy keypad behavior`() =
        onEdt {
            var queries = 0
            val fixture =
                Fixture {
                    queries++
                    throw UnsupportedOperationException()
                }
            fixture.receive("\u001b=")
            assertEquals("\u001bOw", fixture.stroke(KeyEvent.VK_NUMPAD7, '7'))
            assertEquals("\u001bOw", fixture.stroke(KeyEvent.VK_NUMPAD7, '7'))
            fixture.receive("\u001b>")
            assertEquals("7", fixture.stroke(KeyEvent.VK_NUMPAD7, '7'))
            assertEquals(1, queries)
        }

    private class Fixture(
        kittyKeyboardSupportedFlags: Int = KittyKeyboardProgressiveFlag.DEFAULT_HOST_SUPPORTED_MASK,
        numLockState: () -> Boolean,
    ) {
        val terminal = TerminalBuffers.create(10, 3)
        private val parser = TerminalParsers.create(HostCommandAdapter(terminal, kittyKeyboardSupportedFlags = kittyKeyboardSupportedFlags))
        private val mapper = SwingKeyMapper(numLockState, capsLockState = { false })
        private val source = Canvas()
        private val output = ByteArrayOutputStream()
        private val encoder =
            TerminalInputEncoders.create(
                terminal,
                object : TerminalHostOutput {
                    override fun writeByte(byte: Int) = output.write(byte)

                    override fun writeBytes(
                        bytes: ByteArray,
                        offset: Int,
                        length: Int,
                    ) = output.write(bytes, offset, length)

                    override fun writeAscii(text: String) = output.writeBytes(text.toByteArray(StandardCharsets.US_ASCII))

                    override fun writeUtf8(text: String) = output.writeBytes(text.encodeToByteArray())
                },
            )

        fun receive(sequence: String) = parser.accept(sequence.encodeToByteArray())

        fun stroke(
            keyCode: Int,
            character: Char,
        ): String = stroke(keyCode, character, keyLocation = KeyEvent.KEY_LOCATION_NUMPAD)

        fun ctrlStroke(
            keyCode: Int,
            typedCharacter: Char,
        ): String = stroke(keyCode, typedCharacter, modifiers = KeyEvent.CTRL_DOWN_MASK)

        fun printableStroke(
            keyCode: Int,
            typedCharacter: Char,
            modifiers: Int,
        ): String = stroke(keyCode, typedCharacter, modifiers = modifiers)

        private fun stroke(
            keyCode: Int,
            character: Char,
            keyLocation: Int = KeyEvent.KEY_LOCATION_STANDARD,
            modifiers: Int = 0,
        ): String {
            output.reset()
            val pressed = KeyEvent(source, KeyEvent.KEY_PRESSED, 0L, modifiers, keyCode, KeyEvent.CHAR_UNDEFINED, keyLocation)
            val typed = KeyEvent(source, KeyEvent.KEY_TYPED, 0L, modifiers, KeyEvent.VK_UNDEFINED, character)
            val released = KeyEvent(source, KeyEvent.KEY_RELEASED, 0L, modifiers, keyCode, character, keyLocation)
            val press = mapper.keyPressed(pressed)
            if (press != null) encoder.encodeKey(press)
            val typedKey = mapper.keyTyped(typed)
            if (press == null) encoder.encodeKey(assertNotNull(typedKey)) else assertNull(typedKey)
            encoder.encodeKey(assertNotNull(mapper.keyReleased(released)))
            return output.toString(StandardCharsets.US_ASCII)
        }
    }

    private fun onEdt(block: () -> Unit) = SwingUtilities.invokeAndWait(block)
}
