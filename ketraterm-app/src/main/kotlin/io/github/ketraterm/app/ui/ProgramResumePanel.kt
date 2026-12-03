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

import com.formdev.flatlaf.FlatClientProperties
import com.formdev.flatlaf.util.UIScale
import io.github.ketraterm.app.ProgramResumeStore
import io.github.ketraterm.app.appMessages
import io.github.ketraterm.workspace.TerminalProfile
import io.github.ketraterm.workspace.TerminalProfileKind
import java.awt.*
import java.io.File
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.Path
import javax.swing.*
import javax.swing.border.EmptyBorder
import javax.swing.text.View
import kotlin.math.ceil

/** In-window recovery, with explicit launch approval and a per-program command preview. */
internal class ProgramResumePanel(
    savedPrograms: List<ProgramResumeStore.SavedProgram>,
    onResume: (List<ProgramResumeStore.SavedProgram>) -> Unit,
    onLater: () -> Unit,
    onDiscard: () -> Unit,
) : JPanel(BorderLayout(0, UIScale.scale(16))) {
    private val later =
        JButton(appMessages.text("programResume.later")).apply {
            putClientProperty(FlatClientProperties.BUTTON_TYPE, FlatClientProperties.BUTTON_TYPE_BORDERLESS)
            addActionListener { onLater() }
        }
    private val resume =
        JButton().apply {
            background = UIManager.getColor("Component.focusColor") ?: Chrome.accent
            foreground = maxOf(Color.WHITE, Color.BLACK, compareBy { Chrome.contrastRatio(it, background) })
            margin = Insets(UIScale.scale(6), UIScale.scale(14), UIScale.scale(6), UIScale.scale(14))
            putClientProperty(FlatClientProperties.STYLE, "arc: 10")
        }
    private val checkboxes =
        savedPrograms.associateWith { program ->
            JCheckBox().apply {
                isOpaque = false
                font = font.deriveFont(Font.BOLD, font.size2D + UIScale.scale(1f))
                putClientProperty("html.disable", true)
                text = program.displayName()
                isSelected = savedPrograms.size == 1
                getAccessibleContext().accessibleDescription = program.directory.toString().escaped()
            }
        }

    init {
        isOpaque = false
        border = padding(20, 22, 18, 22)
        getAccessibleContext().accessibleName = appMessages.text("programResume.title")
        add(header(), BorderLayout.NORTH)
        add(programList(), BorderLayout.CENTER)
        add(actions(onDiscard), BorderLayout.SOUTH)
        checkboxes.values.forEach { it.addItemListener { refreshActions() } }
        resume.addActionListener {
            val selected = checkboxes.filterValues(JCheckBox::isSelected).keys.toList()
            if (selected.isNotEmpty()) onResume(selected)
        }
        refreshActions()
        registerKeyboardAction({ onLater() }, KeyStroke.getKeyStroke("ESCAPE"), WHEN_ANCESTOR_OF_FOCUSED_COMPONENT)
    }

    fun focusActions() {
        later.requestFocusInWindow()
    }

    override fun getPreferredSize(): Dimension = super.getPreferredSize().apply { width = UIScale.scale(560) }

    override fun paintComponent(graphics: Graphics) {
        super.paintComponent(graphics)
        val g = graphics.create() as Graphics2D
        try {
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            val arc = UIScale.scale(20)
            g.color = Chrome.surface
            g.fillRoundRect(0, 0, width - 1, height - 1, arc, arc)
            g.color = Chrome.border
            g.drawRoundRect(0, 0, width - 1, height - 1, arc, arc)
        } finally {
            g.dispose()
        }
    }

    private fun header(): JPanel =
        stack().apply {
            add(
                literalLabel(appMessages.text("programResume.title")).apply {
                    font = font.deriveFont(Font.BOLD, font.size2D + UIScale.scale(9f))
                },
            )
            add(Box.createVerticalStrut(UIScale.scale(4)))
            add(literalLabel(appMessages.text("programResume.choose"), secondary = true))
        }

    private fun programList(): JScrollPane {
        val list =
            object : JPanel(), Scrollable {
                override fun getPreferredScrollableViewportSize(): Dimension = preferredSize

                override fun getScrollableTracksViewportWidth(): Boolean = true

                override fun getScrollableTracksViewportHeight(): Boolean = false

                override fun getScrollableUnitIncrement(
                    visibleRect: Rectangle,
                    orientation: Int,
                    direction: Int,
                ): Int = UIScale.scale(20)

                override fun getScrollableBlockIncrement(
                    visibleRect: Rectangle,
                    orientation: Int,
                    direction: Int,
                ): Int = (visibleRect.height - UIScale.scale(20)).coerceAtLeast(UIScale.scale(20))
            }.apply {
                layout = BoxLayout(this, BoxLayout.Y_AXIS)
                isOpaque = false
            }
        val icons = ProfileIcons()
        checkboxes.entries.forEachIndexed { index, (program, check) ->
            if (index > 0) list.add(JSeparator().apply { alignmentX = LEFT_ALIGNMENT })
            list.add(programRow(program, check, icons))
        }
        return object : JScrollPane(list, VERTICAL_SCROLLBAR_AS_NEEDED, HORIZONTAL_SCROLLBAR_NEVER) {
            override fun getPreferredSize(): Dimension = super.getPreferredSize().apply { height = height.coerceAtMost(UIScale.scale(302)) }
        }.apply {
            isOpaque = false
            viewport.isOpaque = false
            border = padding(0, 0, 0, 0)
        }
    }

    private fun programRow(
        program: ProgramResumeStore.SavedProgram,
        check: JCheckBox,
        icons: ProfileIcons,
    ): JPanel =
        stack().apply {
            border = padding(8, 0, 8, 0)
            val details =
                stack().apply {
                    border = padding(12, 24, 3, 0)
                    isVisible = false
                    getAccessibleContext().accessibleName = appMessages.text("programResume.commandFor", program.displayName())
                }
            val toggle =
                JToggleButton(appMessages.text("programResume.showDetails")).apply {
                    putClientProperty(FlatClientProperties.BUTTON_TYPE, FlatClientProperties.BUTTON_TYPE_BORDERLESS)
                    putClientProperty(
                        FlatClientProperties.STYLE,
                        "selectedBackground: \$Panel.background; selectedForeground: \$Label.foreground",
                    )
                    icon = UIManager.getIcon("Tree.collapsedIcon")
                    selectedIcon = UIManager.getIcon("Tree.expandedIcon")
                    getAccessibleContext().accessibleDescription = program.displayName()
                    addItemListener {
                        if (isSelected && details.componentCount == 0) fillDetails(details, program)
                        details.isVisible = isSelected
                        text = appMessages.text(if (isSelected) "programResume.hideDetails" else "programResume.showDetails")
                        this@ProgramResumePanel.revalidate()
                    }
                }
            add(
                JPanel(BorderLayout(UIScale.scale(8), 0)).apply {
                    isOpaque = false
                    alignmentX = LEFT_ALIGNMENT
                    add(check, BorderLayout.CENTER)
                    add(toggle, BorderLayout.EAST)
                },
            )
            add(
                JPanel(BorderLayout(UIScale.scale(8), 0)).apply {
                    isOpaque = false
                    alignmentX = LEFT_ALIGNMENT
                    border = padding(1, 24, 0, 4)
                    add(JLabel(icons.icon(TerminalProfileKind.classify("", "", program.arguments))), BorderLayout.WEST)
                    add(
                        literalLabel(program.directory.toString().escaped(), secondary = true).apply {
                            toolTipText = text
                        },
                        BorderLayout.CENTER,
                    )
                },
            )
            add(details)
        }

    private fun fillDetails(
        details: JPanel,
        program: ProgramResumeStore.SavedProgram,
    ) {
        fun show(
            labelKey: String,
            value: String,
        ) {
            val heading = literalLabel(appMessages.text(labelKey), secondary = true)
            val text =
                object : JTextArea(value) {
                    override fun getPreferredSize(): Dimension {
                        val preferred = super.getPreferredSize()
                        val rowWidth = details.parent?.width ?: return preferred
                        val padding = details.insets.left + details.insets.right + insets.left + insets.right
                        val width = rowWidth - padding - UIScale.scale(12)
                        if (width <= 0) return preferred

                        // Measure at the row's width before the newly expanded text area is laid out.
                        val view = getUI()?.getRootView(this) ?: return preferred
                        view.setSize(width.toFloat(), Float.MAX_VALUE)
                        preferred.height = ceil(view.getPreferredSpan(View.Y_AXIS)).toInt() + insets.top + insets.bottom
                        return preferred
                    }
                }.apply {
                    isEditable = false
                    lineWrap = true
                    wrapStyleWord = false
                    font = Font(Font.MONOSPACED, Font.PLAIN, font.size)
                    border = padding(5, 0, 5, 0)
                    isOpaque = false
                    alignmentX = LEFT_ALIGNMENT
                    getAccessibleContext().accessibleName = heading.text
                }
            heading.labelFor = text
            details.add(heading)
            details.add(text)
        }

        show("programResume.executable", program.arguments.first().escaped())
        if (program.arguments.size > 1) {
            val arguments =
                program.arguments.drop(1).joinToString("\n") { argument ->
                    val escaped = argument.escaped()
                    if (escaped.isBlank() || escaped != escaped.trim() || escaped.startsWith('"')) {
                        "\"" + escaped.replace("\"", "\\\"") + "\""
                    } else {
                        escaped
                    }
                }
            show("programResume.arguments", arguments)
        }
    }

    private fun actions(onDiscard: () -> Unit): JPanel {
        val layout = CardLayout()
        val cards = JPanel(layout).apply { isOpaque = false }
        val confirm = JButton(appMessages.text("programResume.discard")).apply { addActionListener { onDiscard() } }
        val cancel = JButton(appMessages.text("button.cancel"))
        val discard =
            JButton(appMessages.text("programResume.discard")).apply {
                putClientProperty(FlatClientProperties.BUTTON_TYPE, FlatClientProperties.BUTTON_TYPE_BORDERLESS)
                addActionListener {
                    layout.show(cards, "confirm")
                    cancel.requestFocusInWindow()
                }
            }
        cards.add(
            JPanel(BorderLayout()).apply {
                isOpaque = false
                add(discard, BorderLayout.WEST)
                add(buttonGroup(later, resume), BorderLayout.EAST)
            },
            "actions",
        )
        cancel.addActionListener {
            layout.show(cards, "actions")
            discard.requestFocusInWindow()
        }
        cards.add(
            JPanel(BorderLayout(UIScale.scale(8), 0)).apply {
                isOpaque = false
                add(literalLabel(appMessages.text("programResume.discardMessage")), BorderLayout.CENTER)
                add(buttonGroup(cancel, confirm), BorderLayout.EAST)
            },
            "confirm",
        )
        return cards
    }

    private fun refreshActions() {
        val selected = checkboxes.values.count(JCheckBox::isSelected)
        resume.isEnabled = selected > 0
        resume.text =
            when (selected) {
                0 -> appMessages.text("programResume.resume")
                1 -> appMessages.text("programResume.resumeOne")
                else -> appMessages.text("programResume.resumeMany", selected)
            }
    }
}

