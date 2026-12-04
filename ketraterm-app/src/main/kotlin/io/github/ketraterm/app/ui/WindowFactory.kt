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

import com.formdev.flatlaf.extras.FlatSVGIcon
import com.formdev.flatlaf.util.UIScale
import io.github.ketraterm.app.ProgramResumeStore
import io.github.ketraterm.app.appMessages
import io.github.ketraterm.app.config.KetraTermSettings
import io.github.ketraterm.workspace.TerminalProfile
import io.github.ketraterm.workspace.TerminalProfileRegistry
import java.awt.CardLayout
import java.awt.Dimension
import java.awt.Insets
import java.awt.Rectangle
import java.awt.event.WindowAdapter
import java.awt.event.WindowEvent
import java.nio.file.Path
import java.util.concurrent.CancellationException
import javax.swing.*
import javax.swing.border.EmptyBorder

/**
 * Creates and wires the standalone terminal window.
 *
 * FlatLaf merges [JMenuBar] into the custom title bar when
 * `useWindowDecorations=true` and `JFrame.setDefaultLookAndFeelDecorated(true)`
 * are active. We place [TabBar] at the left of the menu bar and the
 * action buttons at the right, with a horizontal glue in between.
 *
 * @property profileRegistry source of available shell profiles for the new-tab
 *   dropdown menu and the default-profile provider lambda.
 */
