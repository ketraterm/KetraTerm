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
package io.github.ketraterm.session

import io.github.ketraterm.core.TerminalBuffers
import io.github.ketraterm.input.TerminalInputEncoders
import io.github.ketraterm.input.api.TerminalInputEncoderFactory
import io.github.ketraterm.input.event.TerminalKey
import io.github.ketraterm.input.event.TerminalKeyEvent
import io.github.ketraterm.input.event.TerminalKeyEventType
import io.github.ketraterm.input.event.TerminalModifiers
import io.github.ketraterm.protocol.host.TerminalHostOutput
import io.github.ketraterm.testkit.MockConnector
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource

@OptIn(ExperimentalCoroutinesApi::class)
class TerminalKeyboardProtocolTest {
    @Test
    fun `Kitty uses a reported printable press for later phases even after Ctrl comes up`() =
        runTest {
            val connector = MockConnector()
            val dispatcher = StandardTestDispatcher(testScheduler)
            TerminalSession
                .create(
                    TerminalBuffers.create(20, 3),
                    connector,
                    kittyKeyboardSupportedFlags = 31,
                    workerDispatcher = dispatcher,
                    ioDispatcher = dispatcher,
                    cleanupDispatcher = dispatcher,
                ).use { session ->
                    session.start(20, 3)
                    connector.feedFromHost("\u001b[=3u".encodeToByteArray())
                    val source = Any()
                    val ctrlC = TerminalKeyEvent.codepoint('c'.code, TerminalModifiers.CTRL, unshiftedCodepoint = 'c'.code)
                    session.submitTrackedKey(source, ctrlC)
                    session.submitTrackedKey(source, ctrlC.copy(modifiers = 0, type = TerminalKeyEventType.REPEAT))
                    session.submitTrackedKey(source, ctrlC.copy(modifiers = 0, type = TerminalKeyEventType.RELEASE))
                    session.submitTrackedKey(source, ctrlC)
                    session.releaseTrackedKeys(source)
                    session.submitTrackedKey(source, ctrlC.copy(modifiers = 0))
                    session.submitTrackedKey(source, ctrlC.copy(type = TerminalKeyEventType.RELEASE))
                    val ctrlEnter = TerminalKeyEvent.key(TerminalKey.ENTER, TerminalModifiers.CTRL)
                    session.submitTrackedKey(source, ctrlEnter)
                    session.submitTrackedKey(source, ctrlEnter.copy(modifiers = 0, type = TerminalKeyEventType.REPEAT))
                    session.submitTrackedKey(source, ctrlEnter.copy(modifiers = 0, type = TerminalKeyEventType.RELEASE))
                    runCurrent()
                    assertEquals(
                        "\u001b[99;5:1u\u001b[99;1:2u\u001b[99;1:3u\u001b[99;5:1u\u001b[99;1:3uc\u001b[13;5:1u\u001b[13;1:2u",
                        connector.writtenBytes.decodeToString(),
                    )
                }
            runCurrent()
        }

    @Test
    fun `Win32 releases match records actually written for presses`() =
        runTest {
            val connector = MockConnector()
            val dispatcher = StandardTestDispatcher(testScheduler)
            TerminalSession
                .create(
                    TerminalBuffers.create(20, 3),
                    connector,
                    workerDispatcher = dispatcher,
                    ioDispatcher = dispatcher,
                    cleanupDispatcher = dispatcher,
                ).use { session ->
                    session.start(20, 3)
                    connector.feedFromHost("\u001b[?9001h".encodeToByteArray())
                    val source = Any()
                    val superF5 = TerminalKeyEvent.key(TerminalKey.F5, TerminalModifiers.SUPER)
                    session.submitTrackedKey(source, superF5)
                    session.submitTrackedKey(source, superF5.copy(modifiers = 0, type = TerminalKeyEventType.RELEASE))

                    // This press identifies VK_C through Ctrl even without alternate key metadata.
                    val ctrlC = TerminalKeyEvent.codepoint('c'.code, TerminalModifiers.CTRL)
                    session.submitTrackedKey(source, ctrlC)
                    session.submitTrackedKey(source, ctrlC.copy(modifiers = 0, type = TerminalKeyEventType.RELEASE))
                    runCurrent()
                    assertEquals("\u001b[15;9~\u001b[67;0;3;1;8;1_\u001b[67;0;99;0;0;1_", connector.writtenBytes.decodeToString())
                }
            runCurrent()
        }

