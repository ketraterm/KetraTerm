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
package io.github.ketraterm.session

import io.github.ketraterm.core.TerminalBuffers
import io.github.ketraterm.host.*
import io.github.ketraterm.input.TerminalKittyClipboardReply.Status
import io.github.ketraterm.input.event.TerminalPasteEvent
import io.github.ketraterm.protocol.TerminalHostModeCapability
import io.github.ketraterm.protocol.TerminalKittyClipboardPacket
import io.github.ketraterm.testkit.MockConnector
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.*
import org.junit.jupiter.api.Test
import java.util.*
import kotlin.test.*
import kotlin.time.Duration.Companion.milliseconds

@OptIn(ExperimentalCoroutinesApi::class)
class TerminalSessionKittyClipboardTest {
    @Test
    fun `one write commits binary and text with MIME aliases after the final packet`() =
        runTest {
            val requests = mutableListOf<TerminalMimeClipboardRequest>()
            Fixture(this, defaultPolicy) { request ->
                requests += request
                TerminalMimeClipboardResult.Written
            }.use { f ->
                val data = byteArrayOf(0, -1, 0x7f, 0x1b, 3)
                for (character in frame("type=write:id=copy-1:loc=primary")) f.feed(character.toString())
                f.send("type=walias:mime=${b64("image/png")}", b64("application/x-test-image"))
                f.send("type=wdata:mime=${b64("text/plain")}", "aG")
                f.send("type=wdata:mime=${b64("text/plain")}", "VsbG8")
                f.send("type=wdata:mime=${b64("text/plain")}", "=")
                f.send("type=wdata:mime=${b64("image/png")}", b64(data))
                runCurrent()
                assertTrue(requests.isEmpty())
                assertEquals("", f.output())
                f.send("type=wdata:id=copy-1")
                runCurrent()

                val write = assertIs<TerminalMimeClipboardRequest.Write>(requests.single())
                assertTrue(write.primary)
                assertEquals(TerminalClipboardPermission.ALLOW, write.permission)
                assertContentEquals("hello".encodeToByteArray(), write.representations["text/plain"])
                assertContentEquals(data, write.representations["image/png"])
                assertContentEquals(data, write.representations["application/x-test-image"])
                assertEquals(frame("type=write:status=DONE:id=copy-1"), f.output())
            }
        }

    @Test
    fun `invalid cancelled and oversized writes retire without committing a partial clipboard`() =
        runTest {
            var writes = 0
            Fixture(this, defaultPolicy.copy(clipboardPolicy = defaultPolicy.clipboardPolicy.copy(maxMimeWriteBytes = 3))) {
                writes++
                TerminalMimeClipboardResult.Written
            }.use { f ->
                val chunk = "type=wdata:mime=${b64("text/plain")}"
                val expected = StringBuilder()
                for (
                (id, invalid, status) in
                listOf(
                    Triple("padding", frame(chunk, "YR=="), "EINVAL"),
                    Triple("control", frame(chunk, "YQ\u0000=="), "EINVAL"),
                    Triple("packet", frame(chunk, "A".repeat(9000)), "EINVAL"),
                    Triple("budget", frame(chunk, b64("1234")), "EFBIG"),
                    Triple("incomplete", frame(chunk, "YQ="), "EINVAL"),
                )
                ) {
                    f.send("type=write:id=$id")
                    f.feed(invalid)
                    f.send("type=wdata:id=$id")
                    runCurrent()
                    expected.append(frame("type=write:status=$status:id=$id"))
                    assertEquals(expected.toString(), f.output())
                    assertEquals(0, writes)
                }
                for (control in listOf("\u0018", "\u001bc")) {
                    f.send("type=write:id=discard")
                    f.send(chunk, b64("abc"))
                    if (control.length == 1) {
                        f.feed(frame(chunk, "YQ==").removeSuffix("\u001b\\") + control)
                    } else {
                        f.feed(control)
                    }
                    f.send("type=wdata")
                    runCurrent()
                    assertEquals(0, writes)
                    assertEquals(expected.toString(), f.output())
                }
                f.send("type=write:id=valid")
                f.send(chunk, b64("abc"))
                f.send("type=wdata")
                runCurrent()
                assertEquals(1, writes)
                assertEquals(expected.append(frame("type=write:status=DONE:id=valid")).toString(), f.output())
            }
        }

