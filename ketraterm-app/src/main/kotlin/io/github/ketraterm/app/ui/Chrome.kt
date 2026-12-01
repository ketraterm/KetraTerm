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

import io.github.ketraterm.render.api.TerminalColorPalette
import io.github.ketraterm.ui.swing.host.SwingTerminalSearchColors
import java.awt.Color
import javax.swing.UIManager
import javax.swing.plaf.ColorUIResource
import kotlin.math.pow

private data class ChromeColors(
    val surface: Color,
    val topBarBackground: Color,
    val terminalBackground: Color,
    val tabSelectedBackground: Color,
    val tabHoverBackground: Color,
    val popupBackground: Color,
    val controlBackground: Color,
    val controlHover: Color,
    val controlPressed: Color,
    val textPrimary: Color,
    val textHover: Color,
    val textSecondary: Color,
    val controlText: Color,
    val controlTextDisabled: Color,
    val accent: Color,
    val border: Color,
    val divider: Color,
) {
    companion object {
        fun fallback(): ChromeColors =
            ChromeColors(
                surface = Color(0x18, 0x18, 0x18),
                topBarBackground = Color(0x18, 0x18, 0x18),
                terminalBackground = Color(0x18, 0x18, 0x18),
                tabSelectedBackground = Color(0x18, 0x18, 0x18),
                tabHoverBackground = Color(0x2B, 0x2D, 0x30),
                popupBackground = Color(0x2B, 0x2B, 0x2B),
                controlBackground = Color(0x3C, 0x3C, 0x3C),
                controlHover = Color(0x4A, 0x4A, 0x4A),
                controlPressed = Color(0x55, 0x55, 0x55),
                textPrimary = Color.WHITE,
                textHover = Color(0xDF, 0xE1, 0xE5),
                textSecondary = Color(0xAA, 0xAA, 0xAA),
                controlText = Color(0xCF, 0xD2, 0xD6),
                controlTextDisabled = Color(0x5E, 0x63, 0x6B),
                accent = Color(0x4D, 0xA3, 0xFF),
                border = Color(0x2B, 0x2D, 0x30),
                divider = Color(0xFF, 0xFF, 0xFF, 60),
            )
    }
}

/**
 * Palette-derived visual tokens for the standalone Swing host.
 *
 * The reusable terminal component owns terminal rendering. This host object
 * owns only standalone chrome colors such as tab states and menus.
 */
internal object Chrome {
    const val APP_TITLE = "KetraTerm"

    fun searchColors(): SwingTerminalSearchColors =
        SwingTerminalSearchColors.create {
            it.panelBackground = popupBackground
            it.panelBorder = border
            it.foreground = ensureContrast(textPrimary, controlBackground, MINIMUM_TEXT_CONTRAST)
            it.counterForeground = ensureContrast(textSecondary, popupBackground, MINIMUM_TEXT_CONTRAST)
            it.textFieldBackground = controlBackground
            it.textFieldBorder = border
            it.textFieldFocusBorder = accent
            it.textFieldPlaceholder = ensureContrast(textSecondary, controlBackground, MINIMUM_TEXT_CONTRAST)
            it.searchIconForeground = ensureContrast(controlText, controlBackground, MINIMUM_TEXT_CONTRAST)
            it.buttonHoverBackground = controlHover
            it.buttonPressedBackground = controlPressed
            it.buttonSelectedBackground = accent
            it.buttonSelectedForeground =
                if (contrastRatio(Color.BLACK, accent) >= contrastRatio(Color.WHITE, accent)) Color.BLACK else Color.WHITE
        }

    /** Root window background and deep surface. */
    val surface: Color
        get() = colors.surface

    /** Title bar and tab strip background. */
    val topBarBackground: Color
        get() = colors.topBarBackground

    /** Active terminal content background. */
    val terminalBackground: Color
        get() = colors.terminalBackground

    /** Background of the selected tab. */
    val tabSelectedBackground: Color
        get() = colors.tabSelectedBackground

    /** Background shown when hovering over an unselected tab. */
    val tabHoverBackground: Color
        get() = colors.tabHoverBackground

    /** Popup menu and menu item background. */
    val popupBackground: Color
        get() = colors.popupBackground

    /** Resting background for compact chrome controls. */
    val controlBackground: Color
        get() = colors.controlBackground

    /** Hover background for compact chrome controls. */
    val controlHover: Color
        get() = colors.controlHover

    /** Pressed background for compact chrome controls. */
    val controlPressed: Color
        get() = colors.controlPressed

    /** Primary text used for selected tab labels and active UI elements. */
    val textPrimary: Color
        get() = colors.textPrimary

    /** Hover text used for inactive tabs and controls under the pointer. */
    val textHover: Color
        get() = colors.textHover

    /** Secondary text used for unselected tab labels. */
    val textSecondary: Color
        get() = colors.textSecondary

    /** Text used for enabled compact action icons. */
    val controlText: Color
        get() = colors.controlText

    /** Text used for disabled compact action icons. */
    val controlTextDisabled: Color
        get() = colors.controlTextDisabled

    /** Brand accent. */
    val accent: Color
        get() = colors.accent

    /** Outline and separator color. */
    val border: Color
        get() = colors.border

    /** Subtle divider color for adjacent inactive controls. */
    val divider: Color
        get() = colors.divider

    private var colors = ChromeColors.fallback()

