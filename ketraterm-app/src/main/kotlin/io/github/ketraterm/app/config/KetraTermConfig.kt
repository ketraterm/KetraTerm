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

import io.github.ketraterm.host.TerminalClipboardPermission
import io.github.ketraterm.host.TerminalClipboardPolicy
import io.github.ketraterm.host.TerminalTitlePermission
import io.github.ketraterm.input.policy.PasteControlPolicy
import io.github.ketraterm.ui.swing.host.SwingTerminalSettingsBounds
import io.github.ketraterm.ui.swing.settings.SwingPromptDecoration
import io.github.ketraterm.ui.swing.settings.SwingSettings
import io.github.ketraterm.ui.swing.suggestion.SwingShellSuggestionAutomaticMode
import io.github.ketraterm.workspace.TerminalCommandFinishedAlerts
import io.github.ketraterm.workspace.TerminalProfileRegistry
import java.util.*

internal fun defaultShellPath(
    osName: String = System.getProperty("os.name"),
    environment: Map<String, String> = System.getenv(),
    profileRegistry: TerminalProfileRegistry = TerminalProfileRegistry(osName = osName, environment = environment),
): String {
    val os = osName.lowercase(Locale.ROOT)
    return if (os.contains("windows")) {
        profileRegistry
            .availableProfiles()
            .firstOrNull { it.id == "powershell" }
            ?.command
            ?.first() ?: "powershell.exe"
    } else {
        environment["SHELL"].takeIf { !it.isNullOrBlank() } ?: "/bin/bash"
    }
}

private fun defaultFontFamily(): String {
    val os = System.getProperty("os.name").lowercase(Locale.ROOT)
    return when {
        os.contains("windows") -> "Cascadia Mono"
        os.contains("mac") -> "Menlo"
        else -> SwingSettings.defaultTerminalFont().family
    }
}

/**
 * Standalone product preferences persisted in TOML.
 *
 * This data class is immutable. For updates, a new instance is created via [copy].
 * The settings are serialized to/from a TOML configuration file on disk.
 *
 * All numeric bounds are published in the companion object so that the UI
 * layer, the TOML config manager, and the data class validation all share one source
 * of truth instead of repeating magic numbers.
 *
 * @property theme built-in color theme id, such as `one-dark` or `nord`.
 * @property treatAmbiguousAsWide whether East Asian Ambiguous characters occupy
 * two cells in core width policy.
 * @property fontFamily primary terminal font family name.
 * @property fontSize primary terminal font size in points.
 * @property columns preferred initial terminal columns.
 * @property rows preferred initial terminal rows.
 * @property cursorBlinkMillis cursor blink period in milliseconds. Zero disables blinking.
 * @property useSystemFallbackFonts whether Swing rendering may scan installed
 * system fonts after configured fallback fonts fail.
 * @property promptDecoration prompt presentation style on the primary screen.
 * @property stickyCommandHeadersEnabled whether scrolled command output displays the original styled prompt/input row.
 * @property cursorShape default cursor shape id: `block`, `underline`, or `beam`.
 * @property shellPath command or executable path used when opening a local shell.
 * @property startDirectory initial working directory for newly opened shells.
 * @property startupCommand optional single command line submitted once a new shell is ready; blank disables it.
 * @property showForegroundProcessName whether detected processes provide automatic tab-title fallbacks.
 * @property audibleBell whether host UI should play a system bell for BEL events.
 * @property visualBell whether host UI should show a visual indicator for BEL events.
 * @property pasteOnMiddleClick whether middle mouse click should paste clipboard text.
 * @property pasteControlPolicy transformation applied to pasted text before
 * terminal-host emission.
 * @property scrollbackLines maximum retained scrollback lines.
 * @property lineHeight font metric line-height multiplier.
 * @property shellRequestResizeWindow whether shell requests may resize the application window.
 * @property desktopNotificationsEnabled whether desktop notifications are enabled.
 * @property commandFinishedAlertsEnabled whether completed long-running commands may notify while their pane is unfocused.
 * @property commandFinishedAlertThresholdSeconds minimum observed command duration in whole seconds, inclusive.
 * @property smartSuggestionsEnabled whether completion, learning, and completion persistence are available.
 * @property shellSuggestionAutomaticMode automatic popup scope; explicit requests remain unrestricted.
 * @property popupSuggestionsEnabled whether the popup surface is available, including explicit requests.
 * @property suggestionKeyBindings standalone acceptance and explicit-popup shortcuts.
 * @property inlineSuggestionsEnabled whether the top ranked completion appears as an inline suffix.
 * @property shellSuggestionsEnabled whether host-provided shell suggestions may
 * appear automatically. Explicit requests require only [smartSuggestionsEnabled].
 * @property acceptSelectedSuggestionWithEnter whether Enter accepts an
 * already-selected shell suggestion while leaving unselected Enter presses to
 * the shell.
 * @property persistentSuggestionLearningEnabled whether supporting product hosts
 * persist compact command-completion learning metadata across application restarts.
 * @property clipboardWrite OSC 52 write permission for all output in a session, including nested SSH.
 * @property clipboardRead OSC 52 read/query permission.
 * @property clipboardMaxDecodedBytes maximum decoded size for clipboard reads and text writes.
 * @property clipboardMaxMimeWriteBytes maximum decoded size for Kitty MIME clipboard writes.
 * @property titlePermission window/tab renaming permission for all output in a session.
 */
