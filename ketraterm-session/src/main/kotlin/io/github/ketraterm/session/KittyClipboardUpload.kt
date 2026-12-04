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

import io.github.ketraterm.input.TerminalKittyClipboardReply.Status
import io.github.ketraterm.protocol.TerminalKittyClipboardPacket
import java.util.*

/** Assembles one bounded Kitty write, holding only decoded bytes and an incomplete Base64 quartet. */
internal class KittyClipboardUpload(
    val id: String,
    val primary: Boolean,
    val maxBytes: Int,
) {
    private val data = LinkedHashMap<String, ByteArray>()
    private val aliases = LinkedHashMap<String, String>()
    private var mime: String? = null
    private var buffer = ByteArray(0)
    private var size = 0
    private var total = 0
    private var carry = ""
    private var padded = false

    fun append(
        type: String,
        encoded: String,
    ): Status? {
        if (mime != type) {
            if (!finishRepresentation() || type in data || data.size >= TerminalKittyClipboardPacket.MAX_TYPES) return Status.EINVAL
            mime = type
        }
        if (padded && encoded.isNotEmpty()) return Status.EINVAL
        val input = carry + encoded
        val complete = input.length and -4
        if (complete != input.length && input.indexOf('=') in 0 until complete) return Status.EINVAL
        if (input.any { it !in BASE64_ALPHABET && it != '=' }) return Status.EINVAL
        carry = input.substring(complete)
        if (complete == 0) return null
        val padding =
            when {
                input[complete - 1] != '=' -> 0
                input[complete - 2] != '=' -> 1
                else -> 2
            }
        if (padding != 0) {
            val lastDigit = BASE64_ALPHABET.indexOf(input[complete - padding - 1])
            val padBits = if (padding == 1) 3 else 15
            if (lastDigit < 0 || lastDigit and padBits != 0 || carry.isNotEmpty()) return Status.EINVAL
        }
        val count = (complete / 4) * 3 - padding
        val decoded =
            try {
                Base64.getDecoder().decode(input.substring(0, complete))
            } catch (_: IllegalArgumentException) {
                return Status.EINVAL
            }
        try {
            if (count > maxBytes - total) return Status.EFBIG
            val required = size + count
            if (required > buffer.size) {
                val previous = buffer
                buffer = previous.copyOf(maxOf(required, previous.size * 2).coerceAtMost(maxBytes - total + size))
                previous.fill(0)
            }
            decoded.copyInto(buffer, size)
            padded = padding > 0
            size = required
            total += count
            return null
        } finally {
            decoded.fill(0)
        }
    }

    fun addAliases(
        target: String,
        names: List<String>,
    ): Boolean {
        for (name in names) {
            if (name == target) continue
            val existing = aliases[name]
            if ((existing != null && existing != target) || (existing == null && aliases.size >= TerminalKittyClipboardPacket.MAX_TYPES)) {
                return false
            }
            aliases[name] = target
        }
        return true
    }

    fun complete(): Map<String, ByteArray>? {
        if (!finishRepresentation()) return null
        if (data.size + aliases.size > TerminalKittyClipboardPacket.MAX_TYPES) return null
        val representations = LinkedHashMap(data)
        for ((alias, target) in aliases) {
            val bytes = data[target] ?: return null
            if (representations.putIfAbsent(alias, bytes) != null) return null
        }
        data.clear()
        return representations
    }

    fun discard() {
        for (bytes in data.values) bytes.fill(0)
        data.clear()
        aliases.clear()
        buffer.fill(0)
        buffer = ByteArray(0)
        carry = ""
    }

    private fun finishRepresentation(): Boolean {
        if (carry.isNotEmpty()) return false
        mime?.let {
            data[it] = if (size == buffer.size) buffer else buffer.copyOf(size).also { buffer.fill(0) }
        }
        mime = null
        buffer = ByteArray(0)
        size = 0
        padded = false
        return true
    }

    private companion object {
        const val BASE64_ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"
    }
}
