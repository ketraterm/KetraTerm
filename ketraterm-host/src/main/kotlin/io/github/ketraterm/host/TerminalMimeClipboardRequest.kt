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
package io.github.ketraterm.host

/** Clipboard operations supplied to an embedding host once admitted by the session. */
public sealed interface TerminalMimeClipboardRequest {
    /** True for the platform primary selection and false for the ordinary clipboard. */
    public val primary: Boolean

    /** Current host permission. A provider must obtain consent for [TerminalClipboardPermission.PROMPT]. */
    public val permission: TerminalClipboardPermission

    /** Reads MIME representations. A sole `.` requests the available type names. */
    public data class Read(
        override val primary: Boolean,
        override val permission: TerminalClipboardPermission,
        val mimeTypes: List<String>,
        val maxBytes: Int,
    ) : TerminalMimeClipboardRequest {
        init {
            require(maxBytes >= 0)
        }
    }

    /**
     * Captures available representations from one clipboard snapshot after an explicit Paste action.
     * Return owned bytes up to [maxBytes] in total, omitting unavailable or oversized formats.
     * A user gesture supplies consent. The provider may still enforce an explicit host block.
     */
    public data class PasteSnapshot(
        override val primary: Boolean,
        val maxBytes: Int,
    ) : TerminalMimeClipboardRequest {
        override val permission: TerminalClipboardPermission get() = TerminalClipboardPermission.ALLOW

        init {
            require(maxBytes >= 0)
        }
    }

    /** Makes all supplied representations available in one clipboard operation. Treat the byte arrays as read-only. */
    public data class Write(
        override val primary: Boolean,
        override val permission: TerminalClipboardPermission,
        val representations: Map<String, ByteArray>,
    ) : TerminalMimeClipboardRequest
}

/** Result of a host MIME clipboard operation. The host grants ownership of read-result bytes to the session. */
public sealed interface TerminalMimeClipboardResult {
    /** The requested representations are available. Results may omit unavailable types. */
    public data class Data(
        val representations: Map<String, ByteArray>,
    ) : TerminalMimeClipboardResult

    /** The host made the complete transfer available in the requested clipboard. */
    public data object Written : TerminalMimeClipboardResult

    public data object Denied : TerminalMimeClipboardResult

    public data object Unavailable : TerminalMimeClipboardResult

    public data object Busy : TerminalMimeClipboardResult

    public data object TooLarge : TerminalMimeClipboardResult

    public data object Failed : TerminalMimeClipboardResult
}
