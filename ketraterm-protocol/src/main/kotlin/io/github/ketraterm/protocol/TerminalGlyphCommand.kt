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
package io.github.ketraterm.protocol

/** Parsed Glyph Protocol command. A null registration placement marks invalid options. */
public sealed interface TerminalGlyphCommand {
    public data object Support : TerminalGlyphCommand

    /** Query for a scalar or optional cluster; malformed queries may retain an echoable scalar. */
    public data class Query(
        val codePoint: Int?,
        val grapheme: String?,
        val malformed: Boolean,
    ) : TerminalGlyphCommand

    /** Registration with encoded payload and normalized reply level (0, 1, or 2). */
    public data class Register(
        val codePoint: Int?,
        val format: String,
        val reply: Int,
        val placement: Placement?,
        val payload: String,
        val overflowed: Boolean,
    ) : TerminalGlyphCommand

    /** Clears a slot or the entire glossary when [codePoint] is null. A negative scalar is invalid. */
    public data class Clear(
        val codePoint: Int?,
        val reply: Int,
    ) : TerminalGlyphCommand

    /** Normalized placement for monochrome outlines. A zero advance denotes inferred bounds. */
    public data class Placement(
        val unitsPerEm: Int,
        val advance: Int,
        val lineHeight: Int,
        val yMin: Int,
        val width: Int,
        val size: Size,
        val horizontal: Align,
        val vertical: Align,
        val padTop: Float,
        val padRight: Float,
        val padBottom: Float,
        val padLeft: Float,
    )

    public enum class Size { HEIGHT, ADVANCE, CONTAIN, COVER, STRETCH }

    public enum class Align { START, CENTER, END, BASELINE }

    public companion object {
        public const val PREFIX: String = "25a1;"
        public const val FIRST_CODE_POINT: Int = 0x100000
        public const val SLOT_COUNT: Int = 1024
        public const val MAX_PAYLOAD_BYTES: Int = 32 * 1024
    }
}
