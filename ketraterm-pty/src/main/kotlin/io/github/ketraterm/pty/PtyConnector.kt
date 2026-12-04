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

import io.github.ketraterm.transport.TerminalConnector
import io.github.ketraterm.transport.TerminalConnectorListener
import io.github.ketraterm.transport.checkBounds
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import com.pty4j.PtyProcess as Pty4jNativeProcess

/**
 * [TerminalConnector] backed by a local PTY process.
 *
 * This connector owns PTY reader and watcher threads. It only moves bytes and
 * lifecycle events between the PTY process and a connector listener; parser,
 * core, cursor, attribute, and input-encoder behavior are owned by
 * `terminal-session` and lower layers.
 * Normal closure follows both process exit and delivery of stdout through EOF.
 * Local close suppresses pending delivery; ConPTY shutdown output is drained and discarded.
 * A read or byte-listener failure reports the original error and releases the
 * process and both streams once.
 * Listener callbacks may close this connector reentrantly.
 *
 * @param process the underlying PTY process.
 * @param readBufferSize size of the read buffer in bytes.
 * @param readerThreadName name for the daemon PTY stdout reader thread.
 * @param watcherThreadName name for the daemon process exit watcher thread.
 * @param outputDrained lifecycle latch completed by the reader and awaited after process exit.
 * @property failure Original read or byte-listener exception, or `null` when no reader failure occurred.
 * @property exitCode Process exit code after the watcher observes process termination.
 * @property isAlive Returns true while the underlying PTY process reports it is alive.
 */
