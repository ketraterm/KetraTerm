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
package io.github.ketraterm.ui.swing.api

import io.github.ketraterm.render.api.TerminalRenderUnderline
import io.github.ketraterm.ui.swing.input.hyperlinkNavigationModifierMask
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.awt.Cursor
import java.awt.event.InputEvent
import java.awt.event.KeyEvent

class SwingTerminalHyperlinkLifecycleTest {
    @Test
    fun `reporting setting refreshes a stationary hyperlink without changing terminal modes`() {
        SwingTerminalHyperlinkLifecycleFixture().use { fixture ->
            fixture.awaitHyperlink()
            fixture.movePointer(1)
            fixture.setMouseReporting(true)
            assertEquals(Cursor.DEFAULT_CURSOR, fixture.cursorType())
            fixture.allowMouseReporting(false)
            assertEquals(Cursor.HAND_CURSOR, fixture.cursorType())
            fixture.allowMouseReporting(true)
            assertEquals(Cursor.DEFAULT_CURSOR, fixture.cursorType())
        }
    }

    @Test
    fun `tracking direct click opens once and consumes release without sending mouse reports`() {
        SwingTerminalHyperlinkLifecycleFixture().use { fixture ->
            fixture.awaitHyperlink()
            fixture.setMouseReporting(true)
            fixture.movePointer(1)
            fixture.clearInputWrites()
            fixture.clickLink(0)
            fixture.settle()
            assertEquals(listOf(SwingTerminalHyperlinkLifecycleFixture.URL), fixture.openedTargets())
        }
    }

    @Test
    fun `tracking non-link click continues to reach terminal mouse reporting`() {
        SwingTerminalHyperlinkLifecycleFixture().use { fixture ->
            fixture.awaitHyperlink()
            fixture.setMouseReporting(true)
            fixture.clickAt(1, fixture.height() - 1)
            fixture.settle()
            assertTrue(fixture.openedTargets().isEmpty())
        }
    }

    @Test
    fun `tracking direct link drag forms selection and never opens even dragged back`() {
        SwingTerminalHyperlinkLifecycleFixture().use { fixture ->
            fixture.awaitHyperlink()
            fixture.setMouseReporting(true)
            fixture.clearInputWrites()
            fixture.mousePress(1, 1, 0)
            fixture.mouseDrag(120, 1)
            fixture.mouseRelease(120, 1)
            fixture.settle()
            assertTrue(fixture.openedTargets().isEmpty(), "drag must cancel link activation")
            val selected = fixture.selectedText()
            assertNotNull(selected)
            assertTrue(selected!!.contains("https://"), "drag on a DIRECT link still selects text: $selected")

            fixture.mousePress(1, 1, 0)
            fixture.mouseDrag(120, 1)
            fixture.mouseDrag(1, 1)
            fixture.mouseRelease(1, 1)
            fixture.settle()
            assertTrue(fixture.openedTargets().isEmpty(), "dragging back to the press point still cancels activation")
        }
    }

    @Test
    fun `tracking modifier link without navigation modifier keeps mouse tracking path`() {
        SwingTerminalHyperlinkLifecycleFixture(activation = SwingHyperlinkActivation.MODIFIER).use { fixture ->
            fixture.awaitHyperlink()
            fixture.setMouseReporting(true)
            fixture.clearInputWrites()
            fixture.clickLink(0)
            fixture.settle()
            assertTrue(fixture.openedTargets().isEmpty())

            fixture.clearInputWrites()
            fixture.clickLink(hyperlinkNavigationModifierMask)
            fixture.settle()
            assertEquals(listOf(SwingTerminalHyperlinkLifecycleFixture.URL), fixture.openedTargets())
        }
    }

