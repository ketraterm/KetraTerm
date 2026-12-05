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

import io.github.ketraterm.input.event.TerminalKey
import io.github.ketraterm.input.event.TerminalKeyEvent
import io.github.ketraterm.input.event.TerminalKeyEventType
import io.github.ketraterm.input.event.TerminalModifiers
import io.github.ketraterm.input.impl.InputScratchBuffer
import io.github.ketraterm.protocol.host.TerminalHostOutput

internal const val NO_WIN32_VIRTUAL_KEY = -1

/** Encodes console key records when ConPTY requests Win32 input mode. */
internal class Win32KeyboardEncoder(
    private val output: TerminalHostOutput,
    private val scratch: InputScratchBuffer,
) {
    /** Returns the virtual key actually written, or [NO_WIN32_VIRTUAL_KEY] for fallback. */
    fun encode(event: TerminalKeyEvent): Int {
        val key = event.key
        val modifiers = event.modifiers
        val representable =
            if (key == TerminalKey.LEFT_SUPER ||
                key == TerminalKey.RIGHT_SUPER
            ) {
                MODIFIERS or TerminalModifiers.SUPER
            } else {
                MODIFIERS
            }
        if (modifiers and representable.inv() != 0) return NO_WIN32_VIRTUAL_KEY

        val identity = printableIdentity(event)
        if (key == null &&
            event.unshiftedCodepoint == TerminalKeyEvent.NO_CODEPOINT &&
            TerminalModifiers.hasCtrl(modifiers) &&
            textVirtualKey(identity) == VK_PACKET &&
            legacyControlCodeFor(identity) >= 0
        ) {
            // A logical control chord with no Windows virtual key can still use its C0/DEL encoding.
            return NO_WIN32_VIRTUAL_KEY
        }
        return encodeRecord(event, identity)
    }

    fun encodePhase(
        event: TerminalKeyEvent,
        press: TerminalKeyEvent,
        virtualKey: Int,
    ) {
        encodeRecord(event, printableIdentity(press), virtualKey)
    }

    private fun printableIdentity(event: TerminalKeyEvent): Int =
        when {
            event.unshiftedCodepoint != TerminalKeyEvent.NO_CODEPOINT -> event.unshiftedCodepoint
            TerminalModifiers.hasCtrl(event.modifiers) || event.codepoint == ' '.code -> event.codepoint
            else -> TerminalKeyEvent.NO_CODEPOINT
        }

    private fun encodeRecord(
        event: TerminalKeyEvent,
        identity: Int,
        originalVirtualKey: Int = NO_WIN32_VIRTUAL_KEY,
    ): Int {
        val key = event.key
        val modifiers = event.modifiers
        val isDown = event.type != TerminalKeyEventType.RELEASE
        val flags = controlKeyState(modifiers, if (isDown) key else null)
        if (key != null) {
            val record = KEYS[key.ordinal] ?: return NO_WIN32_VIRTUAL_KEY
            val character =
                when {
                    event.associatedText != null -> event.associatedText[0].code
                    key == TerminalKey.NUMPAD_DECIMAL && !isDown -> 0
                    else -> record.character
                }
            writeRecord(record.virtualKey, record.scanCode, character, isDown, flags or record.flags)
            return record.virtualKey
        }

        val codepoint = event.codepoint
        if (codepoint == TerminalKeyEvent.TEXT_ONLY_CODEPOINT) return NO_WIN32_VIRTUAL_KEY
        val ctrl = TerminalModifiers.hasCtrl(modifiers)
        val virtualKey = if (originalVirtualKey == NO_WIN32_VIRTUAL_KEY) textVirtualKey(identity) else originalVirtualKey
        val character =
            when {
                !ctrl -> codepoint
                // Preserve console control characters such as ETX for Ctrl+C.
                virtualKey in 'A'.code..'Z'.code -> virtualKey - 'A'.code + 1
                // Digits and Space carry their virtual key without a VT control alias.
                virtualKey != VK_PACKET -> 0
                // OEM virtual keys vary by layout. A packet carries the logical key and Ctrl.
                else -> identity
            }
        if (character <= 0xffff) {
            writeRecord(virtualKey, if (virtualKey == VK_SPACE) SPACE_SCAN else 0, character, isDown, flags)
            return virtualKey
        } else {
            // Console records have one UTF-16 code unit. Encode the pair in one write.
            scratch.clear()
            appendRecord(VK_PACKET, 0, Character.highSurrogate(character).code, isDown, flags)
            appendRecord(VK_PACKET, 0, Character.lowSurrogate(character).code, isDown, flags)
            scratch.writeTo(output)
        }
        return VK_PACKET
    }

    private fun controlKeyState(
        modifiers: Int,
        key: TerminalKey?,
    ): Int {
        var flags = 0
        // Normalized Alt and Ctrl are unsided. Right modifier events themselves carry a side.
        if (TerminalModifiers.hasAlt(modifiers)) flags = flags or if (key == TerminalKey.RIGHT_ALT) RIGHT_ALT else LEFT_ALT
        if (TerminalModifiers.hasCtrl(modifiers)) flags = flags or if (key == TerminalKey.RIGHT_CONTROL) RIGHT_CTRL else LEFT_CTRL
        if (TerminalModifiers.hasShift(modifiers)) flags = flags or 0x10
        if (TerminalModifiers.hasNumLock(modifiers)) flags = flags or 0x20
        if (TerminalModifiers.hasCapsLock(modifiers)) flags = flags or 0x80
        return flags
    }

    private fun writeRecord(
        virtualKey: Int,
        scanCode: Int,
        character: Int,
        isDown: Boolean,
        flags: Int,
    ) {
        scratch.clear()
        appendRecord(virtualKey, scanCode, character, isDown, flags)
        scratch.writeTo(output)
    }

    private fun appendRecord(
        virtualKey: Int,
        scanCode: Int,
        character: Int,
        isDown: Boolean,
        flags: Int,
    ) {
        scratch.appendAscii("\u001b[")
        scratch.appendDecimal(virtualKey)
        scratch.appendByte(';'.code)
        scratch.appendDecimal(scanCode)
        scratch.appendByte(';'.code)
        scratch.appendDecimal(character)
        scratch.appendAscii(if (isDown) ";1;" else ";0;")
        scratch.appendDecimal(flags)
        scratch.appendAscii(";1_")
    }

    private data class Key(
        val virtualKey: Int,
        val scanCode: Int = 0,
        val character: Int = 0,
        val flags: Int = 0,
    )

    private companion object {
        const val MODIFIERS =
            TerminalModifiers.SHIFT or TerminalModifiers.ALT or TerminalModifiers.CTRL or
                TerminalModifiers.CAPS_LOCK or TerminalModifiers.NUM_LOCK

        const val RIGHT_ALT = 0x01
        const val LEFT_ALT = 0x02
        const val RIGHT_CTRL = 0x04
        const val LEFT_CTRL = 0x08
        const val ENHANCED = 0x100

        const val VK_SPACE = 0x20
        const val SPACE_SCAN = 0x39
        const val VK_PACKET = 0xe7

        fun textVirtualKey(codepoint: Int): Int =
            when (codepoint) {
                in 'a'.code..'z'.code -> codepoint - 'a'.code + 'A'.code
                in 'A'.code..'Z'.code, in '0'.code..'9'.code, ' '.code -> codepoint
                else -> VK_PACKET
            }

        val KEYS =
            arrayOfNulls<Key>(TerminalKey.entries.size).apply {
                fun set(
                    key: TerminalKey,
                    record: Key,
                ) {
                    this[key.ordinal] = record
                }

                fun navigation(
                    key: TerminalKey,
                    keypad: TerminalKey,
                    virtualKey: Int,
                ) {
                    set(key, Key(virtualKey, flags = ENHANCED))
                    set(keypad, Key(virtualKey))
                }

                navigation(TerminalKey.PAGE_UP, TerminalKey.NUMPAD_PAGE_UP, 0x21)
                navigation(TerminalKey.PAGE_DOWN, TerminalKey.NUMPAD_PAGE_DOWN, 0x22)
                navigation(TerminalKey.END, TerminalKey.NUMPAD_END, 0x23)
                navigation(TerminalKey.HOME, TerminalKey.NUMPAD_HOME, 0x24)
                navigation(TerminalKey.LEFT, TerminalKey.NUMPAD_LEFT, 0x25)
                navigation(TerminalKey.UP, TerminalKey.NUMPAD_UP, 0x26)
                navigation(TerminalKey.RIGHT, TerminalKey.NUMPAD_RIGHT, 0x27)
                navigation(TerminalKey.DOWN, TerminalKey.NUMPAD_DOWN, 0x28)
                navigation(TerminalKey.INSERT, TerminalKey.NUMPAD_INSERT, 0x2d)
                navigation(TerminalKey.DELETE, TerminalKey.NUMPAD_DELETE, 0x2e)

                set(TerminalKey.BACKSPACE, Key(0x08, character = 0x08))
                set(TerminalKey.TAB, Key(0x09, character = 0x09))
                set(TerminalKey.ENTER, Key(0x0d, scanCode = 0x1c, character = 0x0d))
                set(TerminalKey.ESCAPE, Key(0x1b, scanCode = 0x01, character = 0x1b))
                set(TerminalKey.LEFT_SHIFT, Key(0x10, scanCode = 0x2a))
                set(TerminalKey.RIGHT_SHIFT, Key(0x10, scanCode = 0x36))
                set(TerminalKey.LEFT_CONTROL, Key(0x11))
                set(TerminalKey.RIGHT_CONTROL, Key(0x11, flags = ENHANCED))
                set(TerminalKey.LEFT_ALT, Key(0x12))
                set(TerminalKey.RIGHT_ALT, Key(0x12, flags = ENHANCED))
                set(TerminalKey.PAUSE, Key(0x13))
                set(TerminalKey.CAPS_LOCK, Key(0x14))
                set(TerminalKey.PRINT_SCREEN, Key(0x2c, flags = ENHANCED))
                set(TerminalKey.LEFT_SUPER, Key(0x5b, flags = ENHANCED))
                set(TerminalKey.RIGHT_SUPER, Key(0x5c, flags = ENHANCED))
                set(TerminalKey.MENU, Key(0x5d, flags = ENHANCED))
                set(TerminalKey.NUM_LOCK, Key(0x90, flags = ENHANCED))
                set(TerminalKey.SCROLL_LOCK, Key(0x91))
                set(TerminalKey.VOLUME_MUTE, Key(0xad, flags = ENHANCED))
                set(TerminalKey.VOLUME_DOWN, Key(0xae, flags = ENHANCED))
                set(TerminalKey.VOLUME_UP, Key(0xaf, flags = ENHANCED))
                set(TerminalKey.MEDIA_TRACK_NEXT, Key(0xb0, flags = ENHANCED))
                set(TerminalKey.MEDIA_TRACK_PREVIOUS, Key(0xb1, flags = ENHANCED))
                set(TerminalKey.MEDIA_STOP, Key(0xb2, flags = ENHANCED))
                set(TerminalKey.MEDIA_PLAY_PAUSE, Key(0xb3, flags = ENHANCED))

                set(TerminalKey.NUMPAD_BEGIN, Key(0x0c))
                set(TerminalKey.NUMPAD_ENTER, Key(0x0d, scanCode = 0x1c, character = 0x0d, flags = ENHANCED))
                set(TerminalKey.NUMPAD_MULTIPLY, Key(0x6a, character = '*'.code))
                set(TerminalKey.NUMPAD_ADD, Key(0x6b, character = '+'.code))
                set(TerminalKey.NUMPAD_SEPARATOR, Key(0x6c, character = ','.code))
                set(TerminalKey.NUMPAD_COMMA, Key(0x6c, character = ','.code))
                set(TerminalKey.NUMPAD_SUBTRACT, Key(0x6d, character = '-'.code))
                set(TerminalKey.NUMPAD_DECIMAL, Key(0x6e, character = '.'.code))
                set(TerminalKey.NUMPAD_DIVIDE, Key(0x6f, character = '/'.code, flags = ENHANCED))

                for (index in 0..9) {
                    set(
                        TerminalKey.entries[TerminalKey.NUMPAD_0.ordinal + index],
                        Key(
                            0x60 + index,
                            character =
                                '0'.code + index,
                        ),
                    )
                }
                for (index in 0..23) set(TerminalKey.entries[TerminalKey.F1.ordinal + index], Key(0x70 + index))
            }
    }
}
