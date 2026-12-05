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
package io.github.ketraterm.ui.swing.input

import io.github.ketraterm.input.event.TerminalKey
import io.github.ketraterm.input.event.TerminalKeyEvent
import io.github.ketraterm.input.event.TerminalKeyEventType
import io.github.ketraterm.input.event.TerminalModifiers
import java.awt.Toolkit
import java.awt.event.KeyEvent

/**
 * Maps AWT keyboard events to terminal input events.
 *
 * Printable text is emitted from `KEY_TYPED` events. Navigation, function, and
 * supported control/meta shortcuts are emitted from `KEY_PRESSED` events.
 * For the physical-key subset that AWT exposes, repeated `KEY_PRESSED` events
 * and matching `KEY_RELEASED` events preserve the host-observed lifecycle.
 * Numeric keypad keys are emitted from `KEY_PRESSED` so application-keypad mode
 * can be applied by the input encoder; their follow-up `KEY_TYPED` event is
 * suppressed to avoid emitting the normal-mode character twice.
 *
 * @param numLockState current platform Num Lock state, sampled only for numeric
 * keypad events. Unsupported queries disable sampling for this mapper; no lock
 * state is inferred from a key code or a typed character.
 */
internal class SwingKeyMapper(
    private val numLockState: () -> Boolean = { Toolkit.getDefaultToolkit().getLockingKeyState(KeyEvent.VK_NUM_LOCK) },
) {
    private var pendingHighSurrogate: Char = NO_PENDING_SURROGATE
    private var pendingHighSurrogateModifiers: Int = TerminalModifiers.NONE
    private var suppressNextKeypadTyped: Boolean = false
    private var pendingShortcutModifiers: Int = TerminalModifiers.NONE
    private var numLockQueryAvailable: Boolean = true
    private val pressedPhysicalKeys = BooleanArray(TerminalKey.entries.size * KEY_LOCATION_COUNT)
    private val pressedShortcuts = mutableSetOf<Int>()

    /** Discards keyboard state when physical release events may have been lost. */
    fun resetInput() {
        pressedPhysicalKeys.fill(false)
        pressedShortcuts.clear()
        pendingHighSurrogate = NO_PENDING_SURROGATE
        pendingHighSurrogateModifiers = TerminalModifiers.NONE
        suppressNextKeypadTyped = false
        pendingShortcutModifiers = TerminalModifiers.NONE
    }

    /**
     * Converts a `KEY_PRESSED` event to terminal input when the event should
     * not be handled by the later `KEY_TYPED` event.
     *
     * @param event Swing key event.
     * @return terminal key event, or `null` when input should come from
     * `KEY_TYPED`.
     */
    fun keyPressed(event: KeyEvent): TerminalKeyEvent? {
        pendingShortcutModifiers = TerminalModifiers.NONE
        val modifiers = modifiers(event)
        val key = terminalKey(event)
        if (key != null) {
            suppressNextKeypadTyped = isPrintableKeypadKey(key)
            return TerminalKeyEvent.key(key, keypadModifiers(key, modifiers), pressedType(event, key))
        }

        suppressNextKeypadTyped = false
        val shortcutModifiers = modifiers and SHORTCUT_MODIFIERS
        if (shortcutModifiers == TerminalModifiers.NONE) return null

        val keyCode = shortcutKeyCode(event)
        val codepoint = shortcutCodepoint(keyCode) ?: return null
        pendingShortcutModifiers = shortcutModifiers
        val type =
            if (pressedShortcuts.add(
                    shortcutIdentity(keyCode, event.keyLocation),
                )
            ) {
                TerminalKeyEventType.PRESS
            } else {
                TerminalKeyEventType.REPEAT
            }
        return TerminalKeyEvent.codepoint(codepoint, modifiers, unshiftedCodepoint = codepoint, type = type)
    }

    /**
     * Converts a `KEY_RELEASED` event for a previously reported physical key.
     *
     * Text produced through `KEY_TYPED` has no corresponding physical release.
     *
     * @param event Swing key event.
     * @return matching release event, or `null` when no physical press was
     * reported to the terminal.
     */
    fun keyReleased(event: KeyEvent): TerminalKeyEvent? {
        val key = terminalKey(event)
        if (key != null) {
            if (!releasePhysicalKey(event, key)) return null
            return TerminalKeyEvent.key(key, keypadModifiers(key, modifiers(event)), TerminalKeyEventType.RELEASE)
        }

        val keyCode = shortcutKeyCode(event)
        val codepoint = shortcutCodepoint(keyCode) ?: return null
        if (!pressedShortcuts.remove(shortcutIdentity(keyCode, event.keyLocation))) return null
        return TerminalKeyEvent.codepoint(
            codepoint,
            modifiers(event),
            unshiftedCodepoint = codepoint,
            type = TerminalKeyEventType.RELEASE,
        )
    }

    /**
     * Converts a `KEY_TYPED` event to printable terminal input.
     *
     * @param event Swing key event.
     * @return printable terminal key event, or `null` for control and undefined
     * characters.
     */
    fun keyTyped(event: KeyEvent): TerminalKeyEvent? {
        val shortcutModifiers = pendingShortcutModifiers
        pendingShortcutModifiers = TerminalModifiers.NONE
        val char = event.keyChar
        if (char == KeyEvent.CHAR_UNDEFINED) return null

        val eventModifiers = modifiers(event)
        if (shortcutModifiers != TerminalModifiers.NONE && eventModifiers and SHORTCUT_MODIFIERS == shortcutModifiers) {
            pendingHighSurrogate = NO_PENDING_SURROGATE
            pendingHighSurrogateModifiers = TerminalModifiers.NONE
            return null
        }
        val codepoint = typedCodepoint(char, eventModifiers) ?: return null
        if (suppressNextKeypadTyped) {
            suppressNextKeypadTyped = false
            pendingHighSurrogate = NO_PENDING_SURROGATE
            pendingHighSurrogateModifiers = TerminalModifiers.NONE
            return null
        }
        if (codepoint in 0x00..0x1f || codepoint == 0x7f) return null
        return TerminalKeyEvent.codepoint(codepoint, eventModifiersFor(codepoint, eventModifiers))
    }

    private fun typedCodepoint(
        char: Char,
        eventModifiers: Int,
    ): Int? {
        if (char.isHighSurrogate()) {
            pendingHighSurrogate = char
            pendingHighSurrogateModifiers = eventModifiers
            return null
        }

        if (char.isLowSurrogate()) {
            val high = pendingHighSurrogate
            if (high == NO_PENDING_SURROGATE) return null

            pendingHighSurrogate = NO_PENDING_SURROGATE
            return Character.toCodePoint(high, char)
        }

        pendingHighSurrogate = NO_PENDING_SURROGATE
        return char.code
    }

    private fun eventModifiersFor(
        codepoint: Int,
        currentModifiers: Int,
    ): Int {
        if (codepoint <= 0xFFFF) return currentModifiers

        val modifiers = pendingHighSurrogateModifiers
        pendingHighSurrogateModifiers = TerminalModifiers.NONE
        return modifiers
    }

    private fun keypadModifiers(
        key: TerminalKey,
        modifiers: Int,
    ): Int {
        if (!numLockQueryAvailable || key.ordinal !in TerminalKey.NUMPAD_SPACE.ordinal..TerminalKey.NUMPAD_9.ordinal) return modifiers
        return try {
            if (numLockState()) modifiers or TerminalModifiers.NUM_LOCK else modifiers
        } catch (_: UnsupportedOperationException) {
            // HeadlessException also extends UnsupportedOperationException. Capability
            // failure is stable for this toolkit; avoid throwing again on every key.
            numLockQueryAvailable = false
            modifiers
        }
    }

    private fun modifiers(event: KeyEvent): Int {
        var modifiers = TerminalModifiers.NONE
        if (event.isShiftDown) modifiers = modifiers or TerminalModifiers.SHIFT
        if (event.isMetaDown) modifiers = modifiers or TerminalModifiers.SUPER

        if (event.isAltGraphDown) {
            // AltGr is active. On Windows/Linux, this sets isControlDown and isAltDown.
            // We do not map these to terminal modifiers.
        } else {
            if (event.isAltDown) modifiers = modifiers or TerminalModifiers.ALT
            if (event.isControlDown) modifiers = modifiers or TerminalModifiers.CTRL
        }
        return modifiers
    }

    private fun terminalKey(event: KeyEvent): TerminalKey? {
        if (event.keyLocation == KeyEvent.KEY_LOCATION_NUMPAD) {
            keypadNavigationKey(event.keyCode)?.let { return it }
        }
        return terminalKey(event.keyCode, event.keyLocation)
    }

    private fun terminalKey(
        keyCode: Int,
        keyLocation: Int,
    ): TerminalKey? =
        when (keyCode) {
            KeyEvent.VK_KP_UP -> TerminalKey.NUMPAD_UP
            KeyEvent.VK_KP_DOWN -> TerminalKey.NUMPAD_DOWN
            KeyEvent.VK_KP_LEFT -> TerminalKey.NUMPAD_LEFT
            KeyEvent.VK_KP_RIGHT -> TerminalKey.NUMPAD_RIGHT
            KeyEvent.VK_UP -> TerminalKey.UP
            KeyEvent.VK_DOWN -> TerminalKey.DOWN
            KeyEvent.VK_LEFT -> TerminalKey.LEFT
            KeyEvent.VK_RIGHT -> TerminalKey.RIGHT
            KeyEvent.VK_HOME -> TerminalKey.HOME
            KeyEvent.VK_END -> TerminalKey.END
            KeyEvent.VK_PAGE_UP -> TerminalKey.PAGE_UP
            KeyEvent.VK_PAGE_DOWN -> TerminalKey.PAGE_DOWN
            KeyEvent.VK_INSERT -> TerminalKey.INSERT
            KeyEvent.VK_DELETE -> TerminalKey.DELETE
            KeyEvent.VK_BACK_SPACE -> TerminalKey.BACKSPACE
            KeyEvent.VK_ENTER -> TerminalKey.ENTER
            KeyEvent.VK_TAB -> TerminalKey.TAB
            KeyEvent.VK_ESCAPE -> TerminalKey.ESCAPE
            KeyEvent.VK_F1 -> TerminalKey.F1
            KeyEvent.VK_F2 -> TerminalKey.F2
            KeyEvent.VK_F3 -> TerminalKey.F3
            KeyEvent.VK_F4 -> TerminalKey.F4
            KeyEvent.VK_F5 -> TerminalKey.F5
            KeyEvent.VK_F6 -> TerminalKey.F6
            KeyEvent.VK_F7 -> TerminalKey.F7
            KeyEvent.VK_F8 -> TerminalKey.F8
            KeyEvent.VK_F9 -> TerminalKey.F9
            KeyEvent.VK_F10 -> TerminalKey.F10
            KeyEvent.VK_F11 -> TerminalKey.F11
            KeyEvent.VK_F12 -> TerminalKey.F12
            KeyEvent.VK_CAPS_LOCK -> TerminalKey.CAPS_LOCK
            KeyEvent.VK_SCROLL_LOCK -> TerminalKey.SCROLL_LOCK
            KeyEvent.VK_NUM_LOCK -> TerminalKey.NUM_LOCK
            KeyEvent.VK_PRINTSCREEN -> TerminalKey.PRINT_SCREEN
            KeyEvent.VK_PAUSE -> TerminalKey.PAUSE
            KeyEvent.VK_CONTEXT_MENU -> TerminalKey.MENU
            KeyEvent.VK_SHIFT -> modifierKey(keyLocation, TerminalKey.LEFT_SHIFT, TerminalKey.RIGHT_SHIFT)
            KeyEvent.VK_CONTROL -> modifierKey(keyLocation, TerminalKey.LEFT_CONTROL, TerminalKey.RIGHT_CONTROL)
            KeyEvent.VK_ALT -> modifierKey(keyLocation, TerminalKey.LEFT_ALT, TerminalKey.RIGHT_ALT)
            KeyEvent.VK_META -> modifierKey(keyLocation, TerminalKey.LEFT_META, TerminalKey.RIGHT_META)
            KeyEvent.VK_WINDOWS -> modifierKey(keyLocation, TerminalKey.LEFT_SUPER, TerminalKey.RIGHT_SUPER)
            KeyEvent.VK_NUMPAD0 -> TerminalKey.NUMPAD_0
            KeyEvent.VK_NUMPAD1 -> TerminalKey.NUMPAD_1
            KeyEvent.VK_NUMPAD2 -> TerminalKey.NUMPAD_2
            KeyEvent.VK_NUMPAD3 -> TerminalKey.NUMPAD_3
            KeyEvent.VK_NUMPAD4 -> TerminalKey.NUMPAD_4
            KeyEvent.VK_NUMPAD5 -> TerminalKey.NUMPAD_5
            KeyEvent.VK_NUMPAD6 -> TerminalKey.NUMPAD_6
            KeyEvent.VK_NUMPAD7 -> TerminalKey.NUMPAD_7
            KeyEvent.VK_NUMPAD8 -> TerminalKey.NUMPAD_8
            KeyEvent.VK_NUMPAD9 -> TerminalKey.NUMPAD_9
            KeyEvent.VK_DECIMAL -> TerminalKey.NUMPAD_DECIMAL
            KeyEvent.VK_SEPARATOR -> TerminalKey.NUMPAD_SEPARATOR
            KeyEvent.VK_DIVIDE -> TerminalKey.NUMPAD_DIVIDE
            KeyEvent.VK_MULTIPLY -> TerminalKey.NUMPAD_MULTIPLY
            KeyEvent.VK_SUBTRACT -> TerminalKey.NUMPAD_SUBTRACT
            KeyEvent.VK_ADD -> TerminalKey.NUMPAD_ADD
            else -> extendedFunctionKey(keyCode)
        }

    private fun keypadNavigationKey(keyCode: Int): TerminalKey? =
        when (keyCode) {
            KeyEvent.VK_ENTER -> TerminalKey.NUMPAD_ENTER
            KeyEvent.VK_LEFT -> TerminalKey.NUMPAD_LEFT
            KeyEvent.VK_RIGHT -> TerminalKey.NUMPAD_RIGHT
            KeyEvent.VK_UP -> TerminalKey.NUMPAD_UP
            KeyEvent.VK_DOWN -> TerminalKey.NUMPAD_DOWN
            KeyEvent.VK_PAGE_UP -> TerminalKey.NUMPAD_PAGE_UP
            KeyEvent.VK_PAGE_DOWN -> TerminalKey.NUMPAD_PAGE_DOWN
            KeyEvent.VK_HOME -> TerminalKey.NUMPAD_HOME
            KeyEvent.VK_END -> TerminalKey.NUMPAD_END
            KeyEvent.VK_INSERT -> TerminalKey.NUMPAD_INSERT
            KeyEvent.VK_DELETE -> TerminalKey.NUMPAD_DELETE
            KeyEvent.VK_CLEAR -> TerminalKey.NUMPAD_BEGIN
            KeyEvent.VK_COMMA -> TerminalKey.NUMPAD_COMMA
            else -> null
        }

    private fun modifierKey(
        keyLocation: Int,
        left: TerminalKey,
        right: TerminalKey,
    ): TerminalKey = if (keyLocation == KeyEvent.KEY_LOCATION_RIGHT) right else left

    private fun extendedFunctionKey(keyCode: Int): TerminalKey? =
        if (keyCode in KeyEvent.VK_F13..KeyEvent.VK_F24) {
            TerminalKey.entries[TerminalKey.F13.ordinal + keyCode - KeyEvent.VK_F13]
        } else {
            null
        }

    private fun isPrintableKeypadKey(key: TerminalKey): Boolean =
        when (key) {
            TerminalKey.NUMPAD_SPACE,
            TerminalKey.NUMPAD_TAB,
            TerminalKey.NUMPAD_DIVIDE,
            TerminalKey.NUMPAD_MULTIPLY,
            TerminalKey.NUMPAD_SUBTRACT,
            TerminalKey.NUMPAD_ADD,
            TerminalKey.NUMPAD_COMMA,
            TerminalKey.NUMPAD_SEPARATOR,
            TerminalKey.NUMPAD_EQUALS,
            TerminalKey.NUMPAD_BEGIN,
            TerminalKey.NUMPAD_DECIMAL,
            TerminalKey.NUMPAD_0,
            TerminalKey.NUMPAD_1,
            TerminalKey.NUMPAD_2,
            TerminalKey.NUMPAD_3,
            TerminalKey.NUMPAD_4,
            TerminalKey.NUMPAD_5,
            TerminalKey.NUMPAD_6,
            TerminalKey.NUMPAD_7,
            TerminalKey.NUMPAD_8,
            TerminalKey.NUMPAD_9,
            -> true

            else -> false
        }

    private fun shortcutKeyCode(event: KeyEvent): Int = if (event.keyCode == KeyEvent.VK_UNDEFINED) event.extendedKeyCode else event.keyCode

    private fun shortcutCodepoint(keyCode: Int): Int? {
        if (keyCode in KeyEvent.VK_A..KeyEvent.VK_Z) {
            return 'a'.code + keyCode - KeyEvent.VK_A
        }
        if (keyCode in KeyEvent.VK_0..KeyEvent.VK_9) {
            return '0'.code + keyCode - KeyEvent.VK_0
        }

        return when (keyCode) {
            KeyEvent.VK_SPACE -> ' '.code
            KeyEvent.VK_OPEN_BRACKET -> '['.code
            KeyEvent.VK_BACK_SLASH -> '\\'.code
            KeyEvent.VK_CLOSE_BRACKET -> ']'.code
            KeyEvent.VK_MINUS -> '-'.code
            KeyEvent.VK_SLASH -> '/'.code
            KeyEvent.VK_PERIOD -> '.'.code
            KeyEvent.VK_COMMA -> ','.code
            KeyEvent.VK_SEMICOLON -> ';'.code
            KeyEvent.VK_QUOTE -> '\''.code
            KeyEvent.VK_BACK_QUOTE -> '`'.code
            KeyEvent.VK_EQUALS -> '='.code
            KeyEvent.VK_AMPERSAND -> '&'.code
            KeyEvent.VK_ASTERISK -> '*'.code
            KeyEvent.VK_QUOTEDBL -> '"'.code
            KeyEvent.VK_LESS -> '<'.code
            KeyEvent.VK_GREATER -> '>'.code
            KeyEvent.VK_BRACELEFT -> '{'.code
            KeyEvent.VK_BRACERIGHT -> '}'.code
            KeyEvent.VK_AT -> '@'.code
            KeyEvent.VK_COLON -> ':'.code
            KeyEvent.VK_CIRCUMFLEX -> '^'.code
            KeyEvent.VK_DOLLAR -> '$'.code
            KeyEvent.VK_EURO_SIGN -> '€'.code
            KeyEvent.VK_EXCLAMATION_MARK -> '!'.code
            KeyEvent.VK_INVERTED_EXCLAMATION_MARK -> '¡'.code
            KeyEvent.VK_LEFT_PARENTHESIS -> '('.code
            KeyEvent.VK_NUMBER_SIGN -> '#'.code
            KeyEvent.VK_PLUS -> '+'.code
            KeyEvent.VK_RIGHT_PARENTHESIS -> ')'.code
            KeyEvent.VK_UNDERSCORE -> '_'.code
            else -> null
        }
    }

    private fun shortcutIdentity(
        keyCode: Int,
        keyLocation: Int,
    ): Int = keyCode * KEY_LOCATION_COUNT + keyLocation

    private fun pressedType(
        event: KeyEvent,
        key: TerminalKey,
    ): TerminalKeyEventType {
        val index = physicalKeyIndex(event, key)
        if (index == NO_PHYSICAL_KEY_INDEX) return TerminalKeyEventType.PRESS
        if (pressedPhysicalKeys[index]) return TerminalKeyEventType.REPEAT

        pressedPhysicalKeys[index] = true
        return TerminalKeyEventType.PRESS
    }

    private fun releasePhysicalKey(
        event: KeyEvent,
        key: TerminalKey,
    ): Boolean {
        val index = physicalKeyIndex(event, key)
        if (index == NO_PHYSICAL_KEY_INDEX || !pressedPhysicalKeys[index]) return false

        pressedPhysicalKeys[index] = false
        return true
    }

    private fun physicalKeyIndex(
        event: KeyEvent,
        key: TerminalKey,
    ): Int {
        val keyLocation = event.keyLocation
        if (keyLocation !in 0 until KEY_LOCATION_COUNT) {
            return NO_PHYSICAL_KEY_INDEX
        }
        return key.ordinal * KEY_LOCATION_COUNT + keyLocation
    }

    private companion object {
        private const val SHORTCUT_MODIFIERS = TerminalModifiers.CTRL or TerminalModifiers.META
        private const val NO_PENDING_SURROGATE: Char = '\u0000'
        private const val KEY_LOCATION_COUNT: Int = KeyEvent.KEY_LOCATION_NUMPAD + 1
        private const val NO_PHYSICAL_KEY_INDEX: Int = -1
    }
}
