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
package io.github.ketraterm.host

import io.github.ketraterm.core.TerminalBuffers
import io.github.ketraterm.core.api.TerminalBuffer
import io.github.ketraterm.core.api.TerminalInputState
import io.github.ketraterm.core.api.TerminalModeSnapshot
import io.github.ketraterm.core.model.CellColor
import io.github.ketraterm.core.model.UnderlineStyle
import io.github.ketraterm.parser.api.TerminalOutputParser
import io.github.ketraterm.parser.api.TerminalParsers
import io.github.ketraterm.protocol.*
import io.github.ketraterm.protocol.keyboard.FormatOtherKeysMode
import io.github.ketraterm.protocol.keyboard.KittyKeyboardProgressiveFlag
import io.github.ketraterm.protocol.keyboard.ModifyOtherKeysMode
import io.github.ketraterm.render.api.TerminalRenderBufferKind
import io.github.ketraterm.render.api.TerminalRenderCursorShape
import io.github.ketraterm.render.api.TerminalRenderFrameReader
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource

@DisplayName("HostCommandAdapter")
class HostCommandAdapterTest {
    @Test
    fun `ASCII spans preserve hard and deferred wraps across every byte split`() {
        val bytes = "ABCDEFGH\r\nIJKLMNOPQ".encodeToByteArray()
        for (split in -1..bytes.size) {
            val f = Fixture(terminal = TerminalBuffers.create(8, 3))
            if (split < 0) {
                for (byte in bytes) f.parser.acceptByte(byte.toInt() and 0xff)
            } else {
                f.parser.accept(bytes, 0, split)
                f.parser.accept(bytes, split, bytes.size - split)
            }
            f.end()
            val context = "split=$split"
            assertEquals("ABCDEFGH\nIJKLMNOP\nQ", f.terminal.getAllAsString(), context)
            assertEquals(1, f.terminal.cursorCol, context)
            assertEquals(2, f.terminal.cursorRow, context)
            assertEquals(0, f.terminal.historySize, context)
            (f.terminal as TerminalRenderFrameReader).readRenderFrame { frame ->
                assertFalse(frame.lineWrapped(0), context)
                assertTrue(frame.lineWrapped(1), context)
                assertFalse(frame.lineWrapped(2), context)
            }
        }
    }

    @Test
    fun `ASCII spans preserve charset locking and single shifts across every byte split`() {
        val bytes = "prefix\u001B)0\u000Eqqq\u000Fascii\u001B*0\u001BNqtail\u001B+0\u001BOxlast".encodeToByteArray()
        val expected = "prefix───ascii─tail│last"
        for (split in -1..bytes.size) {
            val f = Fixture(terminal = TerminalBuffers.create(40, 2))
            if (split < 0) {
                for (byte in bytes) f.parser.acceptByte(byte.toInt() and 0xff)
            } else {
                f.parser.accept(bytes, 0, split)
                f.parser.accept(bytes, split, bytes.size - split)
            }
            f.end()
            assertEquals(expected, f.terminal.getLineAsString(0), "split=$split")
            assertEquals(expected.length, f.terminal.cursorCol, "split=$split")
        }
    }

    @Test
    fun `ASCII spans recover malformed UTF8 before structural controls across every byte split`() {
        val bytes =
            "before".encodeToByteArray() + byteArrayOf(0xc3.toByte()) +
                "\u001B[31mafter\u0007tail\u001B[0mEND".encodeToByteArray()
        for (split in -1..bytes.size) {
            val f = Fixture(terminal = TerminalBuffers.create(40, 2))
            if (split < 0) {
                for (byte in bytes) f.parser.acceptByte(byte.toInt() and 0xff)
            } else {
                f.parser.accept(bytes, 0, split)
                f.parser.accept(bytes, split, bytes.size - split)
            }
            f.end()
            val context = "split=$split"
            assertEquals("before\uFFFDaftertailEND", f.terminal.getLineAsString(0), context)
            assertEquals(CellColor.indexed(1), f.terminal.getAttrAt(7, 0)?.foreground, context)
            assertEquals(CellColor.indexed(1), f.terminal.getAttrAt(15, 0)?.foreground, context)
            assertEquals(f.terminal.getAttrAt(0, 0), f.terminal.getAttrAt(6, 0), context)
            assertEquals(f.terminal.getAttrAt(0, 0), f.terminal.getAttrAt(16, 0), context)
            assertEquals(19, f.terminal.cursorCol, context)
        }
    }

    @Test
    fun `line feeds use primitive mode reads across byte splits`() {
        for (newline in listOf(false, true)) {
            val bytes = (if (newline) "\u001B[20hAB\nC" else "AB\nC").encodeToByteArray()
            for (split in 0..bytes.size) {
                val backing = TerminalBuffers.create(10, 5)
                val terminal = PrimitiveModeBuffer(backing)
                val f = Fixture(terminal = terminal)
                f.parser.accept(bytes, 0, split)
                f.parser.accept(bytes, split, bytes.size - split)
                f.end()
                val column = if (newline) 0 else 2
                assertEquals('C'.code, backing.getCodepointAt(column, 1), "newline=$newline split=$split")
                assertEquals(column + 1, backing.cursorCol)
                assertEquals(1, terminal.reads)
            }
        }
    }

    @Test
    fun `Kitty replace set and clear use coherent primitive reads across byte splits`() {
        val commands = listOf("\u001B[=9u" to 9, "\u001B[=2;2u" to 9, "\u001B[=1;3u" to 8, "\u001B[=0u" to 0)
        for (split in 0..commands.maxOf { it.first.length }) {
            val backing = TerminalBuffers.create(10, 5)
            val terminal = PrimitiveModeBuffer(backing)
            val f = Fixture(terminal = terminal)
            for ((command, expected) in commands) {
                val bytes = command.encodeToByteArray()
                val boundary = split.coerceAtMost(bytes.size)
                f.parser.accept(bytes, 0, boundary)
                f.parser.accept(bytes, boundary, bytes.size - boundary)
                assertEquals(expected, TerminalInputState.kittyKeyboardFlags(backing.getInputModeBits()), "command=$command split=$split")
            }
            f.end()
            assertEquals(commands.size, terminal.reads)
        }
    }

    private class PrimitiveModeBuffer(
        private val backing: TerminalBuffer,
    ) : TerminalBuffer by backing {
        var reads = 0

        override fun getInputModeBits(): Long {
            reads++
            return backing.getInputModeBits()
        }

        override fun getModeSnapshot(): TerminalModeSnapshot = error("Flag inspection must not request a full mode snapshot")
    }

    @Test
    fun `output boundary distinguishes hard blank lines from cursor motion across byte chunks`() {
        val bytes = "\r\n\r\n\u001B[5;1H\u001B[H中".encodeToByteArray()
        for (split in 0..bytes.size) {
            val f = Fixture()
            f.parser.accept(bytes, 0, split)
            f.parser.accept(bytes, split, bytes.size - split)
            f.end()
            (f.terminal as TerminalRenderFrameReader).readRenderFrame { frame ->
                assertEquals(2L, frame.outputEndAbsoluteRow, "split=$split")
            }
            assertEquals('中'.code, f.terminal.getCodepointAt(0, 0))
        }
    }

    @Test
    fun `overflowed CSI cannot change pen modes cursor or responses across any byte split`() {
        val commands =
            listOf(
                "\u001B[0;" + "9999;".repeat(30) + "31;0m",
                "\u001B[" + "9999;".repeat(30) + "4:3:0m",
                "\u001B[?25;" + "9999;".repeat(30) + "2004;25h",
                "\u001B[6" + ";0".repeat(32) + "n",
                "\u001B[4" + ";1".repeat(32) + "H",
                "\u001B[0" + ";0".repeat(32) + "!p",
            )
        for (command in commands) {
            val bytes = (command + "X\u001B[32mY").encodeToByteArray()
            for (split in 0..bytes.size) {
                val f = Fixture()
                f.acceptAscii("\u001B[1;34m\u001B[?25l")
                f.parser.accept(bytes, 0, split)
                f.parser.accept(bytes, split, bytes.size - split)
                f.end()

                val context = "command=$command split=$split"
                assertAll(
                    { assertEquals('X'.code, f.terminal.getCodepointAt(0, 0), context) },
                    { assertEquals('Y'.code, f.terminal.getCodepointAt(1, 0), context) },
                    { assertEquals(2, f.terminal.cursorCol, context) },
                    { assertEquals(0, f.terminal.cursorRow, context) },
                    { assertEquals(CellColor.indexed(4), f.terminal.getAttrAt(0, 0)?.foreground, context) },
                    { assertEquals(true, f.terminal.getAttrAt(0, 0)?.bold, context) },
                    { assertEquals(UnderlineStyle.NONE, f.terminal.getAttrAt(0, 0)?.underlineStyle, context) },
                    { assertEquals(CellColor.indexed(2), f.terminal.getAttrAt(1, 0)?.foreground, context) },
                    { assertFalse(f.terminal.getModeSnapshot().isCursorVisible, context) },
                    { assertFalse(f.terminal.getModeSnapshot().isBracketedPasteEnabled, context) },
                    { assertEquals("", f.drainResponses(), context) },
                )
                f.acceptAscii("\u001B[6n")
                assertEquals("\u001B[1;3R", f.drainResponses(), context)
            }
        }
    }

    @Test
    fun `32 field SGR commands preserve the final color and colon subparameter`() {
        val bytes =
            (
                "\u001B[" + "9999;".repeat(31) + "31m" +
                    "\u001B[" + "9999;".repeat(30) + "4:3mX"
            ).encodeToByteArray()
        val f = Fixture()
        for (byte in bytes) f.parser.acceptByte(byte.toInt() and 0xFF)
        f.end()
        val attributes = f.terminal.getAttrAt(0, 0)
        assertEquals(CellColor.indexed(1), attributes?.foreground)
        assertEquals(UnderlineStyle.CURLY, attributes?.underlineStyle)
    }

    @Test
    fun `unassigned widths and UTF8 replacement preserve alignment across every byte split`() {
        val bytes =
            "\u0378".encodeToByteArray() + byteArrayOf(0xF0.toByte(), 0xAF.toByte(), 0xBF.toByte(), 0xBD.toByte()) +
                byteArrayOf(0xC3.toByte()) + "X\uFDD0".encodeToByteArray()
        for (wide in listOf(false, true)) {
            for (split in 0..bytes.size) {
                val f = Fixture(terminal = TerminalBuffers.create(width = 5, height = 3))
                f.terminal.setTreatAmbiguousAsWide(wide)
                f.parser.accept(bytes.copyOfRange(0, split))
                f.parser.accept(bytes.copyOfRange(split, bytes.size))
                f.end()
                assertEquals(0x0378, f.terminal.getCodepointAt(0, 0))
                assertEquals(0x2FFFD, f.terminal.getCodepointAt(1, 0))
                assertEquals(-1, f.terminal.getCodepointAt(2, 0))
                assertEquals(0xFFFD, f.terminal.getCodepointAt(3, 0))
                if (wide) {
                    assertEquals(-1, f.terminal.getCodepointAt(4, 0))
                    assertEquals('X'.code, f.terminal.getCodepointAt(0, 1))
                    assertEquals(0xFDD0, f.terminal.getCodepointAt(1, 1))
                    assertEquals(2, f.terminal.cursorCol)
                } else {
                    assertEquals('X'.code, f.terminal.getCodepointAt(4, 0))
                    assertEquals(0xFDD0, f.terminal.getCodepointAt(0, 1))
                    assertEquals(1, f.terminal.cursorCol)
                }
                assertEquals(1, f.terminal.cursorRow)
            }
        }
    }

    private data class Fixture(
        val terminal: TerminalBuffer = TerminalBuffers.create(width = 10, height = 5),
        val hostPolicy: HostPolicy = HostPolicy(),
        val kittyKeyboardSupportedFlags: Int = KittyKeyboardProgressiveFlag.DEFAULT_HOST_SUPPORTED_MASK,
        val events: RecordingHostEventSink = RecordingHostEventSink(),
        val sink: HostCommandAdapter =
            HostCommandAdapter(
                terminal = terminal,
                hostEvents = events,
                hostPolicy = hostPolicy,
                kittyKeyboardSupportedFlags = kittyKeyboardSupportedFlags,
            ),
        val parser: TerminalOutputParser = TerminalParsers.create(sink),
    ) {
        fun acceptAscii(text: String) {
            parser.accept(text.encodeToByteArray())
        }

        fun end() {
            parser.endOfInput()
        }

        fun drainResponses(): String {
            val destination = ByteArray(128)
            val count = terminal.readResponseBytes(destination)
            return destination.decodeToString(0, count)
        }

        fun advanceToLastHyperlinkId() {
            HostCommandAdapter::class.java
                .getDeclaredField("nextHyperlinkNumericId")
                .apply { isAccessible = true }
                .setInt(sink, Int.MAX_VALUE)
        }
    }

    @Nested
    @DisplayName("ANSI SCO cursor save compatibility")
    inner class ScoCursorSave {
        @Test
        fun `DEC and SCO forms restore position pen origin wrap and charset across every split`() {
            for (save in listOf("\u001B7", "\u001B[s")) {
                for (restore in listOf("\u001B8", "\u001B[u")) {
                    val bytes =
                        (
                            "\u001B[2;4r\u001B[?6h\u001B[1;10H\u001B[1;31;44;4:3;58;5;123;9;53m\u001B)0\u000Eq" +
                                save + "\u001B[?6l\u001B[0m\u001B)B\u000F\u001B[1;1H" + restore + "q"
                        ).encodeToByteArray()
                    for (split in 0..bytes.size) {
                        val f = Fixture()
                        f.parser.accept(bytes, 0, split)
                        f.parser.accept(bytes, split, bytes.size - split)
                        f.end()
                        assertAll(
                            "save=$save restore=$restore split=$split",
                            { assertEquals(1, f.terminal.cursorCol) },
                            { assertEquals(2, f.terminal.cursorRow) },
                            { assertTrue(f.terminal.getModeSnapshot().isOriginMode) },
                            { assertEquals('─'.code, f.terminal.getCodepointAt(9, 1)) },
                            { assertEquals("─", f.terminal.getLineAsString(2)) },
                            { assertEquals(f.terminal.getAttrAt(9, 1), f.terminal.getAttrAt(0, 2)) },
                        )
                    }
                }
            }
        }

        @Test
        fun `SCO save overwrites the DEC slot and DEC save overwrites the SCO slot`() {
            val f = Fixture()
            f.acceptAscii("\u001B[2;3H\u001B7\u001B[3;5H\u001B[s\u001B[H\u001B8")
            assertEquals(4, f.terminal.cursorCol)
            assertEquals(2, f.terminal.cursorRow)
            f.acceptAscii("\u001B[4;7H\u001B7\u001B[H\u001B[u")
            assertEquals(6, f.terminal.cursorCol)
            assertEquals(3, f.terminal.cursorRow)
        }

        @Test
        fun `CSI s resets active margins and homes without overwriting cursor or charset save`() {
            val f = Fixture()
            f.acceptAscii("\u001B[3;5H\u001B(0\u001B[s\u001B(B\u001B[?69h\u001B[3;7s\u001B[4;6H\u001B[s")
            assertEquals(0, f.terminal.cursorCol)
            assertEquals(0, f.terminal.cursorRow)
            f.acceptAscii("\u001B[99C")
            assertEquals(9, f.terminal.cursorCol)
            f.acceptAscii("\u001B[uq")
            assertEquals(5, f.terminal.cursorCol)
            assertEquals(2, f.terminal.cursorRow)
            assertEquals('─'.code, f.terminal.getCodepointAt(4, 2))
            assertTrue(f.terminal.getModeSnapshot().isLeftRightMarginMode)
        }

        @Test
        fun `restore preserves page column with origin reset and horizontal margins enabled`() {
            val f = Fixture()
            f.acceptAscii("\u001B[2;10H\u001B[s\u001B[?69h\u001B[3;7s\u001B[u")
            assertEquals(9, f.terminal.cursorCol)
            assertEquals(1, f.terminal.cursorRow)
        }

        @Test
        fun `explicit margin parameters with DECLRMM disabled never replace saved cursor`() {
            for (parameters in listOf("0", ";", "0;0", "3;7", "99999999999999999999")) {
                val f = Fixture()
                f.acceptAscii("\u001B[2;3H\u001B[s\u001B[4;5H\u001B[${parameters}s\u001B[u")
                assertEquals(2, f.terminal.cursorCol, parameters)
                assertEquals(1, f.terminal.cursorRow, parameters)
            }
        }

        @Test
        fun `SCO disambiguation reads mode changes made through the core API`() {
            val f = Fixture()
            f.terminal.setLeftRightMarginMode(true)
            f.terminal.setLeftRightMargins(3, 7)
            f.acceptAscii("\u001B[s\u001B[99C")
            assertEquals(9, f.terminal.cursorCol)
            f.terminal.setLeftRightMarginMode(false)
            f.acceptAscii("\u001B[3;5H\u001B[s\u001B[H\u001B[u")
            assertEquals(4, f.terminal.cursorCol)
            assertEquals(2, f.terminal.cursorRow)
        }

        @ParameterizedTest
        @ValueSource(strings = ["\u001Bc", "\u001B[!p"])
        fun `reset disables margin disambiguation and clears the cursor save`(reset: String) {
            val f = Fixture()
            f.acceptAscii("\u001B[3;5H\u001B[s\u001B[?69h\u001B[3;7s$reset\u001B[u")
            assertEquals(0, f.terminal.cursorCol)
            assertEquals(0, f.terminal.cursorRow)
            f.acceptAscii("\u001B[2;4H\u001B[s\u001B[H\u001B[u")
            assertEquals(3, f.terminal.cursorCol)
            assertEquals(1, f.terminal.cursorRow)
        }

        @Test
        fun `restore without save follows DEC home and pen defaults`() {
            val f = Fixture()
            f.acceptAscii("\u001B[?69h\u001B[3;7s\u001B[?6h\u001B[31m\u001B[u")
            assertEquals(0, f.terminal.cursorCol)
            assertEquals(0, f.terminal.cursorRow)
            f.acceptAscii("\u001B[?69lA")
            assertEquals("A", f.terminal.getLineAsString(0))
            assertFalse(f.terminal.getModeSnapshot().isOriginMode)
            val plain = Fixture()
            plain.acceptAscii("A")
            assertEquals(plain.terminal.getAttrAt(0, 0), f.terminal.getAttrAt(0, 0))
        }

        @ParameterizedTest
        @ValueSource(ints = [47, 1047, 1049])
        fun `SCO position saves are local to the active screen`(mode: Int) {
            val f = Fixture()
            f.acceptAscii("\u001B[2;3H\u001B[s\u001B[?${mode}h\u001B[3;5H\u001B[s\u001B[H\u001B[u")
            assertEquals(4, f.terminal.cursorCol)
            assertEquals(2, f.terminal.cursorRow)
            f.acceptAscii("\u001B[?${mode}l\u001B[H\u001B[u")
            assertEquals(2, f.terminal.cursorCol)
            assertEquals(1, f.terminal.cursorRow)
        }

        @Test
        fun `restoring after resize clamps saved coordinates to the new dimensions`() {
            val f = Fixture()
            f.acceptAscii("\u001B[5;10H\u001B[s")
            f.terminal.resize(5, 3)
            f.acceptAscii("\u001B[u")
            assertEquals(4, f.terminal.cursorCol)
            assertEquals(2, f.terminal.cursorRow)
        }
    }

