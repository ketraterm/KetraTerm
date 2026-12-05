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
package io.github.ketraterm.core.api

import io.github.ketraterm.protocol.TerminalColorRequest

/**
 * Mode-control contract for the terminal buffer.
 *
 * These toggles affect how subsequent cursor motion and printable writes behave.
 * They do not expose the underlying storage model to the parser.
 */
public interface TerminalModeController {
    /**
     * Enables or disables Insert Replace Mode (IRM, `CSI 4 h` / `CSI 4 l`).
     *
     * @param enabled `true` to enable insert mode, `false` for replace mode.
     */
    public fun setInsertMode(enabled: Boolean)

    /**
     * Enables or disables DECAWM auto-wrap (`CSI ? 7 h` / `CSI ? 7 l`).
     *
     * @param enabled `true` to enable auto-wrap, `false` to disable.
     */
    public fun setAutoWrap(enabled: Boolean)

    /**
     * Enables reverse wrap across soft-wrapped rows (DEC private mode 45).
     * Requires auto-wrap. Stops at hard line breaks and the top margin.
     * Changing this mode preserves the cursor and pending wrap.
     */
    public fun setReverseWrap(enabled: Boolean)

    /**
     * Enables extended reverse wrap (DEC private mode 1045).
     * Requires auto-wrap and takes precedence over mode 45. Crosses hard line
     * breaks and cycles from the top margin to the bottom margin.
     * Changing this mode preserves the cursor and pending wrap.
     */
    public fun setReverseWrapExtended(enabled: Boolean)

    /**
     * Enables or disables Origin Mode (DECOM, `CSI ? 6 h` / `CSI ? 6 l`).
     *
     * Each call homes the cursor: to the effective left/top margins when enabled,
     * or to page position `(0, 0)` when disabled.
     *
     * @param enabled `true` to enable origin mode, `false` to disable.
     */
    public fun setOriginMode(enabled: Boolean)

    /**
     * Toggles application cursor key mode (DECCKM, `CSI ? 1 h` / `CSI ? 1 l`).
     *
     * @param enabled `true` to enable application cursor keys, `false` to disable.
     */
    public fun setApplicationCursorKeys(enabled: Boolean)

    /**
     * Toggles application keypad mode (DECNKM).
     *
     * @param enabled `true` to enable application keypad, `false` to disable.
     */
    public fun setApplicationKeypad(enabled: Boolean)

    /**
     * Selects the Backspace wire byte through DECBKM (`CSI ? 67 h/l`).
     *
     * @param sendsBackspace `true` for BS (`0x08`), `false` for DEL (`0x7f`).
     */
    public fun setBackarrowKeyMode(sendsBackspace: Boolean)

    /**
     * Enables or disables left/right margin mode (DECLRMM, `CSI ? 69 h` / `CSI ? 69 l`).
     *
     * The mode flag is global, while the actual horizontal margins are stored
     * per screen buffer. Changing the mode resets the active horizontal margins
     * to the page edges and homes the cursor according to [setOriginMode].
     *
     * @param enabled `true` to enable left/right margin mode, `false` to disable.
     */
    public fun setLeftRightMarginMode(enabled: Boolean)

    /**
     * Enables or disables New Line Mode (LNM, `CSI 20 h` / `CSI 20 l`).
     *
     * @param enabled `true` to enable new-line mode, `false` to disable.
     */
    public fun setNewLineMode(enabled: Boolean)

    /**
     * Sets the active mouse tracking mode used by terminal-to-host reporting.
     *
     * @param mode The mouse tracking mode to set.
     */
    public fun setMouseTrackingMode(mode: io.github.ketraterm.protocol.MouseTrackingMode)

    /**
     * Sets alternate-screen wheel scrolling (DEC private mode 1007).
     * Enabled by default; host policy may suppress wheel-to-key translation.
     * Preserves pending wrap and survives screen switches, resize, and DECSTR.
     */
    public fun setAlternateScrollEnabled(enabled: Boolean)

    /**
     * Requests Win32 keyboard input (DEC private mode 9001). The default ignores
     * the request so buffers without Win32 support retain their current encoding.
     * Buffers that support this mode publish it through [TerminalInputState.getKeyboardModeSnapshot].
     */
    public fun setWin32InputEnabled(enabled: Boolean) {}

