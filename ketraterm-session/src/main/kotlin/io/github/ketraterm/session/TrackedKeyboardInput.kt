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
package io.github.ketraterm.session

import io.github.ketraterm.core.api.TerminalInputState
import io.github.ketraterm.core.api.TerminalKeyboardModeSnapshot
import io.github.ketraterm.input.api.TerminalKeyReportEncoder.KeyReport
import io.github.ketraterm.input.event.TerminalKeyEvent
import io.github.ketraterm.input.event.TerminalKeyEventType
import io.github.ketraterm.input.event.TerminalModifiers
import java.util.*

/** Pairs source keys with the reports produced for their presses. */
internal class TrackedKeyboardInput(
    private val encodePress: (TerminalKeyEvent, TerminalKeyboardModeSnapshot) -> KeyReport?,
    private val encodePhase: (KeyReport, TerminalKeyEvent, TerminalKeyboardModeSnapshot) -> Unit,
) {
    private val heldKeys = IdentityHashMap<Any, MutableMap<Int, HeldKey>>()

    fun submit(
        source: Any,
        event: TerminalKeyEvent,
        modes: TerminalKeyboardModeSnapshot,
    ) {
        val identity =
            event.key?.ordinal?.inv()
                ?: event.unshiftedCodepoint.takeUnless { it == TerminalKeyEvent.NO_CODEPOINT }
                ?: event.codepoint
        val keys = heldKeys[source]
        val held = keys?.get(identity)
        if (event.type == TerminalKeyEventType.RELEASE) {
            if (held == null) return
            encodePhase(held.report, event, held.modes)
            keys.remove(identity)
            if (keys.isEmpty()) heldKeys.remove(source)
            return
        }

        val reportingChanged =
            held != null &&
                (
                    held.modes.win32Input != modes.win32Input ||
                        TerminalInputState.kittyKeyboardFlags(held.modes.bits) != TerminalInputState.kittyKeyboardFlags(modes.bits)
                )
        if (held != null && !reportingChanged) {
            encodePhase(held.report, event.copy(type = TerminalKeyEventType.REPEAT), modes)
            held.event = event
            return
        }
        if (held != null) {
            encodePhase(held.report, event.copy(associatedText = null, type = TerminalKeyEventType.RELEASE), held.modes)
        }
        val report = encodePress(event.copy(type = TerminalKeyEventType.PRESS), modes)
        if (report != null) {
            heldKeys.getOrPut(source) { linkedMapOf() }[identity] = HeldKey(event, modes, report)
        } else if (keys != null) {
            keys.remove(identity)
            if (keys.isEmpty()) heldKeys.remove(source)
        }
    }

    fun cancel(source: Any) {
        val keys = heldKeys[source] ?: return
        for (held in keys.values.toList().asReversed()) {
            val release =
                held.event.copy(
                    modifiers = held.event.modifiers and (TerminalModifiers.CAPS_LOCK or TerminalModifiers.NUM_LOCK),
                    shiftedCodepoint = TerminalKeyEvent.NO_CODEPOINT,
                    associatedText = null,
                    type = TerminalKeyEventType.RELEASE,
                )
            encodePhase(held.report, release, held.modes)
        }
        heldKeys.remove(source)
    }

    fun clear() = heldKeys.clear()

    private class HeldKey(
        var event: TerminalKeyEvent,
        val modes: TerminalKeyboardModeSnapshot,
        val report: KeyReport,
    )
}