    @Nested
    @DisplayName("printable and cursor pipeline")
    inner class PrintableAndCursorPipeline {
        @Test
        fun `plain text parsed through adapter writes the core grid`() {
            val f = Fixture()

            f.acceptAscii("abc")
            f.end()

            assertEquals("abc", f.terminal.getLineAsString(0))
        }

        @Test
        fun `plain prompt chunk publishes trailing printable before stream close`() {
            val f = Fixture(terminal = TerminalBuffers.create(width = 40, height = 5))

            f.acceptAscii("PS C:\\Users\\gagik> ")

            assertAll(
                { assertEquals("PS C:\\Users\\gagik> ", f.terminal.getLineAsString(0)) },
                { assertEquals(19, f.terminal.cursorCol) },
            )
        }

        @Test
        fun `Codex inline history sequence retains rows scrolled from a top anchored region`() {
            val f = Fixture(terminal = TerminalBuffers.create(width = 3, height = 4, maxHistory = 8))
            f.acceptAscii("\u001B[1;1HAAA\u001B[2;1HBBB\u001B[3;1HCCC\u001B[4;1HDDD")

            f.acceptAscii("\u001B[1;3r\u001B[3;1H\r\nNEW\u001B[r")

            assertAll(
                { assertEquals(1, f.terminal.historySize) },
                { assertEquals("AAA\nBBB\nCCC\nNEW\nDDD", f.terminal.getAllAsString()) },
                { assertEquals("BBB", f.terminal.getLineAsString(0)) },
                { assertEquals("CCC", f.terminal.getLineAsString(1)) },
                { assertEquals("NEW", f.terminal.getLineAsString(2)) },
                { assertEquals("DDD", f.terminal.getLineAsString(3)) },
            )
        }

        @Test
        fun `top anchored structural scroll commands and line edits preserve lower rows without history`() {
            val f = Fixture(terminal = TerminalBuffers.create(width = 3, height = 4, maxHistory = 8))

            fun seed() {
                f.acceptAscii("\u001B[1;1HAAA\u001B[2;1HBBB\u001B[3;1HCCC\u001B[4;1HDDD\u001B[1;3r")
            }

            seed()
            f.acceptAscii("\u001B[1;1H\u001B[1T")
            assertAll(
                { assertEquals(0, f.terminal.historySize) },
                { assertEquals("", f.terminal.getLineAsString(0)) },
                { assertEquals("AAA", f.terminal.getLineAsString(1)) },
                { assertEquals("BBB", f.terminal.getLineAsString(2)) },
                { assertEquals("DDD", f.terminal.getLineAsString(3)) },
            )

            seed()
            f.acceptAscii("\u001B[1;1H\u001BM")
            assertAll(
                { assertEquals(0, f.terminal.historySize) },
                { assertEquals("", f.terminal.getLineAsString(0)) },
                { assertEquals("AAA", f.terminal.getLineAsString(1)) },
                { assertEquals("BBB", f.terminal.getLineAsString(2)) },
                { assertEquals("DDD", f.terminal.getLineAsString(3)) },
            )

            seed()
            f.acceptAscii("\u001B[2;1H\u001B[1L\u001B[1M")
            assertAll(
                { assertEquals(0, f.terminal.historySize) },
                { assertEquals("AAA", f.terminal.getLineAsString(0)) },
                { assertEquals("BBB", f.terminal.getLineAsString(1)) },
                { assertEquals("", f.terminal.getLineAsString(2)) },
                { assertEquals("DDD", f.terminal.getLineAsString(3)) },
            )
        }

        @Test
        fun `Kitty ED22 preserves styled history and clears with BCE at every byte split`() {
            val bytes = "\u001B[22J".encodeToByteArray()
            for (split in 0..bytes.size) {
                val f = Fixture(terminal = TerminalBuffers.create(width = 4, height = 3, maxHistory = 8))
                f.acceptAscii("\u001B[31;44m\u001B[1\"qABCD\u001B[3;2HX\u001B[32;45m")

                fun firstRowAttributes(offset: Int): Pair<List<Long>, List<Long>> {
                    val attrs = LongArray(4)
                    val extras = LongArray(4)
                    (f.terminal as TerminalRenderFrameReader).readRenderFrame(offset) { frame ->
                        frame.copyLine(0, IntArray(4), attrWords = attrs, flags = IntArray(4), extraAttrWords = extras)
                    }
                    return attrs.toList() to extras.toList()
                }
                val oldAttributes = firstRowAttributes(0)
                f.parser.accept(bytes, 0, split)
                f.parser.accept(bytes, split, bytes.size - split)
                val reference = Fixture(terminal = TerminalBuffers.create(width = 4, height = 3))
                reference.acceptAscii("\u001B[1\"q\u001B[32;45m\u001B[2J")
                for (row in 0 until 3) {
                    for (col in 0 until 4) {
                        assertEquals(reference.terminal.getAttrAt(col, row), f.terminal.getAttrAt(col, row))
                    }
                }
                assertEquals(3, f.terminal.historySize)
                assertEquals("ABCD\n\n X\n\n\n", f.terminal.getAllAsString())
                assertEquals(oldAttributes, firstRowAttributes(3))
                assertEquals(2 to 2, f.terminal.cursorCol to f.terminal.cursorRow)
                f.acceptAscii("Y")
                assertEquals('Y'.code, f.terminal.getCodepointAt(2, 2))
            }
        }

        @Test
        fun `ED22 ignores horizontal margins and selective or malformed variants do not archive`() {
            for (sequence in listOf(
                "\u001B[?22J",
                "\u001B[22:1J",
                "\u001B[22;1J",
                "\u001B[>22J",
                "\u001B[999999999999999999999J",
                "\u001B[22\u0018J",
            )) {
                val f = Fixture(terminal = TerminalBuffers.create(width = 4, height = 3, maxHistory = 8))
                f.acceptAscii("AB")
                f.acceptAscii(sequence)
                assertEquals(0, f.terminal.historySize, sequence)
                assertTrue(f.terminal.getLineAsString(0).startsWith("AB"), sequence)
            }
            val f = Fixture(terminal = TerminalBuffers.create(width = 4, height = 3, maxHistory = 8))
            f.acceptAscii("ABCD\u001B[?69h\u001B[2;3s\u001B[22J")
            assertEquals(1, f.terminal.historySize)
            assertEquals("ABCD\n\n\n", f.terminal.getAllAsString())
            assertEquals("\n\n", f.terminal.getScreenAsString())
        }

        @Test
        fun `ED 3 clears retained history while preserving the visible viewport`() {
            val f = Fixture(terminal = TerminalBuffers.create(width = 3, height = 2, maxHistory = 8))
            f.acceptAscii("\u001B[1;1HAAA\u001B[2;1HBBB\u001B[2;1H\r\n")

            assertEquals(1, f.terminal.historySize)

            f.acceptAscii("\u001B[3J")

            assertAll(
                { assertEquals(0, f.terminal.historySize) },
                { assertEquals("BBB", f.terminal.getLineAsString(0)) },
            )
        }

        @Test
        fun `combining mark in later host chunk extends previous core cell`() {
            val f = Fixture(terminal = TerminalBuffers.create(width = 6, height = 2))

            f.acceptAscii("e")
            assertAll(
                { assertEquals("e", f.terminal.getLineAsString(0)) },
                { assertEquals(1, f.terminal.cursorCol) },
            )

            f.parser.accept("\u0301".encodeToByteArray())

            val line = f.terminal.getLine(0)
            val cluster = IntArray(4)
            val length = line.readCluster(0, cluster)
            assertAll(
                { assertTrue(line.isCluster(0)) },
                { assertEquals(2, length) },
                { assertEquals('e'.code, cluster[0]) },
                { assertEquals(0x0301, cluster[1]) },
                { assertEquals(1, f.terminal.cursorCol) },
            )
        }

        @Test
        fun `symbol heavy paste split byte by byte leaves cursor after visual cells`() {
            val text = "∀∂∈ℝ∧∪≡∞ ↑↗↨↻⇣ ┐┼╔╘░►☺♀ ﬁ⑀₂ἠḂӥẄɐː⍎אԱა"
            val bytes = text.encodeToByteArray()
            val expectedCodepoints = text.codePointCount(0, text.length)
            val f = Fixture(terminal = TerminalBuffers.create(width = 120, height = 3))

            for (byte in bytes) {
                f.parser.accept(byteArrayOf(byte))
            }

            assertAll(
                { assertEquals(expectedCodepoints, f.terminal.cursorCol) },
                { assertEquals(0, f.terminal.cursorRow) },
                { assertEquals(text, f.terminal.getLineAsString(0)) },
            )

            (f.terminal as TerminalRenderFrameReader).readRenderFrame { frame ->
                assertAll(
                    { assertEquals(expectedCodepoints, frame.cursor.column) },
                    { assertEquals(0, frame.cursor.row) },
                )
            }
        }

        @Test
        fun `CSI absolute cursor position writes at core coordinates`() {
            val f = Fixture()

            f.acceptAscii("\u001B[2;3HX")
            f.end()

            assertAll(
                { assertEquals('X'.code, f.terminal.getCodepointAt(2, 1)) },
                { assertEquals(3, f.terminal.cursorCol) },
                { assertEquals(1, f.terminal.cursorRow) },
            )
        }

        @Test
        fun `origin mode makes CUP relative to the scroll region`() {
            val f = Fixture()

            f.acceptAscii("\u001B[2;4r")
            f.acceptAscii("\u001B[?6h")
            f.acceptAscii("\u001B[1;1HX")
            f.end()

            assertAll(
                { assertEquals('X'.code, f.terminal.getCodepointAt(0, 1)) },
                { assertEquals(1, f.terminal.cursorCol) },
                { assertEquals(1, f.terminal.cursorRow) },
            )
        }

        @Test
        fun `insert mode shifts existing cells through real core mutation`() {
            val f = Fixture(terminal = TerminalBuffers.create(width = 6, height = 2))

            f.acceptAscii("ABCD")
            f.acceptAscii("\u001B[1;2H")
            f.acceptAscii("\u001B[4h")
            f.acceptAscii("X")
            f.end()

            assertEquals("AXBCD", f.terminal.getLineAsString(0))
        }

        @Test
        fun `new line mode makes LF also return carriage through adapter policy`() {
            val f = Fixture()

            f.acceptAscii("A")
            f.acceptAscii("\u001B[20h")
            f.acceptAscii("\nB")
            f.end()

            assertAll(
                { assertEquals("A", f.terminal.getLineAsString(0)) },
                { assertEquals("B", f.terminal.getLineAsString(1)) },
                { assertEquals(1, f.terminal.cursorCol) },
                { assertEquals(1, f.terminal.cursorRow) },
            )
        }

        @Test
        fun `auto wrap reset keeps printable output on the right edge`() {
            val f = Fixture(terminal = TerminalBuffers.create(width = 3, height = 2))

            f.acceptAscii("\u001B[?7l")
            f.acceptAscii("ABCD")
            f.end()

            assertAll(
                { assertEquals("ABD", f.terminal.getLineAsString(0)) },
                { assertEquals("", f.terminal.getLineAsString(1)) },
                { assertEquals(2, f.terminal.cursorCol) },
            )
        }

        @Test
        fun `RIS hard reset parsed from bytes resets core state`() {
            val f = Fixture(terminal = TerminalBuffers.create(width = 6, height = 2))

            f.acceptAscii("ABC")
            f.acceptAscii("\u001B[1;38;5;196m")
            f.acceptAscii("\u001B[?7l")
            f.acceptAscii("\u001B[2;3H")
            f.acceptAscii("\u001Bc")
            f.acceptAscii("X")
            f.end()

            val attr = f.terminal.getAttrAt(0, 0)

            assertAll(
                { assertEquals("X", f.terminal.getLineAsString(0)) },
                { assertEquals("", f.terminal.getLineAsString(1)) },
                { assertEquals(1, f.terminal.cursorCol) },
                { assertEquals(0, f.terminal.cursorRow) },
                { assertTrue(f.terminal.getModeSnapshot().isAutoWrap) },
                { assertEquals(CellColor.DEFAULT, attr?.foreground) },
                { assertEquals(false, attr?.bold) },
            )
        }

        @Test
        fun `DECSTR soft reset parsed from bytes preserves content and resets soft state`() {
            val f = Fixture(terminal = TerminalBuffers.create(width = 8, height = 3))

            f.acceptAscii("\u001B[?1;6;7;12;25;66;1004;1006;2004h")
            f.acceptAscii("\u001B[4h")
            f.acceptAscii("AB")
            f.acceptAscii("\u001B[1;38;5;196m")
            f.acceptAscii("\u001B[?7l")
            f.acceptAscii("\u001B[1\"q")
            f.acceptAscii("\u001B[!p")
            f.acceptAscii("C")
            f.end()

            val snapshot = f.terminal.getModeSnapshot()
            val attr = f.terminal.getAttrAt(2, 0)

            assertAll(
                { assertEquals("ABC", f.terminal.getLineAsString(0)) },
                { assertFalse(snapshot.isInsertMode) },
                { assertFalse(snapshot.isApplicationCursorKeys) },
                { assertFalse(snapshot.isApplicationKeypad) },
                { assertFalse(snapshot.isOriginMode) },
                { assertTrue(snapshot.isAutoWrap) },
                { assertTrue(snapshot.isCursorVisible) },
                { assertTrue(snapshot.isCursorBlinking) },
                { assertFalse(snapshot.isFocusReportingEnabled) },
                { assertFalse(snapshot.isBracketedPasteEnabled) },
                { assertEquals(MouseEncodingMode.SGR, snapshot.mouseEncodingMode) },
                { assertEquals(CellColor.DEFAULT, attr?.foreground) },
                { assertFalse(attr?.bold == true) },
                { assertFalse(attr?.selectiveEraseProtected == true) },
            )
        }

        @Test
        fun `CR CR LF only advances cursor by exactly one row`() {
            val f = Fixture(terminal = TerminalBuffers.create(width = 80, height = 10))

            // Move to row 5, col 10
            f.acceptAscii("\u001B[6;11H")
            assertEquals(5, f.terminal.cursorRow)
            assertEquals(10, f.terminal.cursorCol)

            // Feed CR CR LF
            f.acceptAscii("\r\r\n")
            assertEquals(6, f.terminal.cursorRow)
            assertEquals(0, f.terminal.cursorCol)
        }

        @Test
        fun `CR CR LF at bottom row scrolls by exactly one line`() {
            val f = Fixture(terminal = TerminalBuffers.create(width = 80, height = 10))

            // Move cursor to bottom row 9, col 10
            f.acceptAscii("\u001B[10;11H")
            assertEquals(9, f.terminal.cursorRow)
            assertEquals(10, f.terminal.cursorCol)

            // Feed CR CR LF
            f.acceptAscii("\r\r\n")
            // Since we were at the bottom row, LF scrolls up.
            // The cursor row remains at 9, column becomes 0.
            assertEquals(9, f.terminal.cursorRow)
            assertEquals(0, f.terminal.cursorCol)
        }

        @Test
        fun `redraw cursor positioning sequence is correct`() {
            val f = Fixture(terminal = TerminalBuffers.create(width = 100, height = 30))

            // simulate end of first draw
            f.acceptAscii("\r\n\r\n\r\n\r\n") // 4 CR LF pairs
            val rowAfterDraw = f.terminal.cursorRow
            f.acceptAscii("\u001B[99C") // right 99 — should stay on same row
            assertEquals(rowAfterDraw, f.terminal.cursorRow)
            assertEquals(99, f.terminal.cursorCol)

            // simulate redraw cursor positioning
            f.acceptAscii("\r") // CR
            f.acceptAscii("\u001B[4A") // up 4
            assertEquals(rowAfterDraw - 4, f.terminal.cursorRow)
            assertEquals(0, f.terminal.cursorCol)
        }
    }

