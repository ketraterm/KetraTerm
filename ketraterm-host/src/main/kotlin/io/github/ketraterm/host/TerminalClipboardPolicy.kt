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

/**
 * Permission policy for terminal-originated clipboard protocols such as OSC 52.
 *
 * This policy describes what would be permitted by an embedding host. The host
 * adapter never writes to a platform clipboard directly; it audits every
 * request and emits decoded write payloads only when the configured policy
 * permits the operation or requires a product-host write prompt. Valid read
 * requests pass to session execution; the product supplies consent and platform
 * clipboard access, while the session owns response ordering and lifetime.
 *
 * Permissions apply to all output in the session, including nested SSH and
 * multiplexer output. Process names and reported host metadata do not establish
 * the source of a clipboard request.
 *
 * @property writePermission write policy for the entire terminal session.
 * @property readPermission policy for clipboard read/query requests. This
 * defaults to deny because read responses can exfiltrate user clipboard data.
 * Queries must also pass the selection allowlist and [HostPolicy.terminalResponsePolicy].
 * @property maxDecodedBytes raw size limit for clipboard reads and text writes.
 * Session output storage also bounds the complete encoded reply.
 * @property maxMimeWriteBytes aggregate decoded size limit for OSC 5522 writes.
 */
public data class TerminalClipboardPolicy(
    val writePermission: TerminalClipboardPermission = TerminalClipboardPermission.DENY,
    val readPermission: TerminalClipboardPermission = TerminalClipboardPermission.DENY,
    val maxDecodedBytes: Int = DEFAULT_MAX_DECODED_BYTES,
    val maxMimeWriteBytes: Int = MAX_MIME_WRITE_BYTES,
) {
    // Preserve the published JVM constructor and copy signatures for text clipboard consumers.
    @PublishedApi
    internal constructor(
        writePermission: TerminalClipboardPermission = TerminalClipboardPermission.DENY,
        readPermission: TerminalClipboardPermission = TerminalClipboardPermission.DENY,
        maxDecodedBytes: Int = DEFAULT_MAX_DECODED_BYTES,
    ) : this(writePermission, readPermission, maxDecodedBytes, MAX_MIME_WRITE_BYTES)

    @PublishedApi
    @JvmName("copy")
    internal fun copyCompatibility(
        writePermission: TerminalClipboardPermission = this.writePermission,
        readPermission: TerminalClipboardPermission = this.readPermission,
        maxDecodedBytes: Int = this.maxDecodedBytes,
    ): TerminalClipboardPolicy = copy(writePermission, readPermission, maxDecodedBytes, maxMimeWriteBytes)

    init {
        require(maxDecodedBytes >= 0) {
            "maxDecodedBytes must be non-negative, got $maxDecodedBytes"
        }
        require(maxMimeWriteBytes in 0..MAX_MIME_WRITE_BYTES) {
            "maxMimeWriteBytes must be inside 0..$MAX_MIME_WRITE_BYTES, got $maxMimeWriteBytes"
        }
    }

    public companion object {
        /**
         * Default maximum raw UTF-8 OSC 52 payload size. Production sessions derive
         * their temporary encoded collection budget from this policy for eligible writes.
         */
        public const val DEFAULT_MAX_DECODED_BYTES: Int = 1 * 1024 * 1024

        /** Upper bound and default for a pending OSC 5522 write, in decoded bytes. */
        public const val MAX_MIME_WRITE_BYTES: Int = 64 * 1024 * 1024
    }
}

/**
 * Permission decision mode for a terminal clipboard operation family.
 */
public enum class TerminalClipboardPermission {
    /**
     * Reject the operation without prompting.
     */
    DENY,

    /**
     * Surface the request so a product host can prompt the user.
     */
    PROMPT,

    /**
     * The policy permits the operation.
     */
    ALLOW,
}

/**
 * OSC 52 operation class.
 */
public enum class TerminalClipboardOperation {
    /** Clipboard write or clear-style request. */
    WRITE,

    /** Clipboard read/query request. */
    READ_QUERY,
}

/**
 * Adapter decision for a terminal clipboard request.
 */
public enum class TerminalClipboardDecision {
    /** Request was rejected by configured policy. */
    DENIED_BY_POLICY,

    /** Clipboard reads are disabled by configured policy. */
    DENIED_READ_DISABLED,

    /** Query selection, Base64 syntax, or decoded UTF-8 text is malformed; no clipboard action is permitted. */
    DENIED_MALFORMED_PAYLOAD,

    /** Decoded payload would exceed the configured size limit. */
    DENIED_PAYLOAD_TOO_LARGE,

    /** Product host must prompt before deciding. */
    PROMPT_REQUIRED,

    /** Policy permits the request. */
    ALLOWED_BY_POLICY,
}

/**
 * Host-facing audit event for an OSC 52 terminal clipboard request.
 *
 * The encoded clipboard content is intentionally not included to avoid copying
 * sensitive data into logs, UI event queues, or telemetry.
 *
 * @property operation requested clipboard operation class.
 * @property selection OSC 52 selection designator exactly as parsed.
 * @property encodedLength length of the base64 payload or query marker.
 * @property decodedBytes decoded byte count for write requests, or zero for
 * read/query requests and malformed payloads.
 * @property maxDecodedBytes configured decoded payload size limit.
 * @property decision adapter policy decision.
 */
public data class TerminalClipboardAuditEvent(
    val operation: TerminalClipboardOperation,
    val selection: String,
    val encodedLength: Int,
    val decodedBytes: Int,
    val maxDecodedBytes: Int,
    val decision: TerminalClipboardDecision,
)

/**
 * Host-facing decoded OSC 52 clipboard write request.
 *
 * This event is emitted only after the request has been parsed, size-checked,
 * decoded as UTF-8 text, and allowed by [TerminalClipboardPolicy]. It is kept
 * separate from [TerminalClipboardAuditEvent] so content-free audit streams do
 * not accidentally retain clipboard payloads.
 *
 * @property selection OSC 52 selection designator exactly as parsed.
 * @property text decoded clipboard text to write.
 * @property audit content-free audit metadata for the same request.
 */
public data class TerminalClipboardWriteEvent(
    val selection: String,
    val text: String,
    val audit: TerminalClipboardAuditEvent,
)

/**
 * Host-facing decoded OSC 52 clipboard write prompt request.
 *
 * This event is emitted only after a write request has been parsed,
 * size-checked, decoded as UTF-8 text, and classified as
 * [TerminalClipboardDecision.PROMPT_REQUIRED]. It is separate from
 * [TerminalClipboardAuditEvent] so content-free audit streams remain safe for
 * logging and telemetry.
 *
 * @property selection OSC 52 selection designator exactly as parsed.
 * @property text decoded clipboard text to write if the user approves.
 * @property audit content-free audit metadata for the same request.
 */
public data class TerminalClipboardPromptEvent(
    val selection: String,
    val text: String,
    val audit: TerminalClipboardAuditEvent,
)
