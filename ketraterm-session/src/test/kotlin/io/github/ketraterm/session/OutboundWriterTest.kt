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

import io.github.ketraterm.testkit.MockConnector
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

@OptIn(ExperimentalCoroutinesApi::class)
class OutboundWriterTest {
    @Test
    fun `owned reply reservation is bounded ordered and released exactly once`() =
        runTest {
            val connector = MockConnector()
            val writer = OutboundWriter(connector, Any())
            var releases = 0
            writer.submit { writer.append(byteArrayOf(1), 0, 1) }
            assertFalse(writer.submitReply(1, onlyIfIdle = true, write = { fail("writer is busy") }, release = { releases++ }))
            writer.submitBulk(1) {
                assertFalse(writer.submitReply(1, onlyIfIdle = true, write = { fail("writer is active") }, release = { releases++ }))
                connector.write(byteArrayOf(2))
            }
            assertTrue(
                writer.submitReply(
                    OutboundWriter.MAX_REPLY_BYTES,
                    write = { connector.write(byteArrayOf(3)) },
                    release = { releases++ },
                ),
            )
            assertFalse(writer.submitReply(1, write = { fail("reply slot is occupied") }, release = { releases++ }))
            assertThrows(IllegalArgumentException::class.java) {
                writer.submitReply(OutboundWriter.MAX_REPLY_BYTES + 1, write = {}, release = {})
            }
            writer.submitBulk(1) { connector.write(byteArrayOf(4)) }
            writer.submit { writer.append(byteArrayOf(5), 0, 1) }
            backgroundScope.launch(StandardTestDispatcher(testScheduler)) { writer.run() }
            runCurrent()
            assertArrayEquals(byteArrayOf(1, 2, 3, 4, 5), connector.writtenBytes)
            assertEquals(1, releases)
            assertTrue(writer.submitReply(1, write = { fail("closed before write") }, release = { releases++ }))
            writer.close()
            runCurrent()
            assertEquals(2, releases)
            writer.close()
            assertEquals(2, releases)
        }

    @Test
    fun `paste offer leaves a data reply slot available before writing finishes`() =
        runTest {
            val connector = MockConnector()
            val writer = OutboundWriter(connector, Any())
            val lane = OutboundWriter.ReplyLane.CLIPBOARD_OFFER
            var releases = 0
            assertTrue(
                writer.submitReply(
                    1,
                    lane = lane,
                    write = {
                        assertFalse(writer.submitReply(1, lane = lane, write = { fail("offer is active") }, release = { releases++ }))
                        assertTrue(writer.submitReply(1, write = { connector.write(byteArrayOf(2)) }, release = { releases++ }))
                        connector.write(byteArrayOf(1))
                    },
                    release = { releases++ },
                ),
            )
            backgroundScope.launch(StandardTestDispatcher(testScheduler)) { writer.run() }
            runCurrent()
            assertArrayEquals(byteArrayOf(1, 2), connector.writtenBytes)
            assertEquals(2, releases)
            assertTrue(writer.submitReply(1, lane = lane, write = { fail("closed before write") }, release = { releases++ }))
            writer.close()
            assertEquals(3, releases)
        }

    @Test
    fun `wrap growth and rollback retain exactly the committed bytes`() =
        runTest {
            val connector = MockConnector()
            val writer = OutboundWriter(connector, Any())
            backgroundScope.launch(StandardTestDispatcher(testScheduler)) { writer.run() }
            val first = ByteArray(15000) { (it % 127).toByte() }
            writer.submit { writer.append(first, 0, first.size) }
            runCurrent()
            val second = ByteArray(10000) { (it % 93).toByte() }
            writer.submit { writer.append(second, 0, second.size) }
            writer.submitBulk(1) { connector.write(byteArrayOf(4)) }
            assertThrows(IllegalArgumentException::class.java) {
                writer.submit {
                    writer.append(ByteArray(20000) { 42 }, 0, 20000)
                    throw IllegalArgumentException("abort after growing wrapped storage")
                }
            }
            writer.submitBulk(1) { connector.write(byteArrayOf(5)) }
            val third = byteArrayOf(1, 2, 3)
            writer.submit { writer.append(third, 0, third.size) }
            third.fill(9)
            runCurrent()
            assertArrayEquals(first + second + byteArrayOf(4, 5, 1, 2, 3), connector.writtenBytes)
            writer.close()
        }

    @Test
    fun `bulk budget includes active work and is released after completion`() =
        runTest {
            val writer = OutboundWriter(MockConnector(), Any())
            var completed = 0
            writer.submitBulk(OutboundWriter.MAX_BULK_UNITS.toLong()) {
                assertThrows(OutboundCapacityException::class.java) { writer.submitBulk(1) { fail("not admitted") } }
                completed++
            }
            backgroundScope.launch(StandardTestDispatcher(testScheduler)) { writer.run() }
            runCurrent()
            assertEquals(1, completed)
            writer.submitBulk(OutboundWriter.MAX_BULK_UNITS.toLong()) { completed++ }
            runCurrent()
            assertEquals(2, completed)
            writer.close()
        }

    @Test
    fun `bulk operation limit includes active work even when payloads are empty`() =
        runTest {
            val writer = OutboundWriter(MockConnector(), Any())
            var completed = 0
            writer.submitBulk(0) {
                assertThrows(OutboundCapacityException::class.java) { writer.submitBulk(0) { fail("not admitted") } }
                completed++
            }
            repeat(OutboundWriter.MAX_BULK_OPERATIONS - 1) { writer.submitBulk(0) { completed++ } }
            backgroundScope.launch(StandardTestDispatcher(testScheduler)) { writer.run() }
            runCurrent()
            assertEquals(OutboundWriter.MAX_BULK_OPERATIONS, completed)
            writer.submitBulk(0) { completed++ }
            runCurrent()
            assertEquals(OutboundWriter.MAX_BULK_OPERATIONS + 1, completed)
            writer.close()
        }

    @Test
    fun `aggregate bulk work is bounded and close discards pending operations`() =
        runTest {
            val writer = OutboundWriter(MockConnector(), Any())
            var completed = 0
            repeat(2) { writer.submitBulk(OutboundWriter.MAX_BULK_UNITS / 2L) { completed++ } }
            assertThrows(OutboundCapacityException::class.java) { writer.submitBulk(1) { completed++ } }
            assertThrows(IllegalArgumentException::class.java) { writer.submitBulk(-1) { completed++ } }
            writer.close()
            backgroundScope.launch(StandardTestDispatcher(testScheduler)) { writer.run() }
            runCurrent()
            assertEquals(0, completed)
        }

    @Test
    fun `exact byte budget is accepted and one extra byte is rejected atomically`() =
        runTest {
            val connector = MockConnector()
            val writer = OutboundWriter(connector, Any())
            val chunk = ByteArray(16384) { 42 }
            writer.submit {
                repeat(OutboundWriter.MAX_QUEUED_BYTES / chunk.size) { writer.append(chunk, 0, chunk.size) }
            }
            assertThrows(OutboundCapacityException::class.java) {
                writer.submit { writer.append(chunk, 0, 1) }
            }
            backgroundScope.launch(StandardTestDispatcher(testScheduler)) { writer.run() }
            runCurrent()
            val actual = connector.writtenBytes
            assertEquals(OutboundWriter.MAX_QUEUED_BYTES, actual.size)
            assertTrue(actual.all { it == 42.toByte() })
            writer.close()
        }
}