    @Nested
    @DisplayName("mode policy")
    inner class ModePolicy {
        @Test
        fun `ANSI and DEC modes parsed from bytes update core mode snapshot`() {
            val f = Fixture()

            f.acceptAscii("\u001B[4;20h")
            f.acceptAscii("\u001B[?1;5;6;7;12;25;66;69;1004;2004h")

            val snapshot = f.terminal.getModeSnapshot()

            assertAll(
                { assertTrue(snapshot.isInsertMode) },
                { assertTrue(snapshot.isNewLineMode) },
                { assertTrue(snapshot.isApplicationCursorKeys) },
                { assertTrue(snapshot.isReverseVideo) },
                { assertTrue(snapshot.isOriginMode) },
                { assertTrue(snapshot.isAutoWrap) },
                { assertTrue(snapshot.isCursorBlinking) },
                { assertTrue(snapshot.isCursorVisible) },
                { assertTrue(snapshot.isApplicationKeypad) },
                { assertTrue(snapshot.isLeftRightMarginMode) },
                { assertTrue(snapshot.isFocusReportingEnabled) },
                { assertTrue(snapshot.isBracketedPasteEnabled) },
            )
        }

        @Test
        fun `DEC mode reset parsed from bytes updates core mode snapshot`() {
            val f = Fixture()

            f.acceptAscii("\u001B[4;20h\u001B[?1;5;6;7;12;25;66;69;1004;2004h")
            f.acceptAscii("\u001B[4;20l\u001B[?1;5;6;7;12;25;66;69;1004;2004l")

            val snapshot = f.terminal.getModeSnapshot()

            assertAll(
                { assertFalse(snapshot.isInsertMode) },
                { assertFalse(snapshot.isNewLineMode) },
                { assertFalse(snapshot.isApplicationCursorKeys) },
                { assertFalse(snapshot.isReverseVideo) },
                { assertFalse(snapshot.isOriginMode) },
                { assertFalse(snapshot.isAutoWrap) },
                { assertFalse(snapshot.isCursorBlinking) },
                { assertFalse(snapshot.isCursorVisible) },
                { assertFalse(snapshot.isApplicationKeypad) },
                { assertFalse(snapshot.isLeftRightMarginMode) },
                { assertFalse(snapshot.isFocusReportingEnabled) },
                { assertFalse(snapshot.isBracketedPasteEnabled) },
            )
        }

        @Test
        fun `DECBKM set and reset bytes select the Backspace wire byte`() {
            val f = Fixture()

            f.acceptAscii("\u001B[?67h")
            var snapshot = f.terminal.getModeSnapshot()
            assertTrue(snapshot.isBackarrowKeyModeExplicit)
            assertTrue(snapshot.isBackarrowKeySendsBackspace)

            f.acceptAscii("\u001B[?67l")
            snapshot = f.terminal.getModeSnapshot()
            assertTrue(snapshot.isBackarrowKeyModeExplicit)
            assertFalse(snapshot.isBackarrowKeySendsBackspace)
        }

        @Test
        fun `mouse tracking and SGR mouse encoding modes update core snapshot`() {
            val f = Fixture()

            f.acceptAscii("\u001B[?1002;1006h")

            var snapshot = f.terminal.getModeSnapshot()
            assertAll(
                { assertEquals(MouseTrackingMode.BUTTON_EVENT, snapshot.mouseTrackingMode) },
                { assertEquals(MouseEncodingMode.SGR, snapshot.mouseEncodingMode) },
            )

            f.acceptAscii("\u001B[?1002;1006l")

            snapshot = f.terminal.getModeSnapshot()
            assertAll(
                { assertEquals(MouseTrackingMode.OFF, snapshot.mouseTrackingMode) },
                { assertEquals(MouseEncodingMode.DEFAULT, snapshot.mouseEncodingMode) },
            )
        }

        @Test
        fun `UTF8 and URXVT mouse encoding modes update core snapshot`() {
            val f = Fixture()

            f.acceptAscii("\u001B[?1005h")
            assertEquals(MouseEncodingMode.UTF8, f.terminal.getModeSnapshot().mouseEncodingMode)

            f.acceptAscii("\u001B[?1015h")
            assertEquals(MouseEncodingMode.URXVT, f.terminal.getModeSnapshot().mouseEncodingMode)

            f.acceptAscii("\u001B[?1015l")
            assertEquals(MouseEncodingMode.DEFAULT, f.terminal.getModeSnapshot().mouseEncodingMode)
        }

        @Test
        fun `SGR-Pixels mouse encoding mode updates core snapshot`() {
            val f = Fixture()

            f.acceptAscii("\u001B[?1016h")
            assertEquals(MouseEncodingMode.SGR_PIXELS, f.terminal.getModeSnapshot().mouseEncodingMode)

            f.acceptAscii("\u001B[?1016l")
            assertEquals(MouseEncodingMode.DEFAULT, f.terminal.getModeSnapshot().mouseEncodingMode)
        }

        @Test
        fun `synchronized output mode is parsed and updates mode snapshot`() {
            val f = Fixture()

            assertFalse(f.terminal.getModeSnapshot().isSynchronizedOutput)

            f.acceptAscii("\u001B[?2026h")
            assertTrue(f.terminal.getModeSnapshot().isSynchronizedOutput)

            f.acceptAscii("\u001B[?2026l")
            assertFalse(f.terminal.getModeSnapshot().isSynchronizedOutput)
        }

        @Test
        fun `bell private modes 1042 and 1043 are parsed and update mode snapshot`() {
            val f = Fixture()

            val initialSnapshot = f.terminal.getModeSnapshot()
            assertFalse(initialSnapshot.isBellIsUrgent)
            assertFalse(initialSnapshot.isPopOnBell)

            f.acceptAscii("\u001B[?1042h")
            assertTrue(f.terminal.getModeSnapshot().isBellIsUrgent)

            f.acceptAscii("\u001B[?1042l")
            assertFalse(f.terminal.getModeSnapshot().isBellIsUrgent)

            f.acceptAscii("\u001B[?1043h")
            assertTrue(f.terminal.getModeSnapshot().isPopOnBell)

            f.acceptAscii("\u001B[?1043l")
            assertFalse(f.terminal.getModeSnapshot().isPopOnBell)
        }

        @Test
        fun `xterm key option controls update input-facing core mode snapshot`() {
            val f = Fixture()

            f.acceptAscii("\u001B[>4;3m")
            f.acceptAscii("\u001B[>4;1f")

            var snapshot = f.terminal.getModeSnapshot()
            assertAll(
                { assertEquals(ModifyOtherKeysMode.MODE_3, snapshot.modifyOtherKeysMode) },
                { assertEquals(FormatOtherKeysMode.CSI_U, snapshot.formatOtherKeysMode) },
            )

            f.acceptAscii("\u001B[>4m")
            f.acceptAscii("\u001B[>4f")

            snapshot = f.terminal.getModeSnapshot()
            assertAll(
                { assertEquals(ModifyOtherKeysMode.DISABLED, snapshot.modifyOtherKeysMode) },
                { assertEquals(FormatOtherKeysMode.DEFAULT, snapshot.formatOtherKeysMode) },
            )
        }

        @Test
        fun `xterm key modifier query and disable preserve the distinct disabled state`() {
            val f = Fixture()

            f.acceptAscii("\u001B[>4;2m\u001B[?4m")
            assertEquals("\u001B[>4;2m", f.drainResponses())

            f.acceptAscii("\u001B[>4n\u001B[?4m")
            assertAll(
                { assertEquals(-1, f.terminal.getModeSnapshot().modifyOtherKeysMode) },
                { assertEquals("\u001B[>4;65535m", f.drainResponses()) },
            )
        }

        @Test
        fun `terminal response policy suppresses xterm key modifier query responses`() {
            val f = Fixture(hostPolicy = HostPolicy(terminalResponsePolicy = HostControlPolicy.DENY))

            f.acceptAscii("\u001B[?4m")

            assertEquals("", f.drainResponses())
        }

        @Test
        fun `unsupported xterm key option controls leave core mode snapshot unchanged`() {
            val f = Fixture()

            val before = f.terminal.getModeSnapshot()
            f.acceptAscii("\u001B[>5;2m")
            f.acceptAscii("\u001B[>4;9m")
            f.acceptAscii("\u001B[>5;1f")
            f.acceptAscii("\u001B[>4;2f")

            assertEquals(before, f.terminal.getModeSnapshot())
        }

        @Test
        fun `Kitty keyboard flag controls update input-facing core mode snapshot`() {
            val f = Fixture()

            f.acceptAscii("\u001B[=9u")
            assertEquals(
                KittyKeyboardProgressiveFlag.DISAMBIGUATE_ESCAPE_CODES or
                    KittyKeyboardProgressiveFlag.REPORT_ALL_KEYS_AS_ESCAPE_CODES,
                f.terminal.getModeSnapshot().kittyKeyboardFlags,
            )

            f.acceptAscii("\u001B[=2;2u")
            assertEquals(
                KittyKeyboardProgressiveFlag.DISAMBIGUATE_ESCAPE_CODES or
                    KittyKeyboardProgressiveFlag.REPORT_ALL_KEYS_AS_ESCAPE_CODES,
                f.terminal.getModeSnapshot().kittyKeyboardFlags,
            )

            f.acceptAscii("\u001B[=1;3u")
            assertEquals(
                KittyKeyboardProgressiveFlag.REPORT_ALL_KEYS_AS_ESCAPE_CODES,
                f.terminal.getModeSnapshot().kittyKeyboardFlags,
            )
        }

        @Test
        fun `Kitty keyboard controls mask unsupported flags through core storage`() {
            val f = Fixture()

            f.acceptAscii("\u001B[=1023u")

            assertEquals(KittyKeyboardProgressiveFlag.DEFAULT_HOST_SUPPORTED_MASK, f.terminal.getModeSnapshot().kittyKeyboardFlags)
        }

        @Test
        fun `rich host capability enables every encoder-supported Kitty flag through parser host core pipeline`() {
            val f = Fixture(kittyKeyboardSupportedFlags = KittyKeyboardProgressiveFlag.ENCODER_SUPPORTED_MASK)

            f.acceptAscii("\u001B[=31u\u001B[?u")

            assertEquals(KittyKeyboardProgressiveFlag.ENCODER_SUPPORTED_MASK, f.terminal.getModeSnapshot().kittyKeyboardFlags)
            assertEquals("\u001B[?31u", f.drainResponses())
        }

        @Test
        fun `host capability mask constrains Kitty push state as well as replace set and clear`() {
            val f = Fixture()

            f.acceptAscii("\u001B[=9u\u001B[>31u")

            assertEquals(KittyKeyboardProgressiveFlag.DEFAULT_HOST_SUPPORTED_MASK, f.terminal.getModeSnapshot().kittyKeyboardFlags)
        }

        @Test
        fun `Kitty keyboard query reports active flags through the parser host core pipeline`() {
            val f = Fixture()

            f.acceptAscii("\u001B[=9u\u001B[?u")

            assertEquals("\u001B[?9u", f.drainResponses())
        }

        @Test
        fun `terminal response policy suppresses Kitty keyboard query responses`() {
            val f = Fixture(hostPolicy = HostPolicy(terminalResponsePolicy = HostControlPolicy.DENY))

            f.acceptAscii("\u001B[?u")

            assertEquals("", f.drainResponses())
        }

        @Test
        fun `unsupported Kitty keyboard controls leave core mode snapshot unchanged`() {
            val f = Fixture()

            f.acceptAscii("\u001B[=3u")
            val before = f.terminal.getModeSnapshot()

            f.acceptAscii("\u001B[=1;9u")
            f.acceptAscii("\u001B[>5;2u")
            f.acceptAscii("\u001B[<2;3u")

            assertEquals(before, f.terminal.getModeSnapshot())
        }

        @Test
        fun `Kitty keyboard push and pop sequences update core mode snapshot`() {
            val f = Fixture()

            // 1. Set initial flags to 9: CSI = 9 u
            f.acceptAscii("\u001B[=9u")
            assertEquals(9, f.terminal.getModeSnapshot().kittyKeyboardFlags)

            // 2. Push flags 8: CSI > 8 u
            f.acceptAscii("\u001B[>8u")
            assertEquals(8, f.terminal.getModeSnapshot().kittyKeyboardFlags)

            // 3. Pop restores the baseline established by set: CSI < 1 u
            f.acceptAscii("\u001B[<1u")
            assertEquals(9, f.terminal.getModeSnapshot().kittyKeyboardFlags)

            // 4. Push 8, then pop using default count (omitted parameter) which defaults to 1: CSI < u
            f.acceptAscii("\u001B[>8u")
            assertEquals(8, f.terminal.getModeSnapshot().kittyKeyboardFlags)
            f.acceptAscii("\u001B[<u")
            assertEquals(9, f.terminal.getModeSnapshot().kittyKeyboardFlags)
            f.acceptAscii("\u001B[<u")
            assertEquals(0, f.terminal.getModeSnapshot().kittyKeyboardFlags)
        }

        @Test
        fun `Kitty baseline set push and counted pop replies agree across every byte split`() {
            val cases =
                listOf(
                    "\u001B[=1u\u001B[?u\u001B[>8u\u001B[?u\u001B[<1u\u001B[?u\u001B[<1u\u001B[?u" to listOf(1, 8, 1, 0),
                    "\u001B[=1u\u001B[>8u\u001B[<2u\u001B[?u" to listOf(0),
                    "\u001B[=1u\u001B[>u\u001B[?u\u001B[<0u\u001B[?u" to listOf(0, 1),
                    "\u001B[=4;2u\u001B[>8u\u001B[=16;2u\u001B[?u\u001B[<u\u001B[?u" to listOf(24, 4),
                    "\u001B[=3u\u001B[>8u\u001B[=8;3u\u001B[>2u\u001B[<u\u001B[?u\u001B[<u\u001B[?u" to listOf(0, 3),
                    "\u001B[=0u\u001B[>8u\u001B[<u\u001B[?u\u001B[<u\u001B[?u" to listOf(0, 0),
                    "\u001B[=1u\u001B[=1;3u\u001B[?u\u001B[<u\u001B[?u" to listOf(0, 0),
                    "\u001B[=1u\u001B[>8u\u001B[<99999999999999999999u\u001B[?u\u001B[>2u\u001B[<u\u001B[?u" to listOf(0, 0),
                )
            for ((commands, replies) in cases) {
                val bytes = (commands + "X").encodeToByteArray()
                val expectedReplies = replies.joinToString("") { "\u001B[?${it}u" }
                for (split in 0..bytes.size) {
                    val f = Fixture(kittyKeyboardSupportedFlags = 31)
                    f.parser.accept(bytes, 0, split)
                    f.parser.accept(bytes, split, bytes.size - split)
                    f.end()
                    assertAll(
                        "commands=$commands split=$split",
                        { assertEquals(expectedReplies, f.drainResponses()) },
                        { assertEquals(replies.last(), f.terminal.getModeSnapshot().kittyKeyboardFlags) },
                        { assertEquals('X'.code, f.terminal.getCodepointAt(0, 0)) },
                    )
                }
            }
        }

        @Test
        fun `Kitty capacity counts active entries and evicts the oldest baseline on the wire`() {
            for (pushes in listOf(30, 31, 32, 33, 64)) {
                for (count in listOf(30, 31, 32, 33, Int.MAX_VALUE)) {
                    val setup = "\u001B[=1u" + "\u001B[>8u".repeat(pushes)
                    val bytes = "\u001B[<${count}u\u001B[?uX".encodeToByteArray()
                    val expected =
                        when {
                            count >= minOf(pushes + 1, 32) -> 0
                            count == pushes -> 1
                            else -> 8
                        }
                    for (split in 0..bytes.size) {
                        val f = Fixture()
                        f.acceptAscii(setup)
                        f.parser.accept(bytes, 0, split)
                        f.parser.accept(bytes, split, bytes.size - split)
                        f.end()
                        assertAll(
                            "pushes=$pushes count=$count split=$split",
                            { assertEquals(expected, f.terminal.getModeSnapshot().kittyKeyboardFlags) },
                            { assertEquals("\u001B[?${expected}u", f.drainResponses()) },
                            { assertEquals('X'.code, f.terminal.getCodepointAt(0, 0)) },
                        )
                    }
                }
            }
        }

        @Test
        fun `Kitty baselines remain screen local through retaining and clearing screen transitions`() {
            for (mode in listOf(47, 1047, 1049)) {
                val wire =
                    "\u001B[=1u\u001B[>8u\u001B[?${mode}h\u001B[=2u\u001B[>4u\u001B[<u\u001B[?u" +
                        "\u001B[?${mode}l\u001B[<u\u001B[?u\u001B[?${mode}h\u001B[?u\u001B[<u\u001B[?uX"
                val bytes = wire.encodeToByteArray()
                val altFlags = if (mode == 47) 2 else 0
                for (split in 0..bytes.size) {
                    val f = Fixture(kittyKeyboardSupportedFlags = 31)
                    f.parser.accept(bytes, 0, split)
                    f.parser.accept(bytes, split, bytes.size - split)
                    f.end()
                    assertAll(
                        "mode=$mode split=$split",
                        { assertEquals("\u001B[?2u\u001B[?1u\u001B[?${altFlags}u\u001B[?0u", f.drainResponses()) },
                        { assertEquals('X'.code, f.terminal.getCodepointAt(0, 0)) },
                    )
                }
            }
        }

        @Test
        fun `wire resets clear both Kitty baselines and prevent stale restoration`() {
            for (reset in listOf("\u001B" + "c", "\u001B[!p")) {
                val bytes =
                    "${reset}\u001B[?u\u001B[?1049l\u001B[<u\u001B[?u\u001B[>8u\u001B[<u\u001B[?uX"
                        .encodeToByteArray()
                for (split in 0..bytes.size) {
                    val f = Fixture()
                    f.acceptAscii("\u001B[=1u\u001B[>8u\u001B[?1049h\u001B[=1u\u001B[>8u")
                    f.parser.accept(bytes, 0, split)
                    f.parser.accept(bytes, split, bytes.size - split)
                    f.end()
                    assertEquals("\u001B[?0u\u001B[?0u\u001B[?0u", f.drainResponses(), "reset=$reset split=$split")
                    assertEquals('X'.code, f.terminal.getCodepointAt(0, 0))
                }
            }
        }

        @Test
        fun `Kitty counted pops reset exhausted stacks across every byte split`() {
            for (count in listOf("", "0", "31", "32", "33", "2147483647", "99999999999999999999")) {
                val bytes = "\u001B[<${count}u\u001B[?uX".encodeToByteArray()
                for (split in 0..bytes.size) {
                    val f = Fixture()
                    f.acceptAscii("\u001B[=9u")
                    repeat(33) { f.acceptAscii("\u001B[>8u") }
                    f.parser.accept(bytes, 0, split)
                    f.parser.accept(bytes, split, bytes.size - split)
                    f.end()

                    val expected = if (count in listOf("", "0", "31")) 8 else 0
                    assertAll(
                        "count=$count split=$split",
                        { assertEquals(expected, f.terminal.getModeSnapshot().kittyKeyboardFlags) },
                        { assertEquals("\u001B[?${expected}u", f.drainResponses()) },
                        { assertEquals('X'.code, f.terminal.getCodepointAt(0, 0)) },
                    )
                }
            }
        }

        @Test
        fun `Kitty saturated pops affect only the active screen and respect response denial`() {
            val policy = HostPolicy(terminalResponsePolicy = HostControlPolicy.DENY)
            val f = Fixture(hostPolicy = policy)
            f.acceptAscii("\u001B[>1u\u001B[>9u\u001B[?1049h\u001B[>8u")
            f.acceptAscii("\u001B[<2147483647u\u001B[?u")
            assertEquals(0, f.terminal.getModeSnapshot().kittyKeyboardFlags)
            assertEquals("", f.drainResponses())

            f.acceptAscii("\u001B[?1049l")
            assertEquals(9, f.terminal.getModeSnapshot().kittyKeyboardFlags)
            f.acceptAscii("\u001B[<u")
            assertEquals(1, f.terminal.getModeSnapshot().kittyKeyboardFlags)
            f.acceptAscii("\u001B[<2147483647u\u001B[?u")
            assertEquals(0, f.terminal.getModeSnapshot().kittyKeyboardFlags)
            assertEquals("", f.drainResponses())
        }

        @Test
        fun `DECCOLM set and reset resize the core width`() {
            val f =
                Fixture(terminal = TerminalBuffers.create(width = 80, height = 3))

            f.acceptAscii("\u001B[?3h")
            assertEquals(132, f.terminal.width)

            f.acceptAscii("\u001B[?3l")
            assertEquals(80, f.terminal.width)
        }

        @Test
        fun `DECCOLM resets logical geometry independently of window policy`() {
            for (policy in HostControlPolicy.entries) {
                for (sequence in listOf("\u001B[?3h", "\u001B[?3l")) {
                    val columns = if (sequence.endsWith('h')) 132 else 80
                    val f =
                        Fixture(
                            terminal = TerminalBuffers.create(width = 90, height = 5),
                            hostPolicy = HostPolicy(windowManipulationPolicy = policy),
                        )
                    f.acceptAscii("keep\u001B[3g\u001B[1;5H\u001BH\u001B[2;4r\u001B[?69h\u001B[3;9s\u001B[?6h")
                    f.acceptAscii(sequence)
                    assertEquals(columns, f.terminal.width)
                    assertEquals("", f.terminal.getLineAsString(0))
                    assertEquals(0, f.terminal.cursorCol)
                    assertEquals(0, f.terminal.cursorRow)
                    f.acceptAscii("\t")
                    assertEquals(8, f.terminal.cursorCol)
                    f.acceptAscii("\u001B[99;999H")
                    assertEquals(columns - 1, f.terminal.cursorCol)
                    assertEquals(4, f.terminal.cursorRow)
                }
            }
        }

        @Test
        fun `DSR CPR and DA parsed from bytes queue terminal-to-host responses`() {
            val f = Fixture(terminal = TerminalBuffers.create(width = 10, height = 5))

            f.acceptAscii("\u001B[5n")
            f.acceptAscii("\u001B[2;3H")
            f.acceptAscii("\u001B[6n")
            f.acceptAscii("\u001B[?6n")
            f.acceptAscii("\u001B[c")
            f.acceptAscii("\u001B[>c")
            f.acceptAscii("\u001B[=c")
            f.end()

            assertEquals(
                "\u001B[0n\u001B[2;3R\u001B[?2;3R\u001B[?64;1;6;22;28c\u001B[>41;0;0c",
                f.drainResponses(),
            )
        }

        @Test
        fun `color scheme query survives every chunk boundary and uses terminal response policy`() {
            val query = "\u001B[?996n"
            for (policy in HostControlPolicy.entries) {
                for (split in 0..query.length) {
                    val f = Fixture(hostPolicy = HostPolicy(terminalResponsePolicy = policy, palettePolicy = HostControlPolicy.DENY))
                    f.acceptAscii(query.take(split))
                    f.acceptAscii(query.drop(split))
                    f.end()
                    assertEquals(if (policy == HostControlPolicy.ALLOW) "\u001B[?997;1n" else "", f.drainResponses())
                }
            }
        }

        @Test
        fun `invalid color scheme requests are silent and do not prevent the next query`() {
            for (request in listOf("996n", "?997;1n", ">996n", "?996;1n", "?996:1n", "?999999999999999999999996n", "?n")) {
                val f = Fixture()
                f.acceptAscii("\u001B[$request")
                assertEquals("", f.drainResponses(), request)
                f.acceptAscii("\u001B[?996n")
                assertEquals("\u001B[?997;1n", f.drainResponses(), request)
            }
        }

        @Test
        fun `terminal response policy can deny DSR CPR and DA responses`() {
            val f =
                Fixture(
                    terminal = TerminalBuffers.create(width = 10, height = 5),
                    hostPolicy = HostPolicy(terminalResponsePolicy = HostControlPolicy.DENY),
                )

            f.acceptAscii("\u001B[5n")
            f.acceptAscii("\u001B[6n")
            f.acceptAscii("\u001B[c")
            f.acceptAscii("\u001B[>c")
            f.end()

            assertEquals("", f.drainResponses())
        }

        @Test
        fun `safe xterm window reports parsed from bytes queue terminal-to-host responses`() {
            val f = Fixture(terminal = TerminalBuffers.create(width = 120, height = 40))

            f.terminal.setWindowSizePixels(width = 800, height = 400)
            f.acceptAscii("\u001B[14t")
            f.acceptAscii("\u001B[18t")
            f.acceptAscii("\u001B[8;10;20t")
            f.end()

            assertEquals("\u001B[4;400;800t\u001B[8;40;120t", f.drainResponses())
        }

        @Test
        fun `terminal response policy can deny safe xterm window reports`() {
            val f =
                Fixture(
                    terminal = TerminalBuffers.create(width = 120, height = 40),
                    hostPolicy = HostPolicy(terminalResponsePolicy = HostControlPolicy.DENY),
                )

            f.terminal.setWindowSizePixels(width = 800, height = 400)
            f.acceptAscii("\u001B[14t")
            f.acceptAscii("\u001B[18t")
            f.end()

            assertEquals("", f.drainResponses())
        }

        @Test
        fun `cell pixel reports survive every byte split and obey only terminal response permission`() {
            val query = "\u001B[16t"
            for (policy in HostControlPolicy.entries) {
                for (split in 0..query.length) {
                    val f =
                        Fixture(
                            terminal = TerminalBuffers.create(width = 100, height = 30),
                            hostPolicy = HostPolicy(terminalResponsePolicy = policy, windowManipulationPolicy = HostControlPolicy.DENY),
                        )
                    f.terminal.resize(100, 30, 0, 800, 600)
                    f.acceptAscii(query.take(split))
                    f.acceptAscii(query.drop(split))
                    f.end()
                    assertEquals(if (policy == HostControlPolicy.ALLOW) "\u001B[6;20;8t" else "", f.drainResponses())
                }
            }
        }

        @Test
        fun `malformed cell pixel queries are ignored and recover before the next report`() {
            for (request in listOf("16;1t", "16;t", "16:1t", "?16t", "16 t", "99999999999999999999916t", "16\u0018", "16\u001a")) {
                val f = Fixture(terminal = TerminalBuffers.create(width = 100, height = 30))
                f.terminal.resize(100, 30, 0, 800, 600)
                f.acceptAscii("\u001B[$request")
                assertEquals("", f.drainResponses(), request)
                f.acceptAscii("\u001B[16t\u001B[6n")
                f.end()
                assertEquals("\u001B[6;20;8t\u001B[1;1R", f.drainResponses(), request)
            }
        }

        @Test
        fun `palette policy can deny palette query responses`() {
            val f = Fixture(hostPolicy = HostPolicy(palettePolicy = HostControlPolicy.DENY))

            f.sink.queryPaletteColor(1)
            f.sink.queryDynamicColor(10)

            assertEquals("", f.drainResponses())
        }

        @Test
        fun `DECSLRM parsed from bytes updates core left right margins when mode is enabled`() {
            val f = Fixture(terminal = TerminalBuffers.create(width = 8, height = 3))

            f.acceptAscii("\u001B[?69h")
            f.acceptAscii("\u001B[3;6s")
            f.end()

            assertAll(
                { assertEquals(0, f.terminal.cursorCol) },
                { assertEquals(0, f.terminal.cursorRow) },
            )
        }

        @ParameterizedTest
        @ValueSource(strings = ["S", "T", "L", "M"])
        fun `vertical edits preserve horizontal guards through every byte split`(command: String) {
            for (count in listOf("", "0", "1", "2", "99")) {
                val middle =
                    when (command) {
                        "S" ->
                            when (count) {
                                "2" -> listOf("bbDDDD22", "cc    33", "dd    44")
                                "99" -> listOf("bb    22", "cc    33", "dd    44")
                                else -> listOf("bbCCCC22", "ccDDDD33", "dd    44")
                            }
                        "T" ->
                            when (count) {
                                "2" -> listOf("bb    22", "cc    33", "ddBBBB44")
                                "99" -> listOf("bb    22", "cc    33", "dd    44")
                                else -> listOf("bb    22", "ccBBBB33", "ddCCCC44")
                            }
                        "L" ->
                            when (count) {
                                "2", "99" -> listOf("bbBBBB22", "cc    33", "dd    44")
                                else -> listOf("bbBBBB22", "cc    33", "ddCCCC44")
                            }
                        else ->
                            when (count) {
                                "2", "99" -> listOf("bbBBBB22", "cc    33", "dd    44")
                                else -> listOf("bbBBBB22", "ccDDDD33", "dd    44")
                            }
                    }
                // SU/SD operate on the region even with the cursor above it; IL/DL start at the cursor.
                val cursorRow = if (command == "S" || command == "T") 0 else 2
                val stream =
                    (
                        "\u001B[1;1HaaAAAA11\u001B[2;1HbbBBBB22\u001B[3;1HccCCCC33" +
                            "\u001B[4;1HddDDDD44\u001B[5;1HeeEEEE55" +
                            "\u001B[?69h\u001B[3;6s\u001B[2;4r\u001B[${cursorRow + 1};4H\u001B[$count$command"
                    ).encodeToByteArray()
                for (split in 0..stream.size) {
                    val f = Fixture(terminal = TerminalBuffers.create(width = 8, height = 5, maxHistory = 8))
                    f.parser.accept(stream, 0, split)
                    f.parser.accept(stream, split, stream.size - split)
                    f.end()
                    val context = "command=$command count=$count split=$split"
                    assertEquals(
                        listOf("aaAAAA11") + middle + "eeEEEE55",
                        (0 until 5).map(f.terminal::getLineAsString),
                        context,
                    )
                    assertEquals(cursorRow, f.terminal.cursorRow, context)
                    assertEquals(3, f.terminal.cursorCol, context)
                    assertEquals(0, f.terminal.historySize, context)
                }
            }
        }

        @ParameterizedTest
        @ValueSource(strings = ["\n", "\u000B", "\u000C", "\u001BD", "\u001BE", "\u001BM", "XY"])
        fun `index and wrapping scroll only the horizontal region without adding history`(command: String) {
            for (alternate in listOf(false, true)) {
                for (origin in listOf(false, true)) {
                    val f = Fixture(terminal = TerminalBuffers.create(width = 8, height = 4, maxHistory = 8))
                    f.acceptAscii("PRIMARY")
                    if (alternate) f.acceptAscii("\u001B[?1049h")
                    val reverse = command == "\u001BM"
                    val wrap = command == "XY"
                    val row = if (reverse) 1 else 3
                    val col = if (wrap) 6 else 4
                    val stream =
                        (
                            "\u001B[1;1HaaAAAA11\u001B[2;1HbbBBBB22" +
                                "\u001B[3;1HccCCCC33\u001B[4;1HddDDDD44" +
                                "\u001B[?69h\u001B[3;6s\u001B[1;3r" +
                                (if (origin) "\u001B[?6h" else "") +
                                "\u001B[$row;${if (origin) col - 2 else col}H$command"
                        ).encodeToByteArray()
                    for (byte in stream) f.parser.accept(byteArrayOf(byte))
                    f.end()
                    val expected =
                        when {
                            reverse -> listOf("aa    11", "bbAAAA22", "ccBBBB33", "ddDDDD44")
                            wrap -> listOf("aaBBBB11", "bbCCCX22", "ccY   33", "ddDDDD44")
                            else -> listOf("aaBBBB11", "bbCCCC22", "cc    33", "ddDDDD44")
                        }
                    val context = "command=$command alternate=$alternate origin=$origin"
                    assertEquals(expected, (0 until 4).map(f.terminal::getLineAsString), context)
                    assertEquals(if (reverse) 0 else 2, f.terminal.cursorRow, context)
                    assertEquals(if (command == "\u001BE") 2 else 3, f.terminal.cursorCol, context)
                    assertEquals(0, f.terminal.historySize, context)
                    if (alternate) {
                        f.acceptAscii("\u001B[?1049l")
                        assertEquals("PRIMARY", f.terminal.getLineAsString(0), context)
                        assertEquals(0, f.terminal.historySize, context)
                    }
                }
            }
        }

        @Test
        fun `alternate screen mode 47 switches buffers without clearing alt content`() {
            val f = Fixture()

            f.acceptAscii("P\u001B[?47hA\u001B[?47lQ\u001B[?47h")
            assertEquals("A", f.terminal.getLineAsString(0))

            f.acceptAscii("B")
            f.end()
            assertEquals("AB", f.terminal.getLineAsString(0))
        }

        @ParameterizedTest
        @ValueSource(strings = ["S", "T", "L", "M"])
        fun `horizontal scrolling repairs boundary spans and preserves moved graphemes and attributes`(command: String) {
            val f = Fixture(terminal = TerminalBuffers.create(width = 10, height = 4))
            f.acceptAscii(
                "\u001B[1;1HTOP-------\u001B[4;1HBOTTOM----" +
                    "\u001B[2;1H\u001B[31;1ma界e\u0301🙂界Z!" +
                    "\u001B[3;1Hb界o\u0308👩‍💻界Y!\u001B[0m" +
                    "\u001B[?69h\u001B[3;7s\u001B[2;3r\u001B[2;4H\u001B[44m",
            )
            val sourceRow = if (command == "S" || command == "M") 2 else 1
            val movedAttributes = f.terminal.getAttrAt(3, sourceRow)
            f.acceptAscii("\u001B[$command")
            f.end()

            val expected =
                if (sourceRow == 2) {
                    listOf("TOP-------", "a  o\u0308👩‍💻  Z!", "b       Y!", "BOTTOM----")
                } else {
                    listOf("TOP-------", "a       Z!", "b  e\u0301🙂  Y!", "BOTTOM----")
                }
            assertEquals(expected, (0 until 4).map(f.terminal::getLineAsString))
            assertEquals(movedAttributes, f.terminal.getAttrAt(3, 3 - sourceRow))
            assertEquals(CellColor.indexed(4), f.terminal.getAttrAt(3, sourceRow)?.background)
            assertEquals(1, f.terminal.cursorRow)
            assertEquals(3, f.terminal.cursorCol)
            assertEquals(0, f.terminal.historySize)
        }

        @ParameterizedTest
        @ValueSource(strings = ["\u001B[?69l", "\u001B[s", "\u001B[0;0s"])
        fun `disabling or resetting horizontal margins restores full width scrolling and history`(reset: String) {
            val f = Fixture(terminal = TerminalBuffers.create(width = 8, height = 3, maxHistory = 4))
            f.acceptAscii(
                "\u001B[1;1HaaAAAA11\u001B[2;1HbbBBBB22\u001B[3;1HccCCCC33" +
                    "\u001B[?69h\u001B[3;6s$reset\u001B[3;4H\n",
            )
            f.end()
            assertEquals(listOf("bbBBBB22", "ccCCCC33", ""), (0 until 3).map(f.terminal::getLineAsString))
            assertEquals("aaAAAA11\nbbBBBB22\nccCCCC33\n", f.terminal.getAllAsString())
            assertEquals(1, f.terminal.historySize)
            assertEquals(2, f.terminal.cursorRow)
            assertEquals(3, f.terminal.cursorCol)
        }

        @ParameterizedTest
        @ValueSource(strings = ["L", "M"])
        fun `line edits outside vertical margins leave horizontal region untouched`(command: String) {
            for (row in listOf(1, 5)) {
                val f = Fixture(terminal = TerminalBuffers.create(width = 8, height = 5))
                f.acceptAscii(
                    "\u001B[1;1HaaAAAA11\u001B[2;1HbbBBBB22\u001B[3;1HccCCCC33" +
                        "\u001B[4;1HddDDDD44\u001B[5;1HeeEEEE55" +
                        "\u001B[?69h\u001B[3;6s\u001B[2;4r\u001B[$row;4H\u001B[99$command",
                )
                f.end()
                assertEquals(
                    listOf("aaAAAA11", "bbBBBB22", "ccCCCC33", "ddDDDD44", "eeEEEE55"),
                    (0 until 5).map(f.terminal::getLineAsString),
                )
                assertEquals(row - 1, f.terminal.cursorRow)
                assertEquals(3, f.terminal.cursorCol)
            }
        }

        @Test
        fun `alternate screen mode 1047 switches buffers and clears alt content on entry`() {
            val f = Fixture()

            f.acceptAscii("\u001B[?47hA")
            f.acceptAscii("\u001B[?47l")
            f.acceptAscii("\u001B[?1047h")
            assertEquals("", f.terminal.getLineAsString(0))

            f.acceptAscii("B")
            f.acceptAscii("\u001B[?1047l")
            f.acceptAscii("\u001B[?47h")
            assertEquals("B", f.terminal.getLineAsString(0))
        }

        @Test
        fun `alternate screen mode 1048 saves and restores cursor without switching buffers`() {
            val f = Fixture()

            f.acceptAscii("AB")
            f.acceptAscii("\u001B[?1048h")
            f.acceptAscii("\u001B[2;4H")
            f.acceptAscii("\u001B[?1048l")
            f.acceptAscii("C")
            f.end()

            assertEquals("ABC", f.terminal.getLineAsString(0))
        }

        @Test
        fun `alternate screen mode 1049 switches buffers and restores the primary cursor`() {
            val f = Fixture()

            f.acceptAscii("P\u001B[?1049hA\u001B[?1049lQ\u001B[?47h")
            assertEquals("A", f.terminal.getLineAsString(0))

            f.acceptAscii("\u001B[?47l")
            assertEquals("PQ", f.terminal.getLineAsString(0))
        }

        @Test
        fun `alternate modes preserve primary protected wide content across resize and reset lifecycle`() {
            val f = Fixture(terminal = TerminalBuffers.create(width = 8, height = 3, maxHistory = 4))

            f.acceptAscii("\u001B[?69h\u001B[3;6s\u001B[2;3r\u001B[1\"q\u001B[2;3H🙂")
            f.acceptAscii("\u001B[?1048h\u001B[1;1H\u001B[?1048lR")

            assertAll(
                { assertEquals(0x1F642, f.terminal.getCodepointAt(2, 1)) },
                { assertTrue(f.terminal.getAttrAt(2, 1)?.selectiveEraseProtected == true) },
                { assertEquals('R'.code, f.terminal.getCodepointAt(4, 1)) },
            )

            f.acceptAscii("\u001B[?47hALT")
            f.terminal.resize(newWidth = 6, newHeight = 3)
            f.acceptAscii("\u001B[?47l")

            assertAll(
                { assertEquals(0x1F642, f.terminal.getCodepointAt(2, 1)) },
                { assertTrue(f.terminal.getAttrAt(2, 1)?.selectiveEraseProtected == true) },
                { assertEquals('R'.code, f.terminal.getCodepointAt(4, 1)) },
            )

            f.acceptAscii("\u001B[?47hS\u001B[?47l\u001B[?1047h")
            assertEquals("", f.terminal.getLineAsString(0))
            f.acceptAscii("\u001B[?1047l\u001B[?1049hZ")

            f.terminal.reset()

            assertAll(
                { assertEquals(0, f.terminal.historySize) },
                { assertEquals(6, f.terminal.width) },
                { assertEquals(3, f.terminal.height) },
                { assertEquals("", f.terminal.getLineAsString(0)) },
                { assertFalse(f.terminal.getModeSnapshot().isLeftRightMarginMode) },
            )
        }

        @Test
        fun `horizontal margins and alternate screen are invariant under byte chunking`() {
            val stream = "\u001B[?69h\u001B[3;5sAB\u001B[?1049hZ\u001B[?1049lC".encodeToByteArray()

            for (chunkSize in 1..stream.size) {
                val f = Fixture(terminal = TerminalBuffers.create(width = 8, height = 3))
                var offset = 0
                while (offset < stream.size) {
                    val length = minOf(chunkSize, stream.size - offset)
                    f.parser.accept(stream, offset, length)
                    offset += length
                }
                f.end()

                assertAll(
                    { assertEquals("ABC", f.terminal.getLineAsString(0), "chunkSize=$chunkSize") },
                    { assertEquals(3, f.terminal.cursorCol, "chunkSize=$chunkSize") },
                    { assertEquals(0, f.terminal.cursorRow, "chunkSize=$chunkSize") },
                )
            }
        }

        @Test
        fun `origin mode addresses the intersection of vertical and horizontal margins under every chunking`() {
            val stream = "\u001B[?69h\u001B[3;6s\u001B[2;4r\u001B[?6h\u001B[1;1HX\u001B[?6l\u001B[1;1HY".encodeToByteArray()

            for (chunkSize in 1..stream.size) {
                val f = Fixture(terminal = TerminalBuffers.create(width = 8, height = 5))
                var offset = 0
                while (offset < stream.size) {
                    val length = minOf(chunkSize, stream.size - offset)
                    f.parser.accept(stream, offset, length)
                    offset += length
                }
                f.end()

                assertAll(
                    { assertEquals('X'.code, f.terminal.getCodepointAt(2, 1), "chunkSize=$chunkSize") },
                    { assertEquals('Y'.code, f.terminal.getCodepointAt(0, 0), "chunkSize=$chunkSize") },
                    { assertEquals(1, f.terminal.cursorCol, "chunkSize=$chunkSize") },
                    { assertEquals(0, f.terminal.cursorRow, "chunkSize=$chunkSize") },
                )
            }
        }

        @Test
        fun `alternate screen cursor styling cannot replace the primary cursor presentation`() {
            for (entry in listOf(47, 1047, 1049)) {
                for (exit in listOf(47, 1047, 1049)) {
                    for (style in 1..6) {
                        val f = Fixture()
                        f.acceptAscii("\u001B[$style q\u001B[?${entry}h\u001B[2 q\u001B[?12l")
                        // Repeated entry must not overwrite the saved primary presentation.
                        f.acceptAscii("\u001B[?${entry}h\u001B[?${exit}l\u001B[?${exit}l")
                        f.acceptAscii("\u001BP\$q q\u001B\\")
                        assertEquals("\u001BP1\$r$style q\u001B\\", f.drainResponses(), "entry=$entry exit=$exit style=$style")
                        assertEquals(style % 2 == 1, f.terminal.getModeSnapshot().isCursorBlinking)
                    }
                }
            }
        }

        @ParameterizedTest
        @ValueSource(strings = ["\u001B[ q", "\u001B[0 q"])
        fun `default cursor style restores configured shape and blinking across every split`(reset: String) {
            for (shape in TerminalRenderCursorShape.entries) {
                val bytes = reset.encodeToByteArray()
                for (split in 0..bytes.size) {
                    val f = Fixture()
                    f.terminal.setDefaultCursorShape(shape)
                    f.acceptAscii("text\u001B[2;4H\u001B[31m\u001B[?25l\u001B[4 q")
                    f.parser.accept(bytes, 0, split)
                    f.parser.accept(bytes, split, bytes.size - split)
                    (f.terminal as TerminalRenderFrameReader).readRenderFrame { frame ->
                        assertEquals(shape, frame.cursor.shape)
                        assertTrue(frame.cursor.blinking)
                        assertFalse(frame.cursor.visible)
                    }
                    assertEquals(3, f.terminal.cursorCol)
                    assertEquals(1, f.terminal.cursorRow)
                    assertEquals("text", f.terminal.getLineAsString(0))
                    // Explicit style 1 remains blinking block regardless of the configured default.
                    f.acceptAscii("\u001B[1 q")
                    (f.terminal as TerminalRenderFrameReader).readRenderFrame { frame ->
                        assertEquals(TerminalRenderCursorShape.BLOCK, frame.cursor.shape)
                        assertTrue(frame.cursor.blinking)
                    }
                }
            }
        }

        @Test
        fun `DECSCUSR cursor style parsed from bytes updates core cursor shape and blinking`() {
            val f = Fixture()

            // Omitted style restores the configured default, initially blinking block.
            f.acceptAscii("\u001B[ q")
            (f.terminal as TerminalRenderFrameReader).readRenderFrame { frame ->
                assertAll(
                    { assertTrue(frame.cursor.blinking) },
                    { assertEquals(TerminalRenderCursorShape.BLOCK, frame.cursor.shape) },
                )
            }

            // 2 -> Steady Block
            f.acceptAscii("\u001B[2 q")
            (f.terminal as TerminalRenderFrameReader).readRenderFrame { frame ->
                assertAll(
                    { assertFalse(frame.cursor.blinking) },
                    { assertEquals(TerminalRenderCursorShape.BLOCK, frame.cursor.shape) },
                )
            }

            // 3 -> Blinking Underline
            f.acceptAscii("\u001B[3 q")
            (f.terminal as TerminalRenderFrameReader).readRenderFrame { frame ->
                assertAll(
                    { assertTrue(frame.cursor.blinking) },
                    { assertEquals(TerminalRenderCursorShape.UNDERLINE, frame.cursor.shape) },
                )
            }

            // 4 -> Steady Underline
            f.acceptAscii("\u001B[4 q")
            (f.terminal as TerminalRenderFrameReader).readRenderFrame { frame ->
                assertAll(
                    { assertFalse(frame.cursor.blinking) },
                    { assertEquals(TerminalRenderCursorShape.UNDERLINE, frame.cursor.shape) },
                )
            }

            // 5 -> Blinking Bar
            f.acceptAscii("\u001B[5 q")
            (f.terminal as TerminalRenderFrameReader).readRenderFrame { frame ->
                assertAll(
                    { assertTrue(frame.cursor.blinking) },
                    { assertEquals(TerminalRenderCursorShape.BAR, frame.cursor.shape) },
                )
            }

            // 6 -> Steady Bar
            f.acceptAscii("\u001B[6 q")
            (f.terminal as TerminalRenderFrameReader).readRenderFrame { frame ->
                assertAll(
                    { assertFalse(frame.cursor.blinking) },
                    { assertEquals(TerminalRenderCursorShape.BAR, frame.cursor.shape) },
                )
            }
        }
    }

