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
package io.github.ketraterm.parser.runtime

import io.github.ketraterm.parser.ansi.AnsiState
import io.github.ketraterm.parser.ansi.ControlStringPolicy
import io.github.ketraterm.protocol.TerminalTextLimits.MAX_CLUSTER_CODEPOINTS

/**
 * Physically flat, logically partitioned parser runtime state.
 *
 * Design:
 * - One object to preserve locality on the JVM.
 * - Primitive fields and primitive arrays only.
 * - Logical partitions are enforced by naming, reset functions, and invariants.
 * - No nested state objects in the hot path.
 */
internal class ParserState(
    maxParams: Int = DEFAULT_MAX_PARAMS,
    maxCluster: Int = MAX_CLUSTER_CODEPOINTS,
    maxPayload: Int = DEFAULT_MAX_PAYLOAD_BYTES,
) {
    init {
        require(maxParams in 1..32) { "maxParams must be in 1..32, got $maxParams" }
        require(maxCluster in 1..MAX_CLUSTER_CODEPOINTS) { "maxCluster must be in 1..$MAX_CLUSTER_CODEPOINTS, got $maxCluster" }
        require(maxPayload > 0) { "maxPayload must be positive, got $maxPayload" }
    }

    // -------------------------------------------------------------------------
    // PARTITION 1: ANSI FSM router state
    // -------------------------------------------------------------------------

    var fsmState: Int = AnsiState.GROUND

    // -------------------------------------------------------------------------
    // PARTITION 2: Sequence accumulator state
    // -------------------------------------------------------------------------
    //
    // Params invariant:
    // - params[0 until paramCount] are valid fields.
    // - params[paramCount until end] are garbage and must never be read.
    // - -1 means an omitted/missing parameter.
    // - currentParamStarted means the active field has been materialized.
    // - O(1) reset is valid because every new field explicitly writes its slot.
    //
    // Colon invariant:
    // - subParameterMask bit i means params[i] was opened by a ':' separator.
    // - Bit 0 is normally zero because the first field has no preceding separator.
    //
    // Overflow:
    // - Filling the last slot is valid; trying to open another field latches paramsOverflowed.
    // - Once overflowed, parameters are frozen and the entire CSI is rejected before dispatch.

    val params: IntArray = IntArray(maxParams)
    var paramCount: Int = 0
    var currentParamStarted: Boolean = false
    var subParameterMask: Int = 0
    var paramsOverflowed: Boolean = false

    /** A decimal parameter could not be retained exactly by the bounded collector. */
    var parameterValueSaturated: Boolean = false

    // Intermediates invariant:
    // - packed low-to-high into a 32-bit integer.
    // - first byte is bits 0..7, second is bits 8..15, etc.
    // - maximum 4 intermediate bytes.
    // - overflow bytes are silently dropped.

    var intermediates: Int = 0
    var intermediateCount: Int = 0

    // CSI private marker, e.g. '?', '>', '=', '!'.
    // 0 means absent.
    var privateMarker: Int = 0

    // -------------------------------------------------------------------------
    // PARTITION 3: Grapheme assembly state
    // -------------------------------------------------------------------------

    val clusterBuffer: IntArray = IntArray(maxCluster)
    var clusterLength: Int = 0
    var clusterEmittedLength: Int = 0

    // The last published grapheme remains in clusterBuffer after structural flushes.
    // New text replaces it before the next REP can dispatch, so no second buffer is needed.
    var lastGraphicLength: Int = 0

    var prevGraphemeBreakClass: Int = 0
    var prevWasZwj: Boolean = false
    var regionalIndicatorParity: Int = 0

    // Extended pictographic / Emoji ZWJ sequence tracking
    var zwjBeforeExtendedPictographic: Boolean = false
    var lastNonExtendWasExtendedPictographic: Boolean = false

    // -------------------------------------------------------------------------
    // PARTITION 4: Charset designation / shift state
    // -------------------------------------------------------------------------

    val charsets: IntArray = IntArray(4) { CHARSET_ASCII }

    var glSlot: Int = 0
    var grSlot: Int = 2
    var singleShiftSlot: Int = -1

    private val savedCharsets = IntArray(8) { CHARSET_ASCII }
    private val savedGlSlots = IntArray(2)
    private val savedGrSlots = IntArray(2) { 2 }

    fun saveCursor(alternate: Boolean) {
        val slot = if (alternate) 1 else 0
        System.arraycopy(charsets, 0, savedCharsets, slot * 4, 4)
        savedGlSlots[slot] = glSlot
        savedGrSlots[slot] = grSlot
    }

    fun restoreCursor(alternate: Boolean) {
        val slot = if (alternate) 1 else 0
        System.arraycopy(savedCharsets, slot * 4, charsets, 0, 4)
        glSlot = savedGlSlots[slot]
        grSlot = savedGrSlots[slot]
        singleShiftSlot = -1
    }

    fun clearSavedCharset(alternate: Boolean) {
        val slot = if (alternate) 1 else 0
        savedCharsets.fill(CHARSET_ASCII, slot * 4, slot * 4 + 4)
        savedGlSlots[slot] = 0
        savedGrSlots[slot] = 2
    }

    // -------------------------------------------------------------------------
    // PARTITION 5: OSC/DCS payload scratch state
    // -------------------------------------------------------------------------
    //
    // Payload invariant:
    // - payloadBuffer is parser-owned scratch storage; eligible clipboard writes and custom OSC can grow it.
    // - reset/completion/overflow releases growth and reuses initialPayloadBuffer.
    // - payloadLength bytes are valid.
    // - bytes beyond payloadLength are garbage.
    // - overflowed means additional payload bytes were dropped.
    // - payloadCode is OSC command code when parsed, -1 if unknown/unparsed.

    private val initialPayloadBuffer: ByteArray = ByteArray(maxPayload)
    var payloadBuffer: ByteArray = initialPayloadBuffer
    var payloadLength: Int = 0
    var payloadCode: Int = -1
    var payloadOverflowed: Boolean = false

    // Zero limit means an unsupported family; do not collect its body.
    var payloadLimit: Int = minOf(maxPayload, ControlStringPolicy.MAX_PAYLOAD_BYTES)
    var payloadHeaderComplete: Boolean = false
    var oscHeaderContainsIgnoredByte: Boolean = false
    var oscBodyStart: Int = 0
    var clipboardDataStart: Int = -1

    // -------------------------------------------------------------------------
    // O(1) reset helpers
    // -------------------------------------------------------------------------

    fun clearSequenceState() {
        paramCount = 0
        currentParamStarted = false
        subParameterMask = 0
        paramsOverflowed = false
        parameterValueSaturated = false
        intermediates = 0
        intermediateCount = 0
        privateMarker = 0
    }

    fun clearPayloadState() {
        payloadBuffer = initialPayloadBuffer
        payloadLength = 0
        payloadCode = -1
        payloadOverflowed = false
        payloadLimit = minOf(payloadBuffer.size, ControlStringPolicy.MAX_PAYLOAD_BYTES)
        payloadHeaderComplete = false
        oscHeaderContainsIgnoredByte = false
        oscBodyStart = 0
        clipboardDataStart = -1
    }

    /** Stops collecting and releases temporary payload storage without losing its header. */
    fun discardOverflowedPayload() {
        payloadOverflowed = true
        payloadBuffer = initialPayloadBuffer
        payloadLength = minOf(payloadLength, payloadBuffer.size)
    }

    fun clearActiveClusterAfterFlush() {
        clusterLength = 0
        clusterEmittedLength = 0
        prevGraphemeBreakClass = 0
        prevWasZwj = false
        zwjBeforeExtendedPictographic = false
        lastNonExtendWasExtendedPictographic = false
        regionalIndicatorParity = 0
    }

    fun resetCharsetState() {
        charsets[0] = CHARSET_ASCII
        charsets[1] = CHARSET_ASCII
        charsets[2] = CHARSET_ASCII
        charsets[3] = CHARSET_ASCII
        glSlot = 0
        grSlot = 2
        singleShiftSlot = -1
        clearSavedCharset(false)
        clearSavedCharset(true)
    }

    fun resetAll() {
        fsmState = AnsiState.GROUND
        clearSequenceState()
        clearPayloadState()
        clearActiveClusterAfterFlush()
        lastGraphicLength = 0
        resetCharsetState()
    }

    companion object {
        const val DEFAULT_MAX_PARAMS: Int = 32
        const val DEFAULT_MAX_PAYLOAD_BYTES: Int = ControlStringPolicy.MAX_PAYLOAD_BYTES

        const val CHARSET_ASCII: Int = 0
        const val CHARSET_DEC_SPECIAL_GRAPHICS: Int = 1
    }
}
