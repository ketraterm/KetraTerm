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
package io.github.ketraterm.parser.ansi

import io.github.ketraterm.parser.spi.TerminalGlyphCommandSink
import io.github.ketraterm.protocol.TerminalGlyphCommand
import io.github.ketraterm.protocol.TerminalGlyphCommand.*

/** Recognizes the exact APC identifier before collecting an ASCII Glyph Protocol envelope. */
internal class GlyphApcParser(
    private val sink: TerminalGlyphCommandSink,
) {
    private var position = 0
    private var claimed = false
    private var rejected = false
    private var overflow = false
    private var length = 0
    private var bytes = ByteArray(0)

    fun start() {
        position = 0
        claimed = false
        rejected = false
        overflow = false
        length = 0
    }

    /** True when the APC belongs to the branch beginning with the Glyph Protocol identifier. */
    fun put(byte: Int): Boolean {
        if (position == 0) {
            claimed = byte == TerminalGlyphCommand.PREFIX[0].code
            position++
            return claimed
        }
        if (!claimed || rejected) return claimed
        val prefix = TerminalGlyphCommand.PREFIX
        if (position < prefix.length) {
            rejected = byte != prefix[position++].code
        } else if (length == MAX_BODY) {
            overflow = true
        } else if (byte !in 0x20..0x7e) {
            rejected = true
        } else {
            if (bytes.size == length) bytes = bytes.copyOf(maxOf(256, length * 2).coerceAtMost(MAX_BODY))
            bytes[length++] = byte.toByte()
        }
        return true
    }

    fun discard() {
        rejected = true
    }

    fun finish() {
        if (!claimed || rejected || position != TerminalGlyphCommand.PREFIX.length || length == 0) return
        val fields = bytes.decodeToString(0, length).split(';', limit = MAX_FIELDS + 1)
        if (fields.size > MAX_FIELDS) return
        val verb = fields[0]
        if (verb == "s") {
            if (fields.size == 1 && !overflow) sink.glyphProtocol(Support)
            return
        }
        if (verb != "q" && verb != "r" && verb != "c") return
        if (overflow && verb != "r") return
        if (verb == "r" && isRegistrationReply(fields)) return
        val lastParameter = if (verb == "r") maxOf(1, fields.lastIndex) else fields.size
        val parameters = HashMap<String, String>()
        for (index in 1 until lastParameter) {
            val field = fields[index]
            val equals = field.indexOf('=')
            if (equals <= 0) return
            val key = field.substring(0, equals)
            if (verb != "r" && (key == "status" || key == "reason")) return
            if (parameters.put(key, field.substring(equals + 1)) != null) return
        }
        val cp = parameters["cp"]?.let { scalar(it) ?: -1 }
        val reply = parameters["reply"]?.toIntOrNull()?.takeIf { it in 0..2 } ?: 1
        val command =
            when (verb) {
                "q" -> {
                    val rawCluster = parameters["grapheme"]
                    val cluster = rawCluster?.let(::grapheme)
                    val malformed = (cp == null) == (rawCluster == null) || cp == -1 || rawCluster != null && cluster == null
                    Query(cp?.takeIf { it >= 0 }, cluster, malformed)
                }
                "c" -> Clear(cp, reply)
                else ->
                    Register(
                        cp,
                        parameters["fmt"] ?: "glyf",
                        reply,
                        placement(parameters),
                        if (fields.size > 1) fields.last() else "",
                        overflow,
                    )
            }
        sink.glyphProtocol(command)
    }

    /** An echoed reply has only cp (when available), status, and a reason on failure. */
    private fun isRegistrationReply(fields: List<String>): Boolean {
        if (fields.size !in 2..4) return false
        var index = 1
        val first = fields[index]
        if (first.startsWith("cp=")) {
            if (scalar(first.substring(3)) == null) return false
            index++
        }
        val statusField = fields.getOrNull(index++) ?: return false
        if (!statusField.startsWith("status=")) return false
        val digits = statusField.substring(7)
        if (digits.length !in 1..3 || digits.any { it !in '0'..'9' }) return false
        val status = digits.toInt()
        if (status !in 0..255) return false
        if (status == 0) return index == fields.size
        val reason = fields.getOrNull(index) ?: return false
        return index == fields.lastIndex &&
            reason.startsWith("reason=") &&
            reason.length > 7 &&
            reason.substring(7).all { it in 'a'..'z' || it in '0'..'9' || it == '_' }
    }

    private fun placement(parameters: Map<String, String>): Placement? {
        val width = integer(parameters, "width", 1, 1..2) ?: return null
        val upm = integer(parameters, "upm", 1000, 1..Int.MAX_VALUE) ?: return null
        val declared = "aw" in parameters || "lh" in parameters || "ymin" in parameters
        val advance = integer(parameters, "aw", if (declared) upm else 0, 1..Int.MAX_VALUE) ?: return null
        val height = integer(parameters, "lh", if (declared) upm else 0, 1..Int.MAX_VALUE) ?: return null
        val yMin = integer(parameters, "ymin", 0, Int.MIN_VALUE..Int.MAX_VALUE) ?: return null
        val size =
            when (parameters["size"]) {
                "height" -> Size.HEIGHT
                "advance" -> Size.ADVANCE
                null, "contain" -> Size.CONTAIN
                "cover" -> Size.COVER
                "stretch" -> Size.STRETCH
                else -> return null
            }
        var horizontal = Align.CENTER
        var vertical = Align.CENTER
        parameters["align"]?.let { value ->
            val parts = value.split(',', limit = 3)
            if (parts.size != 2) return null
            horizontal = alignment(parts[0])?.takeUnless { it == Align.BASELINE } ?: return null
            vertical = alignment(parts[1]) ?: return null
        }
        val pad = FloatArray(4)
        parameters["pad"]?.let { value ->
            val parts = value.split(',', limit = 5)
            if (parts.size != 4) return null
            for (index in pad.indices) {
                pad[index] = parts[index].toFloatOrNull()?.takeIf { it in 0f..1f } ?: return null
            }
            if (pad[0] + pad[2] >= 1f || pad[1] + pad[3] >= 1f) pad.fill(0f)
        }
        return Placement(upm, advance, height, yMin, width, size, horizontal, vertical, pad[0], pad[1], pad[2], pad[3])
    }

    private fun integer(
        parameters: Map<String, String>,
        key: String,
        default: Int,
        valid: IntRange,
    ): Int? {
        val text = parameters[key] ?: return default
        return text.toIntOrNull()?.takeIf { it in valid }
    }

    private fun alignment(value: String): Align? =
        when (value) {
            "start" -> Align.START
            "center" -> Align.CENTER
            "end" -> Align.END
            "baseline" -> Align.BASELINE
            else -> null
        }

    private fun grapheme(raw: String): String? {
        val parts = raw.split(',', limit = 33)
        if (parts.size > 32) return null
        return parts.map { (scalar(it) ?: return null).toString(16) }.joinToString(",")
    }

    private fun scalar(raw: String): Int? =
        raw
            .takeIf { it.isNotEmpty() && it.all { digit -> digit in '0'..'9' || digit in 'a'..'f' } }
            ?.toIntOrNull(16)
            ?.takeIf { it in 0..0x10ffff && it !in 0xd800..0xdfff }

    private companion object {
        const val MAX_BODY = 48 * 1024
        const val MAX_FIELDS = 64
    }
}