    @Test
    fun `held keys close in their press protocol and repeats restart after a change`() =
        runTest {
            val connector = MockConnector()
            val dispatcher = StandardTestDispatcher(testScheduler)
            TerminalSession
                .create(
                    TerminalBuffers.create(20, 3),
                    connector,
                    kittyKeyboardSupportedFlags = 31,
                    workerDispatcher = dispatcher,
                    ioDispatcher = dispatcher,
                    cleanupDispatcher = dispatcher,
                ).use { session ->
                    session.start(20, 3)
                    val source = Any()
                    val f5 = TerminalKeyEvent.key(TerminalKey.F5)
                    val down = TerminalKeyEvent.key(TerminalKey.DOWN)

                    fun feed(modes: String) = connector.feedFromHost(modes.encodeToByteArray())

                    fun phase(event: TerminalKeyEvent) =
                        assertEquals(TerminalInputAdmission.ACCEPTED, session.submitTrackedKey(source, event))

                    feed("\u001b[?9001h")
                    phase(f5)
                    phase(down)
                    feed("\u001b[=10u")
                    phase(f5.copy(type = TerminalKeyEventType.RELEASE))
                    phase(down.copy(type = TerminalKeyEventType.REPEAT))
                    phase(down.copy(type = TerminalKeyEventType.REPEAT))
                    feed("\u001b[=0u\u001b[?9001l")
                    phase(down.copy(type = TerminalKeyEventType.RELEASE))
                    phase(down.copy(type = TerminalKeyEventType.RELEASE))

                    phase(f5)
                    feed("\u001b[?9001h")
                    phase(f5.copy(type = TerminalKeyEventType.RELEASE))
                    runCurrent()
                    assertEquals(
                        "\u001b[116;0;0;1;0;1_\u001b[40;0;0;1;256;1_\u001b[116;0;0;0;0;1_" +
                            "\u001b[40;0;0;0;256;1_\u001b[1;1:1B\u001b[1;1:2B\u001b[1;1:3B\u001b[15~",
                        connector.writtenBytes.decodeToString(),
                    )
                }
            runCurrent()
        }

    @Test
    fun `canceling a source releases only its keys and clears repeated cancellations`() =
        runTest {
            val connector = MockConnector()
            val dispatcher = StandardTestDispatcher(testScheduler)
            TerminalSession
                .create(
                    TerminalBuffers.create(20, 3),
                    connector,
                    workerDispatcher = dispatcher,
                    ioDispatcher = dispatcher,
                    cleanupDispatcher = dispatcher,
                ).use { session ->
                    session.start(20, 3)
                    val terminal = Any()
                    val otherView = Any()
                    val shift = TerminalKeyEvent.key(TerminalKey.LEFT_SHIFT, TerminalModifiers.SHIFT)
                    val down = TerminalKeyEvent.key(TerminalKey.DOWN, TerminalModifiers.SHIFT)
                    connector.feedFromHost("\u001b[?9001h".encodeToByteArray())
                    session.submitTrackedKey(terminal, shift)
                    session.submitTrackedKey(terminal, down)
                    session.submitTrackedKey(otherView, shift)
                    session.releaseTrackedKeys(terminal)
                    session.releaseTrackedKeys(terminal)
                    session.submitTrackedKey(terminal, shift.copy(modifiers = 0, type = TerminalKeyEventType.RELEASE))
                    session.releaseTrackedKeys(otherView)
                    runCurrent()
                    assertEquals(
                        "\u001b[16;42;0;1;16;1_\u001b[40;0;0;1;272;1_\u001b[16;42;0;1;16;1_" +
                            "\u001b[40;0;0;0;256;1_\u001b[16;42;0;0;0;1_\u001b[16;42;0;0;0;1_",
                        connector.writtenBytes.decodeToString(),
                    )
                }
            runCurrent()
        }