    @Nested
    @DisplayName("alternate screen history")
    inner class AlternateScreenHistory {
        @ParameterizedTest(name = "alternate entry {0}")
        @ValueSource(ints = [47, 1047, 1049])
        fun `ED3 on alternate preserves its viewport and primary history until primary is explicitly cleared`(entryMode: Int) {
            val f = populatedPrimary()
            assertPrimaryHistory(f)
            f.acceptAscii("\u001B[?${entryMode}hA0\r\nA1\r\nA2\r\nA3\r\nAe\u0301\r\n界")
            f.acceptAscii("\u001B[2;5H\u001B[?1048h")
            assertAlternateScreen(f, "A3\nAe\u0301\n界")

            repeat(2) {
                f.acceptAscii("\u001B[3J")
                assertAlternateScreen(f, "A3\nAe\u0301\n界")
                assertAll(
                    { assertEquals(4, f.terminal.cursorCol) },
                    { assertEquals(1, f.terminal.cursorRow) },
                )
            }
            f.acceptAscii("\u001B[H\u001B[?1048l")
            assertAll(
                { assertEquals(4, f.terminal.cursorCol) },
                { assertEquals(1, f.terminal.cursorRow) },
            )

            f.acceptAscii("\u001B[?${entryMode}l")
            assertPrimaryHistory(f)
            f.acceptAscii("\u001B[3J")
            assertAll(
                { assertEquals(0, f.terminal.historySize) },
                { assertEquals("P0\nP1\nP2", f.terminal.getAllAsString()) },
                { assertEquals("P0\nP1\nP2", f.terminal.getScreenAsString()) },
            )

            f.acceptAscii("\u001B[?47h")
            assertAlternateScreen(f, "A3\nAe\u0301\n界")
        }

        @ParameterizedTest(name = "alternate entry {0}")
        @ValueSource(ints = [47, 1047, 1049])
        fun `ED2 clears only the active alternate viewport and preserves primary history`(entryMode: Int) {
            val f = populatedPrimary()
            assertPrimaryHistory(f)
            f.acceptAscii("\u001B[?${entryMode}hA0\r\nA1\r\nA2\r\nA3\r\nA4\r\nA5\u001B[2;5H")
            assertAlternateScreen(f, "A3\nA4\nA5")

            f.acceptAscii("\u001B[2J")

            assertAlternateScreen(f, "\n\n")
            assertAll(
                { assertEquals(4, f.terminal.cursorCol) },
                { assertEquals(1, f.terminal.cursorRow) },
            )
            f.acceptAscii("\u001B[?${entryMode}l")
            assertPrimaryHistory(f)
            f.acceptAscii("\u001B[?47h")
            assertAlternateScreen(f, "\n\n")
        }

        @ParameterizedTest(name = "alternate entry {0}")
        @ValueSource(ints = [47, 1047, 1049])
        fun `DECSTR on alternate preserves both buffers and history while resetting saved cursors`(entryMode: Int) {
            val f = populatedPrimary()
            f.acceptAscii("\u001B[2;2H\u001B[?1048h\u001B[?${entryMode}h")
            f.acceptAscii("A0\r\nA1\r\nA2\r\nA3\r\nA4\r\nA5")
            f.acceptAscii("\u001B[2;3r\u001B[?69h\u001B[2;9s\u001B[?6h\u001B[1;2H\u001B[?1048h")
            f.acceptAscii("\u001B[2;3H\u001B[4h")
            assertAlternateScreen(f, "A3\nA4\nA5")
            assertAll(
                { assertEquals(3, f.terminal.cursorCol) },
                { assertEquals(2, f.terminal.cursorRow) },
                { assertTrue(f.terminal.getModeSnapshot().isOriginMode) },
                { assertTrue(f.terminal.getModeSnapshot().isLeftRightMarginMode) },
                { assertTrue(f.terminal.getModeSnapshot().isInsertMode) },
            )

            repeat(2) {
                f.acceptAscii("\u001B[!p")
                assertAlternateScreen(f, "A3\nA4\nA5")
                assertAll(
                    { assertEquals(12, f.terminal.width) },
                    { assertEquals(3, f.terminal.height) },
                    { assertEquals(3, f.terminal.cursorCol) },
                    { assertEquals(2, f.terminal.cursorRow) },
                    { assertFalse(f.terminal.getModeSnapshot().isOriginMode) },
                    { assertFalse(f.terminal.getModeSnapshot().isLeftRightMarginMode) },
                    { assertFalse(f.terminal.getModeSnapshot().isInsertMode) },
                )
            }
            f.acceptAscii("\u001B[?1048l")
            assertAll(
                { assertEquals(0, f.terminal.cursorCol) },
                { assertEquals(0, f.terminal.cursorRow) },
            )
            f.acceptAscii("\u001B[?${entryMode}l\u001B[?1048l")
            assertPrimaryHistory(f)
            assertAll(
                { assertEquals(0, f.terminal.cursorCol) },
                { assertEquals(0, f.terminal.cursorRow) },
            )
            f.acceptAscii("\u001B[?47h")
            assertAlternateScreen(f, "A3\nA4\nA5")
        }

        @ParameterizedTest(name = "enter {0}, exit {1}")
        @CsvSource(
            "47, 47",
            "47, 1047",
            "47, 1049",
            "1047, 47",
            "1047, 1047",
            "1047, 1049",
            "1049, 47",
            "1049, 1047",
            "1049, 1049",
        )
        fun `every alternate entry and exit pairing preserves populated primary history`(
            entryMode: Int,
            exitMode: Int,
        ) {
            val f = populatedPrimary()
            assertPrimaryHistory(f)
            f.acceptAscii("\u001B[3;3H\u001B[?1048h\u001B[?${entryMode}h")
            assertAlternateScreen(f, "\n\n")

            f.acceptAscii("A0\r\nA1\r\nA2\r\nA3\r\nA4\r\nA5")
            assertAlternateScreen(f, "A3\nA4\nA5")
            f.acceptAscii("\u001B[?${exitMode}l")

            assertPrimaryHistory(f)
            assertAll(
                { assertEquals(2, f.terminal.cursorCol) },
                { assertEquals(2, f.terminal.cursorRow) },
            )
        }

        @ParameterizedTest(name = "enter {0}, repeat {1}")
        @CsvSource(
            "47, 47",
            "47, 1047",
            "47, 1049",
            "1047, 47",
            "1047, 1047",
            "1047, 1049",
            "1049, 47",
            "1049, 1047",
            "1049, 1049",
        )
        fun `repeated alternate mode commands preserve content and do not restore twice`(
            entryMode: Int,
            repeatedMode: Int,
        ) {
            val f = populatedPrimary()
            assertPrimaryHistory(f)
            f.acceptAscii("\u001B[3;3H\u001B[?${entryMode}hALT")
            repeat(2) {
                f.acceptAscii("\u001B[?${repeatedMode}h")
                assertAlternateScreen(f, "ALT\n\n")
                assertAll(
                    { assertEquals(3, f.terminal.cursorCol) },
                    { assertEquals(0, f.terminal.cursorRow) },
                )
            }

            f.acceptAscii("\u001B[?${entryMode}l")
            assertPrimaryHistory(f)
            assertAll(
                { assertEquals(2, f.terminal.cursorCol) },
                { assertEquals(2, f.terminal.cursorRow) },
            )

            f.acceptAscii("\u001B[1;5H")
            repeat(2) {
                f.acceptAscii("\u001B[?${repeatedMode}l")
                assertPrimaryHistory(f)
                assertAll(
                    { assertEquals(4, f.terminal.cursorCol) },
                    { assertEquals(0, f.terminal.cursorRow) },
                )
            }
        }

        @ParameterizedTest(name = "mode {0}")
        @ValueSource(ints = [47, 1047, 1049])
        fun `alternate reentry preserves or clears only alternate text across repeated sessions`(mode: Int) {
            val f = populatedPrimary()
            assertPrimaryHistory(f)

            repeat(3) { cycle ->
                f.acceptAscii("\u001B[?${mode}h")
                val previous = cycle - 1
                val expected = if (mode == 47 && cycle > 0) "$previous-3\n$previous-4\n$previous-5" else "\n\n"
                assertAlternateScreen(f, expected)

                f.acceptAscii("\u001B[H$cycle-0\r\n$cycle-1\r\n$cycle-2\r\n$cycle-3\r\n$cycle-4\r\n$cycle-5")
                assertAlternateScreen(f, "$cycle-3\n$cycle-4\n$cycle-5")
                f.acceptAscii("\u001B[?${mode}l")
                assertPrimaryHistory(f)
            }
        }

        @ParameterizedTest(name = "alternate entry {0}")
        @ValueSource(ints = [47, 1047, 1049])
        fun `1048 uses separate latest saved cursor slots without changing retained history`(entryMode: Int) {
            val f = populatedPrimary()
            f.acceptAscii("\u001B[2;2H\u001B[?1048h\u001B[3;3H\u001B[?1048h\u001B[H\u001B[?1048l")
            assertPrimaryHistory(f)
            assertAll(
                { assertEquals(2, f.terminal.cursorCol) },
                { assertEquals(2, f.terminal.cursorRow) },
            )

            f.acceptAscii("\u001B[?${entryMode}hA0\r\nA1\r\nA2\r\nA3\r\nA4\r\nA5")
            f.acceptAscii("\u001B[2;2H\u001B[?1048h\u001B[3;1H\u001B[?1048h\u001B[H\u001B[?1048l")
            assertAlternateScreen(f, "A3\nA4\nA5")
            assertAll(
                { assertEquals(0, f.terminal.cursorCol) },
                { assertEquals(2, f.terminal.cursorRow) },
            )

            f.acceptAscii("\u001B[?${entryMode}l\u001B[H\u001B[?1048l")
            assertPrimaryHistory(f)
            assertAll(
                { assertEquals(2, f.terminal.cursorCol) },
                { assertEquals(2, f.terminal.cursorRow) },
            )

            f.acceptAscii("\u001B[?47h\u001B[H\u001B[?1048l")
            assertAlternateScreen(f, "A3\nA4\nA5")
            assertAll(
                { assertEquals(0, f.terminal.cursorCol) },
                { assertEquals(2, f.terminal.cursorRow) },
            )
            f.acceptAscii("\u001B[?47l")
            assertPrimaryHistory(f)
        }

        @ParameterizedTest(name = "exit list {0}")
        @CsvSource("1048;47;1049, 2", "47;1048;1049, 1")
        fun `combined private mode lists apply cursor restore to the screen active at that position`(
            exitModes: String,
            expectedCoordinate: Int,
        ) {
            val f = populatedPrimary()
            f.acceptAscii("\u001B[2;2H\u001B[?1048h\u001B[3;3H\u001B[?47;1048;1049h")
            f.acceptAscii("A0\r\nA1\r\nA2\r\nA3\r\nA4\r\nA5")
            assertAlternateScreen(f, "A3\nA4\nA5")

            f.acceptAscii("\u001B[?${exitModes}l")

            assertPrimaryHistory(f)
            assertAll(
                { assertEquals(expectedCoordinate, f.terminal.cursorCol) },
                { assertEquals(expectedCoordinate, f.terminal.cursorRow) },
            )
        }

        @ParameterizedTest(name = "alternate mode {0}, width {1}, DECCOLM {2}, expected width {3}")
        @CsvSource(
            "47, 80, h, 132",
            "47, 132, l, 80",
            "47, 80, l, 80",
            "47, 132, h, 132",
            "1047, 80, h, 132",
            "1047, 132, l, 80",
            "1047, 80, l, 80",
            "1047, 132, h, 132",
            "1049, 80, h, 132",
            "1049, 132, l, 80",
            "1049, 80, l, 80",
            "1049, 132, h, 132",
        )
        fun `DECCOLM on alternate clears its display and preserves primary history even at the current width`(
            entryMode: Int,
            initialWidth: Int,
            commandSuffix: String,
            expectedWidth: Int,
        ) {
            val f =
                Fixture(
                    terminal = TerminalBuffers.create(width = initialWidth, height = 3, maxHistory = 8),
                )
            f.acceptAscii("H0\r\nH1\r\nH2\r\nP0\r\nP1\r\nP2")
            assertPrimaryHistory(f)
            f.acceptAscii("\u001B[?${entryMode}hA0\r\nA1\r\nA2\r\nA3\r\nA4\r\nA5")
            assertAlternateScreen(f, "A3\nA4\nA5")

            f.acceptAscii("\u001B[?3$commandSuffix")

            assertAlternateScreen(f, "\n\n")
            assertAll(
                { assertEquals(expectedWidth, f.terminal.width) },
                { assertEquals(3, f.terminal.height) },
                { assertEquals(0, f.terminal.cursorCol) },
                { assertEquals(0, f.terminal.cursorRow) },
            )
            f.acceptAscii("\u001B[?${entryMode}l")
            assertPrimaryHistory(f)
            assertAll(
                { assertEquals(expectedWidth, f.terminal.width) },
                { assertEquals(3, f.terminal.height) },
            )
        }

        @ParameterizedTest(name = "primary width {0}, DECCOLM {1}, expected width {2}")
        @CsvSource("80, h, 132", "132, l, 80", "80, l, 80", "132, h, 132")
        fun `DECCOLM on primary clears its display and history even at the current width`(
            initialWidth: Int,
            commandSuffix: String,
            expectedWidth: Int,
        ) {
            val f =
                Fixture(
                    terminal = TerminalBuffers.create(width = initialWidth, height = 3, maxHistory = 8),
                )
            f.acceptAscii("H0\r\nH1\r\nH2\r\nP0\r\nP1\r\nP2")
            assertPrimaryHistory(f)
            f.acceptAscii("\u001B[?47hA0\r\nA1\r\nA2\r\nA3\r\nA4\r\nA5")
            assertAlternateScreen(f, "A3\nA4\nA5")
            f.acceptAscii("\u001B[?47l")
            assertPrimaryHistory(f)

            f.acceptAscii("\u001B[?3$commandSuffix")

            assertAll(
                { assertEquals(expectedWidth, f.terminal.width) },
                { assertEquals(3, f.terminal.height) },
                { assertEquals(0, f.terminal.historySize) },
                { assertEquals("\n\n", f.terminal.getAllAsString()) },
                { assertEquals("\n\n", f.terminal.getScreenAsString()) },
                { assertEquals(0, f.terminal.cursorCol) },
                { assertEquals(0, f.terminal.cursorRow) },
            )
            (f.terminal as TerminalRenderFrameReader).readRenderFrame { frame ->
                assertEquals(TerminalRenderBufferKind.PRIMARY, frame.activeBuffer)
            }
        }

        private fun populatedPrimary(): Fixture {
            val f = Fixture(terminal = TerminalBuffers.create(width = 12, height = 3, maxHistory = 8))
            f.acceptAscii("H0\r\nH1\r\nH2\r\nP0\r\nP1\r\nP2")
            return f
        }

        private fun assertPrimaryHistory(f: Fixture) {
            assertAll(
                { assertEquals(3, f.terminal.historySize) },
                { assertEquals("H0\nH1\nH2\nP0\nP1\nP2", f.terminal.getAllAsString()) },
                { assertEquals("P0\nP1\nP2", f.terminal.getScreenAsString()) },
            )
            (f.terminal as TerminalRenderFrameReader).readRenderFrame { frame ->
                assertEquals(TerminalRenderBufferKind.PRIMARY, frame.activeBuffer)
            }
        }

        private fun assertAlternateScreen(
            f: Fixture,
            expectedText: String,
        ) {
            assertAll(
                { assertEquals(0, f.terminal.historySize) },
                { assertEquals(expectedText, f.terminal.getAllAsString()) },
            )
            (f.terminal as TerminalRenderFrameReader).readRenderFrame { frame ->
                assertEquals(TerminalRenderBufferKind.ALTERNATE, frame.activeBuffer)
            }
        }
    }

