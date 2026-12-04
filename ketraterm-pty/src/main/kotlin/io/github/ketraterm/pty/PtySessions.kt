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
package io.github.ketraterm.pty

import io.github.ketraterm.core.TerminalBuffers
import io.github.ketraterm.parser.api.TerminalProgramResumeCapture
import io.github.ketraterm.protocol.TerminalProgramResumeReport
import io.github.ketraterm.session.TerminalSession
import java.io.IOException

/**
 * Factory for local PTY-backed terminal sessions.
 */
internal object PtySessions {
    /**
     * Starts a PTY process and connects it to parser, core, host, and
     * input encoding components.
     *
     * PTY stdout is consumed on a daemon reader thread and fed to the parser.
     * Parser/core response bytes and UI input events are serialized onto PTY
     * stdin by the returned [TerminalSession].
     *
     * @param options PTY process and terminal dimensions.
     * @return running terminal session.
     * @throws IOException when PTY4J cannot start the process.
     */
    @Throws(IOException::class)
    fun start(options: PtyOptions = PtyOptions()): TerminalSession = start(options, Pty4jProcessFactory)

    internal fun start(
        options: PtyOptions,
        processFactory: PtyProcessFactory,
    ): TerminalSession {
        val session = create(options, processFactory)
        try {
            session.start(options.columns, options.rows)
            return session
        } catch (failure: Throwable) {
            try {
                session.close()
            } catch (cleanup: Throwable) {
                failure.addSuppressed(cleanup)
            }
            throw failure
        }
    }

    internal fun create(
        options: PtyOptions,
        processFactory: PtyProcessFactory = Pty4jProcessFactory,
    ): TerminalSession {
        require(options.columns >= TerminalBuffers.MIN_WIDTH) {
            "terminal columns must be at least ${TerminalBuffers.MIN_WIDTH}, got ${options.columns}"
        }
        var root: ProcessHandle? = null
        val resume =
            options.programResumeReports?.let { receive ->
                TerminalProgramResumeCapture { report ->
                    if (report.arguments == null || root?.let { belongsToPty(report.ownerPid, it) } != false) {
                        receive(report)
                    } else {
                        receive(TerminalProgramResumeReport(report.ownerPid, report.timeSeconds, null))
                    }
                }
            }
        val environment = TerminalProgramResumeCapture.launchEnvironment(options.environment, resume)
        val launchOptions = if (environment === options.environment) options else options.copy { it.environment = environment }
        val connector = PtyConnectors.create(launchOptions, processFactory)
        try {
            if (resume != null) root = connector.rootProcess()
            val terminal =
                TerminalBuffers.create(
                    width = options.columns,
                    height = options.rows,
                    maxHistory = options.maxHistory,
                )
            terminal.setTreatAmbiguousAsWide(options.treatAmbiguousAsWide)
            val hostEventBridge = SessionHostEventBridge(options.eventListener, resume)
            val session =
                TerminalSession.create(
                    terminal = terminal,
                    connector = connector,
                    hostEvents = hostEventBridge,
                    clipboardReader = hostEventBridge,
                    hostPolicy = options.hostPolicy,
                    inputPolicy = options.inputPolicy,
                    startupCommand = options.startupCommand,
                    modeReportCapabilities = options.modeReportCapabilities,
                    shellIntegration = options.shellIntegration,
                )
            hostEventBridge.attach(session)
            return session
        } catch (failure: Throwable) {
            try {
                connector.close()
            } catch (cleanup: Throwable) {
                failure.addSuppressed(cleanup)
            }
            throw failure
        }
    }

    private fun belongsToPty(
        pid: Long,
        root: ProcessHandle,
    ): Boolean {
        var owner = ProcessHandle.of(pid).orElse(null)
        val ownerUser = owner?.info()?.user()?.orElse(null)
        val rootUser = root.info().user().orElse(null)
        if (ownerUser != null && rootUser != null && ownerUser != rootUser) return false
        while (owner != null && owner.isAlive) {
            if (owner == root) return true
            owner = owner.parent().orElse(null)
        }
        return false
    }
}
