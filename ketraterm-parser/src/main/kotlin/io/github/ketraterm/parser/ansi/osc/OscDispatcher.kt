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

import io.github.ketraterm.parser.ansi.ControlStringPolicy
import io.github.ketraterm.parser.api.TerminalCustomOscHandler
import io.github.ketraterm.parser.spi.*
import io.github.ketraterm.parser.utf8.Utf8DecodeResult
import io.github.ketraterm.parser.utf8.Utf8Decoder
import io.github.ketraterm.protocol.*

internal class OscDispatcher {
    private val utf8Decoder = Utf8Decoder()
    private val resetColorIndices = IntArray(256)
    private val resetColorSeen = BooleanArray(256)
    private val kittyColors = KittyColorDispatcher()
    private val programStatus = ProgramStatusDispatcher()

    fun dispatch(
        sink: TerminalCommandSink,
        payload: ByteArray,
        length: Int,
        overflowed: Boolean,
        payloadLimit: Int = ControlStringPolicy.MAX_PAYLOAD_BYTES,
        customOscHandler: TerminalCustomOscHandler? = null,
        customOscPayloadLimitBytes: Int = ControlStringPolicy.MAX_PAYLOAD_BYTES,
    ) {
        if (length <= 0) {
            return
        }

        val separator = findByte(payload, length, startIndex = 0, byteValue = ';'.code)
        val commandEnd = if (separator >= 0) separator else length
        if (commandEnd <= 0) {
            return
        }

        val command = ControlStringPolicy.oscCommand(payload, commandEnd)
        if (separator < 0 && command != 104 && command !in 110..112 && command != 30001 && command != 30101) return
        val dataStart = if (separator >= 0) separator + 1 else length
        if (command == TerminalKittyClipboardPacket.COMMAND) {
            (sink as? TerminalKittyClipboardCommandSink)?.let {
                KittyClipboardDispatcher.dispatch(it, payload, dataStart, length, overflowed)
            }
            return
        }
        val isITerm2Copy =
            command == ControlStringPolicy.ITERM2_COMMAND && ControlStringPolicy.matchesITerm2CopyKey(payload, dataStart, length)
        val customLimit = if (customOscHandler != null) customOscPayloadLimitBytes else 0
        val limit =
            when {
                command == 52 || isITerm2Copy -> payloadLimit
                command == ControlStringPolicy.ITERM2_COMMAND -> customLimit
                else -> ControlStringPolicy.oscLimit(command, customLimit)
            }
        if (limit == 0) return
        if (overflowed || length > limit) {
            if (command == 8) sink.endHyperlink()
            return
        }
        // Display text deliberately uses replacement decoding. Structured metadata must
        // retain its identity; validate the complete command before emitting any effects.
        when (command) {
            4, 7, 8, 10, 11, 12, 21, 133 -> {
                if (!isValidUtf8(payload, commandEnd + 1, length)) {
                    if (command == 8) sink.endHyperlink()
                    return
                }
            }
            52 -> {
                // Selection and Base64/query syntax are ASCII. Decoded clipboard text
                // is validated by the host before its permission decision is published.
                for (i in commandEnd + 1 until length) {
                    if (payload[i] < 0) return
                }
            }
            104 -> {
                for (i in dataStart until length) {
                    if (payload[i] < 0) return
                }
            }
        }
        when (command) {
            0 -> sink.setIconAndWindowTitle(decodePayload(payload, commandEnd + 1, length))
            1 -> sink.setIconTitle(decodePayload(payload, commandEnd + 1, length))
            2 -> sink.setWindowTitle(decodePayload(payload, commandEnd + 1, length))
            4 -> {
                val payloadStr = decodePayload(payload, commandEnd + 1, length)
                val parts = payloadStr.split(';')
                var i = 0
                while (i + 1 < parts.size) {
                    val indexStr = parts[i].trim()
                    val index = indexStr.toIntOrNull()
                    if (index != null && index in 0..255) {
                        val colorSpec = parts[i + 1].trim()
                        if (colorSpec == "?") {
                            sink.queryPaletteColor(index)
                        } else {
                            val color = parseColor(colorSpec)
                            if (color != null) {
                                sink.setPaletteColor(index, color)
                            }
                        }
                    }
                    i += 2
                }
            }
            52 -> dispatchClipboard(sink, payload, length, commandEnd + 1)
            ControlStringPolicy.ITERM2_COMMAND -> {
                if (!isITerm2Copy) {
                    customOscHandler?.handle(command, payload, dataStart, length - dataStart)
                    return
                }
                val colon = dataStart + ControlStringPolicy.ITERM2_COPY_KEY.length
                if (colon >= length || payload[colon].toInt() != ':'.code) return
                val encodedStart = colon + 1
                // This envelope writes to the general clipboard. OSC 52's read marker has no meaning here.
                if (length - encodedStart == 1 && payload[encodedStart].toInt() == '?'.code) return
                for (index in encodedStart until length) {
                    if (payload[index] < 0) return
                }
                sink.requestClipboard(selection = "c", encodedData = decodePayload(payload, encodedStart, length))
            }
            21 -> kittyColors.dispatch(sink, payload, dataStart, length)
            22 -> dispatchPointerShape(sink, payload, dataStart, length)
            7 -> sink.setCurrentWorkingDirectoryUri(decodePayload(payload, commandEnd + 1, length))
            8 -> dispatchHyperlink(sink, payload, length, commandEnd + 1)
            9 -> {
                if (dataStart < length &&
                    payload[dataStart].toInt() == '4'.code &&
                    (dataStart + 1 == length || payload[dataStart + 1].toInt() == ';'.code)
                ) {
                    dispatchProgress(sink, payload, dataStart + 1, length)
                } else {
                    val payloadStr = decodePayload(payload, dataStart, length)
                    if (!isConEmuCommand(payloadStr)) {
                        sink.showNotification(title = "", body = payloadStr, level = NotificationLevel.INFO)
                    }
                }
            }
            10, 11, 12 -> {
                val payloadStr = decodePayload(payload, commandEnd + 1, length)
                val parts = payloadStr.split(';')
                var target = command
                for (part in parts) {
                    val trimmed = part.trim()
                    if (trimmed == "?") {
                        sink.queryDynamicColor(target)
                    } else {
                        val color = parseColor(trimmed)
                        if (color != null) {
                            sink.setDynamicColor(target, color)
                        }
                    }
                    target++
                }
            }
            104 -> dispatchPaletteReset(sink, payload, dataStart, length)
            110, 111, 112 -> if (dataStart == length) sink.resetDynamicColor(command - 100)
            30001 -> if (dataStart == length) sink.pushColors()
            30101 -> if (dataStart == length) sink.popColors()
            133 -> dispatchShellIntegrationMarker(sink, payload, length, commandEnd + 1)
            ControlStringPolicy.PROGRAM_STATUS_COMMAND ->
                if (sink is TerminalProgramStatusCommandSink) programStatus.dispatch(sink, payload, dataStart, length)
            ControlStringPolicy.PROGRAM_RESUME_COMMAND ->
                (sink as? TerminalProgramResumeCommandSink)?.programResumeCapture?.accept(payload, dataStart, length - dataStart)
            777 -> {
                val payloadStr = decodePayload(payload, commandEnd + 1, length)
                if (payloadStr.startsWith("notify;")) {
                    val parts = payloadStr.split(';')
                    if (parts.size >= 2) {
                        val title = parts[1]
                        var body = ""
                        var level = NotificationLevel.INFO

                        if (parts.size >= 4) {
                            val lastPart = parts.last()
                            val parsedLevel = NotificationLevel.parseOrNull(lastPart)
                            if (parsedLevel != null) {
                                level = parsedLevel
                                body = parts.subList(2, parts.size - 1).joinToString(";")
                            } else {
                                body = parts.subList(2, parts.size).joinToString(";")
                            }
                        } else if (parts.size == 3) {
                            body = parts[2]
                        }

                        sink.showNotification(title = title, body = body, level = level)
                    }
                }
            }
            else -> customOscHandler?.handle(command, payload, commandEnd + 1, length - commandEnd - 1)
        }
    }

