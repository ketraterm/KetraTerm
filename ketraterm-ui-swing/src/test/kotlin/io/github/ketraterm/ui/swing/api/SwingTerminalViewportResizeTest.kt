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
package io.github.ketraterm.ui.swing.api

import io.github.ketraterm.core.TerminalBuffers
import io.github.ketraterm.host.HostPolicy
import io.github.ketraterm.render.api.TerminalRenderAttrs
import io.github.ketraterm.render.api.TerminalRenderBufferKind
import io.github.ketraterm.render.api.TerminalRenderCellFlags
import io.github.ketraterm.render.api.TerminalRenderColorKind
import io.github.ketraterm.render.api.TerminalRenderCursor
import io.github.ketraterm.render.api.TerminalRenderCursorShape
import io.github.ketraterm.render.api.TerminalRenderExtraAttrs
import io.github.ketraterm.render.api.TerminalRenderFrame
import io.github.ketraterm.render.api.TerminalRenderUnderline
import io.github.ketraterm.render.cache.TerminalRenderCache
import io.github.ketraterm.session.TerminalSession
import io.github.ketraterm.session.TerminalSessionState
import io.github.ketraterm.transport.TerminalConnector
import io.github.ketraterm.transport.TerminalConnectorListener
import io.github.ketraterm.ui.swing.ViewportResizeClock
import io.github.ketraterm.ui.swing.ViewportResizeScheduledHandle
import io.github.ketraterm.ui.swing.ViewportResizeScheduler
import io.github.ketraterm.ui.swing.hasRetainableVisibleContent
import io.github.ketraterm.ui.swing.settings.SwingPadding
import io.github.ketraterm.ui.swing.settings.SwingSettings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.StandardTestDispatcher
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import java.awt.event.ComponentEvent
import java.awt.image.BufferedImage
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

class SwingTerminalViewportResizeTest {
    private class FakeClock(var now: Long = 0L) : ViewportResizeClock {
        override fun nowMillis(): Long = now
    }

    private class FakeScheduler(
        private val clock: FakeClock,
    ) : ViewportResizeScheduler {
        class Event(val due: Long, val delayMillis: Long, val action: Runnable) {
            @Volatile var cancelled: Boolean = false
        }

        private val events = ArrayList<Event>()

        override fun schedule(
            delayMillis: Long,
            action: Runnable,
        ): ViewportResizeScheduledHandle {
            val event = synchronized(events) { Event(clock.now + delayMillis, delayMillis, action).also { events += it } }
            return ViewportResizeScheduledHandle { event.cancelled = true }
        }

        fun events(): List<Event> = synchronized(events) { events.toList() }

        fun liveEvents(): List<Event> = synchronized(events) { events.filter { !it.cancelled } }

        fun nextDue(): Long? = liveEvents().minOfOrNull { it.due }

        fun fireNext() {
            val event = synchronized(events) { events.filter { !it.cancelled }.minByOrNull { it.due } } ?: return
            assertTrue(event.due <= clock.now, "event not due: ${event.due} > ${clock.now}")
            event.cancelled = true
            event.action.run()
        }
    }

    private class FakeConnector : TerminalConnector {
        val resizes = mutableListOf<Pair<Int, Int>>()
        var resizeAttempts = 0
        var failOnResize: ((Int, Int) -> Boolean)? = null
        var holdResize: Pair<CountDownLatch, CountDownLatch>? = null

        override fun start(listener: TerminalConnectorListener) = Unit

        override fun resize(
            columns: Int,
            rows: Int,
        ) {
            resizeAttempts++
            holdResize?.let { (entered, release) ->
                entered.countDown()
                check(release.await(10, TimeUnit.SECONDS)) { "resize gate not released" }
            }
            if (failOnResize?.invoke(columns, rows) == true) {
                throw IllegalStateException("resize failed at ${columns}x$rows")
            }
            resizes += columns to rows
        }

        override fun write(
            bytes: ByteArray,
            offset: Int,
            length: Int,
        ) = Unit

        override fun close() = Unit
    }

    private inner class Fixture(
        initialColumns: Int = 10,
        initialRows: Int = 2,
        settingsProvider: (() -> SwingSettings)? = null,
    ) : AutoCloseable {
        val clock = FakeClock()
        val scheduler = FakeScheduler(clock)
        val dispatcher = StandardTestDispatcher()
        val connector = FakeConnector()
        val uiTasks = ConcurrentLinkedQueue<Runnable>()
        val session =
            TerminalSession
                .create(
                    TerminalBuffers.create(initialColumns, initialRows, maxHistory = 100),
                    connector,
                    workerDispatcher = dispatcher,
                    ioDispatcher = dispatcher,
                    cleanupDispatcher = dispatcher,
                ).also {
                    it.start(initialColumns, initialRows)
                    connector.resizes.clear()
                    connector.resizeAttempts = 0
                }
        val view =
            edtCall {
                SwingTerminal(
                    settingsProvider ?: { settings() },
                    SwingHostServices.create {
                        it.uiDispatcher = TerminalUiDispatcher { task -> uiTasks.add(task) }
                        it.scrollbarOverlayEnabled = false
                    },
                    searchDispatcher = dispatcher,
                    hyperlinkDispatcher = dispatcher,
                    suggestionDispatcher = dispatcher,
                    mutationDispatcher = dispatcher,
                ).also {
                    it.size = it.preferredGridSize(initialColumns, initialRows)
                    it.setViewportResizeTimingHooks(
                        ViewportResizeClock { clock.nowMillis() },
                        ViewportResizeScheduler { delay, action -> scheduler.schedule(delay, action) },
                    )
                }
            }

        fun bind(target: TerminalSession = session): MutableList<Throwable?> {
            val completed = mutableListOf<Throwable?>()
            edtCall { view.bind(target) { completed += it } }
            return completed
        }

        fun replacementSession(
            columns: Int = 10,
            rows: Int = 3,
        ): TerminalSession {
            val replacementConnector = FakeConnector()
            return TerminalSession
                .create(
                    TerminalBuffers.create(columns, rows, maxHistory = 100),
                    replacementConnector,
                    workerDispatcher = dispatcher,
                    ioDispatcher = dispatcher,
                    cleanupDispatcher = dispatcher,
                ).also {
                    it.start(columns, rows)
                    replacementConnector.resizes.clear()
                }
        }

        fun flush() {
            edtCall {
                repeat(128) {
                    dispatcher.scheduler.runCurrent()
                    while (true) {
                        val task = uiTasks.poll() ?: break
                        task.run()
                    }
                }
            }
        }

        fun runUiTasks() {
            edtCall {
                while (true) {
                    val task = uiTasks.poll() ?: break
                    task.run()
                }
            }
        }

        fun resizeComponent(
            columns: Int,
            rows: Int,
        ) {
            edtCall {
                view.size = view.preferredGridSize(columns, rows)
                val event = ComponentEvent(view, ComponentEvent.COMPONENT_RESIZED)
                view.componentListeners.forEach { it.componentResized(event) }
            }
        }

        fun fireDeadline() {
            edtCall { scheduler.fireNext() }
        }

        fun feed(bytes: ByteArray) {
            session.onBytes(bytes, 0, bytes.size)
            session.requestRender(0)
        }

        fun feed(text: String) = feed(text.encodeToByteArray())

        fun readGrid(): Pair<Int, Int> {
            var cols = -1
            var rows = -1
            session.readRenderFrame {
                cols = it.terminalColumns
                rows = it.terminalRows
            }
            return cols to rows
        }

        override fun close() {
            edtCall { view.dispose() }
            flush()
            session.close()
            dispatcher.scheduler.runCurrent()
        }
    }

    private fun settings(): SwingSettings =
        SwingSettings.create {
            it.columns = 10
            it.rows = 2
            it.padding = SwingPadding(0, 0, 0, 0)
            it.alternateScreenPadding = SwingPadding(0, 0, 0, 0)
            it.shellIntegrationDecorationGutterWidth = 0
            it.cursorBlinkMillis = 0
            it.stickyCommandHeadersEnabled = false
        }

    @Test
    fun `component resized coalesces quiet and max deadlines and ignores sub-grid changes`() {
        Fixture().use { f ->
            val completed = f.bind()
            f.flush()
            assertEquals(listOf<Throwable?>(null), completed)
            f.connector.resizes.clear()
            // Target matches the existing 10x2 grid: initial binding acknowledges without resizing.
            assertTrue(f.connector.resizes.isEmpty())

            f.resizeComponent(12, 2)
            // Sub-grid changes (same target metadata) do not refresh the deadline.
            edtCall { f.view.size = java.awt.Dimension(f.view.width + 1, f.view.height) }
            f.clock.now = 100L
            f.resizeComponent(13, 2)
            f.clock.now = 200L
            f.resizeComponent(14, 2)
            f.clock.now = 300L
            f.resizeComponent(14, 2) // identical target
            assertEquals(380L, f.scheduler.nextDue(), "quiet deadline anchored at last change 200 + 180")
            assertTrue(f.connector.resizes.isEmpty())
            f.clock.now = 379L
            assertEquals(0, f.connector.resizes.size)
            assertTrue(f.scheduler.nextDue() == 380L)
            f.clock.now = 380L
            f.fireDeadline()
            f.flush()
            assertEquals(listOf(14 to 2), f.connector.resizes)
            assertEquals(14 to 2, f.readGrid())
            assertEquals(0, f.view.outstandingViewportResizeRequestsForTest)

            // Continuous changes hit the fixed max deadline even while quiet keeps moving.
            val firstChange = f.clock.now
            f.resizeComponent(5, 2)
            for (step in 1..4) {
                f.clock.now = firstChange + step * 100L
                f.resizeComponent(5 + step, 2)
            }
            assertEquals(firstChange + 500L, f.scheduler.nextDue())
            f.clock.now = firstChange + 499L
            assertTrue(f.connector.resizes.size == 1)
            f.clock.now = firstChange + 500L
            f.fireDeadline()
            f.flush()
            // Only the latest target is submitted once.
            assertEquals(listOf(14 to 2, 9 to 2), f.connector.resizes)
            assertEquals(9 to 2, f.readGrid())
        }
    }

    @Test
    fun `zero size clears pending and reshowing reads real geometry`() {
        Fixture().use { f ->
            f.bind()
            f.flush()
            f.connector.resizes.clear()
            edtCall {
                f.view.setSize(0, 0)
                val event = ComponentEvent(f.view, ComponentEvent.COMPONENT_RESIZED)
                f.view.componentListeners.forEach { it.componentResized(event) }
            }
            assertNull(f.view.pendingViewportResizeTargetForTest)
            assertNull(f.scheduler.nextDue())
            f.clock.now = 1000L
            f.fireDeadline()
            f.flush()
            assertTrue(f.connector.resizes.isEmpty(), "0x0 must not submit a resize")
            f.resizeComponent(12, 3)
            assertEquals(1180L, f.scheduler.nextDue())
            f.clock.now = 1180L
            f.fireDeadline()
            f.flush()
            assertEquals(listOf(12 to 3), f.connector.resizes)
            assertEquals(12 to 3, f.readGrid())
        }
    }

    @Test
    fun `synchronous unbound zero and unchanged requests complete once without tokens`() {
        val unbound =
            edtCall {
                SwingTerminal({ settings() }, SwingHostServices.create { it.uiDispatcher = TerminalUiDispatcher { task -> task.run() } })
            }
        val unboundCallbacks = mutableListOf<Throwable?>()
        edtCall { unbound.resizeSessionToVisibleGrid { unboundCallbacks += it } }
        assertEquals(1, unboundCallbacks.size)
        assertInstanceOf(CancellationException::class.java, unboundCallbacks.single())
        assertEquals(0, unbound.outstandingViewportResizeRequestsForTest)
        edtCall { unbound.dispose() }

        Fixture().use { f ->
            edtCall { f.view.setSize(0, 0) }
            val bindCompleted = f.bind()
            f.flush()
            assertEquals(listOf<Throwable?>(null), bindCompleted)
            f.connector.resizes.clear()
            val zeroCallbacks = mutableListOf<Throwable?>()
            edtCall { f.view.resizeSessionToVisibleGrid { zeroCallbacks += it } }
            assertEquals(1, zeroCallbacks.size)
            assertInstanceOf(CancellationException::class.java, zeroCallbacks.single())
            assertEquals(0, f.view.outstandingViewportResizeRequestsForTest)
            assertTrue(f.connector.resizes.isEmpty())

            f.resizeComponent(10, 2)
            f.flush()
            f.connector.resizes.clear()
            val reloaded = mutableListOf<Throwable?>()
            edtCall { f.view.reloadSettings { reloaded += it } }
            f.flush()
            assertEquals(listOf<Throwable?>(null), reloaded)
            assertTrue(f.connector.resizes.isEmpty(), "unchanged geometry submits no resize")
            assertEquals(0, f.view.outstandingViewportResizeRequestsForTest)
        }
    }

