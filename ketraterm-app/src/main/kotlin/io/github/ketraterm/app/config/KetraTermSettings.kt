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
package io.github.ketraterm.app.config

import io.github.ketraterm.completion.persistence.TerminalCompletionLearningCoordinator
import io.github.ketraterm.host.HostControlPolicy
import io.github.ketraterm.host.HostPolicy
import io.github.ketraterm.host.TerminalClipboardPolicy
import io.github.ketraterm.host.TerminalTitlePolicy
import io.github.ketraterm.ui.swing.settings.SwingSettings
import io.github.ketraterm.ui.swing.settings.TerminalTheme
import java.awt.Font
import java.nio.file.Path
import java.util.*
import java.util.concurrent.CopyOnWriteArrayList
import javax.swing.SwingUtilities

/**
 * Standalone application settings model integrated with TOML configuration.
 *
 * It acts as the bridge between standalone persisted [KetraTermConfig] and
 * host-specific Swing settings. Each update saves one complete immutable snapshot
 * before publishing it to consumers on the Swing EDT.
 */
internal class KetraTermSettings(
    private val configManager: KetraTermConfigManager = KetraTermConfigManager.getDefault(),
    private val saveConfig: (KetraTermConfig) -> Unit = configManager::save,
) {
    @Volatile
    var config: KetraTermConfig = configManager.load()
        private set

    private val changeListeners = CopyOnWriteArrayList<() -> Unit>()
    private val updateLock = Any()
    private var paneSettings: Pair<KetraTermConfig, SwingSettings>? = null

    val theme: TerminalTheme
        get() = TerminalTheme.fromId(config.theme) ?: TerminalTheme.ONE_DARK

    /** Active configuration file used by this application instance. */
    val configPath: Path
        get() = configManager.configPath

    /** Fixed platform state path, or a colocated path for a nondefault configuration. */
    val commandCompletionStatsPath: Path =
        KetraTermStoragePaths().learningPathFor(configManager.configPath)

    /** Previous destination, considered only when the current learning file is absent. */
    val previousCommandCompletionStatsPath: Path
        get() = configManager.configPath.resolveSibling(TerminalCompletionLearningCoordinator.currentFileName())

    /** Reuses the immutable pane settings until the published preferences change. */
    @Synchronized
    fun current(): SwingSettings {
        val config = config
        paneSettings?.let { (preferences, settings) ->
            if (preferences === config) return settings
        }
        val resolvedFamily = SwingSettings.resolveFontFamily(config.fontFamily)
        return SwingSettings
            .create { draft ->
                draft.font = Font(resolvedFamily, Font.PLAIN, config.fontSize)
                draft.columns = config.columns
                draft.rows = config.rows
                draft.palette = (TerminalTheme.fromId(config.theme) ?: TerminalTheme.ONE_DARK).createPalette()
                draft.treatAmbiguousAsWide = config.treatAmbiguousAsWide
                draft.cursorBlinkMillis = config.cursorBlinkMillis
                draft.useSystemFallbackFonts = config.useSystemFallbackFonts
                draft.visualBellEnabled = config.visualBell
                draft.pasteControlPolicy = config.pasteControlPolicy
                draft.cursorShape = parseCursorShape(config.cursorShape)
                draft.promptDecoration = config.promptDecoration
                draft.stickyCommandHeadersEnabled = config.stickyCommandHeadersEnabled
                draft.lineHeight = config.lineHeight
                draft.smartSuggestionsEnabled = config.smartSuggestionsEnabled
                draft.shellSuggestionsEnabled = config.shellSuggestionsEnabled
                draft.inlineShellSuggestionsEnabled = config.inlineSuggestionsEnabled
                draft.shellSuggestionAutomaticMode = config.shellSuggestionAutomaticMode
                draft.acceptSelectedSuggestionWithEnter = config.acceptSelectedSuggestionWithEnter
                draft.scrollOnOutput = config.scrollOnOutput
            }.also { paneSettings = config to it }
    }

    /** Builds permissions for all output in a session, independent of its launch command. */
    fun createHostPolicy(): HostPolicy {
        val config = config

        return HostPolicy(
            titlePolicy =
                TerminalTitlePolicy(
                    permission = config.titlePermission,
                ),
            progressPolicy = HostControlPolicy.ALLOW,
            clipboardPolicy =
                TerminalClipboardPolicy(
                    writePermission = config.clipboardWrite,
                    readPermission = config.clipboardRead,
                    maxDecodedBytes = config.clipboardMaxDecodedBytes,
                    maxMimeWriteBytes = config.clipboardMaxMimeWriteBytes,
                ),
            windowManipulationPolicy =
                if (config.shellRequestResizeWindow || config.shellRequestWindowManipulation) {
                    HostControlPolicy.ALLOW
                } else {
                    HostControlPolicy.DENY
                },
        )
    }

    private fun parseCursorShape(shape: String): io.github.ketraterm.render.api.TerminalRenderCursorShape =
        when (shape.lowercase(Locale.ROOT)) {
            "beam" -> io.github.ketraterm.render.api.TerminalRenderCursorShape.BAR
            "underline" -> io.github.ketraterm.render.api.TerminalRenderCursorShape.UNDERLINE
            else -> io.github.ketraterm.render.api.TerminalRenderCursorShape.BLOCK
        }

    /** Registers a consumer notified on the EDT after a successfully persisted update. */
    fun addChangeListener(listener: () -> Unit) {
        changeListeners += listener
    }

    fun removeChangeListener(listener: () -> Unit) {
        changeListeners -= listener
    }

    /**
     * Saves and publishes one validated snapshot. Call off the EDT because saving blocks.
     * A failed save leaves the active snapshot unchanged. Equal updates do no work.
     */
    fun update(newConfig: KetraTermConfig) {
        check(!SwingUtilities.isEventDispatchThread()) { "Settings must be saved off the EDT" }
        synchronized(updateLock) {
            if (config == newConfig) return
            saveConfig(newConfig)
            SwingUtilities.invokeAndWait {
                config = newConfig
                var notificationFailure: Exception? = null
                for (listener in changeListeners) {
                    try {
                        listener()
                    } catch (failure: Exception) {
                        val previous = notificationFailure
                        if (previous == null) {
                            notificationFailure = failure
                        } else {
                            previous.addSuppressed(failure)
                        }
                    }
                }
                // Persistence already succeeded. Report consumer failures separately from saving.
                notificationFailure?.let { failure -> SwingUtilities.invokeLater { throw failure } }
            }
        }
    }
}
