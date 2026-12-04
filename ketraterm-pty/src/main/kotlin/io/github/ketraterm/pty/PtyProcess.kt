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

import com.pty4j.Command
import com.pty4j.PtyProcessBuilder
import com.pty4j.WinSize
import com.pty4j.windows.conpty.WinConPtyProcess
import com.sun.jna.Platform
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.CountDownLatch
import com.pty4j.PtyProcess as Pty4jNativeProcess

internal interface PtyProcess {
    val input: InputStream
    val output: OutputStream

    /** Destruction owns stream cleanup; the reader must discard stdout until the backend closes it. */
    val requiresOutputDrainOnClose: Boolean get() = false

    fun readOutput(buffer: ByteArray): Int = input.read(buffer)

    fun releaseOutputReader() = Unit

    fun awaitOutputDrain(drained: CountDownLatch) = drained.await()

    fun foregroundProcessName(): String? = null

    fun rootProcess(): ProcessHandle? = null

    fun isAlive(): Boolean

    fun waitFor(): Int

    fun destroy()

    fun resize(
        columns: Int,
        rows: Int,
    )
}

internal interface PtyProcessFactory {
    fun start(options: PtyOptions): PtyProcess
}

internal object Pty4jProcessFactory : PtyProcessFactory {
    override fun start(options: PtyOptions): PtyProcess {
        val command =
            if (Platform.isWindows() && options.literalWindowsArguments) {
                Command.RawCommandString(windowsCommandLine(options.command))
            } else if (Platform.isWindows() && options.command.any(String::isEmpty)) {
                // pty4j 0.14.0 leaves empty argv elements unquoted, so Windows discards them.
                Command.RawCommandString(
                    options.command.joinToString(" ") { argument ->
                        if (argument.isEmpty()) "\"\"" else Command.CommandList(listOf(argument)).toCommandLine()
                    },
                )
            } else {
                Command.CommandList(options.command)
            }
        val builder =
            PtyProcessBuilder()
                .setCommand(command)
                .setEnvironment(options.environment)
                .setInitialColumns(options.columns)
                .setInitialRows(options.rows)
                .setUseWinConPty(true)

        options.workingDirectory?.let { directory ->
            builder.setDirectory(directory.toString())
        }

        return Pty4jProcess(builder.start())
    }

    /** Encodes an argv for the Windows C runtime's backslash and quote rules. */
    private fun windowsCommandLine(arguments: List<String>): String =
        buildString {
            for ((index, argument) in arguments.withIndex()) {
                if (index != 0) append(' ')
                append('"')
                var backslashes = 0
                for (char in argument) {
                    if (char == '\\') {
                        backslashes++
                    } else {
                        val count = if (char == '"') backslashes * 2 + 1 else backslashes
                        repeat(count) { append('\\') }
                        append(char)
                        backslashes = 0
                    }
                }
                repeat(backslashes * 2) { append('\\') }
                append('"')
            }
        }
}

internal class Pty4jProcess(
    private val process: Pty4jNativeProcess,
) : PtyProcess {
    private val foregroundProcessDetector by lazy { PtyForegroundProcessDetector(process) }
    private val readCancellation = (process as? WinConPtyProcess)?.let { ConPtyReadCancellation(it.inputStream) }

    override fun foregroundProcessName(): String? = foregroundProcessDetector.readName()

    override fun rootProcess(): ProcessHandle? = ProcessHandle.of(process.pid()).orElse(null)

    override val input: InputStream
        get() = process.inputStream

    override val output: OutputStream
        get() = process.outputStream

    // Pty4J closes ConPTY's output pipe after closing the pseudoconsole. Closing it
    // concurrently with ReadFile can block, while stopping reads can stall console shutdown.
    override val requiresOutputDrainOnClose: Boolean get() = readCancellation != null

    override fun readOutput(buffer: ByteArray): Int = readCancellation?.read(buffer) ?: input.read(buffer)

    override fun releaseOutputReader() {
        readCancellation?.releaseReader()
    }

    override fun awaitOutputDrain(drained: CountDownLatch) {
        if (readCancellation != null) {
            readCancellation.awaitOutputDrain(drained)
        } else {
            drained.await()
        }
    }

    override fun isAlive(): Boolean = process.isAlive

    override fun waitFor(): Int = process.waitFor()

    override fun destroy() {
        process.destroy()
        if (requiresOutputDrainOnClose) {
            // TerminateProcess is asynchronous. Await the process (not its output
            // callbacks) so close releases its working directory before returning.
            try {
                process.waitFor()
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
    }

    override fun resize(
        columns: Int,
        rows: Int,
    ) {
        process.winSize = WinSize(columns, rows)
    }
}
