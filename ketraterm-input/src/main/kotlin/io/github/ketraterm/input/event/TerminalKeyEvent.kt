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
package io.github.ketraterm.input.event

/**
 * One keyboard event accepted by the terminal input encoder.
 *
 * Exactly one of [key] or [codepoint] must be provided. Non-printable keys use
 * [key]; printable keys use a Unicode scalar [codepoint]. Text without key identity
 * uses [TEXT_ONLY_CODEPOINT] together with non-empty [associatedText].
 *
 * @property key named key, or null when the event supplies a Unicode codepoint instead.
 * @property codepoint Unicode scalar value for a printable key, [TEXT_ONLY_CODEPOINT]
 * for a text-only commit, or
 * [NO_CODEPOINT] when this is a non-printable key.
 * @property unshiftedCodepoint unshifted Unicode scalar identifying the
 * text-producing key for protocols that distinguish keys from text, or [NO_CODEPOINT] when
 * the input source cannot provide that identity. This may differ from
 * [codepoint], such as `a` for a Shift+A event that produces `A`.
 * @property shiftedCodepoint shifted current-layout key scalar for Kitty
 * alternate-key reporting, or [NO_CODEPOINT] when unknown.
 * @property baseLayoutCodepoint standard PC-101 base-layout key scalar for
 * Kitty alternate-key reporting, or [NO_CODEPOINT] when unknown.
 * @property associatedText host-owned committed text for a text-only event, or optional
 * text produced by a printable key. A keypad decimal press or repeat can supply one
 * printable BMP character to preserve its layout-specific separator.
 * @property modifiers active keyboard modifiers using [TerminalModifiers] bits.
 * @property type physical lifecycle phase as reported by the host adapter.
 */
