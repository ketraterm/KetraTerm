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

import io.github.ketraterm.app.ProgramResumeStore
import io.github.ketraterm.app.appMessages
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.awt.Component
import java.awt.Container
import java.nio.file.Path
import javax.swing.*
import javax.swing.plaf.basic.BasicHTML
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

@Tag("desktop")
class ProgramResumePanelDesktopTest {
    @Test
    fun onlyCheckedProgramsAreApprovedAndLaunchDetailsStartCollapsed() {
        SwingUtilities.invokeAndWait {
            val command = "C:\\Program Files\\Neovim\\bin\\nvim.exe"
            val session = "C:\\Users\\dev\\saved session.vim"
            val editor = program("first", command, "-S", session, "")
            val shell = program("second", "pwsh")
            var approved = emptyList<ProgramResumeStore.SavedProgram>()
            val panel = ProgramResumePanel(listOf(editor, shell), { approved = it }, {}, {})
            val choices = panel.descendants().filterIsInstance<JCheckBox>().toList()
            val resume = panel.button("programResume.resume")

            assertFalse(resume.isEnabled)
            assertFalse(choices.any { it.isSelected })
            assertTrue(panel.descendants().none { it is JTextArea })

            panel
                .descendants()
                .filterIsInstance<JToggleButton>()
                .first { it.text == appMessages.text("programResume.showDetails") }
                .doClick(0)
            assertFalse(resume.isEnabled)
            assertEquals(
                listOf(command, "-S\n" + session + "\n\"\""),
                panel
                    .descendants()
                    .filterIsInstance<JTextArea>()
                    .map { it.text }
                    .toList(),
            )

            choices[0].doClick(0)
            choices[1].doClick(0)
            assertEquals(appMessages.text("programResume.resumeMany", 2), resume.text)
            choices[1].doClick(0)
            assertEquals(appMessages.text("programResume.resumeOne"), resume.text)
            assertTrue(approved.isEmpty())
            resume.doClick(0)
            assertEquals(listOf(editor), approved)
        }
    }

    @Test
    fun laterLeavesTheProgramUnapprovedAndItsNameRendersLiterally() {
        SwingUtilities.invokeAndWait {
            val name = "<html><b>editor"
            var postponed = false
            val panel = ProgramResumePanel(listOf(program("first", name)), { error("Unexpected launch") }, { postponed = true }, {})
            val checkbox = panel.descendants().filterIsInstance<JCheckBox>().single()
            assertEquals(name, checkbox.text)
            assertNull(checkbox.getClientProperty(BasicHTML.propertyKey))
            assertTrue(checkbox.isSelected)
            panel.button("programResume.later").doClick(0)
            assertTrue(postponed)
        }
    }

    @Test
    fun discardRequiresConfirmationAndCancelReturnsToProgramChoices() {
        SwingUtilities.invokeAndWait {
            var discarded = false
            val panel = ProgramResumePanel(listOf(program("first", "pwsh")), { error("Unexpected launch") }, {}, { discarded = true })
            panel.button("programResume.discard").doClick(0)
            assertFalse(discarded)
            panel.button("button.cancel").doClick(0)
            assertTrue(panel.button("programResume.resumeOne").isEnabled)
            panel.button("programResume.discard").doClick(0)
            panel.button("programResume.discard").doClick(0)
            assertTrue(discarded)
        }
    }

    private fun program(
        id: String,
        vararg arguments: String,
    ): ProgramResumeStore.SavedProgram = ProgramResumeStore.SavedProgram(id, arguments.toList(), Path.of("work").toAbsolutePath())

    private fun ProgramResumePanel.button(key: String): JButton =
        descendants().filterIsInstance<JButton>().single {
            it.text == appMessages.text(key) && generateSequence<Component>(it) { component -> component.parent }.all(Component::isVisible)
        }

    private fun Container.descendants(): Sequence<Component> =
        sequence {
            for (child in components) {
                yield(child)
                if (child is Container) yieldAll(child.descendants())
            }
        }
}
