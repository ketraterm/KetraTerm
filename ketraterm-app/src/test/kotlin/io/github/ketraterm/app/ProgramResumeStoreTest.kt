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

import io.github.ketraterm.protocol.TerminalProgramResumeReport
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.test.*

class ProgramResumeStoreTest {
    @Test
    fun `application shutdown preserves a program and claiming it consumes it before launch`(
        @TempDir directory: Path,
    ) {
        val path = directory.resolve("resume")
        val arguments = listOf("editor", "space and quote \"", "", "é")
        assertNotNull(ProgramResumeStore.open(path)).use { store ->
            assertNull(ProgramResumeStore.open(path))
            val current = store.capture()
            current.report(TerminalProgramResumeReport(7, 1, arguments), directory)
            store.seal()
            current.retire()
        }
        assertNotNull(ProgramResumeStore.open(path)).use { store ->
            val record = store.recovery.single()
            assertEquals(arguments, record.arguments)
            assertEquals(directory, record.directory)
            assertTrue(store.claim(record))
            assertTrue(store.recovery.isEmpty())
            assertFalse(store.claim(record))
        }
        assertNotNull(ProgramResumeStore.open(path)).use { store -> assertTrue(store.recovery.isEmpty()) }
    }

    @Test
    fun `closing a pane and authenticated owner clears remove only matching records`(
        @TempDir directory: Path,
    ) {
        val path = directory.resolve("resume")
        assertNotNull(ProgramResumeStore.open(path)).use { store ->
            val first = store.capture()
            val second = store.capture()
            val third = store.capture()
            first.report(TerminalProgramResumeReport(7, 1, listOf("first")), directory)
            second.report(TerminalProgramResumeReport(8, 1, listOf("second")), directory)
            third.report(TerminalProgramResumeReport(9, 1, listOf("third")), directory)
            first.report(TerminalProgramResumeReport(99, 2, null), directory)
            second.report(TerminalProgramResumeReport(8, 2, null), directory)
            third.retire()
            third.report(TerminalProgramResumeReport(9, 3, listOf("third")), directory)
        }
        assertNotNull(ProgramResumeStore.open(path)).use { store ->
            assertEquals(listOf("first"), store.recovery.single().arguments)
            store.discardRecovery(store.recovery)
            assertTrue(store.recovery.isEmpty())
        }
        assertNotNull(ProgramResumeStore.open(path)).use { store -> assertTrue(store.recovery.isEmpty()) }
    }
}
