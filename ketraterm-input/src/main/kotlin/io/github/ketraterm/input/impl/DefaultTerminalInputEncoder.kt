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
package io.github.ketraterm.input.impl

import io.github.ketraterm.core.api.TerminalInputState
import io.github.ketraterm.input.api.TerminalKeyReportEncoder
import io.github.ketraterm.input.event.*
import io.github.ketraterm.input.impl.keyboard.KeyboardEncoder
import io.github.ketraterm.input.policy.TerminalInputPolicy
import io.github.ketraterm.protocol.host.TerminalHostOutput

/**
 * Default terminal input encoder facade.
 *
 * The facade reads a coherent packed mode snapshot once per event and passes
 * that stable value to the specialized encoder for the event family.
 *
 * Not thread-safe. Calls must be serialized by the terminal event loop.
 *
 * This is intentional: terminal-to-host byte ordering must be deterministic,
 * and the encoder reuses one scratch buffer to avoid per-event allocation.
 * UI adapters should enqueue input events onto the same terminal actor that
 * writes parser/core responses to [TerminalHostOutput], so input reports and
 * terminal replies keep one coherent host-bound order.
 *
 * @param inputState read-only core mode state used for input decisions.
 * @param output host-bound byte sink.
 * @param policy runtime choices for keyboard, mouse, and paste encoding.
 */
internal class DefaultTerminalInputEncoder(
    private val inputState: TerminalInputState,
    output: TerminalHostOutput,
    policy: TerminalInputPolicy = TerminalInputPolicy(),
) : TerminalKeyReportEncoder {
    private val scratch = InputScratchBuffer()
    private val bufferedOutput = BufferedHostOutput(output)
    private val keyboard = KeyboardEncoder(output, scratch, policy)
    private val paste = PasteEncoder(output, scratch, policy, bufferedOutput)
    private val focus = FocusEncoder(output)
    private val mouse = MouseEncoder(output, scratch, policy)
    private val replacementKeyboard = KeyboardEncoder(bufferedOutput, scratch, policy)

    /**
     * Encodes one keyboard event using one packed mode read.
     *
     * @param event non-printable key or printable Unicode scalar event.
     */
    override fun encodeKey(event: TerminalKeyEvent) {
        val modes = inputState.getKeyboardModeSnapshot()
        keyboard.encode(event, modes.bits, modes.win32Input)
    }

    override fun encodeKeyPress(event: TerminalKeyEvent): TerminalKeyReportEncoder.KeyReport? {
        val modes = inputState.getKeyboardModeSnapshot()
        return keyboard.encodePress(event, modes.bits, modes.win32Input)
    }

    /**
     * Encodes one paste event using one packed mode read.
     *
     * @param event pasted text event.
     */
    override fun encodePaste(event: TerminalPasteEvent) {
        val modeBits = inputState.getInputModeBits()
        paste.encode(event, modeBits)
    }

    /**
     * Encodes one replacement from a single mode snapshot, coalescing repeated
     * Delete and Backspace sequences before applying normal paste policy.
     *
     * @param event deletion counts and replacement text.
     */
    override fun encodeTextReplacement(event: TerminalTextReplacementEvent) {
        val modeBits = inputState.getInputModeBits()
        bufferedOutput.reset()
        try {
            repeat(event.deleteAfterCursorCount) {
                replacementKeyboard.encode(DELETE_EVENT, modeBits)
            }
            repeat(event.deleteBeforeCursorCount) {
                replacementKeyboard.encode(BACKSPACE_EVENT, modeBits)
            }
            bufferedOutput.flush()
            if (event.replacementText.isNotEmpty()) {
                paste.encode(TerminalPasteEvent(event.replacementText), modeBits)
                if (TerminalInputState.isBracketedPasteEnabled(modeBits)) {
                    // Readline marks the last paste as active. An empty paste collapses
                    // that region at the cursor without editing text or adding an undo step.
                    paste.encode(EMPTY_PASTE, modeBits)
                }
            }
        } finally {
            bufferedOutput.reset()
        }
    }

    /**
     * Encodes one focus transition event using one packed mode read.
     *
     * @param event terminal focus transition.
     */
    override fun encodeFocus(event: TerminalFocusEvent) {
        val modeBits = inputState.getInputModeBits()
        focus.encode(event, modeBits)
    }

    /**
     * Encodes one mouse event using one packed mode read.
     *
     * @param event zero-based cell-coordinate mouse event.
     */
    override fun encodeMouse(event: TerminalMouseEvent) {
        val modeBits = inputState.getInputModeBits()
        mouse.encode(event, modeBits)
    }

    override fun setInputPolicy(policy: TerminalInputPolicy) {
        keyboard.policy = policy
        replacementKeyboard.policy = policy
        paste.policy = policy
        mouse.policy = policy
    }

    private companion object {
        private val EMPTY_PASTE = TerminalPasteEvent("")
        private val DELETE_EVENT = TerminalKeyEvent.key(TerminalKey.DELETE)
        private val BACKSPACE_EVENT = TerminalKeyEvent.key(TerminalKey.BACKSPACE)
    }
}