internal class WindowFactory(
    private val settings: KetraTermSettings,
    private val profileRegistry: TerminalProfileRegistry,
    private val availableProfiles: List<TerminalProfile>,
    private val programResume: ProgramResumeStore? = null,
) {
    fun createWindow(): Window {
        val frame =
            JFrame(Chrome.APP_TITLE).apply {
                defaultCloseOperation = WindowConstants.DO_NOTHING_ON_CLOSE
                minimumSize = Dimension(720, 420)
            }

        val tabContentPanel =
            JPanel(CardLayout()).apply {
                background = Chrome.terminalBackground
                isOpaque = true
            }

        // Tab bar callbacks reference tabManager; forward via lambda so the
        // lateinit is resolved at call time, not at construction time.
        lateinit var tabManager: TabManager
        lateinit var tabBar: TabBar

        var recoveryPanel: ProgramResumePanel? = null
        val content =
            object : JLayeredPane() {
                override fun getPreferredSize(): Dimension = tabContentPanel.preferredSize

                override fun doLayout() {
                    tabContentPanel.setBounds(0, 0, width, height)
                    recoveryPanel?.let { panel ->
                        val margin = UIScale.scale(16)
                        val preferred = panel.preferredSize
                        val panelWidth = preferred.width.coerceAtMost((width - 2 * margin).coerceAtLeast(0))
                        val panelHeight = preferred.height.coerceAtMost((height - 2 * margin).coerceAtLeast(0))
                        panel.setBounds(width - margin - panelWidth, margin, panelWidth, panelHeight)
                    }
                }
            }.apply { add(tabContentPanel) }

        fun hideRecovery() {
            recoveryPanel?.let(content::remove)
            recoveryPanel = null
            content.revalidate()
            content.repaint()
            tabManager.selectedPane?.requestFocus()
        }

        fun showRecovery(focus: Boolean) {
            val existing = recoveryPanel
            if (existing != null) {
                if (focus) existing.focusActions()
                return
            }
            val store = programResume ?: return
            val programs = tabManager.recoverablePrograms()
            if (programs.isEmpty()) return
            val panel =
                ProgramResumePanel(
                    programs,
                    onResume = { approved ->
                        hideRecovery()
                        tabManager.resumePrograms(approved)
                    },
                    onLater = ::hideRecovery,
                    onDiscard = {
                        store.discardRecovery(programs)
                        hideRecovery()
                    },
                )
            recoveryPanel = panel
            content.setLayer(panel, JLayeredPane.PALETTE_LAYER)
            content.add(panel)
            content.revalidate()
            content.repaint()
            if (focus) SwingUtilities.invokeLater { panel.focusActions() }
        }

        // Builds a fresh configured profile from the current settings each time
        // a new default tab or split is opened. This means shell changes in the
        // Settings dialog take effect on the very next new tab without a restart.
        val defaultProfileProvider: () -> TerminalProfile = {
            val config = settings.config
            profileRegistry.configuredProfile(
                shellPath = config.shellPath,
                workingDirectory =
                    config.startDirectory
                        .takeIf { it.isNotBlank() }
                        ?.let { runCatching { Path.of(it) }.getOrNull() },
            )
        }

        tabBar =
            TabBar(
                onTabSelected = { id -> tabManager.onTabSelected(id) },
                onTabClose = { id -> tabManager.closeTab(id) },
                onNewTab = { tabManager.openDefaultTab() },
                onMenuClick = { x, y -> showDropdownMenu(frame, tabBar, x, y, availableProfiles, tabManager) { showRecovery(true) } },
                onTabColorChanged = { id, color -> tabManager.onTabColorChanged(id, color) },
                onTabRenameRequested = { id, newName -> tabManager.onTabRenameRequested(id, newName) },
            )

        tabManager = TabManager(frame, tabBar, tabContentPanel, settings, defaultProfileProvider, programResume = programResume)

        installMenuBar(frame, tabBar)
        styleTitleBar(frame)
        frame.contentPane = content

        frame.addWindowListener(
            object : WindowAdapter() {
                override fun windowClosing(event: WindowEvent) {
                    if (tabManager.closeAllTabs()) {
                        frame.dispose()
                    }
                }

                override fun windowClosed(event: WindowEvent) {
                    tabManager.closeAllTabsWithoutConfirmation()
                }
            },
        )

        return Window(frame, tabManager) { showRecovery(false) }
    }

    /**
     * Places [tabBar] and the action panel inside a [JMenuBar] that FlatLaf
     * renders in the title bar area.
     */
    private fun installMenuBar(
        frame: JFrame,
        tabBar: TabBar,
    ) {
        frame.jMenuBar =
            JMenuBar().apply {
                isOpaque = false
                border = EmptyBorder(0, 0, 0, 0)
                add(tabBar)
                add(Box.createHorizontalGlue())
            }
    }

    private fun showDropdownMenu(
        frame: JFrame,
        invoker: java.awt.Component,
        x: Int,
        y: Int,
        profiles: List<TerminalProfile>,
        tabManager: TabManager,
        showRecovery: () -> Unit,
    ) {
        val popup =
            JPopupMenu().apply {
                background = Chrome.popupBackground
                border = BorderFactory.createLineBorder(Chrome.border)
            }

        val profileIcons = ProfileIcons()
        profiles.forEach { profile ->
            val item =
                JMenuItem(profile.displayName, profileIcons.icon(profile.kind)).apply {
                    background = Chrome.popupBackground
                    foreground = Chrome.textPrimary
                    addActionListener {
                        // Stamp the configured startDirectory onto built-in profiles
                        // whose workingDirectory is null (i.e. they carry no explicit
                        // directory preference). Profiles with a profile-level directory
                        // are left untouched.
                        val configuredDirectory =
                            settings.config.startDirectory
                                .takeIf(String::isNotBlank)
                                ?.let { runCatching { Path.of(it) }.getOrNull() }
                        val effectiveProfile =
                            if (profile.workingDirectory == null && configuredDirectory != null) {
                                profile.copy(workingDirectory = configuredDirectory)
                            } else {
                                profile
                            }
                        tabManager.openTab(effectiveProfile)
                    }
                }
            popup.add(item)
        }

        popup.addSeparator()

        if (tabManager.recoverablePrograms().isNotEmpty()) {
            popup.add(
                JMenuItem(appMessages.text("programResume.menu")).apply {
                    addActionListener { showRecovery() }
                },
            )
            popup.addSeparator()
        }

        val settingsItem =
            JMenuItem(appMessages.text("menu.settings")).apply {
                icon =
                    FlatSVGIcon("io/github/ketraterm/app/icons/settings.svg", 16, 16).apply {
                        colorFilter =
                            FlatSVGIcon.ColorFilter().apply {
                                add(java.awt.Color.BLACK, Chrome.textPrimary)
                            }
                    }
                background = Chrome.popupBackground
                foreground = Chrome.textPrimary
                addActionListener {
                    SettingsDialog(
                        parent = frame,
                        settings = settings,
                        profileRegistry = profileRegistry,
                        resetCompletionLearning = tabManager::resetCompletionLearning,
                    ).isVisible = true
                }
            }
        popup.add(settingsItem)

        val aboutItem =
            JMenuItem(appMessages.text("menu.about")).apply {
                icon =
                    FlatSVGIcon("io/github/ketraterm/app/icons/about.svg", 16, 16).apply {
                        colorFilter =
                            FlatSVGIcon.ColorFilter().apply {
                                add(java.awt.Color.BLACK, Chrome.textPrimary)
                            }
                    }
                background = Chrome.popupBackground
                foreground = Chrome.textPrimary
                addActionListener {
                    AboutDialog(frame).isVisible = true
                }
            }
        popup.add(aboutItem)

        popup.show(invoker, x, y)
    }

    /**
     * Applies FlatLaf title bar styling: background colour, no icon, no title
     * text (the tab bar provides context instead).
     */
    private fun styleTitleBar(frame: JFrame) {
        frame.rootPane.apply {
            background = Chrome.surface
            putClientProperty("JRootPane.titleBarBackground", Chrome.topBarBackground)
            putClientProperty("JRootPane.titleBarForeground", Chrome.textPrimary)
            putClientProperty("JRootPane.titleBarShowIcon", false)
            putClientProperty("JRootPane.titleBarShowTitle", false)
        }
    }
}

/**
 * Standalone window and its terminal tab controller.
 *
 * @property frame top-level standalone window.
 * @property tabManager owner of this window's tabs and workspace lifecycle.
 * @property showRecovery displays the recovery panel after the initial terminal is ready.
 */