    @Test
    fun `type listing bypasses ask while data reads retain consent and independently pad each chunk`() =
        runTest {
            val readPermissions = mutableListOf<TerminalClipboardPermission>()
            val raw = ByteArray(4097) { it.toByte() }
            val policy =
                defaultPolicy.copy(
                    clipboardPolicy = defaultPolicy.clipboardPolicy.copy(readPermission = TerminalClipboardPermission.PROMPT),
                )
            Fixture(this, policy) { request ->
                val read = assertIs<TerminalMimeClipboardRequest.Read>(request)
                readPermissions += read.permission
                TerminalMimeClipboardResult.Data(
                    if (read.mimeTypes == listOf(".")) {
                        mapOf("." to "text/plain image/png\n".encodeToByteArray())
                    } else {
                        assertEquals(listOf("image/png", "text/plain"), read.mimeTypes)
                        mapOf("image/png" to raw.copyOf())
                    },
                )
            }.use { f ->
                f.send("type=read:id=a!b", b64("."))
                f.send("type=read:loc=primary:id=photo", b64("image/png text/plain"))
                runCurrent()
                // The second request arrived while the listing held the single host-operation slot.
                val replies = f.output()
                assertTrue(replies.contains(frame("type=read:status=EBUSY:id=photo")))
                assertTrue(replies.contains(frame("type=read:status=DATA:id=ab:mime=Lg==", b64("text/plain image/png\n"))))
                f.send("type=read:loc=primary:id=photo:mime=${b64("image/png text/plain")}")
                runCurrent()
                assertEquals(listOf(TerminalClipboardPermission.ALLOW, TerminalClipboardPermission.PROMPT), readPermissions)
                assertTrue(
                    f.output().endsWith(
                        frame("type=read:status=OK:loc=primary:id=photo") +
                            frame("type=read:status=DATA:id=photo:mime=${b64("image/png")}", b64(raw.copyOfRange(0, 4096))) +
                            frame("type=read:status=DATA:id=photo:mime=${b64("image/png")}", b64(raw.copyOfRange(4096, 4097))) +
                            frame("type=read:status=DONE:id=photo"),
                    ),
                )
            }
        }

    @Test
    fun `revocation cancels the provider and suppresses queued data even after reallow`() =
        runTest {
            val started = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            Fixture(this, defaultPolicy) {
                started.complete(Unit)
                release.await()
                TerminalMimeClipboardResult.Data(mapOf("text/plain" to "secret".encodeToByteArray()))
            }.use { f ->
                f.send("type=read:id=old", b64("text/plain"))
                runCurrent()
                assertTrue(started.isCompleted)
                f.session.setHostPolicy(defaultPolicy.copy(terminalResponsePolicy = HostControlPolicy.DENY))
                f.session.setHostPolicy(defaultPolicy)
                release.complete(Unit)
                runCurrent()
                assertEquals("", f.output())
                assertNull(f.session.failure)
            }
        }

    @Test
    fun `denied clipboard reads and writes stay private and response denial suppresses all OSC 5522 replies`() =
        runTest {
            val closedPolicy = defaultPolicy.copy(clipboardPolicy = TerminalClipboardPolicy())
            Fixture(this, closedPolicy) { error("Denied or malformed requests must not access the provider") }.use { f ->
                f.send("type=read:id=types", b64("."))
                runCurrent()
                f.send("type=write:id=copy")
                runCurrent()
                f.send("type=read:id=bad", "INVALID!")
                f.send("type=read:status=DATA:id=echo", b64("text/plain"))
                runCurrent()
                val expected = frame("type=read:status=EPERM:id=types") + frame("type=write:status=EPERM:id=copy")
                assertEquals(expected, f.output())
                f.session.setHostPolicy(closedPolicy.copy(terminalResponsePolicy = HostControlPolicy.DENY))
                f.send("type=read:id=silent", b64("text/plain"))
                f.send("type=write:id=silent")
                runCurrent()
                assertEquals(expected, f.output())
            }
        }

