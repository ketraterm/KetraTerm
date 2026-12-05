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
package io.github.ketraterm.workspace

import io.github.ketraterm.core.TerminalBuffers
import io.github.ketraterm.host.*
import io.github.ketraterm.input.api.TerminalInputEncoder
import io.github.ketraterm.input.event.TerminalFocusEvent
import io.github.ketraterm.input.event.TerminalKeyEvent
import io.github.ketraterm.input.event.TerminalMouseEvent
import io.github.ketraterm.input.event.TerminalPasteEvent
import io.github.ketraterm.input.policy.PasteControlPolicy
import io.github.ketraterm.parser.api.TerminalOutputParser
import io.github.ketraterm.protocol.NotificationLevel
import io.github.ketraterm.protocol.ShellIntegrationEvent
import io.github.ketraterm.protocol.ShellIntegrationMarker
import io.github.ketraterm.protocol.TerminalHostModeCapability
import io.github.ketraterm.pty.PtyEventListener
import io.github.ketraterm.render.api.TerminalColorPalette
import io.github.ketraterm.render.api.TerminalRenderFrameReader
import io.github.ketraterm.render.cache.TerminalRenderPublisher
import io.github.ketraterm.session.TerminalSession
import io.github.ketraterm.session.TerminalShellIntegrationFactory
import io.github.ketraterm.session.TerminalShellIntegrationState
import io.github.ketraterm.session.TerminalStartupCommand
import io.github.ketraterm.shell.integration.OscShellIntegration
import io.github.ketraterm.testkit.MockConnector
import io.github.ketraterm.transport.TerminalConnector
import io.github.ketraterm.transport.TerminalConnectorListener
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertAll
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.*
import kotlin.time.Duration.Companion.milliseconds

@OptIn(ExperimentalCoroutinesApi::class)
class TerminalWorkspaceTest {
    @Test
    fun `tab color publishes changed values on the setter thread and suppresses equal values`() {
        testSession().use { session ->
            val changes = ArrayList<String?>()
            val caller = Thread.currentThread()
            val tab =
                TerminalWorkspaceTab(
                    id = "color",
                    profile = TerminalProfile("p", "Profile", listOf("mock-shell")),
                    title = "Profile",
                    session = session,
                    onColorChanged = { changed, color ->
                        assertSame(caller, Thread.currentThread())
                        assertEquals(color, changed.color)
                        changes += color
                    },
                    onTitleChanged = { _, _ -> },
                    onCurrentWorkingDirectoryChanged = { _, _ -> },
                )
            assertNull(tab.color)
            tab.color = null
            tab.color = "#123456"
            tab.color = "#123456".toCharArray().concatToString()
            tab.color = "#abcdef"
            tab.color = null
            tab.color = null
            assertEquals(listOf("#123456", "#abcdef", null), changes)
            assertNull(tab.color)
        }
    }

    @Test
    fun `concurrent equal color replacements publish one change`() {
        testSession().use { session ->
            val changes = CopyOnWriteArrayList<String?>()
            val tab =
                TerminalWorkspaceTab(
                    id = "color",
                    profile = TerminalProfile("p", "Profile", listOf("mock-shell")),
                    title = "Profile",
                    session = session,
                    onColorChanged = { _, color -> changes += color },
                    onTitleChanged = { _, _ -> },
                    onCurrentWorkingDirectoryChanged = { _, _ -> },
                )
            Executors.newFixedThreadPool(2).use { workers ->
                val ready = CountDownLatch(2)
                val start = CountDownLatch(1)
                val writes =
                    List(2) {
                        workers.submit {
                            ready.countDown()
                            assertTrue(start.await(10, TimeUnit.SECONDS))
                            tab.color = "#123456"
                        }
                    }
                try {
                    assertTrue(ready.await(10, TimeUnit.SECONDS))
                } finally {
                    start.countDown()
                }
                writes.forEach { it.get(10, TimeUnit.SECONDS) }
            }
            assertEquals("#123456", tab.color)
            assertEquals(listOf<String?>("#123456"), changes.toList())
        }
    }

    @Test
    fun `color callback can wait for another thread to read and replace the color`() {
        testSession().use { session ->
            Executors.newSingleThreadExecutor().use { worker ->
                val changes = ArrayList<String?>()
                val tab =
                    TerminalWorkspaceTab(
                        id = "color",
                        profile = TerminalProfile("p", "Profile", listOf("mock-shell")),
                        title = "Profile",
                        session = session,
                        onColorChanged = { changed, color ->
                            changes += color
                            if (color == "#123456") {
                                worker
                                    .submit {
                                        assertEquals("#123456", changed.color)
                                        changed.color = null
                                    }.get(10, TimeUnit.SECONDS)
                            }
                        },
                        onTitleChanged = { _, _ -> },
                        onCurrentWorkingDirectoryChanged = { _, _ -> },
                    )
                tab.color = "#123456"
                assertNull(tab.color)
                assertEquals(listOf("#123456", null), changes)
            }
        }
    }

    @Test
    fun `workspace options reject retained row capacity overflow before opening a session`() {
        val original = TerminalWorkspaceOpenOptions()
        assertEquals(80, original.columns)
        assertEquals(24, original.rows)
        assertEquals(1000, original.maxHistory)
        for (rows in intArrayOf(1, 24, Int.MAX_VALUE)) {
            val boundary = Int.MAX_VALUE - rows
            val valid =
                original.copy {
                    it.rows = rows
                    it.maxHistory = boundary
                }
            assertEquals(boundary, valid.maxHistory)
            assertEquals(valid, valid.toBuilder().build())
            assertFailsWith<IllegalArgumentException> {
                TerminalWorkspaceOpenOptions.create {
                    it.rows = rows
                    it.maxHistory = boundary + 1
                }
            }
            assertFailsWith<IllegalArgumentException> { valid.copy { it.maxHistory = boundary + 1 } }
            val draft = valid.toBuilder()
            draft.maxHistory = boundary + 1
            assertFailsWith<IllegalArgumentException> { draft.build() }
        }
        assertEquals(0, original.copy { it.maxHistory = 0 }.maxHistory)
        assertEquals(1000, original.maxHistory)
    }

    @Test
    fun `first output observes the viewport accepted during tab publication`() = assertFirstOutputGeometry(resized = true)

    @Test
    fun `first output uses the initial geometry when publication does not resize`() = assertFirstOutputGeometry(resized = false)