    /**
     * Requests Shift as a mouse reporting modifier (XTSHIFTESCAPE).
     * Disabled by default so Shift restores local interaction. Hosts may deny reporting.
     * Preserves pending wrap and survives screen switches, resize, and DECSTR.
     */
    public fun setShiftMouseCaptureEnabled(enabled: Boolean)

    /**
     * Sets the active mouse report encoding mode used by terminal-to-host reporting.
     *
     * @param mode The mouse encoding mode to set.
     */
    public fun setMouseEncodingMode(mode: io.github.ketraterm.protocol.MouseEncodingMode)

    /**
     * Enables or disables bracketed paste reporting (`CSI ? 2004 h` / `CSI ? 2004 l`).
     *
     * @param enabled `true` to enable bracketed paste, `false` to disable.
     */
    public fun setBracketedPasteEnabled(enabled: Boolean)

    /** Sets Kitty mode 5522 for hosts that implement user-triggered MIME clipboard paste. */
    public fun setKittyPasteEventsEnabled(enabled: Boolean): Unit = Unit

    /**
     * Enables or disables focus in/out reporting (`CSI ? 1004 h` / `CSI ? 1004 l`).
     *
     * @param enabled `true` to enable focus reporting, `false` to disable.
     */
    public fun setFocusReportingEnabled(enabled: Boolean)

    /**
     * Sets the modify-other-keys reporting level.
     *
     * @param mode The modify-other-keys mode level, where `-1` is xterm's
     * explicit disabled state and `0` is the reset/default state.
     * @throws IllegalArgumentException if [mode] is outside -1..3.
     */
    public fun setModifyOtherKeysMode(mode: Int)

    /**
     * Sets one xterm modifier resource. Resource 0 retains the legacy-profile admission
     * mask; the current PC profile always permits modifiers. Values are -1 (disable),
     * 0..3 for ordinary keys, 0..15 for resource 0, and 0..4 for other key classes.
     * @throws IllegalArgumentException for an unsupported resource or value.
     */
    public fun setKeyModifierOption(
        resource: Int,
        value: Int,
    )

    /** Restores one modifier resource's initial value; unknown resources are ignored. */
    public fun resetKeyModifierOption(resource: Int)

    /** Restores all xterm modifier resources atomically, preserving format resources. */
    public fun resetKeyModifierOptions()

    /**
     * Selects format 0 (CSI 27) or 1 (CSI u) for one xterm resource. Resource 0 is
     * independent storage, as in xterm; it does not override per-class formats.
     * @throws IllegalArgumentException for an unsupported resource or value.
     */
    public fun setKeyFormatOption(
        resource: Int,
        value: Int,
    )

    /** Restores one format resource to 0; unknown resources are ignored. */
    public fun resetKeyFormatOption(resource: Int)

    /** Restores all xterm format resources atomically, preserving modifier resources. */
    public fun resetKeyFormatOptions()

    /**
     * Sets the format-other-keys wire format used when modify-other-keys applies.
     *
     * @param mode 0 for the original xterm report or 1 for CSI-u.
     * @throws IllegalArgumentException if [mode] is outside 0..1.
     */
    public fun setFormatOtherKeysMode(mode: Int)

    /**
     * Replaces the active screen's current Kitty keyboard flags, creating a
     * baseline entry if its stack is empty. Setting zero retains that entry.
     *
     * Core stores the supported bit subset in its packed input-mode word so the
     * input encoder can read one coherent snapshot without touching core
     * internals.
     *
     * @param flags Kitty keyboard progressive-enhancement flags.
     */
    public fun setKittyKeyboardFlags(flags: Int)

    /**
     * Pushes a new active Kitty keyboard flag entry, preserving the previous one.
     * An empty stack first receives a zero baseline. Each screen retains at most
     * 32 entries including the active entry, evicting the oldest when full.
     *
     * @param flags Kitty keyboard flags to push and activate.
     */
    public fun pushKittyKeyboardFlags(flags: Int)

    /**
     * Pops up to [count] entries from the active screen's Kitty keyboard stack.
     * A positive count that empties the stack (or finds it empty) resets all flags
     * to zero. Otherwise, activates the surviving top entry, including a baseline
     * established by [setKittyKeyboardFlags]. Work is independent of
     * [count]; nonpositive counts leave flags and stack unchanged.
     *
     * @param count Number of times to pop from the stack.
     */
    public fun popKittyKeyboardFlags(count: Int)