    @Test
    fun `user paste offers the captured formats and one read retrieves the same snapshot with no prompt`() =
        runTest {
            var clipboard = "original clipboard"
            val captured = mutableListOf<TerminalMimeClipboardRequest.PasteSnapshot>()
            var promptedReads = 0
            val bytes = clipboard.encodeToByteArray()
            Fixture(this, promptPolicy) provider@{ request ->
                if (request is TerminalMimeClipboardRequest.Read) {
                    assertEquals(TerminalClipboardPermission.PROMPT, request.permission)
                    promptedReads++
                    return@provider TerminalMimeClipboardResult.Denied
                }
                captured += assertIs<TerminalMimeClipboardRequest.PasteSnapshot>(request)
                assertEquals(clipboard, bytes.decodeToString())
                TerminalMimeClipboardResult.Data(linkedMapOf("text/plain" to bytes, "image/png" to byteArrayOf(1, 2, 3)))
            }.use { f ->
                assertFalse(f.session.requestClipboardPaste())
                f.feed("\u001b[?2004;5522h")
                assertEquals(TerminalInputAdmission.ACCEPTED, f.session.submitInput(TerminalPasteEvent("literal")))
                runCurrent()
                val plain = "\u001b[200~literal\u001b[201~"
                assertEquals(plain, f.output())
                assertEquals(emptyList(), captured)
                assertTrue(f.session.requestClipboardPaste(primary = true))
                runCurrent()
                assertTrue(captured.single().primary)
                assertEquals(TerminalClipboardPermission.ALLOW, captured.single().permission)
                val offer = f.output().removePrefix(plain)
                val token = pasteToken(offer)
                assertEquals(
                    frame("type=read:status=OK:loc=primary:pw=$token") +
                        frame("type=read:status=DATA:mime=Lg==:pw=$token", b64("text/plain image/png\n")) +
                        frame("type=read:status=DONE:pw=$token"),
                    offer,
                )
                clipboard = "replacement clipboard"
                f.send("type=read:pw=$token:name=${b64("Paste event")}:id=wrong-source", b64("text/plain"))
                runCurrent()
                val denied = frame("type=read:status=EPERM:id=wrong-source")
                assertEquals(plain + offer + denied, f.output())

                val request = frame("type=read:loc=primary:pw=$token:name=${b64("Paste event")}:id=paste", b64("text/plain\timage/gif\n"))
                for (character in request) f.feed(character.toString())
                runCurrent()
                val response =
                    frame("type=read:status=OK:loc=primary:id=paste") +
                        frame("type=read:status=DATA:id=paste:mime=${b64("text/plain")}", b64("original clipboard")) +
                        frame("type=read:status=DONE:id=paste")
                assertEquals(plain + offer + denied + response, f.output())
                assertTrue(bytes.all { it == 0.toByte() })
                assertEquals(0, promptedReads)

                f.feed(request)
                runCurrent()
                assertEquals(plain + offer + denied + response + frame("type=read:status=EPERM:id=paste"), f.output())
                assertEquals(1, captured.size)
                assertEquals(1, promptedReads)
            }
        }

    @Test
    fun `provider timeout completes clipboard operations when replies are allowed`() =
        runTest {
            var cancellations = 0
            Fixture(this, defaultPolicy) {
                try {
                    awaitCancellation()
                } finally {
                    cancellations++
                }
            }.use { f ->
                f.send("type=read:id=slow-read", b64("text/plain"))
                runCurrent()
                advanceTimeBy(8_000.milliseconds)
                runCurrent()
                val readTimeout = frame("type=read:status=EBUSY:id=slow-read")
                assertEquals(readTimeout, f.output())
                assertEquals(1, cancellations)

                f.send("type=write:id=slow-write")
                f.send("type=wdata:id=slow-write")
                runCurrent()
                advanceTimeBy(8_000.milliseconds)
                runCurrent()
                assertEquals(readTimeout + frame("type=write:status=EIO:id=slow-write"), f.output())
                assertEquals(2, cancellations)

                f.session.setHostPolicy(defaultPolicy.copy(terminalResponsePolicy = HostControlPolicy.DENY))
                f.send("type=write:id=quiet")
                f.send("type=wdata:id=quiet")
                runCurrent()
                advanceTimeBy(8_000.milliseconds)
                runCurrent()
                assertEquals(readTimeout + frame("type=write:status=EIO:id=slow-write"), f.output())
                assertEquals(3, cancellations)
            }
        }