    @Nested
    @DisplayName("SGR and OSC policy")
    inner class SgrAndOscPolicy {
        @Test
        fun `SGR indexed color and styles update core pen attributes`() {
            val f = Fixture()

            f.acceptAscii("\u001B[1;2;3;4:3;5;7;8;9;53;38;5;196;48;5;17mX")
            f.end()

            val attr = f.terminal.getAttrAt(0, 0)

            assertAll(
                { assertEquals(CellColor.indexed(196), attr?.foreground) },
                { assertEquals(CellColor.indexed(17), attr?.background) },
                { assertEquals(true, attr?.bold) },
                { assertEquals(true, attr?.faint) },
                { assertEquals(true, attr?.italic) },
                { assertEquals(UnderlineStyle.CURLY, attr?.underlineStyle) },
                { assertEquals(true, attr?.blink) },
                { assertEquals(true, attr?.inverse) },
                { assertEquals(true, attr?.conceal) },
                { assertEquals(true, attr?.strikethrough) },
                { assertEquals(true, attr?.overline) },
            )
        }

        @Test
        fun `SGR underline color updates core extended pen attributes`() {
            val f = Fixture()

            f.acceptAscii("\u001B[58;2;1;2;3;4:5mX")
            f.acceptAscii("\u001B[59;24mY")
            f.end()

            val first = f.terminal.getAttrAt(0, 0)
            val second = f.terminal.getAttrAt(1, 0)

            assertAll(
                { assertEquals(CellColor.rgb(1, 2, 3), first?.underlineColor) },
                { assertEquals(UnderlineStyle.DASHED, first?.underlineStyle) },
                { assertEquals(CellColor.DEFAULT, second?.underlineColor) },
                { assertEquals(UnderlineStyle.NONE, second?.underlineStyle) },
            )
        }

        @Test
        fun `SGR reset restores default core pen attributes`() {
            val f = Fixture()

            f.acceptAscii("\u001B[1;31mX")
            f.acceptAscii("\u001B[0mY")
            f.end()

            val first = f.terminal.getAttrAt(0, 0)
            val second = f.terminal.getAttrAt(1, 0)

            assertAll(
                { assertEquals(true, first?.bold) },
                { assertEquals(CellColor.indexed(1), first?.foreground) },
                { assertEquals(false, second?.bold) },
                { assertEquals(CellColor.DEFAULT, second?.foreground) },
                { assertEquals(CellColor.DEFAULT, second?.background) },
            )
        }

        @Test
        fun `RGB SGR updates core pen colors`() {
            val f = Fixture()

            f.acceptAscii("\u001B[38;2;10;20;30;48;2;40;50;60mX")
            f.end()

            val attr = f.terminal.getAttrAt(0, 0)

            assertAll(
                { assertEquals(CellColor.rgb(10, 20, 30), attr?.foreground) },
                { assertEquals(CellColor.rgb(40, 50, 60), attr?.background) },
            )
        }

        @Test
        fun `SGR default colors and inverse reset preserve other pen attributes`() {
            val f = Fixture()

            f.acceptAscii("\u001B[1;7;38;5;196;48;2;40;50;60mX")
            f.acceptAscii("\u001B[27;39;49mY")
            f.end()

            val first = f.terminal.getAttrAt(0, 0)
            val second = f.terminal.getAttrAt(1, 0)

            assertAll(
                { assertEquals(CellColor.indexed(196), first?.foreground) },
                { assertEquals(CellColor.rgb(40, 50, 60), first?.background) },
                { assertEquals(true, first?.bold) },
                { assertEquals(true, first?.inverse) },
                { assertEquals(CellColor.DEFAULT, second?.foreground) },
                { assertEquals(CellColor.DEFAULT, second?.background) },
                { assertEquals(true, second?.bold) },
                { assertEquals(false, second?.inverse) },
            )
        }

        @Test
        fun `DECSCA and DECSEL preserve protected cells through parser and adapter`() {
            val f = Fixture(terminal = TerminalBuffers.create(width = 6, height = 2))

            f.acceptAscii("\u001B[1\"qA")
            f.acceptAscii("\u001B[2\"qB")
            f.acceptAscii("\u001B[?2K")
            f.end()

            assertAll(
                { assertEquals("A", f.terminal.getLineAsString(0)) },
                { assertTrue(f.terminal.getAttrAt(0, 0)?.selectiveEraseProtected == true) },
            )
        }

        @Test
        fun `DECSCA and DECSED preserve protected cells through parser and adapter`() {
            val f = Fixture(terminal = TerminalBuffers.create(width = 6, height = 2))

            f.acceptAscii("\u001B[1\"qA")
            f.acceptAscii("\u001B[2\"qB")
            f.acceptAscii("\u001B[2;1HC")
            f.acceptAscii("\u001B[?2J")
            f.end()

            assertAll(
                { assertEquals("A", f.terminal.getLineAsString(0)) },
                { assertEquals("", f.terminal.getLineAsString(1)) },
                { assertTrue(f.terminal.getAttrAt(0, 0)?.selectiveEraseProtected == true) },
            )
        }

        @Test
        fun `DECSEL preserves protected wide cluster and clears adjacent unprotected cell`() {
            val f = Fixture(terminal = TerminalBuffers.create(width = 6, height = 2))

            f.acceptAscii("\u001B[1\"q\uD83D\uDE00")
            f.acceptAscii("\u001B[2\"qB")
            f.acceptAscii("\u001B[1;1H\u001B[?2K")
            f.end()

            assertAll(
                { assertEquals(0x1F600, f.terminal.getCodepointAt(0, 0)) },
                { assertEquals(-1, f.terminal.getCodepointAt(1, 0)) },
                { assertEquals(0, f.terminal.getCodepointAt(2, 0)) },
                { assertTrue(f.terminal.getAttrAt(0, 0)?.selectiveEraseProtected == true) },
            )
        }

        @Test
        fun `DEC rectangular fill erase and selective erase flow from bytes into core`() {
            val f = Fixture(terminal = TerminalBuffers.create(width = 6, height = 3))

            f.acceptAscii("\u001B[35;3;2;3;3\$x")
            f.acceptAscii("\u001B[1\"q\u001B[1;2H🙂\u001B[0\"qB")
            f.acceptAscii("\u001B[1;3;1;4\${")
            f.acceptAscii("\u001B[2;2;2;3\$z")
            f.end()

            assertAll(
                { assertEquals('#'.code, f.terminal.getCodepointAt(1, 2)) },
                { assertEquals(0x1F642, f.terminal.getCodepointAt(1, 0)) },
                { assertEquals(-1, f.terminal.getCodepointAt(2, 0)) },
                { assertTrue(f.terminal.getAttrAt(1, 0)?.selectiveEraseProtected == true) },
                { assertEquals(0, f.terminal.getCodepointAt(3, 1)) },
            )
        }

        @Test
        fun `DECCRA byte stream performs overlap safe active page copy`() {
            val f = Fixture(terminal = TerminalBuffers.create(width = 6, height = 2))

            f.acceptAscii("ABCDEF")
            f.acceptAscii("\u001B[1;1;1;4;1;1;2;1\$v")
            f.end()

            assertEquals("AABCDF", f.terminal.getLineAsString(0))
        }

        @Test
        fun `DECRQCRA byte stream returns a bounded active page checksum`() {
            val f = Fixture(terminal = TerminalBuffers.create(width = 3, height = 1))

            f.acceptAscii("A\u001B[17;1;1;1;1;1*y")
            f.end()

            assertEquals("\u001BP17!~FFBF\u001B\\", f.drainResponses())
        }

        @Test
        fun `DECSACE DECCARA and DECRARA update attributes through byte stream`() {
            val f = Fixture(terminal = TerminalBuffers.create(width = 4, height = 2))

            f.acceptAscii("A")
            f.acceptAscii("\u001B[2*x\u001B[1;1;1;2;1;4\$r")
            f.acceptAscii("\u001B[1;1;1;2;1;4\$t")
            f.end()

            assertAll(
                { assertEquals('A'.code, f.terminal.getCodepointAt(0, 0)) },
                { assertEquals(' '.code, f.terminal.getCodepointAt(1, 0)) },
                { assertEquals(false, f.terminal.getAttrAt(0, 0)?.bold) },
                {
                    assertEquals(
                        0,
                        f.terminal
                            .getAttrAt(0, 0)
                            ?.underlineStyle
                            ?.sgrCode,
                    )
                },
                { assertEquals(false, f.terminal.getAttrAt(1, 0)?.bold) },
                {
                    assertEquals(
                        0,
                        f.terminal
                            .getAttrAt(1, 0)
                            ?.underlineStyle
                            ?.sgrCode,
                    )
                },
            )
        }

        @Test
        fun `DECIC and DECDC bytes shift every row in the active scroll region`() {
            val f = Fixture(terminal = TerminalBuffers.create(width = 6, height = 3))

            f.acceptAscii("\u001B[1;1HABCDEF\u001B[2;1HABCDEF\u001B[3;1HABCDEF")
            f.acceptAscii("\u001B[2;3r\u001B[2;2H\u001B[2'}")
            f.acceptAscii("\u001B[1'~")
            f.end()

            assertAll(
                { assertEquals("ABCDEF", f.terminal.getLineAsString(0)) },
                { assertEquals("A BCD", f.terminal.getLineAsString(1)) },
                { assertEquals("A BCD", f.terminal.getLineAsString(2)) },
                { assertEquals(1, f.terminal.cursorCol) },
                { assertEquals(1, f.terminal.cursorRow) },
            )
        }

        @Test
        fun `OSC titles and hyperlinks are retained as adapter metadata`() {
            val f = Fixture()

            f.acceptAscii("\u001B]0;both\u0007")
            f.acceptAscii("\u001B]8;id=abc;https://example.com\u001B\\")

            assertAll(
                { assertEquals("both", f.sink.iconTitle) },
                { assertEquals("both", f.sink.windowTitle) },
                { assertEquals("https://example.com", f.sink.activeHyperlinkUri) },
                { assertEquals("abc", f.sink.activeHyperlinkId) },
            )

            f.acceptAscii("L")
            f.acceptAscii("\u001B]8;;\u001B\\")
            f.acceptAscii("N")
            f.end()

            assertAll(
                { assertNull(f.sink.activeHyperlinkUri) },
                { assertNull(f.sink.activeHyperlinkId) },
                { assertEquals(1, f.terminal.getAttrAt(0, 0)?.hyperlinkId) },
                { assertEquals("https://example.com", f.sink.hyperlinkUri(1)) },
                { assertEquals(0, f.terminal.getAttrAt(1, 0)?.hyperlinkId) },
                { assertNull(f.sink.hyperlinkUri(0)) },
            )
        }

        @Test
        fun `title policy can deny OSC title updates and title stack changes`() {
            val f =
                Fixture(
                    hostPolicy =
                        HostPolicy(
                            titlePolicy = TerminalTitlePolicy(permission = TerminalTitlePermission.DENY),
                        ),
                )

            f.acceptAscii("\u001B]0;denied\u0007")
            f.acceptAscii("\u001B[22t")
            f.acceptAscii("\u001B]2;also-denied\u0007")
            f.acceptAscii("\u001B[23t")

            assertAll(
                { assertEquals("", f.sink.iconTitle) },
                { assertEquals("", f.sink.windowTitle) },
                { assertTrue(f.events.iconTitles.isEmpty()) },
                { assertTrue(f.events.windowTitles.isEmpty()) },
            )
        }

        @Test
        fun `overlong OSC titles are clamped by default host policy`() {
            val f =
                Fixture(
                    hostPolicy =
                        HostPolicy(
                            titlePolicy = TerminalTitlePolicy(maxLength = 5),
                        ),
                )

            f.acceptAscii("\u001B]2;short\u0007")
            f.acceptAscii("\u001B]2;too-long\u0007")

            assertAll(
                { assertEquals("too-l", f.sink.windowTitle) },
                { assertEquals(listOf("short", "too-l"), f.events.windowTitles) },
            )
        }

        @Test
        fun `overlong OSC titles can be rejected by profile policy`() {
            val f =
                Fixture(
                    hostPolicy =
                        HostPolicy(
                            titlePolicy =
                                TerminalTitlePolicy(
                                    maxLength = 5,
                                    overflowPolicy = TerminalTitleOverflowPolicy.REJECT,
                                ),
                        ),
                )

            f.acceptAscii("\u001B]2;short\u0007")
            f.acceptAscii("\u001B]2;too-long\u0007")

            assertAll(
                { assertEquals("short", f.sink.windowTitle) },
                { assertEquals(listOf("short"), f.events.windowTitles) },
            )
        }

        @Test
        fun `title permission applies across reported host changes`() {
            for (permission in TerminalTitlePermission.entries) {
                val f = Fixture(hostPolicy = HostPolicy(titlePolicy = TerminalTitlePolicy(permission = permission)))
                val hosts = listOf("localhost", "server-a", "server-b", "localhost")
                for ((index, host) in hosts.withIndex()) {
                    f.acceptAscii("\u001B]7;file://$host/home/user\u0007")
                    f.acceptAscii("\u001B]0;title-$index\u0007")
                }
                val titles = if (permission == TerminalTitlePermission.ALLOW) hosts.indices.map { "title-$it" } else emptyList()
                assertEquals(titles, f.events.windowTitles)
                assertEquals(titles, f.events.iconTitles)
                assertEquals(titles.lastOrNull().orEmpty(), f.sink.windowTitle)
                assertEquals(titles.lastOrNull().orEmpty(), f.sink.iconTitle)
            }
        }

        @Test
        fun `hyperlink policy can deny OSC hyperlink metadata`() {
            val f =
                Fixture(
                    terminal = TerminalBuffers.create(width = TerminalBuffers.MIN_WIDTH, height = 1),
                    hostPolicy = HostPolicy(hyperlinkPolicy = HostControlPolicy.DENY),
                )

            f.sink.startHyperlink(uri = "https://example.com", id = "denied")
            f.sink.writeCodepoint('A'.code)

            assertAll(
                { assertNull(f.sink.activeHyperlinkUri) },
                { assertNull(f.sink.activeHyperlinkId) },
                { assertEquals(0, f.terminal.getAttrAt(0, 0)?.hyperlinkId) },
                { assertNull(f.sink.hyperlinkUri(1)) },
            )
        }

        @Test
        fun `OSC hyperlink without explicit id receives a fresh numeric id for each open`() {
            val f = Fixture(terminal = TerminalBuffers.create(width = 2, height = 1))

            f.sink.startHyperlink(uri = "https://example.com/a", id = null)
            f.sink.writeCodepoint('A'.code)
            f.sink.startHyperlink(uri = "https://example.com/a", id = null)
            f.sink.writeCodepoint('B'.code)

            assertAll(
                { assertEquals(1, f.terminal.getAttrAt(0, 0)?.hyperlinkId) },
                { assertEquals(2, f.terminal.getAttrAt(1, 0)?.hyperlinkId) },
                { assertEquals("https://example.com/a", f.sink.hyperlinkUri(1)) },
                { assertEquals("https://example.com/a", f.sink.hyperlinkUri(2)) },
            )
        }

        @Test
        fun `OSC hyperlink reuses numeric id for same uri and id`() {
            val f = Fixture(terminal = TerminalBuffers.create(width = 2, height = 1))

            f.sink.startHyperlink(uri = "https://example.com/a", id = "same")
            f.sink.writeCodepoint('A'.code)
            f.sink.startHyperlink(uri = "https://example.com/a", id = "same")
            f.sink.writeCodepoint('B'.code)

            assertAll(
                { assertEquals(1, f.terminal.getAttrAt(0, 0)?.hyperlinkId) },
                { assertEquals(1, f.terminal.getAttrAt(1, 0)?.hyperlinkId) },
            )
        }

        @Test
        fun `OSC hyperlink id participates in numeric id key`() {
            val f = Fixture(terminal = TerminalBuffers.create(width = 2, height = 1))

            f.sink.startHyperlink(uri = "https://example.com/a", id = "first")
            f.sink.writeCodepoint('A'.code)
            f.sink.startHyperlink(uri = "https://example.com/a", id = "second")
            f.sink.writeCodepoint('B'.code)

            assertAll(
                { assertEquals(1, f.terminal.getAttrAt(0, 0)?.hyperlinkId) },
                { assertEquals(2, f.terminal.getAttrAt(1, 0)?.hyperlinkId) },
            )
        }

        @Test
        fun `OSC hyperlink uri participates in numeric id key`() {
            val f = Fixture(terminal = TerminalBuffers.create(width = 2, height = 1))

            f.sink.startHyperlink(uri = "https://example.com/a", id = "same")
            f.sink.writeCodepoint('A'.code)
            f.sink.startHyperlink(uri = "https://example.com/b", id = "same")
            f.sink.writeCodepoint('B'.code)

            assertAll(
                { assertEquals(1, f.terminal.getAttrAt(0, 0)?.hyperlinkId) },
                { assertEquals(2, f.terminal.getAttrAt(1, 0)?.hyperlinkId) },
            )
        }

        @Test
        fun `overlong OSC hyperlink uri is ignored`() {
            val f =
                Fixture(
                    terminal = TerminalBuffers.create(width = 2, height = 1),
                    hostPolicy = HostPolicy(maxHyperlinkUriLength = 8),
                )

            f.sink.startHyperlink(uri = "https://too-long.example", id = null)
            f.sink.writeCodepoint('A'.code)

            assertAll(
                { assertNull(f.sink.activeHyperlinkUri) },
                { assertNull(f.sink.activeHyperlinkId) },
                { assertEquals(0, f.terminal.getAttrAt(0, 0)?.hyperlinkId) },
            )

            f.sink.startHyperlink(uri = "short", id = null)
            f.sink.writeCodepoint('B'.code)

            assertAll(
                { assertEquals("short", f.sink.activeHyperlinkUri) },
                { assertNull(f.sink.activeHyperlinkId) },
                { assertEquals(1, f.terminal.getAttrAt(1, 0)?.hyperlinkId) },
            )
        }

        @Test
        fun `overlong OSC hyperlink id is ignored`() {
            val f =
                Fixture(
                    terminal = TerminalBuffers.create(width = 2, height = 1),
                    hostPolicy = HostPolicy(maxHyperlinkIdLength = 3),
                )

            f.sink.startHyperlink(uri = "https://example.com", id = "toolong")
            f.sink.writeCodepoint('A'.code)

            assertAll(
                { assertNull(f.sink.activeHyperlinkUri) },
                { assertNull(f.sink.activeHyperlinkId) },
                { assertEquals(0, f.terminal.getAttrAt(0, 0)?.hyperlinkId) },
            )

            f.sink.startHyperlink(uri = "https://example.com", id = "ok")
            f.sink.writeCodepoint('B'.code)

            assertAll(
                { assertEquals("https://example.com", f.sink.activeHyperlinkUri) },
                { assertEquals("ok", f.sink.activeHyperlinkId) },
                { assertEquals(1, f.terminal.getAttrAt(1, 0)?.hyperlinkId) },
            )
        }

        @Test
        fun `OSC hyperlink registry evicts least recently used entry when bounded`() {
            val f =
                Fixture(
                    terminal = TerminalBuffers.create(width = 5, height = 1),
                    hostPolicy = HostPolicy(maxHyperlinkEntries = 2),
                )

            f.sink.startHyperlink(uri = "https://example.com/a", id = null)
            f.sink.writeCodepoint('A'.code)
            f.sink.startHyperlink(uri = "https://example.com/b", id = null)
            f.sink.writeCodepoint('B'.code)
            f.sink.startHyperlink(uri = "https://example.com/a", id = null)
            f.sink.writeCodepoint('C'.code)
            f.sink.startHyperlink(uri = "https://example.com/c", id = null)
            f.sink.writeCodepoint('D'.code)
            f.sink.startHyperlink(uri = "https://example.com/b", id = null)
            f.sink.writeCodepoint('E'.code)

            assertAll(
                { assertEquals(1, f.terminal.getAttrAt(0, 0)?.hyperlinkId) },
                { assertEquals(2, f.terminal.getAttrAt(1, 0)?.hyperlinkId) },
                { assertEquals(3, f.terminal.getAttrAt(2, 0)?.hyperlinkId) },
                { assertEquals(4, f.terminal.getAttrAt(3, 0)?.hyperlinkId) },
                { assertEquals(5, f.terminal.getAttrAt(4, 0)?.hyperlinkId) },
                { assertNull(f.sink.hyperlinkUri(1)) },
                { assertNull(f.sink.hyperlinkUri(2)) },
                { assertNull(f.sink.hyperlinkUri(3)) },
                { assertEquals("https://example.com/c", f.sink.hyperlinkUri(4)) },
                { assertEquals("https://example.com/b", f.sink.hyperlinkUri(5)) },
            )
        }

        @Test
        fun `OSC hyperlink spam does not disable new links after registry reaches max`() {
            val f =
                Fixture(
                    terminal = TerminalBuffers.create(width = 4, height = 1),
                    hostPolicy = HostPolicy(maxHyperlinkEntries = 2),
                )

            repeat(16) { index ->
                f.sink.startHyperlink(uri = "https://example.com/$index", id = null)
            }

            f.sink.writeCodepoint('A'.code)
            f.sink.startHyperlink(uri = "https://example.com/16", id = null)
            f.sink.writeCodepoint('B'.code)
            f.sink.startHyperlink(uri = "https://example.com/15", id = null)
            f.sink.writeCodepoint('C'.code)
            f.sink.endHyperlink()
            f.sink.writeCodepoint('D'.code)

            assertAll(
                { assertEquals(16, f.terminal.getAttrAt(0, 0)?.hyperlinkId) },
                { assertEquals(17, f.terminal.getAttrAt(1, 0)?.hyperlinkId) },
                { assertEquals(18, f.terminal.getAttrAt(2, 0)?.hyperlinkId) },
                { assertEquals(0, f.terminal.getAttrAt(3, 0)?.hyperlinkId) },
            )
        }

        @Test
        fun `new OSC hyperlink admission reconciles a lowered retention limit`() {
            val terminal = TerminalBuffers.create(width = 5, height = 1)
            val registryEvents = mutableListOf<String>()
            val hostEvents =
                object : HostEventSink by HostEventSink.NONE {
                    override fun hyperlinkRegistered(
                        hyperlinkId: Int,
                        uri: String,
                        id: String?,
                    ) {
                        registryEvents += "registered:$hyperlinkId:$uri"
                    }

                    override fun hyperlinkRemoved(hyperlinkId: Int) {
                        registryEvents += "removed:$hyperlinkId"
                    }
                }
            val sink = HostCommandAdapter(terminal, hostEvents, HostPolicy(maxHyperlinkEntries = 4))
            val parser = TerminalParsers.create(sink)
            repeat(4) { index ->
                parser.accept("\u001B]8;id=$index;https://example.com/$index\u0007X".encodeToByteArray())
            }
            val oldIds = IntArray(4) { column -> requireNotNull(terminal.getAttrAt(column, 0)).hyperlinkId }
            oldIds.forEachIndexed { index, id -> assertEquals("https://example.com/$index", sink.hyperlinkUri(id)) }
            registryEvents.clear()

            sink.setHostPolicy(HostPolicy(maxHyperlinkEntries = 1))
            parser.accept("\u001B]8;id=new;https://example.com/new\u0007N".encodeToByteArray())
            val newId = requireNotNull(terminal.getAttrAt(4, 0)).hyperlinkId

            assertAll(
                { oldIds.forEach { id -> assertNull(sink.hyperlinkUri(id), "Retained old hyperlink $id exceeds the lowered limit") } },
                { assertEquals("https://example.com/new", sink.hyperlinkUri(newId)) },
                {
                    assertEquals(
                        oldIds.map { "removed:$it" } + "registered:$newId:https://example.com/new",
                        registryEvents,
                    )
                },
            )
        }

        @ParameterizedTest(name = "reset from alternate screen = {0}")
        @ValueSource(booleans = [false, true])
        fun `RIS never rebinds hyperlinks retained by mode 47`(resetFromAlternate: Boolean) {
            val f = Fixture()
            f.acceptAscii("\u001B[?47h\u001B]8;id=old;https://example.com/old\u0007ALT\u001B]8;;\u0007")
            val retainedId = requireNotNull(f.terminal.getAttrAt(0, 0)).hyperlinkId
            assertEquals("https://example.com/old", f.sink.hyperlinkUri(retainedId))

            if (!resetFromAlternate) f.acceptAscii("\u001B[?47l")
            f.acceptAscii("\u001Bc")
            assertNull(f.sink.hyperlinkUri(retainedId))

            f.acceptAscii("\u001B]8;id=new;https://example.com/new\u0007NEW\u001B]8;;\u0007")
            val newId = requireNotNull(f.terminal.getAttrAt(0, 0)).hyperlinkId
            f.acceptAscii("\u001B[?47h")

            assertAll(
                { assertEquals("ALT", f.terminal.getLineAsString(0)) },
                { assertEquals(retainedId, f.terminal.getAttrAt(0, 0)?.hyperlinkId) },
                { assertTrue(newId > 0) },
                { assertNotEquals(retainedId, newId) },
                { assertNull(f.sink.hyperlinkUri(retainedId)) },
                { assertEquals("https://example.com/new", f.sink.hyperlinkUri(newId)) },
            )
        }

        @Test
        fun `captured hyperlink ids stay invalid across repeated RIS and new links`() {
            val f = Fixture()
            val capturedIds = mutableListOf<Int>()

            repeat(3) { cycle ->
                f.acceptAscii("\u001B[H\u001B]8;id=stable;https://example.com/$cycle\u0007X")
                val currentId = requireNotNull(f.terminal.getAttrAt(0, 0)).hyperlinkId
                assertTrue(currentId > 0)
                assertFalse(currentId in capturedIds)
                assertEquals("https://example.com/$cycle", f.sink.hyperlinkUri(currentId))
                capturedIds.forEach { assertNull(f.sink.hyperlinkUri(it)) }
                capturedIds += currentId

                f.acceptAscii("\u001BcN")
                assertAll(
                    { assertNull(f.sink.activeHyperlinkUri) },
                    { assertNull(f.sink.activeHyperlinkId) },
                    { assertEquals(0, f.terminal.getAttrAt(0, 0)?.hyperlinkId) },
                )
                capturedIds.forEach { assertNull(f.sink.hyperlinkUri(it)) }
            }
        }

        @Test
        fun `reopening an evicted explicit hyperlink never rebinds its old numeric id`() {
            val f = Fixture(hostPolicy = HostPolicy(maxHyperlinkEntries = 1))

            f.acceptAscii("\u001B]8;id=same;https://example.com/a\u0007A")
            val originalId = requireNotNull(f.terminal.getAttrAt(0, 0)).hyperlinkId
            f.acceptAscii("\u001B]8;id=other;https://example.com/b\u0007B")
            val otherId = requireNotNull(f.terminal.getAttrAt(1, 0)).hyperlinkId
            assertNull(f.sink.hyperlinkUri(originalId))
            f.acceptAscii("\u001B]8;id=same;https://example.com/a\u0007C")
            val reopenedId = requireNotNull(f.terminal.getAttrAt(2, 0)).hyperlinkId

            assertAll(
                { assertEquals("ABC", f.terminal.getLineAsString(0)) },
                { assertEquals(originalId, f.terminal.getAttrAt(0, 0)?.hyperlinkId) },
                { assertTrue(reopenedId > 0) },
                { assertNotEquals(originalId, reopenedId) },
                { assertNotEquals(otherId, reopenedId) },
                { assertNull(f.sink.hyperlinkUri(originalId)) },
                { assertNull(f.sink.hyperlinkUri(otherId)) },
                { assertEquals("https://example.com/a", f.sink.hyperlinkUri(reopenedId)) },
            )
        }

        @Test
        fun `exhausted hyperlink ids do not wrap or evict mappings and clear the active link`() {
            val f = Fixture(hostPolicy = HostPolicy(maxHyperlinkEntries = 2))
            f.acceptAscii("\u001B]8;id=first;https://example.com/first\u0007A")
            assertEquals(1, f.terminal.getAttrAt(0, 0)?.hyperlinkId)
            f.advanceToLastHyperlinkId()

            f.acceptAscii("\u001B]8;id=last;https://example.com/last\u0007B")
            assertEquals(Int.MAX_VALUE, f.terminal.getAttrAt(1, 0)?.hyperlinkId)
            f.acceptAscii("\u001B]8;id=overflow;https://example.com/overflow\u0007C")

            assertAll(
                { assertEquals(0, f.terminal.getAttrAt(2, 0)?.hyperlinkId) },
                { assertNull(f.sink.activeHyperlinkUri) },
                { assertNull(f.sink.activeHyperlinkId) },
                { assertEquals("https://example.com/first", f.sink.hyperlinkUri(1)) },
                { assertEquals("https://example.com/last", f.sink.hyperlinkUri(Int.MAX_VALUE)) },
                { assertNull(f.sink.hyperlinkUri(0)) },
            )

            f.acceptAscii("\u001B]8;;https://example.com/anonymous\u0007D")
            assertAll(
                { assertEquals("ABCD", f.terminal.getLineAsString(0)) },
                { assertEquals(0, f.terminal.getAttrAt(3, 0)?.hyperlinkId) },
                { assertNull(f.sink.activeHyperlinkUri) },
                { assertNull(f.sink.activeHyperlinkId) },
                { assertEquals("https://example.com/first", f.sink.hyperlinkUri(1)) },
                { assertEquals("https://example.com/last", f.sink.hyperlinkUri(Int.MAX_VALUE)) },
            )
        }

        @Test
        fun `exhausted hyperlink allocation still reuses a registered explicit id and uri`() {
            val f = Fixture()
            f.advanceToLastHyperlinkId()
            f.acceptAscii("\u001B]8;id=same;https://example.com/a\u0007A\u001B]8;;\u0007")
            f.acceptAscii("\u001B]8;id=same;https://example.com/a\u0007B")

            assertAll(
                { assertEquals(Int.MAX_VALUE, f.terminal.getAttrAt(0, 0)?.hyperlinkId) },
                { assertEquals(Int.MAX_VALUE, f.terminal.getAttrAt(1, 0)?.hyperlinkId) },
                { assertEquals("https://example.com/a", f.sink.activeHyperlinkUri) },
                { assertEquals("same", f.sink.activeHyperlinkId) },
            )

            f.acceptAscii("\u001B]8;;https://example.com/a\u0007C")
            f.acceptAscii("\u001B]8;id=same;https://example.com/b\u0007D")
            f.acceptAscii("\u001B]8;id=other;https://example.com/a\u0007E")

            assertAll(
                { assertEquals("ABCDE", f.terminal.getLineAsString(0)) },
                { assertEquals(0, f.terminal.getAttrAt(2, 0)?.hyperlinkId) },
                { assertEquals(0, f.terminal.getAttrAt(3, 0)?.hyperlinkId) },
                { assertEquals(0, f.terminal.getAttrAt(4, 0)?.hyperlinkId) },
                { assertNull(f.sink.activeHyperlinkUri) },
                { assertNull(f.sink.activeHyperlinkId) },
                { assertEquals("https://example.com/a", f.sink.hyperlinkUri(Int.MAX_VALUE)) },
            )
        }

        @Test
        fun `RIS does not restart exhausted hyperlink allocation`() {
            val f = Fixture()
            f.advanceToLastHyperlinkId()
            f.acceptAscii("\u001B]8;id=last;https://example.com/last\u0007A")
            assertEquals(Int.MAX_VALUE, f.terminal.getAttrAt(0, 0)?.hyperlinkId)

            repeat(2) {
                f.acceptAscii("\u001Bc\u001B]8;id=last;https://example.com/last\u0007B")
                assertAll(
                    { assertEquals("B", f.terminal.getLineAsString(0)) },
                    { assertEquals(0, f.terminal.getAttrAt(0, 0)?.hyperlinkId) },
                    { assertNull(f.sink.activeHyperlinkUri) },
                    { assertNull(f.sink.activeHyperlinkId) },
                    { assertNull(f.sink.hyperlinkUri(Int.MAX_VALUE)) },
                    { assertNull(f.sink.hyperlinkUri(1)) },
                )
            }
        }

        @Test
        fun `xterm title stack push and pop restores icon and window titles`() {
            val f = Fixture()

            f.acceptAscii("\u001B]0;base\u0007")
            f.acceptAscii("\u001B[22t")
            f.acceptAscii("\u001B]1;icon-temp\u0007")
            f.acceptAscii("\u001B]2;window-temp\u0007")
            f.acceptAscii("\u001B[23t")

            assertAll(
                { assertEquals("base", f.sink.iconTitle) },
                { assertEquals("base", f.sink.windowTitle) },
            )

            f.acceptAscii("\u001B]1;icon-only-base\u0007")
            f.acceptAscii("\u001B]2;window-stays\u0007")
            f.acceptAscii("\u001B[22;1t")
            f.acceptAscii("\u001B]1;icon-only-temp\u0007")
            f.acceptAscii("\u001B[23;1t")

            assertAll(
                { assertEquals("icon-only-base", f.sink.iconTitle) },
                { assertEquals("window-stays", f.sink.windowTitle) },
            )
        }

        @Test
        fun `title stack restores current public core titles after direct host mutation`() {
            val f = Fixture()
            f.acceptAscii("\u001B]0;application-title\u0007")
            f.terminal.setWindowTitle("host-window")
            f.terminal.setIconTitle("host-icon")

            assertEquals("host-window", f.sink.windowTitle)
            assertEquals("host-icon", f.sink.iconTitle)

            f.acceptAscii("\u001B[22t\u001B]0;temporary-title\u0007\u001B[23t")

            assertAll(
                { assertEquals("host-window", f.terminal.windowTitle) },
                { assertEquals("host-icon", f.terminal.iconTitle) },
                { assertEquals("host-window", f.sink.windowTitle) },
                { assertEquals("host-icon", f.sink.iconTitle) },
                { assertEquals(listOf("application-title", "temporary-title", "host-window"), f.events.windowTitles) },
                { assertEquals(listOf("application-title", "temporary-title", "host-icon"), f.events.iconTitles) },
            )
        }

        @Test
        fun `host event sink receives bell and title metadata changes`() {
            val events = RecordingHostEventSink()
            val terminal = TerminalBuffers.create(width = 10, height = 5)
            val sink = HostCommandAdapter(terminal, events)
            val parser = TerminalParsers.create(sink)

            parser.accept("\u0007\u001B]0;both\u001B\\".encodeToByteArray())
            parser.endOfInput()

            assertAll(
                { assertEquals(1, events.bells) },
                { assertEquals(listOf("both"), events.iconTitles) },
                { assertEquals(listOf("both"), events.windowTitles) },
            )
        }

        @Test
        fun `DECALN parsed from bytes fills the visible grid with E and resets margins and cursor`() {
            val f = Fixture(terminal = TerminalBuffers.create(width = 8, height = 4))

            // Write some garbage and offset cursor
            f.acceptAscii("ABCDEF\n")
            f.acceptAscii("GHIJK\n")

            // Set some non-default margins
            f.acceptAscii("\u001B[2;3r") // scroll region: lines 2 to 3 (indices 1 to 2)
            f.acceptAscii("\u001B[?69h") // enable left-right margins
            f.acceptAscii("\u001B[2;6s") // left-right margins: cols 2 to 6 (indices 1 to 5)

            // Offset cursor
            f.acceptAscii("\u001B[2;3H")

            // Send DECALN: ESC # 8
            f.acceptAscii("\u001B#8")
            f.end()

            // Verify screen contents are entirely filled with 'E'
            for (row in 0 until 4) {
                assertEquals("EEEEEEEE", f.terminal.getLineAsString(row))
            }

            // Verify cursor is homed
            assertEquals(0, f.terminal.cursorRow)
            assertEquals(0, f.terminal.cursorCol)
        }
    }

