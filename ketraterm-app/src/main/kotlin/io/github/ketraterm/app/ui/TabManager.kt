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

import com.formdev.flatlaf.FlatLaf
import io.github.ketraterm.app.KetraTermCli
import io.github.ketraterm.app.KetraTermLookAndFeel
import io.github.ketraterm.app.ProgramResumeStore
import io.github.ketraterm.app.appMessages
import io.github.ketraterm.app.completion.StandaloneCompletionRegistry
import io.github.ketraterm.app.completion.completionShellCapabilities
import io.github.ketraterm.app.config.KetraTermSettings
import io.github.ketraterm.host.*
import io.github.ketraterm.protocol.NotificationLevel
import io.github.ketraterm.protocol.TerminalHostModeCapability
import io.github.ketraterm.protocol.TerminalProgramStatus
import io.github.ketraterm.session.*
import io.github.ketraterm.ui.swing.api.SwingTerminalContextMenuRequest
import io.github.ketraterm.ui.swing.host.SwingClipboardPrompts
import io.github.ketraterm.ui.swing.host.SwingClipboardReader
import io.github.ketraterm.ui.swing.host.SwingDialogRequest
import io.github.ketraterm.ui.swing.host.SwingMessageDialogs
import io.github.ketraterm.ui.swing.settings.TerminalClipboardHandler
import io.github.ketraterm.workspace.*
import kotlinx.coroutines.*
import kotlinx.coroutines.swing.Swing
import java.awt.*
import java.awt.event.InputEvent
import java.awt.event.KeyEvent
import java.beans.PropertyChangeListener
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.logging.Level
import java.util.logging.Logger
import javax.swing.*
import kotlin.time.Duration.Companion.milliseconds

/**
 * Owns standalone terminal tabs and tab-scoped session lifecycle.
 *
 * The manager coordinates between [TabBar] (visual header), the
 * [tabContentPanel] (holds one [TerminalPane] per tab via [CardLayout]),
 * and the backing [TerminalWorkspace]. All session lifecycle decisions live
 * here; reusable UI components remain policy-free.
 *
 * @property defaultProfileProvider supplier invoked each time a new default tab
 *   or split pane is opened. Queried at open time — not cached — so that changes
 *   to the configured shell take effect immediately on the next new tab.
 */
