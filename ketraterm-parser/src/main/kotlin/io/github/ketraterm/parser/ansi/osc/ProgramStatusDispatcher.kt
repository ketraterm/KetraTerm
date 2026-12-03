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

import io.github.ketraterm.parser.spi.TerminalProgramStatusCommandSink
import io.github.ketraterm.protocol.TerminalProgramBlockingKind
import io.github.ketraterm.protocol.TerminalProgramState
import io.github.ketraterm.protocol.TerminalProgramStatus
import io.github.ketraterm.protocol.TerminalProgramStatusUpdate
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.util.*

internal class ProgramStatusDispatcher {
    private val decoder =
        Charsets.UTF_8
            .newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)

    fun dispatch(
        sink: TerminalProgramStatusCommandSink,
        bytes: ByteArray,
        start: Int,
        end: Int,
    ) {
        if (end == start + 1 && bytes[start].toInt() == '?'.code) {
            sink.queryProgramStatusSupport()
            return
        }

        val body = String(bytes, start, end - start, Charsets.US_ASCII)
        var state: String? = null
        var id: String? = null
        var kind: TerminalProgramBlockingKind? = null
        var progress: Int? = null
        var app: String? = null
        var title: String? = null
        var message: String? = null

        var position = 0
        while (position < body.length) {
            val endOfPair = body.indexOf(':', position).let { if (it >= 0) it else body.length }
            var separator = position
            while (separator < endOfPair && body[separator] != '=') separator++
            if (separator < endOfPair) {
                val key = body.substring(position, separator).trimPairWhitespace()
                if (key.length > 16) return
                val value = body.substring(separator + 1, endOfPair).trimPairWhitespace()
                val limit =
                    when (key) {
                        "app" -> 32
                        "title" -> 256
                        "msg" -> 2732
                        else -> Int.MAX_VALUE
                    }
                if (value.length > limit) return
                if (key == "id") {
                    if (exceedsIdLimits(value)) return
                    id = value
                } else if (value.all(::isValueCharacter)) {
                    when (key) {
                        "state" -> state = value
                        "kind" ->
                            kind =
                                when (value) {
                                    "permission" -> TerminalProgramBlockingKind.PERMISSION
                                    "question" -> TerminalProgramBlockingKind.QUESTION
                                    "auth" -> TerminalProgramBlockingKind.AUTH
                                    else -> null
                                }
                        "progress" ->
                            progress =
                                if (value.all { it in '0'..'9' }) value.toIntOrNull()?.takeIf { it in 0..100 } else null
                        "app" -> app = value.takeIf { it.isNotEmpty() && it.all(::isSegmentCharacter) }
                        "title" -> title = decodeText(value, decodedLimit = 192) ?: return
                        "msg" -> message = decodeText(value, decodedLimit = 2048) ?: return
                    }
                }
            }
            position = endOfPair + 1
        }

        // A malformed winning ID must never fall back to the root.
        if (id != null && !validId(id)) return
        if (state == "clear") {
            sink.updateProgramStatus(TerminalProgramStatusUpdate.Clear(id))
            return
        }
        val reportedState =
            when (state) {
                "idle" -> TerminalProgramState.IDLE
                "working" -> TerminalProgramState.WORKING
                "done" -> TerminalProgramState.DONE
                "blocked" -> TerminalProgramState.BLOCKED
                "error" -> TerminalProgramState.ERROR
                else -> return
            }
        sink.updateProgramStatus(
            TerminalProgramStatus(
                id = id,
                state = reportedState,
                kind = kind.takeIf { reportedState == TerminalProgramState.BLOCKED },
                progress =
                    progress.takeIf {
                        reportedState == TerminalProgramState.WORKING || reportedState == TerminalProgramState.BLOCKED
                    },
                app = app,
                title = title,
                message = message,
            ),
        )
    }

    private fun decodeText(
        value: String,
        decodedLimit: Int,
    ): String? {
        val bytes =
            try {
                Base64.getDecoder().decode(value)
            } catch (_: IllegalArgumentException) {
                return null
            }
        if (bytes.size > decodedLimit) return null
        val text =
            try {
                decoder.decode(ByteBuffer.wrap(bytes)).toString()
            } catch (_: CharacterCodingException) {
                return null
            }
        return text.takeUnless { it.any { char -> Character.isISOControl(char) } }
    }

    private fun exceedsIdLimits(id: String): Boolean {
        if (id.length > 128) return true
        var segments = 1
        var segmentLength = 0
        for (char in id) {
            if (char == '/') {
                if (++segments > 8) return true
                segmentLength = 0
            } else if (++segmentLength > 32) {
                return true
            }
        }
        return false
    }

    private fun validId(id: String): Boolean =
        id.isNotEmpty() && id.first() != '/' && id.last() != '/' && "//" !in id && id.all { it == '/' || isSegmentCharacter(it) }

    private fun String.trimPairWhitespace(): String = trim { it == ' ' || it in '\t'..'\r' }

    private fun isSegmentCharacter(char: Char): Boolean =
        char in 'a'..'z' || char in 'A'..'Z' || char in '0'..'9' || char == '_' || char == '.' || char == '+' || char == '-'

    private fun isValueCharacter(char: Char): Boolean = isSegmentCharacter(char) || char == ',' || char == '/' || char == '='
}