    /**
     * Derives standalone chrome colors from [palette] and updates Swing defaults.
     */
    fun applyPalette(palette: TerminalColorPalette) {
        val bg = Color(palette.defaultBackground, true)
        val fg = Color(palette.defaultForeground, true)
        val isDark = palette.isDark

        val surface = blendColors(bg, fg, if (isDark) 0.09f else 0.10f)
        val tabHoverBackground = blendColors(surface, fg, if (isDark) 0.11f else 0.08f)
        val border = blendColors(surface, fg, if (isDark) 0.22f else 0.26f)
        val textPrimary = ensureContrast(fg, bg, MINIMUM_TEXT_CONTRAST)

        colors =
            ChromeColors(
                surface = surface,
                topBarBackground = surface,
                terminalBackground = bg,
                tabSelectedBackground = bg,
                tabHoverBackground = tabHoverBackground,
                popupBackground = blendColors(surface, fg, 0.10f),
                controlBackground = blendColors(surface, fg, 0.14f),
                controlHover = blendColors(surface, fg, 0.22f),
                controlPressed = blendColors(surface, fg, 0.30f),
                textPrimary = textPrimary,
                textHover = ensureContrast(blendColors(surface, textPrimary, 0.86f), tabHoverBackground, MINIMUM_TEXT_CONTRAST),
                textSecondary = ensureContrast(blendColors(surface, textPrimary, 0.62f), surface, MINIMUM_TEXT_CONTRAST),
                controlText = ensureContrast(blendColors(surface, textPrimary, 0.78f), surface, MINIMUM_TEXT_CONTRAST),
                controlTextDisabled = blendColors(surface, textPrimary, 0.32f),
                accent = Color(palette.selectionBackground, true),
                border = border,
                divider = withAlpha(border, if (isDark) 150 else 190),
            )

        applySwingDefaults()
    }

    /**
     * Applies the current chrome tokens to FlatLaf/Swing defaults.
     */
    private fun applySwingDefaults() {
        fun color(
            key: String,
            value: Color,
        ) {
            UIManager.put(key, ColorUIResource(value))
        }

        val current = colors
        color("TitlePane.background", current.topBarBackground)
        color("TitlePane.foreground", current.textPrimary)
        color("TitlePane.inactiveBackground", current.topBarBackground)
        color("TitlePane.inactiveForeground", current.textSecondary)
        color("TitlePane.borderColor", Color(0, 0, 0, 0))
        color("MenuBar.borderColor", Color(0, 0, 0, 0))
        UIManager.put("MenuBar.margin", java.awt.Insets(0, 0, 0, 0))
        color("Panel.background", current.surface)
        color("Viewport.background", current.surface)
        color("Label.foreground", current.textPrimary)
        color("KetraTerm.secondaryForeground", current.textSecondary)
        color("Separator.foreground", current.border)
        color("Button.background", current.controlBackground)
        color("Button.hoverBackground", current.controlHover)
        color("Button.pressedBackground", current.controlPressed)
        color("Button.foreground", current.textPrimary)
        color("PopupMenu.background", current.popupBackground)
        color("MenuItem.selectionBackground", current.controlHover)
        color("MenuItem.selectionForeground", current.textPrimary)
    }

    /**
     * Returns the WCAG contrast ratio between [foreground] and [background].
     */
    fun contrastRatio(
        foreground: Color,
        background: Color,
    ): Double {
        val lighter = maxOf(relativeLuminance(foreground), relativeLuminance(background))
        val darker = minOf(relativeLuminance(foreground), relativeLuminance(background))
        return (lighter + 0.05) / (darker + 0.05)
    }

    private fun isDarkColor(color: Color): Boolean {
        val luminance = 0.2126 * color.red + 0.7152 * color.green + 0.0722 * color.blue
        return luminance < 128
    }

    private fun blendColors(
        c1: Color,
        c2: Color,
        ratio: Float,
    ): Color {
        val r = (c1.red * (1 - ratio) + c2.red * ratio).toInt().coerceIn(0, 255)
        val g = (c1.green * (1 - ratio) + c2.green * ratio).toInt().coerceIn(0, 255)
        val b = (c1.blue * (1 - ratio) + c2.blue * ratio).toInt().coerceIn(0, 255)
        val a = (c1.alpha * (1 - ratio) + c2.alpha * ratio).toInt().coerceIn(0, 255)
        return Color(r, g, b, a)
    }

    private fun withAlpha(
        color: Color,
        alpha: Int,
    ): Color = Color(color.red, color.green, color.blue, alpha.coerceIn(0, 255))

    private fun ensureContrast(
        foreground: Color,
        background: Color,
        minimumRatio: Double,
    ): Color {
        if (contrastRatio(foreground, background) >= minimumRatio) return foreground
        val target = if (isDarkColor(background)) Color.WHITE else Color.BLACK
        var ratio = 0.20f
        while (ratio <= 1.0f) {
            val candidate = blendColors(foreground, target, ratio)
            if (contrastRatio(candidate, background) >= minimumRatio) return candidate
            ratio += 0.10f
        }
        return target
    }

    private fun relativeLuminance(color: Color): Double =
        0.2126 * linearized(color.red) +
            0.7152 * linearized(color.green) +
            0.0722 * linearized(color.blue)

    private fun linearized(component: Int): Double {
        val channel = component / 255.0
        return if (channel <= 0.03928) {
            channel / 12.92
        } else {
            ((channel + 0.055) / 1.055).pow(2.4)
        }
    }

    private const val MINIMUM_TEXT_CONTRAST = 4.5
}