    @Test
    fun `ConPTY Return records follow mode changes Kitty negotiation and reset`() =
        runTest {
            val connector = MockConnector()
            val dispatcher = StandardTestDispatcher(testScheduler)
            TerminalSession
                .create(
                    TerminalBuffers.create(40, 8),
                    connector,
                    workerDispatcher = dispatcher,
                    ioDispatcher = dispatcher,
                    cleanupDispatcher = dispatcher,
                ).use { session ->
                    session.start(40, 8)
                    val shiftEnter = TerminalKeyEvent.key(TerminalKey.ENTER, TerminalModifiers.SHIFT)

                    fun feed(wire: String) = connector.feedFromHost(wire.encodeToByteArray())
                    session.encodeKey(shiftEnter)
                    feed("\u001b[?90")
                    feed("01h")
                    session.encodeKey(TerminalKeyEvent.key(TerminalKey.ENTER))
                    session.encodeKey(shiftEnter)
                    session.encodeKey(TerminalKeyEvent.key(TerminalKey.ENTER, TerminalModifiers.SHIFT, TerminalKeyEventType.REPEAT))
                    session.encodeKey(TerminalKeyEvent.key(TerminalKey.ENTER, type = TerminalKeyEventType.RELEASE))
                    feed("\u001b[>1u")
                    session.encodeKey(shiftEnter)
                    feed("\u001b[<u\u001b[?9001l")
                    session.encodeKey(shiftEnter)
                    feed("\u001b[?9001h\u001bc")
                    session.encodeKey(shiftEnter)
                    runCurrent()
                    assertEquals(
                        "\r\u001b[13;28;13;1;0;1_\u001b[13;28;13;1;16;1_\u001b[13;28;13;1;16;1_" +
                            "\u001b[13;28;13;0;0;1_\u001b[13;2u\r\r",
                        connector.writtenBytes.decodeToString(),
                    )
                }
        }

