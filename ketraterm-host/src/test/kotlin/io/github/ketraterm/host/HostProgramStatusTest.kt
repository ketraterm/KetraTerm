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
import io.github.ketraterm.protocol.TerminalProgramBlockingKind
import io.github.ketraterm.protocol.TerminalProgramState
import io.github.ketraterm.protocol.TerminalProgramStatus
import io.github.ketraterm.protocol.TerminalProgramStatusUpdate
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

class HostProgramStatusTest {
    @Test
    fun `reports clears and fixed replies preserve order at every byte split`() {
        val input =
            "\u001b[5n\u001b]7501;?\u0007" +
                "\u001b]7501;state=blocked:id=build/test:kind=approval:kind=permission:progress=42:app=cargo:msg=V2FpdA\u001b\\" +
                "\u001b]7501;state=clear:id=build\u0007\u001b[6nX"
        val bytes = input.encodeToByteArray()
        for (split in 0..bytes.size) {
            val fixture = Fixture()
            fixture.parser.accept(bytes, 0, split)
            fixture.parser.accept(bytes, split, bytes.size - split)
            assertEquals<List<TerminalProgramStatusUpdate>>(
                listOf(
                    TerminalProgramStatus(
                        id = "build/test",
                        state = TerminalProgramState.BLOCKED,
                        kind = TerminalProgramBlockingKind.PERMISSION,
                        progress = 42,
                        app = "cargo",
                        message = "Wait",
                    ),
                    TerminalProgramStatusUpdate.Clear("build"),
                ),
                fixture.updates,
                "split $split",
            )
            assertEquals("\u001b[0n\u001b]7501;?\u001b\\\u001b[1;1R", fixture.replies(), "split $split")
            assertEquals('X'.code, fixture.terminal.getCodepointAt(0, 0))
        }
    }

    @Test
    fun `discard oversized and malformed reports without clearing host state or delaying replies`() {
        val fixture = Fixture()
        fixture.feed("\u001b]7501;state=done:id=build\u0007")
        fixture.feed("\u001b]7501;state=clear:" + "\u0000".repeat(4096) + "\u001b\\")
        fixture.feed("\u001b]7501;state=clear:msg=" + "$".repeat(2733) + "\u0007")
        fixture.feed("\u001b]7501;state=cl\u007fear\u0007")
        fixture.feed("\u001b]7501;state=done:id=bad//path:id=test\u0007\u001b]7501;?\u0007X")
        assertEquals<List<TerminalProgramStatusUpdate>>(
            listOf("build", "test").map { TerminalProgramStatus(it, TerminalProgramState.DONE) },
            fixture.updates,
        )
        assertEquals("\u001b]7501;?\u001b\\", fixture.replies())
        assertEquals('X'.code, fixture.terminal.getCodepointAt(0, 0))
    }

    @Test
    fun `discovery requires host support and both permissions`() {
        val probeAndReport = "\u001b]7501;?\u0007\u001b]7501;state=done\u0007"
        val unsupported = Fixture(supportsStatus = false)
        unsupported.feed(probeAndReport)
        assertEquals("", unsupported.replies())
        assertEquals(emptyList(), unsupported.updates)

        val denied = Fixture(HostPolicy(progressPolicy = HostControlPolicy.DENY))
        denied.feed(probeAndReport)
        assertEquals("", denied.replies())
        assertEquals(emptyList(), denied.updates)
        denied.feed("\u001bc")
        assertEquals<List<TerminalProgramStatusUpdate>>(listOf(TerminalProgramStatusUpdate.Clear(null)), denied.updates)

        val repliesDenied = Fixture(HostPolicy(terminalResponsePolicy = HostControlPolicy.DENY))
        repliesDenied.feed(probeAndReport)
        assertEquals("", repliesDenied.replies())
        assertEquals<List<TerminalProgramStatusUpdate>>(
            listOf(TerminalProgramStatus(null, TerminalProgramState.DONE)),
            repliesDenied.updates,
        )
    }

    private class Fixture(
        policy: HostPolicy = HostPolicy(),
        supportsStatus: Boolean = true,
    ) {
        val terminal = TerminalBuffers.create(10, 3)
        val updates = mutableListOf<TerminalProgramStatusUpdate>()
        val parser =
            TerminalParsers.create(
                HostCommandAdapter(
                    terminal,
                    object : HostEventSink by HostEventSink.NONE {
                        override val supportsProgramStatus = supportsStatus

                        override fun programStatusUpdated(update: TerminalProgramStatusUpdate) {
                            updates.add(update)
                        }
                    },
                    policy,
                ),
            )

        fun feed(text: String) = parser.accept(text.encodeToByteArray())

        fun replies(): String {
            val bytes = ByteArray(128)
            return bytes.decodeToString(0, terminal.readResponseBytes(bytes))
        }
    }
}
