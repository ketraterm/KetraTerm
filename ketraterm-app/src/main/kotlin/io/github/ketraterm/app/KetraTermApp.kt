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
package io.github.ketraterm.app

import io.github.ketraterm.app.config.KetraTermStoragePaths
import io.github.ketraterm.app.ui.captureCleanupFailure
import io.github.ketraterm.workspace.TerminalProfileRegistry
import java.nio.file.Path
import java.util.*
import javax.swing.SwingUtilities

/**
 * Starts the KetraTerm standalone terminal application.
 */
fun main(args: Array<String>) {
    if (System.getProperty("os.name").startsWith("Linux", ignoreCase = true)) {
        // JBR's Wayland toolkit needs the installed desktop file's basename before AWT starts.
        System.getProperties().putIfAbsent("awt.app.id", "ketraterm-KetraTerm")
    }
    KetraTermApp.start(args.toList())
}

/** Packaged standalone version, shared by the About dialog and companion CLI. */
internal val appVersion: String by lazy {
    KetraTermApp::class.java.getResourceAsStream("/io/github/ketraterm/app/version.properties")?.use { stream ->
        Properties().apply { load(stream) }.getProperty("version")
    } ?: appMessages.text("version.unknown")
}

private object KetraTermApp {
    fun start(args: List<String>) {
        val settings =
            io.github.ketraterm.app.config
                .KetraTermSettings()
        val profileRegistry =
            TerminalProfileRegistry(
                commandPromptDisplayName = appMessages.text("profile.commandPrompt"),
                defaultShellDisplayName = appMessages.text("profile.defaultShell"),
            )
        val availableProfiles = profileRegistry.availableProfiles()

        // The initial profile carries the CLI shell command when args are given,
        // or defaults to the first available profile. Either way, stamp the
        // configured startDirectory so the user's preference is always honoured
        // for the first tab (profile.workingDirectory is null for all built-in
        // profiles, so this only replaces the null default).
        val initialWorkingDirectory =
            settings.config.startDirectory
                .takeIf { it.isNotBlank() }
                ?.let { runCatching { Path.of(it) }.getOrNull() }
        val initialProfile =
            if (args.isNotEmpty()) {
                profileRegistry.initialProfile(args).let { profile ->
                    if (initialWorkingDirectory != null && profile.workingDirectory == null) {
                        profile.copy(workingDirectory = initialWorkingDirectory)
                    } else {
                        profile
                    }
                }
            } else {
                profileRegistry.configuredProfile(
                    shellPath = settings.config.shellPath,
                    workingDirectory = initialWorkingDirectory,
                )
            }
        // Configuration and discovery run on the launcher thread, before entering Swing.
        val programResume = ProgramResumeStore.open(KetraTermStoragePaths().programResumeDirectory)
        SwingUtilities.invokeLater {
            KetraTermLookAndFeel.install(settings.theme.createPalette())
            val window =
                io.github.ketraterm.app.ui
                    .WindowFactory(settings, profileRegistry, availableProfiles, programResume)
                    .createWindow()
            window.openInitialTab(initialProfile, offerResume = args.isEmpty())
            // Resolve fonts while the workspace worker creates the PTY. The pane reuses this snapshot.
            try {
                settings.current()
            } catch (failure: Throwable) {
                captureCleanupFailure(failure) { window.frame.dispose() }
                throw failure
            }
        }
    }
}
