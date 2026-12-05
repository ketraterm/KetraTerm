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
package io.github.ketraterm.input

import io.github.ketraterm.protocol.TerminalGlyphCommand
import io.github.ketraterm.protocol.host.TerminalHostOutput

/** Writes Glyph Protocol replies through the session's ordered host output. */
public object TerminalGlyphReply {
    public fun support(output: TerminalHostOutput) {
        frame(output, "s;fmt=glyf")
    }

    /** Writes a scalar or cluster coverage result, or the protocol reason a query could not be answered. */
    public fun query(
        output: TerminalHostOutput,
        command: TerminalGlyphCommand.Query,
        coverage: String,
        reason: String?,
    ) {
        frame(
            output,
            buildString {
                append('q')
                scalar(command.codePoint)
                command.grapheme?.let { append(";grapheme=").append(it) }
                if (reason == null) append(";status=").append(coverage) else append(";reason=").append(reason)
            },
        )
    }

    /** Writes a registration or clear completion when requested by the client. */
    public fun completion(
        output: TerminalHostOutput,
        verb: Char,
        codePoint: Int?,
        reason: String?,
    ) {
        frame(
            output,
            buildString {
                append(verb)
                scalar(codePoint)
                if (reason == null) append(";status=0") else append(";status=1;reason=").append(reason)
            },
        )
    }

    private fun StringBuilder.scalar(codePoint: Int?) {
        if (codePoint != null && codePoint >= 0) append(";cp=").append(codePoint.toString(16))
    }

    private fun frame(
        output: TerminalHostOutput,
        text: String,
    ) {
        output.writeAscii("\u001b_" + TerminalGlyphCommand.PREFIX + text + "\u001b\\")
    }
}