private fun ProgramResumeStore.SavedProgram.displayName(): String {
    val executable = arguments.first()
    return try {
        (Path.of(executable).fileName?.toString() ?: executable).escaped()
    } catch (_: InvalidPathException) {
        executable.escaped()
    }
}

private fun stack(): JPanel =
    JPanel().apply {
        layout = BoxLayout(this, BoxLayout.Y_AXIS)
        isOpaque = false
        alignmentX = Component.LEFT_ALIGNMENT
    }

private fun literalLabel(
    text: String,
    secondary: Boolean = false,
): JLabel =
    JLabel().apply {
        putClientProperty("html.disable", true)
        if (secondary) putClientProperty(FlatClientProperties.STYLE, "foreground: \$KetraTerm.secondaryForeground")
        this.text = text
        alignmentX = Component.LEFT_ALIGNMENT
    }

private fun buttonGroup(vararg buttons: JButton): JPanel =
    JPanel(FlowLayout(FlowLayout.RIGHT, UIScale.scale(6), 0)).apply {
        isOpaque = false
        buttons.forEach { add(it) }
    }

private fun padding(
    top: Int,
    left: Int,
    bottom: Int,
    right: Int,
): EmptyBorder = EmptyBorder(UIScale.scale(top), UIScale.scale(left), UIScale.scale(bottom), UIScale.scale(right))

