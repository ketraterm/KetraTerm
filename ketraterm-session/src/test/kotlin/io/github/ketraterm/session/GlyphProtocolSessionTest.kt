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
import io.github.ketraterm.host.HostControlPolicy
import io.github.ketraterm.host.HostPolicy
import io.github.ketraterm.testkit.MockConnector
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import java.nio.ByteBuffer
import java.util.*
import kotlin.test.*

@OptIn(ExperimentalCoroutinesApi::class)
class GlyphProtocolSessionTest {
    @Test
    fun `support requires a renderer and replies precede DA1 across input splits`() =
        runTest {
            Fixture(this).use { f ->
                f.feed(apc("s"))
                runCurrent()
                assertEquals("", f.output())
                f.session.attachGlyphRenderer().use {
                    val probe = apc("s") + "\u001b[c"
                    for (character in probe) f.feed(character.toString())
                    runCurrent()
                    assertTrue(f.output().startsWith(apc("s;fmt=glyf") + "\u001b[?"))
                }
                val previous = f.output()
                f.feed(apc("s") + "\u001b_25a0;s\u001b\\")
                runCurrent()
                assertEquals(previous, f.output())
            }
        }

    @Test
    fun `coverage delegates to the first attached renderer with a known answer`() =
        runTest {
            Fixture(this).use { f ->
                f.session.attachGlyphRenderer().use {
                    f.session.attachGlyphRenderer { codePoint -> if (codePoint == 'A'.code) true else null }.use {
                        f.feed(apc("q;cp=41"))
                    }
                    f.feed(apc("q;cp=41"))
                    runCurrent()
                    assertEquals(apc("q;cp=41;status=system") + apc("q;cp=41;reason=unknown"), f.output())
                }
            }
        }

    @Test
    fun `register query replace clear and reset preserve scalar text and session isolation`() =
        runTest {
            Fixture(this).use { f ->
                Fixture(this).use { other ->
                    f.session.attachGlyphRenderer { it == 'A'.code }.use {
                        other.session.attachGlyphRenderer().use {
                            val codePoint = 0x100000
                            val text = String(Character.toChars(codePoint))
                            f.feed(apc("r;cp=100000;width=2;size=stretch;" + square(1000)) + text)
                            f.feed(apc("q;cp=100000") + apc("q;cp=41"))
                            f.publish()
                            val original = checkNotNull(f.session.registeredGlyphs.value[codePoint])
                            assertEquals(2, original.width)
                            assertEquals(4, original.pointCount)
                            assertEquals(1000, original.x(1))
                            assertEquals(1000, original.y(2))
                            assertTrue(original.onCurve(2))
                            assertEquals(3, original.contourEnd(0))
                            assertEquals(text, f.buffer.getLineAsString(0))
                            assertNull(other.session.registeredGlyphs.value[codePoint])
                            val expected = apc("r;cp=100000;status=0") + apc("q;cp=100000;status=glossary") + apc("q;cp=41;status=system")
                            assertEquals(expected, f.output())

                            f.feed(apc("r;cp=100000;reply=0;" + square(400)))
                            f.publish()
                            assertEquals(
                                400,
                                f.session.registeredGlyphs.value[codePoint]
                                    ?.x(1),
                            )
                            assertEquals(1000, original.x(1))
                            f.feed(apc("c;cp=100000;reply=2"))
                            f.publish()
                            assertNull(f.session.registeredGlyphs.value[codePoint])
                            assertEquals(text, f.buffer.getLineAsString(0))
                            f.feed(apc("r;cp=100000;reply=0;" + square(1000)) + "\u001bc")
                            f.publish()
                            assertNull(f.session.registeredGlyphs.value[codePoint])
                            runCurrent()
                            assertEquals(expected, f.output())
                        }
                    }
                }
            }
        }