    @Test
    fun `queue full rejection leaves no token and explicit retry resets recovery state`() {
        Fixture().use { f ->
            f.bind()
            f.flush()
            f.connector.resizes.clear()
            f.resizeComponent(12, 3)
            edtCall {
                repeat(64) { f.view.setHostPolicy(HostPolicy()) {} }
            }
            val callbacks = mutableListOf<Throwable?>()
            edtCall {
                f.view.size = f.view.preferredGridSize(12, 3)
                assertThrows(IllegalStateException::class.java) {
                    f.view.resizeSessionToVisibleGrid { callbacks += it }
                }
            }
            assertTrue(callbacks.isEmpty(), "propagated queue rejection must not complete twice")
            assertEquals(0, f.view.outstandingViewportResizeRequestsForTest)
            assertNotNull(f.scheduler.nextDue(), "rejection schedules one delayed attempt")
            f.flush()
            val retried = mutableListOf<Throwable?>()
            edtCall { f.view.resizeSessionToVisibleGrid { retried += it } }
            f.flush()
            assertEquals(listOf<Throwable?>(null), retried)
            assertEquals(listOf(12 to 3), f.connector.resizes)
            assertEquals(12 to 3, f.readGrid())
            assertEquals(0, f.view.outstandingViewportResizeRequestsForTest)
        }
    }

    @Test
    fun `submit stack synchronous supersede settles previous token once`() {
        Fixture().use { f ->
            f.bind()
            f.flush()
            f.connector.resizes.clear()
            val first = mutableListOf<Throwable?>()
            val second = mutableListOf<Throwable?>()
            edtCall {
                f.view.size = f.view.preferredGridSize(12, 3)
                f.view.resizeSessionToVisibleGrid { first += it }
                f.view.size = f.view.preferredGridSize(14, 4)
                f.view.resizeSessionToVisibleGrid { second += it }
                // Second submit superseded the first pending geometry synchronously.
                assertEquals(1, first.size)
                assertInstanceOf(CancellationException::class.java, first.single())
                assertEquals(0, second.size)
                assertEquals(1, f.view.outstandingViewportResizeRequestsForTest)
            }
            f.flush()
            assertEquals(listOf<Throwable?>(null), second)
            assertEquals(listOf(14 to 4), f.connector.resizes)
            assertEquals(14 to 4, f.readGrid())
            assertEquals(0, f.view.outstandingViewportResizeRequestsForTest)
        }
    }

    @Test
    fun `explicit success and failure re-evaluate a later automatic pending target`() {
        Fixture().use { f ->
            f.bind()
            f.flush()
            f.connector.resizes.clear()
            f.resizeComponent(12, 3)
            val explicit = mutableListOf<Throwable?>()
            edtCall {
                f.view.size = f.view.preferredGridSize(12, 3)
                // Settings reload uses the immediate non-forced geometry route; its completion
                // succeeds while a later bounds target becomes an automatic pending request.
                f.view.reloadSettings { explicit += it }
            }
            // Bounds change while the explicit geometry request is still queued.
            f.resizeComponent(14, 4)
            assertEquals(14, f.view.pendingViewportResizeTargetForTest?.columns)
            f.flush()
            assertEquals(listOf<Throwable?>(null), explicit)
            assertEquals(12 to 3, f.readGrid())
            f.clock.now = 180L
            f.fireDeadline()
            f.flush()
            assertEquals(listOf(12 to 3, 14 to 4), f.connector.resizes)
            assertEquals(14 to 4, f.readGrid())
            assertEquals(0, f.view.outstandingViewportResizeRequestsForTest)
        }
        Fixture().use { f ->
            f.connector.failOnResize = { cols, _ -> cols == 12 }
            f.bind()
            f.flush()
            f.connector.resizes.clear()
            f.resizeComponent(12, 3)
            val explicit = mutableListOf<Throwable?>()
            edtCall {
                f.view.size = f.view.preferredGridSize(12, 3)
                f.view.resizeSessionToVisibleGrid { explicit += it }
            }
            f.resizeComponent(14, 4)
            f.flush()
            assertEquals(1, explicit.size)
            assertInstanceOf(IllegalStateException::class.java, explicit.single())
            f.clock.now = 180L
            f.fireDeadline()
            f.flush()
            assertEquals(listOf(14 to 4), f.connector.resizes)
            assertEquals(14 to 4, f.readGrid())
            assertEquals(0, f.view.outstandingViewportResizeRequestsForTest)
        }
    }

    @Test
    fun `A to B to A in-flight failure keeps installed A and restores it once`() {
        Fixture().use { f ->
            f.bind()
            f.flush()
            assertTrue(f.view.installedViewportResizeTargetForTest != null)
            val initialInstalled = f.view.installedViewportResizeTargetForTest
            f.connector.resizes.clear()
            f.connector.resizeAttempts = 0
            f.connector.failOnResize = { cols, _ -> cols == 12 }
            f.resizeComponent(12, 3)
            f.clock.now = 180L
            f.fireDeadline()
            // B is now the single automatic in-flight request.
            assertEquals(0, f.view.pendingViewportResizeTargetForTest?.columns?.let { 1 } ?: 0)
            f.resizeComponent(10, 2) // return to A while B is in flight
            f.clock.now = 360L
            f.fireDeadline()
            f.flush()
            // B failed after changing core; A is restored exactly once.
            assertEquals(10 to 2, f.readGrid())
            assertEquals(initialInstalled, f.view.installedViewportResizeTargetForTest)
            assertEquals(listOf(10 to 2), f.connector.resizes)
            assertEquals(0, f.view.outstandingViewportResizeRequestsForTest)
            assertNull(f.view.pendingViewportResizeTargetForTest)
            // Only the B failure and A retry reached the connector.
            assertEquals(2, f.connector.resizeAttempts)
        }
    }

    @Test
    fun `isCurrent false skips install and releases the old token without polluting a rebound binding`() {
        Fixture().use { f ->
            f.bind()
            f.flush()
            f.connector.resizes.clear()
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            f.connector.holdResize = entered to release
            val oldCallback = mutableListOf<Throwable?>()
            edtCall {
                f.view.size = f.view.preferredGridSize(12, 3)
                f.view.resizeSessionToVisibleGrid { oldCallback += it }
            }
            val workerTask = FutureTask { f.dispatcher.scheduler.runCurrent() }
            thread(name = "t2-blocked-worker") { workerTask.run() }
            assertTrue(entered.await(10, TimeUnit.SECONDS))

            val replacement =
                TerminalSession
                    .create(
                        TerminalBuffers.create(10, 2, maxHistory = 10),
                        FakeConnector().also { it.resizes.clear() },
                        workerDispatcher = f.dispatcher,
                        ioDispatcher = f.dispatcher,
                        cleanupDispatcher = f.dispatcher,
                    ).also { it.start(10, 2) }
            val newCallback = mutableListOf<Throwable?>()
            try {
                edtCall {
                    f.view.bind(replacement) { newCallback += it }
                }
                release.countDown()
                workerTask.get(10, TimeUnit.SECONDS)
                f.runUiTasks()
                f.flush()
                assertEquals(1, oldCallback.size)
                assertInstanceOf(CancellationException::class.java, oldCallback.single())
                assertFalse(oldCallback.single() == null)
                assertEquals(listOf<Throwable?>(null), newCallback)
                assertEquals(12 to 3, f.readGrid())
                replacement.readRenderFrame {
                    assertEquals(12, it.terminalColumns)
                    assertEquals(3, it.terminalRows)
                }
                assertTrue(replacement.isClosed.not() && f.session.isClosed.not())
                assertEquals(0, f.view.outstandingViewportResizeRequestsForTest)
                assertEquals(12, f.view.installedViewportResizeTargetForTest?.columns)
            } finally {
                release.countDown()
                replacement.close()
            }
        }
    }

    @Test
    fun `initial binding acknowledges an existing 80x24 grid without sequence growth`() {
        Fixture(80, 24).use { f ->
            edtCall { f.view.size = f.view.preferredGridSize(80, 24) }
            val completed = f.bind()
            f.flush()
            assertEquals(listOf<Throwable?>(null), completed)
            assertTrue(f.connector.resizes.isEmpty(), "matching existing grid needs no resize")
            var sequence = -1L
            f.session.readRenderFrame {
                assertEquals(80, it.terminalColumns)
                assertEquals(24, it.terminalRows)
                sequence = it.resizeSequence
            }
            assertEquals(0L, sequence)
            assertTrue(f.view.renderCacheForTest.hasFrame)
            assertEquals(80, f.view.renderCacheForTest.terminalColumns)
            assertEquals(24, f.view.renderCacheForTest.terminalRows)
            assertEquals(80, f.view.installedViewportResizeTargetForTest?.columns)
            assertEquals(0, f.view.outstandingViewportResizeRequestsForTest)
        }
    }

    @Test
    fun `initial different target suppresses stale startup frame and installs matching frame`() {
        Fixture(10, 2).use { f ->
            // Publish the 10x2 startup frame before binding so it is available to the host.
            edtCall { f.dispatcher.scheduler.runCurrent() }
            edtCall { f.view.size = f.view.preferredGridSize(16, 4) }
            val completed = f.bind()
            // Startup 10x2 publication is mismatched with the initial target 16x4 and must be suppressed.
            edtCall { f.view.refreshRenderCacheForTest(live = false) }
            assertFalse(f.view.renderCacheForTest.hasFrame)
            f.flush()
            assertEquals(listOf<Throwable?>(null), completed)
            assertEquals(listOf(16 to 4), f.connector.resizes)
            assertEquals(16 to 4, f.readGrid())
            assertTrue(f.view.renderCacheForTest.hasFrame)
            assertEquals(16, f.view.renderCacheForTest.terminalColumns)
            assertEquals(4, f.view.renderCacheForTest.terminalRows)
            assertEquals(16, f.view.installedViewportResizeTargetForTest?.columns)
            assertEquals(0, f.view.outstandingViewportResizeRequestsForTest)
        }
    }

    @Test
    fun `initial pending takes only the latest target and does not enqueue intermediate sizes`() {
        Fixture(10, 2).use { f ->
            edtCall { f.view.size = f.view.preferredGridSize(12, 3) }
            val completed = f.bind()
            f.resizeComponent(14, 4)
            f.resizeComponent(16, 5)
            f.resizeComponent(14, 4)
            f.flush()
            assertEquals(listOf(12 to 3, 14 to 4), f.connector.resizes)
            assertEquals(14 to 4, f.readGrid())
            assertEquals(listOf<Throwable?>(null), completed)
            assertEquals(0, f.view.outstandingViewportResizeRequestsForTest)
            assertEquals(14, f.view.installedViewportResizeTargetForTest?.columns)
        }
        Fixture(10, 2).use { f ->
            edtCall { f.view.size = f.view.preferredGridSize(12, 3) }
            val completed = f.bind()
            // Change away and back to the in-flight target before the request completes.
            f.resizeComponent(14, 4)
            f.resizeComponent(12, 3)
            f.flush()
            assertEquals(listOf(12 to 3), f.connector.resizes)
            assertEquals(12 to 3, f.readGrid())
            assertEquals(listOf<Throwable?>(null), completed)
            assertEquals(0, f.view.outstandingViewportResizeRequestsForTest)
        }
    }

    @Test
    fun `initial failure reads the real session grid and cancellation reports once`() {
        Fixture(10, 2).use { f ->
            f.connector.failOnResize = { cols, _ -> cols == 12 }
            edtCall { f.view.size = f.view.preferredGridSize(12, 3) }
            val completed = f.bind()
            f.flush()
            assertEquals(1, completed.size)
            assertInstanceOf(IllegalStateException::class.java, completed.single())
            assertEquals(12 to 3, f.readGrid(), "core grid changed before connector failure")
            assertNull(f.scheduler.nextDue(), "matching actual grid terminates retry scheduling")
            assertEquals(12, f.view.installedViewportResizeTargetForTest?.columns)
            assertEquals(0, f.view.outstandingViewportResizeRequestsForTest)
            assertEquals(1, f.connector.resizeAttempts)
        }
        Fixture(10, 2).use { f ->
            edtCall { f.view.size = f.view.preferredGridSize(12, 3) }
            val completed = f.bind()
            edtCall { f.view.dispose() }
            f.flush()
            assertEquals(1, completed.size)
            assertInstanceOf(CancellationException::class.java, completed.single())
            assertEquals(0, f.connector.resizeAttempts)
            assertEquals(10 to 2, f.readGrid())
            assertNull(f.scheduler.nextDue())
        }
    }

