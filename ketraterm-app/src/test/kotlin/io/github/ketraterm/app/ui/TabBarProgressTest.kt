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
package io.github.ketraterm.app.ui

import io.github.ketraterm.protocol.TerminalProgramBlockingKind
import io.github.ketraterm.protocol.TerminalProgramState
import io.github.ketraterm.protocol.TerminalProgramStatus
import io.github.ketraterm.protocol.TerminalProgressState
import io.github.ketraterm.session.TerminalProgress
import io.github.ketraterm.workspace.TerminalProfileKind
import org.junit.jupiter.api.Test
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import javax.swing.SwingUtilities
import kotlin.test.assertEquals

class TabBarProgressTest {
    @Test
    fun `selected accessible progress follows tab selection without changing labels`() =
        onEdt {
            val bar = TabBar({}, {}, {}, { _, _ -> }, { _, _ -> }, { _, _ -> })
            bar.addTab(TabEntry("first", "First", TerminalProfileKind.DEFAULT))
            bar.addTab(TabEntry("second", "Second", TerminalProfileKind.DEFAULT))
            bar.updateProgress("first", TerminalProgress(TerminalProgressState.NORMAL, 25))
            bar.updateProgress("second", TerminalProgress(TerminalProgressState.WARNING, 75))
            bar.selectTab("first")
            assertEquals("First", bar.selectedTitle())
            assertEquals("[25%] First", bar.accessibleContext.accessibleDescription)
            bar.selectTab("second")
            assertEquals("Second", bar.selectedTitle())
            assertEquals("[Warning 75%] Second", bar.accessibleContext.accessibleDescription)
            bar.closeProgressAnimation()
        }

    @Test
    fun `progress decorates display without becoming part of the editable title`() =
        onEdt {
            val entry = TabEntry("build", "Build", TerminalProfileKind.DEFAULT)
            val bar = TabBar({}, {}, {}, { _, _ -> }, { _, _ -> }, { _, _ -> })
            bar.addTab(entry)
            assertEquals("Build", entry.displayTitle)
            bar.updateProgress("build", TerminalProgress(TerminalProgressState.NORMAL, 50))
            assertEquals("Build", entry.title)
            assertEquals("[50%] Build", entry.displayTitle)
            bar.updateTitle("build", "Renamed")
            assertEquals("[50%] Renamed", entry.displayTitle)
            assertEquals("Renamed", bar.selectedTitle())
            bar.updateProgress("build", TerminalProgress(TerminalProgressState.HIDDEN, 0))
            assertEquals("Renamed", entry.displayTitle)
            bar.removeTab("build")
            bar.updateProgress("build", TerminalProgress(TerminalProgressState.NORMAL, 75))
            assertEquals(null, bar.selectedTitle())
        }

    @Test
    fun `live progress uses tab icon and title while a result remains available`() =
        onEdt {
            val bar = TabBar({}, {}, {}, { _, _ -> }, { _, _ -> }, { _, _ -> })
            val tab = TabEntry("build", "Build", TerminalProfileKind.DEFAULT)
            bar.addTab(tab)
            bar.selectTab("build")
            bar.updateProgramStatus("build", TerminalProgramStatus(null, TerminalProgramState.DONE), "Build")
            assertEquals("[Done] Build", bar.selectedDisplayTitle())

            val activeProgress = TerminalProgress(TerminalProgressState.NORMAL, 35)
            bar.updateProgress("build", activeProgress)
            assertEquals(activeProgress, tab.visibleProgress)
            assertEquals("[35%] Build", bar.selectedDisplayTitle())
            assertEquals("[35%] Build · Done · Build", bar.accessibleContext.accessibleDescription)

            bar.updateProgress("build", TerminalProgress(TerminalProgressState.HIDDEN, 0))
            assertEquals("[Done] Build", bar.selectedDisplayTitle())
            assertEquals("Done · Build", bar.accessibleContext.accessibleDescription)
            bar.closeProgressAnimation()
        }

    @Test
    fun `program status identifies its pane sanitizes details and restores ordinary progress when cleared`() =
        onEdt {
            val bar = TabBar({}, {}, {}, { _, _ -> }, { _, _ -> }, { _, _ -> })
            val tab = TabEntry("build", "Build", TerminalProfileKind.DEFAULT)
            bar.addTab(tab)
            bar.selectTab("build")
            bar.updateProgress("build", TerminalProgress(TerminalProgressState.NORMAL, 50))
            val blocked =
                TerminalProgramStatus(
                    id = "build/deploy",
                    state = TerminalProgramState.BLOCKED,
                    kind = TerminalProgramBlockingKind.PERMISSION,
                    title = "<html>Deploy",
                    message = "Review\u202e first",
                )
            bar.updateProgramStatus("build", blocked, "Deploy split")
            assertEquals("Build", bar.selectedTitle())
            assertEquals("[Waiting for approval] Build", bar.selectedDisplayTitle())
            assertEquals("Waiting for approval · Deploy split · <html>Deploy · Review first", bar.accessibleContext.accessibleDescription)
            assertEquals(null, tab.visibleProgress)
            bar.updateProgramStatus("build", TerminalProgramStatus(null, TerminalProgramState.WORKING, progress = 42), "Build")
            assertEquals(TerminalProgress(TerminalProgressState.NORMAL, 42), tab.visibleProgress)
            bar.updateProgramStatus("build", null, "Build")
            assertEquals("[50%] Build", bar.accessibleContext.accessibleDescription)
            assertEquals(TerminalProgress(TerminalProgressState.NORMAL, 50), tab.visibleProgress)
            bar.closeProgressAnimation()
        }

    private fun <T> onEdt(action: () -> T): T {
        val task = FutureTask(action)
        SwingUtilities.invokeLater(task)
        return task.get(10, TimeUnit.SECONDS)
    }
}
