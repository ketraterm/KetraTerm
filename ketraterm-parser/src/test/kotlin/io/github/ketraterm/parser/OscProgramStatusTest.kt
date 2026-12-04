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
package io.github.ketraterm.parser

import io.github.ketraterm.parser.ansi.RecordingTerminalCommandSink
import io.github.ketraterm.parser.api.TerminalParsers
import io.github.ketraterm.parser.spi.TerminalCommandSink
import io.github.ketraterm.parser.spi.TerminalProgramStatusCommandSink
import io.github.ketraterm.protocol.TerminalProgramState
import io.github.ketraterm.protocol.TerminalProgramStatus
import io.github.ketraterm.protocol.TerminalProgramStatusUpdate
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

class OscProgramStatusTest {
    @Test
    fun `reports interpret the last key and discard state inappropriate fields`() {
        val fixture = Fixture()
        fixture.report("broken: future=value : state = working :title=VGl0bGU=:kind=permission:progress=101:app=a/b")
        fixture.report("state=working:state=done:progress=12:kind=question:id=build/test:msg=w6k")
        assertEquals<List<TerminalProgramStatusUpdate>>(
            listOf(
                TerminalProgramStatus(null, TerminalProgramState.WORKING, title = "Title"),
                TerminalProgramStatus("build/test", TerminalProgramState.DONE, message = "é"),
            ),
            fixture.updates,
        )
    }

    @Test
    fun `reject malformed records then recover at the next terminator`() {
        val fixture = Fixture()
        for (report in listOf(
            "id=x",
            "state=unknown",
            "state=clear:id=",
            "state=working:id=build//test",
            "state=working:id=build/$",
            "state=working:id=a/b/c/d/e/f/g/h/i",
            "state=working:id=${"a".repeat(33)}",
            "state=working:msg=a",
            "state=working:msg=/w==",
            "state=working:msg=Cg==:msg=V2FpdA==",
            "state=working:title=woU=",
            "state=working:title=${"A".repeat(257)}",
            "state=working:msg=${"A".repeat(2732)}",
            "state=working:app=${"a".repeat(33)}",
            "state=working:${"a".repeat(17)}=x",
            "state=working:future=${"a".repeat(4096)}",
        )) {
            fixture.report(report)
        }
        fixture.feed("\u001b]7501;state=working\u0018")
        fixture.report("state=error")
        fixture.feed("\u001b]7501;?\u001b\\")
        assertEquals<List<TerminalProgramStatusUpdate>>(listOf(TerminalProgramStatus(null, TerminalProgramState.ERROR)), fixture.updates)
        assertEquals(1, fixture.queries)
    }

    @Test
    fun `wire limit includes raw payload and both terminator forms across reads`() {
        for (terminator in listOf("\u0007", "\u001b\\")) {
            val fixture = Fixture()
            val legalPrefix = "\u001b]7501;state=done:future="
            val oversizedPrefix = "\u001b]7501;state=clear:future="
            val exact = legalPrefix + "\u0000".repeat(4096 - legalPrefix.length - terminator.length) + terminator
            val over = oversizedPrefix + "\u0000".repeat(4097 - oversizedPrefix.length - terminator.length) + terminator
            fixture.feedBytewise(over + exact + "\u001b]7501;?$terminator")
            assertEquals<List<TerminalProgramStatusUpdate>>(
                listOf(TerminalProgramStatus(null, TerminalProgramState.DONE)),
                fixture.updates,
                "terminator length ${terminator.length}",
            )
            assertEquals(1, fixture.queries)
        }
    }

    @Test
    fun `ignored OSC controls cannot join a program status header query or pair`() {
        val fixture = Fixture()
        fixture.feedBytewise("\u001b]75\u000001;state=clear\u0007\u001b]7501;?\u007f\u0007")
        for (control in listOf("\u0000", "\u007f", "\u001b", "\u001b\u007f", "\u001b\u001b")) {
            fixture.feedBytewise("\u001b]7501;state=do${control}ne\u001b\\")
            fixture.feedBytewise("\u001b]7501;state=working:msg=VGVz${control}dA==\u001b\\")
        }
        assertEquals<List<TerminalProgramStatusUpdate>>(
            List(5) { TerminalProgramStatus(null, TerminalProgramState.WORKING) },
            fixture.updates,
        )
        assertEquals(0, fixture.queries)
    }

    @Test
    fun `oversized malformed fields discard the report before any record changes`() {
        val fixture = Fixture()
        for ((key, limit) in listOf("app" to 32, "title" to 256, "msg" to 2732)) {
            val malformed = "$".repeat(limit)
            fixture.report("state=clear:$key=$malformed$")
            fixture.report("state=done:id=$key:$key=$malformed")
        }
        assertEquals<List<TerminalProgramStatusUpdate>>(
            listOf("app", "title", "msg").map { TerminalProgramStatus(it, TerminalProgramState.DONE) },
            fixture.updates,
        )
    }

    @Test
    fun `winning ID controls path validity while all IDs must fit the limits`() {
        val fixture = Fixture()
        fixture.report("state=done:id=bad//path:id=good")
        fixture.report("state=clear:id=good:id=bad//path")
        fixture.report("state=clear:id=good:id=bad/$")
        fixture.report("state=clear:id=${"a".repeat(33)}:id=good")
        fixture.report("state=clear:id=a/b/c/d/e/f/g/h/i:id=good")
        fixture.report("state=clear:id=good")
        assertEquals<List<TerminalProgramStatusUpdate>>(
            listOf(TerminalProgramStatus("good", TerminalProgramState.DONE), TerminalProgramStatusUpdate.Clear("good")),
            fixture.updates,
        )
    }

    @Test
    fun `parser without status support consumes the reserved sequence`() {
        val recorded = RecordingTerminalCommandSink()
        var customCommands = 0
        val parser =
            TerminalParsers.create(
                object : TerminalCommandSink by recorded {},
                clipboardWriteLimitBytes = { 0 },
                customOscPayloadLimitBytes = 4096,
                customOscHandler = { _, _, _, _ -> customCommands++ },
            )
        parser.accept("\u001b]7501;state=done\u0007\u001b]7501;?\u0007".encodeToByteArray())
        assertEquals(0, customCommands)
        assertEquals(emptyList(), recorded.events)
    }

    private class Fixture {
        val updates = mutableListOf<TerminalProgramStatusUpdate>()
        var queries = 0
        private val parser =
            TerminalParsers.create(
                object : TerminalProgramStatusCommandSink, TerminalCommandSink by RecordingTerminalCommandSink() {
                    override fun updateProgramStatus(update: TerminalProgramStatusUpdate) {
                        updates.add(update)
                    }

                    override fun queryProgramStatusSupport() {
                        queries++
                    }
                },
            )

        fun report(body: String) = feed("\u001b]7501;$body\u0007")

        fun feed(text: String) = parser.accept(text.encodeToByteArray())

        fun feedBytewise(text: String) {
            val bytes = text.encodeToByteArray()
            for (offset in bytes.indices) parser.accept(bytes, offset, 1)
        }
    }
}