    @Test
    fun `initial zero size waits for positive size without requesting or suppressing forever`() {
        Fixture(10, 2).use { f ->
            edtCall { f.view.setSize(0, 0) }
            val completed = f.bind()
            f.flush()
            assertEquals(listOf<Throwable?>(null), completed)
            assertTrue(f.connector.resizes.isEmpty())
            assertEquals(0, f.view.outstandingViewportResizeRequestsForTest)
            assertNull(f.scheduler.nextDue())
            f.resizeComponent(12, 3)
            f.flush()
            assertEquals(listOf(12 to 3), f.connector.resizes)
            assertEquals(12 to 3, f.readGrid())
            assertEquals(12, f.view.installedViewportResizeTargetForTest?.columns)
        }
    }

    @Test
    fun `rebinding invalidates the old deadline and old operations only clean themselves`() {
        Fixture(10, 2).use { f ->
            f.bind()
            f.flush()
            f.resizeComponent(12, 3)
            val stale = f.scheduler.liveEvents().single()
            assertEquals(180L, stale.due)
            edtCall { f.view.unbind() }
            assertTrue(f.scheduler.liveEvents().isEmpty())
            val replacementConnector = FakeConnector()
            val replacement =
                TerminalSession
                    .create(
                        TerminalBuffers.create(10, 2, maxHistory = 10),
                        replacementConnector,
                        workerDispatcher = f.dispatcher,
                        ioDispatcher = f.dispatcher,
                        cleanupDispatcher = f.dispatcher,
                    ).also {
                        it.start(10, 2)
                        replacementConnector.resizes.clear()
                    }
            try {
                val completed = mutableListOf<Throwable?>()
                edtCall { f.view.bind(replacement) { completed += it } }
                // Fire the stale scheduling identity after same-binding reattach/rebind.
                edtCall { stale.action.run() }
                f.flush()
                assertEquals(listOf<Throwable?>(null), completed)
                assertEquals(listOf(12 to 3), replacementConnector.resizes)
                assertEquals(10 to 2, f.readGrid(), "old session stays unmodified")
                replacement.readRenderFrame {
                    assertEquals(12, it.terminalColumns)
                    assertEquals(3, it.terminalRows)
                }
                assertEquals(0, f.view.outstandingViewportResizeRequestsForTest)
            } finally {
                replacement.close()
            }
        }
    }

    @Test
    fun `anchor retry continuation preserves a newer pending target`() {
        Fixture().use { f ->
            repeat(8) { f.feed("row-$it\r\n") }
            f.bind()
            f.flush()
            f.connector.resizes.clear()
            f.connector.resizeAttempts = 0
            val scrollHistory = f.view.viewportState().historySize
            assertTrue(scrollHistory > 0)
            edtCall { f.view.scrollFromScrollbar(4, true) }
            val completed = mutableListOf<Throwable?>()
            edtCall {
                f.view.size = f.view.preferredGridSize(12, 3)
                f.view.resizeSessionToVisibleGrid { completed += it }
            }
            // Run only worker admission/apply; the EDT installation remains queued.
            val task = FutureTask { f.dispatcher.scheduler.runCurrent() }
            thread(name = "t2-anchor-worker") { task.run() }
            task.get(10, TimeUnit.SECONDS)
            // Scroll again before the queued installation transfers completion to the anchor retry.
            edtCall { f.view.scrollFromScrollbar(2, true) }
            // Run the queued parent installation (which submits the anchor continuation child).
            f.runUiTasks()
            // The child is now accepted/queued; update bounds to create a newer automatic pending target.
            f.resizeComponent(16, 5)
            assertEquals(16, f.view.pendingViewportResizeTargetForTest?.columns)
            assertEquals(1, f.view.outstandingViewportResizeRequestsForTest)
            f.flush()
            // Child installed 12x3 and released the original token; the newer 16x5 pending target survives.
            assertEquals(12 to 3, f.readGrid())
            assertEquals(1, completed.size)
            assertInstanceOf(CancellationException::class.java, completed.single())
            assertEquals(16, f.view.pendingViewportResizeTargetForTest?.columns)
            assertEquals(0, f.view.outstandingViewportResizeRequestsForTest)
            f.clock.now = 180L
            f.fireDeadline()
            f.flush()
            assertEquals(listOf(12 to 3, 16 to 5), f.connector.resizes)
            assertEquals(16 to 5, f.readGrid())
            assertEquals(0, f.view.outstandingViewportResizeRequestsForTest)
        }
    }

    @Test
    fun `resize temporary empty alternate frame is rejected and legal clears install`() {
        Fixture(10, 3).use { f ->
            edtCall { f.view.size = f.view.preferredGridSize(10, 3) }
            val completed = f.bind()
            f.flush()
            assertEquals(listOf<Throwable?>(null), completed)
            f.connector.resizes.clear()
            f.feed("\u001B[?1049hALT-A")
            f.flush()
            assertTrue(f.view.renderCacheForTest.activeBuffer == io.github.ketraterm.render.api.TerminalRenderBufferKind.ALTERNATE)
            assertTrue(f.view.renderCacheForTest.hasRetainableVisibleContent())
            val oldPhase = f.view.renderCacheForTest.bufferPhase

            // Resize the alternate buffer: core clears storage with resizeCleared=true and publishes empty frames.
            f.resizeComponent(12, 3)
            f.clock.now = 180L
            f.fireDeadline()
            f.flush()
            assertEquals(listOf(12 to 3), f.connector.resizes)
            assertEquals(12 to 3, f.readGrid())
            // Matching reset frame is rejected; old visible content remains installed.
            assertEquals(10, f.view.renderCacheForTest.terminalColumns)
            assertEquals(3, f.view.renderCacheForTest.terminalRows)
            assertTrue(f.view.renderCacheForTest.hasRetainableVisibleContent())
            assertTrue(f.view.usesStaleAltResizePaintingForTest())
            assertFalse(f.view.renderCacheForTest.resizeCleared)
            assertTrue(f.view.altResizeEmptyHoldActiveForTest)
            assertEquals(780L, f.view.altResizeEmptyHoldDeadlineForTest, "600ms from first rejected empty candidate")

            // Republishing an empty candidate before the cap keeps the same deadline and old frame.
            f.clock.now = 250L
            edtCall { f.session.requestRender(0) }
            f.flush()
            assertTrue(f.view.renderCacheForTest.hasRetainableVisibleContent())
            assertEquals(10, f.view.renderCacheForTest.terminalColumns)
            assertTrue(f.view.usesStaleAltResizePaintingForTest())
            assertEquals(780L, f.view.altResizeEmptyHoldDeadlineForTest, "repeated empty candidates do not reset the hold")

            // Continuous resize before the cap also keeps the hold and its original deadline.
            f.resizeComponent(14, 3)
            f.clock.now = 430L
            f.fireDeadline()
            f.flush()
            assertEquals(14 to 3, f.readGrid())
            assertEquals(10, f.view.renderCacheForTest.terminalColumns)
            assertTrue(f.view.renderCacheForTest.hasRetainableVisibleContent())
            assertEquals(780L, f.view.altResizeEmptyHoldDeadlineForTest, "continued resize does not reset the hold")

            // Application content clears resizeCleared and installs normally before the cap.
            f.feed("CONTENT-B")
            f.flush()
            assertFalse(f.view.renderCacheForTest.activeBuffer == io.github.ketraterm.render.api.TerminalRenderBufferKind.PRIMARY)
            assertEquals(14, f.view.renderCacheForTest.terminalColumns)
            assertEquals(3, f.view.renderCacheForTest.terminalRows)
            assertTrue(f.view.renderCacheForTest.hasRetainableVisibleContent())
            assertFalse(f.view.usesStaleAltResizePaintingForTest())
            assertFalse(f.view.renderCacheForTest.resizeCleared)
            assertFalse(f.view.altResizeEmptyHoldActiveForTest)
            assertEquals(oldPhase, f.view.renderCacheForTest.bufferPhase)

            // Explicit application clear is legal and must install as a normal empty screen immediately.
            f.feed("\u001B[2J")
            f.flush()
            assertTrue(f.view.renderCacheForTest.hasFrame)
            assertFalse(f.view.renderCacheForTest.hasRetainableVisibleContent())
            assertFalse(f.view.renderCacheForTest.resizeCleared)
            assertFalse(f.view.usesStaleAltResizePaintingForTest())
            assertFalse(f.view.altResizeEmptyHoldActiveForTest)
            assertEquals(14, f.view.renderCacheForTest.terminalColumns)
        }
    }

    @Test
    fun `decorated blank space frame survives resize temporary empty candidate`() {
        Fixture(10, 3).use { f ->
            edtCall { f.view.size = f.view.preferredGridSize(10, 3) }
            f.bind()
            f.flush()
            f.connector.resizes.clear()
            // Only underlined/struck default-background ASCII spaces; they still paint visible lines.
            f.feed("\u001B[?1049h\u001B[4m \u001B[24m\u001B[9m \u001B[0m")
            f.flush()
            assertTrue(f.view.renderCacheForTest.activeBuffer == io.github.ketraterm.render.api.TerminalRenderBufferKind.ALTERNATE)
            assertTrue(f.view.renderCacheForTest.hasRetainableVisibleContent())
            f.resizeComponent(12, 3)
            f.clock.now = 180L
            f.fireDeadline()
            f.flush()
            assertEquals(12 to 3, f.readGrid())
            assertEquals(10, f.view.renderCacheForTest.terminalColumns)
            assertEquals(3, f.view.renderCacheForTest.terminalRows)
            assertTrue(f.view.renderCacheForTest.hasRetainableVisibleContent())
            assertTrue(f.view.usesStaleAltResizePaintingForTest())
            assertFalse(f.view.renderCacheForTest.resizeCleared)
        }
    }

    @Test
    fun `blank non ASCII whitespace frame does not hold a resize temporary empty candidate`() {
        Fixture(10, 3).use { f ->
            edtCall { f.view.size = f.view.preferredGridSize(10, 3) }
            f.bind()
            f.flush()
            f.connector.resizes.clear()
            // Ideographic space is visually blank with default attributes.
            f.feed("\u001B[?1049h\u3000")
            f.flush()
            assertTrue(f.view.renderCacheForTest.hasFrame)
            assertFalse(f.view.renderCacheForTest.hasRetainableVisibleContent())
            f.resizeComponent(12, 3)
            f.clock.now = 180L
            f.fireDeadline()
            f.flush()
            assertEquals(12 to 3, f.readGrid())
            assertEquals(12, f.view.renderCacheForTest.terminalColumns)
            assertEquals(3, f.view.renderCacheForTest.terminalRows)
            assertFalse(f.view.renderCacheForTest.hasRetainableVisibleContent())
            assertFalse(f.view.usesStaleAltResizePaintingForTest())
        }
    }

    @Test
    fun `live and published frames share rejection and synchronized output empty marker handling`() {
        Fixture(10, 3).use { f ->
            edtCall { f.view.size = f.view.preferredGridSize(10, 3) }
            f.bind()
            f.flush()
            f.connector.resizes.clear()
            f.feed("\u001B[?1049hALT-A")
            f.flush()
            assertTrue(f.view.renderCacheForTest.hasRetainableVisibleContent())

            // Synchronized output defers publication while the live snapshot shows resizeCleared.
            f.feed("\u001B[?2026h")
            f.flush()
            f.resizeComponent(12, 3)
            f.clock.now = 180L
            f.fireDeadline()
            f.flush()
            assertEquals(12 to 3, f.readGrid())
            // Published frame is still the pre-resize content; live candidate is an empty resize frame.
            edtCall { f.view.refreshRenderCacheForTest(live = true) }
            assertEquals(10, f.view.renderCacheForTest.terminalColumns)
            assertTrue(f.view.renderCacheForTest.hasRetainableVisibleContent())
            assertTrue(f.view.usesStaleAltResizePaintingForTest())
            edtCall { f.view.refreshRenderCacheForTest(live = false) }
            assertTrue(f.view.renderCacheForTest.hasRetainableVisibleContent())

            // Closing synchronized output publishes the marker-only frame, still rejected.
            f.feed("\u001B[?2026l")
            f.flush()
            assertEquals(10, f.view.renderCacheForTest.terminalColumns)
            assertTrue(f.view.renderCacheForTest.hasRetainableVisibleContent())
            assertTrue(f.view.usesStaleAltResizePaintingForTest())

            // Application output installs at the new geometry.
            f.feed("CONTENT-C")
            f.flush()
            assertEquals(12, f.view.renderCacheForTest.terminalColumns)
            assertTrue(f.view.renderCacheForTest.hasRetainableVisibleContent())
            assertFalse(f.view.usesStaleAltResizePaintingForTest())
        }
    }

