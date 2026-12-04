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
import com.sun.jna.Platform
import com.sun.jna.platform.win32.Kernel32
import com.sun.jna.platform.win32.WinError
import com.sun.jna.platform.win32.WinNT
import com.sun.jna.ptr.IntByReference
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.io.InputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@Tag("native")
class ConPtyReadCancellationNativeTest {
    @Test
    fun `shutdown cancels a real pending ReadFile and preserves output through EOF`() {
        assumeTrue(Platform.isWindows())
        val kernel = Kernel32.INSTANCE
        val readPipe = WinNT.HANDLEByReference()
        val writePipe = WinNT.HANDLEByReference()
        assertTrue(kernel.CreatePipe(readPipe, writePipe, null, 0), "CreatePipe")
        val readHandle = readPipe.value
        val writeHandle = writePipe.value
        val tail = "final terminal output".encodeToByteArray()
        val readStarted = CountDownLatch(1)
        val readCancelled = CountDownLatch(1)
        val tailReady = CountDownLatch(1)
        val drained = CountDownLatch(1)
        val input =
            object : InputStream() {
                override fun read(): Int = error("Expected a bulk read")

                override fun read(buffer: ByteArray): Int {
                    val bytesRead = IntByReference()
                    readStarted.countDown()
                    if (!kernel.ReadFile(readHandle, buffer, buffer.size, bytesRead, null)) {
                        val errorCode = Native.getLastError()
                        if (errorCode == WinError.ERROR_BROKEN_PIPE) return -1
                        throw LastErrorExceptionEx("ReadFile stdin", errorCode)
                    }
                    return bytesRead.value
                }
            }
        val cancellation = ConPtyReadCancellation(input)
        val reader =
            FutureTask {
                try {
                    val buffer = ByteArray(tail.size)
                    assertEquals(0, cancellation.read(buffer), "cancelled native read must be retried")
                    readCancelled.countDown()
                    assertTrue(tailReady.await(5, TimeUnit.SECONDS), "writer did not send the tail and close")
                    assertEquals(tail.size, cancellation.read(buffer))
                    assertContentEquals(tail, buffer)
                    assertEquals(-1, cancellation.read(buffer), "retry must observe backend EOF")
                } finally {
                    cancellation.releaseReader()
                    drained.countDown()
                }
            }
        val watcher = FutureTask { cancellation.awaitOutputDrain(drained) }
        var started = false
        var writerClosed = false
        try {
            Thread(reader, "test-conpty-reader").apply { isDaemon = true }.start()
            started = true
            assertTrue(readStarted.await(5, TimeUnit.SECONDS), "reader did not reach the pending native read")
            Thread(watcher, "test-conpty-watcher").apply { isDaemon = true }.start()
            assertTrue(readCancelled.await(5, TimeUnit.SECONDS), "the watcher did not unblock the native read")
            val written = IntByReference()
            assertTrue(kernel.WriteFile(writeHandle, tail, tail.size, written, null), "WriteFile")
            assertEquals(tail.size, written.value)
            writerClosed = kernel.CloseHandle(writeHandle)
            assertTrue(writerClosed, "CloseHandle for the writer")
            tailReady.countDown()
            watcher.get(5, TimeUnit.SECONDS)
            reader.get(5, TimeUnit.SECONDS)
        } finally {
            if (!writerClosed) kernel.CloseHandle(writeHandle)
            tailReady.countDown()
            try {
                if (started) assertTrue(drained.await(5, TimeUnit.SECONDS), "reader did not release its thread handle")
            } finally {
                kernel.CloseHandle(readHandle)
            }
        }
    }
}