    /**
     * Toggles reverse-video presentation state (DECSCNM, `CSI ? 5 h` / `CSI ? 5 l`).
     *
     * This is renderer-facing state stored in core because the host controls it.
     *
     * @param enabled `true` to enable reverse-video mode, `false` to disable.
     */
    public fun setReverseVideo(enabled: Boolean)

    /**
     * Toggles cursor visibility presentation state (DECTCEM, `CSI ? 25 h` / `CSI ? 25 l`).
     *
     * This is renderer-facing state stored in core because the host controls it.
     *
     * @param enabled `true` to make the cursor visible, `false` to hide it.
     */
    public fun setCursorVisible(enabled: Boolean)

    /**
     * Toggles cursor blink presentation state.
     *
     * @param enabled `true` to make the cursor blink, `false` to disable blinking.
     */
    public fun setCursorBlinking(enabled: Boolean)

    /**
     * Sets the cursor shape/style.
     *
     * @param shape The cursor shape to set.
     */
    public fun setCursorShape(shape: io.github.ketraterm.render.api.TerminalRenderCursorShape)

    /**
     * Sets the default cursor shape/style restored on reset.
     *
     * @param shape The default cursor shape to restore.
     */
    public fun setDefaultCursorShape(shape: io.github.ketraterm.render.api.TerminalRenderCursorShape)

    /**
     * Restores the configured default shape and enables cursor blinking.
     *
     * Cursor visibility, position, saved state, and screen contents are preserved.
     * Hosts still control whether a blink timer runs through their presentation settings.
     */
    public fun resetCursorStyle()

    /**
     * Controls how East Asian Ambiguous codepoints are measured for future writes.
     *
     * Existing stored content is not reinterpreted when this flag changes.
     *
     * @param enabled `true` to treat East Asian ambiguous-width characters as double-width.
     */
    public fun setTreatAmbiguousAsWide(enabled: Boolean)

    /**
     * Toggles synchronized output mode (DECSET/DECRST `?2026`).
     *
     * @param enabled `true` to enable synchronized output, `false` to disable.
     */
    public fun setSynchronizedOutput(enabled: Boolean)

    /**
     * Subscribes to host color-scheme changes (DECSET/DECRST `?2031`).
     *
     * Enabling does not enqueue a report. A changed host palette enqueues the
     * same `CSI ?997;Ps n` report as private DSR 996 when change notifications
     * are permitted. Application color overrides and resets do not report.
     * Both RIS and DECSTR disable this subscription.
     */
    public fun setColorSchemeReportingEnabled(enabled: Boolean)

    /**
     * Subscribes to text-area resize reports (DECSET/DECRST `?2048`).
     *
     * Every enable, including an already-enabled subscription, enqueues the
     * current `CSI 48;rows;columns;heightPixels;widthPixels t` report when
     * change notifications are permitted. Subsequent reports follow completed
     * grid or pixel-size changes. Unknown pixel dimensions are zero. Both RIS
     * and DECSTR disable this subscription.
     */
    public fun setInBandResizeReportingEnabled(enabled: Boolean)

    /**
     * Switches to the alternate screen buffer without saving the primary
     * cursor state.
     *
     * This supports the older xterm alternate-screen modes:
     * - `CSI ? 47 h` switches to the alternate buffer without clearing it.
     * - `CSI ? 1047 h` switches to the alternate buffer and clears it first.
     *
     * The alternate buffer has no scrollback history. Re-entering while already
     * active is a no-op.
     *
     * @param clearBeforeEnter whether to clear the alternate grid, reset its
     * margins, home its cursor, and clear its saved-cursor slot before entry.
     */
    public fun enterAltBufferWithoutCursorSave(clearBeforeEnter: Boolean)

    /**
     * Returns to the primary screen buffer without restoring a saved cursor.
     *
     * This supports `CSI ? 47 l` and `CSI ? 1047 l`. Alternate buffer content
     * remains stored and may be reused by a later non-clearing entry.
     */
    public fun exitAltBufferWithoutCursorRestore()