    @Test
    fun `alternate buffer exit and reentry advances phase and ends the stale hold`() {
        Fixture(10, 3).use { f ->
            edtCall { f.view.size = f.view.preferredGridSize(10, 3) }
            f.bind()
            f.flush()
            f.connector.resizes.clear()
            f.feed("\u001B[?1049hALT-X")
            f.flush()
            val firstPhase = f.view.renderCacheForTest.bufferPhase
            f.resizeComponent(12, 3)
            f.clock.now = 180L
            f.fireDeadline()
            f.flush()
            assertTrue(f.view.usesStaleAltResizePaintingForTest())
            // Exit and re-enter the alternate screen: same enum, new continuous phase.
            f.feed("\u001B[?1049l")
            f.flush()
            f.feed("\u001B[?1049h")
            f.flush()
            assertTrue(f.view.renderCacheForTest.activeBuffer == io.github.ketraterm.render.api.TerminalRenderBufferKind.ALTERNATE)
            assertNotEquals(firstPhase, f.view.renderCacheForTest.bufferPhase)
            assertFalse(f.view.usesStaleAltResizePaintingForTest())
            assertEquals(12, f.view.renderCacheForTest.terminalColumns)
        }
    }

    @Test
    fun `alt resize empty predicate requires resize evidence and ignores overscan rows`() {
        Fixture(10, 3).use { f ->
            edtCall { f.view.size = f.view.preferredGridSize(10, 3) }
            f.bind()
            f.flush()
            f.connector.resizes.clear()
            f.feed("\u001B[?1049hALT-A")
            f.flush()
            val current = f.view.renderCacheForTest
            val phase = current.bufferPhase
            val sequence = current.resizeSequence
            assertTrue(current.hasRetainableVisibleContent())
            val sameGridClear = emptyAltFrameCache(10, 3, sequence, cleared = false, phase = phase)
            assertFalse(f.view.shouldRejectAltResizeEmptyCandidateForTest(sameGridClear))
            val newerSequence = emptyAltFrameCache(10, 3, sequence + 1, cleared = false, phase = phase)
            assertTrue(f.view.shouldRejectAltResizeEmptyCandidateForTest(newerSequence))
            val changedGrid = emptyAltFrameCache(12, 3, sequence, cleared = false, phase = phase)
            assertTrue(f.view.shouldRejectAltResizeEmptyCandidateForTest(changedGrid))
            val cleared = emptyAltFrameCache(10, 3, sequence, cleared = true, phase = phase)
            assertTrue(f.view.shouldRejectAltResizeEmptyCandidateForTest(cleared))
            val sparseNewSequence =
                emptyAltFrameCache(10, 3, sequence + 1, cleared = false, phase = phase, sparseResidual = true)
            assertTrue(
                f.view.shouldRejectAltResizeEmptyCandidateForTest(sparseNewSequence),
                "one residual background+glyph cell must still count as a resize clear candidate",
            )
            val sparseChangedGrid =
                emptyAltFrameCache(12, 3, sequence, cleared = false, phase = phase, sparseResidual = true)
            assertTrue(f.view.shouldRejectAltResizeEmptyCandidateForTest(sparseChangedGrid))
            val sparseSameGrid =
                emptyAltFrameCache(10, 3, sequence, cleared = false, phase = phase, sparseResidual = true)
            assertFalse(
                f.view.shouldRejectAltResizeEmptyCandidateForTest(sparseSameGrid),
                "a sparse normal frame on the same grid has no resize evidence and must not be held",
            )
            val largeContentTransition =
                emptyAltFrameCache(
                    12,
                    3,
                    sequence,
                    cleared = false,
                    phase = phase,
                    contentCellCount = 16,
                )
            assertFalse(
                f.view.shouldRejectAltResizeEmptyCandidateForTest(largeContentTransition),
                "a real content frame above the sparse limit must be accepted during a transition",
            )
            val overscanOnly =
                emptyAltFrameCache(
                    columns = 10,
                    rows = 4,
                    sequence = sequence,
                    cleared = false,
                    terminalColumns = 10,
                    terminalRows = 3,
                    phase = phase,
                )
            assertFalse(
                f.view.shouldRejectAltResizeEmptyCandidateForTest(overscanOnly),
                "overscan render rows must not count as a terminal grid resize",
            )
            val invalidGeometry =
                emptyAltFrameCache(
                    columns = 10,
                    rows = 3,
                    sequence = sequence,
                    cleared = false,
                    terminalColumns = 0,
                    terminalRows = 0,
                    phase = phase,
                )
            assertFalse(f.view.shouldRejectAltResizeEmptyCandidateForTest(invalidGeometry))
        }
    }

    @Test
    fun `sparse residual candidate alone starts resize hold and large content ends it`() {
        Fixture(10, 3).use { f ->
            edtCall { f.view.size = f.view.preferredGridSize(10, 3) }
            f.bind()
            f.flush()
            f.connector.resizes.clear()
            f.feed("\u001B[?1049hALT-A")
            f.flush()
            val current = f.view.renderCacheForTest
            val phase = current.bufferPhase
            val sequence = current.resizeSequence
            assertTrue(current.hasRetainableVisibleContent())
            assertFalse(f.view.altResizeEmptyHoldActiveForTest)

            val sparseCandidate =
                emptyAltFrameCache(
                    columns = 12,
                    rows = 3,
                    sequence = sequence + 1,
                    cleared = false,
                    phase = phase,
                    sparseResidual = true,
                )
            edtCall { assertFalse(f.view.evaluateCandidateFrameForTest(sparseCandidate, live = true)) }
            assertTrue(f.view.altResizeEmptyHoldActiveForTest)
            assertEquals(600L, f.view.altResizeEmptyHoldDeadlineForTest)
            assertEquals(10, f.view.renderCacheForTest.terminalColumns)
            assertTrue(f.view.renderCacheForTest.hasRetainableVisibleContent())
            val holdEvent = f.scheduler.events().last { it.delayMillis == 600L && !it.cancelled }

            val largeContent =
                emptyAltFrameCache(
                    columns = 12,
                    rows = 3,
                    sequence = sequence + 1,
                    cleared = false,
                    phase = phase,
                    contentCellCount = 16,
                )
            edtCall { assertTrue(f.view.evaluateCandidateFrameForTest(largeContent, live = true)) }
            assertFalse(f.view.altResizeEmptyHoldActiveForTest)
            assertTrue(holdEvent.cancelled)
        }
    }

    @Test
    fun `200x52 twenty-cell sparse candidate rejects on live and published paths while 101 cells accepts`() {
        Fixture(10, 3).use { f ->
            edtCall { f.view.size = f.view.preferredGridSize(10, 3) }
            f.bind()
            f.flush()
            f.connector.resizes.clear()
            f.feed("\u001B[?1049hALT-A")
            f.flush()
            val current = f.view.renderCacheForTest
            val phase = current.bufferPhase
            val sequence = current.resizeSequence
            assertTrue(current.hasRetainableVisibleContent())

            val sparse20 =
                emptyAltFrameCache(
                    columns = 200,
                    rows = 52,
                    sequence = sequence + 1,
                    cleared = false,
                    phase = phase,
                    explicitBackgroundCellCount = 20,
                )
            edtCall { assertFalse(f.view.evaluateCandidateFrameForTest(sparse20, live = true)) }
            assertTrue(f.view.altResizeEmptyHoldActiveForTest)
            assertEquals(600L, f.view.altResizeEmptyHoldDeadlineForTest)
            val holdEvent = f.scheduler.events().last { it.delayMillis == 600L && !it.cancelled }

            edtCall { assertFalse(f.view.evaluateCandidateFrameForTest(sparse20, live = false)) }
            assertTrue(f.view.altResizeEmptyHoldActiveForTest)
            assertEquals(600L, f.view.altResizeEmptyHoldDeadlineForTest)
            assertFalse(holdEvent.cancelled)
            assertEquals(10, f.view.renderCacheForTest.terminalColumns)
            assertTrue(f.view.renderCacheForTest.hasRetainableVisibleContent())

            val content101 =
                emptyAltFrameCache(
                    columns = 200,
                    rows = 52,
                    sequence = sequence + 1,
                    cleared = false,
                    phase = phase,
                    contentCellCount = 101,
                )
            edtCall { assertTrue(f.view.evaluateCandidateFrameForTest(content101, live = true)) }
            assertFalse(f.view.altResizeEmptyHoldActiveForTest)
            assertTrue(holdEvent.cancelled)
            assertEquals(10, f.view.renderCacheForTest.terminalColumns)
            assertTrue(f.view.renderCacheForTest.hasRetainableVisibleContent())
        }
    }

    @Test
    fun `resizeCleared false empty candidate with newer sequence and changed grid is rejected in both directions`() {
        for ((initialColumns, targetColumns) in listOf(10 to 12, 14 to 10)) {
            Fixture(initialColumns, 3).use { f ->
                edtCall { f.view.size = f.view.preferredGridSize(initialColumns, 3) }
                f.bind()
                f.flush()
                f.connector.resizes.clear()
                f.feed("\u001B[?1049hALT-A")
                f.flush()
                val oldSequence = f.view.renderCacheForTest.resizeSequence
                f.resizeComponent(targetColumns, 3)
                f.clock.now = 180L
                f.fireDeadline()
                f.flush()
                assertTrue(f.view.renderCacheForTest.hasRetainableVisibleContent())
                assertTrue(f.view.altResizeEmptyHoldActiveForTest)
                assertEquals(780L, f.view.altResizeEmptyHoldDeadlineForTest)

                // An explicit erase clears resizeCleared without drawing content at the new grid.
                f.feed("\u001B[2J")
                f.flush()
                var publishedCleared = true
                var publishedSequence = -1L
                var publishedColumns = -1
                f.session.readPublishedFrame { published ->
                    publishedCleared = published.resizeCleared
                    publishedSequence = published.resizeSequence
                    publishedColumns = published.terminalColumns
                }
                assertFalse(publishedCleared)
                assertEquals(targetColumns, publishedColumns)
                assertTrue(publishedSequence > oldSequence)

                // resizeCleared=false empty candidates at the new sequence/grid stay held.
                assertEquals(initialColumns, f.view.renderCacheForTest.terminalColumns)
                assertEquals(3, f.view.renderCacheForTest.terminalRows)
                assertTrue(f.view.renderCacheForTest.hasRetainableVisibleContent())
                assertTrue(f.view.usesStaleAltResizePaintingForTest())
                assertTrue(f.view.altResizeEmptyHoldActiveForTest)
                assertEquals(780L, f.view.altResizeEmptyHoldDeadlineForTest)

                // Content on the new grid accepts immediately and ends the hold.
                f.feed("N".repeat(16))
                f.flush()
                assertEquals(targetColumns, f.view.renderCacheForTest.terminalColumns)
                assertTrue(f.view.renderCacheForTest.hasRetainableVisibleContent())
                assertFalse(f.view.usesStaleAltResizePaintingForTest())
                assertFalse(f.view.altResizeEmptyHoldActiveForTest)
            }
        }
    }

    @Test
    fun `resizeCleared false sparse residual candidate is rejected in both directions and ends on content`() {
        for ((initialColumns, targetColumns) in listOf(10 to 12, 14 to 10)) {
            Fixture(initialColumns, 3).use { f ->
                edtCall { f.view.size = f.view.preferredGridSize(initialColumns, 3) }
                f.bind()
                f.flush()
                f.connector.resizes.clear()
                f.feed("\u001B[?1049hALT-A")
                f.flush()
                val oldSequence = f.view.renderCacheForTest.resizeSequence
                f.resizeComponent(targetColumns, 3)
                f.clock.now = 180L
                f.fireDeadline()
                f.flush()
                assertTrue(f.view.renderCacheForTest.hasRetainableVisibleContent())
                assertTrue(f.view.altResizeEmptyHoldActiveForTest)
                assertEquals(780L, f.view.altResizeEmptyHoldDeadlineForTest)

                // Erase provenance and leave one residual cell with an explicit RGB background and glyph.
                f.feed("\u001B[2J\u001B[48;2;0;0;0mX")
                f.flush()
                var publishedCleared = true
                var publishedSequence = -1L
                var publishedColumns = -1
                var publishedRows = -1
                var glyphCells = 0
                var backgroundCells = 0
                f.session.readPublishedFrame { frame ->
                    publishedCleared = frame.resizeCleared
                    publishedSequence = frame.resizeSequence
                    publishedColumns = frame.terminalColumns
                    publishedRows = frame.terminalRows
                    val gridColumns = minOf(frame.terminalColumns, frame.columns)
                    val gridRows = minOf(frame.terminalRows, frame.rows)
                    for (row in 0 until gridRows) {
                        val offset = frame.rowOffset(row)
                        for (column in 0 until gridColumns) {
                            val index = offset + column
                            val attr = frame.attrWords[index]
                            val flag = frame.flags[index]
                            if (flag and TerminalRenderCellFlags.CODEPOINT != 0 && frame.codeWords[index] == 'X'.code) {
                                glyphCells++
                            }
                            if (TerminalRenderAttrs.backgroundKind(attr) != TerminalRenderColorKind.DEFAULT) {
                                backgroundCells++
                            }
                        }
                    }
                }
                assertFalse(publishedCleared)
                assertEquals(targetColumns, publishedColumns)
                assertEquals(3, publishedRows)
                assertTrue(publishedSequence > oldSequence)
                assertEquals(1, glyphCells)
                assertEquals(1, backgroundCells)

                // The sparse residual candidate is rejected; old content and the original hold remain.
                assertEquals(initialColumns, f.view.renderCacheForTest.terminalColumns)
                assertEquals(3, f.view.renderCacheForTest.terminalRows)
                assertTrue(f.view.renderCacheForTest.hasRetainableVisibleContent())
                assertTrue(f.view.usesStaleAltResizePaintingForTest())
                assertTrue(f.view.altResizeEmptyHoldActiveForTest)
                assertEquals(780L, f.view.altResizeEmptyHoldDeadlineForTest)

                f.feed("Y".repeat(16))
                f.flush()
                assertEquals(targetColumns, f.view.renderCacheForTest.terminalColumns)
                assertTrue(f.view.renderCacheForTest.hasRetainableVisibleContent())
                assertFalse(f.view.usesStaleAltResizePaintingForTest())
                assertFalse(f.view.altResizeEmptyHoldActiveForTest)
            }
        }
    }

