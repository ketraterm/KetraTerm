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
package io.github.ketraterm.app.ui

import com.formdev.flatlaf.FlatDarkLaf
import com.formdev.flatlaf.FlatLightLaf
import io.github.ketraterm.app.KetraTermLookAndFeel
import io.github.ketraterm.ui.swing.settings.TerminalTheme
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.SwingUtilities
import javax.swing.UIManager
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ChromeTest {
    @Test
    fun searchColorsFollowEveryBuiltInTheme() {
        TerminalTheme.entries.forEach { theme ->
            Chrome.applyPalette(theme.createPalette())
            val colors = Chrome.searchColors()
            assertEquals(Chrome.popupBackground, colors.panelBackground)
            assertEquals(Chrome.controlBackground, colors.textFieldBackground)
            assertContrast(theme, "search query", colors.foreground, colors.textFieldBackground)
            assertContrast(theme, "search count", colors.counterForeground, colors.panelBackground)
            assertContrast(theme, "selected search toggle", colors.buttonSelectedForeground, colors.buttonSelectedBackground)
        }
    }

    @Test
    fun builtInThemesDeriveReadableTabText() {
        TerminalTheme.entries.forEach { theme ->
            Chrome.applyPalette(theme.createPalette())

            assertContrast(
                theme = theme,
                label = "selected tab text",
                foreground = Chrome.textPrimary,
                background = Chrome.tabSelectedBackground,
            )
            assertContrast(
                theme = theme,
                label = "hovered tab text",
                foreground = Chrome.textHover,
                background = Chrome.tabHoverBackground,
            )
            assertContrast(
                theme = theme,
                label = "inactive tab text",
                foreground = Chrome.textSecondary,
                background = Chrome.surface,
            )
            assertContrast(
                theme = theme,
                label = "action icon text",
                foreground = Chrome.controlText,
                background = Chrome.surface,
            )
        }
    }

    @Test
    fun builtInThemesSeparateSelectedTabFromTitleBar() {
        TerminalTheme.entries.forEach { theme ->
            Chrome.applyPalette(theme.createPalette())

            val tabContrast = Chrome.contrastRatio(Chrome.tabSelectedBackground, Chrome.surface)
            val borderContrast = Chrome.contrastRatio(Chrome.border, Chrome.surface)

            assertTrue(
                tabContrast >= MINIMUM_SURFACE_CONTRAST,
                "${theme.name} selected tab contrast was $tabContrast",
            )
            assertTrue(
                borderContrast >= MINIMUM_BORDER_CONTRAST,
                "${theme.name} border contrast was $borderContrast",
            )
        }
    }

    @Test
    fun applyPalettePublishesChromeTokensToSwingDefaults() {
        Chrome.applyPalette(TerminalTheme.entries.first().createPalette())

        assertEquals(UIManager.getColor("TitlePane.background"), Chrome.topBarBackground)
        assertEquals(UIManager.getColor("TitlePane.foreground"), Chrome.textPrimary)
        assertEquals(UIManager.getColor("Panel.background"), Chrome.surface)
        assertEquals(UIManager.getColor("Separator.foreground"), Chrome.border)
        assertEquals(UIManager.getColor("MenuItem.selectionBackground"), Chrome.controlHover)
    }

    @Test
    fun lightAndDarkThemesRestyleExistingSwingControls() {
        SwingUtilities.invokeAndWait {
            val previousLookAndFeel = UIManager.getLookAndFeel()
            val dark = TerminalTheme.ONE_DARK
            val light = TerminalTheme.PARCHMENT
            try {
                KetraTermLookAndFeel.applyPalette(dark.createPalette())
                val panel = JPanel()
                val label = JLabel("Settings").also { panel.add(it) }
                assertTrue(UIManager.getLookAndFeel() is FlatDarkLaf)

                KetraTermLookAndFeel.applyPalette(light.createPalette())
                SwingUtilities.updateComponentTreeUI(panel)
                assertTrue(UIManager.getLookAndFeel() is FlatLightLaf)
                assertEquals(Chrome.surface, panel.background)
                assertEquals(Chrome.textPrimary, label.foreground)
                assertContrast(light, label.text, label.foreground, panel.background)

                KetraTermLookAndFeel.applyPalette(dark.createPalette())
                SwingUtilities.updateComponentTreeUI(panel)
                assertTrue(UIManager.getLookAndFeel() is FlatDarkLaf)
                assertEquals(Chrome.surface, panel.background)
                assertEquals(Chrome.textPrimary, label.foreground)
                assertContrast(dark, label.text, label.foreground, panel.background)
            } finally {
                UIManager.setLookAndFeel(previousLookAndFeel)
            }
        }
    }

    private fun assertContrast(
        theme: TerminalTheme,
        label: String,
        foreground: java.awt.Color,
        background: java.awt.Color,
    ) {
        val contrast = Chrome.contrastRatio(foreground, background)
        assertTrue(
            contrast >= MINIMUM_TEXT_CONTRAST,
            "${theme.name} $label contrast was $contrast",
        )
    }

    private companion object {
        private const val MINIMUM_TEXT_CONTRAST = 4.5
        private const val MINIMUM_SURFACE_CONTRAST = 1.08
        private const val MINIMUM_BORDER_CONTRAST = 1.5
    }
}
