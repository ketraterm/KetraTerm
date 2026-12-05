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

import io.github.ketraterm.protocol.TerminalKittyClipboardPacket

/**
 * Ordinary resource ceilings for collected OSC/DCS bytes, including family prefixes
 * and separators, excluding introducers, terminators, and controls ignored by the FSM.
 * These are parser compatibility rules, independent of host permission/decoded-size limits.
 * Eligible clipboard writes may use [clipboardLimit] with a host-supplied decoded-byte budget.
 */
internal object ControlStringPolicy {
    const val MAX_PAYLOAD_BYTES: Int = 4096
    const val MAX_DYNAMIC_COLOR_BYTES: Int = 256
    const val MAX_STATUS_REQUEST_BYTES: Int = 64
    const val MAX_POINTER_SHAPE_BYTES: Int = 32
    const val MAX_COLOR_STACK_BYTES: Int = 6
    const val MAX_KITTY_CLIPBOARD_PACKET_BYTES: Int = 8192

    const val ITERM2_COMMAND: Int = 1337
    const val ITERM2_COPY_KEY: String = "Copy="
    const val PROGRAM_STATUS_COMMAND: Int = 7501
    const val PROGRAM_RESUME_COMMAND: Int = 7577
    const val MAX_STRICT_OSC_WIRE_BYTES: Int = 4096

    fun hasStrictOscWireLimit(command: Int): Boolean = command == PROGRAM_STATUS_COMMAND || command == PROGRAM_RESUME_COMMAND

    fun keepsOscControlBytes(command: Int): Boolean = hasStrictOscWireLimit(command) || command == TerminalKittyClipboardPacket.COMMAND

    fun matchesITerm2CopyKey(
        payload: ByteArray,
        start: Int,
        end: Int,
    ): Boolean {
        if (end - start < ITERM2_COPY_KEY.length) return false
        for (index in ITERM2_COPY_KEY.indices) {
            if (payload[start + index].toInt() != ITERM2_COPY_KEY[index].code) return false
        }
        return true
    }

    /** Includes actual envelope overhead; Long arithmetic prevents a host budget from wrapping. */
    fun clipboardLimit(
        dataStart: Int,
        decodedBytes: Int,
    ): Int {
        require(decodedBytes >= 0) { "clipboardWriteLimitBytes must be nonnegative, got $decodedBytes" }
        val encodedBytes = ((decodedBytes.toLong() + 2) / 3) * 4
        return (dataStart + encodedBytes).coerceAtMost(Int.MAX_VALUE - 8L).toInt()
    }

    /** Zero stops collection. A custom limit applies only to unsupported numeric commands. */
    fun oscLimit(
        command: Int,
        customPayloadLimitBytes: Int = 0,
    ): Int =
        when (command) {
            22 -> MAX_POINTER_SHAPE_BYTES
            TerminalKittyClipboardPacket.COMMAND -> MAX_KITTY_CLIPBOARD_PACKET_BYTES
            // Reserve two bytes for the introducer and one for BEL. ST is checked at dispatch.
            PROGRAM_STATUS_COMMAND, PROGRAM_RESUME_COMMAND -> MAX_STRICT_OSC_WIRE_BYTES - 3
            30001, 30101 -> MAX_COLOR_STACK_BYTES
            0, 1, 2, 4, 7, 8, 9, 21, 52, 104, 133, 777, ITERM2_COMMAND -> MAX_PAYLOAD_BYTES
            // Three implemented dynamic-color targets, with room for color syntax and whitespace.
            10, 11, 12, 110, 111, 112 -> MAX_DYNAMIC_COLOR_BYTES
            else -> if (command >= 0) customPayloadLimitBytes else 0
        }

    fun dcsLimit(
        first: Int,
        second: Int,
    ): Int =
        when {
            // Short status selectors; retain headroom for unsupported selectors and extensions.
            first == '$'.code && second == 'q'.code -> MAX_STATUS_REQUEST_BYTES
            // Capability requests are batched; do not bound them by one allowlisted name.
            first == '+'.code && second == 'q'.code -> MAX_PAYLOAD_BYTES
            else -> 0
        }

    /** Parses only the decimal prefix before the first semicolon; -1 means malformed. */
    fun oscCommand(
        payload: ByteArray,
        endExclusive: Int,
    ): Int {
        if (endExclusive <= 0) return -1
        var value = 0
        for (index in 0 until endExclusive) {
            val digit = (payload[index].toInt() and 0xff) - '0'.code
            if (digit !in 0..9 || value > (Int.MAX_VALUE - digit) / 10) return -1
            value = value * 10 + digit
        }
        return value
    }
}