    private fun dispatchProgress(
        sink: TerminalCommandSink,
        payload: ByteArray,
        subcommandEnd: Int,
        end: Int,
    ) {
        val progressSink = sink as? TerminalProgressCommandSink ?: return
        val stateStart = if (subcommandEnd < end) subcommandEnd + 1 else end
        val separator = findByte(payload, end, stateStart, ';'.code)
        val stateEnd = if (separator >= 0) separator else end
        val percentageStart = if (separator >= 0) separator + 1 else end
        if (findByte(payload, end, percentageStart, ';'.code) >= 0) return
        val stateValue = parseProgressParameter(payload, stateStart, stateEnd, 4)
        val percentage = parseProgressParameter(payload, percentageStart, end, 100)
        if (stateValue < 0 || percentage < 0) return
        val state =
            when (stateValue) {
                0 -> TerminalProgressState.HIDDEN
                1 -> TerminalProgressState.NORMAL
                2 -> TerminalProgressState.ERROR
                3 -> TerminalProgressState.INDETERMINATE
                4 -> TerminalProgressState.WARNING
                else -> return
            }
        val effectivePercentage =
            if (state == TerminalProgressState.HIDDEN || state == TerminalProgressState.INDETERMINATE) 0 else percentage
        progressSink.setProgress(state, effectivePercentage)
    }