    @Nested
    @DisplayName("DCS query pipeline")
    inner class DcsQueryPipeline {
        @Test
        fun `DECRQSS SGR query returns default pen`() {
            val f = Fixture()
            f.acceptAscii("\u001BP\$qm\u001B\\")
            f.end()
            assertEquals("\u001BP1\$r0m\u001B\\", f.drainResponses())
        }

        @Test
        fun `DECRQSS SGR query returns active attributes`() {
            val f = Fixture()
            // Set bold + red foreground
            f.acceptAscii("\u001B[1;31m")
            f.acceptAscii("\u001BP\$qm\u001B\\")
            f.end()
            assertEquals("\u001BP1\$r1;31m\u001B\\", f.drainResponses())
        }

        @Test
        fun `DECRQSS scroll margins query returns current margins`() {
            val f = Fixture()
            f.acceptAscii("\u001BP\$qr\u001B\\")
            f.end()
            // Default: top=1, bottom=5 on a 10x5 terminal
            assertEquals("\u001BP1\$r1;5r\u001B\\", f.drainResponses())
        }

        @Test
        fun `DECRQSS horizontal margins query returns current margins`() {
            val f = Fixture()
            f.acceptAscii("\u001BP\$qs\u001B\\")
            f.end()
            // Default: left=1, right=10 on a 10x5 terminal
            assertEquals("\u001BP1\$r1;10s\u001B\\", f.drainResponses())
        }

        @Test
        fun `DECRQSS cursor style query returns current shape`() {
            val f = Fixture()
            f.acceptAscii("\u001BP\$q q\u001B\\")
            f.end()
            // Default: blinking block = 1
            assertEquals("\u001BP1\$r1 q\u001B\\", f.drainResponses())
        }

        @Test
        fun `DECRQSS unsupported query returns failure response`() {
            val f = Fixture()
            f.acceptAscii("\u001BP\$qx\u001B\\")
            f.end()
            assertEquals("\u001BP0\$r\u001B\\", f.drainResponses())
        }

        @Test
        fun `XTGETTCAP colors query returns 256`() {
            val f = Fixture()
            // Query colors (Co -> hex 436f)
            f.acceptAscii("\u001BP+q436f\u001B\\")
            f.end()
            assertEquals("\u001BP1+r436f=323536\u001B\\", f.drainResponses())
        }

        @Test
        fun `XTGETTCAP boolean capability RGB returns present without value`() {
            val f = Fixture()
            // Query RGB (hex 524742)
            f.acceptAscii("\u001BP+q524742\u001B\\")
            f.end()
            assertEquals("\u001BP1+r524742\u001B\\", f.drainResponses())
        }

        @Test
        fun `XTGETTCAP multi-cap query returns all matching`() {
            val f = Fixture()
            // Query Co (436f) and TN (544e)
            f.acceptAscii("\u001BP+q436f;544e\u001B\\")
            f.end()
            assertEquals(
                "\u001BP1+r436f=323536\u001B\\\u001BP1+r544e=787465726d2d323536636f6c6f72\u001B\\",
                f.drainResponses(),
            )
        }

        @Test
        fun `XTGETTCAP unsupported capability returns failure response`() {
            val f = Fixture()
            // Query "xx" (hex 7878) — not in the allowlist
            f.acceptAscii("\u001BP+q7878\u001B\\")
            f.end()
            assertEquals("\u001BP0+r7878\u001B\\", f.drainResponses())
        }

        @Test
        fun `terminal response policy can deny DECRQSS and XTGETTCAP responses`() {
            val f = Fixture(hostPolicy = HostPolicy(terminalResponsePolicy = HostControlPolicy.DENY))

            f.acceptAscii("\u001BP\$qm\u001B\\")
            f.acceptAscii("\u001BP+q436f\u001B\\")
            f.end()

            assertEquals("", f.drainResponses())
        }

        @Test
        fun `terminal response policy can deny DECRQCRA responses`() {
            val f = Fixture(hostPolicy = HostPolicy(terminalResponsePolicy = HostControlPolicy.DENY))

            f.acceptAscii("A\u001B[1;1;1;1;1;1*y")
            f.end()

            assertEquals("", f.drainResponses())
        }
    }

