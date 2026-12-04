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
import io.github.ketraterm.protocol.TerminalProgramState
import io.github.ketraterm.protocol.TerminalProgramStatus
import io.github.ketraterm.protocol.TerminalProgramStatusUpdate
import io.github.ketraterm.testkit.MockConnector
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class TerminalProgramStatusTest {
    @Test
    fun `reports inherit app by ancestry replace records and clear subtrees without affecting neighbors`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val connector = MockConnector()
            val terminal = TerminalBuffers.create(10, 3)
            TerminalSession.create(terminal, connector, workerDispatcher = dispatcher, ioDispatcher = dispatcher).use { session ->
                session.start()
                connector.report("state=working:app=agent")
                connector.report("state=working:id=job:app=cargo")
                connector.report("state=blocked:id=job/test:kind=question")
                connector.report("state=done:id=job-other")
                val retained = session.programStatuses.value
                assertEquals(listOf("job-other", "job/test", "job", null), retained.map { it.id })
                assertEquals(listOf("agent", "cargo", "cargo", "agent"), retained.map { it.app })

                connector.report("state=done:id=job")
                assertEquals(
                    TerminalProgramStatus(id = "job", state = TerminalProgramState.DONE, app = "agent"),
                    session.programStatuses.value.first(),
                )
                assertEquals(
                    "agent",
                    session.programStatuses.value
                        .single { it.id == "job/test" }
                        .app,
                )
                assertEquals("cargo", retained.single { it.id == "job/test" }.app)

                connector.report("state=clear:id=job")
                assertEquals(listOf("job-other", null), session.programStatuses.value.map { it.id })
                connector.report("state=clear")
                assertTrue(session.programStatuses.value.isEmpty())
            }
        }

    @Test
    fun `prompts and exit retain completed reports while soft reset and screen changes retain all reports`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val connector = MockConnector()
            TerminalSession
                .create(
                    terminal = TerminalBuffers.create(10, 3),
                    connector = connector,
                    workerDispatcher = dispatcher,
                    ioDispatcher = dispatcher,
                    cleanupDispatcher = dispatcher,
                ).use { session ->
                    session.start()
                    connector.report("state=idle")
                    connector.report("state=working:id=compile")
                    connector.report("state=blocked:id=deploy")
                    connector.report("state=done:id=test")
                    connector.report("state=error:id=lint")
                    connector.feed("\u001b[?1049h\u001b[!p\u001b[?1049l")
                    assertEquals(5, session.programStatuses.value.size)
                    connector.feed("\u001b]133;A\u0007")
                    assertEquals(listOf("lint", "test"), session.programStatuses.value.map { it.id })

                    connector.report("state=working:id=new")
                    connector.simulateClosed(0)
                    assertIs<TerminalSessionState.Closed>(session.state.value)
                    assertEquals(listOf("lint", "test"), session.programStatuses.value.map { it.id })
                }
        }

    @Test
    fun `terminal queues discovery before later queries and policy revocation clears status`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val connector = MockConnector()
            val terminal = TerminalBuffers.create(10, 3)
            TerminalSession.create(terminal, connector, workerDispatcher = dispatcher, ioDispatcher = dispatcher).use { session ->
                session.start()
                connector.feed("\u001b[5n\u001b]7501;?\u001b\\\u001b[6n")
                runCurrent()
                assertEquals("\u001b[0n\u001b]7501;?\u001b\\\u001b[1;1R", connector.writtenBytes.decodeToString())

                connector.report("state=done")
                connector.feed("\u001bc")
                assertTrue(session.programStatuses.value.isEmpty())
                connector.report("state=error")
                session.setHostPolicy(HostPolicy(progressPolicy = HostControlPolicy.DENY))
                connector.report("state=working")
                assertTrue(session.programStatuses.value.isEmpty())
            }
        }

    @Test
    fun `capacity evicts the least recently updated record`() {
        val tracker = ProgramStatusTracker()
        repeat(256) { index -> tracker.update(TerminalProgramStatus("$index", TerminalProgramState.WORKING)) }
        tracker.update(TerminalProgramStatus("0", TerminalProgramState.WORKING))
        tracker.update(TerminalProgramStatus("256", TerminalProgramState.DONE))
        assertEquals(256, tracker.statuses.value.size)
        assertEquals(
            listOf("256", "0"),
            tracker.statuses.value
                .take(2)
                .map { it.id },
        )
        assertTrue(tracker.statuses.value.none { it.id == "1" })
        tracker.update(TerminalProgramStatusUpdate.Clear(null))
        assertTrue(tracker.statuses.value.isEmpty())
    }

    private fun MockConnector.report(body: String) = feed("\u001b]7501;$body\u0007")

    private fun MockConnector.feed(text: String) = feedFromHost(text.encodeToByteArray())
}
