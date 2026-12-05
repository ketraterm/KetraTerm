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
package io.github.ketraterm.parser.ansi.osc

import io.github.ketraterm.parser.spi.TerminalKittyClipboardCommandSink
import io.github.ketraterm.protocol.TerminalKittyClipboardPacket
import io.github.ketraterm.protocol.TerminalKittyClipboardPacket.Operation
import java.util.*

internal object KittyClipboardDispatcher {
    private const val MAX_METADATA_BYTES = 1024
    private const val MAX_CHUNK_ENCODED_BYTES = ((TerminalKittyClipboardPacket.CHUNK_BYTES + 2) / 3) * 4

    fun dispatch(
        sink: TerminalKittyClipboardCommandSink,
        bytes: ByteArray,
        start: Int,
        end: Int,
        overflowed: Boolean,
    ) {
        var separator = start
        while (separator < end && separator - start <= MAX_METADATA_BYTES && bytes[separator].toInt() != ';'.code) {
            separator++
        }
        if (separator - start > MAX_METADATA_BYTES) {
            sink.kittyClipboard(TerminalKittyClipboardPacket(Operation.UNKNOWN, "", false, valid = false))
            return
        }

        val metadata = HashMap<String, String>()
        var valid = !overflowed
        for (index in start until separator) {
            if (bytes[index].toInt() !in 0x21..0x7e) valid = false
        }
        for (field in bytes.decodeToString(start, separator).split(':')) {
            val equals = field.indexOf('=')
            if (equals <= 0 || metadata.put(field.substring(0, equals), field.substring(equals + 1)) != null) valid = false
        }
        // Reply packets echoed by a transport must not initiate clipboard access.
        if ("status" in metadata) return
        val operation =
            when (metadata["type"]) {
                "read" -> Operation.READ
                "write" -> Operation.WRITE
                "wdata" -> Operation.DATA
                "walias" -> Operation.ALIAS
                else -> Operation.UNKNOWN
            }
        val id = metadata["id"].orEmpty().filter(TerminalKittyClipboardPacket::isIdCharacter)
        if (id.length > TerminalKittyClipboardPacket.MAX_ID_LENGTH) {
            sink.kittyClipboard(TerminalKittyClipboardPacket(operation, "", false, valid = false))
            return
        }
        val location = metadata["loc"]
        val primary = location == "primary"
        if (location != null && location != "clipboard" && !primary) valid = false
        val password = metadata["pw"]?.let(::decodeText)
        val name = metadata["name"]?.let(::decodeText)
        if ("pw" in metadata && password == null || "name" in metadata && name == null) valid = false

        val encoded = if (separator < end) bytes.decodeToString(separator + 1, end) else null
        if (encoded != null && encoded.length > MAX_CHUNK_ENCODED_BYTES) valid = false
        val encodedMime = metadata["mime"]
        val mime = if (operation == Operation.DATA || operation == Operation.ALIAS) encodedMime?.let(::decodeText) else null
        if (encodedMime != null &&
            operation != Operation.READ &&
            (mime == null || !TerminalKittyClipboardPacket.isMimeType(mime))
        ) {
            valid = false
        }
        val mimeTypes =
            when (operation) {
                Operation.READ -> decodeTypes(encoded?.takeIf { it.isNotEmpty() } ?: encodedMime, allowTargets = true)
                Operation.ALIAS -> decodeTypes(encoded, allowTargets = false)
                else -> emptyList()
            }
        valid =
            valid &&
            when (operation) {
                Operation.READ -> mimeTypes != null
                Operation.WRITE -> encoded.isNullOrEmpty()
                Operation.DATA -> if (mime == null) encoded.isNullOrEmpty() else encoded != null
                Operation.ALIAS -> mime != null && mimeTypes != null
                Operation.UNKNOWN -> false
            }
        sink.kittyClipboard(
            TerminalKittyClipboardPacket(
                operation,
                id,
                primary,
                mime,
                mimeTypes.orEmpty(),
                if (operation == Operation.DATA) encoded else null,
                valid,
                readPassword = password.takeIf { operation == Operation.READ && !name.isNullOrEmpty() },
            ),
        )
    }

    private fun decodeTypes(
        encoded: String?,
        allowTargets: Boolean,
    ): List<String>? {
        val text = encoded?.let(::decodeText) ?: return null
        if (!allowTargets) {
            val types = text.split(' ', limit = TerminalKittyClipboardPacket.MAX_TYPES + 1)
            if (types.size > TerminalKittyClipboardPacket.MAX_TYPES ||
                types.any { !TerminalKittyClipboardPacket.isMimeType(it) }
            ) {
                return null
            }
            return types.distinct()
        }
        val types = ArrayList<String>()
        var index = 0
        while (index < text.length) {
            if (text[index].isAsciiWhitespace()) {
                index++
                continue
            }
            if (types.size == TerminalKittyClipboardPacket.MAX_TYPES) return null
            val start = index++
            while (index < text.length && !text[index].isAsciiWhitespace()) index++
            val type = text.substring(start, index)
            if (type != "." && !TerminalKittyClipboardPacket.isMimeType(type)) return null
            types.add(type)
        }
        if (types.isEmpty() || types.size != 1 && "." in types) return null
        return types.distinct()
    }

    private fun Char.isAsciiWhitespace(): Boolean = this == ' ' || this in '\t'..'\r'

    private fun decodeText(encoded: String): String? {
        if (encoded.length % 4 != 0 || encoded.length > MAX_CHUNK_ENCODED_BYTES) return null
        return try {
            val decoded = Base64.getDecoder().decode(encoded)
            if (Base64.getEncoder().encodeToString(decoded) != encoded) return null
            decoded.decodeToString(throwOnInvalidSequence = true)
        } catch (_: IllegalArgumentException) {
            null
        } catch (_: CharacterCodingException) {
            null
        }
    }
}