public class PtyConnector internal constructor(
    private val process: PtyProcess,
    private val readBufferSize: Int = DEFAULT_READ_BUFFER_SIZE,
    private val readerThreadName: String = DEFAULT_READER_THREAD_NAME,
    private val watcherThreadName: String = DEFAULT_WATCHER_THREAD_NAME,
    private val outputDrained: CountDownLatch = CountDownLatch(1),
) : TerminalConnector {
    private val started = AtomicBoolean(false)
    private val localCloseRequested = AtomicBoolean(false)
    private val closedNotified = AtomicBoolean(false)
    private val lifecycleLock = Any()
    private val writeLock = Any()

    @Volatile
    private var listener: TerminalConnectorListener? = null

    @Volatile
    private var readerThread: Thread? = null

    @Volatile
    private var watcherThread: Thread? = null

    /**
     * Original read or byte-listener exception, or `null` when no reader failure
     * occurred. Exceptions after local close are treated as teardown and ignored.
     */
    @Volatile
    public var failure: Throwable? = null
        private set

    /**
     * Process exit code after the watcher observes process termination.
     */
    @Volatile
    public var exitCode: Int? = null
        private set

    /**
     * Creates a connector for a raw PTY4J process.
     *
     * @param process raw native PTY process wrapper.
     * @param readBufferSize stdout reader buffer size.
     * @param readerThreadName thread name for reading process stdout.
     * @param watcherThreadName thread name for waiting on process exit.
     */
    public constructor(
        process: Pty4jNativeProcess,
        readBufferSize: Int = DEFAULT_READ_BUFFER_SIZE,
        readerThreadName: String = DEFAULT_READER_THREAD_NAME,
        watcherThreadName: String = DEFAULT_WATCHER_THREAD_NAME,
    ) : this(Pty4jProcess(process), readBufferSize, readerThreadName, watcherThreadName)

    init {
        require(readBufferSize > 0) { "readBufferSize must be positive, got $readBufferSize" }
        require(readerThreadName.isNotBlank()) { "readerThreadName must not be blank" }
        require(watcherThreadName.isNotBlank()) { "watcherThreadName must not be blank" }
    }

    /**
     * Returns true while the underlying PTY process reports it is alive.
     */
    public val isAlive: Boolean
        get() = process.isAlive()

    internal fun rootProcess(): ProcessHandle? = process.rootProcess()

    /**
     * Reads the Unix foreground process-group leader or uses the newest live descendant on Windows.
     * The Windows result is a heuristic and may identify a background child. Returns only a basename,
     * or null on closure/unavailable metadata; applications inside SSH or WSL are not inspected.
     */
    override fun foregroundProcessName(): String? {
        if (isClosed() || !process.isAlive()) return null
        val name = process.foregroundProcessName()
        return name.takeUnless { isClosed() || !process.isAlive() }
    }

    override fun start(listener: TerminalConnectorListener) {
        synchronized(lifecycleLock) {
            check(!localCloseRequested.get()) { "connector is closed" }
            check(started.compareAndSet(false, true)) { "connector already started" }
            this.listener = listener

            val watcher =
                Thread(this::watchProcessExit, watcherThreadName).apply {
                    isDaemon = true
                }
            watcherThread = watcher

            val reader =
                Thread(this::pumpOutput, readerThreadName).apply {
                    isDaemon = true
                }
            readerThread = reader
            reader.start()
            watcher.start()
        }
    }

    override fun write(
        bytes: ByteArray,
        offset: Int,
        length: Int,
    ) {
        bytes.checkBounds(offset, length)

        if (isClosed()) return

        synchronized(writeLock) {
            if (isClosed()) return
            process.output.write(bytes, offset, length)
            process.output.flush()
        }
    }

    override fun resize(
        columns: Int,
        rows: Int,
    ) {
        require(columns > 0) { "columns must be positive, got $columns" }
        require(rows > 0) { "rows must be positive, got $rows" }

        if (!isClosed()) {
            process.resize(columns, rows)
        }
    }

    override fun close() {
        synchronized(lifecycleLock) {
            if (!localCloseRequested.compareAndSet(false, true)) return
        }

        try {
            process.destroy()
        } finally {
            if (!process.requiresOutputDrainOnClose || !started.get()) {
                try {
                    process.input.close()
                } catch (_: IOException) {
                    // Destruction can already have closed the native stream.
                } finally {
                    synchronized(writeLock) {
                        try {
                            process.output.close()
                        } catch (_: IOException) {
                            // Local close should remain best-effort and idempotent.
                        }
                    }
                }
            }
        }
    }

    /**
     * Waits for the child process to exit and returns its exit code.
     * This does not wait for output delivery; [TerminalConnectorListener.onClosed]
     * is the completion boundary for drained output.
     *
     * @return exit code of the process.
     * @throws InterruptedException if thread waiting is interrupted.
     */
    @Suppress("unused") // Public API for embedders waiting for process exit.
    @Throws(InterruptedException::class)
    public fun waitFor(): Int = process.waitFor()

    internal fun joinReader(timeoutMillis: Long): Boolean = joinThread(readerThread, timeoutMillis)

    internal fun joinWatcher(timeoutMillis: Long): Boolean = joinThread(watcherThread, timeoutMillis)

    private fun pumpOutput() {
        val buffer = ByteArray(readBufferSize)
        var primaryFailure: Throwable? = null

        try {
            while (!localCloseRequested.get()) {
                val read = process.readOutput(buffer)
                if (read < 0) break
                if (read == 0) continue

                if (!localCloseRequested.get()) listenerOrThrow().onBytes(buffer, 0, read)
            }
        } catch (error: Throwable) {
            val report =
                synchronized(lifecycleLock) {
                    !localCloseRequested.get() && closedNotified.compareAndSet(false, true)
                }
            if (report || error is Error) primaryFailure = error
            if (report) {
                failure = error
                var cleanupFailed = false

                fun cleanup(action: () -> Unit) {
                    try {
                        action()
                    } catch (secondary: Throwable) {
                        cleanupFailed = true
                        if (secondary !== error) error.addSuppressed(secondary)
                    }
                }

                cleanup { listenerOrThrow().onError(error) }
                cleanup { close() }
                cleanup { listenerOrThrow().onClosed(null) }
                if (cleanupFailed) throw error
            }
            if (error is Error) throw error
        } finally {
            try {
                if (localCloseRequested.get() && process.requiresOutputDrainOnClose) {
                    // ConPTY owns pipe closure. Keep its shutdown output moving without
                    // delivering it to the closed session or racing a native handle close.
                    try {
                        while (process.readOutput(buffer) >= 0) {
                            // Discard output until the backend closes the pipe.
                        }
                    } catch (_: IOException) {
                        // The backend may close the stream before this final read.
                    } catch (drainFailure: Throwable) {
                        val primary = primaryFailure ?: throw drainFailure
                        if (drainFailure !== primary) primary.addSuppressed(drainFailure)
                        throw primary
                    }
                }
            } finally {
                try {
                    process.releaseOutputReader()
                } finally {
                    outputDrained.countDown()
                }
            }
        }
    }

    private fun watchProcessExit() {
        try {
            val code = process.waitFor()
            process.awaitOutputDrain(outputDrained)
            if (!localCloseRequested.get()) {
                try {
                    notifyClosed(code)
                } finally {
                    close()
                }
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    private fun notifyClosed(code: Int?) {
        synchronized(lifecycleLock) {
            if (localCloseRequested.get() || !closedNotified.compareAndSet(false, true)) return
            exitCode = code
        }
        listenerOrThrow().onClosed(code)
    }

    private fun joinThread(
        thread: Thread?,
        timeoutMillis: Long,
    ): Boolean =
        thread == null ||
            Thread.currentThread() === thread ||
            try {
                thread.join(timeoutMillis)
                !thread.isAlive
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                false
            }

    private fun isClosed(): Boolean = localCloseRequested.get() || closedNotified.get()

    private fun listenerOrThrow(): TerminalConnectorListener = checkNotNull(listener) { "connector has not been started" }

    private companion object {
        const val DEFAULT_READ_BUFFER_SIZE: Int = 8192
        const val DEFAULT_READER_THREAD_NAME: String = "terminal-pty-reader"
        const val DEFAULT_WATCHER_THREAD_NAME: String = "terminal-pty-watcher"
    }
}