    @Nested
    @DisplayName("shell integration")
    inner class ShellIntegration {
        @Test
        fun `OSC 7 retains and forwards valid file URIs`() {
            val f = Fixture()

            f.acceptAscii("\u001B]7;file:///home/user/My%20Project\u001B\\")
            f.acceptAscii("\u001B]7;file://build-host/workspace\u0007")

            assertAll(
                {
                    assertEquals(
                        listOf("file:///home/user/My%20Project", "file://build-host/workspace"),
                        f.events.currentWorkingDirectories,
                    )
                },
                { assertEquals("file://build-host/workspace", f.sink.currentWorkingDirectoryUri()) },
                { assertEquals("", f.terminal.getLineAsString(0)) },
            )
        }

        @Test
        fun `OSC 7 rejects malformed unsafe and oversized URIs without replacing metadata`() {
            val f = Fixture(hostPolicy = HostPolicy(maxCurrentWorkingDirectoryUriLength = 32))
            f.acceptAscii("\u001B]7;file:///safe\u001B\\")

            listOf(
                "",
                "/not-a-uri",
                "https://example.com/path",
                "file:/missing-authority-form",
                "file://user@host/path",
                "file:///path?query",
                "file:///path#fragment",
                "file:///bad%escape",
                "file:///this/path/is/too/long/for/policy",
            ).forEach { uri -> f.acceptAscii("\u001B]7;$uri\u001B\\") }

            assertAll(
                { assertEquals(listOf("file:///safe"), f.events.currentWorkingDirectories) },
                { assertEquals("file:///safe", f.sink.currentWorkingDirectoryUri()) },
            )
        }

        @Test
        fun `OSC 7 current working directory policy can deny metadata updates`() {
            val f = Fixture(hostPolicy = HostPolicy(currentWorkingDirectoryPolicy = HostControlPolicy.DENY))

            f.acceptAscii("\u001B]7;file:///safe\u001B\\")

            assertAll(
                { assertTrue(f.events.currentWorkingDirectories.isEmpty()) },
                { assertNull(f.sink.currentWorkingDirectoryUri()) },
            )
        }

        @Test
        fun `OSC 133 shell integration markers are forwarded without grid mutation`() {
            val f = Fixture()

            f.acceptAscii("\u001B]133;A\u0007")
            f.acceptAscii("\u001B]133;D;7\u001B\\")

            assertAll(
                {
                    assertEquals(
                        listOf(
                            ShellIntegrationEvent(ShellIntegrationMarker.PROMPT_START),
                            ShellIntegrationEvent(ShellIntegrationMarker.COMMAND_FINISHED, exitCode = 7),
                        ),
                        f.events.shellIntegrationEvents,
                    )
                },
                { assertEquals("", f.terminal.getLineAsString(0)) },
                { assertEquals(0, f.terminal.cursorCol) },
                { assertEquals(0, f.terminal.cursorRow) },
            )
        }
    }

    @Nested
    @DisplayName("desktop notifications")
    inner class DesktopNotifications {
        @Test
        fun `notifications are forwarded to the event sink`() {
            val f = Fixture()
            f.acceptAscii("\u001B]9;Hello from Host\u0007")
            f.acceptAscii("\u001B]777;notify;Warning!;Disk space low;warning\u0007")
            assertEquals(
                listOf(
                    Triple("", "Hello from Host", NotificationLevel.INFO),
                    Triple("Warning!", "Disk space low", NotificationLevel.WARNING),
                ),
                f.events.notifications,
            )
        }

        @Test
        fun `notifications are clamped by host policy`() {
            val f =
                Fixture(
                    hostPolicy =
                        HostPolicy(
                            maxNotificationTitleLength = 5,
                            maxNotificationBodyLength = 10,
                        ),
                )
            f.acceptAscii("\u001B]777;notify;1234567;1234567890123;error\u0007")
            assertEquals(listOf(Triple("12345", "1234567890", NotificationLevel.ERROR)), f.events.notifications)
        }

        @Test
        fun `notification policy can deny desktop notification requests`() {
            val f = Fixture(hostPolicy = HostPolicy(notificationPolicy = HostControlPolicy.DENY))

            f.acceptAscii("\u001B]9;denied\u0007")
            f.acceptAscii("\u001B]777;notify;Denied;Body;warning\u0007")

            assertTrue(f.events.notifications.isEmpty())
        }
    }

