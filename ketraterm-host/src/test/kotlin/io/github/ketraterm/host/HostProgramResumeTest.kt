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
import io.github.ketraterm.parser.api.TerminalProgramResumeCapture
import io.github.ketraterm.protocol.TerminalProgramResumeReport
import org.junit.jupiter.api.Test
import java.security.MessageDigest
import java.time.Instant
import java.util.*
import kotlin.test.assertEquals

class HostProgramResumeTest {
    @Test
    fun `signed reports cross the real host adapter without output or replies`() {
        val terminal = TerminalBuffers.create(10, 3)
        val reports = mutableListOf<TerminalProgramResumeReport>()
        val capture = TerminalProgramResumeCapture(reports::add)
        val events =
            object : HostEventSink by HostEventSink.NONE {
                override val programResumeCapture = capture
            }
        val token = TerminalProgramResumeCapture.launchEnvironment(emptyMap(), capture).getValue("OSC7577_TOKEN")
        val body = "pid=7:time=${Instant.now().epochSecond}:argv=bnZpbQ=="
        val mac = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest("$body:$token".encodeToByteArray()))
        TerminalParsers
            .create(HostCommandAdapter(terminal, events))
            .accept("\u001b]7577;$body:mac=$mac\u001b\\X".encodeToByteArray())
        assertEquals(listOf("nvim"), reports.single().arguments)
        assertEquals('X'.code, terminal.getCodepointAt(0, 0))
        assertEquals(0, terminal.readResponseBytes(ByteArray(64)))
    }
}