internal data class Window(
    val frame: JFrame,
    val tabManager: TabManager,
    private val showRecovery: () -> Unit = {},
) {
    /**
     * Establishes the hidden window peer before starting asynchronous terminal creation.
     * Fits the configured grid to the monitor work area before shell output starts. Failed or cancelled startup
     * releases the window and its workspace.
     * Must be called on the EDT.
     *
     * @param profile shell profile for the initial terminal tab.
     * @throws IllegalStateException if called outside the EDT.
     */
    fun openInitialTab(
        profile: TerminalProfile,
        offerResume: Boolean = false,
    ) {
        check(SwingUtilities.isEventDispatchThread())
        val finish: (Boolean) -> Unit = { success ->
            if (success) {
                if (offerResume) showRecovery()
            } else {
                try {
                    tabManager.closeAllTabsWithoutConfirmation()
                } finally {
                    frame.dispose()
                }
            }
        }
        try {
            // A displayable window keeps AWT alive while daemon workers create the first terminal.
            // Keep it hidden until the installed pane supplies the configured grid dimensions.
            frame.addNotify()
            val accepted =
                tabManager.openTab(
                    profile,
                    beforeStart = { complete ->
                        // Repack for the installed pane before shell output sees the viewport.
                        frame.pack()
                        val screen = frame.graphicsConfiguration
                        val bounds = initialWindowBounds(frame.size, screen.bounds, frame.toolkit.getScreenInsets(screen))
                        frame.minimumSize =
                            Dimension(minOf(frame.minimumSize.width, bounds.width), minOf(frame.minimumSize.height, bounds.height))
                        frame.bounds = bounds
                        frame.isVisible = true
                        val pane = checkNotNull(tabManager.selectedPane)
                        pane.requestFocus()
                        complete(null)
                    },
                    onComplete = finish,
                )
            if (!accepted) {
                finish(false)
                return
            }
            // Rasterize window icons while the worker creates the PTY, before the pane can be shown.
            frame.iconImages =
                listOf(
                    FlatSVGIcon("io/github/ketraterm/app/icons/logo.svg", 16, 16).image,
                    FlatSVGIcon("io/github/ketraterm/app/icons/logo.svg", 32, 32).image,
                    FlatSVGIcon("io/github/ketraterm/app/icons/logo.svg", 48, 48).image,
                    FlatSVGIcon("io/github/ketraterm/app/icons/logo.svg", 128, 128).image,
                )
        } catch (failure: Throwable) {
            captureCleanupFailure(failure) { finish(false) }
            throw failure
        }
    }
}

/** Centers the preferred window inside the monitor work area, shrinking only dimensions that cannot fit. */
internal fun initialWindowBounds(
    preferredSize: Dimension,
    screen: Rectangle,
    insets: Insets,
): Rectangle {
    val availableWidth = (screen.width.toLong() - insets.left - insets.right).coerceIn(1, Int.MAX_VALUE.toLong()).toInt()
    val availableHeight = (screen.height.toLong() - insets.top - insets.bottom).coerceIn(1, Int.MAX_VALUE.toLong()).toInt()
    val width = preferredSize.width.coerceIn(1, availableWidth)
    val height = preferredSize.height.coerceIn(1, availableHeight)
    val x = screen.x.toLong() + insets.left + (availableWidth - width) / 2
    val y = screen.y.toLong() + insets.top + (availableHeight - height) / 2
    return Rectangle(
        x.coerceIn(Int.MIN_VALUE.toLong(), Int.MAX_VALUE.toLong()).toInt(),
        y.coerceIn(Int.MIN_VALUE.toLong(), Int.MAX_VALUE.toLong()).toInt(),
        width,
        height,
    )
}

/**
 * Completes initial viewport installation despite ordinary geometry coalescing.
 * Calls and callbacks belong to the EDT; each attempt yields to queued window events.
 * The pane must remain current through completion, including successful resizes.
 *
 * @param isCurrent whether the initial pane still has a live session and visible geometry.
 * @param resize submits current geometry and reports installation or cancellation on the EDT.
 * @param onComplete receives success or failure once, including synchronous submission rejection.
 * @throws IllegalStateException if called outside the EDT.
 */
internal fun synchronizeInitialViewport(
    isCurrent: () -> Boolean,
    resize: ((Throwable?) -> Unit) -> Unit,
    onComplete: (Throwable?) -> Unit,
) {
    check(SwingUtilities.isEventDispatchThread())
    var completed = false

    fun finish(failure: Throwable?) {
        if (completed) return
        completed = true
        onComplete(failure)
    }

    fun attempt() {
        SwingUtilities.invokeLater {
            if (completed) return@invokeLater
            try {
                if (!isCurrent()) {
                    finish(CancellationException("Initial terminal viewport is no longer available"))
                } else {
                    resize { failure ->
                        // Completion can arrive after disposal or a layout change. Revalidate
                        // success too; only a still-current superseded request may retry.
                        when {
                            failure != null && failure !is CancellationException -> finish(failure)
                            !isCurrent() -> finish(failure ?: CancellationException("Initial terminal viewport is no longer available"))
                            failure != null -> attempt()
                            else -> finish(null)
                        }
                    }
                }
            } catch (failure: Exception) {
                if (completed) throw failure
                // This runs after the caller's startup try/catch has returned. Never strand its gate.
                finish(failure)
            }
        }
    }
    attempt()
}
