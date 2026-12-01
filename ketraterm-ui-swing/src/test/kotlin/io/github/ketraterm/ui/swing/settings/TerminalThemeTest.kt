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
package io.github.ketraterm.ui.swing.settings

import io.github.ketraterm.render.api.TerminalColorPalette
import io.github.ketraterm.ui.swing.render.SwingColors
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class TerminalThemeTest {
    @Test
    fun bundledThemesKeepTextAndCursorReadable() {
        for (theme in TerminalTheme.entries) {
            val palette = theme.createPalette()
            val background = palette.defaultBackground
            val newTheme = theme in newThemes
            assertContrast(theme, "default text", palette.defaultForeground, background, 7.0)
            assertContrast(theme, "selection text", palette.selectionForeground, palette.selectionBackground, if (newTheme) 7.0 else 4.5)
            assertContrast(theme, "selection fill", palette.selectionBackground, background, if (newTheme) 2.0 else 1.4)
            assertContrast(theme, "cursor text", palette.cursorForeground, palette.cursorBackground, 7.0)
            assertContrast(theme, "cursor fill", palette.cursorBackground, background, 3.0)
        }
    }

    @Test
    fun bundledThemesKeepAnsiAccentsLegibleAgainstDefaultBackground() {
        for (theme in TerminalTheme.entries) {
            val palette = theme.createPalette()
            for (index in 1..14) {
                if (index == 7) continue
                assertContrast(theme, "ANSI color $index", palette.indexedColor(index), palette.defaultBackground, 4.5)
            }
            assertContrast(theme, "ANSI black on white", palette.indexedColor(0), palette.indexedColor(7), 4.5)
            assertContrast(theme, "ANSI black on bright white", palette.indexedColor(0), palette.indexedColor(15), 4.5)
        }
    }

    @Test
    fun bundledThemesRetainStandardExtendedIndexedColors() {
        val standardColors = TerminalColorPalette.defaultIndexedColors()
        for (theme in TerminalTheme.entries) {
            val palette = theme.createPalette()
            for (index in 16..255) {
                assertEquals(standardColors[index], palette.indexedColor(index), "${theme.id} ANSI color $index")
            }
        }
    }

    private fun assertContrast(
        theme: TerminalTheme,
        role: String,
        foreground: Int,
        background: Int,
        minimum: Double,
    ) {
        val contrast = SwingColors.contrastRatio(foreground, background)
        assertTrue(contrast >= minimum, "${theme.id} $role contrast was $contrast, expected at least $minimum")
    }

    private companion object {
        val newThemes = setOf(TerminalTheme.MIDNIGHT_INK, TerminalTheme.EMBER, TerminalTheme.GRAPHITE, TerminalTheme.PARCHMENT)
    }
}