internal data class KetraTermConfig(
    val theme: String = DEFAULT_THEME,
    val treatAmbiguousAsWide: Boolean = DEFAULT_TREAT_AMBIGUOUS_AS_WIDE,
    val fontFamily: String = DEFAULT_FONT_FAMILY,
    val fontSize: Int = DEFAULT_FONT_SIZE,
    val columns: Int = DEFAULT_COLUMNS,
    val rows: Int = DEFAULT_ROWS,
    val cursorBlinkMillis: Int = DEFAULT_CURSOR_BLINK_MILLIS,
    val useSystemFallbackFonts: Boolean = DEFAULT_USE_SYSTEM_FALLBACK_FONTS,
    val cursorShape: String = DEFAULT_CURSOR_SHAPE,
    val promptDecoration: SwingPromptDecoration = DEFAULT_PROMPT_DECORATION,
    val stickyCommandHeadersEnabled: Boolean = true,
    val shellPath: String = DEFAULT_SHELL_PATH,
    val startDirectory: String = DEFAULT_START_DIRECTORY,
    val audibleBell: Boolean = DEFAULT_AUDIBLE_BELL,
    val visualBell: Boolean = DEFAULT_VISUAL_BELL,
    val pasteOnMiddleClick: Boolean = DEFAULT_PASTE_ON_MIDDLE_CLICK,
    val pasteControlPolicy: PasteControlPolicy = DEFAULT_PASTE_CONTROL_POLICY,
    val scrollbackLines: Int = DEFAULT_SCROLLBACK_LINES,
    val lineHeight: Float = DEFAULT_LINE_HEIGHT,
    val shellRequestResizeWindow: Boolean = DEFAULT_SHELL_REQUEST_RESIZE_WINDOW,
    val shellRequestWindowManipulation: Boolean = DEFAULT_SHELL_REQUEST_WINDOW_MANIPULATION,
    val desktopNotificationsEnabled: Boolean = DEFAULT_DESKTOP_NOTIFICATIONS_ENABLED,
    val commandFinishedAlertsEnabled: Boolean = DEFAULT_COMMAND_FINISHED_ALERTS_ENABLED,
    val commandFinishedAlertThresholdSeconds: Int = DEFAULT_COMMAND_FINISHED_ALERT_THRESHOLD_SECONDS,
    val smartSuggestionsEnabled: Boolean = DEFAULT_SMART_SUGGESTIONS_ENABLED,
    val shellSuggestionsEnabled: Boolean = DEFAULT_SHELL_SUGGESTIONS_ENABLED,
    val popupSuggestionsEnabled: Boolean = true,
    val suggestionKeyBindings: SuggestionKeyBindings = SuggestionKeyBindings(),
    val inlineSuggestionsEnabled: Boolean = DEFAULT_INLINE_SUGGESTIONS_ENABLED,
    val shellSuggestionAutomaticMode: SwingShellSuggestionAutomaticMode = SwingShellSuggestionAutomaticMode.ALWAYS,
    val acceptSelectedSuggestionWithEnter: Boolean = DEFAULT_ACCEPT_SELECTED_SUGGESTION_WITH_ENTER,
    val persistentSuggestionLearningEnabled: Boolean = DEFAULT_PERSISTENT_SUGGESTION_LEARNING_ENABLED,
    val clipboardWrite: TerminalClipboardPermission = DEFAULT_CLIPBOARD_WRITE,
    val clipboardRead: TerminalClipboardPermission = DEFAULT_CLIPBOARD_READ,
    val clipboardMaxDecodedBytes: Int = DEFAULT_CLIPBOARD_MAX_DECODED_BYTES,
    val clipboardMaxMimeWriteBytes: Int = MAX_CLIPBOARD_MIME_WRITE_BYTES,
    val titlePermission: TerminalTitlePermission = DEFAULT_TITLE_PERMISSION,
    val scrollOnOutput: Boolean = DEFAULT_SCROLL_ON_OUTPUT,
    val startupCommand: String = "",
    val showForegroundProcessName: Boolean = DEFAULT_SHOW_FOREGROUND_PROCESS_NAME,
) {
    init {
        require(columns in COLUMNS_MIN..COLUMNS_MAX) {
            "columns must be in ${COLUMNS_MIN}..${COLUMNS_MAX}, was $columns"
        }
        require(rows in ROWS_MIN..ROWS_MAX) {
            "rows must be in ${ROWS_MIN}..${ROWS_MAX}, was $rows"
        }
        require(fontSize in FONT_SIZE_MIN..FONT_SIZE_MAX) {
            "fontSize must be in ${FONT_SIZE_MIN}..${FONT_SIZE_MAX}, was $fontSize"
        }
        require(cursorBlinkMillis in CURSOR_BLINK_MIN..CURSOR_BLINK_MAX) {
            "cursorBlinkMillis must be in ${CURSOR_BLINK_MIN}..${CURSOR_BLINK_MAX}, was $cursorBlinkMillis"
        }
        require(theme.isNotBlank()) { "theme must not be blank" }
        require(fontFamily.isNotBlank()) { "fontFamily must not be blank" }
        require(cursorShape.isNotBlank()) { "cursorShape must not be blank" }
        require(shellPath.isNotBlank()) { "shellPath must not be blank" }
        require(scrollbackLines in SCROLLBACK_MIN..SCROLLBACK_MAX) {
            "scrollbackLines must be in ${SCROLLBACK_MIN}..${SCROLLBACK_MAX}, was $scrollbackLines"
        }
        require(lineHeight in LINE_HEIGHT_MIN..LINE_HEIGHT_MAX) {
            "lineHeight must be in ${LINE_HEIGHT_MIN}..${LINE_HEIGHT_MAX}, was $lineHeight"
        }
        require(commandFinishedAlertThresholdSeconds in COMMAND_FINISHED_ALERT_THRESHOLD_MIN..COMMAND_FINISHED_ALERT_THRESHOLD_MAX) {
            "commandFinishedAlertThresholdSeconds must be in " +
                "$COMMAND_FINISHED_ALERT_THRESHOLD_MIN..$COMMAND_FINISHED_ALERT_THRESHOLD_MAX, was $commandFinishedAlertThresholdSeconds"
        }
        require(clipboardMaxDecodedBytes >= 0) {
            "clipboardMaxDecodedBytes must be non-negative, was $clipboardMaxDecodedBytes"
        }
        require(clipboardMaxMimeWriteBytes in 0..MAX_CLIPBOARD_MIME_WRITE_BYTES) {
            "clipboardMaxMimeWriteBytes must be inside 0..$MAX_CLIPBOARD_MIME_WRITE_BYTES, was $clipboardMaxMimeWriteBytes"
        }
    }

    /**
     * Published bounds and defaults for all terminal configuration fields.
     *
     * These constants are the single source of truth shared by:
     * - [KetraTermConfig] constructor validation.
     * - [KetraTermConfigManager] TOML clamping before constructing a config.
     * - The standalone settings dialog spinner min/max values.
     *
     * If you need to change a limit or default, change it here and it will be reflected
     * everywhere automatically.
     */
    companion object {
        const val DEFAULT_SHOW_FOREGROUND_PROCESS_NAME: Boolean = true

        // Defaults
        const val DEFAULT_THEME: String = "one-dark"
        const val DEFAULT_TREAT_AMBIGUOUS_AS_WIDE: Boolean = false
        const val DEFAULT_FONT_SIZE: Int = 16
        const val DEFAULT_COLUMNS: Int = 100
        const val DEFAULT_ROWS: Int = 28
        const val DEFAULT_CURSOR_BLINK_MILLIS: Int = 600
        const val DEFAULT_USE_SYSTEM_FALLBACK_FONTS: Boolean = true
        const val DEFAULT_CURSOR_SHAPE: String = "block"
        val DEFAULT_PROMPT_DECORATION: SwingPromptDecoration = SwingPromptDecoration.GUTTER
        const val DEFAULT_AUDIBLE_BELL: Boolean = true
        const val DEFAULT_VISUAL_BELL: Boolean = true
        const val DEFAULT_PASTE_ON_MIDDLE_CLICK: Boolean = true
        val DEFAULT_PASTE_CONTROL_POLICY: PasteControlPolicy = PasteControlPolicy.PRESERVE
        const val DEFAULT_SCROLLBACK_LINES: Int = 10_000
        const val DEFAULT_LINE_HEIGHT: Float = 1.0f
        const val DEFAULT_SHELL_REQUEST_RESIZE_WINDOW: Boolean = false
        const val DEFAULT_SHELL_REQUEST_WINDOW_MANIPULATION: Boolean = false
        const val DEFAULT_DESKTOP_NOTIFICATIONS_ENABLED: Boolean = true
        const val DEFAULT_COMMAND_FINISHED_ALERTS_ENABLED: Boolean = false
        const val DEFAULT_COMMAND_FINISHED_ALERT_THRESHOLD_SECONDS: Int = TerminalCommandFinishedAlerts.DEFAULT_MINIMUM_DURATION_SECONDS
        const val COMMAND_FINISHED_ALERT_THRESHOLD_MIN: Int = TerminalCommandFinishedAlerts.MINIMUM_DURATION_SECONDS
        const val COMMAND_FINISHED_ALERT_THRESHOLD_MAX: Int = TerminalCommandFinishedAlerts.MAXIMUM_DURATION_SECONDS
        const val DEFAULT_SMART_SUGGESTIONS_ENABLED: Boolean = true
        const val DEFAULT_INLINE_SUGGESTIONS_ENABLED: Boolean = false
        const val DEFAULT_SHELL_SUGGESTIONS_ENABLED: Boolean = true
        const val DEFAULT_ACCEPT_SELECTED_SUGGESTION_WITH_ENTER: Boolean = true
        const val DEFAULT_PERSISTENT_SUGGESTION_LEARNING_ENABLED: Boolean = false
        const val DEFAULT_SCROLL_ON_OUTPUT: Boolean = false

        val DEFAULT_CLIPBOARD_WRITE: TerminalClipboardPermission = TerminalClipboardPermission.ALLOW

        /** Product default for new settings and explicit resets; persisted omissions remain denied. */
        val DEFAULT_CLIPBOARD_READ: TerminalClipboardPermission = TerminalClipboardPermission.PROMPT
        const val DEFAULT_CLIPBOARD_MAX_DECODED_BYTES: Int = TerminalClipboardPolicy.DEFAULT_MAX_DECODED_BYTES
        const val MAX_CLIPBOARD_MIME_WRITE_BYTES: Int = TerminalClipboardPolicy.MAX_MIME_WRITE_BYTES
        val DEFAULT_TITLE_PERMISSION: TerminalTitlePermission = TerminalTitlePermission.ALLOW

        val DEFAULT_FONT_FAMILY: String get() = defaultFontFamily()
        val DEFAULT_SHELL_PATH: String by lazy { defaultShellPath() }
        val DEFAULT_START_DIRECTORY: String get() = System.getProperty("user.home") ?: ""

        // Limits
        const val COLUMNS_MIN: Int = SwingTerminalSettingsBounds.COLUMNS_MIN
        const val COLUMNS_MAX: Int = SwingTerminalSettingsBounds.COLUMNS_MAX

        const val ROWS_MIN: Int = SwingTerminalSettingsBounds.ROWS_MIN
        const val ROWS_MAX: Int = SwingTerminalSettingsBounds.ROWS_MAX

        const val FONT_SIZE_MIN: Int = SwingTerminalSettingsBounds.FONT_SIZE_MIN
        const val FONT_SIZE_MAX: Int = SwingTerminalSettingsBounds.FONT_SIZE_MAX

        /** Zero disables blinking. */
        const val CURSOR_BLINK_MIN: Int = SwingTerminalSettingsBounds.CURSOR_BLINK_MIN
        const val CURSOR_BLINK_MAX: Int = SwingTerminalSettingsBounds.CURSOR_BLINK_MAX

        const val SCROLLBACK_MIN: Int = SwingTerminalSettingsBounds.SCROLLBACK_MIN
        const val SCROLLBACK_MAX: Int = SwingTerminalSettingsBounds.SCROLLBACK_MAX

        const val LINE_HEIGHT_MIN: Float = SwingTerminalSettingsBounds.LINE_HEIGHT_MIN
        const val LINE_HEIGHT_MAX: Float = SwingTerminalSettingsBounds.LINE_HEIGHT_MAX
    }
}
