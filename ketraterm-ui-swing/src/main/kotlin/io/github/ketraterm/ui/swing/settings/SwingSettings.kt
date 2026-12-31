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

import io.github.ketraterm.core.TerminalBuffers
import io.github.ketraterm.input.policy.PasteControlPolicy
import io.github.ketraterm.render.api.TerminalColorPalette
import io.github.ketraterm.render.api.TerminalRenderCursorShape
import io.github.ketraterm.render.api.TerminalRenderUnderline
import io.github.ketraterm.ui.swing.api.SwingHyperlinkActivation
import io.github.ketraterm.ui.swing.api.SwingHyperlinkPresentation
import io.github.ketraterm.ui.swing.api.SwingHyperlinkStyle
import io.github.ketraterm.ui.swing.suggestion.ExperimentalShellSuggestionsApi
import io.github.ketraterm.ui.swing.suggestion.SwingShellSuggestionAutomaticMode
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.toImmutableList
import java.awt.Font
import java.awt.GraphicsEnvironment
import java.awt.RenderingHints
import java.util.*

/**
 * Immutable Swing terminal UI settings.
 *
 * Padding and fallback collections are immutable values, so [copy] can safely
 * share them. Host-owned font lists are copied into immutable storage at build time. Padding reads never allocate defensive copies.
 *
 * Hosts can replace this value and call
 * [io.github.ketraterm.ui.swing.api.SwingTerminal.reloadSettings] to rebuild metrics and repaint.
 * Use [create] for named construction and [copy] for immutable updates from Kotlin or Java.
 * Builders are temporary caller-owned drafts; snapshots store validated values directly.
 * Scrollback capacity and shell window permissions belong to core creation and host policy.
 *
 * @property font primary terminal font with a finite, positive point size.
 * @property fallbackFonts ordered fonts used by the complex-text renderer when
 * [font] cannot display a Unicode scalar cell or grapheme cluster.
 * @property useSystemFallbackFonts whether the complex-text renderer may use
 * installed system fonts after [fallbackFonts] fail (enabled by default). System font discovery is
 * asynchronous, keeping discovery work outside painting.
 * @property palette resolved terminal color palette.
 * @property columns initial preferred column count, at least [TerminalBuffers.MIN_WIDTH].
 * @property rows initial preferred row count, at least one.
 * @property treatAmbiguousAsWide whether future East Asian Ambiguous
 * codepoints should occupy two terminal cells in core width policy.
 * @property cursorBlinkMillis cursor blink period in milliseconds. A value of
 * zero disables cursor blinking and keeps the cursor visible.
 * @property textAntialiasing value accepted by [RenderingHints.KEY_TEXT_ANTIALIASING].
 * @property fractionalMetrics value accepted by [RenderingHints.KEY_FRACTIONALMETRICS].
 * @property hyperlinkActivationForeground packed ARGB foreground used for the
 * default linked span while hovered and eligible for activation.
 * @property osc8HyperlinkPresentation prepared host styles for terminal-authored OSC 8 links.
 * Null preserves the default dotted underline and activation color. Hosts resolve theme data
 * before constructing this snapshot. Terminal-authored underlines retain priority over link decorations.
 * @property osc8HyperlinkActivation gesture policy for terminal-authored links. Defaults to
 * Ctrl/Cmd activation; DIRECT allows an ordinary primary-button click. The hand cursor and
 * active style follow eligibility, independently of visibility. Activation occurs on release
 * without a selection drag. Detected links carry their own per-result activation policy.
 * @property selectionBackground packed ARGB overlay used for visible terminal
 * selection ranges.
 * @property searchMatchBackground packed ARGB overlay used for non-active
 * search result ranges.
 * @property searchActiveMatchBackground packed ARGB overlay used for the active
 * search result.
 * @property visualBellEnabled whether host BEL events trigger the Swing visual
 * bell overlay.
 * @property visualBellColor packed ARGB color used for the visual bell edge
 * pulse.
 * @property visualBellDurationMillis visual bell fade duration in milliseconds.
 * @property visualBellEdgeThicknessPixels thickness of the visual bell edge
 * bands in component pixels.
 * @property shellIntegrationPromptDotsVisible whether shell-integration prompt
 * dots are painted in the left gutter.
 * @property shellIntegrationPromptDotColor packed ARGB color for normal prompt dots.
 * @property shellIntegrationFailedPromptDotColor packed ARGB color for failed-command prompt dots.
 * @property shellIntegrationPromptDotDiameter prompt-dot diameter in pixels.
 * @property shellIntegrationDecorationGutterWidth pixels reserved between the
 * primary-screen left margin and terminal grid when the bound session has
 * shell-integration decorations.
 * @property shellIntegrationFailedCommandRailsVisible whether failed commands draw a left rail in gutter or divider mode.
 * @property shellIntegrationFailedCommandRailColor packed ARGB color for failed-command rails.
 * @property shellIntegrationFailedCommandRailWidth failed-command rail width in pixels.
 * @property padding primary-screen visual inset around the terminal grid in
 * pixels. Prompt-decoration and scrollbar gutters are component chrome layered
 * outside this margin. The default reserves four pixels above the grid and
 * sticky command header, leaves a small left margin before
 * the prompt gutter, reserves a stable right gutter for the overlay scrollbar,
 * and keeps a small bottom visual spacer.
 * @property alternateScreenPadding configured alternate-screen inset in pixels.
 * Defaults preserve primary total margins for grid sizing. Rendering centers the
 * installed grid in the remaining space, including spare pixels after cell rounding.
 * Explicit overrides are used as exact insets. Like other constructor properties,
 * `copy` preserves explicit padding. Default padding is rebalanced when the prompt
 * presentation mode changes, keeping default grid dimensions equal across buffers.
 * @property pasteControlPolicy paste payload transformation applied before
 * host-bound input emission.
 * @property cursorShape default cursor shape configured for the session.
 * @property lineHeight finite positive vertical line height scaling factor.
 * @property smartSuggestionsEnabled master switch for all shell suggestion requests and presentation.
 * @property shellSuggestionAutomaticMode automatic popup scope; explicit requests ignore this setting.
 * @property shellSuggestionsEnabled whether hosts may request shell suggestion
 * popups automatically. Explicit requests require only [smartSuggestionsEnabled].
 * @property acceptSelectedSuggestionWithEnter whether an unmodified Enter key
 * accepts an already-selected shell suggestion. Enter remains terminal input
 * when the popup has no selection.
 */