    private fun parseProgressParameter(
        payload: ByteArray,
        start: Int,
        end: Int,
        maximum: Int,
    ): Int {
        var value = 0
        for (index in start until end) {
            val digit = payload[index].toInt() - '0'.code
            if (digit !in 0..9 || value > maximum / 10 || value == maximum / 10 && digit > maximum % 10) return -1
            value = value * 10 + digit
        }
        return value
    }

    private fun dispatchPointerShape(
        sink: TerminalCommandSink,
        payload: ByteArray,
        start: Int,
        end: Int,
    ) {
        val nameStart = if (start < end && payload[start].toInt() == '='.code) start + 1 else start
        if (nameStart == end) {
            sink.setPointerShape(null)
            return
        }
        for (shapeIndex in 0 until TerminalPointerShape.entries.size) {
            val shape = TerminalPointerShape.entries[shapeIndex]
            val name = shape.wireName
            if (end - nameStart != name.length) continue
            var index = 0
            while (index < name.length && payload[nameStart + index].toInt() == name[index].code) index++
            if (index == name.length) {
                sink.setPointerShape(shape)
                return
            }
        }
    }

    private fun dispatchPaletteReset(
        sink: TerminalCommandSink,
        payload: ByteArray,
        start: Int,
        end: Int,
    ) {
        if (start == end) {
            sink.resetPaletteColors(resetColorIndices, 0)
            return
        }
        resetColorSeen.fill(false)
        var count = 0
        var fieldStart = start
        while (fieldStart < end) {
            val separator = findByte(payload, end, fieldStart, ';'.code)
            val fieldEnd = if (separator >= 0) separator else end
            val index = parsePaletteIndex(payload, fieldStart, fieldEnd)
            if (index >= 0 && !resetColorSeen[index]) {
                resetColorSeen[index] = true
                resetColorIndices[count++] = index
            }
            fieldStart = fieldEnd + 1
        }
        if (count > 0) sink.resetPaletteColors(resetColorIndices, count)
    }