    @Test
    fun `expired queued read replaces data with a single ordered failure`() =
        runTest {
            val connector = MockConnector()
            val lock = Any()
            val writer = OutboundWriter(connector, lock)
            val dispatcher = StandardTestDispatcher(testScheduler)
            val output =
                object : SessionTerminalHostOutput() {
                    override fun writeBytes(
                        bytes: ByteArray,
                        offset: Int,
                        length: Int,
                    ) = connector.write(bytes, offset, length)
                }
            val handler =
                KittyClipboardHandler(
                    scope = backgroundScope,
                    ioDispatcher = dispatcher,
                    lock = lock,
                    writer = writer,
                    output = { output },
                    policy = { defaultPolicy },
                    isClosed = { false },
                    provider = { TerminalMimeClipboardResult.Data(mapOf("text/plain" to "private".encodeToByteArray())) },
                    timeSource = testScheduler.timeSource,
                )
            val request =
                TerminalKittyClipboardPacket(
                    TerminalKittyClipboardPacket.Operation.READ,
                    "queued",
                    primary = false,
                    mimeTypes = listOf("text/plain"),
                )
            try {
                handler.accept(request)
                runCurrent()
                advanceTimeBy(8_000.milliseconds)
                runCurrent()
                assertContentEquals(ByteArray(0), connector.writtenBytes)
                backgroundScope.launch(dispatcher) { writer.run() }
                runCurrent()
                assertEquals(frame("type=read:status=EBUSY:id=queued"), connector.writtenBytes.decodeToString())
            } finally {
                handler.close()
                writer.close()
            }
        }

    @Test
    fun `default Kitty write budget is independent of the text clipboard limit`() =
        runTest {
            var receivedBytes = 0
            Fixture(this, defaultPolicy) { request ->
                receivedBytes =
                    assertIs<TerminalMimeClipboardRequest.Write>(request).representations.getValue("application/octet-stream").size
                TerminalMimeClipboardResult.Written
            }.use { f ->
                val policy = defaultPolicy.clipboardPolicy
                assertEquals(64 * 1024 * 1024, policy.maxMimeWriteBytes)
                val chunk = b64(ByteArray(UNPADDED_CHUNK_BYTES))
                val chunks = policy.maxDecodedBytes / UNPADDED_CHUNK_BYTES + 1
                f.send("type=write:id=mime")
                val packet = "type=wdata:id=mime:mime=${b64("application/octet-stream")}"
                repeat(chunks) { f.send(packet, chunk) }
                f.send("type=wdata:id=mime")
                runCurrent()
                assertEquals(chunks * UNPADDED_CHUNK_BYTES, receivedBytes)
                assertEquals(frame("type=write:status=DONE:id=mime"), f.output())
            }
        }

    @Test
    fun `MIME upload accepts exactly 64 MiB and rejects the next decoded byte`() {
        val limit = TerminalClipboardPolicy.MAX_MIME_WRITE_BYTES
        val mime = "application/octet-stream"
        val upload = KittyClipboardUpload("boundary", false, limit)
        val chunk = b64(ByteArray(UNPADDED_CHUNK_BYTES) { 0x7f })
        try {
            repeat(limit / UNPADDED_CHUNK_BYTES) { assertNull(upload.append(mime, chunk)) }
            val tail = limit % UNPADDED_CHUNK_BYTES
            assertNull(upload.append(mime, b64(ByteArray(tail) { 0x7f })))
            assertEquals(Status.EFBIG, upload.append("application/x-extra", b64(byteArrayOf(1))))
            val representation = checkNotNull(upload.complete()).getValue(mime)
            try {
                assertEquals(limit, representation.size)
                assertEquals(0x7f.toByte(), representation.last())
            } finally {
                representation.fill(0)
            }
        } finally {
            upload.discard()
        }
    }