internal class TabManager(
    private val frame: JFrame,
    val tabBar: TabBar,
    private val tabContentPanel: JPanel,
    private val settings: KetraTermSettings,
    private val defaultProfileProvider: () -> TerminalProfile,
    private val closeConfirmation: TerminalCloseConfirmation = SwingTerminalCloseConfirmation(frame),
    workspaceFactory: (TerminalWorkspaceListener) -> TerminalWorkspace = ::TerminalWorkspace,
    private val commandFinishedNotifier: (String, String, NotificationLevel) -> Unit = DesktopNotificationManager::showNotification,
    private val focusOwner: () -> Component? = { KeyboardFocusManager.getCurrentKeyboardFocusManager().focusOwner },
    private val windowProgressPublisher: (TerminalProgress) -> Unit = { publishTaskbarProgress(frame, it) },
    private val programResume: ProgramResumeStore? = null,
) {
    private val owningFocusManager = KeyboardFocusManager.getCurrentKeyboardFocusManager()
    private val panes = ArrayList<TerminalPane>(INITIAL_TAB_CAPACITY)
    private val resumeCaptures = HashMap<String, ProgramResumeStore.Capture>()
    private val resumingPrograms = HashSet<String>()
    private val pendingCommandFinishedAlerts = ConcurrentHashMap.newKeySet<String>()
    private val statusRefreshPending = AtomicBoolean()
    private var windowProgress: TerminalProgress? = null
    private val workspace = workspaceFactory(StandaloneWorkspaceListener())

    // Used only by the serialized startup worker before session output starts.
    private var publishStartingTab: ((TerminalWorkspaceTab) -> Unit)? = null
    private val cli = KetraTermCli(settings.configPath)
    private val clipboardReader = SwingClipboardReader()
    private val commandOutputExporter = CommandOutputExporter()
    private val attentionTaskbar: Taskbar? =
        try {
            if (Taskbar.isTaskbarSupported()) {
                Taskbar.getTaskbar().takeIf {
                    it.isSupported(Taskbar.Feature.USER_ATTENTION_WINDOW) || it.isSupported(Taskbar.Feature.USER_ATTENTION)
                }
            } else {
                null
            }
        } catch (_: UnsupportedOperationException) {
            null
        } catch (_: SecurityException) {
            null
        }
    private val modeReportCapabilities =
        TerminalHostModeCapability.KITTY_PASTE_EVENTS or TerminalHostModeCapability.POP_ON_BELL or
            (if (attentionTaskbar != null) TerminalHostModeCapability.URGENT_BELL else 0)
    private val tabRoots = HashMap<String, SplitNode>()
    private val tabContainers = HashMap<String, JPanel>()

    @Volatile private var completionRegistry: StandaloneCompletionRegistry? = null
    private val completionLifecycle = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile private var completionTransition: Job? = null
    private val shutdownStarted = AtomicBoolean()
    private val bellDispatcher =
        TerminalBellDispatcher { requests ->
            if (!shutdownStarted.get() && frame.isDisplayable) {
                val targets = panes.filter { pane -> requests.any { it.tabId == pane.tab.id } && !pane.tab.session.isClosed }
                if (targets.isNotEmpty()) {
                    val config = settings.config
                    if (config.visualBell) targets.forEach { it.terminal.showVisualBell() }
                    if (config.audibleBell) frame.toolkit.beep()
                    val current = requests.filter { request -> targets.any { it.tab.id == request.tabId } }
                    if (current.any { it.urgent }) {
                        try {
                            attentionTaskbar?.let { taskbar ->
                                if (taskbar.isSupported(Taskbar.Feature.USER_ATTENTION_WINDOW)) {
                                    taskbar.requestWindowUserAttention(frame)
                                } else if (taskbar.isSupported(Taskbar.Feature.USER_ATTENTION)) {
                                    taskbar.requestUserAttention(true, true)
                                }
                            }
                        } catch (_: Exception) {
                            // Desktop attention is best effort on unsupported systems.
                        }
                    }
                    if (current.any { it.pop }) frame.toFront()
                }
            }
        }
    private val workspaceShutdown = CompletableFuture<Unit>()
    private val windowResizeController = TerminalWindowResizeController(frame)
    private var appliedTheme = settings.theme
    private val settingsListener: () -> Unit = {
        if (!shutdownStarted.get()) reloadAllPanes()
    }
    val selectedPane: TerminalPane?
        get() = tabBar.selectedId()?.let { getActivePane(it) }

    private val isMac =
        System
            .getProperty("os.name")
            .orEmpty()
            .lowercase()
            .contains("mac")

    private val keyEventDispatcher =
        KeyEventDispatcher { event ->
            if (shutdownStarted.get() || event.component !== frame && SwingUtilities.getWindowAncestor(event.component) !== frame) {
                return@KeyEventDispatcher false
            }
            if (event.id == KeyEvent.KEY_PRESSED) {
                val keyCode = event.keyCode
                val modifiers = event.modifiersEx
                val menuShortcutMask = Toolkit.getDefaultToolkit().menuShortcutKeyMaskEx
                val commandModifiers = modifiers and (InputEvent.CTRL_DOWN_MASK or InputEvent.META_DOWN_MASK)
                val isMenuShortcut = commandModifiers == menuShortcutMask
                val isCtrlPressed = commandModifiers == InputEvent.CTRL_DOWN_MASK
                val isShiftPressed = (modifiers and InputEvent.SHIFT_DOWN_MASK) == InputEvent.SHIFT_DOWN_MASK
                val hasAlt = (modifiers and (InputEvent.ALT_DOWN_MASK or InputEvent.ALT_GRAPH_DOWN_MASK)) != 0

                // 1. Tab cycling: Ctrl + Tab / Ctrl + Shift + Tab (on all platforms)
                if (keyCode == KeyEvent.VK_TAB && isCtrlPressed && !hasAlt) {
                    if (isShiftPressed) {
                        switchToPrevTab()
                    } else {
                        switchToNextTab()
                    }
                    return@KeyEventDispatcher true
                }

                // 2. Open/Close/Split tab/panes:
                if (isMac) {
                    if (isMenuShortcut && !hasAlt) {
                        when (keyCode) {
                            KeyEvent.VK_T -> {
                                if (!isShiftPressed) {
                                    openDefaultTab()
                                    return@KeyEventDispatcher true
                                }
                            }
                            KeyEvent.VK_W -> {
                                if (!isShiftPressed) {
                                    closeActivePane()
                                    return@KeyEventDispatcher true
                                }
                            }
                            KeyEvent.VK_E -> {
                                if (isShiftPressed) {
                                    selectedPane?.let { splitPane(it, isVertical = true) }
                                    return@KeyEventDispatcher true
                                }
                            }
                            KeyEvent.VK_O -> {
                                if (isShiftPressed) {
                                    selectedPane?.let { splitPane(it, isVertical = false) }
                                    return@KeyEventDispatcher true
                                }
                            }
                        }
                    }
                } else {
                    if (isCtrlPressed && isShiftPressed && !hasAlt) {
                        when (keyCode) {
                            KeyEvent.VK_T -> {
                                openDefaultTab()
                                return@KeyEventDispatcher true
                            }
                            KeyEvent.VK_W -> {
                                closeActivePane()
                                return@KeyEventDispatcher true
                            }
                            KeyEvent.VK_E -> {
                                selectedPane?.let { splitPane(it, isVertical = true) }
                                return@KeyEventDispatcher true
                            }
                            KeyEvent.VK_O -> {
                                selectedPane?.let { splitPane(it, isVertical = false) }
                                return@KeyEventDispatcher true
                            }
                        }
                    }
                }
            }
            false
        }

    private val paneFocusListener =
        PropertyChangeListener {
            if (SwingUtilities.isEventDispatchThread()) {
                if (!shutdownStarted.get()) refreshStatusPresentation()
            } else {
                queueStatusRefresh()
            }
        }

    init {
        val focusManager = owningFocusManager
        try {
            focusManager.addKeyEventDispatcher(keyEventDispatcher)
            focusManager.addPropertyChangeListener("permanentFocusOwner", paneFocusListener)
            settings.addChangeListener(settingsListener)
        } catch (failure: Throwable) {
            var cleanupFailure: Throwable? = failure
            cleanupFailure = captureCleanupFailure(cleanupFailure, commandOutputExporter::close)
            cleanupFailure = captureCleanupFailure(cleanupFailure, windowResizeController::close)
            cleanupFailure = captureCleanupFailure(cleanupFailure) { settings.removeChangeListener(settingsListener) }
            cleanupFailure = captureCleanupFailure(cleanupFailure) { focusManager.removeKeyEventDispatcher(keyEventDispatcher) }
            cleanupFailure =
                captureCleanupFailure(cleanupFailure) {
                    focusManager.removePropertyChangeListener("permanentFocusOwner", paneFocusListener)
                }
            cleanupFailure = captureCleanupFailure(cleanupFailure, workspace::close)
            cleanupFailure = captureCleanupFailure(cleanupFailure, ::closeCompletionLearningWithinBudget)
            throw requireNotNull(cleanupFailure)
        }
    }

    fun selectTab(id: String) {
        tabBar.selectTab(id)
        onTabSelected(id)
    }

    private fun switchToNextTab() {
        val nextTabId = tabBar.neighborId(forward = true) ?: return
        selectTab(nextTabId)
    }

    private fun switchToPrevTab() {
        val prevTabId = tabBar.neighborId(forward = false) ?: return
        selectTab(prevTabId)
    }

    /**
     * Opens a new terminal tab backed by [profile].
     *
     * An accepted request is not yet an open tab.
     *
     * @param profile shell profile for the new tab.
     * @param beforeStart EDT preparation after binding and policy installation,
     *   before connector output starts. Report completion after host preparation;
     *   the manager then installs the pane's laid out geometry. A nonnull failure aborts startup.
     * @param onComplete EDT callback after startup succeeds or fails.
     * @return whether startup was accepted; rejected requests do not invoke [onComplete].
     */
    fun openTab(
        profile: TerminalProfile,
        beforeStart: ((Throwable?) -> Unit) -> Unit = { complete -> complete(null) },
        onComplete: (Boolean) -> Unit = {},
    ): Boolean =
        startTab(
            { profile },
            beforeStart = beforeStart,
            onComplete = onComplete,
        ) { workspaceTab, onBound -> installTab(workspaceTab, onBound) }

    /** Resolves the configured shell on the workspace startup worker. */
    fun openDefaultTab(): Boolean = startTab(defaultProfileProvider, install = ::installTab)

    fun recoverablePrograms(): List<ProgramResumeStore.SavedProgram> =
        programResume?.recovery.orEmpty().filterNot { it.id in resumingPrograms }

    fun resumePrograms(programs: List<ProgramResumeStore.SavedProgram>) {
        val store = programResume ?: return
        for (program in programs) {
            if (!resumingPrograms.add(program.id)) continue
            val accepted =
                startTab(
                    profile = {
                        check(store.claim(program)) { appMessages.text("programResume.unavailable") }
                        resumeProfile(program)
                    },
                    onComplete = { resumingPrograms.remove(program.id) },
                    resuming = true,
                    install = ::installTab,
                )
            if (!accepted) resumingPrograms.remove(program.id)
        }
    }

    private fun installTab(
        workspaceTab: TerminalWorkspaceTab,
        onBound: (Throwable?) -> Unit,
    ) {
        val createdPane = createTerminalPane(workspaceTab, onBound)
        panes += createdPane

        val tabId = createdPane.tab.id
        val leaf = LeafNode(createdPane)
        tabRoots[tabId] = leaf

        val container =
            JPanel(BorderLayout()).apply {
                background = Chrome.terminalBackground
                isOpaque = true
                add(leaf.component, BorderLayout.CENTER)
            }
        tabContainers[tabId] = container

        tabContentPanel.add(container, tabId)
        tabBar.addTab(TabEntry(id = tabId, title = workspaceTab.title, profileKind = workspaceTab.profile.kind))
        showPane(tabId)
        updateFrameTitle()
        createdPane.requestFocus()
    }

    private fun startTab(
        profile: () -> TerminalProfile,
        isCurrent: () -> Boolean = { true },
        beforeStart: ((Throwable?) -> Unit) -> Unit = { complete -> complete(null) },
        onComplete: (Boolean) -> Unit = {},
        resuming: Boolean = false,
        install: (TerminalWorkspaceTab, (Throwable?) -> Unit) -> Unit,
    ): Boolean {
        check(SwingUtilities.isEventDispatchThread())
        if (shutdownStarted.get()) return false
        val snapshot = settings.config
        val startupCommand = if (resuming) null else TerminalStartupCommand.fromText(snapshot.startupCommand)
        val capture = programResume?.capture()
        var resolvedProfile: TerminalProfile? = null
        val options =
            TerminalWorkspaceOpenOptions.create { draft ->
                draft.columns = snapshot.columns
                draft.rows = snapshot.rows
                draft.treatAmbiguousAsWide = snapshot.treatAmbiguousAsWide
                draft.maxHistory = snapshot.scrollbackLines
                draft.pasteControlPolicy = snapshot.pasteControlPolicy
                draft.hostPolicy = settings.createHostPolicy()
                draft.showForegroundProcessName = snapshot.showForegroundProcessName
                draft.modeReportCapabilities = modeReportCapabilities
                draft.shellIntegrationEnabled = !resuming
                draft.literalWindowsArguments = resuming
                if (capture != null) {
                    draft.programResumeReports = { report ->
                        capture.report(report, resolvedProfile?.workingDirectory ?: Path.of(System.getProperty("user.home")))
                    }
                }
            }
        var publishedTab: TerminalWorkspaceTab? = null
        var installedPane: TerminalPane? = null

        // A removed pane means intentional cancellation, whereas failed installation still needs an error.
        fun startupIsCurrent(): Boolean = isCurrent() && (installedPane?.let { it in panes } ?: true)
        val accepted =
            workspace.openTabAsync(
                profile = {
                    check(!shutdownStarted.get()) { "Terminal startup was cancelled" }
                    val selectedProfile = profile()
                    resolvedProfile = selectedProfile
                    check(!shutdownStarted.get()) { "Terminal startup was cancelled" }
                    val prepared =
                        if (resuming) {
                            selectedProfile
                        } else {
                            cli.prepare(selectedProfile).let { it.copy(startupCommand = it.startupCommand ?: startupCommand) }
                        }
                    publishStartingTab = { tab ->
                        val ready = CompletableFuture<Unit>()

                        fun completeStartup(failure: Throwable?) {
                            if (failure == null && !shutdownStarted.get() && startupIsCurrent()) {
                                ready.complete(Unit)
                            } else {
                                ready.completeExceptionally(failure ?: CancellationException("Terminal startup was cancelled"))
                            }
                        }

                        fun prepareViewport(
                            pane: TerminalPane,
                            failure: Throwable?,
                        ) {
                            try {
                                if (failure != null || !frame.isDisplayable) {
                                    // An unpacked host has only its configured launch geometry.
                                    completeStartup(failure)
                                } else {
                                    // Establish child bounds before testing initial viewport eligibility.
                                    frame.validate()
                                    val terminal = pane.terminal
                                    synchronizeInitialViewport(
                                        isCurrent = {
                                            !shutdownStarted.get() &&
                                                startupIsCurrent() &&
                                                frame.isDisplayable &&
                                                !tab.session.isClosed &&
                                                terminal.width > 0 &&
                                                terminal.height > 0
                                        },
                                        resize = { complete ->
                                            // Queued window events can invalidate parent layout between attempts.
                                            // Measure the child only after installing that layout.
                                            frame.validate()
                                            terminal.resizeSessionToVisibleGrid(complete)
                                        },
                                        onComplete = ::completeStartup,
                                    )
                                }
                            } catch (failure: Throwable) {
                                completeStartup(failure)
                            }
                        }

                        SwingUtilities.invokeLater {
                            try {
                                check(!shutdownStarted.get() && isCurrent()) { "Terminal startup was cancelled" }
                                publishedTab = tab
                                if (capture != null) resumeCaptures[tab.id] = capture
                                install(tab) { bindingFailure ->
                                    try {
                                        if (bindingFailure != null) throw bindingFailure
                                        val pane = checkNotNull(panes.firstOrNull { it.tab === tab })
                                        pane.terminal.setHostPolicy(settings.createHostPolicy()) { failure ->
                                            try {
                                                if (failure != null) throw failure
                                                check(!shutdownStarted.get() && startupIsCurrent()) { "Terminal startup was cancelled" }
                                                beforeStart { failure -> prepareViewport(pane, failure) }
                                            } catch (failure: Throwable) {
                                                ready.completeExceptionally(failure)
                                            }
                                        }
                                    } catch (failure: Throwable) {
                                        ready.completeExceptionally(failure)
                                    }
                                }
                                installedPane = checkNotNull(panes.firstOrNull { it.tab === tab })
                            } catch (failure: Throwable) {
                                ready.completeExceptionally(failure)
                            }
                        }
                        // No session/admission lock is held: output has not started yet.
                        try {
                            ready.get()
                        } catch (failure: ExecutionException) {
                            throw failure.cause ?: failure
                        }
                    }
                    prepared
                },
                options = options,
            ) { result ->
                publishStartingTab = null
                SwingUtilities.invokeLater {
                    if (shutdownStarted.get() || !startupIsCurrent()) {
                        if (!shutdownStarted.get()) capture?.retire()
                        result.getOrNull()?.let(::retireUnpublishedTab)
                        onComplete(false)
                        return@invokeLater
                    }
                    val failure = result.exceptionOrNull()
                    if (failure != null) {
                        capture?.retire()
                        publishedTab?.let { tab -> panes.firstOrNull { it.tab === tab }?.let(::closePane) }
                        val displayFailure =
                            if (resuming && resolvedProfile != null) {
                                IllegalStateException(appMessages.text("programResume.launchFailed"))
                            } else {
                                failure
                            }
                        showStartError(resolvedProfile, displayFailure)
                    }
                    onComplete(failure == null)
                }
            }
        if (!accepted) showStartError(null, IllegalStateException("Terminal startup queue is full or shutting down"))
        return accepted
    }

    private fun retireUnpublishedTab(tab: TerminalWorkspaceTab) {
        resumeCaptures.remove(tab.id)?.retire()
        tab.session.requestClose()
        if (!shutdownStarted.get() && !workspace.closeTabAsync(tab.id, ::reportWorkspaceCleanup)) {
            LOGGER.fine("Terminal cleanup is already queued or the workspace is shutting down")
        }
    }

    private fun reportWorkspaceCleanup(result: Result<Unit>) {
        result.exceptionOrNull()?.let { LOGGER.log(Level.WARNING, "Terminal workspace cleanup failed", it) }
    }

    /**
     * Closes the tab identified by [id].
     *
     * @return true when the tab is now closed or was already unknown; false
     * when the user rejected closing a live process or cleanup was already queued.
     */
    fun closeTab(id: String): Boolean {
        val root = tabRoots[id] ?: return true
        return confirmClose(root) && closeTabWithoutConfirmation(id, root)
    }

    private fun closeTabWithoutConfirmation(
        id: String,
        root: SplitNode,
    ): Boolean {
        val tabPanes = root.allPanes()
        val ownedIds = workspace.tabSnapshot().filter { tab -> tabPanes.any { it.tab === tab } }.map { it.id }
        if (!shutdownStarted.get() && ownedIds.isNotEmpty() && !workspace.closeTabsAsync(ownedIds, ::reportWorkspaceCleanup)) {
            LOGGER.fine("Terminal tab cleanup is already queued or the workspace is shutting down")
            return false
        }
        windowResizeController.clearTarget()
        var failure: Throwable? = null
        for (pane in tabPanes) {
            panes.remove(pane)
            resumeCaptures.remove(pane.tab.id)?.retire()
            pane.tab.session.requestClose()
            failure = captureCleanupFailure(failure, pane::close)
        }
        tabRoots.remove(id)
        val container = tabContainers.remove(id)
        if (container != null) {
            failure = captureCleanupFailure(failure) { tabContentPanel.remove(container) }
        }
        failure = captureCleanupFailure(failure) { tabBar.removeTab(id) }
        failure = captureCleanupFailure(failure, ::updateFrameTitle)
        failure = captureCleanupFailure(failure) { selectedPane?.let { onTabSelected(it.tab.id) } }
        refreshWindowResizeTarget()
        failure?.let { throw it }
        return true
    }

    /**
     * Closes every open tab and shuts down the workspace after one aggregated
     * confirmation for all live processes.
     *
     * @return true when shutdown was accepted; false when the user cancelled.
     */
    fun closeAllTabs(): Boolean {
        if (!confirmCloseAllTabs()) return false
        closeAllTabsWithoutConfirmation()
        return true
    }

    /** Detaches views immediately; [onComplete] reports completed workspace cleanup from its worker. */
    fun closeAllTabsWithoutConfirmation(onComplete: (Result<Unit>) -> Unit = ::reportWorkspaceCleanup) {
        if (!shutdownStarted.compareAndSet(false, true)) return
        programResume?.seal()
        var failure: Throwable? = null
        failure = captureCleanupFailure(failure, bellDispatcher::close)
        failure = captureCleanupFailure(failure, tabBar::closeProgressAnimation)
        failure = captureCleanupFailure(failure, windowResizeController::close)
        failure = captureCleanupFailure(failure, commandOutputExporter::close)
        failure = captureCleanupFailure(failure) { settings.removeChangeListener(settingsListener) }
        failure =
            captureCleanupFailure(failure) {
                val focusManager = owningFocusManager
                focusManager.removeKeyEventDispatcher(keyEventDispatcher)
                focusManager.removePropertyChangeListener("permanentFocusOwner", paneFocusListener)
            }
        val tabIds = tabRoots.keys.toList()
        for (tabId in tabIds) {
            tabRoots[tabId]?.let { root ->
                failure = captureCleanupFailure(failure) { closeTabWithoutConfirmation(tabId, root) }
            }
        }
        workspace.closeAsync { result ->
            result.fold(workspaceShutdown::complete, workspaceShutdown::completeExceptionally)
            onComplete(result)
        }
        failure = captureCleanupFailure(failure, ::startShutdownCleanup)
        failure?.let { throw it }
    }

    private fun startShutdownCleanup() {
        Thread
            .ofPlatform()
            .name("ketraterm-shutdown")
            .daemon(false)
            .start {
                try {
                    workspaceShutdown.get()
                } catch (failure: Throwable) {
                    LOGGER.log(Level.WARNING, "Terminal workspace shutdown failed", failure)
                } finally {
                    try {
                        programResume?.close()
                    } catch (failure: Exception) {
                        LOGGER.log(Level.WARNING, "Final program resume persistence failed during shutdown", failure)
                    }
                    try {
                        closeCompletionLearningWithinBudget()
                    } catch (failure: Throwable) {
                        LOGGER.log(Level.WARNING, "Final completion learning persistence failed during shutdown", failure)
                    }
                }
            }
    }

    private fun closeCompletionLearningWithinBudget() {
        val registry = completionRegistry
        completionRegistry = null
        val completed =
            runBlocking {
                withTimeoutOrNull(COMPLETION_PERSISTENCE_DURABILITY_BUDGET_MILLIS.milliseconds) {
                    completionTransition?.join()
                    if (registry != null) {
                        if (settings.config.smartSuggestionsEnabled) registry.closeAndFlush() else registry.closeWithoutFlush()
                    }
                    true
                } ?: false
            }
        completionLifecycle.cancel()
        if (!completed) {
            LOGGER.warning(
                "Completion learning persistence exceeded its " +
                    "$COMPLETION_PERSISTENCE_DURABILITY_BUDGET_MILLIS ms shutdown budget; continuing shutdown",
            )
        }
    }

    private fun reloadAllPanes() {
        val theme = settings.theme
        if (theme != appliedTheme) {
            appliedTheme = theme
            KetraTermLookAndFeel.applyPalette(theme.createPalette())
            frame.rootPane.background = Chrome.surface
            frame.rootPane.putClientProperty("JRootPane.titleBarBackground", Chrome.topBarBackground)
            frame.rootPane.putClientProperty("JRootPane.titleBarForeground", Chrome.textPrimary)
            FlatLaf.updateUI()
            tabContentPanel.background = Chrome.terminalBackground
            tabBar.repaint()
        }
        panes.forEach {
            it.tab.showForegroundProcessName = settings.config.showForegroundProcessName
            it.reloadSettings()
        }
        refreshWindowResizeTarget()
        reconcileCompletion()
    }

    /**
     * Switches the active content pane and workspace selection to [id].
     * Called by [TabBar] when the user clicks a different tab.
     */
    fun onTabSelected(id: String) {
        val activePane = getActivePane(id) ?: return
        if (workspace.selectedTab()?.id != activePane.tab.id) {
            workspace.selectTab(activePane.tab.id)
        }
        showPane(id)
        tabBar.updateTitle(id, activePane.tab.title)
        tabBar.updateColor(id, activePane.tab.color?.let { Color.decode(it) })
        updateFrameTitle()
        activePane.requestFocus()
    }

    /**
     * Updates the custom color of the corresponding workspace tab.
     * Called by [TabBar] when a user picks a custom color.
     */
    fun onTabColorChanged(
        id: String,
        colorHex: String?,
    ) {
        val activePane = getActivePane(id) ?: return
        activePane.tab.color = colorHex
    }

    /**
     * Updates the custom title of the corresponding workspace tab.
     * Called by [TabBar] when a user renames a tab.
     */
    fun onTabRenameRequested(
        id: String,
        newName: String?,
    ) {
        val activePane = getActivePane(id) ?: return
        activePane.tab.customTitle = newName
    }

    fun splitPane(
        pane: TerminalPane,
        isVertical: Boolean,
    ) {
        val tabId = tabBar.selectedId() ?: return
        startTab(defaultProfileProvider, isCurrent = { tabRoots[tabId]?.findPane(pane.tab.id) === pane }) { workspaceTab, onBound ->
            installSplit(tabId, pane, isVertical, workspaceTab, onBound)
        }
    }

    private fun installSplit(
        tabId: String,
        pane: TerminalPane,
        isVertical: Boolean,
        workspaceTab: TerminalWorkspaceTab,
        onBound: (Throwable?) -> Unit,
    ) {
        val root = checkNotNull(tabRoots[tabId])
        val createdPane = createTerminalPane(workspaceTab, onBound)

        windowResizeController.clearTarget()
        panes += createdPane

        val newRoot = splitNodeInTree(root, pane, createdPane, isVertical)
        tabRoots[tabId] = newRoot

        val container = tabContainers[tabId] ?: return
        container.removeAll()
        container.add(newRoot.component, BorderLayout.CENTER)
        container.revalidate()
        container.repaint()

        refreshWindowResizeTarget()

        createdPane.requestFocus()
        updateFrameTitle()
    }

    private fun createTerminalPane(
        workspaceTab: TerminalWorkspaceTab,
        onBound: (Throwable?) -> Unit,
    ): TerminalPane =
        try {
            // Session creation may outlive a settings change before the pane exists to receive it.
            workspaceTab.showForegroundProcessName = settings.config.showForegroundProcessName
            val registry = ensureCompletionRegistry()
            val completionProvider =
                registry?.createProvider(
                    session = workspaceTab.session,
                    profileId = workspaceTab.profile.id,
                    workingDirectoryUriProvider = { workspaceTab.currentWorkingDirectoryUri },
                    shellCapabilities = workspaceTab.profile.kind.completionShellCapabilities(),
                )
            TerminalPane.create(
                tab = workspaceTab,
                settings = settings,
                completionProvider = completionProvider,
                onBound = onBound,
                onContextMenu = ::showPaneContextMenu,
                onClose = ::closePane,
            )
        } catch (failure: Throwable) {
            val cleanupFailure = captureCleanupFailure(failure) { retireUnpublishedTab(workspaceTab) }
            throw requireNotNull(cleanupFailure)
        }

    private fun splitNodeInTree(
        current: SplitNode,
        target: TerminalPane,
        newPane: TerminalPane,
        isVertical: Boolean,
    ): SplitNode =
        when (current) {
            is LeafNode -> {
                if (current.pane === target) {
                    val left = LeafNode(current.pane)
                    val right = LeafNode(newPane)
                    val splitPane = createStyledSplitPane(isVertical, left.component, right.component)
                    ParentNode(left, right, splitPane)
                } else {
                    current
                }
            }
            is ParentNode -> {
                current.left = splitNodeInTree(current.left, target, newPane, isVertical)
                current.right = splitNodeInTree(current.right, target, newPane, isVertical)
                current.splitPane.leftComponent = current.left.component
                current.splitPane.rightComponent = current.right.component
                current
            }
        }

    fun closePane(pane: TerminalPane) {
        closePane(pane, openReplacementWhenLastPane = false)
    }

    private fun closePane(
        pane: TerminalPane,
        openReplacementWhenLastPane: Boolean,
    ) {
        val tabId = visualTabIdForPane(pane) ?: return
        val root = tabRoots[tabId] ?: return
        val allPanes = root.allPanes()

        if (allPanes.size <= 1) {
            if (openReplacementWhenLastPane) {
                closeTabWithoutUserPrompt(tabId)
            } else if (!closeTab(tabId)) {
                return
            }
            if (openReplacementWhenLastPane && tabRoots.isEmpty()) {
                openDefaultTab()
            }
            return
        }

        if (!openReplacementWhenLastPane && !confirmClose(listOf(pane))) return
        if (workspace.tabSnapshot().any { it === pane.tab } && !workspace.closeTabAsync(pane.tab.id, ::reportWorkspaceCleanup)) {
            LOGGER.fine("Terminal pane cleanup is already queued or the workspace is shutting down")
            return
        }

        var failure: Throwable? = null
        val newRoot = root.removePane(pane)
        if (newRoot != null) {
            tabRoots[tabId] = newRoot
            val container = tabContainers[tabId]
            if (container != null) {
                failure =
                    captureCleanupFailure(failure) {
                        container.removeAll()
                        container.add(newRoot.component, BorderLayout.CENTER)
                        container.revalidate()
                        container.repaint()
                    }
            }
        }

        panes.remove(pane)
        resumeCaptures.remove(pane.tab.id)?.retire()
        pane.tab.session.requestClose()
        failure = captureCleanupFailure(failure, pane::close)

        val newActive = getActivePane(tabId)
        refreshWindowResizeTarget()
        failure = captureCleanupFailure(failure) { newActive?.requestFocus() }
        failure = captureCleanupFailure(failure, ::updateFrameTitle)
        failure?.let { throw it }
    }

    fun closeActivePane() {
        val tabId = tabBar.selectedId() ?: return
        val activePane = getActivePane(tabId) ?: return
        closePane(activePane)
    }

    fun getActivePane(tabId: String): TerminalPane? {
        val root = tabRoots[tabId] ?: return null
        val focused = focusOwner()
        return root.findActivePane(focused) ?: root.allPanes().firstOrNull()
    }

    private fun visualTabIdForPane(pane: TerminalPane): String? =
        tabRoots.entries.firstOrNull { (_, root) -> root.allPanes().any { it === pane } }?.key

    fun showPaneContextMenu(
        pane: TerminalPane,
        request: SwingTerminalContextMenuRequest,
    ) {
        val menu = JPopupMenu()

        val hyperlink = request.hyperlink
        if (hyperlink != null) {
            menu.add(
                JMenuItem(appMessages.text("menu.openLink")).apply {
                    addActionListener { hyperlink.open() }
                },
            )
            menu.add(
                JMenuItem(appMessages.text("menu.copyLink")).apply {
                    isEnabled = hyperlink.uri != null
                    addActionListener { hyperlink.copyUri() }
                },
            )
            menu.addSeparator()
        }

        val copyItem =
            JMenuItem(appMessages.text("menu.copy")).apply {
                isEnabled = request.hasSelection()
                addActionListener { request.copySelection() }
            }
        val pasteItem =
            JMenuItem(appMessages.text("menu.paste")).apply {
                isEnabled = !pane.tab.session.isClosed
                addActionListener { request.pasteClipboard() }
            }
        val selectAllItem =
            JMenuItem(appMessages.text("menu.selectAll")).apply {
                addActionListener { request.selectAll() }
            }
        val searchItem =
            JMenuItem(appMessages.text("menu.search")).apply {
                addActionListener { pane.openSearch() }
            }
        val clearItem =
            JMenuItem(appMessages.text("menu.clear")).apply {
                isEnabled = !pane.tab.session.isClosed
                addActionListener { request.clearScreen() }
            }

        menu.add(copyItem)
        menu.add(pasteItem)
        menu.add(selectAllItem)
        menu.add(searchItem)
        menu.add(clearItem)

        val commandRecordId = pane.terminal.commandRecordAt(request.x, request.y)
        if (commandRecordId != 0) {
            menu.addSeparator()
            menu.add(
                JMenuItem(appMessages.text("menu.copyCommand")).apply {
                    isEnabled = pane.tab.session.shellIntegrationState
                        .commandText(commandRecordId) != null
                    addActionListener { pane.terminal.copyCommandTextToClipboard(commandRecordId) }
                },
            )
            menu.add(
                JMenuItem(appMessages.text("menu.copyCommandOutput")).apply {
                    addActionListener { pane.terminal.copyCommandOutputToClipboard(commandRecordId) }
                },
            )
            menu.add(
                JMenuItem(appMessages.text("menu.exportCommandOutput")).apply {
                    addActionListener { exportCommandOutput(pane, commandRecordId) }
                },
            )
        }
        menu.addSeparator()

        val directoryUri = pane.tab.currentWorkingDirectoryUri
        val openHereItem =
            LocalDirectoryMenuItem(
                menu,
                directoryUri,
                isCurrent = { !shutdownStarted.get() && pane in panes && pane.tab.currentWorkingDirectoryUri == directoryUri },
                open = { directory -> openTab(pane.tab.profile.copy(workingDirectory = directory)) },
            )
        menu.add(openHereItem)
        menu.addSeparator()

        val splitVert =
            JMenuItem(appMessages.text("menu.splitVertical")).apply {
                addActionListener {
                    splitPane(pane, isVertical = true)
                }
            }
        val splitHor =
            JMenuItem(appMessages.text("menu.splitHorizontal")).apply {
                addActionListener {
                    splitPane(pane, isVertical = false)
                }
            }

        menu.add(splitVert)
        menu.add(splitHor)

        val closeItem =
            JMenuItem(appMessages.text("menu.closePane")).apply {
                addActionListener {
                    closePane(pane)
                }
            }
        menu.addSeparator()
        menu.add(closeItem)

        menu.show(request.terminal, request.x, request.y)
    }

    private fun exportCommandOutput(
        pane: TerminalPane,
        commandRecordId: Int,
    ) {
        val chooser = JFileChooser().apply { selectedFile = java.io.File(appMessages.text("export.defaultFileName")) }
        if (chooser.showSaveDialog(frame) != JFileChooser.APPROVE_OPTION) return
        commandOutputExporter.export(
            chooser.selectedFile.toPath(),
            { pane.terminal.commandOutputTextAsync(commandRecordId) },
        ) { exception ->
            SwingMessageDialogs.show(
                frame,
                SwingDialogRequest(
                    appMessages.text("export.errorTitle"),
                    exception.message ?: exception.javaClass.name,
                    SwingDialogRequest.Severity.ERROR,
                    options = listOf(appMessages.text("button.ok")),
                ),
            )
        }
    }

    private fun createStyledSplitPane(
        isVertical: Boolean,
        left: Component,
        right: Component,
    ): JSplitPane {
        val orientation = if (isVertical) JSplitPane.HORIZONTAL_SPLIT else JSplitPane.VERTICAL_SPLIT
        return JSplitPane(orientation, left, right).apply {
            border = null
            dividerSize = 4
            isContinuousLayout = true
            resizeWeight = 0.5
            setUI(
                object : javax.swing.plaf.basic.BasicSplitPaneUI() {
                    override fun createDefaultDivider(): javax.swing.plaf.basic.BasicSplitPaneDivider =
                        object : javax.swing.plaf.basic.BasicSplitPaneDivider(this) {
                            override fun paint(g: Graphics) {
                                g.color = Chrome.border
                                g.fillRect(0, 0, width, height)
                            }
                        }
                },
            )
            background = Chrome.terminalBackground
        }
    }

    // -------------------------------------------------------------------------
    // Private helpers
    // -------------------------------------------------------------------------

    private fun showPane(tabId: String) {
        (tabContentPanel.layout as CardLayout).show(tabContentPanel, tabId)
        refreshWindowResizeTarget()
    }

    private fun refreshWindowResizeTarget() {
        val pane = (tabRoots[tabBar.selectedId()] as? LeafNode)?.pane
        if (shutdownStarted.get() || !settings.config.shellRequestResizeWindow || pane == null || pane.tab.session.isClosed) {
            windowResizeController.clearTarget()
        } else {
            windowResizeController.setTarget(pane.tab.session, pane.terminal)
        }
    }

    private fun closeTabWithoutUserPrompt(id: String) {
        val root = tabRoots[id] ?: return
        closeTabWithoutConfirmation(id, root)
    }

    private fun confirmClose(root: SplitNode): Boolean = confirmClose(root.allPanes())

    private fun confirmClose(panesToClose: List<TerminalPane>): Boolean {
        val liveProcessCount =
            panesToClose.count {
                !it.tab.session.isClosed &&
                    it.tab.session.shellIntegrationState
                        .hasRunningCommand()
            }
        if (liveProcessCount == 0) return true
        val displayName = closeDisplayName(panesToClose)
        return closeConfirmation.confirmClose(TerminalCloseRequest(displayName, liveProcessCount))
    }

    private fun confirmCloseAllTabs(): Boolean {
        val tabIds = tabRoots.keys.toList()
        val liveProcessCount =
            tabIds.sumOf { tabId ->
                tabRoots[tabId]?.allPanes()?.count {
                    !it.tab.session.isClosed &&
                        it.tab.session.shellIntegrationState
                            .hasRunningCommand()
                } ?: 0
            }
        return liveProcessCount == 0 ||
            closeConfirmation.confirmClose(
                TerminalCloseRequest(
                    displayName = Chrome.APP_TITLE,
                    liveProcessCount = liveProcessCount,
                ),
            )
    }

    private fun closeDisplayName(panesToClose: List<TerminalPane>): String {
        if (panesToClose.size == 1) return panesToClose[0].tab.title
        val active = tabBar.selectedId()?.let(::getActivePane)
        if (active != null && panesToClose.any { it === active }) return active.tab.title
        return panesToClose.firstOrNull()?.tab?.title ?: Chrome.APP_TITLE
    }

    private fun updateTabColor(
        tabId: String,
        colorHex: String?,
    ) {
        val visualTabId = tabRoots.entries.find { (_, root) -> root.allPanes().any { it.tab.id == tabId } }?.key ?: tabId
        val activePane = getActivePane(visualTabId)
        if (activePane?.tab?.id == tabId) {
            val color = colorHex?.let { Color.decode(it) }
            tabBar.updateColor(visualTabId, color)
        }
    }

    private fun updateFrameTitle() = refreshStatusPresentation()

    /** Reads retained state at delivery time; one EDT wake covers bursts from every session. */
    private fun refreshStatusPresentation() {
        check(SwingUtilities.isEventDispatchThread())
        for ((tabId, root) in tabRoots) {
            val pane = getActivePane(tabId) ?: continue
            val title = pane.tab.title
            val session = pane.tab.session
            val status = session.programStatuses.value.maxByOrNull { it.presentationPriority() }
            val paneNumber = if (status != null && root is ParentNode) root.allPanes().indexOf(pane) + 1 else null
            tabBar.updateTitle(tabId, title)
            tabBar.updateProgress(tabId, session.progress.value)
            tabBar.updateProgramStatus(tabId, status, title, paneNumber)
        }
        val title = tabBar.selectedDisplayTitle() ?: Chrome.APP_TITLE
        if (frame.title != title) frame.title = title
        val nextProgress =
            selectedPane
                ?.tab
                ?.session
                ?.progress
                ?.value ?: TerminalProgress.HIDDEN
        if (windowProgress != nextProgress) {
            windowProgressPublisher(nextProgress)
            windowProgress = nextProgress
        }
    }

    private fun queueStatusRefresh() {
        if (shutdownStarted.get() || !statusRefreshPending.compareAndSet(false, true)) return
        SwingUtilities.invokeLater {
            statusRefreshPending.set(false)
            if (!shutdownStarted.get()) refreshStatusPresentation()
        }
    }

    private fun showStartError(
        profile: TerminalProfile?,
        exception: Throwable,
    ) {
        SwingMessageDialogs.show(
            frame,
            SwingDialogRequest(
                appMessages.text("startup.errorTitle", profile?.displayName ?: appMessages.text("profile.defaultShell")),
                exception.message ?: exception.javaClass.name,
                SwingDialogRequest.Severity.ERROR,
                options = listOf(appMessages.text("button.ok")),
            ),
        )
    }

    private inner class StandaloneWorkspaceListener : TerminalWorkspaceListener {
        override fun progressChanged(
            tab: TerminalWorkspaceTab,
            progress: TerminalProgress,
        ) {
            queueStatusRefresh()
        }

        override fun programStatusesChanged(
            tab: TerminalWorkspaceTab,
            statuses: List<TerminalProgramStatus>,
        ) {
            queueStatusRefresh()
        }

        override fun tabOpened(tab: TerminalWorkspaceTab) {
            checkNotNull(publishStartingTab) { "Standalone startup must use the workspace worker" }(tab)
        }

        override fun currentWorkingDirectoryChanged(
            tab: TerminalWorkspaceTab,
            uri: String,
        ) {
            SwingUtilities.invokeLater {
                panes.firstOrNull { it.tab == tab }?.terminal?.refreshShellSuggestions()
            }
        }

        override fun commandFinished(
            tab: TerminalWorkspaceTab,
            metadata: TerminalShellIntegrationCommandMetadata,
        ) {
            val config = settings.config
            val durationMillis =
                if (config.commandFinishedAlertsEnabled) {
                    tab.session.shellIntegrationState.commandDurationMillis(metadata.recordId)
                } else {
                    null
                }
            if (
                TerminalCommandFinishedAlerts.shouldNotify(
                    metadata,
                    durationMillis,
                    config.commandFinishedAlertsEnabled,
                    config.commandFinishedAlertThresholdSeconds,
                    focused = false,
                    notificationsAllowed = config.desktopNotificationsEnabled,
                ) &&
                pendingCommandFinishedAlerts.add(tab.id)
            ) {
                SwingUtilities.invokeLater {
                    try {
                        if (shutdownStarted.get() || tab.session.isClosed || !frame.isDisplayable) return@invokeLater
                        val pane = panes.firstOrNull { it.tab === tab } ?: return@invokeLater
                        val focus = focusOwner()
                        val paneComponent = pane.component
                        val focusInsidePane = focus != null && SwingUtilities.isDescendingFrom(focus, paneComponent)
                        val paneFocused = focus === paneComponent || focusInsidePane
                        val current = settings.config
                        if (
                            !TerminalCommandFinishedAlerts.shouldNotify(
                                metadata,
                                durationMillis,
                                current.commandFinishedAlertsEnabled,
                                current.commandFinishedAlertThresholdSeconds,
                                focused = paneFocused,
                                notificationsAllowed = current.desktopNotificationsEnabled && tab.session.hostNotificationsAllowed,
                            )
                        ) {
                            return@invokeLater
                        }
                        val exitCode = metadata.exitCode
                        val body =
                            when (exitCode) {
                                null -> appMessages.text("commandAlert.unknown")
                                0 -> appMessages.text("commandAlert.success")
                                else -> appMessages.text("commandAlert.failure", exitCode)
                            }
                        commandFinishedNotifier(
                            appMessages.text("commandAlert.title"),
                            body,
                            if (exitCode != null && exitCode != 0) NotificationLevel.WARNING else NotificationLevel.INFO,
                        )
                    } finally {
                        pendingCommandFinishedAlerts.remove(tab.id)
                    }
                }
            }
            if (!config.smartSuggestionsEnabled) return
            metadata.commandText?.let { command ->
                completionRegistry?.recordFinishedCommand(
                    commandLine = command,
                    successful = metadata.lifecycle == TerminalShellIntegrationCommandLifecycle.SUCCEEDED,
                    profileId = tab.profile.id,
                    workingDirectoryUri = metadata.workingDirectoryUri,
                    usedAtEpochMillis = metadata.finishedAtEpochMillis ?: System.currentTimeMillis(),
                )
            }
        }

        override fun bell(tab: TerminalWorkspaceTab) {
            val modes = tab.session.modeSnapshot
            bellDispatcher.request(tab.id, modes.isBellIsUrgent, modes.isPopOnBell)
        }

        override fun titleChanged(
            tab: TerminalWorkspaceTab,
            title: String,
        ) {
            queueStatusRefresh()
        }

        override fun colorChanged(
            tab: TerminalWorkspaceTab,
            color: String?,
        ) {
            SwingUtilities.invokeLater {
                updateTabColor(tab.id, tab.color)
            }
        }

        override fun sessionClosed(
            tab: TerminalWorkspaceTab,
            exitCode: Int?,
            failure: Throwable?,
        ) {
            SwingUtilities.invokeLater {
                resumeCaptures.remove(tab.id)?.retire()
                val pane = panes.firstOrNull { it.tab == tab } ?: return@invokeLater
                if (failure != null ||
                    exitCode != 0 ||
                    tab.session.programStatuses.value
                        .isNotEmpty()
                ) {
                    pane.showExitStatus(exitCode, failure)
                    refreshWindowResizeTarget()
                } else {
                    closePane(pane, openReplacementWhenLastPane = true)
                }
            }
        }

        override fun startupCommandCancelled(tab: TerminalWorkspaceTab) {
            SwingUtilities.invokeLater {
                if (panes.none { it.tab == tab }) return@invokeLater
                SwingMessageDialogs.show(
                    frame,
                    SwingDialogRequest(
                        appMessages.text("startup.skippedTitle"),
                        appMessages.text("startup.skipped"),
                        SwingDialogRequest.Severity.INFORMATION,
                        options = listOf(appMessages.text("button.ok")),
                    ),
                )
            }
        }

        override fun showNotification(
            tab: TerminalWorkspaceTab,
            title: String,
            body: String,
            level: NotificationLevel,
        ) {
            if (settings.config.desktopNotificationsEnabled) {
                DesktopNotificationManager.showNotification(title, body, level)
            }
        }

        override suspend fun readClipboard(
            tab: TerminalWorkspaceTab,
            request: TerminalClipboardReadRequest,
        ): TerminalClipboardReadResult =
            withContext(Dispatchers.Swing) {
                // Pane publication and earlier allowed writes complete on the EDT before this lookup.
                if (shutdownStarted.get()) return@withContext TerminalClipboardReadResult.Unavailable
                val pane = panes.firstOrNull { it.tab === tab } ?: return@withContext TerminalClipboardReadResult.Unavailable
                clipboardReader.read(
                    request,
                    pane.clipboardReadPrompt,
                    SwingClipboardPrompts.readQuestion(tab.profile.displayName),
                    TerminalClipboardHandler.SYSTEM,
                )
            }

        override suspend fun accessMimeClipboard(
            tab: TerminalWorkspaceTab,
            request: TerminalMimeClipboardRequest,
        ): TerminalMimeClipboardResult =
            withContext(Dispatchers.Swing) {
                if (shutdownStarted.get()) return@withContext TerminalMimeClipboardResult.Unavailable
                val pane = panes.firstOrNull { it.tab === tab } ?: return@withContext TerminalMimeClipboardResult.Unavailable
                clipboardReader.accessMime(
                    request,
                    pane.clipboardReadPrompt,
                    SwingClipboardPrompts.mimeQuestion(tab.profile.displayName, request),
                )
            }

        override fun terminalClipboardWrite(
            tab: TerminalWorkspaceTab,
            event: TerminalClipboardWriteEvent,
        ) {
            if (!targetsHostClipboard(event.selection)) return
            SwingUtilities.invokeLater {
                val pane = panes.firstOrNull { it.tab === tab } ?: return@invokeLater
                if (!pane.clipboardReadPrompt.isWriteBlocked) pane.terminal.copyTextToClipboard(event.text)
            }
        }

        override fun terminalClipboardPrompt(
            tab: TerminalWorkspaceTab,
            event: TerminalClipboardPromptEvent,
        ) {
            if (!targetsHostClipboard(event.selection)) return
            SwingUtilities.invokeLater {
                val pane = panes.firstOrNull { it.tab === tab } ?: return@invokeLater
                if (pane.clipboardReadPrompt.isWriteBlocked) return@invokeLater
                val request = SwingClipboardPrompts.writeConfirmation(tab.profile.displayName, event.text)
                if (SwingMessageDialogs.show(frame, request) == 0 && !pane.clipboardReadPrompt.isWriteBlocked) {
                    pane.terminal.copyTextToClipboard(event.text)
                }
            }
        }

        override fun resizeWindow(
            tab: TerminalWorkspaceTab,
            rows: Int,
            columns: Int,
        ) {
            if (windowResizeController.request(tab.session, rows, columns)) {
                tab.session.resize(columns, rows)
            }
        }

        override fun columnModeChanged(
            tab: TerminalWorkspaceTab,
            rows: Int,
            columns: Int,
        ) {
            windowResizeController.request(tab.session, rows, columns, preserveGrid = true)
        }

        override fun moveWindow(
            tab: TerminalWorkspaceTab,
            x: Int,
            y: Int,
        ) {
            if (settings.config.shellRequestWindowManipulation) {
                SwingUtilities.invokeLater {
                    frame.setLocation(x, y)
                }
            }
        }

        override fun minimizeWindow(tab: TerminalWorkspaceTab) {
            if (settings.config.shellRequestWindowManipulation) {
                SwingUtilities.invokeLater {
                    frame.state = Frame.ICONIFIED
                }
            }
        }

        override fun deminimizeWindow(tab: TerminalWorkspaceTab) {
            if (settings.config.shellRequestWindowManipulation) {
                SwingUtilities.invokeLater {
                    frame.state = Frame.NORMAL
                }
            }
        }

        override fun raiseWindow(tab: TerminalWorkspaceTab) {
            if (settings.config.shellRequestWindowManipulation) {
                SwingUtilities.invokeLater {
                    frame.toFront()
                }
            }
        }

        override fun lowerWindow(tab: TerminalWorkspaceTab) {
            if (settings.config.shellRequestWindowManipulation) {
                SwingUtilities.invokeLater {
                    frame.toBack()
                }
            }
        }

        override fun setMaximized(
            tab: TerminalWorkspaceTab,
            maximize: Boolean,
        ) {
            if (settings.config.shellRequestWindowManipulation) {
                SwingUtilities.invokeLater {
                    if (maximize) {
                        frame.extendedState = Frame.MAXIMIZED_BOTH
                    } else {
                        frame.extendedState = Frame.NORMAL
                    }
                }
            }
        }
    }

    /** Clears learning across panes and on disk, including when suggestions are disabled. */
    fun resetCompletionLearning(): Deferred<Unit> {
        check(SwingUtilities.isEventDispatchThread()) { "Reset completion learning on the EDT" }
        check(!shutdownStarted.get()) { "terminal window is closing" }
        val previous = completionTransition
        panes.forEach { it.setCompletionProvider(null) }
        val reset =
            completionLifecycle.async(start = CoroutineStart.LAZY) {
                previous?.join()
                val persisted =
                    withContext(Dispatchers.Swing) {
                        check(!shutdownStarted.get()) { "terminal window is closing" }
                        val registry =
                            completionRegistry ?: createCompletionRegistry(persistenceEnabled = false)
                                .also { completionRegistry = it }
                        registry.resetLearning()
                    }
                persisted.await()
            }
        startCompletionTransition(reset)
        return reset
    }

    private fun createCompletionRegistry(persistenceEnabled: Boolean): StandaloneCompletionRegistry =
        StandaloneCompletionRegistry.create(
            persistencePath = settings.commandCompletionStatsPath,
            previousPersistencePath = settings.previousCommandCompletionStatsPath,
            persistenceEnabled = persistenceEnabled,
            onPersistenceLoadFailure = { LOGGER.log(Level.WARNING, "Completion learning could not be loaded", it) },
        )

    private fun ensureCompletionRegistry(): StandaloneCompletionRegistry? {
        if (!settings.config.smartSuggestionsEnabled || shutdownStarted.get() || completionTransition != null) return null
        return completionRegistry ?: createCompletionRegistry(settings.config.persistentSuggestionLearningEnabled)
            .also { completionRegistry = it }
    }

    // A reset and retirement share the same barrier: only one owner may write the learning file.
    private fun startCompletionTransition(transition: Job) {
        completionTransition = transition
        transition.invokeOnCompletion {
            SwingUtilities.invokeLater {
                if (completionTransition === transition) {
                    completionTransition = null
                    if (!shutdownStarted.get()) reconcileCompletion(refreshProviders = true)
                }
            }
        }
        transition.start()
    }

    private fun reconcileCompletion(refreshProviders: Boolean = false) {
        if (completionTransition != null) return
        if (!settings.config.smartSuggestionsEnabled) {
            panes.forEach { it.setCompletionProvider(null) }
            val retiring = completionRegistry ?: return
            completionRegistry = null
            startCompletionTransition(completionLifecycle.launch(start = CoroutineStart.LAZY) { retiring.closeWithoutFlush() })
            return
        }
        if (panes.isEmpty()) {
            completionRegistry?.setPersistenceEnabled(settings.config.persistentSuggestionLearningEnabled)
            return
        }
        val previous = completionRegistry
        val registry = ensureCompletionRegistry() ?: return
        registry.setPersistenceEnabled(settings.config.persistentSuggestionLearningEnabled)
        if (previous === registry && !refreshProviders) return
        panes.forEach { pane ->
            if (pane.tab.session.isClosed) {
                pane.setCompletionProvider(null)
                return@forEach
            }
            pane.setCompletionProvider(
                registry.createProvider(
                    session = pane.tab.session,
                    profileId = pane.tab.profile.id,
                    workingDirectoryUriProvider = { pane.tab.currentWorkingDirectoryUri },
                    shellCapabilities =
                        pane.tab.profile.kind
                            .completionShellCapabilities(),
                ),
            )
        }
    }

    private companion object {
        private val LOGGER: Logger = Logger.getLogger(TabManager::class.java.name)
        private const val INITIAL_TAB_CAPACITY = 4
        private const val COMPLETION_PERSISTENCE_DURABILITY_BUDGET_MILLIS = 500L

        private fun targetsHostClipboard(selection: String): Boolean = selection.isEmpty() || selection.indexOf('c') >= 0
    }
}

