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
package io.github.ketraterm.input

import io.github.ketraterm.protocol.TerminalKittyClipboardPacket
import io.github.ketraterm.protocol.host.TerminalHostOutput
import java.util.*

/** An owned set of OSC 5522 reply frames, drained together by the session's writer. */
public class TerminalKittyClipboardReply private constructor(
    private val frames: List<ByteArray>,
    public val byteCount: Int,
    public val statusOnly: Boolean,
) : AutoCloseable {
    /** Writes frames in protocol order to the writer's synchronous output. */
    public fun writeTo(output: TerminalHostOutput) {
        for (frame in frames) output.writeBytes(frame, 0, frame.size)
    }

    /** Erases the owned encoded clipboard data after writing or cancellation. */
    override fun close() {
        for (frame in frames) frame.fill(0)
    }

    /** Clipboard response codes used by OSC 5522. */
    public enum class Status {
        DONE,
        EIO,
        EINVAL,
        ENOSYS,
        EPERM,
        EBUSY,
        EFBIG,
    }

    public companion object {
        /** A complete write result or read error. */
        public fun status(
            write: Boolean,
            id: String,
            status: Status,
        ): TerminalKittyClipboardReply {
            val frame = (header(if (write) "write" else "read", status.name, id) + TERMINATOR).encodeToByteArray()
            return TerminalKittyClipboardReply(listOf(frame), frame.size, statusOnly = true)
        }

        /** A successful read, split into independent padded DATA frames. Returns null when over budget. */
        public fun read(
            id: String,
            primary: Boolean,
            data: Map<String, ByteArray>,
            maxWireBytes: Int,
        ): TerminalKittyClipboardReply? = read(id, primary, data, maxWireBytes, encodedPassword = null)

        /** Replies with the names of the available representations, without sending their content. */
        public fun mimeList(
            id: String,
            primary: Boolean,
            mimeTypes: Set<String>,
            maxWireBytes: Int,
        ): TerminalKittyClipboardReply? = read(id, primary, typeListing(mimeTypes), maxWireBytes, encodedPassword = null)

        /** An unsolicited MIME list with a one-time clipboard password and no multiplexer ID. */
        public fun pasteOffer(
            primary: Boolean,
            mimeTypes: Set<String>,
            password: String,
            maxWireBytes: Int,
        ): TerminalKittyClipboardReply? {
            val encodedPassword = Base64.getEncoder().encodeToString(password.encodeToByteArray())
            return read("", primary, typeListing(mimeTypes), maxWireBytes, encodedPassword)
        }

        private fun typeListing(mimeTypes: Set<String>): Map<String, ByteArray> {
            require(mimeTypes.size <= TerminalKittyClipboardPacket.MAX_TYPES && mimeTypes.all(TerminalKittyClipboardPacket::isMimeType))
            val payload = if (mimeTypes.isEmpty()) ByteArray(0) else mimeTypes.joinToString(" ", postfix = "\n").encodeToByteArray()
            return mapOf("." to payload)
        }

        private fun read(
            id: String,
            primary: Boolean,
            data: Map<String, ByteArray>,
            maxWireBytes: Int,
            encodedPassword: String?,
        ): TerminalKittyClipboardReply? {
            val open = (header("read", "OK", id, primary, encodedPassword) + TERMINATOR).encodeToByteArray()
            val close = (header("read", "DONE", id, encodedPassword = encodedPassword) + TERMINATOR).encodeToByteArray()
            var size = open.size.toLong() + close.size
            val frames = mutableListOf(open)
            val encoder = Base64.getEncoder()
            for ((mime, bytes) in data) {
                require(mime == "." || TerminalKittyClipboardPacket.isMimeType(mime))
                val encodedMime = encoder.encodeToString(mime.encodeToByteArray())
                val prefix =
                    buildString {
                        append(header("read", "DATA", id))
                        append(":mime=").append(encodedMime)
                        if (encodedPassword != null) append(":pw=").append(encodedPassword)
                        if (bytes.isNotEmpty() || encodedPassword == null) append(';')
                    }.encodeToByteArray()
                var offset = 0
                do {
                    val count = minOf(bytes.size - offset, TerminalKittyClipboardPacket.CHUNK_BYTES)
                    val encodedSize = ((count + 2) / 3) * 4
                    val frameSize = prefix.size + encodedSize + END.size
                    size += frameSize
                    if (size > maxWireBytes) {
                        close.fill(0)
                        frames.forEach { it.fill(0) }
                        return null
                    }
                    val frame = ByteArray(frameSize)
                    prefix.copyInto(frame)
                    val raw = bytes.copyOfRange(offset, offset + count)
                    val encoded =
                        try {
                            encoder.encode(raw)
                        } finally {
                            raw.fill(0)
                        }
                    encoded.copyInto(frame, prefix.size)
                    encoded.fill(0)
                    END.copyInto(frame, prefix.size + encodedSize)
                    frames += frame
                    offset += count
                } while (offset < bytes.size)
            }
            if (size > maxWireBytes) {
                open.fill(0)
                close.fill(0)
                return null
            }
            frames += close
            return TerminalKittyClipboardReply(frames, size.toInt(), statusOnly = false)
        }

        private fun header(
            type: String,
            status: String,
            id: String,
            primary: Boolean = false,
            encodedPassword: String? = null,
        ): String {
            require(id.length <= TerminalKittyClipboardPacket.MAX_ID_LENGTH && id.all(TerminalKittyClipboardPacket::isIdCharacter))
            return buildString {
                append("\u001b]${TerminalKittyClipboardPacket.COMMAND};type=$type:status=$status")
                if (primary) append(":loc=primary")
                if (id.isNotEmpty()) append(":id=").append(id)
                if (encodedPassword != null) append(":pw=").append(encodedPassword)
            }
        }

        private const val TERMINATOR = "\u001b\\"
        private val END = TERMINATOR.encodeToByteArray()
    }
}
