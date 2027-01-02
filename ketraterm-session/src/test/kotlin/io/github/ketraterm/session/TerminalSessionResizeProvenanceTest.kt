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
import io.github.ketraterm.render.api.TerminalRenderBufferKind
import io.github.ketraterm.render.api.TerminalRenderFrame
import io.github.ketraterm.render.api.TerminalRenderFrameConsumer
import io.github.ketraterm.testkit.MockConnector
import io.github.ketraterm.transport.TerminalConnector
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * Sessions carry resize provenance, terminal geometry, buffer phase and the
 * resize-clear marker through one consistent snapshot for live reads and
 * published frames, including synchronized output boundaries.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class TerminalSessionResizeProvenanceTest {
    private data class FrameMeta(
        val columns: Int,
        val rows: Int,
        val terminalColumns: Int,
        val terminalRows: Int,
        val activeBuffer: TerminalRenderBufferKind,
        val bufferPhase: Long,
        val resizeSequence: Long,
        val resizeCleared: Boolean,
    )

    private fun TerminalSession.liveMeta(
        scrollbackOffset: Int = 0,
        viewportRows: Int = 0,
    ): FrameMeta {
        var result: FrameMeta? = null
        val consumer =
            TerminalRenderFrameConsumer { frame: TerminalRenderFrame ->
                result = frame.toMeta()
            }
        if (viewportRows > 0) {
            readRenderFrame(scrollbackOffset, viewportRows, consumer)
        } else {
            readRenderFrame(scrollbackOffset, consumer)
        }
        return checkNotNull(result)
    }

    private fun TerminalSession.publishedMeta(): FrameMeta? =
        readPublishedFrame { cache ->
            FrameMeta(
                columns = cache.columns,
                rows = cache.rows,
                terminalColumns = cache.terminalColumns,
                terminalRows = cache.terminalRows,
                activeBuffer = cache.activeBuffer,
                bufferPhase = cache.bufferPhase,
                resizeSequence = cache.resizeSequence,
                resizeCleared = cache.resizeCleared,
            )
        }

    private fun TerminalRenderFrame.toMeta(): FrameMeta =
        FrameMeta(
            columns = columns,
            rows = rows,
            terminalColumns = terminalColumns,
            terminalRows = terminalRows,
            activeBuffer = activeBuffer,
            bufferPhase = bufferPhase,
            resizeSequence = resizeSequence,
            resizeCleared = resizeCleared,
        )

    private fun TestScope.publish(
        session: TerminalSession,
        scrollbackOffset: Int = 0,
        viewportRows: Int = 0,
    ) {
        session.requestRender(scrollbackOffset, viewportRows)
        runCurrent()
    }

    private fun TestScope.feed(
        connector: MockConnector,
        bytes: String,
        session: TerminalSession? = null,
    ) {
        connector.feedFromHost(bytes.encodeToByteArray())
        if (session != null) session.requestRender(0)
        runCurrent()
    }

    @Test
    fun `resize sequence advances only for applied grid changes including startup geometry`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val connector = MockConnector()
            TerminalSession
                .create(
                    TerminalBuffers.create(10, 3),
                    connector,
                    workerDispatcher = dispatcher,
                    ioDispatcher = dispatcher,
                    cleanupDispatcher = dispatcher,
                ).use { session ->
                    // Startup geometry applies a real 10x3 -> 13x5 grid change.
                    session.start(13, 5)
                    val started = session.liveMeta()
                    assertEquals(13, started.columns)
                    assertEquals(5, started.rows)
                    assertEquals(13, started.terminalColumns)
                    assertEquals(5, started.terminalRows)
                    assertEquals(1L, started.resizeSequence)

                    // Pixel-only updates and same-grid requests never advance the sequence.
                    assertTrue(session.tryUpdateViewportPixels(13, 5, 130, 65))
                    assertEquals(1L, session.liveMeta().resizeSequence)
                    session.tryResizeViewport(13, 5)
                    assertEquals(1L, session.liveMeta().resizeSequence)
                    session.tryResizeViewport(13, 5, 0, 130, 65)
                    assertEquals(1L, session.liveMeta().resizeSequence)
                    session.tryResizeViewport(13, 5)
                    assertEquals(1L, session.liveMeta().resizeSequence)

                    // A real grid change advances exactly once.
                    session.tryResizeViewport(20, 6)
                    val resized = session.liveMeta()
                    assertEquals(20, resized.terminalColumns)
                    assertEquals(6, resized.terminalRows)
                    assertEquals(2L, resized.resizeSequence)
                    assertTrue(session.tryUpdateViewportPixels(20, 6, 200, 60))
                    assertEquals(2L, session.liveMeta().resizeSequence)
                    session.tryResizeViewport(20, 6)
                    assertEquals(2L, session.liveMeta().resizeSequence)
                }
        }

    @Test
    fun `core grid change advances sequence even when connector resize fails`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val recorded = MockConnector()
            val connector =
                object : TerminalConnector by recorded {
                    override fun resize(
                        columns: Int,
                        rows: Int,
                    ) {
                        recorded.resize(columns, rows)
                        if (columns == 25) throw IllegalStateException("connector resize failed")
                    }
                }
            TerminalSession
                .create(
                    TerminalBuffers.create(10, 3),
                    connector,
                    workerDispatcher = dispatcher,
                    ioDispatcher = dispatcher,
                    cleanupDispatcher = dispatcher,
                ).use { session ->
                    session.start()
                    assertEquals(0L, session.liveMeta().resizeSequence)
                    assertThrows(IllegalStateException::class.java) {
                        session.tryResizeViewport(25, 7)
                    }
                    val applied = session.liveMeta()
                    assertEquals(25, applied.terminalColumns)
                    assertEquals(7, applied.terminalRows)
                    assertEquals(1L, applied.resizeSequence, "applied core grid change advances the sequence")
                    // The failed connector attempt did not report a second resize later.
                    assertEquals(1L, session.liveMeta().resizeSequence)
                }
        }

    @Test
    fun `live and published snapshots carry identical resize metadata including sync output boundary`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val connector = MockConnector()
            TerminalSession
                .create(
                    TerminalBuffers.create(20, 4),
                    connector,
                    workerDispatcher = dispatcher,
                    ioDispatcher = dispatcher,
                    cleanupDispatcher = dispatcher,
                ).use { session ->
                    session.start()
                    feed(connector, "\u001b[?1049h")
                    publish(session)
                    val altPhase = session.liveMeta().bufferPhase
                    assertTrue(altPhase > 1L)
                    assertEquals(TerminalRenderBufferKind.ALTERNATE, session.liveMeta().activeBuffer)
                    assertFalse(session.liveMeta().resizeCleared)
                    assertEquals(0L, session.liveMeta().resizeSequence)
                    assertEquals(session.liveMeta(), session.publishedMeta())

                    // Enter synchronized output, resize while it is active: publication is deferred.
                    feed(connector, "\u001b[?2026h")
                    session.tryResizeViewport(24, 5)
                    runCurrent()
                    assertEquals(20, session.publishedMeta()?.terminalColumns)
                    val liveWhileSync = session.liveMeta()
                    assertEquals(24, liveWhileSync.terminalColumns)
                    assertEquals(5, liveWhileSync.terminalRows)
                    assertEquals(1L, liveWhileSync.resizeSequence)
                    assertEquals(altPhase, liveWhileSync.bufferPhase)
                    assertTrue(liveWhileSync.resizeCleared)

                    // Closing sync output with no content write publishes the marker and grid together.
                    feed(connector, "\u001b[?2026l")
                    val publishedAfterSync = checkNotNull(session.publishedMeta())
                    assertTrue(publishedAfterSync.resizeCleared, "only the sync flag changed")
                    assertEquals(1L, publishedAfterSync.resizeSequence)
                    assertEquals(24, publishedAfterSync.terminalColumns)
                    assertEquals(5, publishedAfterSync.terminalRows)
                    assertEquals(altPhase, publishedAfterSync.bufferPhase)
                    assertEquals(session.liveMeta(), publishedAfterSync)

                    // An empty synchronized transaction also preserves the marker.
                    feed(connector, "\u001b[?2026h\u001b[?2026l", session)
                    assertTrue(checkNotNull(session.publishedMeta()).resizeCleared)

                    // Content and marker become visible in one publication when sync ends.
                    feed(connector, "\u001b[?2026hX", session)
                    assertTrue(checkNotNull(session.publishedMeta()).resizeCleared, "sync start delays content too")
                    feed(connector, "\u001b[?2026l")
                    val withContent = checkNotNull(session.publishedMeta())
                    assertFalse(withContent.resizeCleared)
                    assertEquals('X'.code, session.readPublishedFrame { it.codeWords[0] })
                    assertEquals(session.liveMeta(), withContent)
                }
        }

    @Test
    fun `published and live metadata agree with overscan rows and absolute-range reads`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val connector = MockConnector()
            TerminalSession
                .create(
                    TerminalBuffers.create(10, 3),
                    connector,
                    workerDispatcher = dispatcher,
                    ioDispatcher = dispatcher,
                    cleanupDispatcher = dispatcher,
                ).use { session ->
                    session.start()
                    feed(connector, "L1\r\nL2\r\nL3\r\nL4\r\nL5\r\n", session)
                    publish(session, scrollbackOffset = 2, viewportRows = 5)
                    val published = checkNotNull(session.publishedMeta())
                    val live = session.liveMeta(scrollbackOffset = 2, viewportRows = 5)
                    assertEquals(3, published.terminalRows)
                    assertEquals(5, published.rows, "requested overscan rows are exposed separately")
                    assertEquals(3, live.terminalRows)
                    assertEquals(5, live.rows)
                    assertEquals(published, live)
                    assertEquals(0L, published.resizeSequence)
                    assertEquals(TerminalRenderBufferKind.PRIMARY, published.activeBuffer)
                    assertFalse(published.resizeCleared)

                    var absolute: FrameMeta? = null
                    session.readRenderFrameForAbsoluteRange(0L, 0L) { frame ->
                        absolute = frame.toMeta()
                    }
                    val range = checkNotNull(absolute)
                    assertEquals(session.liveMeta().resizeSequence, range.resizeSequence)
                    assertEquals(session.liveMeta().bufferPhase, range.bufferPhase)
                    assertEquals(3, range.terminalRows)
                }
        }

    @Test
    fun `same-batch alternate exit and reentry ends the hold with a new phase`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val connector = MockConnector()
            TerminalSession
                .create(
                    TerminalBuffers.create(20, 4),
                    connector,
                    workerDispatcher = dispatcher,
                    ioDispatcher = dispatcher,
                    cleanupDispatcher = dispatcher,
                ).use { session ->
                    session.start()
                    feed(connector, "\u001b[?1049h")
                    val firstAltPhase = session.liveMeta().bufferPhase
                    session.tryResizeViewport(24, 5)
                    assertTrue(session.liveMeta().resizeCleared)
                    assertEquals(1L, session.liveMeta().resizeSequence)

                    // Exit and re-enter alternate in one burst; ALTERNATE alone would look unchanged.
                    feed(connector, "\u001b[?1049l\u001b[?1049h", session)
                    val afterBurst = session.liveMeta()
                    assertEquals(TerminalRenderBufferKind.ALTERNATE, afterBurst.activeBuffer)
                    assertNotEquals(firstAltPhase, afterBurst.bufferPhase)
                    assertFalse(afterBurst.resizeCleared, "a real buffer switch ends the old hold")
                    assertEquals(afterBurst, session.publishedMeta())

                    // 1048 saves/restores only the cursor and preserves provenance.
                    session.tryResizeViewport(26, 5)
                    assertTrue(session.liveMeta().resizeCleared)
                    val phaseBefore = session.liveMeta().bufferPhase
                    feed(connector, "\u001b[?1048h\u001b[?1048l", session)
                    val afterCursorSave = session.liveMeta()
                    assertTrue(afterCursorSave.resizeCleared, "1048 must not clear resize provenance")
                    assertEquals(phaseBefore, afterCursorSave.bufferPhase)
                    assertEquals(2L, afterCursorSave.resizeSequence)
                    assertEquals(afterCursorSave, session.publishedMeta())
                }
        }

    @Test
    fun `session clearBuffer clears the alternate resize marker in published frames`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val connector = MockConnector()
            TerminalSession
                .create(
                    TerminalBuffers.create(20, 4),
                    connector,
                    workerDispatcher = dispatcher,
                    ioDispatcher = dispatcher,
                    cleanupDispatcher = dispatcher,
                ).use { session ->
                    session.start()
                    feed(connector, "\u001b[?1049h")
                    session.tryResizeViewport(24, 5)
                    assertTrue(session.liveMeta().resizeCleared)
                    assertTrue(session.clearBuffer())
                    assertFalse(session.liveMeta().resizeCleared)
                    publish(session)
                    val published = checkNotNull(session.publishedMeta())
                    assertFalse(published.resizeCleared)
                    assertEquals(session.liveMeta(), published)
                }
        }
}
