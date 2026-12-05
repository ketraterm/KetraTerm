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
package io.github.ketraterm.input.api

import io.github.ketraterm.input.event.TerminalKeyEvent

/** Optional support for matching later key phases to the actual encoded press. */
public interface TerminalKeyReportEncoder : TerminalInputEncoder {
    /**
     * Encodes a tracked key press and returns its repeat and release encoder.
     *
     * Return null if the press has no later wire phases, such as a legacy text
     * sequence. Invoke this and the returned report through the serialized
     * input pipeline, with the original press's modes available for report calls.
     */
    public fun encodeKeyPress(event: TerminalKeyEvent): KeyReport?

    /**
     * Encodes later phases of one reported key with the representation used
     * for its press. The adapter supplies the observed modifiers and key phase.
     */
    public fun interface KeyReport {
        /** Encodes a repeat or release for the original key. */
        public fun encodePhase(event: TerminalKeyEvent)
    }
}