    @Nested
    @DisplayName("clipboard policy")
    inner class ClipboardPolicy {
        @Test
        fun `OSC 1337 Copy uses the general clipboard write policy and never asks to read`() {
            val f = Fixture()
            f.acceptAscii("\u001B]1337;Copy=:SGVsbG8=\u0007")
            val promptPolicy = TerminalClipboardPolicy(writePermission = TerminalClipboardPermission.PROMPT, maxDecodedBytes = 5)
            f.sink.setHostPolicy(f.hostPolicy.copy(clipboardPolicy = promptPolicy))
            f.acceptAscii("\u001B]1337;Copy=:SGVsbG8=\u001B\\")
            f.sink.setHostPolicy(
                f.hostPolicy.copy(clipboardPolicy = promptPolicy.copy(writePermission = TerminalClipboardPermission.ALLOW)),
            )
            f.acceptAscii("\u001B]1337;Copy=:SGVsbG8=\u0007")
            f.acceptAscii("\u001B]1337;Copy=:SGVsbG8h\u0007")
            f.acceptAscii("\u001B]1337;Copy=:wyg=\u0007")
            f.acceptAscii("\u001B]1337;Copy=:?\u0007")
            f.acceptAscii("\u001B]1337;Copy=:\u0007")

            assertEquals(
                listOf(
                    TerminalClipboardDecision.DENIED_BY_POLICY,
                    TerminalClipboardDecision.PROMPT_REQUIRED,
                    TerminalClipboardDecision.ALLOWED_BY_POLICY,
                    TerminalClipboardDecision.DENIED_PAYLOAD_TOO_LARGE,
                    TerminalClipboardDecision.DENIED_MALFORMED_PAYLOAD,
                    TerminalClipboardDecision.ALLOWED_BY_POLICY,
                ),
                f.events.clipboardAudits.map { it.decision },
            )
            assertTrue(f.events.clipboardAudits.all { it.operation == TerminalClipboardOperation.WRITE && it.selection == "c" })
            assertEquals(
                "Hello",
                f.events.clipboardPrompts
                    .single()
                    .text,
            )
            assertEquals(listOf("Hello", ""), f.events.clipboardWrites.map { it.text })
            assertTrue(f.events.clipboardReads.isEmpty())
            assertEquals("", f.drainResponses())
        }

        @Test
        fun `OSC 52 clipboard writes are denied by default and audited without payload content`() {
            val f = Fixture()

            f.acceptAscii("\u001B]52;c;SGVsbG8=\u0007")

            assertEquals(
                listOf(
                    TerminalClipboardAuditEvent(
                        operation = TerminalClipboardOperation.WRITE,
                        selection = "c",
                        encodedLength = 8,
                        decodedBytes = 5,
                        maxDecodedBytes = TerminalClipboardPolicy.DEFAULT_MAX_DECODED_BYTES,
                        decision = TerminalClipboardDecision.DENIED_BY_POLICY,
                    ),
                ),
                f.events.clipboardAudits,
            )
        }

        @Test
        fun `OSC 52 clipboard read queries are denied by default`() {
            val f = Fixture()

            f.acceptAscii("\u001B]52;c;?\u001B\\")

            assertEquals(
                TerminalClipboardDecision.DENIED_READ_DISABLED,
                f.events.clipboardAudits
                    .single()
                    .decision,
            )
            assertEquals(
                TerminalClipboardOperation.READ_QUERY,
                f.events.clipboardAudits
                    .single()
                    .operation,
            )
        }

        @ParameterizedTest
        @CsvSource(
            "ALLOW, DENY, DENIED_READ_DISABLED",
            "ALLOW, PROMPT, PROMPT_REQUIRED",
            "ALLOW, ALLOW, ALLOWED_BY_POLICY",
            "DENY, DENY, DENIED_BY_POLICY",
            "DENY, PROMPT, DENIED_BY_POLICY",
            "DENY, ALLOW, DENIED_BY_POLICY",
        )
        fun `OSC 52 read queries require both read and response permissions`(
            responsePermission: HostControlPolicy,
            readPermission: TerminalClipboardPermission,
            expected: TerminalClipboardDecision,
        ) {
            val f =
                Fixture(
                    hostPolicy =
                        HostPolicy(
                            terminalResponsePolicy = responsePermission,
                            clipboardPolicy =
                                TerminalClipboardPolicy(
                                    writePermission = TerminalClipboardPermission.ALLOW,
                                    readPermission = readPermission,
                                    maxDecodedBytes = 0,
                                ),
                        ),
                )
            for (terminator in listOf("\u0007", "\u001B\\")) {
                f.acceptAscii("\u001B]52;c;?$terminator")
            }

            assertEquals(
                List(2) {
                    TerminalClipboardAuditEvent(
                        operation = TerminalClipboardOperation.READ_QUERY,
                        selection = "c",
                        encodedLength = 1,
                        decodedBytes = 0,
                        maxDecodedBytes = 0,
                        decision = expected,
                    )
                },
                f.events.clipboardAudits,
            )
            val readRequests = f.events.clipboardReads
            assertEquals(if (responsePermission == HostControlPolicy.ALLOW) 2 else 0, readRequests.size)
            for (request in readRequests) {
                assertEquals("c", request.selection.value)
                assertEquals(readPermission, request.permission)
                assertEquals(0, request.maxDecodedBytes)
            }
            assertTrue(f.events.clipboardWrites.isEmpty())
            assertTrue(f.events.clipboardPrompts.isEmpty())
            assertEquals(0, f.terminal.pendingResponseBytes)
        }

        @ParameterizedTest
        @ValueSource(strings = ["", "c", "p", "q", "s", "0", "1", "2", "3", "4", "5", "6", "7", "pc", "cp", "ccpsp", "s0"])
        fun `OSC 52 query audit preserves valid selection lists without implying platform support`(selection: String) {
            val f =
                Fixture(
                    hostPolicy = HostPolicy(clipboardPolicy = TerminalClipboardPolicy(readPermission = TerminalClipboardPermission.ALLOW)),
                )
            f.acceptAscii("\u001B]52;$selection;?\u0007")

            assertEquals(
                TerminalClipboardAuditEvent(
                    operation = TerminalClipboardOperation.READ_QUERY,
                    selection = selection,
                    encodedLength = 1,
                    decodedBytes = 0,
                    maxDecodedBytes = TerminalClipboardPolicy.DEFAULT_MAX_DECODED_BYTES,
                    decision = TerminalClipboardDecision.ALLOWED_BY_POLICY,
                ),
                f.events.clipboardAudits.single(),
            )
            val normalized = if (selection.isEmpty()) "c" else selection.toList().distinct().joinToString("")
            assertEquals(
                normalized,
                f.events.clipboardReads
                    .single()
                    .selection.value,
            )
            assertTrue(f.events.clipboardWrites.isEmpty())
            assertTrue(f.events.clipboardPrompts.isEmpty())
        }

        @ParameterizedTest
        @ValueSource(strings = ["x", "C", "c ", " p", "c,p", "c:p", "c?", "8"])
        fun `OSC 52 query selection validation precedes permission decisions`(selection: String) {
            for (responsePermission in HostControlPolicy.entries) {
                for (readPermission in TerminalClipboardPermission.entries) {
                    val f =
                        Fixture(
                            hostPolicy =
                                HostPolicy(
                                    terminalResponsePolicy = responsePermission,
                                    clipboardPolicy = TerminalClipboardPolicy(readPermission = readPermission),
                                ),
                        )
                    f.acceptAscii("\u001B]52;$selection;?\u0007X")
                    val audit = f.events.clipboardAudits.single()
                    assertEquals(
                        TerminalClipboardDecision.DENIED_MALFORMED_PAYLOAD,
                        audit.decision,
                        "response=$responsePermission read=$readPermission",
                    )
                    assertEquals(selection, audit.selection)
                    assertEquals(TerminalClipboardOperation.READ_QUERY, audit.operation)
                    assertTrue(f.events.clipboardReads.isEmpty())
                    assertEquals('X'.code, f.terminal.getCodepointAt(0, 0))
                    assertTrue(f.events.clipboardWrites.isEmpty())
                    assertTrue(f.events.clipboardPrompts.isEmpty())
                    assertEquals(0, f.terminal.pendingResponseBytes)
                }
            }
        }

        @Test
        fun `OSC 52 queries sample current permissions when a chunked command completes`() {
            val allowed = HostPolicy(clipboardPolicy = TerminalClipboardPolicy(readPermission = TerminalClipboardPermission.ALLOW))
            for (terminator in listOf("\u0007", "\u001B\\")) {
                val bytes = "\u001B]52;pc;?$terminator".encodeToByteArray()
                for (split in 1 until bytes.size) {
                    val f = Fixture(hostPolicy = allowed)
                    f.parser.accept(bytes, 0, split)
                    assertTrue(f.events.clipboardAudits.isEmpty())
                    f.sink.setHostPolicy(allowed.copy(terminalResponsePolicy = HostControlPolicy.DENY))
                    f.parser.accept(bytes, split, bytes.size - split)
                    f.sink.setHostPolicy(
                        allowed.copy(clipboardPolicy = allowed.clipboardPolicy.copy(readPermission = TerminalClipboardPermission.DENY)),
                    )
                    f.acceptAscii("\u001B]52;c;?\u0007")
                    f.sink.setHostPolicy(allowed)
                    f.acceptAscii("\u001B]52;c;?\u0007")

                    assertEquals(
                        listOf(
                            TerminalClipboardDecision.DENIED_BY_POLICY,
                            TerminalClipboardDecision.DENIED_READ_DISABLED,
                            TerminalClipboardDecision.ALLOWED_BY_POLICY,
                        ),
                        f.events.clipboardAudits.map { it.decision },
                    )
                    assertEquals(listOf("pc", "c", "c"), f.events.clipboardAudits.map { it.selection })
                    assertTrue(f.events.clipboardWrites.isEmpty())
                    assertTrue(f.events.clipboardPrompts.isEmpty())
                    assertEquals(0, f.terminal.pendingResponseBytes)
                }
            }
        }

        @Test
        fun `OSC 52 response denial leaves allowed writes and write prompts available`() {
            val f =
                Fixture(
                    hostPolicy =
                        HostPolicy(
                            terminalResponsePolicy = HostControlPolicy.DENY,
                            clipboardPolicy = TerminalClipboardPolicy(writePermission = TerminalClipboardPermission.ALLOW),
                        ),
                )
            f.acceptAscii("\u001B]52;c;SGVsbG8=\u0007")
            f.sink.setHostPolicy(
                f.hostPolicy.copy(
                    clipboardPolicy = f.hostPolicy.clipboardPolicy.copy(writePermission = TerminalClipboardPermission.PROMPT),
                ),
            )
            f.acceptAscii("\u001B]52;c;V29ybGQ=\u0007")

            assertEquals(listOf("Hello"), f.events.clipboardWrites.map { it.text })
            assertEquals(listOf("World"), f.events.clipboardPrompts.map { it.text })
            assertEquals(
                listOf(TerminalClipboardDecision.ALLOWED_BY_POLICY, TerminalClipboardDecision.PROMPT_REQUIRED),
                f.events.clipboardAudits.map { it.decision },
            )
            assertEquals(0, f.terminal.pendingResponseBytes)
        }

        @Test
        fun `OSC 52 prompt policy requests host prompt without writing clipboard`() {
            val f =
                Fixture(
                    hostPolicy =
                        HostPolicy(
                            clipboardPolicy =
                                TerminalClipboardPolicy(
                                    writePermission = TerminalClipboardPermission.PROMPT,
                                ),
                        ),
                )

            f.acceptAscii("\u001B]52;c;SGVsbG8=\u0007")

            assertEquals(
                TerminalClipboardDecision.PROMPT_REQUIRED,
                f.events.clipboardAudits
                    .single()
                    .decision,
            )
            assertEquals(
                listOf(
                    TerminalClipboardPromptEvent(
                        selection = "c",
                        text = "Hello",
                        audit = f.events.clipboardAudits.single(),
                    ),
                ),
                f.events.clipboardPrompts,
            )
            assertTrue(f.events.clipboardWrites.isEmpty())
        }

        @Test
        fun `OSC 52 session permission is unaffected by reported host changes`() {
            for (permission in TerminalClipboardPermission.entries) {
                val f =
                    Fixture(
                        hostPolicy =
                            HostPolicy(
                                clipboardPolicy = TerminalClipboardPolicy(writePermission = permission),
                            ),
                    )
                val hosts = listOf("localhost", "server-a", "server-b", "localhost")
                for (host in hosts) {
                    f.acceptAscii("\u001B]7;file://$host/home/user\u0007")
                    f.acceptAscii("\u001B]52;c;SGVsbG8=\u0007")
                }
                val decision =
                    when (permission) {
                        TerminalClipboardPermission.DENY -> TerminalClipboardDecision.DENIED_BY_POLICY
                        TerminalClipboardPermission.PROMPT -> TerminalClipboardDecision.PROMPT_REQUIRED
                        TerminalClipboardPermission.ALLOW -> TerminalClipboardDecision.ALLOWED_BY_POLICY
                    }
                assertEquals(List(hosts.size) { decision }, f.events.clipboardAudits.map { it.decision })
                assertEquals(
                    if (decision == TerminalClipboardDecision.ALLOWED_BY_POLICY) List(hosts.size) { "Hello" } else emptyList(),
                    f.events.clipboardWrites.map { it.text },
                )
                assertEquals(
                    if (decision == TerminalClipboardDecision.PROMPT_REQUIRED) List(hosts.size) { "Hello" } else emptyList(),
                    f.events.clipboardPrompts.map { it.text },
                )
            }
        }

        @Test
        fun `OSC 52 allowed policy audits allowance and emits decoded clipboard write`() {
            val f =
                Fixture(
                    hostPolicy =
                        HostPolicy(
                            clipboardPolicy =
                                TerminalClipboardPolicy(
                                    writePermission = TerminalClipboardPermission.ALLOW,
                                ),
                        ),
                )

            f.acceptAscii("\u001B]52;c;SGVsbG8=\u0007")

            assertEquals(
                TerminalClipboardDecision.ALLOWED_BY_POLICY,
                f.events.clipboardAudits
                    .single()
                    .decision,
            )
            assertEquals(
                listOf(
                    TerminalClipboardWriteEvent(
                        selection = "c",
                        text = "Hello",
                        audit = f.events.clipboardAudits.single(),
                    ),
                ),
                f.events.clipboardWrites,
            )
        }

        @Test
        fun `OSC 52 malformed base64 is denied before permission evaluation`() {
            val f =
                Fixture(
                    hostPolicy =
                        HostPolicy(
                            clipboardPolicy =
                                TerminalClipboardPolicy(
                                    writePermission = TerminalClipboardPermission.ALLOW,
                                ),
                        ),
                )

            f.acceptAscii("\u001B]52;c;not base64\u0007")

            assertEquals(
                TerminalClipboardDecision.DENIED_MALFORMED_PAYLOAD,
                f.events.clipboardAudits
                    .single()
                    .decision,
            )
            assertEquals(
                0,
                f.events.clipboardAudits
                    .single()
                    .decodedBytes,
            )
            assertTrue(f.events.clipboardWrites.isEmpty())
        }

        @Test
        fun `OSC 52 payload exceeding decoded size limit is denied`() {
            val f =
                Fixture(
                    hostPolicy =
                        HostPolicy(
                            clipboardPolicy =
                                TerminalClipboardPolicy(
                                    writePermission = TerminalClipboardPermission.ALLOW,
                                    maxDecodedBytes = 4,
                                ),
                        ),
                )

            f.acceptAscii("\u001B]52;c;SGVsbG8=\u0007")

            assertEquals(
                TerminalClipboardDecision.DENIED_PAYLOAD_TOO_LARGE,
                f.events.clipboardAudits
                    .single()
                    .decision,
            )
            assertEquals(
                5,
                f.events.clipboardAudits
                    .single()
                    .decodedBytes,
            )
            assertEquals(
                4,
                f.events.clipboardAudits
                    .single()
                    .maxDecodedBytes,
            )
            assertTrue(f.events.clipboardWrites.isEmpty())
        }

        @Test
        fun `OSC 52 prompt and read query policies do not emit decoded clipboard writes`() {
            val prompt =
                Fixture(
                    hostPolicy =
                        HostPolicy(
                            clipboardPolicy =
                                TerminalClipboardPolicy(
                                    writePermission = TerminalClipboardPermission.PROMPT,
                                ),
                        ),
                )
            val read =
                Fixture(
                    hostPolicy =
                        HostPolicy(
                            clipboardPolicy =
                                TerminalClipboardPolicy(
                                    readPermission = TerminalClipboardPermission.ALLOW,
                                ),
                        ),
                )

            prompt.acceptAscii("\u001B]52;c;SGVsbG8=\u0007")
            read.acceptAscii("\u001B]52;c;?\u0007")

            assertAll(
                {
                    assertEquals(
                        TerminalClipboardDecision.PROMPT_REQUIRED,
                        prompt.events.clipboardAudits
                            .single()
                            .decision,
                    )
                },
                { assertTrue(prompt.events.clipboardWrites.isEmpty()) },
                {
                    assertEquals(
                        "Hello",
                        prompt.events.clipboardPrompts
                            .single()
                            .text,
                    )
                },
                {
                    assertEquals(
                        TerminalClipboardOperation.READ_QUERY,
                        read.events.clipboardAudits
                            .single()
                            .operation,
                    )
                },
                {
                    assertEquals(
                        TerminalClipboardDecision.ALLOWED_BY_POLICY,
                        read.events.clipboardAudits
                            .single()
                            .decision,
                    )
                },
                { assertTrue(read.events.clipboardWrites.isEmpty()) },
                { assertTrue(read.events.clipboardPrompts.isEmpty()) },
            )
        }

        @Test
        fun `OSC 52 empty allowed write emits clipboard clear text`() {
            val f =
                Fixture(
                    hostPolicy =
                        HostPolicy(
                            clipboardPolicy =
                                TerminalClipboardPolicy(
                                    writePermission = TerminalClipboardPermission.ALLOW,
                                ),
                        ),
                )

            f.acceptAscii("\u001B]52;c;\u0007")

            assertEquals(
                "",
                f.events.clipboardWrites
                    .single()
                    .text,
            )
            assertEquals(
                0,
                f.events.clipboardAudits
                    .single()
                    .decodedBytes,
            )
        }
    }

    @Nested
    @DisplayName("window manipulation")
    inner class WindowManipulation {
        @Test
        fun `window manipulations are forwarded to the event sink`() {
            val f = Fixture()
            f.sink.resizeWindow(24, 80)
            f.sink.moveWindow(100, 200)
            f.sink.minimizeWindow()
            f.sink.deminimizeWindow()
            f.sink.raiseWindow()
            f.sink.lowerWindow()
            f.sink.setMaximized(true)
            f.sink.setMaximized(false)

            assertEquals(listOf(24 to 80), f.events.resizes)
            assertEquals(listOf(100 to 200), f.events.moves)
            assertEquals(1, f.events.minimizes)
            assertEquals(1, f.events.deminimizes)
            assertEquals(1, f.events.raises)
            assertEquals(1, f.events.lowers)
            assertEquals(listOf(true, false), f.events.maximisedStates)
        }

        @Test
        fun `window manipulation policy can deny host window requests`() {
            val f = Fixture(hostPolicy = HostPolicy(windowManipulationPolicy = HostControlPolicy.DENY))
            f.sink.resizeWindow(24, 80)
            f.sink.moveWindow(100, 200)
            f.sink.minimizeWindow()
            f.sink.deminimizeWindow()
            f.sink.raiseWindow()
            f.sink.lowerWindow()
            f.sink.setMaximized(true)

            assertAll(
                { assertTrue(f.events.resizes.isEmpty()) },
                { assertTrue(f.events.moves.isEmpty()) },
                { assertEquals(0, f.events.minimizes) },
                { assertEquals(0, f.events.deminimizes) },
                { assertEquals(0, f.events.raises) },
                { assertEquals(0, f.events.lowers) },
                { assertTrue(f.events.maximisedStates.isEmpty()) },
            )
        }
    }

    private class RecordingHostEventSink : HostEventSink {
        var bells: Int = 0
        val iconTitles = mutableListOf<String>()
        val windowTitles = mutableListOf<String>()
        val resizes = mutableListOf<Pair<Int, Int>>()
        val moves = mutableListOf<Pair<Int, Int>>()
        var minimizes = 0
        var deminimizes = 0
        var raises = 0
        var lowers = 0
        val maximisedStates = mutableListOf<Boolean>()
        val shellIntegrationEvents = mutableListOf<ShellIntegrationEvent>()
        val currentWorkingDirectories = mutableListOf<String>()

        override fun bell() {
            bells++
        }

        override fun iconTitleChanged(title: String) {
            iconTitles += title
        }

        override fun windowTitleChanged(title: String) {
            windowTitles += title
        }

        override fun currentWorkingDirectoryChanged(uri: String) {
            currentWorkingDirectories += uri
        }

        override fun resizeWindow(
            rows: Int,
            columns: Int,
        ) {
            resizes += rows to columns
        }

        override fun moveWindow(
            x: Int,
            y: Int,
        ) {
            moves += x to y
        }

        override fun minimizeWindow() {
            minimizes++
        }

        override fun deminimizeWindow() {
            deminimizes++
        }

        override fun raiseWindow() {
            raises++
        }

        override fun lowerWindow() {
            lowers++
        }

        override fun setMaximized(maximize: Boolean) {
            maximisedStates += maximize
        }

        override fun shellIntegrationMarker(event: ShellIntegrationEvent) {
            shellIntegrationEvents += event
        }

        val notifications = mutableListOf<Triple<String, String, NotificationLevel>>()
        val clipboardAudits = mutableListOf<TerminalClipboardAuditEvent>()
        val clipboardReads = mutableListOf<TerminalClipboardReadRequest>()

        override fun terminalClipboardReadRequested(request: TerminalClipboardReadRequest) {
            clipboardReads += request
        }

        val clipboardWrites = mutableListOf<TerminalClipboardWriteEvent>()
        val clipboardPrompts = mutableListOf<TerminalClipboardPromptEvent>()

        override fun showNotification(
            title: String,
            body: String,
            level: NotificationLevel,
        ) {
            notifications += Triple(title, body, level)
        }

        override fun terminalClipboardRequest(event: TerminalClipboardAuditEvent) {
            clipboardAudits += event
        }

        override fun terminalClipboardWrite(event: TerminalClipboardWriteEvent) {
            clipboardWrites += event
        }

        override fun terminalClipboardPrompt(event: TerminalClipboardPromptEvent) {
            clipboardPrompts += event
        }
    }
}
