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
import io.github.ketraterm.parser.api.TerminalProgramResumeCapture
import io.github.ketraterm.parser.spi.TerminalCommandSink
import io.github.ketraterm.parser.spi.TerminalProgramResumeCommandSink
import io.github.ketraterm.protocol.TerminalProgramResumeReport
import org.junit.jupiter.api.Test
import java.security.MessageDigest
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.*
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNull

class OscProgramResumeTest {
    @Test
    fun `authenticates the published sample with every byte in a separate read`() {
        val fixture = Fixture()
        fixture.feed(
            "\u001b]7577;pid=74877:time=1795543200:argv=bnZpbQ==,LVM=,L2hvbWUvdXNlci8ubG9jYWwvc3RhdGUvbnZpbS9zZXNzaW9ucy84ZjJjMWQudmlt" +
                ":mac=9dbb99bfb856749a87563839d7ce9062818d78cf25909db93f309e0cd3b1909b\u001b\\",
        )
        val report = fixture.reports.single()
        assertEquals(74877L, report.ownerPid)
        assertEquals(listOf("nvim", "-S", "/home/user/.local/state/nvim/sessions/8f2c1d.vim"), report.arguments)
    }

    @Test
    fun `ignores invalid authentication stale time and older updates while clearing rejected authenticated records`() {
        val fixture = Fixture()
        fixture.send("pid=7:time=$NOW:argv=bnZpbQ==,")
        fixture.send("pid=7:time=$NOW:clear=1", token = "different")
        fixture.send("pid=7:time=${NOW - 61}:clear=1")
        fixture.send("pid=7:time=${NOW - 1}:clear=1")
        fixture.send("pid=7:time=${NOW + 61}:clear=1")
        fixture.send("pid=7:time=$NOW:argv=bnZpbQ==:need=future")
        fixture.send("pid=7:time=$NOW:argv=bnZpbQ==:argv=ZWRpdA==")
        fixture.send("pid=7:time=$NOW:argv=bnZpbQ==,Cg==")
        fixture.send("pid=7:time=$NOW:clear=1")
        assertEquals(listOf(listOf("nvim", ""), null, null, null, null), fixture.reports.map { it.arguments })
    }

    @Test
    fun `does not normalize the authenticated envelope or accept truncated reports`() {
        val fixture = Fixture()
        val body = "pid=7:time=$NOW:argv=bnZpbQ=="
        val mac = sign(body, TOKEN)
        fixture.feed("\u001b]7577;${body.replace("pid", "p\u0000id")}:mac=$mac\u0007")
        fixture.feed("\u001b]75\u007f77;$body:mac=$mac\u0007")
        fixture.feed("\u001b]7577;$body:mac=$mac\u0018")
        fixture.send("$body:future=${"a".repeat(4096)}")
        fixture.feed("\u001b]7577;?\u0007")
        assertEquals(emptyList(), fixture.reports)
        val shortest = "$body:future="
        val atLimit = shortest + "a".repeat(4096 - shortest.length - "\u001b]7577;:mac=\u0007".length - 64)
        fixture.send(atLimit + "a")
        fixture.send(atLimit)
        assertEquals(listOf("nvim"), fixture.reports.single().arguments)
    }

    @Test
    fun `keeps launch tokens unique and strips inherited tokens even when capture is disabled`() {
        val inherited = mapOf("Osc7577_token" to "inherited", "TERM" to "xterm")
        val first = TerminalProgramResumeCapture.launchEnvironment(inherited, TerminalProgramResumeCapture {})
        val second = TerminalProgramResumeCapture.launchEnvironment(inherited, TerminalProgramResumeCapture {})
        val token = requireNotNull(first["OSC7577_TOKEN"])
        assertEquals(32, Base64.getUrlDecoder().decode(token).size)
        assertNotEquals(token, second["OSC7577_TOKEN"])
        assertNull(first["Osc7577_token"])
        assertEquals(mapOf("TERM" to "xterm"), TerminalProgramResumeCapture.launchEnvironment(inherited, null))
    }

    private class Fixture {
        val reports = mutableListOf<TerminalProgramResumeReport>()
        private val parser =
            TerminalParsers.create(
                object : TerminalProgramResumeCommandSink, TerminalCommandSink by RecordingTerminalCommandSink() {
                    override val programResumeCapture =
                        TerminalProgramResumeCapture(TOKEN, Clock.fixed(Instant.ofEpochSecond(NOW), ZoneOffset.UTC), reports::add)
                },
            )

        fun send(
            body: String,
            token: String = TOKEN,
        ) = feed("\u001b]7577;$body:mac=${sign(body, token)}\u0007")

        fun feed(sequence: String) {
            val bytes = sequence.encodeToByteArray()
            for (index in bytes.indices) parser.accept(bytes, index, 1)
        }
    }

    private companion object {
        const val TOKEN = "dummy-token-replace-me"
        const val NOW = 1795543200L

        fun sign(
            body: String,
            token: String,
        ): String = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest("$body:$token".encodeToByteArray()))
    }
}