public data class TerminalKeyEvent(
    val key: TerminalKey? = null,
    val codepoint: Int = NO_CODEPOINT,
    val unshiftedCodepoint: Int = NO_CODEPOINT,
    val shiftedCodepoint: Int = NO_CODEPOINT,
    val baseLayoutCodepoint: Int = NO_CODEPOINT,
    val associatedText: String? = null,
    val modifiers: Int = TerminalModifiers.NONE,
    val type: TerminalKeyEventType = TerminalKeyEventType.PRESS,
) : TerminalInputEvent {
    init {
        require(TerminalModifiers.isValid(modifiers)) {
            "invalid modifier bitmask: $modifiers"
        }

        val hasKey = key != null
        val hasCodepoint = codepoint != NO_CODEPOINT
        val isTextOnly = codepoint == TEXT_ONLY_CODEPOINT

        require(hasKey xor hasCodepoint) {
            "TerminalKeyEvent must contain exactly one of key or codepoint"
        }

        require(
            !hasKey ||
                (
                    unshiftedCodepoint == NO_CODEPOINT &&
                        shiftedCodepoint == NO_CODEPOINT &&
                        baseLayoutCodepoint == NO_CODEPOINT
                ),
        ) {
            "Kitty key scalar metadata is valid only for printable input"
        }

        if (hasCodepoint) {
            if (isTextOnly) {
                require(associatedText != null) { "text-only input requires associatedText" }
                require(unshiftedCodepoint == NO_CODEPOINT && shiftedCodepoint == NO_CODEPOINT && baseLayoutCodepoint == NO_CODEPOINT) {
                    "text-only input cannot carry Kitty key scalar metadata"
                }
            } else {
                require(isPrintableUnicodeScalar(codepoint)) {
                    "invalid Unicode scalar: $codepoint"
                }
            }
            if (!isTextOnly && unshiftedCodepoint != NO_CODEPOINT) {
                require(isPrintableUnicodeScalar(unshiftedCodepoint)) {
                    "invalid unshifted Unicode scalar: $unshiftedCodepoint"
                }
            }
            if (!isTextOnly && shiftedCodepoint != NO_CODEPOINT) {
                require(TerminalModifiers.hasShift(modifiers)) {
                    "shiftedCodepoint requires the Shift modifier"
                }
                require(isPrintableUnicodeScalar(shiftedCodepoint)) {
                    "invalid shifted Unicode scalar: $shiftedCodepoint"
                }
            }
            if (!isTextOnly && baseLayoutCodepoint != NO_CODEPOINT) {
                require(isPrintableUnicodeScalar(baseLayoutCodepoint)) {
                    "invalid base-layout Unicode scalar: $baseLayoutCodepoint"
                }
            }
        }
        if (associatedText != null) {
            if (hasKey) {
                require(key == TerminalKey.NUMPAD_DECIMAL && type != TerminalKeyEventType.RELEASE && associatedText.length == 1) {
                    "named keys allow associated text only for a keypad decimal press or repeat with one BMP character"
                }
            }
            requireAssociatedText(associatedText)
        }
    }

    /**
     * Factory methods and sentinel values for [TerminalKeyEvent].
     */
    public companion object {
        /** Sentinel used when a key event does not carry a printable codepoint. */
        public const val NO_CODEPOINT: Int = -1

        /** Kitty key code used when text has no known physical key identity. */
        public const val TEXT_ONLY_CODEPOINT: Int = 0

        /**
         * Creates a non-printable key event.
         *
         * @param key non-printable terminal key.
         * @param modifiers active keyboard modifiers.
         * @param type physical lifecycle phase reported by the host.
         * @return a new [TerminalKeyEvent] instance.
         */
        @JvmStatic
        @JvmOverloads
        public fun key(
            key: TerminalKey,
            modifiers: Int = TerminalModifiers.NONE,
            type: TerminalKeyEventType = TerminalKeyEventType.PRESS,
        ): TerminalKeyEvent =
            TerminalKeyEvent(
                key = key,
                modifiers = modifiers,
                type = type,
            )

        /**
         * Creates a printable Unicode scalar key event.
         *
         * @param codepoint Unicode scalar value to encode.
         * @param modifiers active keyboard modifiers.
         * @param unshiftedCodepoint unshifted Unicode scalar identifying the
         * text-producing key for protocols that distinguish keys from text. Defaults
         * to [NO_CODEPOINT] when the input source cannot provide that identity.
         * @param shiftedCodepoint shifted current-layout key scalar for Kitty
         * alternate-key reporting.
         * @param baseLayoutCodepoint standard PC-101 base-layout key scalar for
         * Kitty alternate-key reporting.
         * @param associatedText text produced by this key for Kitty
         * associated-text reporting.
         * @param type physical lifecycle phase reported by the host.
         * @return a new [TerminalKeyEvent] instance.
         */
        @JvmStatic
        @JvmOverloads
        public fun codepoint(
            codepoint: Int,
            modifiers: Int = TerminalModifiers.NONE,
            unshiftedCodepoint: Int = NO_CODEPOINT,
            shiftedCodepoint: Int = NO_CODEPOINT,
            baseLayoutCodepoint: Int = NO_CODEPOINT,
            associatedText: String? = null,
            type: TerminalKeyEventType = TerminalKeyEventType.PRESS,
        ): TerminalKeyEvent =
            TerminalKeyEvent(
                codepoint = codepoint,
                unshiftedCodepoint = unshiftedCodepoint,
                shiftedCodepoint = shiftedCodepoint,
                baseLayoutCodepoint = baseLayoutCodepoint,
                associatedText = associatedText,
                modifiers = modifiers,
                type = type,
            )

        /**
         * Creates a committed text event with no known physical key identity.
         *
         * In legacy and Kitty text modes, press/repeat emits the validated text as UTF-8
         * without reapplying modifiers; release emits nothing. Kitty report-all mode
         * requires associated-text reporting to encode this event, otherwise it is suppressed.
         * This event is not a paste and does not receive bracketed-paste framing.
         *
         * @param associatedText text produced by the host or IME.
         * @param modifiers active keyboard modifiers.
         * @param type physical lifecycle phase reported by the host.
         * @return a normalized text-only key event.
         */
        @JvmStatic
        @JvmOverloads
        public fun text(
            associatedText: String,
            modifiers: Int = TerminalModifiers.NONE,
            type: TerminalKeyEventType = TerminalKeyEventType.PRESS,
        ): TerminalKeyEvent =
            TerminalKeyEvent(
                codepoint = TEXT_ONLY_CODEPOINT,
                associatedText = associatedText,
                modifiers = modifiers,
                type = type,
            )

        private fun isPrintableUnicodeScalar(codepoint: Int): Boolean =
            codepoint in 0..0x10ffff &&
                codepoint !in 0xd800..0xdfff &&
                codepoint !in 0x00..0x1f &&
                codepoint != 0x7f

        private fun requireAssociatedText(text: String) {
            require(text.isNotEmpty()) { "associatedText must not be empty" }
            var index = 0
            while (index < text.length) {
                val codepoint = text.codePointAt(index)
                require(isPrintableUnicodeScalar(codepoint) && codepoint !in 0x80..0x9f) {
                    "invalid associated text scalar: $codepoint"
                }
                index += Character.charCount(codepoint)
            }
        }
    }
}