    private fun assertFirstOutputGeometry(resized: Boolean) =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val recorded = MockConnector()
            val columns = if (resized) 133 else 80
            val rows = if (resized) 37 else 24
            val pixelReport = if (resized) "\u001b[4;740;1330t" else ""
            var publishedTab: TerminalWorkspaceTab? = null
            var firstOutput = false
            val connector =
                object : TerminalConnector by recorded {
                    override fun start(listener: TerminalConnectorListener) {
                        recorded.start(listener)
                        val tab = assertNotNull(publishedTab)
                        assertEquals(columns to rows, recorded.resizeCalls.last(), "Connector dimensions at first output")
                        tab.session.readRenderFrame { frame ->
                            assertEquals(columns, frame.columns, "Core columns at first output")
                            assertEquals(rows, frame.rows, "Core rows at first output")
                        }
                        val bytes = "\u001b[18t\u001b[14tX".encodeToByteArray()
                        listener.onBytes(bytes, 0, bytes.size)
                        firstOutput = true
                    }
                }
            val workspace =
                TerminalWorkspace(
                    listener =
                        object : TerminalWorkspaceListener {
                            override fun tabOpened(tab: TerminalWorkspaceTab) {
                                publishedTab = tab
                                if (resized) {
                                    // A provisional layout must not override the final viewport or its pixel metadata.
                                    assertNotNull(tab.session.tryResizeViewport(110, 32, 0, 1100, 640))
                                    assertNotNull(tab.session.tryResizeViewport(columns, rows, 0, 1330, 740))
                                }
                            }
                        },
                    sessionFactory = { _, options, _ ->
                        TerminalSession.create(
                            TerminalBuffers.create(options.columns, options.rows),
                            connector,
                            workerDispatcher = dispatcher,
                            ioDispatcher = dispatcher,
                            cleanupDispatcher = dispatcher,
                        )
                    },
                    workerDispatcher = dispatcher,
                )
            workspace.use {
                workspace.openTab(
                    TerminalProfile("startup", "Startup", listOf("unused")),
                    TerminalWorkspaceOpenOptions.create { it.showForegroundProcessName = false },
                )
                assertTrue(firstOutput)
                runCurrent()
                assertEquals("\u001b[8;$rows;${columns}t$pixelReport", recorded.writtenBytes.decodeToString())
            }
        }

    @Test
    fun `workspace geometry rejects widths below the terminal minimum at every construction boundary`() {
        val original = TerminalWorkspaceOpenOptions()
        for (columns in intArrayOf(Int.MIN_VALUE, -1, 0, 1)) {
            assertFailsWith<IllegalArgumentException> { TerminalWorkspaceOpenOptions.create { it.columns = columns } }
            assertFailsWith<IllegalArgumentException> { original.copy { it.columns = columns } }
            val draft = original.toBuilder()
            draft.columns = columns
            assertFailsWith<IllegalArgumentException> { draft.build() }
        }
        val minimum =
            original.copy { draft ->
                draft.columns = TerminalBuffers.MIN_WIDTH
                draft.rows = 1
            }
        assertEquals(TerminalBuffers.MIN_WIDTH, minimum.columns)
        assertEquals(1, minimum.rows)
        assertEquals(TerminalWorkspaceOpenOptions(), original)
    }

    @Test
    fun `workspace options reject negative mode capabilities at every construction boundary`() = assertInvalidModeCapabilities(-1)

    @Test
    fun `workspace options reject reserved mode capability bit at every construction boundary`() = assertInvalidModeCapabilities(1)

    @Test
    fun `workspace options reject unknown mode capability bit at every construction boundary`() =
        assertInvalidModeCapabilities(Integer.highestOneBit(TerminalHostModeCapability.ALL) shl 1)

    @Test
    fun `workspace options reject sign mode capability bit at every construction boundary`() = assertInvalidModeCapabilities(Int.MIN_VALUE)

    private fun assertInvalidModeCapabilities(capabilities: Int) {
        val defaults = TerminalWorkspaceOpenOptions()
        val original = defaults.copy { it.modeReportCapabilities = TerminalHostModeCapability.URGENT_BELL }
        val draft = original.toBuilder()
        draft.modeReportCapabilities = capabilities
        assertAll(
            {
                assertFailsWith<IllegalArgumentException>("create must reject $capabilities") {
                    TerminalWorkspaceOpenOptions.create { it.modeReportCapabilities = capabilities }
                }
            },
            {
                assertFailsWith<IllegalArgumentException>("copy must reject $capabilities") {
                    original.copy { it.modeReportCapabilities = capabilities }
                }
            },
            {
                assertFailsWith<IllegalArgumentException>("build must reject $capabilities") { draft.build() }
            },
            { assertEquals(0, defaults.modeReportCapabilities) },
            { assertEquals(TerminalHostModeCapability.URGENT_BELL, original.modeReportCapabilities) },
            { assertEquals(original, original.copy {}) },
        )
    }

    @Test
    fun `workspace options retain every valid mode capability subset through construction and updates`() {
        val defaults = TerminalWorkspaceOpenOptions()
        for (capabilities in 0..TerminalHostModeCapability.ALL) {
            if (capabilities and TerminalHostModeCapability.ALL.inv() != 0) continue
            val created = TerminalWorkspaceOpenOptions.create { it.modeReportCapabilities = capabilities }
            val copied = defaults.copy { it.modeReportCapabilities = capabilities }
            val draft = defaults.toBuilder()
            draft.modeReportCapabilities = capabilities
            val built = draft.build()
            draft.modeReportCapabilities = 0
            assertAll(
                { assertEquals(capabilities, created.modeReportCapabilities) },
                { assertEquals(capabilities, copied.modeReportCapabilities) },
                { assertEquals(capabilities, built.modeReportCapabilities) },
                { assertEquals(created, copied) },
                { assertEquals(created, built) },
                { assertEquals(0, defaults.modeReportCapabilities) },
            )
        }
    }

    @Test
    fun `closed workspace rejects new tabs before creating a session`() =
        runTest {
            var created = 0
            val workspace =
                TerminalWorkspace(
                    listener = TerminalWorkspaceListener.NONE,
                    sessionFactory = { _, _, _ ->
                        created++
                        testSession(dispatcher = StandardTestDispatcher(testScheduler))
                    },
                    workerDispatcher = StandardTestDispatcher(testScheduler),
                )
            workspace.close()
            assertFailsWith<IllegalStateException> {
                workspace.openTab(
                    TerminalProfile("test", "Test", listOf("unused")),
                    TerminalWorkspaceOpenOptions.create { draft ->
                        draft.columns = 80
                        draft.rows = 24
                        draft.treatAmbiguousAsWide = false
                        draft.maxHistory = 100
                    },
                )
            }
            assertEquals(0, created)
            assertTrue(workspace.tabSnapshot().isEmpty())
            assertFalse(workspace.isCoroutineScopeActive)
            workspace.close()
        }

    @Test
    fun `metadata callbacks target the attached tab and stop after removal`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            testSession(dispatcher = dispatcher).use { session ->
                var ptyListener: PtyEventListener? = null
                val delivered = mutableListOf<Pair<TerminalWorkspaceTab, String>>()
                val palette = TerminalColorPalette(isDark = false)
                val listener =
                    object : TerminalWorkspaceListener {
                        override fun paletteChanged(
                            tab: TerminalWorkspaceTab,
                            palette: TerminalColorPalette,
                        ) {
                            assertEquals(false, palette.isDark)
                            delivered += tab to "palette"
                        }

                        override fun hyperlinkRegistered(
                            tab: TerminalWorkspaceTab,
                            hyperlinkId: Int,
                            uri: String,
                            id: String?,
                        ) {
                            delivered += tab to "registered:$hyperlinkId:$uri:$id"
                        }

                        override fun hyperlinkRemoved(
                            tab: TerminalWorkspaceTab,
                            hyperlinkId: Int,
                        ) {
                            delivered += tab to "removed:$hyperlinkId"
                        }

                        override fun hyperlinksCleared(tab: TerminalWorkspaceTab) {
                            delivered += tab to "cleared"
                        }

                        override fun showNotification(
                            tab: TerminalWorkspaceTab,
                            title: String,
                            body: String,
                            level: NotificationLevel,
                        ) {
                            delivered += tab to "notification:$title:$body:$level"
                        }
                    }
                TerminalWorkspace(
                    listener,
                    { _, _, events ->
                        ptyListener = events
                        session
                    },
                    workerDispatcher = dispatcher,
                ).use { workspace ->
                    val tab =
                        workspace.openTab(
                            TerminalProfile("p", "Profile", listOf("mock")),
                            TerminalWorkspaceOpenOptions.create { draft ->
                                draft.columns = 80
                                draft.rows = 24
                                draft.treatAmbiguousAsWide = false
                                draft.maxHistory = 100
                            },
                        )
                    val events = requireNotNull(ptyListener)

                    fun emit() {
                        events.paletteChanged(session, palette)
                        events.hyperlinkRegistered(session, 1, "https://a", "key")
                        events.hyperlinkRemoved(session, 1)
                        events.hyperlinksCleared(session)
                        repeat(2) { events.showNotification(session, "title", "body", NotificationLevel.INFO) }
                    }
                    emit()
                    assertEquals(
                        listOf(
                            "palette",
                            "registered:1:https://a:key",
                            "removed:1",
                            "cleared",
                            "notification:title:body:INFO",
                            "notification:title:body:INFO",
                        ).map { tab to it },
                        delivered,
                    )
                    workspace.closeTab(tab.id)
                    emit()
                    assertEquals(6, delivered.size)
                }
            }
        }

    @Test
    fun `workspace tracks connector metadata applies live toggles and clears on remote exit`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val titles = mutableListOf<String>()
            val connector = RecordingConnector(foregroundName = "vim")
            val session = testSession(connector, dispatcher)
            TerminalWorkspace(
                listener =
                    object : TerminalWorkspaceListener {
                        override fun titleChanged(
                            tab: TerminalWorkspaceTab,
                            title: String,
                        ) {
                            titles += title
                        }
                    },
                sessionFactory = { _, _, _ -> session },
                workerDispatcher = dispatcher,
            ).use { workspace ->
                val tab =
                    workspace.openTab(
                        TerminalProfile("p1", "Profile", listOf("mock-shell")),
                        TerminalWorkspaceOpenOptions.create { draft ->
                            draft.columns = 80
                            draft.rows = 24
                            draft.treatAmbiguousAsWide = false
                            draft.maxHistory = 100
                            draft.showForegroundProcessName = false
                        },
                    )
                assertEquals("Profile", tab.title)
                runCurrent()
                assertEquals(0, connector.foregroundReads)
                tab.showForegroundProcessName = true
                runCurrent()
                assertEquals("vim", tab.title)
                assertEquals(listOf("vim"), titles)
                tab.showForegroundProcessName = false
                assertEquals("Profile", tab.title)
                runCurrent()
                val readsWhileDisabled = connector.foregroundReads
                advanceTimeBy(5_000.milliseconds)
                runCurrent()
                assertEquals(readsWhileDisabled, connector.foregroundReads)
                assertEquals(listOf("vim", "Profile"), titles)
                tab.showForegroundProcessName = true
                runCurrent()
                assertEquals("vim", tab.title)
                assertEquals(listOf("vim", "Profile", "vim"), titles)
                connector.simulateClosed(0)
                runCurrent()
                assertEquals(listOf("vim", "Profile", "vim", "Profile"), titles)
                assertTrue(session.isClosed)
                assertEquals("Profile", tab.title)
                val readsAtExit = connector.foregroundReads
                advanceTimeBy(5_000.milliseconds)
                runCurrent()
                assertEquals(readsAtExit, connector.foregroundReads)
            }
            runCurrent()
        }

    @Test
    fun `rapid process title toggle restores retained metadata without waiting for another process change`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val connector = RecordingConnector(foregroundName = "vim")
            val session = testSession(connector, dispatcher)
            TerminalWorkspace(
                listener = TerminalWorkspaceListener.NONE,
                sessionFactory = { _, _, _ -> session },
                workerDispatcher = dispatcher,
            ).use { workspace ->
                val tab =
                    workspace.openTab(
                        TerminalProfile("p1", "Profile", listOf("mock-shell")),
                        TerminalWorkspaceOpenOptions.create { draft ->
                            draft.columns = 80
                            draft.rows = 24
                            draft.treatAmbiguousAsWide = false
                            draft.maxHistory = 100
                        },
                    )
                runCurrent()
                assertEquals("vim", tab.title)
                assertEquals(1, connector.foregroundReads)
                tab.showForegroundProcessName = false
                assertEquals("Profile", tab.title)
                tab.showForegroundProcessName = true
                runCurrent()
                assertEquals("vim", tab.title)
                assertEquals(1, connector.foregroundReads)
                advanceTimeBy(1_000.milliseconds)
                runCurrent()
                assertEquals("vim", tab.title)
            }
            runCurrent()
        }

    @Test
    fun `reentrant tab close cannot select a removed tab`() = assertReentrantCloseSelection(closeRemainingTab = true)

    @Test
    fun `reentrant tab selection supersedes the outer close selection`() = assertReentrantCloseSelection(closeRemainingTab = false)

    private fun assertReentrantCloseSelection(closeRemainingTab: Boolean) =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val selections = mutableListOf<String>()
            lateinit var workspace: TerminalWorkspace
            lateinit var first: TerminalWorkspaceTab
            lateinit var closing: TerminalWorkspaceTab
            var replacement: TerminalWorkspaceTab? = null
            workspace =
                TerminalWorkspace(
                    listener =
                        object : TerminalWorkspaceListener {
                            override fun tabSelected(tabId: String) {
                                selections += tabId
                                assertEquals(
                                    tabId,
                                    workspace.selectedTab()?.id,
                                    "selection notifications must describe current workspace state",
                                )
                            }

                            override fun tabClosed(tabId: String) {
                                if (tabId != closing.id) return
                                if (closeRemainingTab) {
                                    workspace.closeTab(first.id)
                                } else {
                                    workspace.selectTab(requireNotNull(replacement).id)
                                }
                            }
                        },
                    sessionFactory = { _, _, _ -> testSession(dispatcher = dispatcher) },
                    workerDispatcher = dispatcher,
                )
            workspace.use {
                val options =
                    TerminalWorkspaceOpenOptions.create { draft ->
                        draft.columns = 80
                        draft.rows = 24
                        draft.treatAmbiguousAsWide = false
                        draft.maxHistory = 100
                        draft.showForegroundProcessName = false
                    }
                first = workspace.openTab(TerminalProfile("a", "First", listOf("mock-shell")), options)
                closing = workspace.openTab(TerminalProfile("b", "Closing", listOf("mock-shell")), options)
                if (!closeRemainingTab) {
                    workspace.openTab(TerminalProfile("c", "Adjacent", listOf("mock-shell")), options)
                    replacement = first
                    workspace.selectTab(closing.id)
                }
                selections.clear()

                workspace.closeTab(closing.id)

                val selectedId = if (closeRemainingTab) null else requireNotNull(replacement).id
                assertEquals(selectedId, workspace.selectedTab()?.id)
                assertEquals(listOfNotNull(selectedId), selections, "reentrant selection supersedes the outer close notification")
                if (closeRemainingTab) assertTrue(workspace.tabSnapshot().isEmpty())
            }
            runCurrent()
        }

    @Test
    fun `process title listener failure preserves shell observation and remote closure delivery`() =
        verifyProcessTitleFailure(IllegalStateException("host title notification failed"))

    @Test
    fun `process title listener error preserves shell observation and remote closure delivery`() =
        verifyProcessTitleFailure(AssertionError("host title notification failed"))

    @Test
    fun `process title listener cancellation preserves shell observation and remote closure delivery`() =
        verifyProcessTitleFailure(kotlinx.coroutines.CancellationException("host title notification cancelled"))

    private fun verifyProcessTitleFailure(failure: Throwable) {
        var lifecycleAssertionsCompleted = false
        try {
            runTest {
                val dispatcher = StandardTestDispatcher(testScheduler)
                val connector = RecordingConnector(foregroundName = "vim")
                val state = TerminalShellIntegrationState()
                val session =
                    testSession(
                        connector = connector,
                        dispatcher = dispatcher,
                        shellIntegration = TerminalShellIntegrationFactory.host(state),
                    )
                val directories = mutableListOf<String>()
                val closedTabIds = mutableListOf<String>()
                var titleFailureDelivered = false
                TerminalWorkspace(
                    listener =
                        object : TerminalWorkspaceListener {
                            override fun titleChanged(
                                tab: TerminalWorkspaceTab,
                                title: String,
                            ) {
                                if (title == "vim" && !titleFailureDelivered) {
                                    titleFailureDelivered = true
                                    throw failure
                                }
                            }

                            override fun currentWorkingDirectoryChanged(
                                tab: TerminalWorkspaceTab,
                                uri: String,
                            ) {
                                directories += uri
                            }

                            override fun sessionClosed(
                                tab: TerminalWorkspaceTab,
                                exitCode: Int?,
                                failure: Throwable?,
                            ) {
                                assertEquals(7, exitCode)
                                assertNull(failure)
                                closedTabIds += tab.id
                            }
                        },
                    sessionFactory = { _, _, _ -> session },
                    workerDispatcher = dispatcher,
                ).use { workspace ->
                    val tab =
                        workspace.openTab(
                            TerminalProfile("p1", "Profile", listOf("mock-shell")),
                            TerminalWorkspaceOpenOptions.create { draft ->
                                draft.columns = 80
                                draft.rows = 24
                                draft.treatAmbiguousAsWide = false
                                draft.maxHistory = 100
                            },
                        )
                    runCurrent()
                    assertTrue(titleFailureDelivered, "foreground metadata must exercise the failing host callback")
                    assertFalse(session.isClosed, "a presentation callback must not terminate the terminal process")

                    state.recordCurrentWorkingDirectory("file:///home/user/project")
                    connector.simulateClosed(7)
                    runCurrent()

                    assertAll(
                        { assertEquals(listOf("file:///home/user/project"), directories) },
                        { assertEquals("file:///home/user/project", tab.currentWorkingDirectoryUri) },
                        { assertEquals(listOf(tab.id), closedTabIds, "host notification failure must not detach lifecycle observation") },
                    )
                }
                runCurrent()
                lifecycleAssertionsCompleted = true
            }
        } catch (reported: Throwable) {
            // Optional diagnostics may propagate; accept only the injected report after assertions and teardown.
            if (reported !== failure || !lifecycleAssertionsCompleted || reported.suppressed.isNotEmpty()) throw reported
        }
    }

    @Test
    fun `process titles preserve custom application and directory precedence`() {
        testSession().use { session ->
            val titles = mutableListOf<String>()
            val tab =
                TerminalWorkspaceTab(
                    "t1",
                    TerminalProfile("p1", "Profile", listOf("mock-shell")),
                    "Profile",
                    session,
                    { _, _ -> },
                    { _, title -> titles += title },
                    { _, _ -> },
                )
            tab.updateForegroundProcessName("mock-shell")
            assertEquals("Profile", tab.title)
            tab.updateCurrentWorkingDirectoryUri("file:///work/project")
            tab.updateForegroundProcessName("vim")
            assertEquals("vim", tab.title)
            tab.updateForegroundProcessName("vim")
            assertEquals(listOf("project", "vim"), titles)
            tab.updateDynamicTitle("Editor")
            tab.updateForegroundProcessName("git")
            assertEquals("Editor", tab.title)
            tab.customTitle = "Mine"
            tab.updateDynamicTitle("Build")
            tab.updateForegroundProcessName(null)
            assertEquals("Mine", tab.title)
            tab.customTitle = null
            assertEquals("Build", tab.title)
            tab.updateDynamicTitle("mock-shell")
            assertEquals("project", tab.title)
            tab.updateForegroundProcessName("git")
            assertEquals("git", tab.title)
            tab.updateForegroundProcessName(null)
            assertEquals("project", tab.title)
            assertEquals(listOf("project", "vim", "Editor", "Mine", "Build", "project", "git", "project"), titles)
        }
    }

    @Test
    fun `process titles are sanitized bounded and ignored when disabled or closed`() {
        testSession().use { session ->
            val tab =
                TerminalWorkspaceTab(
                    "t1",
                    TerminalProfile("p1", "Profile", listOf("mock-shell")),
                    "Profile",
                    session,
                    { _, _ -> },
                    { _, _ -> },
                    { _, _ -> },
                )
            tab.updateForegroundProcessName("  vi\u001b\u202Em  ")
            assertEquals("vim", tab.title)
            tab.updateForegroundProcessName("x".repeat(300))
            assertEquals("x".repeat(256), tab.title)
            tab.showForegroundProcessName = false
            assertEquals("Profile", tab.title)
            tab.updateForegroundProcessName("git")
            assertEquals("Profile", tab.title)
            tab.showForegroundProcessName = true
            assertEquals("Profile", tab.title)
            tab.updateForegroundProcessName("git")
            assertEquals("git", tab.title)
            session.close()
            tab.updateForegroundProcessName("stale")
            assertEquals("Profile", tab.title)
        }
    }

    @Test
    fun `column mode notifications reach only the owning open tab`() {
        val session = testSession()
        lateinit var events: PtyEventListener
        var requestedTab: TerminalWorkspaceTab? = null
        TerminalWorkspace(
            listener =
                object : TerminalWorkspaceListener {
                    override fun columnModeChanged(
                        tab: TerminalWorkspaceTab,
                        rows: Int,
                        columns: Int,
                    ) {
                        requestedTab = tab
                        assertEquals(24, rows)
                        assertEquals(132, columns)
                    }
                },
            sessionFactory =
                { _, _, listener ->
                    events = listener
                    session
                },
        ).use { workspace ->
            val tab =
                workspace.openTab(
                    TerminalProfile("test", "Test", listOf("unused-shell")),
                    TerminalWorkspaceOpenOptions.create { draft ->
                        draft.columns = 80
                        draft.rows = 24
                        draft.treatAmbiguousAsWide = false
                        draft.maxHistory = 100
                    },
                )
            events.columnModeChanged(session, 24, 132)
            assertSame(tab, requestedTab)
            workspace.closeTab(tab.id)
            requestedTab = null
            events.columnModeChanged(session, 24, 132)
            assertNull(requestedTab)
        }
    }

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun `startup cancellation is delivered once with its owning tab even before observer starts`() =
        runTest {
            val session =
                TerminalSession.create(
                    terminal = TerminalBuffers.create(80, 24),
                    connector = RecordingConnector(),
                    startupCommand = TerminalStartupCommand("echo ready"),
                    shellIntegration = OscShellIntegration,
                    workerDispatcher = StandardTestDispatcher(testScheduler),
                )
            val cancellations = mutableListOf<String>()
            TerminalWorkspace(
                listener =
                    object : TerminalWorkspaceListener {
                        override fun startupCommandCancelled(tab: TerminalWorkspaceTab) {
                            cancellations += tab.id
                        }
                    },
                sessionFactory = { _, _, _ -> session },
                workerDispatcher = StandardTestDispatcher(testScheduler),
            ).use { workspace ->
                val tab =
                    workspace.openTab(
                        TerminalProfile("test", "Test", listOf("unused-shell")),
                        TerminalWorkspaceOpenOptions.create { draft ->
                            draft.columns = 80
                            draft.rows = 24
                            draft.treatAmbiguousAsWide = false
                            draft.maxHistory = 100
                        },
                    )
                session.encodePaste(TerminalPasteEvent("user command"))
                runCurrent()
                assertEquals(listOf(tab.id), cancellations)
                session.encodePaste(TerminalPasteEvent("more input"))
                runCurrent()
                assertEquals(listOf(tab.id), cancellations)
            }
            runCurrent()
        }

    @Test
    fun testTabTitleRenamingAndPrecedence() {
        val session = testSession()

        var titleChangedCount = 0
        var lastTitle: String? = null

        val tab =
            TerminalWorkspaceTab(
                id = "t1",
                profile = TerminalProfile("p1", "Profile 1", listOf("mock-shell")),
                title = "Initial Dynamic",
                session = session,
                onColorChanged = { _, _ -> },
                onTitleChanged = { _, t ->
                    titleChangedCount++
                    lastTitle = t
                },
                onCurrentWorkingDirectoryChanged = { _, _ -> },
            )

        // 1. Initial state
        assertEquals("Initial Dynamic", tab.title)
        assertNull(tab.customTitle)

        // 2. Setting custom title takes precedence and fires callback
        tab.customTitle = "My Custom Name"
        assertEquals("My Custom Name", tab.title)
        assertEquals("My Custom Name", lastTitle)
        assertEquals(1, titleChangedCount)

        // 3. Dynamic title changes while custom title is set: should NOT fire callback or change visible title
        tab.updateDynamicTitle("PTY Title 1")
        assertEquals("My Custom Name", tab.title)
        assertEquals("My Custom Name", lastTitle)
        assertEquals(1, titleChangedCount)

        // 4. Clearing custom title reverts back to the dynamic title and fires callback
        tab.customTitle = null
        assertEquals("PTY Title 1", tab.title)
        assertEquals("PTY Title 1", lastTitle)
        assertEquals(2, titleChangedCount)

        // 5. Dynamic title changes while custom title is null: should update title and fire callback
        tab.updateDynamicTitle("PTY Title 2")
        assertEquals("PTY Title 2", tab.title)
        assertEquals("PTY Title 2", lastTitle)
        assertEquals(3, titleChangedCount)
    }

    @Test
    fun `current working directory is stored forwarded coalesced and used as title fallback`() =
        runTest {
            var capturedEventListener: PtyEventListener? = null
            val state = TerminalShellIntegrationState()
            val dispatcher = StandardTestDispatcher(testScheduler)
            val session = testSession(dispatcher = dispatcher, shellIntegration = TerminalShellIntegrationFactory.host(state))
            val directoryEvents = mutableListOf<Pair<String, String>>()
            val titleEvents = mutableListOf<String>()
            val workspace =
                TerminalWorkspace(
                    listener =
                        object : TerminalWorkspaceListener {
                            override fun currentWorkingDirectoryChanged(
                                tab: TerminalWorkspaceTab,
                                uri: String,
                            ) {
                                assertEquals(uri, tab.currentWorkingDirectoryUri)
                                directoryEvents += tab.id to uri
                            }

                            override fun titleChanged(
                                tab: TerminalWorkspaceTab,
                                title: String,
                            ) {
                                titleEvents += title
                            }
                        },
                    sessionFactory =
                        { _, _, eventListener ->
                            capturedEventListener = eventListener
                            session
                        },
                    workerDispatcher = dispatcher,
                )
            val tab =
                workspace.openTab(
                    profile = TerminalProfile("p1", "Profile 1", listOf("mock-shell")),
                    options =
                        TerminalWorkspaceOpenOptions.create { draft ->
                            draft.columns = 80
                            draft.rows = 24
                            draft.treatAmbiguousAsWide = false
                            draft.maxHistory = 100
                        },
                )
            val eventListener = requireNotNull(capturedEventListener)

            state.recordCurrentWorkingDirectory("file:///home/user/My%20Project")
            runCurrent()
            state.recordCurrentWorkingDirectory("file:///home/user/My%20Project")
            runCurrent()

            assertEquals("file:///home/user/My%20Project", tab.currentWorkingDirectoryUri)
            assertEquals("My Project", tab.title)
            assertEquals(listOf(tab.id to "file:///home/user/My%20Project"), directoryEvents)
            assertEquals(listOf("My Project"), titleEvents)

            eventListener.windowTitleChanged(session, "Build")
            state.recordCurrentWorkingDirectory("file:///home/user/Other")
            runCurrent()
            assertEquals("Build", tab.title)

            eventListener.windowTitleChanged(session, "")
            assertEquals("Other", tab.title)
            eventListener.currentWorkingDirectoryChanged(session, "file:///unselected-osc-directory")
            runCurrent()
            assertEquals("file:///home/user/Other", tab.currentWorkingDirectoryUri)
            workspace.close()
            runCurrent()
        }

    @Test
    fun `workspace open options carry paste sanitization profile default`() {
        val session = testSession()
        var capturedOptions: TerminalWorkspaceOpenOptions? = null
        val workspace =
            TerminalWorkspace(
                listener = TerminalWorkspaceListener.NONE,
                sessionFactory =
                    { _, options, _ ->
                        capturedOptions = options
                        session
                    },
            )

        workspace.openTab(
            profile = TerminalProfile("p1", "Profile 1", listOf("mock-shell")),
            options =
                TerminalWorkspaceOpenOptions.create { draft ->
                    draft.columns = 80
                    draft.rows = 24
                    draft.treatAmbiguousAsWide = false
                    draft.maxHistory = 100
                    draft.pasteControlPolicy = PasteControlPolicy.STRIP_C0_EXCEPT_TAB_CR_LF
                },
        )

        assertEquals(
            PasteControlPolicy.STRIP_C0_EXCEPT_TAB_CR_LF,
            capturedOptions?.pasteControlPolicy,
        )
    }

    @Test
    fun `launch executable window title is ignored so directory fallback remains visible`() {
        val tab =
            TerminalWorkspaceTab(
                id = "t1",
                profile =
                    TerminalProfile(
                        id = "windows-powershell",
                        displayName = "Windows PowerShell",
                        command = listOf("C:\\Windows\\System32\\WindowsPowerShell\\v1.0\\powershell.exe", "-NoLogo"),
                    ),
                title = "Windows PowerShell",
                session = testSession(),
                onColorChanged = { _, _ -> },
                onTitleChanged = { _, _ -> },
                onCurrentWorkingDirectoryChanged = { _, _ -> },
            )

        tab.updateCurrentWorkingDirectoryUri("file:///C:/Users/gagik")
        tab.updateDynamicTitle("C:\\WINDOWS\\System32\\WindowsPowerShell\\v1.0\\powershell.exe")

        assertEquals("gagik", tab.title)
    }

    @Test
    fun `application window title still overrides directory fallback`() {
        val tab =
            TerminalWorkspaceTab(
                id = "t1",
                profile =
                    TerminalProfile(
                        id = "windows-powershell",
                        displayName = "Windows PowerShell",
                        command = listOf("powershell.exe", "-NoLogo"),
                    ),
                title = "Windows PowerShell",
                session = testSession(),
                onColorChanged = { _, _ -> },
                onTitleChanged = { _, _ -> },
                onCurrentWorkingDirectoryChanged = { _, _ -> },
            )

        tab.updateCurrentWorkingDirectoryUri("file:///C:/Users/gagik")
        tab.updateDynamicTitle("nvim")

        assertEquals("nvim", tab.title)
    }

    @Test
    fun `directory title fallback strips encoded control and format characters`() {
        val tab =
            TerminalWorkspaceTab(
                id = "t1",
                profile = TerminalProfile("p1", "Profile 1", listOf("mock-shell")),
                title = "Profile 1",
                session = testSession(),
                onColorChanged = { _, _ -> },
                onTitleChanged = { _, _ -> },
                onCurrentWorkingDirectoryChanged = { _, _ -> },
            )

        tab.updateCurrentWorkingDirectoryUri("file:///tmp/safe%1B%0A%E2%80%AEname")

        assertEquals("safename", tab.title)
        assertTrue(tab.title.none(Char::isISOControl))
    }

    @Test
    fun testShellIntegrationMarkerIsForwardedWithOwningTab() {
        var capturedEventListener: PtyEventListener? = null
        val session = testSession()
        val markerEvents = mutableListOf<Pair<String, ShellIntegrationEvent>>()
        val workspace =
            TerminalWorkspace(
                listener =
                    object : TerminalWorkspaceListener {
                        override fun shellIntegrationMarker(
                            tab: TerminalWorkspaceTab,
                            event: ShellIntegrationEvent,
                        ) {
                            markerEvents += tab.id to event
                        }
                    },
                sessionFactory =
                    { _, _, eventListener ->
                        capturedEventListener = eventListener
                        session
                    },
            )
        val tab =
            workspace.openTab(
                profile = TerminalProfile("p1", "Profile 1", listOf("mock-shell")),
                options =
                    TerminalWorkspaceOpenOptions.create { draft ->
                        draft.columns = 80
                        draft.rows = 24
                        draft.treatAmbiguousAsWide = false
                        draft.maxHistory = 100
                    },
            )
        val event = ShellIntegrationEvent(ShellIntegrationMarker.COMMAND_FINISHED, exitCode = 2)

        capturedEventListener!!.shellIntegrationMarker(session, event)

        assertEquals(listOf(tab.id to event), markerEvents)
    }

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun `remote session close is forwarded with owning tab and exit code`() =
        runTest {
            val connector = RecordingConnector()
            val session = testSession(connector, StandardTestDispatcher(testScheduler))
            val closeEvents = mutableListOf<Triple<String, Int?, Throwable?>>()
            val workspace =
                TerminalWorkspace(
                    listener =
                        object : TerminalWorkspaceListener {
                            override fun sessionClosed(
                                tab: TerminalWorkspaceTab,
                                exitCode: Int?,
                                failure: Throwable?,
                            ) {
                                closeEvents += Triple(tab.id, exitCode, failure)
                            }
                        },
                    sessionFactory = { _, _, _ -> session },
                    workerDispatcher = StandardTestDispatcher(testScheduler),
                )
            val tab =
                workspace.openTab(
                    profile = TerminalProfile("p1", "Profile 1", listOf("mock-shell")),
                    options =
                        TerminalWorkspaceOpenOptions.create { draft ->
                            draft.columns = 80
                            draft.rows = 24
                            draft.treatAmbiguousAsWide = false
                            draft.maxHistory = 100
                        },
                )

            connector.simulateClosed(1)
            runCurrent()

            assertEquals(listOf(Triple<String, Int?, Throwable?>(tab.id, 1, null)), closeEvents)
            workspace.close()
        }

    @Test
    fun `local workspace close is not forwarded as remote session close`() {
        val session = testSession(RecordingConnector())
        val closeEvents = mutableListOf<String>()
        val workspace =
            TerminalWorkspace(
                listener =
                    object : TerminalWorkspaceListener {
                        override fun sessionClosed(
                            tab: TerminalWorkspaceTab,
                            exitCode: Int?,
                            failure: Throwable?,
                        ) {
                            closeEvents += tab.id
                        }
                    },
                sessionFactory = { _, _, _ -> session },
            )
        val tab =
            workspace.openTab(
                profile = TerminalProfile("p1", "Profile 1", listOf("mock-shell")),
                options =
                    TerminalWorkspaceOpenOptions.create { draft ->
                        draft.columns = 80
                        draft.rows = 24
                        draft.treatAmbiguousAsWide = false
                        draft.maxHistory = 100
                    },
            )
        assertTrue(workspace.isCoroutineScopeActive)
        assertEquals(1, workspace.sessionCollectionCount)

        workspace.closeTab(tab.id)

        assertEquals(emptyList(), closeEvents)
        assertEquals(0, workspace.sessionCollectionCount)
        workspace.close()
        assertFalse(workspace.isCoroutineScopeActive)
    }

    @Test
    fun `allowed clipboard write is forwarded with owning tab`() {
        var capturedEventListener: PtyEventListener? = null
        val session = testSession()
        val clipboardEvents = mutableListOf<Pair<String, TerminalClipboardWriteEvent>>()
        val workspace =
            TerminalWorkspace(
                listener =
                    object : TerminalWorkspaceListener {
                        override fun terminalClipboardWrite(
                            tab: TerminalWorkspaceTab,
                            event: TerminalClipboardWriteEvent,
                        ) {
                            clipboardEvents += tab.id to event
                        }
                    },
                sessionFactory =
                    { _, _, eventListener ->
                        capturedEventListener = eventListener
                        session
                    },
            )
        val tab =
            workspace.openTab(
                profile = TerminalProfile("p1", "Profile 1", listOf("mock-shell")),
                options =
                    TerminalWorkspaceOpenOptions.create { draft ->
                        draft.columns = 80
                        draft.rows = 24
                        draft.treatAmbiguousAsWide = false
                        draft.maxHistory = 100
                    },
            )
        val event = testClipboardWriteEvent()

        capturedEventListener!!.terminalClipboardWrite(session, event)

        assertEquals(listOf(tab.id to event), clipboardEvents)
    }

    @Test
    fun `clipboard prompt is forwarded with owning tab`() {
        var capturedEventListener: PtyEventListener? = null
        val session = testSession()
        val clipboardEvents = mutableListOf<Pair<String, TerminalClipboardPromptEvent>>()
        val workspace =
            TerminalWorkspace(
                listener =
                    object : TerminalWorkspaceListener {
                        override fun terminalClipboardPrompt(
                            tab: TerminalWorkspaceTab,
                            event: TerminalClipboardPromptEvent,
                        ) {
                            clipboardEvents += tab.id to event
                        }
                    },
                sessionFactory =
                    { _, _, eventListener ->
                        capturedEventListener = eventListener
                        session
                    },
            )
        val tab =
            workspace.openTab(
                profile = TerminalProfile("p1", "Profile 1", listOf("mock-shell")),
                options =
                    TerminalWorkspaceOpenOptions.create { draft ->
                        draft.columns = 80
                        draft.rows = 24
                        draft.treatAmbiguousAsWide = false
                        draft.maxHistory = 100
                    },
            )
        val event = testClipboardPromptEvent()

        capturedEventListener!!.terminalClipboardPrompt(session, event)

        assertEquals(listOf(tab.id to event), clipboardEvents)
    }

    @Test
    fun `workspace shutdown attempts every cleanup despite connector failure`() = assertWorkspaceShutdown("connector")

    @Test
    fun `workspace shutdown attempts every cleanup despite listener failure`() = assertWorkspaceShutdown("listener")

    @Test
    fun `workspace shutdown attempts every cleanup and preserves connector and listener failures`() = assertWorkspaceShutdown("both")

    private fun assertWorkspaceShutdown(failureSource: String) =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val connectorFailure = IllegalStateException("connector close failed")
            val listenerFailure = IllegalStateException("tab closed listener failed")
            val closeCalls = IntArray(2)
            val closedTabIds = mutableListOf<String>()
            var failingTabId: String? = null
            val sessions =
                List(2) { index ->
                    testSession(
                        connector =
                            object : TerminalConnector by NoOpConnector {
                                override fun close() {
                                    closeCalls[index]++
                                    if (index == 1 && failureSource != "listener") throw connectorFailure
                                }
                            },
                        dispatcher = dispatcher,
                    )
                }
            var nextSession = 0
            val workspace =
                TerminalWorkspace(
                    listener =
                        object : TerminalWorkspaceListener {
                            override fun tabClosed(tabId: String) {
                                closedTabIds += tabId
                                if (tabId == failingTabId && failureSource != "connector") throw listenerFailure
                            }
                        },
                    sessionFactory = { _, _, _ -> sessions[nextSession++] },
                    workerDispatcher = dispatcher,
                )
            try {
                val tabs =
                    List(2) { index ->
                        workspace.openTab(
                            TerminalProfile("p$index", "Profile $index", listOf("mock-shell")),
                            TerminalWorkspaceOpenOptions.create { draft ->
                                draft.columns = 80
                                draft.rows = 24
                                draft.treatAmbiguousAsWide = false
                                draft.maxHistory = 100
                                draft.showForegroundProcessName = false
                            },
                        )
                    }
                failingTabId = tabs.last().id
                runCurrent()
                val reported = assertFailsWith<IllegalStateException> { workspace.close() }
                runCurrent()
                assertTrue(workspace.tabSnapshot().isEmpty(), "all tabs must be removed despite failed cleanup")
                assertTrue(sessions.all { it.isClosed }, "all sessions must receive shutdown")
                assertContentEquals(intArrayOf(1, 1), closeCalls)
                assertEquals(tabs.map { it.id }.toSet(), closedTabIds.toSet())
                assertEquals(tabs.size, closedTabIds.size, "each tab must receive one close notification")
                assertFalse(workspace.isCoroutineScopeActive)
                assertEquals(0, workspace.sessionCollectionCount)
                if (failureSource == "listener") {
                    assertSame(listenerFailure, reported)
                } else {
                    assertSame(connectorFailure, reported)
                    if (failureSource == "both") assertTrue(listenerFailure in reported.suppressed)
                }
                workspace.close()
                assertContentEquals(intArrayOf(1, 1), closeCalls)
                assertEquals(tabs.size, closedTabIds.size)
            } finally {
                try {
                    workspace.close()
                } finally {
                    sessions.forEach { session -> runCatching { session.close() } }
                    runCurrent()
                }
            }
        }

    private fun testClipboardWriteEvent(): TerminalClipboardWriteEvent {
        val text = "copied"
        return TerminalClipboardWriteEvent(
            selection = "c",
            text = text,
            audit =
                TerminalClipboardAuditEvent(
                    operation = TerminalClipboardOperation.WRITE,
                    selection = "c",
                    encodedLength = 8,
                    decodedBytes = text.encodeToByteArray().size,
                    maxDecodedBytes = 1024,
                    decision = TerminalClipboardDecision.ALLOWED_BY_POLICY,
                ),
        )
    }

    private fun testClipboardPromptEvent(): TerminalClipboardPromptEvent {
        val text = "prompted"
        return TerminalClipboardPromptEvent(
            selection = "c",
            text = text,
            audit =
                TerminalClipboardAuditEvent(
                    operation = TerminalClipboardOperation.WRITE,
                    selection = "c",
                    encodedLength = 8,
                    decodedBytes = text.encodeToByteArray().size,
                    maxDecodedBytes = 1024,
                    decision = TerminalClipboardDecision.PROMPT_REQUIRED,
                ),
        )
    }

    private fun testSession(
        connector: TerminalConnector = NoOpConnector,
        dispatcher: CoroutineDispatcher = StandardTestDispatcher(),
        shellIntegration: TerminalShellIntegrationFactory? = null,
    ): TerminalSession {
        val terminal = TerminalBuffers.create(width = 80, height = 24, maxHistory = 100)
        return TerminalSession(
            terminal = terminal,
            renderPublisher = TerminalRenderPublisher(80, 24),
            renderReader = terminal as TerminalRenderFrameReader,
            responseReader = terminal,
            connector = connector,
            parser = NoOpParser,
            inputEncoderFactory = { _, _, _ -> object : TerminalInputEncoder by NoOpInputEncoder {} },
            workerDispatcher = dispatcher,
            ioDispatcher = dispatcher,
            shellIntegration = shellIntegration,
        )
    }

    private object NoOpConnector : TerminalConnector {
        override fun start(listener: TerminalConnectorListener) = Unit

        override fun write(
            bytes: ByteArray,
            offset: Int,
            length: Int,
        ) = Unit

        override fun resize(
            columns: Int,
            rows: Int,
        ) = Unit

        override fun close() = Unit
    }

    private class RecordingConnector(
        private val foregroundName: String? = null,
    ) : TerminalConnector {
        private var listener: TerminalConnectorListener? = null
        var foregroundReads = 0
            private set

        override fun foregroundProcessName(): String? {
            foregroundReads++
            return foregroundName
        }

        override fun start(listener: TerminalConnectorListener) {
            this.listener = listener
        }

        override fun write(
            bytes: ByteArray,
            offset: Int,
            length: Int,
        ) = Unit

        override fun resize(
            columns: Int,
            rows: Int,
        ) = Unit

        override fun close() = Unit

        fun simulateClosed(exitCode: Int?) {
            checkNotNull(listener).onClosed(exitCode)
        }
    }

    private object NoOpParser : TerminalOutputParser {
        override fun accept(
            bytes: ByteArray,
            offset: Int,
            length: Int,
        ) = Unit

        override fun acceptByte(byteValue: Int) = Unit

        override fun endOfInput() = Unit

        override fun reset() = Unit
    }

    private object NoOpInputEncoder : TerminalInputEncoder {
        override fun setInputPolicy(policy: io.github.ketraterm.input.policy.TerminalInputPolicy) = Unit

        override fun encodeKey(event: TerminalKeyEvent) = Unit

        override fun encodePaste(event: TerminalPasteEvent) = Unit

        override fun encodeFocus(event: TerminalFocusEvent) = Unit

        override fun encodeMouse(event: TerminalMouseEvent) = Unit
    }
}