    @Test
    fun `published and live paths both hold sparse residual candidates`() {
        Fixture(10, 3).use { f ->
            edtCall { f.view.size = f.view.preferredGridSize(10, 3) }
            f.bind()
            f.flush()
            f.connector.resizes.clear()
            f.feed("\u001B[?1049hALT-A")
            f.flush()
            f.resizeComponent(12, 3)
            f.clock.now = 180L
            f.fireDeadline()
            f.flush()
            assertTrue(f.view.altResizeEmptyHoldActiveForTest)
            assertEquals(780L, f.view.altResizeEmptyHoldDeadlineForTest)
            assertEquals(10, f.view.renderCacheForTest.terminalColumns)

            // Live state only: clear provenance and leave one explicit-background glyph cell.
            val sparse = "\u001B[2J\u001B[48;2;0;0;0mX".encodeToByteArray()
            f.session.onBytes(sparse, 0, sparse.size)
            f.flush()
            val liveCache = TerminalRenderCache(12, 3)
            f.session.readRenderFrame { frame -> liveCache.accept(frame) }
            assertFalse(liveCache.resizeCleared)
            var liveGlyphs = 0
            val liveGridColumns = minOf(liveCache.terminalColumns, liveCache.columns)
            for (column in 0 until liveGridColumns) {
                if (liveCache.flags[column] and TerminalRenderCellFlags.CODEPOINT != 0 &&
                    liveCache.codeWords[column] == 'X'.code
                ) {
                    liveGlyphs++
                }
            }
            assertEquals(1, liveGlyphs)
            edtCall { f.view.refreshRenderCacheForTest(live = true) }
            assertEquals(10, f.view.renderCacheForTest.terminalColumns)
            assertTrue(f.view.renderCacheForTest.hasRetainableVisibleContent())
            assertTrue(f.view.altResizeEmptyHoldActiveForTest)
            assertEquals(780L, f.view.altResizeEmptyHoldDeadlineForTest)

            // Published path observes the same sparse cleared=false candidate.
            edtCall { f.session.requestRender(0) }
            f.flush()
            var publishedCleared = true
            var publishedColumns = -1
            f.session.readPublishedFrame { published ->
                publishedCleared = published.resizeCleared
                publishedColumns = published.terminalColumns
            }
            assertFalse(publishedCleared)
            assertEquals(12, publishedColumns)
            assertEquals(10, f.view.renderCacheForTest.terminalColumns)
            assertTrue(f.view.renderCacheForTest.hasRetainableVisibleContent())
            assertTrue(f.view.usesStaleAltResizePaintingForTest())
            assertTrue(f.view.altResizeEmptyHoldActiveForTest)
            assertEquals(780L, f.view.altResizeEmptyHoldDeadlineForTest)

            f.feed("Z".repeat(16))
            f.flush()
            assertEquals(12, f.view.renderCacheForTest.terminalColumns)
            assertTrue(f.view.renderCacheForTest.hasRetainableVisibleContent())
            assertFalse(f.view.altResizeEmptyHoldActiveForTest)
        }
    }

    @Test
    fun `large content frame above sparse limit accepts immediately during resize transition`() {
        Fixture(10, 3).use { f ->
            val holdEvent = startAltResizeHold(f)
            f.clock.now = 250L
            f.feed("L".repeat(16))
            f.flush()
            assertEquals(12, f.view.renderCacheForTest.terminalColumns)
            assertEquals(3, f.view.renderCacheForTest.terminalRows)
            assertTrue(f.view.renderCacheForTest.hasRetainableVisibleContent())
            assertFalse(f.view.usesStaleAltResizePaintingForTest())
            assertFalse(f.view.altResizeEmptyHoldActiveForTest)
            assertTrue(holdEvent.cancelled)
            var publishedCleared = true
            var publishedColumns = -1
            f.session.readPublishedFrame { published ->
                publishedCleared = published.resizeCleared
                publishedColumns = published.terminalColumns
            }
            assertFalse(publishedCleared)
            assertEquals(12, publishedColumns)
        }
    }

    @Test
    fun `published and live paths both hold resizeCleared false empty candidates`() {
        Fixture(10, 3).use { f ->
            edtCall { f.view.size = f.view.preferredGridSize(10, 3) }
            f.bind()
            f.flush()
            f.connector.resizes.clear()
            f.feed("\u001B[?1049hALT-A")
            f.flush()
            f.resizeComponent(12, 3)
            f.clock.now = 180L
            f.fireDeadline()
            f.flush()
            assertTrue(f.view.altResizeEmptyHoldActiveForTest)
            assertEquals(780L, f.view.altResizeEmptyHoldDeadlineForTest)
            assertEquals(10, f.view.renderCacheForTest.terminalColumns)

            // Mutate screen state without requesting publication: only the live snapshot sees cleared=false.
            val erase = "\u001B[2J".encodeToByteArray()
            f.session.onBytes(erase, 0, erase.size)
            f.flush()
            var liveCleared = true
            f.session.readRenderFrame { liveCleared = it.resizeCleared }
            assertFalse(liveCleared)
            edtCall { f.view.refreshRenderCacheForTest(live = true) }
            assertEquals(10, f.view.renderCacheForTest.terminalColumns)
            assertTrue(f.view.renderCacheForTest.hasRetainableVisibleContent())
            assertTrue(f.view.altResizeEmptyHoldActiveForTest)
            assertEquals(780L, f.view.altResizeEmptyHoldDeadlineForTest)

            // Publishing the same cleared=false empty frame is rejected from the published path too.
            edtCall { f.session.requestRender(0) }
            f.flush()
            var publishedCleared = true
            var publishedColumns = -1
            f.session.readPublishedFrame { published ->
                publishedCleared = published.resizeCleared
                publishedColumns = published.terminalColumns
            }
            assertFalse(publishedCleared)
            assertEquals(12, publishedColumns)
            assertEquals(10, f.view.renderCacheForTest.terminalColumns)
            assertTrue(f.view.renderCacheForTest.hasRetainableVisibleContent())
            assertTrue(f.view.usesStaleAltResizePaintingForTest())
            assertTrue(f.view.altResizeEmptyHoldActiveForTest)
            assertEquals(780L, f.view.altResizeEmptyHoldDeadlineForTest)

            f.feed("Z".repeat(16))
            f.flush()
            assertEquals(12, f.view.renderCacheForTest.terminalColumns)
            assertTrue(f.view.renderCacheForTest.hasRetainableVisibleContent())
            assertFalse(f.view.altResizeEmptyHoldActiveForTest)
        }
    }

    @Test
    fun `alt resize empty hold times out at 600ms installing the latest frame not old candidates`() {
        Fixture(10, 3).use { f ->
            val holdEvent = startAltResizeHold(f)
            assertEquals(780L, holdEvent.due)
            assertTrue(f.view.renderCacheForTest.hasRetainableVisibleContent())

            // Repeated empty candidate before the cap keeps the original deadline.
            f.clock.now = 250L
            edtCall { f.session.requestRender(0) }
            f.flush()
            assertEquals(10, f.view.renderCacheForTest.terminalColumns)
            assertTrue(f.view.renderCacheForTest.hasRetainableVisibleContent())
            assertEquals(780L, f.view.altResizeEmptyHoldDeadlineForTest)

            // A later resize before the cap also keeps the original deadline and old frame.
            f.clock.now = 260L
            f.resizeComponent(14, 3)
            f.clock.now = 440L
            f.fireDeadline()
            f.flush()
            assertEquals(14 to 3, f.readGrid())
            assertEquals(10, f.view.renderCacheForTest.terminalColumns)
            assertTrue(f.view.renderCacheForTest.hasRetainableVisibleContent())
            assertTrue(f.view.altResizeEmptyHoldActiveForTest)
            assertEquals(780L, f.view.altResizeEmptyHoldDeadlineForTest)
            var latestSequence = -1L
            var latestColumns = -1
            f.session.readPublishedFrame { published ->
                latestSequence = published.resizeSequence
                latestColumns = published.terminalColumns
            }
            assertEquals(14, latestColumns)

            // At the original deadline, re-read and install the latest empty frame.
            f.clock.now = 780L
            f.fireDeadline()
            f.flush()
            assertFalse(f.view.altResizeEmptyHoldActiveForTest)
            assertFalse(f.view.usesStaleAltResizePaintingForTest())
            assertTrue(f.view.renderCacheForTest.hasFrame)
            assertFalse(f.view.renderCacheForTest.hasRetainableVisibleContent())
            assertEquals(14, f.view.renderCacheForTest.terminalColumns)
            assertEquals(3, f.view.renderCacheForTest.terminalRows)
            assertEquals(latestSequence, f.view.renderCacheForTest.resizeSequence)
            assertTrue(holdEvent.cancelled)
        }
    }

    @Test
    fun `alt resize empty hold content candidate accepts immediately and cancels late timer`() {
        Fixture(10, 3).use { f ->
            val holdEvent = startAltResizeHold(f)
            f.clock.now = 300L
            f.feed("B".repeat(16))
            f.flush()
            assertEquals(12, f.view.renderCacheForTest.terminalColumns)
            assertEquals(3, f.view.renderCacheForTest.terminalRows)
            assertTrue(f.view.renderCacheForTest.hasRetainableVisibleContent())
            assertFalse(f.view.usesStaleAltResizePaintingForTest())
            assertFalse(f.view.altResizeEmptyHoldActiveForTest)
            assertTrue(holdEvent.cancelled)
            val installedSequence = f.view.renderCacheForTest.resizeSequence
            val installedColumns = f.view.renderCacheForTest.terminalColumns

            f.clock.now = 1000L
            edtCall { holdEvent.action.run() }
            f.flush()
            assertFalse(f.view.altResizeEmptyHoldActiveForTest)
            assertEquals(installedColumns, f.view.renderCacheForTest.terminalColumns)
            assertEquals(installedSequence, f.view.renderCacheForTest.resizeSequence)
            assertTrue(f.view.renderCacheForTest.hasRetainableVisibleContent())
        }
    }

    @Test
    fun `alt resize empty hold timer is cancelled by buffer switch and late callback is ignored`() {
        Fixture(10, 3).use { f ->
            val holdEvent = startAltResizeHold(f)
            f.clock.now = 300L
            f.feed("\u001B[?1049lP")
            f.flush()
            assertFalse(f.view.altResizeEmptyHoldActiveForTest)
            assertTrue(holdEvent.cancelled)
            assertEquals(TerminalRenderBufferKind.PRIMARY, f.view.renderCacheForTest.activeBuffer)
            assertEquals(12, f.view.renderCacheForTest.terminalColumns)
            val installedSequence = f.view.renderCacheForTest.resizeSequence
            val installedColumns = f.view.renderCacheForTest.terminalColumns

            f.clock.now = 1000L
            edtCall { holdEvent.action.run() }
            f.flush()
            assertFalse(f.view.altResizeEmptyHoldActiveForTest)
            assertEquals(TerminalRenderBufferKind.PRIMARY, f.view.renderCacheForTest.activeBuffer)
            assertEquals(installedColumns, f.view.renderCacheForTest.terminalColumns)
            assertEquals(installedSequence, f.view.renderCacheForTest.resizeSequence)
        }
    }