    private fun parsePaletteIndex(
        payload: ByteArray,
        start: Int,
        end: Int,
    ): Int {
        if (start == end) return -1
        var value = 0
        for (i in start until end) {
            val digit = (payload[i].toInt() and 0xff) - '0'.code
            if (digit !in 0..9 || value > (255 - digit) / 10) return -1
            value = value * 10 + digit
        }
        return value
    }

    private fun dispatchClipboard(
        sink: TerminalCommandSink,
        payload: ByteArray,
        length: Int,
        selectionStart: Int,
    ) {
        val dataStart = findByte(payload, length, startIndex = selectionStart, byteValue = ';'.code)
        if (dataStart < 0) {
            return
        }

        sink.requestClipboard(
            selection = decodePayload(payload, selectionStart, dataStart),
            encodedData = decodePayload(payload, dataStart + 1, length),
        )
    }

    private fun dispatchShellIntegrationMarker(
        sink: TerminalCommandSink,
        payload: ByteArray,
        length: Int,
        markerStart: Int,
    ) {
        if (markerStart >= length) return

        val markerEnd = findByte(payload, length, startIndex = markerStart, byteValue = ';'.code)
        val markerEndExclusive = if (markerEnd >= 0) markerEnd else length
        if (markerEndExclusive - markerStart != 1) return

        val marker =
            when ((payload[markerStart].toInt() and 0xff).toChar()) {
                'A' -> ShellIntegrationMarker.PROMPT_START
                'B' -> ShellIntegrationMarker.PROMPT_END
                'C' -> ShellIntegrationMarker.COMMAND_START
                'D' -> ShellIntegrationMarker.COMMAND_FINISHED
                else -> return
            }

        val exitCode =
            if (marker == ShellIntegrationMarker.COMMAND_FINISHED && markerEnd >= 0) {
                parseShellIntegrationExitCode(payload, markerEnd + 1, length)
            } else {
                null
            }

        sink.shellIntegrationMarker(ShellIntegrationEvent(marker = marker, exitCode = exitCode))
    }

    private fun parseShellIntegrationExitCode(
        payload: ByteArray,
        startInclusive: Int,
        endExclusive: Int,
    ): Int? {
        if (startInclusive >= endExclusive) return null
        var value = 0
        var i = startInclusive
        while (i < endExclusive) {
            val digit = (payload[i].toInt() and 0xff) - '0'.code
            if (digit !in 0..9) return null
            if (value > (Int.MAX_VALUE - digit) / 10) return null
            value = value * 10 + digit
            i++
        }
        return value
    }

    private fun isConEmuCommand(payload: String): Boolean {
        val firstSemi = payload.indexOf(';')
        val firstPart = if (firstSemi >= 0) payload.substring(0, firstSemi) else payload
        return firstPart == "0" || firstPart == "1" || firstPart == "2" || firstPart == "3" || firstPart == "4" || firstPart == "9"
    }

    private fun dispatchHyperlink(
        sink: TerminalCommandSink,
        payload: ByteArray,
        length: Int,
        paramsStart: Int,
    ) {
        val uriStart = findByte(payload, length, startIndex = paramsStart, byteValue = ';'.code)
        if (uriStart < 0) {
            return
        }

        val params = decodePayload(payload, paramsStart, uriStart)
        val uri = decodePayload(payload, uriStart + 1, length)
        if (uri.isEmpty()) {
            sink.endHyperlink()
            return
        }

        sink.startHyperlink(
            uri = uri,
            id = findHyperlinkId(params),
        )
    }

    private fun findHyperlinkId(params: String): String? {
        if (params.isEmpty()) {
            return null
        }

        val parts = params.split(':')
        for (part in parts) {
            if (part.startsWith("id=")) {
                return part.substring("id=".length)
            }
        }

        return null
    }

    private fun findByte(
        payload: ByteArray,
        length: Int,
        startIndex: Int,
        byteValue: Int,
    ): Int {
        var i = startIndex
        while (i < length) {
            if ((payload[i].toInt() and 0xff) == byteValue) {
                return i
            }
            i++
        }
        return -1
    }