public class SwingSettings private constructor(
    builder: Builder,
) {
    /** Creates a validated snapshot with default values. */
    public constructor() : this(Builder())

    public val font: Font = builder.font
    public val fallbackFonts: ImmutableList<Font> = builder.fallbackFonts.toImmutableList()
    public val useSystemFallbackFonts: Boolean = builder.useSystemFallbackFonts
    public val palette: TerminalColorPalette = builder.palette
    public val columns: Int = builder.columns
    public val rows: Int = builder.rows
    public val treatAmbiguousAsWide: Boolean = builder.treatAmbiguousAsWide
    public val cursorBlinkMillis: Int = builder.cursorBlinkMillis
    public val textAntialiasing: Any = builder.textAntialiasing
    public val fractionalMetrics: Any = builder.fractionalMetrics
    public val hyperlinkActivationForeground: Int = builder.hyperlinkActivationForeground

    /** Focused selection colors. An untouched default uses the palette-aware selection fill. Permitted terminal overrides take precedence per role. */
    public val selectionStyle: SwingSelectionStyle = builder.selectionStyle

    internal val selectionStyleConfigured: Boolean = builder.selectionStyleConfigured

    /** Unfocused selection colors; null inherits [selectionStyle], including text preservation. */
    public val inactiveSelectionStyle: SwingSelectionStyle? = builder.inactiveSelectionStyle

    /**
     * Minimum text contrast against the composed cell background, finite and in 1..21.
     * The default 3 preserves the prior adjustment. Set 1 to disable it. Higher values adjust text toward black/white,
     * using the best achievable contrast when the requested ratio is impossible.
     * Concealed text, graphical shading, images, and intrinsic emoji colors are preserved.
     */
    public val minimumContrastRatio: Double = builder.minimumContrastRatio

    /**
     * Faint text intensity, finite and in 0..1. Default 0.5 blends text halfway toward its
     * displayed background; 1 disables faintness. Explicit link/search/selection text colors replace
     * faint text. Enabled minimum contrast is applied afterwards and can increase visibility.
     */
    public val faintOpacity: Double = if (builder.faintOpacity == 0.0) 0.0 else builder.faintOpacity

    /** Convenience access to [selectionStyle]'s background ARGB value; the untouched default is palette-aware when painted. */
    public val selectionBackground: Int get() = selectionStyle.background

    /** Normal search matches. By default only the existing translucent yellow fill is applied. */
    public val searchMatchStyle: SwingSearchMatchStyle = builder.searchMatchStyle

    /**
     * Active search result, independent of [searchMatchStyle]. Null text/border colors inherit
     * underlying text/omit the border; they do not inherit the normal match's overrides.
     */
    public val searchActiveMatchStyle: SwingSearchMatchStyle = builder.searchActiveMatchStyle

    /** Convenience access to [searchMatchStyle]'s background ARGB value. */
    public val searchMatchBackground: Int get() = searchMatchStyle.background

    /** Convenience access to [searchActiveMatchStyle]'s background ARGB value. */
    public val searchActiveMatchBackground: Int get() = searchActiveMatchStyle.background
    public val visualBellEnabled: Boolean = builder.visualBellEnabled
    public val visualBellColor: Int = builder.visualBellColor
    public val visualBellDurationMillis: Int = builder.visualBellDurationMillis
    public val visualBellEdgeThicknessPixels: Int = builder.visualBellEdgeThicknessPixels

    /**
     * Presentation of known prompt boundaries on the primary screen. Defaults to gutter markers.
     * Dividers reserve one cell height per prompt in the view without changing terminal rows.
     * The alternate screen never displays prompt decorations.
     */
    public val promptDecoration: SwingPromptDecoration = builder.promptDecoration

    /** Repeats the original styled prompt/input row above output when that input has scrolled away. */
    public val stickyCommandHeadersEnabled: Boolean = builder.stickyCommandHeadersEnabled

    public val shellIntegrationPromptDotsVisible: Boolean = builder.shellIntegrationPromptDotsVisible
    public val shellIntegrationPromptDotColor: Int = builder.shellIntegrationPromptDotColor
    public val shellIntegrationFailedPromptDotColor: Int = builder.shellIntegrationFailedPromptDotColor

    /** Hovered normal prompt dot ARGB, or null to retain its normal color. Gutter mode only. */
    public val shellIntegrationPromptDotHoverColor: Int? = builder.shellIntegrationPromptDotHoverColor

    /** Hovered failed-command prompt dot ARGB, or null to retain its failed color. Gutter mode only. */
    public val shellIntegrationFailedPromptDotHoverColor: Int? = builder.shellIntegrationFailedPromptDotHoverColor

    /**
     * Hover halo behind a normal prompt dot, as exact ARGB. Null uses the hovered dot's RGB
     * with alpha 0x52. Zero alpha suppresses the halo. Gutter mode only.
     */
    public val shellIntegrationPromptDotHoverHaloColor: Int? = builder.shellIntegrationPromptDotHoverHaloColor

    /**
     * Hover halo behind a failed-command prompt dot, as exact ARGB. Null uses the hovered dot's
     * RGB with alpha 0x52. Independent of the normal halo and failed-command rail. Gutter mode only.
     */
    public val shellIntegrationFailedPromptDotHoverHaloColor: Int? = builder.shellIntegrationFailedPromptDotHoverHaloColor

    /**
     * Prompt divider rule ARGB, or null to use the terminal default foreground RGB with alpha
     * 0x30. Zero alpha hides the rule without removing its reserved band. Divider mode only.
     */
    public val shellIntegrationPromptDividerColor: Int? = builder.shellIntegrationPromptDividerColor

    /**
     * Hovered prompt divider rule ARGB. Null independently uses the terminal default foreground
     * RGB with alpha 0x70; it does not inherit [shellIntegrationPromptDividerColor]. Divider mode only.
     */
    public val shellIntegrationPromptDividerHoverColor: Int? = builder.shellIntegrationPromptDividerHoverColor

    public val shellIntegrationPromptDotDiameter: Int = builder.shellIntegrationPromptDotDiameter
    public val shellIntegrationDecorationGutterWidth: Int = builder.shellIntegrationDecorationGutterWidth
    public val shellIntegrationFailedCommandRailsVisible: Boolean = builder.shellIntegrationFailedCommandRailsVisible
    public val shellIntegrationFailedCommandRailColor: Int = builder.shellIntegrationFailedCommandRailColor
    public val shellIntegrationFailedCommandRailWidth: Int = builder.shellIntegrationFailedCommandRailWidth
    public val padding: SwingPadding = builder.padding
    internal val automaticAlternateScreenPadding: Boolean = builder.usesAutomaticAlternatePadding
    public val alternateScreenPadding: SwingPadding =
        builder.resolvedAlternatePadding ?: balancedAlternatePadding(
            builder.padding,
            if (builder.promptDecoration != SwingPromptDecoration.NONE) builder.shellIntegrationDecorationGutterWidth else 0,
        )
    private val alternateScreenPaddingWithoutPromptGutter: SwingPadding =
        if (automaticAlternateScreenPadding) balancedAlternatePadding(padding, 0) else alternateScreenPadding

    internal fun alternateScreenPaddingForPromptGutter(available: Boolean): SwingPadding =
        if (available) alternateScreenPadding else alternateScreenPaddingWithoutPromptGutter

    public val pasteControlPolicy: PasteControlPolicy = builder.pasteControlPolicy
    public val cursorShape: TerminalRenderCursorShape = builder.cursorShape
    public val lineHeight: Float = builder.lineHeight

    /**
     * Adjusts each cell's horizontal advance by signed logical pixels without scaling the font.
     * Defaults to zero. Negative values condense spacing; positive values expand it.
     * Wide characters occupy two adjusted cells. Painting and hit testing share the adjusted width.
     * Text retains its uncondensed glyph-fitting size; existing paint-span clipping still applies.
     * Adjacent glyphs can overlap within a run. Cell-native primitives follow the adjusted cells.
     * At a fixed component width, condensed spacing increases the visible column count.
     * Live sessions resize normally. Closed sessions preserve their final grid and clip columns.
     * Component construction and settings reload validate the resolved font metrics and reject
     * a cell width below one pixel or geometry that exceeds the integer pixel range.
     * Rejected reloads preserve the previous settings and geometry. Settings snapshots alone
     * cannot validate the resulting width before the component resolves its font metrics.
     */
    public val columnSpacing: Int = builder.columnSpacing

    /**
     * Allows application mouse reports from this view. Defaults to true.
     * Disabling preserves terminal modes and permits local selection, links, and menus.
     * Shift restores local interaction unless XTSHIFTESCAPE requests capture.
     * A started button gesture retains its route until release.
     * Alternate-buffer wheel input is controlled separately by [alternateScreenWheelToArrowEnabled].
     */
    public val mouseReportingEnabled: Boolean = builder.mouseReportingEnabled

    /**
     * Converts local wheel motion to arrow keys in the alternate buffer. Defaults to true.
     * Requires application mode 1007 (enabled by default). Application mouse reporting takes priority.
     * Shift bypasses reporting unless XTSHIFTESCAPE requests capture.
     * When false, wheel motion uses local viewport scrolling, allowing unhandled motion to reach the host.
     * Primary-buffer scrolling is unaffected. Reloading a changed value clears partial wheel-to-arrow input.
     */
    public val alternateScreenWheelToArrowEnabled: Boolean = builder.alternateScreenWheelToArrowEnabled

    /**
     * Copies a nonempty selection once when a local primary-button gesture completes.
     * Defaults to false and uses the supplied clipboard handler.
     * The gesture captures this value at press. Programmatic changes never trigger copying.
     * Host suspend callbacks start on the EDT; system access runs on a worker. Asynchronous failures are logged.
     */
    public val copyOnSelection: Boolean = builder.copyOnSelection

    /**
     * Enables paste on a local middle-button press, using [middleClickPasteSource].
     * Defaults to false. Application mouse tracking takes priority; Shift restores local input
     * unless XTSHIFTESCAPE requests capture.
     * Uses the normal paste policy and bracketed-paste handling. Closed sessions do not read the clipboard.
     * Without a [io.github.ketraterm.ui.swing.api.SwingHostServices.middleClickPasteHandler],
     * suspend clipboard callbacks start on the EDT; the system service reads on a worker and failures are logged.
     * A supplied hook owns clipboard access
     * and may complete later. Changing this setting does not cancel requests already issued to a hook.
     */
    public val middleClickPaste: Boolean = builder.middleClickPaste

    /**
     * Clipboard source captured on an enabled local middle-button press. Defaults to [SwingPasteSource.CLIPBOARD].
     * The built-in path reads only this source; unavailable PRIMARY never falls back to the ordinary clipboard.
     * A host paste hook receives the captured source and owns obtaining or declining the text.
     * Keyboard, menu, and programmatic clipboard paste continue using the ordinary clipboard.
     */
    public val middleClickPasteSource: SwingPasteSource = builder.middleClickPasteSource

    @ExperimentalShellSuggestionsApi
    public val smartSuggestionsEnabled: Boolean = builder.smartSuggestionsEnabled

    @ExperimentalShellSuggestionsApi
    public val shellSuggestionsEnabled: Boolean = builder.shellSuggestionsEnabled

    /** Debounce for automatic popup requests in milliseconds; zero requests without a delay. */
    @ExperimentalShellSuggestionsApi
    public val shellSuggestionDebounceMillis: Int = builder.shellSuggestionDebounceMillis

    /** Enables automatic requests from the configured inline provider. Manual requests remain available. */
    @ExperimentalShellSuggestionsApi
    public val inlineShellSuggestionsEnabled: Boolean = builder.inlineShellSuggestionsEnabled

    /** Independent debounce for automatic inline requests in milliseconds; zero requests without a delay. */
    @ExperimentalShellSuggestionsApi
    public val inlineShellSuggestionDebounceMillis: Int = builder.inlineShellSuggestionDebounceMillis

    /** Scope of automatic completion requests; explicit requests remain unrestricted. */
    @ExperimentalShellSuggestionsApi
    public val shellSuggestionAutomaticMode: SwingShellSuggestionAutomaticMode = builder.shellSuggestionAutomaticMode

    @ExperimentalShellSuggestionsApi
    public val acceptSelectedSuggestionWithEnter: Boolean = builder.acceptSelectedSuggestionWithEnter

    /** Colors for the built-in suggestion popup; custom views retain their own presentation policy. */
    @ExperimentalShellSuggestionsApi
    public val shellSuggestionStyle: SwingShellSuggestionStyle = builder.shellSuggestionStyle

    /**
     * Returns to live output when new rows enter history. Disabled by default so reading
     * scrollback keeps its content anchored; admitted typing and paste still reveal live input.
     */
    public val scrollOnOutput: Boolean = builder.scrollOnOutput

    /**
     * Animates local wheel, paging, and row scrolling. Enabled by default. When disabled,
     * destinations apply immediately; precise wheel input still accumulates into whole rows.
     * Reloading with this disabled settles any active animation at its pending destination.
     * Direct scrollbar dragging and explicit scrollback-offset assignments always apply immediately.
     */
    public val smoothScrolling: Boolean = builder.smoothScrolling
    public val osc8HyperlinkPresentation: SwingHyperlinkPresentation? = builder.osc8HyperlinkPresentation
    public val osc8HyperlinkActivation: SwingHyperlinkActivation = builder.osc8HyperlinkActivation

    /** Returns a detached mutable draft. Builders are caller-confined and never retained by snapshots. */
    public fun toBuilder(): Builder = Builder(this)

    /**
     * Configures a fresh draft synchronously and returns a validated immutable snapshot.
     * Exceptions propagate without changing this snapshot. Supplied services remain host-owned.
     */
    public fun copy(configure: java.util.function.Consumer<Builder>): SwingSettings = toBuilder().also { configure.accept(it) }.build()

    /** Mutable construction draft. Not thread-safe; [build] never retains this draft. */
    public class Builder internal constructor(
        private val source: SwingSettings? = null,
    ) {
        internal val usesAutomaticAlternatePadding: Boolean
            get() =
                alternateScreenPadding == null ||
                    source?.automaticAlternateScreenPadding == true &&
                    alternateScreenPadding == source.alternateScreenPadding

        internal val resolvedAlternatePadding: SwingPadding?
            get() = if (usesAutomaticAlternatePadding) null else alternateScreenPadding

        /** Draft value for [SwingSettings.font]; validated when [build] is called. */
        public var font: Font = source?.font ?: defaultTerminalFont()

        /** Draft value for [SwingSettings.fallbackFonts]; validated when [build] is called. */
        public var fallbackFonts: List<Font> = source?.fallbackFonts ?: defaultFallbackFonts()

        /** Draft value for [SwingSettings.useSystemFallbackFonts]; validated when [build] is called. */
        public var useSystemFallbackFonts: Boolean = source?.useSystemFallbackFonts ?: true

        /** Draft value for [SwingSettings.palette]; validated when [build] is called. */
        public var palette: TerminalColorPalette = source?.palette ?: defaultPalette()

        /** Draft value for [SwingSettings.columns]; validated when [build] is called. */
        public var columns: Int = source?.columns ?: 80

        /** Draft value for [SwingSettings.rows]; validated when [build] is called. */
        public var rows: Int = source?.rows ?: 24

        /** Draft value for [SwingSettings.treatAmbiguousAsWide]; validated when [build] is called. */
        public var treatAmbiguousAsWide: Boolean = source?.treatAmbiguousAsWide ?: false

        /** Draft value for [SwingSettings.cursorBlinkMillis]; validated when [build] is called. */
        public var cursorBlinkMillis: Int = source?.cursorBlinkMillis ?: 600

        /** Draft value for [SwingSettings.textAntialiasing]; validated when [build] is called. */
        public var textAntialiasing: Any = source?.textAntialiasing ?: RenderingHints.VALUE_TEXT_ANTIALIAS_LCD_HRGB

        /** Draft value for [SwingSettings.fractionalMetrics]; validated when [build] is called. */
        public var fractionalMetrics: Any = source?.fractionalMetrics ?: RenderingHints.VALUE_FRACTIONALMETRICS_OFF

        /** Draft value for [SwingSettings.hyperlinkActivationForeground]; validated when [build] is called. */
        public var hyperlinkActivationForeground: Int = source?.hyperlinkActivationForeground ?: DEFAULT_HYPERLINK_ACTIVATION_FOREGROUND

        /** Draft value for [SwingSettings.selectionBackground]; validated when [build] is called. */
        public var selectionBackground: Int
            get() = selectionStyle.background
            set(value) {
                selectionStyle = selectionStyle.copy(background = value)
            }

        internal var selectionStyleConfigured: Boolean = source?.selectionStyleConfigured ?: false
            private set

        /** Draft value for [SwingSettings.selectionStyle]. Assigning it makes its background exact. */
        public var selectionStyle: SwingSelectionStyle = source?.selectionStyle ?: SwingSelectionStyle()
            set(value) {
                field = value
                selectionStyleConfigured = true
            }

        /** Restores the palette-aware focused selection default; leaves [inactiveSelectionStyle] unchanged. */
        public fun resetSelectionStyle() {
            selectionStyle = SwingSelectionStyle()
            selectionStyleConfigured = false
        }

        /** Draft value for [SwingSettings.inactiveSelectionStyle]. */
        public var inactiveSelectionStyle: SwingSelectionStyle? = source?.inactiveSelectionStyle

        /** Draft value for [SwingSettings.minimumContrastRatio]. */
        public var minimumContrastRatio: Double = source?.minimumContrastRatio ?: 3.0

        /** Draft value for [SwingSettings.faintOpacity]. */
        public var faintOpacity: Double = source?.faintOpacity ?: 0.5

        /** Draft value for [SwingSettings.searchMatchBackground]; validated when [build] is called. */
        public var searchMatchBackground: Int
            get() = searchMatchStyle.background
            set(value) {
                searchMatchStyle = searchMatchStyle.copy(background = value)
            }

        /** Draft value for [SwingSettings.searchActiveMatchBackground]; validated when [build] is called. */
        public var searchActiveMatchBackground: Int
            get() = searchActiveMatchStyle.background
            set(value) {
                searchActiveMatchStyle = searchActiveMatchStyle.copy(background = value)
            }

        /** Draft value for [SwingSettings.searchMatchStyle]. */
        public var searchMatchStyle: SwingSearchMatchStyle =
            source?.searchMatchStyle ?: SwingSearchMatchStyle(DEFAULT_SEARCH_MATCH_BACKGROUND)

        /** Draft value for [SwingSettings.searchActiveMatchStyle]. */
        public var searchActiveMatchStyle: SwingSearchMatchStyle =
            source?.searchActiveMatchStyle ?: SwingSearchMatchStyle(DEFAULT_SEARCH_ACTIVE_MATCH_BACKGROUND)

        /** Draft value for [SwingSettings.visualBellEnabled]; validated when [build] is called. */
        public var visualBellEnabled: Boolean = source?.visualBellEnabled ?: true

        /** Draft value for [SwingSettings.visualBellColor]; validated when [build] is called. */
        public var visualBellColor: Int = source?.visualBellColor ?: DEFAULT_VISUAL_BELL_COLOR

        /** Draft value for [SwingSettings.visualBellDurationMillis]; validated when [build] is called. */
        public var visualBellDurationMillis: Int = source?.visualBellDurationMillis ?: DEFAULT_VISUAL_BELL_DURATION_MILLIS

        /** Draft value for [SwingSettings.visualBellEdgeThicknessPixels]; validated when [build] is called. */
        public var visualBellEdgeThicknessPixels: Int = source?.visualBellEdgeThicknessPixels ?: DEFAULT_VISUAL_BELL_EDGE_THICKNESS_PIXELS

        /** Draft value for [SwingSettings.promptDecoration]. */
        public var promptDecoration: SwingPromptDecoration = source?.promptDecoration ?: SwingPromptDecoration.GUTTER

        /** Draft value for [SwingSettings.stickyCommandHeadersEnabled]. Defaults to true. */
        public var stickyCommandHeadersEnabled: Boolean = source?.stickyCommandHeadersEnabled ?: true

        /** Draft value for [SwingSettings.shellIntegrationPromptDotsVisible]. */
        public var shellIntegrationPromptDotsVisible: Boolean = source?.shellIntegrationPromptDotsVisible ?: true

        /** Draft value for [SwingSettings.shellIntegrationPromptDotColor]; validated when [build] is called. */
        public var shellIntegrationPromptDotColor: Int =
            source?.shellIntegrationPromptDotColor ?: DEFAULT_SHELL_INTEGRATION_PROMPT_DOT_COLOR

        /** Draft value for [SwingSettings.shellIntegrationFailedPromptDotColor]; validated when [build] is called. */
        public var shellIntegrationFailedPromptDotColor: Int =
            source?.shellIntegrationFailedPromptDotColor ?: DEFAULT_SHELL_INTEGRATION_FAILED_PROMPT_DOT_COLOR

        /** Draft value for [SwingSettings.shellIntegrationPromptDotHoverColor]. */
        public var shellIntegrationPromptDotHoverColor: Int? = source?.shellIntegrationPromptDotHoverColor

        /** Draft value for [SwingSettings.shellIntegrationFailedPromptDotHoverColor]. */
        public var shellIntegrationFailedPromptDotHoverColor: Int? = source?.shellIntegrationFailedPromptDotHoverColor

        /** Draft value for [SwingSettings.shellIntegrationPromptDotHoverHaloColor]. */
        public var shellIntegrationPromptDotHoverHaloColor: Int? = source?.shellIntegrationPromptDotHoverHaloColor

        /** Draft value for [SwingSettings.shellIntegrationFailedPromptDotHoverHaloColor]. */
        public var shellIntegrationFailedPromptDotHoverHaloColor: Int? = source?.shellIntegrationFailedPromptDotHoverHaloColor

        /** Draft value for [SwingSettings.shellIntegrationPromptDividerColor]. */
        public var shellIntegrationPromptDividerColor: Int? = source?.shellIntegrationPromptDividerColor

        /** Draft value for [SwingSettings.shellIntegrationPromptDividerHoverColor]. */
        public var shellIntegrationPromptDividerHoverColor: Int? = source?.shellIntegrationPromptDividerHoverColor

        /** Draft value for [SwingSettings.shellIntegrationPromptDotDiameter]; validated when [build] is called. */
        public var shellIntegrationPromptDotDiameter: Int = source?.shellIntegrationPromptDotDiameter ?: 8

        /** Draft value for [SwingSettings.shellIntegrationDecorationGutterWidth]; validated when [build] is called. */
        public var shellIntegrationDecorationGutterWidth: Int = source?.shellIntegrationDecorationGutterWidth ?: 0

        /** Draft value for [SwingSettings.shellIntegrationFailedCommandRailsVisible]; validated when [build] is called. */
        public var shellIntegrationFailedCommandRailsVisible: Boolean = source?.shellIntegrationFailedCommandRailsVisible ?: true

        /** Draft value for [SwingSettings.shellIntegrationFailedCommandRailColor]; validated when [build] is called. */
        public var shellIntegrationFailedCommandRailColor: Int =
            source?.shellIntegrationFailedCommandRailColor ?: DEFAULT_SHELL_INTEGRATION_FAILED_COMMAND_RAIL_COLOR

        /** Draft value for [SwingSettings.shellIntegrationFailedCommandRailWidth]; validated when [build] is called. */
        public var shellIntegrationFailedCommandRailWidth: Int = source?.shellIntegrationFailedCommandRailWidth ?: 3

        /** Draft value for [SwingSettings.padding]; validated when [build] is called. */
        public var padding: SwingPadding = source?.padding ?: SwingPadding(0, 0, 0, 0)

        /**
         * Explicit alternate padding, or null to balance the final [padding] and gutter at build time.
         * Automatic padding remains automatic when copied and follows the final primary padding
         * and gutter settings. Explicit padding remains fixed; set null to restore automatic padding.
         */
        public var alternateScreenPadding: SwingPadding? =
            source?.alternateScreenPadding ?: SwingPadding(3, 0, 0, 0)

        /** Draft value for [SwingSettings.pasteControlPolicy]; validated when [build] is called. */
        public var pasteControlPolicy: PasteControlPolicy = source?.pasteControlPolicy ?: PasteControlPolicy.PRESERVE

        /** Draft value for [SwingSettings.cursorShape]; validated when [build] is called. */
        public var cursorShape: TerminalRenderCursorShape = source?.cursorShape ?: TerminalRenderCursorShape.BLOCK

        /** Draft value for [SwingSettings.mouseReportingEnabled]. */
        public var mouseReportingEnabled: Boolean = source?.mouseReportingEnabled ?: true

        /** Draft value for [SwingSettings.alternateScreenWheelToArrowEnabled]. */
        public var alternateScreenWheelToArrowEnabled: Boolean = source?.alternateScreenWheelToArrowEnabled ?: true

        /** Draft value for [SwingSettings.copyOnSelection]. */
        public var copyOnSelection: Boolean = source?.copyOnSelection ?: false

        /** Draft value for [SwingSettings.middleClickPaste]. */
        public var middleClickPaste: Boolean = source?.middleClickPaste ?: false

        /** Draft value for [SwingSettings.middleClickPasteSource]. */
        public var middleClickPasteSource: SwingPasteSource = source?.middleClickPasteSource ?: SwingPasteSource.CLIPBOARD

        /** Draft value for [SwingSettings.lineHeight]; validated when [build] is called. */
        public var lineHeight: Float = source?.lineHeight ?: 1.0f

        /** Draft value for [SwingSettings.columnSpacing]; validated when [build] is called. */
        public var columnSpacing: Int = source?.columnSpacing ?: 0

        /** Draft value for [SwingSettings.smartSuggestionsEnabled]; validated when [build] is called. */
        @ExperimentalShellSuggestionsApi
        public var smartSuggestionsEnabled: Boolean = source?.smartSuggestionsEnabled ?: false

        /** Draft value for [SwingSettings.shellSuggestionsEnabled]; validated when [build] is called. */
        @ExperimentalShellSuggestionsApi
        public var shellSuggestionsEnabled: Boolean = source?.shellSuggestionsEnabled ?: true

        /** Draft value for [SwingSettings.shellSuggestionDebounceMillis]; must be nonnegative. */
        @ExperimentalShellSuggestionsApi
        public var shellSuggestionDebounceMillis: Int = source?.shellSuggestionDebounceMillis ?: DEFAULT_SUGGESTION_DEBOUNCE_MILLIS

        /** Draft value for [SwingSettings.inlineShellSuggestionsEnabled]; defaults to false. */
        @ExperimentalShellSuggestionsApi
        public var inlineShellSuggestionsEnabled: Boolean = source?.inlineShellSuggestionsEnabled ?: false

        /** Draft value for [SwingSettings.inlineShellSuggestionDebounceMillis]; must be nonnegative. */
        @ExperimentalShellSuggestionsApi
        public var inlineShellSuggestionDebounceMillis: Int =
            source?.inlineShellSuggestionDebounceMillis ?: DEFAULT_SUGGESTION_DEBOUNCE_MILLIS

        /** Draft value for [SwingSettings.shellSuggestionAutomaticMode]. */
        @ExperimentalShellSuggestionsApi
        public var shellSuggestionAutomaticMode: SwingShellSuggestionAutomaticMode =
            source?.shellSuggestionAutomaticMode ?: SwingShellSuggestionAutomaticMode.ALWAYS

        /** Draft value for [SwingSettings.acceptSelectedSuggestionWithEnter]; validated when [build] is called. */
        @ExperimentalShellSuggestionsApi
        public var acceptSelectedSuggestionWithEnter: Boolean = source?.acceptSelectedSuggestionWithEnter ?: true

        /** Draft value for [SwingSettings.shellSuggestionStyle]; defaults to the built-in dark palette. */
        @ExperimentalShellSuggestionsApi
        public var shellSuggestionStyle: SwingShellSuggestionStyle = source?.shellSuggestionStyle ?: SwingShellSuggestionStyle()

        /** Draft value for [SwingSettings.scrollOnOutput]; validated when [build] is called. */
        public var scrollOnOutput: Boolean = source?.scrollOnOutput ?: false

        /** Draft value for [SwingSettings.smoothScrolling]; defaults to true. */
        public var smoothScrolling: Boolean = source?.smoothScrolling ?: true

        /** Draft value for [SwingSettings.osc8HyperlinkPresentation]; validated when [build] is called. */
        public var osc8HyperlinkPresentation: SwingHyperlinkPresentation? = source?.osc8HyperlinkPresentation

        /** Draft value for [SwingSettings.osc8HyperlinkActivation]; validated when [build] is called. */
        public var osc8HyperlinkActivation: SwingHyperlinkActivation = source?.osc8HyperlinkActivation ?: SwingHyperlinkActivation.MODIFIER

        /** Validates and freezes current values; later draft changes cannot affect the result. */
        public fun build(): SwingSettings = SwingSettings(this)
    }

    override fun equals(other: Any?): Boolean =
        this === other ||
            other is SwingSettings &&
            font == other.font &&
            fallbackFonts == other.fallbackFonts &&
            useSystemFallbackFonts == other.useSystemFallbackFonts &&
            palette == other.palette &&
            columns == other.columns &&
            rows == other.rows &&
            treatAmbiguousAsWide == other.treatAmbiguousAsWide &&
            cursorBlinkMillis == other.cursorBlinkMillis &&
            textAntialiasing == other.textAntialiasing &&
            fractionalMetrics == other.fractionalMetrics &&
            hyperlinkActivationForeground == other.hyperlinkActivationForeground &&
            selectionStyle == other.selectionStyle &&
            selectionStyleConfigured == other.selectionStyleConfigured &&
            inactiveSelectionStyle == other.inactiveSelectionStyle &&
            minimumContrastRatio == other.minimumContrastRatio &&
            faintOpacity == other.faintOpacity &&
            searchMatchStyle == other.searchMatchStyle &&
            searchActiveMatchStyle == other.searchActiveMatchStyle &&
            visualBellEnabled == other.visualBellEnabled &&
            visualBellColor == other.visualBellColor &&
            visualBellDurationMillis == other.visualBellDurationMillis &&
            visualBellEdgeThicknessPixels == other.visualBellEdgeThicknessPixels &&
            promptDecoration == other.promptDecoration &&
            stickyCommandHeadersEnabled == other.stickyCommandHeadersEnabled &&
            shellIntegrationPromptDotsVisible == other.shellIntegrationPromptDotsVisible &&
            shellIntegrationPromptDotColor == other.shellIntegrationPromptDotColor &&
            shellIntegrationFailedPromptDotColor == other.shellIntegrationFailedPromptDotColor &&
            shellIntegrationPromptDotHoverColor == other.shellIntegrationPromptDotHoverColor &&
            shellIntegrationFailedPromptDotHoverColor == other.shellIntegrationFailedPromptDotHoverColor &&
            shellIntegrationPromptDotHoverHaloColor == other.shellIntegrationPromptDotHoverHaloColor &&
            shellIntegrationFailedPromptDotHoverHaloColor == other.shellIntegrationFailedPromptDotHoverHaloColor &&
            shellIntegrationPromptDividerColor == other.shellIntegrationPromptDividerColor &&
            shellIntegrationPromptDividerHoverColor == other.shellIntegrationPromptDividerHoverColor &&
            shellIntegrationPromptDotDiameter == other.shellIntegrationPromptDotDiameter &&
            shellIntegrationDecorationGutterWidth == other.shellIntegrationDecorationGutterWidth &&
            shellIntegrationFailedCommandRailsVisible == other.shellIntegrationFailedCommandRailsVisible &&
            shellIntegrationFailedCommandRailColor == other.shellIntegrationFailedCommandRailColor &&
            shellIntegrationFailedCommandRailWidth == other.shellIntegrationFailedCommandRailWidth &&
            padding == other.padding &&
            alternateScreenPadding == other.alternateScreenPadding &&
            automaticAlternateScreenPadding == other.automaticAlternateScreenPadding &&
            pasteControlPolicy == other.pasteControlPolicy &&
            cursorShape == other.cursorShape &&
            columnSpacing == other.columnSpacing &&
            lineHeight == other.lineHeight &&
            mouseReportingEnabled == other.mouseReportingEnabled &&
            alternateScreenWheelToArrowEnabled == other.alternateScreenWheelToArrowEnabled &&
            copyOnSelection == other.copyOnSelection &&
            middleClickPaste == other.middleClickPaste &&
            middleClickPasteSource == other.middleClickPasteSource &&
            smartSuggestionsEnabled == other.smartSuggestionsEnabled &&
            shellSuggestionsEnabled == other.shellSuggestionsEnabled &&
            shellSuggestionDebounceMillis == other.shellSuggestionDebounceMillis &&
            inlineShellSuggestionsEnabled == other.inlineShellSuggestionsEnabled &&
            inlineShellSuggestionDebounceMillis == other.inlineShellSuggestionDebounceMillis &&
            shellSuggestionAutomaticMode == other.shellSuggestionAutomaticMode &&
            acceptSelectedSuggestionWithEnter == other.acceptSelectedSuggestionWithEnter &&
            shellSuggestionStyle == other.shellSuggestionStyle &&
            scrollOnOutput == other.scrollOnOutput &&
            smoothScrolling == other.smoothScrolling &&
            osc8HyperlinkPresentation == other.osc8HyperlinkPresentation &&
            osc8HyperlinkActivation == other.osc8HyperlinkActivation

    override fun hashCode(): Int {
        var result = 1
        result = 31 * result + font.hashCode()
        result = 31 * result + fallbackFonts.hashCode()
        result = 31 * result + useSystemFallbackFonts.hashCode()
        result = 31 * result + palette.hashCode()
        result = 31 * result + columns.hashCode()
        result = 31 * result + rows.hashCode()
        result = 31 * result + treatAmbiguousAsWide.hashCode()
        result = 31 * result + cursorBlinkMillis.hashCode()
        result = 31 * result + textAntialiasing.hashCode()
        result = 31 * result + fractionalMetrics.hashCode()
        result = 31 * result + hyperlinkActivationForeground.hashCode()
        result = 31 * result + selectionStyle.hashCode()
        result = 31 * result + selectionStyleConfigured.hashCode()
        result = 31 * result + inactiveSelectionStyle.hashCode()
        result = 31 * result + minimumContrastRatio.hashCode()
        result = 31 * result + faintOpacity.hashCode()
        result = 31 * result + searchMatchStyle.hashCode()
        result = 31 * result + searchActiveMatchStyle.hashCode()
        result = 31 * result + visualBellEnabled.hashCode()
        result = 31 * result + visualBellColor.hashCode()
        result = 31 * result + visualBellDurationMillis.hashCode()
        result = 31 * result + visualBellEdgeThicknessPixels.hashCode()
        result = 31 * result + promptDecoration.hashCode()
        result = 31 * result + stickyCommandHeadersEnabled.hashCode()
        result = 31 * result + shellIntegrationPromptDotsVisible.hashCode()
        result = 31 * result + shellIntegrationPromptDotColor.hashCode()
        result = 31 * result + shellIntegrationFailedPromptDotColor.hashCode()
        result = 31 * result + shellIntegrationPromptDotHoverColor.hashCode()
        result = 31 * result + shellIntegrationFailedPromptDotHoverColor.hashCode()
        result = 31 * result + shellIntegrationPromptDotHoverHaloColor.hashCode()
        result = 31 * result + shellIntegrationFailedPromptDotHoverHaloColor.hashCode()
        result = 31 * result + shellIntegrationPromptDividerColor.hashCode()
        result = 31 * result + shellIntegrationPromptDividerHoverColor.hashCode()
        result = 31 * result + shellIntegrationPromptDotDiameter.hashCode()
        result = 31 * result + shellIntegrationDecorationGutterWidth.hashCode()
        result = 31 * result + shellIntegrationFailedCommandRailsVisible.hashCode()
        result = 31 * result + shellIntegrationFailedCommandRailColor.hashCode()
        result = 31 * result + shellIntegrationFailedCommandRailWidth.hashCode()
        result = 31 * result + padding.hashCode()
        result = 31 * result + alternateScreenPadding.hashCode()
        result = 31 * result + automaticAlternateScreenPadding.hashCode()
        result = 31 * result + pasteControlPolicy.hashCode()
        result = 31 * result + cursorShape.hashCode()
        result = 31 * result + columnSpacing
        result = 31 * result + lineHeight.hashCode()
        result = 31 * result + mouseReportingEnabled.hashCode()
        result = 31 * result + alternateScreenWheelToArrowEnabled.hashCode()
        result = 31 * result + copyOnSelection.hashCode()
        result = 31 * result + middleClickPaste.hashCode()
        result = 31 * result + middleClickPasteSource.hashCode()
        result = 31 * result + smartSuggestionsEnabled.hashCode()
        result = 31 * result + shellSuggestionsEnabled.hashCode()
        result = 31 * result + shellSuggestionDebounceMillis
        result = 31 * result + inlineShellSuggestionsEnabled.hashCode()
        result = 31 * result + inlineShellSuggestionDebounceMillis
        result = 31 * result + shellSuggestionAutomaticMode.hashCode()
        result = 31 * result + acceptSelectedSuggestionWithEnter.hashCode()
        result = 31 * result + shellSuggestionStyle.hashCode()
        result = 31 * result + scrollOnOutput.hashCode()
        result = 31 * result + smoothScrolling.hashCode()
        result = 31 * result + osc8HyperlinkPresentation.hashCode()
        result = 31 * result + osc8HyperlinkActivation.hashCode()
        return result
    }

    @get:JvmSynthetic
    internal val defaultHyperlinkPresentation =
        SwingHyperlinkPresentation(
            normal = SwingHyperlinkStyle(underlineStyle = TerminalRenderUnderline.NONE),
            hovered = SwingHyperlinkStyle(underlineStyle = TerminalRenderUnderline.SINGLE, underlineThickness = 2),
            active =
                SwingHyperlinkStyle(
                    foregroundArgb = hyperlinkActivationForeground,
                    underlineStyle = TerminalRenderUnderline.SINGLE,
                    underlineThickness = 2,
                ),
        )

    @get:JvmSynthetic
    internal val resolvedOsc8HyperlinkPresentation =
        osc8HyperlinkPresentation ?: defaultHyperlinkPresentation.copy(
            normal = SwingHyperlinkStyle(underlineStyle = TerminalRenderUnderline.DOTTED),
            isVisible = true,
        )

    init {
        require(shellSuggestionDebounceMillis >= 0) { "shellSuggestionDebounceMillis must be nonnegative" }
        require(inlineShellSuggestionDebounceMillis >= 0) { "inlineShellSuggestionDebounceMillis must be nonnegative" }
        require(font.size2D.isFinite() && font.size2D > 0f) {
            "font size must be finite and > 0, was ${font.size2D}"
        }
        require(minimumContrastRatio.isFinite() && minimumContrastRatio in 1.0..21.0) {
            "minimumContrastRatio must be finite and in 1..21, was $minimumContrastRatio"
        }
        require(faintOpacity.isFinite() && faintOpacity in 0.0..1.0) {
            "faintOpacity must be finite and in 0..1, was $faintOpacity"
        }
        require(columns >= TerminalBuffers.MIN_WIDTH) { "columns must be >= ${TerminalBuffers.MIN_WIDTH}, was $columns" }
        require(rows > 0) { "rows must be > 0, was $rows" }
        require(cursorBlinkMillis >= 0) {
            "cursorBlinkMillis must be >= 0, was $cursorBlinkMillis"
        }
        require(visualBellDurationMillis >= 0) {
            "visualBellDurationMillis must be >= 0, was $visualBellDurationMillis"
        }
        require(visualBellEdgeThicknessPixels >= 0) {
            "visualBellEdgeThicknessPixels must be >= 0, was $visualBellEdgeThicknessPixels"
        }
        require(lineHeight.isFinite() && lineHeight > 0f) {
            "lineHeight must be finite and > 0, was $lineHeight"
        }
        require(RenderingHints.KEY_TEXT_ANTIALIASING.isCompatibleValue(textAntialiasing)) {
            "textAntialiasing must be a compatible text antialiasing hint"
        }
        require(RenderingHints.KEY_FRACTIONALMETRICS.isCompatibleValue(fractionalMetrics)) {
            "fractionalMetrics must be a compatible fractional metrics hint"
        }
        require(shellIntegrationPromptDotDiameter > 0) {
            "shellIntegrationPromptDotDiameter must be > 0, was $shellIntegrationPromptDotDiameter"
        }
        require(shellIntegrationDecorationGutterWidth >= 0) {
            "shellIntegrationDecorationGutterWidth must be >= 0, was $shellIntegrationDecorationGutterWidth"
        }
        require(shellIntegrationFailedCommandRailWidth > 0) {
            "shellIntegrationFailedCommandRailWidth must be > 0, was $shellIntegrationFailedCommandRailWidth"
        }
    }

    public companion object {
        private const val DEFAULT_SUGGESTION_DEBOUNCE_MILLIS = 75

        /** Creates a fresh caller-confined draft initialized to defaults. */
        @JvmStatic
        public fun builder(): Builder = Builder()

        /** Configures a draft synchronously and returns one validated immutable snapshot. */
        @JvmStatic
        public fun create(configure: java.util.function.Consumer<Builder>): SwingSettings = builder().also { configure.accept(it) }.build()

        private fun balancedAlternatePadding(
            padding: SwingPadding,
            gutterWidth: Int,
        ): SwingPadding {
            val horizontal = padding.left.toLong() + gutterWidth + padding.right
            require(horizontal in 0..Int.MAX_VALUE.toLong()) { "horizontal terminal padding is out of range" }
            val left = horizontal.toInt() / 2
            return SwingPadding(padding.top, left, padding.bottom, horizontal.toInt() - left)
        }

        private const val DEFAULT_FONT_SIZE = 16
        private const val DEFAULT_HYPERLINK_ACTIVATION_FOREGROUND = 0xFF4DA3FF.toInt()
        private const val DEFAULT_SEARCH_MATCH_BACKGROUND = 0x55FFD54F
        private const val DEFAULT_SEARCH_ACTIVE_MATCH_BACKGROUND = 0xAAFF8C00.toInt()
        private const val DEFAULT_VISUAL_BELL_COLOR = 0x664DA3FF
        private const val DEFAULT_VISUAL_BELL_DURATION_MILLIS = 240
        private const val DEFAULT_VISUAL_BELL_EDGE_THICKNESS_PIXELS = 18
        private const val DEFAULT_SHELL_INTEGRATION_PROMPT_DOT_COLOR = 0x8CFFFFFF.toInt()
        private const val DEFAULT_SHELL_INTEGRATION_FAILED_PROMPT_DOT_COLOR = 0xFFE74856.toInt()
        private const val DEFAULT_SHELL_INTEGRATION_FAILED_COMMAND_RAIL_COLOR = 0xFFE74856.toInt()
        private val resolvedDefaultTerminalFont: Font by lazy(LazyThreadSafetyMode.PUBLICATION) {
            Font(resolveDefaultFontFamily(), Font.PLAIN, DEFAULT_FONT_SIZE)
        }

        /**
         * Returns the default terminal font used when hosts do not provide one.
         *
         * Uses installed curated monospace families in preference order,
         * with the logical monospaced font as a portable fallback.
         *
         * @return default terminal font.
         */
        @JvmStatic
        public fun defaultTerminalFont(): Font = resolvedDefaultTerminalFont

        /**
         * Returns installed monospace and script fonts before generic logical
         * text fallbacks. Color emoji fonts are preferred ahead of symbol fonts
         * so emoji cells do not degrade to monochrome dingbat glyphs when a
         * native color emoji family is installed.
         *
         * Hosts can replace this list with their own font resolver policy.
         *
         * @return list of fallback fonts.
         */
        @JvmStatic
        public fun defaultFallbackFonts(): ImmutableList<Font> {
            val installedFamilies =
                GraphicsEnvironment
                    .getLocalGraphicsEnvironment()
                    .availableFontFamilyNames
            return fallbackFontFamiliesForInstalledFonts(installedFamilies)
                .map { family -> Font(family, Font.PLAIN, DEFAULT_FONT_SIZE) }
                .toImmutableList()
        }

        internal fun fallbackFontFamiliesForInstalledFonts(installedFamilies: Array<String>): List<String> {
            val installedByLowercase = LinkedHashMap<String, String>(installedFamilies.size)
            for (family in installedFamilies) {
                installedByLowercase.putIfAbsent(family.lowercase(Locale.ROOT), family)
            }

            val result = ArrayList<String>(DEFAULT_FALLBACK_FONT_FAMILY_CAPACITY)

            fun addIfAbsent(family: String) {
                if (result.none { it.equals(family, ignoreCase = true) }) {
                    result += family
                }
            }

            fun addInstalled(preferredFamily: String) {
                val installed = installedByLowercase[preferredFamily.lowercase(Locale.ROOT)]
                if (installed != null) addIfAbsent(installed)
            }

            for (family in preferredColorEmojiFallbackFamilies) {
                addInstalled(family)
            }
            for (family in curatedMonospaceFontFamilies) {
                if (family != Font.MONOSPACED) addInstalled(family)
            }
            for (family in preferredTextFallbackFamilies) {
                addInstalled(family)
            }
            addIfAbsent(Font.MONOSPACED)
            addIfAbsent(Font.DIALOG)
            addIfAbsent(Font.SANS_SERIF)
            return result
        }

        /**
         * Returns the default Swing terminal palette.
         *
         * Theme colors live in the Swing layer so the dependency-free render
         * API can remain renderer-neutral.
         *
         * @return default terminal color palette.
         */
        @JvmStatic
        public fun defaultPalette(): TerminalColorPalette = TerminalTheme.CAMPBELL.createPalette()

        /**
         * Resolves the font family name. If the requested font family name is installed on the
         * system (case-insensitively), it returns the exact matched system font family name.
         * Otherwise, it falls back to the first available font from the preferred default monospace
         * font families chain.
         *
         * @param requestedFamily the name of the font family requested.
         * @return the resolved font family name.
         */
        @JvmStatic
        public fun resolveFontFamily(requestedFamily: String): String {
            val installedFamilies =
                GraphicsEnvironment
                    .getLocalGraphicsEnvironment()
                    .availableFontFamilyNames
            val matched = installedFamilies.firstOrNull { it.equals(requestedFamily, ignoreCase = true) }
            return matched ?: resolveDefaultFontFamily()
        }

        private fun resolveDefaultFontFamily(): String = resolvedMonospaceFontFamilies.firstOrNull() ?: Font.MONOSPACED

        /**
         * Returns installed curated monospace families in preference order,
         * with the logical monospaced family as a portable fallback.
         *
         * @return list of monospaced font family names.
         */
        @JvmStatic
        public fun getMonospaceFontFamilies(): List<String> = resolvedMonospaceFontFamilies

        private val curatedMonospaceFontFamilies =
            arrayOf(
                "Cascadia Mono",
                "Cascadia Code",
                "Consolas",
                "Menlo",
                "Monaco",
                "SF Mono",
                "JetBrains Mono",
                "Fira Code",
                "Source Code Pro",
                "Inconsolata",
                "Hack",
                "DejaVu Sans Mono",
                "Liberation Mono",
                "Ubuntu Mono",
                "Noto Sans Mono",
                "Noto Mono",
                "Lucida Console",
                "Courier New",
                "Courier",
                "FreeMono",
                Font.MONOSPACED,
            )

        private val resolvedMonospaceFontFamilies: List<String> by lazy(LazyThreadSafetyMode.PUBLICATION) {
            val installed =
                GraphicsEnvironment
                    .getLocalGraphicsEnvironment()
                    .availableFontFamilyNames
            val result = ArrayList<String>()
            for (curated in curatedMonospaceFontFamilies) {
                val matched = installed.firstOrNull { it.equals(curated, ignoreCase = true) }
                if (matched != null) {
                    result.add(matched)
                }
            }
            if (result.isEmpty()) {
                result.add(Font.MONOSPACED)
            }
            result
        }

        private const val DEFAULT_FALLBACK_FONT_FAMILY_CAPACITY = 16
        private val preferredColorEmojiFallbackFamilies =
            arrayOf(
                "Segoe UI Emoji",
                "Apple Color Emoji",
                "Noto Color Emoji",
                "Twemoji Mozilla",
                "EmojiOne Color",
                "JoyPixels",
                "Twitter Color Emoji",
            )
        private val preferredTextFallbackFamilies =
            arrayOf(
                "Nirmala UI",
                "Segoe UI",
                "Segoe UI Symbol",
                "Segoe UI Historic",
                "Noto Sans Devanagari",
                "Noto Sans Bengali",
                "Noto Sans Tamil",
                "Noto Sans Khmer",
                "Noto Sans Sinhala",
                "Noto Serif Devanagari",
                "Noto Serif Bengali",
                "Noto Serif Tamil",
                "Noto Serif Khmer",
                "Noto Serif Sinhala",
                "Mangal",
                "Vrinda",
                "Latha",
                "Khmer UI",
                "Iskoola Pota",
                "Ebrima",
                "Leelawadee UI",
                "Nyala",
                "Abyssinica SIL",
                "Noto Sans Thai",
                "Noto Sans Ethiopic",
                "Noto Sans Runic",
                "Noto Sans CJK SC",
            )
    }
}