    @Test
    fun `late old sequence candidate cannot end resize hold or overwrite cached frame`() {
        Fixture(10, 3).use { f ->
            val holdEvent = startAltResizeHold(f)
            val current = f.view.renderCacheForTest
            val oldSequence = current.resizeSequence
            val phase = current.bufferPhase
            val oldColumns = current.terminalColumns
            val oldRows = current.terminalRows
            assertTrue(f.view.altResizeEmptyHoldActiveForTest)
            assertTrue(f.view.renderCacheForTest.hasRetainableVisibleContent())

            val staleContent =
                emptyAltFrameCache(
                    columns = oldColumns,
                    rows = oldRows,
                    sequence = oldSequence,
                    cleared = false,
                    terminalColumns = oldColumns,
                    terminalRows = oldRows,
                    phase = phase,
                    hasText = true,
                )
            assertFalse(f.view.evaluateCandidateFrameForTest(staleContent, live = true))
            assertTrue(f.view.altResizeEmptyHoldActiveForTest)
            assertEquals(780L, f.view.altResizeEmptyHoldDeadlineForTest)
            assertFalse(holdEvent.cancelled)
            assertEquals(oldColumns, f.view.renderCacheForTest.terminalColumns)
            assertEquals(oldRows, f.view.renderCacheForTest.terminalRows)
            assertEquals(oldSequence, f.view.renderCacheForTest.resizeSequence)
            assertTrue(f.view.renderCacheForTest.hasRetainableVisibleContent())
        }
    }

    @Test
    fun `alt resize hold timer is cancelled by unbind dispose and session close`() {
        Fixture(10, 3).use { f ->
            val holdEvent = startAltResizeHold(f)
            edtCall { f.view.unbind() }
            assertFalse(f.view.altResizeEmptyHoldActiveForTest)
            assertTrue(holdEvent.cancelled)
            f.clock.now = 1000L
            edtCall { holdEvent.action.run() }
            f.flush()
            assertFalse(f.view.altResizeEmptyHoldActiveForTest)
            assertFalse(f.view.renderCacheForTest.hasFrame)
        }
        Fixture(10, 3).use { f ->
            val holdEvent = startAltResizeHold(f)
            edtCall { f.view.dispose() }
            assertFalse(f.view.altResizeEmptyHoldActiveForTest)
            assertTrue(holdEvent.cancelled)
            f.clock.now = 1000L
            edtCall { holdEvent.action.run() }
            f.flush()
            assertFalse(f.view.altResizeEmptyHoldActiveForTest)
        }
        Fixture(10, 3).use { f ->
            val holdEvent = startAltResizeHold(f)
            val close = FutureTask { f.session.close() }
            thread(name = "alt-hold-close") { close.run() }
            f.flush()
            close.get(10, TimeUnit.SECONDS)
            f.flush()
            assertTrue(f.session.isClosed)
            assertFalse(f.view.altResizeEmptyHoldActiveForTest)
            assertTrue(holdEvent.cancelled)
            f.clock.now = 1000L
            edtCall { holdEvent.action.run() }
            f.flush()
            assertFalse(f.view.altResizeEmptyHoldActiveForTest)
        }
    }

    @Test
    fun `alt resize hold timer is cancelled by rebind and late callback cannot affect replacement`() {
        Fixture(10, 3).use { f ->
            val holdEvent = startAltResizeHold(f)
            val replacement = f.replacementSession(10, 3)
            try {
                val completed = f.bind(replacement)
                f.flush()
                assertEquals(listOf<Throwable?>(null), completed)
                assertFalse(f.view.altResizeEmptyHoldActiveForTest)
                assertTrue(holdEvent.cancelled)
                val activeBuffer = f.view.renderCacheForTest.activeBuffer
                val columns = f.view.renderCacheForTest.terminalColumns
                val sequence = f.view.renderCacheForTest.resizeSequence
                f.clock.now = 1000L
                edtCall { holdEvent.action.run() }
                f.flush()
                assertFalse(f.view.altResizeEmptyHoldActiveForTest)
                assertEquals(activeBuffer, f.view.renderCacheForTest.activeBuffer)
                assertEquals(columns, f.view.renderCacheForTest.terminalColumns)
                assertEquals(sequence, f.view.renderCacheForTest.resizeSequence)
            } finally {
                replacement.close()
                f.dispatcher.scheduler.runCurrent()
            }
        }
    }

    @Test
    fun `same grid image deletion and explicit clear install immediately without resize hold`() {
        Fixture(10, 3).use { f ->
            edtCall { f.view.size = f.view.preferredGridSize(10, 3) }
            f.bind()
            f.flush()
            f.connector.resizes.clear()
            edtCall { f.session.tryResizeViewport(10, 3, 0, 80, 64) }
            f.flush()
            f.feed("\u001B[?1049h")
            f.flush()
            f.feed("\u001b_Ga=T,i=7,f=24,s=1,v=1,C=1,c=2,r=2;/wAA\u001b\\\u001b[?25l")
            f.flush()
            assertTrue(f.view.renderCacheForTest.hasFrame)
            assertTrue(f.view.renderCacheForTest.hasRetainableVisibleContent())
            val sequence = f.view.renderCacheForTest.resizeSequence
            val phase = f.view.renderCacheForTest.bufferPhase

            f.feed("\u001b_Ga=d,d=I,i=7;\u001b\\")
            f.flush()
            assertTrue(f.view.renderCacheForTest.hasFrame)
            assertFalse(f.view.renderCacheForTest.hasRetainableVisibleContent())
            assertFalse(f.view.usesStaleAltResizePaintingForTest())
            assertFalse(f.view.altResizeEmptyHoldActiveForTest)
            assertEquals(10, f.view.renderCacheForTest.terminalColumns)
            assertEquals(sequence, f.view.renderCacheForTest.resizeSequence)
            assertEquals(phase, f.view.renderCacheForTest.bufferPhase)

            f.feed("Q")
            f.flush()
            assertTrue(f.view.renderCacheForTest.hasRetainableVisibleContent())
            f.feed("\u001B[2J")
            f.flush()
            assertTrue(f.view.renderCacheForTest.hasFrame)
            assertFalse(f.view.renderCacheForTest.hasRetainableVisibleContent())
            assertFalse(f.view.usesStaleAltResizePaintingForTest())
            assertFalse(f.view.altResizeEmptyHoldActiveForTest)
            assertEquals(10, f.view.renderCacheForTest.terminalColumns)

            // A sparse one-cell normal frame on the same grid has no resize evidence and installs immediately.
            f.feed("OLD")
            f.flush()
            assertTrue(f.view.renderCacheForTest.hasRetainableVisibleContent())
            f.feed("\u001B[2J\u001B[48;2;0;0;0mX")
            f.flush()
            assertTrue(f.view.renderCacheForTest.hasRetainableVisibleContent())
            assertFalse(f.view.usesStaleAltResizePaintingForTest())
            assertFalse(f.view.altResizeEmptyHoldActiveForTest)
            assertEquals(10, f.view.renderCacheForTest.terminalColumns)
            assertEquals(sequence, f.view.renderCacheForTest.resizeSequence)
        }
    }

    @Test
    fun `alternate shrink paints bottom anchored without scaling while primary paints normally`() {
        Fixture(10, 3).use { f ->
            edtCall { f.view.size = f.view.preferredGridSize(10, 3) }
            f.bind()
            f.flush()
            f.connector.resizes.clear()
            f.feed("\u001B[?1049h\u001B[3;1HBOTTOM")
            f.flush()
            assertTrue(f.view.renderCacheForTest.hasRetainableVisibleContent())
            val full = edtCall { paint(f.view) }
            val fullHeight = full.height
            val cellHeight = fullHeight / 3
            // Shrinking bounds leaves old alt frame visible bottom-anchored without upscaling.
            f.resizeComponent(10, 2)
            val shrunk = edtCall { paint(f.view) }
            assertTrue(f.view.usesStaleAltResizePaintingForTest())
            assertEquals(cellHeight * 2, shrunk.height)
            for (y in 0 until shrunk.height) {
                for (x in 0 until shrunk.width) {
                    assertEquals(full.getRGB(x, fullHeight - shrunk.height + y), shrunk.getRGB(x, y), "pixel $x,$y")
                }
            }
            // Grow exposes remainder background rather than an unpainted region.
            f.resizeComponent(10, 4)
            val grown = edtCall { paint(f.view) }
            assertEquals(cellHeight * 4, grown.height)
            assertTrue(f.view.usesStaleAltResizePaintingForTest())
            assertEquals(grown.getRGB(0, grown.height - 1), grown.getRGB(grown.width - 1, grown.height - 1))
        }
        Fixture(10, 3).use { f ->
            edtCall { f.view.size = f.view.preferredGridSize(10, 3) }
            f.bind()
            f.flush()
            f.connector.resizes.clear()
            f.feed("TOP")
            f.flush()
            assertTrue(f.view.renderCacheForTest.hasRetainableVisibleContent())
            f.resizeComponent(10, 2)
            assertFalse(f.view.usesStaleAltResizePaintingForTest(), "primary must use the normal painter")
            val image = edtCall { paint(f.view) }
            val cellHeight = image.height / 2
            var nonBackground = 0
            for (y in 0 until cellHeight) {
                for (x in 0 until image.width) {
                    if (image.getRGB(x, y) != image.getRGB(0, image.height - 1)) nonBackground++
                }
            }
            assertTrue(nonBackground > 0, "primary top content stays at the top instead of bottom-anchored stale paint")
            f.view.selectAll()
            assertFalse(f.view.usesStaleAltResizePaintingForTest(), "selection never switches primary to alt stale paint")
        }
    }

    @Test
    fun `stale alt width growth continues each row rightmost background and preserves cached grid`() {
        Fixture(4, 4).use { f ->
            edtCall { f.view.size = f.view.preferredGridSize(4, 4) }
            f.bind()
            f.flush()
            f.connector.resizes.clear()
            f.feed("\u001B[?1049h\u001B[1;1HAAAA\u001B[2;1HBBBB\u001B[3;1HCCCC\u001B[4;1HDDDD")
            f.flush()
            val expected =
                edtCall {
                    val cache = f.view.renderCacheForTest
                    val palette = cache.palette
                    val red = 0xFFCC3311.toInt()
                    val other = 0xFF102030.toInt()
                    val inverseFg = 0xFF22AA44.toInt()
                    val redAttr =
                        TerminalRenderAttrs.pack(
                            backgroundKind = TerminalRenderColorKind.RGB,
                            backgroundValue = red and 0xFFFFFF,
                        )
                    val otherAttr =
                        TerminalRenderAttrs.pack(
                            backgroundKind = TerminalRenderColorKind.RGB,
                            backgroundValue = other and 0xFFFFFF,
                        )
                    val inverseAttr =
                        TerminalRenderAttrs.pack(
                            foregroundKind = TerminalRenderColorKind.RGB,
                            foregroundValue = inverseFg and 0xFFFFFF,
                            inverse = true,
                        )
                    val indexedAttr =
                        TerminalRenderAttrs.pack(
                            backgroundKind = TerminalRenderColorKind.INDEXED,
                            backgroundValue = 4,
                        )
                    for (row in 0 until cache.rows) {
                        val offset = cache.rowOffset(row)
                        for (column in 0 until cache.columns) {
                            cache.attrWords[offset + column] =
                                when (row) {
                                    0 -> TerminalRenderAttrs.DEFAULT
                                    1 -> if (column == cache.columns - 1) redAttr else otherAttr
                                    2 -> if (column == cache.columns - 1) inverseAttr else TerminalRenderAttrs.DEFAULT
                                    else -> if (column == cache.columns - 1) indexedAttr else TerminalRenderAttrs.DEFAULT
                                }
                        }
                    }
                    arrayOf(
                        palette.defaultBackground,
                        palette.background(redAttr),
                        palette.background(inverseAttr),
                        palette.background(indexedAttr),
                    )
                }
            assertEquals(expected[0], f.view.renderCacheForTest.palette.defaultBackground)
            assertNotEquals(expected[0], expected[1])
            assertNotEquals(expected[0], expected[2])
            assertNotEquals(expected[0], expected[3])
            val oldImage = edtCall { paint(f.view) }
            val cellWidth = oldImage.width / 4
            val cellHeight = oldImage.height / 4
            f.resizeComponent(8, 6)
            f.clock.now = 180L
            f.fireDeadline()
            f.flush()
            assertEquals(4, f.view.renderCacheForTest.columns)
            assertEquals(4, f.view.renderCacheForTest.rows)
            assertTrue(f.view.usesStaleAltResizePaintingForTest())
            val grown = edtCall { paint(f.view) }
            assertEquals(8 * cellWidth, grown.width)
            assertEquals(6 * cellHeight, grown.height)
            for (y in 0 until oldImage.height) {
                for (x in 0 until oldImage.width) {
                    assertEquals(oldImage.getRGB(x, y), grown.getRGB(x, y), "cached grid pixel $x,$y")
                }
            }
            for (row in 0 until 4) {
                val y = row * cellHeight + cellHeight / 2
                for (x in oldImage.width until grown.width) {
                    assertEquals(expected[row], grown.getRGB(x, y), "row $row right strip x=$x")
                }
            }
            val bottomY = 4 * cellHeight + cellHeight / 2
            for (x in oldImage.width until grown.width) {
                assertEquals(expected[3], grown.getRGB(x, bottomY), "bottom-right remainder x=$x")
            }
            // The below-grid remainder left of the cached grid edge is not repainted.
            assertEquals(expected[0], grown.getRGB(0, bottomY), "bottom remainder left of strip")
        }
    }