internal fun resumeProfile(program: ProgramResumeStore.SavedProgram): TerminalProfile {
    require(Files.isDirectory(program.directory)) { appMessages.text("programResume.missingDirectory") }
    val executable = resolveExecutable(program.arguments.first())
    require(executable != null) { appMessages.text("programResume.missingExecutable") }
    return TerminalProfile(
        id = "resume-${program.id}",
        displayName = executable.fileName.toString().escaped(),
        command = listOf(executable.toString()) + program.arguments.drop(1),
        workingDirectory = program.directory,
        kind = TerminalProfileKind.DEFAULT,
    )
}

private fun resolveExecutable(command: String): Path? {
    val windows = File.separatorChar == '\\'
    val path = Path.of(command)
    if (path.isAbsolute) return path.takeIf { isExecutable(it, windows) }
    if (command.startsWith('-') || command.any { it == '/' || it == '\\' || it == ':' }) return null
    val executable = if (windows && !command.endsWith(".exe", ignoreCase = true)) "$command.exe" else command
    for (entry in System.getenv("PATH").orEmpty().split(File.pathSeparatorChar)) {
        val directory =
            try {
                Path.of(entry).takeIf(Path::isAbsolute)
            } catch (_: InvalidPathException) {
                null
            }
        val candidate = directory?.resolve(executable) ?: continue
        if (isExecutable(candidate, windows)) return candidate
    }
    return null
}

private fun isExecutable(
    path: Path,
    windows: Boolean,
): Boolean =
    (!windows || path.fileName.toString().endsWith(".exe", ignoreCase = true)) && Files.isRegularFile(path) && Files.isExecutable(path)

private fun String.escaped(): String =
    buildString {
        for (char in this@escaped) {
            when {
                char.isISOControl() ||
                    char == '\u2028' ||
                    char == '\u2029' ||
                    Character.getType(char) == Character.FORMAT.toInt() ->
                    append("\\u").append(char.code.toString(16).padStart(4, '0'))
                else -> append(char)
            }
        }
    }
