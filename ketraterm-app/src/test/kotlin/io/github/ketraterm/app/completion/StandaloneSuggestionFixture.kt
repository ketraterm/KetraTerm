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
package io.github.ketraterm.app.completion

import io.github.ketraterm.app.config.KetraTermConfigManager
import io.github.ketraterm.app.config.KetraTermSettings
import io.github.ketraterm.app.ui.captureCleanupFailure
import io.github.ketraterm.input.event.TerminalKey
import io.github.ketraterm.input.event.TerminalKeyEvent
import io.github.ketraterm.input.event.TerminalTextReplacementEvent
import io.github.ketraterm.session.TerminalInputAdmission
import io.github.ketraterm.session.TerminalSession
import io.github.ketraterm.session.TerminalSessionState
import io.github.ketraterm.session.TerminalStartupCommand
import io.github.ketraterm.ui.swing.api.SwingHostServices
import io.github.ketraterm.ui.swing.api.SwingTerminal
import io.github.ketraterm.ui.swing.suggestion.*
import io.github.ketraterm.workspace.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.swing.Swing
import java.awt.event.*
import java.awt.image.BufferedImage
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicReference
import javax.imageio.ImageIO
import javax.swing.JComponent
import javax.swing.JFrame
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** Real standalone wiring and component input, with bounded event waits and failure-safe ownership. */
internal class StandaloneSuggestionFixture private constructor(
    val tab: TerminalWorkspaceTab,
    val provider: SwingShellSuggestionProvider,
    private val settings: KetraTermSettings,
) {
    val session get() = tab.session
    private val publications = Channel<Pair<String?, SwingShellSuggestionViewSnapshot>>(Channel.UNLIMITED)
    private val feedbackEvents = Channel<SwingShellSuggestionFeedback>(Channel.UNLIMITED)
    private val bound = CompletableDeferred<Unit>()
    private val focused = CompletableDeferred<Unit>()
    private var popup: JComponent? = null
    private var window: JFrame? = null
    private var latestSnapshot = SwingShellSuggestionViewSnapshot.EMPTY
    private var latestRequest: SwingShellSuggestionRequest? = null
    private var latestProviderCollection = AtomicReference("not opened")
    private var viewListener: SwingShellSuggestionViewListener? = null
    private val terminal =
        SwingTerminal(
            settingsProvider = settings::current,
            hostServices =
                SwingHostServices.create { draft ->
                    draft.shellSuggestionViewFactory =
                        SwingShellSuggestionViewFactory { listener ->
                            viewListener = listener
                            val view = SwingShellSuggestionViewFactory.DEFAULT.create(listener)
                            popup = view.component
                            object : SwingShellSuggestionView by view {
                                override fun update(snapshot: SwingShellSuggestionViewSnapshot) {
                                    view.update(snapshot)
                                    latestSnapshot = snapshot
                                    publications.trySend(latestRequest?.commandText to snapshot).getOrThrow()
                                }
                            }
                        }
                },
        )

    private suspend fun start(
        decorateProvider: (SwingShellSuggestionProvider) -> SwingShellSuggestionProvider,
        shared: Boolean,
    ) {
        withContext(Dispatchers.Swing) {
            terminal.preferredSize = terminal.preferredGridSize(COLUMNS, ROWS)
            val effectiveProvider = decorateProvider(provider)
            val fixtureProvider =
                object : SwingShellSuggestionProvider {
                    override fun suggestions(request: SwingShellSuggestionRequest) = effectiveProvider.suggestions(request)

                    override fun open(request: SwingShellSuggestionRequest): SwingShellSuggestionSource {
                        latestRequest = request
                        val collection = AtomicReference("opened; collection not started")
                        latestProviderCollection = collection
                        val source = effectiveProvider.open(request)
                        val originalFeedback = source.feedbackHandler
                        return SwingShellSuggestionSource(
                            suggestions =
                                source.suggestions
                                    .onStart { collection.set("collection started") }
                                    .onCompletion { cause ->
                                        collection.updateAndGet { "$it; completed with ${cause ?: "success"}" }
                                    },
                            feedbackHandler =
                                { feedback ->
                                    originalFeedback.onSuggestionFeedback(feedback)
                                    feedbackEvents.trySend(feedback)
                                },
                        )
                    }
                }
            if (shared) terminal.setSharedShellSuggestionProvider(fixtureProvider) else terminal.setShellSuggestionProvider(fixtureProvider)
            terminal.bind(session) { failure ->
                if (failure == null) bound.complete(Unit) else bound.completeExceptionally(failure)
            }
            terminal.addFocusListener(
                object : FocusAdapter() {
                    override fun focusGained(event: FocusEvent) {
                        focused.complete(Unit)
                    }
                },
            )
            val frame = JFrame("KetraTerm suggestion smoke: ${tab.profile.id}")
            window = frame
            frame.defaultCloseOperation = JFrame.DISPOSE_ON_CLOSE
            frame.addWindowFocusListener(
                object : WindowAdapter() {
                    override fun windowGainedFocus(event: WindowEvent) {
                        terminal.requestFocusInWindow()
                    }
                },
            )
            frame.contentPane.add(terminal)
            frame.pack()
            frame.isVisible = true
            terminal.requestFocusInWindow()
        }
        withTimeout(15.seconds) { bound.await() }
        withTimeout(15.seconds) { focused.await() }
        awaitLine("", requireShellCompletion = tab.profile.kind == TerminalProfileKind.POWERSHELL)
    }

    suspend fun awaitPopup(
        line: String,
        replacement: String,
    ): SwingShellSuggestionViewSnapshot {
        var lastUpdate: Pair<String?, SwingShellSuggestionViewSnapshot>? = null
        try {
            return withTimeout(15.seconds) {
                var snapshot: SwingShellSuggestionViewSnapshot
                do {
                    var update = publications.tryReceive().getOrNull()
                    while (update == null) {
                        if (!withContext(Dispatchers.Swing) { terminal.isFocusOwner }) {
                            focusTerminal()
                        }
                        update = withTimeoutOrNull(250.milliseconds) { publications.receive() }
                    }
                    lastUpdate = update
                    snapshot = update.second
                } while (update.first != line ||
                    snapshot.visibleSuggestions.none {
                        it.replacementText == replacement && it.replacementEndOffset == line.length
                    }
                )
                snapshot
            }
        } catch (failure: TimeoutCancellationException) {
            val state =
                withContext(Dispatchers.Swing) {
                    "focused=${terminal.isFocusOwner}, popup=${terminal.currentShellSuggestionState()}; " +
                        "latest provider request=$latestRequest; provider collection=${latestProviderCollection.get()}; " +
                        "current projection=${session.activeShellCommandLine()}"
                }
            throw AssertionError(
                "Expected '$replacement' for '$line'; $state; last update (request text, popup)=$lastUpdate\n${screenText()}",
                failure,
            )
        }
    }

    suspend fun awaitLine(
        line: String,
        requireShellCompletion: Boolean = false,
    ) {
        try {
            withTimeout(15.seconds) {
                awaitEditableLine(session, line, requireShellCompletion)
            }
        } catch (failure: TimeoutCancellationException) {
            val edit = session.captureCommandEdit()
            val admission =
                "capturable=${edit != null}, completionAvailable=${session.shellCompletionAvailable}, " +
                    "prefixReset=${edit?.prefixResetKeys?.isNotEmpty()}"
            edit?.cancel()
            throw AssertionError(
                "Expected '$line', observed ${session.activeShellCommandLine()}, session ${session.state.value}; $admission\n${screenText()}",
                failure,
            )
        }
    }

    private fun screenText(): String =
        buildString {
            session.readRenderFrame { frame ->
                appendLine("Cursor: ${frame.cursor.column}, ${frame.cursor.row}")
                val codeWords = IntArray(frame.columns)
                val flags = IntArray(frame.columns)
                for (row in 0 until frame.rows) {
                    frame.copyTextLine(row, codeWords, flags = flags)
                    val text = buildString { codeWords.forEach { append(if (it in 32..126) it.toChar() else ' ') } }.trimEnd()
                    if (text.isNotEmpty()) appendLine("$row: $text")
                }
            }
        }

    suspend fun awaitExecution(line: String) {
        try {
            withTimeout(15.seconds) {
                session.shellIntegrationState.revision.first {
                    val state = session.shellIntegrationState
                    val metadata = state.commandMetadata(state.latestCommandRecordId())
                    metadata?.commandText == line && metadata.finishedAtEpochMillis != null
                }
                val state = session.shellIntegrationState
                assertEquals(0, state.commandMetadata(state.latestCommandRecordId())?.exitCode, line)
            }
        } catch (failure: TimeoutCancellationException) {
            val state = session.shellIntegrationState
            throw AssertionError(
                "Expected execution '$line', latest=${state.commandMetadata(state.latestCommandRecordId())}; " +
                    "projection=${session.activeShellCommandLine()}, session=${session.state.value}\n${screenText()}",
                failure,
            )
        }
    }

    /**
     * Distinguishes a shell that never ran `exit` (lost or reordered input) from one
     * that ran it while the transport stayed open.
     */
    private suspend fun awaitClosedAfterExit() {
        try {
            withTimeout(15.seconds) { session.state.first { it is TerminalSessionState.Closed } }
        } catch (failure: TimeoutCancellationException) {
            val state = session.shellIntegrationState
            val ptyThreads =
                Thread
                    .getAllStackTraces()
                    .entries
                    .filter { (thread, _) -> thread.name.startsWith("terminal-pty-") || thread.name.startsWith("WinConPtyProcess") }
                    .joinToString("\n") { (thread, stack) ->
                        val name = if (thread.name.startsWith("WinConPtyProcess")) "WinConPtyProcess WaitFor" else thread.name
                        "$name (${thread.state})\n${stack.joinToString("\n") { "    at $it" }}"
                    }
            val descendants =
                ProcessHandle.current().descendants().use { processes ->
                    processes.toList().joinToString { process ->
                        val executable =
                            process
                                .info()
                                .command()
                                ?.orElse("")
                                ?.substringAfterLast('\\')
                                ?.substringAfterLast('/')
                        "$executable (${process.pid()}, parent ${process.parent().orElse(null)?.pid()})"
                    }
                }
            throw AssertionError(
                "Session did not close after 'exit'; latest=${state.commandMetadata(state.latestCommandRecordId())}; " +
                    "projection=${session.activeShellCommandLine()}, session=${session.state.value}\n" +
                    "Child processes: $descendants\n$ptyThreads\n${screenText()}",
                failure,
            )
        }
    }

    suspend fun setAutomaticSuggestionsEnabled(enabled: Boolean) {
        withContext(
            Dispatchers.IO,
        ) { settings.update(settings.config.copy(shellSuggestionsEnabled = enabled, inlineSuggestionsEnabled = enabled)) }
        focusTerminal()
        withContext(Dispatchers.Swing) { terminal.reloadSettings() }
    }

    private suspend fun focusTerminal() =
        withTimeout(15.seconds) {
            val acquired = CompletableDeferred<Unit>()
            val listener =
                object : FocusAdapter() {
                    override fun focusGained(event: FocusEvent) {
                        acquired.complete(Unit)
                    }
                }
            try {
                withContext(Dispatchers.Swing) {
                    if (terminal.isFocusOwner) {
                        acquired.complete(Unit)
                    } else {
                        terminal.addFocusListener(listener)
                        window?.toFront()
                        window?.requestFocus()
                        terminal.requestFocusInWindow()
                    }
                }
                acquired.await()
            } finally {
                withContext(NonCancellable + Dispatchers.Swing) { terminal.removeFocusListener(listener) }
            }
        }

    suspend fun type(text: String) {
        focusTerminal()
        withContext(Dispatchers.Swing) {
            for (character in text) {
                val code =
                    when (character) {
                        in 'a'..'z', in 'A'..'Z', in '0'..'9', ' ' -> KeyEvent.getExtendedKeyCodeForChar(character.code)
                        else -> KeyEvent.VK_UNDEFINED
                    }
                val modifiers = if (character in 'A'..'Z') KeyEvent.SHIFT_DOWN_MASK else 0
                val listeners = terminal.keyListeners
                if (code != KeyEvent.VK_UNDEFINED) {
                    val pressed = KeyEvent(terminal, KeyEvent.KEY_PRESSED, 0, modifiers, code, character)
                    listeners.forEach { it.keyPressed(pressed) }
                }
                val typed = KeyEvent(terminal, KeyEvent.KEY_TYPED, 0, modifiers, KeyEvent.VK_UNDEFINED, character)
                listeners.forEach { it.keyTyped(typed) }
                if (code != KeyEvent.VK_UNDEFINED) {
                    val released = KeyEvent(terminal, KeyEvent.KEY_RELEASED, 0, modifiers, code, character)
                    listeners.forEach { it.keyReleased(released) }
                }
            }
        }
    }

    suspend fun key(code: Int) {
        focusTerminal()
        withContext(Dispatchers.Swing) { press(code) }
    }

    private fun press(code: Int) {
        terminal.keyListeners.forEach { it.keyPressed(KeyEvent(terminal, KeyEvent.KEY_PRESSED, 0, 0, code, KeyEvent.CHAR_UNDEFINED)) }
        terminal.keyListeners.forEach { it.keyReleased(KeyEvent(terminal, KeyEvent.KEY_RELEASED, 0, 0, code, KeyEvent.CHAR_UNDEFINED)) }
    }

    suspend fun acceptInlineWithRight(expectedLine: String) {
        withTimeout(15.seconds) { terminal.inlineShellSuggestionPresentation.first { it != null } }
        key(KeyEvent.VK_RIGHT)
        withContext(Dispatchers.Swing) {
            assertTrue(!terminal.currentShellSuggestionState().visible, "Inline acceptance must retire popup rows before shell echo")
        }
        awaitLine(expectedLine)
    }

    suspend fun selectAndAccept(
        replacement: String,
        execute: Boolean = false,
    ) = withTimeout(15.seconds) {
        var attempted: SwingShellSuggestionViewSnapshot? = null
        while (true) {
            val accepted =
                withContext(Dispatchers.Swing) {
                    val snapshot = latestSnapshot
                    val index = snapshot.visibleSuggestions.indexOfFirst { it.replacementText == replacement }
                    if (popup?.isVisible != true || index < 0 || snapshot === attempted) return@withContext false
                    attempted = snapshot
                    assertNotNull(viewListener).onSuggestionClicked(snapshot, index)
                    // A retained or replaced publication rejects the click without touching the shell.
                    val feedback = feedbackEvents.tryReceive().getOrNull() ?: return@withContext false
                    assertEquals(
                        SwingShellSuggestionFeedbackKind.ACCEPTED,
                        feedback.kind,
                        "Suggestion acceptance failed: ${feedback.acceptanceResult}",
                    )
                    if (execute) press(KeyEvent.VK_ENTER)
                    true
                }
            if (accepted) return@withTimeout
            publications.receive()
        }
    }

    suspend fun capturePopup(output: Path) {
        val image =
            withContext(Dispatchers.Swing) {
                val surface = assertNotNull(popup)
                assertTrue(surface.width > 0 && surface.height > 0)
                val image = BufferedImage(surface.width, surface.height, BufferedImage.TYPE_INT_ARGB)
                val graphics = image.createGraphics()
                try {
                    surface.printAll(graphics)
                } finally {
                    graphics.dispose()
                }
                image
            }
        withContext(Dispatchers.IO) {
            Files.createDirectories(output.parent)
            ImageIO.write(image, "png", output.toFile())
        }
    }

    companion object {
        private const val COLUMNS = 100
        private const val ROWS = 24

        internal suspend fun submitExit(session: TerminalSession) {
            session.commandEditChanges.first {
                val edit = session.captureCommandEdit() ?: return@first false
                val line = edit.commandLine
                try {
                    // Cancelling suggestions can leave a native query without an editor receipt.
                    if (line.requiresShellConfirmation && !session.confirmCommandEdit(edit)) return@first false
                    session.submitInput(
                        edit,
                        listOf(
                            TerminalTextReplacementEvent(line.commandText.length - line.cursorOffset, line.cursorOffset, "exit"),
                            TerminalKeyEvent.key(TerminalKey.ENTER),
                        ),
                    ) == TerminalInputAdmission.ACCEPTED
                } finally {
                    edit.cancel()
                }
            }
        }

        internal suspend fun awaitEditableLine(
            session: TerminalSession,
            line: String,
            requireShellCompletion: Boolean = false,
        ) {
            session.commandEditChanges.first {
                val edit = session.captureCommandEdit() ?: return@first false
                val snapshot = edit.commandLine
                val ready =
                    !requireShellCompletion || (session.shellCompletionAvailable && edit.prefixResetKeys.isNotEmpty())
                edit.cancel()
                ready && snapshot.commandText == line && snapshot.cursorOffset == line.length && !snapshot.requiresShellConfirmation
            }
        }

        suspend fun withSession(
            profile: TerminalProfile,
            directory: Path,
            decorateProvider: (SwingShellSuggestionProvider) -> SwingShellSuggestionProvider = { it },
            shared: Boolean = false,
            scenario: suspend StandaloneSuggestionFixture.() -> Unit,
        ) {
            val registry = StandaloneCompletionRegistry.create(directory.resolve("learning.json"), persistenceEnabled = false)
            var workspace: TerminalWorkspace? = null
            var fixture: StandaloneSuggestionFixture? = null
            var failure: Throwable? = null
            try {
                val owner = TerminalWorkspace()
                workspace = owner
                val setup =
                    if (profile.kind == TerminalProfileKind.POWERSHELL) {
                        "Set-PSReadLineOption -HistorySaveStyle SaveNothing; [Microsoft.PowerShell.PSConsoleReadLine]::ClearHistory()"
                    } else {
                        null
                    }
                check(profile.startupCommand == null) { "Suggestion fixture owns shell setup" }
                val launch = if (setup != null) profile.copy(startupCommand = TerminalStartupCommand(setup)) else profile
                val tab =
                    owner.openTab(
                        launch,
                        TerminalWorkspaceOpenOptions.create {
                            it.columns = COLUMNS
                            it.rows = ROWS
                        },
                    )
                val provider =
                    registry.createProvider(
                        profileId = profile.id,
                        shellCapabilities = profile.kind.completionShellCapabilities(),
                        session = tab.session,
                        workingDirectoryUriProvider = { tab.currentWorkingDirectoryUri },
                    )
                val settings = KetraTermSettings(KetraTermConfigManager(directory.resolve("config.toml")))
                // Session-submitted setup bypasses UI Enter handling and must not open completion requests.
                withContext(Dispatchers.IO) {
                    settings.update(settings.config.copy(shellSuggestionsEnabled = false, inlineSuggestionsEnabled = false))
                }
                val created =
                    withContext(Dispatchers.Swing) {
                        StandaloneSuggestionFixture(tab, provider, settings).also { fixture = it }
                    }
                created.start(decorateProvider, shared)
                if (setup != null) {
                    created.awaitExecution(setup)
                    created.awaitLine("", requireShellCompletion = true)
                }
                created.setAutomaticSuggestionsEnabled(true)
                created.scenario()
                // Await the shell's exit before JUnit deletes its working directory.
                // Closing the workspace requests termination but does not await the OS process.
                withContext(Dispatchers.Swing) {
                    if (shared) {
                        created.terminal.setSharedShellSuggestionProvider(
                            null,
                        )
                    } else {
                        created.terminal.setShellSuggestionProvider(null)
                    }
                }
                withTimeout(15.seconds) { submitExit(tab.session) }
                created.awaitClosedAfterExit()
            } catch (caught: Throwable) {
                failure = caught
            } finally {
                withContext(NonCancellable) {
                    withContext(Dispatchers.Swing) {
                        failure = captureCleanupFailure(failure) { fixture?.terminal?.dispose() }
                        failure = captureCleanupFailure(failure) { fixture?.window?.dispose() }
                    }
                    failure = captureCleanupFailure(failure) { workspace?.close() }
                    failure = captureCleanupFailure(failure) { registry.closeWithoutFlush() }
                    fixture?.publications?.close()
                }
            }
            failure?.let { throw it }
        }
    }
}