    @Test
    fun `invalid registrations do not replace glyphs and policy suppresses every reply`() =
        runTest {
            Fixture(this).use { f ->
                f.session.attachGlyphRenderer().use {
                    f.feed(apc("r;cp=100000;reply=0;" + square(1000)))
                    f.publish()
                    val original = checkNotNull(f.session.registeredGlyphs.value[0x100000])
                    val expected =
                        listOf(
                            "r;cp=e000;fmt=vg;not-base64" to "r;cp=e000;status=1;reason=out_of_namespace",
                            "r;cp=100000;fmt=vg;not-base64" to "r;cp=100000;status=1;reason=unsupported_format",
                            "r;cp=100000;fmt=vg;status=0" to "r;cp=100000;status=1;reason=unsupported_format",
                            "r;cp=100000;fmt=glyf;status=0" to "r;cp=100000;status=1;reason=malformed_payload",
                            "r;cp=100000;status=0payload" to "r;cp=100000;status=1;reason=malformed_payload",
                            "r;cp=100000;width=3;bad" to "r;cp=100000;status=1;reason=malformed_payload",
                            "r;cp=100000;$$$$" to "r;cp=100000;status=1;reason=malformed_payload",
                            "r;cp=100000;" + square(500, instructions = 1) to "r;cp=100000;status=1;reason=hinting_unsupported",
                            "r;cp=100000;" + square(500, contours = -1) to "r;cp=100000;status=1;reason=composite_unsupported",
                            "r;cp=100000;" + square(500, endpoint = 5461) to "r;cp=100000;status=1;reason=outline_too_large",
                            "r;cp=100000;" + "A".repeat(49_000) to "r;cp=100000;status=1;reason=payload_too_large",
                            "q;grapheme=1f468,200d,1f469" to "q;grapheme=1f468,200d,1f469;reason=unsupported",
                            "q;cp=d800" to "q;reason=malformed_query",
                            "q;cp=e000" to "q;cp=e000;reason=unknown",
                        )
                    for ((command, _) in expected) f.feed(apc(command))
                    f.feed(apc("r;cp=100000;status=0") + apc("r;cp=100000;status=1;reason=unsupported_format"))
                    f.feed("\u001b_25a1;r;cp=100000;\u0018" + "A")
                    runCurrent()
                    assertSame(original, f.session.registeredGlyphs.value[0x100000])
                    val replies = expected.joinToString("") { (_, reply) -> apc(reply) }
                    assertEquals(replies, f.output())
                    assertEquals("A", f.buffer.getLineAsString(0))

                    f.session.setHostPolicy(HostPolicy(terminalResponsePolicy = HostControlPolicy.DENY))
                    f.feed(apc("s") + apc("q;cp=100000") + apc("r;cp=e000;AAAA") + apc("c"))
                    f.publish()
                    assertNull(f.session.registeredGlyphs.value[0x100000])
                    assertEquals(replies, f.output())
                }
            }
        }

    @Test
    fun `synchronized output publishes glyphs with cells while queries see current registrations`() =
        runTest {
            Fixture(this).use { f ->
                f.session.attachGlyphRenderer().use {
                    val first = 0x100000
                    val second = 0x100001
                    f.feed(apc("r;cp=100000;reply=0;" + square(1000)) + String(Character.toChars(first)))
                    f.publish()
                    val initial = f.session.registeredGlyphs.value
                    val generation = f.session.renderGeneration.value
                    assertNotNull(initial[first])

                    f.feed("\u001b[?2026h" + apc("c;reply=0") + apc("q;cp=100000"))
                    f.feed(apc("r;cp=100001;reply=0;" + square(400)) + "\u001b[H" + String(Character.toChars(second)))
                    f.publish()
                    assertEquals(apc("q;cp=100000;status="), f.output())
                    assertEquals(generation, f.session.renderGeneration.value)
                    assertSame(initial, f.session.registeredGlyphs.value)
                    f.session.readPublishedFrame { frame ->
                        assertSame(initial, frame.registeredGlyphs)
                        assertEquals(first, frame.codeWords[0])
                    } ?: error("Missing published frame")

                    f.feed("\u001b[?2026l")
                    f.publish()
                    assertNotEquals(generation, f.session.renderGeneration.value)
                    f.session.readPublishedFrame { frame ->
                        assertSame(f.session.registeredGlyphs.value, frame.registeredGlyphs)
                        assertNull(frame.registeredGlyphs[first])
                        assertEquals(400, frame.registeredGlyphs[second]?.x(1))
                        assertEquals(second, frame.codeWords[0])
                    } ?: error("Missing published frame")
                }
            }
        }

    private class Fixture(
        private val scope: TestScope,
    ) : AutoCloseable {
        val buffer = TerminalBuffers.create(10, 3)
        private val connector = MockConnector()
        private val dispatcher = StandardTestDispatcher(scope.testScheduler)
        val session =
            TerminalSession
                .create(buffer, connector, workerDispatcher = dispatcher, ioDispatcher = dispatcher)
                .also { it.start(10, 3) }

        fun feed(text: String) = connector.feedFromHost(text.encodeToByteArray())

        fun output(): String = connector.writtenBytes.decodeToString()

        fun publish() {
            session.requestRender(0)
            scope.runCurrent()
        }

        override fun close() = session.close()
    }

    private companion object {
        fun apc(body: String): String = "\u001b_25a1;" + body + "\u001b\\"

        fun square(
            size: Short,
            instructions: Short = 0,
            contours: Short = 1,
            endpoint: Short = 3,
        ): String {
            val bytes = ByteBuffer.allocate(32)
            bytes
                .putShort(contours)
                .putShort(0)
                .putShort(0)
                .putShort(size)
                .putShort(size)
            bytes.putShort(endpoint).putShort(instructions)
            bytes.put(9).put(3)
            bytes
                .putShort(0)
                .putShort(size)
                .putShort(0)
                .putShort((-size).toShort())
            bytes
                .putShort(0)
                .putShort(0)
                .putShort(size)
                .putShort(0)
            return Base64.getEncoder().encodeToString(bytes.array())
        }
    }
}
