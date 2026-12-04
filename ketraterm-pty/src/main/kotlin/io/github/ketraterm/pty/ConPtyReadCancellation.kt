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

import com.pty4j.windows.conpty.LastErrorExceptionEx
import com.sun.jna.Native
import com.sun.jna.platform.win32.Kernel32
import com.sun.jna.platform.win32.WinError
import com.sun.jna.platform.win32.WinNT
import com.sun.jna.win32.StdCallLibrary
import java.io.InputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Unblocks Pty4J's asynchronous handle close when it races a synchronous ConPTY read. */
internal class ConPtyReadCancellation(
    private val input: InputStream,
) {
    private val readLock = Any()
    private var reader: WinNT.HANDLE? = null
    private var reading = false
    private var cancellationRequested = false

    fun read(buffer: ByteArray): Int {
        synchronized(readLock) {
            if (reader == null) {
                val kernel = Kernel32.INSTANCE
                reader =
                    kernel.OpenThread(WinNT.THREAD_TERMINATE, false, kernel.GetCurrentThreadId())
                        ?: throw LastErrorExceptionEx("OpenThread ConPTY reader")
            }
            reading = true
            cancellationRequested = false
        }
        try {
            return input.read(buffer)
        } catch (failure: LastErrorExceptionEx) {
            // Pty4J 0.14.0 exposes the Win32 error number only in the exception message.
            if (failure.message?.startsWith(READ_ABORTED) != true || !synchronized(readLock) { cancellationRequested }) {
                throw failure
            }
            // Retry the read. Pty4J reports EOF once it owns closure, or returns any bytes still in the pipe.
            return 0
        } finally {
            synchronized(readLock) { reading = false }
        }
    }

    fun awaitOutputDrain(drained: CountDownLatch) {
        // After process exit, allow ordinary EOF and tail delivery first. A retry also covers a
        // cancellation that arrives before ReadFile starts or just as the read completes.
        while (!drained.await(DRAIN_CHECK_INTERVAL_MS, TimeUnit.MILLISECONDS)) {
            synchronized(readLock) {
                // Entry to byte callbacks is outside this region, so their I/O cannot be cancelled.
                if (reading && !cancellationRequested) {
                    cancellationRequested = CancelIo.api.CancelSynchronousIo(checkNotNull(reader))
                }
            }
        }
    }

    fun releaseReader() {
        synchronized(readLock) {
            reader?.let { Kernel32.INSTANCE.CloseHandle(it) }
            reader = null
        }
    }

    private interface CancelIo : StdCallLibrary {
        @Suppress("ktlint:standard:function-naming")
        fun CancelSynchronousIo(thread: WinNT.HANDLE): Boolean

        companion object {
            val api: CancelIo = Native.load("kernel32", CancelIo::class.java)
        }
    }

    private companion object {
        const val DRAIN_CHECK_INTERVAL_MS = 250L
        const val READ_ABORTED = "ReadFile stdin failed: GetLastError() returned ${WinError.ERROR_OPERATION_ABORTED}:"
    }
}