    @Test
    fun `Cmd click preserves an existing selection while opening the tracked link`() {
        SwingTerminalHyperlinkLifecycleFixture().use { fixture ->
            fixture.awaitHyperlink()
            fixture.setMouseReporting(true)
            fixture.copyAllText()
            val before = fixture.selectedText()
            assertNotNull(before)
            fixture.clearInputWrites()
            fixture.clickLink(hyperlinkNavigationModifierMask)
            fixture.settle()
            assertEquals(listOf(SwingTerminalHyperlinkLifecycleFixture.URL), fixture.openedTargets())
            assertEquals(before, fixture.selectedText(), "modifier activation must preserve the existing selection")
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `discovered id reallocation during press still opens the same link once`(withModifier: Boolean) {
        val modifiers = if (withModifier) hyperlinkNavigationModifierMask else 0
        SwingTerminalHyperlinkLifecycleFixture().use { fixture ->
            fixture.awaitHyperlink()
            fixture.movePointer(1, 1, modifiers)
            val idBefore = fixture.hoveredHyperlinkId()
            assertTrue(idBefore < 0, "hovered id was $idBefore")
            fixture.setMouseReporting(true)
            fixture.mousePress(1, 1, modifiers)
            // Changing unrelated text on the link line re-detects the same URL at the same
            // source range under a newly allocated discovered ID.
            fixture.appendOutput("x")
            fixture.settle()
            val idAfter = fixture.hoveredHyperlinkId()
            assertNotEquals(idBefore, idAfter, "new frame reallocated the discovered occurrence ID")
            fixture.mouseRelease(1, 1, modifiers)
            fixture.settle()
            assertEquals(listOf(SwingTerminalHyperlinkLifecycleFixture.URL), fixture.openedTargets())
        }
    }

    @Test
    fun `discovered link opens in alternate buffer and cancels across buffer switch or rebind`() {
        SwingTerminalHyperlinkLifecycleFixture().use { fixture ->
            fixture.awaitHyperlink()
            fixture.replaceOutput("\u001b[?1049h" + SwingTerminalHyperlinkLifecycleFixture.URL)
            fixture.awaitHyperlink()
            fixture.clickLink(0)
            fixture.settle()
            assertEquals(listOf(SwingTerminalHyperlinkLifecycleFixture.URL), fixture.openedTargets())
        }
        SwingTerminalHyperlinkLifecycleFixture().use { fixture ->
            fixture.awaitHyperlink()
            fixture.mousePress(1, 1, 0)
            fixture.replaceOutput("\u001b[?1049h" + SwingTerminalHyperlinkLifecycleFixture.URL)
            fixture.awaitHyperlink()
            fixture.mouseRelease(1, 1, 0)
            fixture.settle()
            assertTrue(fixture.openedTargets().isEmpty(), "buffer switch between press and release cancels activation")
        }
        SwingTerminalHyperlinkLifecycleFixture().use { fixture ->
            fixture.awaitHyperlink()
            fixture.mousePress(1, 1, 0)
            fixture.unbind()
            fixture.rebind()
            fixture.awaitHyperlink()
            fixture.mouseRelease(1, 1, 0)
            fixture.settle()
            assertTrue(fixture.openedTargets().isEmpty(), "rebinding between press and release cancels activation")
        }
    }

    @Test
    fun `OSC8 activation setting updates stationary feedback and actual click eligibility`() {
        SwingTerminalHyperlinkLifecycleFixture().use { fixture ->
            fixture.awaitHyperlink()
            val uri = "https://example.com/configured"
            fixture.replaceOutput("\u001b]8;;$uri\u0007OSC8 link\u001b]8;;\u0007")
            fixture.movePointer(1)
            assertEquals(Cursor.DEFAULT_CURSOR, fixture.cursorType())
            fixture.clickLink()
            assertTrue(fixture.openedTargets().isEmpty())
            fixture.reloadOsc8Activation(SwingHyperlinkActivation.DIRECT)
            assertEquals(Cursor.HAND_CURSOR, fixture.cursorType())
            fixture.clickLink()
            assertEquals(listOf(uri), fixture.openedTargets())
            fixture.reloadOsc8Activation(SwingHyperlinkActivation.MODIFIER)
            assertEquals(Cursor.DEFAULT_CURSOR, fixture.cursorType())
            fixture.clickLink()
            assertEquals(listOf(uri), fixture.openedTargets())
            fixture.clickLink(hyperlinkNavigationModifierMask)
            assertEquals(listOf(uri, uri), fixture.openedTargets())
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `consecutive mouse moves within a prepared link preserve the hand cursor`(osc8: Boolean) {
        SwingTerminalHyperlinkLifecycleFixture().use { fixture ->
            fixture.awaitHyperlink()
            if (osc8) {
                fixture.replaceOutput("\u001b]8;id=cursor;https://example.com/osc8\u0007OSC8 link\u001b]8;;\u0007")
            }
            fixture.movePointer(400)
            assertEquals(Cursor.DEFAULT_CURSOR, fixture.cursorType())
            for (modifiers in listOf(0, hyperlinkNavigationModifierMask)) {
                for (x in 1..4) {
                    fixture.movePointer(x, modifiers = modifiers)
                    assertEquals(
                        if (!osc8 ||
                            modifiers != 0
                        ) {
                            Cursor.HAND_CURSOR
                        } else {
                            Cursor.DEFAULT_CURSOR
                        },
                        fixture.cursorType(),
                        "Move $x within the same prepared occurrence",
                    )
                }
            }
            fixture.movePointer(400)
            assertEquals(Cursor.DEFAULT_CURSOR, fixture.cursorType())
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `mouse reporting reconciles stationary links and preserves Shift override`(osc8: Boolean) {
        SwingTerminalHyperlinkLifecycleFixture().use { fixture ->
            fixture.awaitHyperlink()
            if (osc8) fixture.replaceOutput("\u001b]8;id=cursor;https://example.com/osc8\u0007OSC8 link\u001b]8;;\u0007")
            val navigation = if (osc8) hyperlinkNavigationModifierMask else 0
            fixture.movePointer(1, modifiers = navigation)
            assertEquals(Cursor.HAND_CURSOR, fixture.cursorType())
            fixture.setMouseReporting(true)
            assertEquals(Cursor.DEFAULT_CURSOR, fixture.cursorType(), "Mode changes suppress a stationary hyperlink")
            fixture.focus(false)
            fixture.focus(true)
            assertEquals(Cursor.DEFAULT_CURSOR, fixture.cursorType(), "Focus return respects application mouse reporting")
            fixture.keyModifier(KeyEvent.VK_SHIFT, pressed = true, modifiers = InputEvent.SHIFT_DOWN_MASK or navigation)
            assertEquals(Cursor.HAND_CURSOR, fixture.cursorType(), "Shift restores UI interaction without pointer motion")
            fixture.movePointer(2, modifiers = InputEvent.SHIFT_DOWN_MASK or navigation)
            fixture.requestFrame()
            fixture.settle()
            assertEquals(Cursor.HAND_CURSOR, fixture.cursorType(), "Frames preserve the remembered Shift override")
            fixture.keyModifier(KeyEvent.VK_SHIFT, pressed = false, modifiers = navigation)
            assertEquals(Cursor.DEFAULT_CURSOR, fixture.cursorType())
            fixture.movePointer(3, modifiers = navigation)
            assertEquals(Cursor.DEFAULT_CURSOR, fixture.cursorType())
            fixture.setMouseReporting(false)
            assertEquals(Cursor.HAND_CURSOR, fixture.cursorType(), "Disabling reporting restores the latest pointer position")
        }
    }

    @Test
    fun `application Shift capture reconciles stationary hyperlink hover`() {
        SwingTerminalHyperlinkLifecycleFixture().use { fixture ->
            fixture.awaitHyperlink()
            fixture.setMouseReporting(true)
            fixture.keyModifier(KeyEvent.VK_SHIFT, pressed = true, modifiers = InputEvent.SHIFT_DOWN_MASK)
            fixture.movePointer(1, modifiers = InputEvent.SHIFT_DOWN_MASK)
            assertEquals(Cursor.HAND_CURSOR, fixture.cursorType())
            fixture.setShiftMouseCapture(true)
            assertEquals(Cursor.DEFAULT_CURSOR, fixture.cursorType())
            fixture.requestFrame()
            fixture.settle()
            assertEquals(Cursor.DEFAULT_CURSOR, fixture.cursorType())
            fixture.setShiftMouseCapture(false)
            assertEquals(Cursor.HAND_CURSOR, fixture.cursorType())
            fixture.allowMouseReporting(false)
            fixture.setShiftMouseCapture(true)
            assertEquals(Cursor.HAND_CURSOR, fixture.cursorType())
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `implicit link paints ordinary hover and modifier activation across its whole occurrence`(osc8: Boolean) {
        val hoverColor = 0xff668877.toInt()
        val activeColor = 0xffff00ff.toInt()
        val presentation =
            SwingHyperlinkPresentation(
                normal = SwingHyperlinkStyle(underlineStyle = TerminalRenderUnderline.NONE),
                hovered = SwingHyperlinkStyle(underlineArgb = hoverColor, underlineStyle = TerminalRenderUnderline.SINGLE),
                active = SwingHyperlinkStyle(underlineArgb = activeColor, underlineStyle = TerminalRenderUnderline.SINGLE),
            )
        SwingTerminalHyperlinkLifecycleFixture(
            presentation = presentation,
            activation = SwingHyperlinkActivation.MODIFIER,
            osc8Presentation = if (osc8) presentation else null,
        ).use { fixture ->
            fixture.awaitHyperlink()
            if (osc8) {
                fixture.replaceOutput(
                    "\u001b]8;id=style;https://example.com/osc8\u0007${SwingTerminalHyperlinkLifecycleFixture.URL}\u001b]8;;\u0007",
                )
            }
            fixture.movePointer(400)
            val outside = fixture.firstRowUnderlinePixels()
            assertEquals(0, outside.count { it == activeColor })
            for (x in 1..4) {
                fixture.movePointer(x)
                assertEquals(Cursor.DEFAULT_CURSOR, fixture.cursorType())
            }
            val hovered = fixture.firstRowUnderlinePixels()
            assertTrue(hovered.all { it == hoverColor }, "Ordinary hover must underline the complete published occurrence")
            for (x in 1..4) {
                fixture.movePointer(x, modifiers = hyperlinkNavigationModifierMask)
                assertEquals(Cursor.HAND_CURSOR, fixture.cursorType())
            }
            val active = fixture.firstRowUnderlinePixels()
            assertTrue(active.all { it == activeColor }, "The complete published occurrence must render its active underline")
            val navigationKey = if (hyperlinkNavigationModifierMask == InputEvent.META_DOWN_MASK) KeyEvent.VK_META else KeyEvent.VK_CONTROL
            fixture.keyModifier(navigationKey, pressed = false, modifiers = 0)
            assertEquals(Cursor.DEFAULT_CURSOR, fixture.cursorType())
            assertArrayEquals(
                hovered,
                fixture.firstRowUnderlinePixels(),
                "Releasing the modifier restores ordinary hover without mouse movement",
            )
            fixture.movePointer(400)
            assertArrayEquals(outside, fixture.firstRowUnderlinePixels(), "Leaving the link removes hover decoration")
        }
    }

    @Test
    fun `OSC8 settings refresh changes decorations without enabling an unmodified hand cursor`() {
        SwingTerminalHyperlinkLifecycleFixture().use { fixture ->
            fixture.awaitHyperlink()
            fixture.replaceOutput("\u001b]8;id=style;https://example.com/osc8\u0007OSC8 link\u001b]8;;\u0007")
            fixture.movePointer(1)
            assertEquals(Cursor.DEFAULT_CURSOR, fixture.cursorType())
            val resting = fixture.firstRowUnderlinePixels()
            val implicit = SwingHyperlinkPresentation(normal = SwingHyperlinkStyle(underlineStyle = TerminalRenderUnderline.NONE))
            fixture.reloadOsc8Presentation(implicit)
            assertEquals(Cursor.DEFAULT_CURSOR, fixture.cursorType())
            assertFalse(resting.contentEquals(fixture.firstRowUnderlinePixels()))
            fixture.movePointer(1, modifiers = hyperlinkNavigationModifierMask)
            assertEquals(Cursor.HAND_CURSOR, fixture.cursorType())
            fixture.movePointer(1)
            fixture.reloadOsc8Presentation(null)
            assertEquals(Cursor.DEFAULT_CURSOR, fixture.cursorType())
        }
    }

    @Test
    fun `prompt marker and hyperlink cursor ownership survives entry exit and unchanged marker rows`() {
        val gutter = 16
        SwingTerminalHyperlinkLifecycleFixture(gutterWidth = gutter).use { fixture ->
            fixture.awaitHyperlink()
            fixture.markFirstRowAsCompletedCommand()
            fixture.movePointer(gutter + 1)
            assertEquals(Cursor.HAND_CURSOR, fixture.cursorType())
            fixture.movePointer(gutter + 2)
            assertEquals(Cursor.HAND_CURSOR, fixture.cursorType())
            fixture.movePointer(1)
            assertEquals(Cursor.HAND_CURSOR, fixture.cursorType())
            fixture.movePointer(2)
            assertEquals(Cursor.HAND_CURSOR, fixture.cursorType())
            fixture.setMouseReporting(true)
            assertEquals(Cursor.HAND_CURSOR, fixture.cursorType(), "Prompt gutter retains priority over application mouse reporting")
            fixture.setMouseReporting(false)
            fixture.focus(false)
            assertEquals(Cursor.DEFAULT_CURSOR, fixture.cursorType())
            fixture.focus(true)
            assertEquals(Cursor.HAND_CURSOR, fixture.cursorType())
            fixture.movePointer(gutter + 1)
            assertEquals(Cursor.HAND_CURSOR, fixture.cursorType())
            fixture.movePointer(gutter + 2)
            assertEquals(Cursor.HAND_CURSOR, fixture.cursorType())
            fixture.movePointer(400)
            assertEquals(Cursor.DEFAULT_CURSOR, fixture.cursorType())
        }
    }

    @Test
    fun `detected menu keeps action and copy URI after output replacement and rebinding`() {
        SwingTerminalHyperlinkLifecycleFixture().use { f ->
            f.awaitHyperlink()
            val captured = f.captureHyperlink()
            f.replaceOutput("plain")
            assertFalse(f.observation().hasHyperlink)
            f.unbind()
            f.rebind()
            f.settle()
            assertTrue(f.openCaptured(captured))
            assertEquals(SwingTerminalHyperlinkLifecycleFixture.URL, f.copyCaptured(captured))
            assertEquals(listOf(SwingTerminalHyperlinkLifecycleFixture.URL), f.openedTargets())
        }
    }

    @Test
    fun `OSC8 menu keeps original target after registry reset and replacement`() {
        SwingTerminalHyperlinkLifecycleFixture().use { f ->
            f.awaitHyperlink()
            val original = "https://example.com/original"
            f.replaceOutput("\u001b]8;id=menu;$original\u0007old\u001b]8;;\u0007")
            val captured = f.captureHyperlink()
            f.replaceOutput("\u001bc\u001b]8;id=menu;https://example.com/replaced\u0007new\u001b]8;;\u0007")
            assertTrue(f.openCaptured(captured))
            assertEquals(original, f.copyCaptured(captured))
            assertEquals(listOf(original), f.openedTargets())
        }
    }

    @Test
    fun `published detected link exposes its full target through the host menu`() {
        SwingTerminalHyperlinkLifecycleFixture().use { fixture ->
            fixture.awaitHyperlink()

            assertTrue(fixture.observation().hasHyperlink)
            assertTrue(fixture.openHyperlink())
            assertEquals(listOf(SwingTerminalHyperlinkLifecycleFixture.URL), fixture.openedTargets())
        }
    }

    @Test
    fun `focus round trip preserves detected activation without terminal output`() {
        SwingTerminalHyperlinkLifecycleFixture().use { fixture ->
            fixture.awaitHyperlink()
            val initial = fixture.observation()
            assertEquals(Cursor.HAND_CURSOR, fixture.cursorType())

            fixture.focus(false)
            assertEquals(Cursor.DEFAULT_CURSOR, fixture.cursorType())
            fixture.focus(true)

            val returned = fixture.observation()
            assertEquals(initial.contentGeneration, returned.contentGeneration)
            assertTrue(returned.hasHyperlink)
            assertEquals(initial.detectorCalls, returned.detectorCalls)
            assertEquals(Cursor.HAND_CURSOR, fixture.cursorType())
            assertTrue(fixture.openHyperlink())
            assertEquals(listOf(SwingTerminalHyperlinkLifecycleFixture.URL), fixture.openedTargets())
        }
    }

    @Test
    fun `reattachment restores prepared links and stationary hover without another frame`() {
        SwingTerminalHyperlinkLifecycleFixture().use { fixture ->
            fixture.awaitHyperlink()
            val initial = fixture.observation()

            fixture.detach()
            assertFalse(fixture.observation().displayable)
            assertTrue(fixture.observation().bound)
            fixture.attach()

            val attached = fixture.observation()
            assertTrue(attached.displayable)
            assertTrue(attached.bound)
            assertEquals(initial.contentGeneration, attached.contentGeneration)
            assertEquals(SwingTerminalHyperlinkLifecycleFixture.URL, fixture.copyAllText())

            assertTrue(attached.hasHyperlink)
            assertEquals(initial.detectorCalls, attached.detectorCalls)
            assertEquals(Cursor.HAND_CURSOR, fixture.cursorType())
            assertTrue(fixture.openHyperlink())
            assertEquals(listOf(SwingTerminalHyperlinkLifecycleFixture.URL), fixture.openedTargets())
        }
    }

    @Test
    fun `hiding preserves pending discovery and showing reconciles the stationary pointer`() {
        SwingTerminalHyperlinkLifecycleFixture().use { fixture ->
            fixture.show(false)
            fixture.settle()
            val hidden = fixture.observation()
            assertTrue(hidden.hasHyperlink)
            fixture.show(true)
            assertEquals(hidden.detectorCalls, fixture.observation().detectorCalls)
            assertEquals(Cursor.HAND_CURSOR, fixture.cursorType())
            assertTrue(fixture.openHyperlink())
        }
    }

    @Test
    fun `returning with the pointer outside removes stale hover`() {
        SwingTerminalHyperlinkLifecycleFixture().use { fixture ->
            fixture.awaitHyperlink()
            fixture.focus(false)
            fixture.pointerOutside()
            fixture.focus(true)
            assertEquals(Cursor.DEFAULT_CURSOR, fixture.cursorType())
            assertTrue(fixture.observation().hasHyperlink)
        }
    }

    @Test
    fun `unbind before worker dispatch releases the slot and rebinding still discovers`() {
        SwingTerminalHyperlinkLifecycleFixture().use { fixture ->
            fixture.unbind()
            fixture.settle()
            assertEquals(0, fixture.observation().detectorCalls)
            fixture.rebind()
            fixture.awaitHyperlink()
            assertTrue(fixture.openHyperlink())
        }
    }

    companion object {
        /** Diagnostic trace only: missing links are observations, never expected regression-test behavior. */
        @JvmStatic
        fun main(args: Array<String>) {
            SwingTerminalHyperlinkLifecycleFixture().use { fixture ->
                fixture.awaitHyperlink()
                println("initial: ${fixture.observation()}")
                fixture.focus(false)
                fixture.focus(true)
                println("focus-return-without-frame: ${fixture.observation()}")
                fixture.detach()
                println("detached: ${fixture.observation()}")
                fixture.attach()
                println("reattached-before-frame: ${fixture.observation()}")
                fixture.requestFrame()
                fixture.awaitHyperlink()
                println("after-explicit-frame: ${fixture.observation()}")
            }
        }
    }
}