    @Test
    fun `paste grants expire and are revoked by mode policy or host consent changes`() =
        runTest {
            val snapshots = mutableListOf<ByteArray>()
            var promptedReads = 0
            Fixture(this, promptPolicy) provider@{ request ->
                if (request is TerminalMimeClipboardRequest.Read) {
                    assertEquals(TerminalClipboardPermission.PROMPT, request.permission)
                    promptedReads++
                    return@provider TerminalMimeClipboardResult.Denied
                }
                assertIs<TerminalMimeClipboardRequest.PasteSnapshot>(request)
                val bytes = "private".encodeToByteArray()
                snapshots += bytes
                TerminalMimeClipboardResult.Data(mapOf("text/plain" to bytes))
            }.use { f ->
                f.feed("\u001b[?5522h")
                for (
                revoke in listOf<() -> Unit>(
                    {
                        advanceTimeBy(8_000.milliseconds)
                        runCurrent()
                    },
                    { f.feed("\u001b[?5522l\u001b[?5522h") },
                    { f.feed("\u001b[!p\u001b[?5522h") },
                    f.session::revokeClipboardPasteAuthorization,
                    {
                        f.session.setHostPolicy(promptPolicy.copy(terminalResponsePolicy = HostControlPolicy.DENY))
                        f.session.setHostPolicy(promptPolicy)
                    },
                )
                ) {
                    val start = f.output().length
                    assertTrue(f.session.requestClipboardPaste())
                    runCurrent()
                    val token = pasteToken(f.output().substring(start))
                    revoke()
                    assertTrue(snapshots.last().all { it == 0.toByte() })
                    f.send("type=read:pw=$token:name=${b64("Paste event")}:id=expired", b64("text/plain"))
                    runCurrent()
                    assertTrue(f.output().endsWith(frame("type=read:status=EPERM:id=expired")))
                }
                assertEquals(5, snapshots.size)
                assertEquals(5, promptedReads)
            }
        }

    @Test
    fun `a second paste retires the first grant and only offered representations can be read`() =
        runTest {
            var snapshots = 0
            var promptedReads = 0
            val first = "first".encodeToByteArray()
            Fixture(this, promptPolicy) provider@{ request ->
                if (request is TerminalMimeClipboardRequest.Read) {
                    assertEquals(TerminalClipboardPermission.PROMPT, request.permission)
                    promptedReads++
                    return@provider TerminalMimeClipboardResult.Denied
                }
                assertIs<TerminalMimeClipboardRequest.PasteSnapshot>(request)
                val bytes = if (++snapshots == 1) first else "second".encodeToByteArray()
                TerminalMimeClipboardResult.Data(mapOf("text/plain" to bytes))
            }.use { f ->
                f.feed("\u001b[?5522h")
                assertTrue(f.session.requestClipboardPaste())
                runCurrent()
                val original = f.output()
                val originalToken = pasteToken(original)
                assertTrue(f.session.requestClipboardPaste())
                assertTrue(first.all { it == 0.toByte() })
                runCurrent()
                val token = pasteToken(f.output().removePrefix(original))
                assertNotEquals(originalToken, token)
                f.send("type=read:pw=$originalToken:name=${b64("Paste event")}:id=old", b64("text/plain"))
                runCurrent()
                assertTrue(f.output().endsWith(frame("type=read:status=EPERM:id=old")))
                f.send("type=read:pw=$token:name=${b64("Editor")}:id=new", b64("image/png"))
                runCurrent()
                assertTrue(f.output().endsWith(frame("type=read:status=OK:id=new") + frame("type=read:status=DONE:id=new")))
                assertEquals(2, snapshots)
                assertEquals(1, promptedReads)
            }
        }

