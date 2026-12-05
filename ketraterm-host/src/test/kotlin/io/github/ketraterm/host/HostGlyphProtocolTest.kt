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
import io.github.ketraterm.parser.api.TerminalParsers
import io.github.ketraterm.protocol.TerminalGlyphCommand
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

class HostGlyphProtocolTest {
    @Test
    fun `only complete reflected registration replies are suppressed at every byte split`() {
        val bytes =
            (
                "\u001b_25a1;r;cp=100000;status=0\u001b\\" +
                    "\u001b_25a1;r;cp=100000;status=2;reason=unsupported_format\u001b\\" +
                    "\u001b_25a1;r;cp=100000;fmt=vg;status=0\u001b\\" +
                    "\u001b_25a1;r;cp=100001;status=0payload\u001b\\" +
                    "X"
            ).encodeToByteArray()
        assertAllByteSplits(bytes) { split ->
            val terminal = TerminalBuffers.create(10, 3)
            val registrations = mutableListOf<TerminalGlyphCommand.Register>()
            val events =
                object : HostEventSink by HostEventSink.NONE {
                    override fun glyphProtocol(
                        command: TerminalGlyphCommand,
                        repliesAllowed: Boolean,
                    ) {
                        registrations += command as TerminalGlyphCommand.Register
                    }
                }
            val parser = TerminalParsers.create(HostCommandAdapter(terminal, events))
            parser.accept(bytes, 0, split)
            parser.accept(bytes, split, bytes.size - split)
            assertEquals(listOf(0x100000, 0x100001), registrations.map { it.codePoint })
            assertEquals(listOf("vg", "glyf"), registrations.map { it.format })
            assertEquals(listOf("status=0", "status=0payload"), registrations.map { it.payload })
            assertEquals('X'.code, terminal.getCodepointAt(0, 0))
        }
    }
}