internal sealed interface SplitNode {
    val component: Component

    fun findPane(id: String): TerminalPane?

    fun findActivePane(focusedComponent: Component?): TerminalPane?

    fun allPanes(): List<TerminalPane>

    fun removePane(pane: TerminalPane): SplitNode?
}

internal class LeafNode(
    val pane: TerminalPane,
) : SplitNode {
    override val component: Component get() = pane.component

    override fun findPane(id: String): TerminalPane? = if (pane.tab.id == id) pane else null

    override fun findActivePane(focusedComponent: Component?): TerminalPane? {
        if (focusedComponent != null &&
            (pane.component == focusedComponent || SwingUtilities.isDescendingFrom(focusedComponent, pane.component))
        ) {
            return pane
        }
        return null
    }

    override fun allPanes(): List<TerminalPane> = listOf(pane)

    override fun removePane(pane: TerminalPane): SplitNode? = if (this.pane === pane) null else this
}

internal class ParentNode(
    var left: SplitNode,
    var right: SplitNode,
    val splitPane: JSplitPane,
) : SplitNode {
    override val component: Component get() = splitPane

    override fun findPane(id: String): TerminalPane? = left.findPane(id) ?: right.findPane(id)

    override fun findActivePane(focusedComponent: Component?): TerminalPane? =
        left.findActivePane(focusedComponent) ?: right.findActivePane(focusedComponent)

    override fun allPanes(): List<TerminalPane> = left.allPanes() + right.allPanes()

    override fun removePane(pane: TerminalPane): SplitNode {
        val nextLeft = left.removePane(pane)
        val nextRight = right.removePane(pane)
        if (nextLeft == null) return right
        if (nextRight == null) return left
        left = nextLeft
        right = nextRight
        splitPane.leftComponent = left.component
        splitPane.rightComponent = right.component
        return this
    }
}