    @Test
    fun `stale alt width growth with shrinking height keeps bottom anchor and per-row right edges`() {
        Fixture(4, 3).use { f ->
            edtCall { f.view.size = f.view.preferredGridSize(4, 3) }
            f.bind()
            f.flush()
            f.connector.resizes.clear()
            f.feed("\u001B[?1049h\u001B[1;1HAAAA\u001B[2;1HBBBB\u001B[3;1HCCCC")
            f.flush()
            val expected =
                edtCall {
                    val cache = f.view.renderCacheForTest
                    val rowAttrs =
                        longArrayOf(
                            TerminalRenderAttrs.DEFAULT,
                            TerminalRenderAttrs.pack(
                                backgroundKind = TerminalRenderColorKind.RGB,
                                backgroundValue = 0xCC3311,
                            ),
                            TerminalRenderAttrs.pack(
                                backgroundKind = TerminalRenderColorKind.INDEXED,
                                backgroundValue = 4,
                            ),
                        )
                    setRowEdgeAttributes(cache, rowAttrs)
                    rowAttrs.map { cache.palette.background(it) }.toTypedArray()
                }
            val oldImage = edtCall { paint(f.view) }
            val cellWidth = oldImage.width / 4
            val cellHeight = oldImage.height / 3
            f.resizeComponent(8, 2)
            f.clock.now = 180L
            f.fireDeadline()
            f.flush()
            assertEquals(4, f.view.renderCacheForTest.columns)
            assertEquals(3, f.view.renderCacheForTest.rows)
            assertTrue(f.view.usesStaleAltResizePaintingForTest())
            val shrunk = edtCall { paint(f.view) }
            assertEquals(8 * cellWidth, shrunk.width)
            assertEquals(2 * cellHeight, shrunk.height)
            for (y in 0 until shrunk.height) {
                for (x in 0 until oldImage.width) {
                    assertEquals(oldImage.getRGB(x, y + cellHeight), shrunk.getRGB(x, y), "bottom-anchored grid $x,$y")
                }
            }
            for (row in 1..2) {
                val y = (row - 1) * cellHeight + cellHeight / 2
                for (x in oldImage.width until shrunk.width) {
                    assertEquals(expected[row], shrunk.getRGB(x, y), "bottom-anchored row $row strip x=$x")
                }
            }
        }
    }

    @Test
    fun `stale alt width shrink clips the left edge without shifting or extending`() {
        Fixture(8, 3).use { f ->
            edtCall { f.view.size = f.view.preferredGridSize(8, 3) }
            f.bind()
            f.flush()
            f.connector.resizes.clear()
            f.feed("\u001B[?1049h\u001B[1;1HABCDEFGH\u001B[2;1HIJKLMNOP\u001B[3;1HQrstuvwx")
            f.flush()
            val redAttr =
                TerminalRenderAttrs.pack(
                    backgroundKind = TerminalRenderColorKind.RGB,
                    backgroundValue = 0xCC3311,
                )
            edtCall {
                val cache = f.view.renderCacheForTest
                setRowEdgeAttributes(cache, longArrayOf(redAttr, redAttr, redAttr))
            }
            val oldImage = edtCall { paint(f.view) }
            val cellWidth = oldImage.width / 8
            f.resizeComponent(4, 3)
            f.clock.now = 180L
            f.fireDeadline()
            f.flush()
            assertEquals(8, f.view.renderCacheForTest.columns)
            assertTrue(f.view.usesStaleAltResizePaintingForTest())
            val narrow = edtCall { paint(f.view) }
            assertEquals(4 * cellWidth, narrow.width)
            assertEquals(oldImage.height, narrow.height)
            for (y in 0 until narrow.height) {
                for (x in 0 until narrow.width) {
                    assertEquals(oldImage.getRGB(x, y), narrow.getRGB(x, y), "left-clipped grid pixel $x,$y")
                }
            }
        }
    }

    @Test
    fun `stale alt consecutive width growth keeps extending the same cached frame`() {
        Fixture(4, 2).use { f ->
            edtCall { f.view.size = f.view.preferredGridSize(4, 2) }
            f.bind()
            f.flush()
            f.connector.resizes.clear()
            f.feed("\u001B[?1049h\u001B[1;1HAAAA\u001B[2;1HBBBB")
            f.flush()
            val expected =
                edtCall {
                    val cache = f.view.renderCacheForTest
                    val attrs =
                        longArrayOf(
                            TerminalRenderAttrs.pack(
                                backgroundKind = TerminalRenderColorKind.RGB,
                                backgroundValue = 0xCC3311,
                            ),
                            TerminalRenderAttrs.pack(
                                backgroundKind = TerminalRenderColorKind.RGB,
                                backgroundValue = 0x11AA44,
                            ),
                        )
                    setRowEdgeAttributes(cache, attrs)
                    attrs.map { cache.palette.background(it) }.toTypedArray()
                }
            val oldImage = edtCall { paint(f.view) }
            val cellWidth = oldImage.width / 4
            val cellHeight = oldImage.height / 2
            f.resizeComponent(8, 2)
            f.clock.now = 180L
            f.fireDeadline()
            f.flush()
            assertTrue(f.view.usesStaleAltResizePaintingForTest())
            val firstGrow = edtCall { paint(f.view) }
            assertEquals(8 * cellWidth, firstGrow.width)
            for (row in 0..1) {
                val y = row * cellHeight + cellHeight / 2
                for (x in oldImage.width until firstGrow.width) {
                    assertEquals(expected[row], firstGrow.getRGB(x, y), "first growth row $row x=$x")
                }
            }

            f.resizeComponent(10, 2)
            val due = f.scheduler.nextDue()
            assertNotNull(due, "second resize must schedule a deadline")
            f.clock.now = due!!
            f.fireDeadline()
            f.flush()
            assertEquals(4, f.view.renderCacheForTest.columns)
            assertTrue(f.view.usesStaleAltResizePaintingForTest())
            val secondGrow = edtCall { paint(f.view) }
            assertEquals(10 * cellWidth, secondGrow.width)
            for (row in 0..1) {
                val y = row * cellHeight + cellHeight / 2
                for (x in oldImage.width until secondGrow.width) {
                    assertEquals(expected[row], secondGrow.getRGB(x, y), "second growth row $row x=$x")
                }
            }
        }
    }

    @Test
    fun `interleaved stale alt paints keep each terminal's own row edge backgrounds`() {
        Fixture(4, 2).use { first ->
            Fixture(4, 2).use { second ->
                first.bind()
                first.flush()
                first.connector.resizes.clear()
                second.bind()
                second.flush()
                second.connector.resizes.clear()
                first.feed("\u001B[?1049h\u001B[1;1HAAAA\u001B[2;1HBBBB")
                first.flush()
                second.feed("\u001B[?1049h\u001B[1;1HCCCC\u001B[2;1HDDDD")
                second.flush()
                val firstExpected =
                    edtCall {
                        val cache = first.view.renderCacheForTest
                        val attrs =
                            longArrayOf(
                                TerminalRenderAttrs.pack(
                                    backgroundKind = TerminalRenderColorKind.RGB,
                                    backgroundValue = 0xCC3311,
                                ),
                                TerminalRenderAttrs.pack(
                                    backgroundKind = TerminalRenderColorKind.INDEXED,
                                    backgroundValue = 4,
                                ),
                            )
                        setRowEdgeAttributes(cache, attrs)
                        attrs.map { cache.palette.background(it) }.toTypedArray()
                    }
                val secondExpected =
                    edtCall {
                        val cache = second.view.renderCacheForTest
                        val attrs =
                            longArrayOf(
                                TerminalRenderAttrs.pack(
                                    backgroundKind = TerminalRenderColorKind.RGB,
                                    backgroundValue = 0x11AA44,
                                ),
                                TerminalRenderAttrs.pack(
                                    backgroundKind = TerminalRenderColorKind.RGB,
                                    backgroundValue = 0x4455CC,
                                ),
                            )
                        setRowEdgeAttributes(cache, attrs)
                        attrs.map { cache.palette.background(it) }.toTypedArray()
                    }
                val oldFirst = edtCall { paint(first.view) }
                val cellWidth = oldFirst.width / 4
                val cellHeight = oldFirst.height / 2
                for (fixture in listOf(first, second)) {
                    fixture.resizeComponent(8, 2)
                    fixture.clock.now = 180L
                    fixture.fireDeadline()
                    fixture.flush()
                    assertTrue(fixture.view.usesStaleAltResizePaintingForTest())
                }
                val firstPaint1 = edtCall { paint(first.view) }
                val secondPaint = edtCall { paint(second.view) }
                val firstPaint2 = edtCall { paint(first.view) }
                for (image in listOf(firstPaint1, firstPaint2)) {
                    for (row in 0..1) {
                        val y = row * cellHeight + cellHeight / 2
                        for (x in oldFirst.width until image.width) {
                            assertEquals(firstExpected[row], image.getRGB(x, y), "first row $row x=$x")
                        }
                    }
                }
                for (row in 0..1) {
                    val y = row * cellHeight + cellHeight / 2
                    for (x in oldFirst.width until secondPaint.width) {
                        assertEquals(secondExpected[row], secondPaint.getRGB(x, y), "second row $row x=$x")
                    }
                }
            }
        }
    }

    @Test
    fun `primary resize does not use the stale horizontal continuation`() {
        Fixture(4, 2).use { f ->
            edtCall { f.view.size = f.view.preferredGridSize(4, 2) }
            f.bind()
            f.flush()
            f.connector.resizes.clear()
            f.feed("\u001B[1;1HAAAA\u001B[2;1HBBBB")
            f.flush()
            val expected =
                edtCall {
                    val cache = f.view.renderCacheForTest
                    val attrs =
                        longArrayOf(
                            TerminalRenderAttrs.pack(
                                backgroundKind = TerminalRenderColorKind.RGB,
                                backgroundValue = 0xCC3311,
                            ),
                            TerminalRenderAttrs.pack(
                                backgroundKind = TerminalRenderColorKind.INDEXED,
                                backgroundValue = 4,
                            ),
                        )
                    setRowEdgeAttributes(cache, attrs)
                    arrayOf(
                        cache.palette.defaultBackground,
                        cache.palette.background(attrs[0]),
                        cache.palette.background(attrs[1]),
                    )
                }
            val oldImage = edtCall { paint(f.view) }
            val cellWidth = oldImage.width / 4
            val cellHeight = oldImage.height / 2
            f.resizeComponent(8, 2)
            f.clock.now = 180L
            f.fireDeadline()
            f.flush()
            assertFalse(f.view.usesStaleAltResizePaintingForTest(), "primary must stay on the normal painter")
            val grown = edtCall { paint(f.view) }
            assertEquals(8 * cellWidth, grown.width)
            for (row in 0..1) {
                val y = row * cellHeight + cellHeight / 2
                for (x in oldImage.width until grown.width) {
                    assertEquals(
                        expected[0],
                        grown.getRGB(x, y),
                        "primary row $row default remainder x=$x must not take row edge ${expected[row + 1]}",
                    )
                }
            }
        }
    }

    @Test
    fun `stale alt width growth without valid edge data falls back to the palette default background`() {
        Fixture(4, 2).use { f ->
            val cellWidth = edtCall { f.view.preferredGridSize(1, 1).width }
            val cellHeight = edtCall { f.view.preferredGridSize(1, 1).height }
            val emptyFrame = TerminalRenderCache(4, 2)
            assertFalse(emptyFrame.hasFrame)
            val fallback = emptyFrame.palette.defaultBackground
            val image = BufferedImage(4 * cellWidth, 2 * cellHeight, BufferedImage.TYPE_INT_ARGB)
            val graphics = image.createGraphics()
            try {
                // hasFrame=false models an empty cached frame whose edge data cannot be resolved.
                edtCall {
                    f.view.paintStaleResizeRightRemainderForTest(
                        graphics,
                        width = 4 * cellWidth,
                        paintHeight = 2 * cellHeight,
                        cache = emptyFrame,
                    )
                }
            } finally {
                graphics.dispose()
            }
            val untouched = image.getRGB(4 * cellWidth - 1, 0)
            // With no frame, the strip starts at the cached grid right edge and uses the default background.
            // The helper only owns the exposed right strip; verify a wider target paints the fallback there.
            val wide = BufferedImage(8 * cellWidth, 2 * cellHeight, BufferedImage.TYPE_INT_ARGB)
            val wideGraphics = wide.createGraphics()
            try {
                edtCall {
                    f.view.paintStaleResizeRightRemainderForTest(
                        wideGraphics,
                        width = wide.width,
                        paintHeight = wide.height,
                        cache = emptyFrame,
                    )
                }
            } finally {
                wideGraphics.dispose()
            }
            for (y in 0 until wide.height) {
                for (x in 4 * cellWidth until wide.width) {
                    assertEquals(fallback, wide.getRGB(x, y), "empty-frame fallback x=$x,y=$y")
                }
            }
            assertEquals(0, untouched, "target width equal to old grid must not paint a strip")
            assertEquals(0, wide.getRGB(0, 0), "left of the strip stays untouched")
        }
    }