    @Test
    fun `wire Kitty baseline restoration agrees with replies and keyboard encoding at every split`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val steps =
                listOf(
                    "\u001b[=1u\u001b[?u" to "\u001b[?1u\u001b[27ua",
                    "\u001b[>8u\u001b[?u" to "\u001b[?8u\u001b[27u\u001b[97u",
                    "\u001b[<1u\u001b[?u" to "\u001b[?1u\u001b[27ua",
                    "\u001b[<1u\u001b[?u" to "\u001b[?0u\u001ba",
                )
            for (split in 0..steps.maxOf { it.first.length }) {
                val connector = MockConnector()
                TerminalSession
                    .create(
                        TerminalBuffers.create(20, 3),
                        connector,
                        kittyKeyboardSupportedFlags = 31,
                        workerDispatcher = dispatcher,
                        ioDispatcher = dispatcher,
                        cleanupDispatcher = dispatcher,
                    ).use { session ->
                        session.start(20, 3)
                        val expected = StringBuilder()
                        for ((wire, output) in steps) {
                            val bytes = wire.encodeToByteArray()
                            val boundary = split.coerceAtMost(bytes.size)
                            connector.feedFromHost(bytes, 0, boundary)
                            connector.feedFromHost(bytes, boundary, bytes.size - boundary)
                            session.encodeKey(TerminalKeyEvent.key(TerminalKey.ESCAPE))
                            session.encodeKey(TerminalKeyEvent.codepoint('a'.code))
                            runCurrent()
                            expected.append(output)
                            assertArrayEquals(expected.toString().encodeToByteArray(), connector.writtenBytes, "split=$split wire=$wire")
                        }
                        assertFalse(session.isClosed)
                    }
                runCurrent()
            }
        }

    @Test
    fun `ordinary Kitty admission rolls back all streamed chunks after an encoding failure`() =
        runTest {
            val connector = MockConnector()
            val dispatcher = StandardTestDispatcher(testScheduler)
            val failure = IllegalArgumentException("encoding failed after staging chunks")
            val factory =
                TerminalInputEncoderFactory { modes, output, policy ->
                    var writes = 0
                    val sink =
                        object : TerminalHostOutput by output {
                            override fun writeBytes(
                                bytes: ByteArray,
                                offset: Int,
                                length: Int,
                            ) {
                                output.writeBytes(bytes, offset, length)
                                if (++writes == 2) throw failure
                            }
                        }
                    TerminalInputEncoders.create(modes, sink, policy)
                }
            TerminalSession
                .create(
                    TerminalBuffers.create(20, 3),
                    connector,
                    kittyKeyboardSupportedFlags = 31,
                    workerDispatcher = dispatcher,
                    ioDispatcher = dispatcher,
                    cleanupDispatcher = dispatcher,
                    inputEncoderFactory = factory,
                ).use { session ->
                    session.start(20, 3)
                    connector.feedFromHost("\u001b[>24u".encodeToByteArray())
                    session.submitBytes("before".encodeToByteArray())
                    assertSame(
                        failure,
                        assertThrows(IllegalArgumentException::class.java) {
                            session.submitInput(TerminalKeyEvent.text("a".repeat(100)))
                        },
                    )
                    assertEquals(TerminalInputAdmission.ACCEPTED, session.submitInput(TerminalKeyEvent.text("z")))
                    runCurrent()
                    assertArrayEquals("before\u001b[0;;122u".encodeToByteArray(), connector.writtenBytes)
                    assertFalse(session.isClosed)
                    assertNull(session.failure)
                }
            runCurrent()
        }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `wire Kitty negotiation supports long ordinary and compound key events`(compound: Boolean) =
        runTest {
            val connector = MockConnector()
            val dispatcher = StandardTestDispatcher(testScheduler)
            TerminalSession
                .create(
                    TerminalBuffers.create(20, 3),
                    connector,
                    kittyKeyboardSupportedFlags = 31,
                    workerDispatcher = dispatcher,
                    ioDispatcher = dispatcher,
                    cleanupDispatcher = dispatcher,
                ).use { session ->
                    session.start(20, 3)
                    connector.feedFromHost("\u001b[>24u".encodeToByteArray())
                    val text = "a".repeat(20) + "👩‍💻界".repeat(32)
                    val event = TerminalKeyEvent.text(text)
                    val admission =
                        if (compound) {
                            session.submitInput(
                                listOf(
                                    TerminalKeyEvent.key(TerminalKey.UP),
                                    event,
                                    TerminalKeyEvent.key(TerminalKey.ENTER),
                                ),
                            )
                        } else {
                            session.submitInput(event)
                        }
                    assertEquals(TerminalInputAdmission.ACCEPTED, admission)
                    session.submitInput(TerminalKeyEvent.text("z"))
                    runCurrent()
                    val encodedText = "\u001b[0;;" + text.codePoints().toArray().joinToString(":") + "u"
                    val expected = (if (compound) "\u001b[A" + encodedText + "\u001b[13u" else encodedText) + "\u001b[0;;122u"
                    assertArrayEquals(expected.encodeToByteArray(), connector.writtenBytes)
                    assertFalse(session.isClosed)
                    assertNull(session.failure)
                }
            runCurrent()
        }

    @ParameterizedTest
    @ValueSource(ints = [64, 128, 192])
    fun `wire mode transitions preserve legacy lock routing NumLock and Kitty metadata`(locks: Int) =
        runTest {
            val connector = MockConnector()
            val dispatcher = StandardTestDispatcher(testScheduler)
            TerminalSession
                .create(
                    TerminalBuffers.create(20, 3),
                    connector,
                    kittyKeyboardSupportedFlags = 31,
                    workerDispatcher = dispatcher,
                    ioDispatcher = dispatcher,
                    cleanupDispatcher = dispatcher,
                ).use { session ->
                    session.start(20, 3)
                    session.encodeKey(TerminalKeyEvent.key(TerminalKey.TAB, locks))
                    connector.feedFromHost("\u001b[?1h\u001b=\u001b[>4;2m".encodeToByteArray())
                    session.encodeKey(TerminalKeyEvent.key(TerminalKey.TAB, locks))
                    session.encodeKey(TerminalKeyEvent.key(TerminalKey.UP, locks))
                    session.encodeKey(TerminalKeyEvent.codepoint('A'.code, locks))
                    session.encodeKey(TerminalKeyEvent.key(TerminalKey.NUMPAD_7, locks))
                    session.encodeKey(TerminalKeyEvent.key(TerminalKey.TAB, locks or TerminalModifiers.CTRL))
                    connector.feedFromHost("\u001b[>8u".encodeToByteArray())
                    session.encodeKey(TerminalKeyEvent.key(TerminalKey.TAB, locks))
                    session.encodeKey(TerminalKeyEvent.key(TerminalKey.NUMPAD_7, locks))
                    connector.feedFromHost("\u001b[<u\u001b[?1l\u001b>\u001b[>4;0m".encodeToByteArray())
                    session.encodeKey(TerminalKeyEvent.key(TerminalKey.TAB, locks))
                    session.encodeKey(TerminalKeyEvent.key(TerminalKey.UP, locks))
                    runCurrent()
                    val keypad = if (TerminalModifiers.hasNumLock(locks)) "7" else "\u001bOw"
                    val expected =
                        "\t\t\u001bOAA" + keypad +
                            "\u001b[27;5;9~\u001b[9;${locks + 1}u\u001b[57406;${locks + 1}u\t\u001b[A"
                    assertArrayEquals(expected.encodeToByteArray(), connector.writtenBytes)
                    assertFalse(session.isClosed)
                }
            runCurrent()
        }
}
