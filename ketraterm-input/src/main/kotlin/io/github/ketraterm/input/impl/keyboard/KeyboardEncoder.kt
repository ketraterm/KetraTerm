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
package io.github.ketraterm.input.impl.keyboard

import io.github.ketraterm.core.api.TerminalInputState
import io.github.ketraterm.input.api.TerminalKeyReportEncoder
import io.github.ketraterm.input.event.TerminalKeyEvent
import io.github.ketraterm.input.event.TerminalKeyEventType
import io.github.ketraterm.input.impl.InputScratchBuffer
import io.github.ketraterm.input.policy.TerminalInputPolicy
import io.github.ketraterm.protocol.host.TerminalHostOutput
import io.github.ketraterm.protocol.keyboard.KittyKeyboardProgressiveFlag

/**
 * Routing facade for keyboard event encoding.
 *
 * Committed text without key identity is emitted directly while the protocol accepts
 * text. Physical-key events and enhanced text reports use the selected protocol encoder.
 *
 * @param output the target byte stream sink where generated escape sequences are written.
 * @param scratch a shared, allocation-free scratch buffer reused to format escape sequences.
 * @param policy configuration settings governing fallback behavior for ambiguous or unsupported keys.
 */
internal class KeyboardEncoder(
    private val output: TerminalHostOutput,
    private val scratch: InputScratchBuffer,
    policy: TerminalInputPolicy = TerminalInputPolicy(),
) {
    private val legacy = LegacyKeyboardEncoder(output, scratch, policy)
    private val kitty = KittyKeyboardEncoder(output, scratch, policy)
    private val win32 = Win32KeyboardEncoder(output, scratch)

    @Volatile
    internal var policy: TerminalInputPolicy = policy
        set(value) {
            field = value
            legacy.policy = value
            kitty.policy = value
        }

    /**
     * Encodes a keyboard event into a sequence of bytes written to the output stream.
     *
     * Text-only commits bypass physical-key transformations unless Kitty report-all mode
     * requires an enhanced report. Other events use [KittyKeyboardEncoder] when progressive
     * flags select it. Negotiated Win32 input uses console records for supported keys,
     * and [LegacyKeyboardEncoder] handles the remaining events.
     *
     * @param event the keyboard event containing the key, modifiers, and optional codepoint.
     * @param modeBits the active terminal modes pack representing current DEC/ANSI and Kitty mode state.
     * @param win32Input whether the host has requested Win32 keyboard records.
     */
    fun encode(
        event: TerminalKeyEvent,
        modeBits: Long,
        win32Input: Boolean = false,
    ) {
        encodeEvent(event, modeBits, win32Input, trackPress = false)
    }

    fun encodePress(
        event: TerminalKeyEvent,
        modeBits: Long,
        win32Input: Boolean,
    ): TerminalKeyReportEncoder.KeyReport? = encodeEvent(event, modeBits, win32Input, trackPress = true)

    private fun encodeEvent(
        event: TerminalKeyEvent,
        modeBits: Long,
        win32Input: Boolean,
        trackPress: Boolean,
    ): TerminalKeyReportEncoder.KeyReport? {
        val kittyFlags = TerminalInputState.kittyKeyboardFlags(modeBits)
        val useKittyEncoding = kittyFlags and KITTY_ENCODING_FLAGS != 0
        if (win32Input && !useKittyEncoding) {
            val virtualKey = win32.encode(event)
            if (virtualKey != NO_WIN32_VIRTUAL_KEY) {
                return if (trackPress) TerminalKeyReportEncoder.KeyReport { win32.encodePhase(it, event, virtualKey) } else null
            }
        }
        if (
            event.type == TerminalKeyEventType.RELEASE &&
            (kittyFlags and KittyKeyboardProgressiveFlag.REPORT_EVENT_TYPES) == 0
        ) {
            return null
        }
        if (
            event.codepoint == TerminalKeyEvent.TEXT_ONLY_CODEPOINT &&
            (kittyFlags and KittyKeyboardProgressiveFlag.REPORT_ALL_KEYS_AS_ESCAPE_CODES) == 0
        ) {
            if (event.type == TerminalKeyEventType.RELEASE) return null
            val text = checkNotNull(event.associatedText)
            var index = 0
            while (index < text.length) {
                val codepoint = text.codePointAt(index)
                CsiWriter.writeUtf8Codepoint(scratch, output, codepoint)
                index += Character.charCount(codepoint)
            }
            return null
        }
        if (useKittyEncoding) {
            if (kitty.encode(event, kittyFlags, modeBits) && trackPress) {
                return TerminalKeyReportEncoder.KeyReport { kitty.encode(it, kittyFlags, modeBits, reportedPress = true) }
            }
        } else {
            legacy.encode(event, modeBits)
        }
        return null
    }

    private companion object {
        // Alternate keys and associated text only add fields to reports selected by these flags.
        const val KITTY_ENCODING_FLAGS =
            KittyKeyboardProgressiveFlag.DISAMBIGUATE_ESCAPE_CODES or
                KittyKeyboardProgressiveFlag.REPORT_EVENT_TYPES or
                KittyKeyboardProgressiveFlag.REPORT_ALL_KEYS_AS_ESCAPE_CODES
    }
}
