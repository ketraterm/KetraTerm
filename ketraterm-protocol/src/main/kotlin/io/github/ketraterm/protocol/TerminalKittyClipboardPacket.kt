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
package io.github.ketraterm.protocol

/**
 * One OSC 5522 packet. A write chunk retains its Base64 text because a quartet may cross packets.
 *
 * @property operation operation named by the packet.
 * @property id validated multiplexer identifier, or empty for an unaddressed packet.
 * @property primary use the primary selection instead of the general clipboard.
 * @property mime target representation of a chunk or alias declaration.
 * @property mimeTypes ordered read selectors or aliases. A sole `.` requests available MIME types.
 * @property encodedData write chunk, or null when the packet has no payload.
 * @property readPassword decoded credential from a read that supplies a nonempty name, or null.
 * @property valid whether the packet envelope and operation fields were well-formed.
 */
public class TerminalKittyClipboardPacket(
    public val operation: Operation,
    public val id: String,
    public val primary: Boolean,
    public val mime: String? = null,
    public val mimeTypes: List<String> = emptyList(),
    public val encodedData: String? = null,
    public val valid: Boolean = true,
    public val readPassword: String? = null,
) {
    /** Client packet types. [UNKNOWN] identifies a malformed packet without a usable type. */
    public enum class Operation {
        READ,
        WRITE,
        DATA,
        ALIAS,
        UNKNOWN,
    }

    public companion object {
        public const val COMMAND: Int = 5522
        public const val CHUNK_BYTES: Int = 4096
        public const val MAX_TYPES: Int = 64
        public const val MAX_MIME_LENGTH: Int = 255
        public const val MAX_ID_LENGTH: Int = 128

        /** Whether [value] can be transmitted as a single MIME name in a clipboard selector list. */
        public fun isMimeType(value: String): Boolean {
            if (value.length > MAX_MIME_LENGTH || value.any { it !in '!'..'~' }) return false
            val slash = value.indexOf('/')
            return slash > 0 && slash < value.lastIndex
        }

        /** Whether [value] can be written verbatim in an OSC 5522 reply header. */
        public fun isIdCharacter(value: Char): Boolean =
            value in 'a'..'z' || value in 'A'..'Z' || value in '0'..'9' || value == '-' || value == '_' || value == '+' || value == '.'
    }
}