    /**
     * Switches to the alternate screen buffer with cursor save (`CSI ? 1049 h`).
     *
     * Saves the primary cursor position, pen attributes, and origin mode, clears
     * the alternate grid, resets its scroll margins, homes its cursor, and
     * activates it. The alternate buffer has no scrollback history.
     *
     * Re-entering the alternate buffer discards any previous alternate content.
     */
    public fun enterAltBuffer()

    /**
     * Returns to the primary screen buffer with cursor restore (`CSI ? 1049 l`).
     *
     * Restores the primary cursor position, pen attributes, and origin mode
     * saved when [enterAltBuffer] was called. Alternate buffer content is not
     * visible after the switch. The saved position follows primary reflow during
     * a resize. Primary scrollback history is unaffected.
     */
    public fun exitAltBuffer()

    /**
     * Sets the theme-configured color palette for the terminal session.
     *
     * This updates both the default theme palette and the active palette. The
     * host palette's light/dark classification is also used by private DSR 996;
     * application palette overrides do not change that host preference. A
     * changed host palette emits a mode 2031 report when subscribed and allowed,
     * including changes that retain the same light/dark classification.
     *
     * @param palette the theme color palette configuration.
     */
    public fun setThemePalette(palette: io.github.ketraterm.render.api.TerminalColorPalette)

    /**
     * Saves effective indexed and named colors, including dynamic presentation,
     * on a terminal-wide stack of ten entries. A full stack discards its oldest
     * entry. Screen switches, resize, and theme changes preserve saved colors;
     * hard and soft terminal resets clear the stack. Saving does not repaint.
     */
    public fun pushColors()

    /**
     * Restores and removes the most recently saved colors; an empty stack has no effect.
     * The latest host theme remains the source for color resets. Host light/dark
     * preference and bold-as-bright behavior are preserved. An effective change
     * invalidates visible rows without emitting a color-scheme notification;
     * unchanged colors preserve palette identity and render generations.
     */
    public fun popColors()

    /**
     * Updates an individual color index in the active 256-color palette.
     *
     * @param index the color index in range `0..255`.
     * @param color the packed ARGB color value.
     */
    public fun setPaletteColor(
        index: Int,
        color: Int,
    )

    /**
     * Restores indexed colors from the latest host-configured theme in one update.
     *
     * A zero [count] resets the complete indexed table. Otherwise the first [count]
     * entries of [indices] select the colors to restore; invalid indices are ignored.
     * The borrowed array is consumed synchronously and never retained. Dynamic color
     * overrides and other palette settings are preserved. An unchanged reset leaves
     * the effective palette and render generations unchanged.
     *
     * @param indices palette indices to restore in `0..255`.
     * @param count used prefix length in `0..indices.size`, or zero for all indices.
     */
    public fun resetPaletteColors(
        indices: IntArray,
        count: Int = indices.size,
    )

    /**
     * Updates a dynamic target color (foreground, background, or cursor color).
     *
     * @param target the target code (10 for foreground, 11 for background, 12 for cursor).
     * @param color the packed ARGB color value.
     */
    public fun setDynamicColor(
        target: Int,
        color: Int,
    )

    /**
     * Restores one dynamic color from the latest host-configured theme.
     * Other application overrides are preserved; unsupported targets are ignored.
     *
     * @param target 10 for foreground, 11 for background, or 12 for cursor color.
     */
    public fun resetDynamicColor(target: Int)

    /**
     * Applies borrowed OSC 21 color operations in order, without retaining [request].
     * Queries observe preceding operations and share one response in request order.
     * Resets restore the latest theme; dynamic selection and cursor roles retain
     * their dynamic behavior until changed or reset. Application changes do not
     * emit color-scheme notifications.
     *
     * The caller enforces palette permission. [allowResponses] suppresses all
     * query and unknown-key replies without suppressing permitted mutations.
     */
    public fun applyColorRequest(
        request: TerminalColorRequest,
        allowResponses: Boolean,
    )

    /**
     * Toggles urgent bell mode (?1042).
     *
     * @param enabled `true` to enable urgent bell mode, `false` to disable.
     */
    public fun setBellIsUrgent(enabled: Boolean)

    /**
     * Toggles pop on bell mode (?1043).
     *
     * @param enabled `true` to enable pop on bell mode, `false` to disable.
     */
    public fun setPopOnBell(enabled: Boolean)
}