/**
 * Built-in terminal color themes with verified correct ANSI color mappings.
 */
public enum class TerminalTheme {
    CAMPBELL,
    ONE_DARK,
    NORD,
    TOKYO_NIGHT,
    EVERFOREST,

    /** Cool navy with periwinkle, mint, and ice-blue accents. */
    MIDNIGHT_INK,

    /** Warm espresso with amber and coral accents. */
    EMBER,

    /** Near-black charcoal with crisp, saturated ANSI accents. */
    GRAPHITE,

    /** Warm ivory with deep ink and jewel-toned accents. */
    PARCHMENT,
    ;

    /** Stable identifier used by host configuration files. */
    public val id: String get() = name.lowercase(Locale.ROOT).replace('_', '-')

    public companion object {
        /** Resolves a persisted identifier or a legacy enum name, ignoring case. */
        public fun fromId(id: String): TerminalTheme? = entries.firstOrNull { it.id.equals(id.replace('_', '-'), ignoreCase = true) }
    }

    /**
     * Creates the [TerminalColorPalette] for this theme.
     *
     * @return terminal color palette instance.
     */
    public fun createPalette(): TerminalColorPalette =
        when (this) {
            CAMPBELL ->
                TerminalColorPalette(
                    defaultForeground = 0xFFF2F2F2.toInt(),
                    defaultBackground = 0xFF0C0C0C.toInt(),
                    selectionForeground = 0xFFFFFFFF.toInt(),
                    selectionBackground = 0xFF2D65E5.toInt(),
                    cursorForeground = 0xFF0C0C0C.toInt(),
                    cursorBackground = 0xFFF2F2F2.toInt(),
                    indexedColors =
                        createIndexedColors(
                            intArrayOf(
                                0xFF0C0C0C.toInt(), // 0: Black
                                0xFFD94652.toInt(), // 1: Red
                                0xFF13A10E.toInt(), // 2: Green
                                0xFFC19C00.toInt(), // 3: Yellow
                                0xFF4B70F4.toInt(), // 4: Blue
                                0xFFB451C6.toInt(), // 5: Magenta
                                0xFF3A96DD.toInt(), // 6: Cyan
                                0xFFCCCCCC.toInt(), // 7: White
                                0xFF7B7B7B.toInt(), // 8: Bright Black
                                0xFFF26875.toInt(), // 9: Bright Red
                                0xFF16C60C.toInt(), // 10: Bright Green
                                0xFFF9F1A5.toInt(), // 11: Bright Yellow
                                0xFF6294FF.toInt(), // 12: Bright Blue
                                0xFFD960CD.toInt(), // 13: Bright Magenta
                                0xFF61D6D6.toInt(), // 14: Bright Cyan
                                0xFFF2F2F2.toInt(), // 15: Bright White
                            ),
                        ),
                    boldAsBright = true,
                    isDark = true,
                )
            ONE_DARK ->
                TerminalColorPalette(
                    defaultForeground = 0xFFABB2BF.toInt(),
                    defaultBackground = 0xFF1E2127.toInt(),
                    selectionForeground = 0xFFFFFFFF.toInt(),
                    selectionBackground = 0xFF404859.toInt(),
                    cursorForeground = 0xFF1E2127.toInt(),
                    cursorBackground = 0xFFABB2BF.toInt(),
                    indexedColors =
                        createIndexedColors(
                            intArrayOf(
                                0xFF1E2127.toInt(), // 0: Black
                                0xFFE06C75.toInt(), // 1: Red
                                0xFF98C379.toInt(), // 2: Green
                                0xFFD19A66.toInt(), // 3: Yellow
                                0xFF61AFEF.toInt(), // 4: Blue
                                0xFFC678DD.toInt(), // 5: Magenta
                                0xFF56B6C2.toInt(), // 6: Cyan
                                0xFFABB2BF.toInt(), // 7: White
                                0xFF828C9D.toInt(), // 8: Bright Black
                                0xFFF48C96.toInt(), // 9: Bright Red
                                0xFFABE188.toInt(), // 10: Bright Green
                                0xFFF3D89D.toInt(), // 11: Bright Yellow
                                0xFF7EC2FC.toInt(), // 12: Bright Blue
                                0xFFDE9BF2.toInt(), // 13: Bright Magenta
                                0xFF70E1EC.toInt(), // 14: Bright Cyan
                                0xFFFFFFFF.toInt(), // 15: Bright White
                            ),
                        ),
                    boldAsBright = true,
                    isDark = true,
                )
            NORD ->
                TerminalColorPalette(
                    defaultForeground = 0xFFD8DEE9.toInt(),
                    defaultBackground = 0xFF2E3440.toInt(),
                    selectionForeground = 0xFFECEFF4.toInt(),
                    selectionBackground = 0xFF434C5E.toInt(),
                    cursorForeground = 0xFF2E3440.toInt(),
                    cursorBackground = 0xFFD8DEE9.toInt(),
                    indexedColors =
                        createIndexedColors(
                            intArrayOf(
                                0xFF3B4252.toInt(), // 0: Black
                                0xFFD9858C.toInt(), // 1: Red
                                0xFFA3BE8C.toInt(), // 2: Green
                                0xFFEBCB8B.toInt(), // 3: Yellow
                                0xFF81A1C1.toInt(), // 4: Blue
                                0xFFBA94B3.toInt(), // 5: Magenta
                                0xFF88C0D0.toInt(), // 6: Cyan
                                0xFFE5E9F0.toInt(), // 7: White
                                0xFF939FB3.toInt(), // 8: Bright Black
                                0xFFE9A18B.toInt(), // 9: Bright Red
                                0xFFA3BE8C.toInt(), // 10: Bright Green
                                0xFFEBCB8B.toInt(), // 11: Bright Yellow
                                0xFF88C0D0.toInt(), // 12: Bright Blue
                                0xFFC8A1C1.toInt(), // 13: Bright Magenta
                                0xFF8FBCBB.toInt(), // 14: Bright Cyan
                                0xFFECEFF4.toInt(), // 15: Bright White
                            ),
                        ),
                    boldAsBright = true,
                    isDark = true,
                )
            TOKYO_NIGHT ->
                TerminalColorPalette(
                    defaultForeground = 0xFFA9B1D6.toInt(),
                    defaultBackground = 0xFF1A1B26.toInt(),
                    selectionForeground = 0xFFC0CAF5.toInt(),
                    selectionBackground = 0xFF33467C.toInt(),
                    cursorForeground = 0xFF1A1B26.toInt(),
                    cursorBackground = 0xFFA9B1D6.toInt(),
                    indexedColors =
                        createIndexedColors(
                            intArrayOf(
                                0xFF15161E.toInt(), // 0: Black
                                0xFFF7768E.toInt(), // 1: Red
                                0xFF9ECE6A.toInt(), // 2: Green
                                0xFFE0AF68.toInt(), // 3: Yellow
                                0xFF7AA2F7.toInt(), // 4: Blue
                                0xFFBB9AF7.toInt(), // 5: Magenta
                                0xFF7DCFFF.toInt(), // 6: Cyan
                                0xFFA9B1D6.toInt(), // 7: White
                                0xFF828BAD.toInt(), // 8: Bright Black
                                0xFFFF9E64.toInt(), // 9: Bright Red
                                0xFF9ECE6A.toInt(), // 10: Bright Green
                                0xFFE0AF68.toInt(), // 11: Bright Yellow
                                0xFF7AA2F7.toInt(), // 12: Bright Blue
                                0xFFBB9AF7.toInt(), // 13: Bright Magenta
                                0xFF7DCFFF.toInt(), // 14: Bright Cyan
                                0xFFC0CAF5.toInt(), // 15: Bright White
                            ),
                        ),
                    boldAsBright = true,
                    isDark = true,
                )
            EVERFOREST ->
                TerminalColorPalette(
                    defaultForeground = 0xFFD3C6AA.toInt(),
                    defaultBackground = 0xFF2D353B.toInt(),
                    selectionForeground = 0xFFE6E2CC.toInt(),
                    selectionBackground = 0xFF475258.toInt(),
                    cursorForeground = 0xFF2D353B.toInt(),
                    cursorBackground = 0xFFD3C6AA.toInt(),
                    indexedColors =
                        createIndexedColors(
                            intArrayOf(
                                0xFF343F44.toInt(), // 0: Black
                                0xFFE67E80.toInt(), // 1: Red
                                0xFFA7C080.toInt(), // 2: Green
                                0xFFDBBC7F.toInt(), // 3: Yellow
                                0xFF7FBBB3.toInt(), // 4: Blue
                                0xFFD699B6.toInt(), // 5: Magenta
                                0xFF83C092.toInt(), // 6: Cyan
                                0xFFD3C6AA.toInt(), // 7: White
                                0xFF98A196.toInt(), // 8: Bright Black
                                0xFFE67E80.toInt(), // 9: Bright Red
                                0xFFA7C080.toInt(), // 10: Bright Green
                                0xFFDBBC7F.toInt(), // 11: Bright Yellow
                                0xFF7FBBB3.toInt(), // 12: Bright Blue
                                0xFFD699B6.toInt(), // 13: Bright Magenta
                                0xFF83C092.toInt(), // 14: Bright Cyan
                                0xFFE6E2CC.toInt(), // 15: Bright White
                            ),
                        ),
                    boldAsBright = true,
                    isDark = true,
                )
            MIDNIGHT_INK ->
                TerminalColorPalette(
                    defaultForeground = 0xFFE1E9FF.toInt(),
                    defaultBackground = 0xFF111827.toInt(),
                    selectionForeground = 0xFFF7F9FF.toInt(),
                    selectionBackground = 0xFF3D557F.toInt(),
                    cursorForeground = 0xFF111827.toInt(),
                    cursorBackground = 0xFFA9CAFF.toInt(),
                    indexedColors =
                        createIndexedColors(
                            intArrayOf(
                                0xFF1B2740.toInt(), // 0: Black
                                0xFFFF7C91.toInt(), // 1: Red
                                0xFF83D7AC.toInt(), // 2: Green
                                0xFFECC36E.toInt(), // 3: Yellow
                                0xFF83ACFF.toInt(), // 4: Blue
                                0xFFCAA6FA.toInt(), // 5: Magenta
                                0xFF71D0E4.toInt(), // 6: Cyan
                                0xFFCAD6F2.toInt(), // 7: White
                                0xFF8597BD.toInt(), // 8: Bright Black
                                0xFFFFA9B9.toInt(), // 9: Bright Red
                                0xFFAAF0C9.toInt(), // 10: Bright Green
                                0xFFFFDC97.toInt(), // 11: Bright Yellow
                                0xFFABCAFF.toInt(), // 12: Bright Blue
                                0xFFE4BFFC.toInt(), // 13: Bright Magenta
                                0xFFA1EAF5.toInt(), // 14: Bright Cyan
                                0xFFF4F7FF.toInt(), // 15: Bright White
                            ),
                        ),
                )
            EMBER ->
                TerminalColorPalette(
                    defaultForeground = 0xFFF2DFCA.toInt(),
                    defaultBackground = 0xFF201713.toInt(),
                    selectionForeground = 0xFFFFF2E5.toInt(),
                    selectionBackground = 0xFF70442D.toInt(),
                    cursorForeground = 0xFF201713.toInt(),
                    cursorBackground = 0xFFF7C997.toInt(),
                    indexedColors =
                        createIndexedColors(
                            intArrayOf(
                                0xFF30221A.toInt(), // 0: Black
                                0xFFF58A79.toInt(), // 1: Red
                                0xFFABD18B.toInt(), // 2: Green
                                0xFFF2BA65.toInt(), // 3: Yellow
                                0xFF8DAEF0.toInt(), // 4: Blue
                                0xFFDDA1C2.toInt(), // 5: Magenta
                                0xFF88CBC5.toInt(), // 6: Cyan
                                0xFFDAC7B5.toInt(), // 7: White
                                0xFFAA9180.toInt(), // 8: Bright Black
                                0xFFFFB1A1.toInt(), // 9: Bright Red
                                0xFFC4E8A6.toInt(), // 10: Bright Green
                                0xFFFFD99A.toInt(), // 11: Bright Yellow
                                0xFFAEC9FF.toInt(), // 12: Bright Blue
                                0xFFF4C0DC.toInt(), // 13: Bright Magenta
                                0xFFA9E9DF.toInt(), // 14: Bright Cyan
                                0xFFFFF3E7.toInt(), // 15: Bright White
                            ),
                        ),
                )
            GRAPHITE ->
                TerminalColorPalette(
                    defaultForeground = 0xFFF4F5F7.toInt(),
                    defaultBackground = 0xFF101113.toInt(),
                    selectionForeground = 0xFFFFFFFF.toInt(),
                    selectionBackground = 0xFF43566A.toInt(),
                    cursorForeground = 0xFF101113.toInt(),
                    cursorBackground = 0xFFFFFFFF.toInt(),
                    indexedColors =
                        createIndexedColors(
                            intArrayOf(
                                0xFF20242B.toInt(), // 0: Black
                                0xFFFF7884.toInt(), // 1: Red
                                0xFF8EDC88.toInt(), // 2: Green
                                0xFFF5D46F.toInt(), // 3: Yellow
                                0xFF80B4FF.toInt(), // 4: Blue
                                0xFFDAA2FF.toInt(), // 5: Magenta
                                0xFF6CDDE5.toInt(), // 6: Cyan
                                0xFFD8DCE2.toInt(), // 7: White
                                0xFF9A9FAA.toInt(), // 8: Bright Black
                                0xFFFFA7AE.toInt(), // 9: Bright Red
                                0xFFB1F7A5.toInt(), // 10: Bright Green
                                0xFFFFE69B.toInt(), // 11: Bright Yellow
                                0xFFAACFFF.toInt(), // 12: Bright Blue
                                0xFFEBC5FF.toInt(), // 13: Bright Magenta
                                0xFFA0F4FA.toInt(), // 14: Bright Cyan
                                0xFFFFFFFF.toInt(), // 15: Bright White
                            ),
                        ),
                )
            PARCHMENT ->
                TerminalColorPalette(
                    defaultForeground = 0xFF302A24.toInt(),
                    defaultBackground = 0xFFF8F3E9.toInt(),
                    selectionForeground = 0xFFFFF8EE.toInt(),
                    selectionBackground = 0xFF3B5069.toInt(),
                    cursorForeground = 0xFFF8F3E9.toInt(),
                    cursorBackground = 0xFF264969.toInt(),
                    indexedColors =
                        createIndexedColors(
                            intArrayOf(
                                0xFF211A17.toInt(), // 0: Black
                                0xFF9C352A.toInt(), // 1: Red
                                0xFF3D622A.toInt(), // 2: Green
                                0xFF7C531B.toInt(), // 3: Yellow
                                0xFF2F5794.toInt(), // 4: Blue
                                0xFF804272.toInt(), // 5: Magenta
                                0xFF246465.toInt(), // 6: Cyan
                                0xFFE2DAD0.toInt(), // 7: White
                                0xFF665D54.toInt(), // 8: Bright Black
                                0xFFAD3E32.toInt(), // 9: Bright Red
                                0xFF477433.toInt(), // 10: Bright Green
                                0xFF88600C.toInt(), // 11: Bright Yellow
                                0xFF345F9F.toInt(), // 12: Bright Blue
                                0xFF8A4C81.toInt(), // 13: Bright Magenta
                                0xFF2D7070.toInt(), // 14: Bright Cyan
                                0xFFFFFDF8.toInt(), // 15: Bright White
                            ),
                        ),
                    isDark = false,
                )
        }

    private fun createIndexedColors(ansi16: IntArray): IntArray {
        val colors = TerminalColorPalette.defaultIndexedColors()
        ansi16.copyInto(colors)
        return colors
    }
}

/**
 * Provides immutable settings snapshots to [io.github.ketraterm.ui.swing.api.SwingTerminal].
 */
public fun interface SwingSettingsProvider {
    /**
     * Returns the current immutable settings snapshot.
     *
     * @return settings snapshot for metrics, colors, and painting hints.
     */
    public fun currentSettings(): SwingSettings
}