    @Test
    fun `a pending paste capture cannot publish an offer after a hard reset and reenable`() =
        runTest {
            val started = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            Fixture(this, promptPolicy) { request ->
                assertIs<TerminalMimeClipboardRequest.PasteSnapshot>(request)
                started.complete(Unit)
                release.await()
                TerminalMimeClipboardResult.Data(mapOf("text/plain" to "private".encodeToByteArray()))
            }.use { f ->
                f.feed("\u001b[?5522h")
                assertTrue(f.session.requestClipboardPaste())
                runCurrent()
                assertTrue(started.isCompleted)
                f.feed("\u001bc\u001b[?5522h")
                release.complete(Unit)
                runCurrent()
                assertEquals("", f.output())
            }
        }

    @Test
    fun `paste capture honors clipboard denial and suppresses all traffic when replies are denied`() =
        runTest {
            val denyClipboard = HostPolicy()
            Fixture(this, denyClipboard) { error("Denied paste must not contact the clipboard provider") }.use { f ->
                f.feed("\u001b[?5522h")
                assertTrue(f.session.requestClipboardPaste())
                runCurrent()
                val denied = frame("type=read:status=EPERM")
                assertEquals(denied, f.output())
                f.session.setHostPolicy(promptPolicy.copy(terminalResponsePolicy = HostControlPolicy.DENY))
                assertTrue(f.session.requestClipboardPaste())
                runCurrent()
                assertEquals(denied, f.output())
            }
        }

    private class Fixture(
        scope: TestScope,
        policy: HostPolicy,
        provider: suspend (TerminalMimeClipboardRequest) -> TerminalMimeClipboardResult,
    ) : AutoCloseable {
        private val connector = MockConnector()
        private val dispatcher = StandardTestDispatcher(scope.testScheduler)
        val session =
            TerminalSession
                .create(
                    TerminalBuffers.create(10, 3),
                    connector,
                    hostEvents =
                        object : HostEventSink by HostEventSink.NONE {
                            override suspend fun accessMimeClipboard(request: TerminalMimeClipboardRequest): TerminalMimeClipboardResult =
                                provider(request)
                        },
                    hostPolicy = policy,
                    modeReportCapabilities = TerminalHostModeCapability.KITTY_PASTE_EVENTS,
                    workerDispatcher = dispatcher,
                    ioDispatcher = dispatcher,
                    clipboardReadTimeSource = scope.testScheduler.timeSource,
                ).also { it.start(10, 3) }

        fun send(
            metadata: String,
            data: String? = null,
        ) = feed(frame(metadata, data))

        fun feed(bytes: String) = connector.feedFromHost(bytes.encodeToByteArray())

        fun output(): String = connector.writtenBytes.toString(Charsets.US_ASCII)

        override fun close() = session.close()
    }

    private companion object {
        // OSC 5522 pads only the final Base64 quartet of each MIME representation.
        const val UNPADDED_CHUNK_BYTES = TerminalKittyClipboardPacket.CHUNK_BYTES / 3 * 3

        val defaultPolicy =
            HostPolicy(
                clipboardPolicy =
                    TerminalClipboardPolicy(
                        readPermission = TerminalClipboardPermission.ALLOW,
                        writePermission = TerminalClipboardPermission.ALLOW,
                    ),
            )

        val promptPolicy =
            defaultPolicy.copy(
                clipboardPolicy = defaultPolicy.clipboardPolicy.copy(readPermission = TerminalClipboardPermission.PROMPT),
            )

        fun pasteToken(offer: String): String {
            val token = offer.substringBefore("\u001b\\").substringAfter(":pw=", "")
            assertTrue(Base64.getDecoder().decode(token).size >= 16)
            return token
        }

        fun frame(
            metadata: String,
            data: String? = null,
        ): String = "\u001b]5522;$metadata" + (data?.let { ";$it" } ?: "") + "\u001b\\"

        fun b64(value: String): String = b64(value.encodeToByteArray())

        fun b64(value: ByteArray): String = Base64.getEncoder().encodeToString(value)
    }
}