    private fun decodePayload(
        payload: ByteArray,
        startInclusive: Int,
        endExclusive: Int,
    ): String = payload.decodeToString(startIndex = startInclusive, endIndex = endExclusive)

    private fun isValidUtf8(
        payload: ByteArray,
        start: Int,
        end: Int,
    ): Boolean {
        utf8Decoder.reset()
        for (i in start until end) {
            if (Utf8DecodeResult.isMalformed(utf8Decoder.accept(payload[i].toInt() and 0xff))) return false
        }
        return !utf8Decoder.hasPendingSequence()
    }

    private fun parseColor(spec: String): Int? {
        val trimmed = spec.trim()
        return parseHexColor(trimmed) ?: parseRgbColon(trimmed)
    }

    private fun parseHexColor(spec: String): Int? {
        if (!spec.startsWith("#")) return null
        val len = spec.length - 1
        return when (len) {
            3 -> {
                val r = parseHexDigit(spec[1])
                if (r < 0) return null
                val g = parseHexDigit(spec[2])
                if (g < 0) return null
                val b = parseHexDigit(spec[3])
                if (b < 0) return null
                0xFF000000.toInt() or (((r shl 4) or r) shl 16) or (((g shl 4) or g) shl 8) or ((b shl 4) or b)
            }
            6 -> {
                val r = parseHex(spec, 1, 3)
                if (r < 0) return null
                val g = parseHex(spec, 3, 5)
                if (g < 0) return null
                val b = parseHex(spec, 5, 7)
                if (b < 0) return null
                0xFF000000.toInt() or (r shl 16) or (g shl 8) or b
            }
            9 -> {
                val r = parseHex(spec, 1, 4)
                if (r < 0) return null
                val g = parseHex(spec, 4, 7)
                if (g < 0) return null
                val b = parseHex(spec, 7, 10)
                if (b < 0) return null
                0xFF000000.toInt() or ((r ushr 4) shl 16) or ((g ushr 4) shl 8) or (b ushr 4)
            }
            12 -> {
                val r = parseHex(spec, 1, 5)
                if (r < 0) return null
                val g = parseHex(spec, 5, 9)
                if (g < 0) return null
                val b = parseHex(spec, 9, 13)
                if (b < 0) return null
                0xFF000000.toInt() or ((r ushr 8) shl 16) or ((g ushr 8) shl 8) or (b ushr 8)
            }
            else -> null
        }
    }

    private fun parseRgbColon(spec: String): Int? {
        if (!spec.startsWith("rgb:")) return null
        val content = spec.substring(4)
        val parts = content.split('/')
        if (parts.size != 3) return null

        val r = parseChannel(parts[0]) ?: return null
        val g = parseChannel(parts[1]) ?: return null
        val b = parseChannel(parts[2]) ?: return null

        return 0xFF000000.toInt() or (r shl 16) or (g shl 8) or b
    }

    private fun parseChannel(s: String): Int? {
        if (s.isEmpty() || s.length > 4) return null
        val hexVal = parseHex(s)
        if (hexVal < 0) return null
        return when (s.length) {
            1 -> (hexVal shl 4) or hexVal
            2 -> hexVal
            3 -> hexVal ushr 4
            4 -> hexVal ushr 8
            else -> null
        }
    }

    private fun parseHexDigit(c: Char): Int =
        when (c) {
            in '0'..'9' -> c - '0'
            in 'a'..'f' -> c - 'a' + 10
            in 'A'..'F' -> c - 'A' + 10
            else -> -1
        }

    private fun parseHex(
        s: String,
        start: Int,
        endExclusive: Int,
    ): Int {
        var value = 0
        for (i in start until endExclusive) {
            val d = parseHexDigit(s[i])
            if (d < 0) return -1
            value = (value shl 4) or d
        }
        return value
    }

    private fun parseHex(s: String): Int = parseHex(s, 0, s.length)
}
