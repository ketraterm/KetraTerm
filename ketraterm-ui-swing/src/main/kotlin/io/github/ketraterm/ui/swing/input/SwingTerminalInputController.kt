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
package io.github.ketraterm.ui.swing.input

import io.github.ketraterm.compat.KetraTermImeSupport
import io.github.ketraterm.input.event.TerminalFocusEvent
import io.github.ketraterm.input.event.TerminalKey
import io.github.ketraterm.input.event.TerminalKeyEvent
import io.github.ketraterm.input.event.TerminalModifiers
import io.github.ketraterm.session.TerminalInputAdmission
import java.awt.event.*

internal val hyperlinkNavigationModifierMask =
    if (System
            .getProperty(
                "os.name",
            ).startsWith("Mac", ignoreCase = true)
    ) {
        InputEvent.META_DOWN_MASK
    } else {
        InputEvent.CTRL_DOWN_MASK
    }

/** One platform navigation modifier shared by keyboard feedback and mouse activation. */
internal fun hyperlinkNavigationModifierDown(event: InputEvent): Boolean = event.modifiersEx and hyperlinkNavigationModifierMask != 0

/**
 * Swing keyboard/focus routing for terminal input.
 */
internal class SwingTerminalInputController(
    private val host: SwingTerminalInputHost,
    private val keyMapper: SwingKeyMapper = SwingKeyMapper(),
) {
    private val claimedKeyLifecycle = ClaimedSwingKeyLifecycle()
    private var inputGeneration = 0L

    fun resetInput() {
        inputGeneration++
        keyMapper.resetInput()
        claimedKeyLifecycle.clear()
        host.session?.releaseTrackedKeys(this)
    }

    fun discardTypedKeyIdentity() = keyMapper.discardTypedKeyIdentity()

    val keyListener =
        object : KeyAdapter() {
            override fun keyPressed(event: KeyEvent) {
                if (KetraTermImeSupport.isComposing()) {
                    event.consume()
                    return
                }
                val heldByTerminal = keyMapper.isHeld(event)
                discardTypedKeyIdentity()
                keyMapper.takeDeferredPress()?.let(::submitKey)
                host.updatePointerModifiers(event.modifiersEx)
                when (claimedKeyLifecycle.repeatedPressOwner(event)) {
                    ClaimedSwingKeyOwner.SUGGESTION -> {
                        host.handleShellSuggestionKeyPressed(event)
                        event.consume()
                        return
                    }
                    ClaimedSwingKeyOwner.HOST -> {
                        event.consume()
                        return
                    }
                    null -> Unit
                }

                if (!heldByTerminal && host.handleShellSuggestionKeyPressed(event)) {
                    claimedKeyLifecycle.claim(event, ClaimedSwingKeyOwner.SUGGESTION)
                    event.consume()
                    return
                }

                if (!heldByTerminal && host.handleHostKeyPressed(event)) {
                    claimedKeyLifecycle.claim(event, ClaimedSwingKeyOwner.HOST)
                    event.consume()
                    return
                }

                host.resetCursorBlink()

                val keyEvent = keyMapper.keyPressed(event)
                if (keyEvent != null) submitKey(keyEvent)
                if (keyEvent != null || keyMapper.hasDeferredPress) event.consume()
            }

            override fun keyReleased(event: KeyEvent) {
                if (KetraTermImeSupport.isComposing()) {
                    event.consume()
                    return
                }
                discardTypedKeyIdentity()
                keyMapper.takeDeferredPress()?.let(::submitKey)
                host.updatePointerModifiers(event.modifiersEx)
                if (claimedKeyLifecycle.release(event)) {
                    event.consume()
                    return
                }
                val keyEvent = keyMapper.keyReleased(event) ?: return
                host.session?.submitTrackedKey(this@SwingTerminalInputController, keyEvent)
                event.consume()
            }

            override fun keyTyped(event: KeyEvent) {
                if (KetraTermImeSupport.isComposing()) {
                    event.consume()
                    return
                }
                host.resetCursorBlink()
                if (claimedKeyLifecycle.ownsTypedEvent()) {
                    event.consume()
                    return
                }
                val keyEvent = keyMapper.keyTyped(event) ?: return
                submitKey(keyEvent)
                event.consume()
            }
        }

    private fun submitKey(event: TerminalKeyEvent) {
        val generation = inputGeneration
        // Modifier and system keys can be reported to the shell without editing
        // the command line. Keep popup invalidation and viewport following aligned.
        val key = event.key
        val preservesCommandLine =
            key != null &&
                (
                    key.ordinal in TerminalKey.LEFT_SHIFT.ordinal..TerminalKey.ISO_LEVEL5_SHIFT.ordinal ||
                        key == TerminalKey.CAPS_LOCK ||
                        key == TerminalKey.NUM_LOCK ||
                        key == TerminalKey.SCROLL_LOCK ||
                        key == TerminalKey.PRINT_SCREEN ||
                        key == TerminalKey.PAUSE ||
                        key == TerminalKey.MENU
                )
        if (!preservesCommandLine) {
            val textEdit =
                (key == null || key == TerminalKey.BACKSPACE || key == TerminalKey.DELETE) &&
                    !TerminalModifiers.hasCtrl(event.modifiers) &&
                    !TerminalModifiers.hasAlt(event.modifiers) &&
                    !TerminalModifiers.hasMeta(event.modifiers)
            host.invalidateShellSuggestions(textEdit)
        }
        if (generation != inputGeneration) return
        val session = host.session
        val result =
            if (event.key != null || event.unshiftedCodepoint != TerminalKeyEvent.NO_CODEPOINT) {
                session?.submitTrackedKey(this, event)
            } else {
                session?.submitInput(event)
            }
        val admitted = result == TerminalInputAdmission.ACCEPTED
        if (admitted && !preservesCommandLine) {
            host.scrollToLiveViewport()
        } else if (!admitted && !preservesCommandLine) {
            host.hideShellSuggestions()
        }
    }

    val focusListener =
        object : FocusAdapter() {
            override fun focusGained(event: FocusEvent) {
                host.setTerminalFocused(true)
                host.session?.encodeFocus(TerminalFocusEvent(focused = true))
                host.resetCursorBlink()
                host.repaintCursorState()
            }

            override fun focusLost(event: FocusEvent) {
                KetraTermImeSupport.resetComposing()
                resetInput()
                host.setTerminalFocused(false)
                host.session?.encodeFocus(TerminalFocusEvent(focused = false))
                host.repaintCursorState()
                host.hideShellSuggestions()
            }
        }
}
