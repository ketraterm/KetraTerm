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
package io.github.ketraterm.parser.api

import io.github.ketraterm.protocol.TerminalProgramResumeReport
import java.nio.ByteBuffer
import java.nio.file.InvalidPathException
import java.nio.file.Path
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Clock
import java.util.*

/**
 * Authenticates OSC 7577 reports for one local terminal. Create a new capture
 * for each PTY and use [launchEnvironment] when spawning its initial process.
 * The callback runs synchronously on the parser's serialized output path and
 * must not block or reenter the parser.
 */
public class TerminalProgramResumeCapture internal constructor(
    private val token: String,
    private val clock: Clock,
    private val onReport: (TerminalProgramResumeReport) -> Unit,
) {
    public constructor(onReport: (TerminalProgramResumeReport) -> Unit) :
        this(Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32).also(RANDOM::nextBytes)), Clock.systemUTC(), onReport)

    private val tokenBytes = token.toByteArray(Charsets.US_ASCII)
    private val digest = MessageDigest.getInstance("SHA-256")
    private val utf8 = Charsets.UTF_8.newDecoder()
    private val latestTimes = HashMap<Long, Long>()

    internal fun accept(
        bytes: ByteArray,
        offset: Int,
        length: Int,
    ) {
        val macOffset = offset + length - MAC_LENGTH - MAC_PREFIX.length
        if (macOffset <= offset) return
        for (index in MAC_PREFIX.indices) {
            if (bytes[macOffset + index].toInt() != MAC_PREFIX[index].code) return
        }
        val hexStart = macOffset + MAC_PREFIX.length
        for (index in hexStart until offset + length) {
            val value = bytes[index].toInt()
            if (value !in '0'.code..'9'.code && value !in 'a'.code..'f'.code) return
        }
        val claimed = HEX.parseHex(String(bytes, hexStart, MAC_LENGTH, Charsets.US_ASCII))
        digest.update(bytes, offset, macOffset - offset)
        digest.update(':'.code.toByte())
        if (!MessageDigest.isEqual(digest.digest(tokenBytes), claimed)) return

        val fields = HashMap<String, String>()
        var malformed = false
        var conflictingOwner = false
        var conflictingTime = false
        for (pair in String(bytes, offset, macOffset - offset, Charsets.US_ASCII).split(':')) {
            val separator = pair.indexOf('=')
            if (separator <= 0) {
                malformed = true
                continue
            }
            val key = pair.substring(0, separator)
            val value = pair.substring(separator + 1)
            val previous = fields.putIfAbsent(key, value)
            if (previous != null || key == "mac" || !key.all { it in 'a'..'z' } || !value.all(::isValueCharacter)) {
                malformed = true
            }
            if (previous != null && previous != value) {
                if (key == "pid") conflictingOwner = true
                if (key == "time") conflictingTime = true
            }
        }

        if (conflictingTime || conflictingOwner) return
        val now = clock.instant().epochSecond
        val time = parsePositiveDecimal(fields["time"]) ?: return
        if (time !in now - WINDOW_SECONDS..now + WINDOW_SECONDS) return
        val pid = parsePositiveDecimal(fields["pid"]) ?: return
        val previous = latestTimes[pid]
        if (previous != null && time < previous) return
        if (previous == null && latestTimes.size >= MAX_OWNERS) {
            latestTimes.values.removeIf { it < now - WINDOW_SECONDS }
            if (latestTimes.size >= MAX_OWNERS) return
        }
        latestTimes[pid] = time

        val clear = TerminalProgramResumeReport(pid, time, null)
        onReport(if (malformed) clear else command(fields, pid, time) ?: clear)
    }

    private fun command(
        fields: Map<String, String>,
        pid: Long,
        time: Long,
    ): TerminalProgramResumeReport? {
        val required = fields["need"]
        if (required != null && required.split(',').any { it !in SUPPORTED_KEYS }) return null
        val encoded = fields["argv"] ?: return null
        if (fields.containsKey("clear")) return null
        val parts = encoded.split(',', limit = MAX_ARGUMENTS + 1)
        if (parts.size > MAX_ARGUMENTS) return null
        val argv = ArrayList<String>(parts.size)
        for (part in parts) argv.add(decodeText(part) ?: return null)
        if (!validExecutable(argv.first())) return null
        val cwd =
            fields["cwd"]?.let {
                val path = decodeText(it) ?: return null
                if (!isAbsolutePath(path)) return null
                path
            }
        return TerminalProgramResumeReport(pid, time, argv, cwd)
    }

    private fun decodeText(value: String): String? =
        try {
            val decoded = utf8.decode(ByteBuffer.wrap(Base64.getDecoder().decode(value))).toString()
            decoded.takeUnless { it.any(Char::isISOControl) }
        } catch (_: IllegalArgumentException) {
            null
        } catch (_: CharacterCodingException) {
            null
        }

    public companion object {
        private const val TOKEN_NAME = "OSC7577_TOKEN"
        private const val WINDOW_SECONDS = 60L
        private const val MAX_OWNERS = 256
        private const val MAX_ARGUMENTS = 64
        private const val MAC_PREFIX = ":mac="
        private const val MAC_LENGTH = 64
        private val HEX: HexFormat = HexFormat.of()
        private val RANDOM = SecureRandom()
        private val SUPPORTED_KEYS = setOf("pid", "time", "mac", "argv", "cwd", "clear", "need")

        private fun parsePositiveDecimal(value: String?): Long? =
            value?.takeIf { it.isNotEmpty() && it[0] in '1'..'9' && it.all { char -> char in '0'..'9' } }?.toLongOrNull()

        private fun isValueCharacter(char: Char): Boolean = char in 'a'..'z' || char in 'A'..'Z' || char in '0'..'9' || char in "_.,+/=-"

        private fun isAbsolutePath(value: String): Boolean =
            try {
                Path.of(value).isAbsolute
            } catch (_: InvalidPathException) {
                false
            }

        private fun validExecutable(value: String): Boolean {
            if (value.isEmpty()) return false
            return try {
                Path.of(value).isAbsolute || (!value.startsWith('-') && value.none { it == '/' || it == '\\' || it == ':' })
            } catch (_: InvalidPathException) {
                false
            }
        }

        /**
         * Returns the child environment with an inherited OSC 7577 token removed.
         * If [capture] is present, installs its fresh token. Do not log the result.
         */
        @JvmStatic
        public fun launchEnvironment(
            environment: Map<String, String>,
            capture: TerminalProgramResumeCapture?,
        ): Map<String, String> {
            if (capture == null && environment.keys.none { it.equals(TOKEN_NAME, ignoreCase = true) }) return environment
            val result = environment.filterKeys { !it.equals(TOKEN_NAME, ignoreCase = true) }.toMutableMap()
            if (capture != null) result[TOKEN_NAME] = capture.token
            return result
        }
    }
}