    @Test
    fun `stale alt width growth from a solid TUI background shows no default background band`() {
        Fixture(4, 4).use { f ->
            edtCall { f.view.size = f.view.preferredGridSize(4, 4) }
            f.bind()
            f.flush()
            f.connector.resizes.clear()
            f.feed("\u001B[?1049h\u001B[1;1HX")
            f.flush()
            val tuiBackground = 0xFF202830.toInt()
            val paletteDefault =
                edtCall {
                    val cache = f.view.renderCacheForTest
                    val attr =
                        TerminalRenderAttrs.pack(
                            backgroundKind = TerminalRenderColorKind.RGB,
                            backgroundValue = tuiBackground and 0xFFFFFF,
                        )
                    for (row in 0 until cache.rows) {
                        val offset = cache.rowOffset(row)
                        for (column in 0 until cache.columns) {
                            cache.attrWords[offset + column] = attr
                            cache.codeWords[offset + column] = ' '.code
                        }
                    }
                    cache.palette.defaultBackground
                }
            assertNotEquals(paletteDefault, tuiBackground)
            val oldImage = edtCall { paint(f.view) }
            val cellWidth = oldImage.width / 4
            val cellHeight = oldImage.height / 4
            // Simulate closing a side tool window: the component widens while the old frame stays cached.
            f.resizeComponent(8, 4)
            f.clock.now = 180L
            f.fireDeadline()
            f.flush()
            assertTrue(f.view.usesStaleAltResizePaintingForTest())
            val widened = edtCall { paint(f.view) }
            assertEquals(8 * cellWidth, widened.width)
            for (row in 0 until 4) {
                val y = row * cellHeight + cellHeight / 2
                assertEquals(
                    tuiBackground,
                    widened.getRGB(oldImage.width - 1, y),
                    "cached grid right edge row $row",
                )
                for (x in oldImage.width until widened.width) {
                    assertEquals(tuiBackground, widened.getRGB(x, y), "right continuation row $row x=$x")
                    assertNotEquals(paletteDefault, widened.getRGB(x, y), "no default band row $row x=$x")
                }
            }
        }
    }

    private fun startAltResizeHold(f: Fixture): FakeScheduler.Event {
        edtCall { f.view.size = f.view.preferredGridSize(10, 3) }
        f.bind()
        f.flush()
        f.connector.resizes.clear()
        f.feed("\u001B[?1049hALT-A")
        f.flush()
        assertTrue(f.view.renderCacheForTest.hasRetainableVisibleContent())
        f.resizeComponent(12, 3)
        f.clock.now = 180L
        f.fireDeadline()
        f.flush()
        assertTrue(f.view.altResizeEmptyHoldActiveForTest)
        assertTrue(f.view.usesStaleAltResizePaintingForTest())
        assertEquals(780L, f.view.altResizeEmptyHoldDeadlineForTest)
        return f.scheduler.events().last { it.delayMillis == 600L && it.due == 780L }
    }

    private class EmptyAltFrame(
        override val columns: Int,
        override val rows: Int,
        override val resizeSequence: Long,
        override val resizeCleared: Boolean,
        override val terminalColumns: Int = columns,
        override val terminalRows: Int = rows,
        override val bufferPhase: Long = 1L,
        private val hasText: Boolean = false,
        private val sparseResidual: Boolean = false,
        private val explicitBackgroundCellCount: Int = 0,
        private val contentCellCount: Int = 0,
    ) : TerminalRenderFrame {
        override val frameGeneration: Long = 1L
        override val structureGeneration: Long = 1L
        override val activeBuffer: TerminalRenderBufferKind = TerminalRenderBufferKind.ALTERNATE
        override val cursor: TerminalRenderCursor =
            TerminalRenderCursor(
                column = 0,
                row = 0,
                visible = false,
                blinking = false,
                shape = TerminalRenderCursorShape.BLOCK,
                generation = 1L,
            )

        override fun lineGeneration(row: Int): Long = 1L

        override fun lineWrapped(row: Int): Boolean = false

        override fun copyLine(
            row: Int,
            codeWords: IntArray,
            codeOffset: Int,
            attrWords: LongArray,
            attrOffset: Int,
            flags: IntArray,
            flagOffset: Int,
            extraAttrWords: LongArray?,
            extraAttrOffset: Int,
            hyperlinkIds: IntArray?,
            hyperlinkOffset: Int,
            clusterSink: io.github.ketraterm.render.api.TerminalRenderClusterSink?,
            clusterDataSink: io.github.ketraterm.render.api.TerminalRenderClusterDataSink?,
        ) {
            val sparseAttr =
                TerminalRenderAttrs.pack(
                    backgroundKind = TerminalRenderColorKind.RGB,
                    backgroundValue = 0,
                )
            for (column in 0 until columns) {
                val linear = row * columns + column
                val residualCell = sparseResidual && linear == 0
                val explicitCell =
                    residualCell ||
                        (explicitBackgroundCellCount > 0 && linear < explicitBackgroundCellCount)
                val textCell =
                    (hasText && linear == 0) ||
                        explicitCell ||
                        (contentCellCount > 0 && linear < contentCellCount)
                codeWords[codeOffset + column] = if (textCell) 'X'.code else 0
                attrWords[attrOffset + column] = if (explicitCell) sparseAttr else TerminalRenderAttrs.DEFAULT
                flags[flagOffset + column] = if (textCell) TerminalRenderCellFlags.CODEPOINT else TerminalRenderCellFlags.EMPTY
                extraAttrWords?.set(extraAttrOffset + column, TerminalRenderExtraAttrs.DEFAULT)
                hyperlinkIds?.set(hyperlinkOffset + column, 0)
            }
        }
    }

    private fun emptyAltFrameCache(
        columns: Int,
        rows: Int,
        sequence: Long,
        cleared: Boolean = false,
        terminalColumns: Int = columns,
        terminalRows: Int = rows,
        phase: Long = 1L,
        hasText: Boolean = false,
        sparseResidual: Boolean = false,
        explicitBackgroundCellCount: Int = 0,
        contentCellCount: Int = 0,
    ): TerminalRenderCache {
        val frame =
            EmptyAltFrame(
                columns = columns,
                rows = rows,
                resizeSequence = sequence,
                resizeCleared = cleared,
                terminalColumns = terminalColumns,
                terminalRows = terminalRows,
                bufferPhase = phase,
                hasText = hasText,
                sparseResidual = sparseResidual,
                explicitBackgroundCellCount = explicitBackgroundCellCount,
                contentCellCount = contentCellCount,
            )
        return TerminalRenderCache(columns, rows).also { it.accept(frame) }
    }

    private fun setRowEdgeAttributes(
        cache: TerminalRenderCache,
        rowAttributes: LongArray,
    ) {
        for (row in 0 until cache.rows) {
            val offset = cache.rowOffset(row)
            val attr = rowAttributes.getOrElse(row) { TerminalRenderAttrs.DEFAULT }
            for (column in 0 until cache.columns) {
                cache.attrWords[offset + column] =
                    if (column == cache.columns - 1) attr else TerminalRenderAttrs.DEFAULT
            }
        }
    }

    @Test
    fun `OSC 8 hyperlink space with visible presentation survives resize and stale paint redraws underline`() {
        val underlineColor = 0xffff0000.toInt()
        val presentation =
            SwingHyperlinkPresentation(
                normal = SwingHyperlinkStyle(underlineStyle = TerminalRenderUnderline.SINGLE, underlineArgb = underlineColor, underlineThickness = 2),
                isVisible = true,
            )
        val visibleSettings = settings().copy { it.osc8HyperlinkPresentation = presentation }
        Fixture(10, 3, settingsProvider = { visibleSettings }).use { f ->
            edtCall { f.view.size = f.view.preferredGridSize(10, 3) }
            f.bind()
            f.flush()
            f.connector.resizes.clear()
            // Default background/decorations with an OSC 8 hyperlink on a blank space.
            f.feed("\u001B[?1049h\u001B]8;;https://example.com/\u0007 \u001B]8;;\u0007")
            f.flush()
            assertTrue(f.view.renderCacheForTest.activeBuffer == io.github.ketraterm.render.api.TerminalRenderBufferKind.ALTERNATE)
            val context = f.view.hyperlinkPresentationContextForTest()
            assertNotNull(context.osc8Presentation.normal?.underlineStyle)
            assertTrue(context.osc8Presentation.isVisible)
            assertEquals(presentation, context.osc8Presentation)
            assertTrue(f.view.hasRetainableVisibleContentForTest())
            assertTrue(f.view.renderCacheForTest.hasRetainableVisibleContent(context))

            val normalImage = edtCall { paint(f.view) }
            val normalRedPixels = redPixels(normalImage, underlineColor)
            assertTrue(normalRedPixels.isNotEmpty(), "normal paint draws the configured OSC 8 underline")

            f.resizeComponent(12, 3)
            f.clock.now = 180L
            f.fireDeadline()
            f.flush()
            assertEquals(12 to 3, f.readGrid())
            assertEquals(10, f.view.renderCacheForTest.terminalColumns)
            assertEquals(3, f.view.renderCacheForTest.terminalRows)
            assertTrue(f.view.renderCacheForTest.hasRetainableVisibleContent(f.view.hyperlinkPresentationContextForTest()))
            assertTrue(f.view.usesStaleAltResizePaintingForTest())
            val staleContext = f.view.hyperlinkPresentationContextForTest()
            assertEquals(context.osc8Presentation, staleContext.osc8Presentation, "stale paint uses the same effective presentation")

            val staleImage = edtCall { paint(f.view) }
            for (point in normalRedPixels) {
                assertEquals(
                    underlineColor,
                    staleImage.getRGB(point.x, point.y),
                    "stale fallback redraws hyperlink underline at ${point.x},${point.y}",
                )
            }
        }
    }

    @Test
    fun `OSC 8 hyperlink space with non drawing presentation does not hold resize candidate`() {
        val hiddenSettings =
            settings().copy {
                it.osc8HyperlinkPresentation =
                    SwingHyperlinkPresentation(
                        normal = SwingHyperlinkStyle(underlineStyle = TerminalRenderUnderline.NONE),
                        isVisible = false,
                    )
            }
        Fixture(10, 3, settingsProvider = { hiddenSettings }).use { f ->
            edtCall { f.view.size = f.view.preferredGridSize(10, 3) }
            f.bind()
            f.flush()
            f.connector.resizes.clear()
            f.feed("\u001B[?1049h\u001B]8;;https://example.com/\u0007 \u001B]8;;\u0007")
            f.flush()
            assertTrue(f.view.renderCacheForTest.hasFrame)
            assertFalse(f.view.hyperlinkPresentationContextForTest().osc8Presentation.normal?.underlineStyle?.let {
                it != TerminalRenderUnderline.NONE
            } == true)
            assertFalse(f.view.hasRetainableVisibleContentForTest())
            assertFalse(f.view.renderCacheForTest.hasRetainableVisibleContent(f.view.hyperlinkPresentationContextForTest()))

            f.resizeComponent(12, 3)
            f.clock.now = 180L
            f.fireDeadline()
            f.flush()
            assertEquals(12 to 3, f.readGrid())
            assertEquals(12, f.view.renderCacheForTest.terminalColumns)
            assertEquals(3, f.view.renderCacheForTest.terminalRows)
            assertFalse(f.view.renderCacheForTest.hasRetainableVisibleContent(f.view.hyperlinkPresentationContextForTest()))
            assertFalse(f.view.usesStaleAltResizePaintingForTest())
        }
    }

    private fun redPixels(
        image: BufferedImage,
        color: Int,
    ): List<java.awt.Point> {
        val points = ArrayList<java.awt.Point>()
        for (y in 0 until image.height) {
            for (x in 0 until image.width) {
                if (image.getRGB(x, y) == color) points += java.awt.Point(x, y)
            }
        }
        return points
    }

    private fun paint(component: SwingTerminal): BufferedImage {
        val image = BufferedImage(component.width, component.height, BufferedImage.TYPE_INT_ARGB)
        val graphics = image.createGraphics()
        try {
            component.paint(graphics)
        } finally {
            graphics.dispose()
        }
        return image
    }
}
