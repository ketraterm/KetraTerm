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

import io.github.ketraterm.app.ui.resumeProfile
import io.github.ketraterm.protocol.TerminalProgramResumeReport
import io.github.ketraterm.pty.PtyOptions
import io.github.ketraterm.pty.TerminalSessions
import io.github.ketraterm.workspace.TerminalWorkspace
import io.github.ketraterm.workspace.TerminalWorkspaceOpenOptions
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

@Tag("native")
class ProgramResumeNativeTest {
    @Test
    fun `a live PTY report survives restart and resumes with the same arguments and directory`(
        @TempDir directory: Path,
    ) {
        // The child's native working directory resolves aliases such as macOS /var.
        val workingDirectory = directory.toRealPath()
        val source = Files.writeString(workingDirectory.resolve("Probe.java"), PROBE)
        val javaBin = Path.of(System.getProperty("java.home"), "bin")
        val java = javaBin.resolve(if (Files.isRegularFile(javaBin.resolve("java.exe"))) "java.exe" else "java")
        val expected = listOf(java.toString(), source.toString(), "two words", "", "a\"b", "trailing space \\")
        val storage = workingDirectory.resolve("resume")

        assertNotNull(ProgramResumeStore.open(storage)).use { store ->
            val received = CompletableFuture<TerminalProgramResumeReport>()
            val capture = store.capture()
            TerminalSessions
                .createLocalPty(
                    options(expected, workingDirectory) { report ->
                        capture.report(report, workingDirectory)
                        received.complete(report)
                    },
                ).use { session ->
                    session.start()
                    assertEquals(expected, received.get(30, TimeUnit.SECONDS).arguments)
                    store.seal()
                }
        }

        assertNotNull(ProgramResumeStore.open(storage)).use { store ->
            val record = store.recovery.single()
            assertTrue(store.claim(record))
            val profile = resumeProfile(record)
            val received = CompletableFuture<TerminalProgramResumeReport>()
            TerminalWorkspace().use { workspace ->
                workspace.openTab(
                    profile,
                    TerminalWorkspaceOpenOptions.create {
                        it.shellIntegrationEnabled = false
                        it.literalWindowsArguments = true
                        it.programResumeReports = { report -> received.complete(report) }
                    },
                )
                val report = received.get(30, TimeUnit.SECONDS)
                assertEquals(expected, report.arguments)
                assertEquals(workingDirectory, Path.of(requireNotNull(report.workingDirectory)))
            }
        }
        assertNotNull(ProgramResumeStore.open(storage)).use { store -> assertTrue(store.recovery.isEmpty()) }
    }

    private fun options(
        argv: List<String>,
        cwd: Path,
        report: (TerminalProgramResumeReport) -> Unit,
    ): PtyOptions =
        PtyOptions.create {
            it.command = argv
            it.workingDirectory = cwd
            it.programResumeReports = report
            it.literalWindowsArguments = true
        }

    private companion object {
        val PROBE =
            """
            import java.nio.file.*;
            import java.security.*;
            import java.time.*;
            import java.util.*;
            import java.util.stream.*;
            import static java.nio.charset.StandardCharsets.UTF_8;

            class Probe {
                public static void main(String[] args) throws Exception {
                    var current = ProcessHandle.current();
                    var argv = Stream.concat(Stream.of(current.info().command().orElseThrow(), Path.of("Probe.java").toAbsolutePath().toString()), Arrays.stream(args));
                    var body = "pid=" + current.pid() + ":time=" + Instant.now().getEpochSecond()
                        + ":argv=" + argv.map(Probe::encode).collect(Collectors.joining(","))
                        + ":cwd=" + encode(Path.of("").toAbsolutePath().toString());
                    var token = Objects.requireNonNull(System.getenv("OSC7577_TOKEN"));
                    var mac = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest((body + ":" + token).getBytes(UTF_8)));
                    System.out.print("\033]7577;" + body + ":mac=" + mac + "\033\\");
                    System.out.flush();
                    System.in.read();
                }
                static String encode(String text) {
                    return Base64.getEncoder().encodeToString(text.getBytes(UTF_8));
                }
            }
            """.trimIndent()
    }
}
